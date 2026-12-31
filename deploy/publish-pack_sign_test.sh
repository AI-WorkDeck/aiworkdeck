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
exec bash -c "${*//\/root\//$FAKE_ROOT/root/}"
SHIM
cat > "$ROOT/shim/scp" <<'SHIM'
#!/usr/bin/env bash
while [ $# -gt 0 ]; do case "$1" in -i|-o) shift 2;; -q) shift;; *) break;; esac; done
dst="${2#test@localhost.invalid:}"
[ "$dst" != "$2" ] || { echo "unexpected target: $2" >&2; exit 99; }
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
' "$ROOT" || exit 1
printf '{"schema":1,"id":"sign-test","version":"1.0.0"}\n' > "$ROOT/pack/manifest.json"
INLINE="$(cat "$ROOT/inline.pem")"

sign() { # env 文件内容从 stdin 来
  cat > "$ROOT/env"
  rm -f "$ROOT/pack/manifest.json.sig"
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

if grep -q "PRIVATE KEY" "$ROOT/out.all" || ls "$ROOT/root" | grep -q .; then bad "输出里没有私钥，远端临时文件已清"
else ok "输出里没有私钥，远端临时文件已清"; fi

exit $FAIL
