//! End to end: the phone remote over a real localhost WebSocket, with the v2 handshake.

use std::net::TcpStream;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use auto_typer_core::config::Settings;
use auto_typer_core::pairing::Device;
use auto_typer_core::protocol::{Challenge, ClientHello, Session};
use auto_typer_core::remote::{RemoteError, RemoteHost};
use auto_typer_core::server::RemoteServer;
use base64::engine::general_purpose::STANDARD as B64;
use base64::Engine;
use serde_json::{json, Value};
use tungstenite::{Message, WebSocket};

#[derive(Clone, Default)]
struct Host {
    commands: Arc<Mutex<Vec<String>>>,
    saved: Arc<Mutex<Vec<Device>>>,
    approve: Arc<AtomicBool>,
}

impl RemoteHost for Host {
    fn status(&self) -> Value {
        json!({"phase": "ready"})
    }
    fn settings(&self) -> Settings {
        Settings::default()
    }
    fn command(&self, name: &str, _args: Value) -> Result<Value, RemoteError> {
        self.commands.lock().unwrap().push(name.to_string());
        Ok(json!({"ok": true}))
    }
    fn kill(&self) {
        self.commands.lock().unwrap().push("kill".into());
    }
    fn approve_device(&self, _name: &str, _ip: &str) -> bool {
        self.approve.load(Ordering::SeqCst)
    }
    fn device_enrolled(&self, device: &Device) -> bool {
        self.saved.lock().unwrap().push(device.clone());
        true
    }
}

type Ws = WebSocket<TcpStream>;

fn connect(port: u16) -> Ws {
    let stream = TcpStream::connect(("127.0.0.1", port)).unwrap();
    stream
        .set_read_timeout(Some(Duration::from_secs(5)))
        .unwrap();
    tungstenite::client::client(format!("ws://127.0.0.1:{port}/v2"), stream)
        .unwrap()
        .0
}

fn read_text(ws: &mut Ws) -> Value {
    match ws.read().unwrap() {
        Message::Text(t) => serde_json::from_str(t.as_str()).unwrap(),
        other => panic!("expected text, got {other:?}"),
    }
}

fn read_sealed(ws: &mut Ws, session: &mut Session) -> Option<Value> {
    loop {
        match ws.read() {
            Ok(Message::Binary(b)) => {
                return Some(serde_json::from_slice(&session.open(&b).unwrap()).unwrap())
            }
            Ok(Message::Ping(_)) | Ok(Message::Pong(_)) => continue,
            _ => return None, // closed
        }
    }
}

fn send_sealed(ws: &mut Ws, session: &mut Session, value: Value) {
    ws.send(Message::binary(session.seal(value.to_string().as_bytes())))
        .unwrap();
}

/// Hello → challenge → session, or the rejection code.
fn handshake(ws: &mut Ws, client: ClientHello) -> Result<Session, String> {
    let mut hello = serde_json::to_value(&client.hello).unwrap();
    hello["type"] = json!("hello");
    ws.send(Message::text(hello.to_string())).unwrap();
    let answer = read_text(ws);
    if answer["type"] == "reject" {
        return Err(answer["code"].as_str().unwrap().to_string());
    }
    let challenge: Challenge = serde_json::from_value(answer).unwrap();
    Ok(client.finish(&challenge, None).unwrap())
}

fn server() -> (RemoteServer<Host>, Host) {
    let host = Host::default();
    let mut server = RemoteServer::new(host.clone(), "pc-test".into(), vec![]);
    server.start("127.0.0.1", 0).unwrap();
    (server, host)
}

/// Enrolls a phone with the code on screen; returns its device key.
fn enroll(server: &RemoteServer<Host>, host: &Host) -> [u8; 32] {
    host.approve.store(true, Ordering::SeqCst);
    let code = server.begin_enrollment();
    let mut ws = connect(server.port());
    let mut session = handshake(&mut ws, ClientHello::enroll(&code)).unwrap();
    send_sealed(
        &mut ws,
        &mut session,
        json!({"type": "auth", "device_name": "Test phone"}),
    );
    let reply = read_sealed(&mut ws, &mut session).unwrap();
    assert_eq!(reply["type"], "enrolled");
    assert_eq!(reply["pc_id"], "pc-test");
    B64.decode(reply["device_key"].as_str().unwrap())
        .unwrap()
        .try_into()
        .unwrap()
}

fn login(port: u16, key: [u8; 32]) -> (Ws, Session, Value) {
    let mut ws = connect(port);
    let mut session = handshake(&mut ws, ClientHello::device(key)).unwrap();
    send_sealed(
        &mut ws,
        &mut session,
        json!({"type": "auth", "device_name": "Test phone"}),
    );
    let welcome = read_sealed(&mut ws, &mut session).unwrap();
    (ws, session, welcome)
}

