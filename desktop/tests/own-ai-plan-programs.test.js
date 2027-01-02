// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Program discovery & version checks for ChatGPT / Claude plans (dev-board#2863).
// Only fake binaries and virtual filesystems are used: never invokes real codex/claude or reads ~/.codex/~/.claude.
const test = require('node:test')
const assert = require('node:assert')
const fs = require('node:fs')
const path = require('node:path')
const {
  buildCleanPlanEnv,
  compareSemver,
  parseVersionFromOutput,
  parseWindowsCmdShim,
  probeAllPlanPrograms,
  probePlanProgram,
  resolvePlanExecutable,
} = require('../main/own-ai/plan-programs')

const { SCRATCH_ROOT, WINDOWS, writeFakeProgram, removeDir } = require('./_lib/fake-program')

function makeTempDir(t, prefix = 'plan-programs-') {
  fs.mkdirSync(SCRATCH_ROOT, { recursive: true })
  const dir = fs.mkdtempSync(path.join(SCRATCH_ROOT, prefix))
  t.after(() => removeDir(dir))
  return dir
}

function writeExecutable(filePath, content) {
  fs.mkdirSync(path.dirname(filePath), { recursive: true })
  fs.writeFileSync(filePath, content, { mode: 0o755 })
  fs.chmodSync(filePath, 0o755)
}

/** In-memory filesystem adapter for deterministic macOS/Windows layout tests. */
function makeVirtualFs({ files = {}, symlinks = {}, accessDenied = new Set() } = {}) {
  const norm = (p) => String(p).replace(/\\/g, '/').replace(/\/+$/, '').toLowerCase()
  const fileMap = new Map()
  const dirChildren = new Map()
  const symlinkMap = new Map()
  const deniedSet = new Set([...accessDenied].map(norm))

  const ensureDir = (dirPath) => {
    const k = norm(dirPath)
    if (!dirChildren.has(k)) dirChildren.set(k, new Map())
    const idx = k.lastIndexOf('/')
    if (idx > 0) {
      const parent = k.slice(0, idx)
      const name = dirPath.replace(/\\/g, '/').replace(/\/+$/, '').split('/').pop()
      ensureDir(parent)
      dirChildren.get(parent).set(name.toLowerCase(), { name, isDir: true })
    }
  }

  for (const [p, content] of Object.entries(files)) {
    const clean = p.replace(/\\/g, '/').replace(/\/+$/, '')
    const k = norm(p)
    fileMap.set(k, Buffer.isBuffer(content) ? content : Buffer.from(String(content), 'utf8'))
    const idx = clean.lastIndexOf('/')
    if (idx > 0) {
      const parent = clean.slice(0, idx)
      const name = clean.slice(idx + 1)
      ensureDir(parent)
      dirChildren.get(norm(parent)).set(name.toLowerCase(), { name, isDir: false })
    }
  }

  for (const [p, target] of Object.entries(symlinks)) {
    const clean = p.replace(/\\/g, '/').replace(/\/+$/, '')
    const k = norm(p)
    symlinkMap.set(k, target)
    const idx = clean.lastIndexOf('/')
    if (idx > 0) {
      const parent = clean.slice(0, idx)
      const name = clean.slice(idx + 1)
      ensureDir(parent)
      dirChildren.get(norm(parent)).set(name.toLowerCase(), { name, isDir: false })
    }
  }

  const enoent = (p) => Object.assign(new Error(`ENOENT: ${p}`), { code: 'ENOENT' })
  const eacces = (p) => Object.assign(new Error(`EACCES: ${p}`), { code: 'EACCES' })

  return {
    async stat(p) {
      const k = norm(p)
      if (deniedSet.has(k)) throw eacces(p)
      if (fileMap.has(k)) {
        const buf = fileMap.get(k)
        return { isFile: () => true, isDirectory: () => false, size: buf.length }
      }
      if (dirChildren.has(k)) {
        return { isFile: () => false, isDirectory: () => true, size: 0 }
      }
      throw enoent(p)
    },
    async lstat(p) {
      const k = norm(p)
      if (symlinkMap.has(k)) {
        return { isSymbolicLink: () => true, isFile: () => false, isDirectory: () => false }
      }
      return this.stat(p)
    },
    async access(p) {
      const k = norm(p)
      if (deniedSet.has(k)) throw eacces(p)
      if (!fileMap.has(k)) throw enoent(p)
    },
    async readdir(p, opts) {
      const k = norm(p)
      const children = dirChildren.get(k)
      if (!children) throw enoent(p)
      const entries = [...children.values()]
      if (opts?.withFileTypes) {
        return entries.map((e) => ({ name: e.name, isDirectory: () => e.isDir, isFile: () => !e.isDir }))
      }
      return entries.map((e) => e.name)
    },
    async readFile(p) {
      const k = norm(p)
      if (!fileMap.has(k)) throw enoent(p)
      return fileMap.get(k).toString('utf8')
    },
    async readlink(p) {
      const k = norm(p)
      if (!symlinkMap.has(k)) throw enoent(p)
      return symlinkMap.get(k)
    },
    async realpath(p) {
      return p
    },
    async readHead(p, maxBytes) {
      const k = norm(p)
      if (!fileMap.has(k)) throw enoent(p)
      return fileMap.get(k).subarray(0, maxBytes)
    },
  }
}

