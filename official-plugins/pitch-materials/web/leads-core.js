// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Pure bid-lead logic: controlled-taxonomy practice-area profile inference (sanitized against client/matter names),
// lead match ranking, full-key & connection-scoped search cache, 20-locale tokenized project naming & announcement
// formatting, HTTPS-only URL guard, bounded navigation handoff, draft modification fingerprinting,
// dropped RFP detection, and incremental compliance matrix merging preserving lawyer-edited rows.
(function (root, factory) {
  let bundledL10n = (root && root.AWD_PITCH_L10N) || null;
  if (!bundledL10n && typeof require === 'function') {
    try {
      const vm = require('node:vm');
      const fs = require('node:fs');
      const path = require('node:path');
      const src = fs.readFileSync(path.join(__dirname, 'panel-l10n.js'), 'utf8');
      const box = {};
      box.window = box;
      box.self = box;
      vm.runInNewContext(src, box);
      if (box.AWD_PITCH_L10N) bundledL10n = box.AWD_PITCH_L10N;
    } catch (e) { /* optional */ }
  }
  const api = factory(bundledL10n);
  if (typeof module === 'object' && module.exports) module.exports = api;
  else root.AWD_LEADS_CORE = api;
})(typeof self !== 'undefined' ? self : this, function (BUNDLED_L10N) {
  'use strict';

  const DEFAULT_TTL_MS = 15 * 60 * 1000;
  const MAX_CACHE_ENTRIES = 6;
  const MAX_PERSISTED_CACHE_ENTRIES = 4;
  const MAX_CACHED_LEADS = 30;
  const DEFAULT_LEGAL_KEYWORDS_ZH = ['法律顾问', '法律服务'];
  const DEFAULT_LEGAL_KEYWORDS_ZH_HANT = ['法律顧問', '法律服務'];
  const DEFAULT_LEGAL_KEYWORDS_EN = ['legal counsel', 'legal services'];
  const DEFAULT_INFO_TYPES_ZH = ['招标公告'];
  const DEFAULT_INFO_TYPES_ZH_HANT = ['招標公告'];
  // Phase 0B live QCC: default active opportunities filter avoids mixing in deadline-less 预告 notices.
  const DEFAULT_ACTIVE_BID_STATUSES = ['招标', '招标变更', '澄清答疑'];

  // Controlled practice-area taxonomy: automatic outbound QCC keyword inference ONLY emits entries from
  // this fixed legal vocabulary (never arbitrary free-text copied from credentials/tags/areas).
  // Supports zh (Simplified), zhHant (Traditional for zh-TW/zh-HK), and en; mainland QCC queries map zhHant -> zh transparently.
  const CONTROLLED_LEGAL_TAXONOMY = [
    { zh: '常年法律顾问', zhHant: '常年法律顧問', en: 'legal counsel', aliases: ['常年法律顾问', '常年法律顧問', '常年顾问', '常年顧問', '法律顾问', '法律顧問', 'general counsel', 'legal counsel', 'retainer'] },
    { zh: '法律服务', zhHant: '法律服務', en: 'legal services', aliases: ['法律服务', '法律服務', '综合法律', '綜合法律', 'legal service', 'legal services'] },
    { zh: '国企合规', zhHant: '國企合規', en: 'state-owned compliance', aliases: ['国企合规', '國企合規', '国有企业', '國有企業', '国企', '國企', '国资', '國資', '城投', 'soe', 'state-owned'] },
    { zh: '合规管理', zhHant: '合規管理', en: 'compliance', aliases: ['合规管理', '合規管理', '合规体系', '合規體系', '企业合规', '企業合規', '合规', '合規', 'compliance', 'regulatory'] },
    { zh: '建设工程', zhHant: '建設工程', en: 'construction', aliases: ['建设工程', '建設工程', '建筑工程', '建築工程', '工程总承包', '工程總承包', 'epc', 'construction', 'infrastructure'] },
    { zh: '房地产', zhHant: '房地產', en: 'real estate', aliases: ['房地产', '房地產', '不动产', '不動產', '土地', '城市更新', 'real estate', 'property'] },
    { zh: '公司治理', zhHant: '公司治理', en: 'corporate governance', aliases: ['公司治理', '公司法', '公司业务', '公司業務', '股权架构', '股權架構', 'corporate', 'governance'] },
    { zh: '并购重组', zhHant: '併購重組', en: 'M&A', aliases: ['并购重组', '併購重組', '兼并收购', '兼併收購', '资产重组', '資產重組', '收并购', '收併購', '并购', '併購', 'm&a', 'merger', 'acquisition'] },
    { zh: '投融资', zhHant: '投融資', en: 'investment and financing', aliases: ['投融资', '投融資', '私募股权', '私募股權', '风险投资', '風險投資', '基金', 'pe', 'vc', 'investment', 'financing'] },
    { zh: '资本市场', zhHant: '資本市場', en: 'capital markets', aliases: ['资本市场', '資本市場', '证券发行', '證券發行', '上市', 'ipo', '债券发行', '債券發行', '发债', '發債', 'capital market', 'securities'] },
    { zh: '金融资管', zhHant: '金融資管', en: 'banking and finance', aliases: ['金融资管', '金融資管', '银行金融', '銀行金融', '资产管理', '資產管理', '信托', '信託', '保险', '保險', '金融', 'banking', 'finance', 'asset management'] },
    { zh: '争议解决', zhHant: '爭議解決', en: 'dispute resolution', aliases: ['争议解决', '爭議解決', '民商事诉讼', '民商事訴訟', '商事仲裁', '诉讼', '訴訟', '仲裁', 'litigation', 'arbitration', 'dispute'] },
    { zh: '知识产权', zhHant: '智慧財產權', en: 'intellectual property', aliases: ['知识产权', '智慧財產權', '知識產權', '专利', '專利', '商标', '商標', '著作权', '著作權', '商业秘密', '商業秘密', 'intellectual property', 'patent', 'trademark'] },
    { zh: '劳动用工', zhHant: '勞動用工', en: 'employment', aliases: ['劳动用工', '勞動用工', '劳动人事', '勞動人事', '劳动争议', '勞動爭議', '劳动合规', '勞動合規', 'employment', 'labor'] },
    { zh: '涉外法律', zhHant: '涉外法律', en: 'cross-border legal', aliases: ['涉外法律', '跨境投资', '跨境投資', '国际贸易', '國際貿易', '海商海事', 'cross-border', 'international trade', 'maritime'] },
    { zh: '破产重整', zhHant: '破產重整', en: 'restructuring and insolvency', aliases: ['破产重整', '破產重整', '破产清算', '破產清算', '债务重组', '債務重組', '重整', 'insolvency', 'bankruptcy', 'restructuring'] },
    { zh: '税务法律', zhHant: '稅務法律', en: 'tax', aliases: ['税务法律', '稅務法律', '税法', '稅法', '税务筹划', '稅務籌劃', '税务', '稅務', 'tax'] },
    { zh: '政府法律顾问', zhHant: '政府法律顧問', en: 'government legal counsel', aliases: ['政府法律顾问', '政府法律顧問', '行政法', '行政复议', '行政覆議', '行政诉讼', '行政訴訟', '政府采购', '政府採購', 'government', 'administrative'] },
    { zh: '数据合规', zhHant: '資料合規', en: 'data compliance', aliases: ['数据合规', '資料合規', '數據合規', '网络安全', '網路安全', '个人信息保护', '個人資訊保護', '隐私保护', '隱私保護', 'data privacy', 'cybersecurity'] },
    { zh: '反垄断', zhHant: '反壟斷', en: 'antitrust', aliases: ['反垄断', '反壟斷', '反不正当竞争', '反不正當競爭', '经营者集中', '經營者集中', '竞争法', '競爭法', 'antitrust', 'competition'] },
    { zh: '能源环保', zhHant: '能源環保', en: 'energy and environment', aliases: ['能源环保', '能源環保', '新能源', '双碳', '雙碳', '环保', '環保', '矿产', '礦產', 'energy', 'environment', 'esg'] },
    { zh: '医药健康', zhHant: '醫藥健康', en: 'healthcare and life sciences', aliases: ['医药健康', '醫藥健康', '生命科学', '生命科學', '医疗合规', '醫療合規', '医药', '醫藥', 'healthcare', 'life sciences', 'pharma'] },
    { zh: '基础设施', zhHant: '基礎設施', en: 'infrastructure and PPP', aliases: ['基础设施', '基礎設施', '特许经营', '特許經營', 'ppp', '公用事业', '公用事業', 'public utilities'] },
    { zh: '尽职调查', zhHant: '盡職調查', en: 'due diligence', aliases: ['尽职调查', '盡職調查', '专项核查', '專項核查', 'legal due diligence', 'due diligence'] }
  ];

  function localeScriptMode(locale) {
    const loc = str(locale);
    if (!loc) return 'zh-Hans';
    if (/^zh[-_](tw|hk|mo|hant)\b/i.test(loc)) return 'zh-Hant';
    if (/^zh\b/i.test(loc)) return 'zh-Hans';
    return 'en';
  }

  const HANT_TO_HANS_EXACT = (() => {
    const m = new Map([
      ['法律顧問', '法律顾问'],
      ['法律服務', '法律服务'],
      ['招標公告', '招标公告'],
      ['變更公告', '变更公告'],
      ['中標公告', '中标公告'],
      ['廣東省', '广东省'], ['廣東', '广东'], ['廣州市', '广州市'], ['廣州', '广州'],
      ['江蘇省', '江苏省'], ['江蘇', '江苏'], ['蘇州市', '苏州市'], ['蘇州', '苏州'],
      ['浙江省', '浙江省'], ['遼寧省', '辽宁省'], ['陝西省', '陕西省'], ['貴州省', '贵州省'],
      ['廣西', '广西'], ['重慶', '重庆'], ['重慶市', '重庆市'], ['廈門', '厦门']
    ]);
    CONTROLLED_LEGAL_TAXONOMY.forEach((e) => { m.set(e.zhHant, e.zh); });
    return m;
  })();

  /**
   * Transparently normalize zh-Hant controlled taxonomy / infoTypes to mainland zh-Hans for QCC search queries,
   * strip hyphens from regions (live QCC returns "广东省-广州市-番禺区" while search expects "广东省广州市番禺区"),
   * and omit unsupported cursor/limit pagination parameters.
   */
  function normalizeQueryForMainlandSearch(query) {
    const q = query && typeof query === 'object' ? Object.assign({}, query) : {};
    const mapList = (arr) => (Array.isArray(arr) ? arr.map((item) => HANT_TO_HANS_EXACT.get(str(item)) || str(item)) : arr);
    if (Array.isArray(q.keywords)) q.keywords = mapList(q.keywords);
    if (Array.isArray(q.infoTypes)) q.infoTypes = mapList(q.infoTypes);
    if (Array.isArray(q.regions)) {
      q.regions = mapList(q.regions)
        .map((r) => str(r).replace(/[-–—－]+/g, '').trim())
        .filter(Boolean);
    }
    delete q.cursor;
    delete q.limit;
    return q;
  }

  const COMPANY_SUFFIXES = /(?:有限责任公司|股份有限公司|集团有限公司|投资集团|发展集团|控股集团|有限公司|集团公司|集团|公司|银行|证券|基金|研究所|学院|中心|委员会|管理局|办公室|事务所|（示例）|\(示例\)|\(sample\))$/iu;

  function str(v) { return v == null ? '' : String(v).trim(); }

  function getL10nTable() {
    if (typeof self !== 'undefined' && self.AWD_PITCH_L10N) return self.AWD_PITCH_L10N;
    if (typeof globalThis !== 'undefined' && globalThis.AWD_PITCH_L10N) return globalThis.AWD_PITCH_L10N;
    return BUNDLED_L10N || {};
  }

  function resolveTranslator(locale, translator) {
    if (typeof translator === 'function') return translator;
    const table = getL10nTable();
    const loc = str(locale) || 'zh-CN';
    const dict = table[loc] || table[loc.split('-')[0]] || table['en-US'] || table['zh-CN'] || {};
    const fallback = table['en-US'] || table['zh-CN'] || {};
    return function t(key, vars) {
      let s = dict[key] != null ? dict[key] : (fallback[key] != null ? fallback[key] : key);
      if (vars && typeof vars === 'object') {
        s = String(s).replace(/\{(\w+)\}/g, (_, k) => (vars[k] == null ? '' : String(vars[k])));
      }
      return s;
    };
  }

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

  // Strictly HTTPS only, no credentials/userinfo (matches backend BidLeadNormalizer & host ui.openUrl policy).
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

  function clientNameVariants(raw) {
    const base = str(raw).replace(/[（(][^）)]*[）)]/g, '').trim();
    if (!base || base.length < 2) return [];
    const out = new Set([base.toLowerCase()]);
    let cur = base;
    for (let i = 0; i < 4; i++) {
      const next = cur.replace(COMPANY_SUFFIXES, '').trim();
      if (!next || next === cur || next.length < 2) break;
      out.add(next.toLowerCase());
      cur = next;
    }
    return Array.from(out);
  }

  function extractForbiddenTerms(library, lawfirmOverview) {
    const forbidden = new Set();
    const addName = (raw) => {
      clientNameVariants(raw).forEach((v) => { if (v.length >= 2) forbidden.add(v); });
    };
    const addTitle = (raw) => {
      const clean = str(raw).toLowerCase();
      if (clean.length >= 4) forbidden.add(clean);
    };

    const lib = library && typeof library === 'object' ? library : {};
    (Array.isArray(lib.credentials) ? lib.credentials : []).forEach((c) => {
      if (!c || typeof c !== 'object') return;
      addName(c.client);
      addName(c.clientAlias);
      addTitle(c.title);
    });
    if (lawfirmOverview && typeof lawfirmOverview === 'object') {
      const intakes = lawfirmOverview.allIntakes || lawfirmOverview.intakes || [];
      if (Array.isArray(intakes)) {
        intakes.forEach((m) => {
          if (!m || typeof m !== 'object') return;
          addName(m.clientName || m.client);
          addTitle(m.title);
        });
      }
    }
    return forbidden;
  }

  function stripForbiddenFromText(raw, forbidden) {
    let text = str(raw);
    if (!text) return '';
    if (!forbidden || !forbidden.size) return text;
    const sorted = Array.from(forbidden).sort((a, b) => b.length - a.length);
    const lower = text.toLowerCase();
    // Blank out any forbidden client/matter name substrings before matching against the controlled taxonomy.
    let masked = lower;
    for (const f of sorted) {
      if (f.length >= 2 && masked.includes(f)) {
        masked = masked.split(f).join(' ');
      }
    }
    return masked;
  }

  function matchControlledTaxonomy(rawText, forbidden, scriptMode, counts, weight) {
    const cleaned = stripForbiddenFromText(rawText, forbidden);
    if (!cleaned) return;
    for (const entry of CONTROLLED_LEGAL_TAXONOMY) {
      const label = scriptMode === 'zh-Hant' ? entry.zhHant : (scriptMode === 'zh-Hans' ? entry.zh : entry.en);
      const hit = entry.aliases.some((alias) => cleaned.includes(alias.toLowerCase()));
      if (!hit) continue;
      // Defense-in-depth: never emit even a taxonomy label if a known client name equals/contains it as exact match.
      if (forbidden && forbidden.has(label.toLowerCase())) continue;
      counts.set(label, (counts.get(label) || 0) + weight);
    }
  }

  /**
   * Build a minimal, privacy-safe cached profile for global (project-less) view.
   * Stores ONLY matched controlled taxonomy practice areas — ZERO client names, aliases, lawyer names, or titles.
   */
  function buildSanitizedLibraryProfile(library, lawfirmOverview, locale) {
    const scriptMode = localeScriptMode(locale);
    const forbidden = extractForbiddenTerms(library, lawfirmOverview);
    const counts = new Map();
    const lib = library && typeof library === 'object' ? library : {};

    // Support already-sanitized cached profile shape ({ inferredAreas: [...] })
    if (Array.isArray(lib.inferredAreas)) {
      lib.inferredAreas.forEach((a) => matchControlledTaxonomy(a, forbidden, scriptMode, counts, 3));
    }
    (Array.isArray(lib.credentials) ? lib.credentials : []).forEach((c) => {
      if (!c || typeof c !== 'object') return;
      matchControlledTaxonomy(c.area, forbidden, scriptMode, counts, 3);
      splitTerms(c.tags, 8).forEach((tag) => matchControlledTaxonomy(tag, forbidden, scriptMode, counts, 2));
    });
    (Array.isArray(lib.lawyers) ? lib.lawyers : []).forEach((l) => {
      if (!l || typeof l !== 'object') return;
      splitTerms(l.areas, 8).forEach((area) => matchControlledTaxonomy(area, forbidden, scriptMode, counts, 2));
    });
    (Array.isArray(lib.services) ? lib.services : []).forEach((s) => {
      if (!s || typeof s !== 'object') return;
      matchControlledTaxonomy(s.area, forbidden, scriptMode, counts, 2);
    });
    if (counts.size === 0 && lawfirmOverview && typeof lawfirmOverview === 'object') {
      const intakes = lawfirmOverview.allIntakes || lawfirmOverview.intakes || [];
      if (Array.isArray(intakes)) {
        intakes.forEach((m) => {
          if (!m || typeof m !== 'object') return;
          matchControlledTaxonomy(m.practiceAreaLabel || m.practiceArea, forbidden, scriptMode, counts, 2);
        });
      }
    }

    const inferredAreas = Array.from(counts.entries())
      .sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0]))
      .slice(0, 6)
      .map(([k]) => k);
    return { inferredAreas };
  }

  /**
   * Infer default search profile from the firm's library or Law Firm Management overview.
   * PRIVACY INVARIANT (MF7): automatic keywords are drawn EXCLUSIVELY from CONTROLLED_LEGAL_TAXONOMY
   * after stripping known client names, variants, aliases, and matter titles. Free-text tags/areas
   * containing client or matter names are NEVER copied verbatim to cache or outbound QCC queries.
   */
  function inferSearchProfile(library, lawfirmOverview, savedPrefs, locale) {
    const scriptMode = localeScriptMode(locale);
    const prefs = savedPrefs && typeof savedPrefs === 'object' ? savedPrefs : {};
    const sanitized = buildSanitizedLibraryProfile(library, lawfirmOverview, locale);
    const inferredAreas = sanitized.inferredAreas.slice(0, 3);

    const baseLegal = scriptMode === 'zh-Hant'
      ? DEFAULT_LEGAL_KEYWORDS_ZH_HANT
      : (scriptMode === 'zh-Hans' ? DEFAULT_LEGAL_KEYWORDS_ZH : DEFAULT_LEGAL_KEYWORDS_EN);
    const autoKeywords = inferredAreas.length
      ? Array.from(new Set([baseLegal[0]].concat(inferredAreas))).slice(0, 4)
      : baseLegal.slice();

    // Respect explicitly saved user manual keywords vs auto-inferred keywords.
    const savedSource = prefs.keywordsSource === 'manual' ? 'manual'
      : (prefs.keywordsSource === 'auto' ? 'auto' : (splitTerms(prefs.keywords, 10).length ? 'manual' : 'auto'));
    const savedKeywords = savedSource === 'manual' ? splitTerms(prefs.keywords, 10) : [];
    const savedRegions = splitTerms(prefs.regions, 10);
    const budgetMin = prefs.budgetMin != null && prefs.budgetMin !== '' && Number.isFinite(Number(prefs.budgetMin)) && Number(prefs.budgetMin) >= 0
      ? Number(prefs.budgetMin) : null;
    const budgetMax = prefs.budgetMax != null && prefs.budgetMax !== '' && Number.isFinite(Number(prefs.budgetMax)) && Number(prefs.budgetMax) >= 0
      ? Number(prefs.budgetMax) : null;
    const infoTypes = splitTerms(prefs.infoTypes, 5);
    const defaultInfoTypes = scriptMode === 'zh-Hant'
      ? DEFAULT_INFO_TYPES_ZH_HANT.slice()
      : (scriptMode === 'zh-Hans' ? DEFAULT_INFO_TYPES_ZH.slice() : []);
    const includeForecast = prefs.includeForecast === true;

    return {
      keywords: savedKeywords.length ? savedKeywords : autoKeywords,
      keywordsSource: savedKeywords.length ? 'manual' : 'auto',
      inferredKeywords: autoKeywords,
      inferredAreas: sanitized.inferredAreas,
      regions: savedRegions,
      budgetMin,
      budgetMax,
      infoTypes: infoTypes.length ? infoTypes : defaultInfoTypes,
      includeForecast,
      bidStatuses: includeForecast ? [] : DEFAULT_ACTIVE_BID_STATUSES.slice(),
      smartSort: true,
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

  /**
   * 有没有拿到公告正文：看内容，不看长短。先去掉网址、标题、附件文件名和「详见附件」一类的指路话，
   * 剩下的要至少写了一样能照着做材料的内容：资格或评分、金额、服务范围或期限、报名或截止时间。
   */
  const POINTER_CLAUSE = /[^。；;，,\n]{0,40}(?:详见|参见|请见|见附件|查看|点击|下载|信息来源|公告来源|来源[:：])[^。；;，,\n]{0,40}/g;
  const NOTICE_SUBSTANCE = [
    /资格|资质|执业|业绩|具备|评审|评分|评标|经验|信誉|联合体|独立承担/,
    /(?:预算|限价|控制价|金额|费用|报酬|服务费|报价)[^。\n]{0,20}\d|\d[\d,.]{0,20}\s{0,3}(?:亿|万)?元/,
    /(?:服务|采购|工作|招标|合同履行)(?:内容|范围|需求|期限|期)[\s:：为是]{0,4}[^\s:：。；;，,]{2}/,
    /(?:截止|开标|递交|报名|响应文件)[^。\n]{0,30}\d|\d[^。\n]{0,20}(?:截止|开标|递交|报名)/
  ];
  function hasNoticeBody(text, title) {
    let rest = str(text).replace(/https?:\/\/\S+/gi, ' ');
    if (str(title)) rest = rest.split(str(title)).join(' ');
    if (!/[\u4e00-\u9fff]/.test(rest)) return rest.replace(/\s+/g, '').length >= 20;
    rest = rest.replace(/[^\s。；;，,:：]{1,80}\.(?:pdf|docx?|xlsx?|zip|rar)/gi, ' ').replace(POINTER_CLAUSE, ' ');
    return NOTICE_SUBSTANCE.some((re) => re.test(rest));
  }

  /**
   * 公告写明的最高限价，没有就用预算。只有单位清楚、又是总价的才算数（amount，几处不同取最小，max 为最大）；
   * 按年、按小时、单价、多年、比例、没写单位、只有大写的，一律 unsure，不猜。
   */
  const CN_AMOUNT = /[一二三四五六七八九十两壹贰叁肆伍陆柒捌玖拾][零〇一二三四五六七八九十百千壹贰叁肆伍陆柒捌玖拾佰仟万亿两]{0,20}\s{0,2}元整?/;
  const NOT_TOTAL = /每|单价|[/／]\s{0,2}\d{0,2}(?:年|月|季|件|人|次|案|小时|标)|元\s{0,2}[/／]|按年|年均|费率|折扣|下浮|基准|[两二三四五六七八九十]\s?年|(?:^|[^\d])\d{1,2}\s?年/;
  function priceCeiling(text) {
    const sure = { cap: [], budget: [] };
    const unsure = { cap: false, budget: false };
    const src = str(text);
    const label = /最高(?:投标|响应|磋商|采购)?(?:限价|报价|总价|限额)|控制价|拦标价|限价|预算/g;
    for (const m of src.matchAll(label)) {
      const kind = m[0] === '预算' ? 'budget' : 'cap';
      const before = src.slice(Math.max(0, m.index - 14), m.index).split(/[。；;，,\n\s]/).pop().replace(/20\d\d\s?年度?/g, '').slice(-6);
      // 到句读为止；数字里的千分位逗号不算句读。后面又出现别的价格名目时，只看到那里为止
      let seg = src.slice(m.index + m[0].length, m.index + m[0].length + 70).split(/[。；;，\n]|,(?!\d{3})/)[0];
      const nextLabel = seg.search(/最高|控制价|拦标价|限价|预算/);
      if (nextLabel >= 0) seg = seg.slice(0, nextLabel);
      const hit = seg.match(/^((?:20\d\d\s?年|[^0-9]){0,30}?)(\d[\d,]{0,20}(?:\.\d{1,4})?)\s{0,3}(亿元|万元|元|亿|万|[%％]|[年月日家个名人天条款包项])?([^\s]{0,14}|\s[/／(（][^\s]{0,12})/);
      if (!hit) {
        if (CN_AMOUNT.test(seg)) unsure[kind] = true;
        continue;
      }
      const gap = hit[1].replace(CN_AMOUNT, '');
      const after = hit[3] || '';
      if (/[年月日家个名人天条款包项]/.test(after)) {
        if (/\d\s{0,3}(?:亿|万)?元/.test(seg)) unsure[kind] = true;
        continue;
      }
      const inGap = /亿元/.test(gap) ? '亿元' : /万元/.test(gap) ? '万元' : /元|[¥￥]/.test(gap.replace(/美元|欧元|港元/g, '')) ? '元' : '';
      const written = after === '万' ? '万元' : after === '亿' ? '亿元' : after;
      const basis = (before + '|' + gap + '|' + written + hit[4]).replace(/20\d\d\s?年度?/g, '');
      const clash = inGap && written && inGap !== written && /[(（][^)）]*元/.test(gap);
      const unit = written || inGap;
      if (/[%％]/.test(unit) || !unit || clash || /^\s?[-~～—–至到]\s?\d/.test(hit[4]) || NOT_TOTAL.test(basis) || /年度/.test(basis) || /美元|欧元|港元/.test(basis)) {
        unsure[kind] = true;
        continue;
      }
      const amount = parseYuan(hit[2] + unit);
      if (amount) sure[kind].push(amount);
    }
    const kind = sure.cap.length ? 'cap' : 'budget';
    const amounts = sure[kind];
    const doubt = unsure.cap || (!amounts.length && unsure.budget);
    if (!amounts.length && !doubt) return null;
    return { amount: amounts.length ? Math.min(...amounts) : 0, max: amounts.length ? Math.max(...amounts) : 0, kind, unsure: doubt };
  }

  function parseDateMs(raw) {
    const s = str(raw);
    if (!s) return null;
    const normalized = s.replace(/[年/.]/g, '-').replace(/月/g, '-').replace(/日/g, '').replace(/\s+/, 'T');
    const ms = Date.parse(normalized);
    return Number.isFinite(ms) ? ms : null;
  }

  /**
   * Score a single LeadRecord against the firm's local library or sanitized profile (never touches real client names).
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
      if (str(c.role).length >= 4 && leadText.includes(str(c.role))) recordTerm(c.role);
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

    // Global project-less mode uses sanitized inferredAreas from profile cache
    if (Array.isArray(lib.inferredAreas)) {
      lib.inferredAreas.forEach((area) => {
        if (str(area).length >= 2 && leadText.toLowerCase().includes(str(area).toLowerCase())) {
          libraryScore += 22;
          recordTerm(area);
        }
      });
    }

    let score = Math.min(70, libraryScore);
    if (/法律|律所|常年顾问|合规|诉讼|仲裁|尽职调查|legal|counsel|law firm/i.test(leadText)) {
      score += 15;
    }

    const yuan = parseYuan(l.budget);
    if (yuan != null && yuan > 0) {
      if (yuan >= 500000) score += 10;
      else if (yuan >= 100000) score += 6;
      else score += 3;
    }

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
    // 没有命中本所词条就没有依据，不标匹配程度
    const matchLevel = expired || !matchedTerms.length ? 'low' : score >= 55 ? 'high' : score >= 28 ? 'medium' : 'low';
    return { lead: l, score, matchLevel, matchedTerms, daysLeft, expired };
  }

  function rankLeads(leads, library, nowMs) {
    const arr = Array.isArray(leads) ? leads : [];
    const tier = { high: 2, medium: 1, low: 0 };
    return arr
      .map((lead, idx) => Object.assign({ idx }, scoreLead(lead, library, nowMs)))
      .sort((a, b) => {
        if (a.expired !== b.expired) return a.expired ? 1 : -1;
        if (a.matchLevel !== b.matchLevel) return tier[b.matchLevel] - tier[a.matchLevel];
        if (b.score !== a.score) return b.score - a.score;
        const aDl = a.daysLeft == null ? 9999 : a.daysLeft;
        const bDl = b.daysLeft == null ? 9999 : b.daysLeft;
        if (aDl !== bDl) return aDl - bDl;
        return a.idx - b.idx;
      })
      .map(({ idx, ...rest }) => rest);
  }

  /**
   * Compact bounded lead reference for cross-workspace navigation handoff (MF1).
   * Explicitly excludes fullText (which can be 120k+ chars) so pendingAutoBid stays < 2 KB well inside the 64 KB store.
   */
  function buildPendingHandoffLead(lead) {
    const l = lead && typeof lead === 'object' ? lead : {};
    const fallbackSummary = str(l.summary) || str(l.fullText).replace(/\s+/g, ' ');
    return {
      leadId: str(l.leadId).slice(0, 128),
      title: str(l.title).slice(0, 200),
      buyer: str(l.buyer).slice(0, 120),
      agency: str(l.agency).slice(0, 120),
      region: str(l.region).slice(0, 80),
      industry: str(l.industry).slice(0, 120),
      budget: str(l.budget).slice(0, 80),
      budgetUnit: str(l.budgetUnit).slice(0, 10),
      publishDate: str(l.publishDate).slice(0, 40),
      deadline: str(l.deadline).slice(0, 40),
      announcementType: str(l.announcementType).slice(0, 80),
      summary: fallbackSummary.slice(0, 600),
      sourceUrl: sanitizeHttpsUrl(l.sourceUrl).slice(0, 512),
      sourceProvider: str(l.sourceProvider).slice(0, 80)
    };
  }

  /** Strip bulky fullText before persisting search cache into 64 KB plugin storage. */
  function compactLeadsForCache(leads) {
    return (Array.isArray(leads) ? leads : []).slice(0, MAX_CACHED_LEADS).map((l) => {
      const compact = buildPendingHandoffLead(l);
      compact.summary = compact.summary.slice(0, 320);
      return compact;
    });
  }

  function defaultBuyer(locale, translator) {
    const t = resolveTranslator(locale, translator);
    return t('panel.gen.defaultBuyer');
  }

  function noticeFilename(locale, translator) {
    const t = resolveTranslator(locale, translator);
    return t('panel.notice.filename');
  }

  /** 项目名、投标书标题用：去掉「招标公告」「竞争性磋商公告（第二次）」等公告字样。 */
  function cleanBidTitle(title) {
    const raw = str(title).slice(0, 300);
    const cut = raw
      .replace(/(?:公开|公開|竞争性|競爭性|邀请|邀請|招标|招標|采购|採購|磋商|谈判|談判|比选|比選|询价|詢價|遴选|遴選|更正|变更|變更)*(?:公告|公示|通知|通告)(?:[（(][^（()）]{1,10}[）)])?$/u, '')
      .replace(/ (?:tender|procurement|bid|bidding) (?:notice|announcement)$/i, '')
      .trim();
    return cut.length >= 4 ? cut : raw;
  }

  /** 金额只在来源写明单位时才换算；没有单位的数字照写并注明以公告为准。 */
  function formatBudget(lead, locale, translator) {
    const l = lead && typeof lead === 'object' ? lead : {};
    const raw = str(l.budget);
    const plain = raw.replace(/,/g, '');
    if (!/^\d+(\.\d+)?$/.test(plain)) return raw;
    const value = Number(plain);
    if (!value) return '';
    const t = resolveTranslator(locale, translator);
    const loc = (locale || 'zh-CN') + '-u-nu-latn';
    const known = str(l.budgetUnit) === '元';
    const opts = known && /^zh/i.test(locale || 'zh-CN') ? { notation: 'compact', maximumFractionDigits: 4 } : { maximumFractionDigits: 2 };
    return t(known ? 'panel.leads.budgetYuan' : 'panel.leads.budgetUnknown', { n: new Intl.NumberFormat(loc, opts).format(value) });
  }

  function formatDeadline(value) {
    return str(value).replace(/(\d{1,2}:\d{2}):\d{2}(?:\.\d+)?$/, '$1');
  }

  function buildProjectName(lead, locale, translator) {
    const t = resolveTranslator(locale, translator);
    const l = lead && typeof lead === 'object' ? lead : {};
    const clean = (s) => str(s).replace(/[\\/:*?"<>|\u0000-\u001f\u007f\u202a-\u202e\u2066-\u2069]+/g, ' ').replace(/\s+/g, ' ').trim();
    const buyer = clean(l.buyer).replace(/(股份有限公司|有限责任公司|集团有限公司|有限公司)$/u, '').slice(0, 18);
    const title = clean(cleanBidTitle(l.title)).slice(0, 40);
    const prefix = t('panel.gen.bidProjectPrefix');
    let body = '';
    if (buyer && title && !title.startsWith(buyer)) body = buyer + '-' + title;
    else body = title || buyer || t('panel.gen.defaultLeadName');
    return (prefix + body).slice(0, 80);
  }

  function formatAnnouncementMarkdown(lead, locale, translator) {
    const t = resolveTranslator(locale, translator);
    const colon = t('panel.notice.colon');
    const l = lead && typeof lead === 'object' ? lead : {};
    const safeUrl = sanitizeHttpsUrl(l.sourceUrl);
    const lines = ['# ' + (str(l.title) || t('panel.notice.title')), ''];
    const row = (key, val) => {
      if (str(val)) lines.push('- **' + t(key) + '**' + colon + str(val));
    };
    row('panel.notice.leadId', l.leadId);
    row('panel.notice.buyer', l.buyer);
    row('panel.notice.agency', l.agency);
    row('panel.notice.region', l.region);
    row('panel.notice.industry', l.industry);
    row('panel.notice.budget', formatBudget(l, locale, t));
    row('panel.notice.type', l.announcementType);
    row('panel.notice.published', l.publishDate);
    row('panel.notice.deadline', formatDeadline(l.deadline));
    if (safeUrl) row('panel.notice.sourceUrl', safeUrl);
    lines.push('');

    const body = str(l.fullText) || str(l.summary);
    if (body) {
      lines.push('## ' + t('panel.notice.bodyHeading'), '', body, '');
    }

    const atts = Array.isArray(l.attachments) ? l.attachments.filter((a) => a && sanitizeHttpsUrl(a.url)) : [];
    if (atts.length) {
      lines.push('## ' + t('panel.notice.attachmentsHeading'), '');
      atts.forEach((a) => lines.push('- [' + (str(a.name) || sanitizeHttpsUrl(a.url)) + '](' + sanitizeHttpsUrl(a.url) + ')'));
      lines.push('');
    }
    return lines.join('\n');
  }

  /**
   * Short-lived search cache (default 15 minutes) keyed by EVERY effective filter + provider + connectionRevision.
   */
  function createLeadCache(ttlMs, initialEntries) {
    const ttl = typeof ttlMs === 'number' && ttlMs > 0 ? ttlMs : DEFAULT_TTL_MS;
    const map = new Map();
    if (initialEntries && typeof initialEntries === 'object') {
      Object.entries(initialEntries).forEach(([k, v]) => {
        if (v && typeof v === 'object' && typeof v.at === 'number') map.set(k, v);
      });
    }
    function keyOf(query, connection) {
      const q = query && typeof query === 'object' ? query : {};
      const c = connection && typeof connection === 'object' ? connection : {};
      return JSON.stringify({
        keywords: splitTerms(q.keywords, 10).sort(),
        regions: splitTerms(q.regions, 20),
        infoTypes: splitTerms(q.infoTypes, 10),
        bidStatuses: splitTerms(q.bidStatuses, 10),
        industries: splitTerms(q.industries, 20),
        procurementMethods: splitTerms(q.procurementMethods, 10),
        procurementTypes: splitTerms(q.procurementTypes, 10),
        budgetMin: q.budgetMin == null ? null : Number(q.budgetMin),
        budgetMax: q.budgetMax == null ? null : Number(q.budgetMax),
        winningAmountMin: q.winningAmountMin == null ? null : Number(q.winningAmountMin),
        winningAmountMax: q.winningAmountMax == null ? null : Number(q.winningAmountMax),
        beginDate: str(q.beginDate),
        endDate: str(q.endDate),
        smartSort: q.smartSort === true,
        provider: str(c.provider || q._provider),
        connectionRevision: str(c.connectionRevision || q._connectionRevision)
      });
    }
    function get(query, nowMs, connection) {
      const now = typeof nowMs === 'number' ? nowMs : Date.now();
      const k = typeof query === 'string' ? query : keyOf(query, connection);
      const hit = map.get(k);
      if (!hit) return null;
      if (now - hit.at > ttl) { map.delete(k); return null; }
      return hit.value;
    }
    function set(query, value, nowMs, connection) {
      const now = typeof nowMs === 'number' ? nowMs : Date.now();
      const k = typeof query === 'string' ? query : keyOf(query, connection);
      map.delete(k);
      map.set(k, { at: now, value });
      while (map.size > MAX_CACHE_ENTRIES) {
        const oldest = map.keys().next().value;
        map.delete(oldest);
      }
    }
    function snapshot(nowMs) {
      const now = typeof nowMs === 'number' ? nowMs : Date.now();
      const valid = [];
      map.forEach((v, k) => {
        if (now - v.at <= ttl) {
          const val = v.value && Array.isArray(v.value.leads)
            ? Object.assign({}, v.value, { leads: compactLeadsForCache(v.value.leads) })
            : v.value;
          valid.push([k, { at: v.at, value: val }]);
        }
      });
      const out = {};
      valid.slice(-MAX_PERSISTED_CACHE_ENTRIES).forEach(([k, v]) => { out[k] = v; });
      return out;
    }
    function clear() { map.clear(); }
    return { keyOf, get, set, snapshot, clear };
  }

  /**
   * Deterministic text fingerprint (dual 32-bit FNV-1a + length) for detecting whether an auto-generated
   * Word draft was manually modified by the lawyer (MF3).
   */
  function fingerprintText(text) {
    const s = String(text == null ? '' : text);
    let h1 = 0x811c9dc5;
    let h2 = 0x9e3779b1;
    for (let i = 0; i < s.length; i++) {
      const ch = s.charCodeAt(i);
      h1 ^= ch;
      h1 = Math.imul(h1, 0x01000193);
      h2 ^= (ch + (i & 0xff));
      h2 = Math.imul(h2, 0x85ebca6b);
    }
    return (h1 >>> 0).toString(16).padStart(8, '0')
      + (h2 >>> 0).toString(16).padStart(8, '0')
      + ':' + s.length;
  }

  function buildDraftSignature(genRes, fileInfo, textContent) {
    const g = genRes && typeof genRes === 'object' ? genRes : {};
    const f = fileInfo && typeof fileInfo === 'object' ? fileInfo : {};
    return {
      path: str(g.path || f.path),
      fileId: str(g.fileId != null ? g.fileId : f.id),
      size: Number(f.size || g.size || 0) || 0,
      updatedAt: str(f.updatedAt),
      contentHash: textContent != null ? fingerprintText(textContent) : '',
      createdAt: new Date().toISOString()
    };
  }

  /**
   * Returns true ONLY if the previously auto-generated draft has been modified (or moved/deleted) since generation.
   * Returns false when no prior auto-draft exists or when the draft is still untouched (same size/updatedAt/contentHash).
   */
  function isDraftModified(savedDraft, files, currentTextContent) {
    if (!savedDraft || typeof savedDraft !== 'object' || (!savedDraft.path && !savedDraft.fileId)) {
      return false;
    }
    const list = Array.isArray(files) ? files : [];
    const hit = list.find((f) => f && ((savedDraft.fileId && String(f.id) === String(savedDraft.fileId))
      || (savedDraft.path && f.path === savedDraft.path)));
    if (!hit) return true;
    if (savedDraft.updatedAt && hit.updatedAt && String(hit.updatedAt) !== String(savedDraft.updatedAt)) {
      return true;
    }
    if (savedDraft.size > 0 && hit.size > 0 && Number(hit.size) !== Number(savedDraft.size)) {
      return true;
    }
    if (savedDraft.contentHash && currentTextContent != null) {
      return fingerprintText(currentTextContent) !== savedDraft.contentHash;
    }
    return false;
  }

  /**
   * Detect newly dropped official RFP files (.pdf / .docx / .doc) outside generated/template folders
   * and ignoring archived announcement markdown files across all locales.
   */
  const GENERATED_OR_TEMPLATE_DIR = /^(投标材料|投标模板|投标库导出|Pitch materials|Pitch templates|Pitch library exports)\//i;
  const NOTICE_FILE = /^01-[^/\\]+\.md$/i;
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
   * Incrementally merge newly extracted requirements into an existing matrix.
   * INVARIANT: Every lawyer-edited row (`it.edited === true`) is strictly preserved verbatim, and
   * an existing formal-RFP tenderPath is never downgraded back to an announcement notice markdown path.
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

    const baseTenderPath = str(base.tenderPath);
    const incomingPath = str(newPath);
    const keepFormalTenderPath = baseTenderPath && isCandidateRfpFile(baseTenderPath) && (!incomingPath || !isCandidateRfpFile(incomingPath));

    const matrix = Object.assign({}, base, {
      version: 1,
      tenderPath: keepFormalTenderPath ? baseTenderPath : (incomingPath || baseTenderPath),
      tenderer: str(base.tenderer) || str(extractedGot && extractedGot.tenderer),
      project: str(base.project) || str(extractedGot && extractedGot.project),
      items: merged,
      updatedAt: new Date().toISOString()
    });

    return { matrix, addedCount: newItems.length, preservedEditedCount, newItems };
  }

  return {
    DEFAULT_TTL_MS,
    DEFAULT_ACTIVE_BID_STATUSES,
    CONTROLLED_LEGAL_TAXONOMY,
    splitTerms,
    sanitizeHttpsUrl,
    extractForbiddenTerms,
    buildSanitizedLibraryProfile,
    inferSearchProfile,
    normalizeQueryForMainlandSearch,
    parseYuan,
    hasNoticeBody,
    priceCeiling,
    scoreLead,
    rankLeads,
    buildPendingHandoffLead,
    compactLeadsForCache,
    defaultBuyer,
    noticeFilename,
    cleanBidTitle,
    formatBudget,
    formatDeadline,
    buildProjectName,
    formatAnnouncementMarkdown,
    createLeadCache,
    fingerprintText,
    buildDraftSignature,
    isDraftModified,
    isCandidateRfpFile,
    detectNewTenderFiles,
    mergeIncrementalMatrix
  };
});
