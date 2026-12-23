// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 概览页「下一步」的纯规则（dev-board#2641）：谁当主角、给哪些按钮、列表切几行、时间怎么说。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import zhProjects from '../../src/locales/zh-CN/projects.js'
import zhCalendar from '../../src/locales/zh-CN/calendar.js'
import enProjects from '../../src/locales/en-US/projects.js'
import enCalendar from '../../src/locales/en-US/calendar.js'
import {
  chooseHero, urgentTask, heroActions, heroTimeLine, heroPeers, peersText, buildTaskRows, taskWhen, sliceGroup,
  summarizeFiles, summarizeConversations, mergeActivity, elideMiddle, nextStepDraft, msToNextMidnight, isMine, profileRows, clientMembership, fileRows, isLiveRun, PROFILE_EDIT_ORDER,
} from '../../src/components/project-home/overviewNext.js'

const tr = (tables) => (key, params = {}, plural) => {
  let v = tables
  for (const p of key.split('.')) v = v?.[p]
  assert.equal(typeof v, 'string', 'missing key ' + key)
  const forms = v.split(' | ')
  return (forms.length > 1 && plural !== 1 ? forms[1] : forms[0]).replace(/\{(\w+)\}/g, (_, n) => String(params[n] ?? ''))
}
const zh = tr({ projects: zhProjects, calendar: zhCalendar })
const en = tr({ projects: enProjects, calendar: enCalendar })
const NOW = new Date(2026, 11, 23, 10, 0) // 2026-12-23 周三
const lawyer = { userId: 1, isClient: false, canEdit: true }
const readonly = { userId: 1, isClient: false, canEdit: false }
const client = { userId: 7, isClient: true, canEdit: false }
const task = (id, dueDate, over = {}) => ({ id, title: 'T' + id, dueDate, status: 'OPEN', ...over })
const file = (id, over = {}) => ({ id, name: `f${id}.docx`, fileType: 'docx', parentId: null, isFolder: false, updatedAt: `2026-12-2${id}T10:00:00`, ...over })
const pick = (over) => chooseHero({ tasks: [], nextStep: '', files: [], access: lawyer, now: NOW, ...over })

test('主角 a：我的任务里逾期 / 今天 / 明天的，取截止最早', () => {
  assert.equal(pick({ tasks: [task(1, '2026-12-24'), task(2, '2026-12-23'), task(3, '2026-12-20')], nextStep: '手填', files: [file(1)] }).task.id, 3)
  assert.equal(pick({ tasks: [task(1, '2026-12-24')], nextStep: '手填' }).task.id, 1, '明天到期也优先于手填')
})

test('主角 b：没有 a 时用手填的下一步', () => {
  assert.deepEqual(pick({ tasks: [task(1, '2026-12-25')], nextStep: '  联系法院  ', files: [file(1)] }), { kind: 'next', text: '联系法院' })
})

test('主角 c：再没有，取其他任务里截止最早的', () => {
  assert.equal(pick({ tasks: [task(1, '2026-12-29'), task(2, '2026-12-25')], files: [file(1)] }).task.id, 2)
})

test('主角 d：都没有但有文件，最近改过的那个', () => {
  const hero = pick({ files: [file(3), file(1)] })
  assert.equal(hero.kind, 'file')
  assert.equal(hero.file.id, 3)
})

test('主角 e：什么都没有是空项目；有别人的任务就不是空项目，也没有主角', () => {
  assert.deepEqual(pick({}), { kind: 'empty' })
  assert.equal(pick({ tasks: [task(1, '2026-12-20', { assigneeId: 2 })] }), null)
  assert.deepEqual(pick({ tasks: [task(1, '2026-12-20', { status: 'DONE' })] }), { kind: 'empty' }, '只有已完成的任务也算空')
})

test('只有别人的任务：永远不当主角，落到 b / d', () => {
  const others = [task(1, '2026-12-20', { assigneeId: 2 }), task(2, '2026-12-23', { assigneeId: 3 })]
  assert.equal(pick({ tasks: others, nextStep: '手填' }).kind, 'next')
  assert.equal(pick({ tasks: others, files: [file(1)] }).kind, 'file')
  assert.equal(pick({ tasks: [...others, task(5, '2027-01-08')] }).task.id, 5, '我的更晚的任务仍优先于别人的')
})

