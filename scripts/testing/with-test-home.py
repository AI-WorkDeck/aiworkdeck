#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Run a command in a throwaway home directory, sharing one copy of the Playwright browsers.

    python3 scripts/testing/with-test-home.py -- <command> [args...]

A new HOME makes Playwright Java download every browser again, and nothing removes that
home afterwards. This launcher does three things:

1. Points the command at one shared browser folder per Playwright version, downloading it
   once (under a lock, into a partial folder that is renamed when complete).
2. Removes the throwaway home when the command ends, whatever the result.
3. Removes homes left by an earlier run that was killed. Only folders carrying our own
   marker, whose processes are gone, are touched.

Settings: environment variable, else a one-line file in ~/.config/aiworkdeck-test/.
    AWD_TEST_BROWSERS_DIR / browsers-dir   shared browser root. Unset or empty: not shared.
    AWD_TEST_HOME_ROOT    / home-root      where throwaway homes go. Default: system temp.
    AWD_TEST_M2_REPO                       Maven repository. Default: ~/.m2/repository.

Browser versions are never deleted here. macOS and Linux only.
"""
import errno
import json
import os
import platform
import re
import shutil
import signal
import stat
import subprocess
import sys
import tempfile
import time

if os.name != "posix":
    sys.exit("with-test-home: macOS and Linux only; run the command directly on Windows.")

import fcntl
import pwd

TOOL = "aiworkdeck-with-test-home"
MARKER = ".aiworkdeck-test-home.json"
GRACE_SECONDS = 10
# The account's own home, even when the caller already replaced HOME.
REAL_HOME = pwd.getpwuid(os.getuid()).pw_dir
POM = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "backend", "pom.xml")


def log(message):
    print("[with-test-home] " + message, file=sys.stderr, flush=True)


def setting(variable, filename):
    if variable in os.environ:
        value = os.environ[variable].strip()
    else:
        try:
            with open(os.path.join(REAL_HOME, ".config", "aiworkdeck-test", filename)) as f:
                value = f.read().strip()
        except FileNotFoundError:
            value = ""
    if value and not os.path.isabs(value):
        sys.exit("with-test-home: %s must be an absolute path: %s" % (variable, value))
    return value


# ---------- shared browsers ----------

def browsers_ready(folder):
    try:
        names = os.listdir(folder)
    except FileNotFoundError:
        return False
    return any(n.startswith("chromium-")
               and os.path.exists(os.path.join(folder, n, "INSTALLATION_COMPLETE")) for n in names)


def shared_browsers(root):
    """Return the browser folder for this checkout's Playwright version, or None."""
    with open(POM, encoding="utf-8") as f:
        found = re.search(r"<artifactId>playwright</artifactId>\s*<version>([\w.\-]+)</version>", f.read())
    if not found:
        log("no fixed Playwright version in backend/pom.xml; browsers are not shared")
        return None
    version = found.group(1)
    name = "java-%s-%s-%s" % (version, platform.system().lower(), platform.machine())
    final = os.path.join(root, name)
    if browsers_ready(final):
        return final

    os.makedirs(root, exist_ok=True)
    with open(os.path.join(root, "." + name + ".lock"), "a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            log("another run is downloading Playwright %s browsers; waiting" % version)
            fcntl.flock(lock, fcntl.LOCK_EX)
        if browsers_ready(final):
            return final
        if os.path.lexists(final):
            log("%s exists but is incomplete; leaving it alone, browsers are not shared" % final)
            return None
        repo = os.environ.get("AWD_TEST_M2_REPO") or os.path.join(REAL_HOME, ".m2", "repository")
        jars = [os.path.join(repo, "com", "microsoft", "playwright", a, version, "%s-%s.jar" % (a, version))
                for a in ("playwright", "driver", "driver-bundle")]
        if not all(os.path.isfile(j) for j in jars):
            log("Playwright %s is not in the Maven repository yet; browsers are not shared this time" % version)
            return None
        # Only the lock holder writes or removes this folder, so a leftover belongs to a dead run.
        partial = os.path.join(root, "." + name + ".partial")
        if os.path.lexists(partial):
            shutil.rmtree(partial)
        os.makedirs(os.path.join(partial, "tmp"))
        java = os.path.join(os.environ["JAVA_HOME"], "bin", "java") if os.environ.get("JAVA_HOME") else "java"
        env = dict(os.environ, PLAYWRIGHT_BROWSERS_PATH=os.path.join(partial, "browsers"))
        env.pop("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", None)
        # The azureedge.net hosts built into this Playwright version no longer answer reliably.
        env.setdefault("PLAYWRIGHT_DOWNLOAD_HOST", "https://cdn.playwright.dev")
        log("downloading Playwright %s Chromium to %s" % (version, final))
        # The child inherits the lock: if we are killed, nobody else starts until it has finished.
        try:
            code = subprocess.call(
                [java, "-Djava.io.tmpdir=" + os.path.join(partial, "tmp"), "-cp", os.pathsep.join(jars),
                 "com.microsoft.playwright.CLI", "install", "chromium"],
                env=env, stdout=sys.stderr, pass_fds=(lock.fileno(),))
        except OSError as e:
            log("cannot run java: %s" % e)
            code = 1
        if code == 0 and browsers_ready(os.path.join(partial, "browsers")):
            os.rename(os.path.join(partial, "browsers"), final)
            shutil.rmtree(partial)
            return final
        shutil.rmtree(partial, ignore_errors=True)
        log("browser download failed; browsers are not shared this time")
        return None


# ---------- throwaway homes ----------

def group_alive(pgid):
    try:
        os.killpg(pgid, 0)
        return True
    except ProcessLookupError:
        return False
    except PermissionError:
        return True


def remove_home(folder):
    """Delete the contents first and the marker last, so an interrupted removal can be resumed."""
    def make_writable(function, path, _):
        parent = os.path.dirname(path)
        for p in (parent, path):
            if not os.path.islink(p) and os.path.isdir(p):
                os.chmod(p, stat.S_IRWXU)
        if function in (os.unlink, os.rmdir):
            function(path)
        else:
            shutil.rmtree(path)

    home = os.path.join(folder, "home")
    for attempt in range(5):
        try:
            if os.path.lexists(home):
                shutil.rmtree(home, onerror=make_writable)
            if os.path.lexists(os.path.join(folder, MARKER)):
                os.unlink(os.path.join(folder, MARKER))
            os.rmdir(folder)
            return True
        except OSError as e:
            problem = e
            time.sleep(0.5)
    log("could not remove %s: %s" % (folder, problem))
    return False


def sweep(root):
    for name in os.listdir(root):
        folder = os.path.join(root, name)
        try:
            info = os.lstat(folder)
            if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid():
                continue
            fd = os.open(os.path.join(folder, MARKER), os.O_RDWR | os.O_NOFOLLOW)
        except OSError:
            continue  # not ours, or just removed by another run
        with os.fdopen(fd, "r+") as marker:
            try:
                fcntl.flock(marker, fcntl.LOCK_EX | fcntl.LOCK_NB)
                data = json.load(marker)
                if data["tool"] != TOOL or data["path"] != folder:
                    continue
                if data["pgid"] is not None and group_alive(int(data["pgid"])):
                    continue
            except (OSError, ValueError, KeyError, TypeError):
                continue  # still in use, or not a marker we wrote
            if remove_home(folder):
                log("removed a home left by a killed run: %s" % folder)


def write_marker(marker, folder, pgid):
    # Fixed length and one write, so a kill in between cannot leave half a marker.
    marker.seek(0)
    marker.write(json.dumps({"tool": TOOL, "path": folder, "pid": os.getpid(), "pgid": pgid}).ljust(4000))
    marker.flush()


def child_env(home, browsers):
    env = {k: v for k, v in os.environ.items() if not k.startswith("XDG_")}
    tmp = os.path.join(home, "tmp")
    env.update(HOME=home, CFFIXED_USER_HOME=home, AWD_HOME=os.path.join(home, ".aiworkdeck"), TMPDIR=tmp)
    # Java on macOS ignores both HOME and TMPDIR.
    env["JAVA_TOOL_OPTIONS"] = " ".join(filter(None, [
        env.get("JAVA_TOOL_OPTIONS"), "-Duser.home=" + home, "-Djava.io.tmpdir=" + tmp]))
    # Maven itself keeps using the account's settings and repository; test JVMs do not see this.
    env["MAVEN_OPTS"] = " ".join(filter(None, [env.get("MAVEN_OPTS"), "-Duser.home=" + REAL_HOME]))
    if browsers:
        env.update(PLAYWRIGHT_BROWSERS_PATH=browsers, PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD="1")
    return env


def stop_group(child):
    """Stop whatever the command left running in its own process group."""
    pgid = child.pid
    for sig, seconds in ((signal.SIGTERM, GRACE_SECONDS), (signal.SIGKILL, 2)):
        try:
            os.killpg(pgid, sig)
        except (ProcessLookupError, PermissionError):
            return
        deadline = time.time() + seconds
        while time.time() < deadline:
            child.poll()  # reap it, or it would still count as alive
            if not group_alive(pgid):
                return
            time.sleep(0.1)


def main():
    command = sys.argv[1:]
    if command[:1] == ["--"]:
        command = command[1:]
    if not command or command[0] in ("-h", "--help"):
        print(__doc__)
        return 0 if command else 2

    root = setting("AWD_TEST_HOME_ROOT", "home-root") or os.path.join(
        tempfile.gettempdir(), "awd-test-homes-%d" % os.getuid())
    os.makedirs(root, mode=0o700, exist_ok=True)
    root = os.path.realpath(root)
    if re.search(r"[\s'\"]", root + REAL_HOME):
        sys.exit("with-test-home: paths with spaces or quotes cannot be passed to Maven: %s" % root)
    sweep(root)
    browsers_root = setting("AWD_TEST_BROWSERS_DIR", "browsers-dir")
    browsers = shared_browsers(os.path.realpath(browsers_root)) if browsers_root else None

    received = []
    child = None

    def on_signal(number, _):
        received.append((number, time.time()))
        if child is not None:
            try:
                os.killpg(child.pid, number)
            except (ProcessLookupError, PermissionError):
                pass

    for number in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
        signal.signal(number, on_signal)

    folder = tempfile.mkdtemp(prefix="h-", dir=root)
    with open(os.path.join(folder, MARKER), "w") as marker:
        fcntl.flock(marker, fcntl.LOCK_EX)
        write_marker(marker, folder, None)
        try:
            home = os.path.join(folder, "home")
            os.makedirs(os.path.join(home, "tmp"))
            if received:
                return 128 + received[0][0]
            log("home %s, browsers %s" % (home, browsers or "not shared"))
            try:
                child = subprocess.Popen(command, env=child_env(home, browsers), start_new_session=True,
                                         pass_fds=(marker.fileno(),))
            except OSError as e:
                log("cannot run %s: %s" % (command[0], e))
                return 127 if e.errno == errno.ENOENT else 126
            write_marker(marker, folder, child.pid)
            if received:  # arrived while the command was starting
                os.killpg(child.pid, received[0][0])
            while child.poll() is None:
                time.sleep(0.1)
                if received and time.time() - received[0][1] > GRACE_SECONDS:
                    break
            stop_group(child)
            code = child.wait()
            if received:
                return 128 + received[0][0]
            return code if code >= 0 else 128 - code
        finally:
            remove_home(folder)


if __name__ == "__main__":
    sys.exit(main())
