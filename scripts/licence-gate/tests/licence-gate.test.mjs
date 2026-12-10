// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

import test from 'node:test';
import assert from 'node:assert/strict';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { readFileSync } from 'node:fs';
import { classifyLicense, classifyComponent, run } from '../licence-gate.mjs';

const fx = (n) => path.join(path.dirname(fileURLToPath(import.meta.url)), 'fixtures', n);
const gate = (...argv) => {
  const out = [];
  const code = run(['--policy', fx('policy.json'), ...argv], (l) => out.push(l));
  return { code, out: out.join('\n') };
};

test('classifies SPDX ids and expressions', () => {
  assert.equal(classifyLicense('MIT'), 'ok');
  assert.equal(classifyLicense('AGPL-3.0-only'), 'strong');
  assert.equal(classifyLicense('GPL-2.0-or-later'), 'strong');
  assert.equal(classifyLicense('SSPL-1.0'), 'strong');
  assert.equal(classifyLicense('LGPL-2.1-only'), 'lgpl');
  assert.equal(classifyLicense('MPL-2.0'), 'reciprocal');
  assert.equal(classifyLicense('(MIT OR GPL-3.0-or-later)'), 'ok', 'OR takes the permissive alternative');
  assert.equal(classifyLicense('MIT AND GPL-3.0-only'), 'strong', 'AND takes the worst');
  assert.equal(classifyLicense('GPL-2.0-only WITH Classpath-exception-2.0'), 'ok');
  assert.equal(classifyLicense('GPL-2.0-with-classpath-exception'), 'ok');
  assert.equal(classifyLicense('GPL-2.0-only WITH Bison-exception-2.2'), 'strong');
});

test('classifies registry free text conservatively', () => {
  assert.equal(classifyLicense('GNU Affero General Public License v3'), 'strong');
  assert.equal(classifyLicense('Dual Licensed - GNU AFFERO GPL 3.0 or Artifex Commercial License'), 'strong');
  assert.equal(classifyLicense('GNU General Public License v3 or later (GPLv3+)'), 'strong');
  assert.equal(classifyLicense('The GNU General Public License, v2 with Universal FOSS Exception, v1.0'), 'strong');
  assert.equal(classifyLicense('GNU Lesser General Public License v3 (LGPLv3)'), 'lgpl');
  assert.equal(classifyLicense('GNU Library or Lesser General Public License (LGPL)'), 'lgpl');
  assert.equal(classifyLicense('Apache Software License'), 'ok');
  assert.equal(classifyLicense('Mozilla Public License 2.0 (MPL 2.0)'), 'reciprocal');
  assert.equal(classifyLicense('NOASSERTION'), 'unknown');
  assert.equal(classifyLicense(''), 'unknown');
});

test('several licence entries on one component are alternatives', () => {
  assert.equal(classifyComponent(['EPL-2.0', 'GPL-2.0-with-classpath-exception']), 'ok');
  assert.equal(classifyComponent(['Mozilla Public License Version 1.1', 'GENERAL PUBLIC LICENSE, version 3 (GPL-3.0)']), 'reciprocal');
  assert.equal(classifyComponent([]), 'unknown');
});

test('permissive SBOM passes, MPL and classpath-exception GPL do not fail', () => {
  const r = gate('--profile', 'clean', fx('permissive.cdx.json'));
  assert.equal(r.code, 0, r.out);
  assert.match(r.out, /LICENCE-GATE-OK/);
});

test('AGPL package in the evaluated set fails the gate and is named', () => {
  const r = gate('--profile', 'clean', fx('agpl-in-clean.cdx.json'));
  assert.equal(r.code, 1);
  assert.match(r.out, /FAIL strong copyleft[\s\S]*pymupdf@1\.27\.1/);
  assert.match(r.out, /LICENCE-GATE-FAIL/);
});

test('GPL and SSPL fail too', () => {
  const r = gate('--profile', 'clean', fx('gpl-and-sspl.cdx.json'));
  assert.equal(r.code, 1);
  assert.match(r.out, /phonemizer-fork/);
  assert.match(r.out, /mongo-thing/);
});

test('LGPL is flagged separately and only fails with --fail-on-lgpl', () => {
  const r = gate('--profile', 'clean', fx('lgpl-only.cdx.json'));
  assert.equal(r.code, 0, r.out);
  assert.match(r.out, /FLAG LGPL \(2\)[\s\S]*img2pdf[\s\S]*hibernate/);
  assert.doesNotMatch(r.out, /FAIL strong/);
  assert.equal(gate('--profile', 'clean', '--fail-on-lgpl', fx('lgpl-only.cdx.json')).code, 1);
});

