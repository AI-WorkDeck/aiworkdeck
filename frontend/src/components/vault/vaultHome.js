// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// 知识库首页的纯函数（dev-board#2472，知识库方案 A）：三栏分组、范围标签、回答第一行。无 Vue 依赖，node --test 直接跑。

export const COLUMNS = ['template', 'guide', 'memo']

/** 笔记 → 三栏（范本 / 办案指引 / 备忘录）；没分类的进「其他」，只有在有笔记时才出这一栏。 */
export function groupNotes(notes) {
  const groups = { template: [], guide: [], memo: [], other: [] }
  for (const n of notes || []) {
    const key = groups[n.category] ? n.category : 'other'
    groups[key].push(n)
  }
  const cols = COLUMNS.map((key) => ({ key, notes: groups[key] }))
  if (groups.other.length) cols.push({ key: 'other', notes: groups.other })
  return cols
}

/** 范围标签：团队库「团队可见 · N 人」（拿不到人数就只写「团队可见」），个人库「仅自己可见」。 */
export function scopeLabel(team, t) {
  if (!team || !team.team) return t('vault.scopeSelf')
  return team.members > 0 ? t('vault.scopeTeam', { count: team.members }) : t('vault.scopeTeamNoCount')
}

/** 组名行：「启衡律所 · 争议解决组」，缺哪个省哪个。 */
export function orgLine(team) {
  if (!team || !team.team) return ''
  return [team.firmName, team.name].filter((s) => s && String(s).trim()).join(' · ')
}

/** 回答第一行：查了多少、读了多少、用到几篇、其中已核几篇——按后端实际读到的写。 */
export function coverageLine(answer, t) {
  if (!answer) return ''
  const used = (answer.sources || []).length
  const checked = (answer.sources || []).filter((s) => s.checked).length
  const args = { total: answer.total, read: answer.read, used, checked }
  if (answer.readAll) return used ? t('vault.coverageAll', args) : t('vault.coverageAllNone', args)
  return used ? t('vault.coveragePartial', args) : t('vault.coveragePartialNone', args)
}

/** ISO 时间 → 「12月17日」/「Dec 17」这类短日期；解析不了原样不显示。 */
export function shortDate(iso, locale) {
  if (!iso) return ''
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return ''
  try {
    return d.toLocaleDateString(locale || undefined, { month: 'short', day: 'numeric' })
  } catch (_) {
    return d.toISOString().slice(0, 10)
  }
}

/** 存入对话框能不能点「保存」：要有名称；存到团队且文件里有客户名称时，必须勾选替换。 */
export function canSave({ name, saving, team, names, replaceNames }) {
  if (saving || !String(name || '').trim()) return false
  if (team && team.team && names && names.length && !replaceNames) return false
  return true
}

/** 去掉开头的 YAML front-matter（--- … --- 或 …），与后端 VaultLinks.frontMatterLength 同一规则。 */
export function stripFrontMatter(text) {
  const s = String(text || '')
  if (!/^\uFEFF?---/.test(s)) return s
  const lines = s.split('\n')
  if (lines[0].trim() !== '---') return s
  for (let i = 1; i < lines.length; i++) {
    const l = lines[i].trim()
    if (l === '---' || l === '...') return lines.slice(i + 1).join('\n')
  }
  return s
}
