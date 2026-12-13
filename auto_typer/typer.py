"""Typing engine: a thin wrapper over the Rust engine with a Python writer.

The engine (chunking, pause/stop, loops, jitter, paste mode, focus guard) runs in
the Rust core (``auto_typer._core.TypingEngine``). This module supplies the
OS-facing pieces that stay in Python: the pynput keystroke writer, the clipboard,
and the foreground window. Callbacks are looked up when they fire, so the GUI can
replace them after construction.
"""

from __future__ import annotations

import threading
import time
from collections.abc import Callable
from dataclasses import replace
from typing import Any, Protocol

from . import _core
from .config import Settings, settings_to_json
from .keys import KeyCombo, Pause, SpecialKey, Token, apply_caps_mode, is_word_gap, tokenize
from .system import copy_text, foreground_app, foreground_window

PASTE_KEY = "ctrl+v"
# The target reads the clipboard when it gets to the Ctrl+V, not when it's
# sent; wait this long before replacing the clipboard for the next paste.
PASTE_SETTLE_S = 0.2
# After a kill, how long the writer gets to stop on its own before the engine
# releases its held modifiers from outside.
KILL_RELEASE_WAIT_S = 0.25
# While typing is locked to an app that isn't in front, how often to look again.
LOCK_POLL_S = 0.05


class Writer(Protocol):
    """Something that can type a chunk of text, then press *keys*.

    Each key is a canonical special key name (``enter``, ``f5``) or a combo
    such as ``ctrl+shift+s``. *interval* is the pause after each keystroke.
    """

    def __call__(self, chunk: str, keys: list[str], interval: float) -> None: ...


class PynputWriter:
    """The default writer: pynput's controller, which sends Unicode input on
    Windows so accents, symbols and non-Latin scripts type correctly.

    *cancel* ends a chunk mid-way: it is checked before every keystroke and the
    pause after each keystroke waits on it, so stop and kill land within one
    keystroke instead of after the whole chunk. Modifiers this writer pressed are
    tracked and released on the way out; keys the user is holding are never
    touched.

    *gate* is asked before every keystroke and may block (the app lock waits here
    until the locked app is in front); it returns False to end the chunk.
    """

    def __init__(
        self,
        cancel: threading.Event | None = None,
        controller: Any = None,
        gate: Callable[[], bool] | None = None,
    ) -> None:
        self._cancel = cancel or threading.Event()
        self._gate = gate
        self._controller: Any = controller
        self._held: list[object] = []  # modifiers this writer pressed, in press order
        self._held_lock = threading.Lock()

    def __call__(self, chunk: str, keys: list[str], interval: float) -> None:
        from pynput.keyboard import Controller, Key, KeyCode

        if self._controller is None:
            self._controller = Controller()
        keyboard = self._controller
        named = _pynput_keys(Key)
        cancel = self._cancel

        for char in chunk:
            if not self._may_type():
                return
            if char == "\r":
                continue  # Windows line endings: the "\n" presses Enter
            keyboard.tap(named.get(char) or KeyCode.from_char(char))
            if cancel.wait(interval):
                return
        for name in keys:
            if not self._may_type():
                return
            *modifiers, last = name.split("+")
            key = named.get(last) or KeyCode.from_char(last)
            try:
                for modifier in modifiers:
                    keyboard.press(named[modifier])
                    with self._held_lock:
                        self._held.append(named[modifier])
                keyboard.tap(key)
            finally:
                self.release_held()
            if cancel.wait(interval):
                return

    def _may_type(self) -> bool:
        """False once cancelled; otherwise waits for the gate, if there is one."""
        if self._cancel.is_set():
            return False
        return self._gate() if self._gate else True

    def release_held(self) -> None:
        """Release every modifier this writer still holds. Safe from any thread
        and idempotent: the held list is swapped out atomically, so two callers
        never release the same key twice."""
        with self._held_lock:
            held, self._held = self._held, []
        for key in reversed(held):
            self._controller.release(key)


_PYNPUT_NAMES = {
    "enter": "enter", "\n": "enter", "tab": "tab", "\t": "tab", "space": "space",
    "backspace": "backspace", "delete": "delete", "esc": "esc",
    "up": "up", "down": "down", "left": "left", "right": "right",
    "home": "home", "end": "end", "pageup": "page_up", "pagedown": "page_down",
    "win": "cmd", "ctrl": "ctrl", "alt": "alt", "shift": "shift",
    **{f"f{i}": f"f{i}" for i in range(1, 13)},
}


def _pynput_keys(key_enum: object) -> dict[str, object]:
    """Canonical key names (and newline / tab) mapped to pynput ``Key`` members."""
    return {name: getattr(key_enum, attr) for name, attr in _PYNPUT_NAMES.items()}


