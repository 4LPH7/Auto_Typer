//! Phone-remote protocol (v1): pairing, auth, validation and routing.
//!
//! Port of the logic in `auto_typer/remote.py`. HTTP transport lives in
//! `server.rs`; this module answers one request at a time. The wire format is
//! documented in `docs/remote-protocol.md` and must not change.

use std::collections::HashMap;
use std::net::IpAddr;
use std::sync::Mutex;
use std::time::{Duration, Instant};

use serde_json::{json, Map, Value};

use std::sync::atomic::{AtomicU8, Ordering};

use crate::arming::{self, Refusal, Source};
use crate::config::Settings;
use crate::keys::CapsMode;

pub const PROTOCOL_VERSION: u32 = 1;
pub const DEFAULT_PORT: u16 = 8765;
pub const MAX_BODY_BYTES: usize = 256 * 1024;

const CODE_ALPHABET: &[u8] = b"ABCDEFGHJKLMNPQRSTUVWXYZ23456789"; // no 0/O or 1/I
const CODE_LENGTH: usize = 8;
const MAX_FAILURES: usize = 5;
const FAILURE_WINDOW: Duration = Duration::from_secs(60);
const COMMANDS: [&str; 6] = ["start", "pause", "resume", "stop", "kill", "arm"];
const INT_SETTINGS: [&str; 5] = [
    "speed_ms",
    "delay_ms",
    "loop_count",
    "human_jitter_pct",
    "start_delay_ms",
];
const BOOL_SETTINGS: [&str; 3] = ["paste_mode", "focus_guard", "start_delay_enabled"];
const BUSY_MESSAGE: &str = "the PC app is busy, try again";

/// A refusal to send back to the phone, with its HTTP status.
#[derive(Debug, Clone, PartialEq)]
pub struct RemoteError {
    pub status: u16,
    pub message: String,
}

impl RemoteError {
    pub fn new(status: u16, message: impl Into<String>) -> Self {
        RemoteError {
            status,
            message: message.into(),
        }
    }
}

/// What the remote needs from the desktop app.
pub trait RemoteHost: Send + Sync {
    fn status(&self) -> Value;
    fn settings(&self) -> Settings;
    /// Run a command; `args` is `{"text", "settings"}` for start, `{}` otherwise.
    /// Returns the JSON reply, or an error with its HTTP status.
    fn command(&self, name: &str, args: Value) -> Result<Value, RemoteError>;
}

/// Eight characters from the no-lookalikes alphabet. 40 bits; lockout caps guessing.
pub fn make_code() -> String {
    let mut rng = rand::rng();
    (0..CODE_LENGTH)
        .map(|_| {
            let i = rand::Rng::random_range(&mut rng, 0..CODE_ALPHABET.len());
            CODE_ALPHABET[i] as char
        })
        .collect()
}

/// Whether a client address is on a private or loopback network.
pub fn is_local_address(raw: &str) -> bool {
    match raw.parse::<IpAddr>() {
        Ok(IpAddr::V4(v4)) => v4.is_private() || v4.is_loopback() || v4.is_link_local(),
        Ok(IpAddr::V6(v6)) => {
            let first = v6.segments()[0];
            v6.is_loopback() || (first & 0xfe00) == 0xfc00 || (first & 0xffc0) == 0xfe80
        }
        Err(_) => false,
    }
}

/// The QR payload the Android app parses.
pub fn pair_uri(host: &str, port: u16, code: &str) -> String {
    format!("autotyper://pair?host={host}&port={port}&code={code}&v={PROTOCOL_VERSION}")
}

fn is_falsy(v: &Value) -> bool {
    match v {
        Value::Null => true,
        Value::Bool(b) => !b,
        Value::Number(n) => n.as_f64() == Some(0.0),
        Value::String(s) => s.is_empty(),
        Value::Array(a) => a.is_empty(),
        Value::Object(o) => o.is_empty(),
    }
}

