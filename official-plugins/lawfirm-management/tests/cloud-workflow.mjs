// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { webcrypto } from 'node:crypto';
const { JSDOM } = createRequire(new URL('../../../frontend/package.json', import.meta.url))('jsdom');
const html = readFileSync(new URL('../web/index.html', import.meta.url), 'utf8');
const script = readFileSync(new URL('../web/workflow.js', import.meta.url), 'utf8');
const tick = async () => { for (let i = 0; i < 6; i++) await new Promise(resolve => setImmediate(resolve)); };
const id = '12345678-1234-1234-1234-123456789012';
async function harness({ self = { userId: 11, name: '合成申请人', firmAdmin: false }, failFirst = false, hostRecovery = true } = {}) {
  const dom = new JSDOM(html, { url: 'https://plugin.test', runScripts: 'outside-only' });
  Object.defineProperty(dom.window, 'crypto', { value: webcrypto });
  const calls = [], listeners = new Map();
  const data = { self, committee: [{ id, version: 7, member: { userId: 33, name: '合成委员' }, state: self.userId === 33 ? 'PENDING' : 'ACCEPTED' }], records: [] };
  dom.window.awd = { ready: async () => ({ capabilities: hostRecovery ? ['lawfirm.workflowRecovery'] : [] }), events: { on: (name, fn) => listeners.set(name, fn) }, call: async (method, payload) => {
    calls.push(JSON.parse(JSON.stringify(payload)));
    if (payload.action === 'workflowOverview') return data;
    if (payload.action === 'workflowLookup') return { member: { userId: 22, name: '合成关联律师' } };
    if (payload.action === 'workflowSubmit') {
      if (failFirst) { failFirst = false; throw new Error('合成网络断开，请重试'); }
      return { id: payload.params.requestId };
    }
    if (payload.action === 'workflowAppointmentDecision') { data.committee[0].state = payload.params.decision; return {}; }
    return {};
  } };
  dom.window.eval(script); await tick();
  const $ = key => dom.window.document.getElementById(key);
  return { dom, $, calls, listeners, data, refresh: async () => { $('workflow-refresh').click(); await tick(); } };
}
test('cloud controls use verified identities, require explicit send consent, and do not change legacy finance', async t => {
  const h = await harness(); t.after(() => h.dom.window.close());
  assert.equal(h.calls.length, 0, 'opening the plugin does not upload a local case');
  await h.refresh(); assert.equal(h.$('workflow-admin').hidden, true);
  h.$('workflow-identifier').value = 'synthetic@example.test'; h.$('workflow-lookup').click(); await tick();
  h.$('workflow-title').value = '合成案件'; h.$('workflow-client').value = '合成委托人';
  h.$('workflow-related').value = '22'; h.$('workflow-summary').value = '仅给本人核查的摘要';
  h.$('workflow-form').dispatchEvent(new h.dom.window.Event('submit', { cancelable: true })); await tick();
  assert.equal(h.calls.filter(x => x.action === 'workflowSubmit').length, 0);
  h.$('workflow-consent').checked = true;
  h.$('workflow-form').dispatchEvent(new h.dom.window.Event('submit', { cancelable: true })); await tick();
  const sent = h.calls.find(x => x.action === 'workflowSubmit').params;
  assert.equal(sent.leadId, 11); assert.equal(sent.committeeId, 33); assert.equal(sent.related[0].userId, 22);
  assert.equal(sent.related[0].summary, '仅给本人核查的摘要'); assert.ok(h.$('panel-finance'));
});
test('unknown send result retries same request ID and payload; editing still cannot duplicate committed request', async t => {
  const h = await harness({ failFirst: true }); t.after(() => h.dom.window.close()); await h.refresh();
  h.$('workflow-title').value = '合成案件'; h.$('workflow-client').value = '合成委托人'; h.$('workflow-consent').checked = true;
  const submit = async () => { h.$('workflow-form').dispatchEvent(new h.dom.window.Event('submit', { cancelable: true })); await tick(); };
  await submit(); assert.equal(h.$('workflow-title').disabled, true); assert.match(h.$('workflow-status').textContent, /重试/);
  await submit(); const sends = h.calls.filter(x => x.action === 'workflowSubmit');
  assert.deepEqual(sends[0].params, sends[1].params); assert.equal(h.$('workflow-title').disabled, false);
});
test('notification navigation only reads; appointment acceptance requires the recipient button', async t => {
  const h = await harness({ self: { userId: 33, name: '合成委员', firmAdmin: false } }); t.after(() => h.dom.window.close());
  h.listeners.get('lawfirm.navigate')({ tab: 'conflicts', recordId: id }); await tick();
  assert.ok(h.calls.every(c => c.action === 'workflowOverview'));
  const accept = [...h.$('workflow-appointments').querySelectorAll('button')].find(b => b.textContent === '接受委员指派');
  assert.ok(accept); accept.click(); await tick();
  assert.equal(h.calls.filter(c => c.action === 'workflowAppointmentDecision').length, 1);
  assert.equal(h.calls.find(c => c.action === 'workflowAppointmentDecision').params.expectedVersion, 7);
  assert.equal(h.data.committee[0].state, 'ACCEPTED');
  h.listeners.get('account.changed')(); assert.equal(h.$('workflow-content').hidden, true); assert.equal(h.$('workflow-appointments').textContent, '');
});
test('consulted lawyer sees the current application parties before personally confirming', async t => {
  const h = await harness({ self: { userId: 22, name: '合成关联律师', firmAdmin: false } });
  t.after(() => h.dom.window.close());
  h.data.records = [{ id, title: '合成新业务', status: 'PENDING_LAWYER_CLEARANCE', risk: 'YELLOW',
    consultationContext: { title: '合成新业务', clientName: '本次合成委托人', counterpartyName: '本次合成对方' },
    clearances: [{ targetId: 22, decision: 'PENDING', summary: '仅本人可见的旧案核查摘要' }] }];
  await h.refresh();
  const context = h.$('workflow-records').querySelector('[aria-label="本次申请核查信息"]');
  assert.match(context.textContent, /合成新业务/); assert.match(context.textContent, /本次合成委托人/); assert.match(context.textContent, /本次合成对方/);
  h.$('workflow-records').querySelector('textarea').value = '本人对照双方信息后确认';
  [...h.$('workflow-records').querySelectorAll('button')].find(b => b.textContent === '本人确认放行').click(); await tick();
  assert.deepEqual(h.calls.find(c => c.action === 'workflowClearance').params,
    { recordId: id, decision: 'APPROVED', comment: '本人对照双方信息后确认' });
});
test('clearance rows show the colleague name from the server, never a raw account id; risk is localized', async t => {
  const h = await harness({ self: { userId: 11, name: '合成申请人', firmAdmin: false } });
  t.after(() => h.dom.window.close());
  const table = {}; new Function('window', readFileSync(new URL('../web/expenses-l10n.js', import.meta.url), 'utf8'))({ get AWD_LAWFIRM_EXPENSE_L10N() { return table; }, set AWD_LAWFIRM_EXPENSE_L10N(v) { Object.assign(table, v); } });
  h.dom.window.AWD_LAWFIRM_T = key => table['zh-CN'][key] ?? key;
  h.data.records = [{ id, title: '合成案件', status: 'PENDING_LAWYER_CLEARANCE', risk: 'GREEN',
    clearances: [{ targetId: 3, targetName: '合成同事', decision: 'PENDING', summary: 's' }, { targetId: 4, decision: 'PENDING', summary: 's' }] }];
  await h.refresh();
  const text = h.$('workflow-records').textContent;
  assert.match(text, /合成同事 · 待本人接受/); assert.doesNotMatch(text, /账户 \d/);
  assert.match(text, /同所同事/); assert.match(text, /风险提示 绿色/); assert.doesNotMatch(text, /GREEN/);
});
test('committee badge only for accepted members; successful submit clears the form; stale top notice is cleared', async t => {
  const h = await harness({ self: { userId: 33, name: '合成委员', firmAdmin: false } });
  t.after(() => h.dom.window.close());
  h.$('notice').textContent = '旧提示';
  h.data.committee[0].state = 'PENDING'; await h.refresh();
  assert.doesNotMatch(h.$('self-badge').textContent, /利冲委员/);
  assert.equal(h.$('notice').textContent, '', 'top notice cleared by a later action');
  h.data.committee[0].state = 'ACCEPTED'; await h.refresh();
  assert.match(h.$('self-badge').textContent, /利冲委员/);
  const lead = await harness(); t.after(() => lead.dom.window.close()); await lead.refresh();
  lead.$('workflow-title').value = '合成案件'; lead.$('workflow-client').value = '合成委托人'; lead.$('workflow-consent').checked = true;
  lead.$('workflow-form').dispatchEvent(new lead.dom.window.Event('submit', { cancelable: true })); await tick();
  assert.equal(lead.calls.filter(x => x.action === 'workflowSubmit').length, 1);
  assert.equal(lead.$('workflow-title').value, ''); assert.equal(lead.$('workflow-client').value, ''); assert.equal(lead.$('workflow-consent').checked, false);
});
test('C22: an empty required comment is flagged next to the comment box, not at the top of the page', async t => {
  const h = await harness({ self: { userId: 22, name: '合成关联律师', firmAdmin: false } });
  t.after(() => h.dom.window.close());
  h.data.records = [{ id, title: '合成新业务', status: 'PENDING_LAWYER_CLEARANCE', risk: 'YELLOW',
    clearances: [{ targetId: 22, decision: 'PENDING', summary: '核查摘要' }] }];
  await h.refresh();
  const box = h.$('workflow-records').querySelector('textarea');
  const before = h.$('workflow-status').textContent;
  [...h.$('workflow-records').querySelectorAll('button')].find(b => b.textContent === '本人确认放行').click(); await tick();
  const hint = box.nextElementSibling;
  assert.ok(hint?.classList.contains('field-error'), 'hint sits right after the comment box');
  assert.equal(hint.getAttribute('role'), 'alert');
  assert.match(hint.textContent, /核查意见/);
  assert.equal(box.getAttribute('aria-invalid'), 'true');
  assert.equal(h.dom.window.document.activeElement, box);
  assert.equal(h.$('workflow-status').textContent, before, 'top status line is not used');
  assert.equal(h.calls.some(c => c.action === 'workflowClearance'), false);
  box.value = '本人核查后确认'; box.dispatchEvent(new h.dom.window.Event('input'));
  assert.equal(box.nextElementSibling?.classList.contains('field-error'), false);
});

