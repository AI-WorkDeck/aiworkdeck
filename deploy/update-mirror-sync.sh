#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
# update-mirror-sync.sh — 把最新 GitHub Release 的产物同步到官网镜像
# （增量更新设计 §5.2）。在官网 ECS（地址见私有手册 EXTERNAL_SERVICES.md）上运行：发版后手动执行，
# 或挂 cron 每小时一次（幂等，asset 未变时只做 HEAD 级比对开销）。
#
# 同步两类产物：
#   1. 补丁产物 patch-*.tar.gz + manifest.json(.sig) → $WEB_ROOT/assets/（应用内增量更新）
#   2. 安装包 .dmg / .exe → $WEB_ROOT/installers/ + latest.json（官网下载直链，
#      大陆用户打不开 GitHub，官网必须自己发包；留最新两版，更老的同步后清掉——
#      为什么不是只留一版见 prune_old_installers 的注释）
#
#   bash deploy/update-mirror-sync.sh
#
# nginx 侧已配好（www.aiworkdeck.com.conf 的 `location ^~ /update/desktop/`，
# root /www/wwwroot，与 /lowa-engine/ 同款）：manifest no-cache、assets/ immutable、
# .sh/.py 一律 deny。前缀必须用 ^~ ——否则请求落到 Next.js 被 i18n middleware
# 重定向成 /zh/update/...（实测 307）。
# manifest.json 最后原子替换（先 assets 后 manifest，客户端不会拿到指向
# 尚未就位 asset 的清单）。

set -euo pipefail

REPO="${REPO:-AI-WorkDeck/aiworkdeck}"
WEB_ROOT="${WEB_ROOT:-/www/wwwroot/update/desktop}"
# 不能用 releases/latest：它是仓库级「最新」，native pack 的 release
# （tag pack-*-v*，见 pack-release.yml）也算数。2026-08-19 实测：pack 上架后到
# 下一个应用版发布前的 2.5 小时里，releases/latest 一直返回 pack release，
# 本脚本连挂三轮 cron（pack 带 manifest.json 却没有 .sig，mv 直接炸），
# 镜像停更、官网 /start 发旧版。改为列出 releases 后只认 tag 形如 v<数字> 的
# 正式应用版。per_page=15 足够：应用版最密一天三发，15 条怎么也罩得住。
API="${API:-https://api.github.com/repos/${REPO}/releases?per_page=15}"  # overridable for tests only

# 回调官网 revalidate 端点用的配置（AWD_REVALIDATE_URLS / AWD_REVALIDATE_TOKEN）。
# 不能放 WEB_ROOT 下：nginx 那个 location 只 deny .sh/.py，其它文件名公网可下载。
if [ -f /etc/aiworkdeck/mirror-sync.env ]; then . /etc/aiworkdeck/mirror-sync.env; fi

# latest.json 落地后回调官网，立即作废 /start 下载链的 fetch 缓存
# （官网仓 app/api/revalidate-release，tag 'latest-release'）。没配置就跳过；
# 回调失败只记日志——官网自身 revalidate:300 兜底，最迟 5 分钟自愈。
notify_website() {
  [ -n "${AWD_REVALIDATE_URLS:-}" ] || return 0
  local u
  for u in $AWD_REVALIDATE_URLS; do
    if curl -sf -m 10 -X POST -H "authorization: Bearer ${AWD_REVALIDATE_TOKEN:-}" "$u" >/dev/null; then
      echo "[mirror-sync] revalidate 回调成功: $u"
    else
      echo "[mirror-sync] revalidate 回调失败（忽略，页面最迟 5 分钟自行刷新）: $u" >&2
    fi
  done
}

# ---- OSS 直传（dev-board#290）------------------------------------------------
# 官网下载直链走 dl.aiworkdeck.com（阿里云 CDN，源站 awd-downloads 桶）；ECS 只当
# 同步中转，出口带宽不再扛 GB 级下载。凭证与端点在 /etc/aiworkdeck/mirror-sync.env
# （DOWNLOADS_OSS_*，RAM 子用户 awd-downloads-sync 仅有该桶权限），走内网 endpoint 免流量费。
# 顺序红线：**必须在 latest.json 落地之前把安装包推上 OSS**——官网按 latest.json 渲染
# dl 直链，文件晚于清单就位就是用户点下载 404。推失败则本次不换 latest.json（不发半套）。
#
# 桶里只传有变化的文件（oss_mirror 的 push），规则：
#   - 每传完一个文件，把它在桶里的修改时间、大小、ETag 和内容的 SHA-256 记进 $STATE_DIR/state.json；
#     下一轮三样都没变、服务器上的文件也没变，就不传。
#   - 服务器上的文件变了 = 发新版，照常传；桶里的变了 = 与记录不一致：先另存桶里那份到
#     $STATE_DIR/replaced/，再重传、取回比对，并告警。存不下来也重传，告警里写明。
#   - 上传前先验更新清单的签名（与桌面端同一把公钥、同一种签名：对 manifest.json 原始字节的 Ed25519），
#     再拿清单核文件的大小与 SHA-256。对不上就不传，告警。
#     清单每条版本线只列一个版本，同一条线发了新版，留着的上一版就不在里面了：
#     上一版按它当时验过的记录核；没有记录就去取那一版 Release 自己的清单，同样先验签。
#   - latest.json 不在清单里，另按 check_latest 核；不过就不传，桶里保留原来的。
#   - 没有记录时（第一次运行、记录丢了）把桶里那份取回来比内容：和核过的本地文件一样就补记录、不传；
#     不一样按「与记录不一致」处理，告警里注明是首次；桶里没有就正常传。
# 版本往回退默认不放行。确实要退，由人在服务器上跑一次（只放行写明的那个版本，记进 downgrades.log）：
#   ALLOW_DOWNGRADE_TO=0.99.0 FORCE=1 bash update-mirror-sync.sh
# 告警走本机拨测脚本的邮件和短信（SITE_PROBE）；没发出去的留在记录里，下一轮再发。
STATE_DIR="${STATE_DIR:-/var/lib/awd-mirror-sync}"  # 不能放 WEB_ROOT 下，那里公网可下载
SITE_PROBE="${SITE_PROBE:-/usr/local/sbin/site-probe.py}"
# brand/aiworkdeck/keys/ 下更新公钥的内容，一行一把；服务器上只有本文件，所以写在这里
UPDATE_PUBKEYS="${UPDATE_PUBKEYS:-MCowBQYDK2VwAyEARzNmFaY6rOsiGPnduwi+O09OROxpYidwiQNLUXksFMs=}"

