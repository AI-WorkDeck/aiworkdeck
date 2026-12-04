#!/usr/bin/env node
// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// Turns a lock file into a CycloneDX SBOM that carries licences, for the licence gate.
// (syft and uv lock files do not record licences; the registry metadata does.)
//
//   node scripts/licence-gate/lock-sbom.mjs pypi <requirements.lock> <service-name> <out.json>
//   node scripts/licence-gate/lock-sbom.mjs npm  <package-lock.json> <name>          <out.json>
//   node scripts/licence-gate/lock-sbom.mjs dist <site-packages dir> <service-name> <out.json>
//
// pypi: every `name==version` line is looked up on pypi.org (markers are ignored, so the SBOM
// is a superset covering every platform in the universal lock). npm: reads the `license` field
// of each non-dev entry; no network. dist: reads the *.dist-info/METADATA of a really installed
// library directory (what desktop/scripts/prepare-python-service.js produced). Components get the
// property awd:service=<name>.

import { readFileSync, writeFileSync, readdirSync, existsSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

export function parseRequirementsLock(text) {
  const out = [];
  for (const line of text.split('\n')) {
    const m = /^([A-Za-z0-9_.\-]+)==([^\s;]+)/.exec(line);
    if (m) out.push({ name: m[1].toLowerCase().replace(/_/g, '-'), version: m[2] });
  }
  return out;
}

// PyPI metadata -> licence strings, most precise source first: SPDX expression, then the
// licence classifiers, then the free-text field (short, or the head of a pasted licence text).
export function pypiLicenses(info) {
  if (info.license_expression) return [info.license_expression];
  const cls = (info.classifiers || []).filter((c) => c.startsWith('License ::') && !/OSI Approved$/.test(c))
    .map((c) => c.split(' :: ').pop());
  if (cls.length) return [cls.join(' AND ')]; // classifiers are cumulative here: the gate scans the joined text
  const text = (info.license || '').trim();
  return text ? [text.length > 400 ? text.slice(0, 400) : text] : [];
}

async function fetchPypi(name, version, fetchImpl) {
  let err;
  for (let i = 0; i < 4; i++) {
    try {
      const r = await fetchImpl(`https://pypi.org/pypi/${name}/${version}/json`);
      if (r.ok) return (await r.json()).info;
      err = new Error(`HTTP ${r.status}`);
      if (r.status === 404) break;
    } catch (e) { err = e; }
    await new Promise((res) => setTimeout(res, 1000 * (i + 1)));
  }
  throw new Error(`pypi lookup failed for ${name}==${version}: ${err.message}`);
}

function bom(service, components) {
  return {
    bomFormat: 'CycloneDX', specVersion: '1.5', version: 1,
    metadata: { component: { type: 'application', name: service } },
    components: components.map((c) => ({
      type: 'library', name: c.name, version: c.version, purl: c.purl,
      licenses: c.licenses.map((l) => ({ license: { name: l } })),
      properties: [{ name: 'awd:service', value: service }]
    }))
  };
}

export async function pypiSbom(lockText, service, fetchImpl = fetch) {
  const pkgs = parseRequirementsLock(lockText);
  const out = [];
  const queue = [...pkgs];
  const workers = Array.from({ length: 12 }, async () => {
    for (let p = queue.shift(); p; p = queue.shift()) {
      const info = await fetchPypi(p.name, p.version, fetchImpl);
      out.push({ ...p, purl: `pkg:pypi/${p.name}@${p.version}`, licenses: pypiLicenses(info) });
    }
  });
  await Promise.all(workers);
  out.sort((a, b) => a.name.localeCompare(b.name));
  return bom(service, out);
}

export function npmSbom(lock, service) {
  const out = [];
  for (const [path, v] of Object.entries(lock.packages || {})) {
    if (!path || v.dev || v.devOptional) continue;
    const name = path.replace(/.*node_modules\//, '');
    const lic = typeof v.license === 'string' ? v.license : (v.license?.type || '');
    out.push({ name, version: v.version || '', purl: `pkg:npm/${name}@${v.version || ''}`, licenses: lic ? [lic] : [] });
  }
  return bom(service, out);
}

// Core metadata (PEP 566) of one installed distribution -> { name, version, licenses }.
export function parseMetadata(text) {
  const head = text.split(/\r?\n\r?\n/)[0];
  const fields = [];
  for (const line of head.split(/\r?\n/)) {
    const m = /^([A-Za-z-]+):\s?(.*)$/.exec(line);
    if (m) fields.push([m[1].toLowerCase(), m[2]]);
  }
  const get = (k) => fields.find(([n]) => n === k)?.[1] || '';
  const classifiers = fields.filter(([n]) => n === 'classifier').map(([, v]) => v);
  return {
    name: get('name').toLowerCase().replace(/_/g, '-'), version: get('version'),
    licenses: pypiLicenses({ license_expression: get('license-expression'), license: get('license'), classifiers })
  };
}

export function distSbom(libDir, service) {
  const out = [];
  for (const d of readdirSync(libDir)) {
    const meta = join(libDir, d, 'METADATA');
    if (!d.endsWith('.dist-info') || !existsSync(meta)) continue;
    const c = parseMetadata(readFileSync(meta, 'utf8'));
    out.push({ ...c, purl: `pkg:pypi/${c.name}@${c.version}` });
  }
  out.sort((a, b) => a.name.localeCompare(b.name));
  return bom(service, out);
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const [mode, input, service, outFile] = process.argv.slice(2);
  if (!['pypi', 'npm', 'dist'].includes(mode) || !outFile) {
    console.error('usage: lock-sbom.mjs pypi|npm|dist <lock-or-dir> <service-name> <out.json>');
    process.exit(2);
  }
  try {
    const sbom = mode === 'pypi' ? await pypiSbom(readFileSync(input, 'utf8'), service)
      : mode === 'dist' ? distSbom(input, service)
        : npmSbom(JSON.parse(readFileSync(input, 'utf8')), service);
    writeFileSync(outFile, JSON.stringify(sbom, null, 2) + '\n');
    console.log(`${outFile}: ${sbom.components.length} components`);
  } catch (e) { console.error(`lock-sbom: ${e.message}`); process.exit(1); }
}
