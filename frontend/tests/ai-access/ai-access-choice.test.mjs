// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 「不给 AI 看」由律师自己设、自己改回（dev-board#2801）：问什么、改什么、之后提示什么。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import zh from '../../src/locales/zh-CN/fileTree.js'

const read = path => readFileSync(new URL('../../src/' + path, import.meta.url), 'utf8')
const t = (key, params = {}) => Object.entries(params).reduce((s, [k, v]) => s.replaceAll('{' + k + '}', v), zh[key.replace('fileTree.', '')] || key)

function setup({ answers = [], facts = '', files = [{ path: 'remember.md', revision: 1 }], vaultCopies = { same: [], maybe: [] }, write, unread = 0 } = {}) {
  const calls = { writes: [], dialogs: [], toasts: [], settings: [], vault: [] }
  const body = read('utils/aiAccess.js').replace(/^import .*$/gm, '').replace(/^export /gm, '') + '\nsetAiBlockedFeature(true)\nreturn { changeAiAccess, askGuessedFiles, redactedCopyOf }'
  const api = new Function('ref', 'getAppLanguageRemote', 't', 'showDialog', 'errorText', 'getMemoryFacts', 'getMemoryFiles', 'getMemorySpaces', 'getVaultFileCopies', 'updateProjectFileAiAccess', 'uni', body)(
    value => ({ value }), async () => ({}), t, async options => { calls.dialogs.push(options); const a = answers.length ? answers.shift() : true; return typeof a === 'object' ? a : { confirm: a } },
    (_error, fallback) => fallback, async id => { if (unread-- > 0) throw new Error('offline'); return { content: id === 'project:1' ? facts : '' } }, async () => files,
    async () => [{ id: 'personal', scope: 'personal', available: true }, { id: 'project:1', scope: 'project', available: true }],
    async () => vaultCopies,
    async (...args) => { calls.writes.push(args); if (write) return write() }, { showToast: o => calls.toasts.push(o.title) })
  const change = params => api.changeAiAccess({ projectId: 1, openSettings: o => calls.settings.push(o), openVault: p => calls.vault.push(p), ...params })
  return { ...api, change, calls }
}
const settle = () => new Promise(resolve => setTimeout(resolve, 5))
const original = (more = {}) => ({ id: 7, name: '合同.docx', ...more })
const COPY = { id: 9, name: '合同_脱敏.docx' }

test('脱敏后问一次：确认就设上，并记住是哪一份副本', async () => {
  const { change, calls } = setup()
  assert.equal(await change({ file: original(), blocked: true, copy: COPY }), true)
  assert.equal(calls.dialogs.length, 1)
  assert.equal(calls.dialogs[0].confirmText, '不给 AI 看')
  assert.equal(calls.dialogs[0].cancelText, '仍给 AI 看')
  assert.match(calls.dialogs[0].content, /合同_脱敏\.docx/)
  assert.match(calls.dialogs[0].content, /之前已经发给 AI 的内容收不回来。/)
  assert.match(calls.dialogs[0].content, /在 Word、Excel、PowerPoint 等外部窗格里打开的原件，不受这个设置管。/)
  assert.match(calls.dialogs[0].content, /案件名、文件夹名仍会给 AI，里面有当事人名字的，请先改名。/)
  assert.deepEqual(calls.writes, [[1, 7, true, 9]])
})

test('脱敏命中案件名或文件夹名时在弹窗里直接点出', async () => {
  const { change, calls } = setup()
  assert.equal(await change({ file: original(), blocked: true, copy: COPY, exposedNames: ['青禾诉云杉案', '青禾材料'] }), true)
  assert.match(calls.dialogs[0].content, /青禾诉云杉案、青禾材料/)
})

test('知识库副本弹窗按实际区分已拦和未拦，并给打开入口', async () => {
  const both = setup({
    vaultCopies: {
      same: [{ path: '存入/合同.md', title: '合同' }],
      maybe: [{ path: '旧/疑似合同.md', title: '疑似合同' }],
    },
  })
  await both.change({ file: original(), blocked: true }); await settle()
  assert.equal(both.calls.dialogs.length, 2)
  assert.match(both.calls.dialogs[1].content, /也已一并不给 AI 看：\n合同/)
  assert.match(both.calls.dialogs[1].content, /AI 还能读到，请去知识库里核对：\n疑似合同/)
  assert.deepEqual(both.calls.vault, ['旧/疑似合同.md'])

  const sameOnly = setup({ vaultCopies: { same: [{ path: '存入/合同.md', title: '合同' }], maybe: [] }, answers: [true, false] })
  await sameOnly.change({ file: original(), blocked: true }); await settle()
  assert.match(sameOnly.calls.dialogs[1].content, /也已一并不给 AI 看/)
  assert.doesNotMatch(sameOnly.calls[1]?.content || sameOnly.calls.dialogs[1].content, /AI 还能读到/)
  assert.deepEqual(sameOnly.calls.vault, [])
})

