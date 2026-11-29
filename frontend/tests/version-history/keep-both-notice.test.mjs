// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// C40 (D2 audit 11-29): after a colleague chose 「两份都留着」, the other lawyer's pull said only 「已取回最新稿」 while
// their file now held the colleague's text and their own text sat in a copy named 「（来自：团队案件库）」. The copy is
// now named for whose text it holds, and the pull (or the lawyer's own 两份都留) says which file holds whose text.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'

const read = (f) => readFileSync(new URL('../../src/' + f, import.meta.url), 'utf8')
const util = read('utils/pullNotice.js')
const t = (k) => k

function load() {
  const calls = []
  const uni = { showToast: (o) => calls.push(['toast', o]), showModal: (o) => calls.push(['modal', o]) }
  const src = util.replace(/^export /gm, '')
  const mod = vm.runInNewContext(src + '\n;({ showPulled, showKeepBothNotes })', { uni })
  return { mod, calls }
}

test('C40: a pull with a 「两份都留」 note says which file holds whose text in a dialog; otherwise a toast', () => {
  const { mod, calls } = load()
  const said = '两份都留：案件备忘.md 是林檀的稿，顾衡的稿另存为《案件备忘（来自：顾衡）.md》'
  mod.showPulled(t, { status: 'UPDATED', notes: [said] })
  assert.equal(calls[0][0], 'modal')
  assert.equal(calls[0][1].title, 'version.pulledLatest')
  assert.equal(calls[0][1].content, said)
  assert.equal(calls[0][1].showCancel, false)
  mod.showPulled(t, { status: 'UPDATED', notes: [] })
  mod.showPulled(t, { status: 'UPDATED' })
  assert.deepEqual(calls.slice(1).map(c => c[0]), ['toast', 'toast'])
  assert.equal(calls[1][1].title, 'version.pulledLatest')
})

test('C40: every 取回 entry point and the cloud 两份都留 confirm use it', () => {
  for (const f of ['components/collab/CollabDialog.vue', 'components/collab/SubmitDraftGuide.vue', 'components/version/CommitHistoryTab.vue']) {
    const src = read(f)
    assert.match(src, /showPulled\(this\.\$t\.bind\(this\), d\)/, f)
    assert.doesNotMatch(src, /showToast\(\{ title: this\.\$t\('version\.pulledLatest'\)/, f)
  }
  assert.match(read('components/version/AdoptConflictDialog.vue'), /if \(this\.mode === 'cloud'\) showKeepBothNotes\(this\.\$t\.bind\(this\), data\)/)
})

test('C40: the conflict dialog names the cloud copy after the colleague, as the file on disk is named', () => {
  const dialog = read('components/version/AdoptConflictDialog.vue')
  const start = dialog.search(/^    bothCopySide\(\) \{/m)
  const body = dialog.slice(start, dialog.indexOf('\n    },', start) + 6)
  const fn = vm.runInNewContext(`({${body}}).bothCopySide`, {})
  const self = { mode: 'cloud', $t: t, sides: { other: { authorName: '顾衡' } } }
  assert.equal(fn.call(self), '顾衡')
  assert.equal(fn.call({ ...self, sides: {} }), 'version.teamCaseLibrary', 'unknown author: the library')
  assert.equal(fn.call({ mode: 'adopt', $t: t, draftName: '稿二', sides: self.sides }), '稿二')
})
