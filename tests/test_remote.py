"""The phone remote (protocol v2) end to end on localhost, driven by an independent client."""

import base64
import time

import pytest
from v2_client import Phone, Rejected
from websockets.exceptions import ConnectionClosed

from auto_typer import _core
from auto_typer.config import Settings
from auto_typer.devices import DeviceStore
from auto_typer.keys import CapsMode
from auto_typer.remote import MAX_TEXT_BYTES, RemoteError, RemoteServer, pair_uri

STATUS = {"version": 2, "phase": "ready"}


class Host:
    """The desktop side the server talks to."""

    def __init__(self, tmp_path, *, approve=True, on_command=None):
        self.calls: list[tuple[str, dict]] = []
        self.kills = 0
        self.asked: list[tuple[str, str]] = []
        self.approve = approve
        self.store = DeviceStore(tmp_path / "devices.json")

        def command(name, args):
            self.calls.append((name, args))
            return {"ok": True}

        def approve_phone(name, ip):
            self.asked.append((name, ip))
            return self.approve

        def kill():
            self.kills += 1

        self.server = RemoteServer(
            lambda: STATUS, Settings, on_command or command, kill=kill, approve=approve_phone,
            store=self.store, host="127.0.0.1", port=0,
        )
        self.server.start()

    def enroll(self, name="Test phone") -> bytes:
        code = self.server.begin_enrollment()
        phone = Phone(self.server.port, code=code, name=name, pc_id=self.server.pc_id)
        phone.close()
        assert phone.reply["type"] == "enrolled", phone.reply
        return base64.b64decode(phone.reply["device_key"])

    def phone(self, key: bytes) -> Phone:
        phone = Phone(self.server.port, key=key, pc_id=self.server.pc_id)
        assert phone.reply["type"] == "welcome"
        return phone


@pytest.fixture
def host(tmp_path):
    host = Host(tmp_path)
    yield host
    host.server.stop()


@pytest.fixture
def phone(host):
    phone = host.phone(host.enroll())
    yield phone
    phone.close()


def test_pairing_asks_the_user_and_saves_the_phone(host, tmp_path):
    key = host.enroll("Pixel")
    assert host.asked == [("Pixel", "127.0.0.1")]
    [saved] = DeviceStore(tmp_path / "devices.json").load()[1]
    assert (saved.name, saved.key, saved.active) == ("Pixel", key, False)
    host.phone(key).close()
    assert DeviceStore(tmp_path / "devices.json").load()[1][0].active


def test_the_saved_key_is_not_stored_in_the_clear(host, tmp_path):
    key = host.enroll()
    assert base64.b64encode(key) not in (tmp_path / "devices.json").read_bytes()


def test_a_denied_phone_gets_no_key_and_the_code_closes(tmp_path):
    host = Host(tmp_path, approve=False)
    try:
        code = host.server.begin_enrollment()
        phone = Phone(host.server.port, code=code)
        assert phone.reply == {"type": "denied", "reason": "denied"}
        assert host.store.load()[1] == []
    finally:
        host.server.stop()


def test_a_wrong_code_or_unknown_phone_is_refused(host):
    host.server.begin_enrollment()
    with pytest.raises(ConnectionClosed):  # the PC closes on the bad auth frame
        Phone(host.server.port, code="0" * 20)
    with pytest.raises(Rejected) as rejected:
        Phone(host.server.port, key=bytes(32))
    assert rejected.value.code == "unknown_device"


def test_a_paired_phone_remembers_the_pc_after_a_restart(host, tmp_path):
    key = host.enroll()
    host.server.stop()
    again = Host(tmp_path)
    try:
        assert again.server.pc_id == host.server.pc_id
        again.phone(key).close()
    finally:
        again.server.stop()


def test_the_welcome_carries_the_status_before_any_change(host, phone):
    assert phone.reply["status"] == STATUS
    assert (phone.reply["armed"], phone.reply["kill_lock"]) == (True, False)


def test_start_merges_and_clamps_settings(host, phone):
    ack = phone.request({
        "type": "start", "request_id": "r1", "text": "hello",
        "settings": {"speed_ms": 999_999, "caps_mode": "uppercase", "paste_mode": True},
    })
    assert ack == {"type": "ack", "ref": "r1", "ok": True}
    [(name, args)] = host.calls
    assert (name, args["text"]) == ("start", "hello")
    assert args["settings"].speed_ms == 10_000  # clamped
    assert args["settings"].caps_mode is CapsMode.UPPERCASE
    assert args["settings"].paste_mode is True
    assert args["settings"].delay_ms == Settings().delay_ms  # unsent fields keep the PC's value


