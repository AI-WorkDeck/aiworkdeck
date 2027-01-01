// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 造一个假的官方程序（codex / claude），供套餐账户的测试真启动。
// 类 Unix 系统写成带 #! 的脚本；Windows 不认 #!，写成 npm 在 Windows 上装出来的那种 .cmd 外壳加同目录的 node.exe。
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')

const SCRATCH_ROOT = path.join(os.tmpdir(), 'awd-own-ai-plan-tests')
const WINDOWS = process.platform === 'win32'

// npm 的 cmd-shim 写出来的外壳，一行不改，只换脚本路径
function npmShim(script) {
  return [
    '@ECHO off',
    'GOTO start',
    ':find_dp0',
    'SET dp0=%~dp0',
    'EXIT /b',
    ':start',
    'SETLOCAL',
    'CALL :find_dp0',
    '',
    'IF EXIST "%dp0%\\node.exe" (',
    '  SET "_prog=%dp0%\\node.exe"',
    ') ELSE (',
    '  SET "_prog=node"',
    '  SET PATHEXT=%PATHEXT:;.JS;=;%',
    ')',
    '',
    `endLocal & goto #_undefined_# 2>NUL || title %COMSPEC% & "%_prog%"  "%dp0%\\${script}" %*`,
    '',
  ].join('\r\n')
}

// 每个测试进程复制一份 node.exe，各处再硬链接到它：直接链接到正在跑测试的那个文件，Windows 上删不掉
let nodeCopy = null
function copiedNode() {
  if (nodeCopy) return nodeCopy
  const dir = path.join(SCRATCH_ROOT, `node-${process.pid}`)
  fs.mkdirSync(dir, { recursive: true })
  nodeCopy = path.join(dir, 'node.exe')
  fs.copyFileSync(process.execPath, nodeCopy)
  process.on('exit', () => {
    try { fs.rmSync(dir, { recursive: true, force: true }) } catch { /* 假程序留下的进程还占着，交给系统清临时目录 */ }
  })
  return nodeCopy
}

// 在 filePath 造一个假程序，返回产品会找到的那个路径（Windows 上多一个 .cmd）；删掉它就等于没装
function writeFakeProgram(filePath, js) {
  const dir = path.dirname(filePath)
  const name = path.basename(filePath)
  fs.mkdirSync(dir, { recursive: true })
  if (!WINDOWS) {
    fs.writeFileSync(filePath, `#!${process.execPath}\n${js}\n`, { mode: 0o755 })
    fs.chmodSync(filePath, 0o755)
    return filePath
  }
  fs.mkdirSync(path.join(dir, 'lib'), { recursive: true })
  fs.writeFileSync(path.join(dir, 'lib', name), `${js}\n`)
  const node = path.join(dir, 'node.exe')
  if (!fs.existsSync(node)) {
    try { fs.linkSync(copiedNode(), node) } catch { fs.copyFileSync(copiedNode(), node) }
  }
  fs.writeFileSync(`${filePath}.cmd`, npmShim(`lib\\${name}`))
  return `${filePath}.cmd`
}

// 假程序留下的子进程可能还占着目录；Windows 上这时删不掉，不算测试失败
function removeDir(dir) {
  try {
    fs.rmSync(dir, { recursive: true, force: true, maxRetries: 5, retryDelay: 100 })
  } catch (err) {
    if (!WINDOWS) throw err
  }
}

module.exports = { SCRATCH_ROOT, WINDOWS, npmShim, writeFakeProgram, removeDir }
