// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
const test = require('node:test')
const assert = require('node:assert')
const fs = require('fs')
const path = require('path')
let yaml
try {
  yaml = require('js-yaml')
} catch (e) {
  // 明确报出来而不是让它变成一句看不懂的 MODULE_NOT_FOUND；也绝不改成静默跳过——
  // 跳过等于把这道门禁变成摆设。js-yaml 是 electron-builder 的传递依赖，
  // package-lock.json 里有顶层条目，npm ci 之后必然在位。
  throw new Error('缺少 js-yaml：先在 desktop/ 下跑 npm ci')
}

// dev-board#74 稳定性审计：desktop-build.yml 的 build job 曾经在 matrix（每个
// 平台一台独立 runner）里直接发布 GitHub Release。strategy.fail-fast:false 下，
// 一条腿失败完全不妨碍另一条腿继续跑完，会独立调用 softprops/action-gh-release
// 把 release 发出去——mac 腿在公证抖动处失败时，windows 腿会把只有 .exe、
// 缺 .dmg 的半成品版本发布给用户。修复把发布步骤挪到一个 needs:[build] 的
// 独立 job，并显式要求 build 的所有矩阵腿成功；always() 只用于绕过
// PR 专属祖先 job 在 tag 上的正常跳过（dev-board#1399）。
//
// 这里是纯静态检查：解析仓库里全部 workflow YAML，断言任何带 strategy.matrix
// 的 job 都不能再直接包含 action-gh-release 步骤——防止以后哪次改动又把发布
// 步骤挪回矩阵里而没人注意到。js-yaml 是 electron-builder 的既有传递依赖
// （已经在 desktop/package-lock.json 里锁定），这里直接 require，没有为此
// 新增任何 package.json 依赖。

const workflowsDir = path.join(__dirname, '../../.github/workflows')

function workflowFiles() {
  return fs.readdirSync(workflowsDir).filter((f) => f.endsWith('.yml') || f.endsWith('.yaml'))
}

function loadWorkflow(file) {
  return yaml.load(fs.readFileSync(path.join(workflowsDir, file), 'utf8'))
}

function stepsUseGhRelease(steps) {
  return (steps || []).some((s) => typeof s.uses === 'string' && s.uses.startsWith('softprops/action-gh-release'))
}

test('desktop frontend failure stops before editor build on both runner platforms', () => {
  const step = loadWorkflow('desktop-build.yml').jobs.build.steps.find(s => s.name === 'Build frontend')
  assert.equal(step.shell, 'bash', 'Use the same fail-fast shell on Windows and macOS')
  const result = require('child_process').spawnSync('bash', ['--noprofile', '--norc', '-e', '-o', 'pipefail', '-c', `
    npm() {
      printf '%s\\n' "$*"
      if [ "$*" = 'run build:h5' ]; then return 42; fi
    }
    ${step.run}
  `], { encoding: 'utf8' })
  assert.equal(result.status, 42, result.stderr)
  assert.match(result.stdout, /run build:h5/)
  assert.doesNotMatch(result.stdout, /run build:zetaoffice/)
})

test('desktop frontend step rejects a successful compiler with missing output', (t) => {
  const dir = fs.mkdtempSync(path.join(require('os').tmpdir(), 'awd-frontend-gate-'))
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }))
  const step = loadWorkflow('desktop-build.yml').jobs.build.steps.find(s => s.name === 'Build frontend')
  const result = require('child_process').spawnSync('bash', ['-e', '-o', 'pipefail', '-c', `
    npm() { printf '%s\\n' "$*"; }
    ${step.run}
  `], { cwd: dir, encoding: 'utf8' })
  assert.notEqual(result.status, 0)
  assert.doesNotMatch(result.stdout, /run build:zetaoffice/)
})

test('前提：workflows 目录真的存在且非空（防止路径写错导致下面的用例全部空跑通过）', () => {
  const files = workflowFiles()
  assert.ok(files.includes('desktop-build.yml'), 'desktop-build.yml 应该在 .github/workflows 下')
  assert.ok(files.length > 0)
})

test('任何带 strategy.matrix 的 job 都不能直接发布 GitHub Release', () => {
  const offenders = []
  for (const file of workflowFiles()) {
    const doc = loadWorkflow(file)
    const jobs = (doc && doc.jobs) || {}
    for (const [jobId, job] of Object.entries(jobs)) {
      const hasMatrix = Boolean(job && job.strategy && job.strategy.matrix)
      if (hasMatrix && stepsUseGhRelease(job.steps)) {
        offenders.push(`${file}:${jobId}`)
      }
    }
  }
  assert.deepStrictEqual(offenders, [], '这些 job 是 matrix 且直接发布 release，会重犯半成品发布的问题: ' + offenders.join(', '))
})

test('desktop-build.yml：发布已收口到独立 release job，且被 needs 正确门控', () => {
  const doc = loadWorkflow('desktop-build.yml')
  const buildJob = doc.jobs.build
  assert.ok(Boolean(buildJob.strategy && buildJob.strategy.matrix), 'build 应该仍然是 matrix job（本用例的前提）')
  assert.ok(!stepsUseGhRelease(buildJob.steps), 'build（matrix job）不应该再包含 action-gh-release 步骤')

  const releaseJob = doc.jobs.release
  assert.ok(releaseJob, '应该存在一个独立的 release job')
  assert.ok(!(releaseJob.strategy && releaseJob.strategy.matrix), 'release job 本身不应该是 matrix')
  assert.ok(stepsUseGhRelease(releaseJob.steps), 'release job 应该包含 action-gh-release 步骤')

  const needs = Array.isArray(releaseJob.needs) ? releaseJob.needs : [releaseJob.needs]
  assert.ok(needs.includes('build'), 'release job 必须等待 build 的所有矩阵腿完成')
})

// Evaluate only the boolean expression subset used by these two gates. This is
// a local guard regression, not a reproduction of GitHub's scheduler.
for (const [jobId, dependency] of [['release', 'build']]) {
  test(`desktop-build.yml: ${jobId} survives skipped ancestors but requires its direct dependency to succeed`, () => {
    const condition = String(loadWorkflow('desktop-build.yml').jobs[jobId].if || '')
    assert.match(condition, /always\s*\(\s*\)/, 'A skipped PR-only ancestor must not implicitly skip tag delivery')
    const evaluate = new Function('always', 'cancelled', 'needs', 'github', 'startsWith', 'inputs', `return (${condition})`)
    for (const result of ['success', 'failure', 'cancelled', 'skipped']) {
      for (const isCancelled of [false, true]) {
        for (const ref of ['refs/tags/v0.68.0', 'refs/heads/master', 'refs/pull/1176/merge']) {
          // A fork never publishes to our release page or servers
          for (const owner of ['AI-WorkDeck', 'some-licensee']) {
            const actual = evaluate(() => true, () => isCancelled,
              { [dependency]: { result } }, { ref, repository_owner: owner }, (value, prefix) => value.startsWith(prefix), {})
            assert.equal(actual, result === 'success' && !isCancelled && ref.startsWith('refs/tags/v') && owner === 'AI-WorkDeck',
              `${jobId}: ${dependency}=${result}, cancelled=${isCancelled}, ref=${ref}, owner=${owner}`)
          }
        }
      }
    }
  })
}

