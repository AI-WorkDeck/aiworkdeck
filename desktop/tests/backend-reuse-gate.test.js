// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Occupied listeners are never adopted; health probes only describe an owned child.
const test = require('node:test')
const assert = require('node:assert/strict')
const http = require('http')

const { createBackendDescriptor, probeBackend } = require('../main/services/backend-service')

test('a backend is never adopted, including an identical or stale build', async () => {
  for (const packaged of [true, false]) {
    assert.equal(await createBackendDescriptor().verifyReuse({ packaged }, 5269), false)
  }
})

test('probeBackend：解析 wizard 响应的 initialized 特征与 build 指纹', async () => {
  const srv = http.createServer((req, res) => {
    if (req.url === '/api/admin/wizard') {
      res.setHeader('content-type', 'application/json')
      res.end(JSON.stringify({ code: 0, initialized: true, build: '4242-1724480000000' }))
    } else {
      res.statusCode = 404
      res.end()
    }
  })
  await new Promise((r) => srv.listen(0, '127.0.0.1', r))
  const port = srv.address().port
  try {
    const probe = await probeBackend(port)
    assert.deepEqual(probe, { ours: true, build: '4242-1724480000000' })
  } finally {
    srv.close()
  }
})

test('probeBackend：旧后端无 build 字段 → 空串；陌生响应 → ours=false', async () => {
  const srv = http.createServer((req, res) => {
    if (req.url === '/api/admin/wizard') {
      res.end(JSON.stringify({ code: 0, initialized: false }))
    } else {
      res.end('hello')
    }
  })
  await new Promise((r) => srv.listen(0, '127.0.0.1', r))
  const port = srv.address().port
  try {
    const probe = await probeBackend(port)
    assert.equal(probe.ours, true)
    assert.equal(probe.build, '')
  } finally {
    srv.close()
  }

  const stranger = http.createServer((req, res) => { res.end('not a backend') })
  await new Promise((r) => stranger.listen(0, '127.0.0.1', r))
  try {
    const probe = await probeBackend(stranger.address().port)
    assert.equal(probe.ours, false)
  } finally {
    stranger.close()
  }
})
