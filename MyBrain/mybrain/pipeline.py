"""What /train does, stage by stage, plus exporting a run to a brain zip.

Every stage prints one line when it starts and one when it ends with the time it took.
Each stage stores its result in runs/<name>/run.json or its work folder, so a stopped
/train continues without redoing finished work.
"""
from __future__ import annotations

import gc
import time
from pathlib import Path

import numpy as np
import torch

from .common import (StopTraining, UserError, check_name, fmt_bytes, fmt_clock, fmt_count, fmt_duration, fmt_int,
                     now_iso, read_json)
from .data import DATASETS, TextStage, TokenStream, dataset_for_size
from .export import build_model, eval_loss, load_eval_set, val_windows, verify_in_fresh_process, write_brain_zip
from .hardware import (ASSUMED_TOKENS_PER_WORD, DAY, auto_size, detect, disk_needed, measure_flops)
from .keys import KeyReader
from .model import Brain, ModelConfig, count_parameters
from .runs import FINISHED, Run, auto_name, name_taken, unfinished_runs
from .screen import LiveScreen, PlainScreen
from .shutdown import TrainingSignals
from .tokenizer import END, TokenStage, open_tokens
from .trainer import PEAK_LR, Plan, Trainer, autocast_for, is_oom, make_optimizer

DEFAULT_WORDS = 50_000_000
TOTAL_BATCH_TOKENS = {"tiny": 32_768, "small": 65_536, "medium": 131_072, "large": 262_144, "xl": 262_144}
MIN_STEPS_PER_PASS = 500
CPU_MICRO_TOKENS = 8192          # CPU: keep one micro-step short so C reacts quickly
MEASURE_STEPS, MEASURE_WARMUP = 30, 3
CPU_MEASURE_SECONDS = 60          # CPU: measure at most this long (at least 3 steps)
EXPORT_CHECK_SEQS = 32
N_STAGES = 6


