"""Self-update for the Windows exe from the project's GitHub releases.

Flow: ``fetch_latest`` asks GitHub for the newest release; ``stage`` downloads its
``AutoTyper.exe`` next to the running exe and checks it against the release's
``SHA256SUMS.txt``; ``swap`` renames the running exe to ``.old`` (Windows allows renaming a
running exe) and moves the new one into its place; ``relaunch`` starts it with
``--after-update <pid>``, and the new copy waits for the old one to exit, then ``cleanup``
deletes ``.old``. Nothing is left behind: no installer, no temp folder, no extra files.

The checksum catches corrupt or truncated downloads and anything not published with the
release; it doesn't protect against a compromised GitHub account (the exe isn't signed).
"""

from __future__ import annotations

import hashlib
import json
import os
import re
import subprocess
import sys
import time
import urllib.request
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path
from typing import IO, Any

from . import __version__

REPO = "4LPH7/Auto_Typer"
LATEST_URL = f"https://api.github.com/repos/{REPO}/releases/latest"
DOWNLOAD_PREFIX = f"https://github.com/{REPO}/releases/download/"
EXE_ASSET = "AutoTyper.exe"
SUMS_ASSET = "SHA256SUMS.txt"
MAX_EXE_BYTES = 300 * 1024 * 1024
MAX_SUMS_BYTES = 64 * 1024
TIMEOUT_S = 15
OLD_SUFFIX = ".old"
NEW_SUFFIX = ".update"

Opener = Callable[..., IO[bytes]]


class UpdateError(Exception):
    """An update that can't go ahead; the message is for the user."""


@dataclass(frozen=True)
class Release:
    version: tuple[int, int, int]
    tag: str
    page: str
    assets: dict[str, str]  # name -> download URL

    @property
    def label(self) -> str:
        return ".".join(map(str, self.version))


def parse_version(text: str) -> tuple[int, int, int] | None:
    """``v3.1.0`` or ``3.1`` -> (3, 1, 0). Pre-releases (``3.1.0-rc1``) and junk -> None."""
    match = re.fullmatch(r"v?(\d+)(?:\.(\d+))?(?:\.(\d+))?", text.strip())
    if match is None:
        return None
    major, minor, patch = (int(part or 0) for part in match.groups())
    return (major, minor, patch)


CURRENT = parse_version(__version__) or (0, 0, 0)


def parse_release(data: Any) -> Release | None:
    """A published, final release from GitHub's JSON, or None."""
    if not isinstance(data, dict) or data.get("draft") or data.get("prerelease"):
        return None
    version = parse_version(str(data.get("tag_name", "")))
    if version is None:
        return None
    assets = {
        str(a.get("name")): str(a.get("browser_download_url"))
        for a in data.get("assets", [])
        if isinstance(a, dict) and str(a.get("browser_download_url", "")).startswith(DOWNLOAD_PREFIX)
    }
    return Release(version, str(data["tag_name"]), str(data.get("html_url", "")), assets)


def _request(url: str) -> urllib.request.Request:
    return urllib.request.Request(
        url,
        headers={"User-Agent": f"AutoTyper/{__version__}", "Accept": "application/vnd.github+json"},
    )


def fetch_latest(opener: Opener = urllib.request.urlopen) -> Release | None:
    """The latest release if it is newer than this copy, else None. Raises OSError offline."""
    with opener(_request(LATEST_URL), timeout=TIMEOUT_S) as response:
        release = parse_release(json.loads(response.read(1024 * 1024)))
    return release if release is not None and release.version > CURRENT else None


def parse_sums(text: str) -> dict[str, str]:
    """``sha256sum`` output: ``<64 hex>  <name>`` (``*name`` in binary mode) per line."""
    sums = {}
    for line in text.splitlines():
        match = re.fullmatch(r"([0-9a-fA-F]{64})\s+\*?(\S.*)", line.strip())
        if match:
            sums[match.group(2).strip()] = match.group(1).lower()
    return sums


