// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

import {
  parseReferences,
  formatInlineCitation,
  formatBibliographyEntry,
  Reference,
} from './bibtex-parser.js';

// ── Host bridge interface (injected by AI WorkDeck into the iframe) ───────────
interface HostBridge {
  /** Current UI theme */
  getTheme(): 'light' | 'dark';
  /** Localised string from l10n/ tokens */
  translate(key: string, vars?: Record<string, string | number>): string;
  /** Insert text at the cursor position in the active document */
  insertText(text: string): Promise<void>;
  /** Read the current selection from the active document (for context) */
  getSelection?(): Promise<string>;
  /** Notify the host that the panel is ready */
  ready(): void;
}

declare const bridge: HostBridge;

// ── State ─────────────────────────────────────────────────────────────────────
let refs: Reference[] = [];
let filteredRefs: Reference[] = [];
let selectedId: string | null = null;
let citationStyle: 'inline' | 'author_year' | 'footnote' = 'inline';

// ── DOM helpers ───────────────────────────────────────────────────────────────
function el<T extends HTMLElement>(id: string): T {
  return document.getElementById(id) as T;
}

function t(key: string, vars?: Record<string, string | number>): string {
  try {
    return bridge.translate(key, vars);
  } catch {
    // Fallback: return the key if bridge is unavailable (e.g. unit tests)
    return key;
  }
}

// ── Render reference list ─────────────────────────────────────────────────────
function renderList(): void {
  const list = el<HTMLUListElement>('ref-list');
  list.innerHTML = '';

  if (filteredRefs.length === 0) {
    const li = document.createElement('li');
    li.className = 'empty-state';
    li.textContent = refs.length === 0
      ? t('action.load_file_hint')
      : t('label.no_results');
    list.appendChild(li);
    return;
  }

  filteredRefs.forEach((ref, idx) => {
    const li = document.createElement('li');
    li.className = 'ref-item' + (ref.id === selectedId ? ' selected' : '');
    li.dataset['refId'] = ref.id;
    li.dataset['idx'] = String(idx + 1);

    const titleEl = document.createElement('div');
    titleEl.className = 'ref-title';
    titleEl.textContent = ref.title || ref.id;

    const metaEl = document.createElement('div');
    metaEl.className = 'ref-meta';
    const parts: string[] = [];
    if (ref.authors.length) parts.push(ref.authors[0] + (ref.authors.length > 1 ? ' et al.' : ''));
    if (ref.year) parts.push(ref.year);
    if (ref.journal || ref.booktitle) parts.push(ref.journal || ref.booktitle || '');
    metaEl.textContent = parts.join(' · ');

    li.appendChild(titleEl);
    li.appendChild(metaEl);
    li.addEventListener('click', () => selectRef(ref.id));
    li.addEventListener('dblclick', () => { selectRef(ref.id); insertCitation(); });
    list.appendChild(li);
  });
}

function selectRef(id: string): void {
  selectedId = id;
  renderList();
  updatePreview();
  el('btn-insert').removeAttribute('disabled');
  el('btn-bib').removeAttribute('disabled');
}

function updatePreview(): void {
  const preview = el<HTMLDivElement>('preview');
  if (!selectedId) {
    preview.textContent = '';
    return;
  }
  const ref = refs.find(r => r.id === selectedId);
  if (!ref) return;
  const idx = filteredRefs.findIndex(r => r.id === selectedId) + 1;
  const inline = formatInlineCitation(ref, citationStyle, idx);
  const bib    = formatBibliographyEntry(ref);
  preview.innerHTML =
    `<strong>${t('action.insert_citation')}:</strong> <code>${escapeHtml(inline)}</code><br>` +
    `<strong>${t('action.insert_bibliography')}:</strong> ${escapeHtml(bib)}`;
}

function escapeHtml(s: string): string {
  return s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
}

// ── Insert citation ───────────────────────────────────────────────────────────
async function insertCitation(): Promise<void> {
  if (!selectedId) {
    setStatus(t('error.no_selection'), 'error');
    return;
  }
  const ref = refs.find(r => r.id === selectedId);
  if (!ref) return;
  const idx = filteredRefs.findIndex(r => r.id === selectedId) + 1;
  const citation = formatInlineCitation(ref, citationStyle, idx);
  setStatus(t('status.inserting'), 'info');
  try {
    await bridge.insertText(citation);
    setStatus(t('status.ready'), 'ok');
  } catch (err) {
    setStatus(t('error.insert_failed'), 'error');
    console.error('[zotero-bibtex] insertText failed', err);
  }
}

