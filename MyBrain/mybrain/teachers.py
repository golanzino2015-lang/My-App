"""Teacher models: open models (Qwen and DeepSeek) that run on this PC and write conversations
for your brain to learn from.

Your brain never gets their weights. It starts random and only reads the text they write; this
is called distillation (the same way the TinyStories text was made). The teachers run locally
with the `transformers` library; no AI service is called.
"""
from __future__ import annotations

import gc
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Callable

from .common import UserError, fmt_bytes

GIB = 1024 ** 3


@dataclass(frozen=True)
class TeacherSpec:
    key: str           # short name used in commands, like qwen-1.7b
    repo: str          # Hugging Face repository
    family: str        # qwen or deepseek
    params: float      # number of parameters
    license: str
    thinks: bool       # writes a <think> ... </think> part first (removed from the data)


CATALOG: list[TeacherSpec] = [
    TeacherSpec("qwen-0.6b", "Qwen/Qwen3-0.6B", "qwen", 0.75e9, "Apache-2.0", False),
    TeacherSpec("qwen-1.7b", "Qwen/Qwen3-1.7B", "qwen", 2.03e9, "Apache-2.0", False),
    TeacherSpec("qwen-4b", "Qwen/Qwen3-4B", "qwen", 4.02e9, "Apache-2.0", False),
    TeacherSpec("qwen-8b", "Qwen/Qwen3-8B", "qwen", 8.19e9, "Apache-2.0", False),
    TeacherSpec("deepseek-1.5b", "deepseek-ai/DeepSeek-R1-Distill-Qwen-1.5B", "deepseek", 1.78e9, "MIT", True),
    TeacherSpec("deepseek-8b", "deepseek-ai/DeepSeek-R1-Distill-Llama-8B", "deepseek", 8.03e9,
                "MIT (built on Llama 3.1: Llama 3.1 license)", True),
]
BY_KEY = {s.key: s for s in CATALOG}
CPU_MAX_PARAMS = 2.1e9      # bigger teachers are too slow on a processor to be useful


def memory_needed(spec: TeacherSpec, device: str) -> float:
    """Bytes a teacher needs: its weights plus room for the batch (an estimate)."""
    if device == "cuda":
        return spec.params * 2 * 1.2 + 1.5 * GIB      # 16-bit weights
    return spec.params * 4 * 1.2 + 2.0 * GIB          # 32-bit weights on a processor


def fits(spec: TeacherSpec, hw) -> bool:
    if hw.device == "cuda":
        return memory_needed(spec, "cuda") <= hw.vram_total
    return spec.params <= CPU_MAX_PARAMS and memory_needed(spec, "cpu") <= hw.ram_total * 0.6


def biggest(family: str, hw) -> TeacherSpec | None:
    fitting = [s for s in CATALOG if s.family == family and fits(s, hw)]
    return max(fitting, key=lambda s: s.params) if fitting else None


def custom_spec(repo: str) -> TeacherSpec:
    low = repo.lower()
    family = "deepseek" if "deepseek" in low else "qwen" if "qwen" in low else "other"
    thinks = "deepseek-r1" in low
    return TeacherSpec(repo.split("/")[-1].lower(), repo, family, 0.0, "see the model page", thinks)


def choose(choice: str, hw) -> tuple[list[tuple[TeacherSpec, int]], str]:
    """The teachers to use with their share of the conversations, and one line saying why."""
    choice = (choice or "auto").strip()
    low = choice.lower()
    where = (f"{hw.gpu_name} with {hw.vram_total / GIB:.0f} GB" if hw.device == "cuda"
             else f"the processor ({hw.ram_total / GIB:.0f} GB RAM, no NVIDIA GPU)")
    if "/" in choice:
        return [(custom_spec(choice), 1)], f"{choice}: the teacher you chose."
    if low in BY_KEY:
        spec = BY_KEY[low]
        warn = "" if fits(spec, hw) else " Warning: it probably does not fit on this PC and may fail or be very slow."
        return [(spec, 1)], f"{spec.repo}: the teacher you chose.{warn}"
    if low in ("qwen", "deepseek"):
        spec = biggest(low, hw)
        if spec is None:
            raise UserError(f"No {low} teacher fits on {where}; try teacher=qwen-0.6b.")
        return [(spec, 1)], f"{spec.repo}: the biggest {low} teacher that fits on {where}."
    if low not in ("auto", "both"):
        raise UserError("teacher must be auto, both, qwen, deepseek, a name like qwen-4b, or a Hugging Face model "
                        "like Qwen/Qwen3-4B; type /help chatdata.")
    qwen = biggest("qwen", hw)
    if qwen is None:
        raise UserError(f"No teacher fits on {where}; it needs at least about 5 GB of RAM.")
    if hw.device != "cuda" and low == "auto":
        return [(qwen, 1)], (f"{qwen.repo} only: on a processor DeepSeek is about 5 times slower, because it "
                             f"thinks before every answer (use teacher=both to use it anyway).")
    ds = biggest("deepseek", hw)
    if ds is None:
        return [(qwen, 1)], f"{qwen.repo} only: no DeepSeek teacher fits on {where}."
    return [(qwen, 3), (ds, 1)], (f"{qwen.repo} writes 3 of every 4 conversations and {ds.repo} 1 of 4: "
                                  f"the biggest of each that fit on {where}.")


