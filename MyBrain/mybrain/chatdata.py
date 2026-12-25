"""/chatdata: teacher models (Qwen, DeepSeek) write conversations for your brain to learn from.

Each conversation is made in steps, all by the teacher running on this PC:
  1. it writes questions a person might ask (from a random topic, person and style),
  2. it answers them as "MyBrain" (short, plain English),
  3. for some, it writes a follow-up question and answers that too.
Answers are checked (finished, not too long, no teacher names, no duplicates) and appended to
data/conversations/<teacher>.jsonl after every batch, so stopping loses at most one batch.
/train then learns from them like from your own files, and teaches the brain to talk at the end.
"""
from __future__ import annotations

import hashlib
import json
import os
import random
import re
import time
from collections import Counter
from pathlib import Path

from .common import (EmergencyExit, StopTraining, UserError, fmt_bytes, fmt_clock, fmt_count, fmt_int, now_iso,
                     parse_float, parse_number, read_json, write_json_atomic)

CONV_DIR = "conversations"
DEFAULT_TARGET = 10_000
FOLLOW_UP_SHARE = 0.4
QUESTIONS_PER_PROMPT = 5
ANSWER_TOKENS = 300
QUESTION_TOKENS = 220
ROUND = {"qwen": 600, "deepseek": 200, "other": 400}    # conversations before switching teacher

SYSTEM = ("You are MyBrain, a small and friendly AI that its owner built and trained from scratch on their own "
          "computer. Be kind, honest and clear. Answer in simple, plain English without Markdown (no **, no #). "
          "Keep it short: usually 1 to 4 sentences and never more than about 120 words. If you are not sure "
          "about something, say so.")

TOPICS = [
    # everyday life
    "greetings and small talk", "how your day is going", "feeling bored", "feeling sad or stressed", "making friends",
    "family", "school and homework", "studying for a test", "jobs and work", "money and saving", "cooking dinner",
    "baking", "healthy food", "breakfast ideas", "sleep", "exercise and sport", "football", "basketball", "running",
    "pets", "dogs", "cats", "birds", "fish and aquariums", "gardening", "house plants", "cleaning and chores",
    "shopping", "clothes and fashion", "birthdays and parties", "holidays and travel", "weather", "seasons",
    "manners and being polite", "saying sorry", "giving compliments", "dealing with anger", "motivation",
    "habits", "time management", "learning a new skill", "public speaking", "being kind",
    # knowledge
    "space and planets", "the Moon", "the Sun and stars", "dinosaurs", "the ocean", "volcanoes", "earthquakes",
    "rain and clouds", "electricity", "magnets", "light and colors", "sound and music", "the human body",
    "the heart", "the brain", "germs and staying healthy", "animals in the jungle", "insects", "trees and forests",
    "rivers and mountains", "deserts", "the history of ancient Egypt", "the Romans", "castles and knights",
    "inventions", "cars and engines", "trains", "airplanes", "boats", "simple math", "fractions",
    "big numbers", "measuring things", "maps and countries", "languages", "reading books", "writing stories",
    "poems", "art and drawing", "photography", "movies", "board games", "chess", "puzzles and riddles",
    # technology (a little coding, more comes later)
    "how computers work", "the internet", "keeping passwords safe", "smartphones", "video games",
    "making a video game", "what programming is", "learning to code", "what an AI is", "how you were trained",
    # fun
    "a short joke", "a fun fact", "a would-you-rather question", "a tiny story", "a silly question",
    "favorite things", "dreams and the future", "superheroes", "pirates", "robots", "dragons and fantasy",
]
WHO = ["a curious kid", "a teenager", "a student", "a parent", "a grandparent", "a teacher", "a nurse",
       "a gamer", "a programmer", "someone learning English", "a busy office worker", "a shy person",
       "a cheerful person", "someone who is a bit grumpy", "an artist", "a sports fan"]
