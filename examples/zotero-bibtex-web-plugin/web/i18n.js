// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Panel string lookup. The tables come from l10n/<locale>.json via the generated web/l10n.js
// (the sandbox CSP blocks fetch, so the panel cannot read l10n/ at run time).
(function (root) {
  'use strict';

  /** Host language -> available table: exact, then same language (zh-TW -> zh-CN), then en-US. */
  function pickLocale(language, tables) {
    var lang = String(language || '');
    if (tables[lang]) return lang;
    var base = lang.split('-')[0].toLowerCase();
    var keys = Object.keys(tables);
    for (var i = 0; i < keys.length; i++) {
      if (keys[i].split('-')[0].toLowerCase() === base) return keys[i];
    }
    return tables['en-US'] ? 'en-US' : keys[0];
  }

  /** Missing keys fall back to en-US, then to the key itself so a gap is visible. */
  function translate(tables, locale, key, vars) {
    var s = (tables[locale] && tables[locale][key]) || (tables['en-US'] && tables['en-US'][key]) || key;
    return s.replace(/\{(\w+)\}/g, function (m, name) {
      return vars && Object.prototype.hasOwnProperty.call(vars, name) ? String(vars[name]) : m;
    });
  }

  root.PanelI18n = { pickLocale: pickLocale, translate: translate };
})(typeof window !== 'undefined' ? window : globalThis);
