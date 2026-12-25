"""Our own byte-level BPE tokenizer, trained from scratch on your text, and the step that
turns all text into uint16 token files on disk (memory-mapped, so it never fills RAM)."""
from __future__ import annotations

import math
import os
import time
from pathlib import Path
from typing import Callable

import numpy as np

from .common import Controls, StopTraining, UserError, read_json, write_json_atomic
from .data import SPECIAL_TOKENS, iter_docs

TOKENIZER_SAMPLE_CHARS = 25_000_000   # characters of training text used to learn the merges
ENCODE_CHUNK_DOCS = 2000

END, USER, BRAIN, PAD = 0, 1, 2, 3     # ids of the special tokens (trained first, in this order)


class BrainTokenizer:
    def __init__(self, tok):
        self.tok = tok
        for i, s in enumerate(SPECIAL_TOKENS):
            if tok.token_to_id(s) != i:
                raise UserError("The tokenizer file is damaged (special tokens are missing); train a new brain with /train new.")
        self.end_id, self.user_id, self.brain_id, self.pad_id = END, USER, BRAIN, PAD

    @classmethod
    def from_str(cls, text: str) -> "BrainTokenizer":
        from tokenizers import Tokenizer
        return cls(Tokenizer.from_str(text))

    @classmethod
    def from_file(cls, path: Path) -> "BrainTokenizer":
        return cls.from_str(Path(path).read_text(encoding="utf-8"))

    def to_str(self) -> str:
        return self.tok.to_str()

    @property
    def vocab_size(self) -> int:
        return self.tok.get_vocab_size()

    def encode(self, text: str) -> list[int]:
        return self.tok.encode(text, add_special_tokens=False).ids

    def encode_batch(self, texts: list[str]) -> list[list[int]]:
        return [e.ids for e in self.tok.encode_batch(texts, add_special_tokens=False)]

    def decode(self, ids: list[int]) -> str:
        return self.tok.decode(list(ids), skip_special_tokens=True)


def train_tokenizer(texts, vocab_size: int) -> BrainTokenizer:
    from tokenizers import Tokenizer, decoders, models, pre_tokenizers, trainers
    tok = Tokenizer(models.BPE())
    tok.pre_tokenizer = pre_tokenizers.ByteLevel(add_prefix_space=False)
    tok.decoder = decoders.ByteLevel()
    trainer = trainers.BpeTrainer(
        vocab_size=vocab_size,
        special_tokens=list(SPECIAL_TOKENS),
        initial_alphabet=pre_tokenizers.ByteLevel.alphabet(),
        min_frequency=2,
        show_progress=False,
    )
    tok.train_from_iterator(texts, trainer)
    return BrainTokenizer(tok)


