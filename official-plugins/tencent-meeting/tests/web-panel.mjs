// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
const require = createRequire(new URL('../../../frontend/package.json', import.meta.url));
const { JSDOM } = require('jsdom');
const html = readFileSync(new URL('../web/index.html', import.meta.url), 'utf8');
const source = readFileSync(new URL('../web/panel.js', import.meta.url), 'utf8');
const tick = () => new Promise((resolve) => setImmediate(resolve));
const fixture = {
  status: { cliAvailable: true, loggedIn: true, userName: 'Synthetic User' },
  config: { lookbackDays: 30, excludeKeywords: [] },
  list: { meetings: [{ key: 'meeting-one', subject: '<img src=x onerror=alert(1)> 合成会议', meetingCode: '10001', startTime: 1791000000 }] },
  detail: { complete: true, errors: [], key: 'meeting-one', subject: '合成会议', paragraphs: [{ speaker: 'Synthetic speaker', text: 'PRIVATE_FIXTURE_TRANSCRIPT', startTime: '00:03' }], smartMinutes: '<script>PRIVATE_FIXTURE_MINUTES</script>' },
  export: { fileId: 17, fileName: '合成会议.md', path: '腾讯会议/合成会议.md' },
  sync: { count: 1, added: 1, errors: [] },
  logout: {}, login: { authorizeUrl: 'https://meeting.tencent.com/auth?code=synthetic' }
};
async function panel(options = {}) {
  const dom = new JSDOM(html, { runScripts: 'outside-only', url: 'https://plugin.invalid/' });
  const calls = [], chats = [], events = {}, timers = [];
  let context = { projectId: 1, language: 'zh-CN', ...options.context };
  dom.window.setTimeout = (callback, duration) => { const timer = { callback, duration }; timers.push(timer); return timer; };
  dom.window.clearTimeout = (timer) => { if (timer) timer.cancelled = true; };
  dom.window.awd = {
    ready: async () => context,
    tools: { invoke: async (name, args) => {
      const entry = { name, action: args.action, params: JSON.parse(args.json) }; calls.push(entry);
      const result = options.invoke ? await options.invoke(entry) : undefined;
      return typeof result === 'string' ? result : JSON.stringify({ success: true, data: result ?? fixture[entry.action] });
    } },
    chat: { send: async (prompt) => { chats.push(prompt); } },
    events: { on: (name, callback) => { events[name] = callback; } },
    call: async () => context
  };
  dom.window.eval(readFileSync(new URL('../web/panel-l10n.js', import.meta.url), 'utf8'));
  dom.window.eval(source); await tick();
  const $ = (id) => dom.window.document.getElementById(id);
  return {
    dom, $, calls, chats, timers,
    click: async (id) => { $(id).click(); await tick(); },
    select: async () => { dom.window.document.querySelector('.meeting').click(); await tick(); },
    switch: async (next) => { context = next; await events['project.switched'](); await tick(); },
    timer: async () => { const timer = timers.find((item) => !item.cancelled && !item.ran); if (!timer) return false; timer.ran = true; await timer.callback(); await tick(); return true; }
  };
}
test('initial load is passive and projectless state blocks all tool calls', async (t) => {
  const p = await panel({ context: { projectId: null } }); t.after(() => p.dom.window.close());
  assert.equal(p.calls.length, 0); assert.match(p.$('project-notice').textContent, /选择一个项目/);
  for (const id of ['refresh', 'login', 'sync', 'save-config']) await p.click(id);
  assert.equal(p.calls.length, 0);
});
test('manual connection check loads settings and searchable safe text; transcript and minutes remain text', async (t) => {
  const p = await panel(); t.after(() => p.dom.window.close());
  assert.equal(p.calls.length, 0); await p.click('refresh');
  assert.deepEqual(p.calls.map((call) => call.action), ['status', 'config', 'list']);
  assert.equal(p.dom.window.document.querySelectorAll('#meetings img').length, 0);
  p.$('search').value = 'unmatched'; p.$('search').dispatchEvent(new p.dom.window.Event('input'));
  assert.equal(p.dom.window.document.querySelectorAll('.meeting').length, 0);
  p.$('search').value = '10001'; p.$('search').dispatchEvent(new p.dom.window.Event('input'));
  await p.select(); assert.match(p.$('transcript').textContent, /PRIVATE_FIXTURE_TRANSCRIPT/);
  await p.click('minutes-tab'); assert.equal(p.$('minutes').hidden, false);
  assert.equal(p.$('minutes').querySelector('script'), null); assert.match(p.$('minutes').textContent, /PRIVATE_FIXTURE_MINUTES/);
});
test('AI actions export first and send only a short file reference with market skill prefix', async (t) => {
  const p = await panel(); t.after(() => p.dom.window.close());
  await p.click('refresh'); await p.select(); await p.click('draft-minutes'); await p.click('draft-todos');
  assert.equal(p.calls.filter((call) => call.action === 'export').length, 2);
  assert.equal(p.chats.length, 2); assert.match(p.chats[0], /^腾讯会议插件纪要/); assert.match(p.chats[1], /^腾讯会议插件待办/);
  for (const prompt of p.chats) {
    assert.ok(prompt.length < 4000); assert.match(prompt, /"fileId":"17"/); assert.match(prompt, /腾讯会议\/合成会议.md/);
    assert.doesNotMatch(prompt, /PRIVATE_FIXTURE/);
  }
});
test('failed exports never send AI requests or display raw backend errors', async (t) => {
  const p = await panel({ invoke: ({ action }) => action === 'export' ? JSON.stringify({ success: false, error: { token: 'SECRET_TOKEN_FIXTURE' } }) : undefined });
  t.after(() => p.dom.window.close()); await p.click('refresh'); await p.select(); await p.click('draft-minutes');
  assert.equal(p.chats.length, 0); assert.doesNotMatch(p.dom.window.document.body.textContent, /SECRET_TOKEN_FIXTURE/);
  assert.equal(p.$('feedback').dataset.error, 'true');
});
test('long actions poll the same job without relaunching it', async (t) => {
  const p = await panel({ invoke: ({ action, params }) => action === 'sync' && !params.jobId ? { pending: true, jobId: 'job-one' } : undefined });
  t.after(() => p.dom.window.close()); await p.click('refresh'); await p.click('sync');
  assert.equal(p.$('sync').disabled, true); assert.equal(p.timers.at(-1).duration, 3000); await p.timer();
  assert.deepEqual(p.calls.filter((call) => call.action === 'sync').map((call) => call.params), [{}, { jobId: 'job-one' }]);
  assert.equal(p.$('sync').disabled, false); assert.match(p.$('feedback').textContent, /同步完成/);
});
test('project switching discards pending export and does not send chat to another project', async (t) => {
  let resolveExport;
  const p = await panel({ invoke: ({ action }) => action === 'export' ? new Promise((resolve) => { resolveExport = resolve; }) : undefined });
  t.after(() => p.dom.window.close()); await p.click('refresh'); await p.select(); await p.click('draft-minutes');
  await p.switch({ projectId: 2, language: 'en-US' }); resolveExport(fixture.export); await tick();
  assert.equal(p.chats.length, 0); assert.equal(p.$('detail').hidden, true); assert.equal(p.$('meetings').children.length, 0);
  assert.doesNotMatch(p.dom.window.document.body.textContent, /PRIVATE_FIXTURE/); assert.equal(p.dom.window.document.documentElement.lang, 'en-US');
});
test('save settings validates the range and sends normalized exclusion words', async (t) => {
  const p = await panel(); t.after(() => p.dom.window.close());
  p.$('lookback').value = '0'; await p.click('save-config'); assert.equal(p.calls.length, 0);
  p.$('lookback').value = '91'; await p.click('save-config'); assert.equal(p.calls.length, 0);
  assert.equal(p.$('lookback').max, '90');
  p.$('lookback').value = '90'; p.$('exclude').value = ' internal \ninternal\ntest'; await p.click('save-config');
  assert.deepEqual(p.calls[0].params, { lookbackDays: 90, excludeKeywords: ['internal', 'test'] });
});
test('login links are copyable and status polling is bounded to the login wait', async (t) => {
  const p = await panel({ invoke: ({ action }) => action === 'status' ? { cliAvailable: true, loggedIn: false } : undefined });
  t.after(() => p.dom.window.close()); await p.click('login');
  assert.equal(p.$('authorization').hidden, false); assert.equal(p.$('authorize-url').readOnly, true);
  for (let i = 0; i < 111; i++) await p.timer();
  assert.equal(p.calls.filter((call) => call.action === 'status').length, 110);
  assert.match(p.$('login-wait').textContent, /已停止自动检查/); assert.equal(await p.timer(), false);
  await p.click('copy-url'); assert.match(p.$('feedback').textContent, /手动复制/);
});
test('authorization rejects non-Tencent URLs and English AI uses the correct skill prefix', async (t) => {
  const unsafe = await panel({ invoke: ({ action }) => action === 'login' ? { authorizeUrl: 'https://meeting.tencent.com.evil.invalid/auth' } : undefined });
  t.after(() => unsafe.dom.window.close()); await unsafe.click('login'); assert.equal(unsafe.$('authorization').hidden, true);
  const p = await panel({ context: { language: 'en-US' } }); t.after(() => p.dom.window.close());
  await p.click('refresh'); await p.select(); await p.click('draft-todos');
  assert.match(p.chats[0], /^Tencent Meeting plugin action items/); assert.equal(p.$('sync').textContent, 'Sync meetings');
});
test('a project switch stops a pending long-job poll and clears the authorization URL', async (t) => {
  const p = await panel({ invoke: ({ action }) => action === 'sync' ? { pending: true, jobId: 'job-one' } : undefined });
  t.after(() => p.dom.window.close()); await p.click('login'); await p.click('refresh'); await p.click('sync');
  await p.switch({ projectId: 2 }); await p.timer();
  assert.equal(p.calls.filter((call) => call.action === 'sync').length, 1); assert.equal(p.$('authorize-url').value, '');
});

