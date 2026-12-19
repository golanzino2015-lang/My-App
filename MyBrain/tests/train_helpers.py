"""Small trainers for tests: a tiny model on random tokens, entirely on the CPU."""
import numpy as np
import torch

from mybrain.checkpoint import CheckpointStore
from mybrain.common import Controls
from mybrain.data import TokenStream
from mybrain.model import Brain, ModelConfig
from mybrain.screen import PlainScreen
from mybrain.trainer import Plan, Trainer


class HookScreen(PlainScreen):
    """A quiet screen that can run a function after every step (to press keys in tests)."""

    def __init__(self, hook=None):
        super().__init__(write=None, every=1e9)
        self.hook = hook

    def tick(self, trainer, loss_ema, paused=False):
        if self.hook and not paused:
            self.hook(trainer)


def tiny_cfg(dropout=0.1):
    return ModelConfig(dim=32, n_layers=2, n_heads=2, vocab_size=64, context=32, dropout=dropout)


def token_data(n_docs=60, seed=0):
    rng = np.random.default_rng(seed)
    docs = [rng.integers(4, 64, size=rng.integers(10, 80)).astype(np.uint16) for _ in range(n_docs)]
    tokens = np.concatenate(docs)
    offsets = np.concatenate([[0], np.cumsum([len(d) for d in docs])]).astype(np.int64)
    return tokens, offsets


def make_trainer(folder, total_steps=12, controls=None, hook=None, micro=4, accum=2, fault_hook=None,
                 val_interval=4, seed=7, dropout=0.1):
    torch.manual_seed(seed)
    cfg = tiny_cfg(dropout)
    model = Brain(cfg)
    tokens, offsets = token_data()
    stream = TokenStream(tokens, offsets, cfg.context, seed)
    vt, _ = token_data(5, seed=99)
    n = (len(vt) - 1) // cfg.context
    val = torch.from_numpy(vt[: n * cfg.context + 1].astype(np.int64))
    val_x = torch.stack([val[i * cfg.context:(i + 1) * cfg.context] for i in range(n)])
    val_y = torch.stack([val[i * cfg.context + 1:(i + 1) * cfg.context + 1] for i in range(n)])
    plan = Plan(micro_batch=micro, accum=accum, seq_len=cfg.context, total_steps=total_steps,
                steps_per_pass=10, max_passes=3, peak_lr=3e-3, warmup_steps=2, val_interval=val_interval,
                patience=100)
    return Trainer(model=model, plan=plan, stream=stream, val_x=val_x, val_y=val_y,
                   store=CheckpointStore(folder), controls=controls or Controls(), screen=HookScreen(hook),
                   device="cpu", info={"name": "t", "size": "tiny", "params": 1, "tokens_per_word": 1.3,
                                       "text_words": 1000},
                   log_path=folder / "log.csv", seed=seed, fault_hook=fault_hook)