KINDS = ["a simple question", "a request to explain something simply", "a request for advice",
         "a how-to question", "small talk", "a question about the AI's opinion", "a request for a short idea or list",
         "a why-question"]
STYLES = ["short and casual", "polite", "excited", "unsure and a bit confused", "very short (a few words)",
          "friendly", "with a small spelling mistake", "detailed (two sentences)"]
IDENTITY = ["Who are you?", "What is your name?", "Who made you?", "Are you a robot?", "What can you do?",
            "How do you know things?", "Are you smart?", "Do you have feelings?", "Where do you live?",
            "How old are you?", "Hi!", "Hello there", "Good morning!", "How are you?", "Thanks!", "Bye!"]

EXAMPLES = ["What do frogs eat?", "Can you help me write a birthday message for my mom?",
            "why do cats purr", "I'm nervous about my test tomorrow. Any tips?", "Tell me a fun fact about space!",
            "How do I make pancakes?", "What's the difference between a lake and a pond?",
            "I'm bored. What could I do this afternoon?", "Is it bad to drink soda every day?",
            "Can you explain what a computer program is?", "What's your favorite season and why?",
            "How can I be a better friend?"]
EXAMPLE_KEYS: set[str] = set()         # filled below, after norm_key exists
ASSISTANT_VOICE = re.compile(r"\b(?:how (?:can|may) i (?:help|assist)|can i help you|i(?:'m| am) here to help|"
                             r"let me know (?:if|what|how)|how can i support you)\b", re.I)
META = re.compile(r"follow-?up|here(?:'|’)?s the (?:response|message|answer)|^(?:person|ai|user|assistant)\s*:|"
                  r"\bmessage \d|write (?:a|the) (?:message|reply)", re.I | re.M)
LIST_MARK = re.compile(r"^(?:(?:[-*•]|\d+[.)])\s*)+")
QUOTES = "\"'“”‘’"

BANNED = re.compile(r"qwen|alibaba|deepseek|openai|chatgpt|gpt-4|gpt-3|anthropic|claude|gemini|llama|meta ai|"
                    r"language model|<think>|</think>|as an ai developed|i was (?:created|developed) by", re.I)


# ----------------------------------------------------------------------------- small helpers

def conv_dir(paths) -> Path:
    return paths.data / CONV_DIR


def norm_key(text: str) -> str:
    """Duplicate check: lowercase letters and digits only."""
    return hashlib.sha256(re.sub(r"[^a-z0-9]+", "", text.lower()).encode()).hexdigest()[:20]


EXAMPLE_KEYS.update(norm_key(e) for e in EXAMPLES)


def ascii_share(text: str) -> float:
    letters = [c for c in text if c.isalpha()]
    return sum(c.isascii() for c in letters) / len(letters) if letters else 0.0


def tidy(text: str) -> str:
    """Remove Markdown marks and emoji a small brain should not learn to type."""
    import unicodedata
    text = "".join(ch for ch in text if unicodedata.category(ch) != "So" and not 0xFE00 <= ord(ch) <= 0xFE0F
                   and ord(ch) != 0x200D)
    text = text.replace("**", "").replace("__", "")
    text = re.sub(r"(?m)^\s{0,3}#{1,6}\s*", "", text)
    text = re.sub(r"\n{3,}", "\n\n", text)
    return text.strip().strip('"').strip()


def check_question(q: str) -> str | None:
    """The question tidied, or None if it is not usable."""
    q = tidy(q)
    while True:                           # teachers write things like: - "- Can you ...?"
        before = q
        q = LIST_MARK.sub("", q).strip().strip(QUOTES).strip()
        if q == before:
            break
    if norm_key(q) in EXAMPLE_KEYS:
        return None                       # the teacher copied one of our examples
    words = len(q.split())
    if words < 1 or words > 60 or ascii_share(q) < 0.85 or BANNED.search(q):
        return None
    if ASSISTANT_VOICE.search(q) or META.search(q):
        return None                       # written as if by the AI, or instructions instead of a message
    if re.match(r"(?i)^(here are|sure|message \d|okay)", q):
        return None
    return q


