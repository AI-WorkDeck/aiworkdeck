// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2675 / #2652: statistics bar, header and project list, for a lawyer and for a client member.
// The real templates are rendered with what the server answers to each of them.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createSSRApp } from 'vue'
import { renderToString } from 'vue/server-renderer'
import { isSoloLocalProject } from '../../src/utils/soloLocalProject.js'

const read = (path) => readFileSync(new URL('../../src/' + path, import.meta.url), 'utf8')
const bar = read('components/project-home/OverviewStatsBar.vue')
const pane = read('components/project-home/ProjectHomePane.vue')
const page = read('pages/project-overview/project-overview.vue')
const list = read('components/project-list/ProjectListPane.vue')

const between = (source, from, to) => {
  const start = source.indexOf(from), end = source.indexOf(to, start)
  assert.ok(start >= 0 && end > start, from)
  return source.slice(start, end)
}
/** One computed or method of a component, by its own source. */
const member = (source, name, args, deps = {}) => {
  const body = between(source, `\n    ${name}(${args}) {`, '\n    },')
  return new Function(...Object.keys(deps), `return ({${body}\n}}).${name}`)(...Object.values(deps))
}
const t = (key, words) => key + (words ? ':' + Object.values(words).join(',') : '')

async function render(options) {
  const warnings = []
  const app = createSSRApp(options)
  app.config.globalProperties.$t = t
  app.config.compilerOptions.isCustomElement = (tag) => ['view', 'text', 'block', 'image', 'input'].includes(tag)
  app.config.warnHandler = (message) => warnings.push(message)
  const html = await renderToString(app)
  assert.deepEqual(warnings, [])
  return html
}

const lawyer = { id: 1, role: 'USER' }, client = { id: 2, role: 'CLIENT' }

const statsBar = (stats) => {
  const script = between(bar, 'export default {', '</script>').replace('export default', 'return')
  const component = new Function('fileCountLabel', 'runStatusLabel', script)((s) => 'files:' + s.fileCount, String)
  return render({ ...component, template: between(bar, '<template>', '</template>').slice('<template>'.length), data: () => ({}), props: undefined,
    setup: () => ({ stats, loading: false, clientView: false }) })
}
const tiles = (html) => (html.match(/class="stat-tile"/g) || []).length

test('stats bar: four tiles for a lawyer, three for a client member; a value that is not in the answer has no tile', async () => {
  const stats = { fileCount: 3, folderCount: 2, isLocalRoot: false, backgroundRuns: [] }
  const shown = await statsBar({ ...stats, memberCount: 5 })
  assert.equal(tiles(shown), 4)
  assert.match(shown, /projects\.memberCountLabel:5/)
  for (const answer of [stats, { ...stats, memberCount: null }]) {
    const html = await statsBar(answer)
    assert.equal(tiles(html), 3)
    assert.doesNotMatch(html, /memberC/)
  }
  assert.equal(tiles(await statsBar({})), 3, 'the numbers could not be read')
})

test('stats bar: with an odd number of tiles the last one fills the row of the two-column grid', () => {
  const style = between(bar, '<style scoped>', '</style>')
  assert.match(style, /\n\.stat-tile:last-child:nth-child\(odd\) \{ grid-column: 1 \/ -1; \}/)
  assert.match(style, /\.stats-tiles \{\s*display: grid;\s*grid-template-columns: 1fr 1fr;/)
})

test('stats bar: the count of a shared case is used when the workbench has one', () => {
  assert.match(page, /:shared-member-count="collabLinked && projectMembers && projectMembers\.length \? projectMembers\.length : null"/)
  const statsShown = member(pane, 'statsShown', '')
  assert.equal('memberCount' in statsShown.call({ sharedMemberCount: null, stats: { fileCount: 1 } }), false)
  assert.equal(statsShown.call({ sharedMemberCount: 4, stats: { memberCount: 1 } }).memberCount, 4)
})

const header = (user) => {
  const isClientView = member(page, 'isClientView', '', { getCurrentUser: () => user })()
  return render({ template: between(page, '<view v-if="hasNamedProject && !isScratchWorkspace" class="project-meta">', '\n        </view>\n      </view>'),
    setup: () => ({ hasNamedProject: true, isScratchWorkspace: false, soloLocalProject: false, isClientView, companyLine: '',
      leadParts: { full: 'lead:Name', name: 'Name', label: 'lead:' }, project: { createdAt: '2026-12-01' }, formatTime: String }) })
}

test('header: the date for both, the lead for a lawyer', async () => {
  const shown = await header(lawyer), without = await header(client)
  assert.match(shown, /class="meta-item meta-lead"/)
  assert.match(shown, /Name/)
  assert.doesNotMatch(without, /meta-lead|Name|lead:/)
  for (const html of [shown, without]) assert.match(html, /workbench\.createdAtLabel:2026-12-01/)
})

const table = (user, card) => {
  const deps = { getCurrentUser: () => user, isSoloLocalProject }
  const method = (name) => member(list, name, 'project', deps)
  const project = { id: 7, name: 'Case', members: [], ...card }
  const nothing = () => ''
  return render({
    template: between(list, '<view v-else class="project-table">', '\n        </view>\n        <AccountProjectCatalog').replace('<view v-else ', '<view '),
    components: { AvatarInitial: { props: ['name'], template: '<i>{{ name }}</i>' } },
    setup: () => ({ isClientUser: member(list, 'isClientUser', '', deps)(), localMode: false, visibleProjects: [project], sort: {}, ICONS: { crown: [], pencil: [], trash: [] },
      renamingProjectId: null, renameValue: '', sortArrow: nothing, toggleSort: nothing, isCurrent: nothing, goToProject: nothing, confirmRename: nothing, cancelRename: nothing,
      getRoleClass: nothing, getRoleLabel: nothing, getProjectTypeLabel: nothing, clientIsInferred: nothing, clientText: nothing, formatTime: nothing,
      canManageMembers: () => false, openInviteModal: nothing, startRename: nothing, handleDeleteProject: nothing }),
    methods: { isSoloLocal: method('isSoloLocal'), getInternalMembers: method('getInternalMembers'), getClientMembers: method('getClientMembers') },
  })
}

test('project list: the members column, heading included, for a lawyer', async () => {
  const shown = await table(lawyer, { managerId: 9, managerName: 'Name' })
  assert.match(shown, /manager-avatar-wrapper[^>]*title="projects\.managerLabel:Name"/)
  assert.equal(shown.match(/col-members/g).length, 2)
  for (const card of [{ managerId: null, managerName: null, managerAvatarUrl: null }, {}, { managerId: 9, managerName: 'Name' }]) {
    const html = await table(client, card)
    assert.match(html, /Case/)
    assert.doesNotMatch(html, /manager-avatar|col-members|membersColumn|Name/)
  }
})
