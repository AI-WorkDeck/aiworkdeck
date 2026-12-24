// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Slice 2 live-walk UI polish regressions (dev-board#2509):
// (1) P1 sticky-footer bottom gap / text bleed in AssignmentEntryDetail inside MessageCenterPane.
// (2) P2 completion toast auto-dismissal when opening 消息中心 via top-right bell icon.
import test from 'node:test'
import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { readFileSync, existsSync, mkdirSync } from 'node:fs'
import '../_lib/our-offers.mjs'
import { createRequire } from 'node:module'
import * as notice from '../../src/utils/assignmentNotice.js'
import * as format from '../../src/utils/assignmentFormat.js'
import { ICONS } from '../../src/config/icons.js'
import zhAssignments from '../../src/locales/zh-CN/assignments.js'
import zhMessageCenter from '../../src/locales/zh-CN/messageCenter.js'
import zhCommon from '../../src/locales/zh-CN/common.js'
import zhErrors from '../../src/locales/zh-CN/errors.js'

const require = createRequire(import.meta.url)
const { parse, compileStyle, compileTemplate } = require('@vue/compiler-sfc')
const puppeteer = require('puppeteer-core')

const executablePath = process.env.MESSAGE_BROWSER_EXECUTABLE || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'
const read = rel => readFileSync(new URL('../../src/' + rel, import.meta.url), 'utf8')
const tick = () => new Promise(resolve => setImmediate(resolve))

function compileMessageComponent(file, name) {
  const d = parse(read(`components/messages/${file}.vue`)).descriptor
  const scope = `data-v-${name.toLowerCase()}`
  const render = compileTemplate({ source: d.template.content, filename: file, id: scope, scoped: true }).code
    .replace(/import \{([^}]+)\} from "vue"/g, (_, imports) => `const {${imports.replace(/ as /g, ': ')}} = Vue`)
    .replace('export function render', 'function render')
  return {
    js: `const ${name} = (() => { const options = (()=>{${d.script.content.replace(/^import .*$/gm, '').replace('export default', 'return')}})(); ${render}; return {...options, render, __scopeId: '${scope}'}; })();`,
    css: compileStyle({ source: d.styles[0].content, filename: file, id: scope, scoped: true }).code,
  }
}

test('P1 static CSS contract: notice-detail has zero padding-bottom so sticky aed-actions-wrap sits flush', () => {
  const paneSrc = read('components/messages/MessageCenterPane.vue')
  const detailSrc = read('components/messages/AssignmentEntryDetail.vue')

  assert.match(paneSrc, /\.notice-detail\s*\{[^}]*padding:\s*16px\s+20px\s+0/, 'default .notice-detail removes padding-bottom')
  assert.match(paneSrc, /\.notice-paper\s*\{[^}]*margin:\s*0\s+auto\s+24px/, '.notice-paper carries bottom breathing room via margin-bottom')
  assert.match(paneSrc, /\.notice-paper\.is-assignment\s*\{[^}]*padding:\s*20px\s+24px\s+0/, '.notice-paper.is-assignment removes padding-bottom')
  assert.match(detailSrc, /\.aed-actions-wrap\s*\{[^}]*position:\s*sticky[^}]*bottom:\s*0/, '.aed-actions-wrap sticks to bottom: 0')
  assert.match(detailSrc, /\.aed-actions-wrap\s*\{[^}]*background:\s*var\(--awd-surface\)/, '.aed-actions-wrap uses opaque --awd-surface')
})