def repeats(question: str, answer: str) -> bool:
    """True if the answer is mostly the question said again."""
    qw = re.findall(r"[a-z']+", question.lower())
    aw = re.findall(r"[a-z']+", answer.lower())
    if not qw or not aw:
        return False
    shared = sum(1 for w in aw if w in set(qw))
    return shared / len(aw) >= 0.7 and len(aw) <= 1.5 * len(qw) + 3


def check_answer(a: str, finished: bool, question: str | None = None) -> tuple[str | None, str]:
    """(answer tidied, '') or (None, reason it was dropped)."""
    if not finished:
        return None, "unfinished"
    a = tidy(a)
    if question is not None and repeats(question, a):
        return None, "repeats the question"
    if META.search(a):
        return None, "instructions instead of an answer"
    words = len(a.split())
    if words < 2:
        return None, "empty"
    if words > 200:
        return None, "too long"
    if BANNED.search(a):
        return None, "names another AI"
    if ascii_share(a) < 0.85:
        return None, "not English"
    return a, ""


def parse_questions(text: str) -> list[str]:
    out = []
    for line in text.splitlines():
        line = line.strip()
        if not line:
            continue
        if not re.match(r"^(?:[-*•]|\d+[.)])\s+", line):
            continue
        q = check_question(line)
        if q:
            out.append(q)
    return out


def question_prompt(rng: random.Random) -> tuple[list[dict], str]:
    topic = rng.choice(TOPICS)
    ex = rng.sample(EXAMPLES, 2)
    msg = (f"Write {QUESTIONS_PER_PROMPT} different messages that {rng.choice(WHO)} might send to a friendly AI "
           f"chatbot. The person writes them to the AI (asking or telling it something). "
           f"Kind of message: {rng.choice(KINDS)}. Topic: {topic}. Style: {rng.choice(STYLES)}. "
           f"Each message must make sense on its own and be different from the others. Put each message on its own "
           f"line starting with \"- \". Write only the messages.\n"
           f"Two examples of messages on other topics (do not copy them):\n- {ex[0]}\n- {ex[1]}")
    return [{"role": "user", "content": msg}], topic


def follow_up_prompt(q: str, a: str) -> list[dict]:
    msg = (f"Here is the start of a chat between a person and an AI:\n\nPerson: {q}\nAI: {a}\n\n"
           f"Write the person's next message: a natural follow-up of at most 30 words. "
           f"Write only that message, without \"Person:\".")
    return [{"role": "user", "content": msg}]


def to_chat(messages: list[dict]) -> list[dict]:
    """Our roles (user/brain) to the teacher's (user/assistant), with MyBrain's instructions first."""
    out = [{"role": "system", "content": SYSTEM}]
    for m in messages:
        out.append({"role": "user" if m["role"] == "user" else "assistant", "content": m["content"]})
    return out


def count_conversations(paths) -> int:
    """Fast count (lines) for the start screen."""
    folder = conv_dir(paths)
    if not folder.exists():
        return 0
    n = 0
    for f in folder.glob("*.jsonl"):
        with open(f, "rb") as fh:
            n += sum(1 for line in fh if line.strip())
    return n


def read_conversations(folder: Path) -> tuple[list[dict], int]:
    """All conversations in the folder's .jsonl files, and the number of damaged lines skipped."""
    convs, bad = [], 0
    if not folder.exists():
        return convs, bad
    for f in sorted(folder.glob("*.jsonl")):
        with open(f, "r", encoding="utf-8", errors="replace") as fh:
            for line in fh:
                line = line.strip()
                if not line:
                    continue
                try:
                    obj = json.loads(line)
                    msgs = obj["messages"]
                    if not (isinstance(msgs, list) and len(msgs) >= 2):
                        raise ValueError
                    convs.append(obj)
                except (ValueError, KeyError, TypeError):
                    bad += 1          # a line cut off when the window closed
    return convs, bad


