"""Reading commands and their options."""
from __future__ import annotations

import difflib
import re
from dataclasses import dataclass, field

from .common import UserError, check_name, parse_float, parse_number
from .model import SIZE_ORDER

# name: (one-line help, usage, longer explanation with examples)
COMMANDS: dict[str, tuple[str, str, str]] = {
    "train": ("Train a brain automatically (continues an unfinished one).",
              "/train [new] [size=auto|tiny|small|medium|large|xl] [words=50m] [hours=3] [name=bob]",
              "Does everything: checks your PC, gets text, makes the tokenizer, picks the size, measures the\n"
              "speed and trains with a live screen. If a training is unfinished, /train continues it.\n"
              "Keys while training: C stop and save, P pause, S save now, T sample, H help.\n"
              "Sizes: tiny 1.4M, small 10M, medium 34M, large 98M, xl 1.03 billion parameters (xl needs an NVIDIA\n"
              "card with 32 GB, like an RTX 5090, and about 1 billion words: /train new size=xl words=1b).\n"
              "Examples:\n  /train\n  /train new\n  /train size=tiny words=2m\n  /train size=large words=50m hours=3 name=bob"),
    "chatdata": ("Let Qwen and DeepSeek write conversations for your brain to learn from.",
                 "/chatdata [teacher=auto] [conversations=10000] [hours=3]",
                 "Open models run on your PC as teachers and write short conversations (questions and answers)\n"
                 "into data/conversations/. Your brain still starts from zero: it never gets their weights, it\n"
                 "only reads what they write. /train then learns from them and ends by teaching the brain to talk.\n"
                 "teacher=auto picks the biggest Qwen (and DeepSeek on a GPU) that fits your PC. Others:\n"
                 "  qwen, deepseek, both, qwen-0.6b, qwen-1.7b, qwen-4b, qwen-8b, deepseek-1.5b, deepseek-8b,\n"
                 "  or any Hugging Face model name like Qwen/Qwen3-4B.\n"
                 "Keys: C stop (all written conversations are kept), P pause, T show a conversation.\n"
                 "Examples:\n  /chatdata\n  /chatdata conversations=50k\n  /chatdata teacher=qwen-4b hours=8"),
    "stop": ("Stop training (same as pressing C).", "/stop",
             "Only works while training: type /stop and Enter, or simply press C."),
    "chat": ("Talk to the loaded brain.", "/chat",
             "Inside chat: /reset clears the conversation, /menu goes back, /temp 0.7 changes the temperature.\n"
             "Ctrl+C stops an answer; Ctrl+C at the prompt goes back to the menu."),
    "write": ("Continue a text once.", "/write <text>", "Example:\n  /write Once upon a time"),
    "teach": ("Teach the loaded brain to answer questions.", "/teach <file>",
              "The file is .jsonl with {\"user\": \"...\", \"brain\": \"...\"} on each line, or .txt with lines\n"
              "starting User: and Brain:. The result is saved as a new brain <name>-chat.\n"
              "Example:\n  /teach examples/teach_example.jsonl"),
    "brains": ("List saved brains.", "/brains", "Shows size, parameters, words learned, date and validation loss."),
    "load": ("Load a brain from the list.", "/load <name or number>", "Examples:\n  /load 1\n  /load bob"),
    "info": ("Everything about the loaded brain.", "/info", ""),
    "data": ("Text sources, word count and duplicates removed.", "/data", ""),
    "bench": ("Measure training speed for every size that fits.", "/bench",
              "Trains each size for a few real steps on random tokens and shows tokens per second and the\n"
              "estimated time for 50 million words."),
    "settings": ("Show or change settings.", "/settings [name=value]",
                 "Examples:\n  /settings\n  /settings temperature=0.7\n  /settings bits=4"),
    "export": ("Export the loaded brain's run again.", "/export [bits=8|4]",
               "8 bit is about 1 byte per parameter; 4 bit a little over half a byte.\n"
               "Example:\n  /export bits=4"),
    "delete": ("Delete a brain and its checkpoints.", "/delete <name>",
               "You must type the name again to confirm."),
    "clean": ("Free disk space used by checkpoints and caches.", "/clean",
              "Shows what can be removed and asks before deleting. Unfinished trainings are kept."),
    "update": ("Get the newest version of MyBrain.", "/update",
               "Downloads the newest program files and replaces the old ones. Your brains, text, conversations,\n"
               "checkpoints and settings are kept. MyBrain closes afterwards; open it again."),
    "help": ("List commands, or explain one.", "/help [command]", "Example:\n  /help train"),
    "exit": ("Close MyBrain safely.", "/exit", ""),
}

