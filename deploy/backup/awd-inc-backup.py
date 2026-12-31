#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Incremental server backup to OSS (dev-board#2940). Stdlib only, Python 3.6+.

  backup   on the server: upload new content, renew content still in use, write one snapshot
  restore  on the same site: rebuild a snapshot, falling back to older versions of a blob
  verify   off the server, daily: never downloads user files, only lists and reads blobs.idx / DONE
  rules    check a lifecycle XML that was read back from the bucket
  lag      test bucket only: measure how late OSS really removes objects, and pick the retention
  rows     count table rows in a plain SQL dump read from stdin

Nothing here deletes anything in the bucket: unused content stops being renewed and expires.
Layout under <prefix>/: blobs/<sha256>, snapshots/<UTC time>/{manifest.json,blobs.idx,DONE}.
manifest.json holds file names and never leaves the site. See deploy/backup/README.md.
"""
import argparse
import base64
import calendar
import contextlib
import ctypes
import fcntl
import fnmatch
import grp
import gzip
import hashlib
import hmac
import http.client
import io
import json
import os
import pwd
import random
import re
import shutil
import sqlite3
import stat
import subprocess
import sys
import tempfile
import time
import urllib.parse
import xml.etree.ElementTree as ET

# Fixed on purpose. The ETag of a multipart object depends on how it was cut; with other values the same
# content would get another ETag at its next renewal and `verify` would report it as replaced.
PART_THRESHOLD = 100 * 1024 * 1024
PART_SIZE = 64 * 1024 * 1024

DAY = 86400
RETENTION = {(20, 4): 5, (19, 4): 4}  # (expire, keep noncurrent) -> renew after N days
MAX_AGE_DAYS = 27                     # public promise is 28
RESTORE_DAYS = 14
STALE_HOURS = 26
RENEW_SLACK = 6 * 3600                # a run that starts a little earlier than last time still renews
TRIES = 3
TIMEOUT = 120                         # seconds without any progress on the connection, not for a whole request
HEX64 = re.compile(r"[0-9a-f]{64}\Z")  # \Z, not $: "$" also matches before a trailing newline
SNAP_ID = re.compile(r"[0-9]{8}T[0-9]{6}Z\Z")
SNAP_FILES = ("manifest.json", "blobs.idx", "DONE")
VERSION_ID = re.compile(r"[A-Za-z0-9][!-~]*\Z")

now = time.time
sleep = time.sleep


class BackupError(Exception):
    pass


class Changed(Exception):
    """A file changed or vanished while it was being read."""


def log(msg):
    print(msg, flush=True)


def iso(ts):
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(ts))


def parse_iso(s):
    return calendar.timegm(time.strptime(s[:19], "%Y-%m-%dT%H:%M:%S"))


def snap_id(ts):
    return time.strftime("%Y%m%dT%H%M%SZ", time.gmtime(ts))


def snap_time(sid):
    return calendar.timegm(time.strptime(sid, "%Y%m%dT%H%M%SZ"))


# ---------------------------------------------------------------- CRC64 (ECMA-182 reflected, as OSS reports it)

def _crc64_python():
    table = []
    for i in range(256):
        c = i
        for _ in range(8):
            c = (c >> 1) ^ (0xC96C5795D7870F42 if c & 1 else 0)
        table.append(c)

    def update(data, crc=0):
        crc ^= 0xFFFFFFFFFFFFFFFF
        for b in data:
            crc = table[(crc ^ b) & 0xFF] ^ (crc >> 8)
        return crc ^ 0xFFFFFFFFFFFFFFFF
    return update


def _crc64_lzma():
    """liblzma, which Python's own lzma module links to, has the same CRC64 in C (hundreds of times faster)."""
    import _lzma
    fn = ctypes.CDLL(_lzma.__file__).lzma_crc64
    fn.restype = ctypes.c_uint64
    fn.argtypes = [ctypes.c_char_p, ctypes.c_size_t, ctypes.c_uint64]

    def update(data, crc=0):
        return fn(data, len(data), crc)
    if update(b"123456789") != 0x995DC9BBDF1939FA:
        raise OSError("unexpected CRC64")
    return update


try:
    crc64 = _crc64_lzma()
except (ImportError, OSError, AttributeError):
    crc64 = _crc64_python()


# ---------------------------------------------------------------- OSS

def quote(s):
    return urllib.parse.quote(s, safe="-_.~")


def canonical_query(query):
    pairs = sorted((quote(k), None if v is None else quote(str(v))) for k, v in query)
    return "&".join(k if v is None else k + "=" + v for k, v in pairs)


def sign_v4(method, resource, query, headers, secret, region, stamp):
    """OSS signature version 4 (no additional headers); returns the hex signature. Header names in lower case."""
    names = [k for k in headers if k in ("content-type", "content-md5") or k.startswith("x-oss-")]
    canonical = "\n".join([
        method, urllib.parse.quote(resource, safe="-_.~/"), canonical_query(query),
        "".join("%s:%s\n" % (k, headers[k].strip()) for k in sorted(names)),
        "", "UNSIGNED-PAYLOAD"])
    scope = "%s/%s/oss/aliyun_v4_request" % (stamp[:8], region)
    to_sign = "\n".join(["OSS4-HMAC-SHA256", stamp, scope, hashlib.sha256(canonical.encode()).hexdigest()])
    key = ("aliyun_v4" + secret).encode()
    for part in (stamp[:8], region, "oss", "aliyun_v4_request"):
        key = hmac.new(key, part.encode(), hashlib.sha256).digest()
    return hmac.new(key, to_sign.encode(), hashlib.sha256).hexdigest()


class OSSError(BackupError):
    def __init__(self, status, code, what):
        super().__init__("OSS %s: HTTP %s %s" % (what, status, code))
        self.status = status
        self.code = code


def parse_xml(data):
    """Root element with the namespace taken off every tag: OSS answers with a default xmlns, and a lookup by plain
    name would find nothing and raise nothing."""
    try:
        root = ET.fromstring(data)
    except ET.ParseError:
        raise BackupError("XML 解析不了")
    for el in root.iter():
        el.tag = el.tag.split("}")[-1]
    return root


def norm_etag(etag):
    return (etag or "").strip().strip('"').upper()