def write_sources(folder: Path, counts: Counter, words: Counter) -> None:
    from .teachers import CATALOG
    lic = {s.repo: s.license for s in CATALOG}
    lines = ["# Conversations written by teacher models", "",
             "These conversations were written on this PC by open models (the teachers) for MyBrain to learn",
             "from. MyBrain never uses the teachers' weights: it starts random and only reads this text.", "",
             "| Teacher | License | Conversations | Words |", "|---|---|---|---|"]
    for repo, n in counts.most_common():
        lines.append(f"| {repo} | {lic.get(repo, 'see the model page')} | {n:,} | {words[repo]:,} |")
    lines.append("")
    write_text_atomic(folder / "SOURCES.md", "\n".join(lines) + "\n")


def write_text_atomic(path: Path, text: str) -> None:
    tmp = path.with_suffix(path.suffix + ".tmp")
    tmp.write_text(text, encoding="utf-8")
    os.replace(tmp, path)


def chatdata_options(cmd) -> dict:
    o = cmd.options
    out: dict = {"teacher": o.get("teacher", "auto")}
    if "conversations" in o:
        n = parse_number(o["conversations"], "number of conversations")
        if n < 1:
            raise UserError("conversations must be at least 1; for example conversations=5000.")
        out["target"] = n
    if "hours" in o:
        h = parse_float(o["hours"], "number of hours")
        if h <= 0:
            raise UserError("hours must be more than 0; for example hours=2.")
        out["hours"] = h
    return out


# ----------------------------------------------------------------------------- the writer

