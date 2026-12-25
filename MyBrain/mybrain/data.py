"""Getting text: your own files, a streamed public dataset, cleaning, de-duplication,
the validation split, and the token stream the trainer reads from.

Everything here can be stopped with C and continued later without redoing finished work.
"""
from __future__ import annotations

import codecs
import hashlib
import json
import os
import re
import time
import unicodedata
from pathlib import Path
from typing import Callable, Iterator

import numpy as np

from .common import Controls, Paths, StopTraining, UserError, log_error, read_json, write_json_atomic

SPECIAL_TOKENS = ["<|end|>", "<|user|>", "<|brain|>", "<|pad|>"]
OWN_EXTENSIONS = (".txt", ".md", ".jsonl")
MIN_OFFLINE_WORDS = 100_000
VALIDATION_FRACTION = 0.01
TEACHER_SOURCE = "conversations written by teachers"
MAX_DOC_WORDS = 1000          # own .txt/.md files are cut into pieces of at most this many words
MIN_DOC_WORDS = 5             # "nearly empty" documents are dropped
MIN_DOC_CHARS = 20

# Public datasets. The license and field name are checked online before use.
DATASETS = {
    "stories": {
        "repo": "roneneldan/TinyStories",
        "config": None,
        "field": "text",
        "url": "https://huggingface.co/datasets/roneneldan/TinyStories",
        "about": "short simple stories",
    },
    "edu": {
        "repo": "HuggingFaceFW/fineweb-edu",
        "config": "sample-10BT",
        "field": "text",
        "url": "https://huggingface.co/datasets/HuggingFaceFW/fineweb-edu",
        "about": "educational web pages",
    },
}


def dataset_for_size(size: str) -> str:
    return "stories" if size in ("tiny", "small") else "edu"


# ----------------------------------------------------------------------------- reading files

def decode_bytes(raw: bytes) -> tuple[str, str]:
    """Detect the text encoding. Returns (text, encoding name)."""
    if raw.startswith(codecs.BOM_UTF8):
        return raw[3:].decode("utf-8", errors="replace"), "utf-8 (with BOM)"
    if raw.startswith(codecs.BOM_UTF16_LE) or raw.startswith(codecs.BOM_UTF16_BE):
        return raw.decode("utf-16", errors="replace"), "utf-16"
    if raw.startswith(codecs.BOM_UTF32_LE) or raw.startswith(codecs.BOM_UTF32_BE):
        return raw.decode("utf-32", errors="replace"), "utf-32"
    sample = raw[:4096]
    if len(sample) >= 4:
        even_zero = sample[0::2].count(0) / max(1, len(sample[0::2]))
        odd_zero = sample[1::2].count(0) / max(1, len(sample[1::2]))
        if odd_zero > 0.3 and even_zero < 0.05:
            return raw.decode("utf-16-le", errors="replace"), "utf-16-le"
        if even_zero > 0.3 and odd_zero < 0.05:
            return raw.decode("utf-16-be", errors="replace"), "utf-16-be"
    try:
        return raw.decode("utf-8"), "utf-8"
    except UnicodeDecodeError:
        pass
    try:
        return raw.decode("cp1252"), "windows-1252"
    except UnicodeDecodeError:
        return raw.decode("latin-1"), "latin-1"


def split_into_documents(text: str, max_words: int = MAX_DOC_WORDS) -> list[str]:
    """Cut a long text into pieces at paragraph breaks, each at most max_words words."""
    paragraphs = re.split(r"\n\s*\n", text)
    pieces: list[str] = []
    for para in paragraphs:
        if len(para.split()) > max_words:
            pieces.extend(para.split("\n"))
        else:
            pieces.append(para)
    docs: list[str] = []
    current: list[str] = []
    count = 0
    for piece in pieces:
        w = len(piece.split())
        if w == 0:
            continue
        if w > max_words:
            # One enormous line: cut it by words.
            words = piece.split()
            for i in range(0, len(words), max_words):
                if current:
                    docs.append("\n\n".join(current))
                    current, count = [], 0
                docs.append(" ".join(words[i:i + max_words]))
            continue
        if count + w > max_words and current:
            docs.append("\n\n".join(current))
            current, count = [], 0
        current.append(piece.strip("\n"))
        count += w
    if current:
        docs.append("\n\n".join(current))
    return docs


class ChatDoc(str):
    """A conversation that is already cleaned and written with the chat markers
    (<|user|> ... <|end|><|brain|> ... <|end|>). It is not cleaned again, so the markers stay and
    the brain learns the same chat format that /chat uses."""


