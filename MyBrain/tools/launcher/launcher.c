/* MyBrain.exe: double-click to start MyBrain on Windows.
 *
 * It only starts things; all the real work is done by START.bat and brain.py:
 *   1. It looks for the MyBrain folder (START.bat) next to itself. If there is none, it asks
 *      whether to download MyBrain (about 1 MB, from GitHub, with the curl.exe and tar.exe that
 *      come with Windows 10 and 11) into a "MyBrain" folder next to the exe.
 *   2. If the program is not set up yet (no .venv, or requirements.txt changed), it runs
 *      "START.bat setup", which finds or installs Python, creates .venv and installs PyTorch
 *      and the other packages.
 *   3. Then it starts ".venv\Scripts\python.exe brain.py" in this same window.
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

#define DOWNLOAD_URL L"https://github.com/golanzino2015-lang/My-App/archive/refs/heads/claude/friendly-thompson-qiwod4.zip"
#define BIG (4 * MAX_PATH)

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

static int dir_exists(const wchar_t *path) {
    DWORD a = GetFileAttributesW(path);
    return a != INVALID_FILE_ATTRIBUTES && (a & FILE_ATTRIBUTE_DIRECTORY);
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

/* 1 if <base>\<rel>\START.bat exists; then <out> is that folder. */
static int try_folder(const wchar_t *base, const wchar_t *rel, wchar_t *out) {
    wchar_t p[BIG];
    if (rel[0]) _snwprintf(p, BIG, L"%ls\\%ls\\START.bat", base, rel);
    else _snwprintf(p, BIG, L"%ls\\START.bat", base);
    p[BIG - 1] = 0;
    if (!file_exists(p)) return 0;
    if (rel[0]) _snwprintf(out, BIG, L"%ls\\%ls", base, rel);
    else _snwprintf(out, BIG, L"%ls", base);
    out[BIG - 1] = 0;
    return 1;
}

/* Finds the MyBrain folder: next to the exe, in .\MyBrain, or one level deeper
 * (for example .\My-App-...\MyBrain after unzipping a GitHub download). */
static int find_mybrain(const wchar_t *dir, wchar_t *out) {
    WIN32_FIND_DATAW fd;
    HANDLE h;
    wchar_t pattern[BIG], rel[BIG];
    int found = 0;
    if (try_folder(dir, L"", out) || try_folder(dir, L"MyBrain", out)) return 1;
    _snwprintf(pattern, BIG, L"%ls\\*", dir);
    h = FindFirstFileW(pattern, &fd);
    if (h == INVALID_HANDLE_VALUE) return 0;
    do {
        if (!(fd.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) || fd.cFileName[0] == L'.') continue;
        _snwprintf(rel, BIG, L"%ls\\MyBrain", fd.cFileName);
        if (try_folder(dir, rel, out) || try_folder(dir, fd.cFileName, out)) found = 1;
    } while (!found && FindNextFileW(h, &fd));
    FindClose(h);
    return found;
}

/* Downloads MyBrain from GitHub into <dir>\MyBrain (or "MyBrain app" if that name is taken).
 * Returns 1 and the new folder in <out>, or 0 after showing why it failed. */