class OSS:
    def __init__(self, conf, env=None):
        env = os.environ if env is None else env
        url = urllib.parse.urlsplit(conf["endpoint"])
        local = url.hostname in ("127.0.0.1", "localhost")
        if url.scheme != "https" and not local:
            raise BackupError("endpoint 必须是 https")
        self.bucket, self.region = conf["bucket"], conf["region"]
        self.host = url.netloc if local else "%s.%s" % (self.bucket, url.netloc)
        self.https = url.scheme == "https"
        try:
            self.ak, self.sk = env["OSS_ACCESS_KEY_ID"], env["OSS_ACCESS_KEY_SECRET"]
        except KeyError as e:
            raise BackupError("缺环境变量 %s" % e.args[0])
        self.token = env.get("OSS_SECURITY_TOKEN")
        self.conn = None

    def close(self):
        if self.conn:
            self.conn.close()
        self.conn = None

    def _once(self, method, key, query, body, headers):
        stamp = snap_id(now())
        h = {k.lower(): v for k, v in (headers or {}).items()}
        h["x-oss-date"] = stamp
        h["x-oss-content-sha256"] = "UNSIGNED-PAYLOAD"
        if self.token:
            h["x-oss-security-token"] = self.token
        sig = sign_v4(method, "/%s/%s" % (self.bucket, key), query, h, self.sk, self.region, stamp)
        h["authorization"] = "OSS4-HMAC-SHA256 Credential=%s/%s/%s/oss/aliyun_v4_request,Signature=%s" % (
            self.ak, stamp[:8], self.region, sig)
        if not self.conn:
            cls = http.client.HTTPSConnection if self.https else http.client.HTTPConnection
            self.conn = cls(self.host, timeout=TIMEOUT)
        q = canonical_query(query)
        path = "/" + urllib.parse.quote(key, safe="-_.~/") + ("?" + q if q else "")
        if body:
            # Python counts the timeout over one whole sendall(). As a file the body goes out in small blocks, so a
            # 100 MiB object on a slow line does not time out while it is still moving.
            h["content-length"] = str(len(body))
            body = io.BytesIO(body)
        self.conn.request(method, path, body=body, headers=h)  # without a body: Content-Length 0, except to a GET
        return self.conn.getresponse()

    def open(self, method, key, query=(), body=None, headers=None):
        """Returns an unread 2xx response. Network errors and 5xx are retried, 4xx are not."""
        what = "%s %s" % (method, "/".join(key.split("/")[-2:]) or "?" + (query[0][0] if query else ""))
        for attempt in range(TRIES + 1):
            try:
                r = self._once(method, key, query, body, headers)
                if r.status < 300:
                    return r
                text = r.read()
                m = re.search(br"<Code>([A-Za-z0-9]+)</Code>", text)
                err = OSSError(r.status, m.group(1).decode() if m else "", what)
                if r.status < 500:
                    raise err
            except (OSError, http.client.HTTPException) as e:
                err = OSSError(0, type(e).__name__, what)
            self.close()
            if attempt < TRIES:
                sleep(2 ** attempt + random.random())
        raise err

    def call(self, method, key, query=(), body=None, headers=None, limit=1 << 30):
        for attempt in range(TRIES):
            r = self.open(method, key, query, body, headers)
            if (r.length or 0) > limit:
                self.close()
                raise BackupError("%s 大得不正常" % key.split("/")[-1])
            try:
                return r, r.read()  # raises if the connection breaks before the announced length
            except (OSError, http.client.HTTPException) as e:
                self.close()
                err = OSSError(0, type(e).__name__, method + " (response body)")
        raise err

    # -- write (backup identity: oss:PutObject only)

    @staticmethod
    def _check_crc(r, crc, what):
        got = r.getheader("x-oss-hash-crc64ecma")
        if got != str(crc):
            raise BackupError("%s：OSS 返回的 CRC64 与本机不符（%s / %s）" % (what, got, crc))

    def put_bytes(self, key, data):
        md5 = base64.b64encode(hashlib.md5(data).digest()).decode()
        r, _ = self.call("PUT", key, body=data,
                         headers={"content-md5": md5, "content-type": "application/octet-stream"})
        crc = crc64(data)
        self._check_crc(r, crc, "上传")
        return crc, norm_etag(r.getheader("ETag"))

    def put_multipart(self, key, f, size, sha):
        """Uploads f in fixed parts. Completes only if what was sent hashes to `sha`."""
        _, body = self.call("POST", key, [("uploads", None)], headers={"content-type": "application/octet-stream"})
        upload = parse_xml(body).findtext("UploadId")
        if not upload:
            raise BackupError("OSS 没有返回 UploadId")
        digest, crc, parts, sent = hashlib.sha256(), 0, [], 0
        while sent < size:
            data = f.read(min(PART_SIZE, size - sent))
            if not data:
                break
            digest.update(data)
            crc = crc64(data, crc)
            sent += len(data)
            md5 = base64.b64encode(hashlib.md5(data).digest()).decode()
            r, _ = self.call("PUT", key, [("partNumber", len(parts) + 1), ("uploadId", upload)], data,
                             {"content-md5": md5})
            parts.append(r.getheader("ETag"))
        if sent != size or f.read(1) or digest.hexdigest() != sha:
            raise Changed()  # not completed: the parts are removed by the 7-day lifecycle rule
        xml = "<CompleteMultipartUpload>%s</CompleteMultipartUpload>" % "".join(
            "<Part><PartNumber>%d</PartNumber><ETag>%s</ETag></Part>" % (i + 1, e) for i, e in enumerate(parts))
        r, body = self.call("POST", key, [("uploadId", upload)], xml.encode(), {"content-type": "application/xml"})
        self._check_crc(r, crc, "分片合并")
        return crc, norm_etag(r.getheader("ETag") or parse_xml(body).findtext("ETag"))

    def put_path(self, key, path):
        size = os.path.getsize(path)
        with open(path, "rb") as f:
            if size <= PART_THRESHOLD:
                self.put_bytes(key, f.read())
                return
            sha = hash_stream(f)
            f.seek(0)
            self.put_multipart(key, f, size, sha)

    # -- read

    def versions(self, prefix):
        """Every version and delete marker under prefix: dicts with key, version, latest, marker, mtime, size, etag."""
        key_marker = version_marker = None
        while True:
            q = [("versions", None), ("prefix", prefix), ("max-keys", 999), ("encoding-type", "url")]
            if key_marker:
                q.append(("key-marker", key_marker))
            if version_marker:
                q.append(("version-id-marker", version_marker))
            _, body = self.call("GET", "", q)
            root = parse_xml(body)
            if root.findtext("IsTruncated") not in ("true", "false"):
                raise BackupError("列版本的返回认不出来")  # never take it for an empty bucket
            for e in root:
                if e.tag in ("Version", "DeleteMarker"):
                    yield {"key": urllib.parse.unquote(e.findtext("Key")), "version": e.findtext("VersionId"),
                           "latest": e.findtext("IsLatest") == "true", "marker": e.tag == "DeleteMarker",
                           "mtime": parse_iso(e.findtext("LastModified")),
                           "size": int(e.findtext("Size") or 0), "etag": norm_etag(e.findtext("ETag"))}
            if root.findtext("IsTruncated") != "true":
                return
            nxt = (urllib.parse.unquote(root.findtext("NextKeyMarker") or ""), root.findtext("NextVersionIdMarker"))
            if not nxt[0] or nxt == (key_marker, version_marker):
                raise BackupError("列版本的分页没有前进")
            key_marker, version_marker = nxt

    def get(self, key, version=None, limit=1 << 30):
        return self.call("GET", key, [("versionId", version)] if version else (), limit=limit)[1]


def hash_stream(f):
    d = hashlib.sha256()
    for chunk in iter(lambda: f.read(1 << 20), b""):
        d.update(chunk)
    return d.hexdigest()


# ---------------------------------------------------------------- lifecycle rules

