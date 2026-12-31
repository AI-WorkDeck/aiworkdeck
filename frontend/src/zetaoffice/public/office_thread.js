/* SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
 * SPDX-FileCopyrightText: allotropia software GmbH (portions derived from zetajs examples, MIT)
 * SPDX-License-Identifier: AGPL-3.0-or-later AND MIT
 *
 * 本文件主体是本项目自研的 office 线程 UNO 原语实现，以 AGPL-3.0-or-later 发布。
 * 早期骨架（worker 装载、消息分发、少量示例式片段）源自 allotropia/zetajs 的 MIT 示例
 * （simple-examples + web-office），该部分继续以 MIT 提供。仓库根 LICENSE 是 AGPL-3.0，
 * 见同目录 UPSTREAM.md 对上游 zeta.js 的溯源说明。
 *
 * 技术说明（原头注释保留部分）：
 * This file is loaded INTO the LibreOffice WASM em-pthread worker via
 * Module.uno_scripts. Here `Module.zetajs` resolves to the zetajs UNO bridge
 * (on the MAIN thread it resolves to the thread *port* instead, see index.html).
 */
'use strict';

// zetajs environment (global for easier debugging in the worker dev-tools).
let zetajs, css;
let context, desktop, xModel, ctrl;
let anchorSeq = 0; // names hidden bookmarks used as stable location anchors (§0.2)
let docSeq = 0;    // names the MEMFS temp file for each loaded user document
let formatReadOnlyModel = null;
let formatReadOnlyReason = '';
let saveSeq = 0;   // names the MEMFS temp file for each export (save) round-trip

function post(cmd, data) {
  zetajs.mainPort.postMessage(Object.assign({ cmd }, data || {}));
}
function log(msg) { post('log', { msg: String(msg) }); }
function errStr(e) {
  try { return zetajs.getAnyType(zetajs.catchUnoException(e)) + ' ' + (e && e.message || ''); }
  catch { return String(e && e.message || e); }
}
// Build a UNO PropertyValue the zetajs way (struct ctor takes a values object;
// unset members default). Used for loadComponentFromURL/storeToURL filter args.
function mkProp(name, value) { return new css.beans.PropertyValue({ Name: name, Value: value }); }

// Diagnostic (#66): read the resolved UI locale from the config so we can tell
// whether the injected zh-CN langpack + ooLocale override actually took effect.
// ooLocale='zh-CN' but English menus => resources/path issue; ooLocale=''/'en-US'
// => the override .xcd was not applied (need a different mechanism).
function readConfigLocale() {
  try {
    const provider = context.getServiceManager().createInstanceWithContext(
      'com.sun.star.configuration.ConfigurationProvider', context);
    const access = provider.createInstanceWithArguments(
      'com.sun.star.configuration.ConfigurationAccess',
      [mkProp('nodepath', '/org.openoffice.Setup/L10N')]);
    const out = {};
    try { out.ooLocale = access.getByName('ooLocale'); } catch (e) { out.ooLocaleErr = errStr(e); }
    try { out.sysLocale = access.getByName('ooSetupSystemLocale'); } catch (e) {}
    return out;
  } catch (e) { return { err: errStr(e) }; }
}

// ---- 修订作者署名 ----------------------------------------------------------
// 修订（redline）的作者名取自 UserProfile 配置（givenname+sn）。AI 发起的编辑
// 统一署名 AI_AUTHOR，用户本人的操作（IME 输入、快捷键）署用户名——同一引擎里
// 两种来源的修订在修订面板中可区分（用户需求）。execCommand 按 __agent 标记
// 在每条命令前切换；setRedlineAuthor 有同值短路，切换才真正写配置。
const AI_AUTHOR = self.__awdAiAuthor || 'AI';  // 产品的署名，zetaOfficeBoot 在引擎启动时写入
// 外部 Agent 提案（本机 MCP propose_revision）接受时，宿主用 __agentAuthor 署客户端名（"Claude Code · MCP"）。
function agentAuthor(p) {
  const a = p && typeof p.__agentAuthor === 'string' ? p.__agentAuthor.trim() : '';
  return a && a.length <= 64 ? a : AI_AUTHOR;
}
// 文档里 AI 修订的署名随品牌不同。原版产品的署名宿主认得；别的品牌在导出时把自己的署名记进文档属性，
// 换一个产品打开仍认得出是 AI 改的。原版产品不写这个属性，它的文件和以前逐字节同构。
const AI_AUTHOR_PROPERTY = 'awd_ai_author';
// 没有的属性不能直接读：引擎抛出的异常会弄坏内存，下一次导出就崩（final-view-text-safety 抓到过）。先问有没有。
function hasProperty(bag, name) {
  const info = bag.getPropertySetInfo();
  try { return info.hasPropertyByName(name); } finally { releaseUno(info); }
}
let aiNotes = { model: null, names: [], noted: false, scan: false };  // 每份文档只读一次属性，卡片滚动时不再碰引擎
function aiAuthorNames() {
  if (aiNotes.model === xModel) return aiNotes.names;
  const names = [AI_AUTHOR];
  let properties = null, bag = null, noted = false;
  try {
    properties = xModel.getDocumentProperties(); bag = properties.getUserDefinedProperties();
    if (hasProperty(bag, AI_AUTHOR_PROPERTY)) String(bag.getPropertyValue(AI_AUTHOR_PROPERTY) || '').split('\n').forEach(function (n) {
      const name = n.trim(); if (name === AI_AUTHOR) noted = true;
      if (name && name.length <= 64 && names.indexOf(name) < 0) names.push(name);
    });
  } catch (e) { log('aiAuthorNames: ' + errStr(e)); } finally { releaseUno(bag, properties); }
  aiNotes = { model: xModel, names: names, noted: noted, scan: !noted };
  return names;
}
/** 文档里有没有本产品 AI 的修订或批注。只读署名、找到就停，条数不设上限：几百条修订的合同里最后一条也算。 */
function hasOwnAiChange() {
  const any = function (list, authorOf) {
    const en = list.createEnumeration();
    try {
      while (en.hasMoreElements()) {
        const item = en.nextElement();
        try { if (authorOf(item) === AI_AUTHOR) return true; } finally { releaseUno(item); }
      }
      return false;
    } finally { releaseUno(en, list); }
  };
  return any(xModel.getRedlines(), function (r) { return r.getPropertyValue('RedlineAuthor'); })
    || any(xModel.getTextFields(), function (f) { return f.supportsService('com.sun.star.text.textfield.Annotation') && f.getPropertyValue('Author'); });
}
/** 导出前调用：文档里有本产品 AI 的修订或批注时记下署名。改属性会置脏标志，export_document 自己复原。
 *  记过就不再查；没记过只在刚打开后和 AI 动过之后查一遍，用户自己打字的自动保存不多花时间。 */
function noteAiAuthor() {
  if (!self.__awdNoteAiAuthor || !xModel) return;
  let properties = null, bag = null;
  try {
    const value = aiAuthorNames().join('\n');
    if (aiNotes.noted || !aiNotes.scan) return;
    if (isWriterDoc() && hasOwnAiChange()) {
      properties = xModel.getDocumentProperties(); bag = properties.getUserDefinedProperties();
      if (hasProperty(bag, AI_AUTHOR_PROPERTY)) bag.setPropertyValue(AI_AUTHOR_PROPERTY, value);
      else bag.addProperty(AI_AUTHOR_PROPERTY, 128 /* REMOVEABLE */, value);
      aiNotes.noted = true;
    }
    aiNotes.scan = false;
  } catch (e) { log('noteAiAuthor: ' + errStr(e)); } finally { releaseUno(bag, properties); }
}
let humanAuthor = '';        // load_document 时由宿主传入（当前登录用户名）
let currentRedlineAuthor = null;
function setRedlineAuthor(name) {
  const n = String(name == null ? '' : name);
  if (n === AI_AUTHOR) aiNotes.scan = true;
  if (currentRedlineAuthor === n) return;
  const provider = context.getServiceManager().createInstanceWithContext(
    'com.sun.star.configuration.ConfigurationProvider', context);
  const access = provider.createInstanceWithArguments(
    'com.sun.star.configuration.ConfigurationUpdateAccess',
    [mkProp('nodepath', '/org.openoffice.UserProfile/Data')]);
  access.replaceByName('givenname', n);
  access.replaceByName('sn', '');
  access.commitChanges();
  currentRedlineAuthor = n;
}

// Keep embedded Office payloads as their original package streams. Converting them
// to Calc/Writer subdocuments loses them on the outer document's OOXML export.
let embeddedOfficeImportsReady = false;
function prepareEmbeddedOfficeImports() {
  if (!embeddedOfficeImportsReady) {
    let provider, access;
    try {
      provider = context.getServiceManager().createInstanceWithContext(
        'com.sun.star.configuration.ConfigurationProvider', context);
      access = provider.createInstanceWithArguments('com.sun.star.configuration.ConfigurationUpdateAccess',
        [mkProp('nodepath', '/org.openoffice.Office.Common/Filter/Microsoft/Import')]);
      access.replaceByName('ExcelToCalc', false);
      access.replaceByName('WinWordToWriter', false);
      access.commitChanges();
      if (access.getByName('ExcelToCalc') !== false || access.getByName('WinWordToWriter') !== false)
        throw new Error('Embedded Office import settings were not applied');
      embeddedOfficeImportsReady = true;
    } catch (e) {
      log('Embedded Office preservation unavailable; retrying on next load: ' + errStr(e));
    } finally { releaseUno(access, provider); }
  }
  return embeddedOfficeImportsReady;
}
function loadOfficeComponent(url, target, flags, args) {
  prepareEmbeddedOfficeImports();
  const loaded = holdingFieldTexts(function () { return desktop.loadComponentFromURL(url, target, flags, args); });
  if (loaded) watchFieldUpdates(loaded);
  return loaded;
}

// ---- 引用与题注编号显示的文字（dev-board#3118） ---------------------------
// 交叉引用、页码引用、题注编号在文件里存着显示的文字。Writer 会重算：目标书签已不在的「6.2」变成「错误: 引用源
// 未找到」，指向手打编号的变成空白。规矩与 Word 一致：没人点「更新域」就一字不动。装载刚完成、第一次排版之前
// 记下原文字并关掉这份文档的自动更新；整篇第一次排完时 Writer 仍会重算一遍，所以排版结束和导出前各写回一次。
// 其余会自己变的域由宿主在装载前换成 Writer 不重算的写法（utils/docxFieldText.js），不经过这里。
// 每份装载过的文档（RuntimeUID）→ [[域, 显示的文字], …]。只留最近两份：换文档时旧的一份要到新的一份就位才关。
const heldTexts = new Map();
// The names of numberings Writer counts wrong (uncountedNames in utils/docxFieldNames.js), from the host with the file
// being opened; kept with the texts of the document. Such a number is never computed anew: it keeps the text of the file.
let openingFixedNumbers = [];
function hasFixedNumber(field) {
  const names = fieldTexts().fixedNumbers;
  if (!names || !names.length || !field.supportsService('com.sun.star.text.textfield.SetExpression')) return false;
  return names.indexOf(String(field.getPropertyValue('VariableName')).replace(/"/g, '').trim().replace(/_awd$/, '').toLowerCase()) >= 0;
}
function fieldTexts() { try { return (heldTexts.size && heldTexts.get(xModel.getPropertyValue('RuntimeUID'))) || []; } catch (e) { return []; } }
function heldFields(model) {
  const found = [], en = model.getTextFields().createEnumeration();
  while (en.hasMoreElements()) {
    const field = en.nextElement();
    try {
      const sequence = field.supportsService('com.sun.star.text.textfield.SetExpression') && field.getTextFieldMaster().getPropertyValue('SubType') === 1;
      if (sequence || field.supportsService('com.sun.star.text.textfield.GetReference')) found.push([field, String(field.getPropertyValue('CurrentPresentation'))]);
    } catch (e) { log('field text not read: ' + errStr(e)); }
  }
  return found;
}
function holdingFieldTexts(load) {
  let broadcaster = null, listener = null;
  try {
    broadcaster = context.getServiceManager().createInstanceWithContext('com.sun.star.frame.GlobalEventBroadcaster', context);
    listener = zetajs.unoObject([css.document.XDocumentEventListener], {
      disposing() {},
      documentEventOccured(event) {
        if (event.EventName !== 'OnLoadFinished') return;
        try {
          const model = event.Source;
          if (!model.supportsService('com.sun.star.text.TextDocument')) return;
          const texts = heldFields(model);
          if (!texts.length) return;
          texts.fixedNumbers = openingFixedNumbers;
          heldTexts.set(model.getPropertyValue('RuntimeUID'), texts);
          if (heldTexts.size > 2) heldTexts.delete(heldTexts.keys().next().value);
          model.createInstance('com.sun.star.document.Settings').setPropertyValue('FieldAutoUpdate', false);
          model.addDocumentEventListener(zetajs.unoObject([css.document.XDocumentEventListener], {
            disposing() {},
            documentEventOccured(e) { if (e.EventName === 'OnLayoutFinished' && fieldTexts() === texts) restoreFieldTexts(); },
          }));
        } catch (e) { log('field texts not recorded: ' + errStr(e)); }
      },
    });
    broadcaster.addDocumentEventListener(listener);
  } catch (e) { log('field texts not held: ' + errStr(e)); }
  try { return load(); }
  finally { try { if (listener) broadcaster.removeDocumentEventListener(listener); } catch (e) {} }
}
// 导出会先把没排完的版面排完，那一刻 Writer 重算一遍；所以先排完，再写回，再导出。
function settleFieldTexts() {
  if (!fieldTexts().length) return;
  try { ctrl.getPropertyValue('PageCount'); } catch (e) { log('layout not finished: ' + errStr(e)); }
  restoreFieldTexts();
}
function restoreFieldTexts() { writeFieldTexts(fieldTexts()); }
function writeFieldTexts(texts) {
  eachFieldQuietly(texts, function (field, text) {
    if (field.getPropertyValue('CurrentPresentation') !== text) field.setPropertyValue('CurrentPresentation', text);
  });
}
// Not an edit: unlocked, the engine records an undo step for every text written and drops what waits for redo.
function eachFieldQuietly(texts, fn) {
  if (!texts.length) return;
  withViewOnlyChange(function () {
    let um = null;
    try { um = xModel.getUndoManager(); um.lock(); } catch (e) { um = null; log('undo not locked: ' + errStr(e)); }
    try {
      for (const [field, text] of texts) try { fn(field, text); } catch (e) {} // 域已被删掉
    } finally { if (um) um.unlock(); }
  });
}
// The held references to a bookmark with words in it that wait for a decision. Writer computes a reference
// without the deleted words, so its text is the same before and after accepting and says nothing about them.
function referencesToRevisedWords() {
  const marks = xModel.getBookmarks(), revised = new Map();
  return fieldTexts().filter(function ([field]) {
    let name = '';
    try {
      if (!field.supportsService('com.sun.star.text.textfield.GetReference')) return false;
      name = String(field.getPropertyValue('SourceName') || '');
      if (!name || !marks.hasByName(name)) return false;
      if (!revised.has(name)) revised.set(name, holdsRevisedWords(marks.getByName(name).getAnchor(), name));
    } catch (e) { log('reference target not read: ' + errStr(e)); revised.set(name, false); }
    return revised.get(name);
  });
}
function holdsRevisedWords(anchor, name) {
  const c = anchor.getText().createTextCursorByRange(anchor.getStart());
  c.gotoStartOfParagraph(false);
  c.gotoRange(anchor.getEnd(), true);
  c.gotoEndOfParagraph(true);
  // `before`: words of the mark ahead of the first sign of a revision; an end without a start says they are in one.
  let inside = false, open = false, signs = false, before = false;
  for (const paragraphs = c.createEnumeration(); paragraphs.hasMoreElements();) {
    const paragraph = paragraphs.nextElement();
    if (!paragraph.supportsService('com.sun.star.text.Paragraph')) continue;
    for (const portions = paragraph.createEnumeration(); portions.hasMoreElements();) {
      const portion = portions.nextElement(), type = String(portion.getPropertyValue('TextPortionType'));
      if (type === 'Bookmark') {
        if (portion.getPropertyValue('Bookmark').getName() === name) inside = !!portion.getPropertyValue('IsStart');
      } else if (type === 'Redline') {
        open = !!portion.getPropertyValue('IsStart');
        if (!open && !signs && before) return true;
        signs = true;
      } else if (inside && portion.getString()) {
        if (open) return true;
        if (!signs) before = true;
      }
    }
  }
  return false;
}

// ---- F9 on the fields the host holds (utils/docxFieldText.js) -------------
// Writer leaves those alone, so their new text is worked out here: table formulas, today's date and time, document
// properties. Whatever cannot be worked out for certain keeps the text it has.
// A number as people write it in a table cell: null for no digits at all, NaN for digits that are not one plain number.
function writtenNumber(text) {
  const m = /^(\()?((?:RMB|CNY|USD|[¥￥$])?)\s*(-?)\s*(\d{1,3}(?:,\d{3})+|\d+)(\.\d+)?\s*(元?)(\))?$/.exec(String(text).trim());
  if (!m || !m[1] !== !m[7]) return /\d/.test(text) ? NaN : null;
  return { value: Number(m[4].replace(/,/g, '') + (m[5] || '')) * (m[1] || m[3] ? -1 : 1), before: m[2], after: m[6], grouped: m[4].indexOf(',') > 0, decimals: m[5] ? m[5].length - 1 : 0 };
}
function shapeNumber(value, before, after, grouped, decimals, integers) {
  const exact = Number(Math.abs(value).toFixed(10));
  if (!(exact < 1e15) || (value < 0 && before)) return null;
  const [whole, part] = (Math.round(exact * Math.pow(10, decimals) + 1e-6) / Math.pow(10, decimals)).toFixed(decimals).split('.');
  const digits = whole.padStart(integers || 1, '0');
  return (value < 0 ? '-' : '') + before + (grouped ? digits.replace(/\B(?=(\d{3})+$)/g, ',') : digits) + (part ? '.' + part : '') + after;
}
function letterIndex(name) { return name.toUpperCase().split('').reduce(function (n, c) { return n * 26 + c.charCodeAt(0) - 64; }, 0) - 1; }
// rows: the texts of the table, row by row; row/column: the cell of the formula.
function formulaText(code, old, rows, row, column) {
  const m = /^\s*=([^\\]*)(?:\\#\s*("[^"]*"|\S+)\s*)?(?:\\\*\s*MERGEFORMAT\s*)?$/i.exec(code);
  if (!m) return null;
  const unsure = function () { throw new Error('unsure'); };
  const seen = []; // how the numbers it adds up are written
  const number = function (text) {
    const n = writtenNumber(text);
    if (Number.isNaN(n)) unsure();
    if (n) seen.push(n);
    return n && n.value;
  };
  const at = function (r, c) { const text = rows[r] && rows[r][c]; if (text == null) unsure(); return text; };
  // The run of numbers next to the formula. A number behind a gap is left to the user: Word stops there.
  const side = function (name) {
    const line = [];
    if (name === 'LEFT') for (let c = column - 1; c >= 0; c--) line.push(at(row, c));
    else if (name === 'RIGHT') for (let c = column + 1; c < rows[row].length; c++) line.push(at(row, c));
    else for (let r = row + (name === 'ABOVE' ? -1 : 1); r >= 0 && r < rows.length; r += name === 'ABOVE' ? -1 : 1) {
      if (rows[r].length === rows[row].length) line.push(at(r, column));
      else if (column === rows[row].length - 1) line.push(at(r, rows[r].length - 1)); // merged cells before it
      else if (rows[r].some(function (text) { return /\d/.test(text); })) unsure();
      else line.push('');
    }
    const values = line.map(number), gap = values.indexOf(null);
    if (gap >= 0 && values.slice(gap).some(function (v) { return v !== null; })) unsure();
    return values.filter(function (v) { return v !== null; });
  };
  const area = function (from, to) {
    const a = /^([A-Z]+)(\d+)$/i.exec(from), b = /^([A-Z]+)(\d+)$/i.exec(to), out = [];
    for (let r = Math.min(a[2], b[2]); r <= Math.max(a[2], b[2]); r++) {
      for (let c = Math.min(letterIndex(a[1]), letterIndex(b[1])); c <= Math.max(letterIndex(a[1]), letterIndex(b[1])); c++) {
        if (r - 1 === row && c === column) unsure(); // itself
        const v = number(at(r - 1, c));
        if (v !== null) out.push(v);
      }
    }
    return out;
  };
  const sum = function (list) { return list.reduce(function (a, b) { return a + b; }, 0); };
  const functions = {
    SUM: sum, COUNT: function (l) { return l.length; }, PRODUCT: function (l) { return l.reduce(function (a, b) { return a * b; }, 1); },
    AVERAGE: function (l) { return sum(l) / l.length; }, MAX: function (l) { return Math.max.apply(null, l); }, MIN: function (l) { return Math.min.apply(null, l); },
  };
  const tokens = m[1].match(/\d+(?:\.\d+)?|[A-Za-z]+\d+|[A-Za-z]+|\S/g) || [];
  let i = 0;
  const factor = function () {
    const t = tokens[i++];
    if (t === '-') return -factor();
    if (t === '(') { const v = total(); if (tokens[i++] !== ')') unsure(); return v; }
    if (/^\d/.test(t || '')) return Number(t);
    if (/^[A-Za-z]+\d+$/.test(t || '')) { const v = area(t, t); if (!v.length) unsure(); return v[0]; }
    const apply = Object.prototype.hasOwnProperty.call(functions, String(t).toUpperCase()) && functions[String(t).toUpperCase()];
    if (!apply || tokens[i++] !== '(') unsure();
    let list = [], next;
    do {
      const a = tokens[i];
      if (/^(ABOVE|BELOW|LEFT|RIGHT)$/i.test(a || '')) { i++; list = list.concat(side(a.toUpperCase())); }
      else if (tokens[i + 1] === ':' && /^[A-Za-z]+\d+$/.test(a) && /^[A-Za-z]+\d+$/.test(tokens[i + 2] || '')) { i += 3; list = list.concat(area(a, tokens[i - 1])); }
      else list.push(total());
      next = tokens[i++];
    } while (next === ',' || next === ';');
    if (next !== ')' || !list.length) unsure();
    return apply(list);
  };
  const product = function () { let v = factor(); while (tokens[i] === '*' || tokens[i] === '/') v = tokens[i++] === '*' ? v * factor() : v / factor(); return v; };
  const total = function () { let v = product(); while (tokens[i] === '+' || tokens[i] === '-') v = tokens[i++] === '+' ? v + product() : v - product(); return v; };
  let value;
  try { value = total(); } catch (e) { return null; }
  if (i !== tokens.length || !Number.isFinite(value)) return null;
  const was = writtenNumber(old) || { value: NaN, before: '', after: '', grouped: false, decimals: 0 };
  if (Math.abs(was.value - value) < 1e-9) return old;
  if (m[2]) {
    const f = /^([^#0.,;'x\\+-]*)([#0,]*[#0])(?:\.([#0]+))?([^#0.,;'x\\+-]*)$/.exec(m[2].replace(/^"|"$/g, ''));
    if (!f || (f[3] || '').indexOf('#') >= 0) return null;
    return shapeNumber(value, f[1], f[4], f[2].indexOf(',') >= 0, (f[3] || '').length, f[2].replace(/[^0]/g, '').length);
  }
  const needed = (String(Number(Math.abs(value).toFixed(10))).split('.')[1] || '').length;
  const decimals = Math.max.apply(null, [was.decimals || 0, Math.min(2, needed)].concat(seen.map(function (n) { return n.decimals; })));
  return shapeNumber(value, was.before || '', was.after || '', was.grouped || seen.some(function (n) { return n.grouped; }), decimals);
}
// DATE \@ "yyyy年M月d日" and TIME \@ "HH:mm" with figures only; names of months and days depend on the language.
function clockText(code, now) {
  const m = /^\s*(?:DATE|TIME)\s+\\@\s*(?:"([^"]*)"|(\S+))\s*(?:\\\*\s*MERGEFORMAT\s*)?$/i.exec(code);
  if (!m) return null;
  const pad = function (n, width) { return String(n).padStart(width, '0'); };
  const parts = { yyyy: now.getFullYear(), yy: pad(now.getFullYear() % 100, 2), M: now.getMonth() + 1, d: now.getDate(), H: now.getHours(), h: now.getHours() % 12 || 12, m: now.getMinutes(), s: now.getSeconds() };
  let known = true;
  const text = (m[1] || m[2]).replace(/'([^']*)'|([A-Za-z])\2*/g, function (all, literal) {
    if (literal !== undefined) return literal;
    const one = all.replace(/^[YDS]+$/, function (x) { return x.toLowerCase(); });
    if (Object.prototype.hasOwnProperty.call(parts, one)) return parts[one];
    if (one.length === 2 && 'MdHhms'.indexOf(one[0]) >= 0) return pad(parts[one[0]], 2);
    known = false;
    return all;
  });
  return known ? text : null;
}
function propertyText(code) {
  const m = /^\s*(TITLE|SUBJECT|AUTHOR|KEYWORDS|COMMENTS)\s*(?:\\\*\s*MERGEFORMAT\s*)?$/i.exec(code);
  if (!m) return null;
  const value = xModel.getDocumentProperties()[{ TITLE: 'Title', SUBJECT: 'Subject', AUTHOR: 'Author', KEYWORDS: 'Keywords', COMMENTS: 'Description' }[m[1].toUpperCase()]];
  return (Array.isArray(value) ? value.join(', ') : String(value || '')) || null;
}
// The table's texts as they read with every pending revision accepted: a cell must not count a deleted amount.
function tableTexts(table) {
  const rows = [];
  for (const name of table.getCellNames()) {
    const at = /^([A-Z]+)(\d+)$/.exec(name);
    if (!at) return null; // split cells
    const parts = [], en = table.getCellByName(name).createEnumeration();
    let open = null;
    while (en.hasMoreElements()) {
      const para = en.nextElement();
      if (!para.supportsService('com.sun.star.text.Paragraph')) return null;
      const rec = paragraphRevisionRecord(para, open);
      if (rec.unsupported) return null;
      open = rec.openAtEnd;
      parts.push(acceptedText(rec));
    }
    (rows[at[2] - 1] = rows[at[2] - 1] || [])[letterIndex(at[1])] = parts.join('\n').trim();
  }
  return rows;
}
// As in Word, F9 is for the field at the caret, or for those in the selection: what it changes, the user sees.
// Gives a test for the anchor of a field.
function selectionTest() {
  const cells = tableCellSelection(), sel = cells ? ctrl.getSelection() : selectionRange();
  if (!sel) return function () { return false; };
  const name = cells && ctrl.getViewCursor().getPropertyValue('TextTable').getName();
  const corners = cells && String(sel.getRangeName()).split(':').map(parseCellRef);
  const within = function (v, a, b) { return v >= Math.min(a, b) && v <= Math.max(a, b); };
  // Touching is enough for a caret: it stands behind the field after a click at the end of a cell.
  const start = cells ? null : sel.getStart(), end = cells ? null : sel.getEnd();
  let text = null, least = 1;
  // Select all in a document that starts with a table starts in a cell and ends in the body: one text has both.
  if (!cells) for (const one of [sel, end, xModel]) {
    try { least = one.getText().compareRegionStarts(start, end) === 0 ? 0 : 1; text = one.getText(); break; } catch (e) {}
  }
  return function (place) {
    while (place) {
      if (text) {
        try { return text.compareRegionStarts(start, place.getEnd()) >= least && text.compareRegionStarts(place.getStart(), end) >= least; }
        catch (e) {} // in another text: a table or a frame in the selection may hold it
      }
      const cell = place.getPropertyValue('Cell'), holder = cell ? place.getPropertyValue('TextTable') : place.getPropertyValue('TextFrame');
      if (!holder) return false;
      if (cells && cell && holder.getName() === name) {
        const at = parseCellRef(cell.getPropertyValue('CellName')), a = corners[0], b = corners[corners.length - 1];
        return !!(at && a && b) && within(at.row, a.row, b.row) && within(at.col, a.col, b.col);
      }
      place = holder.getAnchor();
    }
    return false;
  };
}
// References and numbers: the engine updates all of them at once, so those outside the selection get their text back.
// `changed` takes the place and the old paragraph of every field that gets a new text (see reportFieldUpdates).
function updateReferences(native, command, selected, changed) {
  restoreFieldTexts();
  const texts = heldFields(xModel);
  const before = texts.filter(function (f) { try { return selected(f[0].getAnchor()) && !hasFixedNumber(f[0]); } catch (e) { return false; } });
  if (!before.length) return;
  const old = before.map(function (f) { return [f[0].getAnchor(), paragraphTextOf(f[0].getAnchor())]; });
  // The engine writes a number again only when its value changes, and it has counted them all along: forget the value.
  const numbers = before.filter(function (f) { return f[0].supportsService('com.sun.star.text.textfield.SetExpression'); });
  eachFieldQuietly(numbers, function (field) { field.setPropertyValue('Value', -1); });
  native.dispatch(command, [mkProp('SynchronMode', true)]);
  const now = before.map(function (f) {
    // Still forgotten: a number the engine cannot count (it reads a SEQ code without a switch as one without a name).
    return numbers.includes(f) && f[0].getPropertyValue('Value') === -1 ? f : [f[0], String(f[0].getPropertyValue('CurrentPresentation'))];
  });
  writeFieldTexts(texts);
  const put = function (changed) {
    restoreFieldTexts();
    writeFieldTexts(changed);
    if (fieldTexts().length) fieldTexts().splice(0, Infinity, ...heldFields(xModel));
  };
  put(now);
  const news = old.filter(function (v, i) { return now[i][1] !== before[i][1]; });
  if (!news.length) return;
  changed.push(...news);
  // The engine keeps no undo of this. Without one, undo would take back the user's edit before it.
  xModel.getUndoManager().addUndoAction(zetajs.unoObject([css.document.XUndoAction], {
    getTitle() { return '更新域'; },
    undo() { put(before); },
    redo() { put(now); },
  }));
  xModel.setModified(true);
}
function updateHeldFields(selected, changed) {
  const en = xModel.getTextFields().createEnumeration(), now = new Date(), tables = new Map();
  while (en.hasMoreElements()) {
    const field = en.nextElement();
    try {
      if (!field.supportsService('com.sun.star.text.Fieldmark')) continue;
      const parameters = field.getParameters(), key = 'vnd.oasis.opendocument.field.code';
      const given = parameters.hasByName(key) ? parameters.getByName(key) : '';
      const code = /^\s*ADDIN awd ([\s\S]*)$/.exec(String(given && given.val !== undefined ? given.val : given));
      if (!code) continue;
      const result = field.getAnchor();
      if (!selected(result)) continue;
      const old = result.getString();
      let text = clockText(code[1], now) || propertyText(code[1]);
      if (/^\s*=/.test(code[1])) {
        const cell = result.getPropertyValue('Cell'), table = cell && result.getPropertyValue('TextTable');
        const at = cell && /^([A-Z]+)(\d+)$/.exec(cell.getPropertyValue('CellName'));
        if (!at) continue;
        const name = table.getName(), row = at[2] - 1;
        if (!tables.has(name)) tables.set(name, tableTexts(table));
        const rows = tables.get(name), column = letterIndex(at[1]);
        text = rows ? formulaText(code[1], old, rows, row, column) : null;
        if (rows && text !== null) rows[row][column] = rows[row][column].replace(old, function () { return text; }); // later formulas add it up
      }
      if (text === null || text === old) continue;
      changed.push([result, paragraphTextOf(result)]);
      // Inside the field: replacing its whole range would leave plain text behind.
      withRecordChangesOff(function () {
        const c = result.getText().createTextCursorByRange(result.getEnd());
        c.goLeft(1, false);
        result.getText().insertString(c, text, false);
        c.gotoRange(result.getEnd(), false);
        c.goLeft(1 + text.length, false);
        c.goLeft(old.length, true);
        if (c.getString() === old) c.setString('');
      });
    } catch (e) { log('field not updated: ' + errStr(e)); }
  }
}

// The check of a save against the file (dev-board#2775) stops text that changed where the user did nothing: tell it
// what F9 changed, after the undo step is closed, so that undoing it takes the exemption back too.
function reportFieldUpdates(changed) {
  if (typeof noteSessionText !== 'function') return; // that check is a change of its own
  for (const [place, old] of changed) {
    noteSessionText('removed', old);
    noteSessionText('touched', paragraphTextOf(place));
  }
}

// The user asks for new field results: these are the texts to keep from here on (see holdingFieldTexts).
function fieldUpdateDispatch(native, url) {
  return zetajs.unoObject([css.frame.XDispatch], {
    dispatch(command, args) {
      if (url.Complete === '.uno:UpdateFields') {
        if (!isReviewWritable()) return;
        const selected = selectionTest();
        const changed = [];
        inUndoStep('更新域', function () { updateReferences(native, command, selected, changed); updateHeldFields(selected, changed); });
        reportFieldUpdates(changed);
        return;
      }
      native.dispatch(command, [mkProp('SynchronMode', true)]);
      if (url.Complete === '.uno:UpdateAll') {
        fieldTexts().splice(0, Infinity, ...heldFields(xModel));
        inUndoStep('更新域', function () { updateHeldFields(function () { return true; }, []); });
      }
      restoreFieldTexts();
    },
    addStatusListener(listener, command) { native.addStatusListener(listener, command); },
    removeStatusListener(listener, command) { native.removeStatusListener(listener, command); },
  });
}

// On the frame of every loaded document. A provider of its own: the one for comments keeps its fixed list of commands.
const FIELD_UPDATES = ['.uno:UpdateFields', '.uno:UpdateAll', '.uno:UpdateAllIndexes', '.uno:UpdateCurIndex'];
let fieldUpdateWatch = null;
function watchFieldUpdates(model) {
  try {
    if (!model.supportsService('com.sun.star.text.TextDocument')) return;
    const frame = model.getCurrentController().getFrame();
    let slave = null, master = null;
    const query = function (url, target, flags) {
      const native = slave ? slave.queryDispatch(url, target, flags) : null;
      return native && FIELD_UPDATES.indexOf(url.Complete) >= 0 ? fieldUpdateDispatch(native, url) : native;
    };
    const interceptor = zetajs.unoObject([css.frame.XDispatchProviderInterceptor, css.frame.XInterceptorInfo], {
      getInterceptedURLs() { return FIELD_UPDATES; },
      queryDispatch: query,
      queryDispatches(requests) { return requests.map(function (r) { return query(r.FeatureURL, r.FrameName, r.SearchFlags); }); },
      getSlaveDispatchProvider() { return slave; },
      setSlaveDispatchProvider(provider) { slave = provider; },
      getMasterDispatchProvider() { return master; },
      setMasterDispatchProvider(provider) { master = provider; },
    });
    const previous = fieldUpdateWatch;
    frame.registerDispatchProviderInterceptor(interceptor);
    fieldUpdateWatch = { frame: frame, interceptor: interceptor };
    if (previous) { try { previous.frame.releaseDispatchProviderInterceptor(previous.interceptor); } catch (e) {} } // its frame is gone
  } catch (e) { log('field updates not watched: ' + errStr(e)); }
}

// LibreOffice import filter names by extension — used only for the stream-load
// fallback (private:stream has no URL extension to auto-detect a filter from).
const IMPORT_FILTERS = {
  docx: 'MS Word 2007 XML', doc: 'MS Word 97',
  xlsx: 'Calc MS Excel 2007 XML', xls: 'MS Excel 97',
  pptx: 'Impress MS PowerPoint 2007 XML', ppt: 'MS PowerPoint 97',
  rtf: 'Rich Text Format', txt: 'Text',
  odt: 'writer8', ods: 'calc8', odp: 'impress8',
};
// Exports whose bytes are an OLE2 compound file, not a zip: the host cannot read their parts back (#2657).
const BINARY_EXPORT_EXTS = { doc: true, xls: true, ppt: true };

// Known renamed files keep their stored format; explicit Office extensions win.
// Without either an extension or a stored format, keep the legacy DOCX default.
function officeFileExtension(name, fileType) {
  const ext = ((String(name || '').match(/\.([A-Za-z0-9]+)$/) || [])[1] || '').toLowerCase();
  const office = /^(wps|wpt|docx?|dotx?|docm|dotm|rtf|odt|et|ett|ets|xlsx?|xltx?|xlsm|xltm|xlsb|csv|pptx?|pptm|potx?|potm|ppsx?|ppsm|odp|ods|txt)$/;
  const stored = String(fileType || '').toLowerCase();
  return !office.test(ext) && /^(docx?|xlsx?|pptx?|rtf|txt|odt|ods|odp)$/.test(stored) ? stored : ext || stored || 'docx';
}
function inspectEmbeddedOfficeParts(names, readPart, allEmbedded) {
  const attr = (tag, name) => ((tag.match(new RegExp('(?:^|\\s)(?:[^\\s:]+:)?' + name + '\\s*=\\s*(["\'])(.*?)\\1')) || [])[2] || '').replace(/&amp;/g, '&');
  const tags = (xml, name) => xml.match(new RegExp('<(?:[^\\s<>:/]+:)?' + name + '\\b[^>]*>', 'g')) || [];
  const resolve = (source, target) => {
    const parts = [];
    for (const part of (target.startsWith('/') ? target : source.slice(0, source.lastIndexOf('/') + 1) + target).split('/')) {
      if (part === '..') parts.pop(); else if (part && part !== '.') parts.push(part);
    }
    return parts.join('/');
  };
  const partTypes = new Map(), defaults = new Map(), riskyParts = new Set();
  const types = names.includes('[Content_Types].xml') ? readPart('[Content_Types].xml') : '';
  for (const tag of tags(types, 'Default')) defaults.set(attr(tag, 'Extension').toLowerCase(), attr(tag, 'ContentType'));
  for (const tag of tags(types, 'Override')) {
    const part = resolve('', attr(tag, 'PartName')), type = attr(tag, 'ContentType');
    partTypes.set(part, type);
  }
  const contentType = part => partTypes.get(part) || defaults.get((part.match(/\.([^/.]+)$/) || [])[1]?.toLowerCase()) || '';
  for (const part of new Set([...names, ...partTypes.keys()])) {
    const type = contentType(part);
    if (/(?:wordprocessingml\.(?:footnotes|endnotes|comments)|spreadsheetml\.worksheet)\+xml$/.test(type)) riskyParts.add(part);
  }
  const relationships = [], objectParts = new Set();
  // Read all small relationship parts before any object XML: ZIP order cannot
  // make a large body hide a known lossy story or a nonstandard worksheet path.
  for (const name of names.filter(name => name.endsWith('.rels'))) {
    const source = name === '_rels/.rels' ? '' : name.replace(/(^|\/)_rels\/([^/]+)\.rels$/, '$1$2');
    for (const tag of tags(readPart(name), 'Relationship')) {
      if (/^External$/i.test(attr(tag, 'TargetMode'))) continue;
      const type = attr(tag, 'Type'), target = resolve(source, attr(tag, 'Target'));
      if (/\/(footnotes|endnotes|comments|worksheet)$/.test(type)) riskyParts.add(target);
      if (/\/(package|oleObject)$/.test(type)) relationships.push({ source, target });
    }
  }
  for (const { source, target } of relationships) {
    if (riskyParts.has(source) || /^(word\/(footnotes|endnotes|comments)\.xml|xl\/worksheets\/[^/]+\.xml)$/.test(source)) return 'embedded';
    const type = contentType(target);
    const affected = /\.(docx|docm|dotx|dotm|xlsx|xlsm|xltx|xltm)$/i.test(target) || /(?:wordprocessingml|spreadsheetml)\.|vnd\.ms-(?:word|excel)\./i.test(type);
    const chart = /\/charts\//.test(source) || /drawingml\.chart\+xml$/.test(contentType(source));
    if (allEmbedded && affected && !chart) return 'embedded';
    if (/^word\/[^/]+\.xml$/.test(source)) objectParts.add(source);
  }
  for (const name of objectParts) {
    if (!names.includes(name)) continue;
    const xml = readPart(name);
    let groupDepth = 0;
    for (const tag of xml.match(/<\/?(?:[^\s<>:/]+:)?(?:group|wgp|wpc|OLEObject)\b[^>]*>/g) || []) {
      if (/<\/?(?:[^\s<>:/]+:)?OLEObject\b/.test(tag)) { if (groupDepth) return 'embedded'; }
      else if (/<\/(?:[^\s<>:/]+:)?(?:group|wgp|wpc)\b/.test(tag)) groupDepth--;
      else if (!/\/\s*>$/.test(tag)) groupDepth++;
    }
    const objects = xml.match(/<(?:[^\s<>:/]+:)?object\b[^>]*>[\s\S]*?<\/(?:[^\s<>:/]+:)?object>/g) || [];
    if (objects.some(object => /<(?:[^\s<>:/]+:)?OLEObject\b/.test(object) && !/<(?:[^\s<>:/]+:)?imagedata\b/.test(object))) return 'embedded';
  }
  return '';
}

function embeddedOfficeReadOnlyReason(url) {
  const allEmbedded = !prepareEmbeddedOfficeImports();
  let zip;
  try {
    zip = css.packages.zip.ZipFileAccess.createWithURL(context, url);
    const names = Array.from(zip.getElementNames());
    if (names.length > 20000) throw new Error('package inspection entry limit');
    const deadline = Date.now() + 1500;
    let total = 0;
    return inspectEmbeddedOfficeParts(names, function (name) {
      if (Date.now() > deadline) throw new Error('package inspection time limit');
      let stream, text = '';
      try {
        stream = zip.getByName(name);
        for (;;) {
          const bytes = {}, n = stream.readBytes(bytes, 65536);
          if (!(n > 0)) break;
          total += n;
          if (total > 16 * 1024 * 1024 || Date.now() > deadline) throw new Error('package inspection limit');
          for (const b of bytes.val) text += String.fromCharCode(b & 255);
        }
        return text;
      } finally { if (stream) try { stream.closeInput(); } catch (e) {} releaseUno(stream); }
    }, allEmbedded);
  } catch (e) {
    // Inspection is best-effort: a damaged/large package keeps the existing open
    // behavior, with a diagnostic. It is never presented as verified preservation.
    log('Embedded Office inspection skipped: ' + errStr(e));
    return '';
  } finally { releaseUno(zip); }
}

// §0.2 anchors: a bookmark spanning a text range is a STABLE location handle that
// moves with edits — the model-native replacement for fragile integer offsets.
const ANCHOR_PREFIX = '__ai_anchor_';
const anchorTexts = new Map();
function anchorBookmark(range) {
  const name = ANCHOR_PREFIX + (++anchorSeq);
  const bm = xModel.createInstance('com.sun.star.text.Bookmark');
  bm.setName(name);
  // 与 insertTextAtCursor 同一条纪律（dev-board#627）：书签必须插进 range 自己所属的
  // XText。正文 XText 只接受属于自己的区间，range 在表格单元格（或页眉/脚注等别的
  // story）里时 body.insertTextContent(range,…) 抛 RuntimeException，find_text_locations
  // 的 anchorId 就成了 null，AI 的 set_selection / replace_at_position 在表格里够不着。
  const owner = range.getText();
  try { owner.insertTextContent(range, bm, true); } // bAbsorb: bookmark spans the range
  finally { releaseUno(owner); }
  // 必须回读引擎真正给的名字，不能把「申请的名字」当成「拿到的名字」（dev-board#788）：
  // 文档里已存在同名书签时 LO 不报错，而是**静默改名**（zh-CN 引擎实测改成
  // 「__ai_anchor_1 副本 1」），此时 anchorRange('__ai_anchor_1') 解析到的是那个**旧**
  // 书签——find 报对了位置，紧接着的 set_selection / replace_at_position 却落在别处。
  // 同名从哪来：锚点书签会跟着 docx 存盘（书签经 export/load 往返存活），而 anchorSeq
  // 是 worker 级计数器、每开一个 webview 都从 0 重来。下面 dropAiAnchors() 在换文档时
  // 清掉陈旧锚点是主闸，这里的回读是第二道闸。
  const real = String(bm.getName() || name);
  releaseUno(bm); // only this handle: the bookmark stays in the document
  anchorTexts.set(real, range.getString());
  return real;
}
// 摘掉文档里全部 __ai_anchor_* 书签，返回摘掉的个数。锚点是一次会话内的临时定位
// 句柄（§0.2），不该留在用户的 docx 里——clear_anchors（housekeeping）与换文档
// 时的清场共用这一份。摘除与插入不同源：removeTextContent 本引擎实测容得下别的
// story 的书签（单元格锚点用正文 XText 照样摘得掉，table-retype 的锚点组守着）。
function dropAiAnchors() {
  anchorTexts.clear();
  pointerAnchorName = null;
  const bms = xModel.getBookmarks();
  const names = (bms.getElementNames && bms.getElementNames()) || [];
  const xText = xModel.getText();
  let n = 0;
  for (let i = 0; i < names.length; i++) {
    if (names[i].indexOf(ANCHOR_PREFIX) === 0) {
      try { xText.removeTextContent(bms.getByName(names[i])); n++; } catch (e) {}
    }
  }
  return n;
}
// 导出期间把 __ai_anchor_* 书签摘下、存完按原名原区间挂回（dev-board#2194）：用户的文件
// （自动保存、另存副本、比对导出都走 export_document）里一个都不留，活文档照旧有，同一会话后续回合的锚点仍然有效。
// 区间靠摘前建的文字光标记住（光标不依附书签）；不进撤销栈、不记修订，modified 由导出方复原。
function withoutAiAnchors(fn) {
  if (!isWriterDoc()) return fn();
  settleFieldTexts();
  const bms = xModel.getBookmarks();
  const names = ((bms.getElementNames && bms.getElementNames()) || []).filter(n => String(n).indexOf(ANCHOR_PREFIX) === 0);
  if (!names.length) return fn();
  const undo = xModel.getUndoManager(), ownsUndoLock = !undo.isLocked();
  let recording = false;
  try { recording = !!xModel.getPropertyValue('RecordChanges'); } catch (e) {}
  if (ownsUndoLock) undo.lock();
  const lifted = [];
  try {
    if (recording) xModel.setPropertyValue('RecordChanges', false);
    const body = xModel.getText();
    for (const name of names) {
      const bm = bms.getByName(name), anchor = bm.getAnchor(), owner = anchor.getText();
      lifted.push({ name: String(name), owner: owner, cursor: owner.createTextCursorByRange(anchor) });
      body.removeTextContent(bm);
      releaseUno(bm, anchor);
    }
    return fn();
  } finally {
    for (const it of lifted) {
      try {
        const bm = xModel.createInstance('com.sun.star.text.Bookmark');
        bm.setName(it.name);
        it.owner.insertTextContent(it.cursor, bm, true);
        if (String(bm.getName()) !== it.name) anchorTexts.delete(it.name);
        releaseUno(bm);
      } catch (e) { anchorTexts.delete(it.name); }
      releaseUno(it.cursor, it.owner);
    }
    try { if (recording) xModel.setPropertyValue('RecordChanges', true); } catch (e) {}
    if (ownsUndoLock) undo.unlock();
  }
}
function anchorRange(name) {
  const bms = xModel.getBookmarks();
  if (!bms.hasByName(name)) return null;
  return bms.getByName(name).getAnchor(); // XTextRange
}
// 发送时给「指哪儿」挂的锚点（get_ai_pointer）。每条消息都会走一次，不能留下副作用：
// 不标脏（否则每发一条消息都触发一次整篇导出+上传）、不进撤销栈（否则用户 Ctrl+Z
// 先撤掉一个看不见的书签）；同时只保留最近一个，旧的先摘掉，不在文档里越积越多。
let pointerAnchorName = null;
function silentPointerAnchor(range) {
  const undo = xModel.getUndoManager(), ownsUndoLock = !undo.isLocked();
  if (ownsUndoLock) undo.lock();
  try {
    return withViewOnlyChange(function () {
      if (pointerAnchorName) {
        try {
          const bms = xModel.getBookmarks();
          if (bms.hasByName(pointerAnchorName)) xModel.getText().removeTextContent(bms.getByName(pointerAnchorName));
        } catch (e) { /* 已随编辑消失 */ }
        anchorTexts.delete(pointerAnchorName);
        pointerAnchorName = null;
      }
      return (pointerAnchorName = anchorBookmark(range));
    });
  } finally {
    if (ownsUndoLock) undo.unlock();
  }
}
// Compare in the final-text view immediately before selecting/writing. Unrelated
// edits may move a bookmark without invalidating its unchanged target text.
function anchorEditError(name, range) {
  if (!String(name).startsWith(ANCHOR_PREFIX)) return null;
  // the anchor's text was recorded as final text; with the deletions hidden in the layout only (dev-board#2305's write
  // route, the user's Final view) the range's own string still holds them
  if (!anchorTexts.has(String(name)) || shownString(range) !== anchorTexts.get(String(name))) {
    return '锚点原文已变化或失效，未执行编辑；请重新 doc_find_text 核对上下文后再试';
  }
  return null;
}
// 模型常把锚点之外的原文也写进 newText：锚点只覆盖「第三条」，newText 却是整段条文。
// 替换照样成功，同段那几句原文就出现两遍，模型再 undo、重找、重替换，空转到 19 轮
// （eval 2026-11-11 g16「删除第三条」、s01）。写之前拦下：newText 里有至少 6 个非空白字的
// 片段在同段锚点前后原样出现、却不在锚点原文里，就退回并说明锚点覆盖的范围。
const ECHO_MIN_CHARS = 6;
function outsideAnchorEcho(anchorText, before, after, newText) {
  const t = String(newText || ''), a = String(anchorText || '');
  if (t.replace(/\s/g, '').length < ECHO_MIN_CHARS) return null;
  // 单段 newText 只比同一段（contextAround 跨段带 \n）；newText 自带换行 = 要写多段，
  // 前后相邻段也比（g19：把刚插入的下一段又拼进锚点替换）
  const multi = /[\r\n]/.test(t);
  const sides = multi ? [String(before || ''), String(after || '')]
    : [String(before || '').split(/[\r\n]/).pop(), String(after || '').split(/[\r\n]/)[0]];
  let best = '';
  for (const c of sides) {
    // 最长公共子串 DP；某格最长串若在锚点原文里，它的后缀也都在，故每格只查最长串
    let prev = new Array(c.length + 1).fill(0);
    for (let i = 1; i <= t.length; i++) {
      const cur = new Array(c.length + 1).fill(0);
      for (let j = 1; j <= c.length; j++) {
        if (t[i - 1] !== c[j - 1]) continue;
        const len = cur[j] = prev[j - 1] + 1;
        if (len <= best.length) continue;
        const sub = t.slice(i - len, i);
        if (sub.replace(/\s/g, '').length >= ECHO_MIN_CHARS && a.indexOf(sub) < 0) best = sub;
      }
      prev = cur;
    }
  }
  return best ? best.trim() : null;
}
// paragraph（锚点所在段全文）不长时直接给出整段查找词：复测里模型被退回后按句拆删，
// 多花 3–5 轮（g16 2026-11-11 第二轮复测）
function echoEditError(anchorText, echo, paragraph) {
  const clip = s => (s.length > 30 ? s.slice(0, 30) + '…' : s);
  const para = String(paragraph || '').trim();
  const how = para && para.length <= 120 && para.indexOf('"') < 0
    ? '要改写或删除这一整段：先 doc_find_text(keyword="' + para + '") 取覆盖整段的 anchorId，再一次替换（删除传 newText=""），不要逐句拆开删。'
    : '要改写或删除整句/整段，先 doc_find_text 查完整原句/原段取得覆盖它的 anchorId，再替换（删除传 newText=""）。';
  return '未执行编辑：newText 里的「' + clip(echo) + '」在锚点之外本来就有，锚点只覆盖「' + clip(String(anchorText)) +
    '」，照此替换这段文字会重复出现。newText 只写锚点文字本身的新版本；' + how;
}
// ---- EvidenceLink 书签原语 helpers（dev-board#103）-----------------------------
function bmFail(msg) { return { success: false, error: msg, message: msg }; }
// 当前选区的第一个 range（无选区 → null）。
function selectionRange() {
  const sel = ctrl.getSelection();
  let range = null;
  try { if (sel && typeof sel.getByIndex === 'function' && sel.getCount() > 0) range = sel.getByIndex(0); } catch (e) {}
  return range;
}
// 从 range 所在段落向前找标题链：OutlineLevel 1..6，每级只取最近的一个，直到
// 遇到 1 级或文首。返回 {chain:[{level,text}], paragraphIndex}；定位不到（跨
// story 比较抛异常、表格单元格等）时 chain 为空、paragraphIndex -1。
function headingChainOf(range) {
  const chain = [];
  let seen = 99;
  try {
    const body = xModel.getText(); // XTextRangeCompare
    const paras = [];
    eachParagraph(function (el) { paras.push(el); return false; });
    const start = range.getStart();
    let idx = -1;
    for (let i = 0; i < paras.length; i++) {
      if (body.compareRegionStarts(paras[i].getStart(), start) >= 0 && body.compareRegionEnds(paras[i].getEnd(), start) <= 0) { idx = i; break; }
    }
    if (idx < 0) return { chain: [], paragraphIndex: -1 };
    for (let i = idx; i >= 0 && seen > 1; i--) {
      let lvl = 0;
      try { lvl = Number(paras[i].getPropertyValue('OutlineLevel')) || 0; } catch (e) {}
      if (lvl > 0 && lvl < seen) { chain.unshift({ level: lvl, text: (paras[i].getString() || '').trim().slice(0, 200) }); seen = lvl; }
    }
    return { chain: chain, paragraphIndex: idx };
  } catch (e) { return { chain: [], paragraphIndex: -1 }; }
}

// #104 variable fields: a NAMED bookmark spanning the inserted value marks a
// "document field" bound to a (scope, varName) variable — the WPS 域 semantics
// VariablePanel expects, on LibreOffice. The binding is encoded in the bookmark
// NAME (scope + hex-encoded UTF-8 varName, name-safe chars only) so it survives
// a docx save/reload — bookmarks round-trip through OOXML; no custom XML part
// needed. (Word caps bookmark names at 40 chars, so a long CJK varName may get
// mangled if the file is edited in Word itself; LibreOffice round-trips it.)
const VAR_FIELD_PREFIX = '__ai_var_';
let varFieldSeq = 0;
function hexUtf8(s) {
  const bytes = unescape(encodeURIComponent(String(s))); // UTF-8 byte string
  let out = '';
  for (let i = 0; i < bytes.length; i++) out += ('0' + bytes.charCodeAt(i).toString(16)).slice(-2);
  return out;
}
function unhexUtf8(h) {
  let bytes = '';
  for (let i = 0; i + 1 < h.length; i += 2) bytes += String.fromCharCode(parseInt(h.substr(i, 2), 16));
  try { return decodeURIComponent(escape(bytes)); } catch (e) { return bytes; }
}
function newVarFieldName(scope, varName) {
  const bms = xModel.getBookmarks();
  let name;
  do { name = VAR_FIELD_PREFIX + scope + '_' + hexUtf8(varName) + '_' + (++varFieldSeq); }
  while (bms.hasByName(name)); // seq resets per session; skip names already in the doc
  return name;
}
function parseVarFieldName(name) {
  if (String(name).indexOf(VAR_FIELD_PREFIX) !== 0) return null;
  const parts = String(name).slice(VAR_FIELD_PREFIX.length).split('_'); // [scope, hex, seq]
  if (parts.length !== 3 || !parts[0]) return null;
  return { scope: parts[0], varName: unhexUtf8(parts[1]) };
}

// ---- 拟人式原语 helpers（感知/验证回路） ------------------------------------
// Context around a range: the chars immediately before/after, read via a text
// cursor spawned FROM THE RANGE'S OWN XText (so matches inside table cells /
// frames read their local story, not the body text). This is what lets the AI
// tell five identical "甲方" hits apart — the WPS-era failure mode.
function contextAround(range, radius) {
  const n = Math.max(1, Math.min(Number(radius) || 50, 200));
  const out = { before: '', after: '' };
  let t = null, s0 = null, e0 = null, b = null, a = null;
  try {
    t = range.getText();
    s0 = range.getStart();
    b = t.createTextCursorByRange(s0);
    b.goLeft(n, true);
    out.before = shownString(b);   // dev-board#2305: final text under layout hiding
    e0 = range.getEnd();
    a = t.createTextCursorByRange(e0);
    a.goRight(n, true);
    out.after = shownString(a);
  } catch (e) { out.ctxErr = errStr(e); }
  finally { releaseUno(b, a, s0, e0, t); } // a live cursor is a mark the engine updates on every later edit (dev-board#2166)
  return out;
}
// The paragraph text enclosing a range (start point), for match disambiguation
// and post-edit verification. XParagraphCursor via createTextCursorByRange.
function paragraphTextOf(range) {
  let t = null, s0 = null, cur = null;
  try {
    t = range.getText();
    s0 = range.getStart();
    cur = t.createTextCursorByRange(s0);
    cur.gotoStartOfParagraph(false);
    cur.gotoEndOfParagraph(true);
    return cur.getString();
  } catch (e) { return null; }
  finally { releaseUno(cur, s0, t); }
}
// dev-board#2305: the paragraph's final text for a write's read-back. With the deletions hidden in the layout only (the
// user's Final view, or an AI write on the intact-model route) the model string still holds them, deleted words included.
function finalParagraphTextOf(range) {
  if (!layoutHidesChanges()) return paragraphTextOf(range);
  let t = null, s0 = null, cur = null;
  try {
    t = range.getText();
    s0 = range.getStart();
    cur = t.createTextCursorByRange(s0);
    cur.gotoStartOfParagraph(false);
    cur.gotoEndOfParagraph(true);
    return shownString(cur);
  } catch (e) { return null; }
  finally { releaseUno(cur, s0, t); }
}
// Keep the rendered list label separate from text: all text offsets remain UTF-16
// offsets into the unprefixed paragraph. NumberingIsNumber means a label is shown,
// including bullets; it does not distinguish numeric lists from bullet lists.
function paragraphNumberingOf(paragraph) {
  try {
    const label = paragraph.getPropertyValue('ListLabelString');
    const listId = paragraph.getPropertyValue('ListId');
    const level = paragraph.getPropertyValue('NumberingLevel');
    const hasLabel = paragraph.getPropertyValue('NumberingIsNumber');
    if (typeof label === 'string' && typeof listId === 'string' && Number.isInteger(level)
      && (hasLabel == null || typeof hasLabel === 'boolean')) {
      return { available: true, label: label, listId: listId, level: level, hasLabel: hasLabel == null ? null : hasLabel };
    }
  } catch (e) {}
  // Unavailable properties must never look like a confirmed unnumbered paragraph.
  return { available: false, label: null, listId: null, level: null, hasLabel: null };
}
// ---- 段落索引缓存（dev-board#108 G3）------------------------------------------
// 每次 get_document_text / get_paragraph 都从头枚举 900+ 段是 O(n)（150 页实测
// 2-5s/次，AI 逐页读一遍报告 = 每页付一次全扫）。这里一次枚举把每段的 XTextRange
// （段落对象本身，引擎里是带标记的活对象，内容变了它跟着变）存进数组，之后按
// 下标 O(1) 取。失效规则：(1) modified 监听器——任何文档改动都会触发，这是主闸；
// (2) 索引绑定 xModel 引用，换文档（load_document / 测试探针直接换 xModel）自然
// 重建；(3) 写原语末尾的 verifySnapshot 再补一刀。段落被删后旧对象会抛异常，
// withParaIndex 捕到就重建一次再读，仍失败才冒泡。
// tables: body-level tables as {before, name} — before = index of the body paragraph that follows the table (dev-board#2255).
const paraIndex = { model: null, ranges: null, tables: [], total: 0, revision: -1, viewKey: '', viewMode: '' };
// Bumped on every paragraph-index invalidation, view-only ones included: a sliced review read ends when it moves.
let paraIndexEpoch = 0;
// 补全只保留一个内存快照；不把临时候选变成存进 docx 的书签。
let completionSnapshot = null;
let completionSeq = 0;
// Semantic requests may outlive local candidate refreshes. They have their own
// snapshot, but share the same cursor/text checks and document revision fence.
let writingSnapshot = null;
// dev-board#2262: edit generation for save and write receipts. editGen advances on every content change (modify
// listener, end of a suspended batch, end of every AI write command); export_document reads it before storing,
// and every AI command result carries it. editSession is new for each loaded document (and each worker), so a
// number from an earlier load or engine never matches. Spurious advances are harmless: they only make a save
// prove less, never more.
let editGen = 0, editGenModel = null, editSession = '';
function editReceipt() {
  if (editGenModel !== xModel) {
    editGenModel = xModel;
    editSession = (self.crypto && typeof self.crypto.randomUUID === 'function') ? self.crypto.randomUUID()
      : Date.now().toString(36) + '-' + Math.random().toString(36).slice(2);
  }
  return { editSession: editSession, editGen: editGen };
}
// AI commands that may change the document: everything except known reads and exports.
function agentMayWrite(action) {
  return !FINAL_TEXT_READ_ACTIONS.has(action) && !/^(get_|list_|find_text|export_)/.test(action);
}
// Session-local, monotonic content generation; read-only exports do not advance it.
let reviewRevision = 0, reviewModel = null;
let viewChangeInFlight = 0;
function currentReviewRevision() {
  if (reviewModel !== xModel) { reviewModel = xModel; reviewRevision++; }
  return reviewRevision;
}
// ---- 段落索引的内存（R-086 浸泡）------------------------------------------------
// 引擎堆固定 1 GB、不能扩，而每次重建索引都要逐段 nextElement 造新代理：LibreOffice 侧每段
// 约 0.9 KB 收不回来（释放代理也收不回，重装文档也收不回，只有换引擎），zetajs 侧的代理又
// 只在 V8 GC 时才释放，这个 worker 的 JS 堆小到几乎不触发 GC。150 页合同在可见标签上每轮
// 自动保存重建两次（宿主的 __agent 读会切修订视图再切回，每次切都清索引），约 30 轮就 OOM，
// 之后每次保存都失败。所以：
//   1. 只有正文真改了（reviewRevision 前进）才重建；纯视图切换把当前索引按视图存起来，
//      切回同一视图、正文没变就原样拿回，不再枚举；
//   2. 换下来的旧索引在没有命令在途时显式释放（命令可能还拿着自己改之前取到的段落对象，
//      所以不能在失效那一刻就放）。
let retiredParaRanges = [];
const parkedParaIndexes = new Map(); // viewKey -> { model, revision, ranges }
function paraViewKey() {
  return String(readShowChanges()) + '|' + String(readShowChangesInMargin()) + '|' + (balloonModel === xModel);
}
function retireRanges(ranges) { if (ranges) retiredParaRanges.push(ranges); }
function retireParkedParaIndexes() {
  for (const parked of parkedParaIndexes.values()) retireRanges(parked.ranges);
  parkedParaIndexes.clear();
}
function releaseRetiredParaRanges() {
  if (!retiredParaRanges.length || !zetajs || typeof zetajs.release !== 'function') return;
  const lists = retiredParaRanges;
  retiredParaRanges = [];
  for (const list of lists) for (const el of list) { try { zetajs.release(el); } catch (e) { /* already gone */ } }
}
// 有没有删到段落标记的删除型修订（最终稿视图会因此合并段落）。按模型位置比较，与当前显示视图无关；
// 按（模型, 正文版本）缓存。读不准时按「有」处理——宁可多重建一次索引，也不复用可能失效的段落对象。
let spanningDeletionCache = { model: null, revision: -1, value: false };
// dev-board#2166：逐条修订扫描时拿到的 UNO 对象（修订、RedlineStart/End 区间、文本光标）要当场释放。
// 只等 JS 垃圾回收的话，worker 的 JS 堆很小、很少回收，这些对象在引擎里一直挂着（区间=书签，光标=
// 注册在文档上的游标）；最终稿视图下每次编辑引擎都要逐个照顾它们。每次导出（自动保存）扫一遍就多挂
// 上千个，实测每多 4 次自动保存，一次退格就慢约 80 ms，一个会话下来单键超过 1 s。
function releaseUno() {
  if (!zetajs || typeof zetajs.release !== 'function') return;
  for (let i = 0; i < arguments.length; i++) { const o = arguments[i]; if (o) { try { zetajs.release(o); } catch (e) { /* already gone */ } } }
}
function hasParagraphSpanningDeletion() {
  if (spanningDeletionCache.model === xModel && spanningDeletionCache.revision === reviewRevision) return spanningDeletionCache.value;
  let value = false;
  try {
    const body = xModel.getText();
    const spans = function (from, to) {
      const c = body.createTextCursorByRange(from);
      try {
        c.gotoEndOfParagraph(false);
        return body.compareRegionStarts(c, to) === 1; // 本段段尾在另一端之前 = 跨过了段落标记
      } finally { releaseUno(c); }
    };
    // Final/Margin view hide a deleted paragraph mark by really joining the two paragraphs, so the position check
    // sees one paragraph there. In those views the redline carries its hidden text instead: a deleted mark shows up as
    // a second paragraph in it. null = no hidden text (inline view): use the position check; a failed read counts as
    // yes, like every unreliable read here (dev-board#2169).
    const hiddenSpans = function (r) {
      let t = null, ten = null, first = null, second = null;
      try {
        t = r.getPropertyValue('RedlineText');
        if (!t) return null;
        ten = t.createEnumeration();
        if (ten.hasMoreElements()) first = ten.nextElement();
        if (ten.hasMoreElements()) second = ten.nextElement();
        return !!second;
      } catch (e) { return true; } finally { releaseUno(second, first, ten, t); }
    };
    const en = xModel.getRedlines().createEnumeration();
    try {
      while (!value && en.hasMoreElements()) {
        const r = en.nextElement();
        let rs = null, re = null;
        try {
          let type = '';
          try { type = String(r.getPropertyValue('RedlineType') || ''); } catch (e) { value = true; break; }
          if (type !== 'Delete') continue;
          const hidden = hiddenSpans(r);
          if (hidden !== null) { value = hidden; continue; }
          rs = r.getPropertyValue('RedlineStart'); re = r.getPropertyValue('RedlineEnd');
          if (!rs || !re) continue;
          try { value = spans(rs, re) || spans(re, rs); }
          catch (e) { /* 不在正文（表格、脚注、页眉页脚）：不影响正文段落索引 */ }
        } finally { releaseUno(r, rs, re); }
      }
    } finally { releaseUno(en); }
  } catch (e) { value = true; }
  spanningDeletionCache = { model: xModel, revision: reviewRevision, value: value };
  return value;
}
// 台账 B11：在一段之内打字（光标塌陷、不含换行/Markdown 标记）不改段落结构——缓存的段落对象是活的、
// 跟着内容走，索引照样可用。只前进正文版本号（补全令牌、宿主的版本围栏照常失效），不重建索引：
// 重建 1800 段要半秒，期间 office 线程被占住，律师打的字排在后面上屏。
let textOnlyEditDepth = 0;
// dev-board#2169 (c1): a collapsed Backspace/Delete inside one body paragraph changes no paragraph structure, so,
// like a typed run, it keeps the paragraph index (one rebuild is ~450 ms at 1,500 paragraphs and the first reader
// after every key paid it). Model-based, never view-based: in Final view a caret that looks mid-paragraph can sit at
// the model start of a paragraph whose previous mark is a hidden tracked deletion; isStartOfParagraph sees the model
// and keeps the full path. Selections, paragraph starts (Backspace) and ends (Delete, also before a table), and
// anything outside the body text (cells, headers, footnotes) keep the full invalidation.
function inParagraphDelete(forward) {
  if (!isWriterDoc()) return false;
  let body = null, bodyStart = null, c = null;
  try {
    const vc = ctrl.getViewCursor();
    if (!vc.isCollapsed()) return false;
    body = xModel.getText(); bodyStart = body.getStart();
    try { body.compareRegionStarts(bodyStart, vc); } catch (e) { return false; }   // another story
    try { if (vc.getPropertyValue('Cell')) return false; } catch (e) { /* no cell property: body text */ }
    c = body.createTextCursorByRange(vc);
    if (forward ? c.isEndOfParagraph() : c.isStartOfParagraph()) return false;
    if (!layoutHidesChanges()) return true;
    // Final view: a hidden deletion at the edge is in the model but not in the key's way; only a shown character counts
    if (forward) c.gotoEndOfParagraph(true); else c.gotoStartOfParagraph(true);
    return shownString(c).length > 0;
  } catch (e) { return false; }
  finally { releaseUno(c, bodyStart, body); }
}
// Final/Margin view join the two paragraphs around a deleted paragraph mark; a new tracked deletion then leaves the
// joined paragraph's cached object reading '' (typed text does not; e2e final-view-delete-index). Such an index is
// dropped before the delete and the next reader rebuilds it. Neither the key nor the index build scans the redlines
// (~850 ms at 1,000 tracked changes, dev-board#2166): they use the cached answer, and an unknown one counts as joined,
// which is master's behaviour (drop the index). View changes and exports refresh the cache; Enter and deletions
// inside one paragraph carry it (spanningKeepDepth).
function knownSpanningOrYes() {
  return spanningDeletionCache.model === xModel && spanningDeletionCache.revision === reviewRevision ? spanningDeletionCache.value : true;
}
function deleteKey(forward, dispatch, anyStory) {
  if (untrackedFinal()) { const shown = deleteShownAtCaret(forward); if (shown) return shown; }
  const inPara = inParagraphDelete(forward);
  if (inPara && paraIndex.ranges && paraIndex.model === xModel && paraIndex.viewMode !== 'all' && knownSpanningOrYes()) {
    retireRanges(paraIndex.ranges); paraIndex.ranges = null; paraIndex.total = 0; paraIndex.model = null;
  }
  const target = charBeforeHiddenMark(forward);
  if (target) {
    try { deleteInline(target, function () { textOnlyIf(inPara, dispatch); }); }
    finally { releaseUno(target.range); }
  } else if (!ctrl.getViewCursor().isCollapsed()) return acrossHiddenMark(function () { textOnlyIf(inPara, dispatch); }, '删除', anyStory);
  else textOnlyIf(inPara, dispatch);
}
// dev-board#2237 (review of #2320): with changes NOT recorded, the user's Final view still holds another lawyer's
// deletions in the model; only the layout hides them. The engine's Backspace, Delete, cut, typing over and paste delete
// the model range, so hidden text inside the selection, or the hidden text a key steps over, left the file for good.
// There only the text shown is deleted: the pieces of the selection between hidden deletions (shown paragraph marks
// included), or the one shown character the key means. With changes recorded the engine keeps them (a tracked deletion
// over another lawyer's deletion leaves it as it is).
function untrackedFinal() { return isWriterDoc() && layoutHidesChanges() && !recordChangesOn(); }
// The hidden deletions in `range`: [start, end] positions (null where the range begins or ends inside one), or null when
// the range holds none or cannot be read.
function hiddenSpans(range) {
  let body = null, c = null, paras = null;
  const spans = [];
  try {
    body = range.getText(); c = body.createTextCursorByRange(range);
    paras = c.createEnumeration();
    while (paras.hasMoreElements()) {
      let para = null, portions = null;
      try {
        para = paras.nextElement();
        if (!para.supportsService('com.sun.star.text.Paragraph')) continue;
        portions = para.createEnumeration();
        while (portions.hasMoreElements()) {
          const t = portions.nextElement();
          try {
            if (String(t.getPropertyValue('TextPortionType')) !== 'Redline' || String(t.getPropertyValue('RedlineType')) !== 'Delete') continue;
            if (t.getPropertyValue('IsStart')) spans.push([t.getStart(), null]);
            else if (spans.length && !spans[spans.length - 1][1]) spans[spans.length - 1][1] = t.getStart();
            else spans.push([null, t.getStart()]);   // the range begins inside this deletion
          } finally { releaseUno(t); }
        }
      } finally { releaseUno(portions, para); }
    }
    if (!spans.length) return null;
    return spans;
  } catch (e) { spans.forEach(function (x) { releaseUno(x[0], x[1]); }); return null; }
  finally { releaseUno(paras, c, body); }
}
// Deletes the text of `range` outside the hidden deletions, last piece first. false: none in it (the caller deletes).
function deleteShownOnly(range) {
  const spans = hiddenSpans(range);
  if (!spans) return false;
  return inUndoStep('删除', function () { deleteBetween(range, spans); return true; });
}
function deleteBetween(range, spans) {
  const body = range.getText(), cuts = [];
  try {
    const edges = [range.getStart()];
    spans.forEach(function (x) { edges.push(x[0], x[1]); });
    edges.push(range.getEnd());
    for (let i = 0; i < edges.length; i += 2) cuts.push(edges[i] && edges[i + 1] ? [body.createTextCursorByRange(edges[i]), body.createTextCursorByRange(edges[i + 1])] : null);
    releaseUno.apply(null, edges);
    for (let i = cuts.length - 1; i >= 0; i--) {
      if (!cuts[i]) continue;
      const c = body.createTextCursorByRange(cuts[i][0]);
      try { c.gotoRange(cuts[i][1], true); if (String(c.getString())) c.setString(''); } finally { releaseUno(c); }
    }
  } finally { cuts.forEach(function (x) { if (x) releaseUno(x[0], x[1]); }); releaseUno(body); }
}
// A key: when the character next to the caret is hidden, delete the nearest shown one instead, if nothing else shown
// (a paragraph break, a field) lies between. null: the engine's key is right (review of PR #2320, round 2).
function deleteShownAtCaret(forward) {
  const vc = ctrl.getViewCursor();
  if (!vc.isCollapsed()) {
    const cell = cellTextSelection(vc);
    try { return deleteShownOnly(cell || vc) ? { success: true } : null; } finally { releaseUno(cell); }
  }
  let body = null, next = null, rest = null, shown = null, ch = null;
  try {
    body = vc.getText();
    next = body.createTextCursorByRange(vc);
    if (!(forward ? next.goRight(1, true) : next.goLeft(1, true)) || !String(next.getString())) return null;
    const one = shownText(next);
    try { if (!one || one.text !== '') return null; } finally { if (one) releaseUno(...one.runs.map(function (r) { return r.range; })); }
    // to the paragraph edge; past it while nothing at all is shown (a hidden deleted paragraph mark), up to 20 paragraphs
    rest = body.createTextCursorByRange(vc);
    for (let n = 0; ; n++) {
      if (forward) rest.gotoEndOfParagraph(true); else rest.gotoStartOfParagraph(true);
      if (shown) releaseUno(...shown.runs.map(function (r) { return r.range; }));
      shown = shownText(rest);
      if (!shown) return null;
      if (shown.runs.length) break;
      if (shown.text !== '' || n >= 20 || !(forward ? rest.goRight(1, true) : rest.goLeft(1, true))) return null;   // a shown break or field: the engine's
    }
    const run = forward ? shown.runs[0] : shown.runs[shown.runs.length - 1];
    // something shown lies between that run and the caret (a paragraph break, a field): the key means that. The engine's
    // own key would take the hidden text next to the caret, so the step past it is deleted here.
    if (forward ? run.shown !== 0 : run.shown + run.len !== shown.text.length) return deleteStepPastHidden(body, rest, vc, forward);
    ch = body.createTextCursorByRange(run.range.getStart());
    if (!forward && run.len > 1) ch.goRight(run.len - 1, false);
    ch.goRight(1, true);
    const gone = String(ch.getString());
    ch.setString('');
    if (!forward) vc.gotoRange(ch.getStart(), false);
    return { success: true, deleted: gone };
  } catch (e) { return null; }
  finally { if (shown) releaseUno(...shown.runs.map(function (r) { return r.range; })); releaseUno(ch, rest, next, body); }
}
// The one model step (a paragraph break, a field, a character) next to the hidden deletions that touch the caret, in
// `rest`, which runs from the caret over them. Deleted as it is; the hidden deletions stay. null: cannot be placed.
function deleteStepPastHidden(body, rest, vc, forward) {
  const spans = hiddenSpans(rest);
  if (!spans) return null;
  let pos = null;
  try {
    pos = body.createTextCursorByRange(vc);
    const at = function (x) { return x && body.compareRegionStarts(x, pos) === 0; };
    if (forward) {
      for (let i = 0; i < spans.length; i++) {
        if (!(at(spans[i][0]) || (i === 0 && !spans[i][0])) || !spans[i][1]) break;
        pos.gotoRange(spans[i][1], false);
      }
    } else {
      for (let i = spans.length - 1; i >= 0; i--) {
        if (!(at(spans[i][1]) || (i === spans.length - 1 && !spans[i][1])) || !spans[i][0]) break;
        pos.gotoRange(spans[i][0], false);
      }
    }
    if (body.compareRegionStarts(pos, vc) === 0) return null;   // no hidden deletion at the caret after all
    if (!(forward ? pos.goRight(1, true) : pos.goLeft(1, true))) return null;
    const gone = String(pos.getString());
    pos.setString('');
    if (!forward) vc.gotoRange(pos.getStart(), false);
    return { success: true, deleted: gone };
  } catch (e) { return null; }
  finally { spans.forEach(function (x) { releaseUno(x[0], x[1]); }); releaseUno(pos); }
}
// dev-board#2209: in Final view with changes tracked, the engine refuses a Backspace/Delete whose character sits
// before a tracked-deleted (hidden) paragraph mark in the same paragraph: nothing is marked, no error, and the caret
// still moves. Text after the hidden mark, Margin view, untracked keys and a hidden deleted word are fine.
// Such a key deletes in the inline view, where the engine takes it, and the view comes back. Final view keeps hidden
// text out of the body, so the character the key means is the one next to the caret there; the inline view puts
// deleted text (an earlier key's, or the mark) back beside the caret. So the character is selected in Final view,
// the selection is carried through the switch, and exactly that selection is deleted.
// The check reads only the text portions from that character to the paragraph end, never the document's redlines.
// A Delete redline that starts after the character and does not end there is a candidate; Final view also drops the
// end of a deletion that stops at the paragraph end, so the candidate's hidden text must hold a paragraph break.
// A selection that reaches a hidden mark goes wrong there too (QA R5, dev-board#2234): only the text after the mark is
// struck. (Margin and balloons, where it is worse, never edit in place: recordInline.) Backspace/Delete/Cut, typing over
// the selection, paste/replace and the editing tool's delete all take the same detour (acrossHiddenMark) and delete
// exactly the selected model range in the inline view; hidden text inside it is already a pending deletion and stays
// one. The view the user was in comes back.
function finalViewTracked() {
  return isWriterDoc() && recordChangesOn() && readShowChanges() === false && readShowChangesInMargin() !== true;
}
// Is the user's selection a table-cell range (a drag across cells: the engine's table cursor, not a text range)?
function tableCellSelection() {
  let sel = null;
  try {
    sel = ctrl.getSelection();
    return !!sel && typeof sel.getImplementationName === 'function' && String(sel.getImplementationName()) === 'SwXTextTableCursor';
  } catch (e) { return false; } finally { releaseUno(sel); }
}
// dev-board#2298, as in Word: an edit over a selection of table cells clears every selected cell and puts the new text
// into the first one, as one undo step. null when the selection is not a set of cells. The engine's own Delete clears
// exactly the selected cells and tracks it when changes are recorded (merged and split cells: not yet checked on the
// real engine).
function editSelectedCells(text, title) {
  if (!tableCellSelection()) return null;
  const vc = ctrl.getViewCursor();
  let sel = null, table = null, first = null, had = '';
  try {
    sel = ctrl.getSelection();
    table = vc.getPropertyValue('TextTable');
    const ends = String(sel.getRangeName()).split(':'), a = parseCellRef(ends[0]), b = parseCellRef(ends[ends.length - 1]);
    if (a && b) {   // a drag can run backwards: the first cell is still the top left one
      const rows = [];
      for (let y = Math.min(a.row, b.row); y <= Math.max(a.row, b.row); y++) {
        const row = [];
        for (let x = Math.min(a.col, b.col); x <= Math.max(a.col, b.col); x++) {
          let cell = null, all = null;
          try { cell = table.getCellByName(colLetterOf(x) + (y + 1)); } catch (e) {}
          if (!cell) continue;   // merged away
          try { all = cell.createTextCursor(); all.gotoEnd(true); row.push(shownString(all)); } finally { releaseUno(all); }
          if (first) releaseUno(cell); else first = cell;
        }
        rows.push(row.join('\t'));
      }
      had = rows.join('\n');
    }
    if (!first) first = table.getCellByName(ends[0]);   // a split cell ('A1.1.2')
  } catch (e) { first = null; } finally { releaseUno(sel, table); }
  if (!first) return { success: false, message: 'could not read the selected table cells; nothing was changed' };
  try {
    return acrossHiddenMark(function () {
      let um = null;
      try { um = xModel.getUndoManager(); um.enterUndoContext(title); } catch (e) { um = null; }
      try {
        dispatchUno('.uno:Delete');
        vc.gotoRange(first.getStart(), false);
        if (text) insertTextAtCursor(vc, text);
        vc.collapseToEnd();
      } finally { if (um) { try { um.leaveUndoContext(); } catch (e) {} } }
      return { success: true, text: text, deletedText: had };
    }, title, true);
  } finally { releaseUno(first); }
}
// Text selected inside ONE table cell, as the controller's range (caller releases it). There the view cursor reads ''
// although text is selected (engine fact, dev-board#2268), so selection edits that go through it see nothing. null in
// body text, with nothing selected, or across cells: those keep the view cursor.
function cellTextSelection(vc) {
  try {
    if (vc.isCollapsed() || String(vc.getString() || '') !== '' || !vc.getPropertyValue('Cell') || tableCellSelection()) return null;
  } catch (e) { return null; }
  const r = selectionRange();
  try { if (r && String(r.getString() || '') !== '') return r; } catch (e) {}
  releaseUno(r);
  return null;
}
// Does the document hold any tracked deletion? Read only on the refusal path (a selection across table cells), so a
// clean table is edited as before (E review of #2299). Unreadable counts as yes.
function anyDeleteRedline() {
  let en = null;
  try {
    en = xModel.getRedlines().createEnumeration();
    while (en.hasMoreElements()) {
      const r = en.nextElement();
      try { if (String(r.getPropertyValue('RedlineType')) === 'Delete') return true; }
      catch (e) { return true; } finally { releaseUno(r); }
    }
    return false;
  } catch (e) { return true; } finally { releaseUno(en); }
}
function charBeforeHiddenMark(forward) {
  if (!finalViewTracked()) return null;
  let body = null, c = null, cStart = null, keep = false;
  try {
    const vc = ctrl.getViewCursor();
    if (!vc.isCollapsed()) return null;
    try { if (vc.getPropertyValue('Cell')) return null; } catch (e) { /* no cell property: body text */ }
    body = xModel.getText();
    c = body.createTextCursorByRange(vc);
    if (forward ? c.isEndOfParagraph() : c.isStartOfParagraph()) return null;   // a paragraph join: the engine takes it
    if (!(forward ? c.goRight(1, true) : c.goLeft(1, true))) return null;
    const ch = String(c.getString());
    if (ch.length !== 1) return null;
    cStart = c.getStart();
    if (!hiddenMarkAfter(body, cStart)) return null;
    keep = true;
    return { range: c, ch: ch, forward: forward };
  } catch (e) { return null; }   // another story or unreadable: leave the key to the engine
  finally { releaseUno(cStart, body); if (!keep) releaseUno(c); }
}
// anyStory (paste/replace, cut, AI selection and range edits, db#2259): the selection's own text, so a selection
// inside one table cell, header/footer, footnote or frame is gated too; one across table cells is refused
// ({ refuse }). Without it (keys, typing over a selection): body text outside tables only, as before.
function selectionBeforeHiddenMark(forward, anyStory) {
  if (!finalViewTracked()) return null;
  let body = null, c = null, cStart = null, cEnd = null, keep = false, inCell = false;
  try {
    const vc = ctrl.getViewCursor();
    if (vc.isCollapsed()) return null;
    try { inCell = !!vc.getPropertyValue('Cell'); } catch (e) { /* no cell property: body text */ }
    if (inCell && !anyStory) return null;
    // across table cells (a table-cell selection): refused when the document holds a deletion (db#2259)
    if (inCell && tableCellSelection()) return anyDeleteRedline() ? { refuse: true } : null;
    body = anyStory ? vc.getText() : xModel.getText();
    try { c = body.createTextCursorByRange(vc); }
    catch (e) { if (inCell && anyDeleteRedline()) return { refuse: true }; throw e; }   // the selection leaves its cell
    cStart = c.getStart(); cEnd = c.getEnd();
    if (!hiddenMarkAfter(body, cStart, cEnd, true, SELECTION_SCAN_PARAS)) return null;
    keep = true;
    return { range: c, ch: null, forward: forward };
  } catch (e) { return null; }
  finally { releaseUno(cEnd, cStart, body); if (!keep) releaseUno(c); }
}
// Is there a hidden deleted paragraph mark after `start`, up to the end of the paragraph holding `end` (or `start`)?
// Reads only the text portions of those (hidden-view) paragraphs. A key's character must come before the mark (a
// deletion starting at the caret is the engine's); a selection may start right at it (Shift+Right from the join), and
// any deletion whose hidden text holds a break is enough. In Final view the detour is correct for any selection and
// costs only the view switch, so a selection over more than SELECTION_SCAN_PARAS paragraphs takes it without reading
// them all.
const SELECTION_SCAN_PARAS = 40;
function hiddenMarkAfter(body, start, end, selection, cap) {
  let rest = null, paras = null;
  try {
    rest = body.createTextCursorByRange(start);
    if (end) rest.gotoRange(end, true);
    rest.gotoEndOfParagraph(true);
    paras = rest.createEnumeration();
    const open = {};
    let seen = 0, n = 0;
    while (paras.hasMoreElements()) {
      let para = null, portions = null;
      try {
        para = paras.nextElement();
        if (!para.supportsService('com.sun.star.text.Paragraph')) continue;
        if (cap && ++n > cap) return true;
        portions = para.createEnumeration();
        while (portions.hasMoreElements()) {
          const t = portions.nextElement();
          try {
            const type = String(t.getPropertyValue('TextPortionType'));
            if (type === 'Text') { if (!selection) seen += String(t.getString()).length; continue; }   // a selection counts from seen=0
            if (type !== 'Redline' || String(t.getPropertyValue('RedlineType')) !== 'Delete') continue;
            const id = String(t.getPropertyValue('RedlineIdentifier'));
            if (!t.getPropertyValue('IsStart')) { delete open[id]; continue; }
            if (selection) { if (hiddenTextHoldsBreak(t)) return true; continue; }
            if (seen > 0) open[id] = hiddenTextHoldsBreak(t);
          } finally { releaseUno(t); }
        }
      } finally { releaseUno(portions, para); }
    }
    for (const k in open) if (open[k]) return true;
    return false;
  } finally { releaseUno(paras, rest); }
}
// Runs a selection edit (fn) safely when the selection reaches a hidden deleted mark in the worker's own final-text view:
// in the inline view (deleteInline); else as is. Margin/balloons never get here with changes recorded: the whole command
// runs outside them (recordInline). fn(true) = detoured: the selection was re-selected in the inline view, so fn must
// work on the view cursor, not on a range taken before.
function acrossHiddenMark(fn, title, anyStory) {
  const target = selectionBeforeHiddenMark(false, anyStory);
  if (!target) return fn();
  if (target.refuse) return { success: false, code: 'EDIT_SPANS_CELLS', message: CELLS_REFUSED };   // host: editor.inputErrors
  try { return deleteInline(target, function () { return fn(true); }, title); }
  finally { releaseUno(target.range); }
}
const CELLS_REFUSED = 'the selection spans table cells while another reviewer\'s deletions are hidden; nothing was changed. Edit one cell at a time, or switch to the Inline markup view';
// Writes newText over `range` as tracked edits (the commands that edit a found range: anchor replace, find/replace,
// match delete, paragraph rewrite, review edit, table cell). In the final-text view another reviewer's hidden deletion
// is invisible, so a found range can run across it, and a plain range write there drops it from the file (QA AI-3:
// doc_replace_at_anchor over 仲…四 lost a paragraph-mark deletion and two word deletions; db#2234/db#2244). There the
// range is selected and written the way a selection edit is (acrossHiddenMark). Elsewhere: unchanged.
// Same test as the selection gate (selectionBeforeHiddenMark), on a range, without moving the view, in the range's own
// text (body, table cell, header/footer, footnote, frame: db#2259).
function rangeCrossesHiddenDeletion(range) {
  if (!finalViewTracked()) return false;
  let body = null, c = null, s = null, e = null;
  try {
    body = range.getText();
    c = body.createTextCursorByRange(range);
    if (c.isCollapsed()) return false;
    s = c.getStart(); e = c.getEnd();
    return !!hiddenMarkAfter(body, s, e, true, SELECTION_SCAN_PARAS);
  } catch (err) { return false; } finally { releaseUno(e, s, c, body); }
}
// asParagraphs: a line break is written as a new paragraph, as in applyMinimalRedline.
function writeRangeTracked(range, newText, title, asParagraphs) {
  // one undo step, however many pieces the minimal redline writes (dev-board#2237, review of #2320)
  const name = title || (newText ? '替换' : '删除');
  return inUndoStep(name, function () {
    return takingEmptiedComments(range, name, function () { return writeRangeTrackedStep(range, newText, title, asParagraphs); });
  });
}
// dev-board#2182, as in Word: an edit with changes NOT recorded that removes all the text of a comment removes the
// comment too, in the same undo step. The engine leaves it behind as a comment on nothing (its field character sits
// after the text, outside the selection). With changes recorded the text is only struck and the comment stays; so does
// a comment that still holds text, another reviewer's hidden deletion included.
function takingEmptiedComments(range, title, fn) {
  const fields = isWriterDoc() && !recordChangesOn() ? commentsWithTextIn(range) : [];
  if (!fields.length) return fn();
  try {
    return inUndoStep(title, function () {
      const out = fn();
      fields.forEach(function (f) {
        let anchor = null, body = null;
        try {
          anchor = f.getAnchor();   // throws when the edit took the comment itself
          if (String(anchor.getString()) === '') { body = anchor.getText(); body.removeTextContent(f); }
        } catch (e) {} finally { releaseUno(anchor, body); }
      });
      return out;
    });
  } finally { releaseUno.apply(null, fields); }
}
// The comments that start in `range` and have text, as fields the caller releases. Reads only that range's portions.
function commentsWithTextIn(range) {
  const fields = [];
  let body = null, c = null, paras = null;
  try {
    body = range.getText(); c = body.createTextCursorByRange(range);
    if (c.isCollapsed()) return fields;
    paras = c.createEnumeration();
    while (paras.hasMoreElements()) {
      let para = null, portions = null;
      try {
        para = paras.nextElement();
        if (!para.supportsService('com.sun.star.text.Paragraph')) continue;
        portions = para.createEnumeration();
        while (portions.hasMoreElements()) {
          const t = portions.nextElement();
          let f = null, anchor = null, keep = false;
          try {
            if (String(t.getPropertyValue('TextPortionType')) !== 'Annotation') continue;
            f = t.getPropertyValue('TextField'); anchor = f.getAnchor();
            keep = String(anchor.getString()) !== '';
            if (keep) fields.push(f);
          } finally { releaseUno(t, anchor); if (!keep) releaseUno(f); }
        }
      } finally { releaseUno(portions, para); }
    }
  } catch (e) { log('批注读取失败 / comments in the range could not be read: ' + errStr(e)); }
  finally { releaseUno(paras, c, body); }
  return fields;
}
function takingEmptiedSelectionComments(title, fn) {
  if (!isWriterDoc() || recordChangesOn()) return fn();
  const vc = ctrl.getViewCursor();
  if (vc.isCollapsed() || tableCellSelection()) return fn();   // across cells the engine's own Delete clears the cells
  const cell = cellTextSelection(vc);
  try { return takingEmptiedComments(cell || vc, title, fn); } finally { releaseUno(cell); }
}
// fn inside one undo context; nested contexts fold into the outer one.
function inUndoStep(title, fn) {
  let um = null;
  try { um = xModel.getUndoManager(); um.enterUndoContext(title); } catch (e) { um = null; }
  try { return fn(); } finally { if (um) { try { um.leaveUndoContext(); } catch (e) {} } }
}
function writeRangeTrackedStep(range, newText, title, asParagraphs) {
  const txt = String(newText == null ? '' : newText);
  const write = function (r) {
    if (applyMinimalRedline(r, txt, asParagraphs)) return;
    if (!asParagraphs || !txt.includes('\n')) { r.setString(txt); return; }
    r.setString('');
    r.collapseToEnd();
    insertTextAtCursor(r, txt);
  };
  const plain = function () { write(range); return { success: true }; };
  if (!rangeCrossesHiddenDeletion(range)) return plain();
  // a plain write here would drop the hidden deletion: refuse rather than write the lossy way
  if (!selectVisibly(range)) return { success: false, message: 'could not select the range; nothing was written (it crosses another reviewer\'s hidden deletion)' };
  const vc = ctrl.getViewCursor();
  return acrossHiddenMark(function (detoured) {
    if (!detoured) return plain();
    if (!vc.isCollapsed()) write(vc);
    else if (txt) insertTextAtCursor(vc, txt);
    return { success: true };
  }, title || (txt ? '替换' : '删除'), true);
}
// A failed or missing read counts as a break: the detour deletes the same character either way.
function hiddenTextHoldsBreak(portion) {
  let t = null, en = null, first = null, second = null;
  try {
    t = portion.getPropertyValue('RedlineText');
    if (!t) return true;
    en = t.createEnumeration();
    if (en.hasMoreElements()) first = en.nextElement();
    if (en.hasMoreElements()) second = en.nextElement();
    return !!second;
  } catch (e) { return true; } finally { releaseUno(second, first, en, t); }
}
function wholeRange(range) {
  const body = range.getText();
  try { return body.createTextCursorByRange(range); } catch (e) { return null; } finally { releaseUno(body); }
}
function oneCharAtEdge(range, ch) {
  const body = xModel.getText();
  let start = null, end = null;
  try {
    if (String(range.getString()) === ch) return body.createTextCursorByRange(range);
    start = range.getStart();
    const head = body.createTextCursorByRange(start);
    head.goRight(1, true);
    if (String(head.getString()) === ch) return head;
    releaseUno(head);
    end = range.getEnd();
    const tail = body.createTextCursorByRange(end);
    tail.goLeft(1, true);
    if (String(tail.getString()) === ch) return tail;
    releaseUno(tail);
    return null;
  } catch (e) { return null; } finally { releaseUno(start, end, body); }
}
function deleteInline(target, fn, title) {
  const back = revisionViewState().mode;
  withViewOnlyChange(function () { applyRevisionView('all'); try { xModel.refresh(); } catch (e) {} });
  try {
    // The text the switch brings back (the mark, an earlier key's deletion) can land on an edge of the selection and
    // widen it. Take the one character Final view showed from the matching edge; if neither edge holds it, do nothing
    // rather than delete text the lawyer did not see.
    const one = target.ch == null ? wholeRange(target.range) : oneCharAtEdge(target.range, target.ch);
    if (!one) return { success: false, message: 'the selection moved; nothing was deleted' };
    const vc = ctrl.getViewCursor();
    let s = null, e = null;
    try { s = one.getStart(); e = one.getEnd(); vc.gotoRange(s, false); vc.gotoRange(e, true); } finally { releaseUno(s, e, one); }
    // one undo entry for the whole edit (paste/replace writes a delete and an insert)
    let um = null;
    try { um = xModel.getUndoManager(); um.enterUndoContext(title || '删除'); } catch (e) { um = null; }
    let out;
    try { out = fn(); } finally { if (um) { try { um.leaveUndoContext(); } catch (e) {} } }
    // a tracked deletion keeps its (now struck) text selected: leave a caret where the key leaves it
    if (!vc.isCollapsed()) { if (target.forward) vc.collapseToEnd(); else vc.collapseToStart(); }
    return out;
  } finally { withViewOnlyChange(function () { applyRevisionView(back); try { xModel.refresh(); } catch (e) {} }); }
}
function textOnlyIf(textOnly, fn) {
  if (textOnly) { textOnlyEditDepth++; textOnlyEdits++; }
  try { return fn(); } finally { if (textOnly) textOnlyEditDepth--; }
}
let textOnlyEdits = 0; // counts text-only inserts, so a suspended listener's one deferred invalidation keeps their meaning
// dev-board#2169 (c1): Enter and a deletion inside one body paragraph cannot add a deleted paragraph mark, so the
// cached spanning answer carries to the next revision. Enter is carried only while changes are recorded or deletions
// are hidden: an untracked break typed inside inline-shown deleted text could leave a deletion across the new mark.
let spanningKeepDepth = 0;
function selectionInOneBodyParagraph(vc) {
  let body = null, s = null, e = null;
  try {
    try { if (vc.getPropertyValue('Cell')) return false; } catch (x) { /* no cell property: body text */ }
    body = xModel.getText(); s = vc.getStart(); e = vc.getEnd();
    const spans = function (from, to) {
      const c = body.createTextCursorByRange(from);
      try { c.gotoEndOfParagraph(false); return body.compareRegionStarts(c, to) === 1; } finally { releaseUno(c); }
    };
    return !spans(s, e) && !spans(e, s);
  } catch (x) { return false; }   // another story, or unreadable
  finally { releaseUno(e, s, body); }
}
function keepsSpanningAnswer(action, p, tracked) {
  if (action !== 'insert_paragraph' && action !== 'delete_selection') return false;
  try {
    const vc = ctrl.getViewCursor();
    const replaces = action === 'delete_selection' || !!(p && p.replaceSelection);
    if (replaces && !vc.isCollapsed() && !selectionInOneBodyParagraph(vc)) return false;
    if (action === 'delete_selection') return true;
    return tracked || !!xModel.getPropertyValue('RecordChanges') || revisionViewState().mode !== 'all';
  } catch (e) { return false; }
}
// ---- 宿主整篇读的「最终文本」不切视图（台账 B11）-------------------------------
// 即时审校/写作辅助要读「改后的样子」。原做法是读前把修订显示切到「隐藏删除」、读完切回：
// 改过稿子之后这一切换要整篇重排（150 页实测 ~600 ms），期间 office 线程占住，律师打的字排在后面。
// 现在在内联视图里直接读，再把删除型修订覆盖的字从各段正文里剪掉——结果与切视图读到的逐字相同
// （等价测试 tests/lowa-e2e/bulk-final-text.mjs）。拿不准的文档（删除里含域/批注锚点/脚注锚点、
// 一端在正文一端不在、认不出的修订类型）整份退回切视图，并记日志。按（模型, 正文版本）缓存，两个读者共用。
const FINAL_TEXT_SAFE_TYPES = new Set(['Insert', 'Format', 'ParagraphFormat', 'Attributes']);
const DELETION_UNSAFE_PORTIONS = new Set(['TextField', 'Annotation', 'AnnotationEnd', 'Footnote', 'Endnote', 'Frame', 'InContentMetadata', 'ReferenceMark', 'DocumentIndexMark', 'Ruby', 'ContentControl']);
let finalTextCuts = { model: null, revision: -1, cuts: null, fallback: null };
function deletionHasUnsafePortion(rs, re) {
  const c = rs.getText().createTextCursorByRange(rs);
  c.gotoRange(re, true);
  const paras = c.createEnumeration();
  while (paras.hasMoreElements()) {
    const para = paras.nextElement();
    if (!para.supportsService('com.sun.star.text.Paragraph')) return 'non-paragraph content';
    const portions = para.createEnumeration();
    while (portions.hasMoreElements()) {
      let type = '';
      try { type = String(portions.nextElement().getPropertyValue('TextPortionType') || ''); } catch (e) { return 'unreadable portion'; }
      if (DELETION_UNSAFE_PORTIONS.has(type)) return type;
    }
  }
  return null;
}
function bodyFinalTextCuts() {
  const rev = currentReviewRevision();
  if (finalTextCuts.model === xModel && finalTextCuts.revision === rev) return finalTextCuts;
  const cuts = new Map();
  let fallback = null;
  const add = (key, from, to) => { if (!cuts.has(key)) cuts.set(key, []); cuts.get(key).push([from, to]); };
  const cache = {};
  try {
    const en = xModel.getRedlines().createEnumeration();
    while (!fallback && en.hasMoreElements()) {
      const r = en.nextElement();
      let type = '';
      try { type = String(r.getPropertyValue('RedlineType') || ''); } catch (e) { fallback = 'unreadable redline type'; break; }
      if (FINAL_TEXT_SAFE_TYPES.has(type)) continue;
      const rs = r.getPropertyValue('RedlineStart'), re = r.getPropertyValue('RedlineEnd');
      const a = rs ? rangeLocator(rs, rs, cache) : null, b = re ? rangeLocator(re, re, cache) : null;
      if (!a && !b) continue; // 整条在正文段落之外（表格、脚注、页眉页脚）：正文段落的字不受影响
      if (type !== 'Delete') { fallback = 'redline type ' + type + ' in body'; break; }
      if (!a || !b) { fallback = 'deletion crosses the body boundary'; break; }
      const unsafe = deletionHasUnsafePortion(rs, re);
      if (unsafe) { fallback = 'deletion contains ' + unsafe; break; }
      // RedlineStart/End 不保证先后（实测删除型会倒过来报）：按（段号, 偏移）排好再剪
      const [lo, hi] = (a.paraKey < b.paraKey || (a.paraKey === b.paraKey && a.start <= b.start)) ? [a, b] : [b, a];
      // 跨段删除（删到段落标记）在最终稿视图里会合并/去掉段落、后面的段号整体前移，编号归属也随之变——
      // 不能逐字保证一致，整份退回切视图。
      if (lo.paraKey !== hi.paraKey) { fallback = 'deletion spans a paragraph mark'; break; }
      add(lo.paraKey, lo.start, hi.start);
    }
  } catch (e) { fallback = 'error: ' + errStr(e); }
  finally { releaseLocatorCache(cache); }
  if (fallback) log('bulk final text: falls back to the view switch for this document (' + fallback + ')');
  finalTextCuts = { model: xModel, revision: rev, cuts: cuts, fallback: fallback };
  return finalTextCuts;
}
function cutText(text, ranges) {
  if (!ranges || !ranges.length) return text;
  const sorted = ranges.slice().sort((x, y) => x[0] - y[0]);
  let out = '', pos = 0;
  for (const [from, to] of sorted) {
    const f = Math.max(pos, Math.min(from, text.length)), t = Math.min(to, text.length);
    if (f > pos) out += text.slice(pos, f);
    pos = Math.max(pos, t);
  }
  return out + text.slice(pos);
}
// 宿主整篇读（bulk + __agent）能否不切视图、直接在内联视图里按剪切表读出最终文本。
function bulkFinalTextPlan(action, p) {
  if (action !== 'get_document_text' || !p || p.bulk !== true || p.__agent !== true || !isWriterDoc()) return null;
  if (revisionViewState().mode !== 'all' || !hasAnyRedline()) return null; // 原路径本来就不切
  const plan = bodyFinalTextCuts();
  return plan.fallback ? null : plan;
}

function invalidateParaIndex() {
  paraIndexEpoch++;
  const viewOnly = exportInFlight || viewChangeInFlight;
  if (textOnlyEditDepth > 0 && !viewOnly) {
    completionSnapshot = null; reviewRevision++;
    // A text-only edit (in-paragraph insert or delete) never adds or removes a deleted paragraph mark: carry the
    // answer forward, or every key in Final view would rescan all redlines (dev-board#2169).
    if (spanningDeletionCache.model === xModel && spanningDeletionCache.revision === reviewRevision - 1) spanningDeletionCache.revision = reviewRevision;
    if (paraIndex.ranges && paraIndex.model === xModel) paraIndex.revision = reviewRevision;
    for (const parked of parkedParaIndexes.values()) if (parked.model === xModel) parked.revision = reviewRevision;
    return;
  }
  // 最终稿/页边视图里，删到段落标记的修订会让引擎把段落合并显示；在那种视图里枚举出的段落对象，
  // 视图来回切过之后再读会变成空串、按段号写会失败（0.85.3）。所以：内联视图（all）的索引照存；
  // 其他视图的索引只有在稿子里没有跨段删除（不会合并）时才存，否则用完即弃、下次重建。
  // 只有只读失效（视图切换/导出）才用得上：编辑引起的失效走下面的 else 分支，不停放索引。hasParagraphSpanningDeletion
  // 要逐条走修订，最终稿视图每次编辑会广播上千次 modified，每次都算一遍就是修订数 × 广播数（dev-board#2166）。
  // Only asked when there is an index to park. A command that is about to change the text takes the known answer:
  // the edit retires the index anyway, and the scan is 8 s at 1,000 tracked changes (dev-board#2212).
  if (viewOnly && paraIndex.ranges && paraIndex.model === xModel && paraIndex.revision === reviewRevision
    && (paraIndex.viewMode === 'all' || !(inlineDetour > 0 ? knownSpanningOrYes() : hasParagraphSpanningDeletion()))) {
    const key = paraIndex.viewKey;
    retireRanges(parkedParaIndexes.has(key) ? parkedParaIndexes.get(key).ranges : null);
    parkedParaIndexes.set(key, { model: xModel, revision: reviewRevision, ranges: paraIndex.ranges, tables: paraIndex.tables });
  } else {
    retireRanges(paraIndex.ranges);
  }
  paraIndex.ranges = null; paraIndex.total = 0; paraIndex.model = null;
  // 导出同步切换修订显示并恢复 modified 标志，会触发只读的缓存失效；
  // 此窗口不可能插入人工编辑，补全令牌保留，接受时仍完整核对模型/位置/原文。
  if (!viewOnly) {
    completionSnapshot = null; reviewRevision++; retireParkedParaIndexes();
    if (spanningKeepDepth > 0 && spanningDeletionCache.model === xModel && spanningDeletionCache.revision === reviewRevision - 1) spanningDeletionCache.revision = reviewRevision;
  }
}
// AI 的最终文本守卫切隐藏修订再切回时故意不 refresh（常态路径，见 runAgentCommandInMarginView）。
// 但稿子里有整段被删（删到段落标记）时，切回内联后那一段的段落对象读出来是空串，重新枚举拿到的
// 也是同一个坏对象，要整份重排一次才好（AI 读一趟之后 [一段,删除段,末段] 变成 [一段,'',末段]；
// dev-board#2126）。所以守卫只记一笔，等下一次真要在内联视图里建索引时再排一次——没人读内联就不排。
let inlineReflowOwed = null; // the model whose inline paragraph objects need one refresh before enumeration
function buildParaIndex() {
  retireRanges(paraIndex.ranges); // a different model's index is replaced without invalidateParaIndex
  paraIndex.ranges = null;
  if (inlineReflowOwed) {
    const owed = inlineReflowOwed === xModel;
    inlineReflowOwed = null;
    if (owed && revisionViewState().mode === 'all') {
      withViewOnlyChange(function () { try { xModel.refresh(); } catch (e) {} });
      retireParkedParaIndexes();
    }
  }
  const key = paraViewKey();
  const parked = parkedParaIndexes.get(key);
  if (parked) {
    parkedParaIndexes.delete(key);
    if (parked.model === xModel && parked.revision === reviewRevision) {
      paraIndex.ranges = parked.ranges; paraIndex.tables = parked.tables || []; paraIndex.total = parked.ranges.length; paraIndex.model = xModel;
      paraIndex.revision = reviewRevision; paraIndex.viewKey = key; paraIndex.viewMode = 'all';
      return paraIndex;
    }
    retireRanges(parked.ranges);
  }
  for (const [k, p] of parkedParaIndexes) if (p.model !== xModel) { retireRanges(p.ranges); parkedParaIndexes.delete(k); }
  const ranges = [], owned = [], tables = [];
  const text = xModel.getText();
  const en = text.createEnumeration();
  owned.push(text, en);
  while (en.hasMoreElements()) {
    const el = en.nextElement();
    if (el.supportsService && el.supportsService('com.sun.star.text.Paragraph')) ranges.push(el);
    else {
      owned.push(el); // tables etc. are not indexed as paragraphs
      // Remember where a table sits (by name, not by its proxy: owned proxies are released) so reads can show it
      // in place; without this a correct table was invisible to doc_get_document_text (dev-board#2255).
      try { if (el.supportsService && el.supportsService('com.sun.star.text.TextTable')) tables.push({ before: ranges.length, name: el.getName() }); } catch (e) {}
    }
  }
  retiredParaRanges.push(owned);
  paraIndex.ranges = ranges; paraIndex.tables = tables; paraIndex.total = ranges.length; paraIndex.model = xModel;
  paraIndex.revision = reviewRevision; paraIndex.viewKey = key;
  try { paraIndex.viewMode = revisionViewState().mode; } catch (e) { paraIndex.viewMode = ''; }
  return paraIndex;
}
function getParaIndex() { return (paraIndex.ranges && paraIndex.model === xModel) ? paraIndex : buildParaIndex(); }
// True when getParaIndex() would not enumerate: a live index, or a parked one for this view at the current revision.
function paraIndexReady() {
  if (paraIndex.ranges && paraIndex.model === xModel) return true;
  if (inlineReflowOwed === xModel) return false;
  const parked = parkedParaIndexes.get(paraViewKey());
  return !!parked && parked.model === xModel && parked.revision === reviewRevision;
}
// fn(index) 只许做读操作——段落对象失效抛异常时会重建索引再调一次 fn。
function withParaIndex(fn) {
  try { return fn(getParaIndex()); }
  catch (e) { invalidateParaIndex(); return fn(getParaIndex()); }
}
// 取第 idx（0 基）段，顺手 getString 验活；越界返回 null。写原语先用它拿段落，
// 再在 withParaIndex 之外改，免得重试把副作用做两遍。
function paraAt(idx) {
  return withParaIndex(function (ix) {
    const el = ix.ranges[idx];
    if (!el) return null;
    el.getString();
    return el;
  });
}
// Enumerate body paragraphs, calling fn(el, index); fn returns true to stop.
// 走索引缓存：fn 里只做读（见 withParaIndex）。
function eachParagraph(fn) {
  withParaIndex(function (ix) {
    for (let i = 0; i < ix.total; i++) { if (fn(ix.ranges[i], i)) return; }
  });
}
// Select a range THE WAY A HUMAN WOULD: the view cursor jumps there (the view
// scrolls to it) and the selection is visibly painted. gotoRange(range, false)
// makes the view cursor span the range — the standard "select the found hit"
// idiom. Falls back to ctrl.select if the view cursor balks (e.g. range in a
// story the view cursor can't enter).
function selectVisibly(range) {
  try { ctrl.getViewCursor().gotoRange(range, false); return true; }
  catch (e) { try { ctrl.select(range); return true; } catch (e2) { return false; } }
}
// 用空格分词的文字里的字母/数字（拉丁、西里尔、希腊、韩文等）。中日文、泰文等不用空格分词，
// 逐字截断本来就是合法边界，不算「词中间」。
function isSpacedWordChar(ch) {
  return /^[\p{L}\p{N}]$/u.test(ch) && !/[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Thai}\p{Script=Lao}\p{Script=Khmer}\p{Script=Myanmar}]/u.test(ch);
}
// 匹配区间截在一个词中间（末字与后一字都是词字符）时，返回补到词尾的文本光标（调用方 releaseUno）；
// 否则 null。至多补 64 字，只往后补、不动起点。
function extendRangeToWordEnd(range) {
  let text = null, tc = null, probe = null, end = null;
  try {
    const chars = Array.from(String(range.getString() || ''));
    if (!chars.length || !isSpacedWordChar(chars[chars.length - 1])) return null;
    text = range.getText();
    tc = text.createTextCursorByRange(range);
    let n = 0;
    for (; n < 64; n++) {
      end = tc.getEnd();
      probe = text.createTextCursorByRange(end);
      releaseUno(end); end = null;
      const moved = probe.goRight(1, true);
      const ch = moved ? String(probe.getString() || '') : '';
      releaseUno(probe); probe = null;
      if (!ch || !isSpacedWordChar(ch)) break;
      tc.goRight(1, true);
    }
    if (!n) { releaseUno(tc); return null; }
    return tc;
  } catch (e) {
    releaseUno(tc);
    return null;
  } finally {
    releaseUno(probe, end, text);
  }
}
// 先把视图光标放到区间起点往上 lines 行（引擎按需滚动，让这一行进入视口），之后再选区间：
// 区间已在视口里就不再滚，上方几行（通常是条款标题）留在视口里。
function revealAbove(range, lines) {
  let start = null;
  try {
    const vc = ctrl.getViewCursor();
    start = range.getStart();
    vc.gotoRange(start, false);
    vc.goUp(lines, false);
  } catch (e) { /* 只是视口位置，失败照常选区 */ }
  finally { releaseUno(start); }
}
// 读取段落自动编号的可见标签（仅当 NumberingIsNumber !== false 且 ListLabelString 非空时返回）。
function readParagraphLabel(el) {
  if (!el || typeof el.getPropertyValue !== 'function') return '';
  try {
    const hasLabel = el.getPropertyValue('NumberingIsNumber');
    if (hasLabel === false) return '';
    const lbl = el.getPropertyValue('ListLabelString');
    return typeof lbl === 'string' ? lbl.trim() : '';
  } catch (e) { return ''; }
}
// 拼接自动编号标签与段落正文（如 ListLabelString="第一条" + text="服务内容" -> "第一条 服务内容"），
// 供条款识别、标题定位与带编号关键词搜索统一匹配自动编号与手打编号。
function paragraphCombinedText(el) {
  const raw = String((el && typeof el.getString === 'function' && el.getString()) || '');
  const lbl = readParagraphLabel(el);
  if (!lbl) return raw;
  const trimmed = raw.trim();
  if (trimmed.indexOf(lbl) === 0) return raw;
  const needSpace = !/[、.．:：）)\s]$/.test(lbl) && trimmed.length > 0 && !/^[、.．:：）)\s]/.test(trimmed);
  return lbl + (needSpace ? ' ' : '') + raw;
}
// 当 XSearchable.findFirst 找不到带自动编号前缀的查询词（如 "第一条 服务内容"、"1.1 乙方义务" 或单独的 "第一条"）
// 时，回退扫描段落的 ListLabelString + 正文，返回段落级或段内子区间 XTextRange 及其 paragraphIndex/numbering。
function findNumberedParagraphRanges(keyword, matchCase, limit) {
  const kw = String(keyword || '').trim();
  if (!kw) return { hits: [], truncated: false };
  const needle = matchCase ? kw : kw.toLowerCase();
  const norm = function (s) { return (matchCase ? String(s) : String(s).toLowerCase()).replace(/[\s\u3000]+/g, ''); };
  const needleCompact = norm(kw);
  const hits = [];
  let truncated = false;
  const maxHits = Number(limit) || 50;
  eachParagraph(function (el, idx) {
    const lbl = readParagraphLabel(el);
    if (!lbl) return false;
    const raw = String(el.getString() || '');
    const combined = paragraphCombinedText(el);
    const hay = matchCase ? combined : combined.toLowerCase();
    const lblCmp = matchCase ? lbl : lbl.toLowerCase();
    const matched = hay.indexOf(needle) !== -1 || lblCmp === needle || (needleCompact.length > 0 && norm(combined).indexOf(needleCompact) !== -1);
    if (!matched) return false;
    if (hits.length >= maxHits) { truncated = true; return true; }
    let range = el;
    if (norm(combined).indexOf(needleCompact) === 0 && needleCompact.length > norm(lbl).length) {
      const stripped = kw.slice(lbl.length).replace(/^[\s\u3000、.．:：）)]+/, '');
      if (stripped && raw) {
        const rawHay = matchCase ? raw : raw.toLowerCase();
        const subNeedle = matchCase ? stripped : stripped.toLowerCase();
        const pos = rawHay.indexOf(subNeedle);
        if (pos >= 0 && !/[\uD800-\uDFFF]/.test(raw.slice(0, pos + stripped.length))) {
          try {
            const cur = el.getText().createTextCursorByRange(el.getStart());
            if ((!pos || cur.goRight(pos, false)) && cur.goRight(stripped.length, true)) range = cur;
          } catch (e) {}
        }
      }
    }
    hits.push({ range: range, paragraphIndex: idx, numbering: paragraphNumberingOf(el), combinedText: combined });
    return false;
  });
  return { hits: hits, truncated: truncated };
}
// 选中闭区间 [startIdx, endIdx] 的正文段落（兼容单段与跨段，滚动视图光标并返回选中的段落数组）。
function selectParagraphRange(startIdx, endIdx) {
  const total = getParaIndex().total;
  const s = Number(startIdx);
  const e = endIdx != null ? Number(endIdx) : s;
  if (!Number.isInteger(s) || !Number.isInteger(e) || s < 0 || e < s || s >= total || e >= total) {
    return { error: 'paragraph index out of range: ' + startIdx + (endIdx != null ? '..' + endIdx : '') + ' (count ' + total + ')' };
  }
  const first = paraAt(s);
  const last = e === s ? first : paraAt(e);
  if (!first || !last) return { error: 'paragraph index out of range: ' + s + '..' + e + ' (count ' + total + ')' };
  const paras = [];
  for (let i = s; i <= e; i++) {
    const pEl = paraAt(i);
    if (pEl) paras.push(pEl);
  }
  try {
    const vc = ctrl.getViewCursor();
    if (s === e) {
      if (!selectVisibly(first)) return { error: 'could not select paragraph ' + s };
    } else {
      vc.gotoRange(first.getStart(), false);
      vc.gotoRange(last.getEnd(), true);
    }
  } catch (err) {
    if (!selectVisibly(first)) return { error: 'could not select paragraph range ' + s + '..' + e };
  }
  return { startIndex: s, endIndex: e, paragraphs: paras, first: first, last: last };
}
// 收集当前选区覆盖到的正文段落对象（若选区在表格单元格或无法枚举则返回空数组，调用方回退到 vc）。
function selectedBodyParagraphs(vc) {
  const out = [];
  try {
    const cur = vc.getText().createTextCursorByRange(vc);
    const en = cur.createEnumeration();
    while (en.hasMoreElements()) {
      const el = en.nextElement();
      if (el && el.supportsService && el.supportsService('com.sun.star.text.Paragraph')) out.push(el);
    }
  } catch (e) {}
  return out;
}
// 解析格式化原语可选携带的定位参数（paragraphIndex / index / startParagraph + endParagraph / anchor），
// 若传入则先选中目标范围并返回 {paragraphs, startParagraph, endParagraph}；未传则沿用当前选区。
function resolveFormatTargets(p) {
  if (p && (p.paragraphIndex != null || p.index != null || p.startParagraph != null || p.endParagraph != null)) {
    const s = p.startParagraph != null ? Number(p.startParagraph) : (p.paragraphIndex != null ? Number(p.paragraphIndex) : Number(p.index));
    const e = p.endParagraph != null ? Number(p.endParagraph) : (p.endIndex != null ? Number(p.endIndex) : s);
    const sel = selectParagraphRange(s, e);
    if (sel.error) return { error: sel.error };
    return { paragraphs: sel.paragraphs, startParagraph: sel.startIndex, endParagraph: sel.endIndex, explicitRange: true };
  }
  if (p && (p.anchor || p.anchorId)) {
    const aName = String(p.anchor || p.anchorId);
    const r = anchorRange(aName);
    if (!r) return { error: 'anchor not found: ' + aName };
    selectVisibly(r);
  }
  const vc = ctrl.getViewCursor();
  const paras = selectedBodyParagraphs(vc);
  return { paragraphs: paras, explicitRange: false };
}
function pad2(n) { return (n < 10 ? '0' : '') + n; }
// ---- 审阅面板（修订/批注）的取址助手 ---------------------------------------
// redline 枚举没有按索引取的接口，面板的 index 就是枚举顺序（每次操作后宿主
// 会重新拉清单，处置一条后索引会前移——这是刻意的：面板即时刷新即可）。
function redlineAt(index) {
  const want = Number(index);
  if (!(want >= 0)) return null;
  try {
    const en = xModel.getRedlines().createEnumeration();
    let i = 0;
    while (en.hasMoreElements()) { const r = en.nextElement(); if (i++ === want) return r; }
  } catch (e) {}
  return null;
}
function countRedlines() {
  let n = 0;
  try { const en = xModel.getRedlines().createEnumeration(); while (en.hasMoreElements()) { en.nextElement(); n++; } } catch (e) {}
  return n;
}
// O(1) "does this document carry any tracked change at all?" — one enumeration
// handle, no element is fetched (fetching one costs 3-7ms on this engine, see
// dev-board#587). Unknown counts as "yes": the final-text guard must never be
// skipped on a document that might hide deletions.
function hasAnyRedline() {
  try { return !!xModel.getRedlines().createEnumeration().hasMoreElements(); } catch (e) { return true; }
}
// Revision adjacency only exists within one story (body, cell, footnote, etc.).
// Do not probe a foreign range with compareRegionStarts: this WASM build leaks 368 bytes of
// native stack on that exception, even when caught. Save-time listings made it accumulate (PR #2758).
function rangeStartsEqual(a, b) {
  if (!a || !b) return false;
  let aText = null, bText = null;
  try {
    aText = a.getText(); bText = b.getText();
    if (!zetajs.sameUnoObject(aText, bText)) return false;
    return aText.compareRegionStarts(a, b) === 0;
  } catch (e) { return false; }
  finally { releaseUno(aText, bText); }
}
// ---- 批注↔修订的可比坐标（dev-board#377）-----------------------------------
// 审阅面板要判「这条批注是不是在解释这条修订」。判定本身放在宿主的纯函数里做
// （utils/reviewGrouping.js，好写单测），worker 只负责把两边可比的坐标如实回传：
//   paraKey   正文段落枚举序（走 paraIndex 缓存二分定位，O(log n) 次区间比较）
//   start/end 区间两端在该段落内的字符偏移
// **不按批注正文的前缀识别**（「【修訂理由】」是模型自己写的，不固定），只按位置。
// 表格单元格、页眉页脚里的区间跨 story，body.compareRegionStarts 会抛
// IllegalArgumentException——那种情况回 null，宿主据此不做关联（宁可不挂，不猜）。
function paraKeyOf(body, start, cache) {
  const temps = []; // without a cache, boundary ranges are this call's own (dev-board#2166)
  try {
    // A range in another story (a cell, a header, or deleted text the margin view moved out of the body) makes
    // body.compareRegion* throw. Inside withParaIndex that throw read as a stale index: a full rebuild (~0.5 s at
    // 1,500 paragraphs) on every list that met one such comment or redline, and the retry threw again. Ask the
    // body first; a foreign range has no body paragraph key (dev-board#2169).
    let bodyStart = cache ? cache.bodyStart : null;
    if (!bodyStart) { bodyStart = body.getStart(); if (cache) cache.bodyStart = bodyStart; else temps.push(bodyStart); }
    try { body.compareRegionStarts(bodyStart, start); } catch (e) { return -1; }
    return withParaIndex(function (ix) {
    if (!ix.total) return -1;
    // Bind the per-list cache to this index, including withParaIndex's retry
    // after a stale range. Native boundary proxies are expensive to recreate.
    if (cache && cache.ranges !== ix.ranges) {
      cache.ranges = ix.ranges;
      cache.boundaries = new Map();
      cache.paragraphTexts = new Map();
      cache.lastParagraph = null;
    }
    function boundary(index, edge) {
      if (!cache) { const b = edge === 'start' ? ix.ranges[index].getStart() : ix.ranges[index].getEnd(); temps.push(b); return b; }
      let saved = cache.boundaries.get(index);
      if (!saved) { saved = {}; cache.boundaries.set(index, saved); }
      if (!saved[edge]) saved[edge] = edge === 'start' ? ix.ranges[index].getStart() : ix.ranges[index].getEnd();
      return saved[edge];
    }
    // Reuse the last paragraph only for interior positions. Ends and foreign
    // stories still use the original binary search and boundary checks.
    if (cache && cache.lastParagraph) {
      const last = cache.lastParagraph;
      try {
        if (body.compareRegionStarts(last.start, start) >= 0
          && body.compareRegionEnds(last.end, start) < 0) return last.key;
      } catch (e) { /* A different story must use the normal lookup. */ }
    }
    let lo = 0, hi = ix.total - 1;
    // compareRegionStarts(A, B) === 1 表示 A 在 B 之前（与 headingChainOf 同口径）：
    // 找「起点不晚于 start」的最后一段。
    while (lo < hi) {
      const mid = (lo + hi + 1) >> 1;
      if (body.compareRegionStarts(boundary(mid, 'start'), start) >= 0) lo = mid; else hi = mid - 1;
    }
    const paragraphEnd = boundary(lo, 'end');
    const key = body.compareRegionEnds(paragraphEnd, start) <= 0 ? lo : -1;
    if (cache && key >= 0) cache.lastParagraph = { key: key, start: boundary(lo, 'start'), end: paragraphEnd };
    return key;
  }); } finally { releaseUno.apply(null, temps); }
}
// A private text cursor, never the live selection. Call only after paraKeyOf
// has confirmed that the start belongs to the body; foreign stories keep their
// own cursor. Reset the selection before every use, including after failures.
function reviewBodyCursorAt(cache, start) {
  if (!cache.cursor) cache.cursor = cache.body.createTextCursorByRange(start);
  else cache.cursor.gotoRange(start, false);
  return cache.cursor;
}
function rangeLocator(start, end, cache, spanLength) {
  const temps = []; // without a cache, the body, text and cursors are this call's own (dev-board#2166)
  try {
    const body = cache ? (cache.body || (cache.body = xModel.getText())) : xModel.getText();
    if (!cache) temps.push(body);
    const paraKey = cache && cache.currentStart === start ? cache.currentParaKey : paraKeyOf(body, start, cache);
    if (!(paraKey >= 0)) return null;
    const txt = cache ? body : start.getText();
    const head = cache ? reviewBodyCursorAt(cache, start) : txt.createTextCursorByRange(start);
    if (!cache) temps.push(txt, head);
    head.gotoStartOfParagraph(true);
    const off = String(head.getString() || '').length;
    let len = 0;
    // 正文流里的宽度。页边显示模式下删除型在流里是零宽（文本被移进 redline
    // 对象），start === end 是正常结果，不是取失败。
    if (spanLength != null) len = spanLength;
    else try { const span = cache ? reviewBodyCursorAt(cache, start) : txt.createTextCursorByRange(start); if (!cache) temps.push(span); span.gotoRange(end, true); len = String(span.getString() || '').length; } catch (e) {}
    return { paraKey: paraKey, start: off, end: off + len };
  } catch (e) { return null; }
  finally { releaseUno.apply(null, temps); }
}
// dev-board#2166：定位缓存里的段落边界区间和复用光标都是引擎侧对象，列表读完就释放（见 releaseUno）。
// 审阅面板每次停手都要读一遍，不放的话每读一次就多挂几千个区间，最终稿视图下编辑越来越慢。
function releaseLocatorCache(cache) {
  if (!cache) return;
  if (cache.boundaries) for (const saved of cache.boundaries.values()) releaseUno(saved.start, saved.end);
  releaseUno(cache.cursor, cache.bodyStart, cache.body);
  cache.boundaries = null; cache.cursor = null; cache.bodyStart = null; cache.body = null; cache.lastParagraph = null; cache.ranges = null;
}
// rangeLocator for a range's own start (and end unless collapsed), freeing the two range handles it reads.
function locateRange(range, collapsed) {
  let start = null, end = null;
  try { start = range.getStart(); end = collapsed ? start : range.getEnd(); return rangeLocator(start, end); }
  finally { releaseUno(start, collapsed ? null : end); }
}
function applyLocator(it, start, end, cache, spanLength) {
  const loc = rangeLocator(start, end, cache, spanLength);
  it.paraKey = loc ? loc.paraKey : -1;
  if (loc) { it.start = loc.start; it.end = loc.end; }
}
// 把视图光标摆到 .uno:Accept/RejectTrackedChange 能命中的位置。摆法**跟着当前
// 的修订显示模式走**（真机探针逐一试出来的，别凭直觉改）：
//   - 插入型：文本一直在正文流里，光标必须**跨选**整个区间才命中；
//   - 删除型 + 页边模式：删除文本被移出正文流，必须**塌陷**到区间起点，跨选
//     反而落进那段隐藏文本、dispatch 打空；
//   - 删除型 + 内联模式（默认，dev-board#368）：删除文本就在正文流里带删除线，
//     和插入型一样必须跨选——内联态下沿用塌陷会「引擎未命中该条」（真机实证：
//     resolve_revision 返回失败、redline 条数不减）。
// 摆错不会报错——dispatch 静默不生效，甚至凭空多出一条空插入修订，所以调用
// 方（resolve_revision / resolve_revisions）用条数与原生修订层变化复核。
function selectRedlineRange(r, forDispatch) {
  try {
    const rs = r.getPropertyValue('RedlineStart'), re = r.getPropertyValue('RedlineEnd');
    if (!rs || !re) return false;
    let isDelete = false;
    try { isDelete = String(r.getPropertyValue('RedlineType')) === 'Delete'; } catch (e) {}
    const collapse = isDelete && (readShowChanges() === false || layoutHidesChanges() || (forDispatch && readShowChangesInMargin() === true));
    const vc = ctrl.getViewCursor();
    vc.gotoRange(rs, false);
    if (!collapse) vc.gotoRange(re, true);
    return true;
  } catch (e) { return false; }
}
// A redline can contain several authors' revision layers. Rejecting a deletion
// over an earlier insertion restores the text and exposes that insertion, but
// keeps both the redline's identity and the total count. Compare native layer
// metadata as well as the count; never dispatch twice to make the count fall.
function redlineLayerState(r) {
  try {
    return JSON.stringify(['RedlineType', 'RedlineAuthor', 'RedlineDateTime', 'RedlineComment', 'RedlineSuccessorData']
      .map(function (name) { return r.getPropertyValue(name); }));
  } catch (e) { return null; }
}
function redlineWasResolved(r, beforeCount, afterCount, beforeLayer) {
  if (afterCount < beforeCount) return true;
  const afterLayer = redlineLayerState(r);
  return beforeLayer !== null && afterLayer !== null && beforeLayer !== afterLayer;
}
// ---- Resolution by native redline id (engines with AwdReviewGeometry) -----
// In the review gutter deletions leave the body flow: two touching deletions
// Writer does not group (other author or minute) collapse to one body position,
// and the cursor path above can resolve the neighbour. .uno:AcceptTrackedChange
// and .uno:RejectTrackedChange take an SfxUInt32Item named like the command,
// matched against SwRangeRedline::GetId() (sw/source/uibase/uiview/view2.cxx).
// Only AwdReviewGeometry exposes that id (revisions[].index -> id);
// RedlineIdentifier is a pointer-derived string, not the id.
// The cursor is still placed on the target: outside LibreOfficeKit the slot is
// disabled unless the cursor is on a redline (uiview/viewstat.cxx) and a
// disabled slot is dropped silently. The id then picks the redline. An unknown
// id falls back to the cursor, so only ids read in this command are sent.
function redlineTop(type, author, date, comment) {
  const time = date ? Date.UTC(date.Year, date.Month - 1, date.Day, date.Hours, date.Minutes, date.Seconds)
    + (Number(date.NanoSeconds) || 0) / 1e6 : NaN;
  return { type: String(type), author: String(author), time: time, comment: String(comment || '') };
}
// All redlines in enumeration order. `layer` is exactly redlineLayerState();
// top/below are the grouping fields of the first two native layers.
function redlineSnapshot() {
  const list = [], byId = new Map();
  const en = xModel.getRedlines().createEnumeration();
  while (en.hasMoreElements()) {
    const r = en.nextElement();
    const v = ['RedlineType', 'RedlineAuthor', 'RedlineDateTime', 'RedlineComment', 'RedlineSuccessorData']
      .map(function (name) { return r.getPropertyValue(name); });
    const next = {};
    (Array.isArray(v[4]) ? v[4] : []).forEach(function (pv) { if (pv && pv.Name) next[pv.Name] = zetajs.fromAny(pv.Value); });
    const s = { redline: r, identifier: String(r.getPropertyValue('RedlineIdentifier')), layer: JSON.stringify(v),
      successor: JSON.stringify(v[4]), top: redlineTop(v[0], v[1], v[2], v[3]),
      below: next.RedlineType == null ? null : redlineTop(next.RedlineType, next.RedlineAuthor, next.RedlineDateTime, next.RedlineComment) };
    list.push(s);
    byId.set(s.identifier, byId.has(s.identifier) ? null : s);
  }
  return { list: list, byId: byId };
}
// SwRedlineData::CanCombineForAcceptReject: same author, type and comment, at
// most one minute apart (sw/source/core/doc/docredln.cxx).
function sameRedlineFamily(a, b) {
  return !!a && !!b && a.type === b.type && a.author === b.author && a.comment === b.comment
    && Math.abs(a.time - b.time) <= 60000;
}
// Besides the target, Writer itself resolves the connected area of touching
// redlines that combine with it, also one layer down (getConnectedArea), and
// CompressRedlines() then merges a now-adjacent identical redline into its
// predecessor (DocumentRedlineManager.cxx). Any other change to a redline that
// existed before the dispatch means a wrong resolution: returns its identifier.
function unexplainedRedlineChange(before, after, k, exempt) {
  const changed = function (s) { const a = after.byId.get(s.identifier); return !a || a.layer !== s.layer; };
  const target = before.list[k];
  for (let i = 0; i < before.list.length; i++) {
    const s = before.list[i];
    if (i === k || exempt.has(s.identifier) || !changed(s)) continue;
    let run = true;
    for (let j = Math.min(i, k) + 1; j < Math.max(i, k); j++) if (!changed(before.list[j])) { run = false; break; }
    if (run && (sameRedlineFamily(s.top, target.top) || sameRedlineFamily(s.below, target.top))) continue;
    if (!after.byId.get(s.identifier)) {
      let j = i - 1;
      while (j >= 0 && !after.byId.get(before.list[j].identifier)) j--;
      const into = j >= 0 ? after.byId.get(before.list[j].identifier) : null;
      if (into && sameRedlineFamily(into.top, s.top) && into.successor === s.successor) continue;
    }
    return s.identifier;
  }
  return null;
}
// Native ids of the target enumeration indices, read in the same synchronous
// command as `snapshot` (after matchRevisionSnapshot remapped the indices).
// Each target must still carry an expected RedlineIdentifier; null otherwise.
function nativeRedlineTargets(snapshot, indices, expected) {
  const geometry = JSON.parse(ctrl.getPropertyValue('AwdReviewGeometry'));
  if (!geometry || geometry.version !== 1 || !Array.isArray(geometry.revisions)) return null;
  const ids = new Map(geometry.revisions.map(function (r) { return [r.index, r.id]; }));
  const targets = [];
  for (const raw of indices) {
    const index = Number(raw), s = snapshot.list[index], id = ids.get(index);
    if (!s || snapshot.byId.get(s.identifier) !== s || (expected && !expected.has(s.identifier))
      || !Number.isInteger(id) || id < 0 || id > 0xFFFFFFFF) return null;
    targets.push({ index: index, identifier: s.identifier, layer: s.layer, id: id });
  }
  return new Set(targets.map(function (t) { return t.identifier; })).size === targets.length ? targets : null;
}
function expectedRedlineIdentifiers(p) {
  return p && Array.isArray(p.expectedRevisions) ? new Set(p.expectedRevisions.map(function (r) { return r && r.identifier; })) : null;
}
// Dispatch each target once by its native id and judge that target itself:
// its identifier is gone or its layer changed (one reject of a deletion over an
// older insertion only pops the top layer). Stops at the first failure and
// never retries. Returns null on engines without the geometry contract, whose
// callers keep the cursor path unchanged.
function resolveRedlinesByNativeId(indices, expected, action) {
  if (!isWriterDoc() || !supportsReviewGeometry()) return null;
  let current, targets;
  try { current = redlineSnapshot(); targets = nativeRedlineTargets(current, indices, expected); }
  catch (e) { return { error: errStr(e) }; }
  const missing = indices.findIndex(function (i) { return !current.list[Number(i)]; });
  if (missing >= 0) return { error: 'no revision at index ' + indices[missing] };
  if (!targets) return { error: '修订已变化，请刷新后重试' };
  const command = action === 'accept' ? 'AcceptTrackedChange' : 'RejectTrackedChange';
  const dispatcher = css.frame.DispatchHelper.create(context);
  const results = [];
  let stopped = false;
  targets.sort(function (a, b) { return b.index - a.index; });
  for (const t of targets) {
    if (stopped) { results.push({ index: t.index, success: false }); continue; }
    const k = current.list.findIndex(function (s) { return s.identifier === t.identifier; });
    // Resolved together with an earlier target of this command.
    if (k < 0 || current.list[k].layer !== t.layer) { results.push({ index: t.index, success: true }); continue; }
    let ok = false;
    try {
      if (selectRedlineRange(current.list[k].redline, true)) {
        dispatcher.executeDispatch(ctrl.getFrame(), '.uno:' + command, '', 0, [mkProp(command, uint32Any(t.id))]);
        const after = redlineSnapshot(), mine = after.byId.get(t.identifier);
        const others = new Set(targets.map(function (x) { return x.identifier; }));
        others.delete(t.identifier);
        ok = (!mine || mine.layer !== t.layer) && !unexplainedRedlineChange(current, after, k, others);
        current = after;
      }
    } catch (e) { ok = false; }
    results.push({ index: t.index, success: ok });
    if (!ok) stopped = true;
  }
  return { results: results, remaining: current.list.length };
}
function countComments() {
  let n = 0;
  try {
    const en = xModel.getTextFields().createEnumeration();
    while (en.hasMoreElements()) {
      const f = en.nextElement();
      if (f.supportsService && f.supportsService('com.sun.star.text.textfield.Annotation')) n++;
    }
  } catch (e) {}
  return n;
}
// ref 接受两种形状：数字 index（枚举顺序，ReviewPanel 既有用法）或字符串 id
// （批注的 Name，或尚无 Name 时的原生 ParaId——index 在任何一条批注被
// 处置/删除后就会整体前移，同一会话里两次调用之间不可靠）。
function commentAt(ref) {
  if (typeof ref === 'string' && ref !== '') {
    try {
      const en = xModel.getTextFields().createEnumeration();
      let match = null;
      while (en.hasMoreElements()) {
        const f = en.nextElement();
        if (!(f.supportsService && f.supportsService('com.sun.star.text.textfield.Annotation'))) continue;
        if (commentIdOf(f) === ref) {
          if (match) return null; // Ambiguous IDs must never target the wrong comment.
          match = f;
        }
      }
      return match;
    } catch (e) {}
    return null;
  }
  const want = Number(ref);
  if (!(want >= 0)) return null;
  try {
    const en = xModel.getTextFields().createEnumeration();
    let i = 0;
    while (en.hasMoreElements()) {
      const f = en.nextElement();
      if (!(f.supportsService && f.supportsService('com.sun.star.text.textfield.Annotation'))) continue;
      if (i++ === want) return f;
    }
  } catch (e) {}
  return null;
}
function commentIdOf(f) {
  try { const name = String(f.getPropertyValue('Name') || ''); if (name) return name; } catch (e) {}
  // Writer ParaId is the native PostItId in hex, including freshly inserted
  // point comments whose Name is still empty. Reading it does not edit the field.
  try {
    const id = String(f.getPropertyValue('ParaId') || '');
    if (/^[0-9a-f]+$/i.test(id)) return 'postit:' + parseInt(id, 16);
  } catch (e) {}
  return '';
}
// Insert text at the view cursor, honoring '\n' as a PARAGRAPH BREAK.
// XText.insertString does NOT split paragraphs on '\n' (verified against the
// real engine: a multi-line insert landed as ONE paragraph), so multi-paragraph
// inserts must interleave insertControlCharacter(PARAGRAPH_BREAK).
// 写入必须走**光标自己所属的 XText**（vc.getText()），不是 xModel.getText()。
// 正文 XText 只接受属于自己的区间：光标在表格单元格（或页眉/脚注等别的 story）
// 里时，body.insertString(vc,…) 抛 RuntimeException，IME 提交与粘贴就整条静默
// 失败——「表格里打不进字」的病灶（dev-board#627）。insertInlineStyled 一直是
// 这么写的，所以带 markdown 标记的插入在单元格里反而是好的。
function insertTextAtCursor(vc, text) {
  const xText = vc.getText();
  const parts = String(text).split('\n');
  for (let i = 0; i < parts.length; i++) {
    if (i > 0) xText.insertControlCharacter(vc, css.text.ControlCharacter.PARAGRAPH_BREAK, false);
    if (parts[i]) xText.insertString(vc, parts[i], false);
  }
}

// AI「新增一条条款」：text 作为独立新段落落在锚点（无锚点 = 视图光标）所在段落之前/之后
// （p.newParagraph = 'before' | 'after'）。旧路径只能落在锚点文字边界上，模型不会自己补
// 换行，真实评测里 insert → undo 循环到 16–42 轮（gap 2026-11-11 R2）。
// 做法同人按回车：段首/段末先插段落标记再写字，拆出来的新段落沿用原段的段落样式与直接段落
// 格式（编号列表成员也随之），段末拆分时引擎可能换成「下一样式」，所以写完再对齐一次样式。
// 修订开着时段落标记与文字都是插入修订；整个操作一个撤销组，doc_undo 一步撤回。
// 回执带新段落段号（与 get_document_text 同为正文 0 基）与前后相邻段落原文，供模型直接核对。
function insertNewParagraph(p) {
  if (!isWriterDoc()) return tableFail('newParagraph 只适用于 Word 文档');
  const where = p.newParagraph === 'before' ? 'before' : 'after';
  const text = String(p.text || '').replace(/\r\n?/g, '\n').replace(/^\n+|\n+$/g, '');
  if (!text) return tableFail('text 为空，未插入');
  let range;
  if (p.anchor) {
    range = anchorRange(String(p.anchor));
    if (!range) return tableFail('anchor not found: ' + p.anchor);
    const anchorError = anchorEditError(p.anchor, range);
    if (anchorError) return tableFail(anchorError);
  } else range = ctrl.getViewCursor();
  const story = range.getText();
  const at = story.createTextCursorByRange(where === 'before' ? range.getStart() : range.getEnd());
  if (where === 'before') at.gotoStartOfParagraph(false); else at.gotoEndOfParagraph(false);
  let style = '';
  try { style = String(at.getPropertyValue('ParaStyleName') || ''); } catch (e) {}
  const vc = ctrl.getViewCursor();
  let um = null;
  try { um = xModel.getUndoManager(); um.enterUndoContext('插入段落'); } catch (e) { um = null; }
  try {
    story.insertControlCharacter(at, css.text.ControlCharacter.PARAGRAPH_BREAK, false);
    at.collapseToEnd();
    // before：光标在原段段首（分段标记之后），退一格回到刚拆出的空段；after：已在新空段段首。
    if (where === 'before') at.goLeft(1, false);
    vc.gotoRange(at, false);
    if (MD_MARKER_RE.test(text)) insertInlineStyled(vc, text);
    else insertTextAtCursor(vc, text);
    vc.collapseToEnd();
    const lines = text.split('\n').length;
    const block = story.createTextCursorByRange(vc.getEnd());
    block.gotoEndOfParagraph(false);
    block.gotoStartOfParagraph(true);
    for (let i = 1; i < lines; i++) block.gotoPreviousParagraph(true);
    if (style) {
      let now = '';
      try { now = String(block.getPropertyValue('ParaStyleName') || ''); } catch (e) {}
      if (now !== style) { try { block.setPropertyValue('ParaStyleName', style); } catch (e) {} }
    }
    invalidateParaIndex();
    const out = { success: true, inserted: text, newParagraph: where, newParagraphCount: lines, paragraphStyle: style || null };
    const clip = function (s) { s = String(s || ''); return s.length > 200 ? s.slice(0, 200) + '…' : s; };
    withParaIndex(function (ix) {
      let idx = -1;
      try {
        const body = xModel.getText();
        const start = block.getStart();
        for (let i = 0; i < ix.total; i++) {
          if (body.compareRegionStarts(ix.ranges[i].getStart(), start) >= 0 && body.compareRegionEnds(ix.ranges[i].getEnd(), start) <= 0) { idx = i; break; }
        }
      } catch (e) { idx = -1; } // 表格单元格等别的 story：没有正文段号
      if (idx < 0) { out.paragraphAfterEdit = clip(paragraphTextOf(vc)); return; }
      out.newParagraphIndex = idx;
      out.newParagraphText = clip(ix.ranges.slice(idx, idx + lines).map(function (el) { return el.getString(); }).join('\n'));
      if (idx > 0) out.previousParagraph = { index: idx - 1, text: clip(ix.ranges[idx - 1].getString()) };
      if (idx + lines < ix.total) out.nextParagraph = { index: idx + lines, text: clip(ix.ranges[idx + lines].getString()) };
    });
    // 新段落自己的锚点：评测实录（g19 / v01）里模型插完新条款，接着拿插入时用的旧锚点去改「新条款」，
    // 实际改到原段落，再 undo / 重来。回执直接给出覆盖新段落的锚点，后续改新条款就用它。
    try {
      out.newParagraphAnchor = anchorBookmark(block);
      out.anchorNote = p.anchor
        ? '后续修改新段落请用 newParagraphAnchor；' + p.anchor + ' 仍指向原来的文字 / Use newParagraphAnchor for further edits to the new paragraph; ' + p.anchor + ' still points at the original text'
        : '后续修改新段落请用 newParagraphAnchor / Use newParagraphAnchor for further edits to the new paragraph';
    } catch (e) { /* 别的 story 里建书签失败：回执照旧，不影响插入本身 */ }
    return out;
  } finally { if (um) { try { um.leaveUndoContext(); } catch (e) {} } }
}

// 用户手打覆盖选区（Word 语义）：选中一段再敲字 = 选区被删、新字落在原位置。
// 旧实现一律 collapseToEnd 再插，选中的字原样留着、新字跟在后面（用户实测反馈）。
// 只在 replace=true（IME 覆盖层的手打 / 回车 / Tab）时生效；AI 管线不带这个标记，
// 「先选中再 insert_at_cursor = 插在后面」的契约不变。
// 删除走 vc.setString('')：修订开着时记成删除修订（被删的字仍在正文流里，光标
// collapseToEnd 落到删除段之后再插），关着时真删——与 replace_selection 的非最小
// 修订分支同一条路。跨表格这类 setString 抛异常的选区退回引擎原生 .uno:Delete。
// 删 + 插包在同一个撤销组里：一次 Cmd+Z 把选区原样找回来，而不是先撤掉新字、
// 再撤一次才恢复被删的字。
function typeOverSelection(vc, replace, title, insert, text) {
  let sel = '';
  if (replace) {
    const cells = text ? editSelectedCells(text, title || '输入') : null;
    if (cells) return cells.success === false ? cells : Object.assign({ success: true, inserted: text, replacedSelection: cells.deletedText.length }, verifySnapshot());
    try { sel = vc.getString() || ''; } catch (e) { sel = ''; }
  }
  // inside one table cell the view cursor reads '' over selected text (dev-board#2268): typing replaced nothing there
  if (replace && !sel) {
    const cell = cellTextSelection(vc);
    if (cell) {
      try {
        return inUndoStep(title || '输入', function () {
          const had = shownString(cell);
          if (!(untrackedFinal() && deleteShownOnly(cell))) cell.setString('');
          vc.gotoRange(cell.getStart(), false);
          const out = insert();
          if (out && typeof out === 'object') out.replacedSelection = had.length;
          return out;
        });
      } finally { releaseUno(cell); }
    }
  }
  if (!sel) return insert();
  return acrossHiddenMark(function () {
    let um = null;
    try { um = xModel.getUndoManager(); um.enterUndoContext(title || '输入'); } catch (e) { um = null; }
    try {
      try { if (!(untrackedFinal() && deleteShownOnly(vc))) vc.setString(''); } catch (e) { dispatchUno('.uno:Delete'); }
      vc.collapseToEnd();
      const out = insert();
      if (out && typeof out === 'object') out.replacedSelection = sel.length;
      return out;
    } finally {
      if (um) { try { um.leaveUndoContext(); } catch (e) {} }
    }
  }, title || '输入');
}

// 用户在超链接末尾接着打字：新字不能沿用链接的字符样式（教程反馈 82）。
// UNO insertString 不扩张 INetFmt（URL 不会跟过来），但 docx 往返后链接文字带着
// 「Internet link」字符样式这条普通属性，接着打的字会继承它——看上去蓝色下划线，
// 像链接的一部分。只在「光标前一字是链接、后一字不是同一链接」时成立，返回 true。
function atHyperlinkEnd(vc) {
  try {
    const story = vc.getText();
    const before = story.createTextCursorByRange(vc.getStart());
    if (!before.goLeft(1, true)) return false;
    const url = String(before.getPropertyValue('HyperLinkURL') || '');
    if (!url) return false;
    const after = story.createTextCursorByRange(vc.getStart());
    if (!after.goRight(1, true)) return true;
    return String(after.getPropertyValue('HyperLinkURL') || '') !== url;
  } catch (e) { return false; }
}
// 刚落在链接末尾的 text（无换行）恢复成段落自身的字符样式。
function detachTypedFromHyperlink(vc, text) {
  const n = Array.from(text).length;
  if (!n) return;
  try {
    const range = vc.getText().createTextCursorByRange(vc.getEnd());
    if (!range.goLeft(n, true)) return;
    // 只在确实继承到字符样式时才写：多写一次 HyperLinkURL='' 会在 docx 里留下空链接，
    // 重开后反而把这几个字也染成链接样式（真引擎实证）。
    let style = '';
    try { style = String(range.getPropertyValue('CharStyleName') || ''); } catch (e) {}
    if (!style) return;
    withRecordChangesOff(function () { range.setPropertyToDefault('CharStyleName'); });
  } catch (e) {}
}

// ---- 最小修订颗粒度 (minimal redline granularity) ---------------------------
// range.setString(newText) under RecordChanges marks the WHOLE range deleted
// and the WHOLE new text inserted — so a one-char edit in a clause reads as
// "删整段、加整段". minimalEdits computes a char-level minimal edit script
// (common prefix/suffix trim + bounded LCS) and applyMinimalRedline applies
// ONLY the differing runs, so the redline the user reviews is 删"爱"加"恨",
// not 删"我爱你"加"我恨你".
// Returns [{start, delLen, insText}] in OLD-string coordinates, ordered
// RIGHT-TO-LEFT (descending start) so applying them in order never shifts the
// offsets of the edits still pending.
//
// 颗粒度契约（dev-board#365）：按字符（JS code unit）diff，中文不分词——分词/按行
// 都会把「三十日→六十日」退化成整句。diff 用 Myers O((N+M)·D)，代价只随差异步数 D
// 增长，段落再长、只改两个字也只产出两条片段（旧实现是 500x500 的 LCS DP，超过
// 上限就整段一块替换，长条款首尾各改一字会呈现为「整段删除重写」——就是 #365 的病灶）。
// 差异步数上限：Myers 的回溯快照约 D² 个整数。D 超过它说明整段已面目全非（几千字
// 的改写），退化成「掐掉公共前后缀后整块替换」——那本来就是重写。
const MINIMAL_EDITS_MAX_D = 2000;
// Myers 差异（字符级）：返回 [{start, delLen, insText}]（a 的坐标、降序），相邻的
// 删/插已并成一条替换型片段；差异步数超过 maxD 时返回 null。
function myersEdits(a, b, maxD) {
  const N = a.length, M = b.length;
  const limit = Math.min(N + M, maxD);
  const off = limit + 1;
  const v = new Int32Array(2 * limit + 3);
  const snaps = []; // 每一步 d 的 v 快照（k 从 -d-1 到 d+1，下标 = k + d + 1），回溯用
  let D = -1;
  v[off + 1] = 0;
  for (let d = 0; d <= limit && D < 0; d++) {
    for (let k = -d; k <= d; k += 2) {
      let x;
      if (k === -d || (k !== d && v[off + k - 1] < v[off + k + 1])) x = v[off + k + 1];
      else x = v[off + k - 1] + 1;
      let y = x - k;
      while (x < N && y < M && a.charCodeAt(x) === b.charCodeAt(y)) { x++; y++; }
      v[off + k] = x;
      if (x >= N && y >= M) { D = d; break; }
    }
    snaps.push(v.slice(off - d - 1, off + d + 2));
  }
  if (D < 0) return null;
  // 回溯：从终点沿快照往回走，产出降序的单字操作，顺手把相邻操作并成片段。
  const edits = [];
  let cur = null;
  const pushDel = function (at) {
    if (cur && cur.start === at + 1) { cur.start = at; cur.delLen++; }
    else { if (cur) edits.push(cur); cur = { start: at, delLen: 1, insText: '' }; }
  };
  const pushIns = function (at, ch) {
    if (cur && cur.start === at) cur.insText = ch + cur.insText;
    else { if (cur) edits.push(cur); cur = { start: at, delLen: 0, insText: ch }; }
  };
  let x = N, y = M;
  for (let d = D; d > 0; d--) {
    const vp = snaps[d - 1], po = d; // 快照 d-1 的下标 = k + (d-1) + 1 = k + d
    const k = x - y;
    let prevK;
    if (k === -d || (k !== d && vp[po + k - 1] < vp[po + k + 1])) prevK = k + 1; else prevK = k - 1;
    const prevX = vp[po + prevK], prevY = prevX - prevK;
    const down = prevK === k + 1; // down = 插入 b[prevY]；right = 删除 a[prevX]
    const midX = down ? prevX : prevX + 1;
    while (x > midX) { x--; y--; } // 对角线：相同字，不产出操作
    if (down) pushIns(prevX, b.charAt(prevY)); else pushDel(prevX);
    x = prevX; y = prevY;
  }
  if (cur) edits.push(cur);
  return edits;
}
function minimalEdits(oldStr, newStr) {
  const oLen = oldStr.length, nLen = newStr.length;
  let p = 0;
  const maxP = Math.min(oLen, nLen);
  while (p < maxP && oldStr.charCodeAt(p) === newStr.charCodeAt(p)) p++;
  let s = 0;
  while (s < maxP - p && oldStr.charCodeAt(oLen - 1 - s) === newStr.charCodeAt(nLen - 1 - s)) s++;
  const oMid = oldStr.slice(p, oLen - s), nMid = newStr.slice(p, nLen - s);
  if (!oMid && !nMid) return [];
  // 纯插入/纯删除本身就是一条片段；差异步数超上限（面目全非）也退化成整块替换。
  const edits = (!oMid || !nMid) ? null : myersEdits(oMid, nMid, MINIMAL_EDITS_MAX_D);
  if (!edits) return numericTokenEdits(oldStr, newStr, [{ start: p, delLen: oMid.length, insText: nMid }]);
  for (let k = 0; k < edits.length; k++) edits[k].start += p;
  // Cleanup: a SINGLE stray equal char sandwiched between two edits (LCS 在中文
  // 里常捞到巧合的"的/、"之类) makes choppy, confusing redlines — fold it into
  // one combined edit. edits is descending; [k+1] is the LEFT neighbor.
  for (let k = 0; k + 1 < edits.length; ) {
    const right = edits[k], left = edits[k + 1];
    const gap = right.start - (left.start + left.delLen);
    if (gap >= 0 && gap <= 1) {
      left.insText = left.insText + oldStr.slice(left.start + left.delLen, right.start) + right.insText;
      left.delLen = left.delLen + gap + right.delLen;
      edits.splice(k, 1);
    } else k++;
  }
  return numericTokenEdits(oldStr, newStr, edits);
}
// Languages that put spaces between words (dev-board#2866): a word is changed whole. By characters, "Either party"
// → "Seller" came out as "EitheSeller party", struck and inserted letters mixed. A word (letters with their accents,
// digits in front as in 10th, an apostrophe inside) counts as one unit in the diff; Chinese, Japanese, Thai and the
// like, digits, spaces and punctuation stay one character each, so for them nothing changes.
// Only applyMinimalRedline writes these, and only over a word that is one plain piece of text (isPlainPiece below).
const MINIMAL_EDITS_WORD = /[0-9]*(?:(?![\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Bopomofo}\p{Script=Thai}\p{Script=Lao}\p{Script=Khmer}\p{Script=Myanmar}ー])[\p{L}\p{M}])+(?:['’](?:(?![\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Bopomofo}\p{Script=Thai}\p{Script=Lao}\p{Script=Khmer}\p{Script=Myanmar}ー])[\p{L}\p{M}])+)*/gu;
// Returns the units of str as one code each (the same unit has the same code in both texts) and where each begins.
function wordUnits(str, codes) {
  let code = '', i = 0;
  const at = [];
  const add = function (unit) {
    if (!codes.has(unit)) codes.set(unit, codes.size);
    code += String.fromCharCode(codes.get(unit));
    at.push(i);
    i += unit.length;
  };
  for (const m of str.matchAll(MINIMAL_EDITS_WORD)) {
    while (i < m.index) add(str.charAt(i));
    add(m[0]);
  }
  while (i < str.length) add(str.charAt(i));
  at.push(i);
  return { code: code, at: at };
}
function wordEdits(oldStr, newStr) {
  const codes = new Map(), oUnits = wordUnits(oldStr, codes), nUnits = wordUnits(newStr, codes);
  if (codes.size > 0xFFFF) return [{ start: 0, delLen: oldStr.length, insText: newStr }]; // more than a code can hold
  const o = oUnits.code, n = nUnits.code;
  const oLen = o.length, nLen = n.length;
  let p = 0;
  const maxP = Math.min(oLen, nLen);
  while (p < maxP && o.charCodeAt(p) === n.charCodeAt(p)) p++;
  let s = 0;
  while (s < maxP - p && o.charCodeAt(oLen - 1 - s) === n.charCodeAt(nLen - 1 - s)) s++;
  const oMid = o.slice(p, oLen - s), nMid = n.slice(p, nLen - s);
  if (!oMid && !nMid) return [];
  // 纯插入/纯删除本身就是一条片段；差异步数超上限（面目全非）也退化成整块替换。
  const edits = (oMid && nMid && myersEdits(oMid, nMid, MINIMAL_EDITS_MAX_D)) || [{ start: 0, delLen: oMid.length, insText: nMid }];
  // From units back to characters.
  const units = Array.from(codes.keys());
  for (let k = 0; k < edits.length; k++) {
    const e = edits[k], from = p + e.start;
    e.start = oUnits.at[from];
    e.delLen = oUnits.at[from + e.delLen] - e.start;
    e.insText = e.insText.split('').map(function (c) { return units[c.charCodeAt(0)]; }).join('');
  }
  // Cleanup: a SINGLE stray equal char sandwiched between two edits (LCS 在中文
  // 里常捞到巧合的"的/、"之类) makes choppy, confusing redlines — fold it into
  // one combined edit. edits is descending; [k+1] is the LEFT neighbor.
  for (let k = 0; k + 1 < edits.length; ) {
    const right = edits[k], left = edits[k + 1];
    const gap = right.start - (left.start + left.delLen);
    if (gap >= 0 && gap <= 1) {
      left.insText = left.insText + oldStr.slice(left.start + left.delLen, right.start) + right.insText;
      left.delLen = left.delLen + gap + right.delLen;
      edits.splice(k, 1);
    } else k++;
  }
  return wordPhraseEdits(oldStr, numericTokenEdits(oldStr, newStr, edits));
}
// When a stretch counts as rewritten and is replaced whole (dev-board#3097): the shorter text has at least 12 characters
// and less than 20% of it is left in unchanged runs of 3 characters or more. Measured on sentences of contracts: of two
// that have nothing to do with each other, 95 in 100 share no more than 20% that way by chance; of those with half their
// text changed, 95 in 100 keep 30% or more. Runs of 1 or 2 characters (的, 应, 双方) say nothing. Under 12 characters
// (a title, an amount) even shards are read at a glance, and one common word is already a third of the text.
const REWRITTEN_FROM = 12, REWRITTEN_KEPT = 0.2;
// a sentence up to its closing mark, or the rest of a line (a title, a number)
const SENTENCE = /\S(?:[^\n]*?(?:[。！？；!?;]|\.(?=\s|$))|[^\n]*)/g;
// The edits of a text that may hold soft line breaks (dev-board#3097: a bold clause title and its body are one paragraph
// parted by such a break). Sentences and titles that are the same in both, in their order, are never part of an edit;
// what stands between two of them is compared on its own. Same form as wordEdits: positions in oldStr, right to left.
function lineEdits(oldStr, newStr) {
  const x = Array.from(oldStr.matchAll(SENTENCE)), y = Array.from(newStr.matchAll(SENTENCE)), sum = [new Array(y.length + 1).fill(0)];
  for (let i = 1; i <= x.length; i++) {   // the most characters in sentences the first i and the first j have in common
    sum[i] = [0];
    for (let j = 1; j <= y.length; j++) {
      sum[i][j] = Math.max(sum[i - 1][j], sum[i][j - 1], x[i - 1][0] === y[j - 1][0] ? sum[i - 1][j - 1] + x[i - 1][0].length : 0);
    }
  }
  const out = [];
  let i = x.length, j = y.length, endO = oldStr.length, endN = newStr.length;
  const between = function (fromO, fromN) {
    for (const e of changedLineEdits(oldStr.slice(fromO, endO), newStr.slice(fromN, endN))) out.push({ start: fromO + e.start, delLen: e.delLen, insText: e.insText });
  };
  while (i && j) {
    if (x[i - 1][0] === y[j - 1][0]) {
      const same = x[--i], also = y[--j];
      between(same.index + same[0].length, also.index + same[0].length);
      endO = same.index; endN = also.index;
    } else if (sum[i][j] === sum[i - 1][j]) i--;
    else j--;
  }
  between(0, 0);
  return out;
}
// The same for a stretch without a sentence in common. Lines are paired first and each pair is compared on its own, so no
// edit reaches over a break: a title is never tied to words of the body. What keeps next to nothing is replaced whole.
function changedLineEdits(oldStr, newStr) {
  const o = oldStr.split('\n'), n = newStr.split('\n');
  // unchanged characters, counting only stretches of at least min
  const kept = function (line, edits, min) {
    let sum = 0, end = line.length;
    for (const e of edits.concat([{ start: 0, delLen: 0 }])) {
      const gap = end - e.start - e.delLen;
      if (gap >= min) sum += gap;
      end = e.start;
    }
    return sum;
  };
  const compare = function (a, b) {
    const edits = wordEdits(a, b), size = Math.min(a.length, b.length);
    return size >= REWRITTEN_FROM && kept(a, edits, 3) < size * REWRITTEN_KEPT ? [{ start: 0, delLen: a.length, insText: b }] : edits;
  };
  if (o.length === 1 && n.length === 1) return compare(oldStr, newStr);
  let head = 0, tail = 0;
  const most = Math.min(o.length, n.length);
  while (head < most && o[head] === n[head]) head++;
  while (tail < most - head && o[o.length - 1 - tail] === n[n.length - 1 - tail]) tail++;
  const rows = o.length - tail - head, cols = n.length - tail - head;
  const alike = function (a, b) {
    if (a === b) return 1;
    if (!a || !b || rows * cols > 900) return 0;
    const share = kept(a, minimalEdits(a, b), 1) / Math.max(a.length, b.length);
    return share > 0.3 ? share : 0;
  };
  // best[i][j]: the most alike pairing of the changed lines from i and j on
  const like = [], best = [];
  for (let i = rows; i >= 0; i--) {
    best[i] = new Array(cols + 1).fill(0);
    like[i] = [];
    for (let j = cols - 1; j >= 0 && i < rows; j--) {
      like[i][j] = alike(o[head + i], n[head + j]);
      best[i][j] = Math.max(best[i + 1][j], best[i][j + 1], like[i][j] ? like[i][j] + best[i + 1][j + 1] : 0);
    }
  }
  const pairs = [];
  for (let k = 0; k < head; k++) pairs.push([k, k]);
  let i = 0, j = 0, fromO = 0, fromN = 0;
  // Lines between two pairs belong together in their order; with fewer new lines the first old ones are the dropped ones
  const between = function () {
    const count = Math.min(i - fromO, j - fromN);
    for (let k = 0; k < count; k++) pairs.push([head + i - count + k, head + fromN + k]);
  };
  while (i < rows && j < cols) {
    if (like[i][j] && best[i][j] === like[i][j] + best[i + 1][j + 1]) {
      between();
      pairs.push([head + i, head + j]);
      fromO = ++i; fromN = ++j;
    } else if (best[i][j] === best[i + 1][j]) i++;
    else j++;
  }
  i = rows; j = cols;
  between();
  for (let k = tail; k > 0; k--) pairs.push([o.length - k, n.length - k]);
  // A line that is still there, only joined to another or taken out of one: compared as one text
  const oldLeft = o.filter(function (line, k) { return line && !pairs.some(function (p) { return p[0] === k; }); });
  const newLeft = n.filter(function (line, k) { return line && !pairs.some(function (p) { return p[1] === k; }); });
  if (oldLeft.some(function (line) { return newStr.includes(line); }) || newLeft.some(function (line) { return oldStr.includes(line); })) return wordEdits(oldStr, newStr);
  const at = [0];
  for (const line of o) at.push(at[at.length - 1] + line.length + 1);
  const out = [];
  const add = function (e) {   // left to right; edits that touch are one
    const last = out[out.length - 1];
    if (last && last.start + last.delLen === e.start) { last.delLen += e.delLen; last.insText += e.insText; } else out.push(e);
  };
  let doneO = 0, doneN = 0;
  for (const pair of pairs) {
    // lines dropped or added in front of a line that stays go with the break behind them
    if (pair[0] > doneO) add({ start: at[doneO], delLen: at[pair[0]] - at[doneO], insText: '' });
    if (pair[1] > doneN) add({ start: at[pair[0]], delLen: 0, insText: n.slice(doneN, pair[1]).join('\n') + '\n' });
    for (const e of compare(o[pair[0]], n[pair[1]]).reverse()) add({ start: at[pair[0]] + e.start, delLen: e.delLen, insText: e.insText });
    doneO = pair[0] + 1; doneN = pair[1] + 1;
  }
  // those behind the last line that stays go with the break before them
  if (doneO < o.length) add({ start: at[doneO] - 1, delLen: oldStr.length - at[doneO] + 1, insText: '' });
  if (doneN < n.length) add({ start: oldStr.length, delLen: 0, insText: '\n' + n.slice(doneN).join('\n') });
  return out.reverse();
}
// A phrase that was rewritten reads as one replacement, not as word by word with an unchanged "the" or "of" in
// between: two changes become one when fewer than 3 unchanged words or marks part them AND both changes are longer
// than what parts them. Two single words changed in a sentence (Buyer shall pay Seller) stay two changes.
const MINIMAL_EDITS_UNIT = /[0-9]*(?:(?![\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Bopomofo}\p{Script=Thai}\p{Script=Lao}\p{Script=Khmer}\p{Script=Myanmar}ー])[\p{L}\p{M}])+(?:['’](?:(?![\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Bopomofo}\p{Script=Thai}\p{Script=Lao}\p{Script=Khmer}\p{Script=Myanmar}ー])[\p{L}\p{M}])+)*|[0-9]+|\S/gu;
// Never taken into a phrase: characters of languages without spaces, objects in the text, control characters.
const MINIMAL_EDITS_APART = /[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Bopomofo}\p{Script=Thai}\p{Script=Lao}\p{Script=Khmer}\p{Script=Myanmar}ー\p{C}\uFFFC]/u;
function wordPhraseEdits(oldStr, edits) {
  const size = function (str) { return (str.match(MINIMAL_EDITS_UNIT) || []).length; };
  const longer = function (e) { return Math.max(size(oldStr.substr(e.start, e.delLen)), size(e.insText)); };
  const words = function (e) { return (oldStr.substr(e.start, e.delLen) + e.insText).search(MINIMAL_EDITS_WORD) >= 0; };
  for (let k = 0; k + 1 < edits.length; ) {
    const right = edits[k], left = edits[k + 1];
    const between = oldStr.slice(left.start + left.delLen, right.start), gap = size(between);
    if (gap < 3 && gap < longer(left) && gap < longer(right) && words(left) && words(right) && !MINIMAL_EDITS_APART.test(between)) {
      left.delLen = right.start + right.delLen - left.start;
      left.insText += between + right.insText;
      edits.splice(k, 1);
      if (k > 0) k--; // the longer change may now take in its right neighbour
    } else k++;
  }
  // A space both texts have at the edge of a change is not part of it.
  for (const e of edits) {
    if (!words(e)) continue;
    while (e.delLen && oldStr.charAt(e.start) === ' ' && e.insText.charAt(0) === ' ') {
      e.start++; e.delLen--; e.insText = e.insText.slice(1);
    }
    while (e.delLen && oldStr.charAt(e.start + e.delLen - 1) === ' ' && e.insText.slice(-1) === ' ') {
      e.delLen--; e.insText = e.insText.slice(0, -1);
    }
  }
  return edits;
}
// Q23: a figure is redlined as a whole token. Char-level diff turned 70% → 30% into
// struck 7 + inserted 3 + unchanged 0%, which reads as 730%. Any edit that touches a
// number grows over the unchanged digits, numerals, separators and % around it, so the
// redline reads 删 70% 插 30%. Numbers: ASCII/fullwidth digits, Chinese numerals
// (三十日 → 六十日 becomes 删 三十 插 六十), percent/permille, and . , between digits
// (860,000 and 0.5). Text that is not a number keeps the char-level granularity.
const MINIMAL_EDITS_NUMERAL = /[0-9０-９零〇一二三四五六七八九十百千万亿两壹贰叁肆伍陆柒捌玖拾佰仟萬億%％‰]/;
function numericCharAt(str, i) {
  const ch = str.charAt(i);
  if (!ch) return false;
  if (MINIMAL_EDITS_NUMERAL.test(ch)) return true;
  // Group/decimal separators between digits: 1.000,50 (de), 1\u202f000,50 and 12\u00a0500 (fr), 2\u2009000.
  if (ch === '.' || ch === ',' || ch === '．' || ch === '，' || ch === '\u00a0' || ch === '\u202f' || ch === '\u2009') return /[0-9０-９]/.test(str.charAt(i - 1)) && /[0-9０-９]/.test(str.charAt(i + 1));
  return false;
}
function numericTokenEdits(oldStr, newStr, edits) {
  if (!edits.length) return edits;
  // Ascending segments in both coordinates.
  const segs = [];
  let shift = 0;
  for (let k = edits.length - 1; k >= 0; k--) {
    const e = edits[k], ns = e.start + shift;
    segs.push({ os: e.start, oe: e.start + e.delLen, ns: ns, ne: ns + e.insText.length });
    shift += e.insText.length - e.delLen;
  }
  let touched = false;
  for (let k = 0; k < segs.length; k++) {
    const g = segs[k];
    let numeric = false;
    for (let i = g.os; i < g.oe && !numeric; i++) numeric = numericCharAt(oldStr, i);
    for (let i = g.ns; i < g.ne && !numeric; i++) numeric = numericCharAt(newStr, i);
    if (!numeric) continue;
    const leftLimit = k > 0 ? segs[k - 1].oe : 0;
    const rightLimit = k + 1 < segs.length ? segs[k + 1].os : oldStr.length;
    // Unchanged neighbours are equal in both strings, so both sides move together.
    while (g.os > leftLimit && numericCharAt(oldStr, g.os - 1)) { g.os--; g.ns--; touched = true; }
    while (g.oe < rightLimit && numericCharAt(oldStr, g.oe)) { g.oe++; g.ne++; touched = true; }
  }
  if (!touched) return edits;
  const merged = [];
  for (let k = 0; k < segs.length; k++) {
    const g = segs[k], last = merged[merged.length - 1];
    if (last && g.os <= last.oe) { last.oe = g.oe; last.ne = g.ne; } else merged.push(g);
  }
  const out = [];
  for (let k = merged.length - 1; k >= 0; k--) {
    const g = merged[k];
    out.push({ start: g.os, delLen: g.oe - g.os, insText: newStr.slice(g.ns, g.ne) });
  }
  return out;
}
// —— 最小修订比对（dev-board#1126 需求一）的纯判据 ——
// 原生 CompareDocuments 即使 Mode=ByChar 也会把「合成服务协议 → 合成采购协议」
// 这类替换产出成同一起点的一整条 Delete + 一整条 Insert。判据函数只回答一件事：
// 这对删/插文字有没有"确实没动的公共部分"值得保留——有则返回字符级编辑脚本
// （refineComparisonRedlines 据此重写），没有（全删全插、面目全非、纯增删）返回
// null，保持引擎原样。顶层纯函数，单测经 _workerFns.mjs 直接抠出。
function comparisonRefinePlan(oldText, newText) {
  const o = String(oldText == null ? '' : oldText), n = String(newText == null ? '' : newText);
  if (!o || !n || o === n) return null;
  if (/[\r\n]/.test(o) || /[\r\n]/.test(n)) return null; // 跨段改动不是这里的活
  const edits = wordEdits(o, n);
  if (!edits.length) return null;
  let deleted = 0;
  for (let k = 0; k < edits.length; k++) deleted += edits[k].delLen;
  // 没有保留任何旧字符（含公共前后缀为空的整块重写）：最小粒度就是整删整插本身。
  if (deleted >= o.length) return null;
  return edits;
}
// find_replace 全部替换的分流判据：原生 replaceAll 一次只能把「掐掉公共前后缀的中段」
// 整块替换；差异不止一块（甲方→乙方 与 三日→五日 两处）时整块替换会把两处之间没改的
// 字一起删了重打，必须走逐命中的 applyMinimalRedline 路径。
function replaceAllIsSingleBlock(findText, replaceText) {
  const o = String(findText == null ? '' : findText), n = String(replaceText == null ? '' : replaceText);
  const edits = minimalEdits(o, n);
  // A change inside a word (Buyer → Seller) goes hit by hit: only there each word is checked for what it holds
  return edits.length <= 1 && JSON.stringify(edits) === JSON.stringify(wordEdits(o, n));
}
// dev-board#2237: in the user's Final view the view cursor (getString, goRight, keys) counts only the text shown, while
// every model cursor and range also counts the hidden deletions; and to goRight a comment anchor is a character that
// getString leaves out. An offset taken from one and walked with the other lands in the wrong place. This is the text
// of a range as the view shows it, with the live portions it consists of. The caller releases runs.
function shownText(range) {
  const hide = layoutHidesChanges(), runs = [];
  let c = null, paras = null, text = '', hidden = 0, n = 0;
  try {
    c = range.getText().createTextCursorByRange(range);
    paras = c.createEnumeration();
    while (paras.hasMoreElements()) {
      let para = null, portions = null;
      try {
        para = paras.nextElement();
        if (!para.supportsService('com.sun.star.text.Paragraph')) continue;
        if (n++ && !hidden) text += '\n';
        portions = para.createEnumeration();
        while (portions.hasMoreElements()) {
          const t = portions.nextElement();
          let kept = false;
          try {
            const type = String(t.getPropertyValue('TextPortionType'));
            if (type === 'Redline') {
              if (!hide || String(t.getPropertyValue('RedlineType')) !== 'Delete') continue;
              if (t.getPropertyValue('IsStart')) hidden++;
              else if (hidden) hidden--;
              else { text = ''; releaseUno(...runs.splice(0).map(function (r) { return r.range; })); }   // the range begins inside this deletion
              continue;
            }
            const str = hidden ? '' : String(t.getString() || '');
            if (type === 'Text' && str) { runs.push({ shown: text.length, len: str.length, range: t }); kept = true; }
            text += str;
          } finally { if (!kept) releaseUno(t); }
        }
      } finally { releaseUno(portions, para); }
    }
    return { text: text, runs: runs };
  } catch (e) { releaseUno(...runs.map(function (r) { return r.range; })); return null; }
  finally { releaseUno(paras, c); }
}
// The final text of a range for the host: the string itself unless the layout hides deletions in it.
function shownString(range) {
  const t = layoutHidesChanges() ? shownText(range) : null;
  if (!t) return String(range.getString() || '');
  releaseUno(...t.runs.map(function (r) { return r.range; }));
  return t.text;
}
// dev-board#2866 (review of #2716): setString over a whole word rebuilds it, so half-word bold, a link, a footnote, a
// bookmark or the end of a comment in it was lost, and none of these show in the text (a footnote reads as "1").
// True only when the editor's own portions of the piece and one character on each side say it is part of ONE text
// portion, with nothing else inside or touching either end, and no edge of a link there. Any doubt is false.
function isPlainPiece(piece) {
  const own = [];
  const keep = function (o) { own.push(o); return o; };
  try {
    const t = keep(piece.getText()), from = keep(piece.getStart()), to = keep(piece.getEnd());
    const around = keep(t.createTextCursorByRange(from)), end = keep(t.createTextCursorByRange(to));
    around.goLeft(1, false);
    end.goRight(1, false);
    around.gotoRange(end, true);
    let home = 0;
    const paras = keep(around.createEnumeration());
    while (paras.hasMoreElements()) {
      const portions = keep(keep(paras.nextElement()).createEnumeration());
      while (portions.hasMoreElements()) {
        const p = keep(portions.nextElement()), type = String(p.getPropertyValue('TextPortionType'));
        if (type === 'SoftPageBreak') continue; // where the page happens to end, nothing in the text
        const start = keep(p.getStart()), stop = keep(p.getEnd());
        // compareRegionStarts(a, b): 1 = a begins before b, 0 = same place, -1 = after
        const left = t.compareRegionStarts(stop, from), right = t.compareRegionStarts(to, start);
        if (left > 0 || right > 0) continue; // ends before the piece, or begins behind it
        // the marker the AI's search left at the words it found is nothing of the lawyer's (dev-board#3097)
        if (type === 'Bookmark' && (left === 0 || right === 0) && String(keep(p.getPropertyValue('Bookmark')).getName()).startsWith(ANCHOR_PREFIX)) continue;
        if (type !== 'Text') return false;
        const link = String(p.getPropertyValue('HyperLinkURL') || '');
        if (left === 0 || right === 0) { if (link) return false; continue; } // a neighbour
        const begins = t.compareRegionStarts(start, from), ends = t.compareRegionStarts(to, stop);
        if (begins < 0 || ends < 0 || (link && (begins === 0 || ends === 0))) return false;
        home++;
      }
    }
    return home === 1;
  } catch (e) { return false; } finally { releaseUno.apply(null, own); }
}
// The character format a lawyer sees, read from one place and given to new text (dev-board#3097). Written text takes the
// format of the character before it, which is the title's where a bold title ends and the plain body begins.
const CHAR_FORMAT = ['CharBackColor', 'CharCaseMap', 'CharColor', 'CharEscapement', 'CharEscapementHeight', 'CharFontName',
  'CharFontNameAsian', 'CharHeight', 'CharHeightAsian', 'CharHighlight', 'CharPosture', 'CharPostureAsian', 'CharStrikeout',
  'CharStyleName', 'CharUnderline', 'CharWeight', 'CharWeightAsian'];
function plainValue(v) { return v && typeof v === 'object' && v.value !== undefined ? v.value : v; }
// Read and written in one call each: a long clause has many places, and every call crosses into the engine.
function charFormat(range) {
  try {
    const values = range.getPropertyValues(CHAR_FORMAT), states = range.getPropertyStates(CHAR_FORMAT);
    if (values.length === CHAR_FORMAT.length && states.length === CHAR_FORMAT.length) {
      return CHAR_FORMAT.map(function (name, k) {
        return { name: name, value: values[k], inherited: plainValue(states[k]) === 1, key: String(plainValue(values[k])) };
      });
    }
  } catch (e) { /* one by one below */ }
  return CHAR_FORMAT.map(function (name) {
    let value = null, inherited = false;
    try { value = range.getPropertyValue(name); inherited = plainValue(range.getPropertyState(name)) === 1; } catch (e) {} // 1: com.sun.star.beans.PropertyState.DEFAULT_VALUE
    return { name: name, value: value, inherited: inherited, key: String(plainValue(value)) };
  });
}
function sameCharFormat(a, b) { return a.every(function (p, k) { return p.key === b[k].key; }); }
function mixedCharFormat(range) {
  try { return Array.from(range.getPropertyStates(CHAR_FORMAT)).some(function (s) { return plainValue(s) === 2; }); } catch (e) { /* one by one */ }
  return CHAR_FORMAT.some(function (name) { try { return plainValue(range.getPropertyState(name)) === 2; } catch (e) { return false; } }); // 2: AMBIGUOUS_VALUE
}
function setCharFormat(range, format) {
  const now = charFormat(range), differs = format.filter(function (p, k) { return p.key !== now[k].key; });
  differs.forEach(function (p) {
    if (p.inherited) try { range.setPropertyToDefault(p.name); } catch (e) { log('setCharFormat ' + p.name + ': ' + errStr(e)); }
  });
  writeCharFormat(range, differs.filter(function (p) { return !p.inherited; }));
}
function writeCharFormat(range, props) {
  if (!props.length || setPropsBatch(range, props.map(function (p) { return p.name; }), props.map(function (p) { return p.value; }))) return;
  props.forEach(function (p) {
    try { range.setPropertyValue(p.name, p.value); } catch (e) { log('writeCharFormat ' + p.name + ': ' + errStr(e)); }
  });
}
// Every AI command takes the struck text out of the document and puts it back (dev-board#2237); put back behind a bold
// title, text that is plain only because nothing says otherwise turns bold, and rejecting the change leaves it so. Its
// own format is therefore written out before it is struck. It looks the same, so that is not a change to track.
// back: the text was not written after all, the pinned properties (all inherited before) go back to that.
function pinCharFormat(pins, back) {
  if (!pins.length || !recordChangesState(xModel)) return;
  xModel.setPropertyValue('RecordChanges', false);
  try {
    for (const pin of pins) {
      const props = pin.props.filter(function (p) { return p.name !== 'CharStyleName'; }); // no name for "no character style"
      if (!back) writeCharFormat(pin.range, props);
      else for (const p of props) try { pin.range.setPropertyToDefault(p.name); } catch (e) { log('pinCharFormat ' + p.name + ': ' + errStr(e)); }
    }
  } finally { xModel.setPropertyValue('RecordChanges', true); }
  if (!recordChangesState(xModel)) throw new Error('tracked changes could not be turned on again; no text was changed');
}
// New text that replaces text in several formats: how much of it belongs to each of them. A format ends where the
// punctuation it ended with stands in the new text (第二条 费用：); without such a mark the longest old part has it all.
// parts: the old text by format. Returns the length of new text for each part.
function splitByFormat(parts, insText) {
  const out = parts.map(function () { return 0; });
  let from = 0, k = 0;
  for (; k + 1 < parts.length; k++) {
    const last = parts[k].slice(-1), at = /[\p{P}\s]/u.test(last) ? insText.indexOf(last, from) : -1;
    if (at < 0) break;
    out[k] = at + 1 - from;
    from = at + 1;
  }
  let longest = k;
  for (let i = k; i < parts.length; i++) if (parts[i].length > parts[longest].length) longest = i;
  out[longest] += insText.length - from;
  return out;
}
// Is every line break in the range a soft one?
function inOneParagraph(range) {
  let c = null, paras = null;
  try {
    c = range.getText().createTextCursorByRange(range);
    paras = c.createEnumeration();
    releaseUno(paras.nextElement());
    return !paras.hasMoreElements();
  } catch (e) { return false; } finally { releaseUno(paras, c); }
}
// The character in front of the range in its own paragraph, which new text at the start of the range would look like
function characterBefore(range) {
  let c = null;
  try {
    c = range.getText().createTextCursorByRange(range.getStart());
    if (!c.goLeft(1, true) || !inOneParagraph(c)) return null;
    return { text: String(c.getString()), format: charFormat(c) };
  } catch (e) { return null; } finally { releaseUno(c); }
}
// Apply newText onto range as char-granular tracked edits. Returns true when
// handled (caller must NOT also setString), false when the caller should fall
// back to its existing whole-range path. Callers ensure RecordChanges is on.
// dev-board#2237 (review of #2320): in the user's Final view a range's own string also holds the deletions the layout
// hides, so the edit is worked out on the text shown and each piece lands in the live portion it belongs to. Testing
// that the first N characters spell the text shown is not enough: 10[0]0 starts with 100, and 108 pasted over it gave
// 1080. Every piece is placed before anything is written: a piece that cannot be placed (inside a field) leaves the text
// untouched for the caller's whole-range path, and a write that fails half way throws instead of reporting success.
// Soft line breaks (dev-board#3097) are plain characters inside ONE paragraph: goRight counts each as one and
// insertString writes "\n" as one, as the callers' own setString does. A caller that writes a line break as a new
// paragraph (paste, writing suggestions) says asParagraphs and gets false when a break would have to be added.
function applyMinimalRedline(range, newText, asParagraphs) {
  const txt = String(newText == null ? '' : newText);
  let oldText, shown = null;
  // (an AI command or a search runs with the deletions out of the model: its text is the text shown, straight)
  if (layoutHidesChanges() && readShowChanges() !== false) {
    shown = shownText(range);
    if (!shown) return false;
    oldText = shown.text;
  } else { try { oldText = String(range.getString()); } catch (e) { return false; } }
  const plans = [];
  let t = null, startCur = null, pins = [];
  try {
    // Fallbacks: paragraph breaks (getString/goRight 对段界的计数口径不一) and
    // surrogate pairs (goRight steps by engine chars, not JS code units).
    if (/[\r\uD800-\uDFFF]/.test(oldText) || /[\r\uD800-\uDFFF]/.test(txt)) return false;
    if (oldText.includes('\n') && !inOneParagraph(range)) return false;
    if (oldText === txt) return true; // 无差异：不留任何修订痕迹
    if (!oldText.length) return false; // pure insert — caller's path is fine
    const whole = function (list) { return list.length === 1 && list[0].delLen === oldText.length && list[0].start === 0; };
    const words = lineEdits(oldText, txt);
    if (asParagraphs && words.some(function (e) { return e.insText.includes('\n'); })) return false;
    const rewritten = whole(words) && whole(minimalEdits(oldText, txt)); // 全量替换，没有更细的
    const edits = [];
    t = range.getText();
    startCur = t.createTextCursorByRange(range.getStart());
    // Outside Final: does goRight count this range like oldText does? Not with a comment anchor or a field in it; then
    // every piece starts from the text portion it falls in, as in Final.
    let straight = false;
    if (!shown) {
      const all = t.createTextCursorByRange(startCur);
      try { straight = all.goRight(oldText.length, true) && String(all.getString()) === oldText; } finally { releaseUno(all); }
      if (!straight) {
        shown = shownText(range);
        if (!shown || shown.text !== oldText) return false;
      }
    }
    const before = function (k) {   // a cursor in front of character k of oldText
      for (const run of shown.runs) if (k >= run.shown && k < run.shown + run.len) {
        const c = t.createTextCursorByRange(run.range.getStart());
        if (k > run.shown && !c.goRight(k - run.shown, false)) throw new Error('goRight(' + k + ') failed');
        return c;
      }
      throw new Error('character ' + k + ' is not plain text');
    };
    const behind = function (k) { const c = before(k); if (!c.goRight(1, false)) throw new Error('goRight behind ' + k + ' failed'); return c; };
    const place = function (e) {
      let cur;
      if (straight) {
        cur = t.createTextCursorByRange(startCur);
        if (e.start > 0 && !cur.goRight(e.start, false)) throw new Error('goRight(' + e.start + ') failed');
        if (e.delLen > 0 && !(cur.goRight(e.delLen, true) && String(cur.getString()) === oldText.substr(e.start, e.delLen)))
          throw new Error('the text at ' + e.start + ' is not the text to replace');
      } else {
        cur = e.delLen > 0 ? before(e.start) : e.start > 0 ? behind(e.start - 1) : t.createTextCursorByRange(startCur);
        if (e.delLen > 0) { const end = behind(e.start + e.delLen - 1); try { cur.gotoRange(end, true); } finally { releaseUno(end); } }
      }
      return cur;
    };
    const add = function (e) { plans.push(place(e)); edits.push(e); };
    try {
      for (const e of words) {   // right to left: text left of a later piece never moves
        const small = minimalEdits(oldText.substr(e.start, e.delLen), e.insText);
        if (!e.delLen || (small.length === 1 && small[0].delLen === e.delLen)) { add(e); continue; }
        // A change by whole words: only over plain text, otherwise the letters that differ
        let cur = null;
        try { cur = place(e); } catch (err) {}
        if (cur && isPlainPiece(cur)) { plans.push(cur); edits.push(e); continue; }
        releaseUno(cur);
        for (const part of small) add({ start: e.start + part.start, delLen: part.delLen, insText: part.insText });
      }
    } catch (e) { log('applyMinimalRedline: ' + errStr(e) + ' (nothing written)'); return false; }
    // Read before anything is written, null = nothing to do: insert = the formats of the new text [{ len, format }] where
    // it must not simply go on in the format before it; pin = the struck text whose format must be written out.
    const outside = characterBefore(range);
    const formatsOf = function (e, cur) {
      const at = function (from, len, read) { const c = place({ start: from, delLen: len }); try { return read(c); } finally { releaseUno(c); } };
      const end = e.start + e.delLen, from = Math.max(0, e.start - 1), to = e.delLen ? end : Math.min(end + 1, oldText.length);
      const lead = e.start ? null : outside;
      if (!lead && (to - from < 2 || !at(from, to - from, mixedCharFormat))) return null;
      const before = e.start ? at(from, 1, charFormat) : lead && lead.format;
      if (!e.delLen) {   // at the start of a line, or behind punctuation or a space: the text that follows leads
        if (!before || to === end || oldText.charAt(end) === '\n' || !/[\p{P}\s]/u.test(lead ? lead.text : oldText.charAt(from))) return null;
        const next = at(end, 1, charFormat);
        return sameCharFormat(next, before) ? null : { insert: [{ len: e.insText.length, format: next }], pin: [] };
      }
      const old = shownText(cur), parts = [];
      if (!old) return null;
      try {
        for (const r of old.runs) {
          const format = charFormat(r.range), last = parts[parts.length - 1], text = old.text.substr(r.shown, r.len);
          if (last && sameCharFormat(last.format, format)) last.text += text; else parts.push({ text: text, format: format });
        }
      } finally { releaseUno(...old.runs.map(function (r) { return r.range; })); }
      if (parts.map(function (p) { return p.text; }).join('') !== oldText.substr(e.start, e.delLen)) return null;
      if (parts.length < 2 && (!before || sameCharFormat(before, parts[0].format))) return null;
      const lens = splitByFormat(parts.map(function (p) { return p.text; }), e.insText), pin = [];
      let done = e.start;
      for (const p of parts) {
        const props = before ? p.format.filter(function (x, k) { return x.inherited && x.key !== before[k].key; }) : [];
        if (props.length) pin.push({ range: place({ start: done, delLen: p.text.length }), props: props });
        done += p.text.length;
      }
      return { insert: parts.map(function (p, k) { return { len: lens[k], format: p.format }; }).filter(function (p) { return p.len; }), pin: pin };
    };
    const formats = edits.map(function (e, k) {
      try { return formatsOf(e, plans[k]); } catch (err) { log('applyMinimalRedline: format not read: ' + errStr(err)); return null; }
    });
    if (rewritten && !formats[0]) return false; // the caller's own write does it
    pins = [].concat(...formats.map(function (f) { return f ? f.pin : []; }));
    pinCharFormat(pins);
    const writeFormatted = function (e, cur, parts) {
      const at = t.createTextCursorByRange(cur.getEnd());
      let c = null;
      try {
        if (e.delLen) cur.setString('');
        if (!e.insText) return;
        t.insertString(at, e.insText, true);
        if (String(at.getString()) !== e.insText) { log('applyMinimalRedline: new text not found, format left as it is'); return; }
        c = t.createTextCursorByRange(at.getStart());
        for (const part of parts) {
          c.collapseToEnd();
          c.goRight(part.len, true);
          setCharFormat(c, part.format);
        }
      } finally { releaseUno(c, at); }
    };
    let applied = 0;
    try {
      for (let k = 0; k < edits.length; k++) {
        const e = edits[k];
        if (formats[k]) writeFormatted(e, plans[k], formats[k].insert);
        else if (e.delLen > 0) plans[k].setString(e.insText); // 删差异段 + 插新段，一条替换型修订
        else if (e.insText) t.insertString(plans[k], e.insText, false);
        applied++;
      }
    } catch (e) {
      if (!applied) { pinCharFormat(pins, true); return false; }
      throw new Error('the edit was written only in part (' + applied + ' of ' + edits.length + ' pieces): ' + errStr(e));
    }
    return true;
  } finally {
    releaseUno.apply(null, plans.concat([startCur], pins.map(function (p) { return p.range; })));
    if (shown) releaseUno(...shown.runs.map(function (r) { return r.range; }));
  }
}

// ---- 最小修订比对（dev-board#1126 需求一）-----------------------------------
// 原生 CompareDocuments 的产物里，同一起点的「整段 Delete + 整段 Insert」是替换的
// 粗粒度形态。refineComparisonRedlines 把这些对子重写成字符级修订：
//   ① 快照全部修订，按「作者 = 比较作者 + Delete/Insert + 起点重合」配对，用
//      comparisonRefinePlan 判定值得重写；
//   ② 从文档末尾往前逐对处理：先 Reject 插入（去掉新文字），再 Reject 删除（恢复
//      旧文字）——两条同位相连的修订可能被引擎一次连带处理，每次都重新枚举核对；
//   ③ 在恢复出来的旧文字上开 RecordChanges、以比较作者署名走 applyMinimalRedline，
//      只留删「服务」插「采购」这样的最小片段；RecordChanges 复原为比较后的关态。
// 任何一步校验不过（正文没恢复成旧文字、reject 没让条数下降）立即停手，保留原生
// 产物——修不出最小粒度也绝不能把文档改坏。返回成功重写的对数。
function comparisonRedlineTextOf(r, isDelete) {
  try {
    if (isDelete) {
      const hiddenText = r.getPropertyValue('RedlineText');
      if (hiddenText) return String(hiddenText.getString() || '');
    }
    const rs = r.getPropertyValue('RedlineStart'), re = r.getPropertyValue('RedlineEnd');
    if (rs && re) {
      const rc = rs.getText().createTextCursorByRange(rs);
      rc.gotoRange(re, true);
      return String(rc.getString() || '');
    }
  } catch (e) {}
  return '';
}
function rejectRedlineBySelection(r) {
  try {
    const before = countRedlines();
    if (!selectRedlineRange(r, true)) return false;
    css.frame.DispatchHelper.create(context).executeDispatch(ctrl.getFrame(), '.uno:RejectTrackedChange', '', 0, []);
    return countRedlines() < before;
  } catch (e) { return false; }
}
// 拒掉插入后重新枚举：返回仍留在锚点处的同作者同文字删除修订（两条同位相连时
// 引擎可能已把它连带拒掉），没有则 null。绝不用悬空的旧 redline 对象再派发。
function remainingDeleteAtAnchor(author, oldText, anchor) {
  try {
    const en = xModel.getRedlines().createEnumeration();
    const t = anchor.getText();
    while (en.hasMoreElements()) {
      const r = en.nextElement();
      let type = '', a = '';
      try { type = String(r.getPropertyValue('RedlineType')); } catch (e) {}
      try { a = String(r.getPropertyValue('RedlineAuthor')); } catch (e) {}
      if (type !== 'Delete' || a !== author) continue;
      const rs = r.getPropertyValue('RedlineStart');
      if (!rs) continue;
      let near = false;
      try { near = t.compareRegionStarts(rs, anchor) === 0; } catch (e) { near = false; }
      if (near && comparisonRedlineTextOf(r, true) === oldText) return r;
    }
  } catch (e) {}
  return null;
}
function refineComparisonRedlines(authorName, maxPairs) {
  const author = String(authorName == null ? '' : authorName);
  const cap = Math.max(0, Math.min(500, Number(maxPairs) || 200));
  let refined = 0;
  for (let round = 0; round < cap; round++) {
    const dels = [], ins = [];
    try {
      const en = xModel.getRedlines().createEnumeration();
      while (en.hasMoreElements()) {
        const r = en.nextElement();
        let type = '', a = '';
        try { type = String(r.getPropertyValue('RedlineType')); } catch (e) {}
        try { a = String(r.getPropertyValue('RedlineAuthor')); } catch (e) {}
        if (a !== author) continue;
        const rs = r.getPropertyValue('RedlineStart');
        if (!rs) continue;
        const text = comparisonRedlineTextOf(r, type === 'Delete');
        if (!text) continue;
        if (type === 'Delete') dels.push({ redline: r, start: rs, text: text });
        else if (type === 'Insert') ins.push({ redline: r, start: rs, text: text });
      }
    } catch (e) { break; }
    // 配对 + 判定；挑文档里起点最靠后的一对先做（重写会移动后方位置）。
    const pairs = [];
    for (let i = 0; i < ins.length; i++) {
      for (let d = 0; d < dels.length; d++) {
        let same = false;
        try { same = ins[i].start.getText().compareRegionStarts(ins[i].start, dels[d].start) === 0; } catch (e) { same = false; }
        if (!same) continue;
        const plan = comparisonRefinePlan(dels[d].text, ins[i].text);
        if (plan) pairs.push({ insItem: ins[i], delItem: dels[d] });
      }
    }
    if (!pairs.length) break;
    let best = pairs[0];
    for (let k = 1; k < pairs.length; k++) {
      let later = false;
      try { later = best.insItem.start.getText().compareRegionStarts(pairs[k].insItem.start, best.insItem.start) > 0; } catch (e) { later = false; }
      if (later) best = pairs[k];
    }
    const oldText = best.delItem.text, newText = best.insItem.text;
    const anchor = best.delItem.start; // XTextRange 随 reject 自动跟随恢复出来的旧文字
    if (!rejectRedlineBySelection(best.insItem.redline)) break;
    const pendingDelete = remainingDeleteAtAnchor(author, oldText, anchor);
    if (pendingDelete && !rejectRedlineBySelection(pendingDelete)) break;
    // 校验：正文必须恢复成旧文字，否则不动手。
    let restored = null;
    try {
      const t = anchor.getText();
      restored = t.createTextCursorByRange(anchor);
      if (!restored.goRight(oldText.length, true) || String(restored.getString() || '') !== oldText) restored = null;
    } catch (e) { restored = null; }
    if (!restored) { log('refineComparisonRedlines: restored text mismatch, keeping native redlines'); break; }
    try { xModel.setPropertyValue('RecordChanges', true); } catch (e) { break; }
    let applied = false;
    try { setRedlineAuthor(author); applied = applyMinimalRedline(restored, newText); } catch (e) { applied = false; }
    if (!applied) { try { restored.setString(newText); } catch (e) { break; } } // 退化成整块替换修订（与原生形态一致）
    try { xModel.setPropertyValue('RecordChanges', false); } catch (e) {}
    refined++;
  }
  return refined;
}

// Fire a Writer UI command (.uno:*) on the current frame — the engine-native
// path for key-equivalent actions (Backspace/Delete), so revision-mode (redline)
// semantics are the engine's own. zetajs marshalling: create() takes context as
// first arg; the args sequence must be a plain Array (PR#107 rules).
function dispatchUno(url) {
  css.frame.DispatchHelper.create(context).executeDispatch(ctrl.getFrame(), url, '', 0, []);
}

// dev-board#2180: a comment's range ends in an invisible anchor character (text portion
// "AnnotationEnd"). Writer's own Backspace/Delete treat it as a character, so with the caret next to
// it one key press deletes the anchor: untracked, the whole comment silently disappears; tracked,
// the comment loses its range (docx: no commentRangeStart/End). Word deletes the visible character
// and keeps the comment. So, before a caret Backspace/Delete, step the caret over such anchors.
// Runs on every Backspace/Delete: release every UNO handle it takes (dev-board#2166 class leak).
function commentEndBeside(vc, forward) {
  const own = [];
  const keep = (o) => { own.push(o); return o; };
  try {
    const text = keep(vc.getText());
    const c = keep(text.createTextCursorByRange(keep(vc.getEnd())));
    if (!(forward ? c.goRight(1, true) : c.goLeft(1, true))) return false;
    if (String(c.getString() || '') !== '') return false; // a visible character or a paragraph break
    const paras = keep(c.createEnumeration());
    while (paras.hasMoreElements()) {
      const portions = keep(keep(paras.nextElement()).createEnumeration());
      while (portions.hasMoreElements()) {
        if (String(keep(portions.nextElement()).getPropertyValue('TextPortionType')) === 'AnnotationEnd') return true;
      }
    }
  } catch (e) { /* not in running text (frame, drawing object): leave the key alone */
  } finally { releaseUno.apply(null, own); }
  return false;
}
// A click right after a comment's text can leave the view cursor as an invisible selection of just that
// anchor (RC 0.94.1 send-back: caret shown after 型, getString() ''). The key would then delete the selection,
// i.e. the anchor. Such a selection holds no visible text, only AnnotationEnd portions.
function onlyCommentEnds(vc) {
  const own = [];
  const keep = (o) => { own.push(o); return o; };
  try {
    if (String(vc.getString() || '') !== '') return false;
    const c = keep(keep(vc.getText()).createTextCursorByRange(vc));
    const paras = keep(c.createEnumeration());
    let seen = 0;
    while (paras.hasMoreElements()) {
      const portions = keep(keep(paras.nextElement()).createEnumeration());
      while (portions.hasMoreElements()) {
        if (String(keep(portions.nextElement()).getPropertyValue('TextPortionType')) !== 'AnnotationEnd') return false;
        seen++;
      }
    }
    return seen > 0;
  } catch (e) { return false; /* frame, drawing object, table selection: leave the key alone */
  } finally { releaseUno.apply(null, own); }
}
function stepOverCommentEnds(forward) {
  if (!isWriterDoc()) return;
  const vc = ctrl.getViewCursor();
  try {
    if (!vc.isCollapsed()) {
      if (!onlyCommentEnds(vc)) return;
      if (forward) vc.collapseToStart(); else vc.collapseToEnd();
    }
    // Several comments can end at the same place; the bound only guards against a cursor that does not move.
    for (let i = 0; i < 16 && commentEndBeside(vc, forward); i++) {
      if (!(forward ? vc.goRight(1, false) : vc.goLeft(1, false))) return;
    }
  } finally { releaseUno(vc); }
}

// 顶层窗口钉死全屏。画布里只该有正文——不是全屏的 VCL 顶层窗口会画出自己的标题栏
// （「未命名 1 — ZetaOffice Writer」）和边框，正文缩在那个小窗里，用户以为编辑器坏了。
// boot 与换文档（retarget）各调一次，这是全屏的唯一出处。
//
// 顺带记下 v0.44.1 真机走查 D1 的三条真机事实（2026-09-15，24.2.8-zhcn-r5，无头探针）：
//   ① 退出全屏是 `.uno:Escape` 干的，键盘一概不碰也会发生：单独派发一条就够。
//   ② 而且**异步生效**——派发它的那条命令里读回 FullScreen 仍是 true、几何还是
//      800x576，下一条命令（或一轮 20ms 的 macrotask）才看到 785x691 + 标志位 false。
//      所以事后补 ensureFullScreen() 救不回来（只找回标志位，尺寸仍是 785x691），
//      唯一的正解是根本不派发它——见 deselect()。
//   ③ **DOM 按键按落点分两种**：落在覆盖层 `<input>` 上的引擎不管（真 Esc 连按三次，
//      几何与选区都一动不动——打字不会双份进文档也是同一个原因）；落在画布上的引擎
//      收得到（Writer 自己的原生右键弹窗只有那条路关得掉）。Qt 的监听在**冒泡**阶段，
//      宿主一 stopPropagation 它就收不到了。
function ensureFullScreen() {
  try { ctrl.getFrame().getContainerWindow().FullScreen = true; } catch (e) {}
}

// 格式刷（dev-board#2165）：Writer / Calc 走引擎自己的 .uno:FormatPaintbrush——单次刷完
// 引擎自己退出；带 PersistentCopy 常驻，直到再派发一次（开关语义）。状态没有属性可读，
// 只能经 status listener 取一次 State。Impress 上引擎能「上膛」（State=true）却刷不上
// （2026-12-09 真引擎探针：选中形状点目标、文字编辑态拖选目标都不生效），所以 Impress
// 一律报不支持，宿主也不显示按钮——不做「看得见、点了没反应」的按钮。
const FORMAT_PAINTER_URL = '.uno:FormatPaintbrush';
function formatPainterOn() {
  if (isImpressDoc()) return false;
  try {
    const u = new css.util.URL({ Complete: FORMAT_PAINTER_URL });
    const h = { val: u };
    css.util.URLTransformer.create(context).parseStrict(h);
    const url = h.val && h.val.Complete ? h.val : u;
    const d = ctrl.getFrame().queryDispatch(url, '', 0);
    if (!d) return false;
    let on = false;
    const l = zetajs.unoObject([css.frame.XStatusListener], {
      statusChanged(e) { try { on = zetajs.fromAny(e.State) === true; } catch (x) {} },
      disposing() {},
    });
    d.addStatusListener(l, url);
    d.removeStatusListener(l, url);
    return on;
  } catch (e) { return false; }
}
// mode: 'once'（单击：刷一次）| 'sticky'（双击：常驻）| 'off'（再点一次 / Esc）。
function setFormatPainter(mode) {
  const name = 'format_painter_' + mode;
  if (isImpressDoc()) return { success: false, name: name, formatPainter: false, message: 'format painter is not available in presentations' };
  if (formatPainterOn()) dispatchUno(FORMAT_PAINTER_URL); // 已在刷：先关掉（随后重开或就此停）
  if (mode !== 'off') {
    css.frame.DispatchHelper.create(context).executeDispatch(ctrl.getFrame(), FORMAT_PAINTER_URL, '', 0,
      mode === 'sticky' ? [mkProp('PersistentCopy', true)] : []);
  }
  return { success: true, name: name, formatPainter: formatPainterOn() };
}

// 宿主发起的「取消选区」（工具栏 / 菜单，非键盘路径）。**不派发 `.uno:Escape`**
// （v0.44.1 真机走查 D1 真机实证）：那条槽会把全屏帧退出全屏，而且是异步生效的
// ——同一条命令里读回 FullScreen 还是 true、几何还没变，下一条命令才看到 785x691
// 的带标题栏窗口，事后补也补不准（`FullScreen = true` 只找回标志位；setPosSize
// 自己又会退出全屏；`.uno:FullScreen` 是开关语义）。视图光标自己塌陷同样取消选区
// （探针：hadSelection true → false），几何一动不动，成本一次 UNO 调用。
//
// 用户按的那个 Esc 分两路：落在画布上的交给引擎自己的按键处理（关掉 Writer 的原生
// 右键弹窗独此一路，也不碰全屏），落在覆盖层输入框上的（引擎不管那种）才经这条
// 命令取消选区。见 zetaOfficeImeOverlay.js 里 Esc 那一段的说明。
function deselect() {
  try {
    ctrl.getViewCursor().collapseToStart();
    return { success: true, name: 'escape' };
  } catch (e) { return { success: false, name: 'escape', message: '取消选区失败: ' + errStr(e) }; }
}

// 缩放上下限。LO 自身允许 20%..600%，越界写进去引擎会自己夹，但夹之前会先按
// 非法值重排一次版；在 JS 侧先夹住，捏合手势连发时不至于抖。
const ZOOM_MIN = 20, ZOOM_MAX = 600;
// 用户自己定的缩放（工具栏 / 捏合 / Cmd+加减号），set_zoom{fit} 只在它之下收。
// 绑定 xModel：换文档后作废，新文档以打开时的缩放为准。
let zoomPref = { model: null, value: 100 };

// LO 自己的 chrome（自建工具栏要关掉的那些）。singlemode-* 是选中表格/图片时
// 自动冒出来的上下文工具栏——逐项关的时候必须连它们一起关，否则一选中表格就
// 又钻出一条老气的工具栏。真机枚举所得（LayoutManager.getElements）。
//
// **真正会冒出来的是 *objectbar 这一族，不是 singlemode-*（v0.44.1 真机走查 D2 真机实证，
// 2026-09-15，24.2.8-zhcn-r5）**：boot 时 getElements 只有 standardbar / textobjectbar /
// menubar / statusbar 是可见的，11 条 singlemode-* 早已创建且不可见（所以 hideElement
// 对它们有效，e2e 一直是绿的）；而光标一进表格单元格，引擎当场创建并显示
// `private:resource/toolbar/tableobjectbar`——这个名字过去根本不在表里，谁都没藏过它。
// 「定位」类跳转会拉起同族的 navigationobjectbar（箭头 + 对象类型列表那条）。
// 下面这一组就是经典 Writer 的上下文工具栏全名，逐个 createElement 过、引擎都认。
const CHROME_URLS = {
  menubar: 'private:resource/menubar/menubar',
  statusbar: 'private:resource/statusbar/statusbar',
  toolbars: [
    'private:resource/toolbar/standardbar',
    'private:resource/toolbar/textobjectbar',
    'private:resource/toolbar/findbar',
    'private:resource/toolbar/singlemode-ole',
    'private:resource/toolbar/singlemode-draw',
    'private:resource/toolbar/singlemode-form',
    'private:resource/toolbar/singlemode-text',
    'private:resource/toolbar/singlemode-frame',
    'private:resource/toolbar/singlemode-media',
    'private:resource/toolbar/singlemode-table',
    'private:resource/toolbar/singlemode-graphic',
    'private:resource/toolbar/singlemode-drawtext',
    'private:resource/toolbar/singlemode-annotation',
    'private:resource/toolbar/singlemode-printpreview',
    // 经典上下文工具栏（引擎按上下文自己拉起来的那一族）
    'private:resource/toolbar/tableobjectbar',
    'private:resource/toolbar/navigationobjectbar',
    'private:resource/toolbar/graphicobjectbar',
    'private:resource/toolbar/frameobjectbar',
    'private:resource/toolbar/oleobjectbar',
    'private:resource/toolbar/drawingobjectbar',
    'private:resource/toolbar/drawtextobjectbar',
    'private:resource/toolbar/bezierobjectbar',
    'private:resource/toolbar/numobjectbar',
    'private:resource/toolbar/previewobjectbar',
    'private:resource/toolbar/fullscreenbar',
    'private:resource/toolbar/changes',
    // Calc / Impress 经典与上下文工具栏
    'private:resource/toolbar/formatobjectbar',
    'private:resource/toolbar/calcobjectbar',
    'private:resource/toolbar/inputbar',
    'private:resource/toolbar/formtextobjectbar',
    'private:resource/toolbar/formobjectbar',
    'private:resource/toolbar/formcontrols',
    'private:resource/toolbar/formdesign',
    'private:resource/toolbar/moreformcontrols',
    'private:resource/toolbar/slideviewtoolbar',
    'private:resource/toolbar/slideviewobjectbar',
    'private:resource/toolbar/outlinetoolbar',
    'private:resource/toolbar/masterviewtoolbar',
    'private:resource/toolbar/commontaskbar',
    'private:resource/toolbar/optionsbar',
    'private:resource/toolbar/gluepointsobjectbar',
    'private:resource/toolbar/3dobjectsbar',
    'private:resource/toolbar/extrusionobjectbar',
    'private:resource/toolbar/fontworkobjectbar',
    'private:resource/toolbar/mediaobjectbar',
  ],
};

// 「显示」侧也永远不放出来的工具栏（BUG-33 / v0.49.0 真机 C4 观察 8）：fullscreenbar 就是
// 左上角那条只有一个「全屏」按钮的浮条——顶层窗口被 ensureFullScreen() 钉成全屏，引擎认为
// 该给用户一个退出全屏的把手；点它等于把画布退回带标题栏的小窗（见 ensureFullScreen 注释）。
// 原生菜单逃生开关要的是经典菜单栏和两排工具栏，不是这条。它仍留在 CHROME_URLS 里，藏的一侧照旧 create+hide。
const CHROME_NEVER_SHOWN = ['private:resource/toolbar/fullscreenbar'];

// NATIVE_MENU_BLOCKED（下面 pruneMenuContainer 要用）定义在「Native comment requests」段里：
// 派发拦截器也读它，而那一段会被单测整段抠出来单独跑（tests/revision-view/native-comment-interceptor.test.mjs）。

// 菜单条目是 PropertyValue 序列：CommandURL / Label / Type（1 = 分隔线）/ ItemDescriptorContainer（子菜单）。
function menuEntryProp(entry, name) {
  const props = zetajs.fromAny(entry) || [];
  for (let i = 0; i < props.length; i++) {
    if (props[i] && props[i].Name === name) return zetajs.fromAny(props[i].Value);
  }
  return null;
}

// 递归删掉 NATIVE_MENU_BLOCKED 里的条目；删过东西的那一层顺手收拾开头、结尾与连续的分隔线。返回删掉的条数。
function pruneMenuContainer(container) {
  let removed = 0, here = 0;
  for (let i = container.getCount() - 1; i >= 0; i--) {
    let entry = null;
    try { entry = container.getByIndex(i); } catch (e) { continue; }
    const cmd = String(menuEntryProp(entry, 'CommandURL') || '');
    if (NATIVE_MENU_BLOCKED.indexOf(cmd) >= 0) {
      try { container.removeByIndex(i); here++; } catch (e) {}
      continue;
    }
    const sub = menuEntryProp(entry, 'ItemDescriptorContainer');
    if (sub) { try { removed += pruneMenuContainer(sub); } catch (e) {} }
  }
  if (here > 0) {
    const isSep = (i) => { try { return Number(menuEntryProp(container.getByIndex(i), 'Type')) === 1; } catch (e) { return false; } };
    for (let i = container.getCount() - 1; i >= 0; i--) {
      const last = i === container.getCount() - 1;
      if (isSep(i) && (i === 0 || last || isSep(i + 1))) { try { container.removeByIndex(i); } catch (e) {} }
    }
  }
  return removed + here;
}

// 裁的是本 frame 菜单栏元素自己的一份 settings（XUIElementSettings），不动模块级 UI 配置。
// 菜单栏元素还没创建、或引擎不接这套接口时静默返回 0——藏不成顶多多几条菜单，不能把 set_chrome 带崩。
function pruneNativeMenu(lm) {
  try {
    const el = lm.getElement(CHROME_URLS.menubar);
    if (!el) return 0;
    const settings = el.getSettings(true);
    if (!settings) return 0;
    const n = pruneMenuContainer(settings);
    if (n > 0) el.setSettings(settings);
    return n;
  } catch (e) { return 0; }
}

// Desktop-keyboard parity set for the IME overlay's ui_command action — an
// ALLOWLIST map (name -> .uno: slot), deliberately NOT a raw dispatch
// passthrough. Toggles (bold/italic/underline) are the engine's own, so
// collapsed-cursor and mixed-selection semantics match the desktop app.
//
// 自建工具栏（见 docs/superpowers/specs/2026-08-14-editor-chrome-self-built-toolbar.md）
// 的按钮同样走这张表。**白名单是安全边界，不许改成任意 .uno: 透传**——那等于把
// 宿主 DOM 变成引擎的任意命令通道。新增按钮就在这里加一行。
const UI_COMMANDS = {
  select_all: '.uno:SelectAll',
  bold: '.uno:Bold', italic: '.uno:Italic', underline: '.uno:Underline',
  line_start: '.uno:GoToStartOfLine', line_end: '.uno:GoToEndOfLine',
  // (2nd sweep) the rest of the desktop key surface — all engine-verified:
  line_break: '.uno:InsertLinebreak',                     // Shift+Enter 软回车
  word_left: '.uno:GoToPrevWord', word_right: '.uno:GoToNextWord',
  word_left_sel: '.uno:WordLeftSel', word_right_sel: '.uno:WordRightSel',
  line_start_sel: '.uno:StartOfLineSel', line_end_sel: '.uno:EndOfLineSel',
  // escape（取消选区）**不在这张表里**：它不是一条 .uno: 派发，见 ui_command。
  page_up: '.uno:PageUp', page_down: '.uno:PageDown',
  // ---- [P1 自建工具栏] 字符格式 ----
  strikeout: '.uno:Strikeout',
  superscript: '.uno:SuperScript', subscript: '.uno:SubScript',
  // 字号增大/减小**不走 .uno:Grow/.uno:Shrink**——本引擎上这两个槽是哑弹，
  // 派发不报错也不改 CharHeight（真机实证 12→12）。宿主用 get_ui_state 读到
  // 当前字号再调 format_selection{sizePt} 自己步进，别留成点了没反应的按钮。
  clear_formatting: '.uno:ResetAttributes',               // 清除直接格式
  case_upper: '.uno:ChangeCaseToUpper', case_lower: '.uno:ChangeCaseToLower',
  // ---- [P1 自建工具栏] 段落格式 ----
  align_left: '.uno:LeftPara', align_center: '.uno:CenterPara',
  align_right: '.uno:RightPara', align_justify: '.uno:JustifyPara',
  indent_more: '.uno:IncrementIndent', indent_less: '.uno:DecrementIndent',
  bullet_list: '.uno:DefaultBullet', number_list: '.uno:DefaultNumbering',
  // ---- [P1 自建工具栏] 插入 / 视图 ----
  page_break: '.uno:InsertPagebreak',
  formatting_marks: '.uno:ControlCodes',                  // 显示/隐藏格式标记
  update_fields: '.uno:UpdateFields',                     // F9，见 fieldUpdateDispatch；只对可编辑的 Writer 文档
};

// Where a range sits in a table: { tableIndex (0-based), row (1-based), cell: 'B6' } as doc_table_* take them, or null in
// the body text. An AI that empties one cell must not report the row as deleted (dev-board#3097).
// `names`: the document's table names in order, filled on first use, for callers that ask about many ranges.
function tableCellOf(range, names) {
  let cell = null, table = null, tables = null;
  try {
    cell = range.getPropertyValue('Cell'); table = range.getPropertyValue('TextTable');
    if (!cell || !table) return null;
    names = names || [];
    if (!names.length) {
      tables = xModel.getTextTables();
      for (let i = 0; i < tables.getCount(); i++) { const t = tables.getByIndex(i); names.push(String(t.getName())); releaseUno(t); }
    }
    const at = { tableIndex: names.indexOf(String(table.getName())), cell: String(cell.getPropertyValue('CellName')) };
    const ref = parseCellRef(at.cell); // null for a split cell ("A1.1.2"): no plain row number
    if (ref) at.row = ref.row + 1;
    return at;
  } catch (e) { return null; } finally { releaseUno(cell, table, tables); }
}
// Shared verification snapshot returned by mutating commands: where the cursor
// is now + the paragraph as it reads AFTER the edit ("改完看一眼").
function verifySnapshot() {
  invalidateParaIndex(); // 写原语刚改过文档，段落索引不可信（modified 监听器之外再补一刀）
  try {
    const vc = ctrl.getViewCursor();
    const out = { paragraphAfterEdit: finalParagraphTextOf(vc), selectedText: layoutHidesChanges() ? shownString(vc) : vc.getString() };
    const cell = out.paragraphAfterEdit === '' ? tableCellOf(vc) : null;
    if (cell) out.tableCell = cell;
    return out;
  } catch (e) { return {}; }
}

// ---- 格式原语的取值映射 ------------------------------------------------------
const HIGHLIGHT_COLORS = { // CharHighlight RGB; 'none' clears (-1)
  yellow: 0xFFFF00, green: 0x00FF00, cyan: 0x00FFFF, magenta: 0xFF00FF,
  red: 0xFF0000, blue: 0x0000FF, gray: 0xC0C0C0, none: -1,
};
function parseColor(v, names) {
  if (v == null) return null;
  const s = String(v).trim().toLowerCase();
  if (names && s in names) return names[s];
  if (s === 'auto') return -1;
  const m = s.match(/^#?([0-9a-f]{6})$/);
  return m ? parseInt(m[1], 16) : null;
}
// Set a char property together with its Asian/Complex siblings so CJK runs
// (the product's main language) pick up the format too.
// 文字颜色：pptx/xlsx/docx 里常见主题色（schemeClr dk1 等）。LO 24.2 只写 CharColor 时主题链接仍在，
// 导出照样写回主题色，用户看到的颜色没变（office-tier1 实测「改成红色」落盘仍是 dk1）。
// 写具体颜色时同时把 CharColorTheme 置 -1 断开主题；auto(-1) 不动主题。
function setCharColor(ps, color) {
  ps.setPropertyValue('CharColor', color);
  if (color === -1) return;
  try {
    const info = ps.getPropertySetInfo && ps.getPropertySetInfo();
    if (info && info.hasPropertyByName('CharColorTheme')) ps.setPropertyValue('CharColorTheme', new zetajs.Any(zetajs.type.short, -1));
  } catch (e) { /* 无主题属性的对象（图表标题等）照常 */ }
}
// Calc 单元格字体颜色：工作簿默认样式带主题色（openpyxl/Excel 生成的 xlsx 常见）时，单元格区域没有
// CharColorTheme，API 写 CharColor 断不开 CharComplexColor 的主题链接，导出仍是 <color theme="1"/>。
// 走界面同一条 .uno:Color 派发（真引擎实测导出 rgb="FFC00000"），失败再退回属性写入。
function setCalcFontColor(range, color) {
  if (color !== -1) {
    try {
      ctrl.select(range);
      css.frame.DispatchHelper.create(context).executeDispatch(ctrl.getFrame(), '.uno:Color', '', 0, [mkProp('Color', color)]);
      if (Number(range.getPropertyValue('CharColor')) === color) return;
    } catch (e) { /* 退回属性写入 */ }
  }
  setCharColor(range, color);
}
function setCharProp(ps, base, value) {
  ps.setPropertyValue(base, value);
  for (const sfx of ['Asian', 'Complex']) {
    try { ps.setPropertyValue(base + sfx, value); } catch (e) { /* not all props have siblings */ }
  }
}
// dev-board#2519：字体框按文字的书写系统显示中文或西文字体。书写系统由引擎的 i18n BreakIterator
// 判定——Writer/Calc/Impress 排版时就是按它给每段文字挑 CharFontName 还是 CharFontNameAsian，
// 所以框里显示的就是这段文字实际用的那个字体。弱字符（数字、空格、标点）没有自己的书写系统，
// 引擎按前面最近的强字符处理（段首按后面的），这里同样处理。
let scriptBreakIter = null;
function scriptBreakIterator() {
  if (!scriptBreakIter) scriptBreakIter = css.i18n.BreakIterator.create(context);
  return scriptBreakIter;
}
// ScriptType：1 = LATIN，2 = ASIAN，3 = COMPLEX，4 = WEAK。
const SCRIPT_KIND = { 1: 'latin', 2: 'asian', 3: 'complex' };
// 纯函数：text 里各段强书写系统，按出现顺序、相邻去重。typeAt(text, i) 给第 i 个字的类型，
// endAt(text, i, type) 给这一段同类字之后的位置（引擎 endOfScript）。stopAtTwo：见到两种就停。
function strongScriptRuns(text, typeAt, endAt, stopAtTwo) {
  const runs = [];
  for (let i = 0; i < text.length;) {
    const t = Number(typeAt(text, i));
    const kind = SCRIPT_KIND[t];
    if (kind && runs.indexOf(kind) < 0) { runs.push(kind); if (stopAtTwo && runs.length > 1) break; }
    const next = Number(endAt(text, i, t));
    i = next > i ? next : i + 1;
  }
  return runs;
}
// 纯函数：text 里最后一个强字符的书写系统，从尾部往前一段一段跳（beginAt = 引擎 beginOfScript），
// 通常一两次引擎调用就够。
function lastStrongScript(text, typeAt, beginAt) {
  for (let i = text.length - 1; i >= 0;) {
    const t = Number(typeAt(text, i));
    if (SCRIPT_KIND[t]) return SCRIPT_KIND[t];
    const b = Number(beginAt(text, i, t));
    i = (b >= 0 && b < i ? b : i) - 1;
  }
  return '';
}
// 引擎把制表符、回车、换行（还有竖制表符、换页）算成 LATIN；它们不是文字，按空格（弱字符）处理，
// 否则制表符后的光标、跨行 / 跨段 / 跨单元格的中文选区都会被判成西文或 mixed（PR 2424 评审实测）。
const SCRIPT_NOT_TEXT = /[\t\n\v\f\r\u0085\u2028\u2029]/g;
// 纯函数：选区（selected 非空）或光标处的书写系统。返回 'asian' | 'latin' | 'complex' | 'mixed' | ''。
// 选区里有两种强书写系统为 'mixed'；选区里只有弱字符、或光标处，看光标前最近的强字符，没有再看后面。
// selected / before / after 可以是函数：用到才读（光标前就有强字符时不读后面）。
// selected 也可以是 { text, partial }：partial 表示选区太长、只读了头尾。这时读到的部分已有两种
// 书写系统就是 'mixed'，否则是 ''（不知道）——没读到的中间可能是另一种，不能按一部分当全体。
function scriptKindAt(selected, before, after, typeAt, endAt, beginAt) {
  const val = (v) => String((typeof v === 'function' ? v() : v) || '').replace(SCRIPT_NOT_TEXT, ' ');
  const partial = !!(selected && typeof selected === 'object' && selected.partial);
  const sel = val(selected && typeof selected === 'object' ? selected.text : selected);
  if (sel) {
    const runs = strongScriptRuns(sel, typeAt, endAt, true);
    if (runs.length > 1) return 'mixed';
    if (partial) return '';
    if (runs.length === 1) return runs[0];
  } else if (partial) return '';
  const back = lastStrongScript(val(before), typeAt, beginAt);
  if (back) return back;
  const fwd = strongScriptRuns(val(after), typeAt, endAt, true);
  return fwd.length ? fwd[0] : '';
}
// get_ui_state 每次选区变化都跑：选区至多读 2 × SCRIPT_READ_CHARS 个字（更长的只读头尾，结果按
// 「不知道」处理，见 scriptKindAt），光标前后各至多 SCRIPT_READ_CHARS 个字；不对整段或整个选区
// getString（全选几百页时那一下就是十几毫秒）。
const SCRIPT_READ_CHARS = 400;
function engineScriptKind(selected, before, after) {
  try {
    const bi = scriptBreakIterator();
    return scriptKindAt(selected, before, after,
      (s, i) => bi.getScriptType(s, i), (s, i, t) => bi.endOfScript(s, i, t), (s, i, t) => bi.beginOfScript(s, i, t));
  } catch (e) { return ''; }
}
// 从 range 往右（dir > 0）或往左读至多 SCRIPT_READ_CHARS 个字。goRight/goLeft 走不满时
// （离文本头尾不到这么多字）退到 gotoEnd/gotoStart，这时剩下的本来就不到这么多字。
function readNearRange(xText, range, dir) {
  let c = null;
  try {
    c = xText.createTextCursorByRange(range);
    const moved = dir > 0 ? c.goRight(SCRIPT_READ_CHARS, true) : c.goLeft(SCRIPT_READ_CHARS, true);
    if (!moved) { c.gotoRange(range, false); if (dir > 0) c.gotoEnd(true); else c.gotoStart(true); }
    return String(c.getString() || '');
  } catch (e) { return ''; } finally { releaseUno(c); }
}
// 形状 / 单元格的文字：不超过 2 × SCRIPT_READ_CHARS 个字就读全文，更长的只读头尾并标 partial。
// 这两种文字上 goRight 走不满就一步不走、回 false（引擎实测），所以「能往右走 2N+1 个字」就是「比 2N 长」。
function textEnds(xText) {
  let c = null;
  try {
    c = xText.createTextCursor();
    c.gotoStart(false);
    if (!c.goRight(2 * SCRIPT_READ_CHARS + 1, false)) { c.gotoStart(false); c.gotoEnd(true); return { text: String(c.getString() || ''), partial: false }; }
    c.gotoStart(false); c.goRight(SCRIPT_READ_CHARS, true);
    const head = String(c.getString() || '');
    c.gotoEnd(false); c.goLeft(SCRIPT_READ_CHARS, true);
    return { text: head + ' ' + String(c.getString() || ''), partial: true };
  } catch (e) { return { text: '', partial: true }; } finally { releaseUno(c); }
}
const PARA_BREAK = /[\r\n\u2029]/;
// Writer：选区头尾 + 选区起点前 / 终点后同一段的文字（各至多 SCRIPT_READ_CHARS 字，用到才读）。
function writerScriptKind(vc) {
  let t = null, s = null, e = null, head = null;
  try {
    t = vc.getText();
    s = vc.getStart(); e = vc.getEnd();
    let selected = '';
    let collapsed = true;
    try { collapsed = !!vc.isCollapsed(); } catch (err) { collapsed = false; }
    if (!collapsed) {
      // 选区不超过 2N 个字：从起点往右走 2N 个字走不满（到了文本末尾），或走到了选区终点之后。
      // Writer 的 goRight 走不满时停在能走到的地方并回 false。比较不了（跨文本）按太长处理。
      head = t.createTextCursorByRange(s);
      let whole = !head.goRight(2 * SCRIPT_READ_CHARS, false);
      if (!whole) { try { whole = t.compareRegionStarts(head, e) <= 0; } catch (err) {} }
      if (whole) { head.gotoRange(s, false); head.gotoRange(e, true); selected = { text: String(head.getString() || ''), partial: false }; }
      else {
        head.gotoRange(s, false); head.goRight(SCRIPT_READ_CHARS, true);
        selected = { text: String(head.getString() || '') + ' ' + readNearRange(t, e, -1), partial: true };
      }
    }
    const before = () => { const b = readNearRange(t, s, -1); const cut = b.search(/[\r\n\u2029][^\r\n\u2029]*$/); return cut >= 0 ? b.slice(cut + 1) : b; };
    const after = () => { const a = readNearRange(t, e, 1); const end = a.search(PARA_BREAK); return end >= 0 ? a.slice(0, end) : a; };
    return engineScriptKind(selected, before, after);
  } catch (err) { return ''; } finally { releaseUno(head, s, e); }
}
// Calc：单元格就是一段文字。区域至多读 200 格；更多的格不读，按「不知道」处理（显示西文字体、改字体三种一起设）。
// 数字格也算进去：数字由引擎按西文显示（BreakIterator 把 ASCII 数字算成 LATIN），中文配数字的区域是 mixed。
const SCRIPT_MAX_CELLS = 200;
function calcScriptKind(selInfo) {
  let selected = { text: '', partial: true };
  try {
    const cells = selInfo.rowCount * selInfo.colCount;
    if (cells <= 1 && selInfo.cell) selected = textEnds(selInfo.cell);
    else if (cells <= SCRIPT_MAX_CELLS && selInfo.selRange && typeof selInfo.selRange.getDataArray === 'function') {
      const parts = [];
      for (const row of Array.from(selInfo.selRange.getDataArray() || [])) {
        for (const v of Array.from(row || [])) {
          if (typeof v === 'string') parts.push(v);
          else if (typeof v === 'number' && isFinite(v)) parts.push(String(v));
        }
      }
      selected = { text: parts.join(' '), partial: false };
    }
  } catch (err) { selected = { text: '', partial: true }; }
  return engineScriptKind(selected, '', '');
}
// Impress：工具栏的字体作用于整个形状的文字（format_selection → slide_format_text 不带 anchorText），按形状文字的头尾判定。
function impressScriptKind(shape, textRange) {
  let selected = '', t = null;
  try {
    t = shape ? shape.getText() : textRange ? textRange.getText() : null;
    if (t) selected = textEnds(t);
  } catch (err) { selected = { text: '', partial: true }; }
  // a kept reference keeps the shape's text cache (releaseImpressRead)
  if (t && t !== shape && t !== textRange) releaseUno(t);
  return engineScriptKind(selected, '', '');
}
// 中文字号名 → 磅值映射（兼容「小四」「小四号」「四号」「五号」「三号」「小三」等律师常用口令）
const CN_FONT_SIZE_PT = {
  '初号': 42, '小初': 36, '一号': 26, '小一': 24, '二号': 22, '小二': 18,
  '三号': 16, '小三': 15, '四号': 14, '小四': 12, '五号': 10.5, '小五': 9,
  '六号': 7.5, '小六': 6.5, '七号': 5.5, '八号': 5,
};
function parseFontSizePt(v) {
  if (v == null) return null;
  if (typeof v === 'number') return (isFinite(v) && v > 0) ? v : null;
  const s = String(v).trim();
  if (!s) return null;
  const key = s.replace(/号$/, '');
  if (CN_FONT_SIZE_PT[s] != null) return CN_FONT_SIZE_PT[s];
  if (CN_FONT_SIZE_PT[key] != null) return CN_FONT_SIZE_PT[key];
  if (CN_FONT_SIZE_PT[key + '号'] != null) return CN_FONT_SIZE_PT[key + '号'];
  const num = Number(s.replace(/(pt|磅|号)$/i, '').trim());
  return (isFinite(num) && num > 0) ? num : null;
}
// docx 里有没有样式部件：只看 ZIP 中央目录的文件名，不解压。读不出目录时当作有（不动文档）。
function docxHasStyles(u8) {
  for (let i = u8.length - 22; i >= 0 && i >= u8.length - 65557; i--) {
    if (u8[i] !== 0x50 || u8[i + 1] !== 0x4b || u8[i + 2] !== 5 || u8[i + 3] !== 6) continue;
    const view = new DataView(u8.buffer, u8.byteOffset + i, 22);
    const size = view.getUint32(12, true), start = view.getUint32(16, true);
    if (start + size > i) return true;
    let names = '';
    for (let k = start; k < start + size; k++) names += String.fromCharCode(u8[k]);
    return names.toLowerCase().includes('/styles.xml');
  }
  return true;
}
// 外来 docx 缺哪一层 Word 缺省（dev-board#2357、#2375）。用引擎自带的 ZIP 读样式部件，读不出来当作都有（不动文档）：
// all：没有样式部件，或样式部件里没有 docDefaults——Word 按自己的 Normal 模板显示；
// runs：有 docDefaults 但没有 rPrDefault——字体字号 Word 取自己的 Normal 模板（段落缺省有就照文件，没有也取模板）；
// para：有 docDefaults 但没有 pPrDefault——字号照文件，段落间距 Word 用自己的（英文版段后 8 磅、1.16 倍行距），
//       而引擎导出总会写一个 pPrDefault，存盘后 Word 改按 0 磅单倍排，分页跟着变。
// asian / complex：缺省字体里写没写中文、复杂文种字体（含主题字体；写成空名也算没写）。没写时 Word 自己挑。
// ZIP 里一个部件的原始字节，按字节一一对应成字符串（UTF-8 不解码）；没有这个部件返回 null。用引擎自带的 ZIP 读取。
function zipEntryByteString(url, name) {
  const zip = css.packages.zip.ZipFileAccess.createWithURL(context, url);
  if (!zip.hasByName(name)) return null;
  const stream = zip.getByName(name);
  const chunks = [];
  for (;;) {
    const out = {};
    const n = stream.readBytes(out, 65536);
    if (!(n > 0)) break;
    chunks.push(out.val);
  }
  try { stream.closeInput(); } catch (e) {}
  let text = '';
  for (const c of chunks) for (let i = 0; i < c.length; i++) text += String.fromCharCode(c[i] & 0xff);
  return text;
}
function docxMissingWordDefaults(u8, url) {
  if (!docxHasStyles(u8)) return { all: true, para: false, asian: true, complex: true };
  const text = zipEntryByteString(url, 'word/styles.xml');
  if (text == null) return { all: false, para: false, asian: false, complex: false };
  if (!/<(?:\w+:)?docDefaults[\s>\/]/.test(text)) return { all: true, para: false, asian: true, complex: true };
  const hasPPrDefault = /<(?:\w+:)?pPrDefault[\s>\/]/.test(text);
  if (!/<(?:\w+:)?rPrDefault[\s>\/]/.test(text)) return { all: false, runs: true, para: !hasPPrDefault, asian: false, complex: true };
  const rPrDefault = (/<(?:\w+:)?rPrDefault[\s>][\s\S]*?<\/(?:\w+:)?rPrDefault>/.exec(text) || [''])[0];
  const fonts = (/<(?:\w+:)?rFonts\s[^>]*>/.exec(rPrDefault) || [''])[0];
  return { all: false, para: !hasPPrDefault,
    asian: !/\s(?:\w+:)?eastAsia(?:Theme)?="[^"]/.test(fonts), complex: !/\s(?:\w+:)?cs(?:theme)?="[^"]/.test(fonts) };
}
// 没有样式部件的外来 docx（dev-board#2357）：引擎自带中文 10.5、西文 11，而 docx 只存得下一个缺省字号，
// 存盘后字号与分页都会变。按文件正文定一套固定的缺省（产品决定）：汉字占字母与汉字的一半及以上用中文版
// Word 的缺省（见下面的开关），否则（含空文件）用英文版 Microsoft 365 Word 的 12 磅 Aptos、段后 8 磅、1.16 倍行距。
// 两者都开着 Word 缺省的孤行控制。打开时就设好，只管屏幕：存盘由 restoreStatedDocx 去掉原文件没写的缺省（#2352）。
// 开关（owner 12-16 决定打开，dev-board#2375）：以中文为主的这类文件，屏幕上照中文 Windows Word 的实测样子显示
// （11 磅等线、段后 8 磅、1.16 倍，G-9）。关着就是 #2357 的 10.5 磅、0 磅单倍。只影响屏幕，存盘不写这些缺省（#2352）。
function noStylesDocxProfile(text) {
  const ZH_SCREEN_LIKE_WINDOWS_WORD = true;
  const han = (String(text).match(/\p{Script=Han}/gu) || []).length;
  const letters = (String(text).match(/\p{L}/gu) || []).length;
  if (han > 0 && han * 2 >= letters) return ZH_SCREEN_LIKE_WINDOWS_WORD
    ? { lang: 'zh', pt: 11, latin: '等线', asian: '等线', afterMm: 282, linePct: 116 }
    : { lang: 'zh', pt: 10.5, latin: '等线', asian: '等线' };
  return { lang: 'en', pt: 12, latin: 'Aptos', asian: 'DengXian', afterMm: 282, linePct: 116 };
}
function setRunDefaults(d, p) {
  for (const k of ['CharHeight', 'CharHeightAsian', 'CharHeightComplex']) d.setPropertyValue(k, new zetajs.Any(zetajs.type.float, p.pt));
  d.setPropertyValue('CharFontName', p.latin);
  d.setPropertyValue('CharFontNameAsian', p.asian);
}
function applyNoStylesDefaults(model) {
  const p = noStylesDocxProfile(model.getText().getString());
  const d = model.createInstance('com.sun.star.text.Defaults');
  setRunDefaults(d, p);
  // Word 缺省开着孤行控制（段落首尾至少两行同页），引擎缺省是关的，不补会让分页跟 Word 不一样
  for (const k of ['ParaWidows', 'ParaOrphans']) d.setPropertyValue(k, new zetajs.Any(zetajs.type.byte, 2));
  if (p.afterMm != null) {
    d.setPropertyValue('ParaBottomMargin', p.afterMm);
    d.setPropertyValue('ParaLineSpacing', new css.style.LineSpacing({ Mode: css.style.LineSpacingMode.PROP, Height: p.linePct }));
  }
  log('load_document: 无样式部件，按' + (p.lang === 'zh' ? '中文' : '西文') + '缺省 ' + p.pt + ' 磅 / no styles part, ' + p.lang + ' defaults');
}
// 有 docDefaults、没有 pPrDefault 的外来 docx（dev-board#2375）：字号字体照文件，只补 Word 的段落缺省。
// 与上面同一个按正文定的口径：都用段后 8 磅、1.16 倍行距（中文在开关关着时保持 0 磅单倍）；都开孤行控制。
function applyWordParaDefaults(model) {
  const p = noStylesDocxProfile(model.getText().getString());
  const d = model.createInstance('com.sun.star.text.Defaults');
  for (const k of ['ParaWidows', 'ParaOrphans']) d.setPropertyValue(k, new zetajs.Any(zetajs.type.byte, 2));
  if (p.afterMm != null) {
    d.setPropertyValue('ParaBottomMargin', p.afterMm);
    d.setPropertyValue('ParaLineSpacing', new css.style.LineSpacing({ Mode: css.style.LineSpacingMode.PROP, Height: p.linePct }));
  }
  log('load_document: 无段落缺省，按' + (p.lang === 'zh' ? '中文' : '西文') + ' Word 补 / no pPrDefault, ' + p.lang + ' paragraph defaults');
}
// 文件没写中文/复杂文种字体时，引擎按界面语言挑一个本机字体占位（中文界面 OpenSymbol、英文界面 DejaVu Math TeX Gyre），
// 存盘会写成 eastAsia="OpenSymbol"，Word 再换成宋体（dev-board#2375）。屏幕上的字体不动（换个名字回退字体就变，
// 各机器字体不同，重排结果也不同），只在导出时把缺省字体里的占位名改写成空名：Word 把空名当作没写（引擎导出还带
// 主题部件，属性删掉的话 Word 改取主题里的宋体）。文件写的是空名时（含我们存过的）引擎会用空名，这里换回占位字体，
// 屏幕跟没写时一样，重开不跳。占位名按属性记下：eastAsia / cs → [引擎属性, 占位名]。每次打开文档都重记。
let standInScriptFonts = {};
let engineScriptFonts = null;
// 引擎给新文档的中文/复杂文种缺省字体（即占位字体）：建一个不挂窗口的空文档读一次，缓存。
function engineDefaultScriptFonts() {
  if (engineScriptFonts) return engineScriptFonts;
  const doc = context.getServiceManager().createInstanceWithContext('com.sun.star.text.TextDocument', context);
  try {
    doc.initNew();
    const d = doc.createInstance('com.sun.star.text.Defaults');
    engineScriptFonts = { CharFontNameAsian: String(d.getPropertyValue('CharFontNameAsian')), CharFontNameComplex: String(d.getPropertyValue('CharFontNameComplex')) };
  } finally { try { doc.close(true); } catch (e) { try { doc.dispose(); } catch (e2) {} } }
  return engineScriptFonts;
}
function recordStandInScriptFonts(model, missing) {
  const d = model.createInstance('com.sun.star.text.Defaults');
  let normal = null;
  try { normal = model.getStyleFamilies().getByName('ParagraphStyles').getByName('Standard'); } catch (e) {}
  for (const [attr, prop, unnamed] of [['eastAsia', 'CharFontNameAsian', missing.asian && !missing.all], ['cs', 'CharFontNameComplex', missing.complex]]) {
    if (!unnamed) continue;
    let name = String(d.getPropertyValue(prop));
    if (!name) { name = engineDefaultScriptFonts()[prop]; if (name) d.setPropertyValue(prop, name); }
    if (!name) continue;
    standInScriptFonts[attr] = [prop, name];
    // 我们存过的文件，缺省段落样式里也写着空名（导出时抄了缺省字体），同样换回占位字体
    try { if (normal && !String(normal.getPropertyValue(prop))) normal.setPropertyValue(prop, name); } catch (e) {}
  }
  if (Object.keys(standInScriptFonts).length) log('load_document: 文件没写的文种字体，导出时不写占位名 / unnamed script fonts, stand-ins ' + JSON.stringify(standInScriptFonts));
}
// 纯函数：styles.xml（字节串）里缺省字体（rPrDefault）和缺省段落样式（导出时把缺省字体抄了一份）的 rFonts，
// 把值等于占位名的属性改写成空名；别的样式不动。names：attr → 占位名（已是 UTF-8 字节串）。
function dropDocDefaultFonts(xml, names) {
  for (const re of [/<w:rPrDefault>[\s\S]*?<\/w:rPrDefault>/, /<w:style (?=[^>]*w:type="paragraph")(?=[^>]*w:default="1")[^>]*>[\s\S]*?<\/w:style>/]) {
    const block = re.exec(xml);
    if (!block) continue;
    const tag = /<w:rFonts\s[^>]*>/.exec(block[0]);
    if (!tag) continue;
    let out = tag[0];
    for (const attr in names) {
      const v = String(names[attr]).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
      out = out.split(' w:' + attr + '="' + v + '"').join(' w:' + attr + '=""');
    }
    const at = block.index + tag.index;
    xml = xml.slice(0, at) + out + xml.slice(at + tag[0].length);
  }
  return xml;
}
function crc32Bytes(u8) {
  let c = -1;
  for (let i = 0; i < u8.length; i++) {
    c ^= u8[i];
    for (let k = 0; k < 8; k++) c = (c >>> 1) ^ (0xEDB88320 & -(c & 1));
  }
  return (c ^ -1) >>> 0;
}
// 纯函数：改写 ZIP 里的部件。changes：部件名 → 新内容（Uint8Array 不压缩存放；{ raw, deflated } 按 deflate 存放）
// 或 null（删掉这个部件）；
// 其余部件原样拷贝。changes 里有找不到的部件、或不认识的格式时返回 null。
function zipRewrite(u8, changes) {
  const dv = new DataView(u8.buffer, u8.byteOffset, u8.byteLength);
  let eocd = -1;
  for (let i = u8.length - 22; i >= 0 && i >= u8.length - 65557; i--) if (dv.getUint32(i, true) === 0x06054b50) { eocd = i; break; }
  if (eocd < 0) return null;
  const count = dv.getUint16(eocd + 10, true), cdOff = dv.getUint32(eocd + 16, true);
  const entries = [];
  for (let i = 0, p = cdOff; i < count; i++) {
    if (dv.getUint32(p, true) !== 0x02014b50) return null;
    const nameLen = dv.getUint16(p + 28, true), len = 46 + nameLen + dv.getUint16(p + 30, true) + dv.getUint16(p + 32, true);
    entries.push({ cd: p, len: len, local: dv.getUint32(p + 42, true), nameLen: nameLen, name: String.fromCharCode.apply(null, u8.subarray(p + 46, p + 46 + nameLen)) });
    p += len;
  }
  for (const name in changes) if (!entries.some(e => e.name === name)) return null;
  const byLocal = entries.slice().sort((a, b) => a.local - b.local);
  byLocal.forEach((e, i) => { e.end = i + 1 < byLocal.length ? byLocal[i + 1].local : cdOff; });
  const parts = [];
  let size = 0;
  for (const e of byLocal) {
    const change = Object.prototype.hasOwnProperty.call(changes, e.name) ? changes[e.name] : undefined;
    if (change === null) { e.dropped = true; continue; }
    e.newLocal = size;
    let part;
    if (change) {
      // Uint8Array：不压缩存放（方法 0）；{ raw, deflated }：deflate 压缩（方法 8），CRC 与原长按 raw 算
      const raw = change.raw || change, stored = change.deflated || raw;
      e.method = change.deflated ? 8 : 0; e.crc = crc32Bytes(raw); e.size = raw.length; e.csize = stored.length;
      const nameBytes = u8.subarray(e.cd + 46, e.cd + 46 + e.nameLen);
      part = new Uint8Array(30 + nameBytes.length + stored.length);
      const h = new DataView(part.buffer);
      h.setUint32(0, 0x04034b50, true); h.setUint16(4, 20, true); h.setUint16(6, dv.getUint16(e.cd + 8, true) & 0x0800, true);
      h.setUint16(8, e.method, true); h.setUint32(10, dv.getUint32(e.cd + 12, true), true);
      h.setUint32(14, e.crc, true); h.setUint32(18, e.csize, true); h.setUint32(22, e.size, true);
      h.setUint16(26, nameBytes.length, true); h.setUint16(28, 0, true);
      part.set(nameBytes, 30); part.set(stored, 30 + nameBytes.length);
    } else part = u8.subarray(e.local, e.end);
    parts.push(part); size += part.length;
  }
  const cdStart = size;
  let kept = 0;
  for (const e of entries) {
    if (e.dropped) continue;
    const rec = u8.slice(e.cd, e.cd + e.len), h = new DataView(rec.buffer);
    h.setUint32(42, e.newLocal, true);
    if (e.crc != null) {
      h.setUint16(8, h.getUint16(8, true) & 0x0800, true); h.setUint16(10, e.method, true);
      h.setUint32(16, e.crc, true); h.setUint32(20, e.csize, true); h.setUint32(24, e.size, true);
    }
    parts.push(rec); size += rec.length; kept++;
  }
  const tail = u8.slice(eocd), t = new DataView(tail.buffer);
  t.setUint16(8, kept, true); t.setUint16(10, kept, true);
  t.setUint32(12, size - cdStart, true); t.setUint32(16, cdStart, true);
  parts.push(tail); size += tail.length;
  const out = new Uint8Array(size);
  let off = 0;
  for (const part of parts) { out.set(part, off); off += part.length; }
  return out;
}

// ---- 存盘只写回原文件写过的缺省（dev-board#2375 续）-------------------------------------------------
// 没写缺省字体、字号、段距的外来 docx，每种 Word 用自己的缺省显示：中文 Windows Word 是 11 磅等线、段后 8 磅、
// 1.16 倍；英文 Mac Word 是 12 磅 Aptos、段后 8 磅、1.16 倍（G-9 实测）。存盘写死任何一套，别的 Word 就变样。
// 所以导出后把引擎替文件补写的缺省删回去：styles.xml 的 docDefaults 和缺省段落样式里，原文件（docDefaults 或缺省
// 段落样式任一处）没写的属性不写；原文件没有主题部件就去掉引擎生成的主题，有的话放回原文件的主题（引擎重写的
// 主题丢了按文种的字体表，Windows Word 中文字体跟着变）。打开后缺省字体字号段距被改过（AI 改正文样式等）就不删，
// 照常写出改动。屏幕上的样子仍按 noStylesDocxProfile，与存盘无关。
let statedDocx = null; // { styles: 原 styles.xml 字节串或 null, theme: 原主题字节串或 null, snapshot: 打开后缺省的快照 }
// 纯函数：一段属性内容里每个直接子元素的本地名 → 写过的属性本地名（同名元素取并集）。
function xmlChildAttrs(inner) {
  const out = {};
  if (!inner) return out;
  const flat = inner.replace(/<(\w+:)?rPr[\s>][\s\S]*?<\/(\w+:)?rPr>/g, '');
  const re = /<(?:\w+:)?(\w+)((?:\s[^>]*?)?)\/?>/g;
  let m;
  while ((m = re.exec(flat))) {
    const set = out[m[1]] || (out[m[1]] = []);
    const ar = /\s(?:\w+:)?(\w+)=/g;
    let a;
    while ((a = ar.exec(m[2]))) if (set.indexOf(a[1]) < 0) set.push(a[1]);
  }
  return out;
}
function xmlInner(block, tag) {
  const m = new RegExp('<(?:\\w+:)?' + tag + '(?:\\s[^>]*)?>([\\s\\S]*?)</(?:\\w+:)?' + tag + '>').exec(block || '');
  return m ? m[1] : '';
}
function defaultParaStyleBlock(xml) {
  const styles = String(xml).match(/<(?:\w+:)?style\s[^>]*>[\s\S]*?<\/(?:\w+:)?style>/g) || [];
  const paras = styles.filter(b => /^<(?:\w+:)?style\s[^>]*(?:\w+:)?type="paragraph"/.test(b));
  return paras.find(b => /^<(?:\w+:)?style\s[^>]*(?:\w+:)?default="(?:1|true|on)"/.test(b))
    || paras.find(b => /^<(?:\w+:)?style\s[^>]*(?:\w+:)?styleId="Normal"/.test(b)) || null;
}
// 纯函数：原文件的 styles.xml（null = 没有样式部件）写了哪些缺省。rPr/pPr 为 null 表示那一层整个没写。
function statedDefaults(xml) {
  if (xml == null) return { docDefaults: false, rPr: null, pPr: null, normalR: {}, normalP: {} };
  const dd = /<(?:\w+:)?docDefaults(?:\s[^>]*)?(?:\/>|>([\s\S]*?)<\/(?:\w+:)?docDefaults>)/.exec(xml);
  const inner = dd ? (dd[1] || '') : '';
  const rBlock = /<(?:\w+:)?rPrDefault(?:\s[^>]*)?(?:\/>|>([\s\S]*?)<\/(?:\w+:)?rPrDefault>)/.exec(inner);
  const pBlock = /<(?:\w+:)?pPrDefault(?:\s[^>]*)?(?:\/>|>([\s\S]*?)<\/(?:\w+:)?pPrDefault>)/.exec(inner);
  const normal = defaultParaStyleBlock(xml) || '';
  const normalBody = normal.replace(/^<[^>]*>/, '');
  return {
    docDefaults: !!dd,
    rPr: rBlock ? xmlChildAttrs(xmlInner(rBlock[0], 'rPr')) : null,
    pPr: pBlock ? xmlChildAttrs(xmlInner(pBlock[0], 'pPr')) : null,
    normalR: xmlChildAttrs(xmlInner(normalBody.replace(/<(\w+:)?pPr[\s>][\s\S]*?<\/(\w+:)?pPr>/, ''), 'rPr')),
    normalP: xmlChildAttrs(xmlInner(normalBody, 'pPr')),
  };
}
// 纯函数：一段属性内容里，props 列出的元素只留 allowed（本地名 → 属性本地名）写过的元素和属性。
function pruneProps(inner, props, allowed) {
  return inner.replace(/<w:(\w+)((?:\s[^>]*?)?)\/>/g, (all, tag, attrs) => {
    if (props.indexOf(tag) < 0) return all;
    const keep = allowed[tag];
    if (!keep) return '';
    const kept = (attrs.match(/\s[\w:]+="[^"]*"/g) || []).filter(a => keep.indexOf(/\s(?:\w+:)?(\w+)=/.exec(a)[1]) >= 0);
    return '<w:' + tag + kept.join('') + '/>';
  });
}
function mergeAttrs(a, b) {
  const out = {};
  for (const src of [a || {}, b || {}]) for (const k in src) out[k] = Array.from(new Set((out[k] || []).concat(src[k])));
  return out;
}
function pruneWrapped(block, tag, props, allowed) {
  return block.replace(new RegExp('(<w:' + tag + '(?:\\s[^>]*)?>)([\\s\\S]*?)(</w:' + tag + '>)'), (all, open, inner, close) => open + pruneProps(inner, props, allowed) + close);
}
// 纯函数：导出的 styles.xml（w: 前缀）按原文件写过的缺省删掉引擎补写的那部分（见上）。
function pruneUnstatedDefaults(xml, stated) {
  const STATED_RUN_PROPS = ['rFonts', 'sz', 'szCs', 'kern', 'lang', 'color'];
  const STATED_PARA_PROPS = ['spacing', 'widowControl', 'suppressAutoHyphens'];
  const runAllowed = mergeAttrs(stated.rPr, stated.normalR), paraAllowed = mergeAttrs(stated.pPr, stated.normalP);
  let out = xml;
  if (!stated.docDefaults) out = out.replace(/<w:docDefaults(?:\s[^>]*)?(?:\/>|>[\s\S]*?<\/w:docDefaults>)/, '');
  else {
    out = out.replace(/<w:docDefaults>[\s\S]*?<\/w:docDefaults>/, dd => {
      let next = dd;
      if (stated.rPr == null) next = next.replace(/<w:rPrDefault(?:\s[^>]*)?(?:\/>|>[\s\S]*?<\/w:rPrDefault>)/, '');
      else next = next.replace(/<w:rPrDefault>[\s\S]*?<\/w:rPrDefault>/, b => pruneWrapped(b, 'rPr', STATED_RUN_PROPS, runAllowed));
      if (stated.pPr == null) next = next.replace(/<w:pPrDefault(?:\s[^>]*)?(?:\/>|>[\s\S]*?<\/w:pPrDefault>)/, '');
      else next = next.replace(/<w:pPrDefault>[\s\S]*?<\/w:pPrDefault>/, b => pruneWrapped(b, 'pPr', STATED_PARA_PROPS, paraAllowed));
      return next;
    });
  }
  const normal = defaultParaStyleBlock(out);
  if (normal) {
    let next = pruneWrapped(normal, 'pPr', STATED_PARA_PROPS, paraAllowed);
    next = next.replace(/(<w:rPr(?:\s[^>]*)?>)([\s\S]*?)(<\/w:rPr>)(?![\s\S]*<w:rPr)/, (all, open, inner, close) => open + pruneProps(inner, STATED_RUN_PROPS, runAllowed) + close);
    out = out.replace(normal, next);
  }
  return out;
}
// 打开后缺省（Defaults 与默认段落样式）的快照：导出时不同说明用户或 AI 改过，照常写出。
function defaultsSnapshot(model) {
  const keys = ['CharHeight', 'CharHeightAsian', 'CharHeightComplex', 'CharFontName', 'CharFontNameAsian', 'CharFontNameComplex',
    'ParaTopMargin', 'ParaBottomMargin', 'ParaWidows', 'ParaOrphans'];
  const take = o => keys.map(k => { try { return String(o.getPropertyValue(k)); } catch (e) { return '?'; } }).join('|') + '|' +
    (() => { try { const l = o.getPropertyValue('ParaLineSpacing'); return l.Mode + '/' + l.Height; } catch (e) { return '?'; } })();
  let normal = null;
  try { normal = model.getStyleFamilies().getByName('ParagraphStyles').getByName('Standard'); } catch (e) {}
  return take(model.createInstance('com.sun.star.text.Defaults')) + '#' + (normal ? take(normal) : '');
}
function recordStatedDocx(model, url) {
  statedDocx = null;
  const styles = zipEntryByteString(url, 'word/styles.xml');
  const zip = css.packages.zip.ZipFileAccess.createWithURL(context, url);
  const names = zip.getElementNames ? Array.from(zip.getElementNames()) : [];
  const themeName = names.find(n => /^word\/theme\/[^/]+\.xml$/.test(String(n)));
  const settings = zipEntryByteString(url, 'word/settings.xml');
  statedDocx = { styles: styles, stated: statedDefaults(styles), theme: themeName ? zipEntryByteString(url, String(themeName)) : null, snapshot: defaultsSnapshot(model),
    autoHyphenation: settings == null ? null : ((/<(?:\w+:)?autoHyphenation(?:\s[^>]*)?\/>/.exec(settings) || [null])[0]),
    documentProtection: settings == null ? null : ((/<(?:\w+:)?documentProtection(?:\s[^>]*)?\/>/.exec(settings) || [null])[0]) };
  const custom = zipEntryByteString(url, 'docProps/custom.xml');
  statedDocx.hasCustomProps = custom != null;
  statedDocx.markedFinal = custom != null && /name="_MarkAsFinal"/.test(custom);
}
// 纯函数：文档保护（限制编辑）照原文件原样写回（dev-board#2430）。引擎导出会去掉「只允许修订」的保护，其余的把
// hash、salt 写空并丢掉新式的 algorithmName/hashValue/saltValue/spinCount，Word 里原密码失效、「只读」再也解不开。
// original：原文件 settings.xml 里的元素原文（没有就是 null，存盘也不写）。引擎没写时按架构顺序插在
// trackRevisions / doNotTrackMoves / doNotTrackFormatting 之后，没有这些就放在 defaultTabStop 之前，再不然放在末尾。
function restoreDocumentProtection(xml, original) {
  const re = /<w:documentProtection(?:\s[^>]*)?\/>/;
  if (re.test(xml)) return xml.replace(re, () => original || '');
  if (!original) return xml;
  const after = /<w:(?:trackRevisions|doNotTrackMoves|doNotTrackFormatting)(?:\s[^>]*)?\/>(?![\s\S]*<w:(?:trackRevisions|doNotTrackMoves|doNotTrackFormatting)[\s/>])/.exec(xml);
  if (after) return xml.slice(0, after.index + after[0].length) + original + xml.slice(after.index + after[0].length);
  const before = /<w:defaultTabStop[\s/>]/.exec(xml) || /<\/w:settings>/.exec(xml);
  return before ? xml.slice(0, before.index) + original + xml.slice(before.index) : xml;
}
// 纯函数：custom.xml 里删掉 _MarkAsFinal 这一条属性，其余原样。
function dropMarkAsFinal(xml) {
  return xml.replace(/<property\s[^>]*name="_MarkAsFinal"[^>]*>[\s\S]*?<\/property>/, '');
}
function byteStringToU8(s) {
  const u = new Uint8Array(s.length);
  for (let i = 0; i < s.length; i++) u[i] = s.charCodeAt(i);
  return u;
}
// 导出后按原文件改写：缺省只留原文件写过的、主题放回原样或去掉、占位字体名写成空名（dropDocDefaultFonts）。
// 返回要改的部件（部件名 → 新内容或 null = 删掉），没有要改的返回 null。读 xModel 的部分都在这里同步做完。
function statedDocxChanges(u8) {
  const url = 'file:///tmp/ai_export_stated.docx';
  const sfa = css.ucb.SimpleFileAccess.create(context);
  try { if (sfa.exists(url)) sfa.kill(url); } catch (e) {}
  const stream = css.io.SequenceInputStream.createStreamFromSequence(context, Array.from(new Int8Array(u8.buffer, u8.byteOffset, u8.byteLength)));
  sfa.writeFile(url, stream);
  try { stream.closeInput(); } catch (e) {}
  const changes = {};
  try {
    const d = xModel.createInstance('com.sun.star.text.Defaults'), names = {};
    for (const attr in standInScriptFonts) {
      const [prop, standIn] = standInScriptFonts[attr];
      if (String(d.getPropertyValue(prop)) === standIn) names[attr] = unescape(encodeURIComponent(standIn));
    }
    const styles = zipEntryByteString(url, 'word/styles.xml');
    if (styles != null && statedDocx) {
      let next = styles;
      if (defaultsSnapshot(xModel) === statedDocx.snapshot) next = pruneUnstatedDefaults(next, statedDocx.stated);
      else log('export_document: 缺省打开后改过，照常写出 / defaults edited since open, kept');
      if (Object.keys(names).length) next = dropDocDefaultFonts(next, names);
      if (next !== styles) changes['word/styles.xml'] = byteStringToU8(next);
    } else if (styles != null && Object.keys(names).length) {
      const next = dropDocDefaultFonts(styles, names);
      if (next !== styles) changes['word/styles.xml'] = byteStringToU8(next);
    }
    if (statedDocx) {
      let removeThemeFontLang = false;
      const zip = css.packages.zip.ZipFileAccess.createWithURL(context, url);
      const themeName = Array.from(zip.getElementNames()).map(String).find(n => /^word\/theme\/[^/]+\.xml$/.test(n));
      if (themeName && statedDocx.theme != null) changes[themeName] = byteStringToU8(statedDocx.theme);
      else if (themeName && statedDocx.theme == null) {
        changes[themeName] = null;
        const target = themeName.slice('word/'.length);
        const rels = zipEntryByteString(url, 'word/_rels/document.xml.rels');
        const esc = t => t.replace(/[.*+?^$(){}|[\]\\]/g, '\\$&');
        if (rels != null) changes['word/_rels/document.xml.rels'] = byteStringToU8(rels.replace(new RegExp('<Relationship [^>]*Target="' + esc(target) + '"[^>]*/>'), ''));
        const ct = zipEntryByteString(url, '[Content_Types].xml');
        if (ct != null) changes['[Content_Types].xml'] = byteStringToU8(ct.replace(new RegExp('<Override [^>]*PartName="/' + esc(themeName) + '"[^>]*/>'), ''));
        removeThemeFontLang = true;
      }
      // 自动断字照原文件（复核 H1）：引擎导出总写 autoHyphenation=true，靠 pPrDefault 的 suppressAutoHyphens 抵消；
      // 原文件没写 suppressAutoHyphens 时那条会被删，所以这里把 autoHyphenation 也写回原文件的样子（没有就不写），
      // 否则 Word 会给原来不断字的文件断字。
      const settings = zipEntryByteString(url, 'word/settings.xml');
      if (settings != null) {
        let next = settings.replace(/<w:autoHyphenation(?:\s[^>]*)?\/>/, () => statedDocx.autoHyphenation || '');
        if (removeThemeFontLang) next = next.replace(/<w:themeFontLang[^>]*\/>/, '');
        next = restoreDocumentProtection(next, statedDocx.documentProtection);
        if (next !== settings) changes['word/settings.xml'] = byteStringToU8(next);
      }
      // 「标记为最终版本」照原文件（dev-board#2430）：引擎给只读保护的文件加 _MarkAsFinal，Word 打开就显示为最终版本。
      // 原文件没有就只删这一条属性，别的属性和顺序不动；custom.xml 是引擎只为它建的就连部件、关系、类型一起去掉。
      const custom = zipEntryByteString(url, 'docProps/custom.xml');
      if (custom != null && !statedDocx.markedFinal) {
        const next = dropMarkAsFinal(custom);
        if (next !== custom) {
          if (!statedDocx.hasCustomProps && !/<(?:\w+:)?property[\s>]/.test(next)) {
            changes['docProps/custom.xml'] = null;
            const rels = zipEntryByteString(url, '_rels/.rels');
            if (rels != null) changes['_rels/.rels'] = byteStringToU8(rels.replace(/<Relationship [^>]*Target="\/?docProps\/custom\.xml"[^>]*\/>/, ''));
            const ctNow = changes['[Content_Types].xml'] ? Array.from(changes['[Content_Types].xml'], c => String.fromCharCode(c)).join('') : zipEntryByteString(url, '[Content_Types].xml');
            if (ctNow != null) changes['[Content_Types].xml'] = byteStringToU8(ctNow.replace(/<Override [^>]*PartName="\/docProps\/custom\.xml"[^>]*\/>/, ''));
          } else changes['docProps/custom.xml'] = byteStringToU8(next);
        }
      }
    }
  } finally { try { sfa.kill(url); } catch (e) {} }
  return Object.keys(changes).length ? changes : null;
}
// 改写的部件压缩存放（dev-board#2375 复核 S1：不压缩的话 Word 写的文件存一次大 3-17 倍）。
// CompressionStream 只有异步接口，所以有改写时 export_document 返回 Promise。
function deflateRaw(data) {
  const cs = new CompressionStream('deflate-raw');
  const w = cs.writable.getWriter();
  w.write(data); w.close();
  return new Response(cs.readable).arrayBuffer().then(b => new Uint8Array(b));
}
function deflateChanges(changes) {
  const names = Object.keys(changes), out = {};
  return Promise.all(names.map(n => changes[n] === null ? null : deflateRaw(changes[n]).then(d => { out[n] = { raw: changes[n], deflated: d }; })))
    .then(() => { for (const n of names) if (changes[n] === null) out[n] = null; return out; });
}
// 有 docDefaults 没有 rPrDefault（dev-board#2375）：Word 的字体字号取自己的 Normal 模板，中文版和英文版不一样
// （英文版 12 磅 Aptos/等线，中文 Windows Word 实测 11 磅等线）。屏幕按正文定的那套补（存盘不写，#2352）。
// 中文正文只在段落缺省也没写时补（等于没写任何缺省，按中文 Windows Word 显示）；文件写了段落缺省、只缺字体字号的，
// 编辑器里的等线单倍行距比 Word 高，补了反而多出一页（G-9 e-pPrOnly-zh 实测），保持原样不动。开关关着时也不动。
// 返回 false 表示不动。
function applyWordRunDefaults(model, missing) {
  const p = noStylesDocxProfile(model.getText().getString());
  if (p.lang === 'zh' && (p.afterMm == null || !missing.para)) { log('load_document: 无 rPrDefault、中文正文，保持原样 / no rPrDefault, zh body, left as is'); return false; }
  if (missing.para) { applyNoStylesDefaults(model); return true; }
  setRunDefaults(model.createInstance('com.sun.star.text.Defaults'), p);
  log('load_document: 无 rPrDefault，按西文 Word 补字体字号 / no rPrDefault, en run defaults');
  return true;
}
// 打开时补的缺省是文件本来的样子，不是用户的编辑：不进撤销栈（否则打开后按一次撤销就把缺省改回去、页面重排、
// 文档变成已修改），也不把文档标成已修改（dev-board#2375）。
function applyWordDefaults(model, missing) {
  if (!missing) return;
  const undo = model.getUndoManager(), ownsUndoLock = !undo.isLocked();
  const wasModified = !!model.isModified();
  if (ownsUndoLock) undo.lock();
  try {
    if (missing.all) applyNoStylesDefaults(model);
    else if (missing.runs) { if (!applyWordRunDefaults(model, missing)) return; }
    else if (missing.para) applyWordParaDefaults(model);
    recordStandInScriptFonts(model, missing);
  } finally {
    if (ownsUndoLock) undo.unlock();
    try { if (!wasModified && model.isModified()) model.setModified(false); } catch (e) {}
  }
}
// 读取光标/段落的有效字号（优先读中文实际生效的 CharHeightAsian，再读 CharHeight，最后兜底 HOUSE.bodyPt）。
function effectiveCharHeightPt(ps, fallbackPs) {
  const sources = [ps, fallbackPs];
  for (let i = 0; i < sources.length; i++) {
    const src = sources[i];
    if (!src || typeof src.getPropertyValue !== 'function') continue;
    try { const ha = Number(src.getPropertyValue('CharHeightAsian')); if (isFinite(ha) && ha > 0) return ha; } catch (e) {}
    try { const h = Number(src.getPropertyValue('CharHeight')); if (isFinite(h) && h > 0) return h; } catch (e) {}
  }
  return HOUSE.bodyPt || 12;
}
// 解析下划线参数：支持 boolean 与字符串线型（single/double/dotted/dashed/dash/wave/bold/none）。
function resolveUnderlineEnum(u) {
  const U = (css && css.awt && css.awt.FontUnderline) || {};
  const NONE = U.NONE != null ? U.NONE : 0;
  const SINGLE = U.SINGLE != null ? U.SINGLE : 1;
  const DOUBLE = U.DOUBLE != null ? U.DOUBLE : 2;
  const DOTTED = U.DOTTED != null ? U.DOTTED : 3;
  const DASH = U.DASH != null ? U.DASH : 5;
  const WAVE = U.WAVE != null ? U.WAVE : 10;
  const BOLD = U.BOLD != null ? U.BOLD : 12;
  if (typeof u === 'boolean') return { value: u ? SINGLE : NONE, label: u };
  const s = String(u).trim().toLowerCase();
  if (!s || s === 'false' || s === 'none' || s === '0' || s === 'off' || s === '无') return { value: NONE, label: false };
  if (s === 'true' || s === 'single' || s === '1' || s === 'on' || s === '单下划线') return { value: SINGLE, label: s === 'single' ? 'single' : true };
  if (s === 'double' || s === '双下划线') return { value: DOUBLE, label: 'double' };
  if (s === 'dotted' || s === '点线' || s === '点式下划线') return { value: DOTTED, label: 'dotted' };
  if (s === 'dash' || s === 'dashed' || s === '虚线') return { value: DASH, label: 'dashed' };
  if (s === 'wave' || s === 'wavy' || s === '波浪线') return { value: WAVE, label: 'wave' };
  if (s === 'bold' || s === 'thick' || s === '粗线') return { value: BOLD, label: 'bold' };
  return { value: SINGLE, label: true };
}
// 解析行距参数（兼容 single/1.5/oneHalf/double/multiple/proportional/atLeast/minimum/exact/exactly/fixed 及直接数字字符串）
function parseLineSpacingSpec(modeRaw, valueRaw) {
  const mode = String(modeRaw || '').trim();
  const modeLower = mode.toLowerCase();
  const v = Number(valueRaw) || 0;
  const M = (css && css.style && css.style.LineSpacingMode) || { PROP: 0, MINIMUM: 1, LEADING: 2, FIX: 3 };
  if (modeLower === 'single' || mode === '1' || mode === '1.0') return { ls: { Mode: M.PROP, Height: 100 }, label: 'single' };
  if (mode === '1.5' || modeLower === 'onehalf' || modeLower === '1.5x') return { ls: { Mode: M.PROP, Height: 150 }, label: '1.5' };
  if (modeLower === 'double' || mode === '2' || mode === '2.0' || modeLower === '2x') return { ls: { Mode: M.PROP, Height: 200 }, label: 'double' };
  if (modeLower === 'proportional' || modeLower === 'multiple' || modeLower === 'multi') {
    if (v <= 0) return { error: 'proportional/multiple 行距需要正数 lineSpacingValue（百分比或倍数，如 150 或 1.5）' };
    const pct = v <= 10 ? Math.round(v * 100) : Math.round(v);
    return { ls: { Mode: M.PROP, Height: pct }, label: 'proportional:' + pct };
  }
  if (modeLower === 'atleast' || modeLower === 'minimum' || modeLower === 'min') {
    if (v <= 0) return { error: 'atLeast 行距需要正数 lineSpacingValue（磅）' };
    return { ls: { Mode: M.MINIMUM, Height: ptToMm100(v) }, label: 'atLeast:' + v };
  }
  if (modeLower === 'exactly' || modeLower === 'exact' || modeLower === 'fixed' || modeLower === 'fix') {
    if (v <= 0) return { error: 'exactly 行距需要正数 lineSpacingValue（磅）' };
    return { ls: { Mode: M.FIX, Height: ptToMm100(v) }, label: 'exactly:' + v };
  }
  const numMode = Number(mode.replace(/x$/i, ''));
  if (isFinite(numMode) && numMode > 0) {
    const pct = numMode <= 10 ? Math.round(numMode * 100) : Math.round(numMode);
    return { ls: { Mode: M.PROP, Height: pct }, label: 'proportional:' + pct };
  }
  return { error: 'bad lineSpacingMode: ' + mode + ' (single/1.5/double/multiple/proportional/atLeast/exactly)' };
}

// ---- 标准格式（house style）与 markdown 剥离写入 -----------------------------
// 用户规范：正文中文楷体_GB2312 / 西文 Arial、段前 0 磅段后 18 磅、行距最小值
// 16 磅、首行缩进 2 字符、全文两端对齐、黑色；主标题 16 磅加粗居中；其余标题与
// 正文同款但加粗；表格 Grid 实线 1.5 磅、10 号字、单元格段前后 0.2 行、行距最小
// 值 12 磅、首行加粗且水平垂直居中、其余行垂直居中水平居左（纯数字居右）；紧跟
// 表格的第一个段落段前 18 磅。写入文档一律剥离 markdown 标记（#、**、|、- 等），
// 转成真实格式。引擎是 LO 24.2.8（26.2 才有 MD4C 原生 markdown 导入，搬不动），
// 所以在 worker 内做行级转换；后端 write_docx 走 flexmark（DocxStyleHelper 对齐
// 同一套规范），两条生成路径规范一致。
function ptToMm100(pt) { return Math.round(Number(pt) * 2540 / 72); }
// UNO 枚举值读回归一化：LO 对部分枚举型属性（ParaAdjust 等）getPropertyValue 返回
// 裸 short 数字，而 css.* 枚举成员是 embind 枚举对象（带 .value）——恒等比较必须
// 先归一到数字，否则 set 成功也"读回不等"（e2e 组 14 实锤）。
function unoEnumVal(v) {
  if (v != null && typeof v === 'object' && typeof v.value === 'number') return v.value;
  return v;
}
function enumEq(a, b) { return unoEnumVal(a) === unoEnumVal(b); }
// short 型属性（VertOrient/OutlineLevel 等）必须传带类型的 Any：裸 JS number 会被
// 编组成 long，严格的 UNO setter（>>= sal_Int16）直接拒绝且被 try 吞掉。
function shortAny(n) { return new zetajs.Any(zetajs.type.short, Number(n)); }
// SfxUInt32Item dispatch arguments (the native redline id) likewise get an explicit type.
function uint32Any(n) { return new zetajs.Any(zetajs.type.unsigned_long, Number(n)); }
// ---- 样式画像（styleProfile v1，dev-board#111）----------------------------
// HOUSE 的唯一出处是 backend/src/main/resources/style-profiles/house-default.json：
// scripts/sync-house-profile.mjs 把它包装成 house-default.js（self.HOUSE_DEFAULT_JSON），
// 经 Module.uno_scripts 先于本文件载入。set_style_profile 把项目画像 merge 到默认之上
// 后重算 HOUSE（派生常量表）；流式落字 / 建表 / 全文格式化 / 样式定义都只读 HOUSE。
// 单位：pt 直接换 1/100mm；chars 按所在块字号折（1 字符 = 1 em）；lines 按字号 x 1.2
// （与后端 Units.LINE_FACTOR 同一口径）。
function houseDefaultProfile() {
  try { if (self.HOUSE_DEFAULT_JSON) return JSON.parse(self.HOUSE_DEFAULT_JSON); } catch (e) {}
  return null;
}
function profileClone(v) { return v == null ? v : JSON.parse(JSON.stringify(v)); }
function isPlainObj(v) { return v != null && typeof v === 'object' && !Array.isArray(v); }
// 同后端 StyleProfile.mergeInto：对象递归合并，headings 数组按 level 合并，其余整体替换。
function profileMergeInto(target, source) {
  Object.keys(source || {}).forEach(function (key) {
    const sv = source[key], tv = target[key];
    if (key === 'headings' && Array.isArray(sv) && Array.isArray(tv)) {
      const merged = tv.filter(isPlainObj).map(profileClone);
      sv.forEach(function (o) {
        if (!isPlainObj(o)) return;
        const hit = merged.find(function (m) { return Number(m.level) === Number(o.level); });
        if (hit) profileMergeInto(hit, o); else merged.push(profileClone(o));
      });
      merged.sort(function (a, b) { return (Number(a.level) || 0) - (Number(b.level) || 0); });
      target[key] = merged;
    } else if (isPlainObj(sv) && isPlainObj(tv)) {
      profileMergeInto(tv, sv);
    } else {
      target[key] = profileClone(sv);
    }
  });
  return target;
}
function profLenPt(len, fontPt) {
  if (!isPlainObj(len) || len.value == null) return null;
  const v = Number(len.value);
  if (!isFinite(v)) return null;
  switch (len.unit || 'pt') {
    case 'pt': return v;
    case 'chars': return v * fontPt;
    case 'lines': return v * fontPt * 1.2;
    case 'mm': return v * 72 / 25.4;
    case 'cm': return v * 720 / 25.4;
    case 'twips': return v / 20;
    default: return null;
  }
}
function profMm100(len, fontPt, fallbackMm) {
  const pt = profLenPt(len, fontPt);
  return pt == null ? fallbackMm : ptToMm100(pt);
}
function profSizePt(block, fallback) {
  const pt = isPlainObj(block) ? profLenPt(block.size, fallback) : null;
  return pt == null || pt <= 0 ? fallback : pt;
}
function profColorInt(hex, fallback) {
  if (hex == null) return fallback;
  const m = String(hex).trim().match(/^#?([0-9a-fA-F]{6})$/);
  return m ? parseInt(m[1], 16) : fallback;
}
// 行距描述（不碰 css.*，HOUSE 在引擎起来前就要算好）：{mode:'min'|'fix'|'prop', mm|pct}
function profLineSpec(ls, fontPt, fallback) {
  if (!isPlainObj(ls) || ls.value == null) return fallback;
  const rule = ls.rule || 'auto';
  if (rule === 'atLeast' || rule === 'exactly') {
    const pt = profLenPt({ value: ls.value, unit: ls.unit || 'pt' }, fontPt);
    if (pt == null || pt <= 0) return fallback;
    return { mode: rule === 'atLeast' ? 'min' : 'fix', mm: ptToMm100(pt) };
  }
  const mult = Number(ls.value);
  if (!isFinite(mult) || mult <= 0) return fallback;
  return { mode: 'prop', pct: Math.round(ls.unit === 'percent' ? mult : mult * 100) };
}
const PROFILE_ALIGN = { left: 'left', right: 'right', center: 'center', justify: 'justify', both: 'justify', distribute: 'justify', start: 'left', end: 'right' };
function profAlign(v, fallback) { return (v != null && PROFILE_ALIGN[String(v).toLowerCase()]) || fallback; }
function profParaSpec(blk, fontPt, dflt) {
  blk = isPlainObj(blk) ? blk : {};
  return {
    align: profAlign(blk.alignment, dflt.align),
    topMm: profMm100(blk.spaceBefore, fontPt, dflt.topMm),
    bottomMm: profMm100(blk.spaceAfter, fontPt, dflt.bottomMm),
    ls: profLineSpec(blk.lineSpacing, fontPt, dflt.ls),
    indentMm: profMm100(blk.firstLineIndent, fontPt, dflt.indentMm),
    leftMm: profMm100(blk.leftIndent, fontPt, 0),
  };
}
function profBorder(b, fallback) {
  if (!isPlainObj(b)) return fallback;
  const pt = profLenPt(b.width, 12);
  return {
    mm: pt == null ? fallback.mm : ptToMm100(pt),
    color: profColorInt(b.color, fallback.color),
    style: b.style || fallback.style,
  };
}
// 画像 → 写端常量表。任何叶子缺省都有硬兜底（house-default.js 没载入时也能跑，
// 但那时已不是单源——bootDoc 会记一条日志）。
function buildHouse(p) {
  p = isPlainObj(p) ? p : {};
  const d = isPlainObj(p.defaults) ? p.defaults : {}, b = isPlainObj(p.body) ? p.body : {};
  const t = isPlainObj(p.table) ? p.table : {}, cell = isPlainObj(t.cell) ? t.cell : {}, hdr = isPlainObj(t.header) ? t.header : {};
  const dFont = isPlainObj(d.font) ? d.font : {}, bFont = isPlainObj(b.font) ? b.font : {};
  const bodyPt = profSizePt(b, profSizePt(d, 12));
  const fontAsian = bFont.eastAsia || dFont.eastAsia || '楷体_GB2312';
  const fontWestern = bFont.western || dFont.western || 'Arial';
  const color = profColorInt(b.color != null ? b.color : d.color, 0x000000);
  const bodySpec = profParaSpec(b, bodyPt, { align: 'justify', topMm: 0, bottomMm: ptToMm100(18), ls: { mode: 'min', mm: ptToMm100(16) }, indentMm: ptToMm100(2 * bodyPt) });
  const headings = {};
  (Array.isArray(p.headings) ? p.headings : []).forEach(function (h) {
    if (!isPlainObj(h) || h.level == null) return;
    const lvl = Number(h.level);
    const pt = profSizePt(h, bodyPt);
    const hf = isPlainObj(h.font) ? h.font : {};
    headings[lvl] = Object.assign(profParaSpec(h, pt, {
      align: lvl === 1 ? 'center' : bodySpec.align, topMm: bodySpec.topMm, bottomMm: bodySpec.bottomMm,
      ls: bodySpec.ls, indentMm: lvl === 1 ? 0 : bodySpec.indentMm,
    }), {
      level: lvl, sizePt: pt, bold: h.bold !== false, color: profColorInt(h.color, color),
      fontAsian: hf.eastAsia || fontAsian, fontWestern: hf.western || fontWestern,
    });
  });
  const tablePt = profSizePt(cell, 10);
  const cellSpec = profParaSpec(cell, tablePt, { align: 'left', topMm: ptToMm100(2.4), bottomMm: ptToMm100(2.4), ls: { mode: 'min', mm: ptToMm100(12) }, indentMm: 0 });
  const borders = isPlainObj(t.borders) ? t.borders : {};
  const outside = profBorder(borders.outside, { mm: 53, color: 0x000000, style: 'single' });
  const inside = profBorder(borders.insideH || borders.insideV || borders.inside, outside);
  const byType = isPlainObj(cell.byContentType) ? cell.byContentType : {};
  const typeAlign = function (k, dflt) { return profAlign(isPlainObj(byType[k]) ? byType[k].alignment : null, dflt); };
  const toc = isPlainObj(p.toc) ? p.toc : {};
  const tocTitle = isPlainObj(toc.titleStyle) ? toc.titleStyle : {};
  return {
    name: p.name || null,
    fontWestern: fontWestern, fontAsian: fontAsian, color: color,
    bodyPt: bodyPt, bodyBold: b.bold === true, bodySpec: bodySpec,
    titlePt: headings[1] ? headings[1].sizePt : 16,
    headings: headings,
    afterTableBeforeMm: profMm100(b.afterTableSpaceBefore, bodyPt, ptToMm100(18)),
    tablePt: tablePt, cellSpec: cellSpec,
    tableBorder: { outsideMm: outside.mm, insideMm: inside.mm, color: outside.color, style: outside.style },
    tableBorderMm: outside.mm,
    headerRows: hdr.rows != null ? Math.max(0, Number(hdr.rows) || 0) : 1,
    headerBold: hdr.bold !== false,
    headerAlign: profAlign(hdr.alignment, 'center'),
    headerVAlign: hdr.verticalAlign || 'center',
    headerFill: profColorInt(hdr.fill, null),
    repeatHeader: hdr.repeatOnEachPage !== false,
    cellVAlign: cell.verticalAlign || 'center',
    textAlign: typeAlign('text', cellSpec.align),
    numberAlign: typeAlign('number', 'right'),
    tocLevels: toc.levels != null && isFinite(Number(toc.levels)) ? Number(toc.levels) : 3,
    tocTitle: toc.title != null ? String(toc.title) : '目录',
    tocTitleSpec: { sizePt: profSizePt(tocTitle, 16), bold: tocTitle.bold !== false, align: profAlign(tocTitle.alignment, 'center') },
  };
}
const HOUSE_DEFAULT_PROFILE = houseDefaultProfile();
let ACTIVE_PROFILE = profileClone(HOUSE_DEFAULT_PROFILE);
let HOUSE = buildHouse(ACTIVE_PROFILE);
// 标题规格：缺该级时退到最近的已定义级别（画像只学到两级时三级以下沿用二级），
// 一级兜底 16 磅粗居中、其余兜底正文同款加粗。
function headingSpec(level) {
  const lvl = Math.max(1, Math.min(Number(level) || 1, 9));
  if (HOUSE.headings[lvl]) return HOUSE.headings[lvl];
  for (let l = lvl - 1; l >= 2; l--) if (HOUSE.headings[l]) return HOUSE.headings[l];
  const bs = HOUSE.bodySpec;
  return Object.assign({}, bs, lvl === 1
    ? { level: 1, sizePt: 16, bold: true, align: 'center', indentMm: 0 }
    : { level: lvl, sizePt: HOUSE.bodyPt, bold: true }, { color: HOUSE.color, fontAsian: HOUSE.fontAsian, fontWestern: HOUSE.fontWestern });
}
function adjustEnum(name) {
  const A = css.style.ParagraphAdjust;
  return name === 'center' ? A.CENTER : name === 'right' ? A.RIGHT : name === 'left' ? A.LEFT : A.BLOCK;
}
function lineSpacingUno(ls) {
  const M = css.style.LineSpacingMode;
  if (ls.mode === 'prop') return new css.style.LineSpacing({ Mode: M.PROP, Height: ls.pct });
  return new css.style.LineSpacing({ Mode: ls.mode === 'fix' ? M.FIX : M.MINIMUM, Height: ls.mm });
}
function vertOrientEnum(name) {
  const V = css.text.VertOrientation;
  return name === 'top' ? V.TOP : name === 'bottom' ? V.BOTTOM : V.CENTER;
}
// 把标准字符属性设到一个 property set（视图光标/文本光标/段落/单元格文本）上。
// 只动传入 opts 声明的维度；weight 每次都设（run 级粗体开关需要确定性）。
// 一次 XMultiPropertySet.setPropertyValues 代替 N 次 setPropertyValue：全文格式化
// 的成本就是 UNO 往返次数（920 段 x 十几个属性 + 30 表 x 60 格），批写把往返数砍到
// 约 1/10。对象不支持或任一属性被拒就返回 false，调用方退回逐个写的老路径
//（逐个写本身幂等，重复一遍不会改坏）。
function setPropsBatch(ps, names, values) {
  if (!ps || typeof ps.setPropertyValues !== 'function') return false;
  try { ps.setPropertyValues(names, values); return true; } catch (e) { return false; }
}
// opts: sizePt / bold / keepWeight / fontAsian / fontWestern / color（缺省取 HOUSE 正文值）。
function applyHouseChar(ps, opts) {
  const o = opts || {};
  const fw = o.fontWestern || HOUSE.fontWestern, fa = o.fontAsian || HOUSE.fontAsian;
  const size = o.sizePt || HOUSE.bodyPt;
  const color = o.color != null ? o.color : HOUSE.color;
  const names = ['CharFontName', 'CharFontNameAsian', 'CharFontNameComplex',
    'CharHeight', 'CharHeightAsian', 'CharHeightComplex', 'CharColor'];
  const values = [fw, fa, fw, size, size, size, color];
  if (!o.keepWeight) {
    const w = o.bold ? css.awt.FontWeight.BOLD : css.awt.FontWeight.NORMAL;
    names.push('CharWeight', 'CharWeightAsian', 'CharWeightComplex');
    values.push(w, w, w);
  }
  if (setPropsBatch(ps, names, values)) return;
  try { ps.setPropertyValue('CharFontName', fw); } catch (e) {}
  try { ps.setPropertyValue('CharFontNameAsian', fa); } catch (e) {}
  try { ps.setPropertyValue('CharFontNameComplex', fw); } catch (e) {}
  try { setCharProp(ps, 'CharHeight', size); } catch (e) {}
  if (!o.keepWeight) {
    try { setCharProp(ps, 'CharWeight', o.bold ? css.awt.FontWeight.BOLD : css.awt.FontWeight.NORMAL); } catch (e) {}
  }
  try { setCharColor(ps, color); } catch (e) {}
}
// 同时对段落对象与跨整段的 XTextCursor 设字符格式，确保 Word 导入的 <w:rPr> run 级直接格式被覆盖。
function applyHouseCharDeep(el, opts) {
  applyHouseChar(el, opts);
  try {
    if (el && typeof el.getText === 'function') {
      const cur = el.getText().createTextCursorByRange(el);
      if (cur && cur !== el) applyHouseChar(cur, opts);
    }
  } catch (e) {}
}
// 段落规格按画像块取：title = 一级标题块；heading = opts.level 级标题块（缺省二级，
// house-default 里二至六级与正文同款只加粗）；body / list（不缩进）= 正文块；
// tableCell = 表格单元格块。opts.afterTable：紧跟表格的首段段前取 afterTableSpaceBefore。
function houseParaSpec(kind, opts) {
  const o = opts || {};
  let base;
  if (kind === 'title') base = headingSpec(1);
  else if (kind === 'heading') base = headingSpec(o.level != null ? o.level : 2);
  else if (kind === 'tableCell') return HOUSE.cellSpec;
  else if (kind === 'list') base = Object.assign({}, HOUSE.bodySpec, { indentMm: 0 });
  else base = HOUSE.bodySpec;
  const ov = o.overrides;
  if (!ov && !o.isNumbered) return base;
  const copy = Object.assign({}, base);
  if (o.isNumbered) copy.indentMm = 0;
  if (ov) {
    if (kind !== 'title' && ov.align) copy.align = ov.align;
    if (ov.topMm != null) copy.topMm = ov.topMm;
    if (ov.bottomMm != null) copy.bottomMm = ov.bottomMm;
    if (ov.ls != null) copy.ls = ov.ls;
    if (kind === 'body' && !o.isNumbered && ov.indentMm != null) copy.indentMm = ov.indentMm;
  }
  return copy;
}
function applyHousePara(ps, kind, opts) {
  const o = opts || {};
  const isCell = kind === 'tableCell';
  const spec = houseParaSpec(kind, o);
  const top = (!isCell && o.afterTable) ? HOUSE.afterTableBeforeMm : spec.topMm;
  {
    const names = ['ParaAdjust', 'ParaTopMargin', 'ParaBottomMargin', 'ParaLineSpacing', 'ParaFirstLineIndent'];
    const values = [adjustEnum(spec.align), top, spec.bottomMm, lineSpacingUno(spec.ls), spec.indentMm];
    if (!isCell) { names.push('ParaLeftMargin', 'ParaRightMargin'); values.push(spec.leftMm, 0); }
    if (setPropsBatch(ps, names, values)) return;
  }
  try { ps.setPropertyValue('ParaAdjust', adjustEnum(spec.align)); } catch (e) {}
  try { ps.setPropertyValue('ParaTopMargin', top); } catch (e) {}
  try { ps.setPropertyValue('ParaBottomMargin', spec.bottomMm); } catch (e) {}
  try { ps.setPropertyValue('ParaLineSpacing', lineSpacingUno(spec.ls)); } catch (e) {}
  try { ps.setPropertyValue('ParaFirstLineIndent', spec.indentMm); } catch (e) {}
  if (!isCell) {
    try { ps.setPropertyValue('ParaLeftMargin', spec.leftMm); ps.setPropertyValue('ParaRightMargin', 0); } catch (e) {}
  }
}
// 把画像写进段落样式定义（apply_style_profile 第一步）：Standard / Heading 1..6 /
// Table Contents / Table Heading。改样式定义比逐段直接格式便宜得多，且新打的字
// 自然继承；直接格式随后只做最小覆盖。返回改到的样式名。
function applyProfileToStyles() {
  const fam = xModel.getStyleFamilies().getByName('ParagraphStyles');
  const out = [];
  const setStyle = function (name, fn) {
    let st;
    try { if (!fam.hasByName(name)) return; st = fam.getByName(name); } catch (e) { return; }
    try { fn(st); out.push(name); } catch (e) { log('样式定义写入失败 ' + name + ': ' + errStr(e)); }
  };
  setStyle('Standard', function (st) {
    applyHouseChar(st, { sizePt: HOUSE.bodyPt, bold: HOUSE.bodyBold });
    applyHousePara(st, 'body');
  });
  for (let l = 1; l <= 6; l++) {
    setStyle('Heading ' + l, function (st) {
      const hs = headingSpec(l);
      applyHouseChar(st, { sizePt: hs.sizePt, bold: hs.bold, fontAsian: hs.fontAsian, fontWestern: hs.fontWestern, color: hs.color });
      applyHousePara(st, 'heading', { level: l });
    });
  }
  setStyle('Table Contents', function (st) {
    applyHouseChar(st, { sizePt: HOUSE.tablePt, bold: false });
    applyHousePara(st, 'tableCell');
  });
  setStyle('Table Heading', function (st) {
    applyHouseChar(st, { sizePt: HOUSE.tablePt, bold: HOUSE.headerBold });
    applyHousePara(st, 'tableCell');
    try { st.setPropertyValue('ParaAdjust', adjustEnum(HOUSE.headerAlign)); } catch (e) {}
  });
  setStyle('Contents Heading', function (st) {
    const ts = HOUSE.tocTitleSpec;
    applyHouseChar(st, { sizePt: ts.sizePt, bold: ts.bold });
    try { st.setPropertyValue('ParaAdjust', adjustEnum(ts.align)); } catch (e) {}
  });
  return out;
}
// markdown 行内标记 → 带样式 run 列表：**粗体**、*斜体*、`代码`（剥壳）、[文字](url)。
// 下划线变体（_、__）在法律文本里误伤率高，故意不识别。
const INLINE_MD_RE = /(\*\*[^*\n]+\*\*|\*[^*\n]+\*|`[^`\n]+`|\[[^\]\n]+\]\([^)\s]+\))/g;
function parseInlineRuns(s) {
  const runs = [];
  const parts = String(s).split(INLINE_MD_RE);
  for (let i = 0; i < parts.length; i++) {
    const t = parts[i];
    if (!t) continue;
    let m;
    if ((m = t.match(/^\*\*([^*\n]+)\*\*$/))) runs.push({ text: m[1], bold: true });
    else if ((m = t.match(/^\*([^*\n]+)\*$/))) runs.push({ text: m[1], italic: true });
    else if ((m = t.match(/^`([^`\n]+)`$/))) runs.push({ text: m[1] });
    else if ((m = t.match(/^\[([^\]\n]+)\]\(([^)\s]+)\)$/))) runs.push({ text: m[1], url: m[2] });
    else runs.push({ text: t });
  }
  return runs;
}
function stripInlineMd(s) {
  return parseInlineRuns(s).map(function (r) { return r.text; }).join('');
}
// 在视图光标处写入一串带样式 run（打字模型：用临时文本光标 bAbsorb 插入后对
// 选中区间设属性，确定性优于依赖 automatic char props）。
function writeStyledRuns(vc, runs, kindOpts) {
  const xText = vc.getText();
  const o = kindOpts || {};
  for (let i = 0; i < runs.length; i++) {
    const run = runs[i];
    if (!run.text) continue;
    const cur = xText.createTextCursorByRange(vc.getEnd());
    xText.insertString(cur, run.text, true); // bAbsorb: cur 跨住刚插入的文本
    applyHouseChar(cur, { sizePt: o.sizePt, bold: o.bold || !!run.bold, fontAsian: o.fontAsian, fontWestern: o.fontWestern, color: o.color });
    try { setCharProp(cur, 'CharPosture', run.italic ? css.awt.FontSlant.ITALIC : css.awt.FontSlant.NONE); } catch (e) {}
    if (run.url) { try { cur.setPropertyValue('HyperLinkURL', run.url); } catch (e) {} }
    try { vc.gotoRange(cur.getEnd(), false); } catch (e) {}
  }
}
// 行内模式插入：剥离 markdown 标记（行首 #/>、行内 **/*/`/链接），粗体斜体转成
// 真格式，但**不动**字体/字号/颜色——往已有文档里插内容要沿用现场格式，不能把
// house 字体强加进人家的文档。多行按段落分隔符处理。
function writeInlineRuns(vc, runs) {
  const xText = vc.getText();
  for (let i = 0; i < runs.length; i++) {
    const run = runs[i];
    if (!run.text) continue;
    const cur = xText.createTextCursorByRange(vc.getEnd());
    xText.insertString(cur, run.text, true);
    if (run.bold) { try { setCharProp(cur, 'CharWeight', css.awt.FontWeight.BOLD); } catch (e) {} }
    if (run.italic) { try { setCharProp(cur, 'CharPosture', css.awt.FontSlant.ITALIC); } catch (e) {} }
    if (run.url) { try { cur.setPropertyValue('HyperLinkURL', run.url); } catch (e) {} }
    try { vc.gotoRange(cur.getEnd(), false); } catch (e) {}
  }
}
function insertInlineStyled(vc, text) {
  const xText = vc.getText();
  const lines = String(text).split('\n');
  for (let i = 0; i < lines.length; i++) {
    if (i > 0) xText.insertControlCharacter(vc, css.text.ControlCharacter.PARAGRAPH_BREAK, false);
    const isHeading = /^\s*#{1,6}\s+/.test(lines[i]);
    const line = lines[i].replace(/^\s*#{1,6}\s+/, '').replace(/^\s*>\s?/, '');
    if (!line) continue;
    const runs = parseInlineRuns(line);
    // 原 # 标题行降级为"整行加粗"（规范：小标题与正文一样但加粗）
    if (isHeading) for (let k = 0; k < runs.length; k++) runs[k].bold = true;
    writeInlineRuns(vc, runs);
  }
}
// 文本里是否带 markdown 标记（插入路径按此决定走剥离转换还是原样插入）
const MD_MARKER_RE = /(\*\*[^*\n]+\*\*|\*[^*\n]+\*|`[^`\n]+`|\[[^\]\n]+\]\([^)\s]+\)|^\s*#{1,6}\s|^\s*>\s)/m;

// 编号规则预设。preset: 'bullet' | 'decimal' | 'chinese' | 'clause' | 'paren_chinese' | 'multilevel'。
// replaceByIndex 收 sequence<PropertyValue>（zetajs 编组：纯 Array of PropertyValue）。
function makeNumberingRules(preset) {
  // 常量组带数值兜底：zetajs 常量组个别项缺失时 undefined 进 PropertyValue 会编组失败
  const NT = css.style.NumberingType || {};
  const ARABIC = NT.ARABIC != null ? NT.ARABIC : 4;
  const CHAR_SPECIAL = NT.CHAR_SPECIAL != null ? NT.CHAR_SPECIAL : 6;
  const NUMBER_LOWER_ZH = NT.NUMBER_LOWER_ZH != null ? NT.NUMBER_LOWER_ZH : 15;
  const rules = xModel.createInstance('com.sun.star.text.NumberingRules');
  const count = Math.min(rules.getCount(), 9);
  for (let lvl = 0; lvl < count; lvl++) {
    const props = [];
    if (preset === 'bullet') {
      props.push(mkProp('NumberingType', CHAR_SPECIAL));
      props.push(mkProp('BulletChar', '•'));
    } else if (preset === 'chinese') {
      props.push(mkProp('NumberingType', NUMBER_LOWER_ZH));
      props.push(mkProp('Suffix', '、')); // 一、二、
    } else if (preset === 'clause') {
      props.push(mkProp('NumberingType', NUMBER_LOWER_ZH));
      props.push(mkProp('Prefix', '第'));
      props.push(mkProp('Suffix', '条 ')); // 第一条 、第二条 
    } else if (preset === 'paren_chinese') {
      props.push(mkProp('NumberingType', NUMBER_LOWER_ZH));
      props.push(mkProp('Prefix', '（'));
      props.push(mkProp('Suffix', '）')); // （一）（二）
    } else if (preset === 'multilevel') {
      props.push(mkProp('NumberingType', ARABIC));
      props.push(mkProp('Suffix', '.'));
      if (lvl > 0) props.push(mkProp('ParentNumbering', lvl + 1)); // 1.1 / 1.1.1
    } else { // decimal
      props.push(mkProp('NumberingType', ARABIC));
      props.push(mkProp('Suffix', '.'));
    }
    props.push(mkProp('LeftMargin', ptToMm100(18) * (lvl + 1)));
    props.push(mkProp('FirstLineOffset', -ptToMm100(18)));
    rules.replaceByIndex(lvl, props);
  }
  return rules;
}
// 定位光标/选区所在表格（或按 tableIndex 取第 N 张）。不在表格内返回 null。
function currentTextTable(p) {
  if (p && p.tableIndex != null) {
    const ts = xModel.getTextTables();
    const i = Number(p.tableIndex);
    if (i >= 0 && i < ts.getCount()) return ts.getByIndex(i);
    return null;
  }
  try {
    const t = ctrl.getViewCursor().getPropertyValue('TextTable');
    if (t) return t;
  } catch (e) {}
  return null;
}
// 视图光标所在单元格名（如 "B1"）；不在表格里返回 ''。
function viewCursorCellName() {
  try {
    const cell = ctrl.getViewCursor().getPropertyValue('Cell');
    if (cell) return String(cell.getPropertyValue('CellName') || '');
  } catch (e) {}
  return '';
}
// 单元格名工具（A1..Z9、AA1..）：markdown 表格列数很小，两位字母够用。
function cellName(col, row) {
  let name = '';
  if (col >= 26) { name += String.fromCharCode(65 + Math.floor(col / 26) - 1); col = col % 26; }
  name += String.fromCharCode(65 + col);
  return name + (row + 1);
}
const NUMERIC_CELL_RE = /^[-+（(]?[\d][\d,.，%．]*[%）)]?$/;
// 边框线型：画像/工具的 single|double|dashed → BorderLineStyle（常量缺席时用数值兜底）。
function borderLineStyle(name) {
  const S = css.table.BorderLineStyle || {};
  const n = String(name || 'single').toLowerCase();
  if (n === 'double') return S.DOUBLE != null ? S.DOUBLE : 3;
  if (n === 'dashed') return S.DASHED != null ? S.DASHED : 2;
  return S.SOLID != null ? S.SOLID : 0;
}
// 给一张表设边框。spec: {preset, outsideMm, insideMm, color, style}（宽度单位 1/100mm；
// 缺省取 HOUSE.tableBorder：Grid 实线、内外同宽；preset: 'all'|'threeLine'|'outer'|'none'）。
function applyTableBorders(table, spec) {
  const o = Object.assign({}, HOUSE.tableBorder, spec || {});
  const outsideMm = o.outsideMm != null ? o.outsideMm : HOUSE.tableBorder.outsideMm;
  const insideMm = o.insideMm != null ? o.insideMm : outsideMm;
  const rawPreset = String((spec && spec.preset) || o.preset || 'all').trim().toLowerCase();
  const preset = rawPreset === 'threeline' ? 'threeLine' : rawPreset;
  const noneStyle = (css.table.BorderLineStyle && css.table.BorderLineStyle.NONE != null) ? css.table.BorderLineStyle.NONE : 0;
  const mk = function (mm) {
    const w = mm > 0 ? mm : 0;
    return new css.table.BorderLine2({
      Color: o.color == null ? 0x000000 : o.color,
      InnerLineWidth: 0, OuterLineWidth: 0, LineDistance: 0,
      LineStyle: w <= 0 ? noneStyle : borderLineStyle(o.style),
      LineWidth: w,
    });
  };
  try {
    const names = table.getCellNames();
    const zeroBorder = mk(0);
    for (let i = 0; i < names.length; i++) {
      if (parseInt(String(names[i]).replace(/^[A-Z]+/, ''), 10) !== 1) continue;
      try {
        const cell = table.getCellByName(names[i]);
        cell.setPropertyValue('TopBorder', zeroBorder);
        cell.setPropertyValue('BottomBorder', zeroBorder);
      } catch (e) {}
    }
  } catch (e) {}
  let topLine, bottomLine, leftLine, rightLine, horizLine, vertLine;
  if (preset === 'none') {
    topLine = bottomLine = leftLine = rightLine = horizLine = vertLine = mk(0);
  } else if (preset === 'outer') {
    topLine = bottomLine = leftLine = rightLine = mk(outsideMm);
    horizLine = vertLine = mk(0);
  } else if (preset === 'threeLine') {
    const topBottomMm = spec && spec.outsideMm != null ? spec.outsideMm : ptToMm100(1.5);
    topLine = bottomLine = mk(topBottomMm);
    leftLine = rightLine = horizLine = vertLine = mk(0);
  } else {
    topLine = bottomLine = leftLine = rightLine = mk(outsideMm);
    horizLine = vertLine = mk(insideMm);
  }
  const tb = new css.table.TableBorder2({
    TopLine: topLine, BottomLine: bottomLine, LeftLine: leftLine, RightLine: rightLine,
    HorizontalLine: horizLine, VerticalLine: vertLine,
    IsTopLineValid: true, IsBottomLineValid: true, IsLeftLineValid: true,
    IsRightLineValid: true, IsHorizontalLineValid: true, IsVerticalLineValid: true,
    Distance: 0, IsDistanceValid: false,
  });
  table.setPropertyValue('TableBorder2', tb);
  if (preset === 'threeLine') {
    const headerBottom = mk(spec && spec.insideMm != null ? spec.insideMm : ptToMm100(0.75));
    try {
      const names = table.getCellNames();
      for (let i = 0; i < names.length; i++) {
        if (parseInt(String(names[i]).replace(/^[A-Z]+/, ''), 10) !== 1) continue;
        try {
          table.getCellByName(names[i]).setPropertyValue('BottomBorder', headerBottom);
        } catch (e) {}
      }
    } catch (e) {}
  }
}
// 按标准格式刷一张已存在的表：字号/段距/行距/垂直居中/首行加粗居中/数字居右/边框。
// keepWeight: 非首行不动原有粗体（apply_house_style 走这里，避免抹掉当事人加粗）。
function styleTableStandard(table, opts) {
  const o = opts || {};
  const headerRows = o.headerRows != null ? o.headerRows : HOUSE.headerRows;
  try { applyTableBorders(table, null); } catch (e) { log('表格边框设置失败 / borders: ' + errStr(e)); }
  if (headerRows > 0 && HOUSE.repeatHeader) {
    try { table.setPropertyValue('RepeatHeadline', true); table.setPropertyValue('HeaderRowCount', headerRows); } catch (e) {}
  }
  const names = table.getCellNames();
  for (let i = 0; i < names.length; i++) {
    const cell = table.getCellByName(names[i]);
    const rowIdx = parseInt(String(names[i]).replace(/^[A-Z]+/, ''), 10) - 1;
    const isHeader = rowIdx < headerRows;
    try { cell.setPropertyValue('VertOrient', shortAny(vertOrientEnum(isHeader ? HOUSE.headerVAlign : HOUSE.cellVAlign))); } catch (e) {}
    if (isHeader && HOUSE.headerFill != null) { try { cell.setPropertyValue('BackColor', HOUSE.headerFill); } catch (e) {} }
    try {
      const ct = cell.createTextCursor();
      ct.gotoStart(false);
      ct.gotoEnd(true);
      applyHousePara(ct, 'tableCell');
      applyHouseChar(ct, { sizePt: HOUSE.tablePt, bold: isHeader && HOUSE.headerBold, keepWeight: !isHeader && o.keepWeight });
      const text = (cell.getString() || '').trim();
      const adjust = isHeader ? HOUSE.headerAlign : (NUMERIC_CELL_RE.test(text) ? HOUSE.numberAlign : HOUSE.textAlign);
      ct.setPropertyValue('ParaAdjust', adjustEnum(adjust));
    } catch (e) {}
  }
}
// 在视图光标处插入一张按标准格式排好的表。rows: string[][]。返回表对象。
function insertStyledTable(rows, headerRows, plainText) {
  const nRows = rows.length;
  let nCols = 1;
  for (let i = 0; i < nRows; i++) nCols = Math.max(nCols, rows[i].length);
  const vc = ctrl.getViewCursor();
  vc.collapseToEnd();
  const table = xModel.createInstance('com.sun.star.text.TextTable');
  table.initialize(nRows, nCols);
  vc.getText().insertTextContent(vc, table, false);
  for (let r = 0; r < nRows; r++) {
    for (let c = 0; c < nCols; c++) {
      const raw = rows[r][c] != null ? String(rows[r][c]) : '';
      if (plainText) table.getCellByName(cellName(c, r)).setString(raw);
      else { try { table.getCellByName(cellName(c, r)).setString(stripInlineMd(raw)); } catch (e) {} }
    }
  }
  styleTableStandard(table, { headerRows: headerRows });
  // 光标移到表后第一个段落。不能用 table.getAnchor().getEnd()——真机实证它落进
  // A1 单元格，后续段落全写进表格里（e2e 组 15 抓到的 bug）。改为按表名在正文
  // 枚举里找到该表，跳到它后面的第一个段落（在光标所在空段插表时 Writer 会把
  // 该空段留在表后，所以段落必然存在）。
  cursorToParagraphAfterTable(table);
  return table;
}
function cursorToParagraphAfterTable(table) {
  let name = '';
  try { name = table.getName(); } catch (e) {}
  const vc = ctrl.getViewCursor();
  let found = false, placed = false;
  try {
    const en = xModel.getText().createEnumeration();
    while (en.hasMoreElements()) {
      const el = en.nextElement();
      if (found && el.supportsService && el.supportsService('com.sun.star.text.Paragraph')) {
        vc.gotoRange(el.getStart(), false);
        placed = true;
        break;
      }
      if (!found && el.supportsService && el.supportsService('com.sun.star.text.TextTable')) {
        try { if (el.getName() === name) found = true; } catch (e) {}
      }
    }
  } catch (e) {}
  if (!placed) { try { vc.gotoEnd(false); } catch (e) {} }
}

// ---- Writer 表格单元格级原语（doc_table_*）helpers ---------------------------
// insert_table/format_table 是"整张表"粒度；这一组是"改一格/加一行"粒度，
// 模型据此把既有合同附表改成想要的样子。定位与校验集中在 resolveWriterTable，
// 失败一律带上"表格张数/行列数"这类可行动信息（模型据此换参数重试）。
const NOT_TEXT_DOC_MSG = '当前打开的不是 Word 文档：doc_table_* 原语仅对 doc/docx 生效。电子表格的表格请用 sheet_* 原语。';
function isWriterDoc() {
  try { return !!(xModel && xModel.supportsService && xModel.supportsService('com.sun.star.text.TextDocument')); }
  catch (e) { return false; }
}
// 定位一张 Writer 表格：tableName / tableIndex（0 开始）显式指定，缺省用光标所在表。
// 返回 {table, name, index, count} 或 {error}。
function resolveWriterTable(p) {
  if (!isWriterDoc()) return { error: NOT_TEXT_DOC_MSG };
  let tables;
  try { tables = xModel.getTextTables(); } catch (e) { return { error: '读取文档表格失败: ' + errStr(e) }; }
  const count = tables.getCount();
  const wantName = p && p.tableName != null && String(p.tableName).trim() !== '' ? String(p.tableName).trim() : null;
  let table = null;
  if (wantName) {
    if (!tables.hasByName(wantName)) return { error: '表格不存在: ' + wantName + '（文档共 ' + count + ' 张表，可用 doc_table_read 传 tableIndex 逐张确认）' };
    table = tables.getByName(wantName);
  } else if (p && p.tableIndex != null && String(p.tableIndex) !== '') {
    const i = Number(p.tableIndex);
    if (!(i >= 0) || i >= count) return { error: '表格序号越界: ' + p.tableIndex + '（文档共 ' + count + ' 张表，序号 0 开始）' };
    table = tables.getByIndex(i);
  } else {
    table = currentTextTable(null); // 光标所在表
    if (!table) {
      return { error: count
        ? '光标不在表格内：请传 tableIndex 指定第几张表（0 开始，文档共 ' + count + ' 张表）'
        : '文档中没有表格' };
    }
  }
  let name = '';
  try { name = table.getName(); } catch (e) {}
  let index = -1;
  for (let i = 0; i < count; i++) {
    try { if (tables.getByIndex(i).getName() === name) { index = i; break; } } catch (e) {}
  }
  return { table: table, name: name, index: index, count: count };
}
// doc_get_document_text 里就地标出的表格（dev-board#2255）：只给位置、表名、行列数和首行（至多 TABLE_FIRST_ROW_CHARS 字），
// 加 doc_table_read 的提示——模型知道这里有张表、读全文时找得到它，但不为整张表的文字付费。
// 只读；取不到格（合并/拆分）就跳过那一格，不编造（之前读不到表，模型会以为表没写进去、反复「修」它）。
const TABLE_FIRST_ROW_CHARS = 80;
function tableMarker(t) {
  const out = { beforeParagraph: t.before, tableName: t.name };
  let tables = null, table = null;
  try {
    tables = xModel.getTextTables();
    if (!tables.hasByName(t.name)) { out.unreadable = true; return out; }
    table = tables.getByName(t.name);
    const dims = tableDims(table);
    if (dims.error) { out.unreadable = true; return out; }
    out.rows = dims.rows; out.cols = dims.cols;
    const line = [];
    for (let c = 0; c < dims.cols && dims.rows > 0; c++) {
      let v = '';
      try { const cell = table.getCellByName(cellName(c, 0)); if (cell) v = String(cell.getString()); releaseUno(cell); } catch (e) {}
      line.push(v);
    }
    const first = line.join(' | ');
    out.firstRow = first.length > TABLE_FIRST_ROW_CHARS ? first.slice(0, TABLE_FIRST_ROW_CHARS) + '…' : first;
  } catch (e) { out.unreadable = true; } finally { releaseUno(table, tables); }
  out.more = 'doc_table_read(tableName=' + JSON.stringify(t.name) + ')';
  return out;
}
// 表格行列数。合并/拆分过的表 getColumns 只报"网格列"，不代表每行都有那么多格。
function tableDims(table) {
  try { return { rows: table.getRows().getCount(), cols: table.getColumns().getCount() }; }
  catch (e) { return { error: '读取表格行列数失败: ' + errStr(e) }; }
}
// "B2" -> {col:1, row:1, name:'B2'}（列字母不分大小写，行号 1 开始）。非法返回 null。
function parseCellRef(ref) {
  const m = /^([A-Za-z]+)(\d+)$/.exec(String(ref == null ? '' : ref).trim());
  if (!m) return null;
  const letters = m[1].toUpperCase();
  let col = 0;
  for (let i = 0; i < letters.length; i++) col = col * 26 + (letters.charCodeAt(i) - 64);
  const row = Number(m[2]);
  if (col < 1 || row < 1) return null;
  return { col: col - 1, row: row - 1, name: letters + row };
}
// 列定位：字母（A/B/AA，不分大小写）或 1 开始的列号。返回 0 开始的下标，非法返回 null。
function parseColumnRef(v) {
  const s = String(v == null ? '' : v).trim();
  if (!s) return null;
  if (/^\d+$/.test(s)) { const n = Number(s); return n >= 1 ? n - 1 : null; }
  if (!/^[A-Za-z]+$/.test(s)) return null;
  const letters = s.toUpperCase();
  let col = 0;
  for (let i = 0; i < letters.length; i++) col = col * 26 + (letters.charCodeAt(i) - 64);
  return col - 1;
}
// 统一的失败返回：error 供后端桥（前端 handleEditorCommand 只回传 result.error，
// 后端据此拼 {"error": ...}，ToolResult.success() 才判得出失败）；message 保持
// worker 既有约定（e2e 与日志都读它）。两者同文。
function tableFail(msg) { return { success: false, error: msg, message: msg }; }
function recordChangesOn() {
  try { return !!xModel.getPropertyValue('RecordChanges'); } catch (e) { return false; }
}

// ---- Calc（电子表格 sheet_*）原语 helpers ------------------------------------
// 引擎含 Calc 模块（probe_modules 实锤），xlsx 经 load_document 正常打开，但
// doc_* 一族全走 xModel.getText()（Writer 专属），在 Calc 文档上必然失败——
// sheet_* 是 Calc 文档的对等原语集。文档类型守卫集中在 resolveSheet。
function isCalcDoc() {
  try { return !!(xModel && xModel.supportsService && xModel.supportsService('com.sun.star.sheet.SpreadsheetDocument')); }
  catch (e) { return false; }
}
const NOT_SPREADSHEET_MSG = '当前打开的不是电子表格文档：sheet_* 原语仅对 xlsx/xls 生效。Word 文档请用 doc_* 原语；要操作表格文件请先用 doc_open_file 打开它。';
// 解析 sheet 参数（工作表名或 0 开始的序号；缺省 = 当前活动工作表）。
// 返回 {sheet} 或 {error}。命中非活动工作表时切为活动（拟人：用户看得见操作在哪张表）。
function resolveSheet(p) {
  if (!isCalcDoc()) return { error: NOT_SPREADSHEET_MSG };
  const sheets = xModel.getSheets();
  let sheet = null;
  const want = p && p.sheet != null && String(p.sheet).trim() !== '' ? String(p.sheet).trim() : null;
  if (want == null) {
    try { sheet = ctrl.getActiveSheet(); } catch (e) {}
    if (!sheet) sheet = sheets.getByIndex(0);
  } else if (/^\d+$/.test(want)) {
    const i = Number(want);
    if (i >= sheets.getCount()) return { error: '工作表序号越界: ' + i + '（共 ' + sheets.getCount() + ' 张，0 开始）' };
    sheet = sheets.getByIndex(i);
  } else {
    if (!sheets.hasByName(want)) return { error: '工作表不存在: ' + want };
    sheet = sheets.getByName(want);
  }
  // __noActivate：只读扫描（打开定位逐表查引文）不切表，免得查不到时用户落在最后一张表上
  if (!(p && p.__noActivate)) try {
    const active = ctrl.getActiveSheet();
    if (!active || active.getName() !== sheet.getName()) ctrl.setActiveSheet(sheet);
  } catch (e) {}
  return { sheet: sheet };
}
function sheetRange(sheet, rangeStr) {
  try { return sheet.getCellRangeByName(String(rangeStr)); } catch (e) { return null; }
}
function colLetterOf(n) { // 0 -> A, 25 -> Z, 26 -> AA
  let s = '';
  n = Number(n);
  do { s = String.fromCharCode(65 + (n % 26)) + s; n = Math.floor(n / 26) - 1; } while (n >= 0);
  return s;
}
function sheetRangeName(addr) {
  const a = colLetterOf(addr.StartColumn) + (addr.StartRow + 1);
  const b = colLetterOf(addr.EndColumn) + (addr.EndRow + 1);
  return a === b ? a : a + ':' + b;
}
// 绝对引用形式的单元格坐标（'$A$1'），命名区域公式拼接用。
function absCellRef(col, row) { return '$' + colLetterOf(col) + '$' + (row + 1); }
// 结构改动后的「新现状」（office-tier1）：页码 / 行列号整体漂移后，模型若仍按旧编号接着改就会改错对象。
// 删页 / 移页 / 插页回执带当前页序；插删行列回执带新的已用区域与第 1 行（表头）的「地址=值」。
function slidePageListBrief() {
  const out = [];
  try {
    const pages = xModel.getDrawPages();
    for (let i = 0; i < pages.getCount(); i++) {
      let title = '';
      try {
        const page = pages.getByIndex(i);
        for (let s = 0; s < page.getCount(); s++) {
          const shape = page.getByIndex(s);
          if (shapeKind(shape) === 'title') { title = shapeText(shape); break; }
        }
      } catch (e) {}
      out.push({ number: i + 1, title: String(title || '').slice(0, 40) });
    }
  } catch (e) {}
  return out;
}
function sheetLayoutBrief(sheet) {
  const out = {};
  try {
    const a = usedRangeAddress(sheet);
    out.usedRange = sheetRangeName(a);
    const header = {};
    for (let c = a.StartColumn; c <= Math.min(a.EndColumn, a.StartColumn + 14); c++) {
      const v = readCellOut(sheet.getCellByPosition(c, a.StartRow));
      if (v !== '') header[colLetterOf(c) + (a.StartRow + 1)] = v;
    }
    out.headerRow = header;
  } catch (e) {}
  return out;
}
function usedRangeAddress(sheet) {
  const cur = sheet.createCursor();
  cur.gotoStartOfUsedArea(false);
  cur.gotoEndOfUsedArea(true);
  return cur.getRangeAddress();
}
// 单元格读值归一：空→''，数值→number，公式→数值结果给 number、文本结果给 string。
// FormulaResultType 是 long 常量组（FormulaResult.VALUE=1），走 unoEnumVal 兜底。
function readCellOut(cell) {
  const T = css.table.CellContentType;
  const t = cell.getType();
  if (enumEq(t, T.EMPTY)) return '';
  if (enumEq(t, T.VALUE)) return cell.getValue();
  if (enumEq(t, T.FORMULA)) {
    // 出错的公式格 getValue() 返回 0、结果类型也可能标 VALUE——先查错误码，
    // 否则解析失败的公式在读回里伪装成 0，AI 无从发现（组 17 抽查实证）。
    try { const err = cell.getError(); if (err) return cell.getString() || ('Err:' + err); } catch (e) {}
    try {
      const FR_VALUE = (css.sheet && css.sheet.FormulaResult && css.sheet.FormulaResult.VALUE != null) ? css.sheet.FormulaResult.VALUE : 1;
      if (unoEnumVal(cell.getPropertyValue('FormulaResultType')) === unoEnumVal(FR_VALUE)) return cell.getValue();
    } catch (e) {}
  }
  return cell.getString();
}
// 写入时把"长得像数字"的字符串落成数值（同 NUMERIC_CELL_RE 的 house 口径，但
// 更严格：前导 0 的编号（如 '001'）保持文本，避免证照号/编号被吞前导零）。
const SHEET_NUMERIC_RE = /^-?(0|[1-9]\d*)(\.\d+)?$/;
// 写入字符串的类型判定（office-tier1）：只认律师表格里常见、无歧义的写法，并给出该落的数字格式。
// 返回 { text } 保持文本，或 { value, format }（format 为 null 表示不改格式）。
// - 超过 15 位有效数字的数字串（身份证号、银行卡号）保持文本：Calc/Excel 的双精度只有 15 位，落成数值会吞掉尾数；
// - 千分位「10,000」「1,234.56」、百分比「15%」、日期「2024-01-01」「2024/1/5」「2024年1月5日」、
//   带 ¥/￥ 的金额按数值写入并配对应格式，否则求和会把它们当文本静默跳过；
// - 「3/4」「TRUE」「12:30」「001」等仍按原样处理（不猜）。
function sheetTypedInput(raw) {
  const s = String(raw).trim();
  if (SHEET_NUMERIC_RE.test(s)) {
    if (s.replace(/^-/, '').replace('.', '').replace(/^0+/, '').length > 15) return { text: s };
    return { value: Number(s), format: null };
  }
  let m = /^([-+]?)([¥￥]?)(\d{1,3}(?:,\d{3})+|\d+)(\.\d+)?$/.exec(s);
  if (m && (m[2] || m[3].includes(','))) {
    const digits = m[3].replace(/,/g, '');
    if (digits.length + (m[4] ? m[4].length - 1 : 0) > 15) return { text: s };
    const dec = m[4] ? m[4].length - 1 : 0;
    const body = '#,##0' + (dec ? '.' + '0'.repeat(dec) : '');
    return { value: Number(m[1] + digits + (m[4] || '')), format: m[2] ? '"¥"' + body : body };
  }
  m = /^([-+]?\d+(?:\.(\d+))?)%$/.exec(s);
  if (m) {
    const dec = m[2] ? m[2].length : 0;
    return { value: Number((Number(m[1]) / 100).toFixed(dec + 2)), format: '0' + (dec ? '.' + '0'.repeat(dec) : '') + '%' };
  }
  m = /^(\d{4})(?:([-/])(\d{1,2})\2(\d{1,2})|年(\d{1,2})月(\d{1,2})日)$/.exec(s);
  if (m) {
    const y = Number(m[1]), mo = Number(m[3] || m[5]), d = Number(m[4] || m[6]);
    const t = Date.UTC(y, mo - 1, d);
    const back = new Date(t);
    if (y < 1900 || back.getUTCFullYear() !== y || back.getUTCMonth() !== mo - 1 || back.getUTCDate() !== d) return { text: s };
    return { value: Math.round((t - Date.UTC(1899, 11, 30)) / 86400000), format: m[5] ? 'yyyy"年"m"月"d"日"' : 'yyyy-mm-dd' };
  }
  return { text: s };
}
// 数字格式是日期/时间类时返回单元格显示文本，否则 null。按格式键缓存类型判定。
function sheetDateText(cell, cache) {
  try {
    const key = cell.getPropertyValue('NumberFormat');
    let isDate = cache.get(key);
    if (isDate == null) {
      const type = Number(xModel.getNumberFormats().getByKey(key).getPropertyValue('Type'));
      const NF = css.util.NumberFormat;
      const mask = (NF && NF.DATE != null ? NF.DATE : 2) | (NF && NF.TIME != null ? NF.TIME : 4);
      isDate = (type & mask) !== 0;
      cache.set(key, isDate);
    }
    return isDate ? String(cell.getString()) : null;
  } catch (e) { return null; }
}
function sheetCellIsGeneral(cell) {
  try {
    const key = cell.getPropertyValue('NumberFormat');
    const fs = xModel.getNumberFormats().getByKey(key).getPropertyValue('FormatString');
    return /^(General|Standard)$/i.test(String(fs));
  } catch (e) { return false; }
}
function setCellNumberFormat(cell, fmt) {
  try {
    const formats = xModel.getNumberFormats();
    const loc = new css.lang.Locale({ Language: '', Country: '', Variant: '' });
    let key = formats.queryKey(fmt, loc, false);
    if (key === -1) key = formats.addNew(fmt, loc);
    cell.setPropertyValue('NumberFormat', key);
  } catch (e) { /* 格式失败不影响已写入的数值 */ }
}
// 列标解析：'B'→1、'AA'→26；也接受 1 开始的数字串（'2'→1）。返回 0 开始的列号，无效返回 -1。
function colIndexOf(s) {
  const t = String(s == null ? '' : s).trim().toUpperCase();
  if (/^\d+$/.test(t)) { const n = Number(t); return n >= 1 ? n - 1 : -1; }
  if (!/^[A-Z]{1,3}$/.test(t)) return -1;
  let n = 0;
  for (let i = 0; i < t.length; i++) n = n * 26 + (t.charCodeAt(i) - 64);
  return n - 1;
}
let cfStyleSeq = 0; // 条件格式的"命中样式"（CellStyle）命名序号
// Excel 习惯公式 → setFormula 的 API 文法（真机实证：组 17 抽查）：参数分隔符
// 必须是分号（逗号 Err:508），跨表引用必须是 Sheet.A1（Sheet!A1 报 #NAME?
// Err:525）。AI 与用户都按 Excel 习惯写逗号和 '!'，在此归一化——只动双引号
// 字符串字面量之外的字符（Calc 转义引号是成对 ""，相邻翻转两次天然兼容）。
// 单引号包裹的工作表名同样必须保持字面值，包括其中的逗号、感叹号和双引号。
// Incoming formulas use Excel array constants. Readback converts native array
// separators back, so both the formula bar and AI read/edit/write retain shape.
function normalizeFormula(f, toExcelArray = false) {
  if (toExcelArray && f.charAt(0) !== '=') return f;
  let out = '';
  let quote = '';
  let arrayDepth = 0;
  for (let i = 0; i < f.length; i++) {
    const ch = f.charAt(i);
    if (quote) {
      out += ch;
      if (ch === quote) {
        if (f.charAt(i + 1) === quote) { out += f.charAt(++i); }
        else quote = '';
      }
      continue;
    }
    if (ch === '"' || ch === "'") { quote = ch; out += ch; continue; }
    if (ch === '{') arrayDepth++;
    else if (ch === '}') arrayDepth = Math.max(0, arrayDepth - 1);
    if (toExcelArray) {
      if (arrayDepth && ch === ';') { out += ','; continue; }
      if (arrayDepth && ch === '|') { out += ';'; continue; }
    } else {
      if (arrayDepth && ch === ';') { out += '|'; continue; }
      if (ch === ',') { out += ';'; continue; }
      if (ch === '!') { out += '.'; continue; }
    }
    out += ch;
  }
  return out;
}

// sheet_find_replace 的字面量替换与计数（**不是正则**：合同里的「(甲方)」「*备注」
// 带正则元字符，编成 RegExp 会当成语法而不是文字）。matchCase=false 时按小写位置
// 扫描原串，保证替换落点与大小写无关、而未命中部分原样保留。
function replaceAllLiteral(text, find, replace, matchCase) {
  if (!find) return text;
  const hay = matchCase ? text : text.toLowerCase();
  const needle = matchCase ? find : find.toLowerCase();
  let out = '';
  let i = 0;
  for (;;) {
    const at = hay.indexOf(needle, i);
    if (at === -1) { out += text.slice(i); return out; }
    out += text.slice(i, at) + replace;
    i = at + needle.length;
  }
}
function countLiteral(text, find, matchCase) {
  if (!find) return 0;
  const hay = matchCase ? text : text.toLowerCase();
  const needle = matchCase ? find : find.toLowerCase();
  let n = 0;
  let i = 0;
  for (;;) {
    const at = hay.indexOf(needle, i);
    if (at === -1) return n;
    n++;
    i = at + needle.length;
  }
}

// ---- sheet_write_cells 的「沿用上一行格式」与 sheet_read_range 的格式读回（dev-board#844）----
// 病灶：往表格末尾追加一行时，新格是引擎默认格式（无边框、默认字体、数字右对齐），
// 与既有行一眼可分。Excel 手工输入有「扩展数据区域格式」；这里是它的对等物：
// 写入前该行在写入列跨度内全空、上方两行都有内容且格式模式一致（表头紧贴标题行
// 那种格式不同的两行不算）→ 把紧邻上方一行对应列的格式逐属性抄过来再写值。
// **不走剪贴板/PasteSpecial**：那会覆盖用户剪贴板。
// 属性表：[名字, 类型]。类型决定写回时怎么编组（short 要 shortAny、枚举读回可能是
// 裸数字要映射回枚举成员、边框是 BorderLine2 结构体要重建）。CellStyle 必须排第一：
// 先套样式再叠直接格式，否则样式会把刚抄的直接格式的「基准」换掉。
const SHEET_FMT_PROPS = (function () {
  const out = [['CellStyle', 'string']];
  for (const sfx of ['', 'Asian', 'Complex']) {
    out.push(['CharFontName' + sfx, 'string'], ['CharFontStyleName' + sfx, 'string'],
      ['CharFontFamily' + sfx, 'short'], ['CharFontCharSet' + sfx, 'short'], ['CharFontPitch' + sfx, 'short'],
      ['CharHeight' + sfx, 'number'], ['CharWeight' + sfx, 'number'], ['CharPosture' + sfx, 'enum:FontSlant']);
  }
  out.push(['CharColor', 'number'], ['CharUnderline', 'short'], ['CharStrikeout', 'short'],
    ['CellBackColor', 'number'], ['IsCellBackgroundTransparent', 'bool'],
    ['HoriJustify', 'enum:CellHoriJustify'], ['VertJustify', 'vert'],
    ['NumberFormat', 'number'], ['IsTextWrapped', 'bool'], ['ShrinkToFit', 'bool'],
    ['ParaIndent', 'short'], ['RotateAngle', 'number'],
    ['TopBorder2', 'border'], ['BottomBorder2', 'border'], ['LeftBorder2', 'border'], ['RightBorder2', 'border']);
  return out;
})();
// 枚举成员按数值排好（UNO idl 顺序），读回是裸数字时据此映射回枚举对象。
const SHEET_ENUM_MEMBERS = {
  FontSlant: ['NONE', 'OBLIQUE', 'ITALIC', 'DONTKNOW', 'REVERSE_OBLIQUE', 'REVERSE_ITALIC'],
  CellHoriJustify: ['STANDARD', 'LEFT', 'CENTER', 'RIGHT', 'BLOCK', 'REPEAT'],
};
function sheetEnumMember(kind, v) {
  if (v != null && typeof v === 'object') return v;
  const name = kind === 'FontSlant' ? 'awt' : 'table';
  const key = (SHEET_ENUM_MEMBERS[kind] || [])[Number(v)];
  try { return key ? css[name][kind][key] : v; } catch (e) { return v; }
}
// 可比较的归一值（枚举取数值、结构体拼字段串、浮点保留两位）。
function sheetFmtNorm(type, v) {
  if (v == null) return v;
  if (type === 'border') return [v.Color, v.InnerLineWidth, v.OuterLineWidth, v.LineDistance, unoEnumVal(v.LineStyle), v.LineWidth].join('/');
  if (type === 'number') return Math.round(Number(v) * 100) / 100;
  if (type.indexOf('enum:') === 0 || type === 'vert' || type === 'short') return unoEnumVal(v);
  return v;
}
function sheetFmtSet(cell, name, type, v) {
  if (type === 'short') {
    try { cell.setPropertyValue(name, shortAny(unoEnumVal(v))); return; } catch (e) {}
    cell.setPropertyValue(name, unoEnumVal(v)); return;
  }
  if (type === 'vert') { // VertJustify：声明 long、个别引擎按 short 校验（同 sheet_format_cells）
    try { cell.setPropertyValue(name, unoEnumVal(v)); return; } catch (e) {}
    cell.setPropertyValue(name, shortAny(unoEnumVal(v))); return;
  }
  if (type.indexOf('enum:') === 0) { cell.setPropertyValue(name, sheetEnumMember(type.slice(5), v)); return; }
  if (type === 'border') {
    cell.setPropertyValue(name, new css.table.BorderLine2({
      Color: v.Color, InnerLineWidth: v.InnerLineWidth, OuterLineWidth: v.OuterLineWidth,
      LineDistance: v.LineDistance, LineStyle: unoEnumVal(v.LineStyle), LineWidth: v.LineWidth,
    }));
    return;
  }
  cell.setPropertyValue(name, v);
}
// 把 src 单元格的格式抄到 dst：只写不同的属性（每条写入都是一次引擎往返），单条
// 失败吞掉继续——宁可少抄一项，也不能让整次写入失败。返回实际写了几项。
function copyCellFormat(src, dst) {
  let n = 0;
  for (let i = 0; i < SHEET_FMT_PROPS.length; i++) {
    const name = SHEET_FMT_PROPS[i][0], type = SHEET_FMT_PROPS[i][1];
    let sv;
    try { sv = src.getPropertyValue(name); } catch (e) { continue; }
    if (sv == null) continue;
    try { if (sheetFmtNorm(type, dst.getPropertyValue(name)) === sheetFmtNorm(type, sv)) continue; } catch (e) {}
    try { sheetFmtSet(dst, name, type, sv); n++; } catch (e) { /* 个别属性写不进去：跳过 */ }
  }
  return n;
}
function sheetCellEmpty(sheet, col, row) {
  try { return enumEq(sheet.getCellByPosition(col, row).getType(), css.table.CellContentType.EMPTY); }
  catch (e) { return true; }
}
function sheetRowSpanEmpty(sheet, row, c0, c1) {
  for (let c = c0; c <= c1; c++) if (!sheetCellEmpty(sheet, c, row)) return false;
  return true;
}
// 判定「上方两行是同一种数据行」用的格式签名：字体/字号/粗细/水平对齐/数字格式/
// 四边有无边框。刻意不含字色与底色——状态列标红、隔行底纹都是数据行里的常态，
// 算进去会让正常的表判成「不一致」而不沿用。
function sheetCellSig(cell) {
  const parts = [];
  for (const x of [['CharFontName', 'string'], ['CharFontNameAsian', 'string'], ['CharHeight', 'number'],
    ['CharWeight', 'number'], ['HoriJustify', 'enum:CellHoriJustify'], ['NumberFormat', 'number']]) {
    try { parts.push(sheetFmtNorm(x[1], cell.getPropertyValue(x[0]))); }
    catch (e) { parts.push('?'); }
  }
  for (const b of ['TopBorder2', 'BottomBorder2', 'LeftBorder2', 'RightBorder2']) {
    try { const v = cell.getPropertyValue(b); parts.push(v && v.LineWidth > 0 ? 1 : 0); } catch (e) { parts.push('?'); }
  }
  return parts.join('|');
}
// 目标行 row（写入前在 [c0,c1] 全空）是否应沿用 row-1 的格式：上方两行在跨度内
// 都有内容，且格式签名至少一半的列一致。对标 Excel 扩展格式「要有既有模式」的
// 思路——只有表头一行在上（表头下的第一条数据）时不扩，免得把表头格式抄进数据行。
function shouldInheritRowFormat(sheet, row, c0, c1) {
  if (row < 2) return false;
  if (sheetRowSpanEmpty(sheet, row - 1, c0, c1) || sheetRowSpanEmpty(sheet, row - 2, c0, c1)) return false;
  let same = 0;
  const total = c1 - c0 + 1;
  for (let c = c0; c <= c1; c++) {
    try {
      if (sheetCellSig(sheet.getCellByPosition(c, row - 1)) === sheetCellSig(sheet.getCellByPosition(c, row - 2))) same++;
    } catch (e) {}
  }
  return same * 2 >= total;
}
// 行高：上方行不是自动行高（OptimalHeight=false）时连行高一起抄。
function copyRowHeight(sheet, fromRow, toRow) {
  try {
    const rows = sheet.getRows();
    const src = rows.getByIndex(fromRow);
    if (src.getPropertyValue('OptimalHeight')) return;
    const dst = rows.getByIndex(toRow);
    dst.setPropertyValue('OptimalHeight', false);
    dst.setPropertyValue('Height', src.getPropertyValue('Height'));
  } catch (e) {}
}

// sheet_read_range(withFormat) 的格式摘要：每格只列与「Default」单元格样式不同的
// 关键项，键名与 sheet_format_cells 的参数同名（读回来可以原样喂回去）。
const SHEET_HALIGN_NAMES = ['standard', 'left', 'center', 'right', 'block', 'repeat'];
const SHEET_VALIGN_NAMES = ['standard', 'top', 'center', 'bottom', 'block'];
function sheetHex(c) { return '#' + ('000000' + (Number(c) >>> 0).toString(16)).slice(-6).toUpperCase(); }
function sheetNumFmtString(key) {
  try { return String(xModel.getNumberFormats().getByKey(key).getPropertyValue('FormatString')); } catch (e) { return null; }
}
function sheetRawFormat(ps) {
  const g = function (n) { try { return ps.getPropertyValue(n); } catch (e) { return undefined; } };
  const f = {};
  f.fontName = g('CharFontName');
  f.fontNameAsian = g('CharFontNameAsian');
  const h = g('CharHeight'); if (h != null) f.fontSize = Math.round(Number(h) * 10) / 10;
  const w = g('CharWeight'); if (w != null) f.bold = Number(w) > 100;
  const it = g('CharPosture'); if (it != null) f.italic = unoEnumVal(it) === 2 || unoEnumVal(it) === 1;
  const col = g('CharColor'); if (col != null) f.color = Number(col) === -1 ? 'auto' : sheetHex(col);
  const bg = g('CellBackColor'); const tr = g('IsCellBackgroundTransparent');
  if (bg != null) f.background = (tr === true || Number(bg) === -1) ? 'none' : sheetHex(bg);
  const ha = g('HoriJustify'); if (ha != null) f.hAlign = SHEET_HALIGN_NAMES[unoEnumVal(ha)] || String(unoEnumVal(ha));
  const va = g('VertJustify'); if (va != null) f.vAlign = SHEET_VALIGN_NAMES[unoEnumVal(va)] || String(unoEnumVal(va));
  const nf = g('NumberFormat'); if (nf != null) f.numberFormat = sheetNumFmtString(nf);
  const wr = g('IsTextWrapped'); if (wr != null) f.wrap = !!wr;
  let bs = '';
  [['t', 'TopBorder2'], ['b', 'BottomBorder2'], ['l', 'LeftBorder2'], ['r', 'RightBorder2']].forEach(function (x) {
    const v = g(x[1]); if (v && v.LineWidth > 0) bs += x[0];
  });
  f.borders = bs === 'tblr' ? 'all' : (bs || 'none');
  const cs = g('CellStyle'); if (cs != null) f.cellStyle = String(cs);
  return f;
}
function sheetDefaultFormat() {
  try {
    const st = xModel.getStyleFamilies().getByName('CellStyles').getByName('Default');
    const f = sheetRawFormat(st);
    f.borders = 'none';
    f.cellStyle = 'Default';
    return f;
  } catch (e) { return { borders: 'none', cellStyle: 'Default' }; }
}
// 与默认值相同的项一律去掉；numberFormat 'General'/'Standard' 视为默认。
function sheetFormatDiff(f, def) {
  const out = {};
  Object.keys(f).forEach(function (k) {
    const v = f[k];
    if (v == null || v === def[k]) return;
    if (k === 'numberFormat' && /^(General|Standard|常规)$/i.test(String(v))) return;
    out[k] = v;
  });
  // fontName 已报出且与中文字体相同：sheet_format_cells(fontName) 本就三种文字一起设，不再重复列。
  if (out.fontNameAsian != null && out.fontName != null && out.fontNameAsian === out.fontName) delete out.fontNameAsian;
  return out;
}

// ---- Impress（演示文稿 slide_*）原语 helpers --------------------------------
// 引擎自 r4 起含 Impress 模块（doc-editor.md 待 r4 验收更新口径）；pptx/odp 经
// load_document 打开后由 Impress 承载，doc_*（xModel.getText()）/sheet_*
// （xModel.getSheets()）在演示文稿上必然失败——slide_* 是对等原语集。文档类型
// 守卫集中在 resolvePage/resolveShape（同 resolveSheet/resolveWriterTable 口径）。
// 设计依据：docs/superpowers/specs/2026-08-07-impress-bridge-design.md §4/§4.3。
function isImpressDoc() {
  try { return !!(xModel && xModel.supportsService && xModel.supportsService('com.sun.star.presentation.PresentationDocument')); }
  catch (e) { return false; }
}
const NOT_PRESENTATION_MSG = '当前打开的不是演示文稿：slide_* 原语仅对 pptx/ppt/odp 生效。Word 文档请用 doc_* 原语，表格请用 sheet_* 原语；要操作演示文稿请先用 doc_open_file 打开它。';

// ---- 表格 / 演示文稿的键盘通道（v0.49.0 BUG-05）-----------------------------
// IME 覆盖层把按键转成 insert_at_cursor / insert_paragraph / move_cursor /
// delete_* / tab_key / ui_command，这些原语都从 Writer 的视图光标起步；Calc 与
// Impress 的控制器没有 getViewCursor（真引擎：「ctrl.getViewCursor is not a
// function」），命令被 execCommand 吞成 success:false——xlsx 里打字没反应。
// 这两类文档改由引擎自己的按键处理接手：XToolkitRobot 把按键投递给文档组件窗口，
// VCL 交给该帧的焦点子窗（单元格网格 / 公式栏 / 文本框），编辑态、公式栏同步、
// 提交与撤销都是引擎原生语义。投递是异步的（进 VCL 事件队列，本条命令返回后才
// 处理），先后顺序保持。真引擎实测（r5，无头）：
//   · 回车在 Calc 里提交并下移（用户点过格子之后；唯独紧跟在 UNO select() 之后
//     只提交不移动，引擎自己的行为，不补「下」——补了用户点格子后就会跳两格），
//     Impress 文本框里回车就是换段。
//   · 非编辑态的 Backspace 不弹「删除内容」对话框，Delete 直接清格；而原先的
//     .uno:SwBackspace 在表格里是哑弹、.uno:Delete 在 Calc 是那个对话框。
//   · Calc 非编辑态的 Esc 会把顶层帧退出全屏（同 .uno:Escape，见 ensureFullScreen），
//     编辑态的 Esc 取消输入；worker 分不清两态，所以 Esc 之后排一次全屏复位。
// Writer 一律不走这里。
function nativeKeyDoc() { return isCalcDoc() || isImpressDoc(); }
const NATIVE_ARROWS = { left: 'LEFT', right: 'RIGHT', up: 'UP', down: 'DOWN' };
const NATIVE_UI_KEYS = { line_start: 'HOME', line_end: 'END', line_start_sel: 'HOME', line_end_sel: 'END', page_up: 'PAGEUP', page_down: 'PAGEDOWN', escape: 'ESCAPE' };
// Posted keys that move or end, never change, text (#2657 finding 4: they do not make a PPT text edit "typed").
const NATIVE_TEXT_NEUTRAL_KEYS = new Set(['LEFT', 'RIGHT', 'UP', 'DOWN', 'HOME', 'END', 'PAGEUP', 'PAGEDOWN', 'ESCAPE']);
let keyRobot = null;
// Keys posted through keyRobot are applied when Qt next runs its event loop, not inside the command that posted
// them. An export queued right behind them (Cmd+S just after an IME commit in a PPT title or a Calc cell) would
// store the model before the text is in it; the keys then land during/after the export and, with the modified
// flag reset by the save, nothing re-saves (0.98.0 walk C1). Exports drain these keys first.
let nativeKeysPending = false;
// Text input (posted keys that change content, a PPT text edit) since the last saved export. A settle reports it as
// `changed` so the host saves even when the throttled 'modified' was dropped (IME commit then close, 0.98.1).
let inputSinceExport = false;
// Returns false when the keys could not be applied; they stay pending, so the next drain tries again and a settle
// does not report them applied (#2657 B2).
function drainNativeKeys() {
  if (!nativeKeysPending) return true;
  nativeKeysPending = false;
  try { css.awt.Toolkit.create(context).processEventsToIdle(); return true; }
  catch (e) { nativeKeysPending = true; log('drainNativeKeys: ' + errStr(e)); return false; }
}
// Impress text editing and saving (0.98.0 walks C1, Windows 12-26 A/B/C, Mac 12-25). While a shape's text is being
// edited, the typed text lives in the edit view; a UNO read of that shape's text (shape.getText(), getString, a text
// cursor) through the model fills the shape's UNO text cache with the text of that moment and can leave the model
// short of the last keys when editing ends (measured headless r16: title "Hell" on disk and in the model while the
// screen showed "Hello"). And after a text edit that an export read part-way, the first read once editing has ended
// still returns the text of that export: the next save stores the old text, the second one the new (one save late).
// So: the toolbar reads the format through command states while text is being edited (impressEditCharFormat), never
// the shape's text; exports read every shape typed into since the last export once before storing (that read brings
// the cache to the model's text) and read it again afterwards; a text edit that an export read part-way reports a
// change when it ends, so the host saves the committed text.
function unoCommandStatus(name) {
  const u = new css.util.URL({ Complete: name });
  const h = { val: u };
  css.util.URLTransformer.create(context).parseStrict(h);
  const url = h.val && h.val.Complete ? h.val : u;
  const d = ctrl.getFrame().queryDispatch(url, '', 0);
  if (!d) return null;
  let out = null;
  const l = zetajs.unoObject([css.frame.XStatusListener], {
    statusChanged(e) { let v; try { v = zetajs.fromAny(e.State); } catch (x) {} out = { enabled: !!e.IsEnabled, state: v }; },
    disposing() {},
  });
  d.addStatusListener(l, url);
  d.removeStatusListener(l, url);
  return out;
}
// Inserting a soft hyphen is only available while text is being edited (measured r16: off with no selection, with a
// shape selected and after Esc; on in an empty or typed title being edited).
function impressTextEditing() {
  return impressTextEditState() === true;
}
// true / false when the engine answered, null when it did not (the status lookup threw or gave no status). Only the
// closing settle and impressEditEnded tell unknown from "not editing" (#2657 B2, finding 6); other callers treat
// unknown as not editing.
function impressTextEditState() {
  if (!isImpressDoc()) return false;
  try { const st = unoCommandStatus('.uno:InsertSoftHyphen'); return st ? !!st.enabled : null; } catch (e) { return null; }
}
// A UNO shape reference the worker keeps after a read keeps that shape's UNO text cache alive: while its text is
// being edited, every later read through it, the export's included, returns the text of its first read (measured
// headless r16: with the toolbar's references kept, three saves with the caret in the box all stored the same empty
// title; with none kept each save had the text typed so far). The toolbar's read lets go of the references it took.
function releaseImpressRead(ctx) {
  if (!ctx) return;
  releaseUno(ctx.selectedShape, ctx.textRange, ctx.selectedRawShape, ctx.fallbackShape, ctx.page);
}
// The character format at the caret of the text being edited, from the same command states LibreOffice's own toolbar
// shows. Same fields as shapeCharFormat.
function impressEditCharFormat() {
  const out = {};
  const on = function (name) { try { const st = unoCommandStatus(name); return !!(st && st.state === true); } catch (e) { return false; } };
  out.bold = on('.uno:Bold');
  out.italic = on('.uno:Italic');
  out.underline = on('.uno:Underline');
  out.strikethrough = on('.uno:Strikeout');
  try { const st = unoCommandStatus('.uno:CharFontName'); if (st && st.state && st.state.Name) out.fontName = String(st.state.Name); } catch (e) {}
  try { const st = unoCommandStatus('.uno:FontHeight'); if (st && st.state && Number(st.state.Height) > 0) out.fontSize = Number(st.state.Height); } catch (e) {}
  try {
    const st = unoCommandStatus('.uno:Color');
    if (st && typeof st.state === 'number') out.color = st.state === -1 ? 'auto' : '#' + ('000000' + (st.state >>> 0).toString(16)).slice(-6);
  } catch (e) {}
  out.alignment = on('.uno:CenterPara') ? 'center' : on('.uno:RightPara') ? 'right' : on('.uno:JustifyPara') ? 'justify' : 'left';
  return out;
}
// Slides (0-based) typed into since the last export, and whether an export read the text being edited.
const impressTypedPages = new Set();
let impressEditSaved = false, impressTypedModel = null, impressTypedAll = false;
// Keys that may change text were posted into the slides since a closing settle last saw no text edit going on (or
// ended one). Only then does
// a closing settle that ends the edit report a change (#2657 finding 4: one click into a box of an encrypted or pre-97
// read-only file, then close, was reported as an edit and the close warned about it).
let impressEditTyped = false;
// all of this belongs to one loaded document
function impressSaveStateFor() {
  if (impressTypedModel === xModel) return;
  impressTypedModel = xModel; impressTypedPages.clear(); impressEditSaved = false; impressTypedAll = false; impressEditTyped = false;
}
// Slides were added, deleted, moved, or an undo/redo may have done so: the positions noted no longer name the slides
// typed on, so the next save reads every slide (execCommand, structure_changed).
function noteImpressStructureChanged() {
  impressSaveStateFor();
  if (lastEdited && lastEdited.kind === 'impress') lastEdited = null; // its position no longer names the slide
  if (impressTypedPages.size || impressEditSaved) impressTypedAll = true;
}
function currentSlideIndex0() {
  try { return Number(ctrl.getCurrentPage().getPropertyValue('Number')) - 1; } catch (e) { return -1; }
}
function noteImpressTyping() {
  impressSaveStateFor();
  const i = currentSlideIndex0();
  if (i >= 0) impressTypedPages.add(i);
  lastEdited = i >= 0 ? { model: xModel, kind: 'impress', slide: i } : null;
}
// The place typed into last (a slide, a cell): after a save the host reads it back from the saved bytes
// (savedInputCheck.js, #2657 block 2).
let lastEdited = null;
function noteCalcTyping() {
  try {
    const sheet = ctrl.getActiveSheet();
    const sel = ctrl.getSelection();
    let a = null;
    if (sel && typeof sel.getCellAddress === 'function') a = sel.getCellAddress();
    let idx = -1;
    try { const n = String(sheet.getName()); const names = xModel.getSheets().getElementNames(); idx = names.indexOf(n); } catch (e) {}
    lastEdited = a && idx >= 0 ? { model: xModel, kind: 'calc', sheet: idx, col: a.Column, row: a.Row } : null;
    releaseUno(sel, sheet);
  } catch (e) { lastEdited = null; }
}
// A Calc cell being typed into (not yet committed): soft hyphens can be inserted only in cell edit mode.
// true / false when the engine answered, null when it did not (the status lookup threw or gave no status), the way
// impressTextEditState tells them apart. An unknown state is not taken as "not typing" (#2657 second block, failure 2).
function calcCellEditState() {
  if (!isCalcDoc()) return false;
  try { const st = unoCommandStatus('.uno:InsertSoftHyphen'); return st ? !!st.enabled : null; } catch (e) { return null; }
}
// dev-board#2825: an explicit save (Cmd+S, closing the tab, quitting) commits the cell being typed into for the user,
// the way Enter does, then puts the selection back where it was (Enter moves it down). Only the engine's own cell
// editor is committed: an input-method phrase still being composed lives in the editor page's overlay, not in the
// cell, and the host never asks for a commit while one is (half-typed pinyin is never written into a cell).
// Returns true once the engine answers that the cell is no longer being edited.
// No Enter is pressed when it could raise a Calc dialog (dev-board#2825 r2, review item 5): a formula (a broken one
// asks about a correction), a cell with a validity rule (a refused value stops with a message box), or input this
// worker did not see typed. Dialogs in this build often cannot be dismissed and would hold the engine; the cell is
// left as it is and the settle answers CELL_EDIT_NOT_ENDED, so the bar says to press Enter.
function commitCalcCellEdit() {
  let sel = null;
  try { sel = ctrl.getSelection(); } catch (e) { sel = null; }
  try {
    const risk = calcCommitRisk(sel);
    if (risk) { log('commitCalcCellEdit: not committed, ' + risk); return false; }
    postNativeKeys([{ key: 'RETURN' }]);
    if (nativeKeysPending) { log('commitCalcCellEdit: Enter was not applied'); return false; }
    if (calcCellEditState() !== false) { log('commitCalcCellEdit: the cell is still being edited'); return false; }
    calcEditInput = null;
    if (sel) restoreCalcSelectionAfterEnter(sel);
    return true;
  } catch (e) { log('commitCalcCellEdit: ' + errStr(e)); return false; }
  finally { releaseUno(sel); }
}
// What has been typed into the cell being edited, followed from the keys posted to it (dev-board#2825 r2, item 5):
// { model, text } while an edit seen from its first key is open; text null when it cannot be followed (the edit was
// opened by a double-click or F2, the caret was moved inside it). null: no cell
// being edited. Read only to decide whether the save may press Enter for the user.
let calcEditInput = null;
const CALC_EDIT_END_KEYS = new Set(['RETURN', 'TAB', 'ESCAPE']);
// Called with the keys about to be posted, before they are applied.
function trackCalcEditKeys(keys) {
  if (!isCalcDoc()) return;
  let text; // undefined: no cell being edited
  if (calcEditInput && calcEditInput.model === xModel) text = calcEditInput.text;
  else if (keys.some(function (k) { return !k.key || k.key === 'BACKSPACE'; })) text = calcCellEditState() === false ? undefined : null;
  else return; // keys that do not open an edit, none followed: nothing to follow
  for (let i = 0; i < keys.length; i++) {
    const k = keys[i];
    if (!k.key) { if (text === undefined) text = ''; if (text !== null) text += k.ch || ''; }
    // on a selected cell Backspace clears it and opens the edit; in an edit it removes the last character typed
    else if (k.key === 'BACKSPACE') { if (text === undefined) text = ''; else if (text) text = Array.from(text).slice(0, -1).join(''); }
    else if (k.key === 'DELETE') { /* at the end of what was typed it removes nothing; outside an edit opens none */ }
    else if (CALC_EDIT_END_KEYS.has(k.key)) text = undefined;
    else if (text !== undefined) text = null; // an arrow, Home, F2...: the caret moved, or the edit ended
  }
  calcEditInput = text === undefined ? null : { model: xModel, text: text };
}
// LibreOffice takes input starting with = as a formula, and + or - too unless it is a plain number.
function calcFormulaLike(text) {
  const s = String(text);
  if (s.charAt(0) === '=') return true;
  return /^[+-]/.test(s) && !/^[+-][0-9][0-9.,]*%?$/.test(s);
}
// true when a cell of the selection has a validity rule, or when that cannot be read.
function calcSelectionValidated(sel) {
  if (!sel) return true;
  const any = unoEnumVal(css.sheet.ValidationType.ANY);
  const ruled = function (r) {
    const v = r.getPropertyValue('Validation');
    try { return unoEnumVal(v.getPropertyValue('Type')) !== any; } finally { releaseUno(v); }
  };
  try {
    let multi = false;
    try { multi = !!sel.supportsService('com.sun.star.sheet.SheetCellRanges'); } catch (e) { multi = false; }
    const ranges = [];
    if (multi) { for (let i = 0, n = sel.getCount(); i < n; i++) ranges.push(sel.getByIndex(i)); }
    else ranges.push(sel);
    try {
      for (let i = 0; i < ranges.length; i++) {
        const r = ranges[i];
        if (ruled(r)) return true;
        // a range whose cells differ reads as "no rule" above; its parts with one format each are read one by one
        let parts = null;
        try { parts = r.getCellFormatRanges(); } catch (e) { parts = null; }
        if (!parts) continue;
        try {
          const n = parts.getCount();
          if (n > 64) return true;
          for (let j = 0; j < n; j++) { const part = parts.getByIndex(j); try { if (ruled(part)) return true; } finally { releaseUno(part); } }
        } finally { releaseUno(parts); }
      }
    } finally { if (multi) ranges.forEach(function (r) { releaseUno(r); }); }
    return false;
  } catch (e) { log('commitCalcCellEdit: validity rules not read: ' + errStr(e)); return true; }
}
// Why Enter must not be pressed for the user, or '' when it may.
function calcCommitRisk(sel) {
  const t = calcEditInput && calcEditInput.model === xModel ? calcEditInput : null;
  if (!t || t.text === null) return 'what the cell holds was not seen typed';
  if (calcFormulaLike(t.text)) return 'the cell holds a formula';
  if (calcSelectionValidated(sel)) return 'the cell has a validity rule';
  return '';
}
// Put the selection back the way the user had it before the commit's Enter (dev-board#2825 r2, fix 3).
// One cell: Enter moved the cursor down; select() puts it back but marks the cell (a marked cell makes the next Enter
// only commit, not move), so the mark is dropped with an empty selection, which leaves the cursor where it is.
// A range (or several): Enter moved the active cell one step inside the marked range and kept the range; select()
// would move the active cell to the range's start, so Shift+Enter steps it back instead and the range stays as it was.
function restoreCalcSelectionAfterEnter(sel) {
  let single = false;
  try { single = !!sel.supportsService('com.sun.star.sheet.SheetCell'); } catch (e) { single = false; }
  if (single) {
    let none = null;
    try {
      ctrl.select(sel);
      none = xModel.createInstance('com.sun.star.sheet.SheetCellRanges');
      ctrl.select(none);
    } catch (e) { log('commitCalcCellEdit: selection not restored: ' + errStr(e)); }
    finally { releaseUno(none); }
    return;
  }
  try {
    postNativeKeys([{ key: 'RETURN', shift: true }]);
    if (nativeKeysPending) log('commitCalcCellEdit: Shift+Enter was not applied, the active cell stays one step on');
  } catch (e) { log('commitCalcCellEdit: active cell not restored: ' + errStr(e)); }
}
// The host shows "a cell is still being edited, press Enter" instead of "saved" while a Calc cell holds input the model
// does not have (Calc reports no change then, so an autosave has nothing to save and the bar would keep saying saved,
// dev-board#2825). Reported on change only: after posted keys settle and when the selection changes.
let calcCellEditReported = false, calcCellEditModel = null;
function reportCalcCellEdit() {
  if (calcCellEditModel !== xModel) { calcCellEditModel = xModel; calcCellEditReported = false; }
  if (!isCalcDoc()) return;
  const now = calcCellEditState() === true;
  if (!now) calcEditInput = null;
  if (now === calcCellEditReported) return;
  calcCellEditReported = now;
  post('cell-edit', { editing: now, documentSeq: docSeq });
}
// What the saved bytes must hold for the place typed into last, read from the model after the export.
// null: nothing typed (or slides moved since): nothing to check.
// { pending }: input not handed to the model yet (a PPT text still being edited, a Calc cell still being typed into):
// the save cannot hold it; the host keeps the document dirty, and the end of the edit reports a change.
// { unknown }: typed, but the model could not be read: the host cannot confirm the save.
function lastEditedExpectation() {
  const le = lastEdited;
  if (!le || le.model !== xModel) return null;
  try {
    if (le.kind === 'impress') {
      if (!isImpressDoc()) return null;
      if (impressTextEditing()) { impressEditSaved = true; return { kind: 'impress', pending: true }; }
      // every shape's text as it is, one entry a shape (empty ones left out); compared shape by shape
      const texts = readSlideShapeTexts([le.slide]).filter(function (t) { return typeof t === 'string' && t !== ''; });
      return { kind: 'impress', slide: le.slide, texts: texts };
    }
    if (le.kind === 'calc') {
      if (!isCalcDoc()) return null;
      const cellEdit = calcCellEditState();
      if (cellEdit === true) return { kind: 'calc', pending: true };
      if (cellEdit === null) return { kind: 'calc', unknown: true };
      const sheets = xModel.getSheets();
      const sheet = sheets.getByIndex(le.sheet);
      const cell = sheet.getCellByPosition(le.col, le.row);
      const type = unoEnumVal(cell.getType());
      const T = css.table.CellContentType;
      const out = { kind: 'calc', sheet: le.sheet, cell: colLetterOf(le.col) + (le.row + 1) };
      if (enumEq(type, T.VALUE)) out.value = Number(cell.getValue());
      else if (enumEq(type, T.TEXT)) out.text = String(cell.getString());
      else if (enumEq(type, T.EMPTY)) out.empty = true;
      else if (enumEq(type, T.FORMULA)) {
        out.formula = String(cell.getFormula());
        let err = 0; try { err = cell.getError(); } catch (e) {}
        if (!err) {
          let isValue = false;
          try {
            const FR_VALUE = (css.sheet && css.sheet.FormulaResult && css.sheet.FormulaResult.VALUE != null) ? css.sheet.FormulaResult.VALUE : 1;
            isValue = unoEnumVal(cell.getPropertyValue('FormulaResultType')) === unoEnumVal(FR_VALUE);
          } catch (e) {}
          if (isValue) out.value = Number(cell.getValue()); else out.text = String(cell.getString());
        }
      } else out.unknown = true;
      releaseUno(cell, sheet, sheets);
      return out;
    }
  } catch (e) { log('lastEditedExpectation: ' + errStr(e)); return { kind: le.kind, unknown: true }; }
  return null;
}
// One read of every shape's text on the given slides.
function readSlideShapeTexts(indexes) {
  const out = [];
  let pages = null; try { pages = xModel.getDrawPages(); } catch (e) { return out; }
  for (const i of indexes) {
    let page = null; try { page = pages.getByIndex(i); } catch (e) { continue; }
    let n = 0; try { n = page.getCount(); } catch (e) { n = 0; }
    for (let k = 0; k < n; k++) {
      let shape = null;
      try { shape = page.getByIndex(k); out.push(shapeText(shape)); } catch (e) { out.push(null); }
      releaseUno(shape);
    }
    releaseUno(page);
  }
  releaseUno(pages);
  return out;
}
// Before an Impress export: read the slides typed into, except the one whose text is being edited (the export reads
// that once; the end of the edit then reports a change, see impressEditEnded). Returns what to check afterwards.
function primeTypedShapeTexts() {
  impressSaveStateFor();
  if (!impressTypedPages.size) return null;
  let skip = -1;
  if (impressTextEditing()) { impressEditSaved = true; skip = currentSlideIndex0(); }
  let all = [];
  if (impressTypedAll) { let n = 0; try { n = xModel.getDrawPages().getCount(); } catch (e) {} for (let i = 0; i < n; i++) all.push(i); }
  const pages = (impressTypedAll ? all : Array.from(impressTypedPages)).filter(function (i) { return i !== skip; });
  return pages.length ? { pages: pages, all: impressTypedAll, skip: skip, texts: readSlideShapeTexts(pages) } : null;
}
// After the export the same slides must read the same. If one does not, the export may hold the older text: the
// document reports a change and the host saves again. Otherwise those slides are settled.
function checkTypedShapeTexts(before) {
  if (!before) return true;
  const after = readSlideShapeTexts(before.pages);
  const same = after.length === before.texts.length && after.every(function (t, i) { return t === before.texts[i]; });
  if (same) {
    before.pages.forEach(function (i) { impressTypedPages.delete(i); });
    // after a structural change only the slide being edited (if any) stays to be read
    if (before.all) { impressTypedAll = false; if (before.skip >= 0) impressTypedPages.add(before.skip); }
  }
  else log('impress export: shape text changed while saving; saving again');
  return same;
}
// export_document: before storing (returns what to check afterwards) and after.
function impressSaveStart() {
  if (!isImpressDoc()) return null;
  if (impressEditSaved) impressEditEnded();
  return primeTypedShapeTexts();
}
function impressSaveDone(before) {
  if (!checkTypedShapeTexts(before)) reportImpressChange();
}
// A text edit that an export read part-way has ended: report a change so the committed text is saved.
// Only a positive "not editing" counts (#2657 finding 6): when the engine does not say, the edit may still be going
// on, so the flag stays and the next selection change, save or settle asks again.
function impressEditEnded() {
  impressSaveStateFor();
  if (!impressEditSaved || impressTextEditState() !== false) return;
  impressEditSaved = false;
  reportImpressChange();
}
function reportImpressChange() {
  inputSinceExport = true;
  let was = true;
  try { was = !!xModel.isModified(); if (!was) xModel.setModified(true); } catch (e) {}
  // false -> true is reported by the modify listener; a flag that was already set reports nothing by itself
  if (was) { editGen++; post('modified'); }
}
// Input the engine has not applied yet (posted keys, an Enter that commits a Calc cell) and a PPT text edit that has
// ended: applied and reported now (get_doc_kind settle).
// endTextEdit (the editor is about to close: tab closed, app quitting): a PPT text being edited is ended the way Esc
// ends it, so the box's text is committed to the slide before the save reads it.
// Returns null when settled, else a code: the posted keys could not be applied (INPUT_NOT_APPLIED, #2657 B2), the
// text edit asked to end is still going on (TEXT_EDIT_NOT_ENDED, R2) or the engine did not say whether it is
// (TEXT_EDIT_UNKNOWN, B2). Its text is then not known to be committed, so the save cannot be taken as holding it; the
// host keeps the document. Only a positive answer counts as settled.
function settleInput(endTextEdit, commitCell) {
  let code = null, committedCell = false;
  if (nativeKeyDoc()) { nativeKeysPending = true; if (!drainNativeKeys()) code = 'INPUT_NOT_APPLIED'; }
  if (endTextEdit && isImpressDoc()) {
    const editing = impressTextEditState();
    if (editing === null) { log('settle: the text edit state is unknown'); code = code || 'TEXT_EDIT_UNKNOWN'; }
    else if (editing) {
      postNativeKeys([{ key: 'ESCAPE' }]);
      // report the change below, so the closing save writes the committed text; an edit nothing was typed into (a
      // click) changed nothing (finding 4)
      if (impressEditTyped) impressEditSaved = true;
      const after = impressTextEditState();
      if (after === true) { log('settle: the text edit did not end'); code = code || 'TEXT_EDIT_NOT_ENDED'; }
      else if (after === null) { log('settle: the text edit state after Esc is unknown'); code = code || 'TEXT_EDIT_UNKNOWN'; }
      else if (nativeKeysPending) { log('settle: Esc was not applied'); code = code || 'INPUT_NOT_APPLIED'; }
      else impressEditTyped = false;
    }
    else impressEditTyped = false;
  }
  // A Calc cell still being typed into holds input the model does not have (Calc reports no change while a cell is
  // typed into, so a clean document would look saved, #2657 second block, failure 2). commitCell (an explicit save:
  // Cmd+S, closing the tab, quitting, dev-board#2825): committed for the user the way Enter does. Otherwise, or when
  // the commit does not take, the save cannot hold it and the host says a cell is still being edited.
  if (isCalcDoc()) {
    let cellEdit = calcCellEditState();
    if (cellEdit === true && commitCell && !code) {
      if (commitCalcCellEdit()) { committedCell = true; cellEdit = false; log('settle: committed the cell being typed into'); }
      else cellEdit = calcCellEditState();
    }
    if (cellEdit === true) { log('settle: a cell is still being typed into'); code = code || 'CELL_EDIT_NOT_ENDED'; }
    else if (cellEdit === null) { log('settle: the cell edit state is unknown'); code = code || 'TEXT_EDIT_UNKNOWN'; }
    try { reportCalcCellEdit(); } catch (e) {}
  }
  if (impressEditSaved) impressEditEnded();
  return { code: code, committedCell: committedCell };
}
let nativeKeyRefreshTimer = 0;
function scheduleNativeKeySelectionRefresh() {
  if (typeof setTimeout !== 'function') return;
  if (nativeKeyRefreshTimer) clearTimeout(nativeKeyRefreshTimer);
  nativeKeyRefreshTimer = setTimeout(function () {
    nativeKeyRefreshTimer = 0;
    // Esc (or Tab out) can end a text edit without changing the selection
    if (impressEditSaved) { try { impressEditEnded(); } catch (e) {} }
    // a cell typed into, or one Esc / Enter / Tab ended (dev-board#2825)
    if (isCalcDoc()) { try { reportCalcCellEdit(); } catch (e) {} }
    try { post('sel_changed', { cursorRectRaw: EXEC.get_cursor_rect(), documentSeq: docSeq }); } catch (e) {}
  }, 60);
}
// keys: [{key:'RETURN'|..., shift, ch}]；key 缺省 = 纯字符（KeyCode 0）。
// #2657 second block, failure 3: LibreOffice marks the document modified when a text edit of an EMPTY placeholder
// (a click into it, nothing typed) handles a navigation key or ends on Esc (measured r16: 2 modified events on the
// closing settle's Esc, 4 more for arrows, Home, End; the worker had reported no edit). A writable file was then saved
// again on close and a read-only one asked about unsaved changes. Only while such keys are applied in a text edit of a
// clean document nothing was typed into, the modify listener reports nothing and the flag is cleared again.
let impressQuietKeys = 0;
// Which of these keys change content, for `inputSinceExport` (#2738 F1): characters, Backspace and Delete always do
// (outside a Calc cell edit, Delete and Backspace clear the cell). Tab and Return only move the selection in Calc when
// no cell is being edited and in Impress when no text is being edited (Tab to the next object, Return on a selected
// shape enters its text); in a text edit they insert. Calc navigation keys count when the engine marks the model
// modified while applying them (Return committing an edit does).
function postNativeKeys(keys) {
  if (!keyRobot) keyRobot = css.awt.Toolkit.create(context);
  if (isCalcDoc()) { try { trackCalcEditKeys(keys); } catch (e) { calcEditInput = null; } }
  let quiet = false;
  if (isImpressDoc() && !impressEditTyped && keys.every(function (k) { return k.key && NATIVE_TEXT_NEUTRAL_KEYS.has(k.key); })) {
    try { quiet = !xModel.isModified() && impressTextEditState() === true; } catch (e) { quiet = false; }
  }
  const textInput = keys.some(function (k) { return k.key ? /^(BACKSPACE|DELETE)$/.test(k.key) : !!k.ch; });
  const navInput = !textInput && keys.some(function (k) { return /^(RETURN|TAB)$/.test(k.key || ''); });
  // unknown counts as editing: a missed change loses text, a false one only saves again
  const editingText = navInput && isImpressDoc() && impressTextEditState() !== false;
  let wasModified = true;
  if (navInput && !editingText) { try { wasModified = !!xModel.isModified(); } catch (e) {} }
  const source = ctrl.getFrame().getComponentWindow();
  for (let i = 0; i < keys.length; i++) {
    const k = keys[i];
    const ev = new css.awt.KeyEvent({ Source: source, KeyCode: k.key ? css.awt.Key[k.key] : 0,
      KeyChar: k.ch || String.fromCharCode(0), Modifiers: k.shift ? css.awt.KeyModifier.SHIFT : 0, KeyFunc: 0 });
    keyRobot.keyPress(ev);
    keyRobot.keyRelease(ev);
  }
  nativeKeysPending = true;
  if (textInput || (navInput && editingText)) inputSinceExport = true;
  if (isImpressDoc()) {
    if (textInput || (navInput && editingText)) impressEditTyped = true;
    noteImpressTyping();
  }
  else if (isCalcDoc()) noteCalcTyping(); // the cell being typed into, before the keys move the cursor
  // Apply them now, inside this command (#2657): left to Qt's next turn, a click that ends the edit (outside the PPT
  // text box, another cell) or a command right behind could be handled first and the last key went nowhere
  // (headless r16: "HelloNo" saved for "HelloNow"). Measured about 2-5 ms a key.
  if (quiet) impressQuietKeys++;
  try {
    drainNativeKeys();
    if (quiet) { try { if (xModel.isModified()) xModel.setModified(false); } catch (e) {} }
  } finally { if (quiet) impressQuietKeys--; }
  if (navInput && !editingText && !wasModified) { try { if (xModel.isModified()) inputSinceExport = true; } catch (e) {} }
  scheduleNativeKeySelectionRefresh();
  // Wake Qt's idle queue so Impress and Calc paint the posted input promptly
  // (office-tier1 O8: Calc bursts painted only after the last key, 0.9-1.8 s late).
  if (isImpressDoc() || isCalcDoc()) Module.resumeMainLoop();
  return { success: true, native: true, keys: keys.length };
}
// 全屏标志在引擎处理完投递的 Esc 之后才翻（异步，时点不定），所以 1.5 秒内每
// 100ms 看一眼，翻了就补回（Calc 实测只翻标志、帧尺寸不变，补标志即复原）。
function restoreFullScreenSoon() {
  let left = 15;
  const tick = function () {
    try { if (!ctrl.getFrame().getContainerWindow().FullScreen) ensureFullScreen(); } catch (e) {}
    if (--left > 0) setTimeout(tick, 100);
  };
  setTimeout(tick, 100);
}
// 当前文档内核类型——get_doc_kind 诊断 action 与 load_document 返回值共用，宿主
// 据此按 kind 隐藏「审阅」按钮/ReviewPanel（Calc/Impress 都没有修订机制）。
function docKindOf() {
  try { if (isWriterDoc()) return 'writer'; } catch (e) {}
  try { if (isCalcDoc()) return 'calc'; } catch (e) {}
  try { if (isImpressDoc()) return 'impress'; } catch (e) {}
  return 'unknown';
}
// 统一失败返回：同时写 error（后端桥 handleEditorCommand 只回传 result.error）
// 与 message（worker 既有约定），两者同文——同 tableFail 口径（doc_table_* 已踩过）。
function slideFail(msg) { return { success: false, error: msg, message: msg }; }

// 位置/尺寸对外一律磅（pt），UNO 的 Position/Size 值结构体单位是 1/100 mm。
const PT_PER_HMM = 1 / 35.28;
function hmmToPt(hmm) { return Math.round(Number(hmm) * PT_PER_HMM * 100) / 100; }

// slideNumber 1 开始。命中后顺手 setCurrentPage（拟人：与 resolveSheet 切活动表
// 同一口径，操作在哪页要让用户看得见）。返回 {page, index} 或 {error}。
function resolvePage(p) {
  if (!isImpressDoc()) return { error: NOT_PRESENTATION_MSG };
  let pages;
  try { pages = xModel.getDrawPages(); } catch (e) { return { error: '读取幻灯片列表失败: ' + errStr(e) }; }
  const count = pages.getCount();
  const want = p && p.slideNumber != null ? Number(p.slideNumber) : NaN;
  if (!Number.isFinite(want) || want < 1 || want > count) {
    return { error: '页码越界: ' + (p && p.slideNumber) + '（共 ' + count + ' 页，1 开始）' };
  }
  const index = want - 1;
  let page;
  try { page = pages.getByIndex(index); } catch (e) { return { error: '定位幻灯片失败: ' + errStr(e) }; }
  try {
    if (ctrl && ctrl.getCurrentPage && ctrl.setCurrentPage) {
      const cur = ctrl.getCurrentPage();
      if (!cur || !unoSameDrawPage(cur, page)) ctrl.setCurrentPage(page);
    }
  } catch (e) {}
  return { page: page, index: index };
}
// XDrawPage 没有稳定的等值比较；退回按 Number 属性比对（GenericDrawPage.Number 只读）。
function unoSameDrawPage(a, b) {
  try {
    // 选区也可能是形状；读取不存在的属性即使捕获异常也会破坏 WASM 状态。
    if (!a.getPropertySetInfo().hasPropertyByName('Number') ||
        !b.getPropertySetInfo().hasPropertyByName('Number')) return a === b;
    return a.getPropertyValue('Number') === b.getPropertyValue('Number');
  } catch (e) { return a === b; }
}
// 用 .uno:MovePage* 把"当前页"从 fromIndex 挪到 toIndex（同一份 count 快照下，均
// 0-based）。调用前必须已 ctrl.setCurrentPage() 到源页。XDrawPages 无直接 move
// API（GenericDrawPage.Number 只读），只能走已验证可靠的 .uno: 派发——同「删除键
// 必须走 .uno: 调度」PR#164/166 一条经验；slide_move_page 与 slide_add_page 的
// 新页落点纠偏共用本函数。
// 定位 page 当前在 xModel.getDrawPages() 里的下标（0-based），找不到返回 -1、
// 顺带把当前总页数带出（out.total）。
function locatePageIndex(page, out) {
  try {
    const pages = xModel.getDrawPages();
    const total = pages.getCount();
    if (out) out.total = total;
    for (let i = 0; i < total; i++) {
      let cand; try { cand = pages.getByIndex(i); } catch (e) { continue; }
      if (unoSameDrawPage(cand, page)) return i;
    }
  } catch (e) {}
  return -1;
}
// 把 page 逐步移动到 toIndex（0-based），每步之间用 Number 属性核对是否真的挪动
// 了一步再继续——.uno:MovePageUp/Down 偶发不生效，不能假设一次 dispatch 必定
// 生效一步。不处理"挪进真正最后一页"这个特殊情形（见 movePageTo）。
// .uno:MovePage* 是界面派发：刚插过页、刚打开文档时，引擎主循环还没处理完上一步，派发会被静默忽略
// （office-tier1 实测：插页后立即移页原地不动，等 1.5s 再移就成）。没挪到位时让出事件循环再试，
// 最多约 1.5s；仍失败才如实报错。
//
// 另一种静默失效（office-tier1 实测）：宿主把菜单栏、状态栏、工具栏三样**同时**藏掉后
// （set_chrome 此时把整个 LayoutManager 设为不可见），.uno:MovePage* 派发一律不生效。
//
// 旧做法（把状态栏显示一下再藏回去）靠的其实是 set_chrome 的副作用：显示任一项会
// lm.setVisible(true)，藏回状态栏却不会再 setVisible(false)——LayoutManager 从此一直可见，
// 宿主靠它藏住的原生「幻灯片」窗格和属性侧栏就整片露出来，且关掉弹层也不消失
// （巡检 20261206-0330，dev-board#2023）。现在只在重试移页期间打开 LayoutManager（不靠状态栏副作用），重试结束——无论成败——立即藏回。
function showHiddenLayout() {
  let lm = null;
  try { lm = ctrl.getFrame().getPropertyValue('LayoutManager'); } catch (e) { return null; }
  try { if (!lm || lm.isVisible()) return null; lm.setVisible(true); return lm; } catch (e) { return null; }
}
// dev-board#2301: SID_MOVE_PAGE_* are served only by the slide sorter's view shell (SlideSorterViewShell, the
// native slide pane). The host hides the chrome right after load, so the LayoutManager is invisible before
// that pane exists: SfxWorkWindow then refuses to create the pane's child window, sd's ConfigurationUpdater
// retries with back-off (0.1 s, 1 s, then every 10 s), and after a few idle seconds the short LayoutManager
// show in slideMoveRetry no longer meets a retry, so every move is a no-op. When that shell is missing
// (.uno:PagesPerRow, a slide sorter slot, is disabled), show the LayoutManager, request a configuration update
// and run the engine to idle in this same call, then hide it again. The pane stays hidden but its slide sorter
// remains for later moves. No undo action; show and hide happen in one synchronous worker call.
function ensureSlideSorterShell() {
  let enabled = false;
  try {
    const h = { val: new css.util.URL({ Complete: '.uno:PagesPerRow' }) };
    css.util.URLTransformer.create(context).parseStrict(h);
    const d = ctrl.getFrame().queryDispatch(h.val, '', 0);
    if (!d) return;
    const l = zetajs.unoObject([css.frame.XStatusListener], { statusChanged(e) { enabled = !!e.IsEnabled; }, disposing() {} });
    // Relies on the dispatcher answering statusChanged synchronously inside addStatusListener (sd does). A late
    // answer only costs time: the shell is then rebuilt on every move (~120 ms), never a wrong move.
    d.addStatusListener(l, h.val);
    d.removeStatusListener(l, h.val);
  } catch (e) { return; }
  if (enabled) return;
  const lm = showHiddenLayout();
  if (!lm) return;
  try {
    ctrl.getConfigurationController().update();
    css.awt.Toolkit.create(context).processEventsToIdle();
  } catch (e) {} finally {
    try { lm.setVisible(false); css.awt.Toolkit.create(context).processEventsToIdle(); } catch (e) {}
  }
}
async function slideMoveRetry(page, from, to, toIndex) {
  const shownLayout = showHiddenLayout();
  try {
    return await slideMoveRetryInner(page, from, to, toIndex);
  } finally {
    if (shownLayout) { try { shownLayout.setVisible(false); } catch (e) {} }
  }
}
async function slideMoveRetryInner(page, from, to, toIndex) {
  let finalIndex = -1;
  try {
    finalIndex = movePageTo(page, toIndex);
    if (finalIndex === toIndex) {
      return { success: true, from: from + 1, to: to, slides: slidePageListBrief(), note: '页码已重排，后续操作以 slides 里的新页码为准' };
    }
  } catch (e) { /* 照常走下面的让出重试 */ }
  for (let attempt = 0; attempt < 10; attempt++) {
    try { Module.resumeMainLoop(); } catch (e) {}
    await new Promise(function (r) { setTimeout(r, 150); });
    finalIndex = movePageTo(page, toIndex);
    if (finalIndex === toIndex) {
      return { success: true, from: from + 1, to: to, slides: slidePageListBrief(), note: '页码已重排，后续操作以 slides 里的新页码为准' };
    }
    if (finalIndex < 0) break;
  }
  return slideFail('移动幻灯片未达预期位置: 目标第 ' + to + ' 页，实际落在第 ' + (finalIndex + 1) + ' 页');
}
function movePageStepwise(page, toIndex, maxSteps) {
  const cap = maxSteps || 50;
  let curIndex = -1;
  for (let steps = 0; steps <= cap; steps++) {
    const loc = {}; curIndex = locatePageIndex(page, loc);
    if (curIndex === -1) return -1;
    if (curIndex === toIndex || steps === cap) return curIndex;
    try {
      if (ctrl && ctrl.setCurrentPage) ctrl.setCurrentPage(page);
      let cur = null;
      try { cur = ctrl && ctrl.getCurrentPage ? ctrl.getCurrentPage() : null; } catch (e) {}
      if (!cur || !unoSameDrawPage(cur, page)) return -2;
      dispatchUno(curIndex < toIndex ? '.uno:MovePageDown' : '.uno:MovePageUp');
    } catch (e) { return curIndex; }
  }
  return curIndex;
}
// A .pptx keeps its text sizes on the master's placeholders, not in the styles; placeholders the engine makes for a
// new slide take the style's 18 pt, so a new slide's title was tiny (dev-board#2302). Copy the sizes from the master's
// placeholder of the same kind onto empty placeholders that have no size of their own.
function matchMasterTextSize(page) {
  const SIZES = ['CharHeight', 'CharHeightAsian', 'CharHeightComplex'];
  let master = null, DIRECT = null;
  try { DIRECT = css.beans.PropertyState.DIRECT_VALUE; master = page.getMasterPage(); } catch (e) { return; }
  const firstOfType = (pg, type) => {
    for (let i = 0; i < pg.getCount(); i++) { try { const sh = pg.getByIndex(i); if (String(sh.getShapeType()) === type) return sh; } catch (e) {} }
    return null;
  };
  for (let i = 0; i < page.getCount(); i++) {
    let sh = null, type = '';
    try { sh = page.getByIndex(i); type = String(sh.getShapeType()); } catch (e) { continue; }
    if (!/\.(TitleTextShape|OutlinerShape|SubtitleShape)$/.test(type)) continue;
    try { if (String(sh.getString ? sh.getString() : '') !== '') continue; } catch (e) {}
    const from = firstOfType(master, type === 'com.sun.star.presentation.SubtitleShape' ? 'com.sun.star.presentation.OutlinerShape' : type);
    if (!from) continue;
    for (const k of SIZES) {
      try {
        if (enumEq(sh.getPropertyState(k), DIRECT) || !enumEq(from.getPropertyState(k), DIRECT)) continue;
        sh.setPropertyValue(k, from.getPropertyValue(k));
      } catch (e) {}
    }
  }
}
// A .pptx comes in with one master page per PowerPoint layout. A slide inserted after the title slide inherits the
// "Title Slide" master, which has no body area: with a body layout the engine puts the body over the title, and the
// title stays centred (dev-board#2302). These two find that case and give the slide the master whose single body
// area sits below its title, as PowerPoint picks "Title and Content".
function placeholderAreas(pg) {
  const out = { title: [], body: [] };
  try {
    for (let i = 0; i < pg.getCount(); i++) {
      try {
        const sh = pg.getByIndex(i), type = String(sh.getShapeType());
        const r = { top: sh.getPosition().Y, bottom: sh.getPosition().Y + sh.getSize().Height };
        if (type === 'com.sun.star.presentation.TitleTextShape') out.title.push(r);
        else if (type === 'com.sun.star.presentation.OutlinerShape') out.body.push(r);
      } catch (e) {}
    }
  } catch (e) {}
  return out;
}
function bodyOverTitle(page) {
  const a = placeholderAreas(page);
  return a.title.length === 1 && a.body.some((b) => b.top < a.title[0].bottom - 100);
}
function adoptBodyMaster(page) {
  let masters = null, current = null;
  try { masters = xModel.getMasterPages(); current = page.getMasterPage(); } catch (e) { return false; }
  let pick = null;
  for (let i = 0; i < masters.getCount(); i++) {
    let m = null; try { m = masters.getByIndex(i); } catch (e) { continue; }
    if (current && unoSameDrawPage(m, current)) continue;
    const a = placeholderAreas(m);
    if (a.title.length !== 1 || a.body.length !== 1 || a.body[0].top < a.title[0].bottom - 100) continue;
    let name = ''; try { name = String(m.getName()); } catch (e) {}
    if (name === 'Title and Content') { pick = m; break; }   // PowerPoint's own name for it
    if (!pick) pick = m;
  }
  if (!pick) return false;
  try { page.setMasterPage(pick); return true; } catch (e) { return false; }
}
// 把 page 移动到 toIndex（0-based）。真机实测（r4）：无论用 .uno:MovePageDown
// 连续派发，还是改派发 .uno:MovePageLast，把一页"挪进真正的最后一页"这最后一步
// 都会卡住不动（e2e 组 22 实锤：4 页文档从 index0 出发，无论哪种方式，都停在
// index2 到不了 index3）——但反方向没有这个毛病：.uno:MovePageUp 把"当前真正
// 排在最后的那一页"往前挪一步，观察不到同款卡死。于是目标是真正最后一页时改用
// 交换法：先把 page 挪到倒数第二（这一段是常规、非边界移动，走 movePageStepwise
// 已验证可靠），再把此刻排在最后的那一页用 MovePageUp 往前挪一步——等价于把
// page 换到了最后。返回 page 实际最终落点 index（-1/-2 = 失败，同 movePageStepwise
// 的错误码）。
// New Slide from the toolbar goes through Impress's own command (.uno:InsertPage) so the insertion
// is one native undo step: Undo removes the slide and Redo brings back the same page (QA RC 0.94.0
// N5, dev-board#2146). XDrawPages.insertNewByIndex records no undo action (r11, tests/lowa-e2e/
// insert-undo.mjs), so its page could never be undone. Returns the page that now sits right after
// `afterIndex`, null when the command inserted a page somewhere else, or undefined when it inserted
// nothing (the caller then falls back to insertNewByIndex).
function insertPageNatively(pages, afterIndex) {
  const count = pages.getCount();
  const anchor = pages.getByIndex(afterIndex);
  const next = afterIndex + 1 < count ? pages.getByIndex(afterIndex + 1) : null;
  if (!ctrl || !ctrl.setCurrentPage) return undefined;
  ctrl.setCurrentPage(anchor);
  let cur = null; try { cur = ctrl.getCurrentPage(); } catch (e) {}
  if (!cur || !unoSameDrawPage(cur, anchor)) return undefined;
  dispatchUno('.uno:InsertPage');
  const now = pages.getCount();
  if (now === count) return undefined;
  if (now !== count + 1) return null;
  const added = pages.getByIndex(afterIndex + 1);
  return next && unoSameDrawPage(added, next) ? null : added;
}
function movePageTo(page, toIndex, maxSteps) {
  const loc0 = {}; const curIndex = locatePageIndex(page, loc0);
  if (curIndex === -1) return -1;
  const total = loc0.total;
  if (curIndex === toIndex) return curIndex;
  if (toIndex < 0 || toIndex >= total) return curIndex;
  ensureSlideSorterShell();
  if (toIndex !== total - 1) return movePageStepwise(page, toIndex, maxSteps);
  const nearLast = total - 2;
  if (nearLast >= 0 && curIndex !== nearLast) {
    const got = movePageStepwise(page, nearLast, maxSteps);
    if (got !== nearLast) return got; // 半路已失败，如实返回不再继续
  } else if (nearLast < 0) {
    return curIndex; // 只有 1 页，没有"最后一页"这个位移概念
  }
  let lastPageObj = null;
  try { lastPageObj = xModel.getDrawPages().getByIndex(total - 1); } catch (e) { return nearLast; }
  if (unoSameDrawPage(lastPageObj, page)) return total - 1; // 已经就是最后一页
  try {
    if (ctrl && ctrl.setCurrentPage) ctrl.setCurrentPage(lastPageObj);
    let cur = null;
    try { cur = ctrl && ctrl.getCurrentPage ? ctrl.getCurrentPage() : null; } catch (e) {}
    if (!cur || !unoSameDrawPage(cur, lastPageObj)) return nearLast;
    dispatchUno('.uno:MovePageUp');
  } catch (e) { return nearLast; }
  // The swap left the other page current: show the moved one, as every other move does (dev-board#2301:
  // after 「移至末页」 the editor showed slide N-1).
  try { if (ctrl && ctrl.setCurrentPage) ctrl.setCurrentPage(page); } catch (e) {}
  const loc1 = {}; return locatePageIndex(page, loc1);
}
// 未命名形状补一个稳定名 __awd_shape_N（页内下标），此后所有原语按名定位，
// 避免用会因增删漂移的 index。
function ensureShapeNames(page) {
  const n = page.getCount();
  // 真机实测（r4）：标题占位符形状会在页面经历其它结构性操作（加形状/加文本框
  // 等）后被引擎悄悄重建（对象换了个新的、未命名），若此时它恰好落在某个"之前
  // 已经把这个数字用掉"的下标上，单纯按当前下标拼名字会撞车——两个不同的形状
  // 拿到同一个 __awd_shape_N，按名定位（resolveShape）会取到错的那个（e2e 组 22
  // 实锤：矩形形状的名字后来指向了标题形状）。先收集页面上已占用的名字集合，
  // 分配新名字时跳过已占用的，保证同一页内任何时刻名字唯一。
  const used = new Set();
  const shapes = new Array(n), unnamed = [];
  for (let i = 0; i < n; i++) {
    let shape; try { shape = page.getByIndex(i); } catch (e) { continue; }
    shapes[i] = shape;
    let name = ''; try { name = shape.getName ? shape.getName() : ''; } catch (e) {}
    if (name) used.add(name);
    else unnamed.push(shape);
  }
  // 起名只是定位用的内部记账，不是用户编辑：.ppt 的形状天生没名字，只读一次工具栏状态就给它们
  // 起名并把文档标成 modified，宿主随即自动保存——打开一份旧演示文稿就被改写成 10 倍大（O14b 真机实测）。
  if (unnamed.length) withViewOnlyChange(function () {
    let counter = 0;
    for (const shape of unnamed) {
      let candidate;
      do { candidate = '__awd_shape_' + (counter++); } while (used.has(candidate));
      try { shape.setName(candidate); used.add(candidate); } catch (e) {}
    }
  });
  // Reuse only within this synchronous read; the next call reacquires the page
  // so edits, reordered shapes and recreated placeholders cannot leave stale refs.
  return shapes;
}
// 形状文字：大多数形状（文本框/标题/占位符）实现 drawing.Text；线条/连接符/表格
// 外壳等不实现，统一 try/catch 归零而非抛错，读取面据此判断"这个形状没有文字"。
function shapeText(shape) {
  let t = null;
  try { t = shape.getText(); return t.getString() || ''; } catch (e) { return ''; }
  finally { if (t && t !== shape) releaseUno(t); } // a kept reference keeps the shape's text cache (releaseImpressRead)
}
// 鸭子类型表格判定：真机实测（r4，e2e 组 23）——刚用
// createInstance('com.sun.star.drawing.TableShape') + page.add() 建出来的表格
// 形状，经 page.getByIndex() 重新取到的引用上 supportsService('com.sun.star.
// drawing.TableShape') 报 false，但它的 Model 属性货真价实是一张能读写行列的
// XTable（slide_add_table 内部用同一属性建表已验证）。service 名判定在这个引擎
// 构建上对新建表格不可靠，先确认 Model 属性存在，再鸭子类型检查 getRows/
// getColumns。普通形状读取不存在的 Model 会破坏 WASM 状态，catch 不能补救。
function isTableShape(shape) {
  try {
    if (!shape.getPropertySetInfo().hasPropertyByName('Model')) return false;
    const m = shape.getPropertyValue('Model');
    return !!(m && typeof m.getRows === 'function' && typeof m.getColumns === 'function');
  } catch (e) { return false; }
}
// 形状分类，仅用于 slide_get_overview/slide_get_page 的展示与 slide_replace_text
// 的表格识别；不影响文字读写路径本身（那条走 getText() 统一处理，与分类无关）。
// 正文/副标题/备注占位的真实类型名是 OutlinerShape / SubtitleShape / NotesShape；副标题连
// supportsService 都不报，只能看 getShapeType()（真引擎实测，dev-board#2150）。
const PLACEHOLDER_SHAPE_TYPES = new Set(['com.sun.star.presentation.OutlinerShape',
  'com.sun.star.presentation.SubtitleShape', 'com.sun.star.presentation.NotesShape']);
function shapeKind(shape) {
  try {
    let type = ''; try { type = String(shape.getShapeType() || ''); } catch (e) {}
    if (type === 'com.sun.star.presentation.TitleTextShape' ||
        shape.supportsService('com.sun.star.presentation.TitleTextShape')) return 'title';
    if (PLACEHOLDER_SHAPE_TYPES.has(type) ||
        shape.supportsService('com.sun.star.presentation.OutlinerShape')) return 'placeholder';
    if (shape.supportsService('com.sun.star.drawing.TableShape') || isTableShape(shape)) return 'table';
    if (shape.supportsService('com.sun.star.drawing.GraphicObjectShape')) return 'image';
    if (shape.supportsService('com.sun.star.drawing.TextShape')) return 'text';
    if (shape.supportsService('com.sun.star.drawing.RectangleShape')) return 'rectangle';
    if (shape.supportsService('com.sun.star.drawing.EllipseShape')) return 'ellipse';
    if (shape.supportsService('com.sun.star.drawing.LineShape')) return 'line';
    if (shape.supportsService('com.sun.star.drawing.GroupShape')) return 'group';
  } catch (e) {}
  return 'other';
}
// 按 shapeName（XNamed.Name）或 matchText（子串匹配文字）定位形状。返回
// {shape, index, name} 或 {error}。调用前应已 ensureShapeNames(page)。
function resolveShape(page, p) {
  const n = page.getCount();
  const wantName = p && p.shapeName != null && String(p.shapeName).trim() !== '' ? String(p.shapeName).trim() : null;
  const wantText = p && p.matchText != null && String(p.matchText).trim() !== '' ? String(p.matchText).trim() : null;
  if (wantName) {
    let match = null;
    for (let i = 0; i < n; i++) {
      let shape; try { shape = page.getByIndex(i); } catch (e) { continue; }
      let name = ''; try { name = shape.getName(); } catch (e) {}
      if (name !== wantName) continue;
      if (match) return { error: 'SLIDE_AMBIGUOUS_SHAPE', shapeName: wantName };
      match = { shape: shape, index: i, name: name };
    }
    return match || { error: '形状不存在: ' + wantName + '（该页共 ' + n + ' 个形状，可用 slide_get_page 查看）' };
  }
  if (wantText) {
    for (let i = 0; i < n; i++) {
      let shape; try { shape = page.getByIndex(i); } catch (e) { continue; }
      const text = shapeText(shape);
      if (text && text.indexOf(wantText) !== -1) {
        let name = ''; try { name = shape.getName(); } catch (e) {}
        return { shape: shape, index: i, name: name };
      }
    }
    return { error: '未找到包含文字的形状: ' + wantText };
  }
  return { error: '缺少 shapeName 或 matchText 参数' };
}
// 备注页正文形状定位。r4 真机验证发现：pptx 经 oox 过滤器导入后，备注页上的
// 占位符形状（缩略图/备注正文/页码）一律只 supportsService('presentation.Shape')
// 这个通用服务，具体子类型（NotesTextShape/SlideNumberShape 等）不会出现在
// supportsService/getSupportedServiceNames 里——原语按 NotesTextShape 判定会
// 对真实 pptx 100% 落空（swriter/scalc 的 isWriterDoc/isCalcDoc 靠 xModel 顶层
// 服务判型不受影响，这是 sd 占位符子类型独有的坑）。三级回退定位：
//  1) 具体服务判定（若未来某个 LO 版本/ODP 原生文档确实实现了它，优先信）；
//  2) 按名字（"Notes Placeholder" 是 PowerPoint/python-pptx 备注母版模板的默认
//     英文命名，与文档 UI 语言无关，比 PlaceholderText 的本地化提示文字稳）；
//  3) 兜底：排除已知非备注占位符（缩略图/页码/日期/页脚/页眉）后，取支持
//     drawing.Text 的形状里面积最大的那个（备注正文框通常占据版面主体）。
function findNotesTextShape(notesPage) {
  if (!notesPage) return null;
  const n = notesPage.getCount();
  for (let i = 0; i < n; i++) {
    let shape; try { shape = notesPage.getByIndex(i); } catch (e) { continue; }
    try { if (shape.supportsService('com.sun.star.presentation.NotesTextShape')) return shape; } catch (e) {}
  }
  const NON_NOTES_NAME = /slide image|slide number|date placeholder|footer placeholder|header placeholder/i;
  for (let i = 0; i < n; i++) {
    let shape; try { shape = notesPage.getByIndex(i); } catch (e) { continue; }
    let name = ''; try { name = shape.getName ? shape.getName() : ''; } catch (e) {}
    if (/notes/i.test(name) && !NON_NOTES_NAME.test(name)) return shape;
  }
  let best = null, bestArea = -1;
  for (let i = 0; i < n; i++) {
    let shape; try { shape = notesPage.getByIndex(i); } catch (e) { continue; }
    let name = ''; try { name = shape.getName ? shape.getName() : ''; } catch (e) {}
    if (NON_NOTES_NAME.test(name)) continue;
    let hasText = false; try { hasText = shape.supportsService('com.sun.star.drawing.Text'); } catch (e) {}
    if (!hasText) continue;
    let size = null; try { size = shape.getSize(); } catch (e) {}
    const area = size ? Number(size.Width) * Number(size.Height) : 0;
    if (area > bestArea) { bestArea = area; best = shape; }
  }
  return best;
}
// 备注页文字：找到备注正文形状后读回其文字（找不到则视为无备注，不是错误）。
function notesPageText(notesPage) {
  const shape = findNotesTextShape(notesPage);
  return shape ? shapeText(shape) : '';
}
// 版式名最佳努力映射（AutoLayout 是 short 常量，未在本次调研中逐值核对 idl，
// 仅覆盖几个常被引用的值；命中不了就回退成 null，前端/模型仍能用数字 layout
// 字段）。r4 真机验证时如与实际枚举不符，直接改这张表，不影响原语契约。
const AUTO_LAYOUT_NAMES = { 0: '标题页', 1: '标题+内容', 19: '仅标题', 20: '空白' };
function layoutNameOf(layout) {
  if (layout == null) return null;
  const n = Number(layout);
  return Object.prototype.hasOwnProperty.call(AUTO_LAYOUT_NAMES, n) ? AUTO_LAYOUT_NAMES[n] : null;
}

// ---- Impress Phase 3（格式与表格）helpers -----------------------------------
// 设计依据：docs/superpowers/specs/2026-08-07-impress-bridge-design.md §4.2（原语 16-20）。
// 形状文字格式读回：取首字符的字符属性作为整个形状的代表值（同 get_formatting
// 读光标处格式的口径，不逐字符扫描）——slide_get_page 的 format 字段用它填充，
// 供 slide_format_text 的调用方核实真实生效值，而不是只信 setter 自己的回声。
// 无文字的形状返回 null。
function shapeCharFormat(shape) {
  let xText; try { xText = shape.getText(); } catch (e) { return null; }
  let full = ''; try { full = xText.getString() || ''; } catch (e) {}
  let cur = null;
  if (full) {
    try { cur = xText.createTextCursor(); cur.gotoStart(false); cur.goRight(1, true); }
    catch (e) { cur = null; }
  }
  const src = cur || shape;
  // a kept reference keeps the shape's text cache (releaseImpressRead)
  const done = function (r) { releaseUno(cur); if (xText !== shape) releaseUno(xText); return r; };
  if (!src || typeof src.getPropertyValue !== 'function') return done(null);
  const out = {};
  try { out.fontName = src.getPropertyValue('CharFontName'); } catch (e) {}
  try { out.fontNameAsian = src.getPropertyValue('CharFontNameAsian'); } catch (e) {}
  try { out.fontSize = src.getPropertyValue('CharHeight'); } catch (e) {}
  try {
    const wa = Number(src.getPropertyValue('CharWeightAsian')) || 0;
    const ww = Number(src.getPropertyValue('CharWeight')) || 0;
    out.bold = wa > 100 || ww > 100;
  } catch (e) {
    try { out.bold = src.getPropertyValue('CharWeight') > 100; } catch (e2) {}
  }
  try { out.italic = !enumEq(src.getPropertyValue('CharPosture'), css.awt.FontSlant.NONE); } catch (e) {}
  try { out.underline = !enumEq(src.getPropertyValue('CharUnderline'), css.awt.FontUnderline.NONE); } catch (e) {}
  try { out.strikethrough = !enumEq(src.getPropertyValue('CharStrikeout'), css.awt.FontStrikeout.NONE); } catch (e) {}
  try { const c = src.getPropertyValue('CharColor'); out.color = c === -1 ? 'auto' : '#' + ('000000' + (c >>> 0).toString(16)).slice(-6); } catch (e) {}
  try {
    const a = src.getPropertyValue('ParaAdjust');
    const A = css.style.ParagraphAdjust;
    out.alignment = enumEq(a, A.CENTER) ? 'center' : enumEq(a, A.RIGHT) ? 'right'
      : (enumEq(a, A.BLOCK) || enumEq(a, A.STRETCH)) ? 'justify' : 'left';
  } catch (e) {}
  return done(out);
}

// Pane configuration is view-only and belongs to one loaded document.
let slideShowViewState = null;
function restoreSlideShowView() {
  const saved = slideShowViewState;
  slideShowViewState = null;
  if (!saved || saved.documentSeq !== docSeq) return;
  saved.controller.restoreConfiguration(saved.configuration);
  saved.controller.update();
  Module.resumeMainLoop();
}

function slideError(code, details) {
  return Object.assign({ success: false, error: code, message: code, errorCode: code }, details || {});
}

// Replace only the selected characters; whole-frame setString destroys mixed formatting.
function slideReplaceTextRange(text, search, replacement, all) {
  if (search === replacement) return 0;
  const full = String(text.getString() || '');
  const offsets = [];
  for (let at = full.indexOf(search); at !== -1; at = full.indexOf(search, at + search.length)) {
    offsets.push(at);
    if (!all) break;
  }
  for (let i = offsets.length - 1; i >= 0; i--) {
    const cur = text.createTextCursor();
    cur.gotoStart(false);
    if (offsets[i] && !cur.goRight(offsets[i], false)) throw new Error('Cannot locate replacement start');
    if (!cur.goRight(search.length, true) || cur.getString() !== search) throw new Error('Replacement text changed');
    cur.setString(replacement);
    // Title placeholders keep the pre-edit portion length until the text is read again:
    // exporting right after the write truncated 「案件概况」→「案件基本情况」 to 「案件基本」.
    // Reading the frame back re-syncs it (office-tier1, 2026-11-12).
    text.getString();
    // Impress text UNO writes do not set the model dirty or emit modify events.
    // Mark each completed edit so a later failed replacement still gets saved.
    xModel.setModified(true);
  }
  return offsets.length;
}

// Probe optional UNO properties before reading: unsupported access can poison WASM.
function slideProperty(source, name) {
  if (!source || !source.getPropertySetInfo) return null;
  try {
    if (!source.getPropertySetInfo().hasPropertyByName(name)) return null;
    return source.getPropertyValue(name);
  } catch (e) { return null; }
}
function slideEnumName(value, family, names) {
  for (const name of names) {
    if (family && family[name] != null && enumEq(value, family[name])) return name.toLowerCase();
  }
  return 'unknown';
}
function slidePaintFormat(source) {
  const out = {};
  for (const prop of ['FillStyle', 'FillColor', 'FillTransparence', 'LineStyle', 'LineColor', 'LineWidth']) {
    const value = slideProperty(source, prop);
    if (value == null) continue;
    if (prop === 'FillStyle' || prop === 'LineStyle') {
      const family = css.drawing && css.drawing[prop];
      out[prop] = slideEnumName(value, family, prop === 'FillStyle'
        ? ['NONE', 'SOLID', 'GRADIENT', 'HATCH', 'BITMAP'] : ['NONE', 'SOLID', 'DASH']);
      continue;
    }
    out[prop] = /Color$/.test(prop) ? '#' + ('000000' + (Number(value) >>> 0).toString(16)).slice(-6)
      : prop === 'LineWidth' ? hmmToPt(value) : (typeof value === 'object' && typeof value.value === 'number' ? value.value : value);
  }
  return out;
}
function slideBackground(page) {
  const own = slideProperty(page, 'Background');
  if (own) return { source: 'page', format: slidePaintFormat(own) };
  let master = null; try { master = page.getMasterPage(); } catch (e) {}
  const inherited = slideProperty(master, 'Background');
  return { source: inherited ? 'master' : 'unavailable', format: inherited ? slidePaintFormat(inherited) : null };
}
function slideTextStyle(source) {
  const out = {};
  const props = { fontName: 'CharFontName', fontNameAsian: 'CharFontNameAsian', fontSize: 'CharHeight',
    fontSizeAsian: 'CharHeightAsian', weight: 'CharWeight', weightAsian: 'CharWeightAsian',
    italic: 'CharPosture', underline: 'CharUnderline', color: 'CharColor', alignment: 'ParaAdjust',
    spaceBeforePt: 'ParaTopMargin', spaceAfterPt: 'ParaBottomMargin',
    leftIndentPt: 'ParaLeftMargin', rightIndentPt: 'ParaRightMargin', firstLineIndentPt: 'ParaFirstLineIndent' };
  for (const [key, prop] of Object.entries(props)) {
    const value = slideProperty(source, prop);
    if (value == null) continue;
    if (key === 'italic') {
      const slant = slideEnumName(value, css.awt && css.awt.FontSlant,
        ['NONE', 'OBLIQUE', 'ITALIC', 'DONTKNOW', 'REVERSE_OBLIQUE', 'REVERSE_ITALIC']);
      out.fontSlant = slant;
      out.italic = slant === 'unknown' || slant === 'dontknow' ? null : slant !== 'none';
      continue;
    }
    if (key === 'alignment') {
      out.alignment = slideEnumName(value, css.style && css.style.ParagraphAdjust, ['LEFT', 'RIGHT', 'BLOCK', 'CENTER', 'STRETCH']);
      continue;
    }
    out[key] = key.endsWith('Pt') ? hmmToPt(value)
      : key === 'color' ? (Number(value) === -1 ? 'auto' : '#' + ('000000' + (Number(value) >>> 0).toString(16)).slice(-6))
      : typeof value === 'object' ? (typeof value.value === 'number' ? value.value : String(value)) : value;
  }
  const spacing = slideProperty(source, 'ParaLineSpacing');
  if (spacing != null) out.lineSpacing = { mode: Number(spacing.Mode), height: Number(spacing.Height) };
  return out;
}
function slideTextDetails(shape) {
  const paragraphs = [];
  let chars = 0, runs = 0;
  try {
    const en = shape.getText().createEnumeration();
    while (en.hasMoreElements()) {
      if (paragraphs.length >= 50 || runs >= 200 || chars >= 12000) return { paragraphs: paragraphs, truncated: true, available: true };
      const para = en.nextElement();
      const text = String(para.getString() || '');
      const item = { text: text.slice(0, 12000 - chars), formatScope: 'paragraph-defaults', format: slideTextStyle(para), runs: [] };
      let level = -1; try { const n = Number(para.getPropertyValue('NumberingLevel')); if (Number.isFinite(n)) level = n; } catch (e) {}
      let isNum = true; try { isNum = para.getPropertyValue('NumberingIsNumber') !== false; } catch (e) {}
      item.level = Math.max(0, level); item.bullet = level >= 0 && isNum;
      paragraphs.push(item);
      chars += text.length;
      if (chars > 12000) return { paragraphs: paragraphs, truncated: true, available: true };
      const pen = para.createEnumeration();
      while (pen.hasMoreElements()) {
        if (runs >= 200) return { paragraphs: paragraphs, truncated: true, available: true };
        const run = pen.nextElement();
        item.runs.push({ text: String(run.getString() || ''), formatScope: 'text-run', format: slideTextStyle(run) });
        runs++;
      }
    }
    return { paragraphs: paragraphs, truncated: false, available: true };
  } catch (e) { return { paragraphs: paragraphs, truncated: true, available: false }; }
}

// Slide text: models write list points as "• x" / "- x" lines (patrol 1202-2110).
// Typed glyphs end up in the text with real bullets off (a:buNone, no hanging
// indent). One contract for every slide text writer (dev-board#2151): a line
// that starts with a marker is a real list paragraph, each 2 spaces or 1 tab
// before the marker is one sub-level; a line without a marker is plain text.
const SLIDE_BULLET_RE = /^[ \t]*[•·●▪◦‣\-*–][ \t ]+/;
function slideLines(text) {
  return String(text).split('\n').map(l => {
    if (!SLIDE_BULLET_RE.test(l)) return { text: l, bullet: false, level: 0 };
    const indent = l.match(/^[ \t]*/)[0].replace(/\t/g, '  ').length;
    return { text: l.replace(SLIDE_BULLET_RE, ''), bullet: true, level: Math.min(8, Math.floor(indent / 2)) };
  });
}
// Read back what the engine really holds, so the tool result (and the model's summary) states real levels.
function slideParagraphs(shape) {
  const out = [];
  try {
    const en = shape.getText().createEnumeration();
    while (en.hasMoreElements() && out.length < 50) {
      const para = en.nextElement();
      const text = String(para.getString() || '');
      if (!text.trim()) continue;
      let level = -1, bullet = false;
      // A plain paragraph reopened from .pptx (buNone) reports no level at all.
      try { const n = Number(para.getPropertyValue('NumberingLevel')); if (Number.isFinite(n)) level = n; } catch (e) {}
      try { bullet = level >= 0 && para.getPropertyValue('NumberingIsNumber') !== false; } catch (e) {}
      out.push({ text: text.slice(0, 40), level: Math.max(0, level), bullet: bullet });
    }
  } catch (e) {}
  return out;
}
// Plain text box: list paragraphs get their own numbering rule (• level 0, – deeper) and an 18pt hanging indent per level.
function setSlideText(shape, text) {
  const lines = slideLines(text);
  if (!lines.some(l => l.bullet)) { shape.getText().setString(text); return 0; }
  shape.getText().setString(lines.map(l => l.text).join('\n'));
  let count = 0, i = 0;
  const NT = css.style.NumberingType || {};
  const CHAR_SPECIAL = NT.CHAR_SPECIAL != null ? NT.CHAR_SPECIAL : 6;
  const long = n => new zetajs.Any(zetajs.type.long, n);
  const en = shape.getText().createEnumeration();
  while (en.hasMoreElements() && i < lines.length) {
    const para = en.nextElement();
    const line = lines[i++];
    if (!line.bullet || !String(para.getString()).trim()) continue;
    const margin = ptToMm100(18 * (line.level + 1));
    const rules = para.getPropertyValue('NumberingRules');
    // Impress (EditEngine) rejects a plain JS array here; it needs a typed
    // sequence<PropertyValue> Any, unlike Writer's makeNumberingRules path.
    rules.replaceByIndex(line.level, new zetajs.Any(zetajs.type.sequence(zetajs.type.struct(css.beans.PropertyValue)), [
      mkProp('NumberingType', shortAny(CHAR_SPECIAL)), mkProp('BulletChar', line.level ? '–' : '•'), mkProp('BulletRelSize', shortAny(100)),
      mkProp('LeftMargin', long(margin)), mkProp('FirstLineOffset', long(-ptToMm100(18)))]));
    para.setPropertyValue('NumberingRules', rules);
    // A text box paragraph has outline depth -1, which never shows a bullet.
    para.setPropertyValue('NumberingLevel', shortAny(line.level));
    para.setPropertyValue('NumberingIsNumber', true);
    para.setPropertyValue('ParaLeftMargin', margin);
    para.setPropertyValue('ParaFirstLineIndent', -ptToMm100(18));
    count++;
  }
  return count;
}
// 新页的版式标题跟本文档已有内容页的标题一致（dev-board#2151）。引擎导入 pptx 时按「用到的版式」建母版，
// 标题样式不带字号：新页标题一律 18pt；只用过「标题页」版式的文档（新建演示即是）标题框还落在页面中部、压住正文。
// 字号字重取最近一张「标题+正文」页的标题；没有就用 44pt（pptx 母版 titleStyle 的常见值，引擎导入时丢了），字重不动。
// 标题框压住正文时挪到正文上方。
function matchDeckTitle(page, pageIndex, title, pw, ph) {
  const typeOf = sh => { try { return String(sh.getShapeType() || ''); } catch (e) { return ''; } };
  const find = (pg, type) => { for (let i = 0; i < pg.getCount(); i++) { const sh = pg.getByIndex(i); if (typeOf(sh) === type) return sh; } return null; };
  const T = 'com.sun.star.presentation.TitleTextShape', O = 'com.sun.star.presentation.OutlinerShape';
  let height = 44, weight = null;
  try {
    const pages = xModel.getDrawPages();
    for (let i = pages.getCount() - 1; i >= 0; i--) {
      const pg = pages.getByIndex(i);
      if (i === pageIndex) continue; // UNO 代理不是同一个 JS 对象，=== 比不出同一页
      const ref = find(pg, T);
      if (!ref || !find(pg, O) || !shapeText(ref).trim()) continue;
      const cur = ref.getText().createTextCursor();
      cur.gotoStart(false); cur.gotoEnd(false);
      height = Number(cur.getPropertyValue('CharHeight')) || height;
      weight = Number(cur.getPropertyValue('CharWeight')) || null;
      break;
    }
  } catch (e) {}
  try {
    const cur = title.getText().createTextCursor();
    cur.gotoStart(false); cur.gotoEnd(true);
    setCharProp(cur, 'CharHeight', height);
    if (weight != null) setCharProp(cur, 'CharWeight', weight);
  } catch (e) {}
  try {
    const body = find(page, O);
    if (!body) return;
    const tp = title.getPosition(), ts = title.getSize(), bp = body.getPosition();
    if (tp.Y + ts.Height <= bp.Y) return;
    const top = Math.round(ph * 0.05), gap = Math.round(ph * 0.02);
    const bs = body.getSize();
    title.setPosition(new css.awt.Point({ X: bp.X, Y: top }));
    title.setSize(new css.awt.Size({ Width: bs.Width, Height: Math.max(Math.round(ph * 0.08), bp.Y - top - gap) }));
  } catch (e) {}
}
// 版式正文占位（presentation.OutlinerShape）写文字：项目符号与字体交给主题的大纲样式，只设大纲层级
// （dev-board#2151）。「- 」行是要点，前面每 2 个空格或 1 个 Tab 进一级；不带符号的行是普通文字（关掉版式符号）。
function setOutlineText(shape, text) {
  const items = slideLines(text).filter(l => l.text.trim()).map(l => ({ ...l, text: l.text.trim() }));
  shape.getText().setString(items.map(i => i.text).join('\n'));
  const en = shape.getText().createEnumeration();
  let i = 0;
  while (en.hasMoreElements() && i < items.length) {
    const para = en.nextElement();
    try { para.setPropertyValue('NumberingLevel', shortAny(items[i].level)); } catch (e) {}
    // Set both ways: setString keeps the first paragraph's old bullet state.
    try { para.setPropertyValue('NumberingIsNumber', items[i].bullet); } catch (e) {}
    i++;
  }
  return items.length;
}
// Calc 当前活动工作表、单元格与选区解析（供 get_ui_state / format_selection / set_paragraph_format / ui_command 共用）
function cellFormat(ps) {
  if (!ps) return {};
  const f = sheetRawFormat(ps);
  try { f.underline = !enumEq(ps.getPropertyValue('CharUnderline'), css.awt.FontUnderline.NONE); } catch (e) {}
  try { f.strikeout = !enumEq(ps.getPropertyValue('CharStrikeout'), css.awt.FontStrikeout.NONE); } catch (e) {}
  return f;
}
function activeCalcSelection() {
  let sheet = null, sheets = null, sheetCount = 1;
  const sheetNames = [];
  try {
    sheets = xModel.getSheets();
    sheetCount = sheets.getCount();
    const cap = Math.min(sheetCount, 50);
    try {
      sheetNames.push(...Array.from(sheets.getElementNames()).slice(0, cap).map(name => String(name || '')));
    } catch (e) {
      for (let i = 0; i < cap; i++) {
        try { sheetNames.push(String(sheets.getByIndex(i).getName() || '')); } catch (e) {}
      }
    }
  } catch (e) {}
  try { sheet = ctrl.getActiveSheet(); } catch (e) {}
  if (!sheet && sheets && sheetCount > 0) {
    try { sheet = sheets.getByIndex(0); } catch (e) {}
  }
  let sheetName = '';
  try { if (sheet) sheetName = String(sheet.getName() || ''); } catch (e) {}
  let col = 0, row = 0, endCol = 0, endRow = 0, selRange = null;
  let sheetIdx = sheetName && sheetNames.indexOf(sheetName) >= 0 ? sheetNames.indexOf(sheetName) : 0;
  try {
    const sel = ctrl.getSelection ? ctrl.getSelection() : null;
    if (sel && typeof sel.getRangeAddress === 'function') {
      const a = sel.getRangeAddress();
      col = a.StartColumn; row = a.StartRow; endCol = a.EndColumn; endRow = a.EndRow;
      if (a.Sheet != null) sheetIdx = a.Sheet;
      selRange = sel;
    } else if (sel && typeof sel.getCellAddress === 'function') {
      const a = sel.getCellAddress();
      col = endCol = a.Column; row = endRow = a.Row;
      if (a.Sheet != null) sheetIdx = a.Sheet;
      selRange = sel;
    } else if (sel && typeof sel.getByIndex === 'function' && sel.getCount && sel.getCount() > 0) {
      const first = sel.getByIndex(0);
      if (first && typeof first.getRangeAddress === 'function') {
        const a = first.getRangeAddress();
        col = a.StartColumn; row = a.StartRow; endCol = a.EndColumn; endRow = a.EndRow;
        if (a.Sheet != null) sheetIdx = a.Sheet;
        selRange = first;
      }
    }
  } catch (e) {}
  if (!(col >= 0)) col = 0;
  if (!(row >= 0)) row = 0;
  if (!(endCol >= col)) endCol = col;
  if (!(endRow >= row)) endRow = row;
  const address = colLetterOf(col) + (row + 1);
  const range = sheetRangeName({ StartColumn: col, StartRow: row, EndColumn: endCol, EndRow: endRow });
  let cell = null;
  try { if (sheet) cell = sheet.getCellByPosition(col, row); } catch (e) {}
  if (!selRange && sheet) {
    try { selRange = sheet.getCellRangeByName(range); } catch (e) {}
  }
  const rowCount = endRow - row + 1;
  const colCount = endCol - col + 1;
  let merged = false, hasFrozenPanes = false, autoFilter = false, isProtected = false;
  let rowHeightPt = null, colWidthPt = null;
  try {
    if (selRange && typeof selRange.getIsMerged === 'function') merged = !!selRange.getIsMerged();
    else if (cell && typeof cell.getIsMerged === 'function') merged = !!cell.getIsMerged();
  } catch (e) {}
  try {
    if (ctrl && typeof ctrl.hasFrozenPanes === 'function') hasFrozenPanes = !!ctrl.hasFrozenPanes();
  } catch (e) {}
  try {
    const dbs = xModel && typeof xModel.getPropertyValue === 'function' ? xModel.getPropertyValue('DatabaseRanges') : null;
    const afName = '__awd_af_' + sheetIdx;
    if (dbs && typeof dbs.hasByName === 'function' && dbs.hasByName(afName)) {
      const dbRange = dbs.getByName(afName);
      autoFilter = !!(dbRange && dbRange.getPropertyValue && dbRange.getPropertyValue('AutoFilter'));
    }
  } catch (e) {}
  try {
    if (sheet && typeof sheet.isProtected === 'function') isProtected = !!sheet.isProtected();
  } catch (e) {}
  try {
    if (sheet && typeof sheet.getRows === 'function') {
      const rObj = sheet.getRows().getByIndex(row);
      const h = Number(rObj.getPropertyValue('Height'));
      if (h > 0) rowHeightPt = hmmToPt(h);
    }
  } catch (e) {}
  try {
    if (sheet && typeof sheet.getColumns === 'function') {
      const cObj = sheet.getColumns().getByIndex(col);
      const w = Number(cObj.getPropertyValue('Width'));
      if (w > 0) colWidthPt = hmmToPt(w);
    }
  } catch (e) {}
  return {
    sheet: sheet,
    sheetName: sheetName,
    sheetIndex: sheetIdx,
    sheetIdx: sheetIdx,
    sheetCount: sheetCount,
    sheetNames: sheetNames,
    cell: cell,
    selRange: selRange,
    col: col,
    row: row,
    endCol: endCol,
    endRow: endRow,
    rowCount: rowCount,
    colCount: colCount,
    address: address,
    cellName: address,
    range: range,
    rangeName: range,
    merged: merged,
    hasFrozenPanes: hasFrozenPanes,
    autoFilter: autoFilter,
    protected: isProtected,
    rowHeightPt: rowHeightPt,
    colWidthPt: colWidthPt,
  };
}
function activeCalcRangeName() {
  try { return activeCalcSelection().range || 'A1'; } catch (e) { return 'A1'; }
}

// Clipboard must use the complete real range, never the toolbar's A1 fallback.
function calcClipboardSelection() {
  let range = ctrl.getSelection();
  if (range && typeof range.getByIndex === 'function' && typeof range.getRangeAddress !== 'function') {
    if (range.getCount() !== 1) throw new Error('请先选择一个连续区域，再复制或粘贴');
    range = range.getByIndex(0);
  }
  if (!range || typeof range.getRangeAddress !== 'function') throw new Error('请先选择单元格区域，再复制或粘贴');
  const address = range.getRangeAddress();
  return { range: range, address: address, sheet: xModel.getSheets().getByIndex(address.Sheet) };
}

// Impress 当前幻灯片、选中形状与形状列表解析（供 get_ui_state / format_selection / set_paragraph_format / ui_command 共用）
function slidePages() {
  try { return xModel.getDrawPages(); } catch (e) { return null; }
}
// Interaction reads must not enumerate or name every object on the slide.
// Indices are deliberately unknown: resolving them would require that scan.
function activeImpressSelection() {
  const page = ctrl.getCurrentPage();
  const pages = xModel.getDrawPages();
  const slideNumber = Number(page.getPropertyValue('Number'));
  let shape = null, textRange = null;
  const selection = ctrl.getSelection();
  if (selection && typeof selection.getString === 'function' && typeof selection.getShapeType !== 'function') {
    textRange = selection;
  } else {
    const candidate = selection && typeof selection.getByIndex === 'function'
      ? (selection.getCount() > 0 ? selection.getByIndex(0) : null) : selection;
    if (candidate && typeof candidate.getPosition === 'function' && typeof candidate.getSize === 'function'
      && !unoSameDrawPage(candidate, page)) shape = candidate;
  }
  let name = '';
  try { if (shape && shape.getName) name = String(shape.getName() || ''); } catch (e) {}
  const out = { slideNumber: slideNumber, currentSlideIndex: slideNumber - 1, slideCount: pages.getCount(),
    shapeCount: page.getCount(), selectedShape: shape, selectedShapeIndex: -1, selectedShapeName: name, textRange: textRange };
  // a kept reference keeps the edited shape's UNO text cache alive (see releaseImpressRead)
  if (selection !== textRange && selection !== shape) releaseUno(selection);
  releaseUno(page, pages);
  return out;
}
// editing: text is being edited in the selected shape; its text is not read (see impressEditCharFormat).
function activeImpressContext(wantShapeName, editing) {
  let page = null, pageShapes = null;
  try { if (ctrl && ctrl.getCurrentPage) page = ctrl.getCurrentPage(); } catch (e) {}
  let pages = null, slideCount = 0;
  try { pages = xModel.getDrawPages(); slideCount = pages.getCount(); } catch (e) {}
  if (!page && pages && slideCount > 0) {
    try { page = pages.getByIndex(0); } catch (e) {}
  }
  let slideNumber = 1;
  if (page) {
    let n = NaN;
    try { n = Number(page.getPropertyValue('Number')); } catch (e) {}
    if (!(n >= 1)) {
      const idx = locatePageIndex(page, {});
      if (idx >= 0) n = idx + 1;
    }
    if (n >= 1) slideNumber = n;
    try { pageShapes = ensureShapeNames(page); } catch (e) {}
  }
  const currentSlideIndex = Math.max(0, slideNumber - 1);
  let slideWidthMm = 280, slideHeightMm = 157.5, widthPt = 793.7, heightPt = 446.5;
  let layout = null, layoutName = null, masterName = '', notesText = '';
  const masterPages = [];
  if (page) {
    try {
      const wHmm = Number(page.getPropertyValue('Width'));
      const hHmm = Number(page.getPropertyValue('Height'));
      if (wHmm > 0) { slideWidthMm = Math.round(wHmm / 10) / 10; widthPt = hmmToPt(wHmm); }
      if (hHmm > 0) { slideHeightMm = Math.round(hHmm / 10) / 10; heightPt = hmmToPt(hHmm); }
    } catch (e) {}
    try { layout = Number(page.getPropertyValue('Layout')); layoutName = layoutNameOf(layout); } catch (e) {}
    try { masterName = String(page.getMasterPage().getName() || ''); } catch (e) {}
    try { notesText = notesPageText(page.getNotesPage()); } catch (e) {}
  }
  try {
    const masters = xModel.getMasterPages();
    const mCount = masters ? masters.getCount() : 0;
    for (let i = 0; i < Math.min(mCount, 30); i++) {
      try {
        const mn = String(masters.getByIndex(i).getName() || '');
        if (mn) masterPages.push(mn);
      } catch (e) {}
    }
  } catch (e) {}
  let selectedRawShape = null;
  try {
    const sel = ctrl && ctrl.getSelection ? ctrl.getSelection() : null;
    let cand = null;
    if (sel && typeof sel.getByIndex === 'function' && sel.getCount && sel.getCount() > 0) {
      cand = sel.getByIndex(0);
    } else if (sel && (typeof sel.getPosition === 'function' || typeof sel.getSize === 'function')) {
      cand = sel;
    }
    if (cand && (!page || !unoSameDrawPage(cand, page)) && (typeof cand.getPosition === 'function' || typeof cand.getSize === 'function')) {
      selectedRawShape = cand;
    }
    if (editing && sel && sel !== selectedRawShape) releaseUno(sel); // see releaseImpressRead
  } catch (e) {}
  const shapes = [];
  let fallbackShape = null, fallbackIndex = -1, selectedShapeIndex = -1, selectedShapeName = '';
  let rawSelectedName = '';
  try { if (selectedRawShape && selectedRawShape.getName) rawSelectedName = String(selectedRawShape.getName() || ''); } catch (e) {}
  if (page) {
    let cnt = 0;
    try { cnt = pageShapes ? pageShapes.length : page.getCount(); } catch (e) {}
    for (let i = 0; i < cnt; i++) {
      let s; try { s = pageShapes ? pageShapes[i] : page.getByIndex(i); } catch (e) { continue; }
      if (!s) continue;
      let nm = ''; try { nm = s.getName ? String(s.getName() || '') : ''; } catch (e) {}
      const kind = shapeKind(s);
      // while text is being edited no shape's text is read here: the selection may be a text range that names no shape
      const txt = editing ? '' : shapeText(s);
      let pos = null, size = null;
      try { pos = s.getPosition(); } catch (e) {}
      try { size = s.getSize(); } catch (e) {}
      shapes.push({
        index: i + 1,
        shapeIndex: i,
        name: nm,
        shapeName: nm,
        kind: kind,
        type: kind,
        text: txt.slice(0, 40),
        isTable: kind === 'table',
        left: pos ? hmmToPt(pos.X) : 0,
        top: pos ? hmmToPt(pos.Y) : 0,
        width: size ? hmmToPt(size.Width) : 0,
        height: size ? hmmToPt(size.Height) : 0,
      });
      if (selectedRawShape && (s === selectedRawShape || (rawSelectedName && nm === rawSelectedName))) {
        selectedShapeIndex = i;
        selectedShapeName = nm;
      }
      if (!fallbackShape && (kind === 'title' || kind === 'placeholder' || kind === 'text' || txt.length > 0)) {
        fallbackShape = s;
        fallbackIndex = i;
      }
    }
    if (!fallbackShape && cnt > 0) {
      try { fallbackShape = pageShapes ? pageShapes[0] : page.getByIndex(0); if (fallbackShape) fallbackIndex = 0; } catch (e) {}
    }
  }
  let targetShape = selectedRawShape || fallbackShape;
  if (!selectedRawShape && fallbackShape) {
    selectedShapeIndex = fallbackIndex;
    try { selectedShapeName = fallbackShape.getName ? String(fallbackShape.getName() || '') : ''; } catch (e) {}
  }
  if (page && wantShapeName != null && String(wantShapeName).trim() !== '') {
    const rs = resolveShape(page, { shapeName: String(wantShapeName).trim() });
    if (rs && rs.shape) {
      targetShape = rs.shape;
      selectedShapeIndex = rs.index;
      selectedShapeName = rs.name;
    }
  }
  // the toolbar's read while text is being edited keeps only what it returns (see releaseImpressRead)
  if (editing && pageShapes) for (const sh of pageShapes) if (sh !== selectedRawShape && sh !== fallbackShape && sh !== targetShape) releaseUno(sh);
  return {
    page: page,
    slideNumber: slideNumber,
    currentSlideIndex: currentSlideIndex,
    slideCount: slideCount,
    slideWidthMm: slideWidthMm,
    slideHeightMm: slideHeightMm,
    widthPt: widthPt,
    heightPt: heightPt,
    layout: layout,
    layoutName: layoutName,
    masterName: masterName,
    masterPages: masterPages,
    notesText: notesText,
    shapeCount: shapes.length,
    selectedRawShape: selectedRawShape,
    fallbackShape: fallbackShape,
    targetShape: targetShape,
    selectedShape: targetShape,
    selectedShapeIndex: selectedShapeIndex,
    selectedShapeName: selectedShapeName,
    shapes: shapes,
  };
}
// noText: the shape's text is being edited; its text is left out (see impressEditCharFormat).
function impressShapeDetail(shape, index0, noText) {
  if (!shape) return null;
  let name = ''; try { name = shape.getName ? String(shape.getName() || '') : ''; } catch (e) {}
  const kind = shapeKind(shape);
  let pos = null, size = null;
  try { pos = shape.getPosition(); } catch (e) {}
  try { size = shape.getSize(); } catch (e) {}
  const idx0 = typeof index0 === 'number' && index0 >= 0 ? index0 : 0;
  const detail = {
    index: idx0 + 1,
    shapeIndex: idx0,
    name: name,
    shapeName: name,
    kind: kind,
    type: kind,
    left: pos ? hmmToPt(pos.X) : 0,
    top: pos ? hmmToPt(pos.Y) : 0,
    width: size ? hmmToPt(size.Width) : 0,
    height: size ? hmmToPt(size.Height) : 0,
    isTable: kind === 'table',
    text: noText ? '' : shapeText(shape),
  };
  if (detail.isTable) {
    try {
      const table = shape.getPropertyValue('Model');
      detail.rows = table.getRows().getCount();
      detail.cols = table.getColumns().getCount();
    } catch (e) {}
  }
  try {
    const fs = shape.getPropertyValue('FillStyle');
    const fsVal = unoEnumVal(fs);
    detail.fillStyle = (fsVal === 0 || String(fs) === 'NONE') ? 'none' : 'solid';
    const fc = shape.getPropertyValue('FillColor');
    detail.fillColor = (detail.fillStyle === 'none' || fc == null || Number(fc) === -1) ? 'none' : sheetHex(fc);
  } catch (e) { detail.fillStyle = 'none'; detail.fillColor = 'none'; }
  try {
    const ls = shape.getPropertyValue('LineStyle');
    const lsVal = unoEnumVal(ls);
    detail.lineStyle = (lsVal === 0 || String(ls) === 'NONE') ? 'none' : 'solid';
    const lc = shape.getPropertyValue('LineColor');
    detail.lineColor = (detail.lineStyle === 'none' || lc == null || Number(lc) === -1) ? 'none' : sheetHex(lc);
  } catch (e) { detail.lineStyle = 'none'; detail.lineColor = 'none'; }
  try { detail.lineWidthPt = hmmToPt(shape.getPropertyValue('LineWidth')); } catch (e) { detail.lineWidthPt = 0; }
  try { detail.fillTransparency = Number(shape.getPropertyValue('FillTransparence')) || 0; } catch (e) { detail.fillTransparency = 0; }
  return detail;
}
// 定位一张 Impress 表格形状：shapeName 显式指定；缺省要求该页恰好一张表格形状
// （Impress 没有"光标所在表"的等价概念，不能像 resolveWriterTable 那样回退）。
// 返回 {table, shapeName} 或 {error}。调用前应已 resolvePage(p) 拿到 page。
function resolveSlideTable(page, p) {
  ensureShapeNames(page);
  const wantName = p && p.shapeName != null && String(p.shapeName).trim() !== '' ? String(p.shapeName).trim() : null;
  if (wantName) {
    const rs = resolveShape(page, { shapeName: wantName });
    if (rs.error) return { error: rs.error };
    if (shapeKind(rs.shape) !== 'table') return { error: '形状不是表格: ' + rs.name + '（用 slide_get_page 确认哪个形状是表格）' };
    let table; try { table = rs.shape.getPropertyValue('Model'); } catch (e) { return { error: '读取表格模型失败: ' + errStr(e) }; }
    if (!table) return { error: '表格模型不可用（引擎未返回 Model）' };
    return { table: table, shapeName: rs.name };
  }
  const n = page.getCount();
  let found = null, foundName = '', count = 0;
  for (let i = 0; i < n; i++) {
    let shape; try { shape = page.getByIndex(i); } catch (e) { continue; }
    if (shapeKind(shape) === 'table') {
      count++;
      if (!found) { found = shape; try { foundName = shape.getName(); } catch (e) {} }
    }
  }
  if (count === 0) return { error: '该页没有表格形状（用 slide_add_table 先建一张，或传 shapeName 指定其它页的表格）' };
  if (count > 1) return { error: '该页有 ' + count + ' 张表格，请传 shapeName 指定操作哪一张' };
  let table; try { table = found.getPropertyValue('Model'); } catch (e) { return { error: '读取表格模型失败: ' + errStr(e) }; }
  if (!table) return { error: '表格模型不可用（引擎未返回 Model）' };
  return { table: table, shapeName: foundName };
}

// ---- 全文按画像格式化（apply_house_style / apply_style_profile 共用）--------------
function styleProfileSummary() {
  const bs = HOUSE.bodySpec;
  return {
    profileName: HOUSE.name,
    body: {
      fontAsian: HOUSE.fontAsian, fontWestern: HOUSE.fontWestern, sizePt: HOUSE.bodyPt, alignment: bs.align,
      firstLineIndentPt: Math.round(bs.indentMm * 72 / 2540 * 10) / 10,
      spaceBeforePt: Math.round(bs.topMm * 72 / 2540 * 10) / 10,
      spaceAfterPt: Math.round(bs.bottomMm * 72 / 2540 * 10) / 10,
    },
    headingLevels: Object.keys(HOUSE.headings).map(Number),
    tablePt: HOUSE.tablePt,
  };
}
// 段落分类：首个非空短段（idx 0、<=60 字）为 title；OutlineLevel>0 或 Heading 样式为
// heading（trueLevels 时取真实级别，否则一律二级 = 改造前"小标题=正文款加粗"）；
// 合同短条款头（第X章/节/编、第X条、一、，兼容自动编号与手打编号）同样归为 heading；
// 非标题的自动编号段落归为 list（不叠加 2 字符首行缩进）；其余 body。
function paraKindOf(el, isFirst, trueLevels) {
  let lvl = 0, style = '';
  try { lvl = el.getPropertyValue('OutlineLevel') || 0; } catch (e) {}
  try { style = el.getPropertyValue('ParaStyleName') || ''; } catch (e) {}
  if (lvl > 0 || /^(Heading|标题)/.test(style)) {
    let level = lvl;
    if (!level) { const m = /(\d+)/.exec(style); level = m ? Number(m[1]) : 2; }
    return { kind: 'heading', level: trueLevels ? level : 2 };
  }
  const combined = paragraphCombinedText(el).trim();
  if (combined && combined.length <= 45 && !/[。；;！!？?：:]$/.test(combined)) {
    if (/^\s*第[一二三四五六七八九十百千零〇0-9１-９]+\s*[章节编]/.test(combined)) {
      return { kind: 'heading', level: 2 };
    }
    if (/^\s*(第[一二三四五六七八九十百千零〇0-9１-９]+\s*条|[一二三四五六七八九十]{1,3}\s*、)/.test(combined)) {
      return { kind: 'heading', level: trueLevels ? 3 : 2 };
    }
  }
  if (readParagraphLabel(el)) {
    return { kind: 'list', level: null };
  }
  return { kind: 'body', level: null };
}
function buildStandardOverrides(p) {
  if (!p || typeof p !== 'object') return null;
  const ov = {};
  if (p.fontNameAsian || p.fontName) ov.fontAsian = String(p.fontNameAsian || p.fontName);
  if (p.fontNameWestern || p.fontName) ov.fontWestern = String(p.fontNameWestern || p.fontName);
  const bodyPt = parseFontSizePt(p.bodyFontSizePt != null ? p.bodyFontSizePt : p.fontSize);
  if (bodyPt) ov.bodyPt = bodyPt;
  const titlePt = parseFontSizePt(p.titleFontSizePt);
  if (titlePt) ov.titlePt = titlePt;
  const headingPt = parseFontSizePt(p.headingFontSizePt);
  if (headingPt) ov.headingPt = headingPt;
  if (p.alignment && PROFILE_ALIGN[String(p.alignment).toLowerCase()]) {
    ov.align = PROFILE_ALIGN[String(p.alignment).toLowerCase()];
  }
  if (p.spaceBeforePt != null && isFinite(Number(p.spaceBeforePt))) ov.topMm = ptToMm100(Number(p.spaceBeforePt));
  if (p.spaceAfterPt != null && isFinite(Number(p.spaceAfterPt))) ov.bottomMm = ptToMm100(Number(p.spaceAfterPt));
  if (p.lineSpacingMode != null) {
    const parsed = parseLineSpacingSpec(p.lineSpacingMode, p.lineSpacingValue);
    if (parsed && parsed.ls) {
      const M = (css && css.style && css.style.LineSpacingMode) || { PROP: 0, MINIMUM: 1, FIX: 3 };
      if (parsed.ls.Mode === M.PROP) ov.ls = { mode: 'prop', pct: parsed.ls.Height };
      else if (parsed.ls.Mode === M.FIX) ov.ls = { mode: 'fix', mm: parsed.ls.Height };
      else ov.ls = { mode: 'min', mm: parsed.ls.Height };
    }
  }
  const effBodyPt = ov.bodyPt || HOUSE.bodyPt || 12;
  if (p.firstLineIndentChars != null && isFinite(Number(p.firstLineIndentChars))) {
    ov.indentMm = ptToMm100(Number(p.firstLineIndentChars) * effBodyPt);
  } else if (p.firstLineIndentPt != null && isFinite(Number(p.firstLineIndentPt))) {
    ov.indentMm = ptToMm100(Number(p.firstLineIndentPt));
  }
  return Object.keys(ov).length ? ov : null;
}
function charOptsFor(k, overrides) {
  const ov = overrides || {};
  if (k.kind === 'body' || k.kind === 'list') {
    return {
      sizePt: ov.bodyPt || HOUSE.bodyPt,
      bold: HOUSE.bodyBold,
      keepWeight: true,
      fontAsian: ov.fontAsian || HOUSE.fontAsian,
      fontWestern: ov.fontWestern || HOUSE.fontWestern,
    };
  }
  const hs = k.kind === 'title' ? headingSpec(1) : headingSpec(k.level);
  const sz = k.kind === 'title'
    ? (ov.titlePt || hs.sizePt)
    : (ov.headingPt || ov.bodyPt || hs.sizePt);
  return {
    sizePt: sz,
    bold: hs.bold,
    fontAsian: ov.fontAsian || hs.fontAsian,
    fontWestern: ov.fontWestern || hs.fontWestern,
    color: hs.color,
  };
}
async function applyHouseToDocument(p, opts) {
  const trueLevels = !!(opts && opts.trueLevels);
  const overrides = buildStandardOverrides(p);
  // progress 的 total = 正文段数 + 表数（顶层元素数）；段数走索引缓存，表数一次 getCount。
  let total = 0;
  try { total = getParaIndex().total; } catch (e) {}
  try { total += xModel.getTextTables().getCount(); } catch (e) {}
  const en = xModel.getText().createEnumeration();
  const BATCH = 500;
  let idx = 0, paras = 0, tables = 0, titled = false, prevWasTable = false, cancelled = false;
  lockModel();
  try {
  while (en.hasMoreElements()) {
    if (idx > 0 && idx % BATCH === 0) {
      if (await batchBreak(p, idx, total)) { cancelled = true; break; }
    }
    const el = en.nextElement();
    if (el.supportsService && el.supportsService('com.sun.star.text.Paragraph')) {
      const text = (el.getString() || '').trim();
      let k = { kind: 'body', level: null };
      if (!titled && text) {
        titled = true;
        if (idx === 0 && text.length <= 60) k = { kind: 'title', level: 1 };
      }
      if (k.kind !== 'title') k = paraKindOf(el, idx === 0, trueLevels);
      applyHousePara(el, k.kind, { afterTable: prevWasTable, level: k.level, isNumbered: !!readParagraphLabel(el), overrides: overrides });
      applyHouseCharDeep(el, charOptsFor(k, overrides));
      prevWasTable = false;
      paras++;
    } else if (el.supportsService && el.supportsService('com.sun.star.text.TextTable')) {
      try { styleTableStandard(el, { keepWeight: true }); tables++; } catch (e) {}
      prevWasTable = true;
    }
    idx++;
  }
  } finally { unlockModel(); }
  if (idx > BATCH && !cancelled) postProgress(p, idx, total);
  const r = Object.assign({ success: true, paragraphs: paras, tables: tables, truncated: cancelled }, verifySnapshot());
  if (overrides) r.overrides = overrides;
  if (cancelled) { r.cancelled = true; r.done = idx; }
  return r;
}

// ---- 流式写入状态机：markdown 行级解析 → 标准格式落字 ------------------------
// stream_insert 攒字节、按完整行消费；stream_flush 收尾（写掉尾行/尾表、复位）。
// 状态在 worker 内（宿主只透传 token），文档换人/换流由宿主在 open_sync 时
// stream_flush({discard:true}) 硬复位。
const STREAM = { active: false, buf: '', table: null, afterTable: false, allowTitle: false, wroteTitle: false, listRules: null, listPreset: null };
function streamReset(discard) {
  STREAM.active = false; STREAM.buf = ''; STREAM.table = null; STREAM.afterTable = false;
  STREAM.allowTitle = false; STREAM.wroteTitle = false; STREAM.listRules = null; STREAM.listPreset = null;
  if (!discard) { /* 占位：正常收尾无额外动作 */ }
}
function streamEnsureActive() {
  if (STREAM.active) return;
  streamReset(true);
  STREAM.active = true;
  // 文档近乎空白才允许把第一个 # 当主标题；往已有文档续写时所有标题一律小标题样式
  let len = 0;
  try { len = (xModel.getText().getString() || '').trim().length; } catch (e) {}
  STREAM.allowTitle = len < 5;
}
function streamTableFlush() {
  const t = STREAM.table;
  STREAM.table = null;
  if (!t || !t.rows.length) return;
  insertStyledTable(t.rows, t.sawSep ? 1 : 0);
  STREAM.afterTable = true;
}
function streamParagraph(runs, kind, headingLevel) {
  const vc = ctrl.getViewCursor();
  vc.collapseToEnd();
  const xText = vc.getText();
  // 续写场景的 #（非主标题）落为二级标题规格：主标题只有一个，其余 # 与 ## 同款
  //（house-default 里二至六级与正文同款加粗，与改造前"小标题=正文款加粗"一致）。
  const spec = kind === 'title' ? headingSpec(1) : kind === 'heading' ? headingSpec(Math.max(2, Number(headingLevel) || 2)) : null;
  applyHousePara(vc, kind, { afterTable: STREAM.afterTable, level: spec ? spec.level : null });
  STREAM.afterTable = false;
  if (headingLevel != null) { try { vc.setPropertyValue('OutlineLevel', shortAny(headingLevel)); } catch (e) {} }
  writeStyledRuns(vc, runs, spec
    ? { sizePt: spec.sizePt, bold: spec.bold, fontAsian: spec.fontAsian, fontWestern: spec.fontWestern, color: spec.color }
    : { sizePt: HOUSE.bodyPt, bold: HOUSE.bodyBold });
  xText.insertControlCharacter(vc, css.text.ControlCharacter.PARAGRAPH_BREAK, false);
  vc.collapseToEnd();
  return vc;
}
function streamListItem(text, ordered, level) {
  const preset = ordered ? 'decimal' : 'bullet';
  if (!STREAM.listRules || STREAM.listPreset !== preset) {
    try { STREAM.listRules = makeNumberingRules(preset); STREAM.listPreset = preset; }
    catch (e) { STREAM.listRules = null; STREAM.listPreset = null; }
  }
  const vc = streamParagraph(parseInlineRuns(text), 'list', null);
  // 段落分隔符已插入，编号属性要落在"刚写完的那一段"——退回一段再设
  if (STREAM.listRules) {
    try {
      const cur = vc.getText().createTextCursorByRange(vc.getStart());
      cur.gotoPreviousParagraph(false);
      cur.setPropertyValue('NumberingRules', STREAM.listRules);
      cur.setPropertyValue('NumberingLevel', Math.max(0, Math.min(Number(level) || 0, 8)));
    } catch (e) {}
  }
}
function streamWriteLine(line) {
  const isTableRow = /^\s*\|.*\|\s*$/.test(line);
  if (isTableRow) {
    if (!STREAM.table) STREAM.table = { rows: [], sawSep: false };
    const cells = line.trim().replace(/^\|/, '').replace(/\|$/, '').split('|').map(function (s) { return s.trim(); });
    const isSep = cells.length > 0 && cells.every(function (c) { return /^:?-+:?$/.test(c); });
    if (isSep) STREAM.table.sawSep = true;
    else STREAM.table.rows.push(cells);
    return;
  }
  if (STREAM.table) streamTableFlush();
  const trimmed = line.trim();
  if (!trimmed) { STREAM.listRules = null; STREAM.listPreset = null; return; } // 规范：没有额外空行
  if (/^(-{3,}|\*{3,}|_{3,})$/.test(trimmed)) return; // 水平分隔线丢弃
  let m;
  if ((m = trimmed.match(/^(#{1,6})\s+(.*)$/))) {
    STREAM.listRules = null; STREAM.listPreset = null;
    const level = m[1].length;
    const text = m[2].replace(/\s*#+\s*$/, '');
    if (level === 1 && STREAM.allowTitle && !STREAM.wroteTitle) {
      STREAM.wroteTitle = true;
      streamParagraph(parseInlineRuns(text), 'title', null);
    } else {
      streamParagraph(parseInlineRuns(text), 'heading', Math.min(level, 9));
    }
    return;
  }
  const indentM = line.match(/^(\s*)/);
  const level = Math.min(Math.floor((indentM ? indentM[1].length : 0) / 2), 8);
  if ((m = trimmed.match(/^[-*+]\s+(.*)$/))) { streamListItem(m[1], false, level); return; }
  if ((m = trimmed.match(/^\d+[.)]\s+(.*)$/))) { streamListItem(m[1], true, level); return; }
  STREAM.listRules = null; STREAM.listPreset = null;
  if ((m = trimmed.match(/^>\s?(.*)$/))) { streamParagraph(parseInlineRuns(m[1]), 'body', null); return; }
  streamParagraph(parseInlineRuns(trimmed), 'body', null);
}

// ---- 修订显示三态（Word 式，dev-board#368）---------------------------------
// all    全部修订：正文内联删除线/下划线   ShowChanges=true  ShowChangesInMargin=false
// balloons 原生页外审阅区：正文保留插入标记，删除/格式修订与批注在页边展示
// margin 旧页边方式：仅保留内部最终正文操作和兼容调用，不再出现在工具栏
// final  最终稿：修订痕迹全隐             ShowChanges=false
//
// 三态**只改显示**：RecordChanges（还记不记修订）与 redline 数据本身一律不动，
// 导出的 docx 里修订一条不少。两个开关分属不同层：
//   ShowChanges         → 模型属性（跟着文档走）
//   ShowChangesInMargin → 控制器的视图设置（跟着控制器走，换文档必须重设）
// 所以 boot 与 load_document 的 retarget 都要 resetRevisionView()。
//
// 页边显示 (LO 7.1+, tdf#34355) REQUIRES engine >= 24.2.8-zhcn-r3：原生 LO 把
// 页边文字画在锚点 frame 左侧，表格里 frame = 单元格，删除文字会叠到左邻格正文
// 上；r3 焙入了 frmpaint.cxx 补丁（锚整表左缘，desktop/lowa-build/patches）。
const REVISION_VIEWS = ['all', 'balloons', 'margin', 'final'];
let balloonModel = null; // Native margin layout; its legacy deletion paint is replaced by page-gutter cards.
// 默认完整标记：删除在正文内以删除线展示。AI 和写作助手的正文读取/定位
// 仍走 runAgentCommandInMarginView 的最终文本语义，与用户看到的显示方式分离。
const DEFAULT_REVISION_VIEW = 'all';

function readShowChanges() {
  try { return !!xModel.getPropertyValue('ShowChanges'); } catch (e) { return null; }
}
function readShowChangesInMargin() {
  try { return !!ctrl.getViewSettings().getPropertyValue('ShowChangesInMargin'); } catch (e) { return null; }
}
// 两个布尔 → 三态名。读不回来（null）时不猜「隐了」，归到看得见的那一侧。
function revisionModeOf(showChanges, inMargin) {
  if (showChanges === false) return 'final';
  if (inMargin === true) return 'margin';
  return 'all';
}
function revisionViewState() {
  const showChanges = readShowChanges();
  const inMargin = readShowChangesInMargin();
  return {
    mode: balloonModel === xModel && inMargin === true ? 'balloons' : revisionModeOf(showChanges, inMargin),
    showChanges: showChanges,
    showChangesInMargin: inMargin,
    // 属性在本构建上根本不存在时读会抛（→ null），宿主据此把中间项去掉退成两态。
    marginSupported: inMargin !== null,
    hideSupported: showChanges !== null,
  };
}
// com.sun.star.document.RedlineDisplayType：0=NONE、1=INSERTED、2=INSERTED_AND_REMOVED。
const REDLINE_DISPLAY_NONE = 0, REDLINE_DISPLAY_ALL = 2;
// 显示/隐藏修订痕迹。**不能写 ShowChanges**——真机实证（本引擎 24.2.8-zhcn）
// 那个属性读得回但写不进去：setPropertyValue('ShowChanges', false) 不抛异常也
// 纹丝不动，是个静默空写。真正管用的是 RedlineDisplayType，且**必须带类型 Any**
// （shortAny；裸 number 没验证过）。
// 另一个坑：写 NONE(0) 之后读回来是 INSERTED(1)——插入的文字本来就必须留在版面
// 里，引擎会自己归一。所以**不能拿 RedlineDisplayType 的读回值当判据**，一律用
// ShowChanges 复核（它读回来是诚实的：rdt=2 → true，rdt=1 → false）。
// 兜底才用 .uno:ShowTrackedChanges：它是**切换**语义，想设成确定状态必须先读再
// 判；读不回来就不敢派发（那等于蒙着切），宁可如实报失败。
function applyShowChanges(on) {
  let err = null;
  try { xModel.setPropertyValue('RedlineDisplayType', shortAny(on ? REDLINE_DISPLAY_ALL : REDLINE_DISPLAY_NONE)); }
  catch (e) { err = errStr(e); }
  if (readShowChanges() === !!on) return null;
  if (readShowChanges() === null) return err || 'ShowChanges 不可读';
  try { dispatchUno('.uno:ShowTrackedChanges'); } catch (e) { return errStr(e); }
  return readShowChanges() === !!on ? null : (err || 'ShowChanges 未生效');
}
function applyShowChangesInMargin(on) {
  const current = readShowChangesInMargin();
  if (current === !!on || (current === null && !on)) return null;
  if (current === null) return 'ShowChangesInMargin 不受支持';
  try { ctrl.getViewSettings().setPropertyValue('ShowChangesInMargin', !!on); }
  catch (e) { return errStr(e); }
  return readShowChangesInMargin() === !!on ? null : 'ShowChangesInMargin 未生效';
}
// 返回的是**读回来的真实状态**（另带 requested/warnings），不是把入参原样抄回去。
// Pure display changes must not expire completion/review tokens or trigger autosave.
function withViewOnlyChange(fn) {
  const enabled = xModel.isSetModifiedEnabled();
  if (enabled) xModel.disableSetModified();
  viewChangeInFlight++;
  try { return fn(); }
  finally {
    if (enabled) xModel.enableSetModified();
    viewChangeInFlight--;
  }
}

// ShowChangesInMargin (margin and balloons views) makes Writer's undo fragile:
// undoing a rejected long deletion in that view hangs the engine for good, and
// undoing an edit in a different view than it was recorded in hangs too
// (both reproduced on r4 and r5, dev-board#587). Revision resolutions from the
// margin views therefore run in the inline view (runRevisionResolution), and so
// does every command there that edits (recordInline, dev-board#2212: a tracked
// deletion recorded in the margin view hangs the engine on redo).
// Undo/redo take the same inline detour while such an entry is on top, or one
// recorded before the margin view was turned on (topEntryIsInline); every other
// entry undoes where it is. Such an entry is known by its title: it
// ends with a character that shows nothing (word joiner). A position in the
// stack cannot tell it: the stack stops at 100 entries and drops the oldest.
const INLINE_UNDO_MARK = '\u2060';
function topUndoEntry(um, kind) {
  const titles = kind === 'undo' ? um.getAllUndoActionTitles() : um.getAllRedoActionTitles();
  return { model: xModel, depth: titles.length, title: titles.length ? String(titles[0]) : '' };
}
function sameUndoEntry(a, b) { return !!a && !!b && a.model === b.model && a.depth === b.depth && a.title === b.title; }
let inlineRecording = 0;   // > 0 while recordInline runs a command from a margin view
let inlineDetour = 0;      // > 0 while recordInline or undoStep has a margin view switched to the inline one
function inlineUndoTitle(title) { return String(title) + INLINE_UNDO_MARK; }
// The entries that were on the stacks when the user turned a margin view on, those undone before it included, were
// recorded outside it and must be undone and redone there: in place, the step takes characters out of other reviewers'
// deletions or types into them. They carry no mark, so their number is kept. An unmarked entry above
// them was recorded in the margin view (Writer's own menu) and undoes in place. A stack at its limit of 100 no longer
// grows, so there every unmarked entry counts as older.
let olderThanMargin = null;   // { model, count, low }: low = the depth the last undo or redo left, where a new entry goes on top
function noteMarginEntered() {
  try {
    const um = xModel.getUndoManager(), done = um.getAllUndoActionTitles().length;
    olderThanMargin = { model: xModel, count: done + um.getAllRedoActionTitles().length, low: done };
  } catch (e) { olderThanMargin = null; }
}
function topEntryIsInline(um, kind) {
  try {
    const undoing = kind === 'undo', done = um.getAllUndoActionTitles(), undone = um.getAllRedoActionTitles();
    const title = (undoing ? done : undone)[0];
    if (title === undefined) return false;
    const older = olderThanMargin && olderThanMargin.model === xModel ? olderThanMargin : { count: 0, low: 0 };
    // nothing to redo: entries undone before were replaced by new ones
    if (undoing && !undone.length) older.count = Math.min(older.count, older.low);
    const inline = String(title).endsWith(INLINE_UNDO_MARK) || done.length + (undoing ? 0 : 1) <= older.count;
    older.low = done.length + (undoing ? -1 : 1);
    return inline;
  } catch (e) { return false; }
}
// A command's own undo group, for the commands recordInline must not wrap (SELF_GROUPED). Returns the title it opened.
function enterUndoGroup(um, title) {
  const t = inlineRecording > 0 ? inlineUndoTitle(title) : title;
  um.enterUndoContext(t);
  return t;
}
function leaveUndoGroup(um) { try { um.leaveUndoContext(); } catch (e) {} }
// The switch out of a margin view and back lays out and repaints the document several times, a second per key. With the
// controllers locked it is painted once, at the end, and the inline view never shows. The returned release must run once.
// That one painting is still most of a key's cost, so it waits for the keys already queued behind this one (a held
// Backspace repeats faster than it paints), PAINT_WAIT_MS at most. Any other command paints first (execCommand).
const PAINT_WAIT_MS = 250;
let paintWaiting = null;   // { model, timer, since }: the edit is done and the view restored, only the painting is due
function holdPainting() {
  const model = xModel;
  let since = Date.now();
  suspendModifyListener();
  // Without the listener no edit is reported any more and the autosave stops: whatever fails here puts it back.
  try {
    if (paintWaiting && paintWaiting.model === model) {
      since = paintWaiting.since; clearTimeout(paintWaiting.timer); paintWaiting = null;   // its lock is ours now
    } else { paintNow(); model.lockControllers(); }
  } catch (e) { resumeModifyListener(); throw e; }
  return function (now) {
    try {
      if (now || model !== xModel || paintWaiting || Date.now() - since > PAINT_WAIT_MS) model.unlockControllers();
      else paintWaiting = { model: model, since: since, timer: setTimeout(paintNow, 0) };
    } finally { resumeModifyListener(); }
  };
}
function paintNow() {
  const w = paintWaiting;
  if (!w) return;
  paintWaiting = null; clearTimeout(w.timer);
  try { w.model.unlockControllers(); } catch (e) {}
}
// One undo or redo step through `run` (the UndoManager, or Writer's own command).
function undoStep(um, kind, run) {
  noteRedlinesMayHaveBeenRemoved();
  const detour = isWriterDoc() && readShowChangesInMargin() === true && topEntryIsInline(um, kind);
  // dev-board#2173: one undo step can replay many document writes (a tracked edit in Final view
  // brings back each redline it touched), and each write calls back into the JS modify listener.
  // Take it off for the step and report one `modified` afterwards (resumeModifyListener), as the
  // batch commands do. Measured on tracked-1000 in Final view: undo 1.8 s -> 90 ms, heap +29 -> +14 MB.
  const step = function () { suspendModifyListener(); try { run(); } finally { resumeModifyListener(); } };
  if (!detour) { step(); return; }
  const before = revisionViewState().mode, release = holdPainting();
  inlineDetour++;
  try {
    applyRevisionView('all');
    step();
  } finally {
    try { applyRevisionView(before); } finally { inlineDetour--; release(); }
  }
}

// reserveGutter: only a user switch into balloons from another mode. Internal
// switch-and-restore paths (export, revision resolution) leave the width alone:
// no revision view writes it, so the restore keeps exactly the gutter the host
// chose, including a released one (0), without a relayout and page jump.
function applyRevisionView(mode, reserveGutter) {
  return withViewOnlyChange(function () {
    const want = REVISION_VIEWS.indexOf(mode) >= 0 ? mode : DEFAULT_REVISION_VIEW;
    if (want === 'balloons' && !installReviewCommentInterceptor(ctrl)) {
      return Object.assign(revisionViewState(), { requested: want, warnings: ['批注输入通道不可用，请重新打开文档后重试。'] });
    }
    const warnings = [];
    // Reserve the native gutter before hiding deletions, so no frame paints the
    // legacy left-margin text while the overlay is catching up.
    if (want === 'balloons' && reserveGutter && supportsReviewGeometry()
      && Number(ctrl.getPropertyValue('AwdReviewSidebarWidth')) !== 280) ctrl.setPropertyValue('AwdReviewSidebarWidth', 280);
    const inMargin = want === 'margin' || want === 'balloons';
    // dev-board#2183: turning the margin on moves every shown deletion out of the body, and that route does not write
    // down the comment ranges inside it (SwRangeRedline::MoveToSection): an emptied comment range is lost for good,
    // from the file too. Hiding through RedlineDisplayType does (CopyToSection), and the margin leaves what is
    // already hidden alone, so hide first and turn the margin on after.
    if (inMargin && readShowChangesInMargin() === false && readShowChanges() === true && hasAnyRedline()) applyShowChanges(false);
    const e1 = applyShowChangesInMargin(inMargin);
    if (e1) warnings.push('ShowChangesInMargin: ' + e1);
    const e2 = applyShowChanges(want !== 'final');
    balloonModel = want === 'balloons' && !e1 && !e2 ? xModel : null;
    if (e2) warnings.push('ShowChanges: ' + e2);
    // Hiding a whole deleted paragraph changes paragraph membership. View-only
    // changes suppress modified events, so cached ranges must be dropped here.
    invalidateParaIndex();
    const st = revisionViewState();
    st.requested = want;
    if (warnings.length) st.warnings = warnings;
    return st;
  });
}
// 启动 / 换文档时复位。不只是把页边开关重新打开（视图设置跟着控制器走），更是
// 把上一份文档可能留下的「最终稿」隐藏态显式打回来——保活池里同一个 worker 会
// 连着开好几份文档，不复位就是「上一份设了最终稿、下一份打开修订痕迹默默不见」。
// A file can also ask for hidden changes itself (w:revisionView, or an .odt saved that way): show them, the toolbar says so.
function resetRevisionView() {
  if (isWriterDoc() && readLayoutShowChanges() === false) setLayoutShowChanges(true);
  return applyUserRevisionView(DEFAULT_REVISION_VIEW);
}
// dev-board#2237: the user's Final view hides the changes in the LAYOUT (.uno:ShowTrackedChanges = false), as
// LibreOffice's own "hide changes" does, and leaves every deletion in the model. The model route (RedlineDisplayType
// NONE, kept for the worker's own final-text reads) removes deleted text from the body; an edit recorded there undoes
// paragraphs away or hangs the engine (probe 2026-12-13, tracked-1000: mid P1->P2 undo not exact, P1->P3 undo hangs;
// the layout route: exact). Inside the worker this view IS the inline view: revisionViewState().mode reads 'all', so the
// hidden-mark detours and the final-text guard work exactly as in All Markup. Only what the host sees says 'final'.
const SHOW_TRACKED_CHANGES_URL = '.uno:ShowTrackedChanges';
let layoutFinalCtrl = null;   // the controller whose layout hides the changes (one per document view)
function layoutHidesChanges() { return layoutFinalCtrl !== null && layoutFinalCtrl === ctrl; }
// The slot state is the layout's own answer (!IsHideRedlines); null when it cannot be read.
function readLayoutShowChanges() {
  try {
    const u = new css.util.URL({ Complete: SHOW_TRACKED_CHANGES_URL });
    const h = { val: u };
    css.util.URLTransformer.create(context).parseStrict(h);
    const url = h.val && h.val.Complete ? h.val : u;
    const d = ctrl.getFrame().queryDispatch(url, '', 0);
    if (!d) return null;
    let on = null;
    const l = zetajs.unoObject([css.frame.XStatusListener], {
      statusChanged(e) { try { const v = zetajs.fromAny(e.State); if (typeof v === 'boolean') on = v; } catch (x) {} },
      disposing() {},
    });
    d.addStatusListener(l, url);
    d.removeStatusListener(l, url);
    return on;
  } catch (e) { return null; }
}
function setLayoutShowChanges(show) {
  try {
    css.frame.DispatchHelper.create(context).executeDispatch(ctrl.getFrame(), SHOW_TRACKED_CHANGES_URL, '', 0,
      [mkProp('ShowTrackedChanges', !!show)]);
  } catch (e) { return errStr(e); }
  const now = readLayoutShowChanges();
  layoutFinalCtrl = (now === null ? !show : now === false) ? ctrl : null;
  return now === null || now === !!show ? null : 'ShowTrackedChanges 未生效';
}
// What the host is told: the inline model plus a layout that hides the changes is the Final view.
function userRevisionViewState() {
  const st = revisionViewState();
  if (st.mode === 'all' && layoutHidesChanges()) { st.mode = 'final'; st.showChanges = false; }
  return st;
}
// The user's choice of view (toolbar, load reset). Internal switch-and-restore paths keep applyRevisionView: they
// leave the layout as the user set it.
function applyUserRevisionView(mode, reserveGutter) {
  const want = REVISION_VIEWS.indexOf(mode) >= 0 ? mode : DEFAULT_REVISION_VIEW;
  return withViewOnlyChange(function () {
    const warnings = [];
    if (want !== 'final' && layoutHidesChanges()) {
      const e = setLayoutShowChanges(true);
      if (e) warnings.push('ShowTrackedChanges: ' + e);
    }
    const wasInMargin = readShowChangesInMargin() === true;
    const st = applyRevisionView(want === 'final' ? 'all' : want, reserveGutter);
    if (!wasInMargin && readShowChangesInMargin() === true) noteMarginEntered();
    if (st.warnings) warnings.push.apply(warnings, st.warnings);
    if (want === 'final' && st.mode === 'all' && !layoutHidesChanges()) {
      const e = setLayoutShowChanges(false);
      if (e) warnings.push('ShowTrackedChanges: ' + e);
    }
    invalidateParaIndex();
    const out = userRevisionViewState();
    out.requested = want;
    if (warnings.length) out.warnings = warnings;
    return out;
  });
}
// Writer's final-text view can lose/rename the private bookmarks that its DOCX
// exporter uses for move ranges, while native RedlineMovedID remains intact.
// Restore only complete native pairs; never infer movement from matching text.
// 逐条取 redline 在这个引擎上每条 2–7ms：4107 条修订的定稿每次导出（=每次自动保存）白耗 10s
// （office-tier1 实测 article.docx：导出 11.7s，其中本函数 10.3s，引擎 storeToURL 只 0.9s）。
// 跳过条件：上次全扫整篇没有移动、期间没有接受/拒绝/撤销/重做/重载（纪元未变），且条数只增加了 0 或 1。
// 新的移动对要新增 ≥2 条 redline 才会出现（修订模式下打字通常每处只 +1，不能因此每次全扫）。
// 已知取舍：引擎把一条新插入与「早已存在的同文删除」配成移动时只 +1，这一次会漏修书签——
// 后果是 Word 里显示为普通删除+插入而不是移动（与 2026-10 加修复前相同），正文不丢；下次条数 +2 或纪元变化即补扫。
let moveRepairCache = { model: null, count: -1, epoch: -1 };
let redlineRemovalEpoch = 0;
function noteRedlinesMayHaveBeenRemoved() { redlineRemovalEpoch++; }
function repairMoveRangeBookmarks() {
  if (!isWriterDoc()) return;
  let count = -1;
  try { count = xModel.getRedlines().getCount(); } catch (e) { count = -1; }
  if (count === 0) return;
  if (count > 0 && moveRepairCache.model === xModel && moveRepairCache.epoch === redlineRemovalEpoch
    && count - moveRepairCache.count >= 0 && count - moveRepairCache.count <= 1) {
    moveRepairCache.count = count;
    return;
  }
  const scanned = { model: xModel, count: count, epoch: redlineRemovalEpoch };
  const groups = Object.create(null), en = xModel.getRedlines().createEnumeration();
  let sawMove = false;
  while (en.hasMoreElements()) {
    const redline = en.nextElement();
    let id;
    try { id = Number(redline.getPropertyValue('RedlineMovedID')); } catch (e) { return; }
    if (!(id > 1)) continue;
    sawMove = true;
    const type = String(redline.getPropertyValue('RedlineType'));
    if (type !== 'Delete' && type !== 'Insert') continue;
    const group = groups[id] || (groups[id] = { Delete: [], Insert: [] });
    let start = redline.getPropertyValue('RedlineStart'), end = redline.getPropertyValue('RedlineEnd');
    // UNO exposes the redline Point/Mark, which can be reversed after view changes.
    if (start.getText().compareRegionStarts(start, end) < 0) { const tmp = start; start = end; end = tmp; }
    group[type].push({ start: start, end: end });
  }
  // 只有确认整篇没有任何移动 redline 时才记缓存；有移动的文档每次导出都照旧核对配对书签
  if (!sawMove) moveRepairCache = scanned;
  const ids = Object.keys(groups).filter(id => groups[id].Delete.length && groups[id].Insert.length);
  if (!ids.length) return;
  const span = function (parts) {
    let start = parts[0].start, end = parts[0].end;
    const text = start.getText();
    // One logical move can be split into several redlines after later edits.
    // Fold its native endpoints, including any intervening tracked edits.
    try {
      for (let i = 1; i < parts.length; i++) {
        if (text.compareRegionStarts(parts[i].start, start) > 0) start = parts[i].start;
        if (text.compareRegionEnds(parts[i].end, end) < 0) end = parts[i].end;
      }
      const cursor = text.createTextCursorByRange(start);
      cursor.gotoRange(end, true);
      return cursor;
    } catch (e) { throw new Error('Could not preserve tracked movement across text regions'); }
  };
  const bookmarks = xModel.getBookmarks(), existing = [];
  const names = bookmarks.getElementNames();
  for (let i = 0; i < names.length; i++) {
    const name = String(names[i]);
    const type = name.startsWith('__RefMoveFrom__') ? 'Delete' : name.startsWith('__RefMoveTo__') ? 'Insert' : null;
    if (type) existing.push({ name: name, type: type, bookmark: bookmarks.getByName(name) });
  }
  const sameRange = function (a, b) {
    try { return a.getText().compareRegionStarts(a.getStart(), b.getStart()) === 0
      && a.getText().compareRegionEnds(a.getEnd(), b.getEnd()) === 0; } catch (e) { return false; }
  };
  const plans = [];
  for (let i = 0; i < ids.length; i++) {
    const id = ids[i], from = span(groups[id].Delete), to = span(groups[id].Insert);
    if (from.isCollapsed() || to.isCollapsed()) throw new Error('Could not preserve empty tracked movement ranges');
    const oldFrom = existing.filter(b => b.type === 'Delete' && sameRange(b.bookmark.getAnchor(), from));
    const oldTo = existing.filter(b => b.type === 'Insert' && sameRange(b.bookmark.getAnchor(), to));
    if (oldFrom.length === 1 && oldTo.length === 1
      && oldFrom[0].name.slice('__RefMoveFrom__'.length) === oldTo[0].name.slice('__RefMoveTo__'.length)) continue;
    let suffix = 'awdNativeMove' + id, serial = 0;
    while (bookmarks.hasByName('__RefMoveFrom__' + suffix) || bookmarks.hasByName('__RefMoveTo__' + suffix))
      suffix = 'awdNativeMove' + id + '_' + (++serial);
    plans.push({ from: from, to: to, suffix: suffix, old: oldFrom.concat(oldTo) });
  }
  if (!plans.length) return;
  const created = [], recording = xModel.getPropertyValue('RecordChanges');
  const undo = xModel.getUndoManager(), ownsUndoLock = !undo.isLocked();
  if (ownsUndoLock) undo.lock();
  try {
    xModel.setPropertyValue('RecordChanges', false);
    // Create and verify both sides before removing existing private markers.
    // Failure must abort export rather than silently serialize a broken pair.
    for (let i = 0; i < plans.length; i++) {
      const plan = plans[i];
      for (const side of [{ prefix: '__RefMoveFrom__', range: plan.from }, { prefix: '__RefMoveTo__', range: plan.to }]) {
        const bookmark = xModel.createInstance('com.sun.star.text.Bookmark'), name = side.prefix + plan.suffix;
        bookmark.setName(name);
        side.range.getText().insertTextContent(side.range, bookmark, true);
        created.push(bookmark);
        if (String(bookmark.getName()) !== name || !sameRange(bookmark.getAnchor(), side.range))
          throw new Error('Could not preserve tracked movement ranges');
      }
    }
    for (let i = 0; i < plans.length; i++) for (const old of plans[i].old)
      old.bookmark.getAnchor().getText().removeTextContent(old.bookmark);
  } catch (e) {
    for (let i = created.length - 1; i >= 0; i--) {
      try { created[i].getAnchor().getText().removeTextContent(created[i]); } catch (ignored) {}
    }
    throw e;
  } finally {
    xModel.setPropertyValue('RecordChanges', recording);
    if (ownsUndoLock) undo.unlock();
  }
}

// 导出期间**强制切成「全部修订」内联视图**（dev-board#367 的 withMarginOff + #368 三态）。
// 两种非默认显示态都会把 docx 导坏，而自动保存 / 版本记录 / 版本对比全走这条导出：
//   页边（margin）——ShowChangesInMargin 开着时删除文本被并出版面，导出器却按并合后的
//     正文套用修订区间：字符级替换（删「乙」插「丁」）导出成「丁」被删、「乙」消失，
//     多段文档里更会把别处的插入标成删除（#367 真机探针）。**只关不重排仍错位**
//     （探针 R2 实证），所以必须 refresh() 强制重排。
//   最终稿（final）——RedlineDisplayType 处于隐藏态时导出，隐藏的显示态有可能随
//     settings.xml（w:revisionView）写进 docx，别人在 Word 里打开就看不见修订了。
// 导完恢复原来的显示态并再重排一次，让后续 get_document_text 等读取仍按用户所选
// 的语义走。
// layoutStays: the caller deals with the layout hiding itself (the docx save, see export_document).
function withInlineMarkupForExport(fn, layoutStays) {
  // **非 Writer 文档直接放行，一个属性都不许碰**：修订是 Writer 独有的机制，
  // Calc/Impress 的模型上根本没有 ShowChanges。原来这里靠 try/catch 兜住那次
  // 无谓的 getPropertyValue，代价是每次 Impress 导出都要在模型上问一个不存在的
  // 属性——真机实证会把引擎搞坏：紧随其后的 pptx 重新打开要么超过 load_document
  // 的 180s 预算，要么直接抛 emscripten 的「operation does not support unaligned
  // accesses」，lowa-e2e 组 23 五次五中（换成页边默认同样中，改回本守卫后转绿）。
  if (!isWriterDoc()) return fn();
  const before = revisionViewState().mode;
  // The user's Final view (layout hiding, dev-board#2237): the filters store "changes hidden" when the layout hides
  // them. Switching the layout scrolls the page to the caret, so the docx save does not come here (export_document).
  // Both can be hidden at once: a long replace between two of its batches has the deletions out of the model as well.
  const showLayout = !layoutStays && layoutHidesChanges();
  if (showLayout) setLayoutShowChanges(true);
  try {
    if (before === 'all') return fn();
    applyRevisionView('all');
    try { xModel.refresh(); } catch (e) {}
    try { return fn(); }
    finally {
      applyRevisionView(before);
      try { xModel.refresh(); } catch (e) {}
    }
  } finally { if (showLayout) setLayoutShowChanges(false); }
}
// 批注插入不该被记成修订：RecordChanges 开着时 .uno:InsertAnnotation 会额外记一条
// 空文本的插入修订（说明字段「已添加批注」），导出 docx 后成了包着批注标记的
// <w:ins>——Word 里就是那条作者 AI、正文为空的幽灵气泡（dev-board#367
// 第 6 项），审阅面板也会多一张「插入（空）」卡。派发期间关掉修订记录，完了恢复；
// 批注本身（区间标记、作者、内容）不受影响，真机探针 Q5 实证。
function withRecordChangesOff(fn) {
  let was = false;
  try { was = !!xModel.getPropertyValue('RecordChanges'); } catch (e) {}
  if (was) { try { xModel.setPropertyValue('RecordChanges', false); } catch (e) { was = false; } }
  try { return fn(); }
  finally { if (was) { try { xModel.setPropertyValue('RecordChanges', true); } catch (e) {} } }
}

// ---- Native comment requests ---------------------------------------------
// 原生菜单里不该给律师看到的引擎自带项（BUG-33 / v0.49.0 真机 C4 观察 3）：
// 「退出 ZetaOffice (Ctrl+Q)」会把 webview 里的引擎整个关掉，「打开远程文档」「在浏览器中预览」
// 在本 WASM 构建里没有可用的落点，且都把引擎品牌露给用户。两道闸：pruneNativeMenu 从本 frame
// 的菜单栏里删掉条目；installReviewCommentInterceptor 在派发层把它们拦成 null（快捷键同样失效，
// 菜单没裁掉时也只是灰掉）。
const NATIVE_MENU_BLOCKED = ['.uno:Quit', '.uno:OpenRemote', '.uno:WebHtml'];
// Native InsertAnnotation without Text focuses its own editor. The external
// gutter hides that editor, so open the existing host form BEFORE insertion.
let reviewCommentInterceptor = null;
function installReviewCommentInterceptor(controller) {
  const previous = reviewCommentInterceptor;
  if (previous && previous.controller === controller) return previous.ready;
  if (previous) {
    previous.ready = false;
    try { previous.frame.releaseDispatchProviderInterceptor(previous.interceptor); } catch (e) {}
  }
  const state = { controller: controller, frame: null, interceptor: null, ready: false, slave: null, master: null };
  reviewCommentInterceptor = state;
  try {
    state.frame = controller.getFrame();
    const query = function (url, target, flags) {
      // 引擎自带的「退出 / 打开远程文档 / 在浏览器中预览」一律没有派发对象（BUG-33）。
      if (NATIVE_MENU_BLOCKED.indexOf(url.Complete) >= 0) return null;
      const native = state.slave ? state.slave.queryDispatch(url, target, flags) : null;
      // Writer's own Ctrl+Z (canvas focused) follows the worker's undo/redo rule
      // (see undoStep): the inline detour only for a remembered resolution.
      if (native && (url.Complete === '.uno:Undo' || url.Complete === '.uno:Redo')) {
        return zetajs.unoObject([css.frame.XDispatch], {
          dispatch(command, args) {
            const step = function () {
              const um = xModel.getUndoManager();
              let undone = url.Complete === '.uno:Undo';
              try { undone = undone && um.isUndoPossible(); } catch (e) {} // nothing to undo: nothing was taken back
              undoStep(um, url.Complete === '.uno:Undo' ? 'undo' : 'redo', function () { native.dispatch(command, args); });
              if (undone) post('undone');
            };
            const waiting = afterSlicedEdit(step);   // the engine refuses an undo while a long replace has its group open
            if (waiting) waiting.catch(function (e) { log('undo after a long edit failed: ' + errStr(e)); });
          },
          addStatusListener(listener, command) { native.addStatusListener(listener, command); },
          removeStatusListener(listener, command) { native.removeStatusListener(listener, command); },
        });
      }
      // Writer's own menu Cut and Paste take the route of our commands: an emptied comment goes with its text (dev-board#2182),
      // and in the views that show deletions beside the page the edit is recorded inline (dev-board#2212).
      if (native && (url.Complete === '.uno:Cut' || url.Complete === '.uno:Paste')) {
        return zetajs.unoObject([css.frame.XDispatch], {
          dispatch(command, args) {
            const action = url.Complete === '.uno:Cut' ? 'native_cut' : 'native_paste';
            const edit = function () { return takingEmptiedSelectionComments(inlineTitle(action), function () { native.dispatch(command, args); }); };
            const waiting = afterSlicedEdit(function () { if (mustRecordInline(action)) recordInline(action, null, edit); else edit(); });
            if (waiting) waiting.catch(function (e) { log(action + ' after a long edit failed: ' + errStr(e)); });
          },
          addStatusListener(listener, command) { native.addStatusListener(listener, command); },
          removeStatusListener(listener, command) { native.removeStatusListener(listener, command); },
        });
      }
      // Writer's own context menu "Reject Change" (dev-board#2793). Our commands dispatch the same URLs and report
      // through the executor: while one is running they get the native object, unchanged.
      if (native && url.Complete.indexOf('.uno:Reject') === 0 && !Object.keys(INFLIGHT).length) {
        return zetajs.unoObject([css.frame.XDispatch], {
          dispatch(command, args) { native.dispatch(command, args); post('undone'); },
          addStatusListener(listener, command) { native.addStatusListener(listener, command); },
          removeStatusListener(listener, command) { native.removeStatusListener(listener, command); },
        });
      }
      // 原生「文件→导出为→直接导出 PDF / 导出为 PDF…」与标准工具栏的 PDF 图标（dev-board#886）：
      // 本 WASM 构建里这两条命令要的文件选择器 / PDF 选项对话框起不来，派发静默结束
      // （真机探针：ExportDirectToPDF 回 State=FAILURE、ExportToPDF 回 Result=false，
      // 不弹任何窗口、不产出文件）——用户点了没有任何结果。改由宿主接手：worker 只
      // 发一条请求，宿主经 export_pdf 取 PDF 字节，走应用自己的下载链路（另存为）。
      if (url.Complete === '.uno:ExportDirectToPDF' || url.Complete === '.uno:ExportToPDF') {
        return zetajs.unoObject([css.frame.XDispatch], {
          dispatch() { if (controller === ctrl) post('export-pdf-request', { documentSeq: docSeq, source: url.Complete }); },
          addStatusListener(listener, command) { if (native) native.addStatusListener(listener, command); },
          removeStatusListener(listener, command) { if (native) native.removeStatusListener(listener, command); },
        });
      }
      if (!native || url.Complete !== '.uno:InsertAnnotation') return native;
      return zetajs.unoObject([css.frame.XDispatch], {
        dispatch(command, args) {
          if (!state.ready || controller !== ctrl) return;
          const hasText = Array.from(args || []).some(function (p) {
            const value = zetajs.fromAny(p.Value);
            return p.Name === 'Text' && value != null && String(value).length > 0;
          });
          // The host form exists whenever this Writer view has the external review
          // surface, in every view mode and with the gutter released (width 0).
          // Without readable support the previous width test still applies.
          let external = false;
          try { external = isWriterDoc() && supportsReviewGeometry(); } catch (e) {}
          if (!external) { try { external = Number(controller.getPropertyValue('AwdReviewSidebarWidth')) > 0; } catch (e) {} }
          if (external && !hasText) post('comment-request', { documentSeq: docSeq });
          else native.dispatch(command, args);
        },
        addStatusListener(listener, command) { native.addStatusListener(listener, command); },
        removeStatusListener(listener, command) { native.removeStatusListener(listener, command); },
      });
    };
    state.interceptor = zetajs.unoObject([css.frame.XDispatchProviderInterceptor, css.frame.XInterceptorInfo], {
      // Avoid a JS callback for every menu/toolbar command queried by Writer.
      getInterceptedURLs() { return ['.uno:InsertAnnotation', '.uno:Cut', '.uno:Paste', '.uno:Undo', '.uno:Redo', '.uno:RejectTrackedChange', '.uno:RejectTrackedChangeToNext', '.uno:RejectAllTrackedChanges', '.uno:ExportDirectToPDF', '.uno:ExportToPDF'].concat(NATIVE_MENU_BLOCKED); },
      queryDispatch: query,
      queryDispatches(requests) {
        return requests.map(function (r) { return query(r.FeatureURL, r.FrameName, r.SearchFlags); });
      },
      getSlaveDispatchProvider() { return state.slave; },
      setSlaveDispatchProvider(provider) { state.slave = provider; },
      getMasterDispatchProvider() { return state.master; },
      setMasterDispatchProvider(provider) { state.master = provider; },
    });
    state.frame.registerDispatchProviderInterceptor(state.interceptor);
    state.ready = true;
    return true;
  } catch (e) {
    try { if (state.frame && state.interceptor) state.frame.releaseDispatchProviderInterceptor(state.interceptor); } catch (ignored) {}
    log('批注输入通道安装失败 / comment dispatch interception failed: ' + errStr(e));
    return false;
  }
}

// #601: a right-click on a short selection opens the host's HTML menu instead of
// Writer's popup. Suppress that popup up front. Opening it and closing it with a
// synthetic Escape left Qt's popup state behind: the next right press moved the
// caret and dropped the selection. The host shows its menu only when this same
// predicate held, so exactly one of the two menus opens.
let hostContextMenu = { enabled: false, maxLength: 0 };
let contextMenuInterceptor = null;

// 光标（或选区）落在哪一条 redline 上——工具条「接受/拒绝当前」用。compareRegionStarts(A,B)>0 表示
// A 在 B 前，==0 表示重合。返回 { hit, touches, after }，条目为 { index, identifier, type, author }：
// - hit：严格相交——折叠光标严格在修订内部，或选区与修订有非零长度的重叠（第一条）。
// - hits：选区严格相交的全部修订，按文档顺序，含整张落在选区里的表格内的（dev-board#2257）；折叠光标只有 hit 一条。
// - touches：只在端点贴合的全部修订（光标在修订起点/终点、零宽修订上、段落标记删除的接缝处），按文档顺序。
//   dev-board#2253 审查：贴合不算「在光标处」，P4 行首按「拒绝」会撤掉 P3 末尾别人的段落标记删除。
// - after：光标往后的第一个修订（#1287，含表格锚点跨 story 兜底）。
// 怎么用见 resolve_revision_at_cursor。
function revisionIndexAtCursor() {
  const found = { hit: null, hits: [], touches: [], after: null };
  try {
    const vc = ctrl.getViewCursor();
    const cells = selectedCellBox();
    const text = cells ? null : vc.getText();   // throws while cells are selected
    const start = vc.getStart(), end = vc.getEnd(), range = !!cells || !vc.isCollapsed();
    const en = xModel.getRedlines().createEnumeration();
    let index = 0;
    const entry = function (r) {
      const e = { index: index, identifier: '', type: '', author: '' };
      try { e.identifier = String(r.getPropertyValue('RedlineIdentifier') || ''); } catch (ignored) {}
      try { e.type = String(r.getPropertyValue('RedlineType') || ''); e.author = String(r.getPropertyValue('RedlineAuthor') || ''); } catch (ignored) {}
      return e;
    };
    const hit = function (r) { const e = entry(r); if (!found.hit) found.hit = e; found.hits.push(e); };
    while (en.hasMoreElements()) {
      const r = en.nextElement();
      try {
        let rs = r.getPropertyValue('RedlineStart'), re = r.getPropertyValue('RedlineEnd');
        if (!rs || !re) { index++; continue; }
        if (cells) { if (inCellBox(rs, cells)) hit(r); index++; continue; }
        // UNO may return the redline endpoints in reverse order (r5).
        if (text.compareRegionStarts(rs, re) < 0) { const tmp = rs; rs = re; re = tmp; }
        // 严格相交：start 在 re 之前，且 rs 在 end 之前；折叠光标（start==end）即严格在内部。
        if (text.compareRegionStarts(start, re) > 0 && text.compareRegionStarts(rs, end) > 0) {
          hit(r);
          if (!range) return found;
          index++; continue;
        }
        // 端点贴合：区间相交但不严格（含零宽修订与零宽光标重合）。
        if (text.compareRegionStarts(start, re) >= 0 && text.compareRegionStarts(rs, end) >= 0) found.touches.push(entry(r));
        else if (!found.after && text.compareRegionStarts(end, rs) > 0) found.after = entry(r);
      } catch (crossStory) {
        if (range && !cells && tableInRange(r, text, start, end)) hit(r);
        else if (!found.after) {
          try {
            const body = xModel.getText();
            const vcTable = vc.getPropertyValue && vc.getPropertyValue('TextTable');
            const rs = r.getPropertyValue('RedlineStart');
            const rTable = rs && rs.getPropertyValue && rs.getPropertyValue('TextTable');
            const vcAnchor = vcTable ? vcTable.getAnchor().getEnd() : end;
            const rAnchor = rTable ? rTable.getAnchor().getStart() : rs;
            if (rAnchor && body.compareRegionStarts(vcAnchor, rAnchor) >= 0) found.after = entry(r);
          } catch (ignored) {}
        }
      }
      index++;
    }
  } catch (e) {}
  return found;
}
// The selected table cells ({ table, top, bottom, left, right }), or null when the selection is not a set of cells.
function selectedCellBox() {
  if (!tableCellSelection()) return null;
  let sel = null, table = null;
  try {
    sel = ctrl.getSelection(); table = ctrl.getViewCursor().getPropertyValue('TextTable');
    const ends = String(sel.getRangeName()).split(':'), a = parseCellRef(ends[0]), b = parseCellRef(ends[ends.length - 1]);
    return a && b ? { table: String(table.getName()), top: Math.min(a.row, b.row), bottom: Math.max(a.row, b.row), left: Math.min(a.col, b.col), right: Math.max(a.col, b.col) } : null;
  } catch (e) { return null; } finally { releaseUno(sel, table); }
}
function inCellBox(at, box) {
  let table = null, cell = null;
  try {
    table = at.getPropertyValue('TextTable'); cell = at.getPropertyValue('Cell');
    if (!table || !cell || String(table.getName()) !== box.table) return false;
    const c = parseCellRef(cell.getPropertyValue('CellName'));
    return !!c && c.row >= box.top && c.row <= box.bottom && c.col >= box.left && c.col <= box.right;
  } catch (e) { return false; } finally { releaseUno(table, cell); }
}
// Is redline `r` inside a table that lies whole in start..end of `text` (a table inside a table included)?
function tableInRange(r, text, start, end) {
  let at = null, table = null;
  try { at = r.getPropertyValue('RedlineStart'); } catch (e) { return false; }
  try {
    for (let depth = 0; depth < 10; depth++) {
      table = at.getPropertyValue('TextTable');
      if (!table) return false;
      const outer = table.getAnchor();
      releaseUno(at, table); table = null; at = outer;
      try { return text.compareRegionStarts(start, at) >= 0 && text.compareRegionEnds(at, end) >= 0; }
      catch (deeper) { /* a table in a cell: go on from its own anchor */ }
    }
    return false;
  } catch (e) { return false; } finally { releaseUno(at, table); }
}
// dev-board#2253: what the last at-cursor press selected (token) and the state it left behind in the user's view: the
// caret range and the top of the undo stack. The next press confirms that change only while all three are unchanged
// and the document is the same; a click, an edit, an undo or another document drops it. One-shot.
// The undo top alone misses an edit once the stack is full (depth and title stay the same), so the redline count is
// compared too (review r3). The record is action-agnostic: Accept on press 1 then Reject on press 2 rejects that change.
let atCursorPending = null;
function atCursorToken(e) { return e.identifier || 'index:' + e.index; }
// Review r3 M2: author names that are not a person, so equality with humanAuthor proves nothing (a colleague who
// reviewed in local mode, and pre-D8 documents, sign the same placeholder). Same list as PLACEHOLDER_AUTHOR_NAMES in
// src/utils/editorAuthor.js (the worker cannot import it; tests/toolbar/revision-resolve-toolbar.test.mjs keeps them
// equal), plus the engine's own empty-author fallback (zh-CN 未知作者, en-US Unknown Author).
const NOT_A_PERSON_AUTHORS = ['本机用户', '本機用戶', 'Local user', 'ローカルユーザー', '로컬 사용자', 'ผู้ใช้ในเครื่อง',
  'Pengguna tempatan', 'Pengguna lokal', 'Người dùng cục bộ', 'Utilisateur local',
  'Lokaler Benutzer', 'Usuario local', 'Usuário local', 'Utente locale',
  'Локальный пользователь', 'Τοπικός χρήστης', 'Yerel kullanıcı', 'Lokale gebruiker',
  'स्थानीय उपयोगकर्ता', 'مستخدم محلي', '未知作者', 'Unknown Author'];
function isOwnRevisionAuthor(author, me) {
  const name = String(me == null ? '' : me).trim();
  return !!name && NOT_A_PERSON_AUTHORS.indexOf(name) < 0 && String(author == null ? '' : author).trim() === name;
}
function atCursorState() {
  const vc = ctrl.getViewCursor();
  return { model: xModel, text: vc.getText(), start: vc.getStart(), end: vc.getEnd(), undo: topUndoEntry(xModel.getUndoManager(), 'undo'), redlines: countRedlines() };
}
function atCursorStateUnchanged(a) {
  try {
    const b = atCursorState();
    return a.model === b.model && sameUndoEntry(a.undo, b.undo) && a.redlines === b.redlines
      && a.text.compareRegionStarts(a.start, b.start) === 0 && a.text.compareRegionStarts(a.end, b.end) === 0;
  } catch (e) { return false; }
}
function selectionTouchesDeletion(vc) {
  const text = vc.getText(), start = vc.getStart(), end = vc.getEnd();
  const e = xModel.getRedlines().createEnumeration();
  while (e.hasMoreElements()) {
    const r = e.nextElement();
    try {
      if (String(r.getPropertyValue('RedlineType')) !== 'Delete') continue;
      // compareRegion*(a, b) > 0 means a is before b; ranges in other texts throw.
      if (text.compareRegionStarts(r.getPropertyValue('RedlineStart'), end) > 0
        && text.compareRegionStarts(start, r.getPropertyValue('RedlineEnd')) > 0) return true;
    } catch (ignored) {}
  }
  return false;
}
function hostHandlesContextMenu() {
  if (!hostContextMenu.enabled || !contextMenuInterceptor || contextMenuInterceptor.controller !== ctrl || !isWriterDoc()) return false;
  try {
    const vc = ctrl.getViewCursor();
    const length = String(vc.getString() || '').length;
    if (!length || length > hostContextMenu.maxLength) return false;
    // Inline markup keeps deleted text in the selection while the host reads the
    // final text; such a selection keeps Writer's accept/reject menu.
    return revisionViewState().mode !== 'all' || layoutHidesChanges() || !selectionTouchesDeletion(vc);
  } catch (e) { return false; }
}
// dev-board#2538: is a mouse button held on the document right now, as Writer itself sees it? readSelectionCaretRects
// moves the view cursor; run between Writer's handling of a press and its release it turns the drag into a click
// (Format Painter then paints only the paragraph format; a plain drag loses its selection). The guest only sends that
// read with no button down, but the message can reach this thread after Writer has already handled the next press
// (a slow or busy machine). The click handler runs inside Writer's own press/release handling, so it is in order.
let mouseHeld = false;
let mouseClickHandler = null;
function installMouseClickTracking(controller) {
  const previous = mouseClickHandler;
  if (previous && previous.controller === controller) return;
  mouseClickHandler = null;
  mouseHeld = false;
  if (previous) { try { previous.controller.removeMouseClickHandler(previous.handler); } catch (e) {} }
  try {
    const handler = zetajs.unoObject([css.awt.XMouseClickHandler], {
      mousePressed() { mouseHeld = true; return false; },
      mouseReleased() { mouseHeld = false; return false; },
      disposing() {},
    });
    controller.addMouseClickHandler(handler);
    mouseClickHandler = { controller: controller, handler: handler };
  } catch (e) { log('鼠标按键跟踪安装失败 / mouse click tracking failed: ' + errStr(e)); }
}

function installContextMenuInterceptor(controller) {
  installMouseClickTracking(controller);
  const previous = contextMenuInterceptor;
  if (previous && previous.controller === controller) return;
  contextMenuInterceptor = null;
  if (previous) { try { previous.controller.releaseContextMenuInterceptor(previous.interceptor); } catch (e) {} }
  try {
    const action = css.ui.ContextMenuInterceptorAction;
    const interceptor = zetajs.unoObject([css.ui.XContextMenuInterceptor], {
      notifyContextMenuExecute() { return hostHandlesContextMenu() ? action.CANCELLED : action.IGNORED; },
    });
    controller.registerContextMenuInterceptor(interceptor);
    contextMenuInterceptor = { controller: controller, interceptor: interceptor };
  } catch (e) { log('右键菜单拦截安装失败 / context menu interception failed: ' + errStr(e)); }
}

// ---- boot: open a fresh BLANK Writer doc ----------------------------------
// Production: a brand-new / empty document must show a clean blank page (the
// host loads real bytes via load_document when the file has content). We do NOT
// seed scaffolding text here — earlier dev-prototype seed text would otherwise
// show through whenever a real load was skipped/failed, looking like the editor
// loaded the wrong content.
// 备胎引擎开机时的空白文档；warm_engine 只在它还挂着时运行，换上真文档后一律跳过。
let bootBlankModel = null;
function bootDoc(initialDocument = false) {
  context = zetajs.getUnoComponentContext();
  desktop = css.frame.Desktop.create(context);
  // dev-board#2363：宿主主题在 boot 时就带进来（zetaOfficeBoot 的 appTheme），
  // 第一个文档开窗前先写好 AppBackground / DocColor，免得先露一帧 LO 默认灰底，
  // 等 ready 后的 set_app_theme 才换色。此时还没有 ctrl，paintViewFrame 与重画直接跳过。
  if (self.__awdAppTheme === 'dark' || self.__awdAppTheme === 'light') {
    const r = EXEC.set_app_theme({ mode: self.__awdAppTheme });
    if (!r.success) log('boot theme: ' + r.message);
  }
  // The relay is usable without a model. A cold file loads directly through the
  // normal load_document path; ui_ready belongs to that successful first model.
  if (initialDocument) { log('等待首个真实文档 / waiting for first document'); return; }
  xModel = loadOfficeComponent('private:factory/swriter', '_default', 0, []);
  bootBlankModel = xModel;
  ctrl = xModel.getCurrentController();
  installReviewCommentInterceptor(ctrl);
  installContextMenuInterceptor(ctrl);
  ensureFullScreen();
  // RFC v2: revisions default ON — every edit (AI or typed) lands as a tracked
  // change the lawyer can accept/reject. Set once here (and on retarget) instead
  // of per-command, so no edit path can slip through untracked.
  try { xModel.setPropertyValue('RecordChanges', true); } catch {}
  resetRevisionView();

  installKeyHandler();
  try { installModifyListener(xModel); } catch (e) { log('XModifyListener 安装失败 / install failed: ' + errStr(e)); }
  try { installSelectionListener(ctrl); } catch (e) { log('XSelectionChangeListener 安装失败 / install failed: ' + errStr(e)); }
  if (!HOUSE_DEFAULT_PROFILE) log('house-default.js 未载入（Module.uno_scripts 缺项？）：样式画像退到 worker 内硬兜底值，不再是单源');
  post('ui_ready');
  log('空白文档就绪 swriter / blank doc ready');
  try { const loc = readConfigLocale(); log('UI locale 诊断 / config: ' + JSON.stringify(loc)); } catch (e) { log('UI locale 诊断失败: ' + errStr(e)); }
}

// ---- probe 1: 中文 IME diagnostics --------------------------------------
// XKeyHandler reports physical key events. The OPEN QUESTION (#39) is whether
// IME *composition* (candidate selection -> commit) reaches the canvas at all,
// or is swallowed by Qt/emscripten. The main thread also logs DOM
// compositionstart/update/end on the canvas; compare the two streams.
function installKeyHandler() {
  const handler = zetajs.unoObject([css.awt.XKeyHandler], {
    keyPressed(e) { post('key', { phase: 'pressed', code: e.KeyCode, ch: e.KeyChar }); return false; },
    keyReleased(e) { post('key', { phase: 'released', code: e.KeyCode, ch: e.KeyChar }); return false; }
  });
  ctrl.addKeyHandler(handler);  // VERIFY: addKeyHandler (NOT addKeyListener)
  log('XKeyHandler 已装 / installed — 打中文看 key 日志（IME 合成可能绕过 XKeyHandler，这正是要验证的）');
}

// ---- autosave: forward document modify events to the editor page ---------
// 导出期间抑制 modified 上报：storeToURL 会把文档标成已修改，见 export_document。
let exportInFlight = false;

// XModifyBroadcaster fires `modified` on every document change regardless of
// origin (canvas typing, IME overlay commit, AI agent command) — the one seam
// that sees them all. The editor page throttles and relays the signal to the
// host, which debounce-saves (LibreOfficeEditor.autoSave). isModified() filters
// out the broadcast a later setModified(false) would emit.
// 批量命令期间摘下/装回的把手（见 suspendModifyListener）。
let modifyListener = null;
// 当前（内联视图的）段落索引是否仍与正文逐字一致：各段文字以换行拼接 == 正文整体文字。
// 一次取正文 + 每段一次 getString（150 页 ~100 ms，远小于重建索引的 ~550 ms）；表格等非段落内容会对不上，按「不一致」处理。
function indexStillMatchesBody() {
  if (!paraIndex.ranges || paraIndex.model !== xModel || paraIndex.viewMode !== 'all') return false;
  const body = String(xModel.getText().getString() || '');
  let joined = '';
  for (let i = 0; i < paraIndex.ranges.length; i++) { if (i) joined += '\n'; joined += String(paraIndex.ranges[i].getString() || ''); }
  return joined === body;
}
function installModifyListener(model) {
  const listener = zetajs.unoObject([css.util.XModifyListener], {
    // exportInFlight：storeToURL 自己会把文档标成 modified（见 export_document）。
    // 不挡掉的话每次自动保存都会引出一次 modified，宿主据此再排一次保存——
    // 实测形成每 3 秒一轮的「保存→modified→保存」死循环，整份 docx 反复上传，
    // 且 export 是全文档同步序列化，会周期性冻住 Qt 事件循环。
    // 台账 B11：窗口/侧栏改尺寸时引擎重排版面，也会广播一次 modified——正文一个字都没变。这种事件
    // 不该丢段落索引（150 页重建 ~550 ms，正好压在律师接着打的字上）。判据看正文本身而不是 modified
    // 标志：没有命令在途时，只有「索引里各段的字拼起来与正文逐字相同」才保留索引；分段、合并、粘贴多段、
    // 拖放移动等任何结构或文字变化都对不上，照常作废。读不准一律作废。
    modified() {
      let keep = false;
      // dev-board#2131：Writer 排版（跳转后在空闲时排远处页面）也会广播 modified，正文一个字没变、
      // 文档也没被标成已修改（真编辑一定先把 isModified 置 true 再广播）。这种广播若照旧作废索引，
      // reviewRevision 就会无故前进，修订面板的接受/拒绝、行内补全会被当成「文档已变化」拒掉。
      // 所以在途只有读命令（白名单）或没有命令时：未修改 = 没有编辑，保留；已修改再按正文比对。
      // 在途有写命令（或认不出的命令）照旧立即作废。isModified 本来就要读（下面决定是否上报），不多花一次调用。
      if (exportInFlight || viewChangeInFlight) { invalidateParaIndex(); return; } // 视图切换/导出：原样作废（只读失效），不上报
      if (impressQuietKeys) return; // a click-only PPT text edit handling navigation keys or Esc (see postNativeKeys)
      let modifiedNow = true;
      try { modifiedNow = !!model.isModified(); } catch (e) { modifiedNow = true; }
      try { keep = onlyReadsInFlight() && (!modifiedNow || indexStillMatchesBody()); } catch (e) { keep = false; }
      if (!keep) invalidateParaIndex();
      if (modifiedNow) { editGen++; post('modified'); }
    },
    disposing() {},
  });
  model.addModifyListener(listener);
  modifyListener = listener;
  log('XModifyListener 已装 / installed — 文档修改将上报宿主触发自动保存');
}
// 真机实测（150 页夹具）：只要装着 JS 实现的 XModifyListener，引擎每次文档写入
// （一条 setPropertyValue / 一条 setString）都要回调进 JS 一次，一次约 35ms——
// 回调本身的成本，与回调体做什么无关（空函数体同样 35ms）；摘掉监听器后同一条
// 写入 0.1ms。全文格式化 920 段 x 2 次批写 = 1840 次回调 = 60s+ 就是这么来的。
// 批量命令（lockModel 期间）把监听器摘下，结束装回并补发一次 modified——宿主只
// 需要「文档改过了」这一个信号，不需要逐条。计数嵌套：batchBreak 会解锁再上锁。
let modifySuspended = 0;
function suspendModifyListener() {
  if (modifySuspended++ > 0 || !modifyListener) return;
  try { xModel.removeModifyListener(modifyListener); } catch (e) {}
}
function resumeModifyListener() {
  if (modifySuspended <= 0) { modifySuspended = 0; return; }
  if (--modifySuspended > 0 || !modifyListener) return;
  try { xModel.addModifyListener(modifyListener); } catch (e) {}
  invalidateParaIndex();
  editGen++; // the batch may have changed the document while the listener was off
  try { if (!exportInFlight && xModel.isModified()) post('modified'); } catch (e) {}
}

// ---- 自建工具栏：选区变化上报 -------------------------------------------
// 工具栏的激活态（B 是否高亮、当前字体字号样式对齐）必须跟着光标走，而 LO 不会
// 主动把「选区变了」推出来。装在 controller 上（XSelectionSupplier），每次触发
// 就给宿主发一个信号，宿主据此重读 get_ui_state。
//
// **这条通道只覆盖「选区」类变化**：真机实测扩选/全选/选中段落每次都触发，但
// **纯光标移动（塌陷选区左右挪）基本不触发**。所以编辑器页还会在画布 mouseup
// 和覆盖层转发控制键之后各补一发——两路合起来才盖得住用户的实际操作。
let suppressSelectionEvent = false;
function installSelectionListener(controller) {
  const listener = zetajs.unoObject([css.view.XSelectionChangeListener], {
    selectionChanged() {
      // clicking outside the text being edited ends the edit; checked after the engine has finished the click
      if (impressEditSaved && typeof setTimeout === 'function') setTimeout(function () { try { impressEditEnded(); } catch (e) {} }, 0);
      // a click on another cell ends a cell edit even when it changed nothing (no 'modified' then, dev-board#2825)
      // (and the input followed for it is dropped once the edit has ended, dev-board#2825 r2)
      if ((calcCellEditReported || calcEditInput) && typeof setTimeout === 'function') setTimeout(function () { try { reportCalcCellEdit(); } catch (e) {} }, 0);
      if (suppressSelectionEvent) return;
      try { post('sel_changed'); } catch (e) { /* ignore */ }
    },
    disposing() {},
  });
  controller.addSelectionChangeListener(listener);
  log('XSelectionChangeListener 已装 / installed — 选区变化将上报宿主刷新工具栏');
}

// ---- probe 2: selection via UNO (model-native, NO text offset) -----------
function testSelection() {
  try {
    const sel = ctrl.getSelection();   // XSelectionSupplier -> usually an XIndexAccess of text ranges
    const out = [];
    if (sel && typeof sel.getCount === 'function') {
      for (let i = 0; i < sel.getCount(); i++) out.push(sel.getByIndex(i).getString());
    } else if (sel && typeof sel.getString === 'function') {
      out.push(sel.getString());
    }
    log('选区 / selection [' + out.length + ']: ' + JSON.stringify(out));
  } catch (e) { log('selection ERROR: ' + errStr(e)); }
}

// ---- probe 3: tracked change (redline) via model-native search -----------
// This is the RFC v2 thesis in code: replace text found by XSearchable
// (createSearchDescriptor + findFirst/findNext) — NOT by plain-text offset —
// with RecordChanges ON, so every edit lands as a tracked change.
function testRedline() {
  try {
    xModel.setPropertyValue('RecordChanges', true);  // RFC: revisions should default ON
    log('RecordChanges = ' + xModel.getPropertyValue('RecordChanges'));
    const sd = xModel.createSearchDescriptor();
    sd.setSearchString('LibreOffice');
    let hit = xModel.findFirst(sd), n = 0;
    while (hit !== null && n < 100) {
      hit.setString('LibreOffice〔AI 修订 / redline〕');
      hit = xModel.findNext(hit, sd);
      n++;
    }
    log('redline: 经 findFirst/findNext 替换 ' + n + ' 处 / replaced ' + n
      + ' match(es). 看 canvas 是否出现修订标记 / check canvas for tracked-change marks.');
  } catch (e) { log('redline ERROR: ' + errStr(e)); }
}

// ---- probe 4: performance — generate N pages and time it -----------------
function testPerf(pages) {
  try {
    const t0 = performance.now();
    const xText = xModel.getText();
    const cur = xText.createTextCursor();
    for (let p = 0; p < pages; p++) {
      for (let l = 0; l < 28; l++) {
        xText.insertString(cur,
          '第' + (p + 1) + '页 第' + (l + 1) + '行 合同条款示例 / contract clause sample line.\n', false);
      }
      try { cur.setPropertyValue('BreakType', css.style.BreakType.PAGE_AFTER); } catch {}  // VERIFY enum
    }
    const ms = Math.round(performance.now() - t0);
    log('perf/generate: ' + pages + ' 页耗时 ' + ms + ' ms（仅写入；渲染/滚动流畅度需肉眼）');
  } catch (e) { log('perf ERROR: ' + errStr(e)); }
}

// ---- probe 5: insert CJK via UNO (NO IME) --------------------------------
// Separates two questions that "can't type Chinese" conflates:
//   (a) can LibreOffice WASM store + RENDER Chinese?  (this probe)
//   (b) can you TYPE Chinese via the system IME?      (Qt5-WASM input path)
// Qt-for-WebAssembly (Qt5) has little/no IME support upstream, so (b) likely
// fails. If THIS probe makes 中文 appear on the canvas, then the migration's
// IME answer is a custom JS-composition -> UNO-insert bridge (we control UNO),
// not Qt's input. If Chinese shows as boxes/tofu, it's a deeper font problem.
function testInsertText(text) {
  try {
    const t = text || '中文渲染测试 中華人民共和國 ABC 123';
    let vc = null;
    try { vc = ctrl.getViewCursor(); } catch {}
    // 写光标要用光标自己的 XText（dev-board#627）：正文 XText 写不了单元格里的光标。
    const xText = vc ? vc.getText() : xModel.getText();
    if (vc) {
      // NOT setString(): that REPLACES the cursor's range and leaves the inserted
      // text SELECTED, so the next insert overwrites it (reported bug). Use
      // insertString(range, str, bAbsorb=false): inserts at the cursor and leaves
      // the cursor collapsed AFTER the text, so consecutive inserts append and
      // nothing stays selected. collapseToEnd() first clears any prior selection
      // (e.g. from a click-drag) so we append rather than overwrite.
      try { vc.collapseToEnd(); } catch (e) {}
      xText.insertString(vc, t, false);
      try { vc.collapseToEnd(); } catch (e) {}
      log('inserttext: 经 UNO insertString 在光标处插入「' + t + '」(追加、不选中)。');
    } else {
      xText.insertString(xText.getEnd(), '\n' + t, false);
      log('inserttext: 经 UNO XText.insertString 追加「' + t + '」(无 ViewCursor 回退)。');
    }
  } catch (e) { log('inserttext ERROR: ' + errStr(e)); }
}

// ---- 脚注/尾注 helper --------------------------------------------------------
// com.sun.star.text.Footnote 服务同时承载脚注与尾注——由 IsEndnote 属性区分
// （常见 LO/OOo 宏写法）；该服务本身实现 XText，footnote.setString() 直接写
// 注释正文。锚点插在光标处，可选 anchorId 复用既有 anchorRange() 精确定位。
function insertFootnoteImpl(p, isEndnote) {
  if (!isWriterDoc()) return tableFail(NOT_TEXT_DOC_MSG);
  const text = p && p.text != null ? String(p.text) : '';
  if (!text) return tableFail((isEndnote ? 'insert_endnote' : 'insert_footnote') + ' requires {text}');
  const anchorId = p && p.anchor ? String(p.anchor) : '';
  const vc = ctrl.getViewCursor();
  if (anchorId) {
    const r = anchorRange(anchorId);
    if (!r) return tableFail('anchor not found: ' + anchorId);
    try { vc.gotoRange(r.getEnd(), false); } catch (e) { return tableFail('无法定位锚点: ' + errStr(e)); }
  } else {
    vc.collapseToEnd();
  }
  let note;
  try {
    note = xModel.createInstance('com.sun.star.text.Footnote');
  } catch (e) { return tableFail('创建' + (isEndnote ? '尾注' : '脚注') + '失败: ' + errStr(e)); }
  if (isEndnote) {
    try { note.setPropertyValue('IsEndnote', true); }
    catch (e) { return tableFail('引擎不支持尾注（IsEndnote 属性设置失败）: ' + errStr(e)); }
  }
  try {
    vc.getText().insertTextContent(vc, note, false);
    note.setString(text);
  } catch (e) { return tableFail('插入' + (isEndnote ? '尾注' : '脚注') + '失败: ' + errStr(e)); }
  try { vc.collapseToEnd(); } catch (e) {}
  let label = '';
  try { label = String(note.getLabel() || ''); } catch (e) {}
  return { success: true, text: text, label: label, endnote: !!isEndnote, anchor: anchorId || null };
}

// ==========================================================================
// Editor executor command contract (Epic #43 task ④, worker side).
// Implements the SAME editor-agnostic actions that the agent command pipeline
// dispatches, via UNO — so frontend/src/composables/useLibreOfficeBridge.js can
// drive LibreOffice with the backend's existing commands. Each handler returns a
// plain result object; the dispatcher posts {cmd:'result', reqId, result} back.
// [verified] handlers use the Phase 0-proven primitives; [todo] are stubs.
// ---- 长命令的分批 / 进度 / 取消（dev-board#108 G2）------------------------------
// office 线程是单事件循环：一条 20s 的 find_replace 会把后面所有命令（自动保存的
// export、IME 的 ui_command）全排队，宿主也只能干等。批量命令每处理一批就
// post 一次 progress 并 await 一个宏任务，让排队的命令和宿主的 cancel 有机会
// 插进来。取消是协作式的：宿主 executeCommand('cancel', {reqId}) 置位，批间检查。
// 批间别的命令可能切换修订作者（用户 IME 输入署用户名），所以每批开头重新
// 设回本命令的作者。
const CANCELLED = Object.create(null);   // reqId -> true（命令结束时无条件删）
const INFLIGHT = Object.create(null);    // reqId -> action（只对在飞命令置 cancel，已结束的不留痕）
// 不改文档的读命令，显式白名单（dev-board#2131）：只有在途命令全在这里面，modified 监听器才按正文比对
// 决定是否保留段落索引。不在名单里的一律按写命令对待（保持原来「在途即作废」）。加名字前先确认它不写模型。
const READ_ONLY_ACTIONS = new Set([
  'get_review_layout', 'get_comment_shading', 'get_review_context', 'list_revisions', 'list_comments', 'goto_comment', 'goto_revision',
  'get_cursor_rect', 'get_cursor_context', 'get_selection', 'get_view_position', 'get_outline', 'get_paragraph',
  'get_document_text', 'get_doc_kind', 'get_engine_heap', 'get_ui_state', 'get_opened_revisions',
]);
function onlyReadsInFlight() {
  for (const id in INFLIGHT) if (!READ_ONLY_ACTIONS.has(INFLIGHT[id])) return false;
  return true;
}
function yieldMacrotask() { return new Promise(function (r) { setTimeout(r, 0); }); }
// dev-board#2169: sliced review reads (list_revisions sliced) yield this often; a superseded read says so by code.
const REVIEW_READ_SLICE_MS = 40;
const REVIEW_READ_SUPERSEDED = 'REVIEW_READ_SUPERSEDED';
READ_ONLY_ACTIONS.add('get_office_features');
function postProgress(p, done, total) { if (p && p.__reqId) post('progress', { reqId: p.__reqId, done: done, total: total }); }
// 批量改稿期间锁住控制器与动作锁：否则每一条修订 / 每一个属性写入都让 Writer
// 重排版+重绘一次，150 命中实测每处 130-200ms 大头在这里，不在 LCS。锁在一批之内，
// 批间解开让视图刷一次、让排队的 export 能正常序列化。
// 锁之外更大的头是 XModifyListener 的逐条回调（每条写入 35ms，见
// suspendModifyListener），一并摘下。
// 深度计数：batchBreak 取消返回时已经解过一次锁，调用方的 finally 再解一次不能
// 让 removeActionLock/unlockControllers 下溢（否则 hasControllersLocked 余生恒 true）。
let modelLockDepth = 0;
function lockModel() {
  if (modelLockDepth++ > 0) return;
  try { xModel.lockControllers(); } catch (e) {}
  try { xModel.addActionLock(); } catch (e) {}
  suspendModifyListener();
}
function unlockModel() {
  if (modelLockDepth <= 0) { modelLockDepth = 0; return; }
  if (--modelLockDepth > 0) return;
  resumeModifyListener();
  try { xModel.removeActionLock(); } catch (e) {}
  try { xModel.unlockControllers(); } catch (e) {}
}
// ---- find_replace 的原生快路径 ------------------------------------------------
// 逐命中 setString 在 150 页上每处 90-130ms（JS 往返 + 监听器回调），150 命中 15-20s；
// 引擎自己的 XReplaceable.replaceAll 一次调用 150 命中 160ms，且 RecordChanges 开着
// 时同样按命中各记一条删除+一条插入修订。为了保住 PR#188 的字符级颗粒度
//（我爱你→我恨你 只删"爱"加"恨"），先把 findText/replaceText 的公共前后缀掐掉，
// 用正则 (?<=前缀)中段(?=后缀) 只替换差异中段。引擎不接受零宽匹配（纯插入，
// 如 验收后→验收合格后），这种回退到逐命中路径（分批 + 进度 + 取消）。
// 差异不止一块（见 replaceAllIsSingleBlock）的调用方在进来之前就已分流到逐命中路径，
// 这里只会收到「中段就是唯一差异」的替换。返回 {n} 或 null（= 走回退路径）。
function regexEscape(s) { return String(s).replace(/[.*+?^${}()|[\]\\]/g, '\\$&'); }
function replaceEscape(s) { return String(s).replace(/\\/g, '\\\\').replace(/&/g, '\\&').replace(/\$/g, '\\$'); }
function nativeTrackedReplaceAll(findText, replaceText, matchCase) {
  if (!findText || findText === replaceText) return null;
  if (/[\r\n]/.test(findText) || /[\r\n]/.test(replaceText)) return null;
  const oLen = findText.length, nLen = replaceText.length;
  // Trim the unchanged head/tail with minimalEdits so a figure is replaced as a
  // whole token (Q23: 70% → 30% keeps 删 70% 插 30%, not 删 7 插 3 before 0%).
  // Callers only take this path when minimalEdits is a single block.
  const block = minimalEdits(findText, replaceText)[0];
  if (!block) return null;
  let pre = block.start;
  let suf = oLen - block.start - block.delLen;
  // 代理对不能从中间掐开
  const bad = function (str, at) { const c = str.charCodeAt(at); return c >= 0xD800 && c <= 0xDFFF; };
  if ((pre > 0 && (bad(findText, pre - 1) || bad(replaceText, pre - 1))) ||
      (suf > 0 && (bad(findText, oLen - suf) || bad(replaceText, nLen - suf)))) { pre = 0; suf = 0; }
  const oMid = findText.slice(pre, oLen - suf), nMid = replaceText.slice(pre, nLen - suf);
  if (!oMid) return null; // 纯插入：零宽匹配引擎不认
  let pattern = regexEscape(oMid);
  if (pre > 0) pattern = '(?<=' + regexEscape(findText.slice(0, pre)) + ')' + pattern;
  if (suf > 0) pattern = pattern + '(?=' + regexEscape(findText.slice(oLen - suf)) + ')';
  try {
    const rd = xModel.createReplaceDescriptor();
    rd.setPropertyValue('SearchRegularExpression', true);
    try { rd.setPropertyValue('SearchCaseSensitive', !!matchCase); } catch (e) {}
    rd.setSearchString(pattern);
    rd.setReplaceString(replaceEscape(nMid));
    const n = xModel.replaceAll(rd);
    // 拟人：结束时视图停在第一处改动（新中段非空时按新文本找；删除型改动找不到
    // 就不动视图）
    if (nMid) {
      try {
        const sd = xModel.createSearchDescriptor();
        sd.setPropertyValue('SearchRegularExpression', true);
        try { sd.setPropertyValue('SearchCaseSensitive', !!matchCase); } catch (e) {}
        let look = regexEscape(nMid);
        if (pre > 0) look = '(?<=' + regexEscape(findText.slice(0, pre)) + ')' + look;
        if (suf > 0) look = look + '(?=' + regexEscape(findText.slice(oLen - suf)) + ')';
        sd.setSearchString(look);
        const first = xModel.findFirst(sd);
        if (first !== null) selectVisibly(first);
      } catch (e) {}
    }
    return { n: Number(n) || 0 };
  } catch (e) {
    log('find_replace 原生 replaceAll 失败，回退逐命中: ' + errStr(e));
    return null;
  }
}
// 批间让路：返回 true = 已被取消，调用方应停下并返回 {cancelled:true}。
// 调用方在批内持有 lockModel()；这里先解锁再让路，回来再上锁。
async function batchBreak(p, done, total) {
  unlockModel();
  postProgress(p, done, total);
  if (slicedPlace && !atPlace(slicedPlace)) { try { goToPlace(slicedPlace); } catch (e) {} }
  await yieldMacrotask();
  if (slicedPlace) holdSlicedPlace();   // the user may have clicked somewhere else
  if (p && p.__reqId && CANCELLED[p.__reqId]) return true;
  try { setRedlineAuthor(p && p.__agent ? agentAuthor(p) : humanAuthor); } catch (e) {}
  lockModel();
  return false;
}

// 文档首节页面样式（edit_header_footer / set_page_setup 共用取法：把视图光标挪到
// 文档开头读 PageStyleName——内部名恒为英文如 'Standard'，不受 zh-CN 语言包影响）。
function currentPageStyle() {
  let styleName = '';
  try {
    const vc = ctrl.getViewCursor();
    const savedRange = vc.getStart();
    vc.gotoStart(false);
    styleName = String(vc.getPropertyValue('PageStyleName') || '');
    vc.gotoRange(savedRange, false);
  } catch (e) { return tableFail('无法定位页面样式: ' + errStr(e)); }
  if (!styleName) return tableFail('无法确定文档的页面样式');
  try { return { pageStyle: xModel.getStyleFamilies().getByName('PageStyles').getByName(styleName), styleName: styleName }; }
  catch (e) { return tableFail('读取页面样式失败: ' + errStr(e)); }
}
// 只刷指定的几个样式定义（insert_toc 只要 Contents Heading），失败不致命。
function applyProfileToStylesSafe(names) {
  try {
    const fam = xModel.getStyleFamilies().getByName('ParagraphStyles');
    names.forEach(function (name) {
      if (!fam.hasByName(name)) return;
      const st = fam.getByName(name);
      if (name === 'Contents Heading') {
        const ts = HOUSE.tocTitleSpec;
        applyHouseChar(st, { sizePt: ts.sizePt, bold: ts.bold });
        try { st.setPropertyValue('ParaAdjust', adjustEnum(ts.align)); } catch (e) {}
      }
    });
  } catch (e) {}
}

// ==========================================================================
// Writer's live controller view data contains the caret and visible area in
// twips. Model.getViewData() is a saved snapshot and may lag typing/scrolling.
// Locate the native editing child by its visible-area size, excluding rulers,
// scrollbars and the sidebar; retain the short window path between reads.
let caretWindowCache = null;
function readNativeCaretRect(frame, live, charHeightPt) {
  const values = typeof live === 'string' ? live.split(';').map(Number) : [];
  if (values.length < 9 || values.slice(0, 7).some(function (v) { return !isFinite(v); }) || values[2] <= 0) return null;
  const component = frame.getComponentWindow();
  // VCL window rectangles are physical pixels on Retina. Query one inch in
  // the same native window units instead of assuming a 96-dpi surface.
  const inch = component.convertPointToPixel({ X: 2540, Y: 2540 }, css.util.MeasureUnit.MM_100TH);
  if (!inch || !isFinite(inch.X) || inch.X <= 0) return null;
  const dpi = inch.X, scale = dpi / 1440 * values[2] / 100;
  const width = (values[5] - values[3]) * scale, height = (values[6] - values[4]) * scale;
  if (width <= 0 || height <= 0) return null;
  // The expected size is derived from twips through the live DPI, so its
  // rounding error against the window's own integer pixel size grows with the
  // device scale: a fixed +-2 **physical** pixel window stops matching the
  // editing child on a fractional-DPI display (Windows 125%/150%, Retina).
  // readNativeCaretRect then returns null and the IME box falls back to the
  // last click — that is what makes the candidate window and the preview bar
  // jump around (dev-board#725). Scale the tolerance with the DPI instead
  // (2px at 96dpi, 3 at 125%/150%, 5 at 2x) and keep it far below the gap to
  // any other window, so it still cannot match rulers, scrollbars or sidebar.
  const tol = Math.max(2, Math.ceil(2 * dpi / 96));
  const matches = function (r) { return Math.abs(r.Width - width) <= tol && Math.abs(r.Height - height) <= tol; };
  let path = caretWindowCache && caretWindowCache.model === xModel ? caretWindowCache.path : null;
  try { if (path && !matches(path[path.length - 1].getPosSize())) path = null; } catch (e) { path = null; }
  if (!path) {
    const queue = [{ window: component, path: [component] }];
    for (let count = 0; queue.length && count < 64; count++) {
      const node = queue.shift(), rect = node.window.getPosSize();
      if (matches(rect)) { path = node.path; break; }
      if (node.path.length >= 5) continue;
      try { const children = node.window.getWindows();
        for (let i = 0; i < children.length && queue.length < 64; i++) queue.push({ window: children[i], path: node.path.concat([children[i]]) });
      } catch (e) { /* Leaf windows have no children. */ }
    }
    if (!path) return null;
    caretWindowCache = { model: xModel, path: path };
  }
  let x = 0, y = 0;
  for (let i = 0; i < path.length; i++) { const r = path[i].getPosSize(); x += r.X; y += r.Y; }
  const container = frame.getContainerWindow().getPosSize();
  return { x: x + (values[0] - values[3]) * scale, y: y + (values[1] - values[4]) * scale,
    height: (Number(charHeightPt) || 12) * dpi / 72 * values[2] / 100,
    frameWidth: container.Width, frameHeight: container.Height,
    viewport: { x: x, y: y, width: width, height: height } };
}

let stashedDragSelection = null;
function readSelectionCaretRects(frame, vc, charHeightPt) {
  if (!vc || mouseHeld) return null;
  let selText = '';
  try { selText = vc.getString() || ''; } catch (e) { return null; }
  if (!selText || selText.length > 2000) return null;
  let text = null, s = null, e = null, curPos = null;
  try {
    text = vc.getText();
    s = text.createTextCursorByRange(vc.getStart());
    e = text.createTextCursorByRange(vc.getEnd());
    curPos = vc.getPosition();
  } catch (err) {
    return null;
  }
  let startRect = null, endRect = null, sPos = null, ePos = null;
  suppressSelectionEvent = true;
  try {
    vc.gotoRange(s, false);
    try { sPos = vc.getPosition(); } catch (err) {}
    startRect = readNativeCaretRect(frame, ctrl.getViewData(), charHeightPt);
    vc.gotoRange(e, false);
    try { ePos = vc.getPosition(); } catch (err) {}
    endRect = readNativeCaretRect(frame, ctrl.getViewData(), charHeightPt);
  } catch (err) {
    startRect = null;
    endRect = null;
  } finally {
    try {
      const backward = curPos && sPos && ePos
        && Math.hypot(curPos.X - sPos.X, curPos.Y - sPos.Y) < Math.hypot(curPos.X - ePos.X, curPos.Y - ePos.Y);
      if (backward) {
        vc.gotoRange(e, false);
        vc.gotoRange(s, true);
      } else {
        vc.gotoRange(s, false);
        vc.gotoRange(e, true);
      }
    } catch (err) {}
    suppressSelectionEvent = false;
  }
  if (!startRect || !endRect) return null;
  return { start: startRect, end: endRect };
}

function completionUnavailable(reason) {
  return { success: false, available: false, reason: reason, error: reason, message: reason };
}
function completionGuard() {
  if (!isWriterDoc()) return 'not-writer';
  // 内联「全部修订」视图下正文里混着被删的旧字，补全/审校的偏移与原文校验都会错位
  // ——所以这些动作只在最终文本语义下工作，平时由 runAgentCommandInMarginView 临时
  // 切过去。但**一条修订都没有**时，这个视图与最终文本没有任何区别，那条守卫也正
  // 因此整段跳过（dev-board#725）；这里要跟着放行，否则起草场景下补全与即时审校会
  // 一律回 inline-revisions。
  if (revisionViewState().mode === 'all' && hasAnyRedline()) return 'inline-revisions';
  return null;
}
function captureCompletion(radius) {
  completionSnapshot = null;
  const reason = completionGuard();
  if (reason) return completionUnavailable(reason);
  try {
    const vc = ctrl.getViewCursor();
    const selectedText = String(vc.getString() || '');
    const n = Math.max(1, Math.min(Number(radius) || 120, 200));
    const ctx = contextAround(vc, n);
    if (ctx.ctxErr) return completionUnavailable('unavailable-context');
    const paragraph = paragraphTextOf(vc);
    if (paragraph == null) return completionUnavailable('unavailable-context');
    const result = { success: true, available: !selectedText, before: ctx.before, after: ctx.after,
      paragraph: paragraph.slice(0, 300), selectedText: selectedText, hasSelection: !!selectedText, token: null };
    if (selectedText) result.reason = 'selection';
    const range = vc.getText().createTextCursorByRange(vc.getStart());
    range.gotoRange(vc.getEnd(), true);
    const token = 'completion_' + (++completionSeq);
    completionSnapshot = { token: token, model: xModel, range: range, radius: n,
      before: ctx.before, after: ctx.after, paragraph: paragraph, selectedText: selectedText };
    result.token = token;
    return result;
  } catch (e) { return completionUnavailable('unavailable-context'); }
}
// 校验与落字必须在同一条同步 worker 命令内完成。活 range + 原文双校验防止
// 同名前缀在别处出现、继续输入、换文档或迟到结果把内容落错位置。
function checkCompletion(token, snapshot) {
  const reason = completionGuard();
  if (reason) return completionUnavailable(reason);
  const snap = snapshot || completionSnapshot;
  if (!snap || !token || token !== snap.token || snap.model !== xModel) return completionUnavailable('stale');
  try {
    const vc = ctrl.getViewCursor();
    if (String(vc.getString() || '') !== snap.selectedText || !rangeStartsEqual(vc, snap.range)
      || !rangeStartsEqual(vc.getEnd(), snap.range.getEnd())) return completionUnavailable('stale');
    const ctx = contextAround(vc, snap.radius);
    if (ctx.ctxErr || ctx.before !== snap.before || ctx.after !== snap.after || paragraphTextOf(vc) !== snap.paragraph) {
      return completionUnavailable('stale');
    }
    return { success: true, cursor: vc, snapshot: snap };
  } catch (e) { return completionUnavailable('stale'); }
}
// Body paragraph scope is derived from the live range and final text, not the
// document title. Plain legal headings count even when no heading style exists.
function writingSectionOf(range) {
  try {
    const locator = locateRange(range, true);
    if (!locator || locator.paraKey < 0) return null;
    return withParaIndex(function (ix) {
      const index = locator.paraKey;
      if (index >= ix.total) return null;
      let appendix = '', heading = '', appendixSource = null, headingSource = null;
      for (let i = 0; i <= index; i++) {
        const paragraph = ix.ranges[i], rawText = String(paragraph.getString() || ''), combined = paragraphCombinedText(paragraph), text = combined.trim();
        const marker = text.match(/^(第[一二三四五六七八九十百零〇0-9]+[条节章]|附件[一二三四五六七八九十零〇0-9]+).{0,100}$/);
        if (marker) {
          if (marker[1].indexOf('附件') === 0) { appendix = marker[1]; heading = ''; appendixSource = { index: i, text: combined }; headingSource = null; }
          else { heading = marker[1]; headingSource = { index: i, text: combined }; }
        } else {
          let level = 0; try { level = Number(paragraph.getPropertyValue('OutlineLevel')) || 0; } catch (e) {}
          if (level > 0 && level <= 6 && text.length <= 100) { heading = text; headingSource = text ? { index: i, text: rawText || combined } : null; }
        }
      }
      const path = [appendix, heading].filter(Boolean);
      return { paragraphIndex: index, sectionPath: path, sectionTitle: path.length ? path.join(' / ') : '正文',
        scopeHeadings: [appendixSource, headingSource].filter(Boolean), scopeKnown: true };
    });
  } catch (e) { return null; }
}
// Review findings carry coordinates only within a verified immutable paragraph.
// These temporary ranges are never bookmarks and never enter the saved document.
function checkReviewRange(p) {
  const reason = completionGuard();
  if (reason) return completionUnavailable(reason);
  if (!p || p.revision !== currentReviewRevision()) return completionUnavailable('stale');
  const index = p.paragraphIndex, start = p.start, end = p.end;
  if (!Number.isInteger(index) || index < 0 || !Number.isInteger(start) || !Number.isInteger(end)
    || start < 0 || end <= start || typeof p.expectedParagraph !== 'string' || p.expectedParagraph.length > 15000
    || typeof p.quote !== 'string' || !p.quote || end > p.expectedParagraph.length
    || p.expectedParagraph.slice(start, end) !== p.quote) return completionUnavailable('invalid-range');
  // UNO cursor movement counts Unicode characters, JS offsets count UTF-16 units.
  if (/[\uD800-\uDFFF]/.test(p.expectedParagraph.slice(0, end))) return completionUnavailable('unsupported-unicode-range');
  try {
    const paragraph = paraAt(index);
    if (!paragraph || p.revision !== currentReviewRevision() || paragraph.getString() !== p.expectedParagraph) return completionUnavailable('stale');
    const range = paragraph.getText().createTextCursorByRange(paragraph.getStart());
    if (start && !range.goRight(start, false)) return completionUnavailable('invalid-range');
    if (!range.goRight(end - start, true) || range.getString() !== p.quote) return completionUnavailable('stale');
    return { success: true, range: range, paragraph: paragraph };
  } catch (e) { return completionUnavailable('stale'); }
}
// XUndoManager 把多段文本/表格的内部编辑收成一次人工操作；开组失败就不动文档。
function completionEdit(title, edit) {
  const um = xModel.getUndoManager();
  const undoCount = um.getAllUndoActionTitles().length;
  const opened = enterUndoGroup(um, title);
  completionSnapshot = null;
  let failed = null, value;
  lockModel();
  try { value = edit(); } catch (e) { failed = e; }
  finally { unlockModel(); leaveUndoGroup(um); }
  if (failed) {
    // 本组已有写入时撤回这一整组，避免表格写到半途残留。
    try { if (um.getAllUndoActionTitles().length > undoCount && um.getCurrentUndoActionTitle() === opened) um.undo(); } catch (e) {}
    throw failed;
  }
  return Object.assign({}, captureCompletion(120), { success: true }, value || {});
}

// Geometry comes from Writer's existing layout. Never reverse-hit-test the
// document or move its live cursor to position review cards.
let reviewLayoutCache = null;
let reviewGeometryController = null, reviewGeometrySupported = false;
let comparisonModel = null;
function isReviewWritable() { return comparisonModel !== xModel && !xModel.isReadonly(); }
function supportsReviewGeometry() {
  if (reviewGeometryController !== ctrl) {
    reviewGeometryController = ctrl;
    try {
      const info = ctrl.getPropertySetInfo();
      reviewGeometrySupported = info.hasPropertyByName('AwdReviewGeometry')
        && info.hasPropertyByName('AwdReviewSidebarWidth');
    } catch (e) { reviewGeometrySupported = false; }
  }
  return reviewGeometrySupported;
}
// Metadata costs several UNO round trips per item; typing must never wait for
// it. Callers pass fresh:false for position-only refreshes: geometry is always
// live, and metadata is reused by native identity (redline GetId, comment id)
// until a fresh read. pending = known cards on pages not laid out yet (they keep
// the gutter); unread = native items the cache has not read (refresh when idle).
// dev-board#2199: comment range shading. The engine (r14+) reports each ranged comment's line
// rectangles in AwdReviewGeometry ("commentRects": true). They are document twips, so scrolling and
// zoom only move the view: the geometry (which also lays out every revision anchor) is read again
// only after an edit or a view-mode change; the view itself is the cheap per-call part. A plain UI
// read: it runs in the user's own view, never through the final-text guard.
let commentShadingCache = null;
// Comment fields only (UNO proxies released): the cheap check before a geometry read on a document
// whose last read had no ranged comment (dev-board#2199 review: typing must not re-read the geometry).
function annotationCount() {
  let n = 0, en = null;
  try {
    en = xModel.getTextFields().createEnumeration();
    while (en.hasMoreElements()) {
      const f = en.nextElement();
      if (f.supportsService && f.supportsService('com.sun.star.text.textfield.Annotation')) n++;
      releaseUno(f);
    }
  } catch (e) { n = -1; } finally { releaseUno(en); }
  return n;
}
function commentShading() {
  if (!isWriterDoc() || !supportsReviewGeometry()) { commentShadingCache = null; return { success: true, available: false, comments: [] }; }
  // The displayed layout, not the model mode: the user's Final view only hides deletions in the layout
  // (dev-board#2237), so the model stays 'all' and the review revision does not move, yet the text reflows.
  const mode = userRevisionViewState().mode, hidden = layoutHidesChanges(), revision = currentReviewRevision();
  let cache = commentShadingCache, geometryRead = false;
  const stale = !cache || cache.docSeq !== docSeq || cache.mode !== mode || cache.hidden !== hidden || cache.revision !== revision;
  if (stale && cache && cache.docSeq === docSeq && cache.mode === mode && cache.hidden === hidden && cache.supported &&
      !cache.comments.length && cache.commentCount >= 0) {
    // No ranged comment last time: an edit that added none cannot add a rectangle.
    const count = annotationCount();
    if (count === cache.commentCount) cache.revision = revision;
  }
  if (!cache || cache.docSeq !== docSeq || cache.mode !== mode || cache.hidden !== hidden || cache.revision !== revision) {
    const commentCount = annotationCount();
    const geometry = JSON.parse(ctrl.getPropertyValue('AwdReviewGeometry'));
    geometryRead = true;
    if (geometry.version !== 1 || geometry.unit !== 'twip') return tableFail('Unsupported review geometry');
    const supported = geometry.commentRects === true;
    const comments = !supported ? [] : geometry.comments
      .filter(c => c.available !== false && Array.isArray(c.rects) && c.rects.length)
      .map(c => ({ id: String(c.name || ('postit:' + c.id)), rects: c.rects.map(r => [r.x, r.y, r.width, r.height]) }));
    cache = commentShadingCache = { docSeq: docSeq, mode: mode, hidden: hidden, revision: revision, supported: supported, comments: comments, commentCount: commentCount };
  }
  const live = ctrl.getViewData(), v = String(live).split(';').map(Number);
  const rect = readNativeCaretRect(ctrl.getFrame(), live, 12);
  if (!rect) return { success: false, message: 'Document viewport unavailable' };
  return { success: true, available: true, supported: cache.supported, comments: cache.comments, geometryRead: geometryRead,
    view: { left: v[3], top: v[4], right: v[5], bottom: v[6], ...rect } };
}
function reviewLayout(p) {
  if (!isWriterDoc() || !supportsReviewGeometry()) {
    reviewLayoutCache = null;
    return { success: true, available: false, items: [], pages: [] };
  }
  const mode = revisionViewState().mode;
  // Only balloons/margin render revision cards; other views need positions only.
  const revisionCards = mode === 'balloons' || mode === 'margin';
  let cache = reviewLayoutCache;
  const fresh = p && p.fresh;   // true: re-read; false: reuse even after edits; unset: re-read after edits
  const unusable = !cache || cache.docSeq !== docSeq || cache.mode !== mode;
  const superseded = !!(p && p.__superseded);
  const read = !superseded && (unusable || fresh === true || (fresh !== false && cache.revisionAtRead !== currentReviewRevision()));
  if (read && revisionCards && !(p && p.__revisions)) {
    // dev-board#2169: read the revision metadata in slices so keys typed meanwhile land at once, then lay out.
    return Promise.resolve(EXEC.list_revisions({ limit: 500, locate: false, sliced: true })).then(function (revisions) {
      return reviewLayout(Object.assign({}, p, revisions && revisions.code === REVIEW_READ_SUPERSEDED
        ? { __superseded: true } : { __revisions: revisions }));
    });
  }
  const geometry = JSON.parse(ctrl.getPropertyValue('AwdReviewGeometry'));
  if (geometry.version !== 1 || geometry.unit !== 'twip') return tableFail('Unsupported review geometry');
  if (superseded) {
    // dev-board#2169: an edit landed during the sliced metadata read. Answer positions from what we have
    // (nothing yet: every card counts as unread and keeps the gutter); stale makes the host read again.
    // A view-only invalidation (export, view round trip) also supersedes the read; then the revision has not
    // moved, the cached metadata is still exact and the answer is stale:false even for fresh:true. Correct:
    // nothing changed that a re-read would see.
    if (unusable) cache = { docSeq: docSeq, mode: mode, revisionAtRead: -1, revisions: new Map(), comments: new Map(), truncated: false };
  } else if (read) {
    const revisionAtRead = currentReviewRevision();
    const comments = EXEC.list_comments({ limit: 500, locate: false });
    const revisions = revisionCards ? p.__revisions : { success: true, count: 0, revisions: [] };
    if (!revisions.success || !comments.success) return tableFail('Review list unavailable');
    // The geometry and the sliced read see the same redline table: that read ends on any edit (dev-board#2169).
    const nativeIds = new Map(geometry.revisions.map(r => [r.index, r.id]));
    cache = reviewLayoutCache = { docSeq: docSeq, mode: mode, revisionAtRead: revisionAtRead,
      revisions: new Map(), comments: new Map(), truncated: revisions.count >= 500 || comments.count >= 500 };
    revisions.revisions.forEach(r => { if (nativeIds.has(r.index)) cache.revisions.set(nativeIds.get(r.index), r); });
    comments.comments.forEach(c => cache.comments.set(String(c.id), c));
  }
  const live = ctrl.getViewData(), v = String(live).split(';').map(Number);
  const rect = readNativeCaretRect(ctrl.getFrame(), live, 12);
  if (!rect) return { success: false, message: 'Document viewport unavailable' };
  const nativeComments = new Map();
  geometry.comments.forEach(c => {
    const id = String(c.name || ('postit:' + c.id));
    nativeComments.set(id, nativeComments.has(id) ? null : c);
  });
  const items = [];
  let pending = 0, unread = 0;
  function add(kind, data, native, key) {
    if (!native?.anchor || native.available === false || native.page == null) {
      // Laid-out-later pages still hold cards: the host keeps their gutter.
      // Only what this view actually draws as a card counts. In the inline
      // view no revision draws one (revisionCards is false and the host drops
      // them), and there `data` is the bare {index} with no type at all, so
      // `data.type !== 'Insert'` used to be vacuously true: every revision on
      // a not-yet-laid-out page reserved the 280px gutter, and releasing it
      // once Writer finished laying out reflowed the whole page sideways
      // (dev-board#725 — 300 段夹具实测 pending 100 → 44 → 0).
      // The same rule decides `truncated` (「部分审阅条目暂未显示」): an inline
      // revision on a far page is not a missing card. Counting it kept that
      // notice up on long contracts with redlines while every card was shown,
      // and nothing re-polled because pending stayed 0 (dev-board#1903). Same
      // as the native path (desktop/main/native/editor-session.js).
      if (kind === 'comment' || (revisionCards && data && data.type !== 'Insert')) pending++;
      return;
    }
    items.push({ key: key, kind: kind, data: data, x: native.anchor.x, y: native.anchor.y,
      w: native.anchor.width, h: native.anchor.height, page: native.page, rects: native.rects || [] });
  }
  geometry.revisions.forEach(g => {
    if (!revisionCards) { add('revision', { index: g.index }, g, 'r' + g.index); return; }
    const meta = cache.revisions.get(g.id);
    if (!meta) { unread++; return; }
    add('revision', Object.assign({}, meta, { index: g.index }), g, 'r' + g.index);
  });
  cache.comments.forEach(c => add('comment', c, nativeComments.get(String(c.id)), 'c' + c.id));
  nativeComments.forEach((c, id) => { if (c && !cache.comments.has(id)) unread++; });
  return { success: true, available: true, items: items, pages: geometry.pages,
    truncated: cache.truncated || pending > 0 || unread > 0, pending: pending, unread: unread,
    stale: cache.revisionAtRead !== currentReviewRevision(),
    sidebarWidth: Number(ctrl.getPropertyValue('AwdReviewSidebarWidth')),
    revision: currentReviewRevision(), documentSeq: docSeq, writable: isReviewWritable(), selfAuthor: typeof humanAuthor !== 'undefined' ? humanAuthor : '', aiAuthors: aiAuthorNames(), view: { left: v[3], top: v[4], right: v[5], bottom: v[6],
      caretX: v[0], caretY: v[1], ...rect }, mode: mode };
}

// ---- 三方合并：比较内核与单元归一（spec 2026-09-14-docx-three-way-merge-design §5.1）----
// 归一与后端 DocxUnitReader.normalize 同口径：trim + 连续空白折一个 + NFC。两边
// 必须一字不差，否则 build_merge_draft 的对齐核对会把正常文档判成 stage:'align'。
function mergeNormalize(s) {
  const t = String(s == null ? '' : s).replace(/\s+/g, ' ').trim();
  return t.normalize ? t.normalize('NFC') : t;
}
// 宿主送来的文档字节可能是 Uint8Array / ArrayBuffer / 普通数组（结构化克隆跨
// relay 与 worker 两跳后形态不定）；统一成 zeta.js 能喂给 UNO 的 signed 数组。
function toUnoByteSeq(raw) {
  let u8 = null;
  if (raw instanceof ArrayBuffer) u8 = new Uint8Array(raw);
  else if (raw && raw.buffer instanceof ArrayBuffer) u8 = new Uint8Array(raw.buffer, raw.byteOffset || 0, raw.byteLength != null ? raw.byteLength : raw.length);
  else if (Array.isArray(raw)) u8 = new Uint8Array(raw);
  if (!u8 || !u8.length) return null;
  return Array.from(new Int8Array(u8.buffer, u8.byteOffset, u8.byteLength));
}
// LO 自己那套 chrome（菜单栏 / 两排工具栏 / 状态栏 / 标尺 / 右侧栏）一刀切藏掉。
// 常规编辑器由 EditorToolbar.bootstrap() 调 set_chrome 藏；版本对比与合并比对稿
// 两个标签页不是 LibreOfficeEditor、没有工具栏组件，谁都不会去藏（dev-board#631
// 真机走查：合并比对稿上整套原生外壳都露着）。
// **而且必须由引擎侧自己在派发 .uno:CompareDocuments 之前藏**，宿主事后补一刀
// 不够：
//   ① LayoutManager 可见时这条派发会弹 LO 原生的「管理修订」对话框（真机实证，
//      2026-09-14：同一份夹具，派发前 set_chrome{all:false} 的那轮画布上干干净净，
//      不藏的那轮对话框压在正文上）。`NoAcceptDialog` 属性本引擎不认——带上它
//      对话框照弹，所以别再往那条路上走。
//   ② load_document 会把藏好的 chrome 重新拉出来（真机实证：set_chrome{all:false}
//      之后 load_document，isVisible 读回 true），而 build_merge_draft 内部连做三次
//      load_document，宿主在命令之前藏是白藏。比较是这条链里最后一个会重建
//      chrome 的动作，藏在它前面才立得住。
function hideNativeChrome() {
  try {
    const lm = ctrl.getFrame().getPropertyValue('LayoutManager');
    if (lm) lm.setVisible(false);
  } catch (e) { /* 没有 LayoutManager 就没有 chrome 可藏 */ }
  // 标尺不归 LayoutManager 管（是控制器的 ViewSettings），setVisible(false) 藏不掉它
  // ——真机实测合并比对稿顶上会剩一条孤零零的标尺。与 set_chrome{rulers:false} 同口径。
  try {
    const vs = ctrl.getViewSettings();
    vs.setPropertyValue('ShowHoriRuler', false);
    vs.setPropertyValue('ShowVertRuler', false);
  } catch (e) { /* 非 Writer 或没有这两个属性 */ }
}
// 把 bytes 写进 MEMFS 再派发 .uno:CompareDocuments。compare_document（版本对比
// 标签页）与 build_merge_draft（合并比对稿）共用这一段；**修订署名必须由调用方
// 在同一条 worker 命令里先设好**——execCommand 每条命令开头都会重置署名
// （见 setRedlineAuthor 的说明），跨命令设作者必然失效。
function compareWithBytes(raw, url) {
  const bytes = toUnoByteSeq(raw);
  if (!bytes) return { success: false, stage: 'input', message: 'compare bytes empty' };
  try {
    const sfa = css.ucb.SimpleFileAccess.create(context);
    try { if (sfa.exists(url)) sfa.kill(url); } catch (e) {}
    const stream = css.io.SequenceInputStream.createStreamFromSequence(context, bytes);
    sfa.writeFile(url, stream);
    try { stream.closeInput(); } catch (e) {}
  } catch (e) { return { success: false, stage: 'memfs', message: errStr(e) }; }
  if ((formatReadOnlyModel && formatReadOnlyModel === xModel) || embeddedOfficeReadOnlyReason(url))
    return { success: false, code: 'FORMAT_READ_ONLY', readOnlyReason: 'embedded' };
  // 顺序是硬的：先藏 chrome 再派发，否则弹原生「管理修订」对话框（见 hideNativeChrome）。
  hideNativeChrome();
  try {
    css.frame.DispatchHelper.create(context).executeDispatch(
      ctrl.getFrame(), '.uno:CompareDocuments', '', 0, [mkProp('URL', url)]);
  } catch (e) { return { success: false, stage: 'dispatch', message: errStr(e) }; }
  invalidateParaIndex();
  return { success: true, redlineCount: countRedlines() };
}
// 正文顶层段落的当前文字（下标 = get_paragraph / select_paragraph 的下标）。
function bodyParagraphStrings() {
  const out = [];
  eachParagraph(function (el) { out.push(String(el.getString() || '')); });
  return out;
}
// 正文顶层段落的「归一文字 + 格式指纹」快照。三方合并靠它找出另一侧「只改了
// 格式没改文字」的段——**不能靠 .uno:CompareDocuments**：真机实测（24.2.8-zhcn-r5）
// 该命令只产出 Insert/Delete 两类修订，整段加粗这种纯格式改动一条都不报。
// 字符属性必须**从跨整段的文字游标**上读：段落对象自己的 CharWeight 给的是段落
// 默认值，整段加粗时读回来仍是 100（真机实测），只有游标读得到 150。
const PARA_FORMAT_PROPS = ['ParaStyleName', 'ParaAdjust', 'ParaFirstLineIndent', 'ParaLeftMargin'];
const RUN_FORMAT_PROPS = ['CharWeight', 'CharPosture', 'CharUnderline', 'CharHeight', 'CharColor',
  'CharFontName', 'CharFontNameAsian'];
function formatToken(v) {
  const u = unoEnumVal(v);
  if (u == null) return '';
  if (typeof u === 'object') { try { return JSON.stringify(u); } catch (e) { return 'obj'; } }
  return String(u);
}
function paragraphScan() {
  const out = [];
  eachParagraph(function (el) {
    const parts = [];
    for (let i = 0; i < PARA_FORMAT_PROPS.length; i++) {
      let v;
      try { v = el.getPropertyValue(PARA_FORMAT_PROPS[i]); } catch (e) { v = '?'; }
      parts.push(formatToken(v));
    }
    let cur = null;
    try { cur = el.getText().createTextCursorByRange(el); } catch (e) { cur = null; }
    for (let i = 0; i < RUN_FORMAT_PROPS.length; i++) {
      let v = '?';
      if (cur) { try { v = cur.getPropertyValue(RUN_FORMAT_PROPS[i]); } catch (e) { v = '?'; } }
      parts.push(formatToken(v));
    }
    let text = '';
    try { text = String(el.getString() || ''); } catch (e) {}
    out.push({ norm: mergeNormalize(text), fmt: parts.join('|') });
  });
  return out;
}
// 单元键 → 表格坐标。't1.2.3' = 第 1 张表（0 起）第 2 行第 3 列（都 0 起）。
function parseCellUnitKey(key) {
  const m = /^t(\d+)\.(\d+)\.(\d+)$/.exec(String(key || ''));
  if (!m) return null;
  return { table: Number(m[1]), row: Number(m[2]), col: Number(m[3]), name: colLetterOf(Number(m[3])) + (Number(m[2]) + 1) };
}
// 取表格单元的 XTextRange（整格），拿不到回 null。
function tableCellRange(ref) {
  try {
    const tables = xModel.getTextTables();
    if (!(ref.table >= 0) || ref.table >= tables.getCount()) return null;
    const cell = tables.getByIndex(ref.table).getCellByName(ref.name);
    if (!cell) return null;
    const cur = cell.createTextCursor();
    cur.gotoStart(false); cur.gotoEnd(true);
    return cur;
  } catch (e) { return null; }
}
// 表格单元格里的段落（台账 B13b：单元格里的待处理修订按段重建）。拿不到回 null。
function tableCellParagraphs(ref) {
  try {
    const tables = xModel.getTextTables();
    if (!(ref.table >= 0) || ref.table >= tables.getCount()) return null;
    const cell = tables.getByIndex(ref.table).getCellByName(ref.name);
    if (!cell) return null;
    const out = [];
    const en = cell.createEnumeration();
    while (en.hasMoreElements()) { const el = en.nextElement(); if (el.supportsService('com.sun.star.text.Paragraph')) out.push(el); }
    return out;
  } catch (e) { return null; }
}
// 单元格的修订结构：只有一段时就是那一段的结构；多段且带待处理修订的标 unsupported（不猜）。
function tableCellRevisionRecord(ref) {
  const paras = tableCellParagraphs(ref);
  if (!paras || !paras.length) return null;
  if (paras.length === 1) return paragraphRevisionRecord(paras[0], null);
  const recs = paras.map(function (p) { return paragraphRevisionRecord(p, null); });
  const pending = recs.some(function (r) { return r.pending; });
  return { segs: [{ kind: 'P', text: recs.map(function (r) { return acceptedText(r); }).join('\n'), id: '', author: '', date: '' }],
    markRev: null, unsupported: pending ? 'multi-paragraph-cell' : '', pending: pending, multi: true };
}
// 把 newText 作为修订写进 range（字符级最小颗粒度，退化时整段替换）。
function writeTrackedText(range, newText) {
  const txt = String(newText == null ? '' : newText);
  try {
    if (applyMinimalRedline(range, txt)) return true;
    range.setString(txt);
    return true;
  } catch (e) { return false; }
}

// ---- 三方合并：律师原有的待处理修订（台账 B13）----
// 合并自己产生的修订（另一侧重放）署名末尾带一个 U+2060（不可见的字连接符）：
// ① LO 只把「同一作者、时间相近、首尾相接」的修订并成一条，带标记的名字永远不会和律师本人
//    的修订并在一起；② 名字随 docx 往返，重开后仍分得清；③ 面板显示时看不见。
// 收尾只接受带标记的修订，三份文件（共同的上一版、两侧）里原本待处理的修订保持待处理。
// 存盘前宿主再核一遍：存出的文件里不许留下任何带标记的修订（见 mergeRedlineDates.js）。
const MERGE_MECH_MARK = '\u2060';
function mechAuthor(name) { return String(name || '') + MERGE_MECH_MARK; }
// 按原作者重建的待处理修订，署名先带另一个不可见标记 U+2061：导出后宿主凭它认出「这次合并重建的」，
// 去掉标记、把日期改回原日期（mergeRedlineDates.js）——不靠「日期晚于合并开始」来认，同事在别的时区
// 时原有修订的日期可能比本机还晚（真机实测：东八区的稿在西八区的引擎里看是「将来」）。也让重建的修订
// 永远不会和同名律师原有的修订并成一条。
const MERGE_RECREATED_MARK = '\u2061';
function recreatedAuthor(name) { return String(name || '') + MERGE_RECREATED_MARK; }
function isMechAuthor(a) { a = String(a == null ? '' : a); return a.length > 0 && a.charAt(a.length - 1) === MERGE_MECH_MARK; }
function redlineDateIso(d) {
  if (!d || !d.Year) return '';
  return d.Year + '-' + pad2(d.Month) + '-' + pad2(d.Day) + 'T' + pad2(d.Hours) + ':' + pad2(d.Minutes) + ':' + pad2(d.Seconds) + 'Z';
}
function propOf(list, name) {
  for (let i = 0; i < (list ? list.length : 0); i++) if (list[i] && list[i].Name === name) return list[i].Value;
  return undefined;
}
// 一条修订开头处的描述：类型、作者、日期，以及「删除叠在别人的待处理插入上」时底下那条插入
// （LO 把它表示成一条 Delete，RedlineSuccessorData 里是被删掉的 Insert——律师删 AI 的建议
// 就是这样，产品里 AI 改稿默认带修订，所以这是常态）。
function redlinePortionInfo(t) {
  const g = function (n) { try { return t.getPropertyValue(n); } catch (e) { return undefined; } };
  const info = { id: String(g('RedlineIdentifier') || ''), type: String(g('RedlineType') || ''),
    author: String(g('RedlineAuthor') || ''), date: redlineDateIso(g('RedlineDateTime')), isStart: !!g('IsStart'), under: null };
  try {
    const sd = g('RedlineSuccessorData');
    if (sd && sd.length) info.under = { type: String(propOf(sd, 'RedlineType') || ''), author: String(propOf(sd, 'RedlineAuthor') || ''), date: redlineDateIso(propOf(sd, 'RedlineDateTime')) };
  } catch (e) {}
  return info;
}
function segKindOf(open) {
  if (!open) return 'P';
  if (open.type === 'Insert' && !open.under) return 'I';
  if (open.type === 'Delete' && !open.under) return 'D';
  if (open.type === 'Delete' && open.under && open.under.type === 'Insert') return 'ID';
  return 'X';
}
// 一段的修订结构：按文字顺序切成 P（普通）/ I（待处理插入）/ D（待处理删除）/ ID（删掉了一条
// 待处理插入）片段，外加 markRev（段落标记本身是不是待处理修订：开在本段、到段尾还没关）。
// 走文字片段（TextPortion）的 Redline 起止标记——修订清单拿不到「哪几个字在哪条修订里」。
// openAtStart：上一段延续过来的修订（删到段落标记再删进本段），本段开头那几个字算在它里面。
// 认不出的（格式类修订、修订套修订、段里有域/脚注之类非文字片段又带修订）标 unsupported，
// 调用方据此停下、交给律师选整份，绝不猜。
function paragraphRevisionRecord(para, openAtStart) {
  const rec = { segs: [], markRev: null, unsupported: '', pending: false };
  let open = openAtStart || null, otherPortion = false;
  const push = function (text) {
    const kind = segKindOf(open);
    if (kind === 'X') rec.unsupported = rec.unsupported || ('type:' + (open && open.type));
    const last = rec.segs[rec.segs.length - 1];
    const id = open ? open.id : '';
    if (last && last.kind === kind && last.id === id) { last.text += text; return; }
    rec.segs.push({ kind: kind, text: text, id: id, author: open ? open.author : '', date: open ? open.date : '', under: open ? open.under : null });
  };
  try {
    const ps = para.createEnumeration();
    while (ps.hasMoreElements()) {
      const t = ps.nextElement();
      let ty = '';
      try { ty = String(t.getPropertyValue('TextPortionType') || ''); } catch (e) {}
      if (ty === 'Redline') {
        const info = redlinePortionInfo(t);
        if (info.isStart) { if (open) rec.unsupported = rec.unsupported || 'nested'; open = info; }
        else {
          if (open && open.id !== info.id) rec.unsupported = rec.unsupported || 'nested';
          // 本段开头那几个字其实在上一段延续过来的修订里（调用方没给 openAtStart）：不猜
          if (!open && rec.segs.length) rec.unsupported = rec.unsupported || 'continued';
          open = null;
        }
        continue;
      }
      const str = String(t.getString() || '');
      if (!str) continue;
      if (ty !== 'Text') otherPortion = true;
      push(str);
    }
  } catch (e) { rec.unsupported = 'read:' + errStr(e); }
  if (open) rec.markRev = { kind: segKindOf(open), id: open.id, author: open.author, date: open.date, under: open.under };
  rec.pending = !!rec.markRev || rec.segs.some(function (sg) { return sg.kind !== 'P'; });
  if (rec.pending && otherPortion) rec.unsupported = rec.unsupported || 'non-text-portion';
  rec.openAtEnd = open;
  return rec;
}
function docRevisionSegments() {
  const out = [];
  let carry = null;
  eachParagraph(function (para) {
    const rec = paragraphRevisionRecord(para, carry);
    carry = rec.openAtEnd;
    out.push(rec);
  });
  return out;
}
// 拒绝了全部待处理修订之后这段的文字（P + D；I / ID 是还没定下来的插入，不算）。
function committedText(rec) {
  return rec.segs.filter(function (sg) { return sg.kind === 'P' || sg.kind === 'D'; }).map(function (sg) { return sg.text; }).join('');
}
// 接受了全部待处理修订之后这段的文字（普通字 + 待处理插入；删掉的字不算）——与后端 POI 取段落文字
// 同口径（XWPFParagraph.getText 不含 w:delText），对齐核对一律按它比。
function acceptedText(rec) {
  return rec.segs.filter(function (sg) { return sg.kind === 'P' || sg.kind === 'I' || sg.kind === 'X'; }).map(function (sg) { return sg.text; }).join('');
}
// 「拒绝了待处理修订之后」的第 visibleOffset 个字在模型里的位置：合并自己的删除修订留在模型里
// 但不算数，跳过；要动的那几个字碰到合并自己的修订就返回 null（不猜）。
function modelOffsetOfVisible(para, visibleOffset, length) {
  let model = 0, visible = 0, startModel = -1, open = null;
  const ps = para.createEnumeration();
  while (ps.hasMoreElements()) {
    const t = ps.nextElement();
    let ty = '';
    try { ty = String(t.getPropertyValue('TextPortionType') || ''); } catch (e) {}
    if (ty === 'Redline') { const info = redlinePortionInfo(t); open = info.isStart ? info : null; continue; }
    const str = String(t.getString() || '');
    for (let i = 0; i < str.length; i++) {
      const mech = !!open && isMechAuthor(open.author);
      const hidden = mech && open.type === 'Delete';
      if (!hidden) {
        if (visible === visibleOffset && startModel < 0) startModel = model;
        if (mech && visible >= visibleOffset && visible < visibleOffset + length) return null;
        visible++;
      } else if (startModel >= 0 && visible < visibleOffset + length) return null;
      model++;
    }
  }
  if (startModel < 0 && visible === visibleOffset) startModel = model;
  return startModel;
}
function sameMarkRev(a, b) {
  if (!a && !b) return true;
  if (!a || !b) return false;
  const bare = function (x) { x = String(x || ''); return x.charAt(x.length - 1) === MERGE_RECREATED_MARK ? x.slice(0, -1) : x; };
  return a.kind === b.kind && bare(a.author) === bare(b.author) && a.date === b.date;
}
// 把合并稿里第 k 段改成另一侧那一段的样子，连同它的待处理修订：
// ① 拒掉这段里原有的段内修订（段落标记上的修订不碰）——这段的文字整份以另一侧为准；
// ② 以合并的署名（带标记）把文字写成另一侧「已定稿」的样子（committedText）；
// ③ 从后往前按原作者把每条待处理的插入 / 删除 / 「删掉别人的插入」做回去；
// ④ 段落标记：两边一样就不动，另一侧把它删成了待处理删除就补上，其余停下。
// 返回 { ok, recreated[], reason }。recreated 记原作者与原日期，导出后宿主把日期改回去
// （引擎里修订日期只读，spike A2）。
function rebuildParagraphFromSide(k, rec, mechName) {
  return rebuildParagraphWith(function () { return paraAt(k); }, rec, mechName);
}
// 同上，段落由调用方给（正文段落按段序取；表格单元格取格里那一段，台账 B13b）。
function rebuildParagraphWith(getPara, rec, mechName) {
  if (rec.unsupported) return { ok: false, reason: rec.unsupported };
  const recreated = [];
  const cleared = clearPendingWith(getPara);
  if (!cleared.ok) return { ok: false, reason: 'clear:' + cleared.reason };
  const para = getPara();
  if (!para) return { ok: false, reason: 'paragraph' };
  try { setRedlineAuthor(mechName); } catch (e) {}
  try { xModel.setPropertyValue('RecordChanges', true); } catch (e) {}
  if (!writeTrackedText(para, committedText(rec))) return { ok: false, reason: 'write' };
  const ops = [];
  let pd = 0;
  rec.segs.forEach(function (sg) {
    if (sg.kind === 'P') { pd += sg.text.length; return; }
    if (sg.kind === 'D') { ops.push({ kind: 'D', at: pd, sg: sg }); pd += sg.text.length; return; }
    ops.push({ kind: sg.kind, at: pd, sg: sg });
  });
  for (let i = ops.length - 1; i >= 0; i--) {
    const op = ops[i], sg = op.sg;
    if (op.kind === 'ID' && (!sg.under || sg.under.author === sg.author)) return { ok: false, reason: 'stacked-same-author' };
    const at = modelOffsetOfVisible(para, op.at, op.kind === 'D' ? sg.text.length : 0);
    if (at == null) return { ok: false, reason: 'overlaps-merge-change' };
    const body = para.getText();
    const cur = body.createTextCursorByRange(para.getStart());
    if (at) cur.goRight(at, false);
    if (op.kind === 'D') {
      try { setRedlineAuthor(recreatedAuthor(sg.author)); } catch (e) {}
      cur.goRight(sg.text.length, true);
      if (String(cur.getString()) !== sg.text) return { ok: false, reason: 'delete-mismatch' };
      cur.setString('');
      recreated.push({ type: 'del', author: sg.author, text: sg.text, date: sg.date });
      continue;
    }
    const insAuthor = op.kind === 'ID' ? sg.under.author : sg.author;
    try { setRedlineAuthor(recreatedAuthor(insAuthor)); } catch (e) {}
    body.insertString(cur, sg.text, false);
    recreated.push({ type: 'ins', author: insAuthor, text: sg.text, date: op.kind === 'ID' ? sg.under.date : sg.date });
    if (op.kind === 'ID') {
      try { setRedlineAuthor(recreatedAuthor(sg.author)); } catch (e) {}
      const sel = body.createTextCursorByRange(para.getStart());
      if (at) sel.goRight(at, false);
      sel.goRight(sg.text.length, true);
      if (String(sel.getString()) !== sg.text) return { ok: false, reason: 'stacked-mismatch' };
      sel.setString('');
      recreated.push({ type: 'del', author: sg.author, text: sg.text, date: sg.date });
    }
  }
  const current = paragraphRevisionRecord(para, null).markRev;
  if (!sameMarkRev(current, rec.markRev)) {
    if (current || !rec.markRev || rec.markRev.kind !== 'D') return { ok: false, reason: 'mark:' + (rec.markRev ? rec.markRev.kind : 'none') };
    try { setRedlineAuthor(recreatedAuthor(rec.markRev.author)); } catch (e) {}
    const body = para.getText();
    const cur = body.createTextCursorByRange(para.getEnd());
    cur.goRight(1, true);
    cur.setString('');
    recreated.push({ type: 'del', author: rec.markRev.author, text: '', mark: true, date: rec.markRev.date });
  }
  invalidateParaIndex();
  // 从后往前做的，翻回文档顺序；带上段落对象，调用方按最终段序排好（宿主按文档顺序对日期）
  recreated.reverse().forEach(function (x) { x._para = para; });
  return { ok: true, recreated: recreated };
}
// 把第 k 段的段内待处理修订清掉、回到「拒绝修订后」的文字，段落标记上的修订不动：
// ① 普通的待处理删除逐条拒绝（字留下）；② 待处理插入的字（含「删掉了别人的插入」）关掉修订
// 记录直接删掉——不能用拒绝：拒绝一条叠在 AI 插入上的删除会把那条插入翻出来另起一条，还会和
// 段落标记上同作者的插入并在一起（真机实测，发版前回归那份稿）。清完核对：段内只剩普通字，
// 段落标记的修订与清之前一样。
function clearParagraphPending(k) {
  return clearPendingWith(function () { return paraAt(k); });
}
function clearPendingWith(getPara) {
  let para = getPara();
  if (!para) return { ok: false, reason: 'paragraph' };
  let rec = paragraphRevisionRecord(para, null);
  if (rec.unsupported) return { ok: false, reason: rec.unsupported };
  const markBefore = rec.markRev;
  const delIds = Object.create(null);
  rec.segs.forEach(function (sg) { if (sg.kind === 'D' && sg.id) delIds[sg.id] = true; });
  if (Object.keys(delIds).length) {
    const rej = resolveRedlinesWhere(function (x) { return !!delIds[x.id]; }, 'reject');
    if (!rej.success) return { ok: false, reason: rej.message };
    para = getPara();
    rec = paragraphRevisionRecord(para, null);
  }
  let recording = false;
  try { recording = !!xModel.getPropertyValue('RecordChanges'); } catch (e) {}
  try { xModel.setPropertyValue('RecordChanges', false); } catch (e) {}
  try {
    let at = 0;
    const cuts = [];
    rec.segs.forEach(function (sg) {
      if (sg.kind === 'I' || sg.kind === 'ID') cuts.push({ at: at, len: sg.text.length });
      else if (sg.kind !== 'P') cuts.push({ bad: sg.kind });
      at += sg.text.length;
    });
    if (cuts.some(function (c) { return c.bad; })) return { ok: false, reason: 'kind' };
    const body = para.getText();
    for (let i = cuts.length - 1; i >= 0; i--) {
      const cur = body.createTextCursorByRange(para.getStart());
      if (cuts[i].at) cur.goRight(cuts[i].at, false);
      cur.goRight(cuts[i].len, true);
      cur.setString('');
    }
  } finally { try { xModel.setPropertyValue('RecordChanges', recording); } catch (e) {} }
  invalidateParaIndex();
  const after = paragraphRevisionRecord(getPara(), null);
  if (after.segs.some(function (sg) { return sg.kind !== 'P'; })) return { ok: false, reason: 'left' };
  if (!sameMarkRev(after.markRev, markBefore)) return { ok: false, reason: 'mark-changed' };
  return { ok: true };
}
// 按条件处置修订：逐条按原生 id 接受/拒绝命中的，处置完核对没命中的那些一条没变（条数、id、
// 类型、作者），变了就报失败——「只动合并自己的修订」靠这一步兜底，不靠信任。
function resolveRedlinesWhere(pred, action) {
  const body = xModel.getText();
  const snapshot = function () {
    const hit = [], rest = [], cache = {};
    try {
      const en = xModel.getRedlines().createEnumeration();
      while (en.hasMoreElements()) {
        const r = en.nextElement();
        const x = { r: r, id: '', type: '', author: '', startKey: -1, endKey: -1, mark: false };
        try { x.author = String(r.getPropertyValue('RedlineAuthor') || ''); x.id = String(r.getPropertyValue('RedlineIdentifier') || ''); x.type = String(r.getPropertyValue('RedlineType') || ''); } catch (e) {}
        try { x.startKey = paraKeyOf(body, r.getPropertyValue('RedlineStart'), cache); } catch (e) {}
        try { x.endKey = paraKeyOf(body, r.getPropertyValue('RedlineEnd'), cache); } catch (e) {}
        x.mark = x.startKey !== x.endKey;
        (pred(x) ? hit : rest).push(x);
      }
    } finally { releaseLocatorCache(cache); }
    return { hit: hit, rest: rest };
  };
  const sig = function (list) { return list.map(function (x) { return x.id + '|' + x.type + '|' + x.author; }).sort().join('\n'); };
  let cur = snapshot();
  const restSig = sig(cur.rest);
  const command = action === 'reject' ? 'RejectTrackedChange' : 'AcceptTrackedChange';
  const dispatcher = css.frame.DispatchHelper.create(context);
  let resolved = 0, guard = cur.hit.length + 5;
  suspendModifyListener();
  try {
    while (cur.hit.length && guard-- > 0) {
      const m = cur.hit[cur.hit.length - 1];
      if (!selectRedlineRange(m.r, true)) return { success: false, message: 'select revision failed' };
      dispatcher.executeDispatch(ctrl.getFrame(), '.uno:' + command, '', 0, [mkProp(command, uint32Any(Number(m.id)))]);
      const next = snapshot();
      if (next.hit.length >= cur.hit.length) return { success: false, message: 'revision did not resolve' };
      resolved += cur.hit.length - next.hit.length;
      cur = next;
    }
  } finally { resumeModifyListener(); }
  invalidateParaIndex();
  if (cur.hit.length) return { success: false, message: cur.hit.length + ' revision(s) left' };
  if (sig(cur.rest) !== restSig) return { success: false, message: 'other tracked changes were altered' };
  return { success: true, action: action, resolved: resolved, kept: cur.rest.length };
}
const HIDDEN_FONT_NAME = /^AWD .+ Metric$/;
// ---- [主题] 视图边角的底色（dev-board#2292）-------------------------------
// 深色下引擎仍按浅色 StyleSettings 画三处：Excel 网格下方那条空底（工作表标签藏起来后
// 引擎照样留着它的高度，露出视图窗口自己的底色）、左上角全选格、滚动条交角与分割柄
// （PPT 只有交角，Word 没有）。这些都是真子窗口，窗口的 StyleSettings 运行时可写，所以
// 不用引擎补丁。只改屏幕，不碰文档；浅色从未改过时什么都不做。
// 色值 = roles.dark 的 bg / border（brand/aiworkdeck/palette.json），改配色时一起改。
const EDITOR_COLOURS = Object.assign({ lightCanvas: 0xDEE6E1, darkCanvas: 0x101413, darkPaper: 0x1C2221, darkFrame: 0x151A19, darkBorder: 0x36403D }, self.__awdEditorColours);  // zetaOfficeBoot 写入所选品牌的值
let appThemeMode = 'light', viewFrameDefaults = null;
const VIEW_FRAME_DARK = { FaceColor: EDITOR_COLOURS.darkFrame, DialogColor: EDITOR_COLOURS.darkFrame, LightColor: EDITOR_COLOURS.darkBorder, ShadowColor: EDITOR_COLOURS.darkBorder, DarkShadowColor: EDITOR_COLOURS.darkBorder };
function paintViewFrame() {
  const dark = appThemeMode === 'dark';
  if (!ctrl || (!dark && !viewFrameDefaults)) return;  // boot 时还没有窗口（dev-board#2363）
  try {
    const root = ctrl.getFrame().getComponentWindow();
    if (!viewFrameDefaults) {
      const now = {};
      for (const k in VIEW_FRAME_DARK) now[k] = root.StyleSettings[k];
      viewFrameDefaults = now;
    }
    const colors = dark ? VIEW_FRAME_DARK : viewFrameDefaults;
    const paint = (w, depth) => {
      try { for (const k in colors) w.StyleSettings[k] = colors[k]; } catch (e) { /* 这个窗口不支持就跳过 */ }
      if (depth > 2 || typeof w.getWindows !== 'function') return;
      const kids = w.getWindows();
      // 装着滚动条的那层容器：空底（Excel 的条、PPT 的交角）露的是它自己的背景
      if (depth > 0 && kids.length > 2 && docKindOf() !== 'writer') w.setBackground(colors.FaceColor);
      for (const c of kids) if (c) paint(c, depth + 1);
    };
    paint(root, 0);
  } catch (e) { log('view frame colours: ' + errStr(e)); }
}

const EXEC = {
  get_review_layout(p) { return reviewLayout(p); },
  get_comment_shading() { return commentShading(); },
  set_review_balloons(p) {
    if (!isWriterDoc() || !supportsReviewGeometry()) return { success: true, available: false };
    if (p.enabled && !installReviewCommentInterceptor(ctrl)) return tableFail('批注输入通道不可用，请重新打开文档后重试。');
    const width = p.enabled ? Math.max(180, Math.min(360, Math.round(Number(p.width) || 280))) : 0;
    if (Number(ctrl.getPropertyValue('AwdReviewSidebarWidth')) !== width) {
      withViewOnlyChange(function () { ctrl.setPropertyValue('AwdReviewSidebarWidth', width); });
    }
    return { success: Number(ctrl.getPropertyValue('AwdReviewSidebarWidth')) === width, available: true };
  },

  get_review_context() {
    const reason = completionGuard();
    if (reason) return Object.assign(completionUnavailable(reason), { revision: currentReviewRevision() });
    try {
      const vc = ctrl.getViewCursor();
      const locator = locateRange(vc, false);
      if (!locator) return Object.assign(completionUnavailable('body-only'), { revision: currentReviewRevision() });
      const text = paragraphTextOf(vc);
      if (text == null) return Object.assign(completionUnavailable('unavailable-context'), { revision: currentReviewRevision() });
      return { success: true, available: text.length <= 15000, revision: currentReviewRevision(),
        paragraphIndex: locator.paraKey, text: text.slice(0, 15000), truncated: text.length > 15000,
        numbering: paragraphNumberingOf(paraAt(locator.paraKey)),
        offset: locator.start, selectedText: String(vc.getString() || '').slice(0, 15000), hasSelection: !vc.isCollapsed(),
        cursorRectRaw: EXEC.get_cursor_rect(), scope: 'body-paragraphs' };
    } catch (e) { return Object.assign(completionUnavailable('unavailable-context'), { revision: currentReviewRevision() }); }
  },
  goto_review_range(p) {
    const checked = checkReviewRange(p);
    if (!checked.success) return checked;
    return selectVisibly(checked.range) ? { success: true, revision: currentReviewRevision() } : completionUnavailable('unavailable-context');
  },
  apply_review_edit(p) {
    const checked = checkReviewRange(p);
    if (!checked.success) return checked;
    if (typeof p.replacement !== 'string' || p.replacement.length > 15000 || /[\r\n]/.test(p.replacement)) return completionUnavailable('invalid-replacement');
    const expected = p.expectedParagraph.slice(0, p.start) + p.replacement + p.expectedParagraph.slice(p.end);
    const um = xModel.getUndoManager();
    const before = um.getAllUndoActionTitles().length;
    const title = '采用审校建议';
    const opened = enterUndoGroup(um, title);
    let error = null;
    lockModel();
    try {
      xModel.setPropertyValue('RecordChanges', true);
      const w = writeRangeTracked(checked.range, p.replacement, title);
      if (w && w.success === false) throw new Error(w.message);
      if (checked.paragraph.getString() !== expected) throw new Error('review edit verification failed');
    } catch (e) { error = e; }
    finally { unlockModel(); leaveUndoGroup(um); }
    if (error) {
      try { if (um.getAllUndoActionTitles().length > before && um.getCurrentUndoActionTitle() === opened) um.undo(); } catch (e) {}
      return completionUnavailable('edit-failed');
    }
    invalidateParaIndex();
    return { success: true, revision: currentReviewRevision() };
  },
  get_completion_context(p) { return captureCompletion(p && p.radius); },
  capture_writing_context(p) {
    writingSnapshot = null;
    if (p && p.composing) return completionUnavailable('composing');
    const reason = completionGuard();
    if (reason) return completionUnavailable(reason);
    if (!isReviewWritable()) return completionUnavailable('readonly');
    const result = captureCompletion(p && p.radius);
    if (!result.success) return result;
    if (result.selectedText.length > 2000) return completionUnavailable('selection-too-long');
    const section = writingSectionOf(completionSnapshot.range);
    if (!section) return completionUnavailable('unknown-writing-scope');
    if (result.selectedText) {
      const endSection = writingSectionOf(completionSnapshot.range.getEnd());
      if (!endSection || endSection.sectionTitle !== section.sectionTitle) return completionUnavailable('selection-crosses-writing-scope');
    }
    writingSnapshot = Object.assign({}, completionSnapshot, { revision: currentReviewRevision() });
    return Object.assign({}, result, section, { available: true, reason: undefined, revision: writingSnapshot.revision, writable: true });
  },
  accept_writing_suggestion(p) {
    if (p && p.composing) return completionUnavailable('composing');
    const reason = completionGuard();
    if (reason) return completionUnavailable(reason);
    if (!isReviewWritable()) return completionUnavailable('readonly');
    const snap = writingSnapshot;
    if (!p || !snap || snap.revision !== currentReviewRevision()
      || (p.revision != null && p.revision !== snap.revision)) return completionUnavailable('stale');
    const checked = checkCompletion(p.token, snap);
    if (!checked.success) return checked;
    if ((snap.selectedText && p.expectedSelection !== snap.selectedText)
      || (p.expectedSelection != null && p.expectedSelection !== snap.selectedText)) return completionUnavailable('selection-mismatch');
    if (typeof p.text !== 'string' || !p.text || p.text.length > 2000
      || /[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f]/.test(p.text)) return completionUnavailable('invalid-suggestion');
    const text = p.text.replace(/\r\n?/g, '\n');
    // The text is already a suffix (or the exact selection's replacement).
    // Never prepend captured context, parse Markdown or locate another range.
    writingSnapshot = null;
    const result = completionEdit('采用写作建议', function () {
      const vc = checked.cursor;
      let replaced = false;
      if (snap.selectedText && rangeCrossesHiddenDeletion(vc)) {   // db#2244
        const w = writeRangeTracked(vc, text, undefined, true);
        if (w && w.success === false) throw new Error(w.message);
        replaced = true;
      }
      else if (snap.selectedText) {
        let tracked = false; try { tracked = !!xModel.getPropertyValue('RecordChanges'); } catch (e) {}
        if (tracked) replaced = applyMinimalRedline(vc, text, true);
        if (!replaced) vc.setString('');
      }
      if (!replaced) {
        vc.collapseToEnd();
        insertTextAtCursor(vc, text);
      }
      try { vc.collapseToEnd(); } catch (e) { /* a detoured edit can leave the snapshot cursor dead; the text is in */ }
      return { inserted: text, replaced: snap.selectedText, operation: snap.selectedText ? 'replace-selection' : 'insert-suffix' };
    });
    return Object.assign(result, { revision: currentReviewRevision() });
  },
  set_host_context_menu(p) {
    hostContextMenu = { enabled: !!(p && p.enabled), maxLength: Math.max(0, Number(p && p.maxLength) || 0) };
    return { success: true };
  },
  // Same decision the context menu interceptor made for this right-click, then
  // the final text through the FINAL_TEXT_ACTIONS view (see runAgentCommandInMarginView).
  get_context_menu_context(p) {
    if (!hostHandlesContextMenu()) return completionUnavailable('native-menu');
    return runAgentCommandInMarginView('get_completion_context', function () { return captureCompletion(p && p.radius); });
  },
  accept_completion(p) {
    const checked = checkCompletion(p.token);
    if (!checked.success) return checked;
    if (checked.snapshot.selectedText) return completionUnavailable('selection');
    const prefix = p.prefix, text = p.text;
    if (typeof prefix !== 'string' || !prefix || typeof text !== 'string'
      || text.length <= prefix.length || text.indexOf(prefix) !== 0 || /[\r\n]/.test(text)
      || !checked.snapshot.before.endsWith(prefix)) return completionUnavailable('invalid-completion');
    const suffix = text.slice(prefix.length);
    return completionEdit('补全文字', function () {
      const vc = checked.cursor;
      vc.getText().insertString(vc, suffix, false);
      vc.collapseToEnd();
      return { inserted: suffix, text: text };
    });
  },
  insert_completion_content(p) {
    const checked = checkCompletion(p.token);
    if (!checked.success) return checked;
    const text = p.text == null ? '' : p.text;
    const rows = p.rows;
    if (typeof text !== 'string' || (!text && !rows)) return completionUnavailable('invalid-content');
    if (rows != null && (!Array.isArray(rows) || !rows.length || rows.length > 200
      || rows.some(function (r) { return !Array.isArray(r) || !r.length || r.length > 20
        || r.some(function (c) { return typeof c !== 'string'; }); }))) return completionUnavailable('invalid-table');
    // 表后摆位依赖正文枚举；不允许在表格/脚注/页眉中偷偷插入嵌套表。
    if (rows) {
      try { if (paraKeyOf(xModel.getText(), checked.cursor.getStart()) < 0) return completionUnavailable('table-requires-body'); }
      catch (e) { return completionUnavailable('table-requires-body'); }
    }
    // 「仅替换为正确全称」：真替换选区（教程反馈 43）。删选区与写入在同一个撤销组里，
    // 修订开着时与写作建议同口径走最小差异修订。
    if (p.mode === 'replace-selection') {
      if (rows || !text || /[\r\n]/.test(text) || !checked.snapshot.selectedText) return completionUnavailable('invalid-content');
      return completionEdit('替换为查询结果', function () {
        const vc = checked.cursor;
        let replaced = false, tracked = false;
        try { tracked = !!xModel.getPropertyValue('RecordChanges'); } catch (e) {}
        if (rangeCrossesHiddenDeletion(vc)) {   // db#2244
          const w = writeRangeTracked(vc, text);
          if (w && w.success === false) throw new Error(w.message);
          replaced = true;
        }
        else if (tracked) replaced = applyMinimalRedline(vc, text, true);
        if (!replaced) { vc.setString(''); vc.collapseToEnd(); insertTextAtCursor(vc, text); }
        try { vc.collapseToEnd(); } catch (e) { /* see accept_writing_suggestion */ }
        return { inserted: text, replaced: checked.snapshot.selectedText, operation: 'replace-selection' };
      });
    }
    return completionEdit('插入补全资料', function () {
      const vc = checked.cursor;
      // 外查资料另起一段，落在选区/光标所在段落之后，不拆断原句（教程反馈 107）。
      // 选区原文保留；表格单独占一个空段插入（Writer 把该空段留在表后）。
      const story = vc.getText();
      const paragraphEnd = story.createTextCursorByRange(vc.getEnd());
      paragraphEnd.gotoEndOfParagraph(false);
      vc.gotoRange(paragraphEnd, false);
      const lines = text ? text.replace(/\r\n?/g, '\n').split('\n') : [];
      if (rows) lines.push('');
      for (let i = 0; i < lines.length; i++) {
        story.insertControlCharacter(vc, css.text.ControlCharacter.PARAGRAPH_BREAK, false);
        if (lines[i]) story.insertString(vc, lines[i], false);
      }
      vc.collapseToEnd();
      let name = null;
      if (rows) { const table = insertStyledTable(rows, 1, true); name = table.getName(); }
      return { inserted: text, table: name, operation: 'insert-paragraph-after' };
    });
  },
  // [取消] 宿主对一条在飞的批量命令喊停（reqId 来自 progress 消息）。只置位，
  // 真正停下来要等那条命令跑到下一个批间检查点。
  cancel(p) {
    const id = String(p && p.reqId || '');
    if (!id) return tableFail('cancel: reqId required');
    if (!INFLIGHT[id]) return { success: true, reqId: id, stale: true }; // 已结束/不存在：不置位，免得 CANCELLED 泄漏
    CANCELLED[id] = true;
    return { success: true, reqId: id };
  },
  // [verified] insert at the view cursor (append, not select) — see testInsertText.
  // 带 markdown 标记的文本走剥离转换（**→真粗体、行首 # 剥掉），字体沿用现场格式；
  // 纯文本走原路径不动。
  // replaceSelection:true 是**用户手打**的语义（IME 覆盖层提交时带）：有选区就先删掉
  // 选区、在原位置落字（Word 行为）。不带时仍是「塌到选区末尾追加」——AI / 插件管线
  // 先 select 再 insert_at_cursor 表示「插在后面」，那条契约不能被改掉。
  insert_at_cursor(p) {
    if (p.newParagraph) return insertNewParagraph(p);
    if (nativeKeyDoc()) {
      const text = String(p.text || '');
      // Array.from 按码点切分（split('') 按 UTF-16 code unit，会把 emoji/扩展
      // B 区汉字这类代理对拆成两个孤立半字，逐个投递引擎会收到非法字符）。
      // '\n' 不能当普通字符投递——KeyChar 是 \n 的 KeyEvent 被引擎静默吞掉
      // （success:true 但内容没变），改投 RETURN 键（同 insert_paragraph）；
      // Calc 里 RETURN 会提交当前格并下移一格，所以插入的多段文本在 Calc 里
      // 会落进连续多个格子而不是同一格的多行——这是引擎原生行为，不是 bug。
      const keys = [];
      Array.from(text).forEach(function (ch) {
        if (ch === '\n') keys.push({ key: 'RETURN', ch: '\r' });
        else keys.push({ ch: ch });
      });
      let inputLocation;
      try {
        if (isCalcDoc()) {
          const selected = ctrl.getSelection();
          let address = null;
          if (selected && typeof selected.getCellAddress === 'function') address = selected.getCellAddress();
          else if (selected && typeof selected.getRangeAddress === 'function') {
            const range = selected.getRangeAddress();
            if (range.StartColumn === range.EndColumn && range.StartRow === range.EndRow)
              address = { Sheet: range.Sheet, Column: range.StartColumn, Row: range.StartRow };
          }
          if (address && Number.isInteger(address.Column) && address.Column >= 0 && Number.isInteger(address.Row) && address.Row >= 0) {
            inputLocation = { cell: colLetterOf(address.Column) + (address.Row + 1) };
            try { inputLocation.sheet = String(xModel.getSheets().getByIndex(address.Sheet).getName()); } catch (_) {}
          }
        }
      } catch (_) { /* Unknown location is omitted, never inferred. */ }
      return Object.assign(postNativeKeys(keys), { inserted: text, inputLocation: inputLocation });
    }
    const vc = ctrl.getViewCursor();
    const text = String(p.text || '');
    let collapsed = false;
    try { collapsed = vc.isCollapsed(); } catch (e) {}
    const textOnly = collapsed && text.length > 0 && !/[\r\n\u2028\u2029]/.test(text) && !MD_MARKER_RE.test(text);
    if (textOnly) { textOnlyEditDepth++; textOnlyEdits++; }
    try {
    return typeOverSelection(vc, !!p.replaceSelection, '输入', function () {
      vc.collapseToEnd();
      // 只管用户手打（replaceSelection）的单段纯文本；AI / 插件管线照旧。
      const typedAfterLink = !!p.replaceSelection && text && !/\n/.test(text) && !MD_MARKER_RE.test(text) && atHyperlinkEnd(vc);
      let um = null;
      if (typedAfterLink) { try { um = xModel.getUndoManager(); um.enterUndoContext('输入'); } catch (e) { um = null; } }
      try {
        if (MD_MARKER_RE.test(text)) insertInlineStyled(vc, text);
        else insertTextAtCursor(vc, text);
        if (typedAfterLink) detachTypedFromHyperlink(vc, text);
      } finally { if (um) { try { um.leaveUndoContext(); } catch (e) {} } }
      vc.collapseToEnd();
      return Object.assign({ success: true, inserted: text }, verifySnapshot());
    }, text);
    } finally { if (textOnly) textOnlyEditDepth--; }
  },
  // [verified] replace selection if any, else insert at cursor. '\n' in the new
  // text becomes a paragraph break (insertTextAtCursor).
  replace_selection(p) {
    const rawText = String((p && p.text) || '');
    // 调用方带了 expectedText = 它以为选中的原文：与实时选区不符就拒绝，不在错位置落修订。
    // 与下面的写入同一条命令内完成，核对到改写之间没有别的命令能挪动选区。
    if (p && typeof p.expectedText === 'string' && p.expectedText) {
      const norm = function (t) { return String(t || '').replace(/\r\n?/g, '\n').trim(); };
      const cur = EXEC.get_selection({});
      // 模型手里的选区原文最多 2000 字（后端截断）；长选区按前缀核对，否则永远对不上。
      const live = norm(cur && cur.text), want = norm(p.expectedText);
      if (live !== want && !(want.length >= 1900 && live.startsWith(want.slice(0, 1900)))) {
        const msg = '当前选区与 expectedText 不符（用户可能已挪动选区），未执行替换；请改用 doc_replace_at_anchor，或重新 doc_get_cursor_context 核对后再试';
        return { success: false, error: msg, message: msg, currentSelection: String((cur && cur.text) || '').slice(0, 200) };
      }
    }
    if (typeof isCalcDoc === 'function' && isCalcDoc() && typeof activeCalcSelection === 'function') {
      const selection = calcClipboardSelection();
      const lines = rawText.replace(/\r\n/g, '\n').replace(/\r/g, '\n').split('\n');
      if (lines.length > 1 && lines[lines.length - 1] === '') lines.pop();
      const rows = (lines.length ? lines : ['']).map(function (ln) { return ln.split('\t'); });
      const r = EXEC.sheet_write_cells({
        sheet: selection.sheet.getName(),
        startCell: colLetterOf(selection.address.StartColumn) + (selection.address.StartRow + 1),
        rows: rows,
      });
      return Object.assign({}, r, { text: rawText });
    }
    if (typeof isImpressDoc === 'function' && isImpressDoc()) {
      // Retain the model-edit contract used by plugins/AI. Only the real
      // clipboard bridge targets the live outliner/caret instead of a shape.
      if (!p.clipboard) {
        const ctx = activeImpressContext(p.shapeName);
        if (ctx && ctx.selectedShape && ctx.selectedShapeName) return Object.assign({}, EXEC.slide_set_shape_text({
          slideNumber: ctx.slideNumber, shapeName: ctx.selectedShapeName, text: rawText,
        }), { text: rawText });
        return slideFail('请先选择要替换的文本框');
      }
      // A live Impress outliner owns its text while editing. Mutating the shape
      // model reports success but is overwritten by that outliner. Use the same
      // native input route as typing, preserving the caret, selection and format.
      const selection = ctrl.getSelection();
      if (!selection) return slideFail('请先双击文本框，把光标放在要粘贴的位置');
      const keys = Array.from(rawText.replace(/\r\n?/g, '\n')).map(function (ch) {
        return ch === '\n' ? { key: 'RETURN', ch: '\r' } : ch === '\t' ? { key: 'TAB', ch: '\t' } : { ch: ch };
      });
      return Object.assign(postNativeKeys(keys), { text: rawText });
    }
    const vc = ctrl.getViewCursor(), title = p && p.clipboard ? '粘贴' : '替换';
    const cells = editSelectedCells(String((p && p.text) || ''), title);
    if (cells) return cells.success === false ? cells : Object.assign({ success: true, text: cells.text }, verifySnapshot());
    return acrossHiddenMark(function () {
    // the delete and the insert are one undo step in every view (dev-board#2251)
    let um = null;
    try { um = xModel.getUndoManager(); um.enterUndoContext(title); } catch (e) { um = null; }
    // One paste may contain hundreds of paragraphs. Batch native layout and
    // JS modify callbacks for the entire replacement, including tracked edits.
    lockModel();
    try {
      // 最小修订颗粒度：选区与新文本只差几个字时，只对差异字符落修订。仅在修订
      // 模式开启时启用——RecordChanges 关闭意味着调用方要的是硬替换（如测试 reset）。
      let rcOn = false; try { rcOn = !!xModel.getPropertyValue('RecordChanges'); } catch (e) {}
      // inside one table cell the view cursor reads '': work on the controller's range there (dev-board#2268)
      const cell = cellTextSelection(vc);
      try {
        const sel = cell || vc;
        if (rcOn && (sel.getString() || '').length > 0 && applyMinimalRedline(sel, p.text || '', true)) {
          vc.collapseToEnd();
          return Object.assign({ success: true, text: String(p.text || '') }, verifySnapshot());
        }
        if ((sel.getString() || '').length > 0 && !(!rcOn && untrackedFinal() && deleteShownOnly(sel))) sel.setString(''); // drop the selection (tracked)
      } finally { releaseUno(cell); }
      vc.collapseToEnd();
      insertTextAtCursor(vc, p.text || '');
      vc.collapseToEnd();
      return Object.assign({ success: true, text: String(p.text || '') }, verifySnapshot());
    } finally { unlockModel(); if (um) { try { um.leaveUndoContext(); } catch (e) {} } }
    }, title, true);
  },
  // [verified] model-native search + redline (RFC §0.2: no integer offsets).
  // 全部替换走引擎原生 replaceAll（见 nativeTrackedReplaceAll：150 命中 0.2s）；
  // 只替首处 / 纯插入走逐命中路径：先 findAll 收齐命中（都是活的 XTextRange，
  // 改前面的不影响后面的），只在结束时滚到首处；命中 > 50 时按 30 一批，批间发
  // progress / 检查 cancel（见 batchBreak）。
  async find_replace(p) {
    if (typeof isCalcDoc === 'function' && isCalcDoc()) {
      const findVal = p && (p.find != null ? p.find : p.findText);
      const replaceVal = p && (p.replace != null ? p.replace : p.replaceText);
      const r = EXEC.sheet_find_replace({
        find: findVal != null ? String(findVal) : '',
        replace: replaceVal != null ? String(replaceVal) : '',
        matchCase: !!(p && p.matchCase),
        maxReplacements: (p && p.replaceAll === false) ? 1 : undefined,
        sheet: p && p.sheet,
        range: p && p.range,
      });
      if (r && r.success) r.total = r.replaced || 0;
      return r;
    }
    if (typeof isImpressDoc === 'function' && isImpressDoc()) {
      const searchVal = p && (p.searchText != null ? p.searchText : p.findText);
      const replaceVal = p && (p.replaceText != null ? p.replaceText : p.replace);
      const r = EXEC.slide_replace_text({
        searchText: searchVal != null ? String(searchVal) : '',
        replaceText: replaceVal != null ? String(replaceVal) : '',
        all: !p || p.replaceAll !== false,
        slideNumber: p && (p.slideNumber != null ? p.slideNumber : (p.slideIndex != null ? Number(p.slideIndex) + 1 : undefined)),
      });
      if (r && r.success) r.total = r.replaced || 0;
      return r;
    }
    if (!p.__agent) xModel.setPropertyValue('RecordChanges', true); // the AI's: see runTracked
    const model = xModel, marks = { on: 0, off: 0, unknown: 0 }; // read in the document written to, at each write
    const all = p.replaceAll !== false;
    const replaceText = String(p.replaceText || '');
    if (all) {
      // 颗粒度门槛（dev-board#365）：findText→replaceText 的差异不止一块时，原生
      // replaceAll 只能整块替换中段，会把两处改动之间没改的字一起删了重打；
      // 这种改走下面的逐命中路径，每处 applyMinimalRedline 按字符落修订。
      // final-text view: the per-hit path, which keeps another reviewer's hidden deletions (writeRangeTracked)
      const fast = !finalViewTracked() && replaceAllIsSingleBlock(p.findText, replaceText)
        ? nativeTrackedReplaceAll(String(p.findText || ''), replaceText, !!p.matchCase)
        : null;
      if (fast) {
        noteMark(marks, model, fast.n);
        invalidateParaIndex();
        return Object.assign({ success: true, replaced: fast.n, total: fast.n }, marksReceipt(marks, model));
      }
    }
    const sd = xModel.createSearchDescriptor();
    sd.setSearchString(String(p.findText || ''));
    // matchCase 是后加的可选项（自建查找替换面板要它）；不传时行为与从前一致。
    try { sd.setPropertyValue('SearchCaseSensitive', !!p.matchCase); } catch (e) {}
    const hits = [];
    if (all) {
      const found = xModel.findAll(sd);
      const cnt = found ? found.getCount() : 0;
      for (let i = 0; i < cnt; i++) hits.push(found.getByIndex(i));
    } else {
      const first = xModel.findFirst(sd);
      if (first !== null) hits.push(first);
    }
    const total = hits.length;
    const BATCH = 30, batched = total > 50;
    let n = 0, cancelled = false;
    // one undo step for the whole replace, as Word does (review of #2320): the batches yield between them, so the
    // context stays open across them, as the model lock does
    let um = null;
    try { um = xModel.getUndoManager(); um.enterUndoContext('全部替换'); } catch (e) { um = null; }
    lockModel();
    try {
      for (let i = 0; i < total; i++) {
        if (batched && i > 0 && i % BATCH === 0) {
          if (await batchBreak(p, n, total)) { cancelled = true; break; }
        }
        const hit = hits[i];
        const w = writeRangeTracked(hit, replaceText);
        if (!w || w.success !== false) { n++; noteMark(marks, model, 1); }
      }
    } finally { unlockModel(); if (um) { try { um.leaveUndoContext(); } catch (e) {} } }
    if (batched && !cancelled) postProgress(p, n, total); // 取消时批间那帧已报过同一个 done
    if (hits[0]) selectVisibly(hits[0]); // 拟人：结束时视图停在第一处改动
    invalidateParaIndex();
    const r = Object.assign({ success: true, replaced: n, total: total }, marksReceipt(marks, model));
    if (cancelled) { r.cancelled = true; r.done = n; }
    return r;
  },
  // [verified] current selection text (anchor, not integer offset).
  get_selection(p = {}) {
    if (typeof isCalcDoc === 'function' && isCalcDoc()) {
      const selection = calcClipboardSelection();
      const a = selection.address;
      const cells = (a.EndRow - a.StartRow + 1) * (a.EndColumn - a.StartColumn + 1);
      if (cells > 50000) return slideFail('所选区域超过 50,000 个单元格，请缩小范围后复制；未复制或删除任何内容');
      // One UNO range read instead of thousands of per-cell bridge calls.
      const rows = Array.from(selection.range.getDataArray());
      const text = rows.map(function (row) {
        return Array.from(row).map(function (value) { return value == null ? '' : String(value); }).join('\t');
      }).join('\n');
      return { success: true, text: text, hasSelection: true };
    }
    if (typeof isImpressDoc === 'function' && isImpressDoc()) {
      if (!p.clipboard) {
        const ctx = activeImpressContext();
        const text = ctx && ctx.selectedShape ? shapeText(ctx.selectedShape) : '';
        return { success: true, text: text, hasSelection: text.length > 0 };
      }
      const selection = ctrl.getSelection();
      // Only a selected text range is clipboard text. A shape collection also
      // appears for a collapsed caret; copying its whole text would cut data
      // outside the user's selection. Object clipboard is not this text bridge.
      const text = selection && typeof selection.getString === 'function'
        && typeof selection.getShapeType !== 'function' ? String(selection.getString() || '') : '';
      return { success: true, text: text, hasSelection: text.length > 0 };
    }
    const sel = ctrl.getSelection();
    let text = '';
    try {
      if (sel && typeof sel.getByIndex === 'function' && sel.getCount() > 0) text = shownString(sel.getByIndex(0));   // Final: without the deletions layout hides
      else if (sel && typeof sel.getString === 'function') text = sel.getString();
    } catch (e) {}
    return { success: true, text: text, hasSelection: text.length > 0 };
  },
  // [verified] locate matches via XSearchable; return count + texts (anchors held
  // worker-side in the real impl — NOT integer offsets exposed to the model).
  // [verified] locate matches and return STABLE ANCHORS (bookmark ids), not
  // integer offsets (§0.2). Downstream set_selection/replace_at_position take
  // these anchorIds. Collect ranges first, then bookmark, so anchoring doesn't
  // perturb the findNext iteration.
  find_text_locations(p) {
    const sd = xModel.createSearchDescriptor();
    sd.setSearchString(String(p.keyword || ''));
    try { sd.setPropertyValue('SearchCaseSensitive', !!p.matchCase); } catch (e) {}
    // 上限 50（原 200）：每个匹配要插一个书签 + 6 次光标遍历，全在 office 线程上
    // 同步执行，200 个匹配足以把 Qt 事件循环冻住好几秒（修订期假死的贡献因素）。
    // 消歧一个目标用不到 50 个候选；批量替换走 find_replace。
    const ranges = [];
    const fallbackMetas = [];
    let hit = xModel.findFirst(sd);
    while (hit !== null && ranges.length < 50) { ranges.push(hit); hit = xModel.findNext(hit, sd); }
    let truncated = hit !== null;
    // 若 XSearchable 未命中，而查询词含自动编号前缀（如「第一条 服务内容」「1.1 乙方义务」或「第一条」），
    // 回退扫描段落的 ListLabelString + 正文合并文本。
    if (ranges.length === 0 && typeof findNumberedParagraphRanges === 'function') {
      const fb = findNumberedParagraphRanges(String(p.keyword || ''), !!p.matchCase, 50);
      for (let k = 0; k < fb.hits.length; k++) {
        ranges.push(fb.hits[k].range);
        fallbackMetas.push(fb.hits[k]);
      }
      if (fb.truncated) truncated = true;
    }
    // Each match carries DISAMBIGUATION CONTEXT (chars before/after + enclosing
    // paragraph), so the AI can tell identical hits apart BEFORE editing — the
    // WPS-era "replaced the wrong one" class of bug dies here.
    const tableNames = [];
    const matches = ranges.map(function (r, i) {
      let anchorId = null;
      try { anchorId = anchorBookmark(r); } catch (e) {}
      const ctx = contextAround(r, 40);
      const paragraph = paragraphTextOf(r) || '';
      const meta = fallbackMetas[i] || null;
      const item = {
        matchIndex: i, anchorId: anchorId, text: r.getString(),
        contextBefore: ctx.before, contextAfter: ctx.after,
        paragraph: paragraph.slice(0, 160),
        paragraphLength: paragraph.length, paragraphTruncated: paragraph.length > 160,
      };
      if (meta) {
        item.paragraphIndex = meta.paragraphIndex;
        item.numbering = meta.numbering;
        item.matchedViaNumberingLabel = true;
      }
      const cell = tableCellOf(r, tableNames);
      if (cell) item.tableCell = cell;
      return item;
    });
    // XSearchable hits stay live marks the engine updates on every later edit until released (dev-board#2166).
    // Fallback ranges can be the shared paragraph index's own objects: never release those.
    if (!fallbackMetas.length) releaseUno.apply(null, ranges);
    releaseUno(hit);
    const res = { success: true, count: matches.length, matches: matches };
    if (truncated) { res.truncated = true; res.note = '匹配超过 50 个，仅返回前 50——请用更长的关键词缩小范围，或用 find_replace 批量处理'; }
    return res;
  },
  // [verified-extend] replace the Nth (0-based) match under RecordChanges.
  replace_nth_match(p) {
    if (!p.__agent) xModel.setPropertyValue('RecordChanges', true); // the AI's: see runTracked
    const sd = xModel.createSearchDescriptor();
    sd.setSearchString(String(p.findText || ''));
    const idx = Number(p.matchIndex) || 0;
    let hit = xModel.findFirst(sd), i = 0;
    while (hit !== null) {
      if (i === idx) {
        selectVisibly(hit); // 拟人：先滚到目标位置再动手
        const w = writeRangeTracked(hit, String(p.replaceText || ''));
        if (w && w.success === false) return w;
        return { success: true, replacedIndex: idx };
      }
      hit = xModel.findNext(hit, sd); i++;
    }
    return { success: false, message: 'match index out of range: ' + idx + ' (found ' + i + ')' };
  },
  // [verified-extend] delete the Nth match (replace with empty) under RecordChanges.
  delete_match(p) {
    if (!p.__agent) xModel.setPropertyValue('RecordChanges', true); // the AI's: see runTracked
    const sd = xModel.createSearchDescriptor();
    sd.setSearchString(String(p.findText || ''));
    const idx = Number(p.matchIndex) || 0;
    let hit = xModel.findFirst(sd), i = 0;
    while (hit !== null) {
      if (i === idx) {
        selectVisibly(hit); // 拟人：先滚到目标位置再删
        const w = writeRangeTracked(hit, '');
        if (w && w.success === false) return w;
        return { success: true, deletedIndex: idx };
      }
      hit = xModel.findNext(hit, sd); i++;
    }
    return { success: false, message: 'match index out of range: ' + idx };
  },
  // [verified-extend] delete all/first occurrences under RecordChanges.
  delete_text(p) {
    if (!p.__agent) xModel.setPropertyValue('RecordChanges', true); // the AI's: see runTracked
    const sd = xModel.createSearchDescriptor();
    sd.setSearchString(String(p.text || ''));
    const all = p.deleteAll !== false;
    let hit = xModel.findFirst(sd), n = 0;
    return inUndoStep('删除', function () {
    while (hit !== null) {
      selectVisibly(hit); // 拟人：视图滚到正在删除的位置
      const w = writeRangeTracked(hit, '');
      if (!w || w.success !== false) n++;
      if (!all) break;
      // a detoured delete can leave the hit dead (its end crossed another reviewer's redline): go on from the caret
      try { hit = xModel.findNext(hit, sd); } catch (e) { hit = xModel.findNext(ctrl.getViewCursor().getEnd(), sd); }
    }
    return { success: true, deleted: n };
    });
  },
  // [verified-extend] read the Nth (0-based) paragraph's text.
  get_paragraph(p) {
    const idx = Number(p.index) || 0;
    const el = paraAt(idx);
    if (!el) return { success: false, message: 'paragraph index out of range: ' + idx + ' (count ' + getParaIndex().total + ')' };
    return { success: true, index: idx, text: el.getString(), numbering: paragraphNumberingOf(el) };
  },
  // [verified-extend] modify the Nth paragraph's text under RecordChanges.
  modify_paragraph(p) {
    if (!p.__agent) xModel.setPropertyValue('RecordChanges', true); // the AI's: see runTracked
    const idx = Number(p.index) || 0;
    const el = paraAt(idx);
    if (!el) return { success: false, message: 'paragraph index out of range: ' + idx };
    selectVisibly(el); // 拟人：先跳到目标段落
    // One paragraph may contain dozens of minimal edits. Batch their layout and
    // modified notifications just like find_replace; otherwise each fragment
    // reflows all earlier tracked changes, making successive paragraphs stall.
    lockModel();
    try {
      const w = writeRangeTracked(el, String(p.newText || ''));
      if (w && w.success === false) return w;
    } finally { unlockModel(); }
    const after = el.getString().slice(0, 200);
    invalidateParaIndex();
    return { success: true, index: idx, paragraphAfterEdit: after };
  },
  // [verified-extend] outline = paragraphs carrying a heading style / outline level.
  get_outline() {
    const en = xModel.getText().createEnumeration();
    const outline = []; let i = 0;
    while (en.hasMoreElements()) {
      const el = en.nextElement();
      if (el.supportsService && el.supportsService('com.sun.star.text.Paragraph')) {
        let lvl = 0, style = '';
        try { style = el.getPropertyValue('ParaStyleName') || ''; } catch (e) {}
        try { lvl = el.getPropertyValue('OutlineLevel') || 0; } catch (e) {}
        if (lvl > 0 || /^(Heading|标题)/.test(style)) outline.push({ paragraphIndex: i, level: lvl || 1, style: style, text: el.getString() });
        i++;
      }
    }
    return { success: true, count: outline.length, outline: outline };
  },
  // [感知] contract clause map — group paragraphs into legal clauses by their
  // NUMBERING TEXT (第X条 / 第X章 / 一、), NOT by Word heading styles: contracts
  // rarely use heading styles, which is why get_outline sees nothing there and
  // the model degraded to counting paragraphs/lines as "clauses".
  get_clauses() {
    const RE_TIAO   = /^\s*第[一二三四五六七八九十百千零〇0-9１-９]+\s*条/;       // 第X条 — the clause proper
    const RE_ZHANG  = /^\s*第[一二三四五六七八九十百千零〇0-9１-９]+\s*[章节编]/;  // 第X章/节/编 — section above clauses
    const RE_ENUM   = /^\s*[一二三四五六七八九十]{1,3}\s*、/;                      // 一、 二、 — top-level enum many contracts use
    const RE_PAREN  = /^\s*[（(][一二三四五六七八九十]{1,3}[）)]/;                  // （一）（二） — fallback enum
    const RE_ARABIC = /^\s*\d{1,2}\s*[.．、]\s*(?!\d)\S/;                          // 1. / 1、 — top-level numeric clause
    const marks = []; let total = 0;
    eachParagraph(function (el, i) {
      total = i + 1;
      const raw = el.getString() || '';
      let label = '';
      if (el && typeof el.getPropertyValue === 'function') {
        try {
          if (el.getPropertyValue('NumberingIsNumber') !== false) {
            const lbl = el.getPropertyValue('ListLabelString');
            if (typeof lbl === 'string') label = lbl.trim();
          }
        } catch (e) {}
      }
      const trimmedRaw = raw.trim();
      const t = (label && trimmedRaw.indexOf(label) !== 0)
        ? (label + (!/[、.．:：）)\s]$/.test(label) && trimmedRaw ? ' ' : '') + raw)
        : raw;
      let type = null;
      if (RE_TIAO.test(t)) type = 'tiao';
      else if (RE_ZHANG.test(t)) type = 'zhang';
      else if (RE_ENUM.test(t)) type = 'enum';
      else if (RE_PAREN.test(t) && t.trim().length <= 60 && !/[。；;]$/.test(t.trim())) type = 'paren';
      else if (RE_ARABIC.test(t) && t.trim().length <= 45 && !/[。；;]$/.test(t.trim())) type = 'arabic';
      if (type) marks.push({ index: i, type: type, text: t, autoNumbered: !!label, listLabel: label || null });
      return false;
    });
    // Granularity: 第X条 wins when present (一、 then is usually a sub-item);
    // otherwise fall back to 一、, then （一）, then 1. as the clause level. 章/节 always kept.
    const hasTiao = marks.some(function (m) { return m.type === 'tiao'; });
    const hasEnum = marks.some(function (m) { return m.type === 'enum'; });
    const hasParen = marks.some(function (m) { return m.type === 'paren'; });
    const primaryType = hasTiao ? 'tiao' : (hasEnum ? 'enum' : (hasParen ? 'paren' : 'arabic'));
    const boundaries = marks.filter(function (m) {
      return m.type === 'zhang' || m.type === primaryType;
    });
    const clauses = [];
    for (let k = 0; k < boundaries.length && clauses.length < 300; k++) {
      const b = boundaries[k];
      const end = (k + 1 < boundaries.length) ? boundaries[k + 1].index - 1 : total - 1;
      const line = b.text.trim();
      const re = b.type === 'tiao' ? RE_TIAO : (b.type === 'zhang' ? RE_ZHANG : (b.type === 'enum' ? RE_ENUM : (b.type === 'paren' ? RE_PAREN : /^\s*\d{1,2}\s*[.．、]/)));
      const m = line.match(re);
      const item = {
        no: (m ? m[0] : line.slice(0, 8)).trim(),
        type: b.type,
        title: line.slice(0, 60),
        startParagraph: b.index,
        endParagraph: end,
        paragraphCount: end - b.index + 1,
      };
      if (b.autoNumbered) {
        item.autoNumbered = true;
        item.listLabel = b.listLabel;
      }
      clauses.push(item);
    }
    const firstBoundary = boundaries.length ? boundaries[0].index : total;
    const granLabel = hasTiao ? '第X条' : (hasEnum ? '一、二、…' : (hasParen ? '（一）（二）…' : (boundaries.length ? '1. 2. …' : 'none')));
    return {
      success: true, totalParagraphs: total, clauseCount: clauses.length,
      totalClauseCount: boundaries.length, truncated: boundaries.length > clauses.length,
      ...(boundaries.length > clauses.length ? {
        nextStartParagraph: boundaries[clauses.length].index,
        note: '条款目录超过 300 条，仅返回前 300 条；totalClauseCount 是完整目录数量。请从 nextStartParagraph 用 get_document_text 继续读取正文。',
      } : {}),
      granularity: granLabel,
      // 0..preambleParagraphs-1 = 首部（合同名称/当事人信息），不属于任何条款
      preambleParagraphs: firstBoundary,
      clauses: clauses,
    };
  },
  // [verified-extend] move the view cursor to doc start/end (line/para/bookmark nav = TODO anchor).
  goto(p) {
    const vc = ctrl.getViewCursor();
    const type = String(p.type || '');
    if (type === 'start') vc.gotoStart(false);
    else if (type === 'end') vc.gotoEnd(false);
    else return { success: false, message: 'goto type not supported yet: ' + type + ' (anchor-based nav TODO, §0.2)' };
    return { success: true, type: type };
  },
  // [verified] §0.2 anchor-based selection. Takes {anchor} (a bookmark id from
  // find_text_locations), NOT integer offsets — those are rejected on purpose.
  set_selection(p) {
    if (!p.anchor) return { success: false, message: 'set_selection requires {anchor}; integer offsets unsupported (§0.2)' };
    const range = anchorRange(String(p.anchor));
    if (!range) return { success: false, message: 'anchor not found: ' + p.anchor };
    const anchorError = anchorEditError(p.anchor, range);
    if (anchorError) return { success: false, error: anchorError, message: anchorError };
    // 拟人：光标跳过去、视图滚过去、选区亮出来 — 用户看得见 AI 在操作哪里。
    if (!selectVisibly(range)) return { success: false, message: 'could not select anchor: ' + p.anchor };
    const ctx = contextAround(range, 40);
    return { success: true, anchor: p.anchor, text: range.getString(), contextBefore: ctx.before, contextAfter: ctx.after };
  },
  // [verified] §0.2 anchor-based replace, under RecordChanges (redline).
  replace_at_position(p) {
    if (!p.anchor) return { success: false, message: 'replace_at_position requires {anchor}; integer offsets unsupported (§0.2)' };
    if (!p.__agent) xModel.setPropertyValue('RecordChanges', true); // the AI's: see runTracked
    const range = anchorRange(String(p.anchor));
    if (!range) return { success: false, message: 'anchor not found: ' + p.anchor };
    const anchorError = anchorEditError(p.anchor, range);
    if (anchorError) return { success: false, error: anchorError, message: anchorError };
    // 只管 AI 锚点（与 anchorEditError 同口径）；插件自己的书签替换不受影响
    const around = String(p.anchor).startsWith(ANCHOR_PREFIX) ? contextAround(range, 200) : null;
    const shownAnchor = around ? shownString(range) : '';
    const echo = around && outsideAnchorEcho(shownAnchor, around.before, around.after, p.newText);
    if (echo) {
      const echoError = echoEditError(shownAnchor, echo, finalParagraphTextOf(range));
      return { success: false, error: echoError, message: echoError };
    }
    if (!selectVisibly(range)) return { success: false, message: 'could not select anchor: ' + p.anchor };
    const newText = String(p.newText || '');
    let done = null;
    lockModel(); // as in modify_paragraph: without it every piece lays out the whole paragraph again
    try { done = writeRangeTracked(range, newText); } finally { unlockModel(); }
    if (done && done.success === false) return done;
    // Keep the excerpt budget, but expose whether verification needs a full paragraph read.
    // (After a detour around a hidden deletion the anchor range can be dead: read the caret's paragraph.)
    let paragraph = '';
    try { paragraph = finalParagraphTextOf(range) || ''; } catch (e) { paragraph = ''; }
    if (!paragraph) { try { paragraph = finalParagraphTextOf(ctrl.getViewCursor()) || ''; } catch (e) { paragraph = ''; } }
    let cell = tableCellOf(range);
    if (!cell && !paragraph) { try { cell = tableCellOf(ctrl.getViewCursor()); } catch (e) { /* the edit is done: only its place is missing */ } }
    return Object.assign({ success: true, anchor: p.anchor, newText: String(p.newText || '') },
      { paragraphAfterEdit: paragraph.slice(0, 200), paragraphAfterEditLength: paragraph.length,
        paragraphAfterEditTruncated: paragraph.length > 200 }, cell ? { tableCell: cell } : {});
  },
  // [verified-extend] insert a paragraph break at the view cursor (Enter key in
  // the IME overlay routes here — the overlay's single-line <input> can't make a
  // newline itself). Append, leave cursor collapsed after the break.
  // replaceSelection:true（覆盖层的回车）= Word 语义：选区先被删掉再分段。
  insert_paragraph(p) {
    if (nativeKeyDoc()) return postNativeKeys([{ key: 'RETURN', ch: '\r' }]);
    const vc = ctrl.getViewCursor();
    return typeOverSelection(vc, !!(p && p.replaceSelection), '输入', function () {
      vc.collapseToEnd();
      const xText = vc.getText();   // 同 insertTextAtCursor：单元格里必须用光标自己的 XText
      xText.insertControlCharacter(vc, css.text.ControlCharacter.PARAGRAPH_BREAK, false);
      vc.collapseToEnd();
      return { success: true };
    });
  },
  // [spike] move the view cursor (arrow keys in the IME overlay route here — the
  // overlay's single-line <input> would otherwise navigate the empty input, not
  // the document). left/right are text-flow steps (XTextCursor.goLeft/goRight),
  // up/down are visual lines (XViewCursor.goUp/goDown). extend=true (Shift+arrow)
  // grows the selection. No content change, so no RecordChanges.
  move_cursor(p) {
    const dir = String(p.dir || '');
    const ex = !!p.extend;
    if (nativeKeyDoc()) {
      if (!NATIVE_ARROWS[dir]) return { success: false, message: 'move_cursor: unsupported dir: ' + dir };
      return Object.assign(postNativeKeys([{ key: NATIVE_ARROWS[dir], shift: ex }]), { dir: dir, extend: ex });
    }
    const vc = ctrl.getViewCursor();
    switch (dir) {
      case 'left': vc.goLeft(1, ex); break;
      case 'right': vc.goRight(1, ex); break;
      case 'up': vc.goUp(1, ex); break;
      case 'down': vc.goDown(1, ex); break;
      default: return { success: false, message: 'move_cursor: unsupported dir: ' + dir };
    }
    return { success: true, dir: dir, extend: ex };
  },
  // Backspace / Delete (IME overlay control keys) — routed through Writer's OWN
  // key dispatch (.uno:SwBackspace / .uno:Delete), NOT hand-rolled goLeft+
  // setString. WHY: RecordChanges is ON since boot, and setString('') on
  // pre-existing (non-own-insert) text only MARKS it as a delete redline — the
  // view cursor never advances past the marked char, so every further Backspace
  // re-selected the SAME char and deletion jammed after one press (headless-
  // verified). The engine dispatch owns revision semantics: mark + step past for
  // original text, hard-delete for own unaccepted inserts, selection-aware.
  delete_backward(p = {}) {
    if (p.clipboard && isCalcDoc()) {
      const selected = calcClipboardSelection();
      // Clear only values, dates, strings and formulas; keep cell formatting.
      selected.range.clearContents(1 | 2 | 4 | 16);
      return { success: true };
    }
    if (nativeKeyDoc()) return postNativeKeys([{ key: 'BACKSPACE', ch: '\b' }]);
    stepOverCommentEnds(false);
    // a cut (clipboard) is a selection edit: the cell gate applies; a key is left as it was (db#2259)
    const r = deleteKey(false, function () { dispatchUno('.uno:SwBackspace'); }, !!p.clipboard);
    if (r && r.success === false) return r;
    return { success: true };
  },
  delete_forward() {
    if (nativeKeyDoc()) return postNativeKeys([{ key: 'DELETE', ch: String.fromCharCode(127) }]);
    stepOverCommentEnds(true);
    deleteKey(true, function () { dispatchUno('.uno:Delete'); });
    return { success: true };
  },
  // Tab / Shift+Tab（IME 覆盖层转发的唯一 Tab 动作）。Word/Writer 语义：光标在
  // 表格里 = 跳到下一格/上一格，正文里才插制表符。判定必须在 worker 做——宿主
  // 拿不到光标属于哪个 story（dev-board#627 的次生问题：#627 之前覆盖层无条件
  // 插制表符，在单元格里因 RuntimeException 静默失败＝看着像没反应；改用
  // vc.getText() 之后它会真插进去，修订态下还多一条修订）。
  tab_key(p) {
    const shift = !!(p && p.shift);
    if (nativeKeyDoc()) return Object.assign(postNativeKeys([{ key: 'TAB', ch: '\t', shift: shift }]), { shift: shift });
    const vc = ctrl.getViewCursor();
    let cell = null;
    try { cell = vc.getPropertyValue('Cell'); } catch (e) {}
    if (!cell) {
      // tab_key 只有覆盖层（用户手打）会发，按 Word 语义覆盖选区。
      return typeOverSelection(vc, true, '输入', function () {
        vc.collapseToEnd();
        insertTextAtCursor(vc, '\t');
        vc.collapseToEnd();
        return Object.assign({ success: true, inTable: false, inserted: '\t' }, verifySnapshot());
      });
    }
    dispatchUno(shift ? '.uno:JumpToPrevCell' : '.uno:JumpToNextCell');
    return { success: true, inTable: true, shift: shift, cell: viewCursorCellName() };
  },
  // Overlay shortcut keys (Cmd/Ctrl+A/B/I/U, Home/End) — see UI_COMMANDS.
  ui_command(p) {
    const name = String(p.name || '');
    if (name === 'format_painter_once' || name === 'format_painter_sticky' || name === 'format_painter_off') {
      return setFormatPainter(name.slice('format_painter_'.length));
    }
    // 格式刷开着时 Esc 只关格式刷（Word 语义），不顺手取消选区。
    if (name === 'escape' && formatPainterOn()) return setFormatPainter('off');
    if (NATIVE_UI_KEYS[name] && nativeKeyDoc()) {
      const r = postNativeKeys([{ key: NATIVE_UI_KEYS[name], shift: /_sel$/.test(name) }]);
      if (name === 'escape' && isCalcDoc()) restoreFullScreenSoon();
      return Object.assign(r, { name: name });
    }
    if (name === 'escape') return deselect();
    const url = UI_COMMANDS[name];
    if (!url) return { success: false, message: 'ui_command not allowed: ' + (p.name || '') };
    if (name === 'update_fields' && !(isWriterDoc() && isReviewWritable())) return { success: true, name: name, skipped: true };
    const alignMap = { align_left: 'left', align_center: 'center', align_right: 'right', align_justify: 'justify' };
    // 被拒绝（工作表受保护等）要原样回给工具栏，不能当成功（dev-board#2344）
    const done = (r) => (r && r.success === false ? r : { success: true, name: name });
    if (typeof isCalcDoc === 'function' && isCalcDoc() && typeof activeCalcSelection === 'function') {
      const selInfo = activeCalcSelection();
      const rangeName = selInfo.range || 'A1';
      const cell = selInfo.cell || selInfo.selRange;
      const cf = cell ? cellFormat(cell) : {};
      if (name === 'bold' && typeof EXEC.sheet_format_cells === 'function') {
        return done(EXEC.sheet_format_cells({ range: rangeName, bold: !cf.bold }));
      }
      if (name === 'italic' && typeof EXEC.sheet_format_cells === 'function') {
        return done(EXEC.sheet_format_cells({ range: rangeName, italic: !cf.italic }));
      }
      if (name === 'underline' && typeof EXEC.sheet_format_cells === 'function') {
        return done(EXEC.sheet_format_cells({ range: rangeName, underline: !cf.underline }));
      }
      if (name === 'strikeout' && typeof EXEC.sheet_format_cells === 'function') {
        return done(EXEC.sheet_format_cells({ range: rangeName, strikeout: !cf.strikeout }));
      }
      if (alignMap[name] && typeof EXEC.sheet_format_cells === 'function') {
        const hAlign = alignMap[name] === 'justify' ? 'standard' : alignMap[name];
        return done(EXEC.sheet_format_cells({ range: rangeName, hAlign: hAlign }));
      }
    } else if (typeof isImpressDoc === 'function' && isImpressDoc() && typeof EXEC !== 'undefined' && typeof EXEC.slide_format_text === 'function') {
      const ctx = typeof activeImpressContext === 'function' ? activeImpressContext(p && p.shapeName) : null;
      if (ctx && ctx.selectedShape && ctx.selectedShapeName) {
        const cur = (typeof shapeCharFormat === 'function' ? shapeCharFormat(ctx.selectedShape) : null) || {};
        if (name === 'bold') {
          return done(EXEC.slide_format_text({ slideNumber: ctx.slideNumber, shapeName: ctx.selectedShapeName, bold: !cur.bold }));
        }
        if (name === 'italic') {
          return done(EXEC.slide_format_text({ slideNumber: ctx.slideNumber, shapeName: ctx.selectedShapeName, italic: !cur.italic }));
        }
        if (name === 'underline') {
          return done(EXEC.slide_format_text({ slideNumber: ctx.slideNumber, shapeName: ctx.selectedShapeName, underline: cur.underline ? 'none' : 'single' }));
        }
        if (name === 'strikeout') {
          const curStrike = !!(cur.strikethrough != null ? cur.strikethrough : cur.strikeout);
          return done(EXEC.slide_format_text({ slideNumber: ctx.slideNumber, shapeName: ctx.selectedShapeName, strikethrough: !curStrike }));
        }
        if (alignMap[name]) {
          return done(EXEC.slide_format_text({ slideNumber: ctx.slideNumber, shapeName: ctx.selectedShapeName, alignment: alignMap[name] }));
        }
      }
    }
    dispatchUno(url);
    if (name === 'page_down' || name === 'page_up') {
      try { if (typeof Module !== 'undefined' && typeof Module.resumeMainLoop === 'function') Module.resumeMainLoop(); } catch (e) {}
    }
    return { success: true, name: name };
  },
  // 自建查找栏的「上一个/下一个」。**不用 find_text_locations**——那条路每个匹配
  // 插一个书签当锚点，书签会跟着文档存进 docx，用户只是搜个词不该在文件里留下
  // 一堆书签。这里全程用 findFirst/findNext 枚举，只动视图光标。
  //
  // 上一个：UNO 没有 findPrevious，所以按文档序收齐全部匹配（上限 500，再多的
  // 文档里逐个跳也没意义），再按当前光标位置挑前一个/后一个，到头绕回。
  //
  // 打开证据定位（宿主 consumeLocator）用两个附加参数，同样只读（dev-board#2506）：
  //   fromStart  不看当前光标，从文档开头数（已打开的标签光标停在别处也落得准）；
  //   occurrence 第 n 处（1 起），隐含 fromStart。实际不足 n 处就落第一处并回 occurrenceMissing。
  // Excel 在 fromStart 下按工作表顺序查全部可见表（引文可能不在当前表）；扫描不切活动表，没找到时用户留在原表原格。
  // Writer 另收（dev-board#2513）：extendToWordEnd 匹配截在词中间时选到词尾；contextAbove 上方留几行；
  // 回执带 text（实际选中的文字），宿主据此认出「这是定位造的选区」，不当成用户选区。
  find_navigate(p) {
    const kw = String((p && p.keyword) || '');
    if (!kw) return tableFail('find_navigate requires {keyword}');
    // 定位调用再加一道闸：整段在 disableSetModified 下跑，选区/切表/切页即便被引擎记成修改也不会触发自动保存
    if (p && (p.fromStart || p.occurrence) && !p.__viewOnly) {
      return withViewOnlyChange(function () { return EXEC.find_navigate(Object.assign({}, p, { __viewOnly: true })); });
    }
    const dir = String((p && p.direction) || 'next').toLowerCase();
    const occ = Math.floor(Number(p && p.occurrence));
    const fromStart = !!(p && p.fromStart) || occ >= 1;
    // fromStart 时的目标序号（0 起）：第 occurrence 处，越界落第一处
    const startTarget = function (n) { return occ >= 1 && occ <= n ? occ - 1 : 0; };
    const occMissing = function (n) { return occ >= 1 && occ > n; };
    if (typeof isCalcDoc === 'function' && isCalcDoc()) {
      const matchCase = !!(p && p.matchCase);
      let matches = [], truncated = false, sheetName = '';
      if (fromStart) {
        const sheets = xModel.getSheets();
        const count = sheets.getCount();
        for (let si = 0; si < count && matches.length < 500; si++) {
          // 隐藏表不查（定位不该把用户带进隐藏表）；扫描不切活动表，只有最后选中命中那一格才切
          try { if (!sheets.getByIndex(si).getPropertyValue('IsVisible')) continue; } catch (e) {}
          const r = EXEC.sheet_search({ sheet: String(si), query: kw, matchCase: matchCase, __noActivate: true });
          if (!r || !r.success) continue; // 单表超出扫描上限等：跳过这张表，不整体失败
          for (const h of (r.hits || [])) matches.push({ sheet: r.sheet, cell: h.cell });
          if (r.truncated) truncated = true;
        }
      } else {
        const sr = EXEC.sheet_search({ query: kw, matchCase: matchCase });
        if (!sr || !sr.success) return sr || tableFail('查找失败');
        matches = sr.hits || sr.matches || [];
        truncated = !!sr.truncated;
        sheetName = sr.sheet;
      }
      if (!matches.length) return { success: true, found: false, total: 0 };
      const n = matches.length;
      let target;
      if (fromStart) target = startTarget(n);
      else {
        const curSel = activeCalcSelection();
        let curIdx = -1;
        for (let i = 0; i < matches.length; i++) {
          if ((matches[i].sheet || sheetName) === curSel.sheetName && matches[i].cell === curSel.cellName) {
            curIdx = i;
            break;
          }
        }
        target = dir === 'prev'
          ? (curIdx <= 0 ? n - 1 : curIdx - 1)
          : (curIdx < 0 ? 0 : (curIdx + 1) % n);
      }
      const hit = matches[target];
      const targetSheet = hit.sheet || sheetName;
      EXEC.sheet_select_range({ sheet: targetSheet, range: hit.cell });
      const res = { success: true, found: true, index: target + 1, total: n, truncated: truncated, sheet: targetSheet, cell: hit.cell };
      if (occMissing(n)) res.occurrenceMissing = true;
      return res;
    }
    if (typeof isImpressDoc === 'function' && isImpressDoc()) {
      const pages = slidePages();
      if (!pages) return tableFail('非演示文档');
      const matchCase = !!(p && p.matchCase);
      const needle = matchCase ? kw : kw.toLowerCase();
      const hits = [];
      const totalSlides = pages.getCount();
      for (let s = 0; s < totalSlides; s++) {
        let page = null;
        try { page = pages.getByIndex(s); ensureShapeNames(page); } catch (e) { continue; }
        const cnt = page.getCount();
        for (let i = 0; i < cnt; i++) {
          let sh = null, txt = '', sName = '';
          try {
            sh = page.getByIndex(i);
            txt = typeof shapeText === 'function' ? shapeText(sh) : String(sh.getString() || '');
            sName = String(sh.getName() || '');
          } catch (e) { continue; }
          if (!txt) continue;
          const hay = matchCase ? txt : txt.toLowerCase();
          if (hay.indexOf(needle) >= 0) hits.push({ slideIndex: s, slideNumber: s + 1, shapeIndex: i, shapeName: sName, shape: sh });
        }
      }
      if (!hits.length) return { success: true, found: false, total: 0 };
      const ctx = activeImpressContext();
      let curIdx = -1;
      for (let i = 0; i < hits.length; i++) {
        if (hits[i].slideIndex === ctx.currentSlideIndex && (hits[i].shapeIndex === ctx.selectedShapeIndex || ctx.selectedShapeIndex < 0)) {
          curIdx = i;
          if (hits[i].shapeIndex === ctx.selectedShapeIndex) break;
        }
      }
      const n = hits.length;
      const target = fromStart ? startTarget(n) : dir === 'prev'
        ? (curIdx <= 0 ? n - 1 : curIdx - 1)
        : (curIdx < 0 ? 0 : (curIdx + 1) % n);
      const chosen = hits[target];
      EXEC.slide_goto({ slideNumber: chosen.slideNumber, shapeName: chosen.shapeName });
      try { if (ctrl && ctrl.select) ctrl.select(chosen.shape); } catch (e) {}
      const res = { success: true, found: true, index: target + 1, total: n, truncated: false, slideNumber: chosen.slideNumber, slideIndex: chosen.slideIndex, shapeName: chosen.shapeName, shapeIndex: chosen.shapeIndex };
      if (occMissing(n)) res.occurrenceMissing = true;
      return res;
    }
    const sd = xModel.createSearchDescriptor();
    sd.setSearchString(kw);
    try { sd.setPropertyValue('SearchCaseSensitive', !!(p && p.matchCase)); } catch (e) {}
    const all = [];
    let hit = null;
    try { hit = xModel.findFirst(sd); } catch (e) { return tableFail('查找失败: ' + errStr(e)); }
    while (hit !== null && all.length < 500) {
      all.push(hit);
      try { hit = xModel.findNext(hit, sd); } catch (e) { hit = null; }
    }
    if (!all.length) return { success: true, found: false, total: 0 };
    // 光标当前落在第几个匹配之后（compareRegionStarts(A,B)：A 在 B 前返回 1，
    // 相等返回 0）。跨 XText（表格单元格 vs 正文）会抛，跳过即可——那种匹配
    // 只是定位不到"当前在第几个"，不影响能跳过去。
    //
    // 起点相同要分两种情形，混为一谈会差一个：
    //   - 光标**塌陷**停在某处匹配的起点（如刚 goto 文首，而文首正好是匹配）：
    //     这一处还**没被访问过**，next 就应该落在它身上；
    //   - 光标**带选区**且起点相同：说明它就是刚被选中的当前这一处，next 要跳下一个。
    const vc = ctrl.getViewCursor();
    let collapsed = true;
    try { collapsed = (vc.getString() || '').length === 0; } catch (e) {}
    let curIdx = -1;
    for (let i = 0; i < all.length; i++) {
      let owner = null;
      try {
        owner = all[i].getText();
        const c = owner.compareRegionStarts(all[i], vc);
        if (c > 0) curIdx = i;                       // 严格在光标前 = 已越过
        else if (c === 0 && !collapsed) curIdx = i;  // 起点相同且选中着 = 当前这一处
      } catch (e) {}
      finally { releaseUno(owner); }
    }
    const n = all.length;
    const target = fromStart ? startTarget(n) : dir === 'prev'
      ? (curIdx <= 0 ? n - 1 : curIdx - 1)
      : (curIdx < 0 ? 0 : (curIdx + 1) % n);
    // 打开定位（dev-board#2513）：引文可能在上游被截在词中间（「…prior written con」），
    // extendToWordEnd 把选区补到这个词的末尾；contextAbove 先把视图移到引文上方几行，
    // 再选引文，让条款标题留在视口里，而不是引文贴着视口上沿。
    const extended = p && p.extendToWordEnd ? extendRangeToWordEnd(all[target]) : null;
    const chosen = extended || all[target];
    if (p && p.contextAbove) revealAbove(chosen, 3);
    const selected = selectVisibly(chosen);
    let selText = '';
    if (selected) { try { selText = String(vc.getString() || '').slice(0, 2000); } catch (e) {} }
    releaseUno.apply(null, all); // search hits stay live marks until released (dev-board#2166)
    releaseUno(hit, extended);
    if (!selected) return tableFail('无法选中该匹配');
    const res = { success: true, found: true, index: target + 1, total: n, truncated: n >= 500, text: selText };
    if (occMissing(n)) res.occurrenceMissing = true;
    return res;
  },
  // 视图缩放（触控板捏合 / Cmd+加减号 / 工具栏缩放控件）。
  // {value} 给绝对百分比，{delta} 给相对增量；不传就只读回当前值。
  // ZoomType 必须先切 BY_VALUE——停在「适合页宽」这类自动模式时，引擎会按窗口
  // 重算 ZoomValue，写进去的数当场被覆盖。两个属性都是 sal_Int16，裸 number 会
  // 编组成 long 被严格 setter 拒绝（且常被 try 吞掉），必须走 shortAny。
  // {fit:'width'}：分屏开合后窗格宽度变了（宿主发起），按页宽重算一次，但不超过
  // 用户自己定的缩放（只缩不放）；之后仍是 BY_VALUE，不跟着窗口持续变。仅 Writer：
  // Impress 默认整页适配本就随窗口重算，Calc 没有「页宽」可言。
  set_zoom(p) {
    let vs = null;
    try { vs = ctrl.getViewSettings(); } catch (e) { vs = ctrl; }
    if (!vs || typeof vs.getPropertyValue !== 'function') return { success: false, message: 'no view settings' };
    let cur = 100;
    try { cur = Number(vs.getPropertyValue('ZoomValue')) || 100; } catch (e) {}
    if (p && p.fit === 'width') {
      if (!isWriterDoc()) return { success: true, zoom: cur, fitted: false };
      const pref = zoomPref.model === xModel ? zoomPref.value : cur;
      let fit = pref;
      try {
        vs.setPropertyValue('ZoomType', shortAny(css.view.DocumentZoomType.PAGE_WIDTH));
        fit = Number(vs.getPropertyValue('ZoomValue')) || pref;
      } catch (e) {}
      const next = Math.max(ZOOM_MIN, Math.min(ZOOM_MAX, Math.min(pref, Math.round(fit))));
      try { vs.setPropertyValue('ZoomType', shortAny(css.view.DocumentZoomType.BY_VALUE)); } catch (e) {}
      try { vs.setPropertyValue('ZoomValue', shortAny(next)); }
      catch (e) { return { success: false, message: 'set_zoom 失败: ' + errStr(e) }; }
      zoomPref = { model: xModel, value: pref };
      let applied = next;
      try { applied = Number(vs.getPropertyValue('ZoomValue')) || next; } catch (e) {}
      try {
        const win = ctrl.getFrame && ctrl.getFrame() && ctrl.getFrame().getContainerWindow && ctrl.getFrame().getContainerWindow();
        if (win && typeof win.invalidate === 'function') win.invalidate(0);
      } catch (e) {}
      try { css.awt.Toolkit.create(context).processEventsToIdle(); } catch (e) {}
      try { if (typeof Module !== 'undefined' && typeof Module.resumeMainLoop === 'function') Module.resumeMainLoop(); } catch (e) {}
      return { success: true, zoom: applied, fitted: true };
    }
    const hasValue = p && p.value != null;
    const hasDelta = p && p.delta != null;
    if (!hasValue && !hasDelta) return { success: true, zoom: cur };
    let next = hasValue ? Number(p.value) : cur + Number(p.delta);
    if (!isFinite(next)) return { success: false, message: 'set_zoom: value/delta 不是数字' };
    next = Math.max(ZOOM_MIN, Math.min(ZOOM_MAX, Math.round(next)));
    try { vs.setPropertyValue('ZoomType', shortAny(css.view.DocumentZoomType.BY_VALUE)); } catch (e) {}
    try { vs.setPropertyValue('ZoomValue', shortAny(next)); }
    catch (e) { return { success: false, message: 'set_zoom 失败: ' + errStr(e) }; }
    let applied = next;
    try { applied = Number(vs.getPropertyValue('ZoomValue')) || next; } catch (e) {}
    zoomPref = { model: xModel, value: applied };
    return { success: true, zoom: applied };
  },
  // ---- [主题] 纸外工作区配色（dev-board#273）------------------------------
  // 宿主深浅主题切换时把 LO 的 AppBackground（纸张周围的工作区底色）跟着切；
  // DocColor（Word 纸面 / Excel 无底色单元格）深色下也变暗，同 Word 的深色模式：
  // 「自动」颜色的字引擎自己改画白色，显式深色字靠引擎补丁（lowa-build
  // patch_dark_page_text）只在屏幕上改画白色；PPT 幻灯片有自己的背景，不受影响。
  // 只改屏幕绘制，文档内容、打印与 PDF 导出仍是原色。纸面色 = roles.dark.surface。
  // 配置项运行时可写（与 setRedlineAuthor 同一机制）；色值与 --awd-canvas 令牌同源
  // （light #DEE6E1 / dark #101413，见 brand/aiworkdeck/palette.json 的
  // roles.light.canvas / roles.dark.canvas，editor.html 头部那份令牌表同值），
  // 两边不一致会在 iframe 底与画布之间露出一圈异色缝。本文件跑在 worker 里没有
  // DOM，读不到 CSS 自定义属性，所以只能是数字字面量——改配色时跟着色源一起改。
  set_app_theme(p) {
    const mode = p && p.mode === 'dark' ? 'dark' : 'light';
    const color = mode === 'dark' ? EDITOR_COLOURS.darkCanvas : EDITOR_COLOURS.lightCanvas;
    const docColor = mode === 'dark' ? EDITOR_COLOURS.darkPaper : 0xFFFFFF;
    try {
      const provider = context.getServiceManager().createInstanceWithContext(
        'com.sun.star.configuration.ConfigurationProvider', context);
      let schemeName = 'LibreOffice';
      try {
        const cur = provider.createInstanceWithArguments(
          'com.sun.star.configuration.ConfigurationAccess',
          [mkProp('nodepath', '/org.openoffice.Office.UI/ColorScheme')]);
        const n = cur.getByName('CurrentColorScheme');
        if (n) schemeName = String(n);
      } catch (e) { /* 读不到就用默认方案名 */ }
      const root = provider.createInstanceWithArguments(
        'com.sun.star.configuration.ConfigurationUpdateAccess',
        [mkProp('nodepath', '/org.openoffice.Office.UI/ColorScheme/ColorSchemes')]);
      const scheme = root.getByName(schemeName);
      scheme.getByName('AppBackground').replaceByName('Color', color);
      scheme.getByName('DocColor').replaceByName('Color', docColor);
      root.commitChanges();
      // 引擎补丁 patch_dark_scrollbars 读 vcl 自己的 ApplicationAppearance（1 浅 / 2 深）给
      // Qt 滚动条换深色；旧引擎不认这层补丁，写了也无副作用（无头实测运行时改它不影响其余界面）。
      try {
        const misc = provider.createInstanceWithArguments('com.sun.star.configuration.ConfigurationUpdateAccess',
          [mkProp('nodepath', '/org.openoffice.Office.Common/Misc')]);
        misc.replaceByName('ApplicationAppearance', shortAny(mode === 'dark' ? 2 : 1));
        misc.commitChanges();
      } catch (e) { /* 配置项缺失时只是滚动条不跟着变 */ }
      appThemeMode = mode;
      self.__awdAppTheme = mode; // zetaOfficeCanvasResize.js fills a freshly widened pane with this theme's colour
      paintViewFrame();
      // 滚动条、标尺是子窗口，配色改完不会自己重画；整窗连同子窗口失效一次。
      try { ctrl.getFrame().getContainerWindow().invalidate(1 | 8); } catch (e) { /* CHILDREN | UPDATE */ }
      return { success: true, mode, scheme: schemeName };
    } catch (e) { return { success: false, message: 'set_app_theme 失败: ' + errStr(e) }; }
  },
  // ---- [P1 自建工具栏] 状态回读 / 样式清单 / chrome 开关 -------------------
  // 工具栏的激活态（B 是否高亮、当前字体字号样式对齐、能不能撤销）一次拿全。
  // PPT 交互刷新显式使用 selection 范围，避免每次按键扫描整页形状。
  // 无参保留完整状态，供工具栏页面菜单与既有插件使用。
  get_ui_state(p = {}) {
    const out = { success: true, documentSeq: docSeq, docKind: docKindOf() };
    const readUndo = function () {
      try {
        const um = xModel.getUndoManager();
        const u = {};
        try { u.canUndo = !!um.isUndoPossible(); } catch (e) {}
        try { u.canRedo = !!um.isRedoPossible(); } catch (e) {}
        if (u.canUndo != null || u.canRedo != null) out.undo = u;
      } catch (e) { out.undoErr = errStr(e); }
    };
    if (isCalcDoc()) {
      const selInfo = activeCalcSelection();
      const cell = selInfo.cell || selInfo.selRange;
      const cf = cell ? cellFormat(cell) : {};
      const ch = {
        bold: !!cf.bold,
        italic: !!cf.italic,
        underline: !!cf.underline,
        strikeout: false,
        superscript: false,
        subscript: false,
        font: cf.fontName || '',
        fontAsian: cf.fontNameAsian || cf.fontName || '',
        script: calcScriptKind(selInfo),
        sizePt: cf.fontSize || 11,
        color: cf.color || 'auto',
        highlight: cf.background || 'none',
      };
      if (cell) {
        try { ch.strikeout = !enumEq(cell.getPropertyValue('CharStrikeout'), css.awt.FontStrikeout.NONE); } catch (e) {}
      }
      out.character = ch;
      out.paragraph = {
        styleName: '',
        alignment: (cf.hAlign === 'center' || cf.hAlign === 'right') ? cf.hAlign : 'left',
        outlineLevel: 0,
        inList: false,
        listKind: 'none',
      };
      const view = { zoom: 100, showGrid: true };
      try { view.zoom = Number(ctrl.getPropertyValue('ZoomValue')) || 100; } catch (e) {}
      try { view.showGrid = ctrl.getPropertyValue('ShowGrid') !== false; } catch (e) {}
      out.view = view;
      let cellText = '', cellFormula = '', cellVal = '';
      if (selInfo.cell) {
        try { cellText = String(selInfo.cell.getString() || ''); } catch (e) {}
        try { cellVal = readCellOut(selInfo.cell); } catch (e) {}
        try {
          if (enumEq(selInfo.cell.getType(), css.table.CellContentType.FORMULA)) {
            cellFormula = normalizeFormula(String(selInfo.cell.getFormula() || ''), true);
          } else {
            cellFormula = cellVal != null ? String(cellVal) : cellText;
          }
        } catch (e) {
          try { cellFormula = normalizeFormula(String(selInfo.cell.getFormula() || cellText || ''), true); } catch (e2) {}
        }
      }
      out.selection = {
        collapsed: selInfo.rowCount <= 1 && selInfo.colCount <= 1,
        inTable: true,
        address: selInfo.cellName,
        range: selInfo.rangeName,
        cellName: selInfo.cellName,
        rangeName: selInfo.rangeName,
        sheetName: selInfo.sheetName,
      };
      out.calc = {
        sheet: selInfo.sheetName,
        sheetName: selInfo.sheetName,
        sheetIndex: selInfo.sheetIndex,
        sheetCount: selInfo.sheetCount,
        sheets: selInfo.sheetNames,
        sheetNames: selInfo.sheetNames,
        address: selInfo.cellName,
        cellName: selInfo.cellName,
        range: selInfo.rangeName,
        rangeName: selInfo.rangeName,
        row: selInfo.row,
        col: selInfo.col,
        rowCount: selInfo.rowCount,
        colCount: selInfo.colCount,
        text: cellText,
        value: cellVal !== '' ? cellVal : cellText,
        formula: cellFormula,
        hAlign: cf.hAlign || 'standard',
        vAlign: cf.vAlign || 'standard',
        wrap: !!cf.wrap,
        background: cf.background || 'none',
        numberFormat: cf.numberFormat || 'General',
        numberFormatKey: cf.numberFormatKey != null ? cf.numberFormatKey : 0,
        merged: !!selInfo.merged,
        hasFrozenPanes: !!selInfo.hasFrozenPanes,
        autoFilter: !!selInfo.autoFilter,
        protected: !!selInfo.protected,
        showGrid: view.showGrid !== false,
        rowHeightPt: selInfo.rowHeightPt,
        colWidthPt: selInfo.colWidthPt,
      };
      out.formatPainter = formatPainterOn();
      readUndo();
      return out;
    }
    if (isImpressDoc()) {
      const selectionOnly = p.scope === 'selection';
      if (impressEditSaved) impressEditEnded();
      // while text is being edited, nothing here may read the shape's text (see impressEditCharFormat)
      const editing = impressTextEditing();
      if (editing) noteImpressTyping();
      const ctx = selectionOnly ? activeImpressSelection() : activeImpressContext(undefined, editing);
      const shape = ctx.selectedShape;
      const sf = (editing ? impressEditCharFormat() : shape ? shapeCharFormat(shape) : null) || {};
      out.character = {
        bold: !!sf.bold,
        italic: !!sf.italic,
        underline: !!sf.underline,
        strikeout: !!sf.strikeout,
        superscript: false,
        subscript: false,
        font: sf.fontName || '',
        fontAsian: sf.fontNameAsian || sf.fontName || '',
        // one read whose references are all let go at once (impressScriptKind, releaseImpressRead), like the export's
        script: impressScriptKind(shape, ctx.textRange),
        sizePt: sf.fontSize || 18,
        color: sf.color || 'auto',
        highlight: 'none',
      };
      out.paragraph = {
        styleName: '',
        alignment: sf.alignment || 'left',
        outlineLevel: 0,
        inList: false,
        listKind: 'none',
      };
      const view = { zoom: 100 };
      try { view.zoom = Number(ctrl.getPropertyValue('ZoomValue')) || 100; } catch (e) {}
      out.view = view;
      const detail = shape ? impressShapeDetail(shape, ctx.selectedShapeIndex, editing) : null;
      if (selectionOnly && detail) { delete detail.index; detail.shapeIndex = -1; }
      out.selection = {
        collapsed: ctx.textRange ? !String(ctx.textRange.getString() || '').length : !shape,
        inTable: !!(detail && detail.isTable),
        hasShape: !!shape,
        shapeIndex: ctx.selectedShapeIndex,
        shapeName: ctx.selectedShapeName || '',
      };
      out.impress = selectionOnly ? {
        slideNumber: ctx.slideNumber, currentSlideIndex: ctx.currentSlideIndex, slideCount: ctx.slideCount,
        shapeCount: ctx.shapeCount, selectedShapeIndex: -1, selectedShapeName: ctx.selectedShapeName, selectedShape: detail,
      } : {
        slideNumber: ctx.slideNumber,
        currentSlideIndex: ctx.currentSlideIndex,
        slideCount: ctx.slideCount,
        slideWidthMm: ctx.slideWidthMm,
        slideHeightMm: ctx.slideHeightMm,
        widthPt: ctx.widthPt,
        heightPt: ctx.heightPt,
        layout: ctx.layout,
        layoutName: ctx.layoutName,
        masterName: ctx.masterName,
        masterPages: ctx.masterPages || [],
        notesText: ctx.notesText || '',
        shapeCount: ctx.shapeCount,
        selectedShapeIndex: ctx.selectedShapeIndex,
        selectedShapeName: ctx.selectedShapeName || '',
        selectedShape: detail,
        shapes: ctx.shapes || [],
      };
      if (selectionOnly) out.scope = 'selection';
      releaseImpressRead(ctx);
      out.formatPainter = false; // PPT 不支持格式刷（见 setFormatPainter）；给 false 让编辑页把刷子光标收掉
      readUndo();
      return out;
    }
    let vc = null;
    try { vc = ctrl.getViewCursor(); } catch (e) { return { success: false, message: errStr(e) }; }
    const ch = {};
    try {
      const wa = Number(vc.getPropertyValue('CharWeightAsian')) || 0;
      const ww = Number(vc.getPropertyValue('CharWeight')) || 0;
      ch.bold = wa > 100 || ww > 100;
    } catch (e) {
      try { ch.bold = vc.getPropertyValue('CharWeight') > 100; } catch (e2) {}
    }
    try {
      const paSlant = vc.getPropertyValue('CharPostureAsian');
      const pwSlant = vc.getPropertyValue('CharPosture');
      ch.italic = (paSlant != null && !enumEq(paSlant, css.awt.FontSlant.NONE))
        || (pwSlant != null && !enumEq(pwSlant, css.awt.FontSlant.NONE));
    } catch (e) {
      try { ch.italic = !enumEq(vc.getPropertyValue('CharPosture'), css.awt.FontSlant.NONE); } catch (e2) {}
    }
    try { ch.underline = !enumEq(vc.getPropertyValue('CharUnderline'), css.awt.FontUnderline.NONE); } catch (e) {}
    try { ch.strikeout = !enumEq(vc.getPropertyValue('CharStrikeout'), css.awt.FontStrikeout.NONE); } catch (e) {}
    try {
      const esc = Number(vc.getPropertyValue('CharEscapement')) || 0;
      ch.superscript = esc > 0; ch.subscript = esc < 0;
    } catch (e) {}
    try { ch.font = vc.getPropertyValue('CharFontName'); } catch (e) {}
    try { ch.fontAsian = vc.getPropertyValue('CharFontNameAsian'); } catch (e) {}
    ch.script = writerScriptKind(vc);
    try { ch.sizePt = effectiveCharHeightPt(vc); } catch (e) {}
    try { const c = vc.getPropertyValue('CharColor'); ch.color = c === -1 ? 'auto' : '#' + ('000000' + (c >>> 0).toString(16)).slice(-6); } catch (e) {}
    try { const h = vc.getPropertyValue('CharHighlight'); ch.highlight = h === -1 ? 'none' : '#' + ('000000' + (h >>> 0).toString(16)).slice(-6); } catch (e) {}
    out.character = ch;
    const pa = {};
    try { pa.styleName = vc.getPropertyValue('ParaStyleName'); } catch (e) {}
    try {
      const a = vc.getPropertyValue('ParaAdjust');
      const A = css.style.ParagraphAdjust;
      pa.alignment = enumEq(a, A.CENTER) ? 'center' : enumEq(a, A.RIGHT) ? 'right'
        : (enumEq(a, A.BLOCK) || enumEq(a, A.STRETCH)) ? 'justify' : 'left';
    } catch (e) {}
    try { pa.outlineLevel = vc.getPropertyValue('OutlineLevel') || 0; } catch (e) {}
    // 列表种类：工具栏要分别高亮「项目符号」和「编号」两个按钮。NumberingIsNumber
    // 只说明在不在列表里，具体是符号还是数字要看规则第 0 级的 NumberingType。
    try {
      pa.inList = !!vc.getPropertyValue('NumberingIsNumber');
      if (pa.inList) {
        pa.listKind = 'list';   // 读不出细分时的保守取值
        const rules = vc.getPropertyValue('NumberingRules');
        if (rules && rules.getCount && rules.getCount() > 0) {
          const lvl = rules.getByIndex(0);
          let nt = null;
          for (let i = 0; i < (lvl.length || 0); i++) if (lvl[i].Name === 'NumberingType') nt = Number(lvl[i].Value);
          const NT = css.style.NumberingType;
          if (nt != null) pa.listKind = (nt === NT.CHAR_SPECIAL || nt === NT.BITMAP) ? 'bullet' : 'number';
        }
      } else pa.listKind = 'none';
    } catch (e) {}
    out.paragraph = pa;
    const view = {};
    try { view.zoom = ctrl.getViewSettings().getPropertyValue('ZoomValue'); } catch (e) {}
    // 格式标记 / 标尺的真实读回（set_view_options 写的就是这两个 ViewSettings 属性），
    // 工具栏按引擎状态高亮，不再本地记一份猜测（旧实现用 .uno:ControlCodes 切换语义）。
    try { view.formattingMarks = !!ctrl.getViewSettings().getPropertyValue('ShowNonprintingCharacters'); } catch (e) {}
    for (const [key, property] of Object.entries({ paragraphMarks: 'ShowParaBreaks', lineBreaks: 'ShowBreaks', spaces: 'ShowSpaces', tabs: 'ShowTabstops' })) {
      try { view[key] = !!ctrl.getViewSettings().getPropertyValue(property); } catch (e) {}
    }
    try { view.ruler = !!ctrl.getViewSettings().getPropertyValue('ShowHoriRuler'); } catch (e) {}
    try { view.recordChanges = !!xModel.getPropertyValue('RecordChanges'); } catch (e) {}
    // 修订显示三态（dev-board#368）。工具栏的当前态读的就是这里——真实读回引擎，
    // 不给宿主留本地猜测的余地。Calc/Impress 没有修订机制，字段整个不给。
    if (isWriterDoc()) {
      try {
        const rv = userRevisionViewState();
        view.revisionView = rv.mode;
        view.showChanges = rv.showChanges;
        view.showChangesInMargin = rv.showChangesInMargin;
        view.revisionMarginSupported = rv.marginSupported;
        view.revisionBalloonsSupported = rv.hideSupported && supportsReviewGeometry() && installReviewCommentInterceptor(ctrl);
      } catch (e) {}
    }
    out.view = view;
    const sel = {};
    try { sel.collapsed = (vc.getString() || '').length === 0; } catch (e) {}
    // 光标所在单元格（如 "B2"）。工具栏的表格组要靠它算出当前行/列，才能做
    // 「在上方插入行」「删除本列」这类相对操作——table_* 原语收的是 1 起的
    // 行号与列字母/列号，没有「当前位置」的概念。
    try {
      const cell = vc.getPropertyValue('Cell');
      sel.inTable = !!cell;
      if (cell) { try { sel.cellName = String(cell.getPropertyValue('CellName') || ''); } catch (e) {} }
    } catch (e) { sel.inTable = false; }
    out.selection = sel;
    // 撤销/重做可用性。UndoManager 不是属性（getPropertyValue 抛
    // UnknownPropertyException，真机验过），要走 XUndoManagerSupplier 的方法。
    // 实在拿不到就不给字段——宿主据此让两个按钮常亮，宁可多点一下也别灰掉能用的功能。
    try {
      const um = xModel.getUndoManager();
      const u = {};
      try { u.canUndo = !!um.isUndoPossible(); } catch (e) {}
      try { u.canRedo = !!um.isRedoPossible(); } catch (e) {}
      if (u.canUndo != null || u.canRedo != null) out.undo = u;
    } catch (e) { out.undoErr = errStr(e); }
    out.formatPainter = formatPainterOn();
    return out;
  },
  // 段落样式清单（样式下拉）。getElementNames() 给的是**英文程序名**
  // （Standard / Heading 1），中文界面要显示的是 DisplayName——两者都带回，
  // set_style 认的仍是程序名。
  list_styles(p) {
    if (!isWriterDoc()) return tableFail(NOT_TEXT_DOC_MSG);
    const kind = String((p && p.kind) || 'paragraph').toLowerCase();
    const familyName = kind === 'character' ? 'CharacterStyles' : 'ParagraphStyles';
    try {
      const fam = xModel.getStyleFamilies().getByName(familyName);
      const names = fam.getElementNames();
      const out = [];
      for (let i = 0; i < (names.length || 0); i++) {
        const it = { name: String(names[i]) };
        try {
          const st = fam.getByName(names[i]);
          try { it.display = String(st.getPropertyValue('DisplayName') || it.name); } catch (e) { it.display = it.name; }
          try { it.inUse = !!st.isInUse(); } catch (e) {}
        } catch (e) { it.display = it.name; }
        out.push(it);
      }
      return { success: true, kind: kind, count: out.length, styles: out };
    } catch (e) { return tableFail('读取样式库失败: ' + errStr(e)); }
  },
  // LO 自己的 chrome 开关（自建工具栏上线后默认全关，设置里留逃生开关）。
  // {all:false} 走 LayoutManager.setVisible(false) 一刀切——这样上下文工具栏
  // （选中表格/图片时自动冒出来的 singlemode-*）也不会再钻出来；逐项开关用
  // {menubar/toolbars/statusbar/rulers}。
  // **hideElement() 的返回值恒为 false，不代表失败**（真机实证），一律用
  // isElementVisible() 复核后如实回报。
  set_chrome(p) {
    const req = p || {};
    const out = { success: true, applied: {} };
    let lm = null;
    try { lm = ctrl.getFrame().getPropertyValue('LayoutManager'); }
    catch (e) { return { success: false, message: 'LayoutManager 不可达: ' + errStr(e) }; }
    if (!lm) return { success: false, message: 'LayoutManager 为空' };
    const visible = (url) => { try { return !!lm.isElementVisible(url); } catch (e) { return null; } };
    // 显示这一侧要**复核 + 重试**：藏过全套（含 11 条 singlemode-* 上下文工具栏）
    // 之后，单纯 showElement 有时恢复不出来（真机实证）。逃生开关是「体验不能
    // 退步」的兜底保证，不能靠一次调用碰运气——先补 createElement 重建元素，
    // 再把整个 LayoutManager 打开，每一步都用 isElementVisible 复核。
    // 藏这一侧必须**先 createElement 再 hideElement**（真机实证 v0.44.1 真机走查 D2）：
    // 对一条还没被创建的元素调 hideElement 不留痕——光标第一次进表格时引擎照样
    // 把 tableobjectbar 创建成可见的（探针：预先 hideElement 之后 isElementVisible
    // 仍然回 true）。先把它创建出来再藏，引擎就记住了「这条是藏着的」，之后进出
    // 表格都不再冒出来。13 条一起 create+hide 实测 115ms，只在开关时跑一次。
    const setOne = (url, on) => {
      if (!on) {
        try { lm.createElement(url); } catch (e) {}
        try { lm.hideElement(url); } catch (e) {}
        return visible(url);
      }
      try { lm.showElement(url); } catch (e) {}
      if (visible(url) === true) return true;
      try { lm.createElement(url); lm.showElement(url); } catch (e) {}
      if (visible(url) === true) return true;
      try { lm.setVisible(true); lm.showElement(url); } catch (e) {}
      return visible(url);
    };
    // 不带任何字段 = 只读查询：回报当前各处可见性。宿主用它复核「藏了之后
    // 真的没再冒出来」（上下文工具栏是选中表格/图片时由引擎自己拉起来的）。
    const anyField = ['all', 'menubar', 'statusbar', 'toolbars', 'rulers', 'sheetTabs'].some((k) => req[k] != null);
    if (!anyField) {
      const cur = { toolbars: {} };
      try { cur.all = !!lm.isVisible(); } catch (e) {}
      try { cur.menubar = !!lm.isElementVisible(CHROME_URLS.menubar); } catch (e) {}
      try { cur.statusbar = !!lm.isElementVisible(CHROME_URLS.statusbar); } catch (e) {}
      for (let i = 0; i < CHROME_URLS.toolbars.length; i++) {
        const u = CHROME_URLS.toolbars[i];
        try { cur.toolbars[u.slice(u.lastIndexOf('/') + 1)] = !!lm.isElementVisible(u); } catch (e) {}
      }
      try {
        const vs = ctrl.getViewSettings();
        cur.rulers = { ShowHoriRuler: !!vs.getPropertyValue('ShowHoriRuler'), ShowVertRuler: !!vs.getPropertyValue('ShowVertRuler') };
      } catch (e) {}
      if (isCalcDoc()) { try { cur.sheetTabs = !!ctrl.getPropertyValue('HasSheetTabs'); } catch (e) {} }
      return { success: true, visible: cur };
    }
    if (req.all != null) {
      try { lm.setVisible(!!req.all); } catch (e) { out.allErr = errStr(e); }
      try { out.applied.all = !!lm.isVisible(); } catch (e) {}
    }
    if (req.menubar != null) out.applied.menubar = setOne(CHROME_URLS.menubar, !!req.menubar);
    // 放出菜单栏时把引擎自带的「退出 / 打开远程文档 / 在浏览器中预览」裁掉（BUG-33）。
    // load_document 之后菜单栏会被重建，宿主的 reapplyChrome 会再走到这里裁一次。
    if (req.menubar) out.applied.menuPruned = pruneNativeMenu(lm);
    if (req.statusbar != null) out.applied.statusbar = setOne(CHROME_URLS.statusbar, !!req.statusbar);
    if (req.toolbars != null) {
      const states = {};
      const urls = CHROME_URLS.toolbars.slice();
      try {
        if (typeof lm.getElements === 'function') {
          const els = lm.getElements() || [];
          for (let i = 0; i < (els.length || 0); i++) {
            const u = els[i] && els[i].ResourceURL ? String(els[i].ResourceURL) : '';
            if (u && u.indexOf('private:resource/toolbar/') === 0 && urls.indexOf(u) < 0) urls.push(u);
          }
        }
      } catch (e) {}
      for (let i = 0; i < urls.length; i++) {
        const u = urls[i];
        // fullscreenbar 永不放出来（「全屏」浮条，见 CHROME_NEVER_SHOWN）。
        states[u.slice(u.lastIndexOf('/') + 1)] = setOne(u, !!req.toolbars && CHROME_NEVER_SHOWN.indexOf(u) < 0);
      }
      out.applied.toolbars = states;
    }
    if (req.all == null) {
      if (req.menubar || req.statusbar || req.toolbars) {
        try { lm.setVisible(true); } catch (e) {}
      } else if (req.menubar === false && req.statusbar === false && req.toolbars === false) {
        try { lm.setVisible(false); } catch (e) {}
      }
    }
    if (req.sheetTabs != null && isCalcDoc()) {
      try {
        // 纯视图开关，但 Calc 把它记成文档改动（台账 B10：Excel 5/95 打开后就被自动保存改写）
        withViewOnlyChange(() => ctrl.setPropertyValue('HasSheetTabs', !!req.sheetTabs));
        out.applied.sheetTabs = !!ctrl.getPropertyValue('HasSheetTabs');
        // 网格让出来的那条空底上会留着旧的行号（深色下打开时看得见），整窗重画一次
        ctrl.getFrame().getComponentWindow().invalidate(1 | 8); // CHILDREN | UPDATE
      } catch (e) { out.sheetTabsErr = errStr(e); }
    }
    if (req.rulers != null) {
      let vs = null;
      try { vs = ctrl.getViewSettings(); } catch (e) {}
      const r = {};
      if (vs) {
        for (const k of ['ShowHoriRuler', 'ShowVertRuler']) {
          try { vs.setPropertyValue(k, !!req.rulers); } catch (e) {}
          try { r[k] = !!vs.getPropertyValue(k); } catch (e) {}
        }
      }
      out.applied.rulers = r;
    }
    // A replacement Qt window may retain its former title/frame margins even
    // after FullScreen and LayoutManager report the correct state. Reconcile
    // the native surface once after chrome changes, without changing its size.
    post('ui_layout');
    return out;
  },
  // 纯视图开关（自建工具栏「¶ 格式标记」「标尺」，默认都开、开关落在用户偏好里）。
  // 直写 ViewSettings 而不是派发 .uno:ControlCodes / .uno:Ruler：后两者是切换语义，
  // 宿主想设成确定状态就得先读再判，而 load_document 换文档后视图设置会回到引擎
  // 默认值，宿主要能无条件「设成 X」。不改一个字节的内容。
  // {formattingMarks?, paragraphMarks?, lineBreaks?, spaces?, tabs?, ruler?, textBoundaries?}；都不带 = 只读回。
  // ruler 同时管横竖两条（ShowRulers 是总闸）；textBoundaries 是辅助线，不是文档边框。
  set_view_options(p) {
    const req = p || {};
    let vs = null;
    try { vs = ctrl.getViewSettings(); } catch (e) {
      if ((typeof isCalcDoc === 'function' && isCalcDoc()) || (typeof isImpressDoc === 'function' && isImpressDoc())) {
        const out = { success: true };
        if (typeof isCalcDoc === 'function' && isCalcDoc()) {
          if (req.showGrid != null) { try { ctrl.setPropertyValue('ShowGrid', !!req.showGrid); } catch (e2) {} }
          try { out.showGrid = !!ctrl.getPropertyValue('ShowGrid'); } catch (e2) {}
        }
        return out;
      }
      return { success: false, message: 'no view settings: ' + errStr(e) };
    }
    const marks = { paragraphMarks: 'ShowParaBreaks', lineBreaks: 'ShowBreaks', spaces: 'ShowSpaces', tabs: 'ShowTabstops' };
    for (const [key, property] of Object.entries(marks)) {
      if (req[key] == null) continue;
      try { vs.setPropertyValue(property, !!req[key]); }
      catch (e) { return { success: false, message: property + ': ' + errStr(e) }; }
    }
    if (req.formattingMarks != null) {
      try { vs.setPropertyValue('ShowNonprintingCharacters', !!req.formattingMarks); } catch (e) {}
    }
    if (req.textBoundaries != null) {
      try { vs.setPropertyValue('ShowTextBoundaries', !!req.textBoundaries); } catch (e) {}
    }
    // D12：书签边界标记（灰色的 [ ]）。每段都挂着 __ai_anchor_ 书签，显示出来就是满屏方括号。
    // 视图属性与「格式辅助 → 书签」配置两处都关；引擎版本不支持的那处静默跳过。
    if (req.bookmarks != null) {
      try { vs.setPropertyValue('ShowBookmarks', !!req.bookmarks); } catch (e) {}
      try {
        const provider = context.getServiceManager().createInstanceWithContext('com.sun.star.configuration.ConfigurationProvider', context);
        const access = provider.createInstanceWithArguments('com.sun.star.configuration.ConfigurationUpdateAccess',
          [mkProp('nodepath', '/org.openoffice.Office.Writer/Content/NonprintingCharacter')]);
        access.replaceByName('Bookmarks', !!req.bookmarks);
        access.commitChanges();
      } catch (e) {}
    }
    if (req.ruler != null) {
      for (const k of ['ShowRulers', 'ShowHoriRuler', 'ShowVertRuler']) {
        try { vs.setPropertyValue(k, !!req.ruler); } catch (e) {}
      }
      try { css.awt.Toolkit.create(context).processEventsToIdle(); } catch (e) {}
      try { if (typeof Module !== 'undefined' && typeof Module.resumeMainLoop === 'function') Module.resumeMainLoop(); } catch (e) {}
    }
    const out = { success: true };
    for (const [key, property] of Object.entries(marks)) {
      try { out[key] = !!vs.getPropertyValue(property); } catch (e) {}
      if (req[key] != null && out[key] !== !!req[key]) return { success: false, message: property + ': value not applied' };
    }
    try { out.formattingMarks = !!vs.getPropertyValue('ShowNonprintingCharacters'); } catch (e) {}
    if (req.formattingMarks != null && out.formattingMarks !== !!req.formattingMarks) return { success: false, message: 'ShowNonprintingCharacters: value not applied' };
    try { out.textBoundaries = !!vs.getPropertyValue('ShowTextBoundaries'); } catch (e) {}
    try { out.bookmarks = !!vs.getPropertyValue('ShowBookmarks'); } catch (e) {}
    try { out.ruler = !!vs.getPropertyValue('ShowHoriRuler'); } catch (e) {}
    try { out.verticalRuler = !!vs.getPropertyValue('ShowVertRuler'); } catch (e) {}
    return out;
  },
  // 修订开关（工具栏的「修订」按钮）。RecordChanges 是文档属性，直接写比派发
  // .uno:TrackChanges 可靠——后者是切换语义，宿主想设成确定状态就得先读再判。
  set_track_changes(p) {
    if (!isWriterDoc()) return tableFail(NOT_TEXT_DOC_MSG);
    if (p && p.on != null) {
      try { xModel.setPropertyValue('RecordChanges', !!p.on); }
      catch (e) { return tableFail('设置修订开关失败: ' + errStr(e)); }
    }
    let on = null;
    try { on = !!xModel.getPropertyValue('RecordChanges'); } catch (e) {}
    return { success: true, recordChanges: on };
  },
  // 修订显示三态（Word 的「所有标记 / 简洁标记 / 无标记」，dev-board#368）。
  // **只切显示**：不改一个字节的内容、不动 RecordChanges、不处置任何 redline。
  // 不带 mode = 只读回当前真实状态（宿主据此高亮，不许本地猜）。
  set_revision_view(p) {
    if (!isWriterDoc()) {
      return tableFail('当前打开的不是 Word 文档：修订显示方式仅对 doc/docx 生效（表格与演示文稿没有修订机制）。');
    }
    if (p && p.mode != null && String(p.mode) !== '') {
      const mode = String(p.mode);
      if (REVISION_VIEWS.indexOf(mode) < 0) {
        return tableFail('未知的修订显示方式: ' + mode + '（可选 ' + REVISION_VIEWS.join(' / ') + '）');
      }
      // A yielded AI batch still owns its temporary final-text view. Apply the
      // user's selection after it restores, not halfway through its edits.
      if (agentViewPending) {
        const model = xModel;
        const apply = function () {
          return model === xModel ? EXEC.set_revision_view(p) : tableFail('文档已切换，请重新选择显示方式');
        };
        return agentViewPending.then(apply, apply);
      }
      if (mode === 'balloons' && !supportsReviewGeometry()) return tableFail('当前编辑器引擎不支持批注框修订，请更新编辑器后使用。');
      if (mode === 'balloons' && !installReviewCommentInterceptor(ctrl)) return tableFail('批注输入通道不可用，请重新打开文档后重试。');
      const applied = applyUserRevisionView(mode, mode === 'balloons' && revisionViewState().mode !== 'balloons');
      // dev-board#2048: switching through the final view merges paragraphs whose marks are
      // deleted. Back-to-back switches leave the parked inline index stale: reads come back
      // empty and the next export_document (autosave) fails with "unaligned accesses".
      // Settle the layout and rebuild from scratch, as export_pdf does (#2037).
      withViewOnlyChange(function () { try { xModel.refresh(); } catch (e) {} invalidateParaIndex(); });
      retireParkedParaIndexes();
      applied.success = true;
      return applied;
    }
    const cur = userRevisionViewState();
    cur.success = true;
    return cur;
  },
  // [spike] Phase B: raw measurements for mapping the view cursor to canvas
  // pixels. We DELIBERATELY return primitives (not a final px rect) so the
  // mm->px formula can be calibrated on the JS side without restarting LOWA.
  //   - pos: XTextViewCursor.getPosition() -> awt.Point in 1/100 mm. The ORIGIN
  //     (page top-left vs visible-area top-left) is the open question under
  //     WASM; probe it empirically (short doc = no scroll hides the difference).
  //   - charHeightPt: CharHeight (points) at the cursor -> caret height.
  //   - zoom: ZoomValue (%) from the view settings.
  //   - winPx: the Qt component window rect (px) — the canvas surface bounds.
  // Each field is independently try/caught so a missing API degrades, not throws.
  get_cursor_rect(p) {
    // The IME/caret timer can outlive a Writer document during a tab switch.
    if (!isWriterDoc()) return completionUnavailable('not-writer');
    const out = { success: true };
    let vc = null;
    try { vc = ctrl.getViewCursor(); } catch (e) { out.vcErr = errStr(e); }
    if (vc) {
      try { const pt = vc.getPosition(); out.pos = { X: pt.X, Y: pt.Y }; } catch (e) { out.posErr = errStr(e); }
      try { out.charHeightPt = vc.getPropertyValue('CharHeight'); } catch (e) { out.charHeightErr = errStr(e); }
      try { out.collapsed = (vc.getString() || '').length === 0; } catch (e) {}
    }
    try { out.zoom = ctrl.getViewSettings().getPropertyValue('ZoomValue'); } catch (e) { out.zoomErr = errStr(e); }
    try {
      const r = ctrl.getFrame().getComponentWindow().getPosSize();
      out.winPx = { X: r.X, Y: r.Y, W: r.Width, H: r.Height };
    } catch (e) { out.winErr = errStr(e); }
    // Saved model view data remains for older consumers. It is not a live
    // scroll/caret source; nativeCaret below reads the current controller.
    try {
      const vd = xModel.getViewData && xModel.getViewData();
      if (vd && typeof vd.getByIndex === 'function' && vd.getCount() > 0) {
        const seq = vd.getByIndex(0);
        const view = {};
        if (seq && seq.length) for (let i = 0; i < seq.length; i++) {
          const pv = seq[i];
          if (pv && pv.Name != null) {
            const value = typeof pv.Value === 'bigint' ? Number(pv.Value) : pv.Value;
            if (['number', 'string', 'boolean'].indexOf(typeof value) >= 0) view[pv.Name] = value;
          }
        }
        out.viewData = view;
      }
    } catch (e) { out.viewDataErr = errStr(e); }
    try { out.nativeCaret = readNativeCaretRect(ctrl.getFrame(), ctrl.getViewData(), out.charHeightPt); }
    catch (e) { /* Older engines retain the click-calibrated fallback. */ }
    // Endpoint geometry temporarily moves the view cursor. Background caret
    // reads must stay read-only, especially during mouse selection + scrolling.
    if (vc && out.collapsed === false && p && p.selectionRects === true) {
      try {
        const sr = readSelectionCaretRects(ctrl.getFrame(), vc, out.charHeightPt);
        if (sr) out.selectionRects = sr;
      } catch (e) {}
    }
    return out;
  },
  // 选中文字鼠标点击拖拽移动（dev-board#1286）：
  // Qt5-WASM 的 QDrag 模态循环在浏览器沙箱内不工作，画布内在已选中文本上按下并
  // 拖动鼠标会被引擎当成从按下点重新拉选区，而不是把原选区搬到松手处。
  // 客体页在检测到拖离原选区松手时：
  //   1. 先调 stash_selection_for_drag 暂存原选区起止锚点与 XTransferable（保富格式）；
  //   2. 向画布派发合成单击，交由 Qt 原生命中测试把视图光标挪到松手字符；
  //   3. 调 complete_selection_drag，在同一撤销组内删除原选区并在落点插入（支持修订与非修订态），
  //      并在新位置重新选中被移动的文字（Word 语义）。
  stash_selection_for_drag() {
    if (!isWriterDoc()) return bmFail('not-writer');
    if (!isReviewWritable()) return bmFail('readonly');
    try {
      const vc = ctrl.getViewCursor();
      const selText = vc ? (vc.getString() || '') : '';
      if (!selText) {
        stashedDragSelection = null;
        return { success: false, empty: true, error: 'empty-selection', message: '未选中文字' };
      }
      const text = vc.getText();
      const srcStart = text.createTextCursorByRange(vc.getStart());
      const srcEnd = text.createTextCursorByRange(vc.getEnd());
      try { dropAiAnchors(); } catch (e) {}
      let transferable = null;
      try {
        if (typeof ctrl.getTransferable === 'function') transferable = ctrl.getTransferable();
      } catch (e) {}
      stashedDragSelection = {
        model: xModel,
        text: text,
        srcStart: srcStart,
        srcEnd: srcEnd,
        selText: selText,
        transferable: transferable,
        at: Date.now(),
      };
      return { success: true, text: selText };
    } catch (e) {
      stashedDragSelection = null;
      return bmFail('stash_selection_for_drag failed: ' + errStr(e));
    }
  },
  complete_selection_drag(p) {
    if (p && p.cancel) {
      stashedDragSelection = null;
      return { success: true, cancelled: true };
    }
    const stash = stashedDragSelection;
    if (!stash || stash.model !== xModel || !isWriterDoc()) {
      stashedDragSelection = null;
      return bmFail('no-stashed-selection');
    }
    if (!isReviewWritable()) {
      stashedDragSelection = null;
      return bmFail('readonly');
    }
    try {
      const vc = ctrl.getViewCursor();
      const curSel = vc ? (vc.getString() || '') : '';
      if (curSel.length > 0 && !(p && p.force)) {
        return { success: true, pendingClick: true };
      }
      stashedDragSelection = null;
      const dstText = vc.getText();
      const dstPos = vc.getStart();
      let insideSource = false;
      try {
        const afterStart = stash.text.compareRegionStarts(stash.srcStart, dstPos) >= 0;
        const beforeEnd = stash.text.compareRegionStarts(dstPos, stash.srcEnd) >= 0;
        if (afterStart && beforeEnd) insideSource = true;
      } catch (e) {
        insideSource = false;
      }
      if (insideSource) {
        try {
          vc.gotoRange(stash.srcStart, false);
          vc.gotoRange(stash.srcEnd, true);
        } catch (e) {}
        return { success: true, moved: false, reason: 'inside-source', text: stash.selText };
      }
      const dstCur = dstText.createTextCursorByRange(dstPos);
      const srcCur = stash.text.createTextCursorByRange(stash.srcStart);
      srcCur.gotoRange(stash.srcEnd, true);
      let um = null;
      try { um = xModel.getUndoManager(); enterUndoGroup(um, '移动文字'); } catch (e) { um = null; }
      lockModel();
      try {
        // the source may run across another reviewer's hidden deletion (db#2244); if it was not deleted, stop
        // here, or the move turns into a copy
        const w = writeRangeTracked(srcCur, '');
        if (w && w.success === false) return Object.assign(bmFail('source-not-deleted'), { moved: false });
        vc.gotoRange(dstCur, false);
        let insertedViaTransferable = false;
        if (stash.transferable && typeof ctrl.insertTransferable === 'function') {
          try {
            ctrl.insertTransferable(stash.transferable);
            insertedViaTransferable = true;
          } catch (e) {}
        }
        if (!insertedViaTransferable) {
          insertTextAtCursor(vc, stash.selText);
        }
        vc.collapseToEnd();
        const stepCount = stash.selText.replace(/\r\n/g, '\n').length;
        if (stepCount > 0) {
          try { vc.goLeft(stepCount, true); } catch (e) {}
        }
      } finally {
        unlockModel();
        if (um) leaveUndoGroup(um);
      }
      invalidateParaIndex();
      return Object.assign({ success: true, moved: true, text: stash.selText }, verifySnapshot());
    } catch (e) {
      stashedDragSelection = null;
      return bmFail('complete_selection_drag failed: ' + errStr(e));
    }
  },
  // [spike] probe 4b: LOAD performance of a 50-page docx (#56 余项). The existing
  // testPerf times GENERATION; this times the docx IMPORT path: generate N pages,
  // store to a .docx in MEMFS, then loadComponentFromURL it (replacing the visible
  // doc) and time the load. Reports gen/save/load ms + page count. loadMs covers
  // model load + initial layout trigger; Qt repaint/scroll smoothness still needs
  // eyes on a real device. Heavy — may stress a headless sandbox (reboot if it
  // hangs); the authoritative numbers come from a real machine.
  perf_load(p) {
    const pages = Number(p.pages) || 50;
    const r = { success: true, pages: pages };
    try {
      const xText = xModel.getText();
      const cur = xText.createTextCursor();
      cur.gotoEnd(false);
      const tGen = performance.now();
      for (let pg = 0; pg < pages; pg++) {
        for (let l = 0; l < 28; l++) {
          xText.insertString(cur, '第' + (pg + 1) + '页 第' + (l + 1) + '行 合同条款示例 / contract clause sample line.', false);
          xText.insertControlCharacter(cur, css.text.ControlCharacter.PARAGRAPH_BREAK, false);
        }
        try { cur.setPropertyValue('BreakType', css.style.BreakType.PAGE_AFTER); } catch (e) {}
      }
      r.genMs = Math.round(performance.now() - tGen);

      const url = 'file:///tmp/perf_' + pages + '.docx';
      const tSave = performance.now();
      xModel.storeToURL(url, [mkProp('FilterName', 'MS Word 2007 XML')]);
      r.saveMs = Math.round(performance.now() - tSave);

      const tLoad = performance.now();
      const loaded = loadOfficeComponent(url, '_default', 0, []);
      r.loadMs = Math.round(performance.now() - tLoad);

      // The loaded docx now owns the frame; retarget the worker's model/controller
      // so subsequent commands act on what's actually displayed.
      xModel = loaded;
      ctrl = loaded.getCurrentController();
      installReviewCommentInterceptor(ctrl);
      installContextMenuInterceptor(ctrl);
      try { const vc = ctrl.getViewCursor(); vc.gotoEnd(false); r.pageCount = vc.getPage(); }
      catch (e) { r.pageErr = errStr(e); }
    } catch (e) { r.success = false; r.message = errStr(e); }
    return r;
  },
  // [verified-extend] LOAD the user's REAL document (Track D). Replaces the blank
  // boot doc with the bytes the host fetched (authed) from the backend. SAME
  // store→load→retarget mechanism perf_load proved, but the bytes are the user's
  // file. After loading we retarget the worker's model/controller so every
  // subsequent command (AI redline, IME insert, cursor nav) acts on the real
  // document. Two independent load strategies (MEMFS file, then private:stream)
  // so a single UNO-API quirk on a device can't blank the user's content.
  load_document(p) {
    openingFixedNumbers = (p && p.fixedNumbers) || [];
    // 宿主随文档带来当前登录用户名：用户本人编辑的修订署名（AI 的署 AI_AUTHOR）
    if (p && p.authorName != null) humanAuthor = String(p.authorName);
    // 修订默认开（AI_EDITOR_PRIMITIVES §2 原则 4），例外只有一种：宿主判定这是用户自己从空白新建的稿
    // （recordChanges:false，dev-board#1910）——作者本人起草不记修订。AI 写入不靠这个默认，
    // 派发层 runTracked 逐条开修订。别人来的文档宿主不传，照旧开。
    const recordOnLoad = !(p && p.recordChanges === false);
    const name = String(p && p.name || 'document.docx');
    const ext = officeFileExtension(name, p && p.fileType);

    // Normalize the transported bytes. The host sends a Uint8Array; structured
    // clone across the relay/worker hops may surface it as Uint8Array /
    // ArrayBuffer / Array — accept all.
    const raw = p && p.bytes;
    let u8 = null;
    if (raw instanceof ArrayBuffer) u8 = new Uint8Array(raw);
    else if (raw && raw.buffer instanceof ArrayBuffer) u8 = new Uint8Array(raw.buffer, raw.byteOffset || 0, raw.byteLength != null ? raw.byteLength : raw.length);
    else if (Array.isArray(raw)) u8 = new Uint8Array(raw);
    // Empty body = a brand-new / unsaved document (the backend streams 200 + 0
    // bytes for it). That is NOT an error: keep the blank boot doc as-is. The
    // host also guards this, but defend here too.
    // An author-only update must not create a model while real bytes are in flight.
    const blank = !!(p && p.blank === true);
    if (!u8 && !blank) return { success: true, empty: true, name: name, kind: docKindOf() };
    if (u8 && u8.length === 0) {
      if (!xModel) bootDoc();
      if (isWriterDoc()) { try { xModel.setPropertyValue('RecordChanges', recordOnLoad); } catch (e) {} }
      return { success: true, empty: true, name: name, kind: docKindOf() };
    }
    // 打开时记下的原文件（statedDocx、占位字体）属于当前模型，只在真换上新模型时换（dev-board#2375 复核 P1）：
    // 上面只换署名、空字节两条不换模型，记录照旧；下面换文档失败、原模型留着的，把记录还回去。
    // 丢了记录，下一次存盘就不再按原文件改写，屏幕上补的缺省（中文 11 磅等）会被写进文件。
    let readOnlyReason = !IMPORT_FILTERS[ext] ? 'format' : '';
    const keptStated = [standInScriptFonts, statedDocx];
    const keepStated = () => { standInScriptFonts = keptStated[0]; statedDocx = keptStated[1]; };
    standInScriptFonts = {};
    statedDocx = null;
    if(slideShowViewState) {
      try{if(isImpressDoc() && xModel.getPresentation().isRunning())xModel.getPresentation().end();}catch(_){}
      try{restoreSlideShowView();}catch(_){}
    }
    // Retarget the worker's model/controller onto a freshly-loaded component.
    const retarget = (loaded) => {
      const previous = xModel;
      xModel = loaded;
      formatReadOnlyReason = blank ? '' : readOnlyReason;
      formatReadOnlyModel = formatReadOnlyReason ? loaded : null;
      ctrl = loaded.getCurrentController();
      installReviewCommentInterceptor(ctrl);
      installContextMenuInterceptor(ctrl);
      ensureFullScreen();
      try { installKeyHandler(); } catch (e) {}
      // 选区监听是 per-controller 的，换文档同样要重装（漏了工具栏就再也不刷新）
      try { installSelectionListener(ctrl); } catch (e) { log('XSelectionChangeListener 安装失败 / install failed: ' + errStr(e)); }
      // RecordChanges/ShowChangesInMargin 是 Writer 专属（Calc/Impress 没有该属性）——
      // 此前对非 Writer 文档也无条件调用，靠 try/catch 兜住但会白抛异常 + 打噪声日志
      // （Impress 场景尤其误导：看起来像"修订功能坏了"）。改成前置类型判定。
      if (isWriterDoc()) {
        // 陈旧锚点清场（dev-board#788）：__ai_anchor_* 是一次会话内的临时定位句柄，
        // 却会跟着 docx 存盘，而 anchorSeq 每开一个 webview 都从 0 重来——不清掉，
        // 新会话的第一枚锚点就与上一次留下的同名，LO 静默给新书签改名，
        // anchorRange() 于是解析到上一次那处，find 对了、set_selection 落别处。
        // 换文档后上一份文档的 anchorId 本来就全部失效，没人能合法引用它们。
        try { dropAiAnchors(); } catch (e) {}
        // Revisions default ON for the real document too (same as bootDoc) — except the author's own
        // blank draft (recordChanges:false from the host, dev-board#1910).
        try { xModel.setPropertyValue('RecordChanges', recordOnLoad); } catch (e) {}
        resetRevisionView();
        // Round-9 P0 #1: apply initial ruler preference BEFORE first paintViewFrame() so Writer
        // never blits an initial horizontal-ruler frame into #qtcanvas before set_view_options arrives.
        if (p && p.initialViewOptions && p.initialViewOptions.ruler != null) {
          try {
            const vs = ctrl.getViewSettings();
            if (vs) {
              for (const k of ['ShowRulers', 'ShowHoriRuler', 'ShowVertRuler']) {
                try { vs.setPropertyValue(k, !!p.initialViewOptions.ruler); } catch (e) {}
              }
            }
          } catch (e) {}
        }
      }
      // 装载期的规范化（修订开关、显示模式、锚点清场；Calc/Impress 装载同样会置位）
      // 把刚打开的模型留在 modified 态。此后任何一条纯视图命令（set_chrome /
      // set_view_options）引起的 modify 广播都会过 isModified() 那道筛子、在 ready
      // 之后到达宿主——只打开就显示「更改待保存」，自动保存再把重新序列化的 docx
      // 传回去成了「待提交」（教程反馈 15，lowa-e2e open-not-dirty 实证）。
      // 装载结果就是磁盘上的文件：清掉这个标志，真编辑照常置位。
      try { if (xModel.isModified()) xModel.setModified(false); } catch (e) {}
      // Input typed into the previous model is not this model's: a settle must not report it as a change of the new
      // document (a reload after discarding changes would otherwise save the file just opened, #2738 F2).
      inputSinceExport = false;
      // 监听器放到规范化与清标志之后再装（台账 B10）：装早了，上面这些装载期改动（修订开关、
      // 显示模式、锚点清场；旧版 Word 2/6、Excel 5/95 导入时尤其多）会先向宿主报一声 modified，
      // 宿主若恰好已就绪就标脏、自动保存，把只是打开的原件按新格式写回磁盘。
      // The listener is per-model — the freshly-loaded component needs its own.
      try { installModifyListener(xModel); } catch (e) { log('XModifyListener 安装失败 / install failed: ' + errStr(e)); }
      // _default keeps modified components alive. Close only after successful
      // replacement: 33 retained models exhausted LOWA's 1 GiB heap (#1121).
      paintViewFrame(); // 新文档的视图窗口是新建的，深色要重新上一次
      if (!previous) post('ui_ready');
      if (previous && previous !== loaded) {
        try { previous.setModified(false); previous.close(true); }
        catch (e) { log('load_document: previous model close failed: ' + errStr(e)); }
      }
    };

    // blank：换回一份全新的空白 Writer 文档（台账 B5）。QuickLook 借预热备胎渲染幻灯片后
    // 用它清场，备胎原样归还池子，紧接着打开文件仍是热引擎；上一份文档照常经 retarget 关闭。
    if (blank) {
      const loaded = loadOfficeComponent('private:factory/swriter', '_default', 0, []);
      if (!loaded) { keepStated(); return { success: false, message: 'load_document: blank document could not be created' }; }
      retarget(loaded);
      return { success: true, blank: true, name: name, kind: docKindOf(), documentSeq: docSeq };
    }

    // zeta.js marshals JS→UNO sequences ONLY from plain Arrays (translateToEmbind
    // gates on Array.isArray), and sequence<byte> elements are SIGNED — so go
    // through an Int8Array view, then Array.from. Passing the typed array itself
    // reaches embind unconverted: 'Cannot pass "80,75,…" as …'. (Int8Array is
    // the shape of RESULTS only, and only in some zetajs builds.)
    const bytes = Array.from(new Int8Array(u8.buffer, u8.byteOffset, u8.byteLength));

    const errs = [];
    // 外来 docx 缺的 Word 缺省按 Word 补上（dev-board#2357、#2375），见 docxMissingWordDefaults
    let wordDefaults = null;
    // 原字节写进 MEMFS 的地址：第一种打开方式失败、走 stream 打开时，同样从这里记下原文件
    let writtenUrl = null;

    // Strategy 1: write bytes into MEMFS, load the file by URL (extension drives
    // filter auto-detection — same as perf_load's proven storeToURL/load path).
    try {
      const url = 'file:///tmp/ai_doc_' + (++docSeq) + '.' + ext;
      const sfa = css.ucb.SimpleFileAccess.create(context);
      try { if (sfa.exists(url)) sfa.kill(url); } catch (e) {}
      // zetajs named service constructors take the component context as the
      // implicit FIRST argument (zeta.js: `const context = arguments[0]`).
      // Omitting it made zetajs treat the byte sequence AS the context —
      // "context.getServiceManager is not a function" — so load_document never
      // succeeded on any engine until the host-side repro caught it.
      const stream = css.io.SequenceInputStream.createStreamFromSequence(context, bytes);
      sfa.writeFile(url, stream);
      try { stream.closeInput(); } catch (e) {}
      writtenUrl = url;
      if (!readOnlyReason && u8[0] === 0x50 && u8[1] === 0x4b) readOnlyReason = embeddedOfficeReadOnlyReason(url);
      try { if (ext === 'docx') wordDefaults = docxMissingWordDefaults(u8, url); } catch (e) { log('docxMissingWordDefaults: ' + errStr(e)); }
      const loaded = loadOfficeComponent(url, '_default', 0, [mkProp('ReadOnly', !!readOnlyReason), mkProp('AsTemplate', false)]);
      if (loaded) {
        try { if (ext === 'docx') applyWordDefaults(loaded, wordDefaults); } catch (e) { log('applyWordDefaults: ' + errStr(e)); }
        try { if (ext === 'docx') recordStatedDocx(loaded, url); } catch (e) { statedDocx = null; log('recordStatedDocx: ' + errStr(e)); }
        retarget(loaded);
        log('load_document: 已加载真实文档「' + name + '」/ loaded (' + u8.length + ' bytes, via file)');
        return { success: true, name: name, bytes: u8.length, via: 'file', kind: docKindOf(), readOnlyReason: readOnlyReason, documentSeq: docSeq };
      }
      errs.push('file: loadComponentFromURL returned null');
    } catch (e) { errs.push('file: ' + errStr(e)); }

    // Strategy 2: load directly from an in-memory stream (no MEMFS write). Needs
    // an explicit import filter since there is no URL extension to detect from.
    try {
      const filter = IMPORT_FILTERS[ext];
      const stream2 = css.io.SequenceInputStream.createStreamFromSequence(context, bytes);
      const args = [mkProp('InputStream', stream2), mkProp('ReadOnly', !!readOnlyReason), mkProp('AsTemplate', false)];
      if (filter) args.push(mkProp('FilterName', filter));
      const loaded = loadOfficeComponent('private:stream', '_default', 0, args);
      if (loaded) {
        standInScriptFonts = {};
        statedDocx = null;
        // 与第一种一样补屏幕缺省并记下原文件（dev-board#2375 复核 P2）。原字节没能写进 MEMFS、记不下原文件时不补：
        // 补了存盘就没法按原文件去掉，屏幕上的缺省会写进文件；不补则屏幕与存盘都是引擎原样。
        if (ext === 'docx' && writtenUrl) {
          try { applyWordDefaults(loaded, wordDefaults || (docxHasStyles(u8) ? null : { all: true, para: false, asian: true, complex: true })); } catch (e) { log('applyWordDefaults: ' + errStr(e)); }
          try { recordStatedDocx(loaded, writtenUrl); } catch (e) { statedDocx = null; log('recordStatedDocx: ' + errStr(e)); }
        } else if (ext === 'docx') log('load_document: 原文件没能写进 MEMFS，不补 Word 缺省 / original not in MEMFS, Word defaults not applied');
        retarget(loaded);
        log('load_document: 已加载真实文档「' + name + '」/ loaded (' + u8.length + ' bytes, via stream)');
        return { success: true, name: name, bytes: u8.length, via: 'stream', kind: docKindOf(), readOnlyReason: readOnlyReason, documentSeq: docSeq };
      }
      errs.push('stream: loadComponentFromURL returned null');
    } catch (e) { errs.push('stream: ' + errStr(e)); }

    // 两条路径都被引擎拒收 = 文件损坏 / 非法 XML / 格式不受支持（dev-board#1018）。
    // 真机实证（24.2.8-zhcn-r5，lowa-e2e load-rejected.mjs）：不传 InteractionHandler 时
    // 这类文件 **不弹模态框、不挂住**，loadComponentFromURL 在约 0.1s 内返回 null；
    // 挂一个记录型 InteractionHandler 也一次都不被调用。带稳定码回去，宿主据此直接落
    // 「文档无法打开」终态，不做无意义的重启重装。
    keepStated();
    return { success: false, code: 'DOC_REJECTED', message: 'load_document failed: ' + errs.join(' | ') };
  },
  // [Track E] export the current document as bytes (host-initiated save — the
  // mirror image of load_document): storeToURL into MEMFS, read the bytes back,
  // hand them to the host, which persists them via the backend upload endpoint.
  // The filter names in IMPORT_FILTERS are the registry FilterNames, valid for
  // BOTH directions for these formats (e.g. 'MS Word 2007 XML' imports AND
  // exports .docx).
  // [预热] 备胎空闲时把空白文档导出成 docx 再装回来一次（0.81「秒开」）。
  // 真机实测：一个引擎装第一份文档要多花约 1.3s 一次性初始化（与格式无关：先装 pptx，
  // 再装 docx 也快），之后每份只要 0.4s 左右；而每份文档都开在新的备胎上，于是每次
  // 打开都付这 1.3s。备胎空闲时先付掉，用户点开时就是「第二份文档」的速度。
  // 只在空白开机文档上做；导出→装回不经宿主保存链路，也不留 modified。
  warm_engine() {
    if (!xModel || xModel !== bootBlankModel || !isWriterDoc()) return { success: true, skipped: true };
    const t0 = performance.now();
    const ex = EXEC.export_document({ name: 'warm.docx' });
    if (ex && typeof ex.then === 'function') return { success: true, skipped: true }; // 空白开机文档不会走改写，防万一
    if (!ex || !ex.success) return { success: false, message: (ex && ex.message) || 'warm export failed' };
    const r = EXEC.load_document({ name: 'warm.docx', bytes: ex.bytes });
    try { if (xModel && xModel.isModified()) xModel.setModified(false); } catch (e) { /* ignore */ }
    log('warm_engine: 预热完成 / warmed in ' + Math.round(performance.now() - t0) + 'ms');
    return { success: !!(r && r.success), ms: Math.round(performance.now() - t0) };
  },
  export_document(p) {
    const name = String(p && p.name || 'document.docx');
    const ext = officeFileExtension(name, p && p.fileType);
    if (formatReadOnlyModel && formatReadOnlyModel === xModel) return { success: false, code: 'FORMAT_READ_ONLY', readOnlyReason: formatReadOnlyReason };
    // Word 2007 导出会将 compatibilityMode 15 降为 12；现代过滤器保留旧文档的较低模式。
    const filter = ext === 'docx' ? 'Office Open XML Text' : IMPORT_FILTERS[ext];
    if (!filter) return { success: false, code: 'UNSUPPORTED_EXPORT_FORMAT' };

    // Stream the store STRAIGHT INTO JS via a UNO XOutputStream implemented
    // here. Do NOT storeToURL a MEMFS file and read it back with Module.FS:
    // this office thread is an em-pthread whose JS-level FS is NOT the main
    // thread's file system (FS state lives on the main runtime; pthreads only
    // proxy at the syscall layer), so FS.readFile threw ENOENT on the device
    // (v0.3.1 real-machine report: save failed "No such file or directory").
    const chunks = [];
    let total = 0;
    const sink = zetajs.unoObject([css.io.XOutputStream], {
      writeBytes(seq) { // sequence<byte> -> Int8Array view
        const u8 = new Uint8Array(seq.buffer ? seq.buffer.slice(seq.byteOffset, seq.byteOffset + seq.byteLength) : seq);
        chunks.push(u8); total += u8.length;
      },
      flush() {},
      closeOutput() {},
    });
    const props = [mkProp('OutputStream', sink), mkProp('Overwrite', true)];
    if (filter) props.push(mkProp('FilterName', filter));
    // private:stream = "write to the OutputStream in the media descriptor" —
    // the standard LO idiom for exporting to memory (no filesystem involved).
    // storeToURL 会把文档标成 modified（实测：导出完 isModified() 恒为 true）。
    // 不复原的话宿主收到 modified 又排一次自动保存，形成保存死循环，所以这里
    // 既要在导出期间闭掉上报，也要把标志恢复成导出前的值。
    // 导出是同步的、跑在这条 office 线程上，期间不可能有用户编辑挤进来，
    // 复原不会吃掉真实修改；宿主侧的 dirty 是另一套独立记账，也不受影响。
    // Before the modified flag, the edit receipt and the save snapshot. Keys that could not be applied (#2657 finding
    // 3): the bytes still go out (they hold what is in the model), but no save snapshot, the modified flag stays set
    // and the result says so — the host does not show "saved".
    const drained = drainNativeKeys();
    const typedTexts = impressSaveStart(); // likewise: it may report the end of a text edit
    const wasModified = (() => { try { return !!xModel.isModified(); } catch (e) { return false; } })();
    // dev-board#2262: what these bytes contain — every edit up to this generation (export is synchronous).
    const edit = editReceipt();
    // The office queue has now applied earlier IME/AI writes. Export is
    // synchronous: later input can only modify the model after this snapshot.
    if (drained && Number.isSafeInteger(p && p.saveSnapshotId) && p.saveSnapshotId > 0)
      post('save-snapshot', { saveSnapshotId: p.saveSnapshotId });
    exportInFlight = true;
    noteAiAuthor();
    // dev-board#2237: in the user's Final view the docx body is the All Markup one, but word/settings.xml says
    // <w:revisionView w:insDel="0"/> (Word would open with every revision hidden). The executor client takes that element
    // out of the bytes; showing the changes for the export instead would pull the page to the caret on every autosave.
    const officeFeatures = exportFeatures(p, edit);
    const revisionsHiddenInSettings = ext === 'docx' && isWriterDoc() && layoutHidesChanges() && !(p && p.showChanges);
    try {
      const store = function () { withoutAiAnchors(function () { if (ext === 'docx') repairMoveRangeBookmarks(); xModel.storeToURL('private:stream', props); }); };
      withInlineMarkupForExport(store, revisionsHiddenInSettings);
    } finally {
      // 宿主的保存（带 saveSnapshotId）落下快照后，引擎这边就是「自上次保存以来没改过」：标志清成 false。
      // Impress 的 modify 广播只在 false→true 那一下发，复原成 true 的话之后单条格式类命令（如 AI 把标题
      // 改红）再也报不上来，宿主不标脏、不自动保存、关标签也不拦——改动丢失（O7 实测）。
      // Writer/Calc 每笔都广播，不受影响；宿主 dirty 独立记账，上传失败照常重试。其余导出（另存副本、比对）照旧复原。
      const savedSnapshot = Number.isSafeInteger(p && p.saveSnapshotId) && p.saveSnapshotId > 0;
      try {
        const target = savedSnapshot ? !drained : wasModified;
        if (!!xModel.isModified() !== target) xModel.setModified(target);
      } catch (e) { /* 只读文档等场景可能拒绝，忽略 */ }
      exportInFlight = false;
    }
    impressSaveDone(typedTexts);
    const verify = Number.isSafeInteger(p && p.saveSnapshotId) && p.saveSnapshotId > 0 ? lastEditedExpectation() : null;
    // #2657: a binary format (.ppt, .xls, .doc) cannot be read back by the host (the check reads zip parts). For these
    // the evidence is this command itself: the keys were drained, the store ran synchronously on this thread and the
    // expectation was read from the same model right after it, with no turn of the event loop in between. The host
    // takes that as saved only for an OLE2 (CFB) file carrying this mark; undrained input and pending or unknown
    // expectations never get it. Not covered: an export filter that drops what the model holds.
    if (verify && drained && !verify.pending && !verify.unknown && BINARY_EXPORT_EXTS[ext]) verify.modelReadAfterStore = true;
    saveSeq++;
    if (total === 0) return { success: false, message: 'export_document: store produced 0 bytes' };
    // The host's save holds this input now; a later settle reports only what comes after it.
    if (Number.isSafeInteger(p && p.saveSnapshotId) && p.saveSnapshotId > 0) inputSinceExport = false;
    let u8 = new Uint8Array(total);
    let off = 0;
    for (const c of chunks) { u8.set(c, off); off += c.length; }
    const done = function (bytes) {
      log('export_document: 已导出「' + name + '」/ exported (' + bytes.length + ' bytes, filter=' + (filter || 'auto') + ')');
      return Object.assign({ success: true, name: name, size: bytes.length, bytes: bytes, editSession: edit.editSession, editGen: edit.editGen }, officeFeatures === undefined ? {} : { officeFeatures: officeFeatures }, revisionsHiddenInSettings ? { revisionsHiddenInSettings: true } : {}, verify ? { verify: verify } : {}, drained ? {} : { inputNotApplied: true });
    };
    let changes = null;
    if (ext === 'docx' && (statedDocx || Object.keys(standInScriptFonts).length)) {
      try { changes = statedDocxChanges(u8); } catch (e) { log('statedDocxChanges: ' + errStr(e)); }
    }
    if (!changes) return done(u8);
    // 改写的部件压缩后再拼回；压缩不了（没有 CompressionStream 等）就不压缩存放，改写本身不丢
    const stored = function () { return done(zipRewrite(u8, changes) || u8); };
    if (typeof CompressionStream !== 'function') return stored();
    return deflateChanges(changes).then(function (c) { return done(zipRewrite(u8, c) || u8); },
      function (e) { log('deflateChanges: ' + errStr(e)); return stored(); });
  },
  // dev-board#3142: what the model holds (revisions, comments), read in slices so a key waits for one slice at most.
  // With editSession/editGen the answer is about exactly that state: any edit since ends it (superseded). Without, it
  // starts over after an edit until the document stays still long enough, or waitMs is up.
  get_office_features(p) {
    const at = p && p.editSession ? p : null, deadline = Date.now() + (Number(p && p.waitMs) || 0);
    const superseded = { success: false, code: REVIEW_READ_SUPERSEDED };
    return (async function () {
      const session = editReceipt().editSession;
      for (;;) {
        const edit = editReceipt(), epoch = paraIndexEpoch;
        if (edit.editSession !== session || (at && (at.editSession !== session || at.editGen !== edit.editGen))) return superseded;
        const steps = isWriterDoc() ? writerFeatureSteps() : null;
        if (!steps) return Object.assign({ success: true, officeFeatures: officeModelFeatures() }, edit);
        let step = null, sliceStart = Date.now();
        try {
          while (!(step = steps.next()).done) {
            if (Date.now() - sliceStart < REVIEW_READ_SLICE_MS) continue;
            await yieldMacrotask();
            // An export or a view switch moves positions without an edit: only the count starts over.
            if (editReceipt().editSession !== session || editGen !== edit.editGen || epoch !== paraIndexEpoch) break;
            sliceStart = Date.now();
          }
        } finally { steps.return(); }
        if (step.done) return Object.assign({ success: true, officeFeatures: step.value }, edit);
        if (!at && Date.now() >= deadline) return superseded;
        await new Promise(function (r) { setTimeout(r, 200); });
      }
    })();
  },
  // 导出当前文档为 PDF 字节（dev-board#886，宿主发起：原生「导出为 PDF」入口经
  // export-pdf-request 转到这里）。同 export_document 的 private:stream 写法——不落
  // MEMFS（pthread 读不回），也同样复原 modified 标志、导出期间闭掉 modified 上报，
  // 否则一次导出就触发一轮自动保存。版面按用户当前看到的显示方式导出，与原生一致；
  // finalView（文件树「转 PDF」的内置引擎兜底，dev-board#1967）按最终稿排版：Word 里
  // 有未处理修订且正显示修订时临时隐去、导完原样还回（只动显示，不碰修订、不标脏），
  // 与 soffice 路径（DocxFinalView）同一口径，回报 revisionsHidden 供提示。
  export_pdf(p) {
    const filter = { writer: 'writer_pdf_Export', calc: 'calc_pdf_Export', impress: 'impress_pdf_Export' }[docKindOf()];
    if (!filter) return { success: false, error: '当前文档类型不支持导出 PDF', message: '当前文档类型不支持导出 PDF' };
    drainNativeKeys();
    const typedTexts = impressSaveStart(); // the slides typed on read afresh, as for a save (#2657)
    const chunks = [];
    let total = 0;
    const sink = zetajs.unoObject([css.io.XOutputStream], {
      writeBytes(seq) {
        const u8 = new Uint8Array(seq.buffer ? seq.buffer.slice(seq.byteOffset, seq.byteOffset + seq.byteLength) : seq);
        chunks.push(u8); total += u8.length;
      },
      flush() {},
      closeOutput() {},
    });
    const wasModified = (() => { try { return !!xModel.isModified(); } catch (e) { return false; } })();
    const revisionsHidden = p && p.finalView && filter === 'writer_pdf_Export' ? countRedlines() : 0;
    // Same round trip as withInlineMarkupForExport, mirrored: the PDF consumes the layout,
    // so refresh after each switch (without it Writer's text reads and the next DOCX export
    // see a half-restored document).
    const viewBefore = revisionsHidden > 0 ? revisionViewState().mode : 'final';
    const hideMarkup = viewBefore !== 'final';
    // Also covers the view switches: refresh() would otherwise report the document modified.
    exportInFlight = true;
    if (hideMarkup) {
      const st = applyRevisionView('final');
      try { xModel.refresh(); } catch (e) {}
      if (st.mode !== 'final') {
        applyRevisionView(viewBefore);
        try { xModel.refresh(); } catch (e) {}
        invalidateParaIndex(); retireParkedParaIndexes();
        try { if (!!xModel.isModified() !== wasModified) xModel.setModified(wasModified); } catch (e) { /* ignore */ }
        exportInFlight = false;
        return { success: false, error: 'PDF 导出失败：无法按最终稿排版', message: 'PDF 导出失败：无法按最终稿排版' };
      }
    }
    try {
      xModel.storeToURL('private:stream', [mkProp('OutputStream', sink), mkProp('Overwrite', true), mkProp('FilterName', filter)]);
    } catch (e) {
      return { success: false, error: 'PDF 导出失败：' + errStr(e), message: 'PDF 导出失败：' + errStr(e) };
    } finally {
      if (hideMarkup) {
        const st = applyRevisionView(viewBefore);
        try { xModel.refresh(); } catch (e) {}
        // A relayout through the final view (deleted paragraph marks merge paragraphs) leaves
        // every cached paragraph range stale, the parked inline one included: reading those
        // returns empty strings and then breaks the engine. Rebuild from scratch next time.
        invalidateParaIndex(); retireParkedParaIndexes();
        if (st.mode !== viewBefore) log('export_pdf: 修订显示未能还原 / could not restore tracked-change view ' + viewBefore + ' (now ' + st.mode + ')');
      }
      try { if (!!xModel.isModified() !== wasModified) xModel.setModified(wasModified); } catch (e) { /* ignore */ }
      exportInFlight = false;
    }
    impressSaveDone(typedTexts);
    if (total === 0) return { success: false, error: 'PDF 导出结果为空', message: 'PDF 导出结果为空' };
    const u8 = new Uint8Array(total);
    let off = 0;
    for (const c of chunks) { u8.set(c, off); off += c.length; }
    log('export_pdf: 已导出 PDF / exported (' + u8.length + ' bytes, filter=' + filter + (revisionsHidden ? ', final view, ' + revisionsHidden + ' revisions hidden' : '') + ')');
    return { success: true, size: u8.length, bytes: u8, revisionsHidden: revisionsHidden };
  },
  // [diagnostic #66] report the resolved UI locale (ooLocale) so the host/verify
  // panel can confirm whether the injected zh-CN langpack took effect.
  get_ui_lang() { return Object.assign({ success: true }, readConfigLocale()); },
  // [diagnostic] which application modules the engine build actually contains —
  // private:factory/<module> returns null when that module was compiled out.
  // Ground truth for "can this engine open pptx/xlsx at all".
  probe_modules() {
    const out = {};
    for (const m of ['swriter', 'scalc', 'simpress', 'sdraw']) {
      try {
        const c = loadOfficeComponent('private:factory/' + m, '_blank', 0, [mkProp('Hidden', true)]);
        out[m] = !!c;
        try { if (c) c.close(false); } catch (e) { try { c.dispose(); } catch (e2) {} }
      } catch (e) { out[m] = 'error: ' + errStr(e); }
    }
    return Object.assign({ success: true }, out);
  },
  // [diagnostic] the font families the engine actually registered (device font
  // list). Ground truth for the CJK font-injection/alias chain — a family
  // missing here can only ever render via an alias to one that is present.
  // The metric faces (AWD … Metric, dev-board#2231; bundled-fonts.js HIDDEN_FONT_FAMILIES) only stand in for
  // 宋体/黑体/微软雅黑 and are never listed: a picked name would be written into the document. includeHidden: tests.
  list_fonts(p) {
    const showHidden = !!(p && p.includeHidden === true);
    try {
      const toolkit = css.awt.Toolkit.create(context);
      const dev = toolkit.createScreenCompatibleDevice(0, 0);
      const fds = dev.getFontDescriptors();
      const names = {};
      for (let i = 0; i < fds.length; i++) { if (showHidden || !HIDDEN_FONT_NAME.test(fds[i].Name)) names[fds[i].Name] = true; }
      const families = Object.keys(names).sort();
      return { success: true, count: families.length, families: families };
    } catch (e) { return { success: false, message: errStr(e) }; }
  },
  // ==================== 拟人式原语（感知 / 定位 / 格式 / 撤销） ====================
  // [感知] read the document as numbered paragraphs — the AI's "eyes". Windowed
  // (startParagraph + maxParagraphs, plus a char budget) so a 200-page contract
  // can be read in passes without blowing the tool-result size.
  // 走段落索引缓存：O(窗口) 而非 O(全文)，total 直接取索引长度。
  get_document_text(p) {
    const start = Math.max(0, Number(p && p.startParagraph) || 0);
    // bulk：宿主自己的后台读者（写作辅助词表、即时审校快照）一次取全文。__agent 读要切到最终稿视图、
    // 每次切换都让段落索引失效重建（2006 段的稿子每页 ~650ms，分页通读要 8–10 次，office-tier1 O8）；
    // 一次读完只建一次索引。AI 工具不带 bulk，仍按 500 段 / 15000 字分页。
    const bulk = !!(p && p.bulk === true);
    const maxParas = bulk ? Math.max(1, Math.min(Number(p && p.maxParagraphs) || 10000, 10000))
      : Math.max(1, Math.min(Number(p && p.maxParagraphs) || 200, 500));
    const charBudget = bulk ? 200000 : 15000;
    const finalCuts = p && p.__finalCuts instanceof Map ? p.__finalCuts : null;
    return withParaIndex(function (ix) {
      const total = ix.total;
      const paragraphs = [];
      let chars = 0;
      for (let i = start; i < total && paragraphs.length < maxParas && chars < charBudget; i++) {
        const el = ix.ranges[i];
        const raw = el.getString();
        const item = { index: i, text: finalCuts ? cutText(raw, finalCuts.get(i)) : raw, numbering: paragraphNumberingOf(el) };
        try {
          const lvl = el.getPropertyValue('OutlineLevel') || 0;
          if (lvl > 0) { item.headingLevel = lvl; item.style = el.getPropertyValue('ParaStyleName') || ''; }
        } catch (e) {}
        chars += item.text.length;
        paragraphs.push(item);
      }
      const r = { success: true, revision: currentReviewRevision(), scope: 'body-paragraphs', totalParagraphs: total, startParagraph: start, returned: paragraphs.length, paragraphs: paragraphs };
      if (start + paragraphs.length < total) { r.truncated = true; r.nextStartParagraph = start + paragraphs.length; }
      // Tables do not take paragraph numbers; list the ones inside this page where they sit. A table with
      // before == k stands just before paragraph k; the last page also takes tables after the last paragraph.
      const end = start + paragraphs.length;
      const inPage = (ix.tables || []).filter(function (t) { return t.before >= start && (t.before < end || (!r.truncated && t.before === total)); });
      if (inPage.length) r.tables = inPage.map(tableMarker);
      return r;
    });
  },
  // [感知] 发送时的「指针」：有选区 → 选区原文 + 锚点 + 段号；无选区 → 光标所在段 + 锚点 + 段号。
  // 供 AI 对话发送时一并带上，让「改这里 / 这段」一步 doc_replace_at_anchor 命中，不必先查找。
  // 仅 Writer；锚点沿用 find_text_locations 的书签机制（anchorBookmark）。
  get_ai_pointer() {
    if (!isWriterDoc()) return { success: true, kind: 'none' };
    const MAX_ANCHOR_CHARS = 2000;   // 选区超过这个长度不挂锚点（整块替换风险大，也不该是「这一句」）
    const MAX_PARA_CHARS = 600;      // 光标段落回传上限；超长段不挂锚点，让模型自己 doc_get_paragraph
    const selRange = selectionRange();
    const selText = selRange ? (selRange.getString() || '') : '';
    if (selText.length > 0) {
      let anchorId = null;
      if (selText.length <= MAX_ANCHOR_CHARS) { try { anchorId = silentPointerAnchor(selRange); } catch (e) {} }
      return { success: true, kind: 'selection', selectionText: selText.slice(0, MAX_ANCHOR_CHARS),
        anchorId: anchorId, paragraphIndex: headingChainOf(selRange).paragraphIndex };
    }
    const vc = ctrl.getViewCursor();
    let para = null;
    try {
      para = vc.getText().createTextCursorByRange(vc.getStart());
      para.gotoStartOfParagraph(false);
      para.gotoEndOfParagraph(true);
    } catch (e) { return { success: true, kind: 'none' }; }
    const text = para.getString() || '';
    if (!text.trim()) return { success: true, kind: 'none' };
    let anchorId = null;
    if (text.length <= MAX_PARA_CHARS) { try { anchorId = silentPointerAnchor(para); } catch (e) {} }
    return { success: true, kind: 'cursor', paragraphText: text.slice(0, MAX_PARA_CHARS),
      anchorId: anchorId, paragraphIndex: headingChainOf(vc).paragraphIndex };
  },
  // [感知] what's around the cursor right now — selection, chars before/after,
  // and the enclosing paragraph ("看一眼手边").
  get_cursor_context(p) {
    const vc = ctrl.getViewCursor();
    const ctx = contextAround(vc, Number(p && p.radius) || 80);
    return {
      success: true, selectedText: vc.getString(), hasSelection: (vc.getString() || '').length > 0,
      before: ctx.before, after: ctx.after, paragraph: (paragraphTextOf(vc) || '').slice(0, 300),
    };
  },
  // [定位] select the Nth (0-based) body paragraph or [index, endIndex] range, visibly (view scrolls to it).
  select_paragraph(p) {
    const idx = Number(p && p.index) || 0;
    if (p && p.endIndex != null && Number(p.endIndex) !== idx) {
      const sel = selectParagraphRange(idx, Number(p.endIndex));
      if (sel.error) return { success: false, message: sel.error };
      let txt = '';
      try { txt = ctrl.getViewCursor().getString() || ''; } catch (e) {}
      if (!txt) txt = sel.paragraphs.map(function (el) { return el.getString(); }).join('\n');
      return {
        success: true,
        index: sel.startIndex,
        endIndex: sel.endIndex,
        paragraphCount: sel.paragraphs.length,
        text: txt.slice(0, 300),
      };
    }
    const found = paraAt(idx);
    if (!found) return { success: false, message: 'paragraph index out of range: ' + idx };
    if (!selectVisibly(found)) return { success: false, message: 'could not select paragraph ' + idx };
    return { success: true, index: idx, text: found.getString(), numbering: paragraphNumberingOf(found) };
  },
  // [定位] drop the cursor at the start/end edge of the current selection — the
  // human move for "insert BEFORE/AFTER this" (compose with insert_at_cursor).
  collapse_selection(p) {
    const vc = ctrl.getViewCursor();
    const to = String(p && p.to || 'end');
    if (to === 'start') vc.collapseToStart(); else vc.collapseToEnd();
    return { success: true, to: to };
  },
  // [编辑] delete exactly what is selected (tracked). The anthropomorphic delete:
  // select first (user sees what's about to go), then cut.
  delete_selection() {
    const vc = ctrl.getViewCursor();
    const cells = editSelectedCells('', '删除');
    if (cells) return cells.success === false ? cells
      : Object.assign({ success: true, deletedText: cells.deletedText.slice(0, 200), deletedChars: cells.deletedText.length }, verifySnapshot());
    const cell = cellTextSelection(vc);
    let had = '';
    try { had = String((cell || vc).getString() || ''); } finally { releaseUno(cell); }
    if (had.length === 0) return { success: false, message: 'nothing selected — select_paragraph / set_selection first' };
    // read the cell range again inside: the hidden-deletion detour may change the selection before calling this
    const r = acrossHiddenMark(function () {
      const c = cellTextSelection(vc);
      // dev-board#2305: with the deletions hidden in the layout only, delete just the text shown
      try { if (!(layoutHidesChanges() && deleteShownOnly(c || vc))) (c || vc).setString(''); } finally { releaseUno(c); }
    }, '删除', true);
    if (r && r.success === false) return r;   // the selection moved: nothing was deleted, say so
    return Object.assign({ success: true, deletedText: had.slice(0, 200), deletedChars: had.length }, verifySnapshot());
  },
  // [格式] character formatting on the CURRENT selection (select first, then
  // format — same order a human works in) or on an explicit paragraph range
  // (startParagraph/endParagraph/paragraphIndex). Any subset of the params applies;
  // booleans false/'none' explicitly clear. CJK-safe via Asian/Complex siblings.
  // atCursor:true（自建工具栏传）= Word 语义：没有选区时把格式设在光标处，之后在这里
  // 敲的字沿用新格式。真引擎实证（24.2.8-zhcn-r5）：塌陷视图光标上 setPropertyValue
  // 会在光标处留一个空提示（empty hint），紧接着的 insertString（IME 提交走的就是它）
  // 把它撑开，新字即是新字号/字体；`get_ui_state` 读回的也是新值，工具栏显示跟得上。
  // AI 管线不传 atCursor，没选区照旧明确报错——否则模型会以为「格式已设」而文档上
  // 什么都看不见。
  format_selection(p) {
    const hasExplicitPara = p && (p.paragraphIndex != null || p.startParagraph != null || p.endParagraph != null);
    if (!hasExplicitPara && typeof isCalcDoc === 'function' && isCalcDoc()) {
      const rangeName = (p && p.range) ? String(p.range) : activeCalcRangeName();
      const cp = { range: rangeName };
      if (p && p.bold != null) cp.bold = !!p.bold;
      if (p && p.italic != null) cp.italic = !!p.italic;
      const rawUl = p && (p.underlineStyle != null ? p.underlineStyle : p.underline);
      if (rawUl != null) cp.underline = rawUl !== false && String(rawUl).toLowerCase() !== 'none';
      if (p && p.strikeout != null) cp.strikeout = !!p.strikeout;
      if (p && p.fontSize != null) {
        const sz = parseFontSizePt(p.fontSize);
        if (sz == null) return { success: false, message: 'bad fontSize: ' + p.fontSize };
        cp.fontSize = sz;
      }
      if (p && p.fontName != null) cp.fontName = String(p.fontName);
      if (p && p.fontNameAsian != null) cp.fontNameAsian = String(p.fontNameAsian);
      if (p && p.fontNameWestern != null) cp.fontNameWestern = String(p.fontNameWestern);
      if (p && p.color != null) cp.color = String(p.color);
      if (p && p.highlight != null) {
        if (String(p.highlight).toLowerCase() === 'none') cp.background = 'none';
        else {
          const hc = parseColor(p.highlight, HIGHLIGHT_COLORS);
          if (hc == null) return { success: false, message: 'bad highlight color: ' + p.highlight };
          cp.background = '#' + ('000000' + (hc >>> 0).toString(16)).slice(-6);
        }
      }
      return EXEC.sheet_format_cells(cp);
    }
    if (!hasExplicitPara && typeof isImpressDoc === 'function' && isImpressDoc()) {
      const ctx = activeImpressContext();
      const targetShapeName = (p && p.shapeName) ? String(p.shapeName) : ctx.selectedShapeName;
      if (!targetShapeName) return { success: false, message: '请先选中要设置格式的形状或文本框' };
      const sp = {
        slideNumber: (p && p.slideNumber != null) ? Number(p.slideNumber) : ctx.slideNumber,
        shapeName: targetShapeName,
      };
      if (p && p.bold != null) sp.bold = !!p.bold;
      if (p && p.italic != null) sp.italic = !!p.italic;
      const rawUl = p && (p.underlineStyle != null ? p.underlineStyle : p.underline);
      if (rawUl != null) {
        if (typeof rawUl === 'boolean') sp.underline = rawUl ? 'single' : 'none';
        else sp.underline = String(rawUl).toLowerCase() === 'none' ? 'none' : String(rawUl).toLowerCase();
      }
      if (p && (p.strikeout != null || p.strikethrough != null)) sp.strikethrough = !!(p.strikethrough != null ? p.strikethrough : p.strikeout);
      if (p && p.fontSize != null) {
        const sz = parseFontSizePt(p.fontSize);
        if (sz == null) return { success: false, message: 'bad fontSize: ' + p.fontSize };
        sp.fontSize = sz;
      }
      if (p && p.fontName != null) sp.fontName = String(p.fontName);
      if (p && p.fontNameAsian != null) sp.fontNameAsian = String(p.fontNameAsian);
      if (p && p.fontNameWestern != null) sp.fontNameWestern = String(p.fontNameWestern);
      if (p && p.color != null) sp.color = String(p.color);
      return EXEC.slide_format_text(sp);
    }
    const tgt = resolveFormatTargets(p);
    if (tgt.error) return { success: false, message: tgt.error };
    const vc = ctrl.getViewCursor();
    const collapsed = (vc.getString() || '').length === 0 && !tgt.explicitRange;
    if (collapsed && !p.atCursor) return { success: false, message: 'nothing selected — select first, then format' };
    let hiColor = null;
    if (p.highlight != null) {
      hiColor = parseColor(p.highlight, HIGHLIGHT_COLORS);
      if (hiColor == null) return { success: false, message: 'bad highlight color: ' + p.highlight + ' (use yellow/green/cyan/magenta/red/blue/gray/none or #RRGGBB)' };
    }
    let fgColor = null;
    if (p.color != null) {
      fgColor = parseColor(p.color, { auto: -1 });
      if (fgColor == null) return { success: false, message: 'bad color: ' + p.color + ' (use #RRGGBB or auto)' };
    }
    let parsedSize = null;
    if (p.fontSize != null) {
      parsedSize = parseFontSizePt(p.fontSize);
      if (parsedSize == null) return { success: false, message: 'bad fontSize: ' + p.fontSize + ' (use number in pt or Chinese size like 小四/四号/三号)' };
    }
    let ulSpec = null;
    const rawUl = p.underlineStyle != null ? p.underlineStyle : p.underline;
    if (rawUl != null) ulSpec = resolveUnderlineEnum(rawUl);
    const applied = {};
    if (p.bold != null) applied.bold = !!p.bold;
    if (p.italic != null) applied.italic = !!p.italic;
    if (ulSpec != null) applied.underline = ulSpec.label;
    if (p.strikeout != null) applied.strikeout = !!p.strikeout;
    if (p.highlight != null) applied.highlight = String(p.highlight);
    if (p.color != null) applied.color = String(p.color);
    if (parsedSize != null) applied.fontSize = parsedSize;
    if (p.fontName != null) applied.fontName = String(p.fontName);
    if (p.fontNameWestern != null) applied.fontNameWestern = String(p.fontNameWestern);
    if (p.fontNameAsian != null) applied.fontNameAsian = String(p.fontNameAsian);
    if (Object.keys(applied).length === 0) return { success: false, message: 'no format params given' };
    const applyCharProps = function (target) {
      if (!target || typeof target.setPropertyValue !== 'function') return;
      if (p.bold != null) setCharProp(target, 'CharWeight', p.bold ? css.awt.FontWeight.BOLD : css.awt.FontWeight.NORMAL);
      if (p.italic != null) setCharProp(target, 'CharPosture', p.italic ? css.awt.FontSlant.ITALIC : css.awt.FontSlant.NONE);
      if (ulSpec != null) target.setPropertyValue('CharUnderline', ulSpec.value);
      if (p.strikeout != null) target.setPropertyValue('CharStrikeout', p.strikeout ? css.awt.FontStrikeout.SINGLE : css.awt.FontStrikeout.NONE);
      if (hiColor != null) target.setPropertyValue('CharHighlight', hiColor);
      if (fgColor != null) setCharColor(target, fgColor);
      if (parsedSize != null) setCharProp(target, 'CharHeight', parsedSize);
      if (p.fontName != null) setCharProp(target, 'CharFontName', String(p.fontName));
      // 西文字体单独设（不覆盖 CharFontNameAsian）；中文字体单独设时放在后面确保生效
      if (p.fontNameWestern != null) {
        target.setPropertyValue('CharFontName', String(p.fontNameWestern));
        try { target.setPropertyValue('CharFontNameComplex', String(p.fontNameWestern)); } catch (e) {}
      }
      if (p.fontNameAsian != null) target.setPropertyValue('CharFontNameAsian', String(p.fontNameAsian));
    };
    const selStr = vc.getString() || '';
    const coverWholeParas = tgt.explicitRange
      || tgt.paragraphs.length > 1
      || (tgt.paragraphs.length === 1 && selStr === (tgt.paragraphs[0].getString() || ''));
    if (coverWholeParas && tgt.paragraphs.length > 0) {
      lockModel();
      try {
        applyCharProps(vc);
        for (let i = 0; i < tgt.paragraphs.length; i++) {
          const el = tgt.paragraphs[i];
          applyCharProps(el);
          try {
            if (typeof el.getText === 'function') {
              const cur = el.getText().createTextCursorByRange(el);
              if (cur && cur !== el) applyCharProps(cur);
            }
          } catch (e) {}
        }
      } finally { unlockModel(); }
    } else {
      applyCharProps(vc);
    }
    const res = { success: true, applied: applied, selectedText: (vc.getString() || '').slice(0, 100), atCursor: collapsed };
    if (tgt.explicitRange) {
      res.startParagraph = tgt.startParagraph;
      res.endParagraph = tgt.endParagraph;
      res.paragraphCount = tgt.paragraphs.length;
    }
    return res;
  },
  // [格式] paragraph-level formatting on the selection's paragraph(s): alignment,
  // paragraph style, line spacing, space before/after, indents. headingLevel 1-9
  // maps to the programmatic style name ('Heading N', valid regardless of UI
  // language); 0 = back to body ('Standard').
  set_paragraph_format(p) {
    const hasExplicitPara = p && (p.paragraphIndex != null || p.startParagraph != null || p.endParagraph != null);
    if (!hasExplicitPara && typeof isCalcDoc === 'function' && isCalcDoc()) {
      const rangeName = (p && p.range) ? String(p.range) : activeCalcRangeName();
      const cp = { range: rangeName };
      if (p && p.alignment != null) {
        const al = String(p.alignment).toLowerCase();
        cp.hAlign = (al === 'left' || al === 'center' || al === 'right') ? al : 'standard';
      }
      if (p && p.vAlign != null) cp.vAlign = String(p.vAlign);
      if (p && p.wrap != null) cp.wrap = !!p.wrap;
      if (Object.keys(cp).length <= 1) return { success: true, applied: {} };
      return EXEC.sheet_format_cells(cp);
    }
    if (!hasExplicitPara && typeof isImpressDoc === 'function' && isImpressDoc()) {
      const ctx = activeImpressContext();
      const targetShapeName = (p && p.shapeName) ? String(p.shapeName) : ctx.selectedShapeName;
      if (!targetShapeName) return { success: false, message: '请先选中要设置段落格式的形状或文本框' };
      const sp = {
        slideNumber: (p && p.slideNumber != null) ? Number(p.slideNumber) : ctx.slideNumber,
        shapeName: targetShapeName,
      };
      if (p && (p.styleName != null || p.headingLevel != null)) return slideError('SLIDE_UNSUPPORTED_PARAGRAPH_STYLE');
      for (const key of ['alignment', 'anchorText', 'lineSpacingMode', 'lineSpacingValue',
        'spaceBeforePt', 'spaceAfterPt', 'spaceBeforeLines', 'spaceAfterLines',
        'firstLineIndentPt', 'firstLineIndentChars', 'leftIndentPt', 'leftIndentChars', 'rightIndentPt']) {
        if (p && p[key] != null) sp[key] = p[key];
      }
      return EXEC.slide_format_text(sp);
    }
    const tgt = resolveFormatTargets(p);
    if (tgt.error) return { success: false, message: tgt.error };
    const vc = ctrl.getViewCursor();
    const applied = {};
    let alignment = null;
    if (p.alignment != null) {
      const m = {
        left: css.style.ParagraphAdjust.LEFT,
        right: css.style.ParagraphAdjust.RIGHT,
        center: css.style.ParagraphAdjust.CENTER,
        justify: css.style.ParagraphAdjust.BLOCK,
        both: css.style.ParagraphAdjust.BLOCK,
        distribute: css.style.ParagraphAdjust.BLOCK,
      };
      alignment = m[String(p.alignment).toLowerCase()];
      if (alignment == null) return { success: false, message: 'bad alignment: ' + p.alignment + ' (left/right/center/justify)' };
      applied.alignment = String(p.alignment);
    }
    let styleName = p.styleName != null ? String(p.styleName) : null;
    if (p.headingLevel != null) {
      const lvl = Number(p.headingLevel);
      styleName = lvl >= 1 && lvl <= 9 ? 'Heading ' + lvl : 'Standard';
    }
    if (styleName != null) applied.styleName = styleName;
    // 行距：single / 1.5 / double / multiple / proportional / atLeast / exactly（及常见别名）
    let parsedLs = null;
    if (p.lineSpacingMode != null) {
      parsedLs = parseLineSpacingSpec(p.lineSpacingMode, p.lineSpacingValue);
      if (parsedLs.error) return { success: false, message: parsedLs.error };
      const mode = String(p.lineSpacingMode);
      const v = Number(p.lineSpacingValue) || 0;
      applied.lineSpacing = mode + (v > 0 ? ':' + v : '');
    }
    if (p.spaceBeforePt != null) applied.spaceBeforePt = Number(p.spaceBeforePt);
    else if (p.spaceBeforeLines != null) applied.spaceBeforeLines = Number(p.spaceBeforeLines);
    if (p.spaceAfterPt != null) applied.spaceAfterPt = Number(p.spaceAfterPt);
    else if (p.spaceAfterLines != null) applied.spaceAfterLines = Number(p.spaceAfterLines);
    if (p.firstLineIndentChars != null) applied.firstLineIndentChars = Number(p.firstLineIndentChars);
    else if (p.firstLineIndentPt != null) applied.firstLineIndentPt = Number(p.firstLineIndentPt);
    if (p.leftIndentChars != null) applied.leftIndentChars = Number(p.leftIndentChars);
    else if (p.leftIndentPt != null) applied.leftIndentPt = Number(p.leftIndentPt);
    if (p.rightIndentPt != null) applied.rightIndentPt = Number(p.rightIndentPt);
    if (Object.keys(applied).length === 0) return { success: false, message: 'no paragraph format params given' };
    const applyParaProps = function (target) {
      if (!target || typeof target.setPropertyValue !== 'function') return;
      if (styleName != null) target.setPropertyValue('ParaStyleName', styleName);
      // 切换段落样式会重置对齐；用户同次明确给出的格式必须在样式之后应用。
      if (alignment != null) target.setPropertyValue('ParaAdjust', alignment);
      if (parsedLs != null) target.setPropertyValue('ParaLineSpacing', new css.style.LineSpacing(parsedLs.ls));
      const chPt = effectiveCharHeightPt(target, vc);
      if (p.spaceBeforePt != null) target.setPropertyValue('ParaTopMargin', ptToMm100(p.spaceBeforePt));
      else if (p.spaceBeforeLines != null) target.setPropertyValue('ParaTopMargin', ptToMm100(Number(p.spaceBeforeLines) * chPt * 1.2));
      if (p.spaceAfterPt != null) target.setPropertyValue('ParaBottomMargin', ptToMm100(p.spaceAfterPt));
      else if (p.spaceAfterLines != null) target.setPropertyValue('ParaBottomMargin', ptToMm100(Number(p.spaceAfterLines) * chPt * 1.2));
      // 首行缩进按"字符"数折算：优先按中文实际字号 CharHeightAsian 计算（CJK 方块字口径）
      if (p.firstLineIndentChars != null) {
        const chars = Number(p.firstLineIndentChars);
        target.setPropertyValue('ParaFirstLineIndent', ptToMm100(chars * chPt));
        if (chars === 0 && p.leftIndentPt == null && p.leftIndentChars == null && !readParagraphLabel(target)) {
          try { target.setPropertyValue('ParaLeftMargin', 0); } catch (e) {}
        }
      } else if (p.firstLineIndentPt != null) {
        const ptVal = Number(p.firstLineIndentPt);
        target.setPropertyValue('ParaFirstLineIndent', ptToMm100(ptVal));
        if (ptVal === 0 && p.leftIndentPt == null && p.leftIndentChars == null && !readParagraphLabel(target)) {
          try { target.setPropertyValue('ParaLeftMargin', 0); } catch (e) {}
        }
      }
      if (p.leftIndentChars != null) target.setPropertyValue('ParaLeftMargin', ptToMm100(Number(p.leftIndentChars) * chPt));
      else if (p.leftIndentPt != null) target.setPropertyValue('ParaLeftMargin', ptToMm100(p.leftIndentPt));
      if (p.rightIndentPt != null) target.setPropertyValue('ParaRightMargin', ptToMm100(p.rightIndentPt));
    };
    if (tgt.paragraphs.length > 1) {
      lockModel();
      try {
        applyParaProps(vc);
        for (let i = 0; i < tgt.paragraphs.length; i++) applyParaProps(tgt.paragraphs[i]);
      } finally { unlockModel(); }
    } else {
      applyParaProps(vc);
      if (tgt.paragraphs.length === 1) applyParaProps(tgt.paragraphs[0]);
    }
    const out = Object.assign({ success: true, applied: applied }, verifySnapshot());
    if (tgt.explicitRange) {
      out.startParagraph = tgt.startParagraph;
      out.endParagraph = tgt.endParagraph;
      out.paragraphCount = tgt.paragraphs.length;
    }
    return out;
  },
  // [格式] 给选区所在段落设置编号/项目符号。preset: bullet（•）/ decimal（1. 2.）/
  // chinese（一、二、）/ clause（第一条）/ paren_chinese（（一））/ multilevel（1. → 1.1 → 1.1.1）/ none（去掉编号）。
  set_numbering(p) {
    const tgt = resolveFormatTargets(p);
    if (tgt.error) return { success: false, message: tgt.error };
    const preset = String(p.preset || 'decimal');
    if (preset === 'none') {
      dispatchUno('.uno:RemoveBullets');
      const vc = ctrl.getViewCursor();
      // 若跨段选区或样式绑定编号导致 RemoveBullets 未彻底清除，逐段补充清空 NumberingStyleName 并复位悬挂缩进
      const clearNumOn = function (ps) {
        if (!ps || typeof ps.setPropertyValue !== 'function') return;
        try {
          if (ps.getPropertyValue('NumberingIsNumber') !== false) {
            try { ps.setPropertyValue('NumberingStyleName', ''); } catch (e) {}
            try { ps.setPropertyValue('NumberingRules', null); } catch (e) {}
          }
        } catch (e) {}
        try {
          const fi = Number(ps.getPropertyValue('ParaFirstLineIndent')) || 0;
          if (fi < 0) {
            ps.setPropertyValue('ParaFirstLineIndent', 0);
            ps.setPropertyValue('ParaLeftMargin', 0);
          }
        } catch (e) {}
      };
      for (let i = 0; i < tgt.paragraphs.length; i++) clearNumOn(tgt.paragraphs[i]);
      // UNO 派发可能不抛错却没有生效；去列表必须用真实状态判定，不能只回显 preset。
      const isNumbered = ctrl.getViewCursor().getPropertyValue('NumberingIsNumber');
      if (isNumbered !== false) return tableFail('项目符号或编号尚未清除，请重新选中目标段落后重试，并用 doc_get_formatting 核验');
      return Object.assign({ success: true, preset: 'none', isNumbered: false }, verifySnapshot());
    }
    const lvl = Math.max(1, Math.min(Number(p.level) || 1, 9)) - 1;
    let rules = null;
    try { rules = makeNumberingRules(preset); } catch (e) {
      // NumberingRules 编组兜底：bullet/decimal 退回引擎默认列表命令
      if (preset === 'bullet') { dispatchUno('.uno:DefaultBullet'); return Object.assign({ success: true, preset: preset, via: 'uno-default' }, verifySnapshot()); }
      if (preset === 'decimal') { dispatchUno('.uno:DefaultNumbering'); return Object.assign({ success: true, preset: preset, via: 'uno-default' }, verifySnapshot()); }
      return { success: false, message: 'set_numbering failed: ' + errStr(e) };
    }
    const vc = ctrl.getViewCursor();
    vc.setPropertyValue('NumberingRules', rules);
    vc.setPropertyValue('NumberingLevel', lvl);
    if (tgt.paragraphs.length > 1) {
      lockModel();
      try {
        for (let i = 0; i < tgt.paragraphs.length; i++) {
          try {
            tgt.paragraphs[i].setPropertyValue('NumberingRules', rules);
            tgt.paragraphs[i].setPropertyValue('NumberingLevel', lvl);
          } catch (e) {}
        }
      } finally { unlockModel(); }
    }
    return Object.assign({ success: true, preset: preset, level: lvl + 1 }, verifySnapshot());
  },
  // [格式] 表格格式：边框/字号/首行加粗居中/单元格垂直对齐/数字居右/列宽/行高。
  // 不传 tableIndex 时作用于光标所在表格。applyStandard=true 一键套标准表格式
  //（Grid 1.5 磅、10 号、段前后 0.2 行、首行加粗居中、垂直居中、数字居右）。
  format_table(p) {
    const table = currentTextTable(p);
    if (!table) return { success: false, message: '光标不在表格内，且未指定有效 tableIndex（0 开始）' };
    const applied = {};
    if (p.applyStandard) {
      styleTableStandard(table, { headerRows: p.firstRowBold === false ? 0 : 1 });
      applied.standard = true;
    }
    // 边框：borderPreset(all|threeLine|outer|none)；borderWidthPt 内外同宽；
    // outsideBorderWidthPt / insideBorderWidthPt 分设；
    // borderColor / borderStyle(single|double|dashed) 单独给时宽度沿用画像值。
    if (p.borderPreset != null || p.borderWidthPt != null || p.outsideBorderWidthPt != null || p.insideBorderWidthPt != null || p.borderColor != null || p.borderStyle != null) {
      let preset = null;
      if (p.borderPreset != null) {
        const rawPreset = String(p.borderPreset).trim().toLowerCase();
        preset = rawPreset === 'threeline' ? 'threeLine' : rawPreset;
        if (['all', 'threeLine', 'outer', 'none'].indexOf(preset) < 0) {
          return { success: false, message: 'bad borderPreset: ' + p.borderPreset + ' (all/threeLine/outer/none)' };
        }
      }
      const color = p.borderColor != null ? parseColor(p.borderColor, { black: 0 }) : HOUSE.tableBorder.color;
      if (color == null) return { success: false, message: 'bad borderColor: ' + p.borderColor + ' (use #RRGGBB)' };
      const style = p.borderStyle != null ? String(p.borderStyle).toLowerCase() : HOUSE.tableBorder.style;
      if (['single', 'double', 'dashed'].indexOf(style) < 0) return { success: false, message: 'bad borderStyle: ' + p.borderStyle + ' (single/double/dashed)' };
      const outsideMm = p.outsideBorderWidthPt != null ? ptToMm100(p.outsideBorderWidthPt) : p.borderWidthPt != null ? ptToMm100(p.borderWidthPt) : (preset === 'threeLine' ? null : HOUSE.tableBorder.outsideMm);
      const insideMm = p.insideBorderWidthPt != null ? ptToMm100(p.insideBorderWidthPt) : p.borderWidthPt != null ? ptToMm100(p.borderWidthPt) : (preset === 'threeLine' ? null : outsideMm);
      try { applyTableBorders(table, { preset: preset || 'all', outsideMm: outsideMm, insideMm: insideMm, color: color, style: style }); }
      catch (e) { return { success: false, message: '边框设置失败: ' + errStr(e) }; }
      if (preset != null) applied.borderPreset = preset;
      if (p.borderWidthPt != null) applied.borderWidthPt = Number(p.borderWidthPt);
      if (p.outsideBorderWidthPt != null) applied.outsideBorderWidthPt = Number(p.outsideBorderWidthPt);
      if (p.insideBorderWidthPt != null) applied.insideBorderWidthPt = Number(p.insideBorderWidthPt);
      if (p.borderColor != null) applied.borderColor = String(p.borderColor);
      if (p.borderStyle != null) applied.borderStyle = style;
    }
    const names = table.getCellNames();
    // 表头底纹（首行；'none' 清除）与跨页重复表头
    if (p.headerFill != null) {
      const fill = String(p.headerFill).toLowerCase() === 'none' ? -1 : parseColor(p.headerFill, {});
      if (fill == null) return { success: false, message: 'bad headerFill: ' + p.headerFill + ' (use #RRGGBB or none)' };
      for (let i = 0; i < names.length; i++) {
        if (parseInt(String(names[i]).replace(/^[A-Z]+/, ''), 10) !== 1) continue;
        try { table.getCellByName(names[i]).setPropertyValue('BackColor', fill); } catch (e) {}
      }
      applied.headerFill = String(p.headerFill);
    }
    if (p.repeatHeader != null) {
      try {
        table.setPropertyValue('RepeatHeadline', !!p.repeatHeader);
        if (p.repeatHeader) table.setPropertyValue('HeaderRowCount', 1);
        applied.repeatHeader = !!p.repeatHeader;
      } catch (e) { return { success: false, message: '重复表头设置失败: ' + errStr(e) }; }
    }
    if (p.fontSizePt != null || p.cellVerticalAlign != null || p.firstRowBold != null) {
      const vmap = { top: css.text.VertOrientation.TOP, center: css.text.VertOrientation.CENTER, bottom: css.text.VertOrientation.BOTTOM };
      for (let i = 0; i < names.length; i++) {
        const cell = table.getCellByName(names[i]);
        const rowIdx = parseInt(String(names[i]).replace(/^[A-Z]+/, ''), 10) - 1;
        if (p.cellVerticalAlign != null) {
          const v = vmap[String(p.cellVerticalAlign).toLowerCase()];
          if (v == null) return { success: false, message: 'bad cellVerticalAlign: ' + p.cellVerticalAlign + ' (top/center/bottom)' };
          try { cell.setPropertyValue('VertOrient', shortAny(v)); } catch (e) {}
        }
        try {
          const ct = cell.createTextCursor();
          ct.gotoStart(false); ct.gotoEnd(true);
          if (p.fontSizePt != null) setCharProp(ct, 'CharHeight', Number(p.fontSizePt));
          if (p.firstRowBold != null && rowIdx === 0) setCharProp(ct, 'CharWeight', p.firstRowBold ? css.awt.FontWeight.BOLD : css.awt.FontWeight.NORMAL);
        } catch (e) {}
      }
      if (p.fontSizePt != null) applied.fontSizePt = Number(p.fontSizePt);
      if (p.cellVerticalAlign != null) applied.cellVerticalAlign = String(p.cellVerticalAlign);
      if (p.firstRowBold != null) applied.firstRowBold = !!p.firstRowBold;
    }
    // 列宽：百分比数组（如 [20,50,30]）或厘米数组（按比例折算，表宽不变），个数必须等于列数
    const widthsRaw = p.columnWidthsPercent != null ? p.columnWidthsPercent : p.columnWidthsCm;
    if (widthsRaw != null) {
      try {
        const pct = Array.isArray(widthsRaw) ? widthsRaw.map(Number) : String(widthsRaw).split(/[,，\s]+/).filter(Boolean).map(Number);
        if (pct.some(function (v) { return !(v > 0); })) return { success: false, message: '列宽必须是正数: ' + JSON.stringify(widthsRaw) };
        const seps = table.getPropertyValue('TableColumnSeparators');
        const nCols = (seps ? seps.length : 0) + 1;
        if (pct.length !== nCols) return { success: false, message: '列宽个数(' + pct.length + ')与表格列数(' + nCols + ')不符' };
        const relSum = table.getPropertyValue('TableColumnRelativeSum');
        // 不 new css.text.TableColumnSeparator（zetajs 报 unregistered UNO type，e2e 组 29 实锤）：
        // 改写读回的分隔符数组再原样设回，个数不变只动 Position。
        let acc = 0;
        const total = pct.reduce(function (a, b) { return a + b; }, 0);
        for (let i = 0; i < pct.length - 1; i++) {
          acc += pct[i];
          seps[i].Position = Math.round(relSum * acc / total);
          seps[i].IsVisible = true;
        }
        table.setPropertyValue('TableColumnSeparators', seps);
        if (p.columnWidthsPercent != null) applied.columnWidthsPercent = pct; else applied.columnWidthsCm = pct;
      } catch (e) {
        // 本引擎（zh-CN r4）的 WASM 桥没注册 TableColumnSeparator 结构，读回再设回也抛
        // "unregistered UNO type"（e2e 组 29 实锤）——说人话拒绝，别让模型反复撞。
        const msg = errStr(e);
        return { success: false, message: /unregistered UNO type/.test(msg)
          ? '当前编辑器引擎不支持按列设宽（TableColumnSeparator 未在 WASM 桥注册），请改用 Word 打开后手工调整列宽'
          : '列宽设置失败: ' + msg };
      }
    }
    // 行高（磅）。rowHeightRule: 'min'（最小值，默认）| 'exact'（固定值）
    if (p.rowHeightPt != null) {
      try {
        const rows = table.getRows();
        const h = ptToMm100(p.rowHeightPt);
        const exact = String(p.rowHeightRule || 'min') === 'exact';
        for (let i = 0; i < rows.getCount(); i++) {
          const row = rows.getByIndex(i);
          row.setPropertyValue('IsAutoHeight', !exact);
          row.setPropertyValue('Height', h);
        }
        applied.rowHeightPt = Number(p.rowHeightPt);
      } catch (e) { return { success: false, message: '行高设置失败: ' + errStr(e) }; }
    }
    if (Object.keys(applied).length === 0) return { success: false, message: 'no table format params given' };
    let tname = ''; try { tname = table.getName(); } catch (e) {}
    return { success: true, table: tname, applied: applied };
  },
  // [插入] 在光标处插入一张按标准格式排好的表。rows: string[][]（第一行默认表头）。
  insert_table(p) {
    const rows = p.rows;
    if (!Array.isArray(rows) || !rows.length || !Array.isArray(rows[0])) {
      return { success: false, message: 'insert_table requires {rows: string[][]}' };
    }
    if (rows.length > 200 || rows[0].length > 20) return { success: false, message: '表格过大（上限 200 行 × 20 列）' };
    const headerRows = p.headerRow === false ? 0 : 1;
    let table;
    try { table = insertStyledTable(rows, headerRows); }
    catch (e) { return { success: false, message: 'insert_table failed: ' + errStr(e) }; }
    let tname = ''; try { tname = table.getName(); } catch (e) {}
    return Object.assign({ success: true, table: tname, rows: rows.length, cols: rows[0].length }, verifySnapshot());
  },
  // [表格·感知] 读一张表为二维数组——"改一格"的前置：模型得先看见表长什么样。
  // 定位：tableName / tableIndex（0 开始），缺省用光标所在表。
  table_read(p) {
    const r = resolveWriterTable(p);
    if (r.error) return tableFail(r.error);
    const dims = tableDims(r.table);
    if (dims.error) return tableFail(dims.error);
    const maxRows = Math.min(dims.rows, Math.max(1, Number(p.maxRows) || 200));
    const maxCols = Math.min(dims.cols, Math.max(1, Number(p.maxCols) || 30));
    const cells = [];
    let missing = 0;
    for (let rw = 0; rw < maxRows; rw++) {
      const line = [];
      for (let c = 0; c < maxCols; c++) {
        let v = null;
        try { const cell = r.table.getCellByName(cellName(c, rw)); if (cell) v = String(cell.getString()); } catch (e) {}
        if (v === null) missing++;
        line.push(v === null ? '' : v);
      }
      cells.push(line);
    }
    const out = {
      success: true, table: r.name, tableIndex: r.index, tables: r.count,
      rows: dims.rows, cols: dims.cols, cells: cells,
      truncated: maxRows < dims.rows || maxCols < dims.cols,
    };
    // 合并/拆分过的单元格不叫 A1 这种名字，按网格取会取空——明说，否则模型会
    // 以为那些格真是空的，然后 table_set_cell 打在不存在的名字上。
    if (missing) out.note = '有 ' + missing + ' 个网格位置按 A1 式单元格名取不到（表格存在合并或拆分单元格），这些位置以空串返回；对它们做单元格级修改会失败。';
    return out;
  },
  // [表格·改] 改一格文本。修订模式下走字符级最小修订（同 replace_selection 的口径），
  // 只有差异字符落修订，而不是整格删了重打。
  table_set_cell(p) {
    const r = resolveWriterTable(p);
    if (r.error) return tableFail(r.error);
    const ref = parseCellRef(p.cell);
    if (!ref) return tableFail('单元格定位非法: ' + p.cell + '（应形如 B2：列字母 + 行号，行号 1 开始）');
    const dims = tableDims(r.table);
    let cell = null;
    try { cell = r.table.getCellByName(ref.name); } catch (e) {}
    if (!cell) {
      return tableFail('单元格不存在: ' + ref.name + '（表格「' + r.name + '」共 '
        + (dims.rows || '?') + ' 行 × ' + (dims.cols || '?') + ' 列；合并或拆分过的格子不叫这种名字，先用 doc_table_read 看清）');
    }
    const text = String(p.text == null ? '' : p.text);
    let oldText = '';
    try { oldText = String(cell.getString()); } catch (e) {}
    const rcState = recordChangesState(xModel), rcOn = rcState === true;
    let via = 'setString';
    lockModel();
    try {
      // one undo step, however many pieces the minimal redline writes (dev-board#3097)
      const refused = inUndoStep('写入单元格', function () {
        if (!rcOn || !oldText.length) { cell.setString(text); return; }
        const cur = cell.createTextCursor();
        cur.gotoStart(false);
        cur.gotoEnd(true);
        // another reviewer's hidden deletion in the cell (final-text view): written as a selection edit, or refused
        // (db#2259; a plain write drops it from the file)
        if (rangeCrossesHiddenDeletion(cur)) {
          const w = writeRangeTracked(cur, text, '写入单元格');
          if (w && w.success === false) return Object.assign(tableFail(w.message), w.code ? { code: w.code } : {});
          via = 'trackedAcrossHidden';
        } else if (applyMinimalRedline(cur, text)) via = 'minimalRedline';
        else cell.setString(text);
      });
      if (refused) return refused;
    } catch (e) { return tableFail('写入单元格失败: ' + errStr(e)); } finally { unlockModel(); }
    // 拟人：把视图光标停在刚改的格里，用户看得见改在哪，后续原语也能省掉 tableIndex。
    try { ctrl.getViewCursor().gotoRange(cell.getStart(), false); } catch (e) {}
    return {
      success: true, table: r.name, tableIndex: r.index, cell: ref.name,
      oldText: oldText, text: text, via: via, recordChanges: rcState,
    };
  },
  // [表格·改] 插入行。position = 1 开始的行号，新行插在该行之前；缺省追加到表尾。
  table_add_row(p) {
    const r = resolveWriterTable(p);
    if (r.error) return tableFail(r.error);
    const dims = tableDims(r.table);
    if (dims.error) return tableFail(dims.error);
    const count = Math.max(1, Math.min(Number(p.count) || 1, 100));
    let at = dims.rows;
    if (p.position != null && String(p.position) !== '') {
      const n = Number(p.position);
      if (!(n >= 1) || n > dims.rows + 1 || Math.floor(n) !== n) {
        return tableFail('行号越界: ' + p.position + '（表格共 ' + dims.rows + ' 行；position 取 1..' + (dims.rows + 1) + '，新行插在该行之前，缺省追加到表尾）');
      }
      at = n - 1;
    }
    try { r.table.getRows().insertByIndex(at, count); }
    catch (e) { return tableFail('插入行失败: ' + errStr(e)); }
    const after = tableDims(r.table);
    if (after.error || after.rows !== dims.rows + count) {
      return tableFail('插入行未生效（行数 ' + dims.rows + ' → ' + (after.rows == null ? '?' : after.rows) + '）');
    }
    return {
      success: true, table: r.name, tableIndex: r.index,
      insertedAt: at + 1, count: count, rows: after.rows, cols: after.cols,
    };
  },
  // [表格·改] 删除行。position = 1 开始的行号，count 连删几行。
  // 修订口径（真机实测 LO 24.2）：XTableRows.removeByIndex 走 API 路线**直接删除，
  // 不留删除修订**（RecordChanges 开着也一样，redlineDelta=0）——安全网是 doc_undo
  // 与文档检查点，不是修订面板。生效判定仍按"行数变化 OR 修订条数变化"双口径，
  // 以防将来引擎改成落修订；落成修订时 trackedAsRevision=true。
  table_delete_row(p) {
    const r = resolveWriterTable(p);
    if (r.error) return tableFail(r.error);
    const dims = tableDims(r.table);
    if (dims.error) return tableFail(dims.error);
    if (p.position == null || String(p.position) === '') return tableFail('缺少 position（要删的行号，1 开始）');
    const n = Number(p.position);
    if (!(n >= 1) || n > dims.rows || Math.floor(n) !== n) {
      return tableFail('行号越界: ' + p.position + '（表格共 ' + dims.rows + ' 行，行号 1 开始）');
    }
    const count = Math.max(1, Number(p.count) || 1);
    if (n - 1 + count > dims.rows) {
      return tableFail('要删的行数超出表格范围（从第 ' + n + ' 行起删 ' + count + ' 行，表格只有 ' + dims.rows + ' 行）');
    }
    if (count >= dims.rows) return tableFail('不能删掉表格的全部行——表格至少要留一行；要整张表删掉请改用其它方式');
    const rlBefore = countRedlines();
    try { r.table.getRows().removeByIndex(n - 1, count); }
    catch (e) { return tableFail('删除行失败: ' + errStr(e)); }
    const after = tableDims(r.table);
    const removed = after.error ? 0 : dims.rows - after.rows;
    const rlDelta = countRedlines() - rlBefore;
    if (removed !== count && rlDelta <= 0) {
      return tableFail('删除行未生效（行数仍为 ' + (after.rows == null ? '?' : after.rows) + '，也没有产生删除修订）');
    }
    return {
      success: true, table: r.name, tableIndex: r.index,
      deletedAt: n, count: count, removedRows: removed,
      rows: after.rows, cols: after.cols,
      recordChanges: recordChangesState(xModel), redlineDelta: rlDelta,
      trackedAsRevision: removed !== count && rlDelta > 0,
    };
  },
  // [表格·改] 插入列。position = 列字母（A/B/AA）或 1 开始的列号，新列插在该列之前；
  // 缺省追加到最右。
  table_add_col(p) {
    const r = resolveWriterTable(p);
    if (r.error) return tableFail(r.error);
    const dims = tableDims(r.table);
    if (dims.error) return tableFail(dims.error);
    const count = Math.max(1, Math.min(Number(p.count) || 1, 20));
    let at = dims.cols;
    if (p.position != null && String(p.position) !== '') {
      const c = parseColumnRef(p.position);
      if (c == null || c > dims.cols) {
        return tableFail('列定位非法或越界: ' + p.position + '（表格共 ' + dims.cols + ' 列；position 用列字母如 B 或 1 开始的列号，新列插在该列之前，缺省追加到最右）');
      }
      at = c;
    }
    try { r.table.getColumns().insertByIndex(at, count); }
    catch (e) { return tableFail('插入列失败: ' + errStr(e)); }
    const after = tableDims(r.table);
    if (after.error || after.cols !== dims.cols + count) {
      return tableFail('插入列未生效（列数 ' + dims.cols + ' → ' + (after.cols == null ? '?' : after.cols) + '）；合并过单元格的表格按列插入常被引擎拒绝');
    }
    return {
      success: true, table: r.name, tableIndex: r.index,
      insertedAt: colLetterOf(at), count: count, rows: after.rows, cols: after.cols,
    };
  },
  // [表格·改] 删除列。position = 列字母或 1 开始的列号，count 连删几列。
  // 与删除行同样的修订口径（API 路线直接删除，不留修订痕迹）。
  table_delete_col(p) {
    const r = resolveWriterTable(p);
    if (r.error) return tableFail(r.error);
    const dims = tableDims(r.table);
    if (dims.error) return tableFail(dims.error);
    if (p.position == null || String(p.position) === '') return tableFail('缺少 position（要删的列，列字母如 B 或 1 开始的列号）');
    const c = parseColumnRef(p.position);
    if (c == null || c >= dims.cols) {
      return tableFail('列定位非法或越界: ' + p.position + '（表格共 ' + dims.cols + ' 列，列字母 A 起 / 列号 1 起）');
    }
    const count = Math.max(1, Number(p.count) || 1);
    if (c + count > dims.cols) {
      return tableFail('要删的列数超出表格范围（从第 ' + colLetterOf(c) + ' 列起删 ' + count + ' 列，表格只有 ' + dims.cols + ' 列）');
    }
    if (count >= dims.cols) return tableFail('不能删掉表格的全部列——表格至少要留一列');
    const rlBefore = countRedlines();
    try { r.table.getColumns().removeByIndex(c, count); }
    catch (e) { return tableFail('删除列失败: ' + errStr(e)); }
    const after = tableDims(r.table);
    const removed = after.error ? 0 : dims.cols - after.cols;
    const rlDelta = countRedlines() - rlBefore;
    if (removed !== count && rlDelta <= 0) {
      return tableFail('删除列未生效（列数仍为 ' + (after.cols == null ? '?' : after.cols) + '，也没有产生删除修订）；合并过单元格的表格按列删除常被引擎拒绝');
    }
    return {
      success: true, table: r.name, tableIndex: r.index,
      deletedAt: colLetterOf(c), count: count, removedCols: removed,
      rows: after.rows, cols: after.cols,
      recordChanges: recordChangesState(xModel), redlineDelta: rlDelta,
      trackedAsRevision: removed !== count && rlDelta > 0,
    };
  },
  // [感知] 读取光标/选区处的字符+段落+表格格式——"先看清现状再动手"的眼睛。
  get_formatting(p) {
    if ((!p || p.paragraphIndex == null) && typeof isCalcDoc === 'function' && isCalcDoc()) {
      const selInfo = activeCalcSelection();
      const cell = selInfo.cell || selInfo.range;
      const cf = cell ? cellFormat(cell) : {};
      let strikeout = false;
      if (cell) {
        try { strikeout = !enumEq(cell.getPropertyValue('CharStrikeout'), css.awt.FontStrikeout.NONE); } catch (e) {}
      }
      const out = {
        success: true,
        docKind: 'calc',
        character: {
          fontWestern: cf.fontName || '',
          fontAsian: cf.fontNameAsian || cf.fontName || '',
          sizePt: cf.fontSize || 11,
          bold: !!cf.bold,
          italic: !!cf.italic,
          underline: !!cf.underline,
          strikeout: strikeout,
          color: cf.color || 'auto',
          highlight: cf.background || 'none',
        },
        paragraph: {
          styleName: 'Default',
          alignment: (cf.hAlign === 'center' || cf.hAlign === 'right') ? cf.hAlign : 'left',
          outlineLevel: 0,
          isNumbered: false,
        },
        calc: {
          sheetName: selInfo.sheetName,
          cellName: selInfo.cellName,
          rangeName: selInfo.rangeName,
          hAlign: cf.hAlign || 'standard',
          vAlign: cf.vAlign || 'standard',
          wrap: !!cf.wrap,
          background: cf.background || 'none',
          numberFormat: cf.numberFormat != null ? cf.numberFormat : 0,
        },
      };
      try {
        let psName = 'Default';
        if (selInfo.sheet) {
          try { psName = String(selInfo.sheet.getPropertyValue('PageStyle') || 'Default'); } catch (e) {}
        }
        const ps = xModel.getStyleFamilies().getByName('PageStyles').getByName(psName);
        const rdMm = function (prop) { try { return Math.round(ps.getPropertyValue(prop)) / 100; } catch (e) { return null; } };
        out.page = {
          pageStyle: psName,
          width: rdMm('Width'),
          height: rdMm('Height'),
          landscape: !!ps.getPropertyValue('IsLandscape'),
          margins: {
            top: rdMm('TopMargin'),
            bottom: rdMm('BottomMargin'),
            left: rdMm('LeftMargin'),
            right: rdMm('RightMargin'),
          },
        };
      } catch (e) {}
      return out;
    }
    if ((!p || p.paragraphIndex == null) && typeof isImpressDoc === 'function' && isImpressDoc()) {
      const ctx = activeImpressContext();
      const shape = ctx.selectedShape;
      const sf = (shape ? shapeCharFormat(shape) : null) || {};
      const detail = shape ? impressShapeDetail(shape) : null;
      if (detail) detail.shapeIndex = ctx.selectedShapeIndex;
      const w = ctx.slideWidthMm || 280;
      const h = ctx.slideHeightMm || 157.5;
      return {
        success: true,
        docKind: 'impress',
        character: {
          fontWestern: sf.fontName || '',
          fontAsian: sf.fontNameAsian || sf.fontName || '',
          sizePt: sf.fontSize || 18,
          bold: !!sf.bold,
          italic: !!sf.italic,
          underline: !!sf.underline,
          strikeout: !!sf.strikeout,
          color: sf.color || 'auto',
          highlight: 'none',
        },
        paragraph: {
          styleName: 'Standard',
          alignment: sf.alignment || 'left',
          outlineLevel: 0,
          isNumbered: false,
        },
        page: {
          pageStyle: 'Default',
          width: w,
          height: h,
          landscape: w >= h,
          margins: { top: 0, bottom: 0, left: 0, right: 0 },
        },
        impress: {
          currentSlideIndex: ctx.currentSlideIndex,
          slideCount: ctx.slideCount,
          slideWidthMm: w,
          slideHeightMm: h,
          selectedShapeIndex: ctx.selectedShapeIndex,
          selectedShape: detail,
        },
      };
    }
    let targetEl = null;
    if (p && p.paragraphIndex != null) {
      const idx = Number(p.paragraphIndex);
      targetEl = paraAt(idx);
      if (!targetEl) return { success: false, message: 'paragraph index out of range: ' + idx };
      try { selectVisibly(targetEl); } catch (e) {}
    }
    const vc = ctrl.getViewCursor();
    const src = targetEl || vc;
    const out = { success: true };
    if (p && p.paragraphIndex != null) out.paragraphIndex = Number(p.paragraphIndex);
    const ch = {};
    try { ch.fontWestern = src.getPropertyValue('CharFontName'); } catch (e) {}
    try { ch.fontAsian = src.getPropertyValue('CharFontNameAsian'); } catch (e) {}
    try { ch.sizePt = effectiveCharHeightPt(src, vc); } catch (e) {}
    try {
      const wa = Number(src.getPropertyValue('CharWeightAsian')) || 0;
      const ww = Number(src.getPropertyValue('CharWeight')) || 0;
      ch.bold = wa > 100 || ww > 100;
    } catch (e) {
      try { ch.bold = src.getPropertyValue('CharWeight') > 100; } catch (e2) {}
    }
    try {
      const paSlant = src.getPropertyValue('CharPostureAsian');
      const pwSlant = src.getPropertyValue('CharPosture');
      ch.italic = (paSlant != null && !enumEq(paSlant, css.awt.FontSlant.NONE))
        || (pwSlant != null && !enumEq(pwSlant, css.awt.FontSlant.NONE));
    } catch (e) {
      try { ch.italic = !enumEq(src.getPropertyValue('CharPosture'), css.awt.FontSlant.NONE); } catch (e2) {}
    }
    try { ch.underline = !enumEq(src.getPropertyValue('CharUnderline'), css.awt.FontUnderline.NONE); } catch (e) {}
    try { ch.strikeout = !enumEq(src.getPropertyValue('CharStrikeout'), css.awt.FontStrikeout.NONE); } catch (e) {}
    try { const c = src.getPropertyValue('CharColor'); ch.color = c === -1 ? 'auto' : '#' + ('000000' + (c >>> 0).toString(16)).slice(-6); } catch (e) {}
    try { const h = src.getPropertyValue('CharHighlight'); ch.highlight = h === -1 ? 'none' : '#' + ('000000' + (h >>> 0).toString(16)).slice(-6); } catch (e) {}
    out.character = ch;
    const pa = {};
    try { pa.styleName = src.getPropertyValue('ParaStyleName'); } catch (e) {}
    try {
      const a = src.getPropertyValue('ParaAdjust');
      const A = css.style.ParagraphAdjust;
      pa.alignment = enumEq(a, A.CENTER) ? 'center' : enumEq(a, A.RIGHT) ? 'right'
        : (enumEq(a, A.BLOCK) || enumEq(a, A.STRETCH)) ? 'justify' : 'left';
    } catch (e) {}
    try {
      const ls = src.getPropertyValue('ParaLineSpacing');
      if (ls) {
        const M = css.style.LineSpacingMode;
        if (enumEq(ls.Mode, M.PROP)) pa.lineSpacing = { mode: 'proportional', percent: ls.Height };
        else if (enumEq(ls.Mode, M.MINIMUM)) pa.lineSpacing = { mode: 'atLeast', valuePt: Math.round(ls.Height * 72 / 2540 * 10) / 10 };
        else if (enumEq(ls.Mode, M.FIX)) pa.lineSpacing = { mode: 'exactly', valuePt: Math.round(ls.Height * 72 / 2540 * 10) / 10 };
        else pa.lineSpacing = { mode: 'leading', valuePt: Math.round(ls.Height * 72 / 2540 * 10) / 10 };
      }
    } catch (e) {}
    try { pa.spaceBeforePt = Math.round(src.getPropertyValue('ParaTopMargin') * 72 / 2540 * 10) / 10; } catch (e) {}
    try { pa.spaceAfterPt = Math.round(src.getPropertyValue('ParaBottomMargin') * 72 / 2540 * 10) / 10; } catch (e) {}
    try {
      pa.firstLineIndentPt = Math.round(src.getPropertyValue('ParaFirstLineIndent') * 72 / 2540 * 10) / 10;
      const basePt = ch.sizePt || HOUSE.bodyPt || 12;
      if (basePt > 0 && isFinite(pa.firstLineIndentPt)) {
        pa.firstLineIndentChars = Math.round((pa.firstLineIndentPt / basePt) * 10) / 10;
      }
    } catch (e) {}
    try { pa.leftIndentPt = Math.round(src.getPropertyValue('ParaLeftMargin') * 72 / 2540 * 10) / 10; } catch (e) {}
    try { pa.rightIndentPt = Math.round(src.getPropertyValue('ParaRightMargin') * 72 / 2540 * 10) / 10; } catch (e) {}
    try { pa.outlineLevel = src.getPropertyValue('OutlineLevel') || 0; } catch (e) {}
    try { pa.isNumbered = !!src.getPropertyValue('NumberingIsNumber'); } catch (e) {}
    try { pa.numbering = paragraphNumberingOf(src); } catch (e) {}
    out.paragraph = pa;
    try {
      const table = currentTextTable(null);
      if (table) {
        const t = { name: table.getName() };
        try { t.rows = table.getRows().getCount(); } catch (e) {}
        try { t.cols = table.getColumns().getCount(); } catch (e) {}
        try { const cell = vc.getPropertyValue('Cell'); if (cell) t.cell = cell.getPropertyValue('CellName'); } catch (e) {}
        try { t.repeatHeader = !!table.getPropertyValue('RepeatHeadline'); } catch (e) {}
        try { const c1 = table.getCellByName('A1'); if (c1) { const bc = c1.getPropertyValue('BackColor'); t.headerFill = (bc === -1 || bc == null) ? 'none' : '#' + ('000000' + (bc >>> 0).toString(16)).slice(-6); } } catch (e) {}
        out.table = t;
      }
    } catch (e) {}
    try {
      const psName = String(vc.getPropertyValue('PageStyleName') || 'Standard');
      const ps = xModel.getStyleFamilies().getByName('PageStyles').getByName(psName);
      const rdMm = function (prop) { try { return Math.round(ps.getPropertyValue(prop)) / 100; } catch (e) { return null; } };
      out.page = {
        pageStyle: psName,
        width: rdMm('Width'),
        height: rdMm('Height'),
        landscape: !!ps.getPropertyValue('IsLandscape'),
        margins: {
          top: rdMm('TopMargin'),
          bottom: rdMm('BottomMargin'),
          left: rdMm('LeftMargin'),
          right: rdMm('RightMargin'),
        },
      };
    } catch (e) {}
    try { out.selectedText = (vc.getString() || '').slice(0, 80); } catch (e) {}
    return out;
  },
  // [格式] 全文应用标准格式（用户规范见 HOUSE 注释）：字体/字号/颜色/两端对齐/
  // 段距/行距/首行缩进；首段短文本视为主标题（16 磅粗居中）；标题段（OutlineLevel
  // 或 Heading 样式）整段加粗；表格套标准表格式；表格后首段段前 18 磅。
  // 正文段落不动既有加粗/斜体（当事人名称等手工强调不能被抹掉）。
  // 150 页实测 >30s：按 500 个顶层元素一批，批间 await 一个宏任务（自动保存的
  // export / 宿主的 cancel 有机会插进来），不再有 5000 元素硬顶；truncated 永远
  // 返回（只有被取消时才为 true）。
  async apply_house_style(p) {
    return applyHouseToDocument(p, { trueLevels: false });
  },
  // [样式画像] 换用项目画像：{profile} 校验 schemaVersion 后 merge 到 house-default 之上，
  // 重算 HOUSE；此后流式落字 / 建表 / 全文格式化都按它。{profile:null} 或 {reset:true}
  // 回到默认。只改 worker 状态，不碰文档——要落到文档走 apply_style_profile。
  set_style_profile(p) {
    let prof = p && p.profile;
    if (prof == null || (p && p.reset)) {
      ACTIVE_PROFILE = profileClone(HOUSE_DEFAULT_PROFILE);
      HOUSE = buildHouse(ACTIVE_PROFILE);
      return Object.assign({ success: true, reset: true }, styleProfileSummary());
    }
    if (typeof prof === 'string') { try { prof = JSON.parse(prof); } catch (e) { return tableFail('profile 不是合法 JSON: ' + (e && e.message)); } }
    if (!isPlainObj(prof)) return tableFail('profile must be a JSON object');
    if (prof.schemaVersion != null && Number(prof.schemaVersion) !== 1) {
      return tableFail('unsupported schemaVersion: ' + prof.schemaVersion + ' (expected 1)');
    }
    const merged = profileMergeInto(profileClone(HOUSE_DEFAULT_PROFILE) || {}, prof);
    ACTIVE_PROFILE = merged;
    HOUSE = buildHouse(merged);
    return Object.assign({ success: true, reset: false }, styleProfileSummary());
  },
  // [样式画像] 把当前画像落到文档。scope: document（样式定义 + 全文最小直接格式）/
  // selection（样式定义 + 选区内段落）/ styles-only（只改样式定义）。分批 500 +
  // progress + 协作式取消，truncated 只在被取消时为 true。
  async apply_style_profile(p) {
    if (!isWriterDoc()) return tableFail(NOT_TEXT_DOC_MSG);
    const scope = String((p && p.scope) || 'document').toLowerCase();
    if (scope !== 'document' && scope !== 'selection' && scope !== 'styles-only') {
      return tableFail("scope must be 'document' | 'selection' | 'styles-only'");
    }
    let styles = [];
    lockModel();
    try { styles = applyProfileToStyles(); } finally { unlockModel(); }
    if (scope === 'styles-only') {
      return Object.assign({ success: true, scope: scope, styles: styles, paragraphs: 0, tables: 0, truncated: false }, styleProfileSummary());
    }
    if (scope === 'selection') {
      const vc = ctrl.getViewCursor();
      let paras = 0;
      lockModel();
      try {
        const cur = vc.getText().createTextCursorByRange(vc);
        const en = cur.createEnumeration();
        while (en.hasMoreElements()) {
          const el = en.nextElement();
          if (!(el.supportsService && el.supportsService('com.sun.star.text.Paragraph'))) continue;
          const k = paraKindOf(el, false, true);
          applyHousePara(el, k.kind, { level: k.level, isNumbered: !!readParagraphLabel(el) });
          applyHouseCharDeep(el, charOptsFor(k));
          paras++;
        }
      } finally { unlockModel(); }
      return Object.assign({ success: true, scope: scope, styles: styles, paragraphs: paras, tables: 0, truncated: false }, verifySnapshot());
    }
    const r = await applyHouseToDocument(p, { trueLevels: true });
    r.scope = scope;
    r.styles = styles;
    return r;
  },
  // [流式] markdown 剥离 + 标准格式落字（doc_start_stream 管线的落字端）。
  // 攒到完整行才消费；尾部残行等 stream_flush。HOUSE 是 Writer 排版语义
  // （首行缩进 2 字符/段后 18 磅），在幻灯片/表格上无意义——遇到非 Writer 文档
  // 直接报错，让模型改走 slide_*/sheet_*，不悄悄把 markdown 正文糊进错误的文档模型。
  stream_insert(p) {
    if (!isWriterDoc()) return tableFail('doc_start_stream 仅支持 Word 文档：当前文档不是 Writer 文档。电子表格请用 sheet_* 原语，演示文稿请用 slide_* 原语逐处编辑。');
    if (p.complete) {
      // 回答「插入当前文档」在一次 worker 命令里完成，不能与 Agent 的半张表串流。
      if (STREAM.active) return tableFail('文档正在流式写入，请等待写入完成后再插入回答');
      if (!String(p.text || '').trim()) return { success: true, idle: true };
      try {
        // 完整回复是一个独立段落块。先隔开已有文字，不能把其所在段落一起套回复格式。
        const vc = ctrl.getViewCursor();
        vc.collapseToEnd();
        const text = vc.getText();
        const before = text.createTextCursorByRange(vc.getStart());
        before.gotoStartOfParagraph(true);
        const after = text.createTextCursorByRange(vc.getStart());
        after.gotoEndOfParagraph(true);
        const hasBefore = (before.getString() || '').length > 0;
        const hasAfter = (after.getString() || '').length > 0;
        if (hasBefore) {
          text.insertControlCharacter(vc, css.text.ControlCharacter.PARAGRAPH_BREAK, false);
          vc.collapseToEnd();
        }
        if (hasAfter) {
          text.insertControlCharacter(vc, css.text.ControlCharacter.PARAGRAPH_BREAK, false);
          vc.collapseToEnd();
          const insertion = text.createTextCursorByRange(vc.getStart());
          insertion.gotoPreviousParagraph(false);
          insertion.gotoStartOfParagraph(false);
          vc.gotoRange(insertion, false);
        }
        EXEC.stream_insert({ text: p.text });
        return EXEC.stream_flush({});
      } finally { streamReset(false); }
    }
    streamEnsureActive();
    STREAM.buf += String(p.text || '');
    const nl = STREAM.buf.lastIndexOf('\n');
    if (nl === -1) return { success: true, buffered: STREAM.buf.length };
    const lines = STREAM.buf.slice(0, nl).split('\n');
    STREAM.buf = STREAM.buf.slice(nl + 1);
    for (let i = 0; i < lines.length; i++) streamWriteLine(lines[i]);
    return { success: true, lines: lines.length, buffered: STREAM.buf.length };
  },
  // [流式] 收尾：写掉尾行/尾表并复位。{discard:true} = 只复位不落字（换文档前硬清）。
  stream_flush(p) {
    if (p && p.discard) { streamReset(true); return { success: true, discarded: true }; }
    if (!STREAM.active) return { success: true, idle: true };
    try {
      const tail = STREAM.buf;
      STREAM.buf = '';
      if (tail.trim() || STREAM.table) streamWriteLine(tail);
      if (STREAM.table) streamTableFlush();
      return Object.assign({ success: true }, verifySnapshot());
    } finally { streamReset(false); }
  },
  // [插入] 在指定标题段落下方插入内容（后端 doc_insert_under_heading 一直派发此
  // action，此前 worker 未实现、白名单未收录，静默失败——本次补齐）。内容走
  // 行内 markdown 剥离（保留粗体/斜体语义），字体字号沿用插入点现场格式。
  insert_under_heading(p) {
    const headingText = String(p.headingText || '').trim();
    if (!headingText) return { success: false, message: 'insert_under_heading requires {headingText}' };
    let target = null;
    eachParagraph(function (el) {
      const t = (el.getString() || '').trim();
      const combined = paragraphCombinedText(el).trim();
      if ((t && (t === headingText || t.indexOf(headingText) !== -1))
        || (combined && (combined === headingText || combined.indexOf(headingText) !== -1))) {
        target = el;
        return true;
      }
      return false;
    });
    if (!target) return { success: false, message: '未找到标题: ' + headingText };
    if (!selectVisibly(target)) return { success: false, message: '无法定位标题段落' };
    const vc = ctrl.getViewCursor();
    vc.collapseToEnd();
    const xText = vc.getText();
    xText.insertControlCharacter(vc, css.text.ControlCharacter.PARAGRAPH_BREAK, false);
    // 新段落不继承标题的大纲级别/样式
    try { vc.setPropertyValue('ParaStyleName', 'Standard'); } catch (e) {}
    try { vc.setPropertyValue('OutlineLevel', 0); } catch (e) {}
    insertInlineStyled(vc, String(p.content || ''));
    return Object.assign({ success: true, heading: headingText }, verifySnapshot());
  },
  // [撤销] the human safety net — back out the last step(s) when a verify shows
  // the edit landed wrong. Steps clamp at 20.
  undo(p) {
    const um = xModel.getUndoManager();
    const want = Math.max(1, Math.min(Number(p && p.steps) || 1, 20));
    let done = 0;
    for (; done < want; done++) {
      try { undoStep(um, 'undo', function () { um.undo(); }); } catch (e) { break; } // empty stack ends the loop
    }
    invalidateParaIndex();
    return Object.assign({ success: done > 0, undone: done }, done > 0 ? verifySnapshot() : { message: 'nothing to undo' });
  },
  redo(p) {
    const um = xModel.getUndoManager();
    const want = Math.max(1, Math.min(Number(p && p.steps) || 1, 20));
    let done = 0;
    for (; done < want; done++) {
      try { undoStep(um, 'redo', function () { um.redo(); }); } catch (e) { break; }
    }
    invalidateParaIndex();
    return Object.assign({ success: done > 0, redone: done }, done > 0 ? verifySnapshot() : { message: 'nothing to redo' });
  },
  // ---- #104 文档变量域原语（VariablePanel via the getEditor adapter) ------------
  // list every variable field in the document: {fields: [{id, scope, varName, text}]}
  var_list() {
    const bms = xModel.getBookmarks();
    const names = (bms.getElementNames && bms.getElementNames()) || [];
    const fields = [];
    for (let i = 0; i < names.length; i++) {
      const meta = parseVarFieldName(names[i]);
      if (!meta) continue;
      let text = '';
      try { text = bms.getByName(names[i]).getAnchor().getString(); } catch (e) {}
      fields.push({ id: names[i], scope: meta.scope, varName: meta.varName, text: text });
    }
    return { success: true, count: fields.length, fields: fields };
  },
  // insert {text} at the view cursor, marked as a field of (scope, name).
  var_insert(p) {
    const name = String(p.name || '').trim();
    if (!name) return { success: false, message: 'var_insert requires {name}' };
    const scope = String(p.scope || 'D');
    // a paragraph break inside the span would split the bookmark, so field
    // values are inline-only: newlines flatten to spaces
    const value = String(p.text == null ? '' : p.text).replace(/[\r\n]+/g, ' ');
    const vc = ctrl.getViewCursor();
    vc.collapseToEnd();
    const xText = vc.getText(); // the story the cursor is in (body / table cell / frame)
    const cur = xText.createTextCursorByRange(vc.getEnd());
    xText.insertString(cur, value, true); // bAbsorb: cur now spans the inserted value
    const id = newVarFieldName(scope, name);
    const bm = xModel.createInstance('com.sun.star.text.Bookmark');
    bm.setName(id);
    xText.insertTextContent(cur, bm, true);
    try { vc.gotoRange(cur.getEnd(), false); } catch (e) {}
    return Object.assign({ success: true, id: id, scope: scope, varName: name, text: value }, verifySnapshot());
  },
  // replace the text span of field {id} with {text}, keeping the marker alive.
  var_update(p) {
    const id = String(p.id || '');
    const bms = xModel.getBookmarks();
    if (!id || !bms.hasByName(id)) return { success: false, message: 'variable field not found: ' + id };
    if (!parseVarFieldName(id)) return { success: false, message: 'not a variable field: ' + id };
    const value = String(p.text == null ? '' : p.text).replace(/[\r\n]+/g, ' ');
    const bm = bms.getByName(id);
    const anchor = bm.getAnchor();
    const xText = anchor.getText();
    const cur = xText.createTextCursorByRange(anchor);
    xText.removeTextContent(bm); // setString over the span would swallow the marker; re-add below
    cur.setString(value);
    const bm2 = xModel.createInstance('com.sun.star.text.Bookmark');
    bm2.setName(id);
    xText.insertTextContent(cur, bm2, true);
    return { success: true, id: id, text: value, paragraphAfterEdit: (paragraphTextOf(cur) || '').slice(0, 200) };
  },
  // ---- #79 债务清偿：WPS 实例绑定能力的 LibreOffice 等价原语 ----------------
  // 选区↔文件超链接关联（拖拽关联）、网核证据标记（书签+超链接）、图片插入。
  // read the hyperlink URL on the current selection (empty string if none) —
  // the host uses it to REUSE an existing linkKey instead of stacking a new one.
  get_selection_hyperlink() {
    const sel = ctrl.getSelection();
    let range = null;
    try {
      if (sel && typeof sel.getByIndex === 'function' && sel.getCount() > 0) range = sel.getByIndex(0);
    } catch (e) {}
    if (!range) return { success: true, url: '', hasSelection: false };
    let url = '';
    try {
      const xText = range.getText();
      const cur = xText.createTextCursorByRange(range);
      const v = cur.getPropertyValue('HyperLinkURL');
      if (typeof v === 'string') url = v;
    } catch (e) {} // mixed/none over the span → treat as no link
    return { success: true, url: url, hasSelection: (range.getString() || '').length > 0, text: range.getString() };
  },
  // set a hyperlink on the current (visible) selection — the WPS-era
  // setHyperlinkAtRange, minus integer offsets: the selection IS the range.
  set_selection_hyperlink(p) {
    const url = String(p.url || '');
    if (!url) return { success: false, message: 'set_selection_hyperlink requires {url}' };
    // 与 set_hyperlink_at_anchor 同款 scheme 校验：http/https 与内部协议 checkba://（EvidenceLink
    // 包装形态 https://checkba-internal.local/open?u=checkba://... 走 https 分支）。JAR 插件经
    // PluginHostImpl.DOC_ACTIONS 能直接调到这里，file:/javascript: 不能进导出的 docx。
    if (!/^(https?:\/\/|checkba:\/\/)/i.test(url)) {
      const msg = 'url 仅支持 http/https/checkba: ' + url;
      return { success: false, error: msg, message: msg };
    }
    const sel = ctrl.getSelection();
    let range = null;
    try {
      if (sel && typeof sel.getByIndex === 'function' && sel.getCount() > 0) range = sel.getByIndex(0);
    } catch (e) {}
    const text = range ? (range.getString() || '') : '';
    if (!range || !text.length) return { success: false, message: 'no selection to hyperlink' };
    const xText = range.getText();
    const cur = xText.createTextCursorByRange(range);
    // 建链是给原文挂关联，不是改稿：修订开着时也不记成「属性修订」（教程反馈 75）。
    withRecordChangesOff(function () { cur.setPropertyValue('HyperLinkURL', url); });
    // 建完链把光标收到链接末尾（教程反馈 82）：选区留着的话，接着打字会把刚建链的文字整段覆盖掉。
    try { ctrl.getViewCursor().gotoRange(cur.getEnd(), false); } catch (e) {}
    return { success: true, text: text, url: url };
  },
  // [Word 二期] AI 工具面的超链接原语——与 set_selection_hyperlink（host-initiated，
  // 靠"当前选区"）不同，这里直接吃 anchor 参数，一次 worker 往返完成"找到锚点→
  // 选中→设置"，走的是 replace_at_position（doc_replace_at_anchor 的下发目标）
  // 同一先例：AI 工具面每次调用都是独立请求，两次请求之间"当前选区"不可靠，
  // 必须靠锚点自己定位，不能依赖调用前谁选中了什么。
  set_hyperlink_at_anchor(p) {
    if (!isWriterDoc()) return tableFail(NOT_TEXT_DOC_MSG);
    const url = String((p && p.url) || '');
    if (!url) return tableFail('set_hyperlink_at_anchor requires {url}');
    if (!/^https?:\/\//i.test(url)) return tableFail('url 仅支持 http/https: ' + url);
    const anchorId = p && p.anchor ? String(p.anchor) : '';
    if (!anchorId) return tableFail('set_hyperlink_at_anchor requires {anchor}');
    const range = anchorRange(anchorId);
    if (!range) return tableFail('anchor not found: ' + anchorId);
    if (!selectVisibly(range)) return tableFail('could not select anchor: ' + anchorId);
    const text = range.getString() || '';
    try {
      const xText = range.getText();
      const cur = xText.createTextCursorByRange(range);
      cur.setPropertyValue('HyperLinkURL', url);
    } catch (e) { return tableFail('设置超链接失败: ' + errStr(e)); }
    return { success: true, anchor: anchorId, text: text, url: url };
  },
  // insert {text} at the view cursor wrapped in a named bookmark, optionally
  // hyperlinked — the WPS-era insertEvidenceLink/insertTextWithBookmark (网核
  // 证据标记). Same insert shape as var_insert (bookmark spans the inserted run).
  insert_link_with_bookmark(p) {
    const text = String(p.text || '');
    if (!text) return { success: false, message: 'insert_link_with_bookmark requires {text}' };
    const requested = String(p.bookmarkName || 'MARK_' + Date.now()).replace(/[^A-Za-z0-9_]/g, '_');
    const url = String(p.url || '');
    // scheme 校验（P1 复核 F3）：插件宿主把这条原语开放给签名插件，裸透传会让
    // file:/// javascript: smb:// 之类写进用户文档。放行 http(s) 与 checkba://（正则与
    // set_selection_hyperlink 同款，#562）
    //（证据链接的包装形态 https://checkba-internal.local/... 本身就是 https）。
    if (url && !/^(https?:\/\/|checkba:\/\/)/i.test(url)) {
      return { success: false, error: 'url 仅支持 http/https/checkba: ' + url, message: 'url 仅支持 http/https/checkba: ' + url };
    }
    const vc = ctrl.getViewCursor();
    vc.collapseToEnd();
    const xText = vc.getText();
    const cur = xText.createTextCursorByRange(vc.getEnd());
    xText.insertString(cur, text, true); // bAbsorb: cur spans the inserted text
    if (url) cur.setPropertyValue('HyperLinkURL', url);
    const bms = xModel.getBookmarks();
    let name = requested, n = 0;
    while (bms.hasByName(name)) name = requested + '_' + (++n);
    const bm = xModel.createInstance('com.sun.star.text.Bookmark');
    bm.setName(name);
    xText.insertTextContent(cur, bm, true);
    try { vc.gotoRange(cur.getEnd(), false); } catch (e) {}
    return Object.assign({ success: true, bookmarkName: name, text: text, url: url }, verifySnapshot());
  },
  // ---- EvidenceLink 锚点原语（dev-board#103）：书签名 = linkKey ----------------
  // 尽调报告里「每条事实必有底稿」：底稿与正文的关联落在命名书签上，书签随
  // 文字走、经 docx 往返存活。与 insert_link_with_bookmark 不同，这里给的是
  // **当前选区**套书签，且重名精确拒绝（linkKey 必须一一对应，不许加 _n 后缀）。
  // 失败返回同时写 error 与 message（宿主只回传 result.error 的已知地雷）。
  bookmark_selection(p) {
    if (!isWriterDoc()) return bmFail(NOT_TEXT_DOC_MSG);
    const name = String((p && p.name) || '');
    if (!/^[A-Za-z0-9_]{1,64}$/.test(name)) return bmFail('bookmark name must match [A-Za-z0-9_]{1,64}: ' + name);
    const range = selectionRange();
    // 形状/图片选区不是 XTextRange（没有 getString），不能落到外层 dispatcher 只带 message
    if (!range || typeof range.getString !== 'function') return bmFail('no text selection to bookmark');
    const text = range.getString() || '';
    if (!text.length) return bmFail('no selection to bookmark');
    const bms = xModel.getBookmarks();
    if (bms.hasByName(name)) return bmFail('bookmark exists: ' + name);
    try {
      const bm = xModel.createInstance('com.sun.star.text.Bookmark');
      bm.setName(name);
      range.getText().insertTextContent(range, bm, true); // bAbsorb: 书签覆盖整个选区
    } catch (e) { return bmFail('bookmark_selection failed: ' + errStr(e)); }
    return { success: true, name: name, text: text };
  },
  // 书签所在位置的上下文：文字 + 标题链（OutlineLevel>0 的段落，与 get_outline
  // 同判据）+ 段落索引（0 基）。不存在 → exists:false（不是失败）。表格单元格内
  // 的书签跨 story 比较会抛，sectionPath 为空、paragraphIndex -1（P0 接受）。
  get_bookmark_context(p) {
    const name = String((p && p.name) || '');
    const range = anchorRange(name);
    if (!range) return { success: true, exists: false, text: '', sectionPath: '', sectionTitle: '', paragraphIndex: -1 };
    const h = headingChainOf(range);
    return {
      success: true, exists: true, text: range.getString() || '',
      sectionPath: h.chain.map(function (c) { return c.text; }).join('/'),
      sectionTitle: h.chain.length ? h.chain[h.chain.length - 1].text : '',
      paragraphIndex: h.paragraphIndex,
    };
  },
  // 批量核对：单次最多 200 个（宿主分批、批间让路 autosave）。真机实测（lowa-e2e
  // 组 27）：书签覆盖的文字被整段删除后 LO 连书签一起删掉，exists:false；宿主以
  // 「!exists || text===''」判 orphan（text 为空是防御口径，正常路径不会出现）。
  check_link_anchors(p) {
    const names = Array.isArray(p && p.names) ? p.names.slice(0, 200) : [];
    let bms = null;
    try { bms = xModel.getBookmarks(); } catch (e) { return bmFail('check_link_anchors failed: ' + errStr(e)); }
    const items = [];
    for (let i = 0; i < names.length; i++) {
      const n = String(names[i]);
      let exists = false, text = '';
      try { if (bms.hasByName(n)) { exists = true; text = bms.getByName(n).getAnchor().getString() || ''; } } catch (e) {}
      items.push({ name: n, exists: exists, text: text });
    }
    const total = Array.isArray(p && p.names) ? p.names.length : 0;
    return { success: true, items: items, truncated: total > 200 };
  },
  // 旧式关联（超链接 filelink?k=<key>）收编为同名书签；已有同名书签的跳过。
  // 同一 run 被格式变化拆成多个 portion 时只有第一个被套上（后面 hasByName 命中
  // skipped）——书签覆盖不全但锚点有效。
  adopt_legacy_links() {
    if (!isWriterDoc()) return bmFail(NOT_TEXT_DOC_MSG);
    const adopted = []; let skipped = 0, skippedInvalid = 0;
    const invalidSeen = {};
    // 生产链接形态：https://checkba-internal.local/open?u= + encodeURIComponent(
    // 'checkba://filelink?k=<key>&projectId=<pid>')，即 ...%3Fk%3Dlk_x%26projectId%3D42。
    // 先把整条 URL 解码（最多两层）再匹配，key 取到 & / # 为止；key 含
    // [A-Za-z0-9_] 以外字符（后端兜底 lk_<UUID> 带 -）不能静默改写成别的名字
    // ——那会永远对不上 link_key 且二次运行被 hasByName 误判 skipped——计入
    // skippedInvalid 跳过。
    function legacyKeyOf(url) {
      let s = String(url || '');
      for (let i = 0; i < 2 && /%[0-9A-Fa-f]{2}/.test(s); i++) {
        try { s = decodeURIComponent(s); } catch (e) { break; }
      }
      const m = /filelink\?k=([^&#\s]+)/.exec(s);
      if (!m) return null;
      return { key: m[1], valid: /^[A-Za-z0-9_]{1,64}$/.test(m[1]) };
    }
    try {
      const bms = xModel.getBookmarks();
      const xText = xModel.getText();
      // 先收集再插书签：枚举过程中改段落内容会让 portion 枚举失效。
      // TextPortion 本身不能直接喂 insertTextContent（真机抛 IllegalArgumentException），
      // 要用 createTextCursorByRange 在正文上造一个覆盖该 portion 的区间游标。
      const targets = [];
      const en = xText.createEnumeration();
      while (en.hasMoreElements()) {
        const para = en.nextElement();
        if (!para.supportsService || !para.supportsService('com.sun.star.text.Paragraph')) continue;
        const pen = para.createEnumeration();
        while (pen.hasMoreElements()) {
          const portion = pen.nextElement();
          let url = '';
          try { url = String(portion.getPropertyValue('HyperLinkURL') || ''); } catch (e) { continue; }
          const k = legacyKeyOf(url);
          if (!k) continue;
          // 同一 run 常被书签/格式边界拆成多个 portion：非法 key 按去重后的 key 计数
          if (!k.valid) { if (!invalidSeen[k.key]) { invalidSeen[k.key] = true; skippedInvalid++; } continue; }
          targets.push({ key: k.key, start: portion.getStart(), end: portion.getEnd() });
        }
      }
      // 逐目标隔离：一个坏 run 不能把已成功的 adopted 整体报成失败
      for (let i = 0; i < targets.length; i++) {
        const t = targets[i];
        try {
          if (bms.hasByName(t.key)) { skipped++; continue; }
          const cur = xText.createTextCursorByRange(t.start);
          cur.gotoRange(t.end, true);
          if (!(cur.getString() || '').length) { skipped++; continue; }
          const bm = xModel.createInstance('com.sun.star.text.Bookmark');
          bm.setName(t.key);
          xText.insertTextContent(cur, bm, true);
          adopted.push(t.key);
        } catch (e) { skipped++; }
      }
    } catch (e) { return bmFail('adopt_legacy_links failed: ' + errStr(e)); }
    return { success: true, adopted: adopted, skipped: skipped, skippedInvalid: skippedInvalid };
  },
  // 跳到书签：anchorRange + selectVisibly（不借 set_selection，它只认 __ai_anchor_*）。
  goto_bookmark(p) {
    const name = String((p && p.name) || '');
    const range = anchorRange(name);
    if (!range) return bmFail('bookmark not found: ' + name);
    if (!selectVisibly(range)) return bmFail('could not select bookmark: ' + name);
    return { success: true, name: name };
  },
  // Read-only activation lookup: never select the target or add bookmarks.
  get_hyperlink_at_cursor() {
    if (!isWriterDoc()) return { success: true, url: '' };
    const vc = ctrl.getViewCursor();
    const hasSelection = !!(vc.getString() || '').length;
    let url = '', field = null;
    function readAt(range) {
      try { const v = range.getPropertyValue('HyperLinkURL'); if (typeof v === 'string' && v) url = v; } catch (e) {}
      try { field = range.getPropertyValue('TextField') || field; } catch (e) {}
    }
    readAt(vc);
    if (!url && !field) {
      try {
        const cur = vc.getText().createTextCursorByRange(vc.getStart());
        if (cur.goRight(1, true)) readAt(cur);
      } catch (e) {}
    }
    // Writer selects a whole REF field on a positioning click. Permit exactly
    // that field anchor, while rejecting ordinary/multi-run selected text.
    if (hasSelection) {
      try {
        if (!field) return { success: true, url: '' };
        const anchor = field.getAnchor(), text = vc.getText();
        if (text.compareRegionStarts(vc, anchor) !== 0 || text.compareRegionEnds(vc, anchor) !== 0)
          return { success: true, url: '' };
      } catch (e) { return { success: true, url: '' }; }
    }
    let name = '', source = 2;
    if (url.charAt(0) === '#') {
      try { name = decodeURIComponent(url.slice(1)); } catch (e) { name = url.slice(1); }
    } else if (!url && field) {
      try {
        if (field.supportsService('com.sun.star.text.textfield.GetReference')) {
          name = String(field.getPropertyValue('SourceName') || '');
          source = Number(field.getPropertyValue('ReferenceFieldSource'));
          if (name) url = '#' + encodeURIComponent(name);
        }
      } catch (e) {}
    }
    let target = null;
    if (name) {
      let range = null;
      try {
        if (source === 2) range = anchorRange(name);
        else if (source === 0) {
          const refs = xModel.getReferenceMarks();
          if (refs.hasByName(name)) range = refs.getByName(name).getAnchor();
        }
      } catch (e) {}
      let text = '';
      if (range) {
        try {
          text = shownString(range);
          // Point bookmarks (headings are common) have no selected text.
          if (!text) {
            const cur = range.getText().createTextCursorByRange(range.getStart());
            cur.gotoStartOfParagraph(false); cur.gotoEndOfParagraph(true);
            text = shownString(cur);
          }
        } catch (e) {}
      }
      target = { name: name, exists: !!range, text: text.slice(0, 3000), truncated: text.length > 3000 };
    }
    return { success: true, url: url, target: target };
  },
  // insert an image (data URL / raw base64) at the view cursor — the WPS-era
  // insertImage. Bytes go JS→UNO through SequenceInputStream (same signed-Array
  // marshalling as load_document), GraphicProvider decodes, TextGraphicObject
  // anchors AS_CHARACTER at the cursor. Oversized images are scaled to page width.
  insert_image(p) {
    const dataUrl = String(p.dataUrl || p.base64 || '');
    const m = dataUrl.match(/^data:[^,]*;base64,(.*)$/s);
    const b64 = m ? m[1] : dataUrl;
    if (!b64) return { success: false, message: 'insert_image requires {dataUrl|base64}' };
    let bin;
    try { bin = atob(b64.replace(/\s+/g, '')); } catch (e) { return { success: false, message: 'invalid base64: ' + errStr(e) }; }
    if (!bin.length) return { success: false, message: 'empty image data' };
    const u8 = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) u8[i] = bin.charCodeAt(i);
    // signed plain Array — the ONLY shape zeta.js marshals into sequence<byte>
    const bytes = Array.from(new Int8Array(u8.buffer, u8.byteOffset, u8.byteLength));
    const stream = css.io.SequenceInputStream.createStreamFromSequence(context, bytes);
    const gp = css.graphic.GraphicProvider.create(context);
    const graphic = gp.queryGraphic([mkProp('InputStream', stream)]);
    if (!graphic) return { success: false, message: 'GraphicProvider could not decode the image' };
    let w = 0, h = 0;
    try { const sz = graphic.getPropertyValue('Size100thMM'); w = sz.Width || 0; h = sz.Height || 0; } catch (e) {}
    if (!w || !h) {
      try { const px = graphic.getPropertyValue('SizePixel'); w = Math.round((px.Width || 0) * 2540 / 96); h = Math.round((px.Height || 0) * 2540 / 96); } catch (e) {}
    }
    if (typeof isImpressDoc === 'function' && isImpressDoc()) {
      const ctx = activeImpressContext();
      const wantSlide = p && (p.slideNumber != null ? Number(p.slideNumber) : (p.slideIndex != null ? Number(p.slideIndex) + 1 : ctx.slideNumber));
      const r0 = resolvePage({ slideNumber: wantSlide });
      if (r0.error) return { success: false, message: r0.error };
      const MAX_W = 18000;
      if (w > 0 && h > 0) {
        if (w > MAX_W) { h = Math.round(h * MAX_W / w); w = MAX_W; }
      } else {
        w = 12000; h = 9000;
      }
      const xMm = p && p.x != null ? Number(p.x) : Math.max(10, Math.round(((ctx.slideWidthMm || 280) - w / 100) / 2));
      const yMm = p && p.y != null ? Number(p.y) : Math.max(10, Math.round(((ctx.slideHeightMm || 157.5) - h / 100) / 2));
      const shape = xModel.createInstance('com.sun.star.drawing.GraphicObjectShape');
      shape.setSize(new css.awt.Size({ Width: w, Height: h }));
      shape.setPosition(new css.awt.Point({ X: Math.round(xMm * 100), Y: Math.round(yMm * 100) }));
      r0.page.add(shape);
      try { shape.setPropertyValue('Graphic', graphic); } catch (e) {}
      try { ensureShapeNames(r0.page); } catch (e) {}
      let shapeName = '';
      try { shapeName = String(shape.getName() || ''); } catch (e) {}
      try { ctrl.select(shape); } catch (e) {}
      return { success: true, bytes: u8.length, width: w, height: h, slideNumber: r0.index + 1, slideIndex: r0.index, shapeName: shapeName, shapeIndex: r0.page.getCount() - 1 };
    }
    if (typeof isCalcDoc === 'function' && isCalcDoc() && typeof activeCalcSelection === 'function') {
      const selInfo = activeCalcSelection();
      const sheet = selInfo.sheet;
      if (!sheet) return { success: false, message: '无法获取当前工作表' };
      const dp = sheet.getDrawPage();
      const MAX_W = 12000;
      if (w > 0 && h > 0) {
        if (w > MAX_W) { h = Math.round(h * MAX_W / w); w = MAX_W; }
      } else {
        w = 8000; h = 6000;
      }
      let posX = 1000, posY = 1000;
      if (selInfo.cell) {
        try {
          const pt = selInfo.cell.getPropertyValue('Position');
          if (pt) { posX = Number(pt.X) || 0; posY = Number(pt.Y) || 0; }
        } catch (e) {}
      }
      const shape = xModel.createInstance('com.sun.star.drawing.GraphicObjectShape');
      shape.setSize(new css.awt.Size({ Width: w, Height: h }));
      shape.setPosition(new css.awt.Point({ X: posX, Y: posY }));
      dp.add(shape);
      try { shape.setPropertyValue('Graphic', graphic); } catch (e) {}
      // Anchor to the cell (xlsx oneCell anchor) so the picture moves with its row/column.
      try { if (selInfo.cell) shape.setPropertyValue('Anchor', selInfo.cell); } catch (e) {}
      return { success: true, bytes: u8.length, width: w, height: h, sheet: selInfo.sheetName, cell: selInfo.address };
    }
    const img = xModel.createInstance('com.sun.star.text.TextGraphicObject');
    img.setPropertyValue('Graphic', graphic);
    img.setPropertyValue('AnchorType', css.text.TextContentAnchorType.AS_CHARACTER);
    // natural size (1/100 mm), fall back to pixels @96dpi; cap to ~15cm text width
    if (w > 0 && h > 0) {
      const MAX_W = 15000;
      if (w > MAX_W) { h = Math.round(h * MAX_W / w); w = MAX_W; }
      img.setPropertyValue('Width', w);
      img.setPropertyValue('Height', h);
    }
    const vc = ctrl.getViewCursor();
    vc.collapseToEnd();
    vc.getText().insertTextContent(vc, img, false);
    try { vc.collapseToEnd(); } catch (e) {}
    return { success: true, bytes: u8.length, width: w, height: h };
  },
  // [批注] add a Word comment (annotation) on the text at an anchorId — the
  // channel for explanatory notes: 解释/说明类文字不进正文，挂批注。Engine-
  // native path (same precedent as the PR#164 delete keys): select the anchor
  // range, then dispatch .uno:InsertAnnotation with Text/Author args. The
  // API alternative (createInstance Annotation + insertTextContent bAbsorb)
  // was probe-tested on this build: it throws a spurious RuntimeException from
  // the post-attach view code AND exports only a point commentReference; the
  // dispatch is clean and exports a true RANGE comment (commentRangeStart/End
  // spanning the target text), which is what Word shows attached to the run.
  // Date is stamped by the engine; author comes from the dispatch arg.
  add_comment(p) {
    const anchorId = String(p.anchor || '');
    const comment = String(p.comment || '');
    if (!anchorId) return { success: false, message: 'add_comment requires {anchor} (anchorId from find_text_locations)' };
    if (!comment) return { success: false, message: 'add_comment requires {comment}' };
    const range = anchorRange(anchorId);
    if (!range) return { success: false, message: 'anchor not found: ' + anchorId };
    const targetText = String(range.getString() || '');
    if (!targetText) return tableFail('批注目标文本已为空，请重新定位后重试');
    const annotations = function () {
      const fields = [], en = xModel.getTextFields().createEnumeration();
      while (en.hasMoreElements()) {
        const f = en.nextElement();
        if (f.supportsService && f.supportsService('com.sun.star.text.textfield.Annotation')) fields.push(f);
      }
      return fields;
    };
    const before = new Set(annotations().map(commentIdOf));
    const view = ctrl.getViewSettings();
    const showAnnotations = !!view.getPropertyValue('ShowAnnotations');
    // dev-board#1105: a focused native annotation shell can consume the next
    // InsertAnnotation and discard its text/selection. Set the actual view
    // property: dispatching the toggle through that same shell is unreliable.
    try {
      withViewOnlyChange(function () { view.setPropertyValue('ShowAnnotations', false); });
      if (!selectVisibly(range)) return { success: false, message: 'could not select anchor: ' + anchorId };
      withRecordChangesOff(function () {
        css.frame.DispatchHelper.create(context).executeDispatch(
          ctrl.getFrame(), '.uno:InsertAnnotation', '', 0,
          [mkProp('Text', comment), mkProp('Author', AI_AUTHOR)]);
      });
    } finally {
      // InsertAnnotation enables annotations itself. Close its editor before
      // restoring the user's setting, including an originally hidden sidebar.
      withViewOnlyChange(function () {
        view.setPropertyValue('ShowAnnotations', false);
        view.setPropertyValue('ShowAnnotations', showAnnotations);
      });
    }
    const added = annotations().filter(function (f) { return !before.has(commentIdOf(f)); });
    if (added.length !== 1) return tableFail('批注写入未通过核验，请检查审阅列表后重试');
    const field = added[0], actualRange = field.getAnchor(), text = range.getText();
    const content = String(field.getPropertyValue('Content') || '');
    const author = String(field.getPropertyValue('Author') || '');
    const annotatedText = String(actualRange.getString() || '');
    // The field adds a zero-width annotation marker at its end, so native end
    // positions differ from the bookmark. Match the native start and full text.
    if (content !== comment || author !== AI_AUTHOR
      || text.compareRegionStarts(actualRange, range) !== 0 || annotatedText !== targetText) {
      return tableFail('批注内容或附着范围未通过核验，请检查审阅列表后重试');
    }
    return {
      success: true, anchor: anchorId, author: author, comment: content,
      annotatedText: annotatedText.slice(0, 120),
      paragraph: (paragraphTextOf(actualRange) || '').slice(0, 200),
    };
  },
  // 用户在工具栏上给**当前选区**加批注。与 add_comment 的差别有两处，所以不能
  // 复用：① 没有 anchorId（用户是选中文字直接点按钮，不走 find_text_locations）；
  // ② 署名必须是用户本人，不是 AI_AUTHOR。派发路线仍是已验证的
  // `.uno:InsertAnnotation`——API 路线（addAnnotation）会抛虚假异常且只批注锚点。
  add_comment_at_selection(p) {
    if (!isWriterDoc()) return tableFail(NOT_TEXT_DOC_MSG);
    const comment = String((p && p.comment) || '');
    if (!comment) return tableFail('add_comment_at_selection requires {comment}');
    const vc = ctrl.getViewCursor();
    const annotatedText = String(vc.getString() || '');
    if (!annotatedText.length) return tableFail('请先选中要批注的文字');
    const author = humanAuthor || '';
    const before = countComments();
    withRecordChangesOff(function () {
      css.frame.DispatchHelper.create(context).executeDispatch(
        ctrl.getFrame(), '.uno:InsertAnnotation', '', 0,
        [mkProp('Text', comment), mkProp('Author', author)]);
    });
    // 派发不报错也可能没命中——用批注条数变化确认，别对用户谎报成功
    const after = countComments();
    if (after <= before) return tableFail('批注未被插入（引擎未命中）');
    return {
      success: true, author: author, comment: comment,
      annotatedText: annotatedText.slice(0, 120), count: after,
    };
  },
  // ---- [Word 二期] 结构面：脚注/尾注、页眉页脚、分页/分节符、样式 -----------
  // 文档能力矩阵（4.2 节）桌面端待办：批注/修订/超链接/图片是"包一层 AI 工具面
  // 就够"，这一组是真正的新 worker 实现。
  insert_footnote(p) { return insertFootnoteImpl(p, false); },
  insert_endnote(p) { return insertFootnoteImpl(p, true); },
  // 首节页眉/页脚文本 + 对齐。只处理文档的第一个（也是最常见情形下唯一的）页面
  // 样式——按节差异化页眉页脚不在本次范围内（法律文件极少见，与 office_addin
  // 侧 edit_header_footer"只处理首节"同一简化）。UNO 没有直接的"当前生效页面
  // 样式"查询点：把视图光标挪到文档开头读 PageStyleName 是宏录制的标准取法
  // （内部名恒为英文如 'Standard'，UI 显示才随 zh-CN 语言包本地化，因此不受
  // 语言包影响）。
  edit_header_footer(p) {
    if (!isWriterDoc()) return tableFail(NOT_TEXT_DOC_MSG);
    const target = String((p && p.target) || 'header').toLowerCase();
    if (target !== 'header' && target !== 'footer') return tableFail("target must be 'header' or 'footer'");
    // pageNumberPattern：「第 {PAGE} 页 共 {NUMPAGES} 页」→ 文本 + PageNumber/PageCount 域交替，
    // 接在 text 之后（text 可省略）。
    const pattern = p && p.pageNumberPattern != null ? String(p.pageNumberPattern) : null;
    const text = p && p.text != null ? String(p.text) : (pattern != null ? '' : null);
    if (text == null) return tableFail('edit_header_footer requires {text} or {pageNumberPattern}');
    if (p && p.fontSize != null && !(Number(p.fontSize) > 0)) return tableFail('bad fontSize: ' + p.fontSize);
    const ALIGN_MAP = { left: css.style.ParagraphAdjust.LEFT, right: css.style.ParagraphAdjust.RIGHT, center: css.style.ParagraphAdjust.CENTER, justify: css.style.ParagraphAdjust.BLOCK };
    let alignValue = null;
    if (p && p.align != null) {
      alignValue = ALIGN_MAP[String(p.align).toLowerCase()];
      // 先校验参数、后落笔——避免"对齐值非法"时页眉页脚文本已经写了一半
      if (alignValue == null) return tableFail('bad align: ' + p.align + ' (left/right/center/justify)');
    }
    const ps = currentPageStyle();
    if (ps.error) return ps;
    const pageStyle = ps.pageStyle, styleName = ps.styleName;
    const isOnProp = target === 'header' ? 'HeaderIsOn' : 'FooterIsOn';
    const textProp = target === 'header' ? 'HeaderText' : 'FooterText';
    let fields = 0;
    try {
      pageStyle.setPropertyValue(isOnProp, true);
      const xt = pageStyle.getPropertyValue(textProp);
      xt.setString(text);
      if (pattern != null) {
        const cur = xt.createTextCursor();
        cur.gotoEnd(false);
        const re = /\{(PAGE|NUMPAGES)\}/g;
        let last = 0, m;
        const ARABIC = (css.style.NumberingType && css.style.NumberingType.ARABIC != null) ? css.style.NumberingType.ARABIC : 4;
        while ((m = re.exec(pattern))) {
          if (m.index > last) { xt.insertString(cur, pattern.slice(last, m.index), false); cur.gotoEnd(false); }
          const f = xModel.createInstance(m[1] === 'PAGE' ? 'com.sun.star.text.TextField.PageNumber' : 'com.sun.star.text.TextField.PageCount');
          try { f.setPropertyValue('NumberingType', shortAny(ARABIC)); } catch (e) {}
          if (m[1] === 'PAGE') { try { f.setPropertyValue('SubType', css.text.PageNumberType.CURRENT); } catch (e) {} }
          xt.insertTextContent(cur, f, false);
          cur.gotoEnd(false);
          fields++;
          last = m.index + m[0].length;
        }
        if (last < pattern.length) xt.insertString(cur, pattern.slice(last), false);
        try { xModel.getTextFields().refresh(); } catch (e) {}
        restoreFieldTexts();
      }
      if (p && (p.fontName != null || p.fontSize != null || p.fontNameAsian != null)) {
        const all = xt.createTextCursor();
        all.gotoStart(false); all.gotoEnd(true);
        if (p.fontName != null) { try { setCharProp(all, 'CharFontName', String(p.fontName)); } catch (e) {} }
        if (p.fontNameAsian != null) { try { all.setPropertyValue('CharFontNameAsian', String(p.fontNameAsian)); } catch (e) {} }
        if (p.fontSize != null) { try { setCharProp(all, 'CharHeight', Number(p.fontSize)); } catch (e) {} }
      }
      if (alignValue != null) {
        const en = xt.createEnumeration();
        while (en.hasMoreElements()) {
          const para = en.nextElement();
          if (para.supportsService && para.supportsService('com.sun.star.text.Paragraph')) {
            try { para.setPropertyValue('ParaAdjust', alignValue); } catch (e) {}
          }
        }
      }
    } catch (e) { return tableFail('设置' + (target === 'header' ? '页眉' : '页脚') + '失败: ' + errStr(e)); }
    const out = { success: true, target: target, pageStyle: styleName, text: text };
    if (pattern != null) { out.pageNumberPattern = pattern; out.fields = fields; }
    return out;
  },
  // [页面] 纸张与页边距（单位 mm）：{width, height, orientation: portrait|landscape,
  // margins: {top, bottom, left, right}}。作用于文档首节页面样式（取法同 edit_header_footer）。
  // 横向要求宽 > 高：给了 orientation 时按它校正宽高；只给宽高时原样写入。
  set_page_setup(p) {
    const mm = function (v) { const n = Number(v); return isFinite(n) && n > 0 ? Math.round(n * 100) : null; };
    if (typeof isImpressDoc === 'function' && isImpressDoc()) {
      const pages = slidePages();
      if (!pages || pages.getCount() === 0) return tableFail('无幻灯片可设置');
      let w = p && p.width != null ? mm(p.width) : null;
      let h = p && p.height != null ? mm(p.height) : null;
      if ((p && p.width != null && w == null) || (p && p.height != null && h == null)) return tableFail('width/height 必须是正数（mm）');
      const first = pages.getByIndex(0);
      let W = w != null ? w : Number(first.getPropertyValue('Width')) || 28000;
      let H = h != null ? h : Number(first.getPropertyValue('Height')) || 15750;
      const applied = {};
      if (p && p.orientation != null) {
        const o = String(p.orientation).toLowerCase();
        if (o !== 'portrait' && o !== 'landscape') return tableFail("orientation must be 'portrait' or 'landscape'");
        const land = o === 'landscape';
        if (land ? W < H : W > H) { const t = W; W = H; H = t; }
        applied.orientation = o;
      }
      if (w != null) applied.width = Math.round(W / 100 * 10) / 10;
      if (h != null) applied.height = Math.round(H / 100 * 10) / 10;
      if (Object.keys(applied).length === 0) return tableFail('no page setup params given');
      try {
        for (let i = 0; i < pages.getCount(); i++) {
          const pg = pages.getByIndex(i);
          pg.setPropertyValue('Width', W);
          pg.setPropertyValue('Height', H);
          try { pg.setPropertyValue('Orientation', W >= H ? css.view.PaperOrientation.LANDSCAPE : css.view.PaperOrientation.PORTRAIT); } catch (e) {}
        }
        try {
          const masters = xModel.getMasterPages();
          for (let i = 0; i < masters.getCount(); i++) {
            const mp = masters.getByIndex(i);
            mp.setPropertyValue('Width', W);
            mp.setPropertyValue('Height', H);
          }
        } catch (e) {}
      } catch (e) { return tableFail('幻灯片尺寸设置失败: ' + errStr(e)); }
      return {
        success: true, pageStyle: 'Default', applied: applied,
        page: { width: Math.round(W) / 100, height: Math.round(H) / 100, landscape: W >= H, margins: { top: 0, bottom: 0, left: 0, right: 0 } },
      };
    }
    let ps = null;
    if (typeof isCalcDoc === 'function' && isCalcDoc()) {
      try {
        const selInfo = activeCalcSelection();
        let styleName = 'Default';
        if (selInfo.sheet) {
          try { styleName = String(selInfo.sheet.getPropertyValue('PageStyle') || 'Default'); } catch (e) {}
        }
        const fam = xModel.getStyleFamilies().getByName('PageStyles');
        ps = { pageStyle: fam.getByName(styleName), styleName: styleName };
      } catch (e) { return tableFail('获取表格页面样式失败: ' + errStr(e)); }
    } else {
      if (!isWriterDoc()) return tableFail(NOT_TEXT_DOC_MSG);
      ps = currentPageStyle();
      if (ps.error) return ps;
    }
    const pageStyle = ps.pageStyle;
    const applied = {};
    let w = p && p.width != null ? mm(p.width) : null;
    let h = p && p.height != null ? mm(p.height) : null;
    if ((p && p.width != null && w == null) || (p && p.height != null && h == null)) return tableFail('width/height 必须是正数（mm）');
    try {
      if (p && p.orientation != null) {
        const o = String(p.orientation).toLowerCase();
        if (o !== 'portrait' && o !== 'landscape') return tableFail("orientation must be 'portrait' or 'landscape'");
        const land = o === 'landscape';
        let W = w != null ? w : pageStyle.getPropertyValue('Width');
        let H = h != null ? h : pageStyle.getPropertyValue('Height');
        if (land ? W < H : W > H) { const t = W; W = H; H = t; }
        pageStyle.setPropertyValue('IsLandscape', land);
        pageStyle.setPropertyValue('Width', W);
        pageStyle.setPropertyValue('Height', H);
        applied.orientation = o;
        if (w != null) applied.width = Number(p.width);
        if (h != null) applied.height = Number(p.height);
      } else {
        if (w != null) { pageStyle.setPropertyValue('Width', w); applied.width = Number(p.width); }
        if (h != null) { pageStyle.setPropertyValue('Height', h); applied.height = Number(p.height); }
      }
      const margins = p && isPlainObj(p.margins) ? p.margins : null;
      if (margins) {
        const MP = { top: 'TopMargin', bottom: 'BottomMargin', left: 'LeftMargin', right: 'RightMargin' };
        const got = {};
        for (const k of Object.keys(MP)) {
          if (margins[k] == null) continue;
          const v = Number(margins[k]);
          if (!isFinite(v) || v < 0) return tableFail('bad margin ' + k + ': ' + margins[k]);
          pageStyle.setPropertyValue(MP[k], Math.round(v * 100));
          got[k] = v;
        }
        if (Object.keys(got).length) applied.margins = got;
      }
    } catch (e) { return tableFail('页面设置失败: ' + errStr(e)); }
    if (Object.keys(applied).length === 0) return tableFail('no page setup params given');
    const rd = function (prop) { try { return Math.round(pageStyle.getPropertyValue(prop)) / 100; } catch (e) { return null; } };
    return {
      success: true, pageStyle: ps.styleName, applied: applied,
      page: { width: rd('Width'), height: rd('Height'), landscape: !!pageStyle.getPropertyValue('IsLandscape'),
        margins: { top: rd('TopMargin'), bottom: rd('BottomMargin'), left: rd('LeftMargin'), right: rd('RightMargin') } },
    };
  },
  // [目录] 在光标处（position:'start' 时在文首）插入从大纲级别生成的目录
  // （com.sun.star.text.ContentIndex + update()）。levels 缺省取画像 toc.levels，
  // title 缺省取画像 toc.title；目录标题段走 Contents Heading 样式（按画像 titleStyle）。
  insert_toc(p) {
    if (!isWriterDoc()) return tableFail(NOT_TEXT_DOC_MSG);
    const levels = Math.max(1, Math.min(Number(p && p.levels) || HOUSE.tocLevels, 10));
    const title = p && p.title != null ? String(p.title) : HOUSE.tocTitle;
    const vc = ctrl.getViewCursor();
    if (p && String(p.position || '').toLowerCase() === 'start') vc.gotoStart(false); else vc.collapseToEnd();
    let index;
    try {
      applyProfileToStylesSafe(['Contents Heading']);
      const xText = vc.getText();
      index = xModel.createInstance('com.sun.star.text.ContentIndex');
      index.setPropertyValue('CreateFromOutline', true);
      index.setPropertyValue('Level', shortAny(levels));
      index.setPropertyValue('Title', title);
      xText.insertTextContent(vc, index, false);
      index.update();
      restoreFieldTexts();
    } catch (e) { return tableFail('insert_toc failed: ' + errStr(e)); }
    let tocText = '';
    try { tocText = index.getAnchor().getString() || ''; } catch (e) {}
    const lines = tocText.split(/\r?\n/).filter(function (s) { return s.trim(); });
    invalidateParaIndex();
    return { success: true, levels: levels, title: title, entries: Math.max(0, lines.length - 1), text: tocText.slice(0, 400) };
  },
  // 分页符/分节符（Word 语义的"下一页"分节符）。页内插入而非追加：先在光标处
  // 打一个段落断（把光标后的内容推到新段），再给这个新段打上 BreakType（纯分页）
  // 或 PageDescName（分节——沿用当前页面样式起一个新的"页面样式序列"，这是
  // UNO/ODF 与 Word 分节机制互通的标准写法，export 到 docx 落成真正的 <w:sectPr>）。
  insert_break(p) {
    if (!isWriterDoc()) return tableFail(NOT_TEXT_DOC_MSG);
    const breakType = String((p && p.breakType) || 'page').toLowerCase();
    if (breakType !== 'page' && breakType !== 'sectionnext') return tableFail("breakType must be 'page' or 'sectionNext'");
    const vc = ctrl.getViewCursor();
    const xText = vc.getText();
    vc.collapseToEnd(); // 塌陷选区，避免连带删掉已选中的文本
    let styleName = '';
    if (breakType === 'sectionnext') {
      try { styleName = String(vc.getPropertyValue('PageStyleName') || ''); } catch (e) {}
      if (!styleName) return tableFail('无法确定当前页面样式，无法插入分节符');
    }
    try {
      xText.insertControlCharacter(vc, css.text.ControlCharacter.PARAGRAPH_BREAK, false);
      if (breakType === 'page') vc.setPropertyValue('BreakType', css.style.BreakType.PAGE_BEFORE);
      else vc.setPropertyValue('PageDescName', styleName);
    } catch (e) { return tableFail('插入' + (breakType === 'page' ? '分页符' : '分节符') + '失败: ' + errStr(e)); }
    return { success: true, breakType: breakType === 'page' ? 'page' : 'sectionNext' };
  },
  // 应用既有样式（段落样式 ParaStyleName / 字符样式 CharStyleName）。与
  // doc_format_selection / doc_set_paragraph_format 同一约定：不接 anchor 参数，
  // 作用于"当前选区/光标"——AI 侧先 doc_select_anchor / doc_select_paragraph
  // 选中目标，再调用本原语，与那两个格式化原语的调用序列完全一致，不必再引入
  // 第二套"直接传 anchor"的调用方式徒增分叉。
  set_style(p) {
    if (!isWriterDoc()) return tableFail(NOT_TEXT_DOC_MSG);
    const kind = String((p && p.kind) || 'paragraph').toLowerCase();
    if (kind !== 'paragraph' && kind !== 'character') return tableFail("kind must be 'paragraph' or 'character'");
    const styleName = p && p.styleName ? String(p.styleName) : '';
    if (!styleName) return tableFail('set_style requires {styleName}');
    const familyName = kind === 'paragraph' ? 'ParagraphStyles' : 'CharacterStyles';
    let family;
    try { family = xModel.getStyleFamilies().getByName(familyName); }
    catch (e) { return tableFail('读取样式库失败: ' + errStr(e)); }
    if (!family.hasByName(styleName)) {
      const names = (family.getElementNames && family.getElementNames()) || [];
      return tableFail('样式不存在: ' + styleName + '（可用样式：' + names.slice(0, 20).join('、')
        + (names.length > 20 ? ' 等共 ' + names.length + ' 个' : '') + '）');
    }
    const vc = ctrl.getViewCursor();
    if (kind === 'character' && (vc.getString() || '').length === 0) {
      return tableFail('未选中文本：字符样式需要先选中要套样式的文字（doc_select_anchor / doc_select_paragraph）');
    }
    const propName = kind === 'paragraph' ? 'ParaStyleName' : 'CharStyleName';
    try { vc.setPropertyValue(propName, styleName); }
    catch (e) { return tableFail('应用样式失败: ' + errStr(e)); }
    return { success: true, kind: kind, styleName: styleName, text: (vc.getString() || '').slice(0, 200) };
  },
  // ---- [审阅面板] 修订与批注的清单 / 定位 / 逐条处置 --------------------
  // 页边显示解决了「删除文本压正文」，但同一表格行多格删除仍会在页边同高互叠，
  // 且页边小字读不到作者/时间。审阅面板（宿主右栏）用下面这组原语驱动：列出、
  // 点击定位、逐条接受/拒绝——修订的权威视图从页边挪进面板。
  // dev-board#3136: what this document marks as inserted / deleted, for the host to compare with the file it opened
  // (docxRevisionCheck.js). Words only, no paragraph lookup and no author or date: list_revisions costs several times
  // more per redline and stops at 500. Always sliced. `rows` also counts table rows tracked as a whole; the engine keeps
  // that on the row, not in the redline list. A redline that cannot be read is counted in `unreadable`, never guessed.
  get_opened_revisions(p) {
    if (!isWriterDoc()) return tableFail('Not a text document');
    const model = xModel, seq = docSeq, revision = currentReviewRevision();
    const out = { success: true, documentSeq: seq, count: 0, unreadable: 0, ins: '', del: '', insMarks: 0, delMarks: 0, rows: 0 };
    const add = function (kind, text) { out[kind] += text; out[kind + 'Marks'] += text.split('\n').length - 1; };
    let sliceStart = Date.now();
    const superseded = async function () {
      if (Date.now() - sliceStart < REVIEW_READ_SLICE_MS) return false;
      await yieldMacrotask();
      sliceStart = Date.now();
      return model !== xModel || seq !== docSeq || revision !== currentReviewRevision();
    };
    const stop = function () { return { success: false, code: REVIEW_READ_SUPERSEDED, count: out.count }; };
    const readRedline = function (r) {
      let start = null, end = null, text = null, cursor = null, hidden = null;
      try {
        const type = String(r.getPropertyValue('RedlineType') || '');
        if (type !== 'Insert' && type !== 'Delete') return;
        hidden = r.getPropertyValue('RedlineText');   // only set while the view hides the words (final / margin view)
        let words;
        if (hidden) words = String(hidden.getString() || '');
        else {
          start = r.getPropertyValue('RedlineStart'); end = r.getPropertyValue('RedlineEnd');
          text = start.getText(); cursor = text.createTextCursorByRange(start); cursor.gotoRange(end, true);
          words = String(cursor.getString() || '');
        }
        add(type === 'Insert' ? 'ins' : 'del', words);
        // Deleting someone else's pending insertion is one Delete with the Insert underneath; the file marks both.
        if (type === 'Delete' && String(propOf(r.getPropertyValue('RedlineSuccessorData'), 'RedlineType') || '') === 'Insert') add('ins', words);
      } catch (e) { out.unreadable++; }
      finally { releaseUno(cursor, text, start, end, hidden); }
    };
    return (async function () {
      let redlines = null, tables = null;
      try {
        redlines = xModel.getRedlines();
        out.count = redlines.getCount();
        for (let i = 0; i < out.count; i++) {
          if (await superseded()) return stop();
          if (out.unreadable) return out;   // nothing can be concluded any more; each throw also costs the engine memory
          const r = redlines.getByIndex(i);
          try { readRedline(r); } finally { releaseUno(r); }
        }
        if (p && p.rows) {
          tables = xModel.getTextTables();
          for (let i = 0, n = tables.getCount(); i < n; i++) {
            const table = tables.getByIndex(i);
            let rows = null;
            try {
              rows = table.getRows();
              for (let k = 0, m = rows.getCount(); k < m; k++) {
                if (await superseded()) return stop();
                const row = rows.getByIndex(k);
                try { if (row.getPropertyValue('HasTextChangesOnly') === false) out.rows++; } finally { releaseUno(row); }
              }
            } finally { releaseUno(rows, table); }
          }
        }
        return out;
      } catch (e) { return tableFail(errStr(e)); }
      finally { releaseUno(tables, redlines); }
    })();
  },
  list_revisions(p) {
    // Hover reads only the hit revision, fenced to the geometry it used. Reading
    // every redline's metadata here can block first paint for several seconds.
    const index = p && p.index;
    if (index != null && (!Number.isInteger(index) || index < 0)) return tableFail('Invalid revision index');
    if (p && ((p.documentSeq != null && p.documentSeq !== docSeq)
      || (p.revision != null && p.revision !== currentReviewRevision()))) return tableFail('修订已变化，请刷新后重试');
    const limit = Math.max(1, Math.min(500, Number(p && p.limit) || 200));
    // locate:false skips the paragraph text and locator: they rebuild the whole
    // paragraph index after every edit, and review balloons render neither.
    const locate = !(p && p.locate === false);
    const out = [], tableCells = Object.create(null);
    // This synchronous list owns its caches: nothing survives edits or reloads.
    const locatorCache = {};
    let prevEnd = null;   // 上一条的 RedlineEnd，用来判「首尾相接」（见 contiguous）
    // dev-board#2169: the review panel and the margin cards ask for a sliced read (see the sliced driver below).
    const sliced = !!(p && p.sliced) && index == null;
    let lastStart = null;   // sliced only: this row's RedlineStart, released once the row is read
    const readOne = function (r, currentIndex) {
        const it = { index: currentIndex };
        try { it.identifier = String(r.getPropertyValue('RedlineIdentifier')); } catch (e) {}
        // RedlineType 如实回传引擎原串（Insert / Delete / Format / ParagraphFormat /
        // TextTable …）。改造前面板只分「Delete 与其余」，格式类修订被当成插入显示
        // （dev-board#377）；面板的类型映射认不出的一律原样展示，不再硬塞进「插入」。
        try { it.type = String(r.getPropertyValue('RedlineType')); } catch (e) {}
        try { const id = Number(r.getPropertyValue('RedlineMovedID')); it.movedId = id > 1 ? id : 0; } catch (e) { it.movedId = 0; }
        try { it.author = r.getPropertyValue('RedlineAuthor'); } catch (e) {}
        // 三方合并自己产生的修订（署名带 U+2060，台账 B13）：面板只把这些算作「某一侧的改动」
        // （就地判断，不引别的函数：审阅清单的沙箱测试单独抽出这一段来跑）
        if (typeof it.author === 'string' && it.author.charAt(it.author.length - 1) === '\u2060') it.mergeMechanics = true;
        try { it.comment = r.getPropertyValue('RedlineComment'); } catch (e) {}
        // 格式类修订正文是空的，引擎给的说明（「属性已更改」之类）是唯一能读的信息
        try { it.description = String(r.getPropertyValue('RedlineDescription') || ''); } catch (e) {}
        try {
          const d = r.getPropertyValue('RedlineDateTime');
          if (d) { it.date = d.Year + '-' + pad2(d.Month) + '-' + pad2(d.Day) + ' ' + pad2(d.Hours) + ':' + pad2(d.Minutes); it.timestamp = it.date + ':' + pad2(d.Seconds) + '.' + (d.NanoSeconds || 0); }
        } catch (e) {}
        // SwXRedline.getString() creates a cursor in its hidden content section.
        // Inline redlines have no such section: probing it throws inside native
        // code and repeated probes destabilize this engine. RedlineText safely
        // returns null when the text must be read from RedlineStart/End instead.
        try { const hiddenText = r.getPropertyValue('RedlineText'); if (hiddenText) it.text = String(hiddenText.getString() || ''); } catch (e) {}
        let curEnd = null;
        try {
          let rs = r.getPropertyValue('RedlineStart'), re = r.getPropertyValue('RedlineEnd');
          // Q25: RedlineStart/RedlineEnd are the redline's mark and point, not its
          // left and right edges. A replacement typed or applied over a selection
          // reports Start at the RIGHT end (real engine, 2026-11-25: deleting
          // 0..12 listed start 12), which shifted every offset by the span length
          // and made a Delete and the Insert right after it look non-adjacent.
          // Order them by position before computing offsets and contiguity.
          if (rs && re) {
            try { if (rs.getText().compareRegionStarts(rs, re) < 0) { const t = rs; rs = re; re = t; } } catch (e) { /* ranges from different stories stay as listed */ }
          }
          if (rs && re) {
            curEnd = re; lastStart = rs;
            // 与上一条首尾相接？审阅面板据此把「连按 Backspace 产生的一串单字
            // 删除」并成一条卡片（用户反馈：一个字一条记录很不科学）。页边模式下
            // 删除文本被移出正文流，一串连续删除的区间会塌到同一个正文位置，正好
            // 命中这个判据；同段落里相隔很远的两处删除则不会被误并。
            if (locate) {
              locatorCache.currentStart = rs;
              locatorCache.currentParaKey = -1;
              try {
                const body = locatorCache.body || (locatorCache.body = xModel.getText());
                locatorCache.currentParaKey = paraKeyOf(body, rs, locatorCache);
              } catch (e) { /* Cells and headers have no body paragraph key. */ }
            }
            it.contiguous = rangeStartsEqual(prevEnd, rs, locate ? locatorCache.body : null);
            let spanLength = null;
            if (!it.text) {
              try {
                const rc = locate && locatorCache.currentParaKey >= 0
                  ? reviewBodyCursorAt(locatorCache, rs) : rs.getText().createTextCursorByRange(rs);
                rc.gotoRange(re, true);
                it.text = String(rc.getString() || '');
                if (sliced && rc !== locatorCache.cursor) releaseUno(rc);
              } catch (e) {
                // A table boundary can compare inside the body while its range
                // belongs to a cell. Do not turn a failed body locator into an
                // empty revision: snapshots must read the same text as balloons.
                locatorCache.currentParaKey = -1;
                const rc = rs.getText().createTextCursorByRange(rs);
                rc.gotoRange(re, true);
                it.text = String(rc.getString() || '');
                if (sliced) releaseUno(rc);
              }
              spanLength = it.text.length; // Only the body span, never hidden deletion text.
            }
            if (locate) {
              applyLocator(it, rs, re, locatorCache, spanLength);
              try {
                if (it.paraKey >= 0) {
                  const paragraphTexts = locatorCache.paragraphTexts;
                  if (!paragraphTexts.has(it.paraKey)) paragraphTexts.set(it.paraKey,
                    withParaIndex(function (ix) { return String(ix.ranges[it.paraKey].getString() || '').slice(0, 120); }));
                  it.paragraph = paragraphTexts.get(it.paraKey);
                } else {
                  // Cells, headers and other stories have no body paragraph key.
                  const pc = rs.getText().createTextCursorByRange(rs);
                  pc.gotoStartOfParagraph(false); pc.gotoEndOfParagraph(true);
                  it.paragraph = String(pc.getString() || '').slice(0, 120);
                }
              } catch (e) {}
            }
            // 表格内的修订：面板要标出来（页边互叠的正是这一类）
            try {
              const cell = rs.getPropertyValue('Cell'), table = rs.getPropertyValue('TextTable');
              it.inTable = !!cell;
              if (cell && table) {
                it.tableName = table.getName(); it.cellName = String(cell.getPropertyValue('CellName') || '');
                it.wholeCell = !!it.text && it.text === String(cell.getString() || '');
                it.tableCells = tableCells[it.tableName] || (tableCells[it.tableName] = table.getCellNames().filter(function (name) { return !!table.getCellByName(name).getString(); }));
              }
            } catch (e) { it.inTable = false; }
          } else if (sliced) releaseUno(rs, re);   // only one end: neither becomes lastStart/curEnd
        } catch (e) {}
        if (sliced) releaseUno(prevEnd);
        prevEnd = curEnd;
        it.text = String(it.text || '');
        return it;
    };
    const finishList = function () {
    // Only infer an imported table operation when every nonempty cell is covered in
    // full, with exactly the same author/type/engine timestamp. Partial cell edits
    // and unrelated same-minute changes stay separate.
    const candidates = {};
    out.forEach(function (r) {
      if (!r.wholeCell || !r.timestamp || !r.tableName || r.type !== 'Insert') return;
      const key = JSON.stringify([r.tableName, r.type, r.author, r.timestamp]);
      (candidates[key] || (candidates[key] = [])).push(r);
    });
    Object.keys(candidates).forEach(function (key) {
      const rows = candidates[key], cells = rows[0].tableCells || [];
      if (out.some(function (r) { return r.tableName === rows[0].tableName && r.type === 'Delete'; }) || rows.length < 2 || rows.length !== cells.length || !cells.every(function (name) { return rows.some(function (r) { return r.cellName === name; }); })) return;
      rows.forEach(function (r) { r.operationId = key; r.operationKind = 'table-insert'; });
    });
    out.forEach(function (r) { delete r.tableCells; });
    return { success: true, count: out.length, revisions: out, aiAuthors: aiAuthorNames(), revision: currentReviewRevision(), documentSeq: docSeq };
    };
    if (sliced) {
      // dev-board#2169: at 1,000 redlines one listing holds the office thread for about a second, and a key typed
      // meanwhile waited for all of it. Sliced, the read yields every REVIEW_READ_SLICE_MS, so a key waits for one
      // slice at most. An edit, a document switch or a view-only invalidation (export, view switch) between slices
      // ends the read: rows from two document states never mix. The caller keeps what it has and reads again later.
      // Across a yield it keeps only the previous row's end and its locator cache (body, cursor, paragraph boundaries
      // of an index that cannot change unnoticed: any invalidation ends the read); all are released when it ends
      // (releaseUno rule, dev-board#2166).
      const model = xModel, seq = docSeq, revision = currentReviewRevision(), epoch = paraIndexEpoch;
      return (async function () {
        let redlines = null;
        try {
          redlines = xModel.getRedlines();
          let sliceStart = Date.now();
          for (let i = 0; out.length < limit && i < redlines.getCount(); i++) {
            if (Date.now() - sliceStart >= REVIEW_READ_SLICE_MS) {
              await yieldMacrotask();
              if (model !== xModel || seq !== docSeq || revision !== currentReviewRevision() || epoch !== paraIndexEpoch) {
                return { success: false, code: REVIEW_READ_SUPERSEDED, message: '修订已变化，请刷新后重试' };
              }
              sliceStart = Date.now();
            }
            const r = redlines.getByIndex(i);
            try { out.push(readOne(r, i)); } finally {
              if (locatorCache.currentStart === lastStart) locatorCache.currentStart = null;
              releaseUno(lastStart, r); lastStart = null;
            }
          }
        } catch (e) { return tableFail(errStr(e)); }
        finally { releaseUno(prevEnd, redlines); prevEnd = null; releaseLocatorCache(locatorCache); }
        return finishList();
      })();
    }
    try {
      const redlines = xModel.getRedlines();
      const en = index == null ? redlines.createEnumeration() : null;
      let position = 0;
      while (index != null ? !out.length && index < redlines.getCount() : en.hasMoreElements() && out.length < limit) {
        const r = index != null ? redlines.getByIndex(index) : en.nextElement();
        out.push(readOne(r, index != null ? index : position++));
      }
    } catch (e) { return tableFail(errStr(e)); }
    finally { releaseLocatorCache(locatorCache); }
    return finishList();
  },
  goto_revision(p) {
    if (p && p.documentSeq != null && p.documentSeq !== docSeq) return tableFail('修订已变化，请刷新后重试');
    if (p && p.identifier != null) {
      if (p.documentSeq !== docSeq || !p.identifier) return tableFail('修订已变化，请刷新后重试');
      const matches = [], en = xModel.getRedlines().createEnumeration();
      for (let index = 0; index < 500 && en.hasMoreElements(); index++) {
        const r = en.nextElement();
        if (String(r.getPropertyValue('RedlineIdentifier')) === p.identifier) matches.push(index);
      }
      if (matches.length !== 1) return tableFail('修订已变化，请刷新后重试');
      p.index = matches[0];
    } else if (p && p.revision != null && p.revision !== currentReviewRevision()) return tableFail('文档已变化，请刷新修订后重试');
    const r = redlineAt(p && p.index);
    if (!r) return { success: false, message: 'no revision at index ' + (p && p.index) };
    return selectRedlineRange(r)
      ? { success: true, index: Number(p.index), selected: String(ctrl.getViewCursor().getString() || '') }
      : { success: false, message: 'could not select revision range' };
  },
  // 工具条「接受/拒绝当前」：按视图光标命中的那条 redline 走既有 resolve_revision。
  // 不新开 UNO 白名单——AcceptTrackedChange 仍须正确选区，统一走 selectRedlineRange。
  // dev-board#2253：不处置用户没看到的修订（光标留在 P1，「拒绝」撤回了两段外审阅人的段落标记删除）。
  // - 光标/选区严格落在修订内（hit）：第一次就处置它；hit 永远优先（审查 r2 M1）。
  // - 只贴着修订端点（touches）：若只有一条且是当前用户自己的修订，一次处置（刚打完字/刚删完就按）；
  //   「自己的」须是真名：免登占位名（本机用户 等）与引擎兜底的未知作者不算（审查 r3 M2，同事也可能署同一个占位名）；
  //   否则第一次只选中第一条贴合的修订，回 MOVED_TO_NEXT_REVISION + identifier（读不到时为 'index:N'）。
  // - 光标处没有修订（after，#1287）：同样只选中往后第一条。
  // 第二次按下：上一次选中的那条仍贴着光标、且光标、撤销栈顶、文档都没变（atCursorPending，由
  // runRevisionResolution 在用户视图里记录与核对，结果放在 p.__atCursorConfirmed），才处置它。带
  // expectedIdentifier（工具条）时还须与之相同；不带（插件/web 调用方）时同样的第二次调用即确认。
  // 最终稿视图里删除不可见，一律 HIDDEN_IN_FINAL_VIEW，不选也不处置；插入在最终稿里是可见正文，照常。
  resolve_revision_at_cursor(p) {
    const action = String((p && p.action) || 'accept').toLowerCase();
    if (action !== 'accept' && action !== 'reject') return tableFail("action must be accept|reject");
    const at = revisionIndexAtCursor();
    const confirmedToken = p && typeof p.__atCursorConfirmed === 'string' ? p.__atCursorConfirmed : null;
    const want = p && typeof p.expectedIdentifier === 'string' && p.expectedIdentifier ? p.expectedIdentifier : null;
    const confirmed = confirmedToken && (!want || want === confirmedToken)
      ? at.touches.find(function (c) { return atCursorToken(c) === confirmedToken; }) : null;
    const own = at.touches.length === 1 && isOwnRevisionAuthor(at.touches[0].author, humanAuthor) ? at.touches[0] : null;
    const inFinal = !!p && p.__revisionViewBefore === 'final';
    // dev-board#2257, as in Word: a selection over several changes resolves them all, as one undo step. Final view skips
    // the deletions it does not show and says so.
    const shown = inFinal ? at.hits.filter(function (h) { return h.type !== 'Delete'; }) : at.hits;
    if (at.hits.length > 1 && shown.length) return resolveSelectedRevisions(shown, action, at.hits.length - shown.length);
    const resolveNow = at.hit || confirmed || own;
    const target = resolveNow || at.touches[0] || at.after;
    if (!target) return Object.assign(tableFail('No tracked change at the cursor'), { code: 'NO_REVISION_AT_CURSOR' });
    if (inFinal && target.type === 'Delete') {
      return Object.assign(tableFail('This deletion is hidden in the Final view; switch to a view that shows changes to resolve it'), { code: 'HIDDEN_IN_FINAL_VIEW' });
    }
    if (resolveNow) {
      const expect = target.identifier ? { expectedRevisions: [{ identifier: target.identifier }] } : {};
      return EXEC.resolve_revision(Object.assign({ index: target.index, action: action }, expect));
    }
    const r = redlineAt(target.index);
    if (!r || !selectRedlineRange(r, false)) return Object.assign(tableFail('No tracked change at the cursor'), { code: 'NO_REVISION_AT_CURSOR' });
    return Object.assign(tableFail('The nearest tracked change is selected; press again to resolve it'),
      { code: 'MOVED_TO_NEXT_REVISION', index: target.index, identifier: atCursorToken(target), type: target.type, author: target.author });
  },
  // 逐条处置。**光标摆放是硬要求**（真机探针实证）：视图光标必须跨过 redline
  // 区间——插入型这样才选中正文里的新增文本；删除型按显示模式分支（页边模式下
  // 正文流里是零宽，退化成定位到起点；内联模式下删除文字就在流里，同样要跨选），
  // 见 selectRedlineRange。摆错位置（collapse 到起点再右移、或用 selectVisibly
  // 传区间游标）会让 dispatch 打空，甚至凭空多出一条空插入修订。
  // 带 AwdReviewGeometry 的引擎先走 resolveRedlinesByNativeId（按原生 id 派发）；
  // 下面的光标路径只服务没有该契约的旧引擎（r4），原样保留。
  resolve_revision(p) {
    const action = String((p && p.action) || 'accept').toLowerCase();
    if (action !== 'accept' && action !== 'reject') return tableFail("action must be accept|reject");
    const byId = resolveRedlinesByNativeId([p && p.index], expectedRedlineIdentifiers(p), action);
    if (byId && byId.error) return tableFail(byId.error);
    if (byId) {
      return byId.results[0].success
        ? { success: true, index: Number(p.index), action: action, remaining: byId.remaining, via: 'native-id' }
        : Object.assign(tableFail('修订未被处置（引擎未命中该条）'), { remaining: byId.remaining, via: 'native-id' });
    }
    const r = redlineAt(p && p.index);
    if (!r) return tableFail('no revision at index ' + (p && p.index));
    if (!selectRedlineRange(r, true)) return tableFail('could not select revision range');
    const before = countRedlines(), beforeLayer = redlineLayerState(r);
    css.frame.DispatchHelper.create(context).executeDispatch(
      ctrl.getFrame(), action === 'accept' ? '.uno:AcceptTrackedChange' : '.uno:RejectTrackedChange', '', 0, []);
    const after = countRedlines();
    // Stacked revisions may change their top layer without changing the count.
    return redlineWasResolved(r, before, after, beforeLayer)
      ? { success: true, index: Number(p.index), action: action, remaining: after }
      : Object.assign(tableFail('修订未被处置（引擎未命中该条）'), { remaining: after });
  },
  // [审阅面板批量处置] ReviewPanel.resolveGroup 把一张卡片（首尾相接合并出的 K 条
  // redline）一次性打包发过来，代替旧路径对每个 index 单独调 resolve_revision。
  // resolve_revision 内部的 redlineAt(index) 每次都从头整棵重新枚举
  // xModel.getRedlines()，K 条 = K 次 O(N) 重扫（O(K·N)）；这里一次性把枚举物化成
  // 数组（O(N) 一次），K 个目标 index 直接按下标取引用，总开销降到 O(N+K)。
  // indices 必须按降序处理（与 resolve_revision 的既有约定一致：处置一条后，
  // 比它大的 index 在引擎里前移，比它小的不受影响）。
  // 稳妥起见留一条退路：捕获的对象引用如果在跨多次 dispatch 复用时失效（真机未
  // 验证过这一点——引擎对 redline 对象的生命周期没有文档化保证），selectRedlineRange
  // 会因异常/取不到区间而返回 false，这时退回 redlineAt 按位重新枚举一次，只让
  // 那一条退化成旧路径的开销，不拖累整批、也不会把错误的修订当成功处置掉。
  resolve_revisions(p) {
    if (p && p.revision != null && p.revision !== currentReviewRevision()) return tableFail('文档已变化，请刷新修订后重试');
    const action = String((p && p.action) || 'accept').toLowerCase();
    if (action !== 'accept' && action !== 'reject') return tableFail("action must be accept|reject");
    const indices = Array.isArray(p && p.indices) ? p.indices : [];
    if (!indices.length) return tableFail('resolve_revisions requires a non-empty indices array');
    const byId = resolveRedlinesByNativeId(indices, expectedRedlineIdentifiers(p), action);
    if (byId && byId.error) return tableFail(byId.error);
    if (byId) {
      return { success: true, action: action, resolved: byId.results.filter(function (x) { return x.success; }).length,
        remaining: byId.remaining, results: byId.results, via: 'native-id' };
    }
    const all = [];
    try {
      const en = xModel.getRedlines().createEnumeration();
      while (en.hasMoreElements()) all.push(en.nextElement());
    } catch (e) { return tableFail(errStr(e)); }
    const sorted = indices.slice().sort(function (a, b) { return b - a; });
    const results = [];
    const dispatcher = css.frame.DispatchHelper.create(context);
    for (let i = 0; i < sorted.length; i++) {
      const index = sorted[i];
      let r = (index >= 0 && index < all.length) ? all[index] : null;
      let ok = !!r && selectRedlineRange(r, true);
      if (!ok) { r = redlineAt(index); ok = !!r && selectRedlineRange(r, true); } // 退回单条重扫兜底
      if (!ok) { results.push({ index: index, success: false }); continue; }
      const before = countRedlines(), beforeLayer = redlineLayerState(r);
      dispatcher.executeDispatch(ctrl.getFrame(),
        action === 'accept' ? '.uno:AcceptTrackedChange' : '.uno:RejectTrackedChange', '', 0, []);
      const after = countRedlines();
      results.push({ index: index, success: redlineWasResolved(r, before, after, beforeLayer) });
    }
    const resolved = results.filter(function (x) { return x.success; }).length;
    return { success: true, action: action, resolved: resolved, remaining: countRedlines(), results: results };
  },
  resolve_all_revisions(p) {
    const action = String((p && p.action) || 'accept').toLowerCase();
    if (action !== 'accept' && action !== 'reject') return tableFail("action must be accept|reject");
    const before = countRedlines();
    suspendModifyListener(); // 引擎内部逐条处理修订，每条都会回调监听器（见 suspendModifyListener）
    const shown = function () { return fieldTexts().map(function (f) { try { return f[0].getPropertyValue('CurrentPresentation'); } catch (e) { return null; } }); };
    try {
      if (before > 0 && fieldTexts().length) xModel.getTextFields().refresh();
      const earlier = shown(), revised = before > 0 ? referencesToRevisedWords() : [];
      css.frame.DispatchHelper.create(context).executeDispatch(
        ctrl.getFrame(), action === 'accept' ? '.uno:AcceptAllTrackedChanges' : '.uno:RejectAllTrackedChanges', '', 0, []);
      // A REF cache can still contain the former mixed revision text after its
      // target resolves. Refresh only after all changes have been resolved.
      // Only those whose target the revisions changed: the others keep the text of the file (see holdingFieldTexts).
      if (before > 0 && countRedlines() === 0) {
        xModel.getTextFields().refresh();
        shown().forEach(function (text, i) { const held = fieldTexts()[i]; if (text !== null && (text !== earlier[i] || revised.indexOf(held) >= 0) && !hasFixedNumber(held[0])) held[1] = text; });
      }
      restoreFieldTexts();
    } finally { resumeModifyListener(); }
    const after = countRedlines(); // 前后各数一次（原先结束时数了两遍 O(N)）
    return { success: true, action: action, resolved: before - after, remaining: after };
  },
  list_comments(p) {
    const limit = Math.max(1, Math.min(500, Number(p && p.limit) || 200));
    const locate = !(p && p.locate === false);   // see list_revisions
    const out = [], locatorCache = {};
    try {
      const en = xModel.getTextFields().createEnumeration();
      while (en.hasMoreElements() && out.length < limit) {
        const f = en.nextElement();
        if (!(f.supportsService && f.supportsService('com.sun.star.text.textfield.Annotation'))) { releaseUno(f); continue; }
        const it = { index: out.length };
        try { it.id = commentIdOf(f); } catch (e) {}
        try { it.author = f.getPropertyValue('Author'); } catch (e) {}
        try { it.content = String(f.getPropertyValue('Content') || ''); } catch (e) {}
        try {
          const d = f.getPropertyValue('DateTimeValue');
          if (d) { it.date = d.Year + '-' + pad2(d.Month) + '-' + pad2(d.Day) + ' ' + pad2(d.Hours) + ':' + pad2(d.Minutes); it.timestamp = it.date + ':' + pad2(d.Seconds) + '.' + (d.NanoSeconds || 0); }
        } catch (e) {}
        try { it.resolved = !!f.getPropertyValue('Resolved'); } catch (e) { it.resolved = false; }
        let a = null, as = null, ae = null;
        try {
          a = f.getAnchor();
          it.anchorText = shownString(a);
          if (locate) {
            it.paragraph = (paragraphTextOf(a) || '').slice(0, 120);
            as = a.getStart(); ae = a.getEnd();
            applyLocator(it, as, ae, locatorCache);   // 与 list_revisions 同一坐标系
          }
        } catch (e) {}
        finally { releaseUno(ae, as, a, f); } // the anchor is a live mark (dev-board#2166)
        out.push(it);
      }
    } catch (e) { return tableFail(errStr(e)); }
    finally { releaseLocatorCache(locatorCache); }
    return { success: true, count: out.length, comments: out, aiAuthors: aiAuthorNames(), revision: currentReviewRevision(), documentSeq: docSeq };
  },
  goto_comment(p) {
    let f, index = Number(p && p.index);
    if (p && p.documentSeq != null) {
      if (p.documentSeq !== docSeq || typeof p.id !== 'string' || !p.id) return tableFail('批注已变化，请刷新后重试');
      const matches = [], en = xModel.getTextFields().createEnumeration();
      for (let n = 0; n < 500 && en.hasMoreElements();) {
        const field = en.nextElement();
        if (!(field.supportsService && field.supportsService('com.sun.star.text.textfield.Annotation'))) continue;
        if (commentIdOf(field) === p.id) matches.push({ field: field, index: n });
        n++;
      }
      if (matches.length !== 1) return tableFail('批注已变化，请刷新后重试');
      f = matches[0].field; index = matches[0].index;
    } else if (p && p.revision != null && p.revision !== currentReviewRevision()) return tableFail('批注已变化，请刷新后重试');
    else f = commentAt(p && (p.id || p.index));
    if (!f) return { success: false, message: 'no comment at index ' + (p && p.index) };
    try { return selectVisibly(f.getAnchor()) ? { success: true, index: index, id: commentIdOf(f) } : { success: false, message: 'could not select anchor' }; }
    catch (e) { return { success: false, message: errStr(e) }; }
  },
  update_comment(p) {
    if (!isReviewWritable()) return tableFail('文档为只读状态');
    if (!matchCommentSnapshot(p)) return tableFail('批注已变化，请刷新后重试');
    const f = commentAt(p && (p.id || p.index));
    if (!f || typeof p.content !== 'string' || !p.content.trim()) return tableFail('批注内容不能为空');
    if (p.expectedContent != null && f.getPropertyValue('Content') !== p.expectedContent) return tableFail('批注已变化，请刷新后重试');
    f.setPropertyValue('Content', p.content);
    return { success: f.getPropertyValue('Content') === p.content, id: commentIdOf(f) };
  },
  // AI 工具面（doc_resolve_comment）与 ReviewPanel（{index}）共用本原语：ref 优先
  // 取 id（commentAt 按 Name 定位，跨调用稳定），没有 id 才退回 index。
  set_comment_resolved(p) {
    if (!isReviewWritable()) return tableFail('文档为只读状态');
    if (!matchCommentSnapshot(p)) return tableFail('批注已变化，请刷新后重试');
    const ref = p && (p.id != null && p.id !== '' ? p.id : p.index);
    const f = commentAt(ref);
    if (!f) return tableFail('no comment at ' + ref);
    try {
      f.setPropertyValue('Resolved', !!(p && p.resolved));
      return { success: true, id: commentIdOf(f), resolved: !!f.getPropertyValue('Resolved') };
    } catch (e) { return tableFail(errStr(e)); }
  },
  // Annotation removal must not itself become a tracked deletion: otherwise the
  // field remains in the document and the comment count never decreases.
  delete_comment(p) {
    if (!isReviewWritable()) return tableFail('文档为只读状态');
    if (!matchCommentSnapshot(p)) return tableFail('批注已变化，请刷新后重试');
    const ref = p && (p.id != null && p.id !== '' ? p.id : p.index);
    const f = commentAt(ref);
    if (!f) return tableFail('no comment at ' + ref);
    const before = countComments();
    try {
      withRecordChangesOff(function () { f.getAnchor().getText().removeTextContent(f); });
    } catch (e) { return tableFail(errStr(e)); }
    const after = countComments();
    return after < before ? { success: true, remaining: after }
      : Object.assign(tableFail('批注未被删除'), { remaining: after });
  },
  // [批注回复] 是否有真正的原生线程回复（LO 的 ParentId/ParentName 一类属性）
  // 在这个引擎版本上待查证——vendored zeta.js 未见相关 typedef，无法在不接
  // 真机的情况下确认属性名。保守做法：复用已验证可靠的 .uno:InsertAnnotation
  // 路径（与 add_comment 同一先例），在父批注同一锚点区间上追加一条新批注，
  // 内容前缀"回复 {父批注作者}："保证语义可读；随后 best-effort 尝试挂
  // ParentId/ParentName 两个候选属性名，成功与否都不影响主流程（失败静默吞掉，
  // 因为这只是锦上添花的原生线程标记，不是功能是否可用的判据）。
  reply_comment(p) {
    // 审阅面板里用户亲手回复（asUser，BUG-37）：只读文档不许写，署名按登录用户。
    if (p && p.asUser && !isReviewWritable()) return tableFail('文档为只读状态');
    const ref = p && (p.id != null && p.id !== '' ? p.id : p.index);
    const parent = commentAt(ref);
    if (!parent) return tableFail('未找到要回复的批注: ' + ref);
    const text = String((p && p.text) || '');
    if (!text) return tableFail('reply_comment requires {text}');
    let parentAuthor = '';
    const parentId = commentIdOf(parent);
    try { parentAuthor = String(parent.getPropertyValue('Author') || ''); } catch (e) {}
    let anchor;
    try { anchor = parent.getAnchor(); } catch (e) { return tableFail('无法定位批注锚点: ' + errStr(e)); }
    if (!selectVisibly(anchor)) return tableFail('无法选中批注锚点');
    const before = {};
    try {
      const en = xModel.getTextFields().createEnumeration();
      while (en.hasMoreElements()) {
        const f = en.nextElement();
        if (f.supportsService && f.supportsService('com.sun.star.text.textfield.Annotation')) before[commentIdOf(f)] = true;
      }
    } catch (e) {}
    const replyContent = (parentAuthor ? ('回复 ' + parentAuthor + '：') : '') + text;
    const author = replyCommentAuthor(p, humanAuthor, AI_AUTHOR);
    withRecordChangesOff(function () {
      css.frame.DispatchHelper.create(context).executeDispatch(
        ctrl.getFrame(), '.uno:InsertAnnotation', '', 0,
        [mkProp('Text', replyContent), mkProp('Author', author)]);
    });
    let newField = null, newName = '';
    try {
      const en2 = xModel.getTextFields().createEnumeration();
      while (en2.hasMoreElements()) {
        const f = en2.nextElement();
        if (!(f.supportsService && f.supportsService('com.sun.star.text.textfield.Annotation'))) continue;
        const nm = commentIdOf(f);
        if (nm && !before[nm]) { newField = f; newName = nm; }
      }
    } catch (e) {}
    if (!newField) return tableFail('回复未生效（引擎未产生新批注）');
    try { newField.setPropertyValue('ParentId', parentId); } catch (e) {}
    try { const name = parent.getPropertyValue('Name'); if (name) newField.setPropertyValue('ParentName', name); } catch (e) {}
    return { success: true, id: newName, parentId: parentId, author: author, text: text };
  },
  // [diagnostic] 修订记录清单（类型/作者/文本片段）。后端 doc_debug_revisions
  // 一直派发 debug_revisions，worker 此前未实现（一律返回 not implemented）；
  // 补上后同时作为修订署名（AI_AUTHOR / 用户名）的验证探针。
  debug_revisions() {
    const out = [];
    try {
      const en = xModel.getRedlines().createEnumeration();
      while (en.hasMoreElements() && out.length < 200) {
        const r = en.nextElement();
        const item = {};
        try { item.type = r.getPropertyValue('RedlineType'); } catch (e) {}
        try { item.author = r.getPropertyValue('RedlineAuthor'); } catch (e) {}
        try { item.comment = r.getPropertyValue('RedlineComment'); } catch (e) {}
        try { const hiddenText = r.getPropertyValue('RedlineText'); if (hiddenText) item.text = String(hiddenText.getString() || '').slice(0, 80); } catch (e) {}
        // Inline content has no hidden section; read its document range directly,
        // just as list_revisions does, without an invalid native getString probe.
        if (item.text == null) {
          try {
            const rs = r.getPropertyValue('RedlineStart'), re = r.getPropertyValue('RedlineEnd');
            if (rs && re) {
              const rcur = rs.getText().createTextCursorByRange(rs);
              rcur.gotoRange(re, true);
              item.text = String(rcur.getString() || '').slice(0, 80);
            }
          } catch (e) {}
        }
        out.push(item);
      }
    } catch (e) { return { success: false, message: errStr(e) }; }
    return { success: true, count: out.length, redlines: out, agentModelRouteWrites: { total: agentModelRouteWrites.total, byAction: Object.assign({}, agentModelRouteWrites.byAction) } };
  },
  // [第 2 期 版本对比] 当前文档（新版）与 baseBytes（旧版）比较，产出修订标记。
  // 探针（lowa-e2e 组 13）已实证方向：产出「旧到新」的删/插修订，正文停在新版。
  // 比较产生的修订署名统一为「版本对比」，与人工/AI 修订区分开。
  // 比较完成后把文档切只读（.uno:EditDoc 关编辑模式）——这是展示用文档，
  // 宿主（VersionCompareTab）没有任何保存路径，只读是第二道保险。
  compare_document(p) {
    if (!toUnoByteSeq(p && p.baseBytes)) return { success: false, stage: 'input', message: 'baseBytes empty' };
    // acceptExisting（台账 B12）：新版自身带的修订先接受、再比对——否则比对出来的修订与原有修订叠在一起
    // （律师看到「52050%」）。旧版一侧原生比较本来就按最终文本读。只改这台对比专用实例里的内存模型。
    let acceptedExisting = 0;
    if (p && p.acceptExisting === true) {
      const existing = countRedlines();
      if (existing > 0) {
        try { xModel.setPropertyValue('RecordChanges', false); } catch (e) {}
        const resolved = EXEC.resolve_all_revisions({ action: 'accept' });
        if (!resolved.success || resolved.remaining !== 0) return { success: false, stage: 'normalize', message: 'could not accept existing revisions' };
        acceptedExisting = existing;
      }
    }
    try { setRedlineAuthor('版本对比'); } catch (e) {}
    const r = compareWithBytes(p && p.baseBytes, 'file:///tmp/awd_base_cmp.docx');
    if (!r.success) return r;
    try {
      css.frame.DispatchHelper.create(context).executeDispatch(
        ctrl.getFrame(), '.uno:EditDoc', '', 0, []);
    } catch (e) {}
    comparisonModel = xModel; // The comparison tab is a read-only review surface.
    return { success: true, redlineCount: r.redlineCount, acceptedExisting: acceptedExisting };
  },
  // Standalone comparison copies: compare both final projections in temporary
  // models. Source files are never written by this action.
  // Unlike compare_document, the result remains editable and can be exported.
  build_comparison_document(p) {
    openingFixedNumbers = (p && p.fixedNumbers) || [];
    if (!toUnoByteSeq(p && p.baseBytes) || !toUnoByteSeq(p && p.revisedBytes))
      return { success: false, stage: 'input', message: 'baseBytes and revisedBytes are required' };
    let stage = 'configuration', access = null, saved = null;
    const previousAuthor = humanAuthor;
    try {
      const provider = context.getServiceManager().createInstanceWithContext(
        'com.sun.star.configuration.ConfigurationProvider', context);
      access = provider.createInstanceWithArguments('com.sun.star.configuration.ConfigurationUpdateAccess',
        [mkProp('nodepath', '/org.openoffice.Office.Writer/Comparison')]);
      saved = { Mode: access.getByName('Mode'), UseRSID: access.getByName('UseRSID'),
        IgnorePieces: access.getByName('IgnorePieces') };
      // SwCompareMode::ByChar = 2. Do not erase isolated matching characters
      // or let unrelated documents' RSIDs determine Chinese granularity.
      access.replaceByName('Mode', shortAny(2));
      access.replaceByName('UseRSID', false);
      access.replaceByName('IgnorePieces', false);
      access.commitChanges();
      stage = 'load-revised';
      if (p.__reqId) post('progress', { reqId: p.__reqId, stage: 'loading' });
      const loaded = EXEC.load_document({ bytes: p.revisedBytes, name: 'revised.docx', authorName: previousAuthor });
      if (!loaded.success) throw new Error(loaded.message || stage);
      if (loaded.readOnlyReason) return { success: false, code: 'FORMAT_READ_ONLY', readOnlyReason: loaded.readOnlyReason };
      if (docKindOf() !== 'writer') throw new Error('comparison requires Writer documents');
      stage = 'normalize-revised';
      if (p.__reqId) post('progress', { reqId: p.__reqId, stage: 'normalizing' });
      if (countRedlines() > 0) {
        const resolved = EXEC.resolve_all_revisions({ action: 'accept' });
        if (!resolved.success || resolved.remaining !== 0) throw new Error('could not accept existing revisions');
      }
      xModel.setPropertyValue('RecordChanges', false);
      stage = 'compare';
      if (p.__reqId) post('progress', { reqId: p.__reqId, stage: 'comparing' });
      setRedlineAuthor(String(p.authorName || '版本对比'));
      // Native SwDoc::CompareDoc reads the source with ShowInsert, i.e. its
      // final projection. Do not load/export the baseline in a visible model:
      // that adds two full-document layout passes for large documents.
      const compared = compareWithBytes(p.baseBytes, 'file:///tmp/awd_standalone_base.docx');
      if (!compared.success) return { ...compared, stage: stage };
      // dev-board#1126 需求一：把同起点的整删整插对重写成字符级最小修订。
      // best-effort：失败只是保留原生形态，绝不让整次比较报错。
      let refined = 0;
      if (p.refineMinimal !== false) {
        stage = 'refine-minimal';
        if (p.__reqId) post('progress', { reqId: p.__reqId, stage: 'refining' });
        try { refined = refineComparisonRedlines(String(p.authorName || '版本对比')); }
        catch (e) { log('refineComparisonRedlines failed: ' + errStr(e)); refined = 0; }
      }
      // Native CompareDocuments turns recording off after producing redlines.
      // Subsequent user edits follow the editor's normal explicit toggle.
      return { success: true, redlineCount: compared.redlineCount, refined: refined };
    } catch (e) { return { success: false, stage: stage, message: errStr(e) }; }
    finally {
      humanAuthor = previousAuthor;
      try { setRedlineAuthor(previousAuthor); } catch (e) {}
      if (access && saved) {
        access.replaceByName('Mode', saved.Mode == null ? saved.Mode : shortAny(saved.Mode));
        access.replaceByName('UseRSID', saved.UseRSID);
        access.replaceByName('IgnorePieces', saved.IgnorePieces);
        access.commitChanges();
      }
    }
  },
  // ==================== 三方合并（合并比对稿）====================
  // spec docs/superpowers/specs/2026-09-14-docx-three-way-merge-design.md §5.1。
  // 「整条链必须在一条 worker 命令里跑完」是硬约束：execCommand 每条命令开头都会
  // 把修订署名重置回 humanAuthor / AI_AUTHOR（见 setRedlineAuthor 的说明），
  // 跨命令切作者必然失效——spike 第一轮两侧修订全签成「本地用户」就是这么来的。
  //
  // 链路：① 载入另一侧 → 以对方署名与共同的上一版比较 → 只为收集「只改了格式」
  // 的段；② 载入主线侧 → 以主线署名与共同的上一版比较（主线侧的改动成为带作者的
  // 字符级修订，含表格/批注/格式）；③ 用后端给的 mainChunks 建「基线段序 → 当前
  // 段序」映射并逐段核对归一文字，对不上就整份退回（stage:'align'）；④ 以对方
  // 署名按 otherChunks 里 conflict=false 的块**从后往前**重放；⑤ 恢复 humanAuthor。
  // 同一段两边都改了的块不重放——正文里只留主线侧那一版，另一侧的文字交给面板
  // 的三选一（merge_take_other）。
  // 结果留在实例里可编辑：**不派发 .uno:EditDoc**（真机实测该命令在 r5 上根本
  // 不生效，版本对比标签页的只读靠的是「没有保存路径」）。
  build_merge_draft(p) {
    openingFixedNumbers = (p && p.fixedNumbers) || [];
    const t0 = Date.now();
    const elapsedMs = {};
    const restoreAuthor = function () { try { setRedlineAuthor(humanAuthor); } catch (e) {} };
    const fail = function (stage, message) {
      restoreAuthor();
      elapsedMs.total = Date.now() - t0;
      return { success: false, stage: stage, message: String(message || ''), elapsedMs: elapsedMs };
    };
    const plan = (p && p.plan) || {};
    const mainChunks = Array.isArray(plan.mainChunks) ? plan.mainChunks : [];
    const otherChunks = Array.isArray(plan.otherChunks) ? plan.otherChunks : [];
    const baseUnits = Array.isArray(p && p.baseUnits) ? p.baseUnits : [];
    const mainAuthor = String((p && p.mainAuthor) || '');
    const otherAuthor = String((p && p.otherAuthor) || '');
    const name = String((p && p.name) || 'merge.docx');
    if (!baseUnits.length) return fail('align', 'baseUnits 为空，无法核对对齐');

    // 基线单元序列的两张索引：单元下标 ↔ 正文段落序（表格单元不占段落序）。
    const paraOrdOfUnit = [];
    const unitOfParaOrd = [];
    const baseParaNorm = [];
    for (let i = 0; i < baseUnits.length; i++) {
      const key = String((baseUnits[i] && baseUnits[i].key) || '');
      if (key.charAt(0) === 'p') {
        const ord = unitOfParaOrd.length;
        paraOrdOfUnit[i] = ord;
        unitOfParaOrd.push(i);
        baseParaNorm.push(String((baseUnits[i] && baseUnits[i].norm) || ''));
      } else paraOrdOfUnit[i] = -1;
    }
    const unitsIn = function (c) {
      const out = [];
      for (let i = Number(c.baseStart); i < Number(c.baseEnd) && i < baseUnits.length; i++) {
        out.push({ index: i, key: String((baseUnits[i] && baseUnits[i].key) || ''), paraOrd: paraOrdOfUnit[i] });
      }
      return out;
    };
    const paraOrdsIn = function (c) {
      return unitsIn(c).filter(function (u) { return u.paraOrd >= 0; }).map(function (u) { return u.paraOrd; });
    };

    // ① 另一侧「只改了格式、没改文字」的段：文字重放带不过来，只能列出来让律师
    // 手动套（面板第 3 块）。spec §5.1 原设想用 .uno:CompareDocuments 的格式类修订
    // 来收集，真机实测那条路走不通（见 paragraphScan 的说明），改成载入另一侧与
    // 共同的上一版各扫一遍段落格式指纹，按 otherChunks 对齐段序后逐段比。
    let t = Date.now();
    let ld = EXEC.load_document({ bytes: p && p.otherBytes, name: name });
    if (ld && ld.readOnlyReason) return { success: false, code: 'FORMAT_READ_ONLY', readOnlyReason: ld.readOnlyReason };
    if (!ld || ld.success !== true || ld.empty) return fail('load-other', (ld && ld.message) || '另一侧的稿是空的');
    const otherScan = paragraphScan();
    const otherRecs = docRevisionSegments();
    // 另一侧改过的表格单元格的修订结构（台账 B13b）：键与基线相同（逐格 1:1 的块才重放）
    const otherCellRecs = Object.create(null);
    otherChunks.forEach(function (c) {
      if (c.conflict) return;
      unitsIn(c).forEach(function (u) {
        if (u.paraOrd >= 0) return;
        const ref = parseCellUnitKey(u.key);
        if (ref) otherCellRecs[u.key] = tableCellRevisionRecord(ref);
      });
    });
    elapsedMs.loadOther = Date.now() - t;
    t = Date.now();
    ld = EXEC.load_document({ bytes: p && p.baseBytes, name: name });
    if (ld && ld.readOnlyReason) return { success: false, code: 'FORMAT_READ_ONLY', readOnlyReason: ld.readOnlyReason };
    if (!ld || ld.success !== true || ld.empty) return fail('load-base', (ld && ld.message) || '共同的上一版是空的');
    const baseScan = paragraphScan();
    elapsedMs.loadBase = Date.now() - t;
    t = Date.now();
    // 基线段序 → 另一侧段序（另一侧删掉的段在它那边不存在，插入的段让后面的段往后挪）。
    const otherTouched = Object.create(null);
    const otherShifts = [];
    otherChunks.slice().sort(function (a, b) { return Number(a.baseStart) - Number(b.baseStart); })
      .forEach(function (c) {
        const ords = paraOrdsIn(c);
        ords.forEach(function (o) { otherTouched[o] = true; });
        const type = String(c.type || 'MODIFY');
        const texts = Array.isArray(c.texts) ? c.texts : [];
        if (type === 'INSERT') {
          let anchor = unitOfParaOrd.length;
          for (let i2 = Number(c.baseStart); i2 < baseUnits.length; i2++) {
            if (paraOrdOfUnit[i2] >= 0) { anchor = paraOrdOfUnit[i2]; break; }
          }
          if (texts.length) otherShifts.push({ from: anchor, delta: texts.length });
        } else if (type === 'DELETE') {
          if (ords.length) otherShifts.push({ from: ords[ords.length - 1] + 1, delta: -ords.length });
        } else if (ords.length && texts.length !== unitsIn(c).length) {
          // 块里段落与表格单元混在一起时按单元数比（台账 B13b 真机：主线改第一条 + 紧挨着的表格首格
          // 并成一块 [p1, t0.0.0]，按段落数比会误判多出一段、段数对不上）
          otherShifts.push({ from: ords[ords.length - 1] + 1, delta: texts.length - unitsIn(c).length });
        }
      });
    const otherParaIndexOf = function (ord) {
      let d = 0;
      for (let i2 = 0; i2 < otherShifts.length; i2++) { if (ord >= otherShifts[i2].from) d += otherShifts[i2].delta; }
      return ord + d;
    };
    const formatOnlyOrds = [];
    for (let ord = 0; ord < baseScan.length; ord++) {
      if (otherTouched[ord]) continue;                       // 文字已重放，格式不必再单列
      const oi = otherParaIndexOf(ord);
      const o = otherScan[oi];
      if (!o || o.norm !== baseScan[ord].norm) continue;     // 对不上就不猜
      if (o.fmt !== baseScan[ord].fmt) formatOnlyOrds.push(ord);
    }
    elapsedMs.compareOther = Date.now() - t;

    // ② 主线侧原样载入，**不再与共同的上一版做原生比较**（台账 B13）：比较会把主线里原有的
    // 待处理修订和比较产出的修订叠在一起（真机实测：比较插入套在律师本人的插入上、共同的上一版
    // 已删的字又删一遍），共同的上一版里有 AI 待处理插入时还会多出一段，段数对不上
    // （「当前 6，按计划应为 5」）。合并稿 = 主线那份文件本身 + 另一侧的改动，主线与共同的上一版里
    // 原有的待处理修订一条不动、原样保留。
    t = Date.now();
    ld = EXEC.load_document({ bytes: p && p.mainBytes, name: name });
    if (ld && ld.readOnlyReason) return { success: false, code: 'FORMAT_READ_ONLY', readOnlyReason: ld.readOnlyReason };
    if (!ld || ld.success !== true || ld.empty) return fail('load-main', (ld && ld.message) || '主稿那一版是空的');
    elapsedMs.loadMain = Date.now() - t;

    // ③ 基线段序 → 主线段序（与另一侧同一套：插入的段让后面的段往后挪，删掉的段不在了）。
    // 未被主线改过的段逐一核对归一文字，对不上即退回。
    const mainTouched = Object.create(null);
    const shifts = [];
    mainChunks.slice().sort(function (a, b) { return Number(a.baseStart) - Number(b.baseStart); }).forEach(function (c) {
      const ords = paraOrdsIn(c);
      ords.forEach(function (o) { mainTouched[o] = true; });
      const type = String(c.type || 'MODIFY');
      const texts = Array.isArray(c.texts) ? c.texts : [];
      if (type === 'INSERT') {
        let anchor = unitOfParaOrd.length;
        for (let i = Number(c.baseStart); i < baseUnits.length; i++) {
          if (paraOrdOfUnit[i] >= 0) { anchor = paraOrdOfUnit[i]; break; }
        }
        if (texts.length) shifts.push({ from: anchor, delta: texts.length });
      } else if (type === 'DELETE') {
        if (ords.length) shifts.push({ from: ords[ords.length - 1] + 1, delta: -ords.length });
      } else if (ords.length && texts.length !== unitsIn(c).length) {
        // 同上：按单元数（段落 + 表格单元）比，不按段落数
        shifts.push({ from: ords[ords.length - 1] + 1, delta: texts.length - unitsIn(c).length });
      }
    });
    const curParaIndexOf = function (ord) {
      let d = 0;
      for (let i = 0; i < shifts.length; i++) { if (ord >= shifts[i].from) d += shifts[i].delta; }
      return ord + d;
    };
    const expectedTotal = curParaIndexOf(unitOfParaOrd.length);
    // 段文字按「接受了待处理修订之后」比（后端 POI 取字不含删掉的字）：共同的上一版里有待处理删除、
    // 主线没碰的段，模型里的字连删掉的也在，按模型字比会误判对不上。
    const mainRecs = docRevisionSegments();
    if (mainRecs.length !== expectedTotal) {
      return fail('align', '段数与共同的上一版对不上（当前 ' + mainRecs.length + '，按计划应为 ' + expectedTotal + '）');
    }
    for (let ord = 0; ord < baseParaNorm.length; ord++) {
      if (mainTouched[ord]) continue;
      if (mergeNormalize(acceptedText(mainRecs[curParaIndexOf(ord)])) !== baseParaNorm[ord]) {
        return fail('align', '第 ' + (ord + 1) + ' 段与共同的上一版对不上');
      }
    }

    // 另一侧第 oIdx 段的结构，先核对它与后端给的文字是同一段（后端按 POI 取字：接受了修订之后的字）。
    const otherRecAt = function (oIdx, text) {
      const rec = otherRecs[oIdx];
      if (!rec) return null;
      if (mergeNormalize(acceptedText(rec)) !== mergeNormalize(text)) return null;
      return rec;
    };
    // 同段冲突的段、只改了格式的段：重放会在它们前面插段，回报的段序要按重放之后的真实位置算——
    // 先把段落对象拿在手里，重放完再问它现在排第几（段落对象在段落还在时一直有效）。
    const conflictRefs = [];
    otherChunks.forEach(function (c) {
      if (!c.conflict) return;
      const units = unitsIn(c);
      const texts = Array.isArray(c.texts) ? c.texts : [];
      units.forEach(function (u, i) {
        conflictRefs.push({ key: u.key, order: u.index, para: u.paraOrd >= 0 ? paraAt(curParaIndexOf(u.paraOrd)) : null,
          rec: (u.paraOrd >= 0 && String(c.type || 'MODIFY') === 'MODIFY' && units.length === texts.length)
            ? otherRecAt(otherParaIndexOf(units[0].paraOrd) + i, texts[i]) : null });
      });
    });
    const formatRefs = formatOnlyOrds.map(function (ord) { return { ord: ord, para: paraAt(curParaIndexOf(ord)) }; });
    const keyNow = function (para, fallback) {
      if (!para) return fallback;
      let body = null, at = null;
      try { body = xModel.getText(); at = para.getStart(); const k = paraKeyOf(body, at); return k >= 0 ? k : fallback; } catch (e) { return fallback; }
      finally { releaseUno(body, at); }
    };

    // ④ 重放另一侧的改动（从后往前，前面的段序才不会漂）。正文段落整段以另一侧为准，连同它的
    // 待处理修订按原作者做回去（rebuildParagraphFromSide）；文字以合并的署名（带标记）写入。
    t = Date.now();
    const mechName = mechAuthor(otherAuthor);
    try { setRedlineAuthor(mechName); } catch (e) {}
    try { xModel.setPropertyValue('RecordChanges', true); } catch (e) {}
    let replayed = 0;
    let replayErr = null, replayStage = 'replay';
    const recreated = [];
    const stop = function (stage, msg) { replayStage = stage; replayErr = msg; };
    const rangeOfUnit = function (u) {
      if (u.paraOrd >= 0) return paraAt(curParaIndexOf(u.paraOrd));
      const ref = parseCellUnitKey(u.key);
      return ref ? tableCellRange(ref) : null;
    };
    const deleteUnit = function (u) {
      if (u.paraOrd >= 0) {
        const para = paraAt(curParaIndexOf(u.paraOrd));
        if (!para) return false;
        const body = para.getText();
        const cur = body.createTextCursorByRange(para.getStart());
        cur.gotoEndOfParagraph(true);
        try { cur.goRight(1, true); } catch (e) {}   // 连段末的换行一起选中 = 整段消失
        cur.setString('');
        return true;
      }
      const range = rangeOfUnit(u);
      return range ? writeTrackedText(range, '') : false;
    };
    // 在基线段 prevOrd 之后插入另一侧新增的一段：没有待处理修订的以合并署名写入；整段是一条
    // 待处理插入（律师开着修订加了一条）的，以原作者插入；其余情形停下。
    const insertOtherParaAfter = function (prevOrd, text, rec, insertOrder) {
      if (!rec) { stop('align-other', '另一侧新增的段对不上'); return false; }
      if (rec.pending) {
        const whole = rec.segs.length === 1 && rec.segs[0].kind === 'I' && rec.markRev && rec.markRev.kind === 'I' && rec.markRev.id === rec.segs[0].id;
        if (!whole || rec.unsupported) { stop('pending-redlines', rec.unsupported || 'inserted-paragraph'); return false; }
        try { setRedlineAuthor(recreatedAuthor(rec.segs[0].author)); } catch (e) {}
        const ok = insertParasAfter(prevOrd, [rec.segs[0].text]);
        try { setRedlineAuthor(mechName); } catch (e) {}
        if (ok) recreated.push({ type: 'ins', author: rec.segs[0].author, text: rec.segs[0].text, paragraph: true, date: rec.segs[0].date,
          order: insertOrder });
        return ok;
      }
      return insertParasAfter(prevOrd, [text]);
    };
    // 新段落写成「文字 + 段落标记」插在下一段开头：新段有它自己的段落标记，锚点段的标记不动
    // （台账 B13：插在锚点段末尾的话，锚点段的段落标记会变成「插入」，与另一侧对不上）。
    // 锚点已是最后一段时没有下一段，退回在它末尾断段。
    const insertParasAfter = function (prevOrd, texts) {
      const body = xModel.getText();
      const next = paraAt(prevOrd < 0 ? 0 : curParaIndexOf(prevOrd) + 1);
      if (next) {
        const cur = body.createTextCursorByRange(next.getStart());
        for (let i = 0; i < texts.length; i++) {
          body.insertString(cur, String(texts[i] == null ? '' : texts[i]), false);
          body.insertControlCharacter(cur, css.text.ControlCharacter.PARAGRAPH_BREAK, false);
        }
      } else {
        const anchor = prevOrd < 0 ? null : paraAt(curParaIndexOf(prevOrd));
        if (!anchor && prevOrd >= 0) return false;
        const cur = body.createTextCursorByRange(anchor ? anchor.getEnd() : body.getEnd());
        for (let i = 0; i < texts.length; i++) {
          body.insertControlCharacter(cur, css.text.ControlCharacter.PARAGRAPH_BREAK, false);
          body.insertString(cur, String(texts[i] == null ? '' : texts[i]), false);
        }
      }
      invalidateParaIndex();
      return true;
    };
    const replayable = otherChunks.filter(function (c) { return !c.conflict; })
      .slice().sort(function (a, b) { return Number(b.baseStart) - Number(a.baseStart); });
    for (let k = 0; k < replayable.length && !replayErr; k++) {
      const c = replayable[k];
      const type = String(c.type || 'MODIFY');
      const texts = Array.isArray(c.texts) ? c.texts : [];
      const units = unitsIn(c);
      try {
        if (type === 'INSERT') {
          let prevOrd = -1;
          for (let i = Number(c.baseStart) - 1; i >= 0; i--) {
            if (paraOrdOfUnit[i] >= 0) { prevOrd = paraOrdOfUnit[i]; break; }
          }
          let anchorOrd = unitOfParaOrd.length;
          for (let i = Number(c.baseStart); i < baseUnits.length; i++) { if (paraOrdOfUnit[i] >= 0) { anchorOrd = paraOrdOfUnit[i]; break; } }
          const oStart = otherParaIndexOf(anchorOrd) - texts.length;
          for (let j = texts.length - 1; j >= 0 && !replayErr; j--) {
            if (!insertOtherParaAfter(prevOrd, texts[j], otherRecAt(oStart + j, texts[j]), Number(c.baseStart) - 0.5 + j * 0.001)) { if (!replayErr) stop('replay', '插入新段失败（锚点段 ' + prevOrd + '）'); break; }
            replayed++;
          }
        } else if (type === 'DELETE') {
          for (let i = units.length - 1; i >= 0; i--) {
            if (!deleteUnit(units[i])) { stop('replay', '删除单元失败: ' + units[i].key); break; }
            replayed++;
          }
        } else {
          const firstOrd = units.length && units[0].paraOrd >= 0 ? units[0].paraOrd : -1;
          const oStart = firstOrd >= 0 ? otherParaIndexOf(firstOrd) : -1;
          // 多出来的基线单元先清掉，多出来的新文本追加成新段，其余一一对应改写。
          for (let i = units.length - 1; i >= texts.length; i--) {
            if (!deleteUnit(units[i])) { stop('replay', '删除单元失败: ' + units[i].key); break; }
            replayed++;
          }
          if (!replayErr && texts.length > units.length && units.length) {
            const last = units[units.length - 1];
            if (last.paraOrd < 0) stop('replay', '追加新段失败: ' + last.key);
            for (let j = texts.length - 1; j >= units.length && !replayErr; j--) {
              if (!insertOtherParaAfter(last.paraOrd, texts[j], oStart >= 0 ? otherRecAt(oStart + j, texts[j]) : null, last.index + 0.5 + j * 0.001)) { if (!replayErr) stop('replay', '追加新段失败: ' + last.key); break; }
              replayed++;
            }
          }
          const pairs = Math.min(units.length, texts.length);
          for (let i = pairs - 1; i >= 0 && !replayErr; i--) {
            const u = units[i];
            if (u.paraOrd < 0) {
              // 表格单元格（台账 B13b）：两边格里都没有待处理修订的照旧写字；有的按修订结构重建，
              // 只有单段的格做得了，多段且带待处理修订的停下（不猜）
              const ref = parseCellUnitKey(u.key);
              const cellRec = otherCellRecs[u.key];
              const curParas = ref ? tableCellParagraphs(ref) : null;
              const curPending = !!curParas && curParas.some(function (cp) { return paragraphRevisionRecord(cp, null).pending; });
              if (!cellRec || mergeNormalize(acceptedText(cellRec)) !== mergeNormalize(texts[i])) { stop('align-other', '另一侧的表格单元对不上: ' + u.key); break; }
              if (!cellRec.pending && !curPending) {
                const range = rangeOfUnit(u);
                if (!range) { stop('replay', '找不到要改写的单元: ' + u.key); break; }
                if (!writeTrackedText(range, texts[i])) { stop('replay', '改写单元失败: ' + u.key); break; }
                replayed++;
                continue;
              }
              if (cellRec.multi || !curParas || curParas.length !== 1) { stop('pending-redlines', 'multi-paragraph-cell'); break; }
              const builtCell = rebuildParagraphWith(function () { return (tableCellParagraphs(ref) || [])[0]; }, cellRec, mechName);
              if (!builtCell.ok) { stop(/^(clear|write|paragraph)/.test(builtCell.reason) ? 'replay' : 'pending-redlines', builtCell.reason); break; }
              builtCell.recreated.forEach(function (x) { x.order = u.index; recreated.push(x); });
              try { setRedlineAuthor(mechName); } catch (e) {}
              replayed++;
              continue;
            }
            const rec = oStart >= 0 ? otherRecAt(oStart + i, texts[i]) : null;
            if (!rec) { stop('align-other', '另一侧第 ' + (u.paraOrd + 1) + ' 段对不上'); break; }
            const built = rebuildParagraphFromSide(curParaIndexOf(u.paraOrd), rec, mechName);
            if (!built.ok) { stop(/^(clear|write|paragraph)/.test(built.reason) ? 'replay' : 'pending-redlines', built.reason); break; }
            built.recreated.forEach(function (x) { x.order = u.index; recreated.push(x); });
            try { setRedlineAuthor(mechName); } catch (e) {}
            replayed++;
          }
        }
      } catch (e) { stop('replay', errStr(e)); }
    }
    if (replayErr) return fail(replayStage, replayErr);
    elapsedMs.replay = Date.now() - t;

    // ⑤ 恢复用户本人的署名，回报结果。同段冲突的另一侧结构交给面板（「用对方的」要原样做回去）。
    restoreAuthor();
    invalidateParaIndex();
    const listed = EXEC.list_revisions({ limit: 500 });
    const revisions = (listed && listed.revisions) || [];
    let otherCount = 0, keptPending = 0;
    revisions.forEach(function (r) { if (isMechAuthor(r.author)) otherCount++; else keptPending++; });
    const formatOnly = formatRefs.map(function (f) {
      return { paraKey: keyNow(f.para, curParaIndexOf(f.ord)), preview: String(baseScan[f.ord].norm).slice(0, 40) };
    });
    const conflicts = conflictRefs.map(function (c) { return c.key; }).filter(Boolean);
    const conflictSides = [];
    conflictRefs.forEach(function (c) {
      if (!c.rec || !c.para) return;
      const mainRec = paragraphRevisionRecord(c.para, null);
      conflictSides.push({ key: c.key, order: c.order, paraKey: keyNow(c.para, -1), side: { segs: c.rec.segs, markRev: c.rec.markRev, unsupported: c.rec.unsupported },
        mainSide: { segs: mainRec.segs } });
    });
    // 原生比较以前顺手把 LO 自己那套 chrome 藏掉（见 hideNativeChrome 的说明）；不比较了就在最后一次
    // load_document 之后显式藏一次，合并比对稿上不许露出原生菜单栏 / 工具栏 / 标尺。
    hideNativeChrome();
    // 重建的修订按文档顺序排：基线单元序（正文段落与表格单元格混在同一序列里，就是文档顺序），
    // 同一单元里保持原顺序；宿主据此逐条把原日期对回去（mergeRedlineDates.js 按 para 排序）
    const recreatedOrdered = recreated.map(function (x, i) { return { x: x, k: x.order != null ? x.order : 1e9, i: i }; })
      .sort(function (a, b) { return a.k - b.k || a.i - b.i; })
      .map(function (o) { const y = Object.assign({}, o.x); delete y._para; delete y.order; y.para = o.k; return y; });
    elapsedMs.total = Date.now() - t0;
    return {
      success: true, name: name, revisions: revisions, count: revisions.length,
      mainCount: 0, otherCount: otherCount, keptPending: keptPending, replayed: replayed,
      conflicts: conflicts, conflictSides: conflictSides, formatOnly: formatOnly,
      recreated: recreatedOrdered, elapsedMs: elapsedMs,
    };
  },
  // 同一段两边都改了时的「用对方的」（台账 B13）：这一段整段以另一侧为准——拒掉合并稿里这段原有
  // 的段内修订（主线侧那一版是律师明确不要的），以合并署名写入另一侧已定稿的文字，再按原作者把
  // 另一侧在这段里的待处理修订做回去；最后只接受这段里合并自己的修订。
  // side 是 build_merge_draft 回报的 conflictSides[].side（另一侧这一段的结构）；没有就不做，
  // 免得把另一侧已删的字当正文写回来。必须在一条命令里做完（署名，spike A2）。
  // 「用你的」不需要新原语：合并稿里这段本来就是主线那一版（含它的待处理修订）。
  merge_take_other(p) {
    if (!isWriterDoc()) return tableFail(NOT_TEXT_DOC_MSG);
    const paraKey = Number(p && p.paraKey);
    if (!(paraKey >= 0)) return tableFail('段落序非法: ' + (p && p.paraKey));
    const side = p && p.side;
    if (!side || !Array.isArray(side.segs)) return tableFail('缺少另一侧这一段的结构，无法原样采用（第 ' + (paraKey + 1) + ' 段）');
    const author = String((p && p.author) || '');
    const rec = { segs: side.segs, markRev: side.markRev || null, unsupported: String(side.unsupported || '') };
    let built;
    try { built = rebuildParagraphFromSide(paraKey, rec, mechAuthor(author)); }
    catch (e) { built = { ok: false, reason: errStr(e) }; }
    finally { try { setRedlineAuthor(humanAuthor); } catch (e) {} }
    if (!built.ok) return Object.assign(tableFail('这一段带着无法原样搬过来的修订（' + built.reason + '），请自己改或整份选一版'), { stage: 'pending-redlines', reason: built.reason });
    const acc = resolveRedlinesWhere(function (x) { return isMechAuthor(x.author) && x.startKey === paraKey; }, 'accept');
    if (!acc.success) return tableFail('接受这一段的合并改动失败：' + acc.message);
    invalidateParaIndex();
    const para2 = paraAt(paraKey);
    // 宿主排日期用的文档顺序：调用方给的单元序（conflictSides[].order），没有就退回段序
    const order = p && p.order != null ? Number(p.order) : paraKey;
    const recreated = built.recreated.map(function (x) { const y = Object.assign({}, x); delete y._para; y.para = order; return y; });
    return { success: true, paraKey: paraKey, recreated: recreated, revisionCount: acc.resolved,
      text: para2 ? String(para2.getString() || '') : '' };
  },
  // 收尾（自动合并、「完成裁决」）：只接受 / 拒绝合并自己产生的修订，三份文件里原有的待处理修订
  // 一条不碰；处置完核对其余修订一条没变（resolveRedlinesWhere）。
  resolve_merge_mechanics(p) {
    if (!isWriterDoc()) return tableFail(NOT_TEXT_DOC_MSG);
    const action = String((p && p.action) || 'accept').toLowerCase();
    if (action !== 'accept' && action !== 'reject') return tableFail("action must be accept|reject");
    const r = resolveRedlinesWhere(function (x) { return isMechAuthor(x.author); }, action);
    return r.success ? r : tableFail(r.message);
  },
  // Lightweight navigation: read native identities without changing the active page/sheet.
  office_get_navigation() {
    try {
      const kind = docKindOf();
      const items = [];
      let activeId = null;
      if (kind === 'calc') {
        const sheets = xModel.getSheets();
        activeId = String(ctrl.getActiveSheet().getName());
        for (let i = 0; i < sheets.getCount(); i++) {
          const sheet = sheets.getByIndex(i);
          if (!sheet.getPropertyValue('IsVisible')) continue;
          const name = String(sheet.getName());
          items.push({ id: name, name: name });
        }
      } else if (kind === 'impress') {
        const pages = xModel.getDrawPages();
        const current = ctrl.getCurrentPage();
        for (let i = 0; i < pages.getCount(); i++) {
          const page = pages.getByIndex(i);
          if (unoSameDrawPage(current, page)) activeId = i + 1;
          items.push({ id: i + 1, name: String(page.getName()),
            width: Number(page.getPropertyValue('Width')), height: Number(page.getPropertyValue('Height')) });
        }
      }
      return { success: true, kind: kind, items: items, activeId: activeId, documentSeq: docSeq, revision: currentReviewRevision() };
    } catch (e) { return { success: false, message: errStr(e) }; }
  },
  office_activate_item(p) {
    if (!p || p.documentSeq !== docSeq) return { success: false, message: '文档已切换，请重试' };
    // keys typed just before the slide panel click belong to the text being edited on this slide (#2657)
    drainNativeKeys();
    try {
      if (isCalcDoc()) {
        const sheets = xModel.getSheets();
        if (typeof p.id !== 'string' || !sheets.hasByName(p.id)) return { success: false, message: '工作表不存在' };
        const sheet = sheets.getByName(p.id);
        if (!sheet.getPropertyValue('IsVisible')) return { success: false, message: '工作表不可见' };
        ctrl.setActiveSheet(sheet);
      } else if (isImpressDoc()) {
        const pages = xModel.getDrawPages();
        if (!Number.isInteger(p.id) || p.id < 1 || p.id > pages.getCount()) return slideFail('页码越界');
        ctrl.setCurrentPage(pages.getByIndex(p.id - 1));
      } else return { success: false, message: '当前文档不支持此导航' };
      return EXEC.office_get_navigation();
    } catch (e) { return { success: false, message: errStr(e) }; }
  },
  // Export one draw page directly; resolvePage would move the user's current page.
  slide_get_thumbnail(p) {
    if (!p || p.documentSeq !== docSeq) return slideFail('文档已切换，请重试');
    if (!isImpressDoc()) return slideFail(NOT_PRESENTATION_MSG);
    const pages = xModel.getDrawPages();
    const number = Number(p && p.slideNumber);
    if (!Number.isInteger(number) || number < 1 || number > pages.getCount()) return slideFail('页码越界');
    const page = pages.getByIndex(number - 1);
    // preview:true（冷启动预览缓存，office-tier1）允许到 1280px；format:'jpeg' 体积约为 PNG 的 1/15
    const maxWidth = p && p.preview === true ? 1280 : 480;
    const width = Math.max(80, Math.min(maxWidth, Math.round(Number(p && p.width) || 240)));
    const jpeg = !!(p && p.format === 'jpeg');
    const pageWidth = Number(page.getPropertyValue('Width'));
    const pageHeight = Number(page.getPropertyValue('Height'));
    const height = Math.max(1, Math.round(width * pageHeight / pageWidth));
    const chunks = [];
    let total = 0;
    const sink = zetajs.unoObject([css.io.XOutputStream], {
      writeBytes(seq) {
        const bytes = new Uint8Array(seq.buffer ? seq.buffer.slice(seq.byteOffset, seq.byteOffset + seq.byteLength) : seq);
        chunks.push(bytes); total += bytes.length;
      },
      flush() {}, closeOutput() {},
    });
    const wasModified = xModel.isModified();
    exportInFlight = true;
    try {
      const exporter = context.getServiceManager().createInstanceWithContext('com.sun.star.drawing.GraphicExportFilter', context);
      exporter.setSourceDocument(page);
      const filterProps = [mkProp('PixelWidth', width), mkProp('PixelHeight', height)];
      if (jpeg) filterProps.push(mkProp('Quality', 82));
      const filterData = new zetajs.Any(zetajs.type.sequence(zetajs.type.struct(css.beans.PropertyValue)), filterProps);
      if (!exporter.filter([mkProp('MediaType', jpeg ? 'image/jpeg' : 'image/png'), mkProp('OutputStream', sink), mkProp('FilterData', filterData)]))
        return slideFail('缩略图导出失败');
      if (!total) return slideFail('缩略图为空');
      const bytes = new Uint8Array(total);
      let offset = 0;
      for (const chunk of chunks) { bytes.set(chunk, offset); offset += chunk.length; }
      return { success: true, slideNumber: number, width: width, height: height, total: pages.getCount(), format: jpeg ? 'jpeg' : 'png', bytes: bytes, documentSeq: docSeq, revision: currentReviewRevision() };
    } catch (e) { return slideFail(errStr(e)); }
    finally {
      try { if (xModel.isModified() !== wasModified) xModel.setModified(wasModified); } catch (e) {}
      exportInFlight = false;
    }
  },
  // [逐段溯源] 表格里的「当前这一格」。段落级用 get_review_context 的
  // paragraphIndex，xlsx 这一条与 pptx 的 slide_get_current 是它的对应物。
  sheet_get_active_cell() {
    if (!isCalcDoc()) return { success: false, error: NOT_SPREADSHEET_MSG, message: NOT_SPREADSHEET_MSG };
    let sheet = '';
    try { sheet = String(ctrl.getActiveSheet().getName() || ''); } catch (e) {}
    let col = null, row = null;
    try {
      const sel = ctrl.getSelection();
      if (sel && typeof sel.getCellAddress === 'function') {
        const a = sel.getCellAddress(); col = a.Column; row = a.Row;
      } else if (sel && typeof sel.getRangeAddress === 'function') {
        const a = sel.getRangeAddress(); col = a.StartColumn; row = a.StartRow;
      } else if (sel && typeof sel.getByIndex === 'function' && sel.getCount && sel.getCount() > 0) {
        const a = sel.getByIndex(0).getRangeAddress(); col = a.StartColumn; row = a.StartRow;
      }
    } catch (e) { return { success: false, error: errStr(e), message: errStr(e) }; }
    if (!(col >= 0) || !(row >= 0)) return { success: false, error: '取不到当前单元格', message: '取不到当前单元格' };
    return { success: true, sheet: sheet, address: colLetterOf(col) + (row + 1) };
  },
  // [溯源光标条] 演示文稿里的「当前这一页」（1 基，与 slide_goto 同口径）。
  // ---- 引擎换新（R-086）：堆高水位与视图位置 ----------------------------------
  // 引擎堆大小固定（r11 1 GB，r12 起 2 GB，dev-board#1939），LibreOffice 原生侧有收不回的小泄漏（逐段枚举约
  // 0.9 KB/段、每次装载约 22 MB），只有换一台新引擎才能收回。宿主在保存后量一下，过阈值就在安静、已全部保存的
  // 时刻换引擎。量法不分配内存——绝不能用 malloc 探，堆快满时探针本身就会让引擎 OOM 中止。
  // r12 起引擎导出 emscripten_get_sbrk_ptr：直接读堆顶，O(1)。r11 没有这个导出：wasm 内存初始全零、dlmalloc
  // 只往上长，从顶往下找最后一个非零页就是高水位（堆小时 1 GB 约 80 ms，耗时随堆大小增长）。
  get_engine_heap() {
    const heap = Module.HEAPU8;
    if (!heap || !heap.buffer) return { success: false, message: 'engine heap unavailable' };
    const u = new Uint32Array(heap.buffer);
    if (typeof Module._emscripten_get_sbrk_ptr === 'function') {
      const top = u[Module._emscripten_get_sbrk_ptr() >>> 2] >>> 0;
      if (top > 0 && top <= u.length * 4) return { success: true, usedBytes: top, limitBytes: u.length * 4, method: 'sbrk' };
    }
    const PAGE = 16384; // 64 KB in 32-bit words
    let used = 0;
    for (let pg = Math.floor(u.length / PAGE) - 1; pg >= 0 && !used; pg--) {
      const base = pg * PAGE;
      for (let i = base + PAGE - 1; i >= base; i--) if (u[i] !== 0) { used = (i + 1) * 4; break; }
    }
    return { success: true, usedBytes: used, limitBytes: u.length * 4, method: 'scan' };
  },
  // 换引擎前后保持阅读位置。控制器的 restoreViewData 在本引擎上运行期调用不生效（实测读回仍在文首），
  // 所以记光标：Writer 记正文段号 + 段内偏移，Calc 记活动表与单元格，Impress 记当前页；
  // 恢复时把光标放回去，视图随光标滚到那里。
  // ifIndexed（dev-board#2193）：宿主每次保存后顺手记一笔，供引擎崩溃后恢复用——这时只在段落索引现成
  // （当前或停放的、正文没变）时才定位，否则答 indexed:false，绝不为了记位置重建索引（1500 段约 450 ms）。
  get_view_position(p) {
    const out = { success: true };
    try {
      if (isWriterDoc() && p && p.ifIndexed && !paraIndexReady()) { out.indexed = false; return out; }
      if (isWriterDoc()) {
        const vc = ctrl.getViewCursor();
        const loc = locateRange(vc, true);
        if (loc) { out.paragraph = loc.paraKey; out.offset = loc.start; }
      } else if (isCalcDoc()) {
        const cell = EXEC.sheet_get_active_cell();
        if (cell.success) { out.sheet = cell.sheet; out.cell = cell.address; }
      } else if (isImpressDoc()) {
        out.slide = Number(ctrl.getCurrentPage().getPropertyValue('Number')) || 0;
      }
    } catch (e) {}
    return out;
  },
  restore_view_position(p) {
    let restored = false;
    try {
      if (isWriterDoc() && Number.isInteger(p && p.paragraph) && p.paragraph >= 0) {
        const el = paraAt(p.paragraph);
        if (el) {
          const vc = ctrl.getViewCursor();
          // the offset counts the model's text: the view cursor would skip hidden deletions, and goRight counts
          // comment anchors, which have no text (dev-board#2237)
          const at = el.getText().createTextCursorByRange(el.getStart());
          const offset = Math.max(0, Math.min(Number(p.offset) || 0, String(el.getString() || '').length));
          for (let left = offset; left > 0 && at.goRight(left, true); left = offset - String(at.getString()).length);
          vc.gotoRange(at.getEnd(), false);
          releaseUno(at);
          restored = true;
        }
      } else if (isCalcDoc() && p && typeof p.sheet === 'string' && typeof p.cell === 'string') {
        const sheets = xModel.getSheets();
        if (sheets.hasByName(p.sheet)) {
          const sheet = sheets.getByName(p.sheet);
          ctrl.setActiveSheet(sheet);
          ctrl.select(sheet.getCellRangeByName(p.cell));
          restored = true;
        }
      } else if (isImpressDoc() && p && p.slide >= 1) {
        const pages = xModel.getDrawPages();
        if (p.slide <= pages.getCount()) { ctrl.setCurrentPage(pages.getByIndex(p.slide - 1)); restored = true; }
      }
    } catch (e) {}
    return { success: true, restored: restored };
  },
  slide_get_current() {
    if (!isImpressDoc()) return slideFail(NOT_PRESENTATION_MSG);
    try {
      const page = ctrl.getCurrentPage ? ctrl.getCurrentPage() : null;
      if (!page) return slideFail('取不到当前页');
      let n = NaN;
      try { n = Number(page.getPropertyValue('Number')); } catch (e) {}
      if (!(n >= 1)) {
        const i = locatePageIndex(page, {});
        if (i >= 0) n = i + 1;
      }
      if (!(n >= 1)) return slideFail('取不到当前页');
      return { success: true, slideNumber: n };
    } catch (e) { return slideFail(errStr(e)); }
  },
  // ==================== Calc 电子表格原语（sheet_*） ====================
  // 与 doc_* 平行的 xlsx 操作面。Calc 没有 Writer 的修订（redline）机制，写入
  // 即生效；安全网是 undo（Calc 的 UndoManager 同样可用）与后端文档检查点。
  // [表格·看] 工作表清单 + 每张表的已用区域。打开 xlsx 后的第一步。
  sheet_get_overview() {
    if (!isCalcDoc()) return { success: false, message: NOT_SPREADSHEET_MSG };
    const sheets = xModel.getSheets();
    let activeName = '';
    try { activeName = ctrl.getActiveSheet().getName(); } catch (e) {}
    const out = [];
    const n = Math.min(sheets.getCount(), 50);
    for (let i = 0; i < n; i++) {
      const s = sheets.getByIndex(i);
      const item = { index: i, name: s.getName(), active: s.getName() === activeName };
      try {
        const addr = usedRangeAddress(s);
        item.usedRange = sheetRangeName(addr);
        item.rows = addr.EndRow - addr.StartRow + 1;
        item.cols = addr.EndColumn - addr.StartColumn + 1;
      } catch (e) { item.usedRangeErr = errStr(e); }
      out.push(item);
    }
    return { success: true, sheetCount: sheets.getCount(), activeSheet: activeName, sheets: out };
  },
  // [表格·看] 读取区域单元格值。数值/公式结果返回 number（日期是序列数），公式串
  // 另列在 formulas。range 缺省 = 该表已用区域。超上限窗口化返回，提示分块读。
  // withFormat=true 另回 format（按行分组的格式摘要），供新增内容对齐既有格式。
  sheet_read_range(p) {
    const r0 = resolveSheet(p);
    if (r0.error) return { success: false, message: r0.error };
    const sheet = r0.sheet;
    let range;
    if (p && p.range) {
      range = sheetRange(sheet, p.range);
      if (!range) return { success: false, message: '无效的区域: ' + p.range + '（应为 A1 或 A1:D20 形式）' };
    } else {
      try { range = sheet.getCellRangeByName(sheetRangeName(usedRangeAddress(sheet))); }
      catch (e) { return { success: false, message: '读取已用区域失败: ' + errStr(e) }; }
    }
    const addr = range.getRangeAddress();
    const nRows = addr.EndRow - addr.StartRow + 1;
    const nCols = addr.EndColumn - addr.StartColumn + 1;
    const MAX_CELLS = 2000;
    const colCap = Math.min(nCols, 100);
    const rowCap = Math.min(nRows, Math.max(1, Math.floor(MAX_CELLS / colCap)));
    const rows = [];
    const formulas = [];
    const dateFmtCache = new Map();
    for (let r = 0; r < rowCap; r++) {
      const row = [];
      for (let c = 0; c < colCap; c++) {
        const cell = range.getCellByPosition(c, r);
        const v = readCellOut(cell);
        // 日期/时间格式的数值回显示文本（office-tier1）：只给序列号 45718 时模型会照念或算错日期
        row.push(typeof v === 'number' ? (sheetDateText(cell, dateFmtCache) ?? v) : v);
        try {
          if (enumEq(cell.getType(), css.table.CellContentType.FORMULA)) {
            formulas.push({ cell: colLetterOf(addr.StartColumn + c) + (addr.StartRow + r + 1), formula: normalizeFormula(cell.getFormula(), true) });
          }
        } catch (e) {}
      }
      rows.push(row);
    }
    const res = { success: true, sheet: sheet.getName(), range: sheetRangeName(addr), rows: rows };
    if (formulas.length) res.formulas = formulas;
    if (rowCap < nRows || colCap < nCols) {
      res.truncated = true;
      res.note = '区域超过上限（' + MAX_CELLS + ' 格），只返回前 ' + rowCap + ' 行 × ' + colCap + ' 列，请缩小 range 分块读取';
    }
    // withFormat：按「格式相同的连续行」分组给出每列与默认格式不同的关键项。表格天然
    // 是「表头一组 + 数据行一组」，分组后几十行数据只占一条，比逐格列省一个量级；
    // 不按整列压缩——表头与数据行同列格式必然不同，整列一致几乎不成立。
    if (p && p.withFormat) {
      const MAX_FMT_CELLS = 400;
      const fmtRows = Math.min(rowCap, Math.max(1, Math.floor(MAX_FMT_CELLS / colCap)));
      const def = sheetDefaultFormat();
      const groups = [];
      let prev = null;
      for (let r = 0; r < fmtRows; r++) {
        const absRow = addr.StartRow + r;
        const cols = {};
        for (let c = 0; c < colCap; c++) {
          const d = sheetFormatDiff(sheetRawFormat(range.getCellByPosition(c, r)), def);
          if (Object.keys(d).length) cols[colLetterOf(addr.StartColumn + c)] = d;
        }
        let heightPt = null;
        try {
          const rowObj = sheet.getRows().getByIndex(absRow);
          if (!rowObj.getPropertyValue('OptimalHeight')) heightPt = Math.round(Number(rowObj.getPropertyValue('Height')) * 72 / 2540 * 10) / 10;
        } catch (e) {}
        const key = JSON.stringify([cols, heightPt]);
        if (prev && prev.key === key && prev.last === absRow - 1) { prev.last = absRow; continue; }
        prev = { key: key, first: absRow, last: absRow, cols: cols, heightPt: heightPt };
        groups.push(prev);
      }
      res.format = groups
        .filter(function (g) { return Object.keys(g.cols).length || g.heightPt != null; })
        .map(function (g) {
          const o = { rows: g.first === g.last ? String(g.first + 1) : (g.first + 1) + '-' + (g.last + 1), cols: g.cols };
          if (g.heightPt != null) o.rowHeightPt = g.heightPt;
          return o;
        });
      res.formatNote = '按格式相同的连续行分组，每列只列与默认格式不同的项（键名同 sheet_format_cells 参数；borders 为 all/none 或 t/b/l/r 子集）；未列出的行或列即默认格式。';
      if (fmtRows < rowCap) {
        res.formatTruncated = true;
        res.formatNote += '格式只读了前 ' + fmtRows + ' 行（上限 ' + MAX_FMT_CELLS + ' 格），需要更多请缩小 range。';
      }
    }
    return res;
  },
  // [表格·写] 从 startCell 起按二维数组批量写入。number/数字样式字符串落数值，
  // '=' 开头落公式，其余落文本；null 跳过不动，'' 清空该格。写完选中写过的区域
  // 并回读首行做验证回路。追加到表格下方的空行沿用上一行格式（inheritFormat=false 关）。
  sheet_write_cells(p) {
    const r0 = resolveSheet(p);
    if (r0.error) return { success: false, message: r0.error };
    const sheet = r0.sheet;
    const rows = p && p.rows;
    if (!Array.isArray(rows) || !rows.length) return { success: false, message: 'sheet_write_cells requires {rows: any[][]}' };
    if (rows.length > 500) return { success: false, message: '一次最多写 500 行，请分批写入' };
    if (!p.startCell || !/^\$?[A-Za-z]+\$?[1-9]\d*$/.test(String(p.startCell))) return tableFail('SHEET_INVALID_START_CELL');
    for (const line of rows) {
      if (!Array.isArray(line) || !line.length || line.some(v => v != null && !['string', 'number', 'boolean'].includes(typeof v)) || line.some(v => typeof v === 'number' && !Number.isFinite(v))) return tableFail('SHEET_INVALID_ROWS');
    }
    const anchor = sheetRange(sheet, String(p.startCell));
    if (!anchor) return { success: false, message: '无效的起始单元格: ' + p.startCell };
    const a0 = anchor.getRangeAddress();
    let nCols = 1;
    for (let i = 0; i < rows.length; i++) if (Array.isArray(rows[i])) nCols = Math.max(nCols, rows[i].length);
    if (nCols > 100) return { success: false, message: '一次最多写 100 列，请分批写入' };
    try {
      if (a0.StartRow + rows.length > sheet.getRows().getCount() || a0.StartColumn + nCols > sheet.getColumns().getCount()) return tableFail('SHEET_RANGE_OUT_OF_BOUNDS');
    } catch (e) { return tableFail('SHEET_RANGE_CHECK_FAILED'); }
    if (sheet.isProtected()) {
      for (let r = 0; r < rows.length; r++) {
        for (let c = 0; c < rows[r].length; c++) {
          if (rows[r][c] != null && sheet.getCellByPosition(a0.StartColumn + c, a0.StartRow + r).getPropertyValue('CellProtection').IsLocked) return tableFail('SHEET_PROTECTED_CELL');
        }
      }
    }
    let written = 0;
    // 被覆盖的原有非空值（office-tier1）：回执里点名「A2 原来是 …」，模型写错格时能看出来并改回
    const overwrote = {};
    let overwroteCount = 0;
    for (let r = 0; r < rows.length && overwroteCount < 20; r++) {
      const line = Array.isArray(rows[r]) ? rows[r] : [rows[r]];
      for (let c = 0; c < line.length && overwroteCount < 20; c++) {
        if (line[c] == null) continue;
        try {
          const old = readCellOut(sheet.getCellByPosition(a0.StartColumn + c, a0.StartRow + r));
          if (old !== '' && String(old) !== String(line[c])) { overwrote[colLetterOf(a0.StartColumn + c) + (a0.StartRow + r + 1)] = old; overwroteCount++; }
        } catch (e) {}
      }
    }
    const formulaCells = []; // 写完统一验错：解析失败/求值出错的公式要报给 AI 自纠
    // 追加到表格下方时沿用上一行格式（dev-board#844，判定见 shouldInheritRowFormat）。
    // inheritFormat 缺省开，显式 false 才关。逐行判定、逐行级联：多行追加时第 2 行
    // 看的「上一行」就是刚写好的第 1 行。
    const inherit = !sheet.isProtected() && !(p && p.inheritFormat === false);
    const formatInherited = [];
    // 抄格式是一串属性写入：摘下修改监听器（每条写入一次 35ms 回调，见
    // suspendModifyListener），并把值和格式收进同一个撤销组——撤销一次，新行连同
    // 它的格式一起退掉，不留一行空着但带边框的格子。
    let um = null;
    try { um = xModel.getUndoManager(); um.enterUndoContext('写入单元格'); } catch (e) { um = null; }
    lockModel();
    try {
    for (let r = 0; r < rows.length; r++) {
      const line = Array.isArray(rows[r]) ? rows[r] : [rows[r]];
      const rowAbs = a0.StartRow + r;
      if (inherit && line.length) {
        const c0 = a0.StartColumn, c1 = a0.StartColumn + line.length - 1;
        if (sheetRowSpanEmpty(sheet, rowAbs, c0, c1) && shouldInheritRowFormat(sheet, rowAbs, c0, c1)) {
          for (let c = c0; c <= c1; c++) {
            try { copyCellFormat(sheet.getCellByPosition(c, rowAbs - 1), sheet.getCellByPosition(c, rowAbs)); } catch (e) {}
          }
          copyRowHeight(sheet, rowAbs - 1, rowAbs);
          formatInherited.push({ row: rowAbs + 1, from: rowAbs });
        }
      }
      for (let c = 0; c < line.length; c++) {
        const v = line[c];
        if (v == null) continue;
        const cell = sheet.getCellByPosition(a0.StartColumn + c, a0.StartRow + r);
        if (typeof v === 'number') cell.setValue(v);
        else if (typeof v === 'boolean') cell.setValue(v ? 1 : 0);
        else {
          const s = String(v);
          if (s.charAt(0) === '=') {
            cell.setFormula(normalizeFormula(s));
            formulaCells.push({ cell: cell, name: colLetterOf(a0.StartColumn + c) + (a0.StartRow + r + 1), input: s });
          }
          else {
            const typed = sheetTypedInput(s);
            if (typed.text != null) cell.setString(s);
            else {
              cell.setValue(typed.value);
              // 只在单元格还是「常规」格式时配格式：已有日期/金额格式的列保留用户自己的格式
              if (typed.format && sheetCellIsGeneral(cell)) setCellNumberFormat(cell, typed.format);
            }
          }
        }
        written++;
      }
    }
    } catch (e) {
      return { ...tableFail('SHEET_WRITE_PARTIAL'), cellsWritten: written, retryable: false, sheet: sheet.getName(), startCell: String(p.startCell) };
    } finally {
      unlockModel();
      if (um) { try { um.leaveUndoContext(); } catch (e) {} }
    }
    const formulaErrors = [];
    for (let i = 0; i < formulaCells.length && formulaErrors.length < 20; i++) {
      try {
        const err = formulaCells[i].cell.getError();
        if (err) formulaErrors.push({ cell: formulaCells[i].name, formula: formulaCells[i].input, errorCode: err, display: formulaCells[i].cell.getString() });
      } catch (e) {}
    }
    const wrote = sheetRangeName({
      StartColumn: a0.StartColumn, StartRow: a0.StartRow,
      EndColumn: a0.StartColumn + nCols - 1, EndRow: a0.StartRow + rows.length - 1,
    });
    try { ctrl.select(sheet.getCellRangeByName(wrote)); } catch (e) {} // 拟人：用户看到写入落点
    const firstRowAfterWrite = [];
    try {
      const vr = sheet.getCellRangeByName(wrote);
      for (let c = 0; c < Math.min(nCols, 10); c++) firstRowAfterWrite.push(readCellOut(vr.getCellByPosition(c, 0)));
    } catch (e) {}
    // 带地址的回读（office-tier1）：首行、末行与每个公式格的「地址=值」。弱模型常把「合计」标签写进目标列、
    // 公式被挤到右边一格；只给值列表看不出落点，有地址才能一眼对上「D10 应该是求和」。
    const cellsAfterWrite = {};
    try {
      const vr = sheet.getCellRangeByName(wrote);
      const put = (c, r) => { cellsAfterWrite[colLetterOf(a0.StartColumn + c) + (a0.StartRow + r + 1)] = readCellOut(vr.getCellByPosition(c, r)); };
      for (let c = 0; c < Math.min(nCols, 10); c++) put(c, 0);
      if (rows.length > 1) for (let c = 0; c < Math.min(nCols, 10); c++) put(c, rows.length - 1);
      for (let i = 0; i < Math.min(formulaCells.length, 20); i++) cellsAfterWrite[formulaCells[i].name] = readCellOut(formulaCells[i].cell);
    } catch (e) {}
    const res = { success: true, sheet: sheet.getName(), range: wrote, cellsWritten: written, firstRowAfterWrite: firstRowAfterWrite, cellsAfterWrite: cellsAfterWrite };
    if (overwroteCount) {
      res.overwrote = overwrote;
      res.overwroteNote = '这些格原有内容已被替换（左为地址、右为原值）；若不是用户要改的那一格，立刻把原值写回';
    }
    if (formatInherited.length) {
      res.formatInherited = formatInherited;
      res.formatNote = '新写入的行位于表格下方且原本为空，已沿用上一行的格式（字体/字号/对齐/数字格式/边框/底色/行高）；from 是被沿用的行号。不需要时传 inheritFormat=false。';
    }
    if (formulaErrors.length) {
      res.formulaErrors = formulaErrors;
      res.note = formulaErrors.length + ' 个公式出错（引擎为 LibreOffice 24.2：不支持 XLOOKUP 等新函数，用 VLOOKUP 或 INDEX+MATCH 改写；函数名必须是英文）。请修正后用 sheet_write_cells 重写这些单元格。';
    }
    return res;
  },
  // [表格·选] 选中一个区域（视图滚过去、选区亮出来——用户看得见 AI 在操作哪里）。
  sheet_select_range(p) {
    const r0 = resolveSheet(p);
    if (r0.error) return { success: false, message: r0.error };
    const range = sheetRange(r0.sheet, String(p.range || ''));
    if (!range) return { success: false, message: '无效的区域: ' + (p.range || '(空)') };
    try { ctrl.select(range); } catch (e) { return { success: false, message: '选中失败: ' + errStr(e) }; }
    const addr = range.getRangeAddress();
    let visibleRange = null;
    try {
      ctrl.setFirstVisibleRow(addr.StartRow);
      ctrl.setFirstVisibleColumn(addr.StartColumn);
      visibleRange = sheetRangeName(ctrl.getVisibleRange());
    } catch (_) { /* Selection remains valid even if the host cannot reveal it. */ }
    return {
      success: true, sheet: r0.sheet.getName(), range: sheetRangeName(addr), visibleRange,
      topLeftText: String(range.getCellByPosition(0, 0).getString() || ''),
    };
  },
  // [表格·格式] 区域格式：字体/字号/加粗/斜体/下划线/字色/底色/水平垂直对齐/
  // 自动换行/数字格式。CJK 走 Asian/Complex 姊妹属性（setCharProp）。
  sheet_format_cells(p) {
    const r0 = resolveSheet(p);
    if (r0.error) return { success: false, message: r0.error };
    if (r0.sheet.isProtected()) return tableFail('SHEET_PROTECTED_CELL');
    const rangeRef = (p && p.range) ? String(p.range) : activeCalcRangeName();
    const range = sheetRange(r0.sheet, rangeRef);
    if (!range) return { success: false, message: '无效的区域: ' + (p.range || '(空)') };
    const applied = {};
    if (p.bold != null) { setCharProp(range, 'CharWeight', p.bold ? css.awt.FontWeight.BOLD : css.awt.FontWeight.NORMAL); applied.bold = !!p.bold; }
    if (p.italic != null) { setCharProp(range, 'CharPosture', p.italic ? css.awt.FontSlant.ITALIC : css.awt.FontSlant.NONE); applied.italic = !!p.italic; }
    if (p.underline != null) { range.setPropertyValue('CharUnderline', p.underline ? css.awt.FontUnderline.SINGLE : css.awt.FontUnderline.NONE); applied.underline = !!p.underline; }
    if (p.strikeout != null) { range.setPropertyValue('CharStrikeout', p.strikeout ? css.awt.FontStrikeout.SINGLE : css.awt.FontStrikeout.NONE); applied.strikeout = !!p.strikeout; }
    if (p.fontSize != null) { setCharProp(range, 'CharHeight', Number(p.fontSize)); applied.fontSize = Number(p.fontSize); }
    if (p.fontName != null && String(p.fontName) !== '') { setCharProp(range, 'CharFontName', String(p.fontName)); applied.fontName = String(p.fontName); }
    // dev-board#2519：只设一种文字的字体（西文同时设复杂文种，同 Writer format_selection）。
    if (p.fontNameWestern != null && String(p.fontNameWestern) !== '') {
      range.setPropertyValue('CharFontName', String(p.fontNameWestern));
      try { range.setPropertyValue('CharFontNameComplex', String(p.fontNameWestern)); } catch (e) {}
      applied.fontNameWestern = String(p.fontNameWestern);
    }
    if (p.fontNameAsian != null && String(p.fontNameAsian) !== '') { range.setPropertyValue('CharFontNameAsian', String(p.fontNameAsian)); applied.fontNameAsian = String(p.fontNameAsian); }
    if (p.color != null) {
      const c = parseColor(p.color, { auto: -1 });
      if (c == null) return { success: false, message: 'bad color: ' + p.color + ' (use #RRGGBB or auto)' };
      setCalcFontColor(range, c); applied.color = String(p.color);
    }
    if (p.background != null) {
      const c = parseColor(p.background, { none: -1 });
      if (c == null) return { success: false, message: 'bad background: ' + p.background + ' (use #RRGGBB or none)' };
      range.setPropertyValue('CellBackColor', c); applied.background = String(p.background);
    }
    if (p.hAlign != null) {
      const m = { left: css.table.CellHoriJustify.LEFT, center: css.table.CellHoriJustify.CENTER, right: css.table.CellHoriJustify.RIGHT, standard: css.table.CellHoriJustify.STANDARD };
      const v = m[String(p.hAlign).toLowerCase()];
      if (v == null) return { success: false, message: 'bad hAlign: ' + p.hAlign + ' (left/center/right/standard)' };
      range.setPropertyValue('HoriJustify', v); applied.hAlign = String(p.hAlign);
    }
    if (p.vAlign != null) {
      // VertJustify 声明为 long（CellVertJustify2 常量 0..3）；个别引擎仍按
      // short 校验，失败退 shortAny（PR#107 的 short 型属性教训）。
      const m = { standard: 0, top: 1, center: 2, bottom: 3 };
      const v = m[String(p.vAlign).toLowerCase()];
      if (v == null) return { success: false, message: 'bad vAlign: ' + p.vAlign + ' (top/center/bottom/standard)' };
      try { range.setPropertyValue('VertJustify', v); }
      catch (e) { range.setPropertyValue('VertJustify', shortAny(v)); }
      applied.vAlign = String(p.vAlign);
    }
    if (p.wrap != null) { range.setPropertyValue('IsTextWrapped', !!p.wrap); applied.wrap = !!p.wrap; }
    if (p.numberFormat != null && String(p.numberFormat) !== '') {
      const fmt = String(p.numberFormat);
      try {
        const formats = xModel.getNumberFormats();
        const loc = new css.lang.Locale({ Language: '', Country: '', Variant: '' });
        let key = formats.queryKey(fmt, loc, false);
        if (key === -1) key = formats.addNew(fmt, loc);
        range.setPropertyValue('NumberFormat', key);
        applied.numberFormat = fmt;
      } catch (e) { return { success: false, message: '数字格式无效: ' + fmt + ' — ' + errStr(e) }; }
    }
    if (Object.keys(applied).length === 0) return { success: false, message: 'no format params given' };
    try { ctrl.select(range); } catch (e) {} // 拟人：让用户看到被格式化的区域
    return { success: true, sheet: r0.sheet.getName(), range: sheetRangeName(range.getRangeAddress()), applied: applied };
  },
  // [表格·格式] 区域边框。preset: all（内外全部）/ outer（仅外框，内线清除）/
  // none（全部清除）。同 Writer 表格走 TableBorder2（typedef 编组依赖 vendored
  // zeta.js 的 TYPEDEF 分支，见 zetajs 编组硬规则）。
  sheet_set_borders(p) {
    const r0 = resolveSheet(p);
    if (r0.error) return { success: false, message: r0.error };
    if (r0.sheet.isProtected()) return tableFail('SHEET_PROTECTED_CELL');
    const rangeRef = (p && p.range) ? String(p.range) : activeCalcRangeName();
    const range = sheetRange(r0.sheet, rangeRef);
    if (!range) return { success: false, message: '无效的区域: ' + (p.range || '(空)') };
    const preset = String(p.preset || 'all').toLowerCase();
    if (['all', 'outer', 'bottom', 'none'].indexOf(preset) === -1) return { success: false, message: 'bad preset: ' + preset + ' (all/outer/bottom/none)' };
    const widthPt = Number(p.widthPt) || 0.75;
    const widthMm = ptToMm100(widthPt);
    const color = p.color != null ? parseColor(p.color, { black: 0 }) : 0;
    if (color == null) return { success: false, message: 'bad color: ' + p.color + ' (use #RRGGBB)' };
    const solid = (css.table.BorderLineStyle && css.table.BorderLineStyle.SOLID != null) ? css.table.BorderLineStyle.SOLID : 0;
    const mk = function (on) {
      return new css.table.BorderLine2({
        Color: color, InnerLineWidth: 0, OuterLineWidth: 0, LineDistance: 0,
        LineStyle: solid, LineWidth: on ? widthMm : 0,
      });
    };
    const isBottomOnly = preset === 'bottom';
    const topL = mk(preset !== 'none' && !isBottomOnly);
    const bottomL = mk(preset !== 'none');
    const sideL = mk(preset !== 'none' && !isBottomOnly);
    const inner = mk(preset === 'all');
    const tb = new css.table.TableBorder2({
      TopLine: topL, BottomLine: bottomL, LeftLine: sideL, RightLine: sideL,
      HorizontalLine: inner, VerticalLine: inner,
      IsTopLineValid: true, IsBottomLineValid: true, IsLeftLineValid: true,
      IsRightLineValid: true, IsHorizontalLineValid: true, IsVerticalLineValid: true,
      Distance: 0, IsDistanceValid: false,
    });
    try { range.setPropertyValue('TableBorder2', tb); } catch (e) { return { success: false, message: '边框设置失败: ' + errStr(e) }; }
    return {
      success: true, sheet: r0.sheet.getName(), range: sheetRangeName(range.getRangeAddress()),
      preset: preset, widthPt: preset === 'none' ? 0 : widthPt,
    };
  },
  // [表格·格式] 行高列宽：作用于 range 覆盖到的整行/整列。autoFit* 优先于定值。
  sheet_set_row_col(p) {
    const r0 = resolveSheet(p);
    if (r0.error) return { success: false, message: r0.error };
    if (r0.sheet.isProtected()) return tableFail('SHEET_PROTECTED_CELL');
    const rangeRef = (p && p.range) ? String(p.range) : activeCalcRangeName();
    const range = sheetRange(r0.sheet, rangeRef);
    if (!range) return { success: false, message: '无效的区域: ' + (p.range || '(空)') };
    const applied = {};
    try {
      if (p.autoFitRows || p.rowHeightPt != null) {
        const rows = range.getRows();
        for (let i = 0; i < rows.getCount(); i++) {
          const row = rows.getByIndex(i);
          if (p.autoFitRows) row.setPropertyValue('OptimalHeight', true);
          else { row.setPropertyValue('OptimalHeight', false); row.setPropertyValue('Height', ptToMm100(p.rowHeightPt)); }
        }
        if (p.autoFitRows) applied.autoFitRows = true; else applied.rowHeightPt = Number(p.rowHeightPt);
      }
      if (p.autoFitCols || p.colWidthPt != null) {
        const cols = range.getColumns();
        for (let i = 0; i < cols.getCount(); i++) {
          const col = cols.getByIndex(i);
          if (p.autoFitCols) col.setPropertyValue('OptimalWidth', true);
          else col.setPropertyValue('Width', ptToMm100(p.colWidthPt));
        }
        if (p.autoFitCols) applied.autoFitCols = true; else applied.colWidthPt = Number(p.colWidthPt);
      }
    } catch (e) { return { success: false, message: '行高列宽设置失败: ' + errStr(e) }; }
    if (Object.keys(applied).length === 0) return { success: false, message: 'no params given (rowHeightPt/colWidthPt/autoFitRows/autoFitCols)' };
    return { success: true, sheet: r0.sheet.getName(), range: sheetRangeName(range.getRangeAddress()), applied: applied };
  },
  // [表格·结构] 工作表管理：add/rename/delete/move。add/move 的 position 是
  // 0 开始的目标位置；delete 拒绝删除最后一张表。操作后返回最新工作表清单。
  sheet_manage_sheets(p) {
    if (!isCalcDoc()) return { success: false, message: NOT_SPREADSHEET_MSG };
    const sheets = xModel.getSheets();
    const op = String((p && (p.op || p.action)) || '').toLowerCase();
    const name = p && p.name != null ? String(p.name).trim() : '';
    try {
      if (op === 'add') {
        if (!name) return { success: false, message: 'add 需要 {name}（新工作表名）' };
        if (sheets.hasByName(name)) return { success: false, message: '工作表已存在: ' + name };
        const pos = p.position != null ? Math.max(0, Math.min(Number(p.position), sheets.getCount())) : sheets.getCount();
        sheets.insertNewByName(name, pos);
        try { ctrl.setActiveSheet(sheets.getByName(name)); } catch (e) {}
      } else if (op === 'activate') {
        if (!name) return { success: false, message: 'activate 需要 {name}' };
        if (!sheets.hasByName(name)) return { success: false, message: '工作表不存在: ' + name };
        ctrl.setActiveSheet(sheets.getByName(name));
      } else if (op === 'rename') {
        const newName = p.newName != null ? String(p.newName).trim() : '';
        if (!name || !newName) return { success: false, message: 'rename 需要 {name, newName}' };
        if (!sheets.hasByName(name)) return { success: false, message: '工作表不存在: ' + name };
        if (sheets.hasByName(newName)) return { success: false, message: '目标名已存在: ' + newName };
        sheets.getByName(name).setName(newName);
      } else if (op === 'delete') {
        if (!name) return { success: false, message: 'delete 需要 {name}' };
        if (!sheets.hasByName(name)) return { success: false, message: '工作表不存在: ' + name };
        if (sheets.getCount() <= 1) return { success: false, message: '不能删除最后一张工作表' };
        sheets.removeByName(name);
      } else if (op === 'move') {
        if (!name) return { success: false, message: 'move 需要 {name}' };
        if (!sheets.hasByName(name)) return { success: false, message: '工作表不存在: ' + name };
        if (p.position == null) return { success: false, message: 'move 需要 {position}（0 开始的目标位置）' };
        sheets.moveByName(name, Math.max(0, Math.min(Number(p.position), sheets.getCount())));
      } else {
        return { success: false, message: 'bad op: ' + op + ' (add/rename/delete/move/activate)' };
      }
    } catch (e) { return { success: false, message: '工作表操作失败: ' + errStr(e) }; }
    const list = [];
    for (let i = 0; i < Math.min(sheets.getCount(), 50); i++) list.push(sheets.getByIndex(i).getName());
    return { success: true, op: op, sheets: list };
  },
  // [表格·结构] 插入/删除整行整列。op: insert_rows/delete_rows/insert_cols/
  // delete_cols；start 是 1 开始的行号或列标（'3' / 'B'）；count 默认 1。
  // 插入发生在 start 位置之前（即新行/列占据 start 的位置）。
  sheet_edit_rows_cols(p) {
    const r0 = resolveSheet(p);
    if (r0.error) return { success: false, message: r0.error };
    if (r0.sheet.isProtected()) return tableFail('SHEET_PROTECTED_CELL');
    const sheet = r0.sheet;
    const op = String((p && (p.op || p.action)) || '').toLowerCase();
    const count = Math.max(1, Math.min(Number(p && p.count) || 1, 100));
    const isRow = op === 'insert_rows' || op === 'delete_rows';
    const isCol = op === 'insert_cols' || op === 'delete_cols';
    if (!isRow && !isCol) return { success: false, message: 'bad op: ' + op + ' (insert_rows/delete_rows/insert_cols/delete_cols)' };
    let startRaw = p && p.start;
    if (startRaw == null || String(startRaw).trim() === '') {
      const selInfo = activeCalcSelection();
      const after = p && String(p.position || '').toLowerCase() === 'after';
      if (isRow) startRaw = String((selInfo.row || 0) + 1 + (after ? (selInfo.rowCount || 1) : 0));
      else startRaw = colLetterOf((selInfo.col || 0) + (after ? (selInfo.colCount || 1) : 0));
    }
    let idx;
    if (isRow) {
      idx = /^\d+$/.test(String(startRaw || '').trim()) ? Number(String(startRaw).trim()) - 1 : -1;
      if (idx < 0) return { success: false, message: '行号无效: ' + startRaw + '（1 开始的数字）' };
    } else {
      idx = colIndexOf(startRaw);
      if (idx < 0) return { success: false, message: '列标无效: ' + startRaw + "（如 'B' 或 1 开始的数字）" };
    }
    try {
      const coll = isRow ? sheet.getRows() : sheet.getColumns();
      if (op.indexOf('insert') === 0) coll.insertByIndex(idx, count);
      else coll.removeByIndex(idx, count);
    } catch (e) { return { success: false, message: '行列操作失败: ' + errStr(e) }; }
    return Object.assign({ success: true, op: op, start: String(startRaw), count: count, sheet: sheet.getName() }, sheetLayoutBrief(sheet),
      { note: '行号/列标已整体移动，后续操作以这里的新地址为准' });
  },
  // [表格·结构] 合并/取消合并单元格区域（XMergeable）。合并后内容以左上格为准。
  sheet_merge_cells(p) {
    const r0 = resolveSheet(p);
    if (r0.error) return { success: false, message: r0.error };
    if (r0.sheet.isProtected()) return tableFail('SHEET_PROTECTED_CELL');
    const rangeRef = (p && p.range) ? String(p.range) : activeCalcRangeName();
    const range = sheetRange(r0.sheet, rangeRef);
    if (!range) return { success: false, message: '无效的区域: ' + (p.range || '(空)') };
    const merge = p && p.action ? String(p.action).toLowerCase() !== 'unmerge' : (!p || p.merge !== false);
    try { range.merge(merge); } catch (e) { return { success: false, message: '合并操作失败: ' + errStr(e) }; }
    try { ctrl.select(range); } catch (e) {}
    // 验证回路：XMergeable.getIsMerged() 读回实际状态（'IsMerged' 属性不存在）
    let isMerged = merge;
    try { isMerged = !!range.getIsMerged(); } catch (e) {}
    return { success: true, range: sheetRangeName(range.getRangeAddress()), merged: isMerged };
  },
  // [表格·结构] 区域排序。byColumn 是列标（'B'，须在区域内），ascending 默认
  // true，hasHeader 默认 true（首行不参与排序）。
  // Native Calc sorting preserves row formats and relocates formula references.
  // XSortable's TableSortField sequence is not bound in this WASM build; use the
  // equivalent scalar UNO dispatch contract (sc/sdi/scalc.sdi: DataSort).
  sheet_sort_range(p) {
    const r0 = resolveSheet(p);
    if (r0.error) return { success: false, message: r0.error };
    if (r0.sheet.isProtected()) return tableFail('SHEET_PROTECTED_CELL');
    let range;
    if (p && p.range) {
      range = sheetRange(r0.sheet, String(p.range));
      if (!range) return { success: false, message: '无效的区域: ' + (p.range || '(空)') };
    } else {
      const activeRef = activeCalcRangeName();
      if (activeRef && activeRef.indexOf(':') >= 0) range = sheetRange(r0.sheet, activeRef);
      if (!range) {
        try { range = r0.sheet.getCellRangeByName(sheetRangeName(usedRangeAddress(r0.sheet))); }
        catch (e) { return { success: false, message: '无效的区域: ' + (p && p.range || '(空)') }; }
      }
    }
    const addr = range.getRangeAddress();
    const nRows = addr.EndRow - addr.StartRow + 1;
    const nCols = addr.EndColumn - addr.StartColumn + 1;
    if (nRows * nCols > 5000) return { success: false, message: '排序区域过大（上限 5000 格），请缩小范围' };
    const byCol = p.byColumn != null ? colIndexOf(p.byColumn) : addr.StartColumn;
    if (byCol < addr.StartColumn || byCol > addr.EndColumn) {
      return { success: false, message: '排序列 ' + p.byColumn + ' 不在区域 ' + sheetRangeName(addr) + ' 内' };
    }
    const asc = p.ascending !== false;
    const headerOfs = p.hasHeader !== false ? 1 : 0;
    const keyOfs = byCol - addr.StartColumn;
    // A one-row selection has nothing to sort. Dispatching a single cell would
    // let Calc expand it to the surrounding data region.
    if (nRows <= 1) return { success: true, range: sheetRangeName(addr), byColumn: colLetterOf(byCol), ascending: asc, sortedSample: [] };
    try {
      // Expand the target once to catch a merged anchor outside its boundaries.
      const cursor = r0.sheet.createCursorByRange(range);
      cursor.collapseToMergedArea();
      const expanded = cursor.getRangeAddress();
      if (expanded.StartRow !== addr.StartRow || expanded.EndRow !== addr.EndRow
          || expanded.StartColumn !== addr.StartColumn || expanded.EndColumn !== addr.EndColumn) return tableFail('SHEET_SORT_MERGED_RANGE');
      if (range.getIsMerged()) return tableFail('SHEET_SORT_MERGED_RANGE');
      ctrl.setActiveSheet(r0.sheet);
      ctrl.select(range);
      const dispatcher = context.getServiceManager().createInstanceWithContext('com.sun.star.frame.DispatchHelper', context);
      dispatcher.executeDispatch(ctrl.getFrame(), '.uno:DataSort', '', 0, [
        mkProp('ByRows', true), mkProp('HasHeader', headerOfs === 1),
        mkProp('CaseSensitive', false), mkProp('NaturalSort', false),
        mkProp('IncludeAttribs', true), mkProp('IncludeComments', true), mkProp('IncludeImages', true),
        mkProp('UserDefIndex', new zetajs.Any(zetajs.type.unsigned_short, 0)),
        mkProp('Col1', new zetajs.Any(zetajs.type.long, byCol + 1)), mkProp('Ascending1', asc),
        mkProp('Col2', new zetajs.Any(zetajs.type.long, 0)), mkProp('Col3', new zetajs.Any(zetajs.type.long, 0))
      ]);
    } catch (e) { return { success: false, error: 'SHEET_SORT_FAILED', message: 'SHEET_SORT_FAILED', detail: errStr(e) }; }

    try { ctrl.select(range); } catch (e) {}
    // 验证回路：回读排序列前几个值
    const sample = [];
    try {
      for (let r = headerOfs; r < Math.min(nRows, headerOfs + 5); r++) {
        sample.push(readCellOut(range.getCellByPosition(keyOfs, r)));
      }
    } catch (e) {}
    return { success: true, range: sheetRangeName(addr), byColumn: colLetterOf(byCol), ascending: asc, sortedSample: sample };
  },
  // [表格·结构] 自动筛选开关。经命名数据库区域（DatabaseRanges）实现——确定性
  // 的 set 语义，比 .uno:DataFilterAutoFilter 的 toggle 可靠。range 缺省 = 已用区域。
  sheet_set_autofilter(p) {
    const r0 = resolveSheet(p);
    if (r0.error) return { success: false, message: r0.error };
    if (r0.sheet.isProtected()) return tableFail('SHEET_PROTECTED_CELL');
    const sheet = r0.sheet;
    let addr;
    if (p.range) {
      const range = sheetRange(sheet, p.range);
      if (!range) return { success: false, message: '无效的区域: ' + p.range };
      addr = range.getRangeAddress();
    } else {
      try { addr = usedRangeAddress(sheet); } catch (e) { return { success: false, message: '读取已用区域失败: ' + errStr(e) }; }
    }
    const enabled = p.enabled !== false;
    const dbName = '__awd_af_' + addr.Sheet;
    try {
      const dbs = xModel.getPropertyValue('DatabaseRanges');
      if (dbs.hasByName(dbName)) {
        try { dbs.getByName(dbName).setPropertyValue('AutoFilter', false); } catch (e) {}
        dbs.removeByName(dbName);
      }
      if (enabled) {
        dbs.addNewByName(dbName, addr);
        dbs.getByName(dbName).setPropertyValue('AutoFilter', true);
      }
    } catch (e) { return { success: false, message: '筛选设置失败: ' + errStr(e) }; }
    return { success: true, range: sheetRangeName(addr), autoFilter: enabled };
  },
  // [表格·结构] 冻结窗格（XViewFreezable）：冻结前 rows 行 / cols 列；0,0 取消。
  sheet_freeze_panes(p) {
    const r0 = resolveSheet(p);
    if (r0.error) return { success: false, message: r0.error };
    const rows = Math.max(0, Number(p.rows) || 0);
    const cols = Math.max(0, Number(p.cols) || 0);
    try {
      // 取消必须走 splitAtPosition(0,0)：freezeAtPosition(0,0) 在引擎里仍算
      // 冻结态（hasFrozenPanes 保持 true，组 19 真机实证）。
      if (rows === 0 && cols === 0) ctrl.splitAtPosition(0, 0);
      else ctrl.freezeAtPosition(cols, rows);
    } catch (e) { return { success: false, message: '冻结窗格失败: ' + errStr(e) }; }
    let frozen = null;
    try { frozen = ctrl.hasFrozenPanes(); } catch (e) {}
    return { success: true, rows: rows, cols: cols, hasFrozenPanes: frozen };
  },
  // [表格·结构] 条件格式：满足条件的单元格套指定外观（底色/字色/加粗）。
  // rule: greater/greaterEqual/less/lessEqual/equal/notEqual/between/notBetween/
  // formula；clear=true 清除区域的全部条件格式。命中外观落在自建 CellStyle 上
  //（__awd_cf_N），set 语义：每次调用替换该区域现有条件格式（确定性优先）。
  sheet_conditional_format(p) {
    const r0 = resolveSheet(p);
    if (r0.error) return { success: false, message: r0.error };
    if (r0.sheet.isProtected()) return tableFail('SHEET_PROTECTED_CELL');
    const rangeRef = (p && p.range) ? String(p.range) : activeCalcRangeName();
    const range = sheetRange(r0.sheet, rangeRef);
    if (!range) return { success: false, message: '无效的区域: ' + (p.range || '(空)') };
    if (p && p.clear) {
      try {
        const cf0 = range.getPropertyValue('ConditionalFormat');
        cf0.clear();
        range.setPropertyValue('ConditionalFormat', cf0);
      } catch (e) { return { success: false, message: '清除条件格式失败: ' + errStr(e) }; }
      return { success: true, range: sheetRangeName(range.getRangeAddress()), cleared: true };
    }
    const OPS = {
      greater: 'GREATER', '>': 'GREATER', greaterequal: 'GREATER_EQUAL', '>=': 'GREATER_EQUAL',
      less: 'LESS', '<': 'LESS', lessequal: 'LESS_EQUAL', '<=': 'LESS_EQUAL',
      equal: 'EQUAL', '=': 'EQUAL', '==': 'EQUAL', notequal: 'NOT_EQUAL', '!=': 'NOT_EQUAL',
      between: 'BETWEEN', notbetween: 'NOT_BETWEEN', formula: 'FORMULA',
    };
    const ruleRaw = (p && (p.rule != null ? p.rule : p.operator)) || '';
    const opKey = OPS[String(ruleRaw).toLowerCase().replace(/[_-]/g, '')];
    if (!opKey) return { success: false, message: 'bad rule: ' + ruleRaw + ' (greater/greaterEqual/less/lessEqual/equal/notEqual/between/notBetween/formula)' };
    if (p.value1 == null || String(p.value1) === '') return { success: false, message: '条件格式需要 value1（数值或公式）' };
    if ((opKey === 'BETWEEN' || opKey === 'NOT_BETWEEN') && (p.value2 == null || String(p.value2) === '')) {
      return { success: false, message: 'between/notBetween 需要 value2' };
    }
    const bgIn = p.background != null ? p.background : p.bgColor;
    const fgIn = p.color != null ? p.color : p.fontColor;
    // 命中外观 = 一个专用 CellStyle（条件格式只认样式名，不收散属性）
    let styleName;
    try {
      const styles = xModel.getStyleFamilies().getByName('CellStyles');
      do { styleName = '__awd_cf_' + (++cfStyleSeq); } while (styles.hasByName(styleName));
      const style = xModel.createInstance('com.sun.star.style.CellStyle');
      styles.insertByName(styleName, style);
      if (bgIn != null) {
        const c = parseColor(bgIn, { none: -1 });
        if (c == null) return { success: false, message: 'bad background: ' + bgIn };
        style.setPropertyValue('CellBackColor', c);
      }
      if (fgIn != null) {
        const c = parseColor(fgIn, { auto: -1 });
        if (c == null) return { success: false, message: 'bad color: ' + fgIn };
        setCharColor(style, c);
      }
      if (p.bold) style.setPropertyValue('CharWeight', css.awt.FontWeight.BOLD);
      if (bgIn == null && fgIn == null && !p.bold) {
        return { success: false, message: '条件格式需要至少一项外观（background/color/bold）' };
      }
    } catch (e) { return { success: false, message: '条件格式样式创建失败: ' + errStr(e) }; }
    try {
      const cf = range.getPropertyValue('ConditionalFormat');
      cf.clear();
      const entry = [
        mkProp('Operator', css.sheet.ConditionOperator[opKey]),
        mkProp('Formula1', normalizeFormula(String(p.value1))),
        mkProp('StyleName', styleName),
      ];
      if (p.value2 != null && String(p.value2) !== '') entry.push(mkProp('Formula2', normalizeFormula(String(p.value2))));
      cf.addNew(entry);
      range.setPropertyValue('ConditionalFormat', cf);
      const readBack = range.getPropertyValue('ConditionalFormat');
      return {
        success: true, range: sheetRangeName(range.getRangeAddress()),
        rule: String(ruleRaw), entries: readBack.getCount(), styleName: styleName,
      };
    } catch (e) { return { success: false, message: '条件格式设置失败: ' + errStr(e) }; }
  },
  // ---- [Calc 二期] 批注 / 数据验证 / 图表 / 搜索 / 命名区域 / 保护 / 分组 / 透视表 ----
  // 文档能力矩阵（4.2 节）Excel 待办：此前 sheet_* 对这批能力零支持。
  // [表格·批注] 单元格批注（XSheetAnnotations）。Calc 批注没有 Word 那种线程
  // 回复/解决态概念——本组只做增/查/删三件事，不做 reply/resolve，工具描述里
  // 已向模型说明这条与 Word 批注的差异。
  sheet_add_comment(p) {
    const r0 = resolveSheet(p);
    if (r0.error) return tableFail(r0.error);
    if (r0.sheet.isProtected()) return tableFail('SHEET_PROTECTED_CELL');
    const sheet = r0.sheet;
    const cellStr = p && p.cell ? String(p.cell).trim() : '';
    const text = p && p.text != null ? String(p.text) : '';
    if (!cellStr) return tableFail('sheet_add_comment requires {cell}（如 "B2"）');
    if (!text) return tableFail('sheet_add_comment requires {text}');
    const cellRange = sheetRange(sheet, cellStr);
    if (!cellRange) return tableFail('无效的单元格: ' + cellStr);
    const addr = cellRange.getRangeAddress();
    let annotations;
    try { annotations = sheet.getAnnotations(); } catch (e) { return tableFail('获取批注集合失败: ' + errStr(e)); }
    let anno;
    try {
      anno = annotations.insertNew(
        new css.table.CellAddress({ Sheet: addr.Sheet, Column: addr.StartColumn, Row: addr.StartRow }), text);
    } catch (e) { return tableFail('新建批注失败: ' + errStr(e)); }
    let author = '', date = '';
    try { author = String(anno.getAuthor() || ''); } catch (e) {}
    try { date = String(anno.getDate() || ''); } catch (e) {}
    try { ctrl.select(cellRange); } catch (e) {}
    return {
      success: true, cell: colLetterOf(addr.StartColumn) + (addr.StartRow + 1),
      sheet: sheet.getName(), author: author, date: date, text: text,
    };
  },
  sheet_get_comments(p) {
    const r0 = resolveSheet(p);
    if (r0.error) return tableFail(r0.error);
    const sheet = r0.sheet;
    let annotations;
    try { annotations = sheet.getAnnotations(); } catch (e) { return tableFail('获取批注集合失败: ' + errStr(e)); }
    const out = [];
    try {
      const n = annotations.getCount();
      for (let i = 0; i < n; i++) {
        const anno = annotations.getByIndex(i);
        const pos = anno.getPosition();
        const item = { index: i, cell: colLetterOf(pos.Column) + (pos.Row + 1) };
        try { item.author = String(anno.getAuthor() || ''); } catch (e) {}
        try { item.date = String(anno.getDate() || ''); } catch (e) {}
        try {
          // Imported XLSX notes keep lazy caption text until the annotation shape is materialized.
          let text = String(anno.getString() || '');
          if (!text) text = String(anno.getAnnotationShape().getString() || '');
          item.text = text.slice(0, 500);
          item.textLength = text.length;
          item.textTruncated = text.length > item.text.length;
        } catch (e) { item.textUnavailable = true; }
        out.push(item);
      }
    } catch (e) { return tableFail(errStr(e)); }
    return { success: true, sheet: sheet.getName(), count: out.length, comments: out };
  },
  sheet_delete_comment(p) {
    const r0 = resolveSheet(p);
    if (r0.error) return tableFail(r0.error);
    if (r0.sheet.isProtected()) return tableFail('SHEET_PROTECTED_CELL');
    const sheet = r0.sheet;
    const cellStr = p && p.cell ? String(p.cell).trim() : '';
    if (!cellStr) return tableFail('sheet_delete_comment requires {cell}（如 "B2"）');
    const cellRange = sheetRange(sheet, cellStr);
    if (!cellRange) return tableFail('无效的单元格: ' + cellStr);
    const addr = cellRange.getRangeAddress();
    let annotations;
    try { annotations = sheet.getAnnotations(); } catch (e) { return tableFail('获取批注集合失败: ' + errStr(e)); }
    let idx = -1;
    try {
      const n = annotations.getCount();
      for (let i = 0; i < n; i++) {
        const pos = annotations.getByIndex(i).getPosition();
        if (pos.Column === addr.StartColumn && pos.Row === addr.StartRow) { idx = i; break; }
      }
    } catch (e) { return tableFail(errStr(e)); }
    if (idx < 0) return tableFail('单元格 ' + cellStr + ' 没有批注');
    try { annotations.removeByIndex(idx); } catch (e) { return tableFail('删除批注失败: ' + errStr(e)); }
    return { success: true, cell: colLetterOf(addr.StartColumn) + (addr.StartRow + 1), sheet: sheet.getName() };
  },
  // [表格·结构] 数据验证（TableValidation）。range 的 'Validation' 属性是一个
  // 属性集对象，改完必须整体 setPropertyValue 回 range 才生效（读出来改、不能
  // 就地改）。list 类型 value1 是逗号分隔候选值，落成带引号的 Calc 显式列表公式
  // （"a";"b";"c"）；wholeNumber/decimal/date/time/textLength 需要 operator +
  // value1（between/notBetween 再加 value2）；custom 的 value1 是校验公式本身。
  // clear=true 清除数据验证（Type 置回 ANY），忽略其他参数。
  sheet_set_data_validation(p) {
    const r0 = resolveSheet(p);
    if (r0.error) return tableFail(r0.error);
    if (r0.sheet.isProtected()) return tableFail('SHEET_PROTECTED_CELL');
    const rangeRef = (p && p.range) ? String(p.range) : activeCalcRangeName();
    const range = sheetRange(r0.sheet, rangeRef);
    if (!range) return tableFail('无效的区域: ' + (p.range || '(空)'));
    const rawType = String((p && p.type) || '').toLowerCase().replace(/[_-]/g, '');
    if ((p && p.clear) || rawType === 'any' || rawType === 'clear') {
      try {
        const v0 = range.getPropertyValue('Validation');
        v0.setPropertyValue('Type', css.sheet.ValidationType.ANY);
        range.setPropertyValue('Validation', v0);
      } catch (e) { return tableFail('清除数据验证失败: ' + errStr(e)); }
      return { success: true, range: sheetRangeName(range.getRangeAddress()), cleared: true };
    }
    const TYPE_MAP = { list: 'LIST', wholenumber: 'WHOLE', whole: 'WHOLE', decimal: 'DECIMAL', date: 'DATE', time: 'TIME', textlength: 'TEXT_LEN', custom: 'CUSTOM' };
    const typeKey = TYPE_MAP[rawType];
    if (!typeKey) return tableFail('bad type: ' + (p && p.type) + ' (list/wholeNumber/decimal/date/time/textLength/custom)');
    const OP_MAP = { greater: 'GREATER', greaterequal: 'GREATER_EQUAL', less: 'LESS', lessequal: 'LESS_EQUAL', equal: 'EQUAL', notequal: 'NOT_EQUAL', between: 'BETWEEN', notbetween: 'NOT_BETWEEN' };
    let formula1 = '', formula2 = '', operatorKey = null;
    if (typeKey === 'LIST') {
      const listRaw = (p && p.value1 != null) ? String(p.value1) : (Array.isArray(p && p.list) ? p.list.join(',') : String((p && p.list) || ''));
      const items = listRaw.split(',').map(function (s) { return s.trim(); }).filter(function (s) { return s !== ''; });
      if (!items.length) return tableFail('list 类型的 value1 需要逗号分隔的候选值，如 "合规,不合规,待核查"');
      formula1 = items.map(function (v) { return '"' + v.replace(/"/g, '""') + '"'; }).join(';');
    } else if (typeKey === 'CUSTOM') {
      formula1 = (p && p.value1 != null) ? String(p.value1) : '';
      if (!formula1) return tableFail('custom 类型的 value1 需要一个返回布尔值的校验公式');
      formula1 = normalizeFormula(formula1);
    } else {
      const opRaw = (p && p.operator) ? String(p.operator) : ((p && p.min != null && p.max != null) ? 'between' : '');
      operatorKey = OP_MAP[opRaw.toLowerCase().replace(/[_-]/g, '')];
      if (!operatorKey) return tableFail('bad operator: ' + (p && p.operator) + ' (greater/greaterEqual/less/lessEqual/equal/notEqual/between/notBetween)');
      const v1Raw = (p && p.value1 != null && String(p.value1) !== '') ? p.value1 : (p && p.min);
      const v2Raw = (p && p.value2 != null && String(p.value2) !== '') ? p.value2 : (p && p.max);
      if (v1Raw == null || String(v1Raw) === '') return tableFail(typeKey + ' 类型需要 value1');
      formula1 = normalizeFormula(String(v1Raw));
      if (operatorKey === 'BETWEEN' || operatorKey === 'NOT_BETWEEN') {
        if (v2Raw == null || String(v2Raw) === '') return tableFail('between/notBetween 需要 value2');
        formula2 = normalizeFormula(String(v2Raw));
      }
    }
    try {
      const v = range.getPropertyValue('Validation');
      v.setPropertyValue('Type', css.sheet.ValidationType[typeKey]);
      if (operatorKey) v.setOperator(css.sheet.ConditionOperator[operatorKey]);
      v.setFormula1(formula1);
      v.setFormula2(formula2);
      v.setPropertyValue('IgnoreBlankCells', (p && p.allowBlank) !== false);
      if (p && p.showInputMessage) {
        v.setPropertyValue('ShowInputMessage', true);
        if (p.inputTitle != null) v.setPropertyValue('InputTitle', String(p.inputTitle));
        if (p.inputMessage != null) v.setPropertyValue('InputMessage', String(p.inputMessage));
      }
      if (p && p.errorMessage != null && String(p.errorMessage) !== '') {
        v.setPropertyValue('ShowErrorMessage', true);
        v.setPropertyValue('ErrorAlertStyle', css.sheet.ValidationAlertStyle.STOP);
        if (p.errorTitle != null) v.setPropertyValue('ErrorTitle', String(p.errorTitle));
        v.setPropertyValue('ErrorMessage', String(p.errorMessage));
      }
      range.setPropertyValue('Validation', v);
    } catch (e) { return tableFail('设置数据验证失败: ' + errStr(e)); }
    const res = { success: true, range: sheetRangeName(range.getRangeAddress()), type: String(p.type).toLowerCase(), formula1: formula1 };
    if (formula2) res.formula2 = formula2;
    return res;
  },
  // [表格·结构] 图表（XTableCharts）。起步做「建图表 + 选类型 + 标题」三件事：
  // 数据区域整体作为图表数据源，类型 column/bar/line/pie（column/bar 同用
  // BarDiagram，靠 Vertical 属性区分方向），标题经 HasMainTitle+Title 设置。
  // 复杂配置（多数据系列自定义、坐标轴样式等）不支持。放置位置固定在数据区域
  // 右侧一列，默认尺寸约 14cm×9cm——不接受自定义位置/尺寸参数，保持起步简单。
  // AI 插图进表格（dev-board#1984）：定位到 sheet/cell 后复用 insert_image 的 Calc 分支
  // （与工具栏「插入 › 图片」同一条路），图片左上角落在该单元格并锚定其上。
  sheet_add_image(p) {
    const r0 = resolveSheet(p);
    if (r0.error) return tableFail(r0.error);
    if (p && p.cell != null && String(p.cell).trim() !== '') {
      const ref = parseCellRef(p.cell);
      if (!ref) return tableFail('SHEET_INVALID_CELL');
      try { ctrl.select(r0.sheet.getCellByPosition(ref.col, ref.row)); } catch (e) { return tableFail('SHEET_INVALID_CELL'); }
    }
    const res = EXEC.insert_image(p);
    if (!res || res.success !== true) return tableFail((res && res.message) || 'insert_image failed');
    return res;
  },
  sheet_add_chart(p) {
    const r0 = resolveSheet(p);
    if (r0.error) return tableFail(r0.error);
    if (r0.sheet.isProtected()) return tableFail('SHEET_PROTECTED_CELL');
    const sheet = r0.sheet;
    // 'A1:A7,D1:D7'：逗号分开的多块区域，第一块是分类标签、其余是数据（只画某一列时用，O7 实测）。
    // 单块区域时首列当分类标签——只有一列就没有可画的数据（导出的图表没有系列），所以单列不当标签。
    const parts = String((p && p.range) || '').split(',').map(x => x.trim()).filter(Boolean);
    const addrs = [];
    for (const part of parts) {
      const rg = sheetRange(sheet, part);
      if (!rg) return tableFail('无效的数据区域: ' + part);
      addrs.push(rg.getRangeAddress());
    }
    if (!addrs.length) return tableFail('无效的数据区域: ' + ((p && p.range) || '(空)'));
    const addr = addrs[0];
    const rowHeaders = addrs.length > 1 || addr.EndColumn > addr.StartColumn;
    const TYPE_MAP = { column: { cls: 'Bar', vertical: false }, bar: { cls: 'Bar', vertical: true }, line: { cls: 'Line' }, pie: { cls: 'Pie' } };
    const chartTypeRaw = (p && (p.chartType != null ? p.chartType : p.type)) || 'column';
    const typeInfo = TYPE_MAP[String(chartTypeRaw).toLowerCase()];
    if (!typeInfo) return tableFail('bad chartType: ' + chartTypeRaw + ' (column/bar/line/pie)');
    let charts;
    try { charts = sheet.getCharts(); } catch (e) { return tableFail('获取图表集合失败: ' + errStr(e)); }
    const name = (p && p.name != null && String(p.name).trim()) ? String(p.name).trim() : ('Chart_' + Date.now());
    if (charts.hasByName(name)) return tableFail('图表已存在: ' + name);
    let rect;
    try {
      const anchorCol = Math.min(Math.max(...addrs.map(a => a.EndColumn)) + 2, 1023);
      const anchorCell = sheet.getCellByPosition(anchorCol, addr.StartRow);
      const pos = anchorCell.getPropertyValue('Position');
      rect = new css.awt.Rectangle({ X: pos.X, Y: pos.Y, Width: ptToMm100(400), Height: ptToMm100(250) });
    } catch (e) { return tableFail('计算图表放置位置失败: ' + errStr(e)); }
    try {
      charts.addNewByName(name, rect, addrs, true, rowHeaders);
    } catch (e) { return tableFail('创建图表失败: ' + errStr(e)); }
    const note = [];
    try {
      const embedded = charts.getByName(name).getEmbeddedObject();
      const diagram = embedded.createInstance('com.sun.star.chart.' + typeInfo.cls + 'Diagram');
      embedded.setDiagram(diagram);
      if (typeInfo.cls === 'Bar') {
        try { diagram.setPropertyValue('Vertical', !!typeInfo.vertical); } catch (e) { note.push('图表方向设置失败'); }
      }
      if (p && p.title) {
        try {
          embedded.setPropertyValue('HasMainTitle', true);
          embedded.getTitle().setPropertyValue('String', String(p.title));
        } catch (e) { note.push('标题设置失败'); }
      }
    } catch (e) { note.push('图表类型/标题设置失败: ' + errStr(e)); }
    const res = {
      success: true, name: name, chartType: String(chartTypeRaw).toLowerCase(),
      range: addrs.map(sheetRangeName).join(','), sheet: sheet.getName(),
    };
    if (p && p.title) res.title = String(p.title);
    if (note.length) return { ...res, ...tableFail('SHEET_CHART_PARTIAL'), created: true, retryable: false };
    return res;
  },
  // [表格·看] Excel 专用查找：遍历区域（缺省=已用区域）逐格比对字符串，不区分
  // 值来源（文本/数值/公式结果）。上限 50 条命中、20000 格扫描（超限要求缩小
  // range）。与 doc_find_text 分开——那是 Writer 专属，本原语只认 Calc 文档。
  sheet_search(p) {
    const r0 = resolveSheet(p);
    if (r0.error) return tableFail(r0.error);
    const sheet = r0.sheet;
    const queryRaw = p && (p.query != null ? p.query : p.keyword);
    const query = queryRaw != null ? String(queryRaw) : '';
    if (!query) return tableFail('sheet_search requires {query}');
    const matchCase = !!(p && p.matchCase);
    let addr;
    try {
      const range = (p && p.range) ? sheetRange(sheet, p.range) : null;
      if (p && p.range && !range) return tableFail('SHEET_INVALID_RANGE');
      addr = range ? range.getRangeAddress() : usedRangeAddress(sheet);
    } catch (e) { return tableFail('读取搜索区域失败: ' + errStr(e)); }
    const nRows = addr.EndRow - addr.StartRow + 1;
    const nCols = addr.EndColumn - addr.StartColumn + 1;
    const MAX_SCAN = 20000;
    if (nRows * nCols > MAX_SCAN) return tableFail('搜索区域过大（上限 ' + MAX_SCAN + ' 格），请缩小 range');
    const needle = matchCase ? query : query.toLowerCase();
    const hits = [];
    for (let r = 0; r < nRows && hits.length < 50; r++) {
      for (let c = 0; c < nCols && hits.length < 50; c++) {
        const cell = sheet.getCellByPosition(addr.StartColumn + c, addr.StartRow + r);
        const val = readCellOut(cell);
        const s = val == null ? '' : String(val);
        const hay = matchCase ? s : s.toLowerCase();
        if (hay.indexOf(needle) !== -1) {
          hits.push({ cell: colLetterOf(addr.StartColumn + c) + (addr.StartRow + r + 1), value: val });
        }
      }
    }
    return {
      success: true, sheet: sheet.getName(), range: sheetRangeName(addr), query: query,
      count: hits.length, hits: hits, truncated: hits.length >= 50,
    };
  },
  // [表格·写] Excel 专用查找替换（dev-board#804）。与 sheet_search 共用扫描循环，
  // 命中后**只重写那一格**——区别于 sheet_write_cells 的矩形整块回写（散点命中用它
  // 会把区域内不该动的格子一起覆盖掉，属于静默数据错误）。
  //
  // 只动纯文本格（CellContentType.TEXT）。公式格与数值格即使显示出来的字符串命中也
  // 跳过：对公式格 setString 会把公式本身毁掉，对数值格会把数字变成文本（"2500.5"
  // 里含 "50" 这种误伤在数字面上极其常见）。跳过多少格在返回值里如实交代，让模型
  // 知道「没替的那些不是漏了，是本原语做不到」。
  //
  // Calc 没有修订机制，写入即生效——安全网是 doc_undo 与文档检查点（工具描述里已
  // 对模型讲明）。
  sheet_find_replace(p) {
    const r0 = resolveSheet(p);
    if (r0.error) return tableFail(r0.error);
    if (r0.sheet.isProtected()) return tableFail('SHEET_PROTECTED_CELL');
    const sheet = r0.sheet;
    const find = (p && p.find != null) ? String(p.find) : '';
    if (!find) return tableFail('sheet_find_replace requires {find}');
    // 省略 replace 不等于「替换成空串」——后端已拦一道，worker 这道是给宿主直调留的。
    if (!p || p.replace == null) return tableFail('sheet_find_replace requires {replace}（要删除命中文本请显式传空字符串）');
    const replace = String(p.replace);
    if (find === replace) return tableFail('find 与 replace 相同，这次替换不会改变任何内容');
    const matchCase = !!(p && p.matchCase);
    const wholeCell = !!(p && p.wholeCell);
    const MAX_REPLACEMENTS = 2000; // 与后端 DocumentEditTools.MAX_SHEET_REPLACEMENTS 同值
    let cap = MAX_REPLACEMENTS;
    if (p && p.maxReplacements != null) {
      const n = Number(p.maxReplacements);
      if (!isFinite(n) || n < 1) return tableFail('maxReplacements 需为不小于 1 的整数');
      cap = Math.min(Math.floor(n), MAX_REPLACEMENTS);
    }
    let addr;
    try {
      const range = (p && p.range) ? sheetRange(sheet, p.range) : null;
      if (p && p.range && !range) return tableFail('无效的区域: ' + p.range);
      addr = range ? range.getRangeAddress() : usedRangeAddress(sheet);
    } catch (e) { return tableFail('读取替换区域失败: ' + errStr(e)); }
    const nRows = addr.EndRow - addr.StartRow + 1;
    const nCols = addr.EndColumn - addr.StartColumn + 1;
    const MAX_SCAN = 20000; // 同 sheet_search
    if (nRows * nCols > MAX_SCAN) return tableFail('替换区域过大（上限 ' + MAX_SCAN + ' 格），请缩小 range');

    const T = css.table.CellContentType;
    const needle = matchCase ? find : find.toLowerCase();
    const cells = [];        // 改过的坐标（回给模型的只取前 MAX_REPORTED 个）
    const MAX_REPORTED = 50;
    let replaced = 0;        // 改了几格
    let occurrences = 0;     // 共替换几处（一格里可能有多处）
    let skippedFormula = 0;  // 命中但不敢动的公式格
    let skippedNumeric = 0;  // 命中但不敢动的数值格
    let truncated = false;   // 因 cap 提前收手
    let firstChanged = null;

    for (let r = 0; r < nRows && !truncated; r++) {
      for (let c = 0; c < nCols; c++) {
        const cell = sheet.getCellByPosition(addr.StartColumn + c, addr.StartRow + r);
        let type;
        try { type = cell.getType(); } catch (e) { continue; }
        if (enumEq(type, T.EMPTY)) continue;
        const isFormula = enumEq(type, T.FORMULA);
        const isValue = enumEq(type, T.VALUE);
        // 判定用的文本：公式/数值格看显示值（是否「看起来命中」），文本格看原文
        const shown = isFormula || isValue ? String(readCellOut(cell)) : String(cell.getString());
        const hay = matchCase ? shown : shown.toLowerCase();
        if (hay.indexOf(needle) === -1) continue;
        if (wholeCell && (matchCase ? shown : hay) !== (matchCase ? find : needle)) continue;
        if (isFormula) { skippedFormula++; continue; }
        if (isValue) { skippedNumeric++; continue; }
        const next = wholeCell ? replace : replaceAllLiteral(shown, find, replace, matchCase);
        if (next === shown) continue;
        occurrences += wholeCell ? 1 : countLiteral(shown, find, matchCase);
        try { cell.setString(next); } catch (e) { return tableFail('写入单元格失败: ' + errStr(e)); }
        const name = colLetterOf(addr.StartColumn + c) + (addr.StartRow + r + 1);
        if (!firstChanged) firstChanged = name;
        if (cells.length < MAX_REPORTED) cells.push(name);
        replaced++;
        if (replaced >= cap) { truncated = true; break; }
      }
    }
    // 拟人：把视图停在第一处改动上，用户看得见 AI 动了哪儿
    if (firstChanged) { try { ctrl.select(sheet.getCellRangeByName(firstChanged)); } catch (e) {} }

    const res = {
      success: true, sheet: sheet.getName(), range: sheetRangeName(addr),
      find: find, replace: replace,
      replaced: replaced, occurrences: occurrences,
      cells: cells, cellsTruncated: replaced > cells.length,
      truncated: truncated,
    };
    if (skippedFormula) res.skippedFormulaCells = skippedFormula;
    if (skippedNumeric) res.skippedNumericCells = skippedNumeric;
    const notes = [];
    if (truncated) notes.push('已达单次替换上限（' + cap + ' 格）并提前停下，剩余命中未处理——缩小 range 或分批继续');
    if (skippedFormula) notes.push(skippedFormula + ' 个公式格显示的文本命中但未改动（改了会毁掉公式，请用 sheet_write_cells 重写这些公式）');
    if (skippedNumeric) notes.push(skippedNumeric + ' 个数值格显示的文本命中但未改动（改了会把数字变成文本，数值请用 sheet_write_cells 写）');
    if (!replaced && !skippedFormula && !skippedNumeric) notes.push('区域内没有命中');
    if (notes.length) res.note = notes.join('；');
    return res;
  },
  // [表格·结构] 工作簿级命名区域（XNamedRanges）。op: add（name+range+可选
  // sheet）/ remove（name）/ list（枚举全部）。add 落成绝对引用公式
  // '$Sheet1.$A$1:$C$10'，与 range 参数所在工作表绑定。
  sheet_define_name(p) {
    const op = String((p && (p.op || p.action)) || 'list').toLowerCase();
    let nr;
    try { nr = xModel.getPropertyValue('NamedRanges'); } catch (e) { return tableFail('读取命名区域集合失败: ' + errStr(e)); }
    if (op === 'list') {
      const out = [];
      try {
        const n = nr.getCount();
        for (let i = 0; i < n; i++) {
          const item = nr.getByIndex(i);
          out.push({ name: item.getName(), content: item.getContent() });
        }
      } catch (e) { return tableFail(errStr(e)); }
      return { success: true, names: out };
    }
    const name = (p && p.name) ? String(p.name).trim() : '';
    if (!name) return tableFail(op + ' 需要 {name}');
    if (op === 'remove') {
      if (!nr.hasByName(name)) return tableFail('命名区域不存在: ' + name);
      try { nr.removeByName(name); } catch (e) { return tableFail('删除命名区域失败: ' + errStr(e)); }
      return { success: true, op: 'remove', name: name };
    }
    if (op === 'add') {
      if (nr.hasByName(name)) return tableFail('命名区域已存在: ' + name);
      const r0 = resolveSheet(p);
      if (r0.error) return tableFail(r0.error);
      const range = sheetRange(r0.sheet, String((p && p.range) || ''));
      if (!range) return tableFail('无效的区域: ' + ((p && p.range) || '(空)'));
      const addr = range.getRangeAddress();
      const content = "$'" + r0.sheet.getName().replace(/'/g, "''") + "'." + absCellRef(addr.StartColumn, addr.StartRow)
        + ((addr.StartColumn !== addr.EndColumn || addr.StartRow !== addr.EndRow) ? ':' + absCellRef(addr.EndColumn, addr.EndRow) : '');
      try {
        nr.addNewByName(name, content, new css.table.CellAddress({ Sheet: addr.Sheet, Column: addr.StartColumn, Row: addr.StartRow }), 0);
      } catch (e) { return tableFail('新建命名区域失败: ' + errStr(e)); }
      return { success: true, op: 'add', name: name, range: content };
    }
    return tableFail('bad op: ' + op + ' (add/remove/list)');
  },
  // [表格·结构] 工作表保护（XProtectable）。密码可选（不传=无密码保护）；
  // 密码参数不落日志，返回值也不回显密码。
  sheet_protect_sheet(p) {
    const r0 = resolveSheet(p);
    if (r0.error) return tableFail(r0.error);
    const sheet = r0.sheet;
    const action = String((p && p.action) || 'protect').toLowerCase();
    if (action !== 'protect' && action !== 'unprotect') return tableFail('bad action: ' + action + ' (protect/unprotect)');
    const password = (p && p.password != null) ? String(p.password) : '';
    try {
      if (action === 'protect') sheet.protect(password);
      else sheet.unprotect(password);
    } catch (e) { return tableFail((action === 'protect' ? '保护' : '取消保护') + '工作表失败: ' + errStr(e)); }
    let isProtected = null;
    try { isProtected = sheet.isProtected(); } catch (e) {}
    return { success: true, action: action, protected: isProtected };
  },
  // [表格·结构] 行列分组/大纲（XSheetOutline）。op: group/ungroup/show/hide；
  // orient: rows/cols（show/hide 不区分方向，直接对 range 生效）。
  sheet_group_rows_cols(p) {
    const r0 = resolveSheet(p);
    if (r0.error) return tableFail(r0.error);
    if (r0.sheet.isProtected()) return tableFail('SHEET_PROTECTED_CELL');
    const sheet = r0.sheet;
    const rangeRef = (p && p.range) ? String(p.range) : activeCalcRangeName();
    const range = sheetRange(sheet, rangeRef);
    if (!range) return tableFail('无效的区域: ' + ((p && p.range) || '(空)'));
    const addr = range.getRangeAddress();
    const orientRaw = String((p && (p.orient || p.orientation)) || 'rows').toLowerCase();
    const isCols = orientRaw === 'cols' || orientRaw === 'columns';
    const isRows = orientRaw === 'rows';
    if (!isCols && !isRows) return tableFail('bad orient: ' + (p && (p.orient || p.orientation)) + ' (rows/cols)');
    const orientation = isCols ? css.table.TableOrientation.COLUMNS : css.table.TableOrientation.ROWS;
    const op = String((p && (p.op || p.action)) || 'group').toLowerCase();
    try {
      if (op === 'group') sheet.group(addr, orientation);
      else if (op === 'ungroup') sheet.ungroup(addr, orientation);
      else if (op === 'show') sheet.showDetail(addr);
      else if (op === 'hide') sheet.hideDetail(addr);
      else return tableFail('bad op: ' + op + ' (group/ungroup/show/hide)');
    } catch (e) { return tableFail('分组操作失败: ' + errStr(e)); }
    return { success: true, op: op, orient: isCols ? 'cols' : 'rows', range: sheetRangeName(addr) };
  },
  // [表格·结构] 数据透视表（XDataPilotTables），基础形态：行分组 + 单个数据
  // 字段求和。rowFields/dataField 必须与源区域首行表头文字完全一致（Calc 按
  // 字段名定位）。复杂布局（列字段、多数据字段、自定义汇总函数、筛选字段）不
  // 支持——起步只做「按行分组求和」这一种最常用形态。
  sheet_add_pivot_table(p) {
    const r0 = resolveSheet(p);
    if (r0.error) return tableFail(r0.error);
    if (r0.sheet.isProtected()) return tableFail('SHEET_PROTECTED_CELL');
    const sheet = r0.sheet;
    const source = sheetRange(sheet, String((p && p.sourceRange) || ''));
    if (!source) return tableFail('无效的源数据区域: ' + ((p && p.sourceRange) || '(空)'));
    const srcAddr = source.getRangeAddress();
    const rawRowFields = p && p.rowFields;
    const rowFieldNames = (Array.isArray(rawRowFields) ? rawRowFields : String(rawRowFields || '').split(',')).map(function (s) { return String(s).trim(); }).filter(Boolean);
    const rawDataField = p && (p.dataField != null ? p.dataField : (Array.isArray(p.dataFields) ? p.dataFields[0] : p.dataFields));
    const dataFieldName = (rawDataField != null) ? String(rawDataField).trim() : '';
    if (!rowFieldNames.length) return tableFail('sheet_add_pivot_table requires {rowFields}（逗号分隔的表头字段名）');
    if (!dataFieldName) return tableFail('sheet_add_pivot_table requires {dataField}（求和字段的表头字段名）');
    let dpTables;
    try { dpTables = sheet.getDataPilotTables(); } catch (e) { return tableFail('获取数据透视表集合失败: ' + errStr(e)); }
    const name = (p && p.name != null && String(p.name).trim()) ? String(p.name).trim() : ('PivotTable_' + Date.now());
    if (dpTables.hasByName(name)) return tableFail('数据透视表已存在: ' + name);
    let desc;
    try {
      desc = dpTables.createDataPilotDescriptor();
      desc.setSourceRange(srcAddr);
    } catch (e) { return tableFail('创建透视表描述失败: ' + errStr(e)); }
    let fields;
    try { fields = desc.getDataPilotFields(); } catch (e) { return tableFail('获取字段集合失败: ' + errStr(e)); }
    const missing = [];
    try {
      rowFieldNames.forEach(function (fn) {
        if (!fields.hasByName(fn)) { missing.push(fn); return; }
        fields.getByName(fn).setPropertyValue('Orientation', css.sheet.DataPilotFieldOrientation.ROW);
      });
      if (!fields.hasByName(dataFieldName)) missing.push(dataFieldName);
      else {
        const df = fields.getByName(dataFieldName);
        df.setPropertyValue('Orientation', css.sheet.DataPilotFieldOrientation.DATA);
        df.setPropertyValue('Function', css.sheet.GeneralFunction.SUM);
      }
    } catch (e) { return tableFail('设置字段方向失败: ' + errStr(e)); }
    if (missing.length) return tableFail('源区域表头找不到字段: ' + missing.join('、') + '（字段名须与首行表头文字完全一致）');
    let outAddr;
    try {
      if (p && p.outputCell) {
        const outCell = sheetRange(sheet, String(p.outputCell));
        if (!outCell) return tableFail('无效的输出位置: ' + p.outputCell);
        const oa = outCell.getRangeAddress();
        outAddr = new css.table.CellAddress({ Sheet: oa.Sheet, Column: oa.StartColumn, Row: oa.StartRow });
      } else {
        const outCol = Math.min(srcAddr.EndColumn + 2, 1023);
        outAddr = new css.table.CellAddress({ Sheet: srcAddr.Sheet, Column: outCol, Row: srcAddr.StartRow });
      }
    } catch (e) { return tableFail('计算输出位置失败: ' + errStr(e)); }
    try {
      dpTables.insertNewByName(name, outAddr, desc);
    } catch (e) { return tableFail('插入数据透视表失败: ' + errStr(e)); }
    return {
      success: true, name: name, sourceRange: sheetRangeName(srcAddr),
      rowFields: rowFieldNames, dataField: dataFieldName, function: 'sum', sheet: sheet.getName(),
    };
  },
  // ==================== 演示文稿原语（slide_*，Phase 1） ====================
  // 与 doc_*/sheet_* 平行的 pptx/odp 操作面。Impress 没有 Writer 的修订（redline）
  // 机制，写入即生效；安全网是 doc_undo 与后端文档检查点（fileEffect=MODIFIED）。
  // [幻灯片·看] 每页页码/名称/版式/母版/标题/形状数/是否有备注/是否含表格。
  // 打开演示文稿后的第一步。
  // Native chart data is embedded in the document, never rasterized.
  slide_add_image(p) {
    const r0 = resolvePage(p);
    if (r0.error) return slideFail(r0.error);
    const fit = p.fit || 'cover';
    if (!['cover', 'contain', 'stretch'].includes(fit) || [p.left,p.top,p.width,p.height].some(v => typeof v !== 'number' || !Number.isFinite(v)) || p.width <= 0 || p.height <= 0)
      return slideError('SLIDE_INVALID_GEOMETRY');
    const focalX=p.focalX==null?0.5:p.focalX,focalY=p.focalY==null?0.5:p.focalY;
    if([focalX,focalY].some(v=>typeof v!=='number'||!Number.isFinite(v)||v<0||v>1))return slideError('SLIDE_INVALID_GEOMETRY');
    let shape, added = false;
    try {
      const bin = atob(String(p.base64 || ''));
      if (!bin.length) return slideError('SLIDE_INVALID_IMAGE');
      const bytes = Array.from(bin, c => { const n=c.charCodeAt(0); return n>127?n-256:n; });
      const stream = css.io.SequenceInputStream.createStreamFromSequence(context, bytes);
      const graphic = css.graphic.GraphicProvider.create(context).queryGraphic([mkProp('InputStream', stream)]);
      if (!graphic) return slideError('SLIDE_INVALID_IMAGE');
      let natural = graphic.getPropertyValue('Size100thMM');
      if (!natural.Width || !natural.Height) {
        // Images without density metadata use the native output device's pixel scale.
        // A fixed 96 DPI doubles crop distances on a 192 DPI/Retina canvas.
        const pixels = graphic.getPropertyValue('SizePixel');
        const device = css.awt.Toolkit.create(context).createScreenCompatibleDevice(1,1);
        natural = device.convertSizeToLogic(pixels,css.util.MeasureUnit.MM_100TH);
      }
      if (!Number.isFinite(natural.Width) || !Number.isFinite(natural.Height) || natural.Width <= 0 || natural.Height <= 0)
        return slideError('SLIDE_INVALID_IMAGE');
      let w=ptToMm100(p.width), h=ptToMm100(p.height), x=ptToMm100(p.left), y=ptToMm100(p.top);
      const targetW=w,targetH=h;
      if (fit === 'contain') { const scale=Math.min(w/natural.Width,h/natural.Height);w=Math.round(natural.Width*scale);h=Math.round(natural.Height*scale);x+=Math.round((targetW-w)/2);y+=Math.round((targetH-h)/2); }
      shape=xModel.createInstance('com.sun.star.drawing.GraphicObjectShape');
      shape.setSize(new css.awt.Size({Width:w,Height:h}));shape.setPosition(new css.awt.Point({X:x,Y:y}));
      r0.page.add(shape);added=true;ensureShapeNames(r0.page);shape.setPropertyValue('Graphic',graphic);
      if (fit === 'cover') {
        // GraphicCrop is expressed in the graphic's natural 1/100 mm units.
        const physical=natural;
        const scale=Math.max(w/physical.Width,h/physical.Height);
        const excessX=Math.max(0,Math.round(physical.Width-w/scale)),excessY=Math.max(0,Math.round(physical.Height-h/scale));
        const cropX=Math.round(excessX*focalX),cropY=Math.round(excessY*focalY);
        shape.setPropertyValue('GraphicCrop',new css.text.GraphicCrop({Left:cropX,Right:excessX-cropX,Top:cropY,Bottom:excessY-cropY}));
      }
      if (p.sendToBack === true) shape.setPropertyValue('ZOrder',0);
      return {success:true,slideNumber:r0.index+1,shapeName:String(shape.getName()),fit,left:hmmToPt(x),top:hmmToPt(y),width:hmmToPt(w),height:hmmToPt(h)};
    } catch(e) {
      let name='';try{name=String(shape.getName());}catch(_){}
      return {...slideError(added?'SLIDE_IMAGE_PARTIAL':'SLIDE_INVALID_IMAGE'),created:added,outcomeUnknown:added,retryable:false,slideNumber:r0.index+1,shapeName:name};
    }
  },
  slide_add_chart(p) {
    const r0 = resolvePage(p);
    if (r0.error) return slideFail(r0.error);
    const types = { column: 'Bar', bar: 'Bar', line: 'Line', area: 'Area', pie: 'Pie', doughnut: 'Donut', scatter: 'XY' };
    const type = p.chartType;
    const categories = p.categories, series = p.series;
    if (!Object.hasOwn(types,type) || !Array.isArray(categories) || !categories.length || categories.length > 100 ||
        categories.some(v => typeof v !== 'string') || !Array.isArray(series) || !series.length || series.length > 12 ||
        series.some(s => !s || typeof s.name !== 'string' || !Array.isArray(s.values) || s.values.length !== categories.length || s.values.some(v => typeof v !== 'number' || !Number.isFinite(v))) ||
        (['pie', 'doughnut'].includes(type) && (series.length !== 1 || series[0].values.some(v => v < 0) || !series[0].values.some(v => v > 0))))
      return slideError('SLIDE_INVALID_CHART_DATA');
    const geometry = [p.left, p.top, p.width, p.height];
    if (geometry.some(v => typeof v !== 'number' || !Number.isFinite(v)) || p.width <= 0 || p.height <= 0)
      return slideError('SLIDE_INVALID_GEOMETRY');
    if (type === 'scatter' && categories.some(v => !v.trim() || !Number.isFinite(Number(v)))) return slideError('SLIDE_INVALID_CHART_DATA');
    let shape, added = false;
    try {
      shape = xModel.createInstance('com.sun.star.drawing.OLE2Shape');
      shape.setPropertyValue('CLSID', '12DCAE26-281F-416F-A234-C3086127382E');
      shape.setSize(new css.awt.Size({ Width: ptToMm100(p.width), Height: ptToMm100(p.height) }));
      shape.setPosition(new css.awt.Point({ X: ptToMm100(p.left), Y: ptToMm100(p.top) }));
      r0.page.add(shape); added = true;
      ensureShapeNames(r0.page);
      const model = shape.getPropertyValue('Model');
      const diagram = model.createInstance('com.sun.star.chart.' + types[type] + 'Diagram');
      model.setDiagram(diagram);
      if (type === 'column' || type === 'bar') diagram.setPropertyValue('Vertical', type === 'bar');
      const data = model.getData();
      data.setData(categories.map((label, index) => type === 'scatter' ? [Number(label), ...series.map(s => s.values[index])] : series.map(s => s.values[index])));
      data.setRowDescriptions(categories);
      data.setColumnDescriptions(type === 'scatter' ? ['X', ...series.map(s => s.name)] : series.map(s => s.name));
      if (type === 'scatter') {
        const provider=model.getDataProvider(), chartType=model.getFirstDiagram().getCoordinateSystems()[0].getChartTypes()[0];
        const chartSeries=series.map((s,i)=>{
          const item=context.getServiceManager().createInstanceWithContext('com.sun.star.chart2.DataSeries',context);
          const x=context.getServiceManager().createInstanceWithContext('com.sun.star.chart2.data.LabeledDataSequence',context), y=context.getServiceManager().createInstanceWithContext('com.sun.star.chart2.data.LabeledDataSequence',context);
          const xValues=provider.createDataSequenceByRangeRepresentation('0');xValues.setPropertyValue('Role','values-x');x.setValues(xValues);
          const yValues=provider.createDataSequenceByRangeRepresentation(String(i+1));yValues.setPropertyValue('Role','values-y');y.setValues(yValues);
          y.setLabel(provider.createDataSequenceByRangeRepresentation('label '+(i+1)));
          item.setData([x,y]);
          item.setPropertyValue('LineStyle',css.drawing.LineStyle.NONE);
          return item;
        });
        chartType.setDataSeries(chartSeries);
        diagram.setPropertyValue('SymbolType', -2);
        diagram.setPropertyValue('SymbolSize',new css.awt.Size({Width:250,Height:250}));
      }
      if (p.title) { model.setPropertyValue('HasMainTitle', true); model.getTitle().setPropertyValue('String', String(p.title)); }
      model.setPropertyValue('HasLegend', series.length > 1 || type === 'pie' || type === 'doughnut');
      return { success: true, slideNumber: r0.index + 1, shapeName: String(shape.getName()), chartType: type, categories, series };
    } catch (e) {
      let name = ''; try { name = String(shape.getName()); } catch (_) {}
      return { ...slideError('SLIDE_CHART_PARTIAL'), created: added, outcomeUnknown: true, retryable: false, slideNumber: r0.index + 1, shapeName: name };
    }
  },
  slide_format_chart(p) {
    if (typeof p.shapeName !== 'string' || !p.shapeName.trim() ||
        (p.showLegend != null && typeof p.showLegend !== 'boolean') ||
        (p.showGrid != null && typeof p.showGrid !== 'boolean') ||
        !['backgroundColor', 'textColor', 'fontSize', 'seriesColors', 'showLegend', 'showGrid'].some(key => p[key] != null)) return slideError('SLIDE_INVALID_CHART_STYLE');
    const r0=resolvePage(p);if(r0.error)return slideFail(r0.error);
    ensureShapeNames(r0.page);const rs=resolveShape(r0.page,p);if(rs.error)return slideFail(rs.error);
    if ((p.backgroundColor != null && parseColor(p.backgroundColor)==null) || (p.textColor != null && parseColor(p.textColor)==null) ||
        (p.fontSize != null && (typeof p.fontSize!=='number'||!Number.isFinite(p.fontSize)||p.fontSize<8||p.fontSize>72)) ||
        (p.seriesColors != null && (!Array.isArray(p.seriesColors)||!p.seriesColors.length||p.seriesColors.length>12||p.seriesColors.some(c=>parseColor(c)==null)))) return slideError('SLIDE_INVALID_CHART_STYLE');
    let model;try{model=rs.shape.getPropertyValue('Model');if(!model.supportsService('com.sun.star.chart.ChartDocument'))return slideError('SLIDE_NOT_CHART');}catch(e){return slideError('SLIDE_NOT_CHART');}
    try {
      const diagram=model.getDiagram(), diagramType=String(diagram.getDiagramType());
      const circular=/PieDiagram|DonutDiagram/.test(diagramType), scatter=/XYDiagram/.test(diagramType);
      if(p.backgroundColor!=null){
        for(const target of (circular ? [model.getArea()] : [model.getArea(),diagram.getWall()])){
          target.setPropertyValue('FillStyle',css.drawing.FillStyle.SOLID);target.setPropertyValue('FillColor',parseColor(p.backgroundColor));target.setPropertyValue('LineStyle',css.drawing.LineStyle.NONE);
        }
      }
      const legend=model.getLegend();
      legend.setPropertyValue('FillStyle',css.drawing.FillStyle.NONE);
      legend.setPropertyValue('LineStyle',css.drawing.LineStyle.NONE);
      if(p.showLegend!=null)model.setPropertyValue('HasLegend',p.showLegend===true);
      if(p.showGrid!=null && !circular)diagram.setPropertyValue('HasYAxisGrid',p.showGrid===true);
      if(p.fontSize!=null||p.textColor!=null){
        const targets=[model.getTitle(),model.getLegend()];
        if(!circular && diagram.getPropertyValue('HasXAxis'))targets.push(diagram.getXAxis());
        if(!circular && diagram.getPropertyValue('HasYAxis'))targets.push(diagram.getYAxis());
        for(const target of targets){if(p.fontSize!=null)target.setPropertyValue('CharHeight',new zetajs.Any(zetajs.type.float,p.fontSize));if(p.textColor!=null)setCharColor(target,parseColor(p.textColor));}
      }
      if(p.seriesColors!=null){
        const nativeSeries=model.getFirstDiagram().getCoordinateSystems().flatMap(system=>system.getChartTypes().flatMap(type=>type.getDataSeries()));
        const count=circular ? model.getData().getRowDescriptions().length : nativeSeries.length;
        for(let i=0;i<count;i++) {
          const target=circular ? diagram.getDataPointProperties(i,0) : nativeSeries[i];
          const color=parseColor(p.seriesColors[i%p.seriesColors.length]);
          target.setPropertyValue('FillColor',color);
          target.setPropertyValue('LineColor',color);
          if(scatter){
            target.setPropertyValue('Color',color);
            target.setPropertyValue('Symbol',new css.chart2.Symbol({Style:css.chart2.SymbolStyle.STANDARD,StandardSymbol:i%8,Size:new css.awt.Size({Width:250,Height:250}),FillColor:color,BorderColor:color}));
          }
        }
      }
      return {success:true,slideNumber:r0.index+1,shapeName:rs.name};
    }catch(e){return {...slideError('SLIDE_CHART_STYLE_PARTIAL'),outcomeUnknown:true,retryable:false,slideNumber:r0.index+1,shapeName:rs.name};}
  },
  // View-only native slideshow. UNO navigation must also wake the Qt worker render loop.
  async slide_show_control(p) {
    if (!isImpressDoc()) return slideFail(NOT_PRESENTATION_MSG);
    const operation=p.operation || 'state';
    const ownerModel=xModel, ownerDocumentSeq=docSeq;
    if (!['start','next','previous','end','state'].includes(operation)) return slideError('SLIDE_INVALID_SHOW_OPERATION');
    try {
      const presentation=xModel.getPresentation();
      if(operation==='start'){
        const active=activeImpressContext();
        const target=resolvePage({slideNumber:p.slideNumber==null?active.slideNumber:p.slideNumber});
        if(target.error)return slideFail(target.error);
        if(presentation.isRunning())presentation.end();
        restoreSlideShowView();
        const configurationController=ctrl.getConfigurationController();
        const configuration=configurationController.getRequestedConfiguration();
        slideShowViewState={documentSeq:docSeq,controller:configurationController,configuration};
        // PaneHider waits synchronously up to 60s for these requests inside native
        // startShow. Complete them while this JS action can still yield to Qt.
        for(const resource of configuration.getResources(null,'private:resource/pane/',css.drawing.framework.AnchorBindingMode.DIRECT)) {
          if(resource.getResourceURL()!=='private:resource/pane/CenterPane')configurationController.requestResourceDeactivation(resource);
        }
        configurationController.update();
        Module.resumeMainLoop();
        for(let attempt=0;attempt<30 && configurationController.hasPendingRequests();attempt++) {
          await new Promise(resolve=>setTimeout(resolve,50));
          css.awt.Toolkit.create(context).reschedule();
        }
        if(configurationController.hasPendingRequests() || slideShowViewState?.documentSeq!==docSeq)throw new Error('Slideshow view not ready');
        Module.resumeMainLoop();
        await new Promise(resolve=>setTimeout(resolve,0));
        if(xModel!==ownerModel || docSeq!==ownerDocumentSeq)throw new Error('Slideshow document changed');
        presentation.startWithArguments([mkProp('IsFullScreen',false),mkProp('FirstPage',target.page.getName())]);
        const controller=presentation.getController();
        if(!controller)throw new Error('Slideshow controller unavailable');
        controller.activate();
      }else if(operation==='end'){
        if(presentation.isRunning())presentation.end();
        restoreSlideShowView();
      }else if(operation==='next'||operation==='previous'){
        if(!presentation.isRunning())return slideError('SLIDE_SHOW_NOT_RUNNING');
        const controller=presentation.getController();controller.activate();
        if(operation==='next')controller.gotoNextSlide();else controller.gotoPreviousSlide();
      }
      const running=presentation.isRunning();
      if(!running)restoreSlideShowView();
      if(running && ['start','next','previous'].includes(operation)) Module.resumeMainLoop();
      const controller=running?presentation.getController():null;
      return {success:true,running,slideNumber:controller?controller.getCurrentSlideIndex()+1:null,slideCount:xModel.getDrawPages().getCount()};
    }catch(e){
      log('slide_show_control failed: '+errStr(e));
      if((operation==='start' || operation==='end') && xModel===ownerModel && docSeq===ownerDocumentSeq) {
        try{if(ownerModel.getPresentation().isRunning())ownerModel.getPresentation().end();}catch(_){}
        try{restoreSlideShowView();}catch(_){}
      }
      return slideError('SLIDE_SHOW_UNAVAILABLE');
    }
  },
  slide_set_transition(p) {
    const r0 = resolvePage(p);
    if (r0.error) return slideFail(r0.error);
    // LibreOffice animations TransitionType / TransitionSubType IDL constants.
    const effects = { none: [0, 0], fade: [37, 101], push: [35, 97], wipe: [1, 1] };
    const effect = Object.hasOwn(effects,p.effect) ? effects[p.effect] : null;
    const seconds = p.durationSeconds == null ? 0.6 : p.durationSeconds;
    if (!effect || typeof seconds !== 'number' || !Number.isFinite(seconds) || seconds < 0.1 || seconds > 5)
      return slideError('SLIDE_INVALID_TRANSITION');
    try {
      r0.page.setPropertyValue('TransitionType', shortAny(effect[0]));
      r0.page.setPropertyValue('TransitionSubtype', shortAny(effect[1]));
      r0.page.setPropertyValue('TransitionDirection', true);
      r0.page.setPropertyValue('TransitionDuration', seconds);
      return { success: true, slideNumber: r0.index + 1, transition: {
        type: r0.page.getPropertyValue('TransitionType'), subtype: r0.page.getPropertyValue('TransitionSubtype'),
        durationSeconds: r0.page.getPropertyValue('TransitionDuration') } };
    } catch (e) { return { ...slideError('SLIDE_TRANSITION_PARTIAL'), outcomeUnknown: true, retryable: false, slideNumber: r0.index + 1 }; }
  },
  slide_get_overview() {
    if (!isImpressDoc()) return slideFail(NOT_PRESENTATION_MSG);
    let pages;
    try { pages = xModel.getDrawPages(); } catch (e) { return slideFail('读取幻灯片列表失败: ' + errStr(e)); }
    const count = pages.getCount();
    const slides = [];
    for (let i = 0; i < count; i++) {
      let page; try { page = pages.getByIndex(i); } catch (e) { continue; }
      let name = ''; try { name = page.getName ? page.getName() : ''; } catch (e) {}
      let layout = null; try { layout = page.getPropertyValue('Layout'); } catch (e) {}
      let masterName = ''; try { masterName = page.getMasterPage().getName(); } catch (e) {}
      let shapeCount = 0; try { shapeCount = page.getCount(); } catch (e) {}
      let titleText = '';
      let hasTable = false;
      for (let s = 0; s < shapeCount; s++) {
        let shape; try { shape = page.getByIndex(s); } catch (e) { continue; }
        const kind = shapeKind(shape);
        if (kind === 'title' && !titleText) titleText = shapeText(shape);
        if (kind === 'table') hasTable = true;
      }
      let hasNotes = false;
      try { hasNotes = notesPageText(page.getNotesPage()).trim().length > 0; } catch (e) {}
      slides.push({
        number: i + 1, name: name, layout: layout, layoutName: layoutNameOf(layout),
        masterName: masterName, titleText: titleText, shapeCount: shapeCount,
        hasNotes: hasNotes, hasTable: hasTable,
      });
    }
    return { success: true, slideCount: count, slides: slides };
  },
  // [幻灯片·看] 单页明细：尺寸/版式/母版/备注 + 每个形状的名称/类型/位置尺寸(磅)/
  // 文字，表格形状另带行列数。未命名形状被分配稳定名 __awd_shape_N。
  slide_get_page(p) {
    const r0 = resolvePage(p);
    if (r0.error) return slideFail(r0.error);
    const page = r0.page;
    ensureShapeNames(page);
    let width = 0, height = 0;
    try { width = hmmToPt(page.getPropertyValue('Width')); height = hmmToPt(page.getPropertyValue('Height')); } catch (e) {}
    let layout = null; try { layout = page.getPropertyValue('Layout'); } catch (e) {}
    let masterName = ''; try { masterName = page.getMasterPage().getName(); } catch (e) {}
    let notesText = ''; try { notesText = notesPageText(page.getNotesPage()); } catch (e) {}
    const n = page.getCount();
    const shapes = [];
    for (let i = 0; i < n; i++) {
      let shape; try { shape = page.getByIndex(i); } catch (e) { continue; }
      let name = ''; try { name = shape.getName(); } catch (e) {}
      const kind = shapeKind(shape);
      let pos = null, size = null;
      try { pos = shape.getPosition(); } catch (e) {}
      try { size = shape.getSize(); } catch (e) {}
      const item = {
        name: name, shapeName: name, kind: kind,
        style: slidePaintFormat(shape),
        left: pos ? hmmToPt(pos.X) : null, top: pos ? hmmToPt(pos.Y) : null,
        width: size ? hmmToPt(size.Width) : null, height: size ? hmmToPt(size.Height) : null,
        text: shapeText(shape), isTable: kind === 'table',
      };
      if (item.isTable) {
        try {
          const table = shape.getPropertyValue('Model');
          item.rows = table.getRows().getCount();
          item.cols = table.getColumns().getCount();
        } catch (e) { item.tableErr = errStr(e); }
      } else {
        // [Phase 3] 格式读回：首字符代表值，供 slide_format_text 的调用方核实
        // 真实生效值（而非只信 setter 返回的 applied 回声）。表格形状不适用
        // （每格文字可各自不同，读整格没有意义），保持 null。
        item.format = shapeCharFormat(shape);
        item.textDetails = slideTextDetails(shape);
      }
      try {
        const model = shape.getPropertyValue('Model');
        if (model && model.supportsService('com.sun.star.chart.ChartDocument')) {
          item.isChart = true;
          const data = model.getData();
          const values = data.getData(), labels = data.getColumnDescriptions(), categories = data.getRowDescriptions();
          const plots=model.getFirstDiagram().getCoordinateSystems().flatMap(system=>system.getChartTypes().flatMap(type=>type.getDataSeries().map(series=>({
            sequences:series.getDataSequences().map(sequence=>({
              role:String(sequence.getValues().getPropertyValue('Role')),
              values:sequence.getValues().getData().slice(0,100).map(value=>zetajs.fromAny(value)),
              label:sequence.getLabel()?sequence.getLabel().getData().map(value=>zetajs.fromAny(value)):[]
            }))
          }))));
          item.chart = { plots, diagramType: model.getDiagram().getDiagramType(),
            categories: categories.slice(0, 100), seriesNames: labels.slice(0, 12),
            values: values.slice(0, 100).map(row => row.slice(0, 12)),
            truncated: values.length > 100 || labels.length > 12 || values.some(row => row.length > 12) };
        }
      } catch (e) {}
      shapes.push(item);
    }
    return {
      success: true, number: r0.index + 1, width: width, height: height,
      layout: layout, layoutName: layoutNameOf(layout), masterName: masterName,
      notesText: notesText, background: slideBackground(page), shapes: shapes,
      transition: (() => { try { return { type: page.getPropertyValue('TransitionType'),
        subtype: page.getPropertyValue('TransitionSubtype'), durationSeconds: page.getPropertyValue('TransitionDuration') }; }
        catch (e) { return { available: false }; } })(),
    };
  },
  // [幻灯片·看] 备注页（Speaker Notes）文字。不传 slideNumber 读取全篇。
  slide_read_notes(p) {
    if (!isImpressDoc()) return slideFail(NOT_PRESENTATION_MSG);
    let pages;
    try { pages = xModel.getDrawPages(); } catch (e) { return slideFail('读取幻灯片列表失败: ' + errStr(e)); }
    const count = pages.getCount();
    const want = p && p.slideNumber != null ? Number(p.slideNumber) : null;
    if (want != null && (!Number.isFinite(want) || want < 1 || want > count)) {
      return slideFail('页码越界: ' + p.slideNumber + '（共 ' + count + ' 页，1 开始）');
    }
    const from = want != null ? want - 1 : 0;
    const to = want != null ? want - 1 : count - 1;
    const notes = [];
    for (let i = from; i <= to; i++) {
      let page; try { page = pages.getByIndex(i); } catch (e) { continue; }
      let text = ''; try { text = notesPageText(page.getNotesPage()); } catch (e) {}
      notes.push({ slideNumber: i + 1, text: text });
    }
    return { success: true, notes: notes };
  },
  // [幻灯片·写] 整体覆盖指定页的备注文字。
  slide_write_notes(p) {
    const r0 = resolvePage(p);
    if (r0.error) return slideFail(r0.error);
    const text = p && p.text != null ? String(p.text) : '';
    let notesPage;
    try { notesPage = r0.page.getNotesPage(); } catch (e) { return slideFail('获取备注页失败: ' + errStr(e)); }
    if (!notesPage) return slideFail('该幻灯片没有备注页');
    const noteShape = findNotesTextShape(notesPage);
    if (!noteShape) return slideFail('该幻灯片没有备注文本框（备注正文形状未找到）');
    let previousText = ''; try { previousText = shapeText(noteShape); } catch (e) {}
    try { noteShape.getText().setString(text); } catch (e) { return slideFail('写入备注失败: ' + errStr(e)); }
    return { success: true, slideNumber: r0.index + 1, previousText: previousText };
  },
  // [幻灯片·定位] 视图切到指定页，可选再选中某个形状——拟人：操作发生在哪要让
  // 用户看得见（同 resolveSheet 切活动表口径）。
  slide_goto(p) {
    const r0 = resolvePage(p);
    if (r0.error) return slideFail(r0.error);
    let selected = null;
    const wantShape = p && p.shapeName != null && String(p.shapeName).trim() !== '' ? String(p.shapeName).trim() : null;
    if (wantShape) {
      ensureShapeNames(r0.page);
      const rs = resolveShape(r0.page, { shapeName: wantShape });
      if (rs.error) return slideFail(rs.error);
      try {
        if (ctrl && ctrl.select) ctrl.select(rs.shape);
        selected = rs.name;
      } catch (e) { return slideFail('选中形状失败: ' + errStr(e)); }
    }
    return { success: true, slideNumber: r0.index + 1, selected: selected };
  },
  // [幻灯片·写] 整体覆盖指定形状的文字（文本框/标题/占位符）。
  slide_set_shape_text(p) {
    const r0 = resolvePage(p);
    if (r0.error) return slideFail(r0.error);
    if (!(p && p.shapeName)) return slideFail('缺少 shapeName 参数');
    ensureShapeNames(r0.page);
    const rs = resolveShape(r0.page, p);
    if (rs.error) return slideFail(rs.error);
    const text = p && p.text != null ? String(p.text) : '';
    let previousText = ''; try { previousText = shapeText(rs.shape); } catch (e) {}
    let bullets = 0;
    try {
      if (previousText !== text) {
        // A layout body placeholder takes outline levels from the theme, like slide_add_page's body (dev-board#2151).
        let outline = false; try { outline = rs.shape.supportsService('com.sun.star.presentation.OutlinerShape'); } catch (e) {}
        if (outline) setOutlineText(rs.shape, text);
        else bullets = setSlideText(rs.shape, text);
        // Impress setString alone leaves isModified false; trigger the normal autosave listener.
        xModel.setModified(true);
      }
    } catch (e) { return slideFail('写入形状文字失败: ' + errStr(e)); }
    const out = { success: true, previousText: previousText, paragraphs: slideParagraphs(rs.shape) };
    if (bullets) out.bullets = bullets;
    return out;
  },
  // [幻灯片·写] 跨页（或限定单页）查找替换文字，覆盖普通文本框与表格单元格。
  // 缺省只替换第一处命中即返回；all=true 替换全部匹配。
  slide_replace_text(p) {
    if (!isImpressDoc()) return slideFail(NOT_PRESENTATION_MSG);
    const searchText = p && p.searchText != null ? String(p.searchText) : '';
    if (!searchText) return slideFail('缺少 searchText 参数');
    if (p.replaceText == null) return slideError('SLIDE_MISSING_REPLACE_TEXT');
    const replaceText = String(p.replaceText);
    const all = p.all === true;
    if ((p.shapeName != null || p.expectedText != null) && p.slideNumber == null) {
      return slideError('SLIDE_TARGET_REQUIRED');
    }
    if (p.expectedText != null && !p.shapeName) return slideError('SLIDE_EXPECTED_TARGET_REQUIRED');
    let pages;
    try { pages = xModel.getDrawPages(); } catch (e) { return slideFail('读取幻灯片列表失败: ' + errStr(e)); }
    const count = pages.getCount();
    let from = 0, to = count - 1;
    if (p.slideNumber != null) {
      const want = Number(p.slideNumber);
      if (!Number.isInteger(want) || want < 1 || want > count) return slideError('SLIDE_INVALID_NUMBER');
      from = to = want - 1;
    }
    let replaced = 0;
    const hits = [];
    try {
      for (let pi = from; pi <= to; pi++) {
        const page = pages.getByIndex(pi);
        ensureShapeNames(page);
        let target = null;
        if (p.shapeName) {
          target = resolveShape(page, p);
          if (target.error) return slideFail(target.error);
          if (p.expectedText != null && shapeText(target.shape) !== String(p.expectedText)) {
            return slideError('SLIDE_STALE_TEXT');
          }
        }
        for (let si = 0; si < page.getCount(); si++) {
          if (target && si !== target.index) continue;
          const shape = target ? target.shape : page.getByIndex(si);
          const name = shape.getName();
          const replaceIn = (text, row, col) => {
            const changed = slideReplaceTextRange(text, searchText, replaceText, all);
            if (changed) {
              replaced += changed;
              hits.push({ slideNumber: pi + 1, shapeName: name, row: row, col: col, replaced: changed });
            }
          };
          if (shapeKind(shape) === 'table') {
            const table = shape.getPropertyValue('Model');
            for (let row = 0; row < table.getRows().getCount(); row++) {
              for (let col = 0; col < table.getColumns().getCount(); col++) {
                replaceIn(table.getCellByPosition(col, row), row, col);
                if (!all && replaced) return { success: true, replaced: replaced, hits: hits };
              }
            }
          } else if (shapeText(shape).includes(searchText)) {
            replaceIn(shape.getText(), null, null);
            if (!all && replaced) return { success: true, replaced: replaced, hits: hits };
          }
        }
      }
    } catch (e) {
      return slideError('SLIDE_REPLACE_INTERRUPTED',
        { detail: errStr(e), replaced: replaced, hits: hits, outcomeUnknown: true, retryable: false });
    }
    return { success: true, replaced: replaced, hits: hits };
  },
  // ==================== 演示文稿原语（slide_*，Phase 2：页与形状结构） ====================
  // 设计依据：docs/superpowers/specs/2026-08-07-impress-bridge-design.md §4.2（原语 8-15）。
  // [幻灯片·写] 插入新页。position（1 起，插到第 N 页之后；缺省末尾）+ 可选 layout
  // （AutoLayout short 常量）+ 可选 title/body（需要 layout 生成对应占位符才有地方落字，
  // 未显式给 layout 但给了 title/body 时默认套 layout=1「标题+内容」）。
  slide_add_page(p) {
    if (!isImpressDoc()) return slideFail(NOT_PRESENTATION_MSG);
    let pages;
    try { pages = xModel.getDrawPages(); } catch (e) { return slideFail('读取幻灯片列表失败: ' + errStr(e)); }
    const count = pages.getCount();
    let insertIndex; // 目标最终 0-based 落点，面向调用方语义不变
    if (p && p.position != null) {
      const want = Number(p.position);
      if (!Number.isFinite(want) || want < 1 || want > count) {
        return slideFail('position 越界: ' + p.position + '（共 ' + count + ' 页，1 开始，插到第 N 页之后）');
      }
      insertIndex = want; // 插到第 want 页之后 => 新页 0-based index = want
    } else {
      insertIndex = count; // 缺省末尾
    }
    // Keep the XDrawPage returned by insertNewByIndex. A new page may contain
    // inherited placeholders: looking for an empty page can select an old page.
    // Only title identity is needed for the retention safeguard. Do not run
    // the full table/image/geometry classification for every existing object.
    const isTitle = shape => {
      try { return shape.supportsService('com.sun.star.presentation.TitleTextShape'); }
      catch (e) { return false; }
    };
    const beforeTitles = [];
    for (let i = 0; i < count; i++) {
      const pg = pages.getByIndex(i);
      for (let si = 0; si < pg.getCount(); si++) {
        const shape = pg.getByIndex(si);
        if (isTitle(shape)) {
          beforeTitles.push({ page: pg, text: shapeText(shape) });
          break;
        }
      }
    }
    // Coalesce synchronous structural changes without locking the view controller.
    // Partial insertions must restore the listener and still reach autosave.
    suspendModifyListener();
    // The toolbar's New Slide (a layout, no title/body) inserts natively and keeps the layout change
    // in the same undo step. Other calls (AI tools) keep the API insert and its result: a page with no
    // layout is blank (20), while a native page already carries layout placeholders, and calls with
    // title/body build their own title/body shapes below.
    const native = p && p.layout != null && p.title == null && p.body == null && insertIndex >= 1;
    let um = null;
    if (native) { try { um = xModel.getUndoManager(); um.enterUndoContext('新建幻灯片'); } catch (e) { um = null; } }
    try {
      let page;
      if (native) {
        try { page = insertPageNatively(pages, insertIndex - 1); }
        catch (e) { page = undefined; }
        if (page === null) {
          return slideError('SLIDE_INSERT_PARTIAL', { created: true, stage: 'locate', detail: null, slideNumber: null, retryable: false });
        }
      }
      // LO 24.2 InsertSdPage inserts AFTER the supplied 0-based predecessor,
      // despite the XDrawPages method name. Passing the destination shifts it one
      // page too far and needlessly relies on a separate UI selection to move it.
      // Source: LibreOffice/core libreoffice-24-2 sd/source/ui/unoidl/unomodel.cxx.
      if (page === undefined) {
        try { page = pages.insertNewByIndex(Math.max(0, insertIndex - 1)); }
        catch (e) {
          return slideError('SLIDE_INSERT_UNCERTAIN', { detail: errStr(e), outcomeUnknown: true, retryable: false });
        }
      }
      const partial = (stage, detail) => {
        const actual = page ? locatePageIndex(page) : -1;
        return slideError('SLIDE_INSERT_PARTIAL',
          { created: true, stage: stage, detail: detail || null, slideNumber: actual >= 0 ? actual + 1 : null, retryable: false });
      };
      try {
        if (!page) return partial('identity');
        let newIndex = locatePageIndex(page);
        if (newIndex < 0) return partial('locate');
        if (newIndex !== insertIndex) {
          newIndex = movePageTo(page, insertIndex);
          if (newIndex !== insertIndex) return partial('move');
        }
        // Check retained page identities, never positional arithmetic after reordering.
        // r4 can remove an existing title placeholder while inserting another page.
        for (const previous of beforeTitles) {
          let title = null;
          try {
            for (let si = 0; si < previous.page.getCount(); si++) {
              const shape = previous.page.getByIndex(si);
              if (isTitle(shape)) { title = shape; break; }
            }
            if (title && shapeText(title) === previous.text) continue;
            if (title) title.getText().setString(previous.text);
            else {
              const restored = xModel.createInstance('com.sun.star.presentation.TitleTextShape');
              previous.page.add(restored);
              const width = Number(previous.page.getPropertyValue('Width'));
              const height = Number(previous.page.getPropertyValue('Height'));
              restored.setPosition(new css.awt.Point({ X: Math.round(width * 0.08), Y: Math.round(height * 0.05) }));
              restored.setSize(new css.awt.Size({ Width: Math.round(width * 0.84), Height: Math.round(height * 0.15) }));
              restored.getText().setString(previous.text);
            }
          } catch (e) { return partial('restore-title', errStr(e)); }
        }
        // 有标题/正文时用版式自带的占位（dev-board#2151）：标题+内容 = 1，只有标题 = 19，与用户手动新增的页
        // 一样跟随主题的字体、项目符号和版式。原先手工 createInstance('presentation.OutlineTextShape')，
        // 引擎没有这个服务，静默退成普通文本框。调用方给了 layout 就用它，并填它的占位，不再叠加新形状。
        const wantTitle = p && p.title != null ? String(p.title) : null;
        const wantBody = p && p.body != null ? String(p.body) : null;
        let layoutIn = p && p.layout != null ? Number(p.layout) : null;
        if (layoutIn == null && wantBody != null) layoutIn = 1;
        else if (layoutIn == null && wantTitle != null) layoutIn = 19;
        if (layoutIn != null) { try { page.setPropertyValue('Layout', shortAny(layoutIn)); } catch (e) { return partial('layout', errStr(e)); } }
        // Body over the title: the slide sits on a master without a body area (dev-board#2302). Switch the master
        // and rebuild the placeholders from blank, since a new master only shapes placeholders made after it.
        if (layoutIn != null && bodyOverTitle(page) && adoptBodyMaster(page)) {
          try { page.setPropertyValue('Layout', shortAny(20)); page.setPropertyValue('Layout', shortAny(layoutIn)); } catch (e) { return partial('layout', errStr(e)); }
        }
        if (layoutIn != null) { try { matchMasterTextSize(page); } catch (e) { log('slide text size: ' + errStr(e)); } }
        let pw = 25400, ph = 19050; // 10 × 7.5 inches in 1/100 mm
        try { pw = Number(page.getPropertyValue('Width')); ph = Number(page.getPropertyValue('Height')); } catch (e) {}
        const placeholderOf = (types) => {
          for (let i = 0; i < page.getCount(); i++) {
            let sh; try { sh = page.getByIndex(i); } catch (e) { continue; }
            let type = ''; try { type = String(sh.getShapeType() || ''); } catch (e) {}
            if (types.includes(type)) return sh;
          }
          return null;
        };
        // 版式里没有对应占位时（例如调用方指定了空白版式）才退回普通文本框
        function createTextBox() {
          try { const s = xModel.createInstance('com.sun.star.drawing.TextShape'); page.add(s); return s; }
          catch (e) { return null; }
        }
        if (wantTitle != null) {
          try {
            let titleShape = placeholderOf(['com.sun.star.presentation.TitleTextShape']);
            if (!titleShape) {
              titleShape = createTextBox();
              if (!titleShape) return partial('create-title');
              titleShape.setPosition(new css.awt.Point({ X: Math.round(pw * 0.08), Y: Math.round(ph * 0.05) }));
              titleShape.setSize(new css.awt.Size({ Width: Math.round(pw * 0.84), Height: Math.round(ph * 0.15) }));
              titleShape.getText().setString(wantTitle);
              try {
                const cur = titleShape.getText().createTextCursor();
                cur.gotoStart(false); cur.gotoEnd(true);
                setCharProp(cur, 'CharHeight', 28);
                setCharProp(cur, 'CharWeight', css.awt.FontWeight.BOLD);
              } catch (e) {}
            } else {
              titleShape.getText().setString(wantTitle);
              matchDeckTitle(page, insertIndex, titleShape, pw, ph);
            }
          } catch (e) { return partial('write-title', errStr(e)); }
        }
        let bodyParagraphs = null;
        if (wantBody != null) {
          try {
            const bodyShape = placeholderOf(['com.sun.star.presentation.OutlinerShape', 'com.sun.star.presentation.SubtitleShape']);
            if (bodyShape) { setOutlineText(bodyShape, wantBody); bodyParagraphs = slideParagraphs(bodyShape); }
            else {
              const box = createTextBox();
              if (!box) return partial('create-body');
              box.setPosition(new css.awt.Point({ X: Math.round(pw * 0.08), Y: Math.round(ph * 0.25) }));
              box.setSize(new css.awt.Size({ Width: Math.round(pw * 0.84), Height: Math.round(ph * 0.65) }));
              setSlideText(box, wantBody);
              bodyParagraphs = slideParagraphs(box);
            }
          } catch (e) { return partial('write-body', errStr(e)); }
        }
        ensureShapeNames(page);
        try { if (ctrl && ctrl.setCurrentPage) ctrl.setCurrentPage(page); } catch (e) {}
        let layoutOut = null; try { layoutOut = page.getPropertyValue('Layout'); } catch (e) {}
        const shapes = [];
        try { for (let i = 0; i < page.getCount(); i++) { const sh = page.getByIndex(i); shapes.push({ shapeName: sh.getName(), kind: shapeKind(sh) }); } } catch (e) {}
        return { success: true, slideNumber: insertIndex + 1, layout: layoutOut, shapes: shapes, slides: slidePageListBrief(),
          ...(bodyParagraphs ? { paragraphs: bodyParagraphs } : {}),
          note: '新页之后的页码都已后移一位，后续操作以 slides 里的新页码为准；改新页文字用 shapes 里的 shapeName' };
      } catch (e) { return partial('initialize', errStr(e)); }
    } finally {
      if (um) { try { um.leaveUndoContext(); } catch (e) {} }
      resumeModifyListener();
      // Wake Qt's idle queue after restoring modification reporting.
      Module.resumeMainLoop();
    }
  },
  // [幻灯片·写] 删除指定页。拒绝删到 0 页（至少保留一页）。
  slide_delete_page(p) {
    const r0 = resolvePage(p);
    if (r0.error) return slideFail(r0.error);
    let pages;
    try { pages = xModel.getDrawPages(); } catch (e) { return slideFail('读取幻灯片列表失败: ' + errStr(e)); }
    if (pages.getCount() <= 1) return slideFail('无法删除：演示文稿只剩最后一页');
    try { pages.remove(r0.page); } catch (e) { return slideFail('删除幻灯片失败: ' + errStr(e)); }
    return { success: true, slideCount: pages.getCount(), slides: slidePageListBrief(), note: '页码已重排，后续操作以 slides 里的新页码为准' };
  },
  // [幻灯片·写] 把指定页移到新位置。XDrawPages 只有 insert/remove、无直接 move API
  // （GenericDrawPage.Number 只读），走 .uno:MovePageUp/Down/First/Last 派发（同「删除键
  // 必须走 .uno: 调度」PR#164/166 一个经验），再用页在 getDrawPages() 里的实际下标
  // 双口径复核——不信 dispatch 本身的返回值。
  slide_move_page(p) {
    const pageArg = (p && p.slideNumber == null && p.fromSlide != null) ? Object.assign({}, p, { slideNumber: p.fromSlide }) : p;
    const r0 = resolvePage(pageArg); // 顺手把 slideNumber 设为当前页，MovePage* 作用于当前页
    if (r0.error) return slideFail(r0.error);
    let pages;
    try { pages = xModel.getDrawPages(); } catch (e) { return slideFail('读取幻灯片列表失败: ' + errStr(e)); }
    const count = pages.getCount();
    const rawTo = p && (p.toPosition != null ? p.toPosition : p.toSlide);
    const to = rawTo != null ? Number(rawTo) : NaN;
    if (!Number.isFinite(to) || to < 1 || to > count) {
      return slideFail('toPosition 越界: ' + rawTo + '（共 ' + count + ' 页，1 开始）');
    }
    const from = r0.index;
    const toIndex = to - 1;
    const finalIndex = movePageTo(r0.page, toIndex);
    if (finalIndex !== toIndex && finalIndex >= 0) return slideMoveRetry(r0.page, from, to, toIndex);
    if (finalIndex !== toIndex) {
      return slideFail('移动幻灯片未达预期位置: 目标第 ' + to + ' 页，实际落在第 ' + (finalIndex + 1) + ' 页');
    }
    return { success: true, from: from + 1, to: to, slides: slidePageListBrief(), note: '页码已重排，后续操作以 slides 里的新页码为准' };
  },
  // [幻灯片·写] 设置版式（AutoLayout short 常量）与/或母版（按名匹配 XMasterPagesSupplier）。
  // 至少给一个参数。
  slide_set_layout(p) {
    const r0 = resolvePage(p);
    if (r0.error) return slideFail(r0.error);
    if (!p || (p.layout == null && p.backgroundColor == null && (p.masterName == null || String(p.masterName).trim() === ''))) {
      return slideError('SLIDE_LAYOUT_REQUIRED');
    }
    const page = r0.page;
    const backgroundColor = p.backgroundColor != null ? parseColor(p.backgroundColor) : null;
    if (p.backgroundColor != null && backgroundColor == null) return slideError('SLIDE_INVALID_BACKGROUND');
    if (p.layout != null) {
      const layoutNum = Number(p.layout);
      if (!Number.isFinite(layoutNum)) return slideFail('layout 必须是数字（AutoLayout 常量）');
      try { page.setPropertyValue('Layout', shortAny(layoutNum)); } catch (e) { return slideFail('设置版式失败: ' + errStr(e)); }
    }
    if (p.masterName != null && String(p.masterName).trim() !== '') {
      const wantMaster = String(p.masterName).trim();
      let masters; try { masters = xModel.getMasterPages(); } catch (e) { return slideFail('读取母版列表失败: ' + errStr(e)); }
      let found = null;
      for (let i = 0; i < masters.getCount(); i++) {
        let m; try { m = masters.getByIndex(i); } catch (e) { continue; }
        let name = ''; try { name = m.getName(); } catch (e) {}
        if (name === wantMaster) { found = m; break; }
      }
      if (!found) return slideFail('母版不存在: ' + wantMaster);
      try { page.setMasterPage(found); } catch (e) { return slideFail('设置母版失败: ' + errStr(e)); }
    }
    if (p.backgroundColor != null) {
      try {
        // XDrawPage.Background is a property set; assign it back after editing.
        const background = xModel.createInstance('com.sun.star.drawing.Background');
        background.setPropertyValue('FillStyle', css.drawing.FillStyle.SOLID);
        background.setPropertyValue('FillColor', backgroundColor);
        page.setPropertyValue('Background', background);
      } catch (e) { return slideError('SLIDE_BACKGROUND_FAILED', { detail: errStr(e) }); }
    }
    let layoutOut = null; try { layoutOut = page.getPropertyValue('Layout'); } catch (e) {}
    let masterOut = ''; try { masterOut = page.getMasterPage().getName(); } catch (e) {}
    return { success: true, layout: layoutOut, layoutName: layoutNameOf(layoutOut), masterName: masterOut, background: slideBackground(page) };
  },
  // [幻灯片·写] 插入文本框。位置尺寸缺省值（磅）：left/top=100, width=300, height=80。
  slide_add_text_box(p) {
    const r0 = resolvePage(p);
    if (r0.error) return slideFail(r0.error);
    const text = p && p.text != null ? String(p.text) : '';
    const leftPt = p && p.left != null ? Number(p.left) : 100;
    const topPt = p && p.top != null ? Number(p.top) : 100;
    const widthPt = p && p.width != null ? Number(p.width) : 300;
    const heightPt = p && p.height != null ? Number(p.height) : 80;
    let shape;
    try { shape = xModel.createInstance('com.sun.star.drawing.TextShape'); }
    catch (e) { return slideFail('创建文本框失败: ' + errStr(e)); }
    try { r0.page.add(shape); } catch (e) { return slideFail('添加文本框到页面失败: ' + errStr(e)); }
    try {
      shape.setSize(new css.awt.Size({ Width: ptToMm100(widthPt), Height: ptToMm100(heightPt) }));
      shape.setPosition(new css.awt.Point({ X: ptToMm100(leftPt), Y: ptToMm100(topPt) }));
    } catch (e) { return slideFail('设置文本框位置尺寸失败: ' + errStr(e)); }
    let bullets = 0;
    try { bullets = setSlideText(shape, text); } catch (e) { return slideFail('写入文本框文字失败: ' + errStr(e)); }
    if (p && (p.fontSize != null || p.bold != null || p.color != null)) {
      try {
        const cur = shape.getText().createTextCursor();
        cur.gotoStart(false); cur.gotoEnd(true);
        if (p.fontSize != null) setCharProp(cur, 'CharHeight', Number(p.fontSize));
        if (p.bold != null) setCharProp(cur, 'CharWeight', p.bold ? css.awt.FontWeight.BOLD : css.awt.FontWeight.NORMAL);
        if (p.color != null) { const c = parseColor(p.color); if (c != null) setCharColor(cur, c); }
      } catch (e) {}
    }
    ensureShapeNames(r0.page);
    let name = ''; try { name = shape.getName(); } catch (e) {}
    try { if (ctrl && ctrl.select) ctrl.select(shape); } catch (e) {}
    return bullets ? { success: true, shapeName: name, bullets: bullets, paragraphs: slideParagraphs(shape) } : { success: true, shapeName: name };
  },
  // [幻灯片·写] 插入形状：矩形/椭圆/线条走对应 UNO 服务；三角形走 CustomShape +
  // CustomShapeGeometry（Type='triangle' 是 LO 内建的预设几何名，与形状库里的三角形
  // 同一条 preset）。位置尺寸缺省值（磅）：left/top=100, width=200, height=150。
  slide_add_shape(p) {
    const r0 = resolvePage(p);
    if (r0.error) return slideFail(r0.error);
    const type = p && p.shapeType != null ? String(p.shapeType).trim().toLowerCase() : '';
    const SHAPE_SERVICE = {
      rectangle: 'com.sun.star.drawing.RectangleShape',
      ellipse: 'com.sun.star.drawing.EllipseShape',
      line: 'com.sun.star.drawing.LineShape',
    };
    const isTriangle = type === 'triangle';
    const service = isTriangle ? 'com.sun.star.drawing.CustomShape' : SHAPE_SERVICE[type];
    if (!service) return slideFail('未知 shapeType: ' + type + '（支持 rectangle/ellipse/triangle/line）');
    const leftPt = p && p.left != null ? Number(p.left) : 100;
    const topPt = p && p.top != null ? Number(p.top) : 100;
    const widthPt = p && p.width != null ? Number(p.width) : 200;
    const heightPt = p && p.height != null ? Number(p.height) : 150;
    let shape;
    try { shape = xModel.createInstance(service); } catch (e) { return slideFail('创建形状失败: ' + errStr(e)); }
    try { r0.page.add(shape); } catch (e) { return slideFail('添加形状到页面失败: ' + errStr(e)); }
    try {
      shape.setSize(new css.awt.Size({ Width: ptToMm100(widthPt), Height: ptToMm100(heightPt) }));
      shape.setPosition(new css.awt.Point({ X: ptToMm100(leftPt), Y: ptToMm100(topPt) }));
    } catch (e) { return slideFail('设置形状位置尺寸失败: ' + errStr(e)); }
    if (isTriangle) {
      try { shape.setPropertyValue('CustomShapeGeometry', [mkProp('Type', 'triangle')]); }
      catch (e) { return slideFail('设置三角形几何失败: ' + errStr(e)); }
    }
    if (p && p.fillColor != null) {
      const c = parseColor(p.fillColor);
      if (c != null) { try { shape.setPropertyValue('FillColor', c); } catch (e) {} }
    }
    if (p && p.text != null && String(p.text) !== '') {
      try { shape.getText().setString(String(p.text)); } catch (e) {}
    }
    ensureShapeNames(r0.page);
    let name = ''; try { name = shape.getName(); } catch (e) {}
    try { if (ctrl && ctrl.select) ctrl.select(shape); } catch (e) {}
    return { success: true, shapeName: name };
  },
  // [幻灯片·写] 按 shapeName 精确删除一个形状。
  slide_delete_shape(p) {
    const r0 = resolvePage(p);
    if (r0.error) return slideFail(r0.error);
    ensureShapeNames(r0.page);
    const rs = resolveShape(r0.page, p);
    if (rs.error) return slideFail(rs.error);
    try { r0.page.remove(rs.shape); } catch (e) { return slideFail('删除形状失败: ' + errStr(e)); }
    return { success: true, deleted: rs.name };
  },
  // [幻灯片·写] 移动/改尺寸一个形状（AI 逐步调排版）。left/top/width/height 均可选，
  // 缺省保留原值；返回 before/after 供调用方核对实际生效值。
  slide_set_shape_geometry(p) {
    const r0 = resolvePage(p);
    if (r0.error) return slideFail(r0.error);
    if (!(p && p.shapeName)) return slideFail('缺少 shapeName 参数');
    ensureShapeNames(r0.page);
    const rs = resolveShape(r0.page, p);
    if (rs.error) return slideFail(rs.error);
    const shape = rs.shape;
    let beforePos = null, beforeSize = null;
    try { beforePos = shape.getPosition(); beforeSize = shape.getSize(); } catch (e) {}
    const before = {
      left: beforePos ? hmmToPt(beforePos.X) : null, top: beforePos ? hmmToPt(beforePos.Y) : null,
      width: beforeSize ? hmmToPt(beforeSize.Width) : null, height: beforeSize ? hmmToPt(beforeSize.Height) : null,
    };
    if (p.width != null || p.height != null) {
      const w = p.width != null ? ptToMm100(Number(p.width)) : (beforeSize ? beforeSize.Width : 0);
      const h = p.height != null ? ptToMm100(Number(p.height)) : (beforeSize ? beforeSize.Height : 0);
      try { shape.setSize(new css.awt.Size({ Width: w, Height: h })); }
      catch (e) { return slideFail('设置形状尺寸失败: ' + errStr(e)); }
    }
    if (p.left != null || p.top != null) {
      const x = p.left != null ? ptToMm100(Number(p.left)) : (beforePos ? beforePos.X : 0);
      const y = p.top != null ? ptToMm100(Number(p.top)) : (beforePos ? beforePos.Y : 0);
      try { shape.setPosition(new css.awt.Point({ X: x, Y: y })); }
      catch (e) { return slideFail('设置形状位置失败: ' + errStr(e)); }
    }
    let afterPos = null, afterSize = null;
    try { afterPos = shape.getPosition(); afterSize = shape.getSize(); } catch (e) {}
    const after = {
      left: afterPos ? hmmToPt(afterPos.X) : null, top: afterPos ? hmmToPt(afterPos.Y) : null,
      width: afterSize ? hmmToPt(afterSize.Width) : null, height: afterSize ? hmmToPt(afterSize.Height) : null,
    };
    return { success: true, before: before, after: after };
  },
  // ==================== 演示文稿原语（slide_*，Phase 3：格式与表格） ====================
  // 设计依据同上 §4.2（原语表 16-20；slide_format_shape/slide_table_set_style 是
  // 任务方直接点名要补的两项，不在原 20 个原语表里，随 Phase 3 一并实现）。
  // [幻灯片·写] 设置形状文字的字体/字号/粗斜体/下划线/删除线/颜色/段落对齐。
  // 不传 anchorText 格式化整个形状文字；传了则只格式化第一处命中该子串的文字。
  slide_format_text(p) {
    const r0 = resolvePage(p);
    if (r0.error) return slideFail(r0.error);
    if (!(p && p.shapeName)) return slideFail('缺少 shapeName 参数（先用 slide_get_page 查看该页形状名）');
    ensureShapeNames(r0.page);
    const rs = resolveShape(r0.page, p);
    if (rs.error) return slideFail(rs.error);
    if (shapeKind(rs.shape) === 'table') return slideError('SLIDE_TABLE_TEXT_TOOL_REQUIRED');
    let xText; try { xText = rs.shape.getText(); } catch (e) { return slideFail('该形状不支持文字: ' + errStr(e)); }
    const anchorText = p && p.anchorText != null && String(p.anchorText) !== '' ? String(p.anchorText) : null;
    let cur;
    if (anchorText) {
      let full = ''; try { full = xText.getString() || ''; } catch (e) {}
      const idx = full.indexOf(anchorText);
      if (idx === -1) return slideFail('形状文字中未找到: ' + anchorText);
      try {
        cur = xText.createTextCursor();
        cur.gotoStart(false);
        if (idx > 0 && !cur.goRight(idx, false)) return slideFail('定位查找文字起点失败');
        if (!cur.goRight(anchorText.length, true)) return slideFail('选中查找文字失败');
      } catch (e) { return slideFail('定位查找文字失败: ' + errStr(e)); }
    } else {
      try { cur = xText.createTextCursor(); cur.gotoStart(false); cur.gotoEnd(true); }
      catch (e) { return slideFail('选中形状全部文字失败: ' + errStr(e)); }
      if ((cur.getString() || '').length === 0) {
        if (rs.shape && typeof rs.shape.setPropertyValue === 'function') cur = rs.shape;
        else return slideFail('该形状没有文字，无法格式化');
      }
    }
    // Validate all paragraph inputs before any character or paragraph mutation.
    const numericParagraphKeys = ['lineSpacingValue', 'spaceBeforePt', 'spaceAfterPt',
      'spaceBeforeLines', 'spaceAfterLines', 'firstLineIndentPt', 'firstLineIndentChars',
      'leftIndentPt', 'leftIndentChars', 'rightIndentPt'];
    for (const key of numericParagraphKeys) {
      if (p[key] != null && (!Number.isFinite(Number(p[key])) ||
        (key.startsWith('space') && Number(p[key]) < 0))) {
        return slideError('SLIDE_INVALID_PARAGRAPH_FORMAT', { parameter: key });
      }
    }
    // LOWA's PPTX export drops nonzero ParaRightMargin; do not report an edit
    // that disappears when the presentation is saved and reopened.
    if (p.rightIndentPt != null && Number(p.rightIndentPt) !== 0)
      return slideError('SLIDE_RIGHT_INDENT_UNSUPPORTED', { parameter: 'rightIndentPt' });
    if (p.lineSpacingValue != null && p.lineSpacingMode == null)
      return slideError('SLIDE_INVALID_PARAGRAPH_FORMAT', { parameter: 'lineSpacingMode' });
    const parsedSpacing = p.lineSpacingMode != null ? parseLineSpacingSpec(p.lineSpacingMode, p.lineSpacingValue) : null;
    if (parsedSpacing && (parsedSpacing.error || !Number.isFinite(parsedSpacing.ls.Height) || parsedSpacing.ls.Height > 32767))
      return slideError('SLIDE_INVALID_PARAGRAPH_FORMAT', { parameter: 'lineSpacingMode' });
    const applied = {};
    if (p.fontName != null) { setCharProp(cur, 'CharFontName', String(p.fontName)); applied.fontName = String(p.fontName); }
    // dev-board#2519：只设一种文字的字体（西文同时设复杂文种，同 Writer format_selection）。
    if (p.fontNameWestern != null) {
      cur.setPropertyValue('CharFontName', String(p.fontNameWestern));
      try { cur.setPropertyValue('CharFontNameComplex', String(p.fontNameWestern)); } catch (e) {}
      applied.fontNameWestern = String(p.fontNameWestern);
    }
    if (p.fontNameAsian != null) { cur.setPropertyValue('CharFontNameAsian', String(p.fontNameAsian)); applied.fontNameAsian = String(p.fontNameAsian); }
    if (p.fontSize != null) { setCharProp(cur, 'CharHeight', Number(p.fontSize)); applied.fontSize = Number(p.fontSize); }
    if (p.bold != null) { setCharProp(cur, 'CharWeight', p.bold ? css.awt.FontWeight.BOLD : css.awt.FontWeight.NORMAL); applied.bold = !!p.bold; }
    if (p.italic != null) { setCharProp(cur, 'CharPosture', p.italic ? css.awt.FontSlant.ITALIC : css.awt.FontSlant.NONE); applied.italic = !!p.italic; }
    if (p.underline != null) {
      const U = css.awt.FontUnderline;
      const m = { none: U.NONE, single: U.SINGLE, double: U.DOUBLE, dotted: U.DOTTED, wave: U.WAVE };
      const v = m[String(p.underline).toLowerCase()];
      if (v == null) return slideFail('未知 underline: ' + p.underline + '（支持 none/single/double/dotted/wave）');
      try { cur.setPropertyValue('CharUnderline', v); applied.underline = String(p.underline).toLowerCase(); }
      catch (e) { return slideFail('设置下划线失败: ' + errStr(e)); }
    }
    const strikeIn = p.strikethrough != null ? p.strikethrough : p.strikeout;
    if (strikeIn != null) {
      try { cur.setPropertyValue('CharStrikeout', strikeIn ? css.awt.FontStrikeout.SINGLE : css.awt.FontStrikeout.NONE); applied.strikethrough = !!strikeIn; }
      catch (e) { return slideFail('设置删除线失败: ' + errStr(e)); }
    }
    if (p.color != null) {
      const c = parseColor(p.color, { auto: -1 });
      if (c == null) return slideFail('颜色格式非法: ' + p.color + '（用 #RRGGBB 或 auto）');
      try { setCharColor(cur, c); applied.color = String(p.color); }
      catch (e) { return slideFail('设置颜色失败: ' + errStr(e)); }
    }
    if (p.alignment != null) {
      const A = css.style.ParagraphAdjust;
      const m2 = { left: A.LEFT, right: A.RIGHT, center: A.CENTER, justify: A.BLOCK };
      const v2 = m2[String(p.alignment).toLowerCase()];
      if (v2 == null) return slideFail('未知 alignment: ' + p.alignment + '（支持 left/right/center/justify）');
      try { cur.setPropertyValue('ParaAdjust', v2); applied.alignment = String(p.alignment).toLowerCase(); }
      catch (e) { return slideFail('设置对齐失败: ' + errStr(e)); }
    }
    try {
      if (parsedSpacing) {
        cur.setPropertyValue('ParaLineSpacing', new css.style.LineSpacing(parsedSpacing.ls));
        applied.lineSpacing = parsedSpacing.label;
      }
      const needsRelativeUnit = [p.spaceBeforeLines, p.spaceAfterLines, p.firstLineIndentChars, p.leftIndentChars].some(v => v != null);
      const charPt = needsRelativeUnit ? effectiveCharHeightPt(cur, cur) : 1;
      for (const [ptKey, relativeKey, property, factor, relativeFirst] of [
        ['spaceBeforePt', 'spaceBeforeLines', 'ParaTopMargin', charPt * 1.2, false],
        ['spaceAfterPt', 'spaceAfterLines', 'ParaBottomMargin', charPt * 1.2, false],
        ['firstLineIndentPt', 'firstLineIndentChars', 'ParaFirstLineIndent', charPt, true],
        ['leftIndentPt', 'leftIndentChars', 'ParaLeftMargin', charPt, true],
        ['rightIndentPt', null, 'ParaRightMargin', 1, false]
      ]) {
        const key = relativeFirst && p[relativeKey] != null ? relativeKey : p[ptKey] != null ? ptKey : relativeKey;
        if (key && p[key] != null) {
          cur.setPropertyValue(property, ptToMm100(Number(p[key]) * (key === ptKey ? 1 : factor)));
          applied[key] = Number(p[key]);
        }
      }
    } catch (e) { return slideError('SLIDE_PARAGRAPH_FORMAT_FAILED', { detail: errStr(e), applied }); }
    if (Object.keys(applied).length === 0) return slideFail('未给出任何格式参数');
    return { success: true, shapeName: rs.name, applied: applied };
  },
  // [幻灯片·写] 设置形状的填充色/边框颜色与粗细/透明度。noFill/noLine 取消填充/边框。
  slide_format_shape(p) {
    const r0 = resolvePage(p);
    if (r0.error) return slideFail(r0.error);
    if (!(p && p.shapeName)) return slideFail('缺少 shapeName 参数（先用 slide_get_page 查看该页形状名）');
    ensureShapeNames(r0.page);
    const rs = resolveShape(r0.page, p);
    if (rs.error) return slideFail(rs.error);
    const shape = rs.shape;
    // FillStyle/LineStyle 枚举名防御式取值（同 applyTableBorders 里 BorderLineStyle
    // 的既有口径）——本次调研未在真机上逐值核对 css.drawing 命名空间是否已在这个
    // 引擎构建里可用，取不到就退回 idl 已知的数值常量，不让整个原语因为枚举取值
    // 失败而报错。
    const FILL_STYLE = (css.drawing && css.drawing.FillStyle) || { NONE: 0, SOLID: 1 };
    const LINE_STYLE = (css.drawing && css.drawing.LineStyle) || { NONE: 0, SOLID: 1 };
    const applied = {};
    if (p.noFill === true) {
      try { shape.setPropertyValue('FillStyle', FILL_STYLE.NONE); applied.noFill = true; }
      catch (e) { return slideFail('取消填充失败: ' + errStr(e)); }
    } else if (p.fillColor != null) {
      const c = parseColor(p.fillColor);
      if (c == null) return slideFail('fillColor 格式非法: ' + p.fillColor + '（用 #RRGGBB）');
      try { shape.setPropertyValue('FillStyle', FILL_STYLE.SOLID); shape.setPropertyValue('FillColor', c); applied.fillColor = String(p.fillColor); }
      catch (e) { return slideFail('设置填充色失败: ' + errStr(e)); }
    }
    if (p.noLine === true) {
      try { shape.setPropertyValue('LineStyle', LINE_STYLE.NONE); applied.noLine = true; }
      catch (e) { return slideFail('取消边框失败: ' + errStr(e)); }
    } else if (p.lineColor != null) {
      const c = parseColor(p.lineColor);
      if (c == null) return slideFail('lineColor 格式非法: ' + p.lineColor + '（用 #RRGGBB）');
      try { shape.setPropertyValue('LineStyle', LINE_STYLE.SOLID); shape.setPropertyValue('LineColor', c); applied.lineColor = String(p.lineColor); }
      catch (e) { return slideFail('设置边框颜色失败: ' + errStr(e)); }
    }
    if (p.lineWidthPt != null) {
      try { shape.setPropertyValue('LineWidth', ptToMm100(Number(p.lineWidthPt))); applied.lineWidthPt = Number(p.lineWidthPt); }
      catch (e) { return slideFail('设置边框粗细失败: ' + errStr(e)); }
    }
    if (p.fillTransparency != null) {
      const t = Math.max(0, Math.min(100, Math.round(Number(p.fillTransparency))));
      try { shape.setPropertyValue('FillTransparence', shortAny(t)); applied.fillTransparency = t; }
      catch (e) { return slideFail('设置填充透明度失败: ' + errStr(e)); }
    }
    if (Object.keys(applied).length === 0) return slideFail('未给出任何样式参数（fillColor/noFill/lineColor/noLine/lineWidthPt/fillTransparency 至少给一个）');
    return { success: true, shapeName: rs.name, applied: applied };
  },
  // [幻灯片·写] 插入一张表格形状。rowsJson（后端已解析为二维数组）给出时按其行列数
  // 建表并写满；否则按 rows/cols（默认各 2）建空表。新建的 TableShape 默认行列数
  // 未知，统一按"当前行列数 vs 目标行列数"的差值调用 insertByIndex/removeByIndex
  // 补齐（与 doc_table_add_row/col 同一 XTableRows/XTableColumns 接口）。
  slide_add_table(p) {
    const r0 = resolvePage(p);
    if (r0.error) return slideFail(r0.error);
    const rowsData = p && Array.isArray(p.rowsJson) ? p.rowsJson : null;
    if (rowsData != null && (!rowsData.length || rowsData.some(row =>
      !Array.isArray(row) || !row.length || row.length !== rowsData[0].length))) {
      return slideError('SLIDE_INVALID_TABLE_DATA');
    }
    let rowCount, colCount;
    if (rowsData) { rowCount = rowsData.length; colCount = rowsData[0].length; }
    else {
      rowCount = p && p.rows != null ? Math.max(1, Math.round(Number(p.rows))) : 2;
      colCount = p && p.cols != null ? Math.max(1, Math.round(Number(p.cols))) : 2;
    }
    if (rowCount > 50 || colCount > 20) return slideFail('表格过大（上限 50 行 × 20 列）');
    let shape;
    try { shape = xModel.createInstance('com.sun.star.drawing.TableShape'); }
    catch (e) { return slideFail('创建表格形状失败: ' + errStr(e)); }
    try { r0.page.add(shape); } catch (e) { return slideFail('添加表格到页面失败: ' + errStr(e)); }
    const leftPt = p && p.left != null ? Number(p.left) : 100;
    const topPt = p && p.top != null ? Number(p.top) : 100;
    const widthPt = p && p.width != null ? Number(p.width) : 400;
    const heightPt = p && p.height != null ? Number(p.height) : 200;
    try {
      shape.setSize(new css.awt.Size({ Width: ptToMm100(widthPt), Height: ptToMm100(heightPt) }));
      shape.setPosition(new css.awt.Point({ X: ptToMm100(leftPt), Y: ptToMm100(topPt) }));
    } catch (e) { return slideFail('设置表格位置尺寸失败: ' + errStr(e)); }
    let table;
    try { table = shape.getPropertyValue('Model'); } catch (e) { return slideFail('读取表格模型失败: ' + errStr(e)); }
    if (!table) return slideFail('表格模型不可用（引擎未返回 Model）');
    try {
      const curRows = table.getRows().getCount();
      if (rowCount > curRows) table.getRows().insertByIndex(curRows, rowCount - curRows);
      else if (rowCount < curRows) table.getRows().removeByIndex(rowCount, curRows - rowCount);
      const curCols = table.getColumns().getCount();
      if (colCount > curCols) table.getColumns().insertByIndex(curCols, colCount - curCols);
      else if (colCount < curCols) table.getColumns().removeByIndex(colCount, curCols - colCount);
    } catch (e) { return slideFail('调整表格行列数失败: ' + errStr(e)); }
    const afterRows = table.getRows().getCount(), afterCols = table.getColumns().getCount();
    if (afterRows !== rowCount || afterCols !== colCount) {
      return slideFail('表格行列数调整未生效（目标 ' + rowCount + '×' + colCount + '，实际 ' + afterRows + '×' + afterCols + '）');
    }
    ensureShapeNames(r0.page);
    let name = ''; try { name = shape.getName(); } catch (e) {}
    if (rowsData) {
      for (let rIdx = 0; rIdx < rowCount; rIdx++) {
        for (let cIdx = 0; cIdx < colCount; cIdx++) {
          const v = rowsData[rIdx][cIdx];
          try { table.getCellByPosition(cIdx, rIdx).setString(v == null ? '' : String(v)); }
          catch (e) { return slideError('SLIDE_TABLE_WRITE_PARTIAL', { created: true, retryable: false, shapeName: name, row: rIdx, col: cIdx, detail: errStr(e) }); }
        }
      }
    }
    try {
      // Inserted rows inherit the original full-table height. Normalize only after
      // all rows, columns and content exist; text may impose a larger minimum.
      for (let c = 0; c < colCount; c++) table.getColumns().getByIndex(c).setPropertyValue('Width', ptToMm100(widthPt / colCount));
      for (let r = 0; r < rowCount; r++) table.getRows().getByIndex(r).setPropertyValue('Height', ptToMm100(heightPt / rowCount));
    const actualSize = shape.getSize();
    const actualWidth = hmmToPt(actualSize.Width), actualHeight = hmmToPt(actualSize.Height);
    const rowHeightsPt = Array.from({ length: rowCount }, (_, r) => hmmToPt(table.getRows().getByIndex(r).getPropertyValue('Height')));
    const columnWidthsPt = Array.from({ length: colCount }, (_, c) => hmmToPt(table.getColumns().getByIndex(c).getPropertyValue('Width')));
    try { if (ctrl && ctrl.select) ctrl.select(shape); } catch (e) {}
    return { success: true, shapeName: name, rows: rowCount, cols: colCount,
      width: actualWidth, height: actualHeight, rowHeightsPt, columnWidthsPt,
      exceedsRequestedSize: actualWidth > widthPt + 0.1 || actualHeight > heightPt + 0.1 };
    } catch (e) { return slideError('SLIDE_TABLE_SIZE_PARTIAL', { created: true, retryable: false, shapeName: name, detail: errStr(e) }); }
  },
  // [幻灯片·看] 读一张表格形状为二维数组。不传 shapeName 要求该页只有一张表格。
  slide_table_read(p) {
    const r0 = resolvePage(p);
    if (r0.error) return slideFail(r0.error);
    const rt = resolveSlideTable(r0.page, p);
    if (rt.error) return slideFail(rt.error);
    let rows = 0, cols = 0;
    try { rows = rt.table.getRows().getCount(); cols = rt.table.getColumns().getCount(); }
    catch (e) { return slideFail('读取表格行列数失败: ' + errStr(e)); }
    const maxRows = Math.min(rows, Math.max(1, Number(p && p.maxRows) || 50));
    const maxCols = Math.min(cols, Math.max(1, Number(p && p.maxCols) || 20));
    const cells = [];
    for (let rIdx = 0; rIdx < maxRows; rIdx++) {
      const line = [];
      for (let cIdx = 0; cIdx < maxCols; cIdx++) {
        let v = ''; try { v = rt.table.getCellByPosition(cIdx, rIdx).getString() || ''; } catch (e) {}
        line.push(v);
      }
      cells.push(line);
    }
    let rowHeightsPt = null, columnWidthsPt = null;
    try { rowHeightsPt = Array.from({ length: rows }, (_, r) => hmmToPt(rt.table.getRows().getByIndex(r).getPropertyValue('Height'))); } catch (e) {}
    try { columnWidthsPt = Array.from({ length: cols }, (_, c) => hmmToPt(rt.table.getColumns().getByIndex(c).getPropertyValue('Width'))); } catch (e) {}
    return {
      success: true, shapeName: rt.shapeName, rows: rows, cols: cols, cells: cells,
      rowHeightsPt, columnWidthsPt,
      truncated: maxRows < rows || maxCols < cols,
    };
  },
  // [幻灯片·写] 改一张表格形状的一格文本。row/col 均 0 开始。不传 shapeName 要求
  // 该页只有一张表格。Impress 表格没有修订机制，写入直接生效。
  slide_table_set_cell(p) {
    const r0 = resolvePage(p);
    if (r0.error) return slideFail(r0.error);
    const rt = resolveSlideTable(r0.page, p);
    if (rt.error) return slideFail(rt.error);
    if (p == null || p.row == null || p.col == null) return slideFail('缺少 row/col 参数（均 0 开始）');
    const rowIdx = Number(p.row), colIdx = Number(p.col);
    let rows = 0, cols = 0;
    try { rows = rt.table.getRows().getCount(); cols = rt.table.getColumns().getCount(); }
    catch (e) { return slideFail('读取表格行列数失败: ' + errStr(e)); }
    if (!Number.isFinite(rowIdx) || rowIdx < 0 || rowIdx >= rows) return slideFail('row 越界: ' + p.row + '（表格共 ' + rows + ' 行，0 开始）');
    if (!Number.isFinite(colIdx) || colIdx < 0 || colIdx >= cols) return slideFail('col 越界: ' + p.col + '（表格共 ' + cols + ' 列，0 开始）');
    let cell;
    try { cell = rt.table.getCellByPosition(colIdx, rowIdx); } catch (e) { return slideFail('定位单元格失败: ' + errStr(e)); }
    let previous = ''; try { previous = cell.getString() || ''; } catch (e) {}
    const text = p.text != null ? String(p.text) : '';
    try { cell.setString(text); } catch (e) { return slideFail('写入单元格失败: ' + errStr(e)); }
    return { success: true, shapeName: rt.shapeName, row: rowIdx, col: colIdx, previous: previous };
  },
  // [幻灯片·写] 表格整体样式：表头加粗/边框/列宽。三项互相独立、各自尽力而为——
  // Impress 表格的 UNO API 面比 Word/Calc 窄得多（本次实施调研没有查到 Impress
  // 表格单元格是否真的暴露 Top/BottomBorder 或列的 Width 属性），每项都用
  // try/catch 隔离，失败的项如实在返回值里报 applied:false 加原因，不装作成功。
  slide_table_set_style(p) {
    const r0 = resolvePage(p);
    if (r0.error) return slideFail(r0.error);
    const rt = resolveSlideTable(r0.page, p);
    if (rt.error) return slideFail(rt.error);
    const table = rt.table;
    let rows = 0, cols = 0;
    try { rows = table.getRows().getCount(); cols = table.getColumns().getCount(); }
    catch (e) { return slideFail('读取表格行列数失败: ' + errStr(e)); }
    const firstRow = p.row == null ? 0 : Number(p.row), firstCol = p.col == null ? 0 : Number(p.col);
    const lastRow = p.endRow == null ? (p.row == null ? rows - 1 : firstRow) : Number(p.endRow);
    const lastCol = p.endCol == null ? (p.col == null ? cols - 1 : firstCol) : Number(p.endCol);
    const cellFormatKeys = ['fontName', 'fontSize', 'bold', 'color', 'fillColor', 'alignment'];
    const hasCellFormat = cellFormatKeys.some(key => p[key] != null);
    const color = p.color == null ? null : parseColor(p.color);
    const fill = p.fillColor == null ? null : parseColor(p.fillColor);
    const alignment = p.alignment == null ? null : ({ left: css.style.ParagraphAdjust.LEFT,
      center: css.style.ParagraphAdjust.CENTER, right: css.style.ParagraphAdjust.RIGHT,
      justify: css.style.ParagraphAdjust.BLOCK })[String(p.alignment).toLowerCase()];
    if (![firstRow, firstCol, lastRow, lastCol].every(Number.isInteger) || firstRow < 0 || firstCol < 0 ||
      lastRow < firstRow || lastCol < firstCol || lastRow >= rows || lastCol >= cols ||
      (p.fontName != null && !String(p.fontName).trim()) ||
      (p.fontSize != null && (!Number.isFinite(Number(p.fontSize)) || Number(p.fontSize) <= 0)) ||
      (p.color != null && color == null) || (p.fillColor != null && fill == null) ||
      (p.alignment != null && alignment == null)) return slideError('SLIDE_INVALID_CELL_FORMAT');
    if (p.rowHeightsPt != null && (!Array.isArray(p.rowHeightsPt) || !p.rowHeightsPt.length ||
      p.rowHeightsPt.some(h => h == null || !Number.isFinite(Number(h)) || Number(h) <= 0)))
      return slideError('SLIDE_INVALID_CELL_FORMAT');
    // Validate legacy options too before any cell formatting can mutate the table.
    if ((p.borderColor != null && parseColor(p.borderColor, { black: 0 }) == null) ||
      (p.borderWidthPt != null && (!Number.isFinite(Number(p.borderWidthPt)) || Number(p.borderWidthPt) < 0)) ||
      (p.headerFill != null && String(p.headerFill).toLowerCase() !== 'none' && parseColor(p.headerFill) == null) ||
      (p.columnWidthsPt != null && (!Array.isArray(p.columnWidthsPt) || !p.columnWidthsPt.length ||
        p.columnWidthsPt.some(w => w == null || !Number.isFinite(Number(w)) || Number(w) <= 0))))
      return slideError('SLIDE_INVALID_CELL_FORMAT');
    const result = { success: true, shapeName: rt.shapeName };
    let didAnything = false;

    if (hasCellFormat) {
      didAnything = true;
      let cellsOk = 0;
      for (let r = firstRow; r <= lastRow; r++) {
        for (let c = firstCol; c <= lastCol; c++) {
          try {
            const cell = table.getCellByPosition(c, r);
            if (fill != null) {
              cell.setPropertyValue('FillStyle', css.drawing.FillStyle.SOLID);
              cell.setPropertyValue('FillColor', fill);
            }
            if (cellFormatKeys.some(key => key !== 'fillColor' && p[key] != null)) {
              let cur;
              try { cur = cell.createTextCursor(); } catch (e) { cur = cell.getText().createTextCursor(); }
              cur.gotoStart(false); cur.gotoEnd(true);
              if (p.fontName != null) setCharProp(cur, 'CharFontName', String(p.fontName));
              if (p.fontSize != null) setCharProp(cur, 'CharHeight', Number(p.fontSize));
              if (p.bold != null) setCharProp(cur, 'CharWeight', p.bold ? css.awt.FontWeight.BOLD : css.awt.FontWeight.NORMAL);
              if (color != null) setCharColor(cur, color);
              if (alignment != null) cur.setPropertyValue('ParaAdjust', alignment);
            }
            cellsOk++;
          } catch (e) { return slideError('SLIDE_CELL_FORMAT_PARTIAL', { cellsOk, row: r, col: c, shapeName: rt.shapeName, outcomeUnknown: true, retryable: false, detail: errStr(e) }); }
        }
      }
      result.cells = { row: firstRow, col: firstCol, endRow: lastRow, endCol: lastCol, cellsOk };
    }

    if (p && p.headerBold != null) {
      didAnything = true;
      const want = !!p.headerBold;
      let ok = 0, fail = 0;
      for (let c = 0; c < cols; c++) {
        try {
          const cell = table.getCellByPosition(c, 0);
          let cur;
          try { cur = cell.createTextCursor(); }
          catch (e1) { cur = cell.getText().createTextCursor(); }
          cur.gotoStart(false); cur.gotoEnd(true);
          setCharProp(cur, 'CharWeight', want ? css.awt.FontWeight.BOLD : css.awt.FontWeight.NORMAL);
          ok++;
        } catch (e) { fail++; }
      }
      result.headerBold = { applied: ok > 0, cellsOk: ok, cellsFailed: fail };
      if (ok === 0) result.headerBold.note = '表格单元格文字光标获取失败（cell.createTextCursor / cell.getText().createTextCursor 均失败），表头加粗未生效';
    }

    if (p && (p.borderWidthPt != null || p.borderColor != null)) {
      didAnything = true;
      const widthMm = p.borderWidthPt != null ? ptToMm100(Number(p.borderWidthPt)) : ptToMm100(1);
      const colorNum = p.borderColor != null ? parseColor(p.borderColor, { black: 0 }) : 0;
      const solid = (css.table.BorderLineStyle && css.table.BorderLineStyle.SOLID != null) ? css.table.BorderLineStyle.SOLID : 0;
      let bl;
      try { bl = new css.table.BorderLine2({ Color: colorNum == null ? 0 : colorNum, LineWidth: widthMm, LineStyle: solid }); }
      catch (e) { return slideError('SLIDE_CELL_FORMAT_PARTIAL', { shapeName: rt.shapeName, outcomeUnknown: true, retryable: false, detail: errStr(e) }); }
      let ok = 0, fail = 0;
      for (let rIdx = 0; rIdx < rows; rIdx++) {
        for (let cIdx = 0; cIdx < cols; cIdx++) {
          try {
            const cell = table.getCellByPosition(cIdx, rIdx);
            cell.setPropertyValue('TopBorder', bl);
            cell.setPropertyValue('BottomBorder', bl);
            cell.setPropertyValue('LeftBorder', bl);
            cell.setPropertyValue('RightBorder', bl);
            ok++;
          } catch (e) { fail++; }
        }
      }
      result.borders = { applied: ok > 0, cellsOk: ok, cellsFailed: fail };
      if (ok === 0) result.borders.note = 'Impress 表格单元格未暴露 Top/Bottom/Left/RightBorder 属性（引擎不支持或本 API 路径不适用），边框设置未生效';
    }

    if (p && p.headerFill != null) {
      didAnything = true;
      const fillVal = String(p.headerFill).toLowerCase() === 'none' ? -1 : parseColor(p.headerFill);
      const FILL_STYLE = (css.drawing && css.drawing.FillStyle) || { NONE: 0, SOLID: 1 };
      let ok = 0, fail = 0;
      for (let c = 0; c < cols; c++) {
        try {
          const cell = table.getCellByPosition(c, 0);
          if (fillVal === -1) cell.setPropertyValue('FillStyle', FILL_STYLE.NONE);
          else { cell.setPropertyValue('FillStyle', FILL_STYLE.SOLID); cell.setPropertyValue('FillColor', fillVal); }
          ok++;
        } catch (e) { fail++; }
      }
      result.headerFill = { applied: ok > 0, cellsOk: ok, cellsFailed: fail };
    }

    if (p && Array.isArray(p.columnWidthsPt)) {
      didAnything = true;
      let ok = 0, fail = 0;
      const n = Math.min(p.columnWidthsPt.length, cols);
      for (let i = 0; i < n; i++) {
        const wPt = Number(p.columnWidthsPt[i]);
        try { table.getColumns().getByIndex(i).setPropertyValue('Width', ptToMm100(wPt)); ok++; }
        catch (e) { fail++; }
      }
      result.columnWidths = { applied: ok > 0, colsOk: ok, colsFailed: fail };
      if (ok === 0) result.columnWidths.note = 'Impress 表格列未暴露可写的 Width 属性（引擎不支持），列宽设置未生效';
    }

    if (Array.isArray(p.rowHeightsPt)) {
      didAnything = true;
      let rowsOk = 0;
      try {
        for (let r = 0; r < Math.min(rows, p.rowHeightsPt.length); r++) {
          table.getRows().getByIndex(r).setPropertyValue('Height', ptToMm100(p.rowHeightsPt[r]));
          rowsOk++;
        }
        result.rowHeights = { rowsOk, actualPt: Array.from({ length: rows }, (_, r) =>
          hmmToPt(table.getRows().getByIndex(r).getPropertyValue('Height'))) };
      } catch (e) { return slideError('SLIDE_ROW_HEIGHT_FAILED', { rowsOk, shapeName: rt.shapeName, outcomeUnknown: true, retryable: false, detail: errStr(e) }); }
    }

    if (!didAnything) return slideFail('未给出任何样式参数（headerBold / borderWidthPt+borderColor / columnWidthsPt 至少给一个）');
    if ([result.headerBold, result.borders, result.headerFill, result.columnWidths]
      .some(receipt => receipt && (receipt.cellsFailed > 0 || receipt.colsFailed > 0))) {
      return slideError('SLIDE_CELL_FORMAT_PARTIAL', { shapeName: rt.shapeName,
        outcomeUnknown: true, retryable: false, applied: result });
    }
    return result;
  },
  // [幻灯片·写] 在指定页查找文字并加超链接。优先走与 Writer 的
  // set_hyperlink_at_anchor 同一实现口径：直接在选中范围上设 HyperLinkURL 字符
  // 属性。**真机实测（r4，e2e 组 23）：Impress 的 drawing.Text 不支持这个字符
  // 属性**（`UnknownPropertyException`，与 spec 调研阶段"drawing.Text 尽量复刻
  // Writer 功能"的预期不符，字符级超链接在这个引擎构建上不可行）——退回 spec
  // 备选方案：整个形状的交互动作 `OnClick=ClickAction.DOCUMENT` + `Bookmark=url`
  // （Impress UI「交互」面板同款机制），点击形状任意位置都会跳转，不再是"只有
  // 命中文字可点"这个更精确的粒度。返回值 via 字段区分两种情形（'HyperLinkURL'
  // 精确到字符 / 'shape-click-action' 整个形状降级），note 字段在降级时如实说明，
  // 不装作达成了字符级精度。只在非表格形状的文字里查找，命中第一处即返回。
  slide_set_hyperlink(p) {
    const r0 = resolvePage(p);
    if (r0.error) return slideFail(r0.error);
    let searchText = p && p.searchText != null ? String(p.searchText) : '';
    const url = p && p.url != null ? String(p.url) : '';
    if (!url) return slideFail('缺少 url 参数');
    if (!/^https?:\/\//i.test(url)) return slideFail('url 仅支持 http/https: ' + url);
    ensureShapeNames(r0.page);
    if (!searchText && p && p.shapeName) {
      const rs = resolveShape(r0.page, p);
      if (!rs.error && rs.shape) {
        try {
          const CA = (css.presentation && css.presentation.ClickAction) || { DOCUMENT: 6 };
          rs.shape.setPropertyValue('OnClick', CA.DOCUMENT);
          rs.shape.setPropertyValue('Bookmark', url);
          return { success: true, shapeName: rs.name, url: url, via: 'shape-click-action' };
        } catch (e) { return slideFail('设置超链接失败: ' + errStr(e)); }
      }
    }
    if (!searchText) return slideFail('缺少 searchText 参数');
    const n = r0.page.getCount();
    for (let i = 0; i < n; i++) {
      let shape; try { shape = r0.page.getByIndex(i); } catch (e) { continue; }
      if (shapeKind(shape) === 'table') continue; // 表格单元格内超链接本期不做
      let xText; try { xText = shape.getText(); } catch (e) { continue; }
      let full = ''; try { full = xText.getString() || ''; } catch (e) { continue; }
      const idx = full.indexOf(searchText);
      if (idx === -1) continue;
      let name = ''; try { name = shape.getName(); } catch (e) {}
      try {
        const cur = xText.createTextCursor();
        cur.gotoStart(false);
        if (idx > 0 && !cur.goRight(idx, false)) return slideFail('定位查找文字起点失败');
        if (!cur.goRight(searchText.length, true)) return slideFail('选中查找文字失败');
        cur.setPropertyValue('HyperLinkURL', url);
        return { success: true, shapeName: name, url: url, via: 'HyperLinkURL' };
      } catch (charErr) {
        try {
          const CA = (css.presentation && css.presentation.ClickAction) || { DOCUMENT: 6 };
          shape.setPropertyValue('OnClick', CA.DOCUMENT);
          shape.setPropertyValue('Bookmark', url);
          return {
            success: true, shapeName: name, url: url, via: 'shape-click-action',
            note: '该引擎的 Impress 文字不支持字符级超链接（HyperLinkURL 属性不存在），已回退为整个形状的点击交互动作——点击形状任意位置都会跳转，不只是命中文字',
          };
        } catch (shapeErr) {
          return slideFail('设置超链接失败（字符级与形状级均不支持）: ' + errStr(shapeErr));
        }
      }
    }
    return slideFail('未在该页任何非表格形状的文字中找到: ' + searchText);
  },
  // [诊断] 当前文档内核类型——host UI（审阅按钮等）按 kind 隐藏的判据。常规打开
  // 路径优先用 load_document 返回值里的 kind（省一次往返），本 action 供换文档
  // 之外的场景（如 e2e 探针）直接查询。
  // settle:true (LibreOfficeEditor.flushSave before it decides nothing needs saving, #2657): first apply the input the
  // engine has not handled yet and report the end of a text edit, so each change they make posts 'modified' before
  // this answer and reaches the host ahead of it.
  get_doc_kind(p) {
    if (p && p.settle) {
      const r = settleInput(!!p.endTextEdit, !!p.commitCell);
      if (r.code) return { success: true, kind: docKindOf(), settled: false, code: r.code, committedCell: r.committedCell, changed: inputSinceExport };
      return { success: true, kind: docKindOf(), settled: true, committedCell: r.committedCell, changed: inputSinceExport };
    }
    return { success: true, kind: docKindOf() };
  },
  // housekeeping: drop the hidden anchor bookmarks.
  clear_anchors() {
    return { success: true, cleared: dropAiAnchors() };
  },
};

// AI 工具面（宿主打 __agent 标记的命令）与即时审校 / 写作补全的只读取文命令
// （FINAL_TEXT_ACTIONS）一律按**最终文本语义**执行。
// WHY：AI 多轮改稿依赖「正文 = 改后的样子」——get_document_text / get_paragraph 读到的
// 不能混进被删的旧字，find_text_locations / replace_nth_match 的计数只能数可见匹配
// （dev-board#369）。内联「全部修订」是默认显示态，所以这条守卫是常态路径：执行前
// 临时切到一种不含删除文字的态，执行完切回去；不强制全文重排。
// 最终稿态与页边态的正文本来就不含删除文字，不需要切视图。
// 非 Writer 文档一个属性都不碰（Impress 上问 Writer 专属属性会把引擎搞坏，
// 见 withInlineMarkupForExport 头上的注释）。
// 原语可能是 async（分批的 find_replace / apply_house_style），恢复必须等它 settle；
// 批间仍让出事件循环，但后续最终文本命令及用户显示切换等待当前批次完成，
// 避免中途改变段落成员，或收尾恢复覆盖用户的新选择。
const FINAL_TEXT_ACTIONS = new Set(['get_ai_pointer', 'get_completion_context', 'accept_completion', 'insert_completion_content', 'capture_writing_context', 'accept_writing_suggestion', 'get_review_context', 'goto_review_range', 'apply_review_edit']);
// Only known readers may skip the view guard on a clean document. A write can
// create its first deletion and then read paragraphAfterEdit in the same command.
const FINAL_TEXT_READ_ACTIONS = new Set([
  'get_selection', 'get_paragraph', 'get_outline', 'get_document_text', 'get_cursor_context', 'get_ai_pointer',
  'get_clauses', 'get_cursor_rect', 'get_ui_state', 'get_ui_lang', 'get_doc_kind',
  'get_selection_hyperlink', 'get_hyperlink_at_cursor', 'get_bookmark_context',
  'get_review_context', 'get_review_layout', 'get_completion_context', 'capture_writing_context',
  'get_context_menu_context', 'find_text_locations', 'table_read', 'check_link_anchors',
  'list_styles', 'list_fonts', 'list_revisions', 'list_comments', 'var_list', 'debug_revisions', 'probe_modules',
  'stash_selection_for_drag',
]);
// dev-board#2237: the user's Final view keeps deletions in the model (hidden in the layout only), so a host command
// that returns, searches or counts text would hand back what the lawyer cannot see (Cmd+C copied the deleted words).
// These run under the same guard as an AI read while that view is on. Keys, typing, paste, formatting and undo stay
// out: they must record against the intact model. list_comments stays out too: its positions are joined with those of
// list_revisions, which counts the deletions. A new text-reading command belongs in this list.
const FINAL_VIEW_TEXT_ACTIONS = new Set([
  'get_paragraph', 'get_outline', 'get_document_text', 'get_cursor_context', 'get_clauses',
  'get_selection_hyperlink', 'get_bookmark_context', 'check_link_anchors', 'table_read', 'var_list',
  'find_text_locations', 'find_navigate', 'find_replace', 'replace_nth_match', 'delete_match', 'delete_text',
  'select_paragraph', 'modify_paragraph', 'goto', 'bookmark_selection', 'stash_selection_for_drag',
]);
function wantsFinalText(action, p) {
  return !!(p && p.__agent) || FINAL_TEXT_ACTIONS.has(action) || (FINAL_VIEW_TEXT_ACTIONS.has(action) && layoutHidesChanges());
}
const AGENT_VIEW_EXEMPT = { set_revision_view: 1, export_document: 1, load_document: 1 };
// dev-board#2305: AI writes addressed by an anchor or the selection. Reads add no undo step, so they keep the model route
// below (paragraph numbers, offsets and match counts in final-text terms, dev-board#369). These writes run with every
// deletion still in the model, the layout hiding them (Part 1's Final route): the shown-text write paths
// (applyMinimalRedline, deleteShownOnly) then place each piece in the live text, and undo/redo replay in the same model.
const AGENT_INTACT_WRITES = new Set(['replace_at_position', 'replace_selection', 'delete_selection']);
// How often an AI write still took the model route (review asks to see it): by action, with the reason.
const agentModelRouteWrites = { total: 0, byAction: {} };
function noteAgentModelRouteWrite(action, why) {
  agentModelRouteWrites.total++;
  agentModelRouteWrites.byAction[action] = (agentModelRouteWrites.byAction[action] || 0) + 1;
  log('AI write ' + action + ' takes the model route (' + why + ')');
}
function runAgentWriteWithModelIntact(action, fn) {
  const model = xModel, hidden = layoutHidesChanges();
  if (!hidden) {
    const err = withViewOnlyChange(function () { return setLayoutShowChanges(false); });
    if (!layoutHidesChanges()) { noteAgentModelRouteWrite(action, 'layout hiding unavailable: ' + (err || 'not applied')); return null; }
  }
  const restore = function () {
    if (hidden || model !== xModel) return;
    withViewOnlyChange(function () { setLayoutShowChanges(true); });
    invalidateParaIndex();
  };
  let out;
  try { out = fn(); } catch (e) { restore(); throw e; }
  if (out && typeof out.then === 'function') {
    const pending = out.then(function (r) { restore(); return r; }, function (e) { restore(); throw e; })
      .finally(function () { if (agentViewPending === pending) agentViewPending = null; });
    agentViewPending = pending;
    return { value: pending };
  }
  restore();
  return { value: out };
}
let agentViewPending = null;
// dev-board#2212: a long command (SLICED_EDITS) gives the event loop back between its batches, with its undo group open
// and the view switched. Whatever arrives then waits for it here, whichever view the user is in: run in between, the
// user's typing would land in that group and go when the replace is undone. Let through are only the commands that change
// nothing in the text: the cancel itself, plain reads, the save (it shows every change for its own bytes and puts the view
// back) and opening another document. get_doc_kind with settle is the host's question before closing, and has to answer
// for the keys waiting here too.
const SLICED_EDITS = new Set(['find_replace', 'apply_house_style', 'apply_style_profile']);
function runsBetweenSlices(action, p) {
  return action === 'cancel' || action === 'load_document' || action === 'export_document'
    || (/^(get_|list_)/.test(action) && !(p && p.settle));
}
// A long command moves the caret (it ends on its first hit, selected), so a waiting command runs where the user was when
// they gave it: typing would replace that hit otherwise. A command given at the same place as the one before it holds no
// place of its own: it goes on where that one ends.
let waitingPlace = null;
function afterSlicedEdit(fn, place) {
  if (!agentViewPending) {
    if (place) {
      if (waitingPlace === place) waitingPlace = null;
      try { reselect(place); } catch (e) { log('afterSlicedEdit: ' + errStr(e)); }
    }
    return fn();
  }
  const model = xModel;
  if (!place && !(waitingPlace && atPlace(waitingPlace))) place = waitingPlace = holdPlace();
  const resume = function () {
    if (model === xModel) return afterSlicedEdit(fn, place);
    if (waitingPlace === place) waitingPlace = null;
    releasePlace(place);
    return tableFail('文档已切换，未执行排队的编辑命令');
  };
  return agentViewPending.then(resume, resume);
}
// The same between two batches: what a batch did to the caret is undone before the event loop runs (batchBreak), so what
// is there when a command arrives is the user's own.
let slicedPlace = null;
function holdSlicedPlace() { releasePlace(slicedPlace); slicedPlace = isWriterDoc() ? holdPlace() : null; }
// Outside the margin views a sliced edit of the user's own switches no view, so nothing above has marked it as running.
function markSlicedEdit(out) {
  if (agentViewPending || !isWriterDoc() || !out || typeof out.then !== 'function') return out;
  const pending = out.finally(function () { if (agentViewPending === pending) agentViewPending = null; });
  agentViewPending = pending;
  return pending;
}
function runAgentCommandInMarginView(action, fn) {
  if (AGENT_VIEW_EXEMPT[action] || !isWriterDoc()) return fn();
  const model = xModel;
  if (agentViewPending) {
    const resume = function () {
      return model === xModel ? runAgentCommandInMarginView(action, fn) : tableFail('文档已切换，未执行排队的编辑命令');
    };
    return agentViewPending.then(resume, resume);
  }
  const before = revisionViewState().mode;
  // A selection the user made in All Markup can hold another reviewer's deleted text the user sees: replacing it means
  // replacing all of it (J-sel-repl.all wants 仲裁。第四条), which the shown-text path would trim. Today's route.
  const intactWrite = AGENT_INTACT_WRITES.has(action) && !(action === 'replace_selection' && !layoutHidesChanges());
  if (before === 'all' && intactWrite) {
    const intact = runAgentWriteWithModelIntact(action, fn);
    if (intact) return intact.value;
  } else if (before === 'all' && AGENT_INTACT_WRITES.has(action)) {
    noteAgentModelRouteWrite(action, 'selection replace in All Markup');
  } else if (before !== 'all' && AGENT_INTACT_WRITES.has(action)) {
    noteAgentModelRouteWrite(action, 'view ' + before + ' (engine part 2, dev-board#2237)');
  } else if (!FINAL_TEXT_READ_ACTIONS.has(action) && hasAnyRedline()) {
    // paragraph-number / offset writes (modify_paragraph, insert_paragraph_after, …) keep today's route
    noteAgentModelRouteWrite(action, 'addressed by paragraph number or offset');
  }
  // 只读命令遇到零修订时，最终文本就是当前文本；写命令可能在这次执行中产生
  // 第一条删除修订，不能跳过，否则验证回读仍含旧字（dev-board#1082）。这一趟
  // 往返并不便宜：两次模型属性写 + 两次 invalidateParaIndex（下一
  // 次读要把整份段落索引重新枚举一遍），还会把 Writer 缓存的光标屏幕坐标留在
  // 另一个视图的几何里（dev-board#725）。一次 O(1) 的枚举探问就能整段跳过。
  if (before === 'all' && !hasAnyRedline() && FINAL_TEXT_READ_ACTIONS.has(action)) return fn();
  // 通向「正文 = 改后的样子」有两条路，读回的正文 / 段号 / 偏移完全一致：
  //   隐藏修订  RedlineDisplayType   → **模型**属性
  //   页边      ShowChangesInMargin  → **控制器的视图设置**
  // 本引擎每写一次那个视图设置就把视图滚回光标。默认视图变成内联之后这条守卫成了
  // 常态路径，于是用户往下滚动、180ms 后即时审校读一次上下文，视口就被拽回光标所在
  // 的文首——dev-board#604 报的「自动跳回开头」。真机实测（24.2.8-zhcn-r5）：切页边
  // top 44880 → 0，隐藏修订 top 21840 → 21840 一动不动，正文与偏移两者一字不差。
  // 所以先隐藏；引擎隐不掉（hideSupported=false，读回仍是 all）时才退回页边。
  // 回归：tests/lowa-e2e/scroll-stability.mjs。
  // **不 refresh()**：真机实测（24.2.8-zhcn-r5）隐藏修订后不重排，getString /
  // 段落枚举 / 区间偏移读回来的最终文本与「切+refresh」一字不差（探针：同一段
  // 两条路径都读到 "第2段前置，新表述，后续内容在这里。"）。而 refresh() 是整份
  // 文档重排，这条守卫在默认内联视图下是 35ms/180ms 节拍的常态路径，一读两排。
  // 导出那条路（withInlineMarkupForExport）仍然必须 refresh——那里消费的是版面，
  // 不是文本，别把这两处当同一回事。
  if (before === 'all') withViewOnlyChange(function () {
    if (applyRevisionView('final').mode === 'all') applyRevisionView('margin');
  });
  const restore = function () {
    if (before !== 'all' || model !== xModel) return;
    withViewOnlyChange(function () { applyRevisionView(before); });
    if (hasParagraphSpanningDeletion()) inlineReflowOwed = xModel;
    // Writer 把光标的屏幕坐标缓存着，只在下一次**读正文**时按当时的视图几何重算。
    // 这条命令最后一次读正文发生在最终文本视图里，所以不在这儿补一次读，光标就
    // 一直画在「删除文字被藏起来」的位置上——IME 输入框、系统候选窗和闪烁的光标
    // 全都左移一个删除段的宽度，直到用户再敲一个字才弹回去。用户报的「光标经常
    // 左右横跳」就是这一左一右（真机实测 ±2142 twip / 每次读，dev-board#725）。
    try { paragraphTextOf(ctrl.getViewCursor()); } catch (e) {}
  };
  // Neither view switch is guaranteed to succeed. Do not search or edit a body
  // that may still contain deleted revision text, including a first AI write.
  if (revisionViewState().mode === 'all') {
    restore();
    return tableFail('无法排除删除修订，未执行文档操作。请重新打开文档后再定位目标。');
  }
  let out;
  try { out = fn(); }
  catch (e) { restore(); throw e; }
  if (out && typeof out.then === 'function') {
    const pending = out.then(function (r) { restore(); return r; }, function (e) { restore(); throw e; })
      .finally(function () { if (agentViewPending === pending) agentViewPending = null; });
    agentViewPending = pending;
    return pending;
  }
  restore();
  return out;
}

// dev-board#2212, #2183: in the margin and balloon views the engine cannot redo a tracked deletion. Its redo moves the
// deleted text out of the body first and then places the cursor by the node number it had before, a few paragraphs off;
// where that falls outside the body, the engine hangs for good. Deleting there also loses the range of a comment whose
// whole text goes. Every other edit recorded there has the same weakness: its node numbers count the deletions moved in
// front of the body, and undo can split a deletion in two. So every command that may edit runs in the state the user's
// Final view has (every deletion in the model, hidden in the layout only), where recording, undo and redo are exact, as
// ONE undo entry marked to be undone and redone outside the margin view too (undoStep). An entry that records nothing is
// dropped by the engine. Listed are the commands that stay where they are; a new command counts as an edit.
const NOT_RECORDED_ACTIONS = new Set(['undo', 'redo', 'set_track_changes', 'cancel', 'set_host_context_menu', 'set_style_profile', 'perf_load']);
// These open their own undo group and may take it back (um.undo() is refused inside another group): enterUndoGroup marks it.
const SELF_GROUPED = new Set(['apply_review_edit', 'accept_writing_suggestion', 'accept_completion', 'insert_completion_content', 'complete_selection_drag']);
const UI_COMMANDS_NOT_EDITING = new Set(['select_all', 'page_up', 'page_down', 'line_start', 'line_end', 'line_start_sel', 'line_end_sel',
  'word_left', 'word_right', 'word_left_sel', 'word_right_sel', 'escape', 'formatting_marks']);
function mustRecordInline(action, p) {
  if (!isWriterDoc() || readShowChangesInMargin() !== true) return false;
  if (action === 'ui_command') return !UI_COMMANDS_NOT_EDITING.has(p && p.name) && !/^format_painter_/.test(p && p.name);
  return !NOT_RECORDED_ACTIONS.has(action) && !agentOnlyReads(action) && !/^(merge|build|compare|resolve)_/.test(action);
}
// The user's selection, kept through the view switch. null: a caret (the engine keeps it).
function holdSelection() {
  const vc = ctrl.getViewCursor();
  let sel = null, cell = null, body = null;
  try {
    if (tableCellSelection()) {
      sel = ctrl.getSelection();
      return { table: vc.getPropertyValue('TextTable'), cells: String(sel.getRangeName()) };
    }
    if (vc.isCollapsed()) return null;
    cell = cellTextSelection(vc);
    body = (cell || vc).getText();
    return { range: body.createTextCursorByRange(cell || vc) };
  } catch (e) { return null;   // a selected picture or frame has no text range; the engine keeps it
  } finally { releaseUno(sel, cell, body); }
}
function goToPlace(held) {
  let cells = null, s = null, e = null;
  try {
    if (held.object) { ctrl.select(held.object); return; }
    if (held.table) { cells = held.table.getCellRangeByName(held.cells); ctrl.select(cells); return; }
    const vc = ctrl.getViewCursor();
    s = held.range.getStart(); vc.gotoRange(s, false);
    // Not for a caret: extending to the same place leaves an empty selection, and the engine's Backspace then deletes
    // that selection, which is nothing, instead of the character.
    if (!held.range.isCollapsed()) { e = held.range.getEnd(); vc.gotoRange(e, true); }
  } finally { releaseUno(cells, s, e); }
}
function releasePlace(held) { if (held) releaseUno(held.table, held.range, held.object); }
function reselect(held) {
  if (!held) return;
  try { goToPlace(held); } finally { releasePlace(held); }
}
// holdSelection, and also a caret or a selected picture or frame. null: not to be had.
function holdPlace() {
  const held = holdSelection();
  if (held) return held;
  let sel = null, body = null;
  try {
    sel = ctrl.getSelection();
    if (sel && !sel.supportsService('com.sun.star.text.TextRanges')) { const object = sel; sel = null; return { object: object }; }
    const vc = ctrl.getViewCursor();
    body = vc.getText();
    return { range: body.createTextCursorByRange(vc) };
  } catch (e) { return null; } finally { releaseUno(sel, body); }
}
function atPlace(held) {
  const now = holdPlace();
  let body = null;
  try {
    if (!now) return false;
    if (held.table || now.table) return !!held.table && !!now.table && held.cells === now.cells && held.table.getName() === now.table.getName();
    if (held.object || now.object) return !!held.object && !!now.object && held.object.getName() === now.object.getName();
    body = held.range.getText();
    return body.compareRegionStarts(held.range, now.range) === 0 && body.compareRegionEnds(held.range, now.range) === 0;
  } catch (e) { return false;   // in different texts (a cell, a note): not the same place
  } finally { releaseUno(body); releasePlace(now); }
}
// The keys: their edit reads no layout, so the painting stays held through it. Everything else gets the inline view laid
// out first: with it held the engine takes a selection of cells A1:B2 for the run of cells from A1 to B2, and clears C1.
const PAINT_HELD_ACTIONS = new Set(['insert_at_cursor', 'insert_paragraph', 'delete_backward', 'delete_forward', 'delete_selection', 'replace_selection']);
function inlineTitle(action, p) {
  if (/^delete_/.test(action)) return '删除';
  if (action === 'native_cut') return '剪切';
  if (action === 'find_replace') return '全部替换';
  if (agentOnlyComments(action)) return '批注';
  if (action === 'native_paste' || (p && p.clipboard)) return '粘贴';
  if (/^(insert|add|stream)_|^tab_key$/.test(action)) return '输入';
  return /format|style|numbering|ui_command|page_setup/.test(action) ? '格式' : '替换';
}
function recordInline(action, p, fn) {
  const model = xModel;
  const back = revisionViewState().mode;
  let held = holdSelection(), um = null, release = null;
  // Typing at a caret deletes nothing, so it does not matter that the inline view shows the deletions: no layout change
  // and no reflow, which are most of the cost of a key.
  const atCaret = !held && (action === 'insert_at_cursor' || action === 'insert_paragraph');
  // Every step is tried, also after one has failed: a document left in the wrong view, locked or without its modify
  // listener stays so for the whole session. The first failure is reported at the end.
  const restore = function () {
    let failed = null;
    const step = function (fn) { try { fn(); } catch (e) { failed = failed || e; } };
    if (um) leaveUndoGroup(um);
    inlineRecording--;
    releasePlace(held);
    if (model === xModel) {
      if (!release) step(function () { release = holdPainting(); });
      if (!atCaret) step(function () { withViewOnlyChange(function () { setLayoutShowChanges(true); }); });
      step(function () { applyRevisionView(back); });
    }
    inlineDetour--;
    if (release) step(release);
    if (failed) throw failed;
  };
  inlineRecording++; inlineDetour++;
  let out;
  try {
    release = holdPainting();
    applyRevisionView('all');
    if (!atCaret) withViewOnlyChange(function () { setLayoutShowChanges(false); });
    if (revisionViewState().mode !== 'all') throw new Error('the inline view is not available; nothing was changed');
    if ((held && held.table) || !PAINT_HELD_ACTIONS.has(action)) { const paint = release; release = null; paint(true); }
    const selection = held;
    held = null;   // reselect releases it
    reselect(selection);
    if (!SELF_GROUPED.has(action)) {
      const group = model.getUndoManager();
      group.enterUndoContext(inlineUndoTitle(inlineTitle(action, p)));
      um = group;
    }
    out = fn();
  } catch (e) {
    try { restore(); } catch (again) { log('recordInline: ' + errStr(again)); }
    throw e;
  }
  if (out && typeof out.then === 'function') {
    const pending = out.then(function (r) { restore(); return r; }, function (e) {
      try { restore(); } catch (again) { log('recordInline: ' + errStr(again)); }
      throw e;
    }).finally(function () { if (agentViewPending === pending) agentViewPending = null; });
    agentViewPending = pending;
    return pending;
  }
  restore();
  return out;
}

const RESOLVE_REVISION_ACTIONS = new Set(['resolve_revision', 'resolve_revisions', 'resolve_all_revisions', 'resolve_revision_at_cursor']);
// Keep an open comment draft usable across unrelated edits and delayed view
// notifications. Its native identity, full state and document must still match.
function matchCommentSnapshot(p) {
  if (p && p.documentSeq != null && p.documentSeq !== docSeq) return false;
  if (!p || p.expectedComment == null) return !p || p.revision == null || p.revision === currentReviewRevision();
  const expected = p.expectedComment;
  if (p.documentSeq !== docSeq || typeof expected.id !== 'string' || !expected.id || p.id !== expected.id) return false;
  const listed = EXEC.list_comments({ limit: 500 });
  const matches = listed.success ? listed.comments.filter(c => c.id === expected.id) : [];
  const fields = ['id', 'author', 'content', 'timestamp', 'anchorText'];
  if (matches.length !== 1 || !fields.every(key => typeof expected[key] === 'string' && matches[0][key] === expected[key])
      || typeof expected.resolved !== 'boolean' || matches[0].resolved !== expected.resolved) return false;
  p.index = matches[0].index;
  p.revision = currentReviewRevision();
  return true;
}
// reply_comment 的署名：审阅面板里用户亲手回复时带 asUser，署当前登录用户
// （与 add_comment_at_selection 同源 humanAuthor）；AI 工具面（__agent）与不带
// asUser 的调用一律署 AI_AUTHOR——asUser 不许被 AI 下发的命令借去冒充用户。
function replyCommentAuthor(p, human, aiAuthor) {
  if (p && p.asUser && !p.__agent) return String(human || '');
  return aiAuthor;
}
// A view-only native notification can arrive after its command has returned and
// advance the global revision. Snapshot-backed cards remain usable if the same
// native revision still has exactly the content the user reviewed. Remap by ID,
// never by an expired index, and reject changed targets or replacement documents.
function matchRevisionSnapshot(p, action) {
  if (p.documentSeq !== docSeq || !Array.isArray(p.expectedRevisions) || !p.expectedRevisions.length) return false;
  const requested = action === 'resolve_revision' ? [p.index] : action === 'resolve_revisions' ? p.indices : null;
  if (!Array.isArray(requested) || requested.length !== p.expectedRevisions.length || new Set(requested).size !== requested.length) return false;
  const expected = p.expectedRevisions;
  if (new Set(expected.map(r => r.identifier)).size !== expected.length || !expected.every(r => requested.includes(r.index) && typeof r.identifier === 'string' && r.identifier)) return false;
  const listed = EXEC.list_revisions({ limit: 500 });
  if (!listed.success) return false;
  const current = new Map();
  listed.revisions.forEach(r => current.set(r.identifier, current.has(r.identifier) ? null : r));
  const fields = ['identifier', 'type', 'text', 'author', 'timestamp'];
  const matched = expected.map(r => current.get(r.identifier));
  if (!matched.every((r, i) => r && fields.every(key => typeof expected[i][key] === 'string' && r[key] === expected[i][key]))) return false;
  if (action === 'resolve_revision') p.index = matched[0].index;
  else p.indices = matched.map(r => r.index);
  p.revision = currentReviewRevision();
  return true;
}
function resolveSelectedRevisions(hits, action, hidden) {
  const expect = hits.every(function (h) { return h.identifier; }) ? { expectedRevisions: hits.map(function (h) { return { identifier: h.identifier }; }) } : {};
  const done = inUndoStep('处理修订', function () {
    return EXEC.resolve_revisions(Object.assign({ indices: hits.map(function (h) { return h.index; }), action: action }, expect));
  });
  if (!done.success) return done;
  if (done.resolved < hits.length) return Object.assign(tableFail('选中的 ' + hits.length + ' 条修订只处置了 ' + done.resolved + ' 条'), { resolved: done.resolved, remaining: done.remaining });
  return Object.assign(done, hidden ? { hiddenSkipped: hidden } : {});
}
function runRevisionResolution(fn, p, action) {
  if (!isWriterDoc()) return fn();
  if (!isReviewWritable()) return tableFail('文档为只读状态');
  if (p && p.expectedRevisions != null) {
    if (!matchRevisionSnapshot(p, action)) return tableFail('修订已变化，请刷新后重试');
  } else if (p && p.revision != null && p.revision !== currentReviewRevision()) return tableFail('文档已变化，请刷新修订后重试');
  // Hidden markup cannot be resolved, margin markup cannot be undone safely:
  // both resolve in the inline view (see undoStep for the margin case).
  const inMargin = readShowChangesInMargin() === true;
  // The user's Final view hides changes in the layout only (dev-board#2237): it is shown and hidden again there.
  // A long AI batch may be between two of its slices with the deletions out of the model: put that back as well.
  const inLayoutFinal = layoutHidesChanges(), modelMode = revisionViewState().mode;
  const before = inLayoutFinal ? 'final' : modelMode;
  const switchTo = !inLayoutFinal ? applyRevisionView : function (mode) {
    applyUserRevisionView(mode);
    if (mode === 'final' && modelMode !== 'all') applyRevisionView(modelMode);
  };
  if (p) p.__revisionViewBefore = before;
  // dev-board#2253: confirm / record the at-cursor press in the user's own view (see atCursorPending).
  const atCursor = action === 'resolve_revision_at_cursor';
  if (p) p.__atCursorConfirmed = atCursor && atCursorPending && atCursorStateUnchanged(atCursorPending) ? atCursorPending.token : null;
  if (atCursor) atCursorPending = null;
  const record = function (result) {
    if (atCursor && result && result.code === 'MOVED_TO_NEXT_REVISION') {
      try { atCursorPending = Object.assign(atCursorState(), { token: result.identifier }); } catch (e) { atCursorPending = null; }
    }
    return result;
  };
  if (readShowChanges() !== false && !inMargin && !inLayoutFinal) return record(fn());
  let result = null;
  try {
    withViewOnlyChange(function () { switchTo('all'); xModel.refresh(); });
    // The entry this call leaves on the undo stack is undone inline too, whatever the call returned: a failed dispatch
    // can still record one. A move-only call leaves an empty group, which the engine drops.
    result = inMargin ? inUndoStep(inlineUndoTitle('处理修订'), fn) : fn();
  } finally {
    withViewOnlyChange(function () { switchTo(before); try { xModel.refresh(); } catch (e) {} });
  }
  return record(result);
}

function formatReadOnlyAllows(action, params) {
  if (action === 'ui_command') return UI_COMMANDS_NOT_EDITING.has(params && params.name);
  if (action === 'tab_key') return nativeKeyDoc();
  if (action === 'sheet_manage_sheets') return String(params && (params.op || params.action) || '').toLowerCase() === 'activate';
  return agentOnlyReads(action) || SLIDE_READ_ACTION_RE.test(action) || /^sheet_(get_|read_|list_)/.test(action)
    || ['sheet_select_range', 'sheet_search', 'set_host_context_menu', 'set_style_profile', 'cancel'].includes(action);
}

// dev-board#3142: a Word save counts only when the host asks: the server found revisions or comments missing, and the
// document moved on after the sliced count the host already has (officeCountedAt). Excel and PPT are counted as before.
function exportFeatures(p, edit) {
  const at = p && p.officeCountedAt;
  if (isWriterDoc() && (!at || (at.editSession === edit.editSession && at.editGen === edit.editGen))) return undefined;
  return officeModelFeatures();
}
// Model evidence, read independently of the exported package. Unknown/large lists grant no allowance.
function officeModelFeatures() {
  if (isCalcDoc() || isImpressDoc()) {
    let pages = null;
    try {
      const calc = isCalcDoc();
      pages = calc ? xModel.getSheets() : xModel.getDrawPages();
      const count = pages.getCount();
      if (count > 500) return null;
      let comments = 0;
      for (let index = 0; index < count; index++) {
        let page = null, annotations = null;
        try {
          page = pages.getByIndex(index);
          annotations = calc ? page.getAnnotations() : page.getAnnotationEnumeration();
          if (calc) comments += annotations.getCount();
          else while (annotations.hasMoreElements()) {
            releaseUno(annotations.nextElement());
            if (++comments > 500) return null;
          }
        } finally { releaseUno(annotations, page); }
        if (comments > 500) return null;
      }
      return { revisions: 0, comments: comments };
    } catch (_) { return null; }
    finally { releaseUno(pages); }
  }
  return isWriterDoc() ? runSteps(writerFeatureSteps()) : null;
}
function runSteps(steps) {
  let step = steps.next();
  while (!step.done) step = steps.next();
  return step.value;
}
// dev-board#3142: Word evidence, one revision or text field per step, so get_office_features can let typing in between.
// Reading a revision costs several ms here, so only what the grouping needs is read: type and author, and the position
// only where the previous revision has the same type and author. Neighbours that touch count as one, as in list_revisions.
function* writerFeatureSteps() {
  let redlines = null, redline = null, previous = null, fields = null, enumeration = null, field = null;
  const release = function (item) { if (item) releaseUno(item.start, item.end); };
  // RedlineStart/RedlineEnd are the mark and the point, not the left and right edge (see list_revisions).
  const locate = function (item) {
    if (item.located) return item;
    item.located = true;
    try {
      item.start = item.redline.getPropertyValue('RedlineStart'); item.end = item.redline.getPropertyValue('RedlineEnd');
      let text = null;
      try {
        if (item.start && item.end) {
          text = item.start.getText();
          if (text.compareRegionStarts(item.start, item.end) < 0) { const t = item.start; item.start = item.end; item.end = t; }
        }
      } catch (e) { /* ranges from different stories stay as listed */ } finally { releaseUno(text); }
    } catch (e) {}
    return item;
  };
  try {
    redlines = xModel.getRedlines();
    const count = redlines.getCount();
    if (count > 500) return null;
    let revisions = 0;
    for (let i = 0; i < count; i++) {
      redline = redlines.getByIndex(i);
      const item = { redline: redline, start: null, end: null, located: false, type: '', author: '' };
      try { item.type = String(redline.getPropertyValue('RedlineType')); } catch (e) {}
      const counted = item.type === 'Insert' || item.type === 'Delete';
      if (counted) {
        try { item.author = redline.getPropertyValue('RedlineAuthor'); } catch (e) {}
        const joins = previous && previous.type === item.type && previous.author === item.author
          && rangeStartsEqual(locate(previous).end, locate(item).start);
        if (!joins) revisions++;
      }
      if (previous) { release(previous); releaseUno(previous.redline); }
      previous = counted ? item : null;
      if (!counted) releaseUno(redline);
      redline = null;
      yield;
    }
    let comments = 0;
    fields = xModel.getTextFields(); enumeration = fields.createEnumeration();
    while (enumeration.hasMoreElements()) {
      field = enumeration.nextElement();
      if (field.supportsService && field.supportsService('com.sun.star.text.textfield.Annotation') && ++comments > 500) return null;
      releaseUno(field); field = null;
      yield;
    }
    return { revisions: revisions, comments: comments };
  } catch (_) { return null; }
  finally {
    if (previous) { release(previous); releaseUno(previous.redline); }
    releaseUno(redline, redlines, field, enumeration, fields);
  }
}

function execCommand(reqId, action, params) {
  // 原语可以是 async（分批的 find_replace / apply_house_style）：返回 Promise 就等它，
  // 期间 worker 事件循环继续处理别的命令；同步原语路径与从前完全一样。
  const commandDocSeq = docSeq;
  const finish = function (result) {
    delete CANCELLED[reqId];
    delete INFLIGHT[reqId];
    // Word is counted later, in slices (get_office_features): counting here held a long revised file back for seconds.
    if (action === 'load_document' && result && result.success && params && params.bytes)
      Object.assign(result, editReceipt(), isWriterDoc() ? {} : { officeFeatures: officeModelFeatures() });
    if (action === 'get_review_context' && result && result.success) result.cursorRectRaw = EXEC.get_cursor_rect();
    // dev-board#2262: an AI write advances the generation when it has finished (async ones included), and every AI
    // command result reports the document's session and generation; the host passes it to the backend unchanged.
    if (params && params.__agent) {
      if (agentMayWrite(action)) editGen++;
      if (xModel && result && typeof result === 'object' && typeof result.then !== 'function') Object.assign(result, editReceipt());
    }
    // Host toolbar and guest IME undo/redo share this completion path. Page
    // order can change without a count change, independently of save/typing.
    if (result && result.success && ['slide_add_page', 'slide_delete_page', 'slide_move_page', 'undo', 'redo'].includes(action)
        && commandDocSeq === docSeq && isImpressDoc()) { noteImpressStructureChanged(); post('structure_changed', { documentSeq: docSeq }); }
    // #2657: a slide command (an AI read or write) that ran while the user's text was being edited read that text
    // through references it may keep until the next GC: saves while that edit stays open may hold the older text, so
    // the end of the edit reports a change and the next save reads the slide afresh.
    if (/^slide_/.test(action) && action !== 'slide_get_thumbnail' && action !== 'slide_show_control'
        && commandDocSeq === docSeq && isImpressDoc() && impressTextEditing()) { noteImpressTyping(); impressEditSaved = true; }
    post('result', { reqId: reqId, result: result });
    if (!Object.keys(INFLIGHT).length) releaseRetiredParaRanges();
  };
  // Early cursor/zoom queries must not touch UNO model/controller before the
  // first import. A rejected import stays retryable and never exposes a blank.
  if (!xModel && !['load_document', 'set_app_theme', 'set_host_context_menu', 'set_style_profile'].includes(action)) {
    finish({ success: false, code: 'DOCUMENT_NOT_READY', message: 'Document is not loaded yet' });
    return;
  }
  if (formatReadOnlyModel && formatReadOnlyModel === xModel && !formatReadOnlyAllows(action, params)) {
    finish({ success: false, code: 'FORMAT_READ_ONLY', readOnlyReason: formatReadOnlyReason });
    return;
  }
  INFLIGHT[reqId] = action;
  let result;
  try {
    const p = params || {};
    p.__reqId = reqId; // 分批命令发 progress / 查 cancel 用
    // 修订署名切换：AI 命令（宿主打 __agent 标记）→ AI_AUTHOR；其余（IME 输入
    // 等用户本人操作）→ 用户名。失败不阻断命令本身（降级为引擎默认作者）。
    const fn = EXEC[action];
    // AI 写入一律留痕（dev-board#1910）：不再依赖装载时全局开着的 RecordChanges——作者自己的空白稿、
    // 或用户在工具栏关了修订时，AI 的写命令照样记成修订，做完恢复用户原来的关态。已经开着时什么都不动。
    // 读命令、修订开关本身、装载/导出/修订处置不包；放在 run 内部，确保排队取消时不碰 RecordChanges。
    const trackWrite = !!(fn && p.__agent && !AGENT_UNTRACKED_ACTIONS.has(action) && !FINAL_TEXT_READ_ACTIONS.has(action)
      && !RESOLVE_REVISION_ACTIONS.has(action) && !/^(get_|list_|find_text|export_|load_)/.test(action));
    const run = function () {
      if (CANCELLED[reqId]) return tableFail('操作已取消');
      // A final-text command may have waited behind another batch. Assign its
      // author at execution time, not while that other command is still editing.
      try { setRedlineAuthor(p.__agent ? agentAuthor(p) : humanAuthor); }
      catch (e) { log('修订作者设置失败 / redline author failed: ' + errStr(e)); }
      const refused = p.__agent ? refusedByLawyer(action, p.__untracked) : null;
      if (refused) return refused;
      const edit = SINGLE_EDIT_ACTIONS.has(action) || action === 'tab_key'
        ? function () { return takingEmptiedSelectionComments(inlineTitle(action, p), function () { return fn(p); }); } : function () { return fn(p); };
      const body = function () { return trackWrite ? runTracked(edit, action, p.__untracked) : edit(); };
      return SINGLE_EDIT_ACTIONS.has(action) && isWriterDoc() ? withModifySuspended(body, TEXT_ONLY_CAPABLE_ACTIONS.has(action), keepsSpanningAnswer(action, p, trackWrite)) : body();
    };
    const route = function () {
      if (RESOLVE_REVISION_ACTIONS.has(action)) return runRevisionResolution(run, p, action);
      if (mustRecordInline(action, p)) return recordInline(action, p, route);
      const finalPlan = bulkFinalTextPlan(action, p);
      if (finalPlan) p.__finalCuts = finalPlan.cuts;
      return finalPlan || !wantsFinalText(action, p) ? run() : runAgentCommandInMarginView(action, run);
    };
    const start = function () {
      if (/revision|undo|redo|accept|reject|load_document|restore/.test(action)) noteRedlinesMayHaveBeenRemoved();
      if (paintWaiting && action !== 'undo' && action !== 'redo' && !mustRecordInline(action, p)) paintNow();
      if (!SLICED_EDITS.has(action)) return route();
      holdSlicedPlace();
      return markSlicedEdit(route());
    };
    result = fn
      ? (runsBetweenSlices(action, p) ? start() : afterSlicedEdit(start))
      : { success: false, message: 'not implemented in LibreOffice worker yet: ' + action };
  } catch (e) {
    result = { success: false, message: errStr(e) };
  }
  markSlideWriteModified(action, result);
  if (result && typeof result.then === 'function') {
    result.then(finish, function (e) { finish({ success: false, message: errStr(e) }); });
  } else {
    finish(result);
  }
}

// dev-board#2166（owner 反馈：修订多时最终稿视图下删除、剪切、退格很慢）：最终稿视图隐藏修订，每次编辑引擎都会
// 把每条修订重新过一遍，每过一条就回调一次 JS 的 XModifyListener（约 1 ms，成本在跨界本身，见 suspendModifyListener）。
// 1000 处修订时一次退格约 790 次回调。键盘的退格/删除/剪切（先复制再 delete_backward）、粘贴、回车、输入和 AI 的
// 单次编辑都经这里：执行期间摘下监听器，结束装回并补发一次 modified——宿主只要「改过了」这一个信号。只限 Writer：
// Calc/Impress 的按键走 postNativeKeys，异步发回主线程，摘监听器盖不住。
// Actions that may run as a text-only edit (insert_at_cursor; Backspace/Delete inside one paragraph, dev-board#2169).
const TEXT_ONLY_CAPABLE_ACTIONS = new Set(['insert_at_cursor', 'delete_backward', 'delete_forward']);
const SINGLE_EDIT_ACTIONS = new Set(['delete_backward', 'delete_forward', 'delete_selection', 'replace_selection', 'insert_paragraph', 'insert_at_cursor']);
// With the listener attached, a text-only insert's callbacks all fire inside textOnlyEditDepth and only advance the
// revision, keeping the paragraph index (台账 B11). The one deferred invalidation must keep that meaning, or every
// typed run retires the live and parked indexes and the next read rebuilds both.
// keepsSpanning: the edit and its deferred invalidation carry the spanning answer (sync edits only; an async one
// leaves it unknown, which is safe).
function withModifySuspended(fn, mayBeTextOnly, keepsSpanning) {
  const edits0 = textOnlyEdits;
  const resume = function () {
    if (!(mayBeTextOnly && textOnlyEdits !== edits0)) { resumeModifyListener(); return; }
    textOnlyEditDepth++;
    try { resumeModifyListener(); } finally { textOnlyEditDepth--; }
  };
  suspendModifyListener();
  let r;
  if (keepsSpanning) spanningKeepDepth++;
  try {
    try { r = fn(); } catch (e) { resume(); throw e; }
    if (r && typeof r.then === 'function') return r.then(function (v) { resume(); return v; }, function (e) { resume(); throw e; });
    resume();
    return r;
  } finally { if (keepsSpanning) spanningKeepDepth--; }
}

// AI 命令里不需要强制留痕的：修订开关本身（用户叫 AI 关修订要生效）、撤销重做、保存类。
const AGENT_UNTRACKED_ACTIONS = new Set(['set_track_changes', 'undo', 'redo', 'save_document', 'clear_anchors', 'set_chrome', 'set_view_options', 'set_revision_view']);

// dev-board#2839: AI commands that only read or move the view. Anything not listed counts as an edit, so a new
// command is refused rather than run without a mark when tracked changes cannot be switched on.
const AGENT_VIEW_ACTIONS = new Set([
  'table_read', 'var_list', 'check_link_anchors', 'debug_revisions', 'probe_modules', 'capture_writing_context',
  'find_navigate', 'goto', 'goto_revision', 'goto_comment', 'goto_bookmark', 'goto_review_range', 'select_paragraph',
  'set_selection', 'collapse_selection', 'move_cursor', 'clear_anchors', 'stash_selection_for_drag',
  'office_get_navigation', 'office_activate_item', 'restore_view_position', 'set_zoom', 'set_app_theme', 'set_chrome',
  'set_view_options', 'set_revision_view', 'set_review_balloons', 'save_document', 'warm_engine',
]);
function agentOnlyReads(action) {
  return AGENT_VIEW_ACTIONS.has(action) || FINAL_TEXT_READ_ACTIONS.has(action) || /^(get_|list_|find_text|export_|load_)/.test(action);
}
function agentOnlyComments(action) { return /(^|_)comment(_|$)/.test(action); }
// Deleting a table row or column never leaves a mark; its own confirmation card says so before the lawyer agrees.
const NEVER_TRACKED_ACTIONS = new Set(['table_delete_row', 'table_delete_col']);

// The lawyer's answer for this document, sent by the host with each command: 'comments' = the text stays as it is,
// 'stop' = nothing is written at all.
function refusedByLawyer(action, choice) {
  if ((choice !== 'comments' && choice !== 'stop') || !isWriterDoc() || agentOnlyReads(action)) return null;
  if (choice === 'comments' && agentOnlyComments(action)) return null;
  return { success: false, code: 'TRACKING_DECLINED', message: '按你的选择，这一步没有写入' };
}

// 在 RecordChanges 开着的情况下跑一条 AI 写命令；原本关着就临时打开、跑完（含 async）恢复。
// 非 Writer 文档一个属性都不碰（Impress 上问 Writer 专属属性会把引擎搞坏）；切走文档时不碰新文档。
// 开不了修订（读写抛错，或写了没生效）就一字不写，回 TRACKING_UNAVAILABLE 让后端先问律师（dev-board#2839）；
// 律师答了「直接改」（choice = 'direct'）才照写。那是许可，不是没留痕的证据：回执按写入时读到的开关写（labelMarks）。
// 编辑命令里自带的那次开关只给律师自己的操作用（!p.__agent）：AI 的再开一次会抛错，让「直接改」落空。
function runTracked(fn, action, choice) {
  if (!isWriterDoc()) return fn();
  const model = xModel;
  const recording = function () { return !!model.getPropertyValue('RecordChanges'); };
  let was = null; // null = could not be read
  let on = false;
  try {
    was = recording();
    if (!was) { model.setPropertyValue('RecordChanges', true); on = recording(); }
  } catch (e) { log('修订打不开 / tracked changes unavailable: ' + errStr(e)); }
  const silent = agentOnlyReads(action) || agentOnlyComments(action) || NEVER_TRACKED_ACTIONS.has(action);
  if (silent && (was || !on)) return fn();
  if (was) on = true;
  if (!on && choice !== 'direct') return { success: false, code: 'TRACKING_UNAVAILABLE', message: '这份文档不能留修订痕迹，这一步没有写入' };
  const restore = function () {
    if (model !== xModel || was !== false) return; // "off" goes back only when "off" was really read (dev-board#2851)
    try { model.setPropertyValue('RecordChanges', false); } catch (e) {}
  };
  const before = on ? true : recordChangesState(model);
  const done = function (v, async) {
    const after = recordChangesState(model);
    restore();
    // A sync edit runs right between the two reads, so one good read is enough. During an async edit the switch may
    // have moved, so both must say the same.
    const state = before === after ? after : async || (before !== null && after !== null) ? null : before === null ? after : before;
    return silent ? v : labelMarks(v, state);
  };
  let r;
  try { r = fn(); } catch (e) { restore(); throw e; }
  if (r && typeof r.then === 'function') return r.then(function (v) { return done(v, true); }, function (e) { restore(); throw e; });
  return done(r, false);
}

// Did an edit leave a mark? true / false = the switch was read in that document; null = it could not be read. A failed
// read never means "no mark" (dev-board#2851).
function recordChangesState(model) {
  try { return !!model.getPropertyValue('RecordChanges'); } catch (e) { return null; }
}
const UNCONFIRMED_NOTE = 'It could not be confirmed whether this edit left a tracked change. Say so; do not call it tracked or untracked.';
// recordChanges and untracked always say the same: true / absent, false / true, null / absent with a note.
// A command that read the switch itself at each write (it reports recordChanges) knows better than the wrapper.
function labelMarks(v, state) {
  if (!v || typeof v !== 'object' || v.success === false || v.replaced === 0) return v;
  const mark = 'recordChanges' in v ? v.recordChanges : state;
  if (mark === true) return v;
  v.recordChanges = mark;
  if (mark === false) v.untracked = true;
  else if (!v.trackingNote) v.trackingNote = UNCONFIRMED_NOTE;
  return v;
}
function noteMark(marks, model, count) {
  const state = recordChangesState(model);
  marks[state === null ? 'unknown' : state ? 'on' : 'off'] += count;
}
function marksReceipt(marks, model) {
  const total = marks.on + marks.off + marks.unknown;
  if (!total) return { recordChanges: recordChangesState(model) };
  if (marks.on === total) return { recordChanges: true };
  if (marks.off === total) return { recordChanges: false };
  if (marks.unknown === total) return { recordChanges: null, trackingNote: UNCONFIRMED_NOTE };
  return { recordChanges: null, trackingNote: marks.on + ' of the ' + total + ' replacements were written as tracked changes, '
    + marks.off + ' were written without a mark, and for ' + marks.unknown + ' it could not be confirmed. Say this; do not describe all of them the same way.' };
}

// Impress 的不少 UNO 写入（备注、字符格式等）不置 modified、也不发修改事件：宿主收不到「有改动」，
// 自动保存永远不触发，用户关掉就丢（office-tier1 实测 slide_write_notes / slide_format_text）。
// 成功的 slide_* 写命令在这里统一标脏；读类命令按名排除。
const SLIDE_READ_ACTION_RE = /^slide_(get_|read_|goto$|table_read$|count$|show_)/;
function markSlideWriteModified(action, result) {
  if (!/^slide_/.test(action) || SLIDE_READ_ACTION_RE.test(action)) return;
  if (!result || typeof result.then === 'function' || result.success !== true) return;
  try { if (isImpressDoc() && !xModel.isModified()) xModel.setModified(true); } catch (e) { /* ignore */ }
}

// ---- message loop --------------------------------------------------------
Module.zetajs.then(function (pZetajs) {
  zetajs = pZetajs;
  css = zetajs.uno.com.sun.star;
  zetajs.mainPort.onmessage = function (e) {
    if (formatReadOnlyModel && formatReadOnlyModel === xModel && ['redline', 'perf', 'inserttext'].includes(e.data.cmd)) {
      log('Read-only document: diagnostic write skipped');
      return;
    }
    switch (e.data.cmd) {
      case 'exec': execCommand(e.data.reqId, e.data.action, e.data.params); break;
      case 'selection': testSelection(); break;
      case 'redline': testRedline(); break;
      case 'perf': testPerf(Number(e.data.pages) || 50); break;
      case 'inserttext': testInsertText(e.data.text); break;
      default: log('unknown cmd: ' + e.data.cmd);
    }
  };
  bootDoc(self.__awdInitialDocument === true);
  post('thr_running');
});
