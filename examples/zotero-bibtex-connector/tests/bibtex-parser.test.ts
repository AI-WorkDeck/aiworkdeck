// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

import { describe, it, expect } from 'vitest';
import {
  parseBibTeX,
  parseCslJson,
  parseReferences,
  cleanBibTeXValue,
  parseBibTeXAuthors,
  formatInlineCitation,
  formatBibliographyEntry,
} from '../src/bibtex-parser.js';

// ── Synthetic BibTeX fixture ──────────────────────────────────────────────────
const SAMPLE_BIB = `
@article{smith2024deep,
  author    = {Smith, John and Doe, Jane},
  title     = {Deep Learning for {Natural Language Processing}},
  journal   = {Journal of Machine Learning Research},
  year      = {2024},
  volume    = {25},
  number    = {3},
  pages     = {1--48},
  doi       = {10.1234/jmlr.2024.001},
}

@book{knuth1997art,
  author    = {Knuth, Donald E.},
  title     = {The Art of Computer Programming},
  publisher = {Addison-Wesley},
  year      = {1997},
  volume    = {1},
}

@inproceedings{liu2023acl,
  author    = {Liu, Wei and Zhang, Mei},
  title     = {Efficient Attention Mechanisms in {Transformers}},
  booktitle = {Proceedings of ACL 2023},
  year      = {2023},
  pages     = {456--469},
}

@misc{openai2024gpt,
  author = {OpenAI},
  title  = {{GPT-4} Technical Report},
  year   = {2024},
  url    = {https://openai.com/research/gpt-4},
}

@techreport{nist2024ai,
  author      = {National Institute of Standards and Technology},
  title       = {{AI} Risk Management Framework 1.0},
  institution = {NIST},
  year        = {2024},
  number      = {NIST AI 100-1},
}
`;

// ── Synthetic CSL-JSON fixture ────────────────────────────────────────────────
const SAMPLE_CSL_JSON = JSON.stringify([
  {
    id: 'wang2024llm',
    type: 'article-journal',
    title: 'Large Language Models: A Survey',
    author: [{ family: 'Wang', given: 'Li' }, { family: 'Chen', given: 'Xiao' }],
    'container-title': 'ACM Computing Surveys',
    issued: { 'date-parts': [[2024, 3, 15]] },
    DOI: '10.1145/survey.2024',
    volume: '56',
    issue: '2',
    page: '1-45',
  },
  {
    id: 'zhao2023multilingual',
    type: 'paper-conference',
    title: 'Multilingual Pre-Training Without Parallel Data',
    author: [{ family: 'Zhao', given: 'Yue' }],
    'container-title': 'EMNLP 2023',
    issued: { 'date-parts': [[2023, 12, 6]] },
  },
]);

// ─────────────────────────────────────────────────────────────────────────────
// cleanBibTeXValue
// ─────────────────────────────────────────────────────────────────────────────
describe('cleanBibTeXValue', () => {
  it('removes outer braces', () => {
    expect(cleanBibTeXValue('{Hello World}')).toBe('Hello World');
  });

  it('removes outer quotes', () => {
    expect(cleanBibTeXValue('"Hello World"')).toBe('Hello World');
  });

  it('strips LaTeX emph command', () => {
    expect(cleanBibTeXValue('{\\emph{important} text}')).toBe('important text');
  });

  it('strips LaTeX textbf command', () => {
    expect(cleanBibTeXValue('{\\textbf{bold}}')).toBe('bold');
  });

  it('handles nested braces', () => {
    expect(cleanBibTeXValue('{Natural Language Processing {NLP}}')).toBe('Natural Language Processing NLP');
  });

  it('normalises whitespace', () => {
    expect(cleanBibTeXValue('{  hello   world  }')).toBe('hello world');
  });

  it('handles empty input', () => {
    expect(cleanBibTeXValue('')).toBe('');
  });
});

// ─────────────────────────────────────────────────────────────────────────────
// parseBibTeXAuthors
// ─────────────────────────────────────────────────────────────────────────────
describe('parseBibTeXAuthors', () => {
  it('parses single author Last, First', () => {
    const authors = parseBibTeXAuthors('{Smith, John}');
    expect(authors).toHaveLength(1);
    expect(authors[0]).toBe('John Smith');
  });

  it('parses two authors separated by "and"', () => {
    const authors = parseBibTeXAuthors('{Smith, John and Doe, Jane}');
    expect(authors).toHaveLength(2);
    expect(authors[0]).toBe('John Smith');
    expect(authors[1]).toBe('Jane Doe');
  });

  it('parses author without comma', () => {
    const authors = parseBibTeXAuthors('{OpenAI}');
    expect(authors).toHaveLength(1);
    expect(authors[0]).toBe('OpenAI');
  });

  it('handles empty input', () => {
    expect(parseBibTeXAuthors('')).toHaveLength(0);
  });
});

