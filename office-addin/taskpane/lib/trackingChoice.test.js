// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
/**
 * 留不下修订痕迹的改动先问律师（dev-board#2839）：
 *   node --test office-addin/taskpane/lib/trackingChoice.test.js   （需先 npm ci）
 *
 * 走真实的 chatSession → hostBridge → 执行器，宿主与后端是假的。
 * 旧 Word（无 WordApi 1.4）与受限的 WPS 文档在这里都是**模拟**的，不是真机结论。
 */
import test from 'node:test'
import assert from 'node:assert/strict'
import { deflateRawSync } from 'node:zlib'

const store = new Map()
globalThis.localStorage = {
  getItem: (k) => (store.has(k) ? store.get(k) : null),
  setItem: (k, v) => { store.set(k, String(v)) },
  removeItem: (k) => { store.delete(k) }
}

const S = await import('./chatSession.js')
const { t } = await import('./i18n.js')
const { answerStatus, setTrackingChoice, clearTrackingChoices, asksToResolve, wroteNothing } = await import('./trackingChoice.js')
const { parseAskUserAnswer } = await import('./askUser.js')
const { executeCommand, commandDisplayName, documentKey } = await import('./hostBridge.js')

/* ==================== 宿主 ==================== */

/** 只装几个部件的最小 docx（只有保护状态与可编辑区要读它） */
function docx(parts) {
  const local = [], central = []; let at = 0
  for (const [name, xml] of Object.entries(parts)) {
    const n = Buffer.from(name), data = deflateRawSync(Buffer.from(xml))
    const head = Buffer.alloc(30); head.writeUInt32LE(0x04034b50, 0); head.writeUInt16LE(8, 8); head.writeUInt32LE(data.length, 18); head.writeUInt16LE(n.length, 26)
    const entry = Buffer.alloc(46); entry.writeUInt32LE(0x02014b50, 0); entry.writeUInt16LE(8, 10); entry.writeUInt32LE(data.length, 20); entry.writeUInt16LE(n.length, 28); entry.writeUInt32LE(at, 42)
    local.push(head, n, data); central.push(entry, n); at += 30 + n.length + data.length
  }
  const dir = Buffer.concat(central), end = Buffer.alloc(22), count = Object.keys(parts).length
  end.writeUInt32LE(0x06054b50, 0); end.writeUInt16LE(count, 8); end.writeUInt16LE(count, 10); end.writeUInt32LE(dir.length, 12); end.writeUInt32LE(at, 16)
  return new Uint8Array(Buffer.concat([...local, dir, end]))
}

/**
 * tracking: 'yes' | 'no'（没有 WordApi 1.4）| 'throws'（问都问不出）| 'stuck'（接口在，开不了）
 * 受保护的文档按真机 Word 16.0.20625 的表现来（dev-board#2918）：
 *   doc.protect = 'comments' | 'readOnly'，doc.region = 可编辑的那段文字；doc.final = 标为最终版
 *   改字报 GeneralException，加粗不报错也不生效，整份只读时批注报 AccessDenied
 *   doc.old = 没有 WordApiDesktop 1.4；doc.noFile = 拿不到文件字节（这两样没有真机结论）
 */
function word(name, text, tracking) {
  const doc = { url: `file:///C:/cases/${name}.docx`, text, mode: 'Off', comments: [], modes: [], rows: 5, formats: [], bold: [], tried: 0 }
  const refuse = (code) => { throw Object.assign(new Error('An internal error has occurred.'), { code, debugInfo: { errorLocation: 'Range.insertText' } }) }
  const locked = (at, len) => {
    if (!doc.protect) return false
    const from = doc.region ? doc.text.indexOf(doc.region) : -1
    return from < 0 || at < from || at + len > from + doc.region.length
  }
  const protection = () => (doc.protect ? `<w:documentProtection w:edit="${doc.protect}" w:enforcement="1"/>` : '')
  const range = (at, len) => ({
    font: { set bold(v) { doc.formats.push(doc.text.slice(at, at + len)); if (!locked(at, len)) doc.bold.push(at) } },
    get text() { return doc.text.slice(at, at + len) },
    load() {},
    search: () => ({ load() {}, items: [] }), // 最小修订找不到落点 → 整段替换
    insertText(value, where) {
      if (doc.final) refuse('AccessDenied')
      doc.tried++
      if (locked(at, len)) refuse('GeneralException')
      doc.modes.push(doc.mode)
      const [from, to] = where === 'After' ? [at + len, at + len] : where === 'Before' ? [at, at] : [at, at + len]
      doc.text = doc.text.slice(0, from) + value + doc.text.slice(to)
    },
    insertComment(c) { if (doc.final || doc.protect === 'readOnly') refuse('AccessDenied'); doc.comments.push([doc.text.slice(at, at + len), c]) }
  })
  doc.install = () => {
    delete globalThis.wps
    globalThis.Office = {
      HostType: { Word: 'Word' }, FileType: { Compressed: 'compressed' }, AsyncResultStatus: { Succeeded: 'succeeded' },
      context: {
        host: 'Word',
        document: {
          url: doc.url,
          getFileAsync(type, options, done) {
            doc.fileReads = (doc.fileReads || 0) + 1
            if (doc.noFile) return done({ status: 'failed' })
            const data = docx({
              'word/document.xml': `<w:body>${doc.region ? '<w:permStart w:id="1" w:edGrp="everyone"/>' : ''}</w:body>`,
              'word/settings.xml': `<w:settings>${protection()}</w:settings>`
            })
            done({ status: 'succeeded', value: { size: data.length, sliceCount: 1, getSliceAsync: (i, cb) => cb({ status: 'succeeded', value: { data } }), closeAsync() {} } })
          }
        },
        requirements: {
          isSetSupported(set, v) {
            if (set === 'WordApiDesktop') return v === '1.4' && !!(doc.protect || doc.final) && !doc.old
            if (set !== 'WordApi') return false
            if (v === '1.3') return true
            if (tracking === 'throws') throw new Error('unknown host')
            return (v === '1.4' || v === '1.6') && tracking !== 'no'
          }
        }
      }
    }
    const table = {
      load() {}, columns: { load() {}, items: [1, 2, 3] }, deleteColumns() { doc.modes.push('delete') }, get rowCount() { return doc.rows }, deleteRows(p, n) { doc.modes.push('delete'); doc.rows -= n }
    }
    // delays：第 n 次开修订的 Word.run 里每次 sync 的耗时；gate：按住不返回
    let runs = 0
    const syncOf = (run) => () => (doc.failAfterWrite && doc.modes.length ? (doc.failAfterWrite = false, Promise.reject(new Error('host failed'))) : null) || doc.gate || new Promise((r) => setTimeout(r, run.ms ?? 0))
    globalThis.Word = {
      InsertLocation: { replace: 'Replace', before: 'Before', after: 'After' },
      ChangeTrackingMode: { trackAll: 'TrackAll' },
      run: async (cb, run = {}) => cb({
        sync: syncOf(run),
        document: {
          load(what) { if (what === 'changeTrackingMode') run.ms ??= doc.delays?.[runs++] },
          get protectionType() { return { comments: 'AllowOnlyComments', readOnly: 'AllowOnlyReading' }[doc.protect] || 'NoProtection' },
          properties: { load() {}, get security() { return doc.protect && !doc.staleSecurity ? 8 : 0 } },
          get changeTrackingMode() { return doc.mode },
          set changeTrackingMode(v) { if (doc.final) refuse('AccessDenied'); if (tracking !== 'stuck') doc.mode = v },
          body: {
            load() {},
            get text() { return doc.text },
            getOoxml: () => ({ value: `<w:body>${doc.text}|${doc.bold}</w:body>` }),
            tables: { load() {}, items: [table] },
            getTrackedChanges: () => ({ load() {}, get items() { if (doc.left === 'fails') throw new Error('GeneralException'); return Array.from({ length: doc.left ?? 1 }, () => ({ accept() {}, reject() {} })) }, acceptAll() { doc.modes.push('accept') }, rejectAll() { doc.modes.push('reject') } }),
            search(needle) {
              const at = doc.text.indexOf(needle)
              return { load() {}, items: at < 0 ? [] : [range(at, needle.length)] }
            }
          }
        }
      })
    }
    return doc
  }
  return doc
}