test('desktop-build.yml：洁净版手动构建（哪怕跑在 v* tag 上）不得进发布 job（dev-board#1941）', () => {
  const condition = String(loadWorkflow('desktop-build.yml').jobs.release.if || '')
  const evaluate = new Function('always', 'cancelled', 'needs', 'github', 'startsWith', 'inputs', `return (${condition})`)
  const run = (inputs) => evaluate(() => true, () => false, { build: { result: 'success' } },
    { ref: 'refs/tags/v0.98.0', repository_owner: 'AI-WorkDeck' }, (value, prefix) => value.startsWith(prefix), inputs)
  assert.equal(run({ build_profile: 'clean' }), false, '洁净版在 tag 上发布会顶掉公开安装包')
  assert.equal(run({ build_profile: 'standard' }), true)
  assert.equal(run({}), true, 'tag push 没有 inputs，照常发布')
})

// 0.98.0 release flow: the tag build leaves a DRAFT Release; the lead verifies manifest.json.sig, version and
// checksums, publishes it, then runs the mirror sync by hand (workflow_dispatch, mirror_sync_tag=<tag>). The sync
// uses the published Release's assets and builds nothing; the server script only sees published releases.
test('desktop-build.yml: the tag build creates a draft Release', () => {
  const step = loadWorkflow('desktop-build.yml').jobs.release.steps.find(
    (s) => typeof s.uses === 'string' && s.uses.startsWith('softprops/action-gh-release'))
  assert.strictEqual(step.with.draft, true)
})

// dev-board#2971: GitHub's own choice skipped v0.98.1 for v0.98.2, and for the preview tag v0.100.0-review-only it took
// the engine prerelease lowa-engine-24.2.8-zh-r17, leaving out 105 PRs.
const release = (tag_name, flags = {}) => ({ tag_name, draft: false, prerelease: false, ...flags })
const mixedReleases = [
  release('v0.100.0', { draft: true }),
  release('lowa-engine-24.2.8-zh-r17-1g', { prerelease: true }),
  release('lowa-engine-24.2.8-zh-r17', { prerelease: true }),
  release('pack-pptx-runtime-v1.0.11', { prerelease: true }),
  release('pack-pptx-runtime-v9.0.0'), // not a prerelease by mistake: the name alone must rule it out
  release('v0.98.1'), // published after v0.99.0, so list order is not version order
  release('v0.99.0'),
  release('v0.99.1', { prerelease: true }),
  release('v0.98.0'),
  release('v0.99.0-rc1'),
  release('v0.9.3'),
  release('v0.10.0'),
]

test('previous-release-tag: picks the highest published product release below the tag', () => {
  const { previousReleaseTag } = require('../scripts/previous-release-tag')
  for (const [tag, previous] of [
    ['v0.100.0', 'v0.99.0'], // numeric, not alphabetical; skips engine, pack-, draft and prerelease
    ['v0.99.2', 'v0.99.0'], // patch: same line, skips the 0.99.1 prerelease
    ['v0.98.2', 'v0.98.1'], // patch of an older line after 0.99.0 is out
    ['v0.98.1', 'v0.98.0'], // re-run of a published tag never picks itself
    ['v0.98.0', 'v0.10.0'],
    ['v0.10.0', 'v0.9.3'],
  ]) assert.strictEqual(previousReleaseTag(tag, mixedReleases), previous, tag)
  assert.throws(() => previousReleaseTag('v0.9.3', mixedReleases), /no published product release/)
  assert.throws(() => previousReleaseTag('v0.100.0', []), /no published product release/)
  assert.throws(() => previousReleaseTag('v0.100.0-rc1', mixedReleases), /release tag must be/)
})

test('desktop-build.yml: release notes start from the previous product release, and stop when there is none', (t) => {
  const steps = loadWorkflow('desktop-build.yml').jobs.release.steps
  const find = steps.findIndex((s) => s.id === 'previous')
  const publish = steps.findIndex((s) => typeof s.uses === 'string' && s.uses.startsWith('softprops/action-gh-release'))
  assert.ok(find >= 0 && find < publish)
  assert.strictEqual(steps[find]['continue-on-error'], undefined)
  assert.strictEqual(steps[publish].with.generate_release_notes, true)
  assert.strictEqual(steps[publish].with.previous_tag, '${{ steps.previous.outputs.tag }}')

  const dir = fs.mkdtempSync(path.join(require('os').tmpdir(), 'awd-previous-tag-'))
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }))
  const output = path.join(dir, 'output')
  // Runs the workflow's own script; only the GitHub call is replaced.
  const run = (releases, ghStatus = 0) => {
    fs.writeFileSync(output, '')
    const result = require('child_process').spawnSync('bash', ['--noprofile', '--norc', '-e', '-c', `
      gh() { printf '%s' "$RELEASES"; return ${ghStatus}; }
      ${steps[find].run}
    `], {
      cwd: path.join(__dirname, '../..'),
      encoding: 'utf8',
      env: {
        ...process.env,
        RELEASES: releases.map((r) => JSON.stringify(r) + '\n').join(''),
        GITHUB_REPOSITORY: 'AI-WorkDeck/aiworkdeck',
        GITHUB_REF_NAME: 'v0.100.0',
        GITHUB_OUTPUT: output.replace(/\\/g, '/'),
      },
    })
    return { status: result.status, stderr: result.stderr, output: fs.readFileSync(output, 'utf8') }
  }
  const ok = run(mixedReleases)
  assert.strictEqual(ok.status, 0, ok.stderr)
  assert.strictEqual(ok.output, 'tag=v0.99.0\n')
  const none = run(mixedReleases.filter((r) => r.prerelease))
  assert.notStrictEqual(none.status, 0)
  assert.strictEqual(none.output, '')
  const partial = run(mixedReleases, 1)
  assert.notStrictEqual(partial.status, 0, 'a failed GitHub request must stop the job even if part of the list arrived')
  assert.strictEqual(partial.output, '')
})

test('desktop-build.yml: the GitHub engine copy is off for release tags and the manual clean build (dev-board#2971)', () => {
  const step = loadWorkflow('desktop-build.yml').jobs.build.steps.find((s) => s.env && 'LOWA_ENGINE_COPY' in s.env)
  const expression = /^\$\{\{(.*)\}\}$/.exec(step.env.LOWA_ENGINE_COPY)[1]
  const evaluate = new Function('github', 'inputs', 'startsWith', `return (${expression})`)
  const copy = (ref, inputs) => evaluate({ ref }, inputs, (value, prefix) => value.startsWith(prefix))
  for (const [ref, inputs, used] of [
    ['refs/pull/2829/merge', {}, true],
    ['refs/heads/master', {}, true], // nightly
    ['refs/heads/master', { build_profile: 'standard' }, true],
    ['refs/heads/master', { build_profile: 'clean' }, false],
    ['refs/tags/v0.100.0', {}, false],
    ['refs/tags/v0.100.0', { build_profile: 'clean' }, false],
  ]) assert.equal(copy(ref, inputs), used ? 'https://github.com/AI-WorkDeck/aiworkdeck/releases/download/lowa-engine-' : '', `${ref} ${JSON.stringify(inputs)}`)
})

test('desktop-build.yml: sync-mirror runs only on a manual dispatch with mirror_sync_tag, never after a tag build', () => {
  const doc = loadWorkflow('desktop-build.yml')
  assert.strictEqual(doc.on.workflow_dispatch.inputs.mirror_sync_tag.type, 'string')
  const sync = doc.jobs['sync-mirror']
  assert.ok(sync, 'sync-mirror job must exist')
  assert.strictEqual(sync.needs, undefined, 'sync-mirror must not hang off the build/release chain')
  const evaluate = new Function('github', 'inputs', `return (${sync.if})`)
  for (const event of ['push', 'workflow_dispatch', 'pull_request', 'schedule']) {
    for (const tag of ['', 'v0.98.0']) {
      // dev-board#1941: a clean build never reaches the public mirror, same as the release job
      for (const profile of [undefined, 'standard', 'clean']) {
        for (const owner of ['AI-WorkDeck', 'some-licensee']) {
          assert.equal(Boolean(evaluate({ event_name: event, ref: 'refs/tags/v0.98.0', repository_owner: owner }, { mirror_sync_tag: tag, build_profile: profile })),
            event === 'workflow_dispatch' && tag !== '' && profile !== 'clean' && owner === 'AI-WorkDeck', `${event} / '${tag}' / ${profile} / ${owner}`)
        }
      }
    }
  }
  const steps = JSON.stringify(sync.steps)
  assert.ok(!/download-artifact/.test(steps), 'sync-mirror must take the Release assets, not run artifacts')
  assert.match(steps, /gh release download \\"\$TAG\\"/)
  assert.match(steps, /releases\/tags\/\$TAG/)
  assert.deepStrictEqual(sync.permissions, { contents: 'read' })
})

