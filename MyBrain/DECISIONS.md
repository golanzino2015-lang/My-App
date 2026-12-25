# Decisions

Normal choices made while building MyBrain, each with one line of reasoning.

## Project layout
- **The project lives in `MyBrain/` inside the existing repository.** The repository already holds an Android app and its README; a subfolder keeps your files untouched.
- **Extra modules `common.py`, `runs.py`, `pipeline.py`, `bench.py` next to the ones in the spec.** Shared helpers, run bookkeeping, the six `/train` stages and `/bench` each needed a home; putting them in `app.py` would have made it very long.
- **`tokenizers` is pinned to 0.23.3, not the newest 1.0.0.** 1.0.0 on PyPI is a reworked pre-release ("not for release yet") with no trainers, so it cannot train our own tokenizer.

## Model
- **Rotary positions use the "two halves" layout** (rotate the first half of each head against the second). Same maths as the pair layout, simpler code.
- **The normalization weights and the loss are computed in float32 even under bf16/fp16.** Avoids precision problems that small models are sensitive to.
- **Parameter counts:** tiny 1,377,408; small 10,244,160; medium 34,087,424; large 97,536,768 (calculated by the program, matching the spec's approximations).

## Text
- **Encoding detection without extra packages:** byte-order marks, a UTF-16 zero-byte check, then UTF-8, then Windows-1252, then Latin-1. `chardet` is not on the allowed list, and these cover nearly all real text files.
- **Your own `.txt`/`.md` files are cut into documents of at most 1,000 words at paragraph breaks.** A whole book as one document would make the 1% validation split impossible for small folders.
- **`.jsonl` files: the `text` field is used (or `content`/`body`), otherwise all string values joined.** Covers the common layouts.
- **Unicode is normalized with NFKC** and the common "UTF-8 read as Windows-1252" damage (`â€™`) is repaired. NFKC folds look-alike characters, which keeps a small vocabulary useful.
- **"Nearly empty" means fewer than 5 words or 20 characters.**
- **Literal special-token text (like `<|end|>`) is removed from documents.** Otherwise training text could fake a chat turn.
- **The 1% validation documents are the ones with the smallest SHA-256 of `seed:document-hash`.** Deterministic for a given seed and independent of the order the text arrived in.
- **Downloaded text is cached in `cache/downloads/` and shared by all brains.** A second brain on the same dataset does not download it again; `/clean` can remove it.
- **Datasets:** `roneneldan/TinyStories` (field `text`) for tiny and small, `HuggingFaceFW/fineweb-edu` config `sample-10BT` (field `text`) for medium and large. The license is read from Hugging Face at download time and written to `DATA_SOURCES.md`.

## Tokenizer
- **Byte-level BPE, trained on up to 25 million characters spread evenly over the training text (never on validation text).** Byte-level means any text can be encoded and decoded back exactly.
- **Special tokens get ids 0-3 in the order `<|end|>`, `<|user|>`, `<|brain|>`, `<|pad|>`.** Fixed ids make the code simpler.
- **Every document ends with `<|end|>`; `/write` and training samples start with `<|end|>`.** The model then knows a new text begins.

## Size choice
- **The size is decided in stage 1**, because the tokenizer's vocabulary (stage 3) and the dataset choice (stage 2) depend on it; stage 4 confirms it with the real token count.
- **`auto` picks the largest size that (a) fits in memory, (b) has no more parameters than the text has tokens, and (c) should finish the planned passes within 24 hours.** (c) uses a measured matrix-multiply speed times 0.35, printed as an estimate; without it `auto` could start a weeks-long run on a CPU.
- **Before the tokenizer exists, 1.35 tokens per word is assumed for the size decision only.** After stage 3 the measured ratio is used everywhere.
- **Dropout 0.1 when the text gives fewer than 5 token-visits per parameter over the planned passes, else 0.0.**
- **The overfit warning is shown when a forced size has more parameters than the text has tokens.**

## Training
- **The peak learning rates are the ones from the spec (1e-3, 8e-4, 6e-4, 4e-4), not tuned.** No other values were tried: `tiny` learned steadily with 1e-3 in the real test, and tuning the larger sizes needs a GPU.
- **Total batch:** about 1/500 of the training tokens, at most 32K/64K/128K/256K tokens for tiny/small/medium/large, at least one sequence. This gives at least ~500 steps per pass for small texts and normal batches for big ones.
- **CPU micro-batch: at most 8,192 tokens.** Keeps one step short so C reacts quickly; CPUs gain nothing from bigger batches.
- **GPU micro-batch: the largest power of two (up to the total batch) whose measured peak memory leaves 10% of VRAM free.**
- **CPU training uses float32.** bf16 on most desktop CPUs is slower than float32.
- **Speed measurement uses a throw-away copy of the model, so the 30 measured steps do not change the brain.** Keeps training reproducible from the seed.
- **On the CPU the measurement stops after 60 seconds (at least 3 steps).** 30 steps of the large size would take over 10 minutes on a CPU.
- **`torch.compile` is only tried on NVIDIA GPUs, and only used if it works and is at least 5% faster.** On the CPU and on Windows without Triton it usually fails or does not help.
- **"Loss suddenly explodes" means the loss is more than double (and more than +2.0 above) the median of the last 50 steps, after warm-up.** Normal noise never does that.
- **Validation loss is measured with the same fixed windows from the start of the validation tokens, sized to cost about 10% of training time between checks.**
- **A full checkpoint is also saved on every new best validation result** (as the spec asks), and `best.pt` holds only weights to save disk.
- **Early stopping counts validation checks without a new best; the default patience is 5 (`/settings patience=`).**
- **The quick save on window close holds weights, data position and random state, but not the optimizer.** It must finish within Windows' ~5 seconds; on resume the optimizer comes from the last full checkpoint.

## Export
- **`brains/<name>.brain.zip` is made from the newest weights when you stop (C, hours limit, crash), and from the best validation weights when training finishes.** After C you get what you just trained; a finished brain gets its best version.
- **Zip compression is Deflate at level 9.** LZMA (the strongest in the standard library) was used first, but on a real brain it was only 0.5% smaller (1,379,414 vs 1,386,015 bytes), because trained weights look random. Deflate can be opened everywhere in this program, including the phone app (Java has no LZMA) and Windows Explorer. Older LZMA zips still open on the PC; `/export` rewrites one as Deflate.
- **int4 values use -7..7 with a float16 scale per 32 values.** Symmetric and simple, about 4.5 bits per weight.
- **The tied output layer is stored once** (it is the embedding).
- **The quality check compares full-precision and zip loss on the same 32 validation windows, both in float32.** Measures only the compression effect.

## Teach
- **Learning rate is 30% of the size's pre-training peak; at least 3 and at most 30 passes, aiming for about 150 steps; 10% of pairs (when there are 10 or more) are kept aside for validation.** Small Q&A files need several passes to learn the format.
- **The base weights come from the full-precision checkpoint when it still exists, otherwise from the zip.**
- **The new brain is named `<name>-chat` (then `-chat-2`, ...).** Never overwrites anything.

## Screen and keys
- **The live panel is drawn from the training loop itself, at most every 0.25 s, and waits 100 times as long as the last drawing took.** That caps drawing at about 1% of the time by construction.
- **During training you can also type `/stop`, `/exit`, `/pause`, `/save` or `/sample` and press Enter.** Makes `/stop` and `/exit` meaningful while training.
- **Linux uses `tty.setcbreak`**, which keeps Ctrl+C working as a signal while single keys arrive without Enter.

## Start scripts
- **PyTorch is pinned to 2.16.0 and the CUDA build is picked from the driver: cu135 (driver for CUDA 13.5+), cu134, or cu132 (CUDA 13.0+).** These are the builds listed for 2.16 on pytorch.org and download.pytorch.org (checked 2026-12-19); older drivers and GPUs older than compute capability 7.5 get the CPU build with a message.
- **If the PyTorch download index fails, the scripts fall back to the normal PyPI package.** Better a working (maybe CPU-only) install than a dead start; the start screen then says if the GPU is not used.
- **`numpy` is pinned to 2.4.6, not 2.5.x.** 2.5 dropped Python 3.11 wheels, and the spec requires 3.11 to work.
- **The scripts note a finished install in `.venv/mybrain-installed.txt` (a copy of `requirements.txt`).** Later starts skip straight to `brain.py`, and reinstall only when the requirements change.
- **`MyBrain.exe` is a small C starter, not a frozen Python program.** A one-file exe with PyTorch inside would be several GB and unpack itself on every start; the starter runs `START.bat setup` when needed and then `.venv\Scripts\python.exe brain.py` directly, which also avoids cmd's "Terminate batch job (Y/N)?" after Ctrl+C.
- **On Windows, a missing Python is installed with `winget` (Python 3.13, per-user) only after asking Y/N.** Saves a manual download; 3.13 has PyTorch 2.16 wheels.

## Screen numbers
- **"running" on the training panel is wall-clock time of the run without pauses, summed over all sessions.** Compute-only time looked too low compared to the clock.
- **"Words learned" is shown against the planned total (text words x planned passes).** "5.9M / 2.0M" in pass 3 looked like a bug.

## Teachers (/chatdata), added later on request
- **The user asked to use Qwen and DeepSeek to train the brain while keeping it "from scratch".** That is distillation: the teachers write conversations, the brain starts random and only reads their text. Their weights are never used by the brain.
- **`transformers` (5.27.1) was added, with the user's go-ahead, only to run the teachers.** The brain itself still uses no library model code. `peft` and `accelerate` were tried and are not needed.
- **Teachers:** Qwen3 0.6B/1.7B/4B/8B (Apache 2.0) and DeepSeek-R1-Distill Qwen-1.5B / Llama-8B (MIT; the 8B is built on Llama 3.1). None needs a login. Llama itself needs Meta's approval, so it is not in the list (any model name still works with `teacher=`).
- **Teacher size is picked from graphics memory:** 16-bit weights x 1.2 + 1.5 GB for the batch must fit. On a processor only teachers up to about 2 billion parameters are used, because bigger ones write only a few word-pieces per second.
- **On a processor `auto` uses Qwen only; on a graphics card Qwen writes 3 of every 4 conversations and DeepSeek 1.** In a real test DeepSeek-R1 1.5B had not finished thinking after 500 word-pieces for any of 4 simple questions, so it is slow, and its everyday answers are weaker than Qwen's.
- **Qwen runs with thinking switched off** (`enable_thinking=False`), and DeepSeek's thinking part is cut off; only final answers are saved.
- **Everything is written by the teacher itself:** questions from random topic x person x style seeds, answers as "MyBrain" with a short, plain-English instruction, and a follow-up turn for 40%. No other AI's text is used.
- **Filters:** unfinished answers, over 200 words, not English, mentioning another AI's name (so the brain does not learn to call itself Qwen), and repeated questions are dropped. Markdown marks are removed. If 20 batches in a row give nothing usable, it stops and says so.
- **Conversations keep the chat markers in training text** (`<|user|>`, `<|brain|>`, `<|end|>`), so pre-training already learns the `/chat` format. Each message is cleaned on its own, so text inside a message still cannot fake a marker.
- **After `/train` finishes, it teaches the brain with the conversations automatically** (only if `data/conversations/` has some), with only the brain's answers in the loss.
- **Model download:** into `cache/teachers/`. If Hugging Face's fast download method fails (some networks block its servers), the regular one is used automatically.
- **`/update` was added** so new versions reach you without reinstalling. It never touches data/, runs/, brains/, logs/, cache/, .venv/ or settings.json, and refuses odd file names in the download.

## The xl size (about 1 billion parameters), added later on request
- **xl = width 2,048, 19 layers, 16 heads (head size 128), vocabulary 32,768, context 2,048: 1,028,470,784 parameters.** The user asked for 1 billion and plans to rent an RTX 5090 (32 GB). 19 layers is the depth that reaches 1 billion with this width.
- **It fits only on 32 GB cards:** 16 bytes per parameter for weights, gradients and AdamW (15.3 GB) plus about 4.3 GB per 2,048-token sequence in bf16; `auto` checks room for 2 sequences. It never fits on 24 GB or on a processor, and `auto` only picks it for about 1 billion tokens of text or more (it must have no more parameters than tokens).
- **Peak learning rate 3e-4** (lower for bigger models, like the spec's series), total batch at most 262,144 tokens like large, so a step takes seconds, not minutes. Not tuned: no 32 GB card was available.
- **xl uses the educational web text** (fineweb-edu sample-10BT, about 10 billion tokens), like medium and large.
- **C stops in the middle of a step.** A step of a big brain has many micro-batches. C now undoes the half-done step (data position and random state go back) instead of finishing it, so it reacts within one micro-batch, and resuming still gives exactly the same losses (tested with dropout on).
- **Autosave spaces itself out:** it waits at least 50 times as long as the last save took (and at least the setting, 5 minutes). A full xl save is about 16 GB; saving every 5 minutes would slow training and write several terabytes a day to the SSD.
- **Untested on real hardware:** no 32 GB card here. A 1-layer slice of xl ran forward and backward on the CPU; the memory numbers are the program's own estimates.