class TokenStage:
    """Stage 3: learn the tokenizer, check it, and write train/val token files."""

    def __init__(self, work: Path, controls: Controls, say: Callable[[str], None]):
        self.work = Path(work)
        self.controls = controls
        self.say = say
        self.tok_path = self.work / "tokenizer.json"
        self.progress_path = self.work / "token_progress.json"
        self.manifest_path = self.work / "token_manifest.json"
        self.train_bin = self.work / "train.bin"
        self.val_bin = self.work / "val.bin"
        self.offsets_bin = self.work / "train_offsets.bin"

    def run(self, vocab_size: int, text_manifest: dict) -> dict:
        done = read_json(self.manifest_path)
        if done:
            return done
        docs_path = self.work / "docs.jsonl"
        val_index = set(text_manifest["val_index"])
        if self.tok_path.exists():
            tok = BrainTokenizer.from_file(self.tok_path)
        else:
            tok = self._learn(docs_path, val_index, vocab_size)
        self._check_roundtrip(tok, docs_path)
        return self._encode_all(tok, docs_path, val_index, text_manifest)

    def _learn(self, docs_path: Path, val_index: set[int], vocab_size: int) -> BrainTokenizer:
        total_chars = docs_path.stat().st_size  # bytes, close enough to pick a stride
        stride = max(1, math.ceil(total_chars / TOKENIZER_SAMPLE_CHARS))

        def sample():
            used = 0
            for i, doc in iter_docs(docs_path):
                if i in val_index or i % stride:
                    continue
                used += len(doc["t"])
                yield doc["t"]
                if used >= TOKENIZER_SAMPLE_CHARS:
                    break

        self.say(f"Learning a {vocab_size:,}-token vocabulary from your text ...")
        tok = train_tokenizer(sample(), vocab_size)
        tmp = self.tok_path.with_suffix(".tmp")
        tmp.write_text(tok.to_str(), encoding="utf-8")
        os.replace(tmp, self.tok_path)
        return tok

    def _check_roundtrip(self, tok: BrainTokenizer, docs_path: Path) -> None:
        checked = 0
        for i, doc in iter_docs(docs_path):
            if i % 97:
                continue
            text = doc["t"]
            back = tok.decode(tok.encode(text))
            for marker in SPECIAL_TOKENS:          # conversations keep their chat markers; decoding drops them
                text = text.replace(marker, "")
            if back != text:
                raise UserError("The new tokenizer could not turn a sample of text back into the same text; "
                                "the details are in logs/error.log, please report it.")
            checked += 1
            if checked >= 200:
                break

    def _encode_all(self, tok: BrainTokenizer, docs_path: Path, val_index: set[int], tm: dict) -> dict:
        prog = read_json(self.progress_path) or {"docs_done": 0, "train_tokens": 0, "val_tokens": 0,
                                                 "train_docs": 0, "line_offset": 0}
        # Cut the output files back to the last saved point, then continue from there.
        for path, n_bytes in ((self.train_bin, prog["train_tokens"] * 2), (self.val_bin, prog["val_tokens"] * 2),
                              (self.offsets_bin, prog["train_docs"] * 8)):
            if not path.exists():
                path.write_bytes(b"")
            with open(path, "r+b") as f:
                f.truncate(n_bytes)
        if prog["docs_done"]:
            self.say(f"Continuing to turn text into tokens from document {prog['docs_done']:,} of {tm['docs']:,} ...")
        else:
            self.say(f"Turning {tm['docs']:,} documents into tokens ...")

        f_train = open(self.train_bin, "ab")
        f_val = open(self.val_bin, "ab")
        f_off = open(self.offsets_bin, "ab")
        last_say = time.monotonic()

        def commit():
            for f in (f_train, f_val, f_off):
                f.flush()
                os.fsync(f.fileno())
            write_json_atomic(self.progress_path, prog)

        try:
            with open(docs_path, "rb") as src:
                src.seek(prog["line_offset"])
                idx = prog["docs_done"]
                while True:
                    lines = []
                    for _ in range(ENCODE_CHUNK_DOCS):
                        line = src.readline()
                        if not line:
                            break
                        lines.append(line)
                    if not lines:
                        break
                    import json
                    texts = [json.loads(l)["t"] for l in lines]
                    encoded = tok.encode_batch(texts)
                    for ids in encoded:
                        arr = np.asarray(ids + [END], dtype=np.uint16)
                        if idx in val_index:
                            f_val.write(arr.tobytes())
                            prog["val_tokens"] += len(arr)
                        else:
                            f_off.write(np.asarray([prog["train_tokens"]], dtype=np.int64).tobytes())
                            f_train.write(arr.tobytes())
                            prog["train_tokens"] += len(arr)
                            prog["train_docs"] += 1
                        idx += 1
                    prog["docs_done"] = idx
                    prog["line_offset"] = src.tell()
                    commit()
                    if self.controls.stop_requested or self.controls.emergency.is_set():
                        raise StopTraining("tokens")
                    if time.monotonic() - last_say > 10:
                        self.say(f"  {idx:,} of {tm['docs']:,} documents ...")
                        last_say = time.monotonic()
        finally:
            for f in (f_train, f_val, f_off):
                f.close()

        # Final offset = end of the last document (makes doc i = offsets[i]:offsets[i+1]).
        with open(self.offsets_bin, "ab") as f:
            f.write(np.asarray([prog["train_tokens"]], dtype=np.int64).tobytes())
        manifest = {
            "train_tokens": prog["train_tokens"],
            "val_tokens": prog["val_tokens"],
            "train_docs": prog["train_docs"],
            "vocab_size": tok.vocab_size,
            "tokens_per_word": prog["train_tokens"] / max(1, tm["train_words"]),
        }
        write_json_atomic(self.manifest_path, manifest)
        return manifest


def open_tokens(work: Path):
    """Memory-map the token files. Returns (train tokens, train doc offsets, val tokens)."""
    work = Path(work)
    train = np.memmap(work / "train.bin", dtype=np.uint16, mode="r")
    offsets = np.fromfile(work / "train_offsets.bin", dtype=np.int64)
    val_path = work / "val.bin"
    val = np.memmap(val_path, dtype=np.uint16, mode="r") if val_path.stat().st_size else np.zeros(0, np.uint16)
    return train, offsets, val
