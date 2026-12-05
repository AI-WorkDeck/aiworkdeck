// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const require = createRequire(import.meta.url);
const __dirname = path.dirname(fileURLToPath(import.meta.url));
const pluginRoot = path.resolve(__dirname, '..');
const repoRoot = path.resolve(pluginRoot, '../..');

const parser = require(path.join(pluginRoot, 'web', 'parser.js'));
const formatter = require(path.join(pluginRoot, 'web', 'formatter.js'));

const sampleBib = readFileSync(path.join(__dirname, 'fixtures', 'sample.bib'), 'utf8');
const sampleCsl = readFileSync(path.join(__dirname, 'fixtures', 'zotero-export.csl.json'), 'utf8');

test('BibTeX parser handles @string macros, nested braces, LaTeX diacritics, particles, and corporate authors', () => {
  const { references, warnings } = parser.parseBibtex(sampleBib, 'refs/sample.bib');
  assert.equal(warnings.length, 0);
  assert.equal(references.length, 4);

  const muller = references.find((r) => r.citationKey === 'muller2024gdpr');
  assert.ok(muller);
  assert.equal(muller.title, 'Cross-Border Transfer Safeguards under the EU GDPR');
  assert.equal(muller.venue, 'Harvard Law Review');
  assert.equal(muller.year, 2024);
  assert.equal(muller.month, 3);
  assert.equal(muller.pages, '1204\u20131248');
  assert.equal(muller.authors.length, 3);
  assert.deepEqual(muller.authors[0], { family: 'M\u00fcller', given: 'Hans-J\u00fcrgen' });
  assert.deepEqual(muller.authors[1], { family: 'Leyen', given: 'Claire', nonDroppingParticle: 'von der' });
  assert.deepEqual(muller.authors[2], { literal: 'European Data Protection Board' });

  const king = references.find((r) => r.citationKey === 'king2023contracts');
  assert.ok(king);
  assert.equal(king.title, 'Automated Redline Verification in LaTeX & DOCX Workflows');
  assert.equal(king.venue, 'Proceedings of the Journal of Machine Learning Research Workshop');
  assert.equal(king.year, 2023);
  assert.equal(king.month, 11);
  assert.equal(king.day, 15);
  assert.deepEqual(king.authors[0], { family: 'King', given: 'Martin L.', suffix: 'Jr.' });
  assert.deepEqual(king.authors[1], { family: 'Garc\u00eda', given: 'Sof\u00eda' });
  assert.deepEqual(king.authors[2], { literal: 'World Health Organization' });
});

test('BibTeX parser preserves URL/DOI literal characters, literal braces, nested commands, protected surnames, crossref, and year suffixes', () => {
  const bib = `
@proceedings{icml2024,
  title = {Proceedings of the 41st International Conference on Machine Learning},
  publisher = {PMLR},
  year = {2024a}
}
@inproceedings{garcia2024,
  author = {Juan {Garc\\'{i}a M\\'{a}rquez} and {Smith and Jones LLP}},
  title = {Nested \\emph{{DNA}} \\{Literal\\} Braces},
  crossref = {icml2024},
  doi = {10.1000/a--b_c},
  url = {https://example.org/~user/a--b/index.html}
}`;
  const { references, warnings } = parser.parseBibtex(bib, 'edge.bib');
  assert.equal(warnings.length, 0);
  const g = references.find((r) => r.citationKey === 'garcia2024');
  assert.ok(g);
  assert.equal(g.title, 'Nested DNA {Literal} Braces');
  assert.equal(g.venue, 'Proceedings of the 41st International Conference on Machine Learning');
  assert.equal(g.publisher, 'PMLR');
  assert.equal(g.year, 2024);
  assert.equal(g.dateLabel, '2024a');
  assert.equal(g.doi, '10.1000/a--b_c');
  assert.equal(g.url, 'https://example.org/~user/a--b/index.html');
  assert.deepEqual(g.authors[0], { family: 'Garc\u00eda M\u00e1rquez', given: 'Juan' });
  assert.deepEqual(g.authors[1], { literal: 'Smith and Jones LLP' });
});

