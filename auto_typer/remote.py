"""Phone remote: a LAN HTTP server that lets the Android app drive typing.

The protocol, pairing code, validation and HTTP server are implemented in the
Rust core (``auto_typer._core.RemoteServer``). Commands are handed to the app's
callbacks, which run them on the Tk thread, so the desktop stays in charge.
The protocol is documented in docs/remote-protocol.md.
"""

from __future__ import annotations

import json
import socket
import time
from collections.abc import Callable
from typing import Any

from . import _core
from .config import Settings, settings_from_dict, settings_to_json

PROTOCOL_VERSION = _core.PROTOCOL_VERSION
DEFAULT_PORT = _core.DEFAULT_PORT
MAX_BODY_BYTES = _core.MAX_BODY_BYTES


class RemoteError(Exception):
    """A request the server refuses, with the HTTP status to reply with."""

    def __init__(self, status: int, message: str) -> None:
        super().__init__(message)
        self.status = status


def make_code() -> str:
    return _core.make_code()


def lan_ip() -> str:
    """The address other devices on the LAN reach this PC at (sends no packets)."""
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
        try:
            probe.connect(("10.255.255.255", 1))
            return probe.getsockname()[0]
        except OSError:
            return "127.0.0.1"


class RemoteServer:
    """Serves the phone API on the Rust server thread while switched on."""

    def __init__(
        self,
        get_status: Callable[[], dict[str, Any]],
        get_settings: Callable[[], Settings],
        on_command: Callable[[str, dict[str, Any]], dict[str, Any]],
        *,
        host: str = "0.0.0.0",
        port: int = DEFAULT_PORT,
    ) -> None:
        """``on_command(name, args)`` runs a command and returns the JSON reply;
        it may raise RemoteError (e.g. 409 while typing is already running)."""
        self._on_command = on_command
        self._host = host
        self._port = port
        self._core = _core.RemoteServer(
            lambda: json.dumps(get_status()),
            lambda: settings_to_json(get_settings()),
            self._command,
        )

    def _command(self, name: str, args_json: str) -> str:
        args = json.loads(args_json)
        if name == "start":
            args = {"text": args["text"], "settings": settings_from_dict(args["settings"])}
        return json.dumps(self._on_command(name, args))

    @property
    def running(self) -> bool:
        return self._core.running

    @property
    def port(self) -> int:
        return self._core.port

    @property
    def code(self) -> str:
        return self._core.code

    @property
    def last_seen(self) -> float:
        """time.monotonic() of the last authorized request, 0.0 if none."""
        age = self._core.last_seen_age
        return 0.0 if age is None else time.monotonic() - age

    def set_arming(self, armed: bool, kill_lock: bool) -> None:
        """Mirror the master switch so phone requests are refused without
        waiting on the desktop (safe from any thread)."""
        self._core.set_arming(armed, kill_lock)

    def start(self) -> None:
        """Start serving with a fresh pairing code."""
        self._core.start(self._host, self._port)

    def stop(self) -> None:
        self._core.stop()

    def pair_uri(self, host: str) -> str:
        """What the QR code carries; the Android app parses it."""
        return self._core.pair_uri(host)

    def handle(
        self, method: str, path: str, client_ip: str, authorization: str | None, body: bytes
    ) -> tuple[int, dict[str, Any]]:
        """Answer one request with (HTTP status, JSON reply)."""
        status, reply = self._core.handle(method, path, client_ip, authorization, body)
        return status, json.loads(reply)
