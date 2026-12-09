//! Typing engine: a worker thread that types tokenized text through a [`Host`].
//!
//! Port of `auto_typer/typer.py`. The host supplies the OS side (keystrokes,
//! clipboard, the active window) and receives progress and completion events.
//! Pause and stop are honoured between chunks so a session always answers within
//! a few keystrokes.

use std::sync::{Arc, Condvar, Mutex, MutexGuard};
use std::thread;
use std::time::{Duration, Instant};

use rand::Rng;

use crate::config::Settings;
use crate::keys::{apply_caps_mode, is_word_gap, tokenize, Token};

pub const TOKENS_PER_CHUNK: usize = 8;
pub const PASTE_KEY: &str = "ctrl+v";
/// The target reads the clipboard when it gets to Ctrl+V, so wait before
/// replacing the clipboard for the next paste.
pub const PASTE_SETTLE: Duration = Duration::from_millis(200);

/// OS-facing side of the engine. Implementations may be called from the worker thread.
pub trait Host: Send + Sync + 'static {
    /// Identity of a window, compared to detect focus changes.
    type Window: Clone + PartialEq + Send + 'static;

    /// Type `chunk`, then press `keys` (canonical names such as `enter` or `ctrl+a`),
    /// pausing `interval` seconds after each keystroke.
    fn type_chunk(&self, chunk: &str, keys: &[String], interval: f64);
    fn set_clipboard(&self, text: &str);
    fn foreground(&self) -> Option<Self::Window>;

    fn on_countdown(&self, _remaining: i64) {}
    fn on_progress(&self, _done: usize, _total: usize) {}
    fn on_complete(&self, _elapsed: f64, _iterations: u64) {}
    fn on_focus_lost(&self) {}

    /// Wait `seconds`, returning early when the session is stopped.
    /// Tests override this to record waits without sleeping.
    fn sleep(&self, ctl: &Control, seconds: f64) {
        ctl.wait_timeout(seconds);
    }
}

/// Stop and pause flags shared between the caller and the worker thread.
#[derive(Default)]
pub struct Control {
    state: Mutex<Flags>,
    wake: Condvar,
}

#[derive(Default, Clone, Copy)]
struct Flags {
    stop: bool,
    pause: bool,
    killed: bool,
}

impl Control {
    fn lock(&self) -> MutexGuard<'_, Flags> {
        self.state.lock().unwrap_or_else(|e| e.into_inner())
    }

    pub fn stopped(&self) -> bool {
        self.lock().stop
    }

    pub fn paused(&self) -> bool {
        self.lock().pause
    }

    pub fn killed(&self) -> bool {
        self.lock().killed
    }

    pub fn request_stop(&self) {
        let mut f = self.lock();
        f.stop = true;
        f.pause = true; // wakes a paused worker so it can observe the stop
        self.wake.notify_all();
    }

    /// A stop that also records that the kill switch ended the session.
    pub fn request_kill(&self) {
        let mut f = self.lock();
        f.stop = true;
        f.pause = true;
        f.killed = true;
        self.wake.notify_all();
    }

    pub fn set_pause(&self, on: bool) {
        let mut f = self.lock();
        f.pause = on;
        self.wake.notify_all();
    }

    pub fn reset(&self) {
        *self.lock() = Flags::default();
    }

    /// Sleep up to `seconds`, waking early on stop.
    pub fn wait_timeout(&self, seconds: f64) {
        let deadline = Instant::now() + Duration::from_secs_f64(seconds.max(0.0));
        let mut f = self.lock();
        while !f.stop {
            let now = Instant::now();
            if now >= deadline {
                break;
            }
            f = self
                .wake
                .wait_timeout(f, deadline - now)
                .map(|(g, _)| g)
                .unwrap_or_else(|e| e.into_inner().0);
        }
    }

    /// Block while paused. Returns false if stopped.
    pub fn wait_if_paused(&self) -> bool {
        let mut f = self.lock();
        while f.pause && !f.stop {
            f = self.wake.wait(f).unwrap_or_else(|e| e.into_inner());
        }
        !f.stop
    }
}

struct Session<W> {
    running: bool,
    iteration: u64,
    started_at: Option<Instant>,
    last_elapsed: f64,
    target: Option<W>,
    adopt: bool,
    resume_countdown: i64,
    pasted_at: Option<Instant>,
}