test('long-job waiting stops after 90 polls and never relaunches the operation', async (t) => {
  const p = await panel({ invoke: ({ action }) => action === 'sync' ? { pending: true, jobId: 'job-stuck' } : undefined });
  t.after(() => p.dom.window.close()); await p.click('refresh'); await p.click('sync');
  for (let i = 0; i < 90; i++) await p.timer();
  const syncCalls = p.calls.filter((call) => call.action === 'sync');
  assert.equal(syncCalls.length, 91);
  assert.equal(syncCalls.filter((call) => !call.params.jobId).length, 1);
  assert.equal(p.$('sync').disabled, false); assert.match(p.$('feedback').textContent, /已停止等待/);
  assert.equal(await p.timer(), false);
});

test('sign out requires an explicit shared CLI confirmation and cancellation makes no tool call', async (t) => {
  const p = await panel(); t.after(() => p.dom.window.close()); await p.click('refresh'); await p.click('logout');
  assert.equal(p.$('logout-confirmation').hidden, false); assert.match(p.$('logout-confirmation').textContent, /本机共享/);
  assert.equal(p.calls.filter((call) => call.action === 'logout').length, 0);
  await p.click('cancel-logout'); assert.equal(p.$('logout-confirmation').hidden, true);
  assert.equal(p.calls.filter((call) => call.action === 'logout').length, 0);
  await p.click('logout'); await p.click('confirm-logout');
  assert.deepEqual(p.calls.find((call) => call.action === 'logout').params, { confirmed: true });
  assert.equal(p.$('logout-confirmation').hidden, true); assert.equal(p.$('sync').disabled, true);
});
test('incomplete meeting material is labelled, errors render as text, and export or AI actions are blocked', async (t) => {
  const p = await panel({ invoke: ({ action }) => action === 'detail' ? { ...fixture.detail, complete: false, errors: ['<img src=x> 合成读取失败'] } : undefined });
  t.after(() => p.dom.window.close()); await p.click('refresh'); await p.select();
  assert.equal(p.$('completeness').hidden, false); assert.match(p.$('completeness').textContent, /尚未完整读取/);
  assert.match(p.$('completeness').textContent, /合成读取失败/); assert.equal(p.$('completeness').querySelector('img'), null);
  for (const id of ['export', 'draft-minutes', 'draft-todos']) { assert.equal(p.$(id).disabled, true); await p.click(id); }
  assert.equal(p.calls.filter((call) => call.action === 'export').length, 0); assert.equal(p.chats.length, 0);
  await p.switch({ projectId: 2 }); assert.equal(p.$('completeness').hidden, true); assert.equal(p.$('completeness').textContent, '');
});

