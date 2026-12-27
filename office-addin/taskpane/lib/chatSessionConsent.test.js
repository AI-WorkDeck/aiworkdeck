// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * 云后端要跨境单独同意时（dev-board#2650）：
 *   node --test office-addin/taskpane/lib/chatSessionConsent.test.js
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

const store = new Map()
globalThis.localStorage = {
  getItem: (k) => (store.has(k) ? store.get(k) : null),
  setItem: (k, v) => { store.set(k, String(v)) },
  removeItem: (k) => { store.delete(k) }
}
globalThis.Office = { context: { document: { url: 'file:///C:/cases/主合同.docx' } } }
globalThis.Word = {
  run: async (cb) => cb({ document: { body: { load() {}, text: '' } }, sync: async () => {} })
}

const { activateSession, send, messages, banner, input, sendFailed, streaming, consentRequired, acceptConsent, askConsent, pickModel, modelGroups, modelCatalog, selectedModel, chooseModel, notice, useMainlandModel, consentModel, consentMainland } = await import('./chatSession.js')
const { crossBorderConsent, postDictate } = await import('./api.js')
const { t } = await import('./i18n.js')

const REFUSAL = { code: 1, kind: 'CONFLICT', reason: 'cross_border_consent_required', message: '服务端写给旧窗格的话' }
const SETTINGS = { serverUrl: 'https://cloud.example', token: 'awdt_t' }

function reply(body, status = 200) {
  return {
    ok: status < 400, status, headers: { get: () => 'application/json' },
    json: async () => body, clone() { return this }, text: async () => JSON.stringify(body)
  }
}

function backend({ agreed = false, saveFails = false, models = { models: [], defaultModel: '' } } = {}) {
  const calls = { chat: [], consent: [] }
  const state = { agreed, sse: null }
  globalThis.fetch = async (url, options = {}) => {
    url = String(url)
    if (url.includes('/api/ai/history')) return reply([])
    if (url.endsWith('/api/agent/conversations')) return reply({ conversationId: 'conv-x' })
    if (url.includes('/api/agent/connect/')) {
      return { ok: true, status: 200, body: { getReader: () => ({ read: () => new Promise((resolve) => { state.sse = resolve }) }) } }
    }
    if (url.endsWith('/api/ai/cross-border-consent')) {
      calls.consent.push(options.method || 'GET')
      if (saveFails) return reply({}, 500)
      if (options.method === 'POST') state.agreed = true
      return reply({ required: !state.agreed, applies: true, consentAt: state.agreed ? '2026-12-23T12:00:00Z' : '' })
    }
    if (url.endsWith('/api/agent/chat')) {
      calls.chat.push(JSON.parse(options.body).message)
      return reply(state.agreed ? { status: 'ok' } : REFUSAL)
    }
    if (url.endsWith('/api/ai/models')) return reply(models)
    if (url.endsWith('/api/voice/dictate')) return reply(REFUSAL)
    throw new Error(`未预期的请求: ${url}`)
  }
  return { calls, state }
}

// 留着的 SSE 连接有心跳计时器，不关掉进程不会退出
test.after(() => activateSession({ settings: { serverUrl: '', token: '' }, projectId: '' }))

test('没有同意：不再空等，出同意卡，写好的话留在输入框，没有另一条报错横幅', async () => {
  store.clear()
  const { calls } = backend()
  await activateSession({ settings: SETTINGS, projectId: 'p1' })
  input.value = '看一下第三条'
  await send()
  assert.deepEqual(calls.chat, ['看一下第三条'])
  assert.equal(consentRequired.value, true)
  assert.equal(input.value, '看一下第三条')
  assert.equal(messages.value.length, 0)
  assert.equal(streaming.value, false)
  assert.equal(banner.value, '')
  assert.equal(sendFailed.value, false)
})

test('同意后：先记下，再把同一句话发出去', async () => {
  store.clear()
  const { calls } = backend()
  await activateSession({ settings: SETTINGS, projectId: 'p2' })
  input.value = '看一下第三条'
  await send()
  assert.equal(await acceptConsent(), true)
  assert.deepEqual(calls.consent.filter((m) => m !== 'GET'), ['POST'])
  assert.deepEqual(calls.chat, ['看一下第三条', '看一下第三条'])
  assert.equal(consentRequired.value, false)
  assert.equal(input.value, '')
  assert.equal(messages.value[0].text, '看一下第三条')
})

