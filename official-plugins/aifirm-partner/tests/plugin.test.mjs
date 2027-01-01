// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// AI Firm (pluginId aifirm-partner): locales, the manifest contract, and the panel-only tool names the desk calls.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'

const root = new URL('../', import.meta.url)
const read = (p) => readFileSync(new URL(p, root), 'utf8')
const manifest = JSON.parse(read('manifest.json'))
const LOCALES = ['ar-SA', 'de-DE', 'el-GR', 'en-US', 'es-ES', 'fr-FR', 'hi-IN', 'id-ID', 'it-IT', 'ja-JP', 'ko-KR', 'ms-MY', 'nl-NL', 'pt-BR', 'ru-RU', 'th-TH', 'tr-TR', 'vi-VN', 'zh-CN', 'zh-TW']
const load = (loc) => JSON.parse(read(`l10n/${loc}.json`))
const vars = (s) => (String(s).match(/\{\w+\}/g) || []).sort().join(',')

test('all 20 locales have the same keys and placeholders', () => {
  assert.deepEqual(readdirSync(new URL('l10n/', root)).filter((n) => n.endsWith('.json')).map((n) => n.slice(0, -5)).sort(), LOCALES)
  const zh = load('zh-CN')
  for (const loc of LOCALES) {
    const d = load(loc)
    assert.deepEqual(Object.keys(d).sort(), Object.keys(zh).sort(), loc)
    for (const k of Object.keys(zh)) { assert.equal(vars(d[k]), vars(zh[k]), `${loc} ${k}`); assert.ok(String(d[k]).trim(), `${loc} ${k}`) }
  }
})

