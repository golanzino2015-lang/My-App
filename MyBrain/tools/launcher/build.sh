#!/usr/bin/env bash
# Builds MyBrain.exe (the Windows launcher) with MinGW-w64.
# On Ubuntu/Debian: sudo apt-get install mingw-w64
set -e
cd "$(dirname "$0")"
x86_64-w64-mingw32-windres launcher.rc -O coff -o launcher.res
x86_64-w64-mingw32-gcc -O2 -s -municode -static -Wall -Wextra -o ../../MyBrain.exe launcher.c launcher.res
rm -f launcher.res
echo "Built $(cd ../.. && pwd)/MyBrain.exe"
