"""/teach: fine-tune the loaded brain on question and answer pairs.

Each pair becomes:  <|user|> question <|end|> <|brain|> answer <|end|>
The loss is calculated only on the answer (and its closing <|end|>): the question is
given, not learned. The result is saved as a new brain, <name>-chat; the original is
never changed.
"""
from __future__ import annotations

import hashlib
import json
import math
import random
import time
from pathlib import Path

import numpy as np
import torch

from .common import StopTraining, UserError, fmt_int, now_iso, read_json, write_json_atomic
from .export import load_eval_set
from .hardware import detect
from .keys import KeyReader
from .model import Brain, ModelConfig, count_parameters
from .runs import Run, name_taken
from .screen import LiveScreen, PlainScreen
from .shutdown import TrainingSignals
from .tokenizer import BRAIN, END, PAD, USER, BrainTokenizer
from .trainer import PEAK_LR, Plan, Trainer

TEACH_LR_FACTOR = 0.3          # fine-tuning uses 30% of the size's pre-training peak learning rate
TEACH_MIN_STEPS = 150          # enough steps to learn the answer format from small files
TEACH_MAX_PASSES = 30
TEACH_MIN_PASSES = 3


# ----------------------------------------------------------------------------- reading the file

def parse_teach_file(path: Path) -> tuple[list[tuple[str, str]], list[tuple[int, str]]]:
    """Returns (pairs, skipped lines as (line number, reason))."""
    path = Path(path)
    if not path.exists():
        raise UserError(f"The file {path} does not exist; check the name (for example examples/teach_example.jsonl).")
    from .data import decode_bytes
    text, _ = decode_bytes(path.read_bytes())
    suffix = path.suffix.lower()
    if suffix == ".jsonl":
        return _parse_jsonl(text)
    if suffix == ".txt":
        return _parse_txt(text)
    raise UserError("/teach needs a .jsonl file ({\"user\": ..., \"brain\": ...} per line) or a .txt file with User: and Brain: lines.")


def _parse_jsonl(text: str):
    pairs, skipped = [], []
    for no, line in enumerate(text.splitlines(), start=1):
        if not line.strip():
            continue
        try:
            obj = json.loads(line)
        except ValueError:
            skipped.append((no, "not valid JSON"))
            continue
        if not isinstance(obj, dict):
            skipped.append((no, "not a {\"user\": ..., \"brain\": ...} object"))
            continue
        u, b = obj.get("user"), obj.get("brain")
        if not isinstance(u, str) or not u.strip():
            skipped.append((no, 'missing or empty "user"'))
            continue
        if not isinstance(b, str) or not b.strip():
            skipped.append((no, 'missing or empty "brain"'))
            continue
        pairs.append((u.strip(), b.strip()))
    return pairs, skipped


def _parse_txt(text: str):
    pairs, skipped = [], []
    user, brain, user_line = None, None, 0
    current = None

    def finish():
        nonlocal user, brain, current
        if user is not None:
            if brain is not None and brain.strip():
                pairs.append((user.strip(), brain.strip()))
            else:
                skipped.append((user_line, "User: line without a Brain: answer"))
        user, brain, current = None, None, None

    for no, line in enumerate(text.splitlines(), start=1):
        s = line.strip()
        low = s.lower()
        if low.startswith("user:"):
            finish()
            user, user_line, current = s[5:].strip(), no, "user"
        elif low.startswith("brain:"):
            if user is None:
                skipped.append((no, "Brain: line without a User: line before it"))
                current = None
                continue
            if brain is not None:
                skipped.append((no, "second Brain: line for the same User: line"))
                continue
            brain, current = s[6:].strip(), "brain"
        elif s:
            if current == "user":
                user += "\n" + s
            elif current == "brain":
                brain += "\n" + s
            else:
                skipped.append((no, "text outside a User:/Brain: pair"))
    finish()
    return pairs, skipped