test('desktop-build.yml: a mirror-sync dispatch builds nothing', () => {
  const doc = loadWorkflow('desktop-build.yml')
  const condition = String(doc.jobs.build.if).replace(/needs\.([a-z-]+)\./g, "needs['$1'].")
  const evaluate = new Function('always', 'needs', 'github', 'inputs', `return (${condition})`)
  const needs = { 'patch-gate': { result: 'skipped' }, 'dependency-scope': { result: 'skipped', outputs: {} } }
  const run = (event, tag) => evaluate(() => true, needs, { event_name: event }, { mirror_sync_tag: tag })
  assert.equal(run('workflow_dispatch', 'v0.98.0'), false)
  assert.equal(run('workflow_dispatch', ''), true)
  assert.equal(run('push', undefined), true)
  // release needs build success, so it is skipped as well
  assert.match(String(doc.jobs.release.if), /needs\.build\.result == 'success'/)
})

// 0.38.0 起四个 Python 服务改走 native pack（设计 §3）：安装包链路里不再装 pip
// 依赖、不再打 pysvc.tar.gz。dev-board#74 那条「缓存 key 必须覆盖各服务源码」的
// 门禁随之作废——被它守着的步骤已经整体不在这条 workflow 里了。
test('desktop-build.yml：安装包构建步骤不再打包 pysvc（四个服务改走 native pack）', () => {
  // Change detection may legitimately name pysvc-runtime.js; only packaging steps
  // must stay free of the obsolete bundled service archive.
  const yml = JSON.stringify(loadWorkflow('desktop-build.yml').jobs.build.steps)
  for (const sym of ['pysvc', 'pack-pysvc.js']) {
    assert.ok(!yml.includes(sym), `desktop-build.yml 仍引用 ${sym}`)
  }
})

test('desktop-build.yml：python 运行时仍随包（litviz 与 pack 里的服务共用它）', () => {
  const yml = fs.readFileSync(path.join(workflowsDir, 'desktop-build.yml'), 'utf8')
  assert.match(yml, /bundled\/mac-arm64\/python/)
  assert.match(yml, /--runtime-only/, '运行时仍要由 prepare-python-service.js 烙进去')
})

// v0.23.0 发版实测：sync-mirror job 转红、官网下载页停在 0.22.0 直到人工介入。
// 时间线——CI 16:15 开始推安装包，服务器 cron 16:17 起来（那一刻 exe 还没推完，
// 它的 skip-exists 判据当时确实成立不了），抢到 flock 后从 GitHub 慢拉 1.59GB；
// CI 推完回头等锁，1200s 超时，update-mirror-sync.sh 从没跑过，latest.json 停在
// 上一版，最后那条校验 exit 1。v0.17.0 已经踩过一次同款（当时的处置只是加了
// CI 侧的 flock 等待，没挡住「推送途中新起的 cron」）。
//
// 治法是让路发生在**抢锁之前**：推送前落 marker，cron 见到新鲜 marker 就退出。
// 下面三条各钉住这条链的一环，任何一环被摘掉都会让那个窗口重新打开。
test('desktop-build.yml：推安装包之前必须落 release-push marker，否则途中起来的 cron 会抢锁慢拉', () => {
  const doc = loadWorkflow('desktop-build.yml')
  const step = doc.jobs['sync-mirror'].steps.find((s) => /rsync/.test(String(s.run || '')))
  assert.ok(step, 'sync-mirror 里应该有那个 rsync 推送步骤（本用例的前提）')
  const run = String(step.run)
  const markerAt = run.indexOf('touch /var/lock/awd-release-push-in-progress')
  const rsyncAt = run.indexOf('rsync ')
  assert.ok(markerAt !== -1, '推送步骤里没有落 marker：cron 会在推送途中抢锁重拉同一批包')
  assert.ok(markerAt < rsyncAt,
    'marker 必须落在 rsync 之前——落在后面等于把那 20 多分钟的窗口原样留着')
})

test('desktop-build.yml：CI 回头跑同步脚本必须带 FORCE=1，否则被自己刚落的 marker 拦下', () => {
  const doc = loadWorkflow('desktop-build.yml')
  const step = doc.jobs['sync-mirror'].steps.find((s) => /update-mirror-sync\.sh/.test(String(s.run || '')))
  assert.ok(step, '应该有调用 update-mirror-sync.sh 的步骤（本用例的前提）')
  assert.match(String(step.run), /FORCE=1\s+bash update-mirror-sync\.sh/,
    'CI 自己调用同步脚本时没带 FORCE=1：会被自己刚落下的 marker 挡住，latest.json 永远不翻')
})

test('desktop-build.yml：marker 必须有 always() 的清理步骤，否则失败一次会让 cron 白让路', () => {
  const doc = loadWorkflow('desktop-build.yml')
  const cleanup = doc.jobs['sync-mirror'].steps.find((s) =>
    /rm -f \/var\/lock\/awd-release-push-in-progress/.test(String(s.run || '')))
  assert.ok(cleanup, '没有清理 marker 的步骤：推送失败后 marker 残留，接下来的 cron 全部让路')
  assert.equal(String(cleanup.if || '').trim(), 'always()',
    '清理步骤必须 if: always()——只在成功时清等于「失败那次留下的残留最坏」')
})

// drawio-server 测试在 Windows runner 上被 Defender 锁临时文件、清理钩子报 EPERM，
// 已经拦过 v0.25.1 / #609 / v0.26.0 / v0.27.5 / v0.28.0 五次发版（dev-board#146）。
// PR 上靠「没碰 drawio 就跳过」绕开，而 tag 发版永远全量跑——所以它专挑发版咬。
// 治本的一手是给 runner 的 Temp 目录加 Defender 排除项，且必须排在跑测试之前。
test('desktop-build.yml：Windows 腿必须在跑单元测试之前给 Temp 加 Defender 排除项', () => {
  const doc = loadWorkflow('desktop-build.yml')
  const build = doc.jobs && doc.jobs.build
  assert.ok(build, 'build job 应存在')
  const steps = build.steps || []
  const exclusionIdx = steps.findIndex((s) =>
    typeof s.name === 'string' && /Defender/i.test(s.name))
  const testIdx = steps.findIndex((s) =>
    typeof s.name === 'string' && /Desktop unit tests/i.test(s.name))

  assert.ok(exclusionIdx >= 0, '缺少 Defender 排除项步骤——它是 Windows EPERM 拦发版的治本手')
  assert.ok(testIdx >= 0, '找不到 Desktop unit tests 步骤')
  assert.ok(exclusionIdx < testIdx,
    `Defender 排除项必须排在单元测试之前（实际 ${exclusionIdx} vs ${testIdx}）`)

  const step = steps[exclusionIdx]
  assert.match(String(step.if || ''), /runner\.os\s*==\s*'Windows'/,
    'Defender 排除项只该在 Windows 腿跑')
  // 加排除项失败不许拦构建：部分 runner 镜像禁用了 Defender 或不给加，
  // 那种情况下退回测试侧的 EPERM 兜底即可，不该因此把发版拦了。
  assert.equal(step['continue-on-error'], true,
    'Defender 排除项失败不许中断构建（continue-on-error 必须为 true）')
})

