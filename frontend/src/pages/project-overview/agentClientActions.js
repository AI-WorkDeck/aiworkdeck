// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// project-overview.vue 的 AI 指令路由：SSE client_action 分发、
// doc 流式写入缓冲、编辑器打开/重载/命令执行与结果回传。
// 经展开进组件 methods（纯搬移，Phase 1 外置），`this` 即 project-overview 页面实例。
import { beginCheckpointSaveBarrier, endCheckpointSaveBarrier, checkpointSaveBarrier, findCheckpointSaveBarrier, reconcileCheckpointSaveBarrier, pendingDocumentSaveFileIds } from '@/utils/checkpointSaveBarrier.js'
import { sendEditorResult, getFileDetail, getCheckpointRestoreWriteState, fetchProjectFileBytes, createComparisonFile } from '@/services/api.js'
import { isDocxDoc, runDocxComparison } from '@/utils/docxComparison.js'
import { createSerialQueue } from '@/utils/asyncSerialize.js'
import { DOC_MUTATED_EVENT, DOC_EDIT_FAILED_EVENT, DOC_MUTATED_DEBOUNCE_MS, isDocMutatingAction, isDocEditAction } from '@/utils/docEvents.js'
import { actionBudgetMs } from '@/composables/zetaOfficeRelay.js'
import { agentPdfExportResult } from './agentPdfExport.js'
import { aiBlockedFeatureOn, aiRefusalKey } from '@/utils/aiAccess.js'
import { createProjectVersionActionRunner, createProjectVersionMergeApi, versionActionMayWrite } from '@/utils/projectVersionAction.js'
import { announceAiChangesWithdrawn } from '@/utils/aiChangesWithdrawn.js'
import { protectProjectVersionEditors } from '@/utils/projectVersionEditors.js'
import { flushDirtyEditors } from './flushDirtyEditors.js'
import { setGlobalOverlay } from '@/utils/overlayState.js'
import { getSessionId, getCurrentUser } from '@/utils/auth.js'
import { getApiBaseUrl, getCloudAccountGeneration, getProjectVersionActionState, executeProjectVersionAction, continueProjectVersionMerge, continueProjectVersionMergeFile, getVersionStatus } from '@/services/api.js'

// AI 命令等编辑器启动的上限（dev-board#1018）。**必须低于后端 editor_command 的等待上限**
// （EditorBridgeService 读写类 120s）：后端先到点的话，模型收到的是普通超时错误而不是
// EDITOR_BOOTING，「等就绪、重试同一步」这套就白做了。超过就回 EDITOR_BOOTING，模型重试时再等一轮。
// 表外命令后端只等 30s（EDITOR_ACTION_TIMEOUT），所以实际上限还要按命令收紧：
// min(100s, 该命令的后端预算 - 10s 余量)，预算经 zetaOfficeRelay.actionBudgetMs 取（三处同表）。
const EDITOR_BOOT_WAIT_CAP_MS = 100000
const EDITOR_BOOT_WAIT_MARGIN_MS = 10000

// 落字被挡住（编辑器未就绪/目标不匹配）时的重试节奏：300ms 一次、最多 100 次（约 30 秒）。
// 有上限是为了不把定时器无限期挂在页面上；上限用尽后缓冲仍然留着，流结束时还会再试一次。
const DOC_STREAM_RETRY_MS = 300
const DOC_STREAM_MAX_RETRIES = 100

// CRITICAL（审计 dev-board#74）：流式缓冲与它究竟该写进哪个文档必须绑在一起才能判断
// "现在还能不能落字"。syncLibreExecutor（librePool.js）会把 libreOfficeExecutor 重指到
// "当前活动文件"——生成期间用户切一次 tab，flush 就会把 AI 写的内容悄悄插进一份无关文档。
// targetFileId 是流式会话在 doc_open_file_sync 时绑定的文件；currentFileId 是 executor
// 此刻实际服务的文件（resolveLibreExecutorFileId 反查）。两者对不上就不许写。
// targetFileId 为空（理论上不会发生，流式协议恒先 open_sync 才有 stream_data）时放行，
// 与改动前的行为保持一致，不无谓收紧。
export function shouldFlushDocStream(targetFileId, currentFileId) {
    if (targetFileId == null) return true
    return currentFileId != null && String(currentFileId) === String(targetFileId)
}

/**
 * 项目版本操作（AI 退回版本/检查点恢复）要保护并重载的编辑器：只限项目文件。
 * 团队知识库编辑器（PlainTextEditor 带 vault 适配器）登记在 _plainTextRefs.vault 只为了退出/切项目时落盘，
 * 它没有项目文件 id，被当成项目文件重载会失败并把所有编辑器拖进错误态（#1879 review b-1）。
 */
function versionEditorInstances(libreRefs, plainTextRefs) {
    return [...new Set([...Object.values(libreRefs || {}), ...Object.values(plainTextRefs || {})]
        .filter(inst => inst?.file && !inst._vault))]
}

/**
 * 检查点恢复要保护并重载的编辑器：LOWA 实例与纯文本编辑器（dev-board#2087：.md/.txt 的「撤销本次 AI 修改」）。
 * 两种都实现 prepareCheckpointRestore / reloadFromBackend / failCheckpointRestore；
 * ready/executor 只有 LOWA 有，纯文本编辑器的就绪由它自己的 prepare 判定（phase/_loadOk）。
 */
function checkpointEditorInstances(libreRefs, plainTextRefs, fileId) {
    return versionEditorInstances(libreRefs, plainTextRefs).filter(inst => String(inst.file.id) === String(fileId))
}
const isPlainTextEditor = (plainTextRefs, inst) => Object.values(plainTextRefs || {}).includes(inst)

