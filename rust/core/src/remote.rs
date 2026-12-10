//! Phone-remote commands (protocol v2): validation, the master switch, duplicate starts.
//!
//! The transport (WebSocket, handshake, encryption) lives in `server.rs`; this module answers one
//! decrypted message at a time. docs/remote-protocol.md documents every message.

use std::collections::{HashMap, VecDeque};
use std::net::IpAddr;
use std::sync::atomic::{AtomicU8, Ordering};
use std::sync::Mutex;

use serde_json::{json, Map, Value};

use crate::arming::{self, Refusal, Source};
use crate::config::Settings;
use crate::keys::CapsMode;
use crate::pairing::Device;

pub const PROTOCOL_VERSION: u32 = 2;
pub const DEFAULT_PORT: u16 = 8765;
/// The longest text a phone may send, in UTF-8 bytes.
pub const MAX_TEXT_BYTES: usize = 256 * 1024;

const INT_SETTINGS: [&str; 5] = [
    "speed_ms",
    "delay_ms",
    "loop_count",
    "human_jitter_pct",
    "start_delay_ms",
];
const BOOL_SETTINGS: [&str; 3] = ["paste_mode", "focus_guard", "start_delay_enabled"];
/// Start request ids remembered per device, so a retried start types once.
const RECENT_STARTS: usize = 16;

/// A refusal sent back to the phone as `ack {ok: false, error: code, message}`.
#[derive(Debug, Clone, PartialEq)]
pub struct RemoteError {
    pub code: &'static str,
    pub message: String,
}

impl RemoteError {
    pub fn new(code: &'static str, message: impl Into<String>) -> Self {
        RemoteError {
            code,
            message: message.into(),
        }
    }
}

/// The PC app answered too slowly (e.g. a dialog was open).
pub fn busy() -> RemoteError {
    RemoteError::new("busy", "the PC app is busy, try again")
}

/// What the remote needs from the desktop app.
pub trait RemoteHost: Send + Sync {
    fn status(&self) -> Value;
    fn settings(&self) -> Settings;
    /// Run a command on the desktop: `start` (`{text, settings}`), `pause`, `resume`, `stop`,
    /// `arm` (`{armed}`). Returns the reply or a refusal.
    fn command(&self, name: &str, args: Value) -> Result<Value, RemoteError>;
    /// The kill switch, at once and without waiting for the desktop's window.
    fn kill(&self);
    /// Ask the user whether this phone may control the PC. May block while the user decides.
    fn approve_device(&self, name: &str, ip: &str) -> bool;
    /// Save a newly enrolled device (with its key) before the phone is told it. False = not saved.
    fn device_enrolled(&self, device: &Device) -> bool;
    /// A device logged in with its key for the first time.
    fn device_activated(&self, _id: &str) {}
}

