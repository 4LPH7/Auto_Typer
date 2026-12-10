"""Text from the phone's clipboard, as the remote hands it to the app (headless)."""

import pytest
from conftest import pump

from auto_typer import app as app_module
from auto_typer.remote import RemoteError


def box(app) -> str:
    return app.text_input.get("1.0", "end").strip()


def test_load_puts_the_text_in_the_box(app):
    app._run_remote_command("clipboard", {"text": "from the phone", "mode": "load"})
    assert box(app) == "from the phone"


def test_clipboard_mode_writes_privately_and_is_never_loaded_back(app, monkeypatch):
    written: list[tuple[str, bool]] = []
    monkeypatch.setattr(app_module.system, "copy_text", lambda t, private=False: written.append((t, private)))
    app._run_remote_command("clipboard", {"text": "phone clip", "mode": "clipboard"})
    assert written == [("phone clip", True)]
    assert box(app) == ""
    assert app.clipboard_filter.verdict("phone clip") == "own"


def test_a_busy_clipboard_is_reported_to_the_phone(app, monkeypatch):
    def busy(text, private=False):
        raise OSError("in use")

    monkeypatch.setattr(app_module.system, "copy_text", busy)
    with pytest.raises(RemoteError) as refused:
        app._run_remote_command("clipboard", {"text": "x", "mode": "clipboard"})
    assert refused.value.status == 503


def test_typing_a_clip_obeys_standby_but_loading_does_not(app, monkeypatch):
    app._set_armed(False)
    pump(app)
    with pytest.raises(RemoteError) as refused:
        app._run_remote_command("clipboard", {"text": "type me", "mode": "type"})
    assert refused.value.status == 423
    app._run_remote_command("clipboard", {"text": "load me", "mode": "load"})
    assert box(app) == "load me"


def test_type_mode_starts_typing(app, monkeypatch):
    started: list[str] = []
    monkeypatch.setattr(app, "start_typing", lambda: started.append(box(app)) or "started")
    app._run_remote_command("clipboard", {"text": "go", "mode": "type"})
    assert started == ["go"]
