import json

import numpy as np
import pytest

from mybrain.common import Controls, Paths, StopTraining, UserError
from mybrain.data import (TextStage, TokenStream, choose_validation, clean_text, decode_bytes, doc_hash,
                          split_into_documents)
from mybrain.tokenizer import TokenStage, open_tokens, BrainTokenizer
from helpers import make_stories


def run_text(home, target, controls=None, docs=None):
    paths = Paths()
    stage = TextStage(paths.runs / "r" / "work", paths, controls or Controls(), lambda m: None, seed=1)
    if docs is not None:
        stage.dataset_override = lambda spec, start: iter(docs[start:])
    return stage, stage.run(target, "stories")


def test_duplicates_removed_and_validation_kept_apart(home):
    # Section 13, test 11.
    stories = make_stories(300, seed=3)
    data = "\n\n".join(stories[:200] + stories[:50])          # 50 exact duplicates in my files
    (home / "data" / "mine.txt").write_text(data, encoding="utf-8")
    (home / "data" / "copy.md").write_text("\n\n".join(stories[:20]), encoding="utf-8")
    dl = stories[150:300] + stories[150:170]                     # downloaded text overlaps too
    stage, m = run_text(home, 10**9, docs=dl)
    lines = [json.loads(l) for l in (stage.docs_path).read_text(encoding="utf-8").splitlines()]
    hashes = [d["h"] for d in lines]
    assert len(hashes) == len(set(hashes)), "a duplicate document survived"
    assert m["dups_removed"] > 0
    val = set(m["val_index"])
    assert len(val) == max(1, round(len(hashes) * 0.01))
    # No validation document also appears in the training set (by content).
    val_texts = {lines[i]["t"] for i in val}
    train_texts = {lines[i]["t"] for i in range(len(lines)) if i not in val}
    assert not (val_texts & train_texts)

    # The token files keep the split: validation tokens are exactly the validation documents.
    TokenStage(stage.work, Controls(), lambda m: None).run(512, m)
    tok = BrainTokenizer.from_file(stage.work / "tokenizer.json")
    train, offsets, valtok = open_tokens(stage.work)
    expected_val = sum(len(tok.encode(lines[i]["t"])) + 1 for i in sorted(val))
    assert len(valtok) == expected_val
    assert len(offsets) - 1 == len(lines) - len(val)


def test_validation_choice_is_fixed_by_seed():
    hashes = [doc_hash(f"doc {i}") for i in range(1000)]
    a = choose_validation(hashes, seed=5)
    assert a == choose_validation(hashes, seed=5)
    assert a != choose_validation(hashes, seed=6)
    assert len(a) == 10


def test_text_stage_stops_with_c_and_continues_without_repeating(home):
    stories = make_stories(3000, seed=4)
    controls = Controls()
    served = {"n": 0}

    def source(spec, start):
        for i, s in enumerate(stories[start:]):
            served["n"] += 1
            if start == 0 and i == 700:
                controls.press("c")
            yield s

    paths = Paths()
    stage = TextStage(paths.runs / "r" / "work", paths, controls, lambda m: None, seed=1)
    stage.dataset_override = source
    with pytest.raises(StopTraining):
        stage.run(10**9, "stories")
    progress = json.loads((stage.work / "text_progress.json").read_text())
    first = progress["ds_consumed"]
    assert 0 < first < 3000

    stage2 = TextStage(paths.runs / "r" / "work", paths, Controls(), lambda m: None, seed=1)
    stage2.dataset_override = source
    m = stage2.run(10**9, "stories")
    assert m["docs"] == 3000 and m["dups_removed"] == 0
    assert served["n"] <= first + 3000 - first + 300   # nothing re-downloaded beyond the last batch


def test_encodings_and_cleaning():
    text = "Caf\u00e9 \u2014 na\u00efve"
    assert decode_bytes(text.encode("utf-8"))[1] == "utf-8"
    assert decode_bytes(b"\xef\xbb\xbf" + text.encode("utf-8"))[0] == text
    assert decode_bytes(text.encode("utf-16"))[0] == text
    assert decode_bytes(text.encode("cp1252"))[1] == "windows-1252"
    assert clean_text("Lily said, \u00e2\u20ac\u0153Hello!\u00e2\u20ac\x9d") == "Lily said, \u201cHello!\u201d"
    assert clean_text("a\x00b\ufffdc  <|end|>d\r\n\r\n\r\n\r\ne") == "abc d\n\ne"
    assert clean_text("\ufb01ne") == "fine"   # NFKC


def test_split_into_documents_respects_limit():
    text = "\n\n".join(["word " * 300] * 10)
    docs = split_into_documents(text, max_words=1000)
    assert all(len(d.split()) <= 1000 for d in docs)
    assert sum(len(d.split()) for d in docs) == 3000


def test_offline_with_too_little_text_explains(home, monkeypatch):
    import mybrain.data as data
    monkeypatch.setattr(data, "check_dataset_online", lambda spec, timeout=20.0: (_ for _ in ()).throw(ConnectionError("x")))
    (home / "data" / "a.txt").write_text("\n\n".join(make_stories(20)), encoding="utf-8")
    paths = Paths()
    stage = TextStage(paths.runs / "r" / "work", paths, Controls(), lambda m: None, seed=1)
    with pytest.raises(UserError) as e:
        stage.run(10**6, "stories")
    assert "no internet" in str(e.value).lower()


def test_tokenizer_round_trip_and_specials(home):
    tok_texts = make_stories(500)
    from mybrain.tokenizer import train_tokenizer
    tok = train_tokenizer(iter(tok_texts), 600)
    for t in tok_texts[:50] + ["caf\u00e9 \u65e5\u672c \U0001f600 tabs\tand\nnewlines"]:
        assert tok.decode(tok.encode(t)) == t
    assert [tok.tok.token_to_id(s) for s in ("<|end|>", "<|user|>", "<|brain|>", "<|pad|>")] == [0, 1, 2, 3]


def test_token_stream_is_deterministic_and_resumable():
    rng = np.random.default_rng(0)
    tokens = rng.integers(0, 100, 5000).astype(np.uint16)
    offsets = np.array([0, 700, 1500, 3000, 5000], dtype=np.int64)
    a = TokenStream(tokens, offsets, 64, seed=3)
    batches = [a.next_batch(4) for _ in range(30)]
    b = TokenStream(tokens, offsets, 64, seed=3)
    for _ in range(10):
        b.next_batch(4)
    state = b.state()
    c = TokenStream(tokens, offsets, 64, seed=3)
    c.load_state(state)
    for i in range(10, 30):
        x, y = c.next_batch(4)
        assert (x == batches[i][0]).all() and (y == batches[i][1]).all()
    assert c.pass_idx >= 1          # 30*4*64 tokens is more than one pass: order was reshuffled
    x, y = batches[0]
    assert (x[:, 1:] == y[:, :-1]).all()