def check_rules(xml, prefix, expire, keep, assume_enabled=False):
    """Problems with the rules that apply to `prefix`/ ; an empty list means they are right."""
    base = prefix.rstrip("/") + "/"
    problems, expires, keeps, aborts, marker = [], set(), set(), [], False
    root = parse_xml(xml)
    for rule in root.iter("Rule"):
        rid, rp = rule.findtext("ID") or "?", rule.findtext("Prefix") or ""
        covers = base.startswith(rp)
        if not covers and not rp.startswith(base):
            continue
        if rule.findtext("Status") != "Enabled" and not assume_enabled:
            continue
        if not covers:
            problems.append("规则 %s 只作用于新目录里的一部分" % rid)
            continue
        if any(rule.find(t) is not None for t in ("Tag", "Filter", "Transition", "NoncurrentVersionTransition")) or \
                any(rule.find("Expiration/" + t) is not None for t in ("Date", "CreatedBeforeDate")):
            problems.append("规则 %s 带标签、筛选、转存储类型或固定日期，不能用在这个目录" % rid)
            continue
        if rule.findtext("Expiration/Days"):
            expires.add(int(rule.findtext("Expiration/Days")))
        if rule.findtext("NoncurrentVersionExpiration/NoncurrentDays"):
            keeps.add(int(rule.findtext("NoncurrentVersionExpiration/NoncurrentDays")))
        if rule.findtext("AbortMultipartUpload/Days"):
            aborts.append(int(rule.findtext("AbortMultipartUpload/Days")))
        marker = marker or rule.findtext("Expiration/ExpiredObjectDeleteMarker") == "true"
    if expires != {expire}:
        problems.append("当前版本过期应为 %d 天，实际 %s" % (expire, sorted(expires) or "没有"))
    if keeps != {keep}:
        problems.append("旧版本再留应为 %d 天，实际 %s" % (keep, sorted(keeps) or "没有"))
    if not aborts or min(aborts) > 7:
        problems.append("没有覆盖新目录的「未完成分片 7 天清除」")
    if not marker:
        problems.append("没有覆盖新目录的「清理失效删除标记」")
    return problems


# ---------------------------------------------------------------- config and local state

def load_config(path):
    with open(path, encoding="utf-8") as f:
        c = json.load(f)
    for k in ("endpoint", "region", "bucket", "prefix", "expire_days", "keep_days", "state_dir"):
        if k not in c:
            raise BackupError("配置缺 %s" % k)
    c["prefix"] = c["prefix"].strip("/")
    if not c["prefix"]:
        raise BackupError("prefix 不能为空")
    pair = (c["expire_days"], c["keep_days"])
    if pair in RETENTION:
        c["renew_days"] = RETENTION[pair]
    elif "test" in c["bucket"]:
        c["renew_days"] = c.get("renew_days", 1)
    else:
        raise BackupError("正式桶只允许 20/4/5 或 19/4/4")
    os.makedirs(c["state_dir"], mode=0o700, exist_ok=True)
    if os.stat(c["state_dir"]).st_mode & 0o077:
        raise BackupError("state_dir 只能让自己读写（chmod 700）")
    # Dumps, manifests and samples are customer data: never the system's /tmp.
    c["work_dir"] = c.get("work_dir") or c["state_dir"]
    return c


