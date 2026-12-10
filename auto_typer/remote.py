"""Phone remote (protocol v2): paired phones drive typing over an encrypted WebSocket.

The handshake, encryption, pairing codes, validation and server are in the Rust core
(``auto_typer._core.RemoteServer``); paired devices are saved by :mod:`auto_typer.devices`.
Commands are handed to the app's callbacks, which run them on the Tk thread, so the desktop stays
in charge. The protocol is documented in docs/remote-protocol.md.
"""

from __future__ import annotations

import json
import socket
from collections.abc import Callable
from typing import Any
from urllib.parse import quote

from . import _core
from .config import Settings, settings_from_dict, settings_to_json
from .devices import DeviceStore, PairedDevice

PROTOCOL_VERSION = _core.PROTOCOL_VERSION
DEFAULT_PORT = _core.DEFAULT_PORT
MAX_TEXT_BYTES = _core.MAX_TEXT_BYTES
WS_PATH = _core.WS_PATH


class RemoteError(Exception):
    """A command the desktop refuses. *status* says why: 409 already typing, 423 Standby,
    403 re-arm at the PC, 400 invalid."""

    def __init__(self, status: int, message: str) -> None:
        super().__init__(message)
        self.status = status


def lan_ip() -> str:
    """The address other devices on the LAN reach this PC at (sends no packets)."""
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
        try:
            probe.connect(("10.255.255.255", 1))
            return probe.getsockname()[0]
        except OSError:
            return "127.0.0.1"


def pair_uri(host: str, port: int, pc_id: str, code: str) -> str:
    """What the pairing QR code carries; the Android app parses it."""
    return (
        f"autotyper://pair?v={PROTOCOL_VERSION}&host={quote(host)}&port={port}"
        f"&id={quote(pc_id)}&code={quote(code)}"
    )


def group_code(code: str) -> str:
    """``XXXXX-XXXXX-XXXXX-XXXXX``, for showing a pairing code."""
    return _core.group_code(code)


class RemoteServer:
    """Serves paired phones while switched on."""

    def __init__(
        self,
        get_status: Callable[[], dict[str, Any]],
        get_settings: Callable[[], Settings],
        on_command: Callable[[str, dict[str, Any]], dict[str, Any]],
        *,
        kill: Callable[[], None],
        approve: Callable[[str, str], bool],
        store: DeviceStore,
        host: str = "0.0.0.0",
        port: int = DEFAULT_PORT,
        on_paired: Callable[[], None] | None = None,
    ) -> None:
        """``on_command(name, args)`` runs a command and returns the reply; it may raise
        RemoteError. ``kill`` runs on the server thread at once. ``approve(name, ip)`` asks the
        user whether a phone may pair (it may block). ``on_paired`` hears about new phones."""
        self._on_command = on_command
        self._store = store
        self._host = host
        self._port = port
        self._on_paired = on_paired
        self._get_status = get_status
        pc_id, devices = store.load()
        self._core = _core.RemoteServer(
            lambda: json.dumps(get_status()),
            lambda: settings_to_json(get_settings()),
            self._command,
            kill,
            approve,
            self._enrolled,
            self._activated,
            pc_id,
            [d.as_core() for d in devices],
        )

    def _command(self, name: str, args_json: str) -> str:
        args = json.loads(args_json)
        if name == "start":
            args = {"text": args["text"], "settings": settings_from_dict(args["settings"])}
        return json.dumps(self._on_command(name, args))

    def _enrolled(self, device_id: str, name: str, key: bytes) -> bool:
        """Save a new phone before it is told its key (server thread)."""
        try:
            self._store.add(device_id, name, key)
        except OSError:
            return False
        if self._on_paired is not None:
            self._on_paired()
        return True

    def _activated(self, device_id: str) -> None:
        try:
            self._store.activate(device_id)
        except OSError:
            pass  # still paired in memory; saved as active at the next change

    @property
    def running(self) -> bool:
        return self._core.running

    @property
    def port(self) -> int:
        return self._core.port

    @property
    def pc_id(self) -> str:
        return self._core.pc_id

    def set_arming(self, armed: bool, kill_lock: bool) -> None:
        """Mirror the master switch so phone requests are refused without waiting on the
        desktop (safe from any thread, including the global-hotkey callback)."""
        self._core.set_arming(armed, kill_lock)

    def start(self) -> None:
        self.publish(self._get_status())  # a phone's welcome carries it before any change
        self._core.start(self._host, self._port)

    def stop(self) -> None:
        self._core.stop()

    def begin_enrollment(self) -> str:
        """Open a one-time pairing code, valid for 10 minutes and one phone."""
        return self._core.begin_enrollment()

    def cancel_enrollment(self) -> None:
        self._core.cancel_enrollment()

    def devices(self) -> list[PairedDevice]:
        return [PairedDevice(i, n, bytes(k), a) for i, n, k, a in self._core.devices()]

    def connected(self) -> list[str]:
        """Ids of the phones connected right now."""
        return self._core.connected()

    def revoke(self, device_id: str) -> None:
        """Unpair a phone: its open session closes and its key stops working."""
        self._core.revoke(device_id)
        self._store.remove(device_id)

    def publish(self, status: dict[str, Any]) -> None:
        """Push the desktop's status to connected phones."""
        self._core.publish(json.dumps(status))
