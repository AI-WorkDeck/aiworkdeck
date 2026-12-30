// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * api.js 里两条匿名登录端点的人机验证回归用例。
 *   node --test office-addin/taskpane/lib/api.test.js
 *
 * 背景（dev-board#88）：官网给 `/api/auth/sms-login/send-code` 加了人机验证之后，
 * `verifyCaptcha` 排在发短信之前，不带 token 一律 403。桌面端与移动端都补了控件，
 * **插件端整条链却从头到尾没有这个参数**——`postAccountLoginSendCode` 只发 `{phone}`，
 * 任务窗格里也没有任何控件。用户点「获取验证码」永远只拿到
 * 「请先完成安全验证后再试」，滑块一次都没出现过，看起来像「插件形态不支持验证码」。
 *
 * 下面第一条用例就是那个病灶的还原：把 token 从请求体里拿掉就会转红。
 */
import test from 'node:test'
import assert from 'node:assert/strict'

import {
  getAccountLoginCaptchaConfig,
  postAccountLogin,
  postAccountPasswordOperation,
  postAccountLoginChallenge,
  postAccountLoginSendCode,
  postAccountLoginSendEmailCode,
  fetchMobileDevices, createProjectFile, discardProjectFile,
  ensureAddinDefaultProject,
  postPaneHeartbeat,
  sendPaneBye,
  postOfficeResult,
  postDictate,
  uploadRelayDocument,
} from './api.js'
import { t } from './i18n.js'

/** 替换 globalThis.fetch，返回 {calls, restore} */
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
    },
  }
}

function jsonReply(body, ok = true, status = 200) {
  return { ok, status, json: async () => body }
}

test('兼容验证使用匿名桥并保留账号与用途绑定', async () => {
  const f = stubFetch(() => jsonReply({ code: 0, data: { id: 'challenge', image: 'data:image/png;base64,test' } }))
  try {
    const result = await postAccountLoginChallenge({ serverUrl: 'https://addin.example.com' }, { phone: '13800138000', purpose: 'reset' })
    assert.equal(result.id, 'challenge')
    assert.equal(f.calls[0].url, 'https://addin.example.com/api/auth/account-login/captcha-challenge')
    assert.deepEqual(JSON.parse(f.calls[0].options.body), { phone: '13800138000', purpose: 'reset' })
  } finally { f.restore() }
})

test('兼容验证网络故障与验证拒绝保留不同错误', async () => {
  let f = stubFetch(() => { throw new Error('synthetic network failure') })
  try {
    await assert.rejects(postAccountLoginChallenge({ serverUrl: 'https://addin.example.com' }, {}), /后端|Backend/i)
  } finally { f.restore() }
  f = stubFetch(() => jsonReply({ code: 1, message: '安全验证失败，请更换图片后重试' }))
  try {
    await assert.rejects(postAccountLoginChallenge({ serverUrl: 'https://addin.example.com' }, {}), /安全验证失败/)
  } finally { f.restore() }
})

test('发验证码把人机验证 token 带进请求体——不带的话官网恒 403', async () => {
  const f = stubFetch(() => jsonReply({ code: 0, data: { sent: true } }))
  try {
    await postAccountLoginSendCode({ serverUrl: 'https://addin.example.com' }, '13800138000', 'verify-param')
    assert.equal(f.calls.length, 1)
    const body = JSON.parse(f.calls[0].options.body)
    assert.equal(body.phone, '13800138000')
    assert.equal(body.captchaToken, 'verify-param')
  } finally {
    f.restore()
  }
})

test('手机号与 token 都去掉首尾空白后再出站', async () => {
  const f = stubFetch(() => jsonReply({ code: 0, data: { sent: true } }))
  try {
    await postAccountLoginSendCode({ serverUrl: 'https://addin.example.com' }, '  13800138000 ', '  tok  ')
    const body = JSON.parse(f.calls[0].options.body)
    assert.equal(body.phone, '13800138000')
    assert.equal(body.captchaToken, 'tok')
  } finally {
    f.restore()
  }
})

test('官网未启用人机验证时不传 token，请求体里仍有该字段（空串）', async () => {
  const f = stubFetch(() => jsonReply({ code: 0, data: { sent: true } }))
  try {
    await postAccountLoginSendCode({ serverUrl: 'https://addin.example.com' }, '13800138000')
    const body = JSON.parse(f.calls[0].options.body)
    assert.equal(body.captchaToken, '')
  } finally {
    f.restore()
  }
})

