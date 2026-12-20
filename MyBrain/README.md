# MyBrain

Your own small AI, trained from zero on your own PC.

MyBrain builds a small language model (a "brain") that starts completely random and learns
only from the text you give it, or from a free public dataset it downloads. No ready-made AI
is used anywhere: the model, the training, the tokenizer and the file format are all part of
this program.


## Phone version

There is also an Android app that trains and chats on the phone: see `../MyBrainPhone/README.md`.
Brain files move between the phone and the PC in both directions.

## Starting

- **Windows 10/11:** double-click `MyBrain.exe` (or `START.bat`, which does the same).
  Keep it inside the `MyBrain` folder. If Windows says "Windows protected your PC", click
  **More info**, then **Run anyway** (the exe is not signed with a paid certificate).
- **Linux:** run `./start.sh` in a terminal.

The first start takes a few minutes: it finds Python 3.11 or newer, creates a `.venv` folder,
installs PyTorch (the GPU version if you have an NVIDIA graphics card, otherwise the CPU
version) and the other packages. Later starts go straight to the menu.

Python 3.11 or newer is needed. On Windows, if it is missing, MyBrain asks whether to install
Python 3.13 for you (with `winget`, which comes with Windows 11). You can also get it yourself
from https://www.python.org/downloads/ and tick "Add python.exe to PATH" during setup. About
5 GB of free disk space is needed for the program, plus space for text and checkpoints
(MyBrain tells you how much before it starts).

`MyBrain.exe` is a small starter (about 65 KB). It does not contain Python or the brain: it
runs the same setup as `START.bat` the first time, then starts the program in its window.
You can also download only `MyBrain.exe`, put it in an empty folder and open it: it offers to
download MyBrain (about 1 MB from GitHub) into a `MyBrain` folder next to it. Its
source is in `tools/launcher/`, and `tools/launcher/build.sh` rebuilds it.

When it starts you see something like:

```
MYBRAIN
GPU: NVIDIA GeForce RTX 3060, 11.1/12.0 GB free
Loaded brain: none
Unfinished training: none

Type /train to start, /help for all commands.
>
```

## Training your first brain

Type `/train` and press Enter. MyBrain then does everything by itself:

1. checks your PC (graphics card, memory, disk space),
2. gets the text: first your own files from the `data` folder, then (if that is not enough)
   a free public dataset, until it has 50 million words,
3. makes its own tokenizer (the list of word pieces it knows) from that text,
4. picks the brain size that suits your PC and your text,
5. measures how fast your PC trains and tells you how long it will take,
6. trains, with a live screen that shows the progress.

Want something quick to try? `/train size=tiny words=2m` trains a tiny brain on 2 million
words. In our test on a 4-thread cloud CPU it trained for about 7 minutes (3 passes);
a GPU is much faster.

### Your own text

Put `.txt`, `.md` or `.jsonl` files into the `data` folder before `/train`. Any common text
encoding works. For `.jsonl`, MyBrain reads the `text` field of each line. Duplicate texts are
removed, and 1% of the text is kept aside to check how well the brain is learning (it is never
trained on).

## Keys while training

Just press the key, no Enter needed. Upper and lower case both work.

| Key | What it does |
|---|---|
| **C** | Stop: finish this step, save, make the zip, go back to the menu |
| **C twice quickly** | Fast stop: save only; the zip is made the next time MyBrain starts |
| **P** | Pause and continue (the GPU rests while paused) |
| **S** | Save a checkpoint now and keep training |
| **T** | Write a short sample text now |
| **H** | Show or hide the key help |

Ctrl+C works like C. You can also type `/stop` and press Enter.

Type `/train` again later and it continues exactly where it stopped.

**Closing the window:** MyBrain makes a quick save and finishes the zip at the next start.
If the PC loses power, or the program is killed by force, you lose at most the training done
since the last save. MyBrain saves automatically every 5 minutes (change it with
`/settings autosave_minutes=2`), and also whenever the brain reaches a new best result.

## Commands

