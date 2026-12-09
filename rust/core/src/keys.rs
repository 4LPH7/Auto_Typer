//! Text tokenizer: characters, special keys, key combos and pauses.
//!
//! Port of `auto_typer/keys.py`. Unknown `{...}` sequences are typed literally.

use serde::{Deserialize, Serialize};

pub const MAX_PAUSE_MS: u64 = 60_000;

const WORD_GAP_KEYS: [&str; 3] = ["enter", "tab", "space"];

/// Canonical special key name for a user-facing name (case-insensitive).
pub fn normalize_key_name(name: &str) -> Option<&'static str> {
    let key = name.trim().to_lowercase();
    Some(match key.as_str() {
        "enter" | "return" => "enter",
        "tab" => "tab",
        "space" => "space",
        "backspace" => "backspace",
        "delete" | "del" => "delete",
        "esc" | "escape" => "esc",
        "up" => "up",
        "down" => "down",
        "left" => "left",
        "right" => "right",
        "home" => "home",
        "end" => "end",
        "pageup" => "pageup",
        "pagedown" => "pagedown",
        "win" | "windows" => "win",
        "f1" => "f1",
        "f2" => "f2",
        "f3" => "f3",
        "f4" => "f4",
        "f5" => "f5",
        "f6" => "f6",
        "f7" => "f7",
        "f8" => "f8",
        "f9" => "f9",
        "f10" => "f10",
        "f11" => "f11",
        "f12" => "f12",
        _ => return None,
    })
}

/// Canonical modifier name for a modifier alias.
fn normalize_modifier(name: &str) -> Option<&'static str> {
    Some(match name {
        "ctrl" | "control" => "ctrl",
        "alt" => "alt",
        "shift" => "shift",
        "win" | "windows" | "cmd" | "super" => "win",
        _ => return None,
    })
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum CapsMode {
    AsIs,
    Uppercase,
    Lowercase,
    SentenceCase,
}

