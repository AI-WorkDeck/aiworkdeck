// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
(function () {
  'use strict';

  const $ = (id) => document.getElementById(id);
  const request = (action, params = {}) => awd.call('lawfirm.request', { action, params });

  async function requestWithFallback(primaryAction, fallbackAction, params = {}) {
    try {
      return await request(primaryAction, params);
    } catch (err) {
      if (fallbackAction && typeof err?.message === 'string' && err.message.includes('不支持的律所管理操作')) {
        return await request(fallbackAction, params);
      }
      throw err;
    }
  }

  const PRACTICE_LABELS = {
    COMMERCIAL_LITIGATION: '民商事诉讼与仲裁',
    LITIGATION: '民商事诉讼与仲裁',
    CAPITAL_MARKET: '资本市场与证券',
    IPO_CAPITAL: '资本市场/IPO',
    CORPORATE_MA: '公司并购与投融资',
    IP_TECH: '知识产权与数据合规',
    IP: '知识产权与数据合规',
    CRIMINAL: '刑事辩护与代理',
    ADMINISTRATIVE: '行政复议与诉讼',
    MARRIAGE_FAMILY: '婚姻家事与财富传承',
    RETAINER: '常年法律顾问',
    BANKRUPTCY: '破产重整与清收',
    LABOR: '劳动人事合规'
  };

  const FEE_MODE_LABELS = {
    FIXED: '固定收费',
    PROPORTIONAL: '按标的额比例',
    CONTINGENCY: '风险代理',
    HOURLY: '计时收费',
    RETAINER: '常年顾问'
  };

  const INVOICE_TYPE_LABELS = {
    DIGITAL_SPECIAL: '数电增值税专用发票',
    DIGITAL_NORMAL: '数电普通发票',
    VAT_SPECIAL: '增值税专用发票',
    VAT_NORMAL: '增值税普通发票'
  };

  const PAYMENT_METHOD_LABELS = {
    BANK_TRANSFER: '对公银行转账',
    ESCROW: '提存/监管账户划转',
    CHECK: '银行本票/支票',
    OFFLINE: '其他合规收款'
  };

  const STATUS_LABELS = {
    DRAFT: '草稿',
    CONFLICT_CHECKING: '自动利冲检索中',
    PENDING_LAWYER_CLEARANCE: '待关联律师放行',
    PENDING_COMMITTEE_REVIEW: '待利冲委员终审',
    APPROVED_FILED: '正式立案并建项',
    REJECTED_CONFLICT: '利冲驳回',
    CLOSED: '已结案归档'
  };

  const CLEARANCE_DECISION_LABELS = {
    PENDING: '待放行',
    APPROVED: '已放行',
    APPROVED_WITH_WALL: '附条件放行（信息隔离墙）',
    REJECTED: '已拒绝放行'
  };

  const WORKLOAD_BAND_META = {
    IDLE: { label: '空闲 · 可优先派案', cls: 'badge-green' },
    OPTIMAL: { label: '适中 · 良性饱和', cls: 'badge-green' },
    SATURATED: { label: '饱和 · 高负荷', cls: 'badge-yellow' },
    OVERLOADED: { label: '超负荷 · 预警分流', cls: 'badge-red' }
  };

  // 面板语言（applyLocale 设定）；金额与提示按它格式化
  let uiLocale = 'zh-CN';

  const state = {
    epoch: 0,
    activeTab: 'intake',
    context: null,
    self: null,
    intakes: [],
    pendingClearances: [],
    allClearances: [],
    committeeQueue: [],
    invoices: [],
    collections: [],
    dashboard: {},
    restricted: false,
    localLedger: false
  };

  // Plugin l10n lookup with the Chinese source text as the fallback ({0}, {1} placeholders).
  function L(key, fallback, ...args) {
    let text = window.AWD_LAWFIRM_T?.(key);
    if (!text || text === key) text = fallback;
    return text.replace(/\{(\d+)\}/g, (m, i) => (args[i] ?? m));
  }
  // Non-admins only see their own rows, and the desktop ledger only holds this device's data:
  // 「全所」 is reserved for genuinely firm-wide server data (QA D11).
  const scoped = (firmText, key, mineText, deviceKey, deviceText) => (state.restricted
    ? L(key, mineText)
    : state.localLedger ? L(deviceKey || key, deviceText || mineText) : firmText);
  const NO_VALUE = '—';

  // 后端摘要里带内部规则码（「【RED · R2_RETAINER_ADVERSARY】」「Y1_… - 依据」），
  // 风险等级已由卡片徽标表达，律师不需要看到机器码。只改显示，不改存储。
  // 只带规则码的摘要（「【G0_CLEAR】…」）没有风险等级可省，换成本地化的中文标签；码本身不外露。
  const RULE_LABELS = { G0_CLEAR: '无冲突' };
  function plainRuleText(text) {
    return String(text || '')
      .replace(/^【[A-Z]+ · [A-Z0-9_]+】\s*/, '')
      .replace(/^【([A-Z][A-Z0-9]*_[A-Z0-9_]+)】\s*/, (m, code) => {
        const label = L('access.rule.' + code, RULE_LABELS[code] || '');
        return label ? `【${label}】` : '';
      })
      .replace(/^[A-Z][A-Z0-9]*_[A-Z0-9_]+ - /, '');
  }

  function node(tag, text, className) {
    const el = document.createElement(tag);
    if (text !== undefined && text !== null) el.textContent = String(text);
    if (className) el.className = className;
    return el;
  }

  function notice(text = '', isError = false) {
    const el = $('notice');
    if (!el) return;
    el.textContent = text;
    el.dataset.error = String(Boolean(isError));
  }

  function failureMessage(error) {
    if (error?.code === 'permission_denied') return '当前账号或插件缺少律所管理权限（lawfirm）。';
    if (error?.code === 'unknown_method') return '当前客户端版本不支持律所管理桥接，请升级至 0.61.0 或更新版本。';
    if (typeof error?.message === 'string' && error.message.trim()) return error.message.trim().slice(0, 500);
    return '操作未完成，请稍后重试。';
  }

  async function runAction(btn, fn) {
    const epoch = state.epoch;
    if (btn) btn.disabled = true;
    try {
      await fn(epoch);
    } catch (err) {
      if (epoch === state.epoch) notice(failureMessage(err), true);
    } finally {
      if (btn) btn.disabled = false;
    }
  }

  function formatYuanFromCents(cents) {
    const num = Number(cents || 0) / 100;
    return '¥' + num.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
  }

  // 中文按「万元」显示；其他语言从真实金额按当地习惯缩写（例如 CN¥10.3M），不拼接单位
  function formatWanFromCents(cents) {
    const yuan = Number(cents || 0) / 100;
    if (uiLocale === 'zh-CN') {
      return (yuan / 10000).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 }) + ' 万元';
    }
    return new Intl.NumberFormat(uiLocale, { style: 'currency', currency: 'CNY', notation: 'compact', maximumSignificantDigits: 3 }).format(yuan);
  }

  function formatPercent(val) {
    if (val === undefined || val === null || Number.isNaN(Number(val))) return '0.0%';
    return Number(val).toFixed(1) + '%';
  }

  function riskBadge(level) {
    const norm = String(level || 'GREEN').toUpperCase();
    if (norm === 'RED') return node('span', '直接利冲 · 禁止代理', 'badge badge-red');
    if (norm === 'YELLOW') return node('span', '潜在利冲 · 需征询放行', 'badge badge-yellow');
    return node('span', '无利冲 · 审查通过', 'badge badge-green');
  }

  function workloadBadge(band, indexVal) {
    const idx = Number(indexVal || 0);
    let key = String(band || '').toUpperCase();
    if (!WORKLOAD_BAND_META[key]) {
      if (idx > 95) key = 'OVERLOADED';
      else if (idx >= 76) key = 'SATURATED';
      else if (idx >= 40) key = 'OPTIMAL';
      else key = 'IDLE';
    }
    const meta = WORKLOAD_BAND_META[key];
    return node('span', `${idx} · ${tx(meta.label)}`, `badge ${meta.cls}`);
  }

  const TAB_ALIASES = {
    intake: 'intake',
    matters: 'intake',
    cases: 'intake',
    case_intake: 'intake',
    conflict: 'conflict',
    conflicts: 'conflict',
    clearance: 'conflict',
    clearances: 'conflict',
    oa: 'conflict',
    im: 'conflict',
    finance: 'finance',
    billing: 'finance',
    invoices: 'finance',
    collections: 'finance',
    dashboard: 'dashboard',
    analytics: 'dashboard',
    kpi: 'dashboard',
    team: 'dashboard',
    expense: 'expense',
    expenses: 'expense',
    clients: 'clients',
    client: 'clients',
    customers: 'clients',
    hourly: 'hourly',
    timesheet: 'hourly',
    time: 'hourly',
    cloud: 'cloud'
  };

  function switchTab(tabId) {
    const raw = String(tabId || '').replace(/^tab-/, '').replace(/^panel-/, '').trim().toLowerCase();
    const normalized = TAB_ALIASES[raw] || raw;
    const valid = ['intake', 'clients', 'conflict', 'finance', 'dashboard', 'expense', 'hourly', 'cloud'];
    const target = valid.includes(normalized) ? normalized : 'intake';
    if (state.activeTab !== target) notice('');
    state.activeTab = target;
    for (const key of valid) {
      const btn = $(`tab-${key}`);
      const panel = $(`panel-${key}`);
      if (btn) btn.setAttribute('aria-selected', String(key === target));
      if (panel) panel.hidden = key !== target;
    }
  }

  function parseJsonList(raw) {
    if (Array.isArray(raw)) return raw;
    if (typeof raw === 'string' && raw.trim()) {
      try {
        const parsed = JSON.parse(raw);
        return Array.isArray(parsed) ? parsed : [];
      } catch {
        return [];
      }
    }
    return [];
  }

  function buildProgressSteps(intake) {
    if (Array.isArray(intake.progressSteps) && intake.progressSteps.length > 0) {
      return intake.progressSteps.map((st, idx) => {
        const rawState = String(st.state || st.status || 'pending').toLowerCase();
        const mappedState = rawState === 'error' ? 'rejected' : rawState;
        return {
          step: st.step || idx + 1,
          label: st.label || st.title || L('panel.t.step', '步骤 {0}', idx + 1),
          state: mappedState
        };
      });
    }
    const status = String(intake.status || 'PENDING_LAWYER_CLEARANCE').toUpperCase();
    const labels = [
      '1. 提交收案申请',
      '2. 自动利冲检索',
      '3. 关联律师站内信放行',
      '4. 利冲委员终审',
      '5. 正式立案并建项'
    ];
    return labels.map((label, idx) => {
      let stepState = 'pending';
      if (status === 'APPROVED_FILED' || status === 'CLOSED') {
        stepState = 'done';
      } else if (status === 'REJECTED_CONFLICT') {
        if (idx < 2) stepState = 'done';
        else if (idx === 2 || idx === 3) stepState = 'rejected';
      } else if (status === 'PENDING_COMMITTEE_REVIEW') {
        if (idx < 3) stepState = 'done';
        else if (idx === 3) stepState = 'active';
      } else if (status === 'PENDING_LAWYER_CLEARANCE') {
        if (idx < 2) stepState = 'done';
        else if (idx === 2) stepState = 'active';
      } else {
        if (idx === 0) stepState = 'done';
        else if (idx === 1) stepState = 'active';
      }
      return { step: idx + 1, label, state: stepState };
    });
  }

  function normalizeOverview(data = {}) {
    state.self = data.self || data.currentUser || {
      id: data.currentUserId || 1,
      displayName: data.currentUserName || '当前律师',
      departmentName: data.currentDepartment || '争议解决',
      role: '执业律师'
    };
    // 客户档案页新建客户时用作默认维护人
    window.AWD_LAWFIRM_SELF = state.self;

    const intakes = data.intakes || data.allIntakes || data.myIntakes || data.matters || [];
    state.intakes = Array.isArray(intakes) ? intakes : [];

    const allClearances = data.clearances || data.allClearances || [];
    state.allClearances = Array.isArray(allClearances) ? allClearances : [];

    const pendingClearances = data.myPendingClearances || data.myClearances || data.pendingClearances || state.allClearances;
    state.pendingClearances = Array.isArray(pendingClearances) ? pendingClearances : [];

    const committeeQueue = data.committeeQueue || data.allIntakes || state.intakes;
    state.committeeQueue = Array.isArray(committeeQueue) ? committeeQueue : [];

    const invoices = data.invoices || data.finance?.invoices || [];
    state.invoices = Array.isArray(invoices) ? invoices : [];

    const collections = data.collections || data.finance?.collections || [];
    state.collections = Array.isArray(collections) ? collections : [];

    state.dashboard = data.dashboard || data.analytics || data;
  }

  function renderHeader() {
    const self = state.self || {};
    const name = self.displayName || self.name || '当前律师';
    const dept = self.departmentName || self.department || '综合业务';
    const role = self.role || self.title || '执业律师';
    const committee = $('self-badge').dataset.committee === '1' ? ` · ${L('access.role.committee', '利冲委员')}` : '';
    $('self-badge').textContent = `${tx(name)} · ${tx(dept)} · ${tx(role)}${committee}`;

    const leadInput = $('intake-lead-lawyer');
    if (leadInput && !leadInput.value) leadInput.value = name;
    const deptInput = $('intake-department');
    if (deptInput && !deptInput.value) deptInput.value = dept;

    $('badge-intake-count').textContent = String(state.intakes.length);
    const pendingCount = state.pendingClearances.filter((c) => (c.decision || 'PENDING') === 'PENDING').length;
    const reviewCount = state.committeeQueue.filter((i) => ['PENDING_LAWYER_CLEARANCE', 'PENDING_COMMITTEE_REVIEW'].includes(i.status)).length;
    $('badge-conflict-count').textContent = String(pendingCount + reviewCount);
    $('badge-finance-count').textContent = String(state.invoices.length);
  }

  function renderConflictPreview(result) {
    const box = $('conflict-preview-card');
    box.replaceChildren();
    if (!result) {
      box.hidden = true;
      return;
    }
    box.hidden = false;

    const head = node('div', null, 'item-head');
    const title = node('strong', '实时利益冲突与收费合规审查结论');
    head.append(title, riskBadge(result.riskLevel || result.conflictRiskLevel));
    box.append(head);

    const summaryText = result.summary || result.conflictSummary || '已完成全所利益冲突扫描。';
    box.append(node('p', plainRuleText(summaryText)));

    const hits = result.hits || result.conflictHits || parseJsonList(result.conflictHitsJson);
    if (hits.length > 0) {
      const ul = node('ul', null, 'hit-list');
      for (const hit of hits) {
        const li = node('li');
                const ruleTitle = hit.ruleTitle || '命中冲突规则';
        const matchedMatter = hit.matchedMatterTitle ? L('panel.t.hitMatter', ' · 关联案件：{0}', hit.matchedMatterTitle) : '';
        const matchedParty = hit.matchedPartyName ? L('panel.t.hitParty', ' · 冲突主体：{0}', hit.matchedPartyName) : '';
        const handler = hit.handlerUserName ? L('panel.t.hitHandler', ' · 承办人：{0}', hit.handlerUserName) : '';
        const citation = hit.statutoryCitation || hit.conflictRuleCitation || '';
        const relationPath = hit.relationPath ? ` · ${L('client.conflict.pathLabel', '关系链：')}${hit.relationPath}` : '';
        li.textContent = `${tx(ruleTitle)}${matchedMatter}${matchedParty}${relationPath}${handler}${citation ? L('panel.t.hitBasis', ' — 依据：{0}', citation) : ''}`;
        ul.append(li);
      }
      box.append(ul);
    }

    if (result.feeComplianceWarning) {
      box.append(node('div', L('panel.t.feeWarning', '收费合规预警：{0}', result.feeComplianceWarning), 'compliance-warning'));
    }
  }

  function renderIntakeList() {
    const container = $('intake-list');
    container.replaceChildren();

    if (state.intakes.length === 0) {
      container.append(node('p', '暂无收案立项记录。可在左侧填写新案信息并预检利冲，或点击顶部「加载典型律所样板数据」。', 'hint'));
      return;
    }

    for (const item of state.intakes) {
      const card = node('div', null, 'item-card');
      const head = node('div', null, 'item-head');
      const left = node('div');
      left.append(
        node('strong', `${item.intakeNo || 'LF-NEW'} · ${item.title || tx('未命名案件')}`),
        node('span', L('panel.t.statusParen', ' （{0}）', tx(STATUS_LABELS[item.status] || item.statusLabel || item.status || '审查中')), 'hint')
      );
      head.append(left, riskBadge(item.conflictRiskLevel));
      card.append(head);

      const meta = node('div', null, 'item-meta');
      meta.append(
        node('span', L('panel.t.practiceArea', '业务领域：{0}', tx(PRACTICE_LABELS[item.practiceArea] || item.practiceAreaLabel || item.practiceArea || '综合业务'))),
        node('span', L('panel.t.practiceGroup', '业务分类：{0}', tx(item.departmentName || '未填写'))),
        node('span', L('panel.t.lead', '主办：{0}', item.leadLawyerName || item.applicantName || tx('未指定'))),
        node('span', L('panel.t.client', '委托人：{0}', item.clientName || '-')),
        node('span', L('panel.t.counterparty', '对方当事人：{0}', item.counterpartyName || tx('无'))),
        node('span', L('panel.t.fee', '收费：{0} · {1}', tx(FEE_MODE_LABELS[item.feeMode] || item.feeModeLabel || item.feeMode || '固定收费'), formatWanFromCents(item.contractAmountCents)))
      );
      card.append(meta);

      if (item.conflictSummary) {
        card.append(node('p', plainRuleText(item.conflictSummary), 'hint'));
      }

      if (item.feeComplianceWarning) {
        card.append(node('div', L('panel.t.feeNote', '收费合规提示：{0}', item.feeComplianceWarning), 'compliance-warning'));
      }

      if (item.imConversationId) {
        card.append(node('p', L('panel.t.localConv', '本机征询会话 ID：{0}（不表示已向其他设备送达）', item.imConversationId), 'hint'));
      }

      const stepsWrap = node('div', null, 'progress-steps');
      for (const st of buildProgressSteps(item)) {
        const pill = node('div', st.label, 'step-pill');
        pill.dataset.state = st.state || 'pending';
        stepsWrap.append(pill);
      }
      card.append(stepsWrap);

      const cloudLink = renderCloudLink(item);
      if (cloudLink) card.append(cloudLink);

      container.append(card);
    }
  }

  // C19：同一件收案在律所云端走过利冲时，把本机记录关联过去，本机进度按云端终审结论更新，
  // 不再一边「已通过」一边「待利冲委员终审」。
  const OPEN_INTAKE = new Set(['CONFLICT_CHECKING', 'PENDING_LAWYER_CLEARANCE', 'PENDING_COMMITTEE_REVIEW']);
  const CLOUD_STATUS = {
    PENDING_LAWYER_CLEARANCE: ['panel.t.cloudPendingLawyer', '待关联律师确认'],
    PENDING_COMMITTEE_REVIEW: ['panel.t.cloudPendingCommittee', '待指定委员终审'],
    APPROVED: ['panel.t.cloudApproved', '已通过'],
    REJECTED: ['panel.t.cloudRejected', '已拒绝'],
    WITHDRAWN: ['access.workflow.withdrawn', '已撤回'],
  };
  function cloudStatusText(status) {
    const entry = CLOUD_STATUS[status];
    return entry ? L(entry[0], entry[1]) : NO_VALUE;
  }
  async function linkCloud(btn, intakeId, recordId) {
    await runAction(btn, async (epoch) => {
      await request('linkCloudClearance', recordId ? { intakeId, recordId } : { intakeId });
      if (epoch !== state.epoch) return;
      await loadOverview(epoch);
      notice(L('panel.t.cloudSynced', '已按律所云端利冲结论更新本机进度。'));
    });
  }
  function renderCloudLink(item) {
    const open = OPEN_INTAKE.has(item.status);
    if (!item.cloudWorkflowId && !open) return null;
    const box = node('div', null, 'cloud-link');
    if (item.cloudWorkflowId) {
      box.append(node('p', L('panel.t.cloudLinked', '已关联律所云端利冲：{0}', cloudStatusText(item.cloudWorkflowStatus)), 'hint'));
      const withdrawn = item.cloudWorkflowStatus === 'WITHDRAWN';
      if (open && !withdrawn) {
        const sync = node('button', L('panel.t.cloudSync', '取回云端终审结论'));
        sync.type = 'button';
        sync.addEventListener('click', () => linkCloud(sync, item.id));
        box.append(sync);
      }
      // 云端申请撤回后会重新提交成一条新记录，本机收案要能改关联过去
      if (!open || !withdrawn) return box;
    }
    const pick = node('button', L('panel.t.cloudLinkPick', '关联律所云端利冲'));
    pick.type = 'button';
    pick.addEventListener('click', () => runAction(pick, async (epoch) => {
      const result = await request('workflowOverview');
      if (epoch !== state.epoch) return;
      // 只有本人能看到全文（申请人、主办、委员）的云端记录才能关联
      const records = (Array.isArray(result?.records) ? result.records : []).filter(r => r && r.id && r.clientName != null && r.status !== 'WITHDRAWN');
      if (!records.length) { notice(L('panel.t.cloudNone', '律所云端还没有你可以关联的利冲记录。'), true); return; }
      const select = node('select');
      select.setAttribute('aria-label', L('panel.t.cloudLinkPick', '关联律所云端利冲'));
      for (const r of records) {
        const option = node('option', `${r.title} · ${r.clientName} · ${cloudStatusText(r.status)}`);
        option.value = r.id;
        select.append(option);
      }
      const match = records.find(r => r.title === item.title) || records.find(r => item.clientName && r.clientName === item.clientName);
      if (match) select.value = match.id;
      const confirm = node('button', L('panel.t.cloudLinkConfirm', '关联并取回结论'), 'primary');
      confirm.type = 'button';
      confirm.addEventListener('click', () => linkCloud(confirm, item.id, select.value));
      pick.replaceWith(select, confirm);
      select.focus();
    }));
    box.append(node('p', L('panel.t.cloudLinkHint', '这件收案已在律所云端走过利冲？关联后，本机进度按云端终审结论更新。'), 'hint'), pick);
    return box;
  }

  function renderConflictTab() {
    const clearanceContainer = $('pending-clearances');
    clearanceContainer.replaceChildren();

    if (state.pendingClearances.length === 0) {
      clearanceContainer.append(node('p', '当前没有待处理的利益冲突放行征询单。', 'hint'));
    } else {
      for (const clr of state.pendingClearances) {
        const card = node('div', null, 'item-card');
        const head = node('div', null, 'item-head');
        head.append(
          node('strong', L('panel.t.clrTitle', '征询单 #{0} · 申请案号 {1}', clr.id, clr.intakeNo || '-')),
          node('span', CLEARANCE_DECISION_LABELS[clr.decision] || clr.decision || '待放行',
            clr.decision === 'REJECTED' ? 'badge badge-red' : (clr.decision && clr.decision !== 'PENDING' ? 'badge badge-green' : 'badge badge-yellow'))
        );
        card.append(head);

        const meta = node('div', null, 'item-meta');
        meta.append(
          node('span', L('panel.t.clrMatter', '命中在办/历史案件：{0}', clr.matchedMatterTitle || '-')),
          node('span', L('panel.t.clrParty', '冲突关联主体：{0}', clr.matchedPartyName || '-')),
          node('span', L('panel.t.clrTarget', '被征询承办律师：{0}', clr.targetUserName || '-'))
        );
        card.append(meta);

        if (clr.conflictRuleCitation) {
          card.append(node('p', L('panel.t.clrBasis', '法规依据：{0}', plainRuleText(clr.conflictRuleCitation)), 'hint'));
        }
        if (clr.imConversationId) {
          card.append(node('p', L('panel.t.clrConv', '本机征询会话：{0}（仅本机记录）', clr.imConversationId), 'hint'));
        }
        if (clr.comment) {
          card.append(node('p', L('panel.t.clrComment', '放行备注：{0}', clr.comment)));
        }

        const commentInput = node('input', null, 'clearance-comment-input');
        commentInput.type = 'text';
        commentInput.placeholder = '登记本机核查意见（选填，仅回写本机征询记录）';
        commentInput.value = clr.comment || '';
        card.append(commentInput);

        const actions = node('div', null, 'action-row');
        const makeDecisionBtn = (label, decision, wall, cls) => {
          const btn = node('button', label, cls);
          btn.type = 'button';
          btn.addEventListener('click', () => runAction(btn, async (epoch) => {
            await request('respondClearance', {
              clearanceId: clr.id,
              decision,
              ethicalWallApplied: wall,
              comment: commentInput.value.trim() || (wall ? '同意放行，已启用跨团队信息隔离墙' : label)
            });
            if (epoch !== state.epoch) return;
            await loadOverview(epoch);
            notice(L('panel.t.savedReview', '已保存本机核查记录：{0}', tx(label)));
          }));
          return btn;
        };

        actions.append(
          makeDecisionBtn('本机登记放行', 'APPROVED', false, ''),
          makeDecisionBtn('本机登记附条件放行', 'APPROVED_WITH_WALL', true, 'primary'),
          makeDecisionBtn('本机登记拒绝放行', 'REJECTED', false, 'danger')
        );
        card.append(actions);
        clearanceContainer.append(card);
      }
    }

    const queueContainer = $('committee-queue');
    queueContainer.replaceChildren();

    if (state.committeeQueue.length === 0) {
      queueContainer.append(node('p', scoped('全所利冲审查队列为空。', 'access.queue.emptyLocal', '本机利冲审查队列为空。'), 'hint'));
      return;
    }

    for (const intake of state.committeeQueue) {
      const card = node('div', null, 'item-card');
      const head = node('div', null, 'item-head');
      head.append(
        node('strong', `${intake.intakeNo || 'LF-MATTER'} · ${intake.title || ''}`),
        riskBadge(intake.conflictRiskLevel)
      );
      card.append(head);

      const meta = node('div', null, 'item-meta');
      meta.append(
        node('span', L('panel.t.status', '状态：{0}', tx(STATUS_LABELS[intake.status] || intake.statusLabel || intake.status))),
        node('span', L('panel.t.client', '委托人：{0}', intake.clientName || '-')),
        node('span', L('panel.t.counterparty', '对方当事人：{0}', intake.counterpartyName || '-')),
        node('span', L('panel.t.lead', '主办：{0}', intake.leadLawyerName || '-'))
      );
      card.append(meta);

      if (intake.conflictSummary) {
        card.append(node('p', plainRuleText(intake.conflictSummary), 'hint'));
      }

      const relatedClearances = intake.clearances || state.allClearances.filter((c) => String(c.intakeId) === String(intake.id));
      if (relatedClearances.length > 0) {
        const ul = node('ul', null, 'hit-list');
        for (const rc of relatedClearances) {
          ul.append(node('li', L('panel.t.relatedLawyer', '关联律师 [{0}]（关联案：{1}）→ {2}', rc.targetUserName || tx('承办律师'), rc.matchedMatterTitle || '-', tx(CLEARANCE_DECISION_LABELS[rc.decision] || rc.decision))));
        }
        card.append(ul);
      }

      const checkRow = node('div', null, 'checkbox-row');
      const wallLabel = node('label');
      const wallCheck = node('input', null, 'committee-wall-checkbox');
      wallCheck.type = 'checkbox';
      wallCheck.checked = Boolean(intake.ethicalWallApplied || intake.conflictRiskLevel === 'YELLOW');
      wallLabel.append(wallCheck, node('span', '启用信息隔离墙承诺（Ethical Wall）'));

      const waiverLabel = node('label');
      const waiverCheck = node('input', null, 'committee-waiver-checkbox');
      waiverCheck.type = 'checkbox';
      waiverCheck.checked = Boolean(intake.clientWaiverUploaded || intake.conflictRiskLevel !== 'GREEN');
      waiverLabel.append(waiverCheck, node('span', '已核验当事人书面豁免函'));

      checkRow.append(wallLabel, waiverLabel);
      card.append(checkRow);

      const commentInput = node('input', null, 'committee-comment-input');
      commentInput.type = 'text';
      commentInput.placeholder = '本机核查结论（选填）';
      commentInput.value = intake.committeeComment || '';
      card.append(commentInput);

      const actions = node('div', null, 'action-row');
      const approveBtn = node('button', '本机登记通过并建项', 'primary');
      approveBtn.type = 'button';
      approveBtn.addEventListener('click', () => runAction(approveBtn, async (epoch) => {
        await request('committeeReview', {
          intakeId: intake.id,
          decision: 'APPROVE_AND_FILE',
          ethicalWallApplied: wallCheck.checked,
          clientWaiverUploaded: waiverCheck.checked,
          comment: commentInput.value.trim() || '利冲委员会终审通过，准予正式立案'
        });
        if (epoch !== state.epoch) return;
        await loadOverview(epoch);
        notice(L('panel.t.approvedLocal', '案件「{0}」已在本机登记通过并建项；云端终审状态另行查看。', intake.title));
      }));

      const rejectBtn = node('button', '本机登记驳回', 'danger');
      rejectBtn.type = 'button';
      rejectBtn.addEventListener('click', () => runAction(rejectBtn, async (epoch) => {
        await request('committeeReview', {
          intakeId: intake.id,
          decision: 'REJECT',
          ethicalWallApplied: wallCheck.checked,
          clientWaiverUploaded: waiverCheck.checked,
          comment: commentInput.value.trim() || '存在不可豁免利益冲突，予以驳回'
        });
        if (epoch !== state.epoch) return;
        await loadOverview(epoch);
        notice(L('panel.t.rejectedLocal', '已驳回案件「{0}」的立项申请。', intake.title));
      }));

      actions.append(approveBtn, rejectBtn);
      card.append(actions);
      queueContainer.append(card);
    }
  }

  function renderFinanceTab() {
    const invoiceIntakeSelect = $('invoice-intake-id');
    const collectionIntakeSelect = $('collection-intake-id');
    const collectionInvoiceSelect = $('collection-invoice-id');

    const prevInvoiceIntake = invoiceIntakeSelect.value;
    const prevCollectionIntake = collectionIntakeSelect.value;
    const prevCollectionInvoice = collectionInvoiceSelect.value;

    invoiceIntakeSelect.replaceChildren();
    collectionIntakeSelect.replaceChildren();
    for (const item of state.intakes) {
      const opt1 = node('option', `${item.intakeNo || item.id} · ${item.title}（${item.clientName || '-'}）`);
      opt1.value = String(item.id);
      invoiceIntakeSelect.append(opt1);

      const opt2 = node('option', `${item.intakeNo || item.id} · ${item.title}（${item.clientName || '-'}）`);
      opt2.value = String(item.id);
      collectionIntakeSelect.append(opt2);
    }
    if (prevInvoiceIntake) invoiceIntakeSelect.value = prevInvoiceIntake;
    if (prevCollectionIntake) collectionIntakeSelect.value = prevCollectionIntake;

    const firstIntake = state.intakes.find((i) => String(i.id) === String(invoiceIntakeSelect.value)) || state.intakes[0];
    if (firstIntake) {
      if (!$('invoice-buyer-name').value) $('invoice-buyer-name').value = firstIntake.clientName || '';
      if (!$('invoice-buyer-tax-id').value) $('invoice-buyer-tax-id').value = firstIntake.clientCreditCode || '';
      if (!$('collection-payer-name').value) $('collection-payer-name').value = firstIntake.clientName || '';
    }

    collectionInvoiceSelect.replaceChildren();
    const blankOpt = node('option', '不绑定特定发票（先款后票 / 预收款）');
    blankOpt.value = '';
    collectionInvoiceSelect.append(blankOpt);
    for (const inv of state.invoices) {
      const opt = node('option', `${inv.invoiceAppNo || inv.invoiceNumber || inv.id} · ${inv.matterTitle || inv.buyerName}（${formatYuanFromCents(inv.amountCents)}）`);
      opt.value = String(inv.id);
      collectionInvoiceSelect.append(opt);
    }
    if (prevCollectionInvoice) collectionInvoiceSelect.value = prevCollectionInvoice;

    const invTbody = $('invoice-list');
    invTbody.replaceChildren();
    if (state.invoices.length === 0) {
      const tr = node('tr');
      const td = node('td', '暂无发票记录。', 'hint');
      td.colSpan = 9;
      tr.append(td);
      invTbody.append(tr);
    } else {
      for (const inv of state.invoices) {
        const tr = node('tr');
        // 申请单号与发票号分两行（数电票号码 20 位，并排会把操作列挤出可视区）
        const noTd = node('td', inv.invoiceAppNo || `INV-${inv.id}`);
        if (inv.invoiceNumber) noTd.append(node('div', inv.invoiceNumber, 'invoice-number'));
        tr.append(
          noTd,
          node('td', withGroup(inv.matterTitle, inv.departmentName), 'cell-text'),
          node('td', INVOICE_TYPE_LABELS[inv.invoiceType] || inv.invoiceType || '数电专票'),
          node('td', `${inv.buyerName || '-'} ${inv.buyerTaxId ? '· ' + inv.buyerTaxId : ''}`, 'cell-text'),
          node('td', L('panel.t.amountTax', '{0}（税额 {1}）', formatYuanFromCents(inv.amountCents), formatYuanFromCents(inv.taxAmountCents))),
          node('td', formatYuanFromCents(inv.collectedAmountCents))
        );

        const statusTd = node('td');
        const statusMap = {
          PENDING: ['待开票', 'badge-yellow'],
          PENDING_APPROVAL: ['待开票', 'badge-yellow'],
          ISSUED: ['已开票 · 待回款', 'badge-neutral'],
          PARTIALLY_PAID: ['已开票 · 部分回款', 'badge-yellow'],
          PAID: ['已全额回款', 'badge-green'],
          VOIDED: ['已作废', 'badge-red'],
          RED_INVOICED: ['已红冲', 'badge-red']
        };
        const [stLabel, stCls] = statusMap[inv.status] || [inv.status || '待开票', 'badge-neutral'];
        statusTd.append(node('span', stLabel, `badge ${stCls}`));
        tr.append(statusTd);

        tr.append(node('td', inv.externalErpRef ? L('panel.t.synced', '已同步 ({0})', inv.externalErpRef) : (inv.externalSyncStatus || '待同步')));

        const actionTd = node('td');
        const needsIssue = inv.status === 'PENDING' || inv.status === 'PENDING_APPROVAL' || (!inv.invoiceNumber && inv.status !== 'PAID' && inv.status !== 'VOIDED');
        if (needsIssue) {
          // 发票号码由开票系统/税务平台返回，必须如实填写；以前这里写死了占位号码 SD-xxxxxx
          const numberInput = document.createElement('input');
          numberInput.type = 'text';
          numberInput.className = 'invoice-number-input';
          numberInput.setAttribute('placeholder', L('billing.invoiceNumberPlaceholder', '发票号码'));
          numberInput.setAttribute('aria-label', L('billing.invoiceNumberPlaceholder', '发票号码'));
          const issueBtn = node('button', '确认开票', 'btn-issue-invoice');
          issueBtn.type = 'button';
          issueBtn.addEventListener('click', () => runAction(issueBtn, async (epoch) => {
            const invoiceNumber = numberInput.value.trim();
            if (!/^[0-9A-Za-z-]{8,32}$/.test(invoiceNumber)) {
              notice(L('billing.invoiceNumberRequired', '请填写开票系统返回的发票号码（数电票为 20 位数字）'), true);
              numberInput.focus();
              return;
            }
            await request('issueInvoice', { invoiceId: inv.id, invoiceNumber });
            if (epoch !== state.epoch) return;
            await loadOverview(epoch);
            notice(L('panel.t.issued', '已确认开具数电发票：{0}', inv.invoiceAppNo || inv.id));
          }));
          // 号码框放在「申请单号 / 发票号」这一格（开出后号码就显示在这里），操作列只留按钮，表格不被撑宽
          noTd.append(numberInput);
          actionTd.append(issueBtn);
        } else if (!['VOIDED', 'RED_INVOICED'].includes(inv.status)) {
          actionTd.append(node('span', '已开具', 'hint'));
        }
        // 作废（未开出）/ 红冲（已开出）：不可撤销，点两次才执行。计时账单撤销前须先作废或红冲对应发票。
        if (!['VOIDED', 'RED_INVOICED'].includes(inv.status)) {
          const red = !needsIssue;
          const voidBtn = node('button', red ? L('billing.redInvoice', '红冲') : L('billing.voidInvoice', '作废'), 'btn-void-invoice');
          voidBtn.type = 'button';
          let armed = false;
          voidBtn.addEventListener('click', () => {
            if (!armed) {
              armed = true;
              voidBtn.textContent = red ? L('billing.confirmRed', '再点一次确认红冲') : L('billing.confirmVoid', '再点一次确认作废');
              voidBtn.classList.add('danger');
              return;
            }
            runAction(voidBtn, async (epoch) => {
              await request('voidInvoice', { invoiceId: inv.id, mode: red ? 'RED_INVOICED' : 'VOIDED' });
              if (epoch !== state.epoch) return;
              await loadOverview(epoch);
              notice(L('billing.voided', '已处理发票申请：{0}', inv.invoiceAppNo || inv.id));
            });
          });
          actionTd.append(voidBtn);
        }
        tr.append(actionTd);
        invTbody.append(tr);
      }
    }

    const colTbody = $('collection-list');
    colTbody.replaceChildren();
    if (state.collections.length === 0) {
      const tr = node('tr');
      const td = node('td', '暂无收费到账流水记录。', 'hint');
      td.colSpan = 9;
      tr.append(td);
      colTbody.append(tr);
    } else {
      for (const col of state.collections) {
        const tr = node('tr');
        tr.append(
          node('td', col.collectionNo || `COL-${col.id}`),
          node('td', col.matterTitle || col.intakeNo || '-', 'cell-text'),
          node('td', col.invoiceAppNo || (col.invoiceId ? `#${col.invoiceId}` : '未绑定发票')),
          node('td', col.payerName || '-', 'cell-text'),
          node('td', formatYuanFromCents(col.amountCents)),
          node('td', PAYMENT_METHOD_LABELS[col.paymentMethod] || col.paymentMethod || '对公转账'),
          node('td', col.bankVoucherNo || '-'),
          node('td', col.receivedDate || '-'),
          node('td', col.reconciliationStatus === 'RECONCILED' || col.reconciliationStatus === 'EXTERNAL_SYNCED' ? '已核销' : (col.reconciliationStatus || '已入账'))
        );
        colTbody.append(tr);
      }
    }
  }

  function renderDashboardTab() {
    const d = state.dashboard || {};
    const kpis = d.kpi || d.kpis || d.firmSummary || d.summary || d;
    const aging = d.arAging || kpis.arAging || {};

    const kpiContainer = $('dashboard-kpis');
    kpiContainer.replaceChildren();

    const makeKpi = (label, value, sub) => {
      const card = node('div', null, 'kpi-card');
      card.append(
        node('div', label, 'kpi-label'),
        node('strong', value, 'kpi-value'),
        node('div', sub, 'kpi-sub')
      );
      return card;
    };

    const activeMatters = kpis.activeMatterCount ?? kpis.activeCases ?? kpis.activeMatters ?? state.intakes.filter((i) => i.status === 'APPROVED_FILED').length;
    const totalIntakes = kpis.totalIntakeCount ?? kpis.totalCases ?? state.intakes.length;
    const unitCount = kpis.activeUnitCount ?? kpis.activeUnits ?? kpis.unitCount ?? (d.units ? d.units.length : 0);
    const avgWi = kpis.avgWorkloadIndex ?? kpis.averageWorkloadIndex ?? NO_VALUE;
    const totalContracted = kpis.totalContractedCents ?? kpis.contractedCents ?? 0;
    const totalBilled = kpis.totalBilledCents ?? kpis.billedCents ?? 0;
    const totalCollected = kpis.totalCollectedCents ?? kpis.collectedCents ?? 0;
    const totalAr = kpis.totalOutstandingCents ?? kpis.totalArCents ?? kpis.outstandingArCents ?? Math.max(0, totalBilled - totalCollected);
    const billingRate = kpis.billingRatePercent ?? (totalContracted > 0 ? (totalBilled * 100) / totalContracted : 0);
    const billedColRate = kpis.billedCollectionRatePercent ?? kpis.collectionRatePercent ?? (totalBilled > 0 ? (totalCollected * 100) / totalBilled : 0);
    const contractColRate = kpis.contractCollectionRatePercent ?? (totalContracted > 0 ? (totalCollected * 100) / totalContracted : 0);

    const bucket0To30 = aging.under30DaysCents ?? aging.within30DaysCents ?? aging.bucket0To30Cents ?? 0;
    const bucket30To90 = aging.days30To90Cents ?? aging.bucket30To90Cents ?? 0;
    const bucketOver90 = aging.over90DaysCents ?? aging.bucketOver90Cents ?? 0;

    kpiContainer.append(
      makeKpi('在办正式案件 / 累计收案', L('panel.t.mattersOfTotal', '{0} 件 / {1} 件', activeMatters, totalIntakes), scoped('工作台与立项中心全所实时汇总', 'access.kpi.activeSubLocal', '仅统计本机台账中与你相关的收案', 'access.kpi.activeSubDevice', '本机台账实时汇总')),
      makeKpi('活跃律师与平均负荷', L('panel.t.lawyersLoad', '{0} 名 · 负荷 {1}', unitCount, avgWi), '综合主办、协办、待办与近30日工时'),
      makeKpi(scoped('全所签约合同总额', 'access.kpi.contractedLocal', '我的签约合同总额', 'access.kpi.contractedDevice', '本机签约合同总额'), formatYuanFromCents(totalContracted), L('panel.t.approx', '折合 {0}', formatWanFromCents(totalContracted))),
      makeKpi('已开票总额与开票率', formatYuanFromCents(totalBilled), `${tx(scoped('全所开票率', 'access.kpi.billingRateLocal', '我的开票率', 'access.kpi.billingRateDevice', '本机开票率'))} ${formatPercent(billingRate)}`),
      makeKpi('已到账实收与回收率', formatYuanFromCents(totalCollected), L('panel.t.collectionRates', '账单回收率 {0} · 合同回款率 {1}', formatPercent(billedColRate), formatPercent(contractColRate))),
      makeKpi('待收账款（AR）与账龄结构', formatYuanFromCents(totalAr), L('panel.t.aging', '<30天 {0} | 30-90天 {1} | >90天 {2}', formatYuanFromCents(bucket0To30), formatYuanFromCents(bucket30To90), formatYuanFromCents(bucketOver90)))
    );

    // 1. 业务分类统计（沿用 departmentName 台账字段，不代表团队层级）
    const deptTbody = $('dept-table');
    deptTbody.replaceChildren();
    const departments = d.departments || [];
    if (departments.length === 0) {
      const tr = node('tr');
      const td = node('td', '暂无业务分类统计数据。', 'hint');
      td.colSpan = 10;
      tr.append(td);
      deptTbody.append(tr);
    } else {
      for (const dept of departments) {
        const tr = node('tr');
        const wi = Number(dept.avgWorkloadIndex ?? dept.workloadIndex ?? 0);
        const contracted = dept.contractedCents ?? dept.totalContractedCents ?? 0;
        const billed = dept.billedCents ?? dept.totalBilledCents ?? 0;
        const collected = dept.collectedCents ?? dept.totalCollectedCents ?? 0;
        const ar = dept.outstandingArCents ?? dept.arCents ?? dept.totalOutstandingCents ?? Math.max(0, billed - collected);
        const bColRate = dept.billedCollectionRatePercent ?? dept.collectionRatePercent ?? (billed > 0 ? (collected * 100) / billed : 0);
        const cColRate = dept.contractCollectionRatePercent ?? (contracted > 0 ? (collected * 100) / contracted : 0);

        const wiTd = node('td');
        wiTd.append(workloadBadge(dept.workloadBand || dept.workloadStatus, wi));

        tr.append(
          node('td', tx(dept.departmentName || dept.name) || '-'),
          node('td', dept.headLawyerName || dept.leadName || '主办律师'),
          node('td', L('panel.t.people', '{0} 人', dept.unitCount ?? dept.lawyerCount ?? 0)),
          node('td', L('panel.t.matters', '{0} 件', dept.activeMatterCount ?? dept.activeCaseCount ?? dept.caseCount ?? dept.matterCount ?? 0)),
          wiTd,
          node('td', formatYuanFromCents(contracted)),
          node('td', formatYuanFromCents(billed)),
          node('td', formatYuanFromCents(collected)),
          node('td', `${formatPercent(bColRate)} / ${formatPercent(cColRate)}`),
          node('td', formatYuanFromCents(ar))
        );
        deptTbody.append(tr);
      }
    }

    // 2. 主办律师统计（teamLeads 按主办律师归组，不代表团队层级）
    const leadTbody = $('lead-table');
    leadTbody.replaceChildren();
    const leads = d.teamLeads || [];
    if (leads.length === 0) {
      const tr = node('tr');
      const td = node('td', '暂无主办律师统计数据。', 'hint');
      td.colSpan = 11;
      tr.append(td);
      leadTbody.append(tr);
    } else {
      for (const lead of leads) {
        const tr = node('tr');
        const contracted = lead.contractedCents ?? lead.totalContractedCents ?? 0;
        const billed = lead.billedCents ?? lead.totalBilledCents ?? 0;
        const collected = lead.collectedCents ?? lead.totalCollectedCents ?? 0;
        const colRate = lead.billedCollectionRatePercent ?? lead.collectionRatePercent ?? (billed > 0 ? (collected * 100) / billed : 0);
        const passRate = lead.conflictPassRatePercent ?? lead.firstPassConflictRatePercent ?? lead.firstPassRatePercent;
        const cycleHours = lead.avgFilingHours ?? lead.avgCycleHours;

        tr.append(
          node('td', lead.leadLawyerName || lead.leadName || lead.name || '-'),
          node('td', tx(lead.departmentName || lead.department) || '-'),
          node('td', L('panel.t.people', '{0} 人', lead.teamSize ?? lead.unitCount ?? 1)),
          node('td', L('panel.t.matters', '{0} 件', lead.leadMatterCount ?? lead.leadCaseCount ?? lead.caseCount ?? lead.activeMatterCount ?? 0)),
          node('td', L('panel.t.load', '负荷 {0}', lead.teamAvgWorkloadIndex ?? lead.avgWorkloadIndex ?? NO_VALUE)),
          node('td', formatYuanFromCents(contracted)),
          node('td', formatYuanFromCents(billed)),
          node('td', formatYuanFromCents(collected)),
          node('td', formatPercent(colRate)),
          node('td', passRate == null ? NO_VALUE : formatPercent(passRate)),
          node('td', cycleHours == null ? NO_VALUE : L('panel.t.hours', '{0} 小时', Number(cycleHours).toFixed(1)))
        );
        leadTbody.append(tr);
      }
    }

    // 3. 律师个人统计（units 的每一行对应一位用户）
    const unitTbody = $('unit-table');
    unitTbody.replaceChildren();
    const units = d.units || [];
    if (units.length === 0) {
      const tr = node('tr');
      const td = node('td', '暂无律师工作负荷数据。', 'hint');
      td.colSpan = 10;
      tr.append(td);
      unitTbody.append(tr);
    } else {
      for (const u of units) {
        const tr = node('tr');
        const wi = Number(u.workloadIndex ?? 0);
        const contracted = u.contractedCents ?? u.personalContractedCents ?? 0;
        const collected = u.collectedCents ?? u.personalCollectedCents ?? 0;
        const billed = u.billedCents ?? contracted;
        const colRate = u.collectionRatePercent ?? u.billedCollectionRatePercent ?? (billed > 0 ? (collected * 100) / billed : 0);

        const wiTd = node('td');
        wiTd.append(workloadBadge(u.workloadBand || u.workloadStatus, wi));

        tr.append(
          node('td', u.userName || u.lawyerName || u.displayName || u.name || '-'),
          node('td', u.role || u.title || '主办律师'),
          node('td', tx(u.departmentName || u.department) || '-'),
          node('td', L('panel.t.matters', '{0} 件', u.leadMatterCount ?? u.leadCaseCount ?? u.leadMatters ?? 0)),
          node('td', L('panel.t.matters', '{0} 件', u.coMatterCount ?? u.coCaseCount ?? u.coMatters ?? 0)),
          node('td', L('panel.t.tasks', '待办 {0} / 逾期 {1}', u.openTaskCount ?? 0, u.overdueTaskCount ?? 0)),
          node('td', L('panel.t.hours', '{0} 小时', Number(u.activeHours30d ?? u.activeHours ?? 0).toFixed(1))),
          wiTd,
          node('td', `${formatYuanFromCents(contracted)} / ${formatYuanFromCents(collected)}`),
          node('td', formatPercent(colRate))
        );
        unitTbody.append(tr);
      }
    }
  }

  function renderAll() {
    renderHeader();
    renderIntakeList();
    renderConflictTab();
    renderFinanceTab();
    renderDashboardTab();
  }

  function collectIntakePayload() {
    const title = $('intake-title').value.trim();
    const practiceArea = $('intake-practice-area').value;
    const departmentName = $('intake-department').value.trim() || tx('争议解决');
    const leadLawyerName = $('intake-lead-lawyer').value.trim() || (state.self?.displayName || '主办律师');
    const feeMode = $('intake-fee-mode').value;
    const clientName = $('intake-client-name').value.trim();
    const clientCreditCode = $('intake-client-code').value.trim();
    const counterpartyName = $('intake-counterparty-name').value.trim();
    const counterpartyCreditCode = $('intake-counterparty-code').value.trim();
    const relatedPartyName = $('intake-related-name').value.trim();
    const relatedPartyRole = $('intake-related-role').value;
    const contractAmountWan = Number($('intake-contract-amount').value || 0);
    const contractAmountCents = Math.round(contractAmountWan * 10000 * 100);
    const contingencyRatePercent = Number($('intake-contingency-rate').value || 0);
    const contingencyRateBps = Math.round(contingencyRatePercent * 100);

    const relatedParties = relatedPartyName
      ? [{ role: relatedPartyRole, name: relatedPartyName, creditCode: '' }]
      : [];

    return {
      clientId: Number($('intake-client-id')?.value) || undefined,
      title,
      practiceArea,
      departmentName,
      leadLawyerName,
      feeMode,
      clientName,
      clientCreditCode,
      counterpartyName,
      counterpartyCreditCode,
      relatedPartyName,
      relatedPartyRole,
      relatedParties,
      relatedPartiesJson: JSON.stringify(relatedParties),
      contractAmountWan,
      contractAmountYuan: contractAmountWan * 10000,
      contractAmountCents,
      contingencyRatePercent,
      contingencyRateBps
    };
  }

  async function loadOverview(epoch = state.epoch) {
    const data = await request('overview', {});
    if (epoch !== state.epoch) return;
    normalizeOverview(data || {});
    state.restricted = Boolean(data?.restricted);
    state.localLedger = Boolean(data?.localLedger);
    renderAll();
    const banner = $('restrictedBanner');
    if (banner) {
      banner.hidden = !data?.restricted;
      banner.textContent = data?.restricted
        ? (window.AWD_LAWFIRM_T?.('access.restricted') || '无权查看全所数据：仅显示与你相关的收案、放行、发票与回款。全所收费台账与看板仅限律所管理员。')
        : '';
    }
  }

  // 面板文案多语言（dev-board QA post-0.85）：中文原文对照 l10n/*.json 的 panel.s.* 词条，翻成当前语言；
  // 带数字的句子在代码里用 L('panel.t.*')。词条表由 build.sh 生成到 expenses-l10n.js。zh-CN 原样显示。
  let zhToKey = null;
  // 台账行「案件（业务分类）」：业务分类是收案时的词条值，按界面语言翻译；括号随语言用全角或半角
  function withGroup(title, group) {
    const g = tx(group) || '-';
    return String(uiLocale).startsWith('zh') ? `${title || '-'}（${g}）` : `${title || '-'} (${g})`;
  }

  function tx(s) {
    if (!s || typeof s !== 'string' || uiLocale === 'zh-CN') return s;
    const table = window.AWD_LAWFIRM_EXPENSE_L10N || {};
    if (!zhToKey) {
      zhToKey = new Map();
      for (const [k, v] of Object.entries(table['zh-CN'] || {})) if (k.startsWith('panel.s.')) zhToKey.set(v, k);
    }
    const trimmed = s.trim();
    const key = trimmed && zhToKey.get(trimmed);
    if (!key) return s;
    const out = table[uiLocale]?.[key] ?? table['en-US']?.[key];
    return out ? s.replace(trimmed, () => (window.awd?.brandText || String)(out)) : s;
  }
  function translateSubtree(root) {
    if (!root) return;
    const walk = document.createTreeWalker(root, NodeFilter.SHOW_ELEMENT | NodeFilter.SHOW_TEXT);
    let curr = walk.currentNode;
    while (curr) {
      if (curr.nodeType === Node.TEXT_NODE) {
        const next = tx(curr.nodeValue);
        if (next !== curr.nodeValue) curr.nodeValue = next;
      } else if (curr.nodeType === Node.ELEMENT_NODE) {
        for (const attr of ['placeholder', 'aria-label', 'title']) {
          const val = curr.getAttribute?.(attr);
          if (val) {
            const next = tx(val);
            if (next !== val) curr.setAttribute(attr, next);
          }
        }
      }
      curr = walk.nextNode();
    }
  }
  const PAGE_TITLE = document.title + ' · [[brand]]';
  let localeObserverReady = false;
  function applyLocale(ctx) {
    let lang = ctx?.language || ctx?.locale || '';
    if (!lang) {
      try { lang = localStorage.getItem('checkba_locale') || localStorage.getItem('awd_locale') || ''; } catch {}
    }
    const table = window.AWD_LAWFIRM_EXPENSE_L10N || {};
    uiLocale = !lang ? 'zh-CN' : table[lang] ? lang : String(lang).toLowerCase().startsWith('zh') ? 'zh-CN' : 'en-US';
    document.title = (window.awd?.brandText || String)(tx(PAGE_TITLE));
    if (uiLocale === 'zh-CN') return;
    document.documentElement.lang = uiLocale;
    // 「业务分类」默认值是可编辑的输入值，不在文本节点里，单独换成当前语言
    const group = $('intake-department');
    if (group && group.value === '争议解决') group.value = tx('争议解决');
    translateSubtree(document.body);
    if (!localeObserverReady && typeof MutationObserver !== 'undefined') {
      localeObserverReady = true;
      const obs = new MutationObserver((mutations) => {
        for (const m of mutations) {
          if (m.type === 'characterData') {
            const next = tx(m.target.nodeValue);
            if (next !== m.target.nodeValue) m.target.nodeValue = next;
          } else if (m.type === 'attributes') {
            const val = m.target.getAttribute?.(m.attributeName);
            if (val) {
              const next = tx(val);
              if (next !== val) m.target.setAttribute(m.attributeName, next);
            }
          } else {
            for (const n of m.addedNodes) translateSubtree(n);
          }
        }
      });
      obs.observe(document.body, { subtree: true, childList: true, characterData: true, attributes: true, attributeFilter: ['placeholder', 'aria-label', 'title'] });
    }
  }

  async function reload() {
    const epoch = ++state.epoch;
    try {
      const ctx = await awd.call('context.get', {});
      if (epoch !== state.epoch) return;
      state.context = ctx || {};
      applyLocale(state.context);
      await loadOverview(epoch);
      if (epoch === state.epoch) notice('');
    } catch (err) {
      if (epoch === state.epoch) notice(failureMessage(err), true);
    }
  }

  // Bind navigation tabs
  for (const tabKey of ['intake', 'clients', 'conflict', 'finance', 'dashboard', 'expense', 'hourly', 'cloud']) {
    const btn = $(`tab-${tabKey}`);
    if (btn) {
      btn.addEventListener('click', () => switchTab(tabKey));
    }
  }

  // Bind header buttons
  $('seed-demo').addEventListener('click', () => runAction($('seed-demo'), async (epoch) => {
    const res = await requestWithFallback('seedDemo', 'seedDemoData', { force: true });
    if (epoch !== state.epoch) return;
    if (res && (res.intakes || res.dashboard)) {
      normalizeOverview(res);
      renderAll();
    } else {
      await loadOverview(epoch);
    }
    notice('已加载典型律所全流程样板数据（含红黄绿利冲案例、站内信放行单、数电票与业务看板）。');
  }));

  // 其他页签（如计时收费的客户确认）改动了发票台账：静默重读，失败不打扰当前页面
  window.addEventListener('lawfirm:ledger-changed', () => { loadOverview(state.epoch).catch(() => {}); });

  $('refresh-data').addEventListener('click', () => runAction($('refresh-data'), async (epoch) => {
    await loadOverview(epoch);
    notice('数据已刷新。');
  }));

  // Bind Tab 1: Conflict Preview & Intake Submit
  $('btn-preview-conflict').addEventListener('click', () => runAction($('btn-preview-conflict'), async (epoch) => {
    const payload = collectIntakePayload();
    if (!payload.clientName && !payload.counterpartyName) {
      throw new Error('请至少填写委托人或对方当事人名称后再执行利冲预检。');
    }
    const result = await requestWithFallback('conflictPreview', 'precheckConflict', payload);
    if (epoch !== state.epoch) return;
    renderConflictPreview(result);
    notice('已完成全所利益冲突与收费合规预检。');
  }));

  $('btn-submit-intake').addEventListener('click', () => runAction($('btn-submit-intake'), async (epoch) => {
    const payload = collectIntakePayload();
    if (!payload.title) throw new Error('请填写案件/专项名称。');
    if (!payload.clientName) throw new Error('请填写委托人/客户名称。');
    const result = await request('submitIntake', payload);
    if (epoch !== state.epoch) return;
    const previewData = result?.conflictResult || result?.conflictCheck || ((result?.riskLevel || result?.conflictRiskLevel) ? result : null);
    if (previewData) {
      renderConflictPreview(previewData);
    }
    $('intake-form').reset();
    await loadOverview(epoch);
    notice(L('panel.t.intakeSubmitted', '已提交收案申请「{0}」，利益冲突审查流已启动。', payload.title));
  }));

  $('intake-form').addEventListener('submit', (e) => {
    e.preventDefault();
    $('btn-submit-intake').click();
  });

  // Bind Tab 3: Submit Invoice & Record Collection & ERP Sync
  $('btn-submit-invoice').addEventListener('click', () => runAction($('btn-submit-invoice'), async (epoch) => {
    const intakeId = Number($('invoice-intake-id').value || 0) || null;
    const invoiceType = $('invoice-type').value;
    const taxRateBps = Number($('invoice-tax-rate').value || 600);
    const amountYuan = Number($('invoice-amount-yuan').value || 0);
    const amountCents = Math.round(amountYuan * 100);
    const buyerName = $('invoice-buyer-name').value.trim();
    const buyerTaxId = $('invoice-buyer-tax-id').value.trim();
    const buyerBankAccount = $('invoice-buyer-bank').value.trim();
    const recipientEmail = $('invoice-recipient-email').value.trim();

    if (!buyerName) throw new Error('请填写购买方名称（客户抬头）。');
    if (amountCents <= 0) throw new Error('申请开票金额必须大于 0。');

    await request('submitInvoice', {
      intakeId,
      invoiceType,
      taxRateBps,
      amountYuan,
      amountCents,
      buyerName,
      buyerTaxId,
      buyerBankAccount,
      recipientEmail
    });
    if (epoch !== state.epoch) return;
    $('invoice-form').reset();
    await loadOverview(epoch);
    notice(L('panel.t.invoiceSubmitted', '已提交发票申请：{0}（¥{1}）。', buyerName, amountYuan.toLocaleString(uiLocale)));
  }));

  $('btn-record-collection').addEventListener('click', () => runAction($('btn-record-collection'), async (epoch) => {
    const intakeId = Number($('collection-intake-id').value || 0) || null;
    const invoiceId = $('collection-invoice-id').value ? Number($('collection-invoice-id').value) : null;
    const payerName = $('collection-payer-name').value.trim();
    const amountYuan = Number($('collection-amount-yuan').value || 0);
    const amountCents = Math.round(amountYuan * 100);
    const paymentMethod = $('collection-payment-method').value;
    const bankVoucherNo = $('collection-voucher-no').value.trim();
    const receivedDate = $('collection-received-date').value;

    if (!payerName) throw new Error('请填写付款方名称。');
    if (amountCents <= 0) throw new Error('到账实收金额必须大于 0。');

    await request('recordCollection', {
      intakeId,
      invoiceId,
      payerName,
      amountYuan,
      amountCents,
      paymentMethod,
      bankVoucherNo,
      receivedDate
    });
    if (epoch !== state.epoch) return;
    $('collection-form').reset();
    await loadOverview(epoch);
    notice(L('panel.t.collectionRecorded', '已登记收费到账：{0}（¥{1}）。', payerName, amountYuan.toLocaleString(uiLocale)));
  }));

  $('btn-sync-erp').addEventListener('click', () => runAction($('btn-sync-erp'), async (epoch) => {
    const res = await request('syncErp', { provider: 'KINGDEE_YONYOU_CSV' });
    if (epoch !== state.epoch) return;
    const banner = $('erp-sync-banner');
    banner.replaceChildren();
    banner.hidden = false;
    const syncedCount = res?.syncedInvoiceCount ?? res?.syncedCount ?? state.invoices.length;
    const voucherRef = res?.batchRef || res?.externalErpRef || res?.erpSystem || 'ERP-KD-YY-20261015';
    banner.append(
      node('strong', L('panel.t.erpDone', '财务系统对账完成（批次号：{0}）', voucherRef)),
      node('p', res?.summary || L('panel.t.erpSynced', '已同步 {0} 笔发票与收款核销台账至金蝶/用友标准凭证接口。', syncedCount), 'hint')
    );
    await loadOverview(epoch);
    notice('已与财务系统（金蝶/用友）完成凭证同步与核销。');
  }));

  $('btn-export-ledger').addEventListener('click', () => runAction($('btn-export-ledger'), async (epoch) => {
    const res = await requestWithFallback('exportCsv', 'syncErp', { provider: 'KINGDEE_YONYOU_CSV', mode: 'EXPORT_CSV' });
    if (epoch !== state.epoch) return;
    const banner = $('erp-sync-banner');
    banner.replaceChildren();
    banner.hidden = false;
    const csvSample = typeof res?.csv === 'string' ? res.csv.split('\n').slice(0, 3).join(' | ') : null;
    banner.append(
      node('strong', L('panel.t.csvReady', '标准财务台账 CSV 已生成（{0}）', res?.filename || 'lawfirm-finance-ledger.csv')),
      node('p', csvSample || res?.csvPreview || res?.summary || '包含单据编号、案件案号、客户税号、含税额、不含税额、税额、实收核销额与账龄分段。', 'hint')
    );
    notice('已生成金蝶/用友标准财务台账。');
  }));

  // Listen for direct window postMessage navigation as fallback
  window.addEventListener('message', (event) => {
    const msg = event.data;
    if (!msg) return;
    if (msg.type === 'lawfirm.navigate' && msg.tab) {
      switchTab(msg.tab);
    } else if (msg.type === 'event' && msg.event === 'lawfirm.navigate' && msg.data?.tab) {
      switchTab(msg.data.tab);
    }
  });

  // Check initial URL query parameter ?tab=...
  try {
    const urlParams = new URLSearchParams(window.location.search);
    const initialTab = urlParams.get('tab');
    if (initialTab) switchTab(initialTab);
  } catch { /* ignore */ }

  // 宿主切换界面语言时会向面板推一条 { type: 'theme', language }。各页签的文案在启动时按语言取好，
  // 所以语言变了就整页重载（停在当前页签），各模块从握手里拿到新语言重新渲染。
  let shownLanguage = null;
  window.addEventListener('message', (event) => {
    if (event.source !== window.parent) return;
    const msg = event.data;
    if (!msg || msg.awd !== 1 || msg.type !== 'theme' || !msg.language) return;
    if (shownLanguage && msg.language !== shownLanguage) {
      shownLanguage = msg.language;
      const current = document.querySelector('[role="tab"][aria-selected="true"]')?.id?.replace(/^tab-/, '');
      const url = new URL(window.location.href);
      if (current) url.searchParams.set('tab', current);
      (window.AWD_LAWFIRM_RELOAD || ((u) => window.location.replace(u)))(url.toString());
    }
  });

  awd.ready().then((ctx) => {
    shownLanguage = ctx?.language || null;
    if (ctx?.initialTab) switchTab(ctx.initialTab);
    for (const evt of ['project.switched', 'account.changed']) {
      awd.events.on(evt, reload);
    }
    awd.events.on('lawfirm.navigate', (data) => {
      if (data && data.tab) switchTab(data.tab);
    });
    return reload();
  }).catch((err) => notice(failureMessage(err), true));
}());
