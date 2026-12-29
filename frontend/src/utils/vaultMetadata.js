// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
import { EditorState, StateEffect, StateField } from '@codemirror/state'
import { Decoration, EditorView, WidgetType } from '@codemirror/view'

// Offsets only: never parse or serialize the properties. CRs and BOM remain document content.
export function vaultMetadataRange(doc) {
  if (!/^\uFEFF?---\s*$/.test(doc.line(1).text)) return null
  for (let n = 2; n <= doc.lines; n++) {
    const line = doc.line(n)
    if (/^(---|\.\.\.)\s*$/.test(line.text)) return { from: 0, to: line.to }
  }
  return null
}

export const toggleVaultMetadata = StateEffect.define()

export function vaultMetadataExtensions(label) {
  class MetadataToggle extends WidgetType {
    constructor(expanded) { super(); this.expanded = expanded }
    eq(other) { return this.expanded === other.expanded }
    toDOM(view) {
      const button = document.createElement('button')
      button.type = 'button'
      button.className = 'cm-vault-metadata'
      button.textContent = `${this.expanded ? '▾' : '▸'} ${label()}`
      button.setAttribute('aria-expanded', String(this.expanded))
      button.addEventListener('click', () => {
        view.dispatch({ effects: toggleVaultMetadata.of(!this.expanded) })
        // Keep keyboard focus on the replacement control after it is redrawn.
        view.dom.querySelector('.cm-vault-metadata')?.focus()
      })
      return button
    }
    ignoreEvent() { return true }
  }
  const decorations = (doc, expanded) => {
    const range = vaultMetadataRange(doc)
    if (!range) return Decoration.none
    const widget = new MetadataToggle(expanded)
    return Decoration.set([expanded
      ? Decoration.widget({ widget, block: true, side: -1 }).range(0)
      : Decoration.replace({ widget, block: true }).range(range.from, range.to)])
  }
  const field = StateField.define({
    create(state) { return { expanded: false, decorations: decorations(state.doc, false) } },
    update(value, tr) {
      let expanded = value.expanded
      for (const effect of tr.effects) if (effect.is(toggleVaultMetadata)) expanded = effect.value
      if (!tr.docChanged && expanded === value.expanded) return value
      return { expanded, decorations: decorations(tr.state.doc, expanded) }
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
  return [
    // The default splitter consumes CRLF and bare CR. Splitting only on LF preserves all bytes.
    EditorState.lineSeparator.of('\n'),
    field,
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