OPTIONS = {
    "train": {"size", "words", "hours", "name"},
    "export": {"bits"},
    "chatdata": {"teacher", "conversations", "hours"},
}
FLAGS = {"train": {"new"}}
MIN_WORDS = 10_000


@dataclass
class Command:
    name: str | None                     # None = plain text (a chat message)
    text: str = ""                       # everything after the command, original case
    options: dict = field(default_factory=dict)
    flags: set = field(default_factory=set)
    words: list = field(default_factory=list)


def suggest(word: str, choices) -> str | None:
    m = difflib.get_close_matches(word.lower(), list(choices), n=1, cutoff=0.5)
    return m[0] if m else None


def parse(line: str) -> Command | None:
    if line is None:
        return None
    stripped = line.strip()
    if not stripped:
        return None
    if not stripped.startswith("/"):
        return Command(name=None, text=stripped)
    body = stripped[1:].strip()
    if not body:
        raise UserError("Type a command after the /, for example /train or /help.")
    parts = body.split(maxsplit=1)
    name = parts[0].lower()
    rest = parts[1].strip() if len(parts) > 1 else ""
    if name not in COMMANDS:
        close = suggest(name, COMMANDS)
        if close:
            raise UserError(f"Unknown command /{name}. Did you mean /{close}?")
        raise UserError(f"Unknown command /{name}. Type /help to see all commands.")
    cmd = Command(name=name, text=rest)
    if name in OPTIONS or name == "settings":
        _parse_options(cmd)
    else:
        cmd.words = rest.split()
    return cmd


def _parse_options(cmd: Command) -> None:
    text = re.sub(r"\s*=\s*", "=", cmd.text)
    allowed = OPTIONS.get(cmd.name)
    flags = FLAGS.get(cmd.name, set())
    for tok in text.split():
        if "=" in tok:
            key, value = tok.split("=", 1)
            key = key.lower()
            if not value:
                raise UserError(f"The option {key}= needs a value, for example {_example(cmd.name, key)}.")
            if allowed is not None and key not in allowed:
                close = suggest(key, allowed)
                hint = f" Did you mean {close}=?" if close else f" Options are: {', '.join(sorted(allowed))}."
                raise UserError(f"Unknown option {key}= for /{cmd.name}.{hint}")
            if key in cmd.options:
                raise UserError(f"The option {key}= is given twice; give it once.")
            cmd.options[key] = value
        else:
            word = tok.lower()
            if word in flags:
                cmd.flags.add(word)
            else:
                close = suggest(word, flags | {f"{k}=" for k in (allowed or [])})
                hint = f" Did you mean {close}?" if close else ""
                raise UserError(f"/{cmd.name} does not understand '{tok}'.{hint} Type /help {cmd.name} for examples.")


def _example(cmd: str, key: str) -> str:
    return {"size": "size=small", "words": "words=50m", "hours": "hours=3", "name": "name=bob",
            "bits": "bits=4", "teacher": "teacher=qwen", "conversations": "conversations=10000"}.get(key, f"{key}=...")


def train_options(cmd: Command) -> dict:
    """Validate /train options. Returns a dict with size/words/hours/name/new as given."""
    out: dict = {}
    o = cmd.options
    if "size" in o:
        size = o["size"].lower()
        if size not in SIZE_ORDER + ["auto"]:
            close = suggest(size, SIZE_ORDER + ["auto"])
            hint = f" Did you mean size={close}?" if close else ""
            raise UserError(f"size must be auto, tiny, small, medium, large or xl.{hint}")
        out["size"] = size
    if "words" in o:
        words = parse_number(o["words"], "word count")
        if words < MIN_WORDS:
            raise UserError(f"words must be at least {MIN_WORDS:,}; for example words=2m.")
        out["words"] = words
    if "hours" in o:
        hours = parse_float(o["hours"], "number of hours")
        if hours <= 0:
            raise UserError("hours must be more than 0; for example hours=3 or hours=0.5.")
        out["hours"] = hours
    if "name" in o:
        out["name"] = check_name(o["name"])
    if "new" in cmd.flags:
        out["new"] = True
    return out


def export_options(cmd: Command, default_bits: int) -> int:
    if "bits" not in cmd.options:
        return default_bits
    bits = parse_number(cmd.options["bits"], "bits value")
    if bits not in (4, 8):
        raise UserError("bits must be 8 or 4; for example /export bits=4.")
    return bits
