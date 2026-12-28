// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Pure bid-lead logic: practice-area profile inference (zero real client names), lead match ranking,
// 15-min local search cache, announcement Markdown formatting, HTTPS-only URL guard, dropped RFP detection,
// and incremental compliance matrix merging preserving lawyer-edited rows.
(function (root, factory) {
  const api = factory();
  if (typeof module === 'object' && module.exports) module.exports = api;
  else root.AWD_LEADS_CORE = api;
})(typeof self !== 'undefined' ? self : this, function () {
  'use strict';

  const DEFAULT_TTL_MS = 15 * 60 * 1000;
  const DEFAULT_LEGAL_KEYWORDS_ZH = ['法律顾问', '法律服务'];
  const DEFAULT_LEGAL_KEYWORDS_EN = ['legal counsel', 'legal services'];
  const DEFAULT_INFO_TYPES_ZH = ['招标公告'];

  function str(v) { return v == null ? '' : String(v).trim(); }

  function splitTerms(v, max) {
    const out = [];
    const seen = new Set();
    const push = (raw) => {
      const s = str(raw);
      if (!s || s.length > 40) return;
      const k = s.toLowerCase();
      if (seen.has(k)) return;
      seen.add(k);
      out.push(s);
    };
    if (Array.isArray(v)) v.forEach(push);
    else str(v).split(/[，,、;；\s]+/).forEach(push);
    return max ? out.slice(0, max) : out;
  }

  function bigrams(text) {
    const s = str(text).toLowerCase().replace(/[\s，,。.;；:：、（）()【】\[\]\-]+/g, '');
    const set = new Set();
    for (let i = 0; i < s.length - 1; i++) set.add(s.slice(i, i + 2));
    return set;
  }

  function overlapCount(grams, text) {
    if (!grams.size) return 0;
    const g = bigrams(text);
    let n = 0;
    g.forEach((x) => { if (grams.has(x)) n++; });
    return n;
  }

  // Strictly HTTPS only, no credentials/userinfo (matches host ui.openUrl policy).
  function sanitizeHttpsUrl(raw) {
    const s = str(raw);
    if (!s || s.length > 2048) return '';
    let u;
    try { u = new URL(s); } catch (e) { return ''; }
    if (u.protocol !== 'https:') return '';
    if (u.username || u.password) return '';
    if (!u.hostname) return '';
    return u.href;
  }

  /**
   * Infer default search profile from the firm's library practice areas/tags or Law Firm Management overview.
   * PRIVACY INVARIANT: NEVER reads or emits real client names (`client` / `clientName`).
   */
  function inferSearchProfile(library, lawfirmOverview, savedPrefs, locale) {
    const isZh = !str(locale) || /^zh/i.test(str(locale));
    const prefs = savedPrefs && typeof savedPrefs === 'object' ? savedPrefs : {};
    const counts = new Map();
    const bump = (term, weight) => {
      const clean = str(term).replace(/[（(][^）)]*[）)]/g, '').trim();
      if (!clean || clean.length < 2 || clean.length > 24) return;
      counts.set(clean, (counts.get(clean) || 0) + weight);
    };

    const lib = library && typeof library === 'object' ? library : {};
    (Array.isArray(lib.credentials) ? lib.credentials : []).forEach((c) => {
      if (!c || typeof c !== 'object') return;
      bump(c.area, 3);
      splitTerms(c.tags, 8).forEach((tag) => bump(tag, 2));
    });
    (Array.isArray(lib.lawyers) ? lib.lawyers : []).forEach((l) => {
      if (!l || typeof l !== 'object') return;
      splitTerms(l.areas, 8).forEach((area) => bump(area, 2));
    });
    (Array.isArray(lib.services) ? lib.services : []).forEach((s) => {
      if (!s || typeof s !== 'object') return;
      bump(s.area, 2);
    });

    if (counts.size === 0 && lawfirmOverview && typeof lawfirmOverview === 'object') {
      const intakes = lawfirmOverview.allIntakes || lawfirmOverview.intakes || [];
      if (Array.isArray(intakes)) {
        intakes.forEach((m) => {
          if (!m || typeof m !== 'object') return;
          bump(m.practiceAreaLabel || m.practiceArea, 2);
        });
      }
    }

    const inferredAreas = Array.from(counts.entries())
      .sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0]))
      .slice(0, 3)
      .map(([k]) => k);

    const baseLegal = isZh ? DEFAULT_LEGAL_KEYWORDS_ZH : DEFAULT_LEGAL_KEYWORDS_EN;
    const autoKeywords = inferredAreas.length
      ? Array.from(new Set([baseLegal[0]].concat(inferredAreas))).slice(0, 4)
      : baseLegal.slice();

    const savedKeywords = splitTerms(prefs.keywords, 10);
    const savedRegions = splitTerms(prefs.regions, 10);
    const budgetMin = prefs.budgetMin != null && prefs.budgetMin !== '' && Number.isFinite(Number(prefs.budgetMin)) && Number(prefs.budgetMin) >= 0
      ? Number(prefs.budgetMin) : null;
    const budgetMax = prefs.budgetMax != null && prefs.budgetMax !== '' && Number.isFinite(Number(prefs.budgetMax)) && Number(prefs.budgetMax) >= 0
      ? Number(prefs.budgetMax) : null;
    const infoTypes = splitTerms(prefs.infoTypes, 5);

    return {
      keywords: savedKeywords.length ? savedKeywords : autoKeywords,
      inferredKeywords: autoKeywords,
      regions: savedRegions,
      budgetMin,
      budgetMax,
      infoTypes: infoTypes.length ? infoTypes : (isZh ? DEFAULT_INFO_TYPES_ZH.slice() : []),
      inferredFromLibrary: inferredAreas.length > 0
    };
  }

  function parseYuan(raw) {
    const s = str(raw).replace(/[,，\s]/g, '');
    if (!s) return null;
    const m = s.match(/(\d+(?:\.\d+)?)\s*(亿元|亿|万元|万|元)?/);
    if (!m) return null;
    const val = Number(m[1]);
    if (!Number.isFinite(val) || val < 0) return null;
    const unit = m[2] || '元';
    if (unit === '亿' || unit === '亿元') return val * 100000000;
    if (unit === '万' || unit === '万元') return val * 10000;
    return val;
  }

  function parseDateMs(raw) {
    const s = str(raw);
    if (!s) return null;
    const normalized = s.replace(/[年/.]/g, '-').replace(/月/g, '-').replace(/日/g, '').replace(/\s+/, 'T');
    const ms = Date.parse(normalized);
    return Number.isFinite(ms) ? ms : null;
  }

  /**
   * Score a single LeadRecord against the firm's local library (never touches real client names).
   */
  function scoreLead(lead, library, nowMs) {
    const now = typeof nowMs === 'number' ? nowMs : Date.now();
    const l = lead && typeof lead === 'object' ? lead : {};
    const lib = library && typeof library === 'object' ? library : {};
    const leadText = [l.title, l.industry, l.summary, l.announcementType, l.buyer].filter(Boolean).join(' ');
    const leadGrams = bigrams(leadText);

    let libraryScore = 0;
    const matchedTerms = [];
    const seenTerm = new Set();
    const recordTerm = (term) => {
      const s = str(term);
      if (s && !seenTerm.has(s) && matchedTerms.length < 3) { seenTerm.add(s); matchedTerms.push(s); }
    };

    const creds = Array.isArray(lib.credentials) ? lib.credentials : [];
    creds.forEach((c) => {
      if (!c) return;
      const area = str(c.area);
      const tags = splitTerms(c.tags, 8);
      if (area && leadText.includes(area)) { libraryScore += 28; recordTerm(area); }
      tags.forEach((tag) => { if (tag.length >= 2 && leadText.includes(tag)) { libraryScore += 18; recordTerm(tag); } });
      const titleOverlap = overlapCount(leadGrams, [c.title, c.area, c.role].join(' '));
      libraryScore += Math.min(20, titleOverlap * 2);
    });

    const lawyers = Array.isArray(lib.lawyers) ? lib.lawyers : [];
    lawyers.forEach((lw) => {
      if (!lw) return;
      splitTerms(lw.areas, 8).forEach((area) => {
        if (area.length >= 2 && leadText.includes(area)) { libraryScore += 14; recordTerm(area); }
      });
    });

    const services = Array.isArray(lib.services) ? lib.services : [];
    services.forEach((sv) => {
      if (!sv) return;
      if (str(sv.area) && leadText.includes(str(sv.area))) { libraryScore += 16; recordTerm(sv.area); }
      libraryScore += Math.min(12, overlapCount(leadGrams, sv.title));
    });

    // Cap library contribution cleanly
    let score = Math.min(70, libraryScore);

    // Legal-service topical signal
    if (/法律|律所|常年顾问|合规|诉讼|仲裁|尽职调查|legal|counsel|law firm/i.test(leadText)) {
      score += 15;
    }

    // Budget clarity & size bonus (up to +10)
    const yuan = parseYuan(l.budget);
    if (yuan != null && yuan > 0) {
      if (yuan >= 500000) score += 10;
      else if (yuan >= 100000) score += 6;
      else score += 3;
    }

    // Deadline freshness: open & upcoming gets +5..+10; expired gets penalized heavily (-35)
    let daysLeft = null;
    let expired = false;
    const dlMs = parseDateMs(l.deadline);
    if (dlMs != null) {
      daysLeft = Math.ceil((dlMs - now) / (24 * 60 * 60 * 1000));
      if (daysLeft < 0) {
        expired = true;
        score = Math.max(0, score - 35);
      } else if (daysLeft <= 14) {
        score += 10;
      } else if (daysLeft <= 45) {
        score += 6;
      } else {
        score += 3;
      }
    }

    score = Math.max(0, Math.min(100, Math.round(score)));
    const matchLevel = expired ? 'low' : score >= 55 ? 'high' : score >= 28 ? 'medium' : 'low';
    return { lead: l, score, matchLevel, matchedTerms, daysLeft, expired };
  }

  function rankLeads(leads, library, nowMs) {
    const arr = Array.isArray(leads) ? leads : [];
    return arr
      .map((lead, idx) => Object.assign({ idx }, scoreLead(lead, library, nowMs)))
      .sort((a, b) => {
        if (a.expired !== b.expired) return a.expired ? 1 : -1;
        if (b.score !== a.score) return b.score - a.score;
        const aDl = a.daysLeft == null ? 9999 : a.daysLeft;
        const bDl = b.daysLeft == null ? 9999 : b.daysLeft;
        if (aDl !== bDl) return aDl - bDl;
        return a.idx - b.idx;
      })
      .map(({ idx, ...rest }) => rest);
  }

  function buildProjectName(lead, locale) {
    const isZh = !str(locale) || /^zh/i.test(str(locale));
    const l = lead && typeof lead === 'object' ? lead : {};
    const clean = (s) => str(s).replace(/[\\/:*?"<>|\u0000-\u001f]/g, ' ').replace(/\s+/g, ' ').trim();
    const buyer = clean(l.buyer).replace(/(股份有限公司|有限责任公司|集团有限公司|有限公司)$/u, '').slice(0, 18);
    const title = clean(l.title).slice(0, 40);
    const prefix = isZh ? '投标-' : 'Bid - ';
    let body = '';
    if (buyer && title && !title.startsWith(buyer)) body = buyer + '-' + title;
    else body = title || buyer || (isZh ? '新标讯' : 'New tender');
    return (prefix + body).slice(0, 80);
  }

  function formatAnnouncementMarkdown(lead, locale) {
    const isZh = !str(locale) || /^zh/i.test(str(locale));
    const l = lead && typeof lead === 'object' ? lead : {};
    const safeUrl = sanitizeHttpsUrl(l.sourceUrl);
    const lines = ['# ' + (str(l.title) || (isZh ? '招标公告' : 'Tender Announcement')), ''];
    const row = (zhLabel, enLabel, val) => {
      if (str(val)) lines.push('- **' + (isZh ? zhLabel : enLabel) + '**：' + str(val));
    };
    row('标讯编号', 'Lead ID', l.leadId);
    row('招标人', 'Buyer', l.buyer);
    row('代理机构', 'Agency', l.agency);
    row('地区', 'Region', l.region);
    row('行业', 'Industry', l.industry);
    row('预算金额', 'Budget', l.budget);
    row('公告类型', 'Announcement type', l.announcementType);
    row('发布时间', 'Published', l.publishDate);
    row('投标截止时间', 'Deadline', l.deadline);
    if (safeUrl) row('原公告链接', 'Source URL', safeUrl);
    lines.push('');

    const body = str(l.fullText) || str(l.summary);
    if (body) {
      lines.push(isZh ? '## 公告正文' : '## Announcement Body', '', body, '');
    }

    const atts = Array.isArray(l.attachments) ? l.attachments.filter((a) => a && sanitizeHttpsUrl(a.url)) : [];
    if (atts.length) {
      lines.push(isZh ? '## 附件链接' : '## Attachments', '');
      atts.forEach((a) => lines.push('- [' + (str(a.name) || sanitizeHttpsUrl(a.url)) + '](' + sanitizeHttpsUrl(a.url) + ')'));
      lines.push('');
    }
    return lines.join('\n');
  }

  /**
   * Short-lived search cache (default 15 minutes) to prevent re-querying QCC on tab switches.
   */
  function createLeadCache(ttlMs, initialEntries) {
    const ttl = typeof ttlMs === 'number' && ttlMs > 0 ? ttlMs : DEFAULT_TTL_MS;
    const map = new Map();
    if (initialEntries && typeof initialEntries === 'object') {
      Object.entries(initialEntries).forEach(([k, v]) => {
        if (v && typeof v === 'object' && typeof v.at === 'number') map.set(k, v);
      });
    }
    function keyOf(query) {
      const q = query && typeof query === 'object' ? query : {};
      return JSON.stringify({
        keywords: splitTerms(q.keywords, 10),
        regions: splitTerms(q.regions, 20),
        infoTypes: splitTerms(q.infoTypes, 10),
        budgetMin: q.budgetMin == null ? null : Number(q.budgetMin),
        budgetMax: q.budgetMax == null ? null : Number(q.budgetMax),
        beginDate: str(q.beginDate),
        endDate: str(q.endDate)
      });
    }
    function get(query, nowMs) {
      const now = typeof nowMs === 'number' ? nowMs : Date.now();
      const k = keyOf(query);
      const hit = map.get(k);
      if (!hit) return null;
      if (now - hit.at > ttl) { map.delete(k); return null; }
      return hit.value;
    }
    function set(query, value, nowMs) {
      const now = typeof nowMs === 'number' ? nowMs : Date.now();
      const k = keyOf(query);
      map.set(k, { at: now, value });
      // Bound cache size cleanly (max 12 recent queries)
      while (map.size > 12) {
        const oldest = map.keys().next().value;
        map.delete(oldest);
      }
    }
    function snapshot(nowMs) {
      const now = typeof nowMs === 'number' ? nowMs : Date.now();
      const out = {};
      map.forEach((v, k) => { if (now - v.at <= ttl) out[k] = v; });
      return out;
    }
    function clear() { map.clear(); }
    return { keyOf, get, set, snapshot, clear };
  }

  /**
   * Detect newly dropped official RFP files (.pdf / .docx / .doc) outside generated/template folders
   * and ignoring the archived announcement markdown.
   */
  const GENERATED_OR_TEMPLATE_DIR = /^(投标材料|投标模板|投标库导出|Pitch materials|Pitch templates|Pitch library exports)\//i;
  const NOTICE_FILE = /^(01-招标公告|01-tender-notice)(\s*\(\d+\))?\.md$/i;
  const RFP_EXT = /\.(pdf|docx?)$/i;

  function isCandidateRfpFile(path) {
    const p = str(path).replace(/^\/+/, '');
    if (!p || !RFP_EXT.test(p)) return false;
    if (GENERATED_OR_TEMPLATE_DIR.test(p)) return false;
    const base = p.split('/').pop() || '';
    if (NOTICE_FILE.test(base)) return false;
    return true;
  }

  function detectNewTenderFiles(files, knownPaths, currentTenderPath) {
    const known = new Set(Array.from(knownPaths || []).map((p) => str(p)));
    const cur = str(currentTenderPath);
    return (Array.isArray(files) ? files : []).filter((f) => {
      const p = str(f && f.path);
      return p && p !== cur && !known.has(p) && isCandidateRfpFile(p);
    });
  }

  function normReqKey(kind, text) {
    return str(kind) + ':' + str(text).replace(/[\s，,。.;；:：、（）()]/g, '').toLowerCase();
  }

  /**
   * Incrementally merge newly extracted requirements from a dropped official RFP into an existing matrix.
   * INVARIANT: Every lawyer-edited row (`it.edited === true`) is strictly preserved verbatim!
   */
  function mergeIncrementalMatrix(existingMatrix, extractedGot, newPath) {
    const base = existingMatrix && typeof existingMatrix === 'object' ? existingMatrix : { version: 1, items: [] };
    const existingItems = Array.isArray(base.items) ? base.items.map((it) => Object.assign({}, it)) : [];
    const incomingItems = extractedGot && Array.isArray(extractedGot.items) ? extractedGot.items : [];

    const existingByKey = new Map();
    existingItems.forEach((it) => existingByKey.set(normReqKey(it.kind, it.text), it));

    const usedIds = new Set(existingItems.map((it) => it.id));
    let seq = existingItems.length + 1;
    const nextId = () => { while (usedIds.has('r' + seq)) seq++; const id = 'r' + seq; usedIds.add(id); return id; };

    const merged = existingItems.slice();
    const newItems = [];
    let preservedEditedCount = 0;

    existingItems.forEach((it) => { if (it.edited) preservedEditedCount++; });

    incomingItems.forEach((inc) => {
      if (!inc || !inc.text) return;
      const key = normReqKey(inc.kind, inc.text);
      const hit = existingByKey.get(key);
      if (hit) {
        // Strictly preserve lawyer-edited rows verbatim; only upgrade unedited source/score if missing.
        if (!hit.edited) {
          if (inc.source && !hit.source) hit.source = inc.source;
          if (inc.score && !hit.score) hit.score = inc.score;
        }
        return;
      }
      const added = Object.assign({}, inc, {
        id: nextId(),
        status: 'pending',
        evidence: [],
        note: '',
        gap: '',
        edited: false,
        isNew: true
      });
      merged.push(added);
      newItems.push(added);
      existingByKey.set(key, added);
    });

    const matrix = Object.assign({}, base, {
      version: 1,
      tenderPath: str(newPath) || str(base.tenderPath),
      tenderer: str(base.tenderer) || str(extractedGot && extractedGot.tenderer),
      project: str(base.project) || str(extractedGot && extractedGot.project),
      items: merged,
      updatedAt: new Date().toISOString()
    });

    return { matrix, addedCount: newItems.length, preservedEditedCount, newItems };
  }

  return {
    DEFAULT_TTL_MS,
    splitTerms,
    sanitizeHttpsUrl,
    inferSearchProfile,
    parseYuan,
    scoreLead,
    rankLeads,
    buildProjectName,
    formatAnnouncementMarkdown,
    createLeadCache,
    isCandidateRfpFile,
    detectNewTenderFiles,
    mergeIncrementalMatrix
  };
});