def parse_conversations(path: Path) -> tuple[list[list[tuple[str, str]]], list[tuple[int, str]]]:
    """Conversations as lists of (role, text) with role user or brain, from one file or from every
    .jsonl/.txt file in a folder (like data/conversations). Lines may be {"user", "brain"} pairs or
    {"messages": [...]} conversations. Returns (conversations, skipped lines)."""
    path = Path(path)
    if path.is_dir():
        files = sorted(p for p in path.iterdir() if p.suffix.lower() in (".jsonl", ".txt") and p.is_file())
        if not files:
            raise UserError(f"The folder {path} has no .jsonl or .txt files to teach with.")
        convs, skipped = [], []
        for f in files:
            c, sk = parse_conversations(f)
            convs += c
            skipped += [(no, f"{f.name}: {why}") for no, why in sk]
        return convs, skipped
    if not path.exists():
        raise UserError(f"The file {path} does not exist; check the name (for example examples/teach_example.jsonl).")
    if path.suffix.lower() == ".txt":
        pairs, skipped = parse_teach_file(path)
        return [[("user", u), ("brain", b)] for u, b in pairs], skipped
    if path.suffix.lower() != ".jsonl":
        raise UserError("/teach needs a .jsonl file, a .txt file with User: and Brain: lines, or a folder of them.")
    from .data import decode_bytes
    text, _ = decode_bytes(path.read_bytes())
    convs, skipped = [], []
    for no, line in enumerate(text.splitlines(), start=1):
        if not line.strip():
            continue
        try:
            obj = json.loads(line)
        except ValueError:
            skipped.append((no, "not valid JSON"))
            continue
        if isinstance(obj, dict) and isinstance(obj.get("messages"), list):
            conv, why = [], ""
            for m in obj["messages"]:
                role = m.get("role") if isinstance(m, dict) else None
                content = m.get("content") if isinstance(m, dict) else None
                if role not in ("user", "brain", "assistant") or not isinstance(content, str) or not content.strip():
                    why = "a message without a user/brain role or text"
                    break
                conv.append(("user" if role == "user" else "brain", content.strip()))
            if not why and not any(r == "brain" for r, _ in conv):
                why = "no brain answer"
            if why:
                skipped.append((no, why))
            else:
                convs.append(conv)
            continue
        pairs, sk = _parse_jsonl(line)
        if pairs:
            convs.append([("user", pairs[0][0]), ("brain", pairs[0][1])])
        else:
            skipped.append((no, sk[0][1] if sk else "not a question and answer"))
    return convs, skipped


# ----------------------------------------------------------------------------- tokens and masks

