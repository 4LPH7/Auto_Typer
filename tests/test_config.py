"""Tests for settings persistence."""

import json
from dataclasses import fields, replace
from pathlib import Path

from auto_typer import _core
from auto_typer.config import Settings, load_settings, save_settings, settings_to_json
from auto_typer.keys import CapsMode

DATA = Path(__file__).parent / "data"


def test_default_settings():
    s = Settings()
    assert s.speed_ms == 25
    assert s.caps_mode == CapsMode.AS_IS
    assert s.hotkey == []
    assert s.loop_count == 1
    assert (s.start_delay_ms, s.start_delay_enabled) == (3000, True)
    assert (s.armed, s.kill_lock) == (True, False)
    assert s.kill_hotkey == ["ctrl", "alt", "backspace"]


def test_python_and_rust_settings_have_the_same_fields():
    # A field the Rust side doesn't know is dropped on save and reset by
    # validated(); a Rust-only field never reaches the UI.
    rust_fields = set(json.loads(_core.load_settings_json("no/such/file.json")))
    assert {f.name for f in fields(Settings)} == rust_fields


def test_python_and_rust_defaults_agree():
    rust = json.loads(_core.load_settings_json("no/such/file.json"))
    assert rust == json.loads(settings_to_json(Settings()))
    assert Settings() == load_settings(Path("no/such/file.json"))


def test_round_trip(tmp_path):
    path = tmp_path / "settings.json"
    original = Settings(
        speed_ms=10, delay_ms=50, caps_mode=CapsMode.UPPERCASE,
        hotkey=["ctrl", "alt", "t"], dark_mode=False,
        loop_count=5, human_jitter_pct=20, start_delay_ms=1500, start_delay_enabled=False,
        kill_hotkey=["f12"], armed=False, kill_lock=True,
    )
    assert save_settings(original, path)
    assert load_settings(path) == original


def test_a_2_3_0_settings_file_loads_with_safe_defaults(tmp_path):
    path = tmp_path / "settings.json"
    path.write_text((DATA / "settings-2.3.0.json").read_text(encoding="utf-8"), encoding="utf-8")
    s = load_settings(path)
    assert (s.speed_ms, s.paste_mode, s.start_hotkey) == (40, True, ["f8"])
    assert s.start_delay_ms == 5000  # carried over from start_countdown_s
    assert (s.start_delay_enabled, s.armed, s.kill_lock) == (True, True, False)
    assert s.kill_hotkey == ["ctrl", "alt", "backspace"]


def test_load_missing_file_returns_defaults(tmp_path):
    assert load_settings(tmp_path / "missing.json") == Settings()


def test_load_corrupt_file_returns_defaults_on_standby(tmp_path):
    # The lost file may have held a kill lock: fail closed, don't re-arm typing.
    path = tmp_path / "settings.json"
    path.write_text("{not json", encoding="utf-8")
    assert load_settings(path) == replace(Settings(), armed=False)


def test_load_ignores_unknown_fields(tmp_path):
    path = tmp_path / "settings.json"
    path.write_text(json.dumps({"speed_ms": 5, "future_field": 1}), encoding="utf-8")
    assert load_settings(path).speed_ms == 5


def test_load_rejects_bad_types(tmp_path):
    path = tmp_path / "settings.json"
    path.write_text(json.dumps({"speed_ms": "fast", "loop_count": None}), encoding="utf-8")
    assert load_settings(path) == replace(Settings(), armed=False)


def test_validated_clamps_ranges():
    s = Settings(speed_ms=-5, delay_ms=99999, loop_count=-1,
                 human_jitter_pct=500, start_delay_ms=100_000).validated()
    assert s.speed_ms == 0
    assert s.delay_ms == 10_000
    assert s.loop_count == 0
    assert s.human_jitter_pct == 100
    assert s.start_delay_ms == 30_000
