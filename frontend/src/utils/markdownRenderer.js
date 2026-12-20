// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

import MarkdownIt from 'markdown-it'
import { tabularCellLinkPlugin } from './tabularCellLink.js'
import { wikiLinkPlugin } from './vaultWikiLink.js'
import { taskListPlugin } from './markdownTaskList.js'

/**
 * 全仓唯一的 markdown-it 实例（dev-board#750）。
 *
 * **必须是模块级单例，绝不能放进组件的 `data()`。** Vue 3 的 Options API 会把 `data()`
 * 返回的对象整个 `reactive()` 一遍，markdown-it 实例也不例外；此后解析过程中对
 * `md.options` / `md.block` / `md.inline` / `md.renderer` 的每一次内部访问都要过 Proxy
 * trap，而且因为 render 是在 computed getter 里跑的，每次访问还要登记一次依赖。
 * 本机实测（markdown-it 14 + @vue/reactivity，8450 字中文法律文书）：
 * 普通实例 0.545ms / 响应式实例 2.028ms / 在 computed 里 2.377ms —— **慢 3.7~4.4 倍**。
 * 流式回答每个 token 重渲一次，一篇 8000 字的回答光解析就要烧掉约 2 秒主线程。
 *
 * 单例是安全的：markdown-it 的 render 不持有跨次调用的状态（每次 render 新建 state），
 * 配置在这里一次性定好，没有任何调用方需要不同配置。
 */
const md = new MarkdownIt({
  // 渲染结果直接进 v-html，而内容来自他人上传的 .md 与模型输出，
  // 放行原始 HTML 等于存储型 XSS，故禁用
  html: false,
  linkify: true,
  typographer: true
})

// 裸 <table> 没有滚动容器，宽表格会被上游面板的 overflow:hidden 直接裁掉且不出滚动条，
// 这里包一层可横向滚动的 div（dev-board#467）
md.renderer.rules.table_open = () => '<div class="md-table-scroll"><table>'
md.renderer.rules.table_close = () => '</table></div>'

// 代码块右上角的复制键（dev-board#790）。AI 给的条款、模板、脚本经常整块落在代码块里，
// 而流式渲染期 MarkdownPreview 每帧重写整段 v-html，手工框选会被当场清掉——
// 代码块是最需要一颗按钮的地方。
//
// 按钮只是标记：真正的复制由 MarkdownPreview 的事件委托做（读同一个 wrapper 里 <pre> 的
// textContent）。**不把代码原文塞进 data-* 属性**——那要再转义一遍，且会让整段 HTML 翻倍。
//
// 按钮文字由调用方随 env 传进来（renderMarkdown 的第二个参数），**本模块刻意不 import i18n**：
// 它被 node --test 直接 import（tests/markdown-table/*），而 `@/` 别名只有 vite 认得，
// 加一个 import 就会让那两份用例整个跑不起来。没给 copyLabel 就不渲染按钮——
// 兜底成一句硬编码英文会在英文以外的界面里露出来，宁可不出这颗按钮。
const wrapWithCopy = (html, env) => {
  const label = env && typeof env.copyLabel === 'string' ? env.copyLabel.trim() : ''
  if (!label) return html
  return `<div class="md-code-block"><button type="button" class="md-copy-btn" data-md-copy>${md.utils.escapeHtml(label)}</button>${html}</div>`
}
const defaultFence = md.renderer.rules.fence
const defaultCodeBlock = md.renderer.rules.code_block
md.renderer.rules.fence = (tokens, idx, options, env, self) =>
  wrapWithCopy((defaultFence || self.renderToken.bind(self))(tokens, idx, options, env, self), env)
md.renderer.rules.code_block = (tokens, idx, options, env, self) =>
  wrapWithCopy((defaultCodeBlock || self.renderToken.bind(self))(tokens, idx, options, env, self), env)

