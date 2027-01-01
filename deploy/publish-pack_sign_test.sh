#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
#
# publish-pack.sh sign 的本机测试：现造测试钥匙，把 ssh / scp 换成只在本机
# 临时目录里执行的垫片，跑真脚本再验签。不碰网络、服务器和线上钥匙。
#
# 私钥读法要与官网 lib/plugin-signing.ts 的 readSigningPem() 一致：先认
# AWD_PLUGIN_SIGNING_KEY_FILE 指向的文件，读不到就报错，不退回旧的内联变量。
#
# 用法：bash deploy/publish-pack_sign_test.sh
# 退出码：0=全通过。
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
FAIL=0
ok()  { printf '\033[32m  PASS\033[0m %s\n' "$*"; }
bad() { printf '\033[31m  FAIL\033[0m %s\n' "$*"; FAIL=1; }

ROOT="$(mktemp -d)"
trap 'rm -rf "$ROOT"' EXIT
mkdir -p "$ROOT/shim" "$ROOT/root" "$ROOT/pack"

# 垫片：去掉 ssh 选项和主机名，把远端命令里的 /root/ 换成临时目录后在本机执行。
cat > "$ROOT/shim/ssh" <<'SHIM'
#!/usr/bin/env bash
while [ $# -gt 0 ]; do case "$1" in -i|-o) shift 2;; *) break;; esac; done
[ "$1" = "test@localhost.invalid" ] || { echo "unexpected host: $1" >&2; exit 99; }
shift
case "$*" in
  "rm -rf "*) [ -z "${FAKE_CLEANUP_LOST:-}" ] || exit 255;;
  "bash -s "*) if [ -n "${FAKE_SLOW:-}" ]; then touch "$FAKE_SLOW"; sleep 1; fi;;