class Pipeline:
    def __init__(self, app):
        self.app = app
        self.console = app.console
        self.paths = app.paths
        self.settings = app.settings
        self.controls = app.controls

    def say(self, msg: str) -> None:
        self.app.say(msg)

    def _start(self, n: int, title: str) -> float:
        self.say(f"[{n}/{N_STAGES}] {title} ...")
        return time.monotonic()

    def _end(self, n: int, t0: float, result: str) -> None:
        self.say(f"[{n}/{N_STAGES}] done in {fmt_duration(time.monotonic() - t0)}: {result}")

    def _check_stop(self, where: str) -> None:
        if self.controls.stop_requested or self.controls.emergency.is_set():
            raise StopTraining(where)

    # ------------------------------------------------------------------ choosing the run
    def select_run(self, opts: dict) -> Run:
        name = opts.get("name")
        if name:
            check_name(name)
        if opts.get("new"):
            if name and name_taken(self.paths, name):
                raise UserError(f"There is already a brain called {name}; pick another name= or remove it with /delete {name}.")
            return self._create(opts, name or auto_name(self.paths))
        if name:
            run = Run(self.paths, name)
            if run.exists:
                if run.kind != "pretrain":
                    raise UserError(f"{name} was made with /teach; load its base brain and use /teach to continue it.")
                if not run.unfinished:
                    raise UserError(f"{name} has already finished training; start another brain with /train new name=<new name>.")
                self._check_conflicts(run, opts)
                return run
            if name_taken(self.paths, name):
                raise UserError(f"There is already a brain called {name}; pick another name= or remove it with /delete {name}.")
            return self._create(opts, name)
        for run in unfinished_runs(self.paths):
            if run.locked_by_other():
                continue
            self._check_conflicts(run, opts)
            return run
        return self._create(opts, auto_name(self.paths))

    def _create(self, opts: dict, name: str) -> Run:
        options = {"size": opts.get("size", "auto"), "words": int(opts.get("words", DEFAULT_WORDS))}
        run = Run.create(self.paths, name, "pretrain", options, int(self.settings["seed"]))
        self.say(f"New brain: {name}.")
        return run

    def _check_conflicts(self, run: Run, opts: dict) -> None:
        size = opts.get("size")
        have = run.data.get("size") or run.data["options"].get("size")
        if size and have and size != have and size != "auto":
            raise UserError(f"{run.name} is being trained as size {have}; to train a {size} brain type "
                            f"/train new size={size}.")
        self.say(f"Continuing unfinished training of {run.name} ({run.percent():.0f}%).")
        if "words" in opts and int(opts["words"]) != run.data["options"]["words"]:
            if run.stages.get("text", {}).get("done"):
                self.say(f"words= is ignored: the text for {run.name} is already prepared "
                         f"({fmt_count(run.data['options']['words'])} words).")
            else:
                run.data["options"]["words"] = int(opts["words"])
                run.save()

    # ------------------------------------------------------------------ the whole /train
    def train(self, opts: dict) -> None:
        run = self.select_run(opts)
        run.lock()
        self.controls.reset()
        keys = KeyReader(self.controls)
        outcome, trainer, plan = None, None, None
        try:
            with TrainingSignals(self.controls):
                keys.start()
                try:
                    hw, flops = self.stage_check(run)
                    text = self.stage_text(run)
                    tokens = self.stage_tokens(run, text)
                    cfg = self.stage_size(run, tokens)
                    plan = self.stage_measure(run, cfg, hw, tokens)
                    outcome, trainer = self.stage_train(run, cfg, plan, hw, text, tokens, opts.get("hours"))
                except StopTraining as stop:
                    if self.controls.emergency.is_set():
                        self.controls.emergency_done.set()
                        from .common import EmergencyExit
                        raise EmergencyExit() from stop
                    self.say(f"Stopped while {_STAGE_WORDS.get(str(stop), 'preparing')}; the progress is saved. "
                             f"Type /train to continue.")
                    return
                finally:
                    keys.stop()
        finally:
            run.unlock()
        self.after_training(run, outcome, trainer, plan)

    # ------------------------------------------------------------------ stage 1
    def stage_check(self, run: Run):
        t0 = self._start(1, "Checking your PC")
        hw = detect(self.paths.root)
        if hw.device == "cuda":
            self.say(f"  {hw.summary_line()}")
        else:
            self.say(f"  No NVIDIA GPU found: training on the CPU ({hw.cpu_threads} threads), which is slow.")
        self.say(f"  RAM: {hw.ram_free / 1024 ** 3:.1f} of {hw.ram_total / 1024 ** 3:.1f} GB free.  "
                 f"Disk: {hw.disk_free / 1024 ** 3:.1f} GB free.")
        if hw.device == "cuda":
            self.say(f"  bf16: {'yes' if hw.bf16 else 'no'}, fp16: {'yes' if hw.fp16 else 'no'} "
                     f"-> training in {hw.precision}.")
        flops = measure_flops(hw)
        self.say(f"  Measured matrix speed: {flops / 1e9:,.0f} GFLOPS ({hw.precision}).")
        words = run.data["options"]["words"]
        if not run.data.get("size"):
            forced = run.data["options"].get("size", "auto")
            if forced != "auto":
                size, reason = forced, f"{forced}: the size you chose"
            else:
                size, reason = auto_size(hw, words * ASSUMED_TOKENS_PER_WORD, flops,
                                         int(self.settings["max_passes"]))
            run.data["size"] = size
            run.data["size_reason"] = reason
        size = run.data["size"]
        have_text = bool(run.stages.get("text", {}).get("done"))
        need = disk_needed(words, size, have_text)
        if hw.disk_free < need:
            raise UserError(f"Not enough disk space: about {need / 1024 ** 3:.1f} GB is needed and only "
                            f"{hw.disk_free / 1024 ** 3:.1f} GB is free; free up space or use a smaller words= value.")
        run.data["hardware"] = {"device": hw.device, "gpu": hw.gpu_name, "precision": hw.precision,
                                "flops": flops, "threads": hw.cpu_threads}
        run.stages["check"] = {"done": True, "at": now_iso()}
        run.save()
        self._end(1, t0, f"enough disk space (about {need / 1024 ** 3:.1f} GB needed, estimate)")
        self._check_stop("check")
        return hw, flops

    # ------------------------------------------------------------------ stage 2
    def stage_text(self, run: Run) -> dict:
        t0 = self._start(2, "Getting the text")
        words = run.data["options"]["words"]
        stage = TextStage(run.work, self.paths, self.controls, self.say, int(run.data["seed"]))
        if getattr(self.app, "dataset_override", None) is not None:
            stage.dataset_override = self.app.dataset_override
        if stage.manifest_path.exists():
            self.say("  The text was already prepared earlier.")
        manifest = stage.run(words, dataset_for_size(run.data["size"]))
        run.stages["text"] = {"done": True, "words": manifest["words"]}
        run.save()
        write_data_sources(self.paths)
        self._end(2, t0, f"{manifest['words']:,} words in {manifest['docs']:,} documents; "
                         f"{manifest['dups_removed']:,} duplicates and {manifest['empty_dropped']:,} nearly empty "
                         f"documents removed; {manifest['val_docs']:,} documents kept aside for validation")
        return manifest

    # ------------------------------------------------------------------ stage 3
    def stage_tokens(self, run: Run, text: dict) -> dict:
        t0 = self._start(3, "Making the tokenizer and turning text into tokens")
        vocab = ModelConfig.for_size(run.data["size"]).vocab_size
        stage = TokenStage(run.work, self.controls, self.say)
        if stage.manifest_path.exists():
            self.say("  The tokens were already made earlier.")
        tm = stage.run(vocab, text)
        run.stages["tokens"] = {"done": True}
        run.save()
        self._end(3, t0, f"{tm['train_tokens']:,} training tokens, {tm['val_tokens']:,} validation tokens, "
                         f"{tm['tokens_per_word']:.2f} tokens per word; decoding a sample gave back the same text")
        return tm

    # ------------------------------------------------------------------ stage 4
    def stage_size(self, run: Run, tm: dict) -> ModelConfig:
        t0 = self._start(4, "Choosing the brain size")
        size = run.data["size"]
        params = count_parameters(ModelConfig.for_size(size))
        passes = int(self.settings["max_passes"])
        if "model_config" in run.data:
            cfg = ModelConfig.from_dict(run.data["model_config"])
        else:
            small_text = tm["train_tokens"] * passes < 5 * params
            cfg = ModelConfig.for_size(size, dropout=0.1 if small_text else 0.0)
            run.data["model_config"] = cfg.to_dict()
            run.save()
        self.say(f"  {run.data.get('size_reason', size)}.")
        if cfg.dropout:
            self.say(f"  The text is small for this size, so dropout {cfg.dropout} is used against memorizing.")
        if run.data["options"].get("size", "auto") != "auto" and not run.data.get("warned_overfit"):
            if tm["train_tokens"] < params:
                self.say(f"  Warning: {size} has {fmt_count(params)} parameters but your text has only "
                         f"{fmt_count(tm['train_tokens'])} tokens, so it will likely memorize instead of learn; continuing.")
            run.data["warned_overfit"] = True
            run.save()
        self._end(4, t0, f"{size}, {params:,} parameters")
        return cfg

    # ------------------------------------------------------------------ stage 5
    def stage_measure(self, run: Run, cfg: ModelConfig, hw, tm: dict) -> Plan:
        size = run.data["size"]
        params = count_parameters(cfg)
        if run.data.get("plan"):
            plan = Plan.from_dict(run.data["plan"])
            self.say(f"[5/{N_STAGES}] Speed was measured earlier: {fmt_int(run.data['measured_tps'])} tokens per second.")
            return plan
        t0 = self._start(5, "Measuring the real training speed")
        seed = int(run.data["seed"])
        T = cfg.context
        train, offsets, _ = open_tokens(run.work)
        stream = TokenStream(train, offsets, T, seed)
        passes = int(self.settings["max_passes"])
        want_tokens = min(TOTAL_BATCH_TOKENS[size], max(T, tm["train_tokens"] // MIN_STEPS_PER_PASS))
        total_seqs = max(1, want_tokens // T)
        if hw.device == "cuda":
            micro = self._find_batch(cfg, hw, total_seqs)
        else:
            micro = 1
            while micro * 2 * T <= CPU_MICRO_TOKENS and micro * 2 <= total_seqs:
                micro *= 2
        micro = min(micro, total_seqs)
        accum = max(1, round(total_seqs / micro))
        tps = self._measure(cfg, hw, stream, micro, compiled=False)
        use_compile = False
        if hw.device == "cuda":
            use_compile, tps = self._try_compile(cfg, hw, stream, micro, tps)
        tokens_per_step = micro * accum * T
        steps_per_pass = max(1, tm["train_tokens"] // tokens_per_step)
        total = steps_per_pass * passes
        plan = Plan(micro_batch=micro, accum=accum, seq_len=T, total_steps=total, steps_per_pass=steps_per_pass,
                    max_passes=passes, peak_lr=PEAK_LR[size], warmup_steps=max(1, round(0.02 * total)),
                    val_interval=max(1, steps_per_pass // 50), precision=hw.precision, compile=use_compile,
                    patience=int(self.settings["patience"]))
        run.data["plan"] = plan.to_dict()
        run.data["measured_tps"] = tps
        run.save()
        one_pass = tm["train_tokens"] / tps
        self._end(5, t0, f"batch {micro} x {T} tokens, {accum} accumulation step{'s' if accum > 1 else ''}, "
                         f"{total:,} steps for {passes} passes" + (", torch.compile on" if use_compile else ""))
        self.say(f"Brain: {size}, {params:,} parameters")
        self.say(f"Measured speed: {fmt_int(tps)} tokens per second")
        self.say(f"One pass over your text: about {fmt_clock(one_pass)} (estimate)")
        if one_pass * passes > DAY and run.data["options"].get("size", "auto") != "auto":
            self.say(f"Warning: {passes} passes will take about {fmt_duration(one_pass * passes)} (estimate); "
                     f"continuing. A smaller size or fewer words would be faster.")
        return plan

    def _find_batch(self, cfg: ModelConfig, hw, max_seqs: int) -> int:
        """Largest micro-batch that leaves 10% of the VRAM free."""
        torch.manual_seed(0)
        model = Brain(cfg).to("cuda")
        opt = make_optimizer(model, 1e-4, 0.1, "cuda")
        total = torch.cuda.mem_get_info()[1]
        b = 1
        while b * 2 <= max(1, max_seqs) and b * 2 <= 256:
            b *= 2
        try:
            while b >= 1:
                self._check_stop("measure")
                try:
                    torch.cuda.empty_cache()
                    base_used = total - torch.cuda.mem_get_info()[0] - torch.cuda.memory_reserved()
                    torch.cuda.reset_peak_memory_stats()
                    for _ in range(2):
                        x = torch.randint(0, cfg.vocab_size, (b, cfg.context), device="cuda")
                        with autocast_for("cuda", hw.precision):
                            _, loss = model(x, x)
                        loss.backward()
                        opt.step()
                        opt.zero_grad(set_to_none=True)
                    torch.cuda.synchronize()
                    peak = torch.cuda.max_memory_reserved()
                    if base_used + peak <= 0.9 * total:
                        return b
                except Exception as exc:
                    if not is_oom(exc):
                        raise
                opt.zero_grad(set_to_none=True)
                gc.collect()
                torch.cuda.empty_cache()
                b //= 2
        finally:
            del model, opt
            gc.collect()
            torch.cuda.empty_cache()
        raise UserError("This brain size does not fit in the GPU memory even with a batch of 1; "
                        "close other programs that use the GPU or choose a smaller size.")

    def _measure(self, cfg: ModelConfig, hw, stream: TokenStream, micro: int, compiled: bool,
                 steps: int = MEASURE_STEPS) -> float:
        """Train real steps on a copy of the model and measure tokens per second."""
        device = hw.device
        torch.manual_seed(0)
        model = Brain(cfg).to(device)
        runner = torch.compile(model) if compiled else model
        opt = make_optimizer(model, 1e-4, 0.1, device)
        saved = stream.state()
        done, t_start = 0, None
        try:
            for i in range(MEASURE_WARMUP + steps):
                self._check_stop("measure")
                x, y = stream.next_batch(micro)
                x, y = x.to(device), y.to(device)
                with autocast_for(device, hw.precision):
                    _, loss = runner(x, y)
                loss.backward()
                opt.step()
                opt.zero_grad(set_to_none=True)
                if i == MEASURE_WARMUP - 1:
                    if device == "cuda":
                        torch.cuda.synchronize()
                    t_start = time.perf_counter()
                elif i >= MEASURE_WARMUP:
                    done += 1
                    if device == "cpu" and done >= 3 and time.perf_counter() - t_start > CPU_MEASURE_SECONDS:
                        break
            if device == "cuda":
                torch.cuda.synchronize()
            dt = time.perf_counter() - t_start
        finally:
            stream.load_state(saved)
            del model, runner, opt
            gc.collect()
            if device == "cuda":
                torch.cuda.empty_cache()
        if done < steps:
            self.say(f"  (measured over {done} steps to save time on the CPU)")
        return done * micro * cfg.context / dt

    def _try_compile(self, cfg, hw, stream, micro, eager_tps) -> tuple[bool, float]:
        try:
            tps = self._measure(cfg, hw, stream, micro, compiled=True, steps=10)
        except StopTraining:
            raise
        except Exception as exc:
            from .common import log_error
            log_error("testing torch.compile", exc)
            self.say("  torch.compile does not work on this PC; using normal mode (that is fine).")
            return False, eager_tps
        if tps > eager_tps * 1.05:
            self.say(f"  torch.compile works and is faster ({fmt_int(tps)} vs {fmt_int(eager_tps)} tokens/s); using it.")
            return True, tps
        self.say("  torch.compile works but is not faster here; using normal mode.")
        return False, eager_tps

    # ------------------------------------------------------------------ stage 6
    def stage_train(self, run: Run, cfg: ModelConfig, plan: Plan, hw, text: dict, tm: dict, hours):
        seed = int(run.data["seed"])
        train, offsets, val = open_tokens(run.work)
        stream = TokenStream(train, offsets, cfg.context, seed)
        n_val = int(min(512, max(8, 0.3 * plan.val_interval * plan.micro_batch * plan.accum)))
        val_x, val_y = val_windows(val, cfg.context, n_val)
        torch.manual_seed(seed)
        np.random.seed(seed % (2 ** 32))
        import random
        random.seed(seed)
        model = Brain(cfg)
        tok = self._tokenizer(run)
        screen = LiveScreen(self.console) if self.console.is_terminal else PlainScreen(self.say)

        def on_saved(step, total):
            run.data["progress"] = {"step": step, "total_steps": total, "at": now_iso()}
            run.save()

        trainer = Trainer(model=model, plan=plan, stream=stream, val_x=val_x, val_y=val_y, store=run.store,
                          controls=self.controls, screen=screen, device=hw.device,
                          info={"name": run.name, "size": run.data["size"], "params": count_parameters(cfg),
                                "tokens_per_word": tm["tokens_per_word"], "text_words": text["train_words"]},
                          log_path=run.log_csv, seed=seed, sample_fn=make_sampler(tok, seed),
                          hours_limit=hours, autosave_minutes=float(self.settings["autosave_minutes"]),
                          on_saved=on_saved)
        if trainer.restore(self.say):
            self.say(f"[6/{N_STAGES}] Continuing training from step {fmt_int(trainer.state.step)} of "
                     f"{fmt_int(plan.total_steps)}.")
        else:
            self.say(f"[6/{N_STAGES}] Training ...")
        self.say("Starting. Press C to stop and save, P to pause, S to save now.")
        run.data["status"] = "training"
        run.data["export_pending"] = True
        run.data["session_started"] = now_iso()
        run.save()
        t0 = time.monotonic()
        try:
            outcome = trainer.run(self.say)
        except RuntimeError as exc:
            msg = str(exc).lower()
            if hw.device == "cuda" and not is_oom(exc) and ("cuda" in msg or "cublas" in msg or "device" in msg):
                from .common import log_error
                log_error("GPU error during training", exc)
                try:
                    trainer.save_emergency()
                    saved = f"Progress was saved at step {fmt_int(trainer.state.step)}"
                except Exception:
                    saved = "Progress up to the last checkpoint is safe"
                raise UserError(f"The GPU stopped working (it may have gone to sleep or its driver restarted). "
                                f"{saved}; restart MyBrain and type /train to continue.") from exc
            raise
        run.data["last_session_seconds"] = time.monotonic() - t0
        run.save()
        return outcome, trainer

    def _tokenizer(self, run: Run):
        from .tokenizer import BrainTokenizer
        return BrainTokenizer.from_file(run.work / "tokenizer.json")

    # ------------------------------------------------------------------ after training
    def after_training(self, run: Run, outcome: str | None, trainer, plan) -> None:
        if outcome is None:
            return
        c = self.controls
        st = trainer.state
        if outcome == "fast_stop" or c.fast_stop:
            run.data["status"] = "stopped"
            run.save()
            self.say("Fast stop: saved only. The zip will be made the next time MyBrain starts.")
            self.say("Type /train to continue.")
            return
        bits = int(self.settings["bits"])
        if outcome in ("finished", "early_stop"):
            run.data["status"] = FINISHED
            run.data["finished_reason"] = outcome
            why = ("validation loss stopped improving" if outcome == "early_stop"
                   else f"all {plan.max_passes} planned passes are done")
            self.say(f"Training finished: {why}. Best validation loss {st.best_val:.3f} at step {fmt_int(st.best_step)}.")
            source = "best"
        elif outcome == "unstable":
            run.data["status"] = "stopped"
            self.say("Training became unstable 3 times even after lowering the learning rate, so it was stopped. "
                     "The zip is made from the best weights; try /train new with a smaller size or more text.")
            source = "best"
        else:
            run.data["status"] = "stopped"
            if outcome == "hours":
                self.say("Reached the hours= limit.")
            source = "newest"
        run.save()
        self.export(run, bits, source=source, verify=True)
        if c.stop_time:
            self.say(f"Stopped, saved and exported in {time.monotonic() - c.stop_time:.1f} s.")
        self.app.set_loaded(run.name)
        if run.status == FINISHED and run.kind == "pretrain" and self._learn_to_talk(run):
            return
        if run.status == FINISHED:
            self.say("Type /chat to talk to it, /teach to teach it answers, or /train new for another brain.")
        else:
            self.say("Type /train to continue or /chat to talk to it.")

    def _learn_to_talk(self, run: Run) -> bool:
        """After pre-training: if teachers wrote conversations (/chatdata), teach the brain to talk
        with them right away. Returns True if teaching ran (it prints its own next steps)."""
        from .chatdata import conv_dir, read_conversations
        folder = conv_dir(self.paths)
        convs, _ = read_conversations(folder)
        if len(convs) < 2:
            return False
        self.say("")
        self.say(f"Last stage: learning to talk from the {len(convs):,} conversations the teachers wrote "
                 f"(only the brain's answers are learned). Press C to stop; /teach {folder.relative_to(self.paths.root)} continues it.")
        from .teach import Teacher
        Teacher(self.app).teach(str(folder))
        return True

    # ------------------------------------------------------------------ export
    def export(self, run: Run, bits: int, source: str = "newest", verify: bool = True, quiet: bool = False) -> dict:
        store = run.store
        st, src_name = None, None
        if source == "best":
            st, src_name = store.load_best(), "best.pt"
        if st is None:
            st, src_name = store.newest_weights()
        if st is None:
            raise UserError(f"There are no checkpoints for {run.name} (maybe /clean removed them), so it cannot be exported.")
        tok_path = run.work / "tokenizer.json"
        if not tok_path.exists():
            raise UserError(f"The tokenizer of {run.name} is missing (maybe /clean removed it), so it cannot be exported.")
        cfg = ModelConfig.from_dict(st["config"])
        stats = self.make_stats(run, st, src_name)
        zip_path = run.zip_path
        if not quiet:
            self.console.print("Making the zip... ", end="")
        size = write_brain_zip(zip_path, st["model"], cfg, tok_path.read_text(encoding="utf-8"), stats, bits)
        rel = f"{zip_path.parent.name}/{zip_path.name}"
        if not quiet:
            self.console.print(f"done: {rel} ({size / 1024 ** 2:.1f} MB)", markup=False, highlight=False)
        result = {"zip": str(zip_path), "size": size, "bits": bits, "step": st["step"]}
        run.data["export"] = {"bits": bits, "source": src_name, "step": st["step"], "size": size, "at": now_iso()}
        run.data["export_pending"] = False
        run.save()
        if verify:
            result.update(self.check_zip(run, st, cfg, zip_path, bits, size, quiet))
        return result

    def check_zip(self, run: Run, st: dict, cfg: ModelConfig, zip_path: Path, bits: int, size: int,
                  quiet: bool = False) -> dict:
        val_path = run.work / ("teach_val.npz" if run.kind == "teach" else "val.bin")
        n = EXPORT_CHECK_SEQS
        orig = None
        device = "cuda" if torch.cuda.is_available() else "cpu"
        if val_path.exists() and val_path.stat().st_size > 0:
            x, y = load_eval_set(val_path, cfg.context, n)
            if len(x):
                model = build_model({k: v for k, v in st["model"].items() if k != "lm_head.weight"}, cfg, device)
                orig = eval_loss(model, x, y, device)
                del model
        res = verify_in_fresh_process(zip_path, val_path if orig is not None else None, cfg.context, n)
        if not res.get("ok"):
            raise UserError(f"The new zip could not be opened in a fresh process ({res.get('error')}); "
                            f"the checkpoints are safe, try /export again.")
        new = res.get("loss")
        params = count_parameters(cfg)
        out = {"orig_loss": orig, "zip_loss": new}
        if quiet:
            return out
        if orig is not None and new is not None:
            diff = new - orig
            pct = 100 * diff / max(1e-9, orig)
            same = abs(pct) < 1.0
            if same:
                self.say(f"Checked: the zip loads and gives the same quality (loss {orig:.3f} -> {new:.3f})")
            else:
                self.say(f"Checked: the zip loads; quality changed a little (loss {orig:.3f} -> {new:.3f})")
            self.say(f"Size: {fmt_bytes(params * 4)} of full-precision weights -> {fmt_bytes(size)} zip ({bits} bit); "
                     f"loss difference {diff:+.4f} ({pct:+.2f}%).")
            if bits == 4 and pct > 5:
                self.say(f"4 bit made the loss {pct:.1f}% worse; /export bits=8 is recommended for this brain.")
            out["pct"] = pct
        else:
            self.say("Checked: the zip loads in a fresh process and its checksums match "
                     "(no validation text available to compare quality).")
            self.say(f"Size: {fmt_bytes(params * 4)} of full-precision weights -> {fmt_bytes(size)} zip ({bits} bit).")
        return out

    def make_stats(self, run: Run, st: dict, src_name: str) -> dict:
        train = st.get("train", {})
        tm = read_json(run.work / "token_manifest.json", {}) or {}
        tmn = read_json(run.work / "text_manifest.json", {}) or {}
        tpw = tm.get("tokens_per_word") or 0
        tokens_seen = train.get("tokens_seen", 0)
        hw = run.data.get("hardware", {})
        recent = train.get("recent_losses") or []
        stats = {
            "name": run.name,
            "kind": run.kind,
            "taught": run.kind == "teach",
            "size": run.data.get("size"),
            "params": count_parameters(ModelConfig.from_dict(st["config"])),
            "steps": st["step"],
            "total_steps": (run.data.get("plan") or {}).get("total_steps"),
            "tokens_seen": tokens_seen,
            "words_learned": int(tokens_seen / tpw) if tpw else None,
            "passes": tokens_seen / tm["train_tokens"] if tm.get("train_tokens") else None,
            "train_loss": sum(recent[-20:]) / len(recent[-20:]) if recent else None,
            "val_loss": train.get("last_val") if src_name != "best.pt" else train.get("best_val"),
            "best_val_loss": train.get("best_val"),
            "first_val_loss": train.get("first_val"),
            "training_seconds": train.get("train_seconds"),
            "hardware": hw.get("gpu") or f"CPU ({hw.get('threads', '?')} threads)",
            "precision": hw.get("precision"),
            "text_words": tmn.get("train_words"),
            "tokens_per_word": tpw or None,
            "from_checkpoint": src_name,
            "exported": now_iso(),
            "created": run.data.get("created"),
        }
        if run.kind == "teach":
            stats.update({"base": run.data.get("base"), "teach_file": run.data.get("teach_file"),
                          "teach_pairs": run.data.get("teach_pairs")})
        return stats


_STAGE_WORDS = {"check": "checking the PC", "text": "getting the text", "tokens": "making tokens",
                "measure": "measuring the speed"}


def make_sampler(tok, seed: int, prompt_ids: list[int] | None = None, max_new: int = 32):
    """A function that writes a short sample with its own random generator (so the training
    random numbers, and therefore resuming, are not affected)."""
    from .generate import generate_tokens
    gens: dict = {}

    def sample(model) -> str:
        device = next(model.parameters()).device
        g = gens.get(device.type)
        if g is None:
            g = gens[device.type] = torch.Generator(device=device)
            g.manual_seed(seed + 99)
        ids = list(generate_tokens(model, prompt_ids or [END], max_new, temperature=0.8, top_p=0.95,
                                   repetition_penalty=1.1, stop_ids={END}, generator=g))
        return tok.decode(ids).strip() + " ..."
    return sample


# ----------------------------------------------------------------------------- DATA_SOURCES.md

def write_data_sources(paths) -> None:
    from .runs import list_runs
    lines = [
        "# Data sources",
        "",
        "This file is written by MyBrain every time text is prepared. It lists where the text",
        "of every brain came from, its license, and how many words were kept.",
        "",
        "## Public datasets MyBrain can download",
        "",
        "| Dataset | Used for | Field | Link |",
        "|---|---|---|---|",
    ]
    for key, spec in DATASETS.items():
        used = "tiny and small brains" if key == "stories" else "medium, large and xl brains"
        cfg = f" (config `{spec['config']}`)" if spec["config"] else ""
        lines.append(f"| {spec['repo']}{cfg} | {used}: {spec['about']} | `{spec['field']}` | {spec['url']} |")
    lines += ["", "The license of each dataset is read from Hugging Face when the text is downloaded and",
              "recorded below for each brain.", "", "## Text used by each brain", ""]
    any_run = False
    for run in sorted(list_runs(paths), key=lambda r: r.data.get("created", "")):
        tm = read_json(run.work / "text_manifest.json")
        if not tm:
            continue
        any_run = True
        lines += [f"### {run.name} (text prepared {run.data.get('created', '')[:10]})", "",
                  "| Source | License | Words kept | Documents | Duplicates removed | Nearly empty removed |",
                  "|---|---|---|---|---|---|"]
        for name, s in tm["sources"].items():
            lic = s.get("license", "your own files")
            lines.append(f"| {name} | {lic} | {s['words']:,} | {s['docs']:,} | {s['dups_removed']:,} | "
                         f"{s['empty_dropped']:,} |")
        lines += ["", f"Total: {tm['words']:,} words; {tm['val_words']:,} words ({tm['val_docs']:,} documents) "
                      f"kept aside for validation and never trained on.", ""]
    if not any_run:
        lines.append("No text has been prepared yet.")
    (paths.root / "DATA_SOURCES.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