/**
 * 正文里的链接一律带 target="_blank" rel="noopener noreferrer"（S26）：渲染结果所在的是带桌面桥的
 * 应用页，裸 <a href> 被点一下就会把整个工作台导航走（相对链接、#锚点同理会打乱路由）。
 * 点击本身由容器的事件委托交给 utils/externalLink.js 的 handleRenderedLinkClick；
 * 这两个属性是委托缺席时的兜底（桌面壳的 window.open 拦截不会让主窗口离开应用页）。
 */
export function withExternalLinkAttrs(instance) {
  // 只把带协议的地址（https://… / mailto）认成链接（patrol 1203-0050）：linkify 默认的 fuzzyLink 会把
  // 「notes.md」「起诉状.md」「app.py」「demo.zip」这类文件名认成域名（.md/.py/.zip 都是真顶级域），
  // 律师点一下以为打开自己的文件，实际去了外部网站、还把文件名报给了它。
  instance.linkify.set({ fuzzyLink: false })
  const defaultLinkOpen = instance.renderer.rules.link_open
  instance.renderer.rules.link_open = (tokens, idx, options, env, self) => {
    tokens[idx].attrSet('target', '_blank')
    tokens[idx].attrSet('rel', 'noopener noreferrer')
    return (defaultLinkOpen || self.renderToken.bind(self))(tokens, idx, options, env, self)
  }
  return instance
}
withExternalLinkAttrs(md)
md.use(taskListPlugin)

// 表格审阅格级引用 [[cell:tableId:fileId:colId|文件名 · 列名]]（dev-board#2557）：先于 wikiLinkPlugin 注册
md.use(tabularCellLinkPlugin)
// AI 回答里引用团队知识库笔记的 [[笔记名]]（A3，dev-board#1998）：env.vaultLinks 为真时渲染成可点链接
// （<a class="vault-link" data-vault-target>，由 MarkdownPreview 交给宿主打开），否则原样输出文字。
md.use(wikiLinkPlugin, { enabled: (env) => !!(env && env.vaultLinks) })

/**
 * 回答里引用到的团队知识库笔记（[[笔记名]]，去重、按出现顺序；代码块里的与 ![[嵌入]] 不算）。
 * 用同一个解析器，免得正则把代码块里的方括号也算进去。
 */
export function vaultCitations(text) {
  const out = []
  const seen = new Set()
  const walk = (tokens) => {
    for (const token of tokens || []) {
      if (token.type === 'vault_wikilink' && !token.meta.embed && token.meta.target) {
        const key = token.meta.target.trim()
        if (key && !seen.has(key.toLowerCase())) {
          seen.add(key.toLowerCase())
          out.push(key)
        }
      }
      if (token.children) walk(token.children)
    }
  }
  walk(md.parse(text || '', { vaultLinks: true }))
  return out
}

/**
 * 把 Markdown 渲染成 HTML 字符串。
 * @param text 源文本
 * @param env markdown-it 的 env。目前只认 copyLabel：给了才在代码块右上角渲染复制键。
 */
export function renderMarkdown(text, env) {
  return md.render(text || '', env || {})
}

/** 只供测试断言用：确认拿到的是同一个、未被代理的实例。 */
export function markdownInstance() {
  return md
}

/**
 * Markdown 源 → 朗读用的纯文本（巡检 1203-1050）：去掉 #、**、列表符号、复选框与表格竖线，
 * 表格每行读成「单元格 单元格」一行。用同一个解析器，代码块原样保留。
 */
export function markdownToSpeechText(src) {
  const out = []
  for (const token of md.parse(src || '', {})) {
    if (token.type === 'inline') {
      for (const child of token.children || []) {
        if (child.type === 'text' || child.type === 'code_inline') out.push(child.content)
        else if (child.type === 'softbreak') out.push(' ')
        else if (child.type === 'hardbreak') out.push('\n')
        else if (child.type === 'image') out.push(child.content)
      }
    } else if (token.type === 'fence' || token.type === 'code_block') out.push(token.content, '\n')
    else if (token.type === 'th_close' || token.type === 'td_close') out.push(' ')
    else if (/^(paragraph|heading|tr|blockquote)_close$/.test(token.type) || token.type === 'hr') out.push('\n')
  }
  return out.join('').split('\n').map(line => line.trim()).filter(Boolean).join('\n')
}