test('semver parsing and comparison enforce minimum versions', () => {
  assert.strictEqual(parseVersionFromOutput('codex-cli 0.177.4\n'), '0.177.4')
  assert.strictEqual(parseVersionFromOutput('2.1.355 (Claude Code)\n'), '2.1.355')
  assert.strictEqual(parseVersionFromOutput('no version here'), null)

  assert.strictEqual(compareSemver('0.177.3', '0.177.4'), -1)
  assert.strictEqual(compareSemver('0.177.4-beta.1', '0.177.4'), -1)
  assert.strictEqual(compareSemver('0.177.4', '0.177.4'), 0)
  assert.strictEqual(compareSemver('0.177.10', '0.177.4'), 1)
  assert.strictEqual(compareSemver('2.1.354', '2.1.355'), -1)
  assert.strictEqual(compareSemver('2.1.355', '2.1.355'), 0)
  assert.strictEqual(compareSemver('2.2.0', '2.1.355'), 1)
})

test('buildCleanPlanEnv strips inherited AI keys and parent session variables', () => {
  const dirty = {
    PATH: '/usr/bin:/bin',
    HOME: '/Users/example',
    ANTHROPIC_API_KEY: 'sk-ant-secret',
    ANTHROPIC_BASE_URL: 'https://proxy.example',
    CLAUDE_CODE_USE_BEDROCK: '1',
    CLAUDE_CONFIG_DIR: '/old/claude',
    CLAUDECODE: '1',
    OPENAI_API_KEY: 'sk-openai-secret',
    CODEX_HOME: '/old/codex',
    CODEX_API_KEY: 'sk-codex-secret',
    KEEP_ME: 'ok',
  }
  const clean = buildCleanPlanEnv(dirty, { CODEX_HOME: '/isolated/codex' }, 'darwin')
  assert.strictEqual(clean.KEEP_ME, 'ok')
  assert.strictEqual(clean.CODEX_HOME, '/isolated/codex')
  for (const k of [
    'ANTHROPIC_API_KEY',
    'ANTHROPIC_BASE_URL',
    'CLAUDE_CODE_USE_BEDROCK',
    'CLAUDE_CONFIG_DIR',
    'CLAUDECODE',
    'OPENAI_API_KEY',
    'CODEX_API_KEY',
  ]) {
    assert.strictEqual(clean[k], undefined, `expected ${k} stripped`)
  }
})

