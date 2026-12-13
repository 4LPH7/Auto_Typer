"""CustomTkinter GUI for Auto Typer.

All Tk widget access happens on the main thread. Worker threads (typing
engine, hotkey listener) push events into a queue that a main-loop poll
drains, so Tk is never touched off-thread.
"""

from __future__ import annotations

import dataclasses
import math
import os
import queue
import sys
import threading
import time
import tkinter
import tkinter.filedialog
import webbrowser
from collections.abc import Callable
from concurrent.futures import Future
from concurrent.futures import TimeoutError as FutureTimeout
from pathlib import Path
from tkinter import messagebox
from typing import Any

import customtkinter as ctk
import segno

from . import _core, system, updater
from .background import SingleInstance, start_tray, write_icon
from .clipboard import ClipboardFilter, ClipboardWatcher
from .config import Settings, load_settings, save_settings, settings_path
from .devices import DeviceStore
from .hotkeys import HotkeyManager, canonical
from .keys import CapsMode, is_word_gap, keystrokes, pause_seconds, tokenize
from .remote import PROTOCOL_VERSION, RemoteError, RemoteServer, group_code, lan_ip, pair_uri
from .typer import TypingEngine

_PAD = 24  # outer horizontal padding
PAIRING_TTL_S = 600  # matches the Rust core's enrollment TTL
PAIRING_APPROVE_TIMEOUT_S = 120  # how long a pairing phone waits for the user's answer
PC_NAME_MAX = 40  # fits one mDNS label and the phone's list
PAIRING_TTL_S = 600  # matches the Rust core's enrollment TTL
PAIRING_APPROVE_TIMEOUT_S = 120  # the phone keeps waiting this long for an answer
_GAP = 16  # space between sections
_RESUME_COUNTDOWN_S = 3  # time to click back into the target after Resume
_ANY_APP = "Any app"  # the app-lock menu's "off" choice
# A kill hotkey must include one of these, so ordinary typing never trips it.
_KILL_SAFE_KEYS = frozenset({"ctrl", "alt", "cmd", *(f"f{i}" for i in range(1, 25))})
_TOAST_MS = 2500  # how long an in-window notice stays
_TOAST_LIFT = 92  # px above the window's bottom edge, clear of the action bar
_TRAY_TOAST_GAP_S = 3.0  # at most one tray notification this often

# Colour tokens as (light, dark) pairs. Surfaces are told apart by a step in
# lightness alone (no borders, no shadows). The one hue marks live data only:
# the progress bar and the status dot. Buttons stay neutral; the primary
# action is primary by inversion.
GROUND = ("#f9fafb", "#0c0d0f")
SURFACE = ("#ffffff", "#15171a")
RAISED = ("#eef0f2", "#24272b")
HOVER = ("#e3e6e9", "#2f3338")
SELECTED = ("#ffffff", "#3d4148")
TEXT = ("#111111", "#ffffff")
MUTED = ("#5f6368", "#b4b4b4")
FAINT = ("#6b6b6b", "#949494")
PRIMARY = ("#1d1f20", "#ffffff")
PRIMARY_HOVER = ("#3a3d40", "#dedede")
ON_PRIMARY = ("#ffffff", "#000000")
ACCENT = ("#4d7c0f", "#c6f24e")
WARNING = ("#a16207", "#e5a93b")
# The kill switch alone uses the danger colour, so it can't be mistaken for Stop.
DANGER = ("#b42318", "#f97066")
DANGER_HOVER = ("#912018", "#fda29b")
ON_DANGER = ("#ffffff", "#1a0402")

# Segoe UI is the native Windows face; elsewhere use CustomTkinter's default.
_FONT = "Segoe UI" if sys.platform == "win32" else None
_FONT_SEMIBOLD = "Segoe UI Semibold" if sys.platform == "win32" else None

# Each case option is labelled with its own effect.
_CASE_LABELS = {
    CapsMode.AS_IS: "As is",
    CapsMode.UPPERCASE: "UPPER",
    CapsMode.LOWERCASE: "lower",
    CapsMode.SENTENCE_CASE: "Sentence",
}


def _font(size: int, semibold: bool = False) -> ctk.CTkFont:
    if semibold and _FONT_SEMIBOLD:
        return ctk.CTkFont(_FONT_SEMIBOLD, size)
    return ctk.CTkFont(_FONT, size, "bold" if semibold else "normal")


def _duration(seconds: float) -> str:
    """Short human duration: ``0.4 s``, ``12 s``, ``3 min 5 s``."""
    if seconds < 10:
        return f"{seconds:.1f} s"
    if seconds < 60:
        return f"{seconds:.0f} s"
    minutes, secs = divmod(round(seconds), 60)
    return f"{minutes} min {secs} s" if secs else f"{minutes} min"