def encode_pair(tok: BrainTokenizer, user: str, brain: str, context: int) -> tuple[list[int], list[int]]:
    """Input ids and targets for one pair; targets are -100 except on the answer."""
    from .data import clean_text
    q = tok.encode(clean_text(user))
    a = tok.encode(clean_text(brain))
    max_q = max(1, context // 2)
    if len(q) > max_q:
        q = q[-max_q:]
    prefix = [USER] + q + [END, BRAIN]
    a = a[: max(1, context + 1 - len(prefix) - 1)]
    ids = prefix + a + [END]
    ids = ids[: context + 1]
    answer_start = len(prefix)
    x = ids[:-1]
    y = [t if (j + 1) >= answer_start else -100 for j, t in enumerate(ids[1:])]
    return x, y


def encode_conversation(tok: BrainTokenizer, conv: list[tuple[str, str]], context: int) -> tuple[list[int], list[int]]:
    """Input ids and targets for a conversation; only the brain's answers (and their <|end|>)
    are learned. If it is too long, the oldest messages are left out."""
    from .data import clean_text
    if len(conv) == 2 and conv[0][0] == "user" and conv[1][0] == "brain":
        return encode_pair(tok, conv[0][1], conv[1][1], context)
    segs = []
    for role, text in conv:
        ids = tok.encode(clean_text(text))
        segs.append(([USER if role == "user" else BRAIN] + ids + [END], role == "brain"))
    while len(segs) > 2 and sum(len(s) for s, _ in segs) > context + 1:
        segs = segs[1:]
        while segs and segs[0][1]:            # start with a question, not an answer
            segs = segs[1:]
    if len(segs) <= 2 or not any(b for _, b in segs):
        last_q = next((t for r, t in reversed(conv) if r == "user"), "")
        last_a = next((t for r, t in reversed(conv) if r == "brain"), "")
        return encode_pair(tok, last_q, last_a, context)
    ids, learn = [], []
    for seg, is_brain in segs:
        ids += seg
        learn += [False] + [is_brain] * (len(seg) - 1)     # the role marker itself is given
    ids, learn = ids[: context + 1], learn[: context + 1]
    x = ids[:-1]
    y = [t if learn[j + 1] else -100 for j, t in enumerate(ids[1:])]
    return x, y


def pad_rows(rows: list[tuple[list[int], list[int]]]) -> tuple[torch.Tensor, torch.Tensor]:
    n = max(len(x) for x, _ in rows)
    X = torch.full((len(rows), n), PAD, dtype=torch.long)
    Y = torch.full((len(rows), n), -100, dtype=torch.long)
    for i, (x, y) in enumerate(rows):
        X[i, :len(x)] = torch.tensor(x)
        Y[i, :len(y)] = torch.tensor(y)
    return X, Y


class TeachStream:
    """Question/answer rows in a seeded shuffled order per pass; the position is saved."""

    def __init__(self, rows: list[tuple[list[int], list[int]]], seed: int):
        self.rows = rows
        self.seed = seed
        self.pass_idx = 0
        self.cursor = 0

    def _perm(self):
        return np.random.default_rng([self.seed, self.pass_idx]).permutation(len(self.rows))

    def state(self) -> dict:
        return {"pass": self.pass_idx, "cursor": self.cursor}

    def load_state(self, st: dict) -> None:
        self.pass_idx, self.cursor = int(st["pass"]), int(st["cursor"])

    def next_batch(self, batch: int):
        picked = []
        perm = self._perm()
        for _ in range(batch):
            if self.cursor >= len(self.rows):
                self.pass_idx += 1
                self.cursor = 0
                perm = self._perm()
            picked.append(self.rows[perm[self.cursor]])
            self.cursor += 1
        return pad_rows(picked)


def save_rows(path: Path, rows) -> None:
    X, Y = pad_rows(rows)
    tmp = path.with_name(path.stem + ".tmp.npz")
    np.savez(tmp, x=X.numpy().astype(np.int32), y=Y.numpy().astype(np.int32))
    tmp.replace(path)


def load_rows(path: Path) -> list[tuple[list[int], list[int]]]:
    with np.load(path, allow_pickle=False) as z:
        X, Y = z["x"], z["y"]
    rows = []
    for x, y in zip(X, Y):
        n = len(x)  # remove the trailing padding (a real pair never ends with a pad)
        while n > 0 and x[n - 1] == PAD and y[n - 1] == -100:
            n -= 1
        rows.append((x[:n].tolist(), y[:n].tolist()))
    return rows


# ----------------------------------------------------------------------------- the /teach command

class Teacher:
    def __init__(self, app):
        self.app = app
        self.paths = app.paths
        self.settings = app.settings
        self.controls = app.controls
        self.console = app.console

    def say(self, msg: str) -> None:
        self.app.say(msg)

    def teach(self, file_arg: str) -> None:
        brain = self.app.require_brain()
        path = Path(file_arg.strip().strip('"').strip("'"))
        if not path.is_absolute() and not path.exists():
            path = self.paths.root / path
        t0 = time.monotonic()
        self.say(f"[1/3] Reading {path.name} ...")
        pairs, skipped = parse_conversations(path)
        turns = sum(sum(1 for r, _ in c if r == "brain") for c in pairs)
        self.say(f"  Read {len(pairs):,} conversations with {turns:,} answers to learn." if turns != len(pairs)
                 else f"  Read {len(pairs):,} question and answer pairs.")
        if skipped:
            self.say(f"  Skipped {len(skipped)} line{'s' if len(skipped) != 1 else ''}:")
            for no, why in skipped[:20]:
                self.say(f"    line {no}: {why}")
            if len(skipped) > 20:
                self.say(f"    ... and {len(skipped) - 20} more")
        if len(pairs) < 2:
            raise UserError("/teach needs at least 2 good question and answer pairs; check the file format with /help teach.")
        h = hashlib.sha256()
        for f in ([path] if path.is_file() else sorted(p for p in path.iterdir() if p.is_file() and p.suffix.lower() in (".jsonl", ".txt"))):
            h.update(f.name.encode() + b"\0" + f.read_bytes())
        file_hash = h.hexdigest()[:16]
        self.say(f"[1/3] done in {time.monotonic() - t0:.1f} s")

        run = self._find_or_create_run(brain, path, file_hash, len(pairs))
        run.lock()
        self.controls.reset()
        keys = KeyReader(self.controls)
        outcome = trainer = None
        try:
            with TrainingSignals(self.controls):
                keys.start()
                try:
                    outcome, trainer = self._run(run, brain, pairs)
                except StopTraining:
                    if self.controls.emergency.is_set():
                        from .common import EmergencyExit
                        self.controls.emergency_done.set()
                        raise EmergencyExit()
                    self.say("Stopped; type the same /teach command to continue.")
                    return
                finally:
                    keys.stop()
        finally:
            run.unlock()
        from .pipeline import Pipeline
        Pipeline(self.app).after_training(run, outcome, trainer, trainer.plan if trainer else None)

    def _find_or_create_run(self, brain, path: Path, file_hash: str, n_pairs: int) -> Run:
        base = brain.name
        for r in [Run(self.paths, p.name) for p in self.paths.runs.glob("*") if (p / "run.json").exists()]:
            if r.kind == "teach" and r.unfinished and r.data.get("base") == base and r.data.get("teach_hash") == file_hash:
                self.say(f"Continuing unfinished teaching of {r.name} ({r.percent():.0f}%).")
                return r
        stem = base if base.endswith("-chat") else f"{base}-chat"
        name, i = stem, 2
        while name_taken(self.paths, name):
            name = f"{stem}-{i}"
            i += 1
        run = Run.create(self.paths, name, "teach", {"file": str(path)}, int(self.settings["seed"]))
        run.data.update({"base": base, "teach_file": str(path), "teach_hash": file_hash, "teach_pairs": n_pairs,
                         "size": brain.stats.get("size") or _size_of(brain.cfg)})
        run.save()
        self.say(f"The taught brain will be saved as {name}; {base} stays unchanged.")
        return run

    def _base_weights(self, brain) -> tuple[dict, str]:
        """Full-precision weights of the loaded brain if its checkpoints exist, else the zip's."""
        base_run = Run(self.paths, brain.name)
        if base_run.exists:
            src = brain.stats.get("from_checkpoint")
            st = base_run.store.load_best() if src == "best.pt" else None
            if st is None:
                st, _ = base_run.store.newest_weights()
            if st is not None and st.get("step") == brain.stats.get("steps"):
                return st["model"], "full-precision checkpoint"
        sd = {k: v.detach().cpu() for k, v in brain.model.state_dict().items()}
        return sd, f"{brain.stats.get('bits', 8)} bit zip (its checkpoints are gone)"

    def _run(self, run: Run, brain, pairs):
        seed = int(run.data["seed"])
        work = run.work
        work.mkdir(parents=True, exist_ok=True)
        tok = brain.tokenizer
        cfg = ModelConfig.from_dict(brain.cfg.to_dict())
        t0 = time.monotonic()
        self.say("[2/3] Preparing ...")
        if not (work / "teach_train.npz").exists():
            (work / "tokenizer.json").write_text(tok.to_str(), encoding="utf-8")
            rows = [encode_conversation(tok, c, cfg.context) for c in pairs]
            order = list(range(len(rows)))
            random.Random(seed).shuffle(order)
            n_val = max(1, len(rows) // 10) if len(rows) >= 10 else 0
            val_rows = [rows[i] for i in order[:n_val]]
            train_rows = [rows[i] for i in order[n_val:]]
            val_pairs = [pairs[i] for i in order[:n_val]]
            if val_rows:
                save_rows(work / "teach_val.npz", val_rows)
            save_rows(work / "teach_train.npz", train_rows)
            write_json_atomic(work / "teach_manifest.json", {
                "pairs": len(pairs), "train_pairs": len(train_rows), "val_pairs": len(val_rows),
                "words": sum(len(t.split()) for c in pairs for _, t in c),
                "answer_tokens": sum(sum(1 for t in y if t != -100) for _, y in train_rows),
                "sample_question": (val_pairs[0][0][1] if val_pairs else pairs[0][0][1])})
        manifest = read_json(work / "teach_manifest.json")
        train_rows = load_rows(work / "teach_train.npz")
        val_path = work / "teach_val.npz"
        val_x = val_y = None
        if val_path.exists():
            val_x, val_y = load_eval_set(val_path, cfg.context, 512)

        hw = detect(self.paths.root)
        if "plan" not in run.data:
            micro = min(len(train_rows), 16 if hw.device == "cpu" else 32)
            steps_per_pass = math.ceil(len(train_rows) / micro)
            passes = min(TEACH_MAX_PASSES, max(TEACH_MIN_PASSES, math.ceil(TEACH_MIN_STEPS / steps_per_pass)))
            total = steps_per_pass * passes
            size = run.data["size"]
            plan = Plan(micro_batch=micro, accum=1, seq_len=cfg.context, total_steps=total,
                        steps_per_pass=steps_per_pass, max_passes=passes,
                        peak_lr=PEAK_LR.get(size, 6e-4) * TEACH_LR_FACTOR,
                        warmup_steps=max(1, round(0.02 * total)), val_interval=steps_per_pass,
                        precision=hw.precision, compile=False, patience=int(self.settings["patience"]))
            run.data["plan"] = plan.to_dict()
            run.data["hardware"] = {"device": hw.device, "gpu": hw.gpu_name, "precision": hw.precision,
                                    "threads": hw.cpu_threads}
            run.save()
        plan = Plan.from_dict(run.data["plan"])
        self.say(f"[2/3] done in {time.monotonic() - t0:.1f} s: {manifest['train_pairs']:,} conversations to learn from, "
                 f"{manifest['val_pairs']} kept aside to check; {plan.max_passes} passes, {plan.total_steps} steps")

        torch.manual_seed(seed)
        model = Brain(cfg)
        weights, where = self._base_weights(brain)
        sd = dict(weights)
        sd["lm_head.weight"] = sd["tok_emb.weight"]
        model.load_state_dict(sd)
        stream = TeachStream(train_rows, seed)
        q_ids = [USER] + tok.encode(manifest["sample_question"]) + [END, BRAIN]
        from .pipeline import make_sampler
        tpw = (brain.stats.get("tokens_per_word") or 1.3)
        screen = LiveScreen(self.console) if self.console.is_terminal else PlainScreen(self.say)

        def on_saved(step, total):
            run.data["progress"] = {"step": step, "total_steps": total, "at": now_iso()}
            run.save()

        trainer = Trainer(model=model, plan=plan, stream=stream, val_x=val_x, val_y=val_y, store=run.store,
                          controls=self.controls, screen=screen, device=hw.device,
                          info={"name": run.name, "size": run.data["size"], "params": count_parameters(cfg),
                                "tokens_per_word": tpw, "text_words": manifest["words"]},
                          log_path=run.log_csv, seed=seed,
                          sample_fn=make_sampler(tok, seed, prompt_ids=q_ids, max_new=40),
                          autosave_minutes=float(self.settings["autosave_minutes"]), on_saved=on_saved)
        if trainer.restore(self.say):
            self.say(f"[3/3] Continuing teaching from step {fmt_int(trainer.state.step)} of {fmt_int(plan.total_steps)}.")
        else:
            self.say(f"[3/3] Teaching, starting from the {where} of {brain.name} ...")
        self.say(f'Sample question for the live screen: "{manifest["sample_question"]}"')
        self.say("Starting. Press C to stop and save, P to pause, S to save now.")
        run.data["status"] = "training"
        run.data["export_pending"] = True
        run.save()
        outcome = trainer.run(self.say)
        return outcome, trainer


def _size_of(cfg: ModelConfig) -> str:
    from .model import SIZES
    for name, s in SIZES.items():
        if s["dim"] == cfg.dim and s["n_layers"] == cfg.n_layers:
            return name
    return "custom"
