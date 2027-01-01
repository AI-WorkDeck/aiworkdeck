#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
#
# publish-pack.sh 文件白名单与排除说明文件的本机测试（不碰网络和服务器）。
# 用法：bash deploy/publish-pack_check_test.sh
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
FAIL=0
ok()  { printf '\033[32m  PASS\033[0m %s\n' "$*"; }
bad() { printf '\033[31m  FAIL\033[0m %s\n' "$*"; FAIL=1; }

ROOT="$(mktemp -d)"
trap 'rm -rf "$ROOT"' EXIT
mkdir -p "$ROOT/src" "$ROOT/pack" "$ROOT/shim" "$ROOT/bj-stage" "$ROOT/bj-packs" "$ROOT/sg-stage" "$ROOT/sg-packs"

# 构造最小合法组件压缩包与 manifest.json
printf 'hello\n' > "$ROOT/src/sample.txt"
tar czf "$ROOT/pack/demo-1.0.0.tar.gz" -C "$ROOT/src" sample.txt
SIZE=$(stat -f%z "$ROOT/pack/demo-1.0.0.tar.gz" 2>/dev/null || stat -c%s "$ROOT/pack/demo-1.0.0.tar.gz")
if command -v sha256sum >/dev/null 2>&1; then
  SHA=$(sha256sum "$ROOT/pack/demo-1.0.0.tar.gz" | cut -d' ' -f1)
else
  SHA=$(shasum -a 256 "$ROOT/pack/demo-1.0.0.tar.gz" | cut -d' ' -f1)
fi

cat > "$ROOT/pack/manifest.json" <<EOF
{
  "schema": 1,
  "id": "demo-pack",
  "version": "1.0.0",
  "publishedAt": "2026-01-01T00:00:00Z",
  "minAppVersion": "0.38.0",
  "engineApi": 1,
  "components": [
    {
      "name": "app",
      "platforms": ["any"],
      "archive": "demo-1.0.0.tar.gz",
      "size": $SIZE,
      "sha256": "$SHA",
      "unpackDir": "app"
    }
  ]
}
EOF

# 1. 干净目录（未签名）应通过 check
if bash "$HERE/publish-pack.sh" check "$ROOT/pack" > "$ROOT/out" 2>&1; then
  ok "干净目录（未签名）：check 通过"
else
  bad "干净目录（未签名）：check 通过"; sed 's/^/       /' "$ROOT/out"
fi

# 2. 带 manifest.json.sig 的干净目录应通过 check
printf 'dummy-sig' > "$ROOT/pack/manifest.json.sig"
if bash "$HERE/publish-pack.sh" check "$ROOT/pack" > "$ROOT/out" 2>&1; then
  ok "干净目录（含 .sig）：check 通过"
else
  bad "干净目录（含 .sig）：check 通过"; sed 's/^/       /' "$ROOT/out"
fi

# 3. 目录内出现 .md 说明文件：check 必须失败
printf '# notes\n' > "$ROOT/pack/README.md"
if ! bash "$HERE/publish-pack.sh" check "$ROOT/pack" > "$ROOT/out" 2>&1; then
  ok "含 .md 说明文件：check 拒绝"
else
  bad "含 .md 说明文件：check 拒绝"; sed 's/^/       /' "$ROOT/out"
fi

# 4. 含说明文件时 publish 必须立刻停止（不触发任何远端调用）
cat > "$ROOT/shim/ssh" <<'SHIM'
#!/usr/bin/env bash
touch "$FAKE_ROOT/ssh-called"
exit 99
SHIM
chmod +x "$ROOT/shim/ssh"

if ! FAKE_ROOT="$ROOT" PATH="$ROOT/shim:$PATH" SSH_KEY=/dev/null \
  BJ_HOST=bj@localhost.invalid SG_HOST=sg@localhost.invalid \
  bash "$HERE/publish-pack.sh" publish "$ROOT/pack" demo-pack 1.0.0 > "$ROOT/out" 2>&1 \
  && [ ! -e "$ROOT/ssh-called" ]; then
  ok "含说明文件：publish 在校验阶段即中止，不触发上传"
else
  bad "含说明文件：publish 在校验阶段即中止，不触发上传"; sed 's/^/       /' "$ROOT/out"
fi
rm -f "$ROOT/pack/README.md"

# 5. 目录内出现其它未声明文件（.txt / .log / 子目录）：check 均须拒绝
for extra in "notes.txt" "build.log" "helper.sh"; do
  printf 'x\n' > "$ROOT/pack/$extra"
  if ! bash "$HERE/publish-pack.sh" check "$ROOT/pack" > "$ROOT/out" 2>&1; then
    ok "含未声明文件 ${extra}：check 拒绝"
  else
    bad "含未声明文件 ${extra}：check 拒绝"; sed 's/^/       /' "$ROOT/out"
  fi
  rm -f "$ROOT/pack/$extra"
done

mkdir -p "$ROOT/pack/extra-dir"
printf 'x\n' > "$ROOT/pack/extra-dir/a.md"
if ! bash "$HERE/publish-pack.sh" check "$ROOT/pack" > "$ROOT/out" 2>&1; then
  ok "含未声明子目录：check 拒绝"
else
  bad "含未声明子目录：check 拒绝"; sed 's/^/       /' "$ROOT/out"
fi
rm -rf "$ROOT/pack/extra-dir"

# 6. 验证本机 rsync --files-from=- 只传输白名单文件
mkdir -p "$ROOT/rsync-dst"
printf '# extra\n' > "$ROOT/pack/NOTES.md"
if {
  printf '%s\n' "manifest.json" "manifest.json.sig" "demo-1.0.0.tar.gz"
} | rsync -a --files-from=- --exclude='*.md' --exclude='*.txt' --exclude='*.log' --exclude='*.sh' \
  "$ROOT/pack"/ "$ROOT/rsync-dst/" > "$ROOT/out" 2>&1 \
  && [ -f "$ROOT/rsync-dst/manifest.json" ] \
  && [ -f "$ROOT/rsync-dst/manifest.json.sig" ] \
  && [ -f "$ROOT/rsync-dst/demo-1.0.0.tar.gz" ] \
  && [ ! -e "$ROOT/rsync-dst/NOTES.md" ]; then
  ok "rsync 白名单参数：仅传清单/签名/组件包，不带说明文件"
else
  bad "rsync 白名单参数：仅传清单/签名/组件包，不带说明文件"; sed 's/^/       /' "$ROOT/out"
fi
rm -f "$ROOT/pack/NOTES.md"

exit $FAIL