// ==================== 邮箱验证码（国际站主路径，dev-board#695） ====================
//
// 国际站的邮箱验证码注册建出来的账号 passwordHash 是空串（压根没有口令），口令注册也已关掉。
// 缺了这条凭据形状，那批用户在官网注册完就再也登不进插件——邮箱+口令那条路对他们无效。

test('邮箱发码：请求体带 email 与人机验证 token，且不混进 phone 字段', async () => {
  const f = stubFetch(() => jsonReply({ code: 0, data: { sent: true } }))
  try {
    await postAccountLoginSendEmailCode(
      { serverUrl: 'https://addin.example.com' }, '  hi@example.com ', ' tok-mail ')
    assert.equal(f.calls.length, 1)
    assert.ok(f.calls[0].url.endsWith('/api/auth/account-login/send-code'))
    const body = JSON.parse(f.calls[0].options.body)
    assert.equal(body.email, 'hi@example.com')
    assert.equal(body.captchaToken, 'tok-mail')
    // 后端 phone 优先：混着送两个字段会让「用户填了哪个」的判定变得含糊
    assert.equal(body.phone, undefined)
  } finally {
    f.restore()
  }
})

test('邮箱发码：官网未启用人机验证时 token 字段仍在（空串）', async () => {
  const f = stubFetch(() => jsonReply({ code: 0, data: { sent: true } }))
  try {
    await postAccountLoginSendEmailCode({ serverUrl: 'https://addin.example.com' }, 'hi@example.com')
    const body = JSON.parse(f.calls[0].options.body)
    assert.equal(body.captchaToken, '')
  } finally {
    f.restore()
  }
})

test('邮箱验证码登录：{email, code} 原样送出，换回 awdt_ 令牌', async () => {
  const f = stubFetch(() => jsonReply({ code: 0, data: { token: 'awdt_mail', userId: 9 } }))
  try {
    const token = await postAccountLogin(
      { serverUrl: 'https://addin.example.com' }, { email: 'hi@example.com', code: '123456' })
    assert.equal(token, 'awdt_mail')
    const body = JSON.parse(f.calls[0].options.body)
    assert.equal(body.email, 'hi@example.com')
    assert.equal(body.code, '123456')
    assert.equal(body.password, undefined)
  } finally {
    f.restore()
  }
})

test('邮箱发码失败：服务端文案原样透传（用户据此才知道该改用手机号）', async () => {
  const f = stubFetch(() => jsonReply(
    { code: 1, message: '当前站点不支持邮箱方式，请改用手机号' }, true, 200))
  try {
    await assert.rejects(
      () => postAccountLoginSendEmailCode({ serverUrl: 'https://addin.example.com' }, 'hi@example.com', 'tok'),
      /当前站点不支持邮箱方式/)
  } finally {
    f.restore()
  }
})

test('取控件参数走匿名端点，不带 X-Session-Id（云后端登录前根本没有会话）', async () => {
  const f = stubFetch(() => jsonReply({ code: 0, data: { provider: 'aliyun', sceneId: 's1', prefix: 'p1' } }))
  try {
    const config = await getAccountLoginCaptchaConfig({ serverUrl: 'https://addin.example.com' })
    assert.equal(config.provider, 'aliyun')
    assert.equal(config.sceneId, 's1')
    assert.ok(f.calls[0].url.endsWith('/api/auth/account-login/captcha-config'))
    const headers = f.calls[0].options.headers || {}
    assert.equal(headers['X-Session-Id'], undefined)
  } finally {
    f.restore()
  }
})

test('老版本云后端没有该端点时静默降级成「未启用」，不把登录卡死', async () => {
  const f = stubFetch(() => jsonReply({ error: 'not found' }, false, 404))
  try {
    const config = await getAccountLoginCaptchaConfig({ serverUrl: 'https://addin.example.com' })
    assert.equal(config.provider, null)
  } finally {
    f.restore()
  }
})

test('网络直接抛错也降级成「未启用」，不外溢异常', async () => {
  const f = stubFetch(() => { throw new Error('offline') })
  try {
    const config = await getAccountLoginCaptchaConfig({ serverUrl: 'https://addin.example.com' })
    assert.equal(config.provider, null)
  } finally {
    f.restore()
  }
})

