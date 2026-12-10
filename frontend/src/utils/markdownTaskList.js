// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// GitHub / Obsidian task lists: `- [ ] item` and `- [x] item` render as a (read-only) checkbox, not as
// literal brackets (patrol 1203-0530). The assistant writes this syntax when asked for a to-do list.
const MARK = /^\[([ xX])\][ \u00a0]/

export function taskListPlugin(md) {
  md.core.ruler.after('inline', 'awd_task_list', state => {
    const tokens = state.tokens
    for (let i = 2; i < tokens.length; i++) {
      const inline = tokens[i]
      if (inline.type !== 'inline' || tokens[i - 1].type !== 'paragraph_open' || tokens[i - 2].type !== 'list_item_open') continue
      const first = inline.children?.[0]
      const match = first?.type === 'text' && MARK.exec(first.content)
      if (!match) continue
      first.content = first.content.slice(match[0].length)
      const box = new state.Token('html_inline', '', 0)
      // Constant markup, never user text: safe although the instances run with html:false.
      box.content = `<input type="checkbox" class="md-task-check" disabled${match[1] === ' ' ? '' : ' checked'}> `
      inline.children.unshift(box)
      tokens[i - 2].attrJoin('class', 'md-task-item')
      tokens[i - 2].attrSet('style', 'list-style:none')
    }
  })
  return md
}
