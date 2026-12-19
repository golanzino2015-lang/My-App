"""The small brain zip: writing it, opening it safely, and checking it in a fresh process.

brains/<name>.brain.zip contains:
  weights.bin     quantized weights, starting with an index of names, shapes and offsets
  config.json     model shape
  tokenizer.json  our tokenizer
  stats.json      words learned, steps, passes, losses, training time, hardware
  checksum.txt    SHA-256 of every other file
  format_version  so later versions can still open it

weights.bin layout (little-endian):
  8 bytes  b"MYBRAINW"
  4 bytes  uint32 format version
  8 bytes  uint64 length of the JSON index
  N bytes  JSON index: {"bits": 8|4, "tensors": [{name, shape, kind, offset, nbytes, ...}]}
  padding to a multiple of 64, then the data blocks (each starts at a multiple of 64)
"""
from __future__ import annotations

import hashlib
import json
import os
import struct
import subprocess
import sys
import zipfile
from dataclasses import dataclass
from pathlib import Path

import numpy as np
import torch

from .common import FORMAT_VERSION, UserError
from .model import Brain, ModelConfig, count_parameters
from .quantize import dequantize_int4_groups, dequantize_int8_rows, quantize_int4_groups, quantize_int8_rows

MAGIC = b"MYBRAINW"
ALIGN = 64
MEMBERS = ("weights.bin", "config.json", "tokenizer.json", "stats.json", "checksum.txt", "format_version")
SKIP_TENSORS = {"lm_head.weight"}   # shares its weights with tok_emb.weight


def _decompress_errors() -> tuple:
    errors = []
    for mod, name in (("lzma", "LZMAError"), ("zlib", "error")):
        try:
            errors.append(getattr(__import__(mod), name))
        except ImportError:
            pass
    return tuple(errors)


# Everything that can go wrong while unpacking a damaged zip member.
_UNPACK_ERRORS = (zipfile.BadZipFile, EOFError, OSError, RuntimeError) + _decompress_errors()


def zip_compression() -> int:
    """The strongest standard-library zip compression that works on this Python."""
    try:
        import lzma  # noqa: F401  (only checks that it exists)
        del lzma
        return zipfile.ZIP_LZMA
    except ImportError:
        pass
    try:
        import bz2  # noqa: F401
        del bz2
        return zipfile.ZIP_BZIP2
    except ImportError:
        return zipfile.ZIP_DEFLATED


# ----------------------------------------------------------------------------- weights.bin

def build_weights_bin(state_dict: dict, bits: int) -> bytes:
    if bits not in (4, 8):
        raise UserError("bits must be 8 or 4.")
    entries, blobs = [], []
    offset = 0

    def add_blob(raw: bytes) -> tuple[int, int]:
        nonlocal offset
        pad = (-offset) % ALIGN
        if pad:
            blobs.append(b"\0" * pad)
            offset += pad
        start = offset
        blobs.append(raw)
        offset += len(raw)
        return start, len(raw)

    for name in sorted(state_dict):
        if name in SKIP_TENSORS:
            continue
        t = state_dict[name].detach().float().cpu()
        entry = {"name": name, "shape": list(t.shape)}
        if t.dim() == 1:
            off, n = add_blob(t.to(torch.float16).numpy().tobytes())
            entry.update(kind="f16", offset=off, nbytes=n)
        elif bits == 8:
            q, scale = quantize_int8_rows(t.reshape(t.shape[0], -1))
            off, n = add_blob(q.tobytes())
            soff, sn = add_blob(scale.tobytes())
            entry.update(kind="int8_row", offset=off, nbytes=n, scale_offset=soff, scale_nbytes=sn)
        else:
            packed, scale, cols = quantize_int4_groups(t.reshape(t.shape[0], -1))
            off, n = add_blob(packed.tobytes())
            soff, sn = add_blob(scale.tobytes())
            entry.update(kind="int4_g32", offset=off, nbytes=n, scale_offset=soff, scale_nbytes=sn,
                         cols=cols, packed_cols=packed.shape[1], groups=scale.shape[1])
        entries.append(entry)

    index = json.dumps({"bits": bits, "tensors": entries}, separators=(",", ":")).encode("utf-8")
    head = MAGIC + struct.pack("<IQ", FORMAT_VERSION, len(index)) + index
    head += b"\0" * ((-len(head)) % ALIGN)
    return head + b"".join(blobs)


