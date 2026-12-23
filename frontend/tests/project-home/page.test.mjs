// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '../../src')
// 2026-08：概览的内容本体与取数搬进了 ProjectHomePane（工作台标签与本页薄壳共用），
// 薄壳页只剩顶栏、query 处理与两个导航出口。下面的断言按这条分界各查各的：
//   SRC  = 薄壳页（导航出口、e2e 锚点、多实例守卫、最近项目登记）
//   PANE / NEXT = 左栏与中间主列；STORE = 两者共用的取数（取数纪律、乱序护栏）
const SRC = readFileSync(resolve(ROOT, 'pages/project-home/project-home.vue'), 'utf8')
const PANE = readFileSync(resolve(ROOT, 'components/project-home/ProjectHomePane.vue'), 'utf8')
const NEXT = readFileSync(resolve(ROOT, 'components/project-home/ProjectNextPane.vue'), 'utf8')
const STORE = readFileSync(resolve(ROOT, 'utils/projectOverviewStore.js'), 'utf8')
const ZH = readFileSync(new URL('../../src/locales/zh-CN/projects.js', import.meta.url), 'utf8')

// 只在「实际代码」里做禁字断言：注释里必须能写清楚为什么不做某件事，
// 那些说明性文字不该把断言判红。
const cutBetween = (str, open, close) => {
  let out = str, i = out.indexOf(open)
  while (i !== -1) {
    const j = out.indexOf(close, i + open.length)
    out = j === -1 ? out.slice(0, i) : out.slice(0, i) + out.slice(j + close.length)
    i = out.indexOf(open)
  }
  return out
}
const stripComments = (s) =>
  cutBetween(cutBetween(s, '<!--', '-->'), '/*', '*/').replace(/^\s*\/\/.*$/gm, '')
const CODE = stripComments(SRC)
const PANE_CODE = stripComments(PANE)
const NEXT_CODE = stripComments(NEXT)
const STORE_CODE = stripComments(STORE)

// pages.json 不是纯 JSON（:2 行尾有 // 注释，注释里还带 https:// ），
// 用逐字符扫描剥注释，别用 /\/\/.*$/ ——那会把字符串里的 URL 也砍掉。
function stripJsonComments(text) {
  let out = ''
  let inStr = false
  for (let i = 0; i < text.length; i++) {
    const ch = text[i]
    if (inStr) {
      out += ch
      if (ch === '\\') { out += text[++i]; continue }
      if (ch === '"') inStr = false
      continue
    }
    if (ch === '"') { inStr = true; out += ch; continue }
    if (ch === '/' && text[i + 1] === '/') { while (i < text.length && text[i] !== '\n') i++; out += '\n'; continue }
    if (ch === '/' && text[i + 1] === '*') { i += 2; while (i < text.length && !(text[i] === '*' && text[i + 1] === '/')) i++; i++; continue }
    out += ch
  }
  return out
}
const PAGES = JSON.parse(stripJsonComments(readFileSync(resolve(ROOT, 'pages.json'), 'utf8')))

test('pages.json 注册了两个新页且都显式写 navigationStyle: custom', () => {
  const home = PAGES.pages.find((x) => x.path === 'pages/project-home/project-home')
  assert.ok(home, 'pages.json 里没有 project-home（归 Task 16 组注册）')
  assert.equal(home.style.navigationStyle, 'custom', 'globalStyle 里没有这一项，漏写会得到系统导航栏')
  // 页面都是自绘标题栏，navigationBarTitleText 只落到桌面窗口标题上：一律写品牌名，不随语言变（英文 QA 2026-11-14 第 8 条）
  assert.equal(home.style.navigationBarTitleText, 'AI WorkDeck')
  const list = PAGES.pages.find((x) => x.path === 'pages/project-list/project-list')
  assert.ok(list, 'pages.json 里没有 project-list')
  assert.equal(list.style.navigationStyle, 'custom')
  // 工作台那一项一行都不许动（改名要动 9 处硬编码 URL + 11 个模块文件）
  assert.ok(PAGES.pages.some((x) => x.path === 'pages/project-overview/project-overview'))
})

test('App.vue 的路由埋点注释与 pages.json 的页面数一致', () => {
  const app = readFileSync(resolve(ROOT, 'App.vue'), 'utf8')
  const m = app.match(/pages\.json 里的 (\d+) 个页面/)
  assert.ok(m, 'App.vue 里找不到路由埋点注释')
  assert.equal(Number(m[1]), PAGES.pages.length, '加了新页就要同步这条注释')
})

test('e2e 锚点类名齐全', () => {
  for (const c of ['page-project-home', 'btn-project-list', 'btn-workbench', 'home-topbar-title'])
    assert.ok(SRC.includes(c), '缺 e2e 锚点: ' + c)
  // i18n 之后顶栏标题是 {{ $t('projects.overviewPageTitle') }}，不再是字面量。
  // e2e 仍按渲染后的中文找它，所以两头都要锁：组件引用这个 key、locale 里是「项目概览」。
  assert.ok(SRC.includes('overviewPageTitle'), '顶栏标题要走 projects.overviewPageTitle')
  assert.ok(ZH.includes("overviewPageTitle: '项目概览'"), 'e2e 用顶栏标题文案做 blur 触发点')
})

test('轮询纪律：不起定时器，不调 /version/status', () => {
  for (const [name, code] of [['薄壳页', CODE], ['ProjectHomePane', PANE_CODE], ['ProjectNextPane', NEXT_CODE], ['projectOverviewStore', STORE_CODE]]) {
    assert.ok(!code.includes('setInterval'), name + ' 不许起轮询')
    assert.ok(!code.includes('getVersionStatus'), name + ' 调 /version/status 会跑两次 git add')
    assert.ok(!code.includes('version/status'), name)
  }
})

