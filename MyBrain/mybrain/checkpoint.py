"""Safe saving and resuming.

A checkpoint is written to a temporary file, flushed to disk, and only then renamed into
place, so a crash in the middle of a save never damages the files that already exist.
We keep `latest.pt`, `previous.pt` (the one before) and `best.pt` (weights with the best
validation loss). `emergency.pt` is the quick save made when the window is closed.

All files are read with torch.load(weights_only=True), which refuses pickled code.
"""
from __future__ import annotations

import os
import random
from pathlib import Path

import numpy as np
import torch

from .common import log_error

LATEST, PREVIOUS, BEST, EMERGENCY = "latest.pt", "previous.pt", "best.pt", "emergency.pt"


def _fsync_dir(folder: Path) -> None:
    if os.name == "nt":
        return  # Windows cannot open a folder for fsync; renames there are already durable enough
    try:
        fd = os.open(str(folder), os.O_RDONLY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)
    except OSError:
        pass


def atomic_torch_save(obj, path: Path) -> int:
    """Write obj to path safely. Returns the file size in bytes."""
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    with open(tmp, "wb") as f:
        torch.save(obj, f)
        f.flush()
        os.fsync(f.fileno())
    size = tmp.stat().st_size
    os.replace(tmp, path)
    _fsync_dir(path.parent)
    return size


def safe_load(path: Path) -> dict:
    return torch.load(Path(path), map_location="cpu", weights_only=True)


def rng_state() -> dict:
    st = {"torch": torch.get_rng_state(), "python": random.getstate()}
    if torch.cuda.is_available():
        st["cuda"] = torch.cuda.get_rng_state_all()
    np_state = np.random.get_state()
    st["numpy"] = {"key": torch.from_numpy(np_state[1].astype(np.int64)), "pos": int(np_state[2]),
                   "has_gauss": int(np_state[3]), "gauss": float(np_state[4])}
    return st


def set_rng_state(st: dict) -> None:
    torch.set_rng_state(st["torch"])
    py = st["python"]
    random.setstate((py[0], tuple(py[1]), py[2]))
    if "cuda" in st and torch.cuda.is_available():
        try:
            torch.cuda.set_rng_state_all(st["cuda"])
        except RuntimeError:
            pass  # different number of GPUs than when saved
    if "numpy" in st:
        n = st["numpy"]
        np.random.set_state(("MT19937", n["key"].numpy().astype(np.uint32), n["pos"], n["has_gauss"], n["gauss"]))


class CheckpointStore:
    def __init__(self, folder: Path):
        self.folder = Path(folder)
        self.folder.mkdir(parents=True, exist_ok=True)

    def path(self, name: str) -> Path:
        return self.folder / name

    def save_full(self, state: dict) -> int:
        """Full checkpoint: becomes `latest`, the old latest becomes `previous`."""
        tmp_final = self.path(LATEST + ".new")
        size = atomic_torch_save(state, tmp_final)
        latest = self.path(LATEST)
        if latest.exists():
            os.replace(latest, self.path(PREVIOUS))
        os.replace(tmp_final, latest)
        _fsync_dir(self.folder)
        # A full save makes an older emergency save unnecessary.
        em = self.path(EMERGENCY)
        if em.exists():
            try:
                em.unlink()
            except OSError:
                pass
        return size

    def save_best(self, state: dict) -> int:
        return atomic_torch_save(state, self.path(BEST))

    def save_emergency(self, state: dict) -> int:
        return atomic_torch_save(state, self.path(EMERGENCY))

    def load_full(self, say=None) -> tuple[dict | None, str | None]:
        """Load `latest`, or `previous` if latest is missing or damaged."""
        for name in (LATEST, LATEST + ".new", PREVIOUS):
            p = self.path(name)
            if not p.exists():
                continue
            try:
                st = safe_load(p)
                if not isinstance(st, dict) or "model" not in st or "step" not in st:
                    raise ValueError("not a full checkpoint")
                if name != LATEST and say is not None and self.path(LATEST).exists():
                    say(f"The newest checkpoint was damaged, so the one before it ({name}) was used.")
                return st, name
            except Exception as exc:  # damaged file: try the next one
                log_error(f"loading checkpoint {p}", exc)
        return None, None

    def load_emergency(self) -> dict | None:
        p = self.path(EMERGENCY)
        if not p.exists():
            return None
        try:
            st = safe_load(p)
            return st if isinstance(st, dict) and "model" in st else None
        except Exception as exc:
            log_error(f"loading emergency save {p}", exc)
            return None

    def load_best(self) -> dict | None:
        p = self.path(BEST)
        if not p.exists():
            return None
        try:
            return safe_load(p)
        except Exception as exc:
            log_error(f"loading best checkpoint {p}", exc)
            return None

    def newest_weights(self) -> tuple[dict | None, str | None]:
        """The newest valid weights: emergency save if it is newer than latest."""
        full, name = self.load_full()
        em = self.load_emergency()
        if em is not None and (full is None or em["step"] >= full["step"]):
            return em, EMERGENCY
        return full, name

    def size_on_disk(self) -> int:
        return sum(p.stat().st_size for p in self.folder.glob("*") if p.is_file())
