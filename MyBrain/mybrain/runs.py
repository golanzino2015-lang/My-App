"""Training runs on disk: runs/<name>/run.json keeps the state of every stage."""
from __future__ import annotations

import os
from pathlib import Path

import psutil

from .checkpoint import CheckpointStore
from .common import Paths, check_name, now_iso, read_json, write_json_atomic

FINISHED = "finished"


class Run:
    def __init__(self, paths: Paths, name: str):
        self.paths = paths
        self.name = name
        self.dir = paths.runs / name
        self.file = self.dir / "run.json"
        self.data: dict = read_json(self.file, {}) or {}

    # folders and files
    @property
    def work(self) -> Path: return self.dir / "work"
    @property
    def ckpt_dir(self) -> Path: return self.dir / "checkpoints"
    @property
    def log_csv(self) -> Path: return self.dir / "log.csv"
    @property
    def store(self) -> CheckpointStore: return CheckpointStore(self.ckpt_dir)
    @property
    def zip_path(self) -> Path: return self.paths.brains / f"{self.name}.brain.zip"

    @property
    def exists(self) -> bool:
        return self.file.exists()

    @property
    def kind(self) -> str:
        return self.data.get("kind", "pretrain")

    @property
    def status(self) -> str:
        return self.data.get("status", "new")

    @property
    def unfinished(self) -> bool:
        return self.exists and self.status != FINISHED

    @property
    def stages(self) -> dict:
        return self.data.setdefault("stages", {})

    def percent(self) -> float:
        prog = self.data.get("progress") or {}
        total = prog.get("total_steps") or 0
        return 100.0 * prog.get("step", 0) / total if total else 0.0

    def save(self) -> None:
        self.data["updated"] = now_iso()
        write_json_atomic(self.file, self.data)

    @classmethod
    def create(cls, paths: Paths, name: str, kind: str, options: dict, seed: int) -> "Run":
        check_name(name)
        run = cls(paths, name)
        run.dir.mkdir(parents=True, exist_ok=True)
        run.data = {"name": name, "kind": kind, "status": "preparing", "created": now_iso(),
                    "options": options, "seed": seed, "stages": {}, "export_pending": False}
        run.save()
        return run

    # a lock so a crash check never touches a run another MyBrain window is using
    def lock(self) -> None:
        write_json_atomic(self.dir / "lock.json", {"pid": os.getpid(), "since": now_iso()})

    def unlock(self) -> None:
        try:
            (self.dir / "lock.json").unlink()
        except OSError:
            pass

    def locked_by_other(self) -> bool:
        info = read_json(self.dir / "lock.json")
        if not info:
            return False
        pid = int(info.get("pid", 0))
        if pid == os.getpid() or pid <= 0:
            return False
        try:
            proc = psutil.Process(pid)
            return "python" in proc.name().lower()
        except (psutil.NoSuchProcess, psutil.AccessDenied):
            return False


def list_runs(paths: Paths) -> list[Run]:
    if not paths.runs.exists():
        return []
    runs = [Run(paths, p.name) for p in paths.runs.iterdir() if (p / "run.json").exists()]
    return sorted(runs, key=lambda r: r.data.get("updated", ""), reverse=True)


def unfinished_runs(paths: Paths, kind: str | None = "pretrain") -> list[Run]:
    return [r for r in list_runs(paths) if r.unfinished and (kind is None or r.kind == kind)]


def name_taken(paths: Paths, name: str) -> bool:
    return (paths.runs / name).exists() or (paths.brains / f"{name}.brain.zip").exists()


def auto_name(paths: Paths, base: str = "brain") -> str:
    i = 1
    while name_taken(paths, f"{base}-{i}"):
        i += 1
    return f"{base}-{i}"
