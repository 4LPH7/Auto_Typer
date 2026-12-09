"""Clipboard Mode: newly copied text is loaded into Auto Typer's text box.

:class:`ClipboardWatcher` polls the clipboard's sequence number, which costs
nothing and never opens the clipboard. Only when that number changes does it
read, through :func:`system.read_copied_text`. That read refuses private clips
(password managers mark them), clips written by Auto Typer's own window, and
clips that change mid-read, all inside one clipboard open.

:class:`ClipboardFilter` then decides what may be loaded. It skips Auto
Typer's own writes made without a window (paste mode, text from the phone),
empty or oversized text, and text the box already holds, so a copy can never
bounce back into the box.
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
        self._own: deque[str] = deque(maxlen=64)  # hashes of our own recent writes

    def note_own_write(self, text: str) -> None:
        """Call *before* Auto Typer writes *text* to the clipboard, so the
        watcher skips it even if it reads the clipboard mid-write."""
        with self._lock:
            self._own.append(text_hash(text))

    def verdict(self, text: str, *, current: str = "") -> str:
        """``"load"``, or why not: ``empty``, ``own``, ``same`` (already in
        the box) or ``too_long``."""
        if not text.strip():
            return "empty"
        with self._lock:
            if text_hash(text) in self._own:
                return "own"
        if text.strip() == current.strip():
            return "same"
        if len(text.encode("utf-8", "surrogatepass")) > MAX_CAPTURE_BYTES:
            return "too_long"
        return "load"


class ClipboardWatcher:
    """Calls ``on_copy(text)`` on its own thread for each new clip it may read.

    What was on the clipboard when the watcher started is not reported.
    """

    def __init__(
        self,
        on_copy: Callable[[str], None],
        *,
        sequence: Callable[[], int] = system.clipboard_sequence,
        read: Callable[[], str | None] = system.read_copied_text,
        interval: float = POLL_INTERVAL_S,
    ) -> None:
        self._on_copy = on_copy
        self._sequence = sequence
        self._read = read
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
            try:
                text = self._read()
            except OSError:
                continue  # another program holds the clipboard: try again next tick
            if text is None and self._sequence() != current:
                continue  # it changed while being read: look again next tick
            seen = current
            if text is not None:
                self._on_copy(text)
