// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 表格审阅的纯逻辑：格子与文件的状态归类、计数、筛选排序、运行范围、提示词哈希、旧版迁移、导出行。
// 不碰 DOM、不调桥；浏览器（sandbox iframe）与 Node 测试共用。
(function (root, factory) {
  const api = factory();
  if (typeof module === 'object' && module.exports) module.exports = api;
  else root.AWD_TR_MODEL = api;
})(typeof self !== 'undefined' ? self : this, function () {
  'use strict';

  const KIND = 'tabular-review.table';
  const LIMITS = {
    files: 2500, columns: 50, cells: 100000, title: 200, prompt: 500, guidance: 1000,
    name: 120, groupFiles: 20, dependsOn: 5, choices: 30, choice: 100,
    outputLanguage: 32, tableInstructions: 4000, templateName: 120, templateDesc: 500
  };
  const TYPES = ['yesno', 'date', 'amount', 'text', 'quote', 'choice', 'manual'];
  const DATE_FORMATS = ['iso', 'zh'];
  const AMOUNT_FORMATS = ['original', 'wan', 'currency'];
  const OUTPUT_LANGUAGES = ['auto', 'zh-CN', 'en-US', 'zh-TW', 'ja-JP', 'ko-KR', 'de-DE', 'fr-FR', 'es-ES'];
  const isManualCol = (col) => !!(col && col.type === 'manual');
  function normOutputLang(raw) {
    const s = String(raw == null ? '' : raw).replace(/[\u0000-\u001f]+/g, ' ').trim();
    if (!s || /^auto$/i.test(s)) return '';
    if (/^zh$/i.test(s)) return 'zh-CN';
    if (/^en$/i.test(s)) return 'en-US';
    return s.slice(0, LIMITS.outputLanguage);
  }
  function normTableInstructions(raw) {
    return String(raw == null ? '' : raw).replace(/[\u0000-\u0008\u000b\u000c\u000e-\u001f]+/g, ' ').trim().slice(0, LIMITS.tableInstructions);
  }
  function cleanChoices(raw) {
    if (!Array.isArray(raw)) return [];
    const out = [];
    const seen = new Set();
    for (let i = 0; i < raw.length && out.length < LIMITS.choices; i++) {
      const s = String(raw[i] == null ? '' : raw[i]).replace(/[\u0000-\u001f]+/g, ' ').trim().slice(0, LIMITS.choice);
      if (!s) continue;
      const k = s.toLowerCase();
      if (seen.has(k)) continue;
      seen.add(k);
      out.push(s);
    }
    return out;
  }
  const FLAGS = ['red', 'amber', 'green'];
  const RISK_TO_FLAG = { high: 'red', medium: 'amber', low: 'green' };
  const cellFlag = (rv) => {
    if (!rv) return null;
    if (FLAGS.indexOf(rv.flag) >= 0) return rv.flag;
    return RISK_TO_FLAG[rv.risk] || null;
  };
  function rowFlag(row, ctx) {
    let best = null;
    for (const c of ctx.cols) {
      const f = cellFlag(ctx.rv.get(cellKey(row.fileId, c.id)));
      if (f === 'red') return 'red';
      if (f === 'amber') best = 'amber';
      else if (f === 'green' && !best) best = 'green';
    }
    return best;
  }
  // 与宿主 files.read 的可抽取文本白名单一致（review-core.js READABLE_EXTS）
  const READABLE = ['doc', 'docx', 'rtf', 'pdf', 'txt', 'md', 'xls', 'xlsx', 'ppt', 'pptx', 'csv', 'html', 'htm', 'eml', 'msg', 'png', 'jpg', 'jpeg', 'tif', 'tiff', 'webp'];
  // 读不了：换个时间重跑也没用（扫描件要先开 OCR）
  const UNREADABLE = ['no_text_layer', 'ocr_not_allowed', 'empty', 'corrupt', 'encrypted', 'unsupported', 'no_permission'];
  const RETRYABLE = ['model_error', 'timeout'];
  const ACTIVE = ['queued', 'reading', 'awaiting_confirmation', 'running'];

  const extOf = (p) => { const s = String(p || ''); const i = s.lastIndexOf('.'); return i < 0 ? '' : s.slice(i + 1).toLowerCase(); };
  const isReadable = (p) => READABLE.indexOf(extOf(p)) >= 0;
  const cellKey = (fileId, colId) => fileId + ':' + colId;
  const isActiveRun = (run) => !!run && ACTIVE.indexOf(run.status) >= 0;

  // ---------------------------------------------------------------- SHA-256（sandbox 里未必有 crypto.subtle）
  const K = [0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5, 0xd807aa98, 0x12835b01,
    0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174, 0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f,
    0x4a7484aa, 0x5cb0a9dc, 0x76f988da, 0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85, 0xa2bfe8a1, 0xa81a664b, 0xc24b8b70,
    0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070, 0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a,
    0x5b9cca4f, 0x682e6ff3, 0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2];
  function utf8(s) {
    if (typeof TextEncoder !== 'undefined') return new TextEncoder().encode(s);
    return Uint8Array.from(unescape(encodeURIComponent(s)), (c) => c.charCodeAt(0));
  }
  function sha256Hex(str) {
    const msg = utf8(str);
    const len = msg.length;
    const total = ((len + 9 + 63) >> 6) << 6;
    const buf = new Uint8Array(total);
    buf.set(msg);
    buf[len] = 0x80;
    const dv = new DataView(buf.buffer);
    dv.setUint32(total - 8, Math.floor(len / 0x20000000), false);
    dv.setUint32(total - 4, (len << 3) >>> 0, false);
    const h = [0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19];
    const w = new Uint32Array(64);
    const rotr = (x, n) => (x >>> n) | (x << (32 - n));
    for (let off = 0; off < total; off += 64) {
      for (let i = 0; i < 16; i++) w[i] = dv.getUint32(off + i * 4, false);
      for (let i = 16; i < 64; i++) {
        const s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >>> 3);
        const s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >>> 10);
        w[i] = (w[i - 16] + s0 + w[i - 7] + s1) >>> 0;
      }
      let [a, b, c, d, e, f, g, hh] = h;
      for (let i = 0; i < 64; i++) {
        const t1 = (hh + (rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25)) + ((e & f) ^ (~e & g)) + K[i] + w[i]) >>> 0;
        const t2 = ((rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22)) + ((a & b) ^ (a & c) ^ (b & c))) >>> 0;
        hh = g; g = f; f = e; e = (d + t1) >>> 0; d = c; c = b; b = a; a = (t1 + t2) >>> 0;
      }
      h[0] = (h[0] + a) >>> 0; h[1] = (h[1] + b) >>> 0; h[2] = (h[2] + c) >>> 0; h[3] = (h[3] + d) >>> 0;
      h[4] = (h[4] + e) >>> 0; h[5] = (h[5] + f) >>> 0; h[6] = (h[6] + g) >>> 0; h[7] = (h[7] + hh) >>> 0;
    }
    return h.map((x) => x.toString(16).padStart(8, '0')).join('');
  }

  /** 发给宿主的列对象：只带有值的字段，哈希与发送的是同一个对象（contract-changes 16） */
  function columnSpec(col) {
    const out = { id: col.id, title: col.title, prompt: col.prompt || '', type: col.type };
    const ch = cleanChoices(col.choices);
    if (ch.length) out.choices = ch;
    if (col.guidance) out.guidance = col.guidance;
    if (Array.isArray(col.dependsOnColumnIds) && col.dependsOnColumnIds.length) {
      out.dependsOnColumnIds = col.dependsOnColumnIds.slice(0, LIMITS.dependsOn);
    }
    if (col.playbookFileId != null && String(col.playbookFileId).trim()) {
      out.playbookFileId = String(col.playbookFileId).trim();
    }
    const lang = normOutputLang(col.outputLanguage);
    if (lang) out.outputLanguage = lang;
    if (col.type === 'date' && DATE_FORMATS.indexOf(col.dateFormat) >= 0) out.dateFormat = col.dateFormat;
    if (col.type === 'amount' && AMOUNT_FORMATS.indexOf(col.amountFormat) >= 0) out.amountFormat = col.amountFormat;
    return out;
  }
  const promptHashCache = new Map();
  function promptHash(col, tableInstructions) {
    const s = columnSpec(col);
    const lang = normOutputLang(s.outputLanguage);
    const inst = normTableInstructions(tableInstructions);
    const hasV2 = !!(lang || inst);
    const hasV1 = !!((s.dependsOnColumnIds && s.dependsOnColumnIds.length) || s.playbookFileId != null);
    const arr = [s.title, s.prompt, s.type, s.choices || [], s.guidance || ''];
    if (hasV1 || hasV2) arr.push(s.dependsOnColumnIds || [], s.playbookFileId || null);
    if (hasV2) arr.push(lang, inst);
    const payload = JSON.stringify(arr);
    let hit = promptHashCache.get(payload);
    if (hit) return hit;
    hit = sha256Hex(payload).slice(0, 32);
    if (promptHashCache.size > 4096) promptHashCache.clear();
    promptHashCache.set(payload, hit);
    return hit;
  }

  /** 判断给 colId 添加 candidateDepId 依赖是否会形成环 */
  function wouldCreateCycle(cols, colId, candidateDepId) {
    if (!colId || !candidateDepId || colId === candidateDepId) return true;
    const byId = new Map((cols || []).map((c) => [c.id, c]));
    const stack = [candidateDepId];
    const visited = new Set();
    while (stack.length) {
      const cur = stack.pop();
      if (cur === colId) return true;
      if (visited.has(cur)) continue;
      visited.add(cur);
      const node = byId.get(cur);
      if (node && Array.isArray(node.dependsOnColumnIds)) {
        node.dependsOnColumnIds.forEach((d) => stack.push(d));
      }
    }
    return false;
  }

  /** 一行的所有成员文件 ID（单文件返回 [fileId]，文件组返回 groupFileIds） */
  function rowFileIds(row) {
    if (row && Array.isArray(row.groupFileIds) && row.groupFileIds.length > 1) return row.groupFileIds.map(String);
    return row && row.fileId != null ? [String(row.fileId)] : [];
  }
  function isGroupRow(row) { return rowFileIds(row).length > 1; }

  // ---------------------------------------------------------------- 文件状态
  function pctOf(read, total) {
    if (!(total > 0)) return 100;
    return Math.max(0, Math.min(99, Math.floor((read / total) * 100)));
  }
  function parseChars(s) {
    const m = /^(\d+)\/(\d+)$/.exec(String(s || ''));
    return m ? { read: +m[1], total: +m[2] } : null;
  }

  /**
   * 一行文件现在是什么状态。ctx: { files: Map, cells: Map, cols: [], run, runFiles: Map }
   * cat: read | bad | partial | failed | queued | missing；live: queued | running（只在运行中）
   */
  function fileState(row, ctx) {
    const members = rowFileIds(row);
    const f = ctx.files.get(row.fileId);
    const anyPresent = !!f || members.some((id) => ctx.files.has(id));
    if (!anyPresent) return { cat: 'missing', cls: 'missing' };
    const active = isActiveRun(ctx.run);
    const rf = ctx.runFiles.get(row.fileId);
    let staleFile = false;
    let partial = null;
    let classes = [];
    let anyCell = false;
    let anyAnswered = false;
    let detail = '';
    for (const c of ctx.cols) {
      const cell = ctx.cells.get(cellKey(row.fileId, c.id));
      if (!cell) continue;
      anyCell = true;
      if (cell.status === 'stale_file') staleFile = true;
      const ch = cell.looked && parseChars(cell.looked.chars);
      if (ch && ch.read < ch.total) partial = ch;
      if (cell.basis === 'not_read' && cell.failure) {
        // 条件依赖列跳过属于单格状态，不算整份文件读不了
        if (cell.failure.class === 'dependency_skipped') { anyAnswered = true; continue; }
        classes.push(cell.failure.class);
        if (!detail && cell.failure.detail) detail = String(cell.failure.detail);
      } else if (cell.status !== 'pending' && cell.status !== 'running') anyAnswered = true;
    }
    // 运行中：这份文件在本次运行里排队或正在读。之前读过、已有答案的文件仍按原来的类计数（只跑一列时
    // 计数行照样说清整张表，film r1 #10）；本次运行自己的进度在标题行
    let live = null;
    if (rf && active) {
      if (rf.status === 'queued') live = 'queued';
      else if (rf.status === 'reading' || rf.status === 'read' || rf.status === 'running') live = 'running';
      if (live && !anyAnswered) return { cat: 'queued', live };
    }
    const withLive = (o) => (live ? Object.assign(o, { live }) : o);
    if (rf && rf.failureClass && rf.failureClass !== 'cancelled' && rf.failureClass !== 'too_large') {
      const cls = rf.failureClass;
      if (UNREADABLE.indexOf(cls) >= 0) return { cat: 'bad', cls, detail: String(rf.failureDetail || detail || '') };
      if (RETRYABLE.indexOf(cls) >= 0 && !anyAnswered) return { cat: 'failed', cls, retryable: true };
    }
    if (rf && !active && (rf.status === 'queued' || rf.status === 'reading' || rf.status === 'cancelled') && !anyAnswered) {
      return { cat: 'queued', toread: true };
    }
    if (rf && rf.charsTotal > 0 && rf.charsRead < rf.charsTotal && rf.status === 'done') partial = { read: rf.charsRead, total: rf.charsTotal };
    if (!anyCell) return { cat: 'queued', toread: true, fresh: true };
    if (!anyAnswered && classes.length) {
      const cls = classes[0];
      if (UNREADABLE.indexOf(cls) >= 0) return { cat: 'bad', cls, detail };
      if (RETRYABLE.indexOf(cls) >= 0) return { cat: 'failed', cls, retryable: true };
    }
    if (partial || classes.indexOf('too_large') >= 0) {
      const p = partial || { read: 0, total: 0 };
      return withLive({ cat: 'partial', pct: pctOf(p.read, p.total), staleFile, retryable: classes.indexOf('model_error') >= 0 });
    }
    return withLive({ cat: 'read', staleFile });
  }
  const rowBad = (fs) => fs.cat === 'bad' || fs.cat === 'failed' || fs.cat === 'missing';
  /**
   * 扫描件读不了，是因为 OCR 没开（重读也没用，要先去设置里开），还是开了但识别失败（可以再试）。
   * 契约里 no_text_layer 就是“扫描件且没开 OCR”；宿主识别失败时也报 no_text_layer，固定说法里写“识别失败”。
   */
  function ocrOff(fs) {
    if (!fs || fs.cat !== 'bad') return false;
    if (fs.cls === 'ocr_not_allowed') return true;
    if (fs.cls !== 'no_text_layer') return false;
    return !/识别失败|識別失敗|could not be recogni[sz]ed|recogni[sz]ation failed|OCR failed/i.test(fs.detail || '');
  }

  /**
   * 表里有扫描件：有文件因为没有文字层读不了。宿主不标记识别成功的扫描件，seen 记下这次打开面板以来见过的，
   * 开了 OCR 重读成功后仍算（contract-changes 29）
   */
  function hasScan(ctx, seen) {
    const rows = activeRows(ctx);
    rows.forEach((r) => { const fs = fileState(r, ctx); if (fs.cat === 'bad' && (fs.cls === 'no_text_layer' || fs.cls === 'ocr_not_allowed')) seen.add(String(r.fileId)); });
    return rows.some((r) => seen.has(String(r.fileId)));
  }

  // ---------------------------------------------------------------- 格子
  /** 律师确认时看到的 AI 答案的指纹：确认后答案被别的运行改了，确认就不再算数（review-2407 #4） */
  const hashCache = typeof WeakMap !== 'undefined' ? new WeakMap() : null;
  function answerHash(cell) {
    if (!cell) return '';
    if (hashCache && hashCache.has(cell)) return hashCache.get(cell);
    const tuple = [cell.basis || null, cell.value || null, (cell.quotes || []).map((q) => q.text || ''), cell.conflict ? cell.conflict.kind : null];
    if (cell.playbookContentHash) tuple.push(cell.playbookContentHash);
    const v = sha256Hex(JSON.stringify(tuple)).slice(0, 16);
    if (hashCache) hashCache.set(cell, v);
    return v;
  }
  function isExplicitLocked(rv) { return !!(rv && rv.locked === true); }
  function isLocked(rv) { return !!rv && (rv.locked === true || rv.state === 'confirmed' || rv.state === 'edited'); }
  function riskOf(rv) { return rv && (rv.risk === 'high' || rv.risk === 'medium' || rv.risk === 'low') ? rv.risk : null; }
  function cellScopeStale(row, cell) {
    return !!(row && row.scopeSeq > 0 && cell && (cell.seq == null || cell.seq <= row.scopeSeq));
  }
  function rvScopeStale(row, rv) {
    return !!(row && row.scopeSeq > 0 && rv && rv.state === 'confirmed' && (rv.scopeSeq || 0) < row.scopeSeq);
  }
  function isLockedForRow(row, rv) {
    if (isExplicitLocked(rv)) return true;
    if (!isLocked(rv)) return false;
    if (rvScopeStale(row, rv)) return false;
    return true;
  }
  function depSkipReason(failure, cols, t) {
    const depId = failure && failure.dependencyColumnId;
    const depCol = depId && cols ? cols.find((x) => x.id === depId) : null;
    if (depCol && depCol.title) return t('panel.dep.skippedWhy', { col: depCol.title });
    return t('panel.dep.skippedWhyGeneric');
  }
  function cellBaseStale(row, col, cell, ctx) {
    if (!cell || !cell.basis || cell.basis === 'not_read') return false;
    if (cell.status === 'pending' || cell.status === 'running') return false;
    if (cellScopeStale(row, cell)) return true;
    if (cell.status === 'stale_file' || cell.status === 'stale_prompt' || cell.status === 'stale_playbook') return true;
    if (cell.promptHash && cell.promptHash !== promptHash(col, ctx && ctx.tableInstructions)) return true;
    return false;
  }
  function colSourceStale(row, col, ctx, visited) {
    if (!col) return false;
    const cell = ctx.cells && ctx.cells.get(cellKey(row.fileId, col.id));
    if (cellBaseStale(row, col, cell, ctx)) return true;
    return depInputsStale(row, col, cell, ctx, visited);
  }
  /** 依赖列的上游答案重跑、被律师修改、被 AI 批量归类，或上游链（A -> B -> C）本身已过期后，下游结果应标为待重跑 */
  function depInputsStale(row, col, cell, ctx, visitedIn) {
    if (!col || !Array.isArray(col.dependsOnColumnIds) || !col.dependsOnColumnIds.length || !cell) return false;
    const visited = visitedIn || new Set();
    if (visited.has(col.id)) return false;
    const nextVisited = new Set(visited);
    nextVisited.add(col.id);
    const colById = new Map((ctx.cols || []).map((x) => [x.id, x]));
    const cellSeq = cell.seq != null ? cell.seq : null;
    const cellTs = cell.updatedAt ? Date.parse(cell.updatedAt) : NaN;
    for (let i = 0; i < col.dependsOnColumnIds.length; i++) {
      const depId = col.dependsOnColumnIds[i];
      if (nextVisited.has(depId)) continue;
      const depCol = colById.get(depId);
      if (!depCol) continue;
      const dk = cellKey(row.fileId, depId);
      const depCell = ctx.cells && ctx.cells.get(dk);
      const depRv = ctx.rv && ctx.rv.get(dk);
      if (depCell && cellSeq != null && depCell.seq != null && depCell.seq > cellSeq) return true;
      const depEdited = !!(depRv && (depRv.state === 'edited' || depRv.state === 'cleared'));
      if (depEdited) {
        if (depRv.editSeq != null && cellSeq != null && depRv.editSeq >= cellSeq) return true;
        const ts = depRv.clearedAt || depRv.at;
        if (ts && !isNaN(cellTs) && Date.parse(ts) > cellTs) return true;
      }
      const depBatch = !!(depRv && !depEdited && (depRv.batchValue != null || depRv.batchShort != null));
      if (depBatch) {
        const batchAt = (depRv.batch && depRv.batch.at) || depRv.at || null;
        if (batchAt && !isNaN(cellTs)) {
          const bTs = Date.parse(batchAt);
          if (isNaN(bTs) || bTs > cellTs) return true;
        } else {
          return true;
        }
      }
      // 仅律师手动覆盖（depEdited）屏蔽上游原抽取的过期传播；显式锁不使过期抽取变新，且支持传递依赖 A -> B -> C
      if (!depEdited && colSourceStale(row, depCol, ctx, nextVisited)) return true;
    }
    return false;
  }

  /** 宿主标的「引文没有直接写明这个答案」（模型推断、拼合，或答案自称隐含 / 可能构成，contract-changes 24）：note 是宿主的固定说法 */
  function checkNote(cell) {
    const c = cell && cell.value && cell.value.check;
    if (!c) return null;
    return typeof c === 'object' && c.note ? String(c.note) : '';
  }
  function yesnoShort(cell) {
    if (cell.basis === 'silent') return 'none';
    if (cell.conflict && cell.conflict.kind !== 'amended') return 'check';
    // value.check 不改是 / 否：格子写“是”再带需核对标签（needsCheck 已算它），律师可以直接确认（review-2408-b #1）
    if (cell.verified === false) return 'check';
    const v = cell.value || {};
    if (v.bool === true) return 'yes';
    if (v.bool === false) return 'no';
    return 'check';
  }
  function needsCheck(cell, col) {
    if (cell.basis !== 'clause') return false;
    if (cell.conflict && cell.conflict.kind !== 'amended') return true;
    if (cell.verified === false) return true;
    if (checkNote(cell) != null) return true;
    if (col.type === 'yesno') return yesnoShort(cell) === 'check';
    return false;
  }
  const isMismatch = (cell) => !!(cell && cell.conflict && cell.conflict.kind === 'words_vs_figures');
  const normQuote = (x) => String(x || '').replace(/\s+/g, '');
  /**
   * 被补充协议修改的原条款（conflict.kind 为 amended 时的 conflict.quotes）。宿主现在只放与修改条款不同的那段原文，
   * 原文没有这一条时为空；老宿主把答案引文抄了一份进来，这里去掉与答案引文相同的，不把修改条款再当原条款显示一遍（film #13）
   */
  function oldQuotes(cell) {
    if (!cell || !cell.conflict || cell.conflict.kind !== 'amended') return [];
    const mine = new Set((cell.quotes || []).map((q) => normQuote(q.text || (q.locator && q.locator.quote))));
    return (cell.conflict.quotes || []).filter((q) => { const k = normQuote(q && (q.text || (q.locator && q.locator.quote))); return k && !mine.has(k); });
  }

  function groupDigits(s) {
    const m = /^(-?)(\d+)(\.\d+)?$/.exec(String(s));
    if (!m) return String(s);
    return m[1] + m[2].replace(/\B(?=(\d{3})+(?!\d))/g, ',') + (m[3] || '');
  }
  function formatDateValue(rawDate, rawText, dateFormat) {
    const fmt = dateFormat === 'zh' ? 'zh' : 'iso';
    const dStr = String(rawDate || '').trim();
    const tStr = String(rawText || '').trim();
    let y = null; let mo = null; let day = null;
    const iso = /^(\d{4})(?:-(\d{1,2})(?:-(\d{1,2}))?)?$/.exec(dStr) || /^(\d{4})(?:-(\d{1,2})(?:-(\d{1,2}))?)?$/.exec(tStr);
    if (iso) {
      y = iso[1]; mo = iso[2] ? +iso[2] : null; day = iso[3] ? +iso[3] : null;
    } else {
      const zh = /^(\d{4})\s*[年/.]\s*(\d{1,2})(?:\s*[月/.]\s*(\d{1,2})\s*日?)?$/.exec(tStr);
      if (zh) { y = zh[1]; mo = +zh[2]; day = zh[3] ? +zh[3] : null; }
    }
    if (!y) return dStr || tStr;
    if (fmt === 'zh') {
      if (mo != null && day != null) return y + '年' + mo + '月' + day + '日';
      if (mo != null) return y + '年' + mo + '月';
      return y + '年';
    }
    const pad2 = (n) => String(n).padStart(2, '0');
    if (mo != null && day != null) return y + '-' + pad2(mo) + '-' + pad2(day);
    if (mo != null) return y + '-' + pad2(mo);
    return y;
  }
  const CUR_TOKENS = [
    ['CNY', /^(?:CNY|RMB|人民币|人民幣|￥|¥)\s*/i, /\s*(?:CNY|RMB|人民币|人民幣)$/i],
    ['HKD', /^(?:HKD|HK\$|港币|港幣)\s*/i, /\s*(?:HKD|港币|港幣)$/i],
    ['SGD', /^(?:SGD|S\$|新加坡元|新币|新幣)\s*/i, /\s*(?:SGD|新加坡元|新币|新幣)$/i],
    ['USD', /^(?:USD|US\$|\$|美元)\s*/i, /\s*(?:USD|美元)$/i],
    ['EUR', /^(?:EUR|€|欧元|歐元)\s*/i, /\s*(?:EUR|欧元|歐元)$/i],
    ['GBP', /^(?:GBP|£|英镑|英鎊)\s*/i, /\s*(?:GBP|英镑|英鎊)$/i],
    ['JPY', /^(?:JPY|日元|日圓)\s*/i, /\s*(?:JPY|日元|日圓)$/i]
  ];
  function parseAmountParts(amountObj, rawText) {
    if (amountObj && amountObj.value != null && isFinite(+amountObj.value)) {
      return { num: +amountObj.value, rawStr: String(amountObj.value), currency: amountObj.currency ? String(amountObj.currency).toUpperCase() : null };
    }
    let body = String(rawText || '').trim();
    if (!body) return null;
    let cur = null;
    for (let i = 0; i < CUR_TOKENS.length; i++) {
      const [code, pre, suf] = CUR_TOKENS[i];
      if (pre.test(body)) { cur = code; body = body.replace(pre, '').trim(); break; }
      if (suf.test(body)) { cur = code; body = body.replace(suf, '').trim(); break; }
    }
    const m = /^(-?(?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d+)?)\s*(亿元|億元|亿|億|万元|萬元|万円|万|萬|만원|만|[x×]10k|million|bn|billion)?\s*(?:元|圓|円|원)?$/i.exec(body);
    if (!m) return null;
    let num = +m[1].replace(/,/g, '');
    if (!isFinite(num)) return null;
    const unit = (m[2] || '').toLowerCase();
    if (unit === '亿' || unit === '億' || unit === '亿元' || unit === '億元') num *= 1e8;
    else if (unit === '万' || unit === '萬' || unit === '万元' || unit === '萬元' || unit === '万円' || unit === '만' || unit === '만원' || unit === 'x10k' || unit === '×10k') num *= 1e4;
    else if (unit === 'million') num *= 1e6;
    else if (unit === 'bn' || unit === 'billion') num *= 1e9;
    return { num, rawStr: String(num), currency: cur };
  }
  function trimDecimal(num, maxDec) {
    const fixed = Number(num).toFixed(maxDec);
    return fixed.replace(/\.?0+$/, '');
  }
  function formatAmountValue(amountObj, rawText, amountFormat, t) {
    const fmt = amountFormat || 'original';
    if (fmt === 'original') {
      if (rawText) return String(rawText);
      if (amountObj && amountObj.value != null) {
        return (amountObj.currency ? amountObj.currency + ' ' : '') + groupDigits(amountObj.value);
      }
      return '';
    }
    const parts = parseAmountParts(amountObj, rawText);
    if (!parts) return String(rawText || '');
    const curPrefix = parts.currency ? parts.currency + ' ' : '';
    if (fmt === 'wan') {
      const wan = parts.num / 10000;
      const numStr = groupDigits(trimDecimal(wan, 4));
      const unit = t ? t('panel.fmt.wanUnit') : '万';
      return curPrefix + numStr + unit;
    }
    if (fmt === 'currency') {
      const isInt = Math.abs(parts.num - Math.round(parts.num)) < 1e-9;
      const numStr = groupDigits(isInt ? String(Math.round(parts.num)) : Number(parts.num).toFixed(2));
      return curPrefix + numStr;
    }
    return String(rawText || '');
  }
  /** 答案第一行的文字（不含标签） */
  function answerText(cell, col, t) {
    const v = cell.value || {};
    if (cell.basis === 'silent') return t('panel.v.none');
    if (col.type === 'yesno') {
      const short = yesnoShort(cell);
      if (normOutputLang(col.outputLanguage) && (short === 'yes' || short === 'no') && v.text && String(v.text).trim()) {
        return String(v.text).trim();
      }
      return t('panel.v.' + short);
    }
    if (col.type === 'date' && (v.date || v.text)) return formatDateValue(v.date, v.text, col.dateFormat);
    if (col.type === 'amount' && (v.amount || v.text)) return formatAmountValue(v.amount, v.text, col.amountFormat, t);
    if (col.type === 'choice' && v.choice) return String(v.choice);
    if (v.text) return String(v.text);
    if (v.choice) return String(v.choice);
    if (v.date) return v.date;
    return cell.detail ? String(cell.detail) : '';
  }
  function reasonText(cell) {
    const v = cell.value || {};
    return String(v.reason || cell.detail || '');
  }

  /**
   * 一个格子的显示与归类。kind:
   *   rowmsg（整行读不了）| queued（排队，—）| running（骨架）| notRun（没运行过，—）| notReached（没读到）| answer
   * cat（计数行的类）：todo confirmed edited none check stale pending nores
   */
  function cellInfo(row, col, ctx, t, fsIn) {
    const fs = fsIn || fileState(row, ctx);
    const k = cellKey(row.fileId, col.id);
    const cell = ctx.cells.get(k);
    let rv = ctx.rv.get(k);
    if (isManualCol(col)) {
      const flag = cellFlag(rv);
      const flagReason = rv && rv.flagReason ? String(rv.flagReason) : '';
      const explicitLocked = isExplicitLocked(rv);
      const hasVal = !!(rv && rv.state === 'edited' && String(rv.value || '').trim() !== '');
      const base = { fs, cell: null, rv, locked: hasVal || explicitLocked, explicitLocked, reconfirm: false, flag, flagReason, batchEdited: false, manual: true };
      if (hasVal) return Object.assign(base, { kind: 'answer', cat: 'edited', stale: false, d: display(null, col, rv, t) });
      return Object.assign(base, { kind: 'manualEmpty', cat: 'pending' });
    }
    if (rowBad(fs)) return { kind: 'rowmsg', cat: 'nores', fs };
    const scopeStale = cellScopeStale(row, cell);
    const rvStaleScope = rvScopeStale(row, rv);
    const promptStale = !!(cell && cell.basis && cell.basis !== 'not_read' && (cell.status === 'stale_prompt' || (cell.promptHash && cell.promptHash !== promptHash(col, ctx.tableInstructions))));
    const fileStale = !!(cell && cell.basis && cell.basis !== 'not_read' && cell.status === 'stale_file');
    const playbookStale = !!(cell && cell.basis && cell.basis !== 'not_read' && cell.status === 'stale_playbook');
    const depStale = !!(cell && cell.basis && cell.basis !== 'not_read' && depInputsStale(row, col, cell, ctx));
    const sourceStale = scopeStale || fileStale || promptStale || playbookStale || depStale;
    const reconfirm = !!(rv && rv.state === 'confirmed' && (rvStaleScope || sourceStale || (rv.aiHash && cell && cell.basis && cell.basis !== 'not_read' && answerHash(cell) !== rv.aiHash)));
    if (reconfirm) {
      // Retain orthogonal explicit lock/risk/flag/batch metadata even when confirmation is invalidated
      const kept = {};
      if (rv && rv.locked) { kept.locked = true; kept.lockedAt = rv.lockedAt || null; }
      if (rv && rv.risk) kept.risk = rv.risk;
      if (rv && rv.flag) kept.flag = rv.flag;
      if (rv && rv.flagReason) kept.flagReason = rv.flagReason;
      if (rv && rv.batchValue != null) kept.batchValue = rv.batchValue;
      if (rv && rv.batchShort != null) kept.batchShort = rv.batchShort;
      if (rv && rv.batchNote != null) kept.batchNote = rv.batchNote;
      if (rv && rv.batch != null) kept.batch = rv.batch;
      rv = Object.keys(kept).length ? kept : null;
    }
    const hasReviewState = !!(rv && (rv.state === 'confirmed' || rv.state === 'edited'));
    const explicitLocked = isExplicitLocked(rv);
    const locked = hasReviewState || explicitLocked;
    const flag = cellFlag(rv);
    const flagReason = rv && rv.flagReason ? String(rv.flagReason) : '';
    const batchEdited = !!(rv && rv.state !== 'edited' && (rv.batchValue != null || rv.batchShort != null));
    const base = { fs, cell, rv, locked, explicitLocked, reconfirm, flag, flagReason, batchEdited };
    if (cell && cell.status === 'running') return Object.assign(base, { kind: 'running', cat: 'pending' });
    if (cell && cell.status === 'pending') return Object.assign(base, { kind: 'queued', cat: 'pending', old: cell.basis ? display(cell, col, rv, t) : null });
    if (ctx.optimisticPending && ctx.optimisticPending.has(k) && !locked) {
      return Object.assign(base, { kind: 'queued', cat: 'pending', old: cell && cell.basis && cell.basis !== 'not_read' ? display(cell, col, rv, t) : null });
    }
    if (!cell || (cell.basis === 'not_read' && cell.failure && cell.failure.class === 'cancelled')) {
      if (hasReviewState) return Object.assign(base, { kind: 'answer', cat: rv.state, d: display(null, col, rv, t) });
      return Object.assign(base, { kind: 'notRun', cat: 'pending' });
    }
    if (cell.basis === 'not_read') {
      if (hasReviewState) return Object.assign(base, { kind: 'answer', cat: rv.state, d: display(cell, col, rv, t) });
      const cls = cell.failure && cell.failure.class;
      if (cls === 'dependency_skipped') {
        const promptChanged = !!(cell.promptHash && cell.promptHash !== promptHash(col, ctx.tableInstructions));
        if (scopeStale || promptChanged || depInputsStale(row, col, cell, ctx)) return Object.assign(base, { kind: 'notRun', cat: 'pending' });
        return Object.assign(base, {
          kind: 'depSkipped', cat: 'nores', cls,
          depColId: cell.failure && cell.failure.dependencyColumnId,
          depStatus: cell.failure && cell.failure.dependencyStatus,
          detail: depSkipReason(cell.failure, ctx.cols, t)
        });
      }
      return Object.assign(base, { kind: 'notReached', cat: 'nores', failed: RETRYABLE.indexOf(cls) >= 0, cls });
    }
    const d = display(cell, col, rv, t);
    let cat;
    const stale = !hasReviewState && sourceStale;
    if (hasReviewState) cat = rv.state;
    else if (stale) cat = 'stale';
    else if (reconfirm || needsCheck(cell, col)) cat = 'check';
    else if (cell.basis === 'silent') cat = 'none';
    else cat = 'todo';
    return Object.assign(base, { kind: 'answer', cat, stale, d });
  }

  /** 第一行、第二行、短值、标签。优先级：律师修改 > AI 批量归类/确认冻结值 > AI 抽取原值 */
  function display(cell, col, rv, t) {
    if (rv && rv.state === 'edited') {
      const hasCustomVal = col.type === 'yesno' && rv.value != null && String(rv.value).trim() !== '' && !rv.short;
      const short = col.type === 'yesno' && !hasCustomVal ? (rv.short || 'none') : null;
      let text = short ? t('panel.v.' + short) : String(rv.value || '');
      if (!short && col.type === 'date' && text) text = formatDateValue('', text, col.dateFormat);
      if (!short && col.type === 'amount' && col.amountFormat && col.amountFormat !== 'original' && text) text = formatAmountValue(null, text, col.amountFormat, t);
      return {
        text,
        why: String(rv.note || (cell ? reasonText(cell) : '')),
        short, edited: true
      };
    }
    if (rv && (rv.batchValue != null || rv.batchShort != null)) {
      const short = col.type === 'yesno' && rv.batchShort ? rv.batchShort : null;
      return {
        text: short ? t('panel.v.' + short) : String(rv.batchValue || ''),
        why: String(rv.batchNote || (cell ? reasonText(cell) : '')),
        short, batchEdited: true
      };
    }
    if (rv && rv.state === 'confirmed' && (rv.confirmedValue != null || rv.confirmedShort != null)) {
      const short = col.type === 'yesno' && rv.confirmedShort ? rv.confirmedShort : null;
      return {
        text: short ? t('panel.v.' + short) : String(rv.confirmedValue || ''),
        why: String(rv.note || (cell ? reasonText(cell) : '')),
        short
      };
    }
    if (!cell) {
      // 旧版迁移来的已确认格子：只有律师层
      return { text: col.type === 'yesno' ? t('panel.v.' + (rv && rv.short || 'none')) : String((rv && rv.value) || ''), why: String((rv && rv.note) || ''), short: rv && rv.short };
    }
    const mismatch = isMismatch(cell);
    const short = col.type === 'yesno' ? yesnoShort(cell) : (cell.basis === 'silent' ? 'none' : (needsCheck(cell, col) ? 'check' : null));
    let why = reasonText(cell);
    if (mismatch) why = String((cell.value && cell.value.text) || (cell.conflict && cell.conflict.note) || why);
    // 宿主的 note 只写中文或英文：一律显示插件自己按界面语言的说法（review-2408-b #4）
    const check = cell.basis === 'clause' && checkNote(cell) != null ? t('panel.side.checkNote') : null;
    return { text: answerText(cell, col, t), why, short, mismatch, silent: cell.basis === 'silent', check };
  }

  // ---------------------------------------------------------------- 计数与筛选
  const FILE_CATS = ['read', 'bad', 'partial', 'failed', 'queued'];
  const CELL_CATS = ['todo', 'confirmed', 'edited', 'none', 'check', 'stale', 'pending', 'nores'];

  function activeRows(ctx) { return ctx.rows.filter((r) => !r.off); }

  function matchesAssignee(row, assigneeFilter, ctx) {
    if (!assigneeFilter || assigneeFilter === 'all') return true;
    const map = ctx && ctx.assignments;
    const a = map && map.get(String(row.fileId));
    if (assigneeFilter === 'unassigned') return !a;
    if (assigneeFilter === 'mine') return !!(a && ctx.currentUserId != null && String(a.assigneeUserId) === String(ctx.currentUserId));
    if (String(assigneeFilter).startsWith('user:')) {
      return !!(a && String(a.assigneeUserId) === String(assigneeFilter).slice(5));
    }
    return true;
  }

  function counts(ctx, t, ui) {
    const fc = { read: 0, bad: 0, partial: 0, failed: 0, queued: 0 };
    const cc = {}; CELL_CATS.forEach((k) => { cc[k] = 0; });
    const rf = { red: 0, amber: 0, green: 0 };
    const assigneeFilter = ui && ui.assignee;
    const rows = activeRows(ctx).filter((r) => matchesAssignee(r, assigneeFilter, ctx));
    rows.forEach((r) => {
      const fs = fileState(r, ctx);
      fc[fs.cat === 'missing' ? 'bad' : fs.cat]++;
      ctx.cols.forEach((c) => {
        const ci = cellInfo(r, c, ctx, t, fs);
        cc[ci.cat]++;
        if (ci.flag && ci.flag in rf) rf[ci.flag]++;
      });
    });
    return { files: rows.length, cells: rows.length * ctx.cols.length, fc, cc, rf };
  }

  const NORES = '\u0000nores';
  function filterVal(row, col, ctx, t) {
    const ci = cellInfo(row, col, ctx, t);
    if (ci.kind !== 'answer') return NORES;
    if (col.type === 'yesno') return ci.d.short || (ci.d.text ? String(ci.d.text) : 'check');
    if (ci.d.silent && !ci.d.edited) return 'none';
    if (col.type === 'date') return String(ci.d.text).slice(0, 4);
    return String(ci.d.text);
  }

  function sortKey(row, col, ctx, t) {
    const ci = cellInfo(row, col, ctx, t);
    if (ci.kind !== 'answer') return null;
    if (col.type === 'yesno') { const o = { yes: 0, no: 1, check: 2, none: 3 }[ci.d.short]; return o == null ? 4 : o; }
    if (ci.d.silent && !ci.d.edited) return null;
    if (col.type === 'amount') {
      const v = ci.cell && ci.cell.value && ci.cell.value.amount;
      if (!ci.d.edited && v && v.value != null && isFinite(+v.value)) return +v.value;
      const p = parseAmountParts(null, ci.d.text);
      if (p) return p.num;
      const m = String(ci.d.text).replace(/,/g, '').match(/-?\d+(\.\d+)?/);
      return m ? +m[0] : null;
    }
    return String(ci.d.text);
  }

  function fileLabel(row, ctx) {
    const members = rowFileIds(row);
    const f = ctx.files.get(row.fileId);
    const path = (f && f.path) || row.pathAtAdd || '';
    const rawName = (f && f.name) || path.split('/').pop() || row.fileId;
    const folder = path.split('/').slice(0, -1).join('/');
    if (members.length > 1) {
      const memberNames = members.map((id) => { const mf = ctx.files.get(id); return (mf && mf.name) || id; });
      const name = row.groupName || rawName;
      return { name, folder, path, ext: extOf(rawName), groupCount: members.length, memberNames, groupMembers: memberNames };
    }
    return { name: rawName, folder, path, ext: extOf(rawName), groupCount: 1, memberNames: [rawName], groupMembers: [rawName] };
  }

  /** 搜索 → 指派筛选 → 计数筛选 → 按答案筛选 → 排序。ui: { search, assignee, chip:{k,v}, filters:{colId:[...]}, sort:{col,dir} } */
  function visibleRows(ctx, ui, t, lang) {
    let rows = activeRows(ctx);
    if (ui.assignee && ui.assignee !== 'all') {
      rows = rows.filter((r) => matchesAssignee(r, ui.assignee, ctx));
    }
    if (ui.search) {
      const q = ui.search.toLowerCase();
      rows = rows.filter((r) => fileLabel(r, ctx).path.toLowerCase().includes(q));
    }
    if (ui.nlFilter && Array.isArray(ui.nlFilter.fileIds)) {
      const allow = new Set(ui.nlFilter.fileIds.map(String));
      rows = rows.filter((r) => allow.has(String(r.fileId)));
    }
    if (ui.chip) {
      if (ui.chip.k === 'f') rows = rows.filter((r) => { const c = fileState(r, ctx).cat; return (c === 'missing' ? 'bad' : c) === ui.chip.v; });
      else if (ui.chip.k === 'r') rows = rows.filter((r) => ctx.cols.some((c) => cellFlag(ctx.rv.get(cellKey(r.fileId, c.id))) === ui.chip.v));
      else rows = rows.filter((r) => { const fs = fileState(r, ctx); return ctx.cols.some((c) => cellInfo(r, c, ctx, t, fs).cat === ui.chip.v); });
    }
    const filters = ui.filters || {};
    Object.keys(filters).forEach((cid) => {
      const col = ctx.cols.find((c) => c.id === cid);
      const set = filters[cid];
      if (!col || !set || !set.length) return;
      rows = rows.filter((r) => set.indexOf(filterVal(r, col, ctx, t)) >= 0);
    });
    if (ui.sort) {
      const dir = ui.sort.dir === 'desc' ? -1 : 1;
      const col = ctx.cols.find((c) => c.id === ui.sort.col);
      const collator = typeof Intl !== 'undefined' ? new Intl.Collator(lang || undefined, { numeric: true }) : null;
      const keyed = rows.map((r) => ({ r, k: col ? sortKey(r, col, ctx, t) : fileLabel(r, ctx).path }));
      keyed.sort((a, b) => {
        if (a.k == null && b.k == null) return a.r.order - b.r.order;
        if (a.k == null) return 1;
        if (b.k == null) return -1;
        const d = typeof a.k === 'number' && typeof b.k === 'number' ? a.k - b.k
          : (collator ? collator.compare(String(a.k), String(b.k)) : String(a.k).localeCompare(String(b.k)));
        return d * dir || a.r.order - b.r.order;
      });
      rows = keyed.map((x) => x.r);
    }
    return rows;
  }

  // ---------------------------------------------------------------- 运行范围
  /**
   * 把一组目标格子变成 extract.start 的参数：files × columns 减去 skip。
   * 锁定格（已确认 / 已修改）永远进 skip；读不了的文件不进 files。
   */
  function runPlan(targets, ctx) {
    const rowById = new Map(ctx.rows.map((r) => [r.fileId, r]));
    const colByIdAll = new Map(ctx.cols.map((c) => [c.id, c]));
    const want = new Set();
    targets.forEach(([f, c]) => {
      const colObj = colByIdAll.get(c);
      if (isManualCol(colObj)) return;
      const rv = ctx.rv.get(cellKey(f, c));
      const cell = ctx.cells.get(cellKey(f, c));
      const staleConfirmation = rv && rv.state === 'confirmed' && !rv.locked && cell && cell.status === 'stale_playbook';
      if (!staleConfirmation && isLockedForRow(rowById.get(f), rv)) return;
      want.add(cellKey(f, c));
    });
    const rowOrder = ctx.rows.map((r) => r.fileId);
    const colOrder = ctx.cols.map((c) => c.id);
    const fileSet = new Set(); const colSet = new Set();
    want.forEach((k) => { const i = k.indexOf(':'); fileSet.add(k.slice(0, i)); colSet.add(k.slice(i + 1)); });
    const files = rowOrder.filter((f) => fileSet.has(f));
    const colIds = colOrder.filter((c) => colSet.has(c));
    const skip = [];
    files.forEach((f) => colIds.forEach((c) => { if (!want.has(cellKey(f, c))) skip.push([f, c]); }));
    const validColIds = new Set(ctx.cols.map((c) => c.id));
    const columns = colIds.map((id) => {
      const spec = columnSpec(ctx.cols.find((c) => c.id === id));
      if (Array.isArray(spec.dependsOnColumnIds)) {
        const cleaned = spec.dependsOnColumnIds.filter((d) => validColIds.has(d) && d !== spec.id);
        if (cleaned.length) spec.dependsOnColumnIds = cleaned;
        else delete spec.dependsOnColumnIds;
      }
      return spec;
    });
    const fileGroups = {};
    let totalMemberFiles = 0;
    const seenMembers = new Set();
    files.forEach((f) => {
      const r = rowById.get(f);
      const members = r ? rowFileIds(r) : [f];
      if (members.length > 1) fileGroups[f] = members;
      members.forEach((m) => seenMembers.add(m));
    });
    totalMemberFiles = seenMembers.size;
    // 传递律师已修改的依赖列值及人工输入列值（dependencyValues），下游条件列以律师最终版本为准
    const depIdsNeeded = new Set();
    columns.forEach((c) => { if (Array.isArray(c.dependsOnColumnIds)) c.dependsOnColumnIds.forEach((d) => depIdsNeeded.add(d)); });
    const dependencyValues = {};
    if (depIdsNeeded.size) {
      files.forEach((f) => {
        depIdsNeeded.forEach((depId) => {
          const depCol = colByIdAll.get(depId);
          const rv = ctx.rv && ctx.rv.get(cellKey(f, depId));
          if (!rv) return;
          const isEdit = rv.state === 'edited';
          const isBatch = !isEdit && (rv.batchValue != null || rv.batchShort != null);
          if (!isEdit && !isBatch) return;
          if (!dependencyValues[f]) dependencyValues[f] = {};
          const titleOpt = depCol && depCol.title ? { title: String(depCol.title).slice(0, LIMITS.title) } : {};
          const sv = isEdit ? rv.short : rv.batchShort;
          const tv = isEdit ? rv.value : rv.batchValue;
          const nt = isEdit ? (rv.note || '') : (rv.batchNote || '');
          if (depCol && depCol.type === 'yesno' && sv != null) {
            dependencyValues[f][depId] = Object.assign(titleOpt, sv === 'none'
              ? { basis: 'silent', text: '', reason: nt }
              : { basis: 'clause', text: sv === 'yes' ? 'Yes' : 'No', reason: nt });
          } else {
            dependencyValues[f][depId] = Object.assign(titleOpt, tv && String(tv).trim()
              ? { basis: 'clause', text: String(tv).slice(0, 400), reason: String(nt).slice(0, 400) }
              : { basis: 'silent', text: '', reason: String(nt).slice(0, 400) });
          }
        });
      });
    }
    const cells = files.length * colIds.length - skip.length;
    let over = null;
    if (files.length > LIMITS.files || totalMemberFiles > LIMITS.files) over = 'files';
    else if (colIds.length > LIMITS.columns) over = 'columns';
    else if (cells > LIMITS.cells) over = 'cells';
    const tableInstructions = normTableInstructions(ctx.tableInstructions);
    return {
      files, columns, skip, cells, over,
      fileGroups: Object.keys(fileGroups).length ? fileGroups : null,
      dependencyValues: Object.keys(dependencyValues).length ? dependencyValues : null,
      tableInstructions: tableInstructions || null
    };
  }

  /** 10 行试跑：从目标格子中取前 limit（默认 10）份可读行，其余保留待跑 */
  function dryRunTargets(targets, ctx, limit) {
    const cap = limit || 10;
    const rowById = new Map(ctx.rows.map((r) => [r.fileId, r]));
    const rowOrder = activeRows(ctx).map((r) => r.fileId);
    const rank = new Map(rowOrder.map((id, i) => [id, i]));
    const byFile = new Map();
    targets.forEach(([f, c]) => {
      if (isLockedForRow(rowById.get(f), ctx.rv.get(cellKey(f, c)))) return;
      if (!byFile.has(f)) byFile.set(f, []);
      byFile.get(f).push([f, c]);
    });
    const orderedFiles = [...byFile.keys()].sort((a, b) => (rank.has(a) ? rank.get(a) : 1e9) - (rank.has(b) ? rank.get(b) : 1e9));
    const sampleFiles = orderedFiles.slice(0, cap);
    const remainingFiles = orderedFiles.slice(cap);
    const sampleTargets = [];
    const remainingTargets = [];
    sampleFiles.forEach((f) => byFile.get(f).forEach((pair) => sampleTargets.push(pair)));
    remainingFiles.forEach((f) => byFile.get(f).forEach((pair) => remainingTargets.push(pair)));
    return { sampleTargets, sampleRows: sampleFiles.length, remainingTargets, remainingRows: remainingFiles.length };
  }

  /** 数据室增量同步：找出项目/所选文件夹中尚未加入当前表（含文件组成员）的新文件 */
  function detectNewFiles(table, fileList) {
    if (!table) return { newFiles: [], totalProjectNew: 0, lastSyncedAt: null };
    const have = new Set();
    (table.rows || []).forEach((r) => rowFileIds(r).forEach((id) => have.add(String(id))));
    const allNew = (fileList || []).filter((f) => f && f.id != null && !have.has(String(f.id)));
    const scope = table.meta && table.meta.syncScope;
    let scoped = allNew;
    if (scope && !scope.all) {
      if (Array.isArray(scope.excludedFolders)) {
        const excluded = new Set(scope.excludedFolders);
        scoped = allNew.filter((f) => {
          const parts = String(f.path || '').split('/');
          const top = parts.length > 1 ? parts[0] : '';
          return !excluded.has(top);
        });
      } else if (Array.isArray(scope.folders) && scope.folders.length) {
        const allowed = new Set(scope.folders);
        scoped = allNew.filter((f) => {
          const parts = String(f.path || '').split('/');
          const top = parts.length > 1 ? parts[0] : '';
          return allowed.has(top);
        });
      }
    }
    return {
      newFiles: scoped,
      totalProjectNew: allNew.length,
      lastSyncedAt: (table.meta && (table.meta.lastSyncedAt || table.meta.createdAt)) || null
    };
  }

  /** 文件组排序：主合同在前，补充协议 / 修订 / 附件按自然序排在后 */
  const AMEND_RE = /补充|修订|变更|附件|附表|增补|备忘|amendment|supplement|addendum|annex|schedule|side[\s_-]?letter|attachment|rider/i;
  function sortGroupMembers(memberIds, filesMap, locale) {
    const coll = typeof Intl !== 'undefined' ? new Intl.Collator(locale || undefined, { numeric: true }) : null;
    const cmp = (a, b) => (coll ? coll.compare(a, b) : a.localeCompare(b));
    return [...new Set(memberIds.map(String))].sort((a, b) => {
      const fa = filesMap.get(a); const fb = filesMap.get(b);
      const na = (fa && fa.name) || a; const nb = (fb && fb.name) || b;
      const aa = AMEND_RE.test(na) ? 1 : 0; const ab = AMEND_RE.test(nb) ? 1 : 0;
      if (aa !== ab) return aa - ab;
      return cmp(na, nb) || cmp(a, b);
    });
  }

  /** 按直接子文件夹把同目录的多份启用的文件自动合并为文件组（已排除的 off 行与单文件目录保持独立） */
  function autoGroupBySubfolder(rows, filesMap, locale, scopeSeq) {
    const byFolder = new Map();
    const standalone = [];
    (rows || []).forEach((r) => {
      if (r.off || isGroupRow(r)) { standalone.push(r); return; }
      const f = filesMap.get(r.fileId);
      const path = (f && f.path) || r.pathAtAdd || '';
      const folder = path.split('/').slice(0, -1).join('/');
      if (!folder) { standalone.push(r); return; }
      if (!byFolder.has(folder)) byFolder.set(folder, []);
      byFolder.get(folder).push(r);
    });
    const nextRows = [];
    const removedRowIds = [];
    const createdGroups = [];
    byFolder.forEach((list, folder) => {
      if (list.length < 2) { nextRows.push(list[0]); return; }
      const capped = list.slice(0, LIMITS.groupFiles);
      const overflow = list.slice(LIMITS.groupFiles);
      const orderedIds = sortGroupMembers(capped.map((r) => r.fileId), filesMap, locale);
      const primaryId = orderedIds[0];
      const primaryFile = filesMap.get(primaryId);
      const leaf = folder.split('/').pop() || primaryId;
      const groupRow = {
        fileId: primaryId,
        pathAtAdd: (primaryFile && primaryFile.path) || capped[0].pathAtAdd || '',
        order: Math.min(...capped.map((r) => r.order || 0)),
        groupName: leaf,
        groupFileIds: orderedIds,
        scopeSeq: scopeSeq || 0
      };
      nextRows.push(groupRow);
      createdGroups.push(groupRow);
      capped.forEach((r) => { if (r.fileId !== primaryId) removedRowIds.push(r.fileId); });
      overflow.forEach((r) => nextRows.push(r));
    });
    standalone.forEach((r) => nextRows.push(r));
    nextRows.sort((a, b) => (a.order || 0) - (b.order || 0));
    nextRows.forEach((r, i) => { r.order = i; });
    return { rows: nextRows, removedRowIds, createdGroups };
  }

  /** 手动把选中的多行合并为一个文件组（主合同排第一作为 primaryFileId） */
  function mergeRowsIntoGroup(rows, selectedFileIds, filesMap, groupName, locale, scopeSeq) {
    const sel = new Set((selectedFileIds || []).map(String));
    const targetRows = (rows || []).filter((r) => sel.has(r.fileId));
    if (targetRows.length < 2) return null;
    const allMembers = [];
    targetRows.forEach((r) => rowFileIds(r).forEach((id) => allMembers.push(id)));
    const orderedIds = sortGroupMembers(allMembers, filesMap, locale);
    if (orderedIds.length < 2 || orderedIds.length > LIMITS.groupFiles) return null;
    const primaryId = orderedIds[0];
    const primaryFile = filesMap.get(primaryId);
    const minOrder = Math.min(...targetRows.map((r) => r.order || 0));
    const merged = {
      fileId: primaryId,
      pathAtAdd: (primaryFile && primaryFile.path) || targetRows[0].pathAtAdd || '',
      order: minOrder,
      groupName: (groupName && String(groupName).trim().slice(0, LIMITS.name)) || ((primaryFile && primaryFile.name) || primaryId),
      groupFileIds: orderedIds,
      scopeSeq: scopeSeq || 0
    };
    const removedRowIds = [];
    targetRows.forEach((r) => { if (r.fileId !== primaryId) removedRowIds.push(r.fileId); });
    const nextRows = (rows || []).filter((r) => !sel.has(r.fileId));
    nextRows.push(merged);
    nextRows.sort((a, b) => (a.order || 0) - (b.order || 0));
    nextRows.forEach((r, i) => { r.order = i; });
    return { rows: nextRows, groupRow: merged, removedRowIds };
  }

  /** 把一个文件组拆回多行独立文件；保留 scopeSeq 使原主文件上的旧整组答案标记为待重跑 */
  function ungroupRow(rows, rowFileId, filesMap, scopeSeq) {
    const idx = (rows || []).findIndex((r) => r.fileId === String(rowFileId));
    if (idx < 0) return null;
    const target = rows[idx];
    const members = rowFileIds(target);
    if (members.length <= 1) return null;
    const expanded = members.map((id, k) => {
      const f = filesMap.get(id);
      const row = { fileId: id, pathAtAdd: (f && f.path) || (id === target.fileId ? target.pathAtAdd : ''), order: (target.order || 0) + k * 0.001 };
      if (target.off) row.off = true;
      if (scopeSeq > 0) row.scopeSeq = scopeSeq;
      return row;
    });
    const nextRows = rows.slice(0, idx).concat(expanded, rows.slice(idx + 1));
    nextRows.forEach((r, i) => { r.order = i; });
    return { rows: nextRows, expanded };
  }

  function runnableRow(row, ctx) {
    const fs = fileState(row, ctx);
    return !row.off && fs.cat !== 'bad' && fs.cat !== 'missing';
  }
  /** 「运行 N 格」：问题改过的、新加的、从没跑过的（不含锁定、不含读不了的文件、不含正在跑的） */
  function pendingTargets(ctx, t) {
    const out = [];
    activeRows(ctx).forEach((r) => {
      const fs = fileState(r, ctx);
      if (rowBad(fs)) return;
      ctx.cols.forEach((c) => {
        if (isManualCol(c)) return;
        const ci = cellInfo(r, c, ctx, t, fs);
        if (ci.locked) return;
        // 调用额度用完等原因没读成的格子（not_read + model_error）也要能一键补跑（review-2407 #3）
        if (ci.cat === 'stale' || ci.kind === 'notRun' || (ci.kind === 'notReached' && ci.failed)) out.push([r.fileId, c.id]);
      });
    });
    return out;
  }
  function columnTargets(colId, ctx) {
    const c = (ctx.cols || []).find((x) => x.id === colId);
    if (isManualCol(c)) return [];
    return activeRows(ctx).filter((r) => runnableRow(r, ctx)).map((r) => [r.fileId, colId]);
  }
  function rowTargets(fileId, ctx) {
    return ctx.cols.filter((c) => !isManualCol(c)).map((c) => [fileId, c.id]);
  }

  // ---------------------------------------------------------------- 估算（宿主会在运行时给准数）
  function estimate(nFiles, nCols, rate) {
    const calls = Math.max(nFiles ? 1 : 0, Math.round(nFiles * Math.ceil(Math.max(1, nCols) / 10) * 1.25));
    const minutes = Math.max(1, Math.round((calls * 7) / 4 / 60));
    const cents = rate && rate.centsPerCall > 0 ? calls * rate.centsPerCall : null;
    return { calls, minutes, cents, currency: rate && rate.currency };
  }

  // ---------------------------------------------------------------- 条款位置标签（契约里没有条款标题，从前文里找）
  function clauseLabel(passage) {
    if (!passage) return '';
    if (passage.page) return { page: passage.page };
    const text = String(passage.before || '') + String(passage.match || '').slice(0, 40);
    const zh = text.match(/第[一二三四五六七八九十百零〇两\d]{1,6}条/g);
    if (zh && zh.length) return { clause: zh[zh.length - 1] };
    const en = text.match(/\b(?:Clause|Section|Article)\s+\d+(?:\.\d+)*/gi);
    if (en && en.length) return { clause: en[en.length - 1] };
    // 英文合同常见的编号段落：“5.1 Neither Party…”、“5. ASSIGNMENT”。只认换行之后的（窗口开头不一定是行首），
    // 而且要么是小数编号，要么是“N.”加全大写标题：行首的“30 Business Days”“12 March 2021”不是条款号
    const num = [...text.matchAll(/\n[ \t]*(?:(\d{1,2}(?:\.\d{1,2}){1,3})[.)]?[ \t]+(?=[A-Z])|(\d{1,2})\.[ \t]+(?=[A-Z][A-Z]+\b))/g)];
    if (num.length) { const m = num[num.length - 1]; return { clause: m[1] || m[2] }; }
    return '';
  }

  /**
   * 位置标签的文字：页码写「第 N 页」，纯数字的编号段落（英文合同的 5.1 / 10.1）写成「第 5.1 条」/「Clause 5.1」，
   * 导出时不再是一个像数字的文本（WPS / Excel 会标“以文本形式存储的数字”，film r2 #19）；其余（第九条、Section 9.1）原样
   */
  function whereText(w, t) {
    if (!w) return '';
    if (w.page) return t('panel.src.page', { p: w.page });
    if (w.clause && /^\d+(\.\d+)*$/.test(w.clause)) return t('panel.src.clause', { n: w.clause });
    return w.clause || '';
  }

  /** PDF 文字层的硬换行：两边都是中日文（字或标点）时直接接上，其余一律补一个空格（film r1 #15） */
  const CJK = /[\u3000-\u303f\u3040-\u30ff\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff\uff00-\uffef]/;
  function joinBreaks(text) {
    return String(text || '').replace(/[ \t]*\r?\n[ \t]*/g, (m, off, all) => {
      const a = all.charAt(off - 1); const b = all.charAt(off + m.length);
      return !a || !b || (CJK.test(a) && CJK.test(b)) ? '' : ' ';
    });
  }

  /**
   * 选中格横向露出：整列都要在冻结的文件列之外，而且冻结列边上不留被盖住半截的列（film r1 #9：半截列的
   * 表头字和答案都在被盖住的那一半，看上去是一条没有标题的空白列）。
   * o: { pos 从行首量起的当前滚动距离（RTL 时是 -scrollLeft）, fileW 冻结列宽, view 可视宽,
   *      starts/ends 每个问题列从行首量起的起止（含文件列）, index 选中列, max 表本身允许的最大滚动距离 }
   * 返回 { pos, over }：over > 0 表示要在表尾补这么多空白才滚得到（最后几列）。
   * 往行首方向：列首贴着冻结列；往行尾方向：在露出整列的前提下，冻结列边上落在某一列的列首，尽量多露前面的列。
   */
  function scrollForColumn(o) {
    const k = o.index; const s = o.starts[k]; const e = o.ends[k];
    // 已经整列可见：不动；表尾补过空白（最后几列）时空白要留着，否则浏览器把滚动位置拉回去
    if (s >= o.pos + o.fileW - 0.5 && e <= o.pos + o.view + 0.5) return { pos: o.pos, over: Math.max(0, o.pos - Math.max(0, o.max)) };
    let next = s - o.fileW;
    if (s >= o.pos + o.fileW - 0.5) {
      for (let j = 0; j <= k; j++) { if (o.starts[j] - o.fileW >= e - o.view - 0.5) { next = o.starts[j] - o.fileW; break; } }
    }
    next = Math.max(0, next);
    return { pos: next, over: Math.max(0, next - Math.max(0, o.max)) };
  }

  // ---------------------------------------------------------------- 花费
  /** 一次运行实际花了多少（分）：结算了用结算数；没结算按已发出的调用占估算的比例折算（什么都没做的运行是 0） */
  function runCents(run) {
    if (!run || !run.cost) return null;
    const c = run.cost;
    if (c.settled && c.settledCents != null) return +c.settledCents;
    if (c.estimateCents == null) return null;
    const est = run.estimate || {}; const calls = run.counts && run.counts.calls;
    if (calls != null && est.calls > 0) return c.estimateCents * Math.min(1, calls / est.calls);
    return +c.estimateCents;
  }
  /** 这次运行发出过 AI 调用（没给调用数的老宿主看计划数），但结算和预估都没有：花费未知，不能当 0（dev-board#2837） */
  function costUnknown(run) {
    if (!run || runCents(run) != null) return false;
    const calls = run.counts && run.counts.calls;
    return (calls != null ? calls : (run.estimate && run.estimate.calls)) > 0;
  }
  /**
   * 这张表一共花了多少。宿主给了 run.tableCost（contract-changes 26）就用它，whole 为真（宿主数的是这张表的全部运行）；
   * 老宿主没有时用表里记下的每次运行（run:<id> 条目）加上眼前这次（同一 id 以眼前为准）。
   * 只加同一币种；返回 { cents, currency, runs, settled, skipped, whole }，skipped 是币种不同没加进去的次数；没有可算的返回 null（film r1 #11）。
   * 有花费未知的运行时 cents 为 null（unknown 是它们的次数）：少算了的合计不能写成全表花费（dev-board#2837）
   */
  function tableCost(ledger, run) {
    const hc = run && run.tableCost;
    if (hc && hc.currency && (hc.cents != null || +hc.unknownRuns > 0)) {
      // 宿主只加同币种、别的币种静默跳过：账上有别的币种的运行就不叫全表合计（review-2408-b #5）
      let other = 0;
      (ledger || new Map()).forEach((v) => { if (v && v.currency && v.currency !== hc.currency) other++; });
      // 宿主自己数出的别的币种的运行（contract-changes 30）同样不叫全表合计
      const ex = +hc.excludedRuns || 0;
      const unknown = +hc.unknownRuns || 0;
      return hc.runs > 0 ? { cents: unknown ? null : +hc.cents, unknown, currency: hc.currency, runs: +hc.runs, settled: !!hc.settled, skipped: other + ex, own: +hc.ownRuns || 0, whole: !other && !ex } : null;
    }
    const all = new Map();
    (ledger || new Map()).forEach((v, id) => { if (v && (v.cents != null || v.unknown)) all.set(String(id), v); });
    const cur = run && run.cost ? runCents(run) : null;
    const currency = (run && run.cost && run.cost.currency) || (run && run.estimate && run.estimate.currency) || ([...all.values()][0] || {}).currency;
    if (run && cur != null) all.set(safeId(run.id, 'run'), { cents: cur, currency, settled: !!run.cost.settled });
    else if (costUnknown(run)) all.set(safeId(run.id, 'run'), { cents: null, unknown: true, currency, settled: false });
    let cents = 0; let unknown = 0; let n = 0; let settled = true; let skipped = 0;
    all.forEach((v) => { if (v.currency && currency && v.currency !== currency) { skipped++; return; } if (v.cents == null) unknown++; else cents += +v.cents || 0; n++; if (!v.settled) settled = false; });
    return n ? { cents: unknown ? null : cents, unknown, currency, runs: n, settled, skipped } : null;
  }

  /**
   * 原文上下文只留引文所在的段落附近：前文从最后一个换行（或较远的句末）之后开始，后文到下一个换行或第二个句末为止。
   * 返回 { before, after, cutBefore, cutAfter }，cut* 表示有被截掉的部分（显示省略号）。
   */
  function trimContext(before, after, max) {
    const lim = max || 160;
    let b = String(before || ''); let a = String(after || '');
    const origB = b.length; const origA = a.length;
    const nl = b.lastIndexOf('\n');
    if (nl >= 0) b = b.slice(nl + 1);
    if (b.length > lim) {
      const tail = b.slice(-lim);
      const m = tail.search(/[。！？；.!?;]\s*/);
      b = m >= 0 && m < tail.length - 1 ? tail.slice(m + 1).replace(/^\s+/, '') : tail;
    }
    const nl2 = a.indexOf('\n');
    if (nl2 >= 0) a = a.slice(0, nl2);
    if (a.length > lim) {
      const head = a.slice(0, lim);
      const ends = [...head.matchAll(/[。！？；.!?;]/g)].map((x) => x.index);
      a = ends.length ? head.slice(0, ends[Math.min(1, ends.length - 1)] + 1) : head;
    }
    return { before: b, after: a, cutBefore: b.length < origB && nl < 0, cutAfter: a.length < origA && nl2 < 0 };
  }

  /** 硬换行后开始新条款的行（与 clauseLabel 认的编号一致）；只有标题、没有正文的行（第七条 违约责任 / 10. ASSIGNMENT） */
  const CLAUSE_START = /^[ \t\u3000]*(?:第[一二三四五六七八九十百零〇两\d]{1,6}[条章节]|(?:Clause|Section|Article|CLAUSE|SECTION|ARTICLE)[ \t]+\d|\d{1,2}(?:\.\d{1,2}){1,3}[.)]?[ \t]+(?=[A-Z])|\d{1,2}\.[ \t]+(?=[A-Z][A-Z]+\b))/;
  const HEADING_LINE = /^[ \t\u3000]*(?:第[一二三四五六七八九十百零〇两\d]{1,6}[条章节][ \t\u3000]*[^\s，。；：,.;:]{0,15}|(?:(?:Clause|Section|Article|CLAUSE|SECTION|ARTICLE)[ \t]+)?\d{1,2}(?:\.\d{1,2}){0,3}[.):]?[ \t]+[A-Z][A-Z \t&,'-]*|[A-Z][A-Z \t&'-]{2,})[ \t\u3000]*$/;
  /**
   * PDF 的前后文只接上引文所在的句子：前文往回接到上一个句末、空行或标题行为止（标题不接进正文），
   * 后文只在引文没到句末时跨行，接到第一个句末为止、不跨进下一条（review-2414 #3）。返回 { before, after, cut }。
   */
  function softLines(before, match, after) {
    const END = /[。！？；.!?;]/;
    const bl = before.split(/\r?\n/);
    let i = bl.length - 1;
    while (i > 0) {
      const prev = bl[i - 1].trim();
      if (!prev || END.test(prev.slice(-1)) || HEADING_LINE.test(prev) || CLAUSE_START.test(bl[i])) break;
      i--;
    }
    const al = after.split(/\r?\n/);
    let j = 0;
    if (!END.test(match.replace(/[\s"'”’）)]+$/, '').slice(-1))) {
      while (j + 1 < al.length && !END.test(al.slice(0, j + 1).join('')) && al[j + 1].trim() && !CLAUSE_START.test(al[j + 1])) j++;
    }
    let a = al.slice(0, j + 1).join('\n');
    const k = a.search(END);
    let cut = false;
    if (k >= 0) { cut = /\S/.test(a.slice(k + 1).split(/\r?\n/)[0]); a = a.slice(0, k + 1); }
    return { before: bl.slice(i).join('\n'), after: a, cut };
  }

  /**
   * 右侧栏的原文段落：PDF 文字层每行都有硬换行，只接上引文所在句子的那几行再按句子截（按换行截会在引文后面只剩半句，film r2 #16；
   * 全部接上会把标题接进正文、前后文漏到别的条款，review-2414 #3）；引文本身没到句末时，后文至少接到句末。
   * 返回 { before, match, after, cutBefore, cutAfter }。
   */
  function passageParts(data, soft) {
    const d = data || {};
    let before = String(d.before || ''); let match = String(d.match || ''); let after = String(d.after || '');
    let softCut = false;
    if (soft) {
      const sl = softLines(before, match, after);
      before = sl.before; after = sl.after; softCut = sl.cut;
      const edge = (x, left, right) => {
        let s = joinBreaks(x);
        if (/^[ \t]*\r?\n/.test(x)) { s = s.replace(/^\s+/, ''); if (left && s && !(CJK.test(left) && CJK.test(s.charAt(0)))) s = ' ' + s; }
        if (/\r?\n[ \t]*$/.test(x)) { s = s.replace(/\s+$/, ''); if (right && s && !(CJK.test(s.charAt(s.length - 1)) && CJK.test(right))) s += ' '; }
        return s;
      };
      const b = edge(before, '', match.charAt(0) || after.charAt(0));
      const m = edge(match, before.replace(/\s+$/, '').slice(-1), after.replace(/^\s+/, '').charAt(0));
      const a = edge(after, match.replace(/\s+$/, '').slice(-1), '');
      before = b; match = m; after = a;
    }
    const c = trimContext(before, after);
    if (softCut) c.cutAfter = true;
    const END = /[。！？；.!?;]/;
    if (!END.test(match.replace(/[\s"'”’）)]+$/, '').slice(-1)) && !END.test(c.after)) {
      // 引文停在句子中间：后文接到第一个句末（最多 300 字）
      const rest = soft ? after : after.split('\n')[0];
      const k = rest.slice(0, 300).search(END);
      if (k >= 0) { c.after = rest.slice(0, k + 1); c.cutAfter = k + 1 < rest.length; }
    }
    return { before: c.before, match, after: c.after, cutBefore: c.cutBefore, cutAfter: c.cutAfter };
  }

  // ---------------------------------------------------------------- 旧版（0.1.2，插件 KV）迁移
  const OLD_TYPES = { text: 'text', yesno: 'yesno', date: 'date', number: 'amount' };
  /**
   * 旧快照 → 新表条目。旧 AI 草稿无处安放（宿主才写 AI 层），只迁律师确认 / 修改过的格子；
   * 行按路径对上当前项目文件（找不到的丢掉并计数）。
   */
  function migrateLegacy(saved, files, opts) {
    if (!saved || saved.version !== 1 || !Array.isArray(saved.columns)) return null;
    const o = opts || {};
    const yesWords = ['是', 'yes'].concat(o.yes || []);
    const noWords = ['否', 'no'].concat(o.no || []);
    const byPath = new Map(files.map((f) => [f.path, f]));
    const set = {};
    const cols = saved.columns.slice(0, LIMITS.columns).map((c, i) => ({
      id: safeId(c.id, 'c' + (i + 1)), title: String(c.title || '').slice(0, LIMITS.title) || (o.colName ? o.colName(i + 1) : 'Q' + (i + 1)),
      prompt: String(c.prompt || c.title || '').slice(0, LIMITS.prompt), type: OLD_TYPES[c.type] || 'text', order: i
    }));
    cols.forEach((c) => { set['col:' + c.id] = { title: c.title, prompt: c.prompt, type: c.type, order: c.order }; });
    let lost = 0; let order = 0; let kept = 0;
    (saved.rows || []).forEach((r) => {
      const f = byPath.get(r.path);
      if (!f) { lost++; return; }
      set['row:' + f.id] = { fileId: f.id, pathAtAdd: f.path, order: order++ };
      const cells = (saved.cells || {})[r.path] || {};
      cols.forEach((c, i) => {
        const old = cells[saved.columns[i].id];
        if (!old || (old.status !== 'confirmed' && old.status !== 'edited') || !old.answer) return;
        const rv = { state: old.status, at: new Date().toISOString(), aiSeq: 0 };
        if (c.type === 'yesno') {
          // 认不出是 / 否的答案不锁定（不能把“Peut-être”锁成“未约定”），留给重新运行后由律师核对（review-2407 #5）
          rv.short = startsWithWord(old.answer, noWords) ? 'no' : (startsWithWord(old.answer, yesWords) ? 'yes' : null);
          if (!rv.short) return;
        } else rv.value = String(old.answer).slice(0, 2000);
        if (c.type === 'yesno') rv.note = String(old.answer).slice(0, 2000);
        set['rv:' + f.id + ':' + c.id] = rv;
        kept++;
      });
    });
    set.meta = { schema: 1, template: 'legacy', createdAt: new Date().toISOString() };
    return { set, lost, kept, rows: order, cols: cols.length };
  }
  /** 答案以某个词开头；用空格分词的语种要求词后不紧跟字母或数字（“No” 不吃掉 “Non”），中日泰文不分词（“是的”算是） */
  function startsWithWord(text, words) {
    const s = String(text || '').trim().toLowerCase();
    return words.some((w) => {
      const x = String(w || '').trim().toLowerCase();
      if (!x || !s.startsWith(x)) return false;
      if (/[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Thai}]$/u.test(x)) return true;
      const next = s.charAt(x.length);
      return !next || !/[\p{L}\p{N}]/u.test(next);
    });
  }
  function safeId(id, fallback) {
    const s = String(id || '').replace(/[^A-Za-z0-9._-]/g, '').slice(0, 60);
    return s || fallback;
  }
  function newColumnId(cols) {
    let n = cols.length + 1;
    const used = new Set(cols.map((c) => c.id));
    while (used.has('q' + n)) n++;
    return 'q' + n;
  }

  // ---------------------------------------------------------------- 文档条目 ⇄ 表
  function tableFromEntries(doc, entries) {
    const T = { id: doc.id, name: doc.name, version: doc.version, meta: {}, cols: [], rows: [], rv: new Map(), view: {}, versions: new Map(), runs: new Map() };
    entries.forEach((e) => {
      T.versions.set(e.key, e.version);
      const v = e.value;
      if (!v || typeof v !== 'object') return;
      if (e.key === 'meta') T.meta = v;
      else if (e.key === 'view') T.view = v;
      else if (e.key.startsWith('col:')) T.cols.push(Object.assign({}, v, { id: e.key.slice(4) }));
      else if (e.key.startsWith('row:')) T.rows.push(Object.assign({}, v, { fileId: e.key.slice(4) }));
      else if (e.key.startsWith('rv:')) T.rv.set(e.key.slice(3), v);
      else if (e.key.startsWith('run:')) T.runs.set(e.key.slice(4), v);
    });
    T.cols.sort((a, b) => (a.order || 0) - (b.order || 0));
    T.rows.sort((a, b) => (a.order || 0) - (b.order || 0));
    return T;
  }
  function colEntry(col) {
    const v = { title: col.title, prompt: col.prompt || '', type: col.type, order: col.order };
    const ch = cleanChoices(col.choices);
    if (ch.length) v.choices = ch;
    if (col.guidance) v.guidance = col.guidance;
    if (Array.isArray(col.dependsOnColumnIds) && col.dependsOnColumnIds.length) {
      v.dependsOnColumnIds = col.dependsOnColumnIds.slice(0, LIMITS.dependsOn);
    }
    if (col.playbookFileId != null && String(col.playbookFileId).trim()) {
      v.playbookFileId = String(col.playbookFileId).trim();
      if (col.playbookFileName) v.playbookFileName = String(col.playbookFileName).slice(0, 200);
    }
    const lang = normOutputLang(col.outputLanguage);
    if (lang) v.outputLanguage = lang;
    if (col.type === 'date' && DATE_FORMATS.indexOf(col.dateFormat) >= 0) v.dateFormat = col.dateFormat;
    if (col.type === 'amount' && AMOUNT_FORMATS.indexOf(col.amountFormat) >= 0) v.amountFormat = col.amountFormat;
    return v;
  }
  /** 安全地将模板列合入已有列集合：保留全部既有列、自动重映射冲突 ID 与内部依赖关系，不超过列数上限 */
  function mergeTemplateColumns(existingCols, tplCols) {
    const base = (existingCols || []).map((c) => Object.assign({}, c));
    const usedIds = new Set(base.map((c) => c.id));
    const idMap = new Map();
    const added = [];
    let overLimit = false;
    (tplCols || []).forEach((src) => {
      if (base.length + added.length >= LIMITS.columns) { overLimit = true; return; }
      const origId = safeId(src && src.id, '');
      let nextId = origId && !usedIds.has(origId) ? origId : newColumnId(base.concat(added));
      usedIds.add(nextId);
      if (origId) idMap.set(origId, nextId);
      const type = TYPES.indexOf(src && src.type) >= 0 ? src.type : 'text';
      const col = {
        id: nextId,
        title: String((src && src.title) || nextId).trim().slice(0, LIMITS.title),
        prompt: String((src && src.prompt) || '').trim().slice(0, LIMITS.prompt),
        type,
        order: base.length + added.length
      };
      const ch = cleanChoices(src && src.choices);
      if (ch.length) col.choices = ch;
      if (type === 'choice' && !ch.length) col.type = 'text';
      if (src && src.guidance) col.guidance = String(src.guidance).trim().slice(0, LIMITS.guidance);
      const lang = normOutputLang(src && src.outputLanguage);
      if (lang) col.outputLanguage = lang;
      if (col.type === 'date' && DATE_FORMATS.indexOf(src && src.dateFormat) >= 0) col.dateFormat = src.dateFormat;
      if (col.type === 'amount' && AMOUNT_FORMATS.indexOf(src && src.amountFormat) >= 0) col.amountFormat = src.amountFormat;
      if (src && src.playbookFileId) {
        col.playbookFileId = String(src.playbookFileId).trim();
        if (src.playbookFileName) col.playbookFileName = String(src.playbookFileName).slice(0, 200);
      }
      if (Array.isArray(src && src.dependsOnColumnIds) && src.dependsOnColumnIds.length) {
        col._rawDeps = src.dependsOnColumnIds.slice(0, LIMITS.dependsOn);
      }
      added.push(col);
    });
    const combined = base.concat(added);
    const validIds = new Set(combined.map((c) => c.id));
    added.forEach((col) => {
      if (col._rawDeps) {
        const mapped = [];
        col._rawDeps.forEach((d) => {
          const target = idMap.get(d) || d;
          if (target && target !== col.id && validIds.has(target) && mapped.indexOf(target) < 0 && !wouldCreateCycle(combined, col.id, target)) {
            mapped.push(target);
          }
        });
        if (mapped.length) col.dependsOnColumnIds = mapped.slice(0, LIMITS.dependsOn);
        delete col._rawDeps;
      }
    });
    return { cols: combined, added, overLimit };
  }
  function rowEntry(row) {
    const v = { fileId: row.fileId, pathAtAdd: row.pathAtAdd || '', order: row.order || 0 };
    if (row.off) v.off = true;
    if (row.scopeSeq > 0) v.scopeSeq = row.scopeSeq;
    if (Array.isArray(row.groupFileIds) && row.groupFileIds.length > 1) {
      v.groupFileIds = row.groupFileIds.map(String);
      if (row.groupName) v.groupName = String(row.groupName).slice(0, LIMITS.name);
    }
    return v;
  }

  // ---------------------------------------------------------------- 导出
  /**
   * 审阅表 + 出处两张表。审阅表每个问题三列：答案、理由、核对状态；读不了的文件只在“读取情况”列写一次原因（film r1 #15）。
   * 出处表一行一处引文；位置用与右侧栏同一个规则（PDF 页码，Word 前文里最近的条款号）。
   * opts.passageOf(fileId, quote) → extract.passage 的结果或 null。
   */
  function exportRows(ctx, rows, t, opts) {
    const o = opts || {};
    const anyFlag = rows.some((r) => !!rowFlag(r, ctx));
    const hasAssignees = !!(ctx.assignments && rows.some((r) => ctx.assignments.get(String(r.fileId))));
    const head = [t('panel.export.file'), t('panel.export.folder'), t('panel.export.fileStatus')];
    if (anyFlag) head.push(t('panel.flag.col'));
    if (hasAssignees) head.push(t('panel.export.assignee'));
    ctx.cols.forEach((c) => { head.push(c.title, c.title + ' · ' + t('panel.export.reason'), c.title + ' · ' + t('panel.export.status')); });
    const main = [head];
    const mainFills = [head.map(() => null)];
    const src = [[t('panel.export.file'), t('panel.export.question'), t('panel.export.answer'), t('panel.export.status'), t('panel.export.where'), t('panel.export.quote')]];
    const statusName = (ci) => {
      if (ci.kind === 'rowmsg' || ci.kind === 'notReached' || ci.kind === 'depSkipped') return t('panel.cc.nores');
      if (ci.kind !== 'answer') return t('panel.cc.pending');
      if (ci.d && ci.d.mismatch && ci.cat === 'check') return t('panel.tag.mismatch');
      return t('panel.cc.' + ci.cat);
    };
    rows.forEach((r) => {
      const lab = fileLabel(r, ctx);
      const fs = fileState(r, ctx);
      const pdf = lab.ext === 'pdf';
      const rf = rowFlag(r, ctx);
      const line = [lab.name, lab.folder, fileStatusText(fs, t)];
      const fillLine = [null, null, null];
      if (anyFlag) {
        line.push(rf ? t('panel.flag.' + rf) : '');
        fillLine.push(rf || null);
      }
      if (hasAssignees) {
        const a = ctx.assignments.get(String(r.fileId));
        line.push(a ? (a.assigneeName || '') : '');
        fillLine.push(null);
      }
      const where = (q) => {
        const targetFid = (q.locator && q.locator.fileId) || q.fileId || r.fileId;
        const p = o.passageOf ? o.passageOf(targetFid, q) : null;
        const w = p ? clauseLabel(p) : '';
        const loc = q.locator || {};
        const baseWhere = loc.cellAddress ? [loc.cellAddress, loc.formula].filter(Boolean).join(' · ') : (w ? whereText(w, t) : (loc.page ? t('panel.src.page', { p: loc.page }) : ''));
        const memberName = q.fileName || (loc && loc.fileName) || '';
        if (memberName && isGroupRow(r)) return baseWhere ? memberName + ' · ' + baseWhere : memberName;
        return baseWhere;
      };
      const quoteText = (q) => { const x = q.text || (q.locator && q.locator.quote) || ''; return pdf || (q.locator && q.locator.type === 'pdf') ? joinBreaks(x) : x; };
      ctx.cols.forEach((c) => {
        const ci = cellInfo(r, c, ctx, t, fs);
        let text = ''; let why = '';
        if (ci.kind === 'rowmsg') { line.push('', '', statusName(ci)); fillLine.push(null, null, null); return; }
        if (ci.kind === 'depSkipped') { text = t('panel.v.depSkipped'); why = ci.detail || ''; }
        else if (ci.kind === 'notReached') text = ci.failed ? t('panel.v.notRead') : t('panel.v.notReached');
        else if (ci.kind === 'answer') {
          text = ci.d.mismatch && !ci.d.edited ? ci.d.why : ci.d.text;
          why = ci.d.mismatch && !ci.d.edited ? '' : (ci.d.why || '');
          if (ci.cat === 'check' && ci.d.check) why = why ? why + '\n' + ci.d.check : ci.d.check;
          if (ci.flagReason) why = why ? why + '\n' + ci.flagReason : ci.flagReason;
        }
        line.push(text, why, statusName(ci));
        fillLine.push(ci.flag || null, ci.flag || null, ci.flag || null);
        if (ci.kind === 'answer' && ci.cell && ci.cell.quotes) {
          ci.cell.quotes.forEach((q) => src.push([lab.path, c.title, ci.d.text, statusName(ci), where(q), quoteText(q)]));
          oldQuotes(ci.cell).forEach((q) => { const w = where(q); src.push([lab.path, c.title, ci.d.text, statusName(ci), t('panel.src.old') + (w ? ' · ' + w : ''), quoteText(q)]); });
        }
      });
      main.push(line);
      mainFills.push(fillLine);
    });
    // 列宽（字符数）：文件列不占半屏，答案列读得下（film r2 #19）
    const ANSWER_W = { yesno: 14, date: 20, amount: 24, text: 36, quote: 44, choice: 22, manual: 24 };
    const mainWidths = [32, 18, 16];
    if (anyFlag) mainWidths.push(12);
    if (hasAssignees) mainWidths.push(16);
    ctx.cols.forEach((c) => { mainWidths.push(ANSWER_W[c.type] || 36, 40, 12); });
    const out = { main, mainFills, src, mainWidths, srcWidths: [32, 16, 36, 12, 14, 64] };
    if (o.includeComments && Array.isArray(o.comments) && o.comments.length) {
      const rowMap = new Map(rows.map((r) => [String(r.fileId), fileLabel(r, ctx).path]));
      const colMap = new Map(ctx.cols.map((c) => [c.id, c.title]));
      const cm = [[t('panel.export.file'), t('panel.export.question'), t('panel.export.commentAuthor'), t('panel.export.commentBody'), t('panel.export.commentStatus'), t('panel.export.commentTime')]];
      o.comments.forEach((c) => {
        const fp = rowMap.get(String(c.fileId));
        if (!fp) return;
        cm.push([
          fp,
          colMap.get(c.columnId) || c.columnId,
          c.authorName || '',
          c.body || '',
          c.resolved ? t('panel.comments.resolved') : t('panel.comments.open'),
          c.createdAt || ''
        ]);
      });
      if (cm.length > 1) {
        out.comments = cm;
        out.commentsWidths = [30, 18, 16, 56, 12, 22];
      }
    }
    return out;
  }
  /** 一份文件的读取情况，一句话：读完 / 只读到 p% / 读不了的原因 / 还没读 */
  function fileStatusText(fs, t) {
    if (rowBad(fs)) return fileReason(fs, t);
    if (fs.cat === 'partial') return t('panel.file.partial', { p: fs.pct });
    if (fs.cat === 'queued') return fs.live ? t('panel.fc.queued') : t('panel.fc.toread');
    return t('panel.fc.read');
  }

  function fileReason(fs, t) {
    if (fs.cat === 'missing') return t('panel.file.missing');
    if (fs.cat === 'failed') return t('panel.file.failed');
    return t('panel.file.' + (fs.cls || 'corrupt'));
  }

  return {
    KIND, LIMITS, TYPES, DATE_FORMATS, AMOUNT_FORMATS, OUTPUT_LANGUAGES, FLAGS, READABLE, UNREADABLE, RETRYABLE, FILE_CATS, CELL_CATS, NORES,
    isManualCol, normOutputLang, normTableInstructions, cleanChoices, formatDateValue, parseAmountParts, formatAmountValue, mergeTemplateColumns,
    extOf, isReadable, cellKey, cellFlag, rowFlag, isActiveRun, sha256Hex, columnSpec, promptHash, wouldCreateCycle, rowFileIds, isGroupRow,
    fileState, rowBad, ocrOff, hasScan, isLocked, isExplicitLocked, riskOf, answerHash, cellInfo, display, needsCheck, yesnoShort, isMismatch, checkNote, oldQuotes,
    counts, matchesAssignee, filterVal, sortKey, fileLabel, visibleRows, activeRows,
    runPlan, dryRunTargets, detectNewFiles, sortGroupMembers, autoGroupBySubfolder, mergeRowsIntoGroup, ungroupRow,
    pendingTargets, columnTargets, rowTargets, runnableRow, estimate, clauseLabel, whereText, passageParts, trimContext, joinBreaks, scrollForColumn, runCents, costUnknown, tableCost, fileStatusText,
    migrateLegacy, newColumnId, safeId, tableFromEntries, colEntry, rowEntry, exportRows, fileReason, parseChars, pctOf
  };
});
