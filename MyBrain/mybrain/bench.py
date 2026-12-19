"""/bench: measure real training speed for every size that fits on this PC."""
from __future__ import annotations

import torch

from .common import fmt_clock, fmt_int, read_json
from .hardware import ASSUMED_TOKENS_PER_WORD, detect, fits_memory
from .model import SIZE_ORDER, ModelConfig, count_parameters

BENCH_WORDS = 50_000_000


class RandomStream:
    """Random tokens with the TokenStream interface (speed does not depend on the text)."""

    def __init__(self, vocab: int, seq_len: int):
        self.vocab, self.seq_len = vocab, seq_len
        self.gen = torch.Generator().manual_seed(0)

    def state(self) -> dict:
        return {}

    def load_state(self, st: dict) -> None:
        pass

    def next_batch(self, batch: int):
        x = torch.randint(0, self.vocab, (batch, self.seq_len + 1), generator=self.gen)
        return x[:, :-1], x[:, 1:]


def measured_tokens_per_word(app) -> tuple[float, bool]:
    from .runs import list_runs
    for run in list_runs(app.paths):
        tm = read_json(run.work / "token_manifest.json")
        if tm and tm.get("tokens_per_word"):
            return float(tm["tokens_per_word"]), True
    return ASSUMED_TOKENS_PER_WORD, False


def run_bench(app) -> list[dict]:
    from rich.table import Table
    from .pipeline import CPU_MICRO_TOKENS, Pipeline
    pipe = Pipeline(app)
    app.controls.reset()
    hw = detect(app.paths.root)
    where = f"GPU {hw.gpu_name} ({hw.precision})" if hw.device == "cuda" else f"CPU ({hw.cpu_threads} threads, fp32)"
    tpw, measured = measured_tokens_per_word(app)
    app.say(f"Measuring real training speed on the {where}. Ctrl+C stops the benchmark.")
    results = []
    for size in SIZE_ORDER:
        cfg = ModelConfig.for_size(size)
        if not fits_memory(cfg, hw):
            app.say(f"  {size}: does not fit in memory on this PC, skipped.")
            continue
        stream = RandomStream(cfg.vocab_size, cfg.context)
        if hw.device == "cuda":
            micro = pipe._find_batch(cfg, hw, 256)
        else:
            micro = 1
            while micro * 2 * cfg.context <= CPU_MICRO_TOKENS:
                micro *= 2
        app.say(f"  {size}: {count_parameters(cfg):,} parameters, batch {micro} x {cfg.context} ...")
        tps = pipe._measure(cfg, hw, stream, micro, compiled=False)
        one_pass = BENCH_WORDS * tpw / tps
        results.append({"size": size, "params": count_parameters(cfg), "batch": micro, "tps": tps,
                        "one_pass_seconds": one_pass})
        app.say(f"  {size}: {fmt_int(tps)} tokens per second")
    if not results:
        return results
    t = Table(box=None, padding=(0, 2))
    for col in ("size", "parameters", "batch", "tokens/s", "50M words, 1 pass", "3 passes"):
        t.add_column(col, justify="left" if col == "size" else "right")
    for r in results:
        t.add_row(r["size"], f"{r['params']:,}", str(r["batch"]), fmt_int(r["tps"]),
                  fmt_clock(r["one_pass_seconds"]), fmt_clock(3 * r["one_pass_seconds"]))
    app.console.print(t)
    note = (f"measured {tpw:.2f} tokens per word from your text" if measured
            else f"assuming {tpw} tokens per word, typical for English with our tokenizer")
    app.say(f"Times are estimates from the measured speed ({note}).")
    return results
