// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// editorAuthor.js — 修订（redline）署名要用的「当前用户展示名」取数层。
//
// WHY 这一层存在：引擎对空作者有自己的兜底，zh-CN 语言包里就是**「未知作者」**
// （真机实证 24.2.8-zhcn-r5：load_document 带 authorName:'' 之后，手打与查找替换
// 产生的修订作者一律是这四个字；带上名字则两者都正确署名）。而宿主原来只读
// uni 本地缓存里的登录用户（utils/auth.js 的 getCurrentUser），桌面端 local-mode
// 免登**从不写那个键**（saveSession 只在登录页调用，launch 直达工作区），所以整机
// 没登录过的安装上，用户自己的每一条修订都署「未知作者」。
//
// 判定与取数分开：这里只有纯函数与一个依赖可注入的取数器，才跑得了 node --test
// （tests/lowa-unit/editorAuthor.test.mjs）。

// 展示名只认展示字段。**不许回落 username**（Spec §6：手机号注册的用户名是
// `u`+随机串，落进修订与批注就是永久的，历史条目不回填）。拿不到名字宁可给空串，
// 让引擎用它自己的默认作者。
const NAME_KEYS = ['displayName', 'nickname', 'name']

// 「修订与批注署名」（个人设置里单独设）：设了就优先于账户昵称，只存本机。
// 律师常用「承办律师」「XX 所」这类对外署名，不想把账户实名带进交给对方的文档。
export const REDLINE_AUTHOR_KEY = 'awd_redline_author'
export const MAX_REDLINE_AUTHOR_CHARS = 24

// 桌面免登时后端给的占位展示名（LocalIdentityService.LOCAL_DISPLAY_NAMES，按界面语言输出）。
// 它不是人名：落进交给对方的修订里就是「Local user」（D8）。后端按界面语言输出，所以每种语言的
// 写法都要认（dev-board#2054）；tests/identity/personal-name.test.mjs 逐条对照 Java 那张表。
export const PLACEHOLDER_AUTHOR_NAMES = Object.freeze([
  '本机用户', '本機用戶', 'Local user', 'ローカルユーザー', '로컬 사용자', 'ผู้ใช้ในเครื่อง',
  'Pengguna tempatan', 'Pengguna lokal', 'Người dùng cục bộ', 'Utilisateur local',
  'Lokaler Benutzer', 'Usuario local', 'Usuário local', 'Utente locale',
  'Локальный пользователь', 'Τοπικός χρήστης', 'Yerel kullanıcı', 'Lokale gebruiker',
  'स्थानीय उपयोगकर्ता', 'مستخدم محلي',
])

// One explicit character set per class, aligned with mobile PersonalName (dev-board#2256, #2267):
// SPACE is JavaScript's \s plus U+0085 (NEL); DIGIT is ASCII plus the digit sets of shipped locales
// (full-width, Arabic-Indic, Persian, Devanagari, Thai).
const SPACE = '\\t\\n\\u000b\\f\\r \\u0085\\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff'
const DIGIT = '0-9\\uff10-\\uff19\\u0660-\\u0669\\u06f0-\\u06f9\\u0966-\\u096f\\u0e50-\\u0e59'
const IS_SPACE = new RegExp(`^[${SPACE}]$`)
const EMAIL = new RegExp(`^[^${SPACE}@]+@[^${SPACE}@]+$`)
const SEPARATORS = new RegExp(`[${SPACE}\\-()+]`, 'g')
const PHONE_LIKE = new RegExp(`^[${DIGIT}*]{7,}$`)
const DIGITS = new RegExp(`[${DIGIT}]`, 'g')

function trimSpace(name) {
  const s = String(name == null ? '' : name)
  let start = 0
  let end = s.length
  while (start < end && IS_SPACE.test(s[start])) start++
  while (end > start && IS_SPACE.test(s[end - 1])) end--
  return s.slice(start, end)
}

/** 这个署名是不是免登占位名（不是用户自己的名字）。 */
export function isPlaceholderAuthor(name) {
  return PLACEHOLDER_AUTHOR_NAMES.includes(trimSpace(name))
}