test('没有负责人算我的；不知道我是谁时，有负责人的任务不算我的', () => {
  assert.ok(isMine(task(1, '2026-12-23'), lawyer))
  assert.ok(isMine(task(1, '2026-12-23', { assigneeId: '1' }), lawyer))
  assert.ok(!isMine(task(1, '2026-12-23', { assigneeId: 1 }), { userId: null }))
})

test('列表次序与挑主角一致：逾期 / 今天 / 明天 → 手填的下一步 → 以后的；别人的任务照样混排', () => {
  const tasks = [task(9, '2026-12-30'), task(1, '2026-12-20'), task(2, '2026-12-24', { assigneeId: 9 }), task(3, '2026-12-23', { dueTime: '14:00' }), task(4, '2026-12-23'), task(8, '2026-12-25')]
  const hero = pick({ tasks, nextStep: '手填' })
  assert.equal(hero.task.id, 1)
  const list = buildTaskRows({ tasks, nextStep: '手填', hero, access: lawyer, now: NOW, expandAll: true })
  assert.deepEqual(list.rows.map((r) => r.key), ['task-4', 'task-3', 'task-2', 'next', 'task-8', 'task-9'])
  const only = [task(1, '2026-12-23'), task(2, '2026-12-25')]
  assert.deepEqual(buildTaskRows({ tasks: only, nextStep: '手填', hero: pick({ tasks: only, nextStep: '手填' }), access: lawyer, now: NOW }).rows.map((r) => r.key), ['next', 'task-2'])
})

test('手填当主角时不在列表重复；客户身份下也不出现', () => {
  const later = [task(2, '2026-12-25')]
  const b = pick({ tasks: later, nextStep: '手填' })
  assert.equal(b.kind, 'next')
  assert.deepEqual(buildTaskRows({ tasks: later, nextStep: '手填', hero: b, access: lawyer, now: NOW }).rows.map((r) => r.key), ['task-2'])
  const many = Array.from({ length: 7 }, (_, i) => task(i + 1, '2026-12-2' + i))
  assert.deepEqual(buildTaskRows({ tasks: many, nextStep: '手填', hero: null, access: client, now: NOW }).rows.map((r) => r.key), ['task-1', 'task-2', 'task-3', 'task-4', 'task-5'], '客户身份没有保留行')
})

test('手填会被急事挤出前 5 条：折叠时前 4 条最急的 + 第 5 行手填；展开后回到完整次序', () => {
  const tasks = [...Array.from({ length: 7 }, (_, i) => task(i + 1, `2026-12-1${i + 1}`)), task(20, '2026-12-23'), task(30, '2026-12-30')]
  const hero = pick({ tasks, nextStep: '手填' })
  const args = { tasks, nextStep: '手填', hero, access: lawyer, now: NOW }
  const keys = (over) => buildTaskRows({ ...args, ...over }).rows.map((r) => r.key)
  assert.deepEqual(keys(), ['task-2', 'task-3', 'task-4', 'task-5', 'next'])
  assert.deepEqual([buildTaskRows(args).total, buildTaskRows(args).more], [9, true])
  assert.deepEqual(heroPeers(args), { count: 6, tier: 'overdue' }, '让出去的那件照样算进「另有 N 件已逾期」')
  assert.deepEqual(keys({ expandAll: true }), ['task-2', 'task-3', 'task-4', 'task-5', 'task-6', 'task-7', 'task-20', 'next', 'task-30'])
  assert.equal(buildTaskRows({ ...args, expandAll: true }).more, false)
  assert.deepEqual(keys({ expandTier: 'overdue' }), ['task-2', 'task-3', 'task-4', 'task-5', 'task-6', 'task-7', 'next'], '点「另有 6 件」时 6 件一件不少')
})

test('急事正好 4 条：手填自然排第 5，不触发保留；5 条时让出最不急的那条', () => {
  const urgent = (n) => [task(1, '2026-12-10'), ...Array.from({ length: n }, (_, i) => task(i + 2, `2026-12-1${i + 1}`)), task(30, '2026-12-30')]
  const keys = (tasks) => buildTaskRows({ tasks, nextStep: '手填', hero: pick({ tasks, nextStep: '手填' }), access: lawyer, now: NOW }).rows.map((r) => r.key)
  assert.deepEqual(keys(urgent(4)), ['task-2', 'task-3', 'task-4', 'task-5', 'next'])
  assert.deepEqual(keys(urgent(5)), ['task-2', 'task-3', 'task-4', 'task-5', 'next'])
  assert.deepEqual(keys(urgent(2)), ['task-2', 'task-3', 'next', 'task-30'])
})