// 执行真实打包步骤的 shell，仅替换系统签名和打包命令，避免测试接触真实密钥。
for (const [signed, unlockFails] of [[true, false], [false, false], [true, true]]) {
  test(`macOS packaging keychain (credentials: ${signed}, unlock failure: ${unlockFails})`, () => {
    const step = loadWorkflow('desktop-build.yml').jobs.build.steps.find((s) =>
      s.name === 'Package installers (macOS, signed & notarized)')
    const harness = `
      sudo() { :; }
      ulimit() { printf '1024\\n'; }
      security() {
        if [ "$UNLOCK_FAILS" = true ]; then return 75; fi
        [ "$1" = unlock-keychain ] && [ "$2" = -p ] &&
        [ "$3" = awd-tmp-keychain ] && [ "$4" = "$RUNNER_TEMP/awd-sign.keychain-db" ] || return 71
        export UNLOCKED_KEYCHAIN="$4"
      }
      npx() {
        [ "$1" = electron-builder ] || return 72
        if [ "$EXPECT_SIGNED" = true ]; then
          [ -z "\${CSC_LINK:-}" ] &&
          [ "\${CSC_KEYCHAIN:-}" = "$RUNNER_TEMP/awd-sign.keychain-db" ] &&
          [ "\${UNLOCKED_KEYCHAIN:-}" = "$CSC_KEYCHAIN" ] || return 73
        else
          [ -z "\${CSC_KEYCHAIN:-}" ] && [ -z "\${CSC_LINK:-}" ] || return 74
        fi
      }
    `
    const result = require('child_process').spawnSync('bash', ['-e', '-c', harness + step.run], {
      encoding: 'utf8',
      env: {
        PATH: process.env.PATH,
        RUNNER_TEMP: '/tmp/release keychain test',
        CSC_LINK: signed ? 'fixture-p12-base64' : '',
        CSC_KEY_PASSWORD: 'fixture-p12-password',
        APPLE_API_KEY_B64: '',
        EXPECT_SIGNED: String(signed),
        UNLOCK_FAILS: String(unlockFails),
      },
    })
    assert.equal(result.status, unlockFails ? 75 : 0, result.stderr || result.stdout)
  })
}

// ---- pack-release.yml：四个 Python 运行时 pack 的双平台矩阵（dev-board#529）----
// 这一组是纯静态检查：本机跑不了 GitHub Actions，只能把「一改就出事」的几条
// 契约钉在文本与解析结果上。

const PACK_RELEASE = fs.readFileSync(path.join(workflowsDir, 'pack-release.yml'), 'utf8')
const PACK_RELEASE_DOC = yaml.load(PACK_RELEASE)

test('pack-release.yml：pack_id 是显式枚举，四个 runtime pack 都在其中', () => {
  const options = PACK_RELEASE_DOC.on.workflow_dispatch.inputs.pack_id.options
  assert.deepStrictEqual(
    [...options].sort(),
    ['asr-runtime', 'kokoro-runtime', 'litigation-visual', 'mineru-runtime', 'pptx-runtime']
  )
})

test('pack-release.yml：app 组件只在 mac 腿产一次（两台机各产一份同名 tar.gz 会让 sha256 对不上）', () => {
  assert.match(PACK_RELEASE, /COMPONENTS=lib,app/)
  const plats = PACK_RELEASE_DOC.jobs.runtime.strategy.matrix.include.map((e) => e.plat)
  assert.deepStrictEqual([...plats].sort(), ['mac-arm64', 'win-x64'])
})

test('pack-release.yml：release 必须标 prerelease（否则顶掉仓库级 releases/latest，污染镜像同步）', () => {
  const step = PACK_RELEASE_DOC.jobs.release.steps.find(
    (s) => typeof s.uses === 'string' && s.uses.startsWith('softprops/action-gh-release')
  )
  assert.ok(step, 'release job 应当有 action-gh-release 步骤')
  assert.strictEqual(step.with.prerelease, true)
})

test('pack-release.yml：runtime 腿必须真起一次服务打 /health，不能只打包不验', () => {
  const names = PACK_RELEASE_DOC.jobs.runtime.steps.map((s) => s.name || '')
  assert.ok(names.includes('Smoke test from pack layout'), '缺少从 pack 布局起服务的冒烟步骤')
  assert.match(PACK_RELEASE, /\/health|\/docs/)
})

// 执行实际冒烟准备代码：GNU tar 要 POSIX 路径，原生 Python 的环境变量要 Windows 路径。
// 本机没有 cygpath，仅替换这个平台边界与文件系统写操作；服务启动仍由真实双平台 CI 验证。
for (const plat of ['win-x64', 'mac-arm64']) {
  test(`pack smoke paths reach tar and native Python in their platform format (${plat})`, () => {
    const step = PACK_RELEASE_DOC.jobs.runtime.steps.find((s) => s.name === 'Smoke test from pack layout')
    const setup = step.run.slice(0, step.run.indexOf('BODY_GREP='))
      .replace(/\$\{\{ matrix.plat \}\}/g, plat)
      .replace(/\$\{\{ steps.svc.outputs.name \}\}/g, 'asr-service')
    const result = require('child_process').spawnSync('bash', ['-e', '-c', `
      rm() { :; }; mkdir() { :; }; cp() { :; }
      cygpath() {
        case "$1:$2" in
          '-u:D:\\a\\runner temp/packroot') printf '%s' '/d/a/runner temp/packroot' ;;
          '-w:/d/a/runner temp/packroot/lib') printf '%s' 'D:\\a\\runner temp\\packroot\\lib' ;;
          *) return 71 ;;
        esac
      }
      ${setup}
      printf '%s\\n' "$ROOT" "$PYTHONPATH"
    `], {
      cwd: require('os').tmpdir(), encoding: 'utf8',
      env: { PATH: process.env.PATH, RUNNER_TEMP: plat === 'win-x64' ? 'D:\\a\\runner temp' : '/tmp/runner temp' },
    })
    assert.equal(result.status, 0, result.stderr)
    assert.deepStrictEqual(result.stdout.trim().split('\n'), plat === 'win-x64'
      ? ['/d/a/runner temp/packroot', 'D:\\a\\runner temp\\packroot\\lib']
      : ['/tmp/runner temp/packroot', '/tmp/runner temp/packroot/lib'])
  })
}

test('pack-release.yml：不缓存 pysvc（pack 产物必须每次从 requirements.lock 真装一遍）', () => {
  assert.doesNotMatch(PACK_RELEASE, /actions\/cache@[^\n]*\n[\s\S]{0,400}?pysvc/)
})

test('pack-release.yml：两条老腿只在 litigation-visual 时跑，runtime 腿只在四个 runtime pack 时跑', () => {
  for (const job of ['mac', 'win']) {
    assert.strictEqual(PACK_RELEASE_DOC.jobs[job].if, "inputs.pack_id == 'litigation-visual'", job)
  }
  assert.strictEqual(PACK_RELEASE_DOC.jobs.runtime.if, "inputs.pack_id != 'litigation-visual'")
  // 三条腿里必有两条被 if 跳过（skipped），merge 的门控不能用「全成功」写法，
  // 否则永远不跑；但也不能宽到 always()——那样任一腿失败照发半成品。
  const { merge, release } = PACK_RELEASE_DOC.jobs
  assert.deepStrictEqual([].concat(merge.needs), ['mac', 'win', 'runtime'])
  assert.match(String(merge.if), /!cancelled\(\)/)
  assert.match(String(merge.if), /failure/)
  // 发布只在 merge 成功之后，且 build_only 时整个跳过（dev-board#2420）。
  assert.deepStrictEqual([].concat(release.needs), ['merge'])
  assert.match(String(release.if), /needs\.merge\.result == 'success'/)
  assert.match(String(release.if), /!inputs\.build_only/)
})