# ----------------------------------------------------------------------------- downloading

def _hub_errors():
    from huggingface_hub import errors
    return errors


def _in_background(fn, should_stop: Callable[[], bool] | None):
    """Run fn in a helper thread while the main thread keeps checking for C / window close.
    On a stop, StopTraining is raised; a half-done download continues next time."""
    import threading
    from .common import StopTraining
    box: dict = {}

    def work():
        try:
            box["result"] = fn()
        except BaseException as exc:          # handed to the main thread below
            box["error"] = exc
    t = threading.Thread(target=work, daemon=True, name="teacher-download")
    t.start()
    while t.is_alive():
        t.join(0.2)
        if should_stop is not None and should_stop():
            raise StopTraining("download")
    if "error" in box:
        raise box["error"]
    return box["result"]


def download(spec: TeacherSpec, cache_dir: Path, disk_free: int, say: Callable[[str], None],
             should_stop: Callable[[], bool] | None = None) -> Path:
    """Download the teacher once (later runs use the copy in cache/teachers). Returns its folder."""
    from huggingface_hub import HfApi, constants, snapshot_download
    errors = _hub_errors()
    patterns = ["*.json", "*.safetensors", "*.txt", "*.jinja", "*.model", "*.tiktoken"]
    try:
        path = snapshot_download(spec.repo, cache_dir=str(cache_dir), allow_patterns=patterns, local_files_only=True)
        return Path(path)
    except Exception:
        pass                                            # not downloaded yet
    try:
        info = HfApi().model_info(spec.repo, files_metadata=True)
    except errors.GatedRepoError:
        raise UserError(_gated_message(spec.repo))
    except errors.RepositoryNotFoundError:
        raise UserError(f"There is no model called {spec.repo} on Hugging Face; check the name.")
    except Exception as exc:
        raise UserError(f"Could not reach Hugging Face to download {spec.repo} ({type(exc).__name__}); "
                        f"check your internet connection.") from exc
    size = sum((s.size or 0) for s in info.siblings or []
               if s.rfilename.endswith((".safetensors", ".json", ".txt", ".jinja", ".model", ".tiktoken")))
    if not any(s.rfilename.endswith(".safetensors") for s in info.siblings or []):
        raise UserError(f"{spec.repo} has no .safetensors weights, so MyBrain cannot open it safely; choose another teacher.")
    if size and disk_free < size + 2 * GIB:
        raise UserError(f"Downloading {spec.repo} needs about {fmt_bytes(size + 2 * GIB)} of free disk space and only "
                        f"{fmt_bytes(disk_free)} is free; free some space or choose a smaller teacher.")
    say(f"Downloading the teacher {spec.repo} ({fmt_bytes(size)}, license {spec.license}); this happens only once ...")
    from .common import StopTraining
    for attempt in (1, 2):
        try:
            path = _in_background(lambda: snapshot_download(spec.repo, cache_dir=str(cache_dir), allow_patterns=patterns),
                                  should_stop)
            return Path(path)
        except StopTraining:
            say("  The download was stopped; it continues from there next time.")
            raise
        except errors.GatedRepoError:
            raise UserError(_gated_message(spec.repo))
        except Exception as exc:
            if attempt == 1 and not constants.HF_HUB_DISABLE_XET:
                # The fast download method uses extra servers that some networks block: use the plain one.
                constants.HF_HUB_DISABLE_XET = True
                say("  The fast download did not work; trying the regular download ...")
                continue
            raise UserError(f"The download of {spec.repo} failed ({type(exc).__name__}); check your internet "
                            f"connection and try again. It continues where it stopped.") from exc
    raise AssertionError("unreachable")


def _gated_message(repo: str) -> str:
    return (f"{repo} needs permission from its makers: make a free account on huggingface.co, open the model's "
            f"page and accept its license, then log in on this PC (in a terminal: hf auth login). "
            f"Or choose a teacher that needs no permission, like teacher=qwen.")


# ----------------------------------------------------------------------------- running a teacher

