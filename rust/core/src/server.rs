//! The phone remote's transport (protocol v2): WebSocket connections on the LAN, each running
//! the encrypted handshake from `protocol.rs`, then exchanging sealed JSON messages.
//!
//! One thread accepts (a nonblocking listener polled every [`POLL`], so `stop` never hangs), and
//! one thread serves each connection, also nonblocking: reads, status pushes and shutdown are all
//! noticed within a poll. Limits: a 5 s handshake deadline, at most 2 unauthenticated connections
//! per address and 8 in total, one session per device, lockout after repeated bad handshakes.

use std::collections::{HashMap, VecDeque};
use std::io::ErrorKind;
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use serde_json::{json, Value};
use tungstenite::handshake::server::{ErrorResponse, Request, Response};
use tungstenite::handshake::HandshakeError;
use tungstenite::protocol::frame::coding::CloseCode;
use tungstenite::protocol::{CloseFrame, WebSocketConfig};
use tungstenite::{Message, WebSocket};

use crate::discovery::Advert;
use crate::pairing::{Device, Registry};
use crate::protocol::{self, Hello, Peer, Reject, Session};
use crate::remote::{is_local_address, Commands, RemoteHost, DEFAULT_PORT, MAX_TEXT_BYTES};

const POLL: Duration = Duration::from_millis(10);
const HANDSHAKE_DEADLINE: Duration = Duration::from_secs(5);
/// Close a session that sent no authenticated frame for this long (the phone pings every 15 s).
const IDLE_LIMIT: Duration = Duration::from_secs(45);
const MAX_CONNECTIONS: usize = 8;
const MAX_PRE_AUTH_PER_IP: usize = 2;
const MAX_FAILURES: usize = 5;
const FAILURE_WINDOW: Duration = Duration::from_secs(60);
const MAX_TRACKED_IPS: usize = 256;
/// Status updates go out at most this often per connection.
const STATUS_INTERVAL: Duration = Duration::from_millis(100);
/// Room for the largest text plus JSON escaping and frame overhead.
const MAX_MESSAGE: usize = MAX_TEXT_BYTES + 64 * 1024;
pub const PATH: &str = "/v2";

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

struct Conn {
    ip: String,
    device: Option<String>,
    close: Arc<AtomicBool>,
}

struct Shared<H: RemoteHost> {
    commands: Commands<H>,
    registry: Mutex<Registry>,
    pc_id: String,
    conns: Mutex<HashMap<u64, Conn>>,
    failures: Mutex<HashMap<String, VecDeque<Instant>>>,
    /// The latest status JSON and a version that changes with it.
    status: Mutex<(u64, String)>,
    next_conn: AtomicU64,
    /// An enrollment is waiting for the user's approval (one at a time).
    approving: AtomicBool,
    stop: AtomicBool,
}

impl<H: RemoteHost> Shared<H> {
    fn locked_out(&self, ip: &str, now: Instant) -> bool {
        let mut failures = lock(&self.failures);
        let Some(times) = failures.get_mut(ip) else {
            return false;
        };
        while times
            .front()
            .is_some_and(|t| now.duration_since(*t) >= FAILURE_WINDOW)
        {
            times.pop_front();
        }
        times.len() >= MAX_FAILURES
    }

    /// Only failed proofs of a secret count: never dropped connections or unknown devices.
    fn record_failure(&self, ip: &str, now: Instant) {
        let mut failures = lock(&self.failures);
        if !failures.contains_key(ip) && failures.len() >= MAX_TRACKED_IPS {
            let oldest = failures
                .iter()
                .min_by_key(|(_, times)| times.back().copied())
                .map(|(ip, _)| ip.clone());
            if let Some(oldest) = oldest {
                failures.remove(&oldest);
            }
        }
        failures.entry(ip.to_string()).or_default().push_back(now);
    }

    fn status(&self) -> (u64, String) {
        lock(&self.status).clone()
    }
}

struct Worker {
    port: u16,
    accept: JoinHandle<()>,
    connections: Arc<Mutex<Vec<JoinHandle<()>>>>,
    /// The mDNS advert; None on a loopback bind (tests) or where multicast fails.
    advert: Option<Advert>,
}

/// The phone remote server. Created stopped; [`RemoteServer::start`] listens.
pub struct RemoteServer<H: RemoteHost + 'static> {
    shared: Arc<Shared<H>>,
    worker: Option<Worker>,
}

