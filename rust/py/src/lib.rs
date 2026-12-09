//! PyO3 bindings: the `auto_typer._core` module used by the Python shims.
//!
//! Values cross the boundary as plain Python types: token tuples, settings as JSON
//! strings, and callables for OS and UI work. Errors raised by Python callbacks
//! carry an HTTP `status` attribute (`RemoteError`), or are timeouts, and are
//! mapped to remote replies in [`PyRemoteHost`].

use auto_typer_core::config::{self, Settings};
use auto_typer_core::engine::{Engine, Host};
use auto_typer_core::keys::{self, CapsMode, Token};
use auto_typer_core::remote::{self, busy, RemoteError, RemoteHost};
use auto_typer_core::server::RemoteServer as CoreServer;
use pyo3::exceptions::{PyOSError, PyTimeoutError, PyValueError};
use pyo3::prelude::*;
use pyo3::call::PyCallArgs;
use pyo3::types::PyList;
use serde_json::Value;

// --- token <-> Python tuples -------------------------------------------------

/// `("char", c)`, `("key", name)`, `("combo", [mods], key)`, `("pause", seconds)`.
fn token_to_py<'py>(py: Python<'py>, token: &Token) -> PyResult<Bound<'py, PyAny>> {
    Ok(match token {
        Token::Char(c) => ("char", c.to_string()).into_pyobject(py)?.into_any(),
        Token::Key(name) => ("key", name.clone()).into_pyobject(py)?.into_any(),
        Token::Combo { modifiers, key } => {
            ("combo", modifiers.clone(), key.clone()).into_pyobject(py)?.into_any()
        }
        Token::Pause(seconds) => ("pause", *seconds).into_pyobject(py)?.into_any(),
    })
}

fn token_from_py(obj: &Bound<'_, PyAny>) -> PyResult<Token> {
    let kind: String = obj.get_item(0)?.extract()?;
    let token = match kind.as_str() {
        "char" => {
            let text: String = obj.get_item(1)?.extract()?;
            Token::Char(text.chars().next().unwrap_or(' '))
        }
        "key" => Token::Key(obj.get_item(1)?.extract()?),
        "combo" => Token::Combo {
            modifiers: obj.get_item(1)?.extract()?,
            key: obj.get_item(2)?.extract()?,
        },
        "pause" => Token::Pause(obj.get_item(1)?.extract()?),
        other => return Err(PyValueError::new_err(format!("unknown token kind {other:?}"))),
    };
    Ok(token)
}

fn tokens_from_py(items: &Bound<'_, PyAny>) -> PyResult<Vec<Token>> {
    items.try_iter()?.map(|item| token_from_py(&item?)).collect()
}

fn caps_from_str(mode: &str) -> PyResult<CapsMode> {
    CapsMode::parse(mode).ok_or_else(|| PyValueError::new_err(format!("unknown caps mode {mode:?}")))
}

// --- tokenizer and caps ------------------------------------------------------

#[pyfunction]
fn tokenize<'py>(py: Python<'py>, text: &str) -> PyResult<Vec<Bound<'py, PyAny>>> {
    keys::tokenize(text).iter().map(|t| token_to_py(py, t)).collect()
}

#[pyfunction]
fn parse_marker<'py>(py: Python<'py>, raw: &str) -> PyResult<Option<Bound<'py, PyAny>>> {
    keys::parse_marker(raw).map(|t| token_to_py(py, &t)).transpose()
}

#[pyfunction]
fn normalize_key_name(name: &str) -> Option<String> {
    keys::normalize_key_name(name).map(str::to_string)
}

#[pyfunction]
fn apply_caps_mode(text: &str, mode: &str) -> PyResult<String> {
    Ok(keys::apply_caps_mode(text, caps_from_str(mode)?))
}

#[pyfunction]
fn keystrokes(tokens: &Bound<'_, PyAny>) -> PyResult<usize> {
    Ok(keys::keystrokes(&tokens_from_py(tokens)?))
}

#[pyfunction]
fn pause_seconds(tokens: &Bound<'_, PyAny>) -> PyResult<f64> {
    Ok(keys::pause_seconds(&tokens_from_py(tokens)?))
}

#[pyfunction]
fn is_word_gap(token: &Bound<'_, PyAny>) -> PyResult<bool> {
    Ok(keys::is_word_gap(&token_from_py(token)?))
}

// --- settings (JSON strings in and out) --------------------------------------

#[pyfunction]
fn settings_path() -> String {
    config::settings_path().to_string_lossy().into_owned()
}

#[pyfunction]
#[pyo3(signature = (path=None))]
fn load_settings_json(path: Option<String>) -> String {
    config::load_settings(path.as_deref().map(std::path::Path::new)).to_json()
}

#[pyfunction]
#[pyo3(signature = (settings_json, path=None))]
fn save_settings_json(settings_json: &str, path: Option<String>) -> PyResult<bool> {
    let settings = parse_settings(settings_json)?;
    Ok(config::save_settings(&settings, path.as_deref().map(std::path::Path::new)))
}

