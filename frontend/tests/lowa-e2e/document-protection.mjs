#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 真引擎回归（dev-board#2430）：Word 文档的「限制编辑」（documentProtection）存盘后与原文件逐字节相同。
// 引擎导出会去掉「只允许修订」的保护，其余的把 hash、salt 写空、丢掉新式密码参数——Word 里原密码失效、
// 「只读」再也解不开。五种强制保护（只读、只读带密码、批注、修订、窗体）各一份，再加一份没有保护的：
// 打开 → 打一个字 → 导出（即自动保存上传的字节）→ 重开 → 再导出，两次存出的元素都要等于原文件的（没有就不写）。
//
// Run:  npm run test:lowa-document-protection   (from frontend/)
import assert from 'node:assert/strict'
import crypto from 'node:crypto'
import JSZip from 'jszip'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'

const W = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
const CT = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/><Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/><Override PartName="/word/settings.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.settings+xml"/></Types>'
const RELS = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>'
const DRELS = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/><Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/settings" Target="settings.xml"/></Relationships>'
const STYLES = `<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:styles xmlns:w="${W}"><w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:ascii="Calibri" w:hAnsi="Calibri" w:eastAsia="SimSun"/><w:sz w:val="22"/></w:rPr></w:rPrDefault><w:pPrDefault><w:pPr><w:spacing w:after="160" w:line="259" w:lineRule="auto"/></w:pPr></w:pPrDefault></w:docDefaults><w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/></w:style></w:styles>`
const FORM = '<w:p><w:r><w:t xml:space="preserve">Name: </w:t></w:r><w:r><w:fldChar w:fldCharType="begin"><w:ffData><w:name w:val="Text1"/><w:enabled/><w:calcOnExit w:val="0"/><w:textInput/></w:ffData></w:fldChar></w:r><w:r><w:instrText xml:space="preserve"> FORMTEXT </w:instrText></w:r><w:r><w:fldChar w:fldCharType="separate"/></w:r><w:r><w:t>     </w:t></w:r><w:r><w:fldChar w:fldCharType="end"/></w:r></w:p>'

// ECMA-376 密码哈希：SHA-512(salt + UTF-16LE 密码)，再迭代 spinCount 次 SHA-512(上一轮 + 4 字节小端序号)
function passwordAttrs(password) {
  const salt = crypto.randomBytes(16)
  let h = crypto.createHash('sha512').update(Buffer.concat([salt, Buffer.from(password, 'utf16le')])).digest()
  for (let i = 0; i < 100000; i++) { const n = Buffer.alloc(4); n.writeUInt32LE(i); h = crypto.createHash('sha512').update(Buffer.concat([h, n])).digest() }
  return `w:algorithmName="SHA-512" w:hashValue="${h.toString('base64')}" w:saltValue="${salt.toString('base64')}" w:spinCount="100000"`
}

const CUSTOM = (props) => '<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Properties xmlns="http://schemas.openxmlformats.org/officeDocument/2006/custom-properties" xmlns:vt="http://schemas.openxmlformats.org/officeDocument/2006/docPropsVTypes">'
  + props.map(([pid, name, v]) => `<property fmtid="{D5CDD505-2E9C-101B-9397-08002B2CF9AE}" pid="${pid}" name="${name}">${v}</property>`).join('') + '</Properties>'
async function docx(protection, extra = '', custom = null) {
  const paras = Array.from({ length: 6 }, (_, i) => `<w:p><w:r><w:t xml:space="preserve">Clause ${i + 1}. The Buyer shall inspect the goods. 第${i + 1}条 甲方应在收到货物后七日内完成验收。</w:t></w:r></w:p>`).join('')
  const zip = new JSZip()
  zip.file('[Content_Types].xml', custom ? CT.replace('</Types>', '<Override PartName="/docProps/custom.xml" ContentType="application/vnd.openxmlformats-officedocument.custom-properties+xml"/></Types>') : CT)
  zip.file('_rels/.rels', custom ? RELS.replace('</Relationships>', '<Relationship Id="rId9" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/custom-properties" Target="docProps/custom.xml"/></Relationships>') : RELS)
  zip.file('word/_rels/document.xml.rels', DRELS)
  if (custom) zip.file('docProps/custom.xml', custom)
  zip.file('word/document.xml', `<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document xmlns:w="${W}"><w:body>${extra}${paras}<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="720" w:footer="720" w:gutter="0"/></w:sectPr></w:body></w:document>`)
  zip.file('word/styles.xml', STYLES)
  zip.file('word/settings.xml', `<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:settings xmlns:w="${W}">${protection}<w:defaultTabStop w:val="720"/><w:compat><w:compatSetting w:name="compatibilityMode" w:uri="http://schemas.microsoft.com/office/word" w:val="15"/></w:compat></w:settings>`)
  return zip.generateAsync({ type: 'nodebuffer', compression: 'DEFLATE' })
}

