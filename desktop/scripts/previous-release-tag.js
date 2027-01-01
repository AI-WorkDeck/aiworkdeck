// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Which product release the generated release notes start from (dev-board#2971). GitHub's own choice is not
// reliable: previews on 2026-12-29 started v0.98.2 from v0.98.0 although v0.98.1 was out, and one tag name from the
// engine prerelease lowa-engine-24.2.8-zh-r17, which dropped 105 merged PRs from the notes.
//
// Usage: node previous-release-tag.js <tag> < releases.jsonl   (one {tag_name, draft, prerelease} per line)
// Prints the highest published v<major>.<minor>.<patch> below <tag>; exits 1 when there is none.
const fs = require('fs')

function parse(tag) {
  const m = /^v(\d+)\.(\d+)\.(\d+)$/.exec(tag)
  return m && m.slice(1).map(Number)
}

function compare(a, b) {
  return a[0] - b[0] || a[1] - b[1] || a[2] - b[2]
}

function previousReleaseTag(tag, releases) {
  const current = parse(tag)
  if (!current) throw new Error(`release tag must be v<major>.<minor>.<patch>, got '${tag}'`)
  const older = releases
    .filter((r) => r.draft === false && r.prerelease === false)
    .map((r) => ({ tag: r.tag_name, version: parse(r.tag_name) }))
    .filter((r) => r.version && compare(r.version, current) < 0)
    .sort((a, b) => compare(b.version, a.version))
  if (!older.length) throw new Error(`no published product release older than ${tag} among ${releases.length} releases`)
  return older[0].tag
}

module.exports = { previousReleaseTag }

if (require.main === module) {
  try {
    const releases = fs.readFileSync(0, 'utf8').split('\n').filter(Boolean).map((line) => JSON.parse(line))
    console.log(previousReleaseTag(process.argv[2] || '', releases))
  } catch (e) {
    console.error(`[previous-release-tag] ${e.message}`)
    process.exit(1)
  }
}