#[pyfunction]
fn validate_settings_json(settings_json: &str) -> PyResult<String> {
    Ok(parse_settings(settings_json)?.validated().to_json())
}

fn parse_settings(json: &str) -> PyResult<Settings> {
    serde_json::from_str(json).map_err(|e| PyValueError::new_err(e.to_string()))
}

#[pyfunction]
fn make_code() -> String {
    remote::make_code()
}

// --- typing engine -----------------------------------------------------------

/// A window identity: the Python object the foreground callable returned.
struct PyWindow(Py<PyAny>);

impl Clone for PyWindow {
    fn clone(&self) -> Self {
        Python::with_gil(|py| PyWindow(self.0.clone_ref(py)))
    }
}

impl PartialEq for PyWindow {
    fn eq(&self, other: &Self) -> bool {
        Python::with_gil(|py| self.0.bind(py).eq(other.0.bind(py)).unwrap_or(false))
    }
}

struct PyEngineHost {
    writer: Py<PyAny>,
    clipboard: Py<PyAny>,
    foreground: Py<PyAny>,
    on_countdown: Option<Py<PyAny>>,
    on_progress: Option<Py<PyAny>>,
    on_complete: Option<Py<PyAny>>,
    on_focus_lost: Option<Py<PyAny>>,
}

/// Call a Python callback, reporting (not propagating) its exceptions: they happen on the worker thread.
fn call_quietly(callback: &Py<PyAny>, args: impl for<'py> PyCallArgs<'py>) {
    Python::with_gil(|py| {
        if let Err(err) = callback.bind(py).call1(args) {
            err.print(py);
        }
    });
}

impl Host for PyEngineHost {
    type Window = PyWindow;

    fn type_chunk(&self, chunk: &str, keys: &[String], interval: f64) {
        Python::with_gil(|py| {
            let result = PyList::new(py, keys).and_then(|list| {
                self.writer.bind(py).call1((chunk, list, interval))
            });
            if let Err(err) = result {
                err.print(py);
            }
        });
    }

    fn set_clipboard(&self, text: &str) {
        call_quietly(&self.clipboard, (text,));
    }

    fn foreground(&self) -> Option<PyWindow> {
        Python::with_gil(|py| match self.foreground.bind(py).call0() {
            Ok(window) if window.is_none() => None,
            Ok(window) => Some(PyWindow(window.unbind())),
            Err(err) => {
                err.print(py);
                None
            }
        })
    }

    fn on_countdown(&self, remaining: i64) {
        if let Some(cb) = &self.on_countdown {
            call_quietly(cb, (remaining,));
        }
    }

    fn on_progress(&self, done: usize, total: usize) {
        if let Some(cb) = &self.on_progress {
            call_quietly(cb, (done, total));
        }
    }

    fn on_complete(&self, elapsed: f64, iterations: u64) {
        if let Some(cb) = &self.on_complete {
            call_quietly(cb, (elapsed, iterations));
        }
    }

    fn on_focus_lost(&self) {
        if let Some(cb) = &self.on_focus_lost {
            call_quietly(cb, ());
        }
    }
}

#[pyclass]
struct TypingEngine {
    engine: Engine<PyEngineHost>,
}

#[pymethods]
impl TypingEngine {
    #[new]
    #[pyo3(signature = (writer, clipboard, foreground, on_countdown=None, on_progress=None, on_complete=None, on_focus_lost=None))]
    fn new(
        writer: Py<PyAny>,
        clipboard: Py<PyAny>,
        foreground: Py<PyAny>,
        on_countdown: Option<Py<PyAny>>,
        on_progress: Option<Py<PyAny>>,
        on_complete: Option<Py<PyAny>>,
        on_focus_lost: Option<Py<PyAny>>,
    ) -> Self {
        TypingEngine {
            engine: Engine::new(PyEngineHost {
                writer,
                clipboard,
                foreground,
                on_countdown,
                on_progress,
                on_complete,
                on_focus_lost,
            }),
        }
    }

    /// Start typing `text`; `settings_json` is a JSON object of Settings fields.
    fn start(&self, text: &str, settings_json: &str) -> PyResult<bool> {
        let settings = parse_settings(settings_json)?;
        Ok(self.engine.start(text, &settings))
    }

    fn stop(&self) {
        self.engine.stop();
    }

    fn pause(&self) {
        self.engine.pause();
    }

    fn resume(&self, countdown_s: i64) {
        self.engine.resume(countdown_s);
    }

    #[getter]
    fn running(&self) -> bool {
        self.engine.running()
    }

    #[getter]
    fn paused(&self) -> bool {
        self.engine.paused()
    }

    #[getter]
    fn elapsed(&self) -> f64 {
        self.engine.elapsed()
    }
}

// --- phone remote -----------------------------------------------------------

/// The desktop side of the remote. Each callable returns or takes JSON text.
struct PyRemoteHost {
    status: Py<PyAny>,
    settings: Py<PyAny>,
    command: Py<PyAny>,
}

