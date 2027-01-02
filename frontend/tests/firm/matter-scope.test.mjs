// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 两个案件并排开着：文件、编辑器、权限、记账各归各的。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { canWriteMatter, createMatterScope, matterFront, matterKey, paneForFile } from '../../src/pages/project-overview/matterScope.js'

const own = { id: 1, name: '起诉状.docx' }
const helper = { id: 2, name: '周报.docx', workspaceProjectId: 77, assistantId: 5 }
const theirs = { id: 3, name: '回函.docx', workspaceProjectId: 9, matterName: '南桥' }
const third = { id: 4, name: '协议.docx', workspaceProjectId: 11, matterName: '' }

test('只有带案件名的才算别的案件的文件，助理写的不算', () => {
  assert.deepEqual([null, own, helper, theirs, third].map(matterKey), ['', '', '', '9', '11'])
})

test('没开别的案件的文件时，开在哪一侧和原来一样', () => {
  for (const left of [null, own, helper]) for (const right of [null, own]) {
    assert.equal(paneForFile({ splitMode: false, focusedPane: 'right', left, right }, own), 'left')
    for (const focusedPane of ['left', 'right']) assert.equal(paneForFile({ splitMode: true, focusedPane, left, right }, helper), focusedPane)
  }
})

test('两个案件的文件各占一侧，律师正看着的那份不被盖住', () => {
  const at = (splitMode, focusedPane, left, right) => ({ splitMode, focusedPane, left, right })
  assert.equal(paneForFile(at(false, 'left', own, null), theirs), 'right', '没分屏就分出右边')
  assert.equal(paneForFile(at(false, 'left', null, null), theirs), 'left')
  assert.equal(paneForFile(at(true, 'left', own, theirs), own), 'left')
  assert.equal(paneForFile(at(true, 'right', own, theirs), own), 'left', '焦点在别的案件上，也回自己那一侧')
  assert.equal(paneForFile(at(true, 'left', own, theirs), { ...theirs, id: 8 }), 'right')
  assert.equal(paneForFile(at(true, 'left', own, { ...own, id: 6 }), theirs), 'right', '两侧都是打开着的案件：让出没在看的那侧')
  assert.equal(paneForFile(at(true, 'left', own, theirs), third), 'right', '第三个案件不盖掉打开着的案件')
})

/** 一张开着两侧的页面 */
function pageOf(extra = {}) {
  const engines = { 'left:1': { name: '左' }, 'right:3': { name: '右' } }
  const page = {
    projectId: 3, splitMode: true, focusedPane: 'left', leftFiles: [own, helper], rightFiles: [theirs, third],
    activeFileIdLeft: 1, activeFileIdRight: 3, libreOfficeExecutor: engines['left:1'], libreOfficeActive: true,
    firmMatterAccess: { 9: true }, isClientView: false, canWriteProject: true, assistantFileOpen: true, isChatMode: true,
    firmPanes: [{ matter: { id: '9' }, chat: { name: '南桥的对话' } }, { matter: null, chat: { name: '同案第二条' } }],
    _docStreamBuffer: '左边正在写', _libreRefs: { shared: true }, $options: { methods: { _pageHelper() {} } }, _pageHelper: () => 'ok',
    $t(key) { return this === page ? key : '丢了 this' },
    useLibreEditor: () => true, getLibreExecutorMap: () => engines, libreBootingInstances: id => ['等', id],
    firmPaneOf: id => page.firmPanes.find(pane => pane.conversationId === id), firmPaneChat: pane => pane?.chat || null,
    openFile: (file, opts) => { page.opened = [file, opts] }, openMatterFile: (matter, target) => { page.linked = [matter.id, target] },
    get activeFileLeft() { return page.leftFiles.find(f => f.id === page.activeFileIdLeft) },
    get activeFileRight() { return page.rightFiles.find(f => f.id === page.activeFileIdRight) },
    ...extra,
  }
  return page
}
const methods = { who() { return this.projectId }, write(text) { this._docStreamBuffer = (this._docStreamBuffer || '') + text; return this._docStreamBuffer } }
const scopeOf = page => createMatterScope(page, { id: '9', name: '南桥' }, methods)

