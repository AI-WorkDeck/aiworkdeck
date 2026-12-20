// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
(function (root, factory) {
  const api = factory();
  if (typeof module === 'object' && module.exports) module.exports = api;
  else root.AWD_TR_AUDIT = api;
})(typeof self !== 'undefined' ? self : this, function () {
  'use strict';
  const fields = ['id', 'projectId', 'tableId', 'fileId', 'columnId', 'eventType', 'actorType', 'actorUserId', 'actorName', 'modelName', 'createdAt', 'sourceVersion', 'batchId', 'oldValue', 'newValue', 'detail', 'archivedAt', 'archivedBy'];
  const value = v => v == null ? '' : typeof v === 'object' ? JSON.stringify(v) : String(v);
  const csvCell = v => { let s = value(v); if (/^\s*[=+@-]/.test(s)) s = "'" + s; return '"' + s.replace(/"/g, '""') + '"'; };
  async function load(bridge, tableId) {
    const events = []; const seen = new Set(); let after;
    do {
      const page = await bridge.listAudit(tableId, undefined, undefined, 500, after);
      events.push(...(page.events || []));
      after = page.next;
      if (after && seen.has(after)) throw Object.assign(new Error(), { code: 'invalid_params' });
      if (after) seen.add(after);
    } while (after);
    return events;
  }
  function rows(events) {
    // Excel cells have a 32,767-character limit. Continued rows preserve all text and repeat the event ID.
    const out = [fields];
    events.forEach(event => {
      const values = fields.map(field => value(event[field]));
      // Unicode mode keeps surrogate pairs together; at most 32,000 UTF-16 units per part.
      const chunks = values.map(v => v.match(/[\s\S]{1,16000}/gu) || ['']);
      const parts = Math.max(1, ...chunks.map(v => v.length));
      for (let p = 0; p < parts; p++) out.push(chunks.map((v, i) => i === 0 ? values[i] : (v[p] || '')));
    });
    return out;
  }
  const csv = events => [fields, ...events.map(e => fields.map(f => e[f]))].map(row => row.map(csvCell).join(',')).join('\r\n');
  return { fields, load, rows, csv };
});
