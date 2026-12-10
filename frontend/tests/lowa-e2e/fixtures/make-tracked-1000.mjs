#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2166 acceptance fixture (QA rows R1-R3): a ~50-page contract with 1,000 tracked changes
// (500 insertions + 500 deletions, two authors) and 20 comments. Synthetic text only.
// Usage: node tests/lowa-e2e/fixtures/make-tracked-1000.mjs  ->  tests/lowa-e2e/fixtures/tracked-1000.docx
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import JSZip from 'jszip'

const here = path.dirname(fileURLToPath(import.meta.url))
const PARAS = 1500, PAIRS = 500, COMMENTS = 20
const W = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"'
const run = s => `<w:r><w:t xml:space="preserve">${s}</w:t></w:r>`
const DATE = '2026-09-10T08:00:00Z'

let id = 1, body = '', comments = ''
const pairEvery = Math.floor(PARAS / PAIRS), commentEvery = Math.floor(PARAS / COMMENTS)
for (let i = 0; i < PARAS; i++) {
  const text = `第 ${i + 1} 条：双方应按照本合同约定的期限和方式履行各自义务；任何一方违约的，应向守约方承担违约责任并赔偿由此造成的损失。`
  let p = run(text)
  if (i % pairEvery === 0 && i / pairEvery < PAIRS) {
    const author = (i / pairEvery) % 2 ? '对方律师' : '我方律师'
    p += `<w:ins w:id="${id++}" w:author="${author}" w:date="${DATE}">${run('（补充约定第' + (i + 1) + '项）')}</w:ins>`
    p += `<w:del w:id="${id++}" w:author="${author}" w:date="${DATE}"><w:r><w:delText>原第${i + 1}项约定删除。</w:delText></w:r></w:del>`
  }
  if (i % commentEvery === 1 && Math.floor(i / commentEvery) < COMMENTS) {
    const c = Math.floor(i / commentEvery)
    p = `<w:commentRangeStart w:id="${c}"/>${p}<w:commentRangeEnd w:id="${c}"/><w:r><w:commentReference w:id="${c}"/></w:r>`
    comments += `<w:comment w:id="${c}" w:author="审阅人" w:date="${DATE}" w:initials="SY"><w:p>${run('请核对第 ' + (i + 1) + ' 条的履行期限。')}</w:p></w:comment>`
  }
  body += `<w:p>${p}</w:p>`
}

const zip = new JSZip()
zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/><Override PartName="/word/comments.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.comments+xml"/></Types>')
zip.file('_rels/.rels', '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>')
zip.file('word/_rels/document.xml.rels', '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/comments" Target="comments.xml"/></Relationships>')
zip.file('word/comments.xml', `<w:comments ${W}>${comments}</w:comments>`)
zip.file('word/document.xml', `<w:document ${W}><w:body>${body}<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr></w:body></w:document>`)
const out = path.join(here, 'tracked-1000.docx')
fs.writeFileSync(out, await zip.generateAsync({ type: 'uint8array', compression: 'DEFLATE' }))
console.log(out, `${PARAS} paragraphs, ${id - 1} tracked changes, ${COMMENTS} comments`)
