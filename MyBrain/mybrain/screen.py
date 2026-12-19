"""The live training screen: one fixed panel, redrawn at most 4 times per second.

The panel is drawn from the main thread between training steps. It never draws more often
than every 0.25 s, and it waits 100x as long as the last drawing took, so drawing can use at
most about 1% of the time.
"""
from __future__ import annotations

import time

import psutil

from .common import fmt_ago, fmt_clock, fmt_count, fmt_int


def _bar(fraction: float, width: int = 28) -> str:
    fraction = min(1.0, max(0.0, fraction))
    filled = int(round(fraction * width))
    return "[" + "#" * filled + "-" * (width - filled) + "]"


class _Base:
    def __init__(self):
        self.trend_points: list[tuple[int, float]] = []

    def trend(self, step: int, ema: float | None, total_steps: int = 0) -> str:
        """Compare the smoothed loss now with its value at least 2% of the run earlier."""
        if ema is None:
            return ""
        if not self.trend_points or self.trend_points[-1][0] != step:
            self.trend_points.append((step, ema))
            self.trend_points = self.trend_points[-2000:]
        gap = max(10, total_steps // 50)
        old = None
        for s, v in reversed(self.trend_points):
            if step - s >= gap:
                old = v
                break
        if old is None:
            return "measuring"
        change = (ema - old) / max(1e-9, old)
        if change < -0.005:
            return "falling"
        if change > 0.005:
            return "rising"
        return "flat"

    @staticmethod
    def memory_line(trainer) -> tuple[str, str]:
        if trainer.device == "cuda":
            import torch
            free, total = torch.cuda.mem_get_info()
            used = total - free
            return "GPU memory", f"{used / 1024 ** 3:.1f} / {total / 1024 ** 3:.1f} GB"
        rss = psutil.Process().memory_info().rss
        total = psutil.virtual_memory().total
        return "RAM used", f"{rss / 1024 ** 3:.1f} / {total / 1024 ** 3:.1f} GB (CPU training)"

    @staticmethod
    def time_left(trainer) -> str:
        sps = trainer.seconds_per_step()
        if sps <= 0:
            return "time left: measuring"
        left = (trainer.plan.total_steps - trainer.state.step) * sps
        return f"time left about {fmt_clock(left)}"


class LiveScreen(_Base):
    def __init__(self, console):
        super().__init__()
        self.console = console
        self.live = None
        self.next_due = 0.0
        self.render_seconds = 0.0
        self.render_count = 0
        self.loss_ema = None
        self.trainer = None
        self.paused = False

    def start(self, trainer) -> None:
        from rich.live import Live
        self.trainer = trainer
        self.live = Live(self._render(trainer, None, False), console=self.console, auto_refresh=False,
                         transient=False, redirect_stdout=False, redirect_stderr=False)
        self.live.start()
        self.next_due = 0.0

    def tick(self, trainer, loss_ema, paused: bool = False) -> None:
        if loss_ema is not None:
            self.loss_ema = loss_ema
        now = time.monotonic()
        if loss_ema is not None:
            self.trend(trainer.state.step, loss_ema, trainer.plan.total_steps)
        self.paused = paused
        if self.live is None or now < self.next_due:
            return
        t0 = time.perf_counter()
        self.live.update(self._render(trainer, self.loss_ema, paused), refresh=True)
        dt = time.perf_counter() - t0
        self.render_seconds += dt
        self.render_count += 1
        self.next_due = now + max(0.25, 100 * dt)

    def print(self, message: str) -> None:
        (self.live.console if self.live else self.console).print(message, markup=False, highlight=False)

    def stop(self) -> None:
        if self.live is not None:
            try:
                if self.trainer is not None:   # leave the final numbers on screen
                    self.live.update(self._render(self.trainer, self.loss_ema, False), refresh=True)
                self.live.stop()
            finally:
                self.live = None

    def _render(self, tr, loss_ema, paused):
        from rich.panel import Panel
        from rich.table import Table
        from rich.text import Text

        st, plan, info, c = tr.state, tr.plan, tr.info, tr.controls
        frac = st.step / max(1, plan.total_steps)
        tpw = info.get("tokens_per_word") or 0
        words = st.tokens_seen / tpw if tpw else 0
        tps = tr.tokens_per_second()
        trend = self.trend(st.step, loss_ema, plan.total_steps)

        head = Table.grid(expand=True)
        head.add_column(ratio=1)
        head.add_column(justify="right")
        status = "PAUSED" if paused else f"running {fmt_clock(st.run_seconds)}"
        head.add_row(Text(f"Training {info['name']} ({info['size']}, {fmt_count(info['params'])})", style="bold"),
                     Text(status, style="yellow" if paused else ""))
        head.add_row(Text(f"{_bar(frac)} {frac * 100:.0f}%"), Text(self.time_left(tr)))

        g = Table.grid(padding=(0, 2))
        g.add_column(min_width=15)
        g.add_column(min_width=22)
        g.add_column()
        g.add_row("Step", f"{fmt_int(st.step)} / {fmt_int(plan.total_steps)}", "")
        pass_no = min(plan.max_passes, getattr(tr.stream, "pass_idx", 0) + 1)
        planned = plan.total_steps * plan.tokens_per_step / tpw if tpw else 0
        g.add_row("Words learned", f"{fmt_count(words)} / {fmt_count(planned)}",
                  f"pass {pass_no} of {plan.max_passes} over {fmt_count(info.get('text_words', 0))} words")
        if tps > 0:
            g.add_row("Speed", f"{fmt_int(tps)} tokens/s", f"{fmt_int(tps / tpw) if tpw else '?'} words/s")
        else:
            g.add_row("Speed", "measuring", "")
        g.add_row("Training loss", f"{loss_ema:.3f}" if loss_ema is not None else "-", trend)
        if st.last_val is not None:
            best = f"best {st.best_val:.3f} at step {fmt_int(st.best_step)}" if st.best_step >= 0 else ""
            g.add_row("Validation loss", f"{st.last_val:.3f}", best)
        else:
            g.add_row("Validation loss", "-", "")
        label, value = self.memory_line(tr)
        g.add_row(label, value, "")
        g.add_row("Last save", fmt_ago(time.monotonic() - tr.last_save_time), "")

        parts = [head, g]
        if tr.last_sample:
            sample = tr.last_sample.replace("\n", " ")
            if len(sample) > 110:
                sample = sample[:110] + " ..."
            parts.append(Text(f'Sample: "{sample}"', style="italic"))
        if c.stop_requested:
            parts.append(Text("Stopping after this step...", style="bold yellow"))
        if c.command_buffer is not None:
            parts.append(Text(f"> {c.command_buffer}", style="bold"))
        if c.help_visible:
            parts.append(Text(
                "C: stop, save and make the zip     C twice within 2 s: save only (zip at next start)\n"
                "P: pause / continue                S: save a checkpoint now\n"
                "T: write a sample now              H: hide this help\n"
                "You can also type /stop, /exit, /pause, /save or /sample and press Enter.", style="dim"))
        parts.append(Text("[C] stop  [P] pause  [S] save  [T] sample  [H] help", style="cyan"))
        from rich.console import Group
        return Panel(Group(*parts), border_style="yellow" if paused else "green")


class PlainScreen(_Base):
    """For when the output is not a terminal (logs, tests): a status line every 30 s."""

    def __init__(self, write=print, every: float = 30.0):
        super().__init__()
        self.write = write
        self.every = every
        self.next_due = 0.0
        self.lines: list[str] = []

    def start(self, trainer) -> None:
        self.next_due = time.monotonic() + self.every

    def tick(self, trainer, loss_ema, paused: bool = False) -> None:
        now = time.monotonic()
        if now < self.next_due:
            return
        self.next_due = now + self.every
        st = trainer.state
        val = f"{st.last_val:.3f}" if st.last_val is not None else "-"
        loss = f"{loss_ema:.3f}" if loss_ema is not None else "-"
        self.print(f"step {fmt_int(st.step)}/{fmt_int(trainer.plan.total_steps)}  loss {loss}  val {val}  "
                   f"{fmt_int(trainer.tokens_per_second())} tokens/s  {self.time_left(trainer)}")

    def print(self, message: str) -> None:
        self.lines.append(message)
        if self.write:
            self.write(message)

    def stop(self) -> None:
        pass
