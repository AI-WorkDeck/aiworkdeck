// SPDX-License-Identifier: AGPL-3.0-or-later
// Real browser saves, synthetic inputs, no AI calls. Intentionally red on r16.
import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { execFileSync } from 'node:child_process'
import { preflight, loadPuppeteer, startServer, launchBrowser, openEditor } from './_boot.mjs'
const fixtures=fileURLToPath(new URL('./fixtures/ppt-r17/',import.meta.url))
const out=process.env.PRESERVATION_OUTPUT
assert.ok(out,'Set PRESERVATION_OUTPUT to a scratch output directory')
fs.mkdirSync(out,{recursive:true});preflight()
const server=await startServer(),browser=await launchBrowser(await loadPuppeteer())
const failures=[]
try {
 const page=await openEditor(browser,{clipboard:false})
 const ok=async(action,args)=>{const r=await page.evaluate((a,p)=>window.__loExecutor.executeCommand(a,p),action,args);assert.ok(r&&r.success!==false,JSON.stringify(r));return r}
 for(const name of fs.readdirSync(fixtures).filter(n=>/\.(pptx|odp)$/.test(n))){
  let file=path.join(fixtures,name);const stem=path.parse(name).name
  for(let round=1;round<=2;round++){
   await ok('load_document',{name:path.basename(file),bytes:Array.from(fs.readFileSync(file)),authorName:'Synthetic editor'})
   if(round===1&&stem==='deck8-layout-changes')for(const [slideNumber,layout]of [[1,3],[2,3],[3,20],[4,3],[5,20],[5,3],[5,1]])await ok('slide_set_layout',{slideNumber,layout})
   const key=`${stem}-r${round}`;const result=await ok('export_document',{name:key+'.pptx'})
   file=path.join(out,key+'.pptx');fs.writeFileSync(file,Buffer.from(Array.isArray(result.bytes)?result.bytes:Object.values(result.bytes)))
   try{console.log(execFileSync('python3',[path.join(fixtures,'check.py'),file,key],{encoding:'utf8'}).trim())}catch(e){failures.push(key);console.error('FAIL',key)}
  }
 }
}finally{await browser.close();await new Promise(r=>server.close(r))}
fs.writeFileSync(path.join(out,'result.json'),JSON.stringify({failures},null,2))
assert.deepEqual(failures,[],'r17 saved-file contracts')
