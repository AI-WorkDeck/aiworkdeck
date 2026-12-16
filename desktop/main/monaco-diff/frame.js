// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// This cross-origin canvas has no preload or backend authority. Document text exists only in memory.
(() => {
  let owner = null, editor = null, original = null, modified = null, listener = null, generation = 0
  require.config({ paths: { vs: '/monaco-assets/vs' } })
  const loaded = new Promise((resolve, reject) => require(['vs/editor/editor.main'], resolve, reject))
  function validText(data) {
    return typeof data.source === 'string' && typeof data.target === 'string' &&
      typeof data.side === 'boolean' && typeof data.lang === 'string' && /^[a-zA-Z0-9-]{2,35}$/.test(data.lang) &&
      Number.isSafeInteger(data.revision) && data.revision > 0
  }
  function reply(type, fields = {}) {
    if (owner) parent.postMessage({ type, id: owner.id, revision: owner.revision, ...fields }, owner.origin === 'null' ? '*' : owner.origin)
  }
  function dispose() {
    listener?.dispose(); listener = null
    editor?.dispose(); editor = null
    original?.dispose(); original = null
    modified?.dispose(); modified = null
  }
  function update(data) {
    owner.revision = data.revision
    document.documentElement.lang = data.lang
    editor.updateOptions({ renderSideBySide: data.side })
    original.setValue(data.source); modified.setValue(data.target)
  }
  addEventListener('message', async event => {
    const data = event.data
    if (event.source !== parent || !data || Array.isArray(data) || typeof data !== 'object' ||
        typeof data.id !== 'string' || !/^[a-f0-9-]{36}$/.test(data.id)) return
    if (data.type === 'init') {
      if (!validText(data) || Object.keys(data).some(k => !['type','id','revision','source','target','side','lang'].includes(k))) return
      const current = ++generation
      owner = { id: data.id, revision: data.revision, origin: event.origin }
      dispose()
      try {
        await loaded
        if (generation !== current) return
        editor = monaco.editor.createDiffEditor(document.querySelector('#editor'), {
          automaticLayout: true, readOnly: true, originalEditable: false, enableSplitViewResizing: true,
          scrollBeyondLastLine: false, minimap: { enabled: false }, lineNumbers: 'on', renderWhitespace: 'none',
          fontSize: 13, fontFamily: '"PingFang SC", "Microsoft YaHei", monospace', wordWrap: 'on', renderSideBySide: data.side
        })
        original = monaco.editor.createModel(data.source, 'plaintext')
        modified = monaco.editor.createModel(data.target, 'plaintext')
        document.documentElement.lang = data.lang
        listener = editor.onDidUpdateDiff(() => reply('result', { count: editor.getLineChanges()?.length || 0 }))
        editor.setModel({ original, modified })
        reply('ready')
      } catch { if (generation === current) reply('error') }
      return
    }
    if (!owner || data.id !== owner.id || event.origin !== owner.origin || !editor) return
    if (data.type === 'update' && validText(data) && data.revision > owner.revision &&
        !Object.keys(data).some(k => !['type','id','revision','source','target','side','lang'].includes(k))) update(data)
    else if (data.type === 'navigate' && data.revision === owner.revision && Number.isSafeInteger(data.index) &&
        !Object.keys(data).some(k => !['type','id','revision','index'].includes(k))) {
      const changes = editor.getLineChanges()
      if (data.index >= 0 && data.index < (changes?.length || 0)) {
        const change = changes[data.index]
        editor.revealLineInCenter(change.modifiedStartLineNumber || change.originalStartLineNumber || 1)
      }
    }
  })
  addEventListener('pagehide', () => { generation++; owner = null; dispose() })
})()
