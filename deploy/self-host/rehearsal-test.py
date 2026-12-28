#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
"""演练模式的试用脚本，由 `awd-host.sh try` 运行。

第一次运行：注册一个账号，走一遍登录、加载项、AI、手机中转、案件库、客户门户，并留下数据。
以后再运行：确认同一个账号、令牌和数据都还在。升级、恢复、重启之后各运行一次，就知道有没有丢东西。
"""
import hashlib, json, os, re, socket, ssl, subprocess, sys, tempfile, time, urllib.error, urllib.request, uuid

WWW, CLOUD, CASE = (os.environ[k] for k in ('WWW_HOST', 'CLOUD_HOST', 'CASE_HOST'))
CA = os.environ.get('CA_FILE') or None
STATE = '/var/lib/aiworkdeck/rehearsal/state.json'
SMS_LOG = '/var/lib/aiworkdeck/rehearsal/requests.log'
PHONE, PASSWORD = '13900000001', 'Rehearsal-2026!'

_lookup = socket.getaddrinfo   # 自己的域名都在本机，不依赖外部解析
socket.getaddrinfo = lambda host, *a, **k: _lookup('127.0.0.1' if host in (WWW, CLOUD, CASE) else host, *a, **k)
context = ssl.create_default_context(cafile=CA)
failed = []


def check(name, ok, detail=''):
    print(('通过  ' if ok else '失败  ') + name + ('' if ok else f'\n      {str(detail)[:300]}'))
    if not ok:
        failed.append(name)
    return ok


def call(method, url, body=None, headers=None, raw=False):
    headers = dict(headers or {})
    if isinstance(body, dict):
        body = json.dumps(body).encode()
        headers.setdefault('Content-Type', 'application/json')
    request = urllib.request.Request(url, data=body, method=method, headers=headers)
    try:
        response = urllib.request.urlopen(request, timeout=60, context=context)
    except urllib.error.HTTPError as error:
        response = error
    except OSError as error:
        return 0, {}, str(error)
    data = response.read()
    if not raw:
        try:
            data = json.loads(data)
        except ValueError:
            data = data.decode('utf-8', 'replace')
    return response.status, response.headers, data


def form(fields, name, data):
    mark = uuid.uuid4().hex
    parts = [f'--{mark}\r\nContent-Disposition: form-data; name="{k}"\r\n\r\n{v}\r\n'.encode() for k, v in fields.items()]
    parts.append(f'--{mark}\r\nContent-Disposition: form-data; name="file"; filename="{name}"\r\n\r\n'.encode() + data + f'\r\n--{mark}--\r\n'.encode())
    return b''.join(parts), {'Content-Type': f'multipart/form-data; boundary={mark}'}


def git(folder, *args):
    config = ['-c', f'http.curloptResolve={CASE}:443:127.0.0.1', '-c', 'user.name=rehearsal', '-c', 'user.email=rehearsal@example.invalid']
    if CA:
        config += ['-c', f'http.sslCAInfo={CA}']
    return subprocess.run(['git', *config, *args], cwd=folder, capture_output=True, text=True)


def ask_ai(state):
    session = {'X-Session-Id': state['cloud']}
    _, _, issued = call('POST', f'https://{CLOUD}/api/agent/conversations', {'projectId': state['cloudProject']}, session)
    conversation = issued.get('conversationId') if isinstance(issued, dict) else None
    trust = ['--cacert', CA] if CA else []
    stream = subprocess.Popen(['curl', '-sN', '--max-time', '30', *trust, '--resolve', f'{CLOUD}:443:127.0.0.1', '-H', f"X-Session-Id: {state['cloud']}",
                               f'https://{CLOUD}/api/agent/connect/{conversation}'], stdout=subprocess.PIPE)
    time.sleep(2)
    _, _, reply = call('POST', f'https://{CLOUD}/api/agent/chat', {'projectId': state['cloudProject'], 'conversationId': conversation, 'message': '你好',
                                                                  'agentMode': 'ask', 'clientHost': 'word', 'clientCapability': 'office'}, session)
    text = stream.communicate()[0].decode('utf-8', 'replace')
    check('加载项里向 AI 提问（云后端 → 官网 → 模型）', '模拟回答' in text, f'{reply} {text[-200:]}')


