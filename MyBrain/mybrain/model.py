"""The transformer: a small decoder-only language model, written from scratch.

Shape names used in the comments:
    B  = batch size (how many text pieces at once)
    T  = number of tokens in each piece (time steps)
    C  = model width ("dim")
    H  = number of attention heads
    D  = width of one head (C // H)
    V  = vocabulary size
"""
from __future__ import annotations

import math
from dataclasses import asdict, dataclass

import torch
import torch.nn as nn
import torch.nn.functional as F

# The four brain sizes from the spec, plus xl (about 1 billion parameters, for GPUs with 32 GB
# like the RTX 5090), added later on request. Parameter counts are calculated, not taken from here.
SIZES: dict[str, dict] = {
    "tiny": dict(dim=128, n_layers=4, n_heads=4, vocab_size=4096, context=256),
    "small": dict(dim=320, n_layers=6, n_heads=5, vocab_size=8192, context=512),
    "medium": dict(dim=512, n_layers=8, n_heads=8, vocab_size=16384, context=512),
    "large": dict(dim=768, n_layers=12, n_heads=12, vocab_size=16384, context=1024),
    "xl": dict(dim=2048, n_layers=19, n_heads=16, vocab_size=32768, context=2048),
}
SIZE_ORDER = ["tiny", "small", "medium", "large", "xl"]


