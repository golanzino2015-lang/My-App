# Decisions for the phone app

- **Pure Java engine instead of PyTorch.** PyTorch has no ready Android training build, and the rules
  ask for no other ML libraries, so the model, backward pass, AdamW, tokenizer and export are written in
  Java. It was checked against the PC's PyTorch model in float64: loss difference 4e-8, largest gradient
  difference 4e-7 (relative), including batches of more than 256 rows.
- **Tokenizer** is a Java copy of the PC's byte-level BPE. On 200 test documents (emoji, Japanese, Greek,
  Cyrillic, odd whitespace) it gave the same ids as the Hugging Face `tokenizers` library, and the same
  tokenizer.json format, so brains move between phone and PC.
- **Speed.** The matrix code first ran at about 1,100 tokens/s (tiny). Writing every product as
  "row += number x row" in small separate methods, which the Java compiler turns into vector code,
  and the same for attention, raised it to 4,157 tokens/s with identical results. Measured on the
  cloud CPU; Android's compiler is different and was not measured.
- **Sizes on the phone are tiny and small only.** medium (34M) and large (98M) would take days or weeks
  on a phone processor and more memory than Android gives an app.
- **Default words: 5 million** (the PC uses 50 million), for the same reason.
- **Text source:** TinyStories (`roneneldan/TinyStories`, CDLA-Sharing-1.0), read as the raw text file
  and stopped as soon as enough words were read, with resume. The license is checked from the dataset
  page before use and written to DATA_SOURCES.md in the run folder.
- **Zips use Deflate**, the only strong method Java reads; the PC was switched to Deflate too (LZMA was
  only 0.5% smaller on a real brain).
- **No AndroidX, screens built in code.** Fewer downloads and a 140 KB app; nothing needed them.
- **Background training** runs in a foreground service with a notification and a partial wake lock, so it
  goes on with the screen off. Android can still kill apps on some phones; checkpoints every 5 minutes limit
  the loss.
- **Fixed, public signing key** (`app/mybrain.jks`, password in build.gradle). It only proves that a new APK
  is the same app as the old one, so updates install over each other from any build. It is not a secret.
- **minSdk 26 (Android 8.0)**: needed for notification channels and Java 8 library classes; the engine is
  compiled with `--release 8` so it uses nothing newer.
- **Test hooks:** `Trainer.afterStepForTests` and `beforeStepForTests` let the tests stop at an exact step
  and simulate out-of-memory. They are null in the app.
