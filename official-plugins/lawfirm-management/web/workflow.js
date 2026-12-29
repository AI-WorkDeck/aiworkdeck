// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
(function () {
  'use strict';
  const $ = id => document.getElementById(id);
  const request = (action, params = {}) => awd.call('lawfirm.request', { action, params });
  const labels = { PENDING: '待本人接受', ACCEPTED: '已接受', DECLINED: '已拒绝', REVOKED: '已撤销',
    PENDING_LAWYER_CLEARANCE: '待关联律师确认', PENDING_COMMITTEE_REVIEW: '待指定委员终审',
    APPROVED: '已通过', APPROVED_WITH_WALL: '附条件通过', REJECTED: '已拒绝' };
  let data = null, epoch = 0, selectedId = '', pending = null, draftId = null, recoveryHost = false;
  const members = new Map();
  $('workflow-practice').replaceChildren(...[...$('intake-practice-area').options].map(option => option.cloneNode(true)));
  const element = (tag, text, cls) => { const el = document.createElement(tag); if (text != null) el.textContent = text; if (cls) el.className = cls; return el; };
  const status = text => { $('workflow-status').textContent = text || ''; };
  const L = (key, fallback, ...args) => {
    let text = window.AWD_LAWFIRM_T?.(key);
    if (!text || text === key) text = fallback;
    return text.replace(/\{(\d+)\}/g, (m, i) => (args[i] ?? m));
  };
  // Never show a raw account id: use the name the server resolved, then the verified-member list, then a neutral label.
  function name(id, resolved) { return resolved || members.get(Number(id))?.name || L('access.colleague', '同所同事'); }
  const riskLabel = risk => L(`access.risk.${risk}`, risk);
  const supports = action => recoveryHost && data?.capabilities?.includes(action);
  const stateKeys = { WITHDRAWN: ['access.workflow.withdrawn', '已撤回'], PENDING_LAWYER_CLEARANCE: ['panel.t.cloudPendingLawyer', labels.PENDING_LAWYER_CLEARANCE],
    PENDING_COMMITTEE_REVIEW: ['panel.t.cloudPendingCommittee', labels.PENDING_COMMITTEE_REVIEW] };
  const stateLabel = state => stateKeys[state] ? L(...stateKeys[state]) : labels[state] || state;
  function recoveryButton(label, actionName, run) {
    const button = element('button', label); button.type = 'button'; button.dataset.action = actionName;
    button.addEventListener('click', () => action(button, async started => {
      button.setAttribute('aria-busy', 'true');
      try { await run(started); } finally { button.removeAttribute('aria-busy'); }
    }));
    return button;
  }
  function confirmAction(button, container, role, message, label, run) {
    container.querySelector(`[data-role="${role}"]`)?.remove();
    const box = element('div', null, 'client-confirm'); box.dataset.role = role;
    box.setAttribute('role', 'group');box.setAttribute('aria-label', label);
    const cancel = element('button', L('client.cancel', '取消')); cancel.type = 'button';
    const dismiss = () => { box.remove();button.disabled = false;button.focus(); };
    cancel.addEventListener('click', dismiss);
    box.addEventListener('keydown', event => { if (event.key === 'Escape' && !cancel.disabled) { event.preventDefault();dismiss(); } });
    const ok = recoveryButton(label, role === 'revoke-confirm' ? 'confirm-revoke' : 'confirm-withdraw', async started => {
      cancel.disabled = true;
      try { await run(started); } finally { if (box.isConnected) cancel.disabled = false; }
    });
    box.append(element('p', message), cancel, ok);container.append(box);button.disabled = true;cancel.focus();
  }
  // The server decides who may take over; it does not tell the administrator who takes part in the application.
  const eligible = record => (data.committee || []).filter(a => (record.eligibleCommitteeIds || []).includes(a.member.userId)).map(a => a.member);
  function assignmentControl(container, records, all) {
    const candidates = eligible(records[0]).filter(m => records.every(r => eligible(r).some(other => other.userId === m.userId)));
    if (!candidates.length) { container.append(element('p', L('access.workflow.noReviewer', '暂无可接任的委员，请先指派另一位同事并由其接受。'), 'hint'));return; }
    const label = element('label', L('access.workflow.target', '改派给'));
    const select = element('select');select.dataset.role = 'reassign-target';
    for (const m of candidates) { const option = element('option', m.name);option.value = m.userId;select.append(option); }
    label.append(select);container.append(label);
    const button = recoveryButton(all ? L('access.workflow.reassignAll', '全部改派（{0} 件）', records.length) : L('access.workflow.reassign', '改派'),
      all ? 'reassign-all' : 'reassign', async started => {
        select.disabled = true;
        try {
          await request('workflowReassign', { committeeId: Number(select.value), records: records.map(r => ({ recordId: r.id, expectedVersion: r.version })) });
          if (started === epoch) { await refresh(started);status(L('access.workflow.reassigned', '已改派 {0} 件审批。', records.length)); }
        } finally { if (select.isConnected) select.disabled = false; }
      });
    container.append(button);
  }
  function renderReassignments() {
    $('workflow-content').querySelector('[data-role="reassignment-queue"]')?.remove();
    if (!data.self.firmAdmin || !supports('workflowReassign')) return;
    const section = element('section');section.dataset.role = 'reassignment-queue';
    section.append(element('h3', L('access.workflow.pending', '待批事项改派')));
    const groups = new Map();
    for (const record of data.reassignmentQueue || []) {
      if (!groups.has(record.committeeId)) groups.set(record.committeeId, []);
      groups.get(record.committeeId).push(record);
    }
    if (!groups.size) section.append(element('p', L('access.workflow.empty', '暂无待批事项。'), 'hint'));
    for (const records of groups.values()) {
      const group = element('details');group.open = groups.size === 1;
      group.append(element('summary', L('access.workflow.assigned', '{0} 名下待批 {1} 件', name(records[0].committeeId, records[0].committeeName), records.length)));
      assignmentControl(group, records, true);
      for (const record of records) {
        const row = element('div', null, 'workflow-assignment-row');row.dataset.recordId = record.id;
        row.append(element('p', `${record.title} · ${stateLabel(record.status)}`));assignmentControl(row, [record], false);group.append(row);
      }
      section.append(group);
    }
    $('workflow-appointments').after(section);
  }
  function prepareResubmission(record) {
    // Keep an unresolved send intact; a withdrawn record can always be opened again after it resolves.
    if (pending) { status(L('access.workflow.pendingSend', '请先确认当前申请是否已发送，再重新填写。'));return; }
    draftId = null;selectedId = ''; $('workflow-form').reset();
    for (const input of $('workflow-form').querySelectorAll('input,textarea,select')) input.disabled = false;
    for (const [field, key] of [['title', 'title'], ['client', 'clientName'], ['counterparty', 'counterpartyName']])
      $(`workflow-${field}`).value = record[key] || '';
    if ([...$('workflow-practice').options].some(o => o.value === record.practiceArea)) $('workflow-practice').value = record.practiceArea;
    if (record.leadId) {
      if (![...$('workflow-lead').options].some(o => o.value === String(record.leadId))) {
        const option = element('option', name(record.leadId, record.leadName));option.value = record.leadId;$('workflow-lead').append(option);
      }
      $('workflow-lead').value = record.leadId;
    }
    $('workflow-consent').checked = false;$('workflow-revise').hidden = true;
    $('workflow-submit').textContent = L('access.workflow.resubmit', '重新提交');
    status(L('access.workflow.resubmitHint', '请重新选择委员、核对征询对象和内容后提交。原申请保留。'));
    $('workflow-form').closest('details').open = true; // collapsed by default: without this the button appears to do nothing
    $('workflow-title').scrollIntoView?.({ block: 'nearest' });$('workflow-title').focus();
  }
  async function action(button, fn) {
    if (button.disabled) return;
    button.disabled = true;
    const top = document.getElementById('notice'); if (top) top.textContent = '';
    const started = epoch;
    try { await fn(started); } catch (e) { if (started === epoch) status(e?.message || '操作未完成，请重试'); }
    finally { if (button.isConnected) button.disabled = false; }
  }
  function fill(id, rows, empty = false) {
    const select = $(id), value = select.value;
    select.replaceChildren();
    if (empty) { const opt = element('option', '不另行指定'); opt.value = ''; select.append(opt); }
    for (const row of rows) { const opt = element('option', `${row.name}（已核验账户）`); opt.value = row.userId; select.append(opt); }
    if ([...select.options].some(o => o.value === value)) select.value = value;
  }
  function choices() {
    const rows = [...members.values()];
    fill('workflow-lead', rows); fill('workflow-appointee', rows); fill('workflow-related', rows, true);
    fill('workflow-committee', (data?.committee || []).filter(a => a.state === 'ACCEPTED' && a.member.userId !== data.self.userId).map(a => a.member));
  }
  function decisionButton(label, container, actionName, params, commentInput) {
    const button = element('button', label); button.type = 'button';
    button.addEventListener('click', () => {
      // C22：意见必填时就在意见框旁提示并聚焦，不把提示放到页面顶部（看不见）
      if (commentInput && !commentInput.value.trim()) { commentRequired(commentInput); return; }
      action(button, async started => {
      const comment = commentInput?.value.trim();
      await request(actionName, { ...params, ...(commentInput ? { comment } : {}) });
      if (started === epoch) await refresh(started);
    }); }); container.append(button); return button;
  }
  function commentRequired(input) {
    let hint = input.nextElementSibling?.classList.contains('field-error') ? input.nextElementSibling : null;
    if (!hint) {
      hint = element('p', null, 'field-error'); hint.setAttribute('role', 'alert'); input.after(hint);
      input.addEventListener('input', () => { if (input.value.trim()) { hint.remove(); input.removeAttribute('aria-invalid'); } });
    }
    hint.textContent = L('access.commentRequired', '请先填写本人核查意见，再选择放行或拒绝。');
    input.setAttribute('aria-invalid', 'true');
    input.focus();
  }
  function render() {
    $('workflow-content').hidden = false;
    $('workflow-admin').hidden = !data.self.firmAdmin;
    members.set(data.self.userId, data.self);
    const isCommittee = (data.committee || []).some(a => a.member.userId === data.self.userId && a.state === 'ACCEPTED');
    const badge = $('self-badge'), mark = ` · ${L('access.role.committee', '利冲委员')}`;
    badge.dataset.committee = isCommittee ? '1' : '';
    badge.textContent = badge.textContent.replace(mark, '') + (isCommittee ? mark : '');
    for (const a of data.committee || []) members.set(a.member.userId, a.member);
    choices();
    const appointments = $('workflow-appointments'); appointments.replaceChildren();
    for (const a of data.committee || []) {
      const card = element('article', null, 'card'); card.dataset.recordId = a.id;
      card.append(element('strong', `利冲委员：${a.member.name} · ${labels[a.state] || a.state}`));
      if (a.member.userId === data.self.userId && a.state === 'PENDING') {
        card.append(element('p', '指派尚未生效。请由你本人决定是否接受，已读消息不会代替接受。', 'hint'));
        decisionButton('接受委员指派', card, 'workflowAppointmentDecision', { recordId: a.id, expectedVersion: a.version, decision: 'ACCEPTED' });
        decisionButton('拒绝委员指派', card, 'workflowAppointmentDecision', { recordId: a.id, expectedVersion: a.version, decision: 'DECLINED' });
      }
      if (data.self.firmAdmin && ['PENDING', 'ACCEPTED'].includes(a.state)) {
        const button = element('button', L('access.workflow.revoke', '撤销委员指派'));button.type = 'button';card.append(button);
        button.addEventListener('click', () => confirmAction(button, card, 'revoke-confirm',
          !supports('workflowReassign') ? L('access.workflow.revokeOnly', '撤销后，该成员将不能再审批。当前版本不支持改派，其名下待批事项会停住，建议升级后再撤销。')
            : Number.isFinite(a.pendingCount) ? L('access.workflow.revokeCount', '该委员名下有 {0} 件待批，撤销后请改派。', a.pendingCount)
            : L('access.workflow.revokeUnknown', '撤销后，该成员将不能再审批。请核对其待批事项并安排改派。'),
          L('access.workflow.revoke', '撤销委员指派'), async started => {
            await request('workflowAppoint', { userId: a.member.userId, decision: 'REVOKE' });
            if (started === epoch) await refresh(started);
          }));
      }
      appointments.append(card);
    }
    const records = $('workflow-records'); records.replaceChildren();
    if (!data.records?.length) records.append(element('p', '暂无与你有关的云端利冲申请。', 'hint'));
    for (const record of data.records || []) {
      const card = element('article', null, 'card'); card.dataset.recordId = record.id; card.tabIndex = -1;
      card.append(element('h3', record.title), element('p', `${stateLabel(record.status)} · ${L('access.risk.line', '风险提示 {0}', riskLabel(record.risk))}`));
      if (record.consultationContext) {
        const context = record.consultationContext;
        const details = element('section'); details.setAttribute('aria-label', '本次申请核查信息');
        details.append(element('strong', `本次征询申请：${context.title}`), element('p', `本次申请委托人：${context.clientName}；对方：${context.counterpartyName || '未填写'}`));
        card.append(details);
      } else if (record.clientName != null) card.append(element('p', `委托人：${record.clientName}；对方：${record.counterpartyName || '未填写'}`));
      for (const c of record.clearances || []) {
        const section = element('section');
        section.append(element('strong', `${name(c.targetId, c.targetName)} · ${labels[c.decision] || c.decision}`), element('p', c.summary));
        if (c.comment) section.append(element('p', `本人意见：${c.comment}`));
        if (c.targetId === data.self.userId && c.decision === 'PENDING' && record.status === 'PENDING_LAWYER_CLEARANCE') {
          const comment = element('textarea'); comment.maxLength = 2000; comment.setAttribute('aria-label', '本人利冲核查意见'); section.append(comment);
          for (const [decision, label] of [['APPROVED', '本人确认放行'], ['APPROVED_WITH_WALL', '附条件放行'], ['REJECTED', '本人拒绝放行']])
            decisionButton(label, section, 'workflowClearance', { recordId: record.id, decision }, comment);
        }
        card.append(section);
      }
      if (record.canReview) {
        card.append(element('p', '请核查本案及关联律师意见后终审。系统风险提示不能代替委员判断；附条件放行需要核实条件已落实。', 'hint'));
        const comment = element('textarea'); comment.maxLength = 2000; comment.setAttribute('aria-label', '委员终审意见'); card.append(comment);
        const version = supports('workflowReassign') ? { expectedVersion: record.version } : {};
        decisionButton('本人终审通过', card, 'workflowReview', { recordId: record.id, ...version, decision: 'APPROVED' }, comment);
        decisionButton('本人终审拒绝', card, 'workflowReview', { recordId: record.id, ...version, decision: 'REJECTED' }, comment);
      }
      if (supports('workflowWithdraw') && record.canWithdraw) {
        const button = element('button', L('access.workflow.withdraw', '撤回申请'));button.type = 'button';button.dataset.action = 'withdraw';card.append(button);
        button.addEventListener('click', () => confirmAction(button, card, 'withdraw-confirm',
          L('access.workflow.withdrawConfirm', '撤回后停止本次审批，原申请和已作出的意见会保留。'), L('access.workflow.withdraw', '撤回申请'), async started => {
            await request('workflowWithdraw', { recordId: record.id, expectedVersion: record.version });
            if (started === epoch) await refresh(started);
          }));
      }
      if (record.status === 'WITHDRAWN' && record.applicantId === data.self.userId)
        card.append(recoveryButton(L('access.workflow.resubmit', '重新提交'), 'resubmit', async () => prepareResubmission(record)));
      if (record.decisionComment) card.append(element('p', `终审意见：${record.decisionComment}`));
      records.append(card);
    }
    renderReassignments();
    if (selectedId) {
      const card = [...$('cloud-workflow').querySelectorAll('[data-record-id]')].find(el => el.dataset.recordId === selectedId);
      if (card) { card.scrollIntoView?.({ block: 'nearest' }); card.focus?.(); }
      else status('该记录当前不可见，请确认账户及律所权限。');
    }
  }
  async function refresh(started = epoch) {
    const result = await request('workflowOverview');
    if (started !== epoch) return;
    if (!result?.self?.userId || !Array.isArray(result.records)) throw new Error('云端协作响应不完整，请重试');
    data = result; status('云端协作已更新。仅显示本人有权查看的记录。'); render();
  }
  $('workflow-refresh').addEventListener('click', () => action($('workflow-refresh'), refresh));
  $('workflow-lookup').addEventListener('click', () => action($('workflow-lookup'), async started => {
    const result = await request('workflowLookup', { identifier: $('workflow-identifier').value.trim() });
    if (started !== epoch) return;
    if (!result?.member?.userId) throw new Error('未能核验该账户');
    members.set(result.member.userId, result.member); choices(); status(`已核验同所账户：${result.member.name}`);
  }));
  $('workflow-appoint').addEventListener('click', () => action($('workflow-appoint'), async started => {
    await request('workflowAppoint', { userId: Number($('workflow-appointee').value) });
    if (started === epoch) await refresh(started);
  }));
  $('workflow-form').addEventListener('submit', event => { event.preventDefault(); action($('workflow-submit'), async started => {
    if (!pending) {
      if (!$('workflow-consent').checked) throw new Error('请确认发送范围后提交');
      const related = Number($('workflow-related').value), summary = $('workflow-summary').value.trim();
      if (related && !summary) throw new Error('请填写仅向该律师发送的关联案件摘要');
      draftId ||= crypto.randomUUID();
      pending = { requestId: draftId, title: $('workflow-title').value.trim(), clientName: $('workflow-client').value.trim(),
        counterpartyName: $('workflow-counterparty').value.trim(), practiceArea: $('workflow-practice').value, leadId: Number($('workflow-lead').value),
        committeeId: Number($('workflow-committee').value), related: related ? [{ userId: related, summary }] : [] };
      if (!pending.title || !pending.clientName || !pending.leadId || !pending.committeeId) { pending = null; throw new Error('请填写案件、委托人，并选择真实主办律师和已接受的委员'); }
      if (pending.leadId === pending.committeeId) { pending = null; throw new Error('主办律师不能终审自己的申请，请选择另一位委员'); }
    }
    for (const input of $('workflow-form').querySelectorAll('input,textarea,select')) input.disabled = true;
    $('workflow-submit').textContent = '重试同一申请';
    $('workflow-revise').hidden = false;
    const result = await request('workflowSubmit', pending);
    if (started !== epoch) return;
    pending = null; draftId = null; selectedId = result.id; $('workflow-revise').hidden = true;
    for (const input of $('workflow-form').querySelectorAll('input,textarea,select')) input.disabled = false;
    $('workflow-form').reset(); $('workflow-submit').textContent = '发送利冲协作申请';
    await refresh(started);
  }); });
  $('workflow-revise').addEventListener('click', () => {
    pending = null;
    for (const input of $('workflow-form').querySelectorAll('input,textarea,select')) input.disabled = false;
    $('workflow-submit').textContent = '重新发送同一申请';
    status('仍沿用同一发送编号。如果上次已成功，修改后的内容会被拒绝，请刷新查看原记录。');
  });
  function reset() {
    epoch++; data = null; pending = null; draftId = null; selectedId = ''; members.clear(); $('workflow-content').hidden = true;
    for (const input of $('workflow-form').querySelectorAll('input,textarea,select')) input.disabled = false;
    $('workflow-form').reset(); $('workflow-records').replaceChildren(); $('workflow-appointments').replaceChildren();
    $('workflow-submit').textContent = '发送利冲协作申请'; $('workflow-revise').hidden = true;
    status('账户或项目已切换，请重新连接云端协作。');
  }
  function navigate(target) {
    if (typeof target?.recordId !== 'string' || !/^[0-9a-f-]{36}$/i.test(target.recordId)) return;
    selectedId = target.recordId; $('tab-conflict').click(); action($('workflow-refresh'), refresh);
  }
  awd.ready().then(context => {
    recoveryHost = context?.capabilities?.includes('lawfirm.workflowRecovery') === true;
    awd.events.on('lawfirm.navigate', navigate);
    awd.events.on('account.changed', reset); awd.events.on('project.switched', reset);
  }).catch(error => status(error?.message || '宿主连接失败'));
}());
