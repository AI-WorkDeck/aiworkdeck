// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Deterministic, zero-AI parser & exporter for open-standard SKILL.md and mike-skills table-columns.yaml playbooks.
(function (root, factory) {
  const api = factory();
  if (typeof module === 'object' && module.exports) module.exports = api;
  else root.AWD_TR_SKILL_MD = api;
})(typeof self !== 'undefined' ? self : this, function () {
  'use strict';

  const MAX_BYTES = 200 * 1024;
  const MAX_COLS = 50;

  function unquote(val) {
    const s = String(val || '').trim();
    if ((s.startsWith('"') && s.endsWith('"')) || (s.startsWith("'") && s.endsWith("'"))) {
      return s.slice(1, -1).replace(/\\"/g, '"').replace(/\\n/g, '\n');
    }
    return s;
  }

  function mapFormat(fmt) {
    const f = String(fmt || 'text').trim().toLowerCase();
    if (f === 'yes_no' || f === 'yesno' || f === 'boolean' || f === 'bool') return 'yesno';
    if (f === 'date' || f === 'datetime') return 'date';
    if (f === 'monetary_amount' || f === 'currency' || f === 'amount' || f === 'percentage' || f === 'number') return 'amount';
    if (f === 'quote' || f === 'citation' || f === 'excerpt') return 'quote';
    return 'text';
  }

  function toMikeFormat(type) {
    if (type === 'yesno') return 'yes_no';
    if (type === 'date') return 'date';
    if (type === 'amount') return 'monetary_amount';
    return 'text';
  }

  function extractFrontmatter(text) {
    const norm = String(text || '').replace(/^\uFEFF/, '').replace(/\r\n/g, '\n');
    const m = norm.match(/^---\s*\n([\s\S]*?)\n(?:---|\.\.\.)\s*(?:\n|$)/);
    if (!m) return { frontmatter: '', body: norm, hasFrontmatter: false };
    return {
      frontmatter: m[1],
      body: norm.slice(m[0].length),
      hasFrontmatter: true
    };
  }

  function extractSourceName(frontmatter, fallbackName) {
    if (frontmatter) {
      const displayMatch = frontmatter.match(/(?:aiworkdeck-display-name|mike-display-name|display_name)\s*:\s*(.+)/);
      const nameMatch = frontmatter.match(/(?:^|\n)\s*name\s*:\s*(.+)/);
      const picked = displayMatch || nameMatch;
      if (picked) {
        const cleaned = unquote(picked[1]);
        if (cleaned) return cleaned;
      }
    }
    return String(fallbackName || 'table-columns.yaml');
  }

  /**
   * Classify a local file before deciding whether to parse deterministically or use DRL AI extraction:
   * - 'columns': table-columns.yaml/.yml or SKILL.md with inline columns/tabular_columns
   * - 'tabular-skill-md': upstream mike-skills / Agent Skills tabular SKILL.md whose columns live in a sibling table-columns.yaml
   * - 'none': ordinary document/checklist (may fall back to DRL AI parser)
   */
  function classifyPlaybookFile(text, fileName) {
    const baseName = String(fileName || '').replace(/\\/g, '/').split('/').pop().toLowerCase();
    const ext = baseName.includes('.') ? baseName.split('.').pop() : '';
    if (ext === 'yaml' || ext === 'yml') {
      return { kind: 'columns', sourceName: String(fileName || 'table-columns.yaml') };
    }
    const { frontmatter, body, hasFrontmatter } = extractFrontmatter(text);
    const sourceName = extractSourceName(frontmatter, fileName);
    if (hasFrontmatter) {
      if (/(?:^|\n)\s*(?:tabular_columns|columns)\s*:/.test(frontmatter)) {
        return { kind: 'columns', sourceName };
      }
      const isTabularType = /(?:^|\n)\s*(?:mike-type|kind)\s*:\s*["']?tabular["']?\s*(?:#.*)?$/im.test(frontmatter);
      const refsTableCols = /\btable-columns\.ya?ml\b/i.test(frontmatter) || /\btable-columns\.ya?ml\b/i.test(body);
      if (isTabularType || (refsTableCols && (baseName === 'skill.md' || /(?:^|\n)\s*name\s*:/.test(frontmatter)))) {
        return { kind: 'tabular-skill-md', sourceName };
      }
    }
    const norm = String(text || '').replace(/^\uFEFF/, '').replace(/\r\n/g, '\n').trim();
    if (/(?:^|\n)columns\s*:\s*\n\s*-\s+/.test(norm)) {
      return { kind: 'columns', sourceName };
    }
    return { kind: 'none', sourceName };
  }

  function looksLikeStructuredPlaybook(text, fileName) {
    return classifyPlaybookFile(text, fileName).kind === 'columns';
  }

  /**
   * Parse mike-skills table-columns.yaml (or YAML block with `columns:` / `tabular_columns:`).
   * Pure JS, zero eval, zero code execution.
   */
  function parseColumnsYaml(yamlText) {
    const norm = String(yamlText || '').replace(/^\uFEFF/, '').replace(/\r\n/g, '\n');
    if (norm.length > MAX_BYTES) {
      throw new Error('Playbook exceeds 200 KB size limit');
    }
    const lines = norm.split('\n');
    let inColumns = false;
    let columnsIndent = -1;
    let current = null;
    const rawCols = [];

    function flushCurrent() {
      if (current && (current.name || current.title) && current.prompt) {
        rawCols.push(current);
      }
      current = null;
    }

    for (let i = 0; i < lines.length; i++) {
      const line = lines[i];
      if (!line.trim() || /^\s*#/.test(line)) continue;
      const indent = line.match(/^(\s*)/)[1].length;
      const trimmed = line.trim();

      if (!inColumns) {
        if (/^(?:columns|tabular_columns)\s*:\s*$/.test(trimmed)) {
          inColumns = true;
          columnsIndent = indent;
        }
        continue;
      }

      if (indent <= columnsIndent && !trimmed.startsWith('-')) {
        break;
      }

      // New column item: "  - index: 0" or "  - name: ..."
      const itemMatch = line.match(/^(\s*)-\s+(.*)$/);
      if (itemMatch && (!current || itemMatch[1].length <= current._itemIndent)) {
        flushCurrent();
        current = { _itemIndent: itemMatch[1].length, tags: [] };
        const rest = itemMatch[2].trim();
        if (rest) {
          const kv = rest.match(/^([A-Za-z0-9_-]+)\s*:\s*(.*)$/);
          if (kv) {
            i = assignField(current, kv[1], kv[2], lines, i, itemMatch[1].length + 2);
          }
        }
        continue;
      }

      if (!current) continue;

      const kv = trimmed.match(/^([A-Za-z0-9_-]+)\s*:\s*(.*)$/);
      if (kv) {
        i = assignField(current, kv[1], kv[2], lines, i, indent);
      }
    }
    flushCurrent();

    return rawCols
      .slice(0, MAX_COLS)
      .map((c, idx) => {
        const title = String(c.name || c.title || '').trim().slice(0, 200);
        const sourceFormat = String(c.format || c.type || 'text').trim().toLowerCase();
        const type = mapFormat(sourceFormat);
        let prompt = String(c.prompt || '').trim();
        const guidanceParts = [];
        if (c.guidance) guidanceParts.push(String(c.guidance).trim());
        if (prompt.length > 500) {
          guidanceParts.push(prompt.slice(500).trim());
          prompt = prompt.slice(0, 500).trim();
        }
        if (sourceFormat === 'tag' && Array.isArray(c.tags) && c.tags.length) {
          guidanceParts.push('Allowed tags: ' + c.tags.join(' | '));
        } else if (sourceFormat === 'bulleted_list') {
          guidanceParts.push('Format as a concise bulleted list.');
        } else if (sourceFormat === 'percentage') {
          guidanceParts.push('Extract exact percentage value.');
        }
        return {
          index: Number.isFinite(Number(c.index)) ? Number(c.index) : idx,
          title,
          prompt,
          type,
          sourceFormat,
          choices: Array.isArray(c.tags) ? c.tags.slice() : [],
          guidance: guidanceParts.join('\n').slice(0, 1000)
        };
      })
      .sort((a, b) => a.index - b.index);
  }

  function assignField(obj, key, rawVal, lines, lineIdx, keyIndent) {
    const val = String(rawVal || '').trim();
    if (key === 'tags' || key === 'choices') {
      if (val.startsWith('[') && val.endsWith(']')) {
        obj.tags = val.slice(1, -1).split(',').map(unquote).filter(Boolean);
        return lineIdx;
      }
      const tags = [];
      let j = lineIdx + 1;
      while (j < lines.length) {
        const l = lines[j];
        if (!l.trim()) { j++; continue; }
        const ind = l.match(/^(\s*)/)[1].length;
        const t = l.trim();
        if (ind <= keyIndent && !t.startsWith('-')) break;
        const m = t.match(/^-\s+(.+)$/);
        if (!m) break;
        tags.push(unquote(m[1]));
        j++;
      }
      obj.tags = tags;
      return j - 1;
    }

    if (val === '>' || val === '>-' || val === '|' || val === '|-') {
      const folded = val.startsWith('>');
      const block = [];
      let j = lineIdx + 1;
      let blockIndent = -1;
      while (j < lines.length) {
        const l = lines[j];
        if (!l.trim()) {
          block.push('');
          j++;
          continue;
        }
        const ind = l.match(/^(\s*)/)[1].length;
        if (ind <= keyIndent) break;
        if (blockIndent < 0) blockIndent = ind;
        block.push(l.slice(Math.min(ind, blockIndent)));
        j++;
      }
      const joined = folded
        ? block.map((s) => s.trim()).join(' ').replace(/\s+/g, ' ').trim()
        : block.join('\n').trim();
      obj[key] = joined;
      return j - 1;
    }

    obj[key] = unquote(val);
    return lineIdx;
  }

  function parsePlaybook(text, fileName) {
    const { frontmatter, hasFrontmatter } = extractFrontmatter(text);
    const norm = String(text || '').replace(/^\uFEFF/, '').replace(/\r\n/g, '\n');
    const yamlSource = hasFrontmatter ? frontmatter : norm;
    const sourceName = extractSourceName(frontmatter, fileName);
    const columns = parseColumnsYaml(yamlSource);
    return { sourceName, columns };
  }

  /**
   * Deterministically parse one or more dropped/selected playbook files (e.g. SKILL.md + table-columns.yaml).
   * Returns:
   * - { status: 'parsed', sourceName, columns }
   * - { status: 'needs-table-columns', sourceName }  (upstream tabular SKILL.md uploaded without table-columns.yaml; MUST NOT call AI)
   * - { status: 'not-playbook' }                     (ordinary checklist; safe to pass to DRL parser)
   */
  function parsePlaybookFiles(entries) {
    const list = Array.isArray(entries) ? entries.filter(Boolean) : [];
    if (!list.length) return { status: 'not-playbook' };

    let columnsEntry = null;
    let skillMetaEntry = null;

    for (const item of list) {
      const cls = classifyPlaybookFile(item.text, item.name);
      if (cls.kind === 'columns' && !columnsEntry) {
        columnsEntry = { item, cls };
      } else if (cls.kind === 'tabular-skill-md' && !skillMetaEntry) {
        skillMetaEntry = { item, cls };
      }
    }

    if (columnsEntry) {
      const parsed = parsePlaybook(columnsEntry.item.text, columnsEntry.item.name);
      const sourceName = (skillMetaEntry && skillMetaEntry.cls.sourceName) || parsed.sourceName;
      return { status: 'parsed', sourceName, columns: parsed.columns };
    }
    if (skillMetaEntry) {
      return { status: 'needs-table-columns', sourceName: skillMetaEntry.cls.sourceName };
    }
    return { status: 'not-playbook' };
  }

  function yamlQuote(str) {
    return JSON.stringify(String(str == null ? '' : str));
  }

  function exportTableColumnsYaml(cols) {
    const lines = ['columns:'];
    (cols || []).forEach((c, idx) => {
      lines.push('  - index: ' + idx);
      lines.push('    name: ' + yamlQuote(c.title || ''));
      lines.push('    format: ' + yamlQuote(toMikeFormat(c.type)));
      lines.push('    prompt: ' + yamlQuote(c.prompt || ''));
      if (c.guidance) lines.push('    guidance: ' + yamlQuote(c.guidance));
    });
    return lines.join('\n') + '\n';
  }

  return {
    classifyPlaybookFile,
    looksLikeStructuredPlaybook,
    parseColumnsYaml,
    parsePlaybook,
    parsePlaybookFiles,
    exportTableColumnsYaml,
    mapFormat
  };
});
