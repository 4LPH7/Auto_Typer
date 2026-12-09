"""Shared fixtures."""

import tkinter

import pytest


@pytest.fixture
def app(tmp_path, monkeypatch):
    """The real app object, headless: no mainloop, hotkey hooks, tray or typing,
    and settings in a temporary folder instead of the user's."""
    monkeypatch.setenv("APPDATA", str(tmp_path))
    from auto_typer.app import AutoTyperApp

    try:
        instance = AutoTyperApp(None)
    except tkinter.TclError as exc:  # no display
        pytest.skip(f"Tk unavailable: {exc}")
    instance.app.deiconify()  # visible, as after a normal launch
    instance.app.update()
    yield instance
    instance.engine.stop()
    instance.clipboard_watcher.stop()
    instance.app.destroy()


def pump(app) -> None:
    """Run what worker threads queued for the Tk thread."""
    while not app._events.empty():
        fn, args = app._events.get_nowait()
        fn(*args)
