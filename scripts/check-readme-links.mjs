// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// README link guard: the READMEs are the repo's front page. Every relative link,
// image and #anchor in them must resolve (file exists; anchor matches a heading
// or an explicit id in the target Markdown file). External URLs are not fetched.
// Usage: node scripts/check-readme-links.mjs [file.md ...]  (default: both READMEs)

import { existsSync, readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const files = process.argv.slice(2).length ? process.argv.slice(2) : ['README.md', 'README.zh-CN.md'];

// GitHub heading slugs: lowercase, drop punctuation, spaces -> '-', duplicates get -1, -2 ...
function anchorsOf(path) {
  const text = readFileSync(path, 'utf8').replace(/```[\s\S]*?```/g, '');
  const seen = new Map();
  const out = new Set();
  for (const m of text.matchAll(/^#{1,6}\s+(.+?)\s*#*\s*$/gm)) {
    let heading = m[1];
    for (let prev; prev !== heading;) { prev = heading; heading = heading.replace(/<[^>]*>/g, ''); }
    const base = heading.toLowerCase().trim()
      .replace(/[^\p{L}\p{N}\s_-]/gu, '').replace(/\s/g, '-');
    const n = seen.get(base) ?? 0;
    seen.set(base, n + 1);
    out.add(n ? `${base}-${n}` : base);
  }
  for (const m of text.matchAll(/<a\s+[^>]*(?:id|name)="([^"]+)"/g)) out.add(m[1]);
  return out;
}

function targetsOf(text) {
  const out = [];
  for (const m of text.matchAll(/\]\(([^)\s]+)(?:\s+"[^"]*")?\)/g)) out.push(m[1]);
  for (const m of text.matchAll(/\b(?:href|src)="([^"]+)"/g)) out.push(m[1]);
  for (const m of text.matchAll(/\bsrcset="([^"]+)"/g)) out.push(...m[1].split(',').map((s) => s.trim().split(/\s+/)[0]));
  return out;
}

const problems = [];
for (const file of files) {
  const abs = resolve(root, file);
  const text = readFileSync(abs, 'utf8').replace(/```[\s\S]*?```/g, '');
  for (const raw of targetsOf(text)) {
    if (/^(https?:|mailto:|data:)/i.test(raw)) continue;
    const [pathPart, hash] = decodeURIComponent(raw).split('#');
    const target = pathPart ? resolve(dirname(abs), pathPart.split('?')[0]) : abs;
    if (!existsSync(target)) { problems.push(`${file}: missing file ${raw}`); continue; }
    if (hash && target.endsWith('.md') && !anchorsOf(target).has(hash)) problems.push(`${file}: missing anchor ${raw}`);
  }
}

if (problems.length) {
  console.error(`README link check failed (${problems.length}):\n  ${problems.join('\n  ')}`);
  process.exit(1);
}
console.log(`README link check passed (${files.join(', ')}).`);