def _download(url: str, dest: IO[bytes] | None, limit: int, opener: Opener) -> tuple[bytes, str]:
    """Stream *url* (into *dest* if given). Returns (body if no dest, sha256 hex)."""
    digest = hashlib.sha256()
    kept = bytearray()
    size = 0
    with opener(_request(url), timeout=TIMEOUT_S) as response:
        while chunk := response.read(1 << 16):
            size += len(chunk)
            if size > limit:
                raise UpdateError("The download is larger than expected; update cancelled.")
            digest.update(chunk)
            if dest is None:
                kept.extend(chunk)
            else:
                dest.write(chunk)
    return bytes(kept), digest.hexdigest()


def stage(release: Release, exe: Path, opener: Opener = urllib.request.urlopen) -> Path:
    """Download and verify the new exe as ``<exe>.update``; returns its path."""
    exe_url, sums_url = release.assets.get(EXE_ASSET), release.assets.get(SUMS_ASSET)
    if not exe_url or not sums_url:
        raise UpdateError(f"Release {release.label} has no verified Windows download yet.")
    body, _ = _download(sums_url, None, MAX_SUMS_BYTES, opener)
    expected = parse_sums(body.decode("utf-8", "replace")).get(EXE_ASSET)
    if expected is None:
        raise UpdateError(f"Release {release.label} has no checksum for {EXE_ASSET}.")
    new = exe.with_name(exe.name + NEW_SUFFIX)
    try:
        with open(new, "wb") as out:
            _, actual = _download(exe_url, out, MAX_EXE_BYTES, opener)
        if actual != expected:
            raise UpdateError("The download didn't match its checksum; update cancelled.")
    except BaseException:
        new.unlink(missing_ok=True)
        raise
    return new


def swap(exe: Path, new: Path) -> None:
    """Put *new* where *exe* is; the running exe becomes ``<exe>.old`` until cleanup."""
    old = exe.with_name(exe.name + OLD_SUFFIX)
    old.unlink(missing_ok=True)
    os.replace(exe, old)
    try:
        os.replace(new, exe)
    except OSError:
        os.replace(old, exe)  # put the working copy back
        raise


def relaunch(exe: Path, pid: int) -> None:
    """Start the new exe; it waits for *pid* (this copy) to exit before it claims the app."""
    env = dict(os.environ)
    # A onefile child would otherwise inherit this process's unpack folder and leave its own.
    env["PYINSTALLER_RESET_ENVIRONMENT"] = "1"
    flags = getattr(subprocess, "DETACHED_PROCESS", 0) | getattr(subprocess, "CREATE_NEW_PROCESS_GROUP", 0)
    subprocess.Popen([str(exe), "--after-update", str(pid)], env=env, close_fds=True, creationflags=flags)


def wait_for_exit(pid: int, timeout_s: float = 20) -> None:
    """Block until process *pid* has exited (or the timeout passes)."""
    if sys.platform != "win32":
        return
    import ctypes

    kernel32 = ctypes.windll.kernel32
    handle = kernel32.OpenProcess(0x00100000, False, pid)  # SYNCHRONIZE
    if not handle:
        return  # already gone
    try:
        kernel32.WaitForSingleObject(handle, int(timeout_s * 1000))
    finally:
        kernel32.CloseHandle(handle)


def cleanup(exe: Path, attempts: int = 10) -> None:
    """Delete what an update leaves next to the exe. The old copy may hold its file for a
    moment after it exits, so retry briefly."""
    for leftover in (exe.with_name(exe.name + OLD_SUFFIX), exe.with_name(exe.name + NEW_SUFFIX)):
        for _ in range(attempts):
            try:
                leftover.unlink(missing_ok=True)
                break
            except OSError:
                time.sleep(0.2)


def running_exe() -> Path | None:
    """The exe to replace, or None when running from source (then only notify)."""
    return Path(sys.executable) if getattr(sys, "frozen", False) else None
