#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""awd-sqlite-snapshot.py DATABASE FOLDER NAME [KEEP]

One consistent, checked copy of a live SQLite database: FOLDER/NAME-<UTC time>.db. Keeps the newest KEEP copies (default 1)
and removes older ones, only its own. If anything is wrong it exits 1 and the copies already there stay as they are.
Python 3.7 or later. FOLDER must exist, belong to the user running this and be closed to everyone else (700).
"""
import os
import re
import sqlite3
import stat
import sys
import time


def snapshot(source, folder, name, keep=1):
    if not re.match(r"[a-z][a-z0-9-]*\Z", name) or name.split("-")[0] == "awd":  # awd-*.db are the website's own snapshots
        raise ValueError("NAME: lower-case letters, digits and - only, not starting with awd")
    if keep < 1:
        raise ValueError("KEEP: 1 or more")
    st = os.lstat(folder)
    if not stat.S_ISDIR(st.st_mode) or st.st_uid != os.geteuid() or st.st_mode & 0o077:
        raise ValueError("FOLDER must be a real folder of this user with mode 700")
    part = os.path.join(folder, ".%s.part" % name)
    if os.path.lexists(part):  # left by a run that was cut off
        os.remove(part)
    os.close(os.open(part, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600))
    try:
        # Read only: a wrong path must not create an empty database. The backup call copies everything in one read
        # transaction, including what is still in the -wal file.
        src = sqlite3.connect("file:%s?mode=ro" % source.replace("%", "%25").replace("?", "%3f").replace("#", "%23"), uri=True)
        dst = sqlite3.connect(part)
        try:
            src.backup(dst)
            dst.execute("pragma journal_mode=delete")  # one file that needs no -wal beside it
            good = dst.execute("pragma integrity_check").fetchall() == [("ok",)]
            tables = dst.execute("select count(*) from sqlite_master where type='table'").fetchone()[0]
        finally:
            dst.close()
            src.close()
        if not good or not tables:  # an empty file passes integrity_check
            raise ValueError("the copy is damaged or empty")
        with open(part, "rb") as f:
            os.fsync(f.fileno())
        final = os.path.join(folder, time.strftime(name + "-%Y%m%dT%H%M%SZ.db", time.gmtime()))
        os.rename(part, final)
    except BaseException:
        os.remove(part)
        raise
    own = sorted(n for n in os.listdir(folder) if re.match(re.escape(name) + r"-\d{8}T\d{6}Z\.db\Z", n))
    for old in own[:-keep]:
        os.remove(os.path.join(folder, old))
    return final, tables


if __name__ == "__main__":
    if len(sys.argv) not in (4, 5):
        sys.exit("usage: awd-sqlite-snapshot.py DATABASE FOLDER NAME [KEEP]")
    try:
        path, count = snapshot(*sys.argv[1:4], *map(int, sys.argv[4:]))
    except (OSError, ValueError, sqlite3.Error) as e:
        sys.exit("FAILED: %s: %s" % (type(e).__name__, e))
    print("OK %s, %d bytes, %d tables" % (path, os.path.getsize(path), count))
