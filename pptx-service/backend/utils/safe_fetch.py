# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""
GET a URL that came from untrusted data (a document, a parse result, a model reply) without
letting it reach this machine or its network.

The service runs on the user's computer, so an image link in a document could otherwise make it
request the user's router, a NAS, a local admin port or a cloud metadata endpoint, and the reply
would flow into later processing.

Rules, applied to the first request and to every redirect hop:
- only http and https;
- the host is resolved once and every address must be public: loopback, private, link-local,
  CGNAT, multicast, unspecified, reserved, IPv4-mapped / IPv4-compatible IPv6 and cloud metadata
  addresses are refused (one bad address in the answer refuses the whole host);
- the connection goes to an address that was checked, never through a second DNS lookup
  (TLS still verifies the certificate against the host name);
- redirects are followed by hand, at most ``max_redirects``; caller headers (such as an
  Authorization header) are dropped once a redirect leaves the original origin;
- the body is capped at ``max_bytes`` after decompression, and the whole fetch at ``timeout`` seconds.

Errors subclass ``requests.exceptions.RequestException`` so existing ``except`` clauses keep working.
Requests go out directly, not through HTTP(S)_PROXY settings.
"""
import ipaddress
import socket
import time
from urllib.parse import urljoin, urlsplit

import certifi
import requests
import urllib3
from urllib3.exceptions import ConnectTimeoutError, NewConnectionError

IMAGE_MAX_BYTES = 20 * 1024 * 1024
DEFAULT_MAX_REDIRECTS = 5
_REDIRECT_STATUSES = {301, 302, 303, 307, 308}
_CHUNK = 64 * 1024


class UnsafeURLError(requests.exceptions.RequestException):
    """The URL (or a redirect target) points somewhere we refuse to go."""


class ResponseTooLargeError(requests.exceptions.RequestException):
    """The body is larger than the caller's cap."""


_BLOCKED_V4 = [ipaddress.ip_network(n) for n in (
    '0.0.0.0/8',        # "this network"; some systems connect it to the local machine
    '10.0.0.0/8',
    '100.64.0.0/10',    # CGNAT; also Alibaba Cloud metadata 100.100.100.200
    '127.0.0.0/8',
    '169.254.0.0/16',   # link-local; AWS / GCP / Azure / Tencent metadata 169.254.169.254
    '172.16.0.0/12',
    '192.0.0.0/24',     # IETF protocol assignments; Oracle Cloud metadata 192.0.0.192
    '192.168.0.0/16',
    '224.0.0.0/4',      # multicast
    '240.0.0.0/4',      # reserved and broadcast
)]
# 198.18.0.0/15 is left open on purpose: proxy tools in fake-IP mode resolve every public name there.

_BLOCKED_V6 = [ipaddress.ip_network(n) for n in (
    '::/128',           # unspecified
    '::1/128',          # loopback
    '::/96',            # IPv4-compatible (deprecated)
    '::ffff:0:0/96',    # IPv4-mapped
    '::ffff:0:0:0/96',  # IPv4-translated
    '64:ff9b:1::/48',   # local-use NAT64 (RFC 8215)
    'fc00::/7',         # unique local; AWS IPv6 metadata fd00:ec2::254
    'fe80::/10',        # link-local
    'fec0::/10',        # site-local (deprecated)
    'ff00::/8',         # multicast
)]
_NAT64 = ipaddress.ip_network('64:ff9b::/96')
_6TO4 = ipaddress.ip_network('2002::/16')

_METADATA_ADDRESSES = {ipaddress.ip_address(a) for a in (
    '169.254.169.254', '169.254.170.2', '100.100.100.200', '192.0.0.192', 'fd00:ec2::254',
)}


def is_blocked_address(address) -> bool:
    """True when ``address`` (str or ipaddress object) is not a public unicast address."""
    try:
        ip = ipaddress.ip_address(str(address).split('%', 1)[0])
    except ValueError:
        return True
    if ip in _METADATA_ADDRESSES:
        return True
    if ip.version == 4:
        return any(ip in net for net in _BLOCKED_V4)
    if any(ip in net for net in _BLOCKED_V6):
        return True
    # NAT64 and 6to4 carry the real IPv4 target inside; public targets stay reachable (DNS64 networks)
    if ip in _NAT64:
        return is_blocked_address(ipaddress.IPv4Address(ip.packed[12:]))
    if ip in _6TO4:
        return is_blocked_address(ipaddress.IPv4Address(ip.packed[2:6]))
    return False


def _resolve(host: str, port: int) -> list:
    infos = socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)
    addresses = []
    for info in infos:
        address = info[4][0].split('%', 1)[0]
        if address not in addresses:
            addresses.append(address)
    return addresses


