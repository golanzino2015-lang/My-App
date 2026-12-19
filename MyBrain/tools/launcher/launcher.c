/* MyBrain.exe: double-click to start MyBrain on Windows.
 *
 * It only starts things; all the work is done by START.bat and brain.py:
 *   1. If the program is not set up yet (no .venv, or requirements.txt changed), it runs
 *      "START.bat setup", which finds or installs Python, creates .venv and installs PyTorch
 *      and the other packages.
 *   2. Then it starts ".venv\Scripts\python.exe brain.py" in this same window.
 * Running Python directly (not through cmd.exe) avoids the "Terminate batch job (Y/N)?"
 * question after Ctrl+C.
 *
 * Build (on Linux or Windows with MinGW-w64): see tools/launcher/build.sh
 */
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <conio.h>
#include <stdio.h>
#include <wchar.h>

static void wait_key(const wchar_t *msg) {
    wprintf(L"\n%ls\nPress any key to close this window.\n", msg);
    _getwch();
}

/* The launcher stays alive while Python runs, so Ctrl+C must not end it. A handler function
 * (not SetConsoleCtrlHandler(NULL, TRUE)) is used because that flag would be inherited by
 * Python and switch off its Ctrl+C handling. */
static BOOL WINAPI on_ctrl(DWORD type) {
    return type == CTRL_C_EVENT || type == CTRL_BREAK_EVENT;
}

static int file_exists(const wchar_t *path) {
    DWORD a = GetFileAttributesW(path);
    return a != INVALID_FILE_ATTRIBUTES && !(a & FILE_ATTRIBUTE_DIRECTORY);
}

/* 1 if both files exist and have the same bytes. */
static int same_file_content(const wchar_t *a, const wchar_t *b) {
    FILE *fa = _wfopen(a, L"rb"), *fb = _wfopen(b, L"rb");
    int same = fa && fb;
    while (same) {
        int ca = fgetc(fa), cb = fgetc(fb);
        if (ca != cb) same = 0;
        else if (ca == EOF) break;
    }
    if (fa) fclose(fa);
    if (fb) fclose(fb);
    return same;
}

/* Runs a command line in this console and returns its exit code, or -1 if it cannot start. */
static long run(wchar_t *cmdline, const wchar_t *dir) {
    STARTUPINFOW si;
    PROCESS_INFORMATION pi;
    DWORD code = 0;
    ZeroMemory(&si, sizeof si);
    si.cb = sizeof si;
    if (!CreateProcessW(NULL, cmdline, NULL, NULL, FALSE, 0, NULL, dir, &si, &pi))
        return -1;
    WaitForSingleObject(pi.hProcess, INFINITE);
    GetExitCodeProcess(pi.hProcess, &code);
    CloseHandle(pi.hThread);
    CloseHandle(pi.hProcess);
    return (long)code;
}

int wmain(void) {
    wchar_t dir[MAX_PATH], path[MAX_PATH], marker[MAX_PATH], req[MAX_PATH], vpy[MAX_PATH];
    wchar_t comspec[MAX_PATH], cmd[4 * MAX_PATH];
    wchar_t *slash;
    DWORD n;
    long code;

    SetConsoleTitleW(L"MyBrain");
    SetConsoleCtrlHandler(on_ctrl, TRUE);

    n = GetModuleFileNameW(NULL, dir, MAX_PATH);
    if (n == 0 || n >= MAX_PATH) {
        wait_key(L"MyBrain.exe could not find its own folder; move the MyBrain folder to a shorter path like C:\\MyBrain.");
        return 1;
    }
    slash = wcsrchr(dir, L'\\');
    if (slash) *slash = 0;

    /* START.bat next to the exe, or inside a MyBrain subfolder next to it. */
    _snwprintf(path, MAX_PATH, L"%ls\\START.bat", dir);
    if (!file_exists(path)) {
        wchar_t sub[MAX_PATH];
        _snwprintf(sub, MAX_PATH, L"%ls\\MyBrain\\START.bat", dir);
        if (!file_exists(sub)) {
            wait_key(L"MyBrain.exe must stay in the MyBrain folder, next to START.bat and brain.py; move it back there.");
            return 1;
        }
        wcscat(dir, L"\\MyBrain");
        wcscpy(path, sub);
    }

    _snwprintf(vpy, MAX_PATH, L"%ls\\.venv\\Scripts\\python.exe", dir);
    _snwprintf(marker, MAX_PATH, L"%ls\\.venv\\mybrain-installed.txt", dir);
    _snwprintf(req, MAX_PATH, L"%ls\\requirements.txt", dir);

    if (!file_exists(vpy) || !same_file_content(req, marker)) {
        if (!GetEnvironmentVariableW(L"ComSpec", comspec, MAX_PATH))
            wcscpy(comspec, L"cmd.exe");
        _snwprintf(cmd, 4 * MAX_PATH, L"\"%ls\" /d /c \"\"%ls\" setup\"", comspec, path);
        code = run(cmd, dir);
        if (code == -1) {
            wait_key(L"Windows could not run START.bat; check that cmd.exe is not blocked on this PC.");
            return 1;
        }
        if (code != 0)
            return (int)code;   /* START.bat already showed the reason and waited for a key */
    }

    _snwprintf(cmd, 4 * MAX_PATH, L"\"%ls\" brain.py", vpy);
    code = run(cmd, dir);
    if (code == -1) {
        wait_key(L"Could not start Python from the .venv folder; delete the .venv folder and open MyBrain.exe again.");
        return 1;
    }
    if (code != 0) {
        wait_key(L"MyBrain stopped with an error; read the message above (more details may be in logs\\error.log).");
        return (int)code;
    }
    return 0;
}