/// Whether a client address is on a private, link-local or loopback network.
pub fn is_local_address(raw: &str) -> bool {
    match raw.parse::<IpAddr>() {
        Ok(IpAddr::V4(v4)) => v4.is_private() || v4.is_loopback() || v4.is_link_local(),
        Ok(IpAddr::V6(v6)) => match v6.to_ipv4_mapped() {
            Some(v4) => is_local_address(&v4.to_string()),
            None => {
                let first = v6.segments()[0];
                v6.is_loopback() || (first & 0xfe00) == 0xfc00 || (first & 0xffc0) == 0xfe80
            }
        },
        Err(_) => false,
    }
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

/// The message's `text`: a non-blank string of at most [`MAX_TEXT_BYTES`].
pub fn parse_text(payload: &Value) -> Result<String, RemoteError> {
    let text = match payload.get("text") {
        Some(Value::String(t)) if !t.trim().is_empty() => t.clone(),
        _ => {
            return Err(RemoteError::new(
                "invalid",
                "text must be a non-empty string",
            ))
        }
    };
    if text.len() > MAX_TEXT_BYTES {
        return Err(RemoteError::new("too_long", "text is over 256 KB"));
    }
    Ok(text)
}

/// Validate a start message. Returns the text and the merged, clamped settings.
pub fn parse_start(payload: &Value, current: &Settings) -> Result<(String, Settings), RemoteError> {
    let bad = |msg: &str| RemoteError::new("invalid", msg);
    let object = payload
        .as_object()
        .ok_or_else(|| bad("the message must be a JSON object"))?;
    let text = parse_text(payload)?;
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
    RemoteError::new(refusal.code(), refusal.message())
}

const ARMED: u8 = 1;
const KILL_LOCK: u8 = 2;

/// Answers the phone's commands. Thread-safe: every connection calls [`Commands::handle`].
pub struct Commands<H: RemoteHost> {
    host: H,
    // The desktop's master switch and kill lock, mirrored so a refusal never waits on the
    // desktop app (and comes before the duplicate-start shortcut). One atomic for both.
    arming: AtomicU8,
    recent_starts: Mutex<HashMap<String, VecDeque<Value>>>,
}

impl<H: RemoteHost> Commands<H> {
    pub fn new(host: H) -> Self {
        Commands {
            host,
            arming: AtomicU8::new(ARMED),
            recent_starts: Mutex::new(HashMap::new()),
        }
    }

    pub fn host(&self) -> &H {
        &self.host
    }

    /// Mirror the desktop's master switch and kill lock.
    pub fn set_arming(&self, armed: bool, kill_lock: bool) {
        let bits = if armed { ARMED } else { 0 } | if kill_lock { KILL_LOCK } else { 0 };
        self.arming.store(bits, Ordering::SeqCst);
    }

    pub fn arming(&self) -> (bool, bool) {
        let bits = self.arming.load(Ordering::SeqCst);
        (bits & ARMED != 0, bits & KILL_LOCK != 0)
    }

    fn check(&self, action: &str) -> Result<(), RemoteError> {
        let (armed, kill_lock) = self.arming();
        arming::check(action, armed, kill_lock, Source::Phone).map_err(refused)
    }

    /// Answer one decrypted message from `device_id`: an `ack` (or `pong`).
    pub fn handle(&self, device_id: &str, message: &Value) -> Value {
        let kind = message.get("type").and_then(Value::as_str).unwrap_or("");
        if kind == "ping" {
            return json!({ "type": "pong" });
        }
        let reference = message
            .get("request_id")
            .filter(|v| !v.is_null())
            .cloned()
            .unwrap_or_else(|| json!(kind));
        let result = match kind {
            "start" => self.start(device_id, message),
            "clipboard" => self.clipboard(device_id, message),
            "pause" | "resume" | "stop" => self
                .check(kind)
                .and_then(|()| self.host.command(kind, json!({}))),
            "kill" => {
                self.host.kill();
                Ok(json!({}))
            }
            "arm" => match message.get("armed").and_then(Value::as_bool) {
                Some(armed) => self
                    .check(if armed { "arm" } else { "disarm" })
                    .and_then(|()| self.host.command("arm", json!({ "armed": armed }))),
                None => Err(RemoteError::new("invalid", "armed must be true or false")),
            },
            _ => Err(RemoteError::new(
                "unsupported",
                format!("unknown message {kind:?}"),
            )),
        };
        match result {
            Ok(reply) => {
                let mut ack = json!({ "type": "ack", "ref": reference, "ok": true });
                if reply.get("duplicate") == Some(&Value::Bool(true)) {
                    ack["duplicate"] = Value::Bool(true);
                }
                ack
            }
            Err(e) => json!({
                "type": "ack", "ref": reference, "ok": false, "error": e.code, "message": e.message,
            }),
        }
    }

    fn start(&self, device_id: &str, message: &Value) -> Result<Value, RemoteError> {
        // Standby first: a replayed id must not answer "ok" while Auto Typer is disarmed.
        self.check("start")?;
        self.once(device_id, message, || {
            let (text, settings) = parse_start(message, &self.host.settings())?;
            self.host
                .command("start", json!({ "text": text, "settings": settings }))
        })
    }

    /// Text from the phone's clipboard. `clipboard` puts it on the PC's clipboard and `load` into
    /// the text box (both work on Standby); `type` also starts typing, so it is gated like `start`.
    fn clipboard(&self, device_id: &str, message: &Value) -> Result<Value, RemoteError> {
        let mode = message.get("mode").and_then(Value::as_str).unwrap_or("");
        if !matches!(mode, "clipboard" | "load" | "type") {
            return Err(RemoteError::new(
                "invalid",
                "mode must be clipboard, load or type",
            ));
        }
        if mode == "type" {
            self.check("start")?;
        }
        self.once(device_id, message, || {
            let text = parse_text(message)?;
            self.host
                .command("clipboard", json!({ "text": text, "mode": mode }))
        })
    }

    /// Run `action` unless this device already sent the same `request_id` (a retry after a lost
    /// ack): then answer `{duplicate: true}` without running it again.
    fn once(
        &self,
        device_id: &str,
        message: &Value,
        action: impl FnOnce() -> Result<Value, RemoteError>,
    ) -> Result<Value, RemoteError> {
        let request_id = message.get("request_id").filter(|v| !v.is_null()).cloned();
        if let Some(id) = &request_id {
            let recent = self.recent_starts.lock().unwrap_or_else(|e| e.into_inner());
            if recent.get(device_id).is_some_and(|ids| ids.contains(id)) {
                return Ok(json!({ "duplicate": true }));
            }
        }
        let reply = action()?;
        if let Some(id) = request_id {
            let mut recent = self.recent_starts.lock().unwrap_or_else(|e| e.into_inner());
            let ids = recent.entry(device_id.to_string()).or_default();
            ids.push_back(id);
            while ids.len() > RECENT_STARTS {
                ids.pop_front();
            }
        }
        Ok(reply)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[derive(Default)]
    struct Fake {
        calls: Mutex<Vec<(String, Value)>>,
        kills: Mutex<u32>,
    }

    impl RemoteHost for Fake {
        fn status(&self) -> Value {
            json!({"phase": "ready"})
        }
        fn settings(&self) -> Settings {
            Settings::default()
        }
        fn command(&self, name: &str, args: Value) -> Result<Value, RemoteError> {
            self.calls.lock().unwrap().push((name.into(), args));
            Ok(json!({"ok": true}))
        }
        fn kill(&self) {
            *self.kills.lock().unwrap() += 1;
        }
        fn approve_device(&self, _name: &str, _ip: &str) -> bool {
            true
        }
        fn device_enrolled(&self, _device: &Device) -> bool {
            true
        }
    }

    fn commands() -> Commands<Fake> {
        Commands::new(Fake::default())
    }

    fn names(c: &Commands<Fake>) -> Vec<String> {
        c.host()
            .calls
            .lock()
            .unwrap()
            .iter()
            .map(|(n, _)| n.clone())
            .collect()
    }

    #[test]
    fn start_merges_and_clamps_settings() {
        let c = commands();
        let ack = c.handle(
            "phone",
            &json!({"type": "start", "request_id": "r1", "text": "hello",
                    "settings": {"speed_ms": 999_999, "caps_mode": "uppercase", "start_delay_ms": 1500}}),
        );
        assert_eq!(ack, json!({"type": "ack", "ref": "r1", "ok": true}));
        let calls = c.host().calls.lock().unwrap().clone();
        assert_eq!(calls[0].1["settings"]["speed_ms"], 10_000);
        assert_eq!(calls[0].1["settings"]["caps_mode"], "uppercase");
        assert_eq!(calls[0].1["settings"]["start_delay_ms"], 1500);
    }

    #[test]
    fn a_retried_start_types_once_per_device() {
        let c = commands();
        let start = json!({"type": "start", "request_id": "r1", "text": "hello"});
        c.handle("phone", &start);
        let again = c.handle("phone", &start);
        assert_eq!(again["duplicate"], true);
        c.handle("other phone", &start); // another device's ids are its own
        assert_eq!(names(&c), vec!["start", "start"]);
    }

    #[test]
    fn standby_refuses_typing_even_for_a_repeated_start() {
        let c = commands();
        let start = json!({"type": "start", "request_id": "r1", "text": "hello"});
        c.handle("phone", &start);
        c.set_arming(false, false);
        let ack = c.handle("phone", &start);
        assert_eq!(
            (ack["ok"].clone(), ack["error"].clone()),
            (json!(false), json!("standby"))
        );
        assert_eq!(
            c.handle("phone", &json!({"type": "resume"}))["error"],
            "standby"
        );
    }

    #[test]
    fn kill_stop_and_pause_always_work_and_kill_goes_straight_to_the_host() {
        let c = commands();
        c.set_arming(false, true);
        for kind in ["stop", "pause", "kill"] {
            assert_eq!(
                c.handle("phone", &json!({"type": kind}))["ok"],
                true,
                "{kind}"
            );
        }
        assert_eq!(names(&c), vec!["stop", "pause"]);
        assert_eq!(*c.host().kills.lock().unwrap(), 1);
    }

    #[test]
    fn the_phone_cannot_re_arm_after_a_kill() {
        let c = commands();
        c.set_arming(false, true);
        assert_eq!(
            c.handle("p", &json!({"type": "arm", "armed": true}))["error"],
            "rearm_at_pc"
        );
        assert_eq!(
            c.handle("p", &json!({"type": "arm", "armed": false}))["ok"],
            true
        );
        c.set_arming(false, false);
        assert_eq!(
            c.handle("p", &json!({"type": "arm", "armed": true}))["ok"],
            true
        );
        assert_eq!(c.handle("p", &json!({"type": "arm"}))["error"], "invalid");
    }

    #[test]
    fn invalid_or_oversized_starts_never_reach_the_desktop() {
        let c = commands();
        for message in [
            json!({"type": "start", "text": "   "}),
            json!({"type": "start", "text": "hi", "settings": {"caps_mode": "shouting"}}),
            json!({"type": "start", "text": "hi", "settings": {"speed_ms": "fast"}}),
            json!({"type": "start", "text": "hi", "settings": {"speed_ms": 5.5}}),
            json!({"type": "start", "text": "hi", "settings": {"paste_mode": "yes"}}),
        ] {
            assert_eq!(c.handle("p", &message)["error"], "invalid", "{message}");
        }
        let long = json!({"type": "start", "text": "x".repeat(MAX_TEXT_BYTES + 1)});
        assert_eq!(c.handle("p", &long)["error"], "too_long");
        assert!(names(&c).is_empty());
    }

    #[test]
    fn ping_and_unknown_messages() {
        let c = commands();
        assert_eq!(
            c.handle("p", &json!({"type": "ping"})),
            json!({"type": "pong"})
        );
        assert_eq!(
            c.handle("p", &json!({"type": "teleport"}))["error"],
            "unsupported"
        );
    }

    #[test]
    fn clipboard_modes_reach_the_desktop_and_only_typing_obeys_standby() {
        let c = commands();
        let clip = |mode: &str, id: &str| json!({"type": "clipboard", "request_id": id, "text": "hi", "mode": mode});
        for mode in ["clipboard", "load", "type"] {
            assert_eq!(c.handle("p", &clip(mode, mode))["ok"], true, "{mode}");
        }
        assert_eq!(c.handle("p", &clip("load", "load"))["duplicate"], true);
        let calls = c.host().calls.lock().unwrap().clone();
        assert_eq!(calls.len(), 3);
        assert_eq!(
            calls[2],
            ("clipboard".into(), json!({"text": "hi", "mode": "type"}))
        );

        c.set_arming(false, false);
        assert_eq!(c.handle("p", &clip("type", "t2"))["error"], "standby");
        assert_eq!(c.handle("p", &clip("clipboard", "c2"))["ok"], true);
        assert_eq!(c.handle("p", &clip("paste", "x"))["error"], "invalid");
        let blank = json!({"type": "clipboard", "text": "  ", "mode": "load"});
        assert_eq!(c.handle("p", &blank)["error"], "invalid");
    }

    #[test]
    fn only_local_addresses_are_allowed() {
        assert!(is_local_address("127.0.0.1"));
        assert!(is_local_address("192.168.1.20"));
        assert!(is_local_address("::ffff:192.168.1.20"));
        assert!(is_local_address("fd00::1"));
        assert!(!is_local_address("8.8.8.8"));
        assert!(!is_local_address("::ffff:8.8.8.8"));
        assert!(!is_local_address("2001:4860::1"));
    }
}
