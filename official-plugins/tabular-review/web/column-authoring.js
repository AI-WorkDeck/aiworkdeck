// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 表格审阅：引导式建列（AI 建议列）、一键优化问法、自定义枚举/格式/人工列编辑器、全表审阅指令、逐列输出语言、团队模板（dev-board#2574）。
// 独立模块，通过 window.AWD_TR_AUTHORING 供 panel.js 轻量挂接，降低并行改动冲突面。
(function (root, factory) {
  const api = factory();
  if (typeof module === 'object' && module.exports) module.exports = api;
  else root.AWD_TR_AUTHORING = api;
})(typeof self !== 'undefined' ? self : this, function () {
  'use strict';

  const PRESET_LANGS = ['auto', 'zh-CN', 'en-US', 'zh-TW', 'ja-JP', 'ko-KR', 'de-DE', 'fr-FR', 'es-ES'];

  function langLabel(code, t) {
    if (!code || code === 'auto') return t('panel.lang.auto');
    const key = {
      'zh-CN': 'panel.lang.zhCN',
      'en-US': 'panel.lang.enUS',
      'zh-TW': 'panel.lang.zhTW',
      'ja-JP': 'panel.lang.jaJP',
      'ko-KR': 'panel.lang.koKR',
      'de-DE': 'panel.lang.deDE',
      'fr-FR': 'panel.lang.frFR',
      'es-ES': 'panel.lang.esES'
    }[code];
    return key ? t(key) : code;
  }

  function formatLabel(col, t) {
    if (!col) return '';
    if (col.type === 'date' && col.dateFormat === 'zh') return t('panel.fmt.dateZh');
    if (col.type === 'amount' && col.amountFormat === 'wan') return t('panel.fmt.amtWan');
    if (col.type === 'amount' && col.amountFormat === 'currency') return t('panel.fmt.amtCur');
    return '';
  }

  /** 将输入的单条或多条枚举文本按中英文逗号/斜杠/换行拆分为去重数组 */
  function splitChoiceInput(raw, existing, M) {
    const parts = String(raw || '').split(/[\n/／,，;；]+/).map((s) => s.trim()).filter(Boolean);
    const next = (existing || []).slice();
    parts.forEach((p) => {
      const clean = p.slice(0, M.LIMITS.choice);
      if (clean && next.length < M.LIMITS.choices && !next.some((x) => x.toLowerCase() === clean.toLowerCase())) {
        next.push(clean);
      }
    });
    return next;
  }

  /** 一键优化问法按钮行（新建/编辑列通用；人工输入列不显示） */
  function renderImproveBar(prefix, type, impState, { h, ic, t, aiReady }) {
    if (type === 'manual') return null;
    const st = impState || {};
    const kids = [
      h('button', {
        class: 'btn xs ghost imp-btn',
        data: { act: 'improvePrompt', prefix },
        disabled: !!st.loading || !aiReady,
        attrs: { type: 'button' }
      }, ic('spark', 'sm'), st.loading ? t('panel.imp.loading') : t('panel.imp.btn'))
    ];
    if (st.prevPrompt != null && !st.loading) {
      kids.push(h('button', {
        class: 'btn xs ghost imp-revert',
        data: { act: 'revertImprove', prefix },
        attrs: { type: 'button' }
      }, ic('undo', 'sm'), t('panel.imp.revert')));
    }
    return h('div', { class: 'imp-row' }, kids);
  }

  /** 列类型专属附加区：choice 选项芯片编辑器 / date 格式 / amount 格式 / manual 说明 */
  function renderTypeExtras(prefix, type, draftState, curCol, { h, t, M }) {
    const d = draftState || {};
    if (type === 'choice') {
      const list = Array.isArray(d.choices) ? d.choices : ((curCol && Array.isArray(curCol.choices)) ? curCol.choices : []);
      const chips = list.map((opt, idx) => h('span', { class: 'choice-chip' },
        h('span', { text: opt }),
        h('button', {
          class: 'chip-x',
          data: { act: 'choiceDel', prefix, idx: String(idx) },
          title: t('panel.menu.delete'),
          attrs: { type: 'button', 'aria-label': t('panel.menu.delete') },
          text: '×'
        })));
      return h('div', { class: 'type-ext' },
        h('div', { class: 'type-ext-lbl', text: t('panel.choice.label') }),
        chips.length ? h('div', { class: 'choice-chips' }, chips) : null,
        h('div', { class: 'choice-add-row' },
          h('input', {
            class: 'inp',
            attrs: {
              id: prefix + '-choice-in',
              placeholder: t('panel.choice.placeholder'),
              maxlength: String(M.LIMITS.choice),
              'aria-label': t('panel.choice.label')
            },
            value: d.choiceInput || ''
          }),
          h('button', {
            class: 'btn xs',
            data: { act: 'choiceAdd', prefix },
            attrs: { type: 'button' },
            text: t('panel.choice.add')
          })));
    }
    if (type === 'date') {
      const cur = d.dateFormat || (curCol && curCol.dateFormat) || 'iso';
      const opts = [
        ['iso', t('panel.fmt.dateIso')],
        ['zh', t('panel.fmt.dateZh')]
      ];
      return h('div', { class: 'type-ext' },
        h('div', { class: 'type-ext-lbl', text: t('panel.fmt.dateLabel') }),
        h('div', { class: 'fmt-seg', attrs: { role: 'radiogroup', 'aria-label': t('panel.fmt.dateLabel') } },
          opts.map(([val, lbl]) => h('button', {
            class: 'btn xs' + (cur === val ? ' on' : ''),
            data: { fmtdate: val, prefix },
            attrs: { type: 'button', role: 'radio', 'aria-checked': String(cur === val) },
            text: lbl
          }))));
    }
    if (type === 'amount') {
      const cur = d.amountFormat || (curCol && curCol.amountFormat) || 'original';
      const opts = [
        ['original', t('panel.fmt.amtOrig')],
        ['wan', t('panel.fmt.amtWan')],
        ['currency', t('panel.fmt.amtCur')]
      ];
      return h('div', { class: 'type-ext' },
        h('div', { class: 'type-ext-lbl', text: t('panel.fmt.amtLabel') }),
        h('div', { class: 'fmt-seg', attrs: { role: 'radiogroup', 'aria-label': t('panel.fmt.amtLabel') } },
          opts.map(([val, lbl]) => h('button', {
            class: 'btn xs' + (cur === val ? ' on' : ''),
            data: { fmtamt: val, prefix },
            attrs: { type: 'button', role: 'radio', 'aria-checked': String(cur === val) },
            text: lbl
          }))));
    }
    if (type === 'manual') {
      return h('div', { class: 'type-ext' },
        h('div', { class: 'manual-hint', text: t('panel.manual.hint') }));
    }
    return null;
  }

  /** 高级设置里的每列输出语言选择器 */
  function renderOutputLanguageField(prefix, curLang, draftLang, { h, t, M }) {
    const effective = draftLang !== undefined ? draftLang : (curLang || 'auto');
    const isPreset = !effective || PRESET_LANGS.indexOf(effective) >= 0;
    const selVal = isPreset ? (effective || 'auto') : '__custom__';
    const opts = PRESET_LANGS.map((code) => {
      const o = h('option', { attrs: { value: code }, text: langLabel(code, t) });
      if (selVal === code) o.selected = true;
      return o;
    });
    const customOpt = h('option', { attrs: { value: '__custom__' }, text: t('panel.lang.custom') });
    if (selVal === '__custom__') customOpt.selected = true;
    opts.push(customOpt);
    const sel = h('select', { class: 'sel', attrs: { id: prefix + '-lang', 'aria-label': t('panel.lang.label') } }, opts);
    const kids = [sel];
    if (selVal === '__custom__') {
      kids.push(h('input', {
        class: 'inp',
        attrs: {
          id: prefix + '-lang-custom',
          placeholder: t('panel.lang.customPlaceholder'),
          maxlength: String(M.LIMITS.outputLanguage),
          'aria-label': t('panel.lang.custom')
        },
        value: effective === '__custom__' ? '' : effective
      }));
    }
    return h('div', { class: 'adv-field' },
      h('div', { class: 'adv-lbl', text: t('panel.lang.label') }),
      h('div', { class: 'lang-row' }, kids));
  }

  /** 全表审阅指令区块（用于问题侧栏顶部与新建表页，默认折叠，按需展开） */
  function renderTableInstructionsBox({ value, open, draft, inSetup }, { h, t, M }) {
    const cur = String(value || '').trim();
    const head = h('div', { class: 'tinst-head' },
      h('b', { text: t('panel.tinst.title') }),
      h('span', { class: 'grow' }),
      h('button', {
        class: 'btn xs ghost',
        data: { act: inSetup ? 'toggleSetupInst' : 'toggleTableInst' },
        attrs: { type: 'button', 'aria-expanded': String(!!open) },
        text: open ? t('panel.tinst.collapse') : (cur ? t('panel.btn.edit') : t('panel.tinst.add'))
      }));
    const kids = [head];
    if (!open && cur) {
      kids.push(h('div', { class: 'tinst-preview', title: cur, text: cur }));
    }
    if (open) {
      const taId = inSetup ? 'setup-tinst' : 'tbl-tinst';
      const ta = h('textarea', {
        class: 'inp',
        attrs: {
          id: taId,
          rows: '3',
          maxlength: String(M.LIMITS.tableInstructions),
          placeholder: t('panel.tinst.placeholder'),
          'aria-label': t('panel.tinst.title')
        }
      });
      ta.value = draft !== undefined ? draft : cur;
      const bodyKids = [ta];
      if (!inSetup) {
        bodyKids.push(h('div', { class: 'edit-acts' },
          h('button', { class: 'btn sm primary', data: { act: 'saveTableInst' }, text: t('panel.btn.save') }),
          h('button', { class: 'btn sm', data: { act: 'cancelTableInst' }, text: t('panel.btn.cancel') })));
      }
      kids.push(h('div', { class: 'tinst-body' }, bodyKids));
    }
    return h('div', { class: 'tinst-box' }, kids);
  }

  /** 引导式建列主体（AI 建议列，支持侧栏与新建表内联两种形态） */
  function renderGuidedContent(guided, { h, ic, t, M, aiReady, hasFiles, inSetup }) {
    const g = guided || { goal: '', useSampleFiles: true, loading: false, error: '', items: [], tableInstructions: '', applyInst: true };
    const ta = h('textarea', {
      class: 'inp',
      attrs: {
        id: 'guided-goal',
        rows: '3',
        maxlength: '2000',
        placeholder: t('panel.guided.placeholder'),
        'aria-label': t('panel.guided.title')
      }
    });
    ta.value = g.goal || '';
    const starters = [t('panel.guided.ex1'), t('panel.guided.ex2')];
    const parts = [
      ta,
      h('div', { class: 'guided-starters' }, starters.map((s) =>
        h('button', { class: 'starter', data: { fillguided: s }, attrs: { type: 'button' }, text: s })))
    ];
    const optKids = [];
    if (hasFiles) {
      const cb = h('input', { attrs: { type: 'checkbox' }, data: { guidedsample: '1' } });
      cb.checked = g.useSampleFiles !== false;
      optKids.push(h('label', { class: 'guided-chk' }, cb, h('span', { text: t('panel.guided.useFiles') })));
    }
    optKids.push(h('button', {
      class: 'btn sm primary',
      data: { act: 'guidedSuggest' },
      disabled: !!g.loading || !aiReady,
      attrs: { type: 'button' }
    }, ic('spark', 'sm'), g.loading ? t('panel.guided.loading') : t('panel.guided.generate')));
    parts.push(h('div', { class: 'guided-opts' }, optKids));

    if (g.loading) {
      parts.push(h('div', { class: 'drl-st' }, h('span', { class: 'skel' }), h('span', { text: t('panel.guided.loading') })));
    }
    if (g.error) {
      parts.push(h('p', { class: 'ans-why', text: g.error }));
    }
    if (g.tableInstructions) {
      const cb = h('input', { attrs: { type: 'checkbox' }, data: { guidedinst: '1' } });
      cb.checked = g.applyInst !== false;
      parts.push(h('div', { class: 'guided-inst-card' },
        h('label', { class: 'guided-chk' }, cb, h('b', { text: t('panel.guided.applyInst') })),
        h('div', { class: 'guided-inst-text', text: g.tableInstructions })));
    }
    if (g.items && g.items.length) {
      const titleById = new Map(g.items.map((x) => [x.id, x.title]));
      parts.push(h('div', { class: 'guided-list' }, g.items.map((item, i) => {
        const cb = h('input', { attrs: { type: 'checkbox' }, data: { guidedcheck: String(i) } });
        cb.checked = !!item.checked;
        const typeSel = h('select', { class: 'sel', data: { guidedtype: String(i) }, attrs: { 'aria-label': t('panel.q.type') } },
          M.TYPES.map((k) => { const o = h('option', { attrs: { value: k }, text: t('panel.type.' + k) }); if (item.type === k) o.selected = true; return o; }));
        const promptEl = item.type === 'manual' ? null : h('textarea', {
          class: 'inp',
          data: { guidedprompt: String(i) },
          attrs: { rows: '2', maxlength: String(M.LIMITS.prompt), 'aria-label': t('panel.q.question') }
        });
        if (promptEl) promptEl.value = item.prompt || '';
        const metaTags = [];
        if (item.type === 'choice' && Array.isArray(item.choices) && item.choices.length) {
          metaTags.push(h('span', { class: 'tag mute', text: item.choices.join(' / ') }));
        }
        if (item.outputLanguage && item.outputLanguage !== 'auto') {
          metaTags.push(h('span', { class: 'tag mute', text: langLabel(item.outputLanguage, t) }));
        }
        if (Array.isArray(item.dependsOnColumnIds) && item.dependsOnColumnIds.length) {
          const depNames = item.dependsOnColumnIds.map((id) => titleById.get(id) || id).join(', ');
          metaTags.push(h('span', { class: 'tag mute', text: t('panel.dep.tag', { cols: depNames }) }));
        }
        return h('div', { class: 'guided-item' },
          h('div', { class: 'guided-item-h' },
            cb,
            h('input', {
              class: 'inp',
              data: { guidedtitle: String(i) },
              attrs: { maxlength: String(M.LIMITS.title), 'aria-label': t('panel.q.name') },
              value: item.title || ''
            }),
            typeSel,
            h('button', {
              class: 'icon-btn sm',
              data: { guideddel: String(i) },
              title: t('panel.menu.delete'),
              attrs: { type: 'button', 'aria-label': t('panel.menu.delete') }
            }, ic('x', 'sm'))),
          promptEl,
          metaTags.length ? h('div', { class: 'guided-meta' }, metaTags) : null);
      })));
    }
    return h('div', { class: 'guided-box' + (inSetup ? ' in-setup' : '') }, parts);
  }

  /** 引导式建列侧栏 */
  function renderGuidedSide(S, helpers) {
    const { h, t, bl, closeBtn, runnableRowCount, M } = helpers;
    const g = S.guided || { items: [], loading: false };
    const picked = (g.items || []).filter((x) => x.checked && x.title.trim() && (x.type === 'manual' || x.prompt.trim()));
    const hasAiPicked = picked.some((x) => x.type !== 'manual');
    const head = [
      h('div', { class: 'tt' },
        h('h3', { text: t('panel.guided.title') }),
        h('p', { text: picked.length ? t('panel.guided.selectedSub', { n: picked.length }) : t('panel.guided.sub') })),
      closeBtn()
    ];
    const body = [renderGuidedContent(g, Object.assign({}, helpers, { aiReady: S.ai.ready, hasFiles: (S.fileList || []).length > 0, inSetup: false }))];
    const foot = [
      h('button', { class: 'btn sm', data: { act: 'guidedClose' }, text: t('panel.btn.cancel') }),
      ...(hasAiPicked && runnableRowCount() > 10 ? [h('button', { class: 'btn sm', data: { act: 'guidedApplyDryRun' }, disabled: !S.ai.ready || !!g.loading, text: t('panel.btn.dryRun') })] : []),
      h('button', { class: 'btn sm primary', data: { act: 'guidedApply' }, disabled: !picked.length || !!g.loading },
        bl(t(hasAiPicked ? 'panel.guided.applyRun' : 'panel.guided.applyOnly', { n: picked.length })))
    ];
    return { head, body, foot, label: t('panel.guided.title') };
  }

  /** 新建审阅表页里的「预置模板 / 团队模板」切换器与列表 */
  function renderSetupTemplatePicker(st, teamTemplates, tplLoading, confirmDelId, { h, ic, t, when, TPL }) {
    const tab = st.tplTab === 'team' ? 'team' : 'preset';
    const tabs = h('div', { class: 'tpl-tabs', attrs: { role: 'tablist' } },
      h('button', {
        class: 'tpl-tab' + (tab === 'preset' ? ' on' : ''),
        data: { tpltab: 'preset' },
        attrs: { type: 'button', role: 'tab', 'aria-selected': String(tab === 'preset') },
        text: t('panel.tpl.tabPreset')
      }),
      h('button', {
        class: 'tpl-tab' + (tab === 'team' ? ' on' : ''),
        data: { tpltab: 'team' },
        attrs: { type: 'button', role: 'tab', 'aria-selected': String(tab === 'team') },
        text: teamTemplates.length ? t('panel.tpl.tabTeamN', { n: teamTemplates.length }) : t('panel.tpl.tabTeam')
      }));

    if (tab === 'preset') {
      const pills = h('div', { class: 'tpls' }, TPL.TEMPLATES.map((x) =>
        h('button', {
          class: 'btn sm' + (st.tpl === x.id ? ' on' : ''),
          data: { tpl: x.id },
          attrs: { type: 'button', 'aria-pressed': String(st.tpl === x.id) },
          text: t('panel.tpl.' + x.id + '.name')
        })));
      return [tabs, pills];
    }

    if (tplLoading) {
      return [tabs, h('div', { class: 'drl-st' }, h('span', { class: 'skel' }))];
    }
    if (!teamTemplates.length) {
      return [tabs, h('p', { class: 'src-none', text: t('panel.tpl.teamEmpty') })];
    }
    const list = h('div', { class: 'team-tpl-list' }, teamTemplates.map((tpl) => {
      const selected = st.teamTplId === tpl.id;
      const meta = [
        t('panel.q.sub', { n: tpl.columnCount || (tpl.columns || []).length }),
        tpl.scope === 'project' ? t('panel.tpl.scopeProject') : t('panel.tpl.scopeTeam'),
        tpl.updatedByName || tpl.createdByName || '',
        when(tpl.updatedAt)
      ].filter(Boolean).join(' · ');
      const delCtrl = tpl.canManage ? (confirmDelId === tpl.id
        ? h('span', { class: 'tpl-confirm-del' },
          h('button', { class: 'btn xs ghost danger', data: { act: 'tplDelConfirm', tplid: tpl.id }, attrs: { type: 'button' }, text: t('panel.tpl.confirmDel') }),
          h('button', { class: 'btn xs ghost', data: { act: 'tplDelCancel' }, attrs: { type: 'button' }, text: t('panel.btn.cancel') }))
        : h('button', { class: 'btn xs ghost danger', data: { act: 'tplDelAsk', tplid: tpl.id }, attrs: { type: 'button' }, text: t('panel.menu.delete') })) : null;
      return h('div', { class: 'team-tpl-item' + (selected ? ' on' : '') },
        h('div', { class: 'team-tpl-h' },
          h('b', { text: tpl.name }),
          tpl.tableInstructions ? h('span', { class: 'tag mute', text: t('panel.tinst.badge') }) : null),
        tpl.description ? h('div', { class: 'team-tpl-desc', text: tpl.description }) : null,
        h('div', { class: 'team-tpl-meta', text: meta }),
        h('div', { class: 'team-tpl-acts' },
          h('button', {
            class: 'btn xs' + (selected ? ' primary' : ''),
            data: { teamtpl: tpl.id },
            attrs: { type: 'button' },
            text: selected ? t('panel.tpl.selected') : t('panel.tpl.use')
          }),
          delCtrl));
    }));
    return [tabs, list];
  }

  /** 侧栏：保存当前表为模板 / 浏览并套用团队模板 */
  function renderTemplatesSide(S, helpers) {
    const { h, ic, t, when, bl, closeBtn, M } = helpers;
    const mode = S.tplPanelMode === 'save' ? 'save' : 'browse';
    const head = [
      h('div', { class: 'tt' },
        h('h3', { text: t(mode === 'save' ? 'panel.tpl.saveTitle' : 'panel.tpl.manageTitle') }),
        h('p', { text: S.T ? S.T.name : '' })),
      closeBtn()
    ];
    const tabs = h('div', { class: 'side-tabs', attrs: { role: 'tablist' } },
      h('button', { class: 'side-tab' + (mode === 'save' ? ' on' : ''), data: { tplmode: 'save' }, attrs: { role: 'tab', 'aria-selected': String(mode === 'save') }, text: t('panel.tpl.saveBtn') }),
      h('button', { class: 'side-tab' + (mode === 'browse' ? ' on' : ''), data: { tplmode: 'browse' }, attrs: { role: 'tab', 'aria-selected': String(mode === 'browse') } },
        h('span', { text: t('panel.tpl.tabTeam') }),
        S.teamTemplates.length ? h('span', { class: 'cnt', text: String(S.teamTemplates.length) }) : null));

    const body = [];
    const foot = [];
    if (mode === 'save') {
      const draft = S.tplDraft || { name: S.T ? S.T.name : '', description: '', scope: 'team' };
      const descTa = h('textarea', {
        class: 'inp',
        attrs: { id: 'tpl-desc', rows: '2', maxlength: String(M.LIMITS.templateDesc), placeholder: t('panel.tpl.descPlaceholder'), 'aria-label': t('panel.tpl.desc') }
      });
      descTa.value = draft.description || '';
      const hasInst = !!(S.T && S.T.meta && S.T.meta.tableInstructions && S.T.meta.tableInstructions.trim());
      const colCount = S.T ? S.T.cols.length : 0;
      const summary = hasInst
        ? t('panel.tpl.summaryWithInst', { n: colCount })
        : t('panel.tpl.summaryCols', { n: colCount });
      body.push(h('div', { class: 'tpl-form' },
        h('div', { class: 'tpl-field' },
          h('span', { class: 'lbl', text: t('panel.tpl.nameLabel') }),
          h('input', {
            class: 'inp',
            attrs: { id: 'tpl-name', maxlength: String(M.LIMITS.templateName), placeholder: t('panel.tpl.namePlaceholder'), 'aria-label': t('panel.tpl.nameLabel') },
            value: draft.name || ''
          })),
        h('div', { class: 'tpl-field' },
          h('span', { class: 'lbl', text: t('panel.tpl.desc') }),
          descTa),
        h('div', { class: 'tpl-field' },
          h('span', { class: 'lbl', text: t('panel.tpl.scopeLabel') }),
          h('div', { class: 'seg', attrs: { role: 'radiogroup' } }, [
            ['team', t('panel.tpl.scopeTeam')],
            ['project', t('panel.tpl.scopeProject')]
          ].map(([sc, lbl]) => h('button', {
            class: draft.scope === sc ? 'on' : '',
            data: { tplscope: sc },
            attrs: { type: 'button', role: 'radio', 'aria-checked': String(draft.scope === sc) },
            text: lbl
          })))),
        h('div', { class: 'tpl-summary', text: summary })));
      foot.push(
        h('button', { class: 'btn sm primary', data: { act: 'tplSaveSubmit' }, disabled: !!S.tplBusy || !colCount },
          ic('bookmark', 'sm'), bl(S.tplBusy ? t('panel.tpl.saving') : t('panel.tpl.saveConfirm'))),
        h('button', { class: 'btn sm', data: { act: 'closeSide' }, text: t('panel.btn.cancel') }));
    } else {
      if (S.tplLoading) {
        body.push(h('span', { class: 'skel' }), h('span', { class: 'skel' }));
      } else if (!S.teamTemplates.length) {
        body.push(h('p', { class: 'src-none', text: t('panel.tpl.teamEmpty') }));
      } else {
        const applyInstCb = h('input', { attrs: { type: 'checkbox' }, data: { tplapplyinst: '1' } });
        applyInstCb.checked = S.tplApplyInst !== false;
        body.push(h('label', { class: 'guided-chk' }, applyInstCb, h('span', { text: t('panel.tpl.applyInstOpt') })));
        body.push(h('div', { class: 'team-tpl-list' }, S.teamTemplates.map((tpl) => {
          const meta = [
            t('panel.q.sub', { n: tpl.columnCount || (tpl.columns || []).length }),
            tpl.scope === 'project' ? t('panel.tpl.scopeProject') : t('panel.tpl.scopeTeam'),
            tpl.updatedByName || tpl.createdByName || '',
            when(tpl.updatedAt)
          ].filter(Boolean).join(' · ');
          const delCtrl = tpl.canManage ? (S.tplDelId === tpl.id
            ? h('span', { class: 'tpl-confirm-del' },
              h('button', { class: 'btn xs ghost danger', data: { act: 'tplDelConfirm', tplid: tpl.id }, text: t('panel.tpl.confirmDel') }),
              h('button', { class: 'btn xs ghost', data: { act: 'tplDelCancel' }, text: t('panel.btn.cancel') }))
            : h('button', { class: 'btn xs ghost danger', data: { act: 'tplDelAsk', tplid: tpl.id }, text: t('panel.menu.delete') })) : null;
          return h('div', { class: 'team-tpl-item' },
            h('div', { class: 'team-tpl-h' },
              h('b', { text: tpl.name }),
              tpl.tableInstructions ? h('span', { class: 'tag mute', text: t('panel.tinst.badge') }) : null),
            tpl.description ? h('div', { class: 'team-tpl-desc', text: tpl.description }) : null,
            h('div', { class: 'team-tpl-meta', text: meta }),
            h('div', { class: 'team-tpl-acts' },
              h('button', { class: 'btn xs primary', data: { act: 'tplApplyToTable', tplid: tpl.id }, disabled: !!S.tplBusy, text: t('panel.tpl.appendCols') }),
              delCtrl));
        })));
      }
      foot.push(h('button', { class: 'btn sm', data: { act: 'closeSide' }, text: t('panel.btn.cancel') }));
    }
    return { head, tabs, body, foot, label: t('panel.tpl.manageTitle') };
  }

  /** 侧栏：单选枚举列编辑按钮组 */
  function renderChoicePicker(col, curVal, { h, t }) {
    const opts = Array.isArray(col && col.choices) ? col.choices : [];
    if (!opts.length) return null;
    return h('div', { class: 'choice-pick', attrs: { role: 'radiogroup', 'aria-label': t('panel.choice.label') } },
      opts.map((opt) => h('button', {
        class: 'btn sm' + (curVal === opt ? ' on' : ''),
        data: { pickchoice: opt },
        attrs: { type: 'button', role: 'radio', 'aria-checked': String(curVal === opt) },
        text: opt
      })));
  }

  /** 侧栏：人工输入列直接录入区 */
  function renderManualCellBody(cc, draftFn, { h, t, M }) {
    const { c, info } = cc;
    const expLocked = M.isExplicitLocked(info.rv);
    const curVal = (info.rv && info.rv.state === 'edited' && info.rv.value) || '';
    const curNote = (info.rv && info.rv.note) || '';
    const vTa = h('textarea', {
      class: 'inp',
      attrs: { id: 'ed-v', rows: '2', maxlength: '2000', placeholder: t('panel.manual.valPlaceholder'), 'aria-label': c.title },
      disabled: expLocked
    });
    vTa.value = draftFn('ed-v', curVal);
    const nInp = h('input', {
      class: 'inp',
      attrs: { id: 'ed-note', maxlength: '2000', placeholder: t('panel.side.note'), 'aria-label': t('panel.side.note') },
      value: draftFn('ed-note', curNote),
      disabled: expLocked
    });
    return h('div', { class: 'manual-editor' },
      h('div', { class: 'manual-hint', text: t('panel.manual.cellHint') }),
      vTa,
      nInp,
      !expLocked ? h('div', { class: 'edit-acts' },
        h('button', { class: 'btn sm primary', data: { act: 'saveEdit' }, text: t('panel.btn.save') }),
        curVal ? h('button', { class: 'btn sm ghost', data: { act: 'clearManual' }, text: t('panel.manual.clear') }) : null) : null);
  }

  return {
    PRESET_LANGS,
    langLabel,
    formatLabel,
    splitChoiceInput,
    renderImproveBar,
    renderTypeExtras,
    renderOutputLanguageField,
    renderTableInstructionsBox,
    renderGuidedContent,
    renderGuidedSide,
    renderSetupTemplatePicker,
    renderTemplatesSide,
    renderChoicePicker,
    renderManualCellBody
  };
});