def render_conversation(messages) -> "ChatDoc | None":
    """{"messages": [{"role": "user"/"brain"/"assistant", "content": ...}, ...]} as one document."""
    parts = []
    for m in messages:
        if not isinstance(m, dict):
            return None
        role, content = m.get("role"), m.get("content")
        if role not in ("user", "brain", "assistant") or not isinstance(content, str):
            return None
        text = clean_text(content).strip()
        if not text:
            return None
        parts.append(("<|user|>" if role == "user" else "<|brain|>") + text + "<|end|>")
    if not any(p.startswith("<|brain|>") for p in parts):
        return None
    return ChatDoc("".join(parts))


def jsonl_texts(text: str) -> tuple[list[str], int]:
    """Texts from a .jsonl file: conversations ("messages"), the 'text' field (or
    'content'/'body'), else all strings."""
    out, bad = [], 0
    for line in text.splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            obj = json.loads(line)
        except ValueError:
            bad += 1
            continue
        if isinstance(obj, str):
            out.append(obj)
            continue
        if not isinstance(obj, dict):
            bad += 1
            continue
        if isinstance(obj.get("messages"), list):
            doc = render_conversation(obj["messages"])
            if doc is None:
                bad += 1
            else:
                out.append(doc)
            continue
        for key in ("text", "content", "body"):
            if isinstance(obj.get(key), str):
                out.append(obj[key])
                break
        else:
            strings = [v for v in obj.values() if isinstance(v, str)]
            if strings:
                out.append("\n".join(strings))
            else:
                bad += 1
    return out, bad


def own_files(paths: Paths) -> list[Path]:
    if not paths.data.exists():
        return []
    files = [p for p in paths.data.rglob("*") if p.is_file() and p.suffix.lower() in OWN_EXTENSIONS]
    # From the teachers' folder only the conversations themselves (not its SOURCES.md table).
    conv = paths.data / "conversations"
    files = [p for p in files if p.parent != conv or p.suffix.lower() == ".jsonl"]
    return sorted(files, key=lambda p: str(p.relative_to(paths.data)).lower())


def read_own_file(path: Path) -> tuple[list[str], str, int]:
    """Returns (documents before cleaning, encoding, bad jsonl lines)."""
    raw = path.read_bytes()
    text, enc = decode_bytes(raw)
    if path.suffix.lower() == ".jsonl":
        texts, bad = jsonl_texts(text)
        docs = []
        for t in texts:
            if isinstance(t, ChatDoc) or len(t.split()) <= MAX_DOC_WORDS:
                docs.append(t)                      # conversations are never cut apart
            else:
                docs.extend(split_into_documents(t))
        return docs, enc, bad
    return split_into_documents(text), enc, 0


# ----------------------------------------------------------------------------- cleaning

_BROKEN = re.compile("[\x00-\x08\x0b\x0c\x0e-\x1f\x7f-\x9f\ufffd\ufeff\u200b\u200e\u200f\u2028\u2029]")
_MOJIBAKE = re.compile("(â€|Ã[\x80-\xbf]|Ã©|Ã¨|Â )")


def fix_mojibake(text: str) -> str:
    """Repair the common 'UTF-8 read as Windows-1252' damage, like â€™ for ’."""
    if not _MOJIBAKE.search(text):
        return text
    raw = bytearray()
    for ch in text:
        try:
            raw += ch.encode("cp1252")
        except UnicodeEncodeError:
            if ord(ch) < 256:
                raw.append(ord(ch))      # bytes like 0x9D have no Windows-1252 character
            else:
                return text              # real non-Western text: leave it alone
    try:
        fixed = raw.decode("utf-8")
    except UnicodeDecodeError:
        return text
    return fixed if len(_MOJIBAKE.findall(fixed)) < len(_MOJIBAKE.findall(text)) else text


def clean_text(text: str) -> str:
    text = text.encode("utf-8", "ignore").decode("utf-8")   # drops lone surrogates
    text = fix_mojibake(text)
    text = unicodedata.normalize("NFKC", text)
    text = text.replace("\r\n", "\n").replace("\r", "\n").replace("\t", " ")
    text = _BROKEN.sub("", text)
    for tok in SPECIAL_TOKENS:
        text = text.replace(tok, "")
    text = re.sub(r"[ \u00a0]+\n", "\n", text)
    text = re.sub(r"[ \u00a0]{2,}", " ", text)
    text = re.sub(r"\n{3,}", "\n\n", text)
    return text.strip()


