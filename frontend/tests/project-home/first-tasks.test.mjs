// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// First tasks on the Welcome tab: when they show, when they are gone for good, and what runs.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { closeFirstTasks, firstTasksOver, noteFirstTaskTried } from '../../src/components/welcome/firstTasks.js'

const storage = () => {
  const map = new Map()
  return { getStorageSync: k => map.get(k) ?? '', setStorageSync: (k, v) => map.set(k, v) }
}
const broken = { getStorageSync() { throw new Error('no') }, setStorageSync() { throw new Error('no') } }

test('shown until closed, or until all three were tried', () => {
  const s = storage()
  assert.equal(firstTasksOver(s), false)
  noteFirstTaskTried(s, 'contract'); noteFirstTaskTried(s, 'contract'); noteFirstTaskTried(s, 'law')
  assert.equal(firstTasksOver(s), false)
  noteFirstTaskTried(s, 'scan')
  assert.equal(firstTasksOver(s), true)
  const c = storage()
  closeFirstTasks(c)
  assert.equal(firstTasksOver(c), true)
  noteFirstTaskTried(c, 'law')
  assert.equal(firstTasksOver(c), true)
  assert.doesNotThrow(() => { closeFirstTasks(broken); noteFirstTaskTried(broken, 'law') })
  assert.equal(firstTasksOver(broken), false)
})

test('the Welcome tab offers them only to somebody without projects, with nothing or the scratch workspace open', async () => {
  const src = readFileSync(new URL('../../src/components/welcome/WelcomePane.vue', import.meta.url), 'utf8')
  const rule = src.match(/showFirstTasks\(\) \{\s*return ([^\n]+)/)[1]
  const show = new Function(`return ${rule}`)
  const base = { firstTasksOver: false, firstTasksHere: true, isClientUser: false, recentState: 'ready', allProjects: [] }
  assert.equal(show.call(base), true)
  for (const change of [{ firstTasksOver: true }, { firstTasksHere: false }, { isClientUser: true }, { recentState: 'loading' }, { recentState: 'error' }, { allProjects: [{ id: 1 }] }]) {
    assert.equal(show.call({ ...base, ...change }), false, JSON.stringify(change))
  }
})

test('both Welcome panes start the tasks', () => {
  const src = readFileSync(new URL('../../src/pages/project-overview/project-overview.vue', import.meta.url), 'utf8')
  assert.equal(src.match(/@start-first-task="startFirstTask"/g).length, 2)
  assert.equal(src.match(/:first-tasks-here="firstTasksHere"/g).length, 2)
})

test('in every language the samples ask for links to the sources, and the add-in asks the same', async () => {
  const { readdirSync } = await import('node:fs')
  const locales = new URL('../../src/locales/', import.meta.url)
  const link = /链接|連結|link|enlace|lien|tautan|pautan|liên kết|ссылк|σύνδεσμο|bağlantı|رابط|लिंक|ลิงก์|リンク|링크/i
  const codes = readdirSync(locales, { withFileTypes: true }).filter(d => d.isDirectory()).map(d => d.name)
  assert.equal(codes.length, 20)
  for (const code of codes) {
    const { default: words } = await import(new URL(`${code}/welcome.js`, locales))
    assert.match(words.firstContractPrompt, link, code)
    assert.match(words.firstLawPrompt, link, code)
    assert.match(words.firstOwnPrompt, link, code)
    if (!code.startsWith('zh')) assert.match(words.firstContractPrompt, /law\.cornell\.edu\/ucc\/2/, code)
    const addin = readFileSync(new URL(`../../../office-addin/taskpane/locales/${code}.js`, import.meta.url), 'utf8')
    assert.ok(addin.includes(words.firstContractPrompt), code)
  }
})