test('没记上：卡片还在，话不发出去', async () => {
  store.clear()
  const { calls } = backend({ saveFails: true })
  await activateSession({ settings: SETTINGS, projectId: 'p3' })
  input.value = '看一下第三条'
  await send()
  assert.equal(await acceptConsent(), false)
  assert.equal(consentRequired.value, true)
  assert.equal(calls.chat.length, 1)
  assert.equal(input.value, '看一下第三条')
})

test('换账户或项目：上一个人的同意卡不留下', async () => {
  store.clear()
  backend()
  await activateSession({ settings: SETTINGS, projectId: 'p4' })
  input.value = 'x'
  await send()
  assert.equal(consentRequired.value, true)
  await activateSession({ settings: { ...SETTINGS, token: 'awdt_other' }, projectId: 'p4' })
  assert.equal(consentRequired.value, false)
})

test('任务跑到一半撤回：气泡说清楚，同时出卡', async () => {
  store.clear()
  const { state } = backend({ agreed: true })
  await activateSession({ settings: SETTINGS, projectId: 'p5' })
  input.value = '改完全文'
  await send()
  state.sse({ done: false, value: new TextEncoder().encode(`event: error\ndata: ${JSON.stringify(REFUSAL)}\n\n`) })
  await new Promise((r) => setTimeout(r, 20))
  assert.equal(consentRequired.value, true)
  assert.equal(messages.value.at(-1).error, t('consentCardTitle'))
  assert.equal(streaming.value, false)
})

test('插话被拒：那句话回到输入框，正在跑的回合不受影响，同意后接着发', async () => {
  store.clear()
  const { calls, state } = backend({ agreed: true })
  await activateSession({ settings: SETTINGS, projectId: 'p6' })
  input.value = '改完全文'
  await send()
  state.agreed = false
  input.value = '只改第三条'
  await send()
  state.sse({ done: false, value: new TextEncoder().encode(`event: error\ndata: ${JSON.stringify({ ...REFUSAL, refused: true })}\n\n`) })
  await new Promise((r) => setTimeout(r, 20))
  assert.equal(streaming.value, true)
  assert.equal(consentRequired.value, true)
  assert.equal(input.value, '只改第三条')
  assert.equal(messages.value.some((m) => m.steer), false)
  await acceptConsent()
  assert.deepEqual(calls.chat, ['改完全文', '只改第三条', '只改第三条'])
})

test('等回包时换了账户：不替后一个人发草稿，也不把前一个人的话和卡片带过去', async () => {
  store.clear()
  backend()
  await activateSession({ settings: SETTINGS, projectId: 'p7' })
  input.value = 'A 的问题'
  await send()
  const before = globalThis.fetch
  let release
  globalThis.fetch = (url, o) => String(url).endsWith('/api/ai/cross-border-consent') ? new Promise((r) => { release = r }) : before(url, o)
  const pending = acceptConsent()
  while (!release) await new Promise((r) => setTimeout(r, 1))
  const next = backend({ agreed: true })
  await activateSession({ settings: { ...SETTINGS, token: 'awdt_b' }, projectId: 'p7' })
  input.value = 'B 没写完'
  release(reply({ required: false, applies: true, consentAt: 'x' }))
  await pending
  assert.deepEqual(next.calls.chat, [])
  assert.equal(input.value, 'B 没写完')

  backend()
  await activateSession({ settings: { ...SETTINGS, token: 'awdt_c' }, projectId: 'p7' })
  const chat = globalThis.fetch
  globalThis.fetch = (url, o) => String(url).endsWith('/api/agent/chat') ? new Promise((r) => { release = r }) : chat(url, o)
  input.value = 'C 的问题'
  const sending = send()
  await new Promise((r) => setTimeout(r, 20))
  backend({ agreed: true })
  await activateSession({ settings: { ...SETTINGS, token: 'awdt_d' }, projectId: 'p7' })
  release(reply(REFUSAL))
  await sending
  assert.equal(consentRequired.value, false)
  assert.equal(input.value, '')
})

test('等着读文档时换了账户（settings 原地改）：前一个人的话不发出去', async () => {
  store.clear()
  const settings = { ...SETTINGS }
  const { calls } = backend()
  await activateSession({ settings, projectId: 'p9' })
  input.value = 'A 的问题'
  await send()
  let read
  const word = globalThis.Word
  globalThis.Word = { run: (cb) => new Promise((r) => { read = () => r(word.run(cb)) }) }
  const pending = acceptConsent()
  for (let i = 0; i < 50 && !read; i++) await new Promise((r) => setTimeout(r, 5))
  settings.token = 'awdt_b'
  globalThis.Word = word
  read()
  await pending
  assert.equal(calls.chat.length, 1)
  await activateSession({ settings, projectId: 'p9' })
})