test('pack-release.yml：默认只读，只有 release job 有 contents: write，build_only 是布尔输入（dev-board#2420）', () => {
  assert.deepStrictEqual(PACK_RELEASE_DOC.permissions, { contents: 'read' })
  for (const [id, job] of Object.entries(PACK_RELEASE_DOC.jobs)) {
    const write = job.permissions && Object.values(job.permissions).includes('write')
    assert.strictEqual(Boolean(write), id === 'release', id)
    const publishes = (job.steps || []).some((s) => typeof s.uses === 'string' && s.uses.startsWith('softprops/action-gh-release'))
    assert.strictEqual(publishes, id === 'release', id)
  }
  assert.strictEqual(PACK_RELEASE_DOC.on.workflow_dispatch.inputs.build_only.type, 'boolean')
  assert.strictEqual(PACK_RELEASE_DOC.on.workflow_dispatch.inputs.build_only.default, false)
})

test('master 暖缓存与安装包实际消费的缓存路径、key 和运行时参数一致', () => {
  const warm = loadWorkflow('cache-warm.yml')
  const build = loadWorkflow('desktop-build.yml').jobs.build
  const warmSteps = warm.jobs.warm.steps
  const cache = warmSteps.find(s => s.id === 'cache').with
  const command = warmSteps.find(s => s.name === 'Bundle CPython runtime').run
  for (const { plat } of warm.jobs.warm.strategy.matrix.include) {
    const expand = value => value.replaceAll('${{ matrix.plat }}', plat).trim()
    const consumer = build.steps.find(s => s.name === `Cache python runtime / graphviz (${plat})`).with
    assert.equal(expand(cache.path), consumer.path.trim())
    assert.equal(expand(cache.key), consumer.key)
    assert.ok(build.steps.some(s => s.run?.trim() === expand(command)))
  }
  assert.deepEqual(warm.on.push.branches, ['master'])
  assert.ok(!warm.on.push.tags)
})

test('upgrade provenance accepts pinned official tag runs and rejects branch, foreign, failed or mismatched builds', async () => {
  const { validateBuild } = await import('../scripts/download-upgrade-build.mjs')
  const sha = 'a'.repeat(40)
  const build = { repository: { full_name: 'AI-WorkDeck/aiworkdeck' }, path: '.github/workflows/desktop-build.yml', conclusion: 'success', head_sha: sha, event: 'push', head_branch: 'v0.71.0' }
  const expected = { sha, version: '0.71.0', tagSha: sha, sourceVersion: '0.71.0' }
  assert.doesNotThrow(() => validateBuild(build, expected))
  assert.doesNotThrow(() => validateBuild({ ...build, event: 'workflow_dispatch', head_branch: 'candidate' }, expected))
  for (const patch of [
    { event: 'pull_request' }, { head_branch: 'master' }, { head_branch: 'v0.72.0' },
    { head_sha: 'b'.repeat(40) }, { conclusion: 'failure' },
    { repository: { full_name: 'someone/aiworkdeck' } }, { path: '.github/workflows/ci.yml' }
  ]) assert.throws(() => validateBuild({ ...build, ...patch }, expected))
  assert.throws(() => validateBuild(build, { ...expected, tagSha: 'b'.repeat(40) }))
  assert.throws(() => validateBuild(build, { ...expected, sourceVersion: '0.70.0' }))
})

test('upgrade release gate verifies manifest signature, exact version, official URL and real bytes', async () => {
  const { signedInstaller, verifyInstaller } = await import('../scripts/download-upgrade-build.mjs')
  const crypto = require('crypto'), os = require('os')
  const { privateKey, publicKey } = crypto.generateKeyPairSync('ed25519')
  const payload = Buffer.from('synthetic signed installer')
  const info = { version: '0.71.0', size: payload.length, sha256: crypto.createHash('sha256').update(payload).digest('hex'), urls: ['https://github.com/AI-WorkDeck/aiworkdeck/releases/download/v0.71.0/AI.WorkDeck.Setup.0.71.0.exe'] }
  const bytes = Buffer.from(JSON.stringify({ channels: { '0.71': { latest: '0.71.0', installers: { win32: info } } } }))
  const signature = crypto.sign(null, bytes, privateKey).toString('base64')
  const expected = signedInstaller(bytes, signature, publicKey, '0.71.0', 'win32')
  assert.equal(expected.name, 'AI.WorkDeck.Setup.0.71.0.exe')
  assert.throws(() => signedInstaller(Buffer.concat([bytes, Buffer.from(' ')]), signature, publicKey, '0.71.0', 'win32'))
  assert.throws(() => signedInstaller(bytes, signature, crypto.generateKeyPairSync('ed25519').publicKey, '0.71.0', 'win32'))
  assert.throws(() => signedInstaller(bytes, signature, publicKey, '0.72.0', 'win32'))
  assert.throws(() => signedInstaller(bytes, signature, publicKey, '0.71.0', 'darwin-arm64'))
  const wrongUrl = Buffer.from(bytes.toString().replace('AI-WorkDeck/aiworkdeck/releases', 'someone/aiworkdeck/releases'))
  assert.throws(() => signedInstaller(wrongUrl, crypto.sign(null, wrongUrl, privateKey).toString('base64'), publicKey, '0.71.0', 'win32'))
  // 0.99.2 is published in channel 0.100; channel 0.99 keeps 0.99.1 and must not be read for it.
  const info0992 = { ...info, version: '0.99.2', urls: [info.urls[0].replace(/v0\.71\.0\/AI\.WorkDeck\.Setup\.0\.71\.0/, 'v0.99.2/AI.WorkDeck.Setup.0.99.2')] }
  const feed0992 = Buffer.from(JSON.stringify({ latestMajor: '0.100', channels: { '0.99': { latest: '0.99.1', installers: { win32: { ...info, version: '0.99.0' } } }, '0.100': { latest: '0.99.2', installers: { win32: info0992 } } } }))
  assert.equal(signedInstaller(feed0992, crypto.sign(null, feed0992, privateKey).toString('base64'), publicKey, '0.99.2', 'win32').name, 'AI.WorkDeck.Setup.0.99.2.exe')
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'upgrade-byte-gate-'))
  try {
    const file = path.join(dir, 'fixture.exe'); fs.writeFileSync(file, payload)
    assert.equal(await verifyInstaller(file, expected), info.sha256)
    await assert.rejects(verifyInstaller(file, { ...expected, size: info.size + 1 }))
    fs.writeFileSync(file, Buffer.alloc(payload.length))
    await assert.rejects(verifyInstaller(file, expected))
  } finally { fs.rmSync(dir, { recursive: true, force: true }) }
})

