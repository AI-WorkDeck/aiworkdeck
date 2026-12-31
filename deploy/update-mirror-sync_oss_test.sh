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
elif cmd == 'sync':
    assert rest[1] == base
    extra = [n for n in meta if not hit(n) and not (os.path.isfile(rest[0] + n) and not hit(n))]
    ops('sync-begin'); copy_dir(rest[0])
    if '--delete' in opt: [rm(n) for n in extra]
    ops('sync-end')
else: sys.exit('fake ossutil: ' + cmd)
EOF
chmod +x "$ROOT/shim/ossutil"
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
    json.dump({'schema': 1, 'latestMajor': max(channels), 'channels': channels}, open(d + '/' + n, 'w'), indent=2)
    sign(d + '/' + n, key, '.sig'); add(n); add(n + '.sig')
    if key2: sign(d + '/' + n, key2, '.sig2'); add(n + '.sig2')
rf = w + '/srv/releases.json'
rels = [r for r in (json.load(open(rf)) if os.path.exists(rf) else []) if r['tag_name'] != 'v' + v]
rels.insert(0, {'id': 1, 'tag_name': 'v' + v, 'draft': False, 'prerelease': False, 'published_at': '2026-12-30T06:00:15Z', 'assets': assets})
json.dump(rels, open(rf, 'w'))
EOF
release() { python3 "$ROOT/mk.py" "$W" "$ROOT/keys" "$1" "${2:-main}" "${3:-}"; }

N=0
world() { # 每个用例一套全新的目录
  N=$((N + 1)); W="$ROOT/$PART$N"; mkdir -p "$W/srv" "$W/web/assets" "$W/web/installers" "$W/bucket" "$W/inbox"
  cat > "$W/site-probe.py" <<EOF
import json, os
CONF = '$W/probe.json'
def send(kind, line):
    if os.path.exists('$W/inbox/down'): return False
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
ready; python3 - "$W/bucket" $EXE <<'EOF'
import json, os, sys
m = json.load(open(sys.argv[1] + '/meta')); del m[sys.argv[2]]; json.dump(m, open(sys.argv[1] + '/meta', 'w')); os.remove(sys.argv[1] + '/obj/' + sys.argv[2])
EOF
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
ready; release 0.99.2; touch "$W/bucket/die-after-put"; run; run; rc=$?
check "上一轮传到一半被打断：下一轮认得是自己传的，不告警" eval '[ $rc = 0 ] && mails 0 && saved 0'
ready; SALT=rebuilt release 0.99.0; rm "$W/web/installers/$DMG" "$W/web/installers/$EXE"; touch "$W/bucket/die-after-put"; run; run; rc=$?
check "  换掉桶里原有文件时被打断，也一样" eval '[ $rc = 0 ] && mails 0 && saved 0'
}

part_verify() {
echo "== 上传前核对（要求 4，第 10 步）"
ready; release 0.99.2 other; run; rc=$?
check "清单签名不对：什么都不传，退出 1，告警" eval '[ $rc = 1 ] && puts 0 && mailed 签名没通过'
ready; release 0.99.2 main next; run; check "清单另带 .sig2：照常传" eval 'puts 3 && mails 0'
ready; release 0.99.2 other next; rm -f "$W/x"; cp "$W/srv/v0.99.2/manifest-cn.json.sig2" "$W/web/manifest.json.sig2"
PUBKEYS="$(cat "$ROOT/keys/main.pub" "$ROOT/keys/next.pub")"; printf '{}' > "$W/x"
run; check "公钥表里有两把、.sig 用第二把签的 .sig2 能认" eval 'puts 3 && mails 0'; unset PUBKEYS
for f in $DMG AI.WorkDeck-0.98.1-arm64.dmg; do
  ready; python3 -c 'import sys; f=open(sys.argv[1],"r+b"); f.write(b"BAD")' "$W/web/installers/$f"; run; rc=$?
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
reject "版本号改高" 'd["tag"] = "v9.0.0"' 不是清单里最高的
reject "版本号改低（文件也换成那一版的）" "$LOW" '比上一轮的 0.99.0 低'
check "  同时不是清单里最高的" mailed '不是清单里最高的 0.99.0'
ready; edit 'a["sha256"] = hashlib.sha256(open(sys.argv[1].replace("latest.json", a["name"]), "rb").read()).hexdigest(); a["url"] = D + a["name"]'
push_latest "$W/edited.json"; rc=$?; check "校验值和下载地址都对：照常传" eval '[ $rc = 0 ] && did "put latest.json" && mails 0'
ready; edit "$LOW"; push_latest "$W/edited.json" ALLOW_DOWNGRADE_TO=0.98.0; rc=$?
check "放行的不是这个版本：仍不传" eval '[ $rc = 1 ] && puts 0'
push_latest "$W/edited.json" ALLOW_DOWNGRADE_TO=0.98.1; rc=$?
check "人工放行：退到 0.98.1" eval '[ $rc = 0 ] && same "$W/edited.json" "$W/bucket/obj/latest.json"'
check "  留了记录（时间、从哪版到哪版、谁）" grep -qE '^20.*Z 0\.99\.0 -> 0\.98\.1 by .+' "$W/state/downgrades.log"
push_latest "$W/edited.json"; check "  之后每小时那轮不用再放行" eval '[ $? = 0 ] && puts 0'
edit 'a["size"] += 1'; push_latest "$W/edited.json" ALLOW_DOWNGRADE_TO=0.99.0; check "  放行只管版本号，文件对不上照样不传" puts 0
# 整条脚本：撤回最新的 Release，列表里最新的变成上一版
ready; release 0.99.2; run; python3 - "$W/srv/releases.json" <<'EOF'
import json, sys
r = json.load(open(sys.argv[1])); json.dump(r[1:], open(sys.argv[1], 'w'))
EOF
run; rc=$?; check "撤回最新版：没放行就停在原来的 latest.json" eval '[ $rc = 1 ] && grep -q v0.99.2 "$W/bucket/obj/latest.json" && mailed 比上一轮的'
run ALLOW_DOWNGRADE_TO=0.99.0 FORCE=1; rc=$?; check "  放行后退回，下一轮照常" eval '[ $rc = 0 ] && grep -q v0.99.0 "$W/bucket/obj/latest.json" && run'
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
ready; rm -rf "$W/state"; edit "$LOW"; push_latest "$W/edited.json"; check "没有记录时版本号仍不能比服务器上那份低" mailed 比上一轮的
}

