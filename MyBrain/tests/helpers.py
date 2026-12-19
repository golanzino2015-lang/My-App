"""Synthetic text for tests: simple template stories with real structure to learn."""
import random

NAMES = ["Tom", "Lily", "Max", "Anna", "Ben", "Sara", "Leo", "Mia", "Sam", "Zoe"]
ANIMALS = ["cat", "dog", "fox", "bird", "frog", "bear", "duck", "fish"]
PLACES = ["park", "forest", "garden", "river", "house", "school", "beach", "hill"]
THINGS = ["ball", "kite", "hat", "box", "cake", "book", "toy", "apple"]
FEELINGS = ["happy", "sad", "tired", "excited", "scared", "proud"]


def story(rng: random.Random) -> str:
    n, a, p, t, f = (rng.choice(NAMES), rng.choice(ANIMALS), rng.choice(PLACES), rng.choice(THINGS),
                     rng.choice(FEELINGS))
    parts = [
        f"Once upon a time, there was a {a} named {n}.",
        f"{n} liked to play in the {p}.",
        f"One day, {n} found a big {t} in the {p}.",
        f"{n} was very {f}.",
        f"{n} took the {t} home and showed it to mom.",
        f"Mom said, \"What a nice {t}!\"",
        f"From that day on, {n} played with the {t} every day.",
        "The end.",
    ]
    k = rng.randint(4, len(parts))
    return " ".join(parts[:k])


def make_stories(n_docs: int, seed: int = 0) -> list:
    rng = random.Random(seed)
    return [story(rng) + f" ({i})" for i in range(n_docs)]


def write_corpus(folder, n_docs: int, seed: int = 0, name: str = "stories.txt") -> int:
    """Write stories separated by blank lines. Returns the number of words."""
    docs = make_stories(n_docs, seed)
    folder.mkdir(parents=True, exist_ok=True)
    (folder / name).write_text("\n\n".join(docs), encoding="utf-8")
    return sum(len(d.split()) for d in docs)
