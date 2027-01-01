// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#3130：改过的 H2 类必须写进 lib/ 的 h2 jar（装好的软件 lib 在前），且只对得上一个 H2 版本。
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')
const { execFileSync } = require('node:child_process')
const { H2_JAR, PATCHED, patchH2Jar } = require('../scripts/patched-h2')
const { shadowedClasses } = require('../scripts/backend-cds')

const jarTool = process.env.JAVA_HOME
  && path.join(process.env.JAVA_HOME, 'bin', process.platform === 'win32' ? 'jar.exe' : 'jar')

function layout(t, { jarName = H2_JAR, classes = PATCHED } = {}) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-h2-patch-'))
  t.after(() => fs.rmSync(root, { recursive: true, force: true }))
  const put = (file, text) => {
    fs.mkdirSync(path.dirname(path.join(root, file)), { recursive: true })
    fs.writeFileSync(path.join(root, file), text)
  }
  put(`lib/${jarName}`, 'jar')
  put('classes/com/checkba/CheckbaApplication.class', 'app')
  for (const f of classes) put(`classes/${f}`, 'patched ' + f)
  return { root, put, libDir: path.join(root, 'lib'), classesDir: path.join(root, 'classes') }
}

test('升级 H2 而没重做补丁：打包失败，并说明去哪里看', (t) => {
  const l = layout(t, { jarName: 'h2-2.4.240.jar' })
  assert.throws(() => patchH2Jar({ ...l, jarTool }), /h2-2\.4\.240\.jar.*redo the patch.*UPSTREAM\.md/s)
})

test('后端 jar 里没有改过的类：打包失败', (t) => {
  const l = layout(t, { classes: [PATCHED[0]] })
  assert.throws(() => patchH2Jar({ ...l, jarTool }), /MVStore\.class/)
})

test('改过的类写进 lib 的 h2 jar，别的内容不动，app.jar 里不留第二份', { skip: !jarTool && 'needs a JDK in JAVA_HOME' }, (t) => {
  const l = layout(t)
  for (const f of [...PATCHED, 'org/h2/Driver.class']) l.put(`h2/${f}`, 'original ' + f)
  fs.rmSync(path.join(l.libDir, H2_JAR))
  execFileSync(jarTool, ['-c', '-f', path.join(l.libDir, H2_JAR), '-C', path.join(l.root, 'h2'), '.'])

  assert.deepEqual(patchH2Jar({ ...l, jarTool }).sort(), [...PATCHED].sort())

  const out = path.join(l.root, 'out')
  fs.mkdirSync(out)
  execFileSync(jarTool, ['-x', '-f', path.join(l.libDir, H2_JAR)], { cwd: out })
  for (const f of PATCHED) assert.equal(fs.readFileSync(path.join(out, f), 'utf8'), 'patched ' + f)
  assert.equal(fs.readFileSync(path.join(out, 'org/h2/Driver.class'), 'utf8'), 'original org/h2/Driver.class')
  const appJar = path.join(l.root, 'app.jar')
  execFileSync(jarTool, ['-c', '-f', appJar, '-C', l.classesDir, '.'])
  assert.deepEqual(shadowedClasses(appJar, l.libDir), [])
})