test('macOS fallback locations: homebrew, /usr/local, ~/.local/bin, nvm (default alias), fnm, volta, asdf, mise, pnpm, yarn, bun, Codex.app', async () => {
  const home = '/Users/lawyer'
  const machOBinary = Buffer.from([0xcf, 0xfa, 0xed, 0xfe, 0x00, 0x00])
  const locations = [
    ['homebrew', '/opt/homebrew/bin/codex'],
    ['usr-local', '/usr/local/bin/codex'],
    ['local-bin', `${home}/.local/bin/codex`],
    ['volta', `${home}/.volta/bin/codex`],
    ['asdf', `${home}/.asdf/shims/codex`],
    ['mise', `${home}/.local/share/mise/shims/codex`],
    ['pnpm', `${home}/Library/pnpm/codex`],
    ['yarn', `${home}/.yarn/bin/codex`],
    ['bun', `${home}/.bun/bin/codex`],
    ['chatgpt-app', '/Applications/ChatGPT.app/Contents/Resources/codex-cli/bin/codex'],
    ['codex-app', `${home}/Applications/Codex.app/Contents/Resources/codex`],
  ]

  for (const [label, binPath] of locations) {
    const fsOps = makeVirtualFs({ files: { [binPath]: machOBinary } })
    const res = await resolvePlanExecutable('chatgpt-plan', {
      platform: 'darwin',
      homePath: home,
      pathEnv: '/usr/bin:/bin',
      env: { PATH: '/usr/bin:/bin' },
      fsOps,
    })
    assert.deepStrictEqual(res.command, [binPath], `macOS ${label} should resolve`)
  }

  // nvm prefers alias/default over a higher version directory
  const nvmFs = makeVirtualFs({
    files: {
      [`${home}/.nvm/alias/default`]: 'lts/krypton\n',
      [`${home}/.nvm/alias/lts/krypton`]: 'v22\n',
      [`${home}/.nvm/versions/node/v22.14.0/bin/codex`]: machOBinary,
      [`${home}/.nvm/versions/node/v24.0.0/bin/codex`]: machOBinary,
    },
  })
  const nvmRes = await resolvePlanExecutable('chatgpt-plan', {
    platform: 'darwin',
    homePath: home,
    pathEnv: '/usr/bin:/bin',
    env: {},
    fsOps: nvmFs,
  })
  assert.deepStrictEqual(nvmRes.command, [`${home}/.nvm/versions/node/v22.14.0/bin/codex`])

  // fnm default alias on macOS Application Support
  const fnmFs = makeVirtualFs({
    files: {
      [`${home}/Library/Application Support/fnm/aliases/default/bin/claude`]: machOBinary,
    },
  })
  const fnmRes = await resolvePlanExecutable('claude-plan', {
    platform: 'darwin',
    homePath: home,
    pathEnv: '/usr/bin:/bin',
    env: {},
    fsOps: fnmFs,
  })
  assert.deepStrictEqual(fnmRes.command, [`${home}/Library/Application Support/fnm/aliases/default/bin/claude`])
})

test('Windows locations: Codex installer, npm, pnpm, Yarn, Claude ~/.local/bin, WindowsApps alias and MSIX registry', async () => {
  const home = 'C:\\Users\\Lawyer'
  const peBinary = Buffer.from([0x4d, 0x5a, 0x90, 0x00])
  const env = {
    LOCALAPPDATA: 'C:\\Users\\Lawyer\\AppData\\Local',
    APPDATA: 'C:\\Users\\Lawyer\\AppData\\Roaming',
    ProgramFiles: 'C:\\Program Files',
    SystemRoot: 'C:\\Windows',
  }

  const directCases = [
    ['chatgpt-plan', 'C:\\Users\\Lawyer\\AppData\\Local\\Programs\\OpenAI\\Codex\\bin\\codex.exe'],
    ['claude-plan', 'C:\\Users\\Lawyer\\.local\\bin\\claude.exe'],
    ['chatgpt-plan', 'C:\\Users\\Lawyer\\AppData\\Roaming\\npm\\codex.exe'],
    ['chatgpt-plan', 'C:\\Users\\Lawyer\\AppData\\Local\\pnpm\\codex.exe'],
    ['chatgpt-plan', 'C:\\Users\\Lawyer\\AppData\\Local\\Yarn\\bin\\codex.exe'],
  ]
  for (const [provider, exePath] of directCases) {
    const fsOps = makeVirtualFs({ files: { [exePath]: peBinary } })
    const res = await resolvePlanExecutable(provider, {
      platform: 'win32',
      homePath: home,
      pathEnv: '',
      env,
      fsOps,
      regQuery: async () => ({ code: 1, stdout: '' }),
    })
    assert.deepStrictEqual(res.command, [exePath], `Windows ${exePath} should resolve`)
  }

  // WindowsApps alias symlink -> MSIX package folder
  const pkgRoot = 'C:\\Program Files\\WindowsApps\\OpenAI.Codex_1.2.3.0_x64__2p2nqsd0c76g0'
  const aliasFs = makeVirtualFs({
    files: { [`${pkgRoot}\\app\\resources\\codex.exe`]: peBinary },
    symlinks: {
      'C:\\Users\\Lawyer\\AppData\\Local\\Microsoft\\WindowsApps\\OpenAI.Codex_2p2nqsd0c76g0\\codex.exe':
        `${pkgRoot}\\app\\Codex.exe`,
    },
  })
  const aliasRes = await resolvePlanExecutable('chatgpt-plan', {
    platform: 'win32',
    homePath: home,
    pathEnv: '',
    env,
    fsOps: aliasFs,
    regQuery: async () => { throw new Error('registry should not be queried when alias resolves') },
  })
  assert.deepStrictEqual(aliasRes.command, [`${pkgRoot}\\app\\resources\\codex.exe`])

  // MSIX registry fallback picks newest matching-arch package
  const newerPkg = 'OpenAI.Codex_2.0.0.0_x64__2p2nqsd0c76g0'
  const olderPkg = 'OpenAI.Codex_1.5.0.0_x64__2p2nqsd0c76g0'
  const regFs = makeVirtualFs({
    files: {
      [`C:\\Program Files\\WindowsApps\\${newerPkg}\\app\\resources\\codex-cli\\bin\\codex.exe`]: peBinary,
      [`C:\\Program Files\\WindowsApps\\${olderPkg}\\app\\resources\\codex-cli\\bin\\codex.exe`]: peBinary,
    },
  })
  const regRes = await resolvePlanExecutable('chatgpt-plan', {
    platform: 'win32',
    homePath: home,
    arch: 'x64',
    pathEnv: '',
    env,
    fsOps: regFs,
    regQuery: async (args) => {
      const target = args[1] || ''
      if (target.endsWith('Families\\OpenAI.Codex_2p2nqsd0c76g0')) {
        return {
          code: 0,
          stdout: [
            `HKEY_CURRENT_USER\\...\\Families\\OpenAI.Codex_2p2nqsd0c76g0\\${olderPkg}`,
            `HKEY_CURRENT_USER\\...\\Families\\OpenAI.Codex_2p2nqsd0c76g0\\${newerPkg}`,
          ].join('\r\n'),
        }
      }
      if (target.includes(newerPkg)) {
        return { code: 0, stdout: `    PackageRootFolder    REG_SZ    C:\\Program Files\\WindowsApps\\${newerPkg}\r\n` }
      }
      return { code: 1, stdout: '' }
    },
  })
  assert.deepStrictEqual(regRes.command, [
    `C:\\Program Files\\WindowsApps\\${newerPkg}\\app\\resources\\codex-cli\\bin\\codex.exe`,
  ])
})

