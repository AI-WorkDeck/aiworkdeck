// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// PDF 引文定位卡（dev-board#2506）：定位符只有引文、没有页码和坐标（插件「在原文中打开」、
// 依据窗格、AI 引用都是这样）时，FilePreview 到后端文字层查位置。
//
// 走查病灶：卡上永远是「未能在本页定位到引文」、停在第 1 页——因为没有任何代码去找引文。
// 这里把 FilePreview.vue 的 applyLocator / lookupPdfQuote 抠出来真跑（假的 locatePdfQuote），
// 再把模板真渲染一遍，钉住：
//   - 查到：页码与坐标补进定位符 → #page=N、页位图、没有「未找到」；
//   - 服务端回 found:false：才说「未找到」；
//   - 请求失败：说「暂时查不到」，不冒充「未找到」；
//   - 查询途中换了定位符：旧结果丢掉；
//   - 定位符自带坐标：不查；
//   - 结果回来时卡已关或用户已在阅读器里动过：只更新卡，不重挂阅读器（不把用户拽走）；
//   - 没有文字层（hasText:false）：说「没有可搜索的文字」，不说「未找到」。
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { parse, compileTemplate } from 'vue/compiler-sfc'
import * as VueRuntime from 'vue'
import * as SsrRuntime from 'vue/server-renderer'
import { renderToString } from 'vue/server-renderer'
import { parsePdfLocator, pdfQuoteFragment, parseImageRect, parseMediaStartSec } from '../../src/utils/evidenceLocator.js'

const SFC = readFileSync(new URL('../../src/components/FilePreview.vue', import.meta.url), 'utf8')
const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor

function methodSource(name, isAsync) {
  const m = SFC.match(new RegExp('\\n    ' + (isAsync ? 'async ' : '') + name + '\\(([^)]*)\\) \\{\\n([\\s\\S]*?)\\n    \\},'))
  assert.ok(m, 'FilePreview.vue 里找不到方法 ' + name)
  return m
}

function makeVm(locate, { projectId = 11 } = {}) {
  const calls = []
  const vm = {
    file: { id: 7, fileType: 'pdf', projectId },
    isPdf: true,
    projectId: null,
    blobUrl: 'blob:fake',
    pdfStreamUrl: '',
    appliedLocator: null,
    pdfLocateVisible: false,
    pdfLocateStatus: '',
    pdfLocateCollapsed: false,
    pdfViewerPage: null,
    pdfViewerFragment: '',
    evidenceRectVisible: false,
    evidenceRectUndimmed: false,
    _rectFadeTimer: null,
    $nextTick: (fn) => fn(),
    $emit: () => {},
    $refs: {},
    calls,
  }
  Object.defineProperty(vm, 'pdfResourceUrl', { get: () => vm.pdfStreamUrl || vm.blobUrl })
  Object.defineProperty(vm, 'pdfLocate', { get: () => parsePdfLocator(vm.appliedLocator) })
  Object.defineProperty(vm, 'imageLocatorRect', { get: () => parseImageRect(vm.appliedLocator) })
  Object.defineProperty(vm, 'mediaLocatorSec', { get: () => parseMediaStartSec(vm.appliedLocator) })
  for (const name of ['applyLocator', 'relocateMedia', 'clearEvidenceRectTimers', 'togglePdfLocateCollapsed', 'closePdfLocate', 'markPdfViewerTouched', 'pdfSrc', 'pdfViewerKey']) {
    const m = methodSource(name, false)
    vm[name] = new Function('pdfQuoteFragment', m[1], m[2]).bind(vm, pdfQuoteFragment)
  }
  const fake = async (pid, fid, q) => { calls.push([pid, fid, q]); return locate(q) }
  const lm = methodSource('lookupPdfQuote', true)
  vm.lookupPdfQuote = new AsyncFunction('locatePdfQuote', 'parsePdfLocator', lm[1], lm[2]).bind(vm, fake, parsePdfLocator)
  return vm
}
const settle = () => new Promise((r) => setTimeout(r, 0))