// Manual impl: a derive would require `W: Default`.
impl<W> Default for Session<W> {
    fn default() -> Self {
        Session {
            running: false,
            iteration: 0,
            started_at: None,
            last_elapsed: 0.0,
            target: None,
            adopt: false,
            resume_countdown: 0,
            pasted_at: None,
        }
    }
}

struct Inner<H: Host> {
    host: H,
    ctl: Control,
    session: Mutex<Session<H::Window>>,
}

/// Runs typing sessions on a daemon-style worker thread.
pub struct Engine<H: Host> {
    inner: Arc<Inner<H>>,
}

impl<H: Host> Engine<H> {
    pub fn new(host: H) -> Self {
        Engine {
            inner: Arc::new(Inner {
                host,
                ctl: Control::default(),
                session: Mutex::new(Session::default()),
            }),
        }
    }

    /// Begin a session. Returns false if one is already running.
    pub fn start(&self, text: &str, settings: &Settings) -> bool {
        {
            let mut s = self.session();
            if s.running {
                return false;
            }
            // Reset before marking the session running: a stop or kill that lands
            // once `running` is visible must never be wiped by this reset.
            self.inner.ctl.reset();
            s.running = true;
            s.iteration = 0;
            s.adopt = false;
            s.resume_countdown = 0;
            s.pasted_at = None;
            s.started_at = Some(Instant::now());
        }
        let inner = Arc::clone(&self.inner);
        let text = text.to_string();
        let settings = settings.clone();
        thread::Builder::new()
            .name("typing-engine".into())
            .spawn(move || run_session(&inner, &text, &settings))
            .map(|_| true)
            .unwrap_or_else(|_| {
                self.session().running = false;
                false
            })
    }

    pub fn stop(&self) {
        self.inner.ctl.request_stop();
    }

    /// Stop at once and record that the kill switch ended the session.
    pub fn kill(&self) {
        self.inner.ctl.request_kill();
    }

    pub fn pause(&self) {
        self.inner.ctl.set_pause(true);
    }

    /// Continue into whichever window is active after `countdown_ms` milliseconds.
    pub fn resume(&self, countdown_ms: i64) {
        if self.inner.ctl.stopped() {
            return;
        }
        {
            let mut s = self.session();
            s.resume_countdown = countdown_ms;
            s.adopt = true;
        }
        self.inner.ctl.set_pause(false);
    }

    pub fn running(&self) -> bool {
        self.session().running
    }

    /// True once a stop or kill was requested for the current or last session.
    pub fn stopped(&self) -> bool {
        self.inner.ctl.stopped()
    }

    /// True when the kill switch ended the current or last session.
    pub fn killed(&self) -> bool {
        self.inner.ctl.killed()
    }

    pub fn paused(&self) -> bool {
        self.inner.ctl.paused()
    }

    /// Seconds since the current session started, or the last session's total.
    pub fn elapsed(&self) -> f64 {
        let s = self.session();
        match (s.running, s.started_at) {
            (true, Some(t)) => t.elapsed().as_secs_f64(),
            _ => s.last_elapsed,
        }
    }

    pub fn host(&self) -> &H {
        &self.inner.host
    }

    fn session(&self) -> MutexGuard<'_, Session<H::Window>> {
        self.inner.session.lock().unwrap_or_else(|e| e.into_inner())
    }
}

fn run_session<H: Host>(inner: &Inner<H>, text: &str, settings: &Settings) {
    let started = Instant::now();
    let tokens = tokenize(&apply_caps_mode(text, settings.caps_mode));
    let total = session_total(&tokens);
    let loops = if settings.loop_count == 0 {
        u64::MAX
    } else {
        settings.loop_count as u64
    };

    let mut worker = Worker { inner, settings };
    for iteration in 1..=loops {
        inner
            .session
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .iteration = iteration;
        if !worker.run_once(&tokens, total) {
            break;
        }
    }

    let elapsed = started.elapsed().as_secs_f64();
    let completed;
    {
        let mut s = inner.session.lock().unwrap_or_else(|e| e.into_inner());
        s.last_elapsed = elapsed;
        s.started_at = None;
        s.running = false;
        completed = if inner.ctl.stopped() {
            s.iteration
        } else {
            loops
        };
    }
    inner.host.on_complete(elapsed, completed);
}

