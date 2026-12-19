#!/usr/bin/env bash
# MyBrain start script for Linux. The first start sets everything up; later starts go
# straight to the program.
cd "$(dirname "$0")" || exit 1
TORCH_VERSION="2.16.0"
VENV=".venv"
VPY="$VENV/bin/python"
MARKER="$VENV/mybrain-installed.txt"

fail() {
    echo
    echo "$1"
    echo "Press Enter to close this window."
    read -r _
    exit 1
}

if [ -x "$VPY" ] && [ -f "$MARKER" ] && cmp -s requirements.txt "$MARKER"; then
    "$VPY" brain.py
    code=$?
    [ $code -ne 0 ] && { echo "MyBrain ended with an error (code $code). Press Enter to close."; read -r _; }
    exit $code
fi

# 1. Find Python 3.11 or newer.
PY=""
for cand in python3.13 python3.12 python3.11 python3.14 python3 python; do
    if command -v "$cand" >/dev/null 2>&1 && \
       "$cand" -c "import sys; sys.exit(0 if sys.version_info >= (3, 11) else 1)" >/dev/null 2>&1; then
        PY="$cand"
        break
    fi
done
if [ -z "$PY" ]; then
    fail "Python 3.11 or newer was not found. Install it with your package manager (for example: sudo apt install python3.12 python3.12-venv) or from https://www.python.org/downloads/ and run start.sh again."
fi
echo "Using $("$PY" --version)"

# 2. Create .venv the first time.
if [ ! -x "$VPY" ]; then
    echo "Creating the .venv folder ..."
    "$PY" -m venv "$VENV" || fail "Could not create the .venv folder. On Ubuntu/Debian install the venv module (for example: sudo apt install python3-venv) and run start.sh again."
fi
"$VPY" -m pip install --upgrade pip >/dev/null 2>&1

# 3. PyTorch: the GPU build that matches the NVIDIA driver, or the CPU build.
CHOICE="$("$VPY" tools/torch_choice.py)"
URL="${CHOICE%%|*}"
echo "${CHOICE#*|}"
echo "Installing PyTorch $TORCH_VERSION (this can take a few minutes) ..."
if ! "$VPY" -m pip install "torch==$TORCH_VERSION" --index-url "$URL"; then
    echo "The PyTorch download server did not work; trying the normal package index instead ..."
    "$VPY" -m pip install "torch==$TORCH_VERSION" || fail "Could not install PyTorch. Check your internet connection and run start.sh again."
fi

# 4. The other packages, with fixed versions.
echo "Installing the other packages ..."
"$VPY" -m pip install -r requirements.txt || fail "Could not install the packages from requirements.txt. Check your internet connection and run start.sh again."
"$VPY" -c "import torch, numpy, tokenizers, rich, psutil, datasets" || fail "The packages were installed but cannot be loaded; delete the .venv folder and run start.sh again."
"$VPY" tools/torch_choice.py --check
cp requirements.txt "$MARKER"

# 5. Start MyBrain.
echo
"$VPY" brain.py
code=$?
[ $code -ne 0 ] && { echo "MyBrain ended with an error (code $code). Press Enter to close."; read -r _; }
exit $code