def create():
    s = {}
    status, _, body = call('POST', f'https://{WWW}/api/auth/sms-login/send-code', {'phone': PHONE})
    if not check('发送短信验证码', status == 200, body):
        return None
    time.sleep(1)
    code = re.findall(rf'^SMS {PHONE} .*"code": ?"(\d+)"', open(SMS_LOG).read(), re.M)[-1]
    status, _, body = call('POST', f'https://{WWW}/api/auth/sms-login/verify', {'phone': PHONE, 'code': code})
    check('用验证码注册', status == 200 and 'setupToken' in body, status)
    status, _, body = call('POST', f'https://{WWW}/api/auth/password/setup', {'setupToken': body.get('setupToken'), 'password': PASSWORD})
    check('设置密码', status == 200, body)
    status, _, body = call('POST', f'https://{WWW}/api/auth/exchange-key', {'account': PHONE, 'password': PASSWORD, 'deviceName': 'rehearsal'})
    if not check('桌面端登录', status == 200 and 'key' in body, status):
        return None
    s['key'], s['account'] = body['key'], body['user']['id']

    status, _, body = call('POST', f'https://{CLOUD}/api/auth/account-login', {'account': PHONE, 'password': PASSWORD})
    if not check('Office 加载项登录', isinstance(body, dict) and body.get('code') == 0, body):
        return None
    s['cloud'] = body['data']['token']
    session = {'X-Session-Id': s['cloud']}
    _, _, body = call('POST', f'https://{CLOUD}/api/projects', {'name': '演练项目', 'projectType': 'BLANK'}, session)
    check('云端新建项目', isinstance(body, dict) and body.get('id'), body)
    s['cloudProject'] = body.get('id')
    call('PUT', f'https://{CLOUD}/api/mobile/projects', {'deviceId': 'rehearsal', 'deviceName': '演练电脑', 'projects': [{'key': 'p1', 'name': '演练案卷', 'owned': True}]}, session)
    photo = os.urandom(300_000)
    body, headers = form({'deviceId': 'rehearsal', 'projectKey': 'p1', 'clientMediaId': str(uuid.uuid4()), 'fileName': '现场.jpg', 'mediaType': 'image'}, 'a.jpg', photo)
    _, _, body = call('POST', f'https://{CLOUD}/api/mobile/media', body, {**session, **headers})
    check('手机上传照片到中转', isinstance(body, dict) and body.get('code') == 0, body)
    s['photo'], s['photoHash'] = body.get('id'), hashlib.sha256(photo).hexdigest()

    _, _, body = call('POST', f'https://{CASE}/api/auth/awdk-login', {'key': s['key'], 'deviceName': 'rehearsal'})
    if not check('案件库登录', isinstance(body, dict) and body.get('code') == 0, body):
        return None
    s['case'] = body['data']['token']
    session = {'X-Session-Id': s['case']}
    _, _, body = call('POST', f'https://{CASE}/api/projects', {'name': '演练案卷', 'projectType': 'BLANK'}, session)
    s['caseProject'] = body.get('id')
    call('POST', f"https://{CASE}/api/projects/{s['caseProject']}/version/prepare-remote", {}, session)
    with tempfile.TemporaryDirectory() as folder:
        git(folder, 'init', '-q', '-b', 'main')
        content = os.urandom(2_000_000)
        with open(f'{folder}/合同.docx', 'wb') as file:
            file.write(content)
        git(folder, 'add', '.')
        git(folder, 'commit', '-qm', 'rehearsal')
        result = git(folder, 'push', '-q', f"https://u:{s['case']}@{CASE}/git/{s['caseProject']}.git", 'HEAD:refs/heads/main')
        check('把案卷推送到案件库', result.returncode == 0, result.stderr.replace(s['case'], '***'))
        s['commit'], s['fileHash'] = git(folder, 'rev-parse', 'HEAD').stdout.strip(), hashlib.sha256(content).hexdigest()
    _, _, body = call('POST', f"https://{CASE}/api/projects/{s['caseProject']}/invite/client", {'clientName': '演练客户'}, session)
    check('生成客户访问码', isinstance(body, dict) and body.get('code') == 0, body)
    s['clientCode'] = (body.get('data') or {}).get('accessCode')
    return s


def verify(s):
    status, _, body = call('GET', f'https://{WWW}/api/account/me', headers={'Authorization': f"Bearer {s['key']}"})
    check('原来的账号和登录状态还在', status == 200 and body.get('accountId') == s['account'], body)
    status, _, _ = call('POST', f'https://{WWW}/api/auth/login', {'account': PHONE, 'password': PASSWORD})
    check('原来的密码能登录', status == 200, status)
    session = {'X-Session-Id': s['cloud']}
    _, _, body = call('GET', f'https://{CLOUD}/api/projects/my', headers=session)
    check('云端项目还在', any(p.get('id') == s['cloudProject'] for p in body) if isinstance(body, list) else False, body)
    _, _, photo = call('GET', f"https://{CLOUD}/api/mobile/inbox/{s['photo']}/content", headers=session, raw=True)
    check('中转里的照片逐字节一致', isinstance(photo, bytes) and hashlib.sha256(photo).hexdigest() == s['photoHash'])
    with tempfile.TemporaryDirectory() as folder:
        result = git(folder, 'clone', '-q', '-b', 'main', f"https://u:{s['case']}@{CASE}/git/{s['caseProject']}.git", 'copy')
        same = result.returncode == 0 and git(f'{folder}/copy', 'rev-parse', 'HEAD').stdout.strip() == s['commit'] \
            and hashlib.sha256(open(f'{folder}/copy/合同.docx', 'rb').read()).hexdigest() == s['fileHash']
        check('案件库里的案卷和历史一致', same, result.stderr.replace(s['case'], '***'))


state = json.load(open(STATE)) if os.path.exists(STATE) else None
if state is None:
    state = create()
    if state:
        with open(STATE, 'w') as file:
            json.dump(state, file)
        os.chmod(STATE, 0o600)
if state:
    verify(state)
    _, _, answer = call('POST', f'https://{CASE}/api/auth/client-login', {'accessCode': state['clientCode'], 'displayName': '演练客户'})
    check('客户用访问码进入门户', isinstance(answer, dict) and answer.get('code') == 0, answer)
    ask_ai(state)
print('\n' + ('全部通过' if not failed else f'有 {len(failed)} 项失败'))
sys.exit(1 if failed else 0)