/// Keystrokes counted for progress: one per character, key or combo; pauses are free.
fn session_total(tokens: &[Token]) -> usize {
    tokens
        .iter()
        .filter(|t| !matches!(t, Token::Pause(_)))
        .count()
}

/// A chunk split into what to type, what to press, the pause, and its progress width.
struct Chunk {
    text: String,
    keys: Vec<String>,
    pause: f64,
    width: usize,
}

fn materialize(tokens: &[Token]) -> Chunk {
    let mut chunk = Chunk {
        text: String::new(),
        keys: Vec::new(),
        pause: 0.0,
        width: 0,
    };
    for token in tokens {
        match token {
            Token::Char(c) => {
                chunk.text.push(*c);
                chunk.width += 1;
            }
            Token::Pause(s) => chunk.pause += s,
            Token::Key(_) | Token::Combo { .. } => {
                chunk.keys.extend(token.key_name());
                chunk.width += 1;
            }
        }
    }
    chunk
}

/// Split tokens into batches. Typing batches hold few tokens and end after each word
/// gap, so stop stays responsive and the word delay lands after each word. Paste
/// batches hold the whole run of characters.
fn chunks(tokens: &[Token], paste: bool) -> Vec<&[Token]> {
    let limit = if paste { usize::MAX } else { TOKENS_PER_CHUNK };
    let mut out = Vec::new();
    let mut start = 0;
    for (i, token) in tokens.iter().enumerate() {
        let len = i + 1 - start;
        let ends =
            !matches!(token, Token::Char(_)) || len >= limit || (!paste && is_word_gap(token));
        if ends {
            out.push(&tokens[start..=i]);
            start = i + 1;
        }
    }
    if start < tokens.len() {
        out.push(&tokens[start..]);
    }
    out
}

struct Worker<'a, H: Host> {
    inner: &'a Inner<H>,
    settings: &'a Settings,
}

