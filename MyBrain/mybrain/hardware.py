"""PC detection and limits: GPU, memory, disk, number formats, and the automatic size choice."""
from __future__ import annotations

import shutil
import time
from dataclasses import dataclass
from pathlib import Path

import psutil
import torch

from .common import fmt_count, fmt_duration
from .model import SIZE_ORDER, ModelConfig, count_parameters

DAY = 24 * 3600
# Share of the measured matrix-multiply speed that real training reaches. Only used for the
# automatic size choice and labelled as an estimate; the real speed is measured in stage 5.
TRAINING_EFFICIENCY = 0.35
ASSUMED_TOKENS_PER_WORD = 1.35   # before our tokenizer exists; replaced by the measured ratio later


@dataclass
class Hardware:
    device: str
    gpu_name: str
    vram_free: int
    vram_total: int
    ram_free: int
    ram_total: int
    disk_free: int
    bf16: bool
    fp16: bool
    cpu_threads: int

    @property
    def precision(self) -> str:
        if self.device == "cuda":
            return "bf16" if self.bf16 else ("fp16" if self.fp16 else "fp32")
        return "fp32"

    def summary_line(self) -> str:
        if self.device == "cuda":
            return f"GPU: {self.gpu_name}, {self.vram_free / 1024 ** 3:.1f}/{self.vram_total / 1024 ** 3:.1f} GB free"
        return "GPU: none found, CPU only, training will be slow"


def detect(root: Path) -> Hardware:
    vm = psutil.virtual_memory()
    disk = shutil.disk_usage(str(root))
    threads = torch.get_num_threads()
    if torch.cuda.is_available():
        try:
            free, total = torch.cuda.mem_get_info()
            name = torch.cuda.get_device_name(0)
            bf16 = bool(torch.cuda.is_bf16_supported())
            major, minor = torch.cuda.get_device_capability(0)
            fp16 = (major, minor) >= (5, 3)
            return Hardware("cuda", name, free, total, vm.available, vm.total, disk.free, bf16, fp16, threads)
        except RuntimeError:
            pass  # driver problem: fall back to the CPU
    return Hardware("cpu", "", 0, 0, vm.available, vm.total, disk.free, False, False, threads)


def measure_flops(hw: Hardware, seconds: float = 0.6) -> float:
    """Measure matrix-multiply speed (floating point operations per second)."""
    if hw.device == "cuda":
        n = 2048
        dtype = torch.bfloat16 if hw.precision == "bf16" else (torch.float16 if hw.precision == "fp16" else torch.float32)
    else:
        n = 768
        dtype = torch.float32
    a = torch.randn(n, n, device=hw.device, dtype=dtype)
    b = torch.randn(n, n, device=hw.device, dtype=dtype)
    for _ in range(3):
        a @ b
    if hw.device == "cuda":
        torch.cuda.synchronize()
    iters = 0
    t0 = time.perf_counter()
    while True:
        a @ b
        iters += 1
        if iters % 5 == 0:
            if hw.device == "cuda":
                torch.cuda.synchronize()
            if time.perf_counter() - t0 >= seconds:
                break
    dt = time.perf_counter() - t0
    return 2 * n ** 3 * iters / dt


def activation_bytes(cfg: ModelConfig, precision: str) -> int:
    """Rough memory for one training sequence (activations kept for the backward pass)."""
    width = 2 if precision in ("bf16", "fp16") else 4
    per_layer = cfg.context * cfg.dim * 17 * width + cfg.context * cfg.ffn_hidden * 3 * width
    logits = cfg.context * cfg.vocab_size * (width + 8)
    return cfg.n_layers * per_layer + logits


def state_bytes(cfg: ModelConfig) -> int:
    """Weights, gradients and two AdamW moments, all float32."""
    return count_parameters(cfg) * 16


def fits_memory(cfg: ModelConfig, hw: Hardware, min_batch: int = 2) -> bool:
    need = state_bytes(cfg) + min_batch * activation_bytes(cfg, hw.precision)
    if hw.device == "cuda":
        return need <= 0.9 * hw.vram_free
    return need <= 0.5 * hw.ram_free


def estimated_seconds(cfg: ModelConfig, tokens: float, flops: float) -> float:
    """Time to train on `tokens` tokens (estimate from the measured matrix speed)."""
    per_token = 6 * count_parameters(cfg) + 12 * cfg.n_layers * cfg.dim * cfg.context
    return per_token * tokens / max(1.0, flops * TRAINING_EFFICIENCY)


def disk_needed(words: int, size: str, have_text: bool = False) -> int:
    """Bytes of disk needed for text, tokens, checkpoints and the zip (estimate)."""
    cfg = ModelConfig.for_size(size)
    params = count_parameters(cfg)
    text = 0 if have_text else words * 14          # download cache + cleaned documents
    tokens = int(words * ASSUMED_TOKENS_PER_WORD * 2)
    checkpoints = params * (12 * 3 + 8)            # latest, previous, one being written, best, quick save
    return text + tokens + checkpoints + params * 2 + (200 << 20)


def auto_size(hw: Hardware, tokens: float, flops: float, passes: int) -> tuple[str, str]:
    """The biggest size that fits in memory, suits the amount of text, and should finish in a day."""
    where = (f"{hw.vram_free / 1024 ** 3:.1f} GB of free VRAM" if hw.device == "cuda"
             else f"{hw.ram_free / 1024 ** 3:.1f} GB of free RAM")
    reasons = []
    for size in reversed(SIZE_ORDER):
        cfg = ModelConfig.for_size(size)
        params = count_parameters(cfg)
        if not fits_memory(cfg, hw):
            reasons.append(f"{size} does not fit in {where}")
            continue
        if tokens < params and size != "tiny":
            reasons.append(f"{size} ({fmt_count(params)}) is too big for {fmt_count(tokens)} tokens of text")
            continue
        secs = estimated_seconds(cfg, tokens * passes, flops)
        if secs > DAY and size != "tiny":
            reasons.append(f"{size} would need about {fmt_duration(secs)} here (estimate)")
            continue
        why = f"picked {size}: the biggest size that fits in {where}, suits {fmt_count(tokens)} tokens of text " \
              f"and should finish within a day"
        if reasons:
            why += f" ({reasons[0]})"
        return size, why
    return "tiny", "picked tiny: it is the smallest size"
