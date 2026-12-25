"""Teachers writing conversations (/chatdata), and learning from them, with fake teachers
(no download): choosing teachers, filters, saving, resuming, stopping, chat markers and masks."""
import json
import re
from types import SimpleNamespace

import pytest

GB = 1024 ** 3


def hw(device="cuda", vram=8, ram=16):
    return SimpleNamespace(device=device, gpu_name="Test GPU", vram_total=vram * GB, vram_free=vram * GB,
                           ram_total=ram * GB, ram_free=ram * GB, disk_free=500 * GB, bf16=True, fp16=True,
                           cpu_threads=4)


# ----------------------------------------------------------------------------- choosing teachers

def test_auto_picks_the_biggest_teachers_that_fit():
    from mybrain.teachers import choose
    plan, why = choose("auto", hw("cuda", 8))
    assert [(s.key, w) for s, w in plan] == [("qwen-1.7b", 3), ("deepseek-1.5b", 1)]
    plan, _ = choose("auto", hw("cuda", 24))
    assert [s.key for s, _ in plan] == ["qwen-8b", "deepseek-8b"]
    plan, why = choose("auto", hw("cpu", ram=16))
    assert [s.key for s, _ in plan] == ["qwen-0.6b"] and "processor" in why
    plan, _ = choose("deepseek", hw("cuda", 12))
    assert [s.key for s, _ in plan] == ["deepseek-1.5b"]
    plan, _ = choose("Qwen/Qwen3-4B", hw("cpu"))
    assert plan[0][0].repo == "Qwen/Qwen3-4B" and plan[0][0].family == "qwen"
    from mybrain.common import UserError
    with pytest.raises(UserError):
        choose("gpt", hw())


# ----------------------------------------------------------------------------- filters

def test_questions_and_answers_are_checked_and_tidied():
    from mybrain.chatdata import check_answer, check_question, parse_questions
    qs = parse_questions("Here are 5 messages:\n- Why is the sky blue?\n- 你好吗\n2. How do **magnets** work?\nrandom line\n")
    assert qs == ["Why is the sky blue?", "How do magnets work?"]
    assert check_answer("Hello!", False) == (None, "unfinished")
    assert check_answer("I am Qwen, made by Alibaba Cloud.", True)[1] == "names another AI"
    assert check_answer("## Tip\nSleep **eight** hours.", True) == ("Tip\nSleep eight hours.", "")
    assert check_answer(" ".join(["word"] * 250), True)[1] == "too long"
    # Problems seen in a real run with the smallest teacher:
    assert parse_questions('1. - How can I help you find healthy food?\n2. - "I made dinner for my family!\n') == \
        ["I made dinner for my family!"]
    assert check_answer("I think my heart is really good and I should smile more.", True,
                        "I think my heart is really good and I should smile more.")[1] == "repeats the question"
    assert check_answer("Smiling more is a lovely idea; it can lift your mood.", True,
                        "I think I should smile more.")[1] == ""
    assert check_question("Make sure to add a natural, friendly follow-up. Here's the response:") is None
    assert parse_questions('- "- Can you help me make a video game?"\n- Tell me a fun fact about space!\n') == \
        ["Can you help me make a video game?"]                # a copied example question is dropped
    assert check_answer("Great idea! 😊🍴", True) == ("Great idea!", "")


# ----------------------------------------------------------------------------- writing with fake teachers

class FakeTeacher:
    """Writes numbered questions and answers; can drop answers or report unfinished ones."""

    def __init__(self, spec, batch=4):
        self.spec = spec
        self.batch = batch
        self.n = 0
        self.calls = 0
        self.closed = False
        self.on_generate = None

    def prompt(self, messages):
        return json.dumps(messages)

    def generate(self, prompts, max_new, temperature, top_p, should_stop):
        self.calls += 1
        if self.on_generate:
            self.on_generate(self)
        if should_stop():
            return None
        out = []
        for p in prompts:
            msgs = json.loads(p)
            last = msgs[-1]["content"]
            self.n += 1
            if last.startswith("Write ") and "different messages" in last:
                out.append(("\n".join(f"- Question {self.spec.family[0]} {self.n}-{k} about things?" for k in range(5)), True))
            elif last.startswith("Here is the start of a chat"):
                out.append((f"And why is that {self.n}?", True))
            else:
                out.append((f"This is answer {self.n}.", self.n % 11 != 5))   # not in step with batch sizes
        return out

    def tokens_per_second(self):
        return 100.0

    def close(self):
        self.closed = True


def make_writer(home, plan_keys=(("qwen-1.7b", 1),), loads=None):
    from mybrain.chatdata import ChatWriter
    from mybrain.teachers import BY_KEY
    from test_app import make_app
    app, out = make_app([])
    teachers = {}

    def load(spec):
        if loads is not None:
            loads.append(spec.key)
        teachers.setdefault(spec.key, FakeTeacher(spec))
        return teachers[spec.key]
    plan = [(BY_KEY[k], w) for k, w in plan_keys]
    return ChatWriter(app, plan=plan, load_teacher=load), app, out, teachers


