"""The training loop and its recovery logic.

Everything that touches the model happens here, in the main thread. The key reader,
signal handlers and the typed /stop command only set flags in `Controls`; this loop
reads them between steps.
"""
from __future__ import annotations

import contextlib
import csv
import gc
import math
import statistics
import time
from collections import deque
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Callable

import torch

from .checkpoint import CheckpointStore, rng_state, set_rng_state
from .common import Controls, EmergencyExit, UserError, fmt_int
from .model import Brain

PEAK_LR = {"tiny": 1e-3, "small": 8e-4, "medium": 6e-4, "large": 4e-4, "xl": 3e-4}


@dataclass
class Plan:
    micro_batch: int
    accum: int
    seq_len: int
    total_steps: int
    steps_per_pass: int
    max_passes: int
    peak_lr: float
    warmup_steps: int
    val_interval: int
    precision: str = "fp32"          # bf16, fp16 or fp32
    compile: bool = False
    patience: int = 5
    min_lr_ratio: float = 0.1
    grad_clip: float = 1.0
    weight_decay: float = 0.1

    @property
    def tokens_per_step(self) -> int:
        return self.micro_batch * self.accum * self.seq_len

    def to_dict(self) -> dict:
        return asdict(self)

    @classmethod
    def from_dict(cls, d: dict) -> "Plan":
        return cls(**{k: d[k] for k in cls.__dataclass_fields__ if k in d})


def lr_factor(step: int, warmup: int, total: int, min_ratio: float = 0.1) -> float:
    """Linear warm-up, then cosine from the peak down to min_ratio of the peak."""
    if warmup > 0 and step < warmup:
        return (step + 1) / warmup
    if total <= warmup:
        return 1.0
    progress = min(1.0, (step - warmup) / max(1, total - warmup))
    return min_ratio + (1.0 - min_ratio) * 0.5 * (1.0 + math.cos(math.pi * progress))


def make_optimizer(model: Brain, lr: float, weight_decay: float, device: str) -> torch.optim.Optimizer:
    decay = [p for p in model.parameters() if p.dim() >= 2]       # matrices
    no_decay = [p for p in model.parameters() if p.dim() < 2]     # norm weights
    groups = [{"params": decay, "weight_decay": weight_decay}, {"params": no_decay, "weight_decay": 0.0}]
    if device == "cuda":
        try:
            return torch.optim.AdamW(groups, lr=lr, betas=(0.9, 0.95), eps=1e-8, fused=True)
        except (RuntimeError, TypeError, ValueError):
            pass
    return torch.optim.AdamW(groups, lr=lr, betas=(0.9, 0.95), eps=1e-8)


def autocast_for(device: str, precision: str):
    if device == "cuda" and precision in ("bf16", "fp16"):
        dtype = torch.bfloat16 if precision == "bf16" else torch.float16
        return torch.autocast(device_type="cuda", dtype=dtype)
    return contextlib.nullcontext()


def is_oom(exc: BaseException) -> bool:
    if isinstance(exc, torch.OutOfMemoryError):
        return True
    return isinstance(exc, RuntimeError) and "out of memory" in str(exc).lower()


class _StepCancelled(Exception):
    """C (or closing the window) during the micro-batches of one long step: the step is undone."""


@dataclass
class TrainState:
    step: int = 0
    tokens_seen: int = 0
    best_val: float = float("inf")
    best_step: int = -1
    bad_checks: int = 0
    lr_scale: float = 1.0
    nan_restarts: int = 0
    train_seconds: float = 0.0       # time spent in training steps
    run_seconds: float = 0.0         # all time in the training loop except pauses
    last_val: float | None = None
    first_val: float | None = None
    val_history: list = field(default_factory=list)
    recent_losses: list = field(default_factory=list)

    def to_dict(self) -> dict:
        d = asdict(self)
        d["best_val"] = None if math.isinf(self.best_val) else self.best_val
        return d

    @classmethod
    def from_dict(cls, d: dict) -> "TrainState":
        st = cls(**{k: d[k] for k in cls.__dataclass_fields__ if k in d})
        if st.best_val is None:
            st.best_val = float("inf")
        return st