// ─────────────────────────────────────────────────────────────────────────────
// parseBibTeX — basic
// ─────────────────────────────────────────────────────────────────────────────
describe('parseBibTeX', () => {
  const refs = parseBibTeX(SAMPLE_BIB);

  it('parses 5 entries', () => {
    expect(refs).toHaveLength(5);
  });

  it('parses @article correctly', () => {
    const r = refs.find(r => r.id === 'smith2024deep')!;
    expect(r).toBeDefined();
    expect(r.type).toBe('article-journal');
    expect(r.title).toBe('Deep Learning for Natural Language Processing');
    expect(r.authors).toHaveLength(2);
    expect(r.authors[0]).toBe('John Smith');
    expect(r.authors[1]).toBe('Jane Doe');
    expect(r.year).toBe('2024');
    expect(r.journal).toBe('Journal of Machine Learning Research');
    expect(r.doi).toBe('10.1234/jmlr.2024.001');
    expect(r.volume).toBe('25');
    expect(r.pages).toBe('1--48');
  });

  it('parses @book correctly', () => {
    const r = refs.find(r => r.id === 'knuth1997art')!;
    expect(r.type).toBe('book');
    expect(r.title).toBe('The Art of Computer Programming');
    expect(r.publisher).toBe('Addison-Wesley');
    expect(r.year).toBe('1997');
  });

  it('parses @inproceedings correctly', () => {
    const r = refs.find(r => r.id === 'liu2023acl')!;
    expect(r.type).toBe('paper-conference');
    expect(r.booktitle).toBe('Proceedings of ACL 2023');
    expect(r.authors).toHaveLength(2);
  });

  it('parses @misc with URL', () => {
    const r = refs.find(r => r.id === 'openai2024gpt')!;
    expect(r.url).toBe('https://openai.com/research/gpt-4');
    expect(r.title).toBe('GPT-4 Technical Report');
  });

  it('parses @techreport', () => {
    const r = refs.find(r => r.id === 'nist2024ai')!;
    expect(r.type).toBe('report');
    expect(r.title).toBe('AI Risk Management Framework 1.0');
  });

  it('evidence_id is stable (same id on repeated parse)', () => {
    const refs2 = parseBibTeX(SAMPLE_BIB);
    expect(refs2.map(r => r.id)).toEqual(refs.map(r => r.id));
  });
});

// ─────────────────────────────────────────────────────────────────────────────
// parseCslJson
// ─────────────────────────────────────────────────────────────────────────────
describe('parseCslJson', () => {
  const refs = parseCslJson(SAMPLE_CSL_JSON);

  it('parses 2 entries', () => {
    expect(refs).toHaveLength(2);
  });

  it('parses article-journal correctly', () => {
    const r = refs.find(r => r.id === 'wang2024llm')!;
    expect(r.type).toBe('article-journal');
    expect(r.title).toBe('Large Language Models: A Survey');
    expect(r.authors).toHaveLength(2);
    expect(r.authors[0]).toBe('Li Wang');
    expect(r.year).toBe('2024');
    expect(r.doi).toBe('10.1145/survey.2024');
  });

  it('handles missing date gracefully', () => {
    const r = refs.find(r => r.id === 'zhao2023multilingual')!;
    expect(r.year).toBe('2023');
  });

  it('returns empty array for invalid JSON', () => {
    expect(parseCslJson('not json')).toHaveLength(0);
  });

  it('returns empty array for empty input', () => {
    expect(parseCslJson('[]')).toHaveLength(0);
  });
});

// ─────────────────────────────────────────────────────────────────────────────
// parseReferences — auto-detection
// ─────────────────────────────────────────────────────────────────────────────
describe('parseReferences', () => {
  it('auto-detects BibTeX', () => {
    const refs = parseReferences(SAMPLE_BIB);
    expect(refs.length).toBeGreaterThanOrEqual(5);
  });

  it('auto-detects CSL-JSON array', () => {
    const refs = parseReferences(SAMPLE_CSL_JSON);
    expect(refs.length).toBeGreaterThanOrEqual(2);
  });

  it('returns empty for empty content', () => {
    expect(parseReferences('')).toHaveLength(0);
    expect(parseReferences('   ')).toHaveLength(0);
  });
});

// ─────────────────────────────────────────────────────────────────────────────
// formatInlineCitation
// ─────────────────────────────────────────────────────────────────────────────
describe('formatInlineCitation', () => {
  const ref = parseBibTeX(SAMPLE_BIB).find(r => r.id === 'smith2024deep')!;

  it('inline style returns [n]', () => {
    expect(formatInlineCitation(ref, 'inline', 3)).toBe('[3]');
  });

  it('author_year style returns (Last, year)', () => {
    const citation = formatInlineCitation(ref, 'author_year', 1);
    expect(citation).toMatch(/Smith/);
    expect(citation).toMatch(/2024/);
  });

  it('author_year with two authors uses "&"', () => {
    const citation = formatInlineCitation(ref, 'author_year', 1);
    expect(citation).toMatch(/Smith & Doe|Smith et al/);
  });

  it('footnote style includes title', () => {
    const citation = formatInlineCitation(ref, 'footnote', 1);
    expect(citation).toMatch(/Smith/);
    expect(citation).toMatch(/Deep Learning/);
  });
});

// ─────────────────────────────────────────────────────────────────────────────
// formatBibliographyEntry
// ─────────────────────────────────────────────────────────────────────────────
describe('formatBibliographyEntry', () => {
  const ref = parseBibTeX(SAMPLE_BIB).find(r => r.id === 'smith2024deep')!;

  it('contains author name', () => {
    expect(formatBibliographyEntry(ref)).toMatch(/Smith/);
  });

  it('contains year', () => {
    expect(formatBibliographyEntry(ref)).toMatch(/2024/);
  });

  it('contains title', () => {
    expect(formatBibliographyEntry(ref)).toMatch(/Deep Learning/);
  });

  it('contains DOI', () => {
    expect(formatBibliographyEntry(ref)).toMatch(/doi.org.*jmlr/);
  });

  it('is a non-empty string', () => {
    expect(formatBibliographyEntry(ref).length).toBeGreaterThan(20);
  });
});
