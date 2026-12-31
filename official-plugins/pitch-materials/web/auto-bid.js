// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// End-to-end 1-click autoPrepareBid() pipeline and two-stage dropped-RFP auto-completion.
// MF1: bounded, account-scoped durable handoff verified before workspace navigation, cleared only after success.
// MF2: preserves lawyer-edited matrix rows and formal-RFP requirements on Continue/re-entry via incremental merge.
// MF3: persists autoDraft file signature inside matrix so dropped-RFP edit detection works before and after reload.
// MF8: all generated filenames, project names, default buyer and announcement labels routed through 20-locale l10n.
(function (root, factory) {
  const api = factory();
  if (typeof module === 'object' && module.exports) module.exports = api;
  else root.AWD_AUTO_BID = api;
})(typeof self !== 'undefined' ? self : this, function () {
  'use strict';

  const TOOL = 'pitch_materials_action';

  function acctStorageKey(accountKey, name) {
    const scope = String(accountKey || '').trim();
    return scope ? ('acct:' + scope + ':' + name) : name;
  }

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

  function quoteName(library, quoteId) {
    const hit = ((library && library.quotes) || []).find((q) => q.id === quoteId);
    return hit ? String(hit.name || '') : '';
  }

  /** 审阅条要用的几项随对照表一起存，重开面板后还在。 */
  function reviewOf(core, genRes, library, quoteId, ceiling) {
    const quotes = (library && library.quotes) || [];
    return {
      auto: true,
      missing: Array.isArray(genRes.missing) ? genRes.missing.slice(0, 20) : [],
      quoteName: quoteName(library, quoteId),
      quoteIndex: quotes.findIndex((q) => q.id === quoteId) + 1,
      quoteCount: quotes.length,
      quoteTotal: String((genRes.quote && genRes.quote.total) || ''),
      quotePending: !!(genRes.quote && genRes.quote.pending),
      ceiling: ceiling ? ceiling.amount : 0,
      ceilingKind: ceiling ? ceiling.kind : '',
      ceilingUnsure: !!(ceiling && ceiling.unsure),
      ceilingMixed: !!(ceiling && ceiling.mixed),
      ceilingRated: !!(ceiling && ceiling.rated),
      ceilingShared: (ceiling && ceiling.shared) || 0,
      ceilingFound: ceiling ? ceiling.found : [],
      quoteLoose: !core.isFixedQuote(quotes.find((q) => q.id === quoteId))
    };
  }

  /** 交给成稿工具比对的限价：公告的数认得清（或多个包组同一个限价）、报价也是固定总价时才有，否则 0（不比）。 */
  function limitFor(core, library, quoteId, ceiling) {
    const quote = ((library && library.quotes) || []).find((q) => q.id === quoteId);
    return ceiling && core.isFixedQuote(quote) ? ceiling.amount || ceiling.shared : 0;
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

  function stepError(pitchCode, cause) {
    return Object.assign(new Error(pitchCode), {
      pitchCode, causeCode: String((cause && (cause.code || cause.pitchCode)) || ''), cause: cause || null
    });
  }

  /** 查到了、也收了费，但企查查没有给出正文。 */
  function noBodyError() {
    return Object.assign(stepError('detail_missing', null), { noBody: true });
  }

  function stopIfCancelled(isCancelled) {
    if (isCancelled && isCancelled()) throw Object.assign(new Error('cancelled'), { code: 'cancelled' });
  }

  /** 回复读不懂就重问一次；还不行就报哪一步没成，绝不带着空结果往下写稿。 */
  async function askUntil(ask, req, accept, pitchCode) {
    for (let i = 0; i < 2; i++) {
      let reply;
      try { reply = await ask(req); } catch (e) {
        if (e && e.code === 'cancelled') throw e;
        throw stepError(pitchCode, e);
      }
      const got = accept(reply);
      if (got) return got;
    }
    throw stepError(pitchCode, null);
  }

  async function runExtractionAndMatch({ text, filePath, combinedLib, existingMatrix, incremental, host, core, rc, leadsCore, locale, onProgress, isCancelled }) {
    const ask = makeAskFn(host, rc, isCancelled);
    const { chunks } = rc.chunkText(String(text || ''), core.extractBudget(locale), 300, rc.LIMITS.maxChunks);
    const parts = [];
    for (let i = 0; i < chunks.length; i++) {
      stopIfCancelled(isCancelled);
      if (onProgress) onProgress('extract', { i: i + 1, n: chunks.length });
      const req = core.extractRequest(filePath.split('/').pop() || filePath, chunks[i], i, chunks.length, locale);
      parts.push({ chunk: chunks[i], data: await askUntil(ask, req, core.parseJson, 'extract_failed') });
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
      matrix = Object.assign({}, existingMatrix && typeof existingMatrix === 'object' ? existingMatrix : {}, {
        version: 1,
        tenderPath: filePath,
        tenderer: (existingMatrix && existingMatrix.tenderer) || got.tenderer || '',
        project: (existingMatrix && existingMatrix.project) || got.project || '',
        items: got.items,
        updatedAt: new Date().toISOString()
      });
    }

    const toMatch = incremental
      ? matrix.items.filter((it) => !it.edited && (it.status === 'pending' || it.isNew))
      : matrix.items.filter((it) => !it.edited);

    // 漏答的条目只再问一次；还是漏就停下，绝不带着没对照的要求写稿
    const matchBatch = async (askFn, req, items) => {
      const left = () => items.filter((it) => req.ids.includes(it.id) && it.status === 'pending');
      items.forEach((it) => { if (req.ids.includes(it.id)) it.status = 'pending'; });
      for (let n = 0; n < 2; n++) {
        stopIfCancelled(isCancelled);
        const next = n ? core.matchRequests(combinedLib, left(), locale, new Date().toISOString().slice(0, 10))[0] : req;
        let reply;
        try { reply = await askFn(next); } catch (e) {
          if (e && e.code === 'cancelled') throw e;
          throw stepError('match_failed', e);
        }
        core.applyMatch(matrix.items, reply, combinedLib, next.ids);
        if (!left().length) return;
      }
      throw stepError('match_failed', null);
    };

    if (toMatch.length) {
      const today = new Date().toISOString().slice(0, 10);
      const reqs = core.matchRequests(combinedLib, toMatch, locale, today);
      for (let i = 0; i < reqs.length; i++) {
        stopIfCancelled(isCancelled);
        if (onProgress) onProgress('match', { i: i + 1, n: reqs.length });
        await matchBatch(ask, reqs[i], toMatch);
      }
    }

    return { matrix, addedCount, preservedEditedCount, newItems };
  }

  /** Capture file metadata + readable text fingerprint for an auto-generated draft (MF3). */
  async function captureDraftSignature(host, genRes, leadsCore) {
    if (!genRes || !genRes.path) return null;
    const files = await safeListFiles(host);
    const fileInfo = files.find((f) => f && ((genRes.fileId != null && String(f.id) === String(genRes.fileId)) || f.path === genRes.path)) || null;
    let content = null;
    try {
      if (host.files && typeof host.files.read === 'function') {
        const read = await host.files.read(genRes.path);
        if (read && typeof read.content === 'string') content = read.content;
      }
    } catch (e) { /* unreadable binary or unsupported in stub: size/updatedAt still protect us */ }
    return leadsCore.buildDraftSignature(genRes, fileInfo, content);
  }

  /** Authoritative check for whether the last auto-generated draft has been manually edited (MF3). */
  async function detectDraftManuallyEdited({ host, savedDraft, files, leadsCore }) {
    if (!savedDraft || (!savedDraft.path && !savedDraft.fileId)) return false;
    const list = Array.isArray(files) ? files : await safeListFiles(host);
    // Fast metadata check first (missing, size changed, or updatedAt changed)
    if (leadsCore.isDraftModified(savedDraft, list, null)) return true;
    // Content fingerprint check when contentHash was recorded
    if (savedDraft.contentHash && host && host.files && typeof host.files.read === 'function') {
      const hit = list.find((f) => f && ((savedDraft.fileId && String(f.id) === String(savedDraft.fileId)) || f.path === savedDraft.path));
      const targetPath = (hit && hit.path) || savedDraft.path;
      if (targetPath) {
        try {
          const read = await host.files.read(targetPath);
          if (read && typeof read.content === 'string') {
            return leadsCore.isDraftModified(savedDraft, list, read.content);
          }
        } catch (e) { /* fall back to metadata verdict */ }
      }
    }
    return false;
  }

  /**
   * Step 1 (optional when already in target project) + Steps 2-4 of 1-click autoPrepareBid.
   *
   * MF1: Persists a bounded (<2 KB, no fullText), account-scoped pending job and verifies persistence
   * BEFORE calling `ui.openWorkspace`. If storage fails even after cache pruning, aborts without navigating.
   * Never clears `pendingAutoBid` until archive + matrix save + draft generation succeed; on failure records
   * recoverable retry state.
   *
   * MF2: Loads persisted `matrix.get` first; if an existing matrix is present, performs an incremental merge
   * preserving every `it.edited === true` row and every formal-RFP requirement.
   */
  async function autoPrepareBid({
    lead,
    host,
    core,
    rc,
    leadsCore,
    prefs = {},
    locale = 'zh-CN',
    t,
    accountKey = '',
    currentProjectId = '',
    skipProjectCreate = false,
    stopAfterHandoff = false,
    priceShown = '',
    connectionRevision = '',
    onProgress,
    isCancelled
  }) {
    if (!lead || typeof lead !== 'object' || !lead.leadId) {
      throw new Error('lead with leadId is required');
    }
    const callTool = makeToolCaller(host, locale);
    const pendingKey = acctStorageKey(accountKey, 'pendingAutoBid');
    const cacheKey = acctStorageKey(accountKey, 'bidLeadSearchCache');
    let projectId = currentProjectId ? String(currentProjectId) : '';
    let projectCreated = false;
    const projectName = leadsCore.buildProjectName(lead, locale, t);
    let compactLead = leadsCore.buildPendingHandoffLead(lead);
    let noticePath = '';
    let noticeGone = false;
    let generatedDraftForRetry = null;
    let autoDraftForRetry = null;

    // Step 1: Idempotent project creation + verified bounded handoff + workspace open
    if (!skipProjectCreate) {
      if (onProgress) onProgress('createProject', { name: projectName });
      let created;
      try {
        created = await host.call('projects.create', {
          name: projectName,
          projectType: 'BLANK',
          clientRequestId: 'bid-lead:' + String(lead.leadId)
        });
      } catch (e) {
        throw e && e.code === 'permission_denied' ? stepError('click_again', e) : e;
      }
      projectId = String(created.projectId);
      projectCreated = !!created.created;

      await saveLeadMapping(host, compactLead, projectId, leadsCore, accountKey);
      if (String(currentProjectId || '') !== projectId) {
        const pendingRecord = {
          version: 1,
          accountKey: String(accountKey || ''),
          projectId,
          lead: compactLead,
          status: 'pending',
          priceShown: String(priceShown || '').slice(0, 80),
          connectionRevision: String(connectionRevision || '').slice(0, 200),
          attempts: 0,
          createdAt: Date.now(),
          updatedAt: Date.now()
        };
        await persistPendingOrAbort(host, pendingKey, cacheKey, pendingRecord);
        await host.call('ui.openWorkspace', { projectId });
        if (stopAfterHandoff) {
          return { handedOff: true, projectId, projectCreated };
        }
      }
    }

    try {
      // Step 2: 取公告正文并归档。取不到正文就停下，绝不只凭标题出稿；重试时先用已归档的正文，不再付费。
      if (onProgress) onProgress('archiveNotice', {});
      let detailedLead = Object.assign({}, lead);
      let noticeMd = '';
      let shortNotice = false;
      const lastTry = await readStorageJson(host, pendingKey, null);
      // 收过一次费的不再收：没有正文的直接说明，归档过的读归档（待办记录可能已被另一条标讯占用）
      const known = await leadMapping(host, accountKey, lead.leadId);
      if (known && known.noBody) {
        if (known.sourceUrl) compactLead = Object.assign({}, compactLead, { sourceUrl: known.sourceUrl });
        throw noBodyError();
      }
      const kept = (lastTry && String(lastTry.projectId || '') === String(projectId)
        && lastTry.lead && String(lastTry.lead.leadId || '') === String(lead.leadId) && lastTry.noticePath)
        || (known && String(known.projectId) === String(projectId) && known.noticePath) || '';
      if (kept) {
        try {
          noticeMd = String(((await host.files.read(kept)) || {}).content || '');
          if (noticeMd) noticePath = kept;
          shortNotice = !!(known && known.shortNotice);
        } catch (e) { /* 当作文件不见了 */ }
        // 重新读正文要再付一次费：先停下，让面板把价格显示出来，律师点了再读
        if (!noticePath) {
          noticeGone = true;
          await saveLeadMapping(host, compactLead, projectId, leadsCore, accountKey, { noticePath: '' });
          throw stepError('notice_gone', null);
        }
      }
      if (!noticePath) {
        let detail;
        try {
          detail = await host.services.request('bidLeads', 'detail', {
            leadId: String(lead.leadId), priceShown: String(priceShown || ''), connectionRevision: String(connectionRevision || '')
          });
        } catch (e) {
          if (e && ['price_not_shown', 'price_unavailable', 'cancelled'].includes(e.code)) throw e;
          throw stepError('detail_missing', e);
        }
        if (!detail) throw stepError('detail_missing', null);
        if (!leadsCore.hasNoticeBody(detail.fullText, detail.title || lead.title)) {
          // 有时正文就是「信息来源＋网址」，那个网址就是原公告
          const inBody = String(detail.fullText || '').match(/https:\/\/[^\s()<>"'（）【】，。；、]{1,2000}/i);
          const link = leadsCore.sanitizeHttpsUrl(detail.sourceUrl) || leadsCore.sanitizeHttpsUrl(inBody && inBody[0]);
          if (link) compactLead = Object.assign({}, compactLead, { sourceUrl: link });
          await saveLeadMapping(host, compactLead, projectId, leadsCore, accountKey, { noBody: true });
          throw noBodyError();
        }
        detailedLead = mergeLeadDetail(lead, detail);
        compactLead = leadsCore.buildPendingHandoffLead(detailedLead);
      }

      const safeSourceUrl = leadsCore.sanitizeHttpsUrl(detailedLead.sourceUrl);
      if (safeSourceUrl && projectId) {
        await saveLeadMapping(host, leadsCore.buildPendingHandoffLead(detailedLead), projectId, leadsCore, accountKey);
      }

      if (!noticePath) {
        noticeMd = leadsCore.formatAnnouncementMarkdown(detailedLead, locale, t);
        const archived = await callTool('notice.archive', {
          filename: leadsCore.noticeFilename(locale, t),
          content: noticeMd,
          reuseExisting: true
        });
        noticePath = archived.path;
        shortNotice = leadsCore.isShortNotice(detailedLead.fullText, detailedLead.title);
        await saveLeadMapping(host, compactLead, projectId, leadsCore, accountKey, { noticePath, shortNotice });
        if (lastTry) await saveStorageJson(host, pendingKey, Object.assign({}, lastTry, { lead: compactLead, noticePath }));
      }
      const bidTitle = leadsCore.cleanBidTitle(detailedLead.title);

      // Step 3: Load personal library + existing matrix (MF2!) + silently pull colleague shared library + extract & match
      if (onProgress) onProgress('loadLibrary', {});
      const libRes = await callTool('library.get', {});
      const library = core.normalizeLibrary(libRes.library);
      const sharedEntries = await tryFetchSharedEntries(host, detailedLead.title || detailedLead.industry || '');
      const combinedLib = core.withShared(library, sharedEntries);

      let existingMatrix = null;
      try {
        const existingRes = await callTool('matrix.get', {});
        if (existingRes && existingRes.matrix && Array.isArray(existingRes.matrix.items) && existingRes.matrix.items.length) {
          existingMatrix = existingRes.matrix;
        }
      } catch (e) { /* fresh project with no matrix yet */ }

      const hasExistingItems = !!(existingMatrix && existingMatrix.items.length > 0);
      let matrix = hasExistingItems
        ? Object.assign({}, existingMatrix)
        : { version: 1, tenderPath: noticePath, tenderer: detailedLead.buyer || '', project: bidTitle, items: [], updatedAt: new Date().toISOString() };
      const ran = await runExtractionAndMatch({
        text: noticeMd,
        filePath: noticePath,
        combinedLib,
        existingMatrix: hasExistingItems ? existingMatrix : null,
        incremental: hasExistingItems,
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
      if (!matrix.project) matrix.project = bidTitle;
      await callTool('matrix.save', { matrix });
      stopIfCancelled(isCancelled);

      // Step 4: Auto-select + remembered template/quote + generate outward Word draft (ZERO blocking popups!)
      if (onProgress) onProgress('generate', {});
      const files = await safeListFiles(host);
      const rec = core.recommend(combinedLib, matrix, detailedLead.title || matrix.project || '');
      const wordTemplate = resolveRememberedTemplate(prefs, 'docx', files);
      const quoteId = resolveQuoteId(prefs, library);
      const fallbackBuyer = leadsCore.defaultBuyer(locale, t);
      const client = (detailedLead.buyer || matrix.tenderer || detailedLead.title || fallbackBuyer).trim();
      const project = (bidTitle || matrix.project || projectName).trim();

      const externalCredentials = combinedLib.credentials.filter((c) => c.shared && rec.credentials.includes(c.id));
      const externalLawyers = combinedLib.lawyers.filter((l) => l.shared && rec.lawyers.includes(l.id));

      // B1: If a prior attempt already generated a DOCX before matrix.autoDraft save failed, reuse it without duplicating!
      const prevPending = await readStorageJson(host, pendingKey, null);
      const reusableDraft = prevPending && prevPending.generatedDraft && prevPending.generatedDraft.path
        && String(prevPending.projectId || '') === String(projectId)
        && prevPending.lead && String(prevPending.lead.leadId || '') === String(lead.leadId)
        && files.some((f) => f && ((prevPending.generatedDraft.fileId && String(f.id) === String(prevPending.generatedDraft.fileId)) || f.path === prevPending.generatedDraft.path))
        ? prevPending.generatedDraft
        : null;

      const ceiling = leadsCore.priceCeiling(noticeMd);
      let genRes;
      if (reusableDraft) {
        genRes = reusableDraft;
      } else {
        genRes = await callTool('generate', {
          kind: 'docx',
          template: wordTemplate,
          client,
          project,
          credentialIds: rec.credentials,
          lawyerIds: rec.lawyers,
          qualificationIds: rec.qualifications,
          serviceIds: rec.services,
          quoteId,
          quoteLimit: limitFor(core, library, quoteId, ceiling),
          outward: true,
          hideAmounts: false,
          includeMatrix: true,
          externalCredentials,
          externalLawyers
        });
      }
      generatedDraftForRetry = compactDraftRef(genRes);

      // B1: Persist untouched autoDraft signature inside matrix — failure MUST NOT be swallowed or clear pendingAutoBid!
      const autoDraft = (reusableDraft && prevPending.autoDraft)
        ? prevPending.autoDraft
        : await captureDraftSignature(host, genRes, leadsCore);
      autoDraftForRetry = autoDraft;
      if (autoDraft) matrix.autoDraft = autoDraft;
      matrix.draftReview = Object.assign(reviewOf(core, genRes, library, quoteId, ceiling), { shortNotice });
      await callTool('matrix.save', { matrix });

      const usedCloudIds = externalCredentials.concat(externalLawyers).map((x) => x.cloudId).filter(Boolean);
      if (!reusableDraft && usedCloudIds.length && host.lawfirm && typeof host.lawfirm.request === 'function') {
        try { await host.lawfirm.request('pitch.recordUse', { ids: usedCloudIds, label: project.slice(0, 200) }); } catch (e) { /* non-blocking */ }
      }

      // MF1 + B1: ONLY clear pendingAutoBid after archive, matrix save, draft generation AND autoDraft signature save all succeeded!
      await saveStorageJson(host, pendingKey, null);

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
        autoDraft,
        recommendation: rec,
        templateUsed: wordTemplate,
        quoteId,
        generated: Object.assign({ kind: 'docx', outward: true, auto: true }, genRes),
        opened,
        summary
      };
    } catch (err) {
      // MF1 + B1: Preserve recoverable pending state (including already-generated draft ref if signature save failed)
      if (projectId) {
        const prev = await readStorageJson(host, pendingKey, null);
        const attempts = (prev && typeof prev.attempts === 'number' ? prev.attempts : 0) + 1;
        const failedRecord = {
          version: 1,
          accountKey: String(accountKey || ''),
          projectId,
          lead: compactLead,
          status: 'failed',
          attempts,
          lastError: String((err && err.message) || err || 'failed').slice(0, 200),
          code: String((err && err.code) || '').slice(0, 60),
          pitchCode: String((err && err.pitchCode) || '').slice(0, 60),
          causeCode: String((err && err.causeCode) || '').slice(0, 60),
          noBody: !!(err && err.noBody),
          detail: String((err && err.detail) || '').slice(0, 200),
          createdAt: (prev && prev.createdAt) || Date.now(),
          updatedAt: Date.now()
        };
        const keptNotice = noticeGone ? '' : noticePath || (prev && prev.lead && String(prev.lead.leadId) === String(lead.leadId) && prev.noticePath) || '';
        if (keptNotice) failedRecord.noticePath = keptNotice;
        // 待办记录只有一条，可能是另一个项目留下的：稿子记录只在同一个项目里接着用
        const sameProject = prev && String(prev.projectId || '') === String(projectId);
        if (generatedDraftForRetry) failedRecord.generatedDraft = generatedDraftForRetry;
        else if (sameProject && prev.generatedDraft) failedRecord.generatedDraft = prev.generatedDraft;
        if (autoDraftForRetry) failedRecord.autoDraft = autoDraftForRetry;
        else if (sameProject && prev.autoDraft) failedRecord.autoDraft = prev.autoDraft;
        await saveStorageJson(host, pendingKey, failedRecord);
      }
      throw err;
    }
  }

  /**
   * Two-stage dropped official RFP handler:
   * reads dropped PDF/DOCX, incrementally merges requirements while preserving ALL lawyer-edited rows,
   * re-matches only unedited pending/new items, and generates a new non-overwriting draft when the prior
   * auto-generated draft has NOT been manually modified (MF3).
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
    t,
    draftManuallyEdited = false,
    existingGeneratedDraft = null,
    existingAutoDraft = null,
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
    // 公告里查到的价格原文与正式文件一起看：两边不一致时都列出来，不比
    const before = (existingMatrix && existingMatrix.draftReview) || {};
    const ceiling = leadsCore.priceCeiling((before.ceilingFound || []).concat(String(text || '')).join('\n'));
    if (ceiling && before.ceilingMixed) {
      // 公告只写了预算、招标文件才写限价的，用招标文件的；公告写过限价的，两边要是同一个数
      const agreed = before.ceilingShared ? ceiling.same === before.ceilingShared : before.ceilingKind === 'budget' && !before.ceilingRated;
      Object.assign(ceiling, { amount: 0, unsure: true, mixed: true, rated: ceiling.rated || !!before.ceilingRated, shared: agreed ? ceiling.same : 0 });
    }
    let autoDraft = merged.matrix.autoDraft || null;
    if (!draftManuallyEdited) {
      if (onProgress) onProgress('generate', {});
      const files = await safeListFiles(host);
      const canReuse = existingGeneratedDraft && existingGeneratedDraft.path
        && files.some((f) => f && ((existingGeneratedDraft.fileId && String(f.id) === String(existingGeneratedDraft.fileId)) || f.path === existingGeneratedDraft.path));
      if (canReuse) {
        regenerated = Object.assign({ kind: 'docx', outward: true, auto: true }, existingGeneratedDraft);
      } else {
        const rec = core.recommend(combinedLib, merged.matrix, project || merged.matrix.project || '');
        const wordTemplate = resolveRememberedTemplate(prefs, 'docx', files);
        const quoteId = resolveQuoteId(prefs, normLib);
        const externalCredentials = combinedLib.credentials.filter((c) => c.shared && rec.credentials.includes(c.id));
        const externalLawyers = combinedLib.lawyers.filter((l) => l.shared && rec.lawyers.includes(l.id));
        const fallbackBuyer = leadsCore.defaultBuyer(locale, t);
        // ConflictPolicy.RENAME inside PitchTools guarantees existing drafts are NEVER overwritten!
        regenerated = Object.assign({ kind: 'docx', outward: true, auto: true }, await callTool('generate', {
          kind: 'docx',
          template: wordTemplate,
          client: (client || merged.matrix.tenderer || fallbackBuyer).trim(),
          project: leadsCore.cleanBidTitle(project || merged.matrix.project || ''),
          credentialIds: rec.credentials,
          lawyerIds: rec.lawyers,
          qualificationIds: rec.qualifications,
          serviceIds: rec.services,
          quoteId,
          quoteLimit: limitFor(core, normLib, quoteId, ceiling),
          outward: true,
          hideAmounts: false,
          includeMatrix: true,
          externalCredentials,
          externalLawyers
        }));
      }
      autoDraft = (canReuse && existingAutoDraft)
        ? existingAutoDraft
        : await captureDraftSignature(host, regenerated, leadsCore);
      merged.matrix.draftReview = reviewOf(core, regenerated, normLib, resolveQuoteId(prefs, normLib), ceiling);
      if (autoDraft) {
        merged.matrix.autoDraft = autoDraft;
        // B1: Persistence failure on dropped-RFP signature MUST propagate with recoverable draft ref!
        try {
          await callTool('matrix.save', { matrix: merged.matrix });
        } catch (saveErr) {
          saveErr.generatedDraft = compactDraftRef(regenerated);
          saveErr.autoDraft = autoDraft;
          throw saveErr;
        }
      }
    }

    return {
      matrix: merged.matrix,
      autoDraft,
      addedCount: merged.addedCount,
      preservedEditedCount: merged.preservedEditedCount,
      newItems: merged.newItems,
      summary: core.summary(merged.matrix.items),
      regenerated,
      needsManualUpdateOffer: draftManuallyEdited
    };
  }

  function compactDraftRef(genRes) {
    if (!genRes || typeof genRes !== 'object') return null;
    return {
      path: String(genRes.path || '').slice(0, 260),
      fileId: genRes.fileId != null ? String(genRes.fileId).slice(0, 64) : '',
      size: Number(genRes.size || 0) || 0,
      leaks: Array.isArray(genRes.leaks) ? genRes.leaks.slice(0, 20) : [],
      missingAliases: Array.isArray(genRes.missingAliases) ? genRes.missingAliases.slice(0, 20) : [],
      missing: Array.isArray(genRes.missing) ? genRes.missing.slice(0, 20) : [],
      quote: genRes.quote || null
    };
  }

  function mergeLeadDetail(base, detail) {
    const out = Object.assign({}, base);
    ['leadId', 'title', 'buyer', 'agency', 'region', 'industry', 'budget', 'budgetUnit', 'publishDate', 'deadline',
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
      if (!host.storage || typeof host.storage.set !== 'function') return false;
      await host.storage.set(key, value);
      return true;
    } catch (e) {
      return false;
    }
  }

  async function saveStorageJsonStrict(host, key, value) {
    if (!host.storage || typeof host.storage.set !== 'function') {
      throw Object.assign(new Error('pending_persist_failed'), { code: 'pending_persist_failed' });
    }
    await host.storage.set(key, value);
  }

  async function persistPendingOrAbort(host, pendingKey, cacheKey, pendingRecord) {
    try {
      await saveStorageJsonStrict(host, pendingKey, pendingRecord);
      return;
    } catch (firstErr) {
      // Free search cache space and retry once before aborting navigation.
      await saveStorageJson(host, cacheKey, null);
      try {
        await saveStorageJsonStrict(host, pendingKey, pendingRecord);
        return;
      } catch (secondErr) {
        throw Object.assign(new Error('pending_persist_failed'), {
          code: 'pending_persist_failed',
          cause: secondErr || firstErr
        });
      }
    }
  }

  async function leadMapping(host, accountKey, leadId) {
    const map = await readStorageJson(host, acctStorageKey(accountKey, 'bidLeadProjects'), {});
    const hit = map && typeof map === 'object' ? map[String(leadId)] : null;
    return hit && typeof hit === 'object' ? hit : null;
  }

  /** paid：{ noBody } 查过没有正文；{ noticePath } 正文已归档在哪。两样都用来避免同一条再收费。 */
  async function saveLeadMapping(host, lead, projectId, leadsCore, accountKey, paid) {
    const mapKey = acctStorageKey(accountKey, 'bidLeadProjects');
    const map = await readStorageJson(host, mapKey, {});
    const next = Object.assign({}, map && typeof map === 'object' ? map : {});
    const old = next[String(lead.leadId)] || {};
    const kept = Object.assign({
      noBody: !!old.noBody,
      shortNotice: !!old.shortNotice,
      noticePath: (String(old.projectId) === String(projectId) && old.noticePath) || ''
    }, paid);
    next[String(lead.leadId)] = {
      projectId: String(projectId),
      title: String(lead.title || '').slice(0, 120),
      sourceUrl: leadsCore.sanitizeHttpsUrl(lead.sourceUrl) || leadsCore.sanitizeHttpsUrl(old.sourceUrl),
      createdAt: new Date().toISOString()
    };
    if (kept.noBody) next[String(lead.leadId)].noBody = true;
    if (kept.shortNotice) next[String(lead.leadId)].shortNotice = true;
    if (kept.noticePath) next[String(lead.leadId)].noticePath = String(kept.noticePath).slice(0, 260);
    const keys = Object.keys(next);
    if (keys.length > 60) {
      keys.sort((a, b) => String(next[a].createdAt || '').localeCompare(String(next[b].createdAt || '')));
      keys.slice(0, keys.length - 60).forEach((k) => delete next[k]);
    }
    await saveStorageJson(host, mapKey, next);
  }

  return {
    acctStorageKey,
    autoPrepareBid,
    handleDroppedRfp,
    captureDraftSignature,
    detectDraftManuallyEdited,
    resolveRememberedTemplate,
    resolveQuoteId,
    readStorageJson,
    saveStorageJson,
    saveStorageJsonStrict,
    saveLeadMapping
  };
});