test('多实例守卫用自己的指针名', () => {
  assert.ok(SRC.includes('window.__checkbaProjectHomeVm'))
  assert.ok(!CODE.includes('__checkbaActiveOverviewVm'), '不许复用工作台的指针')
  assert.match(SRC, /window\.__checkbaProjectHomeVm === this/)
})

test('onLoad 记最近项目', () => {
  assert.match(SRC, /import\s*\{\s*recordProjectVisit\s*\}\s*from\s*'@\/utils\/recentProjects\.js'/)
  assert.match(SRC, /recordProjectVisit\(/)
})

test('getMyProjects 按裸数组解（不许照抄 admin.vue 的 res.data），只有直链页自己取；两块面板都不取', () => {
  assert.match(CODE, /Array\.isArray\(res\)\s*\?\s*res\s*:\s*\[\]/)
  for (const code of [PANE_CODE, NEXT_CODE, STORE_CODE]) assert.ok(!code.includes('getMyProjects'))
})

test('导航出口：工作台 reLaunch、列表按页面栈分流', () => {
  assert.match(SRC, /uni\.reLaunch\(\{\s*url\s*\}\)/)
  assert.ok(SRC.includes('conversationId=${encodeURIComponent(conversationId)}'))
  assert.ok(SRC.includes("prev.route === 'pages/project-list/project-list'"))
  assert.ok(SRC.includes('uni.navigateBack'))
  assert.ok(SRC.includes("uni.redirectTo({ url: '/pages/project-list/project-list' })"))
  assert.ok(!SRC.includes("uni.navigateTo({ url: '/pages/project-list"), '双向 navigateTo 会堆出多个列表实例')
})

test('中间主列按固定顺序：主角 → 任务 → 文件 → 对话 → 欢迎页；左栏只有案件信息与动态', () => {
  const inOrder = (src, marks) => {
    const tpl = src.slice(src.indexOf('<template>'), src.lastIndexOf('</template>'))
    let at = -1
    for (const c of marks) {
      const i = tpl.indexOf(c)
      assert.ok(i > at, '顺序不对: ' + c)
      at = i
    }
  }
  inOrder(NEXT, ['class="next-hero"', 'next-tasks"', 'next-files"', 'next-conversations"', 'next-footer"'])
  inOrder(PANE, ['<ProfileHeader', '<ActivityFeed'])
  for (const gone of ['OverviewStatsBar', 'TaskSchedule', 'ConversationList']) assert.ok(!PANE_CODE.includes(gone), gone)
  inOrder(SRC, ['<ProjectHomePane', '<ProjectNextPane', '<TaskDialog'])
})

test('概览不内嵌 ChatInterface；样式外置；禁 emoji；浅色', () => {
  assert.ok(!CODE.includes('ChatInterface'))
  for (const code of [PANE_CODE, NEXT_CODE]) assert.ok(!code.includes('ChatInterface'), '面板也不许内嵌——loadHistoryChat 是完整切换会话')
  assert.match(SRC, /<style lang="scss" scoped src="\.\/project-home\.scss"><\/style>/)
  assert.match(PANE, /<style lang="scss" scoped src="\.\/project-home-pane\.scss"><\/style>/)
  assert.ok(!/[\u{1F300}-\u{1FAFF}\u{2600}-\u{27BF}]/u.test(SRC))
  for (const src of [PANE, NEXT]) assert.ok(!/[\u{1F300}-\u{1FAFF}\u{2600}-\u{27BF}]/u.test(src))
  for (const f of ['pages/project-home/project-home.scss', 'components/project-home/project-home-pane.scss', 'components/project-home/project-next-pane.scss']) {
    const scss = readFileSync(resolve(ROOT, f), 'utf8')
    assert.ok(!/#[0-9a-f]{3,8}\b/i.test(cutBetween(scss, '/*', '*/')), '颜色只用 --awd-* 令牌: ' + f)
  }
})

test('保存失败必须通过 ref 调 ProfileHeader.restoreEdit，否则输入静默丢失', () => {
  const i = PANE.indexOf('async onProfileSave(')
  assert.ok(i > 0, '找不到 onProfileSave')
  const body = PANE.slice(i)
  const catchIdx = body.indexOf('catch')
  assert.ok(catchIdx > 0, 'onProfileSave 没有 catch 分支')
  const catchBody = body.slice(catchIdx)
  assert.match(catchBody, /restoreEdit\(/, 'catch 里必须调 restoreEdit，否则保存失败时用户刚敲的字会静默消失')
  assert.match(PANE, /<ProfileHeader[\s\S]*?ref="profileHeader"/, 'ProfileHeader 必须挂 ref 才能被父级调用 restoreEdit')
})

test('pages.json 的窗口标题不写死中文（自绘标题栏，标题只落到窗口标题栏，英文界面会露出中文）', () => {
  const titles = [...PAGES.pages, ...((PAGES.subPackages || []).flatMap((p) => p.pages || []))]
    .map((x) => [x.path, x.style && x.style.navigationBarTitleText])
    .concat([['globalStyle', PAGES.globalStyle && PAGES.globalStyle.navigationBarTitleText]])
  for (const [path, title] of titles) assert.ok(!/[\u4e00-\u9fff]/.test(title || ''), path + ': ' + title)
})