const CASES = [
  ['只读', '<w:documentProtection w:edit="readOnly" w:enforcement="1"/>'],
  ['只读带密码', `<w:documentProtection w:edit="readOnly" w:enforcement="1" ${passwordAttrs('awd-test')}/>`],
  ['只允许批注', '<w:documentProtection w:edit="comments" w:enforcement="1"/>'],
  ['只允许修订', '<w:documentProtection w:edit="trackedChanges" w:enforcement="1"/>'],
  ['只允许填写窗体', '<w:documentProtection w:edit="forms" w:enforcement="1"/>', FORM],
  ['没有保护', ''],
  // 原文件有自己的自定义属性：引擎加的 _MarkAsFinal 只删这一条，别的属性和 pid 顺序不动
  ['只读、原有自定义属性', '<w:documentProtection w:edit="readOnly" w:enforcement="1"/>', '', CUSTOM([[2, 'Client', '<vt:lpwstr>甲方</vt:lpwstr>'], [3, 'MatterNo', '<vt:lpwstr>2026-17</vt:lpwstr>']])],
  // 原文件本来就标记为最终版本：保留
  ['原文件已标记为最终版本', '', '', CUSTOM([[2, '_MarkAsFinal', '<vt:bool>true</vt:bool>']])],
]

preflight()
const server = await startServer({})
const browser = await launchBrowser(await loadPuppeteer())
let failures = 0
const check = (label, ok, detail) => { console.log((ok ? 'PASS  ' : 'FAIL  ') + label + '  — ' + JSON.stringify(detail)); if (!ok) failures++ }
// 存出的自定义属性（pid:name 按出现顺序）；没有 custom.xml 部件为 null，且关系与类型里也不该留着它
const customProps = async (bytes) => {
  const z = await JSZip.loadAsync(Uint8Array.from(bytes))
  const xml = await z.file('docProps/custom.xml')?.async('string')
  const rels = await z.file('_rels/.rels').async('string'), ct = await z.file('[Content_Types].xml').async('string')
  if (xml == null) return /docProps\/custom\.xml/.test(rels + ct) ? ['dangling custom.xml reference'] : null
  return Array.from(xml.matchAll(/<property [^>]*pid="(\d+)" name="([^"]+)"/g), m => m[1] + ':' + m[2])
}
const element = async (bytes) => {
  const st = await (await JSZip.loadAsync(Uint8Array.from(bytes))).file('word/settings.xml')?.async('string')
  return /<w:documentProtection(?:\s[^>]*)?\/>/.exec(st || '')?.[0] || ''
}
try {
  const page = await openEditor(browser, { clipboard: false, query: 'uilang=zh-CN' })
  const ok = async (a, p = {}) => { const r = await page.evaluate((a2, p2) => window.__loExecutor.executeCommand(a2, p2), a, p); assert.equal(r?.success, true, a + ': ' + JSON.stringify(r)); return r }
  const exportDocx = () => page.evaluate(async () => Array.from((await window.__loExecutor.executeCommand('export_document', { name: 'a.docx' })).bytes))
  for (const [name, protection, extra, custom] of CASES) {
    const bytes = await docx(protection, extra, custom)
    await ok('load_document', { name: 'a.docx', bytes: Array.from(bytes), authorName: '测试用户' })
    await ok('insert_at_cursor', { text: 'Q' })
    const first = await exportDocx()
    check(name + '：第一次存盘的文档保护与原文件逐字节相同', (await element(first)) === protection, { saved: await element(first), original: protection })
    const cp = await customProps(first)
    const wantProps = custom ? Array.from(custom.matchAll(/<property [^>]*pid="(\d+)" name="([^"]+)"/g), m => m[1] + ':' + m[2]) : null
    check(name + '：自定义属性与原文件一致（不多出「标记为最终版本」）', JSON.stringify(cp) === JSON.stringify(wantProps), { saved: cp, original: wantProps })
    await ok('load_document', { name: 'a.docx', bytes: first, authorName: '测试用户' })
    await ok('insert_at_cursor', { text: 'R' })
    const second = await exportDocx()
    check(name + '：重开再存仍相同', (await element(second)) === protection, { saved: await element(second) })
  }
  await page.close()
} finally { await browser.close(); server.close() }
console.log(failures ? `\n${failures} FAILED` : '\nALL PASS')
process.exit(failures ? 1 : 0)
