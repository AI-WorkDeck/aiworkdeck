// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 截图用的虚构数据。给了设计参考的 data.json（phase2/ui-options/src/data.json，由虚构夹具生成）就照它转换，
// 否则就地生成一份小的。输出：files、cols、answer(fileId, col)、text(fileId)、failures、partial、rv（律师层种子）。

const FAIL = { scan: 'no_text_layer', empty: 'empty', corrupt: 'corrupt' }

/** 设计参考的 data.json（{A:{cols, rows}}）→ 假宿主的输入 */
export function fromReference(data, lang) {
  const D = data.A
  const zh = lang === 'zh'
  const cols = D.cols.map((c) => ({ id: c.id, title: zh ? c.zh : c.en, prompt: zh ? c.qzh : c.qen, type: c.type }))
  const files = []; const texts = {}; const byId = {}; const failures = {}; const partial = {}
  D.rows.forEach((r, i) => {
    const id = String(2000 + i)
    const path = (r.folder ? r.folder + '/' : '') + r.file
    files.push({ id, path, name: r.file })
    byId[id] = r
    if (FAIL[r.fileState]) failures[id] = FAIL[r.fileState]
    if (r.fileState === 'partial') partial[id] = (r.readPct || 62) / 100
    const parts = []
    Object.values(r.cells).forEach((cell) => (cell.src || []).forEach((s) => parts.push((s.before || '').replace(/^…/, ''), s.para || '', s.after || '')))
    texts[id] = parts.join('\n')
  })
  const pick = (v) => (v && typeof v === 'object' ? (zh ? v.zh : v.en) || v.zh : v)
  function answer(fileId, col) {
    const r = byId[fileId]; const cell = r.cells[col.id] || { short: 'none', src: [] }
    const type = col.type
    const quotes = []; const old = []
    ;(cell.src || []).forEach((s) => {
      const q = (s.quotes && s.quotes[0]) || s.para
      const loc = { type: /\.pdf$/i.test(r.file) ? 'pdf' : 'docx', quote: q.slice(0, 120), occurrence: 1 }
      ;(s.struck ? old : quotes).push({ text: q, locator: loc, window: 1 })
    })
    const why = pick(cell.why) || ''
    if (cell.state === 'partial') return { basis: 'silent', verified: true, value: { type }, quotes: [] }
    if (cell.short === 'none') return { basis: 'silent', verified: true, value: { type, reason: why }, quotes: [] }
    const out = { basis: 'clause', verified: true, quotes, value: { type, reason: why } }
    if (old.length) out.conflict = { kind: 'amended', note: '', quotes: old }
    if (type === 'yesno') {
      if (cell.short === 'check') { out.value.bool = undefined; out.conflict = { kind: 'inconsistent', note: why, quotes: [] } } else out.value.bool = cell.short === 'yes'
    } else if (cell.short === 'check') {
      out.value.text = pick(cell.v) || ''
      out.conflict = { kind: cell.flag === 'mismatch' ? 'words_vs_figures' : 'inconsistent', note: why, quotes: [] }
    } else {
      out.value.text = pick(cell.v) || ''
      if (type === 'date') out.value.date = out.value.text
    }
    return out
  }
  return { cols, files, answer, text: (id) => texts[id] || '', failures, partial, tableName: zh ? '重大合同审阅' : 'Material contracts', focus: files.find((f) => f.name.includes('CJ-CG-2020-004'))?.id }
}