test('只有引文：到后端查，查到就补上页码与坐标，iframe 跳到那一页', async () => {
  const vm = makeVm(() => ({ found: true, page: 4, rotated: false, rects: [{ page: 4, x: 0.1, y: 0.2, w: 0.5, h: 0.03 }] }))
  vm.applyLocator({ type: 'pdf', quote: '第 4.1 条 利率', occurrence: 2 })
  assert.equal(vm.pdfLocateStatus, 'searching')
  assert.equal(vm.pdfLocateVisible, true)
  await settle()
  assert.deepEqual(vm.calls, [[11, 7, { quote: '第 4.1 条 利率', page: null, occurrence: 2 }]])
  assert.equal(vm.pdfLocateStatus, 'found')
  assert.equal(vm.pdfLocate.page, 4)
  assert.equal(vm.pdfLocate.rects.length, 1)
  assert.equal(vm.pdfSrc(), 'blob:fake#page=4', 'occurrence:2 不带文字片段——片段只会高亮第一处')
  assert.equal(vm.pdfViewerKey(), 'blob:fake|4|', '页码查到后换 key 重挂阅读器，#page= 一定生效')
})

test('服务端 found:false 才是「未找到」', async () => {
  const vm = makeVm(() => ({ found: false, page: null, rects: [] }))
  vm.applyLocator({ type: 'pdf', quote: '文中没有的话' })
  await settle()
  assert.equal(vm.pdfLocateStatus, 'missing')
  assert.equal(vm.pdfLocate.page, null)
})

test('请求失败或没有项目 id：说「暂时查不到」，不冒充「未找到」', async () => {
  const vm = makeVm(() => { throw new Error('network') })
  vm.applyLocator({ type: 'pdf', quote: '引文' })
  await settle()
  assert.equal(vm.pdfLocateStatus, 'failed')
  const noPid = makeVm(() => ({ found: true, page: 1, rects: [] }), { projectId: null })
  noPid.applyLocator({ type: 'pdf', quote: '引文' })
  await settle()
  assert.equal(noPid.pdfLocateStatus, 'failed')
  assert.equal(noPid.calls.length, 0)
})

test('旋转页：只回页码，跳页、不画框、也不说未找到', async () => {
  const vm = makeVm(() => ({ found: true, page: 2, rotated: true, rects: [] }))
  vm.applyLocator({ type: 'pdf', quote: '附件签字页' })
  await settle()
  assert.equal(vm.pdfLocateStatus, 'found')
  assert.equal(vm.pdfSrc(), 'blob:fake#page=2&' + pdfQuoteFragment('附件签字页'))
  assert.deepEqual(vm.pdfLocate.rects, [])
})

test('查询途中换了定位符：旧结果丢掉', async () => {
  let release
  const vm = makeVm((q) => (q.quote === '旧' ? new Promise((r) => { release = () => r({ found: true, page: 9, rects: [] }) }) : { found: true, page: 3, rects: [] }))
  vm.applyLocator({ type: 'pdf', quote: '旧' })
  vm.applyLocator({ type: 'pdf', quote: '新' })
  await settle()
  release()
  await settle()
  assert.equal(vm.pdfLocate.page, 3)
  assert.equal(vm.pdfLocate.quote, '新')
})

test('定位符自带坐标：不查后端；带页码不带坐标：带着页码去查', async () => {
  const vm = makeVm(() => ({ found: true, page: 3, rects: [{ page: 3, x: 0.1, y: 0.1, w: 0.2, h: 0.02 }] }))
  vm.applyLocator({ type: 'pdf', page: 3, quote: '注册资本', rects: [{ page: 3, x: 0.12, y: 0.3, w: 0.6, h: 0.04 }] })
  await settle()
  assert.equal(vm.calls.length, 0)
  assert.equal(vm.pdfLocateStatus, 'found')
  vm.applyLocator({ type: 'pdf', page: 3, quote: '注册资本' })
  await settle()
  assert.equal(vm.calls[0][2].page, 3)
})

