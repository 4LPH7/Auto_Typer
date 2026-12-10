"""Paired phones for the phone remote (protocol v2).

Saved in ``%APPDATA%/AutoTyper/devices.json`` with this PC's id. Each phone's device key is
encrypted for the current Windows user (DPAPI) before it is written, and the file is replaced
atomically, so a crash never leaves it half-written.
"""

from __future__ import annotations

import base64
import json
import os
import threading
from collections.abc import Callable
from dataclasses import dataclass, replace
from datetime import UTC, datetime
from pathlib import Path

from . import _core, system
from .config import settings_path


@dataclass(frozen=True)
class PairedDevice:
    id: str
    name: str
    key: bytes
    active: bool = False  # False until the phone first logs in with its key
    added: str = ""

    def as_core(self) -> tuple[str, str, bytes, bool]:
        return (self.id, self.name, self.key, self.active)


def devices_path() -> Path:
    return settings_path().parent / "devices.json"


class DeviceStore:
    """Load and change the paired devices. Thread-safe."""

    def __init__(self, path: Path | None = None) -> None:
        self._path = path or devices_path()
        self._lock = threading.Lock()

    def load(self) -> tuple[str, list[PairedDevice]]:
        """This PC's id (made and saved on first use) and the paired devices. A device whose key
        can't be decrypted (another Windows user, a copied file) is left out: pair it again."""
        with self._lock:
            try:
                pc_id, devices = self._read()
            except OSError:  # unreadable right now: run without phones, change nothing on disk
                return _core.new_pc_id(), []
            if pc_id is None:
                pc_id = _core.new_pc_id()
                self._write(pc_id, devices)
            return pc_id, devices

    def add(self, device_id: str, name: str, key: bytes) -> None:
        added = datetime.now(UTC).isoformat(timespec="seconds")
        self._change(lambda ds: [d for d in ds if d.id != device_id]
                     + [PairedDevice(device_id, name, key, False, added)])

    def activate(self, device_id: str) -> None:
        self._change(lambda ds: [replace(d, active=True) if d.id == device_id else d for d in ds])

    def remove(self, device_id: str) -> None:
        self._change(lambda ds: [d for d in ds if d.id != device_id])

    def _change(self, update: Callable[[list[PairedDevice]], list[PairedDevice]]) -> None:
        with self._lock:
            pc_id, devices = self._read()
            self._write(pc_id or _core.new_pc_id(), update(devices))

    def _read(self) -> tuple[str | None, list[PairedDevice]]:
        """Raises OSError if the file exists but can't be read, so a change never overwrites
        phones it couldn't see. A missing or corrupt file reads as no phones."""
        try:
            raw = json.loads(self._path.read_text(encoding="utf-8"))
        except (FileNotFoundError, ValueError):
            return None, []
        if not isinstance(raw, dict):
            return None, []
        devices = []
        for item in raw.get("devices", []):
            try:
                key = system.unprotect(base64.b64decode(item["key"]))
            except (OSError, KeyError, ValueError):
                continue
            if len(key) == 32:
                devices.append(PairedDevice(
                    str(item["id"]), str(item.get("name", "Phone")), key,
                    bool(item.get("active", False)), str(item.get("added", "")),
                ))
        pc_id = raw.get("pc_id")
        return (pc_id if isinstance(pc_id, str) and pc_id else None), devices

    def _write(self, pc_id: str, devices: list[PairedDevice]) -> None:
        payload = {
            "pc_id": pc_id,
            "devices": [
                {
                    "id": d.id, "name": d.name, "active": d.active, "added": d.added,
                    "key": base64.b64encode(system.protect(d.key)).decode("ascii"),
                }
                for d in devices
            ],
        }
        self._path.parent.mkdir(parents=True, exist_ok=True)
        tmp = self._path.with_name(f"{self._path.name}.{os.getpid()}.tmp")
        tmp.write_text(json.dumps(payload, indent=2), encoding="utf-8")
        os.replace(tmp, self._path)
