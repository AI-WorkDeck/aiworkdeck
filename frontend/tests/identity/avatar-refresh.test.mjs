// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 改完头像，界面要当场跟上（dev-board#603）。
//
// 这条链上有两个各自独立的断点，都钉在这里：
//   ① 广播/订阅：两个上传入口都要 emit `awd:identity-updated`，顶栏所在的工作台要订阅并退订；
//   ② 桌面外壳：官网头像响应带 `Cross-Origin-Resource-Policy: same-site`，
//      而主窗口是 file:// 页面，Chromium 直接在网络层拦掉（ERR_BLOCKED_BY_RESPONSE.NotSameSite），
//      于是 <image> 什么都不画、首字母分支又因为 avatarUrl 是真值而不渲染——
//      屏幕上只剩一颗纯色圆。外壳必须在第一次 load 之前把这个头放开。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { createRequire } from 'node:module'

const { installBackendTokenInjection } = createRequire(import.meta.url)('../../../desktop/main/services/backend-access-token.js')

const read = (rel) => readFileSync(fileURLToPath(new URL(rel, import.meta.url)), 'utf8')

const personalSettings = read('../../src/components/userprofile/PersonalSettingsPanel.vue')
const adminPane = read('../../src/components/admin/AdminPane.vue')
const overview = read('../../src/pages/project-overview/project-overview.vue')
const desktopMain = read('../../../desktop/main/main.js')
const appDirectory = new URL('./synthetic-app/', import.meta.url)
const devOrigin = 'http://localhost:5173'

test('两个头像入口都广播 awd:identity-updated（侧栏用户卡那条以前是哑的）', () => {
  // 个人设置：传头像 / 删头像 / 改昵称三处
  assert.ok(personalSettings.split("uni.$emit('awd:identity-updated')").length - 1 >= 3,
    '个人设置面板的三个写动作都要广播')
  // 侧栏用户卡也传头像，走的是同一份权威源，不广播就只有它自己跟上
  assert.match(adminPane, /uni\.\$emit\('awd:identity-updated'\)/,
    'AdminPane.triggerAvatarUpload 成功后必须广播，否则顶栏要等下次重开才跟上')
})

test('工作台订阅 awd:identity-updated，并且退订（页面栈多实例地雷）', () => {
  assert.match(overview, /uni\.\$on\('awd:identity-updated', this\._onIdentityUpdated\)/,
    '顶栏头像是工作台在画，它不订阅就没人刷新')
  assert.match(overview, /uni\.\$off\('awd:identity-updated', this\._onIdentityUpdated\)/,
    '本页经 navigateTo 反复进入，不按引用 $off 就每回来一次多一份订阅')
  // 处理函数要真去拉新的身份，光订阅不干活等于没订阅
  const handler = overview.match(/this\._onIdentityUpdated = \(\) => \{([\s\S]*?)\n    \}/)
  assert.ok(handler, '找不到 _onIdentityUpdated 的处理函数')
  assert.match(handler[1], /loadRealUserInfo\(\)/, '顶栏那份 currentUser 必须重拉')
})

function responseHook() {
  let receive, registrations = 0
  const session = { webRequest: {
    onHeadersReceived(handler) { receive = handler; registrations++ },
    onBeforeSendHeaders() {}
  } }
  const options = { getMainWebContents: () => ({ id: 1 }), getAppContext: () => ({ appRoot: fileURLToPath(appDirectory), devOrigin }) }
  installBackendTokenInjection(session, options)
  installBackendTokenInjection(session, options)
  assert.equal(registrations, 1, '头像与 CSP 必须共用一个响应钩子，重复安装不能覆盖策略')
  return details => {
    let result
    receive(details, value => { result = value })
    return result.responseHeaders
  }
}

test('合并响应钩子只放开 HTTP(S) 头像 CORP，替换大小写变体并保留其他头', () => {
  const receive = responseHook()
  const headers = {
    'cross-origin-resource-policy': ['same-site'],
    'CROSS-ORIGIN-RESOURCE-POLICY': ['same-origin'],
    'Content-Type': ['image/png'],
    'Cache-Control': ['public, max-age=60'],
    'Content-Security-Policy': ["default-src 'none'"]
  }
  const original = structuredClone(headers)
  for (const protocol of ['http:', 'https:']) {
    assert.deepEqual(receive({ url: `${protocol}//avatar.example/api/avatar/7`, responseHeaders: headers }), {
      'Cross-Origin-Resource-Policy': ['cross-origin'],
      'Content-Type': headers['Content-Type'],
      'Cache-Control': headers['Cache-Control'],
      'Content-Security-Policy': headers['Content-Security-Policy']
    })
  }
  for (const url of ['https://avatar.example/api/files/7', 'https://avatar.example/api/avatar-other/7',
    'file:///api/avatar/7', 'ftp://avatar.example/api/avatar/7']) {
    assert.deepEqual(receive({ url, responseHeaders: headers }), original, url)
  }
  assert.deepEqual(headers, original, '不修改 Electron 提供的原始响应头')
})

test('头像兼容与主窗口 worker-src none 并存，保留已有 CSP 及非主窗口策略', () => {
  const receive = responseHook()
  const headers = { 'content-security-policy': ["script-src 'self'"], 'Cross-Origin-Resource-Policy': ['same-site'] }
  const app = { url: new URL('index.html', appDirectory).href, resourceType: 'mainFrame', webContentsId: 1, responseHeaders: headers }
  for (const url of [app.url, devOrigin + '/index.html']) {
    for (const resourceType of ['mainFrame', 'subFrame']) {
      assert.deepEqual(receive({ ...app, url, resourceType }), {
        'content-security-policy': ["script-src 'self'", "worker-src 'none'"],
        'Cross-Origin-Resource-Policy': ['same-site']
      })
    }
  }
  assert.deepEqual(receive({ ...app, webContentsId: 2 }), headers)
  assert.deepEqual(receive({ ...app, url: 'https://pane.example/' }), headers)
  assert.deepEqual(headers['content-security-policy'], ["script-src 'self'"], '原 CSP 不被替换或原地修改')
})

test('合并响应钩子在开发态与打包态首次 load 之前安装到主窗口 session', () => {
  const hookAt = desktopMain.indexOf('installBackendTokenInjection(mainWindow.webContents.session,')
  assert.ok(hookAt > 0, '找不到合并钩子的挂载点')
  for (const load of ['mainWindow.loadURL(DEV_SERVER_URL)', 'mainWindow.loadFile(distPath)']) {
    const loadAt = desktopMain.indexOf(load)
    assert.ok(loadAt > 0, `找不到首次加载：${load}`)
    assert.ok(hookAt < loadAt, '挂在 load 之后，首屏头像与 worker 策略会漏过拦截器')
  }
})