test('Windows .cmd shims: npm node shim, pnpm NODE_PATH shim, direct exe shim, fallback batch spawn, unsafe chars, missing Node', async () => {
  const npmNodeShim = [
    '@ECHO off',
    'GOTO start',
    ':find_dp0',
    'SET dp0=%~dp0',
    'EXIT /b',
    ':start',
    'SETLOCAL',
    'CALL :find_dp0',
    'IF EXIST "%dp0%\\node.exe" (',
    '  SET "_prog=%dp0%\\node.exe"',
    ') ELSE (',
    '  SET "_prog=node"',
    '  SET PATHEXT=%PATHEXT:;.JS;=;%',
    ')',
    'endLocal & goto #_undefined_# 2>NUL || title %COMSPEC% & "%_prog%"  "%dp0%\\node_modules\\@openai\\codex\\bin\\codex.js" %*',
  ].join('\r\n')

  assert.deepStrictEqual(parseWindowsCmdShim(npmNodeShim), {
    kind: 'node',
    script: 'node_modules\\@openai\\codex\\bin\\codex.js',
  })

  // 1. npm node shim with node.exe on PATH
  const fsWithNode = makeVirtualFs({
    files: {
      'C:\\Users\\Lawyer\\AppData\\Roaming\\npm\\codex.cmd': npmNodeShim,
      'C:\\Users\\Lawyer\\AppData\\Roaming\\npm\\node_modules\\@openai\\codex\\bin\\codex.js': 'console.log("0.177.4")',
      'C:\\Program Files\\nodejs\\node.exe': Buffer.from([0x4d, 0x5a]),
    },
  })
  const nodeResolved = await resolvePlanExecutable('chatgpt-plan', {
    platform: 'win32',
    homePath: 'C:\\Users\\Lawyer',
    pathEnv: '"C:\\Program Files\\nodejs";C:\\Users\\Lawyer\\AppData\\Roaming\\npm',
    env: {
      PATH: '"C:\\Program Files\\nodejs";C:\\Users\\Lawyer\\AppData\\Roaming\\npm',
      APPDATA: 'C:\\Users\\Lawyer\\AppData\\Roaming',
      LOCALAPPDATA: 'C:\\Users\\Lawyer\\AppData\\Local',
    },
    fsOps: fsWithNode,
  })
  assert.deepStrictEqual(nodeResolved.command, [
    'C:\\Program Files\\nodejs\\node.exe',
    'C:\\Users\\Lawyer\\AppData\\Roaming\\npm\\node_modules\\@openai\\codex\\bin\\codex.js',
  ])
  assert.strictEqual(nodeResolved.isBatchWrapper, false)

  // 2. npm node shim WITHOUT node.exe anywhere -> broken (missing-node)
  const fsWithoutNode = makeVirtualFs({
    files: {
      'C:\\Users\\Lawyer\\AppData\\Roaming\\npm\\codex.cmd': npmNodeShim,
      'C:\\Users\\Lawyer\\AppData\\Roaming\\npm\\node_modules\\@openai\\codex\\bin\\codex.js': 'console.log("0.177.4")',
    },
  })
  const missingNodeProbe = await probePlanProgram('chatgpt-plan', {
    platform: 'win32',
    homePath: 'C:\\Users\\Lawyer',
    dataDir: 'C:\\Users\\Lawyer\\.aiworkdeck',
    pathEnv: 'C:\\Users\\Lawyer\\AppData\\Roaming\\npm',
    env: {
      PATH: 'C:\\Users\\Lawyer\\AppData\\Roaming\\npm',
      APPDATA: 'C:\\Users\\Lawyer\\AppData\\Roaming',
      LOCALAPPDATA: 'C:\\Users\\Lawyer\\AppData\\Local',
    },
    fsOps: fsWithoutNode,
  })
  assert.strictEqual(missingNodeProbe.program, 'broken')
  assert.deepStrictEqual(missingNodeProbe.command, [])

  // 3. pnpm node shim with NODE_PATH
  const pnpmShim = [
    '@SETLOCAL',
    '@IF NOT DEFINED NODE_PATH (',
    '@SET "NODE_PATH=C:\\pnpm\\node_modules"',
    ') ELSE (',
    '@SET "NODE_PATH=C:\\pnpm\\node_modules;%NODE_PATH%"',
    ')',
    '@IF EXIST "%~dp0\\node.exe" (',
    '  "%~dp0\\node.exe"  "%~dp0\\global\\claude.js" %*',
    ') ELSE (',
    '  @SETLOCAL',
    '  @SET PATHEXT=%PATHEXT:;.JS;=;%',
    '  node  "%~dp0\\global\\claude.js" %*',
    ')',
  ].join('\r\n')
  const fsPnpm = makeVirtualFs({
    files: {
      'C:\\pnpm\\claude.cmd': pnpmShim,
      'C:\\pnpm\\node.exe': Buffer.from([0x4d, 0x5a]),
      'C:\\pnpm\\global\\claude.js': 'console.log("2.1.355")',
    },
  })
  const pnpmResolved = await resolvePlanExecutable('claude-plan', {
    platform: 'win32',
    homePath: 'C:\\Users\\Lawyer',
    pathEnv: 'C:\\pnpm',
    env: { PATH: 'C:\\pnpm' },
    fsOps: fsPnpm,
  })
  assert.deepStrictEqual(pnpmResolved.command, ['C:\\pnpm\\node.exe', 'C:\\pnpm\\global\\claude.js'])
  assert.strictEqual(pnpmResolved.envPatch.NODE_PATH, 'C:\\pnpm\\node_modules')

  // 4. Direct exe shim
  const directShim = '@echo off\r\n"%~dp0\\bin\\codex.exe" %*\r\n'
  const fsDirect = makeVirtualFs({
    files: {
      'C:\\tools\\codex.cmd': directShim,
      'C:\\tools\\bin\\codex.exe': Buffer.from([0x4d, 0x5a]),
    },
  })
  const directResolved = await resolvePlanExecutable('chatgpt-plan', {
    platform: 'win32',
    homePath: 'C:\\Users\\Lawyer',
    pathEnv: 'C:\\tools',
    env: { PATH: 'C:\\tools' },
    fsOps: fsDirect,
  })
  assert.deepStrictEqual(directResolved.command, ['C:\\tools\\bin\\codex.exe'])

  // 5. Unrecognized hand-written .cmd falls back to windows-batch-spawn (cmd.exe /d /c @ <path>)
  const customShim = '@echo off\r\nrem custom wrapper\r\nC:\\custom\\run.exe %*\r\n'
  const fsFallback = makeVirtualFs({
    files: { 'C:\\My Tools\\中文目录\\codex.cmd': customShim },
  })
  const fallbackResolved = await resolvePlanExecutable('chatgpt-plan', {
    platform: 'win32',
    homePath: 'C:\\Users\\Lawyer',
    pathEnv: 'C:\\My Tools\\中文目录',
    env: { PATH: 'C:\\My Tools\\中文目录', SystemRoot: 'C:\\Windows' },
    fsOps: fsFallback,
  })
  assert.strictEqual(fallbackResolved.isBatchWrapper, true)
  assert.deepStrictEqual(fallbackResolved.command, [
    'C:\\Windows\\System32\\cmd.exe',
    '/d',
    '/c',
    '@',
    'C:\\My Tools\\中文目录\\codex.cmd',
  ])

  // 6. Hand-written .cmd in path containing cmd metacharacter (&) is rejected safely
  const fsUnsafe = makeVirtualFs({
    files: { 'C:\\A&B\\codex.cmd': customShim },
  })
  const unsafeProbe = await probePlanProgram('chatgpt-plan', {
    platform: 'win32',
    homePath: 'C:\\Users\\Lawyer',
    pathEnv: 'C:\\A&B',
    env: { PATH: 'C:\\A&B', SystemRoot: 'C:\\Windows' },
    fsOps: fsUnsafe,
  })
  assert.strictEqual(unsafeProbe.program, 'broken')
})