test('今天 / 明天 / 逾期的边界：23:59 与 00:01', () => {
  const tasks = [task(1, '2026-12-24')]
  const at = (d, h, m) => heroTimeLine(tasks[0], zh, new Date(2026, 11, d, h, m), 'zh-CN').lead
  assert.equal(at(23, 23, 59), '明天截止')
  assert.equal(at(24, 0, 1), '今天截止')
  assert.equal(at(24, 23, 59), '今天截止')
  assert.equal(at(25, 0, 1), '已逾期 1 天')
  assert.equal(at(22, 23, 59), '12月24日 周四 截止')
})

test('按本机时区算日期：同一时刻在不同时区得到不同的「今天」', () => {
  const url = new URL('../../src/components/project-home/overviewNext.js', import.meta.url).href
  const code = `import { dueTier } from '${url}'; process.stdout.write(dueTier({ dueDate: '2026-12-24' }, new Date('2026-12-23T17:00:00Z')))`
  const run = (TZ) => execFileSync(process.execPath, ['--input-type=module', '-e', code], { env: { ...process.env, TZ } }).toString()
  assert.equal(run('Asia/Shanghai'), 'today')
  assert.equal(run('America/New_York'), 'tomorrow')
})

test('同日多件取最早：全天在前，其余按时刻', () => {
  const t = [task(1, '2026-12-23', { dueTime: '14:30' }), task(2, '2026-12-23', { dueTime: '09:00' })]
  assert.equal(pick({ tasks: t }).task.id, 2)
  assert.equal(pick({ tasks: [...t, task(3, '2026-12-23')] }).task.id, 3)
})

test('跨零点重算：推进 now 后主角按新日期重选', () => {
  const args = { tasks: [task(1, '2026-12-25')], nextStep: '手填' }
  assert.equal(pick({ ...args, now: new Date(2026, 11, 23, 23, 59) }).kind, 'next')
  assert.equal(pick({ ...args, now: new Date(2026, 11, 24, 0, 1) }).kind, 'task')
  assert.equal(msToNextMidnight(new Date(2026, 11, 23, 23, 59, 0, 0)), 60000)
})

test('另有 N 件：不含主角、按主角那一档、为 0 不写', () => {
  const cases = [
    ['2026-12-20', '2026-12-21', 'overdue', '另有 2 件已逾期'],
    ['2026-12-23', '2026-12-23', 'today', '另有 2 件今天到期'],
    ['2026-12-24', '2026-12-24', 'tomorrow', '另有 2 件明天到期'],
  ]
  for (const [a, b, tier, text] of cases) {
    const tasks = [task(1, a), task(2, b), task(3, b), task(4, '2026-12-30'), task(5, b, { assigneeId: 9 })]
    const peers = heroPeers({ tasks, hero: pick({ tasks }), access: lawyer, now: NOW })
    assert.deepEqual(peers, { count: 2, tier })
    assert.equal(peersText(peers, zh), text)
  }
  const alone = [task(1, '2026-12-23'), task(2, '2026-12-24')]
  assert.equal(peersText(heroPeers({ tasks: alone, hero: pick({ tasks: alone }), access: lawyer, now: NOW }), zh), '')
  assert.equal(heroPeers({ tasks: alone, hero: { kind: 'next', text: 'x' }, access: lawyer, now: NOW }).count, 0)
})

test('任务列表：升序、排除主角与已完成、5 行封顶；点「另有 N 件」展开到包含那一档', () => {
  const tasks = Array.from({ length: 9 }, (_, i) => task(i + 1, i < 8 ? '2026-12-23' : '2026-12-30')).reverse()
  tasks.push(task(20, '2026-12-22', { status: 'DONE' }))
  const hero = pick({ tasks })
  const shut = buildTaskRows({ tasks, hero, access: lawyer, now: NOW })
  assert.deepEqual([shut.rows.length, shut.total, shut.more], [5, 8, true])
  assert.ok(!shut.rows.some((r) => r.task.id === hero.task.id || r.task.id === 20))
  const open = buildTaskRows({ tasks, hero, access: lawyer, now: NOW, expandTier: 'today' })
  assert.equal(open.rows.length, 7)
  assert.equal(open.more, true, '30 号那条仍在「查看全部」后面')
  assert.equal(open.focusKey, 'task-2')
})

