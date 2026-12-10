"""The master switch and kill switch in the real app object (headless: no
mainloop, no hotkey hooks, no tray, no typing)."""

import time
import tkinter

import pytest

from auto_typer.config import Settings, load_settings, settings_path
from auto_typer.remote import RemoteError


@pytest.fixture
def app(tmp_path, monkeypatch):
    monkeypatch.setenv("APPDATA", str(tmp_path))  # never the user's settings
    from auto_typer.app import AutoTyperApp

    try:
        instance = AutoTyperApp(None)
    except tkinter.TclError as exc:  # no display
        pytest.skip(f"Tk unavailable: {exc}")
    yield instance
    instance.engine.stop()
    instance.app.destroy()


def pump(app) -> None:
    while not app._events.empty():
        fn, args = app._events.get_nowait()
        fn(*args)


def saved(predicate, timeout=2.0) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if predicate(load_settings(settings_path())):
            return True
        time.sleep(0.02)
    return False


def test_a_kill_is_saved_at_once_even_before_the_window_catches_up(app):
    app._kill()  # the queue is not drained: a modal dialog could be blocking it
    assert saved(lambda s: s.kill_lock and not s.armed)


def test_only_the_desktop_re_arms_after_a_kill(app):
    app._kill()
    with pytest.raises(RemoteError) as refused:
        app._remote_command("arm", {"armed": True})
    assert refused.value.status == 403
    assert not app._armed.is_set()
    assert app._set_armed(True) is None
    pump(app)
    assert app.settings.armed and not app.settings.kill_lock
    assert saved(lambda s: s.armed and not s.kill_lock)


def test_a_phone_start_on_standby_is_reported_not_swallowed(app):
    app._set_armed(False, source="phone")
    with pytest.raises(RemoteError) as refused:
        app._run_remote_command("start", {"text": "hello", "settings": Settings()})
    assert refused.value.status == 423
    assert not app.engine.running


def test_the_settings_form_never_changes_the_switch(app):
    app._kill()
    pump(app)
    app._set_fields(Settings())  # e.g. settings sent by the phone
    app._collect_settings()
    assert (app.settings.armed, app.settings.kill_lock) == (False, True)


def test_the_kill_hotkey_cannot_be_a_bare_letter_or_another_hotkey(app):
    assert app._hotkey_problem("kill", ["e"]) is not None
    assert app._hotkey_problem("kill", ["ctrl", "alt", "k"]) is None
    app.settings.start_hotkey = ["f8"]
    app.hotkeys.set_hotkey(["f8"])
    assert app._hotkey_problem("kill", ["f8"]) is not None
    assert app._hotkey_problem("pause", ["ctrl_l", "alt_l", "backspace"]) is not None
