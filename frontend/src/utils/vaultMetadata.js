// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { redo, redoSelection, undo, undoSelection } from '@codemirror/commands'
import { EditorSelection, EditorState, Prec, StateEffect, StateField, Transaction } from '@codemirror/state'
import { Decoration, EditorView, ViewPlugin, WidgetType, keymap } from '@codemirror/view'

// Offsets only: never parse or serialize the properties. CRs and BOM remain document content.
export function vaultMetadataRange(doc) {
  if (!/^\uFEFF?---\s*$/.test(doc.line(1).text)) return null
  for (let n = 2; n <= doc.lines; n++) {
    const line = doc.line(n)
    if (/^(---|\.\.\.)\s*$/.test(line.text)) return { from: 0, to: line.to }
  }
  return null
}

/** First editable body offset when metadata is collapsed (includes the newline after closing ---). */
export function vaultMetadataBodyStart(doc) {
  const range = vaultMetadataRange(doc)
  if (!range) return 0
  const closing = doc.lineAt(range.to)
  return closing.number < doc.lines ? closing.to + 1 : closing.to
}

export const toggleVaultMetadata = StateEffect.define()

function detectRtl(view) {
  if (view && view.dom && typeof view.dom.closest === 'function') {
    if (view.dom.closest('[dir="rtl"]')) return true
    if (view.dom.closest('[dir="ltr"]')) return false
  }
  return typeof document !== 'undefined' && document.documentElement?.dir === 'rtl'
}