impl CapsMode {
    pub fn parse(raw: &str) -> Option<CapsMode> {
        match raw {
            "as_is" => Some(CapsMode::AsIs),
            "uppercase" => Some(CapsMode::Uppercase),
            "lowercase" => Some(CapsMode::Lowercase),
            "sentence_case" => Some(CapsMode::SentenceCase),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, PartialEq)]
pub enum Token {
    Char(char),
    /// A named special key, canonical name such as `enter` or `f5`.
    Key(String),
    /// Modifiers held while pressing `key`, e.g. ctrl+shift+s.
    Combo {
        modifiers: Vec<String>,
        key: String,
    },
    /// A wait in seconds; nothing is typed.
    Pause(f64),
}

impl Token {
    /// The key name as the writer receives it (`enter`, `ctrl+shift+s`).
    pub fn key_name(&self) -> Option<String> {
        match self {
            Token::Key(name) => Some(name.clone()),
            Token::Combo { modifiers, key } => {
                let mut parts = modifiers.clone();
                parts.push(key.clone());
                Some(parts.join("+"))
            }
            _ => None,
        }
    }
}

/// Interpret the inside of a `{...}` marker, or None if it is not one.
pub fn parse_marker(raw: &str) -> Option<Token> {
    if let Some(name) = normalize_key_name(raw) {
        return Some(Token::Key(name.to_string()));
    }
    if let Some(seconds) = parse_pause(raw) {
        return Some(Token::Pause(seconds));
    }
    parse_combo(raw)
}

/// `Sleep 500`, `Delay 500`, `Wait 500`, `Pause 500` (case-insensitive), in ms.
fn parse_pause(raw: &str) -> Option<f64> {
    let text = raw.trim();
    let split = text.find(char::is_whitespace)?;
    let word = text[..split].to_lowercase();
    if !matches!(word.as_str(), "sleep" | "delay" | "wait" | "pause") {
        return None;
    }
    let digits = text[split..].trim_start();
    if digits.is_empty() || !digits.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let ms: u64 = digits.parse().unwrap_or(u64::MAX);
    Some(ms.min(MAX_PAUSE_MS) as f64 / 1000.0)
}

fn parse_combo(raw: &str) -> Option<Token> {
    let parts: Vec<String> = raw.split('+').map(|p| p.trim().to_lowercase()).collect();
    if parts.len() < 2 || parts.iter().any(|p| p.is_empty()) {
        return None;
    }
    let (last, held) = parts.split_last()?;
    let mut modifiers: Vec<String> = Vec::new();
    for name in held {
        let canonical = normalize_modifier(name)?.to_string();
        if !modifiers.contains(&canonical) {
            modifiers.push(canonical);
        }
    }
    let key = match normalize_key_name(last) {
        Some(name) => name.to_string(),
        None if last.chars().count() == 1 => last.clone(),
        None => return None,
    };
    Some(Token::Combo { modifiers, key })
}

/// Split text into single characters and marker tokens.
pub fn tokenize(text: &str) -> Vec<Token> {
    let mut tokens = Vec::new();
    let mut rest = text;
    while let Some(open) = rest.find('{') {
        let after = &rest[open + 1..];
        match after.find(['{', '}']) {
            Some(i) if i > 0 && after.as_bytes()[i] == b'}' => {
                tokens.extend(rest[..open].chars().map(Token::Char));
                match parse_marker(&after[..i]) {
                    Some(marker) => tokens.push(marker),
                    None => tokens.extend(rest[open..open + i + 2].chars().map(Token::Char)),
                }
                rest = &rest[open + i + 2..];
            }
            _ => {
                // A '{' with no closing brace before the next '{' is plain text.
                tokens.extend(rest[..=open].chars().map(Token::Char));
                rest = &rest[open + 1..];
            }
        }
    }
    tokens.extend(rest.chars().map(Token::Char));
    tokens
}

pub fn apply_caps_mode(text: &str, mode: CapsMode) -> String {
    match mode {
        CapsMode::AsIs => text.to_string(),
        CapsMode::Uppercase => text.to_uppercase(),
        CapsMode::Lowercase => text.to_lowercase(),
        CapsMode::SentenceCase => sentence_case(text),
    }
}

/// Capitalize the first letter after `.`, `!`, `?`, newlines and the text start.
fn sentence_case(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let mut capitalize_next = true;
    for ch in text.chars() {
        if capitalize_next && ch.is_alphabetic() {
            out.extend(ch.to_uppercase());
            capitalize_next = false;
        } else {
            out.push(ch);
            if matches!(ch, '.' | '!' | '?' | '\n') {
                capitalize_next = true;
            }
        }
    }
    out
}

/// Whether a token separates words: whitespace, or the Enter, Tab or Space key.
pub fn is_word_gap(token: &Token) -> bool {
    match token {
        Token::Char(c) => c.is_whitespace(),
        Token::Key(name) => WORD_GAP_KEYS.contains(&name.as_str()),
        _ => false,
    }
}

/// Key presses the tokens take: one per character, key or combo.
pub fn keystrokes(tokens: &[Token]) -> usize {
    tokens
        .iter()
        .map(|t| match t {
            Token::Pause(_) => 0,
            _ => 1,
        })
        .sum()
}

/// Total seconds spent in pauses.
pub fn pause_seconds(tokens: &[Token]) -> f64 {
    tokens
        .iter()
        .filter_map(|t| match t {
            Token::Pause(s) => Some(*s),
            _ => None,
        })
        .sum()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn key(name: &str) -> Token {
        Token::Key(name.into())
    }

    fn combo(mods: &[&str], k: &str) -> Token {
        Token::Combo {
            modifiers: mods.iter().map(|m| m.to_string()).collect(),
            key: k.into(),
        }
    }

    #[test]
    fn plain_text_and_keys() {
        assert_eq!(
            tokenize("a{Enter}b"),
            vec![Token::Char('a'), key("enter"), Token::Char('b')]
        );
        assert_eq!(tokenize("{ENTER}{enter}"), vec![key("enter"), key("enter")]);
        assert_eq!(tokenize("{F5}"), vec![key("f5")]);
    }

    #[test]
    fn unknown_and_unmatched_braces_are_literal() {
        let literal: Vec<Token> = "{Nope}".chars().map(Token::Char).collect();
        assert_eq!(tokenize("{Nope}"), literal);
        assert_eq!(
            tokenize("a{b"),
            vec![Token::Char('a'), Token::Char('{'), Token::Char('b')]
        );
        assert_eq!(
            tokenize("{}"),
            "{}".chars().map(Token::Char).collect::<Vec<_>>()
        );
    }

    #[test]
    fn plain_brace_before_a_real_marker_still_matches() {
        assert_eq!(
            tokenize("a{b{Enter}"),
            vec![
                Token::Char('a'),
                Token::Char('{'),
                Token::Char('b'),
                key("enter")
            ]
        );
    }

    #[test]
    fn combos_normalize_aliases_and_dedupe() {
        assert_eq!(tokenize("{Ctrl+A}"), vec![combo(&["ctrl"], "a")]);
        assert_eq!(
            tokenize("{Shift+Ctrl+S}"),
            vec![combo(&["shift", "ctrl"], "s")]
        );
        assert_eq!(tokenize("{Control + c}"), vec![combo(&["ctrl"], "c")]);
        assert_eq!(tokenize("{Windows+d}"), vec![combo(&["win"], "d")]);
        assert_eq!(tokenize("{Ctrl+Ctrl+a}"), vec![combo(&["ctrl"], "a")]);
    }

    #[test]
    fn malformed_combos_are_literal() {
        for raw in ["{Ctrl+}", "{+A}", "{Foo+A}", "{Ctrl+ab}", "{A+B}"] {
            let literal: Vec<Token> = raw.chars().map(Token::Char).collect();
            assert_eq!(tokenize(raw), literal, "{raw}");
        }
    }

    #[test]
    fn pauses_capped_and_aliased() {
        assert_eq!(tokenize("{Sleep 500}"), vec![Token::Pause(0.5)]);
        assert_eq!(tokenize("{delay 250}"), vec![Token::Pause(0.25)]);
        assert_eq!(tokenize("{Sleep 999999}"), vec![Token::Pause(60.0)]);
        assert_eq!(
            tokenize("{Sleep}"),
            "{Sleep}".chars().map(Token::Char).collect::<Vec<_>>()
        );
    }

    #[test]
    fn counts_keystrokes_and_pauses() {
        let tokens = tokenize("ab{Sleep 100}c{Sleep 400}");
        assert_eq!(keystrokes(&tokens), 3);
        assert!((pause_seconds(&tokens) - 0.5).abs() < 1e-9);
        assert_eq!(keystrokes(&tokenize("a{Ctrl+V}b")), 3);
    }

    #[test]
    fn word_gaps() {
        assert!(is_word_gap(&Token::Char(' ')));
        assert!(is_word_gap(&key("tab")));
        assert!(!is_word_gap(&key("esc")));
        assert!(!is_word_gap(&Token::Char('x')));
    }

    #[test]
    fn caps_modes() {
        assert_eq!(apply_caps_mode("HeLLo", CapsMode::Lowercase), "hello");
        assert_eq!(
            apply_caps_mode("hello WORLD. more TEXT!", CapsMode::SentenceCase),
            "Hello WORLD. More TEXT!"
        );
        assert_eq!(
            apply_caps_mode("first\nsecond?third!fourth", CapsMode::SentenceCase),
            "First\nSecond?Third!Fourth"
        );
        assert_eq!(
            tokenize(&apply_caps_mode(
                "a{Enter}{Ctrl+s}{Sleep 10}",
                CapsMode::Uppercase
            )),
            vec![
                Token::Char('A'),
                key("enter"),
                combo(&["ctrl"], "s"),
                Token::Pause(0.01)
            ]
        );
    }
}
