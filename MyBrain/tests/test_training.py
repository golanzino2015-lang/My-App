import os
import subprocess
import sys
import time

import pytest
import torch

from mybrain.checkpoint import CheckpointStore
from mybrain.common import Controls
from train_helpers import make_trainer


def say(_msg):
    pass


def test_stop_and_resume_matches_uninterrupted_run(tmp_path):
    # Section 13, test 4.
    full = make_trainer(tmp_path / "a", total_steps=12)
    assert full.run(say) == "finished"
    expected = dict(full.losses_this_session)

    controls = Controls()

    def press_c_at_5(trainer):
        if trainer.state.step == 5:
            controls.press("c")

    first = make_trainer(tmp_path / "b", total_steps=12, controls=controls, hook=press_c_at_5)
    assert first.run(say) == "stopped"
    assert first.state.step == 5

    controls2 = Controls()
    second = make_trainer(tmp_path / "b", total_steps=12, controls=controls2, seed=7)
    assert second.restore(say)
    assert second.state.step == 5
    assert second.run(say) == "finished"
    resumed = dict(second.losses_this_session)
    for step in range(6, 13):
        assert resumed[step] == pytest.approx(expected[step], abs=1e-6), step


def test_c_stops_within_one_step(tmp_path):
    # Section 13, test 9 (first part): one C stops after the current step.
    controls = Controls()

    def press(trainer):
        if trainer.state.step == 3:
            controls.press("C")   # upper case works too

    tr = make_trainer(tmp_path, total_steps=50, controls=controls, hook=press)
    assert tr.run(say) == "stopped"
    assert tr.state.step == 3
    st, _ = CheckpointStore(tmp_path).load_full()
    assert st["step"] == 3


def test_second_c_within_two_seconds_is_a_fast_stop(tmp_path):
    controls = Controls()

    def press_twice(trainer):
        if trainer.state.step == 2:
            controls.press("c")
            controls.press("c")

    tr = make_trainer(tmp_path, total_steps=50, controls=controls, hook=press_twice)
    assert tr.run(say) == "fast_stop"
    assert controls.fast_stop


def test_c_twice_far_apart_is_not_fast(tmp_path):
    c = Controls()
    c.press("c")
    c._first_c -= 3.0          # pretend the first C was 3 seconds ago
    c.press("c")
    assert c.stop_requested and not c.fast_stop


def test_out_of_memory_halves_batch_and_continues(tmp_path):
    # Section 13, test 10.
    def fake_oom(micro_batch):
        if micro_batch > 2:
            raise torch.OutOfMemoryError("CUDA out of memory (simulated)")

    reference = make_trainer(tmp_path / "ref", total_steps=6, micro=2, accum=4)
    reference.run(say)
    tr = make_trainer(tmp_path / "oom", total_steps=6, micro=8, accum=1, fault_hook=fake_oom)
    assert tr.run(say) == "finished"
    assert tr.plan.micro_batch == 2 and tr.plan.accum == 4
    assert tr.plan.tokens_per_step == 8 * tr.plan.seq_len
    assert tr.state.step == 6
    assert any("Out of memory" in line for line in tr.screen.lines)
    # Same data, same total batch: the losses match a run that used batch 2 from the start.
    for (s1, l1), (s2, l2) in zip(reference.losses_this_session, tr.losses_this_session):
        assert l1 == pytest.approx(l2, rel=1e-4)


def test_nan_loss_rolls_back_and_halves_learning_rate(tmp_path):
    calls = {"n": 0}
    tr = make_trainer(tmp_path, total_steps=10)
    original = tr._train_step_once

    def sometimes_nan():
        loss, g = original()
        calls["n"] += 1
        if calls["n"] == 4:
            return float("nan"), g
        return loss, g

    tr._train_step_once = sometimes_nan
    assert tr.run(say) == "finished"
    assert tr.state.lr_scale == 0.5
    assert tr.state.nan_restarts == 1
    assert any("unstable" in line for line in tr.screen.lines)


def test_nan_three_times_stops_and_explains(tmp_path):
    tr = make_trainer(tmp_path, total_steps=10)
    original = tr._train_step_once

    def always_nan():
        _, g = original()
        return float("nan"), g

    tr._train_step_once = always_nan
    assert tr.run(say) == "unstable"


