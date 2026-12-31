// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { deleteProjectAndTell } from '../../src/utils/caseLibraryDelete.js'
import {readFileSync} from 'node:fs'
import { chatOpeningMethods } from '../../src/pages/project-overview/chatOpening.js'
const source=readFileSync(new URL('../../src/pages/project-overview/project-overview.vue',import.meta.url),'utf8')
function methods(start,end,dependencies={}) {
  return new Function(...Object.keys(dependencies), `return {${source.slice(source.indexOf(start),source.indexOf(end,source.indexOf(start)))}}`)(...Object.values(dependencies))
}
test('all projects remain searchable beyond recent eight, and current folder only activates files',async()=>{
  const rows=Array.from({length:20},(_,i)=>({id:i+1,name:`Folder ${i+1}`}))
  const state={projectId:1,switcherProjects:[],showCurrentProjectFiles(){this.activated=true},leaveWorkbench(url){this.url=url},...methods('    async toggleProjectSwitcher()', '    // 工作台里的「项目概览」', {getMyProjects:async()=>rows,getRecentProjectIds:()=>[15,3]})}
  state.showCurrentProjectFiles=()=>{state.activated=true}
  await state.loadSwitcherProjects()
  assert.equal(state.switcherProjects.length,20)
  assert.deepEqual(state.switcherProjects.slice(0,2).map(p=>p.id),[15,3])
  const computed=methods('    filteredSwitcherProjects()', '    messageActiveFileIds()')
  state.projectSwitcherQuery='folder 20'
  assert.deepEqual(computed.filteredSwitcherProjects.call(state).map(p=>p.id),[20])
  state.switchToProject({id:1}); assert.equal(state.activated,true); assert.equal(state.url,undefined)
  state.switchToProject({id:20}); assert.equal(state.url,'/pages/project-overview/project-overview?id=20&pane=files')
})
test('the switcher shows the list it knows while it refreshes, and keeps it when that fails',async()=>{
  let answer
  const state={switcherProjects:[],...methods('    async toggleProjectSwitcher()', '    // 工作台里的「项目概览」', {getMyProjects:()=>new Promise((ok,no)=>{answer={ok,no}}),getRecentProjectIds:()=>[]})}
  const first=state.loadSwitcherProjects(); assert.equal(state.switcherLoading,true); answer.ok([{id:1,name:'A'}]); await first
  assert.equal(state.switcherLoading,false)
  const second=state.loadSwitcherProjects(); assert.equal(state.switcherLoading,false); assert.equal(state.switcherProjects.length,1); answer.ok([{id:1,name:'A'},{id:2,name:'B'}]); await second
  assert.equal(state.switcherProjects.length,2)
  const third=state.loadSwitcherProjects(); answer.no(new Error('offline')); await third
  assert.equal(state.switcherProjects.length,2); assert.equal(state.switcherLoadFailed,false)
  state.switcherProjects=[]; const fourth=state.loadSwitcherProjects(); answer.no(new Error('offline')); await fourth
  assert.equal(state.switcherLoadFailed,true)
})
test('legacy all-project entry activates welcome catalog visibly from chat mode',()=>{
  const calls=[]
  const state={projectSwitcherOpen:true,welcomeCatalogRequest:0,isChatMode:true,switchViewMode:mode=>calls.push(mode),openWelcomeTab:()=>calls.push('welcome'),...methods('    openProjectsPane()', '    // 欢迎标签 Start')}
  state.openProjectsPane()
  assert.deepEqual(calls,['ide','welcome']); assert.equal(state.welcomeCatalogRequest,1); assert.equal(state.projectSwitcherOpen,false)
})
test('current-folder deletion saves first without asking for a version commit',async()=>{
  const calls=[]
  const state={...chatOpeningMethods,$refs:{},projectId:7,isClientView:false,saveFailed:true,$t:key=>key,flushBeforeLeaving:async()=>{calls.push('save');return false},confirmVersionBeforeLeaving:async()=>{calls.push('confirm');return true},...methods('    async leaveWorkbench(url, options)', '    // 「全部项目…」', {flushDirtyEditors:async()=>{calls.push('save');return {failed:state.saveFailed?1:0}},confirmLeaveWithDrafts:async()=>true,leaveAttempt:()=>({}),uni:{showToast(){},reLaunch:({success})=>{calls.push('leave');success()}}}),...methods('    async deleteWorkspaceProject(id)', '    // ---------- 欢迎标签与旧项目入口兼容', {deleteProjectAndTell,showDialog:async()=>assert.fail('nothing to tell'),deleteProject:async id=>{calls.push(`delete:${id}`)},uni:{reLaunch:({success})=>{calls.push('leave');success()}}})}
  assert.equal(await state.deleteWorkspaceProject(7),false); assert.deepEqual(calls,['save'])
  calls.length=0; state.saveFailed=false;state.confirmVersionBeforeLeaving=async()=>{calls.push('confirm');return false}
  assert.equal(await state.deleteWorkspaceProject(7),true); assert.deepEqual(calls,['save','delete:7','leave'])
  calls.length=0; state.confirmVersionBeforeLeaving=async()=>{calls.push('confirm');return true}
  assert.equal(await state.deleteWorkspaceProject(7),true);assert.deepEqual(calls,['save','delete:7','leave'])
  calls.length=0; state.isClientView=true;assert.equal(await state.deleteWorkspaceProject(9),false);assert.deepEqual(calls,[])
})