impl<H: Host> Worker<'_, H> {
    fn ctl(&self) -> &Control {
        &self.inner.ctl
    }

    fn wait(&self, seconds: f64) {
        self.inner.host.sleep(&self.inner.ctl, seconds);
    }

    fn session(&self) -> MutexGuard<'_, Session<H::Window>> {
        self.inner.session.lock().unwrap_or_else(|e| e.into_inner())
    }

    /// Type the tokens once. Returns false if stopped.
    fn run_once(&mut self, tokens: &[Token], total: usize) -> bool {
        self.countdown(self.settings.effective_start_delay_ms());
        if self.ctl().stopped() {
            return false;
        }
        let target = self.inner.host.foreground();
        self.session().target = target;

        let paste = self.settings.paste_mode;
        let mut done = 0;
        for batch in chunks(tokens, paste) {
            let chunk = materialize(batch);
            let sends = !chunk.text.is_empty() || !chunk.keys.is_empty();
            if !self.wait_for_focus(sends) {
                return false;
            }
            let interval = self.interval();
            if paste && !chunk.text.is_empty() {
                self.settle_paste();
                self.inner.host.set_clipboard(&chunk.text);
                let mut keys = vec![PASTE_KEY.to_string()];
                keys.extend(chunk.keys);
                self.inner.host.type_chunk("", &keys, interval);
                self.session().pasted_at = Some(Instant::now());
            } else if sends {
                self.inner
                    .host
                    .type_chunk(&chunk.text, &chunk.keys, interval);
            }
            done += chunk.width;
            self.inner.host.on_progress(done, total);
            if chunk.pause > 0.0 {
                self.wait(chunk.pause);
                self.session().adopt = true; // a {Sleep} hands over to the window active after it
            }
            if !paste && batch.last().is_some_and(is_word_gap) {
                if !self.ctl().wait_if_paused() {
                    return false;
                }
                self.wait(self.settings.delay_ms as f64 / 1000.0);
            }
        }
        true
    }

    /// Count down `ms` milliseconds, reporting whole seconds left (rounded up). A
    /// fractional delay waits its fraction first: 1.5 s shows 2 for 0.5 s, then 1.
    fn countdown(&self, ms: i64) {
        let mut remaining = ms.max(0);
        while remaining > 0 {
            if self.ctl().stopped() {
                return;
            }
            let shown = (remaining + 999) / 1_000;
            self.inner.host.on_countdown(shown);
            let step = remaining - (shown - 1) * 1_000;
            self.wait(step as f64 / 1_000.0);
            remaining -= step;
        }
    }

    fn interval(&self) -> f64 {
        let mut base = self.settings.speed_ms as f64 / 1000.0;
        if self.settings.human_jitter_pct > 0 {
            let jitter = self.settings.human_jitter_pct as f64 / 100.0;
            base *= 1.0 + rand::rng().random_range(-jitter..=jitter);
        }
        base.max(0.0)
    }

    /// Block while paused and make sure input goes to the target window. Returns false if stopped.
    fn wait_for_focus(&mut self, sends: bool) -> bool {
        loop {
            if !self.ctl().wait_if_paused() {
                return false;
            }
            if !sends {
                return true;
            }
            let adopt = {
                let mut s = self.session();
                std::mem::replace(&mut s.adopt, false)
            };
            if adopt {
                let countdown = std::mem::take(&mut self.session().resume_countdown);
                self.countdown(countdown);
                if self.ctl().stopped() {
                    return false;
                }
                let target = self.inner.host.foreground();
                self.session().target = target;
                return true;
            }
            // Take the target out instead of cloning it under the lock: comparing or
            // cloning a host window may call into the host runtime (Python's GIL), and
            // no lock may be held across such a call. Only this thread writes `target`.
            let target = self.session().target.take();
            let focus_moved = self.settings.focus_guard
                && target.is_some()
                && self.inner.host.foreground() != target;
            self.session().target = target;
            if focus_moved {
                self.ctl().set_pause(true);
                self.inner.host.on_focus_lost();
                continue; // wait for a resume, which adopts the new window
            }
            return true;
        }
    }

    /// Give the target time to paste the previous text before the clipboard changes.
    fn settle_paste(&self) {
        let pasted = self.session().pasted_at;
        if let Some(at) = pasted {
            let remaining = PASTE_SETTLE.saturating_sub(at.elapsed()).as_secs_f64();
            if remaining > 0.0 {
                self.wait(remaining);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::mpsc::{channel, Receiver, Sender};

    type TypeHook = Box<dyn Fn(&Recorder) + Send>;

    /// Records everything; `instant` makes waits return at once and records them.
    struct Recorder {
        typed: Mutex<Vec<(String, Vec<String>)>>,
        clipboard: Mutex<Vec<String>>,
        waits: Mutex<Vec<f64>>,
        window: Mutex<String>,
        focus_lost: Mutex<u32>,
        countdowns: Mutex<Vec<i64>>,
        /// Called after each typed chunk, to let a test move the focus.
        on_type: Mutex<Option<TypeHook>>,
        instant: bool,
        done: Mutex<Sender<()>>,
    }

    impl Host for Recorder {
        type Window = String;
        fn type_chunk(&self, chunk: &str, keys: &[String], _interval: f64) {
            self.typed
                .lock()
                .unwrap()
                .push((chunk.into(), keys.to_vec()));
            if let Some(f) = self.on_type.lock().unwrap().as_ref() {
                f(self);
            }
        }
        fn set_clipboard(&self, text: &str) {
            self.clipboard.lock().unwrap().push(text.into());
        }
        fn foreground(&self) -> Option<String> {
            Some(self.window.lock().unwrap().clone())
        }
        fn on_focus_lost(&self) {
            *self.focus_lost.lock().unwrap() += 1;
        }
        fn on_countdown(&self, remaining: i64) {
            self.countdowns.lock().unwrap().push(remaining);
        }
        fn on_complete(&self, _elapsed: f64, _iterations: u64) {
            let _ = self.done.lock().unwrap().send(());
        }
        fn sleep(&self, ctl: &Control, seconds: f64) {
            if self.instant {
                self.waits.lock().unwrap().push(seconds);
            } else {
                ctl.wait_timeout(seconds);
            }
        }
    }

    fn recorder(instant: bool) -> (Recorder, Receiver<()>) {
        let (tx, rx) = channel();
        let rec = Recorder {
            typed: Mutex::new(vec![]),
            clipboard: Mutex::new(vec![]),
            waits: Mutex::new(vec![]),
            window: Mutex::new("editor".into()),
            focus_lost: Mutex::new(0),
            countdowns: Mutex::new(vec![]),
            on_type: Mutex::new(None),
            instant,
            done: Mutex::new(tx),
        };
        (rec, rx)
    }

    fn quick() -> Settings {
        Settings {
            speed_ms: 0,
            start_delay_ms: 0,
            ..Settings::default()
        }
    }

    fn run(
        text: &str,
        settings: &Settings,
        rec: Recorder,
        rx: &Receiver<()>,
    ) -> Arc<Inner<Recorder>> {
        let engine = Engine::new(rec);
        assert!(engine.start(text, settings));
        rx.recv_timeout(Duration::from_secs(10))
            .expect("session finished");
        Arc::clone(&engine.inner)
    }

    fn typed_text(rec: &Recorder) -> String {
        rec.typed
            .lock()
            .unwrap()
            .iter()
            .map(|(c, _)| c.as_str())
            .collect()
    }

    #[test]
    fn types_text_and_presses_keys_in_order() {
        let (rec, rx) = recorder(true);
        let inner = run("abc{Left}{Backspace}X{F5}y", &quick(), rec, &rx);
        let typed = inner.host.typed.lock().unwrap().clone();
        assert_eq!(
            typed,
            vec![
                ("abc".into(), vec!["left".into()]),
                ("".into(), vec!["backspace".into()]),
                ("X".into(), vec!["f5".into()]),
                ("y".into(), vec![]),
            ]
        );
    }

    #[test]
    fn word_pause_after_every_word() {
        let (rec, rx) = recorder(true);
        let settings = Settings {
            delay_ms: 50,
            ..quick()
        };
        let inner = run("hello big world{Enter}bye", &settings, rec, &rx);
        assert_eq!(*inner.host.waits.lock().unwrap(), vec![0.05, 0.05, 0.05]);
        assert_eq!(typed_text(&inner.host), "hello big worldbye");
    }

    #[test]
    fn sleep_marker_waits() {
        let (rec, rx) = recorder(true);
        let inner = run("ab{Sleep 300}cd", &quick(), rec, &rx);
        assert_eq!(*inner.host.waits.lock().unwrap(), vec![0.3]);
        assert_eq!(typed_text(&inner.host), "abcd");
    }

    #[test]
    fn loop_count_repeats() {
        let (rec, rx) = recorder(true);
        let settings = Settings {
            loop_count: 3,
            ..quick()
        };
        let inner = run("x", &settings, rec, &rx);
        assert_eq!(typed_text(&inner.host), "xxx");
    }

    #[test]
    fn paste_mode_pastes_whole_text_with_one_shortcut() {
        let (rec, rx) = recorder(true);
        let settings = Settings {
            paste_mode: true,
            ..quick()
        };
        let inner = run("hello big world", &settings, rec, &rx);
        assert_eq!(
            *inner.host.clipboard.lock().unwrap(),
            vec!["hello big world"]
        );
        assert_eq!(
            *inner.host.typed.lock().unwrap(),
            vec![("".into(), vec![PASTE_KEY.into()])]
        );
        assert!(inner.host.waits.lock().unwrap().is_empty());
    }

    #[test]
    fn paste_settles_before_replacing_clipboard() {
        let (rec, rx) = recorder(true);
        let settings = Settings {
            paste_mode: true,
            ..quick()
        };
        let inner = run("one{Tab}two", &settings, rec, &rx);
        let waits = inner.host.waits.lock().unwrap().clone();
        assert_eq!(waits.len(), 1);
        assert!(waits[0] > 0.0 && waits[0] <= PASTE_SETTLE.as_secs_f64());
    }

    #[test]
    fn focus_change_pauses_and_resume_adopts_new_window() {
        let (rec, rx) = recorder(false);
        *rec.on_type.lock().unwrap() = Some(Box::new(|r: &Recorder| {
            *r.window.lock().unwrap() = "chat".into(); // the user alt-tabbed
        }));
        let engine = Engine::new(rec);
        assert!(engine.start("x".repeat(40).as_str(), &quick()));
        let deadline = Instant::now() + Duration::from_secs(5);
        while !engine.paused() && Instant::now() < deadline {
            thread::sleep(Duration::from_millis(5));
        }
        assert!(engine.paused());
        assert_eq!(*engine.host().focus_lost.lock().unwrap(), 1);
        engine.resume(0);
        rx.recv_timeout(Duration::from_secs(5)).expect("finished");
        assert_eq!(typed_text(engine.host()).len(), 40);
        assert_eq!(*engine.host().focus_lost.lock().unwrap(), 1);
    }

    #[test]
    fn guard_can_be_switched_off() {
        let (rec, rx) = recorder(true);
        *rec.on_type.lock().unwrap() = Some(Box::new(|r: &Recorder| {
            *r.window.lock().unwrap() = "chat".into();
        }));
        let settings = Settings {
            focus_guard: false,
            ..quick()
        };
        let inner = run("x".repeat(40).as_str(), &settings, rec, &rx);
        assert_eq!(*inner.host.focus_lost.lock().unwrap(), 0);
    }

    #[test]
    fn stop_during_countdown_types_nothing() {
        let (rec, rx) = recorder(false);
        let settings = Settings {
            start_delay_ms: 30_000,
            ..quick()
        };
        let engine = Engine::new(rec);
        assert!(engine.start("x", &settings));
        thread::sleep(Duration::from_millis(50));
        engine.stop();
        rx.recv_timeout(Duration::from_secs(5)).expect("stopped");
        assert!(engine.host().typed.lock().unwrap().is_empty());
        assert!(!engine.running());
    }

    #[test]
    fn second_start_while_running_is_refused() {
        let (rec, _rx) = recorder(false);
        let settings = Settings {
            start_delay_ms: 30_000,
            ..quick()
        };
        let engine = Engine::new(rec);
        assert!(engine.start("x", &settings));
        assert!(!engine.start("y", &settings));
        engine.stop();
    }

    #[test]
    fn fractional_start_delay_waits_its_fraction_first() {
        let (rec, rx) = recorder(true);
        let settings = Settings {
            start_delay_ms: 1_500,
            ..quick()
        };
        let inner = run("x", &settings, rec, &rx);
        assert_eq!(*inner.host.countdowns.lock().unwrap(), vec![2, 1]);
        assert_eq!(*inner.host.waits.lock().unwrap(), vec![0.5, 1.0]);
    }

    #[test]
    fn disabled_start_delay_types_at_once() {
        let (rec, rx) = recorder(true);
        let settings = Settings {
            start_delay_ms: 3_000,
            start_delay_enabled: false,
            ..quick()
        };
        let inner = run("x", &settings, rec, &rx);
        assert!(inner.host.countdowns.lock().unwrap().is_empty());
        assert!(inner.host.waits.lock().unwrap().is_empty());
        assert_eq!(typed_text(&inner.host), "x");
    }

    #[test]
    fn kill_during_a_sleep_ends_the_session_at_once() {
        let (rec, rx) = recorder(false);
        let engine = Engine::new(rec);
        assert!(engine.start("a{Sleep 60000}b", &quick()));
        thread::sleep(Duration::from_millis(50));
        let killed_at = Instant::now();
        engine.kill();
        rx.recv_timeout(Duration::from_secs(2)).expect("killed");
        assert!(killed_at.elapsed() < Duration::from_millis(500));
        assert_eq!(typed_text(engine.host()), "a");
        assert!(engine.killed() && engine.stopped() && !engine.running());
    }

    #[test]
    fn kill_right_after_start_is_not_wiped() {
        let (rec, rx) = recorder(false);
        let settings = Settings {
            start_delay_ms: 30_000,
            ..quick()
        };
        let engine = Engine::new(rec);
        assert!(engine.start("x", &settings));
        engine.kill();
        rx.recv_timeout(Duration::from_secs(2)).expect("killed");
        assert!(engine.host().typed.lock().unwrap().is_empty());
        assert!(engine.killed());
    }

    #[test]
    fn a_new_session_clears_the_kill() {
        let (rec, rx) = recorder(true);
        let engine = Engine::new(rec);
        assert!(engine.start("x", &quick()));
        rx.recv_timeout(Duration::from_secs(2)).expect("first");
        engine.kill();
        assert!(engine.killed());
        assert!(engine.start("y", &quick()));
        rx.recv_timeout(Duration::from_secs(2)).expect("second");
        assert!(!engine.killed());
        assert_eq!(typed_text(engine.host()), "xy");
    }
}
