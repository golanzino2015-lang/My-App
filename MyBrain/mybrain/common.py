"""Shared helpers: folders, settings, errors, number formats and the control flags."""
from __future__ import annotations

import datetime as _dt
import json
import os
import re
import threading
import time
import traceback
from collections import deque
from pathlib import Path

FORMAT_VERSION = 1


# ----------------------------------------------------------------------------- folders

def project_root() -> Path:
    env = os.environ.get("MYBRAIN_HOME")
    return Path(env).resolve() if env else Path(__file__).resolve().parent.parent


class Paths:
    def __init__(self, root: Path | None = None):
        self.root = Path(root) if root else project_root()

    @property
    def data(self) -> Path: return self.root / "data"
    @property
    def runs(self) -> Path: return self.root / "runs"
    @property
    def brains(self) -> Path: return self.root / "brains"
    @property
    def logs(self) -> Path: return self.root / "logs"
    @property
    def cache(self) -> Path: return self.root / "cache"
    @property
    def examples(self) -> Path: return self.root / "examples"
    @property
    def settings_file(self) -> Path: return self.root / "settings.json"
    @property
    def error_log(self) -> Path: return self.logs / "error.log"

    def ensure(self) -> None:
        for p in (self.data, self.runs, self.brains, self.logs, self.cache):
            p.mkdir(parents=True, exist_ok=True)


# ----------------------------------------------------------------------------- errors

class UserError(Exception):
    """A problem the user can fix. The message is one clear sentence."""


class StopTraining(Exception):
    """Raised inside a stage when the user pressed C; progress has been saved."""


class EmergencyExit(Exception):
    """The window is closing or the process was asked to end: leave right away."""


def log_error(where: str, exc: BaseException | None = None) -> Path:
    """Write the full traceback to logs/error.log and return the path."""
    paths = Paths()
    paths.logs.mkdir(parents=True, exist_ok=True)
    stamp = _dt.datetime.now().isoformat(timespec="seconds")
    if exc is not None:
        tb = "".join(traceback.format_exception(type(exc), exc, exc.__traceback__))
    else:
        tb = traceback.format_exc()
    with open(paths.error_log, "a", encoding="utf-8") as f:
        f.write(f"\n===== {stamp} {where} =====\n{tb}")
    return paths.error_log


# ----------------------------------------------------------------------------- json files

def write_json_atomic(path: Path, data) -> None:
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(data, f, indent=2, ensure_ascii=False)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)


def read_json(path: Path, default=None):
    try:
        with open(path, "r", encoding="utf-8") as f:
            return json.load(f)
    except (OSError, ValueError):
        return default


# ----------------------------------------------------------------------------- numbers

_SUFFIX = {"k": 1e3, "m": 1e6, "b": 1e9, "g": 1e9}


def parse_number(text: str, what: str = "number") -> int:
    """'50m', '50M', '50000000', '1.5b', '2k', '50_000' and '50,000' all work."""
    s = str(text).strip().lower().replace("_", "").replace(",", "")
    m = re.fullmatch(r"(\d+(?:\.\d+)?|\.\d+)([kmbg]?)", s)
    if not m:
        raise UserError(f"'{text}' is not a valid {what}; use a number like 50m, 1.5b or 2000000.")
    value = float(m.group(1)) * _SUFFIX.get(m.group(2), 1)
    return int(round(value))


def parse_float(text: str, what: str = "number") -> float:
    try:
        v = float(str(text).strip())
    except ValueError:
        raise UserError(f"'{text}' is not a valid {what}; use a number like 0.7.") from None
    if v != v or v in (float("inf"), float("-inf")):
        raise UserError(f"'{text}' is not a valid {what}; use a normal number like 0.7.")
    return v


def fmt_int(n) -> str:
    return f"{int(n):,}"


def fmt_count(n: float) -> str:
    """33,912,320 -> '33.9M'."""
    n = float(n)
    for div, suf in ((1e9, "B"), (1e6, "M"), (1e3, "K")):
        if abs(n) >= div:
            v = n / div
            return f"{v:.1f}{suf}" if v < 100 else f"{v:.0f}{suf}"
    return f"{n:.0f}"


def fmt_bytes(n: float) -> str:
    n = float(n)
    if n >= 1024 ** 3:
        return f"{n / 1024 ** 3:.2f} GB"
    if n >= 1024 ** 2:
        return f"{n / 1024 ** 2:.1f} MB"
    if n >= 1024:
        return f"{n / 1024:.1f} KB"
    return f"{n:.0f} bytes"


def fmt_clock(seconds: float) -> str:
    """01:12:40, or '2 days 03:10:00' when longer than a day."""
    seconds = max(0, int(round(seconds)))
    days, rest = divmod(seconds, 86400)
    h, rest = divmod(rest, 3600)
    m, s = divmod(rest, 60)
    clock = f"{h:02d}:{m:02d}:{s:02d}"
    if days:
        return f"{days} day{'s' if days != 1 else ''} {clock}"
    return clock


def fmt_duration(seconds: float) -> str:
    """Short human duration: '0.4 s', '12 s', '3 min 5 s', '2.5 hours', '1.8 days'."""
    if seconds < 10:
        return f"{seconds:.1f} s"
    if seconds < 90:
        return f"{seconds:.0f} s"
    if seconds < 3600:
        m, s = divmod(int(seconds), 60)
        return f"{m} min {s} s"
    if seconds < 2 * 86400:
        return f"{seconds / 3600:.1f} hours"
    return f"{seconds / 86400:.1f} days"