test('后端地址为空时不发请求，直接当未启用', async () => {
  const f = stubFetch(() => jsonReply({ code: 0, data: { provider: 'aliyun' } }))
  try {
    const config = await getAccountLoginCaptchaConfig({ serverUrl: '' })
    assert.equal(config.provider, null)
    assert.equal(f.calls.length, 0)
  } finally {
    f.restore()
  }
})

// ==================== fetchMobileDevices（dev-board#250）====================

test('fetchMobileDevices：正常返回数组时原样透传，带上会话头', async () => {
  const devices = [{ deviceId: 'dev-a', deviceName: 'Mac', online: true, projects: [{ key: '42', name: '某项目' }] }]
  const f = stubFetch(() => jsonReply(devices))
  try {
    const result = await fetchMobileDevices({ serverUrl: 'https://addin.example.com', token: 'awdt_xxx' })
    assert.deepEqual(result, devices)
    assert.ok(f.calls[0].url.endsWith('/api/mobile/devices'))
    assert.equal(f.calls[0].options.headers['X-Session-Id'], 'awdt_xxx')
  } finally {
    f.restore()
  }
})

test('fetchMobileDevices：旧后端 404 静默降级为 null', async () => {
  const f = stubFetch(() => jsonReply({ error: 'not found' }, false, 404))
  try {
    const result = await fetchMobileDevices({ serverUrl: 'https://addin.example.com', token: 'awdt_xxx' })
    assert.equal(result, null)
  } finally {
    f.restore()
  }
})

test('fetchMobileDevices：响应非数组或网络异常也一律降级为 null', async () => {
  const f = stubFetch(() => jsonReply({ code: 0 }))
  try {
    assert.equal(await fetchMobileDevices({ serverUrl: 'https://addin.example.com', token: 'awdt_xxx' }), null)
  } finally {
    f.restore()
  }

  const f2 = stubFetch(() => { throw new Error('offline') })
  try {
    assert.equal(await fetchMobileDevices({ serverUrl: 'https://addin.example.com', token: 'awdt_xxx' }), null)
  } finally {
    f2.restore()
  }
})

test('fetchMobileDevices：没有 token 或地址时不发请求，直接返回 null', async () => {
  const f = stubFetch(() => jsonReply([]))
  try {
    assert.equal(await fetchMobileDevices({ serverUrl: '', token: 'awdt_xxx' }), null)
    assert.equal(await fetchMobileDevices({ serverUrl: 'https://addin.example.com', token: '' }), null)
    assert.equal(f.calls.length, 0)
  } finally {
    f.restore()
  }
})

// ---- 窗格心跳与告别（dev-board#717） ----

/** 替换 globalThis.navigator（Node 22 自带一个只有 getter 的 navigator，可重定义） */
function stubNavigator(value) {
  const original = Object.getOwnPropertyDescriptor(globalThis, 'navigator')
  Object.defineProperty(globalThis, 'navigator', { value, configurable: true, writable: true })
  return () => {
    if (original) Object.defineProperty(globalThis, 'navigator', original)
    else delete globalThis.navigator
  }
}

test('postDictate：带上案卷号，服务端据此核对能不能送出（dev-board#484）', async () => {
  const f = stubFetch(() => jsonReply({ code: 0, text: '九点' }))
  try {
    const text = await postDictate({ serverUrl: 'https://addin.example.com', token: 'awdt_xxx' },
      { projectId: '11', audioBase64: 'AAAA', format: 'wav', durationMs: 1000 })
    assert.equal(text, '九点')
    assert.deepEqual(JSON.parse(f.calls[0].options.body), { projectId: '11', audioBase64: 'AAAA', format: 'wav', durationMs: 1000 })
  } finally {
    f.restore()
  }
})

test('postPaneHeartbeat：POST 到 /api/addin/panes/heartbeat，令牌走 X-Session-Id 头', async () => {
  const f = stubFetch(() => jsonReply({ code: 0 }))
  try {
    const body = { paneId: 'p1', host: 'word', family: 'office', docName: 'A.docx', projectId: 11, conversationId: 'c1' }
    await postPaneHeartbeat({ serverUrl: 'https://addin.example.com/', token: 'awdt_xxx' }, body)
    assert.equal(f.calls.length, 1)
    assert.equal(f.calls[0].url, 'https://addin.example.com/api/addin/panes/heartbeat')
    assert.equal(f.calls[0].options.method, 'POST')
    assert.equal(f.calls[0].options.headers['X-Session-Id'], 'awdt_xxx')
    assert.deepEqual(JSON.parse(f.calls[0].options.body), body)
  } finally {
    f.restore()
  }
})