test('missing licence data is listed as unknown, fails only with --fail-on-unknown; overrides resolve it', () => {
  const r = gate('--profile', 'clean', fx('unknown.cdx.json'));
  assert.equal(r.code, 0, r.out);
  assert.match(r.out, /UNKNOWN licence \(1\)[\s\S]*nameless/);
  assert.doesNotMatch(r.out, /mystery@/, 'the fixture policy gives mystery an MIT licence');
  assert.equal(gate('--profile', 'clean', '--fail-on-unknown', fx('unknown.cdx.json')).code, 1);
});

test('a profile drops the services it excludes', () => {
  const r = gate('--profile', 'clean', fx('excluded-service.cdx.json'));
  assert.equal(r.code, 0, r.out);
  assert.match(r.out, /2 excluded by profile/);
  assert.match(r.out, /1 components checked/);
  const keep = gate('--profile', 'waived', fx('excluded-service.cdx.json'));
  assert.match(keep.out, /0 excluded/);
});

test('a profile drops the packs and plugins it excludes (dev-board#1941)', () => {
  const r = gate('--profile', 'packs', '--strict', fx('excluded-pack.cdx.json'));
  assert.equal(r.code, 0, r.out);
  assert.match(r.out, /1 components checked, 2 excluded by profile/);
});

test('a row marked excluded fails when its component is still in the build', () => {
  const r = gate('--profile', 'claimsOnly', fx('excluded-pack.cdx.json'));
  assert.equal(r.code, 1, r.out);
  assert.match(r.out, /listed as excluded but still in the build \(2\)/);
});

test('accepted copyleft passes, pending copyleft fails only under --strict', () => {
  const both = [fx('agpl-in-clean.cdx.json'), fx('gpl-and-sspl.cdx.json')];
  const r = gate('--profile', 'waived', ...both);
  assert.equal(r.code, 0, r.out);
  assert.match(r.out, /ACCEPTED strong copyleft \(2[\s\S]*PENDING owner decision \(1/);
  const strict = gate('--profile', 'waived', '--strict', ...both);
  assert.equal(strict.code, 1);
});

test('unknown profile and missing inputs are usage errors, not a pass', () => {
  assert.throws(() => gate('--profile', 'nope', fx('permissive.cdx.json')), /profile "nope"/);
  assert.throws(() => gate('--profile', 'clean'), /no SBOM files/);
});

test('repository policy: clean drops pptx-service, every override has a reason, pending items are explained', () => {
  const policy = JSON.parse(readFileSync(path.join(path.dirname(fileURLToPath(import.meta.url)), '../../../legal/licence-policy.json'), 'utf8'));
  assert.ok(policy.profiles.clean.excludeServices.includes('pptx-service'));
  for (const [name, o] of Object.entries(policy.overrides)) assert.ok(o.license && o.reason, name);
  for (const [pname, p] of Object.entries(policy.profiles)) {
    for (const a of p.accept) assert.ok(['accepted', 'pending', 'excluded'].includes(a.status) && a.reason, `${pname}/${a.name}`);
  }
  // Nothing accepted in "standard" may be silently kept in "clean": clean rows are pending or excluded.
  assert.equal(policy.profiles.clean.accept.every((a) => ['pending', 'excluded'].includes(a.status)), true);
  // dev-board#1941 (a): the clean build leaves out litigation visualization and the DPIA plugin.
  assert.deepEqual(policy.profiles.clean.excludePacks, ['litigation-visual']);
  assert.deepEqual([...policy.profiles.clean.excludePlugins].sort(), ['dpia-workbench', 'litigation-visual']);
});

test('every standard-profile accepted component is named in THIRD-PARTY-COMPONENTS.md', () => {
  const root = path.join(path.dirname(fileURLToPath(import.meta.url)), '../../..');
  const policy = JSON.parse(readFileSync(path.join(root, 'legal/licence-policy.json'), 'utf8'));
  const doc = readFileSync(path.join(root, 'legal/THIRD-PARTY-COMPONENTS.md'), 'utf8').toLowerCase();
  for (const a of policy.profiles.standard.accept) assert.ok(doc.includes(a.name.toLowerCase()), `${a.name} is accepted in the policy but not listed in THIRD-PARTY-COMPONENTS.md`);
});
