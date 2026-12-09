"""Text tokenizer: converts raw text into characters and special-key tokens.

A token is a plain single-character string or one of three markers:

* :class:`SpecialKey` — ``{Enter}``, ``{F5}``, ``{Win}`` and friends
* :class:`KeyCombo` — ``{Ctrl+A}``, ``{Ctrl+Shift+S}``, ``{Alt+F4}``, ``{Win+R}``
* :class:`Pause` — ``{Sleep 500}`` (also ``Delay`` / ``Wait``), in milliseconds

Unknown ``{...}`` sequences are typed literally.

The tokenizer itself lives in the Rust core (``auto_typer._core``); this module
keeps the Python token types the GUI and tests use.
"""

from __future__ import annotations

from collections.abc import Iterable
from dataclasses import dataclass
from enum import StrEnum

from . import _core


class CapsMode(StrEnum):
    AS_IS = "as_is"
    UPPERCASE = "uppercase"
    LOWERCASE = "lowercase"
    SENTENCE_CASE = "sentence_case"


@dataclass(frozen=True, slots=True)
class SpecialKey:
    """A named special key (e.g. Enter, F5) to be pressed rather than typed."""

    name: str  # canonical key name


@dataclass(frozen=True, slots=True)
class KeyCombo:
    """A key pressed while modifiers are held, e.g. Ctrl+Shift+S."""

    modifiers: tuple[str, ...]  # canonical modifier names: ctrl, alt, shift, win
    key: str  # a canonical special key name, or a single lower-case character

    @property
    def name(self) -> str:
        """The combo as the writer receives it: ``ctrl+shift+s``."""
        return "+".join((*self.modifiers, self.key))


@dataclass(frozen=True, slots=True)
class Pause:
    """A wait in the middle of the text; nothing is typed."""

    seconds: float


Token = str | SpecialKey | KeyCombo | Pause


def _from_tuple(raw: tuple) -> Token:
    """Convert a token tuple from the Rust core into the Python token types."""
    kind = raw[0]
    if kind == "char":
        return raw[1]
    if kind == "key":
        return SpecialKey(raw[1])
    if kind == "combo":
        return KeyCombo(tuple(raw[1]), raw[2])
    return Pause(raw[1])


def _to_tuple(token: Token) -> tuple:
    if isinstance(token, str):
        return ("char", token)
    if isinstance(token, SpecialKey):
        return ("key", token.name)
    if isinstance(token, KeyCombo):
        return ("combo", list(token.modifiers), token.key)
    return ("pause", token.seconds)


def is_word_gap(token: Token) -> bool:
    """True for a token between words: whitespace, or the Enter, Tab or Space key."""
    return _core.is_word_gap(_to_tuple(token))


def keystrokes(tokens: Iterable[Token]) -> int:
    """How many key presses *tokens* take: one per character, key or combo."""
    return _core.keystrokes([_to_tuple(t) for t in tokens])


def pause_seconds(tokens: Iterable[Token]) -> float:
    """The total time *tokens* spend in ``{Sleep}`` pauses."""
    return _core.pause_seconds([_to_tuple(t) for t in tokens])


def normalize_key_name(name: str) -> str | None:
    """Return the canonical key name for *name*, or None if unknown."""
    return _core.normalize_key_name(name)


def parse_marker(raw: str) -> Token | None:
    """Interpret the inside of a ``{...}`` marker, or None if it isn't one."""
    token = _core.parse_marker(raw)
    return None if token is None else _from_tuple(token)


def tokenize(text: str) -> list[Token]:
    """Split *text* into single characters and marker tokens."""
    return [_from_tuple(t) for t in _core.tokenize(text)]


def apply_caps_mode(text: str, mode: CapsMode | str) -> str:
    """Transform *text* according to *mode*.

    Sentence case capitalizes the first letter after sentence boundaries
    (``.``, ``!``, ``?``, newlines) without altering the rest of the text.
    Markers keep working whatever the case: ``{ENTER}`` is still Enter.
    """
    return _core.apply_caps_mode(text, CapsMode(mode).value)
