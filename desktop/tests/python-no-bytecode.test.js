// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 问题 91：升级后 codesign -v --deep 报 sealed resource invalid——包内 Python 在
// Contents/Resources/python/lib/** 下写了 __pycache__/*.pyc。凡是会拉起包内 Python 的 env
// 都要带 PYTHONDONTWRITEBYTECODE=1（native/editor-session.js 是先例）；后端 env 也带上，
// 后端再起的 Python 子进程（诉讼可视化等）会继承。
// 这些模块建 env 时依赖打包路径与端口，没有可直接调用的纯函数出口，按源码口径守住。
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const { execFileSync } = require('node:child_process')

const read = (f) => fs.readFileSync(path.join(__dirname, '../main/services', f), 'utf8')

test('拉起包内 Python 的每个 env 字面量都带 PYTHONDONTWRITEBYTECODE=1', () => {
  for (const f of ['asr-service.js', 'kokoro-service.js', 'mineru-service.js', 'pptx-service.js', 'model-manager.js']) {
    const src = read(f)
    const spreads = (src.match(/\.\.\.process\.env\b/g) || []).length
    const flags = (src.match(/PYTHONDONTWRITEBYTECODE: '1'/g) || []).length
    assert.ok(spreads > 0, f)
    assert.equal(flags, spreads, `${f}: ${spreads} 处 env 只有 ${flags} 处带 PYTHONDONTWRITEBYTECODE`)
  }
})

test('后端 env 带 PYTHONDONTWRITEBYTECODE=1，供其 Python 子进程继承', () => {
  assert.match(read('backend-service.js'), /env\.PYTHONDONTWRITEBYTECODE = '1'/)
})

// dev-board#3153: the whole repository, so a new launch of the bundled Python cannot be added without the switch.
const root = path.join(__dirname, '../..')
const SWITCH = /PYTHONDONTWRITEBYTECODE/
// How code names the interpreter inside the app. Files that name it but start nothing, with the reason:
const BUNDLED = /python3\.11|python\.exe|AWD_PYTHON_HOME/
const STARTS_NOTHING = {
  'backend/src/main/resources/application.yml': 'a comment on how the interpreter is found',
  'desktop/main/drawio-server.js': 'a comment',
  'desktop/scripts/backend-cds.js': 'passes AWD_PYTHON_HOME to the backend, which sets the switch itself',
  'desktop/scripts/check-win-dll-deps.py': 'a comment',
  'official-plugins/dpia-workbench/web-src/environment-panel.jsx': 'instructions for a Python the user installs',
  'official-plugins/dpia-workbench/web/panel.js': 'built from environment-panel.jsx',
}
const code = execFileSync('git', ['ls-files', '-z'], { cwd: root, maxBuffer: 64 << 20 }).toString().split('\0')
  .filter((f) => /\.(?:js|cjs|mjs|jsx|ts|vue|java|py|sh|ps1|cmd|bat|nsh|yml|yaml)$/.test(f))
  .filter((f) => !/(?:^|\/)(?:tests?|__tests__)\//.test(f) && fs.existsSync(path.join(root, f)))
  .map((f) => [f, fs.readFileSync(path.join(root, f), 'utf8')])
const naming = code.filter(([, src]) => BUNDLED.test(src))

test('every file that starts the bundled Python carries the switch', () => {
  assert.ok(naming.length > 10, 'the scan found the known launchers')
  assert.deepEqual(naming.filter(([f, src]) => !SWITCH.test(src) && !(f in STARTS_NOTHING)).map(([f]) => f), [])
  const names = new Set(naming.map(([f]) => f))
  assert.deepEqual(Object.keys(STARTS_NOTHING).filter((f) => !names.has(f)), [], 'stale entries')
})

test('-I ignores PYTHONDONTWRITEBYTECODE, so with the bundled Python it always comes with -B', () => {
  for (const [f, src] of naming) {
    for (const line of src.split('\n')) {
      if (/['"\s]-I['"\s]/.test(line.replace(/(?:\/\/|#).*$/, ''))) assert.match(line, /['"\s]-B['"\s]/, `${f}: ${line.trim()}`)
    }
  }
})

test('every Python the backend starts for litigation visuals carries the switch', () => {
  const src = code.find(([f]) => f.endsWith('/LitigationVisualService.java'))[1]
  assert.equal(src.match(/put\("PYTHONDONTWRITEBYTECODE", "1"\)/g).length, src.match(/new ProcessBuilder\(/g).length)
})

test('a Java child process whose environment is cleared still gets the switch', () => {
  const clearing = code.filter(([, src]) => /environment\(\)\.clear\(\)/.test(src))
  assert.ok(clearing.length > 0)
  for (const [f, src] of clearing) assert.match(src, /"PYTHONDONTWRITEBYTECODE"/, f)
})
