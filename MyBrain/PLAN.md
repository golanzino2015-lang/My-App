# MyBrain build plan

Goal: a console program (`START.bat` / `start.sh` -> `brain.py`) that trains a small
transformer language model from random weights on the user's PC, and lets the user
stop, continue, export, chat with and fine-tune it.

## Order of work

1. **Model** (`model.py`): decoder-only transformer, RMSNorm, rotary positions, SDPA
   attention, SwiGLU, tied embeddings, KV cache. Tests: causality, KV cache equality,
   memorizing one batch.
2. **Data and tokenizer** (`data.py`, `tokenizer.py`): own files first (encoding
   detection), then streamed public dataset, cleaning, exact dedup, seeded 1% validation
   split, our own byte-level BPE, uint16 memory-mapped token files. Every step resumable.
3. **Trainer and checkpoints** (`trainer.py`, `checkpoint.py`): AdamW, warm-up + cosine,
   clipping, accumulation, mixed precision, OOM halving, NaN rollback, atomic
   latest/previous/best checkpoints, exact resume.
4. **Keys and screen** (`keys.py`, `screen.py`, `shutdown.py`): one key-reader thread
   that only sets flags, rich live panel at most 4 updates per second, Ctrl+C / SIGTERM /
   Windows console close handling with a fast emergency save.
5. **Export** (`quantize.py`, `export.py`): int8 per row and int4 groups of 32,
   `weights.bin` with an index, checksums, safe loading, verification in a fresh process.
6. **Menu and commands** (`app.py`, `commands.py`, `pipeline.py`): all commands from the
   spec, typo suggestions, number formats, settings.
7. **Chat and writing** (`generate.py`): temperature, top-p, repetition penalty,
   streaming output, conversation memory.
8. **Teach** (`teach.py`): question/answer fine-tuning with loss only on answers.
9. **Start scripts**, `requirements.txt`, `README.md`.
10. Acceptance checks from section 15, run for real, with results in the final report.

After each part: run tests, run the part for real, fix, commit.