test('每组 5 行封顶与「查看全部」', () => {
  assert.deepEqual(sliceGroup([1, 2, 3, 4, 5]), { rows: [1, 2, 3, 4, 5], more: false })
  assert.deepEqual(sliceGroup([1, 2, 3, 4, 5, 6]), { rows: [1, 2, 3, 4, 5], more: true })
  assert.deepEqual(sliceGroup(null), { rows: [], more: false })
  const c = summarizeConversations(Array.from({ length: 6 }, (_, i) => ({ conversationId: 'c' + i })))
  assert.deepEqual([c.rows.length, c.more], [5, true])
})

test('按钮映射', () => {
  const keys = (hero, access) => heroActions(hero, access).map((a) => a.key + (a.primary ? '!' : ''))
  const linked = { kind: 'task', task: task(1, '2026-12-23', { files: [{ fileId: 4, fileName: null }, { fileId: 5, fileName: '签收单.docx' }] }) }
  assert.deepEqual(keys(linked, lawyer), ['open!', 'complete'])
  assert.deepEqual(heroActions(linked, lawyer)[0].file, { fileId: 5, fileName: '签收单.docx' })
  assert.deepEqual(keys({ kind: 'task', task: task(1, '2026-12-23', { fileId: 8, fileName: '旧.docx' }) }, lawyer), ['open!', 'complete'], '旧数据')
  assert.deepEqual(keys({ kind: 'task', task: task(1, '2026-12-23', { files: [{ fileId: 4, fileName: null }] }) }, lawyer), ['complete'], '文件已删')
  assert.deepEqual(keys({ kind: 'next', text: 'x' }, lawyer), ['complete'])
  assert.deepEqual(keys({ kind: 'file', file: file(1) }, lawyer), ['open!', 'add-task'])
  assert.deepEqual(heroActions(null, lawyer), [])
})

test('只读成员：只剩打开文件，没有任何写按钮', () => {
  const keys = (hero, access) => heroActions(hero, access).map((a) => a.key)
  const linked = { kind: 'task', task: task(1, '2026-12-23', { files: [{ fileId: 5, fileName: 'a.docx' }] }) }
  assert.deepEqual(keys(linked, readonly), ['open'])
  assert.deepEqual(keys({ kind: 'next', text: 'x' }, readonly), [])
  assert.deepEqual(keys({ kind: 'file', file: file(1) }, readonly), ['open'])
})

test('客户身份：恒无主角（负责人是他本人也一样），没有按钮；手填不进列表，任务照列', () => {
  const his = task(1, '2026-12-20', { assigneeId: 7, files: [{ fileId: 5, fileName: '机密.docx' }] })
  const free = task(2, '2026-12-23')
  assert.equal(chooseHero({ tasks: [free, his], nextStep: '律师的话', files: [file(1)], access: client, now: NOW }), null)
  assert.equal(chooseHero({ tasks: [], nextStep: '', files: [], access: client, now: NOW }), null)
  assert.equal(urgentTask([his], client, NOW), null)
  assert.deepEqual(heroActions({ kind: 'task', task: his }, client), [], '就算误传进来也不给「打开某文件」')
  assert.deepEqual(buildTaskRows({ tasks: [free, his], nextStep: '律师的话', hero: null, access: client, now: NOW }).rows.map((r) => r.key), ['task-1', 'task-2'])
})

test('缺字段的任务对象（后端不给客户 assigneeId / assigneeName / notes / files / fileName）不报错', () => {
  for (const blank of [undefined, null]) {
    const bare = { id: 1, title: '提供营业执照', dueDate: '2026-12-23', status: 'OPEN', assigneeId: blank, assigneeName: blank, notes: blank, files: blank, fileId: blank, fileName: blank, dueTime: blank, updatedAt: blank }
    for (const access of [client, lawyer]) {
      const hero = chooseHero({ tasks: [bare], nextStep: blank, files: blank, access, now: NOW })
      assert.equal(hero ? hero.kind : null, access.isClient ? null : 'task')
      assert.deepEqual(heroActions(hero, access).map((a) => a.key), access.isClient ? [] : ['complete'])
      assert.equal(heroPeers({ tasks: [bare], hero, access, now: NOW }).count, 0)
      buildTaskRows({ tasks: [bare], nextStep: blank, hero, access, now: NOW })
    }
    assert.equal(taskWhen(bare, zh, NOW, 'zh-CN').text, '今天')
    assert.equal(mergeActivity({ tasks: [{ ...bare, status: 'DONE' }] }).rows.length, 1)
  }
})