test('结果回来前用户关了卡：卡上记下页码，但不重挂阅读器', async () => {
  let release
  const vm = makeVm(() => new Promise((r) => { release = () => r({ found: true, page: 6, rects: [] }) }))
  vm.applyLocator({ type: 'pdf', quote: '保证期间' })
  const keyBefore = vm.pdfViewerKey()
  vm.closePdfLocate()
  release()
  await settle()
  assert.equal(vm.pdfLocateStatus, 'found')
  assert.equal(vm.pdfLocate.page, 6)
  assert.equal(vm.pdfSrc(), 'blob:fake#' + pdfQuoteFragment('保证期间'), '卡关了就不再跳页（片段是打开时就定下的）')
  assert.equal(vm.pdfViewerKey(), keyBefore, 'key 不变：iframe 不重挂、不丢滚动位置')
})

test('结果回来前指针已进阅读器（在滚动/翻页）：不重挂；没动过才跳页', async () => {
  let release
  const vm = makeVm(() => new Promise((r) => { release = () => r({ found: true, page: 6, rects: [] }) }))
  vm.applyLocator({ type: 'pdf', quote: '保证期间' })
  vm.markPdfViewerTouched()
  release()
  await settle()
  assert.equal(vm.pdfLocate.page, 6)
  assert.equal(vm.pdfSrc(), 'blob:fake#' + pdfQuoteFragment('保证期间'))
  // 再次打开定位（新的一次点击）：重新计数，没动过就照常跳页
  vm.applyLocator({ type: 'pdf', quote: '保证期间' })
  release()
  await settle()
  assert.equal(vm.pdfSrc(), 'blob:fake#page=6&' + pdfQuoteFragment('保证期间'))
})

test('打开定位：条默认收起成一行；引文片段随页码一起定下，key 里带上它', async () => {
  const vm = makeVm(() => ({ found: true, page: 2, rects: [] }))
  vm.pdfLocateCollapsed = false
  vm.applyLocator({ type: 'pdf', page: 2, quote: 'Neither Party may assign or transfer any of its rights' })
  assert.equal(vm.pdfLocateCollapsed, true)
  const frag = pdfQuoteFragment('Neither Party may assign or transfer any of its rights')
  assert.ok(frag.startsWith(':~:text='))
  assert.equal(vm.pdfSrc(), 'blob:fake#page=2&' + frag)
  assert.equal(vm.pdfViewerKey(), 'blob:fake|2|' + frag)
  await settle()
  assert.equal(vm.pdfViewerKey(), 'blob:fake|2|' + frag, '后端回的页码相同：不重挂')
})

test('没有文字层（hasText:false）：说「没有可搜索的文字」，不说「未找到」', async () => {
  const vm = makeVm(() => ({ found: false, page: null, rects: [], hasText: false }))
  vm.applyLocator({ type: 'pdf', quote: '扫描件里的话' })
  await settle()
  assert.equal(vm.pdfLocateStatus, 'noText')
  const withText = makeVm(() => ({ found: false, page: null, rects: [], hasText: true }))
  withText.applyLocator({ type: 'pdf', quote: '文中没有的话' })
  await settle()
  assert.equal(withText.pdfLocateStatus, 'missing')
})

// ── 模板真渲染 ─────────────────────────────────────────────────────────────

function buildSsrRender() {
  const { descriptor } = parse(SFC, { filename: 'FilePreview.vue' })
  const compiled = compileTemplate({ source: descriptor.template.content, filename: 'FilePreview.vue', id: 'file-preview', ssr: true, ssrCssVars: [] })
  assert.equal(compiled.errors.length, 0, compiled.errors.join('; '))
  const body = compiled.code
    .replace(/^import \{([\s\S]*?)\} from "vue"$/m, 'const {$1} = __vue')
    .replace(/^import \{([\s\S]*?)\} from "vue\/server-renderer"$/m, 'const {$1} = __ssr')
    .replace(/\bas\b/g, ':')
    .replace(/^export function ssrRender/m, 'function ssrRender')
  return new Function('__vue', '__ssr', body + '\nreturn ssrRender')(VueRuntime, SsrRuntime)
}
const ssrRender = buildSsrRender()

