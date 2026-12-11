"""Tests for the Windows integrations; they run only where the real thing exists."""

import sys
import threading
import time

import pytest

from auto_typer import system

windows_only = pytest.mark.skipif(sys.platform != "win32", reason="Windows integration")


@windows_only
def test_clipboard_round_trip_keeps_unicode():
    before = system.read_text()
    try:
        system.copy_text("café — 你好 🙂\nline two")
        assert system.read_text() == "café — 你好 🙂\nline two"
    finally:
        system.copy_text(before)


@windows_only
def test_private_copies_are_marked_and_change_the_sequence():
    before = system.read_text()
    try:
        system.copy_text("ordinary")
        assert system.read_copied_text() == "ordinary"
        seq = system.clipboard_sequence()
        system.copy_text("secret", private=True)
        assert system.clipboard_sequence() != seq
        assert system.read_copied_text() is None  # Clipboard Mode never reads it
        assert system.read_text() == "secret"  # still pasteable
    finally:
        system.copy_text(before)


@windows_only
def test_a_copy_from_our_own_window_is_not_read_back():
    # Regression: Ctrl+X in Auto Typer's text box came back as a "new copy" and
    # replaced the whole box with the cut selection.
    import tkinter

    before = system.read_text()
    try:
        root = tkinter.Tk()
    except tkinter.TclError as exc:
        pytest.skip(f"Tk unavailable: {exc}")
    try:
        # Shown first, like the app window: Tk 9.0's clipboard_clear crashes on
        # a root that was withdrawn before it was ever mapped.
        root.update()
        root.clipboard_clear()
        root.clipboard_append("cut from our own box")
        root.update()
        assert _while_tk_pumps(root, system.read_copied_text) is None
    finally:
        _while_tk_pumps(root, lambda: system.copy_text(before))
        root.destroy()


def _while_tk_pumps(root, fn):
    """Run *fn* on another thread while Tk keeps pumping, as the app's watcher does. Tk renders
    the clipboard lazily, so a clipboard manager that opens it waits on Tk's thread; blocking
    that thread here would lock this test out of the clipboard."""
    result = []
    worker = threading.Thread(target=lambda: result.append(fn()))
    worker.start()
    while worker.is_alive():
        root.update()
        time.sleep(0.01)
    assert result, "the clipboard call raised"
    return result[0]


@windows_only
def test_foreground_window_is_a_handle():
    assert isinstance(system.foreground_window(), int | None)


@windows_only
def test_app_names_are_lowercase_exe_names():
    name = system.foreground_app()
    assert name is None or (name == name.lower() and name.endswith(".exe"))
    apps = system.open_apps()
    assert apps == sorted(set(apps))
    assert all(app == app.lower() for app in apps)
    assert "python.exe" not in apps or sys.executable.lower().endswith("python.exe")


def test_app_helpers_degrade_off_windows(monkeypatch):
    monkeypatch.setattr(system, "_IS_WINDOWS", False)
    assert system.foreground_app() is None
    assert system.open_apps() == []


@windows_only
def test_autostart_toggles_a_run_entry():
    import winreg

    key = r"Software\AutoTyperTests\Run"
    try:
        assert not system.autostart_enabled(key)
        system.set_autostart(True, key)
        assert system.autostart_enabled(key)
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, key) as run:
            command, _ = winreg.QueryValueEx(run, system.RUN_VALUE)
        assert command == system.autostart_command()
        assert command.endswith("--hidden")
        system.set_autostart(False, key)
        assert not system.autostart_enabled(key)
        system.set_autostart(False, key)  # removing twice is fine
    finally:
        try:
            winreg.DeleteKey(winreg.HKEY_CURRENT_USER, key)
            winreg.DeleteKey(winreg.HKEY_CURRENT_USER, r"Software\AutoTyperTests")
        except OSError:
            pass


def test_autostart_command_quotes_the_program():
    command = system.autostart_command()
    assert command.startswith('"') and command.endswith(" --hidden")