class Trainer:
    def __init__(self, *, model: Brain, plan: Plan, stream, val_x: torch.Tensor | None,
                 val_y: torch.Tensor | None, store: CheckpointStore, controls: Controls, screen,
                 device: str, info: dict, log_path: Path, seed: int,
                 sample_fn: Callable[[Brain], str] | None = None,
                 hours_limit: float | None = None, autosave_minutes: float = 5.0,
                 on_saved: Callable[[int, int], None] | None = None,
                 fault_hook: Callable[[int], None] | None = None):
        self.raw = model.to(device)
        self.plan = plan
        self.stream = stream
        self.val_x, self.val_y = val_x, val_y
        self.store = store
        self.controls = controls
        self.screen = screen
        self.device = device
        self.info = info                      # name, size, params, tokens_per_word, text_words ...
        self.log_path = Path(log_path)
        self.seed = seed
        self.sample_fn = sample_fn
        self.hours_limit = hours_limit
        self.autosave_seconds = autosave_minutes * 60
        self.base_autosave_seconds = autosave_minutes * 60
        self.on_saved = on_saved
        self.fault_hook = fault_hook          # tests use it to simulate out-of-memory
        self.state = TrainState()
        self.optimizer = make_optimizer(self.raw, plan.peak_lr, plan.weight_decay, device)
        self.scaler = torch.amp.GradScaler("cuda") if (device == "cuda" and plan.precision == "fp16") else None
        self.model = self.raw
        if plan.compile:
            try:
                self.model = torch.compile(self.raw)
            except Exception:
                self.model = self.raw
        self.last_sample = ""
        self.last_save_time = time.monotonic()
        self._speed = deque(maxlen=120)       # (time, tokens_seen) points for the speed number
        self._stop_announced = False
        self.losses_this_session: list[tuple[int, float]] = []

    # ------------------------------------------------------------------ checkpoint I/O
    def full_state(self) -> dict:
        return {
            "kind": "full",
            "model": {k: v.detach().cpu() for k, v in self.raw.state_dict().items()},
            "optimizer": self.optimizer.state_dict(),
            "scaler": self.scaler.state_dict() if self.scaler else {},
            "step": self.state.step,
            "stream": self.stream.state(),
            "rng": rng_state(),
            "train": self.state.to_dict(),
            "plan": self.plan.to_dict(),
            "config": self.raw.cfg.to_dict(),
        }

    def save(self, reason: str = "") -> int:
        t0 = time.monotonic()
        size = self.store.save_full(self.full_state())
        self.last_save_time = time.monotonic()
        self._space_autosaves(self.last_save_time - t0)
        if self.on_saved:
            self.on_saved(self.state.step, self.plan.total_steps)
        return size

    def _space_autosaves(self, save_seconds: float) -> None:
        """Big brains take long to save (a 1B brain writes about 16 GB). Autosave then waits at least
        50 times as long as one save took, so saving uses at most about 2% of the time (and spares the SSD)."""
        wanted = max(self.base_autosave_seconds, 50 * save_seconds)
        if wanted > self.autosave_seconds * 1.2 and wanted > self.base_autosave_seconds:
            self.screen.print(f"Saving took {save_seconds:.0f} s, so autosave now runs every "
                              f"{wanted / 60:.0f} minutes to keep training fast.")
        self.autosave_seconds = wanted

    def save_best(self) -> None:
        self.store.save_best({
            "kind": "best",
            "model": {k: v.detach().cpu() for k, v in self.raw.state_dict().items()},
            "step": self.state.step,
            "train": self.state.to_dict(),
            "config": self.raw.cfg.to_dict(),
        })

    def save_emergency(self) -> None:
        """Quick save on window close: weights and position only (no optimizer)."""
        self.store.save_emergency({
            "kind": "emergency",
            "model": {k: v.detach().cpu() for k, v in self.raw.state_dict().items()},
            "step": self.state.step,
            "stream": self.stream.state(),
            "rng": rng_state(),
            "train": self.state.to_dict(),
            "plan": self.plan.to_dict(),
            "config": self.raw.cfg.to_dict(),
        })
        if self.on_saved:
            self.on_saved(self.state.step, self.plan.total_steps)

    def restore(self, say: Callable[[str], None]) -> bool:
        """Continue from the newest valid checkpoint. Returns False if there is none."""
        full, name = self.store.load_full(say)
        em = self.store.load_emergency()
        if full is None and em is None:
            return False
        use_em = em is not None and (full is None or em["step"] > full["step"])
        src = em if use_em else full
        self.raw.load_state_dict(src["model"])
        if full is not None:
            try:
                self.optimizer.load_state_dict(full["optimizer"])
                if self.scaler and full.get("scaler"):
                    self.scaler.load_state_dict(full["scaler"])
            except (ValueError, KeyError, RuntimeError):
                say("The optimizer state could not be restored; it starts fresh (training still continues).")
        self.stream.load_state(src["stream"])
        set_rng_state(src["rng"])
        self.state = TrainState.from_dict(src["train"])
        saved_plan = Plan.from_dict(src["plan"])
        self.plan.micro_batch, self.plan.accum = saved_plan.micro_batch, saved_plan.accum
        if use_em:
            say(f"Continuing from the quick save made when the window closed (step {fmt_int(self.state.step)}).")
        return True

    # ------------------------------------------------------------------ helpers
    def lr_now(self) -> float:
        p = self.plan
        return p.peak_lr * self.state.lr_scale * lr_factor(self.state.step, p.warmup_steps, p.total_steps, p.min_lr_ratio)

    def _sync(self) -> None:
        if self.device == "cuda":
            torch.cuda.synchronize()

    @torch.no_grad()
    def evaluate(self) -> float | None:
        if self.val_x is None or len(self.val_x) == 0:
            return None
        model = self.raw
        model.eval()
        total, count = 0.0, 0
        bs = max(1, self.plan.micro_batch)
        try:
            for i in range(0, len(self.val_x), bs):
                x = self.val_x[i:i + bs].to(self.device)
                y = self.val_y[i:i + bs].to(self.device)
                with autocast_for(self.device, self.plan.precision):
                    _, loss = model(x, y)
                n = int((y != -100).sum())
                if n:
                    total += float(loss) * n
                    count += n
        finally:
            model.train()
        return total / max(1, count)

    def make_sample(self) -> None:
        if self.sample_fn is None:
            return
        try:
            self.last_sample = self.sample_fn(self.raw)
        except Exception:
            self.last_sample = "(sample failed)"

    def _announce_stop(self) -> None:
        if not self._stop_announced:
            self._stop_announced = True
            self.screen.print("Stopping after this step...")

    # ------------------------------------------------------------------ one optimizer step
    def _train_step(self) -> tuple[float, float] | None:
        """One optimizer step. Returns None if C stopped it in the middle; then everything is as
        before the step (data position, random state), so continuing later gives the same result."""
        start_state = self.stream.state()
        start_rng = rng_state() if self.plan.accum > 1 else None
        while True:
            try:
                return self._train_step_once()
            except _StepCancelled:
                self.optimizer.zero_grad(set_to_none=True)
                self.stream.load_state(start_state)
                set_rng_state(start_rng)
                return None
            except Exception as exc:
                if not is_oom(exc):
                    raise
                self.optimizer.zero_grad(set_to_none=True)
                gc.collect()
                if self.device == "cuda":
                    torch.cuda.empty_cache()
                if self.plan.micro_batch <= 1:
                    raise UserError("The GPU ran out of memory even with a batch of 1; close other programs "
                                    "that use the GPU or choose a smaller size.") from exc
                self.plan.micro_batch //= 2
                self.plan.accum *= 2
                self.stream.load_state(start_state)
                self.screen.print(f"Out of memory: batch halved to {self.plan.micro_batch}, with {self.plan.accum} "
                                  f"accumulation steps so the total batch stays {self.plan.micro_batch * self.plan.accum}.")

    def _train_step_once(self) -> tuple[float, float]:
        p = self.plan
        lr = self.lr_now()
        for g in self.optimizer.param_groups:
            g["lr"] = lr
        self.optimizer.zero_grad(set_to_none=True)
        total = torch.zeros((), device=self.device)
        for i in range(p.accum):
            if i > 0 and (self.controls.stop_requested or self.controls.emergency.is_set()):
                raise _StepCancelled()        # long steps (big brains) stop now instead of later
            if self.controls.stop_requested:
                self._announce_stop()
            x, y = self.stream.next_batch(p.micro_batch)
            if self.fault_hook is not None:
                self.fault_hook(p.micro_batch)
            x = x.to(self.device, non_blocking=True)
            y = y.to(self.device, non_blocking=True)
            with autocast_for(self.device, p.precision):
                _, loss = self.model(x, y)
            loss = loss / p.accum
            if self.scaler:
                self.scaler.scale(loss).backward()
            else:
                loss.backward()
            total += loss.detach()
        if self.scaler:
            self.scaler.unscale_(self.optimizer)
        gnorm = torch.nn.utils.clip_grad_norm_(self.raw.parameters(), p.grad_clip)
        loss_value = float(total)
        gnorm_value = float(gnorm)
        if self.scaler:
            self.scaler.step(self.optimizer)  # skips the step by itself if gradients overflowed
            self.scaler.update()
        elif math.isfinite(gnorm_value) and math.isfinite(loss_value):
            self.optimizer.step()
        # (non-finite without a scaler: the step is skipped and _check_health rolls back)
        return loss_value, gnorm_value

    def _check_health(self, loss: float, gnorm: float) -> str | None:
        """Returns a reason string if the loss is NaN or suddenly exploded."""
        if not math.isfinite(loss):
            return "the loss became NaN"
        if not self.scaler and not math.isfinite(gnorm):
            return "the gradients became NaN"
        recent = self.state.recent_losses
        if self.state.step > self.plan.warmup_steps and len(recent) >= 20:
            med = statistics.median(recent[-50:])
            if loss > max(2.0 * med, med + 2.0):
                return f"the loss jumped from about {med:.2f} to {loss:.2f}"
        return None

    def _roll_back(self, reason: str, say) -> bool:
        """Go back to the last good checkpoint and halve the learning rate."""
        self.state.nan_restarts += 1
        restarts = self.state.nan_restarts
        if restarts > 3:
            return False
        scale = self.state.lr_scale * 0.5
        full, _ = self.store.load_full()
        if full is None:
            return False
        self.raw.load_state_dict(full["model"])
        self.optimizer.load_state_dict(full["optimizer"])
        self.stream.load_state(full["stream"])
        set_rng_state(full["rng"])
        self.state = TrainState.from_dict(full["train"])
        self.state.lr_scale = min(self.state.lr_scale, scale)
        self.state.nan_restarts = restarts
        say(f"Training became unstable ({reason}); went back to step {fmt_int(self.state.step)} and halved "
            f"the learning rate (try {restarts} of 3).")
        return True

    # ------------------------------------------------------------------ the loop
    def _log_row(self, writer, loss, val, lr, tps) -> None:
        tpw = self.info.get("tokens_per_word") or 0
        words = self.state.tokens_seen / tpw if tpw else ""
        writer.writerow([self.state.step, f"{self.state.train_seconds:.1f}", self.state.tokens_seen,
                         f"{words:.0f}" if words != "" else "", f"{loss:.5f}",
                         "" if val is None else f"{val:.5f}", f"{lr:.3e}", f"{tps:.1f}",
                         self.plan.micro_batch, self.plan.accum])

    def tokens_per_second(self) -> float:
        if len(self._speed) < 2:
            return 0.0
        (t0, n0), (t1, n1) = self._speed[0], self._speed[-1]
        return (n1 - n0) / (t1 - t0) if t1 > t0 else 0.0

    def seconds_per_step(self) -> float:
        tps = self.tokens_per_second()
        return self.plan.tokens_per_step / tps if tps > 0 else 0.0

    def run(self, say: Callable[[str], None]) -> str:
        """Train until a stop condition. Returns the outcome:
        finished, early_stop, hours, stopped, fast_stop, unstable."""
        c = self.controls
        p = self.plan
        new_log = not self.log_path.exists()
        self.log_path.parent.mkdir(parents=True, exist_ok=True)
        log_file = open(self.log_path, "a", newline="", encoding="utf-8")
        writer = csv.writer(log_file)
        if new_log:
            writer.writerow(["step", "train_seconds", "tokens_seen", "words_seen", "train_loss", "val_loss",
                             "learning_rate", "tokens_per_second", "micro_batch", "accum"])
        session_start = time.monotonic()
        last_tick = time.monotonic()
        last_wall = last_tick
        last_flush = last_tick
        self._speed.append((last_tick, self.state.tokens_seen))
        if self.state.step == 0 and not self.store.path("latest.pt").exists():
            self.save()                                  # a known-good starting point for rollbacks
        if self.state.last_val is None:
            v = self.evaluate()
            if v is not None:
                self.state.last_val = v
                self.state.first_val = v
                self.state.val_history.append([self.state.step, v])
            self.make_sample()
        c.training_active = True
        outcome = "stopped"
        loss_ema = None
        try:
            self.screen.start(self)
            while True:
                # ---- flags set by keys, /stop, Ctrl+C and the window-close handler
                if c.emergency.is_set():
                    outcome = "emergency"
                    break
                if c.stop_requested:
                    self._announce_stop()
                    outcome = "fast_stop" if c.fast_stop else "stopped"
                    break
                if c.messages:
                    while c.messages:
                        self.screen.print(c.messages.popleft())
                if c.paused:
                    self.state.run_seconds += time.monotonic() - last_wall
                    self._pause_loop(say)
                    last_wall = time.monotonic()
                    last_tick = time.monotonic()
                    self._speed.clear()
                    self._speed.append((last_tick, self.state.tokens_seen))
                    continue
                if c.save_requested:
                    c.save_requested = False
                    self.save("S")
                    self.screen.print(f"Checkpoint saved (step {fmt_int(self.state.step)})")
                if c.sample_requested:
                    c.sample_requested = False
                    self.make_sample()
                    self.screen.print(f"Sample: {self.last_sample}")
                if self.state.step >= p.total_steps:
                    outcome = "finished"
                    break
                if self.hours_limit is not None and time.monotonic() - session_start >= self.hours_limit * 3600:
                    outcome = "hours"
                    break

                # ---- one training step
                res = self._train_step()
                if res is None:
                    continue                      # stopped in the middle of the step: undone
                loss, gnorm = res
                now = time.monotonic()
                problem = self._check_health(loss, gnorm)
                if problem:
                    if not self._roll_back(problem, self.screen.print):
                        outcome = "unstable"
                        break
                    continue
                self.state.step += 1
                self.state.tokens_seen += p.tokens_per_step
                self.state.train_seconds += now - last_tick
                self.state.run_seconds += now - last_wall
                last_tick = last_wall = now
                self.state.recent_losses = (self.state.recent_losses + [loss])[-50:]
                self.losses_this_session.append((self.state.step, loss))
                loss_ema = loss if loss_ema is None else 0.9 * loss_ema + 0.1 * loss
                self._speed.append((now, self.state.tokens_seen))
                while len(self._speed) > 2 and now - self._speed[0][0] > 60:
                    self._speed.popleft()

                # ---- validation every ~2% of a pass
                val = None
                if self.state.step % p.val_interval == 0 or self.state.step == p.total_steps:
                    val = self.evaluate()
                    if val is not None:
                        self.state.last_val = val
                        self.state.val_history.append([self.state.step, val])
                        if val < self.state.best_val:
                            self.state.best_val = val
                            self.state.best_step = self.state.step
                            self.state.bad_checks = 0
                            self.save_best()
                            self.save("best")
                        else:
                            self.state.bad_checks += 1
                    self.make_sample()
                    last_tick = time.monotonic()  # evaluation time is not training time
                self._log_row(writer, loss, val, self.lr_now(), self.tokens_per_second())
                if now - last_flush > 5:
                    log_file.flush()
                    last_flush = now
                if val is not None and self.state.bad_checks >= p.patience:
                    outcome = "early_stop"
                    break
                if time.monotonic() - self.last_save_time >= self.autosave_seconds:
                    self.save("auto")
                self.screen.tick(self, loss_ema)
        except BaseException:
            c.training_active = False
            self.screen.stop()
            raise
        finally:
            log_file.flush()
            log_file.close()

        c.training_active = False
        if outcome == "emergency":
            # Window closing: only the quick save, then leave. The zip is made at the next start.
            try:
                self.save_emergency()
            finally:
                c.emergency_done.set()
                self.screen.stop()
            raise EmergencyExit()
        try:
            if outcome != "unstable":
                self.save(outcome)
                self.screen.print(f"Checkpoint saved (step {fmt_int(self.state.step)})")
        finally:
            self.screen.stop()
        return outcome

    def _pause_loop(self, say) -> None:
        c = self.controls
        self._sync()
        if self.device == "cuda":
            torch.cuda.empty_cache()
        what = "the GPU is idle" if self.device == "cuda" else "the CPU is idle"
        self.screen.print(f"Paused: {what}. Press P to continue.")
        while c.paused and not c.stop_requested and not c.emergency.is_set():
            if c.save_requested:
                c.save_requested = False
                self.save("S")
                self.screen.print(f"Checkpoint saved (step {fmt_int(self.state.step)})")
            self.screen.tick(self, None, paused=True)
            time.sleep(0.1)
        if not c.stop_requested and not c.emergency.is_set():
            self.screen.print("Continuing.")