test('revoking a committee member confirms the pending count without forcing reassignment first', async t => {
  const h = await harness({ self: { userId: 11, name: '合成管理员', firmAdmin: true } });
  t.after(() => h.dom.window.close());
  h.data.capabilities = ['workflowReassign', 'workflowWithdraw'];
  h.data.committee[0].pendingCount = 2;
  await h.refresh();
  [...h.$('workflow-appointments').querySelectorAll('button')].find(b => b.textContent === '撤销委员指派').click();
  await tick();
  assert.equal(h.calls.some(c => c.action === 'workflowAppoint'), false, 'opening confirmation does not revoke');
  const confirmation = h.$('workflow-appointments').querySelector('[data-role="revoke-confirm"]');
  assert.ok(confirmation);assert.match(confirmation.textContent, /2.*待批.*撤销后请改派/);
  confirmation.querySelector('[data-action="confirm-revoke"]').click();await tick();
  assert.deepEqual(h.calls.find(c => c.action === 'workflowAppoint').params, { userId: 33, decision: 'REVOKE' });
  assert.equal(h.calls.some(c => c.action === 'workflowReassign'), false);
});

test('administrator can reassign all displayed pending applications using their observed versions', async t => {
  const h = await harness({ self: { userId: 11, name: '合成管理员', firmAdmin: true } });
  t.after(() => h.dom.window.close());
  h.dom.window.AWD_LAWFIRM_T = key => key === 'panel.t.cloudPendingLawyer' ? 'Awaiting lawyer' : key;
  h.data.capabilities = ['workflowReassign', 'workflowWithdraw'];
  h.data.committee.push({ id: 'replacement', version: 1, member: { userId: 44, name: '合成接任委员' }, state: 'ACCEPTED' });
  h.data.committee[0].state = 'REVOKED';
  h.data.reassignmentQueue = [
    { id, version: 3, title: '合成待批甲', status: 'PENDING_COMMITTEE_REVIEW', committeeId: 33, eligibleCommitteeIds: [44] },
    { id: '22345678-1234-1234-1234-123456789012', version: 5, title: '合成待批乙', status: 'PENDING_LAWYER_CLEARANCE', committeeId: 33, eligibleCommitteeIds: [44, 55] }
  ];
  await h.refresh();
  const queue = h.dom.window.document.querySelector('[data-role="reassignment-queue"]');
  assert.ok(queue);assert.match(queue.textContent, /合成待批甲/);
  assert.match(queue.textContent, /合成待批乙 · Awaiting lawyer/, 'the state follows the interface language');
  const target = queue.querySelector('[data-role="reassign-target"]');
  assert.deepEqual([...target.options].filter(o => o.value).map(o => o.value), ['44']);
  target.value = '44';
  queue.querySelector('[data-action="reassign-all"]').click();await tick();
  assert.deepEqual(h.calls.find(c => c.action === 'workflowReassign').params, {
    committeeId: 44, records: h.data.reassignmentQueue.map(r => ({ recordId: r.id, expectedVersion: r.version }))
  });
});