class AutoTyperApp:
    """Main application window and controller."""

    def __init__(self, instance: SingleInstance | None = None, *, start_hidden: bool = False) -> None:
        self.settings = load_settings()
        self.instance = instance  # this copy's claim; later launches ask it to show
        self.start_hidden = start_hidden  # begin in the tray (autostart at sign-in)
        self.tray: Any = None  # the pystray icon, once run() starts it
        self._told_about_tray = False
        self._focus_lost = False  # the focus guard paused the session
        self._waiting_for_app = False  # the app lock is holding keys until its app is in front
        self._events: queue.Queue[tuple[Callable[..., object], tuple[Any, ...]]] = queue.Queue()
        self._phase = "ready"  # ready | countdown | typing | done | stopped
        self._done = 0
        self._total = 0
        self._shown_running: bool | None = None
        self._stop_requested = False
        self.current_hotkey_type: str | None = None
        # Master switch and kill lock. These events are the truth for every
        # thread (hotkeys, server, tray, Tk); Settings mirrors them for saving.
        # The lock makes "check armed, then start" and "kill" atomic, so a kill
        # can never land between a start's check and the engine starting.
        self._armed = threading.Event()
        self._kill_lock = threading.Event()
        if self.settings.armed:
            self._armed.set()
        if self.settings.kill_lock:
            self._kill_lock.set()
        self._arm_lock = threading.Lock()
        # Clipboard Mode: the watcher reports copies, the filter keeps our own
        # writes (paste mode, phone) and repeats from bouncing back into the box.
        self.clipboard_filter = ClipboardFilter()
        self.clipboard_watcher = ClipboardWatcher(self._emit(self._on_copied))
        self._pending_clip: str | None = None  # copied mid-session, loaded when it ends
        self._toast_label: ctk.CTkLabel | None = None
        self._toast_timer: str | None = None
        self._tray_toast_at = 0.0

        self.engine = TypingEngine(
            clipboard=self._paste_to_clipboard,
            on_countdown=self._emit(self._on_countdown),
            on_progress=self._emit(self._on_progress),
            on_complete=self._emit(self._on_complete),
            on_focus_lost=self._emit(self._on_focus_lost),
            on_lock_wait=self._emit(self._on_lock_wait),
        )
        self.hotkeys = HotkeyManager(
            on_trigger=self._emit(self.start_typing),
            on_stop=self._emit(self.stop_typing),
            on_captured=self._emit(self._on_hotkey_captured),
        )
        self.hotkeys.set_hotkey(self.settings.start_hotkey)
        # Only the first manager handles Esc, so one press stops once.
        self.pause_hotkeys = HotkeyManager(
            on_trigger=self._emit(self.toggle_pause),
            on_captured=self._emit(self._on_hotkey_captured),
        )
        self.pause_hotkeys.set_hotkey(self.settings.pause_hotkey)
        self.stop_hotkeys = HotkeyManager(
            on_trigger=self._emit(self.stop_typing),
            on_captured=self._emit(self._on_hotkey_captured),
        )
        self.stop_hotkeys.set_hotkey(self.settings.stop_hotkey)
        # The kill hotkey acts straight from the keyboard hook's thread: no Tk
        # queue to wait behind (a modal dialog would stall it).
        self.kill_hotkeys = HotkeyManager(
            on_trigger=self._kill,
            on_captured=self._emit(self._on_hotkey_captured),
        )
        self.kill_hotkeys.set_hotkey(self.settings.kill_hotkey)
        self._hotkey_managers = {
            "start": self.hotkeys, "pause": self.pause_hotkeys, "stop": self.stop_hotkeys,
            "kill": self.kill_hotkeys,
        }
        self._countdown_left = 0
        self._runs = 1
        self._remote_status: dict[str, Any] = {}  # replaced whole, read by the server thread
        self.remote = RemoteServer(
            lambda: self._remote_status,
            lambda: self.settings,
            self._remote_command,
            kill=self._kill,
            approve=self._approve_phone,
            store=DeviceStore(),
            on_paired=self._emit(self._on_phone_paired),
        )
        self.remote.set_arming(self._armed.is_set(), self._kill_lock.is_set())
        self._phone_dialog: ctk.CTkToplevel | None = None
        self._phone_label = ""
        self._pairing_code = ""
        self._pairing_until = 0.0
        self._phones_shown_connected: list[str] | None = None
        self._update: updater.Release | None = None  # a newer release, once found

        self._build_ui()
        self._apply_settings_to_ui()
        self._update_status()
        self.app.protocol("WM_DELETE_WINDOW", self._close_window)
        self._poll_events()
        self._poll_timer()

    # --------------------------------------------------------------- setup

    def _build_ui(self) -> None:
        ctk.set_appearance_mode("dark" if self.settings.dark_mode else "light")

        self.app = ctk.CTk(fg_color=GROUND)
        self.app.title("Auto Typer")
        self.app.minsize(520, 660)
        self._place_window(560, 700)
        self._set_window_icon()

        self.font_title = _font(20, semibold=True)
        self.font_section = _font(16, semibold=True)
        self.font_body = _font(14)
        self.font_strong = _font(14, semibold=True)
        self.font_small = _font(12)

        self._build_header()
        self._build_action_bar()  # packed before the body so it is never cut off

        body = ctk.CTkFrame(self.app, fg_color="transparent")
        body.pack(fill="both", expand=True, padx=_PAD, pady=(0, _GAP))
        self._build_text_section(body)
        self._build_settings_section(body)

    def _set_window_icon(self) -> None:
        """Use the app icon in the title bar and taskbar instead of Tk's feather."""
        try:
            self.app.iconbitmap(str(write_icon(settings_path().parent / "AutoTyper.ico")))
        except Exception:  # noqa: BLE001 - a missing icon is not worth failing to start over
            pass

    def _place_window(self, width: int, height: int) -> None:
        """Size the window to fit the screen and centre it, nudged up so the
        action bar clears the taskbar. CTk scales the size but not the position."""
        scale = self.app.winfo_fpixels("1i") / 96
        height = min(height, int(self.app.winfo_screenheight() / scale) - 96)
        x = (self.app.winfo_screenwidth() - round(width * scale)) // 2
        y = max(0, (self.app.winfo_screenheight() - round((height + 80) * scale)) // 2)
        self.app.geometry(f"{width}x{height}+{x}+{y}")

    def _build_header(self) -> None:
        header = ctk.CTkFrame(self.app, fg_color="transparent")
        header.pack(fill="x", padx=_PAD, pady=(12, 10))
        ctk.CTkLabel(header, text="Auto Typer", font=self.font_title, text_color=TEXT).pack(
            side="left"
        )

        self.mode_toggle = self._small_toggle(header, ["Light", "Dark"], self._toggle_mode)
        self.mode_toggle.set("Dark" if self.settings.dark_mode else "Light")
        self.mode_toggle.pack(side="right")
        self.phone_button = ctk.CTkButton(
            header, text="Phone", command=self._open_phone_dialog, width=72, height=28,
            corner_radius=14, font=self.font_small, fg_color=RAISED, hover_color=HOVER,
            text_color=TEXT,
        )
        self.phone_button.pack(side="right", padx=(0, 8))
        # Shown only when a newer release exists (packed by _on_update_found).
        self.update_button = ctk.CTkButton(
            header, text="Update", command=self._install_update, width=72, height=28,
            corner_radius=14, font=self.font_small, fg_color=ACCENT, hover_color=ACCENT,
            text_color=GROUND,
        )
        # Master switch: Enabled arms every trigger, Standby disarms them all.
        self.arm_switch = ctk.CTkSwitch(
            header, text="", command=self._on_arm_switch, font=self.font_small,
            text_color=MUTED, fg_color=RAISED, progress_color=ACCENT,
            button_color=TEXT, button_hover_color=TEXT, switch_width=36, switch_height=18,
        )
        self.arm_switch.pack(side="right", padx=(0, 12))
        self._show_arming()

    def _small_toggle(
        self, parent: Any, values: list[str], command: Callable[[str], None]
    ) -> ctk.CTkSegmentedButton:
        return ctk.CTkSegmentedButton(
            parent, values=values, command=command,
            font=self.font_small, height=28, corner_radius=14, border_width=3,
            fg_color=RAISED, unselected_color=RAISED, unselected_hover_color=HOVER,
            selected_color=SELECTED, selected_hover_color=SELECTED, text_color=TEXT,
        )

    def _build_text_section(self, body: ctk.CTkFrame) -> None:
        self.text_input = ctk.CTkTextbox(
            body, height=150, font=self.font_body, wrap="word", corner_radius=16,
            fg_color=SURFACE, text_color=TEXT, border_width=1, border_color=SURFACE,
            border_spacing=10, scrollbar_button_color=RAISED, scrollbar_button_hover_color=HOVER,
        )
        self.text_input.pack(fill="both", expand=True)
        self._focus_ring(self.text_input, self.text_input, SURFACE)
        self.text_input.bind("<KeyRelease>", lambda _e: self._update_estimate())

        meta = ctk.CTkFrame(body, fg_color="transparent")
        meta.pack(fill="x", pady=(4, 0))
        self.estimate_label = ctk.CTkLabel(
            meta, text="", font=self.font_small, text_color=FAINT, anchor="w", height=28
        )
        self.estimate_label.pack(side="left", fill="x", expand=True)
        ctk.CTkButton(
            meta, text="Load file…", command=self._load_text_file, width=88, height=28,
            corner_radius=14, fg_color="transparent", hover_color=RAISED, text_color=MUTED,
            font=self.font_small,
        ).pack(side="right")

    def _build_settings_section(self, body: ctk.CTkFrame) -> None:
        self._section_title(body, "Settings", top=_GAP - 4)
        panel = ctk.CTkFrame(body, fg_color=SURFACE, corner_radius=20)
        panel.pack(fill="x")
        grid = ctk.CTkFrame(panel, fg_color="transparent")
        grid.pack(fill="x", padx=10, pady=10)
        grid.grid_columnconfigure((0, 1, 2, 3), weight=1, uniform="typing")

        self.speed_entry = self._number_field(grid, 0, "Key delay", "ms")
        self.delay_entry = self._number_field(grid, 1, "Word pause", "ms")
        self.loop_entry = self._number_field(grid, 2, "Repeat", "×")
        self.jitter_entry = self._number_field(grid, 3, "Jitter", "±%")

        case_cell = ctk.CTkFrame(grid, fg_color="transparent")
        case_cell.grid(row=1, column=0, columnspan=4, sticky="ew", padx=6, pady=6)
        ctk.CTkLabel(
            case_cell, text="Letter case", font=self.font_small, text_color=MUTED, anchor="w"
        ).pack(fill="x", pady=(0, 4))
        self.caps_mode = CapsMode.AS_IS
        self.caps_segmented = ctk.CTkSegmentedButton(
            case_cell, values=list(_CASE_LABELS.values()), command=self._on_caps_mode_changed,
            font=self.font_body, height=36, corner_radius=18, border_width=3,
            fg_color=RAISED, unselected_color=RAISED, unselected_hover_color=HOVER,
            selected_color=SELECTED, selected_hover_color=SELECTED, text_color=TEXT,
        )
        self.caps_segmented.pack(fill="x")

        hotkeys = ctk.CTkFrame(grid, fg_color="transparent")
        hotkeys.grid(row=2, column=0, columnspan=4, sticky="ew")
        hotkeys.grid_columnconfigure((0, 1, 2, 3), weight=1, uniform="hotkeys")
        self.hotkey_buttons: dict[str, ctk.CTkButton] = {}
        kinds = (
            ("start", "Start hotkey"), ("pause", "Pause hotkey"), ("stop", "Stop hotkey"),
            ("kill", "Kill hotkey"),
        )
        for col, (kind, label) in enumerate(kinds):
            cell = ctk.CTkFrame(hotkeys, fg_color="transparent")
            cell.grid(row=0, column=col, sticky="ew", padx=6, pady=6)
            ctk.CTkLabel(cell, text=label, font=self.font_small, text_color=MUTED, anchor="w").pack(
                fill="x", pady=(0, 4)
            )
            # A keycap: shows the combination; click it, then press new keys.
            button = ctk.CTkButton(
                cell, text="", height=36, corner_radius=10, font=self.font_strong,
                fg_color=RAISED, hover_color=HOVER, text_color=TEXT,
                border_width=1, border_color=RAISED,
                command=lambda k=kind: self._register_hotkey(k),
            )
            button.pack(fill="x")
            self.hotkey_buttons[kind] = button

        options = ctk.CTkFrame(grid, fg_color="transparent")
        options.grid(row=3, column=0, columnspan=4, sticky="ew", padx=6, pady=(2, 6))
        self.paste_switch = self._switch(options, "Paste instead of typing")
        self.paste_switch.pack(side="left", fill="x", expand=True)
        self.focus_switch = self._switch(options, "Pause if the window changes")
        self.focus_switch.pack(side="left", fill="x", expand=True)

        self.start_delay_entry = self._number_field(grid, 0, "Start delay", "s", row=4)
        delay_cell = ctk.CTkFrame(grid, fg_color="transparent")
        delay_cell.grid(row=4, column=1, columnspan=3, sticky="sew", padx=6, pady=(6, 12))
        self.start_delay_switch = self._switch(delay_cell, "Count down before typing")
        self.start_delay_switch.pack(side="left")
        self.clipboard_switch = self._switch(delay_cell, "Load copied text")
        self.clipboard_switch.configure(command=self._toggle_clipboard_mode)
        self.clipboard_switch.pack(side="left", padx=(16, 0))

        lock_cell = ctk.CTkFrame(grid, fg_color="transparent")
        lock_cell.grid(row=5, column=0, columnspan=4, sticky="ew", padx=6, pady=(0, 6))
        ctk.CTkLabel(
            lock_cell, text="Lock typing to one app", font=self.font_small, text_color=MUTED,
            anchor="w",
        ).pack(fill="x", pady=(0, 4))
        lock_row = ctk.CTkFrame(lock_cell, fg_color="transparent")
        lock_row.pack(fill="x")
        # Editable on purpose: type an app that isn't open yet, e.g. notepad.exe.
        self.lock_menu = ctk.CTkComboBox(
            lock_row, values=[_ANY_APP], command=lambda _v: self._update_estimate(),
            height=36, corner_radius=18, border_width=0, font=self.font_body,
            dropdown_font=self.font_body, fg_color=RAISED, button_color=RAISED,
            button_hover_color=HOVER, text_color=TEXT, dropdown_fg_color=SURFACE,
            dropdown_hover_color=HOVER, dropdown_text_color=TEXT,
        )
        self.lock_menu.pack(side="left", fill="x", expand=True)
        ctk.CTkButton(
            lock_row, text="Refresh", command=self._refresh_apps, width=72, height=36,
            corner_radius=18, fg_color=RAISED, hover_color=HOVER, text_color=TEXT,
            font=self.font_small,
        ).pack(side="left", padx=(8, 0))
        ctk.CTkLabel(
            lock_cell,
            text="Keys go only to that app. If you switch away, typing waits and carries on "
                 "by itself when it is in front again.",
            font=self.font_small, text_color=FAINT, anchor="w", justify="left", wraplength=560,
        ).pack(fill="x", pady=(4, 0))

    def _refresh_apps(self) -> None:
        """List the apps that have a window open now, keeping the current choice."""
        current = self.lock_menu.get().strip()
        apps = system.open_apps()
        if current and current != _ANY_APP and current.lower() not in apps:
            apps.insert(0, current.lower())
        self.lock_menu.configure(values=[_ANY_APP, *apps])

    def _set_lock_app(self, name: str) -> None:
        self.lock_menu.set(name or _ANY_APP)
        self._refresh_apps()

    def _switch(self, parent: Any, text: str) -> ctk.CTkSwitch:
        return ctk.CTkSwitch(
            parent, text=text, command=self._update_estimate, font=self.font_small,
            text_color=MUTED, fg_color=RAISED, progress_color=ACCENT,
            button_color=TEXT, button_hover_color=TEXT, switch_width=36, switch_height=18,
        )

    def _build_action_bar(self) -> None:
        bar = ctk.CTkFrame(self.app, fg_color=SURFACE, corner_radius=0)
        bar.pack(side="bottom", fill="x")

        self.progress_bar = ctk.CTkProgressBar(
            bar, height=4, corner_radius=0, border_width=0, fg_color=RAISED, progress_color=ACCENT
        )
        self.progress_bar.set(0)
        self.progress_bar.pack(fill="x")

        row = ctk.CTkFrame(bar, fg_color="transparent")
        row.pack(fill="x", padx=_PAD, pady=14)

        status = ctk.CTkFrame(row, fg_color="transparent")
        status.pack(side="left", fill="x", expand=True)
        line = ctk.CTkFrame(status, fg_color="transparent")
        line.pack(fill="x")
        self.status_dot = ctk.CTkLabel(line, text="●", font=self.font_small, width=14, anchor="w")
        self.status_dot.pack(side="left")
        self.status_label = ctk.CTkLabel(line, text="", font=self.font_strong, text_color=TEXT, height=20)
        self.status_label.pack(side="left", padx=(2, 0))
        self.detail_label = ctk.CTkLabel(
            status, text="", font=self.font_small, text_color=MUTED, anchor="w", height=18
        )
        self.detail_label.pack(fill="x")

        self.start_button = ctk.CTkButton(
            row, text="Start typing", command=self.start_typing, width=132, height=36,
            corner_radius=18, font=self.font_strong,
            fg_color=PRIMARY, hover_color=PRIMARY_HOVER, text_color=ON_PRIMARY,
        )
        secondary = dict(
            width=96, height=36, corner_radius=18, font=self.font_strong,
            fg_color=RAISED, hover_color=HOVER, text_color=TEXT,
        )
        self.stop_button = ctk.CTkButton(row, text="Stop", command=self.stop_typing, **secondary)
        self.pause_button = ctk.CTkButton(row, text="Pause", command=self.toggle_pause, **secondary)
        # Always visible and rightmost; packed first so the swapping buttons sit to its left.
        self.kill_button = ctk.CTkButton(
            row, text="Kill", command=self._kill, width=72, height=36, corner_radius=18,
            font=self.font_strong, fg_color=DANGER, hover_color=DANGER_HOVER, text_color=ON_DANGER,
        )
        self.kill_button.pack(side="right", padx=(8, 0))

    # ------------------------------------------------------------- helpers

    def _section_title(self, parent: ctk.CTkFrame, title: str, top: int = 0) -> ctk.CTkFrame:
        """A heading row; returned so a small control can sit at its right."""
        row = ctk.CTkFrame(parent, fg_color="transparent")
        row.pack(fill="x", pady=(top, 8))
        ctk.CTkLabel(row, text=title, font=self.font_section, text_color=TEXT, height=28).pack(
            side="left"
        )
        return row

    def _number_field(
        self, grid: ctk.CTkFrame, col: int, label: str, unit: str, row: int = 0
    ) -> ctk.CTkEntry:
        """Label above a pill-shaped field with its unit inside, on the right."""
        cell = ctk.CTkFrame(grid, fg_color="transparent")
        cell.grid(row=row, column=col, sticky="ew", padx=6, pady=6)
        ctk.CTkLabel(cell, text=label, font=self.font_small, text_color=MUTED, anchor="w").pack(
            fill="x", pady=(0, 4)
        )
        box = ctk.CTkFrame(
            cell, width=80, height=36, corner_radius=18, fg_color=RAISED,
            border_width=1, border_color=RAISED,
        )
        box.pack(fill="x")
        box.pack_propagate(False)
        entry = ctk.CTkEntry(
            box, width=40, height=30, border_width=0, corner_radius=0,
            fg_color=RAISED, text_color=TEXT, font=self.font_body,
        )
        entry.pack(side="left", fill="x", expand=True, padx=(14, 0))
        ctk.CTkLabel(box, text=unit, font=self.font_small, text_color=FAINT).pack(
            side="right", padx=(2, 14)
        )
        self._focus_ring(entry, box, RAISED)
        entry.bind("<KeyRelease>", lambda _e: self._update_estimate())
        return entry

    @staticmethod
    def _focus_ring(widget: Any, frame: Any, rest: tuple[str, str]) -> None:
        """Show keyboard focus as a border in the text colour."""
        widget.bind("<FocusIn>", lambda _e: frame.configure(border_color=TEXT))
        widget.bind("<FocusOut>", lambda _e: frame.configure(border_color=rest))

    def _show_hotkey(self, kind: str) -> None:
        names = getattr(self.settings, f"{kind}_hotkey")
        self.hotkey_buttons[kind].configure(
            text=HotkeyManager.format_names(names) if names else "Not set",
            text_color=TEXT if names else FAINT,
            border_color=RAISED,
        )

    def _set_fields(self, settings: Settings) -> None:
        """Show *settings* in the typing fields, replacing what they held."""
        for entry, value in (
            (self.speed_entry, settings.speed_ms),
            (self.delay_entry, settings.delay_ms),
            (self.loop_entry, settings.loop_count),
            (self.jitter_entry, settings.human_jitter_pct),
        ):
            entry.delete(0, "end")
            entry.insert(0, str(value))
        self.caps_mode = settings.caps_mode
        self.caps_segmented.set(_CASE_LABELS[self.caps_mode])
        self.start_delay_entry.delete(0, "end")
        self.start_delay_entry.insert(0, f"{settings.start_delay_ms / 1000:g}")
        for switch, on in ((self.paste_switch, settings.paste_mode),
                           (self.focus_switch, settings.focus_guard),
                           (self.start_delay_switch, settings.start_delay_enabled)):
            switch.select() if on else switch.deselect()
        # Never armed / kill_lock: only _set_armed and _kill change those.

    def _apply_settings_to_ui(self) -> None:
        self._set_fields(self.settings)
        # Clipboard Mode is the desktop's own choice: not in _set_fields, which
        # also shows the phone's settings.
        if self.settings.clipboard_mode:
            self.clipboard_switch.select()
        else:
            self.clipboard_switch.deselect()
        self._set_lock_app(self.settings.lock_app)  # also desktop-only, like clipboard mode
        for kind in self.hotkey_buttons:
            self._show_hotkey(kind)
        self._update_estimate()

    def _update_estimate(self) -> None:
        """Show what the settings produce for the current text."""
        text = self.text_input.get("1.0", "end").strip()
        if not text:
            self.estimate_label.configure(
                text="Type or paste text. {Enter}, {Ctrl+S} and {Sleep 500} press keys and wait."
            )
            return
        settings = self._collect_settings()
        tokens = tokenize(text)
        presses = keystrokes(tokens)
        if settings.paste_mode:
            per_run = 0.5 + pause_seconds(tokens)  # one Ctrl+V, give or take
        else:
            gaps = sum(map(is_word_gap, tokens))
            per_run = (presses * settings.speed_ms + gaps * settings.delay_ms) / 1000
            per_run += pause_seconds(tokens)
        words = len(text.split())
        if settings.loop_count == 0:
            time = f"about {_duration(per_run)} a run, repeats until stopped"
        elif settings.loop_count > 1:
            time = f"about {_duration(per_run * settings.loop_count)} for {settings.loop_count} runs"
        else:
            time = f"about {_duration(per_run)}"
        how = "pasted" if settings.paste_mode else f"{presses} keystrokes"
        self.estimate_label.configure(text=f"{words} word{'s' * (words != 1)}  ·  {how}  ·  {time}")

    # ------------------------------------------------- cross-thread plumbing

    def _emit(self, fn: Callable[..., object]) -> Callable[..., None]:
        """Wrap a worker-thread callback so it is executed on the main loop."""

        def wrapper(*args: Any) -> None:
            self._events.put((fn, args))

        return wrapper

    def _poll_events(self) -> None:
        while True:
            try:
                fn, args = self._events.get_nowait()
            except queue.Empty:
                break
            fn(*args)
        self.app.after(50, self._poll_events)

    def _poll_timer(self) -> None:
        self._update_status()
        self.app.after(200, self._poll_timer)

    def _update_status(self) -> None:
        running = self.engine.running
        phase = "paused" if running and self.engine.paused else self._phase
        if running and phase == "typing" and self._waiting_for_app:
            phase = "waiting"
        if not running and phase in ("ready", "done", "stopped") and not self._armed.is_set():
            phase = "standby"
        delay_s = self.settings.start_delay_ms / 1000 if self.settings.start_delay_enabled else 0
        progress = f"{self._done} of {self._total} keystrokes"
        elapsed = _duration(self.engine.elapsed)
        if phase == "done" and self._runs > 1:
            finished = f"{self._runs} runs in {elapsed}"
        else:
            finished = f"{self._total} keystrokes in {elapsed}"
        title, detail, colour = {
            "ready": (
                "Ready",
                f"Types into the active window after a {delay_s:g} s countdown"
                if delay_s else "Types into the active window as soon as you start",
                FAINT,
            ),
            "standby": (
                "Standby",
                "Kill switch used. Switch Enabled on to type again"
                if self._kill_lock.is_set()
                else "Hotkeys, the phone and Start are off until you switch Enabled on",
                DANGER if self._kill_lock.is_set() else WARNING,
            ),
            "killed": (
                "Killed",
                "Typing stopped. Auto Typer is on Standby until you switch Enabled on",
                DANGER,
            ),
            "empty": ("Nothing to type", "Add some text above first", WARNING),
            "countdown": (
                f"Starting in {self._countdown_left}…",
                "Click into the window you want to type in",
                WARNING,
            ),
            "typing": ("Typing", f"{progress}  ·  {elapsed}  ·  Esc stops", ACCENT),
            "waiting": (
                "Waiting for your app",
                f"Typing carries on by itself when {self.settings.lock_app or 'the app'} "
                f"is in front  ·  {progress}  ·  Esc stops",
                WARNING,
            ),
            "paused": (
                "Paused",
                "The active window changed  ·  Resume types into the window that's active now"
                if self._focus_lost else f"{progress}  ·  {elapsed}  ·  Esc stops",
                WARNING,
            ),
            "done": ("Done", finished, ACCENT),
            "stopped": ("Stopped", f"{progress}  ·  {elapsed}", FAINT),
        }[phase]
        self.status_label.configure(text=title)
        self.status_dot.configure(text_color=colour)
        self.detail_label.configure(text=detail)
        self.pause_button.configure(text="Resume" if self.engine.paused else "Pause")

        if running != self._shown_running:  # swap Start for Pause + Stop
            self._shown_running = running
            for button in (self.start_button, self.stop_button, self.pause_button):
                button.pack_forget()
            if running:
                self.stop_button.pack(side="right")
                self.pause_button.pack(side="right", padx=(0, 8))
            else:
                self.start_button.pack(side="right")

        settings = self._collect_settings()
        status = {
            "version": PROTOCOL_VERSION,
            "phase": phase,
            "title": title,
            "detail": detail,
            "done": self._done,
            "total": self._total,
            "elapsed_s": round(self.engine.elapsed, 1),
            "armed": self._armed.is_set(),
            "kill_lock": self._kill_lock.is_set(),
            "settings": {
                "speed_ms": settings.speed_ms,
                "delay_ms": settings.delay_ms,
                "loop_count": settings.loop_count,
                "human_jitter_pct": settings.human_jitter_pct,
                "caps_mode": settings.caps_mode.value,
                "paste_mode": settings.paste_mode,
                "focus_guard": settings.focus_guard,
                "start_delay_ms": settings.start_delay_ms,
                "start_delay_enabled": settings.start_delay_enabled,
            },
        }
        if status != self._remote_status:
            self._remote_status = status  # replaced whole: the server thread reads it
            if self.remote.running:
                self.remote.publish(status)
        self._update_phone_button()

    # -------------------------------------------------------------- actions

    def _register_hotkey(self, hotkey_type: str) -> None:
        self.current_hotkey_type = hotkey_type
        self._hotkey_managers[hotkey_type].begin_capture()
        self.hotkey_buttons[hotkey_type].configure(
            text="Press keys…", text_color=MUTED, border_color=TEXT
        )

    def _on_hotkey_captured(self, names: list[str]) -> None:
        kind = self.current_hotkey_type
        if kind is None:
            return
        self.current_hotkey_type = None
        problem = self._hotkey_problem(kind, names)
        if problem:
            # Keep the old combination: a bad one could disable the kill switch,
            # or make every Start press kill.
            self._hotkey_managers[kind].set_hotkey(getattr(self.settings, f"{kind}_hotkey"))
            self._show_hotkey(kind)
            self.detail_label.configure(text=problem)
            return
        setattr(self.settings, f"{kind}_hotkey", names)
        self._hotkey_managers[kind].set_hotkey(names)
        self._show_hotkey(kind)
        save_settings(self.settings)  # now, not only at quit: a killed process loses it

    def _hotkey_problem(self, kind: str, names: list[str]) -> str | None:
        """Why *names* can't be the *kind* hotkey, or None if it can."""
        combo = canonical(names)
        for other, manager in self._hotkey_managers.items():
            if other != kind and combo and combo == canonical(manager.hotkey_names()):
                label = HotkeyManager.format_names(names)
                return f"{label} is already the {other} hotkey; pick another combination"
        if kind == "kill" and not (combo & _KILL_SAFE_KEYS):
            # A bare letter or symbol would kill whenever the user types it.
            return "The kill hotkey needs Ctrl, Alt, Win or a function key"
        return None

    def _on_caps_mode_changed(self, value: str) -> None:
        self.caps_mode = next(mode for mode, label in _CASE_LABELS.items() if label == value)

    def _load_text_file(self) -> None:
        path = tkinter.filedialog.askopenfilename(
            title="Load text to type",
            filetypes=[("Text files", "*.txt"), ("All files", "*.*")],
        )
        if not path:
            return
        try:
            with open(path, encoding="utf-8", errors="replace") as file:
                content = file.read()
        except OSError as exc:
            messagebox.showerror("Load Failed", str(exc))
            return
        self.text_input.delete("1.0", "end")
        self.text_input.insert("1.0", content)
        self._update_estimate()

    def _collect_settings(self) -> Settings:
        def int_or(entry: ctk.CTkEntry, default: int) -> int:
            try:
                return int(entry.get())
            except ValueError:
                return default

        def ms_or(entry: ctk.CTkEntry, default: int) -> int:
            """Seconds as typed (``1.5`` or ``1,5``), in milliseconds."""
            try:
                seconds = float(entry.get().replace(",", "."))
            except ValueError:
                return default
            return round(seconds * 1000) if math.isfinite(seconds) else default

        self.settings.speed_ms = int_or(self.speed_entry, self.settings.speed_ms)
        self.settings.delay_ms = int_or(self.delay_entry, self.settings.delay_ms)
        self.settings.loop_count = int_or(self.loop_entry, self.settings.loop_count)
        self.settings.human_jitter_pct = int_or(self.jitter_entry, self.settings.human_jitter_pct)
        self.settings.caps_mode = self.caps_mode
        self.settings.paste_mode = bool(self.paste_switch.get())
        self.settings.focus_guard = bool(self.focus_switch.get())
        self.settings.start_delay_ms = ms_or(self.start_delay_entry, self.settings.start_delay_ms)
        self.settings.start_delay_enabled = bool(self.start_delay_switch.get())
        choice = self.lock_menu.get().strip()
        self.settings.lock_app = "" if choice in ("", _ANY_APP) else choice.lower()
        return self.settings.validated()

    def start_typing(self) -> str:
        """Start typing the text box. Returns ``"started"``, ``"empty"``,
        ``"running"`` (a session is already on) or a refusal code."""
        text = self.text_input.get("1.0", "end").strip()
        if not text:
            self._phase = "empty"
            self.text_input.focus_set()
            self._update_status()
            return "empty"
        settings = self._collect_settings()
        # Only the check and the start are under the lock: the kill hotkey waits
        # on it inside the keyboard hook, so nothing slow (no UI) goes in here.
        with self._arm_lock:
            result = self._refusal("start")
            if result is None:
                self._stop_requested = False  # before a kill can set it for this session
                result = "started" if self.engine.start(text, settings) else "running"
        if result == "started":
            delay_ms = settings.start_delay_ms if settings.start_delay_enabled else 0
            self._phase = "countdown" if delay_ms else "typing"
            self._countdown_left = math.ceil(delay_ms / 1000)
            self._done, self._total = 0, keystrokes(tokenize(text))
            self._focus_lost = False
            self._waiting_for_app = False
            self.progress_bar.set(0)
        elif result != "running":
            self._phase = "standby"
        self._update_status()
        return result

    def stop_typing(self) -> None:
        if self.engine.running:
            self._stop_requested = True
        self.engine.stop()

    def toggle_pause(self) -> None:
        if self.engine.paused:
            self.resume_typing()
        else:
            self.engine.pause()

    def resume_typing(self) -> None:
        if self._refusal("resume") is not None:
            return  # on Standby nothing continues typing
        self._focus_lost = False
        # Clicking Resume makes Auto Typer the active window. Count down first,
        # so typing goes back into the target instead of into Auto Typer itself.
        self.engine.resume(_RESUME_COUNTDOWN_S if system.foreground_is_ours() else 0)
        self._update_status()

    # ------------------------------------------- master switch and kill switch

    def _refusal(self, action: str, source: str = "desktop") -> str | None:
        """Why *action* may not run now (``standby`` / ``rearm_at_pc``), or None."""
        return _core.arming_check(action, self._armed.is_set(), self._kill_lock.is_set(), source)

    def _kill(self) -> None:
        """Kill switch: stop typing at once, release held keys, go to Standby.

        Safe from any thread and never blocks (it runs inside the global hotkey
        callback): the UI catches up through the event queue.
        """
        with self._arm_lock:
            self._armed.clear()
            self._kill_lock.set()
            self._stop_requested = True
            self.engine.kill()
            # Inside the lock, so racing arm/kill calls mirror in the same order.
            self.remote.set_arming(False, True)
        self._save_arming_now()
        self._events.put((self._on_arming_changed, ("Kill switch: typing stopped. "
                                                     "Auto Typer is on Standby.",)))

    def _save_arming_now(self) -> None:
        """Persist the switch at once, off this thread: the Tk-side save can wait
        behind a modal dialog, and a kill must survive the process ending."""
        snapshot = dataclasses.replace(
            self.settings, armed=self._armed.is_set(), kill_lock=self._kill_lock.is_set()
        )
        threading.Thread(
            target=save_settings, args=(snapshot,), daemon=True, name="save-arming"
        ).start()

    def _set_armed(self, on: bool, source: str = "desktop") -> str | None:
        """Turn the master switch on or off. Returns the refusal code, if any.

        Switching off also stops a session in progress: Standby means nothing
        types. Only the desktop clears a kill (phone arming is refused then).
        """
        with self._arm_lock:
            refusal = self._refusal("arm" if on else "disarm", source)
            if refusal is not None:
                return refusal
            if on:
                self._armed.set()
                if source == "desktop":
                    self._kill_lock.clear()
            else:
                self._armed.clear()
                if self.engine.running:
                    self._stop_requested = True
                self.engine.stop()
            self.remote.set_arming(self._armed.is_set(), self._kill_lock.is_set())
        self._save_arming_now()
        self._events.put((self._on_arming_changed, ("",)))
        return None

    def _on_arm_switch(self) -> None:
        self._set_armed(bool(self.arm_switch.get()))

    def _toggle_armed(self) -> None:
        """Tray "Enabled": the desktop, so it also clears a kill."""
        self._set_armed(not self._armed.is_set())

    def _on_arming_changed(self, message: str) -> None:
        """Tk side of an arm, disarm or kill: show it and save it."""
        self.settings.armed = self._armed.is_set()
        self.settings.kill_lock = self._kill_lock.is_set()
        save_settings(self.settings)
        if self.settings.armed and self._phase in ("killed", "standby"):
            self._phase = "ready"
        self._show_arming()
        if self.tray is not None:
            self.tray.update_menu()
        if message:
            self._toast(message)
        self._sync_clipboard_watcher()
        self._update_status()

    def _show_arming(self) -> None:
        armed = self._armed.is_set()
        self.arm_switch.select() if armed else self.arm_switch.deselect()
        if armed:
            self.arm_switch.configure(text="Enabled", text_color=MUTED)
        elif self._kill_lock.is_set():
            self.arm_switch.configure(text="Standby · killed", text_color=DANGER)
        else:
            self.arm_switch.configure(text="Standby", text_color=WARNING)

    def _toast(self, message: str, *, throttle: bool = False) -> None:
        """A short, non-blocking notice: over the window while it's visible, a
        tray notification while it's hidden or minimized. Repeats replace each
        other. *throttle* rate-limits tray notices (clipboard copies); safety
        notices such as the kill switch always show."""
        if self.app.state() not in ("normal", "zoomed"):
            now = time.monotonic()
            if self.tray is None or (throttle and now - self._tray_toast_at < _TRAY_TOAST_GAP_S):
                return
            if throttle:
                self._tray_toast_at = now
            self.tray.notify(message, "Auto Typer")
            return
        if self._toast_label is None:
            self._toast_label = ctk.CTkLabel(
                self.app, text="", font=self.font_small, corner_radius=14, height=30,
                fg_color=PRIMARY, text_color=ON_PRIMARY, padx=14,
            )
        self._toast_label.configure(text=message)
        self._toast_label.place(relx=0.5, rely=1.0, y=-_TOAST_LIFT, anchor="s")
        self._toast_label.lift()
        if self._toast_timer is not None:
            self.app.after_cancel(self._toast_timer)
        self._toast_timer = self.app.after(_TOAST_MS, self._hide_toast)

    def _hide_toast(self) -> None:
        self._toast_timer = None
        if self._toast_label is not None:
            self._toast_label.place_forget()

    # ------------------------------------------------------- clipboard mode

    def _paste_to_clipboard(self, text: str) -> None:
        """Paste mode's clipboard write (engine thread): marked private and
        noted as our own first, so Clipboard Mode never loads it back."""
        self.clipboard_filter.note_own_write(text)
        system.copy_text(text, private=True)

    def _toggle_clipboard_mode(self) -> None:
        self.settings.clipboard_mode = not self.settings.clipboard_mode
        if self.settings.clipboard_mode:
            self.clipboard_switch.select()
        else:
            self.clipboard_switch.deselect()
        save_settings(self.settings)
        if self.tray is not None:
            self.tray.update_menu()
        self._sync_clipboard_watcher()

    def _sync_clipboard_watcher(self) -> None:
        """Watch the clipboard only while Clipboard Mode is on and Auto Typer is armed."""
        if self.settings.clipboard_mode and self._armed.is_set():
            self.clipboard_watcher.start()
        else:
            self.clipboard_watcher.stop()
            self._pending_clip = None

    def _on_copied(self, text: str) -> None:
        """Tk thread: something new was copied."""
        if not self.settings.clipboard_mode or self._refusal("capture") is not None:
            return
        current = self.text_input.get("1.0", "end")
        verdict = self.clipboard_filter.verdict(text, current=current)
        if verdict == "too_long":
            self._toast("Copied text is over 256 KB, too long for Clipboard Mode", throttle=True)
        elif verdict == "load":
            if self.engine.running:
                self._pending_clip = text  # never swap the text mid-session
            else:
                self._load_clip(text)

    def _load_clip(self, text: str) -> None:
        self.text_input.delete("1.0", "end")
        self.text_input.insert("1.0", text)
        self._update_estimate()
        self._toast("Copied text loaded into Auto Typer", throttle=True)

    def _toggle_mode(self, value: str) -> None:
        self.settings.dark_mode = value == "Dark"
        ctk.set_appearance_mode(value.lower())

    # -------------------------------------------------------- engine events

    def _on_countdown(self, remaining: int) -> None:
        self._phase, self._countdown_left = "countdown", remaining
        self._update_status()

    def _on_progress(self, done: int, total: int) -> None:
        self._phase, self._done, self._total = "typing", done, total
        self.progress_bar.set(done / total if total else 0.0)

    def _on_lock_wait(self, waiting: bool) -> None:
        """The app lock started or stopped holding keys back."""
        self._waiting_for_app = waiting
        self._update_status()

    def _on_focus_lost(self) -> None:
        """The focus guard paused typing because another window took focus."""
        self._focus_lost = True
        self._update_status()
        if self.tray is not None and self.app.state() == "withdrawn":
            self.tray.notify(
                "Typing paused: the active window changed. Press your Pause hotkey "
                "or open Auto Typer to resume.",
                "Auto Typer",
            )

    def _on_complete(self, elapsed: float, iterations: int) -> None:
        if self._pending_clip is not None:
            clip, self._pending_clip = self._pending_clip, None
            # A kill or disarm may have ended this session before its own event
            # arrived here: re-check instead of trusting the pending clip.
            if self.settings.clipboard_mode and self._refusal("capture") is None:
                self._load_clip(clip)
        if self.engine.killed:
            self._phase = "killed"
        else:
            self._phase = "stopped" if self._stop_requested else "done"
        self._runs = iterations
        if not self._stop_requested:
            self.progress_bar.set(1)
        self._update_status()

    # --------------------------------------------------------- phone remote

    def _remote_command(self, name: str, args: dict[str, Any]) -> dict[str, Any]:
        """Called on a server thread: run the command on the Tk thread and wait.

        Arm acts here at once instead: it must not queue behind the Tk thread (a
        modal dialog would hold it for the 5 s timeout). Kill never comes here: the
        server calls ``_kill`` directly.
        """
        if name == "arm":
            refusal = self._set_armed(bool(args.get("armed")), source="phone")
            if refusal == "rearm_at_pc":
                raise RemoteError(403, "after a kill, re-arm Auto Typer at the PC")
            return {"ok": True}
        result: Future[dict[str, Any]] = Future()

        def run() -> None:
            try:
                result.set_result(self._run_remote_command(name, args))
            except Exception as exc:  # re-raised on the server thread
                result.set_exception(exc)

        self._events.put((run, ()))
        return result.result(timeout=5)

    def _run_remote_command(self, name: str, args: dict[str, Any]) -> dict[str, Any]:
        running = self.engine.running
        typing_request = name in ("start", "resume") or (
            name == "clipboard" and args["mode"] == "type"
        )
        if typing_request and self._refusal("resume" if name == "resume" else "start", "phone"):
            raise RemoteError(423, "Auto Typer is on standby; switch it on first")
        if name == "start":
            if running:  # before touching the settings
                raise RemoteError(409, "already typing")
            self._set_fields(args["settings"])
            self._type_from_phone(args["text"])
        elif name == "clipboard":
            self._clip_from_phone(args["text"], args["mode"])
        elif name == "pause" and running:
            self.engine.pause()
        elif name == "resume" and running:
            self.resume_typing()
        elif name == "stop":
            self.stop_typing()
        self._update_status()
        return {"ok": True}

    def _put_text(self, text: str) -> None:
        if self.engine.running:  # never swap the text mid-session
            raise RemoteError(409, "already typing")
        self.text_input.delete("1.0", "end")
        self.text_input.insert("1.0", text)
        self._update_estimate()

    def _type_from_phone(self, text: str) -> None:
        self._put_text(text)
        # Report what really happened: an error keeps the phone's request id
        # unrecorded, so its retry is typed once Auto Typer is on again.
        outcome = self.start_typing()
        if outcome == "running":
            raise RemoteError(409, "already typing")
        if outcome != "started":
            raise RemoteError(423, "Auto Typer is on standby; switch it on first")

    def _clip_from_phone(self, text: str, mode: str) -> None:
        """The phone's clipboard: onto this PC's clipboard, into the text box, or typed."""
        if mode == "clipboard":
            # Noted as our own first so Clipboard Mode doesn't load it back; private so
            # clipboard history and cloud sync leave it alone, as with paste mode.
            self.clipboard_filter.note_own_write(text)
            try:
                system.copy_text(text, private=True)
            except OSError as exc:
                raise RemoteError(503, "the PC clipboard is busy, try again") from exc
            self._toast("Your phone's clipboard is on this PC's clipboard", throttle=True)
        elif mode == "load":
            self._put_text(text)
            self._toast("Text from your phone loaded into Auto Typer", throttle=True)
        else:
            self._type_from_phone(text)

    def _update_phone_button(self) -> None:
        connected = self.remote.connected() if self.remote.running else []
        if not self.remote.running:
            label = "Phone"
        elif connected:
            label = "Phone · connected"
        else:
            label = "Phone · on"
        if label != self._phone_label:
            self._phone_label = label
            self.phone_button.configure(text=label)
        if self._pairing_code and time.monotonic() > self._pairing_until:
            self._end_pairing()
        if self._phone_dialog is not None and self._phone_dialog.winfo_exists():
            if connected != self._phones_shown_connected:
                self._show_phones()

    def _open_phone_dialog(self) -> None:
        if self._phone_dialog is not None and self._phone_dialog.winfo_exists():
            self._phone_dialog.focus()
            return
        dialog = ctk.CTkToplevel(self.app, fg_color=GROUND)
        dialog.title("Connect a phone")
        dialog.resizable(False, False)
        dialog.transient(self.app)
        dialog.protocol("WM_DELETE_WINDOW", self._close_phone_dialog)
        self._phone_dialog = dialog

        body = ctk.CTkFrame(dialog, fg_color="transparent")
        body.pack(padx=_PAD, pady=_PAD)
        row = ctk.CTkFrame(body, fg_color="transparent")
        row.pack(fill="x")
        ctk.CTkLabel(row, text="Phone remote", font=self.font_section, text_color=TEXT).pack(
            side="left"
        )
        self.remote_toggle = self._small_toggle(row, ["Off", "On"], self._toggle_remote)
        self.remote_toggle.set("On" if self.remote.running else "Off")
        self.remote_toggle.pack(side="right", padx=(24, 0))

        name_row = ctk.CTkFrame(body, fg_color="transparent")
        name_row.pack(fill="x", pady=(12, 0))
        ctk.CTkLabel(name_row, text="PC name", font=self.font_small, text_color=MUTED).pack(
            side="left"
        )
        self.pc_name_entry = ctk.CTkEntry(
            name_row, width=200, height=30, corner_radius=10, border_width=1,
            fg_color=RAISED, border_color=RAISED, text_color=TEXT, font=self.font_body,
        )
        self.pc_name_entry.insert(0, self.settings.pc_name)
        self.pc_name_entry.pack(side="right")
        self.pc_name_entry.bind("<FocusOut>", lambda _e: self._save_pc_name())
        self.pc_name_entry.bind("<Return>", lambda _e: self._save_pc_name())

        self.pair_button = ctk.CTkButton(
            body, text="Pair a new phone", command=self._begin_pairing, font=self.font_strong,
            fg_color=ACCENT, text_color=GROUND, corner_radius=12, height=36,
        )
        self.qr_canvas = tkinter.Canvas(body, bg="#ffffff", highlightthickness=0)
        self.pair_code = ctk.CTkLabel(body, text="", font=self.font_title, text_color=TEXT, anchor="w")
        self.pair_code.pack(fill="x", pady=(12, 0))
        self.pair_hint = ctk.CTkLabel(
            body, text="", font=self.font_small, text_color=MUTED, anchor="w", justify="left",
            wraplength=320,
        )
        self.pair_hint.pack(fill="x", pady=(4, 0))
        self.phones_frame = ctk.CTkFrame(body, fg_color="transparent")
        self.phones_frame.pack(fill="x", pady=(16, 0))
        self._show_pairing()
        self._show_phones()

    def _close_phone_dialog(self) -> None:
        self._end_pairing()
        if self._phone_dialog is not None:
            self._phone_dialog.destroy()
        self._phone_dialog = None

    def _save_pc_name(self) -> None:
        """The name phones see when they look for PCs; a running remote re-advertises it."""
        name = " ".join(self.pc_name_entry.get().split())[:PC_NAME_MAX] or Settings().pc_name
        if name == self.settings.pc_name:
            return
        self.settings.pc_name = name
        save_settings(self.settings)
        if self.remote.running:
            try:
                self.remote.start()  # restarts with the new advert; phones reconnect
            except OSError as exc:
                self._toast(f"Couldn't restart the phone remote: {exc}")
            self._update_phone_button()

    def _toggle_remote(self, value: str) -> None:
        if value == "On":
            try:
                self.remote.start()
            except OSError as exc:  # e.g. no network adapter, or the port is taken
                self.remote_toggle.set("Off")
                self.pair_hint.configure(text=f"Couldn't switch the remote on: {exc}")
                return
        else:
            self._end_pairing()
            self.remote.stop()
        # The switch also decides whether the remote starts with Auto Typer, so paired
        # phones reconnect after a restart.
        self.settings.remote_enabled = value == "On"
        save_settings(self.settings)
        self._show_pairing()
        self._update_phone_button()

    def _begin_pairing(self) -> None:
        self._pairing_code = self.remote.begin_enrollment()
        self._pairing_until = time.monotonic() + PAIRING_TTL_S
        self._show_pairing()

    def _end_pairing(self) -> None:
        """Hide the pairing code and stop it working (it is single-use and expires anyway)."""
        if not self._pairing_code:
            return
        self._pairing_code = ""
        self.remote.cancel_enrollment()
        self._show_pairing()

    def _show_pairing(self) -> None:
        if self._phone_dialog is None or not self._phone_dialog.winfo_exists():
            return
        self.qr_canvas.pack_forget()
        self.pair_button.pack_forget()
        self.pair_code.configure(text="")
        if not self.remote.running:
            self.pair_hint.configure(
                text="Switch on to use the Auto Typer app on your phone. Only phones you "
                "pair can control typing, and everything they send is encrypted."
            )
            return
        if not self._pairing_code:
            self.pair_button.pack(fill="x", pady=(16, 0), before=self.pair_code)
            self.pair_hint.configure(
                text="Your phone must be on the same Wi-Fi. Allow Auto Typer if Windows "
                "Firewall asks."
            )
            return
        host = lan_ip()
        self._draw_qr(pair_uri(host, self.remote.port, self.remote.pc_id, self._pairing_code))
        self.qr_canvas.pack(pady=(16, 0), before=self.pair_code)
        self.pair_code.configure(text=group_code(self._pairing_code))
        self.pair_hint.configure(
            text=f"Scan with the Auto Typer app, or enter {host}:{self.remote.port} and this "
            "code. It works once, for 10 minutes. You'll be asked to allow the phone."
        )

    def _show_phones(self) -> None:
        """List paired phones, each with an Unpair button."""
        connected = self.remote.connected() if self.remote.running else []
        self._phones_shown_connected = connected
        for child in self.phones_frame.winfo_children():
            child.destroy()
        phones = self.remote.devices()
        if not phones:
            return
        ctk.CTkLabel(
            self.phones_frame, text="Paired phones", font=self.font_strong, text_color=TEXT,
            anchor="w",
        ).pack(fill="x")
        for phone in phones:
            row = ctk.CTkFrame(self.phones_frame, fg_color="transparent")
            row.pack(fill="x", pady=(6, 0))
            state = "connected" if phone.id in connected else (
                "paired" if phone.active else "waiting for first connection"
            )
            ctk.CTkLabel(
                row, text=f"{phone.name} · {state}", font=self.font_body, text_color=TEXT,
                anchor="w",
            ).pack(side="left")
            ctk.CTkButton(
                row, text="Unpair", width=72, height=28, corner_radius=10, font=self.font_small,
                fg_color="transparent", border_width=1, border_color=DANGER, text_color=DANGER,
                hover_color=SURFACE, command=lambda i=phone.id: self._unpair(i),
            ).pack(side="right")

    def _unpair(self, device_id: str) -> None:
        try:
            self.remote.revoke(device_id)
        except OSError as exc:
            messagebox.showerror("Unpair", f"Couldn't save the change: {exc}", parent=self.app)
        self._show_phones()

    def _on_phone_paired(self) -> None:
        self._toast("Phone paired")
        if self._phone_dialog is not None and self._phone_dialog.winfo_exists():
            self._show_phones()

    def _approve_phone(self, name: str, ip: str) -> bool:
        """Ask whether a phone that knows the pairing code may pair (server thread; blocks)."""
        answer: Future[bool] = Future()

        def ask() -> None:
            self._pairing_code = ""  # the server spent the code on this phone
            self._show_pairing()
            self._show_window()
            parent = self._phone_dialog if self._phone_dialog is not None else self.app
            answer.set_result(
                messagebox.askyesno(
                    "Pair a phone",
                    f"Allow “{name}” ({ip}) to control typing on this PC?",
                    parent=parent,
                )
            )

        self._events.put((ask, ()))
        try:
            allowed = answer.result(timeout=PAIRING_APPROVE_TIMEOUT_S)
        except FutureTimeout:
            allowed = False
        if not allowed:  # the code was seen by someone we said no to: close it
            self.remote.cancel_enrollment()
        return allowed

    def _draw_qr(self, text: str) -> None:
        """Draw *text* as a QR code, black on white so any scanner can read it."""
        cell = max(3, round(4 * self.app.winfo_fpixels("1i") / 96))  # canvas units are pixels
        rows = [list(row) for row in segno.make(text, error="m").matrix_iter(border=4)]
        self.qr_canvas.configure(width=len(rows) * cell, height=len(rows) * cell)
        self.qr_canvas.delete("all")
        for y, row in enumerate(rows):
            for x, dark in enumerate(row):
                if dark:
                    self.qr_canvas.create_rectangle(
                        x * cell, y * cell, (x + 1) * cell, (y + 1) * cell,
                        fill="#000000", width=0,
                    )

    # -------------------------------------------------------------- updates

    def _check_for_update(self) -> None:
        """Worker thread: ask GitHub once; offline or rate-limited is simply no news."""
        try:
            release = updater.fetch_latest()
        except (OSError, ValueError):
            return
        if release is not None:
            self._events.put((self._on_update_found, (release,)))

    def _on_update_found(self, release: updater.Release) -> None:
        self._update = release
        self.update_button.configure(text=f"Update to {release.label}")
        self.update_button.configure(width=120)
        self.update_button.pack(side="right", padx=(0, 8), before=self.phone_button)
        if self.tray is not None and self.app.state() == "withdrawn":
            self.tray.notify(f"Auto Typer {release.label} is available. Open Auto Typer to update.", "Auto Typer")

    def _install_update(self) -> None:
        release = self._update
        if release is None:
            return
        exe = updater.running_exe()
        if exe is None:  # running from source: nothing to replace
            webbrowser.open(release.page)
            return
        if self.engine.running:
            messagebox.showinfo("Update", "Stop typing first, then update.", parent=self.app)
            return
        if not messagebox.askyesno(
            "Update Auto Typer",
            f"Download Auto Typer {release.label} and restart into it?\n\n"
            "It replaces this copy in place; your settings and paired phones stay.",
            parent=self.app,
        ):
            return
        self.update_button.configure(text="Downloading…", state="disabled")

        def download() -> None:
            try:
                new = updater.stage(release, exe)
            except (OSError, updater.UpdateError) as exc:
                self._events.put((self._update_failed, (str(exc),)))
                return
            self._events.put((self._finish_update, (exe, new)))

        threading.Thread(target=download, daemon=True).start()

    def _update_failed(self, message: str) -> None:
        self.update_button.configure(text="Update", state="normal")
        messagebox.showerror("Update", f"Couldn't update: {message}", parent=self.app)

    def _finish_update(self, exe: Path, new: Path) -> None:
        """Tk thread: swap the exe, start the new copy and quit this one."""
        try:
            updater.swap(exe, new)
            updater.relaunch(exe, os.getpid())
        except OSError as exc:
            new.unlink(missing_ok=True)
            self._update_failed(str(exc))
            return
        self._quit()

    # ----------------------------------------------------------- background

    def _start_background(self) -> None:
        if self.instance is not None:
            self.instance.listen(self._emit(self._show_window))
        try:
            self.tray = start_tray(
                on_show=self._emit(self._show_window),
                on_quit=self._emit(self._quit),
                keep_running=lambda: self.settings.run_in_background,
                on_toggle_keep_running=self._emit(self._toggle_background),
                on_toggle_autostart=self._emit(self._toggle_autostart),
                armed=self._armed.is_set,
                on_toggle_armed=self._toggle_armed,
                on_kill=self._kill,
                clipboard_mode=lambda: self.settings.clipboard_mode,
                on_toggle_clipboard_mode=self._emit(self._toggle_clipboard_mode),
            )
        except Exception:  # no system tray here: closing the window quits instead
            self.tray = None
        try:
            if system.autostart_enabled():
                system.set_autostart(True)  # keep the entry current if the exe moved
        except OSError:
            pass
        if self.settings.check_updates:
            threading.Thread(target=self._check_for_update, daemon=True).start()
        if self.settings.remote_enabled:  # paired phones reconnect on their own
            try:
                self.remote.start()
            except OSError as exc:
                self._toast(f"Couldn't start the phone remote: {exc}")

    def _close_window(self) -> None:
        """The window's close button: hide to the tray, or quit if that's off."""
        if self.tray is None or not self.settings.run_in_background:
            self._quit()
            return
        self.app.withdraw()
        if not self._told_about_tray:
            self._told_about_tray = True
            self.tray.notify(
                "Auto Typer is still running. Hotkeys and the phone remote keep working. "
                "Right-click the tray icon to quit.",
                "Auto Typer",
            )

    def _show_window(self) -> None:
        self.app.deiconify()
        self.app.lift()
        self.app.focus_force()

    def _toggle_background(self) -> None:
        self.settings.run_in_background = not self.settings.run_in_background
        save_settings(self.settings)  # now, in case this copy is killed rather than quit
        self.tray.update_menu()

    def _toggle_autostart(self) -> None:
        try:
            system.set_autostart(not system.autostart_enabled())
        except OSError as exc:
            messagebox.showerror("Start with Windows", f"Couldn't change the setting: {exc}")
        self.tray.update_menu()

    # ------------------------------------------------------------ lifecycle

    def _quit(self) -> None:
        if self.tray is not None:
            self.tray.visible = False  # removes the icon now; stop() alone is asynchronous
            self.tray.stop()
        if self.instance is not None:
            self.instance.close()
        self.remote.stop()
        self.clipboard_watcher.stop()
        self._collect_settings()
        save_settings(self.settings)
        self.engine.stop()
        for manager in self._hotkey_managers.values():
            manager.stop()
        self.app.destroy()

    def run(self) -> None:
        for manager in self._hotkey_managers.values():
            manager.start()
        self._start_background()
        self._sync_clipboard_watcher()
        if self.start_hidden and self.tray is not None and self.settings.run_in_background:
            self.app.withdraw()
        self.app.mainloop()


def _self_check() -> int:
    """Packaging check for CI: the bundled Rust core loads and answers."""
    from . import _core

    return 0 if len(_core.tokenize("a{Enter}")) == 2 else 1


def main(argv: list[str] | None = None) -> None:
    """Start Auto Typer. ``--hidden`` begins in the tray (used by autostart).

    ``--self-check`` exits 0 if the bundled core works, 1 otherwise, without
    opening a window. It runs before the single-instance claim, so a running
    copy can't turn it into a false pass, and exits through ``os._exit`` so a
    failure never shows the windowed exe's traceback dialog.
    """
    args = sys.argv[1:] if argv is None else argv
    if "--self-check" in args:
        try:
            code = _self_check()
        except Exception:  # any failure is the answer; there is no console to report to
            code = 1
        os._exit(code)
    if "--after-update" in args:  # the copy we replaced is quitting: let it go first
        try:
            updater.wait_for_exit(int(args[args.index("--after-update") + 1]))
        except (IndexError, ValueError):
            pass
    exe = updater.running_exe()
    if exe is not None:
        updater.cleanup(exe)  # what an update left: the replaced exe, a broken download
    instance = SingleInstance.claim()
    if instance is None:
        return  # Auto Typer is already running; it was asked to show its window
    AutoTyperApp(instance, start_hidden="--hidden" in args).run()