test('missing Node guidance is visible and checking again recovers without login', async (t) => {
  let installed = false;
  const p = await panel({ invoke: ({ action }) => action === 'status' && !installed
    ? { cliAvailable: false, loggedIn: false, message: '已找到腾讯会议 CLI，但未找到 Node.js。请安装后重新检查连接。' } : undefined });
  t.after(() => p.dom.window.close());
  await p.click('refresh');
  assert.match(p.$('connection-status').textContent, /未找到 Node.js/);
  assert.equal(p.$('login').disabled, true);
  installed = true;
  await p.click('refresh');
  assert.match(p.$('connection-status').textContent, /Synthetic User/);
  assert.equal(p.calls.filter(call => call.action === 'login').length, 0);
});


test('copy tries synchronous selection before a policy-blocked Clipboard API', async (t) => {
  const p = await panel(); t.after(() => p.dom.window.close()); await p.click('login');
  const copied = [];
  p.dom.window.document.execCommand = command => { assert.equal(command, 'copy'); copied.push(p.$('authorize-url').value); return true; };
  Object.defineProperty(p.dom.window.navigator, 'clipboard', { value: { writeText: () => { throw new Error('must not use blocked API'); } } });
  await p.click('copy-url');
  assert.deepEqual(copied, [fixture.login.authorizeUrl]);
  assert.match(p.$('feedback').textContent, /已复制/);
  assert.equal(p.$('feedback').dataset.error, 'false');
});

