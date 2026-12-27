// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Incremental guard: only migrated surfaces are blocking; legacy surfaces remain an audit.
import { existsSync, readFileSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
const root = resolve(dirname(fileURLToPath(import.meta.url)), '..')
const SHARED_CONTROLS = ['AwdSelect.vue', 'AwdSwitch.vue', 'AwdDialog.vue']
export const MIGRATED_FILES = [
  ...SHARED_CONTROLS,
  'ProjectFavoritesPanel.vue',
  'VariablePanel.vue',
  'ClipboardPanel.vue',
  'EasyVoicePane.vue',
  'DdFilesPanel.vue',
  'DdRequestEditor.vue',
  'dd/DdClientChecklist.vue',
  'dd/DdClientWorkspace.vue',
  'dd/DdImportForm.vue',
  'SearchPanel.vue',
  'FileTree.vue',
  'MeetingRecordingPanel.vue',
  'MarketSidebarPanel.vue',
  'PluginDevPanel.vue',
  'PluginWorkspaceSummary.vue',
  'BrowserPane.vue',
  'ChatInterface.vue',
  'CloudAcceptDialog.vue',
  'CommandPalette.vue',
  'CompareDocDialog.vue',
  'DesensitizePane.vue',
  'EditorToolbar.vue',
  'FeedbackWidget.vue',
  'FilePickerDialog.vue',
  'FileStagingArea.vue',
  'InviteMemberDialog.vue',
  'LitigationVisualPanel.vue',
  'MarketDetailPane.vue',
  'MarketPane.vue',
  'OptionalComponentCard.vue',
  'OptionalComponentsDialog.vue',
  'PluginGuidePane.vue',
  'QuickOpenPanel.vue',
  'RechargeDialog.vue',
  'ReviewPanel.vue',
  'AgentMessage/ChatTurnRail.vue',
  'AgentMessage/MentionPicker.vue',
  'AgentMessage/ProcessCard.vue',
  'AgentMessage/QuestionCard.vue',
  'AgentMessage/RootBubble.vue',
  'AgentMessage/SubtaskResultCard.vue',
  'AgentMessage/ThinkingCard.vue',
  'AgentMessage/TodoProgressCard.vue',
  'AgentMessage/WalkthroughCard.vue',
  'account/AccountLoginDialog.vue',
  'admin/AdminPane.vue',
  'calendar/AgendaPanel.vue',
  'calendar/MentionInput.vue',
  'calendar/TaskDialog.vue',
  'calendar/TaskRow.vue',
  'collab/CollabDialog.vue',
  'collab/SubmitDraftGuide.vue',
  'project-home/ActivityFeed.vue',
  'project-home/FileNameText.vue',
  'project-home/ProfileHeader.vue',
  'project-home/ProjectHomePane.vue',
  'project-home/ProjectNextPane.vue',
  'project-list/AccountProjectCatalog.vue',
  'project-list/ProjectListPane.vue',
  'tmeet/TencentMeetingTranscriptPane.vue',
  'userprofile/PersonalFavoritesPanel.vue',
  'userprofile/PersonalSettingsPanel.vue',
  'userprofile/PersonalTodosPanel.vue',
  'userprofile/PersonalWorkLogPanel.vue',
  'version/VersionPanel.vue',
  'welcome/WelcomePane.vue',
  '../pages/client-portal/client-portal.vue',
  '../pages/identity/identity.vue',
  '../pages/launch/launch.vue',
  '../pages/login/login.vue',
  '../pages/newproject/index.vue',
  '../pages/project-overview/project-overview.vue',
].map(f => f.startsWith('../') ? `frontend/src/${f.slice(3)}` : `frontend/src/components/${f}`)

export function checkStyles(source, filename, definedTokens) {
  const failures = []
  const localTokens = new Set([...source.matchAll(/(--awd-[\w-]+)\s*:/g)].map(m => m[1]))
  for (const match of source.matchAll(/<style[^>]*>([\s\S]*?)<\/style>/g)) {
    // Declaration scanner supports nested SCSS rules; avoid installing the frontend in the lightweight CI job.
    const css = match[1].replace(/\/\*[\s\S]*?\*\//g, '').replace(/^[ \t]*\/\/[^\n]*/gm, '')
    for (const declaration of css.matchAll(/(?:^|[;{}])\s*([-\w]+)\s*:\s*([^;{}]+)/g)) {
      const [, prop, value] = declaration
      if (definedTokens) {
        for (const ref of value.matchAll(/var\(\s*(--awd-[\w-]+)/g)) {
          if (!definedTokens.has(ref[1]) && !localTokens.has(ref[1])) failures.push(`${filename}: unknown token ${ref[1]}`)
        }
      }
      if (prop.startsWith('--')) continue
      const colorProperty = /(?:^|-)(?:color|background|border|shadow|outline|fill|stroke)(?:-|$)/.test(prop)
      const color = colorProperty && /#[\da-f]{3,8}\b|\b(?:rgb|hsl)a?\s*\(|\b(?:white|black|red|blue|green)\b/i.test(value)
      const sizing = /^(?:border-radius|font-size|font)$/.test(prop) && /(?:\d*\.)?\d+(?:px|rem)\b/.test(value)
      // Round count badges are structural pills, not rounded content cards.
      const pill = prop === 'border-radius' && /^(?:99|999)px\s*$/.test(value.trim())
      // Media previews, glyphs and dock tiles keep their content geometry. Shared controls have no such exception.
      const controlHeight = SHARED_CONTROLS.some(f => filename.endsWith(f)) && /^(?:min-)?height$/.test(prop) && /\d+(?:px|rem)\b/.test(value)
      // Narrow legacy/domain exceptions: FileTree's two text glyphs; recording timer;
      // speaker slot 3 must match media/speakerColors.js until a coordinated palette migration.
      const context = css.slice(0, declaration.index + (declaration[0].startsWith('{') ? 1 : 0))
      const selector = context.match(/([^{}]+)\{[^{}]*$/)?.[1].trim()
      const domainException = (filename.endsWith('/FileTree.vue') && ['.folder-icon', '.new-folder-btn .btn-plus'].includes(selector) && prop === 'font-size' && value.trim() === '18px')
        || (filename.endsWith('/MeetingRecordingPanel.vue') && ((selector === '.mr-live-time' && prop === 'font-size' && value.trim() === '20px')
          || (selector === '.sp-3' && ((prop === 'background' && value.trim() === '#F5EBFF') || (prop === 'color' && value.trim() === '#7A3FBF')))))
      // Existing on-accent fallback remains usable before host theme tokens arrive.
      const hostFallback = filename.endsWith('/PluginWorkspaceSummary.vue') && selector === '.plugin-summary-open'
        && prop === 'color' && /^var\(--awd-text-on-accent,\s*#fff\)$/i.test(value.trim())
      if (!domainException && !hostFallback && (color || (sizing && !pill) || controlHeight)) failures.push(`${filename}: ${prop}: ${value.trim()}`)
    }
  }
  return failures
}

// <style src="./x.scss"> 外链样式此前整段漏检（POLISH X20）：把外链文件内联进来，按同一规则扫。
// 外链文件里的存量问题记在 design-system-baseline.json（只许减少），新问题照常拦。
export function expandStyleSources(source, filename) {
  return source.replace(/<style([^>]*?)\bsrc=["']([^"']+)["']([^>]*)>\s*<\/style>/g, (_all, pre, src, post) => {
    const file = resolve(root, dirname(filename), src)
    return existsSync(file) ? `<style${pre}${post}>${readFileSync(file, 'utf8')}</style>` : _all
  })
}

/** <style src="…"> 指向的外链样式表内容（按出现顺序；文件不存在的跳过）。 */
export function externalStyleSheets(source, filename) {
  const out = []
  for (const m of source.matchAll(/<style[^>]*?\bsrc=["']([^"']+)["'][^>]*>/g)) {
    const file = resolve(root, dirname(filename), m[1])
    if (existsSync(file)) out.push(readFileSync(file, 'utf8'))
  }
  return out
}

export function overBaseline(failures, baseline) {
  const left = new Map()
  for (const b of baseline) left.set(b, (left.get(b) || 0) + 1)
  const extra = []
  for (const f of failures) {
    const n = left.get(f) || 0
    if (n > 0) left.set(f, n - 1)
    else extra.push(f)
  }
  const stale = [...left].filter(([, n]) => n > 0).map(([f]) => f)
  return { extra, stale }
}

export function checkTokenContract(app, theme) {
  const definitions = new Set([...app.matchAll(/(--awd-[\w-]+)\s*:/g)].map(m => m[1]))
  const namesSource = theme.match(/export const THEME_TOKEN_NAMES = \[([\s\S]*?)\n\]/)?.[1] || ''
  const names = [...namesSource.replace(/\/\/[^\n]*/g, '').matchAll(/'([^']+)'/g)].map(m => '--awd-' + m[1])
  const failures = names.filter(n => !definitions.has(n)).map(n => `undefined exported token: ${n}`)
  if (new Set(names).size !== names.length) failures.push('duplicate exported token')
  for (const n of definitions) {
    if (/^--awd-(?:space-|control-height|radius-|font-size-|line-height-|focus-|motion-|switch-|panel-|font-(?:serif|sans|mono))/.test(n) && !names.includes(n)) failures.push(`missing iframe token: ${n}`)
  }
  return failures
}

export function run() {
  const app = readFileSync(resolve(root, 'frontend/src/App.vue'), 'utf8')
  const definedTokens = new Set([...app.matchAll(/(--awd-[\w-]+)\s*:/g)].map(m => m[1]))
  const failures = MIGRATED_FILES.flatMap(f => checkStyles(readFileSync(resolve(root, f), 'utf8'), f, definedTokens))
  // 只扫外链文件本身（不对 HTML 做二次正则剥离；CodeQL js/incomplete-multi-character-sanitization #375）
  const external = MIGRATED_FILES.flatMap(f => externalStyleSheets(readFileSync(resolve(root, f), 'utf8'), f)
    .flatMap(css => checkStyles(`<style>${css}</style>`, f, definedTokens)))

  const baselinePath = resolve(root, 'scripts/design-system-baseline.json')
  const baseline = existsSync(baselinePath) ? JSON.parse(readFileSync(baselinePath, 'utf8')) : []
  const { extra, stale } = overBaseline(external, baseline)
  failures.push(...extra.map(f => `${f}   (in an external <style src> file; existing ones are listed in scripts/design-system-baseline.json)`))
  if (stale.length) console.log(`design-system baseline: ${stale.length} entries are fixed — remove them from scripts/design-system-baseline.json`)
  failures.push(...checkTokenContract(readFileSync(resolve(root, 'frontend/src/App.vue'), 'utf8'), readFileSync(resolve(root, 'frontend/src/utils/appTheme.js'), 'utf8')))
  if (failures.length) { console.error(failures.join('\n')); return 1 }
  console.log(`Design system guard passed (${MIGRATED_FILES.length} migrated surfaces; theme export contract).`)
  return 0
}
if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) process.exitCode = run()