test('BibTeX parser recovers subsequent valid entries after an unclosed field and drops incomplete truncated tail', () => {
  const broken = `@article{broken2025,
  author = {Doe, Jane},
  title = {Unclosed title without brace
@article{valid2025,
  author = {Smith, John},
  title = {Recovered Valid Entry},
  year = {2025}
}`;
  const { references, warnings } = parser.parseBibtex(broken, 'broken.bib');
  assert.ok(warnings.length >= 1, 'should report parse warning');
  const valid = references.find((r) => r.citationKey === 'valid2025');
  assert.ok(valid, 'must recover valid2025 after unclosed broken2025');
  assert.equal(valid.title, 'Recovered Valid Entry');
  assert.equal(valid.year, 2025);

  const truncatedBib = `@article{ok1, title = {Complete Entry}, year = {2024}}
@article{cut2, title = {Half-cut`;
  const truncRes = parser.parseBibtex(truncatedBib, 'big.bib', { truncated: true });
  assert.equal(truncRes.references.length, 1);
  assert.equal(truncRes.references[0].citationKey, 'ok1');
  assert.ok(truncRes.warnings.some((w) => /truncat/i.test(w)));
});

test('BibTeX and CSL-JSON distinguish duplicate keys, reject generic config JSON, map Zotero native JSON, and separate editors & access dates', () => {
  const dupBib = `@article{dup1, title = {First Work}, year = {2021}}
@article{dup1, title = {Second Work}, year = {2022}}`;
  const dupRes = parser.parseBibtex(dupBib, 'dup.bib');
  assert.equal(dupRes.references.length, 2);
  assert.notEqual(dupRes.references[0].id, dupRes.references[1].id, 'duplicate keys must have distinct record IDs');
  assert.ok(dupRes.warnings.some((w) => /Duplicate/i.test(w)));

  // Generic project JSON must NOT become a fake citation
  assert.equal(parser.parseCslJson('{"title":"Dashboard"}', 'dashboard.json').references.length, 0);
  assert.equal(parser.isCslJsonCandidatePath('package.json'), false);

  // Zotero / Better BibTeX native JSON export maps cleanly
  const zoteroNative = JSON.stringify({
    items: [{
      itemType: 'journalArticle',
      citationKey: 'bbt2024',
      title: 'Better BibTeX Native Export',
      publicationTitle: 'Journal of Legal Tech',
      date: '2024-05-01',
      creators: [{ creatorType: 'author', firstName: 'Ada', lastName: 'Lovelace' }]
    }]
  });
  const zRes = parser.parseCslJson(zoteroNative, 'library.json');
  assert.equal(zRes.references.length, 1);
  assert.equal(zRes.references[0].citationKey, 'bbt2024');
  assert.equal(zRes.references[0].year, 2024);
  assert.deepEqual(zRes.references[0].authors, [{ family: 'Lovelace', given: 'Ada' }]);

  // Editor-only work and undated webpage with accessed date
  const cslEdge = JSON.stringify([
    {
      id: 'ed2023',
      type: 'book',
      title: 'Handbook of Contract Law',
      editor: [{ family: 'Chen', given: 'Wei' }],
      issued: { 'date-parts': [[2023]] },
      publisher: 'Oxford University Press'
    },
    {
      id: 'web_nd',
      type: 'webpage',
      title: 'Undated Portal Guidance',
      accessed: { 'date-parts': [[2026, 12, 1]] },
      URL: 'https://example.org/guidance'
    }
  ]);
  const eRes = parser.parseCslJson(cslEdge, 'edge.csl.json');
  assert.equal(eRes.references[0].authors.length, 0);
  assert.equal(eRes.references[0].editors.length, 1);
  assert.match(formatter.formatBibliographyEntry(eRes.references[0], 'apa'), /Chen, W\. \(Ed\.\)/);
  assert.equal(eRes.references[1].year, null, 'accessed date must not become publication year');
  assert.match(formatter.formatBibliographyEntry(eRes.references[1], 'apa'), /^Undated Portal Guidance\. \(n\.d\.\)\./);
  assert.doesNotMatch(formatter.formatBibliographyEntry(eRes.references[1], 'chicago'), /n\.d\.\./);
});