test('postPaneHeartbeat：非 2xx 抛错（由心跳循环吞掉，这里只负责如实报告）', async () => {
  const f = stubFetch(() => jsonReply({}, false, 404))
  try {
    await assert.rejects(
      postPaneHeartbeat({ serverUrl: 'https://addin.example.com', token: 'awdt_xxx' }, { paneId: 'p1' }),
      /404/
    )
  } finally {
    f.restore()
  }
})

test('sendPaneBye：优先 sendBeacon，text/plain 载荷里带 paneId 与令牌（beacon 带不了自定义头）', async () => {
  const beacons = []
  const restoreNav = stubNavigator({ sendBeacon: (url, blob) => { beacons.push({ url, blob }); return true } })
  const f = stubFetch(() => jsonReply({ code: 0 }))
  try {
    sendPaneBye({ serverUrl: 'https://addin.example.com/', token: 'awdt_xxx' }, 'p1')
    assert.equal(beacons.length, 1)
    assert.equal(beacons[0].url, 'https://addin.example.com/api/addin/panes/bye')
    // text/plain 是 CORS 安全类型：跨域 beacon 不触发预检，关窗那一刻才发得出去
    assert.equal(beacons[0].blob.type, 'text/plain')
    assert.deepEqual(JSON.parse(await beacons[0].blob.text()), { paneId: 'p1', token: 'awdt_xxx' })
    assert.equal(f.calls.length, 0)
  } finally {
    f.restore()
    restoreNav()
  }
})

test('sendPaneBye：sendBeacon 拒收或不存在时落到 fetch keepalive', async () => {
  for (const nav of [{ sendBeacon: () => false }, {}, { sendBeacon: () => { throw new Error('blocked') } }]) {
    const restoreNav = stubNavigator(nav)
    const f = stubFetch(() => jsonReply({ code: 0 }))
    try {
      sendPaneBye({ serverUrl: 'https://addin.example.com', token: 'awdt_xxx' }, 'p1')
      assert.equal(f.calls.length, 1)
      assert.equal(f.calls[0].url, 'https://addin.example.com/api/addin/panes/bye')
      assert.equal(f.calls[0].options.method, 'POST')
      assert.equal(f.calls[0].options.keepalive, true)
      assert.equal(f.calls[0].options.headers['X-Session-Id'], 'awdt_xxx')
      assert.deepEqual(JSON.parse(f.calls[0].options.body), { paneId: 'p1', token: 'awdt_xxx' })
    } finally {
      f.restore()
      restoreNav()
    }
  }
})

test('sendPaneBye：没有地址、令牌或 paneId 时什么都不发', async () => {
  const beacons = []
  const restoreNav = stubNavigator({ sendBeacon: (url) => { beacons.push(url); return true } })
  const f = stubFetch(() => jsonReply({ code: 0 }))
  try {
    sendPaneBye({ serverUrl: '', token: 'awdt_xxx' }, 'p1')
    sendPaneBye({ serverUrl: 'https://addin.example.com', token: '' }, 'p1')
    sendPaneBye({ serverUrl: 'https://addin.example.com', token: 'awdt_xxx' }, '')
    assert.equal(beacons.length, 0)
    assert.equal(f.calls.length, 0)
  } finally {
    f.restore()
    restoreNav()
  }
})

test('sendPaneBye：fetch 兜底失败也不抛（关窗路径上没人接得住异常）', async () => {
  const restoreNav = stubNavigator({})
  const f = stubFetch(() => { throw new Error('offline') })
  try {
    assert.doesNotThrow(() => sendPaneBye({ serverUrl: 'https://addin.example.com', token: 'awdt_xxx' }, 'p1'))
    await new Promise((r) => setImmediate(r))
  } finally {
    f.restore()
    restoreNav()
  }
})


test('verified first-time code returns a restricted challenge, not a token', async () => {
  const challenge = { passwordSetupRequired: true, setupToken: 'restricted-ticket', account: 'test@example.com', expiresAt: 1 }
  const f = stubFetch(() => jsonReply({ code: 0, data: challenge }))
  try {
    assert.deepEqual(await postAccountLogin({ serverUrl: 'https://test.example.com' }, { email: 'test@example.com', code: '123456' }), challenge)
  } finally { f.restore() }
})