impl<H: RemoteHost + 'static> RemoteServer<H> {
    pub fn new(host: H, pc_id: String, devices: Vec<Device>) -> Self {
        RemoteServer {
            shared: Arc::new(Shared {
                commands: Commands::new(host),
                registry: Mutex::new(Registry::new(devices)),
                pc_id,
                conns: Mutex::new(HashMap::new()),
                failures: Mutex::new(HashMap::new()),
                status: Mutex::new((0, "{}".to_string())),
                next_conn: AtomicU64::new(1),
                approving: AtomicBool::new(false),
                stop: AtomicBool::new(false),
            }),
            worker: None,
        }
    }

    pub fn commands(&self) -> &Commands<H> {
        &self.shared.commands
    }

    pub fn pc_id(&self) -> &str {
        &self.shared.pc_id
    }

    pub fn running(&self) -> bool {
        self.worker.is_some()
    }

    pub fn port(&self) -> u16 {
        self.worker.as_ref().map(|w| w.port).unwrap_or(0)
    }

    /// Listen on `host:port` (falling back to a free port if it's taken).
    pub fn start(&mut self, host: &str, port: u16) -> Result<(), String> {
        self.stop();
        let listener = TcpListener::bind((host, port))
            .or_else(|_| TcpListener::bind((host, 0)))
            .map_err(|e| e.to_string())?;
        listener.set_nonblocking(true).map_err(|e| e.to_string())?;
        let bound = listener
            .local_addr()
            .map(|a| a.port())
            .unwrap_or(DEFAULT_PORT);
        self.shared.stop.store(false, Ordering::SeqCst);
        let connections = Arc::new(Mutex::new(Vec::new()));
        let accept = {
            let shared = Arc::clone(&self.shared);
            let connections = Arc::clone(&connections);
            thread::Builder::new()
                .name("remote-accept".into())
                .spawn(move || accept_loop(&listener, &shared, &connections))
                .map_err(|e| e.to_string())?
        };
        // Advertise only on a LAN-facing bind: tests on 127.0.0.1 must stay quiet.
        let lan = host
            .parse::<std::net::IpAddr>()
            .map_or(true, |ip| !ip.is_loopback());
        let advert = if lan {
            let name = self.shared.commands.host().settings().pc_name;
            Advert::start(&name, &self.shared.pc_id, bound).ok()
        } else {
            None
        };
        self.worker = Some(Worker {
            port: bound,
            accept,
            connections,
            advert,
        });
        Ok(())
    }

    /// Stop listening and close every connection; returns once all threads have ended.
    pub fn stop(&mut self) {
        let Some(worker) = self.worker.take() else {
            return;
        };
        drop(worker.advert); // say goodbye on the LAN first
        self.shared.stop.store(true, Ordering::SeqCst);
        let _ = worker.accept.join();
        let handles: Vec<_> = lock(&worker.connections).drain(..).collect();
        for handle in handles {
            let _ = handle.join();
        }
        lock(&self.shared.conns).clear();
    }

    /// A handle for everything but start and stop, usable from any thread at any time.
    pub fn handle(&self) -> ServerHandle<H> {
        ServerHandle {
            shared: Arc::clone(&self.shared),
        }
    }

    pub fn begin_enrollment(&self) -> String {
        self.handle().begin_enrollment()
    }

    pub fn cancel_enrollment(&self) {
        self.handle().cancel_enrollment();
    }

    pub fn set_devices(&self, devices: Vec<Device>) {
        self.handle().set_devices(devices);
    }

    pub fn devices(&self) -> Vec<Device> {
        self.handle().devices()
    }

    pub fn revoke(&self, device_id: &str) -> bool {
        self.handle().revoke(device_id)
    }

    pub fn publish(&self, status_json: String) {
        self.handle().publish(status_json);
    }

    pub fn set_arming(&self, armed: bool, kill_lock: bool) {
        self.handle().set_arming(armed, kill_lock);
    }
}

/// Everything but start and stop, without borrowing the server: it never waits for `stop` (safe
/// inside the global-hotkey callback, which mirrors the master switch here).
pub struct ServerHandle<H: RemoteHost + 'static> {
    shared: Arc<Shared<H>>,
}

impl<H: RemoteHost + 'static> Clone for ServerHandle<H> {
    fn clone(&self) -> Self {
        ServerHandle {
            shared: Arc::clone(&self.shared),
        }
    }
}

