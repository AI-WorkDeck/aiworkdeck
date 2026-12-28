#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
# 测试并打出可投稿的 zip（不签名、不上架；上架走 PLUGIN_DISTRIBUTION.md 的审核流程）。
set -euo pipefail
PLUGIN_ROOT="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$PLUGIN_ROOT/../.." && pwd)"
if [ "$(uname -s)" = Darwin ]; then
  export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
fi
MVN_ARGS=()
if [ -n "${MAVEN_REPO_LOCAL:-}" ]; then MVN_ARGS+=("-Dmaven.repo.local=$MAVEN_REPO_LOCAL"); fi
node "$PLUGIN_ROOT/scripts/sync-panel-l10n.mjs"
node --test "$PLUGIN_ROOT"/tests/*.test.mjs
mvn -q ${MVN_ARGS[@]+"${MVN_ARGS[@]}"} -f "$REPO_ROOT/backend/plugin-api/pom.xml" install -DskipTests
mvn -q ${MVN_ARGS[@]+"${MVN_ARGS[@]}"} -f "$PLUGIN_ROOT/backend/pom.xml" verify
python3 - "$PLUGIN_ROOT" "$REPO_ROOT" <<'PY'
from pathlib import Path
import sys,json,zipfile
root,repo=map(Path,sys.argv[1:]);manifest=json.loads((root/'manifest.json').read_text())
jar=root/'backend/target'/manifest['backendJars'][0]
if not jar.is_file(): raise SystemExit('Missing plugin jar: '+str(jar))
out=root/'dist';out.mkdir(exist_ok=True)
files=[(root/'manifest.json','manifest.json'),(root/'README.md','README.md'),(jar,jar.name)]
for folder in ('web','l10n','assets'):
 for f in sorted((root/folder).rglob('*')):
  if f.is_file() and f.name!='awd-plugin-sdk.js': files.append((f,str(f.relative_to(root))))
files.append((repo/'sdk/plugin-sdk/awd-plugin-sdk.js','web/awd-plugin-sdk.js'))
with zipfile.ZipFile(out/f"{manifest['id']}-{manifest['version']}.zip",'w',zipfile.ZIP_DEFLATED) as z:
 for source,name in files:
  info=zipfile.ZipInfo(name,(2026,11,21,0,0,0));info.compress_type=zipfile.ZIP_DEFLATED;info.external_attr=0o100644<<16
  z.writestr(info,source.read_bytes())
import subprocess;subprocess.run([sys.executable,str(root.parent/'brand_zip.py'),str(out/f"{manifest['id']}-{manifest['version']}.zip")],check=True)
print(out/f"{manifest['id']}-{manifest['version']}.zip")
PY
