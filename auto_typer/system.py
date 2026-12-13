"""Small Windows integrations: the clipboard, the foreground window, autostart.

Each function degrades gracefully elsewhere so the engine and tests run on any
platform; only Windows gets the real behaviour.
"""

from __future__ import annotations

import ctypes
import os
import sys
import time
from pathlib import Path

_IS_WINDOWS = sys.platform == "win32"

# ------------------------------------------------------------------ clipboard

_CF_UNICODETEXT = 13
_GMEM_MOVEABLE = 0x0002

if _IS_WINDOWS:
    _user32 = ctypes.windll.user32
    _kernel32 = ctypes.windll.kernel32
    _user32.OpenClipboard.argtypes = [ctypes.c_void_p]
    _user32.GetClipboardData.restype = ctypes.c_void_p
    _user32.SetClipboardData.argtypes = [ctypes.c_uint, ctypes.c_void_p]
    _user32.SetClipboardData.restype = ctypes.c_void_p
    _user32.GetForegroundWindow.restype = ctypes.c_void_p
    _user32.GetWindowThreadProcessId.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_ulong)]
    _user32.IsWindowVisible.argtypes = [ctypes.c_void_p]
    _user32.GetWindowTextLengthW.argtypes = [ctypes.c_void_p]
    _ENUM_WINDOWS_PROC = ctypes.WINFUNCTYPE(ctypes.c_int, ctypes.c_void_p, ctypes.c_void_p)
    _user32.EnumWindows.argtypes = [_ENUM_WINDOWS_PROC, ctypes.c_void_p]
    _kernel32.OpenProcess.argtypes = [ctypes.c_ulong, ctypes.c_int, ctypes.c_ulong]
    _kernel32.OpenProcess.restype = ctypes.c_void_p
    _kernel32.QueryFullProcessImageNameW.argtypes = [
        ctypes.c_void_p, ctypes.c_ulong, ctypes.c_wchar_p, ctypes.POINTER(ctypes.c_ulong),
    ]
    _kernel32.CloseHandle.argtypes = [ctypes.c_void_p]
    _kernel32.GlobalAlloc.argtypes = [ctypes.c_uint, ctypes.c_size_t]
    _kernel32.GlobalAlloc.restype = ctypes.c_void_p
    _kernel32.GlobalLock.argtypes = [ctypes.c_void_p]
    _kernel32.GlobalLock.restype = ctypes.c_void_p
    _kernel32.GlobalUnlock.argtypes = [ctypes.c_void_p]
    _kernel32.GlobalFree.argtypes = [ctypes.c_void_p]
    _user32.GetClipboardSequenceNumber.restype = ctypes.c_ulong
    _user32.RegisterClipboardFormatW.argtypes = [ctypes.c_wchar_p]
    _user32.RegisterClipboardFormatW.restype = ctypes.c_uint
    _user32.IsClipboardFormatAvailable.argtypes = [ctypes.c_uint]
    _user32.GetClipboardData.argtypes = [ctypes.c_uint]
    _user32.GetClipboardOwner.restype = ctypes.c_void_p
    _kernel32.LocalFree.argtypes = [ctypes.c_void_p]
    ctypes.windll.crypt32.CryptProtectData.argtypes = [
        ctypes.c_void_p, ctypes.c_wchar_p, ctypes.c_void_p, ctypes.c_void_p,
        ctypes.c_void_p, ctypes.c_ulong, ctypes.c_void_p,
    ]
    ctypes.windll.crypt32.CryptUnprotectData.argtypes = [
        ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p,
        ctypes.c_void_p, ctypes.c_ulong, ctypes.c_void_p,
    ]

# Registered formats that mark a clip as private: clipboard managers and
# monitors (including our own watcher) skip it, and Windows keeps it out of the
# clipboard history (Win+V) and cloud sync. Typed text may be a password.
_EXCLUDE_FROM_MONITORS = "ExcludeClipboardContentFromMonitorProcessing"
_KEEP_OUT_OF_HISTORY = "CanIncludeInClipboardHistory"
_KEEP_OUT_OF_CLOUD = "CanUploadToCloudClipboard"


def _open_clipboard() -> None:
    for _ in range(20):  # another program may hold the clipboard for a moment
        if _user32.OpenClipboard(None):
            return
        time.sleep(0.01)
    raise OSError("the clipboard is in use by another program")


def _set_clipboard_data(fmt: int, data: bytes) -> None:
    """Add one format to the open clipboard (it takes the memory over on success)."""
    handle = _kernel32.GlobalAlloc(_GMEM_MOVEABLE, max(len(data), 1))
    if not handle:
        raise OSError("out of memory for the clipboard")
    ctypes.memmove(_kernel32.GlobalLock(handle), data, len(data))
    _kernel32.GlobalUnlock(handle)
    if not _user32.SetClipboardData(fmt, handle):
        _kernel32.GlobalFree(handle)
        raise OSError("couldn't write to the clipboard")