def test_retried_start_types_once(host, phone):
    start = {"type": "start", "request_id": "r1", "text": "hello"}
    phone.request(start)
    assert phone.request(start).get("duplicate") is True
    assert len(host.calls) == 1


@pytest.mark.parametrize(
    "start",
    [
        {"text": "   "},
        {"text": "hi", "settings": {"caps_mode": "shouting"}},
        {"text": "hi", "settings": {"speed_ms": "fast"}},
    ],
)
def test_invalid_start_is_rejected(host, phone, start):
    assert phone.request({"type": "start", **start})["error"] == "invalid"
    assert host.calls == []


def test_oversized_text_is_rejected(host, phone):
    ack = phone.request({"type": "start", "text": "x" * (MAX_TEXT_BYTES + 1)})
    assert ack["error"] == "too_long"
    assert host.calls == []


def test_command_refusals_keep_their_code(tmp_path):
    def busy(name, args):
        raise RemoteError(409, "already typing")

    host = Host(tmp_path, on_command=busy)
    try:
        phone = host.phone(host.enroll())
        ack = phone.request({"type": "pause", "request_id": "p"})
        assert (ack["ok"], ack["error"]) == (False, "running")
        phone.close()
    finally:
        host.server.stop()


def test_standby_refuses_typing_even_for_a_repeated_start(host, phone):
    start = {"type": "start", "request_id": "r1", "text": "hello"}
    assert phone.request(start)["ok"]
    host.server.set_arming(False, False)
    ack = phone.request(start)
    assert ack["error"] == "standby" and "duplicate" not in ack
    assert phone.request({"type": "resume"})["error"] == "standby"
    assert [name for name, _ in host.calls] == ["start"]


def test_kill_works_on_standby_and_reaches_the_desktop_at_once(host, phone):
    host.server.set_arming(False, True)
    assert phone.request({"type": "kill"})["ok"]
    assert phone.request({"type": "stop"})["ok"]
    assert host.kills == 1
    assert [name for name, _ in host.calls] == ["stop"]


def test_only_the_desktop_re_arms_after_a_kill(host, phone):
    host.server.set_arming(False, True)
    assert phone.request({"type": "arm", "armed": True})["error"] == "rearm_at_pc"
    host.server.set_arming(False, False)
    assert phone.request({"type": "arm", "armed": True})["ok"]
    assert host.calls == [("arm", {"armed": True})]


def test_status_is_pushed_when_it_changes(host, phone):
    host.server.publish({"version": 2, "phase": "typing"})
    deadline = time.monotonic() + 3
    while time.monotonic() < deadline:
        message = phone.recv()
        if message["type"] == "status" and message["status"]["phase"] == "typing":
            return
    pytest.fail("no status push")


def test_unpairing_closes_the_session_and_forgets_the_key(host, tmp_path):
    key = host.enroll()
    phone = host.phone(key)
    [device] = host.server.devices()
    host.server.revoke(device.id)
    with pytest.raises(ConnectionClosed):  # closed by the PC
        for _ in range(50):
            phone.recv(timeout=1)
    with pytest.raises(Rejected):
        Phone(host.server.port, key=key)
    assert DeviceStore(tmp_path / "devices.json").load()[1] == []


def test_clipboard_sync_reaches_the_desktop_once(host, phone):
    clip = {"type": "clipboard", "request_id": "c1", "text": "from my phone", "mode": "load"}
    assert phone.request(clip)["ok"]
    assert phone.request(clip)["duplicate"] is True
    assert host.calls == [("clipboard", {"text": "from my phone", "mode": "load"})]
    host.server.set_arming(False, False)
    typed = {"type": "clipboard", "request_id": "c2", "text": "x", "mode": "type"}
    assert phone.request(typed)["error"] == "standby"


def test_pair_uri_carries_everything_the_phone_needs():
    assert pair_uri("192.168.1.5", 8765, "ab12", "CODE") == (
        "autotyper://pair?v=2&host=192.168.1.5&port=8765&id=ab12&code=CODE"
    )


def test_arming_rules_reach_python():
    assert _core.arming_check("start", False, False, "desktop") == "standby"
    assert _core.arming_check("arm", False, True, "phone") == "rearm_at_pc"
    assert _core.arming_check("arm", False, True, "desktop") is None
    assert _core.arming_check("kill", False, True, "phone") is None
