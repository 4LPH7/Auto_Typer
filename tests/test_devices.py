"""Paired-phone storage."""

import pytest

from auto_typer.devices import DeviceStore


def test_first_load_makes_and_keeps_a_pc_id(tmp_path):
    store = DeviceStore(tmp_path / "devices.json")
    pc_id, devices = store.load()
    assert len(pc_id) == 32 and devices == []
    assert DeviceStore(tmp_path / "devices.json").load()[0] == pc_id


def test_add_activate_remove(tmp_path):
    store = DeviceStore(tmp_path / "devices.json")
    pc_id, _ = store.load()
    store.add("d1", "Pixel", bytes(range(32)))
    [phone] = store.load()[1]
    assert (phone.id, phone.name, phone.key, phone.active) == ("d1", "Pixel", bytes(range(32)), False)
    store.activate("d1")
    assert store.load()[1][0].active
    store.remove("d1")
    assert store.load() == (pc_id, [])


def test_a_corrupt_file_reads_as_no_phones(tmp_path):
    path = tmp_path / "devices.json"
    path.write_text("{not json", encoding="utf-8")
    assert DeviceStore(path).load()[1] == []


def test_an_unreadable_file_is_never_overwritten(tmp_path):
    path = tmp_path / "devices.json"
    path.mkdir()  # exists but can't be read as a file
    store = DeviceStore(path)
    assert store.load()[1] == []
    with pytest.raises(OSError):
        store.add("d1", "Pixel", bytes(32))
    assert path.is_dir()
