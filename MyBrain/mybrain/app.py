"""The menu: start-up screen, command handling and chat."""
from __future__ import annotations

import os
import shutil
import time
from pathlib import Path

from .commands import COMMANDS, Command, export_options, parse, suggest, train_options
from .common import (Controls, EmergencyExit, Paths, Settings, SETTINGS_SPEC, UserError, fmt_bytes, fmt_count,
                     fmt_duration, fmt_int, log_error, read_json)

MENU_HINT = "Type /train to start, /help for all commands."


def _console():
    from rich.console import Console
    return Console(highlight=False, soft_wrap=False)


class App:
    def __init__(self, console=None, input_fn=None):
        self.paths = Paths()
        self.paths.ensure()
        self.settings = Settings(self.paths)
        self.controls = Controls()
        self.console = console or _console()
        self.input = input_fn or input
        self.brain = None              # LoadedBrain, loaded on first use
        self.loaded_name: str | None = None
        self.chat_session = None
        self.dataset_override = None   # tests can replace the download
        self._device = None

    # ------------------------------------------------------------------ output
    def say(self, msg: str = "") -> None:
        self.console.print(msg, markup=False, highlight=False)

    def error(self, msg: str) -> None:
        self.console.print(msg, style="red", markup=False, highlight=False)

    @property
    def device(self) -> str:
        if self._device is None:
            import torch
            self._device = "cuda" if torch.cuda.is_available() else "cpu"
        return self._device

    # ------------------------------------------------------------------ brains on disk
    def brain_files(self) -> list[Path]:
        files = list(self.paths.brains.glob("*.brain.zip"))
        return sorted(files, key=lambda p: p.stat().st_mtime, reverse=True)

    def set_loaded(self, name: str | None) -> None:
        self.loaded_name = name
        self.brain = None
        self.chat_session = None
        self.settings.state["loaded"] = name or ""
        self.settings.save()

    def require_brain(self):
        """The loaded brain, read from its zip the first time it is needed."""
        if not self.loaded_name:
            raise UserError("No brain is loaded; type /train to train one or /brains to see saved ones.")
        if self.brain is None:
            from .export import load_brain
            path = self.paths.brains / f"{self.loaded_name}.brain.zip"
            if not path.exists():
                name = self.loaded_name
                self.set_loaded(None)
                raise UserError(f"The brain {name} has no zip in brains/ any more; load another with /load.")
            self.brain = load_brain(path, self.device)
        return self.brain

    # ------------------------------------------------------------------ start-up
    def startup(self) -> None:
        from .hardware import detect
        from .runs import unfinished_runs
        self.console.print("MYBRAIN", style="bold")
        hw = detect(self.paths.root)
        if hw.device == "cuda":
            self.say(f"GPU: {hw.gpu_name}, {hw.vram_free / 1024 ** 3:.1f}/{hw.vram_total / 1024 ** 3:.1f} GB free")
        else:
            self.say("GPU: CPU only, training will be slow")
        self.recover_exports()
        name = self.settings.state.get("loaded") or ""
        if not name or not (self.paths.brains / f"{name}.brain.zip").exists():
            files = self.brain_files()
            name = files[0].name.replace(".brain.zip", "") if files else ""
        if name:
            from .export import peek_brain
            cfg, _ = peek_brain(self.paths.brains / f"{name}.brain.zip")
            if cfg:
                from .model import ModelConfig, count_parameters
                self.loaded_name = name
                self.say(f"Loaded brain: {name}, {count_parameters(ModelConfig.from_dict(cfg)):,} parameters")
            else:
                self.say(f"Loaded brain: none ({name}.brain.zip could not be read)")
        else:
            self.say("Loaded brain: none")
        unf = [r for r in unfinished_runs(self.paths, kind=None) if r.data.get("progress") or r.status != "new"]
        if unf:
            r = unf[0]
            self.say(f"Unfinished training: {r.name}, {r.percent():.0f}%")
        else:
            self.say("Unfinished training: none")
        from .chatdata import count_conversations
        n_conv = count_conversations(self.paths)
        if n_conv:
            self.say(f"Conversations by teachers: {n_conv:,} (/chatdata writes more)")
        self.say("")
        self.say(MENU_HINT)

    def recover_exports(self) -> None:
        """Finish the zip of a run whose last session ended before its export (crash, closed window)."""
        from .pipeline import Pipeline
        from .runs import list_runs
        for run in list_runs(self.paths):
            if not run.data.get("export_pending") or run.locked_by_other():
                continue
            st, src = run.store.newest_weights()
            if st is None:
                continue
            try:
                bits = int((run.data.get("export") or {}).get("bits") or self.settings["bits"])
                res = Pipeline(self).export(run, bits, source="newest", verify=False, quiet=True)
                from .export import read_brain_zip
                read_brain_zip(Path(res["zip"]))   # make sure it opens and the checksums match
                self.say(f"The last session of {run.name} ended before its zip was made, so it was made now "
                         f"from step {fmt_int(res['step'])}: brains/{run.name}.brain.zip ({res['size'] / 1024 ** 2:.1f} MB).")
                if not self.settings.state.get("loaded"):
                    self.set_loaded(run.name)
            except UserError as exc:
                self.error(f"Could not finish the zip of {run.name}: {exc}")
            except Exception as exc:
                log_error(f"finishing export of {run.name}", exc)
                self.error(f"Could not finish the zip of {run.name}; the details are in logs/error.log.")

    # ------------------------------------------------------------------ main loop
    def loop(self) -> None:
        while True:
            try:
                line = self.input("> ")
            except EOFError:
                self.say("")
                return
            except KeyboardInterrupt:
                self.say("")
                self.say("Type /exit to close MyBrain.")
                continue
            if not self.handle(line):
                return

    def handle(self, line: str) -> bool:
        """Run one line. Returns False when the program should close."""
        try:
            cmd = parse(line)
        except UserError as exc:
            self.error(str(exc))
            return True
        if cmd is None:
            return True
        name = cmd.name or "chat"
        try:
            if cmd.name is None:
                return self.chat_message(cmd.text)
            return getattr(self, f"cmd_{cmd.name}")(cmd) is not False
        except UserError as exc:
            self.error(str(exc))
        except KeyboardInterrupt:
            self.say("")
            self.say("Stopped.")
        except (EmergencyExit, SystemExit):
            raise
        except Exception as exc:
            log_error(f"/{name}", exc)
            self.error(f"Something unexpected went wrong in /{name} ({type(exc).__name__}); "
                       f"the full details are in logs/error.log.")
        return True

    # ------------------------------------------------------------------ commands
    def cmd_help(self, cmd: Command):
        if cmd.words:
            name = cmd.words[0].lstrip("/").lower()
            if name not in COMMANDS:
                close = suggest(name, COMMANDS)
                raise UserError(f"There is no command /{name}." + (f" Did you mean /{close}?" if close else ""))
            short, usage, long = COMMANDS[name]
            self.say(f"{usage}")
            self.say(f"  {short}")
            if long:
                for line in long.splitlines():
                    self.say(f"  {line}")
            return
        from rich.table import Table
        t = Table(show_header=False, box=None, padding=(0, 2))
        for name, (short, usage, _) in COMMANDS.items():
            t.add_row(f"/{name}", short)
        self.console.print(t)
        self.say("Type /help <command> for details and examples, for example /help train.")
        self.say("Text without / is sent to the loaded brain as a chat message.")

    def cmd_exit(self, cmd: Command):
        self.say("Bye.")
        return False

    def cmd_stop(self, cmd: Command):
        self.say("Nothing is training.")

    def cmd_train(self, cmd: Command):
        from .pipeline import Pipeline
        opts = train_options(cmd)
        Pipeline(self).train(opts)
        if self.controls.exit_after:
            self.say("Bye.")
            return False

    def cmd_chatdata(self, cmd: Command):
        from .chatdata import ChatWriter, chatdata_options
        ChatWriter(self).run(chatdata_options(cmd))
        if self.controls.exit_after:
            self.say("Bye.")
            return False

    def cmd_update(self, cmd: Command):
        from .update import update_program
        if update_program(self):
            return False

    def cmd_teach(self, cmd: Command):
        if not cmd.text.strip():
            raise UserError("Tell /teach which file to use, for example /teach examples/teach_example.jsonl.")
        from .teach import Teacher
        Teacher(self).teach(cmd.text)
        if self.controls.exit_after:
            self.say("Bye.")
            return False

    def cmd_brains(self, cmd: Command):
        from rich.table import Table
        from .export import peek_brain
        from .model import ModelConfig, count_parameters
        from .runs import unfinished_runs
        files = self.brain_files()
        if not files:
            self.say("There are no saved brains yet; type /train to make one.")
        else:
            t = Table(box=None, padding=(0, 1))
            for col in ("#", "name", "size", "params", "words", "val loss", "zip", "date"):
                t.add_column(col, no_wrap=True, justify="right" if col in ("#", "params", "words", "val loss", "zip") else "left")
            for i, p in enumerate(files, start=1):
                cfg, stats = peek_brain(p)
                name = p.name.replace(".brain.zip", "")
                mark = " *" if name == self.loaded_name else ""
                zip_size = fmt_bytes(p.stat().st_size)
                if not cfg:
                    t.add_row(str(i), name + mark, "?", "?", "?", "?", zip_size, "unreadable")
                    continue
                params = count_parameters(ModelConfig.from_dict(cfg))
                size = (stats.get("size") or "?") + (" chat" if stats.get("taught") else "")
                words = stats.get("words_learned")
                val = stats.get("val_loss")
                date = (stats.get("exported") or "")[:10]
                t.add_row(str(i), name + mark, size, fmt_count(params), fmt_count(words) if words else "-",
                          f"{val:.3f}" if isinstance(val, (int, float)) else "-",
                          f"{zip_size} {stats.get('bits', '?')}b", date)
            self.console.print(t)
            self.say("* = loaded. Type /load <number or name> to load another.")
        unf = unfinished_runs(self.paths, kind=None)
        if unf:
            self.say("Unfinished: " + ", ".join(f"{r.name} ({r.percent():.0f}%)" for r in unf))

    def cmd_load(self, cmd: Command):
        if not cmd.words:
            raise UserError("Tell /load which brain, for example /load 1 or /load bob (see /brains).")
        arg = cmd.text.strip()
        files = self.brain_files()
        if arg.isdigit():
            i = int(arg)
            if not 1 <= i <= len(files):
                raise UserError(f"There is no brain number {i}; /brains shows {len(files)} brain{'s' if len(files) != 1 else ''}.")
            name = files[i - 1].name.replace(".brain.zip", "")
        else:
            names = [p.name.replace(".brain.zip", "") for p in files]
            if arg not in names:
                low = {n.lower(): n for n in names}
                if arg.lower() in low:
                    arg = low[arg.lower()]
                else:
                    close = suggest(arg, names)
                    raise UserError(f"There is no brain called {arg}." + (f" Did you mean {close}?" if close else
                                    " Type /brains to see the list."))
            name = arg
        self.set_loaded(name)
        brain = self.require_brain()
        self.say(f"Loaded {name}: {brain.stats.get('size', '?')}, {brain.model.num_parameters():,} parameters"
                 f"{', taught to answer' if brain.stats.get('taught') else ''}.")

    def cmd_info(self, cmd: Command):
        from .runs import Run
        brain = self.require_brain()
        s, c = brain.stats, brain.cfg
        rows = [
            ("Name", brain.name + (" (taught with /teach, from " + str(s.get("base")) + ")" if s.get("taught") else "")),
            ("File", f"{brain.path} ({fmt_bytes(brain.path.stat().st_size)}, {s.get('bits', '?')} bit)"),
            ("Size", f"{s.get('size', '?')}: width {c.dim}, {c.n_layers} layers, {c.n_heads} heads, "
                     f"vocabulary {c.vocab_size:,}, context {c.context:,} tokens"),
            ("Parameters", f"{brain.model.num_parameters():,}"),
            ("Words learned", f"{fmt_count(s['words_learned'])}" if s.get("words_learned") else "-"),
            ("Steps", f"{fmt_int(s.get('steps', 0))}" + (f" of {fmt_int(s['total_steps'])} planned" if s.get("total_steps") else "")),
            ("Passes over the text", f"{s['passes']:.2f}" if s.get("passes") else "-"),
            ("Training loss", f"{s['train_loss']:.3f}" if s.get("train_loss") else "-"),
            ("Validation loss", f"{s['val_loss']:.3f}" if s.get("val_loss") else "-"),
            ("Validation at start", f"{s['first_val_loss']:.3f}" if s.get("first_val_loss") else "-"),
            ("Training time", fmt_duration(s["training_seconds"]) if s.get("training_seconds") else "-"),
            ("Trained on", f"{s.get('hardware', '?')} ({s.get('precision', '?')})"),
            ("Text", f"{s['text_words']:,} words" if s.get("text_words") else "-"),
            ("Exported", f"{(s.get('exported') or '')[:19].replace('T', ' ')} from {s.get('from_checkpoint', '?')}"),
        ]
        if s.get("taught"):
            rows.append(("Taught with", f"{s.get('teach_file')} ({s.get('teach_pairs')} pairs)"))
        run = Run(self.paths, brain.name)
        if run.exists:
            rows.append(("Run status", f"{run.status} ({run.percent():.0f}% of planned steps)"))
            rows.append(("Checkpoints", fmt_bytes(run.store.size_on_disk()) if run.ckpt_dir.exists() else "none"))
        for k, v in rows:
            self.say(f"{k:<22}{v}")

    def cmd_data(self, cmd: Command):
        from .data import own_files
        from .runs import Run, list_runs
        run = None
        if self.loaded_name:
            r = Run(self.paths, self.loaded_name)
            if r.exists and r.kind == "teach":
                r = Run(self.paths, r.data.get("base", ""))
            run = r if r.exists else None
        if run is None:
            runs = [r for r in list_runs(self.paths) if (r.work / "text_manifest.json").exists()]
            run = runs[0] if runs else None
        files = own_files(self.paths)
        self.say(f"Your data folder ({self.paths.data}): {len(files)} file{'s' if len(files) != 1 else ''} "
                 f"(.txt, .md, .jsonl)")
        for f in files[:30]:
            self.say(f"  {f.relative_to(self.paths.data)}  {fmt_bytes(f.stat().st_size)}")
        if run is None:
            self.say("No text has been prepared yet; /train does it.")
            return
        tm = read_json(run.work / "text_manifest.json")
        if not tm:
            self.say(f"The text for {run.name} is not prepared yet; /train continues it.")
            return
        tok = read_json(run.work / "token_manifest.json") or {}
        self.say(f"Text of {run.name}:")
        for name, s in tm["sources"].items():
            lic = f", license {s['license']}" if s.get("license") else ""
            self.say(f"  {name}{lic}: {s['words']:,} words in {s['docs']:,} documents, "
                     f"{s['dups_removed']:,} duplicates removed, {s['empty_dropped']:,} nearly empty removed")
        for fname, info in (tm.get("files") or {}).items():
            bad = f", {info['bad_lines']} bad lines skipped" if info.get("bad_lines") else ""
            self.say(f"    {fname}: {info['words']:,} words, read as {info['encoding']}{bad}")
        self.say(f"  Total: {tm['words']:,} words; {tm['dups_removed']:,} duplicates removed; "
                 f"{tm['val_docs']:,} documents ({tm['val_words']:,} words) kept aside for validation.")
        if tok:
            self.say(f"  Tokens: {tok['train_tokens']:,} for training, {tok['val_tokens']:,} for validation, "
                     f"{tok['tokens_per_word']:.2f} tokens per word.")
        if tm.get("download_note"):
            self.say(f"  Note: {tm['download_note']}.")
        self.say("Sources and licenses are also listed in DATA_SOURCES.md.")

    def cmd_bench(self, cmd: Command):
        from .bench import run_bench
        run_bench(self)

    def cmd_settings(self, cmd: Command):
        if cmd.options:
            for k, v in cmd.options.items():
                if k not in SETTINGS_SPEC:
                    close = suggest(k, SETTINGS_SPEC)
                    raise UserError(f"There is no setting {k}." + (f" Did you mean {close}?" if close else ""))
                self.settings.set(k, v)
                self.say(f"{k} is now {self.settings[k]} (saved).")
            if self.chat_session is not None and "temperature" in cmd.options:
                self.chat_session.temperature = float(self.settings["temperature"])
            return
        for k, (default, typ, lo, hi, help_) in SETTINGS_SPEC.items():
            self.say(f"{k:<20}{str(self.settings[k]):<10}{help_}")
        self.say("Change one with /settings name=value, for example /settings temperature=0.7.")

    def cmd_export(self, cmd: Command):
        from .pipeline import Pipeline
        from .runs import Run
        bits = export_options(cmd, int(self.settings["bits"]))
        if not self.loaded_name:
            raise UserError("No brain is loaded; load one with /load first.")
        run = Run(self.paths, self.loaded_name)
        if not run.exists:
            raise UserError(f"The training run of {self.loaded_name} is not on this PC, so it cannot be exported again.")
        src = (run.data.get("export") or {}).get("source")
        Pipeline(self).export(run, bits, source="best" if src == "best.pt" else "newest", verify=True)
        self.set_loaded(run.name)

    def cmd_delete(self, cmd: Command):
        from .runs import Run
        name = cmd.text.strip()
        if not name:
            raise UserError("Tell /delete which brain, for example /delete bob.")
        run = Run(self.paths, name)
        zip_path = self.paths.brains / f"{name}.brain.zip"
        if not run.dir.exists() and not zip_path.exists():
            names = [p.name.replace(".brain.zip", "") for p in self.brain_files()] + \
                    [p.name for p in self.paths.runs.glob("*") if p.is_dir()]
            close = suggest(name, set(names))
            raise UserError(f"There is no brain called {name}." + (f" Did you mean {close}?" if close else ""))
        if run.locked_by_other():
            raise UserError(f"{name} is being trained in another MyBrain window; stop it there first.")
        size = (zip_path.stat().st_size if zip_path.exists() else 0) + _folder_size(run.dir)
        self.say(f"This deletes {name}: its zip and its training folder with all checkpoints ({fmt_bytes(size)}).")
        answer = self.input(f"Type {name} to delete it, or press Enter to cancel: ").strip()
        if answer != name:
            self.say("Cancelled; nothing was deleted.")
            return
        if zip_path.exists():
            zip_path.unlink()
        if run.dir.exists():
            shutil.rmtree(run.dir)
        if self.loaded_name == name:
            self.set_loaded(None)
        from .pipeline import write_data_sources
        write_data_sources(self.paths)
        self.say(f"Deleted {name}.")

    def cmd_clean(self, cmd: Command):
        from .runs import list_runs
        items: list[tuple[str, list[Path]]] = []
        cache = self.paths.cache
        cache_files = [p for p in cache.rglob("*") if p.is_file()] if cache.exists() else []
        if cache_files:
            items.append(("downloaded text cache (cache/)", cache_files))
        kept = []
        for run in list_runs(self.paths):
            if run.unfinished:
                kept.append(run.name)
                continue
            ckpts = [run.ckpt_dir / n for n in ("latest.pt", "previous.pt", "emergency.pt", "latest.pt.new")
                     if (run.ckpt_dir / n).exists()]
            if ckpts:
                items.append((f"{run.name}: checkpoints for continuing training (best.pt is kept)", ckpts))
            work = [run.work / n for n in ("docs.jsonl", "train.bin", "train_offsets.bin", "text_progress.json",
                                            "token_progress.json") if (run.work / n).exists()]
            if work:
                items.append((f"{run.name}: prepared text and token files", work))
        total = sum(p.stat().st_size for _, ps in items for p in ps)
        if not items:
            self.say("There is nothing to clean." + (f" Unfinished trainings are always kept: {', '.join(kept)}." if kept else ""))
            return
        for label, ps in items:
            self.say(f"  {fmt_bytes(sum(p.stat().st_size for p in ps)):>10}  {label}")
        self.say(f"  {fmt_bytes(total):>10}  in total")
        if kept:
            self.say(f"Unfinished trainings are kept so they can continue: {', '.join(kept)}.")
        self.say("Brain zips are never removed by /clean.")
        answer = self.input("Type yes to delete these files, or press Enter to cancel: ").strip().lower()
        if answer != "yes":
            self.say("Cancelled; nothing was deleted.")
            return
        for _, ps in items:
            for p in ps:
                try:
                    p.unlink()
                except OSError:
                    pass
        self.say(f"Freed {fmt_bytes(total)}.")

    # ------------------------------------------------------------------ chat and writing
    def _first_chat_notice(self, brain) -> None:
        if brain.stats.get("taught"):
            return
        shown = self.settings.state.setdefault("chat_notice_shown", [])
        if brain.name in shown:
            return
        self.say(f"Note: {brain.name} was only trained to continue text, so it does not really answer "
                 f"questions; it continues what you write. To teach it to answer, use /teach "
                 f"(for example /teach examples/teach_example.jsonl).")
        shown.append(brain.name)
        self.settings.save()

    def _stream_answer(self, pieces, start_col: int = 0) -> bool:
        """Print pieces as they come, wrapping at spaces. Returns False if Ctrl+C stopped the answer."""
        wrap = _Wrapper(self.console, start_col)
        try:
            for piece in pieces:
                wrap.add(piece)
            wrap.flush()
            self.say("")
            return True
        except KeyboardInterrupt:
            wrap.flush()
            self.say(" [stopped]")
            return False

    def chat_message(self, text: str) -> bool:
        if not self.loaded_name:
            self.say("No brain is loaded yet; type /train to train one, or /brains to see saved ones.")
            return True
        brain = self.require_brain()
        self._first_chat_notice(brain)
        if self.chat_session is None:
            from .generate import ChatSession
            self.chat_session = ChatSession(brain, self.settings)
        self.console.print(f"{brain.name}: ", end="", style="bold", markup=False)
        self._stream_answer(self.chat_session.reply(text), start_col=len(brain.name) + 2)
        return True

    def cmd_chat(self, cmd: Command):
        brain = self.require_brain()
        from .generate import ChatSession
        if self.chat_session is None:
            self.chat_session = ChatSession(brain, self.settings)
        self.say(f"Chatting with {brain.name}. /reset clears the conversation, /menu goes back, "
                 f"/temp 0.7 changes the temperature. Ctrl+C stops an answer.")
        self._first_chat_notice(brain)
        last_interrupt = 0.0
        while True:
            try:
                line = self.input("You: ")
            except EOFError:
                self.say("")
                return
            except KeyboardInterrupt:
                self.say("")
                return
            s = line.strip()
            if not s:
                continue
            if s.startswith("/"):
                parts = s[1:].split()
                word = parts[0].lower() if parts else ""
                if word in ("menu", "exit", "quit", "back"):
                    return
                if word == "reset":
                    self.chat_session.reset()
                    self.say("The conversation was cleared.")
                    continue
                if word == "temp":
                    if len(parts) < 2:
                        self.say(f"The temperature is {self.chat_session.temperature}; change it with /temp 0.7.")
                        continue
                    from .common import parse_float
                    v = parse_float(parts[1], "temperature")
                    if not 0 <= v <= 5:
                        self.error("The temperature must be between 0 and 5; for example /temp 0.7.")
                        continue
                    self.chat_session.temperature = v
                    self.say(f"Temperature set to {v} for this chat (use /settings temperature={v} to keep it).")
                    continue
                if word == "help":
                    self.say("In chat: /reset clears the conversation, /menu goes back, /temp 0.7 sets the temperature.")
                    continue
                close = suggest(word, ["reset", "menu", "temp", "help"])
                self.error("In chat you can use /reset, /menu, /temp and /help."
                           + (f" Did you mean /{close}?" if close else " Type /menu to use other commands."))
                continue
            self.console.print(f"{brain.name}: ", end="", style="bold", markup=False)
            try:
                finished = self._stream_answer(self.chat_session.reply(s), start_col=len(brain.name) + 2)
            except KeyboardInterrupt:
                finished = False
            if not finished:
                # Ctrl+C stopped this answer; a second Ctrl+C (now or at the prompt) goes back to the menu.
                now = time.monotonic()
                if now - last_interrupt < 2.0:
                    return
                last_interrupt = now

    def cmd_write(self, cmd: Command):
        if not cmd.text.strip():
            raise UserError("Give /write some text to continue, for example /write Once upon a time.")
        brain = self.require_brain()
        from .generate import write_stream
        self.console.print(cmd.text, end="", style="bold", markup=False, highlight=False)
        self._stream_answer(write_stream(brain, cmd.text, self.settings), start_col=len(cmd.text.splitlines()[-1]))