test('real spawn on every platform: spaces & Chinese paths, ok, outdated, broken, not installed', async (t) => {
  const root = makeTempDir(t, 'plan-probe-')
  const binDir = path.join(root, '我的 工具 目录')
  const dataDir = path.join(root, '数据 目录')
  const emptyHome = path.join(root, '空用户')
  fs.mkdirSync(emptyHome, { recursive: true })
  const probe = () => probeAllPlanPrograms({
    homePath: emptyHome, dataDir, pathEnv: binDir, systemDirs: [], codexAppDirs: [], env: { PATH: binDir },
  })
  const fakes = (codex, claude) => ({
    codex: writeFakeProgram(path.join(binDir, 'codex'), codex),
    claude: writeFakeProgram(path.join(binDir, 'claude'), claude),
  })

  const bins = fakes("console.log('codex-cli 0.177.4')", "console.log('2.1.355 (Claude Code)')")
  const ok = await probe()
  for (const [provider, name] of [['chatgpt-plan', 'codex'], ['claude-plan', 'claude']]) {
    assert.strictEqual(ok[provider].program, 'ok')
    // Windows 上认出 npm 的外壳后直接启动里面的脚本，不经过 cmd
    assert.deepStrictEqual(ok[provider].command, WINDOWS
      ? [path.join(binDir, 'node.exe'), path.join(binDir, 'lib', name)]
      : [bins[name]])
  }

  fakes("console.log('codex-cli 0.177.3')", "console.log('2.1.354 (Claude Code)')")
  const old = await probe()
  assert.deepStrictEqual([old['chatgpt-plan'].program, old['chatgpt-plan'].version], ['outdated', '0.177.3'])
  assert.deepStrictEqual([old['claude-plan'].program, old['claude-plan'].version], ['outdated', '2.1.354'])

  fakes('process.exit(127)', 'process.exit(1)')
  const broken = await probe()
  assert.strictEqual(broken['chatgpt-plan'].program, 'broken')
  assert.strictEqual(broken['claude-plan'].program, 'broken')

  fs.rmSync(bins.codex)
  fs.rmSync(bins.claude)
  const gone = await probe()
  assert.strictEqual(gone['chatgpt-plan'].program, 'not_installed')
  assert.strictEqual(gone['claude-plan'].program, 'not_installed')
})

