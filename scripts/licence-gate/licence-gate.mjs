#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// Licence gate for the "Clean Enterprise Build" (dev-board#1941).
//
// Reads CycloneDX SBOMs and fails when a package under a strong copyleft licence (AGPL, GPL,
// SSPL) is in the evaluated set and is not explicitly accepted in legal/licence-policy.json.
// LGPL packages are listed separately (flag only, unless --fail-on-lgpl). Reciprocal file-level
// licences (MPL, EPL, CDDL) are counted but never fail the gate.
//
//   node scripts/licence-gate/licence-gate.mjs --profile clean [--policy legal/licence-policy.json]
//        [--fail-on-lgpl] [--fail-on-unknown] [--strict] <sbom.json>...
//
// Profiles come from the policy file. A profile drops components that belong to a service or
// service it excludes (property awd:service on the component), then applies its own `accept`
// list. Nothing is accepted by default. An accept entry with
// "status": "pending" is a known finding that waits for an owner decision: it is printed as
// PENDING and only fails the run under --strict.

import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';

// Severity of one licence, worst last. `reciprocal` and `ok` never fail the gate.
export const LEVEL = { ok: 0, reciprocal: 1, lgpl: 2, unknown: 3, strong: 4 };

const OP = new Set(['AND', 'OR', 'WITH']);

function tokenize(expr) {
  return expr.replace(/\(/g, ' ( ').replace(/\)/g, ' ) ').split(/\s+/).filter(Boolean);
}

// Free text (PyPI "License" fields, classifier names, whole licence texts): conservative keyword
// scan of the first 400 characters. Dual-licence wording ("AGPL or commercial") stays strong,
// because the commercial alternative is not one we hold.
function classifyText(text) {
  const t = text.slice(0, 400).toUpperCase();
  if (/AFFERO|\bAGPL|SSPL|SERVER SIDE PUBLIC/.test(t)) return 'strong';
  if (/LESSER GENERAL|LIBRARY GENERAL|\bLGPL/.test(t)) return 'lgpl';
  if (/GNU GENERAL PUBLIC|\bGPL/.test(t)) return /CLASSPATH/.test(t) ? 'ok' : 'strong';
  if (/MOZILLA|\bMPL\b|\bEPL\b|ECLIPSE PUBLIC|\bCDDL\b|\bEUPL\b/.test(t)) return 'reciprocal';
  return 'ok';
}

function classifyId(id) {
  const u = id.toUpperCase();
  if (/CLASSPATH/.test(u)) return 'ok'; // deprecated SPDX ids such as GPL-2.0-with-classpath-exception
  if (/^(A|SS)GPL|^SSPL|^AGPL/.test(u)) return 'strong';
  if (/^LGPL/.test(u)) return 'lgpl';
  if (/^GPL/.test(u)) return 'strong';
  if (/^(MPL|EPL|CDDL|EUPL|OSL)/.test(u)) return 'reciprocal';
  return 'ok';
}

// Evaluate an SPDX-style expression: OR picks the best alternative, AND the worst, and
// `X WITH Classpath-exception-2.0` is not copyleft in practice. Anything that does not parse
// as an expression falls back to the text scan.
export function classifyLicense(raw) {
  const s = String(raw ?? '').trim();
  if (!s || /^(NOASSERTION|UNKNOWN|NONE)$/i.test(s)) return 'unknown';
  const toks = tokenize(s);
  const idLike = (x) => /^[A-Za-z0-9.+\-]+$/.test(x);
  const wellFormed = toks.length > 0 && toks.every((x) => x === '(' || x === ')' || OP.has(x) || idLike(x))
    && (toks.length === 1 || toks.some((x) => OP.has(x)));
  if (!wellFormed) return classifyText(s);
  let i = 0;
  const peek = () => toks[i];
  const parseOr = () => {
    let best = parseAnd();
    while (peek() && peek() === 'OR') { i++; const r = parseAnd(); if (LEVEL[r] < LEVEL[best]) best = r; }
    return best;
  };
  const parseAnd = () => {
    let worst = parseAtom();
    while (peek() && peek() === 'AND') { i++; const r = parseAtom(); if (LEVEL[r] > LEVEL[worst]) worst = r; }
    return worst;
  };
  const parseAtom = () => {
    const t = toks[i++];
    if (t === '(') { const r = parseOr(); i++; return r; }
    let level = classifyId(t);
    if (peek() && peek() === 'WITH') { i++; const exc = toks[i++] || ''; if (/CLASSPATH/i.test(exc)) level = 'ok'; }
    return level;
  };
  try {
    const r = parseOr();
    return i >= toks.length ? r : classifyText(s);
  } catch {
    return classifyText(s);
  }
}

// Several licence entries on one component are alternatives, as in a Maven POM or a dual-licensed
// package: the user may pick the best one. Where licences are cumulative the producer must put
// them in one string ("A AND B"), which is scanned as a whole (see lock-sbom.mjs).
export function classifyComponent(licenses) {
  if (!licenses.length) return 'unknown';
  return licenses.map(classifyLicense).reduce((a, b) => (LEVEL[b] < LEVEL[a] ? b : a));
}

function licenseStrings(c) {
  const out = [];
  for (const l of c.licenses || []) {
    if (l.expression) out.push(l.expression);
    else if (l.license) out.push(l.license.id || l.license.name || '');
  }
  return out.filter((x) => x !== '');
}

function prop(c, name) {
  return (c.properties || []).find((p) => p.name === name)?.value;
}

