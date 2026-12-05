// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
//
// Panel wiring: host bridge (awd.*) + CitationKit + PanelI18n. All UI text comes from t().
(async function () {
  var MAX_SHOWN = 50;
  var tables = window.PANEL_L10N;
  var locale = PanelI18n.pickLocale(navigator.language, tables);
  function t(key, vars) { return PanelI18n.translate(tables, locale, key, vars); }
  function applyStrings() {
    document.documentElement.lang = locale;
    document.title = t('ui.title');
    document.querySelectorAll('[data-i18n]').forEach(function (el) { el.textContent = t(el.dataset.i18n); });
    document.querySelectorAll('[data-i18n-placeholder]').forEach(function (el) { el.placeholder = t(el.dataset.i18nPlaceholder); });
  }
  applyStrings();

  var libraryEl = document.getElementById('library');
  var queryEl = document.getElementById('query');
  var styleEl = document.getElementById('style');
  var statusEl = document.getElementById('status');
  var countEl = document.getElementById('count');
  var resultsEl = document.getElementById('results');
  var items = [];
  statusEl.textContent = t('ui.waiting');

  var ctx = await awd.ready();
  locale = PanelI18n.pickLocale(ctx.language, tables);
  applyStrings();
  statusEl.textContent = '';

  function errorText(e) {
    var code = (e && e.code) || '';
    if (code === 'no_active_document') return t('ui.noDocument');
    if (code === 'permission_denied') return t('ui.permissionDenied');
    if (code === 'unknown_method') return t('ui.unknownMethod');
    return t('ui.genericError', { code: code, message: (e && e.message) || '' });
  }

  function render() {
    var hits = CitationKit.search(items, queryEl.value);
    resultsEl.textContent = '';
    countEl.textContent = items.length ? t('ui.resultsCount', { shown: Math.min(hits.length, MAX_SHOWN), total: hits.length }) : '';
    if (items.length && !hits.length) {
      var empty = document.createElement('li');
      empty.className = 'meta';
      empty.textContent = t('ui.resultsEmpty');
      resultsEl.appendChild(empty);
    }
    hits.slice(0, MAX_SHOWN).forEach(function (item) {
      var text = CitationKit.format(item, styleEl.value);
      var li = document.createElement('li');
      var cite = document.createElement('div');
      cite.className = 'cite';
      cite.textContent = text;
      var key = document.createElement('span');
      key.className = 'key';
      key.textContent = item.id;
      cite.appendChild(key);
      var btn = document.createElement('button');
      btn.className = 'awd-btn awd-btn-primary awd-btn-sm';
      btn.textContent = t('ui.insert');
      btn.onclick = async function () {
        try {
          await awd.doc.insertText(text);
          statusEl.textContent = t('ui.inserted');
        } catch (e) {
          statusEl.textContent = errorText(e);
        }
      };
      li.appendChild(cite);
      li.appendChild(btn);
      resultsEl.appendChild(li);
    });
  }

  async function loadLibrary(path) {
    items = [];
    render();
    if (!path) return;
    statusEl.textContent = t('ui.loading', { file: path });
    try {
      var doc = await awd.files.read(path);
      items = CitationKit.parseLibrary(path, doc.content);
      statusEl.textContent = t('ui.loaded', { count: items.length, file: path }) + (doc.truncated ? ' ' + t('ui.truncated') : '');
      await awd.storage.set('library', path);
    } catch (e) {
      statusEl.textContent = e && e.code ? errorText(e) : t('ui.parseError', { message: (e && e.message) || '' });
    }
    render();
  }

  async function listLibraries() {
    libraryEl.textContent = '';
    var files = [];
    try {
      files = (await awd.files.list()).filter(function (f) { return /\.(bib|json)$/i.test(f.path || ''); });
    } catch (e) {
      statusEl.textContent = errorText(e);
      return;
    }
    var placeholder = document.createElement('option');
    placeholder.value = '';
    placeholder.textContent = files.length ? t('ui.chooseFile') : t('ui.noLibraryFiles');
    libraryEl.appendChild(placeholder);
    files.forEach(function (f) {
      var opt = document.createElement('option');
      opt.value = f.path;
      opt.textContent = f.path;
      libraryEl.appendChild(opt);
    });
    var last = await awd.storage.get('library');
    if (last && files.some(function (f) { return f.path === last; })) {
      libraryEl.value = last;
      await loadLibrary(last);
    }
  }

  var savedStyle = await awd.storage.get('style');
  if (CitationKit.styles.indexOf(savedStyle) >= 0) styleEl.value = savedStyle;
  libraryEl.onchange = function () { loadLibrary(libraryEl.value); };
  document.getElementById('reload').onclick = function () { listLibraries(); };
  queryEl.oninput = render;
  styleEl.onchange = function () { awd.storage.set('style', styleEl.value); render(); };
  awd.events.on('files.changed', listLibraries);
  await listLibraries();
})();