export function vaultMetadataExtensions(label) {
  class MetadataToggle extends WidgetType {
    constructor(expanded, rtl) {
      super()
      this.expanded = expanded
      this.rtl = !!rtl
    }
    eq(other) { return this.expanded === other.expanded && this.rtl === other.rtl }
    toDOM(view) {
      const button = document.createElement('button')
      button.type = 'button'
      button.className = 'cm-vault-metadata'
      const rtl = detectRtl(view)
      const arrow = this.expanded ? '▾' : (rtl ? '◂' : '▸')
      button.textContent = `${arrow} ${label()}`
      button.setAttribute('aria-expanded', String(this.expanded))
      button.addEventListener('click', () => {
        const nextExpanded = !this.expanded
        const effects = toggleVaultMetadata.of(nextExpanded)
        const spec = { effects }
        if (!nextExpanded) {
          const guard = vaultMetadataBodyStart(view.state.doc)
          const main = view.state.selection.main
          if (guard > 0 && (main.anchor < guard || main.head < guard)) {
            spec.selection = EditorSelection.range(Math.max(main.anchor, guard), Math.max(main.head, guard))
          }
        }
        view.dispatch(spec)
        // Keep keyboard focus on the replacement control after it is redrawn.
        view.dom.querySelector('.cm-vault-metadata')?.focus()
      })
      return button
    }
    ignoreEvent() { return true }
  }
  const decorations = (doc, expanded, rtl) => {
    const range = vaultMetadataRange(doc)
    if (!range) return Decoration.none
    const widget = new MetadataToggle(expanded, rtl)
    return Decoration.set([expanded
      ? Decoration.widget({ widget, block: true, side: -1 }).range(0)
      : Decoration.replace({ widget, block: true }).range(range.from, range.to)])
  }
  const field = StateField.define({
    create(state) {
      const rtl = detectRtl(null)
      return { expanded: false, rtl, decorations: decorations(state.doc, false, rtl) }
    },
    update(value, tr) {
      let expanded = value.expanded
      for (const effect of tr.effects) if (effect.is(toggleVaultMetadata)) expanded = effect.value
      const rtl = detectRtl(null)
      if (!tr.docChanged && expanded === value.expanded && rtl === value.rtl) return value
      return { expanded, rtl, decorations: decorations(tr.state.doc, expanded, rtl) }
    },
    provide: (f) => [
      EditorView.decorations.from(f, (v) => v.decorations),
      // Arrow keys skip hidden properties rather than editing invisible characters.
      EditorView.atomicRanges.of((view) => {
        const value = view.state.field(f)
        return value.expanded ? Decoration.none : value.decorations
      }),
    ],
  })

  const collapsedGuard = (state) => {
    const meta = state.field(field, false)
    if (!meta || meta.expanded) return null
    const range = vaultMetadataRange(state.doc)
    if (!range) return null
    const guard = vaultMetadataBodyStart(state.doc)
    return { range, guard, hasTrailingNewline: guard > range.to }
  }

  // Ironclad guard when metadata is collapsed: no user edit (typing, Backspace, Delete, Cut, Paste,
  // Drag&Drop, Undo/Redo, IME, SelectAll) can touch [0, guard) or place the selection inside it.
  const protectCollapsed = EditorState.transactionFilter.of((tr) => {
    if (tr.annotation(Transaction.remote)) return tr
    if (tr.effects.some((e) => e.is(toggleVaultMetadata))) return tr
    const info = collapsedGuard(tr.startState)
    if (!info) return tr
    const { guard, hasTrailingNewline } = info

    if (tr.docChanged) {
      let touchesProtected = false
      const specs = []
      let lastClampedInsertEnd = null
      tr.changes.iterChanges((fromA, toA, _fromB, _toB, inserted) => {
        const text = inserted.toString()
        if (fromA < guard) {
          touchesProtected = true
          if (toA > guard) {
            // Straddling edit (e.g. native SelectAll replace/paste/drop): keep [0, guard) untouched, replace body only.
            specs.push({ from: guard, to: toA, insert: text })
            lastClampedInsertEnd = guard + text.length
          } else if (fromA === toA && text.length > 0) {
            // Pure insertion at collapsed start (before focus clamped): place at start of body.
            const payload = hasTrailingNewline ? text : `\n${text}`
            specs.push({ from: guard, to: guard, insert: payload })
            lastClampedInsertEnd = guard + payload.length
          }
          // Otherwise (pure deletion/edit wholly inside [0, guard), e.g. Backspace at body line 1 or Undo of hidden metadata): drop.
        } else if (!hasTrailingNewline && fromA === guard && text.length > 0 && !text.startsWith('\n')) {
          touchesProtected = true
          const payload = `\n${text}`
          specs.push({ from: guard, to: toA, insert: payload })
          lastClampedInsertEnd = guard + payload.length
        } else {
          specs.push({ from: fromA, to: toA, insert: text })
        }
      })
      if (touchesProtected) {
        if (tr.isUserEvent('move')) return []
        if (!specs.length) return []
        const changes = tr.startState.changes(specs)
        const maxLen = changes.newLength
        let selection
        if (lastClampedInsertEnd != null) {
          const pos = Math.min(maxLen, Math.max(guard, lastClampedInsertEnd))
          selection = EditorSelection.cursor(pos)
        } else if (tr.selection) {
          selection = EditorSelection.create(
            tr.selection.ranges.map((r) => EditorSelection.range(
              Math.min(maxLen, Math.max(guard, r.anchor)),
              Math.min(maxLen, Math.max(guard, r.head)),
            )),
            tr.selection.mainIndex,
          )
        }
        return {
          changes,
          selection,
          effects: tr.effects,
          scrollIntoView: tr.scrollIntoView,
        }
      }
    }

    if (tr.selection) {
      const needsClamp = tr.selection.ranges.some((r) => r.anchor < guard || r.head < guard)
      if (needsClamp) {
        const clamped = EditorSelection.create(
          tr.selection.ranges.map((r) => EditorSelection.range(
            Math.max(guard, r.anchor),
            Math.max(guard, r.head),
          )),
          tr.selection.mainIndex,
        )
        if (tr.docChanged) {
          return {
            changes: tr.changes,
            selection: clamped,
            effects: tr.effects,
            scrollIntoView: tr.scrollIntoView,
          }
        }
        return {
          selection: clamped,
          effects: tr.effects,
          scrollIntoView: tr.scrollIntoView,
        }
      }
    }
    return tr
  })

  // @codemirror/commands undo/redo dispatch transactions with `filter: false`, which bypasses
  // EditorState.transactionFilter. Probe the history command first when collapsed and block any
  // step that would mutate hidden frontmatter [0, guard), while still allowing body undo/redo.
  const runGuardedHistory = (view, command) => {
    const info = collapsedGuard(view.state)
    if (!info) return false
    const captured = []
    const handled = command({
      state: view.state,
      dispatch(tr) { captured.push(tr) },
    })
    if (!handled || !captured.length) return true
    for (const tr of captured) {
      let touchesProtected = false
      if (tr.docChanged) {
        tr.changes.iterChanges((fromA) => {
          if (fromA < info.guard) touchesProtected = true
        })
      }
      if (touchesProtected) return true
    }
    for (const tr of captured) {
      view.dispatch(tr)
      const post = collapsedGuard(view.state)
      if (post) {
        const main = view.state.selection.main
        if (main.anchor < post.guard || main.head < post.guard) {
          view.dispatch({
            selection: EditorSelection.range(Math.max(post.guard, main.anchor), Math.max(post.guard, main.head)),
          })
        }
      }
    }
    return true
  }

  const protectKeys = Prec.high(keymap.of([
    {
      key: 'Mod-a',
      run(view) {
        const info = collapsedGuard(view.state)
        if (!info) return false
        view.dispatch({
          selection: EditorSelection.single(info.guard, view.state.doc.length),
          userEvent: 'select',
        })
        return true
      },
    },
    { key: 'Mod-z', run: (view) => runGuardedHistory(view, undo), preventDefault: true },
    { key: 'Mod-y', mac: 'Mod-Shift-z', run: (view) => runGuardedHistory(view, redo), preventDefault: true },
    { linux: 'Ctrl-Shift-z', run: (view) => runGuardedHistory(view, redo), preventDefault: true },
    { key: 'Mod-u', run: (view) => runGuardedHistory(view, undoSelection), preventDefault: true },
    { key: 'Alt-u', mac: 'Mod-Shift-u', run: (view) => runGuardedHistory(view, redoSelection), preventDefault: true },
    {
      key: 'Backspace',
      run(view) {
        const info = collapsedGuard(view.state)
        if (!info) return false
        const { main } = view.state.selection
        return main.empty && main.from <= info.guard
      },
    },
    {
      key: 'Mod-Backspace',
      run(view) {
        const info = collapsedGuard(view.state)
        if (!info) return false
        const { main } = view.state.selection
        return main.empty && main.from <= info.guard
      },
    },
    {
      key: 'Alt-Backspace',
      run(view) {
        const info = collapsedGuard(view.state)
        if (!info) return false
        const { main } = view.state.selection
        return main.empty && main.from <= info.guard
      },
    },
  ]))

  const clampInitialCursor = ViewPlugin.fromClass(class {
    constructor(view) {
      queueMicrotask(() => {
        if (!view.dom.isConnected) return
        const info = collapsedGuard(view.state)
        if (!info) return
        const main = view.state.selection.main
        if (main.anchor < info.guard || main.head < info.guard) {
          view.dispatch({
            selection: EditorSelection.range(Math.max(info.guard, main.anchor), Math.max(info.guard, main.head)),
          })
        }
      })
    }
  })

  const focusClamp = Prec.high(EditorView.domEventHandlers({
    focus(_event, view) {
      const info = collapsedGuard(view.state)
      if (!info) return false
      const main = view.state.selection.main
      if (main.anchor < info.guard || main.head < info.guard) {
        view.dispatch({
          selection: EditorSelection.range(Math.max(info.guard, main.anchor), Math.max(info.guard, main.head)),
        })
      }
      return false
    },
    beforeinput(event, view) {
      if (event.inputType === 'historyUndo' && collapsedGuard(view.state)) {
        event.preventDefault()
        runGuardedHistory(view, undo)
        return true
      }
      if (event.inputType === 'historyRedo' && collapsedGuard(view.state)) {
        event.preventDefault()
        runGuardedHistory(view, redo)
        return true
      }
      return false
    },
  }))

  return [
    // The default splitter consumes CRLF and bare CR. Splitting only on LF preserves all bytes.
    EditorState.lineSeparator.of('\n'),
    field,
    protectCollapsed,
    protectKeys,
    clampInitialCursor,
    focusClamp,
    EditorView.theme({
      // Splitting only on LF leaves a bare CR on blank CRLF lines; keep those lines one row tall so gutter numbers never overlap.
      '.cm-line': { minHeight: '1.7em' },
      '.cm-vault-metadata': {
        font: 'inherit', fontFamily: 'var(--awd-font-sans)', color: 'var(--awd-text-2)',
        background: 'var(--awd-surface-2)', border: '1px solid var(--awd-border)',
        borderRadius: 'var(--awd-radius-sm)', padding: '4px 8px', margin: '2px 6px 6px',
        cursor: 'pointer', textAlign: 'start', minHeight: '28px',
      },
      '.cm-vault-metadata:focus-visible': { outline: '2px solid var(--awd-accent)', outlineOffset: '2px' },
    }),
  ]
}
