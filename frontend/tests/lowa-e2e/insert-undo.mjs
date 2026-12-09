// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Toolbar "insert" actions must be one Undo step in every format (QA RC 0.94.0 N5: + New Slide was
// not undoable). Real engine: PPT New Slide (slide_add_page), Excel + sheet (sheet_manage_sheets add),
// Word Insert › Page Break (ui_command page_break). Each: insert → Undo restores the count → Redo
// re-inserts → Undo again; then save and reopen to check the document on disk.
import fs from 'node:fs';
import path from 'node:path';
import assert from 'node:assert/strict';
import JSZip from 'jszip';
import {preflight,loadPuppeteer,startServer,launchBrowser,openEditor,here} from './_boot.mjs';
preflight();
const source=path.resolve(here,'../../src/zetaoffice/public/office_thread.js');
const templates=path.resolve(here,'../../../backend/src/main/resources/new-document');
const server=await startServer({patchServed:(url,bytes)=>url.endsWith('/office_thread.js')?fs.readFileSync(source):bytes});
const browser=await launchBrowser(await loadPuppeteer());
const read=f=>Array.from(fs.readFileSync(f));
try {
  const page=await openEditor(browser,{clipboard:false});
  const result=await page.evaluate(async files=>{
    const ex=window.__loExecutor, out={};
    const state=async()=>(await ex.executeCommand('get_ui_state',{}));
    async function cycle(kind,bytes,name,count,insert,setup){
      const r={};
      r.load=(await ex.executeCommand('load_document',{bytes,name})).success;
      if(setup)r.setup=await setup();
      r.before=await count();
      r.insert=await insert();
      r.afterInsert=await count();
      r.undoState=(await state()).undo||null;
      r.undo=await ex.executeCommand('undo',{});
      r.afterUndo=await count();
      r.redo=await ex.executeCommand('redo',{});
      r.afterRedo=await count();
      r.undo2=await ex.executeCommand('undo',{});
      r.afterUndo2=await count();
      const saved=await ex.executeCommand('export_document',{name});
      r.saved=saved.success?Array.from(saved.bytes):null;
      out[kind]=r;
    }
    const slides=async()=>(await ex.executeCommand('slide_get_overview',{})).slideCount;
    // Two-slide deck (second slide added by the AI path, which keeps the API insert), then the
    // toolbar's exact call: New Slide after slide 1 with layout 1 (title + content).
    const titleOf=async n=>((await ex.executeCommand('slide_get_page',{slideNumber:n})).shapes||[]).filter(x=>x.kind==='title').map(x=>x.text||'').join('|');
    await cycle('ppt',files.pptx,'deck.pptx',slides,async()=>{
      const r=await ex.executeCommand('slide_add_page',{position:1,layout:1});
      const pg=await ex.executeCommand('slide_get_page',{slideNumber:2});
      out.pptNew={slideNumber:r.slideNumber,kinds:(pg.shapes||[]).map(x=>x.kind),lastTitle:await titleOf(3)};
      return r;
    },async()=>{await ex.executeCommand('slide_add_page',{title:'Second slide'});return titleOf(2);});
    out.pptAfter={lastTitle:await titleOf(2)};
    const sheets=async()=>{const s=await state();return (s.calc&&s.calc.sheets||s.sheets||[]).length};
    await cycle('xlsx',files.xlsx,'book.xlsx',sheets,()=>ex.executeCommand('sheet_manage_sheets',{action:'add',name:'Sheet2'}));
    const breaks=async()=>{const e=await ex.executeCommand('export_document',{name:'probe.docx'});return e.success?Array.from(e.bytes):null};
    out.docxBytes=[];
    await cycle('docx',files.docx,'memo.docx',async()=>{out.docxBytes.push(await breaks());return out.docxBytes.length-1},()=>ex.executeCommand('ui_command',{name:'page_break'}));
    return out;
  },{pptx:read(templates+'/blank-16x9.pptx'),xlsx:read(templates+'/blank-a4.xlsx'),docx:read(templates+'/blank-a4.docx')});
  // Word: the count callback returned an index into docxBytes; turn each into a page-break count.
  const pageBreaks=async i=>{const xml=await (await JSZip.loadAsync(Uint8Array.from(result.docxBytes[i]))).file('word/document.xml').async('string');return (xml.match(/<w:br [^>]*w:type="page"|<w:pageBreakBefore\b(?![^>]*w:val="(?:false|0)")/g)||[]).length};
  for(const k of ['before','afterInsert','afterUndo','afterRedo','afterUndo2'])result.docx[k]=await pageBreaks(result.docx[k]);
  delete result.docxBytes;
  // The new slide lands after the current one, carries the title + content placeholders, and both
  // the insert and its Undo leave the existing slide alone.
  console.log(JSON.stringify({pptNew:result.pptNew,pptAfter:result.pptAfter,setup:result.ppt.setup}));
  assert.equal(result.pptNew.slideNumber,2);
  assert.ok(result.pptNew.kinds.includes('title'),JSON.stringify(result.pptNew));
  assert.equal(result.ppt.setup,'Second slide');
  assert.equal(result.pptNew.lastTitle,'Second slide');
  assert.equal(result.pptAfter.lastTitle,'Second slide');
  const summary={};
  for(const kind of ['ppt','xlsx','docx']){const r=result[kind];
    summary[kind]={load:r.load,insert:r.insert&&r.insert.success,undoState:r.undoState,counts:[r.before,r.afterInsert,r.afterUndo,r.afterRedo,r.afterUndo2],undo:r.undo&&r.undo.success,redo:r.redo&&r.redo.success};
  }
  console.log(JSON.stringify(summary));
  for(const [kind,s] of Object.entries(summary)){
    assert.equal(s.load,true,kind+' load');assert.equal(s.insert,true,kind+' insert');
    const [b,i,u,r,u2]=s.counts;
    assert.equal(i,b+1,kind+' insert adds one: '+JSON.stringify(s));
    assert.equal(s.undoState&&s.undoState.canUndo,true,kind+' Undo enabled after insert: '+JSON.stringify(s));
    assert.equal(u,b,kind+' Undo removes it: '+JSON.stringify(s));
    assert.equal(r,b+1,kind+' Redo restores it: '+JSON.stringify(s));
    assert.equal(u2,b,kind+' second Undo: '+JSON.stringify(s));
  }
  // On disk after the final Undo: the deck has its original slide count, the book its original sheets.
  const pptZip=await JSZip.loadAsync(Uint8Array.from(result.ppt.saved));
  assert.equal(Object.keys(pptZip.files).filter(f=>/^ppt\/slides\/slide\d+\.xml$/.test(f)).length,result.ppt.before);
  const xlsZip=await JSZip.loadAsync(Uint8Array.from(result.xlsx.saved));
  assert.equal(Object.keys(xlsZip.files).filter(f=>/^xl\/worksheets\/sheet\d+\.xml$/.test(f)).length,result.xlsx.before);
  console.log('PASS insert slide / sheet / page break are each one Undo step (undo, redo, undo, saved)');
} finally {await browser.close();await new Promise(resolve=>server.close(resolve));}
