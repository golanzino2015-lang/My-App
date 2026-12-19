"""Closing safely: Ctrl+C, SIGTERM/SIGHUP, and on Windows the console close, log-off and
shutdown events (SetConsoleCtrlHandler).

Handlers only set flags. During training Ctrl+C acts like C. When the window is closing,
the handler sets the emergency flag and waits a few seconds for the training loop (main
thread) to make its quick save; Windows ends the process soon after the handler returns.
"""
from __future__ import annotations

import os
import signal
import threading

from .common import Controls

IS_WINDOWS = os.name == "nt"
CTRL_C_EVENT, CTRL_BREAK_EVENT, CTRL_CLOSE_EVENT, CTRL_LOGOFF_EVENT, CTRL_SHUTDOWN_EVENT = 0, 1, 2, 5, 6
WINDOWS_WAIT_SECONDS = 4.5   # Windows allows about 5 s after a close event


class WindowsCloseGuard:
    """Installed for the whole program run on Windows."""

    def __init__(self, controls: Controls):
        self.controls = controls
        self._handler = None

    def install(self) -> None:
        if not IS_WINDOWS:
            return
        import ctypes
        from ctypes import wintypes

        HandlerRoutine = ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.DWORD)

        def handler(ctrl_type):
            if ctrl_type in (CTRL_CLOSE_EVENT, CTRL_LOGOFF_EVENT, CTRL_SHUTDOWN_EVENT):
                if self.controls.training_active:
                    self.controls.emergency.set()
                    self.controls.emergency_done.wait(WINDOWS_WAIT_SECONDS)
                return False  # let Windows continue closing
            return False      # Ctrl+C / Ctrl+Break: Python's own handlers deal with it

        self._handler = HandlerRoutine(handler)  # keep a reference or it is garbage collected
        ctypes.windll.kernel32.SetConsoleCtrlHandler(self._handler, True)


class TrainingSignals:
    """While training: Ctrl+C acts like C (twice = fast stop); SIGTERM/SIGHUP = emergency save."""

    def __init__(self, controls: Controls):
        self.controls = controls
        self._old: dict = {}

    def _on_interrupt(self, signum, frame) -> None:
        self.controls.request_stop()

    def _on_terminate(self, signum, frame) -> None:
        self.controls.emergency.set()

    def __enter__(self):
        if threading.current_thread() is not threading.main_thread():
            return self
        wanted = {signal.SIGINT: self._on_interrupt, signal.SIGTERM: self._on_terminate}
        if hasattr(signal, "SIGBREAK"):
            wanted[signal.SIGBREAK] = self._on_interrupt
        if hasattr(signal, "SIGHUP"):
            wanted[signal.SIGHUP] = self._on_terminate
        for sig, fn in wanted.items():
            try:
                self._old[sig] = signal.signal(sig, fn)
            except (ValueError, OSError):
                pass
        return self

    def __exit__(self, *exc):
        for sig, old in self._old.items():
            try:
                signal.signal(sig, old)
            except (ValueError, OSError, TypeError):
                pass
        self._old.clear()
        return False


class MenuSignals:
    """Outside training: SIGTERM/SIGHUP close the program quietly."""

    @staticmethod
    def install() -> None:
        def bye(signum, frame):
            raise SystemExit(0)
        for name in ("SIGTERM", "SIGHUP"):
            sig = getattr(signal, name, None)
            if sig is not None:
                try:
                    signal.signal(sig, bye)
                except (ValueError, OSError):
                    pass
