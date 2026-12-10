"""Self-update: release parsing, download checks, and the in-place exe swap."""

import hashlib
import io
import json

import pytest

from auto_typer import updater
from auto_typer.updater import Release, UpdateError

BASE = updater.DOWNLOAD_PREFIX + "v9.0.0/"
NEW_EXE = b"MZ new build" * 1000


def release_json(**overrides):
    data = {
        "tag_name": "v9.0.0",
        "html_url": "https://github.com/4LPH7/Auto_Typer/releases/tag/v9.0.0",
        "draft": False,
        "prerelease": False,
        "assets": [
            {"name": "AutoTyper.exe", "browser_download_url": BASE + "AutoTyper.exe"},
            {"name": "SHA256SUMS.txt", "browser_download_url": BASE + "SHA256SUMS.txt"},
            {"name": "evil.exe", "browser_download_url": "https://example.com/evil.exe"},
        ],
    }
    data.update(overrides)
    return data


def opener_for(files):
    """A urlopen stand-in serving *files* by URL."""

    def open_(request, timeout):
        return io.BytesIO(files[request.full_url])

    return open_


def sums(exe=NEW_EXE):
    return f"{hashlib.sha256(exe).hexdigest()}  AutoTyper.exe\n".encode()


@pytest.mark.parametrize(
    ("text", "version"),
    [("v3.1.0", (3, 1, 0)), ("3.1", (3, 1, 0)), ("v10", (10, 0, 0)), ("v3.1.0-rc1", None), ("latest", None)],
)
def test_parse_version(text, version):
    assert updater.parse_version(text) == version


def test_a_newer_release_is_found_and_foreign_assets_dropped():
    files = {updater.LATEST_URL: json.dumps(release_json()).encode()}
    release = updater.fetch_latest(opener_for(files))
    assert release is not None and release.label == "9.0.0"
    assert set(release.assets) == {"AutoTyper.exe", "SHA256SUMS.txt"}


@pytest.mark.parametrize("override", [{"tag_name": "v0.0.1"}, {"prerelease": True}, {"draft": True}])
def test_old_drafts_and_prereleases_are_no_news(override):
    files = {updater.LATEST_URL: json.dumps(release_json(**override)).encode()}
    assert updater.fetch_latest(opener_for(files)) is None


def test_parse_sums_reads_sha256sum_output():
    digest = "a" * 64
    assert updater.parse_sums(f"{digest}  AutoTyper.exe\n{digest} *AutoTyper.apk\njunk\n") == {
        "AutoTyper.exe": digest,
        "AutoTyper.apk": digest,
    }


def make_release():
    release = updater.parse_release(release_json())
    assert isinstance(release, Release)
    return release


def test_stage_downloads_and_verifies_next_to_the_exe(tmp_path):
    exe = tmp_path / "AutoTyper.exe"
    exe.write_bytes(b"old")
    files = {BASE + "SHA256SUMS.txt": sums(), BASE + "AutoTyper.exe": NEW_EXE}
    new = updater.stage(make_release(), exe, opener_for(files))
    assert new == tmp_path / "AutoTyper.exe.update"
    assert new.read_bytes() == NEW_EXE


def test_a_tampered_download_is_deleted(tmp_path):
    exe = tmp_path / "AutoTyper.exe"
    files = {BASE + "SHA256SUMS.txt": sums(b"something else"), BASE + "AutoTyper.exe": NEW_EXE}
    with pytest.raises(UpdateError, match="checksum"):
        updater.stage(make_release(), exe, opener_for(files))
    assert list(tmp_path.iterdir()) == []


def test_a_release_without_checksums_is_refused(tmp_path):
    release = updater.parse_release(release_json(assets=release_json()["assets"][:1]))
    with pytest.raises(UpdateError):
        updater.stage(release, tmp_path / "AutoTyper.exe", opener_for({}))


def test_swap_then_cleanup_leaves_only_the_new_exe(tmp_path):
    exe = tmp_path / "AutoTyper.exe"
    exe.write_bytes(b"old")
    new = tmp_path / "AutoTyper.exe.update"
    new.write_bytes(b"new")
    updater.swap(exe, new)
    assert exe.read_bytes() == b"new"
    assert (tmp_path / "AutoTyper.exe.old").read_bytes() == b"old"
    updater.cleanup(exe)
    assert [p.name for p in tmp_path.iterdir()] == ["AutoTyper.exe"]


def test_swap_puts_the_old_exe_back_if_the_new_one_is_missing(tmp_path):
    exe = tmp_path / "AutoTyper.exe"
    exe.write_bytes(b"old")
    with pytest.raises(OSError):
        updater.swap(exe, tmp_path / "missing.update")
    assert exe.read_bytes() == b"old"
