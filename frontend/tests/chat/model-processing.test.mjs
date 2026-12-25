// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { hasProcessingLabels, mayLeaveMainland, processingGroups } from '../../src/utils/modelProcessing.js'

const t = k => k
const stay = { id: 'a', mainland: true }, leave = { id: 'b', mainland: false }, unknown = { id: 'c' }

test('no list from the website: nothing is grouped, labelled or asked', () => {
  assert.equal(hasProcessingLabels([unknown]), false)
  assert.equal(processingGroups([unknown], t), null)
  assert.equal(processingGroups(undefined, t), null)
  assert.equal(mayLeaveMainland(unknown, [unknown]), false)
})

test('two groups with the label as heading; a model without a label may leave; an empty group is not shown', () => {
  const all = [leave, stay, unknown]
  assert.deepEqual(processingGroups(all, t).map(g => [g.key, g.vendor, g.models.map(m => m.id)]),
    [['stay', 'chat.modelsStayMainland', ['a']], ['leave', 'chat.modelsMayLeaveMainland', ['b', 'c']]])
  assert.deepEqual(processingGroups([leave], t).map(g => g.key), ['leave'])
  assert.equal(mayLeaveMainland(unknown, all), true)
  assert.equal(mayLeaveMainland(stay, all), false)
  assert.equal(mayLeaveMainland({ id: 'auto' }, all), false)
})

test('both answers on the card look the same, and the auto line claims mainland models only when there are some', () => {
  const card = readFileSync(new URL('../../src/components/account/CrossBorderConsentCard.vue', import.meta.url), 'utf8')
  assert.match(card, /:class="offersMainland \? 'is-equal' : 'awd-btn-primary'"/)
  assert.match(card, /v-if="offersMainland"[^>]*class="awd-btn awd-consent-accept is-equal"/)
  const menu = readFileSync(new URL('../../src/components/ModelSelectorDropdown.vue', import.meta.url), 'utf8')
  assert.match(menu, /autoStaysInMainland \? 'chat.autoModelDescMainland' : 'chat.autoModelDesc'/)
  assert.match(menu, /groups\.some\(g => g\.key === 'stay'\)/)
})
