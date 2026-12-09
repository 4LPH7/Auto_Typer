"""Clipboard Mode: the loop guards and the watcher, with a fake clipboard."""

import threading
import time

from auto_typer.clipboard import MAX_CAPTURE_BYTES, ClipboardFilter, ClipboardWatcher


class FakeClipboard:
    def __init__(self, text: str = "") -> None:
        self.text = text
        self.seq = 1
        self.private = False
        self.busy = False

    def copy(self, text: str, private: bool = False) -> None:
        self.text, self.private = text, private
        self.seq += 1

    def read(self) -> str | None:
        """Like system.read_copied_text: None for a private clip."""
        if self.busy:
            raise OSError("in use")
        return None if self.private else self.text


def watch(clip: FakeClipboard):
    seen: list[str] = []
    got = threading.Event()

    def on_copy(text: str) -> None:
        seen.append(text)
        got.set()

    watcher = ClipboardWatcher(
        on_copy, sequence=lambda: clip.seq, read=lambda: clip.read(), interval=0.01,
    )
    return watcher, seen, got


def settle(seconds: float = 0.1) -> None:
    time.sleep(seconds)


class TestFilter:
    def test_the_same_text_copied_again_loads_again(self):
        # Each copy is reported once (by sequence number); copying the same text
        # again after editing the box must load it again, not be called a repeat.
        f = ClipboardFilter()
        assert f.verdict("hello") == "load"
        assert f.verdict("hello", current="edited") == "load"

    def test_own_writes_never_bounce_back(self):
        # Regression guard: paste mode and phone writes must not reload the box.
        f = ClipboardFilter()
        f.note_own_write("pasted chunk")
        assert f.verdict("pasted chunk") == "own"
        assert f.verdict("someone else's text") == "load"

    def test_empty_same_and_oversize_are_skipped(self):
        f = ClipboardFilter()
        assert f.verdict("   \n") == "empty"
        assert f.verdict("already here\n", current="already here") == "same"
        assert f.verdict("x" * (MAX_CAPTURE_BYTES + 1)) == "too_long"
        assert f.verdict("x" * MAX_CAPTURE_BYTES) == "load"


class TestWatcher:
    def test_reports_only_clips_copied_after_it_starts(self):
        clip = FakeClipboard("was there before")
        watcher, seen, got = watch(clip)
        watcher.start()
        try:
            settle()
            assert seen == []
            clip.copy("new text")
            assert got.wait(2)
            assert seen == ["new text"]
        finally:
            watcher.stop()

    def test_never_reports_a_private_clip(self):
        clip = FakeClipboard()
        watcher, seen, got = watch(clip)
        watcher.start()
        try:
            clip.copy("password", private=True)
            settle()
            assert seen == []
            clip.copy("public")
            assert got.wait(2)
            assert seen == ["public"]
        finally:
            watcher.stop()

    def test_retries_while_another_program_holds_the_clipboard(self):
        clip = FakeClipboard()
        watcher, seen, got = watch(clip)
        watcher.start()
        try:
            clip.busy = True
            clip.copy("eventually")
            settle()
            assert seen == []
            clip.busy = False
            assert got.wait(2)
            assert seen == ["eventually"]
        finally:
            watcher.stop()

    def test_stop_ends_the_thread(self):
        watcher, _, _ = watch(FakeClipboard())
        watcher.start()
        watcher.stop()
        assert not watcher.running