/** track: 'yes' | 'throws' | 'ignored'（写了不生效）；protection: Document.ProtectionType */
function wpsDoc(name, text, track, protection = -1) {
  const doc = { text, on: false, writes: [], comments: [] }
  const range = (s, e) => ({
    Start: s, End: e,
    get Text() { return doc.text.slice(s, e) },
    set Text(v) { doc.writes.push(doc.on); doc.text = doc.text.slice(0, s) + v + doc.text.slice(e) },
    InsertAfter(v) { doc.writes.push(doc.on); doc.text = doc.text.slice(0, e) + v + doc.text.slice(e) },
    InsertBefore(v) { doc.writes.push(doc.on); doc.text = doc.text.slice(0, s) + v + doc.text.slice(s) }
  })
  const native = {
    Name: name, FullName: `C:\\cases\\${name}`,
    Range: (s, e) => (s == null ? range(0, doc.text.length) : range(s, e)),
    ProtectionType: protection, PageSetup: {}, Tables: { Count: 0 },
    Revisions: { get Count() { if (doc.left === 'fails') throw new Error('restricted'); return doc.left ?? 1 } },
    Comments: { Add: (r, c) => doc.comments.push([r.Text, c]) },
    get TrackRevisions() { if (track === 'throws') throw new Error('restricted'); return doc.on },
    set TrackRevisions(v) { if (track === 'throws') throw new Error('restricted'); if (track !== 'ignored') doc.on = v }
  }
  doc.install = () => {
    delete globalThis.Office; delete globalThis.Word
    globalThis.wps = { WpsApplication: () => ({ Documents: {}, ActiveDocument: native, Selection: {} }) }
    return doc
  }
  return doc
}

/* ==================== 后端 ==================== */