test('问题卡作答被拒：出卡，同意后原样再发；插话被拒时已在写下一句：草稿不动，插话照样补发', async () => {
  store.clear()
  const { calls, state } = backend()
  await activateSession({ settings: SETTINGS, projectId: 'p10' })
  await send('{"answer":1}', { displayText: '选第一项' })
  assert.equal(consentRequired.value, true)
  await acceptConsent()
  assert.deepEqual(calls.chat, ['{"answer":1}', '{"answer":1}'])
  assert.equal(messages.value.filter((m) => m.role === 'user').length, 1)

  state.agreed = false
  input.value = '只改第三条'
  const steering = send()
  input.value = '下一句草稿'
  await steering
  assert.equal(messages.value.some((m) => m.steer && m.text === '只改第三条'), true)
  // 原来那一轮随后也在下一步被拦：等着补发的插话不能丢
  state.sse({ done: false, value: new TextEncoder().encode(`event: error\ndata: ${JSON.stringify(REFUSAL)}\n\n`) })
  await new Promise((r) => setTimeout(r, 20))
  assert.equal(streaming.value, false)
  await acceptConsent()
  assert.equal(calls.chat.at(-1), '只改第三条')
  assert.equal(input.value, '下一句草稿')
})

test('听写要同意：接着转写，不把输入框里没写完的话发出去', async () => {
  store.clear()
  const { calls } = backend()
  await activateSession({ settings: SETTINGS, projectId: 'p8' })
  input.value = '写了一半'
  let retried = 0
  askConsent(async () => { retried++ })
  await acceptConsent()
  assert.equal(retried, 1)
  assert.deepEqual(calls.chat, [])
  assert.equal(input.value, '写了一半')
})

test('模型标记：没有名单不分组；选可能离开的先问，同意后才换；也可以改用内地模型', async () => {
  store.clear()
  const served = { models: [], defaultModel: 'a' }
  const { calls, state } = backend({ models: served })
  await activateSession({ settings: SETTINGS, projectId: 'p11' })
  await new Promise((r) => setTimeout(r, 5))
  modelCatalog.value = { models: [{ id: 'a', name: 'A' }], defaultModel: 'a' }
  assert.deepEqual(modelGroups.value.map((g) => [g.title, g.models.length]), [['', 1]])
  modelCatalog.value = { models: [{ id: 'a', name: 'A', mainland: true }, { id: 'b', name: 'B', mainland: false }, { id: 'c', name: 'C' }], defaultModel: 'a' }
  served.models = modelCatalog.value.models
  assert.deepEqual(modelGroups.value.map((g) => [g.key, g.models.map((m) => m.id)]), [['stay', ['a']], ['leave', ['b', 'c']]])
  await pickModel('a')
  assert.equal(selectedModel.value, 'a')
  assert.equal(consentRequired.value, false)
  input.value = '写好的话'
  await pickModel('b')
  assert.equal(selectedModel.value, 'a')
  assert.equal(consentRequired.value, true)
  assert.equal(consentModel.value.name, 'B')
  consentMainland.value = { id: 'a', name: 'A' }
  await useMainlandModel()
  assert.equal(consentRequired.value, false)
  assert.equal(selectedModel.value, 'a')
  await pickModel('b')
  await acceptConsent()
  assert.equal(selectedModel.value, 'b')
  assert.equal(input.value, '写好的话')
  assert.deepEqual(calls.chat, [])
  state.agreed = true
  await pickModel('c')
  assert.equal(selectedModel.value, 'c')
  await pickModel('')
})

test('dev-board#2863：卡片出来后改用了自己的 AI 账户，再点「改用内地模型」：不把官方名单里的模型写进去，也不替他发话', async () => {
  store.clear()
  const own = { models: [{ id: 'deepseek-v4-pro', name: 'DeepSeek V4 Pro' }], defaultModel: 'deepseek-v4-pro', priceDisplay: { channel: 'byok' } }
  const official = { models: [{ id: 'a', name: 'A', mainland: true }], defaultModel: 'a', priceDisplay: { channel: 'platform' } }
  for (const [project, models] of [['p12', own], ['p13', official]]) {
    const { calls, state } = backend({ models })
    await activateSession({ settings: SETTINGS, projectId: project })
    await new Promise((r) => setTimeout(r, 5))
    await pickModel('')
    modelCatalog.value = official   // 名单是切换之前拉的
    input.value = '看一下第三条'
    await send()
    assert.equal(consentRequired.value, true)
    consentMainland.value = { id: 'a', name: 'A' }
    state.agreed = true   // 换成留在内地的模型之后，后端不再拦
    await useMainlandModel()
    assert.equal(consentRequired.value, false)
    if (models === own) {
      assert.equal(selectedModel.value, '')
      assert.deepEqual(modelCatalog.value, own)
      assert.deepEqual(calls.chat, ['看一下第三条'])
      assert.equal(input.value, '看一下第三条')
    } else {
      assert.equal(selectedModel.value, 'a', '还在用官方 AI：照旧换过去并重发')
      assert.equal(calls.chat.length, 2)
    }
  }
  await pickModel('')
})