/// Validate a start payload. Returns the text and the merged, clamped settings.
pub fn parse_start(payload: &Value, current: &Settings) -> Result<(String, Settings), RemoteError> {
    let bad = |msg: &str| RemoteError::new(400, msg);
    let object = payload
        .as_object()
        .ok_or_else(|| bad("body must be a JSON object"))?;
    let text = match object.get("text") {
        Some(Value::String(t)) if !t.trim().is_empty() => t.clone(),
        _ => return Err(bad("text must be a non-empty string")),
    };
    let empty = Map::new();
    let raw: &Map<String, Value> = match object.get("settings") {
        None => &empty,
        Some(v) if is_falsy(v) => &empty,
        Some(v) => v
            .as_object()
            .ok_or_else(|| bad("settings must be an object"))?,
    };

    let mut next = current.clone();
    for name in INT_SETTINGS {
        let Some(value) = raw.get(name) else { continue };
        let number = match value {
            Value::Number(n) if n.is_i64() => n.as_i64().unwrap_or(0),
            Value::Number(n) if n.is_u64() => i64::MAX,
            _ => return Err(bad(&format!("{name} must be a whole number"))),
        };
        set_int(&mut next, name, number);
    }
    for name in BOOL_SETTINGS {
        let Some(value) = raw.get(name) else { continue };
        let flag = value
            .as_bool()
            .ok_or_else(|| bad(&format!("{name} must be true or false")))?;
        set_bool(&mut next, name, flag);
    }
    if let Some(value) = raw.get("caps_mode") {
        next.caps_mode = value
            .as_str()
            .and_then(CapsMode::parse)
            .ok_or_else(|| bad("unknown caps_mode"))?;
    }
    Ok((text, next.validated()))
}

fn set_int(s: &mut Settings, name: &str, value: i64) {
    match name {
        "speed_ms" => s.speed_ms = value,
        "delay_ms" => s.delay_ms = value,
        "loop_count" => s.loop_count = value,
        "human_jitter_pct" => s.human_jitter_pct = value,
        "start_delay_ms" => s.start_delay_ms = value,
        _ => unreachable!("not in INT_SETTINGS: {name}"),
    }
}

fn set_bool(s: &mut Settings, name: &str, value: bool) {
    match name {
        "paste_mode" => s.paste_mode = value,
        "focus_guard" => s.focus_guard = value,
        "start_delay_enabled" => s.start_delay_enabled = value,
        _ => unreachable!("not in BOOL_SETTINGS: {name}"),
    }
}

fn refused(refusal: Refusal) -> RemoteError {
    let status = match refusal {
        Refusal::Standby => 423,
        Refusal::RearmAtPc => 403,
    };
    RemoteError::new(status, refusal.message())
}

/// Auth state and request routing. Thread-safe; the HTTP layer calls [`Remote::handle`].
pub struct Remote<H: RemoteHost> {
    host: H,
    code: Mutex<String>,
    failures: Mutex<HashMap<String, Vec<Instant>>>,
    last_start_id: Mutex<Option<Value>>,
    last_seen: Mutex<Option<Instant>>,
    // The desktop's master switch and kill lock, mirrored here so a refusal never
    // waits on the desktop app (and comes before the duplicate-request shortcut).
    // One atomic for both, so a reader never sees half of an update.
    arming: AtomicU8,
}

const ARMED: u8 = 1;
const KILL_LOCK: u8 = 2;

impl<H: RemoteHost> Remote<H> {
    pub fn new(host: H, code: String) -> Self {
        Remote {
            host,
            code: Mutex::new(code),
            failures: Mutex::new(HashMap::new()),
            last_start_id: Mutex::new(None),
            last_seen: Mutex::new(None),
            arming: AtomicU8::new(ARMED),
        }
    }

    /// Mirror the desktop's master switch and kill lock.
    pub fn set_arming(&self, armed: bool, kill_lock: bool) {
        let bits = if armed { ARMED } else { 0 } | if kill_lock { KILL_LOCK } else { 0 };
        self.arming.store(bits, Ordering::SeqCst);
    }

    fn check(&self, action: &str) -> Result<(), RemoteError> {
        let bits = self.arming.load(Ordering::SeqCst);
        arming::check(
            action,
            bits & ARMED != 0,
            bits & KILL_LOCK != 0,
            Source::Phone,
        )
        .map_err(refused)
    }

    /// Install a new pairing code and forget lockouts, the last start id and last-seen time.
    pub fn reset(&self, code: String) {
        *self.code.lock().unwrap_or_else(|e| e.into_inner()) = code;
        self.failures
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clear();
        *self.last_start_id.lock().unwrap_or_else(|e| e.into_inner()) = None;
        *self.last_seen.lock().unwrap_or_else(|e| e.into_inner()) = None;
    }