/**
 * 要不要在可写的 Word 文档上方请用户填修订署名（D8）。引擎没有改已有修订作者的
 * 命令，所以必须在第一笔修订之前问：打开即问，存一次永久生效；「以后再说」只管本次启动。
 */
export function needsAuthorPrompt({ override, resolvedName, dismissed }) {
  if (dismissed) return false
  if (trimSpace(override)) return false
  return !trimSpace(resolvedName) || isPlaceholderAuthor(resolvedName)
}

/**
 * 这个「展示名」其实是邮箱或手机号（含官网打码后的 l*****@… / 138****1234，及全角/阿拉伯-印度/波斯/天城文/泰文数字）。
 * 署名会落进交给对方的文档，联系方式（打码也一样）永远不当署名用：没有真名就走 D8 问一次
 * （QA N6, rc-0.94.0；负责人决定 2026-12-08；多脚本数字对齐手机端 dev-board#2267）。
 */
export function isContactIdentifier(name) {
  const v = trimSpace(name)
  if (!v) return false
  if (EMAIL.test(v)) return true
  const compact = v.replace(SEPARATORS, '')
  return PHONE_LIKE.test(compact) && (compact.match(DIGITS) || []).length >= 4
}

/**
 * 能当「这个人的名字」显示的展示名：空、邮箱/手机号（含打码）、任何语言的免登占位名都回空串，
 * 调用方统一显示 $t('account.defaultUserName')。顶栏、设置、个人资料、账户卡共用这一条，
 * 同一个账户在各处显示同一个名字（dev-board#2054）。
 */
export function personalName(name) {
  const v = trimSpace(name)
  if (!v || isContactIdentifier(v) || isPlaceholderAuthor(v)) return ''
  return v
}

/** 按来源顺序取第一个非空展示名（跳过邮箱/手机号）；都没有回空串。 */
export function pickAuthorName(...sources) {
  for (const s of sources) {
    if (!s || typeof s !== 'object') continue
    for (const k of NAME_KEYS) {
      const v = trimSpace(s[k])
      if (v && !isContactIdentifier(v)) return v
    }
  }
  return ''
}

/**
 * 展示名取数器：同步取先用本地缓存（零开销）；每个进程仍问一次后端
 * （/api/auth/me 在 local-mode 免登下同样会回 displayName），后端的名字为准。
 * 本地缓存 checkba_user 只在登录时写，网站或另一台设备改了昵称它不会变，
 * 只信缓存会让修订一直署旧名、重启也不变（dev-board#1968）。后端只给免登占位名时不盖掉缓存里的真名。
 *
 * 一个进程内只问一次，失败也不再重试——署名拿不到就退回缓存或引擎兜底，不值得为它
 * 反复打网络。
 *
 * @param deps.readCached  () => object|null      同步读本地缓存的用户对象
 * @param deps.fetchRemote () => Promise<object|null>  拉一次后端的用户对象
 */
export function createAuthorNameResolver(deps) {
  const readCached = deps.readCached
  const fetchRemote = deps.fetchRemote
  const readOverride = deps.readOverride || (() => '')
  let remote = null
  let inflight = null
  let tried = false
  const current = () => {
    // 旧版本可能已经存过邮箱/手机号当署名：读出口同样过滤（dev-board#2054）
    const override = personalName(readOverride())
    if (override) return override
    const fresh = pickAuthorName(remote)
    if (fresh && !isPlaceholderAuthor(fresh)) return fresh
    return pickAuthorName(readCached(), remote)
  }
  return {
    /** 同步取：只看已经有的东西，不发请求。 */
    current,
    /** 改了昵称 / 署名之后：丢掉上次问到的后端值，下一次 resolve 重新问。 */
    refresh() { remote = null; tried = false; inflight = null },
    /** 异步取：本进程第一次问一次后端（单飞），之后直接兑现。永不抛。 */
    resolve() {
      if (inflight) return inflight
      if (tried) return Promise.resolve(current())
      tried = true
      inflight = Promise.resolve()
        .then(() => fetchRemote())
        .then((r) => { remote = r || null; return current() })
        .catch(() => current())
        .then((name) => { inflight = null; return name })
      return inflight
    },
  }
}