test('copy falls back to Clipboard API and never claims success when both copies fail', async (t) => {
  const p = await panel(); t.after(() => p.dom.window.close()); await p.click('login');
  const copied = []; let fail = false;
  p.dom.window.document.execCommand = () => false;
  Object.defineProperty(p.dom.window.navigator, 'clipboard', { value: { writeText: async text => { if (fail) throw new Error('blocked'); copied.push(text); } } });
  await p.click('copy-url');
  assert.deepEqual(copied, [fixture.login.authorizeUrl]);
  assert.match(p.$('feedback').textContent, /已复制/);
  fail = true; await p.click('copy-url');
  assert.match(p.$('feedback').textContent, /手动复制/);
  assert.doesNotMatch(p.$('feedback').textContent, /已复制/);
  assert.equal(p.$('feedback').dataset.error, 'true');
});

test('authorization survives a transient status failure and enables sync after the login process finishes', async (t) => {
  let checks = 0;
  const p = await panel({ invoke: ({ action }) => {
    if (action !== 'status') return;
    if (++checks === 1) throw new Error('temporary failure');
    return { cliAvailable: true, loggedIn: checks >= 3, loginPending: checks < 3 };
  } });
  t.after(() => p.dom.window.close()); await p.click('login');
  assert.equal(p.$('login').disabled, true);
  await p.timer(); assert.match(p.$('login-wait').textContent, /正在重试/);
  await p.timer(); assert.match(p.$('connection-status').textContent, /等待浏览器授权/);
  assert.equal(p.$('sync').disabled, true);
  await p.timer(); assert.match(p.$('connection-status').textContent, /已连接/);
  assert.equal(p.$('authorization').hidden, true); assert.equal(p.$('sync').disabled, false);
  assert.deepEqual(p.calls.slice(-2).map(call => call.action), ['config', 'list']);
});

test('returning from browser authorization rechecks without waiting for the next timer', async (t) => {
  const p = await panel(); t.after(() => p.dom.window.close()); await p.click('login');
  p.dom.window.dispatchEvent(new p.dom.window.Event('focus')); await tick();
  assert.equal(p.calls.filter(call => call.action === 'status').length, 1);
  assert.equal(p.$('authorization').hidden, true); assert.equal(p.$('sync').disabled, false);
});

test('reopening or switching projects can resume the existing authorization link and polling', async (t) => {
  let connected = false;
  const p = await panel({ invoke: ({ action }) => action === 'status'
    ? { cliAvailable: true, loggedIn: connected, loginPending: !connected } : undefined });
  t.after(() => p.dom.window.close());
  await p.click('refresh');
  assert.equal(p.$('login').disabled, false);
  assert.match(p.$('login').textContent, /继续授权/);
  await p.click('login');
  assert.equal(p.$('authorize-url').value, fixture.login.authorizeUrl);
  await p.switch({ projectId: 2, language: 'zh-CN' });
  await p.click('refresh'); await p.click('login');
  assert.equal(p.$('authorize-url').value, fixture.login.authorizeUrl);
  connected = true; await p.timer();
  assert.equal(p.$('sync').disabled, false); assert.equal(p.$('authorization').hidden, true);
});

