# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Ends a local service together with every process it opened when the app is gone (dev-board#3078).

Python imports a module of this name by itself at start; pysvc-runtime.js puts this folder last on PYTHONPATH and
sets AWD_PARENT_PID. Only the service process itself does the work: the variable is removed for its children.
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
    k.SetInformationJobObject.argtypes = [wintypes.HANDLE, ctypes.c_int, ctypes.c_void_p, wintypes.DWORD]
    k.GetCurrentProcess.restype = wintypes.HANDLE
    k.AssignProcessToJobObject.argtypes = [wintypes.HANDLE, wintypes.HANDLE]
    job = k.CreateJobObjectW(None, None)
    if not job:
        raise ctypes.WinError(ctypes.get_last_error())
    info = Extended()
    info.Basic.LimitFlags = 0x2000  # JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
    if not (k.SetInformationJobObject(job, 9, ctypes.byref(info), ctypes.sizeof(info))
            and k.AssignProcessToJobObject(job, k.GetCurrentProcess())):
        raise ctypes.WinError(ctypes.get_last_error())
    # The handle stays open on purpose; it closes when this process ends.


def _follow_parent(parent):
    # macOS ends nothing by itself: lead a process group and end the whole group once the app is gone.
    import signal
    import threading
    import time
    os.setpgid(0, 0)

    def watch():
        while os.getppid() == parent:
            time.sleep(1)
        os.killpg(os.getpid(), signal.SIGKILL)

    threading.Thread(target=watch, name="awd-parent-watch", daemon=True).start()


_parent = os.environ.pop("AWD_PARENT_PID", "")
if _parent.isdigit():
    try:
        _windows_job() if sys.platform == "win32" else _follow_parent(int(_parent))
    except Exception as e:  # the service still works without this
        print("[awd] cannot tie this service to the app:", e, file=sys.stderr, flush=True)