@contextlib.contextmanager
def single_run(state_dir, name):
    with open(os.path.join(state_dir, name + ".lock"), "w") as f:
        try:
            fcntl.flock(f, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise BackupError("上一次还没跑完")
        yield


def open_db(path):
    os.close(os.open(path, os.O_RDWR | os.O_CREAT, 0o600))
    os.chmod(path, 0o600)  # -wal and -shm take over this mode
    return sqlite3.connect(path)


class State:
    """What was uploaded when. Losing it only costs a full re-upload; it is never guessed or repaired."""

    def __init__(self, path, identity):
        try:
            self._open(path)
            if self.meta("identity") != identity:
                raise sqlite3.DatabaseError("other target")
            self.fresh = False
        except sqlite3.DatabaseError:
            with contextlib.suppress(AttributeError):
                self.db.close()
            for suffix in ("", "-wal", "-shm"):
                with contextlib.suppress(FileNotFoundError):
                    os.unlink(path + suffix)
            self._open(path)
            self.set_meta("identity", identity)
            self.db.commit()
            self.fresh = True

    def _open(self, path):
        self.db = open_db(path)
        self.db.execute("pragma journal_mode=wal")
        self.db.execute("pragma synchronous=normal")
        self.db.execute("create table if not exists meta(k text primary key, v text)")
        self.db.execute("create table if not exists files(path blob primary key, sig text, sha text, run text)")
        self.db.execute("create table if not exists blobs(sha text primary key, size int, crc text, etag text, at real)")

    def meta(self, k):
        row = self.db.execute("select v from meta where k=?", (k,)).fetchone()
        return row and row[0]

    def set_meta(self, k, v):
        self.db.execute("replace into meta values(?,?)", (k, v))


# ---------------------------------------------------------------- backup

def matches(rel, patterns):
    """Patterns are anchored at the source's base and matched segment by segment, so a user's file that merely
    has the same name somewhere deeper is never meant."""
    parts = rel.decode("utf-8", "surrogateescape").split("/")
    for p in patterns:
        pp = p.strip("/").split("/")
        if len(pp) == len(parts) and all(fnmatch.fnmatchcase(a, b) for a, b in zip(parts, pp)):
            return True
    return False


def file_sig(st):
    return "%d:%d:%d:%d" % (st.st_size, st.st_mtime_ns, st.st_ctime_ns, st.st_ino)


class Backup:
    def __init__(self, conf, oss=None):
        self.c = conf
        self.oss = oss or OSS(conf)
        self.names = {}

    def run(self):
        c = self.c
        with open(c["rules_file"], encoding="utf-8") as f:
            problems = check_rules(f.read(), c["prefix"], c["expire_days"], c["keep_days"])
        if problems:
            raise BackupError("读回的桶规则不合格，没有上传任何内容：" + "；".join(problems))
        with single_run(c["state_dir"], "backup"):
            self.state = State(os.path.join(c["state_dir"], "backup-state.db"),
                               json.dumps([1, c["endpoint"], c["bucket"], c["prefix"]]))
            work = tempfile.mkdtemp(prefix="awd-inc-backup.", dir=c["work_dir"])
            try:
                return self._run(work)
            finally:
                shutil.rmtree(work, ignore_errors=True)
                self.state.db.close()
                self.oss.close()

    def _run(self, work):
        c, self.start = self.c, now()
        self.id = snap_id(self.start)
        self.entries, self.used, self.repos = [], {}, []
        self.sent = self.sent_bytes = self.unstable = self.vanished = self.skipped = 0
        log("开始 %s%s" % (self.id, "（没有可用的状态记录，全部重传）" if self.state.fresh else ""))
        sources = list(c["sources"])
        # Database first, files second: the other way round the database could name files the backup lacks.
        if c.get("db_export"):
            dump = os.path.join(work, "db")
            os.mkdir(dump, 0o700)
            env = {k: v for k, v in os.environ.items() if not k.startswith("OSS_")}
            if subprocess.call(list(c["db_export"]) + [dump], env=env) or not os.listdir(dump):
                raise BackupError("数据库导出失败")
            sources.insert(0, {"name": "db", "base": dump, "members": ["."]})
        if len({s["name"] for s in sources}) != len(sources):
            raise BackupError("sources 的 name 重复")
        for s in sources:
            self.patterns, self.allow_unstable = s.get("exclude", []), s.get("allow_unstable", [])
            base = os.fsencode(s["base"])
            for m in s["members"]:
                rel = b"" if m == "." else os.fsencode(m.strip("/"))
                path = os.path.join(base, rel) if rel else base
                if not os.path.isdir(path):
                    raise BackupError("来源 %s 的目录不在：%s" % (s["name"], m))
                self.source = s["name"].encode()
                self.walk(path, rel)
        self.finish(work)
        return self.id

    # -- scanning

    def add(self, rel, st, kind, **extra):
        path = self.source + (b"/" + rel if rel else b"")
        e = {"p": path.decode("utf-8", "surrogateescape"), "t": kind, "m": stat.S_IMODE(st.st_mode),
             "u": self.owner(pwd.getpwuid, st.st_uid), "g": self.owner(grp.getgrgid, st.st_gid), "mt": st.st_mtime_ns}
        e.update(extra)
        self.entries.append(e)

    def owner(self, lookup, n):
        if (lookup, n) not in self.names:
            try:
                self.names[lookup, n] = [n, lookup(n)[0]]
            except KeyError:
                self.names[lookup, n] = [n, None]
        return self.names[lookup, n]

    def walk(self, path, rel):
        st = os.lstat(path)
        names = set(os.listdir(path))
        if {b"HEAD", b"objects", b"refs"} <= names and os.path.isdir(os.path.join(path, b"objects")):
            return self.repo(path, rel)
        self.add(rel, st, "d")
        for name in sorted(names):
            child_rel = rel + b"/" + name if rel else name
            if matches(child_rel, self.patterns):
                self.skipped += 1
                continue
            try:
                self.visit(os.path.join(path, name), child_rel)
            except (FileNotFoundError, NotADirectoryError):
                self.vanished += 1  # deleted by the application during the scan

    def visit(self, path, rel):
        st = os.lstat(path)
        if stat.S_ISDIR(st.st_mode):
            self.walk(path, rel)
        elif stat.S_ISLNK(st.st_mode):
            self.add(rel, st, "l", l=os.readlink(path).decode("utf-8", "surrogateescape"))
        elif stat.S_ISREG(st.st_mode):
            st, sha, size = self.store(path, rel, st)
            self.add(rel, st, "f", s=size, h=sha)
        else:
            self.skipped += 1  # sockets, pipes, devices

    def repo(self, path, rel):
        """References first, objects after, loose objects before packs: whatever a reference names was already
        stored, and an object that moves from loose into a pack meanwhile is still seen. For the same reason refs/
        comes before packed-refs: `git pack-refs` moves branches from the first to the second. Start over if
        anything listed vanishes or the packs change."""
        for attempt in range(TRIES):
            mark, skipped, unstable = len(self.entries), self.skipped, self.unstable
            try:
                self.add(rel, os.lstat(path), "d")
                self.repo_tree(path, rel, b"", lambda r: r.split(b"/")[0] == b"refs")
                self.repo_tree(path, rel, b"", lambda r: r not in (b"refs", b"objects"))
                obj = os.path.join(path, b"objects")
                obj_rel = rel + b"/objects" if rel else b"objects"
                self.add(obj_rel, os.lstat(obj), "d")
                self.repo_tree(obj, obj_rel, b"", lambda r: r != b"pack")
                pack = os.path.join(obj, b"pack")
                if os.path.isdir(pack):
                    before = self.packs(pack)
                    self.add(obj_rel + b"/pack", os.lstat(pack), "d")
                    for name in before:
                        self.visit(os.path.join(pack, name), obj_rel + b"/pack/" + name)
                    if self.packs(pack) != before:
                        raise Changed()
                self.repos.append((self.source + b"/" + rel).decode("utf-8", "surrogateescape").rstrip("/"))
                return
            except (FileNotFoundError, NotADirectoryError, Changed):
                del self.entries[mark:]
                self.skipped, self.unstable = skipped, unstable
                if not os.path.lexists(path):
                    raise FileNotFoundError()  # the whole repository was deleted meanwhile
                sleep(attempt + 1)
        raise BackupError("一个 Git 仓库连续 %d 次在读取时变化（来源 %s）" % (TRIES, self.source.decode()))

    @staticmethod
    def packs(pack):
        return sorted(n for n in os.listdir(pack) if not n.startswith((b"tmp_", b".tmp", b"gc_")) and not n.endswith(b".lock"))

    def repo_tree(self, path, rel, inner, wanted):
        for name in sorted(os.listdir(path)):
            r = inner + b"/" + name if inner else name
            if not wanted(r) or name.endswith(b".lock") or name.startswith((b"tmp_obj_", b"noz")):
                continue
            child, child_rel = os.path.join(path, name), rel + b"/" + name if rel else name
            st = os.lstat(child)
            if stat.S_ISDIR(st.st_mode):
                self.add(child_rel, st, "d")
                self.repo_tree(child, child_rel, r, wanted)
            else:
                self.visit(child, child_rel)

    # -- content

    def is_fresh(self, sha):
        if sha in self.used:
            return True
        row = self.state.db.execute("select size, crc, etag, at from blobs where sha=?", (sha,)).fetchone()
        if not row or not 0 <= self.start - row[3] < self.c["renew_days"] * DAY - RENEW_SLACK:
            return False
        self.used[sha] = row[:3]
        return True

    def store(self, path, rel, st):
        """Makes sure the file's content is in the bucket; returns (stat, sha256, size)."""
        spath = self.source + b"/" + rel
        row = self.state.db.execute("select sig, sha from files where path=?", (spath,)).fetchone()
        if row and row[0] == file_sig(st) and self.is_fresh(row[1]):
            self.state.db.execute("update files set run=? where path=?", (self.id, spath))
            return st, row[1], st.st_size
        for attempt in range(TRIES):
            fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
            with os.fdopen(fd, "rb") as f:
                st = os.fstat(fd)
                if st.st_size <= PART_THRESHOLD:
                    data = f.read(PART_THRESHOLD + 1)
                    stable = file_sig(os.fstat(fd)) == file_sig(st) and len(data) == st.st_size
                    if stable or (attempt == TRIES - 1 and len(data) <= PART_THRESHOLD
                                  and matches(rel, self.allow_unstable)):
                        # Only what the config names, such as a log: a half-written file is kept as it was read,
                        # counted in DONE and reported by `verify`.
                        self.unstable += not stable
                        sha = hashlib.sha256(data).hexdigest()
                        if not self.is_fresh(sha):
                            self.uploaded(sha, len(data), lambda key: self.oss.put_bytes(key, data))
                        return self.remember(spath, st, sha, stable, len(data))
                else:
                    sha = hash_stream(f)
                    if file_sig(os.fstat(fd)) == file_sig(st):
                        f.seek(0)
                        try:
                            if not self.is_fresh(sha):
                                self.uploaded(sha, st.st_size,
                                              lambda key: self.oss.put_multipart(key, f, st.st_size, sha))
                            return self.remember(spath, st, sha, True, st.st_size)
                        except Changed:
                            pass
            sleep(attempt + 1)
        name = os.path.join(self.c["state_dir"], "unsettled-file.txt")
        with open(name, "wb") as f:  # the log goes further than this folder, so the name stays out of it
            f.write(spath + b"\n")
        raise BackupError("一个文件连续 %d 次在读取时变化（来源 %s），文件名记在 %s" % (TRIES, self.source.decode(), name))

    def uploaded(self, sha, size, put):
        at = now()
        crc, etag = put("%s/blobs/%s" % (self.c["prefix"], sha))
        self.used[sha] = (size, str(crc), etag)
        self.state.db.execute("replace into blobs values(?,?,?,?,?)", (sha, size, str(crc), etag, at))
        self.state.db.commit()  # an interrupted run continues from here
        self.sent += 1
        self.sent_bytes += size

    def remember(self, spath, st, sha, stable, size):
        # A file touched in the last seconds could change again without its timestamps showing it.
        if stable and now() - st.st_mtime > 2:
            self.state.db.execute("replace into files values(?,?,?,?)", (spath, file_sig(st), sha, self.id))
        return st, sha, size

    # -- snapshot

    def finish(self, work):
        folder = "%s/snapshots/%s/" % (self.c["prefix"], self.id)
        manifest, idx = os.path.join(work, "manifest.json"), os.path.join(work, "blobs.idx")
        with open(manifest, "w", encoding="ascii") as f:
            json.dump({"format": 1, "id": self.id, "repos": self.repos, "entries": self.entries}, f)
        # Not all of self.used: a repository that was started over leaves content behind that nothing names.
        used = {e["h"]: self.used[e["h"]] for e in self.entries if e["t"] == "f"}
        with open(idx, "w", encoding="ascii") as f:
            for sha in sorted(used):
                f.write("%s\t%d\t%s\t%s\n" % ((sha,) + tuple(used[sha])))
        done = {"format": 1, "id": self.id, "finished": iso(now()), "files": sum(e["t"] == "f" for e in self.entries),
                "blobs": len(used), "bytes": sum(v[0] for v in used.values()), "unstable": self.unstable,
                "expire_days": self.c["expire_days"], "keep_days": self.c["keep_days"], "renew_days": self.c["renew_days"]}
        for name, path in (("manifest", manifest), ("idx", idx)):
            with open(path, "rb") as f:
                done[name] = {"sha256": hash_stream(f), "size": os.path.getsize(path)}
        self.oss.put_path(folder + "manifest.json", manifest)
        self.oss.put_path(folder + "blobs.idx", idx)
        db = self.state.db
        db.execute("delete from files where run<>?", (self.id,))
        db.execute("delete from blobs where at<?", (self.start - 30 * DAY,))
        db.commit()
        # Last: a snapshot without DONE does not count.
        self.oss.put_bytes(folder + "DONE", json.dumps(done, sort_keys=True).encode())
        log("完成 %s：文件 %d，内容 %d 块 %d 字节，本次上传 %d 块 %d 字节，读取时在变 %d，扫描中消失 %d，跳过 %d" % (
            self.id, done["files"], done["blobs"], done["bytes"], self.sent, self.sent_bytes,
            self.unstable, self.vanished, self.skipped))


# ---------------------------------------------------------------- restore

class Restore:
    def __init__(self, conf, oss=None):
        self.c = conf
        self.oss = oss or OSS(conf)
        self.fallbacks = 0
        self.snaps = {}
        for v in self.oss.versions(conf["prefix"] + "/snapshots/"):
            parts = v["key"].split("/")
            if not v["marker"] and SNAP_ID.match(parts[-2]) and parts[-1] == "DONE":
                self.snaps.setdefault(parts[-2], []).append(v)

    def open_snapshot(self, wanted):
        if not self.snaps:
            raise BackupError("桶里没有完整的备份")
        sid = max(self.snaps) if wanted == "latest" else wanted
        if sid not in self.snaps:
            raise BackupError("没有这一套，或它不完整：%s" % sid)
        # DONE is written once per snapshot, so the first version is the real one whatever came later.
        first = min(self.snaps[sid], key=lambda v: v["mtime"])
        self.done = json.loads(self.oss.get(first["key"], first["version"], 1 << 20).decode())
        self.done_at = first["mtime"]
        with tempfile.TemporaryDirectory(prefix="awd-inc-restore.", dir=self.c["work_dir"]) as tmp:
            path = os.path.join(tmp, "manifest")
            want = self.done["manifest"]
            if not self.fetch("%s/snapshots/%s/manifest.json" % (self.c["prefix"], sid), want["sha256"], want["size"], path):
                raise BackupError("清单缺失或损坏：%s" % sid)
            with open(path, encoding="ascii") as f:
                self.manifest = json.load(f)
        return sid

    def _try(self, key, version, sha, size, path):
        for _ in range(TRIES):
            try:
                r = self.oss.open("GET", key, [("versionId", version)] if version else ())
            except OSSError as e:
                if e.status == 404 or e.code == "InvalidObjectState":
                    return False
                raise
            digest, got = hashlib.sha256(), 0
            try:
                with open(path, "wb") as out:
                    for chunk in iter(lambda: r.read(1 << 20), b""):
                        got += len(chunk)
                        if got > size:
                            self.oss.close()
                            return False
                        digest.update(chunk)
                        out.write(chunk)
                if got == size or r.length in (0, None):
                    return got == size and digest.hexdigest() == sha
            except http.client.HTTPException:
                pass
            except OSError as e:
                if e.errno in (28, 27):  # no space, file too large: local, not the network
                    raise
            self.oss.close()
        raise BackupError("下载反复中断")

    def fetch(self, key, sha, size, path):
        """Current version; then versions from before the snapshot was done, newest first; then later ones."""
        if self._try(key, None, sha, size, path):
            return True
        versions = [v for v in self.oss.versions(key) if v["key"] == key and not v["marker"] and v["size"] == size]
        versions.sort(key=lambda v: -v["mtime"])
        for v in [v for v in versions if v["mtime"] <= self.done_at] + [v for v in versions if v["mtime"] > self.done_at]:
            if self._try(key, v["version"], sha, size, path):
                self.fallbacks += 1
                return True
        return False

    def run(self, wanted, out, only=None):
        if os.path.exists(out) and os.listdir(out):
            raise BackupError("目标目录不是空的：%s" % out)
        sid = self.open_snapshot(wanted)
        entries = [e for e in self.manifest["entries"] if not only or e["p"] == only or e["p"].startswith(only.rstrip("/") + "/")]
        if not entries:
            raise BackupError("这一套里没有要找的路径")
        root = os.fsencode(os.path.abspath(out))
        os.makedirs(root, mode=0o700, exist_ok=True)
        missing, by_blob = [], {}
        for e in entries:
            parts = e["p"].split("/")
            if e["p"].startswith("/") or any(p in ("", ".", "..") for p in parts):
                raise BackupError("清单里有不安全的路径")
            e["_"] = os.path.join(root, e["p"].encode("utf-8", "surrogateescape"))
            os.makedirs(e["_"] if e["t"] == "d" else os.path.dirname(e["_"]), exist_ok=True)
            if e["t"] == "f":
                by_blob.setdefault(e["h"], []).append(e)
        for sha, group in by_blob.items():
            first = group[0]["_"]
            if not HEX64.match(sha) or not self.fetch("%s/blobs/%s" % (self.c["prefix"], sha), sha, group[0]["s"], first):
                with contextlib.suppress(FileNotFoundError):
                    os.unlink(first)
                missing += [e["p"] for e in group]
                continue
            for e in group[1:]:
                shutil.copyfile(first, e["_"])
        lost = set(missing)
        # Links last, so nothing is written through one; folders deepest first, so their times survive.
        for e in sorted(entries, key=lambda e: ({"f": 0, "l": 1, "d": 2}[e["t"]], -len(e["p"]))):
            if e["p"] in lost:
                continue
            if e["t"] == "l":
                os.symlink(e["l"].encode("utf-8", "surrogateescape"), e["_"])
            if os.geteuid() == 0:
                os.chown(e["_"], self.local_id(pwd.getpwnam, e["u"]), self.local_id(grp.getgrnam, e["g"]), follow_symlinks=False)
            if e["t"] != "l":
                os.chmod(e["_"], e["m"])
                os.utime(e["_"], ns=(e["mt"], e["mt"]))
        files = sum(e["t"] == "f" for e in entries)
        log("恢复 %s：文件 %d，缺 %d，靠旧版本找回 %d 块" % (sid, files, len(missing), self.fallbacks))
        return {"snapshot": sid, "files": files, "missing": missing, "fallbacks": self.fallbacks}

    @staticmethod
    def local_id(lookup, owner):
        if owner[1]:
            with contextlib.suppress(KeyError):
                return lookup(owner[1])[2]
        return owner[0]

    def sample(self, wanted, count):
        """Monthly same-site check: download blobs, compare SHA-256, keep nothing."""
        sid = self.open_snapshot(wanted)
        blobs = sorted({(e["h"], e["s"]) for e in self.manifest["entries"] if e["t"] == "f"})
        if count and count < len(blobs):
            blobs = random.sample(blobs, count)
        bad = 0
        with tempfile.TemporaryDirectory(prefix="awd-inc-sample.", dir=self.c["work_dir"]) as tmp:
            for sha, size in blobs:
                bad += not self._try("%s/blobs/%s" % (self.c["prefix"], sha), None, sha, size, os.path.join(tmp, "b"))
        log("抽查 %s：%d 块，%d 块不符" % (sid, len(blobs), bad))
        return bad


def check_restored(out, manifest, work_dir, only=None):
    """Drill checks on restored files: every Git repository and the SQLite snapshots."""
    bad, root = [], os.path.abspath(out)
    prefix = only.rstrip("/") + "/" if only else ""
    refs = {}
    repos = [r for r in manifest["repos"] if (r + "/").startswith(prefix)]
    for r in repos:
        path = os.fsencode(root) + b"/" + r.encode("utf-8", "surrogateescape")
        git = ["git", "-c", "safe.directory=*", "-c", "safe.bareRepository=all", "--git-dir", path]
        env = dict(os.environ, GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL="/dev/null")
        if subprocess.call(git + ["fsck", "--full", "--no-progress"], env=env,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL):
            bad.append("git fsck: " + r)
        p = subprocess.Popen(git + ["rev-parse", "--verify", "-q", "HEAD"], env=env,
                             stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        refs[r] = p.communicate()[0].decode().strip()
    dbs = 0
    folder = os.path.join(root, "db")
    for name in sorted(os.listdir(folder)) if os.path.isdir(folder) else []:
        if name.endswith(".db.gz"):
            dbs += 1
            with tempfile.NamedTemporaryFile(suffix=".db", dir=work_dir) as t:
                with gzip.open(os.path.join(folder, name)) as z:
                    shutil.copyfileobj(z, t)
                t.flush()
                db = sqlite3.connect(t.name)
                try:
                    ok = db.execute("pragma integrity_check").fetchone()[0] == "ok"
                except sqlite3.DatabaseError:
                    ok = False
                db.close()
            if not ok:
                bad.append("sqlite: " + name)
    log("检查：Git 仓库 %d，SQLite %d，不通过 %d" % (len(repos), dbs, len(bad)))
    return {"heads": refs, "bad": bad}


# ---------------------------------------------------------------- verify (off the server)

class Verify:
    def __init__(self, conf, oss=None):
        self.c = conf
        self.oss = oss or OSS(conf)
        self.alerts, self.notes = [], []

    def read_snapshot(self, sid, items):
        """DONE and blobs.idx of one snapshot, checked against each other: (done, {sha: (size, etag)})."""
        base = "%s/snapshots/%s/" % (self.c["prefix"], sid)
        done = json.loads(self.oss.get(base + "DONE", limit=1 << 20).decode())
        raw = self.oss.get(base + "blobs.idx")
        if hashlib.sha256(raw).hexdigest() != done["idx"]["sha256"]:
            raise ValueError("blobs.idx 与 DONE 不符")
        idx = {}
        for line in raw.decode("ascii").splitlines():
            sha, size, _, etag = line.split("\t")
            if not HEX64.match(sha):
                raise ValueError("blobs.idx 格式不对")
            idx[sha] = (int(size), etag)
        if len(idx) != done["blobs"] or sum(v[0] for v in idx.values()) != done["bytes"]:
            raise ValueError("块数或总字节与 DONE 不符")
        if "manifest.json" not in items or items["manifest.json"]["size"] != done["manifest"]["size"]:
            raise ValueError("manifest.json 不在或大小不符")
        return done, idx

    def run(self, overdue_out=None):
        with single_run(self.c["state_dir"], "verify"):
            self.db = open_db(os.path.join(self.c["state_dir"], "verify-state.db"))
            try:
                self.db.execute("create table if not exists baseline(sha text primary key, size int, etag text)")
                self.db.execute("create table if not exists meta(k text primary key, v text)")
                self._run(overdue_out)
                self.db.commit()
            finally:
                self.db.close()
        return self.alerts, self.notes

    def meta(self, k):
        row = self.db.execute("select v from meta where k=?", (k,)).fetchone()
        return json.loads(row[0]) if row else None

    def set_meta(self, k, v):
        self.db.execute("replace into meta values(?,?)", (k, json.dumps(v)))

    def _run(self, overdue_out):
        prefix, t = self.c["prefix"] + "/", now()
        blobs, snaps, every, odd, written = {}, {}, [], 0, {}
        testing = "test" in self.c["bucket"]
        for v in self.oss.versions(prefix):
            every.append(v)
            parts = v["key"][len(prefix):].split("/")
            if len(parts) == 2 and parts[0] == "blobs" and HEX64.match(parts[1]):
                blobs.setdefault(parts[1], []).append(v)
            elif len(parts) == 3 and parts[0] == "snapshots" and SNAP_ID.match(parts[1]) and parts[2] in SNAP_FILES:
                if not v["marker"]:
                    written.setdefault(tuple(parts[1:]), set()).add((v["size"], v["etag"]))
                if v["latest"] and not v["marker"]:
                    snaps.setdefault(parts[1], {})[parts[2]] = v
            elif testing and len(parts) > 1 and parts[0] in ("lag", "lag-renewed"):
                pass
            else:
                odd += 1
        if odd:
            self.alerts.append("目录里有 %d 个不认识的对象" % odd)
        # Written once per snapshot. A repeated upload after a lost answer has the same content, so it is no alarm.
        rewritten = sorted(k for k, contents in written.items() if len(contents) > 1)
        if rewritten:
            self.alerts.append("【最高级】%d 个快照文件被改写过，例如 %s" % (len(rewritten), "/".join(rewritten[0])))
        snaps = {k: v for k, v in snaps.items() if "DONE" in v}
        self.check_newest(snaps, blobs, t)
        self.check_baseline(blobs)
        self.check_window(snaps, blobs, t)
        self.check_age(every, snaps, blobs, t, overdue_out, bool(odd or rewritten))
        self.check_lifecycle(t)

    def check_newest(self, snaps, blobs, t):
        if not snaps:
            self.alerts.append("没有任何完整的备份")
            return
        sid = max(snaps)
        age = (t - snaps[sid]["DONE"]["mtime"]) / 3600.0
        if age > STALE_HOURS:
            self.alerts.append("最近一套完整备份是 %.0f 小时前的（%s）" % (age, sid))
        try:
            done, idx = self.read_snapshot(sid, snaps[sid])
        except (ValueError, KeyError, TypeError, OSSError) as e:
            self.alerts.append("最近一套备份 %s 核不过：%s" % (sid, e))
            return
        if done.get("unstable"):
            self.alerts.append("%s 有 %d 个文件一直在变，存下的可能是写到一半的内容" % (sid, done["unstable"]))
        current = {s: v for s, vs in blobs.items() for v in vs if v["latest"] and not v["marker"]}
        missing = [s for s in idx if s not in current]
        wrong = [s for s in idx if s in current and (current[s]["size"], current[s]["etag"]) != idx[s]]
        if missing:
            self.alerts.append("%s 缺 %d 块，例如 %s" % (sid, len(missing), missing[0][:12]))
        if wrong:
            self.alerts.append("%s 有 %d 块的大小或 ETag 与索引不符，例如 %s" % (sid, len(wrong), wrong[0][:12]))
        last = self.meta("last")
        if last and last["id"] != sid:
            for k, name in (("files", "文件数"), ("blobs", "块数"), ("bytes", "总字节")):
                if done[k] < last[k] * 0.8:
                    self.alerts.append("%s比上一套少 20%% 以上：%d → %d" % (name, last[k], done[k]))
        self.set_meta("last", {k: done[k] for k in ("id", "files", "blobs", "bytes")})
        self.notes.append("最近一套 %s，%.1f 小时前，%d 块 %d 字节" % (sid, age, done["blobs"], done["bytes"]))

    def check_baseline(self, blobs):
        """A server that was broken into could overwrite a blob and the day's index together. This machine
        remembers size and ETag of every blob from the day it first saw it."""
        known = {r[0]: (r[1], r[2]) for r in self.db.execute("select sha, size, etag from baseline")}
        replaced = []
        for sha, versions in blobs.items():
            real = sorted((v for v in versions if not v["marker"]), key=lambda v: v["mtime"])
            if not real:
                continue
            if sha not in known:
                known[sha] = (real[0]["size"], real[0]["etag"])
                self.db.execute("insert into baseline values(?,?,?)", (sha,) + known[sha])
            if any((v["size"], v["etag"]) != known[sha] for v in real):
                replaced.append(sha)
        for sha in set(known) - set(blobs):
            self.db.execute("delete from baseline where sha=?", (sha,))
        if replaced:
            self.alerts.append("【最高级】%d 块内容被换过（大小或 ETag 与以前不同），例如 %s" % (len(replaced), replaced[0][:12]))

    def check_window(self, snaps, blobs, t):
        """The oldest snapshot we promise to restore must still have every blob in some version."""
        inside = [s for s in snaps if t - snap_time(s) <= RESTORE_DAYS * DAY + 12 * 3600]
        if len(inside) < 2:
            return
        sid = min(inside)
        try:
            _, idx = self.read_snapshot(sid, snaps[sid])
        except (ValueError, KeyError, TypeError, OSSError) as e:
            self.alerts.append("最早应能恢复的一套 %s 核不过：%s" % (sid, e))
            return
        lost = [s for s, want in idx.items()
                if not any((v["size"], v["etag"]) == want for v in blobs.get(s, []) if not v["marker"])]
        if lost:
            self.alerts.append("最早应能恢复的一套 %s 已缺 %d 块，例如 %s" % (sid, len(lost), lost[0][:12]))
        self.notes.append("最早应能恢复的一套 %s" % sid)

    def check_age(self, every, snaps, blobs, t, overdue_out, distrust):
        """All versions, the current one too: if the first expiry step hangs, nothing becomes noncurrent.
        distrust = the bucket holds something this tool did not write: then the list offers nothing for deletion."""
        limit = t - MAX_AGE_DAYS * DAY
        old = [v for v in every if v["mtime"] < limit and not v["marker"]]
        markers = sum(v["marker"] and v["mtime"] < limit for v in every)
        if every:
            self.notes.append("最老的一份 %.1f 天" % ((t - min(v["mtime"] for v in every)) / DAY))
        if old:
            self.alerts.append("有 %d 份超过 %d 天还没清掉（其中当前版本 %d 份），当天按操作单处理" % (
                len(old), MAX_AGE_DAYS, sum(v["latest"] for v in old)))
        if markers:
            self.alerts.append("有 %d 个删除标记超过 %d 天没清掉" % (markers, MAX_AGE_DAYS))
        if overdue_out:
            needed, unread = set(), distrust
            for sid in snaps:
                if t - snap_time(sid) <= RESTORE_DAYS * DAY + 12 * 3600:
                    try:
                        needed.update(self.read_snapshot(sid, snaps[sid])[1])
                    except (ValueError, KeyError, TypeError, OSSError):
                        unread = True
            with open(overdue_out, "w", encoding="utf-8") as f:
                f.write("key\tversionId\tlast_modified\tcurrent\tdeletable\n")
                for v in old:
                    # Without every index of the restore window we cannot tell what is unused: nothing is deletable.
                    # A blob still needed may lose an overdue version only if the same content was uploaded again since.
                    parts = v["key"][len(self.c["prefix"]) + 1:].split("/")
                    own = VERSION_ID.match(v["version"]) and (
                        (len(parts) == 2 and parts[0] == "blobs" and HEX64.match(parts[1])) or
                        (len(parts) == 3 and parts[0] == "snapshots" and SNAP_ID.match(parts[1]) and parts[2] in SNAP_FILES))
                    newer = any(b["latest"] and not b["marker"] and b["mtime"] >= limit and
                                (b["size"], b["etag"]) == (v["size"], v["etag"]) for b in blobs.get(parts[-1], []))
                    ok = own and not unread and (newer or parts[-1] not in needed)
                    # Whoever may write to the bucket chooses the names in it: quoted, one cannot forge a column or a row.
                    f.write("%s\t%s\t%s\t%s\t%s\n" % (v["key"] if own else quote(v["key"]),
                                                     v["version"] if own else quote(v["version"]), iso(v["mtime"]),
                                                     "yes" if v["latest"] else "no", "yes" if ok else "NO"))

    def check_lifecycle(self, t):
        try:
            _, xml = self.oss.call("GET", "", [("lifecycle", None)])
            args = (xml, self.c["prefix"], self.c["expire_days"], self.c["keep_days"])
            problems = check_rules(*args)
        except BackupError as e:
            self.alerts.append("读不到过期规则：%s" % e)
            return
        if not problems:
            self.set_meta("disabled_since", None)
            self.notes.append("过期规则正常")
        elif check_rules(*args, assume_enabled=True):
            self.alerts.append("过期规则不对：" + "；".join(problems))
        else:
            since = self.meta("disabled_since") or t
            self.set_meta("disabled_since", since)
            text = "过期规则被停用，最早发现于 %s" % iso(since)
            # Runs daily, so 23 hours stands for a full day whatever minute the run starts.
            (self.alerts if t - since >= 23 * 3600 else self.notes).append(text)


def report(conf, alerts, notes):
    """One message every day, good or bad: a day without one means this check itself stopped."""
    subject = "[%s] 备份核对 %s" % ("告警 %d 项" % len(alerts) if alerts else "正常", conf["prefix"])
    text = "\n".join(["! " + a for a in alerts] + ["- " + n for n in notes])
    log(subject + "\n" + text)
    if conf.get("notify"):
        env = {k: v for k, v in os.environ.items() if not k.startswith("OSS_")}
        p = subprocess.Popen(list(conf["notify"]) + [subject], stdin=subprocess.PIPE, env=env)
        p.communicate(text.encode("utf-8"))
        if p.returncode:
            raise BackupError("发送结果失败")


# ---------------------------------------------------------------- lag (test bucket)

def choose_retention(worst):
    """worst = days from upload to complete removal, minus (expire + keep). One day of margin is built in: the
    production bucket holds more objects than the test bucket and may be slower."""
    if worst <= 3:
        return (20, 4, 5)
    if worst <= 4:
        return (19, 4, 4)
    return None


def lag_put(conf, oss, count=20):
    stamp = snap_id(now())
    for i in range(count):
        oss.put_bytes("%s/lag/%s/%03d" % (conf["prefix"], stamp, i), ("synthetic %s %d" % (stamp, i)).encode())
    oss.put_bytes(conf["prefix"] + "/lag-renewed/0", b"synthetic, uploaded again with every batch")
    log("已上传一批 %s" % stamp)


def lag_observe(conf, oss):
    path = os.path.join(conf["state_dir"], "lag.json")
    data = {"objects": {}, "renewed": {}}
    if os.path.exists(path):
        with open(path) as f:
            data = json.load(f)
    seen, renewed = data["objects"], data["renewed"]
    t, present, alive, ended = now(), set(), False, now()
    for v in oss.versions(conf["prefix"] + "/lag"):
        if "/lag-renewed/" in v["key"]:
            if v["marker"]:
                ended = min(ended, v["mtime"]) if v["latest"] else ended
            else:
                alive = alive or v["latest"]
                renewed["uploaded"] = max(v["mtime"], renewed.get("uploaded", 0))
            continue
        k = v["key"]
        rec = seen.get(k)
        if v["marker"]:
            if rec and not rec.get("expired"):
                rec["expired"] = v["mtime"]
            continue
        present.add(k)
        if not rec:
            seen[k] = {"uploaded": v["mtime"], "expire": conf["expire_days"], "keep": conf["keep_days"]}
    for k, rec in seen.items():
        if k not in present and not rec.get("gone"):
            rec["gone"] = t  # first look that no longer finds it, so the lag is never understated
    # Some time after the last batch it expires as it should; before that, renewing did not protect it.
    if not alive and "uploaded" in renewed and ended - renewed["uploaded"] < conf["expire_days"] * DAY:
        renewed["lost"] = ended
    tmp = path + ".tmp"
    with open(tmp, "w") as f:
        json.dump(data, f)
    os.replace(tmp, path)
    log("观察 %s：还在 %d，已彻底清除 %d，续期的那个%s" % (
        iso(t), len(present), sum(bool(r.get("gone")) for r in seen.values()), "还在" if alive else "不在了"))
    return data


def lag_report(data):
    """Returns (worst lag in days or None, retention or None, reasons why it is not decidable yet)."""
    batches = {}
    for k, r in data["objects"].items():
        batches.setdefault(k.split("/")[-2], []).append(r)
    worst, open_batches, after_midnight = None, 0, False
    for name in sorted(batches):
        rs = batches[name]
        up = min(r["uploaded"] for r in rs)
        if not all(r.get("gone") for r in rs):
            open_batches += 1
            log("%s  还没清完" % name)
            continue
        after_midnight = after_midnight or time.gmtime(up).tm_hour == 0
        lag = max((r["gone"] - r["uploaded"]) / DAY - r["expire"] - r["keep"] for r in rs)
        first = [(r["expired"] - r["uploaded"]) / DAY for r in rs if r.get("expired")]
        worst = lag if worst is None else max(worst, lag)
        log("%s  设定 %d+%d，第一段最晚 %s 天，多出 %.2f 天" % (
            name, rs[0]["expire"], rs[0]["keep"], "%.2f" % max(first) if first else "?", lag))
    why = []
    if len(batches) - open_batches < 5:
        why.append("清完的批次不到 5 批")
    if open_batches:
        why.append("还有 %d 批没清完" % open_batches)
    if not after_midnight:
        why.append("缺一批在北京时间 08:00–09:00（刚过 UTC 零点）上传的")
    if data["renewed"].get("lost") or not data["renewed"].get("uploaded"):
        why.append("续期的对照对象提前消失，或从没观察到：续期不可靠，停下来报协调方")
    if why:
        log("还不能定参数：" + "；".join(why))
        return worst, None, why
    pick = choose_retention(worst)
    log("最坏多出 %.2f 天：%s" % (worst, "用 %d/%d/%d" % pick if pick else "两组都不行，停下来报协调方"))
    return worst, pick, []


# ---------------------------------------------------------------- rows

def count_rows(stream):
    counts, table = {}, None
    for line in stream:
        if table is None:
            m = re.match(br"COPY (\S+) .*FROM stdin;\s*$", line)
            if m:
                table = m.group(1).decode("utf-8", "replace")
                counts[table] = 0
        elif line.rstrip(b"\r\n") == b"\\.":
            table = None
        else:
            counts[table] += 1
    return counts


# ---------------------------------------------------------------- command line

def main(argv=None):
    p = argparse.ArgumentParser(description="AI WorkDeck incremental backup")
    sub = p.add_subparsers(dest="cmd")
    sub.required = True

    def cmd(name):
        s = sub.add_parser(name)
        s.add_argument("--config", required=True)
        return s
    cmd("backup")
    s = cmd("restore")
    s.add_argument("--list", action="store_true", help="list snapshots")
    s.add_argument("--snapshot", default="latest")
    s.add_argument("--out", help="new or empty folder")
    s.add_argument("--path", help="only this path of the snapshot, e.g. cloud/projects/12")
    s.add_argument("--check", action="store_true", help="also check Git repositories and SQLite")
    s.add_argument("--report", help="write details (with file names) to this file")
    s.add_argument("--sample", type=int, metavar="N", help="download N random blobs, compare SHA-256, keep nothing (0 = all)")
    s = cmd("verify")
    s.add_argument("--overdue-out", help="write the list for the manual clean-up form")
    s = cmd("rules")
    s.add_argument("--xml", required=True)
    s = cmd("lag")
    s.add_argument("action", choices=("put", "observe", "report"))
    sub.add_parser("rows")
    a = p.parse_args(argv)
    if a.cmd == "rows":
        for table, n in sorted(count_rows(sys.stdin.buffer).items()):
            print("%s\t%d" % (table, n))
        return 0
    conf = load_config(a.config)
    if a.cmd == "backup":
        Backup(conf).run()
    elif a.cmd == "restore":
        r = Restore(conf)
        if a.list:
            for sid in sorted(r.snaps):
                log(sid)
            return 0
        if a.sample is not None:
            return 1 if r.sample(a.snapshot, a.sample) else 0
        if not a.out:
            raise BackupError("缺 --out")
        result = r.run(a.snapshot, a.out, a.path)
        if a.check:
            result.update(check_restored(a.out, r.manifest, conf["work_dir"], a.path))
        if a.report:
            with open(a.report, "w", encoding="ascii") as f:
                json.dump(result, f, indent=1)
        return 1 if result["missing"] or result.get("bad") else 0
    elif a.cmd == "verify":
        v = Verify(conf)
        failed = None
        try:
            v.run(a.overdue_out)
        except Exception as e:  # whatever happened, today's message must go out
            failed = e
            v.alerts.insert(0, "核对程序没跑完：%s: %s" % (type(e).__name__, e))
        report(conf, v.alerts, v.notes)
        return 2 if failed else 1 if v.alerts else 0
    elif a.cmd == "rules":
        with open(a.xml, encoding="utf-8") as f:
            problems = check_rules(f.read(), conf["prefix"], conf["expire_days"], conf["keep_days"])
        for x in problems:
            log("! " + x)
        log("规则%s" % ("不合格，不能往新目录写" if problems else "合格"))
        return 1 if problems else 0
    elif a.cmd == "lag":
        if "test" not in conf["bucket"]:
            raise BackupError("lag 只能用在测试桶")
        if a.action == "put":
            lag_put(conf, OSS(conf))
        elif a.action == "observe":
            lag_observe(conf, OSS(conf))
        else:
            with open(os.path.join(conf["state_dir"], "lag.json")) as f:
                _, pick, _ = lag_report(json.load(f))
            return 0 if pick else 1
    return 0


if __name__ == "__main__":
    os.umask(0o077)
    # Python 3.6 under systemd has an ASCII stdout.
    sys.stdout = io.TextIOWrapper(sys.stdout.buffer, "utf-8", errors="replace", line_buffering=True)
    try:
        sys.exit(main())
    except (BackupError, OSError, sqlite3.Error) as e:
        log("失败：%s" % (e if isinstance(e, BackupError) else "%s errno=%s" % (type(e).__name__, getattr(e, "errno", None))))
        sys.exit(1)
