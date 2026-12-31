// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')
const { spawnSync } = require('node:child_process')

const gateScript = path.resolve(__dirname, '../scripts/patch-gate.sh').replace(/\\/g, '/')

function fixture(t) {
  const cwd = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-patch-gate-'))
  t.after(() => fs.rmSync(cwd, { recursive: true, force: true }))
  const git = (...args) => {
    const result = spawnSync('git', ['-c', 'core.hooksPath=/dev/null', '-c', 'commit.gpgsign=false', ...args], { cwd, encoding: 'utf8' })
    assert.equal(result.status, 0, result.stderr || result.error?.message)
  }
  const write = (file, content) => {
    const target = path.join(cwd, file)
    fs.mkdirSync(path.dirname(target), { recursive: true })
    fs.writeFileSync(target, content)
  }
  const commit = (tag) => {
    git('add', '.')
    git('commit', '-qm', tag)
    git('-c', 'tag.gpgsign=false', 'tag', tag)
  }
  git('init', '-q')
  git('config', 'user.name', 'Patch Gate Test')
  git('config', 'user.email', 'patch-gate@example.invalid')
  write('backend/skills/legal-opinion-review/prompt.md', '原规则\n')
  write('backend/skills/legal-opinion-review/prompt.en.md', 'Original rule\n')
  write('backend/src/main/java/example/OpinionCompletionCheck.java', 'class OpinionCompletionCheck {}\n')
  commit('v0.51.3')
  return {
    write,
    commit,
    run: (tag) => spawnSync('bash', [gateScript, tag], { cwd, encoding: 'utf8' })
  }
}

for (const prompt of ['prompt.md', 'prompt.en.md']) {
  test(`补丁版拒绝内置 skill 的 ${prompt} 变更`, (t) => {
    const repo = fixture(t)
    repo.write(`backend/skills/legal-opinion-review/${prompt}`, 'Updated evidence rule\n')
    repo.commit('v0.51.4')
    const result = repo.run('v0.51.4')
    assert.equal(result.status, 1, result.stdout + result.stderr)
    assert.match(result.stdout, /backend\/skills/)
    assert.match(result.stdout, /0\.52\.0/)
  })
}

test('全量版允许内置 skill 变更', (t) => {
  const repo = fixture(t)
  repo.write('backend/skills/legal-opinion-review/prompt.md', '新规则\n')
  repo.commit('v0.52.0')
  const result = repo.run('v0.52.0')
  assert.equal(result.status, 0, result.stdout + result.stderr)
})

test('补丁版仍允许业务 Java 代码变更', (t) => {
  const repo = fixture(t)
  repo.write('backend/src/main/java/example/OpinionCompletionCheck.java', 'class OpinionCompletionCheck { boolean bounded = true; }\n')
  repo.commit('v0.51.4')
  const result = repo.run('v0.51.4')
  assert.equal(result.status, 0, result.stdout + result.stderr)
  assert.match(result.stdout, /通过/)
})

test('补丁版拒绝改过的 H2 类有变更（写在 lib/ 里，补丁带不走，dev-board#3130）', (t) => {
  const repo = fixture(t)
  repo.write('backend/src/main/java/org/h2/mvstore/MVStore.java', 'class MVStore {}\n')
  repo.commit('v0.51.4')
  const result = repo.run('v0.51.4')
  assert.equal(result.status, 1, result.stdout + result.stderr)
  assert.match(result.stdout, /org\/h2\/mvstore\/MVStore\.java/)
})

// dev-board#2231: 0.94.2 took a frontend that requests cjk-*-faces.ttc into a patch. Fonts ship only with the
// installer (the patch overlay excludes cjk*), so a patch must not request a font file the previous tag did not.
const FONTS = 'frontend/src/zetaoffice/bundled-fonts.js'
const fontList = (...urls) => 'export const BUNDLED_FONTS = Object.freeze([\n' +
  urls.map(([u, fb]) => `  { url: './${u}', ${fb ? `fallbackUrl: './${fb}', ` : ''}family: 'F', category: 'c' },\n`).join('') + '])\n'

test('补丁版拒绝编辑器新请求的字体文件（dev-board#2231）', (t) => {
  const repo = fixture(t)
  repo.write(FONTS, fontList(['cjk.ttc'], ['cjk-serif.otf']))
  repo.commit('v0.51.4')
  repo.write(FONTS, fontList(['cjk-sans-faces.ttc', 'cjk.ttc'], ['cjk-serif.otf']))
  repo.commit('v0.51.5')
  const result = repo.run('v0.51.5')
  assert.equal(result.status, 1, result.stdout + result.stderr)
  assert.match(result.stdout, /cjk-sans-faces\.ttc/)
  assert.doesNotMatch(result.stdout, /cjk\.ttc /, 'only the new file is named')
})

test('补丁版允许字体表不变或少请求；全量版允许新字体', (t) => {
  const repo = fixture(t)
  repo.write(FONTS, fontList(['cjk.ttc'], ['cjk-serif.otf']))
  repo.commit('v0.51.4')
  repo.write(FONTS, fontList(['cjk.ttc']).replace("family: 'F'", "family: 'G'"))
  repo.commit('v0.51.5')
  assert.equal(repo.run('v0.51.5').status, 0)
  repo.write(FONTS, fontList(['cjk-sans-faces.ttc', 'cjk.ttc']))
  repo.commit('v0.52.0')
  assert.equal(repo.run('v0.52.0').status, 0)
})