test('从别的案件看过来：只看得见自己的文件、编辑器和对话', () => {
  const page = pageOf(), scope = scopeOf(page)
  assert.equal(scope.who(), '9')
  assert.deepEqual([scope.leftFiles, scope.rightFiles], [[], [theirs]])
  assert.deepEqual([scope.activeFileIdLeft, scope.activeFileIdRight, scope.focusedPane], [null, 3, 'right'])
  assert.equal(scope.libreOfficeExecutor.name, '右')
  assert.deepEqual(scope.openChats().map(chat => chat.name), ['南桥的对话'])
  assert.equal(scope.$refs.chatInterface.name, '南桥的对话')
  assert.deepEqual(scope.libreBootingInstances(), ['等', '9'])
  assert.equal(scope.$t('键'), '键')
  assert.equal(scope._pageHelper(), 'ok')
  assert.deepEqual([scope.assistantFileOpen, scope.isChatMode], [false, false])
})

test('它的文件不在眼前时没有编辑器可写，绝不落到打开着的案件那一份', () => {
  const page = pageOf({ activeFileIdRight: 4 }), scope = scopeOf(page)
  assert.equal(scope.libreOfficeExecutor, null)
  assert.equal(scope.libreOfficeActive, false)
  page.activeFileIdRight = 3
  assert.equal(scope.libreOfficeActive, true, '换回来就又有了')
  assert.equal(matterFront(page, 12), null)
})

test('两边各记各的账：写进去的状态留在自己这边', () => {
  const page = pageOf(), scope = scopeOf(page)
  assert.equal(scope.write('右'), '右', '左边写到一半的字不能带过来')
  scope.libreOfficeExecutor = null; scope.activeFileIdLeft = 99; scope.anything = 1
  assert.equal(page._docStreamBuffer, '左边正在写')
  assert.deepEqual([page.activeFileIdLeft, page.libreOfficeExecutor.name, 'anything' in page], [1, '左', false])
  assert.equal(scope.libreOfficeExecutor.name, '右')
  assert.equal(scope._libreRefs, page._libreRefs)
  assert.equal(scopeOf(page)._docStreamBuffer, undefined)
})

test('它开的文件带着自己的案件，不抢焦点；链接也在自己案件里开', () => {
  const page = pageOf(), scope = scopeOf(page)
  scope.openFile({ id: 8, name: '附件.pdf' }, { locator: { page: 2 } })
  assert.deepEqual(page.opened, [{ id: 8, name: '附件.pdf', projectId: '9', workspaceProjectId: '9', matterName: '南桥' }, { locator: { page: 2 }, quiet: true }])
  scope.openFileLinkTarget({ fileId: 8, locator: { page: 2 } })
  assert.deepEqual(page.linked, ['9', { fileId: 8, locator: { page: 2 } }])
})

test('能不能改按它自己的案件算：没读到、只读、客户都不能改', () => {
  const page = pageOf(), scope = scopeOf(page)
  assert.equal(scope.canWriteProject, true)
  page.firmMatterAccess = {}; assert.equal(scope.canWriteProject, false)
  page.firmMatterAccess = { 9: false }; assert.equal(scope.canWriteProject, false)
  page.firmMatterAccess = { 9: true }; page.isClientView = true; assert.equal(scope.canWriteProject, false)
})