oss_mirror() { # push <latest.json> <manifest 所在目录> <releases.json> | prune
  mkdir -p "$STATE_DIR" && chmod 700 "$STATE_DIR" || return 1
  # 凭证走 0600 的配置文件，不进命令行；放 $TMP，脚本退出时一起删
  local conf="$TMP/ossutil.conf" rc=0
  (umask 077; printf '[Credentials]\nlanguage=EN\nendpoint=%s\naccessKeyID=%s\naccessKeySecret=%s\n' \
    "$DOWNLOADS_OSS_ENDPOINT" "$DOWNLOADS_OSS_AK_ID" "$DOWNLOADS_OSS_AK_SECRET" > "$conf") || return 1
  OSS_CONF="$conf" OSS_BUCKET="$DOWNLOADS_OSS_BUCKET" WEB_ROOT="$WEB_ROOT" STATE_DIR="$STATE_DIR" \
  SITE_PROBE="$SITE_PROBE" UPDATE_PUBKEYS="$UPDATE_PUBKEYS" ALLOW_DOWNGRADE_TO="${ALLOW_DOWNGRADE_TO:-}" \
    python3 -I - "$@" <<'EOF' || rc=$?
import base64, calendar, getpass, hashlib, json, os, re, shutil, subprocess, sys, tempfile, time
from urllib.parse import quote, unquote, urlparse

os.umask(0o077)
E = os.environ
STATE, LOCAL = E['STATE_DIR'], os.path.join(E['WEB_ROOT'], 'installers')
WORK = os.path.join(STATE, 'tmp')  # 上一轮被打断会留下东西，开头清掉
PREFIX = 'update/desktop/installers/'
BASE = 'oss://%s/%s' % (E['OSS_BUCKET'], PREFIX)
DL_BASE = 'https://dl.aiworkdeck.com/' + PREFIX
MIN_FREE = int(E.get('MIN_FREE_BYTES') or 10 << 30)  # 另存之后磁盘至少还要剩这么多
VER = re.compile(r'\d+\.\d+\.\d+')
problems, failed = [], False


def log(msg):
    sys.stdout.buffer.write(('[mirror-sync] %s\n' % msg).encode('utf-8', 'replace'))  # cron 里没有 UTF-8 环境
    sys.stdout.flush()


def problem(msg):
    log('核对：' + msg)
    problems.append(msg)


def ver(v):
    return tuple(int(x) for x in v.split('.'))


def sha256(path):
    h = hashlib.sha256()
    with open(path, 'rb') as f:
        for chunk in iter(lambda: f.read(1 << 20), b''):
            h.update(chunk)
    return h.hexdigest()


def ossutil(*args):
    r = subprocess.run(['ossutil'] + list(args) + ['-c', E['OSS_CONF']],
                       stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    out = r.stdout.decode('utf-8', 'replace')
    if r.returncode:
        raise RuntimeError('ossutil %s 失败（%d）：%s' % (args[0], r.returncode, out.strip()[-300:]))
    return out


LS_LINE = re.compile(r'^(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d) ([+-])(\d\d)(\d\d) \S+\s+(\d+)\s+\S+\s+(\S+)\s+' + re.escape(BASE) + r'(.*)$')


def listing():
    """{文件名: [修改时间, 大小, ETag]}。行数与 ossutil 报的总数对不上就算失败，不能当成桶里没有。"""
    out, objs = ossutil('ls', BASE), {}
    for line in out.splitlines():
        m = LS_LINE.match(line.strip())
        if m:
            t, sign, hh, mm, size, etag, name = m.groups()
            off = (int(hh) * 3600 + int(mm) * 60) * (1 if sign == '+' else -1)
            objs[name] = [calendar.timegm(time.strptime(t, '%Y-%m-%d %H:%M:%S')) - off, int(size), etag]
    total = re.search(r'Object Number is: (\d+)', out)
    if not total or int(total.group(1)) != len(objs):
        raise RuntimeError('ossutil ls 的输出认不出来')
    return objs


def load_state():
    path = os.path.join(STATE, 'state.json')
    try:
        with open(path, encoding='utf-8') as f:
            st = json.load(f)
        st['objects'], st['unsent']
        return st
    except FileNotFoundError:
        pass
    except Exception:
        log('记录读不出来，改名留存，按没有记录处理')
        os.replace(path, path + '.bad-%d' % time.time())
    return {'objects': {}, 'unsent': [], 'last': '', 'allowed': '', 'sent': {}}


def save_state():
    path = os.path.join(STATE, 'state.json')
    with open(path + '.tmp', 'w', encoding='utf-8') as f:
        json.dump(state, f, ensure_ascii=False, indent=1)
        f.flush()
        os.fsync(f.fileno())
    os.replace(path + '.tmp', path)


def read_manifest(d):
    """验过签的清单里的安装包 {文件名: {version, size, sha256}} 和各通道最新版中最高的版本；验不过返回 None。"""
    try:
        with open(os.path.join(d, 'manifest.json'), 'rb') as f:
            raw = f.read()
    except OSError:
        return None
    if not any(signed(raw, os.path.join(d, 'manifest.json' + ext), key)
               for key in E['UPDATE_PUBKEYS'].split() for ext in ('.sig', '.sig2')):
        return None
    m, found = json.loads(raw.decode('utf-8')), {}
    for ch in m['channels'].values():
        for i in (ch.get('installers') or {}).values():
            for u in i['urls']:
                found[unquote(urlparse(u).path.rsplit('/', 1)[1])] = {k: i[k] for k in ('version', 'size', 'sha256')}
    return found, max((ch['latest'] for ch in m['channels'].values()), key=ver)


def signed(raw, sig_file, key):
    try:
        with open(sig_file, 'rb') as f:
            sig = base64.b64decode(f.read())
    except (OSError, ValueError):
        return False
    with tempfile.TemporaryDirectory(dir=WORK) as d:
        names = [os.path.join(d, n) for n in ('pub', 'raw', 'sig')]
        pem = '-----BEGIN PUBLIC KEY-----\n%s\n-----END PUBLIC KEY-----\n' % key
        for n, data in zip(names, (pem.encode(), raw, sig)):
            with open(n, 'wb') as f:
                f.write(data)
        # -rawin 要 OpenSSL 3；更老的会报错，等于验不过
        return subprocess.run(['openssl', 'pkeyutl', '-verify', '-pubin', '-inkey', names[0], '-rawin',
                               '-in', names[1], '-sigfile', names[2]],
                              stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0


def release_manifest(version, releases):
    """某个旧版 Release 自己的清单（清单 + 签名），同样要验签。"""
    try:
        with open(releases, encoding='utf-8') as f:
            rel = next(r for r in json.load(f) if r.get('tag_name') == 'v' + version)
        with tempfile.TemporaryDirectory(dir=WORK) as d:
            for a in rel.get('assets', []):
                if a['name'] in ('manifest.json', 'manifest.json.sig', 'manifest.json.sig2'):
                    subprocess.run(['curl', '-sfL', '--retry', '3', '-m', '120', '-o', os.path.join(d, a['name']),
                                    a['browser_download_url']], check=True)
            return (read_manifest(d) or [{}])[0]
    except Exception as e:
        log('取不到 v%s 的清单：%s' % (version, type(e).__name__))
        return {}


def check_latest(raw, known):
    """latest.json 的内容（不含版本高低）：返回 (版本号, 对不上的地方)。不认识的字段一律算对不上。"""
    errs = []
    try:
        d = json.loads(raw.decode('utf-8'))
        v = re.match(r'^v(\d+\.\d+\.\d+)$', d['tag']).group(1)
        if set(d) - {'tag', 'publishedAt', 'assets'}:
            errs.append('有不认识的字段')
        if not re.match(r'^[0-9T:.Z+-]*$', d.get('publishedAt', '')):
            errs.append('发布时间格式不对')
        names = [a['name'] for a in d['assets']]
        if not names or sorted(names) != sorted(n for n, k in known.items() if k['version'] == v):
            errs.append('文件名与清单不一致')
        for a in d['assets']:
            k = known.get(a['name'], {})
            if set(a) - {'name', 'size', 'sha256', 'url', 'urls'}:
                errs.append('有不认识的字段')
            if a['size'] != k.get('size'):
                errs.append('大小与清单不一致')
            if 'sha256' in a and a['sha256'] != k.get('sha256'):
                errs.append('校验值与清单不一致')
            urls = ([a['url']] if 'url' in a else []) + (a['urls'] if 'urls' in a else [])
            if any(u != DL_BASE + quote(a['name']) for u in urls):
                errs.append('下载地址不是本站的这个文件')
        return v, sorted(set(errs))
    except Exception:
        return '', ['格式不对']


def fetch(name, dest):
    ossutil('cp', '-f', BASE + name, dest)
    return sha256(dest)


def set_aside(name, remote):
    """桶里那份取到 replaced/ 下。返回 (文件, SHA-256)；取不下来返回 (None, 原因)。"""
    d = os.path.join(STATE, 'replaced')
    dest = os.path.join(d, time.strftime('%Y%m%dT%H%M%SZ-', time.gmtime()) + name)
    try:
        os.makedirs(d, exist_ok=True)
        if shutil.disk_usage(d).free < remote[1] + MIN_FREE:
            raise RuntimeError('磁盘空间不够')
        return dest, fetch(name, dest)
    except Exception as e:
        if os.path.exists(dest):
            os.remove(dest)
        return None, str(e)


def upload(name, path, digest, version):
    """传一个文件，取回来核对内容，再记录。"""
    entry = state['objects'].setdefault(name, {'remote': None, 'sha256': '', 'version': version})
    entry['pending'] = digest  # 传到一半被打断，下一轮靠它认出是自己传的
    save_state()
    ossutil('cp', '-f', path, BASE + name)
    remote = listing().get(name)
    if remote is None:
        raise RuntimeError('传完后桶里没有')
    with tempfile.TemporaryDirectory(dir=WORK) as d:
        if fetch(name, os.path.join(d, 'f')) != digest or listing().get(name) != remote:
            raise RuntimeError('传完后取回的内容与服务器上的不一致')
    state['objects'][name] = {'remote': remote, 'sha256': digest, 'version': version}
    save_state()


def sync_one(name, path, digest, version, now, allowed, good, old_ok=lambda p: False):
    """让桶里的 name 与服务器上的 path 一致。now 是它在桶里的样子，good 是核过的 SHA-256（没有就空着）。
    allowed=False（没通过核对）时只查不传。"""
    global failed
    entry = state['objects'].get(name) or {'remote': None, 'sha256': '', 'version': version}
    pending, note = entry.get('pending'), ''
    if now and now == entry['remote']:
        if digest == entry['sha256']:
            return
    elif now and now == (entry.get('aside') or {}).get('remote'):
        note = entry['aside']['note']  # 上一轮存过、还没换回来的那份，不再存一遍
    elif now and (entry['remote'] or pending or good):
        saved, got = set_aside(name, now)
        why = ''
        if entry['remote'] and not pending:
            why = '与上次传完时的记录不一致'
        elif saved and got in (pending, good):  # 内容是对的，补上记录
            entry = state['objects'][name] = {'remote': now, 'sha256': got, 'version': version}
            log('内容核对一致，补记录：' + name)
        elif saved and not pending and old_ok(saved):
            pass
        else:
            why = '与核过的文件不一致' if saved else '取不回来，没法核对'
            why += '（上一轮上传没有完成）' if pending else '（之前没有它的记录，首次核对）'
        if why:
            note = '桶里的 %s %s。' % (name, why)
            note += '桶里那份已存到 %s，SHA-256 %s。' % (saved, got) if saved else '桶里那份没有存成：%s。' % got
            with open(os.path.join(STATE, 'replaced.log'), 'a', encoding='utf-8') as f:
                f.write(json.dumps({'at': time.strftime('%FT%TZ', time.gmtime()), 'name': name, 'remote': now,
                                    'saved': saved, 'sha256': got if saved else None}, ensure_ascii=False) + '\n')
            if saved:
                entry['aside'] = {'remote': now, 'note': note}
                state['objects'][name] = entry
        elif saved:
            os.remove(saved)
        save_state()
        if not why and digest == entry['sha256']:
            return
    elif not now and entry['remote']:
        note = '桶里的 %s 不见了。' % name
    if not allowed:
        failed = True
        if note:
            problem(note + '服务器上的没通过核对，没有重传。')
        return
    try:
        upload(name, path, digest, version)
        log('已上传：' + name)
        if note:
            problem(note + '已重传，取回核对一致。')
    except Exception as e:
        failed = True
        log('上传没成：%s：%s' % (name, e))
        if note:
            problem(note + '重传没成，下一轮再试。')


def push(latest, manifest_dir, releases):
    global failed
    remote = listing()
    verified = read_manifest(manifest_dir)
    if verified is None:
        problem('更新清单的签名没通过，这一轮什么都不传。')
    known, top = verified or ({}, '')
    names = sorted(n for n in os.listdir(LOCAL) if re.search(r'^[^.].*\.(dmg|exe)$', n))
    older = {}
    for n in names if verified else []:
        if n in known:
            continue
        entry, v = state['objects'].get(n), VER.search(n)
        if entry and entry['remote']:
            older[n] = {'version': entry['version'], 'size': entry['remote'][1], 'sha256': entry['sha256']}
        elif v:
            more = release_manifest(v.group(0), releases)
            if n in more:
                older[n] = more[n]
    known = dict(known, **older)
    for n in names:
        path, k = os.path.join(LOCAL, n), known.get(n)
        size, digest = os.path.getsize(path), sha256(path)
        ok = bool(k) and size == k['size'] and digest == k['sha256']
        if verified and not ok:
            failed = True
            problem('服务器上的 %s %s，没有传。' % (n, '与清单里的大小或 SHA-256 不一致' if k else '不在清单里'))
        sync_one(n, path, digest, k['version'] if k else '', remote.get(n), ok, k['sha256'] if k else '')

    # 安装包有一个没到位，latest.json 就不换
    if failed or not verified:
        failed = True
        return
    with open(latest, 'rb') as f:
        raw = f.read()
    v, errs = check_latest(raw, known)
    last = state['last']
    if not last:
        try:
            with open(os.path.join(LOCAL, 'latest.json'), encoding='utf-8') as f:
                last = VER.search(json.load(f)['tag']).group(0)
        except Exception:
            last = ''
    allowed = state['allowed']
    if v and v == E['ALLOW_DOWNGRADE_TO']:
        with open(os.path.join(STATE, 'downgrades.log'), 'a', encoding='utf-8') as f:
            f.write('%s %s -> %s by %s\n' % (time.strftime('%FT%TZ', time.gmtime()), last or '-', v, getpass.getuser()))
        log('人工放行退到 ' + v)
        allowed = v
    if v and v != allowed:
        if v != top:
            errs.append('版本号 %s 不是清单里最高的 %s' % (v, top))
        if last and ver(v) < ver(last):
            errs.append('版本号 %s 比上一轮的 %s 低' % (v, last))
    if errs:
        failed = True
        problem('latest.json 没有传，桶里保留原来的：%s。' % '；'.join(errs))
    with tempfile.TemporaryDirectory(dir=WORK) as d:  # 传的就是刚核过的这些字节
        path = os.path.join(d, 'latest.json')
        with open(path, 'wb') as f:
            f.write(raw)

        def old_ok(p):  # 第一次运行正赶上发新版：桶里是内容没问题的旧版，照常换
            with open(p, 'rb') as f:
                old, bad = check_latest(f.read(), known)
            return not bad and bool(v) and ver(old) <= ver(v)
        digest = hashlib.sha256(raw).hexdigest()
        sync_one('latest.json', path, digest, v, listing().get('latest.json'), not errs, '' if errs else digest, old_ok)
    if not failed:
        state['last'], state['allowed'] = v, allowed if v == allowed else ''


def prune():
    """只删桶里多出来的。服务器上有的一律排除在外，这一步不会传文件。"""
    keep = set(n for n in os.listdir(LOCAL) if not n.endswith('.part')) | {'latest.json'}
    args = ['sync', LOCAL + '/', BASE, '-u', '--delete', '--force', '--exclude', '*.part']
    for n in sorted(keep):
        args += ['--exclude', re.sub(r'([\\*?\[\]])', r'\\\1', n)]
    ossutil(*args)
    state['objects'] = {n: e for n, e in state['objects'].items() if n in keep}


def alert():
    """同样的问题 24 小时内只发一次；没发出去的下一轮再发。"""
    text = '\n'.join(problems)
    key = hashlib.sha256(text.encode()).hexdigest()
    now = time.time()
    if not problems:
        if not failed:
            state['sent'] = {}
    elif now - state['sent'].get(key, 0) > 86400:
        state['unsent'].append({'key': key, 'text': time.strftime('%F %T ') + '国内下载站同步：\n' + text})
        state['unsent'] = state['unsent'][-20:]
    save_state()
    if not state['unsent']:
        return
    body = '\n\n'.join(u['text'] for u in state['unsent'])
    try:
        d = {'__name__': 'site_probe'}
        with open(E['SITE_PROBE'], encoding='utf-8') as f:
            exec(f.read(), d)
        with open(d['CONF'], encoding='utf-8') as f:
            conf = json.load(f)
        mailed = d['send_mail'](conf, '[下载站同步告警] 文件核对没通过', body)
        texted = d['send_sms'](conf, '下载站同步核对', '')
        ok = mailed or texted
    except Exception as e:
        log('告警出错：' + type(e).__name__)
        ok = False
    if ok:
        for u in state['unsent']:
            state['sent'][u['key']] = now
        state['unsent'] = []
        save_state()
        log('告警已发')
    else:
        log('告警没发出去，下一轮再发')


shutil.rmtree(WORK, ignore_errors=True)
os.mkdir(WORK)
state = load_state()
try:
    if sys.argv[1] == 'push':
        push(*sys.argv[2:])
    else:
        prune()
except Exception as e:
    failed = True
    log('出错：%s' % e)
if sys.argv[1] == 'push':
    alert()
save_state()
shutil.rmtree(WORK, ignore_errors=True)
sys.exit(1 if failed else 0)
EOF
  rm -f "$conf"
  return $rc
}
push_installers_to_oss() {
  if [ -z "${DOWNLOADS_OSS_BUCKET:-}" ]; then
    echo "[mirror-sync] 未配置 DOWNLOADS_OSS_*，跳过 OSS 直传（dl 直链会指向缺失文件！）" >&2
    return 1
  fi
  command -v ossutil >/dev/null || { echo "[mirror-sync] 未装 ossutil" >&2; return 1; }
  # 本轮取到的清单还没换上去（补丁没下全）就用它，否则用已换上的那份
  local mdir="$WEB_ROOT"
  if [ -f "$TMP/manifest.json" ] && [ -f "$TMP/manifest.json.sig" ]; then mdir="$TMP"; fi
  oss_mirror push "$1" "$mdir" "$TMP/releases.json"
}
# 本地 prune 之后删掉桶里更老的版本。失败只告警：
# OSS 上多留几份旧包无害，下一轮会再试。
prune_oss_installers() {
  [ -n "${DOWNLOADS_OSS_BUCKET:-}" ] || return 0
  command -v ossutil >/dev/null || return 0
  oss_mirror prune || echo "[mirror-sync] OSS 旧包清理失败（无害，下轮重试）" >&2
}

# 清理旧安装包：只删「比上一版更老的」，当前版与上一版都留着。
#
# 为什么不能一换 latest.json 就把旧包全删——2026-08-18 发 v0.18.0 时实测到的 404 窗口：
# 官网 /start 的下载按钮是服务端渲染的，数据源官网仓 aiworkdeck-website 的 lib/latest-release.ts
# 对本清单用了 `revalidate: 300`。latest.json 已指向新版、旧包已被删，而页面缓存里还是
# 旧版文件名，用户点下载直接 404（stale-while-revalidate 还会让过期后的第一个访客继续
# 拿到旧页面，真实窗口比 300 秒更长）。
# 留一版旧包同时也照顾到「已经点了下载、正在传」的用户：安装包 1.4GB，大陆常要传很久，
# 传到一半文件没了就是断流——这个比 404 更隐蔽。
#
# 入参：$1 = 本版版本号（如 0.18.0），$2 = 本版资产清单 tsv
prune_old_installers() {
  local cur_ver="$1" tsv="$2"
  local prev_ver f base stem

  # 上一版 = 盘上除本版外最高的那个版本号。版本号从文件名里取
  #（AI.WorkDeck-0.18.0-arm64.dmg / AI.WorkDeck.Setup.0.18.0.exe），不认品牌大小写
  # ——0.18.0 起 Workdeck 改成了 WorkDeck，按名字前缀比对会在改名那一版失手。
  # 必须 sort -V：字典序会把 0.9.0 判得比 0.18.0 新。
  prev_ver=$(find "$WEB_ROOT/installers" -maxdepth 1 -type f \( -name '*.dmg' -o -name '*.exe' \) \
    | sed 's#.*/##' | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | sort -uV | grep -vFx "$cur_ver" | tail -1 || true)
  [ -n "$prev_ver" ] && echo "[mirror-sync] keep previous installer: $prev_ver"

  while IFS= read -r -d '' f; do
    base="$(basename "$f")"
    stem="${base#.}"; stem="${stem%.part}"
    # 本版的（含正在续传的半成品）：留
    if grep -qF "$stem" "$tsv"; then continue; fi
    # 上一版的成品安装包：留。半成品不留——`.part` 只对还在下的那一版有意义，
    # 旧版的半成品没人会再续传，是纯占盘。
    if [ -n "$prev_ver" ]; then
      case "$base" in
        *"$prev_ver"*.dmg|*"$prev_ver"*.exe) continue ;;
      esac
    fi
    echo "[mirror-sync] prune old installer: $base"
    rm -f "$f"
  done < <(find "$WEB_ROOT/installers" -maxdepth 1 -type f \( -name '*.dmg' -o -name '*.exe' -o -name '.*.part' \) -print0)
}

# 测试只想拿上面的函数，不要跑同步本身（deploy/update-mirror-sync_prune_test.sh）
[ "${MIRROR_SYNC_SOURCE_ONLY:-0}" = "1" ] && return 0

# 发版推送进行中就让路：tag 构建的 release job 会把安装包从境外 runner 直推上来
# （上行不受境内拉 GitHub 那 ~12KB/s 的限制）。这个窗口里 cron 再去 GitHub 拉同一批
# 包不但纯属浪费，还会**先抢到下面那把锁再拉上一小时**，把随后来收尾的 CI 卡在
# flock 上超时——latest.json 停在上一版、job 转红、官网下载页继续发旧版。
# v0.17.0 踩过一次（当时只加了 CI 侧的 flock 等待），v0.23.0 又踩一次：cron 在
# 16:17 开跑（那一刻 exe 还没推完，它的 skip-exists 判据当时确实不成立），
# CI 等锁 1200s 超时，官网下载页停在 0.22.0 直到人工介入。
# 所以让路要发生在**抢锁之前**：CI 推送前落 marker、收尾后删除。
# FORCE=1 是 CI 自己回头调用本脚本时用的，marker 拦不住它。
# marker 放 /var/lock 不放 WEB_ROOT——那个 location 只 deny .sh/.py，别的文件名公网可下。
PUSH_MARKER="${PUSH_MARKER:-/var/lock/awd-release-push-in-progress}"
# mtime 取值分两种 stat：GNU（线上 Linux）与 BSD（开发机 macOS 跑单测）。
# **两种都拿不到时按「新鲜」处理**：这里唯一的安全方向是让路。反过来兜底成
# 「已过期」等于 stat 一变脸这道闸就悄悄失效，又回到 v0.23.0 那个坑，
# 而且不会有任何告警。真正防「marker 永久残留」的是下面的 90 分钟上限。
marker_mtime() { stat -c%Y "$1" 2>/dev/null || stat -f%m "$1" 2>/dev/null; }
if [ "${FORCE:-0}" != "1" ] && [ -f "$PUSH_MARKER" ]; then
  marker_mt="$(marker_mtime "$PUSH_MARKER")"
  if [ -z "$marker_mt" ]; then
    echo "[mirror-sync] 读不到 marker 的 mtime，按新鲜处理并让路（安全方向）" >&2
    exit 0
  fi
  marker_age=$(( $(date +%s) - marker_mt ))
  # 上限按「最慢的一次整包推送」留：3GB 两个包实测 ~25 分钟，90 分钟足够宽。
  # 超过就当 CI 半路死了没清理，忽略 marker 照常跑，避免镜像因为一个残留文件永久停更。
  if [ "$marker_age" -lt 5400 ]; then
    echo "[mirror-sync] 发版推送进行中（marker ${marker_age}s 前落下），本次让路"
    exit 0
  fi
  echo "[mirror-sync] marker 已过期（${marker_age}s），当作残留忽略" >&2
fi

# 全局互斥锁：安装包是 GB 级、大陆拉 GitHub 可能一跑数小时，cron 每小时一发，
# 不加锁必然叠车——2026-08-14 实测三个并发实例互分带宽，每个只剩 ~15KB/s，
# 谁都跑不完。锁不住就静默退出，把机会留给在跑的那个。
# 锁路径可覆盖只为让单测能在开发机上跑（macOS 没有 /var/lock）；线上不要设它，
# 换了路径就等于没锁——cron 与 CI 各锁各的，叠车照旧。
LOCK_FILE="${LOCK_FILE:-/var/lock/awd-update-mirror-sync.lock}"
exec 9>"$LOCK_FILE"
flock -n 9 || { echo "[mirror-sync] 已有实例在跑（$LOCK_FILE），本次退出"; exit 0; }

mkdir -p "$WEB_ROOT/assets" "$WEB_ROOT/installers"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

# cron 重定向进同一个日志文件，没有时间戳就没法做事后取证
#（2026-08-19 复盘时全靠文件 mtime 反推时间线）
echo "[mirror-sync] run at $(date '+%F %T')"
echo "[mirror-sync] fetching latest release metadata: $REPO"
curl -sfL "$API" -o "$TMP/releases.json"
# 列表按 created_at 倒序；挑第一个非草稿、非预发布、tag 形如 v<数字> 的应用版
python3 - "$TMP/releases.json" <<'EOF' > "$TMP/release.json"
import json, re, sys
for r in json.load(open(sys.argv[1])):
    if r.get('draft') or r.get('prerelease'):
        continue
    if re.match(r'^v\d', r.get('tag_name', '')):
        json.dump(r, sys.stdout)
        break
else:
    sys.exit('[mirror-sync] 列表里没有 tag 形如 v<数字> 的应用 release，放弃本次同步')
EOF
TAG=$(python3 -c "import json;print(json.load(open('$TMP/release.json'))['tag_name'])")
echo "[mirror-sync] latest release: $TAG"

# GitHub 的 releases 列表接口对刚发布的 release 会回一份陈旧的 `assets: []`
# （v0.47.0 实测：上传完 25 分钟后列表里仍是空数组，而 releases/<id>/assets 已是 7 个）。
# 列表为空就按 id 再取一次资产清单；仍为空才是真的没有资产。
RELEASE_ID=$(python3 -c "import json;print(json.load(open('$TMP/release.json'))['id'])")
ASSET_COUNT=$(python3 -c "import json;print(len(json.load(open('$TMP/release.json')).get('assets', [])))")
if [ "$ASSET_COUNT" = "0" ]; then
  echo "[mirror-sync] 列表里 $TAG 的 assets 为空，按 id 重取 releases/$RELEASE_ID/assets"
  if curl -sfL "https://api.github.com/repos/${REPO}/releases/${RELEASE_ID}/assets?per_page=50" -o "$TMP/assets.json"; then
    python3 - "$TMP/release.json" "$TMP/assets.json" <<'EOF'
import json, sys
rel = json.load(open(sys.argv[1]))
rel['assets'] = json.load(open(sys.argv[2]))
json.dump(rel, open(sys.argv[1], 'w'))
print(f"[mirror-sync] 重取后 assets = {len(rel['assets'])}")
EOF
  fi
fi

# 逐个下载 patch-*.tar.gz 与 manifest（已存在且大小一致的 asset 跳过）
python3 - "$TMP/release.json" <<'EOF' > "$TMP/assets.tsv"
import json, sys
rel = json.load(open(sys.argv[1]))
for a in rel.get('assets', []):
    n = a['name']
    if n.startswith('patch-') or n in ('manifest.json', 'manifest.json.sig', 'manifest-cn.json', 'manifest-cn.json.sig'):
        print(f"{n}\t{a['size']}\t{a['browser_download_url']}")
EOF

# 安装包清单（官网下载直链用；大版本首发只有安装包没有补丁，两类各自独立同步）
python3 - "$TMP/release.json" <<'EOF' > "$TMP/installers.tsv"
import json, sys
rel = json.load(open(sys.argv[1]))
for a in rel.get('assets', []):
    n = a['name']
    if n.endswith('.dmg') or n.endswith('.exe'):
        print(f"{n}\t{a['size']}\t{a['browser_download_url']}")
EOF

# 大陆机器直连 GitHub 拉几十 MB 常中断：带重试与续传，并对下载结果验字节数。
# 首次部署 v0.11.0 时 28MB 的壳层补丁就是这么半路断掉的（set -e 让整次同步
# 前功尽弃，manifest 没落地——所幸客户端有 GitHub 兜底通道，用户无感）。
fetch_with_retry() {
  local url="$1" out="$2" want="$3" name="$4"
  local attempt
  for attempt in 1 2 3 4; do
    # -C - 续传（配合 --retry 让长文件能接着上次的字节走）
    if curl -fL --retry 3 --retry-delay 5 --retry-all-errors \
            --connect-timeout 20 --speed-limit 1024 --speed-time 60 \
            -C - -o "$out" "$url" 2>/dev/null || [ -f "$out" ]; then
      local got
      got=$(stat -c %s "$out" 2>/dev/null || stat -f %z "$out" 2>/dev/null || echo 0)
      [ "$got" = "$want" ] && return 0
      echo "[mirror-sync]   第 $attempt 次不完整（$got/$want），重试" >&2
    else
      echo "[mirror-sync]   第 $attempt 次失败，重试" >&2
    fi
    sleep $((attempt * 5))
  done
  return 1
}

MANIFEST_READY=0
FAILED=0
while IFS=$'\t' read -r name size url; do
  case "$name" in
    manifest.json|manifest.json.sig|manifest-cn.json|manifest-cn.json.sig)
      # manifest 很小，失败即整次放弃（不能让 assets 换了而清单还是旧的）
      curl -sfL --retry 3 --retry-delay 3 --retry-all-errors "$url" -o "$TMP/$name" || { FAILED=1; break; }
      MANIFEST_READY=1
      ;;
    *)
      dest="$WEB_ROOT/assets/$name"
      if [ -f "$dest" ] && [ "$(stat -c %s "$dest" 2>/dev/null || stat -f %z "$dest")" = "$size" ]; then
        echo "[mirror-sync] skip (exists): $name"
      else
        echo "[mirror-sync] download: $name (${size} bytes)"
        if fetch_with_retry "$url" "$TMP/$name" "$size" "$name"; then
          mv "$TMP/$name" "$dest"
        else
          echo "[mirror-sync] 放弃: $name（重试耗尽）" >&2
          FAILED=1
        fi
      fi
      ;;
  esac
