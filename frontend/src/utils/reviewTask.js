// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

// 「审合同并修订」任务卡的纯逻辑（dev-board#2460 方案 B 流程一）：
// 从文档首页读出当事人、给出「可能是哪一方」的提示（不替律师选）、
// 定出「…-我方修订vN.docx」的文件名。界面与发送在 ChatInterface / ReviewTaskCard。

const ROLE_LABEL = /^(甲方|乙方|丙方|丁方|Party\s+[A-D])\s*(?:[（(]\s*([^）)]{1,12}?)\s*[）)])?\s*[：:]\s*(.*)$/i
const NOT_A_NAME = /盖章|签字|签章|签名|seal|signature/i

const cleanName = (raw) => String(raw || '')
  .replace(/[\u3000\s]+/g, ' ')
  .trim()
  .replace(/[，,。;；]+$/, '')

/** 首页里「甲方（披露方）：某某公司」这类行 → [{ label, role, name }]，按出现顺序，最多 4 个。 */
export function extractParties(text) {
  const head = String(text || '').slice(0, 4000)
  const out = []
  const seen = new Set()
  for (const line of head.split(/\r?\n/)) {
    const m = line.trim().match(ROLE_LABEL)
    if (!m) continue
    const label = m[1].replace(/\s+/g, ' ')
    const role = (m[2] || '').trim()
    const name = cleanName(m[3])
    if (NOT_A_NAME.test(role) || name.length < 2 || NOT_A_NAME.test(name)) continue
    // 签署页的「甲方（盖章）：　乙方（盖章）：」已被上面排除；同一标签只取第一次
    if (seen.has(label)) continue
    seen.add(label)
    out.push({ label, role, name })
    if (out.length >= 4) break
  }
  return out
}

/** 公司全称 → 选项里用的短名：去掉括号里的地名，取字号部分（中文前 4 个字，英文第一个词）。 */
export function shortPartyName(name) {
  const base = String(name || '').replace(/[（(][^）)]*[）)]/g, '').trim()
  if (/^[\x00-\x7F]+$/.test(base)) return base.split(/\s+/)[0] || base
  return base.slice(0, 4)
}

/**
 * 从项目名、文件名推「可能是哪一方」：只给提示，返回下标或 -1，不替律师选。
 * - 项目名或文件名里写着「我方」且提到某一方 → 那一方；
 * - 文件名里写着「对方」且只提到一方、共两方 → 另一方；
 * - 项目名提到某一方 → 那一方。
 */
export function guessOurParty(parties, { fileName = '', projectName = '' } = {}) {
  if (!Array.isArray(parties) || parties.length < 2) return -1
  const mentions = (s) => parties.map((p, i) => (s.includes(shortPartyName(p.name)) ? i : -1)).filter(i => i >= 0)
  const inFile = mentions(fileName)
  const inProject = mentions(projectName)
  if (/我方/.test(fileName) && inFile.length === 1) return inFile[0]
  if (/对方|對方/.test(fileName) && inFile.length === 1 && parties.length === 2) return inFile[0] === 0 ? 1 : 0
  if (inProject.length === 1) return inProject[0]
  return -1
}

const OPPOSING_SUFFIX = /[-_－—\s]*[（(]?(对方稿|對方稿|对方版|对方)[）)]?$/

/** 「东岳电子-保密协议-对方稿.docx」→「东岳电子-保密协议-我方修订v1.docx」；同名已存在就往上数。 */
export function reviewOutputName(sourceName, existingNames = [], suffix = '我方修订') {
  const name = String(sourceName || '')
  const dot = name.lastIndexOf('.')
  const ext = dot > 0 ? name.slice(dot) : '.docx'
  const stem = (dot > 0 ? name.slice(0, dot) : name).replace(OPPOSING_SUFFIX, '') || name
  const taken = new Set((existingNames || []).map(n => String(n).toLowerCase()))
  for (let v = 1; v < 100; v++) {
    const candidate = `${stem}-${suffix}v${v}${ext}`
    if (!taken.has(candidate.toLowerCase())) return candidate
  }
  return `${stem}-${suffix}v${Date.now()}${ext}`
}

/** 改名失败是不是因为名字被占。后端这类拒绝没有单独的码（同为 code=1），只能认它的中英两种提示。 */
export const isNameTaken = (e) => /已存在同名|with this name already exists/i.test(String(e?.message || ''))

/**
 * 改名；名字被占（回收站里的旧稿、磁盘上没登记的文件也算）就换 nextName(已被拒的名字) 再试，最多 10 次。
 * 返回实际得到的名字；其他失败、次数用完，或 stopped() 为真（这一轮已被取消，不再发改名），抛出最后一个错。
 */
export async function renameToFreeVersion(rename, firstName, nextName, stopped = () => false) {
  const refused = []
  let name = firstName
  for (;;) {
    try {
      const res = await rename(name)
      return res?.data?.name || res?.name || name
    } catch (e) {
      refused.push(name)
      if (!isNameTaken(e) || refused.length >= 10 || stopped()) throw e
      name = nextName(refused)
    }
  }
}

/** 选项上显示的一行：「甲方 · 东岳电子（披露方）」。 */
export function partyOptionLabel(p) {
  if (!p) return ''
  return `${p.label} · ${shortPartyName(p.name)}${p.role ? `（${p.role}）` : ''}`
}

/** 能当审阅底稿的文件：Word（.docx/.doc）。 */
export const isReviewableDoc = (name) => /\.(docx|doc)$/i.test(String(name || ''))

/**
 * 发给 AI 的那一段话。t 是 i18n 函数（chat 命名空间），commercial: 'suggest' | 'edit'。
 * 分界（负责人 2026-12-17 定）：金额、我方期限、管辖、当事人、签署人要律师定；措辞、定义、操作安排可以直接改。
 */
export function buildReviewPrompt(t, { outputName, sourceName, party, commercial }) {
  const who = party ? `${party.label}${party.name}${party.role ? `（${party.role}）` : ''}` : ''
  return [
    t('chat.reviewPromptTarget', { output: outputName, source: sourceName }),
    t('chat.reviewPromptParty', { party: who }),
    ...(commercial === 'edit'
      ? [t('chat.reviewPromptCommercialEdit')]
      // 真模型实测（2026-12-17）：只说"在汇报里单列"时，模型把待定项写成了发给对方的批注，且没写汇报
      : [t('chat.reviewPromptCommercialSuggest'), t('chat.reviewPromptDecisionReport')]),
    t('chat.reviewPromptComments'),
  ].join('\n')
}
