"""MyBrain: start the program. Run this with Python 3.11 or newer (START.bat / start.sh do it)."""
import sys

if sys.version_info < (3, 11):
    print("MyBrain needs Python 3.11 or newer; you have "
          f"{sys.version_info.major}.{sys.version_info.minor}. Get it from https://www.python.org/downloads/")
    sys.exit(1)

try:
    import numpy  # noqa: F401
    import psutil  # noqa: F401
    import rich  # noqa: F401
    import tokenizers  # noqa: F401
    import torch  # noqa: F401
except ImportError as exc:
    print(f"A required package is missing ({exc.name}); delete the .venv folder and start MyBrain again (MyBrain.exe or START.bat on Windows, start.sh on Linux) to reinstall it.")
    sys.exit(1)

from mybrain.app import main

if __name__ == "__main__":
    sys.exit(main())
