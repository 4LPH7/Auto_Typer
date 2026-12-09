//! Settings with JSON persistence. Port of `auto_typer/config.py`.

use std::fs;
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};

use crate::keys::CapsMode;

const SETTINGS_DIR_NAME: &str = "AutoTyper";
const SETTINGS_FILE_NAME: &str = "settings.json";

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
    pub start_countdown_s: i64,
    pub start_hotkey: Vec<String>,
    pub pause_hotkey: Vec<String>,
    pub stop_hotkey: Vec<String>,
    pub run_in_background: bool,
    pub paste_mode: bool,
    pub focus_guard: bool,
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
            start_countdown_s: 3,
            start_hotkey: Vec::new(),
            pause_hotkey: Vec::new(),
            stop_hotkey: Vec::new(),
            run_in_background: true,
            paste_mode: false,
            focus_guard: true,
        }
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
            start_countdown_s: self.start_countdown_s.clamp(0, 30),
            ..self.clone()
        }
    }

    /// Parse a JSON document; anything unreadable gives the defaults.
    pub fn from_json(text: &str) -> Settings {
        serde_json::from_str::<Settings>(text)
            .map(|s| s.validated())
            .unwrap_or_default()
    }

    pub fn to_json(&self) -> String {
        serde_json::to_string_pretty(self).unwrap_or_else(|_| "{}".to_string())
    }
}

/// Load from `path` (or the default path). Missing or corrupt files give defaults.
pub fn load_settings(path: Option<&Path>) -> Settings {
    let path = path.map(Path::to_path_buf).unwrap_or_else(settings_path);
    match fs::read_to_string(path) {
        Ok(text) => Settings::from_json(&text),
        Err(_) => Settings::default(),
    }
}

/// Persist to `path` (or the default path). Returns false on any IO error.
pub fn save_settings(settings: &Settings, path: Option<&Path>) -> bool {
    let path = path.map(Path::to_path_buf).unwrap_or_else(settings_path);
    if let Some(parent) = path.parent() {
        if fs::create_dir_all(parent).is_err() {
            return false;
        }
    }
    fs::write(path, settings.to_json()).is_ok()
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
            start_countdown_s: 100,
            ..Settings::default()
        }
        .validated();
        assert_eq!((s.speed_ms, s.delay_ms, s.loop_count), (0, 10_000, 0));
        assert_eq!((s.human_jitter_pct, s.start_countdown_s), (100, 30));
    }
}