export const agentClientActionMethods = {
    async handleProjectVersionAction(action) {
        if (!this._projectVersionRunner) {
            const holder = Symbol('project-version-action')
            const identity = () => JSON.stringify([getApiBaseUrl(), getSessionId(), getCurrentUser()?.id, getCloudAccountGeneration()])
            const instances = () => versionEditorInstances(this._libreRefs, this._plainTextRefs)
            const blockKey = event => { event.preventDefault(); event.stopImmediatePropagation() }
            this._projectVersionRunner = createProjectVersionActionRunner({
                capture: command => {
                    const owner = identity(), projectId = this.projectId
                    return () => owner === identity() && !this._versionStatusDisposed && this.hasNamedProject && !this.isClientView &&
                        this.isActiveOverviewInstance() && String(command.params?.projectId) === String(projectId) && this.projectId === projectId &&
                        (this.chatPaneFor?.(command.conversationId) || this.$refs.chatInterface)?.currentConversationId === command.conversationId
                },
                unsupportedEditor: () => [...this.leftFiles, ...this.rightFiles].some(file => file && this.isDrawioFile(file)),
                busy: () => !!this.documentMergeState?.running,
                streaming: () => !!(this._docStreamActive || this._docStreamBusy || (this._docStreamBuffer && !this._projectVersionStreamInterrupted)),
                state: async command => (await getProjectVersionActionState(command.params.operationId, command.conversationId))?.data,
                execute: async command => (await executeProjectVersionAction(command.params.operationId, command.conversationId))?.data,
                wait: ms => new Promise(resolve => setTimeout(resolve, ms)),
                block: (active, operationId) => {
                    if (active) {
                        this._projectVersionBusy = operationId
                        setGlobalOverlay(true, holder)
                        if (typeof window !== 'undefined') {
                            document.activeElement?.blur?.()
                            window.focus()
                            window.addEventListener('keydown', blockKey, true)
                        }
                    } else if (this._projectVersionBusy === operationId) {
                        this._projectVersionBusy = null
                        this._projectVersionReload = null
                        this._projectVersionContinue = null
                        this._projectVersionMergeApi = null
                        if (typeof window !== 'undefined') window.removeEventListener('keydown', blockKey, true)
                        setGlobalOverlay(false, holder)
                        uni.hideLoading()
                    }
                },
                progress: stage => uni.showLoading({ title: this.$t('version.' + ({ saving: 'aiSaving', executing: 'aiExecuting', merging: 'aiMerging', reloading: 'aiReloading' }[stage])), mask: true }),
                save: async () => !(await flushDirtyEditors(this._libreRefs, [this._plainTextRefs, this._drawioRefs], { timeoutMs: 0 })).failed,
                protect: async (command, current) => {
                    const captured = instances(), owner = identity()
                    let pendingStepId = null
                    if (captured.some(inst => inst.dirty || inst.saving)) throw new Error('saveBeforeCommitFailed')
                    const files = [...this.leftFiles, ...this.rightFiles].filter(file => !file.tabType && !file.isFolder && (this.useLibreEditor(file) || this.isPlainTextFile(file)))
                    const protection = await protectProjectVersionEditors({
                        projectId: this.projectId, operationId: command.params.operationId,
                        fileIds: [...files.map(file => file.id), ...captured.map(inst => inst.file.id), ...pendingDocumentSaveFileIds(this.projectId)], instances: captured,
                        current, registered: inst => instances().includes(inst),
                        readWriteState: async () => {
                            if (this._projectVersionBusy === command.params.operationId) return { mayWrite: true }
                            if (owner !== identity()) return { mayWrite: true }
                            const state = (await getProjectVersionActionState(command.params.operationId, command.conversationId, pendingStepId))?.data
                            if (pendingStepId) return { mayWrite: state?.lastStep?.stepId !== pendingStepId ||
                                !['succeeded', 'failed'].includes(state.lastStep.status) }
                            return { mayWrite: versionActionMayWrite(state) }
                        },
                    })
                    this._projectVersionReload = protection.reload
                    this._projectVersionContinue = async () => current() && (await getProjectVersionActionState(command.params.operationId, command.conversationId))?.data?.canContinue === true
                    const operationId = command.params.operationId, conversationId = command.conversationId
                    this._projectVersionMergeApi = createProjectVersionMergeApi({ operationId, current,
                        onStep: stepId => { pendingStepId = stepId },
                        state: async stepId => (await getProjectVersionActionState(operationId, conversationId, stepId))?.data,
                        post: async body => (await continueProjectVersionMerge({ ...body, operationId, conversationId }))?.data,
                        postFile: async body => (await continueProjectVersionMergeFile({ ...body, operationId, conversationId }))?.data,
                        wait: ms => new Promise(resolve => setTimeout(resolve, ms)),
                    })
                    return protection
                },
                readStatus: async () => (await getVersionStatus(this.projectId))?.data || {},
                merge: async status => {
                    const conflict = status.sessionEndConflict || status.cloudConflict || status.adoptConflict
                    const ctx = status.sessionEndConflict ? 'session-end' : status.cloudConflict ? 'cloud' : 'adopt'
                    if (conflict) return await this._documentMerge?.onConflictStatus(conflict, ctx, {
                        canContinue: this._projectVersionContinue, api: this._projectVersionMergeApi,
                    })
                },
                holdConflict: status => this._documentMerge?.suspend(status.sessionEndConflict || status.cloudConflict,
                    status.sessionEndConflict ? 'session-end' : 'cloud'),
                refresh: async () => {
                    await this.$refs.fileTree?.loadFiles()
                    uni.$emit('awd:files-changed', { projectId: this.projectId })
                    await this.onVersionPanelStatusChanged()
                    this.collabRefreshToken += 1
                },
                openOverview: () => this.openProjectVersionPanel(),
                withdrawn: announceAiChangesWithdrawn,
            })
        }
        const result = await this._projectVersionRunner.run(action)
        const error = result.success ? null : (result.message || this.$t('version.' + result.code))
        await sendEditorResult(action.conversationId, action.requestId, true, { ...result, message: error, operationId: action.params?.operationId }, null)
    },
    handleClientAction(action) {
        // Project operations do not require an active document or an executor.
        if (action.tool === 'editor_command' && action.action === 'project_version_action') return this.handleProjectVersionAction(action)
        if (this._projectVersionBusy && action.tool === 'editor_command') {
            const busy = this.$t('version.aiActionBusy')
            return sendEditorResult(action.conversationId, action.requestId, false, this._notExecuted(busy), busy)
        }
        if (this._projectVersionBusy && ['doc_open_file', 'doc_reload_file', 'text_reload_file'].includes(action.action)) return
        console.log('[ProjectOverview] Client Action:', action)

        // 事件名单轨（dev-board#816）：后端曾对每条指令按"新名在前、旧名在后"各发一份，
        // 这里靠「先见新名」的 latch 丢掉后一份。旧名已随后端一并摘除——桌面端与后端是同一个
        // 安装包，Office/WPS 任务窗格从来只认 office_command，没有会掉队的已发布客户端。
        // 护栏 tests/project-home/editor-command-legacy-names-removed.test.mjs。

        // 插件后台任务进度（规范 v2.4 §11 Jobs）：状态已在 useAgentStream 的 client_action 入口
        // 写进 backgroundTasks（ChatInterface 的 BackgroundTaskIndicator 消费），页面这层无事可做。
        // 显式占一个分支是为了让读者在这张路由表上能找到它，而不是靠"什么都没匹配上"兜底。
        if (action.action === 'plugin_job_progress') {
            return
        }
        if (action.action === 'agent_turn_sent' || action.action === 'agent_turn_accepted') {
            this.noteAgentTurnFile(action)
            return
        }

        // 插件宿主 Docs.openFile(fileId, locator)（规范 v2.4 §11）：locator 非空时后端在
        // doc_open_file 之后追发这一条。载荷 {fileId, locator} 与 TargetView 形状兼容，
        // 直接交给 evidenceLinkActions.js 的 openFileLinkTarget(target) 打开并定位——
        // 与审阅面板「查看底稿」同一条路。
        if (action.action === 'plugin_open_locator') {
            if (!action.fileId) {
                console.warn('[ProjectOverview] No fileId in plugin_open_locator action')
                return
            }
            this.openFileLinkTarget({ fileId: action.fileId, locator: action.locator || null }, this.focusedPane || 'left')
            return
        }

        if (action.action === 'refresh_files') {
            // 对话侧栏使用独立清单，不会随 FileTree.loadFiles 更新。
            if (this.isChatMode) {
                this.loadChatWorkspaceFiles().catch(error => console.warn('[ProjectOverview] Chat files refresh failed', error))
            }
            if (this.$refs.fileTree && this.$refs.fileTree.loadFiles) {
                console.log('[ProjectOverview] Refreshing File Tree...')
                // refresh_files 不带"谁被改成了什么"（AI 改名/移动/新建都走这一条通用
                // 信号），树重新拉完之后拿它的最新清单把已开标签的名字整批对齐一遍
                // （dev-board#882）：不这样做的话 AI 把打开中的文档改名之后，树是新的，
                // 标签/窗口标题/AI「当前文档」还停在旧名。
                this.$refs.fileTree.loadFiles().then(() => this.syncOpenTabsFromFileTree())
                uni.showToast({ title: this.$t('workbenchOps.fileUpdated'), icon: 'none' })
            } else {
                // 左栏是 v-if/v-else-if 互斥链：停在别的面板（诉讼可视化、插件等）时 FileTree
                // 根本没挂载，平时由 FileTree.loadFiles() 发出的 awd:files-changed 也就不会发，
                // 订阅它的面板永远收不到「文件变了」。这里替它补发同一个事件（树挂着时不发，
                // 避免重复）。dev-board BUG-21：出第二张图后诉讼可视化画廊停在旧计数。
                uni.$emit('awd:files-changed', { projectId: this.projectId })
            }
        }
        // AI Agent 请求打开文件
        else if (action.action === 'doc_open_file') {
            this.handleEditorOpenFile(action)
        }
        // AI Agent 请求重新加载文件（用于后端修改文件后刷新编辑器）
        else if (action.action === 'doc_reload_file') {
            this.handleEditorReloadFile(action)
        }
        // AI 后端直改了纯文本文件（text_write_file / text_find_replace，dev-board#37）：
        // 刷新打开中的文本标签。
        else if (action.action === 'text_reload_file') {
            this.handleTextReloadFile(action)
        }
        // AI Agent 请求执行编辑器命令
        else if (action.tool === 'editor_command') {
            // 特殊处理同步打开命令（新建文件流式写入）
            if (action.action === 'doc_open_file_sync') {
                this.handleEditorOpenFileSync(action)
            } else {
                this.handleEditorCommand(action)
            }
        }
        // 后端流式写入数据（doc_start_stream 工具）：缓冲后经 LibreOffice 执行器落字
        else if (action.action === 'doc_stream_data') {
            if (this._docStreamIsOther(action)) return
            if (action.gap) this._docStreamFailReason = this._docStreamText('docStreamReasonBlocked', '内容没能写进文档')
            this.handleDocStreamData(action.content || '')
        }
        // 后端流式写入结束：冲掉本地缓冲后让 worker 收尾（写掉尾行/尾表并复位状态机）。
        // 失败原因经 action.report 回传给 useAgentStream 摆进对话（dev-board#465）——
        // 这条链路中间隔着 ChatInterface 的 emit('client-action')，emit 恒返回 undefined，
        // 所以不能只靠返回值往回传；返回值仍保留，供直接接线的调用方（含测试）使用。
        else if (action.action === 'doc_stream_end') {
            if (action.gap && !this._docStreamIsOther(action)) this._docStreamFailReason = this._docStreamText('docStreamReasonBlocked', '内容没能写进文档')
            const done = this._docStreamIsOther(action) ? this._refuseOtherDocStream(action.payload)
                : this.handleDocStreamEnd(action.payload)
            if (typeof action.report === 'function') {
                done.then(action.report).catch(e => action.report((e && e.message) || String(e)))
            }
            return done
        }
    },

    /**
     * 并排开着的另一个案件的对话：同一套处理，换成那个案件的视角（matterScope.js），只碰得到它自己的文件。
     * 先知道这个案件能不能改，再动手。版本操作要动整个案件的文件，只在打开着的案件里做。
     */
    handleFirmPaneAction(pane, action) {
        if (!pane.matter) return this.handleClientAction(action)
        if (!action) return
        if (action.action === 'refresh_files') {
            uni.$emit('awd:files-changed', { projectId: Number(pane.matter.id) })
            return
        }
        if (action.action === 'project_version_action') {
            const reason = this.$t('workbench.firm.otherMatterRefused', { name: pane.matter.name })
            if (action.requestId) sendEditorResult(action.conversationId, action.requestId, false, { ...this._notExecuted(reason), retryable: false }, reason).catch(() => {})
            return
        }
        const scope = this.matterScope(pane.matter)
        const reading = this.ensureMatterAccess(pane.matter.id)
        return reading ? reading.then(() => scope.handleClientAction(action)) : scope.handleClientAction(action)
    },
    /** 明确没有执行的回执：后端据此告诉模型「没有写入，可以重做」，而不是「结果未知」。 */
    _notExecuted(msg) {
        return { error: msg, code: 'EDITOR_NOT_EXECUTED', retryable: true }
    },
    /** 这段正文不属于此刻正在写的那份文档（切走期间两段对话都在写）：写进去就进了别人的文件。 */
    _docStreamIsOther(action) {
        return action.conversationId != null && this._docStreamConversationId != null &&
            action.conversationId !== this._docStreamConversationId
    },
    async _refuseOtherDocStream(payload) {
        const reason = this._docStreamText('docStreamReasonWrongTarget', '编辑器当前打开的不是本次写入的目标文档')
        if (payload?.receiptId && payload.conversationId) {
            sendEditorResult(payload.conversationId, payload.receiptId, false, null, reason).catch(() => {})
        }
        return reason
    },

    // --- 流式写入（#79：LibreOffice 消费端，替代原 useWpsBridge.handleWpsStreamData）---
    // 与原 WPS 实现同构：本地缓冲 + 定时批量 flush，减少 worker 往返。
    handleDocStreamData(content) {
        if (!content) return
        this._docStreamActive = true
        if (this._projectVersionBusy) this._projectVersionStreamInterrupted = true
        this._docStreamBuffer = (this._docStreamBuffer || '') + content
        if (!this._docStreamTimer) {
            this._docStreamTimer = setTimeout(() => {
                this._docStreamTimer = null
                this.flushDocStreamBuffer()
            }, 150)
        }
    },
    /**
     * 此刻能不能往文档里落字：返回 null = 能，否则返回一句人话的原因。
     *
     * 两种不能落的情形都<b>不是</b>「丢掉这段内容」的理由（dev-board#465）：编辑器还在 boot、
     * 或用户把标签切走了，缓冲都该原样留着等下一次重试。CRITICAL（dev-board#74）：目标核对
     * 一步不许省——executor 指针会被 syncLibreExecutor 重指到当前活动文件，对不上就把 AI
     * 写的内容插进了一份无关文档。
     */
    docStreamBlockReason() {
        if (this._projectVersionBusy || this._projectVersionStreamInterrupted) return this.$t('version.aiActionBusy')
        if (!this.libreOfficeActive || !this.libreOfficeExecutor) return this._docStreamText('docStreamReasonEditorNotReady', '文档编辑器尚未就绪')
        // 装载失败的编辑器端着空白占位文档、保存闸永久落下：写进去等于静默丢失（dev-board#1018）
        if (typeof this.libreLoadFailureOf === 'function' && this.libreLoadFailureOf(this.libreOfficeExecutor)) {
            return this._docStreamText('docStreamReasonLoadFailed', '文档未能打开，内容没有写进去 / the document failed to open; nothing was written')
        }
        const blockedTab = this.aiBlockedEditorTab()
        if (blockedTab) return this.$t(aiRefusalKey(blockedTab))
        const currentFileId = this.resolveLibreExecutorFileId(this.libreOfficeExecutor)
        if (this.editorHoldsAssistantFile() || !shouldFlushDocStream(this._docStreamTargetFileId, currentFileId)) {
            if (this._docStreamTargetFileId == null) return this.$t('assistants.file.notInMatter')
            return this._docStreamText('docStreamReasonWrongTarget', '编辑器当前打开的不是本次写入的目标文档')
        }
        return null
    },
    async flushDocStreamBuffer() {
        if (!this._docStreamBuffer || this._docStreamBusy) return
        const blocked = this.docStreamBlockReason()
        if (blocked) {
            // 缓冲原样保留 + 重排一次重试。此前这里是静默 return 且<b>不</b>重排定时器，
            // 缓冲就烂在内存里：用户拿到一份空白文档，对话停在「正在向文档流式写入内容…」，
            // 前后端谁都不知道出了事（dev-board#465）。
            this._docStreamBlockedReason = blocked
            this._docStreamRetries = (this._docStreamRetries || 0) + 1
            if (this._docStreamRetries <= DOC_STREAM_MAX_RETRIES) {
                if (!this._docStreamTimer) {
                    this._docStreamTimer = setTimeout(() => {
                        this._docStreamTimer = null
                        this.flushDocStreamBuffer()
                    }, DOC_STREAM_RETRY_MS)
                }
            } else {
                console.error('[ProjectOverview] doc stream still blocked after retries:',
                    { reason: blocked, targetFileId: this._docStreamTargetFileId })
            }
            return
        }
        this._docStreamBlockedReason = null
        this._docStreamRetries = 0
        this._docStreamBusy = true
        const text = this._docStreamBuffer
        const seq = this._docStreamSeq       // 等落字期间可能已经换成另一段流：结果不再记到它头上
        this._docStreamBuffer = ''
        try {
            // stream_insert：worker 端按行剥离 markdown 标记并按标准格式落字
            //（楷体_GB2312/Arial、段后 18 磅、首行缩进 2 字符、表格 Grid 1.5 磅等）
            // __agent：流式落字是 AI 写的，修订要署产品名（AI_AUTHOR）——与 handleEditorCommand
            // 同一标记；漏了它，这一路的修订全记在用户名下（dev-board#367）。
            const result = await this.libreOfficeExecutor.executeCommand('stream_insert', { text, __agent: true })
            // worker 的失败一律 resolve（libreofficeExecutorClient 的 entry.resolve(d.result)），
            // 不看返回值 = 永远不知道落字失败（dev-board#465）。口径与 handleEditorCommand 的
            // successFlag 一致：只有显式 success === false 才算失败。
            if (this._docStreamSeq !== seq) return
            if (result && result.success === false) {
                this._docStreamFailReason = this._docStreamWorkerText(result, 'docStreamReasonInsertFailed', 'stream_insert 失败')
                console.error('[ProjectOverview] doc stream insert failed:', this._docStreamFailReason)
            } else {
                this._docStreamWroteAny = true
            }
        } catch (e) {
            if (this._docStreamSeq === seq) this._docStreamFailReason = (e && e.message) || String(e)
            console.error('[ProjectOverview] doc stream insert error:', e)
        } finally {
            const current = this._docStreamSeq === seq
            if (current) this._docStreamBusy = false
            if (current && this._docStreamBuffer && !this._docStreamTimer) {
                this._docStreamTimer = setTimeout(() => {
                    this._docStreamTimer = null
                    this.flushDocStreamBuffer()
                }, 150)
            }
        }
    },

    // 流式结束：等在飞的 flush 落地、补冲残余缓冲，再让 worker stream_flush 收尾
    //（写掉未换行的尾行、未闭合的尾表，并复位 markdown 状态机）。
    // 返回值：null = 内容确实写进文档了；否则是一句失败原因，由 useAgentStream 摆到对话里
    //（dev-board#465：写入失败必须有人看得见，不能停在「正在向文档流式写入内容…」）。
    // 每次等待醒来都先看流编号：已经换成另一段流（另一段对话在写它自己的文件）就停手，
    // 只回报自己没写完，不收尾、不复位——那些状态和那份文件都是人家的了。
    async handleDocStreamEnd(payload) {
        const seq = this._docStreamSeq
        const replaced = () => this._docStreamSeq !== seq
        if (this._docStreamTimer) { clearTimeout(this._docStreamTimer); this._docStreamTimer = null }
        if (this._projectVersionBusy || this._projectVersionStreamInterrupted) {
            this._projectVersionStreamInterrupted = true
            this._docStreamActive = false
            return this.$t('version.aiActionBusy')
        }
        for (let i = 0; i < 100 && !replaced() && this._docStreamBusy; i++) {
            await new Promise(resolve => setTimeout(resolve, 50))
        }
        if (replaced()) return this._refuseOtherDocStream(payload)
        // 还有缓冲没落地就再等一等目标编辑器（首次 boot 慢、或用户刚切走标签），最多 10 秒。
        // 等不到也不装作没事：下面 docStreamFailureReason 会把原因讲出来。
        for (let i = 0; i < 40 && !replaced() && this._docStreamBuffer && this.docStreamBlockReason(); i++) {
            await new Promise(resolve => setTimeout(resolve, 250))
        }
        if (replaced()) return this._refuseOtherDocStream(payload)
        this._docStreamRetries = 0
        await this.flushDocStreamBuffer()
        for (let i = 0; i < 100 && !replaced() && this._docStreamBusy; i++) {
            await new Promise(resolve => setTimeout(resolve, 50))
        }
        if (replaced()) return this._refuseOtherDocStream(payload)
        let flushReceipt = null
        let flushError = null
        const reasonBeforeFlush = this.docStreamFailureReason(payload)
        if (!this.docStreamBlockReason()) {
            try {
                // 收尾会把未换行的尾行/尾表真正写进文档，同样是 AI 的笔迹
                const result = await this.libreOfficeExecutor.executeCommand('stream_flush', { __agent: true })
                if (!result || result.success === false) {
                    flushError = this._docStreamWorkerText(result, 'docStreamReasonFlushFailed', 'stream_flush 失败')
                } else if (result.editSession != null || result.editGen != null) {
                    flushReceipt = { editSession: result.editSession, editGen: result.editGen }
                }
            } catch (e) {
                flushError = (e && e.message) || String(e)
                console.error('[ProjectOverview] doc stream flush error:', e)
            }
        }
        // 整篇起草走的正是这一路：落完最后一笔要告诉编辑器刷新审阅面板（dev-board#460）
        this.notifyDocMutated()
        if (flushError && !replaced()) this._docStreamFailReason = flushError
        // 收尾那一步期间被换掉：这份文件的收尾已经做完，按换掉之前记下的情况回报
        const reason = replaced() ? reasonBeforeFlush || flushError : this.docStreamFailureReason(payload)
        // dev-board#2262: the flush receipt — the document's session and edit generation after the stream's last
        // write. The backend says "saved" only once a complete save of that session covers this generation.
        if (payload && payload.receiptId && payload.conversationId) {
            Promise.resolve().then(() => sendEditorResult(payload.conversationId, payload.receiptId,
                reason == null && flushReceipt != null, reason == null ? flushReceipt : null, reason)).catch(() => {})
        }
        if (replaced()) return reason
        if (this._docStreamTimer) { clearTimeout(this._docStreamTimer); this._docStreamTimer = null }
        // 复位，下一轮流式重新计（缓冲本身留着：open_sync 第 5 步才是它的硬复位点）
        this._docStreamFailReason = null
        this._docStreamBlockedReason = null
        this._docStreamWroteAny = false
        this._docStreamRetries = 0
        this._docStreamActive = false
        return reason
    },

    // AI 写完一笔之后告诉编辑器（dev-board#460）。面板的计数原本只挂在引擎广播的
    // modified 边沿上，那条信号服务的是自动保存、刻意做成有损（editor-main.js 里
    // 500ms 前沿节流、无尾随），一批写入的最后一次常常被丢弃，于是"写完不刷、
    // 切一次标签才对"。这里用的是宿主自己的无损接缝：命令返回 = 这一笔确定写完了。
    // 300ms 防抖：一轮改稿几十条命令，每条各打一轮 list_revisions + list_comments
    // 会把单事件循环的 office 线程读死；只在停笔后补一发（尾随语义，最后一次必到）。
    notifyDocMutated() {
        clearTimeout(this._docMutatedTimer)
        this._docMutatedTimer = setTimeout(() => {
            this._docMutatedTimer = null
            // fileId：保活池里同时挂着好几个编辑器实例，只有写的那份该重读
            const fileId = typeof this.resolveLibreExecutorFileId === 'function'
                ? this.resolveLibreExecutorFileId(this.libreOfficeExecutor) : null
            try { uni.$emit(DOC_MUTATED_EVENT, { fileId }) } catch (e) { /* ignore */ }
        }, DOC_MUTATED_DEBOUNCE_MS)
    },

    // source 'user': an edit the user started from the chat side (insert / replace into the document), not the AI.
    // fileId: pass the document resolved before the command ran, so a tab switch meanwhile does not move the notice.
    notifyDocEditFailed(action, result, source = 'ai', fileId = this.resolveLibreExecutorFileId?.(this.libreOfficeExecutor) ?? null) {
        try {
            if (!isDocEditAction(action)) return
            // No editor to own the notice: say it here rather than nothing.
            if (fileId == null) {
                uni.showToast({ title: this.$t(source === 'user' ? 'editor.notApplied.title' : 'editor.notApplied.titleAi'), icon: 'none' })
                return
            }
            // 防抖里还压着前一笔成功的通知：先发掉，别让它晚到、把这条提示收走
            if (this._docMutatedTimer) {
                clearTimeout(this._docMutatedTimer)
                this._docMutatedTimer = null
                uni.$emit(DOC_MUTATED_EVENT, { fileId })
            }
            uni.$emit(DOC_EDIT_FAILED_EVENT, { fileId, result, source })
        } catch (e) { /* 只是提示，不能影响给模型的回执 */ }
    },

    /**
     * 这一轮流式写入到底成没成（dev-board#465）。三种失败各有各的话术，都要能落到对话里：
     * worker 报错 / 缓冲没能落地 / 后端压根没送出正文（模型把正文包进了协议标签，
     * 或干脆没写——AgentStreamHandler 的 HIDDEN_CONTENT_TAGS 会整段吞掉）。
     */
    // 失败原因要进对话气泡，得走 locale（EN 版不能露中文）；测试壳没有 $t 时退回中文
    _docStreamText(key, fallback, params) {
        const fullKey = 'agentStream.' + key
        const t = typeof this.$t === 'function' ? this.$t(fullKey, params) : null
        return t && t !== fullKey ? t : fallback
    },

    // The worker's own text for the stream failure reason only in the UI's language (same rule as workerText in
    // utils/editNotApplied.js; kept local because several tests load this file without its imports).
    _docStreamWorkerText(result, key, zhFallback) {
        if (result?.code === 'TRACKING_UNAVAILABLE') return this._docStreamText('docStreamReasonNoTracking', '这份文档不能留修订痕迹，所以没有写入')
        const raw = String(result?.error || result?.message || '')
        const locale = String(this.$i18n?.locale || '')
        const cjk = /[\u3400-\u9fff]/.test(raw)
        return raw && (/^zh/i.test(locale) ? cjk : /^en/i.test(locale) && !cjk) ? raw : this._docStreamText(key, zhFallback)
    },
    docStreamFailureReason(payload) {
        if (this._docStreamFailReason) return this._docStreamFailReason
        if (this._docStreamBuffer) return this._docStreamBlockedReason || this._docStreamText('docStreamReasonBlocked', '内容没能写进文档')
        if (payload && payload.wrote === false) return this._docStreamText('docStreamReasonNoBody', '模型没有向文档输出任何正文')
        if (!this._docStreamWroteAny) return this._docStreamText('docStreamReasonNothingReceived', '文档没有收到任何内容')
        return null
    },

    /**
     * 处理 AI Agent 的同步打开文件请求 (用于流式写入)
     * 打开文件，等待内置 LibreOffice 编辑器就绪后返回结果给后端（#79）
     *
     * 只是一层重入闸：真正的活儿在 _handleEditorOpenFileSyncImpl 里，这里把每次调用
     * 接进 _docOpenSyncQueue 串行化（同款做法见 DrawioEditor.persist 的 _persistQueue）。
     * handleClientAction 是同步分发、不认在飞标记——后端重试丢失 ack 的请求，或新一轮
     * 生成在上一轮最长 90s 的 editor-ready 等待还没完时到达，都会让两次调用并发执行；
     * 不串行的话，后到的那次第 5 步"重置流式缓冲"会在先到的那次仍在写的时候把它的
     * 缓冲区冲掉/丢弃，静默丢字且后端毫无感知。串行化后两次调用绝不交叉，各自完整
     * 跑完（含各自的 sendEditorResult ack）才轮到下一个。
     */
    async handleEditorOpenFileSync(action) {
        if (!this.acceptAgentEditorRun(action)) return this.rejectAgentEditorTarget(action)
        const entry = action.editorRunId ? this.registerAgentOpenTarget({ ...action, fileId: action.params?.fileId }) : null
        if (!this._docOpenSyncQueue) this._docOpenSyncQueue = createSerialQueue()
        return this._docOpenSyncQueue(() => this._handleEditorOpenFileSyncImpl(action, entry))
    },
    async _handleEditorOpenFileSyncImpl(action, entry = null) {
        console.log('[ProjectOverview] Open File Sync:', action)
        const { params, requestId, conversationId } = action

        try {
            if (!params || !params.fileId) {
                console.error('[ProjectOverview] No fileId in doc_open_file_sync')
                await sendEditorResult(conversationId, requestId, false, null, this._docStreamText('missingFileIdError', '缺少文件ID'))
                return
            }

            if (action.claim && !await action.claim()) return

            // 1. 刷新文件列表以获取最新文件
            if (this.$refs.fileTree && this.$refs.fileTree.loadFiles) {
                await this.$refs.fileTree.loadFiles()
            }

            // 2. 获取文件详情
            const file = await getFileDetail(this.projectId, params.fileId)
            if (!file) {
                console.error('[ProjectOverview] File not found:', params.fileId)
                await sendEditorResult(conversationId, requestId, false, null, this._docStreamText('fileNotFoundError', '文件不存在'))
                return
            }

            if (entry && (entry.status !== 'opening' || Date.now() >= entry.openDeadline || this._latestAgentOpen !== entry ||
                !this.agentEditorRunCurrent(action) || this.agentOpenSelection() !== entry.selection)) {
                entry.status = 'failed'
                await this.rejectAgentEditorTarget(action)
                return
            }
            console.log('[ProjectOverview] Opening file for streaming:', file.name)

            // 3. 打开文件（挂载/激活内置 LibreOffice 编辑器）
            await this.openFile(file)
            if (entry) {
                entry.selection = this.agentOpenSelection()
                entry.status = 'opened'
            }

            // 4. 等待编辑器就绪（onLibreReady 置位，最多等待 90 秒——LOWA 首次 boot 较慢）
            let editorReady = false
            if (entry) {
                if (!await this.waitAgentOpenTarget(action)) return
                editorReady = true
            }
            for (let i = 0; !editorReady && i < 180; i++) {
                await new Promise(resolve => setTimeout(resolve, 500))
                if (this.libreOfficeActive && this.libreOfficeExecutor) {
                    editorReady = true
                    console.log('[ProjectOverview] LibreOffice editor ready after', (i + 1) * 500, 'ms')
                    break
                }
            }

            if (!editorReady) {
                console.error('[ProjectOverview] LibreOffice editor not ready after timeout')
                await sendEditorResult(conversationId, requestId, false, null, this._docStreamText('editorNotReadyError', '编辑器未就绪'))
                return
            }
            // 就绪了但文档没打开（空白占位 + 保存闸落下）：不许接着往里流式落字（dev-board#1018）
            if (await this.replyIfEditorLoadFailed(conversationId, requestId)) return
            if (entry && (!this.agentEditorRunCurrent(action) || this._latestAgentOpen !== entry ||
                entry.status !== 'opened' || this.agentOpenSelection() !== entry.selection ||
                String(this.resolveLibreExecutorFileId?.(this.libreOfficeExecutor)) !== String(file.id))) {
                entry.status = 'failed'
                await this.rejectAgentEditorTarget(action)
                return
            }
            const streamExecutor = this.libreOfficeExecutor

            // 5. 重置流式缓冲，准备接收新的流式数据
            this._docStreamSeq = (this._docStreamSeq || 0) + 1
            this._docStreamBuffer = ''
            if (this._docStreamTimer) { clearTimeout(this._docStreamTimer); this._docStreamTimer = null }
            this._docStreamBusy = false
            // 上一轮的失败/重试计数一并清掉，否则会污染这一轮的成败判定（dev-board#465）
            this._docStreamFailReason = null
            this._docStreamBlockedReason = null
            this._docStreamWroteAny = false
            this._docStreamRetries = 0
            // 这条流式会话正式绑定到这份文件——flushDocStreamBuffer 落字前必须核对
            // executor 此刻服务的还是不是它，见文件头 shouldFlushDocStream。
            this._docStreamTargetFileId = file.id
            this._docStreamConversationId = conversationId
            this._projectVersionStreamInterrupted = false
            // worker 端 markdown 状态机也要硬清（上一条流若异常中断会留下半张表/半行）
            try { await streamExecutor.executeCommand('stream_flush', { discard: true }) } catch (e) {}
            // 项目模板画像（后端只在非 house-default 时附带）：流式落字前先换画像，stream_insert
            // 才按项目模板排版；失败只记日志（退回 house-default 落字，不让整条流断掉）
            if (params.styleProfile) {
                try { await streamExecutor.executeCommand('set_style_profile', { profile: params.styleProfile }) }
                catch (e) { console.error('[ProjectOverview] set_style_profile before streaming failed:', e) }
            }
            if (entry && (!this.agentEditorRunCurrent(action) || this._latestAgentOpen !== entry ||
                this.agentOpenSelection() !== entry.selection || this.libreOfficeExecutor !== streamExecutor)) {
                entry.status = 'failed'
                await this.rejectAgentEditorTarget(action)
                return
            }
            console.log('[ProjectOverview] Stream state reset, ready for streaming')

            // 6. 返回成功给后端
            console.log('[ProjectOverview] Open File Sync success')
            await sendEditorResult(conversationId, requestId, true, {
                fileId: file.id,
                fileName: file.name,
                status: 'ready'
            }, null)

            uni.showToast({ title: this.$t('workbenchOps.openedNamed', { name: file.name }), icon: 'none' })

        } catch (e) {
            console.error('[ProjectOverview] handleEditorOpenFileSync error:', e)
            await sendEditorResult(conversationId, requestId, false, null, e.message)
        } finally {
            if (entry?.status === 'opening') entry.status = 'failed'
        }
    },

    /**
     * doc_open_file 附带的项目画像：等该 fileId 的编辑器 ready（最多 90s，口径同 open_sync）
     * 再发 set_style_profile。按 fileId 反查 executor，不信 libreOfficeExecutor 指针——
     * 用户这期间切走别的标签，指针就指向别的文档了。
     */
    async applyStyleProfileWhenReady(fileId, profile) {
        this.wakeRestingLibre?.(fileId)
        for (let i = 0; i < 180; i++) {
            const map = this.getLibreExecutorMap()
            const exec = map['left:' + fileId] || map['right:' + fileId] || null
            if (exec) {
                try {
                    await exec.executeCommand('set_style_profile', { profile })
                    console.log('[ProjectOverview] style profile applied to opened file', fileId)
                } catch (e) {
                    console.error('[ProjectOverview] set_style_profile after open failed:', e)
                }
                return
            }
            await new Promise(resolve => setTimeout(resolve, 500))
        }
        console.warn('[ProjectOverview] editor for file', fileId, 'not ready within 90s; style profile not applied')
    },
    /**
     * 处理 AI Agent 的打开文件请求
     */
    agentOpenSelection() {
        // 别的案件的文件不算这个案件的选择：律师去看它、它自己的 AI 开了新文件，都不打断这边
        const other = tab => tab?.matterName != null
        const left = other(this.activeFileLeft) ? null : this.activeFileIdLeft
        const right = other(this.activeFileRight) ? null : this.activeFileIdRight
        const pane = other(this.focusedPane === 'right' ? this.activeFileRight : this.activeFileLeft)
            ? (this.focusedPane === 'right' ? 'left' : 'right') : this.focusedPane
        return JSON.stringify([this.projectId, pane, left, right])
    },
    acceptAgentEditorRun(action) {
        // 这一轮动过这里的文件：换案件前要先问（matterHandover.js）
        if (action.conversationId) (this._agentTouched || (this._agentTouched = new Set())).add(action.conversationId)
        if (!action.editorRunId || !action.conversationId) return true
        const runs = this._agentEditorRuns || (this._agentEditorRuns = new Map())
        let state = runs.get(action.conversationId)
        if (!state) {
            state = { current: action.editorRunId, retired: new Set() }
            runs.set(action.conversationId, state)
        }
        if (state.retired.has(action.editorRunId)) return false
        if (state.current !== action.editorRunId) {
            state.retired.add(state.current)
            state.current = action.editorRunId
            const previous = this._agentOpenTargets?.get(action.conversationId)
            if (previous) previous.status = 'failed'
            this._agentOpenTargets?.delete(action.conversationId)
            // 新的一轮从它自己发送时开着的那份算起（agentTurnFile）
            this._agentLastFiles?.delete(action.conversationId)
        }
        return true
    },
    /**
     * 用户点发送时开着哪份文件（agent_turn_sent），回执到了再按这一轮的编号记（agent_turn_accepted）。
     * 排队的那条要等上一轮结束才有自己的编号，先留在 waiting 里。
     */
    noteAgentTurnFile({ action, conversationId, requestId, fileId, fresh, runId }) {
        const all = this._agentTurnFiles || (this._agentTurnFiles = new Map())
        if (!all.has(conversationId)) all.set(conversationId, { waiting: new Map(), byRun: new Map() })
        const { waiting, byRun } = all.get(conversationId)
        if (action === 'agent_turn_sent') {
            if (fresh) {
                waiting.clear()
                this._agentTouched?.delete(conversationId)
            }
            waiting.set(requestId, fileId == null ? null : String(fileId))
        } else if (waiting.has(requestId)) {
            if (!byRun.has(runId)) byRun.set(runId, waiting.get(requestId))
            waiting.delete(requestId)
        }
    },
    /** 这一轮发送时开着的那份；没开文件、页面刷新过、或分不清是哪一条发送的，都没有值。 */
    agentTurnFile(action) {
        const turns = this._agentTurnFiles?.get(action.conversationId)
        if (turns?.byRun.has(action.editorRunId)) return turns.byRun.get(action.editorRunId)
        const files = new Set(turns?.waiting.values())
        return files.size === 1 ? [...files][0] : null
    },
    agentEditorRunCurrent(action) {
        return !action.editorRunId || !action.conversationId ||
            this._agentEditorRuns?.get(action.conversationId)?.current === action.editorRunId
    },
    /**
     * 编辑器里此刻装着的是助理写在自己工作区里的文件（标签带 workspaceProjectId，dev-board#2588）：它不是当前案件的文档，
     * 案件对话的命令不能落上去，读也不行。后端这时不带 targetFileId，只能在派发这一刻按执行器反查。Word / Excel / PPT 同一条路。
     */
    editorHoldsAssistantFile() {
        const fileId = this.resolveLibreExecutorFileId?.(this.libreOfficeExecutor)
        return fileId != null && [...(this.leftFiles || []), ...(this.rightFiles || [])]
            .some(tab => tab.workspaceProjectId && String(tab.id) === String(fileId))
    },
    /** 编辑器里装着「不给 AI 看」的文件（dev-board#2801）：后端知道目标时已经拦过，不知道目标或律师中途切了标签时只有这里拦得住。 */
    editorHoldsAiBlockedFile() {
        return !!this.aiBlockedEditorTab()
    },
    /** 编辑器里装着的那份「不给 AI 看」的标签（拒绝时按它挑说法）；没有为 null。 */
    aiBlockedEditorTab() {
        const fileId = this.resolveLibreExecutorFileId?.(this.libreOfficeExecutor)
        return (fileId != null && [...(this.leftFiles || []), ...(this.rightFiles || [])]
            .find(tab => tab.aiBlocked === true && String(tab.id) === String(fileId))) || null
    },
    /** 眼前这份原件脱敏后的那份，写法同后端 context_notice 的 detail（编号/名字）；没有就不带。 */
    openRedactedCopy() {
        if (!aiBlockedFeatureOn()) return {}
        const files = this.$refs?.fileTree?.allFiles || []
        const byId = id => id != null && files.find(file => String(file.id) === String(id))
        const copy = byId((byId(this.resolveLibreExecutorFileId?.(this.libreOfficeExecutor)) || {}).aiRedactedFileId)
        return copy && !copy.aiBlocked ? { detail: `${copy.id}/${copy.name}` } : {}
    },
    /**
     * 眼前开着的是助理的文件、这条命令又没有指明别的文档：文件明明开着，不能回「请先打开一个文档」。
     * 给模型的回执和对话里给律师的一行是同一句。指明了案件文档的（切走了标签等）照旧。
     */
    async rejectAgentEditorTarget(action, reason = '') {
        const aimed = action.targetFileId != null || action.params?.fileId != null ||
            (action.editorRunId && this._agentOpenTargets?.has(action.conversationId))
        const assistantFile = !aimed && this.agentEditorRunCurrent(action) && (this.assistantFileOpen || this.editorHoldsAssistantFile())
        if (assistantFile) (this.chatPaneFor?.(action.conversationId) || this.$refs?.chatInterface)?.addContextNotice?.({ kind: 'assistant_file' }, action.conversationId)
        const kept = !assistantFile && this.agentEditorRunCurrent(action) && this.aiBlockedEditorTab()
        // 还原出来的文件（开关关着时）用自己的那条提示，请律师用脱敏后的那一份
        const restored = kept && !aiBlockedFeatureOn() && kept.aiBlockRestored === true
        if (kept) (this.chatPaneFor?.(action.conversationId) || this.$refs?.chatInterface)?.addContextNotice?.(restored ? { kind: 'ai_blocked_restored' } : { kind: 'ai_blocked', ...this.openRedactedCopy() }, action.conversationId)
        const msg = assistantFile ? this.$t('assistants.file.notInMatter')
            : kept ? this.$t(aiRefusalKey(kept))
            : this._docStreamText('editorNotReadyOpenDocError', '编辑器未就绪，请先打开一个文档')
        // 助理文件、不给 AI 看的文件重做也写不进，不说「可以重做」
        const retry = msg === this._docStreamText('editorNotReadyOpenDocError', '编辑器未就绪，请先打开一个文档')
        const said = (retry && reason) || msg
        await sendEditorResult(action.conversationId, action.requestId, false, retry ? this._notExecuted(said) : null, said)
    },
    registerAgentOpenTarget(action) {
        const targets = this._agentOpenTargets || (this._agentOpenTargets = new Map())
        const entry = { fileId: action.fileId, selection: this.agentOpenSelection(), status: 'opening',
            openDeadline: Date.now() + EDITOR_BOOT_WAIT_CAP_MS }
        // Publish before the first await: the following SSE command must see this barrier.
        if (action.conversationId && action.editorRunId) targets.set(action.conversationId, entry)
        this._latestAgentOpen = entry
        return entry
    },
    async handleEditorOpenFile(action) {
        if (!this.acceptAgentEditorRun(action)) return
        const entry = this.registerAgentOpenTarget(action)
        entry.promise = this.performAgentOpenFile(action, entry)
        return entry.promise
    },
    async performAgentOpenFile(action, entry) {
        console.log('[ProjectOverview] WPS Open File:', action)
        try {
            const fileId = action.fileId
            if (!fileId) {
                console.warn('[ProjectOverview] No fileId in doc_open_file action')
                return
            }

            // 获取文件详情
            const file = await getFileDetail(this.projectId, fileId)
            if (!file) {
                console.error('[ProjectOverview] File not found:', fileId)
                uni.showToast({ title: this.$t('workbenchOps.fileNotFound'), icon: 'none' })
                return
            }

            if (entry.status !== 'opening' || Date.now() >= entry.openDeadline || this._latestAgentOpen !== entry ||
                this.agentOpenSelection() !== entry.selection) return
            // Opening is asynchronous at the component layer; commands also verify executor ownership.
            this.openFile(file, { locator: action.locator || null, quiet: true })
            entry.selection = this.agentOpenSelection()
            entry.status = 'opened'
            entry.isPdf = /\.pdf$/i.test(file.name || '') || file.fileType === 'pdf'

            // 提示用户
            uni.showToast({ title: this.$t('workbenchOps.openedNamed', { name: file.name }), icon: 'none' })

            // 项目模板画像（后端只在非 house-default 时附带）：等这份文件的编辑器就绪后追发
            // set_style_profile——worker 按文档实例起，画像必须打在它自己的 worker 上。
            if (action.styleProfile) this.applyStyleProfileWhenReady(file.id, action.styleProfile)

        } catch (e) {
            console.error('[ProjectOverview] handleEditorOpenFile error:', e)
            uni.showToast({ title: this.$t('workbenchOps.openFileFailed'), icon: 'none' })
        } finally {
            if (entry.status === 'opening') entry.status = 'failed'
        }
    },
    async waitAgentOpenTarget(action) {
        const entry = action.editorRunId ? this._agentOpenTargets?.get(action.conversationId) : null
        if (!entry) return true // Commands without a preceding open retain their existing behavior.
        const deadline = Date.now() + this.editorBootWaitCapMs(action.action)
        while (true) {
            const current = this.agentEditorRunCurrent(action) && this._agentOpenTargets.get(action.conversationId) === entry &&
                this._latestAgentOpen === entry && this.agentOpenSelection() === entry.selection
            if (!current || entry.status === 'failed' || entry.isPdf) break
            if (entry.status === 'opened') this.wakeRestingLibre?.(entry.fileId)
            const actual = this.resolveLibreExecutorFileId?.(this.libreOfficeExecutor)
            if (entry.status === 'opened' && this.libreOfficeActive && actual != null &&
                String(actual) === String(entry.fileId)) return true
            if (Date.now() >= deadline) {
                if (entry.status === 'opened') {
                    const msg = this._docStreamText('editorStillBootingError', '编辑器仍在启动，请稍后重试同一步')
                    await sendEditorResult(action.conversationId, action.requestId, false,
                        { error: msg, code: 'EDITOR_BOOTING', retryable: true }, msg)
                    return false
                }
                break
            }
            await new Promise(resolve => setTimeout(resolve, 100))
        }
        // A timed-out detail request must not later steal focus or enable a stale command.
        entry.status = 'failed'
        const msg = this._docStreamText('editorNotReadyOpenDocError', '编辑器未就绪，请先打开一个文档')
        await sendEditorResult(action.conversationId, action.requestId, false, this._notExecuted(msg), msg)
        return false
    },

    /**
     * 处理 AI Agent 的重新加载文件请求
     * 当后端修改了文件后，需要通知前端刷新编辑器以显示最新内容
     *
     * 工作原理：
     * 1. 后端修改文件后会更新 wpsFileId（通用文件 ID，添加版本时间戳）
     * 2. 前端获取最新文件信息，更新 leftFiles/rightFiles 中的 wpsFileId
     * 3. LibreOfficeEditor 以文件为 key/prop，检测到变化后重新加载
     *
     * opts.forceActive —— 两条调用路径语义不同，不能一视同仁：
     * - **版本退回**（true）：律师刚亲手点了「退回到这一版」，他要的就是回到过去。
     *   正在显示的那个实例必须就地换文档，在途的未保存输入被丢弃是语义本身；
     *   不换的话下一次 autosave 会把「旧内容 + 新编辑」写回，把退回冲掉（真机复现过）。
     * - **普通 AI 后端改文件**（默认 false）：律师此刻可能正在这份文档里打字，
     *   静默强刷等于替他丢弃未保存内容还弹一句「文件已更新」。只逐非活动的保活
     *   实例（下次激活自然重挂载拉新字节），当前画面不动。
     *
     * opts.silentSuccessToast —— 只吞「文件已更新」这一句成功提示，由调用方聚合成
     * 一句（见 fileOpenTabs.js 的 onVersionReloadFiles，一次版本操作可能改写好几份
     * 打开中的文件）。失败提示照旧逐份弹出，绝不静音。返回值 = 这一份是否重载成功，
     * 供聚合层统计；早先的调用方不看返回值，语义不变。
     */
    async handleEditorReloadFile(action, opts = {}) {
        const forceActive = !!opts.forceActive
        const silentSuccessToast = !!opts.silentSuccessToast
        console.log('[ProjectOverview] WPS Reload File:', action)
        try {
            const fileId = action.fileId
            if (!fileId) {
                console.warn('[ProjectOverview] No fileId in doc_reload_file action')
                return false
            }

            // 获取文件详情（确保获取最新信息，包括新的 wpsFileId）
            const file = await getFileDetail(this.projectId, fileId)
            if (!file) {
                console.error('[ProjectOverview] File not found:', fileId)
                uni.showToast({ title: this.$t('workbenchOps.fileNotFound'), icon: 'none' })
                return false
            }

            console.log('[ProjectOverview] Got updated file info:', {
                id: file.id,
                name: file.name,
                wpsFileId: file.wpsFileId
            })

            const forcePdfReload = this.isPdfPreviewFile?.(file) && [...this.leftFiles, ...this.rightFiles]
                .some(open => open.id === file.id && open.wpsFileId === file.wpsFileId)

            // 同时更新 leftFiles 和 rightFiles 中的文件信息
            // 这样可以确保所有打开的相同文件都能获得新的 wpsFileId
            let updated = false

            // 更新左侧窗格
            const existingLeft = this.leftFiles.find(f => f.id === file.id)
            if (existingLeft) {
                const oldWpsFileId = existingLeft.wpsFileId
                Object.assign(existingLeft, file)
                console.log('[ProjectOverview] Updated leftFiles:', {
                    oldWpsFileId,
                    newWpsFileId: file.wpsFileId
                })
                updated = true
            }

            // 更新右侧窗格
            const existingRight = this.rightFiles.find(f => f.id === file.id)
            if (existingRight) {
                const oldWpsFileId = existingRight.wpsFileId
                Object.assign(existingRight, file)
                console.log('[ProjectOverview] Updated rightFiles:', {
                    oldWpsFileId,
                    newWpsFileId: file.wpsFileId
                })
                updated = true
            }

            // 保活池实例不再"切回即重挂载"：后台常驻实例里还是旧内容。把该
            // 文件的非活动实例卸载掉（常规池 + 过继备胎两个注册表都要动，
            // 见 librePool.js 的 unloadInactiveLibreInstances），下次激活时
            // 重挂载并拉取新字节。
            let reloadOk = true
            if (updated) {
                this.unloadInactiveLibreInstances(file.id)
                // 当前正显示的实例逐不掉（保活池"活动文件必进池"），而它既不
                // watch file 也不以 wpsFileId 为模板 key——上面 Object.assign 进
                // pane 列表对它毫无作用，画布上还是改前的内容。
                // - forceActive=true（版本退回）：无条件就地重载；
                // - forceActive=false（AI 后端改文件）：仅在活动实例无未保存改动时就地重载，
                //   若有未保存改动则保留用户内容并返回 false（不误报"文件已更新"）。
                reloadOk = await this.reloadActiveLibreInstances(file.id, { onlyClean: !forceActive })
            }

            // 如果文件不在任何窗格中打开，则打开它
            if (!updated) {
                console.log('[ProjectOverview] File not open, opening:', file.name)
                this.openFile(file)
            }

            if (updated && this.isPdfPreviewFile?.(file)) {
                // Join a changed-version watcher; unchanged metadata still needs an explicit reload.
                await this.$nextTick()
                reloadOk = await this.reloadPdfInstances(file.id, forcePdfReload) && reloadOk
            }

            if (reloadOk) {
                if (!silentSuccessToast) {
                    uni.showToast({ title: this.$t('workbenchOps.fileUpdatedNamed', { name: file.name }), icon: 'success' })
                }
            } else {
                // 画布上仍是旧内容（该实例已自己拦下保存），不能报"已更新"。
                uni.showToast({ title: this.$t('workbenchOps.reloadFailedNamed', { name: file.name }), icon: 'none', duration: 4000 })
            }

            // 刷新文件树以更新文件信息
            if (this.$refs.fileTree && this.$refs.fileTree.loadFiles) {
                this.$refs.fileTree.loadFiles()
            }

            return reloadOk
        } catch (e) {
            console.error('[ProjectOverview] handleEditorReloadFile error:', e)
            uni.showToast({ title: this.$t('workbenchOps.refreshFileFailed'), icon: 'none' })
            return false
        }
    },

    /**
     * AI text_* 工具后端直改纯文本文件后的前端刷新（text_reload_file）。
     * 与 handleEditorReloadFile 的分工：那条链服务 LOWA 保活池（逐 LRU、强刷活动
     * 实例），文本编辑器是 v-if 单实例——只有"正激活显示"的标签有组件，就地重载
     * 它（丢弃本地未保存态，AI 刚写进后端的才是权威版本）；未打开/未激活的什么都
     * 不做（下次挂载自然拉新内容），也不把文件硬拉出来打开。
     */
    async handleTextReloadFile(action) {
        try {
            const fileId = action.fileId
            if (!fileId) return
            await this.reloadPlainTextInstances(fileId)
            // 文件大小/修改时间变了，树上的元数据跟着刷
            if (this.$refs.fileTree && this.$refs.fileTree.loadFiles) {
                this.$refs.fileTree.loadFiles()
            }
        } catch (e) {
            console.warn('[ProjectOverview] handleTextReloadFile error:', e)
        }
    },

    /**
     * 处理 AI Agent 的编辑器命令请求（#79：LibreOffice 是唯一执行器；
     * 结果经 sendEditorResult 回传后端，路由 /editor-result，双轨迁移见 Phase 3）
     */
    // 轮询等活跃编辑器指针就绪（同 _handleEditorOpenFileSyncImpl 的 500ms 轮询）。
    // 上限取在启动的各实例装载预算里最长的那个，再按命令封顶（editorBootWaitCapMs，必须低于
    // 后端 editor_command 超时）；等待中已没有任何实例在启动（落了
    // 失败态、被关掉）就提前收手。返回 'ready' | 'timeout' | 'gone'。
    editorBootWaitCapMs(action) {
        const backend = Number(actionBudgetMs(action)) || 30000
        return Math.max(0, Math.min(EDITOR_BOOT_WAIT_CAP_MS, backend - EDITOR_BOOT_WAIT_MARGIN_MS))
    },
    async waitLibreExecutorReady(booting, action) {
        const budget = Math.min(this.editorBootWaitCapMs(action), Math.max(...booting.map((b) => Number(b.budgetMs) || 0), 0))
        const deadline = Date.now() + budget
        while (Date.now() < deadline) {
            await new Promise(resolve => setTimeout(resolve, 500))
            if (this.libreOfficeActive && this.libreOfficeExecutor) return 'ready'
            if (typeof this.libreBootingInstances === 'function' && !this.libreBootingInstances().length) {
                return (this.libreOfficeActive && this.libreOfficeExecutor) ? 'ready' : 'gone'
            }
        }
        return (this.libreOfficeActive && this.libreOfficeExecutor) ? 'ready' : 'timeout'
    },
    // 目标编辑器处于装载失败态时回结构化 EDITOR_LOAD_FAILED（dev-board#1018，与后端的契约：
    // error / code / retryable 字段与字面量不许改；后端按普通失败计，文案让模型停下）。
    // 返回 true = 已回复，调用方到此为止。
    async replyIfEditorLoadFailed(conversationId, requestId) {
        const failed = typeof this.libreLoadFailureOf === 'function' ? this.libreLoadFailureOf(this.libreOfficeExecutor) : null
        if (!failed) return false
        const msg = this._docStreamText('editorLoadFailedError', '文档未能打开（' + failed.code + '），这一步没有执行；请告知用户并停止对该文档的编辑', { code: failed.code })
        console.error('[ProjectOverview] editor command refused: document failed to load', failed)
        await sendEditorResult(conversationId, requestId, false,
            { error: msg, code: 'EDITOR_LOAD_FAILED', retryable: false }, msg)
        return true
    },
    // Dedicated, acknowledged checkpoint protocol. Ordinary backend reload events
    // keep their existing protection for the user's active unsaved document.
    async handleCheckpointRestore(action) {
        const { requestId, conversationId, params = {} } = action
        const { fileId, restoreId, phase } = params
        if (action.claim && !await action.claim()) return
        if (phase === 'prepare') {
            // 内存不够时收起的那份没有引擎可暂停：先恢复、等它就绪。
            const resting = checkpointEditorInstances(this._libreRefs, {}, fileId).filter(inst => inst.resting)
            if (resting.length) {
                const until = Date.now() + this.editorBootWaitCapMs(action.action)
                await this.wakeRestingLibre?.(fileId)
                while (resting.some(inst => !inst.ready && !inst.docLoadFailed) && Date.now() < until) await new Promise(resolve => setTimeout(resolve, 500))
            }
            // 暂停编辑器会丢掉它没存的内容：先存一次，撤销万一没成功，用户刚打的字还在文件里。存不成不拦撤销。
            for (const inst of checkpointEditorInstances(this._libreRefs, {}, fileId)) {
                if (inst.dirty || inst.saving || inst.calcCellEditing) {
                    try { await inst.flushSave({ timeoutMs: 30000, commitCell: true }) } catch (e) { console.warn('[ProjectOverview] save before undo failed', e) }
                }
            }
        }
        const pending = this._checkpointRestores || (this._checkpointRestores = new Map())
        let entry = phase === 'prepare' ? pending.get(String(fileId))
            : findCheckpointSaveBarrier(fileId, restoreId, conversationId)?.entry
        const ownsEntry = () => entry && checkpointSaveBarrier(entry.projectId, fileId) === entry.barrier
        let prepareAckAttempted = false
        let entryOwnedByAction = phase !== 'prepare'
        try {
            if (!fileId || !restoreId) throw new Error(this._docStreamText('checkpointMissingIdError', '检查点恢复缺少文件或操作标识'))
            if (phase === 'prepare') {
                if (entry) {
                    // 旧 prepare 的终态 SSE（reload/abort）丢失后，旧 entry 会一直占住
                    // pending，新恢复被恒拒。只对这条旧操作本身对账：查询用的是旧
                    // barrier 自己的 conversationId/restoreId，mayWrite=false（后端写
                    // 路径已结束）才失效旧实例并释放；同 restoreId 重复 prepare、
                    // 对账失败或仍可能写入的一律保持阻止，不改旧 entry 的所有权。
                    if (entry.restoreId === restoreId || !ownsEntry() || !entry.barrier.conversationId ||
                        !await reconcileCheckpointSaveBarrier(entry.projectId, fileId, getCheckpointRestoreWriteState) ||
                        pending.get(String(fileId))) {
                        throw new Error(this._docStreamText('checkpointInProgressError', '该文档已有检查点恢复进行中'))
                    }
                    entry = null
                }
                if (checkpointSaveBarrier(this.projectId, fileId) &&
                    !await reconcileCheckpointSaveBarrier(this.projectId, fileId, getCheckpointRestoreWriteState)) {
                    throw new Error(this._docStreamText('checkpointStillRestoringError', '检查点仍在恢复，请稍后重新加载文档'))
                }
                const instances = checkpointEditorInstances(this._libreRefs, this._plainTextRefs, fileId)
                const active = [this.activeFileIdLeft, this.activeFileIdRight].some(id => String(id) === String(fileId))
                if (active && !instances.length) throw new Error(this._docStreamText('checkpointEditorNotReadyError', '目标编辑器尚未就绪，未恢复快照'))
                const barrier = beginCheckpointSaveBarrier(this.projectId, fileId, restoreId)
                if (!barrier) throw new Error(this._docStreamText('checkpointInProgressError', '该文档已有检查点恢复进行中'))
                barrier.instances = instances
                barrier.conversationId = conversationId
                entry = { restoreId, instances, barrier, projectId: this.projectId, pending }
                barrier.entry = entry
                pending.set(String(fileId), entry)
                entryOwnedByAction = true
                for (const inst of instances) {
                    if (typeof inst.prepareCheckpointRestore !== 'function' || !await inst.prepareCheckpointRestore(restoreId)) {
                        throw new Error(this._docStreamText('checkpointPauseSaveFailedError', '无法暂停目标文档的保存，未恢复快照，请重新打开文档后重试'))
                    }
                    if (!ownsEntry()) throw new Error(this._docStreamText('checkpointCancelledError', '检查点恢复已被取消或取代'))
                }
                if (!await entry.barrier.drained) throw new Error(this._docStreamText('checkpointDrainedUncertainError', '此前保存结果不确定，未恢复快照，请核对文件后重试'))
                if (!ownsEntry() || entry.barrier.invalidated) throw new Error(this._docStreamText('checkpointEditorChangedError', '恢复期间目标编辑器已变化，请重新打开文档核对'))
            } else {
                if (!entry || entry.restoreId !== restoreId) throw new Error(this._docStreamText('checkpointStateChangedError', '检查点恢复状态已变化，请重新发起恢复'))
                if (phase === 'reload') {
                    // The snapshot is already written back by now. The flag is set only for a restore the lawyer approved on its card.
                    if (params.lawyerConfirmed === true) announceAiChangesWithdrawn(entry.projectId)
                    const current = checkpointEditorInstances(this._libreRefs, this._plainTextRefs, fileId)
                    if (entry.barrier.invalidated || current.some(inst => !entry.instances.includes(inst))) {
                        throw new Error(this._docStreamText('checkpointEditorChangedError', '恢复期间目标编辑器已变化，请重新打开文档核对'))
                    }
                    for (const inst of entry.instances) {
                        const lowa = !isPlainTextEditor(this._plainTextRefs, inst)
                        if (!current.includes(inst) || (lowa && (!inst.ready || !inst.executor)) ||
                            !await inst.reloadFromBackend(restoreId) || !ownsEntry() || entry.barrier.invalidated || (lowa && !inst.executor) ||
                            !checkpointEditorInstances(this._libreRefs, this._plainTextRefs, fileId).includes(inst)) {
                            throw new Error(this._docStreamText('checkpointReloadFailedError', '快照已写回，但编辑器重载失败，请停止编辑并重新打开文档'))
                        }
                    }
                } else if (phase === 'abort') {
                    for (const inst of entry.instances) {
                        if (inst.file && String(inst.file.id) === String(fileId)) inst.failCheckpointRestore(restoreId)
                    }
                } else throw new Error(this._docStreamText('checkpointUnknownPhaseError', '未知检查点恢复阶段'))
                if (!ownsEntry()) throw new Error(this._docStreamText('checkpointCancelledError', '检查点恢复已被取消或取代'))
                endCheckpointSaveBarrier(entry.projectId, fileId, restoreId)
            }
            prepareAckAttempted = phase === 'prepare'
            await sendEditorResult(conversationId, requestId, true, { success: true, fileId, phase }, null)
        } catch (error) {
            if (entryOwnedByAction && entry && entry.restoreId === restoreId && ownsEntry()) {
                const targets = new Set([...entry.instances, ...checkpointEditorInstances(this._libreRefs, this._plainTextRefs, fileId)])
                for (const inst of targets) {
                    if (inst.file && String(inst.file.id) === String(fileId) && typeof inst.failCheckpointRestore === 'function') inst.failCheckpointRestore(restoreId)
                }
                if (!prepareAckAttempted) endCheckpointSaveBarrier(entry.projectId, fileId, restoreId)
            }
            await sendEditorResult(conversationId, requestId, false, null, error.message || String(error))
        }
    },
    // compare_docx_files：AI 工具 compare_docx_redline 的前端执行端（V7 D1）。与工作台「比对稿」同一条
    // runDocxComparison 链路（原生 .uno:CompareDocuments → 导出 → 落成新文件），两份原件不写。
    // 不要求当前开着文档：引擎是借来的隐藏实例。打开着且有未存改动的源文档先落盘，否则比对的是旧字节。
    async handleCompareDocxFiles(action) {
        const { conversationId, requestId } = action
        const params = action.params || {}
        const reply = (ok, data, err) => sendEditorResult(conversationId, requestId, ok, data, err)
        if (action.claim && !await action.claim()) return
        if (!this.canWriteProject) return reply(false, null, this.$t('workbenchOps.compareNoWritePermission'))
        const projectId = this.projectId
        let handle = null
        let released = false
        const release = () => {
            if (!handle || released) return
            released = true
            this.releaseLibreHiddenInstance(handle)
        }
        try {
            const [source, target] = await Promise.all([
                getFileDetail(projectId, params.baseFileId),
                getFileDetail(projectId, params.revisedFileId),
            ])
            if (!isDocxDoc(source) || !isDocxDoc(target)) throw new Error(this.$t('editor.compare.failEmpty', { name: '' }))
            const ids = new Set([String(source.id), String(target.id)])
            const open = () => Object.values(this._libreRefs || {}).filter(inst =>
                inst && inst.ready && !inst.docLoadFailed && inst.file && ids.has(String(inst.file.id)))
            // 刚打开的文档会短暂处于 saving/dirty（装载后的首次自动保存）：落盘并等它们稳定，
            // 最多等 20 秒；之后若仍变脏，recheckClean 才算「比对期间被改」。
            for (let i = 0; i < 40; i++) {
                const busy = open().filter(x => x.dirty || x.saving)
                if (!busy.length) break
                for (const inst of busy) {
                    if (inst.dirty && typeof inst.flushSave === 'function') await inst.flushSave({ timeoutMs: 10000 })
                }
                await new Promise(resolve => setTimeout(resolve, 500))
            }
            const stem = String(target.name || '').replace(/\.docx$/i, '')
            const user = this.currentUser || {}
            const created = await runDocxComparison({
                source,
                target,
                t: (key, p) => this.$t(key, p),
                name: this.$t('editor.compare.resultName', { name: stem }),
                authorName: this.userDisplayName || user.displayName || '',
                isCancelled: () => projectId !== this.projectId,
                fetchBytes: (doc) => fetchProjectFileBytes(doc.id),
                recheckClean: () => {
                    const dirty = open().find(i => i.dirty || i.saving)
                    if (dirty) throw new Error(this.$t('editor.compare.failChanged', { name: dirty.file.name }))
                },
                acquireEngine: async () => {
                    handle = await this.acquireLibreHiddenInstance({ isCancelled: () => projectId !== this.projectId })
                    return handle
                },
                releaseEngine: release,
                saveFile: (payload) => createComparisonFile(projectId, payload),
            })
            await reply(true, { fileId: created.id, fileName: created.name })
        } catch (e) {
            console.error('[ProjectOverview] compare_docx_files failed:', e)
            await reply(false, null, (e && e.message) || String(e))
        } finally {
            release()
        }
    },

    async handleEditorCommand(action) {
        if (this._projectVersionBusy) {
            const busy = this.$t('version.aiActionBusy')
            await sendEditorResult(action.conversationId, action.requestId, false, this._notExecuted(busy), busy)
            return
        }
        if (action.action === 'doc_checkpoint_restore') return this.handleCheckpointRestore(action)
        // compare_docx_files（V7 D1）：宿主动作，用隐藏引擎比对两份项目 docx，不碰当前打开的编辑器
        if (action.action === 'compare_docx_files') return this.handleCompareDocxFiles(action)
        if (!this.acceptAgentEditorRun(action)) {
            await this.rejectAgentEditorTarget(action)
            return
        }
        const openTarget = action.editorRunId ? this._agentOpenTargets?.get(action.conversationId) : null
        if (!await this.waitAgentOpenTarget(action)) return
        const currentFileId = typeof this.resolveLibreExecutorFileId === 'function'
            ? this.resolveLibreExecutorFileId(this.libreOfficeExecutor) : null
        if (this._checkpointRestores?.has(String(currentFileId))) {
            const skipped = this._docStreamText('checkpointRestoringStepSkippedError', '检查点正在恢复，这一步未执行，请等待恢复完成')
            await sendEditorResult(action.conversationId, action.requestId, false, this._notExecuted(skipped), skipped)
            return
        }
        console.log('[ProjectOverview] ========== Editor Command Start ==========')
        console.log('[ProjectOverview] Editor Command:', JSON.stringify(action))

        const { action: commandAction, params, requestId, conversationId } = action
        console.log('[ProjectOverview] commandAction:', commandAction, 'requestId:', requestId)

        if (!this.libreOfficeActive || !this.libreOfficeExecutor) {
            // 有编辑器正在启动/装载（典型：AI 刚生成的文档自动开了新标签，引擎还在 boot）
            // 就等它就绪，而不是立刻回「未就绪」让模型瞎重试（dev-board#1018）。等满该
            // 实例的装载预算仍未就绪，回结构化的 EDITOR_BOOTING——与后端约定的契约，
            // error / code / retryable 三个字段与字面量不许改。
            this.wakeRestingLibre?.() // 内存不够时收起的那份，AI 要改就恢复，按「正在启动」等它
            const booting = typeof this.libreBootingInstances === 'function' ? this.libreBootingInstances() : []
            if (!booting.length) {
                console.error('[ProjectOverview] No embedded editor available')
                await this.rejectAgentEditorTarget(action)
                return
            }
            const outcome = await this.waitLibreExecutorReady(booting, commandAction)
            if (outcome !== 'ready') {
                if (outcome === 'timeout') {
                    const msg = this._docStreamText('editorStillBootingError', '编辑器仍在启动，请稍后重试同一步')
                    await sendEditorResult(conversationId, requestId, false,
                        { error: msg, code: 'EDITOR_BOOTING', retryable: true }, msg)
                } else {
                    // 等待期间实例落了失败态 / 被关掉：不再是「启动中」，照旧回未就绪
                    const gone = this._docStreamText('editorNotReadyOpenDocError', '编辑器未就绪，请先打开一个文档')
                    await sendEditorResult(conversationId, requestId, false, this._notExecuted(gone), gone)
                }
                return
            }
        }

        if (await this.replyIfEditorLoadFailed(conversationId, requestId)) return
        // 指令没写明改哪份时：只认这一轮刚改过的那份，还没改过就认用户点发送时开着的那份。
        // 眼前换成了另一份（切走时换的、又切了回来也算），或者认不准是哪份，就不写
        const openFileId = () => String(this.resolveLibreExecutorFileId?.(this.libreOfficeExecutor) ?? '')
        const lastFileId = this._agentLastFiles?.get(conversationId)
        if (!openTarget && action.targetFileId == null && (action.editorRunId || action.away || lastFileId != null) &&
            (lastFileId ?? (action.editorRunId ? this.agentTurnFile(action) : null)) !== openFileId()) {
            // 文档明明开着，不能说「请先打开一个文档」
            await this.rejectAgentEditorTarget(action, this._docStreamText('docStreamReasonWrongTarget', '编辑器当前打开的不是本次写入的目标文档'))
            return
        }
        // The load-failure check awaits a reply; recheck ownership before dispatching any write.
        // A successful open in this run is newer than the tool context's source-document hint.
        const expectedTarget = openTarget ? openTarget.fileId : action.targetFileId
        if (!this.agentEditorRunCurrent(action) || this.editorHoldsAssistantFile() || this.editorHoldsAiBlockedFile() || (expectedTarget != null &&
            String(this.resolveLibreExecutorFileId?.(this.libreOfficeExecutor)) !== String(expectedTarget))) {
            await this.rejectAgentEditorTarget(action)
            return
        }
        if (openTarget && (this._agentOpenTargets?.get(conversationId) !== openTarget ||
            this._latestAgentOpen !== openTarget || openTarget.status !== 'opened' ||
            this.agentOpenSelection() !== openTarget.selection ||
            String(this.resolveLibreExecutorFileId?.(this.libreOfficeExecutor)) !== String(openTarget.fileId))) {
            const moved = this._docStreamText('editorNotReadyOpenDocError', '编辑器未就绪，请先打开一个文档')
            await sendEditorResult(conversationId, requestId, false, this._notExecuted(moved), moved)
            return
        }
        // 真要动文档了才认领：后端已经不等的、已经执行过的，都不许再执行
        const fileToEdit = openFileId()
        if (action.claim) {
            if (!await action.claim()) return
            if (!this.libreOfficeExecutor || openFileId() !== fileToEdit) {
                await this.rejectAgentEditorTarget(action)
                return
            }
        }
        (this._agentLastFiles ||= new Map()).set(conversationId, fileToEdit)

        // doc_export_pdf（dev-board#1065 T-25）：worker 回的是 PDF 字节，不能按通用路径原样回传
        // （Uint8Array 会被 JSON 展开成巨大的对象）。编成 base64 连同源文件 id 交给后端，由后端存进项目。
        if (commandAction === 'export_pdf') {
            try {
                const res = await this.libreOfficeExecutor.executeCommand('export_pdf', {})
                const sourceFileId = typeof this.resolveLibreExecutorFileId === 'function'
                    ? this.resolveLibreExecutorFileId(this.libreOfficeExecutor) : null
                const out = agentPdfExportResult(res, sourceFileId)
                await sendEditorResult(conversationId, requestId, out.success, out.data, out.error)
            } catch (e) {
                console.error('[ProjectOverview] export_pdf for agent failed:', e)
                await sendEditorResult(conversationId, requestId, false, null, (e && e.message) || String(e))
            }
            return
        }

        try {
            // dev-board#1097：get_document_text / get_paragraph 的回执必须带真实来源
            // fileId，子任务才能区分意见书与参考文件。派发那一刻从实际 executor 反查
            // （resolveLibreExecutorFileId），等待期间用户切了活跃编辑器也不跟着变；
            // 查不到就明确 null，不猜、不拿用户传入的 fileId 冒充。
            // the backend writes tracked changes onto a read only when both came from the same document (dev-board#3140)
            const isAgentDocReadAction = ['get_document_text', 'get_paragraph', 'list_revisions', 'find_text_locations',
                'get_clauses', 'get_outline', 'get_cursor_context', 'table_read'].includes(commandAction)
            const readSourceFileId = isAgentDocReadAction && typeof this.resolveLibreExecutorFileId === 'function'
                ? (this.resolveLibreExecutorFileId(this.libreOfficeExecutor) ?? null)
                : null
            // __agent 标记：worker 据此把这条命令产生的修订署名为 AI_AUTHOR
            //（用户本人的 IME 输入等不带标记，署用户名），修订面板里可区分来源。
            // dev-board#2839: when this document cannot keep tracked changes the worker writes nothing and the backend
            // asks the lawyer. The answer is per document, so it is picked by the file that is really open now.
            const editFileId = String(this.resolveLibreExecutorFileId?.(this.libreOfficeExecutor) ?? '')
            const untracked = action.untrackedChoices?.[editFileId]
            const result = await this.libreOfficeExecutor.executeCommand(
                commandAction, Object.assign({}, params, { __agent: true }, untracked ? { __untracked: untracked } : null))
            const successFlag = result && result.success !== false
            // 成功的读取对象结果浅拷贝后附 sourceFileId（成功但 worker 回的不是对象
            // 就保持原样）；worker 原结果不就地污染，失败 / 其他命令不带身份。
            const resultPayload = isAgentDocReadAction && successFlag && result && typeof result === 'object' && !Array.isArray(result)
                ? Object.assign({}, result, { sourceFileId: readSourceFileId })
                : result?.code === 'TRACKING_UNAVAILABLE' ? Object.assign({}, result, { fileId: editFileId }) : result
            // 失败原因优先取 error，没有就退到 message：worker 里大量失败分支只填 message
            //（如 delete_match 的「match index out of range」），只取 error 的话模型收到的是
            // {"error": "null"}，等于没告诉它哪里错了，它只能瞎猜着重试。
            const failReason = result ? (result.error || result.message || null) : null
            // 写入类命令写完了 → 通知编辑器刷新审阅面板（dev-board#460）。只读命令
            // 不发（白费一轮往返），失败的也不发（什么都没写成）。
            if (successFlag && isDocMutatingAction(commandAction)) this.notifyDocMutated()
            // 没写成的写入类命令 → 编辑器里说清「AI 的这次修改未生效」（V01）；随后写成了就自动收起。
            else if (result && !successFlag) this.notifyDocEditFailed(commandAction, result)
            await sendEditorResult(conversationId, requestId, successFlag, resultPayload, successFlag ? (result && result.error) || null : failReason)
        } catch (e) {
            console.error('[ProjectOverview] LibreOffice command error:', e)
            await sendEditorResult(conversationId, requestId, false, null, e.message)
        }
        console.log('[ProjectOverview] ========== Editor Command End ==========')
    },
}