export function readComponents(sbom, source) {
  const out = [];
  const walk = (list) => {
    for (const c of list || []) {
      out.push({
        name: c.name, version: c.version || '', purl: c.purl || '', source,
        service: prop(c, 'awd:service') || '', pack: prop(c, 'awd:pack') || '', plugin: prop(c, 'awd:plugin') || '',
        licenses: licenseStrings(c)
      });
      walk(c.components);
    }
  };
  walk(sbom.components);
  return out;
}

const keyOf = (c) => c.name.toLowerCase();

// `profile` is a policy.profiles entry: { excludeServices, excludePacks, excludePlugins, accept: [{ name, reason, status }] }.
// status 'excluded' documents a component the profile leaves out (by service, pack or plugin); if such a component
// is still in the evaluated set the exclusion is not real and the run fails (dev-board#1941).
export function evaluate(components, policy, profile = {}) {
  const overrides = policy.overrides || {};
  const exService = new Set(profile.excludeServices || []);
  const exPack = new Set(profile.excludePacks || []);
  const exPlugin = new Set(profile.excludePlugins || []);
  const accept = new Map((profile.accept || []).map((a) => [a.name.toLowerCase(), a]));
  const res = { checked: 0, excluded: 0, failures: [], waived: [], lgpl: [], unknown: [], reciprocal: 0, notExcluded: [] };
  const seen = new Set();
  for (const c of components) {
    if (exService.has(c.service) || exPack.has(c.pack) || exPlugin.has(c.plugin)) { res.excluded++; continue; }
    const dedupe = `${keyOf(c)}@${c.version}|${c.licenses.join(',')}`;
    if (seen.has(dedupe)) continue;
    seen.add(dedupe);
    res.checked++;
    const ov = overrides[keyOf(c)];
    const licenses = ov ? [ov.license] : c.licenses;
    const level = classifyComponent(licenses);
    const row = { name: c.name, version: c.version, licenses, source: c.source, service: c.service };
    if (level === 'strong') {
      const a = accept.get(keyOf(c));
      if (a && a.status === 'excluded') res.notExcluded.push({ ...row, reason: a.reason });
      else if (a) res.waived.push({ ...row, reason: a.reason, status: a.status || 'accepted' });
      else res.failures.push(row);
    } else if (level === 'lgpl') res.lgpl.push(row);
    else if (level === 'unknown') res.unknown.push(row);
    else if (level === 'reciprocal') res.reciprocal++;
  }
  return res;
}

export function loadSboms(files) {
  return files.flatMap((f) => readComponents(JSON.parse(readFileSync(f, 'utf8')), f));
}

function parseArgs(argv) {
  const a = { files: [], policy: 'legal/licence-policy.json', profile: 'clean', failOnLgpl: false, failOnUnknown: false, strict: false };
  for (let i = 0; i < argv.length; i++) {
    const v = argv[i];
    if (v === '--profile') a.profile = argv[++i];
    else if (v === '--policy') a.policy = argv[++i];
    else if (v === '--fail-on-lgpl') a.failOnLgpl = true;
    else if (v === '--fail-on-unknown') a.failOnUnknown = true;
    else if (v === '--strict') a.strict = true;
    else if (v.startsWith('--')) throw new Error(`unknown option ${v}`);
    else a.files.push(v);
  }
  return a;
}

const fmt = (r) => `  ${r.name}@${r.version || '?'}  [${r.licenses.join(' ; ') || 'no licence data'}]  (${r.service || r.source})`;

export function run(argv, log = console.log) {
  const args = parseArgs(argv);
  if (!args.files.length) throw new Error('no SBOM files given');
  const policy = JSON.parse(readFileSync(args.policy, 'utf8'));
  const profile = policy.profiles?.[args.profile];
  if (!profile) throw new Error(`profile "${args.profile}" not in ${args.policy}`);
  const res = evaluate(loadSboms(args.files), policy, profile);
  log(`licence gate, profile ${args.profile}: ${res.checked} components checked, ${res.excluded} excluded by profile, ${res.reciprocal} reciprocal (MPL/EPL/CDDL)`);
  const pending = res.waived.filter((r) => r.status === 'pending');
  const accepted = res.waived.filter((r) => r.status !== 'pending');
  if (accepted.length) { log(`ACCEPTED strong copyleft (${accepted.length}, listed in ${args.policy}):`); accepted.forEach((r) => log(fmt(r) + `\n    reason: ${r.reason}`)); }
  if (pending.length) { log(`PENDING owner decision (${pending.length}, strong copyleft kept only until decided):`); pending.forEach((r) => log(fmt(r) + `\n    reason: ${r.reason}`)); }
  if (res.lgpl.length) { log(`FLAG LGPL (${res.lgpl.length}):`); res.lgpl.forEach((r) => log(fmt(r))); }
  if (res.unknown.length) { log(`UNKNOWN licence (${res.unknown.length}):`); res.unknown.forEach((r) => log(fmt(r))); }
  let bad = res.failures.length + res.notExcluded.length;
  if (res.notExcluded.length) { log(`FAIL listed as excluded but still in the build (${res.notExcluded.length}):`); res.notExcluded.forEach((r) => log(fmt(r))); }
  if (res.failures.length) { log(`FAIL strong copyleft not accepted (${res.failures.length}):`); res.failures.forEach((r) => log(fmt(r))); }
  if (args.strict) bad += pending.length;
  if (args.failOnLgpl) bad += res.lgpl.length;
  if (args.failOnUnknown) bad += res.unknown.length;
  log(bad ? 'LICENCE-GATE-FAIL' : 'LICENCE-GATE-OK');
  return bad ? 1 : 0;
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  try { process.exit(run(process.argv.slice(2))); } catch (e) { console.error(`licence gate: ${e.message}`); process.exit(2); }
}