def fmt_ago(seconds: float) -> str:
    seconds = max(0, seconds)
    if seconds < 60:
        return f"{int(seconds)} seconds ago"
    if seconds < 3600:
        m = int(seconds // 60)
        return f"{m} minute{'s' if m != 1 else ''} ago"
    h = seconds / 3600
    return f"{h:.1f} hours ago"


def now_iso() -> str:
    return _dt.datetime.now().isoformat(timespec="seconds")


VALID_NAME = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_-]{0,39}$")


def check_name(name: str) -> str:
    if not VALID_NAME.match(name or ""):
        raise UserError(f"'{name}' is not a valid brain name; use up to 40 letters, digits, - or _.")
    return name


# ----------------------------------------------------------------------------- settings

SETTINGS_SPEC = {
    # name: (default, type, min, max, help)
    "temperature": (0.8, float, 0.0, 5.0, "randomness of answers (0 = always the most likely word)"),
    "top_p": (0.95, float, 0.01, 1.0, "only pick from the most likely words that add up to this share"),
    "repetition_penalty": (1.1, float, 1.0, 3.0, "how much to avoid repeating words already used"),
    "max_tokens": (200, int, 1, 4096, "longest answer in tokens"),
    "autosave_minutes": (5, float, 0.5, 240, "save a checkpoint this often while training"),
    "max_passes": (3, int, 1, 100, "most passes over your text in one training"),
    "patience": (5, int, 1, 1000, "stop when validation has not improved for this many checks"),
    "bits": (8, int, 4, 8, "default compression for exported zips (8 or 4)"),
    "seed": (1234, int, 0, 2 ** 31 - 1, "random seed for new brains"),
}


class Settings:
    def __init__(self, paths: Paths | None = None):
        self.paths = paths or Paths()
        self.values = {k: v[0] for k, v in SETTINGS_SPEC.items()}
        self.state = {"loaded": "", "chat_notice_shown": []}
        raw = read_json(self.paths.settings_file, {}) or {}
        for k, v in raw.get("settings", {}).items():
            if k in SETTINGS_SPEC:
                try:
                    self.values[k] = self._convert(k, v)
                except UserError:
                    pass
        self.state.update({k: v for k, v in raw.get("state", {}).items() if k in self.state})

    def _convert(self, key: str, value):
        default, typ, lo, hi, _ = SETTINGS_SPEC[key]
        if typ is int:
            v = parse_number(str(value), key)
        else:
            v = parse_float(str(value), key)
        if key == "bits" and v not in (4, 8):
            raise UserError("bits must be 8 or 4.")
        if not (lo <= v <= hi):
            raise UserError(f"{key} must be between {lo} and {hi}.")
        return typ(v)

    def set(self, key: str, value) -> None:
        self.values[key] = self._convert(key, value)
        self.save()

    def __getitem__(self, key):
        return self.values[key]

    def save(self) -> None:
        write_json_atomic(self.paths.settings_file, {"settings": self.values, "state": self.state})


# ----------------------------------------------------------------------------- control flags

class Controls:
    """Flags set by the key reader, signal handlers and the typed /stop command.

    Other threads only ever set these flags; the training loop in the main thread reads
    them between steps and does all the real work.
    """

    DOUBLE_C_SECONDS = 2.0

    def __init__(self):
        self.lock = threading.Lock()
        self.reset()

    def reset(self) -> None:
        with self.lock:
            self.stop_requested = False
            self.fast_stop = False
            self.exit_after = False
            self.paused = False
            self.save_requested = False
            self.sample_requested = False
            self.help_visible = False
            self.command_buffer: str | None = None
            self._first_c = 0.0
            self.messages: deque[str] = deque(maxlen=20)
            self.stop_time = 0.0
        self.emergency = threading.Event()
        self.emergency_done = threading.Event()
        self.training_active = False

    def request_stop(self) -> None:
        now = time.monotonic()
        with self.lock:
            if self.stop_requested and now - self._first_c <= self.DOUBLE_C_SECONDS:
                self.fast_stop = True
            if not self.stop_requested:
                self._first_c = now
                self.stop_time = now
            self.stop_requested = True
            self.paused = False

    def press(self, ch: str) -> None:
        """A single key press from the key reader."""
        if self.command_buffer is not None:
            self._edit_command(ch)
            return
        if ch == "/":
            with self.lock:
                self.command_buffer = "/"
            return
        k = ch.lower()
        if k == "c":
            self.request_stop()
        elif k == "p":
            with self.lock:
                if not self.stop_requested:
                    self.paused = not self.paused
        elif k == "s":
            self.save_requested = True
        elif k == "t":
            self.sample_requested = True
        elif k == "h":
            self.help_visible = not self.help_visible

    def _edit_command(self, ch: str) -> None:
        with self.lock:
            buf = self.command_buffer or ""
            if ch in ("\r", "\n"):
                self.command_buffer = None
            elif ch == "\x1b":
                self.command_buffer = None
                return
            elif ch in ("\x7f", "\x08"):
                buf = buf[:-1]
                self.command_buffer = buf if buf else None
                return
            elif ch.isprintable():
                self.command_buffer = buf + ch
                return
            else:
                return
        self.submit_command(buf)

    def submit_command(self, text: str) -> None:
        cmd = " ".join(text.strip().lower().split())
        if cmd in ("/stop", "/c"):
            self.request_stop()
        elif cmd == "/exit":
            self.exit_after = True
            self.request_stop()
        elif cmd == "/pause":
            self.press("p")
        elif cmd == "/save":
            self.save_requested = True
        elif cmd == "/sample":
            self.sample_requested = True
        elif cmd == "/help":
            self.help_visible = True
        elif cmd:
            self.messages.append(
                f"{cmd.split()[0]} does not work during training; type /stop, /exit, /pause, /save or /sample.")
