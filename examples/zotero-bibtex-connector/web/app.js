// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

(function () {
  'use strict';

  var parser = globalThis.AwdBibParser;
  var formatter = globalThis.AwdBibFormatter;
  var PAGE_SIZE = 50;

  var COPY = {
    'zh-CN': {
      eyebrow: 'ZOTERO / BIBTEX',
      heading: '文献引用',
      subtitle: '搜索当前项目中的 .bib 与 Zotero CSL-JSON 文献库，一键插入格式化引文到打开的 Word 文档。',
      refresh: '刷新文献库',
      searchPlaceholder: '按作者、标题、年份或引用键搜索…',
      searchAria: '按作者、标题、年份或引用键搜索',
      listAria: '文献检索结果',
      styleLabel: '格式',
      fileLabel: '来源',
      allFiles: '全部文献文件',
      locatorLabel: '页码/条款',
      locatorPlaceholder: 'p. 42 / 第 3 条',
      loading: '正在读取项目文献库…',
      count: '显示 {shown} / {total} 条文献',
      filesCount: '{files} 个文献文件',
      batchSelected: '已选 {n} 条',
      batchInline: '合并插入文内引文',
      batchBib: '插入参考文献列表',
      batchClear: '清空选择',
      inlineLabel: '文内',
      bibLabel: '条目',
      insertInline: '插入引文',
      insertBib: '插入条目',
      selectTextBtn: '选中文本',
      selectedHintToast: '已选中预览文本，可按 Ctrl+C / Cmd+C 复制',
      insertedInlineToast: '已插入文内引文到当前文档',
      insertedBibToast: '已插入参考文献条目到当前文档',
      insertedBatchToast: '已插入 {n} 条文献到当前文档',
      showMore: '显示更多（剩余 {left} 条）',
      emptyNoFilesTitle: '当前项目里还没有文献库文件',
      emptyNoFilesDesc: '将 Zotero 导出的 .bib 或 CSL-JSON (.json) 文件放入当前项目目录后，点击「刷新文献库」即可检索。',
      emptyFilesNoRefsTitle: '已发现文献文件，但未能解析出有效条目',
      emptyFilesNoRefsDesc: '请检查上方提示并确认文件为有效的 BibTeX 或 Zotero CSL-JSON 导出格式。',
      emptyNoMatchesTitle: '没有匹配的文献',
      emptyNoMatchesDesc: '尝试缩短关键词，或切换「来源」筛选条件。',
      emptyLoadErrorTitle: '暂时无法读取项目文献库',
      emptyLoadErrorDesc: '请根据上方提示检查权限或宿主状态后，点击「刷新文献库」重试。',
      errPermission: '插件缺少文件读取或文档编辑权限，请在插件设置中确认已授权。',
      errNoActiveDoc: '当前没有打开的 Word 文档，请先打开一份 .docx 草稿后再插入引文。',
      errUnknownMethod: '当前宿主版本不支持该操作，请升级 AI WorkDeck 后重试。',
      errReadFailed: '读取项目文献文件失败，请稍后重试。',
      errInsertFailed: '插入引文失败，请确认已打开可编辑的 Word 文档后重试。',
      warnInsertUnknown: '文档插入结果尚未确认，请先检查当前草稿是否已写入引文，避免重复插入。',
      warnFileReadErrors: '以下文献文件未能读取（请确认宿主支持该扩展名及读取权限）：{files}',
      warnTruncated: '部分大型文献文件超出宿主单次读取上限，已仅保留完整条目：{files}',
      warnParse: '解析过程中发现 {n} 条格式提示（已跳过或恢复异常条目）。',
      noAuthor: '未知作者',
      noYear: '无年份',
      typeLabels: {
        'article-journal': '期刊论文',
        book: '专著',
        chapter: '章节',
        'paper-conference': '会议论文',
        thesis: '学位论文',
        report: '报告',
        patent: '专利',
        webpage: '网页',
        legal_case: '判例',
        legislation: '法规',
        document: '文献'
      }
    },
    'en-US': {
      eyebrow: 'ZOTERO / BIBTEX',
      heading: 'References',
      subtitle: 'Search local .bib and Zotero CSL-JSON exports in the current project and insert formatted citations into your open .docx draft.',
      refresh: 'Refresh',
      searchPlaceholder: 'Search author, title, year, or citation key…',
      searchAria: 'Search references by author, title, year, or citation key',
      listAria: 'Reference results',
      styleLabel: 'Style',
      fileLabel: 'Source',
      allFiles: 'All bibliography files',
      locatorLabel: 'Locator',
      locatorPlaceholder: 'p. 42 / § 3',
      loading: 'Loading project bibliographies…',
      count: 'Showing {shown} of {total} references',
      filesCount: '{files} files',
      batchSelected: '{n} selected',
      batchInline: 'Insert Combined Citation',
      batchBib: 'Insert Bibliography',
      batchClear: 'Clear',
      inlineLabel: 'In-text',
      bibLabel: 'Entry',
      insertInline: 'Insert Citation',
      insertBib: 'Insert Entry',
      selectTextBtn: 'Select Text',
      selectedHintToast: 'Preview text selected; press Ctrl+C / Cmd+C to copy',
      insertedInlineToast: 'Inserted in-text citation into active document',
      insertedBibToast: 'Inserted bibliography entry into active document',
      insertedBatchToast: 'Inserted {n} references into active document',
      showMore: 'Show more ({left} remaining)',
      emptyNoFilesTitle: 'No bibliography files found in this project',
      emptyNoFilesDesc: 'Add a .bib or Zotero CSL-JSON (.json) export to the current project folder, then click Refresh.',
      emptyFilesNoRefsTitle: 'Bibliography files found, but no valid entries were parsed',
      emptyFilesNoRefsDesc: 'Review the diagnostics above and verify the files are valid BibTeX or Zotero CSL-JSON exports.',
      emptyNoMatchesTitle: 'No matching references',
      emptyNoMatchesDesc: 'Try fewer search terms or switch the source file filter.',
      emptyLoadErrorTitle: 'Could not load project bibliographies',
      emptyLoadErrorDesc: 'Resolve the error notice above and click Refresh to try again.',
      errPermission: 'Missing file read or editor permission. Check plugin permissions in host settings.',
      errNoActiveDoc: 'No active Word document is open. Open a .docx draft before inserting citations.',
      errUnknownMethod: 'Your AI WorkDeck host version does not support this action yet. Please upgrade to continue.',
      errReadFailed: 'Could not load bibliography files from the current project. Please try refreshing.',
      errInsertFailed: 'Could not insert citation. Make sure an editable .docx draft is open and try again.',
      warnInsertUnknown: 'Document edit outcome is unconfirmed. Inspect your open draft before retrying to avoid duplicate citations.',
      warnFileReadErrors: 'Some bibliography files could not be read by the host: {files}',
      warnTruncated: 'Large bibliography files exceeded the host read limit; only complete entries were kept: {files}',
      warnParse: 'Detected {n} bibliography parse warnings (malformed entries skipped or recovered).',
      noAuthor: 'Unknown author',
      noYear: 'n.d.',
      typeLabels: {
        'article-journal': 'Article',
        book: 'Book',
        chapter: 'Chapter',
        'paper-conference': 'Conference',
        thesis: 'Thesis',
        report: 'Report',
        patent: 'Patent',
        webpage: 'Webpage',
        legal_case: 'Case',
        legislation: 'Legislation',
        document: 'Document'
      }
    }
  };

  var state = {
    lang: 'zh-CN',
    style: 'apa',
    insertMode: 'inline',
    query: '',
    sourcePath: '',
    locator: '',
    visibleLimit: PAGE_SIZE,
    files: [],
    discoveredExplicitFiles: 0,
    references: [],
    citationNumbers: {},
    selectedIds: {},
    readErrorFiles: [],
    truncatedFiles: [],
    parseWarnings: [],
    loadErrorCode: null,
    actionNotice: null,
    loading: true,
    inserting: false
  };

  var loadGeneration = 0;

  var el = {
    eyebrow: document.getElementById('eyebrow'),
    heading: document.getElementById('heading'),
    subtitle: document.getElementById('subtitle'),
    btnRefresh: document.getElementById('btn-refresh'),
    noticeSlot: document.getElementById('notice-slot'),
    searchInput: document.getElementById('search-input'),
    styleSelect: document.getElementById('style-select'),
    fileSelect: document.getElementById('file-select'),
    locatorInput: document.getElementById('locator-input'),
    lblStyle: document.getElementById('lbl-style'),
    lblFile: document.getElementById('lbl-file'),
    lblLocator: document.getElementById('lbl-locator'),
    batchBar: document.getElementById('batch-bar'),
    batchCount: document.getElementById('batch-count'),
    btnBatchInline: document.getElementById('btn-batch-inline'),
    btnBatchBib: document.getElementById('btn-batch-bib'),
    btnBatchClear: document.getElementById('btn-batch-clear'),
    resultCount: document.getElementById('result-count'),
    fileSummary: document.getElementById('file-summary'),
    emptyState: document.getElementById('empty-state'),
    emptyTitle: document.getElementById('empty-title'),
    emptyDesc: document.getElementById('empty-desc'),
    refList: document.getElementById('ref-list'),
    pager: document.getElementById('pager'),
    btnShowMore: document.getElementById('btn-show-more')
  };

  function resolveLang(raw) {
    if (!raw) return 'zh-CN';
    return /^en/i.test(String(raw)) ? 'en-US' : 'zh-CN';
  }

  function t(key, vars) {
    var dict = COPY[state.lang] || COPY['zh-CN'];
    var str = dict[key] || COPY['en-US'][key] || key;
    if (!vars) return str;
    return str.replace(/\{(\w+)\}/g, function (_, k) {
      return vars[k] !== undefined ? String(vars[k]) : '';
    });
  }

  function typeLabel(type) {
    var dict = COPY[state.lang] || COPY['zh-CN'];
    return (dict.typeLabels && dict.typeLabels[type]) || dict.typeLabels.document;
  }

  function applyStaticCopy() {
    document.documentElement.lang = state.lang;
    el.eyebrow.textContent = t('eyebrow');
    el.heading.textContent = t('heading');
    el.subtitle.textContent = t('subtitle');
    el.btnRefresh.textContent = t('refresh');
    el.searchInput.placeholder = t('searchPlaceholder');
    el.searchInput.setAttribute('aria-label', t('searchAria'));
    el.refList.setAttribute('aria-label', t('listAria'));
    el.lblStyle.textContent = t('styleLabel');
    el.lblFile.textContent = t('fileLabel');
    el.lblLocator.textContent = t('locatorLabel');
    el.locatorInput.placeholder = t('locatorPlaceholder');
    el.btnBatchInline.textContent = t('batchInline');
    el.btnBatchBib.textContent = t('batchBib');
    el.btnBatchClear.textContent = t('batchClear');
  }

  function appendNotice(kind, message) {
    if (!message) return;
    var div = document.createElement('div');
    div.className = 'awd-notice ' + (kind === 'danger' ? 'awd-notice-danger' : 'awd-notice-warning');
    div.setAttribute('role', kind === 'danger' ? 'alert' : 'status');
    div.textContent = message;
    el.noticeSlot.appendChild(div);
  }

  function errorMessageForCode(code, context) {
    if (code === 'permission_denied') return t('errPermission');
    if (code === 'no_active_document') return t('errNoActiveDoc');
    if (code === 'unknown_method') return t('errUnknownMethod');
    return context === 'insert' ? t('errInsertFailed') : t('errReadFailed');
  }

  function renderNotices() {
    el.noticeSlot.innerHTML = '';
    if (state.actionNotice) {
      appendNotice(state.actionNotice.kind, state.actionNotice.message);
    }
    if (state.loadErrorCode) {
      appendNotice('danger', errorMessageForCode(state.loadErrorCode, 'load'));
    }
    if (state.readErrorFiles.length > 0) {
      appendNotice('danger', t('warnFileReadErrors', { files: state.readErrorFiles.join(', ') }));
    }
    if (state.truncatedFiles.length > 0) {
      appendNotice('warning', t('warnTruncated', { files: state.truncatedFiles.join(', ') }));
    }
    if (state.parseWarnings.length > 0) {
      appendNotice('warning', t('warnParse', { n: state.parseWarnings.length }));
    }
  }

  function updateFileDropdown() {
    var prev = state.sourcePath;
    el.fileSelect.innerHTML = '';
    var allOpt = document.createElement('option');
    allOpt.value = '';
    allOpt.textContent = t('allFiles');
    el.fileSelect.appendChild(allOpt);

    var seen = false;
    for (var i = 0; i < state.files.length; i++) {
      var f = state.files[i];
      var opt = document.createElement('option');
      opt.value = f.path;
      opt.textContent = f.name || f.path;
      if (f.path === prev) seen = true;
      el.fileSelect.appendChild(opt);
    }
    state.sourcePath = seen ? prev : '';
    el.fileSelect.value = state.sourcePath;
  }

  function selectedReferences() {
    var out = [];
    for (var i = 0; i < state.references.length; i++) {
      var r = state.references[i];
      if (state.selectedIds[r.id]) out.push(r);
    }
    return out;
  }

  function updateBatchBar() {
    var sel = selectedReferences();
    if (sel.length === 0 || state.loading) {
      el.batchBar.hidden = true;
      return;
    }
    el.batchBar.hidden = false;
    el.batchCount.textContent = t('batchSelected', { n: sel.length });
    el.btnBatchInline.disabled = state.inserting;
    el.btnBatchBib.disabled = state.inserting;
  }

  function safeToast(msg) {
    if (globalThis.awd && awd.ui && typeof awd.ui.toast === 'function') {
      awd.ui.toast(msg).catch(function () {});
    }
  }

  function interpretInsertOutcome(res) {
    if (res && typeof res === 'object') {
      if (res.outcomeUnknown === true) return 'unknown';
      if (res.success === false || res.ok === false || res.error) return 'failed';
    }
    return 'confirmed';
  }

  async function insertIntoDocument(text, successMsg) {
    if (!text || state.loading || state.inserting) return;
    state.inserting = true;
    state.actionNotice = null;
    renderNotices();
    updateBatchBar();

    try {
      var res = await awd.doc.insertText(text);
      var outcome = interpretInsertOutcome(res);
      if (outcome === 'unknown') {
        state.actionNotice = { kind: 'warning', message: t('warnInsertUnknown') };
      } else if (outcome === 'failed') {
        state.actionNotice = { kind: 'danger', message: t('errInsertFailed') };
      } else {
        safeToast(successMsg);
      }
    } catch (err) {
      var code = err && err.code ? err.code : 'unknown';
      state.actionNotice = { kind: 'danger', message: errorMessageForCode(code, 'insert') };
    } finally {
      state.inserting = false;
      renderNotices();
      updateBatchBar();
    }
  }

  function selectPreviewNode(node) {
    if (!node || typeof window.getSelection !== 'function' || typeof document.createRange !== 'function') return;
    try {
      var range = document.createRange();
      range.selectNodeContents(node);
      var sel = window.getSelection();
      sel.removeAllRanges();
      sel.addRange(range);
      safeToast(t('selectedHintToast'));
    } catch (_) {}
  }

  function renderReferences() {
    if (state.loading) {
      el.resultCount.textContent = t('loading');
      el.fileSummary.textContent = '';
      el.emptyState.hidden = true;
      el.pager.hidden = true;
      el.refList.innerHTML = '';
      updateBatchBar();
      return;
    }

    var filtered = parser.searchReferences(state.references, state.query, {
      sourcePath: state.sourcePath
    });

    var visible = filtered.slice(0, state.visibleLimit);
    el.resultCount.textContent = t('count', { shown: filtered.length, total: state.references.length });
    el.fileSummary.textContent = state.files.length > 0 ? t('filesCount', { files: state.files.length }) : '';
    updateBatchBar();

    el.refList.innerHTML = '';
    if (filtered.length === 0) {
      el.pager.hidden = true;
      el.emptyState.hidden = false;
      if (state.loadErrorCode) {
        el.emptyTitle.textContent = t('emptyLoadErrorTitle');
        el.emptyDesc.textContent = t('emptyLoadErrorDesc');
      } else if (state.references.length === 0 && (state.discoveredExplicitFiles > 0 || state.readErrorFiles.length > 0)) {
        el.emptyTitle.textContent = t('emptyFilesNoRefsTitle');
        el.emptyDesc.textContent = t('emptyFilesNoRefsDesc');
      } else if (state.references.length === 0) {
        el.emptyTitle.textContent = t('emptyNoFilesTitle');
        el.emptyDesc.textContent = t('emptyNoFilesDesc');
      } else {
        el.emptyTitle.textContent = t('emptyNoMatchesTitle');
        el.emptyDesc.textContent = t('emptyNoMatchesDesc');
      }
      return;
    }

    el.emptyState.hidden = true;
    var frag = document.createDocumentFragment();

    for (var i = 0; i < visible.length; i++) {
      (function (ref) {
        var docNum = state.citationNumbers[ref.id] || 1;
        var li = document.createElement('li');
        li.className = 'zbc-ref-item' + (state.selectedIds[ref.id] ? ' is-selected' : '');

        var top = document.createElement('div');
        top.className = 'zbc-ref-top';

        var cb = document.createElement('input');
        cb.type = 'checkbox';
        cb.className = 'zbc-ref-check';
        cb.checked = Boolean(state.selectedIds[ref.id]);
        cb.setAttribute('aria-label', ref.title);
        cb.onchange = function () {
          if (cb.checked) state.selectedIds[ref.id] = true;
          else delete state.selectedIds[ref.id];
          li.classList.toggle('is-selected', cb.checked);
          updateBatchBar();
        };

        var main = document.createElement('div');
        main.className = 'zbc-ref-main';

        var titleEl = document.createElement('h3');
        titleEl.className = 'zbc-ref-title';
        titleEl.textContent = ref.title;

        var creatorStr = formatter.formatCreatorBlock(ref, state.style) || t('noAuthor');
        var yearStr = ref.dateLabel || (ref.year ? String(ref.year) : t('noYear'));
        var metaParts = [creatorStr, yearStr];
        if (ref.venue) metaParts.push(ref.venue);
        var metaEl = document.createElement('p');
        metaEl.className = 'zbc-ref-meta';
        metaEl.textContent = metaParts.join(' · ');

        var badges = document.createElement('div');
        badges.className = 'zbc-badge-row';

        var keyChip = document.createElement('span');
        keyChip.className = 'zbc-key-chip';
        keyChip.textContent = '@' + ref.citationKey;
        keyChip.title = '@' + ref.citationKey;
        badges.appendChild(keyChip);

        var typeBadge = document.createElement('span');
        typeBadge.className = 'awd-badge awd-badge-accent';
        typeBadge.textContent = typeLabel(ref.type);
        badges.appendChild(typeBadge);

        if (ref.sourcePath) {
          var srcTag = document.createElement('span');
          srcTag.className = 'zbc-source-tag';
          var baseName = ref.sourcePath.split('/').pop();
          srcTag.textContent = baseName;
          srcTag.title = ref.sourcePath;
          badges.appendChild(srcTag);
        }

        var inlineText = formatter.formatInlineCitation(ref, state.style, {
          locator: state.locator,
          index: docNum
        });
        var bibText = formatter.formatBibliographyEntry(ref, state.style, docNum);

        var preview = document.createElement('div');
        preview.className = 'zbc-preview-box';

        var inlineLine = document.createElement('div');
        var inLbl = document.createElement('span');
        inLbl.className = 'zbc-preview-label';
        inLbl.textContent = t('inlineLabel');
        var inTextSpan = document.createElement('span');
        inTextSpan.textContent = inlineText;
        inlineLine.appendChild(inLbl);
        inlineLine.appendChild(inTextSpan);
        preview.appendChild(inlineLine);

        var bibLine = document.createElement('div');
        bibLine.className = 'zbc-bib-preview';
        var bibLbl = document.createElement('span');
        bibLbl.className = 'zbc-preview-label';
        bibLbl.textContent = t('bibLabel');
        var bibTextSpan = document.createElement('span');
        bibTextSpan.textContent = bibText;
        bibLine.appendChild(bibLbl);
        bibLine.appendChild(bibTextSpan);
        preview.appendChild(bibLine);

        var actions = document.createElement('div');
        actions.className = 'zbc-actions';

        var btnInline = document.createElement('button');
        btnInline.type = 'button';
        btnInline.className = 'awd-btn awd-btn-sm' + (state.insertMode === 'inline' ? ' awd-btn-primary' : '');
        btnInline.textContent = t('insertInline');
        btnInline.onclick = function () {
          insertIntoDocument(inlineText, t('insertedInlineToast'));
        };

        var btnBib = document.createElement('button');
        btnBib.type = 'button';
        btnBib.className = 'awd-btn awd-btn-sm' + (state.insertMode === 'bibliography' ? ' awd-btn-primary' : '');
        btnBib.textContent = t('insertBib');
        btnBib.onclick = function () {
          insertIntoDocument(bibText, t('insertedBibToast'));
        };

        var btnSelect = document.createElement('button');
        btnSelect.type = 'button';
        btnSelect.className = 'awd-btn awd-btn-sm';
        btnSelect.textContent = t('selectTextBtn');
        btnSelect.onclick = function () {
          selectPreviewNode(state.insertMode === 'bibliography' ? bibTextSpan : inTextSpan);
        };

        actions.appendChild(btnInline);
        actions.appendChild(btnBib);
        actions.appendChild(btnSelect);

        main.appendChild(titleEl);
        main.appendChild(metaEl);
        main.appendChild(badges);
        main.appendChild(preview);
        main.appendChild(actions);

        top.appendChild(cb);
        top.appendChild(main);
        li.appendChild(top);
        frag.appendChild(li);
      })(visible[i]);
    }

    el.refList.appendChild(frag);

    var remaining = filtered.length - visible.length;
    if (remaining > 0) {
      el.pager.hidden = false;
      el.btnShowMore.textContent = t('showMore', { left: remaining });
    } else {
      el.pager.hidden = true;
    }
  }

  async function loadBibliographies() {
    var myGen = ++loadGeneration;
    state.loading = true;
    state.actionNotice = null;
    renderReferences();

    var nextFiles = [];
    var nextRefs = [];
    var nextReadErrors = [];
    var nextTruncated = [];
    var nextWarnings = [];
    var nextExplicitCount = 0;

    try {
      var allFiles = await awd.files.list();
      if (myGen !== loadGeneration) return;

      var candidates = (allFiles || []).filter(function (f) {
        return f && f.path && (parser.isBibFilePath(f.path) || parser.isCslJsonCandidatePath(f.path));
      });

      for (var i = 0; i < candidates.length; i++) {
        var file = candidates[i];
        var isExplicitBib = parser.isBibFilePath(file.path) || parser.isExplicitCslPath(file.path);
        if (isExplicitBib) nextExplicitCount++;

        var doc;
        try {
          doc = await awd.files.read(file.path);
        } catch (_) {
          if (myGen !== loadGeneration) return;
          if (isExplicitBib) nextReadErrors.push(file.name || file.path);
          continue;
        }
        if (myGen !== loadGeneration) return;
        if (!doc || typeof doc.content !== 'string') continue;

        var parsed = parser.parseBibliography(doc.content, file.path, { truncated: Boolean(doc.truncated) });
        if (!isExplicitBib && parsed.references.length === 0) {
          continue;
        }

        nextFiles.push(file);
        if (doc.truncated) {
          nextTruncated.push(file.name || file.path);
        }
        if (parsed.warnings && parsed.warnings.length) {
          nextWarnings = nextWarnings.concat(parsed.warnings);
        }
        for (var r = 0; r < parsed.references.length; r++) {
          nextRefs.push(parsed.references[r]);
        }
      }

      if (myGen !== loadGeneration) return;

      var validIds = {};
      var nextNumbers = {};
      for (var n = 0; n < nextRefs.length; n++) {
        validIds[nextRefs[n].id] = true;
        nextNumbers[nextRefs[n].id] = n + 1;
      }

      var nextSelected = {};
      Object.keys(state.selectedIds).forEach(function (id) {
        if (validIds[id]) nextSelected[id] = true;
      });

      state.files = nextFiles;
      state.discoveredExplicitFiles = nextExplicitCount;
      state.references = nextRefs;
      state.citationNumbers = nextNumbers;
      state.selectedIds = nextSelected;
      state.readErrorFiles = nextReadErrors;
      state.truncatedFiles = nextTruncated;
      state.parseWarnings = nextWarnings;
      state.loadErrorCode = null;
      state.visibleLimit = PAGE_SIZE;
      state.loading = false;
      updateFileDropdown();
      renderNotices();
      renderReferences();
    } catch (err) {
      if (myGen !== loadGeneration) return;
      state.loading = false;
      state.files = [];
      state.discoveredExplicitFiles = 0;
      state.references = [];
      state.citationNumbers = {};
      state.selectedIds = {};
      state.readErrorFiles = [];
      state.truncatedFiles = [];
      state.parseWarnings = [];
      state.loadErrorCode = err && err.code ? err.code : 'load_failed';
      updateFileDropdown();
      renderNotices();
      renderReferences();
    }
  }

  async function savePreference(key, val) {
    try {
      if (awd.storage && typeof awd.storage.set === 'function') {
        await awd.storage.set(key, val);
      }
    } catch (_) {}
  }

  async function syncHostSettings(preferHostStyle) {
    var hostStyle = null;
    var storedStyle = null;
    try {
      if (awd.settings && typeof awd.settings.get === 'function') {
        hostStyle = await awd.settings.get('citationStyle');
      }
    } catch (_) {}

    if (!preferHostStyle) {
      try {
        if (awd.storage && typeof awd.storage.get === 'function') {
          storedStyle = await awd.storage.get('citationStyle');
        }
      } catch (_) {}
    }

    if (preferHostStyle && hostStyle) {
      state.style = formatter.normalizeStyle(hostStyle);
      savePreference('citationStyle', state.style);
    } else if (storedStyle) {
      state.style = formatter.normalizeStyle(storedStyle);
    } else if (hostStyle) {
      state.style = formatter.normalizeStyle(hostStyle);
    }

    try {
      if (awd.settings && typeof awd.settings.get === 'function') {
        var mode = await awd.settings.get('insertMode');
        if (mode === 'inline' || mode === 'bibliography') state.insertMode = mode;
      }
    } catch (_) {}

    el.styleSelect.value = state.style;
  }

  function bindUiEvents() {
    el.searchInput.addEventListener('input', function () {
      state.query = el.searchInput.value;
      state.visibleLimit = PAGE_SIZE;
      renderReferences();
    });

    el.styleSelect.addEventListener('change', function () {
      state.style = formatter.normalizeStyle(el.styleSelect.value);
      savePreference('citationStyle', state.style);
      renderReferences();
    });

    el.fileSelect.addEventListener('change', function () {
      state.sourcePath = el.fileSelect.value;
      state.visibleLimit = PAGE_SIZE;
      renderReferences();
    });

    el.locatorInput.addEventListener('input', function () {
      state.locator = el.locatorInput.value;
      renderReferences();
    });

    el.btnRefresh.addEventListener('click', function () {
      loadBibliographies();
    });

    el.btnShowMore.addEventListener('click', function () {
      state.visibleLimit += PAGE_SIZE;
      renderReferences();
    });

    el.btnBatchInline.addEventListener('click', function () {
      var sel = selectedReferences();
      if (!sel.length) return;
      var text = formatter.formatInlineCitationGroup(sel, state.style, {
        locator: sel.length === 1 ? state.locator : '',
        numberMap: state.citationNumbers
      });
      insertIntoDocument(text, t('insertedBatchToast', { n: sel.length }));
    });

    el.btnBatchBib.addEventListener('click', function () {
      var sel = selectedReferences();
      if (!sel.length) return;
      var text = formatter.formatBibliographyList(sel, state.style, state.citationNumbers);
      insertIntoDocument(text, t('insertedBatchToast', { n: sel.length }));
    });

    el.btnBatchClear.addEventListener('click', function () {
      state.selectedIds = {};
      renderReferences();
    });
  }

  async function init() {
    bindUiEvents();
    var ctx = await awd.ready();
    state.lang = resolveLang(ctx && ctx.language);
    applyStaticCopy();
    await syncHostSettings(false);

    if (awd.events && typeof awd.events.on === 'function') {
      awd.events.on('files.changed', function () {
        loadBibliographies();
      });
      awd.events.on('settings.changed', function () {
        syncHostSettings(true).then(function () {
          renderReferences();
        });
      });
    }

    await loadBibliographies();
  }

  init();
})();