test('Mac upgrade fixture uses explicit 0.71 to 0.72 inputs and rejects absent/equal/older versions', async () => {
  const { validateVersions, signedManifest } = await import('../scripts/test-full-upgrade-mac-feed.mjs')
  const crypto = require('crypto')
  for (const [baseline, candidate] of [[undefined, '0.72.0'], ['0.71.0', undefined], ['0.71.0', '0.71.0'], ['0.71.0', '0.70.9'], ['0.71.0', 'latest'], ['0.76.1', '0.76.2']]) {
    assert.throws(() => validateVersions(baseline, candidate))
  }
  const installer = { version: '0.72.0', size: 1, sha256: 'a'.repeat(64), urls: ['http://127.0.0.1/candidate.dmg'] }
  const fixture = signedManifest(installer, '0.71.0')
  const manifest = JSON.parse(fixture.bytes)
  assert.equal(manifest.latestMajor, '0.72')
  assert.equal(manifest.channels['0.71'].latest, '0.71.0')
  assert.deepEqual(manifest.channels['0.72'].installers['darwin-arm64'], installer)
  assert(crypto.verify(null, fixture.bytes, fixture.publicKey, Buffer.from(fixture.signature.toString().trim(), 'base64')))
  const workflow = loadWorkflow('full-upgrade-mac-smoke.yml')
  const env = workflow.jobs['native-upgrade'].steps.find(s => s.run?.includes('test-full-upgrade-mac.mjs')).env
  assert.equal(env.BASELINE_VERSION, '${{ inputs.baseline_version }}')
  assert.equal(env.CANDIDATE_VERSION, '${{ inputs.candidate_version }}')
  for (const kind of ['baseline', 'candidate']) {
    const win = loadWorkflow('full-upgrade-smoke.yml').jobs.windows.steps.find(s => s.name === 'Download and identify signed installer builds')
    assert.equal(win.env[kind.toUpperCase() + '_SHA'], '${{ inputs.' + kind + '_sha }}')
    assert(win.run.includes(`download-upgrade-build.mjs ${kind} win32`))
  }
})

test('Mac upgrade fixture drives 0.99.0 to 0.99.2 through channel 0.100; other same-X.Y pairs stay refused', async () => {
  const { validateVersions, signedManifest } = await import('../scripts/test-full-upgrade-mac-feed.mjs')
  const crypto = require('crypto')
  // 0.99.2 is the one release registered as a full installer in channel 0.100 (scripts/release-channel.js).
  for (const [baseline, candidate] of [['0.99.0', '0.99.1'], ['0.99.2', '0.99.3'], ['0.100.0', '0.100.1'], ['0.98.3', '0.98.4']]) {
    assert.throws(() => validateVersions(baseline, candidate), /different update channels/, `${baseline} -> ${candidate}`)
  }
  validateVersions('0.99.0', '0.99.2')
  validateVersions('0.99.2', '0.100.0') // a 0.99.2 shell still reads its own patches from channel 0.99
  const installer = { version: '0.99.2', size: 1, sha256: 'a'.repeat(64), urls: ['http://127.0.0.1/candidate.dmg'] }
  const fixture = signedManifest(installer, '0.99.0')
  const manifest = JSON.parse(fixture.bytes)
  assert.equal(manifest.latestMajor, '0.100')
  assert.deepEqual(Object.keys(manifest.channels).sort(), ['0.100', '0.99'])
  assert.equal(manifest.channels['0.99'].latest, '0.99.0')
  assert.equal(manifest.channels['0.100'].latest, '0.99.2')
  assert.deepEqual(manifest.channels['0.100'].installers['darwin-arm64'], installer)
  assert(crypto.verify(null, fixture.bytes, fixture.publicKey, Buffer.from(fixture.signature.toString().trim(), 'base64')))
  const next = JSON.parse(signedManifest({ ...installer, version: '0.100.0' }, '0.99.2').bytes)
  assert.deepEqual(Object.keys(next.channels), ['0.100'])
  assert.equal(next.channels['0.100'].installers['darwin-arm64'].version, '0.100.0')
  // The script that checks the live production manifest looks the candidate up by the same channel rule.
  const mac = fs.readFileSync(path.join(__dirname, '../scripts/test-full-upgrade-mac.mjs'), 'utf8')
  assert(mac.includes('const major = channelOf(versions.candidate)'))
  assert(!/versions\.candidate\.split\('\.'\)/.test(mac))
})

test('Windows AppUpdater fixture keys its feed by the release channel, so 0.99.2 is offered in channel 0.100', async () => {
  const ps1 = fs.readFileSync(path.join(__dirname, '../scripts/test-full-upgrade.ps1'), 'utf8')
  // The same-channel refusal and the fixture feed both take the channel from release-channel.js.
  assert(ps1.includes("& node (Join-Path $PSScriptRoot 'release-channel.js') channel $CandidateVersion"))
  assert(ps1.includes("if ($Mechanism -eq 'AppUpdater' -and $candidateChannel -eq $oldShellChannel) { throw"))
  assert(!/version\.split\('\.'\)/.test(ps1), 'the fixture feed must not derive the channel from the version')
  assert(ps1.includes('"`"$OutDir`"", $candidateChannel)'))
  const { execFileSync, spawn } = require('child_process'), os = require('os')
  const channel = v => execFileSync(process.execPath, [path.join(__dirname, '../scripts/release-channel.js'), 'channel', v], { encoding: 'utf8' }).trim()
  const shell = v => v.split('.').slice(0, 2).join('.')
  assert.notEqual(channel('0.99.2'), shell('0.99.0')) // 0.99.0 -> 0.99.2 is a full-installer upgrade
  assert.equal(channel('0.99.1'), shell('0.99.0')) // 0.99.0 -> 0.99.1 stays refused
  // Run the embedded feed script itself (on a free port) and read the manifest it serves.
  const feed = ps1.match(/@'\n(import fs[\s\S]+?)\n'@/)[1]
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-win-feed-'))
  let child
  try {
    const port = await new Promise(resolve => { const s = require('net').createServer().listen(0, '127.0.0.1', () => { const p = s.address().port; s.close(() => resolve(p)) }) })
    fs.writeFileSync(path.join(dir, 'feed.mjs'), feed.replaceAll('19568', String(port)))
    fs.writeFileSync(path.join(dir, 'installer.exe'), 'fixture')
    child = spawn(process.execPath, [path.join(dir, 'feed.mjs'), path.join(dir, 'installer.exe'), '0.99.2', dir, channel('0.99.2')], { stdio: 'ignore' })
    for (let i = 0; i < 100 && !fs.existsSync(path.join(dir, 'feed-ready')); i++) await new Promise(r => setTimeout(r, 50))
    const manifest = await (await fetch(`http://127.0.0.1:${port}/manifest.json`)).json()
    assert.equal(manifest.latestMajor, '0.100')
    assert.deepEqual(Object.keys(manifest.channels), ['0.100'])
    assert.equal(manifest.channels['0.100'].latest, '0.99.2')
    assert.equal(manifest.channels['0.100'].installers.win32.version, '0.99.2')
  } finally {
    if (child) child.kill()
    fs.rmSync(dir, { recursive: true, force: true })
  }
})

test('Native Windows baseline directory syntax is bound to known builder lockfile versions', async () => {
  const { nsisDirectoryStyle } = await import('../scripts/download-upgrade-build.mjs')
  const lock = version => ({ packages: { 'node_modules/electron-builder': { version } } })
  assert.deepEqual(nsisDirectoryStyle(lock('24.13.3')), { version: '24.13.3', directoryStyle: 'quoted' })
  assert.deepEqual(nsisDirectoryStyle(lock('26.5.4')), { version: '26.5.4', directoryStyle: 'unquoted' })
  for (const version of ['25.0.0', '27.0.0', undefined]) assert.throws(() => nsisDirectoryStyle(lock(version)))
  assert.throws(() => nsisDirectoryStyle({}))
})

