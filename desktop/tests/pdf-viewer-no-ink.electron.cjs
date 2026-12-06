// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#1969 真 Electron 核对：按 main/chromium-features.js 的启动开关打开一份合成 PDF，
// 内置查看器工具栏上不能有批注（墨迹）按钮。Chromium 升级改了特性名时这里先红——
// 否则开关静默失效，「画了不保存」又回来。对照：PROBE_CONTROL=1 不应用开关，应能看到按钮。
// 只用合成内容与临时 profile；窗口不显示。
const { app, BrowserWindow } = require('electron')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')

const control = process.env.PROBE_CONTROL === '1'
if (!control) require('../main/chromium-features').applyChromiumSwitches(app)
const root = fs.mkdtempSync(path.join(process.env.RUNNER_TEMP || os.tmpdir(), 'awd-pdf-no-ink-'))
app.setPath('userData', path.join(root, 'userData'))

// 最小合法 PDF：一页，一行文字
function syntheticPdf() {
  const objs = [
    '<< /Type /Catalog /Pages 2 0 R >>',
    '<< /Type /Pages /Kids [3 0 R] /Count 1 >>',
    '<< /Type /Page /Parent 2 0 R /MediaBox [0 0 300 200] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>',
    null,
    '<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>',
  ]
  const stream = 'BT /F1 18 Tf 40 100 Td (Synthetic 1969) Tj ET'
  objs[3] = '<< /Length ' + stream.length + ' >>\nstream\n' + stream + '\nendstream'
  let out = '%PDF-1.4\n'
  const offsets = []
  objs.forEach((o, i) => { offsets.push(out.length); out += (i + 1) + ' 0 obj\n' + o + '\nendobj\n' })
  const xref = out.length
  out += 'xref\n0 ' + (objs.length + 1) + '\n0000000000 65535 f \n' + offsets.map((n) => String(n).padStart(10, '0') + ' 00000 n \n').join('')
  out += 'trailer\n<< /Size ' + (objs.length + 1) + ' /Root 1 0 R >>\nstartxref\n' + xref + '\n%%EOF\n'
  return out
}

const deadline = setTimeout(() => { console.error('pdf-viewer-no-ink: timed out'); app.exit(1) }, 60000)
app.whenReady().then(async () => {
  const pdf = path.join(root, 'synthetic.pdf')
  fs.writeFileSync(pdf, syntheticPdf())
  const w = new BrowserWindow({ show: false, width: 1000, height: 800, webPreferences: { plugins: true } })
  await w.loadFile(pdf)
  let ids = null
  for (let i = 0; i < 40 && !ids; i++) {
    await new Promise((r) => setTimeout(r, 500))
    for (const f of w.webContents.mainFrame.framesInSubtree) {
      if (!String(f.url).startsWith('chrome-extension://')) continue
      try {
        const r = await f.executeJavaScript(`(() => {
          const v = document.querySelector('pdf-viewer'); const tb = v && v.shadowRoot && v.shadowRoot.querySelector('viewer-toolbar');
          if (!tb || !tb.shadowRoot || !tb.shadowRoot.querySelector('#print')) return null;
          return [...tb.shadowRoot.querySelectorAll('[id]')].map(e => e.id)
        })()`)
        if (r) { ids = r; break }
      } catch (e) { /* 查看器还在装载 */ }
    }
  }
  clearTimeout(deadline)
  if (!ids) { console.error('pdf-viewer-no-ink: PDF viewer toolbar not found'); return app.exit(1) }
  const hasInk = ids.includes('annotate')
  console.log(JSON.stringify({ control, hasInk, toolbar: ids }))
  app.exit(hasInk === control ? 0 : 1)
})