test('时间文案：逾期写成文字，不只靠颜色', () => {
  const line = (d, over, loc = 'zh-CN', t = zh) => heroTimeLine(task(1, d, over), t, NOW, loc)
  assert.deepEqual(line('2026-12-20'), { lead: '已逾期 3 天', rest: '12月20日 周日', tone: 'overdue' })
  assert.deepEqual(line('2026-12-23', { dueTime: '14:30:00' }), { lead: '今天截止', rest: '14:30', tone: 'today' })
  assert.deepEqual(line('2026-12-23'), { lead: '今天截止', rest: '', tone: 'today' })
  assert.deepEqual(line('2026-12-24'), { lead: '明天截止', rest: '12月24日 周四', tone: '' })
  assert.equal(line('2026-12-29').lead, '12月29日 周二 截止')
  assert.equal(line('2026-12-22', {}, 'en-US', en).lead, '1 day overdue')
  assert.equal(line('2026-12-24', {}, 'en-US', en).rest, 'Thu, Dec 24')
  assert.equal(heroTimeLine({ title: 'x' }, zh, NOW, 'zh-CN'), null)
  const when = (d, over) => taskWhen(task(1, d, over), zh, NOW, 'zh-CN')
  assert.deepEqual(when('2026-12-20'), { text: '已逾期 3 天', tone: 'overdue' })
  assert.deepEqual(when('2026-12-23', { dueTime: '09:00' }), { text: '今天 09:00', tone: 'today' })
  assert.deepEqual(when('2026-12-24'), { text: '明天', tone: '' })
  assert.equal(when('2026-12-25').text, '12月25日 周五')
  assert.equal(when('2027-01-08').text, '2027年1月8日 周五')
})

test('最近文件：剔除文件夹、已删、_模板、以点开头与暂存区的整棵子树；倒序前 5；顺带找到画像文件', () => {
  const list = [
    file(1), file(2), file(3), file(4), file(5), file(6),
    { id: 50, name: '_模板', isFolder: true, parentId: null }, { ...file(9), id: 51, name: '画像.json', parentId: 50 }, { ...file(9), id: 52, parentId: 50 },
    { id: 60, name: '__staging_area__', isFolder: true, parentId: 0 }, { ...file(9), id: 61, parentId: 60 },
    { id: 70, name: '.awd', isFolder: true, parentId: null }, { id: 71, name: 'sub', isFolder: true, parentId: 70 }, { ...file(9), id: 72, parentId: 71 },
    { ...file(9), id: 80, name: '.DS_Store' }, { ...file(9), id: 81, isDeleted: true }, { ...file(9), id: 82, name: '~$f1.docx' },
  ]
  const s = summarizeFiles(list)
  assert.deepEqual(s.recent.map((f) => f.id), [6, 5, 4, 3, 2, 1])
  assert.equal(s.total, 6)
  assert.equal(s.templateFileId, 51)
  assert.deepEqual(summarizeFiles([]), { recent: [], total: 0, templateFileId: null, rootNames: [] })
  assert.ok(s.rootNames.includes('f1.docx'))
})

test('动态：版本、后台任务、已完成任务按时间倒序合并，5 条封顶；未完成的不出现', () => {
  const rows = mergeActivity({
    versions: [{ sha: 'a', when: '2026-12-23T01:00:00' }, { sha: 'b', when: '2026-12-21T01:00:00' }],
    runs: [{ conversationId: 'r', status: 'RUNNING', updatedAt: '2026-12-22T01:00:00' }],
    tasks: [task(1, '2026-12-20', { status: 'DONE', updatedAt: '2026-12-23T02:00:00' }), task(2, '2026-12-20', { updatedAt: '2026-12-23T03:00:00' })],
  })
  assert.deepEqual(rows.rows.map((r) => r.key), ['done-1', 'ver-a', 'run-r', 'ver-b'])
  assert.equal(rows.more, false)
  assert.equal(mergeActivity({ versions: Array.from({ length: 6 }, (_, i) => ({ sha: 's' + i, when: '2026-12-01' })) }).more, true)
  assert.deepEqual(mergeActivity({}).rows, [])
})

