// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 巡检 1205-1530：设置页与「新建或打开项目」左侧资料卡写死「标准用户」，付费 Pro 用户也看到它。
// 常量标签冒充状态，去掉；套餐以「账户与余额」为准。
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'

for (const path of ['../../src/components/admin/AdminPane.vue', '../../src/pages/newproject/index.vue']) {
  test(`${path.split('/').slice(-2).join('/')}: no hard-coded "Standard User" badge`, () => {
    const src = readFileSync(new URL(path, import.meta.url), 'utf8')
    assert.equal(src.includes('standardUserRole'), false)
    assert.equal(src.includes('user-role-tag'), false)
  })
}
