//! Settings with JSON persistence. Port of `auto_typer/config.py`.

use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

use serde::{Deserialize, Serialize};

use crate::keys::CapsMode;

const SETTINGS_DIR_NAME: &str = "AutoTyper";
const SETTINGS_FILE_NAME: &str = "settings.json";
/// A Windows file name is at most 260 characters.
const MAX_LOCK_APP_CHARS: usize = 260;

/// `%APPDATA%/AutoTyper/settings.json`, falling back to the home directory.
pub fn settings_path() -> PathBuf {
    let base = std::env::var_os("APPDATA")
        .or_else(|| std::env::var_os("USERPROFILE"))
        .or_else(|| std::env::var_os("HOME"))
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("."));
    base.join(SETTINGS_DIR_NAME).join(SETTINGS_FILE_NAME)
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct Settings {
    pub speed_ms: i64,
    pub delay_ms: i64,
    pub caps_mode: CapsMode,
    pub hotkey: Vec<String>,
    pub dark_mode: bool,
    pub loop_count: i64,
    pub human_jitter_pct: i64,
    /// Wait before typing starts, in milliseconds (0–30 000), when enabled.
    pub start_delay_ms: i64,
    /// Off: typing starts the moment it is triggered.
    pub start_delay_enabled: bool,
    pub start_hotkey: Vec<String>,
    pub pause_hotkey: Vec<String>,
    pub stop_hotkey: Vec<String>,
    /// Kill switch hotkey; modifier sides are matched loosely by the listener.
    pub kill_hotkey: Vec<String>,
    pub run_in_background: bool,
    pub paste_mode: bool,
    pub focus_guard: bool,
    /// Lock typing to one app, by process name (`notepad.exe`): keys are sent only
    /// while it has focus, and typing waits when it hasn't. Empty: off. The desktop
    /// checks the focus (auto_typer/typer.py); the core only stores the name.
    pub lock_app: String,
    /// Master switch: off (Standby) disarms every trigger.
    pub armed: bool,
    /// Set by the kill switch; only the desktop may re-arm while it is set.
    pub kill_lock: bool,
    /// Load newly copied text into the text box.
    pub clipboard_mode: bool,
    /// Start the phone remote with the app, so paired phones reconnect.
    pub remote_enabled: bool,
    /// The name phones see when they look for PCs (mDNS); never the computer name.
    pub pc_name: String,
    /// Look for a newer release at startup.
    pub check_updates: bool,
}

impl Default for Settings {
    fn default() -> Self {
        Settings {
            speed_ms: 25,
            delay_ms: 0,
            caps_mode: CapsMode::AsIs,
            hotkey: Vec::new(),
            dark_mode: true,
            loop_count: 1,
            human_jitter_pct: 0,
            start_delay_ms: 3_000,
            start_delay_enabled: true,
            start_hotkey: Vec::new(),
            pause_hotkey: Vec::new(),
            stop_hotkey: Vec::new(),
            kill_hotkey: vec!["ctrl".into(), "alt".into(), "backspace".into()],
            run_in_background: true,
            paste_mode: false,
            focus_guard: true,
            lock_app: String::new(),
            armed: true,
            kill_lock: false,
            clipboard_mode: false,
            remote_enabled: false,
            pc_name: "Auto Typer PC".into(),
            check_updates: true,
        }
    }
}

/// Settings files from 2.3.0 and earlier store the start delay as whole seconds
/// in `start_countdown_s`; carry it over when `start_delay_ms` is missing.
fn migrate(value: &mut serde_json::Value) {
    let Some(object) = value.as_object_mut() else {
        return;
    };
    if object.contains_key("start_delay_ms") {
        return;
    }
    if let Some(seconds) = object.get("start_countdown_s").and_then(|v| v.as_i64()) {
        object.insert(
            "start_delay_ms".into(),
            seconds.saturating_mul(1_000).into(),
        );
    }
}

