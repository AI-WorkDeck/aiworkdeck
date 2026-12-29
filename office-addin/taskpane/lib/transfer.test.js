// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * transfer.js 回归用例（dev-board#251）：
 *   node --test office-addin/taskpane/lib/transfer.test.js
 *
 * 覆盖：quote 正常返回 / 信封 code!==0 时抛出服务端文案；createPull 幂等
 * requestId 落在服务端围栏形态内；pollUntil 到终态即返回、超时则抛错；
 * MAX_TRANSFER_BYTES 常量导出。
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import fs, { readFileSync } from 'node:fs'

import {
  fetchQuote, creditsText, createPull, saveToProject, newRequestId, pollUntil, MAX_TRANSFER_BYTES
} from './transfer.js'
import { setLang, t } from './i18n.js'

/** 与 api.test.js 同款 stub（本文件独立引用，两个测试文件互不干扰） */
function stubFetch(handler) {
  const original = globalThis.fetch
  const calls = []
  globalThis.fetch = async (url, options = {}) => {
    calls.push({ url: String(url), options })
    return handler(String(url), options)
  }
  return {
    calls,
    restore: () => {
      if (original === undefined) delete globalThis.fetch
      else globalThis.fetch = original
    }
  }
}

function jsonReply(body, ok = true, status = 200) {
  return { ok, status, json: async () => body }
}

// 服务端幂等键围栏：^[A-Fa-f0-9-]{8,64}$
const REQUEST_ID_RE = /^[A-Fa-f0-9-]{8,64}$/

test('MAX_TRANSFER_BYTES = 200MB', () => {
  assert.equal(MAX_TRANSFER_BYTES, 200 * 1024 * 1024)
})

test('newRequestId：生成的 id 落在服务端幂等键围栏形态内', () => {
  for (let i = 0; i < 5; i++) {
    assert.match(newRequestId(), REQUEST_ID_RE)
  }
})

test('newRequestId：crypto.randomUUID 不可用时回退拼接，形态仍合规', () => {
  const original = globalThis.crypto
  Object.defineProperty(globalThis, 'crypto', { value: undefined, configurable: true })
  try {
    const id = newRequestId()
    assert.match(id, REQUEST_ID_RE)
  } finally {
    Object.defineProperty(globalThis, 'crypto', { value: original, configurable: true })
  }
})

test('fetchQuote：正常返回时把 credits/balanceCents 透传', async () => {
  const f = stubFetch(() => jsonReply({ code: 0, credits: 12, balanceCents: 3400, currency: 'CNY' }))
  try {
    const q = await fetchQuote({ serverUrl: 'https://addin.example.com', token: 'awdt_x' }, 10485760)
    assert.equal(q.credits, 12)
    assert.equal(q.balanceCents, 3400)
    assert.ok(f.calls[0].url.includes('/api/mobile/transfer/quote?bytes=10485760'))
    assert.equal(f.calls[0].options.headers['X-Session-Id'], 'awdt_x')
  } finally {
    f.restore()
  }
})

test('fetchQuote：balanceCents 为空时回落 null（服务端未桥接账户）', async () => {
  const f = stubFetch(() => jsonReply({ code: 0, credits: 1, balanceCents: null, currency: 'CNY' }))
  try {
    const q = await fetchQuote({ serverUrl: 'https://addin.example.com', token: 't' }, 100)
    assert.equal(q.balanceCents, null)
  } finally {
    f.restore()
  }
})

test('信封 code!==0 时抛出服务端 message（余额不足等用户可读文案）', async () => {
  const f = stubFetch(() => jsonReply({ code: 1, message: '账户余额不足，请先充值' }))
  try {
    await assert.rejects(
      () => fetchQuote({ serverUrl: 'https://addin.example.com', token: 't' }, 100),
      (err) => {
        assert.equal(err.message, '账户余额不足，请先充值')
        return true
      }
    )
  } finally {
    f.restore()
  }
})

test('HTTP 非 2xx 时抛出可读的连接失败文案', async () => {
  const f = stubFetch(() => jsonReply({ error: 'boom' }, false, 500))
  try {
    await assert.rejects(() => fetchQuote({ serverUrl: 'https://addin.example.com', token: 't' }, 100))
  } finally {
    f.restore()
  }
})

