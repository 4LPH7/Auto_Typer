"""Global hotkey handling via pynput.

The listener runs on its own daemon thread; it never touches Tk directly.
Instead it invokes callbacks which the GUI marshals onto the main loop.
"""

from __future__ import annotations

import threading
from collections.abc import Callable
from typing import Any

from pynput import keyboard

# Modifier keys that may be part of a registered combination.
_MODIFIER_NAMES = {"ctrl", "ctrl_l", "ctrl_r", "alt", "alt_l", "alt_r", "alt_gr",
                   "shift", "shift_l", "shift_r", "cmd", "cmd_l", "cmd_r", "win"}

# How keys read on a keycap; left and right variants look the same.
_PRETTY_NAMES = {
    "ctrl": "Ctrl", "ctrl_l": "Ctrl", "ctrl_r": "Ctrl",
    "alt": "Alt", "alt_l": "Alt", "alt_r": "Alt", "alt_gr": "AltGr",
    "shift": "Shift", "shift_l": "Shift", "shift_r": "Shift",
    "cmd": "Win", "cmd_l": "Win", "cmd_r": "Win", "win": "Win",
    "esc": "Esc", "page_up": "PageUp", "page_down": "PageDown",
    "caps_lock": "CapsLock", "num_lock": "NumLock", "scroll_lock": "ScrollLock",
    "print_screen": "PrintScreen", "space": "Space", "enter": "Enter", "tab": "Tab",
    "backspace": "Backspace", "delete": "Delete", "insert": "Insert",
    "up": "↑", "down": "↓", "left": "←", "right": "→",
}


def _key_name(key: Any) -> str | None:
    """Canonical name for *key*, or None if unnameable."""
    if isinstance(key, keyboard.KeyCode):
        if key.char and key.char.isprintable():
            return key.char.lower()
        # With Ctrl held, Windows reports a letter as its control character
        # ("" for T), so Ctrl+T would never match. Name it by its virtual
        # key code instead, which is the letter or digit itself.
        if key.vk and (0x30 <= key.vk <= 0x39 or 0x41 <= key.vk <= 0x5A):
            return chr(key.vk).lower()
        return None
    return getattr(key, "name", None)


# Left, right and generic variants of a modifier match each other: pynput on
# Windows reports the physical side (ctrl_l), while defaults and older saved
# hotkeys may name either form.
_CANONICAL_MODIFIERS = {
    "ctrl_l": "ctrl", "ctrl_r": "ctrl",
    "alt_l": "alt", "alt_r": "alt", "alt_gr": "alt",
    "shift_l": "shift", "shift_r": "shift",
    "cmd_l": "cmd", "cmd_r": "cmd", "win": "cmd",
}


def _is_modifier(name: str | None) -> bool:
    return name in _MODIFIER_NAMES


def canonical(names: set[str] | frozenset[str] | list[str]) -> frozenset[str]:
    """The key names of a combination with modifier sides folded together."""
    return frozenset(_CANONICAL_MODIFIERS.get(n, n) for n in names)


class HotkeyManager:
    """Listens for a registered combination and supports live re-capture."""

    def __init__(
        self,
        *,
        on_trigger: Callable[[], None],
        on_captured: Callable[[list[str]], None],
        on_stop: Callable[[], None] | None = None,
    ) -> None:
        """``on_captured`` receives the key names of the pressed combination
        when a capture completes. ``on_stop`` fires on Esc; give it to one
        manager only, or Esc stops once per manager."""
        self._on_trigger = on_trigger
        self._on_stop = on_stop
        self._on_captured = on_captured

        self._lock = threading.Lock()
        self._hotkey: frozenset[str] = frozenset()
        self._pressed: set[str] = set()
        self._capturing = False
        self._listener: keyboard.Listener | None = None

    def set_hotkey(self, names: list[str]) -> None:
        with self._lock:
            self._hotkey = frozenset(names)

    def hotkey_names(self) -> list[str]:
        return sorted(self._hotkey)

    @staticmethod
    def format_names(names: list[str] | set[str]) -> str:
        """Human-readable label, modifiers first in Windows order: ``Ctrl+Alt+T``."""
        order = {"ctrl": 0, "shift": 1, "alt": 2, "cmd": 3}

        def rank(name: str) -> tuple[int, str]:
            if _is_modifier(name):
                return order.get(_CANONICAL_MODIFIERS.get(name, name), 4), name
            return 5, name

        ordered = sorted(names, key=rank)
        parts = [_PRETTY_NAMES.get(n, n.capitalize()) for n in ordered]
        return "+".join(parts) if parts else "Not Set"

    def begin_capture(self) -> None:
        with self._lock:
            self._capturing = True
            self._pressed.clear()

    def start(self) -> None:
        self._listener = keyboard.Listener(on_press=self._on_press, on_release=self._on_release)
        self._listener.daemon = True
        self._listener.start()

    def stop(self) -> None:
        if self._listener:
            self._listener.stop()

    def _on_press(self, key: Any, injected: bool = False) -> None:
        # Keys the app types itself arrive flagged as injected. They must never
        # match a hotkey, or a "." in the passage would trip a "." hotkey.
        name = _key_name(key)
        if injected or name is None:
            return

        fire_captured: list[str] | None = None
        fire_trigger = False
        with self._lock:
            repeat = name in self._pressed  # Windows auto-repeats a held key
            self._pressed.add(name)
            matches = (
                not repeat and bool(self._hotkey)
                and canonical(self._pressed) == canonical(self._hotkey)
            )
            if self._capturing and matches:
                # The current combination still works while a new one is being
                # recorded (the kill switch must never be off): fire it and end
                # the capture, keeping the combination as it was.
                fire_trigger = True
                fire_captured = sorted(self._hotkey)
                self._capturing = False
            elif self._capturing:
                # Capture completes as soon as a non-modifier joins the
                # combination; a bare modifier completes on its release.
                if not _is_modifier(name):
                    fire_captured = sorted(self._pressed)
                    self._hotkey = frozenset(fire_captured)
                    self._capturing = False
            elif matches:
                fire_trigger = True

        if fire_trigger:
            self._on_trigger()
        if fire_captured is not None:
            self._on_captured(fire_captured)

    def _on_release(self, key: Any, injected: bool = False) -> None:
        if injected:  # the app's own typing, e.g. a typed {Esc}
            return
        name = _key_name(key)

        fire_captured: list[str] | None = None
        with self._lock:
            if name:
                self._pressed.discard(name)
                if self._capturing and not self._pressed:
                    # Everything released: capture a bare-modifier hotkey
                    # (single-key captures complete on press instead).
                    fire_captured = [name]
                    self._hotkey = frozenset(fire_captured)
                    self._capturing = False

        if fire_captured is not None:
            self._on_captured(fire_captured)
        if name == "esc" and self._on_stop is not None:
            self._on_stop()