    /// Time since the last request that passed authorization, if any.
    pub fn last_seen_age(&self) -> Option<Duration> {
        self.last_seen
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .map(|t| t.elapsed())
    }

    pub fn code(&self) -> String {
        self.code.lock().unwrap_or_else(|e| e.into_inner()).clone()
    }

    pub fn host(&self) -> &H {
        &self.host
    }

    /// Answer one request with (HTTP status, JSON reply).
    pub fn handle(
        &self,
        method: &str,
        path: &str,
        client_ip: &str,
        authorization: Option<&str>,
        body: &[u8],
    ) -> (u16, Value) {
        match self.route(method, path, client_ip, authorization, body) {
            Ok(reply) => (200, reply),
            Err(e) => (e.status, json!({ "error": e.message })),
        }
    }

    fn route(
        &self,
        method: &str,
        path: &str,
        client_ip: &str,
        authorization: Option<&str>,
        body: &[u8],
    ) -> Result<Value, RemoteError> {
        if !is_local_address(client_ip) {
            return Err(RemoteError::new(
                403,
                "only devices on your local network can connect",
            ));
        }
        self.authorize(client_ip, authorization)?;

        if method == "GET" && path == "/api/status" {
            return Ok(self.host.status());
        }
        let command = path.strip_prefix("/api/").unwrap_or(path);
        if method != "POST" || !COMMANDS.contains(&command) {
            return Err(RemoteError::new(404, "not found"));
        }
        if body.len() > MAX_BODY_BYTES {
            return Err(RemoteError::new(413, "text is too long"));
        }
        let payload: Value = if body.is_empty() {
            json!({})
        } else {
            serde_json::from_slice(body)
                .map_err(|_| RemoteError::new(400, "body is not valid JSON"))?
        };

        match command {
            "start" => self.start(&payload),
            "arm" => {
                let armed = payload
                    .get("armed")
                    .and_then(Value::as_bool)
                    .ok_or_else(|| RemoteError::new(400, "armed must be true or false"))?;
                self.check(if armed { "arm" } else { "disarm" })?;
                self.host.command("arm", json!({ "armed": armed }))
            }
            _ => {
                self.check(command)?;
                self.host.command(command, json!({}))
            }
        }
    }

    fn start(&self, payload: &Value) -> Result<Value, RemoteError> {
        // Standby is checked before the duplicate shortcut: a replayed id must not
        // answer "ok" while Auto Typer is disarmed.
        self.check("start")?;
        let request_id = payload.get("request_id").filter(|v| !v.is_null()).cloned();
        if let Some(id) = &request_id {
            if self
                .last_start_id
                .lock()
                .map(|last| last.as_ref() == Some(id))
                .unwrap_or(false)
            {
                return Ok(json!({ "ok": true, "duplicate": true }));
            }
        }
        let (text, settings) = parse_start(payload, &self.host.settings())?;
        let args = json!({ "text": text, "settings": settings });
        let reply = self.host.command("start", args)?;
        if let Ok(mut last) = self.last_start_id.lock() {
            *last = request_id;
        }
        Ok(reply)
    }

    fn authorize(&self, client_ip: &str, authorization: Option<&str>) -> Result<(), RemoteError> {
        let now = Instant::now();
        let mut failures = self.failures.lock().unwrap_or_else(|e| e.into_inner());
        let recent: Vec<Instant> = failures
            .get(client_ip)
            .map(|times| {
                times
                    .iter()
                    .copied()
                    .filter(|t| now.duration_since(*t) < FAILURE_WINDOW)
                    .collect()
            })
            .unwrap_or_default();
        if recent.len() >= MAX_FAILURES {
            failures.insert(client_ip.to_string(), recent);
            return Err(RemoteError::new(
                429,
                "too many wrong codes, try again in a minute",
            ));
        }
        let raw = authorization.unwrap_or("");
        let supplied = raw
            .strip_prefix("Bearer ")
            .unwrap_or(raw)
            .trim()
            .to_uppercase();
        let mut recent = recent;
        let code = self.code();
        // Before the first start() there is no code; "" must never authorize.
        if code.is_empty() || !constant_time_eq(supplied.as_bytes(), code.as_bytes()) {
            recent.push(now);
            failures.insert(client_ip.to_string(), recent);
            return Err(RemoteError::new(401, "wrong pairing code"));
        }
        failures.insert(client_ip.to_string(), recent);
        drop(failures);
        *self.last_seen.lock().unwrap_or_else(|e| e.into_inner()) = Some(now);
        Ok(())
    }
}