def _format(name: str) -> int:
    fmt = int(_user32.RegisterClipboardFormatW(name))
    if not fmt:
        raise OSError(f"couldn't register the clipboard format {name}")
    return fmt


def copy_text(text: str, *, private: bool = False) -> None:
    """Put *text* on the clipboard.

    *private* also marks it so clipboard monitors, the Windows clipboard
    history and cloud clipboard sync leave it alone (used for paste mode). The
    marks go on first, and a failure empties the clipboard, so private text is
    never published unmarked.
    """
    if not _IS_WINDOWS:
        import pyperclip  # optional on other platforms

        pyperclip.copy(text)
        return
    _open_clipboard()
    try:
        _user32.EmptyClipboard()
        try:
            if private:
                no = (0).to_bytes(4, "little")  # DWORD 0
                _set_clipboard_data(_format(_EXCLUDE_FROM_MONITORS), b"")
                _set_clipboard_data(_format(_KEEP_OUT_OF_HISTORY), no)
                _set_clipboard_data(_format(_KEEP_OUT_OF_CLOUD), no)
            _set_clipboard_data(_CF_UNICODETEXT, text.encode("utf-16-le") + b"\x00\x00")
        except OSError:
            _user32.EmptyClipboard()
            raise
    finally:
        _user32.CloseClipboard()


def clipboard_sequence() -> int:
    """A number that changes whenever the clipboard does (cheap: no open)."""
    if not _IS_WINDOWS:
        return 0
    return int(_user32.GetClipboardSequenceNumber())


def _dword_is_zero(fmt: int) -> bool:
    handle = _user32.GetClipboardData(fmt)
    if not handle:
        return False
    pointer = _kernel32.GlobalLock(handle)
    if not pointer:
        return False
    try:
        return ctypes.c_uint32.from_address(pointer).value == 0
    finally:
        _kernel32.GlobalUnlock(handle)


def _is_private_open() -> bool:
    """With the clipboard open: does the clip ask monitors to leave it alone?
    Password managers use any of these marks."""
    available = _user32.IsClipboardFormatAvailable
    if available(_format(_EXCLUDE_FROM_MONITORS)) or available(_format("Clipboard Viewer Ignore")):
        return True
    return any(
        available(fmt) and _dword_is_zero(fmt)
        for fmt in (_format(_KEEP_OUT_OF_HISTORY), _format(_KEEP_OUT_OF_CLOUD))
    )


def _owned_by_us() -> bool:
    """With the clipboard open: did a window of this process write the clip?
    (Ctrl+C / Ctrl+X in Auto Typer's own text box, for example.)"""
    owner = _user32.GetClipboardOwner()
    if not owner:
        return False
    pid = ctypes.c_ulong()
    _user32.GetWindowThreadProcessId(owner, ctypes.byref(pid))
    return pid.value == os.getpid()


def read_copied_text() -> str | None:
    """The clipboard's text for Clipboard Mode, or None when it must not be read:
    a private clip, a clip Auto Typer's own window wrote, no text, or a clip
    that changed while it was being read. The checks and the read happen in one
    clipboard open, so a clip can't turn private between them."""
    if not _IS_WINDOWS:
        return None
    before = clipboard_sequence()
    _open_clipboard()
    try:
        # Owner first: our own (Tk) clips use delayed rendering, and asking for
        # their data would have Tk render them; we never need it.
        if _owned_by_us() or _is_private_open():
            return None
        handle = _user32.GetClipboardData(_CF_UNICODETEXT)
        if not handle:
            return None
        pointer = _kernel32.GlobalLock(handle)
        if not pointer:
            return None
        try:
            text = ctypes.wstring_at(pointer)
        finally:
            _kernel32.GlobalUnlock(handle)
    finally:
        _user32.CloseClipboard()
    return text if clipboard_sequence() == before else None


def read_text() -> str:
    """The clipboard's text, or "" if it holds none."""
    if not _IS_WINDOWS:
        import pyperclip

        return str(pyperclip.paste())
    _open_clipboard()
    try:
        handle = _user32.GetClipboardData(_CF_UNICODETEXT)
        if not handle:
            return ""
        pointer = _kernel32.GlobalLock(handle)
        try:
            return ctypes.wstring_at(pointer)
        finally:
            _kernel32.GlobalUnlock(handle)
    finally:
        _user32.CloseClipboard()


# ----------------------------------------------------------------- secrets


class _Blob(ctypes.Structure):
    _fields_ = [("cbData", ctypes.c_ulong), ("pbData", ctypes.POINTER(ctypes.c_char))]


_CRYPTPROTECT_UI_FORBIDDEN = 0x1