test('Zotero CSL-JSON parser supports array exports, wrapper objects, literal dates, and string date-parts', () => {
  const { references, warnings } = parser.parseCslJson(sampleCsl, 'refs/zotero-export.csl.json');
  assert.equal(warnings.length, 0);
  assert.equal(references.length, 3);
  assert.equal(references[0].citationKey, 'vaswani2017attention');
  assert.equal(references[0].year, 2017);
  assert.equal(references[1].year, 2024);
  assert.equal(references[2].type, 'legal_case');
  assert.equal(references[2].year, 1984);
});

test('Search ranks exact citation keys first and folds diacritics across author, title, and year', () => {
  const all = [
    ...parser.parseBibtex(sampleBib, 'sample.bib').references,
    ...parser.parseCslJson(sampleCsl, 'zotero.json').references
  ];
  assert.equal(parser.searchReferences(all, 'muller 2024')[0].citationKey, 'muller2024gdpr');
  assert.equal(parser.searchReferences(all, 'vaswani2017attention')[0].citationKey, 'vaswani2017attention');
  assert.equal(parser.searchReferences(all, '民法典')[0].citationKey, 'zhang2025civil');
  assert.equal(parser.searchReferences(all, '', { sourcePath: 'zotero.json' }).length, 3);
});

test('Citation formatter produces accurate APA 7, Chicago, IEEE, Bluebook, and GB/T 7714 outputs', () => {
  const bibRefs = parser.parseBibtex(sampleBib, 'sample.bib').references;
  const cslRefs = parser.parseCslJson(sampleCsl, 'zotero.json').references;
  const muller = bibRefs.find((r) => r.citationKey === 'muller2024gdpr');
  const brown = bibRefs.find((r) => r.citationKey === 'brown1954board');
  const zhang = bibRefs.find((r) => r.citationKey === 'zhang2025civil');
  const sec = cslRefs.find((r) => r.citationKey === 'sec2024climate');

  // APA 7th preserves hyphenated initials H.-J.
  assert.equal(formatter.formatInlineCitation(muller, 'apa', { locator: 'p. 1210' }), '(M\u00fcller et al., 2024, p. 1210)');
  const apaBib = formatter.formatBibliographyEntry(muller, 'apa');
  assert.match(apaBib, /M\u00fcller, H\.-J\./);
  assert.match(apaBib, /von der Leyen, C\./);
  assert.match(apaBib, /https:\/\/doi\.org\/10\.5555\/hlr\.2024\.137\.5/);

  // Chicago Author-Date
  assert.equal(formatter.formatInlineCitation(sec, 'chicago'), '(U.S. Securities and Exchange Commission 2024)');

  // IEEE stable document numbering & range grouping + sparse record punctuation
  assert.equal(formatter.formatInlineCitation(muller, 'ieee', { index: 2 }), '[2]');
  assert.match(formatter.formatBibliographyEntry(muller, 'ieee', 2), /^\[2\] H\.-J\. M\u00fcller/);
  const numMap = { [muller.id]: 1, [brown.id]: 2, [zhang.id]: 3 };
  assert.equal(formatter.formatInlineCitationGroup([muller], 'ieee', { numberMap: numMap, locator: 'p. 5' }), '[1, p. 5]');
  assert.equal(formatter.formatInlineCitationGroup([muller, brown, zhang], 'ieee', { numberMap: numMap }), '[1]\u2013[3]');
  assert.equal(formatter.formatInlineCitationGroup([muller, zhang], 'ieee', { numberMap: numMap }), '[1], [3]');

  // Bluebook case pinpoint BEFORE parenthetical year + legislation template
  assert.equal(
    formatter.formatInlineCitation(brown, 'bluebook', { locator: '495' }),
    'Brown v. Board of Education, 347 U.S. 483, 495 (1954)'
  );
  const statute = {
    id: 'usc42', citationKey: 'usc42', type: 'legislation',
    title: 'Civil Rights Act', volume: '42', venue: 'U.S.C.', section: '1983', year: 2024, authors: [], editors: []
  };
  assert.equal(formatter.formatInlineCitation(statute, 'bluebook'), 'Civil Rights Act, 42 U.S.C. \u00a7 1983 (2024)');

  // GB/T 7714 consistent numbered inline & bibliography
  assert.equal(formatter.formatInlineCitation(zhang, 'gbt7714', { index: 4 }), '[4]');
  assert.match(
    formatter.formatBibliographyEntry(zhang, 'gbt7714', 4),
    /^\[4\] 张明楷, 王利明\. 民法典合同编违约责任的体系解释\[J\]\. 中国法学, 2025, 42\(2\): 18/
  );
});