/// Compare without an early exit on the first differing byte.
fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

/// Busy reply used by hosts that cannot answer in time.
pub fn busy() -> RemoteError {
    RemoteError::new(503, BUSY_MESSAGE)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Mutex as StdMutex;

    struct Fake {
        calls: StdMutex<Vec<(String, Value)>>,
    }

    impl RemoteHost for Fake {
        fn status(&self) -> Value {
            json!({"version": 1, "phase": "ready"})
        }
        fn settings(&self) -> Settings {
            Settings::default()
        }
        fn command(&self, name: &str, args: Value) -> Result<Value, RemoteError> {
            self.calls.lock().unwrap().push((name.into(), args));
            Ok(json!({"ok": true}))
        }
    }

    const CODE: &str = "K7Q2M9XD";
    const LAN: &str = "192.168.1.20";

    fn remote() -> Remote<Fake> {
        Remote::new(
            Fake {
                calls: StdMutex::new(vec![]),
            },
            CODE.into(),
        )
    }

    fn auth() -> Option<&'static str> {
        Some("Bearer K7Q2M9XD")
    }

    fn post(r: &Remote<Fake>, path: &str, body: &str) -> (u16, Value) {
        r.handle("POST", path, LAN, auth(), body.as_bytes())
    }

    #[test]
    fn empty_code_never_authorizes() {
        let r = Remote::new(
            Fake {
                calls: StdMutex::new(vec![]),
            },
            String::new(),
        );
        assert_eq!(r.handle("GET", "/api/status", LAN, None, b"").0, 401);
        assert_eq!(
            r.handle("GET", "/api/status", LAN, Some("Bearer "), b"").0,
            401
        );
    }

    #[test]
    fn status_needs_the_pairing_code() {
        let r = remote();
        assert_eq!(r.handle("GET", "/api/status", LAN, None, b"").0, 401);
        assert_eq!(
            r.handle("GET", "/api/status", LAN, Some("Bearer WRONGCOD"), b"")
                .0,
            401
        );
        assert_eq!(
            r.handle("GET", "/api/status", LAN, Some("Bearer k7q2m9xd"), b""),
            (200, json!({"version": 1, "phase": "ready"}))
        );
    }

    #[test]
    fn locks_out_after_five_wrong_codes() {
        let r = remote();
        for _ in 0..5 {
            r.handle("GET", "/api/status", LAN, Some("Bearer WRONGCOD"), b"");
        }
        assert_eq!(r.handle("GET", "/api/status", LAN, auth(), b"").0, 429);
    }

    #[test]
    fn only_local_addresses_connect() {
        let r = remote();
        assert_eq!(
            r.handle("GET", "/api/status", "8.8.8.8", auth(), b"").0,
            403
        );
        assert!(is_local_address("127.0.0.1"));
        assert!(is_local_address("10.1.2.3"));
        assert!(is_local_address("fd00::1"));
        assert!(!is_local_address("2001:4860::1"));
    }

    #[test]
    fn start_merges_and_clamps_settings() {
        let r = remote();
        let body = r#"{"request_id":"r1","text":"hello","settings":{"speed_ms":999999,"caps_mode":"uppercase","paste_mode":true}}"#;
        assert_eq!(post(&r, "/api/start", body), (200, json!({"ok": true})));
        let calls = r.host().calls.lock().unwrap().clone();
        let (name, args) = &calls[0];
        assert_eq!(name, "start");
        assert_eq!(args["text"], "hello");
        assert_eq!(args["settings"]["speed_ms"], 10_000);
        assert_eq!(args["settings"]["caps_mode"], "uppercase");
        assert_eq!(args["settings"]["paste_mode"], true);
        assert_eq!(args["settings"]["delay_ms"], Settings::default().delay_ms);
    }

    #[test]
    fn retried_start_types_once() {
        let r = remote();
        let body = r#"{"request_id":"r1","text":"hello"}"#;
        post(&r, "/api/start", body);
        assert_eq!(
            post(&r, "/api/start", body),
            (200, json!({"ok": true, "duplicate": true}))
        );
        assert_eq!(r.host().calls.lock().unwrap().len(), 1);
    }

    #[test]
    fn invalid_starts_are_rejected_without_a_command() {
        let r = remote();
        for body in [
            r#"{"text":"   "}"#,
            r#"{"text":"hi","settings":{"caps_mode":"shouting"}}"#,
            r#"{"text":"hi","settings":{"speed_ms":"fast"}}"#,
            r#"{"text":"hi","settings":{"speed_ms":5.5}}"#,
            r#"{"text":"hi","settings":{"paste_mode":"yes"}}"#,
            "not json",
        ] {
            assert_eq!(post(&r, "/api/start", body).0, 400, "{body}");
        }
        assert!(r.host().calls.lock().unwrap().is_empty());
    }

    #[test]
    fn oversized_text_is_rejected() {
        let r = remote();
        let body = format!(r#"{{"text":"{}"}}"#, "x".repeat(MAX_BODY_BYTES));
        assert_eq!(post(&r, "/api/start", &body).0, 413);
        assert!(r.host().calls.lock().unwrap().is_empty());
    }

    #[test]
    fn commands_and_unknown_paths() {
        let r = remote();
        assert_eq!(post(&r, "/api/pause", "").0, 200);
        assert_eq!(post(&r, "/api/nope", "").0, 404);
        assert_eq!(r.handle("GET", "/api/start", LAN, auth(), b"").0, 404);
    }

    #[test]
    fn pair_uri_format() {
        assert_eq!(
            pair_uri("192.168.1.5", 8765, CODE),
            "autotyper://pair?host=192.168.1.5&port=8765&code=K7Q2M9XD&v=1"
        );
    }

    #[test]
    fn code_uses_the_alphabet_and_length() {
        let code = make_code();
        assert_eq!(code.len(), CODE_LENGTH);
        assert!(code.bytes().all(|b| CODE_ALPHABET.contains(&b)));
    }

    #[test]
    fn standby_refuses_typing_even_for_a_repeated_request() {
        let r = remote();
        let body = r#"{"request_id":"r1","text":"hello"}"#;
        assert_eq!(post(&r, "/api/start", body).0, 200);
        r.set_arming(false, false);
        assert_eq!(post(&r, "/api/start", body).0, 423); // not {"duplicate": true}
        assert_eq!(post(&r, "/api/resume", "").0, 423);
        assert_eq!(r.host().calls.lock().unwrap().len(), 1);
    }

    #[test]
    fn stopping_works_on_standby() {
        let r = remote();
        r.set_arming(false, true);
        for path in ["/api/stop", "/api/pause", "/api/kill"] {
            assert_eq!(post(&r, path, "").0, 200, "{path}");
        }
        let names: Vec<String> = r
            .host()
            .calls
            .lock()
            .unwrap()
            .iter()
            .map(|(n, _)| n.clone())
            .collect();
        assert_eq!(names, vec!["stop", "pause", "kill"]);
    }

    #[test]
    fn the_phone_cannot_re_arm_after_a_kill() {
        let r = remote();
        r.set_arming(false, true);
        assert_eq!(post(&r, "/api/arm", r#"{"armed":true}"#).0, 403);
        assert_eq!(post(&r, "/api/arm", r#"{"armed":false}"#).0, 200);
        r.set_arming(false, false);
        assert_eq!(post(&r, "/api/arm", r#"{"armed":true}"#).0, 200);
        assert_eq!(post(&r, "/api/arm", r#"{}"#).0, 400);
        let calls = r.host().calls.lock().unwrap().clone();
        assert_eq!(
            calls,
            vec![
                ("arm".to_string(), json!({"armed": false})),
                ("arm".to_string(), json!({"armed": true})),
            ]
        );
    }

    #[test]
    fn start_accepts_the_start_delay() {
        let r = remote();
        let body =
            r#"{"text":"hi","settings":{"start_delay_ms":1500,"start_delay_enabled":false}}"#;
        assert_eq!(post(&r, "/api/start", body).0, 200);
        let calls = r.host().calls.lock().unwrap().clone();
        assert_eq!(calls[0].1["settings"]["start_delay_ms"], 1500);
        assert_eq!(calls[0].1["settings"]["start_delay_enabled"], false);
        let bad = r#"{"text":"hi","settings":{"start_delay_enabled":"no"}}"#;
        assert_eq!(post(&r, "/api/start", bad).0, 400);
    }
}
