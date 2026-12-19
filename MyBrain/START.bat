@echo off
rem MyBrain start script for Windows. The first start sets everything up;
rem later starts go straight to the program.
setlocal EnableExtensions EnableDelayedExpansion
cd /d "%~dp0"
title MyBrain
set "TORCH_VERSION=2.16.0"
set "VENV=.venv"
set "VPY=%VENV%\Scripts\python.exe"
set "MARKER=%VENV%\mybrain-installed.txt"

if exist "%VPY%" if exist "%MARKER%" (
    fc /b requirements.txt "%MARKER%" >nul 2>&1
    if not errorlevel 1 goto run
)

rem ---- 1. Find Python 3.11 or newer
set "PY="
for %%C in ("py -3.13" "py -3.12" "py -3.11" "py -3.14" "py -3" "python" "python3") do (
    if not defined PY (
        %%~C -c "import sys; sys.exit(0 if sys.version_info >= (3, 11) else 1)" >nul 2>&1
        if not errorlevel 1 set "PY=%%~C"
    )
)
if not defined PY (
    echo.
    echo Python 3.11 or newer was not found.
    echo Get it from https://www.python.org/downloads/ and tick "Add python.exe to PATH" during setup,
    echo then double-click START.bat again.
    goto fail
)
for /f "delims=" %%V in ('%PY% --version') do echo Using %%V

rem ---- 2. Create .venv the first time
if not exist "%VPY%" (
    echo Creating the .venv folder ...
    %PY% -m venv "%VENV%"
    if errorlevel 1 (
        echo Could not create the .venv folder. Reinstall Python from https://www.python.org/downloads/ and try again.
        goto fail
    )
)
"%VPY%" -m pip install --upgrade pip >nul 2>&1

rem ---- 3. PyTorch: the GPU build that matches the NVIDIA driver, or the CPU build
set "CHOICE="
for /f "delims=" %%L in ('%VPY% tools\torch_choice.py') do set "CHOICE=%%L"
if not defined CHOICE (
    echo Could not run tools\torch_choice.py; the MyBrain folder may be incomplete. Download it again.
    goto fail
)
for /f "tokens=1,* delims=|" %%A in ("!CHOICE!") do (
    set "URL=%%A"
    set "ABOUT=%%B"
)
echo !ABOUT!
echo Installing PyTorch %TORCH_VERSION% (this can take a few minutes) ...
"%VPY%" -m pip install "torch==%TORCH_VERSION%" --index-url "!URL!"
if errorlevel 1 (
    echo The PyTorch download server did not work; trying the normal package index instead ...
    "%VPY%" -m pip install "torch==%TORCH_VERSION%"
    if errorlevel 1 (
        echo Could not install PyTorch. Check your internet connection and run START.bat again.
        goto fail
    )
)

rem ---- 4. The other packages, with fixed versions
echo Installing the other packages ...
"%VPY%" -m pip install -r requirements.txt
if errorlevel 1 (
    echo Could not install the packages from requirements.txt. Check your internet connection and run START.bat again.
    goto fail
)
"%VPY%" -c "import torch, numpy, tokenizers, rich, psutil, datasets"
if errorlevel 1 (
    echo The packages were installed but cannot be loaded. Delete the .venv folder and run START.bat again.
    goto fail
)
"%VPY%" tools\torch_choice.py --check
copy /y requirements.txt "%MARKER%" >nul

rem ---- 5. Start MyBrain
:run
echo.
"%VPY%" brain.py
if errorlevel 1 (
    echo.
    echo MyBrain ended with an error. Press any key to close this window.
    pause >nul
)
exit /b

:fail
echo.
echo Press any key to close this window.
pause >nul
exit /b 1
