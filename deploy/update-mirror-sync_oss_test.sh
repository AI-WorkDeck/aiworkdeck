#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
#
# update-mirror-sync.sh 传桶、核对、告警、清理的本机测试：跑真脚本，ossutil 换成对着本地目录
# 读写的假程序，更新清单用现造的测试钥匙签名，告警发进假收件箱。不碰网络、服务器和真的桶。
#
# 用法：bash deploy/update-mirror-sync_oss_test.sh        （退出码 0 = 全通过）
#   MIRROR_SCRIPT=<文件>  改测另一份脚本
#   OLD_SCRIPT=<文件>     另外用旧脚本跑两轮，看它每轮重传多少（要 bash 4 以上）
#   BIG_MB=101            第 8 步假安装包的大小
#   PARTS='record latest' 只跑其中几段
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SCRIPT="${MIRROR_SCRIPT:-$HERE/update-mirror-sync.sh}"
FAIL=0
ok()  { printf '\033[32m  PASS\033[0m %s\n' "$*"; }
bad() { printf '\033[31m  FAIL\033[0m %s\n' "$*"; FAIL=1; }
# check <说明> <命令…>：命令成功算过
check() { local what="$1"; shift; if "$@"; then ok "$what"; else bad "$what  〔$*〕"; tail -4 "$W/out.log" 2>/dev/null | sed 's/^/         /'; fi; }

ROOT="$(cd "$(mktemp -d "${TMPDIR:-/tmp}/oss-test.XXXXXX")" && pwd -P)"
trap 'rm -rf "$ROOT"' EXIT
mkdir -p "$ROOT/shim" "$ROOT/keys"
command -v flock >/dev/null 2>&1 || { printf '#!/bin/sh\nexit 0\n' > "$ROOT/shim/flock"; chmod +x "$ROOT/shim/flock"; }
for k in main next other; do
  openssl genpkey -algorithm ed25519 -out "$ROOT/keys/$k.pem" 2>/dev/null
  openssl pkey -in "$ROOT/keys/$k.pem" -pubout 2>/dev/null | sed '/-----/d' > "$ROOT/keys/$k.pub"
done

# ---- 假 ossutil：输出格式、-u、--exclude 对两边都生效，都照 ossutil 1.7 的源码 ----
cat > "$ROOT/shim/ossutil" <<'EOF'
#!/usr/bin/env python3
import fnmatch, hashlib, json, os, re, shutil, stat, sys, time
B, argv = os.environ['FAKE_BUCKET'], sys.argv[1:]
os.makedirs(B + '/obj', exist_ok=True)
def ops(line): open(B + '/ops', 'a').write(line + '\n')
def flag(n):
    if os.path.exists(B + '/' + n): os.remove(B + '/' + n); return True
ops('argv ' + ' '.join(argv))
for k, v in os.environ.items():
    if v in ('test-id', 'test-secret', 'test-token'): ops('leak ' + k)
meta = json.load(open(B + '/meta')) if os.path.exists(B + '/meta') else {}
def save(): json.dump(meta, open(B + '/meta', 'w'))
def tick():  # 桶的时钟：每写一次往后走一分钟
    t = max([int(time.time())] + [m[0] for m in meta.values()]) + 60
    return t
def put(path, name):
    if os.path.exists(B + '/deny-' + name): print('Error: AccessDenied'); sys.exit(1)
    data = open(path, 'rb').read(); part = 50 << 20
    etag = hashlib.md5(data).hexdigest().upper()
    if len(data) >= 100 << 20:
        n = (len(data) + part - 1) // part
        etag = hashlib.md5(b''.join(hashlib.md5(data[i*part:(i+1)*part]).digest() for i in range(n))).hexdigest().upper() + '-%d' % n
    if name in meta: ops('oldversion %s %d' % (name, meta[name][1]))
    if flag('kill-parent'): os.kill(os.getppid(), 9); sys.exit(1)
    if flag('term-parent'): os.kill(os.getppid(), 15); time.sleep(1); sys.exit(1)
    os.makedirs(os.path.dirname(B + '/obj/' + name), exist_ok=True)
    shutil.copyfile(path, B + '/obj/' + name); meta[name] = [tick(), len(data), etag]; save(); ops('put ' + name)
    if flag('change-after-put'): open(B + '/obj/' + name, 'ab').write(b'x'); meta[name] = [tick(), len(data) + 1, 'F' * 32]; save()
    if flag('die-after-put'): open(B + '/fail-ls', 'w')
def rm(name): os.remove(B + '/obj/' + name); del meta[name]; save(); ops('del ' + name)
if '-c' in argv:
    c = argv[argv.index('-c') + 1]
    assert stat.S_IMODE(os.stat(c).st_mode) == 0o600, 'config mode'
    assert 'accessKeySecret=test-secret' in open(c).read()
cmd, rest, ex, opt = argv[0], [], [], set()
it = iter(argv[1:])
for a in it:
    if a in ('-c', '-e', '-i', '-k'): next(it)
    elif a == '--exclude': ex.append(next(it))
    elif a.startswith('-'): opt.add(a)
    else: rest.append(a)
def hit(n): return any(fnmatch.fnmatchcase(n, re.sub(r'\\(.)', r'[\1]', p)) for p in ex)
base = 'oss://test-bucket/update/desktop/installers/'
def copy_dir(src):
    for n in sorted(os.listdir(src)):
        if hit(n) or not os.path.isfile(src + n): continue
        if '-u' in opt and n in meta and meta[n][0] >= int(os.stat(src + n).st_mtime): continue
        put(src + n, n)
if cmd == 'ls':
    if flag('fail-ls'): print('Error: timeout'); sys.exit(1)
    if os.path.exists(B + '/odd-ls'): print('Total: %d' % len(meta)); sys.exit(0)
    print('%-30s%12s%s%12s%s%-36s%s%s' % ('LastModifiedTime', 'Size(B)', '  ', 'StorageClass', '   ', 'ETAG', '  ', 'ObjectName'))
    for n, (t, size, etag) in sorted(meta.items()):
        tz = os.environ.get('FAKE_TZ', '+0800 CST'); off = int(tz[:3]) * 3600
        print('%-30s%12d%s%12s%s%-36s%s%s' % (time.strftime('%Y-%m-%d %H:%M:%S ', time.gmtime(t + off)) + tz, size, '  ', 'Standard', '   ', etag, '  ', base + n))
    print('Object Number is: %d\n\n0.1(s) elapsed' % len(meta))
elif cmd == 'cp' and '-r' in opt: assert rest[1] == base; copy_dir(rest[0])
elif cmd == 'cp' and rest[1].startswith(base): put(rest[0], rest[1][len(base):])
elif cmd == 'cp':
    n = rest[0][len(base):]
    if flag('fail-get'): print('Error: timeout'); sys.exit(1)
    shutil.copyfile(B + '/obj/' + n, rest[1]); ops('get ' + n)
    if flag('touch-after-get'): meta[n][0] = tick(); save()
elif cmd == 'rm':
    n = rest[0][len(base):]
    if os.path.exists(B + '/deny-rm') or opt != {'-f'}: print('Error: AccessDenied'); sys.exit(1)
    rm(n)
