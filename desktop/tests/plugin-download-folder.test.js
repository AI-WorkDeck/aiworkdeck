// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 表格化审阅 film round 1 #14：插件导出（files.download）的另存为默认开在项目文件夹；
// 存完的「打开 / 在访达中显示」只认主进程亲眼看到 completed 的存盘路径。
const test = require('node:test')
const assert = require('node:assert')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')
const { EventEmitter } = require('node:events')

const dl = require('../main/export-download')

const SRC = fs.readFileSync(path.join(__dirname, '../main/main.js'), 'utf8')
const CODE = SRC.replace(/(^|\s)\/\*[\s\S]*?\*\//g, '$1').replace(/^\s*\/\/.*$/gm, '')
const PRELOAD = fs.readFileSync(path.join(__dirname, '../preload/preload.js'), 'utf8')

test('默认路径：项目目录只给文件名相同的那一次下载', () => {
  const folder = { dir: '/Users/lawyer/案件/并购尽调', filename: '审阅表.xlsx' }
  assert.strictEqual(dl.exportDefaultPath({ filename: '审阅表.xlsx', downloadFolder: folder }, path.posix),
    '/Users/lawyer/案件/并购尽调/审阅表.xlsx')
  assert.strictEqual(dl.exportDefaultPath({ filename: 'other.zip', downloadFolder: folder }, path.posix), 'other.zip')
  assert.strictEqual(dl.exportDefaultPath({ filename: '审阅表.xlsx', downloadFolder: { dir: 'relative', filename: '审阅表.xlsx' } }, path.posix), '审阅表.xlsx')
  assert.strictEqual(
    dl.exportDefaultPath({ filename: 'a.xlsx', downloadFolder: { dir: 'C:\\案件\\并购', filename: 'a.xlsx' } }, path.win32),
    'C:\\案件\\并购\\a.xlsx')
  // 复敏映射固定目录仍然优先
  assert.strictEqual(dl.exportDefaultPath({ filename: 'x.xlsx', recoveryPath: '/R/x.awd-recovery', downloadFolder: { dir: '/p', filename: 'x.xlsx' } }, path.posix),
    '/R/x.awd-recovery')
})

function fakeShell() {
  const calls = []
  return { calls, openPath: async (p) => { calls.push(['open', p]); return '' }, showItemInFolder: (p) => calls.push(['reveal', p]) }
}

test('打开 / 显示：只认 completed 回报记下的路径', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'awd-dl-'))
  const saved = path.join(dir, '审阅表.xlsx')
  const other = path.join(dir, 'other.xlsx')
  const script = path.join(dir, 'run.command')
  for (const f of [saved, other, script]) fs.writeFileSync(f, 'x')
  const shell = fakeShell()

  // 未经 completed 回报的路径一律拒绝
  assert.deepStrictEqual(await dl.actOnSavedDownload('open', other, { shell }), { ok: false, reason: 'unknown-path' })

  const item = new EventEmitter()
  item.getFilename = () => '审阅表.xlsx'
  item.getSavePath = () => saved
  dl.reportDownloadDone(item, { isDestroyed: () => false, send() {} })
  item.emit('done', {}, 'completed')

  // 取消的那次不记
  const cancelled = new EventEmitter()
  cancelled.getFilename = () => 'other.xlsx'
  cancelled.getSavePath = () => other
  dl.reportDownloadDone(cancelled, { isDestroyed: () => false, send() {} })
  cancelled.emit('done', {}, 'cancelled')

  assert.deepStrictEqual(await dl.actOnSavedDownload('open', saved, { shell }), { ok: true })
  assert.deepStrictEqual(await dl.actOnSavedDownload('reveal', saved, { shell }), { ok: true })
  assert.deepStrictEqual(await dl.actOnSavedDownload('open', other, { shell }), { ok: false, reason: 'unknown-path' })
  // 路径绕写（..）解析回同一文件照样认；别的目录不认
  assert.deepStrictEqual(await dl.actOnSavedDownload('reveal', path.join(dir, 'x', '..', '审阅表.xlsx'), { shell }), { ok: true })
  assert.deepStrictEqual(await dl.actOnSavedDownload('reveal', 'relative/审阅表.xlsx', { shell }), { ok: false, reason: 'unknown-path' })
  assert.deepStrictEqual(await dl.actOnSavedDownload('delete', saved, { shell }), { ok: false, reason: 'bad-action' })
  assert.deepStrictEqual(shell.calls, [['open', saved], ['reveal', saved], ['reveal', saved]])

  // 用户在对话框里改成可执行扩展名：只能「显示」，不替他执行
  dl.rememberSavedDownload(script)
  assert.deepStrictEqual(await dl.actOnSavedDownload('open', script, { shell }), { ok: false, reason: 'not-openable' })
  // 存完又被删掉
  fs.rmSync(saved)
  assert.deepStrictEqual(await dl.actOnSavedDownload('open', saved, { shell }), { ok: false, reason: 'not-found' })
  fs.rmSync(dir, { recursive: true, force: true })
})

test('接线：will-download 一次性消费项目目录槽位；IPC 与 preload 已接', () => {
  const handler = CODE.match(/session\.on\('will-download'[\s\S]*?\n {2}\}\)/)
  assert.ok(handler)
  assert.match(handler[0], /const downloadFolder = nextDownloadFolder\s*\n\s*nextDownloadFolder = null/)
  assert.match(CODE, /ipcMain\.handle\('fs:setNextDownloadFolder'[\s\S]*?statSync\(dirPath\)\.isDirectory\(\)/)
  assert.match(CODE, /ipcMain\.handle\('fs:actOnSavedDownload'[\s\S]*?actOnSavedDownload\(action, filePath, \{ shell \}\)/)
  assert.match(PRELOAD, /setNextDownloadFolder: \(dirPath, filename\) => ipcRenderer\.invoke\('fs:setNextDownloadFolder', \{ dirPath, filename \}\)/)
  assert.match(PRELOAD, /actOnSavedDownload: \(action, path\) => ipcRenderer\.invoke\('fs:actOnSavedDownload', \{ action, path \}\)/)
})