@dataclass
class ModelConfig:
    dim: int
    n_layers: int
    n_heads: int
    vocab_size: int
    context: int
    dropout: float = 0.0
    rope_base: float = 10000.0
    norm_eps: float = 1e-5

    @property
    def head_dim(self) -> int:
        return self.dim // self.n_heads

    @property
    def ffn_hidden(self) -> int:
        # About 8/3 of the width, rounded up to a multiple of 64.
        hidden = math.ceil(8 * self.dim / 3)
        return ((hidden + 63) // 64) * 64

    def to_dict(self) -> dict:
        return asdict(self)

    @classmethod
    def from_dict(cls, d: dict) -> "ModelConfig":
        fields = {k: d[k] for k in cls.__dataclass_fields__ if k in d}
        return cls(**fields)

    @classmethod
    def for_size(cls, size: str, dropout: float = 0.0) -> "ModelConfig":
        return cls(**SIZES[size], dropout=dropout)


def count_parameters(cfg: ModelConfig) -> int:
    """Exact parameter count from the config (the output layer shares the embedding)."""
    c, f = cfg.dim, cfg.ffn_hidden
    per_layer = 4 * c * c + 3 * c * f + 2 * c  # attention, SwiGLU, two norms
    return cfg.vocab_size * c + cfg.n_layers * per_layer + c  # + final norm


class RMSNorm(nn.Module):
    def __init__(self, dim: int, eps: float):
        super().__init__()
        self.eps = eps
        self.weight = nn.Parameter(torch.ones(dim))

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        # Normalize in float32 for stability, then go back to the input type.
        xf = x.float()
        xf = xf * torch.rsqrt(xf.pow(2).mean(-1, keepdim=True) + self.eps)
        return xf.type_as(x) * self.weight


def rotary_tables(head_dim: int, length: int, base: float) -> tuple[torch.Tensor, torch.Tensor]:
    """cos and sin tables, each [length, D/2]."""
    inv_freq = 1.0 / (base ** (torch.arange(0, head_dim, 2, dtype=torch.float32) / head_dim))
    t = torch.arange(length, dtype=torch.float32)
    freqs = torch.outer(t, inv_freq)  # [length, D/2]
    return freqs.cos(), freqs.sin()


def apply_rotary(x: torch.Tensor, cos: torch.Tensor, sin: torch.Tensor) -> torch.Tensor:
    """Rotate pairs of channels by an angle that depends on the position.

    x:   [B, H, T, D]
    cos: [T, D/2], sin: [T, D/2]  (already cut to the positions of these T tokens)
    """
    half = x.shape[-1] // 2
    x1, x2 = x[..., :half], x[..., half:]          # each [B, H, T, D/2]
    cos = cos[None, None, :, :].to(x.dtype)        # [1, 1, T, D/2], broadcast over B and H
    sin = sin[None, None, :, :].to(x.dtype)
    return torch.cat([x1 * cos - x2 * sin, x1 * sin + x2 * cos], dim=-1)  # [B, H, T, D]


class KVCache:
    """Keys and values of earlier tokens, so generation does not recompute them.

    For each layer: k and v of shape [B, H, context, D]. `length` is how many positions
    are filled.
    """

    def __init__(self, cfg: ModelConfig, batch: int, device, dtype):
        shape = (batch, cfg.n_heads, cfg.context, cfg.head_dim)
        self.k = [torch.zeros(shape, device=device, dtype=dtype) for _ in range(cfg.n_layers)]
        self.v = [torch.zeros(shape, device=device, dtype=dtype) for _ in range(cfg.n_layers)]
        self.length = 0
        self.capacity = cfg.context


class Attention(nn.Module):
    def __init__(self, cfg: ModelConfig):
        super().__init__()
        self.n_heads = cfg.n_heads
        self.head_dim = cfg.head_dim
        self.qkv = nn.Linear(cfg.dim, 3 * cfg.dim, bias=False)
        self.proj = nn.Linear(cfg.dim, cfg.dim, bias=False)  # last layer of the residual branch
        self.dropout = cfg.dropout
        self.resid_dropout = nn.Dropout(cfg.dropout)

    def forward(self, x, cos, sin, cache: KVCache | None = None, layer: int = 0, start: int = 0):
        B, T, C = x.shape                                   # x: [B, T, C]
        H, D = self.n_heads, self.head_dim

        q, k, v = self.qkv(x).split(C, dim=2)               # each [B, T, C]
        q = q.view(B, T, H, D).transpose(1, 2)              # [B, H, T, D]
        k = k.view(B, T, H, D).transpose(1, 2)              # [B, H, T, D]
        v = v.view(B, T, H, D).transpose(1, 2)              # [B, H, T, D]

        q = apply_rotary(q, cos, sin)                       # [B, H, T, D]
        k = apply_rotary(k, cos, sin)                       # [B, H, T, D]

        mask = None
        is_causal = True
        if cache is not None:
            # Write this step's keys/values after the ones already stored.
            cache.k[layer][:, :, start:start + T] = k
            cache.v[layer][:, :, start:start + T] = v
            k = cache.k[layer][:, :, :start + T]            # [B, H, S, D] with S = start + T
            v = cache.v[layer][:, :, :start + T]            # [B, H, S, D]
            if start > 0:
                is_causal = False
                if T > 1:
                    # Token i (at absolute position start+i) may see positions 0..start+i.
                    S = start + T
                    rows = torch.arange(T, device=x.device)[:, None] + start   # [T, 1]
                    cols = torch.arange(S, device=x.device)[None, :]           # [1, S]
                    mask = cols <= rows                                        # [T, S] (True = may look)
                # T == 1: the single new token may look at everything stored: no mask.

        y = F.scaled_dot_product_attention(
            q, k, v,                                        # [B, H, T, D], [B, H, S, D], [B, H, S, D]
            attn_mask=mask,
            is_causal=is_causal and mask is None,
            dropout_p=self.dropout if self.training else 0.0,
        )                                                   # y: [B, H, T, D]
        y = y.transpose(1, 2).contiguous().view(B, T, C)    # [B, T, C]
        return self.resid_dropout(self.proj(y))             # [B, T, C]


class SwiGLU(nn.Module):
    def __init__(self, cfg: ModelConfig):
        super().__init__()
        hidden = cfg.ffn_hidden
        self.gate = nn.Linear(cfg.dim, hidden, bias=False)
        self.up = nn.Linear(cfg.dim, hidden, bias=False)
        self.down = nn.Linear(hidden, cfg.dim, bias=False)  # last layer of the residual branch
        self.dropout = nn.Dropout(cfg.dropout)

    def forward(self, x):
        return self.dropout(self.down(F.silu(self.gate(x)) * self.up(x)))


class Block(nn.Module):
    def __init__(self, cfg: ModelConfig):
        super().__init__()
        self.norm1 = RMSNorm(cfg.dim, cfg.norm_eps)
        self.attn = Attention(cfg)
        self.norm2 = RMSNorm(cfg.dim, cfg.norm_eps)
        self.ffn = SwiGLU(cfg)

    def forward(self, x, cos, sin, cache=None, layer=0, start=0):
        x = x + self.attn(self.norm1(x), cos, sin, cache, layer, start)
        x = x + self.ffn(self.norm2(x))
        return x


class Brain(nn.Module):
    def __init__(self, cfg: ModelConfig):
        super().__init__()
        self.cfg = cfg
        self.tok_emb = nn.Embedding(cfg.vocab_size, cfg.dim)
        self.drop = nn.Dropout(cfg.dropout)
        self.blocks = nn.ModuleList([Block(cfg) for _ in range(cfg.n_layers)])
        self.norm = RMSNorm(cfg.dim, cfg.norm_eps)
        self.lm_head = nn.Linear(cfg.dim, cfg.vocab_size, bias=False)
        self.lm_head.weight = self.tok_emb.weight  # output layer shares the embedding weights

        cos, sin = rotary_tables(cfg.head_dim, cfg.context, cfg.rope_base)
        self.register_buffer("rope_cos", cos, persistent=False)
        self.register_buffer("rope_sin", sin, persistent=False)
        self.reset_parameters()

    def reset_parameters(self) -> None:
        std = 0.02
        branch_std = std / math.sqrt(2 * self.cfg.n_layers)
        for name, p in self.named_parameters():
            if p.dim() == 1:
                nn.init.ones_(p)  # RMSNorm weights
            elif name.endswith("attn.proj.weight") or name.endswith("ffn.down.weight"):
                nn.init.normal_(p, mean=0.0, std=branch_std)
            else:
                nn.init.normal_(p, mean=0.0, std=std)

    def num_parameters(self) -> int:
        return sum(p.numel() for p in self.parameters())  # shared weights are counted once

    def forward(self, idx: torch.Tensor, targets: torch.Tensor | None = None,
                cache: KVCache | None = None):
        """idx: [B, T] token ids. targets: [B, T] ids, -100 = ignore this position.

        Returns (logits [B, T, V], loss or None).
        """
        B, T = idx.shape
        start = cache.length if cache is not None else 0
        if start + T > self.cfg.context:
            raise ValueError(f"sequence of {start + T} tokens is longer than the context {self.cfg.context}")
        cos = self.rope_cos[start:start + T]                # [T, D/2]
        sin = self.rope_sin[start:start + T]                # [T, D/2]

        x = self.drop(self.tok_emb(idx))                    # [B, T, C]
        for i, block in enumerate(self.blocks):
            x = block(x, cos, sin, cache, i, start)         # [B, T, C]
        x = self.norm(x)
        if cache is not None:
            cache.length = start + T

        logits = self.lm_head(x)                            # [B, T, V]
        loss = None
        if targets is not None:
            loss = F.cross_entropy(logits.float().view(-1, logits.size(-1)), targets.reshape(-1),
                                   ignore_index=-100)
        return logits, loss
