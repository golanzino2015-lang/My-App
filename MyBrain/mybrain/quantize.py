"""Weight compression for exported brains.

* 8 bit: symmetric int8 with one float32 scale per output row.
  Error per value is at most scale/2 = max|row| / 254.
* 4 bit: groups of 32 values along each row, each group with its own float16 scale,
  values -7..7 packed two per byte. Error per value is at most about max|group| / 14.
* Normalization weights (1-D) are kept in 16 bit (float16).
"""
from __future__ import annotations

import numpy as np
import torch

GROUP = 32


def quantize_int8_rows(w: torch.Tensor) -> tuple[np.ndarray, np.ndarray]:
    """w: [rows, cols] float. Returns (int8 [rows, cols], float32 scales [rows])."""
    w = w.detach().float().cpu()
    absmax = w.abs().amax(dim=1).clamp(min=1e-12)
    scale = absmax / 127.0
    q = torch.round(w / scale[:, None]).clamp(-127, 127).to(torch.int8)
    return q.numpy(), scale.numpy().astype(np.float32)


def dequantize_int8_rows(q: np.ndarray, scale: np.ndarray) -> torch.Tensor:
    return torch.from_numpy(q.astype(np.float32) * scale[:, None].astype(np.float32))


def quantize_int4_groups(w: torch.Tensor) -> tuple[np.ndarray, np.ndarray, int]:
    """w: [rows, cols]. Returns (packed uint8 [rows, padded_cols/2], float16 scales [rows, groups], cols)."""
    w = w.detach().float().cpu()
    rows, cols = w.shape
    padded = ((cols + GROUP - 1) // GROUP) * GROUP
    if padded != cols:
        w = torch.cat([w, torch.zeros(rows, padded - cols)], dim=1)
    g = w.view(rows, padded // GROUP, GROUP)
    absmax = g.abs().amax(dim=2).clamp(min=1e-12)
    scale16 = (absmax / 7.0).to(torch.float16)
    scale = scale16.float().clamp(min=1e-12)          # use the stored (rounded) scale to quantize
    q = torch.round(g / scale[:, :, None]).clamp(-7, 7).to(torch.int16) + 8   # 1..15
    q = q.view(rows, padded).to(torch.uint8)
    packed = (q[:, 0::2] | (q[:, 1::2] << 4)).numpy()
    return packed, scale16.numpy(), cols


def dequantize_int4_groups(packed: np.ndarray, scale: np.ndarray, cols: int) -> torch.Tensor:
    p = torch.from_numpy(packed.astype(np.uint8))
    rows = p.shape[0]
    low = (p & 0x0F).to(torch.int16) - 8
    high = (p >> 4).to(torch.int16) - 8
    q = torch.stack([low, high], dim=2).view(rows, -1).float()      # [rows, padded]
    groups = q.shape[1] // GROUP
    s = torch.from_numpy(scale.astype(np.float32))                   # [rows, groups]
    w = (q.view(rows, groups, GROUP) * s[:, :, None]).view(rows, -1)
    return w[:, :cols].contiguous()


def max_error_bound(w: torch.Tensor, bits: int) -> torch.Tensor:
    """The largest error each value may have after quantization (used by the tests)."""
    w = w.detach().float()
    if bits == 8:
        return (w.abs().amax(dim=1, keepdim=True) / 127.0 / 2.0).expand_as(w) + 1e-7
    rows, cols = w.shape
    padded = ((cols + GROUP - 1) // GROUP) * GROUP
    wp = torch.cat([w, torch.zeros(rows, padded - cols)], dim=1) if padded != cols else w
    g = wp.view(rows, -1, GROUP).abs().amax(dim=2, keepdim=True) / 7.0
    # float16 rounding of the scale adds at most 7 * scale * 2^-11 per value.
    bound = g / 2.0 + 7 * g * (2 ** -10)
    return bound.expand(rows, padded // GROUP, GROUP).reshape(rows, padded)[:, :cols] + 1e-6