static int download_mybrain(const wchar_t *dir, wchar_t *out) {
    wchar_t sysdir[MAX_PATH], curl[BIG], tar[BIG], tmp[BIG], zip[BIG], cmd[BIG * 2];
    wchar_t pattern[BIG], src[BIG];
    WIN32_FIND_DATAW fd;
    HANDLE h;
    int key, ok = 0;

    wprintf(L"MyBrain is not in this folder yet:\n  %ls\n\n", dir);
    wprintf(L"Download it now? It is about 1 MB, from github.com, and goes into a new folder here. [Y/N] ");
    key = _getwch();
    wprintf(L"%lc\n", key);
    if (key != L'y' && key != L'Y') {
        wait_key(L"Nothing was downloaded. Put MyBrain.exe next to START.bat in the MyBrain folder to start it.");
        return 0;
    }

    GetSystemDirectoryW(sysdir, MAX_PATH);
    _snwprintf(curl, BIG, L"%ls\\curl.exe", sysdir);
    _snwprintf(tar, BIG, L"%ls\\tar.exe", sysdir);
    if (!file_exists(curl) || !file_exists(tar)) {
        wait_key(L"This Windows is too old to download by itself (no curl.exe or tar.exe); download the zip from "
                 DOWNLOAD_URL L" and unzip it next to MyBrain.exe.");
        return 0;
    }

    _snwprintf(out, BIG, L"%ls\\MyBrain", dir);
    if (dir_exists(out) || file_exists(out)) _snwprintf(out, BIG, L"%ls\\MyBrain app", dir);
    if (dir_exists(out) || file_exists(out)) {
        wait_key(L"Folders named \"MyBrain\" and \"MyBrain app\" already exist here; move MyBrain.exe to an empty folder and open it again.");
        return 0;
    }

    /* Work inside a temporary folder next to the exe, so the final move stays on one drive. */
    _snwprintf(tmp, BIG, L"%ls\\.mybrain-download", dir);
    _snwprintf(cmd, BIG * 2, L"cmd.exe /d /c if exist \"%ls\" rmdir /s /q \"%ls\"", tmp, tmp);
    run(cmd, dir);
    if (!CreateDirectoryW(tmp, NULL)) {
        wait_key(L"Could not create a folder here; move MyBrain.exe to a folder you can write to, like Documents, and open it again.");
        return 0;
    }
    _snwprintf(zip, BIG, L"%ls\\mybrain.zip", tmp);

    wprintf(L"Downloading MyBrain ...\n");
    _snwprintf(cmd, BIG * 2, L"\"%ls\" -L --fail --progress-bar -o \"%ls\" \"%ls\"", curl, zip, DOWNLOAD_URL);
    if (run(cmd, tmp) != 0) {
        wait_key(L"The download did not work; check your internet connection and open MyBrain.exe again.");
        goto cleanup;
    }
    wprintf(L"Unpacking ...\n");
    _snwprintf(cmd, BIG * 2, L"\"%ls\" -xf \"%ls\" -C \"%ls\"", tar, zip, tmp);
    if (run(cmd, tmp) != 0) {
        wait_key(L"The downloaded file could not be unpacked; open MyBrain.exe again to download it once more.");
        goto cleanup;
    }

    /* The zip holds one top folder (My-App-<branch>) with MyBrain inside it. */
    _snwprintf(pattern, BIG, L"%ls\\*", tmp);
    src[0] = 0;
    h = FindFirstFileW(pattern, &fd);
    if (h != INVALID_HANDLE_VALUE) {
        do {
            if ((fd.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) && fd.cFileName[0] != L'.') {
                _snwprintf(src, BIG, L"%ls\\%ls\\MyBrain", tmp, fd.cFileName);
                if (!dir_exists(src)) src[0] = 0;
            }
        } while (!src[0] && FindNextFileW(h, &fd));
        FindClose(h);
    }
    if (!src[0] || !MoveFileW(src, out)) {
        wait_key(L"The download did not contain the MyBrain folder as expected; download the zip from "
                 DOWNLOAD_URL L" by hand.");
        goto cleanup;
    }
    wprintf(L"MyBrain is now in %ls\n\n", out);
    ok = 1;

cleanup:
    _snwprintf(cmd, BIG * 2, L"cmd.exe /d /c rmdir /s /q \"%ls\"", tmp);
    run(cmd, dir);
    return ok;
}

int wmain(void) {
    wchar_t exedir[BIG], dir[BIG], bat[BIG], marker[BIG], req[BIG], vpy[BIG];
    wchar_t comspec[MAX_PATH], cmd[BIG * 2];
    wchar_t *slash;
    DWORD n;
    long code;

    SetConsoleTitleW(L"MyBrain");
    SetConsoleCtrlHandler(on_ctrl, TRUE);

    n = GetModuleFileNameW(NULL, exedir, MAX_PATH);
    if (n == 0 || n >= MAX_PATH) {
        wait_key(L"MyBrain.exe could not find its own folder; move it to a shorter path like C:\\MyBrain and open it again.");
        return 1;
    }
    slash = wcsrchr(exedir, L'\\');
    if (slash) *slash = 0;

    if (!find_mybrain(exedir, dir) && !download_mybrain(exedir, dir))
        return 1;

    _snwprintf(bat, BIG, L"%ls\\START.bat", dir);
    _snwprintf(vpy, BIG, L"%ls\\.venv\\Scripts\\python.exe", dir);
    _snwprintf(marker, BIG, L"%ls\\.venv\\mybrain-installed.txt", dir);
    _snwprintf(req, BIG, L"%ls\\requirements.txt", dir);

    if (!file_exists(vpy) || !same_file_content(req, marker)) {
        if (!GetEnvironmentVariableW(L"ComSpec", comspec, MAX_PATH))
            wcscpy(comspec, L"cmd.exe");
        _snwprintf(cmd, BIG * 2, L"\"%ls\" /d /c \"\"%ls\" setup\"", comspec, bat);
        code = run(cmd, dir);
        if (code == -1) {
            wait_key(L"Windows could not run START.bat; check that cmd.exe is not blocked on this PC.");
            return 1;
        }
        if (code != 0)
            return (int)code;   /* START.bat already showed the reason and waited for a key */
    }

    _snwprintf(cmd, BIG * 2, L"\"%ls\" brain.py", vpy);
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