test('applicant withdrawal requires confirmation and carries the displayed version', async t => {
  const h = await harness();t.after(() => h.dom.window.close());
  h.data.capabilities = ['workflowReassign', 'workflowWithdraw'];
  h.data.records = [{ id, version: 4, title: '合成申请', clientName: '合成委托人', risk: 'GREEN', status: 'PENDING_COMMITTEE_REVIEW',
    applicantId: 11, leadId: 11, committeeId: 33, canWithdraw: true, clearances: [] }];
  await h.refresh();
  const withdraw = h.$('workflow-records').querySelector('[data-action="withdraw"]');
  assert.ok(withdraw);withdraw.click();await tick();
  assert.equal(h.calls.some(c => c.action === 'workflowWithdraw'), false);
  h.$('workflow-records').querySelector('[data-action="confirm-withdraw"]').click();await tick();
  assert.deepEqual(h.calls.find(c => c.action === 'workflowWithdraw').params, { recordId: id, expectedVersion: 4 });
});

test('a new panel on an older host keeps the existing workflow usable without sending unsupported actions', async t => {
  const h = await harness({ hostRecovery: false });t.after(() => h.dom.window.close());
  h.data.capabilities = ['workflowReassign', 'workflowWithdraw']; // A newer cloud can sit behind an older desktop relay.
  h.data.records = [{ id, version: 4, title: '合成申请', risk: 'GREEN', status: 'PENDING_COMMITTEE_REVIEW', applicantId: 11, canWithdraw: true, clearances: [] }];
  await h.refresh();
  assert.equal(h.dom.window.document.querySelector('[data-action="withdraw"]'), null);
  assert.equal(h.dom.window.document.querySelector('[data-action="reassign-all"]'), null);
  h.$('workflow-title').value = '兼容旧版';h.$('workflow-client').value = '合成委托人';h.$('workflow-consent').checked = true;
  h.$('workflow-form').dispatchEvent(new h.dom.window.Event('submit', { cancelable: true }));await tick();
  assert.equal(h.calls.filter(c => c.action === 'workflowSubmit').length, 1);
  assert.equal(h.calls.some(c => ['workflowWithdraw', 'workflowReassign'].includes(c.action)), false);
});

