// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const PB = require('../web/skill-md-playbook.js');

const MIKE_NDA_COLUMNS = `$schema: "../../workflow-schema/table-columns.schema.yaml"
columns:
  - index: 0
    name: "Direction"
    format: "tag"
    tags:
      - "Mutual"
      - "Unilateral"
    prompt: >-
      Is this NDA mutual or unilateral?
      Identify the disclosing and receiving parties.
  - index: 1
    name: "Effective Date"
    format: "date"
    prompt: "What is the effective date?"
  - index: 2
    name: "Liability Cap"
    format: "monetary_amount"
    prompt: "What is the maximum liability cap?"
  - index: 3
    name: "Standard Carveouts Present?"
    format: "yes_no"
    prompt: "Are all four standard confidentiality carveouts included?"
  - index: 4
    name: "Permitted Disclosures"
    format: "bulleted_list"
    prompt: "List all permitted recipients."
`;

test('parses mike-skills table-columns.yaml with folded scalars, tags, and type mapping', () => {
  assert.equal(PB.looksLikeStructuredPlaybook(MIKE_NDA_COLUMNS, 'table-columns.yaml'), true);
  const res = PB.parsePlaybook(MIKE_NDA_COLUMNS, 'table-columns.yaml');
  assert.equal(res.columns.length, 5);
  assert.equal(res.columns[0].title, 'Direction');
  assert.equal(res.columns[0].type, 'text');
  assert.equal(res.columns[0].prompt, 'Is this NDA mutual or unilateral? Identify the disclosing and receiving parties.');
  assert.deepEqual(res.columns[0].choices, ['Mutual', 'Unilateral']);
  assert.match(res.columns[0].guidance, /Mutual \| Unilateral/);
  assert.equal(res.columns[1].type, 'date');
  assert.equal(res.columns[2].type, 'amount');
  assert.equal(res.columns[3].type, 'yesno');
  assert.match(res.columns[4].guidance, /bulleted list/);
});

test('parses SKILL.md with inline tabular_columns frontmatter and round-trips export', () => {
  const skillMd = `---
name: "custom-dd-playbook"
metadata:
  mike-display-name: "Custom DD Playbook"
tabular_columns:
  - index: 0
    name: "Change of Control"
    format: "yes_no"
    prompt: "Does a change of control trigger termination or consent?"
  - index: 1
    name: "Notice Period"
    format: "text"
    prompt: "What notice period is required?"
---
# Custom DD Playbook
`;
  assert.equal(PB.looksLikeStructuredPlaybook(skillMd, 'SKILL.md'), true);
  const parsed = PB.parsePlaybook(skillMd, 'SKILL.md');
  assert.equal(parsed.sourceName, 'Custom DD Playbook');
  assert.equal(parsed.columns.length, 2);
  assert.equal(parsed.columns[0].type, 'yesno');

  const exported = PB.exportTableColumnsYaml(parsed.columns);
  const reparsed = PB.parsePlaybook(exported, 'exported.yaml');
  assert.equal(reparsed.columns.length, 2);
  assert.equal(reparsed.columns[0].title, 'Change of Control');
  assert.equal(reparsed.columns[0].type, 'yesno');
});

test('rejects oversized playbook payloads cleanly', () => {
  assert.throws(() => PB.parseColumnsYaml('x'.repeat(210 * 1024)), /200 KB/);
});

const UPSTREAM_MIKE_NDA_SKILL_MD = `---
name: "nda-tabular-review"
description: "Use this workflow to review uploaded documents and extract structured information into the tabular review columns defined in table-columns.yaml."
license: "MIT"
metadata:
  version: "1.0.0"
  author: "Open Legal Products"
  language: "English"
  mike-display-name: "NDA Tabular Review"
  mike-type: "tabular"
  mike-availability: "system"
  practice: "General Transactions"
  jurisdictions: "General"
---
# NDA Tabular Review

## Purpose

Use this workflow to review uploaded documents and extract structured information into the tabular review columns defined in \`table-columns.yaml\`.
`;

test('recognizes real upstream mike-skills tabular SKILL.md without falling back to AI and pairs with table-columns.yaml', () => {
  const cls = PB.classifyPlaybookFile(UPSTREAM_MIKE_NDA_SKILL_MD, 'SKILL.md');
  assert.equal(cls.kind, 'tabular-skill-md');
  assert.equal(cls.sourceName, 'NDA Tabular Review');

  // Standalone upstream SKILL.md asks for companion table-columns.yaml instead of returning not-playbook (AI fallback)
  const alone = PB.parsePlaybookFiles([{ name: 'SKILL.md', text: UPSTREAM_MIKE_NDA_SKILL_MD }]);
  assert.equal(alone.status, 'needs-table-columns');
  assert.equal(alone.sourceName, 'NDA Tabular Review');

  // Paired SKILL.md + table-columns.yaml resolves display name and all structured columns deterministically
  const paired = PB.parsePlaybookFiles([
    { name: 'SKILL.md', text: UPSTREAM_MIKE_NDA_SKILL_MD },
    { name: 'table-columns.yaml', text: MIKE_NDA_COLUMNS }
  ]);
  assert.equal(paired.status, 'parsed');
  assert.equal(paired.sourceName, 'NDA Tabular Review');
  assert.equal(paired.columns.length, 5);
  assert.equal(paired.columns[0].title, 'Direction');
  assert.equal(paired.columns[3].type, 'yesno');

  // Ordinary plain markdown checklist still routes to DRL AI parser
  const plainChecklist = PB.parsePlaybookFiles([
    { name: 'due-diligence-list.md', text: '# DD Checklist\n1. Check change of control clauses.\n2. Check governing law.' }
  ]);
  assert.equal(plainChecklist.status, 'not-playbook');
});
