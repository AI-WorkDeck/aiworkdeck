// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 「律所云端」：律所各项云端功能（客户与主体、计时工时、投标材料……）的统一开关。
// 开关存在官方协作服务上、按律所一份；只有律所管理员能改，改时带上所见版本，别人刚改过就提示刷新。
// 各功能页只显示状态并链接到这里，不各自放开关。
(function () {
  'use strict';

  const TABLE = window.AWD_LAWFIRM_EXPENSE_L10N || {};
  const $ = (id) => document.getElementById(id);
  const call = (action, params = {}) => awd.call('lawfirm.request', { action, params });

  let locale = 'zh-CN';
  let view = null;
  let loadError = '';

  function t(key, vars) {
    const raw = (window.awd?.brandText || String)(TABLE[locale]?.[key] ?? TABLE['en-US']?.[key] ?? TABLE['zh-CN']?.[key] ?? key);
    return vars ? raw.replace(/\{(\w+)\}/g, (m, k) => (vars[k] ?? m)) : raw;
  }

  function pickLocale(lang) {
    if (!lang) return 'zh-CN';
    if (TABLE[lang]) return lang;
    return String(lang).toLowerCase().startsWith('zh') ? 'zh-CN' : 'en-US';
  }

  function el(tag, text, className) {
    const n = document.createElement(tag);
    if (text != null) n.textContent = String(text);
    if (className) n.className = className;
    return n;
  }

  // 功能键对应的名称与说明：优先用功能自己登记的文案（如投标材料插件），其次本插件词条，最后通用说明
  function featureText(key, part) {
    const own = view?.labels?.[key]?.[part === 'name' ? 'names' : 'descriptions'] || {};
    const ownText = own[locale] || own['en-US'] || own['zh-CN'];
    if (ownText) return ownText;
    const k = `cloud.feature.${key}.${part}`;
    const v = t(k);
    return v === k ? t(`cloud.feature.other.${part}`, { key }) : v;
  }

  // 关闭并删除时写明删掉的是哪些云端数据；已知功能用本插件词条，其他功能用通用说明
  function purgeWhat(key) {
    const k = `cloud.purgeWhat.${key}`;
    const v = t(k);
    return v === k ? t('cloud.purgeWhat.other') : v;
  }

  function status(text, isError) {
    const n = $('cl-status');
    n.textContent = text || '';
    n.dataset.error = String(Boolean(isError));
  }

  // 旧宿主（0.85 及以前）后端不认识律所云端动作：隐藏本页签，其余页签照常
  const UNSUPPORTED = /不支持的律所管理操作|Unsupported law firm management action/;
  function hideForOldHost() {
    const tab = $('tab-cloud');
    if (tab) {
      if (tab.getAttribute('aria-selected') === 'true') $('tab-intake')?.click();
      tab.hidden = true;
    }
    $('panel-cloud').hidden = true;
  }

  async function load() {
    try {
      view = await call('cloud.settings.get', {});
      loadError = '';
    } catch (err) {
      view = null;
      loadError = err?.message || t('cloud.loadFailed');
      if (UNSUPPORTED.test(String(err?.message || ''))) {
        hideForOldHost();
        return;
      }
    }
    render();
  }

  async function toggle(key, enabled, purge, btn) {
    btn.disabled = true;
    try {
      view = await call('cloud.settings.set', { feature: key, enabled, purge, expectedVersion: view.version });
      status(enabled ? t('cloud.turnedOn', { name: featureText(key, 'name') }) : purge
        ? t('cloud.turnedOffPurged', { name: featureText(key, 'name') }) : t('cloud.turnedOff', { name: featureText(key, 'name') }));
      render();
    } catch (err) {
      status(err?.message || t('cloud.failed'), true);
      await load();
    } finally {
      btn.disabled = false;
    }
  }

  function featureCard(key, on) {
    const card = el('div', null, 'item-card');
    card.dataset.feature = key;
    const head = el('div', null, 'item-head');
    head.append(el('strong', featureText(key, 'name')));
    head.append(el('span', t(on ? 'cloud.on' : 'cloud.off'), on ? 'badge badge-green' : 'badge badge-neutral'));
    card.append(head);
    card.append(el('p', featureText(key, 'desc'), 'item-meta cell-text'));
    if (!view.firmAdmin) return card;
    const row = el('div', null, 'action-row');
    if (on) {
      const purgeLabel = el('label', null, 'cl-purge');
      const purge = document.createElement('input');
      purge.type = 'checkbox';
      purge.dataset.field = 'purge';
      purgeLabel.append(purge, el('span', t('cloud.purge')));
      const off = el('button', t('cloud.turnOff'));
      off.type = 'button';
      off.dataset.action = 'turn-off';
      // 勾选删除后按钮文案随之变为「关闭并删除云端数据」；点了也不立即删，先在卡片里写明删什么、不可恢复，
      // 再点「确认删除」才发请求（插件沙箱里不依赖系统弹窗）。不勾删除的普通关闭照旧一步完成。
      const confirmBox = el('div', null, 'client-confirm cl-confirm');
      confirmBox.dataset.role = 'purge-confirm';
      confirmBox.hidden = true;
      purge.addEventListener('change', () => {
        off.textContent = t(purge.checked ? 'cloud.turnOffPurge' : 'cloud.turnOff');
        off.classList.toggle('danger', purge.checked);
        if (!purge.checked) { confirmBox.hidden = true; off.disabled = false; }
      });
      off.addEventListener('click', () => {
        if (!purge.checked) { toggle(key, false, false, off); return; }
        const ok = el('button', t('cloud.purgeConfirmOk'), 'danger');
        ok.type = 'button';
        ok.dataset.action = 'purge-confirm';
        const cancel = el('button', t('cloud.purgeCancel'));
        cancel.type = 'button';
        cancel.dataset.action = 'purge-cancel';
        cancel.addEventListener('click', () => { confirmBox.hidden = true; off.disabled = false; off.focus(); });
        ok.addEventListener('click', () => { cancel.disabled = true; toggle(key, false, true, ok); });
        confirmBox.replaceChildren(el('p', t('cloud.purgeConfirm', { name: featureText(key, 'name'), what: purgeWhat(key) })), ok, cancel);
        confirmBox.hidden = false;
        off.disabled = true;
        ok.focus();
      });
      row.append(purgeLabel, off);
      card.append(row, confirmBox);
      return card;
    } else {
      const onBtn = el('button', t('cloud.turnOn'), 'primary');
      onBtn.type = 'button';
      onBtn.dataset.action = 'turn-on';
      onBtn.addEventListener('click', () => toggle(key, true, false, onBtn));
      row.append(onBtn);
    }
    card.append(row);
    return card;
  }

  function render() {
    const box = $('cl-features');
    box.replaceChildren();
    const who = $('cl-who');
    if (!view) {
      who.textContent = '';
      box.append(el('p', loadError, 'hint'));
      return;
    }
    who.textContent = view.firmAdmin ? t('cloud.youAreAdmin', { name: view.name || '' }) : t('cloud.adminOnly');
    const switches = view.switches || {};
    const keys = Object.keys(switches);
    if (!keys.length) box.append(el('p', t('cloud.noFeatures'), 'hint'));
    for (const key of keys) box.append(featureCard(key, Boolean(switches[key])));
  }

  function applyStaticText() {
    for (const n of document.querySelectorAll('[data-cl]')) n.textContent = t(n.dataset.cl);
  }

  $('cl-refresh').addEventListener('click', () => { status(''); load(); });
  $('tab-cloud')?.addEventListener('click', () => load());
  applyStaticText();
  awd.ready().then((ctx) => {
    locale = pickLocale(ctx?.language);
    applyStaticText();
    return load();
  }).catch(() => {});
}());
