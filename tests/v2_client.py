"""A phone for the tests: protocol v2 written from docs/remote-protocol.md, independent of the
Rust core, with ``websockets`` and ``cryptography`` (dev-only dependencies)."""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import os
import struct
from typing import Any

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF
from websockets.sync.client import ClientConnection, connect


def _hkdf(ikm: bytes, salt: bytes, info: bytes) -> bytes:
    return HKDF(hashes.SHA256(), 32, salt, info).derive(ikm)


def enroll_secret(canonical_code: str) -> bytes:
    return _hkdf(canonical_code.encode("ascii"), b"autotyper-enroll-v2", b"")


def transcript_hash(fields: list[bytes]) -> bytes:
    digest = hashlib.sha256(b"at2")
    for field in fields:
        digest.update(struct.pack(">H", len(field)) + field)
    return digest.digest()


def _frame_parts(counter: int) -> tuple[bytes, bytes]:
    ctr = counter.to_bytes(8, "big")
    return b"\0\0\0\0" + ctr, b"at2" + ctr


class Rejected(Exception):
    def __init__(self, code: str) -> None:
        super().__init__(code)
        self.code = code


class Phone:
    """One handshake and session. ``reply`` is the PC's first sealed message
    (``welcome``, ``enrolled`` or ``denied``)."""

    def __init__(
        self, port: int, *, key: bytes | None = None, code: str | None = None,
        name: str = "Test phone", pc_id: str | None = None,
    ) -> None:
        self.ws: ClientConnection = connect(
            f"ws://127.0.0.1:{port}/v2", open_timeout=5
        ).__enter__()  # a context manager only, in websockets 16+
        cn = os.urandom(32)
        eph = ec.generate_private_key(ec.SECP256R1())
        cpub = eph.public_key().public_bytes(
            serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint
        )
        if key is not None:
            mode, secret = "device", key
            tag = hmac.new(key, cn, hashlib.sha256).digest()[:16].hex()
        else:
            assert code is not None
            mode, tag, secret = "enroll", "enroll", enroll_secret(code)
        hello = {"v": 2, "mode": mode, "tag": tag, "cn": _b64(cn), "cpub": _b64(cpub)}
        self.ws.send(json.dumps(hello))
        challenge = json.loads(self.ws.recv(timeout=5))
        if challenge["type"] == "reject":
            raise Rejected(challenge["code"])
        assert pc_id is None or challenge["pc_id"] == pc_id
        sn, spub = base64.b64decode(challenge["sn"]), base64.b64decode(challenge["spub"])
        peer = ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), spub)
        shared = eph.exchange(ec.ECDH(), peer)
        th = transcript_hash([
            b"2", mode.encode(), tag.encode(), cn, cpub, challenge["pc_id"].encode(), sn, spub,
        ])
        ikm, salt = secret + shared, cn + sn
        self._send = AESGCM(_hkdf(ikm, salt, b"at2 c2s" + th))
        self._recv = AESGCM(_hkdf(ikm, salt, b"at2 s2c" + th))
        self._send_ctr = self._recv_ctr = 0
        self.pc_id: str = challenge["pc_id"]
        self.send({"type": "auth", "device_name": name})
        self.reply = self.recv()

    def send(self, message: dict[str, Any]) -> None:
        self.ws.send(self.seal(json.dumps(message).encode()))

    def seal(self, plaintext: bytes) -> bytes:
        nonce, aad = _frame_parts(self._send_ctr)
        frame = self._send_ctr.to_bytes(8, "big") + self._send.encrypt(nonce, plaintext, aad)
        self._send_ctr += 1
        return frame

    def recv(self, timeout: float = 5) -> dict[str, Any]:
        frame = self.ws.recv(timeout=timeout)
        assert isinstance(frame, bytes), frame
        assert int.from_bytes(frame[:8], "big") == self._recv_ctr
        nonce, aad = _frame_parts(self._recv_ctr)
        self._recv_ctr += 1
        return json.loads(self._recv.decrypt(nonce, frame[8:], aad))

    def request(self, message: dict[str, Any]) -> dict[str, Any]:
        """Send and return the reply, skipping status pushes."""
        self.send(message)
        while True:
            reply = self.recv()
            if reply["type"] != "status":
                return reply

    def close(self) -> None:
        self.ws.close()


def _b64(data: bytes) -> str:
    return base64.b64encode(data).decode("ascii")
