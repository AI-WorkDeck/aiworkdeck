// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 行虚拟化的表格：固定行高，只挂可视区 ±overscan 行，上下各一个占位行撑出总高度。
// 300 行 × 20 列时挂上的格子不超过约 60 行 × 21 列；滚动在 requestAnimationFrame 里换行，
// 单行更新按 fileId 原地替换，不重建整表。
(function (root, factory) {
  const api = factory();
  if (typeof module === 'object' && module.exports) module.exports = api;
  else root.AWD_TR_GRID = api;
})(typeof self !== 'undefined' ? self : this, function () {
  'use strict';

  /**
   * opts: { wrap (滚动容器), rowHeight, overscan, renderHead(thead), renderColgroup(colgroup),
   *         renderRow(row, index) → <tr>, renderEmpty() → node|null, colSpan() → number }
   */
  function createGrid(opts) {
    const RH = opts.rowHeight || 72;
    const OVER = opts.overscan == null ? 10 : opts.overscan;
    const wrap = opts.wrap;
    const doc = wrap.ownerDocument;
    const table = doc.createElement('table');
    table.className = 'g';
    const colgroup = doc.createElement('colgroup');
    const thead = doc.createElement('thead');
    const tbody = doc.createElement('tbody');
    table.append(colgroup, thead, tbody);
    const empty = doc.createElement('div');
    wrap.append(table, empty);

    let rows = [];
    let win = { start: -1, end: -1 };
    const mounted = new Map(); // fileId → tr
    let raf = 0;
    const schedule = (fn) => (typeof requestAnimationFrame === 'function' ? requestAnimationFrame(fn) : setTimeout(fn, 0));

    function viewHeight() { return wrap.clientHeight || 900; }
    function computeWindow() {
      const top = wrap.scrollTop || 0;
      const head = 37;
      const first = Math.max(0, Math.floor(Math.max(0, top - head) / RH) - OVER);
      const count = Math.ceil(viewHeight() / RH) + OVER * 2 + 1;
      return { start: first, end: Math.min(rows.length, first + count) };
    }
    function spacer(h) {
      const tr = doc.createElement('tr');
      tr.className = 'spacer';
      tr.setAttribute('aria-hidden', 'true');
      const td = doc.createElement('td');
      td.colSpan = opts.colSpan();
      td.style.height = h + 'px';
      tr.appendChild(td);
      return tr;
    }
    function renderWindow(force) {
      const w = computeWindow();
      if (!force && w.start === win.start && w.end === win.end) return;
      win = w;
      mounted.clear();
      const frag = doc.createDocumentFragment();
      frag.appendChild(spacer(w.start * RH));
      for (let i = w.start; i < w.end; i++) {
        const tr = opts.renderRow(rows[i], i);
        tr.dataset.row = rows[i].fileId;
        mounted.set(rows[i].fileId, tr);
        frag.appendChild(tr);
      }
      frag.appendChild(spacer(Math.max(0, rows.length - w.end) * RH));
      tbody.textContent = '';
      tbody.appendChild(frag);
    }
    function renderAll() {
      colgroup.textContent = '';
      opts.renderColgroup(colgroup);
      thead.textContent = '';
      opts.renderHead(thead);
      empty.textContent = '';
      const e = !rows.length && opts.renderEmpty ? opts.renderEmpty() : null;
      empty.hidden = !e;
      if (e) empty.appendChild(e);
      renderWindow(true);
    }

    wrap.addEventListener('scroll', () => {
      if (raf) return;
      raf = schedule(() => { raf = 0; renderWindow(false); });
    });

    return {
      table, thead, tbody,
      setRows(next) { rows = next; renderAll(); },
      rows: () => rows,
      refresh() { renderAll(); },
      refreshBody() { renderWindow(true); },
      refreshHead() { thead.textContent = ''; opts.renderHead(thead); colgroup.textContent = ''; opts.renderColgroup(colgroup); },
      /** 只换掉挂着的这几行；不在可视区的行下次滚到时自然是新的 */
      patchRows(fileIds) {
        fileIds.forEach((id) => {
          const old = mounted.get(id);
          if (!old) return;
          const i = rows.findIndex((r) => r.fileId === id);
          if (i < 0) return;
          const tr = opts.renderRow(rows[i], i);
          tr.dataset.row = id;
          old.replaceWith(tr);
          mounted.set(id, tr);
        });
      },
      rowEl: (id) => mounted.get(id) || null,
      /** 让第 index 行完整露出（扣掉表头） */
      ensureRowVisible(index) {
        const head = 37;
        const top = head + index * RH;
        const view = viewHeight();
        if (top - head < wrap.scrollTop) wrap.scrollTop = top - head;
        else if (top + RH > wrap.scrollTop + view) wrap.scrollTop = top + RH - view;
        renderWindow(false);
      },
      scrollToRow(index, fraction) {
        wrap.scrollTop = Math.max(0, index * RH - viewHeight() * (fraction || 0));
        renderWindow(false);
      },
      mountedCount: () => mounted.size,
      rowHeight: RH
    };
  }

  return { createGrid };
});
