# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""A local stand-in for one versioned OSS bucket: signatures, permissions, versions, multipart, lifecycle on a
virtual clock, and faults on request. Only what awd-inc-backup.py uses. Tests only.

Not proof of how the real service behaves: that is what the test bucket is for (README, "测试桶").
"""
import base64
import email.utils
import hashlib
import http.server
import socketserver
import threading
import urllib.parse
from xml.sax.saxutils import escape

DAY = 86400
XMLNS = ' xmlns="http://doc.oss-cn-hangzhou.aliyuncs.com"'  # the default namespace shown in the API reference

RULES = """<?xml version="1.0" encoding="UTF-8"?>
<LifecycleConfiguration{xmlns}>
  <Rule><ID>inc</ID><Prefix>{prefix}/</Prefix><Status>{status}</Status>
    <Expiration><Days>{expire}</Days></Expiration>
    <NoncurrentVersionExpiration><NoncurrentDays>{keep}</NoncurrentDays></NoncurrentVersionExpiration>
    <AbortMultipartUpload><Days>7</Days></AbortMultipartUpload></Rule>
  <Rule><ID>clean-markers</ID><Prefix></Prefix><Status>{status}</Status>
    <Expiration><ExpiredObjectDeleteMarker>true</ExpiredObjectDeleteMarker></Expiration></Rule>