// CI capacity (readiness 2026-11-25): Actions queues were saturated by superseded PR runs and a Windows
// installer build on almost every PR. These pin the rules: PR runs cancel their superseded run; on master and
// tags a running run is never cancelled, and pending runs collapse to the newest (one pending per group); the
// Windows installer build on a PR only runs when dependency-scope says installer contents changed or the PR
// carries `full-build`; tags still build both platforms and release.
const CONCURRENCY_GROUP = '${{ github.workflow }}-${{ github.event.pull_request.number || github.ref }}'
for (const file of ['ci.yml', 'supply-chain.yml', 'desktop-build.yml', 'journeys.yml', 'marketing-screenshots.yml']) {
  test(`${file}: one run per PR; master/tags never cancel a running run`, () => {
    const wf = yaml.load(fs.readFileSync(path.join(workflowsDir, file), 'utf8'))
    assert.ok(wf.concurrency, `${file} needs a concurrency block`)
    if (file === 'desktop-build.yml') {
      // labelled with anything but full-build: own group (never cancels the running build)
      assert.ok(wf.concurrency.group.startsWith(CONCURRENCY_GROUP), wf.concurrency.group)
      assert.match(wf.concurrency.group, /github\.event\.label\.name != 'full-build'.*github\.run_id/)
    } else {
      assert.strictEqual(wf.concurrency.group, CONCURRENCY_GROUP)
    }
    assert.strictEqual(wf.concurrency['cancel-in-progress'], "${{ github.event_name == 'pull_request' }}")
  })
}

test('desktop-build.yml: PR installer build is gated by dependency-scope.build; tags still build mac+win', () => {
  const wf = yaml.load(fs.readFileSync(path.join(workflowsDir, 'desktop-build.yml'), 'utf8'))
  const build = wf.jobs.build
  assert.match(build.if, /github\.event_name != 'pull_request' \|\| needs\.dependency-scope\.outputs\.build == 'true'/)
  assert.ok(wf.jobs['dependency-scope'].outputs.build, 'dependency-scope must expose a build output')
  const scope = wf.jobs['dependency-scope'].steps.find((s) => s.id === 'scope')
  assert.match(scope.run, /full-build|FULL_BUILD/)
  assert.match(scope.env.FULL_BUILD, /'full-build'/)
  assert.match(String(build.strategy.matrix.os), /startsWith\(github\.ref, 'refs\/tags\/v'\).*macos-latest.*windows-latest/)
  assert.ok(wf.on.schedule && wf.on.schedule.length, 'nightly master build keeps installer coverage for source-only PRs')
  assert.ok(wf.on.pull_request.types.includes('labeled'), 'adding the full-build label must start the build')
  assert.match(wf.jobs['dependency-scope'].if, /github\.event\.action != 'labeled' \|\| github\.event\.label\.name == 'full-build'/)
  assert.match(wf.jobs.release.if, /startsWith\(github\.ref, 'refs\/tags\/v'\)/)
})

test('ci.yml: Desktop unit tests (Linux) installs frontend deps first (desktop tests load jsdom from frontend/node_modules)', () => {
  const wf = yaml.load(fs.readFileSync(path.join(workflowsDir, 'ci.yml'), 'utf8'))
  const steps = wf.jobs['desktop-unit'].steps
  const fe = steps.findIndex((s) => s['working-directory'] === 'frontend' && /npm ci/.test(s.run || ''))
  const unit = steps.findIndex((s) => s['working-directory'] === 'desktop' && /npm test/.test(s.run || ''))
  assert.ok(fe >= 0 && unit > fe, 'frontend npm ci must run before the desktop unit tests')
})

// Journeys and Marketing screenshots are required checks on PRs (master-green, 2026-11-25): they must
// trigger on every PR and skip their job (skipped counts as passed) instead of using a workflow-level paths
// filter, which would leave a required check pending forever on PRs that don't touch those paths.
for (const [file, job] of [['journeys.yml', 'journeys'], ['marketing-screenshots.yml', 'capture']]) {
  test(`${file}: required-check safe — no PR paths filter, job gated by the scope job`, () => {
    const wf = yaml.load(fs.readFileSync(path.join(workflowsDir, file), 'utf8'))
    assert.ok(!(wf.on.pull_request && wf.on.pull_request.paths), 'no workflow-level paths filter on pull_request')
    assert.deepStrictEqual([].concat(wf.jobs[job].needs), ['scope'])
    assert.ok(wf.jobs[job].if.includes("github.event_name != 'pull_request' || needs.scope.outputs.run == 'true'"))
    assert.ok(wf.jobs[job].if.includes('!cancelled()'))
    assert.strictEqual(wf.jobs.scope.if, "github.event_name == 'pull_request'")
  })
}

// Maven Central flakes (429 / dropped transfers) must not turn required checks red (2026-11-25, dev-board#1816).
// One cold-build job writes the Linux Maven cache; every other Maven job restores it read-only and can fall back
// to Google's Central mirror. Partial caches saved by -DskipTests or dependency-only jobs stuck under an exact key.
const repoRoot = path.join(workflowsDir, '..', '..')
const mavenSetup = './.github/actions/maven-setup'
for (const [file, job] of [
  ['ci.yml', 'backend'], ['journeys.yml', 'journeys'], ['marketing-screenshots.yml', 'capture'],
  ['supply-chain.yml', 'sbom'], ['model-matrix.yml', 'matrix'], ['model-catalogue-audit.yml', 'audit'],
]) {
  test(`${file}: ${job} restores the warm Maven cache read-only through the shared setup, before any mvn`, () => {
    const steps = yaml.load(fs.readFileSync(path.join(workflowsDir, file), 'utf8')).jobs[job].steps
    const setup = steps.findIndex((s) => s.uses === mavenSetup)
    assert.ok(setup >= 0, 'uses the shared Maven setup')
    assert.ok(!(steps[setup].with && steps[setup].with.restore === 'false'), 'restores the warm cache')
    const firstMvn = steps.findIndex((s) => /\bmvn\b|build\.sh/.test(String(s.run || '')))
    assert.ok(firstMvn > setup, 'Maven setup runs before the first mvn')
    assert.ok(!steps.some((s) => /^actions\/cache@/.test(String(s.uses)) && /\.m2/.test(String(s.with && s.with.path))),
      'no job but the warm job saves the Maven cache')
    const javaStep = steps.find((s) => String(s.uses).startsWith('actions/setup-java'))
    assert.ok(!javaStep.with.cache, 'setup-java cache: maven would save a partial cache')
  })
}

test('no workflow uses setup-java cache: maven; only the warm job and desktop-build (macOS/Windows) save ~/.m2', () => {
  for (const file of fs.readdirSync(workflowsDir).filter((f) => f.endsWith('.yml'))) {
    const wf = yaml.load(fs.readFileSync(path.join(workflowsDir, file), 'utf8'))
    for (const [id, job] of Object.entries(wf.jobs || {})) {
      for (const s of job.steps || []) {
        assert.ok(!(String(s.uses).startsWith('actions/setup-java') && s.with && s.with.cache), `${file}:${id} setup-java cache`)
        const savesM2 = /^actions\/cache(\/save)?@/.test(String(s.uses)) && /\.m2/.test(String(s.with && s.with.path))
        if (savesM2) assert.ok(['maven-cache-warm.yml', 'desktop-build.yml'].includes(file), `${file}:${id} saves ~/.m2`)
      }
    }
  }
  const matrixOs = yaml.load(fs.readFileSync(path.join(workflowsDir, 'desktop-build.yml'), 'utf8')).jobs.build.strategy.matrix.os
  assert.ok(!/ubuntu/.test(matrixOs), 'desktop-build caches are per-OS and never Linux')
})