def test_damaged_latest_falls_back_to_previous(tmp_path):
    tr = make_trainer(tmp_path, total_steps=3)
    tr.run(say)                      # saves step 0, then step 3 (best saves in between)
    store = CheckpointStore(tmp_path)
    (tmp_path / "latest.pt").write_bytes(b"this is not a checkpoint")
    messages = []
    st, name = store.load_full(messages.append)
    assert st is not None and name == "previous.pt"
    assert messages and "damaged" in messages[0]


KILLER = r"""
import sys, torch
sys.path.insert(0, sys.argv[2])
from mybrain.checkpoint import CheckpointStore
store = CheckpointStore(sys.argv[1])
big = torch.randn(3_000_000)
step = 1
store.save_full({"model": {"w": big}, "step": step})
print("ready", flush=True)   # one complete save exists from here on
while True:
    step += 1
    store.save_full({"model": {"w": big}, "step": step})
"""


def test_killing_during_save_leaves_a_loadable_checkpoint(tmp_path):
    # Section 13, test 7.
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    script = tmp_path / "killer.py"
    script.write_text(KILLER)
    folder = tmp_path / "ckpt"
    for delay in (0.4, 0.55, 0.7, 0.85, 1.0):
        proc = subprocess.Popen([sys.executable, str(script), str(folder), root], stdout=subprocess.PIPE)
        assert proc.stdout.readline().strip() == b"ready"
        time.sleep(delay)
        proc.kill()                     # like a power cut: no chance to clean up
        proc.wait()
        st, name = CheckpointStore(folder).load_full()
        assert st is not None, f"no loadable checkpoint after kill at {delay}s"
        assert st["step"] >= 1
        assert st["model"]["w"].numel() == 3_000_000


# ----------------------------------------------------------------------------- big brains (xl, about 1 billion)

def test_xl_is_about_one_billion_and_needs_a_32_gb_card():
    from types import SimpleNamespace
    from mybrain.hardware import auto_size, fits_memory
    from mybrain.model import ModelConfig, count_parameters
    cfg = ModelConfig.for_size("xl")
    assert 1.0e9 < count_parameters(cfg) < 1.06e9
    gb = 1024 ** 3

    def gpu(total):
        return SimpleNamespace(device="cuda", vram_free=int((total - 1) * gb), vram_total=total * gb,
                               ram_free=32 * gb, ram_total=32 * gb, precision="bf16")
    assert fits_memory(cfg, gpu(32))
    assert not fits_memory(cfg, gpu(24))
    cpu = SimpleNamespace(device="cpu", vram_free=0, vram_total=0, ram_free=28 * gb, ram_total=32 * gb, precision="fp32")
    assert not fits_memory(cfg, cpu)
    # Never picked by itself for a normal amount of text (it would be too big for it).
    size, _ = auto_size(gpu(32), tokens=65e6, flops=200e12, passes=3)
    assert size != "xl"


def test_c_in_the_middle_of_a_long_step_stops_at_once_and_resumes_exactly(tmp_path):
    # Big brains take long steps (many micro-batches); C must not wait for the whole step.
    full = make_trainer(tmp_path / "a", total_steps=10, accum=4)
    assert full.run(say) == "finished"
    expected = dict(full.losses_this_session)

    controls = Controls()
    calls = {"n": 0}

    def press_c_during_step_5(micro):           # called before every micro-batch's forward pass
        calls["n"] += 1
        if calls["n"] == 4 * 4 + 2:              # the 2nd micro-batch of the 5th step
            controls.press("c")

    first = make_trainer(tmp_path / "b", total_steps=10, accum=4, controls=controls, fault_hook=press_c_during_step_5)
    assert first.run(say) == "stopped"
    assert first.state.step == 4, "the half-done 5th step was undone, not finished"
    assert calls["n"] == 4 * 4 + 2, "no more micro-batches ran after C"

    second = make_trainer(tmp_path / "b", total_steps=10, accum=4, controls=Controls())
    assert second.restore(say)
    assert second.state.step == 4
    assert second.run(say) == "finished"
    resumed = dict(second.losses_this_session)
    for step in range(5, 11):
        assert resumed[step] == pytest.approx(expected[step], abs=1e-6), step


def test_slow_saves_space_out_the_autosave(tmp_path):
    import time as _time
    tr = make_trainer(tmp_path, total_steps=4)
    tr.base_autosave_seconds = tr.autosave_seconds = 0.06
    original = tr.store.save_full

    def slow_save(state):
        _time.sleep(0.05)
        return original(state)
    tr.store.save_full = slow_save
    tr.save()
    assert tr.autosave_seconds >= 50 * 0.05
    assert any("autosave now runs every" in m for m in tr.screen.lines)