const enc = new TextEncoder()
let requestSeq = 0
/** turns：每条用户消息对应一轮，轮次脚本拿到 {command, say, end} */
function server(turns) {
  const chats = []
  const results = new Map()
  let stream = null
  const push = (event, data) => stream(enc.encode(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`))
  const reply = (body) => ({ ok: true, status: 200, json: async () => body, text: async () => JSON.stringify(body) })
  const api = {
    say: (content) => push('text_delta', { content }),
    end: (status = 'finished') => push('bubble_end', { status }),
    push,
    async command(command, args, extra = {}) {
      const requestId = 'r' + (++requestSeq)
      const got = new Promise((resolve) => results.set(requestId, resolve))
      push('client_action', { tool: 'office_command', requestId, command, args, ...extra })
      return got
    }
  }
  globalThis.fetch = async (raw, options = {}) => {
    const url = String(raw)
    if (url.includes('/api/ai/history')) return reply([])
    if (url.includes('/api/ai/models')) return reply({ models: [], defaultModel: '' })
    if (url.includes('/api/ai/skills')) return reply([])
    if (url.endsWith('/api/agent/conversations')) return reply({ conversationId: 'conv-' + (++requestSeq) })
    if (url.includes('/api/agent/connect/')) {
      const queue = []; let waiting = null
      stream = (value) => { if (waiting) { const w = waiting; waiting = null; w({ done: false, value }) } else queue.push({ done: false, value }) }
      return { ok: true, status: 200, body: { getReader: () => ({
        read: () => (queue.length ? Promise.resolve(queue.shift()) : new Promise((resolve) => { waiting = resolve }))
      }) } }
    }
    if (url.endsWith('/api/agent/chat')) {
      chats.push(JSON.parse(options.body))
      const turn = turns[chats.length - 1]
      if (turn) setTimeout(() => turn(api), 0)
      return reply({ code: 0 })
    }
    if (url.endsWith('/api/agent/office/result')) {
      const body = JSON.parse(options.body)
      results.get(body.requestId)(body)
      return reply({ code: 0 })
    }
    if (url.includes('/api/agent/cancel/')) { if (api.noCancelHit) return { ok: false, status: 404, json: async () => ({}), text: async () => '' }; setTimeout(() => push('cancelled', {}), 0); return reply({ cancelled: true }) }
    return reply({ code: 0, data: [] })
  }
  return { chats, api }
}

const until = async (pred, what) => {
  for (let i = 0; i < 300; i++) { if (pred()) return; await new Promise((r) => setTimeout(r, 3)) }
  assert.fail('等不到: ' + what)
}
const last = () => S.messages.value[S.messages.value.length - 1]
const idle = () => until(() => !S.streaming.value, '本轮收尾')
async function open(projectId) {
  await S.activateSession({ settings: { serverUrl: 'https://cloud.example', token: 'awdt_t' }, projectId })
  S.includeDocument.value = false
}
const pick = (i) => S.answerTrackingAsk({ id: last().trackingAsk.id, question: last().trackingAsk.text, selected: [last().trackingAsk.options[i]], other: '' })
const EDIT = ['replace_text', { searchText: '三十日', replaceText: '十五日' }]

/* ==================== 用例 ==================== */

test('能留修订的 Word：不问，照旧开着修订落笔，步骤名带「修订」；用户关着的开关做完还是关着', async () => {
  const doc = word('能修订', '应在三十日内付款。', 'yes').install()
  let got
  server([async (s) => { got = await s.command(...EDIT); s.say('改好了'); s.end() }])
  await open('1'); await S.send('改付款期限'); await until(() => got, '回执'); await idle()
  assert.equal(doc.text, '应在十五日内付款。')
  assert.deepEqual(doc.modes, ['TrackAll'])
  assert.equal(doc.mode, 'Off')
  assert.equal(got.data.tracked, true)
  const m = last()
  assert.equal(m.trackingAsk, undefined)
  assert.equal(m.untracked, undefined)
  assert.equal(commandDisplayName(m.tools[0].command, m.tools[0].tracked), t('cmdReplaceText') + t('trackedSuffix'))
})

for (const [kind, label] of [['no', '没有修订接口的 Word'], ['throws', '问不出能力的 Word']]) {
  test(`${label}：第一处之前问一次；同意后直接改，第二处不再问，名字与收尾如实`, async () => {
    const doc = word('旧版' + kind, '应在三十日内付款。乙方负责。', kind).install()
    const got = []
    const srv = server([
      async (s) => {
        got.push(await s.command(...EDIT)); const first = last().trackingAsk.id
        got.push(await s.command(...EDIT)); assert.equal(last().trackingAsk.id, first, '一条消息只问一次')
        s.say('等你决定。'); s.end()
      },
      async (s) => {
        got.push(await s.command(...EDIT))
        got.push(await s.command('insert_text', { anchorText: '乙方负责', text: '赔偿', position: 'after' }))
        s.say('改好了'); s.end()
      }
    ])
    await open('2' + kind); await S.send('改付款期限'); await until(() => got.length === 2, '两次回绝'); await idle()
    assert.equal(doc.text, '应在三十日内付款。乙方负责。', '没回答就一个字都不改')
    assert.ok(got.every((r) => r.ok === false && /NOT CHANGED/.test(r.error)))
    const asked = last()
    assert.equal(asked.trackingAsk.text, t('trackAskVersion'))
    assert.deepEqual(asked.trackingAsk.options, [t('trackDirect'), t('trackChatOnly')])
    assert.equal(asked.tools.length, 0, '没发生的步骤不列出来')
    assert.notEqual(asked.done, true, '还在等回答，不能显示「已完成」')

    await pick(0); await until(() => got.length === 4, '两次落笔'); await idle()
    assert.equal(doc.text, '应在十五日内付款。乙方负责赔偿。')
    assert.match(srv.chats[1].message, /^<ask_user_answer id="track-/)
    assert.equal(srv.chats[1].displayText, t('trackDirect'))
    assert.equal(asked.trackingAsk.answered, true)
    const m = last()
    assert.equal(m.trackingAsk, undefined, '同一份文档只问一次')
    assert.equal(m.untracked, true)
    assert.match(got[2].data.trackingNote, /WITHOUT a tracked change/)
    for (const tool of m.tools) assert.ok(!commandDisplayName(tool.command, tool.tracked).includes(t('trackedSuffix')))
  })
}

test('接口在、但这份文档开不了修订的 Word：不能报「已修订」，先问', async () => {
  const doc = word('开不了', '应在三十日内付款。', 'stuck').install()
  const r = await executeCommand(...EDIT)
  assert.equal(r.untracked, 'document')
  assert.equal(doc.text, '应在三十日内付款。')
})

test('不回答、改发别的话：仍然不改，下一次要改时再问', async () => {
  const doc = word('不回答', '应在三十日内付款。', 'no').install()
  const got = []
  const turn = async (s) => { got.push(await s.command(...EDIT)); s.end() }
  server([turn, turn])
  await open('3'); await S.send('改期限'); await until(() => got.length === 1, '一'); await idle()
  const first = last().trackingAsk
  await S.send('直接改吧'); await until(() => got.length === 2, '二'); await idle()
  assert.equal(doc.text, '应在三十日内付款。')
  assert.ok(last().trackingAsk && last().trackingAsk.id !== first.id)
})

test('旧 Word 选「只写在对话里」：正文不动，批注也写不了，让 AI 把建议写进回答', async () => {
  const doc = word('只对话', '应在三十日内付款。', 'no').install()
  const got = []
  const turn = async (s) => { got.push(await s.command(...EDIT)); s.say('建议：十五日'); s.end() }
  server([turn, turn])
  await open('4'); await S.send('改期限'); await until(() => got.length === 1, '一'); await idle()
  await pick(1); await until(() => got.length === 2, '二'); await idle()
  assert.equal(doc.text, '应在三十日内付款。')
  assert.equal(doc.comments.length, 0)
  assert.equal(got[1].ok, false)
  assert.match(got[1].error, /write it in your answer/)
  assert.equal(last().trackingAsk, undefined, '已经答过，不再问')
  assert.equal(last().tools.length, 0)
})

for (const track of ['throws', 'ignored']) {
  test(`WPS 文档不能留修订（${track}）选「只写批注」：建议进批注，正文不动，步骤名是批注`, async () => {
    const doc = wpsDoc(`受限${track}.docx`, '应在三十日内付款。乙方负责。', track).install()
    const got = []
    const batch = ['replace_batch', { items: [{ searchText: '三十日', replaceText: '十五日' }, { searchText: '乙方负责', replaceText: '' }, { searchText: '没有这句', replaceText: 'x' }] }]
    server([
      async (s) => { got.push(await s.command(...batch)); s.end() },
      async (s) => {
        got.push(await s.command(...batch))
        got.push(await s.command('insert_text', { anchorText: '付款', text: '并开票' }))
        got.push(await s.command('format_text', { anchorText: '付款', bold: true }))
        s.say('写成批注了'); s.end()
      }
    ])
    await open('5' + track); await S.send('审一下'); await until(() => got.length === 1, '一'); await idle()
    assert.equal(last().trackingAsk.text, t('trackAskDocument'))
    assert.deepEqual(last().trackingAsk.options, [t('trackDirect'), t('trackComments')])
    await pick(1); await until(() => got.length === 4, '四'); await idle()
    assert.equal(doc.text, '应在三十日内付款。乙方负责。')
    assert.deepEqual(doc.writes, [])
    assert.deepEqual(doc.comments, [
      ['三十日', t('proposeReplace', { text: '十五日' })],
      ['乙方负责', t('proposeDelete')],
      ['付款', t('proposeInsert', { text: '并开票' })]
    ])
    assert.equal(got[1].data.textChanged, false)
    assert.equal(got[1].data.failed[0].index, 3)
    assert.equal(got[3].ok, false, '格式没有可写成批注的文字，如实回绝')
    assert.deepEqual(last().tools.map((x) => x.command), ['add_comment', 'add_comment'])
    assert.equal(last().untracked, undefined)
  })
}

test('WPS 能留修订：不问，开着修订落笔', async () => {
  const doc = wpsDoc('正常.docx', '应在三十日内付款。', 'yes').install()
  const r = await executeCommand('insert_text', { anchorText: '付款', text: '并开票' })
  assert.equal(r.data.tracked, true)
  assert.deepEqual(doc.writes, [true])
})

test('两份文档各问各的：一份同意了，另一份仍然先问', async () => {
  const a = word('甲', '应在三十日内付款。', 'no'); const b = word('乙', '应在三十日内付款。', 'no')
  const got = []
  const turn = async (s) => { got.push(await s.command(...EDIT)); s.end() }
  a.install(); server([turn, turn])
  await open('6'); await S.send('改'); await until(() => got.length === 1, '一'); await idle()
  await pick(0); await until(() => got.length === 2, '二'); await idle()
  assert.equal(a.text, '应在十五日内付款。')
  b.install()
  const r = await executeCommand(...EDIT)
  assert.equal(r.untracked, 'version')
  assert.equal(b.text, '应在三十日内付款。')
  a.install()
  assert.equal((await executeCommand('insert_text', { anchorText: '付款', text: '。' })).ok, true, '回到甲不必再答')
})

test('问完之后换了文档：点了也不算数，两份都不改', async () => {
  const a = word('换前', '应在三十日内付款。', 'no'); const b = word('换后', '应在三十日内付款。', 'no')
  let got
  a.install(); const srv = server([async (s) => { got = await s.command(...EDIT); s.end() }])
  await open('7'); await S.send('改'); await until(() => got, '一'); await idle()
  b.install()
  await pick(0)
  assert.equal(srv.chats.length, 1)
  assert.equal(S.banner.value, t('fileOperationStale'))
  a.install()
  assert.equal((await executeCommand(...EDIT)).untracked, 'version')
})

test('半途停止：没问完的收回，不改；停止后才到的命令也不改、不弹问题；再来时重新问', async () => {
  const doc = word('停止', '应在三十日内付款。', 'no').install()
  const got = []
  const srv = server([async (s) => { got.push(await s.command(...EDIT)) }, async (s) => { got.push(await s.command(...EDIT)); s.end() }])
  await open('8'); await S.send('改'); await until(() => got.length === 1, '一')
  assert.ok(last().trackingAsk)
  await S.stop()
  got.push(await srv.api.command(...EDIT)); await idle()
  assert.equal(last().trackingAsk, null)
  assert.equal(doc.text, '应在三十日内付款。')
  await new Promise((r) => setTimeout(r, 0)) // 回执刚发出的那一瞬间，命令还算在途，不收新消息
  await S.send('继续'); await until(() => got.length === 3, '三'); await idle()
  assert.ok(last().trackingAsk, '停止不等于同意')
  assert.equal(doc.text, '应在三十日内付款。')
})

test('停止时命令还在执行：执行完也不弹问题', async () => {
  const doc = word('停止中', '应在三十日内付款。', 'stuck').install()
  let reply, release
  doc.gate = new Promise((r) => { release = r })
  const srv = server([async () => {}])
  srv.api.noCancelHit = true
  await open('8b'); await S.send('改'); await until(() => srv.chats.length === 1, '发出')
  srv.api.command(...EDIT).then((r) => { reply = r })
  await until(() => last().tools.length === 1, '开始执行')
  await S.stop()
  release(); doc.gate = null; await until(() => reply, '回执')
  assert.equal(last().trackingAsk ?? null, null)
  assert.equal(doc.text, '应在三十日内付款。')
})

test('能留修订的文档里删表格行：这一步留不下痕迹，也先问；同意后别的改动照旧留痕', async () => {
  const doc = word('删行', '应在三十日内付款。', 'yes').install()
  const got = []
  const row = ['table_delete_row', { tableIndex: 0, position: 1 }]
  server([
    async (s) => { got.push(await s.command(...row)); s.end() },
    async (s) => { got.push(await s.command(...row)); got.push(await s.command(...EDIT)); s.end() }
  ])
  await open('9'); await S.send('删第二行'); await until(() => got.length === 1, '一'); await idle()
  assert.equal(doc.rows, 5)
  assert.equal(last().trackingAsk.text, t('trackAskStep'))
  await pick(0); await until(() => got.length === 3, '三'); await idle()
  assert.equal(doc.rows, 4)
  assert.equal(got[1].data.tracked, false)
  assert.equal(got[2].data.tracked, true)
  assert.equal(last().untracked, true)
})

const STYLE = { scope: 'styles-only', profile: { schemaVersion: 1, name: 'QA', body: { alignment: 'justify' } } }

test('这些步骤宿主从不记修订：每一个都先问，同意前什么都不动', async () => {
  const doc = word('步骤', '应在三十日内付款。', 'yes').install()
  assert.equal((await executeCommand('table_delete_col', { tableIndex: 0, position: 1 })).untracked, 'step')
  assert.equal((await executeCommand('table_delete_row', { tableIndex: 0, position: 1 })).untracked, 'step')
  assert.equal((await executeCommand('apply_style_profile', STYLE)).untracked, 'step')
  assert.deepEqual(doc.modes, [])
  for (const [track, reason] of [['yes', 'step'], ['ignored', 'document']]) {
    wpsDoc(`步骤${track}.docx`, '付款。', track).install()
    for (const [command, args] of [
      ['table_delete_row', { position: 1 }], ['table_delete_col', { position: 1 }],
      ['set_page_setup', { marginTopPt: 72 }], ['apply_style_profile', STYLE]
    ]) assert.equal((await executeCommand(command, args)).untracked, reason, `${track} ${command}`)
  }
})

test('整份文档已经同意不留痕：删行不再单独问', async () => {
  const doc = word('全同意', '应在三十日内付款。', 'stuck').install()
  setTrackingChoice(documentKey(), 'document', 'direct')
  assert.equal((await executeCommand('table_delete_row', { tableIndex: 0, position: 1 })).ok, true)
  assert.equal(doc.rows, 4)
})

test('运行中又发了一句：问题跟到新的一段，仍然点得动', async () => {
  const doc = word('插话', '应在三十日内付款。', 'no').install()
  const got = []
  let steerId
  const srv = server([
    async (s) => { got.push(await s.command(...EDIT)) },
    async (s) => { steerId = srv.chats[1].clientRequestId; s.push('input_applied', { inputId: steerId, clientRequestId: steerId }); s.say('好的'); s.end() },
    async (s) => { got.push(await s.command(...EDIT)); s.end() }
  ])
  await open('10'); await S.send('改'); await until(() => got.length === 1 && last().trackingAsk, '一')
  await S.send('第二条也看看'); await until(() => steerId, '插话送到'); await idle()
  assert.equal(last().role, 'assistant')
  assert.ok(last().trackingAsk, '问题要在最末一条上')
  assert.equal(S.messages.value.filter((m) => m.trackingAsk).length, 1)
  assert.equal(S.notice.value, t('awaitingAnswer'))
  await pick(0); await until(() => got.length === 2, '二'); await idle()
  assert.equal(doc.text, '应在十五日内付款。')
})

test('改主意：新对话收回这份文档的回答，再改时重新问', async () => {
  word('改主意', '应在三十日内付款。', 'no').install()
  server([])
  await open('11')
  setTrackingChoice(documentKey(), 'version', 'comments')
  S.newConversation()
  await new Promise((r) => setTimeout(r, 20)) // 新会话的预连建完，免得留下没人关的连接
  assert.equal((await executeCommand(...EDIT)).untracked, 'version')
  assert.match((await executeCommand(...EDIT)).error, /is asking the lawyer/)
})

test('一处都没写：不说「已修订」，也不说「没留痕迹」', async () => {
  for (const kind of ['yes', 'no']) {
    word('没命中' + kind, '应在三十日内付款。', kind).install()
    let got
    server([async (s) => { got = await s.command('replace_batch', { items: [{ searchText: '没有这句', replaceText: 'x' }] }); s.say('没找到'); s.end() }])
    await open('12' + kind); setTrackingChoice(documentKey(), 'version', 'direct')
    await S.send('改'); await until(() => got, '回执'); await idle()
    assert.equal(got.data.replaced, 0)
    assert.equal(last().tools[0].tracked, false)
    assert.equal(last().untracked, undefined)
  }
})

test('不留痕直改到一半失败：已经写进去的，窗格要说明白；一个字没写的不说', async () => {
  const doc = wpsDoc('半截.docx', '付款。', 'throws').install()
  const got = []
  const srv = server([
    async (s) => { got.push(await s.command('insert_toc', { title: '目录', position: 'start' })); s.end() },
    async (s) => { got.push(await s.command('insert_text', { anchorText: '没有这句', text: 'x' })); s.end() }
  ])
  await open('13'); setTrackingChoice(documentKey(), 'document', 'direct')
  await S.send('加目录'); await until(() => got.length === 1, '一'); await idle()
  assert.equal(got[0].ok, false)
  assert.match(doc.text, /目录/)
  assert.equal(last().untracked, true)
  await S.send('再改'); await until(() => got.length === 2, '二'); await idle()
  assert.equal(got[1].ok, false)
  assert.equal(last().untracked, undefined)
  assert.equal(srv.chats.length, 2)
})

test('别的窗格的写入与本窗格的写入不交错：两处都在修订开着时落笔，开关最后还是关的', async () => {
  const doc = word('交错', '应在三十日内付款。乙方负责。', 'yes').install()
  doc.delays = [8, 5]
  let got
  server([async (s) => {
    got = await Promise.all([
      s.command(...EDIT),
      s.command('insert_text', { anchorText: '乙方负责', text: '赔偿' }, { origin: { paneId: 'p', docName: 'A.docx', conversationId: 'c' } })
    ])
    s.end()
  }])
  await open('14'); await S.send('改'); await until(() => got, '两条回执'); await idle()
  assert.ok(got.every((r) => r.ok && r.data.tracked))
  assert.deepEqual(doc.modes, ['TrackAll', 'TrackAll'])
  assert.equal(doc.mode, 'Off')
})

test('跨文档写入遇到开不了修订的文档：拒绝，也不问本窗格的律师', async () => {
  const doc = word('跨文档', '应在三十日内付款。', 'stuck').install()
  const r = await executeCommand(...[EDIT[0], { ...EDIT[1], __forceTracking: true }])
  assert.equal(r.ok, false)
  assert.equal(r.untracked, undefined)
  assert.equal(doc.text, '应在三十日内付款。')
})

const ACCEPT_ALL = ['accept_revision', { all: true }]

test('接受修订：律师没提就先问，不答不动；「继续」之后才做', async () => {
  const doc = word('接受', '应在三十日内付款。', 'yes').install()
  const got = []
  const turn = async (s) => { got.push(await s.command(...ACCEPT_ALL)); s.end() }
  server([turn, turn, turn])
  await open('20'); await S.send('把付款期限改成十五日'); await until(() => got.length === 1, '一'); await idle()
  assert.equal(got[0].ok, false)
  assert.deepEqual(doc.modes, [])
  assert.equal(last().trackingAsk.text, t('trackAskResolve'))
  assert.deepEqual(last().trackingAsk.options, [t('trackContinue'), t('trackLeave')])
  await pick(0); await until(() => got.length === 2, '二'); await idle()
  assert.equal(got[1].ok, true)
  assert.deepEqual(doc.modes, ['accept'])
  assert.equal((await executeCommand('table_delete_row', { tableIndex: 0, position: 1 })).untracked, 'step', '同意接受修订不等于同意不留痕地改')
})

test('接受修订：选「不要动」就不动、不再问；律师后来自己说了接受，照做', async () => {
  const doc = word('不要动', '应在三十日内付款。', 'yes').install()
  const got = []
  const turn = async (s) => { got.push(await s.command(...ACCEPT_ALL)); s.end() }
  server([turn, turn, turn])
  await open('21'); await S.send('定稿'); await until(() => got.length === 1, '一'); await idle()
  await pick(1); await until(() => got.length === 2, '二'); await idle()
  assert.deepEqual(doc.modes, [])
  assert.equal(last().trackingAsk, undefined)
  assert.equal(last().tools.length, 0)
  await S.send('接受全部修订'); await until(() => got.length === 3, '三'); await idle()
  assert.deepEqual(doc.modes, ['accept'])
})

test('律师的回答带着现状一起发出：模型看得到什么都还没做，律师只看到所选', async () => {
  const sent = async (n, host, first, i) => {
    word('现状' + n, '应在三十日内付款。', host).install()
    let done = 0
    const turn = async (s) => { await s.command(...first); done++; s.end() }
    const srv = server([turn, turn])
    await open('3' + n); await S.send('处理一下'); await until(() => done === 1, '一'); await idle()
    const label = last().trackingAsk.options[i]
    await pick(i); await until(() => done === 2, '二'); await idle()
    const { message, displayText } = srv.chats[1]
    assert.equal(displayText, label)
    assert.deepEqual(parseAskUserAnswer(message).selected, [label])
    assert.match(message, /<\/ask_user_answer>$/)
    return message
  }
  assert.ok((await sent(1, 'yes', ACCEPT_ALL, 0)).includes(answerStatus('resolve', 'direct')))
  assert.ok((await sent(2, 'yes', ACCEPT_ALL, 1)).includes(answerStatus('resolve', 'comments', 1)))
  assert.ok((await sent(3, 'no', EDIT, 0)).includes(answerStatus('version', 'direct')))
  assert.match(answerStatus('resolve', 'direct'), /step that stopped has not been done.*Call the accept or reject tool again/)
  assert.match(answerStatus('resolve', 'comments', 1), /Leave those changes untouched/)
  assert.match(answerStatus('version', 'direct'), /step that stopped has not been written/)
})

// dev-board#2851：选「不要动」时，告诉模型的修订数必须是发出前从文档里读到的
async function askedToResolve(n, make) {
  const doc = make('剩余' + n).install()
  let done = 0
  const turn = async (s) => { await s.command(...ACCEPT_ALL); done++; s.end() }
  const srv = server([turn, async (s) => { s.end() }, async (s) => { s.end() }])
  await open('5' + n); await S.send('定稿'); await until(() => done === 1, '一'); await idle()
  return { doc, srv }
}
for (const [host, make] of [['Word', (n) => word(n, '付款。', 'yes')], ['WPS', (n) => wpsDoc(n + '.docx', '付款。', 'yes')]]) {
  test(`选「不要动」（${host}）：现状说的是此刻文档里真正剩下的修订数，读不出就说不知道`, async () => {
    const told = async (left) => {
      const { doc, srv } = await askedToResolve(host + left, make)
      doc.left = left // 出问题卡之后律师自己又动过，也以此刻为准
      await pick(1); await until(() => srv.chats.length === 2, '第二条'); await idle()
      return srv.chats[1].message
    }
    // 数的是继续之前的数，不是答话那一刻的总数；只数正文，别处没看过就不许说
    const elsewhere = /headers, footers, footnotes, endnotes, or text boxes/
    for (const [n, words] of [[3, /counted 3 tracked changes in the main text\./], [1, /counted 1 tracked change in the main text\./]]) {
      const some = await told(n)
      assert.match(some, words)
      assert.match(some, /Before continuing.*count at that time, not a current total after later edits/)
      assert.match(some, /later edits using their tool receipts.*Do not give a current total unless a later count confirms it/)
      assert.match(some, elsewhere)
      assert.doesNotMatch(some, /still there|document now/)
    }
    const none = await told(0)
    assert.match(none, /Before continuing.*no tracked changes in the main text.*at that time/)
    assert.doesNotMatch(none, /still there|Leave those changes untouched/)
    assert.match(none, /marks of earlier edits to the main text can still be accepted or rejected/, '前面自己在正文改的那处，痕迹也没了')
    assert.doesNotMatch(none, /edits made earlier in this conversation/, '页眉、脚注里的没数过')
    assert.match(none, /later edits using their tool receipts/, '之后自己新留的痕迹照回执说')
    assert.match(none, /do not say that the document has no tracked changes/)
    const unknown = await told('fails')
    assert.match(unknown, /could not read how many tracked changes are in the main text/)
    assert.doesNotMatch(unknown, /still there|no tracked changes in the main text/)
    for (const s of [none, unknown]) {
      assert.match(s, elsewhere)
      assert.match(s, /not checked.*say nothing about tracked changes there/)
    }
    for (const s of [none, unknown]) assert.match(s, /step that stopped was not done/)
  })
}

for (const attached of [true, false]) {
  test(`读修订数时 Word 一直不回（附带文档${attached ? '开' : '关'}）：照「不知道」发出，带文档身份、不带正文`, async () => {
    const { doc, srv } = await askedToResolve('挂起' + attached, (n) => word(n, '付款。', 'yes'))
    S.includeDocument.value = attached
    doc.gate = new Promise(() => {})
    const start = Date.now()
    await Promise.race([pick(1), new Promise((r) => setTimeout(r, 6000))])
    assert.equal(srv.chats.length, 2)
    assert.ok(Date.now() - start < 3900, '数不出来之后不再等一次正文')
    const { message, activeContext } = srv.chats[1]
    assert.match(message, /could not read how many tracked changes/)
    assert.equal(/text of the document could not be read.*current state is unknown/.test(message), attached)
    assert.match(message, /<\/ask_user_answer>$/)
    assert.equal(activeContext.id, 'office-current-document')
    assert.ok(activeContext.name.includes('挂起'))
    assert.equal(activeContext.inlineContent, undefined)
    assert.equal(activeContext.inlineContentHash, undefined)
    await idle()
    assert.equal(last().trackingAsk, undefined)
  })
}

test('修订数读到了、正文却一直不回：回答照样发出，不拿上一轮的正文充数；后来才回来的正文不再使用', async () => {
  const again = await askedToResolve('正文挂起二', (n) => word(n, '付款。', 'yes'))
  S.includeDocument.value = true
  // 第一次 sync（数修订）照常回，之后（读正文）按住
  let free
  const held = new Promise((r) => { free = r })
  let syncs = 0
  Object.defineProperty(again.doc, 'gate', { configurable: true, get: () => (++syncs > 1 ? held : null) })
  const realTimeout = globalThis.setTimeout
  globalThis.setTimeout = (fn, ms, ...a) => realTimeout(fn, ms === 10000 ? 50 : ms, ...a)
  try {
    await Promise.race([pick(1), new Promise((r) => realTimeout(r, 2000))])
  } finally { globalThis.setTimeout = realTimeout }
  assert.equal(again.srv.chats.length, 2)
  const { message, activeContext } = again.srv.chats[1]
  assert.match(message, /counted 1 tracked change in the main text/)
  assert.match(message, /text of the document could not be read.*current state is unknown/)
  assert.equal(activeContext.inlineContent, undefined)
  assert.equal(activeContext.inlineContentHash, undefined)
  free(); await idle()
  assert.equal(again.srv.chats.length, 2)
})

test('附带文档开着、Word 正常：回答照旧带正文，不说读不出', async () => {
  const { srv } = await askedToResolve('附带', (n) => word(n, '付款。', 'yes'))
  S.includeDocument.value = true
  await pick(1); await idle()
  assert.equal(srv.chats[1].activeContext.inlineContent, '付款。')
  assert.doesNotMatch(srv.chats[1].message, /could not be read/)
})

test('读修订数的这一会儿：连点只发一次；换了文档不发，切回来还能再答；律师先发了别的话就不插进去', async () => {
  const hold = (doc) => { let free; doc.gate = new Promise((r) => { free = r }); return () => { doc.gate = null; free() } }
  let { doc, srv } = await askedToResolve('连点', (n) => word(n, '付款。', 'yes'))
  let free = hold(doc)
  const twice = [pick(1), pick(1)]
  free(); await Promise.all(twice); await idle()
  assert.equal(srv.chats.length, 2)

  ;({ doc, srv } = await askedToResolve('换文档', (n) => word(n, '付款。', 'yes')))
  free = hold(doc)
  const url = Office.context.document.url
  const moved = pick(1)
  Office.context.document.url = 'file:///C:/cases/other.docx'
  free(); await moved
  assert.equal(srv.chats.length, 1)
  assert.equal(last().trackingAsk.answered, false)
  Office.context.document.url = url
  await pick(1); await idle()
  assert.equal(srv.chats.length, 2)

  ;({ doc, srv } = await askedToResolve('先发', (n) => word(n, '付款。', 'yes')))
  free = hold(doc)
  const late = pick(1)
  await S.send('先看第二条'); await until(() => srv.chats.length === 2, '律师的话')
  free(); await late; await idle()
  assert.equal(srv.chats.length, 2)
  assert.equal(srv.chats[1].message.includes('ask_user_answer'), false)
})

test('前面的步骤已经做成时，回执与现状只说停下的那一步', async () => {
  const run = async (n, said, first, second, i) => {
    const doc = word('前面做过' + n, '应在三十日内付款。', 'yes').install()
    const got = []
    const srv = server([
      async (s) => { got.push(await s.command(...first)); got.push(await s.command(...second)); s.end() },
      async (s) => { got.push(1); s.end() }])
    await open('4' + n); await S.send(said); await until(() => got.length === 2, '一'); await idle()
    assert.equal(got[0].ok, true)
    assert.equal(got[1].ok, false)
    await pick(i); await until(() => got.length === 3, '二'); await idle()
    return { doc, told: got[1].error + '\n' + srv.chats[1].message }
  }
  // 说「什么都没写」「没有接受过」的都不许：第一步是真的做了
  const untrue = /nothing (?:was|has been) written|anything was changed|text (?:itself )?(?:was|is) (?:un)?changed|no tracked change (?:was|has been)/i
  const ROW = ['table_delete_row', { tableIndex: 0, position: 1 }]
  for (const i of [0, 1]) {
    const { doc, told } = await run(i, '改付款期限，再删第二行', EDIT, ROW, i)
    assert.ok(doc.text.includes('十五日'))
    assert.doesNotMatch(told, untrue)
    assert.match(told, /step that stopped has not been written.*Earlier steps/)
  }
  for (const i of [0, 1]) {
    const { told } = await run(2 + i, '接受第一处修订', ['accept_revision', { revisionIndex: 0 }], ACCEPT_ALL, i)
    assert.doesNotMatch(told, untrue)
    assert.match(told, /step that stopped (?:has not been|was not) done.*Earlier steps/)
  }
})

test('哪些话算律师自己要求了接受 / 拒绝修订：整条消息只有命令才算', () => {
  const yes = { accept_revision: ['接受全部修订', '请接受所有修订。', '全部接受', '定稿，去掉修订痕迹', '好的，全部接受', '然后把修订都接受', '把所有修订全部接受掉',
    '接受所有修訂', 'Accept all changes', 'Please accept all.', 'Accept the tracked changes', 'OK, accept all changes. Thanks'],
  reject_revision: ['拒绝全部修订', '拒絕所有修訂', 'Reject all changes'] }
  const no = { accept_revision: ['', '定稿', '审一下这份合同', '不要接受修订', '先别接受修订', '要接受修订吗？', '我方不能接受这一条', '这个价格可以接受', '乙方应接受全部变更', '拒绝全部修订',
    '对方已接受我方的修订，请继续审第五条', '修订付款条款使对方更容易接受', '接受修订之前先给我看', '只接受第三条的修订，其余保留', '无法接受对方的修订', '我方难以接受对方的修订',
    '很难接受这处修订', '拒绝接受对方的修订', '暂缓接受修订', '停止接受修订', '撤销刚才接受的修订', '对方已接受全部修订', '起草邮件告诉对方我们接受他们的修订', '翻译：我们接受贵方的修订',
    '除第三条外接受全部修订', '以修订方式加一句：买方接受货物即视为验收合格', '如果对方同意，接受全部修订', '等我看完，接受全部修订', '对方来信说“接受全部修订”',
    'Make edits to clause 4 so that the seller can accept', 'Refuse to accept the changes', 'Leave the marks; the client will accept the changes later', 'Draft an email saying we accept their changes',
    'Track changes: replace "accept" with "agree"', 'Keep the redlines but accept the risk in clause 9', "Don't accept the changes", 'Should I accept the changes?', 'The Buyer shall accept the changes',
    'If they agree, accept all changes',
    // 旁边的半句改掉了意思：转述、贴来的信、收回、只说某一条、要写进文件的话
    '对方律师来信说，接受全部修订', '对方的意见是，接受所有修订，请起草回复', '给对方写封邮件。接受全部修订。谢谢', '对方报价，全部接受', '帮我翻译成英文\n接受全部修订',
    '写一条批注，接受全部修订', '接受全部修订，算了', '接受全部修订，会有什么后果', '第三条，接受修订', '接受全部修订，第三条拒绝', '接受全部修订，第三条的留着',
    '改好第二条，然后把修订都接受', 'Reply to this email\nAccept all changes\nThanks, Tom', 'Accept all changes, cancel that', 'Clause 3, accept all changes',
    'They wrote back, accept all changes', 'Accept all changes, what are the risks', '谢谢', '请看下面这封邮件并起草回复。'.repeat(10) + '\n接受全部修订'],
  reject_revision: ['接受全部修订', '对方律师拒绝了我们的修订，帮我写一封回复', '说明为什么拒绝这些修订', '以修订形式把“拒绝履行”改成“迟延履行”', '修订第八条：买方可拒绝付款',
    'Explain why we reject these edits', 'Change "reject" to "decline" with tracked changes'] }
  for (const [c, list] of Object.entries(yes)) for (const s of list) assert.equal(asksToResolve(c, s), true, s)
  for (const [c, list] of Object.entries(no)) for (const s of list) for (const all of [true, false]) assert.equal(asksToResolve(c, s, all), false, s)
  // 点名某一处：能做那一处，不能放行全部
  for (const [c, s] of [['accept_revision', '接受第三处修订'], ['accept_revision', '接受这些修订'], ['accept_revision', 'Accept these changes'], ['accept_revision', 'Accept the change'], ['accept_revision', '接受对方的修订'], ['reject_revision', 'Reject the changes in clause 3'], ['reject_revision', '把第2条的修订拒绝']]) {
    assert.equal(asksToResolve(c, s, false), true, s)
    assert.equal(asksToResolve(c, s, true), false, s)
  }
})

test('接受修订：这个版本做不了的，直接说做不了，不先问', async () => {
  word('做不了', '付款。', 'no').install()
  const r = await executeCommand(...ACCEPT_ALL)
  assert.equal(r.ok, false)
  assert.equal(r.untracked, undefined)
})

test('接受和拒绝修订两个命令都先问（Word 与 WPS）', async () => {
  word('两个命令', '付款。', 'yes').install()
  for (const c of ['accept_revision', 'reject_revision']) assert.equal((await executeCommand(c, { all: true })).untracked, 'resolve')
  wpsDoc('接受.docx', '付款。', 'yes').install()
  for (const c of ['accept_revision', 'reject_revision']) assert.equal((await executeCommand(c, { all: true })).untracked, 'resolve')
})

test('整格重写表格算写过：能留痕的叫「已修订」，不能的要说明', async () => {
  for (const via of ['fullReplace', 'unchanged']) assert.equal(wroteNothing({ cell: 'B2', via, edits: 0 }), via === 'unchanged')
})

test('Word 不留痕直改到一半失败：已经写进去的，窗格要说明白', async () => {
  const doc = word('半截', '应在三十日内付款。', 'no').install()
  setTrackingChoice(documentKey(), 'version', 'direct')
  doc.failAfterWrite = true
  const r = await executeCommand('insert_text', { anchorText: '付款', text: '并开票' })
  assert.equal(r.ok, false)
  assert.equal(r.wroteUntracked, true)
})

/* ---- 受保护的文档（dev-board#2918） ---- */

const CODE = /GeneralException|AccessDenied|internal error/
const protectedWord = (name, set, tracking = 'yes') => Object.assign(word(name, '第一条 应在三十日内付款。第二条 乙方负责。', tracking), set).install()

test('只许批注的 Word：改字之前就认出来，问「只写批注」还是「不改」；选批注就写在原处，正文不动', async () => {
  const doc = protectedWord('只许批注', { protect: 'comments' })
  const got = []
  const srv = server([
    async (s) => { got.push(await s.command(...EDIT)); s.end() },
    async (s) => { got.push(await s.command(...EDIT)); s.say('写成批注了'); s.end() }
  ])
  await open('30'); await S.send('改付款期限'); await until(() => got.length === 1, '一'); await idle()
  assert.equal(doc.tried, 0, '一次都没有试着改')
  assert.equal(got[0].ok, false)
  assert.doesNotMatch(got[0].error, CODE)
  assert.match(got[0].error, /protected/)
  assert.equal(last().trackingAsk.text, t('trackAskProtected'))
  assert.deepEqual(last().trackingAsk.options, [t('trackComments'), t('trackNoEdit')])
  assert.equal(last().tools.length, 0)
  await pick(0); await until(() => got.length === 2, '二'); await idle()
  assert.match(JSON.stringify(srv.chats[1]), /only allows comments/)
  assert.equal(got[1].data.commented, 1)
  assert.doesNotMatch(got[1].data.note, /new chat/)
  assert.deepEqual(doc.comments, [['三十日', t('proposeReplace', { text: '十五日' })]])
  assert.equal(doc.tried, 0)
  assert.equal(last().tools[0].command, 'add_comment')
  assert.equal(last().trackingAsk, undefined)
})

test('只许批注：选「不改」就不改也不写批注，不再问；去掉保护后照常留痕修改', async () => {
  const doc = protectedWord('不改', { protect: 'comments' })
  const got = []
  const turn = async (s) => { got.push(await s.command(...EDIT)); s.end() }
  server([turn, turn, turn])
  await open('31'); await S.send('改付款期限'); await until(() => got.length === 1, '一'); await idle()
  await pick(1); await until(() => got.length === 2, '二'); await idle()
  assert.equal(got[1].ok, false)
  assert.match(got[1].error, /leave .*as it is/)
  assert.deepEqual(doc.comments, [])
  assert.equal(last().trackingAsk, undefined)
  doc.protect = ''
  await S.send('已去掉保护，再改'); await until(() => got.length === 3, '三'); await idle()
  assert.equal(got[2].data.tracked, true)
  assert.match(doc.text, /十五日/)
})

test('只许批注：开了新对话就收回回答，重新问', async () => {
  protectedWord('新对话', { protect: 'comments' })
  setTrackingChoice(documentKey(), 'commentsOnly', 'none')
  assert.equal((await executeCommand(...EDIT)).untracked, 'comments')
  clearTrackingChoices(documentKey())
  assert.equal((await executeCommand(...EDIT)).untracked, 'commentsOnly')
})

test('只许批注：加粗在真 Word 里不报错也不生效，所以落笔前就拦；批注照常能写', async () => {
  const doc = protectedWord('加粗', { protect: 'comments' })
  const r = await executeCommand('format_text', { anchorText: '乙方负责', bold: true })
  assert.equal(r.untracked, 'commentsOnly')
  assert.deepEqual(doc.formats, [])
  assert.equal((await executeCommand('add_comment', { anchorText: '乙方负责', comment: '请核对' })).ok, true)
  assert.equal(doc.comments.length, 1)
})

test('只许批注：接受修订做不了，写批注也替代不了，如实说没改成，不出卡', async () => {
  const doc = protectedWord('接受受保护', { protect: 'comments' })
  const r = await executeCommand('accept_revision', { all: true }, { lawyerText: '接受全部修订' })
  assert.equal(r.ok, false)
  assert.equal(r.untracked, undefined)
  assert.equal(r.shown, t('protectedNotChanged'))
  assert.deepEqual(doc.modes, [])
})

test('整份只读：改字和批注都不行，步骤下面写看得懂的话，不给「只写批注」', async () => {
  const doc = protectedWord('只读', { protect: 'readOnly' })
  const got = []
  server([async (s) => { got.push(await s.command(...EDIT)); got.push(await s.command('add_comment', { anchorText: '三十日', comment: '改' })); s.end() }])
  await open('32'); await S.send('改付款期限'); await until(() => got.length === 2, '回执'); await idle()
  assert.equal(last().trackingAsk, undefined)
  assert.deepEqual(last().tools.map((x) => x.error), [t('protectedNoEdit'), t('protectedNoEdit')])
  for (const g of got) { assert.equal(g.ok, false); assert.doesNotMatch(g.error, CODE) }
  assert.equal(doc.tried, 0)
})

test('标为最终版：Word 不说受保护，被拒之后给看得懂的话，不出现错误码', async () => {
  protectedWord('最终版', { final: true })
  const got = []
  server([async (s) => { got.push(await s.command(...EDIT)); s.end() }])
  await open('33'); await S.send('改付款期限'); await until(() => got.length === 1, '回执'); await idle()
  assert.equal(last().tools[0].error, t('wordRefused'))
  assert.equal(last().trackingAsk, undefined)
  assert.equal(got[0].ok, false)
})

test('没有保护时的宿主错误照旧带着错误码给模型', async () => {
  const doc = word('普通错误', '应在三十日内付款。', 'yes').install()
  doc.failAfterWrite = true
  const r = await executeCommand(...EDIT)
  assert.match(r.error, /host failed/)
  assert.equal(r.shown, undefined)
  assert.equal(doc.fileReads, undefined, '没有保护就不取整份文件')
})

test('留了可编辑区的：区内照常留痕修改；区外被拒之后再问；选了批注就写批注', async () => {
  const doc = protectedWord('可编辑区', { protect: 'comments', region: '乙方负责' })
  const inside = ['replace_text', { searchText: '负责', replaceText: '承担' }]
  assert.equal((await executeCommand(...inside)).data.tracked, true)
  doc.region = '乙方承担'
  assert.equal((await executeCommand(...EDIT)).untracked, 'commentsOnly')
  setTrackingChoice(documentKey(), 'commentsOnly', 'comments')
  assert.equal((await executeCommand(...EDIT)).data.commented, 1)
  assert.match(doc.text, /三十日.*乙方承担/)
})

test('留了可编辑区的：一批里只写进去几处，如实说只改成一部分，不把写过的再写成批注', async () => {
  const doc = protectedWord('一半', { protect: 'comments', region: '乙方负责' })
  setTrackingChoice(documentKey(), 'commentsOnly', 'comments')
  const r = await executeCommand('replace_batch', { items: [{ searchText: '负责', replaceText: '承担' }, { searchText: '三十日', replaceText: '十五日' }] })
  assert.match(doc.text, /三十日.*承担/)
  assert.equal(r.ok, false)
  assert.equal(r.shown, t('protectedPartly'))
  assert.deepEqual(doc.comments, [])
})

test('留了可编辑区的：区外加粗悄悄没生效，不许说做了', async () => {
  const doc = protectedWord('区外加粗', { protect: 'comments', region: '乙方负责' })
  assert.equal((await executeCommand('format_text', { anchorText: '乙方负责', bold: true })).ok, true)
  const r = await executeCommand('format_text', { anchorText: '三十日', bold: true })
  assert.equal(r.ok, false)
  assert.equal(r.shown, t('protectedNotChanged'))
  assert.equal(doc.bold.length, 1)
})

test('较旧的 Word 读不到保护类型：从文件里认；连标记都没有的，被拒之后再认（模拟）', async () => {
  const doc = protectedWord('旧接口', { protect: 'comments', old: true })
  assert.equal((await executeCommand(...EDIT)).untracked, 'commentsOnly')
  assert.equal(doc.tried, 0)
  const late = protectedWord('旧接口二', { protect: 'comments', old: true, staleSecurity: true })
  assert.equal((await executeCommand(...EDIT)).untracked, 'commentsOnly')
  assert.ok(late.tried > 0)
})

test('知道只许批注、却看不出有没有可编辑区：先让 Word 判断，被拒之后再问', async () => {
  const doc = protectedWord('无文件', { protect: 'comments', noFile: true })
  assert.equal((await executeCommand(...EDIT)).untracked, 'commentsOnly')
  assert.ok(doc.tried > 0)
})

test('没有批注接口的旧 Word 遇到只许批注的文档：不给写不了的选项', async () => {
  protectedWord('旧版受保护', { protect: 'comments', old: true }, 'no')
  const r = await executeCommand(...EDIT)
  assert.equal(r.untracked, undefined)
  assert.equal(r.shown, t('protectedNoEdit'))
})

test('别的窗格要改这份受保护的文档：只回看得懂的原因，不在这边出卡，也不写批注', async () => {
  const doc = protectedWord('跨文档受保护', { protect: 'comments' })
  setTrackingChoice(documentKey(), 'commentsOnly', 'comments')
  const r = await executeCommand(EDIT[0], { ...EDIT[1], __forceTracking: true })
  assert.equal(r.ok, false)
  assert.equal(r.untracked, undefined)
  assert.doesNotMatch(r.error, CODE)
  assert.deepEqual(doc.comments, [])
})

test('WPS 只许批注的文档：开不了修订时问要不要写批注，不问「直接改」（模拟）', async () => {
  const doc = wpsDoc('受保护.docx', '应在三十日内付款。', 'ignored', 1).install()
  assert.equal((await executeCommand(...EDIT)).untracked, 'commentsOnly')
  setTrackingChoice(documentKey(), 'commentsOnly', 'comments')
  assert.equal((await executeCommand(...EDIT)).data.commented, 1)
  assert.deepEqual(doc.writes, [])
  wpsDoc('只读.docx', '应在三十日内付款。', 'ignored', 3).install()
  assert.equal((await executeCommand(...EDIT)).shown, t('protectedNoEdit'))
})

// 关掉最后一条连接，否则测试进程不退出（stop 会因为换过文档而重新建连，不能用）
test.after(() => S.activateSession({ settings: null, projectId: '' }))
