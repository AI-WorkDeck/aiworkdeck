// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Local typography under character-level tracked changes (dev-board#1957).
//
// The ja-JP / de-DE / fr-FR review corpus (fixtures/contracts/gen-multilingual-contracts.py)
// is edited on the real engine with modify_paragraph, the same character-level
// diff (applyMinimalRedline) the AI's doc_modify_paragraph / doc_replace_at_anchor
// use. Each edit sits right next to the characters a careless engine or diff
// would break: Japanese 、。「」 with no inter-word spaces, German „…“, ß,
// umlauts and 1.000,50 €, French « » with NBSP inside, NBSP before : and €,
// narrow NBSP (U+202F) before ; ! ? and as the thousands separator.
//
// Asserted, byte for byte (NBSP and U+202F included):
// - the paragraph text right after each edit;
// - the exported file's accept-all text = original with the edits, reject-all = original;
// - no new deletion strikes unchanged punctuation or spacing (protect);
// - a changed figure is struck whole, group separators included (wholeFigures);
// - the engine's own Accept All / Reject All on the re-opened export give the same text.
import fs from 'node:fs'
import path from 'node:path'
import { docxRevisionStructure } from './_revision-structure.mjs'

const NBSP = '\u00a0', NNBSP = '\u202f'
const AUTHOR = '陆知微' // synthetic reviewer

export const TYPOGRAPHY_CASES = [
  {
    name: 'ja-JP 売買基本契約書', file: 'ml-ja-JP-sales.docx',
    protect: /[「」（）]/,
    wholeFigures: ['120'],
    edits: [
      { paragraph: 1, from: '（以下「本製品」という。）', to: '（以下「対象製品」という。）' },
      { paragraph: 4, from: '120日以内に、', to: '60日以内に、' },
      { paragraph: 4, from: '支払う。', to: '支払う。ただし、振込手数料は買主の負担とする。' },
      { paragraph: 5, from: '（瑕疵担保責任）', to: '（契約不適合責任）' },
      { paragraph: 5, from: '発見した隠れた瑕疵について、', to: '発見した契約の内容に適合しない点について、' },
    ],
  },
  {
    name: 'de-DE Liefervertrag', file: 'ml-de-DE-liefervertrag.docx',
    protect: new RegExp(`[„“€${NBSP}]`),
    wholeFigures: ['1.000,50'],
    edits: [
      { paragraph: 2, from: '(„Vertragsprodukte“)', to: '(„Vertragswaren“)' },
      { paragraph: 3, from: `1.000,50${NBSP}€`, to: `1.250,75${NBSP}€` },
      { paragraph: 5, from: 'sechs Monate', to: 'zwölf Monate' },
      { paragraph: 6, from: 'auch bei Vorsatz', to: 'außer bei Vorsatz' },
      { paragraph: 7, from: `von 1${NBSP}% des Auftragswerts je Kalendertag.`, to: `von 0,2${NBSP}% des Auftragswerts je Kalendertag, höchstens jedoch 5${NBSP}% des Auftragswerts.` },
    ],
  },
  {
    name: 'fr-FR Contrat de fourniture', file: 'ml-fr-FR-fourniture.docx',
    protect: new RegExp(`[«»€${NBSP}${NNBSP}]`),
    wholeFigures: [`1${NNBSP}000,50`], // U+202F is a group separator inside the figure
    edits: [
      { paragraph: 2, from: `«${NBSP}Produits${NBSP}»`, to: `«${NBSP}Marchandises${NBSP}»` },
      { paragraph: 3, from: `1${NNBSP}000,50${NBSP}€ HT${NNBSP};`, to: `1${NNBSP}250,75${NBSP}€ HT${NNBSP};` },
      { paragraph: 4, from: 'quatre-vingt-dix jours à compter de leur réception', to: 'soixante jours à compter de la date d’émission de la facture' },
      { paragraph: 6, from: 'à tout moment, sans préavis.', to: 'à tout moment, moyennant un préavis écrit de trois mois.' },
      { paragraph: 6, from: `Attention${NNBSP}! Durée`, to: `Attention${NNBSP}! Durée minimale` },
    ],
  },
]

const show = (s) => JSON.stringify(s).replace(/\u00a0/g, '<NBSP>').replace(/\u202f/g, '<NNBSP>')

/**
 * @param {(action: string, params?: object) => Promise<any>} exec  window.__loExecutor.executeCommand
 * @param {() => Promise<Uint8Array>} exportDocx
 * @returns {Promise<{problems: string[], summary: string}>}
 */