test('手填完成生成的任务：截到 500 字、今天、TODO，不带提醒 / 负责人 / 文件；超长才把全文放进 notes', () => {
  assert.deepEqual(nextStepDraft(3, '联系法院', NOW), { projectId: 3, title: '联系法院', dueDate: '2026-12-23', type: 'TODO', origin: 'next_step' })
  const long = '长'.repeat(600)
  const d = nextStepDraft(3, long, NOW)
  assert.equal(d.title.length, 500)
  assert.equal(d.notes, long)
  assert.ok(!('notes' in nextStepDraft(3, '长'.repeat(500), NOW)))
  assert.deepEqual(Object.keys(d).sort(), ['dueDate', 'notes', 'origin', 'projectId', 'title', 'type'])
})

test('文件名中间省略：一整句「前段…后段」，任何宽度下省略号两边都没有空隙，扩展名与末尾几个字始终在', () => {
  // 中文 13、西文 7、省略号 10：贴近真实字宽，宽度连续变化
  const measure = (t) => Array.from(t).reduce((n, c) => n + (c === '…' ? 10 : /[ -~]/.test(c) ? 7 : 13), 0)
  const names = ['附件07-FinalExecuted_EquipmentPurchaseAndInstallationAgreement_Amended 双方 盖章扫描件.docx', '设备到货验收记录与逐项缺陷清单以及双方现场代表签字确认的整改时间安排汇总说明终稿-虚构.docx']
  for (const name of names) {
    assert.equal(elideMiddle(name, measure(name), measure), name, '放得下就不动')
    for (let width = 200; width < measure(name); width += 1) {
      const out = elideMiddle(name, width, measure)
      const [head, tail] = out.split('…')
      assert.ok(measure(out) <= width && width - measure(out) < 13 + 7 * 2, `${width}: 尽量填满`)
      assert.ok(name.startsWith(head) && name.endsWith(tail) && tail.endsWith('.docx') && tail.length > 7)
      assert.ok(!/\s…|…\s/.test(out), `${width}: 省略号两边没有空格`)
    }
  }
  assert.equal(elideMiddle('a.docx', 5, measure), '….docx', '再窄也留扩展名')
  assert.equal(elideMiddle('', 100, measure), '')
  assert.equal(elideMiddle('没有量到宽度.docx', 0, measure), '没有量到宽度.docx')
})

test('案件信息：只列已填的，顺序固定，不含下一步；参与人多于 1 位才有', () => {
  const fields = [
    { fieldKey: 'client', fieldValue: '甲' }, { fieldKey: 'matterType', fieldValue: null }, { fieldKey: 'openedAt', fieldValue: '2026-12-22', source: 'default' },
    { fieldKey: 'nextStep', fieldValue: '手填' }, { fieldKey: 'counterparty', fieldValue: '乙' },
  ]
  assert.deepEqual(profileRows(fields, 1), { lead: '', rows: ['client', 'counterparty', 'openedAt'], members: 0, empty: false, complete: false })
  assert.equal(profileRows(fields, 3).members, 3)
  assert.deepEqual(profileRows([{ fieldKey: 'openedAt', fieldValue: '2026-12-22', source: 'default' }], 1).rows, [], '全空时只剩按钮，不列建档时间')
  assert.equal(profileRows(fields.map((f) => ({ ...f, fieldValue: 'x' })), 1).complete, true)
  assert.equal(profileRows(fields.map((f) => ({ ...f, fieldValue: f.fieldKey === 'nextStep' ? null : 'x' })), 1).complete, true, '「下一步」没填不算案件信息没填全')
  assert.deepEqual(PROFILE_EDIT_ORDER, ['client', 'counterparty', 'matterType', 'openedAt', 'nextStep'])
})

test('零值与旧文案：中英文案里没有「0 个」「未填写」式的说法', () => {
  for (const v of Object.values(zhProjects.next)) assert.doesNotMatch(v, /0 [个份件]|未填写|正在/)
})

test('有没有客户成员：名单完整才敢说没有，其余一律「不知道」', () => {
  const m = (over) => clientMembership({ localLoaded: true, linked: false, cloudMerged: false, clientCount: 0, ...over })
  assert.equal(m({}), false)
  assert.equal(m({ clientCount: 1 }), true)
  assert.equal(m({ clientCount: 1, localLoaded: false }), true)
  assert.equal(m({ localLoaded: false }), null, '本机名单还没加载完 / 属于别的项目')
  assert.equal(m({ linked: null }), null, '还不知道进没进案件库')
  assert.equal(m({ linked: true }), null, '云端名单没并入（在读或读失败）')
  assert.equal(m({ linked: true, cloudMerged: true }), false)
})