test('P1 Chrome layout: sticky footer sits flush with zero text bleed across scroll, light/dark, RTL, narrow, and short cards', { skip: !existsSync(executablePath), timeout: 30000 }, async t => {
  const appSource = read('App.vue')
  const theme = ['light', 'dark'].map(mode =>
    `html${mode === 'dark' ? '[data-theme="dark"]' : ''}{${appSource.match(new RegExp(`/\\* AWD-TOKENS:BEGIN app-${mode} \\*/([\\s\\S]*?)/\\* AWD-TOKENS:END app-${mode} \\*/`))[1]}}`
  ).join('\n')

  const conv = compileMessageComponent('MessageConversationPane', 'MessageConversationPane')
  const aed = compileMessageComponent('AssignmentEntryDetail', 'AssignmentEntryDetail')
  const pane = compileMessageComponent('MessageCenterPane', 'MessageCenterPane')
  const targetsCode = read('utils/messageTargets.js').replace(/\bexport\s+/g, '')
  const formatCode = read('utils/assignmentFormat.js').replace(/\bexport\s+/g, '')

  const i18nTables = {
    assignments: zhAssignments,
    messageCenter: zhMessageCenter,
    common: zhCommon,
    errors: zhErrors,
  }

  const longEntry = {
    id: 501,
    assignmentId: 9,
    assignmentTitle: '新合同违约金与管辖风险修订',
    projectId: 3,
    status: 'SUCCEEDED',
    decision: 'PENDING',
    did: '通读《设备租赁补充协议（虚构）》并对照《设备租赁合同（虚构）》与《起诉状（虚构）》，就第九条违约金条款和第十二条管辖条款提出两处待审修订建议。',
    needs: '请律师核对两处修订建议是否接受，并确认补充协议是否遗漏了本应载明的补充条款。',
    remarks: '交办内容未写明代理哪一方，本次按中立视角梳理；在项目记忆中注明委托方后可按该方立场重新评估。',
    outputFile: null,
    revisionProposal: {
      id: 77,
      fileId: 88,
      fileName: '设备租赁补充协议（虚构）.docx',
      status: 'PENDING',
      editCount: 3,
      edits: [
        {
          find: '第九条 违约责任：承租方逾期付款的，每逾期一日按应付未付金额的万分之五支付违约金；逾期超过 60 日的，出租方有权解除合同并收回设备。',
          replace: '第九条 违约责任：承租方逾期付款的，每逾期一日按应付未付金额的万分之五支付违约金，违约金总额以应付未付金额的 20% 为限；逾期超过 60 日且经书面催告后 15 日内仍未支付的，出租方有权解除合同。',
          reason: '单向无上限违约金条款存在显著失衡风险，建议增加上限及书面催告宽限期（《设备租赁补充协议（虚构）》第九条）。',
        },
        {
          find: '第十二条 争议解决：因本合同引起的争议，提交出租方所在地有管辖权的人民法院诉讼解决。',
          replace: '第十二条 争议解决：因本合同引起的争议，双方友好协商解决；协商不成的，提交合同签订地（写明具体地点）有管辖权的人民法院诉讼解决。',
          reason: '约定出租方所在地法院管辖随一方住所地变动且对承租方明显不利，建议改为中立的合同签订地并写明具体地点（《设备租赁补充协议（虚构）》第十二条）。',
        },
        {
          find: '第十五条 不可抗力：因不可抗力导致合同无法履行的，双方互不承担责任。',
          replace: '第十五条 不可抗力：因不可抗力导致合同无法履行的，受影响方应在 5 个工作日内书面通知对方并提供证明，双方按影响程度协商延期或解除。',
          reason: '补充书面通知时限与举证要求，避免后续履行争议。',
        },
      ],
    },
    cost: { state: 'SETTLED', cents: 7, currency: 'USD' },
    trigger: { type: 'NEW_FILE', files: [{ id: 88, name: '设备租赁补充协议（虚构）.docx' }] },
    triggerLabel: '设备租赁补充协议（虚构）.docx',
    createdAt: '2026-12-20T00:25:00Z',
    finishedAt: '2026-12-20T00:25:00Z',
  }

  const shortEntry = {
    id: 502,
    assignmentId: 10,
    assignmentTitle: '简短摘要',
    projectId: 3,
    status: 'SUCCEEDED',
    decision: 'PENDING',
    did: '已核对合同关键日期。',
    needs: '',
    remarks: '',
    outputFile: { id: 89, name: '摘要.docx' },
    revisionProposal: null,
    cost: { state: 'SETTLED', cents: 2, currency: 'USD' },
    trigger: { type: 'NEW_FILE', files: [{ id: 88, name: '合同.docx' }] },
    triggerLabel: '合同.docx',
    createdAt: '2026-12-20T01:00:00Z',
    finishedAt: '2026-12-20T01:00:00Z',
  }

  const settledEntry = {
    ...shortEntry,
    id: 503,
    decision: 'ACCEPTED',
  }

  const html = `<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><style>
${theme}
html{${appSource.match(/--awd-font-sans:[^;]+;/)[0]}}
body{margin:0;font-family:var(--awd-font-sans);font-size:13px;background:var(--awd-bg);color:var(--awd-text)}
#app{height:100vh}
${conv.css}
${aed.css}
${pane.css}
</style></head><body><div id="app"></div><script src="/vue.js"></script><script>
const listeners = new Map();
const uni = {
  $on: (e, f) => { if (!listeners.has(e)) listeners.set(e, new Set()); listeners.get(e).add(f) },
  $off: (e, f) => listeners.get(e)?.delete(f),
  $emit: (e) => { for (const f of listeners.get(e) || []) f() },
  showToast: () => {},
};
const ICONS = ${JSON.stringify(ICONS)};
const ACCOUNT_CHANGED_EVENT = 'account-changed';
const requireAccount = async () => false;
const requireRecharge = () => {};
const getAppLanguage = () => 'zh-CN';
const errorText = (_, f) => f;
const getCurrentUser = () => ({ id: 1, role: 'LAWYER' });
const mentionsAssistant = () => false;
const isFailedAssignmentNotice = () => false;
const assignmentTriggerLabel = () => '';
const messageCenterIdentity = () => 'u1';
const ENTRIES = ${JSON.stringify({ 501: longEntry, 502: shortEntry, 503: settledEntry })};
const getAssignmentEntry = async id => ({ ...ENTRIES[String(id)] });
const decideAssignmentEntry = async (id, decision) => ({ ...ENTRIES[String(id)], decision });
const retryAssignmentEntry = async () => ({});
const NOTICES = [
  { id: 'local:assignment:501', sourceId: 'assignment', sourceName: '交办', title: '补充协议违约金与管辖条款修订建议', body: '长卡片', actionState: 'pending', target: { kind: 'assignment', projectId: 3, recordId: '501' } },
  { id: 'local:assignment:502', sourceId: 'assignment', sourceName: '交办', title: '简短摘要', body: '短卡片', actionState: 'pending', target: { kind: 'assignment', projectId: 3, recordId: '502' } },
  { id: 'local:assignment:503', sourceId: 'assignment', sourceName: '交办', title: '已接受条目', body: '已处理', actionState: 'done', target: { kind: 'assignment', projectId: 3, recordId: '503' } },
];
const messageCenterRequest = async (action) => {
  if (action === 'list') return { conversations: [], notifications: NOTICES, counts: { pending: 2, unreadNotifications: 2, unreadMessages: 0 }, projects: [] };
  if (action === 'im') return { id: 1, agents: [] };
  return {};
};
${targetsCode}
${formatCode}
${conv.js}
${aed.js}
${pane.js}
const TABLES = ${JSON.stringify(i18nTables)};
const translate = (key, params = {}, choice) => {
  const [ns, ...path] = key.split('.');
  let value = TABLES[ns];
  for (const part of path) value = value?.[part];
  if (typeof value !== 'string') return key;
  if (value.includes(' | ')) {
    const parts = value.split(' | ');
    value = parts[Number(choice) === 1 ? 0 : Math.min(1, parts.length - 1)];
  }
  return value.replace(/\\{(\\w+)\\}/g, (_, name) => String(params[name] ?? ''));
};
const app = Vue.createApp({
  render: () => Vue.h(MessageCenterPane, { currentProjectId: '3', startWhereNeeded: true, openTarget: async () => true })
});
app.config.globalProperties.$t = translate;
window.vm = app.mount('#app');
</script></body></html>`

  const server = createServer((req, res) => {
    res.setHeader('Content-Type', req.url === '/vue.js' ? 'text/javascript' : 'text/html; charset=utf-8')
    res.end(req.url === '/vue.js' ? readFileSync(require.resolve('vue/dist/vue.global.js')) : html)
  })
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
  const browser = await puppeteer.launch({
    executablePath,
    headless: true,
    args: ['--use-mock-keychain', '--password-store=basic'],
    defaultViewport: { width: 760, height: 640 },
  })
  t.after(async () => { await browser.close(); await new Promise(resolve => server.close(resolve)) })

  const page = await browser.newPage()
  const errors = []
  page.on('pageerror', e => { errors.push(e.message); console.error('pageerror:', e.message) })
  await page.goto(`http://127.0.0.1:${server.address().port}`)
  await page.waitForSelector('.inbox-row', { timeout: 5000 })

  // Select long revision proposal card
  await page.click('.inbox-row:nth-of-type(1)')
  await page.waitForSelector('.aed-actions-wrap', { timeout: 5000 })

  const measureLong = async () => page.evaluate(() => {
    const detail = document.querySelector('.notice-detail')
    const paper = document.querySelector('.notice-paper')
    const wrap = document.querySelector('.aed-actions-wrap')
    const dRect = detail.getBoundingClientRect()
    const pRect = paper.getBoundingClientRect()
    const wRect = wrap.getBoundingClientRect()
    const wrapStyle = getComputedStyle(wrap)
    const paperStyle = getComputedStyle(paper)
    return {
      overflows: detail.scrollHeight > detail.clientHeight,
      scrollTop: detail.scrollTop,
      maxScroll: detail.scrollHeight - detail.clientHeight,
      bottomGap: dRect.bottom - wRect.bottom,
      paperGapFromViewport: dRect.bottom - pRect.bottom,
      wrapBg: wrapStyle.backgroundColor,
      paperBg: paperStyle.backgroundColor,
      wrapPadBottom: parseFloat(wrapStyle.paddingBottom),
      horizOverflow: detail.scrollWidth > detail.clientWidth + 1,
    }
  })

  const shotDir = process.env.S2_WALK_SHOT_DIR || ''
  if (shotDir) mkdirSync(shotDir, { recursive: true })
  const snap = async name => { if (shotDir) await page.screenshot({ path: `${shotDir}/${name}.png` }) }

  // 1) Long card at top (scrollTop = 0)
  const atTop = await measureLong()
  await snap('01-long-light-top')
  assert.equal(atTop.overflows, true, 'long revision proposal card must scroll inside .notice-detail')
  assert.ok(Math.abs(atTop.bottomGap) <= 0.5, `sticky footer must sit flush at bottom of .notice-detail (got gap=${atTop.bottomGap}px)`)
  assert.equal(atTop.wrapBg, atTop.paperBg, 'sticky footer background matches opaque card surface')
  assert.ok(!atTop.wrapBg.includes('rgba(') || atTop.wrapBg.endsWith(', 1)'), `sticky footer must be opaque (${atTop.wrapBg})`)
  assert.ok(atTop.wrapPadBottom >= 12, `sticky footer needs breathing room inside bottom edge (${atTop.wrapPadBottom}px)`)
  assert.equal(atTop.horizOverflow, false)

  // 2) Long card mid-scroll
  await page.evaluate(() => { document.querySelector('.notice-detail').scrollTop = 180 })
  const atMid = await measureLong()
  assert.ok(Math.abs(atMid.bottomGap) <= 0.5, `sticky footer must stay flush mid-scroll (got gap=${atMid.bottomGap}px)`)

  // 3) Long card scrolled to very bottom: breathing room below paper preserved
  await page.evaluate(() => {
    const d = document.querySelector('.notice-detail')
    d.scrollTop = d.scrollHeight
  })
  const atBottom = await measureLong()
  await snap('02-long-light-bottom')
  assert.ok(atBottom.paperGapFromViewport >= 20, `scrolled-to-end card keeps bottom breathing room (${atBottom.paperGapFromViewport}px)`)

  // 4) Dark theme: flush + dark opaque surface
  await page.evaluate(() => {
    document.documentElement.dataset.theme = 'dark'
    document.querySelector('.notice-detail').scrollTop = 0
  })
  const darkTop = await measureLong()
  await snap('03-long-dark-top')
  assert.ok(Math.abs(darkTop.bottomGap) <= 0.5, `dark mode sticky footer must sit flush (got gap=${darkTop.bottomGap}px)`)
  assert.equal(darkTop.wrapBg, darkTop.paperBg, 'dark mode sticky footer uses dark --awd-surface')
  assert.notEqual(darkTop.wrapBg, atTop.wrapBg, 'dark mode surface actually switched from light mode')

  // 5) RTL (ar-SA): flush + no horizontal overflow
  await page.evaluate(() => {
    document.documentElement.dataset.theme = ''
    document.documentElement.dir = 'rtl'
    document.querySelector('.notice-detail').scrollTop = 0
  })
  const rtlTop = await measureLong()
  await snap('04-long-rtl-top')
  assert.ok(Math.abs(rtlTop.bottomGap) <= 0.5, `RTL sticky footer must sit flush (got gap=${rtlTop.bottomGap}px)`)
  assert.equal(rtlTop.horizOverflow, false, 'RTL detail must not overflow horizontally')
  const htmlTransform = await page.evaluate(() => getComputedStyle(document.documentElement).transform)
  assert.equal(htmlTransform, 'none', 'RTL must never horizontally mirror <html> via broken :global([dir="rtl"]) scoped CSS')

  // 6) Narrow container (<= 620px): container query keeps padding-bottom: 0 so sticky stays flush
  await page.evaluate(() => { document.documentElement.dir = 'ltr' })
  await page.setViewport({ width: 480, height: 520 })
  await page.evaluate(() => { document.querySelector('.notice-detail').scrollTop = 0 })
  const narrowTop = await measureLong()
  assert.equal(narrowTop.overflows, true)
  assert.ok(Math.abs(narrowTop.bottomGap) <= 0.5, `narrow container sticky footer must sit flush (got gap=${narrowTop.bottomGap}px)`)

  // 7) Short card (no overflow): balanced padding inside card + breathing room below card
  await page.setViewport({ width: 760, height: 640 })
  await page.click('.inbox-row:nth-of-type(2)')
  await page.waitForFunction(() => document.querySelector('.aed h3')?.textContent?.includes('简短摘要'))
  const shortMetrics = await page.evaluate(() => {
    const detail = document.querySelector('.notice-detail')
    const paper = document.querySelector('.notice-paper')
    const wrap = document.querySelector('.aed-actions-wrap')
    return {
      overflows: detail.scrollHeight > detail.clientHeight + 1,
      paperMarginBottom: parseFloat(getComputedStyle(paper).marginBottom),
      wrapPadBottom: parseFloat(getComputedStyle(wrap).paddingBottom),
      paperHeight: paper.getBoundingClientRect().height,
      wrapBottomInsidePaper: paper.getBoundingClientRect().bottom - wrap.getBoundingClientRect().bottom,
    }
  })
  assert.equal(shortMetrics.overflows, false, 'short card fits without scroll')
  await snap('05-short-light')
  assert.ok(shortMetrics.paperMarginBottom >= 20, `short card keeps bottom margin breathing room (${shortMetrics.paperMarginBottom}px)`)
  assert.ok(shortMetrics.wrapPadBottom >= 12, `short card action wrap keeps balanced bottom padding (${shortMetrics.wrapPadBottom}px)`)
  assert.ok(Math.abs(shortMetrics.wrapBottomInsidePaper) <= 1, `short card has no extra empty band beneath action wrap (${shortMetrics.wrapBottomInsidePaper}px)`)

  // 8) Settled card (no .aed-actions-wrap): .aed retains balanced bottom padding
  await page.click('[role="tab"]:nth-of-type(2)')
  await page.waitForSelector('.inbox-row:nth-of-type(3)')
  await page.click('.inbox-row:nth-of-type(3)')
  await page.waitForSelector('.aed-settled-cue')
  const settledPad = await page.evaluate(() => parseFloat(getComputedStyle(document.querySelector('.aed')).paddingBottom))
  assert.ok(settledPad >= 16, `settled card keeps bottom padding (${settledPad}px)`)

  assert.deepEqual(errors, [])
})

