import os
import sys
import time

import pytest

from helpers import write_corpus


def make_app(inputs):
    from rich.console import Console
    from mybrain.app import App
    it = iter(inputs)

    def inp(prompt):
        try:
            return next(it)
        except StopIteration:
            raise EOFError
    out = []
    console = Console(file=_Collect(out), force_terminal=False, width=200)
    app = App(console=console, input_fn=inp)
    return app, out


class _Collect:
    def __init__(self, out):
        self.out = out

    def write(self, s):
        self.out.append(s)

    def flush(self):
        pass


def press_keys_at(monkeypatch, step_to_keys):
    """Make the training screen press keys when a given step is reached."""
    from mybrain import screen
    original = screen.PlainScreen.tick

    def tick(self, trainer, loss_ema, paused=False):
        for k in step_to_keys.get(trainer.state.step, ""):
            trainer.controls.press(k)
        step_to_keys.pop(trainer.state.step, None)
        return original(self, trainer, loss_ema, paused)
    monkeypatch.setattr(screen.PlainScreen, "tick", tick)


def test_c_stops_saves_exports_and_returns_to_menu(home, monkeypatch):
    write_corpus(home / "data", 500, seed=2)
    press_keys_at(monkeypatch, {3: "c"})
    app, out = make_app(["/train size=tiny words=12k name=a", "/brains"])
    app.startup()
    app.loop()
    text = "".join(out)
    assert "Stopping after this step..." in text
    assert "Checkpoint saved (step 3)" in text
    assert "Making the zip... done: brains/a.brain.zip" in text
    assert "Checked: the zip loads" in text
    assert "Type /train to continue" in text
    assert (home / "brains" / "a.brain.zip").exists()
    from mybrain.runs import Run
    from mybrain.common import Paths
    run = Run(Paths(), "a")
    assert run.data["export_pending"] is False and run.status == "stopped"

    # /train continues exactly where it stopped.
    press_keys_at(monkeypatch, {5: "c"})
    app2, out2 = make_app(["/train"])
    app2.startup()
    app2.loop()
    text2 = "".join(out2)
    assert "Continuing unfinished training of a" in text2
    assert "Continuing training from step 3" in text2
    assert "Checkpoint saved (step 5)" in text2


def test_fast_double_c_skips_export_until_next_start(home, monkeypatch):
    # Section 13, test 9 (second part).
    write_corpus(home / "data", 500, seed=3)
    press_keys_at(monkeypatch, {2: "cc"})
    app, out = make_app(["/train size=tiny words=12k name=b"])
    app.startup()
    app.loop()
    text = "".join(out)
    assert "Fast stop" in text
    assert not (home / "brains" / "b.brain.zip").exists()
    from mybrain.runs import Run
    from mybrain.common import Paths
    assert Run(Paths(), "b").data["export_pending"] is True

    app2, out2 = make_app([])
    app2.startup()
    text2 = "".join(out2)
    assert "ended before its zip was made, so it was made now from step 2" in text2
    assert (home / "brains" / "b.brain.zip").exists()
    assert "Loaded brain: b" in text2


def test_unknown_command_and_plain_text_without_brain(home):
    app, out = make_app(["/trian", "hello", "/stop", "/load 3", "/settings temperature=9", "/settings temperature=0.7"])
    app.startup()
    app.loop()
    text = "".join(out)
    assert "Unknown command /trian. Did you mean /train?" in text
    assert "No brain is loaded yet" in text
    assert "Nothing is training." in text
    assert "There is no brain number 3" in text
    assert "temperature must be between" in text
    assert "temperature is now 0.7" in text


@pytest.mark.skipif(os.name == "nt", reason="pseudo-terminals are Linux/macOS only")
def test_key_reader_through_a_pseudo_terminal():
    import pty
    import termios
    from mybrain.common import Controls
    from mybrain.keys import KeyReader
    master, slave = pty.openpty()
    before = termios.tcgetattr(slave)
    c = Controls()
    reader = KeyReader(c, fd=slave)
    assert reader.start()
    try:
        def send(data, check):
            os.write(master, data)
            for _ in range(100):
                if check():
                    return True
                time.sleep(0.01)
            return False
        assert send(b"h", lambda: c.help_visible)
        assert send(b"P", lambda: c.paused)
        assert send(b"p", lambda: not c.paused)
        assert send(b"s", lambda: c.save_requested)
        assert send(b"T", lambda: c.sample_requested)
        assert send(b"/sto", lambda: c.command_buffer == "/sto")
        assert not c.stop_requested            # letters typed into a command do not act as keys
        assert send(b"p\r", lambda: c.stop_requested)
        assert send(b"c", lambda: c.fast_stop)  # second C within 2 s
    finally:
        reader.stop()
    assert termios.tcgetattr(slave) == before   # terminal restored
    os.close(master)
    os.close(slave)
