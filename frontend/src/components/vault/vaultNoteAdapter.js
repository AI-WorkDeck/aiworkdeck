// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 一篇 vault 笔记的存取适配器（PlainTextEditor 的 `vault` prop）。
//
// 路径与版本在创建时就绑死在这个对象里：编辑器卸载时的兜底保存（切到另一篇笔记、
// 「载入磁盘版本」重挂）拿到的永远是**它自己那篇**的路径与版本，不会读到宿主已经切换的
// 当前笔记——否则 A 的未保存内容会被写进 B，或因 B 的版本号而被丢弃（#1879 review 1）。

/**
 * @param {string} path  vault 相对路径
 * @param {{ read: (path:string)=>Promise<any>, write: (path:string, text:string, revision:string|null)=>Promise<{revision:string}>,
 *           onLoaded?: (path:string, note:any)=>void, onSaved?: (path:string, revision:string)=>void,
 *           onConflict?: (path:string, err:any)=>void }} io
 * @param {object} extras  extensions / renderPreview / onPreviewClick，原样挂到适配器上
 */
export function createVaultNoteAdapter(path, io, extras = {}) {
  const state = { revision: null, discarded: false, readOnly: false, readOnlyReason: null }
  return {
    ...extras,
    path,
    get revision() { return state.revision },
    set revision(v) { state.revision = v },
    get readOnly() { return state.readOnly },
    get readOnlyReason() { return state.readOnlyReason },
    get discarded() { return state.discarded },
    /** 用户选了「载入磁盘版本」：此后这份适配器的任何保存（包括卸载兜底）都不再落盘。 */
    discard() { state.discarded = true },
    async load() {
      const note = await io.read(path)
      state.revision = note.revision
      state.readOnly = !!note.readOnly
      state.readOnlyReason = note.readOnlyReason || null
      if (io.onLoaded) io.onLoaded(path, note)
      return note.content
    },
    async save(text) {
      if (state.discarded || state.readOnly) return
      try {
        const r = await io.write(path, text, state.revision)
        state.revision = r.revision
        if (io.onSaved) io.onSaved(path, r.revision)
      } catch (e) {
        if (e && e.data && e.data.error === 'conflict') {
          if (io.onConflict) io.onConflict(path, e)
          const err = new Error('conflict')
          err.conflict = true
          throw err
        }
        throw e
      }
    },
  }
}
