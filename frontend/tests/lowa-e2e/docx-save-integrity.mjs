// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Run with DOCX_GUARD_OUT, LOWA_DIST_DIR and LOWA_ENGINE_DIR pointing to isolated paths.
// DOCX_GUARD_GENERATE=1 only makes synthetic files/plans for the native Writer runner.
import fs from 'node:fs'
import path from 'node:path'
import assert from 'node:assert/strict'
import { build } from 'vite'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
import { assertRepairPreservesTokens } from './docx-save-preservation.mjs'
import { carriedPartCases } from './docx-save-carried-parts.mjs'
import { unusualCase } from './docx-save-unusual.mjs'
import { regressionCases } from './docx-save-regressions.mjs'
import { targetedCases, randomCase, contract } from './docx-save-fixtures.mjs'

const out = process.env.DOCX_GUARD_OUT
assert.ok(out && path.isAbsolute(out), 'Set DOCX_GUARD_OUT to an isolated absolute output directory')
fs.mkdirSync(out, { recursive: true })
const cases = await targetedCases()
for (let i = 1; i <= Number(process.env.DOCX_GUARD_CASES || 250); i++) cases.push(await randomCase(i))
cases.push(...await regressionCases(), await unusualCase(), ...await carriedPartCases())
if (process.env.DOCX_GUARD_ONLY) cases.splice(0, cases.length, ...cases.filter(c => c.id.startsWith(process.env.DOCX_GUARD_ONLY)))
for (const item of cases) item.ops ||= [...item.edits.map(q => ['edit', q]), ['save']]
for (const item of cases) fs.writeFileSync(path.join(out, item.id + '.docx'), item.bytes)
fs.writeFileSync(path.join(out, 'plans.json'), JSON.stringify(cases.map(({ id, ops }) => ({ id, ops })), null, 2))
if (process.env.DOCX_GUARD_GENERATE === '1') process.exit(0)

preflight()
await build({ configFile: false, logLevel: 'error', build: { emptyOutDir: false, outDir: out,
  lib: { entry: new URL('../../src/utils/docxSaveGuard.js', import.meta.url).pathname, name: 'DocxGuard', formats: ['iife'], fileName: () => 'guard.js' } } })