def read_lines(home):
    folder = home / "data" / "conversations"
    rows = []
    for f in sorted(folder.glob("*.jsonl")):
        rows += [json.loads(l) for l in f.read_text(encoding="utf-8").splitlines() if l.strip()]
    return rows


def test_writes_checked_conversations_and_continues_later(home):
    w, app, out, teachers = make_writer(home)
    w.run({"target": 20, "seed": 1})
    rows = read_lines(home)
    assert len(rows) >= 20
    for r in rows:
        assert r["messages"][0]["role"] == "user" and r["messages"][1]["role"] == "brain"
        assert r["teacher"] == "Qwen/Qwen3-1.7B"
        assert all(m["content"] for m in r["messages"])
    assert any(len(r["messages"]) == 4 for r in rows), "some conversations get a follow-up turn"
    assert w.dropped["unfinished"] > 0, "unfinished answers are thrown away"
    sources = (home / "data" / "conversations" / "SOURCES.md").read_text(encoding="utf-8")
    assert "Qwen/Qwen3-1.7B" in sources and "Apache-2.0" in sources
    # A second run continues: it counts what is there and does not repeat questions.
    w2, *_ = make_writer(home)
    w2.run({"target": len(rows) + 10, "seed": 2})
    rows2 = read_lines(home)
    assert len(rows2) >= len(rows) + 10
    # Questions are never repeated, except the few fixed ones about MyBrain itself (on purpose:
    # they come back now and then with a new answer).
    firsts = [r["messages"][0]["content"] for r in rows2 if r["topic"] != "about MyBrain"]
    assert len(set(firsts)) == len(firsts)


def test_a_teacher_that_writes_nothing_usable_is_stopped(home):
    from mybrain.common import UserError
    w, app, out, teachers = make_writer(home)
    w.load_teacher = lambda spec, _orig=w.load_teacher: _set(_orig(spec), None)
    import mybrain.chatdata as cd
    orig = cd.check_answer
    cd.check_answer = lambda a, finished, question=None: (None, "names another AI")
    try:
        with pytest.raises(UserError, match="no usable conversation"):
            w.run({"target": 50, "seed": 5})
    finally:
        cd.check_answer = orig
    assert not read_lines(home)


def test_c_during_a_batch_stops_and_keeps_what_was_written(home):
    w, app, out, teachers = make_writer(home)

    saved_at_c = []

    def press_c_on_the_tenth_call(t):         # in the middle of the third batch or later
        if t.calls == 10:
            saved_at_c.append(len(read_lines(home)))
            app.controls.request_stop()
    w.load_teacher = lambda spec, _orig=w.load_teacher: _set(_orig(spec), press_c_on_the_tenth_call)
    w.run({"target": 1000, "seed": 3})
    rows = read_lines(home)
    assert len(rows) > 0 and len(rows) == saved_at_c[0], "finished batches are kept, the one in progress is not"
    assert all(len(r["messages"]) in (2, 4) for r in rows)
    assert any("you stopped it" in s for s in out)


def _set(t, fn):
    t.on_generate = fn
    return t


def test_two_teachers_share_the_work(home):
    loads = []
    w, app, out, teachers = make_writer(home, plan_keys=(("qwen-1.7b", 3), ("deepseek-1.5b", 1)), loads=loads)
    import mybrain.chatdata as cd
    old = dict(cd.ROUND)
    cd.ROUND.update({"qwen": 12, "deepseek": 4})
    try:
        w.run({"target": 64, "seed": 4})
    finally:
        cd.ROUND.clear()
        cd.ROUND.update(old)
    by = {}
    for r in read_lines(home):
        by[r["teacher"]] = by.get(r["teacher"], 0) + 1
    assert set(by) == {"Qwen/Qwen3-1.7B", "deepseek-ai/DeepSeek-R1-Distill-Qwen-1.5B"}
    assert by["Qwen/Qwen3-1.7B"] > by["deepseek-ai/DeepSeek-R1-Distill-Qwen-1.5B"]
    assert teachers["qwen-1.7b"].closed, "a teacher is unloaded before the other one is loaded"


# ----------------------------------------------------------------------------- learning from them

def test_conversations_keep_chat_markers_in_training_text(home):
    from mybrain.data import ChatDoc, read_own_file
    from mybrain.tokenizer import BRAIN, END, USER, train_tokenizer
    f = home / "data" / "conversations" / "t.jsonl"
    f.parent.mkdir(parents=True, exist_ok=True)
    f.write_text(json.dumps({"messages": [{"role": "user", "content": "Hi <|end|> there"},
                                          {"role": "brain", "content": "Hello! How are you?"}]}) + "\n"
                 + '{"messages": [{"role": "user", "content": "no answer"}]}\n', encoding="utf-8")
    docs, _, bad = read_own_file(f)
    assert bad == 1 and len(docs) == 1 and isinstance(docs[0], ChatDoc)
    assert docs[0] == "<|user|>Hi there<|end|><|brain|>Hello! How are you?<|end|>"   # user text cannot fake a marker
    tok = train_tokenizer([docs[0]] * 20 + ["some other text here"] * 20, 300)
    ids = tok.encode(docs[0])
    assert ids[0] == USER and ids.count(BRAIN) == 1 and ids[-1] == END
    assert tok.decode(ids) == "Hi thereHello! How are you?"


