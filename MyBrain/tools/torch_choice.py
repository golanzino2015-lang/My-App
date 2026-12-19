"""Pick the PyTorch download for this PC. Uses only the standard library.

Prints one line:  <index url>|<what was found>
The start scripts install torch from that index. Run with --check after installing to see
whether the GPU really works with the installed build.
"""
import re
import shutil
import subprocess
import sys

INDEX = "https://download.pytorch.org/whl/"
# CUDA builds offered for PyTorch 2.16.0, newest first, as listed on
# https://pytorch.org/get-started/locally/ and https://download.pytorch.org/whl/torch/ (checked 2026-12-19):
#   pip3 install torch --index-url https://download.pytorch.org/whl/cu135   (also cu134, cu132, cpu)
# Each entry: (build, lowest driver CUDA version that runs it, oldest GPU compute capability).
# CUDA 13 builds run on any driver that supports CUDA 13.0 or newer (minor-version
# compatibility) and support GPUs from the Turing generation (compute capability 7.5) on.
CUDA_BUILDS = [
    ("cu135", (13, 5), (7, 5)),
    ("cu134", (13, 4), (7, 5)),
    ("cu132", (13, 0), (7, 5)),
]


def run(cmd):
    try:
        return subprocess.run(cmd, capture_output=True, text=True, timeout=30).stdout
    except (OSError, subprocess.SubprocessError):
        return ""


def nvidia_info():
    """(gpu name, driver CUDA version, compute capability) or None without an NVIDIA GPU."""
    if not shutil.which("nvidia-smi"):
        return None
    out = run(["nvidia-smi"])
    m = re.search(r"CUDA Version:\s*(\d+)\.(\d+)", out)
    if not m:
        return None
    cuda = (int(m.group(1)), int(m.group(2)))
    q = run(["nvidia-smi", "--query-gpu=name,compute_cap", "--format=csv,noheader"]).strip().splitlines()
    name, cap = "NVIDIA GPU", (0, 0)
    if q:
        parts = [p.strip() for p in q[0].split(",")]
        name = parts[0] or name
        if len(parts) > 1 and re.fullmatch(r"\d+\.\d+", parts[1]):
            a, b = parts[1].split(".")
            cap = (int(a), int(b))
    return name, cuda, cap


def choose():
    info = nvidia_info()
    if info is None:
        return INDEX + "cpu", "no NVIDIA GPU found: installing the CPU version"
    name, cuda, cap = info
    for tag, need, oldest in CUDA_BUILDS:
        if cuda >= need and (cap == (0, 0) or cap >= oldest):
            return INDEX + tag, f"{name} (driver supports CUDA {cuda[0]}.{cuda[1]}): installing the {tag} GPU version"
    if cap != (0, 0) and cap < CUDA_BUILDS[-1][2]:
        return INDEX + "cpu", (f"{name} is too old for this PyTorch version (compute capability "
                               f"{cap[0]}.{cap[1]}, at least 7.5 is needed); installing the CPU version")
    return INDEX + "cpu", (f"{name} found, but its driver (CUDA {cuda[0]}.{cuda[1]}) is too old for PyTorch; "
                           f"installing the CPU version. Update the NVIDIA driver (it must support CUDA 13) "
                           f"and delete the .venv folder to get GPU training")


def check():
    import torch
    has_gpu = nvidia_info() is not None
    if torch.cuda.is_available():
        try:
            x = torch.ones(8, device="cuda")
            float((x * 2).sum())
            print(f"PyTorch {torch.__version__} works with the GPU: {torch.cuda.get_device_name(0)}")
        except RuntimeError as exc:
            print(f"PyTorch {torch.__version__} sees the GPU but cannot run on it ({str(exc).splitlines()[0]}); "
                  f"training will use the CPU.")
    elif has_gpu:
        print(f"PyTorch {torch.__version__} is installed but cannot use the NVIDIA GPU; training will use the CPU. "
              f"Updating the NVIDIA driver and deleting the .venv folder may fix this.")
    elif torch.version.cuda:
        print(f"PyTorch {torch.__version__} is installed; there is no NVIDIA GPU, so it runs on the CPU.")
    else:
        print(f"PyTorch {torch.__version__} is installed (CPU version).")


if __name__ == "__main__":
    if "--check" in sys.argv:
        check()
    else:
        url, about = choose()
        print(f"{url}|{about}")