test('password lifecycle has distinct paths and does not trim the password', async () => {
  const f = stubFetch(() => jsonReply({ code: 0, data: { ok: true } }))
  try {
    const connection = { serverUrl: 'https://test.example.com' }
    await postAccountPasswordOperation(connection, 'setup', { setupToken: 'ticket', password: ' password ' })
    await postAccountPasswordOperation(connection, 'reset/send-code', { email: 'test@example.com', captchaToken: 'captcha' })
    assert.ok(f.calls[0].url.endsWith('/account-login/password/setup'))
    assert.equal(JSON.parse(f.calls[0].options.body).password, ' password ')
    assert.ok(f.calls[1].url.endsWith('/password/reset/send-code'))
    await assert.rejects(postAccountPasswordOperation(connection, '../exchange-key', {}))
  } finally { f.restore() }
})


test('official cloud writes handshake once and never refresh epoch after rejection', async () => {
  let epoch = 7
  const f = stubFetch(url => url.endsWith('/cloud-state') ? jsonReply({ cloudAccess: { epoch } }) : jsonReply({ code: 1 }, false, 409))
  try {
    const config = { serverUrl: 'https://addin.aiworkdeck.com', token: 'synthetic-epoch-test' }
    await ensureAddinDefaultProject(config)
    epoch = 8
    await ensureAddinDefaultProject(config)
    assert.equal(f.calls.filter(call => call.url.endsWith('/cloud-state')).length, 1)
    const writes = f.calls.filter(call => call.options.method === 'POST')
    assert.equal(writes.length, 2)
    assert.ok(writes.every(call => call.options.headers['X-Cloud-Epoch'] === '7'))
  } finally { f.restore() }
})
test('unavailable official cloud state cannot issue a mutation', async () => {
  const f = stubFetch(() => jsonReply({ cloudAccess: { canWrite: false, reason: 'billing_unavailable' } }))
  try {
    await ensureAddinDefaultProject({ serverUrl: 'https://addin.workdeck.ai', token: 'synthetic-unavailable-test' })
    assert.equal(f.calls.length, 1)
    assert.ok(f.calls[0].url.endsWith('/cloud-state'))
  } finally { f.restore() }
})

test('postOfficeResult surfaces a rejected result POST instead of swallowing it', async () => {
  const f = stubFetch(() => ({ ok: false, status: 500, json: async () => ({}) }))
  try {
    await assert.rejects(postOfficeResult({ serverUrl: 'http://x', token: 't' }, { requestId: 'r', ok: true }))
  } finally { f.restore() }
})
test('postOfficeResult aborts a stalled POST after the timeout', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const original = globalThis.fetch
  globalThis.fetch = (url, options = {}) => new Promise((_, reject) => {
    options.signal?.addEventListener('abort', () => reject(new Error('aborted')))
  })
  try {
    const p = postOfficeResult({ serverUrl: 'http://x', token: 't' }, { requestId: 'r', ok: true })
    const settled = assert.rejects(p, /aborted/)
    t.mock.timers.tick(20000)
    await settled
  } finally {
    if (original === undefined) delete globalThis.fetch
    else globalThis.fetch = original
  }
})

// ==================== 登录失效（401 / code 4010）统一通知 ====================

test('任一 API 调用撞上 401 或 code=4010 都通知登录失效处理器（带发出请求的令牌）', async () => {
  const { setAuthExpiredHandler, fetchMe } = await import('./api.js')
  const seen = []
  setAuthExpiredHandler((tok) => seen.push(tok))
  const mk = (status, body) => ({
    ok: status < 400, status, headers: { get: () => 'application/json' },
    json: async () => body, clone() { return this }
  })
  try {
    for (const reply of [mk(401, {}), mk(200, { code: 4010, message: 'expired' })]) {
      const f = stubFetch(() => reply)
      try { assert.equal(await fetchMe({ serverUrl: 'https://cloud.example', token: 'awdt_old' }), null) } finally { f.restore() }
    }
    assert.deepEqual(seen, ['awdt_old', 'awdt_old'])
    // 正常响应不触发
    const f = stubFetch(() => mk(200, { code: 0, data: { id: 1 } }))
    try { await fetchMe({ serverUrl: 'https://cloud.example', token: 'awdt_old' }) } finally { f.restore() }
    assert.equal(seen.length, 2)
  } finally {
    setAuthExpiredHandler(null)
  }
})