part_alert() {
echo "== 告警（要求 6）"
ready; overwrite $DMG "$W/srv/channels.json"; touch "$W/inbox/down"; run; check "发不出去：不算发过" mails 0
rm "$W/inbox/down"; run; check "  下一轮补发" eval 'mails 1 && mailed "$DMG"'
run; check "  补发后不重复" mails 1
ready; printf BAD > "$W/web/installers/AI.WorkDeck-0.98.1-arm64.dmg"; run; run; run; check "同一个问题每小时重复出现，只发一次" mails 1
ready; overwrite $DMG "$W/srv/channels.json"; rm "$W/site-probe.py"; run; rc=$?
check "拨测脚本不在：不影响重传，留着下轮再发" eval '[ $rc = 0 ] && same "$W/web/installers/$DMG" "$W/bucket/obj/$DMG" && grep -q "$DMG" "$W/state/state.json" && grep -q 告警没发出去 "$W/out.log"'
}

part_prune() {
echo "== 清理旧包（要求 7）与其他"
ready; release 0.99.2; run
check "桶里只剩最新两版和 latest.json" [ "$(ls "$W/bucket/obj" | tr '\n' ' ')" = "$DMG AI.WorkDeck-0.99.2-arm64.dmg $EXE AI.WorkDeck.Setup.0.99.2.exe latest.json " ]
check "删掉的旧包不再留在记录里" not grep -q 0.98.1 "$W/state/state.json"
check "清理带 -u" grep -q '^argv sync .* -u ' "$W/bucket/ops"
ready; overwrite junk.dmg "$W/srv/channels.json"; touch -t 203001010000 "$W/web/installers/"*; printf z > "$W/web/installers/note.txt"; run
check "只删多出来的：服务器上文件的时间变新、多出别的文件，也不传" eval 'did "del junk.dmg" && puts 0'
check "钥匙不出现在命令行、日志、记录和告警里" eval '! grep -rq test-secret "$W/bucket" "$W/state" "$W/inbox" "$W/out.log"'
check "脚本里的公钥就是仓里的更新公钥" eval 'for k in "$HERE"/../brand/aiworkdeck/keys/update*.pub.pem; do grep -qF "$(sed "/-----/d" "$k")" "$SCRIPT" || exit 1; done'
}

# 各段互不相干，同时跑（各用各的目录），再按次序打印
PARTS="${PARTS:-record replaced verify latest first alert prune}"
for p in $PARTS; do (PART=$p; "part_$p"; exit "$FAIL") > "$ROOT/$p.log" 2>&1 & echo $! > "$ROOT/$p.pid"; done
for p in $PARTS; do wait "$(cat "$ROOT/$p.pid")" || FAIL=1; cat "$ROOT/$p.log"; done

if [ "$FAIL" = 0 ]; then printf '\033[32m[oss] 全部通过\033[0m\n'; else printf '\033[31m[oss] 有失败\033[0m\n'; fi
exit "$FAIL"
