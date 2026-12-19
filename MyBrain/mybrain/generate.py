"""Sampling with a KV cache, and turning tokens into text as they are made."""
from __future__ import annotations

from typing import Iterator

import torch

from .model import Brain, KVCache


def _pick(logits: torch.Tensor, history: list[int], temperature: float, top_p: float,
          repetition_penalty: float, generator: torch.Generator | None) -> int:
    """logits: [V] for the next token. Returns the chosen token id."""
    logits = logits.float().clone()
    if repetition_penalty and repetition_penalty != 1.0 and history:
        ids = torch.tensor(sorted(set(history)), device=logits.device)
        old = logits[ids]
        # Make already used tokens less likely: shrink positive scores, grow negative ones.
        logits[ids] = torch.where(old > 0, old / repetition_penalty, old * repetition_penalty)
    if temperature <= 0:
        return int(torch.argmax(logits))
    probs = torch.softmax(logits / temperature, dim=-1)
    if 0 < top_p < 1.0:
        sorted_p, order = torch.sort(probs, descending=True)
        cum = torch.cumsum(sorted_p, dim=-1)
        drop = cum - sorted_p > top_p          # keep the smallest set whose total reaches top_p
        sorted_p[drop] = 0.0
        probs = torch.zeros_like(probs).scatter_(0, order, sorted_p)
    choice = torch.multinomial(probs, 1, generator=generator)
    return int(choice)


@torch.no_grad()
def generate_tokens(model: Brain, prompt: list[int], max_new: int, temperature: float = 0.8,
                    top_p: float = 0.95, repetition_penalty: float = 1.1,
                    stop_ids: set[int] | None = None, generator: torch.Generator | None = None,
                    use_cache: bool = True) -> Iterator[int]:
    """Yield new token ids one by one.

    With use_cache=False every step recomputes the whole sequence (slow, used by tests to
    prove the cache gives the same result).
    """
    was_training = model.training
    model.eval()
    try:
        cfg = model.cfg
        device = next(model.parameters()).device
        ctx = cfg.context
        stop_ids = stop_ids or set()
        tokens = list(prompt)
        # Leave room to generate: keep at most the last (context - room) prompt tokens.
        room = max(1, min(max_new, ctx // 2))
        if len(tokens) > ctx - room:
            tokens = tokens[-(ctx - room):]
        if not tokens:
            raise ValueError("empty prompt")

        cache = None
        logits = None
        produced = 0
        while produced < max_new:
            if use_cache:
                if cache is None or cache.length >= ctx:
                    # (Re)fill the cache. When the context is full we keep the newest half:
                    # rotary positions are relative, so restarting positions is fine.
                    if cache is not None:
                        tokens = tokens[-(ctx // 2):]
                    cache = KVCache(cfg, 1, device, next(model.parameters()).dtype)
                    x = torch.tensor([tokens], device=device)
                    logits, _ = model(x, cache=cache)
                    logits = logits[0, -1]
            else:
                window = tokens[-ctx:]
                x = torch.tensor([window], device=device)
                logits, _ = model(x)
                logits = logits[0, -1]

            nxt = _pick(logits, tokens[-ctx:], temperature, top_p, repetition_penalty, generator)
            produced += 1
            if nxt in stop_ids:
                return
            tokens.append(nxt)
            yield nxt
            if use_cache and produced < max_new and cache.length < ctx:
                x = torch.tensor([[nxt]], device=device)
                logits, _ = model(x, cache=cache)
                logits = logits[0, -1]
    finally:
        if was_training:
            model.train()


class StreamDecoder:
    """Turns a growing list of token ids into new pieces of text.

    Byte-level tokens can split one character across tokens; we hold back output until
    the character is complete.
    """

    def __init__(self, tokenizer):
        self.tok = tokenizer
        self.ids: list[int] = []
        self.done_text = ""

    def add(self, token_id: int) -> str:
        self.ids.append(token_id)
        text = self.tok.decode(self.ids)
        if text.endswith("\ufffd"):
            return ""
        new = text[len(self.done_text):]
        self.done_text = text
        return new

    def text(self) -> str:
        return self.tok.decode(self.ids)


class ChatSession:
    """A conversation with a brain. Messages are kept until the context is full; then the
    oldest ones are dropped."""

    def __init__(self, brain, settings):
        self.brain = brain
        self.settings = settings
        self.history: list[tuple[str, list[int]]] = []
        self.temperature = float(settings["temperature"])
        device = next(brain.model.parameters()).device
        self.generator = torch.Generator(device=device)
        self.generator.seed()  # different answers each session, like a normal chat

    def reset(self) -> None:
        self.history.clear()

    def _prompt(self, user_ids: list[int], room: int) -> list[int]:
        from .tokenizer import BRAIN, END, USER
        ctx = self.brain.cfg.context
        msgs = self.history + [("user", user_ids)]

        def build(ms):
            out = []
            for role, ids in ms:
                out += [USER if role == "user" else BRAIN] + ids + [END]
            return out + [BRAIN]

        prompt = build(msgs)
        while len(prompt) > ctx - room and len(msgs) > 1:
            msgs = msgs[1:]                      # forget the oldest message
            prompt = build(msgs)
        if len(prompt) > ctx - room:
            prompt = prompt[-(ctx - room):]      # one very long message: keep its end
        self.history = msgs[:-1]
        return prompt

    def reply(self, text: str) -> Iterator[str]:
        """Yield pieces of the answer as they are made. The answer is remembered even if the
        caller stops early."""
        from .tokenizer import BRAIN, END, PAD, USER
        tok = self.brain.tokenizer
        max_new = int(self.settings["max_tokens"])
        room = min(max_new, self.brain.cfg.context // 2)
        user_ids = tok.encode(text)
        prompt = self._prompt(user_ids, room)
        self.history.append(("user", user_ids))
        dec = StreamDecoder(tok)
        answer: list[int] = []
        self.history.append(("brain", answer))
        for t in generate_tokens(self.brain.model, prompt, room, temperature=self.temperature,
                                 top_p=float(self.settings["top_p"]),
                                 repetition_penalty=float(self.settings["repetition_penalty"]),
                                 stop_ids={END, USER, BRAIN, PAD}, generator=self.generator):
            answer.append(t)
            piece = dec.add(t)
            if piece:
                yield piece


def write_stream(brain, text: str, settings) -> Iterator[str]:
    """Continue a text once (the /write command)."""
    from .tokenizer import END
    tok = brain.tokenizer
    device = next(brain.model.parameters()).device
    gen = torch.Generator(device=device)
    gen.seed()
    prompt = [END] + tok.encode(text)
    dec = StreamDecoder(tok)
    # Decode the prompt and continuation together so a word split across them prints right.
    for t in prompt[1:]:
        dec.add(t)
    for t in generate_tokens(brain.model, prompt, int(settings["max_tokens"]),
                             temperature=float(settings["temperature"]), top_p=float(settings["top_p"]),
                             repetition_penalty=float(settings["repetition_penalty"]), stop_ids={END},
                             generator=gen):
        piece = dec.add(t)
        if piece:
            yield piece