async function insertBibliography(): Promise<void> {
  if (!selectedId) {
    setStatus(t('error.no_selection'), 'error');
    return;
  }
  const ref = refs.find(r => r.id === selectedId);
  if (!ref) return;
  const entry = formatBibliographyEntry(ref);
  setStatus(t('status.inserting'), 'info');
  try {
    await bridge.insertText(entry);
    setStatus(t('status.ready'), 'ok');
  } catch (err) {
    setStatus(t('error.insert_failed'), 'error');
  }
}

// ── Load references ───────────────────────────────────────────────────────────
function loadContent(content: string): void {
  if (!content.trim()) {
    setStatus(t('error.empty_file'), 'error');
    return;
  }
  setStatus(t('status.loading'), 'info');
  try {
    refs = parseReferences(content);
    if (refs.length === 0) {
      setStatus(t('error.parse_failed'), 'error');
      return;
    }
    filteredRefs = [...refs];
    selectedId = null;
    el('btn-insert').setAttribute('disabled', '');
    el('btn-bib').setAttribute('disabled', '');
    el<HTMLDivElement>('preview').textContent = '';
    el<HTMLInputElement>('search').value = '';
    renderList();
    el('ref-count').textContent = t('label.references_loaded', { count: refs.length });
    setStatus(t('status.ready'), 'ok');
  } catch (err) {
    setStatus(t('error.parse_failed'), 'error');
    console.error('[zotero-bibtex] parse error', err);
  }
}

// ── Search / filter ───────────────────────────────────────────────────────────
function filterRefs(query: string): void {
  if (!query.trim()) {
    filteredRefs = [...refs];
  } else {
    const q = query.toLowerCase();
    filteredRefs = refs.filter(r =>
      r.title.toLowerCase().includes(q) ||
      r.authors.some(a => a.toLowerCase().includes(q)) ||
      r.year.includes(q) ||
      (r.journal || '').toLowerCase().includes(q) ||
      (r.booktitle || '').toLowerCase().includes(q) ||
      (r.keywords || []).some(k => k.toLowerCase().includes(q)) ||
      r.id.toLowerCase().includes(q)
    );
  }
  renderList();
}

// ── Status bar ────────────────────────────────────────────────────────────────
function setStatus(msg: string, level: 'ok' | 'info' | 'error' = 'info'): void {
  const bar = el<HTMLDivElement>('status');
  bar.textContent = msg;
  bar.className = `status status-${level}`;
}

// ── Theme ─────────────────────────────────────────────────────────────────────
function applyTheme(): void {
  try {
    document.documentElement.dataset['theme'] = bridge.getTheme();
  } catch {
    document.documentElement.dataset['theme'] = 'light';
  }
}

// ── Init ──────────────────────────────────────────────────────────────────────
document.addEventListener('DOMContentLoaded', () => {
  applyTheme();

  // File input
  el<HTMLInputElement>('file-input').addEventListener('change', (e) => {
    const file = (e.target as HTMLInputElement).files?.[0];
    if (!file) return;
    const reader = new FileReader();
    reader.onload = (ev) => loadContent((ev.target?.result as string) || '');
    reader.readAsText(file, 'utf-8');
  });

  // Paste area
  el('paste-area').addEventListener('input', (e) => {
    const content = (e.target as HTMLTextAreaElement).value;
    if (content.trim()) loadContent(content);
  });

  // Search
  el<HTMLInputElement>('search').addEventListener('input', (e) => {
    filterRefs((e.target as HTMLInputElement).value);
  });

  // Citation style selector
  el<HTMLSelectElement>('style-select').addEventListener('change', (e) => {
    citationStyle = (e.target as HTMLSelectElement).value as typeof citationStyle;
    updatePreview();
  });

  // Insert buttons
  el('btn-insert').addEventListener('click', () => insertCitation());
  el('btn-bib').addEventListener('click', () => insertBibliography());

  // Clear button
  el('btn-clear').addEventListener('click', () => {
    refs = [];
    filteredRefs = [];
    selectedId = null;
    el('ref-count').textContent = '';
    el<HTMLInputElement>('search').value = '';
    el<HTMLTextAreaElement>('paste-area').value = '';
    el<HTMLInputElement>('file-input').value = '';
    el<HTMLDivElement>('preview').textContent = '';
    el('btn-insert').setAttribute('disabled', '');
    el('btn-bib').setAttribute('disabled', '');
    renderList();
    setStatus(t('status.ready'), 'ok');
  });

  // Listen for theme changes from host
  window.addEventListener('message', (ev) => {
    if (ev.data?.type === 'themeChange') {
      document.documentElement.dataset['theme'] = ev.data.theme;
    }
  });

  renderList();
  setStatus(t('status.ready'), 'ok');

  try { bridge.ready(); } catch { /* standalone dev mode */ }
});