impl<H: RemoteHost + 'static> ServerHandle<H> {
    pub fn pc_id(&self) -> String {
        self.shared.pc_id.clone()
    }

    /// Open a new one-time enrollment code (canonical form) for pairing a phone.
    pub fn begin_enrollment(&self) -> String {
        lock(&self.shared.registry).begin_enrollment(Instant::now())
    }

    pub fn cancel_enrollment(&self) {
        lock(&self.shared.registry).cancel_enrollment();
    }

    /// Replace the paired devices (as loaded from disk).
    pub fn set_devices(&self, devices: Vec<Device>) {
        *lock(&self.shared.registry) = Registry::new(devices);
    }

    pub fn devices(&self) -> Vec<Device> {
        lock(&self.shared.registry).devices().to_vec()
    }

    /// Forget a device and close its open sessions. Returns true if it was paired.
    pub fn revoke(&self, device_id: &str) -> bool {
        let revoked = lock(&self.shared.registry).revoke(device_id);
        for conn in lock(&self.shared.conns).values() {
            if conn.device.as_deref() == Some(device_id) {
                conn.close.store(true, Ordering::SeqCst);
            }
        }
        revoked
    }

    /// Phones currently connected with a device key (device ids).
    pub fn connected(&self) -> Vec<String> {
        lock(&self.shared.conns)
            .values()
            .filter_map(|c| c.device.clone())
            .collect()
    }

    /// The desktop's status changed: push it to every connected phone.
    pub fn publish(&self, status_json: String) {
        let mut status = lock(&self.shared.status);
        if status.1 != status_json {
            *status = (status.0 + 1, status_json);
        }
    }

    pub fn set_arming(&self, armed: bool, kill_lock: bool) {
        self.shared.commands.set_arming(armed, kill_lock);
    }
}

impl<H: RemoteHost + 'static> Drop for RemoteServer<H> {
    fn drop(&mut self) {
        self.stop();
    }
}

fn accept_loop<H: RemoteHost + 'static>(
    listener: &TcpListener,
    shared: &Arc<Shared<H>>,
    connections: &Arc<Mutex<Vec<JoinHandle<()>>>>,
) {
    while !shared.stop.load(Ordering::SeqCst) {
        match listener.accept() {
            Ok((stream, addr)) => admit(stream, addr, shared, connections),
            Err(e) if e.kind() == ErrorKind::WouldBlock => thread::sleep(POLL),
            Err(_) => thread::sleep(POLL),
        }
        lock(connections).retain(|h| !h.is_finished());
    }
}

fn admit<H: RemoteHost + 'static>(
    stream: TcpStream,
    addr: SocketAddr,
    shared: &Arc<Shared<H>>,
    connections: &Arc<Mutex<Vec<JoinHandle<()>>>>,
) {
    let ip = addr.ip().to_string();
    if !is_local_address(&ip) {
        return; // dropped: only devices on the local network
    }
    let id = shared.next_conn.fetch_add(1, Ordering::SeqCst);
    let close = Arc::new(AtomicBool::new(false));
    {
        let mut conns = lock(&shared.conns);
        let pre_auth = conns
            .values()
            .filter(|c| c.ip == ip && c.device.is_none())
            .count();
        if conns.len() >= MAX_CONNECTIONS || pre_auth >= MAX_PRE_AUTH_PER_IP {
            return;
        }
        conns.insert(
            id,
            Conn {
                ip: ip.clone(),
                device: None,
                close: Arc::clone(&close),
            },
        );
    }
    let worker = Arc::clone(shared);
    let spawned = thread::Builder::new()
        .name("remote-conn".into())
        .spawn(move || {
            serve(stream, &ip, id, &close, &worker);
            lock(&worker.conns).remove(&id);
        });
    match spawned {
        Ok(handle) => lock(connections).push(handle),
        // Only when the OS is out of threads: drop this connection.
        Err(_) => {
            lock(&shared.conns).remove(&id);
        }
    }
}

/// The WebSocket upgrade, nonblocking, within the handshake deadline; only on [`PATH`].
fn upgrade(stream: TcpStream, deadline: Instant) -> Option<WebSocket<TcpStream>> {
    stream.set_nonblocking(true).ok()?;
    let _ = stream.set_nodelay(true);
    let check_path = |request: &Request, response: Response| -> Result<Response, ErrorResponse> {
        if request.uri().path() == PATH {
            Ok(response)
        } else {
            let mut refusal = ErrorResponse::new(Some("not found".into()));
            *refusal.status_mut() = tungstenite::http::StatusCode::NOT_FOUND;
            Err(refusal)
        }
    };
    let config = WebSocketConfig::default()
        .max_message_size(Some(MAX_MESSAGE))
        .max_frame_size(Some(MAX_MESSAGE));
    let mut attempt = tungstenite::accept_hdr_with_config(stream, check_path, Some(config));
    loop {
        match attempt {
            Ok(ws) => return Some(ws),
            Err(HandshakeError::Interrupted(mid)) => {
                if Instant::now() >= deadline {
                    return None;
                }
                thread::sleep(POLL);
                attempt = mid.handshake();
            }
            Err(HandshakeError::Failure(_)) => return None,
        }
    }
}