/** 没有参考数据时：40 份虚构合同、6 列，覆盖各种状态 */
export function synthetic(lang) {
  const zh = lang === 'zh'
  const cols = [
    { id: 'coc', type: 'yesno', title: zh ? '控制权变更' : 'Change of control', prompt: zh ? '我方控制权变更时，对方能否解除合同，或须经对方同意？' : 'If control of our side changes, can the other side terminate?' },
    { id: 'asg', type: 'yesno', title: zh ? '转让需同意' : 'Assignment consent', prompt: zh ? '转让本合同权利义务是否需要对方同意？' : 'Does assignment need consent?' },
    { id: 'term', type: 'date', title: zh ? '到期日' : 'Expiry', prompt: zh ? '合同在哪天到期？' : 'When does the contract expire?' },
    { id: 'amt', type: 'amount', title: zh ? '合同金额' : 'Contract value', prompt: zh ? '合同总金额是多少？' : 'What is the contract value?' },
    { id: 'law', type: 'text', title: zh ? '适用法律' : 'Governing law', prompt: zh ? '合同约定适用哪一法域的法律？' : 'Which law governs?' },
    { id: 'forum', type: 'text', title: zh ? '争议解决' : 'Disputes', prompt: zh ? '争议由哪个法院或仲裁机构解决？' : 'Which court or arbitral body?' }
  ]
  const parties = ['宁川特种树脂', '沁源硅材料', '临港万嘉包装', '苏南锦程化工', '鹤岭矿产品贸易', '汉江晟源商贸']
  const files = []; const texts = {}; const failures = {}; const partial = {}
  for (let i = 0; i < 40; i++) {
    const id = String(3000 + i)
    const name = 'CJ-CG-' + (2019 + (i % 6)) + '-' + String(i + 1).padStart(3, '0') + (zh ? ' 采购合同（' + parties[i % 6] + '）' : ' Supply Agreement (' + parties[i % 6] + ')') + (i % 5 === 1 ? '.pdf' : '.docx')
    files.push({ id, path: '05-重大合同/5.1-采购合同/' + name, name })
    texts[id] = '第九条 控制权变更\n乙方控股股东或实际控制人发生变更的，甲方有权在九十日内书面通知解除本合同。\n第十二条 本合同适用中华人民共和国法律。\n第十三条 争议提交上海国际仲裁中心仲裁。\n本合同金额为人民币壹佰万元整（¥1,000,000）。'
    if (i === 7) failures[id] = 'no_text_layer'
    if (i === 15) failures[id] = 'empty'
    if (i === 9) partial[id] = 0.62
  }
  function answer(fileId, col) {
    const i = Number(fileId) - 3000
    const q = (s) => [{ text: s, locator: { type: 'docx', quote: s, occurrence: 1 }, window: 1 }]
    if (col.id === 'coc') return i % 3 === 0 ? { basis: 'silent', verified: true, value: { type: 'yesno', reason: zh ? '全文已读，没有控制权条款' : 'Read in full; no change-of-control clause' }, quotes: [] }
      : { basis: 'clause', verified: true, value: { type: 'yesno', bool: true, reason: zh ? '实际控制人变更，甲方可在 90 日内解除' : 'Buyer may terminate within 90 days' }, quotes: q('乙方控股股东或实际控制人发生变更的，甲方有权在九十日内书面通知解除本合同。') }
    if (col.id === 'asg') return { basis: 'clause', verified: i % 11 !== 4, value: { type: 'yesno', bool: i % 4 !== 0, reason: zh ? '任何一方转让须对方书面同意' : 'Either side needs written consent' }, quotes: [] }
    if (col.id === 'term') return { basis: 'clause', verified: true, value: { type: 'date', date: (2022 + (i % 5)) + '-12-31', text: (2022 + (i % 5)) + '-12-31', reason: zh ? '自签署日起 36 个月' : '36 months from signing' }, quotes: [] }
    if (col.id === 'amt') return i % 8 === 3 ? { basis: 'clause', verified: true, value: { type: 'amount', text: zh ? '大写 人民币壹佰万元，小写 ¥1,100,000' : 'words CNY 1,000,000, figures CNY 1,100,000' }, conflict: { kind: 'words_vs_figures', note: '', quotes: [] }, quotes: [] }
      : { basis: 'clause', verified: true, value: { type: 'amount', amount: { value: String(1000000 + i * 25000), currency: 'CNY' }, reason: zh ? '合同总价' : 'Total price' }, quotes: q('本合同金额为人民币壹佰万元整（¥1,000,000）。') }
    if (col.id === 'law') return i % 4 === 1 ? { basis: 'silent', verified: true, value: { type: 'text', reason: zh ? '全文已读，没有适用法律条款' : 'Read in full; no governing-law clause' }, quotes: [] }
      : { basis: 'clause', verified: true, value: { type: 'text', text: zh ? '中华人民共和国法律' : 'PRC law', reason: zh ? '第十二条' : 'Clause 12' }, quotes: q('本合同适用中华人民共和国法律。') }
    return { basis: 'clause', verified: true, value: { type: 'text', text: zh ? '上海国际仲裁中心' : 'Shanghai International Arbitration Center', reason: zh ? '仲裁' : 'Arbitration' }, quotes: q('争议提交上海国际仲裁中心仲裁。') }
  }
  return { cols, files, answer, text: (id) => texts[id] || '', failures, partial, tableName: zh ? '重大合同审阅' : 'Material contracts', focus: '3000' }
}
