// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2675 / #2652: header and project list, for a lawyer and for a client member.
// The real templates are rendered with what the server answers to each of them.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createSSRApp } from 'vue'
import { renderToString } from 'vue/server-renderer'
import { isSoloLocalProject } from '../../src/utils/soloLocalProject.js'

const read = (path) => readFileSync(new URL('../../src/' + path, import.meta.url), 'utf8')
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

const header = (overviewIsClient) => {
  return render({ template: between(page, '<view v-if="hasNamedProject && !isScratchWorkspace" class="project-meta">', '\n        </view>\n      </view>'),
    setup: () => ({ hasNamedProject: true, isScratchWorkspace: false, soloLocalProject: false, overviewIsClient, companyLine: '',
      leadParts: { full: 'lead:Name', name: 'Name', label: 'lead:' }, project: { createdAt: '2026-12-01' }, formatTime: String }) })
}

test('header: the date for both, the lead for a lawyer', async () => {
  const shown = await header(false), without = await header(true)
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
