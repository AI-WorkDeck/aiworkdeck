// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 宿主桥的薄封装：docs.* / extract.* / ai.* / tabular.* 一律 awd.call 直调（本版 SDK 没有糖衣），分页在这里收拢。
(function (root, factory) {
  const api = factory();
  if (typeof module === 'object' && module.exports) module.exports = api;
  else root.AWD_TR_BRIDGE = api;
})(typeof self !== 'undefined' ? self : this, function () {
  'use strict';

  function create(awd, kind) {
    const call = (method, params, opts) => (opts ? awd.call(method, params || {}, opts) : awd.call(method, params || {}));

    async function listTables() {
      const res = await call('docs.list', { kind });
      return (res && res.docs) || [];
    }
    /** 一张表的全部条目，按页取完（每页 ≤ 2000 条） */
    async function loadEntries(id) {
      let after;
      let doc = null;
      const entries = [];
      for (let guard = 0; guard < 250; guard++) {
        const res = await call('docs.get', after ? { id, limit: 2000, after } : { id, limit: 2000 });
        doc = res.doc || doc;
        (res.entries || []).forEach((e) => entries.push(e));
        if (!res.next) break;
        after = res.next;
      }
      return { doc, entries };
    }
    /** 每次 patch ≤ 500 条：大写入拆批；冲突由调用方处理 */
    async function patch(id, set, remove, ifVersions) {
      const keys = Object.keys(set || {});
      const rm = remove || [];
      if (keys.length + rm.length <= 500) return call('docs.patch', clean({ id, set, remove: rm.length ? rm : undefined, ifVersions }));
      let last = null;
      for (let i = 0; i < keys.length; i += 500) {
        const part = {};
        keys.slice(i, i + 500).forEach((k) => { part[k] = set[k]; });
        last = await call('docs.patch', { id, set: part });
      }
      for (let i = 0; i < rm.length; i += 500) last = await call('docs.patch', { id, remove: rm.slice(i, i + 500) });
      return last;
    }
    /** 增量或全量取单元格：沿 next 翻页，游标取最后一页的 maxSeq（contract-changes 15） */
    async function results(tableId, sinceSeq) {
      const cells = [];
      let cursor = sinceSeq || 0;
      let maxSeq = cursor;
      for (let guard = 0; guard < 250; guard++) {
        const res = await call('extract.results', cursor ? { tableId, sinceSeq: cursor, limit: 1000 } : { tableId, limit: 1000 });
        (res.cells || []).forEach((c) => cells.push(c));
        if (typeof res.maxSeq === 'number') maxSeq = Math.max(maxSeq, res.maxSeq);
        if (res.next == null) break;
        cursor = res.next;
      }
      return { cells, maxSeq };
    }

    return {
      call, listTables, loadEntries, patch, results,
      create: (name) => call('docs.create', { name, kind }).then((r) => r.doc),
      rename: (id, name) => call('docs.rename', { id, name }),
      remove: (id) => call('docs.delete', { id }),
      start: (params) => call('extract.start', params),
      status: (params) => call('extract.status', params),
      confirm: (runId) => call('extract.confirm', { runId }),
      cancel: (runId) => call('extract.cancel', { runId }),
      resume: (runId) => call('extract.resume', { runId }),
      passage: (params) => call('extract.passage', params),
      parseDrl: (params) => call('extract.parseDrl', params, { timeoutMs: 160000 }),
      suggestColumns: (params) => call('extract.suggestColumns', params, { timeoutMs: 120000 }),
      improvePrompt: (params) => call('extract.improvePrompt', params, { timeoutMs: 90000 }),
      ask: (params) => call('tabular.ask', params, { timeoutMs: 180000 }),
      batchPreview: (params) => call('tabular.batchPreview', params, { timeoutMs: 180000 }),
      batchApply: (params) => call('tabular.batchApply', params),
      batchUndo: (params) => call('tabular.batchUndo', params),
      ddReport: (params) => call('tabular.ddReport', params, { timeoutMs: 180000 }),
      aiStatus: () => call('ai.status', {}),
      signIn: () => call('ai.signIn', {}),
      // Track C: collaboration & external scoped read-only share
      members: () => call('tabular.members', {}),
      listAssignments: (tableId) => call('tabular.assignments.list', { tableId }),
      assignRows: (tableId, fileIds, assigneeUserId) => call('tabular.assignments.set', { tableId, fileIds, assigneeUserId }),
      commentCounts: (tableId) => call('tabular.comments.counts', { tableId }),
      listComments: (tableId, fileId, columnId) => call('tabular.comments.list', clean({ tableId, fileId, columnId })),
      addComment: (tableId, fileId, columnId, body, parentId) => call('tabular.comments.add', clean({ tableId, fileId, columnId, body, parentId })),
      resolveComment: (tableId, commentId, resolved) => call('tabular.comments.resolve', { tableId, commentId, resolved }),
      listAudit: (tableId, fileId, columnId, limit, after) => call('tabular.audit.list', clean({ tableId, fileId, columnId, limit, after })),
      notifications: (page) => call('tabular.notifications.list', clean({ page })),
      readNotification: (id) => call('tabular.notifications.read', { id }),
      recordAudit: (tableId, payload) => call('tabular.audit.record', Object.assign({ tableId }, payload)),
      listShares: (tableId) => call('tabular.shares.list', { tableId }),
      createShare: (tableId, payload) => call('tabular.shares.create', Object.assign({ tableId }, payload)),
      revokeShare: (tableId, shareId) => call('tabular.shares.revoke', { tableId, shareId }),
      // Item 410: reusable project/team templates
      listTemplates: () => call('tabular.templates.list', {}),
      saveTemplate: (payload) => call('tabular.templates.save', payload),
      deleteTemplate: (templateId) => call('tabular.templates.delete', { templateId })
    };
  }

  function clean(o) {
    Object.keys(o).forEach((k) => { if (o[k] === undefined) delete o[k]; });
    return o;
  }

  return { create };
});
