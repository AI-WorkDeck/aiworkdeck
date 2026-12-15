// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { editNotAppliedNotice } from '../src/utils/editNotApplied.js'
const source=readFileSync(new URL('../src/components/EditorToolbar.vue',import.meta.url),'utf8')
const method=(name,next)=>Function('return ({'+source.slice(source.indexOf('    async '+name+'('),source.indexOf('    '+next+'(',source.indexOf('    async '+name+'(')))+'})')()[name]
const runCalcOp=method('runCalcOp','toggleCalcWrap')
// dev-board#2344: the menu line shows the shared notice: the title, then the reason
const showOpFailure=Function('editNotAppliedNotice','return ({'+source.slice(source.indexOf('    showOpFailure('),source.indexOf('    async runCalcOp('))+'})')(editNotAppliedNotice).showOpFailure
const T='editor.notApplied.title'
const submitCalcFormula=method('submitCalcFormula','cancelCalcFormula')
const codes=['PROTECTED_CELL','INVALID_RANGE','INVALID_START_CELL','INVALID_ROWS','RANGE_OUT_OF_BOUNDS','RANGE_CHECK_FAILED','WRITE_PARTIAL','CHART_PARTIAL','SORT_FAILED','SORT_MERGED_RANGE'].map(c=>'SHEET_'+c)
const root=new URL('../src/locales/',import.meta.url)
for(const locale of readdirSync(root).filter(n=>n.includes('-')))test(`${locale}: toolbar displays localized sheet errors and preserves failure state`,async()=>{
  const {default:editor}=await import(new URL(locale+'/editor.js',root))
  for(const code of codes){
    assert.ok(editor.sheetErrors[code]);assert.notEqual(editor.sheetErrors[code],code)
    const ctx={menu:'calc',calcErr:'',showOpFailure,$i18n:{locale},$te:key=>key.startsWith('editor.sheetErrors.'),call:async()=>({success:false,error:code,message:code}),$t:key=>key.startsWith('editor.sheetErrors.')?editor.sheetErrors[key.slice('editor.sheetErrors.'.length)]:key,after:()=>assert.fail('failure must not emit success')}
    assert.equal(await runCalcOp.call(ctx,'sheet_write_cells',{}),null)
    assert.equal(ctx.calcErr,(/PARTIAL/.test(code)?T+'Unsure':T)+'\n'+editor.sheetErrors[code])
  }
})
test('formula bar uses the same localized failure path without clearing the entered formula',async()=>{
  let focused=0
  const ctx={calcFormulaInput:'=SUM(A1:A2)',calcState:{address:'B1'},calcFormulaFocused:true,menu:'calc',submittedInputValue:(e,k,value)=>value,call:async()=>({success:false,errorCode:'SHEET_PROTECTED_CELL',message:'SHEET_PROTECTED_CELL'}),showOpFailure,$i18n:{locale:'en-US'},$te:key=>key.startsWith('editor.sheetErrors.'),$t:key=>'localized:'+key,focusEditorAfterSubmit:()=>focused++}
  ctx.runCalcOp=(...args)=>runCalcOp.call(ctx,...args)
  assert.equal(await submitCalcFormula.call(ctx),null)
  assert.equal(ctx.calcErr,'localized:'+T+'\nlocalized:editor.sheetErrors.SHEET_PROTECTED_CELL')
  assert.equal(ctx.calcFormulaInput,'=SUM(A1:A2)');assert.equal(focused,1)
})
test('non-coded host messages and generic failure still have a fallback',async()=>{
  for(const result of [{success:false,message:'Host explanation'},null]){
    const ctx={menu:'calc',showOpFailure,$i18n:{locale:'en-US'},$te:()=>false,call:async()=>result,$t:key=>key}
    await runCalcOp.call(ctx,'sheet_write_cells',{})
    assert.equal(ctx.calcErr,T+'\n'+(result?'Host explanation':'editor.notApplied.reason'))
  }
})