test('a plugin reload without its old link keeps checking and explains how to finish authorization', async (t) => {
  let connected = false;
  const p = await panel({ invoke: ({ action }) => action === 'status'
    ? { cliAvailable: true, loggedIn: connected, loginPending: !connected }
    : action === 'login' ? { loginPending: true } : undefined });
  t.after(() => p.dom.window.close());
  await p.click('refresh'); await p.click('login');
  assert.match(p.$('feedback').textContent, /原浏览器/);
  assert.equal(p.$('feedback').dataset.error, 'false');
  assert.equal(p.$('authorization').hidden, true);
  connected = true; await p.timer();
  assert.equal(p.$('sync').disabled, false);
});

test('sidebar loads only account and sync settings, without reading or syncing meetings', async (t) => {
  const p = await panel({ context: { surface: 'sidebar' } }); t.after(() => p.dom.window.close());
  assert.equal(p.dom.window.document.body.dataset.surface, 'sidebar');
  assert.deepEqual(p.calls.map(call => call.action), ['status', 'config']);
  assert.match(p.$('connection-status').textContent, /Synthetic User/);
  assert.equal(p.calls.some(call => ['sync', 'login', 'list', 'detail'].includes(call.action)), false);
});

test('workspace opens saved meetings immediately and refreshes connection after sidebar authorization', async (t) => {
  let connected = false;
  const p = await panel({ context: { surface: 'workspace' }, invoke: ({ action }) => action === 'status'
    ? { cliAvailable: true, loggedIn: connected, loginPending: !connected } : undefined });
  t.after(() => p.dom.window.close());
  assert.equal(p.dom.window.document.body.dataset.surface, 'workspace');
  assert.deepEqual(p.calls.map(call => call.action), ['status', 'config', 'list']);
  assert.match(p.$('workspace-status').textContent, /左侧连接/);
  assert.equal(p.$('sync').disabled, true);
  assert.equal(p.timers.length, 0, 'workspace must not duplicate sidebar authorization polling');
  connected = true;
  p.dom.window.dispatchEvent(new p.dom.window.Event('focus')); await tick();
  assert.equal(p.$('sync').disabled, false);
  assert.match(p.$('workspace-status').textContent, /已连接/);
  assert.equal(p.calls.some(call => ['sync', 'login'].includes(call.action)), false);
});

test('selected meeting can retry incomplete reads and return to the filtered list', async (t) => {
  let complete = false;
  const p = await panel({ context: { surface: 'workspace' }, invoke: ({ action }) => action === 'detail'
    ? { ...fixture.detail, complete, errors: complete ? [] : ['Synthetic retry'] } : undefined });
  t.after(() => p.dom.window.close());
  p.$('search').value = '10001'; p.$('search').dispatchEvent(new p.dom.window.Event('input'));
  await p.select();
  assert.equal(p.dom.window.document.body.dataset.detail, 'true');
  assert.equal(p.$('export').disabled, true);
  complete = true; await p.click('reload-detail');
  assert.equal(p.$('export').disabled, false);
  assert.equal(p.$('completeness').hidden, true);
  await p.click('back-to-list');
  assert.equal(p.dom.window.document.body.dataset.detail, 'false');
  assert.equal(p.$('search').value, '10001');
  assert.equal(p.$('meetings').children.length, 1);
});

test('workspace project switching clears old material and loads only the new project local data', async (t) => {
  const p = await panel({ context: { surface: 'workspace' } }); t.after(() => p.dom.window.close());
  await p.select(); assert.match(p.$('transcript').textContent, /PRIVATE_FIXTURE_TRANSCRIPT/);
  await p.switch({ projectId: 2, surface: 'workspace', language: 'en-US' });
  assert.equal(p.$('detail').hidden, true);
  assert.doesNotMatch(p.$('transcript').textContent, /PRIVATE_FIXTURE/);
  assert.equal(p.calls.some(call => ['sync', 'login'].includes(call.action)), false);
  assert.deepEqual(p.calls.slice(-3).map(call => call.action), ['status', 'config', 'list']);
});

