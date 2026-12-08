// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

export interface Reference {
  id: string;
  type: string;
  title: string;
  authors: string[];
  year: string;
  journal?: string;
  booktitle?: string;
  publisher?: string;
  doi?: string;
  url?: string;
  volume?: string;
  number?: string;
  pages?: string;
  abstract?: string;
  keywords?: string[];
  raw: Record<string, string>;
}

/** Map BibTeX entry types to CSL types */
const BIBTEX_TYPE_MAP: Record<string, string> = {
  article:        'article-journal',
  book:           'book',
  booklet:        'pamphlet',
  conference:     'paper-conference',
  inbook:         'chapter',
  incollection:   'chapter',
  inproceedings:  'paper-conference',
  manual:         'book',
  mastersthesis:  'thesis',
  misc:           'article',
  phdthesis:      'thesis',
  proceedings:    'book',
  techreport:     'report',
  unpublished:    'manuscript',
  online:         'webpage',
  www:            'webpage',
};

/**
 * Remove outer braces and LaTeX commands from a BibTeX field value.
 * Handles nested braces, \emph{}, \textbf{}, {\'{e}} accents, etc.
 */
export function cleanBibTeXValue(raw: string): string {
  if (!raw) return '';
  let s = raw.trim();
  // Strip outermost quotes or braces used as delimiters
  if ((s.startsWith('{') && s.endsWith('}')) ||
      (s.startsWith('"') && s.endsWith('"'))) {
    s = s.slice(1, -1);
  }
  // Replace common LaTeX accents: {\'e} → é, {\"{o}} → ö, etc.
  s = s.replace(/\{\\['`^"~=.u]([a-zA-Z])\}/g, (_, c) => c);
  s = s.replace(/\\['`^"~=.u]\{([a-zA-Z])\}/g, (_, c) => c);
  // Replace LaTeX commands: \emph{X} → X, \textbf{X} → X
  s = s.replace(/\\(?:emph|textbf|textit|texttt|textrm)\{([^}]*)\}/g, '$1');
  // Remove remaining braces used for grouping
  s = s.replace(/[{}]/g, '');
  // Normalize whitespace
  s = s.replace(/\s+/g, ' ').trim();
  return s;
}

/**
 * Parse BibTeX author field "Last, First and Last2, First2 and ..."
 * Returns array of "First Last" display names.
 */
export function parseBibTeXAuthors(raw: string): string[] {
  if (!raw) return [];
  return cleanBibTeXValue(raw)
    .split(/\s+and\s+/i)
    .map(a => {
      a = a.trim();
      if (!a) return '';
      // "Last, First Middle" → "First Middle Last"
      const commaIdx = a.indexOf(',');
      if (commaIdx > -1) {
        const last  = a.slice(0, commaIdx).trim();
        const first = a.slice(commaIdx + 1).trim();
        return first ? `${first} ${last}` : last;
      }
      return a;
    })
    .filter(Boolean);
}

/** Parse a raw BibTeX field string, returning key→value record. */
function parseFields(body: string): Record<string, string> {
  const fields: Record<string, string> = {};
  let i = 0;
  while (i < body.length) {
    // Skip whitespace and commas
    while (i < body.length && /[\s,]/.test(body[i])) i++;
    if (i >= body.length) break;

    // Read key
    const keyStart = i;
    while (i < body.length && body[i] !== '=') i++;
    if (i >= body.length) break;
    const key = body.slice(keyStart, i).trim().toLowerCase();
    i++; // skip '='

    // Skip whitespace
    while (i < body.length && /\s/.test(body[i])) i++;
    if (i >= body.length) break;

    // Read value (brace-delimited or quote-delimited or bare)
    let value = '';
    if (body[i] === '{') {
      let depth = 0;
      const start = i;
      while (i < body.length) {
        if (body[i] === '{') depth++;
        else if (body[i] === '}') {
          depth--;
          if (depth === 0) { i++; break; }
        }
        i++;
      }
      value = body.slice(start, i);
    } else if (body[i] === '"') {
      i++; // skip opening quote
      const start = i;
      while (i < body.length && body[i] !== '"') {
        if (body[i] === '\\') i++; // skip escaped char
        i++;
      }
      value = '"' + body.slice(start, i) + '"';
      if (i < body.length) i++; // skip closing quote
    } else {
      // Bare value (number, macro name)
      const start = i;
      while (i < body.length && body[i] !== ',' && body[i] !== '}') i++;
      value = body.slice(start, i).trim();
    }
    if (key) fields[key] = value;
  }
  return fields;
}

/**
 * Parse a BibTeX string (.bib content) into an array of Reference objects.
 * Handles @string macros, nested braces, and all standard entry types.
 */
export function parseBibTeX(content: string): Reference[] {
  const refs: Reference[] = [];
  const strings: Record<string, string> = {};

  // Scan for @-entries
  const entryRe = /@(\w+)\s*\{/gi;
  let match: RegExpExecArray | null;

  while ((match = entryRe.exec(content)) !== null) {
    const entryType = match[1].toLowerCase();
    const bodyStart = entryRe.lastIndex;

    // Find matching closing brace
    let depth = 1;
    let i = bodyStart;
    while (i < content.length && depth > 0) {
      if (content[i] === '{') depth++;
      else if (content[i] === '}') depth--;
      i++;
    }
    const body = content.slice(bodyStart, i - 1);

    if (entryType === 'comment' || entryType === 'preamble') continue;

    if (entryType === 'string') {
      // Parse @string{key = "value"} macros
      const eqIdx = body.indexOf('=');
      if (eqIdx > -1) {
        const macroKey  = body.slice(0, eqIdx).trim().toLowerCase();
        const macroVal  = cleanBibTeXValue(body.slice(eqIdx + 1).trim());
        strings[macroKey] = macroVal;
      }
      continue;
    }

    // Extract cite key (first token before first comma)
    const commaIdx = body.indexOf(',');
    if (commaIdx < 0) continue;
    const citeKey = body.slice(0, commaIdx).trim();
    if (!citeKey) continue;

    const fields = parseFields(body.slice(commaIdx + 1));

    // Resolve @string macros in field values
    for (const k of Object.keys(fields)) {
      const v = fields[k];
      if (!v.startsWith('{') && !v.startsWith('"') && strings[v.toLowerCase()]) {
        fields[k] = '{' + strings[v.toLowerCase()] + '}';
      }
    }

    const clean = (k: string) => cleanBibTeXValue(fields[k] || '');

    refs.push({
      id:        citeKey,
      type:      BIBTEX_TYPE_MAP[entryType] || 'article',
      title:     clean('title'),
      authors:   parseBibTeXAuthors(fields['author'] || ''),
      year:      clean('year'),
      journal:   clean('journal'),
      booktitle: clean('booktitle'),
      publisher: clean('publisher'),
      doi:       clean('doi'),
      url:       clean('url'),
      volume:    clean('volume'),
      number:    clean('number'),
      pages:     clean('pages'),
      abstract:  clean('abstract'),
      keywords:  clean('keywords') ? clean('keywords').split(/[;,]/).map(k => k.trim()).filter(Boolean) : [],
      raw:       Object.fromEntries(Object.entries(fields).map(([k, v]) => [k, cleanBibTeXValue(v)])),
    });
  }

  return refs;
}

/** Parse a CSL-JSON array into Reference objects. */
export function parseCslJson(content: string): Reference[] {
  let data: unknown;
  try {
    data = JSON.parse(content);
  } catch {
    return [];
  }

  const items: unknown[] = Array.isArray(data) ? data : (data as Record<string, unknown>)['items'] as unknown[] ?? [];

  return items
    .filter((item): item is Record<string, unknown> => typeof item === 'object' && item !== null)
    .map(item => {
      const authorField = (item['author'] as Array<{ family?: string; given?: string; literal?: string }> | undefined) ?? [];
      const authors = authorField.map(a =>
        a.literal ?? (a.given && a.family ? `${a.given} ${a.family}` : a.family ?? a.given ?? '')
      ).filter(Boolean);

      const issued = item['issued'] as { 'date-parts'?: number[][] } | undefined;
      const year = issued?.['date-parts']?.[0]?.[0]?.toString() ?? '';

      return {
        id:        String(item['id'] ?? ''),
        type:      String(item['type'] ?? 'article'),
        title:     String(item['title'] ?? ''),
        authors,
        year,
        journal:   String(item['container-title'] ?? ''),
        publisher: String(item['publisher'] ?? ''),
        doi:       String(item['DOI'] ?? ''),
        url:       String(item['URL'] ?? ''),
        volume:    String(item['volume'] ?? ''),
        number:    String(item['issue'] ?? ''),
        pages:     String(item['page'] ?? ''),
        abstract:  String(item['abstract'] ?? ''),
        keywords:  [],
        raw:       {},
      } satisfies Reference;
    });
}

/** Auto-detect and parse content as BibTeX or CSL-JSON. */
export function parseReferences(content: string): Reference[] {
  const trimmed = content.trim();
  if (trimmed.startsWith('[') || trimmed.startsWith('{')) {
    // Could be CSL-JSON
    const refs = parseCslJson(trimmed);
    if (refs.length > 0) return refs;
  }
  // Fall back to BibTeX
  return parseBibTeX(trimmed);
}

/** Format a Reference as an inline citation string. */
export function formatInlineCitation(ref: Reference, style: 'inline' | 'author_year' | 'footnote' = 'inline', index = 1): string {
  if (style === 'author_year') {
    const lastName = ref.authors[0]?.split(' ').pop() ?? ref.id;
    const year = ref.year || '?';
    const suffix = ref.authors.length > 2 ? ' et al.' : ref.authors.length === 2 ? ` & ${ref.authors[1].split(' ').pop()}` : '';
    return `(${lastName}${suffix}, ${year})`;
  }
  if (style === 'footnote') {
    const a = ref.authors[0] ?? ref.id;
    return `${a}, "${ref.title}", ${ref.year}`;
  }
  return `[${index}]`;
}

/** Format a Reference as a full bibliography entry (APA-like). */
export function formatBibliographyEntry(ref: Reference): string {
  const authors = ref.authors.length > 0
    ? (ref.authors.length > 3
      ? ref.authors.slice(0, 3).join(', ') + ' et al.'
      : ref.authors.join(', '))
    : ref.id;
  const year  = ref.year ? ` (${ref.year}).` : '.';
  const title = ref.title ? ` ${ref.title}.` : '';
  const venue = ref.journal || ref.booktitle || ref.publisher || '';
  const venueStr = venue ? ` *${venue}*.` : '';
  const doi = ref.doi ? ` https://doi.org/${ref.doi}` : (ref.url ? ` ${ref.url}` : '');
  return `${authors}${year}${title}${venueStr}${doi}`;
}