def parse_weights_bin(data: bytes, cfg: ModelConfig) -> dict:
    if len(data) < 20 or data[:8] != MAGIC:
        raise UserError("weights.bin in this brain zip is not a MyBrain weights file.")
    version, n_index = struct.unpack("<IQ", data[8:20])
    if version > FORMAT_VERSION:
        raise UserError("This brain was made by a newer version of MyBrain; update MyBrain to open it.")
    if n_index > len(data) - 20:
        raise UserError("weights.bin in this brain zip is damaged.")
    index = json.loads(data[20:20 + n_index].decode("utf-8"))
    base = 20 + n_index
    base += (-base) % ALIGN
    out = {}
    for e in index["tensors"]:
        shape = tuple(int(x) for x in e["shape"])
        n_values = int(np.prod(shape)) if shape else 1

        def blob(off_key, len_key):
            start = base + int(e[off_key])
            end = start + int(e[len_key])
            if start < base or end > len(data):
                raise UserError("weights.bin in this brain zip is damaged (a block points outside the file).")
            return data[start:end]

        kind = e["kind"]
        if kind == "f16":
            arr = np.frombuffer(blob("offset", "nbytes"), dtype=np.float16)
            if arr.size != n_values:
                raise UserError("weights.bin in this brain zip is damaged (wrong size).")
            t = torch.from_numpy(arr.astype(np.float32)).view(shape)
        elif kind == "int8_row":
            rows = shape[0]
            q = np.frombuffer(blob("offset", "nbytes"), dtype=np.int8)
            s = np.frombuffer(blob("scale_offset", "scale_nbytes"), dtype=np.float32)
            if q.size != n_values or s.size != rows:
                raise UserError("weights.bin in this brain zip is damaged (wrong size).")
            t = dequantize_int8_rows(q.reshape(rows, -1), s).view(shape)
        elif kind == "int4_g32":
            rows = shape[0]
            packed = np.frombuffer(blob("offset", "nbytes"), dtype=np.uint8)
            s = np.frombuffer(blob("scale_offset", "scale_nbytes"), dtype=np.float16)
            pc, groups, cols = int(e["packed_cols"]), int(e["groups"]), int(e["cols"])
            if packed.size != rows * pc or s.size != rows * groups or rows * cols != n_values:
                raise UserError("weights.bin in this brain zip is damaged (wrong size).")
            t = dequantize_int4_groups(packed.reshape(rows, pc), s.reshape(rows, groups), cols).view(shape)
        else:
            raise UserError(f"weights.bin uses an unknown storage type '{kind}'; update MyBrain.")
        out[e["name"]] = t
    return out


# ----------------------------------------------------------------------------- the zip

def _sha256(b: bytes) -> str:
    return hashlib.sha256(b).hexdigest()


def write_brain_zip(path: Path, state_dict: dict, cfg: ModelConfig, tokenizer_json: str, stats: dict,
                    bits: int) -> int:
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    files = {
        "weights.bin": build_weights_bin(state_dict, bits),
        "config.json": json.dumps(cfg.to_dict(), indent=2).encode("utf-8"),
        "tokenizer.json": tokenizer_json.encode("utf-8"),
        "stats.json": json.dumps(dict(stats, bits=bits), indent=2, ensure_ascii=False).encode("utf-8"),
        "format_version": f"{FORMAT_VERSION}\n".encode("ascii"),
    }
    files["checksum.txt"] = "".join(f"{_sha256(data)}  {name}\n" for name, data in files.items()).encode("ascii")
    tmp = path.with_name(path.name + ".tmp")
    comp = zip_compression()
    with zipfile.ZipFile(tmp, "w", compression=comp, compresslevel=9 if comp != zipfile.ZIP_LZMA else None) as zf:
        for name in MEMBERS:
            zf.writestr(name, files[name])
    with open(tmp, "rb+") as f:
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)
    return path.stat().st_size


def _check_member_name(name: str) -> None:
    bad = (name.startswith("/") or name.startswith("\\") or "\\" in name or ".." in name.split("/")
           or ":" in name or name not in MEMBERS)
    if bad:
        raise UserError(f"This brain zip contains a file with an unsafe or unknown name ('{name}'), so it was not opened.")


def _sane_config(d: dict) -> ModelConfig:
    try:
        cfg = ModelConfig.from_dict(d)
        ok = (1 <= cfg.dim <= 16384 and 1 <= cfg.n_layers <= 256 and 1 <= cfg.n_heads <= cfg.dim
              and cfg.dim % cfg.n_heads == 0 and cfg.head_dim % 2 == 0
              and 8 <= cfg.vocab_size <= 65536 and 8 <= cfg.context <= 65536)
    except (TypeError, ValueError):
        ok = False
    if not ok:
        raise UserError("config.json in this brain zip is not valid, so it was not opened.")
    return cfg


