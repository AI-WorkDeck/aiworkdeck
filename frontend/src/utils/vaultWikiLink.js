// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Obsidian wiki 链接的 markdown-it 部分（dev-board#1895 / #1998），不依赖 CodeMirror：
// 知识库编辑器预览与 AI 回答（引用团队知识库笔记）共用。vaultLinks.js 原样转出。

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

/**
 * markdown-it 插件。opts.rawUrl(target) 给图片嵌入的地址；链接渲染为
 * <a class="vault-link" data-vault-target="…">，由宿主拦截点击。
 * opts.enabled(env) 返回 false 时原样输出 [[…]] 文字（同一个 markdown-it 单例里只有部分调用方要链接）。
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
      token.meta = { ...parsed, embed, raw: src.slice(state.pos, close + 2) }
    }
    state.pos = close + 2
    return true
  })
  md.renderer.rules.vault_wikilink = (tokens, idx, options, env) => {
    const { target, heading, alias, embed, raw } = tokens[idx].meta
    const esc = md.utils.escapeHtml
    if (opts.enabled && !opts.enabled(env)) return esc(raw)
    if (embed && isImageTarget(target) && opts.rawUrl) {
      const url = opts.rawUrl(target)
      return url ? `<img class="vault-embed" src="${esc(url)}" alt="${esc(alias || target)}">` : esc(target)
    }
    const label = alias || (target ? target + (heading ? ' › ' + heading : '') : heading || '')
    const cls = embed ? 'vault-link vault-embed-link' : 'vault-link'
    return `<a class="${cls}" href="#" data-vault-target="${esc(target)}">${esc(label)}</a>`
  }
}