done < "$TMP/assets.tsv"

# 任一 asset 没就位就绝不换 manifest——否则客户端会拿到指向缺失文件的清单，
# 每次检查更新都下到一半失败。宁可镜像停在旧版本（客户端自动走 GitHub 兜底）。
# 注意不能在此 exit：安装包镜像在后面独立同步，补丁失败不该连坐。
if [ "$FAILED" = "1" ]; then
  echo "[mirror-sync] 有补丁产物未就位，本次不更新 manifest（客户端继续走 GitHub 兜底）；重跑本脚本可续传补齐" >&2
fi

# assets 全部就位后再原子换 manifest（+签名，先 sig 后 manifest 也无妨，
# 客户端总是成对拉取并验签）。两个文件必须都在才动手——2026-08-19 pack release
# 恰好带一个（pack 契约的）manifest.json 而没有 .sig，单腿落地会把桌面端
# 更新通道的 manifest 换成 pack 的；当时全靠 mv sig 在前先炸救了一命。
# 0.91.2+: the Release carries manifest-cn.json (mirror URLs first) next to manifest.json (GitHub first, for intl
# clients). The mirror serves the cn one under the usual name; older releases only have manifest.json.
if [ -f "$TMP/manifest-cn.json" ] && [ -f "$TMP/manifest-cn.json.sig" ]; then
  mv "$TMP/manifest-cn.json" "$TMP/manifest.json"
  mv "$TMP/manifest-cn.json.sig" "$TMP/manifest.json.sig"
