"""Single key presses without Enter, on Windows (msvcrt) and Linux (termios + select).

One background thread reads keys and only calls `controls.press(ch)`, which sets flags.
The terminal is always put back to normal when the reader stops, even after an error.
"""
from __future__ import annotations

import atexit
import os
import sys
import threading
import time

from .common import Controls

IS_WINDOWS = os.name == "nt"


class KeyReader:
    def __init__(self, controls: Controls, fd: int | None = None):
        self.controls = controls
        self._fd = fd
        self._thread: threading.Thread | None = None
        self._stop = threading.Event()
        self._saved_attrs = None
        self.active = False

    # -------------------------------------------------------------- start / stop
    def start(self) -> bool:
        if self.active:
            return True
        if IS_WINDOWS:
            if self._fd is None and not sys.stdin.isatty():
                return False
            target = self._run_windows
        else:
            fd = self._fd if self._fd is not None else (sys.stdin.fileno() if sys.stdin.isatty() else None)
            if fd is None:
                return False
            self._fd = fd
            import termios
            import tty
            try:
                self._saved_attrs = termios.tcgetattr(fd)
                tty.setcbreak(fd)  # no Enter needed, no echo; Ctrl+C still sends SIGINT
            except termios.error:
                return False
            atexit.register(self._restore)
            target = self._run_posix
        self._stop.clear()
        self._thread = threading.Thread(target=target, name="key-reader", daemon=True)
        self._thread.start()
        self.active = True
        return True

    def stop(self) -> None:
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=1.0)
            self._thread = None
        self._restore()
        self.active = False

    def _restore(self) -> None:
        if not IS_WINDOWS and self._saved_attrs is not None and self._fd is not None:
            import termios
            try:
                termios.tcsetattr(self._fd, termios.TCSADRAIN, self._saved_attrs)
            except (termios.error, OSError):
                pass
            self._saved_attrs = None

    def __enter__(self):
        self.start()
        return self

    def __exit__(self, *exc):
        self.stop()
        return False

    # -------------------------------------------------------------- readers
    def _run_posix(self) -> None:
        import select
        fd = self._fd
        while not self._stop.is_set():
            try:
                ready, _, _ = select.select([fd], [], [], 0.1)
            except (OSError, ValueError):
                return
            if not ready:
                continue
            try:
                data = os.read(fd, 32)
            except OSError:
                return
            if not data:
                return
            text = data.decode("utf-8", errors="ignore")
            if text.startswith("\x1b") and len(text) > 1:
                continue  # arrow keys and other escape sequences
            for ch in text:
                self.controls.press(ch)

    def _run_windows(self) -> None:
        import msvcrt
        while not self._stop.is_set():
            if msvcrt.kbhit():
                ch = msvcrt.getwch()
                if ch in ("\x00", "\xe0"):
                    msvcrt.getwch()  # arrow or function key: second half, ignore
                    continue
                self.controls.press(ch)
            else:
                time.sleep(0.03)