test('地址为空时不发请求，直接抛出配置缺失错误', async () => {
  const f = stubFetch(() => jsonReply({ code: 0, credits: 1 }))
  try {
    await assert.rejects(() => fetchQuote({ serverUrl: '', token: 't' }, 100))
    assert.equal(f.calls.length, 0)
  } finally {
    f.restore()
  }
})

test('createPull：请求体带上完整参数与合规形态的 requestId', async () => {
  const f = stubFetch(() => jsonReply({ code: 0, id: 'xfer-1', credits: 3 }))
  try {
    const requestId = newRequestId()
    const result = await createPull({ serverUrl: 'https://addin.example.com', token: 't' }, {
      deviceId: 'dev-a', projectKey: '42', remoteFileId: 'f-1', fileName: 'a.docx', fileSize: 1024, requestId
    })
    assert.equal(result.id, 'xfer-1')
    assert.equal(result.credits, 3)
    const body = JSON.parse(f.calls[0].options.body)
    assert.equal(body.deviceId, 'dev-a')
    assert.equal(body.projectKey, '42')
    assert.equal(body.remoteFileId, 'f-1')
    assert.equal(body.fileName, 'a.docx')
    assert.equal(body.fileSize, 1024)
    assert.match(body.requestId, REQUEST_ID_RE)
    assert.ok(f.calls[0].url.endsWith('/api/mobile/transfer/pull'))
  } finally {
    f.restore()
  }
})

test('createPull：撞既有 requestId 时服务端幂等回既有行，客户端原样透传', async () => {
  const requestId = newRequestId()
  const f = stubFetch(() => jsonReply({ code: 0, id: 'xfer-existing', credits: 3 }))
  try {
    const first = await createPull({ serverUrl: 'https://addin.example.com', token: 't' }, {
      deviceId: 'dev-a', projectKey: '42', remoteFileId: 'f-1', fileName: 'a.docx', fileSize: 1024, requestId
    })
    const second = await createPull({ serverUrl: 'https://addin.example.com', token: 't' }, {
      deviceId: 'dev-a', projectKey: '42', remoteFileId: 'f-1', fileName: 'a.docx', fileSize: 1024, requestId
    })
    assert.deepEqual(first, second)
  } finally {
    f.restore()
  }
})

test('拉取要存进云项目：报价和建请求都带上目标项目，投送的报价不带', async () => {
  const f = stubFetch(() => jsonReply({ code: 0, id: 'xfer-1', credits: 2, currency: 'CNY' }))
  try {
    const cfg = { serverUrl: 'https://addin.example.com', token: 't' }
    await fetchQuote(cfg, 1024, 7)
    await fetchQuote(cfg, 1024)
    await createPull(cfg, {
      deviceId: 'dev-a', projectKey: '42', remoteFileId: 'f-1', fileName: 'a.docx', fileSize: 1024,
      requestId: newRequestId(), saveProjectId: 7
    })
    assert.ok(f.calls[0].url.endsWith('/quote?bytes=1024&saveProjectId=7'))
    assert.ok(f.calls[1].url.endsWith('/quote?bytes=1024'))
    assert.equal(JSON.parse(f.calls[2].options.body).saveProjectId, 7)
  } finally {
    f.restore()
  }
})

test('存不进云项目时说清原因：没有云空间、空间满了分开写，不照搬服务端的通用文案', async () => {
  for (const [reason, zh, en] of [
    ['NO_CLOUD_SPACE', /还没有开通云空间/, /no cloud storage yet/],
    ['QUOTA_FULL', /云空间已满/, /storage is full/]
  ]) {
    const f = stubFetch(() => jsonReply({ code: 1, reason, message: '请检查账务状态，扩容请联系客服' }))
    try {
      const cfg = { serverUrl: 'https://addin.example.com', token: 't' }
      setLang('zh-CN')
      await assert.rejects(fetchQuote(cfg, 1024, 7), zh)
      setLang('en-US')
      await assert.rejects(fetchQuote(cfg, 1024, 7), en)
    } finally {
      setLang('zh-CN')
      f.restore()
    }
  }
})