async function render(state) {
  const app = VueRuntime.createSSRApp({
    ssrRender,
    data: () => ({ file: { id: 7, name: 'e.pdf', fileType: 'pdf' }, blobUrl: 'blob:fake', pdfResourceUrl: 'blob:fake', isPdf: true, pdfLocateVisible: true, ...state }),
    methods: {
      $t: (k, p) => (p ? k + JSON.stringify(p) : k),
      formatFileSize: (n) => String(n),
      formatClock: (s) => 's' + s,
    },
  })
  app.config.warnHandler = () => {}
  const realWarn = console.warn
  console.warn = () => {}
  try { return (await renderToString(app)).replace(/&quot;/g, '"') } finally { console.warn = realWarn }
}

test('真渲染：查到页码与坐标 → 「第 N 页」+ 引文原文，不画页位图，没有「未找到」', async () => {
  const html = await render({ pdfSrc: 'blob:fake#page=4', pdfLocateStatus: 'found', pdfLocateStatusKey: '', pdfLocate: { page: 4, quote: '利率', rects: [{ x: 0.1, y: 0.2, w: 0.5, h: 0.03 }] } })
  assert.match(html, /files\.locate\.pdfPage\{"page":4\}/)
  assert.match(html, /class="elc-quote">利率</)
  assert.ok(!html.includes('elc-map'), '空白纸面上一道横线看不出东西（走查 #6），不画')
  assert.ok(!html.includes('quoteNotFound'))
  assert.ok(!html.includes('searchFailed'))
})

test('真渲染：查询中 → 「正在查找」，不说未找到', async () => {
  const html = await render({ pdfSrc: 'blob:fake', pdfLocateStatus: 'searching', pdfLocateStatusKey: 'files.locate.searching', pdfLocate: { page: null, quote: '利率', rects: [] } })
  assert.match(html, /files\.locate\.searching/)
  assert.ok(!html.includes('quoteNotFound'))
})

test('真渲染：服务端查无此句 → 「未找到」；请求失败 → 「暂时查不到」', async () => {
  const miss = await render({ pdfSrc: 'blob:fake', pdfLocateStatus: 'missing', pdfLocateStatusKey: 'files.locate.quoteNotFound', pdfLocate: { page: null, quote: '利率', rects: [] } })
  assert.match(miss, /class="elc-miss">files\.locate\.quoteNotFound</)
  const failed = await render({ pdfSrc: 'blob:fake', pdfLocateStatus: 'failed', pdfLocateStatusKey: 'files.locate.searchFailed', pdfLocate: { page: null, quote: '利率', rects: [] } })
  assert.match(failed, /class="elc-miss">files\.locate\.searchFailed</)
  assert.ok(!failed.includes('quoteNotFound'))
})

test('真渲染：没有文字层 → 「没有可搜索的文字」，不说未找到', async () => {
  const html = await render({ pdfSrc: 'blob:fake', pdfLocateStatus: 'noText', pdfLocateStatusKey: 'files.locate.noTextLayer', pdfLocate: { page: null, quote: '利率', rects: [] } })
  assert.match(html, /class="elc-miss">files\.locate\.noTextLayer</)
  assert.ok(!html.includes('quoteNotFound'))
})

