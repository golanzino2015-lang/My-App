# MyBrain for Android

Train your own small AI (a "brain") from zero on your phone, then chat with it.
It starts random and learns only from text: your own files and, if needed, simple public
stories (TinyStories) that it downloads. No AI service and no ready-made model is used.

## Install

1. On your phone, open
   **https://github.com/golanzino2015-lang/My-App/raw/claude/friendly-thompson-qiwod4/MyBrainPhone/MyBrain.apk**
2. Tap the downloaded `MyBrain.apk`. If Android asks, allow your browser to "Install unknown apps".
3. Open **MyBrain**. Allow notifications, so you can see and stop training from the notification.

Needs Android 8.0 or newer. The app is about 140 KB; training data and brains are stored inside it.

## Use

| Button | What it does |
|---|---|
| **Train a brain** | Start training (size, words, hours and name are optional). Continue an unfinished one. |
| **Chat** / **Write** | Talk with the loaded brain, or let it continue a text you start. |
| **Teach** | Train a brain on question and answer pairs; saved as a new brain `<name>-chat`. |
| **My brains** | Load, info, save a copy, import, export again with 8 or 4 bit, delete, clean up space. |
| **Settings** | Temperature, top-p, repetition penalty, length, autosave, passes, bits, cores, seed. Speed test. Error log. |
| **Help** | Explanations of everything. |

While training: **Stop and save** (twice within 2 seconds = fast stop: save only, the brain file is made
the next time you open the app), **Pause**, **Save now**, **Sample**. The same buttons are in the notification.

In chat, type `/reset`, `/temp 0.7` or `/menu`.

## How long it takes

Training runs on the phone's processor, which is much slower than a PC with a graphics card.
Use **Settings → Run the speed test** to measure your phone. On the 4-core cloud test computer
used to build this app (not a phone), the speed test measured:

| Size | Parameters | Speed | 5 million words, 3 passes (estimate) |
|---|---|---|---|
| tiny | 1,377,408 | 4,157 tokens/s | about 1 h 18 min |
| small | 10,244,160 | 782 tokens/s | about 6 h 56 min |

Phones are usually slower than that computer; expect several hours for tiny with 5 million words.
Keep the phone charging. Android may still stop the app on some phones that save battery aggressively;
then you lose at most the time since the last save (every 5 minutes), and Continue goes on from there.

## Brain files

Brains are `.brain.zip` files in the same format as MyBrain on the PC, and they work in both directions:
a phone brain opens on the PC (copy it into the PC's `brains` folder), and a PC brain can be imported
here. Brains from an older PC version (LZMA zips) need `/export` on the PC first.

## For developers

- `engine/`: the whole AI in plain Java (no Android, no libraries): transformer, hand-written backward
  pass, AdamW, tokenizer, data, checkpoints, export. Tests: `./gradlew :engine:test`.
- `app/`: the Android screens and the background training service.
- Build: `./gradlew :app:assembleRelease` (needs the Android SDK). GitHub Actions builds it on every push.