class _Wrapper:
    """Streams text to the console and breaks lines at spaces instead of inside words."""

    def __init__(self, console, col: int = 0):
        self.console = console
        self.width = max(20, console.width - 1)
        self.col = col
        self.word = ""

    def _out(self, s: str) -> None:
        self.console.file.write(s)
        self.console.file.flush()

    def add(self, piece: str) -> None:
        for ch in piece:
            if ch == "\n":
                self.flush()
                self._out("\n")
                self.col = 0
            elif ch == " ":
                self.flush()
                if self.col >= self.width:
                    self._out("\n")
                    self.col = 0
                elif self.col > 0:
                    self._out(" ")
                    self.col += 1
            else:
                self.word += ch
                if len(self.word) >= self.width:
                    self.flush()

    def flush(self) -> None:
        if not self.word:
            return
        if self.col + len(self.word) > self.width and self.col > 0:
            self._out("\n")
            self.col = 0
        self._out(self.word)
        self.col += len(self.word)
        self.word = ""


def _folder_size(folder: Path) -> int:
    if not folder.exists():
        return 0
    return sum(p.stat().st_size for p in folder.rglob("*") if p.is_file())


def main(argv=None) -> int:
    os.environ.setdefault("TOKENIZERS_PARALLELISM", "true")
    os.environ.setdefault("HF_HUB_DISABLE_TELEMETRY", "1")
    try:
        app = App()
    except Exception as exc:
        log_error("start", exc)
        print("MyBrain could not start; the full details are in logs/error.log.")
        return 1
    from .shutdown import MenuSignals, WindowsCloseGuard
    WindowsCloseGuard(app.controls).install()
    MenuSignals.install()
    try:
        app.startup()
        app.loop()
        return 0
    except EmergencyExit:
        return 0
    except KeyboardInterrupt:
        print()
        return 0
    except SystemExit as exc:
        return int(exc.code or 0) if isinstance(exc.code, int) else 0
    except Exception as exc:
        log_error("main", exc)
        app.error(f"MyBrain stopped because of an unexpected problem ({type(exc).__name__}); "
                  f"the full details are in logs/error.log.")
        return 1