test('选「仍给 AI 看」：什么都不改', async () => {
  const { change, calls } = setup({ answers: [false] })
  assert.equal(await change({ file: original(), blocked: true, copy: COPY }), false)
  assert.deepEqual([calls.writes, calls.toasts], [[], []])
})

test('原件早就设过：再脱敏不重复问，只换成最新的副本', async () => {
  const { change, calls } = setup({ facts: '有内容' })
  assert.equal(await change({ file: original({ aiBlocked: true }), blocked: true, copy: COPY }), true)
  await settle()
  assert.deepEqual([calls.dialogs, calls.writes], [[], [[1, 7, true, 9]]])
})

test('改回来也先问，不带副本编号，也不提项目记忆', async () => {
  const { change, calls } = setup({ facts: '有内容' })
  await change({ file: original({ aiBlocked: true }), blocked: false })
  await settle()
  assert.equal(calls.dialogs.length, 1)
  assert.match(calls.dialogs[0].content, /可以读取“合同\.docx”的全部内容/)
  assert.deepEqual(calls.writes, [[1, 7, false, undefined]])
})

test('项目记忆里有内容才提示，由律师自己去看、去清', async () => {
  const quiet = setup()
  await quiet.change({ file: original(), blocked: true }); await settle()
  assert.equal(quiet.calls.dialogs.length, 1, '只有系统建的空模板：不提示')
  for (const more of [{ facts: '- 交易各方' }, { files: [{ path: 'remember.md', revision: 2 }] }, { files: [{ path: 'remember.md', revision: 1 }, { path: 'a.md', revision: 1 }] }]) {
    const { change, calls } = setup(more)
    await change({ file: original(), blocked: true }); await settle()
    assert.equal(calls.dialogs[1]?.confirmText, '查看并清理')
    assert.deepEqual(calls.settings, [{ nav: 'memory', service: 'project' }])
  }
  const later = setup({ facts: '- 交易各方', answers: [true, false] })
  await later.change({ file: original(), blocked: true }); await settle()
  assert.deepEqual(later.calls.settings, [])
})

test('项目记忆读不到：标记照样设好，仍提醒去看，能重试', async () => {
  const found = setup({ unread: 1, facts: '- 交易各方' })
  assert.equal(await found.change({ file: original(), blocked: true }), true); await settle()
  assert.deepEqual([found.calls.writes, found.calls.toasts], [[[1, 7, true, undefined]], ['已设为不给 AI 看']])
  assert.deepEqual(found.calls.dialogs.slice(1).map(d => d.confirmText), ['common.retry', '查看并清理'])
  assert.match(found.calls.dialogs[1].content, /现在读不到项目记忆[^]*不会随着这个设置清掉/)
  assert.deepEqual(found.calls.settings, [{ nav: 'memory', service: 'project' }])
  const empty = setup({ unread: 2 })
  await empty.change({ file: original(), blocked: true }); await settle()
  assert.equal(empty.calls.dialogs.length, 3, '还读不到就再问一次')
  assert.equal(empty.calls.toasts.at(-1), '项目记忆里没有内容')
  const later = setup({ unread: 9, answers: [true, false] })
  await later.change({ file: original(), blocked: true }); await settle()
  assert.deepEqual([later.calls.dialogs.length, later.calls.settings], [2, []])
})

test('没设成要说出来；换了项目就不写', async () => {
  const failed = setup({ write: () => { throw new Error('x') } })
  assert.equal(await failed.change({ file: original(), blocked: true }), false)
  assert.deepEqual(failed.calls.toasts, ['设置失败，请重试。'])
  const moved = setup()
  assert.equal(await moved.change({ file: original(), blocked: true, isCurrent: () => false }), false)
  assert.deepEqual(moved.calls.writes, [])
})

test('对话里的提示能认出副本，名字里有斜杠也不乱', () => {
  const { redactedCopyOf } = setup()
  assert.deepEqual(redactedCopyOf({ kind: 'ai_blocked', detail: '9/合同/脱敏.docx' }), { id: '9', name: '合同/脱敏.docx' })
  for (const notice of [null, { kind: 'ai_blocked' }, { kind: 'ai_blocked', detail: '' }, { kind: 'truncated', detail: '9/a' }]) assert.equal(redactedCopyOf(notice), null)
})

