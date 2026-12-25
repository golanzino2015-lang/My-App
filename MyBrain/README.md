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
| `/train size=large words=50m hours=3 name=bob` | Same with options, in any order. Sizes: `auto`, `tiny`, `small`, `medium`, `large`, `xl` (1 billion, see below). Words: `50m`, `2000000`, `1.5b`. `hours=3` stops after 3 hours and makes the zip. |
| `/stop` | Same as pressing C. |
| `/chat` | Talk to the loaded brain. In chat: `/reset`, `/menu`, `/temp 0.7`. |
| `/write <text>` | Continue a text once, for example `/write Once upon a time`. |
| `/chatdata` | Let Qwen and DeepSeek write conversations for your brain to learn from (see below). Options: `teacher=auto`, `conversations=10000`, `hours=3`. |
| `/teach <file>` | Teach the loaded brain to answer questions (see below). A folder works too, like `/teach data/conversations`. |
| `/brains` | List your brains. |
| `/load <name or number>` | Load a brain from the list. |
| `/info` | Everything about the loaded brain. |
| `/data` | Where the text came from, word counts, duplicates removed. |
| `/bench` | Measure the training speed of every size on this PC. |
| `/settings` | Show settings; `/settings temperature=0.7` changes one. |
| `/export bits=4` | Make the zip of the loaded brain again with other compression. |
| `/delete <name>` | Delete a brain and its checkpoints (asks you to type the name). |
| `/clean` | Free disk space from old checkpoints and downloaded text (asks first). |
| `/update` | Get the newest version of MyBrain. Your brains, text and settings are kept. |
| `/help` | List commands; `/help train` explains one with examples. |
| `/exit` | Close MyBrain. |

Typing text without a `/` sends it to the loaded brain as a chat message.

## Teachers: Qwen and DeepSeek help your brain learn to talk

Your brain still starts from zero. But it can learn from **teachers**: bigger open models
(Qwen by Alibaba, Apache 2.0 license; DeepSeek-R1, MIT license) that run on your own PC and write
conversations for it. Your brain never gets their weights; it only reads what they write. This is
called distillation, and it is how small models learn to talk well.

1. `/chatdata` downloads the teacher once (into `cache/teachers/`) and lets it write
   conversations into `data/conversations/`: questions on many topics in many styles, short
   friendly answers as "MyBrain", and some follow-up questions. Bad answers are thrown away
   (unfinished, too long, mentioning another AI's name, not English, duplicates).
2. `/train new` learns from them together with your other text, with the same chat markers that
   `/chat` uses, and at the end teaches the brain to talk with them automatically (a new brain
   `<name>-chat`, where only the answers are learned).
3. `/chat` to talk to it.

Press C any time: every finished batch of conversations is already saved, and `/chatdata`
continues from there. More conversations help: run it overnight. Disk space is not the limit
(10,000 conversations are only about 10 MB); the teacher's speed is.

**Which teacher?** `teacher=auto` picks the biggest Qwen that fits your graphics card, and on a
graphics card also the biggest DeepSeek (Qwen writes 3 of every 4 conversations: DeepSeek
"thinks" a long time before each answer).

| Your NVIDIA card | Qwen teacher | DeepSeek teacher | Download |
|---|---|---|---|
| none (processor) | Qwen3 0.6B | (not used: too slow) | 1.4 GB |
| 8 GB | Qwen3 1.7B | DeepSeek-R1 1.5B | 4 + 3.5 GB |
| 12 to 16 GB | Qwen3 4B | DeepSeek-R1 1.5B | 8 + 3.5 GB |
| 24 GB and more | Qwen3 8B | DeepSeek-R1 8B (Llama-based) | 16 + 16 GB |

Bigger teachers write much better answers: the smallest one makes clear mistakes (in our test it
said the sky is blue because of nitrogen). You can choose yourself, for example
`/chatdata teacher=qwen-4b`, `teacher=deepseek`, or any Hugging Face model name.

How fast: on a 4-core processor (no graphics card) the smallest teacher wrote about 11 word-pieces
per second, so a few hundred conversations per hour at best. A graphics card is many times faster.

## A 1-billion-parameter brain (xl) on a rented RTX 5090

`size=xl` is a brain of **1,028,470,784 parameters** (width 2,048, 19 layers, 16 heads, a
32,768-token vocabulary, 2,048 tokens of context). Training it needs an NVIDIA card with
**32 GB** of graphics memory, like an RTX 5090: about 15.3 GB for the brain and its learning
state plus about 4.3 GB per sequence in a batch. It does not fit on 24 GB cards or on a processor.

You can rent such a computer by the hour. Rented GPU computers usually run Linux; MyBrain works
there with `start.sh` in a terminal.

1. Rent a machine with an **RTX 5090**, Ubuntu, a recent NVIDIA driver and at least **150 GB of
   disk** (1 billion words of text and tokens, checkpoints of about 16 GB each, and the teachers).
2. In its terminal, start `tmux` first, so training goes on if your connection drops
   (`tmux attach` brings it back). Then:
   ```
   wget https://github.com/golanzino2015-lang/My-App/archive/refs/heads/claude/friendly-thompson-qiwod4.zip
   unzip friendly-thompson-qiwod4.zip && cd My-App-claude-friendly-thompson-qiwod4/MyBrain   # if unzip is missing: sudo apt install unzip
   ./start.sh
   ```
3. `/bench` measures the real speed of every size on that card.
4. `/chatdata hours=8` lets the biggest teachers (Qwen3 8B and DeepSeek-R1 8B fit there) write
   conversations.
5. `/train new size=xl words=1b name=big` downloads about 1 billion words of educational web text,
   trains, and then learns to talk from the conversations. MyBrain warns once that this takes more
   than a day; that is expected.
6. Copy `brains/big-chat.brain.zip` (about 1 GB at 8 bit) to your own PC, into MyBrain's `brains`
   folder, then `/load big-chat` and `/chat`. It runs on your PC's processor; 32 GB of RAM is
   plenty (it needs about 4 GB), but it answers only a few words per second (estimate).

Time and cost: a step of an xl brain takes several seconds, and 1 billion words take roughly 1 to 3
days on an RTX 5090 (estimate: `/bench` on the machine gives the real number). You pay the rental
for that time, so check the price per hour first. Press C any time: it stops within a moment (in the
middle of a step if needed), saves, and `/train` continues later exactly where it stopped. Because a
full save of an xl brain is about 16 GB, autosave waits 50 times as long as one save takes (at least
5 minutes), so saving costs about 2% of the time.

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
- With many teacher conversations (`/chatdata`), it learns to chat much better: friendly, on-topic
  answers in good English. It still knows far less than its teachers and makes up facts; a brain
  of 34 to 98 million parameters cannot hold what a model of billions holds.

It is a real language model that you trained yourself, which is the fun part.

## Common problems

- **The teacher download is very slow or stops ("downloaded a large amount without being logged
  in").** Hugging Face limits downloads without an account. Make a free account on
  huggingface.co, create a token (Settings, Access Tokens), and in the MyBrain folder run
  `.venv\Scripts\hf auth login` (Windows) or `.venv/bin/hf auth login` (Linux), then `/chatdata`
  again. It continues the download where it stopped.
- **The teacher does not fit ("does not fit in the memory").** Choose a smaller one, for example
  `/chatdata teacher=qwen-1.7b`, and close other programs that use the graphics card.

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
