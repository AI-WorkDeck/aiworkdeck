// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// 修订署名的取数层（utils/editorAuthor.js）。
//
// 病灶（v0.44.1 真机）：引擎对空作者有自己的兜底——zh-CN 语言包里就是「未知作者」。
// 宿主原来只读 uni 本地缓存里的登录用户（utils/auth.js 的 getCurrentUser），而桌面端
// local-mode 免登**从不写那个键**（saveSession 只在登录页调用），于是整机没登录过的
// 安装上，用户自己的每一条修订（手打、工具栏、查找替换）都署「未知作者」。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { pickAuthorName, createAuthorNameResolver } from '../../src/utils/editorAuthor.js'

test('pickAuthorName 只认展示字段，且不回落 username（Spec §6）', () => {
  assert.equal(pickAuthorName({ displayName: '陆知微' }), '陆知微')
  assert.equal(pickAuthorName({ nickname: '小韩' }), '小韩')
  assert.equal(pickAuthorName({ name: '老陆' }), '老陆')
  // username 是 `u`+随机串，落进修订就是永久的——宁可空着让引擎兜底
  assert.equal(pickAuthorName({ username: 'u8f3a91' }), '')
  assert.equal(pickAuthorName({ displayName: '   ' }), '')
  assert.equal(pickAuthorName(null, undefined, ''), '')
  // 多个来源：先到先得（本地缓存优先于远端）
  assert.equal(pickAuthorName({ displayName: '缓存' }, { displayName: '远端' }), '缓存')
  assert.equal(pickAuthorName(null, { displayName: '远端' }), '远端')
})

test('缓存里有名字：先同步用缓存，但每个进程仍问一次后端，后端的名字为准（dev-board#1968）', async () => {
  // 真机：网站/另一台设备改了昵称，本地 checkba_user 里还是旧名，重启也不变，修订一直署旧名
  let fetched = 0
  const r = createAuthorNameResolver({
    readCached: () => ({ displayName: '陆知微旧名' }),
    fetchRemote: async () => { fetched++; return { displayName: '陆知微' } },
  })
  assert.equal(r.current(), '陆知微旧名', '后端回来之前同步取先用缓存')
  assert.equal(await r.resolve(), '陆知微')
  assert.equal(r.current(), '陆知微')
  assert.equal(await r.resolve(), '陆知微')
  assert.equal(fetched, 1, '一个进程内只问一次')
})

test('后端只给免登占位名时，不用它盖掉缓存里的真名', async () => {
  const r = createAuthorNameResolver({
    readCached: () => ({ displayName: '陆知微' }),
    fetchRemote: async () => ({ displayName: 'Local user' }),
  })
  assert.equal(await r.resolve(), '陆知微')
})

test('缓存里有名字、后端读不到：仍用缓存', async () => {
  const r = createAuthorNameResolver({
    readCached: () => ({ displayName: '陆知微' }),
    fetchRemote: async () => { throw new Error('offline') },
  })
  assert.equal(await r.resolve(), '陆知微')
})

test('缓存里没有名字：问一次后端，之后 current() 同步就能拿到', async () => {
  let fetched = 0
  const r = createAuthorNameResolver({
    readCached: () => null,
    fetchRemote: async () => { fetched++; return { displayName: '本机用户' } },
  })
  assert.equal(r.current(), '', '解析之前只能是空串——不许编造名字')
  assert.equal(await r.resolve(), '本机用户')
  assert.equal(r.current(), '本机用户')
  assert.equal(await r.resolve(), '本机用户')
  assert.equal(fetched, 1, '一个进程内只问一次')
})

test('并发 resolve 只发一次请求（单飞）', async () => {
  let fetched = 0
  let release = null
  const r = createAuthorNameResolver({
    readCached: () => null,
    fetchRemote: () => { fetched++; return new Promise((res) => { release = () => res({ displayName: '甲' }) }) },
  })
  const a = r.resolve()
  const b = r.resolve()
  await new Promise((res) => setTimeout(res, 0))   // fetchRemote 在微任务里才被调到
  release()
  assert.deepEqual(await Promise.all([a, b]), ['甲', '甲'])
  assert.equal(fetched, 1)
})

test('后端读不到（未登录 / 老后端 / 网络错）不抛、不重试：署名退回引擎兜底', async () => {
  let fetched = 0
  const r = createAuthorNameResolver({
    readCached: () => null,
    fetchRemote: async () => { fetched++; throw new Error('401') },
  })
  assert.equal(await r.resolve(), '')
  assert.equal(await r.resolve(), '', '失败后不再打网络——署名拿不到不值得反复重试')
  assert.equal(fetched, 1)
})

test('「修订与批注署名」设了就优先于昵称；清空回落昵称；refresh 后重新问后端', async () => {
  let override = ''
  let remoteName = '陆知微'
  let fetched = 0
  const r = createAuthorNameResolver({
    readCached: () => null,
    fetchRemote: async () => { fetched++; return { displayName: remoteName } },
    readOverride: () => override,
  })
  assert.equal(await r.resolve(), '陆知微')
  override = '  承办律师  '
  assert.equal(r.current(), '承办律师')
  assert.equal(await r.resolve(), '承办律师')
  override = ''
  assert.equal(r.current(), '陆知微')
  // 改了昵称：refresh 丢掉旧的远端值，下一次 resolve 重新问
  remoteName = '周律师'
  r.refresh()
  assert.equal(await r.resolve(), '周律师')
  assert.equal(fetched, 2)
})

// QA N6 (rc-0.94.0): a signed-in account's redline author was its masked email ("l*****@…"),
// which every recipient of the document sees. Lead decision 2026-12-08: author = the profile
// display name, never an email or phone, masked or not; with no name, ask once (D8 prompt).
test('masked or plain email / phone is never a redline author; the next real name wins', async () => {
  const { needsAuthorPrompt } = await import('../../src/utils/editorAuthor.js')
  for (const id of [
    'l*****@gmail.com', 'lu.zhiwei@example.com', '138****1234', '+86 138 0013 8000', '13800138000',
    '\uff11\uff13\uff18\uff10\uff10\uff10\uff10\uff11\uff12\uff13\uff14',
    '\u0660\u0661\u0662\u0663\u0664\u0665\u0666\u0667\u0668\u0669',
    '\u06f0\u06f1\u06f2\u06f3\u06f4\u06f5\u06f6\u06f7\u06f8\u06f9',
    '\u0966\u0967\u0968\u0969\u096a\u096b\u096c\u096d\u096e\u096f',
    '\u0e51\u0e52\u0e53\u0e54\u0e55\u0e56\u0e57\u0e58',
    '13800001234\u0085',
  ]) {
    assert.equal(pickAuthorName({ displayName: id }), '', id)
    assert.equal(needsAuthorPrompt({ override: '', resolvedName: pickAuthorName({ displayName: id }), dismissed: false }), true, id)
  }
  assert.equal(pickAuthorName({ displayName: 'l*****@gmail.com', nickname: '陆知微' }), '陆知微')
  assert.equal(pickAuthorName({ displayName: '138****1234' }, { displayName: 'Lu Zhiwei' }), 'Lu Zhiwei')
  // real names that merely contain digits or symbols stay
  for (const name of ['陆知微', 'Lu Zhiwei', '承办律师 3 组', 'K&L 团队', 'Agent 007']) assert.equal(pickAuthorName({ displayName: name }), name)
})