test('every panel key and dynamic CLAWS transcript event the code uses is defined', () => {
  const zh = load('zh-CN')
  const src = ['web/matters.js', 'web/panel.js', 'web/card.js'].map(read).join('\n')
  const used = new Set([...src.matchAll(/\bt\('([\w.]+[\w])'/g)].map((m) => 'panel.m.' + m[1]).filter((k) => !k.startsWith('panel.m.panel.')))
  for (const ev of ['draft', 'lawyer_version', 'review_requested', 'signed', 'consult_requested', 'lawyer_selected']) {
    used.add('panel.m.event.' + ev)
  }
  const missing = [...used].filter((k) => !(k in zh) && !(k.replace('panel.m.', 'panel.') in zh))
  assert.deepEqual(missing, [])
  const l10nJs = read('web/panel-l10n.js')
  assert.ok(l10nJs.includes('"panel.m.event.lawyer_selected"'), 'panel-l10n.js includes synced event.lawyer_selected')
})

test('the lawyer marks a version reviewed; the wording never says the lawyer signs', () => {
  for (const loc of ['zh-CN', 'zh-TW']) {
    for (const [k, v] of Object.entries(load(loc))) assert.doesNotMatch(String(v), /签署|簽署|签发|簽發/, `${loc} ${k}`)
  }
})

// Owner 11-27: the lawyer never finalises; the client makes the final decision. Desk strings say "Mark reviewed" (标记已审阅).
test('no locale says the lawyer finalises (finalise / 审定 / 定稿); the sign-off is "Mark reviewed"', () => {
  const BANNED = /finali[sz]|finaliz|審定|审定|定稿|確定稿/i
  for (const loc of LOCALES) {
    for (const [k, v] of Object.entries(load(loc))) assert.doesNotMatch(String(v), BANNED, `${loc} ${k}`)
  }
  for (const f of ['web/panel-l10n.js', 'manifest.json', 'README.md']) assert.doesNotMatch(read(f), BANNED, f)
  assert.equal(load('en-US')['panel.m.action.signoff'], 'Mark reviewed')
  assert.equal(load('zh-CN')['panel.m.action.signoff'], '标记已审阅')
  assert.equal(load('en-US')['panel.m.status.signed'], 'Reviewed')
  assert.equal(load('zh-CN')['panel.m.status.signed'], '已审阅')
})

test('manifest: unique panel-only tools, the JAR it declares, views, connection and operation cap', () => {
  assert.equal(manifest.id, 'aifirm-partner')
  assert.deepEqual(manifest.tools.map((t) => t.name), ['aifirmPartnerPutDocx', 'aifirmPartnerReadDocx'])
  assert.ok(manifest.tools.every((t) => t.agent === false), 'tools are for the panel only, never the AI chat')
  assert.deepEqual(manifest.backendJars, [`aifirm-partner-${manifest.version}.jar`])
  const pom = read('backend/pom.xml')
  assert.ok(pom.includes(`<artifactId>aifirm-partner</artifactId><version>${manifest.version}</version>`), 'pom version = manifest version')
  const views = manifest.contributes.views
  assert.deepEqual(views.map((v) => [v.placement, v.scope]), [['workspace', 'global'], ['sidebar', 'global']])
  const conn = manifest.contributes.connections[0]
  assert.equal(conn.baseUrl, 'https://ai-firm.aiworkdeck.com')
  assert.ok(Object.keys(conn.operations).length <= 30, 'the host caps a connection at 30 operations')
  const desk = read('web/matters.js')
  for (const t of manifest.tools) assert.ok(desk.includes(`'${t.name}'`), t.name)
  const firm = read('web/firm.js')
  // US office only (dev-board#2056): since the Draft AI split (2026-11-28) the server serves AI WorkDeck lawyers the
  // US office alone; office=tw calls answer 404 unknown_office (the 台北 tab's "Service returned HTTP 404").
  assert.match(firm, /"offices":\["sv"\]/)
  assert.equal(manifest.version, '1.0.17')
  assert.equal(manifest.minHostVersion, '0.89.0')
  assert.equal(conn.auth.type, 'awd-account')
  assert.equal(conn.operations.marketplacePreview.anonymousFallback, true)
})

// dev-board#2056 (owner 12-08): one plain name everywhere; no 律师端 / lawyer desk / Venture AI / Draft AI.
// Owner 12-12: that name is now "Summit Legal" (was "AI Firm"); the ban list is unchanged.
const OLD_NAMES = /律师端|律師端|Venture AI|Draft AI|[Ll]awyer [Dd]esk|lawyer side/
test('named Summit Legal in the manifest, views, connection and every locale; "AI Firm" is gone from reader-facing text', () => {
  assert.equal(manifest.name, 'Summit Legal')
  assert.deepEqual(manifest.contributes.views.map((v) => v.name), ['Summit Legal', 'Summit Legal'])
  assert.equal(manifest.contributes.connections[0].label, 'Summit Legal')
  assert.doesNotMatch(JSON.stringify(manifest), /AI Firm/)
  assert.doesNotMatch(JSON.stringify(manifest), OLD_NAMES)
  for (const loc of LOCALES) {
    const d = load(loc)
    for (const k of ['plugin.name', 'view.main.name', 'view.card.name', 'panel.m.title']) assert.equal(d[k], 'Summit Legal', `${loc} ${k}`)
    for (const [k, v] of Object.entries(d)) { assert.doesNotMatch(String(v), OLD_NAMES, `${loc} ${k}`); assert.doesNotMatch(String(v), /AI Firm|Mallesons|KWM/, `${loc} ${k}`) }
    // Summit Legal GM 12-15: author and speaker labels say "Summit Legal AI" (untranslated); never AI 律师 / AI 律所.
    for (const k of ['panel.m.by.ai', 'panel.m.who.assistant']) assert.equal(d[k], 'Summit Legal AI', `${loc} ${k}`)
    for (const k of ['panel.m.event.draft', 'panel.m.section.notes', 'panel.m.consult.by.ai']) assert.match(d[k], /Summit Legal AI/, `${loc} ${k}`)
    for (const [k, v] of Object.entries(d)) assert.doesNotMatch(String(v), /AI ?律[师師所]/, `${loc} ${k}`)
    assert.doesNotMatch(d['plugin.description'], /Taipei|台北|タイペイ|타이베이/, `${loc} description promises Taipei`)
  }
  for (const f of ['web/panel-l10n.js', 'web/index.html', 'web/card.html', 'web/matters.js', 'web/panel.js', 'web/card.js']) assert.doesNotMatch(read(f), OLD_NAMES, f)
  // shipped in the zip and shown as the iframe title: no old product name
  for (const f of ['README.md', 'web/index.html', 'web/card.html', 'assets/icon.svg']) assert.doesNotMatch(read(f), /AI Firm|Event Lead Portal/, f)
})

// #2069 (film 3, screening session): one pair of names for the two lists on the desk and the client page.
test('the two lists are "Open points" and "For the lawyer to verify" (待商定事项 / 待律师确认)', () => {
  const want = { 'en-US': ['Open points', 'For the lawyer to verify'], 'zh-CN': ['待商定事项', '待律师确认'], 'zh-TW': ['待商定事項', '待律師確認'] }
  for (const [loc, [flags, verify]] of Object.entries(want)) {
    const d = JSON.parse(read(`l10n/${loc}.json`))
    assert.equal(d['panel.m.section.flags'], flags, loc)
    assert.equal(d['panel.m.section.checkpoints'], verify, loc)
  }
  for (const n of readdirSync(new URL('l10n/', root))) {
    const d = JSON.parse(read('l10n/' + n))
    assert.ok(!/red flag|reviewing lawyer|风险提示|風險提示|审阅律师判断|審閱律師判斷/i.test(d['panel.m.section.flags'] + d['panel.m.section.checkpoints']), n)
  }
})

// #2069 (screening session A, B): a firm's own desk (the server answers desk: 'firm') shows the firm's matters only.
test('firm desk: no marketplace, pass or profile prompts, one count row, one primary step by state', () => {
  const js = read('web/matters.js')
  assert.match(js, /S\.firm = Boolean\(matRes && matRes\.desk === 'firm'\)/)
  // A firm desk keeps Matters, plus Framing calls when framing.js is loaded (#2069 B3b); the tab row hides with one tab.
  assert.match(js, /if \(S\.firm && S\.tab !== 'framing'\) S\.tab = 'matters'/)
  assert.match(js, /\]\.filter\(\(\[k\]\) => !S\.firm \|\| k === 'matters'\)/)
  assert.match(js, /\$\('mp-tabs'\)\.hidden = tabs\.length < 2/)
  assert.match(js, /if \(!mp\.profileComplete && !S\.firm\)/)
  assert.match(js, /active && S\.billing\.expiresAt && !S\.firm/)
  assert.match(js, /profBtn\.hidden = !active \|\| Boolean\(S\.firm\)/)
  assert.match(js, /\$\('m-kpis'\)\.hidden = Boolean\(S\.firm\)/)
  assert.match(js, /S\.firm && S\.counts\[s\] \? ' · ' \+ S\.counts\[s\]/)
  // The bar: the state's primary (accept → share changes → apply · mark reviewed; save while editing), then Open in Word
  // and Schedule call, then More (which keeps Mark reviewed while a change step is the primary).
  assert.match(js, /accept \|\| saveVer \|\| stepBtn \|\| firmSign, saveVer \? firmSign : null, h\('span', \{ class: 'sep' \}\), docBtns\[1\], saveVer \? null : clientBtns\[0\], firmMore/)
})

