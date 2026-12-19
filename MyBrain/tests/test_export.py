import json
import zipfile

import numpy as np
import pytest
import torch

from mybrain.common import UserError
from mybrain.export import MEMBERS, build_model, load_brain, read_brain_zip, write_brain_zip
from mybrain.model import Brain, ModelConfig
from mybrain.quantize import (dequantize_int4_groups, dequantize_int8_rows, max_error_bound, quantize_int4_groups,
                              quantize_int8_rows)
from mybrain.tokenizer import train_tokenizer
from helpers import make_stories


def tiny_brain(seed=0):
    torch.manual_seed(seed)
    return Brain(ModelConfig(dim=64, n_layers=2, n_heads=2, vocab_size=300, context=64))


def tok_json():
    return train_tokenizer(iter(make_stories(200)), 300).to_str()


def test_quantization_error_within_limits():
    torch.manual_seed(0)
    w = torch.randn(37, 100) * torch.rand(37, 1) * 3
    q, s = quantize_int8_rows(w)
    assert ((dequantize_int8_rows(q, s) - w).abs() <= max_error_bound(w, 8)).all()
    p, s4, cols = quantize_int4_groups(w)
    assert ((dequantize_int4_groups(p, s4, cols) - w).abs() <= max_error_bound(w, 4)).all()


@pytest.mark.parametrize("bits", [8, 4])
def test_export_and_load_round_trip(tmp_path, bits):
    # Section 13, test 5.
    model = tiny_brain()
    path = tmp_path / "b.brain.zip"
    size = write_brain_zip(path, model.state_dict(), model.cfg, tok_json(), {"name": "b"}, bits)
    assert set(zipfile.ZipFile(path).namelist()) == set(MEMBERS)
    params = model.num_parameters()
    assert size < params * (1.15 if bits == 8 else 0.7)          # about 1 or a bit over 0.5 bytes/param
    loaded = load_brain(path)
    for name, w in model.state_dict().items():
        w2 = loaded.model.state_dict()[name]
        if w.dim() == 1:
            assert torch.allclose(w, w2, atol=1e-3)
        else:
            assert ((w2 - w).abs() <= max_error_bound(w, bits)).all(), name
    x = torch.randint(0, 300, (2, 32))
    with torch.no_grad():
        a, la = model.eval()(x, x)
        b, lb = loaded.model(x, x)
    assert abs(float(la) - float(lb)) / float(la) < (0.01 if bits == 8 else 0.05)
    assert loaded.stats["bits"] == bits


def _rewrite(src, dst, change):
    with zipfile.ZipFile(src) as zin, zipfile.ZipFile(dst, "w", zipfile.ZIP_DEFLATED) as zout:
        for name in zin.namelist():
            data = zin.read(name)
            name, data = change(name, data)
            zout.writestr(name, data)


def test_changed_byte_is_detected(tmp_path):
    # Section 13, test 6 (first part).
    model = tiny_brain()
    good = tmp_path / "good.brain.zip"
    write_brain_zip(good, model.state_dict(), model.cfg, tok_json(), {}, 8)

    # 1) a byte inside weights.bin changed, zip rebuilt cleanly: the SHA-256 catches it
    def flip(name, data):
        if name == "weights.bin":
            data = bytearray(data)
            data[len(data) // 2] ^= 0xFF
            data = bytes(data)
        return name, data
    bad = tmp_path / "bad.brain.zip"
    _rewrite(good, bad, flip)
    with pytest.raises(UserError, match="checksum"):
        read_brain_zip(bad)

    # 2) a raw byte of the zip file itself changed
    raw = bytearray(good.read_bytes())
    raw[len(raw) // 3] ^= 0x55
    broken = tmp_path / "broken.brain.zip"
    broken.write_bytes(bytes(raw))
    with pytest.raises(UserError):
        read_brain_zip(broken)


def test_path_tricks_are_rejected(tmp_path):
    # Section 13, test 6 (second part).
    model = tiny_brain()
    good = tmp_path / "good.brain.zip"
    write_brain_zip(good, model.state_dict(), model.cfg, tok_json(), {}, 8)
    for evil in ("../evil.txt", "/etc/passwd", "..\\evil.txt", "C:/x.bin", "sub/../../x"):
        bad = tmp_path / "evil.brain.zip"
        _rewrite(good, bad, lambda n, d: (evil, d) if n == "stats.json" else (n, d))
        with pytest.raises(UserError, match="unsafe|unknown"):
            read_brain_zip(bad)


def test_size_limit_from_config(tmp_path):
    model = tiny_brain()
    good = tmp_path / "good.brain.zip"
    write_brain_zip(good, model.state_dict(), model.cfg, tok_json(), {}, 8)
    big = tmp_path / "big.brain.zip"
    _rewrite(good, big, lambda n, d: (n, d + b"\0" * 5_000_000) if n == "weights.bin" else (n, d))
    with pytest.raises(UserError, match="larger than"):
        read_brain_zip(big)


def test_no_pickle_anywhere(tmp_path):
    model = tiny_brain()
    p = tmp_path / "b.brain.zip"
    write_brain_zip(p, model.state_dict(), model.cfg, tok_json(), {}, 4)
    with zipfile.ZipFile(p) as z:
        for name in z.namelist():
            assert not z.read(name).startswith(b"\x80"), name   # pickle protocol marker