test('new host with an older cloud does not expose unsupported recovery controls', async t => {
  const h = await harness({ self: { userId: 11, name: '合成管理员', firmAdmin: true } });t.after(() => h.dom.window.close());
  await h.refresh();
  assert.equal(h.dom.window.document.querySelector('[data-role="reassignment-queue"]'), null);
  assert.equal(h.dom.window.document.querySelector('[data-action="withdraw"]'), null);
  const revoke = [...h.$('workflow-appointments').querySelectorAll('button')].find(b => b.textContent === '撤销委员指派');
  assert.ok(revoke);revoke.click();
  const message = h.$('workflow-appointments').querySelector('[data-role="revoke-confirm"] p').textContent;
  assert.match(message, /不支持改派/, 'the confirmation does not send the administrator to a control that is not there');
});

test('withdrawn application can prefill a fresh submission without restoring consent or reusing its ID', async t => {
  const h = await harness();t.after(() => h.dom.window.close());
  h.data.capabilities = ['workflowReassign', 'workflowWithdraw'];
  h.data.records = [{ id, version: 5, title: '撤回的合成申请', clientName: '合成客户', counterpartyName: '合成对方',
    status: 'WITHDRAWN', risk: 'GREEN', applicantId: 11, leadId: 11, committeeId: 33, clearances: [] }];
  await h.refresh();h.$('workflow-consent').checked = true;
  h.$('workflow-records').querySelector('[data-action="resubmit"]').click();await tick();
  assert.equal(h.$('workflow-form').closest('details').open, true, 'the prefilled form must be visible');
  assert.equal(h.$('workflow-title').value, '撤回的合成申请');assert.equal(h.$('workflow-client').value, '合成客户');
  assert.equal(h.$('workflow-consent').checked, false);assert.equal(h.calls.some(c => c.action === 'workflowSubmit'), false);
  h.$('workflow-consent').checked = true;
  h.$('workflow-form').dispatchEvent(new h.dom.window.Event('submit', { cancelable: true }));await tick();
  assert.notEqual(h.calls.find(c => c.action === 'workflowSubmit').params.requestId, id);
});

