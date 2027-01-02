// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 工作量看板的律所级同意（dev-board#1890）：源码级契约。跑法：npm run test:team
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'

const root = resolve(dirname(fileURLToPath(import.meta.url)), '../..')
const read = (p) => readFileSync(resolve(root, p), 'utf8')
const teamPanel = read('src/components/admin/TeamPanel.vue')
const api = read('src/services/api.js')

test('律所同意闸默认开启：旧官网缺字段也不能绕过同意', () => {
  const service = read('../backend/src/main/java/com/checkba/service/team/TeamUsageUploadService.java')
  assert.ok(service.includes('@Value("${team.usage.firm-opt-in.enabled:true}")'))
})

test('功能开关关着（required=false）时整块不渲染；管理者给开关，其余成员只在没开时看到说明', () => {
  assert.match(teamPanel, /v-if="firmOptInRequired && canManageWorkloadBoard"/)
  assert.match(teamPanel, /v-else-if="firmOptInRequired && !sharing\.firmOptIn\.enabled"/)
  assert.match(teamPanel, /\$t\('team\.workloadBoardOffNote'\)/)
})

test('入所看总部管理者，未入所看本团队管理者', () => {
  assert.match(teamPanel, /canManageWorkloadBoard\(\) \{\s*return this\.firm \? this\.canManageFirm : this\.canManage/)
})

test('缺字段按「不需要 / 没开」，绝不回落成已开', () => {
  assert.match(teamPanel, /required: !!\(s && s\.firmOptIn && s\.firmOptIn\.required\)/)
  assert.match(teamPanel, /enabled: !!\(s && s\.firmOptIn && s\.firmOptIn\.enabled\)/)
})

test('入所走律所开关，未入所走团队设置；改完重新拉团队信息', () => {
  const body = teamPanel.slice(teamPanel.indexOf('onToggleWorkloadBoard(next) {'), teamPanel.indexOf('onToggleSharing(next) {'))
  assert.match(body, /if \(this\.firm\) await updateFirmWorkloadBoard\(!!next\)/)
  assert.match(body, /else await updateTeam\(\{ workloadBoardEnabled: !!next \}\)/)
  assert.match(body, /await this\.reload\(\)/)
  assert.match(api, /export function updateFirmWorkloadBoard\(enabled\) \{[\s\S]*?url: '\/api\/account\/team\/firm',[\s\S]*?data: \{ workloadBoardEnabled: !!enabled \}/)
})

test('立即上报被律所闸拦下时有对应提示', () => {
  assert.match(teamPanel, /firm_not_opted_in: 'team\.skipFirmNotOptedIn'/)
})
