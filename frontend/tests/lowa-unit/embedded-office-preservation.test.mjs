// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { loadWorkerFunctions } from './_workerFns.mjs'
const { officeFileExtension } = loadWorkerFunctions(['officeFileExtension'])
import test from 'node:test'
import assert from 'node:assert/strict'
import fs from 'node:fs'
import vm from 'node:vm'
const source = fs.readFileSync(new URL('../../src/zetaoffice/public/office_thread.js', import.meta.url), 'utf8')
function setup({ fail = false, ignored = false } = {}) {
  const calls = [], config = { ExcelToCalc: true, WinWordToWriter: true }
  const scope = { context: { getServiceManager: () => ({ createInstanceWithContext: () => ({
    createInstanceWithArguments(service, args) {
      calls.push(['config', args[0].Value]); if (fail) throw Error('configuration unavailable')
      return { replaceByName(k,v) { calls.push(['set',k,v]); if (!ignored) config[k] = v }, commitChanges() { calls.push(['commit']) }, getByName: k => config[k] }
    }
  }) }) }, mkProp: (Name,Value) => ({Name,Value}), log: m => calls.push(['log',m]), errStr: String,
  desktop: { loadComponentFromURL(...args) { calls.push(['load',...args]); return 'model' } }, releaseUno() {} }
  const start = source.indexOf('let embeddedOfficeImportsReady = false;')
  assert.notEqual(start, -1, 'the import-preservation initialization exists')
  const end = source.indexOf('// LibreOffice import filter', start)
  vm.createContext(scope); vm.runInContext(source.slice(start,end),scope)
  return { scope, calls, config }
}
test('every component load sets both import flags before opening, then reuses the worker setting', () => {
  const h = setup()
  assert.equal(h.scope.loadOfficeComponent('file:///one.docx','_default',0,[]),'model')
  h.scope.loadOfficeComponent('private:stream','_default',0,[])
  assert.deepEqual(h.config,{ ExcelToCalc:false, WinWordToWriter:false })
  assert.ok(h.calls.findIndex(x => x[0] === 'commit') < h.calls.findIndex(x => x[0] === 'load'))
  assert.equal(h.calls.filter(x => x[0] === 'commit').length,1)
  assert.equal((source.match(/desktop\.loadComponentFromURL\(/g)||[]).length,1, 'no load may bypass the common initialization')
})
for (const option of [{fail:true},{ignored:true}]) test(`configuration failure cannot open an unsafe editable document: ${JSON.stringify(option)}`, () => {
  const h=setup(option)
  assert.throws(() => h.scope.loadOfficeComponent('file:///one.docx','_default',0,[]))
  assert.equal(h.calls.some(x => x[0] === 'load'),false)
  assert.ok(h.calls.some(x => x[0] === 'log'))
})
test('unsupported export names never reach storeToURL', () => {
  const method=source.slice(source.indexOf('  export_document(p) {'),source.indexOf('  export_pdf('))
  const head=method.slice(0,method.indexOf('    // Stream the store'))
  const run=vm.runInNewContext('({' + head + "return {success:true}; }}).export_document", { officeFileExtension, formatReadOnlyModel: null, IMPORT_FILTERS:{docx:'docx',xlsx:'xlsx',pptx:'pptx'} })
  for(const ext of ['docm','dotm','dotx','xlsm','xltx','pptm','ppsx','wps','csv','unknown'])
    assert.equal(run({name:'sample.'+ext}).code,'UNSUPPORTED_EXPORT_FORMAT',ext)
  assert.equal(run({name:'sample.docx'}).success,true)
  assert.equal(run({name:'Contract.docx.bak',fileType:'docx'}).success,true)
  assert.equal(run({name:'Contract',fileType:'docx'}).success,true)
  assert.equal(run({name:'Contract'}).code,'UNSUPPORTED_EXPORT_FORMAT')
})

test('known lossy embedded stories are identified before loading; ordinary and chart packages stay editable', () => {
  const start=source.indexOf('function inspectEmbeddedOfficeParts('),end=source.indexOf('\nfunction embeddedOfficeReadOnlyReason(',start)
  assert.notEqual(start,-1)
  const inspect=vm.runInNewContext(source.slice(start,end)+'; inspectEmbeddedOfficeParts')
  const check=parts=>inspect(Object.keys(parts),n=>parts[n])
  const rel='<Relationships><Relationship Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/package" Target="embeddings/object.docx"/></Relationships>'
  for(const part of ['word/_rels/footnotes.xml.rels','word/_rels/endnotes.xml.rels','word/_rels/comments.xml.rels','xl/worksheets/_rels/sheet1.xml.rels']) assert.equal(check({[part]:rel}),'embedded',part)
  assert.equal(check({'word/_rels/footnotes.xml.rels':rel.replace('Target=', 'TargetMode="External" Target=')}),'','external links are not embedded packages')
  for(const part of ['word/_rels/document.xml.rels','word/_rels/header1.xml.rels','word/_rels/footer1.xml.rels','ppt/slides/_rels/slide1.xml.rels','xl/charts/_rels/chart1.xml.rels']) assert.equal(check({[part]:rel}),'',part)
  assert.equal(check({'[Content_Types].xml':'<Types><Override PartName="/custom/notes.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.footnotes+xml"/></Types>', 'custom/_rels/notes.xml.rels':rel}),'embedded','note part names come from package content types')
  assert.equal(check({'word/document.xml':'<w:object><v:shape/><o:OLEObject/></w:object>'}),'embedded')
  assert.equal(check({'word/document.xml':'<w:object><v:shape><v:imagedata r:id="p"/></v:shape><o:OLEObject/></w:object>'}),'')
})

test('a renamed Word file keeps its known fileType, but explicit macro/template extensions stay read-only', async () => {
  const { isOfficeSaveSupported }=await import('../../src/utils/officeSaveFormat.js')
  assert.equal(isOfficeSaveSupported('Contract.docx.bak','docx'),true)
  assert.equal(isOfficeSaveSupported('Contract','docx'),true)
  for(const name of ['DOCX','CONTRACT.DOCX.BAK','no ending','']) assert.equal(isOfficeSaveSupported(name,'DOCX'),true,name)
  for(const ext of ['docx','doc','xlsx','xls','pptx','ppt','rtf','txt','odt','ods','odp','docm','dot','dotx','dotm','xlsm','xlt','xltx','xltm','xlsb','pptm','potx','ppsx','wps','csv','bak']) {
    const expected=/^(docx?|xlsx?|pptx?|rtf|txt|odt|ods|odp)$/.test(officeFileExtension('file.'+ext,'docx'))
    assert.equal(isOfficeSaveSupported('file.'+ext,'docx'),expected,ext)
  }
  for(const ext of ['docm','dotm','dotx','xlsm','xltx','pptm','ppsx']) assert.equal(isOfficeSaveSupported('Contract.'+ext,'docx'),false,ext)
})

test('inspection failures and entry/time limits keep existing open behavior with a diagnostic', () => {
  const fn=loadWorkerFunctions(['embeddedOfficeReadOnlyReason']).embeddedOfficeReadOnlyReason.toString()
  for(const mode of ['failure','entries','time']) {
    const messages=[];let clock=0
    const run=vm.runInNewContext('('+fn+')', {
      context:{}, css:{packages:{zip:{ZipFileAccess:{createWithURL(){
        if(mode==='failure')throw Error('cannot inspect')
        return {getElementNames:()=>mode==='entries'?Array(20001).fill('x'):['word/document.xml']}
      }}}}},
      Date:{now:()=>clock+=2000}, inspectEmbeddedOfficeParts(names,read){return read(names[0])},
      releaseUno(){},errStr:String,log(message){messages.push(message)}
    })
    assert.equal(run('file:///document.docx'),'')
    assert.match(messages[0],/inspection skipped/)
    assert.match(messages[0],mode==='failure'?/cannot inspect/:mode==='entries'?/entry limit/:/time limit/)
  }
})