class ChatWriter:
    def __init__(self, app, plan=None, load_teacher=None):
        self.app = app
        self.paths = app.paths
        self.controls = app.controls
        self.console = app.console
        self.folder = conv_dir(self.paths)
        self.plan = plan                    # tests give their own plan and fake teachers
        self.load_teacher = load_teacher
        self.screen = None
        self.dropped: Counter = Counter()
        self.session_made = 0
        self.session_start = time.monotonic()
        self.last_conv: dict | None = None
        self.current = None

    def say(self, msg: str) -> None:
        self.app.say(msg)

    def run(self, opts: dict) -> None:
        from .hardware import detect
        from .keys import KeyReader
        from .shutdown import TrainingSignals
        from .teachers import choose
        hw = detect(self.paths.root)
        target = int(opts.get("target") or DEFAULT_TARGET)
        hours = opts.get("hours")
        t0 = time.monotonic()
        self.say("[1/2] Choosing the teacher ...")
        if self.plan is not None:
            plan, why = self.plan, "the teachers given by the test."
        else:
            plan, why = choose(opts.get("teacher", "auto"), hw)
        self.say(f"  {why}")
        self.folder.mkdir(parents=True, exist_ok=True)
        convs, bad = read_conversations(self.folder)
        self.seen = {norm_key(c["messages"][0]["content"]) for c in convs}
        self.counts = Counter(c.get("teacher", "?") for c in convs)
        self.words = Counter()
        for c in convs:
            self.words[c.get("teacher", "?")] += sum(len(m["content"].split()) for m in c["messages"])
        self.total = len(convs)
        if bad:
            self.say(f"  Skipped {bad} damaged line{'s' if bad != 1 else ''} (cut off when MyBrain was closed).")
        self.say(f"  {self.total:,} conversations are already written; the goal is {target:,}.")
        self.say(f"[1/2] done in {time.monotonic() - t0:.1f} s")
        if self.total >= target:
            self.say(f"The goal of {target:,} conversations is already reached; use conversations= to ask for more, "
                     f"for example /chatdata conversations={target * 2}.")
            return
        self.controls.reset()
        keys = KeyReader(self.controls)
        rng = random.Random(opts["seed"] if "seed" in opts else int(time.time() * 1000) & 0xFFFFFFFF)
        self.say("[2/2] Writing conversations. Press C to stop (everything written so far is kept), P to pause, "
                 "T to show one.")
        screen = self.screen = _Screen(self) if self.console.is_terminal else None
        outcome = "stopped"
        try:
            with TrainingSignals(self.controls):
                keys.start()
                self.controls.training_active = True
                if screen:
                    screen.start()
                try:
                    outcome = self._loop(plan, hw, target, hours, rng, screen)
                finally:
                    self.controls.training_active = False
                    if screen:
                        screen.stop()
                    keys.stop()
                    if self.current is not None:
                        self.current.close()
                        self.current = None
        except StopTraining:
            outcome = "stopped"
        if self.controls.emergency.is_set():
            self.controls.emergency_done.set()
            raise EmergencyExit()
        write_sources(self.folder, self.counts, self.words)
        made = self.session_made
        mins = (time.monotonic() - self.session_start) / 60
        reason = {"done": "the goal is reached", "hours": "the hours= limit is reached",
                  "stopped": "you stopped it"}.get(outcome, outcome)
        self.say(f"Done ({reason}): {made:,} new conversations in {mins:.0f} minutes; {self.total:,} in total in "
                 f"data/{CONV_DIR}/. Dropped answers: " + (", ".join(f"{n} {k}" for k, n in self.dropped.most_common())
                                                           or "none") + ".")
        self.say("Type /train new to train a brain on them (it also learns your other text), or /chatdata to write more.")

    # -- choosing who writes next
    def _next_spec(self, plan):
        if len(plan) == 1:
            return plan[0][0]
        share = sum(w for _, w in plan)
        made = {spec.repo: self.counts.get(spec.repo, 0) for spec, _ in plan}
        total = sum(made.values()) + 1
        return min(plan, key=lambda p: made[p[0].repo] / total - p[1] / share)[0]

    def _load(self, spec, hw):
        if self.current is not None and self.current.spec.repo == spec.repo:
            return self.current
        if self.current is not None:
            self.say(f"Switching teacher to {spec.repo} ...")
            self.current.close()
            self.current = None
        if self.load_teacher is not None:
            self.current = self.load_teacher(spec)
            return self.current
        from .teachers import Teacher, download
        path = download(spec, self.paths.cache / "teachers", hw.disk_free, self.say, self._stop_flag)
        self.say(f"Loading {spec.repo} on the {'GPU' if hw.device == 'cuda' else 'processor'} ...")
        self.current = Teacher(spec, path, hw)
        return self.current

    def _loop(self, plan, hw, target, hours, rng, screen) -> str:
        c = self.controls
        start = time.monotonic()
        empty_batches = 0
        last_line = time.monotonic()
        while True:
            if c.emergency.is_set() or c.stop_requested:
                return "stopped"
            if self.total >= target:
                return "done"
            if hours is not None and time.monotonic() - start >= hours * 3600:
                return "hours"
            if c.paused:
                self.say("Paused: the teacher is idle. Press P to continue.")
                while c.paused and not c.stop_requested and not c.emergency.is_set():
                    if screen:
                        screen.tick(paused=True)
                    time.sleep(0.1)
                continue
            if c.sample_requested:
                c.sample_requested = False
                self._show_last()
            spec = self._next_spec(plan)
            teacher = self._load(spec, hw)
            round_left = ROUND.get(spec.family, 400)
            while round_left > 0 and self.total < target and not (c.stop_requested or c.emergency.is_set() or c.paused):
                if hours is not None and time.monotonic() - start >= hours * 3600:
                    break
                made = self._one_batch(teacher, rng, min(target - self.total, teacher.batch))
                if made is None:
                    break
                empty_batches = 0 if made else empty_batches + 1
                if empty_batches >= 20:
                    raise UserError(f"{teacher.spec.repo} wrote 20 batches in a row with no usable conversation "
                                    f"(dropped: " + ", ".join(f"{n} {k}" for k, n in self.dropped.most_common(3))
                                    + "); try another teacher, for example teacher=qwen.")
                round_left -= max(1, made)
                if c.sample_requested:
                    c.sample_requested = False
                    self._show_last()
                if screen:
                    screen.tick()
                elif time.monotonic() - last_line >= 30:
                    last_line = time.monotonic()
                    self.say(self.status_line())

    def _stop_flag(self) -> bool:
        """Checked by the teacher after every word-piece it writes, so C works within a moment."""
        if self.screen is not None:
            self.screen.tick(paused=False)
        c = self.controls
        return bool(c.stop_requested or c.emergency.is_set())

    def _one_batch(self, teacher, rng, want: int) -> int | None:
        """Write about `want` new conversations. Returns how many were kept, or None after a stop."""
        want = max(1, want)
        # 1. questions (a few fixed ones about MyBrain itself now and then)
        questions: list[tuple[str, str]] = []
        if rng.random() < 0.05:
            q = rng.choice(IDENTITY)
            questions.append((q, "about MyBrain"))
        n_prompts = max(1, -(-want // QUESTIONS_PER_PROMPT))
        prompts, topics = [], []
        for _ in range(n_prompts):
            msgs, topic = question_prompt(rng)
            prompts.append(teacher.prompt(msgs))
            topics.append(topic)
        res = teacher.generate(prompts, QUESTION_TOKENS, 0.9, 0.95, self._stop_flag)
        if res is None:
            return None
        for (text, _), topic in zip(res, topics):
            for q in parse_questions(text):
                questions.append((q, topic))
        fresh = []
        for q, topic in questions:
            k = norm_key(q)
            if k in self.seen and topic != "about MyBrain":
                self.dropped["duplicate questions"] += 1
                continue
            self.seen.add(k)
            fresh.append((q, topic))
        fresh = fresh[:want]
        if not fresh:
            return 0
        # 2. answers
        convs = [[{"role": "user", "content": q}] for q, _ in fresh]
        res = teacher.generate([teacher.prompt(to_chat(m)) for m in convs], ANSWER_TOKENS, 0.7, 0.8, self._stop_flag)
        if res is None:
            return None
        kept = []
        for msgs, (q, topic), (text, finished) in zip(convs, fresh, res):
            a, why = check_answer(text, finished, q)
            if a is None:
                self.dropped[why] += 1
                continue
            msgs.append({"role": "brain", "content": a})
            kept.append((msgs, topic))
        # 3. follow-ups for some of them
        follow = [k for k in kept if rng.random() < FOLLOW_UP_SHARE]
        if follow:
            res = teacher.generate([teacher.prompt(follow_up_prompt(m[0]["content"], m[1]["content"])) for m, _ in follow],
                                   80, 0.9, 0.95, self._stop_flag)
            if res is None:
                return None
            asked = []
            for (msgs, topic), (text, finished) in zip(follow, res):
                q2 = check_question(text.splitlines()[0] if text.strip() else "") if finished else None
                if q2:
                    asked.append((msgs, q2))
            if asked:
                res = teacher.generate([teacher.prompt(to_chat(m + [{"role": "user", "content": q2}])) for m, q2 in asked],
                                       ANSWER_TOKENS, 0.7, 0.8, self._stop_flag)
                if res is None:
                    return None
                for (msgs, q2), (text, finished) in zip(asked, res):
                    a2, why = check_answer(text, finished, q2)
                    if a2 is None:
                        self.dropped[why] += 1
                        continue
                    msgs += [{"role": "user", "content": q2}, {"role": "brain", "content": a2}]
        # 4. save (append, then flush to disk)
        if not kept:
            return 0
        out = self.folder / f"{teacher.spec.key}.jsonl"
        lines = []
        for msgs, topic in kept:
            obj = {"messages": msgs, "teacher": teacher.spec.repo, "topic": topic, "made": now_iso()}
            lines.append(json.dumps(obj, ensure_ascii=False))
            self.counts[teacher.spec.repo] += 1
            self.words[teacher.spec.repo] += sum(len(m["content"].split()) for m in msgs)
            self.last_conv = obj
        with open(out, "a", encoding="utf-8") as f:
            f.write("\n".join(lines) + "\n")
            f.flush()
            os.fsync(f.fileno())
        self.total += len(kept)
        self.session_made += len(kept)
        return len(kept)

    def status_line(self) -> str:
        t = self.current
        elapsed = time.monotonic() - self.session_start
        rate = self.session_made / elapsed * 60 if elapsed > 0 else 0.0
        speed = f"{fmt_int(t.tokens_per_second())} tokens/s, " if t and t.tokens_per_second() else ""
        return (f"  {fmt_int(self.total)} conversations ({fmt_int(self.session_made)} new), {speed}"
                f"{rate:.1f} conversations/min, running {fmt_clock(elapsed)}")

    def _show_last(self) -> None:
        if not self.last_conv:
            self.say("No conversation written yet in this session.")
            return
        for m in self.last_conv["messages"]:
            who = "You" if m["role"] == "user" else "MyBrain"
            self.say(f"  {who}: {m['content']}")

    def folder_bytes(self) -> int:
        return sum(f.stat().st_size for f in self.folder.glob("*.jsonl")) if self.folder.exists() else 0


class _Screen:
    """A small live panel, redrawn at most 4 times per second."""

    def __init__(self, writer: ChatWriter):
        self.w = writer
        self.live = None
        self.next_due = 0.0
        self.target = None

    def start(self) -> None:
        from rich.live import Live
        self.live = Live(self._render(False), console=self.w.console, auto_refresh=False, transient=False)
        self.live.start()

    def stop(self) -> None:
        if self.live is not None:
            self.live.update(self._render(False), refresh=True)
            self.live.stop()
            self.live = None

    def tick(self, paused: bool = False) -> None:
        now = time.monotonic()
        if self.live is None or now < self.next_due:
            return
        self.live.update(self._render(paused), refresh=True)
        self.next_due = now + 0.25

    def _render(self, paused: bool):
        from rich.console import Group
        from rich.panel import Panel
        from rich.table import Table
        from rich.text import Text
        w = self.w
        t = w.current
        elapsed = time.monotonic() - w.session_start
        rate = w.session_made / elapsed if elapsed > 0 and w.session_made else 0.0
        g = Table.grid(padding=(0, 2))
        g.add_column(min_width=16)
        g.add_column()
        g.add_row("Teacher", t.spec.repo if t else "loading ...")
        g.add_row("Conversations", f"{fmt_int(w.total)} written, {fmt_int(w.session_made)} in this session")
        g.add_row("Words", fmt_count(sum(w.words.values())))
        g.add_row("Files", f"{fmt_bytes(w.folder_bytes())} in data/{CONV_DIR}/")
        if t and t.tokens_per_second() > 0:
            g.add_row("Speed", f"{fmt_int(t.tokens_per_second())} tokens/s, {rate * 60:.1f} conversations/min")
        else:
            g.add_row("Speed", "measuring")
        g.add_row("Dropped", ", ".join(f"{n} {k}" for k, n in w.dropped.most_common(3)) or "none")
        g.add_row("Running", fmt_clock(elapsed) + ("  PAUSED" if paused else ""))
        parts = [Text("Teachers are writing conversations for your brain", style="bold"), g]
        if w.last_conv:
            m = w.last_conv["messages"]
            q, a = m[0]["content"], m[1]["content"]
            parts.append(Text(f'Last: "{q[:70]}" -> "{a[:90]}{" ..." if len(a) > 90 else ""}"', style="italic"))
        if w.controls.stop_requested:
            parts.append(Text("Stopping (the batch in progress is thrown away)...", style="bold yellow"))
        parts.append(Text("[C] stop  [P] pause  [T] show a conversation", style="cyan"))
        return Panel(Group(*parts), border_style="yellow" if paused else "green")