| Command | What it does |
|---|---|
| `/train` | Train automatically. Continues an unfinished training if there is one. |
| `/train new` | Start a new brain (old ones are kept). |
| `/train size=large words=50m hours=3 name=bob` | Same with options, in any order. Sizes: `auto`, `tiny`, `small`, `medium`, `large`. Words: `50m`, `2000000`, `1.5b`. `hours=3` stops after 3 hours and makes the zip. |
| `/stop` | Same as pressing C. |
| `/chat` | Talk to the loaded brain. In chat: `/reset`, `/menu`, `/temp 0.7`. |
| `/write <text>` | Continue a text once, for example `/write Once upon a time`. |
| `/teach <file>` | Teach the loaded brain to answer questions (see below). |
| `/brains` | List your brains. |
| `/load <name or number>` | Load a brain from the list. |
| `/info` | Everything about the loaded brain. |
| `/data` | Where the text came from, word counts, duplicates removed. |
| `/bench` | Measure the training speed of every size on this PC. |
| `/settings` | Show settings; `/settings temperature=0.7` changes one. |
| `/export bits=4` | Make the zip of the loaded brain again with other compression. |
| `/delete <name>` | Delete a brain and its checkpoints (asks you to type the name). |
| `/clean` | Free disk space from old checkpoints and downloaded text (asks first). |
| `/help` | List commands; `/help train` explains one with examples. |
| `/exit` | Close MyBrain. |

Typing text without a `/` sends it to the loaded brain as a chat message.

## Teaching it to answer

A brain trained with `/train` has only read stories or web pages. It **continues** text; it
does not really answer questions. To teach it the back-and-forth of a conversation:

```
/teach examples/teach_example.jsonl
```

The file has one question and answer per line:

```
{"user": "What color is the sky?", "brain": "The sky is blue on a sunny day."}
```

or, as a `.txt` file:

```
User: What color is the sky?
Brain: The sky is blue on a sunny day.
```

The result is a new brain called `<name>-chat`; the original stays unchanged. Only the
answers are learned, not the questions. More and better examples give better results; the 50
examples included mostly teach it the format of a conversation.

## The brain zip

Every brain is saved as `brains/<name>.brain.zip`. It holds the compressed weights, the
tokenizer, the settings of the model and statistics. Sizes, honestly:

- `bits=8` (default): about 1 byte per parameter. Almost no loss in quality.
- `bits=4`: a little over half a byte per parameter. Usually a small loss in quality; MyBrain
  measures it and tells you if 8 bit is better.

Zipping saves only a little more, because trained weights look like random numbers.

## How smart will it be?

Be realistic: these brains are tiny compared to famous chatbots (which have thousands of times
more parameters and were trained on thousands of times more text).

- **tiny / small** trained on simple stories: writes short children's-story-like text with
  mostly correct grammar. It often mixes up names and loses the thread after a few sentences.
- **medium / large** trained on educational web text: writes fluent-looking sentences about
  many topics, but facts are often wrong and it does not reason.
- After `/teach`, it answers in the right style, but its answers are only as good as its small
  knowledge.

It is a real language model that you trained yourself, which is the fun part.

## Common problems

| Problem | Fix |
|---|---|
| "Python 3.11 or newer was not found" | Install Python from https://www.python.org/downloads/ and tick "Add python.exe to PATH". |
| It says CPU only, but I have an NVIDIA card | Update the NVIDIA driver, delete the `.venv` folder, and start again. |
| "Not enough disk space" | Free up space, use fewer words (`words=10m`), or `/clean` old files. |
| "Out of memory: batch halved" | Normal: MyBrain lowered the batch by itself and continues. |
| Training is very slow | You are probably on the CPU. Use `size=tiny` or `size=small`, or `/bench` to see the speeds. |
| No internet | MyBrain uses only your own files if they have at least 100,000 words. |
| The brain repeats itself or writes nonsense | Train longer, use more text, or lower the temperature: `/settings temperature=0.6`. |
| Something went wrong | The full details are in `logs/error.log`. |
| I want to start fresh | `/train new`, or delete the `runs` and `brains` folders. |

## Running the tests

```
.venv/bin/python -m pytest tests          (Linux)
.venv\Scripts\python -m pytest tests      (Windows)
```

## Files

- `brain.py`: starts the program. `mybrain/`: the program itself.
- `data/`: your own text. `runs/`: training work and checkpoints. `brains/`: finished brain zips.
- `logs/error.log`: details of problems. `DATA_SOURCES.md`: where the text came from and its license.
- `DECISIONS.md`: the choices made while building MyBrain, and why.
- `ACCEPTANCE.md`: real results of the acceptance checks (speeds, losses, sizes).
