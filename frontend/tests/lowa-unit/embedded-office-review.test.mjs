// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import vm from 'node:vm'
import JSZip from 'jszip'
import { loadWorkerFunctions } from './_workerFns.mjs'
const source=fs.readFileSync(new URL('../../src/zetaoffice/public/office_thread.js',import.meta.url),'utf8')
const {inspectEmbeddedOfficeParts:inspect}=loadWorkerFunctions(['inspectEmbeddedOfficeParts'])
const rel=(type,target,mode='')=>`<r:Relationship Type = '${type}' Target = '${target}' ${mode}/>`
const pkg=target=>rel('x/package',target)
function check(parts,failed=false){return inspect(Object.keys(parts),n=>parts[n],failed)}
test('R1: protected dispatcher permits reading but refuses writing and unknown commands',()=>{
 const start=source.indexOf('  if (formatReadOnlyModel &&',source.indexOf('function execCommand('));const guard=source.slice(start,source.indexOf('  INFLIGHT[reqId]',start))
 const model={};let result;const scope={inputHeldRefuses:()=>false,UI_COMMANDS_NOT_EDITING:vm.runInNewContext(source.match(/const UI_COMMANDS_NOT_EDITING = (new Set\([^;]*\));/)[1]),nativeKeyDoc:()=>false,xModel:model,formatReadOnlyModel:model,formatReadOnlyReason:'embedded',finish:r=>result=r,agentOnlyReads:a=>/^(get_|list_)/.test(a),SLIDE_READ_ACTION_RE:/^slide_(get_|read_|goto$|show_)/}
 if(source.includes('function formatReadOnlyAllows('))scope.formatReadOnlyAllows=vm.runInNewContext('('+loadWorkerFunctions(['formatReadOnlyAllows']).formatReadOnlyAllows.toString()+')',scope)
 const run=vm.runInNewContext('(function(action,params){'+guard+'finish({success:true})})',scope)
 for(const name of ['select_all','page_up','page_down','line_start','line_end','line_start_sel','line_end_sel','word_left','word_right','word_left_sel','word_right_sel','escape','formatting_marks']){run('ui_command',{name});assert.equal(result.success,true,name)}
 for(const [action,params] of [['sheet_select_range',{range:'A1'}],['sheet_search',{query:'text'}],['sheet_manage_sheets',{action:'activate'}],['sheet_manage_sheets',{op:'activate'}],['slide_show_control',{operation:'state'}],['get_ui_state',{}]]){run(action,params);assert.equal(result.success,true,action)}
 run('tab_key',{});assert.equal(result.code,'FORMAT_READ_ONLY');scope.nativeKeyDoc=()=>true;run('tab_key',{});assert.equal(result.success,true);
 for(const [action,params] of [['ui_command',{name:'bold'}],['ui_command',{name:'line_break'}],['ui_command',{name:'unknown'}],['sheet_manage_sheets',{action:'add'}],['sheet_manage_sheets',{op:'delete',action:'activate'}],['sheet_write_cells',{}],['unknown',{}]]){run(action,params);assert.equal(result.code,'FORMAT_READ_ONLY',action)}
})
test('R1: guest refusal leaves only the persistent localized read-only line',()=>{
 const host=fs.readFileSync(new URL('../../src/components/LibreOfficeEditor.vue',import.meta.url),'utf8');const start=host.indexOf('    showEditNotApplied(result, opts) {'),end=host.indexOf('\n    //',start)
 const method=vm.runInNewContext('({'+host.slice(start,end)+'})',{editNotAppliedNotice:()=>({title:'retry',reason:'reduce scope'})}).showEditNotApplied
 const hostState={inputError:'old error',inputErrorTitle:'old title',$i18n:{locale:'zh-CN'}};method.call(hostState,{code:'FORMAT_READ_ONLY',message:'generic fallback'})
 assert.equal(hostState.inputError,'');assert.equal(hostState.inputErrorTitle,'')
})
for(const file of ['docx-custom-notes-space.docx','xlsx-custom-notes-space.docx'])test('R2: reviewer first/second-save loss fixture opens protected: '+file,async()=>{
 const zip=await JSZip.loadAsync(fs.readFileSync(new URL('../lowa-e2e/fixtures/embedded-office/'+file,import.meta.url))),parts={}
 for(const n of Object.keys(zip.files))if(/\.xml$|\.rels$/.test(n))parts[n]=await zip.file(n).async('string')
 assert.equal(check(parts),'embedded')
})
test('R2: content types and relationships locate custom notes/comments/worksheets with legal XML attributes',()=>{
 for(const [kind,type] of [['footnotes','wordprocessingml.footnotes'],['endnotes','wordprocessingml.endnotes'],['comments','wordprocessingml.comments'],['worksheet','spreadsheetml.worksheet']])for(const target of ['/custom/part.xml','../custom/part.xml']){
  const parts={'custom/_rels/part.xml.rels':pkg('../embeddings/a.xlsx'),'word/document.xml':'<w:document/>'}
  assert.equal(check({...parts,'word/_rels/document.xml.rels':rel('x/'+kind,target)}),'embedded',kind+target)
  assert.equal(check({...parts,'[Content_Types].xml':`<ct:Types><ct:Override PartName = '/custom/part.xml' ContentType = "application/vnd.openxmlformats-officedocument.${type}+xml"/></ct:Types>`}),'embedded',kind+' content type')
 }
 assert.equal(check({'[Content_Types].xml':"<Types><Default Extension = 'ws' ContentType = 'application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml'/></Types>",'custom/part.ws':'<worksheet/>','custom/_rels/part.ws.rels':pkg('../embeddings/a.xlsx')}),'embedded','default content type locates worksheet parts')
 assert.equal(check({'word/_rels/document.xml.rels':rel('x/footnotes','../custom/part.xml',"TargetMode = 'External'"),'custom/_rels/part.xml.rels':pkg('../embeddings/a.xlsx')}),'')
})
test('R3: failed settings protect only embedded modern Word/Excel, not PDF/PPT/bin/chart workbooks',()=>{
 for(const ext of ['docx','xlsx','docm','xlsm'])assert.equal(check({'word/_rels/document.xml.rels':pkg('embeddings/a.'+ext)},true),'embedded',ext)
 for(const ext of ['pdf','pptx','bin','doc','xls'])assert.equal(check({'word/_rels/document.xml.rels':pkg('embeddings/a.'+ext)},true),'',ext)
 assert.equal(check({'word/charts/_rels/chart1.xml.rels':pkg('../embeddings/a.xlsx')},true),'')
 assert.equal(check({'[Content_Types].xml':"<Types><Default Extension = 'chart' ContentType = 'application/vnd.openxmlformats-officedocument.drawingml.chart+xml'/></Types>",'custom/_rels/chart1.chart.rels':pkg('../embeddings/a.xlsx')},true),'','chart identity follows content type too')
 assert.equal(check({'[Content_Types].xml':'<c:Types><c:Override PartName = "/word/embeddings/opaque" ContentType = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"/></c:Types>','word/_rels/document.xml.rels':pkg('embeddings/opaque')},true),'embedded')
 for(const ext of ['pdf','pptx','bin'])assert.equal(check({'word/_rels/footnotes.xml.rels':pkg('embeddings/a.'+ext)},true),'embedded','fixed guard '+ext)
})
test('grouped textbox embedding loss is protected without locking a separate ordinary object',async()=>{
 const zip=await JSZip.loadAsync(fs.readFileSync(new URL('../lowa-e2e/fixtures/embedded-office/xlsx-grouped-textbox.docx',import.meta.url))),parts={}
 for(const n of Object.keys(zip.files))if(/\.xml$|\.rels$/.test(n))parts[n]=await zip.file(n).async('string')
 assert.equal(check(parts),'embedded')
 assert.equal(check({'word/_rels/document.xml.rels':pkg('embeddings/a.xlsx'),'word/document.xml':'<v:group><v:group><v:shape/></v:group><w:object><v:imagedata/><o:OLEObject/></w:object></v:group>'}),'embedded','nested decorative group cannot hide the outer grouped object')
 assert.equal(check({'word/_rels/document.xml.rels':pkg('embeddings/a.xlsx'),'word/document.xml':'<v:group><v:shape/></v:group><w:object><v:imagedata/><o:OLEObject></o:OLEObject></w:object><w:object><v:imagedata/><o:OLEObject/></w:object>'}),'','ordinary object outside a decorative group stays editable')
})