test('focusing the workspace does not disable or rebuild the meeting button being clicked', async (t) => {
  let holdStatus = false, releaseStatus;
  const p = await panel({ context: { surface: 'workspace' }, invoke: ({ action }) => action === 'status' && holdStatus
    ? new Promise(resolve => { releaseStatus = resolve }) : undefined });
  t.after(() => p.dom.window.close());
  const meetingButton = p.dom.window.document.querySelector('.meeting');
  holdStatus = true; p.dom.window.dispatchEvent(new p.dom.window.Event('focus')); await tick();
  assert.equal(meetingButton.disabled, false);
  assert.equal(meetingButton.isConnected, true);
  await p.select(); assert.equal(p.$('detail').hidden, false);
  releaseStatus(fixture.status); await tick();
  assert.equal(p.$('detail').hidden, false);
});

test('new workspace labels and view names have all 20 locales and use the packaged dictionary', async t => {
  const locales = ['ar-SA','de-DE','el-GR','en-US','es-ES','fr-FR','hi-IN','id-ID','it-IT','ja-JP','ko-KR','ms-MY','nl-NL','pt-BR','ru-RU','th-TH','tr-TR','vi-VN','zh-CN','zh-TW'];
  const keys = ['refreshList','selectMeeting','backToList','meetingCount','connectInSidebar','loadingList','loadingDetail','syncing','exporting','preparingAi'];
  for (const locale of locales) {
    const dictionary = JSON.parse(readFileSync(new URL('../l10n/' + locale + '.json', import.meta.url), 'utf8'));
    const p = await panel({ context: { language: locale } });
    try {
      for (const key of keys) {
        assert.ok(dictionary['panel.' + key]?.trim(), locale + ':' + key);
        assert.equal(p.dom.window.AWD_TMEET_L10N[locale]['panel.' + key], dictionary['panel.' + key]);
      }
      assert.equal(dictionary['view.account.name'], dictionary['plugin.name']);
      assert.equal(dictionary['view.meetings.name'], dictionary['plugin.name']);
      assert.equal(p.$('workspace-refresh').textContent, dictionary['panel.refreshList']);
      assert.equal(p.$('detail-empty').textContent, dictionary['panel.selectMeeting']);
      assert.equal(p.$('back-to-list').textContent, dictionary['panel.backToList']);
      assert.equal(p.dom.window.document.documentElement.lang, locale);
      assert.equal(p.dom.window.document.documentElement.dir, locale === 'ar-SA' ? 'rtl' : 'ltr');
    } finally { p.dom.window.close(); }
  }
});