fn json_or(text: &str, fallback: Value) -> Value {
    serde_json::from_str(text).unwrap_or(fallback)
}

/// Map a Python exception to an HTTP reply: timeouts become 503, `RemoteError` keeps its status.
fn remote_error_from_py(py: Python<'_>, err: PyErr) -> RemoteError {
    if err.is_instance_of::<PyTimeoutError>(py) {
        return busy();
    }
    let value = err.value(py);
    let status = value.getattr("status").and_then(|s| s.extract::<u16>());
    let message = value.str().map(|s| s.to_string()).unwrap_or_default();
    match status {
        Ok(code) => RemoteError::new(code, message),
        Err(_) => RemoteError::new(500, format!("the PC app hit an error: {message}")),
    }
}

impl RemoteHost for PyRemoteHost {
    fn status(&self) -> Value {
        Python::with_gil(|py| match self.status.bind(py).call0().and_then(|s| s.extract::<String>()) {
            Ok(text) => json_or(&text, Value::Object(Default::default())),
            Err(err) => {
                err.print(py);
                Value::Object(Default::default())
            }
        })
    }

    fn settings(&self) -> Settings {
        Python::with_gil(|py| match self.settings.bind(py).call0().and_then(|s| s.extract::<String>()) {
            Ok(text) => Settings::from_json(&text),
            Err(err) => {
                err.print(py);
                Settings::default()
            }
        })
    }

    fn command(&self, name: &str, args: Value) -> Result<Value, RemoteError> {
        Python::with_gil(|py| {
            let reply = self
                .command
                .bind(py)
                .call1((name, args.to_string()))
                .and_then(|r| r.extract::<String>())
                .map_err(|err| remote_error_from_py(py, err))?;
            Ok(json_or(&reply, Value::Object(Default::default())))
        })
    }
}

#[pyclass]
struct RemoteServer {
    inner: CoreServer<PyRemoteHost>,
}

#[pymethods]
impl RemoteServer {
    #[new]
    fn new(status: Py<PyAny>, settings: Py<PyAny>, command: Py<PyAny>) -> Self {
        RemoteServer {
            inner: CoreServer::new(PyRemoteHost { status, settings, command }),
        }
    }

    /// Serve on `host:port` with a fresh code. Raises OSError if no port can be bound.
    fn start(&mut self, py: Python<'_>, host: &str, port: u16) -> PyResult<()> {
        py.allow_threads(|| self.inner.start(host, port))
            .map_err(PyOSError::new_err)
    }

    fn stop(&mut self, py: Python<'_>) {
        py.allow_threads(|| self.inner.stop());
    }

    #[getter]
    fn running(&self) -> bool {
        self.inner.running()
    }

    #[getter]
    fn port(&self) -> u16 {
        self.inner.port()
    }

    #[getter]
    fn code(&self) -> String {
        self.inner.code()
    }

    /// Seconds since the last authorized request, or None.
    #[getter]
    fn last_seen_age(&self) -> Option<f64> {
        self.inner.remote().last_seen_age().map(|d| d.as_secs_f64())
    }

    fn pair_uri(&self, host: &str) -> String {
        remote::pair_uri(host, self.inner.port(), &self.inner.code())
    }

    /// Answer one request without HTTP: returns (status, JSON text).
    fn handle(
        &self,
        method: &str,
        path: &str,
        client_ip: &str,
        authorization: Option<&str>,
        body: &[u8],
    ) -> (u16, String) {
        let (status, reply) = self.inner.remote().handle(method, path, client_ip, authorization, body);
        (status, reply.to_string())
    }
}

#[pymodule]
fn _core(m: &Bound<'_, PyModule>) -> PyResult<()> {
    m.add("PROTOCOL_VERSION", remote::PROTOCOL_VERSION)?;
    m.add("DEFAULT_PORT", remote::DEFAULT_PORT)?;
    m.add("MAX_BODY_BYTES", remote::MAX_BODY_BYTES)?;
    m.add_function(wrap_pyfunction!(tokenize, m)?)?;
    m.add_function(wrap_pyfunction!(parse_marker, m)?)?;
    m.add_function(wrap_pyfunction!(normalize_key_name, m)?)?;
    m.add_function(wrap_pyfunction!(apply_caps_mode, m)?)?;
    m.add_function(wrap_pyfunction!(keystrokes, m)?)?;
    m.add_function(wrap_pyfunction!(pause_seconds, m)?)?;
    m.add_function(wrap_pyfunction!(is_word_gap, m)?)?;
    m.add_function(wrap_pyfunction!(settings_path, m)?)?;
    m.add_function(wrap_pyfunction!(load_settings_json, m)?)?;
    m.add_function(wrap_pyfunction!(save_settings_json, m)?)?;
    m.add_function(wrap_pyfunction!(validate_settings_json, m)?)?;
    m.add_function(wrap_pyfunction!(make_code, m)?)?;
    m.add_class::<TypingEngine>()?;
    m.add_class::<RemoteServer>()?;
    Ok(())
}
