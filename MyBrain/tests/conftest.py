import os
import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))
os.environ.setdefault("TOKENIZERS_PARALLELISM", "false")


@pytest.fixture
def home(tmp_path, monkeypatch):
    """A clean, empty MyBrain folder for one test."""
    monkeypatch.setenv("MYBRAIN_HOME", str(tmp_path))
    from mybrain.common import Paths
    Paths().ensure()
    return tmp_path