class Teacher:
    """One loaded teacher model that writes answers in batches."""

    def __init__(self, spec: TeacherSpec, path: Path, hw):
        import torch
        from transformers import AutoModelForCausalLM, AutoTokenizer
        self.spec = spec
        self.device = hw.device
        self.tok = AutoTokenizer.from_pretrained(str(path))
        self.tok.padding_side = "left"
        if self.tok.pad_token is None:
            self.tok.pad_token = self.tok.eos_token
        if hw.device == "cuda":
            dtype = torch.bfloat16 if hw.bf16 else torch.float16
        else:
            dtype = torch.float32
        try:
            self.model = AutoModelForCausalLM.from_pretrained(str(path), dtype=dtype)
            self.model.to(hw.device)
        except Exception as exc:
            if _is_oom(exc):
                raise UserError(f"{spec.repo} does not fit in the memory of this PC; choose a smaller teacher, "
                                f"for example teacher=qwen-1.7b.") from exc
            raise
        self.model.eval()
        eos = self.model.generation_config.eos_token_id
        ids = eos if isinstance(eos, list) else [eos]
        self.stop_ids = {i for i in ids + [self.tok.eos_token_id] if i is not None}
        self.batch = 32 if hw.device == "cuda" else 8
        self.tokens_made = 0
        self.seconds = 0.0

    def close(self) -> None:
        import torch
        del self.model
        gc.collect()
        if self.device == "cuda":
            torch.cuda.empty_cache()

    def prompt(self, messages: list[dict]) -> str:
        """The chat-formatted prompt for one conversation (roles: system, user, assistant)."""
        msgs = list(messages)
        if self.spec.family == "deepseek" and msgs and msgs[0]["role"] == "system":
            # DeepSeek-R1 models work best without a system message: put it in the first question.
            sys_text = msgs.pop(0)["content"]
            if msgs and msgs[0]["role"] == "user":
                msgs[0] = {"role": "user", "content": sys_text + "\n\n" + msgs[0]["content"]}
        kwargs = {"enable_thinking": False} if self.spec.family == "qwen" else {}
        return self.tok.apply_chat_template(msgs, tokenize=False, add_generation_prompt=True, **kwargs)

    def generate(self, prompts: list[str], max_new: int, temperature: float, top_p: float,
                 should_stop: Callable[[], bool]) -> list[tuple[str, bool]] | None:
        """Write one reply per prompt. Returns (text, finished) per prompt, or None if a stop was
        requested in the middle (that batch is thrown away)."""
        out: list[tuple[str, bool]] = []
        i = 0
        while i < len(prompts):
            chunk = prompts[i:i + self.batch]
            try:
                res = self._generate(chunk, max_new, temperature, top_p, should_stop)
            except Exception as exc:
                if not _is_oom(exc) or self.batch <= 1:
                    raise
                self._free()
                self.batch //= 2
                continue
            if res is None:
                return None
            out.extend(res)
            i += len(chunk)
        return out

    def _free(self) -> None:
        import torch
        gc.collect()
        if self.device == "cuda":
            torch.cuda.empty_cache()

    def _generate(self, prompts, max_new, temperature, top_p, should_stop):
        import torch
        from transformers import StoppingCriteria, StoppingCriteriaList

        class _Flag(StoppingCriteria):
            def __call__(self, input_ids, scores, **kwargs):
                return torch.full((input_ids.shape[0],), bool(should_stop()), dtype=torch.bool, device=input_ids.device)

        enc = self.tok(prompts, return_tensors="pt", padding=True, add_special_tokens=False).to(self.device)
        max_new = max_new * 4 if self.spec.thinks else max_new      # room for the thinking part
        t0 = time.monotonic()
        with torch.no_grad():
            gen = self.model.generate(**enc, max_new_tokens=max_new, do_sample=True, temperature=temperature,
                                      top_p=top_p, top_k=20, pad_token_id=self.tok.pad_token_id,
                                      stopping_criteria=StoppingCriteriaList([_Flag()]))
        if should_stop():
            return None
        new = gen[:, enc["input_ids"].shape[1]:].tolist()
        self.seconds += time.monotonic() - t0
        specials = [t for t in self.tok.all_special_tokens if t]
        results = []
        for row in new:
            end = next((k for k, t in enumerate(row) if t in self.stop_ids), None)
            finished = end is not None
            row = row[:end] if finished else row
            self.tokens_made += len(row)
            text = self.tok.decode(row, skip_special_tokens=False)
            if self.spec.thinks or "</think>" in text:
                if "</think>" not in text:
                    results.append(("", False))       # still thinking when the room ran out
                    continue
                text = text.split("</think>", 1)[1]
            for s in specials:
                text = text.replace(s, "")
            results.append((text.strip(), finished))
        return results

    def tokens_per_second(self) -> float:
        return self.tokens_made / self.seconds if self.seconds > 0 else 0.0


def _is_oom(exc: BaseException) -> bool:
    try:
        import torch
        if isinstance(exc, torch.OutOfMemoryError):
            return True
    except ImportError:
        pass
    return isinstance(exc, (RuntimeError, MemoryError)) and ("out of memory" in str(exc).lower() or isinstance(exc, MemoryError))
