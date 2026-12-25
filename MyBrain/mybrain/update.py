"""/update: download the newest MyBrain program files and replace the old ones.

Your own things are never touched: data/ (your text and the teachers' conversations), runs/,
brains/, logs/, cache/, .venv/ and settings.json. After updating, MyBrain closes; open it again
(MyBrain.exe installs new packages by itself if requirements.txt changed).
"""
from __future__ import annotations

import io
import os
import shutil
import urllib.request
import zipfile
from pathlib import Path, PurePosixPath

from .common import UserError, fmt_bytes, log_error

ZIP_URL = "https://github.com/golanzino2015-lang/My-App/archive/refs/heads/claude/friendly-thompson-qiwod4.zip"
KEEP = {"data", "runs", "brains", "logs", "cache", ".venv", "settings.json", "DATA_SOURCES.md"}
MAX_ZIP = 200 * 1024 ** 2


def program_files(z: zipfile.ZipFile) -> dict[str, zipfile.ZipInfo]:
    """The MyBrain/ files inside the downloaded zip, by path relative to the MyBrain folder."""
    out = {}
    for info in z.infolist():
        if info.is_dir():
            continue
        parts = PurePosixPath(info.filename).parts
        if len(parts) < 3 or parts[1] != "MyBrain":
            continue
        rel = parts[2:]
        if any(p in ("..", "") or ":" in p or p.startswith("/") for p in rel):
            raise UserError("The downloaded update has a file with a strange name, so it was not used.")
        if rel[0] in KEEP or rel[0] == "__pycache__" or "__pycache__" in rel:
            continue
        out["/".join(rel)] = info
    return out


def apply_update(root: Path, data: bytes, say) -> tuple[int, bool]:
    """Write the changed program files. Returns (files changed, requirements changed)."""
    try:
        z = zipfile.ZipFile(io.BytesIO(data))
    except zipfile.BadZipFile:
        raise UserError("The downloaded update is damaged; try /update again.")
    files = program_files(z)
    if "brain.py" not in files or "mybrain/app.py" not in files:
        raise UserError("The downloaded update does not contain MyBrain; nothing was changed.")
    changed, req_changed = 0, False
    for rel, info in sorted(files.items()):
        new = z.read(info)
        target = root / Path(*rel.split("/"))
        if target.exists() and target.read_bytes() == new:
            continue
        target.parent.mkdir(parents=True, exist_ok=True)
        if rel == "MyBrain.exe":
            # The starter is running right now; Windows allows renaming it but not overwriting it.
            old = target.with_name("MyBrain.old.exe")
            try:
                if old.exists():
                    old.unlink()
                if target.exists():
                    target.rename(old)
            except OSError:
                say("  MyBrain.exe is in use and was not updated; it still works.")
                continue
        tmp = target.with_name(target.name + ".update-tmp")
        tmp.write_bytes(new)
        os.replace(tmp, target)
        changed += 1
        req_changed |= rel == "requirements.txt"
    return changed, req_changed


def update_program(app) -> bool:
    """Returns True if MyBrain should close (files were changed)."""
    root = app.paths.root
    if (root / ".git").exists() or (root.parent / ".git").exists():
        raise UserError("This MyBrain folder is a git checkout; update it with git pull instead.")
    app.say("Downloading the newest MyBrain ...")
    try:
        req = urllib.request.Request(ZIP_URL, headers={"User-Agent": "MyBrain-update"})
        with urllib.request.urlopen(req, timeout=60) as r:
            data = r.read(MAX_ZIP + 1)
    except Exception as exc:
        log_error("/update download", exc)
        raise UserError("Could not download the update; check your internet connection and try /update again.")
    if len(data) > MAX_ZIP:
        raise UserError("The update is unexpectedly large, so it was not used.")
    app.say(f"  Downloaded {fmt_bytes(len(data))}.")
    changed, req_changed = apply_update(root, data, app.say)
    for folder in (root / "mybrain", root / "tests"):
        for leftover in folder.rglob("__pycache__"):
            shutil.rmtree(leftover, ignore_errors=True)
    if not changed:
        app.say("MyBrain is already up to date.")
        return False
    app.say(f"Updated {changed} file{'s' if changed != 1 else ''}. Your brains, text, conversations and settings were kept.")
    if req_changed:
        app.say("The new version needs new packages: open MyBrain.exe (or START.bat) again and it installs them by itself.")
    else:
        app.say("Open MyBrain.exe (or START.bat) again to use the new version.")
    return True