test('没拿到答复就用同一个编号重发，服务端明确拒绝的不重发', async () => {
  const cfg = { serverUrl: 'https://addin.example.com', token: 't' }
  const lost = [() => { throw new TypeError('Failed to fetch') }, () => jsonReply({}, false, 502)]
  const pull = { deviceId: 'dev-a', projectKey: '42', remoteFileId: 'f-1', fileName: 'a.docx', fileSize: 1, requestId: newRequestId(), saveProjectId: 7 }
  for (const send of [() => createPull(cfg, pull), () => saveToProject(cfg, 5, 7)]) {
    let n = 0
    const f = stubFetch(() => (n < 2 ? lost[n++]() : jsonReply({ code: 0, id: 5, fileId: 9, name: 'a.docx' })))
    try {
      await send()
      assert.equal(f.calls.length, 3)
      assert.equal(new Set(f.calls.map((c) => c.url + c.options.body)).size, 1)
    } finally {
      f.restore()
    }
    const refused = stubFetch(() => jsonReply({ code: 1, reason: 'QUOTA_FULL' }))
    try {
      await assert.rejects(send)
      assert.equal(refused.calls.length, 1)
    } finally {
      refused.restore()
    }
  }
})

test('云空间已满的提示写明要彻底删除、回收站里的仍占空间', () => {
  for (const [lang, re] of [['zh-CN', /彻底删除.*回收站/], ['en-US', /Permanently delete.*Recycle Bin/]]) {
    setLang(lang)
    assert.match(t('transferCloudSpaceFull'), re)
  }
  setLang('zh-CN')
})

test('面板先定目标项目再报价，存进项目用的是同一个；报价被拒时没有「确认拉取」', () => {
  const src = fs.readFileSync(new URL('../components/TransferPanel.vue', import.meta.url), 'utf8')
  assert.match(src, /const projectId = await resolvePullTarget\(\)\s+const quote = await fetchQuote\(props\.settings, file\.size, projectId\)/)
  assert.match(src, /saveProjectId: targetProjectId/)
  assert.match(src, /saveToProject\(props\.settings, id, targetProjectId\)/)
  assert.match(src, /v-else-if="pullQuoteError"[\s\S]*?v-else-if="pullQuote"[\s\S]*?confirmPull/)
})

// ==================== pollUntil ====================

test('pollUntil：fn 返回终态即停止，不再等待下一轮', async () => {
  let calls = 0
  const result = await pollUntil(async () => {
    calls += 1
    return calls >= 3 ? { status: 'DONE' } : null
  }, { intervalMs: 5, timeoutMs: 5000 })
  assert.deepEqual(result, { status: 'DONE' })
  assert.equal(calls, 3)
})

test('pollUntil：首次调用即返回终态时不等待', async () => {
  const result = await pollUntil(async () => ({ status: 'STAGED' }), { intervalMs: 5, timeoutMs: 5000 })
  assert.deepEqual(result, { status: 'STAGED' })
})

test('pollUntil：一直拿不到终态，超时抛出可读错误', async () => {
  await assert.rejects(
    () => pollUntil(async () => null, { intervalMs: 5, timeoutMs: 30 }),
    /.+/
  )
})

test('pollUntil：fn 本身抛错时原样向上抛出（不吞掉网络错误）', async () => {
  await assert.rejects(
    () => pollUntil(async () => { throw new Error('网络错误') }, { intervalMs: 5, timeoutMs: 5000 }),
    /网络错误/
  )
})

test('传输报价显示：分换算成元或美元，0.1 以下写到两位有效数字，数字按界面语言写', () => {
  assert.deepEqual([60, 1, 1.2, 0.0437, 0.178944, 0.005, 0, 100 / 3].map((c) => creditsText(c, 'en-US')),
    ['0.60', '0.01', '0.012', '0.00044', '0.0018', '0.00005', '0.00', '0.33'])
  assert.equal(creditsText(123456789, 'de-DE'), '1.234.567,89')
  for (const bad of [null, undefined, '', ' ', 'abc', false, [], NaN, Infinity, -1, 1e-19, 1e23]) assert.equal(creditsText(bad, 'en-US'), null, String(bad))
})

const quoted = async (body) => {
  const f = stubFetch(() => jsonReply({ code: 0, ...body }))
  try { return (await fetchQuote({ serverUrl: 'https://addin.example.com', token: 't' }, 100)).priceText } finally { f.restore() }
}