test('文件树：右键能设能改回，原件上有标记', async () => {
  const source = read('components/FileTree.vue')
  assert.equal(source.split("$t('fileTree.aiAccessBadge')").length - 1, 2)
  assert.match(source, /targetItem\.aiBlocked \? 'fileTree\.aiAccessAllow' : 'fileTree\.aiAccessBlock'/)
  const names = [], asked = []
  const script = source.slice(source.indexOf('<script>') + 8, source.indexOf('</script>'))
    .replace(/^import\s+([\s\S]*?)\s+from\s+['"][^'"]+['"]\s*$/gm, (_, binding) => {
      for (const name of binding.replace(/[{}]/g, '').split(',')) names.push(name.trim().split(/\s+as\s+/).at(-1))
      return ''
    }).replace('export default {', 'return {')
  const options = new Function(...names, script)(...names.map(name => name === 'changeAiAccess' ? async o => { asked.push(o); return true } : () => {}))
  let reloads = 0
  const vm = { ...options.data(), projectId: 1, closeContextMenu() {}, loadFiles: async () => { reloads++ } }
  vm.handleFileAiAccess = options.methods.handleFileAiAccess.bind(vm)
  await vm.handleFileAiAccess(original()); await vm.handleFileAiAccess(original({ aiBlocked: true }))
  assert.deepEqual([asked.map(o => o.blocked), reloads, vm.fileAccessBusy], [[true, false], 2, false])
  await vm.handleFileAiAccess(original({ isFolder: true })); await vm.handleFileAiAccess(original({ readOnly: true }))
  assert.equal(asked.length, 2)
})

test('20 个语种词条齐全', () => {
  const keys = Object.keys(zh).filter(key => /^ai(Access|Facts)/.test(key))
  assert.equal(keys.length, 40)
  for (const locale of readdirSync(new URL('../../src/locales/', import.meta.url)).filter(name => /^[a-z]{2}-[A-Z]{2}$/.test(name))) {
    const text = read(`locales/${locale}/fileTree.js`)
    for (const key of keys) assert.match(text, new RegExp(`"?${key}"?: ".+"`), locale + ' ' + key)
    const verText = read(`locales/${locale}/version.js`)
    assert.match(verText, /"?revertKeptFromAi"?: ".+"/, locale + ' revertKeptFromAi')
  }
})

test('认不准的文件：说一次，可以一键改回，直接关掉时标记留着', async () => {
  const guess = (id, more = {}) => ({ id, name: `猜${id}.docx`, aiBlocked: true, aiBlockGuessed: true, ...more })
  const files = [guess(1), guess(2), guess(3, { aiBlockGuessed: false }), guess(4, { aiBlocked: false })]
  const back = setup({ answers: [{ confirm: false, secondary: true }] })
  assert.equal(await back.askGuessedFiles({ projectId: 1, files }), true)
  assert.match(back.calls.dialogs[0].content, /这个文件可能是刚才那份，先设为不给 AI 看/)
  assert.match(back.calls.dialogs[0].content, /猜1\.docx\n猜2\.docx$/)
  assert.equal(back.calls.dialogs[0].secondaryText, '改回给 AI 看')
  assert.deepEqual(back.calls.writes, [[1, 1, false], [1, 2, false]])
  assert.equal(await back.askGuessedFiles({ projectId: 1, files }), false, '同一份只问一次')
  assert.equal(back.calls.dialogs.length, 1)

  const keep = setup()
  assert.equal(await keep.askGuessedFiles({ projectId: 1, files: [guess(1)] }), true)
  assert.deepEqual(keep.calls.writes, [[1, 1, true]])

  const closed = setup({ answers: [{ confirm: false, cancel: true }] })
  assert.equal(await closed.askGuessedFiles({ projectId: 1, files: [guess(1)] }), false)
  assert.deepEqual(closed.calls.writes, [])
})

test('退回旧版本后若有文件仍不给 AI 看则提示数量', async () => {
  const toasts = []
  const verZh = (await import('../../src/locales/zh-CN/version.js')).default
  const vt = (k, p = {}) => Object.entries(p).reduce((s, [a, b]) => s.replaceAll('{' + a + '}', b), verZh[k.replace('version.', '')] || k)
  const src = read('composables/useVersionActions.js')
    .replace(/^import .*$/gm, '')
    .replace('export function', 'function') + '\nreturn createVersionActions'
  const create = new Function('revertToVersion', 'markVersionMilestone', 'createDraft', 'announceAiChangesWithdrawn', 'uni', 'aiBlockedFeatureOn', src)
  let modal
  const actions = create(
    async () => ({ data: { affectedFileIds: [7], aiBlockedCount: 2 } }),
    async () => ({}),
    async () => ({}),
    () => {},
    { showModal: o => { modal = o }, showToast: o => toasts.push(o.title) },
    () => true,
  )({ projectId: () => 1, t: vt, isBusy: () => false, setBusy: () => {}, emit: () => {} })
  actions.confirmRevert('abc123')
  await modal.success({ confirm: true })
  assert.deepEqual(toasts, ['已退回，其中有 2 份文件仍设为不给 AI 看，可在文件上右键改回。'])
})