// ---------- auto sync (issues 28/30) ----------
test('auto sync stays off by default: no autosync call, no timer, no status line', async (t) => {
  const p = await panel({ context: { surface: 'sidebar' } }); t.after(() => p.dom.window.close());
  assert.equal(p.$('auto-sync').checked, false);
  assert.equal(p.calls.some(call => call.action === 'autosync'), false);
  assert.equal(p.timers.length, 0);
  assert.equal(p.$('auto-status').hidden, true);
  assert.ok(p.$('auto-sync').closest('label').textContent.trim());
  assert.match(p.dom.window.document.body.textContent, /每 5 分钟调用本机 tmeet/);
});
test('enabled auto sync checks once on open, then on a timer, and a missing CLI is only a status line', async (t) => {
  let last = { result: 'cliMissing', checkedAt: '2026-11-04T01:00:00Z', archived: 0 };
  const p = await panel({ context: { surface: 'sidebar' }, invoke: ({ action }) => action === 'config' ? { ...fixture.config, autoSync: true }
    : action === 'autosync' ? { enabled: true, last } : undefined });
  t.after(() => p.dom.window.close());
  assert.equal(p.$('auto-sync').checked, true);
  const auto = p.calls.filter(call => call.action === 'autosync');
  assert.equal(auto.length, 1); assert.equal(auto[0].params.language, 'zh');
  assert.equal(p.$('auto-status').hidden, false); assert.match(p.$('auto-status').textContent, /未找到 tmeet/);
  assert.equal(p.$('feedback').dataset.error, 'false', 'Skipping is silent, never an error');
  assert.equal(p.timers.find(timer => !timer.cancelled).duration, 60000);
  last = { result: 'ok', checkedAt: '2026-11-04T01:05:00Z', archived: 2, aiFailed: 1 };
  assert.ok(await p.timer());
  assert.equal(p.calls.filter(call => call.action === 'autosync').length, 2);
  assert.match(p.$('auto-status').textContent, /新归档 2 场/); assert.match(p.$('auto-status').textContent, /1 场未能生成/);
});
test('auto sync reports project tasks and says when the host can only sync with the panel open (dev-board#1888)', async (t) => {
  let background = true;
  const last = { result: 'ok', checkedAt: '2026-11-30T01:05:00Z', archived: 1, tasks: 3 };
  const p = await panel({ context: { surface: 'sidebar' }, invoke: ({ action }) => action === 'config' ? { ...fixture.config, autoSync: true }
    : action === 'autosync' ? { enabled: true, background, last } : undefined });
  t.after(() => p.dom.window.close());
  assert.match(p.$('auto-status').textContent, /新建 3 项项目事项/);
  assert.doesNotMatch(p.$('auto-status').textContent, /只在面板打开时/);
  background = false; await p.timer();
  assert.match(p.$('auto-status').textContent, /只在面板打开时自动同步/);
});
test('workspace refreshes the meeting list after auto sync archives new meetings', async (t) => {
  let last = { result: 'ok', checkedAt: 'a', archived: 0 };
  const p = await panel({ context: { surface: 'workspace' }, invoke: ({ action }) => action === 'config' ? { ...fixture.config, autoSync: true }
    : action === 'autosync' ? { enabled: true, last } : undefined });
  t.after(() => p.dom.window.close());
  const lists = () => p.calls.filter(call => call.action === 'list').length;
  const before = lists();
  last = { result: 'ok', checkedAt: 'b', archived: 1 }; await p.timer();
  assert.equal(lists(), before + 1);
});
test('toggling auto sync saves per project and starts or stops the checks; project switch stops them', async (t) => {
  let enabled = false;
  const p = await panel({ context: { surface: 'sidebar' }, invoke: ({ action, params }) => {
    if (action === 'config') { if ('autoSync' in params) enabled = params.autoSync; return { ...fixture.config, autoSync: enabled }; }
    if (action === 'autosync') return { enabled, running: true };
  } });
  t.after(() => p.dom.window.close());
  p.$('auto-sync').checked = true; p.$('auto-sync').dispatchEvent(new p.dom.window.Event('change')); await tick(); await tick();
  assert.deepEqual(p.calls.filter(call => call.action === 'config').at(-1).params, { autoSync: true });
  assert.equal(p.calls.at(-1).action, 'autosync'); assert.match(p.$('auto-status').textContent, /进行中/);
  assert.match(p.$('feedback').textContent, /已开启自动同步/);
  p.$('auto-sync').checked = false; p.$('auto-sync').dispatchEvent(new p.dom.window.Event('change')); await tick(); await tick();
  assert.deepEqual(p.calls.filter(call => call.action === 'config').at(-1).params, { autoSync: false });
  assert.equal(p.timers.filter(timer => !timer.cancelled && !timer.ran).length, 0);
  assert.equal(p.$('auto-status').hidden, true);
  enabled = true; p.$('auto-sync').checked = true; p.$('auto-sync').dispatchEvent(new p.dom.window.Event('change')); await tick(); await tick();
  enabled = false; // the other project has its own (off) setting
  await p.switch({ projectId: 2, surface: 'sidebar', language: 'zh-CN' });
  assert.equal(p.$('auto-sync').checked, false);
  assert.equal(p.timers.filter(timer => !timer.cancelled && !timer.ran && timer.duration === 60000).length, 0, 'old project timer must stop');
});
test('auto sync copy has all 20 locales', async () => {
  const locales = ['ar-SA','de-DE','el-GR','en-US','es-ES','fr-FR','hi-IN','id-ID','it-IT','ja-JP','ko-KR','ms-MY','nl-NL','pt-BR','ru-RU','th-TH','tr-TR','vi-VN','zh-CN','zh-TW'];
  const keys = ['autoSync','autoSyncHint','autoWaiting','autoRunning','autoOk','autoPartial','autoCliMissing','autoNotLoggedIn','autoAiFailed','autoTasks','autoPanelOnly','autoOn','autoOff'];
  for (const locale of locales) {
    const dictionary = JSON.parse(readFileSync(new URL('../l10n/' + locale + '.json', import.meta.url), 'utf8'));
    for (const key of keys) assert.ok(dictionary['panel.' + key]?.trim(), locale + ':' + key);
    assert.match(dictionary['panel.autoSyncHint'], /tmeet/);
  }
});