test('fetchQuote：价用精确价，旧服务端没有时用整分价；两样都没有就报错，不显示免费', async () => {
  const quote = (body) => quoted({ currency: 'CNY', ...body })
  assert.equal(await quote({ credits: 1, exactCents: 0.0437 }), '¥' + creditsText(0.0437))
  assert.equal(await quote({ credits: 1, exactCents: 0 }), '¥' + creditsText(0))
  assert.equal(await quote({ credits: 1 }), '¥' + creditsText(1))
  for (const none of [{ credits: null }, { credits: ' ' }, { credits: 1, exactCents: false }]) await assert.rejects(() => quote(none))
})

test('fetchQuote：币种只认这次报价带的；没有或不认识就说查不到价格，不给数字（dev-board#2827）', async () => {
  assert.equal(await quoted({ credits: 60, currency: 'CNY' }), '¥' + creditsText(60))
  assert.equal(await quoted({ credits: 60, currency: 'USD' }), '$' + creditsText(60))
  for (const currency of [undefined, null, '', 'EUR', 'cny', 'toString']) {
    await assert.rejects(() => quoted({ credits: 60, currency }), (e) => e.message === t('transferPriceUnavailable'), String(currency))
  }
})

test('传输面板：价格只用报价自己的写法，不从账户菜单拿币种；没有报价就没有确认按钮', () => {
  const read = (p) => readFileSync(new URL(p, import.meta.url), 'utf8')
  const panel = read('../components/TransferPanel.vue')
  assert.doesNotMatch(panel, /\bcurrency\b|creditsText/)
  for (const side of ['pull', 'push']) {
    assert.match(panel, new RegExp(`v-else-if="${side}Quote">\\s*<p class="quote-line">\\{\\{ t\\('transferQuoteLine', \\{ amount: ${side}Quote\\.priceText \\}\\) \\}\\}</p>\\s*<button`))
  }
  assert.equal(panel.match(/transferConfirmP(ull|ush)'/g).length, 2)
  const app = read('../App.vue')
  assert.doesNotMatch(app, /currencySign/)
})

test('传输面板：换了文件之后，上一个文件晚到的价格或错误不算数', async () => {
  const panel = readFileSync(new URL('../components/TransferPanel.vue', import.meta.url), 'utf8')
  for (const side of ['Pull', 'Push']) {
    const start = panel.indexOf(`async function load${side}Quote()`)
    const names = ['SelectedFile', 'Quote', 'QuoteLoading', 'QuoteError'].map((n) => side.toLowerCase() + n)
    const refs = names.map((_, i) => ({ value: i === 0 ? { size: 1 } : null }))
    const calls = []
    const target = { value: null }
    let asked = 0
    const load = new Function('fetchQuote', 'props', 'errorText', 't', 'resolvePullTarget', 'pullTargetProjectId', ...names,
      `return ${panel.slice(start, panel.indexOf('\n}', start) + 2)}`)(() => new Promise((resolve, reject) => calls.push({ resolve, reject })), {}, (e) => e.message, t, async () => ++asked, target, ...refs)
    const runs = [load()]
    for (const size of [2, 3]) { refs[0].value = { size }; runs.push(load()) }
    await new Promise((resolve) => setImmediate(resolve)) // 拉取要先定下目标项目才报价
    calls[0].resolve({ priceText: 'old' }); calls[1].reject(new Error('old')); await runs[0]; await runs[1]
    assert.deepEqual(refs.slice(1).map((r) => r.value), [null, true, ''], side)
    calls[2].resolve({ priceText: 'new' }); await runs[2]
    assert.deepEqual(refs.slice(1).map((r) => r.value), [{ priceText: 'new' }, false, ''], side)
    if (side === 'Pull') assert.equal(target.value, 3) // 存进去的是最后那次报价用的项目
  }
})

test('传输请求带当前界面语言，服务端的拒绝提示跟着界面走', async () => {
  const f = stubFetch(() => jsonReply({ code: 0, id: 9, credits: 1, balanceCents: 1, currency: 'CNY' }))
  const settings = { serverUrl: 'https://addin.example.com', token: 'awdt_x' }
  try {
    setLang('en-US')
    await fetchQuote(settings, 10)
    setLang('ja-JP')
    await saveToProject(settings, 9, 3)
    assert.deepEqual(f.calls.map((c) => c.options.headers['X-App-Language']), ['en-US', 'ja-JP'])
  } finally {
    f.restore()
    setLang('zh-CN')
  }
})
