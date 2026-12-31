# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""Image and result URLs from documents, parse results and model replies never reach a private address,
not even through a redirect (dev-board#2624). Local servers only: `public.test` is a made-up public name."""
import io
import socket
import threading
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from types import SimpleNamespace
from unittest.mock import Mock

import pytest
import requests
import urllib3.util.connection
from PIL import Image

PUBLIC_NAME = 'public.test'
PUBLIC_IP = '203.0.113.10'  # TEST-NET-3: passes the address check; the test dials it on 127.0.0.1


def png_bytes():
    out = io.BytesIO()
    Image.new('RGB', (3, 2), 'red').save(out, format='PNG')
    return out.getvalue()


def zip_bytes():
    out = io.BytesIO()
    with zipfile.ZipFile(out, 'w') as z:
        z.writestr('full.md', '# secret')
    return out.getvalue()


class Server:
    """`routes` maps a path to (status, headers, body); every request is recorded in `seen`."""

    def __init__(self, routes):
        self.routes, self.seen = routes, []
        owner = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                owner.seen.append((self.path, dict(self.headers)))
                status, headers, body = owner.routes.get(self.path.split('?')[0], (404, {}, b''))
                self.send_response(status)
                for k, v in headers.items():
                    if k != 'X-No-Length':
                        self.send_header(k, v)
                if 'X-No-Length' in headers:
                    self.send_header('Connection', 'close')
                    self.close_connection = True
                elif 'Content-Length' not in headers:
                    self.send_header('Content-Length', str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        self.httpd = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        self.port = self.httpd.server_port
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()

    def close(self):
        self.httpd.shutdown()
        self.httpd.server_close()


@pytest.fixture
def net(monkeypatch):
    """`internal` stands for a LAN / loopback service; `public` is reached as http://public.test:<port>."""
    internal = Server({'/secret.png': (200, {'Content-Type': 'image/png'}, png_bytes()),
                       '/result.zip': (200, {}, zip_bytes()),
                       '/api/v4/extract-results/batch/b1': (200, {}, b'{"code":0,"data":{}}')})
    public = Server({'/img.png': (200, {'Content-Type': 'image/png'}, png_bytes())})
    dialed = []

    real_getaddrinfo = socket.getaddrinfo

    def getaddrinfo(host, port, *args, **kwargs):
        if host == PUBLIC_NAME:
            return [(socket.AF_INET, socket.SOCK_STREAM, 6, '', (PUBLIC_IP, port))]
        return real_getaddrinfo(host, port, *args, **kwargs)

    real_connect = urllib3.util.connection.create_connection

    def create_connection(address, *args, **kwargs):
        host, port = address
        dialed.append(host)
        if host in (PUBLIC_NAME, PUBLIC_IP):
            host = '127.0.0.1'
        return real_connect((host, port), *args, **kwargs)

    # the old code went through requests, which honours proxy variables: keep every request local
    for name in ('HTTP_PROXY', 'HTTPS_PROXY', 'ALL_PROXY', 'http_proxy', 'https_proxy', 'all_proxy'):
        monkeypatch.delenv(name, raising=False)
    monkeypatch.setenv('NO_PROXY', '*')
    monkeypatch.setattr(socket, 'getaddrinfo', getaddrinfo)
    monkeypatch.setattr(urllib3.util.connection, 'create_connection', create_connection)
    ns = SimpleNamespace(internal=internal, public=public, dialed=dialed,
                         private=lambda path: f'http://127.0.0.1:{internal.port}{path}',
                         pub=lambda path: f'http://{PUBLIC_NAME}:{public.port}{path}')

    def redirect(path, target, status=302):
        public.routes[path] = (status, {'Location': target}, b'')
        return ns.pub(path)
    ns.redirect = redirect
    yield ns
    internal.close()
    public.close()


# ---- call sites ------------------------------------------------------------------------------------

def download(url):
    from services.ai_service import AIService
    return AIService.download_image_from_url(url)


def caption(url):
    from services.file_parser_service import FileParserService
    service = FileParserService(mineru_token='', mineru_local_url='', provider_format='openai')
    service._get_openai_client = lambda: None
    return service._generate_single_caption(url)


def model_reply(content):
    from services.ai_providers.image.openai_provider import OpenAIImageProvider
    provider = OpenAIImageProvider('test-key', 'https://images.example/v1', 'test-model')
    provider.client = Mock()
    provider.client.chat.completions.create.return_value = {'choices': [{'message': {'role': 'assistant', 'content': content}}]}
    try:
        return provider.generate_image('a slide')
    except Exception:
        return None


@pytest.mark.parametrize('how', ['direct', 'redirect', 'redirect-chain', 'redirect-303', 'mapped-ipv6'])
def test_reference_image_download_never_reaches_private(net, how):
    url = {'direct': lambda: net.private('/secret.png'),
           'redirect': lambda: net.redirect('/r', net.private('/secret.png')),
           'redirect-chain': lambda: net.redirect('/r1', net.redirect('/r2', net.private('/secret.png'))),
           'redirect-303': lambda: net.redirect('/r', net.private('/secret.png'), 303),
           'mapped-ipv6': lambda: net.redirect('/r', f'http://[::ffff:127.0.0.1]:{net.internal.port}/secret.png'),
           }[how]()
    assert download(url) is None
    assert net.internal.seen == []


def test_reference_image_download_from_public_host_works_and_dials_the_checked_address(net):
    image = download(net.redirect('/r', net.pub('/img.png')))
    assert image.size == (3, 2)
    assert [p for p, _ in net.public.seen] == ['/r', '/img.png']
    # no second DNS lookup between the check and the connection: only the checked address is dialed
    assert net.dialed == [PUBLIC_IP, PUBLIC_IP]


@pytest.mark.parametrize('how', ['direct', 'redirect'])
def test_document_image_caption_never_reaches_private(net, how):
    url = net.private('/secret.png') if how == 'direct' else net.redirect('/r', net.private('/secret.png'))
    assert caption(url) == ''
    assert net.internal.seen == []


@pytest.mark.parametrize('how', ['direct', 'redirect'])
def test_parse_result_zip_never_reaches_private(net, how):
    from services.file_parser_service import FileParserService
    service = FileParserService(mineru_token='t', mineru_local_url='')
    url = net.private('/result.zip') if how == 'direct' else net.redirect('/r', net.private('/result.zip'))
    markdown, extract_id, error = service._download_markdown(url)
    assert markdown is None and error
    assert net.internal.seen == []


def test_parse_result_poll_never_follows_a_redirect_to_private(net):
    from services.file_parser_service import FileParserService
    net.redirect('/api/v4/extract-results/batch/b1', net.private('/api/v4/extract-results/batch/b1'))
    service = FileParserService(mineru_token='t', mineru_api_base=net.pub(''), mineru_local_url='')
    markdown, extract_id, error = service._poll_result('b1', max_wait_time=3)
    assert markdown is None and error
    assert net.internal.seen == []


@pytest.mark.parametrize('form', ['markdown', 'plain'])
@pytest.mark.parametrize('how', ['direct', 'redirect'])
def test_model_reply_image_url_never_reaches_private(net, form, how):
    url = net.private('/secret.png') if how == 'direct' else net.redirect('/r.png', net.private('/secret.png'))
    content = f'![image]({url})' if form == 'markdown' else f'here it is: {url}'
    assert model_reply(content) is None
    assert net.internal.seen == []


def test_model_reply_image_url_from_public_host_works(net):
    image = model_reply(f'![image]({net.pub("/img.png")})')
    assert image.size == (3, 2)


# ---- the fetcher itself ----------------------------------------------------------------------------

def test_authorization_is_dropped_when_a_redirect_leaves_the_origin(net):
    from utils import safe_fetch
    other = Server({'/img.png': (200, {}, png_bytes())})
    try:
        net.public.routes['/r'] = (302, {'Location': f'http://{PUBLIC_NAME}:{other.port}/img.png'}, b'')
        safe_fetch.fetch(net.pub('/r'), headers={'Authorization': 'Bearer k'}, max_bytes=1 << 20)
        assert net.public.seen[0][1].get('Authorization') == 'Bearer k'
        assert 'Authorization' not in other.seen[0][1]
    finally:
        other.close()


def test_redirect_count_is_capped(net):
    from utils import safe_fetch
    net.public.routes['/loop'] = (302, {'Location': '/loop'}, b'')
    with pytest.raises(requests.exceptions.TooManyRedirects):
        safe_fetch.fetch(net.pub('/loop'), max_bytes=1 << 20, max_redirects=3)
    assert len(net.public.seen) == 4


@pytest.mark.parametrize('declared', [True, False])
def test_body_size_is_capped(net, declared):
    from utils import safe_fetch
    # declared: Content-Length says 5000; undeclared: no length, the server streams until it closes
    net.public.routes['/big'] = (200, {} if declared else {'X-No-Length': '1'}, b'x' * 5000)
    with pytest.raises(safe_fetch.ResponseTooLargeError):
        safe_fetch.fetch(net.pub('/big'), max_bytes=1000)


@pytest.mark.parametrize('url', ['file:///etc/hosts', 'ftp://public.test/x.png', 'gopher://public.test/',
                                 'http://localhost/x', 'http://a.localhost./x', 'http:///x', 'http://[::1]:80/x'])
def test_refused_urls(url):
    from utils import safe_fetch
    with pytest.raises(safe_fetch.UnsafeURLError):
        safe_fetch.check_url(url)


@pytest.mark.parametrize('address', [
    '127.0.0.1', '127.255.0.1', '10.1.2.3', '172.16.0.1', '172.31.255.255', '192.168.1.1', '169.254.169.254',
    '169.254.170.2', '100.64.0.1', '100.100.100.200', '100.127.255.255', '0.0.0.0', '0.1.2.3', '192.0.0.192',
    '224.0.0.1', '239.255.255.250', '240.0.0.1', '255.255.255.255',
    '::', '::1', '::127.0.0.1', '::ffff:127.0.0.1', '::ffff:8.8.8.8', '::ffff:0:a00:1', 'fe80::1', 'fe80::1%en0',
    'fec0::1', 'fc00::1', 'fd00:ec2::254', 'ff02::1', '64:ff9b::7f00:1', '64:ff9b::a9fe:a9fe', '64:ff9b:1::1',
    '2002:7f00:1::', '2002:c0a8:101::1', 'not-an-ip',
])
def test_blocked_addresses(address):
    from utils import safe_fetch
    assert safe_fetch.is_blocked_address(address)


@pytest.mark.parametrize('address', ['8.8.8.8', '1.1.1.1', '203.0.113.10', '198.18.0.1', '100.63.255.255',
                                     '100.128.0.1', '172.32.0.1', '2001:4860:4860::8888', '64:ff9b::808:808',
                                     '2002:808:808::1'])
def test_public_addresses(address):
    from utils import safe_fetch
    assert not safe_fetch.is_blocked_address(address)


def test_one_private_answer_refuses_the_host(monkeypatch):
    from utils import safe_fetch
    monkeypatch.setattr(safe_fetch, '_resolve', lambda host, port: ['8.8.8.8', '192.168.0.1'])
    with pytest.raises(safe_fetch.UnsafeURLError):
        safe_fetch.check_url('https://mixed.test/x.png')
