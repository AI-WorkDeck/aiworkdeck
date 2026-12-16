// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Native, hidden rendering of the unchanged production DocDiffViewer with synthetic API text.
const { app, BrowserWindow, session } = require('electron')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')
const { pathToFileURL } = require('node:url')
const assert = require('node:assert/strict')
const access = require('../main/services/backend-access-token')
const root = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'awd-diff-policy-')))
const frontend = path.resolve(__dirname, '../../frontend')
for (const key of ['home', 'userData', 'sessionData', 'logs', 'crashDumps']) {
  fs.mkdirSync(path.join(root, key)); app.setPath(key, path.join(root, key))
}
app.on('window-all-closed', () => {})
const windows = [], rows = []
let backend
const requests = []
const timeout = setTimeout(() => app.exit(2), 90000)
app.whenReady().then(async () => {
  app.dock?.hide()
  backend = require('node:http').createServer((request,response)=>{const authorized=request.headers['x-awd-local-token']===access.LAUNCH_TOKEN;requests.push({method:request.method,authorized});response.setHeader('Access-Control-Allow-Origin','*');response.statusCode=authorized?200:403;response.end('{}')})
  backend.on('upgrade',(request,socket)=>{requests.push({upgrade:true});socket.destroy()})
  await new Promise(resolve=>backend.listen(0,'127.0.0.1',resolve))
  const backendBase='http://127.0.0.1:'+backend.address().port
  const { origin } = await require('../main/zetaoffice-server').startEditorServer()
  const { build } = await import(pathToFileURL(path.join(frontend, 'node_modules/vite/dist/node/index.js')))
  const { default: vue } = await import(pathToFileURL(path.join(frontend, 'node_modules/@vitejs/plugin-vue/dist/index.mjs')))
  const source = path.join(root, 'source'); fs.mkdirSync(source)
  fs.writeFileSync(path.join(source, 'index.html'), '<html><body><div id="app" style="height:650px"></div><div id="second" style="height:650px"></div><script type="module" src="./entry.js"></script></body></html>')
  fs.writeFileSync(path.join(source, 'api.js'), `export const getVersionFileText=()=>{};export default {compareDocuments:async id=>({code:0,data:{source:{text:(id===3?window.texts2:window.texts)[0]},target:{text:(id===3?window.texts2:window.texts)[1]}}})}`)
  fs.writeFileSync(path.join(source, 'i18n.js'), 'export const t=k=>k')
  fs.writeFileSync(path.join(source,'host.js'), `export const isDesktopHost=()=>Boolean(window.canvasUrl);export const host={zetaoffice:{getEditor:async()=>({monacoUrl:window.canvasUrl})}}`)
  fs.writeFileSync(path.join(source,'language.js'), 'export const getAppLanguage=()=>window.testLanguage||"en-US"')
  fs.writeFileSync(path.join(source, 'entry.js'), `import {createApp} from 'vue';import Diff from ${JSON.stringify(path.join(frontend, 'src/components/DocDiffViewer.vue'))};window.texts=['retained\\nremoved\\nending','retained\\nadded\\nending'];window.reopen=()=>{window.diffApp?.unmount();window.diffApp=createApp(Diff,{sourceId:1,targetId:2});window.diffApp.config.globalProperties.$t=k=>k;window.diff=window.diffApp.mount('#app')};window.mountSecond=()=>{window.texts2=['second original','second changed'];window.secondApp=createApp(Diff,{sourceId:3,targetId:4});window.secondApp.config.globalProperties.$t=k=>k;window.secondDiff=window.secondApp.mount('#second')};window.reopen();`)
  await build({configFile:false,root:source,base:'./',logLevel:'error',publicDir:false,
    plugins:[{name:'h5-conditionals',enforce:'pre',transform(code,id){if(!id.endsWith('DocDiffViewer.vue'))return;return code.replace(/<!-- #ifndef H5 -->[\s\S]*?<!-- #endif -->/g,'').replace(/\/\/ #ifndef H5[\s\S]*?\/\/ #endif/g,'')}},vue({template:{compilerOptions:{isCustomElement:tag=>['view','text','scroll-view'].includes(tag)}}})],
    resolve:{alias:[{find:'vue',replacement:path.join(frontend,'node_modules/vue/dist/vue.runtime.esm-bundler.js')},{find:'@/services/api.js',replacement:path.join(source,'api.js')},{find:'@/i18n',replacement:path.join(source,'i18n.js')},{find:'@/services/host.js',replacement:path.join(source,'host.js')},{find:'@/utils/appLanguage.js',replacement:path.join(source,'language.js')},{find:'@',replacement:path.join(frontend,'src')}]},build:{outDir:path.join(root,'dist')}})
  fs.cpSync(path.join(frontend,'dist/build/h5/static/monaco'),path.join(root,'dist/static/monaco'),{recursive:true})
  const evaluate = (target, fn, ...args) => target.executeJavaScript(`(${fn})(${args.map(value=>JSON.stringify(value)).join(',')})`)
  async function wait(target, fn, label) {
    for(let i=0;i<240;i++){if(await evaluate(target,fn))return;await new Promise(resolve=>setTimeout(resolve,25))}
    throw new Error('Timed out: '+label)
  }
  for (const policy of [false, true]) {
    const partition = 'diff-' + policy
    const preload = path.join(root, 'preload-' + policy + '.js')
    fs.writeFileSync(preload, policy ? `require('electron').contextBridge.exposeInMainWorld('canvasUrl',${JSON.stringify(origin+'/monaco-diff/index.html')})` : '')
    const win = new BrowserWindow({show:false,width:1100,height:700,webPreferences:{partition,preload,sandbox:true,contextIsolation:true,webSecurity:true,backgroundThrottling:false}})
    windows.push(win)
    const workerSessions=new Map()
    if(policy){
      win.webContents.debugger.attach('1.3')
      win.webContents.debugger.on('message',(_event,method,params)=>{
        if(method==='Target.attachedToTarget'){
          if(params.targetInfo.type==='worker')workerSessions.set(params.sessionId,params.targetInfo)
          else if(params.targetInfo.type==='iframe')win.webContents.debugger.sendCommand('Target.setAutoAttach',{autoAttach:true,waitForDebuggerOnStart:false,flatten:true},params.sessionId).catch(()=>{})
        }else if(method==='Target.detachedFromTarget')workerSessions.delete(params.sessionId)
      })
      await win.webContents.debugger.sendCommand('Target.setAutoAttach',{autoAttach:true,waitForDebuggerOnStart:false,flatten:true})
    }

    const errors = []
    win.webContents.on('console-message',event=>{if(/worker|Worker/.test(event.message))errors.push(event.message)})
    if(policy)access.installBackendTokenInjection(session.fromPartition(partition),{isBackendReady: () => true, getPort:()=>backend.address().port,getMainWebContents:()=>win.webContents,getAppContext:()=>({appRoot:path.join(root,'dist')})})
    await win.loadFile(path.join(root,'dist/index.html'))
    await wait(win.webContents,()=>window.diff?.totalDiffs===1,'first computed change')
    const getCanvas = () => policy ? win.webContents.mainFrame.frames.find(frame=>frame.url===origin+'/monaco-diff/index.html') : win.webContents.mainFrame
    let canvas = getCanvas(); assert.ok(canvas)
    await wait(canvas,()=>document.body.innerText.includes('removed')&&document.body.innerText.includes('added'),'rendered added/deleted content')
    const first = await evaluate(canvas,()=>({models:monaco.editor.getModels().map(model=>model.getValue()),rendered:document.body.innerText.includes('removed')&&document.body.innerText.includes('added')}))
    assert.equal(first.rendered,true);assert.deepEqual(first.models,['retained\nremoved\nending','retained\nadded\nending'])
    await evaluate(win.webContents,()=>{window.texts[1]='retained\nreplacement\nending\nappended';window.reopen()})
    await wait(win.webContents,()=>window.diff?.totalDiffs===2,'changed document recomputed')
    canvas=getCanvas()
    assert.ok((await evaluate(canvas,()=>monaco.editor.getModels().map(model=>model.getValue()))).some(text=>text.endsWith('appended')))
    await evaluate(win.webContents,()=>{window.texts[1]='retained\nadded\nending';window.reopen()})
    await wait(win.webContents,()=>window.diff?.totalDiffs===1,'reopened document')
    const timings = []
    for(let run=0;run<3;run++){
      const measured = await evaluate(win.webContents,async()=>{
        let maximumLag=0,last=performance.now()
        const timer=setInterval(()=>{const now=performance.now();maximumLag=Math.max(maximumLag,now-last);last=now},10)
        const lines=Array.from({length:10000},(_,i)=>'Synthetic paragraph '+i+' repeated legal text.')
        window.texts=[lines.join('\n'),lines.map((line,i)=>i%20===0?line+' amended':line).join('\n')]
        const start=performance.now();window.reopen()
        for(let i=0;i<400&&diff.totalDiffs!==500;i++)await new Promise(resolve=>setTimeout(resolve,25))
        const elapsedMs=performance.now()-start;await new Promise(resolve=>setTimeout(resolve,50));clearInterval(timer)
        return {elapsedMs,maximumLag,count:diff.totalDiffs,error:diff.error}
      })
      assert.equal(measured.count,500);assert.equal(measured.error,null);timings.push(measured)
    }
    canvas=getCanvas()
    const state=await evaluate(canvas,()=>({host:typeof window.checkbaDesktop,parentBlocked:(()=>{try{return !parent.checkbaDesktop}catch{return true}})(),lang:document.documentElement.lang,editors:monaco.editor.getEditors().length}))
    if(policy){
      assert.equal(state.host,'undefined');assert.equal(state.parentBlocked,true)
      assert.ok(errors.every(message=>!message.includes('Falling back')),JSON.stringify(errors))
      await evaluate(win.webContents,()=>{diff.viewMode='inline';window.testLanguage='zh-CN';diff.updateDiffEditor()})
      await wait(canvas,()=>document.documentElement.lang==='zh-CN','canvas locale update')
      const inline = await evaluate(canvas,()=>({originalWidth:document.querySelector('.editor.original').getBoundingClientRect().width,modifiedWidth:document.querySelector('.editor.modified').getBoundingClientRect().width}))
      await evaluate(win.webContents,()=>{diff.viewMode='side';diff.updateDiffEditor();diff.goToNextDiff()})
      await wait(win.webContents,()=>diff.currentDiffIndex===1,'next control')
      await evaluate(win.webContents,()=>diff.goToPrevDiff())
      assert.equal(await evaluate(win.webContents,()=>diff.currentDiffIndex),0)
      await evaluate(win.webContents,()=>{window.lastMessages=[];addEventListener('message',event=>{if(event.data?.type==='result')lastMessages.push(event.data)});diff.updateDiffEditor();window.mountSecond()})
      await wait(win.webContents,()=>window.secondDiff?.totalDiffs===1,'second simultaneous pane')
      assert.equal(await evaluate(win.webContents,()=>diff.totalDiffs),500)
      const secondCanvas=win.webContents.mainFrame.frames.find(frame=>frame.url===origin+'/monaco-diff/index.html'&&frame!==canvas)
      assert.ok(secondCanvas)
      const siblingMessage=await evaluate(win.webContents,()=>lastMessages.at(-1))
      assert.ok(siblingMessage)
      await evaluate(canvas,data=>parent.postMessage({...data,count:999},'*'),siblingMessage)
      await new Promise(resolve=>setTimeout(resolve,50))
      assert.equal(await evaluate(win.webContents,()=>secondDiff.totalDiffs),1,'sibling source cannot impersonate a pane')
      // Capture a valid old lifecycle, reload, then replay it from the exact same frame.
      await evaluate(win.webContents,()=>{diff._desktopDiff.update({source:'retained\nremoved\nending',target:'retained\nadded\nending'})})
      await wait(win.webContents,()=>diff.totalDiffs===1,'updated comparison content')
      const oldMessage=await evaluate(win.webContents,()=>lastMessages.at(-1))
      await evaluate(win.webContents,data=>document.querySelector('#app iframe').contentWindow.postMessage({type:'update',id:data.id,revision:data.revision+1,source:'unwanted',target:'unwanted edit',side:true,lang:'en-US',url:'http://untrusted.example'},new URL(canvasUrl).origin),oldMessage)
      await new Promise(resolve=>setTimeout(resolve,50))
      assert.deepEqual(await evaluate(canvas,()=>monaco.editor.getModels().map(model=>model.getValue())),['retained\nremoved\nending','retained\nadded\nending'],'unknown message fields rejected')

      await evaluate(win.webContents,()=>{window.reloadCount=0;document.querySelector('#app iframe').addEventListener('load',()=>reloadCount++);document.querySelector('#app iframe').contentWindow.postMessage({type:'unsupported',id:'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',revision:1,url:'http://invalid.example'},'*')})
      await evaluate(canvas,()=>location.reload())
      await wait(win.webContents,()=>reloadCount===1,'canvas reload')
      canvas=getCanvas()
      await wait(canvas,()=>typeof monaco!=='undefined'&&monaco.editor.getModels().length===2,'reloaded models')
      await evaluate(canvas,data=>parent.postMessage({...data,count:999},'*'),oldMessage)
      await new Promise(resolve=>setTimeout(resolve,50))
      assert.equal(await evaluate(win.webContents,()=>diff.totalDiffs),1,'stale lifecycle result rejected')
      const network = await evaluate(canvas,async base=>{const results=[];for(const method of ['GET','POST']){try{await fetch(base+'/api/projects/my',{method});results.push('escaped')}catch{results.push('blocked')}}return results},backendBase)
      assert.deepEqual(network,['blocked','blocked'])
      const alternateWorkers=await evaluate(canvas,async()=>{
        const results=[]
        for(const route of ['/editor.html','/lowa/soffice.worker.js','/monaco-diff/frame.js']){
          const denied=await new Promise(resolve=>{try{const worker=new Worker(route);worker.onerror=()=>{worker.terminate();resolve(true)};worker.onmessage=()=>{worker.terminate();resolve(false)};setTimeout(()=>{worker.terminate();resolve(false)},1000)}catch{resolve(true)}})
          results.push({route,denied})
        }
        return results
      })
      assert.ok(alternateWorkers.every(row=>row.denied))

      assert.deepEqual(requests,[],'Canvas requests must not reach the backend')
      // Evaluate attacks inside the actual live Monaco worker, not a mock worker implementation.
      let sessionId
      for(const candidate of workerSessions.keys()){
        try{const location=await win.webContents.debugger.sendCommand('Runtime.evaluate',{expression:'location.href',returnByValue:true},candidate)
          if(location.result.value.startsWith(origin+'/monaco-assets/')){sessionId=candidate;break}
        }catch{}
      }
      assert.ok(sessionId,'A live worker must perform the real comparison')
      const workerProbe=await win.webContents.debugger.sendCommand('Runtime.evaluate',{awaitPromise:true,returnByValue:true,expression:`(async()=>{
        const base=${JSON.stringify(backendBase)},results=[];
        for(const method of ['GET','POST']){try{await fetch(base+'/api/projects/my',{method});results.push('escaped')}catch{results.push('blocked')}}
        try{importScripts(base+'/api/worker-script');results.push('escaped')}catch{results.push('blocked')}
        try{importScripts(new URL('/lowa/soffice.js',location.href));results.push('escaped')}catch{results.push('blocked')}
        results.push(await new Promise(resolve=>{const xhr=new XMLHttpRequest();xhr.open('GET',base+'/api/xhr');xhr.onload=()=>resolve('escaped');xhr.onerror=()=>resolve('blocked');xhr.send()}));
        results.push(await new Promise(resolve=>{try{const socket=new WebSocket(base.replace('http:','ws:')+'/socket');socket.onopen=()=>{socket.close();resolve('escaped')};socket.onerror=()=>resolve('blocked')}catch{resolve('blocked')}}));
        for(const type of ['classic','module','blob']){try{const url=type==='blob'?URL.createObjectURL(new Blob(['postMessage(1)'],{type:'text/javascript'})):location.href;const worker=new Worker(url,{type:type==='module'?'module':'classic'});results.push(await new Promise(resolve=>{worker.onerror=()=>resolve('blocked');worker.onmessage=()=>resolve('escaped');setTimeout(()=>resolve('not_denied'),1000)}));worker.terminate()}catch{results.push('blocked')}}
        return results
      })()`},sessionId)
      assert.deepEqual(workerProbe.result.value,Array(9).fill('blocked'))
      const canvasServiceWorkerDenied=await evaluate(canvas,()=>navigator.serviceWorker.register('/monaco-assets/vs/base/worker/workerMain.js').then(()=>false,()=>true))
      assert.equal(canvasServiceWorkerDenied,true)
      win.webContents.debugger.detach()
      assert.deepEqual(requests,[],'Worker requests must not reach the backend')
      assert.equal(await evaluate(win.webContents,base=>fetch(base+'/api/projects/my').then(response=>response.status),backendBase),200)
      assert.equal(requests.length,1);assert.equal(requests[0].authorized,true);requests.length=0

      const side=await evaluate(canvas,()=>({originalWidth:document.querySelector('.editor.original').getBoundingClientRect().width,modifiedWidth:document.querySelector('.editor.modified').getBoundingClientRect().width}))
      assert.ok(side.originalWidth>inline.originalWidth)
      await evaluate(win.webContents,()=>{window.disposedDiff=secondDiff;secondApp.unmount()})
      assert.equal(await evaluate(win.webContents,()=>document.querySelectorAll('iframe').length),1)
      rows.push({policy,workerProbe:['GET','POST','backend-importScripts','editor-importScripts','XHR','WebSocket','nested-classic','nested-module','nested-blob'].map((probe,i)=>({probe,result:workerProbe.result.value[i]})),alternateWorkers,canvasServiceWorkerDenied,twoPanes:true,staleSourceRejected:true,reloadLifecycleRejected:true,disposed:true,network,side,firstChangeCount:1,updatedChangeCount:2,reopenedChangeCount:1,timings,state,inline,workerErrors:errors})
    }else rows.push({policy,firstChangeCount:1,updatedChangeCount:2,reopenedChangeCount:1,timings,workerErrors:errors})
    win.destroy()
  }
  const sources = ['desktop/main/services/backend-access-token.js','desktop/main/zetaoffice-server.js','desktop/main/monaco-diff/frame.js','desktop/main/monaco-diff/index.html','frontend/src/utils/desktopDiffFrame.js','frontend/src/components/DocDiffViewer.vue','desktop/tests/doc-diff-worker-policy.electron.cjs'].map(file=>({file,sha256:require('node:crypto').createHash('sha256').update(fs.readFileSync(path.resolve(__dirname,'../..',file))).digest('hex')}))
  console.log(JSON.stringify({passed:true,sources,platform:process.platform,electron:process.versions.electron,hidden:true,rows}))
}).then(()=>{clearTimeout(timeout);backend?.closeAllConnections();backend?.close();app.exit(0)}).catch(error=>{console.error(error.stack);for(const win of windows)if(!win.isDestroyed())win.destroy();clearTimeout(timeout);backend?.closeAllConnections();backend?.close();app.exit(1)})