// Since the brand folder (dev-board#2619) the installed shell is also made of these. A patch carries none of them.
for (const file of ['desktop/electron-builder.config.cjs', 'brand/tools/lib/tokens.cjs', 'brand/tools/lib/brand.cjs', 'brand/locales.json',
  'brand/aiworkdeck/brand.json', 'brand/aiworkdeck/palette.json', 'brand/aiworkdeck/copy.json', 'brand/aiworkdeck/theme.json',
  'brand/aiworkdeck/keys/update.pub.pem', 'brand/aiworkdeck/logo/app-icon-desktop.png', 'brand/aiworkdeck/art/dmg-background.png']) {
  test(`a patch release may not change ${file}`, (t) => {
    const repo = fixture(t)
    repo.write(file, 'changed\n')
    repo.commit('v0.51.4')
    const result = repo.run('v0.51.4')
    assert.equal(result.status, 1, result.stdout + result.stderr)
    assert.match(result.stdout, /0\.52\.0/)
  })
}

test('brand files that an installed shell does not read may change in a patch release', (t) => {
  const repo = fixture(t)
  for (const file of ['brand/README.md', 'brand/aiworkdeck/store/appstore/en-US/name.txt', 'brand/fixtures/acme/brand.json']) repo.write(file, 'changed\n')
  repo.commit('v0.51.4')
  const result = repo.run('v0.51.4')
  assert.equal(result.status, 0, result.stdout + result.stderr)
})

// 0.99.2 is the one registered full-installer release (release-channel.js): it ships in update channel 0.100, so the
// shell, engine, dependency, font and skill changes it carries reach 0.99.x users as a full installer. Only it passes.
test('0.99.2 ships as a full installer: shell, pom, engine, skills and font changes pass the gate', (t) => {
  const repo = fixture(t)
  repo.write('desktop/main/main.js', 'old shell\n')
  repo.write(FONTS, fontList(['cjk.ttc']))
  repo.commit('v0.99.0')
  repo.write('backend/src/main/java/example/OpinionCompletionCheck.java', 'class OpinionCompletionCheck { int a; }\n')
  repo.commit('v0.99.1')
  repo.write('desktop/main/main.js', 'new shell\n')
  repo.write('backend/pom.xml', '<project/>\n')
  repo.write('backend/skills/legal-opinion-review/prompt.md', 'new rule\n')
  repo.write('desktop/scripts/fetch-lowa-assets.js', '// r17\n')
  repo.write(FONTS, fontList(['cjk-sans-faces.ttc', 'cjk.ttc']))
  repo.commit('v0.99.2')
  const result = repo.run('v0.99.2')
  assert.equal(result.status, 0, result.stdout + result.stderr)
  assert.match(result.stdout, /full installer in update channel 0\.100/)
  assert.doesNotMatch(result.stdout, /拒绝发布/)
})

test('every other 0.99.x stays a patch release and is checked as before', (t) => {
  const repo = fixture(t)
  repo.write('desktop/main/main.js', 'old shell\n')
  repo.commit('v0.99.0')
  repo.write('desktop/main/main.js', 'changed shell\n')
  repo.commit('v0.99.1')
  const one = repo.run('v0.99.1')
  assert.equal(one.status, 1, one.stdout + one.stderr)
  assert.match(one.stdout, /Electron 壳/)
  repo.write('desktop/main/main.js', 'new shell\n')
  repo.commit('v0.99.2')
  repo.write('backend/skills/legal-opinion-review/prompt.md', 'later rule\n')
  repo.commit('v0.99.3')
  const three = repo.run('v0.99.3')
  assert.equal(three.status, 1, three.stdout + three.stderr)
  assert.match(three.stdout, /FULL_INSTALLER_RELEASES/)
  assert.doesNotMatch(three.stdout, /full installer in update channel/)
})

test('an unregistered 0.99.3 after the full-installer 0.99.2 is refused up front, even with only Java changed', (t) => {
  // 0.99.0 / 0.99.1 apps would take it as a patch without 0.99.2's shell; the diff checks would let a Java-only
  // change through and the pipeline would refuse it only at the very end.
  const repo = fixture(t)
  repo.write('desktop/main/main.js', 'old shell\n')
  repo.commit('v0.99.0')
  repo.write('desktop/main/main.js', 'new shell\n')
  repo.commit('v0.99.2')
  repo.write('backend/src/main/java/example/Later.java', 'class Later {}\n')
  repo.commit('v0.99.3')
  const three = repo.run('v0.99.3')
  assert.equal(three.status, 1, three.stdout + three.stderr)
  assert.match(three.stdout, /0\.99\.2/)
  assert.match(three.stdout, /FULL_INSTALLER_RELEASES/)
  assert.match(three.stdout, /0\.100\.0/)
  // 0.99.1, below the registered release, is still an ordinary patch release
  const repo1 = fixture(t)
  repo1.write('desktop/main/main.js', 'old shell\n')
  repo1.commit('v0.99.0')
  repo1.write('backend/src/main/java/example/Later.java', 'class Later {}\n')
  repo1.commit('v0.99.1')
  const one = repo1.run('v0.99.1')
  assert.equal(one.status, 0, one.stdout + one.stderr)
})