export async function runTypographyCase(c, fixturesDir, exec, exportDocx) {
  const problems = []
  const bytes = fs.readFileSync(path.join(fixturesDir, c.file))
  const before = await docxRevisionStructure(bytes)
  const original = before.accepted.split('\n')
  if (before.records.length) problems.push('fixture must start without revisions')
  const expected = original.slice()
  for (const e of c.edits) {
    if (!expected[e.paragraph].includes(e.from)) throw new Error(`${c.name}: paragraph ${e.paragraph} lacks ${show(e.from)}`)
    expected[e.paragraph] = expected[e.paragraph].replace(e.from, e.to)
  }

  const loaded = await exec('load_document', { name: 'typography.docx', bytes: Array.from(bytes) })
  if (!loaded.success) return { problems: ['load failed ' + JSON.stringify(loaded)], summary: '' }
  await exec('load_document', { authorName: AUTHOR })
  await exec('set_track_changes', { on: true })
  // One modify_paragraph per paragraph: with track changes on, a paragraph read
  // back still contains its struck (deleted) text, so a second edit would diff against that.
  for (const i of [...new Set(c.edits.map((e) => e.paragraph))]) {
    const got = await exec('get_paragraph', { index: i })
    if (got.text !== original[i]) { problems.push(`paragraph ${i} before edit: ${show(got.text)} != ${show(original[i])}`); continue }
    const r = await exec('modify_paragraph', { index: i, newText: expected[i] })
    if (!r.success) problems.push(`modify_paragraph ${i} failed: ${JSON.stringify(r)}`)
  }

  const out = await exportDocx()
  const after = await docxRevisionStructure(out)
  if (after.accepted !== expected.join('\n')) problems.push(diffLine('accept-all text', after.accepted, expected.join('\n')))
  if (after.rejected !== original.join('\n')) problems.push(diffLine('reject-all text', after.rejected, original.join('\n')))
  const fresh = after.records
  if (!fresh.length) problems.push('no tracked changes were recorded')
  for (const r of fresh) {
    if (!['ins', 'del'].includes(r.kind) || r.author !== AUTHOR) problems.push(`unexpected revision ${r.kind} by ${r.author} ${show(r.text)}`)
    // No edit deletes any of these characters, so a deletion holding one struck unchanged punctuation.
    if (r.kind === 'del' && c.protect.test(r.text) && !(c.wholeFigures || []).includes(r.text)) problems.push(`del ${show(r.text)} strikes unchanged punctuation or spacing`)
  }
  // Q23: a changed figure is struck as one token (1 000,50 -> 1 250,75, not 1 + 000,50 -> 250,75).
  for (const f of c.wholeFigures || []) {
    if (!fresh.some((r) => r.kind === 'del' && r.text === f)) problems.push(`figure ${show(f)} is not struck as one token`)
  }
  const edited = new Set(c.edits.map((e) => e.paragraph))
  for (const r of fresh) if (!edited.has(r.para)) problems.push(`revision in untouched paragraph ${r.para}: ${show(r.text)}`)

  // The engine's own Accept All / Reject All on the re-opened export.
  for (const [action, want] of [['accept', expected], ['reject', original]]) {
    await exec('load_document', { name: 'typography.docx', bytes: Array.from(out) })
    const res = await exec('resolve_all_revisions', { action })
    if (!res.success || res.remaining !== 0) problems.push(`engine ${action} all: ${JSON.stringify(res)}`)
    for (let i = 0; i < want.length; i++) {
      const got = await exec('get_paragraph', { index: i })
      if (got.text !== want[i]) problems.push(diffLine(`engine ${action} all, paragraph ${i}`, got.text ?? '', want[i]))
    }
  }
  const dels = fresh.filter((r) => r.kind === 'del').map((r) => r.text)
  const inss = fresh.filter((r) => r.kind === 'ins').map((r) => r.text)
  return { problems, summary: `${c.edits.length} edits -> ${fresh.length} revisions; del ${show(dels)} ins ${show(inss)}` }
}

function diffLine(what, got, want) {
  let i = 0
  while (i < got.length && i < want.length && got[i] === want[i]) i++
  return `${what} differs at char ${i}: got ${show(got.slice(Math.max(0, i - 12), i + 20))}, want ${show(want.slice(Math.max(0, i - 12), i + 20))}`
}