def read_brain_zip(path: Path) -> tuple[dict, ModelConfig, str, dict]:
    """Open a brain zip safely. Returns (state_dict, config, tokenizer json, stats)."""
    path = Path(path)
    if not path.exists():
        raise UserError(f"The file {path} does not exist.")
    try:
        zf = zipfile.ZipFile(path, "r")
    except (zipfile.BadZipFile, OSError) as exc:
        raise UserError(f"{path.name} is not a valid zip file; export it again with /export.") from exc
    with zf:
        infos = zf.infolist()
        names = [i.filename for i in infos]
        for n in names:
            _check_member_name(n)
        if len(set(names)) != len(names):
            raise UserError("This brain zip contains the same file twice, so it was not opened.")
        missing = [m for m in MEMBERS if m not in names]
        if missing:
            raise UserError(f"This brain zip is missing {', '.join(missing)}; export it again with /export.")

        def read(name: str, limit: int) -> bytes:
            info = zf.getinfo(name)
            if info.file_size > limit:
                raise UserError(f"{name} in this brain zip is larger than its config allows, so it was not opened.")
            with zf.open(info) as f:
                data = f.read(limit + 1)
            if len(data) > limit:
                raise UserError(f"{name} in this brain zip is larger than its config allows, so it was not opened.")
            return data

        try:
            cfg_bytes = read("config.json", 1 << 20)
            cfg = _sane_config(json.loads(cfg_bytes.decode("utf-8")))
            n_params = count_parameters(cfg)
            limits = {
                "config.json": 1 << 20,
                "format_version": 64,
                "checksum.txt": 64 << 10,
                "stats.json": 4 << 20,
                "tokenizer.json": 64 << 20,
                # at most 1 byte per value + scales + the index, with room to spare
                "weights.bin": int(n_params * 1.25) + (1 << 20),
            }
            total_limit = sum(limits.values())
            if sum(i.file_size for i in infos) > total_limit:
                raise UserError("This brain zip unpacks to more data than its config allows, so it was not opened.")
            files = {"config.json": cfg_bytes}
            for name in MEMBERS:
                if name not in files:
                    files[name] = read(name, limits[name])
        except _UNPACK_ERRORS as exc:
            raise UserError(f"{path.name} is damaged and could not be unpacked; export it again with /export.") from exc
        except (UnicodeDecodeError, ValueError) as exc:
            if isinstance(exc, UserError):
                raise
            raise UserError(f"{path.name} is damaged and could not be read; export it again with /export.") from exc

    # Check every checksum before using anything.
    sums = {}
    for line in files["checksum.txt"].decode("ascii", errors="replace").splitlines():
        parts = line.split()
        if len(parts) == 2:
            sums[parts[1]] = parts[0]
    for name in MEMBERS:
        if name == "checksum.txt":
            continue
        if sums.get(name) != _sha256(files[name]):
            raise UserError(f"{path.name} is damaged: the checksum of {name} does not match; export it again with /export.")
    version = int(files["format_version"].decode("ascii").strip() or 0)
    if version > FORMAT_VERSION:
        raise UserError("This brain was made by a newer version of MyBrain; update MyBrain to open it.")
    state = parse_weights_bin(files["weights.bin"], cfg)
    stats = json.loads(files["stats.json"].decode("utf-8"))
    return state, cfg, files["tokenizer.json"].decode("utf-8"), stats


@dataclass
class LoadedBrain:
    name: str
    path: Path
    model: Brain
    tokenizer: object
    cfg: ModelConfig
    stats: dict
    device: str


def build_model(state: dict, cfg: ModelConfig, device: str) -> Brain:
    model = Brain(ModelConfig.from_dict(dict(cfg.to_dict(), dropout=0.0)))
    sd = dict(state)
    sd["lm_head.weight"] = sd["tok_emb.weight"]
    try:
        missing, unexpected = model.load_state_dict(sd, strict=False)
    except RuntimeError:  # a tensor has the wrong shape
        missing, unexpected = ["shape"], []
    if missing or unexpected:
        raise UserError("The weights in this brain zip do not match its config; export it again with /export.")
    return model.to(device).eval()


def load_brain(path: Path, device: str = "cpu") -> LoadedBrain:
    from .tokenizer import BrainTokenizer
    state, cfg, tok_json, stats = read_brain_zip(path)
    model = build_model(state, cfg, device)
    tok = BrainTokenizer.from_str(tok_json)
    name = Path(path).name.replace(".brain.zip", "")
    return LoadedBrain(name=name, path=Path(path), model=model, tokenizer=tok, cfg=cfg, stats=stats, device=device)


