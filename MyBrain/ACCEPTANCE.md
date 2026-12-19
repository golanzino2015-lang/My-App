# Acceptance checks: real results

Measured on 2026-12-19 in a Linux cloud container: no GPU, 4 CPU threads, 15.7 GB RAM,
Python 3.13 (tests also on 3.11 and 3.12), PyTorch 2.16.0 CPU build. The program was driven
through a real pseudo-terminal (keys sent as single bytes, like a keyboard). Nothing was run
on Windows or on an NVIDIA GPU.

## 1. Tests
`pytest`: 44 passed in about 25 s (Python 3.11: 26.5 s, 3.12: 24 s, 3.13: 24.5 s).

## 2. Start script from zero
Fresh clone, no `.venv`: `./start.sh` found Python, created `.venv`, saw no NVIDIA GPU,
installed PyTorch 2.16.0 from the official CPU index and the pinned packages, and opened the
menu. Second start: 1.2 s straight to the menu. `START.bat` could not be run (no Windows here).

## 3. `/train size=tiny words=2m`
2,000,066 words of TinyStories downloaded in 5.2 s; 2,587,714 training tokens (1.31 per word);
1,377,408 parameters; measured 23,336 tokens/s; 1,893 steps for 3 passes. Trained about
7 minutes in total.

| | step | validation loss |
|---|---|---|
| start | 12 | 7.884 |
| middle | 960 | 3.049 |
| end | 1,893 | 2.816 |

## 4. Pressing C
At step 1,572: `Stopping after this step...`, `Checkpoint saved (step 1,572)`, zip made and
checked (loss 2.817 -> 2.817), back at the menu **2.5 s** after the key press.

## 5. `/train` again
`[6/6] Continuing training from step 1,572 of 1,893.` It then finished all 3 passes.

## 6. kill -9 during training
Autosave set to 1 minute, a second brain trained, killed with SIGKILL 150 s in (screen showed
step 646, last save 2 s before). Restart printed:
`The last session of killtest ended before its zip was made, so it was made now from step 648`
and `/train` continued from step 648. Nothing was lost beyond the last save.

## 7. Zip in a new process
New program start, `/load brain-1`, `/write Once upon a time`:
> Once upon a time, there was a little girl named Lily. She loved to play with her toys and
> write something new in her room. One day, she went on an adventure in her backyard when she
> saw a big tree with a gentle noise on the ground. She picked it up and put it down. ...

## 8. `/teach examples/teach_example.jsonl`
50 pairs read, 45 to learn, 5 kept aside. Held-out loss 5.04 -> 3.37 (best at step 9; then it
started to memorise, so the best version was kept). Saved as `brain-1-chat`, `brain-1`
unchanged. `/chat` works, but the answers are mostly off-topic:
> You: What is your name?
> brain-1-chat: I like my new friend. He is a big box in his bed.

## 9. Sizes and quality (tiny brain, brain-1)

| | size | validation loss | change |
|---|---|---|---|
| parameters | 1,377,408 | | |
| full-precision weights | 5.3 MB | 2.781 | |
| checkpoint (`latest.pt`, with optimizer) | 16.6 MB | | |
| 8-bit zip | 1.3 MB | 2.781 | +0.01% |
| 4-bit zip | 0.7 MB | 2.808 | +0.99% |

(The zip check uses 32 fixed validation windows, so its loss differs slightly from the
training screen's number.)

## 10. `/bench` (CPU, 4 threads, fp32)

| size | parameters | batch | tokens/s | 50M words, 1 pass (estimate) | 3 passes (estimate) |
|---|---|---|---|---|---|
| tiny | 1,377,408 | 32 | 22,101 | 00:49:17 | 02:27:52 |
| small | 10,244,160 | 16 | 4,737 | 03:49:57 | 11:29:51 |
| medium | 34,087,424 | 16 | 1,437 | 12:37:53 | 1 day 13:53:40 |
| large | 97,536,768 | 8 | 624 | 1 day 05:04:22 | 3 days 15:13:05 |

Times use the measured 1.31 tokens per word. On an NVIDIA GPU, run `/bench` yourself: it
measures that PC.

## Key tests to do by hand
Keys were tested through a pseudo-terminal on Linux. Please try these on your PC:
C once, C twice quickly, P (check the GPU is idle in Task Manager), S, T, H, Ctrl+C during
training, Ctrl+C during a `/chat` answer (and a second one), and closing the window during
training on Windows (the next start should say it made the missing zip).
