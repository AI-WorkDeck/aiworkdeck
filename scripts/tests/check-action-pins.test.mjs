// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'

const script = fileURLToPath(new URL('../check-action-pins.mjs', import.meta.url))
const sha = '0123456789abcdef0123456789abcdef01234567'

function check(line) {
  const dir = mkdtempSync(join(tmpdir(), 'action-pins-'))
  try {
    const file = join(dir, 'wf.yml')
    writeFileSync(file, `jobs:\n  a:\n    steps:\n${line}\n`)
    return spawnSync(process.execPath, [script, file], { encoding: 'utf8' })
  } finally { rmSync(dir, { recursive: true, force: true }) }
}

for (const line of [
  `      - uses: actions/checkout@${sha} # v4.4.0`,
  `        uses: "github/codeql-action/init@${sha}" # v3.39.7`,
  `      - { uses: actions/checkout@${sha} } # v4.4.0`,
  `      - {"uses":"actions/checkout@${sha}"} # v4.4.0`,
  '        uses: ./.github/actions/maven-setup',
  `        uses: docker://alpine@sha256:${'a'.repeat(64)}`,
]) test(`accepts ${line.trim()}`, () => assert.equal(check(line).status, 0, check(line).stderr))

for (const line of [
  '      - uses: actions/checkout@v4',
  `      - uses: actions/checkout@v4 # ${sha}`,
  '        uses: actions/checkout@main',
  '        uses: actions/checkout',
  `        uses: actions/checkout@${sha.slice(0, 12)}`,
  `        uses: actions/checkout@${sha}0`,
  "        'uses': 'actions/checkout@v4'",
  '      - { name: x, uses: actions/checkout@v4 }',
  '      - {"uses":"actions/checkout@v4"}',
  `      - {"name":"x",'uses':'actions/checkout@v4'}`,
  `      - uses: actions/checkout@${sha}`,
  `      - uses: actions/checkout@${sha} # pinned`,
  `        uses: "github/codeql-action/init@${sha}"`,
  `      - { uses: actions/checkout@${sha} }`,
  '        uses:\n          actions/checkout@v4',
  '        uses: docker://alpine:3',
  '    uses: other/repo/.github/workflows/build.yml@main',
]) test(`rejects ${line.trim()}`, () => {
  const r = check(line)
  assert.equal(r.status, 1)
  assert.match(r.stderr, /wf\.yml:4: /)
})

test('a commented-out line is not a reference', () => {
  assert.match(check(`      # uses: actions/checkout@v4\n      - uses: a/b@${sha} # v1`).stdout, /1 references/)
})

test('this repository passes', () => {
  const r = spawnSync(process.execPath, [script], { encoding: 'utf8' })
  assert.equal(r.status, 0, r.stderr)
})