def peek_brain(path: Path) -> tuple[dict, dict]:
    """Read only config.json and stats.json (fast, for lists). Returns ({}, {}) if unreadable."""
    try:
        with zipfile.ZipFile(path) as zf:
            names = set(zf.namelist())
            if not {"config.json", "stats.json"} <= names:
                return {}, {}
            for n in names:
                _check_member_name(n)
            cfg = json.loads(zf.read("config.json")[: 1 << 20])
            stats = json.loads(zf.read("stats.json")[: 4 << 20])
            return cfg, stats
    except Exception:
        return {}, {}


# ----------------------------------------------------------------------------- quality check

def val_windows(val_tokens: np.ndarray, seq_len: int, max_seqs: int) -> tuple[torch.Tensor, torch.Tensor]:
    """The fixed validation pieces: non-overlapping windows from the start of the val tokens."""
    n = len(val_tokens)
    if n < 3:
        return torch.zeros(0, 1, dtype=torch.long), torch.zeros(0, 1, dtype=torch.long)
    L = min(seq_len, n - 1)
    count = min(max_seqs, (n - 1) // L)
    rows = [np.asarray(val_tokens[i * L: i * L + L + 1], dtype=np.int64) for i in range(count)]
    arr = torch.from_numpy(np.stack(rows))
    return arr[:, :-1].contiguous(), arr[:, 1:].contiguous()


def load_eval_set(path: Path, seq_len: int, max_seqs: int) -> tuple[torch.Tensor, torch.Tensor]:
    """Validation pieces from val.bin (token windows) or teach_val.npz (padded question/answer rows)."""
    path = Path(path)
    if path.suffix == ".npz":
        with np.load(path, allow_pickle=False) as z:
            x = torch.from_numpy(z["x"][:max_seqs].astype(np.int64))
            y = torch.from_numpy(z["y"][:max_seqs].astype(np.int64))
        return x, y
    val = np.memmap(path, dtype=np.uint16, mode="r")
    return val_windows(val, seq_len, max_seqs)


@torch.no_grad()
def eval_loss(model: Brain, x: torch.Tensor, y: torch.Tensor, device: str, batch: int = 8) -> float:
    model.eval()
    total, count = 0.0, 0
    for i in range(0, len(x), batch):
        xb, yb = x[i:i + batch].to(device), y[i:i + batch].to(device)
        _, loss = model(xb, yb)
        n = int((yb != -100).sum())
        total += float(loss) * n
        count += n
    return total / max(1, count)


def verify_in_fresh_process(zip_path: Path, val_path: Path | None, seq_len: int, max_seqs: int,
                            timeout: float = 900) -> dict:
    """Open the zip in a new Python process, check it, and measure its validation loss."""
    cmd = [sys.executable, "-m", "mybrain.export", "verify", str(zip_path), str(val_path or ""), str(seq_len),
           str(max_seqs)]
    root = Path(__file__).resolve().parent.parent
    env = dict(os.environ)
    env["PYTHONPATH"] = str(root) + os.pathsep + env.get("PYTHONPATH", "")
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout, cwd=str(root), env=env)
    lines = [l for l in proc.stdout.strip().splitlines() if l.startswith("{")]
    if not lines:
        return {"ok": False, "error": (proc.stderr.strip().splitlines() or ["no output"])[-1]}
    return json.loads(lines[-1])


def _verify_main(argv: list[str]) -> int:
    zip_path, val_path, seq_len, max_seqs = argv[0], argv[1], int(argv[2]), int(argv[3])
    try:
        device = "cuda" if torch.cuda.is_available() else "cpu"
        brain = load_brain(Path(zip_path), device)
        result = {"ok": True, "params": brain.model.num_parameters()}
        if val_path and Path(val_path).exists() and Path(val_path).stat().st_size > 0:
            x, y = load_eval_set(Path(val_path), seq_len, max_seqs)
            if len(x):
                result["loss"] = eval_loss(brain.model, x, y, device)
        print(json.dumps(result))
        return 0
    except UserError as exc:
        print(json.dumps({"ok": False, "error": str(exc)}))
        return 1
    except Exception as exc:  # noqa: BLE001 - reported to the parent process
        print(json.dumps({"ok": False, "error": f"{type(exc).__name__}: {exc}"}))
        return 1


if __name__ == "__main__":
    if len(sys.argv) >= 6 and sys.argv[1] == "verify":
        sys.exit(_verify_main(sys.argv[2:]))
    print("usage: python -m mybrain.export verify <zip> <val.bin> <seq_len> <max_seqs>")
    sys.exit(2)