def is_nearly_empty(text: str) -> bool:
    return len(text) < MIN_DOC_CHARS or len(text.split()) < MIN_DOC_WORDS


def doc_hash(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()[:32]


def choose_validation(hashes: list[str], seed: int, fraction: float = VALIDATION_FRACTION) -> set[int]:
    """Pick about 1% of documents with a fixed seed. Same seed and documents -> same pick."""
    n = len(hashes)
    if n < 2:
        raise UserError("There is only one document of text, so none can be kept aside for checking; add more text.")
    n_val = min(n - 1, max(1, round(n * fraction)))
    keyed = sorted(range(n), key=lambda i: hashlib.sha256(f"{seed}:{hashes[i]}".encode()).digest())
    return set(keyed[:n_val])


# ----------------------------------------------------------------------------- dataset download

def _quiet_hub() -> None:
    """Keep download library messages (progress bars, "set a HF_TOKEN" hints) off the screen."""
    os.environ.setdefault("HF_HUB_DISABLE_TELEMETRY", "1")
    os.environ.setdefault("HF_HUB_DISABLE_PROGRESS_BARS", "1")
    os.environ.setdefault("HF_DATASETS_DISABLE_PROGRESS_BARS", "1")
    from huggingface_hub.utils import logging as hub_logging
    hub_logging.set_verbosity_error()


def check_dataset_online(spec: dict, timeout: float = 20.0) -> dict:
    """Verify the dataset exists and read its license. Raises ConnectionError if offline."""
    _quiet_hub()
    from huggingface_hub import HfApi
    try:
        info = HfApi().dataset_info(spec["repo"], timeout=timeout)
    except Exception as exc:  # network down, host blocked, dataset removed ...
        log_error(f"checking dataset {spec['repo']}", exc)
        msg = str(exc).lower()
        if "404" in msg or "not found" in msg:
            raise UserError(f"The dataset {spec['repo']} no longer exists online; put your own .txt files in data/ instead.") from exc
        raise ConnectionError(str(exc)) from exc
    license_ = None
    card = getattr(info, "card_data", None) or getattr(info, "cardData", None)
    if card is not None:
        license_ = card.get("license") if hasattr(card, "get") else getattr(card, "license", None)
    if isinstance(license_, list):
        license_ = ", ".join(str(x) for x in license_)
    if not license_:
        for tag in getattr(info, "tags", []) or []:
            if tag.startswith("license:"):
                license_ = tag.split(":", 1)[1]
    return {"license": license_ or "unknown", "sha": getattr(info, "sha", None)}


def stream_dataset(spec: dict, start: int) -> Iterator[str]:
    """Yield texts from the public dataset in streaming mode, skipping the first `start`."""
    _quiet_hub()
    import datasets
    datasets.logging.set_verbosity_error()
    try:
        datasets.disable_progress_bars()
    except AttributeError:
        pass
    ds = datasets.load_dataset(spec["repo"], spec["config"], split="train", streaming=True)
    if start:
        ds = ds.skip(start)
    field = spec["field"]
    first = True
    for rec in ds:
        if first:
            if field not in rec:
                raise UserError(f"The dataset {spec['repo']} has no '{field}' field any more; put your own .txt files in data/ instead.")
            first = False
        value = rec.get(field)
        yield value if isinstance(value, str) else ""


class DownloadCache:
    """Texts already downloaded, kept in cache/downloads so a second brain does not
    download them again. Append-only; the count file says how many lines are complete."""

    def __init__(self, paths: Paths, spec: dict):
        key = re.sub(r"[^A-Za-z0-9_.-]", "_", spec["repo"] + ("_" + spec["config"] if spec["config"] else ""))
        folder = paths.cache / "downloads"
        folder.mkdir(parents=True, exist_ok=True)
        self.file = folder / f"{key}.jsonl"
        self.meta_file = folder / f"{key}.json"
        meta = read_json(self.meta_file, {}) or {}
        self.count = int(meta.get("count", 0))
        self.bytes = int(meta.get("bytes", 0))
        if self.file.exists() and self.file.stat().st_size != self.bytes:
            with open(self.file, "r+b") as f:
                f.truncate(self.bytes)
        elif not self.file.exists():
            self.count, self.bytes = 0, 0
        self._writer = None

    def read_from(self, start: int) -> Iterator[str]:
        if start >= self.count:
            return
        with open(self.file, "r", encoding="utf-8") as f:
            for i, line in enumerate(f):
                if i >= self.count:
                    break
                if i >= start:
                    yield json.loads(line)

    def append(self, text: str) -> None:
        if self._writer is None:
            self._writer = open(self.file, "ab")
        data = (json.dumps(text, ensure_ascii=False) + "\n").encode("utf-8")
        self._writer.write(data)
        self.count += 1
        self.bytes += len(data)

    def commit(self) -> None:
        if self._writer is not None:
            self._writer.flush()
            os.fsync(self._writer.fileno())
        write_json_atomic(self.meta_file, {"count": self.count, "bytes": self.bytes})

    def close(self) -> None:
        self.commit()
        if self._writer is not None:
            self._writer.close()
            self._writer = None


# ----------------------------------------------------------------------------- the text stage

class TextStage:
    """Stage 2: collect, clean and de-duplicate text until the word target is reached."""

    def __init__(self, work: Path, paths: Paths, controls: Controls, say: Callable[[str], None], seed: int):
        self.work = Path(work)
        self.work.mkdir(parents=True, exist_ok=True)
        self.paths = paths
        self.controls = controls
        self.say = say
        self.seed = seed
        self.docs_path = self.work / "docs.jsonl"
        self.progress_path = self.work / "text_progress.json"
        self.manifest_path = self.work / "text_manifest.json"
        self.dataset_override: Callable[[dict, int], Iterator[str]] | None = None  # for tests

    def _fresh_progress(self) -> dict:
        return {"docs_bytes": 0, "docs": 0, "words": 0, "dups_removed": 0, "empty_dropped": 0,
                "files_done": [], "files": {}, "ds_consumed": 0, "sources": {}, "download_note": ""}

    def run(self, target_words: int, dataset_key: str) -> dict:
        manifest = read_json(self.manifest_path)
        if manifest:
            return manifest
        prog = read_json(self.progress_path) or self._fresh_progress()
        seen = self._open_docs(prog)
        try:
            self._own_files(prog, seen, target_words)
            if prog["words"] < target_words:
                self._download(prog, seen, target_words, dataset_key)
        finally:
            self._close_docs()
        if prog["docs"] == 0:
            raise UserError("No usable text was found; put .txt, .md or .jsonl files in the data folder or connect to the internet.")
        return self._finish(prog)

    # -- docs file handling
    def _open_docs(self, prog: dict) -> set[str]:
        seen: set[str] = set()
        if self.docs_path.exists():
            with open(self.docs_path, "r+b") as f:
                f.truncate(prog["docs_bytes"])
            with open(self.docs_path, "r", encoding="utf-8") as f:
                for line in f:
                    seen.add(json.loads(line)["h"])
        self._out = open(self.docs_path, "ab")
        self._last_commit = time.monotonic()
        return seen

    def _close_docs(self) -> None:
        if getattr(self, "_out", None) is not None:
            self._out.close()
            self._out = None

    def _commit(self, prog: dict) -> None:
        self._out.flush()
        os.fsync(self._out.fileno())
        prog["docs_bytes"] = self._out.tell()
        write_json_atomic(self.progress_path, prog)
        self._last_commit = time.monotonic()

    def _rollback(self, prog: dict) -> None:
        self._out.flush()
        self._out.truncate(prog["docs_bytes"])
        self._out.seek(prog["docs_bytes"])

    def _add(self, prog: dict, seen: set[str], text: str, source: str) -> int:
        """Clean one document and keep it unless it is empty or a duplicate. Returns words kept."""
        src = prog["sources"].setdefault(source, {"docs": 0, "words": 0, "dups_removed": 0, "empty_dropped": 0})
        text = text if isinstance(text, ChatDoc) else clean_text(text)
        if is_nearly_empty(text):
            prog["empty_dropped"] += 1
            src["empty_dropped"] += 1
            return 0
        h = doc_hash(text)
        if h in seen:
            prog["dups_removed"] += 1
            src["dups_removed"] += 1
            return 0
        seen.add(h)
        words = len(text.split())
        line = json.dumps({"h": h, "t": text, "w": words}, ensure_ascii=False) + "\n"
        self._out.write(line.encode("utf-8"))
        prog["docs"] += 1
        prog["words"] += words
        src["docs"] += 1
        src["words"] += words
        return words

    def _check_stop(self, prog: dict, rollback: bool) -> None:
        if self.controls.emergency.is_set() or self.controls.stop_requested:
            if rollback:
                self._rollback(prog)
            else:
                self._commit(prog)
            raise StopTraining("text")

    # -- own files
    def _own_files(self, prog: dict, seen: set[str], target: int) -> None:
        files = own_files(self.paths)
        todo = [f for f in files if str(f.relative_to(self.paths.data)) not in prog["files_done"]]
        if not files:
            return
        if todo:
            self.say(f"Reading {len(todo)} of your files from {self.paths.data.name}/ ...")
        for path in todo:
            if prog["words"] >= target:
                break
            rel = str(path.relative_to(self.paths.data))
            snapshot = json.dumps(prog)
            try:
                docs, enc, bad = read_own_file(path)
            except OSError as exc:
                log_error(f"reading {path}", exc)
                self.say(f"Skipped {rel}: it could not be read ({exc.strerror or exc}).")
                prog["files_done"].append(rel)
                continue
            words = 0
            teacher_text = rel.replace("\\", "/").startswith("conversations/")
            source = TEACHER_SOURCE if teacher_text else "your files"
            if teacher_text:
                prog["sources"].setdefault(source, {"docs": 0, "words": 0, "dups_removed": 0, "empty_dropped": 0,
                                                    "license": "written by open teacher models (see data/conversations/SOURCES.md)"})
            for i, doc in enumerate(docs):
                words += self._add(prog, seen, doc, source)
                if prog["words"] >= target:
                    break
                if i % 500 == 0 and (self.controls.stop_requested or self.controls.emergency.is_set()):
                    # Undo this half-read file; it is read again from the start next time.
                    restored = json.loads(snapshot)
                    prog.clear()
                    prog.update(restored)
                    self._check_stop(prog, rollback=True)
            prog["files_done"].append(rel)
            prog["files"][rel] = {"encoding": enc, "words": words, "bad_lines": bad}
            self._commit(prog)
            self._check_stop(prog, rollback=False)
        own = prog["sources"].get("your files", {}).get("words", 0)
        taught = prog["sources"].get(TEACHER_SOURCE, {}).get("words", 0)
        self.say(f"Your files gave {own:,} words" + (f", and the teachers' conversations {taught:,} words." if taught else "."))

    # -- download
    def _download(self, prog: dict, seen: set[str], target: int, dataset_key: str) -> None:
        spec = DATASETS[dataset_key]
        name = spec["repo"]
        if self.dataset_override is not None:
            info = {"license": "test", "sha": None}
            source_iter_factory = self.dataset_override
        else:
            try:
                info = check_dataset_online(spec)
            except ConnectionError:
                self._offline(prog, target)
                return
            source_iter_factory = stream_dataset
        src = prog["sources"].setdefault(name, {"docs": 0, "words": 0, "dups_removed": 0, "empty_dropped": 0})
        src.update({"license": info["license"], "url": spec["url"], "about": spec["about"],
                    "config": spec["config"], "field": spec["field"]})
        need = target - prog["words"]
        self.say(f"Downloading about {need:,} more words of {spec['about']} from {name} "
                 f"(license: {info['license']}), stopping at the target.")
        cache = DownloadCache(self.paths, spec) if self.dataset_override is None else None
        consumed = prog["ds_consumed"]
        last_report = time.monotonic()

        def texts() -> Iterator[str]:
            if cache is not None:
                for t in cache.read_from(consumed):
                    yield t
                start = max(consumed, cache.count)
            else:
                start = consumed
            for t in source_iter_factory(spec, start):
                if cache is not None:
                    cache.append(t)
                yield t

        try:
            for text in texts():
                self._add(prog, seen, text, name)
                consumed += 1
                prog["ds_consumed"] = consumed
                if prog["words"] >= target:
                    break
                now = time.monotonic()
                if now - self._last_commit > 2.0:
                    if cache is not None:
                        cache.commit()
                    self._commit(prog)
                    if now - last_report > 10.0:
                        self.say(f"  {prog['words']:,} of {target:,} words ...")
                        last_report = now
                if consumed % 200 == 0:
                    if self.controls.stop_requested or self.controls.emergency.is_set():
                        if cache is not None:
                            cache.close()
                        self._check_stop(prog, rollback=False)
        except (StopTraining, UserError):
            raise
        except Exception as exc:
            log_error("downloading text", exc)
            if cache is not None:
                cache.close()
            self._commit(prog)
            if prog["words"] >= MIN_OFFLINE_WORDS:
                prog["download_note"] = "the download stopped early"
                self.say(f"The download stopped ({type(exc).__name__}); continuing with the {prog['words']:,} words collected.")
                return
            raise UserError(f"The download failed and there are only {prog['words']:,} words; check your internet "
                            f"connection and type /train again, or add .txt files to data/.") from exc
        if cache is not None:
            cache.close()
        self._commit(prog)

    def _offline(self, prog: dict, target: int) -> None:
        words = prog["words"]
        if words >= MIN_OFFLINE_WORDS:
            prog["download_note"] = "no internet: used only your files"
            self.say(f"No internet connection: continuing with only your files ({words:,} words instead of {target:,}).")
            return
        raise UserError(f"There is no internet connection and your data folder has only {words:,} words; "
                        f"connect to the internet or put at least {MIN_OFFLINE_WORDS:,} words of .txt files in data/.")

    # -- finish: validation split and manifest
    def _finish(self, prog: dict) -> dict:
        hashes, words = [], []
        with open(self.docs_path, "r", encoding="utf-8") as f:
            for line in f:
                obj = json.loads(line)
                hashes.append(obj["h"])
                words.append(obj["w"])
        val = choose_validation(hashes, self.seed)
        val_words = sum(words[i] for i in val)
        manifest = {
            "docs": len(hashes),
            "words": sum(words),
            "train_docs": len(hashes) - len(val),
            "train_words": sum(words) - val_words,
            "val_docs": len(val),
            "val_words": val_words,
            "dups_removed": prog["dups_removed"],
            "empty_dropped": prog["empty_dropped"],
            "sources": prog["sources"],
            "files": prog["files"],
            "download_note": prog["download_note"],
            "seed": self.seed,
            "val_index": sorted(val),
        }
        write_json_atomic(self.manifest_path, manifest)
        return manifest


def iter_docs(docs_path: Path) -> Iterator[tuple[int, dict]]:
    with open(docs_path, "r", encoding="utf-8") as f:
        for i, line in enumerate(f):
            yield i, json.loads(line)


# ----------------------------------------------------------------------------- token stream

class TokenStream:
    """Hands out training sequences from the token file.

    The order of documents is shuffled again for every pass (seeded). The position is a few
    numbers that go into the checkpoint, so training continues exactly where it stopped.
    """

    def __init__(self, tokens: np.ndarray, offsets: np.ndarray, seq_len: int, seed: int):
        self.tokens = tokens
        self.offsets = offsets              # doc i is tokens[offsets[i]:offsets[i+1]]
        self.n_docs = len(offsets) - 1
        self.seq_len = seq_len
        self.seed = seed
        self.pass_idx = 0
        self.cursor = 0
        self.offset = 0
        self.carry = -1                     # last token of the previous sequence
        self._perm_for = -1
        self._perm = None

    @property
    def n_tokens(self) -> int:
        return int(self.offsets[-1])

    def _permutation(self) -> np.ndarray:
        if self._perm_for != self.pass_idx:
            rng = np.random.default_rng([self.seed, self.pass_idx])
            self._perm = rng.permutation(self.n_docs)
            self._perm_for = self.pass_idx
        return self._perm

    def state(self) -> dict:
        return {"pass": self.pass_idx, "cursor": self.cursor, "offset": self.offset, "carry": self.carry}

    def load_state(self, st: dict) -> None:
        self.pass_idx = int(st["pass"])
        self.cursor = int(st["cursor"])
        self.offset = int(st["offset"])
        self.carry = int(st["carry"])

    def _next_sequence(self) -> np.ndarray:
        L = self.seq_len + 1
        out = np.empty(L, dtype=np.int64)
        filled = 0
        if self.carry >= 0:
            out[0] = self.carry
            filled = 1
        while filled < L:
            if self.cursor >= self.n_docs:
                self.pass_idx += 1
                self.cursor = 0
                self.offset = 0
            perm = self._permutation()
            d = perm[self.cursor]
            start = int(self.offsets[d]) + self.offset
            end = int(self.offsets[d + 1])
            take = min(L - filled, end - start)
            out[filled:filled + take] = self.tokens[start:start + take]
            filled += take
            self.offset += take
            if start + take >= end:
                self.cursor += 1
                self.offset = 0
        self.carry = int(out[-1])
        return out

    def next_batch(self, batch: int):
        import torch
        seqs = np.stack([self._next_sequence() for _ in range(batch)])
        t = torch.from_numpy(seqs)
        return t[:, :-1], t[:, 1:]

    def progress_in_pass(self) -> float:
        return self.cursor / max(1, self.n_docs)
