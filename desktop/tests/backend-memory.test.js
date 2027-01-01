// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// dev-board#2226 / #2219: JVM settings for computers with little memory, optional until the 8 GB Windows run has passed.
const test = require('node:test')
const assert = require('node:assert')
const { memoryArgs, LOW_MEMORY_ARGS, javaLaunchArgs } = require('../main/services/backend-service')

const GIB = 1024 ** 3
const mode = (v) => ({ AWD_BACKEND_MEMORY_MODE: v })

test('off by default, also on an 8 GB computer', () => {
  assert.deepStrictEqual(memoryArgs({}, 7.8 * GIB), [])
  assert.deepStrictEqual(memoryArgs(mode('nonsense'), 7.8 * GIB), [])
  assert.deepStrictEqual(memoryArgs(mode('standard'), 7.8 * GIB), [])
})

test('auto: below 12 GB only (a 12 GB PC reports about 11.4 GiB); low: always', () => {
  assert.deepStrictEqual(memoryArgs(mode('auto'), 7.8 * GIB), LOW_MEMORY_ARGS)
  assert.deepStrictEqual(memoryArgs(mode('AUTO '), 11.4 * GIB), [])
  assert.deepStrictEqual(memoryArgs(mode('auto'), 16 * GIB), [])
  assert.deepStrictEqual(memoryArgs(mode('low'), 64 * GIB), LOW_MEMORY_ARGS)
})

test('the flags come before -jar and the default command line is unchanged', (t) => {
  const before = process.env.AWD_BACKEND_MEMORY_MODE
  t.after(() => { if (before === undefined) delete process.env.AWD_BACKEND_MEMORY_MODE; else process.env.AWD_BACKEND_MEMORY_MODE = before })
  const ctx = { packaged: false, projectRoot: '/repo' }
  delete process.env.AWD_BACKEND_MEMORY_MODE
  const standard = javaLaunchArgs(ctx, 'java')
  assert.strictEqual(standard[0], '-jar')
  process.env.AWD_BACKEND_MEMORY_MODE = 'low'
  assert.deepStrictEqual(javaLaunchArgs(ctx, 'java'), [...LOW_MEMORY_ARGS, ...standard])
})