const worker = fs.readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
const injected = `
guard_toc(q) {
 const before=xModel.getText().getString();xModel.setPropertyValue('RecordChanges',true);const indexes=xModel.getDocumentIndexes(),count=indexes.getCount();let idx=count?indexes.getByIndex(0):null,protectedIndex=null;
 if(idx){protectedIndex=idx.getPropertyValue('IsProtected');if(q.unlocked)idx.setPropertyValue('IsProtected',false);}
 let selected='';
 if(q.action==='update'){if(!idx)throw Error('no TOC');idx.update();}
 else if(q.action==='whole'){if(!idx)throw Error('no TOC');const a=idx.getAnchor(),c=a.getText().createTextCursorByRange(a.getStart());c.gotoRange(a.getEnd(),true);selected=c.getString();ctrl.getViewCursor().gotoRange(c,false);dispatchUno('.uno:Delete');}
 else {const find=q.action==='reference'?'Reference line:':q.action==='footnote'?'Footnote line:':'Alpha section',d=xModel.createSearchDescriptor();d.setSearchString(find);const h=xModel.findFirst(d);if(!h)throw Error('not found '+find);const c=h.getText().createTextCursorByRange(h.getStart());if(q.action==='page'){c.gotoEndOfParagraph(false);c.goLeft(1,true);}else{c.gotoStartOfParagraph(false);c.gotoEndOfParagraph(true);c.goRight(1,true);}selected=c.getString();ctrl.getViewCursor().gotoRange(c,false);dispatchUno('.uno:Delete');}
 return {success:true,before,after:xModel.getText().getString(),selected,indexes:count,protectedIndex,redlines:countRedlines()};
},
guard_text() {return {success:true,text:xModel.getText().getString()};},
guard_edit(q) { const t=xModel.getText(),c=t.createTextCursor();c.gotoStart(false);c.goRight(q.at,false);if(q.cut)c.goRight(q.cut,true);xModel.setPropertyValue('RecordChanges',q.record!==false);ctrl.getViewCursor().gotoRange(c,false);if(q.cut)dispatchUno('.uno:Delete');if(q.text)css.frame.DispatchHelper.create(context).executeDispatch(ctrl.getFrame(),'.uno:InsertText','',0,[mkProp('Text',q.text)]);return {success:true}; },
guard_undo(q) { const u=xModel.getUndoManager(); try { if(q.redo?u.isRedoPossible():u.isUndoPossible()) { undoStep(u,q.redo?'redo':'undo',function(){ q.redo?u.redo():u.undo(); }); if (typeof linkStateOf==='function') linkStateOf().rescan=true; } } catch(e) { return {success:true,error:errStr(e)} } return {success:true}; },
`
const server = await startServer({ patchServed: (url, body) => url.endsWith('/office_thread.js')
  ? Buffer.from(worker.replace('const EXEC = {', 'const EXEC = {\n' + injected))
  : /^\/assets\/editor-.*\.js$/.test(url) ? Buffer.from(body.toString().replace(/(['"])get_hyperlink_at_cursor\1/, m => m + ',"guard_edit","guard_text","guard_toc","guard_undo"')) : body })
const browser = await launchBrowser(await loadPuppeteer())
const rows = [], timing = [], failures = []
try {
  const page = await openEditor(browser, { clipboard: false })
  await page.addScriptTag({ path: path.join(out, 'guard.js') })
  const exec = async (action, params = {}) => {
    const result = await page.evaluate((a, p) => window.__loExecutor.executeCommand(a, p), action, params)
    assert.notEqual(result?.success, false, action + ': ' + JSON.stringify(result))
    return result
  }
  const load = async bytes => {
    await page.evaluate(async b => { window.__guardBaseline = await DocxGuard.readDocxBaseline(new Uint8Array(b)) }, Array.from(bytes))
    return exec('load_document', { name: 'test.docx', bytes: Array.from(bytes) })
  }
  const operate = async ([op, params]) => {
    if (op === 'edit') await exec('guard_edit', params)
    else if (op === 'toc') return exec('guard_toc', params)
    else if (op === 'undo' || op === 'redo') await exec('guard_undo', { redo: op === 'redo' })
    else if (op === 'read') await exec('get_document_text', { __agent: true })
    else if (op === 'save') await exec('export_document', { name: 'test.docx' })
    else throw Error('Unknown test operation ' + op)
  }
  const prepare = async (item, through) => { await load(item.bytes); for (const op of item.ops.slice(0, through + 1)) await operate(op) }
  const save = async () => page.evaluate(async () => {
    const start = performance.now(), raw = await window.__loExecutor.executeCommand('export_document', { name: 'test.docx' })
    const exportMs = performance.now() - start, checkedAt = performance.now()
    const checked = await DocxGuard.guardDocxExport(raw, { baseline: window.__guardBaseline })
    window.__guardRaw = raw; window.__guardChecked = checked
    return { success: checked.success, code: checked.code, repaired: checked.bytes !== raw.bytes, exportMs, checkMs: performance.now() - checkedAt }
  })
  const reopen = async () => {
    const result = await page.evaluate(() => window.__loExecutor.executeCommand('load_document', { name: 'saved.docx', bytes: window.__guardChecked.bytes }))
    assert.equal(result.success, true, 'saved bytes must reopen')
  }
  for (const item of cases) {
    try {
      await load(item.bytes)
      const saves = []
      for (let step = 0; step < item.ops.length; step++) {
        if (item.ops[step][0] !== 'save') { await operate(item.ops[step]); continue }
        const result = await save(), row = { id: item.id + '-save' + saves.length, case: item.id, step, ...result }
        rows.push(row)
        const raw = await page.evaluate(() => Array.from(window.__guardRaw.bytes))
        fs.writeFileSync(path.join(out, row.id + '-raw.docx'), Buffer.from(raw))
        const saved = result.success ? Buffer.from(await page.evaluate(() => Array.from(window.__guardChecked.bytes))) : null
        saves.push({ row, saved })
        if (saved) fs.writeFileSync(path.join(out, row.id + '-saved.docx'), saved)
      }
      // Finish the original sequence before reopening, so save/reload does not
      // change its undo history. Every intermediate save is checked separately.
      for (const { row, saved } of saves) {
        if (!saved) { console.log('BLOCKED', row.id, row.code); continue }
        await load(saved)
        if (row.repaired) {
          await assertRepairPreservesTokens(fs.readFileSync(path.join(out, row.id + '-raw.docx')), saved)
          for (const action of ['accept', 'reject']) {
            await exec('resolve_all_revisions', { action })
            const actual = (await exec('guard_text')).text
            await prepare(item, row.step); await exec('resolve_all_revisions', { action })
            const expected = (await exec('guard_text')).text
            assert.equal(actual, expected, `${row.id}: ${action} must preserve the source text`)
            await load(saved)
          }
        }
        row.reopened = true
      }
      console.log(JSON.stringify({ case: item.id, saves: saves.length, blocked: saves.filter(x => !x.saved).length }))
    } catch (error) { failures.push({ id: item.id, error: error.stack }); console.error(item.id, error.message); break }
  }
  for (const [name, paragraphs] of [['ordinary', 100], ['long', 3000]]) {
    const bytes = await contract(paragraphs)
    fs.writeFileSync(path.join(out, name + '-contract.docx'), bytes)
    await load(bytes)
    const measurements = [], savedRounds = []
    for (let i = 0; i < 6; i++) {
      const result = await save(); assert.equal(result.success, true); measurements.push(result)
      const bytes = Buffer.from(await page.evaluate(() => Array.from(window.__guardChecked.bytes)))
      fs.writeFileSync(path.join(out, name + '-saved-' + i + '.docx'), bytes)
      savedRounds.push(bytes)
    }
    for (const bytes of savedRounds) await load(bytes)
    timing.push({ name, paragraphs, inputBytes: bytes.length, cold: measurements[0], warm: measurements.slice(1) })
    console.log('TIMING', JSON.stringify(timing.at(-1)))
  }
} finally {
  fs.writeFileSync(path.join(out, 'results.json'), JSON.stringify({ rows, timing, failures }, null, 2))
  await browser.close(); server.close()
}
assert.equal(failures.length, 0, JSON.stringify(failures))
assert.equal(rows.length, cases.reduce((n, item) => n + item.ops.filter(op => op[0] === 'save').length, 0))
console.log('DONE', JSON.stringify({ cases: rows.length, reopened: rows.filter(x => x.reopened).length, repaired: rows.filter(x => x.repaired && x.success).length, blocked: rows.filter(x => !x.success).length }))
