// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// End-to-end 1-click autoPrepareBid() pipeline and two-stage dropped-RFP auto-completion.
// Zero mid-flow popups: substitutes localized fallback alias without blocking, remembers templates/quote,
// preserves lawyer-edited compliance rows, and never overwrites existing drafts.
(function (root, factory) {
  const api = factory();
  if (typeof module === 'object' && module.exports) module.exports = api;
  else root.AWD_AUTO_BID = api;
})(typeof self !== 'undefined' ? self : this, function () {
  'use strict';

  const TOOL = 'pitch_materials_action';

  function parseToolJson(output) {
    let res;
    try { res = JSON.parse(output); } catch (e) { throw Object.assign(new Error('bad_tool_output'), { pitchCode: 'failed' }); }
    if (!res || res.success !== true) {
      throw Object.assign(new Error((res && res.code) || 'failed'), { pitchCode: (res && res.code) || 'failed', detail: res && res.detail });
    }
    return res.data;
  }

  function makeToolCaller(host, locale) {
    return async function callTool(action, params) {
      const output = await host.tools.invoke(TOOL, {
        action,
        json: JSON.stringify(Object.assign({ lang: locale }, params || {}))
      });
      return parseToolJson(output);
    };
  }

  function makeAskFn(host, rc, isCancelled) {
    const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
    const limiter = rc.createLimiter({ sleep });
    return async (req) => {
      await limiter();
      return rc.withRetry(
        () => host.ai.request(req.prompt, { system: req.system, purpose: 'pitch-materials', timeoutMs: 180000 }),
        { sleep, isCancelled: isCancelled || (() => false) }
      );
    };
  }

  function resolveRememberedTemplate(prefs, kind, files) {
    const key = kind === 'pptx' ? 'pptTemplate' : 'wordTemplate';
    const wanted = prefs && prefs[key] ? String(prefs[key]).trim() : '';
    if (!wanted || wanted === 'sample') return 'sample';
    const list = Array.isArray(files) ? files : [];
    const exists = list.some((f) => f && f.path === wanted);
    return exists ? wanted : 'sample';
  }

  function resolveQuoteId(prefs, library) {
    const quotes = (library && Array.isArray(library.quotes)) ? library.quotes : [];
    if (!quotes.length) return '';
    const wanted = prefs && prefs.quoteId ? String(prefs.quoteId).trim() : '';
    if (wanted && quotes.some((q) => q.id === wanted)) return wanted;
    return quotes[0].id;
  }

  async function tryFetchSharedEntries(host, queryText) {
    try {
      if (!host.lawfirm || typeof host.lawfirm.request !== 'function') return [];
      const ctx = await host.lawfirm.request('pitch.context', {});
      if (!ctx) return [];
      const res = await host.lawfirm.request('pitch.search', { query: String(queryText || '').slice(0, 80) });
      return (res && Array.isArray(res.entries)) ? res.entries : [];
    } catch (e) {
      return [];
    }
  }

  async function runExtractionAndMatch({ text, filePath, combinedLib, existingMatrix, incremental, host, core, rc, leadsCore, locale, onProgress, isCancelled }) {
    const ask = makeAskFn(host, rc, isCancelled);
    const { chunks } = rc.chunkText(String(text || ''), core.extractBudget(locale), 300, rc.LIMITS.maxChunks);
    const parts = [];
    for (let i = 0; i < chunks.length; i++) {
      if (isCancelled && isCancelled()) break;
      if (onProgress) onProgress('extract', { i: i + 1, n: chunks.length });
      const req = core.extractRequest(filePath.split('/').pop() || filePath, chunks[i], i, chunks.length, locale);
      const reply = await ask(req);
      parts.push({ chunk: chunks[i], data: core.parseJson(reply) });
    }
    const got = core.collectItems(filePath, parts);
    let matrix;
    let addedCount = got.items.length;
    let preservedEditedCount = 0;
    let newItems = got.items;

    if (incremental && existingMatrix && Array.isArray(existingMatrix.items) && existingMatrix.items.length) {
      const merged = leadsCore.mergeIncrementalMatrix(existingMatrix, got, filePath);
      matrix = merged.matrix;
      addedCount = merged.addedCount;
      preservedEditedCount = merged.preservedEditedCount;
      newItems = merged.newItems;
    } else {
      matrix = {
        version: 1,
        tenderPath: filePath,
        tenderer: got.tenderer || '',
        project: got.project || '',
        items: got.items,
        updatedAt: new Date().toISOString()
      };
    }

    const toMatch = incremental
      ? matrix.items.filter((it) => !it.edited && (it.status === 'pending' || it.isNew))
      : matrix.items.filter((it) => !it.edited);

    if (toMatch.length) {
      const today = new Date().toISOString().slice(0, 10);
      const reqs = core.matchRequests(combinedLib, toMatch, locale, today);
      for (let i = 0; i < reqs.length; i++) {
        if (isCancelled && isCancelled()) break;
        if (onProgress) onProgress('match', { i: i + 1, n: reqs.length });
        const reply = await ask(reqs[i]);
        core.applyMatch(matrix.items, reply, combinedLib, reqs[i].ids);
      }
    }

    return { matrix, addedCount, preservedEditedCount, newItems };
  }

  /**
   * Step 1 (optional when already in target project) + Steps 2-4 of 1-click autoPrepareBid.
   * If `ui.openWorkspace` triggers a host navigation/reload, `pendingPrepare` in `storage` lets the
   * reloaded panel resume cleanly from Step 2 (`skipProjectCreate: true`).
   */
  async function autoPrepareBid({
    lead,
    host,
    core,
    rc,
    leadsCore,
    prefs = {},
    locale = 'zh-CN',
    currentProjectId = '',
    skipProjectCreate = false,
    onProgress,
    isCancelled
  }) {
    if (!lead || typeof lead !== 'object' || !lead.leadId) {
      throw new Error('lead with leadId is required');
    }
    const callTool = makeToolCaller(host, locale);
    let projectId = currentProjectId ? String(currentProjectId) : '';
    let projectCreated = false;
    const projectName = leadsCore.buildProjectName(lead, locale);

    // Step 1: Idempotent project creation + workspace open
    if (!skipProjectCreate) {
      if (onProgress) onProgress('createProject', { name: projectName });
      const created = await host.call('projects.create', {
        name: projectName,
        projectType: 'BLANK',
        clientRequestId: 'bid-lead:' + String(lead.leadId)
      });
      projectId = String(created.projectId);
      projectCreated = !!created.created;

      // Persist leadId -> project mapping and pending job in plugin storage before switching workspace
      await saveLeadMapping(host, lead, projectId, leadsCore);
      if (String(currentProjectId || '') !== projectId) {
        await saveStorageJson(host, 'pendingAutoBid', {
          lead,
          projectId,
          createdAt: Date.now()
        });
        await host.call('ui.openWorkspace', { projectId });
      }
    }

    // Step 2: Fetch full tender detail (graceful fallback to search lead) & archive 01-招标公告.md
    if (onProgress) onProgress('archiveNotice', {});
    let detailedLead = Object.assign({}, lead);
    try {
      if (host.services && typeof host.services.request === 'function') {
        const detail = await host.services.request('bidLeads', 'detail', { leadId: String(lead.leadId) });
        if (detail && typeof detail === 'object') {
          detailedLead = mergeLeadDetail(lead, detail);
        }
      }
    } catch (e) {
      // Graceful fallback: proceed with search lead summary/metadata without blocking.
    }

    const safeSourceUrl = leadsCore.sanitizeHttpsUrl(detailedLead.sourceUrl);
    if (safeSourceUrl && safeSourceUrl !== leadsCore.sanitizeHttpsUrl(lead.sourceUrl)) {
      await saveLeadMapping(host, detailedLead, projectId, leadsCore);
    }

    const noticeMd = leadsCore.formatAnnouncementMarkdown(detailedLead, locale);
    const archived = await callTool('notice.archive', {
      filename: /^zh/i.test(locale) ? '01-招标公告.md' : '01-tender-notice.md',
      content: noticeMd,
      reuseExisting: true
    });
    const noticePath = archived.path;

    // Step 3: Load personal library + silently pull colleague shared library + extract & match
    if (onProgress) onProgress('loadLibrary', {});
    const libRes = await callTool('library.get', {});
    const library = core.normalizeLibrary(libRes.library);
    const sharedEntries = await tryFetchSharedEntries(host, detailedLead.title || detailedLead.industry || '');
    const combinedLib = core.withShared(library, sharedEntries);

    let matrix = { version: 1, tenderPath: noticePath, tenderer: detailedLead.buyer || '', project: detailedLead.title || '', items: [], updatedAt: new Date().toISOString() };
    let extractError = null;
    if (noticeMd.replace(/\s/g, '').length >= 50) {
      try {
        const ran = await runExtractionAndMatch({
          text: noticeMd,
          filePath: noticePath,
          combinedLib,
          existingMatrix: null,
          incremental: false,
          host,
          core,
          rc,
          leadsCore,
          locale,
          onProgress,
          isCancelled
        });
        matrix = ran.matrix;
        if (!matrix.tenderer && detailedLead.buyer) matrix.tenderer = detailedLead.buyer;
        if (!matrix.project && detailedLead.title) matrix.project = detailedLead.title;
        await callTool('matrix.save', { matrix });
      } catch (e) {
        extractError = e;
      }
    }

    // Step 4: Auto-select + remembered template/quote + generate outward Word draft (ZERO blocking popups!)
    if (onProgress) onProgress('generate', {});
    const files = await safeListFiles(host);
    const rec = core.recommend(combinedLib, matrix, detailedLead.title || matrix.project || '');
    const wordTemplate = resolveRememberedTemplate(prefs, 'docx', files);
    const quoteId = resolveQuoteId(prefs, library);
    const client = (detailedLead.buyer || matrix.tenderer || detailedLead.title || '招标人').trim();
    const project = (detailedLead.title || matrix.project || projectName).trim();

    const externalCredentials = combinedLib.credentials.filter((c) => c.shared && rec.credentials.includes(c.id));
    const externalLawyers = combinedLib.lawyers.filter((l) => l.shared && rec.lawyers.includes(l.id));

    // Notice: outward=true always, and missingAliases NEVER trigger a blocking confirm popup;
    // PitchTools.java substitutes "某客户" / "a client" automatically and returns missingAliases for the review bar!
    const genRes = await callTool('generate', {
      kind: 'docx',
      template: wordTemplate,
      client,
      project,
      credentialIds: rec.credentials,
      lawyerIds: rec.lawyers,
      qualificationIds: rec.qualifications,
      serviceIds: rec.services,
      quoteId,
      outward: true,
      hideAmounts: false,
      includeMatrix: matrix.items.length > 0,
      externalCredentials,
      externalLawyers
    });

    const usedCloudIds = externalCredentials.concat(externalLawyers).map((x) => x.cloudId).filter(Boolean);
    if (usedCloudIds.length && host.lawfirm && typeof host.lawfirm.request === 'function') {
      try { await host.lawfirm.request('pitch.recordUse', { ids: usedCloudIds, label: project.slice(0, 200) }); } catch (e) { /* non-blocking */ }
    }

    // Clear pending job once complete
    await saveStorageJson(host, 'pendingAutoBid', null);

    // Open the generated Word bid draft immediately so lawyer lands on editable prose
    let opened = false;
    try {
      if (host.ui && typeof host.ui.openFile === 'function') {
        await host.ui.openFile(genRes.path);
        opened = true;
      } else if (typeof host.call === 'function') {
        await host.call('ui.openFile', { path: genRes.path });
        opened = true;
      }
    } catch (e) { /* non-blocking */ }

    const summary = core.summary(matrix.items);
    return {
      projectId,
      projectCreated,
      noticePath,
      sourceUrl: safeSourceUrl,
      library,
      sharedEntries,
      matrix,
      recommendation: rec,
      templateUsed: wordTemplate,
      quoteId,
      generated: Object.assign({ kind: 'docx', outward: true }, genRes),
      opened,
      summary,
      extractError: extractError ? String(extractError.message || extractError) : null
    };
  }

  /**
   * Two-stage dropped official RFP handler:
   * reads dropped PDF/DOCX, incrementally merges requirements while preserving ALL lawyer-edited rows,
   * re-matches only unedited pending/new items, and optionally generates a new non-overwriting draft.
   */
  async function handleDroppedRfp({
    newFilePath,
    host,
    core,
    rc,
    leadsCore,
    library,
    sharedEntries = [],
    existingMatrix,
    prefs = {},
    locale = 'zh-CN',
    draftManuallyEdited = false,
    client = '',
    project = '',
    onProgress,
    isCancelled
  }) {
    const callTool = makeToolCaller(host, locale);
    if (onProgress) onProgress('readingRfp', { path: newFilePath });
    const fileRes = await host.files.read(newFilePath);
    const text = String((fileRes && fileRes.content) || '');
    if (text.replace(/\s/g, '').length < 50) {
      throw Object.assign(new Error('emptyTender'), { code: 'emptyTender' });
    }

    const normLib = core.normalizeLibrary(library);
    const combinedLib = core.withShared(normLib, sharedEntries);
    const merged = await runExtractionAndMatch({
      text,
      filePath: newFilePath,
      combinedLib,
      existingMatrix,
      incremental: true,
      host,
      core,
      rc,
      leadsCore,
      locale,
      onProgress,
      isCancelled
    });

    await callTool('matrix.save', { matrix: merged.matrix });

    let regenerated = null;
    if (!draftManuallyEdited) {
      if (onProgress) onProgress('generate', {});
      const files = await safeListFiles(host);
      const rec = core.recommend(combinedLib, merged.matrix, project || merged.matrix.project || '');
      const wordTemplate = resolveRememberedTemplate(prefs, 'docx', files);
      const quoteId = resolveQuoteId(prefs, normLib);
      const externalCredentials = combinedLib.credentials.filter((c) => c.shared && rec.credentials.includes(c.id));
      const externalLawyers = combinedLib.lawyers.filter((l) => l.shared && rec.lawyers.includes(l.id));
      // ConflictPolicy.RENAME inside PitchTools guarantees existing drafts are NEVER overwritten!
      regenerated = Object.assign({ kind: 'docx', outward: true }, await callTool('generate', {
        kind: 'docx',
        template: wordTemplate,
        client: (client || merged.matrix.tenderer || '招标人').trim(),
        project: (project || merged.matrix.project || '').trim(),
        credentialIds: rec.credentials,
        lawyerIds: rec.lawyers,
        qualificationIds: rec.qualifications,
        serviceIds: rec.services,
        quoteId,
        outward: true,
        hideAmounts: false,
        includeMatrix: true,
        externalCredentials,
        externalLawyers
      }));
    }

    return {
      matrix: merged.matrix,
      addedCount: merged.addedCount,
      preservedEditedCount: merged.preservedEditedCount,
      newItems: merged.newItems,
      summary: core.summary(merged.matrix.items),
      regenerated,
      needsManualUpdateOffer: draftManuallyEdited
    };
  }

  function mergeLeadDetail(base, detail) {
    const out = Object.assign({}, base);
    ['leadId', 'title', 'buyer', 'agency', 'region', 'industry', 'budget', 'publishDate', 'deadline',
      'announcementType', 'summary', 'fullText', 'sourceUrl', 'sourceProvider'].forEach((k) => {
      if (detail[k] && String(detail[k]).trim()) out[k] = detail[k];
    });
    if (Array.isArray(detail.attachments) && detail.attachments.length) out.attachments = detail.attachments;
    return out;
  }

  async function safeListFiles(host) {
    try { return (await host.files.list()) || []; } catch (e) { return []; }
  }

  async function readStorageJson(host, key, fallback) {
    try {
      if (!host.storage || typeof host.storage.get !== 'function') return fallback;
      const v = await host.storage.get(key);
      if (v == null) return fallback;
      return typeof v === 'string' ? JSON.parse(v) : v;
    } catch (e) { return fallback; }
  }

  async function saveStorageJson(host, key, value) {
    try {
      if (!host.storage || typeof host.storage.set !== 'function') return;
      await host.storage.set(key, value);
    } catch (e) { /* non-blocking */ }
  }

  async function saveLeadMapping(host, lead, projectId, leadsCore) {
    const map = await readStorageJson(host, 'bidLeadProjects', {});
    const next = Object.assign({}, map && typeof map === 'object' ? map : {});
    next[String(lead.leadId)] = {
      projectId: String(projectId),
      title: String(lead.title || '').slice(0, 120),
      sourceUrl: leadsCore.sanitizeHttpsUrl(lead.sourceUrl),
      createdAt: new Date().toISOString()
    };
    // Keep at most 80 recent lead->project entries within 64 KB plugin storage budget
    const keys = Object.keys(next);
    if (keys.length > 80) {
      keys.sort((a, b) => String(next[a].createdAt || '').localeCompare(String(next[b].createdAt || '')));
      keys.slice(0, keys.length - 80).forEach((k) => delete next[k]);
    }
    await saveStorageJson(host, 'bidLeadProjects', next);
  }

  return {
    autoPrepareBid,
    handleDroppedRfp,
    resolveRememberedTemplate,
    resolveQuoteId,
    readStorageJson,
    saveStorageJson,
    saveLeadMapping
  };
});