esac
exec bash -c "${*//\/root\//$FAKE_ROOT/root/}"
SHIM
cat > "$ROOT/shim/scp" <<'SHIM'
#!/usr/bin/env bash
while [ $# -gt 0 ]; do case "$1" in -i|-o) shift 2;; -q) shift;; *) break;; esac; done
dst="${2#test@localhost.invalid:}"
[ "$dst" != "$2" ] || { echo "unexpected target: $2" >&2; exit 99; }
[ -z "${FAKE_SCP_FAIL:-}" ] || exit 1
exec cp "$1" "${dst/#\/root\//$FAKE_ROOT/root/}"
SHIM
chmod +x "$ROOT/shim/ssh" "$ROOT/shim/scp"

# 两把测试钥匙：file 放单独文件，inline 放 env 变量，用来分辨到底用了哪把。
node -e '
  const c = require("crypto"), fs = require("fs");
  for (const n of ["file", "inline"]) {
    const k = c.generateKeyPairSync("ed25519");
    fs.writeFileSync(process.argv[1] + "/" + n + ".pem", k.privateKey.export({ type: "pkcs8", format: "pem" }), { mode: 0o600 });
    fs.writeFileSync(process.argv[1] + "/" + n + ".pub", k.publicKey.export({ type: "spki", format: "pem" }));
  }
  for (const [n, k] of [["rsa", c.generateKeyPairSync("rsa", { modulusLength: 2048 })], ["ed448", c.generateKeyPairSync("ed448")]])
    fs.writeFileSync(process.argv[1] + "/" + n + ".pem", k.privateKey.export({ type: "pkcs8", format: "pem" }), { mode: 0o600 });
' "$ROOT" || exit 1
printf '{"schema":1,"id":"sign-test","version":"1.0.0"}\n' > "$ROOT/pack/manifest.json"
INLINE="$(cat "$ROOT/inline.pem")"

sign() { # env 文件内容从 stdin 来
  cat > "$ROOT/env"
  [ -n "${KEEP_SIG:-}" ] || rm -f "$ROOT/pack/manifest.json.sig"
  FAKE_ROOT="$ROOT" PATH="$ROOT/shim:$PATH" SSH_KEY=/dev/null WEBSITE_ENV_FILE="$ROOT/env" \
    BJ_HOST=test@localhost.invalid SG_HOST=test@localhost.invalid \
    bash "$HERE/publish-pack.sh" sign "$ROOT/pack" > "$ROOT/out" 2>&1
  local rc=$?
  cat "$ROOT/out" >> "$ROOT/out.all"
  return $rc
}
verify() { # $1=公钥 $2=清单
  node -e '
    const c = require("crypto"), fs = require("fs");
    const [pub, manifest, sig] = process.argv.slice(1).map((p) => fs.readFileSync(p));
    process.exit(c.verify(null, manifest, c.createPublicKey(pub), Buffer.from(sig.toString(), "base64")) ? 0 : 1);
  ' "$1" "$2" "$ROOT/pack/manifest.json.sig" 2>/dev/null
}
signed_with() { # $1=用例名 $2=应使用的钥匙
  if [ -s "$ROOT/pack/manifest.json.sig" ] && verify "$ROOT/$2.pub" "$ROOT/pack/manifest.json"; then ok "$1"
  else bad "$1"; sed 's/^/       /' "$ROOT/out"; fi
}
refused() { # $1=用例名；上一条 sign 的退出码在 RC
  if [ "$RC" -ne 0 ] && [ ! -e "$ROOT/pack/manifest.json.sig" ]; then ok "$1"
  else bad "$1"; sed 's/^/       /' "$ROOT/out"; fi
}

printf 'OTHER=1\nAWD_PLUGIN_SIGNING_KEY_FILE=%s\n' "$ROOT/file.pem" | sign
signed_with "只有钥匙文件：签名成功并验通" file

node -e '
  const fs = require("fs"); const b = fs.readFileSync(process.argv[1]); b[b.length - 3] ^= 1;
  fs.writeFileSync(process.argv[2], b);
' "$ROOT/pack/manifest.json" "$ROOT/tampered.json"
if [ -s "$ROOT/pack/manifest.json.sig" ] && ! verify "$ROOT/file.pub" "$ROOT/tampered.json"; then
  ok "清单改动一个字节：验不过"
else bad "清单改动一个字节：验不过"; fi

printf 'AWD_PLUGIN_SIGNING_KEY="%s"\nAWD_PLUGIN_SIGNING_KEY_FILE="%s"\n' "$INLINE" "$ROOT/file.pem" | sign
signed_with "钥匙文件和内联变量都有：用钥匙文件" file

printf 'AWD_PLUGIN_SIGNING_KEY="%s"\nAWD_PLUGIN_SIGNING_KEY_FILE=%s\n' "$INLINE" "$ROOT/missing.pem" | sign; RC=$?
refused "钥匙文件读不到：报错，不退回内联变量"

printf 'AWD_PLUGIN_SIGNING_KEY="%s"\n' "$INLINE" | sign
signed_with "只有内联变量（多行）：照旧可用" inline

printf 'AWD_PLUGIN_SIGNING_KEY_FILE=\nAWD_PLUGIN_SIGNING_KEY=%s\n' "${INLINE//$'\n'/\\n}" | sign
signed_with "文件变量为空、内联变量单行转义：照旧可用" inline

printf 'OTHER=1\n' | sign; RC=$?
refused "两个变量都没有：报错"

# 同名变量重复写、前面带 export：与官网一样后写的生效，不能悄悄退回旧钥匙。
printf 'AWD_PLUGIN_SIGNING_KEY_FILE=\nAWD_PLUGIN_SIGNING_KEY="%s"\nAWD_PLUGIN_SIGNING_KEY_FILE=%s\n' "$INLINE" "$ROOT/file.pem" | sign
signed_with "钥匙文件先空后有：用后写的文件" file

printf 'AWD_PLUGIN_SIGNING_KEY_FILE=%s\nAWD_PLUGIN_SIGNING_KEY_FILE=%s\n' "$ROOT/inline.pem" "$ROOT/file.pem" | sign
signed_with "钥匙文件写了两次：用后写的那把" file

printf 'AWD_PLUGIN_SIGNING_KEY="%s"\n  export AWD_PLUGIN_SIGNING_KEY_FILE="%s" # new key\n' "$INLINE" "$ROOT/file.pem" | sign
signed_with "带 export 和行尾注释：认得钥匙文件" file

for t in rsa ed448; do
  printf 'AWD_PLUGIN_SIGNING_KEY_FILE=%s\n' "$ROOT/$t.pem" | sign; RC=$?
  refused "钥匙是 ${t}、不是 Ed25519：报错，不产出签名"
done

# 目录里原来有旧签名时签名失败：旧签名不能留下来被 publish 带走。
echo old-signature > "$ROOT/pack/manifest.json.sig"
printf 'AWD_PLUGIN_SIGNING_KEY_FILE=%s\n' "$ROOT/missing.pem" | KEEP_SIG=1 sign; RC=$?
refused "签名失败：原来的旧签名不留在目录里"

# 中途断掉：服务器上的临时目录都要清掉。
left() { ls "$ROOT/root" | grep -q .; }
cleaned() { if [ "$RC" -ne 0 ] && ! left; then ok "$1"; else bad "$1"; fi; rm -rf "$ROOT/root"; mkdir "$ROOT/root"; }
printf 'AWD_PLUGIN_SIGNING_KEY_FILE=%s\n' "$ROOT/file.pem" | FAKE_SCP_FAIL=1 sign; RC=$?
cleaned "上传失败：临时目录已清"

FAKE_SLOW="$ROOT/started" FAKE_ROOT="$ROOT" PATH="$ROOT/shim:$PATH" SSH_KEY=/dev/null WEBSITE_ENV_FILE="$ROOT/env" \
  BJ_HOST=test@localhost.invalid SG_HOST=test@localhost.invalid \
  bash "$HERE/publish-pack.sh" sign "$ROOT/pack" > "$ROOT/out" 2>&1 & PID=$!
for _ in $(seq 100); do [ ! -e "$ROOT/started" ] || break; sleep 0.1; done
kill -TERM "$PID"; wait "$PID"; RC=$?
cat "$ROOT/out" >> "$ROOT/out.all"
cleaned "签名途中被终止：临时目录已清"

printf 'AWD_PLUGIN_SIGNING_KEY_FILE=%s\n' "$ROOT/file.pem" | FAKE_CLEANUP_LOST=1 sign
if left; then bad "签完就断网：服务器自己清掉临时目录"; else ok "签完就断网：服务器自己清掉临时目录"; fi

if grep -q "PRIVATE KEY" "$ROOT/out.all" || ls "$ROOT/root" | grep -q .; then bad "输出里没有私钥，远端临时文件已清"
else ok "输出里没有私钥，远端临时文件已清"; fi

exit $FAIL