// ==================== 写入项目被拒（云端空间） ====================

const cloud = { serverUrl: 'https://addin.example.com', token: 'awdt_xxx' }

test('createProjectFile：没有云端空间时说清楚，用满或其他拒绝用服务端自己的说明', async () => {
  const cases = [
    [{ code: 1, reason: 'NO_CLOUD_SPACE', message: 'storage limit' }, t('projectSaveNoCloudSpace')],
    [{ code: 1, reason: 'QUOTA_FULL', message: 'storage limit' }, 'storage limit'],
    [{ code: 1 }, t('apiBadResponseFormat')]
  ]
  for (const [body, message] of cases) {
    const mock = stubFetch((url) => url.includes('cloud-state') ? jsonReply({}, false, 404) : jsonReply(body))
    try {
      await assert.rejects(createProjectFile(cloud, 3, { name: 'a.pdf', fileType: 'pdf', size: 9 }), e => e.message === message)
    } finally { mock.restore() }
  }
})

test('discardProjectFile：彻底删除那一条；失败回 false 不抛', async () => {
  let mock = stubFetch((url) => url.includes('cloud-state') ? jsonReply({}, false, 404) : jsonReply({ code: 0 }))
  try {
    assert.equal(await discardProjectFile(cloud, 3, 12), true)
    assert.equal(mock.calls.at(-1).url, 'https://addin.example.com/api/projects/3/files/12/permanent')
    assert.equal(mock.calls.at(-1).options.method, 'DELETE')
  } finally { mock.restore() }
  mock = stubFetch((url) => url.includes('cloud-state') ? jsonReply({}, false, 404) : jsonReply({ code: 1 }))
  try { assert.equal(await discardProjectFile(cloud, 3, 12), false) } finally { mock.restore() }
})

test('createProjectFile：要求独占名字时才带 uniqueName，普通上传的请求体不变', async () => {
  const f = stubFetch((url) => url.includes('cloud-state') ? jsonReply({}, false, 404) : jsonReply({ id: 5, uniquePath: true }))
  try {
    await createProjectFile(cloud, 3, { name: 'a.pdf', fileType: 'pdf', size: 9, uniqueName: true })
    assert.equal(JSON.parse(f.calls.at(-1).options.body).uniqueName, true)
    await createProjectFile(cloud, 3, { name: 'a.pdf', fileType: 'pdf', size: 9 })
    assert.deepEqual(JSON.parse(f.calls.at(-1).options.body), { parentId: null, name: 'a.pdf', fileType: 'pdf', fileSize: 9 })
  } finally { f.restore() }
})

test('a document copy asks for an upload permit first and carries it (dev-board#484)', async () => {
  const file = { bytes: new Uint8Array([1]), fileName: 'a.docx', deviceId: 'mac', projectKey: '42', clientMediaId: 'c1' }
  const server = { serverUrl: 'https://addin.example.com', token: 'awdt_1' }
  const run = async (answer) => {
    const f = stubFetch((url) => url.endsWith('/permits') ? answer : jsonReply({ code: 0 }))
    try {
      const error = await uploadRelayDocument(server, file).then(() => null, (e) => e.message)
      return { error, uploads: f.calls.filter((c) => c.url.endsWith('/api/mobile/media')), asked: f.calls.find((c) => c.url.endsWith('/permits')) }
    } finally { f.restore() }
  }
  const given = await run(jsonReply({ code: 0, permit: 'P1' }))
  assert.deepEqual(JSON.parse(given.asked.options.body), { deviceId: 'mac', projectKey: '42', mediaType: 'document' })
  assert.equal(given.uploads.length, 1)
  assert.equal(given.uploads[0].options.headers['X-Upload-Permit'], 'P1')

  const refused = await run(jsonReply({ code: 1, kind: 'UPLOAD_RESTRICTED', message: 'no' }))
  assert.equal(refused.error, 'no')
  assert.equal(refused.uploads.length, 0, 'nothing is sent')

  const older = await run(jsonReply({}, false, 404))
  assert.equal(older.error, null)
  assert.equal(older.uploads.length, 1)
  assert.equal('X-Upload-Permit' in older.uploads[0].options.headers, false)
})