test('能不能改与页面自己的判断逐项一致', () => {
  const overview = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  const start = overview.indexOf('    canWriteProject() {')
  const page = new Function(`return { ${overview.slice(start, overview.indexOf('\n    },', start))}\n} }`)()
  const users = [null, { id: 0, role: 'USER' }, { id: 7, role: 'USER' }, { id: '7', role: 'admin' }, { id: 7, role: 'CLIENT' }, { id: 7 }]
  const projects = [{ id: 9, userId: 7 }, { id: 9, userId: 8 }, { id: 9, userId: 7, ownerState: 'OWNERLESS' }, {}]
  const lists = [[], ...['ADMIN', 'PARTICIPANT', 'READ_ONLY'].map(role => [{ userId: '7', role }]), [{ userId: 8, role: 'ADMIN' }]]
  const clouds = [null, { linked: false, myRole: 'READ_ONLY' }, { linked: true, myRole: 'READ_ONLY' }, { myRole: 'PARTICIPANT' }, { removed: true }]
  let yes = 0, all = 0
  for (const user of users) for (const project of projects) for (const members of lists) for (const cloud of clouds) {
    const was = page.canWriteProject.call({ currentUser: user, permissionUserLoaded: true, projectInfoLoaded: true, projectId: 9, project,
      collabMemberBlocked: !!cloud && cloud.linked !== false && !!(cloud.removed || cloud.myRole === 'READ_ONLY'),
      localProjectMembersLoaded: true, localProjectMembersProjectId: 9, localProjectMembers: members })
    assert.equal(canWriteMatter({ user, project, members, cloud }), was, JSON.stringify({ user, project, members, cloud }))
    all++; yes += was
  }
  assert.ok(yes > 20 && yes < all, `${yes}/${all}`)
})

function matterFiles(api = {}) {
  const source = readFileSync(new URL('../../src/pages/project-overview/firmMatterFiles.js', import.meta.url), 'utf8')
  const deps = { canWriteMatter, matterKey, matterFront, ...api }
  const methods = new Function(...Object.keys(deps), source.replace(/^import .*$/gm, '').replaceAll('export const', 'const') + '\nreturn firmMatterFilesMethods')
  return { ...methods(...Object.values(deps)), firmMatterAccess: {}, firmSelections: {}, permissionUserLoaded: true,
    currentUser: { id: 7, role: 'USER' }, chatCanvasOpen: true, openFile() {}, $nextTick: async () => {} }
}

test('并排初次打开文件就按对应案件读取权限，不用先切出窗口', async () => {
  const page = matterFiles({
    getProject: async id => ({ id, userId: 7 }),
    getProjectMembers: async () => ({ code: 0, data: [] }),
    getCloudStatus: async id => ({ data: { linked: true, myRole: id === '9' ? 'READ_ONLY' : 'PARTICIPANT' } }),
    getProjectFiles: async () => [theirs], findChatFile: files => files[0],
  })
  for (const id of ['9', '11']) {
    await page.openMatterFile({ id }, { fileId: 3 })
  }
  assert.deepEqual(page.firmMatterAccess, { 9: false, 11: true })
})

test('云端权限失效、案件号不符或成员清单读不到，不沿用可写状态', async () => {
  const page = matterFiles({
    getProject: async id => ({ id: id === '11' ? 9 : id, userId: 7 }),
    getProjectMembers: async id => id === '12' ? { code: 1 } : { code: 0, data: [] },
    getCloudStatus: async id => {
      if (id === '9') throw Object.assign(new Error(), { statusCode: 403 })
      return { data: { linked: false } }
    },
  })
  for (const id of ['9', '11', '12']) {
    page.firmMatterAccess[id] = true
    await page.readMatterAccess(id)
    assert.equal(page.firmMatterAccess[id], false, id)
  }
})

test('同一案件两条对话并排，编辑器选区只送往聚焦的对话，带上原文件', async () => {
  const page = matterFiles()
  const sent = []
  page.firmPanes = ['a', 'b'].map(conversationId => ({ conversationId, matter: { id: '9' } }))
  page.firmFrontPane = page.firmPanes[1]
  page.firmPaneChat = pane => ({ sendExternalPrompt: (prompt, opts) => sent.push([pane.conversationId, opts.tab?.id, opts.pane, opts.selectionText]) })
  page.rightFiles = [theirs]
  page.activeFileRight = theirs
  page.focusedPane = 'right'
  await page.sendMatterPrompt(theirs, { prompt: '修改', selectionText: '原文' })
  assert.deepEqual(sent, [['b', 3, 'right', '原文']])
})
