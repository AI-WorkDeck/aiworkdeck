// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test'
import assert from 'node:assert/strict'
import { pageUrl } from '../page-url.mjs'

test('a relative address belongs to the page; an absolute one keeps its own origin', () => {
  const before = Object.getOwnPropertyDescriptor(globalThis, 'location')
  const at = href => Object.defineProperty(globalThis, 'location', { value: href === undefined ? undefined : { href }, configurable: true, writable: true })
  try {
    at('https://office.example/app/#/pages/x?id=9')
    assert.equal(pageUrl('/api/files/7/download').href, 'https://office.example/api/files/7/download')
    assert.equal(pageUrl('http://127.0.0.1:5269/api/files/7/download').origin, 'http://127.0.0.1:5269')
    for (const empty of ['', null, undefined]) assert.throws(() => pageUrl(empty), TypeError)
    for (const none of ['', undefined]) {
      at(none)
      assert.equal(pageUrl('https://api.example/api/x').origin, 'https://api.example')
      assert.throws(() => pageUrl('/api/x'), TypeError)
    }
  } finally {
    if (before) Object.defineProperty(globalThis, 'location', before)
    else delete globalThis.location
  }
})