test('single reassignment offers only the reviewers the server lists; cancelling revocation sends nothing', async t => {
  const h = await harness({ self: { userId: 11, name: '合成管理员', firmAdmin: true } });t.after(() => h.dom.window.close());
  h.data.capabilities = ['workflowReassign', 'workflowWithdraw'];
  for (const userId of [22, 44, 55, 66]) h.data.committee.push({ id: String(userId), state: 'ACCEPTED', member: { userId, name: `Synthetic ${userId}` } });
  h.data.reassignmentQueue = [{ id, version: 2, title: '合成申请', status: 'PENDING_LAWYER_CLEARANCE', committeeId: 33, eligibleCommitteeIds: [44, 77] }];
  await h.refresh();
  const row = h.dom.window.document.querySelector('.workflow-assignment-row');
  assert.deepEqual([...row.querySelector('select').options].map(o => o.value), ['44']);
  row.querySelector('[data-action="reassign"]').click();await tick();
  assert.deepEqual(h.calls.find(c => c.action === 'workflowReassign').params, { committeeId: 44, records: [{ recordId: id, expectedVersion: 2 }] });
  [...h.$('workflow-appointments').querySelectorAll('button')].find(b => b.textContent === '撤销委员指派').click();
  const box = h.$('workflow-appointments').querySelector('[data-role="revoke-confirm"]');
  box.querySelector('button').click();await tick();
  assert.equal(h.calls.some(c => c.action === 'workflowAppoint'), false);
});

test('resubmission keeps the practice choice valid and names the lead lawyer', async t => {
  const h = await harness();t.after(() => h.dom.window.close());
  h.data.capabilities = ['workflowReassign', 'workflowWithdraw'];
  h.data.records = [{ id, version: 5, title: '撤回的合成申请', clientName: '合成客户', practiceArea: '', status: 'WITHDRAWN', risk: 'GREEN',
    applicantId: 11, leadId: 88, leadName: '合成主办', committeeId: 33, clearances: [] }];
  await h.refresh();
  h.$('workflow-records').querySelector('[data-action="resubmit"]').click();await tick();
  assert.notEqual(h.$('workflow-practice').selectedIndex, -1);
  assert.equal(h.$('workflow-lead').value, '88');
  assert.equal(h.$('workflow-lead').selectedOptions[0].textContent, '合成主办');
});