impl Settings {
    /// Copy with out-of-range numbers clamped to safe values.
    pub fn validated(&self) -> Settings {
        Settings {
            speed_ms: self.speed_ms.clamp(0, 10_000),
            delay_ms: self.delay_ms.clamp(0, 10_000),
            loop_count: self.loop_count.clamp(0, 10_000),
            human_jitter_pct: self.human_jitter_pct.clamp(0, 100),
            start_delay_ms: self.start_delay_ms.clamp(0, 30_000),
            lock_app: self
                .lock_app
                .trim()
                .chars()
                .take(MAX_LOCK_APP_CHARS)
                .collect(),
            ..self.clone()
        }
    }

    /// Parse a JSON document; anything unreadable gives the defaults.
    pub fn from_json(text: &str) -> Settings {
        Self::try_from_json(text).unwrap_or_default()
    }

    /// Parse a JSON document (migrated and clamped), or None if it can't be read.
    pub fn try_from_json(text: &str) -> Option<Settings> {
        let mut value = serde_json::from_str::<serde_json::Value>(text).ok()?;
        migrate(&mut value);
        serde_json::from_value::<Settings>(value)
            .ok()
            .map(|s| s.validated())
    }

    /// The defaults on Standby, for a settings file that exists but is unreadable.
    pub fn fail_closed() -> Settings {
        Settings {
            armed: false,
            ..Settings::default()
        }
    }

    /// The start delay to apply, in milliseconds: 0 when the delay is switched off.
    pub fn effective_start_delay_ms(&self) -> i64 {
        if self.start_delay_enabled {
            self.start_delay_ms.max(0)
        } else {
            0
        }
    }

    pub fn to_json(&self) -> String {
        serde_json::to_string_pretty(self).unwrap_or_else(|_| "{}".to_string())
    }
}

/// Load from `path` (or the default path). A missing file gives the defaults.
///
/// A file that exists but can't be read gives the defaults on Standby: it may
/// have held a kill lock, and losing the file must not silently re-arm typing.
pub fn load_settings(path: Option<&Path>) -> Settings {
    let path = path.map(Path::to_path_buf).unwrap_or_else(settings_path);
    match fs::read_to_string(&path) {
        Ok(text) => Settings::try_from_json(&text).unwrap_or_else(Settings::fail_closed),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Settings::default(),
        Err(_) => Settings::fail_closed(),
    }
}