def _dpapi(data: bytes, protect: bool) -> bytes:
    crypt32 = ctypes.windll.crypt32
    buffer = ctypes.create_string_buffer(data, len(data))
    blob_in = _Blob(len(data), ctypes.cast(buffer, ctypes.POINTER(ctypes.c_char)))
    blob_out = _Blob()
    call = crypt32.CryptProtectData if protect else crypt32.CryptUnprotectData
    description = "Auto Typer" if protect else None
    if not call(
        ctypes.byref(blob_in), description, None, None, None,
        _CRYPTPROTECT_UI_FORBIDDEN, ctypes.byref(blob_out),
    ):
        raise OSError("Windows couldn't protect or unprotect the data")
    try:
        return ctypes.string_at(blob_out.pbData, blob_out.cbData)
    finally:
        _kernel32.LocalFree(ctypes.cast(blob_out.pbData, ctypes.c_void_p))


def protect(data: bytes) -> bytes:
    """Encrypt *data* for the current Windows user (DPAPI). Elsewhere it's returned as is."""
    return _dpapi(data, True) if _IS_WINDOWS else data


def unprotect(data: bytes) -> bytes:
    """Reverse :func:`protect`. Raises OSError if this user can't decrypt it."""
    return _dpapi(data, False) if _IS_WINDOWS else data


# ----------------------------------------------------------- foreground window


def foreground_window() -> int | None:
    """A handle identifying the window that has focus, or None if unknown."""
    if not _IS_WINDOWS:
        return None
    return _user32.GetForegroundWindow() or None


def foreground_is_ours() -> bool:
    """True if the window that has focus belongs to Auto Typer itself."""
    if not _IS_WINDOWS:
        return False
    hwnd = _user32.GetForegroundWindow()
    if not hwnd:
        return False
    return _window_pid(hwnd) == os.getpid()


_PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
_PATH_BUFFER_CHARS = 4096  # room for any real exe path; a longer one just never matches


def _window_pid(hwnd: int) -> int:
    pid = ctypes.c_ulong()
    _user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
    return pid.value


def _app_name(hwnd: int) -> str | None:
    """Lower-case exe name (``notepad.exe``) of the process that owns *hwnd*."""
    pid = _window_pid(hwnd)
    if not pid:
        return None
    handle = _kernel32.OpenProcess(_PROCESS_QUERY_LIMITED_INFORMATION, 0, pid)
    if not handle:
        return None  # a protected process: we can't tell, so it never matches
    try:
        size = ctypes.c_ulong(_PATH_BUFFER_CHARS)
        path = ctypes.create_unicode_buffer(_PATH_BUFFER_CHARS)
        if not _kernel32.QueryFullProcessImageNameW(handle, 0, path, ctypes.byref(size)):
            return None
        return Path(path.value).name.lower()
    finally:
        _kernel32.CloseHandle(handle)


def foreground_app() -> str | None:
    """The app that has focus, as its exe name (``notepad.exe``), or None if unknown."""
    if not _IS_WINDOWS:
        return None
    hwnd = _user32.GetForegroundWindow()
    return _app_name(hwnd) if hwnd else None


def open_apps() -> list[str]:
    """Exe names of the apps that have a visible window, sorted, without Auto Typer."""
    if not _IS_WINDOWS:
        return []
    own = os.getpid()
    found: set[str] = set()

    def visit(hwnd: int, _lparam: int) -> int:
        if _user32.IsWindowVisible(hwnd) and _user32.GetWindowTextLengthW(hwnd) > 0:
            if _window_pid(hwnd) != own:
                name = _app_name(hwnd)
                if name:
                    found.add(name)
        return 1  # keep going

    _user32.EnumWindows(_ENUM_WINDOWS_PROC(visit), None)
    return sorted(found)


# ------------------------------------------------------------------ autostart

RUN_KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"
RUN_VALUE = "AutoTyper"


def autostart_command() -> str:
    """The command Windows should run at sign-in to start this copy hidden."""
    if getattr(sys, "frozen", False):  # the PyInstaller exe
        return f'"{sys.executable}" --hidden'
    pythonw = Path(sys.executable).with_name("pythonw.exe")
    python = pythonw if pythonw.exists() else Path(sys.executable)
    return f'"{python}" -m auto_typer --hidden'


def autostart_enabled(key: str = RUN_KEY) -> bool:
    """True if Windows is set to start Auto Typer at sign-in."""
    if not _IS_WINDOWS:
        return False
    import winreg

    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, key) as run:
            value, _ = winreg.QueryValueEx(run, RUN_VALUE)
            return bool(value)
    except OSError:
        return False


def set_autostart(enabled: bool, key: str = RUN_KEY) -> None:
    """Make Windows start (or stop starting) Auto Typer at sign-in.

    Re-registering while enabled refreshes the command, so a moved exe keeps
    working. Does nothing on other platforms.
    """
    if not _IS_WINDOWS:
        return
    import winreg

    with winreg.CreateKey(winreg.HKEY_CURRENT_USER, key) as run:
        if enabled:
            winreg.SetValueEx(run, RUN_VALUE, 0, winreg.REG_SZ, autostart_command())
        else:
            try:
                winreg.DeleteValue(run, RUN_VALUE)
            except FileNotFoundError:
                pass