def check_url(url: str):
    """Validate one hop. Returns ``(scheme, host, port, addresses)``; raises ``UnsafeURLError``."""
    try:
        parts = urlsplit(url)
        port = parts.port
    except ValueError:
        raise UnsafeURLError(f'malformed URL: {url!r}')
    scheme = (parts.scheme or '').lower()
    if scheme not in ('http', 'https'):
        raise UnsafeURLError(f'only http/https URLs are allowed: {url!r}')
    host = (parts.hostname or '').rstrip('.')
    if not host:
        raise UnsafeURLError(f'URL has no host: {url!r}')
    if host == 'localhost' or host.endswith('.localhost'):
        raise UnsafeURLError(f'refusing to fetch internal address (host {host!r})')
    port = port or (443 if scheme == 'https' else 80)
    try:
        addresses = _resolve(host, port)
    except (OSError, UnicodeError) as e:
        raise UnsafeURLError(f'cannot resolve host {host!r}: {e}')
    if not addresses:
        raise UnsafeURLError(f'cannot resolve host {host!r}')
    for address in addresses:
        if is_blocked_address(address):
            raise UnsafeURLError(f'refusing to fetch internal or private address (host {host!r})')
    return scheme, host, port, addresses


def _request_target(url: str) -> str:
    parts = urlsplit(url)
    return (parts.path or '/') + (f'?{parts.query}' if parts.query else '')


def _open(scheme, host, port, address, url, headers, remaining):
    """One GET to ``address`` (already checked) with Host / SNI / certificate check for ``host``."""
    timeout = urllib3.Timeout(connect=remaining, read=remaining)
    if scheme == 'https':
        pool = urllib3.HTTPSConnectionPool(
            address, port, timeout=timeout, retries=False, maxsize=1,
            cert_reqs='CERT_REQUIRED', ca_certs=certifi.where(), server_hostname=host)
    else:
        pool = urllib3.HTTPConnectionPool(address, port, timeout=timeout, retries=False, maxsize=1)
    default_port = 443 if scheme == 'https' else 80
    host_header = f'[{host}]' if ':' in host else host
    if port != default_port:
        host_header = f'{host_header}:{port}'
    request_headers = {'Host': host_header, **(headers or {})}
    try:
        response = pool.urlopen('GET', _request_target(url), headers=request_headers,
                                redirect=False, retries=False, preload_content=False,
                                assert_same_host=False)
    except BaseException:
        pool.close()
        raise
    return pool, response


def fetch(url: str, *, max_bytes: int, headers: dict = None, timeout: float = 30,
          max_redirects: int = DEFAULT_MAX_REDIRECTS) -> bytes:
    """GET ``url`` under the rules in the module docstring and return the body."""
    deadline = time.monotonic() + timeout
    origin = None
    current = url
    for _hop in range(max_redirects + 1):
        scheme, host, port, addresses = check_url(current)
        if origin is None:
            origin = (scheme, host, port)
        elif (scheme, host, port) != origin:
            headers = None
        pool = response = None
        last_error = None
        for address in addresses:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise requests.exceptions.Timeout(f'fetch timed out: {url!r}')
            try:
                pool, response = _open(scheme, host, port, address, current, headers, remaining)
                break
            except (NewConnectionError, ConnectTimeoutError) as e:
                last_error = e
            except urllib3.exceptions.HTTPError as e:
                raise requests.exceptions.ConnectionError(str(e))
        if response is None:
            raise requests.exceptions.ConnectionError(str(last_error))
        try:
            if response.status in _REDIRECT_STATUSES:
                location = response.headers.get('Location')
                if not location:
                    raise requests.exceptions.HTTPError(f'{response.status} redirect without Location')
                current = urljoin(current, location)
                continue
            if response.status >= 400:
                raise requests.exceptions.HTTPError(f'{response.status} error for {current!r}')
            declared = response.headers.get('Content-Length')
            if declared and declared.isdigit() and int(declared) > max_bytes:
                raise ResponseTooLargeError(f'response is {declared} bytes, limit {max_bytes}')
            body = bytearray()
            try:
                for chunk in response.stream(_CHUNK, decode_content=True):
                    body += chunk
                    if len(body) > max_bytes:
                        raise ResponseTooLargeError(f'response exceeds {max_bytes} bytes')
                    if time.monotonic() > deadline:
                        raise requests.exceptions.Timeout(f'fetch timed out: {url!r}')
            except urllib3.exceptions.HTTPError as e:
                raise requests.exceptions.ConnectionError(str(e))
            return bytes(body)
        finally:
            response.release_conn()
            response.close()
            pool.close()
    raise requests.exceptions.TooManyRedirects(f'more than {max_redirects} redirects: {url!r}')
