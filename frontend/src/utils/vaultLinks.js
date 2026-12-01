// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 团队 vault（dev-board#1895）的 Obsidian 语法前端部分：
// - markdown-it 插件：[[Note]] / [[Note|别名]] / [[Note#标题]] 渲染成可点链接，![[图片]] 渲染成图片嵌入；
// - CodeMirror 扩展：输入 [[ 时补全笔记名、正文里的 [[链接]] 加样式，Cmd/Ctrl+点击打开。
// 链接解析（大小写不敏感、同名取最近）以后端 VaultLinkIndex 为准，这里只负责语法。
import { ViewPlugin, Decoration, MatchDecorator, EditorView } from '@codemirror/view'
import { autocompletion } from '@codemirror/autocomplete'

const IMAGE_EXT = /\.(png|jpe?g|gif|webp|svg|bmp|avif)$/i

/** [[...]] 内部文字 → { target, heading, alias }；target 为空表示本页内标题链接。 */
export function parseWikiInner(inner) {
  let rest = String(inner || '')
  let alias = null
  const bar = rest.indexOf('|')
  if (bar >= 0) {
    alias = rest.slice(bar + 1)
    // 表格里 Obsidian 把别名分隔符写成 \|（转义竖线）
    rest = rest.slice(0, bar > 0 && rest[bar - 1] === '\\' ? bar - 1 : bar)
  }
  let heading = null
  const hash = rest.indexOf('#')
  if (hash >= 0) { heading = rest.slice(hash + 1); rest = rest.slice(0, hash) }
  return { target: rest.trim(), heading, alias }
}

export function isImageTarget(target) {
  return IMAGE_EXT.test(String(target || ''))
}

/** 光标前是否正在输入 [[…：返回已输入的查询词与其起点，不是则 null。 */
export function wikiQueryBefore(textBefore) {
  const m = /\[\[([^\[\]|#\n]*)$/.exec(textBefore)
  return m ? { query: m[1], from: textBefore.length - m[1].length } : null
}

/** 补全选中后插入的文字：后面已有 ]] 就不重复补。 */
export function completionInsert(linkText, textAfter) {
  return /^\]\]/.test(textAfter || '') ? linkText : `${linkText}]]`
}

/**
 * markdown-it 插件。opts.rawUrl(target) 给图片嵌入的地址；链接渲染为
 * <a class="vault-link" data-vault-target="…">，由宿主拦截点击。
 */
export function wikiLinkPlugin(md, opts = {}) {
  md.inline.ruler.before('link', 'vault_wikilink', (state, silent) => {
    const src = state.src
    let pos = state.pos
    const embed = src.charCodeAt(pos) === 0x21 /* ! */
    if (embed) pos++
    if (src.charCodeAt(pos) !== 0x5b || src.charCodeAt(pos + 1) !== 0x5b) return false
    const close = src.indexOf(']]', pos + 2)
    if (close < 0) return false
    const inner = src.slice(pos + 2, close)
    if (!inner || /[\[\]\n]/.test(inner)) return false
    if (!silent) {
      const parsed = parseWikiInner(inner)
      const token = state.push('vault_wikilink', '', 0)
      token.meta = { ...parsed, embed }
    }
    state.pos = close + 2
    return true
  })
  md.renderer.rules.vault_wikilink = (tokens, idx) => {
    const { target, heading, alias, embed } = tokens[idx].meta
    const esc = md.utils.escapeHtml
    if (embed && isImageTarget(target) && opts.rawUrl) {
      const url = opts.rawUrl(target)
      return url ? `<img class="vault-embed" src="${esc(url)}" alt="${esc(alias || target)}">` : esc(target)
    }
    const label = alias || (target ? target + (heading ? ' › ' + heading : '') : heading || '')
    const cls = embed ? 'vault-link vault-embed-link' : 'vault-link'
    return `<a class="${cls}" href="#" data-vault-target="${esc(target)}">${esc(label)}</a>`
  }
}

const linkMark = Decoration.mark({ class: 'cm-vault-link' })
const linkDecorator = new MatchDecorator({ regexp: /!?\[\[[^\[\]\n]+\]\]/g, decoration: () => linkMark })

/**
 * CodeMirror 扩展：[[ 补全 + 链接样式 + Cmd/Ctrl+点击打开。
 * @param {{ suggest: (q:string)=>Promise<Array<{path:string,linkText:string}>>, open: (target:string)=>void }} opts
 */
export function vaultEditorExtensions(opts) {
  const source = async (ctx) => {
    const line = ctx.state.doc.lineAt(ctx.pos)
    const before = line.text.slice(0, ctx.pos - line.from)
    const q = wikiQueryBefore(before)
    if (!q) return null
    let items = []
    try { items = (await opts.suggest(q.query)) || [] } catch (_) { return null }
    const after = line.text.slice(ctx.pos - line.from)
    return {
      from: line.from + q.from,
      filter: false,
      options: items.map((it) => ({
        label: it.linkText,
        detail: it.path !== `${it.linkText}.md` ? it.path : undefined,
        apply: completionInsert(it.linkText, after),
      })),
    }
  }
  const decorations = ViewPlugin.fromClass(class {
    constructor(view) { this.decorations = linkDecorator.createDeco(view) }
    update(u) { this.decorations = linkDecorator.updateDeco(u, this.decorations) }
  }, { decorations: (v) => v.decorations })
  const clicks = EditorView.domEventHandlers({
    mousedown(event, view) {
      if (!(event.metaKey || event.ctrlKey)) return false
      const pos = view.posAtCoords({ x: event.clientX, y: event.clientY })
      if (pos == null) return false
      const line = view.state.doc.lineAt(pos)
      const re = /!?\[\[([^\[\]\n]+)\]\]/g
      let m
      while ((m = re.exec(line.text))) {
        const s = line.from + m.index
        if (pos >= s && pos <= s + m[0].length) {
          const { target } = parseWikiInner(m[1])
          if (!target) return false
          event.preventDefault()
          opts.open(target)
          return true
        }
      }
      return false
    },
  })
  const theme = EditorView.theme({
    '.cm-vault-link': { color: 'var(--awd-info-text)', textDecoration: 'underline', textDecorationStyle: 'dotted' },
  })
  return [autocompletion({ override: [source], activateOnTyping: true }), decorations, clicks, theme]
}
