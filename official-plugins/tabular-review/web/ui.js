// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// DOM 小工具：只用 createElement + textContent 拼界面，数据永远不进 innerHTML。图标是 16px 线性 SVG。
(function (root) {
  'use strict';
  const SVG = 'http://www.w3.org/2000/svg';

  /** h('button', { class, text, title, data: {...}, on: {click}, attrs: {...} }, children...) */
  function h(tag, opts, ...children) {
    const el = document.createElement(tag);
    const o = opts || {};
    if (o.class) el.className = o.class;
    if (o.text != null) el.textContent = String(o.text);
    if (o.title != null) el.title = String(o.title);
    if (o.data) Object.keys(o.data).forEach((k) => { if (o.data[k] != null) el.dataset[k] = String(o.data[k]); });
    if (o.attrs) Object.keys(o.attrs).forEach((k) => {
      const v = o.attrs[k];
      if (v == null || v === false) return;
      el.setAttribute(k, v === true ? '' : String(v));
    });
    if (o.style) Object.keys(o.style).forEach((k) => { el.style.setProperty(k, o.style[k]); });
    if (o.on) Object.keys(o.on).forEach((k) => el.addEventListener(k, o.on[k]));
    if (o.value != null) el.value = String(o.value);
    if (o.disabled) el.disabled = true;
    append(el, children);
    return el;
  }
  function append(el, children) {
    children.forEach((c) => {
      if (c == null || c === false) return;
      if (Array.isArray(c)) append(el, c);
      else if (typeof c === 'string' || typeof c === 'number') el.appendChild(document.createTextNode(String(c)));
      else el.appendChild(c);
    });
    return el;
  }

  const P = (d) => ['path', { d }];
  const ICONS = {
    chev: [P('M4 6l4 4 4-4')], x: [P('M4 4l8 8M12 4l-8 8')], up: [P('M4 10l4-4 4 4')], down: [P('M4 6l4 4 4-4')],
    check: [P('M3.5 8.5l3 3 6-7')], pen: [P('M10.5 3.5l2 2L6 12H4v-2z')],
    dots: [['circle', { cx: 4, cy: 8, r: 0.9 }], ['circle', { cx: 8, cy: 8, r: 0.9 }], ['circle', { cx: 12, cy: 8, r: 0.9 }]],
    search: [['circle', { cx: 7, cy: 7, r: 4.2 }], P('M10.2 10.2L13.5 13.5')],
    arrUp: [P('M8 13V3M4 7l4-4 4 4')], arrDown: [P('M8 3v10M4 9l4 4 4-4')],
    file: [P('M4 2h5l3 3v9H4z'), P('M9 2v3h3')],
    list: [P('M5 4h8M5 8h8M5 12h8'), ['circle', { cx: 2.5, cy: 4, r: 0.6 }], ['circle', { cx: 2.5, cy: 8, r: 0.6 }], ['circle', { cx: 2.5, cy: 12, r: 0.6 }]],
    dl: [P('M8 2v8M4.5 6.5L8 10l3.5-3.5M3 13h10')], play: [P('M5 3.5v9l7-4.5z')], stop: [['rect', { x: 4.5, y: 4.5, width: 7, height: 7, rx: 1 }]],
    redo: [P('M12.5 5.5A5 5 0 1 0 13 9'), P('M13 2.5v3h-3')], folder: [P('M2 4h4l1.5 1.5H14V13H2z')],
    filter: [P('M2.5 3.5h11l-4.2 5v4l-2.6 1.2V8.5z')],
    sync: [P('M13 5.5A5 5 0 0 0 4.2 4.5M3 2.5v3h3'), P('M3 10.5A5 5 0 0 0 11.8 11.5M13 13.5v-3h-3')],
    upload: [P('M8 10V2.5M4.5 6L8 2.5 11.5 6M3 13h10')],
    layers: [P('M8 2.5L2 5.5 8 8.5 14 5.5z'), P('M2 8.5L8 11.5 14 8.5'), P('M2 11.5L8 14.5 14 11.5')],
    ask: [P('M3 3.5h10v7H7.2L4.2 13v-2.5H3z')],
    flag: [P('M3.5 2.5v11'), P('M3.5 3.5h8.5l-1.8 2.8 1.8 2.7H3.5')],
    undo: [P('M3.5 6.5h6a3.5 3.5 0 1 1 0 7H7'), P('M6 4L3.5 6.5 6 9')],
    lock: [['rect', { x: 3.5, y: 7, width: 9, height: 6.5, rx: 1.2 }], P('M5.5 7V5.2a2.5 2.5 0 0 1 5 0V7')],
    unlock: [['rect', { x: 3.5, y: 7, width: 9, height: 6.5, rx: 1.2 }], P('M5.5 7V5.2a2.5 2.5 0 0 1 4.7-1.1')],
    comment: [P('M3 3.5h10a1 1 0 0 1 1 1v6.2a1 1 0 0 1-1 1H6.8L3.5 14v-2.3H3a1 1 0 0 1-1-1V4.5a1 1 0 0 1 1-1z')],
    history: [['circle', { cx: 8, cy: 8, r: 5.5 }], P('M8 5v3.2l2.2 1.4')],
    bell: [P('M3 11h10l-1.5-2V6a3.5 3.5 0 0 0-7 0v3L3 11M6.5 13a1.6 1.6 0 0 0 3 0')],
    share: [P('M9.5 3.5h3v3M12.5 3.5L7.5 8.5M12 9v3a1 1 0 0 1-1 1H4a1 1 0 0 1-1-1V5a1 1 0 0 1 1-1h3')],
    user: [['circle', { cx: 8, cy: 5.2, r: 2.3 }], P('M3.2 13.2a4.8 4.8 0 0 1 9.6 0')],
    copy: [['rect', { x: 5.5, y: 5.5, width: 7.5, height: 8, rx: 1 }], P('M3.5 10.5V3.5a1 1 0 0 1 1-1h5.5')],
    grid: [['rect', { x: 2.5, y: 3, width: 11, height: 10, rx: 1.2 }], P('M2.5 6.5h11M6.5 6.5V13M10 6.5V13')],
    columns: [['rect', { x: 2.5, y: 3, width: 11, height: 10, rx: 1.2 }], P('M7 3v10')],
    spark: [P('M8 2l1.4 4.1L13.5 7.5l-4.1 1.4L8 13l-1.4-4.1L2.5 7.5l4.1-1.4z')],
    bookmark: [P('M4 2.5h8a.8.8 0 0 1 .8.8V13.5L8 10.7l-4.8 2.8V3.3a.8.8 0 0 1 .8-.8z')]
  };
  function ic(name, cls) {
    const svg = document.createElementNS(SVG, 'svg');
    svg.setAttribute('class', 'i' + (cls ? ' ' + cls : ''));
    svg.setAttribute('viewBox', '0 0 16 16');
    svg.setAttribute('aria-hidden', 'true');
    (ICONS[name] || []).forEach(([tag, attrs]) => {
      const n = document.createElementNS(SVG, tag);
      Object.keys(attrs).forEach((k) => n.setAttribute(k, String(attrs[k])));
      svg.appendChild(n);
    });
    return svg;
  }

  root.AWD_TR_UI = { h, ic, append };
})(typeof self !== 'undefined' ? self : this);