elif cmd == 'sync':
    assert rest[1] == base
    extra = [n for n in meta if not hit(n) and not (os.path.isfile(rest[0] + n) and not hit(n))]
    ops('sync-begin'); copy_dir(rest[0])
    if '--delete' in opt: [rm(n) for n in extra]
    ops('sync-end')
else: sys.exit('fake ossutil: ' + cmd)
EOF
# 假 curl：记下命令行和环境；官网回调与「按 id 重取资产」不出网，其余（file://）交给真 curl
cat > "$ROOT/shim/curl" <<EOF
#!/bin/sh
echo "\$*" >> "\$FAKE_BUCKET/curl-seen"; env >> "\$FAKE_BUCKET/curl-seen"
case "\$*" in
  *site.invalid*) cat > "\$FAKE_BUCKET/curl-stdin"; exit 0 ;;
  *api.github.com*) cp "\$FAKE_BUCKET/assets.json" "\$4"; exit ;;
esac
exec "$(command -v curl)" "\$@"
EOF
chmod +x "$ROOT/shim/ossutil" "$ROOT/shim/curl"
# 改掉桶里的文件（不是本脚本传的）
overwrite() { FAKE_BUCKET="$W/bucket" "$ROOT/shim/ossutil" cp -f "$2" "oss://test-bucket/update/desktop/installers/$1" >/dev/null; }

