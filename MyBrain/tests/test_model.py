import torch

from mybrain.generate import generate_tokens
from mybrain.model import SIZES, Brain, ModelConfig, count_parameters


def small_cfg(**kw):
    base = dict(dim=64, n_layers=2, n_heads=4, vocab_size=97, context=32)
    base.update(kw)
    return ModelConfig(**base)


def test_parameter_counts_match_formula_and_spec():
    expected = {"tiny": 1.4e6, "small": 10e6, "medium": 34e6, "large": 98e6, "xl": 1.03e9}
    for size in SIZES:
        cfg = ModelConfig.for_size(size)
        n = count_parameters(cfg)
        assert abs(n - expected[size]) / expected[size] < 0.06, (size, n)
    model = Brain(ModelConfig.for_size("tiny"))
    assert model.num_parameters() == count_parameters(model.cfg)


def test_future_tokens_do_not_change_earlier_outputs():
    # Section 13, test 1.
    torch.manual_seed(0)
    model = Brain(small_cfg()).eval()
    x = torch.randint(0, 97, (2, 20))
    y = x.clone()
    y[:, 12:] = torch.randint(0, 97, (2, 8))
    with torch.no_grad():
        a, _ = model(x)
        b, _ = model(y)
    assert torch.allclose(a[:, :12], b[:, :12], atol=1e-5)
    assert not torch.allclose(a[:, 12:], b[:, 12:], atol=1e-3)


def test_kv_cache_gives_same_tokens_at_temperature_zero():
    # Section 13, test 2.
    torch.manual_seed(1)
    model = Brain(small_cfg()).eval()
    prompt = [5, 17, 3, 44, 9]
    kw = dict(max_new=20, temperature=0.0, top_p=1.0, repetition_penalty=1.0)
    with_cache = list(generate_tokens(model, prompt, use_cache=True, **kw))
    without = list(generate_tokens(model, prompt, use_cache=False, **kw))
    assert len(with_cache) == 20
    assert with_cache == without


def test_kv_cache_logits_match_full_forward():
    from mybrain.model import KVCache
    torch.manual_seed(2)
    model = Brain(small_cfg()).eval()
    x = torch.randint(0, 97, (1, 16))
    with torch.no_grad():
        full, _ = model(x)
        cache = KVCache(model.cfg, 1, "cpu", torch.float32)
        part1, _ = model(x[:, :10], cache=cache)      # prefill 10
        part2, _ = model(x[:, 10:13], cache=cache)    # 3 more at once (uses the explicit mask)
        part3, _ = model(x[:, 13:14], cache=cache)    # 1 more
    assert torch.allclose(full[:, :10], part1, atol=1e-5)
    assert torch.allclose(full[:, 10:13], part2, atol=1e-5)
    assert torch.allclose(full[:, 13:14], part3, atol=1e-5)


def test_tiny_model_memorizes_one_batch():
    # Section 13, test 3.
    torch.manual_seed(3)
    model = Brain(small_cfg(dim=64, n_layers=2, context=32))
    x = torch.randint(0, 97, (4, 33))
    inp, tgt = x[:, :-1], x[:, 1:]
    opt = torch.optim.AdamW(model.parameters(), lr=3e-3, betas=(0.9, 0.95), weight_decay=0.0)
    loss = None
    for _ in range(300):
        _, loss = model(inp, tgt)
        opt.zero_grad()
        loss.backward()
        opt.step()
        if loss.item() < 0.1:
            break
    assert loss.item() < 0.1


def test_ignored_targets_do_not_count():
    torch.manual_seed(4)
    model = Brain(small_cfg()).eval()
    x = torch.randint(0, 97, (1, 10))
    t1 = torch.randint(0, 97, (1, 10))
    t2 = t1.clone()
    t1[0, :5] = -100
    t2[0, :5] = -100
    t2[0, 0] = -100
    with torch.no_grad():
        _, a = model(x, t1)
        _, b = model(x, t2)
    assert torch.allclose(a, b)