enum State {
    AwaitHello,
    AwaitAuth(Session, Peer),
    Ready(Session, String),
}

fn send_text(ws: &mut WebSocket<TcpStream>, value: &Value) -> bool {
    sent(ws.send(Message::text(value.to_string())))
}

fn send_sealed(ws: &mut WebSocket<TcpStream>, session: &mut Session, value: &Value) -> bool {
    sent(ws.send(Message::binary(session.seal(value.to_string().as_bytes()))))
}

/// A send that only couldn't flush yet is fine: the frame is queued and flushed next poll.
fn sent(result: tungstenite::Result<()>) -> bool {
    match result {
        Ok(()) => true,
        Err(tungstenite::Error::Io(e)) => e.kind() == ErrorKind::WouldBlock,
        Err(_) => false,
    }
}

fn close_with(ws: &mut WebSocket<TcpStream>, code: u16, reason: &str) {
    let _ = ws.close(Some(CloseFrame {
        code: CloseCode::from(code),
        reason: reason.to_string().into(),
    }));
    let until = Instant::now() + Duration::from_millis(200);
    while Instant::now() < until
        && ws.flush().is_err_and(
            |e| matches!(e, tungstenite::Error::Io(ref io) if io.kind() == ErrorKind::WouldBlock),
        )
    {
        thread::sleep(POLL);
    }
}

fn serve<H: RemoteHost>(
    stream: TcpStream,
    ip: &str,
    id: u64,
    close: &AtomicBool,
    shared: &Shared<H>,
) {
    let accepted = Instant::now();
    let Some(mut ws) = upgrade(stream, accepted + HANDSHAKE_DEADLINE) else {
        return;
    };
    let mut state = State::AwaitHello;
    let mut last_seen = Instant::now();
    let mut pushed: (u64, Instant) = (0, Instant::now() - STATUS_INTERVAL);

    loop {
        if shared.stop.load(Ordering::SeqCst) || close.load(Ordering::SeqCst) {
            close_with(&mut ws, 1001, "closing");
            return;
        }
        let authed = matches!(state, State::Ready(..));
        if !authed && accepted.elapsed() > HANDSHAKE_DEADLINE {
            close_with(&mut ws, 4408, "handshake timeout");
            return;
        }
        if authed && last_seen.elapsed() > IDLE_LIMIT {
            close_with(&mut ws, 4408, "idle");
            return;
        }

        let message = match ws.read() {
            Ok(message) => Some(message),
            Err(tungstenite::Error::Io(e)) if e.kind() == ErrorKind::WouldBlock => None,
            Err(_) => return, // closed, or a protocol error
        };

        if let Some(message) = message {
            let next = match (state, message) {
                (State::AwaitHello, Message::Text(text)) => {
                    on_hello(&mut ws, ip, text.as_str(), shared)
                }
                (State::AwaitAuth(session, peer), Message::Binary(frame)) => {
                    on_auth(&mut ws, ip, id, session, peer, &frame, shared)
                }
                (State::Ready(mut session, device), Message::Binary(frame)) => {
                    match session.open(&frame) {
                        Ok(plain) => {
                            last_seen = Instant::now();
                            let reply = serde_json::from_slice::<Value>(&plain)
                                .map(|m| shared.commands.handle(&device, &m))
                                .unwrap_or_else(
                                    |_| json!({"type": "ack", "ok": false, "error": "invalid"}),
                                );
                            if !send_sealed(&mut ws, &mut session, &reply) {
                                return;
                            }
                            Some(State::Ready(session, device))
                        }
                        Err(_) => {
                            shared.record_failure(ip, Instant::now());
                            close_with(&mut ws, 4400, "bad frame");
                            None
                        }
                    }
                }
                (current, Message::Ping(_) | Message::Pong(_) | Message::Frame(_)) => Some(current),
                (_, Message::Close(_)) => None,
                _ => {
                    close_with(&mut ws, 4400, "unexpected message");
                    None
                }
            };
            match next {
                Some(next) => state = next,
                None => return,
            }
        }

        if let State::Ready(session, _) = &mut state {
            let (version, status) = shared.status();
            if version != pushed.0 && pushed.1.elapsed() >= STATUS_INTERVAL {
                let raw: Value = serde_json::from_str(&status).unwrap_or(Value::Null);
                if !send_sealed(&mut ws, session, &json!({"type": "status", "status": raw})) {
                    return;
                }
                pushed = (version, Instant::now());
            }
        }
        if !sent(ws.flush()) {
            return;
        }
        thread::sleep(POLL);
    }
}