test('Manifest l10n wiring, host .bib allowlists, verbatim SDK copy, and zero-network invariants hold', () => {
  const manifest = JSON.parse(readFileSync(path.join(pluginRoot, 'manifest.json'), 'utf8'));
  const en = JSON.parse(readFileSync(path.join(pluginRoot, 'l10n', 'en-US.json'), 'utf8'));
  const zh = JSON.parse(readFileSync(path.join(pluginRoot, 'l10n', 'zh-CN.json'), 'utf8'));

  assert.equal(manifest.id, 'zotero-bibtex-connector');
  assert.deepEqual(manifest.permissions, ['file_read', 'editor']);
  assert.equal(manifest.permissions.includes('network'), false);
  assert.deepEqual(manifest.backendJars, []);
  assert.deepEqual(Object.keys(en).sort(), Object.keys(zh).sort());

  // Resolve every %key% placeholder in manifest against both locales
  const placeholders = [
    manifest.name,
    manifest.description,
    manifest.contributes.views[0].name,
    ...manifest.settings.flatMap((s) => [s.label, s.description])
  ];
  for (const ph of placeholders) {
    assert.match(ph, /^%[a-zA-Z0-9._-]+%$/, `Expected %key% placeholder, got ${ph}`);
    const key = ph.slice(1, -1);
    assert.ok(en[key] && en[key].trim(), `Missing en-US translation for ${key}`);
    assert.ok(zh[key] && zh[key].trim(), `Missing zh-CN translation for ${key}`);
  }

  // Verify no network calls in plugin scripts
  for (const file of ['index.html', 'app.js', 'parser.js', 'formatter.js']) {
    const src = readFileSync(path.join(pluginRoot, 'web', file), 'utf8');
    assert.equal(/\bfetch\s*\(|XMLHttpRequest|WebSocket|sendBeacon/.test(src), false, `${file} must not make network requests`);
  }

  // Verify verbatim SDK copy
  const sdkSource = readFileSync(path.join(repoRoot, 'sdk/plugin-sdk/awd-plugin-sdk.js'), 'utf8');
  const sdkCopy = readFileSync(path.join(pluginRoot, 'web/awd-plugin-sdk.js'), 'utf8');
  assert.equal(sdkCopy, sdkSource);

  // Verify host read allowlists accept .bib and .bibtex
  const paneSrc = readFileSync(path.join(repoRoot, 'frontend/src/components/PluginPane.vue'), 'utf8');
  assert.match(paneSrc, /'bib'\s*,\s*'bibtex'/);
  const extractorSrc = readFileSync(
    path.join(repoRoot, 'backend/src/main/java/com/checkba/service/ai/context/FileContentExtractorService.java'),
    'utf8'
  );
  assert.match(extractorSrc, /"bib"\s*,\s*"bibtex"/);
});
