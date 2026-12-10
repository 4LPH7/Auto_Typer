"""Clipboard Mode in the real app object (headless; the clipboard is never touched)."""

from conftest import pump

from auto_typer import app as app_module
from auto_typer.typer import TypingEngine


def box(app) -> str:
    return app.text_input.get("1.0", "end").strip()


def turn_on(app) -> None:
    if not app.settings.clipboard_mode:
        app._toggle_clipboard_mode()
    app.clipboard_watcher.stop()  # the tests feed copies directly


def test_a_copy_is_loaded_with_a_notice(app):
    turn_on(app)
    app._on_copied("copied text")
    assert box(app) == "copied text"
    assert app._toast_label is not None
    assert app._toast_label.cget("text") == "Copied text loaded into Auto Typer"


def test_nothing_is_loaded_when_off_or_on_standby(app):
    app._on_copied("ignored while off")
    assert box(app) == ""
    turn_on(app)
    app._set_armed(False)
    pump(app)
    app._on_copied("ignored on standby")
    assert box(app) == ""
    assert not app.clipboard_watcher.running  # Standby stops watching altogether


def test_paste_mode_writes_never_come_back(app, monkeypatch):
    turn_on(app)
    written: list[tuple[str, bool]] = []
    monkeypatch.setattr(
        app_module.system, "copy_text", lambda text, private=False: written.append((text, private))
    )
    app._paste_to_clipboard("chunk being pasted")
    assert written == [("chunk being pasted", True)]  # marked private for other monitors too
    app._on_copied("chunk being pasted")
    assert box(app) == ""


def test_a_copy_during_a_session_waits_for_it_to_end(app, monkeypatch):
    turn_on(app)
    app.text_input.insert("1.0", "being typed")
    monkeypatch.setattr(TypingEngine, "running", property(lambda self: True))
    app._on_copied("next text")
    assert box(app) == "being typed"
    monkeypatch.setattr(TypingEngine, "running", property(lambda self: False))
    app._on_complete(1.0, 1)
    assert box(app) == "next text"


def test_a_pending_copy_is_dropped_when_a_kill_ends_the_session(app, monkeypatch):
    # The engine's completion can reach the window before the kill's own event.
    turn_on(app)
    app.text_input.insert("1.0", "being typed")
    monkeypatch.setattr(TypingEngine, "running", property(lambda self: True))
    app._on_copied("copied mid-session")
    monkeypatch.setattr(TypingEngine, "running", property(lambda self: False))
    app._armed.clear()  # the kill landed; _on_arming_changed hasn't run yet
    app._on_complete(1.0, 1)
    assert box(app) == "being typed"


def test_kill_notices_are_never_rate_limited(app):
    notices: list[str] = []

    class Tray:
        def notify(self, message, title):
            notices.append(message)

        def update_menu(self):
            pass

    app.tray = Tray()
    app.app.withdraw()
    app._toast("Copied text loaded into Auto Typer", throttle=True)
    app._toast("Kill switch: typing stopped.")
    app._toast("Copied text loaded into Auto Typer", throttle=True)  # within 3 s: dropped
    assert notices == ["Copied text loaded into Auto Typer", "Kill switch: typing stopped."]


def test_an_oversized_copy_is_reported_not_loaded(app):
    turn_on(app)
    app._on_copied("x" * (256 * 1024 + 1))
    assert box(app) == ""
    assert "too long" in app._toast_label.cget("text")


def test_the_switch_is_saved_and_starts_the_watcher(app):
    from auto_typer.config import load_settings, settings_path

    app._toggle_clipboard_mode()
    assert load_settings(settings_path()).clipboard_mode
    assert app.clipboard_watcher.running
    app._toggle_clipboard_mode()
    assert not app.clipboard_watcher.running