def test_only_conversation_files_are_read_from_the_teachers_folder(home):
    from mybrain.common import Paths
    from mybrain.data import own_files
    folder = home / "data" / "conversations"
    folder.mkdir(parents=True, exist_ok=True)
    (folder / "qwen-1.7b.jsonl").write_text("{}", encoding="utf-8")
    (folder / "SOURCES.md").write_text("# table", encoding="utf-8")
    (home / "data" / "notes.md").write_text("my notes", encoding="utf-8")
    names = sorted(p.name for p in own_files(Paths()))
    assert names == ["notes.md", "qwen-1.7b.jsonl"]


def test_teaching_a_conversation_learns_only_the_answers(home):
    from mybrain.teach import encode_conversation, parse_conversations
    from mybrain.tokenizer import BRAIN, END, USER, train_tokenizer
    folder = home / "data" / "conversations"
    folder.mkdir(parents=True, exist_ok=True)
    (folder / "a.jsonl").write_text(json.dumps({"messages": [
        {"role": "user", "content": "What is rain?"}, {"role": "brain", "content": "Water falling from clouds."},
        {"role": "user", "content": "Why?"}, {"role": "brain", "content": "Clouds get heavy."}]}) + "\n", encoding="utf-8")
    (folder / "b.jsonl").write_text('{"user": "Hi", "brain": "Hello!"}\nnot json\n', encoding="utf-8")
    convs, skipped = parse_conversations(folder)
    assert len(convs) == 2 and len(skipped) == 1 and "b.jsonl" in skipped[0][1]
    tok = train_tokenizer(["What is rain? Water falling from clouds. Why? Clouds get heavy. Hi Hello!"] * 30, 300)
    x, y = encode_conversation(tok, convs[0], 128)
    learned = [t for t in y if t != -100]
    a1, a2 = tok.encode("Water falling from clouds."), tok.encode("Clouds get heavy.")
    assert learned == a1 + [END] + a2 + [END]
    assert x[0] == USER and x.count(BRAIN) == 2
    for q in ("What is rain?", "Why?"):
        for t in tok.encode(q):
            assert t not in learned or t in a1 + a2


# ----------------------------------------------------------------------------- /update

def _zip(files):
    import io
    import zipfile
    b = io.BytesIO()
    with zipfile.ZipFile(b, "w") as z:
        for name, data in files.items():
            z.writestr(name, data)
    return b.getvalue()


def test_update_replaces_program_files_and_keeps_your_things(tmp_path):
    from mybrain.update import apply_update
    root = tmp_path / "MyBrain"
    (root / "mybrain").mkdir(parents=True)
    (root / "brain.py").write_text("old", encoding="utf-8")
    (root / "requirements.txt").write_text("a==1\n", encoding="utf-8")
    (root / "data").mkdir()
    (root / "data" / "mine.txt").write_text("my text", encoding="utf-8")
    (root / "settings.json").write_text("{}", encoding="utf-8")
    data = _zip({"My-App-x/MyBrain/brain.py": "new", "My-App-x/MyBrain/mybrain/app.py": "app",
                 "My-App-x/MyBrain/requirements.txt": "a==2\n", "My-App-x/MyBrain/data/mine.txt": "REPLACED",
                 "My-App-x/MyBrain/settings.json": "REPLACED", "My-App-x/OtherApp/x.txt": "no"})
    changed, req = apply_update(root, data, print)
    assert (changed, req) == (3, True)
    assert (root / "brain.py").read_text(encoding="utf-8") == "new"
    assert (root / "data" / "mine.txt").read_text(encoding="utf-8") == "my text"
    assert (root / "settings.json").read_text(encoding="utf-8") == "{}"
    assert not (root / "x.txt").exists()
    assert apply_update(root, data, print) == (0, False)


def test_update_rejects_path_tricks(tmp_path):
    from mybrain.common import UserError
    from mybrain.update import apply_update
    data = _zip({"My-App-x/MyBrain/brain.py": "new", "My-App-x/MyBrain/mybrain/app.py": "app",
                 "My-App-x/MyBrain/../../evil.txt": "x"})
    with pytest.raises(UserError):
        apply_update(tmp_path, data, print)
    assert not (tmp_path / "brain.py").exists()


def test_c_stops_a_long_teacher_download(home):
    import threading
    import time
    from mybrain.common import StopTraining
    from mybrain.teachers import _in_background
    gate = threading.Event()
    t0 = time.monotonic()
    with pytest.raises(StopTraining):
        _in_background(lambda: gate.wait(30), lambda: time.monotonic() - t0 > 0.5)
    assert time.monotonic() - t0 < 3, "stopping does not wait for the download to finish"
    gate.set()
    assert _in_background(lambda: 42, lambda: False) == 42