# ---- 造一个应用版 release：mk.py <版本> [签名钥匙] [sig2 钥匙]，同一条线只留最新版，和真的清单一样 ----
cat > "$ROOT/mk.py" <<'EOF'
import base64, hashlib, json, os, subprocess, sys
w, keys, v, key, key2 = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4], sys.argv[5]
size, salt = int(os.environ.get('SIZE', '4000')), os.environ.get('SALT', '')
d = '%s/srv/v%s' % (w, v); os.makedirs(d, exist_ok=True)
cf = w + '/srv/channels.json'
channels = json.load(open(cf)) if os.path.exists(cf) else {}
inst, assets = {}, []
def add(n): assets.append({'name': n, 'size': os.path.getsize(d + '/' + n), 'browser_download_url': 'file://%s/%s' % (d, n)})
for plat, n in (('darwin-arm64', 'AI.WorkDeck-%s-arm64.dmg' % v), ('win32', 'AI.WorkDeck.Setup.%s.exe' % v)):
    seed = hashlib.sha256((n + salt).encode()).digest()
    data = (seed * (size // 32 + 1))[:size]
    open(d + '/' + n, 'wb').write(data); add(n)
    inst[plat] = {'version': v, 'size': size, 'sha256': hashlib.sha256(data).hexdigest(), 'urls': [
        'https://www.aiworkdeck.com/update/desktop/installers/' + n, 'https://github.com/AI-WorkDeck/aiworkdeck/releases/download/v%s/%s' % (v, n)]}
channels[v.rsplit('.', 1)[0]] = {'latest': v, 'components': [], 'installers': inst}
json.dump(channels, open(cf, 'w'))
def sign(path, k, ext):
    subprocess.run(['openssl', 'pkeyutl', '-sign', '-inkey', '%s/%s.pem' % (keys, k), '-rawin', '-in', path, '-out', path + '.raw'], check=True)
    open(path + ext, 'w').write(base64.b64encode(open(path + '.raw', 'rb').read()).decode() + '\n'); os.remove(path + '.raw')
for n in ('manifest.json', 'manifest-cn.json'):
    json.dump(dict({'schema': 1, 'latestMajor': max(channels), 'channels': channels}, **json.loads(os.environ.get('MANIFEST_EXTRA', '{}'))), open(d + '/' + n, 'w'), indent=2)
    sign(d + '/' + n, key, '.sig'); add(n); add(n + '.sig')
    if key2: sign(d + '/' + n, key2, '.sig2'); add(n + '.sig2')
rf = w + '/srv/releases.json'
rels = [r for r in (json.load(open(rf, encoding='utf-8')) if os.path.exists(rf) else []) if r['tag_name'] != 'v' + v]
rels.insert(0, {'id': 1, 'tag_name': 'v' + v, 'draft': False, 'prerelease': False, 'published_at': '2026-12-30T06:00:15Z', 'body': '中文发版说明', 'assets': assets})
json.dump(rels, open(rf, 'w', encoding='utf-8'), ensure_ascii=False)
EOF
release() { python3 "$ROOT/mk.py" "$W" "$ROOT/keys" "$1" "${2:-main}" "${3:-}"; }

N=0
world() { # 每个用例一套全新的目录
  N=$((N + 1)); W="$ROOT/$PART$N"; mkdir -p "$W/srv" "$W/web/assets" "$W/web/installers" "$W/bucket" "$W/inbox"
  cat > "$W/site-probe.py" <<EOF
import json, os
CONF = '$W/probe.json'
def send(kind, line):
    if os.path.exists('$W/inbox/raise-' + kind): raise RuntimeError
    if os.path.exists('$W/inbox/odd-' + kind): return 'queued'
    if os.path.exists('$W/inbox/down') or os.path.exists('$W/inbox/down-' + kind): return False
    open('$W/inbox/' + kind, 'a').write(line + '\n----\n'); return True
def send_mail(conf, subject, text): return send('mail', subject + '\n' + text)
def send_sms(conf, name, when):
    assert len(name) <= 20 and '.' not in name
    return send('sms', name)
EOF
  echo '{}' > "$W/probe.json"
}
envs() { # LC_ALL=C：cron 里就没有 UTF-8 环境
  env LC_ALL=C DOWNLOADS_OSS_BUCKET=test-bucket DOWNLOADS_OSS_ENDPOINT=oss.invalid DOWNLOADS_OSS_AK_ID=test-id \
    DOWNLOADS_OSS_AK_SECRET=test-secret FAKE_BUCKET="$W/bucket" STATE_DIR="$W/state" SITE_PROBE="$W/site-probe.py" \
    WEB_ROOT="$W/web" PUSH_MARKER="$W/no-marker" LOCK_FILE="$W/lock" API="file://$W/srv/releases.json" \
    UPDATE_PUBKEYS="${PUBKEYS:-$(cat "$ROOT/keys/main.pub")}" PATH="$ROOT/shim:$PATH" "$@"
}
run() { # run [变量=值…]：跑整个脚本一轮，返回它的退出码
  mv "$W/bucket/ops" "$W/bucket/ops.prev" 2>/dev/null; : > "$W/bucket/ops"
  envs "$@" bash "${RUN_SCRIPT:-$SCRIPT}" > "$W/out.log" 2>&1
}
push_latest() { # push_latest <latest.json> [变量=值…]：只跑传桶这一步，用指定的 latest.json
  local f="$1"; shift; : > "$W/bucket/ops"
  envs "$@" MIRROR_SYNC_SOURCE_ONLY=1 bash -c '. "$1"; TMP="$3"; cp "$4" "$TMP/releases.json"; push_installers_to_oss "$2"' \
    _ "$SCRIPT" "$f" "$(mktemp -d "$W/tmp.XXXX")" "$W/srv/releases.json" > "$W/out.log" 2>&1
}
prune_only() { # prune_only [变量=值…]：只跑清理这一步
  : > "$W/bucket/ops"
  envs "$@" MIRROR_SYNC_SOURCE_ONLY=1 bash -c '. "$1"; prune_oss_installers' _ "$SCRIPT" > "$W/out.log" 2>&1
}
hide() { python3 - "$W/srv/releases.json" "$1" <<'EOF'
import json, sys
r = json.load(open(sys.argv[1], encoding='utf-8')); json.dump([x for x in r if x['tag_name'] != sys.argv[2]], open(sys.argv[1], 'w'))
EOF
}
gone() { python3 - "$W/bucket" "$1" <<'EOF'
import json, os, sys
m = json.load(open(sys.argv[1] + '/meta')); del m[sys.argv[2]]; json.dump(m, open(sys.argv[1] + '/meta', 'w')); os.remove(sys.argv[1] + '/obj/' + sys.argv[2])
EOF
}
state() { python3 - "$W/state/state.json" "$1" <<'EOF'
import json, sys
s = json.load(open(sys.argv[1], encoding='utf-8')); o = s['objects'].get('latest.json')
exec(sys.argv[2]); json.dump(s, open(sys.argv[1], 'w'))
EOF
}
spoil()  { python3 -c 'import sys; f=open(sys.argv[1],"r+b"); f.write(b"BAD")' "$1"; } # 内容坏了、大小没变
texts()  { [ "$(cat "$W/inbox/sms" 2>/dev/null | grep -c '^----')" = "$1" ]; }
said()   { grep -q "$1" "$W/out.log"; }
puts()   { [ "$(grep -c '^put ' "$W/bucket/ops")" = "$1" ]; }
did()    { grep -qxF "$1" "$W/bucket/ops"; }
not()    { ! "$@"; }
mails()  { [ "$(cat "$W/inbox/mail" 2>/dev/null | grep -c '^----')" = "$1" ]; }
mailed() { grep -q "$1" "$W/inbox/mail" 2>/dev/null; }
same()   { cmp -s "$1" "$2"; }
inbucket() { [ -f "$W/bucket/obj/$1" ]; }
mode()   { [ "$(stat -c %a "$2" 2>/dev/null || stat -f %Lp "$2")" = "$1" ]; }
sha()    { python3 -c 'import hashlib,sys; print(hashlib.sha256(open(sys.argv[1],"rb").read()).hexdigest())' "$1"; }
saved()  { [ "$(ls "$W/state/replaced" 2>/dev/null | wc -l | tr -d ' ')" = "$1" ]; }
DMG=AI.WorkDeck-0.99.0-arm64.dmg; EXE=AI.WorkDeck.Setup.0.99.0.exe
ready() { # 0.98.1、0.99.0 都已发好的环境。每段只真跑一次，之后复制（里面写着目录的两个文件改一下）
  local base="$ROOT/$PART-ready" f
  if [ ! -d "$base" ]; then world; release 0.98.1; run; release 0.99.0; run; cp -Rp "$W" "$base"; echo "$W" > "$base/from"; return; fi
  N=$((N + 1)); W="$ROOT/$PART$N"; cp -Rp "$base" "$W"
  for f in srv/releases.json site-probe.py; do sed "s#$(cat "$base/from")/#$W/#g" "$base/$f" > "$W/$f"; done
}

edit() { python3 - "$W/web/installers/latest.json" "$W/edited.json" "$1" <<'EOF'
import hashlib, json, sys
d = json.load(open(sys.argv[1])); a = d['assets'][0]
D = 'https://dl.aiworkdeck.com/update/desktop/installers/'
exec(sys.argv[3]); json.dump(d, open(sys.argv[2], 'w'))
EOF
}
LOW='d["tag"] = "v0.98.1"; [x.update(name=x["name"].replace("0.99.0", "0.98.1")) for x in d["assets"]]'

part_record() {
echo "== 传桶与记录（要求 1、2，第 8 步）"
world; export SIZE=$(( ${BIG_MB:-101} * 1024 * 1024 ))
release 0.98.1; run; release 0.99.0; run; rc=$?
check "首次发版：退出 0" [ $rc = 0 ]
check "记录里的修改时间、大小、ETag 与桶里一致" python3 -c '
import json, sys
s = json.load(open(sys.argv[1] + "/state/state.json"))["objects"]; m = json.load(open(sys.argv[1] + "/bucket/meta"))
sys.exit(not (len(m) == 5 and set(s) == set(m) and all(s[n]["remote"] == m[n] for n in m)))' "$W"
check "安装包先到位，latest.json 最后换" [ "$(grep '^put ' "$W/bucket/ops" | tail -1)" = "put latest.json" ]
run; check "没变的文件第二轮一个都不传（清理那步也不传）" puts 0
run; check "第三轮也不传，不增加旧版本" [ "$(grep -c '^oldversion' "$W/bucket/ops")" = 0 ]
check "没有告警" mails 0
if [ -n "${OLD_SCRIPT:-}" ]; then
  RUN_SCRIPT="$OLD_SCRIPT" run; RUN_SCRIPT="$OLD_SCRIPT" run
  echo "     旧脚本一轮产生的旧版本："; grep '^oldversion' "$W/bucket/ops" | sed 's/^/       /'
  check "旧脚本每轮把安装包都重传一遍" [ "$(grep -c '^oldversion.*\(dmg\|exe\)' "$W/bucket/ops")" -ge 4 ]
fi
unset SIZE
ready; run FAKE_TZ="+0000 UTC"; check "ossutil 换一个时区显示时间，不当成变化" puts 0
ready; touch "$W/bucket/odd-ls"; overwrite $DMG "$W/srv/channels.json"; run; rc=$?
check "ls 的输出认不出来：算失败，不当成桶里是空的" [ $rc = 1 ]; check "  也不传" puts 0
}

part_replaced() {
echo "== 发新版与记录不一致（要求 3、5，第 9、12 步）"
ready; release 0.99.2; run; rc=$?
check "发新版：退出 0，传两个安装包和 latest.json" eval '[ $rc = 0 ] && puts 3'
check "发新版不当成与记录不一致：不另存、不告警" eval 'saved 0 && mails 0'
check "同一条线的上一版（已不在清单里）还留在桶里" eval 'inbucket $DMG && inbucket $EXE'
run; check "发新版后的下一轮不传" puts 0
ready; SALT=rebuilt release 0.99.0; rm "$W/web/installers/$DMG" "$W/web/installers/$EXE"; run; rc=$?
check "同一版重新打包：照常传，不告警" eval '[ $rc = 0 ] && puts 2 && mails 0'
for f in $DMG latest.json; do
  ready; good="$W/web/installers/$f"; printf 'other' > "$W/other"; overwrite "$f" "$W/other"; run; rc=$?
  check "桶里的 $f 与记录不一致：重传后内容恢复" eval '[ $rc = 0 ] && did "put $f" && puts 1 && same "$good" "$W/bucket/obj/$f"'
  check "  桶里那份存下来了" same "$W/other" "$W/state/replaced/$(ls "$W/state/replaced")"
  check "  记下了时间与 SHA-256" grep -q "\"at\": \"20.*$(sha "$W/other")" "$W/state/replaced.log"
  check "  邮件与短信都收到，写着 SHA-256" eval 'mailed "$(sha "$W/other")" && grep -q 下载站 "$W/inbox/sms"'
  check "  目录只有本用户能读" eval 'mode 700 "$W/state" && mode 700 "$W/state/replaced" && mode 600 "$W/state/replaced/"*'
  run; check "  下一轮不再传、不再告警" eval 'puts 0 && mails 1'
done
ready; overwrite $EXE "$W/web/installers/$EXE"; run
check "内容相同但被重新传过（只有修改时间变）：也认得出" eval 'did "put $EXE" && mailed 与上次传完时的记录不一致'
ready; gone $EXE
run; check "桶里的文件不见了：补传并告警" eval 'inbucket $EXE && mailed 不见了'
ready; overwrite $DMG "$W/srv/channels.json"; run MIN_FREE_BYTES=9000000000000000; rc=$?
check "存不下来：照样重传" eval '[ $rc = 0 ] && same "$W/web/installers/$DMG" "$W/bucket/obj/$DMG" && saved 0'
check "  告警里写明没存成" mailed '没有存成'
ready; overwrite $DMG "$W/srv/channels.json"; touch "$W/bucket/fail-get"; run
check "取不下来：照样重传，告警写明没存成" eval 'same "$W/web/installers/$DMG" "$W/bucket/obj/$DMG" && mailed 没有存成'
ready; overwrite $DMG "$W/srv/channels.json"; touch "$W/bucket/deny-$DMG"; run; rc=$?
check "重传没成：退出 1，告警写明" eval '[ $rc = 1 ] && mailed 重传没成'
run; check "  没换回来之前不重复另存" saved 1
rm "$W/bucket/deny-$DMG"; run; check "  能传以后换回来" same "$W/web/installers/$DMG" "$W/bucket/obj/$DMG"
ready; release 0.99.2; touch "$W/bucket/change-after-put"; run; rc=$?
check "传完再比一次：取回的内容不对就算没传成，latest.json 不换" eval '[ $rc = 1 ] && not did "put latest.json"'
check "  当轮就告警" mailed '刚传完就和服务器上的不一致'
run; rc=$?; check "  下一轮不悄悄补记录：另存、重传、再告警" eval '[ $rc = 0 ] && saved 1 && mailed 又变了 && did "put latest.json"'
ready; release 0.99.2; touch "$W/bucket/touch-after-get"; run; rc=$?
check "取回时内容对、随后又被传过一次：也算没传成，当轮告警" eval '[ $rc = 1 ] && not did "put latest.json" && mailed 刚传完就和服务器上的不一致'
ready; mkdir "$W/state/replaced"; python3 - "$W/state/replaced" "$DMG" <<'EOF2'
import sys, time
for i in range(120): open(time.strftime(sys.argv[1] + '/%Y%m%dT%H%M%SZ-', time.gmtime(time.time() + i)) + sys.argv[2], 'w').write('old')
EOF2
overwrite $DMG "$W/srv/channels.json"; run
check "同一秒已经存过一份：不盖掉，另存成新的" eval 'saved 121 && [ "$(grep -lx old "$W/state/replaced/"* | wc -l | tr -d " ")" = 120 ]'
for how in other same; do
  ready; good="$W/web/installers/$DMG"; printf 'other' > "$W/other"; overwrite $DMG "$W/other"; touch "$W/bucket/deny-$DMG"; run
  rm "$W/bucket/deny-$DMG"; printf 'again' > "$W/again"; [ $how = other ] || cp "$good" "$W/again"; overwrite $DMG "$W/again"; run; rc=$?
  check "上次重传没成，这轮文件又变了（${how}）：再存一份、重传、告警" eval '[ $rc = 0 ] && saved 2 && did "put $DMG" && same "$good" "$W/bucket/obj/$DMG" && mailed 又变了'
done
ready; gone $DMG; touch "$W/bucket/deny-$DMG"; run; rm "$W/bucket/deny-$DMG"; overwrite $DMG "$W/web/installers/$DMG"; run
check "不见了、补传没成，之后又有了：不悄悄补记录" eval 'saved 1 && did "put $DMG" && mailed 又变了'
ready; overwrite $DMG "$W/srv/channels.json"; touch "$W/bucket/deny-$DMG"; run MIN_FREE_BYTES=9000000000000000; check "上一轮没存成的" saved 0
run; check "  这一轮再存" saved 1
ready; release 0.99.2; touch "$W/bucket/die-after-put"; run; run; rc=$?
check "上一轮传到一半被打断：下一轮认得是自己传的，不告警" eval '[ $rc = 0 ] && mails 0 && saved 0'
ready; SALT=rebuilt release 0.99.0; rm "$W/web/installers/$DMG" "$W/web/installers/$EXE"; touch "$W/bucket/die-after-put"; run; run; rc=$?
check "  换掉桶里原有文件时被打断，也一样" eval '[ $rc = 0 ] && mails 0 && saved 0'
}

part_verify() {
echo "== 上传前核对（要求 4，第 10 步）"
ready; release 0.99.2 other; run; rc=$?
check "清单签名不对：什么都不传，退出 1，告警" eval '[ $rc = 1 ] && puts 0 && mailed 签名没通过'
check "  官网那份清单保留原来的" eval 'same "$W/web/manifest.json" "$W/srv/v0.99.0/manifest-cn.json" && same "$W/web/manifest.json.sig" "$W/srv/v0.99.0/manifest-cn.json.sig"'
check "  同一件事一轮里只告警一次" eval 'mails 1 && [ "$(grep -c 签名没通过 "$W/inbox/mail")" = 1 ]'
for extra in '{"schema": 2}' '{"profile": "clean"}' '{"brand": "other"}'; do
  ready; MANIFEST_EXTRA="$extra" release 0.99.2; run; rc=$?
  check "签名对，但不是这个产品的清单 ${extra}：不换、不传" eval '[ $rc = 1 ] && puts 0 && same "$W/web/manifest.json" "$W/srv/v0.99.0/manifest-cn.json"'
done
ready; MANIFEST_EXTRA='{"profile": "standard", "brand": "aiworkdeck"}' release 0.99.2; run; check "写明是标准版的清单照常用" puts 3
ready; release 0.99.2 main next; run; check "清单另带 .sig2：照常传" eval 'puts 3 && mails 0'
check "  .sig2 跟着清单一起换上" same "$W/web/manifest.json.sig2" "$W/srv/v0.99.2/manifest-cn.json.sig2"
release 0.99.3; run; check "  下一版没有 .sig2：旧的那份清掉" eval 'puts 3 && [ ! -e "$W/web/manifest.json.sig2" ]'
unsigned() { # unsigned <删掉哪些签名文件>：Release 列表里去掉它们
  python3 - "$W/srv/releases.json" "$1" <<'EOF'
import json, re, sys
r = json.load(open(sys.argv[1], encoding='utf-8')); r[0]['assets'] = [a for a in r[0]['assets'] if not re.search(sys.argv[2], a['name'])]
json.dump(r, open(sys.argv[1], 'w'))
EOF
}
halted() { check "$1：什么都不传，退出 1，只告警一次" eval '[ $rc = 1 ] && puts 0 && mails 1 && mailed 缺签名文件 && [ "$(grep -c 桶里 "$W/inbox/mail")" = 0 ]'
  check "  官网那份清单和 latest.json 保留原来的" eval 'same "$W/web/manifest.json" "$W/srv/v0.99.0/manifest-cn.json" && same "$W/web/manifest.json.sig" "$W/srv/v0.99.0/manifest-cn.json.sig" && grep -q v0.99.0 "$W/web/installers/latest.json"'; }
ready; unsigned '\.sig$'; run; rc=$?; halted "同一版的清单没有 .sig"
ready; unsigned '\.sig$'; gone AI.WorkDeck-0.99.0-arm64.dmg; run; rc=$?; check "同一版、桶里还缺一个安装包：也不拿官网旧清单来核、不补传" eval '[ $rc = 1 ] && puts 0 && mailed 缺签名文件'
ready; release 0.99.2; unsigned '\.sig$'; run; rc=$?; halted "新版的清单没有 .sig"
release 0.99.2; run; rc=$?; check "  签名补上以后照常" eval '[ $rc = 0 ] && puts 3 && mails 1'
ready; rm "$W/srv/v0.99.0/manifest.json.sig" "$W/srv/v0.99.0/manifest-cn.json.sig"; cp "$W/web/manifest.json.sig" "$W/srv/v0.99.0/keep"; run; rc=$?
check "签名文件没下载到：什么都不传，退出 1，告警" eval '[ $rc = 1 ] && puts 0 && mailed 缺签名文件 && same "$W/web/manifest.json.sig" "$W/srv/v0.99.0/keep"'
PUBKEYS="$(cat "$ROOT/keys/main.pub" "$ROOT/keys/next.pub")"
ready; release 0.99.2 main next; unsigned '\.sig$'; run; rc=$?; halted "只有 .sig2、没有 .sig"
ready; release 0.99.2 other next; run; rc=$?
check "只有 .sig2 能用公钥表里第二把验过：照常换清单、照常传" eval '[ $rc = 0 ] && puts 3 && same "$W/web/manifest.json" "$W/srv/v0.99.2/manifest-cn.json"'
check "  并且告警，只告一次" eval 'mails 1 && mailed "第二个签名" && run && mails 1'
release 0.99.3 next; run; check ".sig 用第二把签：不告警" eval 'puts 3 && mails 1'
unset PUBKEYS
for f in $DMG AI.WorkDeck-0.98.1-arm64.dmg; do
  ready; spoil "$W/web/installers/$f"; run; rc=$?
  check "服务器上的 $f 坏了（大小没变）：不传，桶里还是好的" eval '[ $rc = 1 ] && puts 0 && same "$W/bucket/obj/$f" "$W/srv/v${f:12:6}/$f"'
  check "  告警" mailed "服务器上的 $f 与清单里的大小或 SHA-256 不一致"
done
ready; printf 'BAD' >> "$W/web/installers/AI.WorkDeck-0.98.1-arm64.dmg"; run; check "大小不对也不传" eval 'puts 0 && mailed 不一致'
ready; printf BAD > "$W/web/installers/AI.WorkDeck-0.98.1-arm64.dmg"; overwrite AI.WorkDeck-0.98.1-arm64.dmg "$W/srv/channels.json"; run; run
check "两边都坏：另存一份，不传，告警写明没有重传" eval 'puts 0 && saved 1 && mailed 没有重传'
ready; cp "$W/srv/channels.json" "$W/web/installers/AI.WorkDeck-0.98.0-extra.dmg"; run
check "清单里没有的安装包：不传，告警" eval 'puts 0 && mailed 不在清单里'
ready; release 0.99.2; touch "$W/bucket/deny-AI.WorkDeck.Setup.0.99.2.exe"; run; rc=$?
check "安装包没推上去：latest.json 桶里和本地都不换" eval '[ $rc = 1 ] && not did "put latest.json" && grep -q v0.99.0 "$W/web/installers/latest.json"'
}

part_latest() {
echo "== latest.json（要求 4，第 11 步）"
reject() { # reject <说明> <改法> <告警里要有的话>
  local why="$3"; ready; cp "$W/bucket/obj/latest.json" "$W/before.json"; edit "$2"; push_latest "$W/edited.json"; rc=$?
  check "$1：不传，桶里原来的还在，告警" eval '[ $rc = 1 ] && puts 0 && same "$W/before.json" "$W/bucket/obj/latest.json" && mailed "$why"'
}
reject "文件名改了" 'a["name"] = "AI.WorkDeck-0.99.0-other.dmg"' 文件名与清单不一致
reject "少列一个文件" 'd["assets"].pop()' 文件名与清单不一致
reject "大小改了" 'a["size"] += 1' 大小与清单不一致
reject "校验值不对" 'a["sha256"] = "0" * 64' 校验值与清单不一致
reject "下载地址换成别的域名" 'a["url"] = "https://dl.example.com/update/desktop/installers/" + a["name"]' 下载地址不是
reject "多个下载地址里有一个是别的域名" 'a["urls"] = [D + a["name"], "https://dl.aiworkdeck.com.example.com/update/desktop/installers/" + a["name"]]' 下载地址不是
reject "下载地址指向另一个文件" 'a["url"] = D + d["assets"][1]["name"]' 下载地址不是
reject "多出不认识的字段" 'a["download"] = "https://dl.example.com/x"' 不认识的字段
reject "最外层多出不认识的字段" 'd["note"] = "x"' 不认识的字段
reject "发布时间里有别的东西" 'd["publishedAt"] = "2026-12-30<b>"' 发布时间格式不对
reject "发布时间末尾多一个换行" 'd["publishedAt"] += "\n"' 发布时间格式不对
reject "版本号不带 v" 'd["tag"] = "0.99.0"' 格式不对
reject "版本号末尾多一个换行" 'd["tag"] += "\n"' 格式不对
reject "版本号改高" 'd["tag"] = "v9.0.0"' 不是清单里最高的
reject "版本号改低（文件也换成那一版的）" "$LOW" '比上一轮的 0.99.0 低'
check "  同时不是清单里最高的" mailed '不是清单里最高的 0.99.0'
ready; edit 'a["sha256"] = hashlib.sha256(open(sys.argv[1].replace("latest.json", a["name"]), "rb").read()).hexdigest(); a["url"] = D + a["name"]'
push_latest "$W/edited.json"; rc=$?; check "校验值和下载地址都对：照常传" eval '[ $rc = 0 ] && did "put latest.json" && mails 0'
ready; edit "$LOW"; push_latest "$W/edited.json" ALLOW_DOWNGRADE_TO=0.98.0; rc=$?
check "放行的不是这个版本：仍不传，说明没有用到" eval '[ $rc = 1 ] && puts 0 && said 没有用到人工放行'
touch "$W/bucket/deny-latest.json"; push_latest "$W/edited.json" ALLOW_DOWNGRADE_TO=0.98.1; rc=$?; rm "$W/bucket/deny-latest.json"
check "放行了但没传成：返回 1，不写退版本的记录" eval '[ $rc = 1 ] && [ ! -e "$W/state/downgrades.log" ]'
push_latest "$W/edited.json"; rc=$?; check "  也不留下放行" eval '[ $rc = 1 ] && puts 0'
push_latest "$W/edited.json" ALLOW_DOWNGRADE_TO=0.98.1; rc=$?
check "人工放行：退到 0.98.1" eval '[ $rc = 0 ] && same "$W/edited.json" "$W/bucket/obj/latest.json"'
check "  留了记录（时间、从哪版到哪版、谁）" grep -qE '^20.*Z 0\.99\.0 -> 0\.98\.1 by .+' "$W/state/downgrades.log"
push_latest "$W/edited.json"; rc=$?; check "  之后每小时那轮不用再放行" eval '[ $rc = 0 ] && puts 0'
cp "$W/web/manifest.json" "$W/keep"; cp "$W/web/manifest.json.sig" "$W/keep.sig"
release 0.99.2; cp "$W/srv/v0.99.2/manifest.json" "$W/srv/v0.99.2/manifest.json.sig" "$W/web/"; push_latest "$W/edited.json"; rc=$?
check "  清单最高版本变了：放行失效" eval '[ $rc = 1 ] && mailed "不是清单里最高的 0.99.2"'
cp "$W/keep" "$W/web/manifest.json"; cp "$W/keep.sig" "$W/web/manifest.json.sig"
edit "$LOW; a['size'] += 1"; push_latest "$W/edited.json" ALLOW_DOWNGRADE_TO=0.98.1; rc=$?
check "  放行只管版本号，文件对不上照样不传" eval '[ $rc = 1 ] && puts 0 && said "人工放行退到 0.98.1" && said 大小与清单不一致'
# 整条脚本：撤回最新的 Release，列表里最新的变成上一版
ready; release 0.99.2; run; hide v0.99.2
run; rc=$?; check "撤回最新版：没放行就停在原来的 latest.json" eval '[ $rc = 1 ] && grep -q v0.99.2 "$W/bucket/obj/latest.json" && mailed 比上一轮的'
run ALLOW_DOWNGRADE_TO=0.99.0 FORCE=1; rc=$?; check "  放行后退回；清单最高版本就是这一版，不留放行；下一轮照常" eval '[ $rc = 0 ] && grep -q v0.99.0 "$W/bucket/obj/latest.json" && grep -q "\"allowed\": \[\]" "$W/state/state.json" && run'
ready; release 0.99.2; run; hide v0.99.2; rm -rf "$W/state"; run ALLOW_DOWNGRADE_TO=0.99.0 FORCE=1; rc=$?
check "记录丢了又要撤回：被撤回的安装包还在盘上时停下，返回 1" eval '[ $rc = 1 ] && puts 0 && mailed "0.99.2.*不在清单里"'
mkdir "$W/away"; mv "$W/web/installers/"*0.99.2* "$W/away/"; run ALLOW_DOWNGRADE_TO=0.99.0 FORCE=1; rc=$?
check "  移走后再跑：退回去了，桶里被撤回的也删掉" eval '[ $rc = 0 ] && grep -q v0.99.0 "$W/bucket/obj/latest.json" && not inbucket AI.WorkDeck.Setup.0.99.2.exe && grep -q -- "0.99.2 -> 0.99.0" "$W/state/downgrades.log"'
run; rc=$?; check "  下一轮照常" eval '[ $rc = 0 ] && puts 0'
ready; run ALLOW_DOWNGRADE_TO=0.99.0 FORCE=1; check "本来就是这一版：不写退版本的记录" eval '[ ! -e "$W/state/downgrades.log" ] && said 没有用到人工放行'
ready; release 0.99.2; run; release 0.100.0; run; rc=$?
check "0.99.2 之后发 0.100.0：认得是更高的版本" eval '[ $rc = 0 ] && puts 3 && mails 0 && inbucket AI.WorkDeck-0.99.2-arm64.dmg && not inbucket $DMG'
}

part_busy() {
echo "== 撞上别的在跑"
ready; mkdir "$W/busy"; printf '#!/bin/sh\nexit 1\n' > "$W/busy/flock"; chmod +x "$W/busy/flock"; BUSY="PATH=$W/busy:$ROOT/shim:$PATH"
run "$BUSY"; rc=$?; check "每小时那次：返回 0" [ $rc = 0 ]
run "$BUSY" FORCE=1; rc=$?; check "FORCE=1：说明没有执行，返回非 0" eval '[ $rc != 0 ] && said 没有执行'
run "$BUSY" ALLOW_DOWNGRADE_TO=0.98.1; rc=$?; check "退版本：说明没有执行，返回非 0" eval '[ $rc != 0 ] && said 没有执行'
touch "$W/marker"; run PUSH_MARKER="$W/marker"; rc=$?; check "让路标记在，每小时那次：返回 0" [ $rc = 0 ]
run PUSH_MARKER="$W/marker" ALLOW_DOWNGRADE_TO=0.98.1; rc=$?; check "让路标记在，退版本：说明没有执行，返回非 0" eval '[ $rc != 0 ] && said 没有执行'
run PUSH_MARKER="$W/marker" FORCE=1; rc=$?; check "让路标记在，FORCE=1：照常跑" eval '[ $rc = 0 ] && said done'
python3 -c 'import fcntl, os, sys, time
f = open(sys.argv[1] + "/state/.lock", "w"); fcntl.flock(f, fcntl.LOCK_EX); open(sys.argv[1] + "/held", "w")
while os.path.exists(sys.argv[1] + "/held"): time.sleep(.1)' "$W" & holder=$!
while [ ! -e "$W/held" ]; do sleep .1; done
mkdir "$W/state/tmp"; touch "$W/state/tmp/theirs"; overwrite $DMG "$W/srv/channels.json"; push_latest "$W/web/installers/latest.json"; rc=$?
check "记录正被另一个进程用着：不动它的临时目录，不传，返回 1" eval '[ $rc = 1 ] && [ -e "$W/state/tmp/theirs" ] && puts 0 && said 没有执行'
rm "$W/held"; wait $holder; push_latest "$W/web/installers/latest.json"; rc=$?; check "  放开以后照常" eval '[ $rc = 0 ] && puts 1'
ready; release 0.99.2; touch "$W/bucket/kill-parent"; run; rc=$?
check "传到一半被强行结束：钥匙文件只在 0700 的临时目录里" eval '[ $rc = 1 ] && mode 700 "$W/state/tmp" && mode 600 "$W/state/tmp/ossutil.conf"'
run; rc=$?; check "  下一轮清掉" eval '[ $rc = 0 ] && [ ! -e "$W/state/tmp" ] && not grep -rq test-secret "$W/state"'
ready; gone $DMG; mkdir -m 755 "$W/state/tmp"; touch "$W/state/tmp/stale" "$W/bucket/kill-parent"; push_latest "$W/web/installers/latest.json"
check "  一开头就清空重建，不用上一轮留下的目录" eval 'mode 700 "$W/state/tmp" && [ -e "$W/state/tmp/ossutil.conf" ] && [ ! -e "$W/state/tmp/stale" ]'
ready; release 0.99.2; touch "$W/bucket/term-parent"; run; rc=$?; check "被正常结束：当场就清掉" eval '[ $rc = 1 ] && [ ! -e "$W/state/tmp" ]'
}

part_first() {
echo "== 没有记录时（第一次运行）"
ready; rm -rf "$W/state"; run; rc=$?
check "桶里和核过的文件一样：补记录，不传，不告警" eval '[ $rc = 0 ] && puts 0 && mails 0 && saved 0'
run; check "  第二轮按记录比对，不再取回" eval 'puts 0 && ! grep -q "^get " "$W/bucket/ops"'
ready; rm -rf "$W/state"; python3 -c 'import sys; sys.stdout.write("X"*4000)' > "$W/other"; overwrite $DMG "$W/other"; run; rc=$?
check "其中一个大小相同、内容不同：只处理这一个" eval '[ $rc = 0 ] && puts 1 && saved 1 && same "$W/web/installers/$DMG" "$W/bucket/obj/$DMG"'
check "  告警写明是首次核对" mailed 首次核对
ready; rm -rf "$W/state"; edit 'a["url"] = "https://dl.example.com/x"'; overwrite latest.json "$W/edited.json"; run
check "latest.json 首次也核：不对就另存、换回、告警" eval 'puts 1 && saved 1 && mailed "latest.json.*首次核对"'
ready; release 0.99.2; rm -rf "$W/state"; run; rc=$?
check "首次正赶上发新版：旧的 latest.json 照常换，不告警" eval '[ $rc = 0 ] && puts 3 && mails 0 && saved 0'
ready; release 0.99.2; run; rm -rf "$W/state"; run; rc=$?
check "首次时上一版已不在清单里：用它自己那版的清单核，不误报" eval '[ $rc = 0 ] && puts 0 && mails 0'
ready; release 0.99.2; run; rm -rf "$W/state"; cp "$W/srv/v0.98.1/manifest.json.sig" "$W/srv/v0.99.0/manifest.json.sig"; run; rc=$?
check "  那一版的清单验不过签：不放行，告警" eval '[ $rc = 1 ] && puts 0 && mailed 不在清单里'
ready; printf '{oops' > "$W/state/state.json"; run; rc=$?
check "记录坏了：旧记录留存，按首次处理" eval '[ $rc = 0 ] && puts 0 && mails 0 && ls "$W/state/"state.json.bad-* >/dev/null'
ready; release 0.99.2; run; hide v0.99.0; run; rc=$?
check "上一版已不在 Release 列表里：按记录核，不误报" eval '[ $rc = 0 ] && puts 0 && mails 0'
ready; rm -rf "$W/state"; edit "$LOW"; cp "$W/edited.json" "$W/web/installers/latest.json"; push_latest "$W/edited.json" ALLOW_DOWNGRADE_TO=0.98.1
check "首次时桶里的 latest.json 版本更高：另存、告警" eval 'saved 1 && mailed "latest.json.*首次核对"'
ready; release 0.99.2; run PYTHONUTF8=0 PYTHONCOERCECLOCALE=0; rc=$?
check "没有 UTF-8 环境、发版说明是中文：照常跑完" eval '[ $rc = 0 ] && puts 3'
ready; release 0.99.2; python3 - "$W" <<'EOF'
import json, sys
f = sys.argv[1] + '/srv/releases.json'; r = json.load(open(f, encoding='utf-8'))
json.dump(r[0]['assets'], open(sys.argv[1] + '/bucket/assets.json', 'w')); r[0]['assets'] = []
json.dump(r, open(f, 'w', encoding='utf-8'), ensure_ascii=False)
EOF
run PYTHONUTF8=0 PYTHONCOERCECLOCALE=0; rc=$?; check "  列表里资产为空、按 id 重取时也一样" eval '[ $rc = 0 ] && puts 3 && said "assets = 6"'
ready; rm -rf "$W/state"; edit "$LOW"; push_latest "$W/edited.json"; check "没有记录时版本号仍不能比服务器上那份低" mailed 比上一轮的
}

part_broken() {
echo "== 记录坏了"
for how in 'del s["last"]' 's["last"] = "abc"' 's["x"] = 1' 'del s["sent"]' 's["sent"] = {"a": "b"}' 's["unsent"] = [{"key": "a"}]' 's["unsent"] = {}' \
  's["allowed"] = "0.99.0"' 's["allowed"] = [1, 2]' 's["objects"] = []' 'del o["remote"]' 'o["remote"] = "x"' 'o["remote"][1] = "5"' 'o["sha256"] = None' \
  'o["version"] = 1' 'o["pending"] = 1' 'o["aside"] = {}' 'o["aside"] = {"remote": None, "why": "", "note": "", "saved": 1}'; do
  ready; L="$W/web/installers/latest.json"; state "$how"; push_latest "$L"; rc=$?
  check "记录缺字段或类型不对（${how}）：改名留存后重建" eval '[ $rc = 0 ] && puts 0 && mails 0 && ls "$W/state/"state.json.bad-* >/dev/null && push_latest "$L" && puts 0'
done
}

part_alert() {
echo "== 告警（要求 6）"
ready; overwrite $DMG "$W/srv/channels.json"; touch "$W/inbox/down"; run; check "发不出去：不算发过" mails 0
rm "$W/inbox/down"; run; check "  下一轮补发" eval 'mails 1 && mailed "$DMG"'
run; check "  补发后不重复" mails 1
ready; printf BAD > "$W/web/installers/AI.WorkDeck-0.98.1-arm64.dmg"; run; run; run; check "同一个问题每小时重复出现，只发一次" mails 1
touch "$W/bucket/fail-ls"; run; rc=$?; run; check "  中间有一轮因为别的失败没查到它：不当成恢复，不再发" eval '[ $rc = 1 ] && [ ! -e "$W/bucket/fail-ls" ] && mails 1'
cp "$W/srv/v0.98.1/AI.WorkDeck-0.98.1-arm64.dmg" "$W/web/installers/"; run; check "  恢复正常：不发" mails 1
printf BAD > "$W/web/installers/AI.WorkDeck-0.98.1-arm64.dmg"; run; check "  又出现同一个问题：再发" mails 2
spoil "$W/web/installers/$EXE"; run; check "  另一个问题：只发新的那条" eval 'mails 3 && [ "$(grep -c "服务器上的 AI.WorkDeck-0.98.1" "$W/inbox/mail")" = 2 ]'
state 's["sent"] = {k: t - 86401 for k, t in s["sent"].items()}'; run; check "  过了 24 小时还没好：再发一次" mails 4
ready; overwrite $DMG "$W/srv/channels.json"; touch "$W/inbox/down"; run
spoil "$W/web/installers/$EXE"; run; run
state 's["unsent"] += [{"key": "push:%d" % i, "text": "x", "texted": False} for i in range(30)]'; run; rm "$W/inbox/down"; run
check "发不出去的攒了很多：最早那条还在，每件事只有一条" eval 'mails 1 && [ "$(grep -c "桶里的 $DMG" "$W/inbox/mail")" = 1 ] && [ "$(grep -c "服务器上的 $EXE" "$W/inbox/mail")" = 1 ]'
for how in down raise odd; do
  ready; overwrite $DMG "$W/srv/channels.json"; touch "$W/inbox/$how-mail"; run; run
  check "邮件没发成（${how}）：短信照发，只发一次" eval 'mails 0 && texts 1'
  rm "$W/inbox/$how-mail"; run; run; check "  邮件好了以后补发详情，短信不重复" eval 'mails 1 && mailed "$DMG" && texts 1'
  ready; overwrite $DMG "$W/srv/channels.json"; touch "$W/inbox/$how-sms"; run; run
  check "短信没发成（${how}）：邮件照发，只发一次" eval 'mails 1 && texts 0'
done
ready; overwrite $DMG "$W/srv/channels.json"; touch "$W/inbox/down-mail"; run; overwrite $EXE "$W/srv/channels.json"; run
check "邮件一直没发成、又出了新问题：再发一条短信" texts 2
ready; overwrite $DMG "$W/srv/channels.json"; rm "$W/site-probe.py"; run; rc=$?
check "拨测脚本不在：不影响重传，留着下轮再发" eval '[ $rc = 0 ] && same "$W/web/installers/$DMG" "$W/bucket/obj/$DMG" && grep -q "$DMG" "$W/state/state.json" && grep -q 告警没发出去 "$W/out.log"'
}

part_prune() {
echo "== 清理旧包（要求 7）与其他"
ready; release 0.99.2; run
check "桶里只剩最新两版和 latest.json" [ "$(ls "$W/bucket/obj" | tr '\n' ' ')" = "$DMG AI.WorkDeck-0.99.2-arm64.dmg $EXE AI.WorkDeck.Setup.0.99.2.exe latest.json " ]
check "删掉的旧包不再留在记录里" not grep -q 0.98.1 "$W/state/state.json"
check "清理只逐个删，不用 sync" eval '[ "$(grep -c "^argv rm -f oss://" "$W/bucket/ops")" = 2 ] && not grep -q "^argv sync" "$W/bucket/ops"'
kept() { check "$1：桶里一个都不删，告警" eval '[ "$(ls "$W/bucket/obj" | wc -l | tr -d " ")" = 6 ] && puts 0 && mailed 一个都没有删 && said OSS.旧包清理失败'; }
I=web/installers
more() { ready; overwrite junk.dmg "$W/srv/channels.json"; }
more; rm "$W/$I/"*; prune_only; kept "服务器的 installers 目录是空的"
more; rm "$W/$I/"*.dmg "$W/$I/"*.exe; prune_only; kept "只剩 latest.json"
more; rm "$W/$I/latest.json"; prune_only; kept "没有 latest.json"
more; rm -r "$W/$I"; prune_only; kept "目录不在"
more; rm "$W/$I/$EXE"; prune_only; kept "缺一个安装包"
more; printf x >> "$W/$I/$DMG"; prune_only; kept "有一个大小不对"
more; rm "$W/$I/$DMG"; mkdir "$W/$I/$DMG"; prune_only; kept "同名的是目录"
for x in dmg exe; do more; edit "d['assets'] = [x for x in d['assets'] if not x['name'].endswith('$x')]"; cp "$W/edited.json" "$W/$I/latest.json"; prune_only; kept "latest.json 里没有 .${x}"; done
prune_only; check "  同一件事不重复告警" mails 1
more; mkdir "$W/$I/sub"; printf x > "$W/$I/sub/a.txt"; printf x > "$W/$I/.new.exe.part"; printf x > "$W/$I/-lead.dmg"; printf x > "$W/$I/a[1].dmg"; printf x > "$W/$I/old.exe.part"; mkdir "$W/$I/dir.dmg"
for n in dir.dmg old.exe.part sub/a.txt note.txt 'a b.dmg' 'a*.dmg' 'a[1].dmg' a1.dmg -lead.dmg; do overwrite "$n" "$W/srv/channels.json"; done
prune_only; rc=$?; check "多出来的逐个删掉（.part、子目录、特殊文件名、服务器上同名的是目录都算），不传任何文件" eval '[ $rc = 0 ] && puts 0 && [ "$(grep "^del " "$W/bucket/ops" | sort | tr "\n" "|")" = "del a b.dmg|del a*.dmg|del a1.dmg|del dir.dmg|del junk.dmg|del note.txt|del old.exe.part|del sub/a.txt|" ]'
check "  服务器上有的安装包留着" eval 'inbucket "a[1].dmg" && inbucket -lead.dmg && inbucket $DMG'
more; touch "$W/bucket/deny-rm"; run; rc=$?; check "删不掉：照旧只写日志，下一轮再试" eval '[ $rc = 0 ] && said OSS.旧包清理失败 && inbucket junk.dmg'
rm "$W/bucket/deny-rm"; run; check "  下一轮删掉" not inbucket junk.dmg
ready; overwrite junk.dmg "$W/srv/channels.json"; touch -t 203001010000 "$W/web/installers/"*; printf z > "$W/web/installers/note.txt"; run
check "只删多出来的：服务器上文件的时间变新、多出别的文件，也不传" eval 'did "del junk.dmg" && puts 0'
ready; run AWD_REVALIDATE_URLS=http://site.invalid/r AWD_REVALIDATE_TOKEN=test-token
check "回调官网：口令从标准输入给 curl" [ "$(cat "$W/bucket/curl-stdin")" = "authorization: Bearer test-token" ]
check "  curl 的命令行和环境里都没有口令和钥匙" not grep -q 'test-token\|test-secret\|test-id' "$W/bucket/curl-seen"
check "  ossutil 的环境里也没有" not grep -q '^leak' "$W/bucket/ops"
check "钥匙不出现在命令行、日志、记录和告警里" eval '! grep -rq test-secret "$W/bucket" "$W/state" "$W/inbox" "$W/out.log"'
check "脚本里的公钥就是仓里的更新公钥" eval '( for k in "$HERE"/../brand/aiworkdeck/keys/update*.pub.pem; do grep -qF "$(sed "/-----/d" "$k")" "$SCRIPT" || exit 1; done )'
}

# 各段互不相干，同时跑（各用各的目录），再按次序打印
PARTS="${PARTS:-record replaced verify latest busy first broken alert prune}"
for p in $PARTS; do (PART=$p; "part_$p"; exit "$FAIL") > "$ROOT/$p.log" 2>&1 & echo $! > "$ROOT/$p.pid"; done
for p in $PARTS; do wait "$(cat "$ROOT/$p.pid")" || FAIL=1; cat "$ROOT/$p.log"; done

if [ "$FAIL" = 0 ]; then printf '\033[32m[oss] 全部通过\033[0m\n'; else printf '\033[31m[oss] 有失败\033[0m\n'; fi
exit "$FAIL"
