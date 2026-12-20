// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// Web 插件桥 docs.* / extract.* / ai.status / ai.signIn（dev-board#2506 PR-B）。
// pluginId 与 projectId 只取宿主注入值，插件参数里同名字段一律丢弃；权限只做宿主侧前置检查，后端才是权威。
// extract.confirm 的费用确认框由宿主渲染（confirmSpend），插件无法绕过。依赖全部注入，便于 node 下测试。

const DOCS = new Set(['docs.list', 'docs.create', 'docs.get', 'docs.patch', 'docs.rename', 'docs.delete'])
const EXTRACT = new Set(['extract.start', 'extract.status', 'extract.results', 'extract.confirm', 'extract.cancel',
  'extract.resume', 'extract.passage', 'extract.estimate', 'extract.parseDrl',
  'extract.suggestColumns', 'extract.improvePrompt'])
const TABULAR_AI = new Set(['tabular.ask', 'tabular.batchPreview', 'tabular.batchApply', 'tabular.batchUndo', 'tabular.ddReport'])
const TABULAR_COLLAB = new Set([
  'tabular.members',
  'tabular.assignments.list', 'tabular.assignments.set',
  'tabular.comments.counts', 'tabular.comments.list', 'tabular.comments.add', 'tabular.comments.resolve',
  'tabular.audit.list', 'tabular.audit.record',
  'tabular.notifications.list', 'tabular.notifications.read',
  'tabular.shares.list', 'tabular.shares.create', 'tabular.shares.revoke',
  'tabular.templates.list', 'tabular.templates.save', 'tabular.templates.delete',
])
const TABULAR = new Set([...TABULAR_AI, ...TABULAR_COLLAB])
const AI = new Set(['ai.status', 'ai.signIn'])

export const PLUGIN_DOCS_METHODS = Object.freeze([...DOCS, ...EXTRACT, ...TABULAR, ...AI])

const isPlainObject = v => !!v && typeof v === 'object' && !Array.isArray(v)
const isId = v => typeof v === 'string' && v.length > 0 && v.length <= 64
const isRef = v => (typeof v === 'string' && v.length > 0 && v.length <= 64) || (Number.isInteger(v) && v >= 0)
const optNumber = v => v === undefined || v === null || (Number.isInteger(v) && v >= 0)

/** 插件参数去掉 pluginId/projectId 后作为请求体（作用域只来自宿主构造的路径） */
function bodyOf(params) {
  const { pluginId: _p, projectId: _q, ...body } = params
  return body
}

/**
 * @param {object} deps
 * @param {() => string} deps.pluginId
 * @param {() => string|number} deps.projectId
 * @param {(name: string) => boolean} deps.hasPermission
 * @param {object} deps.api  services/pluginDocsApi.js 的导出
 * @param {(run: object) => Promise<boolean>} deps.confirmSpend  宿主费用确认框
 * @param {() => Promise<boolean>} deps.signIn  宿主就地登录（requireAccount）
 * @param {(zh: string, en: string) => string} [deps.L]
 * @param {() => boolean} [deps.isCurrent]  插件会话是否仍是发起时那一代
 */