</LifecycleConfiguration>"""


def rules(prefix="inc", expire=20, keep=4, status="Enabled"):
    return RULES.format(xmlns=XMLNS, prefix=prefix, expire=expire, keep=keep, status=status)


def next_midnight(ts):
    return -(-ts // DAY) * DAY


class Zeros:
    """A long run of zero bytes that takes no memory."""

    def __init__(self, n):
        self.n = n


class FakeOSS:
    def __init__(self, tool, bucket="synthetic-test"):
        self.tool, self.bucket, self.region = tool, bucket, "cn-test"
        self.time = 0.0
        self.prefix = "inc"    # the backup folder the identities are limited to
        self.objects = {}      # key -> versions, oldest first
        self.uploads = {}      # id -> {key, at, parts}
        self.lifecycle_xml = rules()
        self.expire, self.keep, self.lag = 20, 4, 0.0
        self.fault = None      # callable(identity, method, key, query) -> None | "drop" | "truncate" | "badcrc" | {header: value} | status
        self.log = []          # (identity, method, key, query, status)
        self.lengths = []      # (method, Content-Length as sent)
        self.serial = 0
        self.page = 999
        self.lock = threading.RLock()
        fake = self

        class Handler(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"
            disable_nagle_algorithm = True

            def log_message(self, *a):
                pass

            def handle_any(self):
                fake.handle(self)
            do_GET = do_PUT = do_POST = do_HEAD = do_DELETE = handle_any

        class Server(socketserver.ThreadingMixIn, socketserver.TCPServer):  # HTTPServer looks up the host name
            daemon_threads = True
            request_queue_size = 64

            def handle_error(self, *a):
                pass
        self.server = Server(("127.0.0.1", 0), Handler)
        self.endpoint = "http://127.0.0.1:%d" % self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever, args=(0.02,), daemon=True).start()

    def close(self):
        self.server.shutdown()
        self.server.server_close()

    # -- what each identity may do; mirrors the policies in README, "身份"

    def allowed(self, who, action, key):
        if who == "backup":
            return action == "PutObject" and key.startswith(self.prefix + "/")
        if who == "verify":
            return action in ("ListObjects", "ListObjectVersions", "GetBucketLifecycle") or (
                action == "GetObject" and key.startswith(self.prefix + "/snapshots/")
                and key.endswith(("/blobs.idx", "/DONE"))) or (
                action == "PutObject" and key == "inc-verify/heartbeat")
        if who == "heartbeat":  # the server's health check
            return action == "GetObject" and key == "inc-verify/heartbeat"
        if who == "restore":
            return action in ("ListObjects", "ListObjectVersions", "GetObject", "GetObjectVersion")
        return False

    @staticmethod
    def action(method, key, q):
        if not key:
            if method != "GET":
                return "PutBucketLifecycle" if "lifecycle" in q else "PutBucket"
            return "ListObjectVersions" if "versions" in q else "GetBucketLifecycle" if "lifecycle" in q else "ListObjects"
        if method in ("GET", "HEAD"):
            return "GetObjectVersion" if "versionId" in q else "GetObject"
        if method == "DELETE":
            return "AbortMultipartUpload" if "uploadId" in q else "DeleteObjectVersion" if "versionId" in q else "DeleteObject"
        return "PutObject"

    # -- requests

    def handle(self, h):
        url = urllib.parse.urlsplit(h.path)
        key = urllib.parse.unquote(url.path)[1:]
        q = dict(urllib.parse.parse_qsl(url.query, keep_blank_values=True))
        length = int(h.headers.get("Content-Length") or 0)
        body = h.rfile.read(length)
        who = self.authenticate(h, key, url.query)
        fault = self.fault(who, h.command, key, q) if self.fault else None
        if fault == "drop":
            self.log.append((who, h.command, key, q, 0))
            h.close_connection = True
            return
        if isinstance(fault, int):
            status, headers, out = fault, {}, b"<Error><Code>Injected</Code></Error>"
        elif not who:
            status, headers, out = 403, {}, b"<Error><Code>SignatureDoesNotMatch</Code></Error>"
        elif not self.allowed(who, self.action(h.command, key, q), key):
            status, headers, out = 403, {}, b"<Error><Code>AccessDenied</Code></Error>"
        else:
            with self.lock:
                status, headers, out = self.serve(h, key, q, body)
        if fault == "badcrc" and "x-oss-hash-crc64ecma" in headers:
            headers["x-oss-hash-crc64ecma"] = str(int(headers["x-oss-hash-crc64ecma"]) ^ 1)
        if isinstance(fault, dict):
            headers.update(fault)
        self.log.append((who, h.command, key, q, status))
        self.lengths.append((h.command, h.headers.get("Content-Length")))
        n = out.n if isinstance(out, Zeros) else len(out)
        h.send_response(status)
        for k, v in headers.items():
            h.send_header(k, v)
        h.send_header("Content-Length", str(n))
        h.end_headers()
        if h.command == "HEAD":
            return
        if fault == "truncate":
            h.wfile.write(out[:n // 2])
            h.close_connection = True
        elif isinstance(out, Zeros):
            chunk = b"\0" * (1 << 20)
            while n:
                h.wfile.write(chunk[:min(n, 1 << 20)])
                n -= min(n, 1 << 20)
        else:
            h.wfile.write(out)

    def authenticate(self, h, key, raw_query):
        """Recomputes the signature from what arrived; the signing code itself is pinned by OSS's documented example."""
        try:
            fields = dict(p.split("=", 1) for p in h.headers["Authorization"].split(" ", 1)[1].split(","))
            ak, date, region, _, _ = fields["Credential"].split("/")
            stamp = h.headers["x-oss-date"]
            query = [(urllib.parse.unquote(k), urllib.parse.unquote(v) if eq else None)
                     for k, eq, v in (p.partition("=") for p in raw_query.split("&") if p)]
            headers = {k.lower(): v for k, v in h.headers.items()}
            want = self.tool.sign_v4(h.command, "/%s/%s" % (self.bucket, key), query, headers,
                                     "secret-" + ak, self.region, stamp)
            if fields["Signature"] == want and region == self.region and date == stamp[:8] and \
                    abs(self.tool.snap_time(stamp) - self.time) < 900:
                return ak
        except (KeyError, ValueError, AttributeError, TypeError, IndexError):
            pass
        return None

    def serve(self, h, key, q, body):
        if not key:
            if "versions" in q:
                return 200, {}, self.list_versions(q)
            return 200, {}, self.lifecycle_xml.encode()
        if h.command == "PUT":
            md5 = h.headers.get("Content-MD5")
            if md5 and md5 != base64.b64encode(hashlib.md5(body).digest()).decode():
                return 400, {}, b"<Error><Code>InvalidDigest</Code></Error>"
            etag = hashlib.md5(body).hexdigest().upper()
            stored = Zeros(len(body)) if len(body) > 1 << 20 and not body.strip(b"\0") else body
            crc = self.tool.crc64(body)
            if "uploadId" in q:
                if q["uploadId"] not in self.uploads:
                    return 404, {}, b"<Error><Code>NoSuchUpload</Code></Error>"
                self.uploads[q["uploadId"]]["parts"][int(q["partNumber"])] = (etag, stored)
            else:
                self.put(key, stored, etag, crc)
            return 200, {"ETag": '"%s"' % etag, "x-oss-hash-crc64ecma": str(crc)}, b""
        if h.command == "POST" and "uploads" in q:
            self.serial += 1
            uid = "U%06d" % self.serial
            self.uploads[uid] = {"key": key, "at": self.time, "parts": {}}
            return 200, {}, ("<InitiateMultipartUploadResult%s><UploadId>%s</UploadId></InitiateMultipartUploadResult>" % (XMLNS, uid)).encode()
        if h.command == "POST" and "uploadId" in q:
            up = self.uploads.pop(q["uploadId"], None)
            if not up:
                return 404, {}, b"<Error><Code>NoSuchUpload</Code></Error>"
            listed = [(int(p.findtext("PartNumber")), p.findtext("ETag").strip('"'))
                      for p in self.tool.ET.fromstring(body).iter("Part")]
            if listed != sorted((n, e) for n, (e, _) in up["parts"].items()):
                return 400, {}, b"<Error><Code>InvalidPart</Code></Error>"
            crc = 0
            data = [up["parts"][n][1] for n, _ in listed]
            for d in data:
                crc = self.tool.crc64(b"\0" * d.n if isinstance(d, Zeros) else d, crc)
            joined = Zeros(sum(d.n for d in data)) if all(isinstance(d, Zeros) for d in data) else \
                b"".join(b"\0" * d.n if isinstance(d, Zeros) else d for d in data)
            etag = "%s-%d" % (hashlib.md5("".join(e for _, e in listed).encode()).hexdigest().upper(), len(listed))
            self.put(key, joined, etag, crc)
            return 200, {"ETag": '"%s"' % etag, "x-oss-hash-crc64ecma": str(crc)}, \
                ("<CompleteMultipartUploadResult%s><ETag>&quot;%s&quot;</ETag></CompleteMultipartUploadResult>" % (XMLNS, etag)).encode()
        versions = self.objects.get(key, [])
        found = [v for v in versions if v["id"] == q["versionId"]] if "versionId" in q else versions[-1:]
        if not found or found[0]["marker"]:
            return 404, {}, b"<Error><Code>NoSuchKey</Code></Error>"
        return 200, {"ETag": '"%s"' % found[0]["etag"],
                     "Last-Modified": email.utils.formatdate(found[0]["mtime"], usegmt=True)}, found[0]["data"]

    def put(self, key, data, etag=None, crc=None, marker=False):
        with self.lock:
            self.serial += 1
            old = self.objects.setdefault(key, [])
            if old:
                old[-1]["since"] = self.time
            size = data.n if isinstance(data, Zeros) else len(data)
            old.append({"id": "V%06d" % self.serial, "data": data, "size": size, "mtime": self.time, "marker": marker,
                        "etag": etag or hashlib.md5(data if isinstance(data, bytes) else b"").hexdigest().upper()})

    def list_versions(self, q):
        rows = [(k, v, v is vs[-1]) for k, vs in sorted(self.objects.items()) if k.startswith(q.get("prefix", ""))
                for v in reversed(vs)]
        if "key-marker" in q:
            ids = [(k, v["id"]) for k, v, _ in rows]
            rows = rows[ids.index((q["key-marker"], q["version-id-marker"])) + 1:]
        limit = min(int(q["max-keys"]), self.page)
        page, more = rows[:limit], len(rows) > limit
        out = ["<ListVersionsResult%s><IsTruncated>%s</IsTruncated>" % (XMLNS, str(more).lower())]
        if more:
            out.append("<NextKeyMarker>%s</NextKeyMarker><NextVersionIdMarker>%s</NextVersionIdMarker>" % (
                urllib.parse.quote(page[-1][0]), page[-1][1]["id"]))
        for k, v, latest in page:
            tag = "DeleteMarker" if v["marker"] else "Version"
            out.append("<%s><Key>%s</Key><VersionId>%s</VersionId><IsLatest>%s</IsLatest><LastModified>%s</LastModified>" % (
                tag, escape(urllib.parse.quote(k)), v["id"], str(latest).lower(), self.tool.iso(v["mtime"])[:-1] + ".000Z"))
            if not v["marker"]:
                out.append("<ETag>&quot;%s&quot;</ETag><Size>%d</Size>" % (v["etag"], v["size"]))
            out.append("</%s>" % tag)
        return ("".join(out) + "</ListVersionsResult>").encode()

    # -- lifecycle: each stage is rounded up to midnight UTC, then waits `lag` days

    def run_lifecycle(self):
        if ">Disabled<" in self.lifecycle_xml:
            return
        wait = self.lag * DAY
        with self.lock:
            for key, vs in list(self.objects.items()):
                last = vs[-1]
                if not last["marker"] and self.time >= next_midnight(last["mtime"] + self.expire * DAY) + wait:
                    self.put(key, b"", marker=True)
                vs[:] = [v for v in vs if v is vs[-1] or
                         self.time < next_midnight(v["since"] + self.keep * DAY) + wait]
                if len(vs) == 1 and vs[0]["marker"]:
                    del self.objects[key]
            for uid in [u for u, v in self.uploads.items() if self.time >= next_midnight(v["at"] + 7 * DAY) + wait]:
                del self.uploads[uid]