test('P2: opening 消息中心 via top-right bell icon auto-dismisses active 交办完成 toast (new or existing tab) without touching unrelated toasts', async t => {
  const overviewSrc = read('pages/project-overview/project-overview.vue')
  const accountSrc = read('components/account/AccountEntry.vue')
  assert.match(overviewSrc, /@messages="openMessageCenterTab\(\{ startWhereNeeded: true \}\)"/, 'AccountEntry @messages opens MessageCenterTab')
  assert.match(accountSrc, /class="account-entry-btn header-messages-btn"[\s\S]*?@tap\.stop="emitAndClose\('messages'\)"/, 'top-right bell icon emits messages')

  const source = read('pages/project-overview/messageCenterTab.js')
    .replace(/^import .*$/gm, '')
    .replace('export const messageCenterTabMethods =', 'return')

  try { t.mock.timers.enable({ apis: ['setTimeout', 'setInterval', 'Date'], now: Date.now() }) } catch (_) { /* already on */ }

  const listeners = new Map(), toasts = [], dismissedGroups = []
  const uni = { $on: (e, f) => listeners.set(e, f), $off: e => listeners.delete(e), $emit() {} }
  const document = { hidden: false, addEventListener() {}, removeEventListener() {} }
  let listCalls = 0
  const lists = [
    [{ id: 5, lastRun: { id: 91, status: 'RUNNING' } }],
    [{ id: 5, lastRun: { id: 91, status: 'SUCCEEDED' } }],
  ]
  const now = new Date(Date.now() + 1000).toISOString()
  let entries = []
  const request = async action => action === 'list' ? { notifications: entries } : { unreadMessages: 0, unreadNotifications: 1, pending: 1 }
  const listAssignments = async () => lists[Math.min(listCalls++, lists.length - 1)]
  const names = [
    'messageCenterRequest', 'messageCenterIdentity', 'document', 'uni', 'ACCOUNT_CHANGED_EVENT',
    'messageBadgeCount', 'listAssignments', 'takeNewAssignmentNotices', 'isFailedAssignmentNotice',
    'showActionToast', 'isUnreadableAssignmentNotice', 'assignmentTriggerLabel', 'dismissActionToasts',
  ]
  const methods = new Function(...names, source)(
    request, () => 'u1', document, uni, 'account-changed', notice.messageBadgeCount,
    listAssignments, notice.takeNewAssignmentNotices, notice.isFailedAssignmentNotice,
    o => toasts.push({ ...o, dismissed: false }),
    notice.isUnreadableAssignmentNotice, notice.assignmentTriggerLabel,
    group => {
      dismissedGroups.push(group)
      for (const toast of toasts) {
        if (toast.group === group) toast.dismissed = true
      }
    },
  )

  const vm = {
    projectId: 3,
    hasNamedProject: true,
    assignmentsAvailable: true,
    assignmentsRunning: false,
    messageCenterUnread: null,
    leftFiles: [],
    rightFiles: [],
    activeFileIdLeft: null,
    activeFileIdRight: null,
    focusedPane: 'left',
    splitMode: false,
    $t: (k, p) => `${k}:${p ? (p.file || p.title || '') : ''}`,
    $refs: {},
    $nextTick: fn => fn(),
    triggerWorkbenchResize() {},
    isActiveOverviewInstance: () => true,
  }
  for (const [key, value] of Object.entries(methods)) vm[key] = value.bind(vm)
  vm.startMessageCenterBadge()
  t.after(() => vm.stopMessageCenterBadge())
  await tick()

  // Simulate run completion -> 交办完成 toast appears, plus an unrelated toast in stack
  entries = [{
    id: 'local:assignment:91',
    sourceId: 'assignment',
    kind: 'ASSIGNMENT_REPORT',
    title: '补充协议违约金与管辖条款修订建议',
    createdAt: now,
    target: { projectId: 3, recordId: '91', triggerLabel: '设备租赁补充协议（虚构）.docx' },
  }]
  t.mock.timers.tick(5000); await tick(); await tick()

  const doneToast = toasts.find(x => x.duration === 6000 && x.group === 'assignment')
  assert.ok(doneToast, '交办完成 toast is active')
  const unrelatedToast = { title: '已复制', group: '', sticky: false, dismissed: false }
  toasts.push(unrelatedToast)

  // 1) User clicks top-right bell icon -> openMessageCenterTab({ startWhereNeeded: true })
  vm.openMessageCenterTab({ startWhereNeeded: true })
  assert.equal(doneToast.dismissed, true, 'opening 消息中心 via bell icon auto-dismisses active 交办完成 toast')
  assert.equal(unrelatedToast.dismissed, false, 'unrelated toasts are preserved')
  assert.equal(vm.leftFiles.length, 1)
  assert.equal(vm.leftFiles[0].tabType, 'message-center')

  // 2) A second completion toast arrives while 消息中心 tab already exists; clicking bell icon again dismisses it too
  const secondToast = { title: '交办完成：第二份合同.docx', group: 'assignment', sticky: true, dismissed: false }
  toasts.push(secondToast)
  vm.openMessageCenterTab({ startWhereNeeded: true })
  assert.equal(secondToast.dismissed, true, 're-focusing an existing 消息中心 tab via bell icon also auto-dismisses active 交办完成 toast')
})