// #2069 screening polish: no empty "—" rows in the review request; the header link looks like the buttons beside it.
test('review request shows only rows with a value; link buttons are not underlined', () => {
  const js = read('web/matters.js')
  assert.match(js, /\]\.filter\(\(\[, v\]\) => v\)/)
  assert.ok(!/h\('dd', \{\}, r\.parties \|\| '—'\)/.test(js) && !/lawyerOf\(d\) \|\| '—'/.test(js))
  assert.match(read('web/panel.css'), /a\.awd-btn, a\.awd-btn:hover \{ text-decoration: none;/)
})

// #2069 B4: AI's head start on the desk (AI Firm server src/desk-review.js): the summary with its empty / loading / failed
// states, each suggestion under its item with Accept / Reject / Modify, and the changes to agree.
test('desk review: summary states, suggestions under each item, decisions through the two declared operations', () => {
  const js = read('web/matters.js')
  const m = JSON.parse(read('manifest.json'))
  const ops = m.contributes.connections[0].operations
  assert.deepEqual(ops.matterReviewPrepare, { path: '/api/portal/matter/review-prepare', method: 'POST' })
  assert.deepEqual(ops.matterReviewDecide, { path: '/api/portal/matter/review-decide', method: 'POST' })
  for (const s of ["t('review.empty')", "t('review.loading')", "t('review.failed')", "t('review.retry')", "t('changes.empty')"]) assert.ok(js.includes(s), s)
  assert.match(js, /R && R\.version === latest\.n \? sugg\('flag:' \+ f\.id\) : null/)
  assert.match(js, /sugg\(keyOf\('check', c\)\)/)
  assert.match(js, /sugg\(keyOf\('ask', q\.text\)\)/)
  assert.match(js, /call\('matterReviewDecide', \{ id: S\.selected, key, decision/)
  assert.match(js, /actions, editingNote, nativeBlock\(\), aiHead, changesEl,/)
  const en = JSON.parse(read('l10n/en-US.json')), zh = JSON.parse(read('l10n/zh-CN.json'))
  assert.equal(en['panel.m.changes.title'], 'Changes to agree · {n}')
  assert.equal(zh['panel.m.review.title'], '对话摘要')
  assert.equal(zh['panel.m.sugg.accept'], '接受')
})

test('framing calls (#2069 B3b): every fr.* key defined; a booked call goes on the chosen calendar once, as a MEETING, with a notice; no recording', () => {
  const zh = load('zh-CN'), fr = read('web/framing.js')
  const used = new Set([...fr.matchAll(/(?<![.\w])t\('([\w.]+)'/g), ...fr.matchAll(/(?<![.\w])t\([^()]*\? '(\w+)' : '(\w+)'\)/g)].flatMap((m) => m.slice(1)).filter((k) => k && !k.endsWith('.')))
  for (const s of ['requested', 'scheduled', 'planned']) used.add('stage.' + s)
  assert.deepEqual([...used].filter((k) => !('panel.m.fr.' + k in zh)), [])
  assert.match(fr, /'calendar', 'create', \{ data: \{ projectId: F\.cal\.project, type: 'MEETING'/)
  assert.match(fr, /const callKey = \(m\) => m\.id \+ '@' \+ m\.consult\.scheduledAt/)
  assert.match(fr, /if \(F\.cal\.project && !rec\.task && !rec\.unsure\)/, 'never twice, never before a project is chosen')
  assert.match(fr, /notifications\.publish\(\{ eventKey: 'framing\/' \+ k/)
  assert.doesNotMatch(fr, /'voice'/, 'recording needs the speech permission; not in this port')
  assert.ok(!manifest.permissions.includes('speech'))
  const html = read('web/index.html')
  assert.ok(html.indexOf('framing.js') > 0 && html.indexOf('framing.js') < html.indexOf('matters.js'), 'framing.js loads before matters.js')
  assert.match(html, /id="mp-framing"/)
  assert.equal(manifest.contributes.connections[0].operations.svConfig.method, 'GET')
  assert.match(read('web/matters.js'), /window\.AIF_FRAMING\.init\(/)
})

// #2069 B3b screening: firm tabs share one count style; no consent chip while recording is not offered; list text is
// clamped to two lines; the framing detail has exactly one primary action at a time (confirm -> brief -> plan -> send).
test('framing polish (#2069 B3b screening): tab names, no recording chip, two-line clamp, one primary at a time', () => {
  const fr = read('web/framing.js'), mj = read('web/matters.js'), css = read('web/panel.css')
  for (const loc of LOCALES) {
    const d = load(loc)
    assert.equal(d['panel.m.firm.tab.matters'], d['panel.mode.matters'] + ' · {n}', loc)
    assert.match(d['panel.m.fr.tab'], / · \{n\}$/, loc)
  }
  assert.match(mj, /t\(S\.firm \? 'firm\.tab\.matters' : 'mp\.tab\.matters', \{ n: S\.list\.length \}\)/)
  assert.doesNotMatch(fr, /clientConsent(Yes|No)/, 'recording is not offered: no consent chip')
  assert.doesNotMatch(fr, /\.slice\(0, 90\)/, 'no mid-word cut')
  assert.match(css, /#fr-list \.lead \.desc \{[^}]*-webkit-line-clamp: 2/)
  assert.doesNotMatch(fr, /class: '[^']*awd-btn-primary/, 'the primary class is only set by syncPrimary')
  for (const s of ['confirm', 'brief', 'generate', 'send']) assert.match(fr, new RegExp(`'data-step': '${s}'`))
  assert.match(fr, /b\.classList\.toggle\('awd-btn-primary', b\.dataset\.step === next\)/)
  assert.match(fr, /plan\.hidden = !memo\.value\.trim\(\)/, 'the plan block appears once there is a framework')
})

// #2069 B5: changes to agree go to the client, come back approved or questioned, and are applied before Mark reviewed.
test('changes to agree (#2069 B5): share, wait, share again, apply then mark reviewed', () => {
  const js = read('web/matters.js'), ops = manifest.contributes.connections[0].operations
  assert.deepEqual([ops.matterReviewShare, ops.matterReviewApply], [{ path: '/api/portal/matter/review-share', method: 'POST' }, { path: '/api/portal/matter/review-apply', method: 'POST' }])
  for (const loc of LOCALES) {
    const d = load(loc)
    assert.ok(d['panel.m.action.applySign'].endsWith(' · ' + d['panel.m.action.signoff']), loc + ': the apply button ends in Mark reviewed')
    for (const k of ['action.share', 'action.shareAgain', 'action.waiting', 'changes.shared', 'changes.editedOne', 'changes.editedMany', 'changes.applied', 'changes.reply.ask', 'toast.applied', 'err.draftChanged', 'event.proposal']) assert.ok(d['panel.m.' + k], loc + ' ' + k)
  }
  assert.equal(load('zh-CN')['panel.m.action.applySign'], '应用修改 · 标记已审阅')
  // The step logic, run on its own.
  const src = js.slice(js.indexOf('  const norm = '), js.indexOf('  async function shareChanges'))
  const proposalStep = new Function(src + '; return proposalStep')()
  const R = { status: 'ready', items: { a: { action: 'edit', old: 'x', new: 'y' }, b: { action: 'keep' } }, decisions: { a: { state: 'accepted' }, b: { state: 'accepted' } } }
  const item = (reply, extra = {}) => ({ key: 'a', action: 'edit', new: 'y', modified: false, reply, ...extra })
  assert.equal(proposalStep({ deskReview: { ...R, decisions: {} } }), 'review', 'nothing decided: review the items first (#2069 screening)')
  assert.equal(proposalStep({ deskReview: { ...R, decisions: { a: { state: 'rejected' }, b: { state: 'accepted' } } } }), 'sign', 'all handled, nothing to agree: mark reviewed')
  assert.equal(proposalStep({ deskReview: R }), 'share')
  assert.equal(proposalStep({ deskReview: R, proposal: { status: 'shared', items: [item(null)] } }), 'wait')
  assert.equal(proposalStep({ deskReview: R, proposal: { status: 'shared', items: [item({ state: 'ask', text: 'no' })] } }), 'wait')
  assert.equal(proposalStep({ deskReview: { ...R, decisions: { a: { state: 'modified', text: 'z  w' } } }, proposal: { status: 'shared', items: [item({ state: 'ask' })] } }), 'reshare')
  assert.equal(proposalStep({ deskReview: { ...R, decisions: { a: { state: 'modified', text: 'z  w' } } }, proposal: { status: 'shared', items: [item(null, { new: 'z w', modified: true })] } }), 'wait', 'whitespace does not count as a change')
  assert.equal(proposalStep({ deskReview: R, proposal: { status: 'shared', items: [item({ state: 'approved' })] } }), 'apply')
  assert.equal(proposalStep({ deskReview: R, proposal: { status: 'applied', items: [item({ state: 'approved' })] } }), 'sign')
  assert.equal(proposalStep({ deskReview: { status: 'ready', items: { c: { kind: 'check', action: 'keep' } }, decisions: { c: { state: 'accepted' } } } }), 'sign', 'an accepted keep changes nothing')
  assert.match(js, /const r = await call\('matterReviewApply', \{ id: S\.selected, lawyer: \(await profile\(\)\)\.name \|\| \(lc && lc\.name \? E\.pick\(lc\.name\) : ''\) \|\| '' \}\)[\s\S]{0,700}await signOff\(\)/, 'apply opens the Mark reviewed dialog')
})

// #2069 B5 screening round: what the client reads follows the lawyer's modification; the desk reads cleanly.
test('B5 screening fixes: modify retitles, versions count at once, Mark reviewed prefills, titles lead, no empty rows', () => {
  const m = read('web/matters.js'), fr = read('web/framing.js'), css = read('web/panel.css')
  // 1. The Modify box carries the title and reason the client sees, prefilled, and sends them with the new words.
  assert.match(m, /field\(t\('sugg\.modTitle'\), title\), field\(t\('sugg\.modWhy'\), why\)/)
  assert.match(m, /decide\(key, 'modify', area\.value, \{ title: title\.value, why: why\.value[ ,}]/)
  assert.match(m, /\{ text, \.\.\.own \}/)
  assert.match(m, /const titleOf = \(s, dd\) => \(dd && dd\.state === 'modified' && dd\.title\) \|\| said\(s\.title\)/)
  assert.match(m, /h\('div', \{ class: 'subj' \}, titleOf\(R\.items\[k\], dec\[k\]\)/)
  assert.match(m, /\[ownText\(dec\[k\]\), dec\[k\]\.title \|\| en\(R\.items\[k\]\.title\), dec\[k\]\.why \|\| en\(R\.items\[k\]\.why\)\]/, 'a new title or reason alone asks to share again')
  // 2. After apply the list row reads the new count before the dialog opens.
  assert.match(m, /S\.list = S\.list\.map\(\(m\) => \(m\.id === S\.selected \? \{ \.\.\.m, versions: r\.n \} : m\)\); renderList\(\); await load\(\) \}\s*\} catch/)
  // 3. Mark reviewed: saved profile first, else the assigned lawyer's card from the server.
  for (const [f, k] of [['name', 'name'], ['title', 'title'], ['admission', 'admissions'], ['firm', 'firm']]) assert.match(m, new RegExp(`p\\.${f} \\|\\| card\\('${k}'\\)`))
  // 6. The change's title is the strong line; its wording is secondary.
  assert.match(css, /\.changes-agree li > \.subj \{[^}]*font-weight: 600/)
  assert.match(css, /\.changes-agree li > \.diff, \.changes-agree li > \.ans \{[^}]*--awd-text-2/)
  // Firm records: no "Matter —" row; framing detail never an empty box; document tiles are not the serif document view.
  assert.doesNotMatch(m, /k\.intakeNo \? k\.intakeNo \+ .* : '—'/)
  assert.match(fr, /F\.selected = F\.list\[0\]\.id/)
  assert.doesNotMatch(fr, /class: 'doc' \}/)
  assert.match(css, /\.framing \.fr-doc/)
  // A framing call in the Matters list reads its topic (a booked call has no note), never an empty card.
  assert.match(m, /\(m\.consult && \(m\.consult\.note \|\| m\.consult\.topic\)\)/)
})

// #2069 screening film-prep polish: the desk counts what changed since sharing, a question the lawyer answered by
// updating the change reads as answered, and a chosen framing-call calendar is one quiet line.
test('film-prep polish (#2069): count-aware reshare, answered question chip, quiet calendar line', () => {
  const m = read('web/matters.js'), fr = read('web/framing.js'), en = load('en-US')
  assert.match(m, /function changedSinceShare\(d\)/)
  assert.match(m, /edited\.length === 1 \? t\('changes\.editedOne'\) : t\('changes\.editedMany', \{ n: edited\.length \}\)/)
  assert.match(m, /edited\.includes\(i\.key\) \? h\('span', \{ class: 'chip asked answered' \}, t\('changes\.reply\.askedUpdated'/)
  assert.equal(en['panel.m.changes.editedOne'], 'You changed 1 item since sharing. Share again.')
  assert.equal(en['panel.m.changes.reply.askedUpdated'], 'Client asked: {text} · Updated')
  assert.ok(!('panel.m.changes.edited' in en), 'the count-less line is gone')
  assert.match(fr, /if \(F\.cal && F\.cal\.project && !failed && !F\.calChange\)/)
  assert.match(fr, /t\('calChange'\)/)
  assert.equal(en['panel.m.fr.calOn'], 'On the calendar: {project}')
})

// #2069 screening go D: an answer that changes the wording. The Modify box on an answer offers "Also change the wording"
// (the cited clause's sentence, editable); the item is then compared, shared and applied as an edit. A framing call whose
// plan started a document leaves the Matters list (it stays under Framing calls).
test('answer → wording change (#2069 D): clause picker, wording sent, compared as an edit; framing call not listed twice', () => {
  const m = read('web/matters.js'), en = load('en-US'), zh = load('zh-CN')
  const i = m.indexOf('function clauseSentences'); let d = 0, j = m.indexOf('{', i)
  for (let k = j; k < m.length; k++) { if (m[k] === '{') d++; if (m[k] === '}' && !--d) { j = k; break } }
  const clauseSentences = new Function(m.slice(i, j + 1) + ';return clauseSentences')()
  const md = '# Founder Stock Purchase Agreement\n\n## 2. Vesting\n\n(a) **Vesting.** The Shares vest monthly over four years.\n\n(d) **Double-Trigger Acceleration.** If the Founder is terminated without Cause within [● 12] months after a Change of Control, all Unvested Shares vest. **Change of Control** means:\n\n- a merger;\n\n## 5. Tax\n\nThe Founder files an 83(b) election within 30 days.'
  const r = clauseSentences(md, '§2(d)')
  assert.equal(r.list[r.first], 'If the Founder is terminated without Cause within [● 12] months after a Change of Control, all Unvested Shares vest.')
  assert.ok(r.list.includes('The Shares vest monthly over four years.'), 'the other sentences of the section can be picked')
  assert.ok(!r.list.some((x) => x.startsWith('- ')), 'list items are not clauses to pick')
  assert.equal(clauseSentences(md, '§5').list[0], 'The Founder files an 83(b) election within 30 days.')
  assert.equal(clauseSentences(md, '').list.length, 0, 'no section, no picker')
  assert.match(m, /decide\(key, 'modify', area\.value, \{ title: title\.value, why: why\.value, \.\.\.\(w \? \{ wording: w \} : \{\}\) \}\)/)
  assert.match(m, /const ownText = \(dd\) => \(dd\.wording \? dd\.wording\.new : dd\.text\)/)
  assert.equal((m.match(/\[ownText\(dec\[k\]\), dec\[k\]\.title/g) || []).length, 2, 'proposalStep and changedSinceShare compare the shared edit')
  assert.equal(en['panel.m.sugg.alsoWording'], 'Also change the wording')
  assert.equal(zh['panel.m.sugg.alsoWording'], '同时修改条款文字')
  assert.match(m, /filter\(\(m\) => !\(m\.consult && m\.consult\.kind === 'framing' && m\.consult\.framework && Object\.keys\(m\.consult\.framework\.started \|\| \{\}\)\.length\)\)/)
  const css = read('web/panel.css')
  assert.match(css, /\.flags \{[^}]*grid-template-columns: minmax\(0, 1fr\);/, 'a long one-line preview must not widen the detail pane')
  assert.match(css, /\.flags li \{[^}]*grid-template-columns: minmax\(0, 1fr\);/)
})

test('#2069 screening: small changes read word-level; the primary leads into the review while items are untouched', () => {
  const m = read('web/matters.js'), css = read('web/panel.css'), en = load('en-US'), zh = load('zh-CN')
  // Word-level parts come from the AI Firm server (changeParts, the redline engine's rule); a rewrite has none.
  assert.match(m, /const diff = \(parts, o, n\) => \(Array\.isArray\(parts\) \? h\('div', \{ class: 'diff inline' \}, parts\.map\(\(\[op, x\]\) => \(op < 0 \? h\('del', \{\}, x\) : op > 0 \? h\('ins', \{\}, x\) : x\)\)\)/)
  assert.match(m, /dd && dd\.wording \? diff\(dd\.parts, dd\.wording\.old, dd\.wording\.new\)/)
  assert.match(css, /\.diff\.inline \{ display: block; \}/)
  // proposalStep, run for real: untouched items → 'review'; a change → 'share'; nothing pending → 'sign'.
  const i = m.indexOf('function proposalStep'); let d = 0, j = m.indexOf('{', i)
  for (let k = j; k < m.length; k++) { if (m[k] === '{') d++; if (m[k] === '}' && !--d) { j = k; break } }
  const step = new Function('norm', 'ownText', m.slice(i, j + 1) + ';return proposalStep')((x) => String(x || '').replace(/\s+/g, ' ').trim(), (dd) => (dd.wording ? dd.wording.new : dd.text))
  const items = { 'flag:f1': { action: 'answer' }, 'flag:f2': { action: 'keep' }, 'flag:f3': { action: 'edit' } }
  const R = (decisions) => ({ deskReview: { status: 'ready', items, decisions }, proposal: null })
  assert.equal(step(R({})), 'review', 'nothing handled yet: go to the items, not Mark reviewed')
  assert.equal(step(R({ 'flag:f2': { state: 'accepted' } })), 'review', 'a kept item is handled, two are still open')
  assert.equal(step(R({ 'flag:f1': { state: 'accepted' } })), 'share', 'once a change exists, share it')
  assert.equal(step(R({ 'flag:f1': { state: 'rejected' }, 'flag:f2': { state: 'accepted' }, 'flag:f3': { state: 'rejected' } })), 'sign', 'nothing pending: Mark reviewed')
  assert.equal(step({ deskReview: null, proposal: null }), 'sign', 'no head start: Mark reviewed as before')
  assert.match(m, /review: 'action\.reviewItems'/)
  assert.equal(en['panel.m.action.reviewItems'], 'Review {n} items')
  assert.equal(zh['panel.m.action.reviewItems'], '审阅 {n} 项')
})

test('conflict checks carry the office jurisdiction, so a US matter cites ABA rules, not ACLA (dev-board#2032, #2069)', () => {
  const m = read('web/matters.js')
  assert.match(m, /const JURISDICTION = \{ sv: 'US', tw: 'TW', jp: 'JP', sg: 'SG' \}/)
  assert.match(m, /const conflict = \{ title, clientName: client, [^\n]*jurisdiction: JURISDICTION\[S\.office\] \}/, 'Accept matter: precheck and intake both use the same params')
  assert.match(m, /lf\('submitIntake', \{ \.\.\.conflict,/)
  assert.match(m, /lf\('precheckConflict', \{ title: d\.template [^\n]*jurisdiction: JURISDICTION\[S\.office\] \}\)/, 'the standalone conflict check too')
})

test('film cut 1 (#2069): Mark reviewed stays reachable with v2 open in the editor; after review the editor opens the reviewed file', () => {
  const m = read('web/matters.js')
  // With the version open in AI WorkDeck the firm bar keeps Save as new version AND Mark reviewed (not only the save).
  assert.match(m, /const firmSign = S\.firm && !accept && !stepBtn \? btn\(t\('action\.signoff'\), signOff, \{ primary: !saveVer,/)
  assert.match(m, /accept \|\| saveVer \|\| stepBtn \|\| firmSign, saveVer \? firmSign : null,/)
  // ...and Schedule call moves under More while editing, so the bar keeps one row.
  assert.match(m, /h\('div', \{ class: 'more-menu' \}, docBtns\[0\], saveVer \? clientBtns\[0\] : null, clientBtns\[1\],/)
  // Reviewed matters keep "Edit in AI WorkDeck": it opens the reviewed Word file (header from the server), not the old draft.
  assert.match(m, /btn\(t\('action\.editInAwd'\), editInAwd, \{ disabled: !latest \|\| \(closed && !d\.signoff\) \}\)/)
  assert.match(m, /async function openReviewed\(opts = \{\}\)/)
  assert.match(m, /t\('file\.name', \{ title: docTitle\(v\), n: v\.n \}\) \+ ' · ' \+ t\('status\.signed'\) \+ '\.docx'/, 'a new name: put never overwrites the pre-review file')
  assert.match(m, /if \(S\.detail\.signoff\) return openReviewed\(\)/, 'editInAwd on a reviewed matter')
  assert.match(m, /if \(linkOf\(\)\?\.edit\) await saveLink\(\{ edit: null \}\)\n[^\n]*\n\s*await load\(\)\n[^\n]*\n\s*const fresh = await call\('matter', \{ id \}\)[^\n]*\n\s*if \(fresh && fresh\.signoff && S\.selected === id\) \{ S\.detail = fresh; openReviewed\(\{ quiet: true \}\) \}/, 'Mark reviewed clears the draft link, then opens the reviewed file')
})

test('accept matter: conflict hits read in words, never the internal rule code (dev-board#2260)', () => {
  const line = read('web/matters.js').split('\n').find((l) => l.includes('x.matchedPartyName') && l.includes('x.matchedMatterTitle'))
  assert.ok(line, 'the accept dialog hit list')
  // precheckConflict always serialises ruleCode (e.g. Y1_EXISTING_CLIENT_OTHER_MATTER); the backend gives each hit a localized reason.
  assert.doesNotMatch(line, /ruleCode/)
  assert.match(line, /x\.ruleTitle \|\| x\.reason/)
})