test('真渲染：收起后只剩一行——第几页 + 引文（一行放不下省略）+ 复制；找不到时那一行是原因', async () => {
  const html = await render({ pdfSrc: 'blob:fake#page=4', pdfLocateStatus: 'found', pdfLocateStatusKey: '', pdfLocateCollapsed: true, pdfLocate: { page: 4, quote: '利率', rects: [{ x: 0.1, y: 0.2, w: 0.5, h: 0.03 }] } })
  assert.match(html, /class="is-collapsed evidence-locate-card"/)
  assert.match(html, /files\.locate\.expand/)
  assert.match(html, /class="elc-line">利率</)
  assert.match(html, /files\.locate\.copyQuote/)
  assert.ok(!html.includes('elc-map'))
  assert.ok(!html.includes('elc-quote'))
  const miss = await render({ pdfSrc: 'blob:fake', pdfLocateStatus: 'missing', pdfLocateStatusKey: 'files.locate.quoteNotFound', pdfLocateCollapsed: true, pdfLocate: { page: null, quote: '利率', rects: [] } })
  assert.match(miss, /class="elc-line elc-miss">files\.locate\.quoteNotFound</)
  assert.ok(!miss.includes('class="elc-line">利率'))
})

test('review-2409 #7：只有坐标没有引文 → 条展开、画页位图示意位置；有引文的照旧不画', async () => {
  const vm = makeVm(() => ({ found: false, page: null, rects: [] }))
  vm.applyLocator({ type: 'pdf', page: 3, rects: [{ page: 3, x: 0.12, y: 0.3, w: 0.6, h: 0.04 }] })
  assert.equal(vm.pdfLocateCollapsed, false, '收起的一行没有引文可放，位置提示要直接可见')
  vm.applyLocator({ type: 'pdf', page: 3, quote: '注册资本', rects: [{ page: 3, x: 0.12, y: 0.3, w: 0.6, h: 0.04 }] })
  assert.equal(vm.pdfLocateCollapsed, true)
  const html = await render({
    pdfSrc: 'blob:fake#page=3', pdfLocateStatus: '', pdfLocateStatusKey: '', pdfLocateCollapsed: false,
    pdfLocate: { page: 3, quote: '', rects: [{ x: 0.12, y: 0.3, w: 0.6, h: 0.04 }] },
    pdfMapRectStyle: (r) => ({ left: (r.x * 100) + '%', top: (r.y * 100) + '%' }),
  })
  assert.match(html, /files\.locate\.pdfPage\{"page":3\}/)
  assert.match(html, /files\.locate\.rectsTitle/)
  assert.match(html, /class="elc-map"/)
  assert.match(html, /class="elc-map-rect" style="left:12%;top:30%;"/)
})

test('源码契约：定位条在阅读器上方占一行（不浮在页面上）', () => {
  const css = SFC.slice(SFC.indexOf('<style'))
  const card = css.match(/\n\.evidence-locate-card \{([^}]*)\}/)
  assert.ok(card, '找不到 .evidence-locate-card 样式')
  assert.ok(!/position:\s*absolute/.test(card[1]), '定位条不许再绝对定位压在 PDF 页面上（走查 #6）')
  assert.match(card[1], /order:\s*-1/)
  assert.match(css, /\n\.preview-pdf \{[^}]*flex-direction:\s*column/)
})

test('pdfQuoteFragment：开头/结尾几个字词，避开 PDF 换行；截在词中间的长引文去掉最后半个词；第 n 处不给片段', () => {
  assert.equal(pdfQuoteFragment('违约金'), ':~:text=' + encodeURIComponent('违约金'))
  const zh = '甲方控股股东的变更，应视同甲方将本合同项下权利义务转让予第三方，须经乙方事先书面同意。'
  assert.equal(pdfQuoteFragment(zh), ':~:text=' + encodeURIComponent('甲方控股股东的变') + ',' + encodeURIComponent('方事先书面同意。'))
  const cut = 'Neither Party may assign or transfer any of its rights or obligations under this Agreement without the prior written con'
  assert.equal(pdfQuoteFragment(cut), ':~:text=Neither%20Party%20may%20assign,without%20the%20prior%20written')
  assert.equal(pdfQuoteFragment('Clause 4-1, rate & fee'), ':~:text=Clause%204%2D1%2C%20rate%20%26%20fee')
  assert.equal(pdfQuoteFragment('  …  '), '')
  assert.equal(pdfQuoteFragment('违约金', 2), '')
  assert.equal(pdfQuoteFragment('违约金', 1), ':~:text=' + encodeURIComponent('违约金'))
})