// 以下几条由 #2723 的独立复核带来：出卡之后换成自己的 AI 账户，两个按钮都不能再写回官方模型
const OFFICIAL = { models: [{ id: 'official-away', name: 'Away', mainland: false }, { id: 'official-local', name: 'Local', mainland: true }], defaultModel: 'official-local', priceDisplay: { channel: 'platform' } }
const OWN = { models: [{ id: 'own/model', name: 'Own' }], defaultModel: 'own/model', priceDisplay: { channel: 'byok' } }

async function officialModelCard(project, settings = SETTINGS) {
  store.clear()
  const served = { models: OFFICIAL.models, defaultModel: OFFICIAL.defaultModel, priceDisplay: OFFICIAL.priceDisplay }
  const back = backend({ models: served })
  await activateSession({ settings, projectId: project })
  await new Promise((r) => setTimeout(r, 5))
  chooseModel('')
  await pickModel('official-away')
  await new Promise((r) => setTimeout(r, 5))
  assert.equal(consentRequired.value, true)
  consentMainland.value = { id: 'official-local', name: 'Local' }
  return { ...back, served }
}

for (const [name, press] of [['改用内地模型', useMainlandModel], ['同意并继续', acceptConsent]]) {
  test(`「${name}」：窗格已经拿到自己账户的清单，旧卡当场收掉，再点也不改模型`, async () => {
    const { calls } = await officialModelCard('v1' + name)
    modelCatalog.value = OWN
    assert.equal(consentRequired.value, false)
    chooseModel('own/model')
    await press()
    assert.equal(selectedModel.value, 'own/model')
    assert.deepEqual(calls.consent.filter((m) => m === 'POST'), [])
    chooseModel('')
  })

  test(`「${name}」：桌面端换了账户而窗格还不知道，点的时候才发现：收卡、说明，不改模型`, async () => {
    const { calls, served } = await officialModelCard('v2' + name)
    Object.assign(served, OWN)
    await press()
    assert.equal(consentRequired.value, false)
    assert.equal(selectedModel.value, '')
    assert.equal(notice.value, t('consentCardOutdated'))
    assert.deepEqual(calls.consent.filter((m) => m === 'POST'), [])
  })

  test(`「${name}」：还是官方 AI，但要换的模型已经不在清单里：不写进去`, async () => {
    const { served } = await officialModelCard('v3' + name)
    served.models = [{ id: 'official-new', name: 'New', mainland: true }]
    await press()
    assert.equal(consentRequired.value, false)
    assert.equal(selectedModel.value, '')
  })
}

