//! End-to-end: the phone remote over a real localhost socket.

use std::io::{Read, Write};
use std::net::TcpStream;

use auto_typer_core::config::Settings;
use auto_typer_core::remote::{RemoteError, RemoteHost};
use auto_typer_core::server::RemoteServer;
use serde_json::{json, Value};

struct Host;

impl RemoteHost for Host {
    fn status(&self) -> Value {
        json!({"version": 1, "phase": "ready"})
    }
    fn settings(&self) -> Settings {
        Settings::default()
    }
    fn command(&self, _name: &str, _args: Value) -> Result<Value, RemoteError> {
        Ok(json!({"ok": true}))
    }
}

fn request(port: u16, method: &str, path: &str, auth: Option<&str>) -> (u16, String) {
    let mut stream = TcpStream::connect(("127.0.0.1", port)).expect("connect");
    let auth_line = auth
        .map(|a| format!("Authorization: {a}\r\n"))
        .unwrap_or_default();
    let raw = format!(
        "{method} {path} HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\n{auth_line}Connection: close\r\n\r\n"
    );
    stream.write_all(raw.as_bytes()).expect("write");
    let mut reply = String::new();
    stream.read_to_string(&mut reply).expect("read");
    let status = reply
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse().ok())
        .expect("status line");
    (status, reply)
}

#[test]
fn status_requires_the_pairing_code_over_http() {
    let mut server = RemoteServer::new(Host);
    server.start("127.0.0.1", 0).expect("start");
    let port = server.port();
    assert_ne!(port, 0);

    let (status, _) = request(port, "GET", "/api/status", None);
    assert_eq!(status, 401);

    let auth = format!("Bearer {}", server.code());
    let (status, reply) = request(port, "GET", "/api/status", Some(&auth));
    assert_eq!(status, 200);
    assert!(
        reply.ends_with(r#"{"phase":"ready","version":1}"#) || reply.contains(r#""phase":"ready""#)
    );

    server.stop();
    assert!(!server.running());
}

#[test]
fn switching_on_again_makes_a_new_code() {
    let mut server = RemoteServer::new(Host);
    server.start("127.0.0.1", 0).expect("start");
    let old = server.code();
    server.start("127.0.0.1", 0).expect("restart");
    assert_ne!(server.code(), old);
    server.stop();
}