test('最近文件列表：主角是其中一份时不重复列它，仍补足 5 行；只有它一份时整组为空', () => {
  const f = summarizeFiles([1, 2, 3, 4, 5, 6, 7].map((n) => file(n)))
  const hero = { kind: 'file', file: f.recent[0] }
  assert.deepEqual(fileRows(f, hero).rows.map((x) => x.id), [6, 5, 4, 3, 2])
  assert.equal(fileRows(f, hero).more, true)
  const six = summarizeFiles([1, 2, 3, 4, 5, 6].map((n) => file(n)))
  assert.equal(fileRows(six, { kind: 'file', file: six.recent[0] }).more, false)
  assert.deepEqual(fileRows(f, { kind: 'task', task: task(1, '2026-12-23') }).rows.map((x) => x.id), [7, 6, 5, 4, 3])
  const one = summarizeFiles([file(1)])
  assert.deepEqual(fileRows(one, { kind: 'file', file: one.recent[0] }), { rows: [], more: false })
})

test('动态里的后台任务：没了结的才进，已结束 / 已取消的普通对话不进；交办结束了照样在', () => {
  const run = (conversationId, status, over) => ({ conversationId, status, updatedAt: '2026-12-22T01:00:00', ...over })
  const keys = (runs) => mergeActivity({ runs }).rows.map((r) => r.item.status)
  assert.deepEqual(keys([run('a', 'FINISHED'), run('b', 'CANCELLED'), run('c', null), run('d', 'RUNNING'), run('e', 'ERROR')]), ['RUNNING', 'ERROR'])
  for (const s of ['PAUSED', 'AWAITING_APPROVAL', 'AWAITING_INPUT', 'INTERRUPTED']) assert.ok(isLiveRun({ status: s }), s + ' 还没了结')
  assert.deepEqual(keys([run('f', 'FINISHED', { kind: 'assignment' })]), ['FINISHED'])
})

test('案件信息：事项类型单独在最上面，不在行里重复；没填就没有这一行', () => {
  const fields = [{ fieldKey: 'client', fieldValue: '甲' }, { fieldKey: 'matterType', fieldValue: '买卖合同纠纷' }, { fieldKey: 'openedAt', fieldValue: null }]
  const shown = profileRows(fields, 1)
  assert.deepEqual([shown.lead, shown.rows], ['matterType', ['client']])
  assert.equal(profileRows([{ fieldKey: 'matterType', fieldValue: '买卖合同纠纷' }], 1).lead, 'matterType', '只填了它也算有内容')
  assert.equal(profileRows([{ fieldKey: 'matterType', fieldValue: ' ' }, { fieldKey: 'client', fieldValue: '甲' }], 1).lead, '')
})

test('最近文件：同一分钟里的按文件名自然序升序，不倒着排；主角取排序后的第一个', () => {
  const at = (name, updatedAt, id) => file(id, { name, updatedAt })
  const s = summarizeFiles([
    at('10-附件.docx', '2026-12-20T10:00:01.5', 1), at('02-补充协议.docx', '2026-12-20T10:00:59', 2), at('01-购销合同.docx', '2026-12-20T10:00:00', 3),
    at('旧.docx', '2026-12-19T23:59:59', 4), at('新.docx', '2026-12-20T10:01:00', 5), at('03-签收单.docx', '2026-12-20T10:00:30', 6), at('04-沟通记录.docx', '2026-12-20T10:00:10', 7), at('没有时间.docx', null, 8),
  ])
  assert.deepEqual(s.recent.map((f) => f.name), ['新.docx', '01-购销合同.docx', '02-补充协议.docx', '03-签收单.docx', '04-沟通记录.docx', '10-附件.docx'])
  assert.equal(chooseHero({ tasks: [], nextStep: '', files: s.recent, access: lawyer, now: NOW }).file.name, '新.docx')
  const same = summarizeFiles(Array.from({ length: 300 }, (_, i) => at(`${i + 1}.docx`, '2026-12-20T10:00:00', 1000 - i)))
  assert.deepEqual(same.recent.map((f) => f.name), ['1.docx', '2.docx', '3.docx', '4.docx', '5.docx', '6.docx'])
  assert.equal(same.total, 300)
})
