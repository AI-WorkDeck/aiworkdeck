// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Action pin guard: a version tag such as @v4 can be moved to other code after review, a commit
// cannot. Every external `uses:` in .github/workflows and .github/actions must name a full
// 40-character commit with its version as a comment (container images: a sha256 digest). References
// starting with ./ are this repo.
// Usage: node scripts/check-action-pins.mjs [file.yml ...]  (default: all workflows and local actions)

import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { dirname, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const args = process.argv.slice(2);
const files = args.length ? args.map((f) => resolve(f)) : ['.github/workflows', '.github/actions']
  .map((d) => resolve(root, d)).filter((d) => existsSync(d))
  .flatMap((d) => readdirSync(d, { recursive: true }).filter((n) => /\.ya?ml$/.test(n)).map((n) => resolve(d, n)));

// Also matches quoted keys and the one-line form `- { uses: x }`. YAML allows no space after the colon
// only when the key is quoted (`{"uses":"x"}`). A value on another line reads as empty and fails, so an
// unusual spelling is reported rather than missed.
const USES = /^\s*(?:-\s+)*(?:\{(?:.*,)?\s*)?(?:["']uses["']\s*:|uses\s*:(?=\s|$))\s*["']?([^\s"',}]*)/;
const ok = (ref) => ref.startsWith('./') || (ref.startsWith('docker://')
  ? /@sha256:[0-9a-f]{64}$/.test(ref) : /^[\w.-]+\/[\w./-]+@[0-9a-f]{40}$/.test(ref));

// Without the version nobody can tell what a commit is, and Dependabot has no comment to update.
const hasVersion = (ref, rest) => ref.startsWith('./') || ref.startsWith('docker://') || /\s#\s*v?\d/.test(rest);

const problems = [];
let checked = 0;
for (const file of files) {
  readFileSync(file, 'utf8').split(/\r?\n/).forEach((line, i) => {
    const m = line.match(USES);
    if (!m) return;
    checked++;
    if (!ok(m[1]) || !hasVersion(m[1], line.slice(m[0].length))) problems.push(`${relative(root, file)}:${i + 1}: ${line.trim()}`);
  });
}

if (!checked) problems.push('no uses: line found; is the path right?');
if (problems.length) {
  console.error(`Action pin check failed (${problems.length}):\n  ${problems.join('\n  ')}`);
  console.error('\nPin the commit and keep the version as a comment: uses: owner/repo@<40-character commit> # v1.2.3');
  console.error('Find it with: git ls-remote --tags https://github.com/owner/repo  (for an annotated tag use the ^{} line)');
  process.exit(1);
}
console.log(`Action pin check passed (${checked} references in ${files.length} files).`);
