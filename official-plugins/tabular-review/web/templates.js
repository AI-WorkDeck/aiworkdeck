// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 模板：每列的标题、问题、补充说明都在 l10n（panel.tpl.<模板>.<列>.title|prompt|guidance）。
// 问法来自 phase2/template-prompts.md（真模型在夹具上达标的版本），租赁合同为本插件补写。
(function (root, factory) {
  const api = factory();
  if (typeof module === 'object' && module.exports) module.exports = api;
  else root.AWD_TR_TEMPLATES = api;
})(typeof self !== 'undefined' ? self : this, function () {
  'use strict';

  // g: 有补充说明（guidance）
  const TEMPLATES = [
    { id: 'ma', cols: [
      { id: 'change_of_control', type: 'text', g: 1 },
      { id: 'assignment', type: 'text', g: 1 },
      { id: 'exclusivity', type: 'text', g: 1 },
      { id: 'term', type: 'text', g: 1 },
      { id: 'governing_law', type: 'text', g: 1 },
      { id: 'dispute_forum', type: 'text', g: 1 }
    ] },
    { id: 'loan', cols: [
      { id: 'signing_date', type: 'date' },
      { id: 'maturity_date', type: 'date', g: 1 },
      { id: 'principal', type: 'amount', g: 1 },
      { id: 'interest_rate', type: 'text' },
      { id: 'lender_consent', type: 'text', g: 1 },
      { id: 'security', type: 'text' },
      { id: 'cross_default', type: 'amount' },
      { id: 'prepayment', type: 'text' }
    ] },
    { id: 'sha', cols: [
      { id: 'rofr', type: 'text', g: 1 },
      { id: 'anti_dilution', type: 'text', g: 1 },
      { id: 'redemption', type: 'text', g: 1 },
      { id: 'drag_along', type: 'text' },
      { id: 'tag_along', type: 'text' }
    ] },
    { id: 'nda', cols: [
      { id: 'mutuality', type: 'text' },
      { id: 'confidentiality_term', type: 'text' },
      { id: 'governing_law', type: 'text' },
      { id: 'dispute_forum', type: 'text' },
      { id: 'non_solicit', type: 'text', g: 1 },
      { id: 'residuals', type: 'text' },
      { id: 'return_destruction', type: 'text' }
    ] },
    { id: 'lease', cols: [
      { id: 'parties', type: 'text' },
      { id: 'premises', type: 'text' },
      { id: 'lease_term', type: 'text', g: 1 },
      { id: 'rent', type: 'text', g: 1 },
      { id: 'deposit', type: 'amount' },
      { id: 'renewal', type: 'text' },
      { id: 'sublease', type: 'text' },
      { id: 'early_termination', type: 'text' }
    ] },
    { id: 'blank', cols: [] }
  ];

  /** 按当前语言展开成列对象（title/prompt/guidance 是实际发给宿主的文字） */
  function columnsOf(id, t) {
    const tpl = TEMPLATES.find((x) => x.id === id);
    if (!tpl) return [];
    return tpl.cols.map((c, i) => {
      const base = 'panel.tpl.' + id + '.' + c.id + '.';
      const col = { id: c.id, title: t(base + 'title'), prompt: t(base + 'prompt'), type: c.type, order: i };
      if (c.g) col.guidance = t(base + 'guidance');
      return col;
    });
  }

  return { TEMPLATES, columnsOf };
});