test('real spawn tests: spaces & Chinese paths, outdated, ok, broken, missing Node on POSIX', { skip: WINDOWS && '假程序是带 #! 的脚本，只在类 Unix 系统上成立；两边都跑的见上一条' }, async (t) => {
  const root = makeTempDir(t, 'plan-probe-')
  const binDir = path.join(root, '我的 工具 目录')
  const dataDir = path.join(root, '数据 目录')
  const emptyHome = path.join(root, '空用户')
  fs.mkdirSync(emptyHome, { recursive: true })

  // 1. Valid fake codex & claude in directory with spaces and Chinese characters
  const codexBin = path.join(binDir, 'codex')
  const claudeBin = path.join(binDir, 'claude')
  writeExecutable(codexBin, '#!/bin/sh\necho "codex-cli 0.177.4"\n')
  writeExecutable(claudeBin, '#!/bin/sh\necho "2.1.355 (Claude Code)"\n')

  const all = await probeAllPlanPrograms({
    platform: process.platform,
    homePath: emptyHome,
    dataDir,
    pathEnv: binDir,
    systemDirs: [],
    env: { PATH: binDir, OPENAI_API_KEY: 'sk-should-not-leak', ANTHROPIC_API_KEY: 'sk-ant-should-not-leak' },
  })
  assert.strictEqual(all['chatgpt-plan'].program, 'ok')
  assert.strictEqual(all['chatgpt-plan'].version, '0.177.4')
  assert.strictEqual(all['chatgpt-plan'].minVersion, '0.177.4')
  assert.deepStrictEqual(all['chatgpt-plan'].command, [codexBin])
  assert.strictEqual(all['chatgpt-plan'].home, path.join(dataDir, 'ai-plans', 'codex'))

  assert.strictEqual(all['claude-plan'].program, 'ok')
  assert.strictEqual(all['claude-plan'].version, '2.1.355')
  assert.strictEqual(all['claude-plan'].minVersion, '2.1.355')
  assert.deepStrictEqual(all['claude-plan'].command, [claudeBin])
  assert.strictEqual(all['claude-plan'].home, path.join(dataDir, 'ai-plans', 'claude'))

  // 2. Outdated versions
  writeExecutable(codexBin, '#!/bin/sh\necho "codex-cli 0.177.3"\n')
  writeExecutable(claudeBin, '#!/bin/sh\necho "2.1.354 (Claude Code)"\n')
  const outdatedCodex = await probePlanProgram('chatgpt-plan', {
    homePath: emptyHome, dataDir, pathEnv: binDir, systemDirs: [], env: { PATH: binDir },
  })
  assert.strictEqual(outdatedCodex.program, 'outdated')
  assert.strictEqual(outdatedCodex.version, '0.177.3')

  const outdatedClaude = await probePlanProgram('claude-plan', {
    homePath: emptyHome, dataDir, pathEnv: binDir, systemDirs: [], env: { PATH: binDir },
  })
  assert.strictEqual(outdatedClaude.program, 'outdated')
  assert.strictEqual(outdatedClaude.version, '2.1.354')

  // 3. Broken binary (non-zero exit)
  writeExecutable(codexBin, '#!/bin/sh\necho "missing runtime" >&2\nexit 127\n')
  const brokenCodex = await probePlanProgram('chatgpt-plan', {
    homePath: emptyHome, dataDir, pathEnv: binDir, systemDirs: [], env: { PATH: binDir },
  })
  assert.strictEqual(brokenCodex.program, 'broken')
  assert.deepStrictEqual(brokenCodex.command, [])

  // 4. Node shebang script WITHOUT node anywhere -> broken
  writeExecutable(codexBin, '#!/usr/bin/env node\nconsole.log("codex-cli 0.177.4")\n')
  const noNodeRes = await probePlanProgram('chatgpt-plan', {
    homePath: emptyHome, dataDir, pathEnv: binDir, systemDirs: [], env: { PATH: binDir },
  })
  assert.strictEqual(noNodeRes.program, 'broken')

  // 5. Node shebang script WITH real node symlinked as sibling -> ok, resolves [node, script]
  fs.symlinkSync(process.execPath, path.join(binDir, 'node'))
  const withSiblingNode = await probePlanProgram('chatgpt-plan', {
    homePath: emptyHome, dataDir, pathEnv: binDir, systemDirs: [], env: { PATH: binDir },
  })
  assert.strictEqual(withSiblingNode.program, 'ok')
  assert.strictEqual(withSiblingNode.version, '0.177.4')
  assert.deepStrictEqual(withSiblingNode.command, [path.join(binDir, 'node'), codexBin])

  // 6. Not installed (no real machine dirs touched)
  const missing = await probePlanProgram('chatgpt-plan', {
    homePath: emptyHome, dataDir, pathEnv: '', systemDirs: [], codexAppDirs: [], env: {},
  })
  assert.strictEqual(missing.program, 'not_installed')
  assert.deepStrictEqual(missing.command, [])
})