fi
if [ "$FAILED" = "0" ] && [ "$MANIFEST_READY" = "1" ] \
   && [ -f "$TMP/manifest.json" ] && [ -f "$TMP/manifest.json.sig" ]; then
  mv "$TMP/manifest.json.sig" "$WEB_ROOT/manifest.json.sig"
  mv "$TMP/manifest.json" "$WEB_ROOT/manifest.json"
  echo "[mirror-sync] manifest updated"
fi

# ---- 安装包镜像（官网下载直链）----------------------------------------------
# 全部就位才写 latest.json（原子替换，官网只信这份清单，绝不指向缺失文件）；
# 写完再清理更老的安装包（1.4GB 级别，留最新两版，更老的省磁盘）。
# 任一下载失败则保留旧 latest.json 与旧安装包——官网继续发上一版，不发半套。
INSTALLERS_FAILED=0
if [ -s "$TMP/installers.tsv" ]; then
  while IFS=$'\t' read -r name size url; do
    dest="$WEB_ROOT/installers/$name"
    if [ -f "$dest" ] && [ "$(stat -c %s "$dest" 2>/dev/null || stat -f %z "$dest")" = "$size" ]; then
      echo "[mirror-sync] skip (exists): $name"
    else
      # 断点续传的半成品放固定路径而不是 mktemp：GB 级下载常跨越多次 cron，
      # 每轮换一个 TMP 会把已下的几百 MB 全部作废、永远从零开始。
      part="$WEB_ROOT/installers/.$name.part"
      echo "[mirror-sync] download installer: $name (${size} bytes)"
      if fetch_with_retry "$url" "$part" "$size" "$name"; then
        mv "$part" "$dest"
      else
        echo "[mirror-sync] 放弃: $name（重试耗尽，半成品保留供下轮续传）" >&2
        INSTALLERS_FAILED=1
      fi
    fi
  done < "$TMP/installers.tsv"

  if [ "$INSTALLERS_FAILED" = "0" ]; then
    python3 - "$TMP/release.json" <<'EOF' > "$TMP/latest.json"