class TypingEngine:
    """Runs typing sessions on the Rust engine; see the module docstring."""

    def __init__(
        self,
        writer: Writer | None = None,
        *,
        clipboard: Callable[[str], None] = copy_text,
        foreground: Callable[[], object] = foreground_window,
        foreground_app_name: Callable[[], str | None] = foreground_app,
        on_countdown: Callable[[int], None] | None = None,
        on_progress: Callable[[int, int], None] | None = None,
        on_complete: Callable[[float, int], None] | None = None,
        on_focus_lost: Callable[[], None] | None = None,
        on_lock_wait: Callable[[bool], None] | None = None,
    ) -> None:
        """Callbacks receive: countdown seconds remaining, (chars done, total),
        (elapsed seconds, completed iterations), nothing when the focus guard
        pauses the session, and whether typing is waiting for the locked app."""
        # Set by stop and kill so the default writer breaks off mid-chunk; never
        # by pause, which would drop characters the engine already counted.
        self._cancel = threading.Event()
        self._writer: Writer = writer or PynputWriter(self._cancel, gate=self._wait_for_app)
        self._clipboard = clipboard
        self._foreground = foreground
        self._foreground_app_name = foreground_app_name
        self._lock_app = ""  # the app typing is locked to this session; "" = off
        self._waiting_for_app = False
        self._on_countdown = on_countdown
        self._on_progress = on_progress
        self._on_complete = on_complete
        self._on_focus_lost = on_focus_lost
        self._on_lock_wait = on_lock_wait
        self._core = _core.TypingEngine(
            self._type_chunk,
            self._set_clipboard,
            self._active_window,
            self._fire_countdown,
            self._fire_progress,
            self._fire_complete,
            self._fire_focus_lost,
        )

    # Rust-side callbacks: they read the current attributes when they fire.
    def _type_chunk(self, chunk: str, keys: list[str], interval: float) -> None:
        # A custom writer can't gate per keystroke, so it is gated per chunk.
        if self._wait_for_app():
            self._writer(chunk, keys, interval)

    def _wait_for_app(self) -> bool:
        """With an app lock, hold keystrokes until that app is in front, then let
        them through by themselves. False if the session was stopped meanwhile."""
        app = self._lock_app
        while app and not self._cancel.is_set():
            if self._foreground_app_name() == app:
                self._set_waiting(False)
                return True
            self._set_waiting(True)
            self._cancel.wait(LOCK_POLL_S)
        self._set_waiting(False)
        return not self._cancel.is_set()

    def _set_waiting(self, waiting: bool) -> None:
        if waiting != self._waiting_for_app:
            self._waiting_for_app = waiting
            if self._on_lock_wait:
                self._on_lock_wait(waiting)

    def _set_clipboard(self, text: str) -> None:
        self._clipboard(text)

    def _active_window(self) -> object:
        return self._foreground()

    def _fire_countdown(self, remaining: int) -> None:
        if self._on_countdown:
            self._on_countdown(remaining)

    def _fire_progress(self, done: int, total: int) -> None:
        if self._on_progress:
            self._on_progress(done, total)

    def _fire_complete(self, elapsed: float, iterations: int) -> None:
        if self._on_complete:
            self._on_complete(elapsed, iterations)

    def _fire_focus_lost(self) -> None:
        if self._on_focus_lost:
            self._on_focus_lost()

    @property
    def running(self) -> bool:
        return self._core.running

    @property
    def elapsed(self) -> float:
        """Seconds since the current session started, or the last session's total."""
        return self._core.elapsed

    @property
    def paused(self) -> bool:
        return self._core.paused

    @property
    def killed(self) -> bool:
        """True when the kill switch ended the current or last session."""
        return self._core.killed

    def start(self, text: str, settings: Settings) -> bool:
        """Begin a typing session. Returns False if one is already running."""
        if self._core.running:
            return False
        self._cancel.clear()
        self._lock_app = settings.lock_app.strip().lower()
        if self._lock_app:
            # The lock waits for the app and carries on by itself, so the focus
            # guard (which pauses until you resume) would only get in its way.
            settings = replace(settings, focus_guard=False)
        return self._core.start(text, settings_to_json(settings))

    def stop(self) -> None:
        """Stop the session within one keystroke (interrupts countdown, pauses,
        ``{Sleep}`` and a chunk in progress)."""
        self._cancel.set()
        self._core.stop()

    def kill(self) -> None:
        """Stop at once, from any thread, without blocking: safe inside a global
        hotkey callback. Releases held modifiers even if the writer is stuck."""
        self._cancel.set()
        self._core.kill()
        threading.Thread(target=self._release_after_kill, daemon=True, name="kill-release").start()

    def _release_after_kill(self) -> None:
        # The writer releases its own modifiers when it breaks off. Only if it is
        # still busy after a moment, release them from here.
        deadline = time.monotonic() + KILL_RELEASE_WAIT_S
        while self._core.running and time.monotonic() < deadline:
            time.sleep(0.01)
        release = getattr(self._writer, "release_held", None)
        if self._core.running and release is not None:
            release()

    def pause(self) -> None:
        self._core.pause()

    def resume(self, countdown_s: float = 0) -> None:
        """Continue typing into whichever window is active then, after counting
        down *countdown_s* seconds (time to click back into the target)."""
        self._core.resume(round(countdown_s * 1000))


__all__ = [
    "PASTE_KEY",
    "PASTE_SETTLE_S",
    "KeyCombo",
    "Pause",
    "PynputWriter",
    "SpecialKey",
    "Token",
    "TypingEngine",
    "Writer",
    "apply_caps_mode",
    "is_word_gap",
    "tokenize",
]