/// Persist to `path` (or the default path). Returns false on any IO error.
///
/// Written to a temporary file and renamed over the old one, so a crash or two
/// concurrent saves never leave a half-written settings file.
pub fn save_settings(settings: &Settings, path: Option<&Path>) -> bool {
    static NEXT: AtomicU64 = AtomicU64::new(0);
    let path = path.map(Path::to_path_buf).unwrap_or_else(settings_path);
    if let Some(parent) = path.parent() {
        if fs::create_dir_all(parent).is_err() {
            return false;
        }
    }
    let unique = NEXT.fetch_add(1, Ordering::Relaxed);
    let tmp = path.with_extension(format!("json.{}.{unique}.tmp", std::process::id()));
    if fs::write(&tmp, settings.to_json()).is_err() {
        return false;
    }
    let renamed = fs::rename(&tmp, &path).is_ok(); // replaces the old file, also on Windows
    if !renamed {
        let _ = fs::remove_file(&tmp);
    }
    renamed
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn defaults_match_python() {
        let s = Settings::default();
        assert_eq!(s.speed_ms, 25);
        assert_eq!(s.caps_mode, CapsMode::AsIs);
        assert_eq!(s.loop_count, 1);
        assert!(s.focus_guard);
    }

    #[test]
    fn round_trip_through_a_file() {
        let dir = std::env::temp_dir().join(format!("at-cfg-{}", std::process::id()));
        let path = dir.join("settings.json");
        let original = Settings {
            speed_ms: 10,
            caps_mode: CapsMode::Uppercase,
            hotkey: vec!["ctrl".into(), "alt".into(), "t".into()],
            dark_mode: false,
            ..Settings::default()
        };
        assert!(save_settings(&original, Some(&path)));
        assert_eq!(load_settings(Some(&path)), original);
        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn missing_or_corrupt_gives_defaults() {
        assert_eq!(
            load_settings(Some(Path::new("no/such/file.json"))),
            Settings::default()
        );
        assert_eq!(Settings::from_json("{not json"), Settings::default());
    }

    #[test]
    fn an_unreadable_settings_file_loads_on_standby() {
        let dir = std::env::temp_dir().join(format!("at-cfg-bad-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let path = dir.join("settings.json");
        fs::write(&path, r#"{"kill_lock": true, "speed_ms": "fast"}"#).unwrap();
        let loaded = load_settings(Some(&path));
        assert!(!loaded.armed, "a lost kill lock must not re-arm typing");
        assert_eq!(loaded.speed_ms, Settings::default().speed_ms);
        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn saving_leaves_no_temporary_files() {
        let dir = std::env::temp_dir().join(format!("at-cfg-tmp-{}", std::process::id()));
        let path = dir.join("settings.json");
        assert!(save_settings(&Settings::default(), Some(&path)));
        assert!(save_settings(&Settings::default(), Some(&path)));
        let names: Vec<_> = fs::read_dir(&dir)
            .unwrap()
            .map(|e| e.unwrap().file_name())
            .collect();
        assert_eq!(names, vec![std::ffi::OsString::from("settings.json")]);
        let _ = fs::remove_dir_all(dir);
    }

    #[test]
    fn unknown_fields_ignored_and_bad_types_rejected() {
        assert_eq!(
            Settings::from_json(r#"{"speed_ms":5,"future":1}"#).speed_ms,
            5
        );
        assert_eq!(
            Settings::from_json(r#"{"speed_ms":"fast"}"#),
            Settings::default()
        );
    }

    #[test]
    fn validated_clamps_ranges() {
        let s = Settings {
            speed_ms: -5,
            delay_ms: 99_999,
            loop_count: -1,
            human_jitter_pct: 500,
            start_delay_ms: 100_000,
            ..Settings::default()
        }
        .validated();
        assert_eq!((s.speed_ms, s.delay_ms, s.loop_count), (0, 10_000, 0));
        assert_eq!((s.human_jitter_pct, s.start_delay_ms), (100, 30_000));
    }

    #[test]
    fn lock_app_defaults_off_and_is_trimmed_and_capped() {
        assert_eq!(Settings::default().lock_app, "");
        let s = Settings {
            lock_app: format!("  {}  ", "a".repeat(400)),
            ..Settings::default()
        }
        .validated();
        assert_eq!(s.lock_app.len(), MAX_LOCK_APP_CHARS);
        let s = Settings::from_json(r#"{"lock_app": " notepad.exe "}"#);
        assert_eq!(s.lock_app, "notepad.exe");
    }

    #[test]
    fn old_countdown_seconds_become_the_start_delay() {
        let s = Settings::from_json(r#"{"start_countdown_s": 5, "speed_ms": 40}"#);
        assert_eq!((s.start_delay_ms, s.speed_ms), (5_000, 40));
        assert!(s.start_delay_enabled);
        // A file that already has the new field keeps it.
        let s = Settings::from_json(r#"{"start_countdown_s": 5, "start_delay_ms": 1500}"#);
        assert_eq!(s.start_delay_ms, 1_500);
        // A 2.3.0 file without either gets the defaults for every new field.
        let s = Settings::from_json(r#"{"speed_ms": 40}"#);
        assert_eq!(s.start_delay_ms, 3_000);
        assert!(s.armed && !s.kill_lock);
        assert_eq!(s.kill_hotkey, vec!["ctrl", "alt", "backspace"]);
    }

    #[test]
    fn disabled_delay_is_zero() {
        let s = Settings {
            start_delay_ms: 2_500,
            start_delay_enabled: false,
            ..Settings::default()
        };
        assert_eq!(s.effective_start_delay_ms(), 0);
        assert_eq!(
            Settings {
                start_delay_enabled: true,
                ..s
            }
            .effective_start_delay_ms(),
            2_500
        );
    }
}
