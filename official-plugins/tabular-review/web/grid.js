// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 行虚拟化的表格（支持 2,500+ 行 × 50 列 60fps 丝滑滚动）：
// 固定行高，只挂可视区 ±overscan 行，上下各一个占位行撑出总高度；
// 增量滚动复用仍留在可视区内的 <tr> DOM 节点（仅拆离滑出行、插入新进场行），
// 单行更新按 rowIndex O(1) 原地替换，不重建整表。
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
    const rowIndex = new Map(); // fileId → index（O(1) 查找）
    let win = { start: -1, end: -1 };
    const mounted = new Map(); // fileId → tr
    let topSpacer = null;
    let botSpacer = null;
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
    function makeSpacer(h) {
      const tr = doc.createElement('tr');
      tr.className = 'spacer';
      tr.setAttribute('aria-hidden', 'true');
      const td = doc.createElement('td');
      td.colSpan = opts.colSpan();
      td.style.height = h + 'px';
      tr.appendChild(td);
      return tr;
    }
    function setSpacerHeight(tr, h) {
      if (!tr || !tr.firstChild) return;
      tr.firstChild.colSpan = opts.colSpan();
      tr.firstChild.style.height = h + 'px';
    }
    function buildRow(i) {
      const tr = opts.renderRow(rows[i], i);
      tr.dataset.row = rows[i].fileId;
      mounted.set(rows[i].fileId, tr);
      return tr;
    }
    function renderWindow(force) {
      const w = computeWindow();
      if (!force && w.start === win.start && w.end === win.end) return;
      // 增量滚动：新旧窗口有重叠且未强制重建时，保留重叠区的 <tr> DOM，仅删滑出行、补新进场行
      const overlap = !force && topSpacer && botSpacer && win.start >= 0 && win.end > win.start
        && w.start < win.end && w.end > win.start;
      if (overlap) {
        for (let i = win.start; i < Math.min(win.end, w.start); i++) {
          const id = rows[i] && rows[i].fileId;
          const el = id != null ? mounted.get(id) : null;
          if (el) { el.remove(); mounted.delete(id); }
        }
        for (let i = Math.max(win.start, w.end); i < win.end; i++) {
          const id = rows[i] && rows[i].fileId;
          const el = id != null ? mounted.get(id) : null;
          if (el) { el.remove(); mounted.delete(id); }
        }
        if (w.start < win.start) {
          const frag = doc.createDocumentFragment();
          for (let i = w.start; i < Math.min(win.start, w.end); i++) frag.appendChild(buildRow(i));
          tbody.insertBefore(frag, topSpacer.nextSibling);
        }
        if (w.end > win.end) {
          const frag = doc.createDocumentFragment();
          for (let i = Math.max(win.end, w.start); i < w.end; i++) frag.appendChild(buildRow(i));
          tbody.insertBefore(frag, botSpacer);
        }
        setSpacerHeight(topSpacer, w.start * RH);
        setSpacerHeight(botSpacer, Math.max(0, rows.length - w.end) * RH);
        win = w;
        return;
      }
      win = w;
      mounted.clear();
      const frag = doc.createDocumentFragment();
      topSpacer = makeSpacer(w.start * RH);
      botSpacer = makeSpacer(Math.max(0, rows.length - w.end) * RH);
      frag.appendChild(topSpacer);
      for (let i = w.start; i < w.end; i++) frag.appendChild(buildRow(i));
      frag.appendChild(botSpacer);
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
    }, { passive: true });

    return {
      table, thead, tbody,
      setRows(next) {
        rows = next;
        rowIndex.clear();
        for (let i = 0; i < rows.length; i++) rowIndex.set(rows[i].fileId, i);
        renderAll();
      },
      rows: () => rows,
      refresh() { renderAll(); },
      refreshBody() { renderWindow(true); },
      refreshHead() { thead.textContent = ''; opts.renderHead(thead); colgroup.textContent = ''; opts.renderColgroup(colgroup); },
      /** 只换掉挂着的这几行（O(1) 定位）；不在可视区的行下次滚到时自然是新的 */
      patchRows(fileIds) {
        fileIds.forEach((id) => {
          const old = mounted.get(id);
          if (!old) return;
          const i = rowIndex.get(id);
          if (i == null || i < 0 || i >= rows.length) return;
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