fn reject(ws: &mut WebSocket<TcpStream>, why: Reject) -> Option<State> {
    send_text(ws, &json!({"type": "reject", "code": why.code()}));
    close_with(ws, why.close_code(), why.code());
    None
}

fn on_hello<H: RemoteHost>(
    ws: &mut WebSocket<TcpStream>,
    ip: &str,
    text: &str,
    shared: &Shared<H>,
) -> Option<State> {
    let now = Instant::now();
    if shared.locked_out(ip, now) {
        return reject(ws, Reject::LockedOut);
    }
    let Ok(hello) = serde_json::from_str::<Hello>(text) else {
        return reject(ws, Reject::BadHello);
    };
    let accepted = {
        let registry = lock(&shared.registry);
        protocol::accept(
            &hello,
            &shared.pc_id,
            |tag, cn| registry.find(tag, cn),
            registry.enroll_secret(now),
        )
    };
    match accepted {
        Ok((challenge, session, peer)) => {
            let mut message = serde_json::to_value(&challenge).unwrap_or(Value::Null);
            message["type"] = json!("challenge");
            if !send_text(ws, &message) {
                return None;
            }
            Some(State::AwaitAuth(session, peer))
        }
        Err(why) => reject(ws, why),
    }
}

fn on_auth<H: RemoteHost>(
    ws: &mut WebSocket<TcpStream>,
    ip: &str,
    conn_id: u64,
    mut session: Session,
    peer: Peer,
    frame: &[u8],
    shared: &Shared<H>,
) -> Option<State> {
    let auth = match session.open(frame) {
        Ok(plain) => serde_json::from_slice::<Value>(&plain).unwrap_or(Value::Null),
        Err(_) => {
            // The phone doesn't hold the key it claimed (or the code is wrong): counts to lockout.
            shared.record_failure(ip, Instant::now());
            close_with(ws, 4401, "authentication failed");
            return None;
        }
    };
    if auth.get("type").and_then(Value::as_str) != Some("auth") {
        close_with(ws, 4400, "expected auth");
        return None;
    }
    let name = auth
        .get("device_name")
        .and_then(Value::as_str)
        .unwrap_or("Phone")
        .to_string();
    match peer {
        Peer::Device(device_id) => {
            if lock(&shared.registry).activate(&device_id) {
                shared.commands.host().device_activated(&device_id);
            }
            // One session per device: a new one replaces any older one.
            {
                let mut conns = lock(&shared.conns);
                for (other, conn) in conns.iter() {
                    if *other != conn_id && conn.device.as_deref() == Some(device_id.as_str()) {
                        conn.close.store(true, Ordering::SeqCst);
                    }
                }
                if let Some(conn) = conns.get_mut(&conn_id) {
                    conn.device = Some(device_id.clone());
                }
            }
            let (armed, kill_lock) = shared.commands.arming();
            let (_, status) = shared.status();
            let status: Value = serde_json::from_str(&status).unwrap_or(Value::Null);
            let welcome = json!({"type": "welcome", "armed": armed, "kill_lock": kill_lock, "status": status});
            if !send_sealed(ws, &mut session, &welcome) {
                return None;
            }
            Some(State::Ready(session, device_id))
        }
        Peer::Enrolling => {
            let reply = enroll(&name, ip, shared);
            send_sealed(ws, &mut session, &reply);
            close_with(ws, 1000, "enrollment done");
            None
        }
    }
}

/// Approve, save, then hand over a device key. A retry after a lost reply gets the same key.
fn enroll<H: RemoteHost>(name: &str, ip: &str, shared: &Shared<H>) -> Value {
    let enrolled = |device: &Device| {
        json!({
            "type": "enrolled",
            "device_id": device.id,
            "device_key": protocol::encode(&device.key),
            "pc_id": shared.pc_id,
        })
    };
    if let Some(device) = lock(&shared.registry).pending_enrolled() {
        return enrolled(device);
    }
    if shared.approving.swap(true, Ordering::SeqCst) {
        return json!({"type": "denied", "reason": "busy"});
    }
    let reply = if shared.commands.host().approve_device(name, ip) {
        let device = Device::new(name);
        if shared.commands.host().device_enrolled(&device) {
            let reply = enrolled(&device);
            lock(&shared.registry).issue(device);
            reply
        } else {
            json!({"type": "denied", "reason": "save_failed"})
        }
    } else {
        json!({"type": "denied", "reason": "denied"})
    };
    shared.approving.store(false, Ordering::SeqCst);
    reply
}
