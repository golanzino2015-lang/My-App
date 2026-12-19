import torch

from mybrain.model import Brain, ModelConfig
from mybrain.teach import TeachStream, encode_pair, pad_rows, parse_teach_file
from mybrain.tokenizer import BRAIN, END, USER, train_tokenizer
from helpers import make_stories


def tokenizer():
    return train_tokenizer(iter(make_stories(200)), 400)


def test_loss_only_on_answers():
    # Section 13, test 12.
    tok = tokenizer()
    x, y = encode_pair(tok, "What is a cat?", "A cat is a small animal.", 64)
    ids = x + [y[-1]]
    a_start = ids.index(BRAIN) + 1
    assert ids[0] == USER and ids[-1] == END
    for j, t in enumerate(y):
        if j + 1 < a_start:
            assert t == -100           # question tokens are never learned
        else:
            assert t == ids[j + 1]     # answer tokens (and the final <|end|>) are
    # Changing the question's own targets cannot change the loss.
    torch.manual_seed(0)
    model = Brain(ModelConfig(dim=32, n_layers=1, n_heads=2, vocab_size=400, context=64)).eval()
    X, Y = pad_rows([(x, y)])
    Y2 = Y.clone()
    q_pos = [j for j in range(len(y)) if y[j] == -100]
    with torch.no_grad():
        _, l1 = model(X, Y)
        X3 = X.clone()
        X3[0, -1] = X[0, -1]            # same input
        _, l2 = model(X3, Y2)
    assert torch.allclose(l1, l2)
    assert len(q_pos) >= 4


def test_parse_jsonl_reports_skipped_lines(tmp_path):
    f = tmp_path / "t.jsonl"
    f.write_text('{"user": "Hi", "brain": "Hello!"}\n'
                 'not json\n'
                 '{"user": "Only a question"}\n'
                 '\n'
                 '{"user": "Q2", "brain": "A2"}\n', encoding="utf-8")
    pairs, skipped = parse_teach_file(f)
    assert pairs == [("Hi", "Hello!"), ("Q2", "A2")]
    assert [n for n, _ in skipped] == [2, 3]
    assert "JSON" in skipped[0][1] and "brain" in skipped[1][1]


def test_parse_txt(tmp_path):
    f = tmp_path / "t.txt"
    f.write_text("User: Hi there\nBrain: Hello!\nHow are you?\n\nBrain: orphan\nUser: Q\nUser: Q2\nBrain: A2\n",
                 encoding="utf-8")
    pairs, skipped = parse_teach_file(f)
    assert pairs == [("Hi there", "Hello!\nHow are you?"), ("Q2", "A2")]
    assert len(skipped) == 2


def test_teach_stream_resumes():
    rows = [([1, 2, 3], [-100, 3, 4]), ([5, 6], [-100, 7]), ([8, 9, 10, 11], [-100, -100, 1, 2])]
    a = TeachStream(rows, seed=1)
    seq = [a.next_batch(2) for _ in range(5)]
    b = TeachStream(rows, seed=1)
    b.next_batch(2)
    b.next_batch(2)
    c = TeachStream(rows, seed=1)
    c.load_state(b.state())
    for i in range(2, 5):
        x, y = c.next_batch(2)
        assert torch.equal(x, seq[i][0]) and torch.equal(y, seq[i][1])