export function createPluginDocsBridge({ pluginId, projectId, hasPermission, api, confirmSpend, signIn, L = (zh, en) => en, isCurrent = () => true }) {
  const fail = (code, message, extra) => ({ ok: false, error: { code, message, ...(extra || {}) } })
  const invalid = message => fail('invalid_params', message)
  const denied = permission => fail('permission_denied', L('manifest.permissions 未声明 ', 'Permission not declared in manifest.permissions: ') + permission)
  const stale = () => fail('cancelled', L('插件上下文已变化', 'Plugin context changed'))

  async function run(method, params, pid, pr) {
    switch (method) {
      case 'docs.list':
        if (params.kind != null && typeof params.kind !== 'string') return invalid(L('kind 必须是字符串', 'kind must be a string'))
        return api.listPluginDocs(pid, pr, params.kind || undefined)
      case 'docs.create':
        if (typeof params.name !== 'string' || !params.name.trim() || typeof params.kind !== 'string' || !params.kind) {
          return invalid(L('缺少 name 或 kind', 'Missing name or kind'))
        }
        return api.createPluginDoc(pid, pr, { name: params.name, kind: params.kind })
      case 'docs.get': {
        if (!isId(params.id)) return invalid(L('id 无效', 'Invalid id'))
        if (params.keys != null && (!Array.isArray(params.keys) || params.keys.some(k => typeof k !== 'string'))) return invalid(L('keys 必须是字符串数组', 'keys must be an array of strings'))
        if (!optNumber(params.limit)) return invalid(L('limit 无效', 'Invalid limit'))
        const { prefix, keys, after, limit } = params
        return api.getPluginDoc(pid, pr, params.id, { prefix, keys, after, limit })
      }
      case 'docs.patch': {
        if (!isId(params.id)) return invalid(L('id 无效', 'Invalid id'))
        if (params.set != null && !isPlainObject(params.set)) return invalid(L('set 必须是对象', 'set must be an object'))
        if (params.remove != null && (!Array.isArray(params.remove) || params.remove.some(k => typeof k !== 'string'))) return invalid(L('remove 必须是字符串数组', 'remove must be an array of strings'))
        if (params.ifVersions != null && !isPlainObject(params.ifVersions)) return invalid(L('ifVersions 必须是对象', 'ifVersions must be an object'))
        const { set, remove, ifVersions } = params
        return api.patchPluginDoc(pid, pr, params.id, { set, remove, ifVersions })
      }
      case 'docs.rename':
        if (!isId(params.id)) return invalid(L('id 无效', 'Invalid id'))
        if (typeof params.name !== 'string' || !params.name.trim()) return invalid(L('缺少 name', 'Missing name'))
        return api.renamePluginDoc(pid, pr, params.id, { name: params.name })
      case 'docs.delete':
        if (!isId(params.id)) return invalid(L('id 无效', 'Invalid id'))
        return api.deletePluginDoc(pid, pr, params.id)
      case 'extract.start': {
        if (!isId(params.tableId) || !Array.isArray(params.files) || !Array.isArray(params.columns)) {
          return invalid(L('缺少 tableId、files 或 columns', 'Missing tableId, files or columns'))
        }
        if (params.skip != null && !Array.isArray(params.skip)) return invalid(L('skip 必须是数组', 'skip must be an array'))
        if (params.fileGroups != null && !isPlainObject(params.fileGroups)) return invalid(L('fileGroups 必须是对象', 'fileGroups must be an object'))
        if (params.dependencyValues != null && !isPlainObject(params.dependencyValues)) return invalid(L('dependencyValues 必须是对象', 'dependencyValues must be an object'))
        const data = await api.startExtractRun(pid, pr, bodyOf(params))
        if (data && data.inProgress) {
          return fail('run_in_progress', L('该表已有进行中的提取', 'An extraction is already running for this table'), { runId: data.runId })
        }
        return data
      }
      case 'extract.estimate': {
        // 开跑前的预估（film round 2 #5）：只读，不建运行、不调模型、不做扫描件识别
        const files = params.fileIds != null ? params.fileIds : params.files
        if (!Array.isArray(files) || !files.length || !Array.isArray(params.columns)) {
          return invalid(L('缺少 fileIds 或 columns', 'Missing fileIds or columns'))
        }
        if (params.tableId != null && !isId(params.tableId)) return invalid(L('tableId 无效', 'Invalid tableId'))
        if (params.skip != null && !Array.isArray(params.skip)) return invalid(L('skip 必须是数组', 'skip must be an array'))
        if (params.fileGroups != null && !isPlainObject(params.fileGroups)) return invalid(L('fileGroups 必须是对象', 'fileGroups must be an object'))
        const { tableId, columns, skip, language, fileGroups, tableInstructions } = bodyOf(params)
        return api.estimateExtractRun(pid, pr, {
          tableId, fileIds: files, columns, skip, language,
          ...(fileGroups ? { fileGroups } : {}),
          ...(typeof tableInstructions === 'string' && tableInstructions.trim() ? { tableInstructions } : {})
        })
      }
      case 'extract.parseDrl': {
        const hasFile = params.fileId != null && params.fileId !== ''
        const hasUpload = typeof params.contentBase64 === 'string' && params.contentBase64.trim().length > 0
        const hasText = typeof params.text === 'string' && params.text.trim().length > 0
        if (!hasFile && !hasUpload && !hasText) {
          return invalid(L('缺少尽调清单文件或正文', 'Missing DRL fileId, uploaded content, or text'))
        }
        if (hasFile && !isRef(params.fileId)) return invalid(L('fileId 无效', 'Invalid fileId'))
        if (!optNumber(params.maxColumns)) return invalid(L('maxColumns 无效', 'Invalid maxColumns'))
        return api.parseExtractDrl(pid, pr, bodyOf(params))
      }
      case 'extract.suggestColumns': {
        if (typeof params.goal !== 'string' || !params.goal.trim()) {
          return invalid(L('缺少审阅目标 goal', 'Missing review goal'))
        }
        if (params.sampleFileIds != null && (!Array.isArray(params.sampleFileIds) || params.sampleFileIds.some(f => !isRef(f)))) {
          return invalid(L('sampleFileIds 无效', 'Invalid sampleFileIds'))
        }
        if (!optNumber(params.maxColumns)) return invalid(L('maxColumns 无效', 'Invalid maxColumns'))
        return api.suggestExtractColumns(pid, pr, bodyOf(params))
      }
      case 'extract.improvePrompt': {
        const hasPrompt = typeof params.prompt === 'string' && params.prompt.trim().length > 0
        const hasTitle = typeof params.title === 'string' && params.title.trim().length > 0
        if (!hasPrompt && !hasTitle) {
          return invalid(L('缺少需要优化的问法或标题', 'Missing prompt or title to improve'))
        }
        return api.improveExtractPrompt(pid, pr, bodyOf(params))
      }
      case 'extract.status':
        if (isId(params.runId)) return api.getExtractRun(pid, pr, params.runId)
        if (isId(params.tableId)) return api.getActiveExtractRun(pid, pr, params.tableId)
        return invalid(L('需要 runId 或 tableId', 'runId or tableId is required'))
      case 'extract.results':
        if (!isId(params.tableId)) return invalid(L('tableId 无效', 'Invalid tableId'))
        if (!optNumber(params.sinceSeq) || !optNumber(params.limit)) return invalid(L('sinceSeq 或 limit 无效', 'Invalid sinceSeq or limit'))
        return api.getExtractCells(pid, pr, params.tableId, { sinceSeq: params.sinceSeq, limit: params.limit })
      case 'extract.confirm': {
        if (!isId(params.runId)) return invalid(L('runId 无效', 'Invalid runId'))
        const current = await api.getExtractRun(pid, pr, params.runId)
        const target = current && current.run
        if (!target || target.status !== 'awaiting_confirmation') {
          return fail('invalid_state', L('该提取当前不需要确认', 'This extraction is not awaiting confirmation'))
        }
        if (!isCurrent()) return stale()
        const accepted = await confirmSpend(target)
        if (!isCurrent()) return stale()
        if (!accepted) return fail('declined', L('用户未确认费用', 'The user declined the cost'))
        await api.confirmExtractRun(pid, pr, params.runId)
        return {}
      }
      case 'extract.cancel':
      case 'extract.resume':
        if (!isId(params.runId)) return invalid(L('runId 无效', 'Invalid runId'))
        await (method === 'extract.cancel' ? api.cancelExtractRun : api.resumeExtractRun)(pid, pr, params.runId)
        return {}
      case 'extract.passage':
        if (!isId(params.tableId) || !isRef(params.fileId) || typeof params.quote !== 'string' || !params.quote) {
          return invalid(L('缺少 tableId、fileId 或 quote', 'Missing tableId, fileId or quote'))
        }
        if (!optNumber(params.occurrence) || !optNumber(params.before) || !optNumber(params.after)) {
          return invalid(L('occurrence、before 或 after 无效', 'Invalid occurrence, before or after'))
        }
        return api.getExtractPassage(pid, pr, bodyOf(params))
      case 'tabular.ask': {
        if (!isId(params.tableId) || typeof params.question !== 'string' || !params.question.trim()) {
          return invalid(L('缺少 tableId 或 question', 'Missing tableId or question'))
        }
        const { tableId, question, fileIds, language } = bodyOf(params)
        return api.askTabularTable(pid, pr, tableId, { question, fileIds, language })
      }
      case 'tabular.batchPreview': {
        if (!isId(params.tableId) || typeof params.instruction !== 'string' || !params.instruction.trim()) {
          return invalid(L('缺少 tableId 或 instruction', 'Missing tableId or instruction'))
        }
        if (!optNumber(params.startOffset) || !optNumber(params.maxRowsToInspect)) {
          return invalid(L('startOffset 或 maxRowsToInspect 无效', 'Invalid startOffset or maxRowsToInspect'))
        }
        const { tableId, instruction, operation, colId, overrideLocked, language, startOffset, maxRowsToInspect } = bodyOf(params)
        const payload = { instruction, operation, colId, overrideLocked: !!overrideLocked, language }
        if (startOffset != null) payload.startOffset = startOffset
        if (maxRowsToInspect != null) payload.maxRowsToInspect = maxRowsToInspect
        return api.previewTabularBatch(pid, pr, tableId, payload)
      }
      case 'tabular.batchApply': {
        if (!isId(params.tableId) || !isId(params.previewId)) {
          return invalid(L('缺少 tableId 或 previewId', 'Missing tableId or previewId'))
        }
        const { tableId, previewId, overrideLocked } = bodyOf(params)
        return api.applyTabularBatch(pid, pr, tableId, { previewId, overrideLocked: !!overrideLocked })
      }
      case 'tabular.batchUndo': {
        if (!isId(params.tableId) || !isId(params.batchId)) {
          return invalid(L('缺少 tableId 或 batchId', 'Missing tableId or batchId'))
        }
        const { tableId, batchId } = bodyOf(params)
        return api.undoTabularBatch(pid, pr, tableId, { batchId })
      }
      case 'tabular.ddReport': {
        if (!isId(params.tableId)) {
          return invalid(L('缺少 tableId', 'Missing tableId'))
        }
        const {
          tableId, scope, language, fileIds, folderPath, fileName, includeAiSummary,
          clientPosture, transactionContext, materiality, cutoffDate
        } = bodyOf(params)
        const payload = { scope, language, fileIds, folderPath, fileName, includeAiSummary }
        if (clientPosture != null) payload.clientPosture = clientPosture
        if (transactionContext != null) payload.transactionContext = transactionContext
        if (materiality != null) payload.materiality = materiality
        if (cutoffDate != null) payload.cutoffDate = cutoffDate
        return api.generateTabularDdReport(pid, pr, tableId, payload)
      }
      case 'ai.status':
        return api.getPluginAiStatus(pid)
      case 'ai.signIn':
        return { connected: !!(await signIn()) }
      case 'tabular.members':
        return api.listTabularMembers(pid, pr)
      case 'tabular.assignments.list':
        if (!isId(params.tableId)) return invalid(L('tableId 无效', 'Invalid tableId'))
        return api.listTabularAssignments(pid, pr, params.tableId)
      case 'tabular.assignments.set': {
        if (!isId(params.tableId)) return invalid(L('tableId 无效', 'Invalid tableId'))
        const fileIds = Array.isArray(params.fileIds) ? params.fileIds : (params.fileId != null ? [params.fileId] : null)
        if (!fileIds || !fileIds.length || fileIds.some(f => !isRef(f))) return invalid(L('缺少 fileIds', 'Missing or invalid fileIds'))
        if (params.assigneeUserId != null && !isRef(params.assigneeUserId)) return invalid(L('assigneeUserId 无效', 'Invalid assigneeUserId'))
        return api.assignTabularRows(pid, pr, params.tableId, { fileIds, assigneeUserId: params.assigneeUserId ?? null })
      }
      case 'tabular.comments.counts':
        if (!isId(params.tableId)) return invalid(L('tableId 无效', 'Invalid tableId'))
        return api.getTabularCommentCounts(pid, pr, params.tableId)
      case 'tabular.comments.list':
        if (!isId(params.tableId)) return invalid(L('tableId 无效', 'Invalid tableId'))
        if (params.fileId != null && !isRef(params.fileId)) return invalid(L('fileId 无效', 'Invalid fileId'))
        if (params.columnId != null && !isId(params.columnId)) return invalid(L('columnId 无效', 'Invalid columnId'))
        return api.listTabularComments(pid, pr, params.tableId, { fileId: params.fileId, columnId: params.columnId })
      case 'tabular.comments.add':
        if (!isId(params.tableId) || !isRef(params.fileId) || !isId(params.columnId) || typeof params.body !== 'string' || !params.body.trim()) {
          return invalid(L('缺少 tableId、fileId、columnId 或评论内容', 'Missing tableId, fileId, columnId or comment body'))
        }
        if (params.parentId != null && !isId(params.parentId)) return invalid(L('parentId 无效', 'Invalid parentId'))
        return api.addTabularComment(pid, pr, params.tableId, {
          fileId: params.fileId, columnId: params.columnId, parentId: params.parentId || undefined, body: params.body
        })
      case 'tabular.comments.resolve':
        if (!isId(params.tableId) || !isId(params.commentId)) return invalid(L('缺少 tableId 或 commentId', 'Missing tableId or commentId'))
        return api.resolveTabularComment(pid, pr, params.tableId, params.commentId, { resolved: params.resolved !== false })
      case 'tabular.notifications.list':
        if (params.page != null && (!Number.isInteger(params.page) || params.page < 0)) return invalid()
        return api.listTabularNotifications(pid, pr, params.page)
      case 'tabular.notifications.read':
        if (typeof params.id !== 'string' || !/^[0-9a-f-]{36}$/i.test(params.id)) return invalid()
        return api.readTabularNotification(pid, pr, params.id)
      case 'tabular.audit.list':
        if (!isId(params.tableId)) return invalid(L('tableId 无效', 'Invalid tableId'))
        if (params.fileId != null && !isRef(params.fileId)) return invalid(L('fileId 无效', 'Invalid fileId'))
        if (params.columnId != null && !isId(params.columnId)) return invalid(L('columnId 无效', 'Invalid columnId'))
        if (!optNumber(params.limit)) return invalid(L('limit 无效', 'Invalid limit'))
        if (params.after != null && !/^[0-9A-Z]{26}$/.test(params.after)) return invalid()
        return api.listTabularAudit(pid, pr, params.tableId, { fileId: params.fileId, columnId: params.columnId, limit: params.limit, after: params.after })
      case 'tabular.audit.record':
        if (!isId(params.tableId) || !isRef(params.fileId) || !isId(params.columnId) || typeof params.eventType !== 'string' || !params.eventType) {
          return invalid(L('缺少审计事件参数', 'Missing audit event parameters'))
        }
        return api.recordTabularAudit(pid, pr, params.tableId, {
          fileId: params.fileId, columnId: params.columnId, eventType: params.eventType,
          oldValue: typeof params.oldValue === 'string' ? params.oldValue : undefined,
          newValue: typeof params.newValue === 'string' ? params.newValue : undefined,
          detail: isPlainObject(params.detail) ? params.detail : undefined,
        })
      case 'tabular.shares.list':
        if (!isId(params.tableId)) return invalid(L('tableId 无效', 'Invalid tableId'))
        return api.listTabularShares(pid, pr, params.tableId)
      case 'tabular.shares.create':
        if (!isId(params.tableId) || !Array.isArray(params.selectedColumns) || !params.selectedColumns.length) {
          return invalid(L('缺少 tableId 或 selectedColumns', 'Missing tableId or selectedColumns'))
        }
        return api.createTabularShare(pid, pr, params.tableId, bodyOf(params))
      case 'tabular.shares.revoke':
        if (!isId(params.tableId) || !isId(params.shareId)) return invalid(L('缺少 tableId 或 shareId', 'Missing tableId or shareId'))
        return api.revokeTabularShare(pid, pr, params.tableId, params.shareId)
      case 'tabular.templates.list':
        return api.listTabularTemplates(pid, pr)
      case 'tabular.templates.save':
        if (typeof params.name !== 'string' || !params.name.trim() || !Array.isArray(params.columns) || !params.columns.length) {
          return invalid(L('缺少模板名称或列定义', 'Missing template name or columns'))
        }
        return api.saveTabularTemplate(pid, pr, bodyOf(params))
      case 'tabular.templates.delete':
        if (!isId(params.templateId)) return invalid(L('缺少 templateId', 'Missing templateId'))
        return api.deleteTabularTemplate(pid, pr, params.templateId)
    }
    return null
  }

  return {
    async request(method, params) {
      const isDocs = DOCS.has(method)
      const isExtract = EXTRACT.has(method)
      const isTabular = TABULAR.has(method)
      if (!isDocs && !isExtract && !isTabular && !AI.has(method)) return null
      const args = isPlainObject(params) ? params : {}
      if (isExtract) {
        if (!hasPermission('file_read')) return denied('file_read')
        if (!hasPermission('ai')) return denied('ai')
      } else if (isTabular) {
        const isTrackB = method === 'tabular.ask' || method === 'tabular.batchPreview'
          || method === 'tabular.batchApply' || method === 'tabular.batchUndo' || method === 'tabular.ddReport'
        if (isTrackB) {
          const needsWrite = method === 'tabular.batchApply' || method === 'tabular.batchUndo' || method === 'tabular.ddReport'
          const needsRead = !needsWrite || method === 'tabular.ddReport'
          const needsAi = method === 'tabular.ask' || method === 'tabular.batchPreview' || method === 'tabular.batchApply'
            || (method === 'tabular.ddReport' && args.includeAiSummary !== false)
          if (needsRead && !hasPermission('file_read')) return denied('file_read')
          if (needsWrite && !hasPermission('file_write')) return denied('file_write')
          if (needsAi && !hasPermission('ai')) return denied('ai')
        }
      } else if (!isDocs && !hasPermission('ai')) return denied('ai')
      const pid = pluginId()
      const pr = projectId()
      if ((isDocs || isExtract || isTabular) && !pr) return fail('no_project', L('当前没有打开的项目', 'No project is open'))
      try {
        const result = await run(method, args, pid, pr)
        if (result && result.ok === false && result.error) return result
        if (!isCurrent()) return stale()
        return { ok: true, result: result || {} }
      } catch (err) {
        const code = (err && typeof err.reason === 'string' && err.reason) || (err && err.quotaExceeded ? 'quota_exceeded' : 'invoke_failed')
        return fail(code, (err && err.message) || L('调用失败', 'Invocation failed'))
      }
    },
  }
}
