//! HTTP transport for the phone remote: a `tiny_http` server on its own thread.
//!
//! Each request is handed to [`Remote::handle`]; this module only moves bytes.

use std::io::Read;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread::{self, JoinHandle};
use std::time::Duration;

use serde_json::{json, Value};
use tiny_http::{Header, Request, Response, Server};

use crate::remote::{make_code, Remote, RemoteHost, DEFAULT_PORT, MAX_BODY_BYTES};

const POLL_INTERVAL: Duration = Duration::from_millis(200);

pub struct RemoteServer<H: RemoteHost + 'static> {
    remote: Arc<Remote<H>>,
    worker: Option<Worker>,
}

struct Worker {
    stop: Arc<AtomicBool>,
    handle: JoinHandle<()>,
    port: u16,
}

impl<H: RemoteHost + 'static> RemoteServer<H> {
    pub fn new(host: H) -> Self {
        RemoteServer {
            remote: Arc::new(Remote::new(host, String::new())),
            worker: None,
        }
    }

    pub fn running(&self) -> bool {
        self.worker.is_some()
    }

    pub fn port(&self) -> u16 {
        self.worker.as_ref().map(|w| w.port).unwrap_or(0)
    }

    pub fn code(&self) -> String {
        self.remote.code()
    }

    /// Serve with a fresh pairing code. Falls back to a free port if `port` is taken.
    pub fn start(&mut self, host: &str, port: u16) -> Result<(), String> {
        self.stop();
        self.remote.reset(make_code());
        let server = Server::http((host, port))
            .or_else(|_| Server::http((host, 0)))
            .map_err(|e| e.to_string())?;
        let bound = server
            .server_addr()
            .to_ip()
            .map(|a| a.port())
            .unwrap_or(DEFAULT_PORT);
        let stop = Arc::new(AtomicBool::new(false));
        let handle = {
            let remote = Arc::clone(&self.remote);
            let stop = Arc::clone(&stop);
            thread::Builder::new()
                .name("remote-server".into())
                .spawn(move || serve(&server, &remote, &stop))
                .map_err(|e| e.to_string())?
        };
        self.worker = Some(Worker {
            stop,
            handle,
            port: bound,
        });
        Ok(())
    }

    pub fn start_default(&mut self) -> Result<(), String> {
        self.start("0.0.0.0", DEFAULT_PORT)
    }

    pub fn stop(&mut self) {
        if let Some(worker) = self.worker.take() {
            worker.stop.store(true, Ordering::SeqCst);
            let _ = worker.handle.join();
        }
    }

    pub fn remote(&self) -> &Remote<H> {
        &self.remote
    }

    /// A shared handle to the request handler, usable without borrowing the
    /// server (for example while another thread is inside `stop`).
    pub fn remote_handle(&self) -> Arc<Remote<H>> {
        Arc::clone(&self.remote)
    }
}

impl<H: RemoteHost + 'static> Drop for RemoteServer<H> {
    fn drop(&mut self) {
        self.stop();
    }
}

fn serve<H: RemoteHost>(server: &Server, remote: &Remote<H>, stop: &AtomicBool) {
    while !stop.load(Ordering::SeqCst) {
        match server.recv_timeout(POLL_INTERVAL) {
            Ok(Some(request)) => answer(request, remote),
            Ok(None) => {}
            Err(_) => break,
        }
    }
}

fn answer<H: RemoteHost>(mut request: Request, remote: &Remote<H>) {
    let (status, reply) = if declared_length(&request) > MAX_BODY_BYTES {
        (413, json!({ "error": "text is too long" }))
    } else {
        let body = read_body(&mut request);
        let method = request.method().as_str().to_string();
        let path = request.url().split('?').next().unwrap_or("").to_string();
        let client_ip = request
            .remote_addr()
            .map(|a| a.ip().to_string())
            .unwrap_or_default();
        let authorization = header(&request, "Authorization");
        remote.handle(&method, &path, &client_ip, authorization.as_deref(), &body)
    };
    respond(request, status, &reply);
}

fn declared_length(request: &Request) -> usize {
    header(request, "Content-Length")
        .and_then(|v| v.parse::<usize>().ok())
        .unwrap_or(0)
}

/// Read at most one byte past the limit, so an oversized body is detected without buffering it.
fn read_body(request: &mut Request) -> Vec<u8> {
    let mut body = Vec::new();
    let _ = request
        .as_reader()
        .take(MAX_BODY_BYTES as u64 + 1)
        .read_to_end(&mut body);
    body
}

fn header(request: &Request, name: &str) -> Option<String> {
    request
        .headers()
        .iter()
        .find(|h| h.field.as_str().as_str().eq_ignore_ascii_case(name))
        .map(|h| h.value.as_str().to_string())
}

fn respond(request: Request, status: u16, reply: &Value) {
    let data = reply.to_string();
    let content_type =
        Header::from_bytes("Content-Type", "application/json").expect("static header");
    let response = Response::from_string(data)
        .with_status_code(status)
        .with_header(content_type);
    let _ = request.respond(response);
}