#[test]
fn enroll_then_type_with_the_device_key() {
    let (server, host) = server();
    let key = enroll(&server, &host);
    assert_eq!(host.saved.lock().unwrap().len(), 1); // saved before the phone got its key

    let (mut ws, mut session, welcome) = login(server.port(), key);
    assert_eq!(welcome["type"], "welcome");
    assert_eq!(welcome["armed"], true);
    send_sealed(
        &mut ws,
        &mut session,
        json!({"type": "start", "request_id": "r1", "text": "hello"}),
    );
    let ack = read_sealed(&mut ws, &mut session).unwrap();
    assert_eq!(
        (ack["type"].clone(), ack["ok"].clone()),
        (json!("ack"), json!(true))
    );
    send_sealed(&mut ws, &mut session, json!({"type": "kill"}));
    assert_eq!(read_sealed(&mut ws, &mut session).unwrap()["ok"], true);
    assert_eq!(*host.commands.lock().unwrap(), vec!["start", "kill"]);

    server.publish(json!({"phase": "typing", "done": 3}).to_string());
    let pushed = read_sealed(&mut ws, &mut session).unwrap();
    assert_eq!(
        (pushed["type"].clone(), pushed["status"]["done"].clone()),
        (json!("status"), json!(3))
    );
}

#[test]
fn a_wrong_code_fails_and_repeated_failures_lock_the_address_out() {
    let (server, _host) = server();
    server.begin_enrollment();
    for _ in 0..5 {
        let mut ws = connect(server.port());
        let mut session = handshake(&mut ws, ClientHello::enroll("ABCDEFGHJKMNPQRSTVWX")).unwrap();
        send_sealed(&mut ws, &mut session, json!({"type": "auth"}));
        assert!(read_sealed(&mut ws, &mut session).is_none()); // closed: the code was wrong
    }
    let mut ws = connect(server.port());
    let code = server.begin_enrollment();
    assert_eq!(
        handshake(&mut ws, ClientHello::enroll(&code))
            .err()
            .as_deref(),
        Some("locked_out")
    );
}

#[test]
fn an_unknown_device_is_told_so_without_counting_as_a_failure() {
    let (server, _host) = server();
    for _ in 0..6 {
        let mut ws = connect(server.port());
        assert_eq!(
            handshake(&mut ws, ClientHello::device([7u8; 32]))
                .err()
                .as_deref(),
            Some("unknown_device")
        );
    }
}

#[test]
fn denied_enrollment_saves_nothing() {
    let (server, host) = server();
    let code = server.begin_enrollment();
    let mut ws = connect(server.port());
    let mut session = handshake(&mut ws, ClientHello::enroll(&code)).unwrap();
    send_sealed(
        &mut ws,
        &mut session,
        json!({"type": "auth", "device_name": "Stranger"}),
    );
    assert_eq!(
        read_sealed(&mut ws, &mut session).unwrap()["type"],
        "denied"
    );
    assert!(host.saved.lock().unwrap().is_empty());
}

#[test]
fn revoke_closes_the_live_session_and_a_new_session_replaces_the_old() {
    let (server, host) = server();
    let key = enroll(&server, &host);
    let (mut first, mut first_session, _) = login(server.port(), key);
    let (mut second, mut second_session, _) = login(server.port(), key);
    assert!(
        read_sealed(&mut first, &mut first_session).is_none(),
        "older session closed"
    );

    let device_id = server.devices()[0].id.clone();
    let revoked_at = Instant::now();
    assert!(server.revoke(&device_id));
    assert!(read_sealed(&mut second, &mut second_session).is_none());
    assert!(revoked_at.elapsed() < Duration::from_secs(1));
    let mut ws = connect(server.port());
    assert_eq!(
        handshake(&mut ws, ClientHello::device(key))
            .err()
            .as_deref(),
        Some("unknown_device")
    );
}

#[test]
fn stop_returns_promptly_with_connections_open() {
    let (mut server, host) = server();
    let key = enroll(&server, &host);
    let (_ws, _session, _) = login(server.port(), key);
    let _idle = connect(server.port());
    let stopping = Instant::now();
    server.stop();
    assert!(stopping.elapsed() < Duration::from_secs(1));
    assert!(!server.running());
}

#[test]
fn only_the_v2_path_upgrades() {
    let (server, _host) = server();
    let stream = TcpStream::connect(("127.0.0.1", server.port())).unwrap();
    let url = format!("ws://127.0.0.1:{}/api/status", server.port());
    assert!(tungstenite::client::client(url, stream).is_err());
}