import json, sys
rel = json.load(open(sys.argv[1]))
out = {
    'tag': rel['tag_name'],
    'publishedAt': rel.get('published_at', ''),
    'assets': [
        {'name': a['name'], 'size': a['size']}
        for a in rel.get('assets', [])
        if a['name'].endswith('.dmg') or a['name'].endswith('.exe')
    ],
}
json.dump(out, sys.stdout, ensure_ascii=False)
EOF
    # 先上 OSS 再换本地清单（顺序红线见 push_installers_to_oss 注释）
    if push_installers_to_oss "$TMP/latest.json"; then
      echo "[mirror-sync] installers pushed to oss://$DOWNLOADS_OSS_BUCKET（dl.aiworkdeck.com 直链就位）"
      mv "$TMP/latest.json" "$WEB_ROOT/installers/latest.json"
      echo "[mirror-sync] installers/latest.json updated -> $TAG"
      notify_website

      # 清理旧安装包与过期半成品（只删 .dmg/.exe/.part，不碰 latest.json）
      prune_old_installers "${TAG#v}" "$TMP/installers.tsv"
      prune_oss_installers
    else
      echo "[mirror-sync] OSS 直传失败，latest.json 不更新（官网继续发上一版）；重跑本脚本重试" >&2
      INSTALLERS_FAILED=1
    fi
  else
    echo "[mirror-sync] 安装包未全部就位，latest.json 不更新（官网继续发上一版）；重跑本脚本可续传补齐" >&2
  fi
else
  echo "[mirror-sync] 该 release 没有安装包资产，跳过安装包镜像"
fi

if [ "$FAILED" = "1" ] || [ "$INSTALLERS_FAILED" = "1" ]; then
  exit 1
fi

echo "[mirror-sync] done -> $WEB_ROOT"