// 第二轮复核的两条复现：点旧卡时没拿到「这一次」的清单，就不能拿手上的旧清单放行
for (const [name, press] of [['改用内地模型', useMainlandModel], ['同意并继续', acceptConsent]]) {
  test(`「${name}」：桌面端已换成自己的账户，核对清单时 503：不改模型、不记同意、不接着做，卡片留着并说可以再点`, async (tc) => {
    const { calls, served } = await officialModelCard('r1' + name)
    chooseModel('official-away')
    Object.assign(served, OWN)
    const through = globalThis.fetch
    tc.after(() => { globalThis.fetch = through; chooseModel('') })
    globalThis.fetch = (url, o) => String(url).endsWith('/api/ai/models') ? Promise.resolve(reply({}, 503)) : through(url, o)
    const before = JSON.stringify([...store])
    await press()
    assert.equal(JSON.stringify([...store]), before, '没核对上就不能把官方模型写进 awd_addin_model')
    assert.equal(selectedModel.value, 'official-away')
    assert.deepEqual(calls.consent.filter((m) => m === 'POST'), [])
    assert.equal(consentRequired.value, true)
    assert.equal(notice.value, t('consentCheckFailed'))
    // 网络好了再点一次：这回拿到新清单，知道卡已经过时
    globalThis.fetch = through
    await press()
    assert.equal(consentRequired.value, false)
    assert.equal(selectedModel.value, 'official-away')
    assert.equal(notice.value, t('consentCardOutdated'))
  })

  test(`「${name}」：双击，第一份清单被第二份取代：不拿旧清单放行，等第二份回来收卡`, async (tc) => {
    const { calls } = await officialModelCard('r2' + name)
    chooseModel('official-away')
    const through = globalThis.fetch
    tc.after(() => { globalThis.fetch = through; chooseModel('') })
    const releases = []
    globalThis.fetch = (url, o) => String(url).endsWith('/api/ai/models') ? new Promise((r) => releases.push(r)) : through(url, o)
    const first = press()
    const second = press()
    await new Promise((r) => setTimeout(r, 5))
    assert.equal(releases.length, 2)
    releases[0](reply(OWN))
    await first
    assert.equal(selectedModel.value, 'official-away', '被取代的那次不能放行')
    assert.equal(store.get('awd_addin_model'), 'official-away')
    releases[1](reply(OWN))
    await second
    assert.equal(selectedModel.value, 'official-away')
    assert.equal(store.get('awd_addin_model'), 'official-away')
    assert.deepEqual(calls.consent.filter((m) => m === 'POST'), [])
    assert.equal(consentRequired.value, false)
    assert.equal(notice.value, t('consentCardOutdated'))
  })

  test(`「${name}」：核对途中连接变了：这次不算，卡片留着可以再点`, async (tc) => {
    const settings = { ...SETTINGS }
    const { calls } = await officialModelCard('r3' + name, settings)
    const through = globalThis.fetch
    tc.after(() => { globalThis.fetch = through; chooseModel('') })
    let release
    globalThis.fetch = (url, o) => String(url).endsWith('/api/ai/models') ? new Promise((r) => { release = r }) : through(url, o)
    const pressing = press()
    await new Promise((r) => setTimeout(r, 5))
    settings.token = 'awdt_other'
    release(reply(OFFICIAL))
    await pressing
    assert.equal(selectedModel.value, '')
    assert.deepEqual(calls.consent.filter((m) => m === 'POST'), [])
    assert.equal(consentRequired.value, true)
    assert.equal(notice.value, t('consentCheckFailed'))
  })
}

test('同意卡：一次点击没走完之前，两个按钮都点不了；走完（哪怕出错）才恢复', async () => {
  const sfc = readFileSync(new URL('../components/ConsentCard.vue', import.meta.url), 'utf8')
  const buttons = [...sfc.matchAll(/<button[^>]*class="consent-accept[^>]*>/g)].map((m) => m[0])
  assert.equal(buttons.length, 2)
  const handlers = buttons.map((b) => {
    assert.match(b, /:disabled="busy"/)
    return b.match(/@click="(\w+)"/)[1]
  })
  const body = sfc.match(/<script setup>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm, '')
  for (const name of handlers) {
    let settle
    const runs = []
    const wait = (which) => () => { runs.push(which); return new Promise((resolve, reject) => { settle = { resolve, reject } }) }
    const card = new Function('ref', 'acceptConsent', 'useMainlandModel', `${body}; return { ${[...new Set(handlers)].join(', ')}, busy }`)(
      (value) => ({ value }), wait('accept'), wait('mainland'))
    const pressed = card[name]()
    assert.equal(card.busy.value, true, name)
    for (const other of handlers) card[other]()
    assert.equal(runs.length, 1, `${name}：没走完之前再点哪个都不算`)
    settle.resolve(true)
    await pressed
    assert.equal(card.busy.value, false)
    const failing = card[name]()
    settle.reject(new Error('x'))
    await failing.catch(() => {})
    assert.equal(card.busy.value, false)
  }
})

test('用自己的账户、官方做图这一次要同意：清单没变，同意后同一个回答原样再发一次', async () => {
  store.clear()
  const { calls } = backend({ models: OWN })
  await activateSession({ settings: SETTINGS, projectId: 'v4' })
  await new Promise((r) => setTimeout(r, 5))
  const answer = '<ask_user_answer id="q1">用官方 AI 这一次</ask_user_answer>'
  await send(answer, { displayText: '用官方 AI 这一次' })
  assert.equal(consentRequired.value, true)
  await acceptConsent()
  assert.deepEqual(calls.chat, [answer, answer])
})

test('听写被拒带着原因；旧后端没有这个端点时不出入口', async () => {
  backend()
  await assert.rejects(postDictate(SETTINGS, { audioBase64: 'AA==', format: 'wav', durationMs: 900 }),
    (e) => e.reason === 'cross_border_consent_required')
  globalThis.fetch = async () => reply({}, 404)
  assert.equal(await crossBorderConsent(SETTINGS), null)
  globalThis.fetch = async () => reply({ required: false, consentAt: '' })
  assert.equal(await crossBorderConsent(SETTINGS), null)
})
