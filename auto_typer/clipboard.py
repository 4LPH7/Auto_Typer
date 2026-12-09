"""Clipboard Mode: newly copied text is loaded into Auto Typer's text box.

:class:`ClipboardWatcher` polls the clipboard's sequence number, which costs
nothing and never opens the clipboard, and reads the text only when that
number changes. :class:`ClipboardFilter` decides what may be loaded. It skips
Auto Typer's own writes (paste mode, text sent from the phone), private clips
(password managers and our own paste mode mark them), empty or oversized text,
and repeats, so a copy can never bounce back into the box.
"""

from __future__ import annotations

import hashlib
import threading
from collections import deque
from collections.abc import Callable

from . import system

MAX_CAPTURE_BYTES = 256 * 1024  # the phone remote's limit too
POLL_INTERVAL_S = 0.25


def text_hash(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8", "surrogatepass")).hexdigest()


class ClipboardFilter:
    """Decides whether copied text is loaded. Thread-safe."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._own: deque[str] = deque(maxlen=16)  # hashes of our own recent writes
        self._last_loaded: str | None = None

    def note_own_write(self, text: str) -> None:
        """Call *before* Auto Typer writes *text* to the clipboard, so the
        watcher skips it even if it reads the clipboard mid-write."""
        with self._lock:
            self._own.append(text_hash(text))

    def verdict(self, text: str, *, private: bool = False, current: str = "") -> str:
        """``"load"``, or why not: ``private``, ``empty``, ``own``,
        ``duplicate``, ``same`` (already in the box) or ``too_long``."""
        if private:
            return "private"
        if not text.strip():
            return "empty"
        digest = text_hash(text)
        with self._lock:
            if digest in self._own:
                return "own"
            if digest == self._last_loaded:
                return "duplicate"
        if text.strip() == current.strip():
            return "same"
        if len(text.encode("utf-8", "surrogatepass")) > MAX_CAPTURE_BYTES:
            return "too_long"
        with self._lock:
            self._last_loaded = digest
        return "load"


class ClipboardWatcher:
    """Calls ``on_copy(text)`` on its own thread for each new, non-private clip.

    What was on the clipboard when the watcher started is not reported.
    """

    def __init__(
        self,
        on_copy: Callable[[str], None],
        *,
        sequence: Callable[[], int] = system.clipboard_sequence,
        read: Callable[[], str] = system.read_text,
        is_private: Callable[[], bool] = system.clipboard_is_private,
        interval: float = POLL_INTERVAL_S,
    ) -> None:
        self._on_copy = on_copy
        self._sequence = sequence
        self._read = read
        self._is_private = is_private
        self._interval = interval
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None

    @property
    def running(self) -> bool:
        return self._thread is not None and self._thread.is_alive()

    def start(self) -> None:
        if self.running:
            return
        self._stop.clear()
        self._thread = threading.Thread(target=self._run, daemon=True, name="clipboard-watcher")
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=2)
            self._thread = None

    def _run(self) -> None:
        seen = self._sequence()
        while not self._stop.wait(self._interval):
            current = self._sequence()
            if current == seen:
                continue
            if self._is_private():
                seen = current  # a password manager or our own paste: never read it
                continue
            try:
                text = self._read()
            except OSError:
                continue  # another program holds the clipboard: try again next tick
            seen = current
            self._on_copy(text)