test('maven-setup action: restore-only cache, fallback settings installed, short retries', () => {
  const action = yaml.load(fs.readFileSync(path.join(repoRoot, '.github/actions/maven-setup/action.yml'), 'utf8'))
  const [restore, settings] = action.runs.steps
  assert.match(restore.uses, /^actions\/cache\/restore@/)
  assert.match(restore.with.key, /^maven-warm-/)
  assert.match(restore.with['restore-keys'], /maven-warm-\$\{\{ runner\.os \}\}-\$\{\{ runner\.arch \}\}-\n/)
  assert.match(settings.run, /ci-settings\.xml" ~\/\.m2\/settings\.xml/)
  const count = Number(/retryHandler\.count=(\d+)/.exec(settings.run)[1])
  assert.ok(count <= 2, 'long Central retries delay the fallback by minutes per artifact')
})

test('ci-settings.xml: Central first, Google mirror second, for dependencies and plugins; no <mirror>', () => {
  const xml = fs.readFileSync(path.join(repoRoot, '.github/actions/maven-setup/ci-settings.xml'), 'utf8').split('-->').map((p) => p.split('<!--')[0]).join('')
  assert.ok(!/<mirrors?>/.test(xml), 'a mirror would replace Central instead of backing it up')
  for (const tag of ['repositories', 'pluginRepositories']) {
    const block = new RegExp(`<${tag}>([\\s\\S]*?)</${tag}>`).exec(xml)[1]
    const urls = [...block.matchAll(/<url>([^<]+)<\/url>/g)].map((m) => m[1])
    assert.deepStrictEqual(urls, ['https://repo.maven.apache.org/maven2', 'https://maven-central.storage-download.googleapis.com/maven2'], tag)
  }
  assert.match(xml, /<activeProfile>central-with-fallback<\/activeProfile>/)
})

test('maven-cache-warm.yml: cold build, key fixed before the build, saved only from a full success off-PR', () => {
  const wf = yaml.load(fs.readFileSync(path.join(workflowsDir, 'maven-cache-warm.yml'), 'utf8'))
  const steps = wf.jobs.maven.steps
  const names = steps.map((s) => s.name || s.uses)
  const idx = (re) => names.findIndex((n) => re.test(n))
  assert.ok(idx(/^Cache key/) < idx(/^Empty local repository/))
  assert.match(steps[idx(/^Empty local repository/)].run, /rm -rf ~\/\.m2\/repository/)
  assert.strictEqual(steps.find((s) => s.uses === mavenSetup).with.restore, 'false')
  assert.ok(!steps.some((s) => /^actions\/cache(\/restore)?@/.test(String(s.uses))), 'never restores')
  for (const re of [/^Install plugin-api/, /^Official plugins/, /^Backend verify/, /^SBOM goal/]) assert.ok(idx(re) > idx(/^Empty local/), String(re))
  const save = steps[steps.length - 1]
  assert.match(save.uses, /^actions\/cache\/save@/)
  assert.strictEqual(save.if, "github.event_name != 'pull_request'")
  assert.strictEqual(save.with.key, '${{ steps.key.outputs.key }}')
  assert.ok(wf.on.schedule && wf.on.push.paths.includes('**/pom.xml'))
  // official plugins built by CI are the ones warmed
  const ciRuns = yaml.load(fs.readFileSync(path.join(workflowsDir, 'ci.yml'), 'utf8')).jobs.backend.steps.map((s) => String(s.run || ''))
  const warmRun = steps[idx(/^Official plugins/)].run
  for (const m of ciRuns.join('\n').matchAll(/official-plugins\/([\w-]+)\/build\.sh/g)) assert.ok(warmRun.includes(m[0]), m[0])
})

test('journeys.yml: app-e2e runs only when the stack came up (no misleading follow-on error after a failed build)', () => {
  const steps = yaml.load(fs.readFileSync(path.join(workflowsDir, 'journeys.yml'), 'utf8')).jobs.journeys.steps
  assert.ok(steps.find((s) => s.id === 'servers'))
  assert.match(steps.find((s) => s.name === 'Whole-app journeys (app-e2e)').if, /steps\.servers\.outcome == 'success'/)
})

test('codeql.yml: PRs analyse the languages they touch; master/schedule analyse all five; default query suite', () => {
  const wf = yaml.load(fs.readFileSync(path.join(workflowsDir, 'codeql.yml'), 'utf8'))
  const pick = wf.jobs.languages.steps.find((s) => s.id === 'pick').run
  assert.match(pick, /all='\["actions","c-cpp","java-kotlin","javascript-typescript","python"\]'/)
  assert.match(pick, /if \[ "\$EVENT" != pull_request \]/)
  for (const lang of ['actions', 'c-cpp', 'java-kotlin', 'javascript-typescript', 'python']) assert.ok(pick.includes(`"${lang}"`), lang)
  assert.ok(wf.on.schedule && wf.on.push.branches.includes('master'))
  const analyze = wf.jobs.analyze
  assert.strictEqual(analyze.name, 'Analyze (${{ matrix.language }})')
  const init = analyze.steps.find((s) => String(s.uses).startsWith('github/codeql-action/init'))
  assert.strictEqual(init.with.queries, undefined, 'keep the default query suite (what default setup ran)')
  assert.strictEqual(wf.concurrency['cancel-in-progress'], "${{ github.event_name == 'pull_request' }}")
})

test('ci.yml: DPIA and PPT suites are job-gated by changed paths on PRs and always run on master', () => {
  const wf = yaml.load(fs.readFileSync(path.join(workflowsDir, 'ci.yml'), 'utf8'))
  for (const [job, out] of [['dpia-reports', 'dpia'], ['pptx-service', 'pptx']]) {
    assert.deepStrictEqual([].concat(wf.jobs[job].needs), ['paths'])
    assert.ok(wf.jobs[job].if.includes(`github.event_name != 'pull_request' || needs.paths.outputs.${out} == 'true'`), job)
    assert.ok(wf.jobs[job].if.includes('!cancelled()'), `${job} must not be skipped on master just because paths is skipped`)
  }
  assert.ok(!wf.on.pull_request || !wf.on.pull_request.paths, 'no workflow-level paths filter: it would leave required checks pending')
})

test('the update signing key is used in one step only: the release job, after the checks, into a draft', () => {
  const { jobs } = loadWorkflow('desktop-build.yml')
  const uses = Object.entries(jobs).flatMap(([job, { env, steps }]) => [{ env }, ...(steps || [])]
    .filter((part) => JSON.stringify(part).includes('UPDATE_SIGNING_KEY')).map((step) => [job, step.name]))
  assert.deepEqual(uses, [['release', 'Check the manifest, add full installers, sign']])
  assert.ok(!jobs.release.steps.some((s) => s.uses?.startsWith('actions/upload-artifact')), 'the signed manifest stays in the draft')
  assert.equal(jobs.release.steps.find((s) => s.uses?.startsWith('softprops/action-gh-release')).with.draft, true)
})

test('a tag build stops at the start when the pinned previous manifest is not the published one', () => {
  const step = loadWorkflow('desktop-build.yml').jobs['patch-gate'].steps.find((s) => s.name === 'Pinned previous manifest is the published one')
  assert.match(step.run, /sha256sum -c SHA256SUMS\ncurl -fsSL .*update\/desktop\/manifest\.json \| cmp - manifest\.json\ngh release download "\$tag" .*--pattern manifest-cn\.json .*\| cmp - manifest\.json/)
  assert.match(step.run, /^tag=\$\([^]*previous-release-tag\.js "\$GITHUB_REF_NAME"\)/)
  assert.equal(step.shell, 'bash', 'pipefail: an unreachable site stops it too')
})

test('clean-update-feed.yml keeps the signed list in a draft release, never in a run artifact', () => {
  const { steps } = loadWorkflow('clean-update-feed.yml').jobs.sign
  assert.ok(!steps.some((s) => s.uses?.startsWith('actions/upload-artifact')))
  const creates = steps.filter((s) => /gh release/.test(s.run))
  assert.equal(creates.length, 1)
  assert.match(creates[0].run, /^gh release create .*manifest\.json\.sig[^]* --draft --prerelease /)
})
