# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Ends a local service together with every process it opened when the app is gone (dev-board#3078).

Python imports a module of this name by itself at start; pysvc-runtime.js puts this folder first on PYTHONPATH and
sets AWD_PARENT_PID. Only the service process itself sets up the guard (the variable is removed for its children),
while both the service and its children chain-load any downstream lib/sitecustomize.py (e.g. dev-board#2420 CRT).
"""
import os
import sys


def _windows_job():
    # The app being killed already ends the service (Electron's own job), but not the children the service opened.
    # The service holds the only handle to this job, so Windows ends all of them as soon as the service ends.
    import ctypes
    from ctypes import wintypes

    class Basic(ctypes.Structure):
        _fields_ = [("PerProcessUserTimeLimit", ctypes.c_int64), ("PerJobUserTimeLimit", ctypes.c_int64),
                    ("LimitFlags", wintypes.DWORD), ("MinimumWorkingSetSize", ctypes.c_size_t),
                    ("MaximumWorkingSetSize", ctypes.c_size_t), ("ActiveProcessLimit", wintypes.DWORD),
                    ("Affinity", ctypes.c_size_t), ("PriorityClass", wintypes.DWORD),
                    ("SchedulingClass", wintypes.DWORD)]

    class Extended(ctypes.Structure):
        _fields_ = [("Basic", Basic), ("IoInfo", ctypes.c_uint64 * 6), ("ProcessMemoryLimit", ctypes.c_size_t),
                    ("JobMemoryLimit", ctypes.c_size_t), ("PeakProcessMemoryUsed", ctypes.c_size_t),
                    ("PeakJobMemoryUsed", ctypes.c_size_t)]

    k = ctypes.WinDLL("kernel32", use_last_error=True)
    k.CreateJobObjectW.restype = wintypes.HANDLE
    k.CreateJobObjectW.argtypes = [ctypes.c_void_p, wintypes.LPCWSTR]
    k.SetInformationJobObject.restype = wintypes.BOOL
    k.SetInformationJobObject.argtypes = [wintypes.HANDLE, ctypes.c_int, ctypes.c_void_p, wintypes.DWORD]
    k.GetCurrentProcess.restype = wintypes.HANDLE
    k.AssignProcessToJobObject.restype = wintypes.BOOL
    k.AssignProcessToJobObject.argtypes = [wintypes.HANDLE, wintypes.HANDLE]
    k.CloseHandle.restype = wintypes.BOOL
    k.CloseHandle.argtypes = [wintypes.HANDLE]
    job = k.CreateJobObjectW(None, None)
    if not job:
        raise ctypes.WinError(ctypes.get_last_error())
    info = Extended()
    info.Basic.LimitFlags = 0x2000  # JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
    if not (k.SetInformationJobObject(job, 9, ctypes.byref(info), ctypes.sizeof(info))
            and k.AssignProcessToJobObject(job, k.GetCurrentProcess())):
        err = ctypes.get_last_error()
        k.CloseHandle(job)
        raise ctypes.WinError(err)
    # The handle stays open on purpose; it closes when this process ends.


def _follow_parent(parent):
    # macOS ends nothing by itself: lead a process group and end the whole group once the app is gone.
    import signal
    import threading
    import time
    if os.getpgrp() != os.getpid():
        os.setpgid(0, 0)

    def watch():
        while os.getppid() == parent:
            time.sleep(1)
        os.killpg(os.getpid(), signal.SIGKILL)

    threading.Thread(target=watch, name="awd-parent-watch", daemon=True).start()


def _chain_next():
    # Windows runtime packs ship lib/sitecustomize.py to preload _awd_msvcrt (dev-board#2420).
    # Both the service and any spawned worker must execute it with its own __file__ intact.
    import importlib.machinery
    self_file = os.path.normcase(os.path.abspath(__file__))
    here = os.path.dirname(self_file)
    rest = [p for p in sys.path if os.path.normcase(os.path.abspath(p or ".")) != here]
    spec = importlib.machinery.PathFinder.find_spec("sitecustomize", rest)
    if not spec or not spec.loader or not spec.origin:
        return
    if os.path.normcase(os.path.abspath(spec.origin)) == self_file:
        return
    mod = sys.modules.get(__name__)
    if mod is None:
        return
    saved_file = mod.__dict__.get("__file__")
    saved_spec = mod.__dict__.get("__spec__")
    try:
        mod.__dict__["__file__"] = spec.origin
        mod.__dict__["__spec__"] = spec
        spec.loader.exec_module(mod)
    finally:
        if saved_file is not None:
            mod.__dict__["__file__"] = saved_file
        if saved_spec is not None:
            mod.__dict__["__spec__"] = saved_spec


_parent = os.environ.pop("AWD_PARENT_PID", "")
if _parent.isdigit():
    try:
        _windows_job() if sys.platform == "win32" else _follow_parent(int(_parent))
    except Exception as e:  # the service still works without this
        print("[awd] cannot tie this service to the app:", e, file=sys.stderr, flush=True)

try:
    _chain_next()
except Exception as e:
    print("[awd] downstream sitecustomize failed:", e, file=sys.stderr, flush=True)
