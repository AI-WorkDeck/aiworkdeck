// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
// project-overview.vue 的内嵌 LibreOffice 保活池/活跃实例指针/LRU 淘汰与编辑器宿主事件。
// 模式说明见 .claude/agents/sidebar-shell.md 与 PR#151/#159。
// 经展开进组件 methods（纯搬移，Phase 1 外置），`this` 即 project-overview 页面实例。

import { checkpointSaveBarrier } from '@/utils/checkpointSaveBarrier.js'
import { host, isDesktopHost } from '@/services/host.js'
import { backendWait } from '../launch/shellBoot.js'

// 内嵌 LibreOffice 保活池按文档体积计权（尽调模块 P3 稳定性余项 #2，
// dev-board#100）：固定 LRU=3 与文档体积无关，三个 150 页/6.6MB 级大文档同时
// 驻留会把页面内存吃到约 2.4GB（实测基线，见
// docs/superpowers/specs/2026-08-21-due-diligence-module-proposal.md §3）。
// 改成"总权重上限固定，大文档占更多权重"：LIBRE_SIZE_UNIT_BYTES 是 1 个权重单位
// 的体积（保守值 2MB），LIBRE_WEIGHT_BUDGET 是总权重上限（保守值 6）。
// 150 页/6.6MB 文档权重 = ceil(6.6MB / 2MB) = 4，两份这样的文档已经超预算，
// 天然把更旧的实例挤出去；而普通几百 KB 的文档权重恒为 1，同时保活的数量
// 不降反升（旧固定 3 → 最多可到 6）。体积信息缺失（未知/新建文件）按最小
// 权重 1 处理，退化成旧的"按数量"语义，不会异常淘汰。
const LIBRE_SIZE_UNIT_BYTES = 2 * 1024 * 1024
const LIBRE_WEIGHT_BUDGET = 6
const LOW_MEMORY_BYTES = 8 * 1024 ** 3
const LOW_MEMORY_INSTANCE_BUDGET = 2
// dev-board#2218: Windows below 12 GiB (8 GB laptops: KW's main target) keeps ONE engine: the active
// document only (split view: its two active documents), no background document, no spare beside it.
// Each engine costs about 1.05 GB commit there (r11) and 8 GB Windows boxes page under it. The price is
// a cold open (3-4 s to editable, read-only preview at once) every time the user switches back to
// another document; the document being left is saved first through the eviction flushSave chain.
// macOS and Linux keep the budget above: on an 8 GB Mac the second engine caused no swap pressure,
// so a cold open on every switch would cost users time for nothing they feel (lead, 2026-12-10).
const WINDOWS_ONE_ENGINE_BELOW_BYTES = 12 * 1024 ** 3
// dev-board#2218 adaptive (lead, 2026-12-11, after KW r7: every switch back cost ~15 s before the document
// was editable): while the machine has room, keep the previous document's engine too, so flipping between
// two contracts stays instant; evict it only under pressure. Room = available physical memory for the next
// cold engine (~1.05 GB commit) plus a margin, and system commit below 75%. Re-checked every 30 s while a
// background engine is resident. Shells without a live sample keep the strict one-engine budget.
const KEEP_PREVIOUS_MIN_AVAILABLE_BYTES = 2 * 1024 ** 3
const KEEP_PREVIOUS_MAX_COMMIT_RATIO = 0.75
const MEMORY_PRESSURE_CHECK_MS = 30000
// AI 要改收起的那份、另一格的 AI 正忙：最多等这么久就照常恢复。
const REST_WAIT_MAX_MS = 20000
// 备胎延迟建：避开项目打开期（文件树/面板初始化）的资源竞争，同时尽早预热，
// 让首开文档免整链冷启动。原 4s 偏长，用户常在 4s 内就点开第一份文档。
const LIBRE_SPARE_DELAY_MS = 2000
// 备胎只在用户停手这么久后才启动（见 initLibreSpareWhenIdle）
const LIBRE_SPARE_IDLE_MS = 2000
// 只开着一份文档时是否在旁边留备胎，按机器内存分（dev-board#1939）。一套空闲备胎约 1.4 GB
// 工作集，换第二份文档冷开约 2.3 s → 0.6 s（真机实测）。物理内存 < 32 GiB（或未知）：一份
// 文档时不留，开到第二份再补；≥ 32 GiB（1.4 GB 占比小，CEO 2026-12-04 定）：照旧在第一份文档就绪、用户停手后后台补（延迟 +
// 空闲等待见 scheduleLibreSpare）。没有文档时各档都照旧预热（首开最常见）。≤ 8 GiB（Windows < 12 GiB）另有更紧的
// useConservativeLibrePool。
const SPARE_BESIDE_ONE_DOC_MIN_BYTES = 32 * 1024 ** 3
// 宿主页自己的输入（缩略图栏切页、工作表标签、面板）不经编辑器 iframe，单靠编辑器上报的
// _lastInteractionAt 看不到：O8 实测在缩略图栏点到第 2 页时备胎照样启动。
let lastHostInputAt = 0
if (typeof window !== 'undefined' && window.addEventListener) {
    for (const ev of ['pointerdown', 'keydown', 'wheel']) {
        window.addEventListener(ev, e => { if (e.isTrusted) lastHostInputAt = Date.now() }, { capture: true, passive: true })
    }
}

// 引擎固定基座远大于小文档本身；低内存设备不能只按压缩后的文件体积记账。
// 用宿主真实物理内存，旧壳/网页缺失时保守处理，不依赖浏览器截断的 deviceMemory。
function useConservativeLibrePool() {
    const total = Number(host.systemMemory?.totalBytes)
    return !Number.isFinite(total) || total <= LOW_MEMORY_BYTES || windowsOneEngine()
}

// Inert without a live sample: 0.94.x patches keep the v0.94.1 shell (no systemMemory.sample), and there the pool
// must behave exactly as 0.94.3 (lead, 2026-12-12). Only a shell that provides sample() activates the policy.
function windowsOneEngine() {
    const total = Number(host.systemMemory?.totalBytes)
    return host.chrome?.platform === 'win32' && typeof host.systemMemory?.sample === 'function' &&
        Number.isFinite(total) && total < WINDOWS_ONE_ENGINE_BELOW_BYTES
}

function windowsRoomForPreviousEngine() {
    const sample = typeof host.systemMemory?.sample === 'function' ? host.systemMemory.sample() : null
    const available = Number(sample?.availableBytes)
    if (!Number.isFinite(available) || available < KEEP_PREVIOUS_MIN_AVAILABLE_BYTES) return false
    const used = Number(sample.commitUsedBytes)
    const limit = Number(sample.commitLimitBytes)
    return !(Number.isFinite(used) && Number.isFinite(limit) && limit > 0 && used / limit > KEEP_PREVIOUS_MAX_COMMIT_RATIO)
}

let lastLoggedLibreBudget = null
function libreInstanceBudget() {
    if (!windowsOneEngine()) return LOW_MEMORY_INSTANCE_BUDGET
    const budget = windowsRoomForPreviousEngine() ? LOW_MEMORY_INSTANCE_BUDGET : 1
    if (budget !== lastLoggedLibreBudget) {
        // Field check of the live sample against Windows' own counters (KW RAM rows); logged only on change.
        lastLoggedLibreBudget = budget
        const m = typeof host.systemMemory?.sample === 'function' ? host.systemMemory.sample() : null
        console.log('[ProjectOverview] LibreOffice engine budget', budget, m ? JSON.stringify(m) : 'no-sample')
    }
    return budget
}

function keepsSpareBesideOneDocument() {
    const total = Number(host.systemMemory?.totalBytes)
    return Number.isFinite(total) && total >= SPARE_BESIDE_ONE_DOC_MIN_BYTES
}

function wantsNativeDocx(file) {
    const limit = host.zetaoffice?.nativeDocxMaxBytes
    return Number.isSafeInteger(limit) && limit > 0 && /\.docx$/i.test(file?.name || file?.fileName || '') &&
        Number.isSafeInteger(file?.fileSize) && file.fileSize >= 0 && file.fileSize <= limit
}

function libreInstanceWeight(fileSizeBytes) {
    const n = Number(fileSizeBytes)
    if (!(n > 0)) return 1
    return Math.max(1, Math.ceil(n / LIBRE_SIZE_UNIT_BYTES))
}

export const librePoolMethods = {
    // Epic #43: embedded LibreOffice editor lifecycle. While ready, backend AI
    // commands route to it (see handleEditorCommand). Used by the inline
    // keep-alive pool (Track B)；pane/fileId 由保活池模板内联传入。
    onLibreReady(executor, pane, fileId) {
        const key = pane + ':' + fileId
        this.getLibreExecutorMap()[key] = executor
        this.syncLibreExecutor()
        this.scheduleLibreSpare() // 从前台装载完成重计，留出首次绘制的时间。
        this.scheduleLibrePressureCheck?.()
        console.log('[ProjectOverview] LibreOffice editor ready (' + key + ') — agent commands routed to LibreOffice')
    },
    // 实例注册表（非响应式）：executor 按 'pane:fileId' 存，供活跃实例指针
    // 同步；组件实例经函数 ref 存 _libreRefs，供 LRU 淘汰前自动保存。
    getLibreExecutorMap() {
        return this._libreExecMap || (this._libreExecMap = {})
    },
    // 反查某个 executor 此刻绑定的 fileId（按对象恒等，同 onLibreClose 的查法）。
    // syncLibreExecutor 会把 libreOfficeExecutor 重指到"当前活动文件"——AI 流式
    // 写入落字前必须核对这份 executor 现在到底服务哪个文件，见 agentClientActions.js
    // 的 flushDocStreamBuffer。找不到（executor 已被换掉/未注册）返回 null。
    resolveLibreExecutorFileId(executor) {
        if (!executor) return null
        const map = this.getLibreExecutorMap()
        for (const k of Object.keys(map)) {
            if (map[k] === executor) return k.slice(k.indexOf(':') + 1)
        }
        return null
    },
    // 把键盘焦点还给这份 executor 所属的编辑器（BUG-61）：侧栏面板点「插入」之后焦点
    // 留在宿主 DOM 上，Cmd+Z 到不了引擎（DOM 键盘事件进不去画布），插入就「撤不掉」。
    focusLibreEditorFor(executor) {
        if (!executor) return
        const map = this.getLibreExecutorMap()
        const refs = this._libreRefs || {}
        for (const k of Object.keys(map)) {
            if (map[k] !== executor) continue
            const ed = refs[k]
            if (ed && typeof ed.focusEditor === 'function') {
                try { ed.focusEditor() } catch (e) { /* ignore */ }
            }
            return
        }
    },
    // 「有实例正在启动/装载」信号（dev-board#1018）：AI 生成文档后自动开新标签，
    // 引擎还在 boot / load_document 途中时活跃指针是 null，handleEditorCommand 以前
    // 立刻回「编辑器未就绪」，模型只能瞎重试。这里列出挂着文件、尚未 ready、也没落
    // 失败态的实例，连同各自还该等多久（组件按引擎是否已就绪 + 文档字节数给出，见
    // LibreOfficeEditor.loadWaitBudgetMs），供 AI 命令等待。空白备胎不注册 _libreRefs，
    // 天然不在列。并排开着的别的案件（matter 是它的案件号）各等各的。
    libreBootingInstances(matter = '') {
        const refs = this._libreRefs || {}
        const out = []
        for (const k of Object.keys(refs)) {
            const ed = refs[k]
            if (!ed || !ed.file || ed.ready) continue
            if ((ed.file.matterName == null ? '' : String(ed.file.workspaceProjectId)) !== matter) continue
            const st = String(ed.statusKey || '')
            if (st.endsWith('Failed') || st === 'desktopOnly' || st === 'unsupported') continue
            let budgetMs = 0
            try { budgetMs = typeof ed.loadWaitBudgetMs === 'function' ? Number(ed.loadWaitBudgetMs()) || 0 : 0 } catch (e) { budgetMs = 0 }
            out.push({ key: k, fileId: ed.file.id, budgetMs: budgetMs > 0 ? budgetMs : 90000 })
        }
        return out
    },
    // 这份 executor 所属的编辑器是否处于装载失败态（dev-board#1018）。失败态的编辑器仍会
    // emit ready 并登记 executor（沿用 loadFailed 的既有语义：画布可见、可排查），但它
    // 端着的是 boot 出来的空白占位文档，docLoadFailed 保存闸永久落下——AI 往里写的每个字
    // 都会报成功、永远不落盘。判据就是这道保存闸（reloadFromBackend 失败同样置它：画布上
    // 是过期内容，写了也存不下）。返回 {key, fileId, code} 或 null。
    libreLoadFailureOf(executor) {
        if (!executor) return null
        const map = this.getLibreExecutorMap()
        const refs = this._libreRefs || {}
        for (const k of Object.keys(map)) {
            if (map[k] !== executor) continue
            const ed = refs[k]
            if (!ed || (!ed.docLoadFailed && !ed._checkpointInvalidated)) return null
            return { key: k, fileId: k.slice(k.indexOf(':') + 1), code: ed.openFailCode || ed.statusKey || 'loadFailed' }
        }
        return null
    },
    setLibreRef(pane, fileId, el) {
        const refs = this._libreRefs || (this._libreRefs = {})
        const key = pane + ':' + fileId
        if (el) {
            refs[key] = el
            const tab = [...(this.leftFiles || []), ...(this.rightFiles || [])].find(file => String(file.id) === String(fileId))
            const barrier = checkpointSaveBarrier(this.tabProjectId?.(tab) ?? this.projectId, fileId)
            if (barrier && !barrier.instances?.includes(el)) {
                barrier.invalidated = true
                el.failCheckpointRestore?.(barrier.restoreId)
            }
        }
        else delete refs[key]
    },
    // 活跃实例指针（同 PR#151 WPS 编辑器模式）：AI 指令路由到焦点 pane 的
    // 活动 Office 编辑器；焦点 pane 不是 Office 文档时回退另一 pane（保持
    // 旧的"唯一打开的文档也能收指令"行为）。
    // 活动编辑器尚未 ready（boot 中）时指针为 null，handleEditorCommand
    // 照旧回"编辑器未就绪"。
    // 别的案件的文件不算：这个案件的 AI 改不到它，也不因为律师正看着它就停下。
    syncLibreExecutor() {
        const map = this.getLibreExecutorMap()
        const pick = (pane) => {
            const f = pane === 'right' ? this.activeFileRight : this.activeFileLeft
            return (f && f.matterName == null && this.useLibreEditor(f)) ? (map[pane + ':' + f.id] || null) : null
        }
        const exec = this.focusedPane === 'right' ? (pick('right') || pick('left')) : (pick('left') || pick('right'))
        this.libreOfficeExecutor = exec || null
        this.libreOfficeActive = !!exec
    },
    // 激活的标签变化：Office 文档记入保活 LRU（超上限触发淘汰），并同步指针。
    // 池外文档先尝试过继给预热备胎（必须在 touchLibreLru 之前判断——touch 会
    // 把 key 记入 libreLruKeys，adopt 以"不在 lru 记账"识别无实例）。
    onActiveOfficeFileChanged(pane, file) {
        if (file && this.useLibreEditor(file)) {
            if (pane === 'left') this.maybeAdoptLibreSpare(file)
            this.touchLibreLru(pane, file.id, file.fileSize)
            // 右窗格不能过继左侧备胎；首份文档直接右开时也不能多留一套空白引擎。
            if (useConservativeLibrePool() || this.singleDocumentWithoutSpare()) this.dropBlankLibreSpares()
            this.wakeLibreInFront?.(pane)
        }
        this.syncLibreExecutor()
    },
    // 律师切回、点到一份收起的文件：马上恢复，不看内存也不等另一边。
    wakeLibreInFront(pane = this.focusedPane) {
        const side = pane === 'right' ? 'right' : 'left'
        const inst = (this._libreRefs || {})[side + ':' + (side === 'right' ? this.activeFileIdRight : this.activeFileIdLeft)]
        if (inst?.resting) inst.wake({ focus: side === this.focusedPane })
    },
    // 分屏时两格都开着引擎的那一对；少一格、没就绪或已收起一份都不算。
    visibleLibrePair() {
        if (!this.splitMode) return null
        const refs = this._libreRefs || {}
        const left = refs['left:' + this.activeFileIdLeft], right = refs['right:' + this.activeFileIdRight]
        return left?.ready && right?.ready ? { left, right } : null
    },
    // AI 要改一份收起的文件（不给 fileId 就是这个案件收起的全部）：自动恢复，不抢焦点。
    // 内存还紧、另一格的 AI 又正在改时，先等那边停下再换，界面写着「等另一边改完」；
    // 最多等 20 秒，到时照常恢复，不让这边的活失败。
    async wakeRestingLibre(fileId = null, matter = '') {
        const refs = this._libreRefs || {}
        await Promise.all(Object.keys(refs).map(async (key) => {
            const inst = refs[key]
            if (!inst?.resting || inst.restWaiting || !inst.file) return
            if (fileId != null ? String(inst.file.id) !== String(fileId)
                : (inst.file.matterName == null ? '' : String(inst.file.workspaceProjectId)) !== matter) return
            if (windowsOneEngine() && !windowsRoomForPreviousEngine()) {
                const other = key.startsWith('right:') ? refs['left:' + this.activeFileIdLeft] : refs['right:' + this.activeFileIdRight]
                if (other?.ready) {
                    inst.restWaiting = true
                    const until = Date.now() + REST_WAIT_MAX_MS
                    while (inst.resting && other.ready && other.aiBusy?.() && Date.now() < until) await new Promise(r => setTimeout(r, 500))
                    if (inst.resting && other.ready) await other.rest?.({ timeoutMs: Math.max(0, until - Date.now()) })
                }
            }
            await inst.wake({ focus: false })
        }))
    },

    // ---- 预热备胎（spare）：首开文档免整链冷启动 ----
    // 常驻一个后台 boot 到空白就绪的隐藏实例（借鉴 OnlyOffice"服务常驻热着"）。
    // 激活一个池外 Office 文档时把文档过继给它（组件 watch file 触发装载），
    // 省去 webview 创建 + 引擎 WASM 启动整段。过继后转正进常规记账（executor/
    // ref 均按 'left:fileId' 键，LRU 淘汰与 closeFile flush 走既有链路）。
    // 只在左窗格设备胎（webview 不能跨容器移动）；右窗格分屏冷开保持原状。
    // 代价：常驻多一个空白实例的内存（数百 MB），换首开从整链 boot 降为仅
    // load_document。
    scheduleLibreSpare() {
        // 延迟建胎：避开项目打开期（文件树/面板初始化）的资源竞争。
        clearTimeout(this._libreSpareTimer)
        // Shell-first launch (dev-board#2055 S2a): booting a blank engine while the bundled JVM starts costs the
        // backend ~1 s of CPU (Neo, S2-cold-start.md). Wait for the shared backend wait, then schedule as usual.
        const starting = typeof backendWait === 'function' ? backendWait() : null
        if (starting) {
            if (!this._libreSpareAfterBackend) {
                this._libreSpareAfterBackend = true
                const after = () => { this._libreSpareAfterBackend = false; this.scheduleLibreSpare() }
                starting.then(after, after) // settle either way: a failed boot must not leave the session without a spare
            }
            return
        }
        if (this.hasActiveNativeDocument()) return
        if (useConservativeLibrePool() && this.hasLibreDocumentInstance()) return
        if (this.singleDocumentWithoutSpare()) return
        this._libreSpareTimer = setTimeout(() => this.initLibreSpareWhenIdle(0), LIBRE_SPARE_DELAY_MS)
    },
    // 备胎启动会和前台文档争 CPU / 合成器：冷开大文档后马上打字时，首字要 1–1.8s 才上屏
    // （office-tier1 O8 整机测量）。用户还在输入就往后让，停手 LIBRE_SPARE_IDLE_MS 再建，最多等 ~60s。
    initLibreSpareWhenIdle(attempt) {
        const refs = this._libreRefs || {}
        const lastInput = Math.max(lastHostInputAt, ...Object.values(refs).map(r => (r && r._lastInteractionAt) || 0))
        if (attempt < 30 && Date.now() - lastInput < LIBRE_SPARE_IDLE_MS) {
            this._libreSpareTimer = setTimeout(() => this.initLibreSpareWhenIdle(attempt + 1), LIBRE_SPARE_IDLE_MS)
            return
        }
        this.initLibreSpare()
    },
    initLibreSpare() {
        // 页面栈多实例守卫：只有活跃 overview 实例建备胎（PR#148/#151 模式）。
        if (typeof this.isActiveOverviewInstance === 'function' && !this.isActiveOverviewInstance()) return
        // 备胎是常驻的空白 LOWA 实例（数百 MB 内存），只在桌面壳里预热：
        // Web 态没有保活语境（页面刷新即丢），不值这个内存。
        if (!isDesktopHost() || (useConservativeLibrePool() && this.hasLibreDocumentInstance())) return
        if (this.singleDocumentWithoutSpare()) return
        if (this.hasActiveNativeDocument()) return
        if (this.libreSpares.some(sp => !sp.file && !sp.hidden)) return // 已有空闲备胎
        // 直接冷开也让前台文档先完成，避免 4 秒计时器同时启动第二套引擎。
        if (this.hasLoadingLibreDocumentInstance()) {
            this.scheduleLibreSpare()
            return
        }
        this._libreSpareSeq = (this._libreSpareSeq || 0) + 1
        this.libreSpares.push({ key: this._libreSpareSeq, file: null })
        console.log('[ProjectOverview] LibreOffice spare booting (#' + this._libreSpareSeq + ')')
    },
    // 对齐两个窗格模板：当前文档与 LRU 中的文档才会挂引擎，关闭分屏的右栏不算。
    // 不依赖 ref：用户在 4 秒计时期间打开文档，组件尚未 mounted 时也要阻止补胎。
    hasLibreDocumentInstance() {
        if (this.libreSpares.some(sp => sp.file && !sp.hidden)) return true
        const mounted = (pane, files, activeId) => files.some(f => this.useLibreEditor(f) &&
            (f.id === activeId || this.libreLruKeys.includes(pane + ':' + f.id)))
        return mounted('left', this.leftFiles, this.activeFileIdLeft) ||
            (this.splitMode && mounted('right', this.rightFiles, this.activeFileIdRight))
    },
    // 挂着文档的 WASM 引擎数（两个窗格，冷启的与过继的备胎都算；原生 DOCX 不占引擎），口径同 hasLibreDocumentInstance。
    libreDocumentInstanceCount() {
        const count = (pane, files, activeId) => files.filter(f => this.useLibreEditor(f) && !wantsNativeDocx(f) &&
            (f.id === activeId || this.libreLruKeys.includes(pane + ':' + f.id))).length
        return count('left', this.leftFiles, this.activeFileIdLeft) +
            (this.splitMode ? count('right', this.rightFiles, this.activeFileIdRight) : 0)
    },
    // 只开着一份文档、且这台机器不在它旁边留备胎（见 SPARE_BESIDE_ONE_DOC_MIN_BYTES）。
    singleDocumentWithoutSpare() {
        return !keepsSpareBesideOneDocument() && this.libreDocumentInstanceCount() === 1
    },
    // 卸掉空白备胎（不动过继的、三方合并借走的与隐藏实例）。
    dropBlankLibreSpares() {
        this.libreSpares = this.libreSpares.filter(sp => sp.file || sp.hidden || sp.borrowed)
    },
    hasLoadingLibreDocumentInstance() {
        const refs = this._libreRefs || {}
        const loading = (pane, files, activeId) => files.some(file => {
            const key = pane + ':' + file.id
            if (!this.useLibreEditor(file) || (file.id !== activeId && !this.libreLruKeys.includes(key))) return false
            const ed = refs[key]
            if (!ed) return true // 模板已应挂载、ref 尚未注册的间隙也不能补胎。
            const status = String(ed.statusKey || '')
            return !ed.ready && !status.endsWith('Failed') && status !== 'desktopOnly' && status !== 'unsupported'
        })
        return loading('left', this.leftFiles, this.activeFileIdLeft) ||
            (this.splitMode && loading('right', this.rightFiles, this.activeFileIdRight))
    },
    hasActiveNativeDocument() {
        return wantsNativeDocx(this.leftFiles.find(file => file.id === this.activeFileIdLeft)) ||
            (this.splitMode && wantsNativeDocx(this.rightFiles.find(file => file.id === this.activeFileIdRight)))
    },
    maybeAdoptLibreSpare(file) {
        if (!file || !this.useLibreEditor(file)) return
        // A spare is already bound to WASM. Retargeting it cannot select the native engine.
        if (wantsNativeDocx(file)) return
        const id = String(file.id)
        if (this.libreSpares.some(sp => sp.file && String(sp.file.id) === id)) return // 已是过继实例
        if (this.libreLruKeys.includes('left:' + file.id)) return // 常规池里已有活实例
        // hidden = 三方合并借走的隐藏实例（acquireLibreHiddenInstance），它正端着
        // 别人的文档字节，绝不能被过继成律师正在打开的那一份。
        const spare = this.libreSpares.find(sp => !sp.file && !sp.hidden && !sp.borrowed)
        if (!spare) return
        spare.file = file
        console.log('[ProjectOverview] LibreOffice spare adopted → left:' + id)
        // 新备胎等这次过继 ready 后再补（onLibreSpareReady），避免两个引擎
        // 同时抢 CPU 拖慢文档装载。
    },
    setLibreSpareRef(sp, el) {
        // 过继后按常规键注册，closeFile/evict 的 flushSave 走同一注册表；
        // 空白备胎无人引用，不注册。
        if (sp.file) this.setLibreRef('left', sp.file.id, el)
    },
    onLibreSpareReady(sp, executor) {
        // 隐藏实例（三方合并借用）不进常规记账，executor 只挂在条目上给借用方取。
        sp.executor = executor
        if (sp.hidden) {
            console.log('[ProjectOverview] LibreOffice hidden instance ready (#' + sp.key + ')')
            return
        }
        if (sp.file) {
            this.onLibreReady(executor, 'left', sp.file.id)
        } else {
            console.log('[ProjectOverview] LibreOffice spare warm (blank ready)')
        }
    },
    // ---- 隐藏实例（三方合并借用，spec §5.2）----
    // 「不绑定标签页的引擎实例」：自动合并要在后台把三份字节装进引擎跑一遍比较 +
    // 重放，跑完就扔。形制照预热备胎（同一个 LibreOfficeEditor 组件、同一段模板、
    // file 恒为 null 所以画布上是空白、standby 类隐藏），只多两条规矩：
    //   1. hidden 标记，maybeAdoptLibreSpare 与 initLibreSpare 都跳过它——它端着
    //      别人的文档，被过继成律师正在打开的那份就是数据事故；
    //   2. 用完必须 release（条目删掉、组件卸载），否则每撞一次车就多一个常驻引擎。
    // 非桌面端没有引擎，直接回 null，调用方据此把那份文件退回整份三选一。
    //   3. 已经 ready 的空闲预热备胎直接借用（教程问题 88，dev-board#1713）：冷启动实测 90 秒级，
    //      两页小文件的比对因此卡在「正在启动」。借用只打 borrowed 标记、不翻 hidden——
    //      可见/隐藏两桶是不同的 v-for 与 key，翻 hidden 会卸掉这台热引擎再冷启一台新的。
    //      borrowed 同样不许过继、不许被低内存策略清掉；用完即弃，归还后重新排一次备胎预热。
    // isCancelled：调用方会话作废（取消比对）时立即放弃仍在冷启动的实例，不让它在后台
    // 跑满启动预算，也不让下一次比对再叠一套引擎抢 CPU。
    async acquireLibreHiddenInstance({ timeoutMs = 180000, isCancelled = null } = {}) {
        // 隐藏实例是按需冷启的（不像常驻备胎那样占内存），Web 态编辑器同样能渲染它——
        // AI 的 compare_docx_redline 在 Web 版也要能用；预热的备胎只有桌面壳才建，下面 warm 为空即走冷启。
        const warm = this.libreSpares.find(x => x && !x.file && !x.hidden && !x.borrowed && x.executor)
        if (warm) {
            warm.borrowed = true
            const raw = warm.__v_raw || warm // 句柄持有原始对象，executor 不经响应式代理
            return {
                run: (action, payload, callOpts) => raw.executor.executeCommand(action, payload, callOpts),
                _spare: raw,
            }
        }
        this._libreSpareSeq = (this._libreSpareSeq || 0) + 1
        const sp = { key: this._libreSpareSeq, file: null, hidden: true, executor: null }
        this.libreSpares.push(sp)
        // 低内存机器上拉起三方合并隐藏实例时，把隐藏实例计入驻留预算并先淘汰后台非活动实例
        if (useConservativeLibrePool() && Array.isArray(this.libreLruKeys)) {
            for (const k of this.libreLruKeys.slice()) {
                if (this.exceedsLibreInstanceBudget(k)) this.evictLibreInstance(k)
            }
        }
        const deadline = Date.now() + timeoutMs
        // 引擎冷启动实测 90 秒级（WASM 编译 + 排版），180 秒是留了余量的上限；
        // 轮询而不是等事件，是因为 onLibreSpareReady 是模板上的回调，拿不到 Promise。
        while (!sp.executor) {
            if (typeof isCancelled === 'function' && isCancelled()) {
                this.releaseLibreHiddenInstance(sp)
                return null
            }
            if (Date.now() > deadline) {
                this.releaseLibreHiddenInstance(sp)
                console.warn('[ProjectOverview] LibreOffice hidden instance 启动超时')
                return null
            }
            await new Promise((r) => setTimeout(r, 200))
            // 页面切走/组件卸载时条目会被清掉，别在这里空转到超时
            if (!this.libreSpares.includes(sp)) return null
        }
        return {
            run: (action, payload, callOpts) => sp.executor.executeCommand(action, payload, callOpts),
            _spare: sp,
        }
    },
    // 文件预览/QuickLook 的演示文稿（O13）：借隐藏引擎把每页渲染成图片——与编辑器同一个引擎，
    // 不再用前端 pptx-preview 解析（真实课件上背景图错位裁切）。一次只跑一份：新请求作废上一份，
    // 作废的那份在下一页前停下并归还引擎。返回 { slides, total }；拿不到引擎或装载失败回 null（调用方退回旧渲染）。
    async renderSlidesForPreview(bytes, name, { maxSlides = 40, width = 1280, isCancelled = null } = {}) {
        const job = this._slidePreviewJob = (this._slidePreviewJob || 0) + 1
        const cancelled = () => job !== this._slidePreviewJob || (typeof isCancelled === 'function' && isCancelled())
        const handle = await this.acquireLibreHiddenInstance({ timeoutMs: 120000, isCancelled: cancelled })
        if (!handle) return null
        try {
            if (cancelled()) return null
            const loaded = await handle.run('load_document', { bytes: new Uint8Array(bytes), name: String(name || 'preview.pptx') })
            if (!loaded || !loaded.success || cancelled()) return null
            const nav = await handle.run('office_get_navigation', {}, { background: true })
            const total = Array.isArray(nav && nav.items) ? nav.items.length : 0
            const slides = []
            for (let n = 1; n <= Math.min(total, maxSlides); n++) {
                if (cancelled()) return null
                const r = await handle.run('slide_get_thumbnail', { slideNumber: n, width, format: 'jpeg', preview: true, documentSeq: nav.documentSeq }, { background: true })
                if (!r || !r.success || !r.bytes) break
                slides.push({ bytes: r.bytes instanceof Uint8Array ? r.bytes : new Uint8Array(r.bytes), width: r.width, height: r.height })
            }
            return slides.length ? { slides, total } : null
        } catch (e) {
            console.warn('[ProjectOverview] slide preview render failed', e)
            return null
        } finally {
            this.releaseLibreHiddenInstance(handle, { recycle: true })
        }
    },
    // 打开时核对让编辑器引擎挂住的 docx，换一台隐藏引擎补核对（dev-board#3186）。
    // 低内存机器（≤8 GiB，Windows <12 GiB）不再拉第二台引擎：返回 null，编辑器按「核对不了」提示。
    async borrowLibreRecheckEngine({ timeoutMs = 90000, isCancelled = null } = {}) {
        if (useConservativeLibrePool()) return null
        return this.acquireLibreHiddenInstance({ timeoutMs, isCancelled })
    },
    returnLibreRecheckEngine(handle) {
        this.releaseLibreHiddenInstance(handle)
    },
    // recycle（台账 B5，QuickLook 用）：借的是预热备胎时，先让它换回空白文档再原样归还，
    // 而不是丢掉重建——空格预览后马上打开文件是常见动作，丢掉就得冷启动 4–6 秒。清场
    // 期间仍是 borrowed，不会被过继；清场失败才按老规矩丢掉、重排预热。
    releaseLibreHiddenInstance(handle, { recycle = false } = {}) {
        const sp = handle && (handle._spare || handle)
        // #1122: array entries are Vue proxies; acquired handles retain the raw object.
        const key = sp && sp.key
        if (!Number.isSafeInteger(key) || key < 1) return
        const reused = this.libreSpares.some((x) => x.key === key && x.borrowed)
        if (recycle && reused && handle.run) {
            const discard = () => this.releaseLibreHiddenInstance(handle)
            Promise.resolve(handle.run('load_document', { blank: true, name: 'blank.docx' })).then((r) => {
                const entry = this.libreSpares.find((x) => x.key === key)
                if (r && r.success && r.blank && entry) entry.borrowed = false
                else if (entry) discard()
            }, discard)
            return
        }
        this.libreSpares = this.libreSpares.filter((x) => x.key !== key)
        // 借走的是预热备胎：还掉后补一个，下一次打开文档/比对仍有热引擎可用
        if (reused && typeof this.scheduleLibreSpare === 'function') this.scheduleLibreSpare()
    },

    // 过继实例渲染自 libreSpares，出池必须同步删条目组件才会卸载。
    // key 形如 'left:fileId'（右窗格无备胎，非 left 键直接返回）。
    pruneLibreSpare(key) {
        if (!key.startsWith('left:')) return
        const id = key.slice(5)
        this.libreSpares = this.libreSpares.filter(sp => !(sp.file && String(sp.file.id) === id))
    },
    // 关闭 tab（closeFile 已 flush 过）后清掉文件已不在左列表的过继条目。
    pruneClosedLibreSpares() {
        this.libreSpares = this.libreSpares.filter(sp => !sp.file || this.isLibreKeyOpen('left:' + sp.file.id))
        // 关到只剩一份文档：空白备胎不再值它的内存。全部关掉后恢复首开预热；4 秒期间又打开文档，init 会再次核验。
        if (this.singleDocumentWithoutSpare()) this.dropBlankLibreSpares()
        else this.scheduleLibreSpare()
    },
    // fileSize 是"刚激活的这份文档"的体积（调用方 onActiveOfficeFileChanged 手头
    // 就有，直接传入，不必等组件挂载完成才能取到）；池里其它 key 的体积从
    // _libreRefs 已挂载实例的 file.fileSize 反查（libreWeightOf）。
    touchLibreLru(pane, fileId, fileSize) {
        const key = pane + ':' + fileId
        // 触达置顶，顺带清掉已关闭文件的残留记账
        const keys = [key].concat(this.libreLruKeys.filter(k => k !== key && this.isLibreKeyOpen(k)))
        this.libreLruKeys = keys
        // 按体积累计权重：从最近使用往回数，累计权重一旦超预算，从那个 key 起
        // （含它自己）全部是淘汰候选——与旧版"名次超过 LIBRE_KEEPALIVE_MAX 就淘汰"
        // 同一个"从前往后数、超了就砍"的形状，只是计数单位从"个数"换成"权重"。
        let acc = 0
        for (const k of keys) {
            acc += (k === key ? libreInstanceWeight(fileSize) : this.libreWeightOf(k))
            if (acc > LIBRE_WEIGHT_BUDGET || this.exceedsLibreInstanceBudget(k)) this.evictLibreInstance(k)
        }
        this.scheduleLibrePressureCheck()
    },
    // dev-board#2218: a background engine kept because there was room goes once memory gets tight.
    // Armed only on Windows below 12 GiB while such an engine is resident (right: keys only in split view: closing the
    // split unloads that pane). After an eviction pass the check re-arms while a background engine is still resident
    // (memory recovered during the save, or a save failed), so a tight machine is not left holding it until the next
    // tab switch. While the bounded evict retry (scheduleLibreEvictRetry) owns a key the check waits for it; when the
    // retries run out it re-arms this check, so a failing save is tried at most once per 30 s, never in a tight loop.
    scheduleLibrePressureCheck({ whenTight = false } = {}) {
        clearTimeout(this._librePressureTimer)
        this._librePressureTimer = null
        if (!windowsOneEngine()) return
        const active = (k) => k === 'left:' + this.activeFileIdLeft || (this.splitMode && k === 'right:' + this.activeFileIdRight)
        const background = this.libreLruKeys.filter(k => !active(k) && (this.splitMode || !k.startsWith('right:')) && this.isLibreKeyOpen(k))
        const pair = this.visibleLibrePair?.()
        if (!background.length && !pair) return
        if (!whenTight && !pair && !windowsRoomForPreviousEngine()) return
        const retrying = this._libreEvictRetryTimers || {}
        if (background.some(k => retrying[k])) return
        this._librePressureTimer = setTimeout(async () => {
            this._librePressureTimer = null
            if (windowsRoomForPreviousEngine()) {
                this.scheduleLibrePressureCheck()
                return
            }
            const over = this.libreLruKeys.filter(k => this.exceedsLibreInstanceBudget(k))
            await Promise.all(over.map(k => this.evictLibreInstance(k)))
            // 后台已经没有引擎可让，分屏两份都开着：收起律师没在用的那一格。
            const both = !over.length && this.visibleLibrePair?.()
            if (both) {
                const side = this.focusedPane === 'right' ? 'left' : 'right'
                await both[side].rest?.({ timeoutMs: Math.max(10000, Math.min(30000, this.libreWeightOf(side + ':' + both[side].file?.id) * 10000)) })
            }
            this.scheduleLibrePressureCheck({ whenTight: true })
        }, MEMORY_PRESSURE_CHECK_MS)
    },
    // 活动窗格优先占名额，其余名额留给最近使用的后台文档。
    // 分屏时较旧的活动文档也必须先占名额，不能因其 LRU 排名低多留下一个后台实例。
    exceedsLibreInstanceBudget(key) {
        if (!useConservativeLibrePool()) return false
        // 关分屏会卸载右窗格，但标签及 LRU 还在；这些条目此刻没有驻留引擎。
        const residentKeys = this.libreLruKeys.filter(k => this.splitMode || !k.startsWith('right:'))
        const active = (k) => k === 'left:' + this.activeFileIdLeft || (this.splitMode && k === 'right:' + this.activeFileIdRight)
        if (active(key)) return false
        const activeCount = residentKeys.filter(active).length
        const hiddenCount = Array.isArray(this.libreSpares) ? this.libreSpares.filter(sp => sp && sp.hidden).length : 0
        const inactive = residentKeys.filter(k => !active(k))
        const index = inactive.indexOf(key)
        return index >= Math.max(0, libreInstanceBudget() - activeCount - hiddenCount)
    },
    // key 对应实例的体积权重：从已挂载的 _libreRefs 反查 file.fileSize；拿不到
    // （未挂载/无体积信息）按最小权重 1 处理。
    libreWeightOf(key) {
        const inst = (this._libreRefs || {})[key]
        return libreInstanceWeight(inst && inst.file ? inst.file.fileSize : null)
    },
    isLibreKeyOpen(key) {
        const sep = key.indexOf(':')
        const pane = key.slice(0, sep)
        const fileId = key.slice(sep + 1)
        const list = pane === 'right' ? this.rightFiles : this.leftFiles
        return list.some(f => String(f.id) === fileId && this.useLibreEditor(f))
    },
    scheduleLibreEvictRetry(key) {
        if (!this._libreEvictRetryCounts) this._libreEvictRetryCounts = {}
        if (!this._libreEvictRetryTimers) this._libreEvictRetryTimers = {}
        const count = (this._libreEvictRetryCounts[key] || 0) + 1
        if (count > 3) {
            this.scheduleLibrePressureCheck({ whenTight: true }) // dev-board#2218: retries exhausted, the 30 s check takes over
            return
        }
        this._libreEvictRetryCounts[key] = count
        if (this._libreEvictRetryTimers[key]) clearTimeout(this._libreEvictRetryTimers[key])
        const timer = setTimeout(() => {
            if (this._libreEvictRetryTimers) delete this._libreEvictRetryTimers[key]
            if (Array.isArray(this.libreLruKeys) && this.libreLruKeys.includes(key)) {
                this.evictLibreInstance(key)
            }
        }, 5000 * count)
        if (timer && typeof timer.unref === 'function') timer.unref()
        this._libreEvictRetryTimers[key] = timer
    },
    clearLibreEvictRetry(key) {
        if (this._libreEvictRetryTimers && this._libreEvictRetryTimers[key]) {
            clearTimeout(this._libreEvictRetryTimers[key])
            delete this._libreEvictRetryTimers[key]
        }
        if (this._libreEvictRetryCounts) delete this._libreEvictRetryCounts[key]
    },
    // LRU 淘汰：先自动保存再出池（出池即卸载，走组件自身的 dispose 流程）。
    async evictLibreInstance(key) {
        const inst = (this._libreRefs || {})[key]
        // 未就绪/加载失败的实例跳过保存——画布上是空白原型，保存会覆盖真文件。
        // flushSave：等在途自动保存结束，仍有脏改动才再存（没改动就不空传）。
        if (inst && inst.ready && !inst.docLoadFailed && inst.file) {
            const timeoutMs = Math.max(10000, Math.min(30000, this.libreWeightOf(key) * 10000))
            try {
                // final: unloading follows, so an open PPT text edit and pending keys are collected first (#2657)
                if ((await inst.flushSave({ timeoutMs, final: true, allowQuestion: false })) === false) {
                    this.scheduleLibreEvictRetry(key)
                    return
                }
            } catch (e) {
                console.warn('[ProjectOverview] evict auto-save failed:', e)
                this.scheduleLibreEvictRetry(key)
                return
            }
        }
        this.clearLibreEvictRetry(key)
        // 保存耗时期间可能又被激活/关闭：按此刻的名次重新核验，累计权重仍在预算内
        // 或已是活动文件则不淘汰（与旧版"idx < LIBRE_KEEPALIVE_MAX"同一防线，只是
        // 判据从"名次前 N"换成"从最近使用往回累计权重不超预算"）。
        const idx = this.libreLruKeys.indexOf(key)
        if (idx === -1) return
        if (key === 'left:' + this.activeFileIdLeft || key === 'right:' + this.activeFileIdRight) return
        let acc = 0
        for (let i = 0; i <= idx; i++) acc += this.libreWeightOf(this.libreLruKeys[i])
        if (acc <= LIBRE_WEIGHT_BUDGET && !this.exceedsLibreInstanceBudget(key)) return
        this.libreLruKeys = this.libreLruKeys.filter(k => k !== key)
        this.pruneLibreSpare(key)
        console.log('[ProjectOverview] LibreOffice keep-alive evicted (LRU):', key)
    },

    // 后端就地改了某文件的内容，而该文件**没有**显示在任何窗格里（比如律师此刻正看着
    // 合并比对稿那个标签页）：把它那些实例卸载掉，下次激活时重挂载并拉新字节。
    //
    // 两个注册表都得动，缺一个就是一次静默的"没刷新"：常规池按 libreLruKeys 渲染
    // （leftLibreFiles/rightLibreFiles），而**过继备胎**渲染自 libreSpares，且
    // leftLibreFiles 会把"有备胎顶着"的文件整个排除掉——只摘 LRU 键的话那个实例
    // 压根不会卸载，律师切回去看到的还是改前的内容（真机反馈 A1：采纳一稿裁决完，
    // 文档标签里仍是合并前的正文，关掉标签重开才对）。左窗格首开的那份文档一定是
    // 过继来的备胎（maybeAdoptLibreSpare），也就是最常见的那一种实例。
    // LRU 淘汰那条路早就两边都清了（evictLibreInstance 末尾的 pruneLibreSpare），
    // 这里补齐同一件事。
    //
    // 活动实例逐不掉也不该逐（"活动文件必进池"）——它走 reloadActiveLibreInstances
    // 就地换文档，这里原样跳过。
    unloadInactiveLibreInstances(fileId) {
        const isActiveKey = (key) =>
            key === 'left:' + this.activeFileIdLeft || key === 'right:' + this.activeFileIdRight
        this.libreLruKeys = this.libreLruKeys.filter(
            (k) => !k.endsWith(':' + fileId) || isActiveKey(k))
        if (!isActiveKey('left:' + fileId)) this.pruneLibreSpare('left:' + fileId)
    },

    // 版本记录落了新的一版（结束工作/采纳/退回…）：打开中的编辑器要重新问一次溯源。
    // 内容没变的文件走不到 reload-files 那条链（那条只管被改写的文件），但它们的
    // 段落归属照样变了——律师刚给这段工作起的名字、以及"本机未保存的改动"该消失的
    // 那些段落，都只有重新拉一次 provenance 才会更新（真机反馈 A2/C5）。
    // 逐实例尽力而为：某个实例还在 boot / 已经 dispose 都只是这一份不刷新。
    refreshLibreProvenance() {
        const refs = this._libreRefs || {}
        for (const key of Object.keys(refs)) {
            const inst = refs[key]
            if (!inst || !inst.file || typeof inst.loadProvenance !== 'function') continue
            try { inst.loadProvenance() } catch (e) { console.warn('[ProjectOverview] 溯源刷新失败:', e) }
        }
    },

    // 后端就地改了某文件的内容（版本退回 / 检查点恢复 / AI 后端工具修改），而该文件正显示在某个
    // 窗格里：这个实例逐不出保活池（活动文件必进池），也不会因文件信息变化重
    // 挂载，必须显式命令它就地重载。非活动实例走上面的 unloadInactiveLibreInstances。
    // 绝不能走 closeFile：它在关闭脏文档前 flushSave，会把编辑器里还端着的
    // 改前字节写回后端，正好冲掉刚做的退回/恢复。
    // opts.onlyClean=true 时（普通 AI 后端改文件）：若实例有未保存本地改动（dirty/saving），
    // 拒绝强刷覆盖并回 false，让调用方提示重载未生效而不是误弹"文件已更新"；若无本地改动则就地重载。
    // 返回 false 表示有活动实例没能换成新内容（画布上还是旧的，该实例已自己
    // 落下保存闸），调用方据此把提示改成告警而不是"已更新"。
    async reloadActiveLibreInstances(fileId, opts = {}) {
        const onlyClean = !!(opts && opts.onlyClean)
        const refs = this._libreRefs || {}
        let allOk = true
        for (const pane of ['left', 'right']) {
            const activeId = pane === 'left' ? this.activeFileIdLeft : this.activeFileIdRight
            if (String(activeId) !== String(fileId)) continue
            const inst = refs[pane + ':' + fileId]
            if (!inst || typeof inst.reloadFromBackend !== 'function') continue
            // 只刷「正在显示且确实绑着这份文件」的实例。预热备胎（PR#220）是同一个
            // LibreOfficeEditor 组件：空白备胎 file=null，setLibreSpareRef 压根不注册，
            // 正常到不了这里；这条是硬判据，防止将来备胎/接力体换了记账方式后
            // 把重载打在没绑文件的实例上（那会"成功"，真文档纹丝不动）。
            if (!inst.file || String(inst.file.id) !== String(fileId)) continue
            if (onlyClean && (inst.dirty || inst.docDirty || inst.saving || inst._saving)) {
                allOk = false
                console.warn('[ProjectOverview] 活动实例存在未保存改动，跳过非强制重载(' + pane + ':' + fileId + ')')
                continue
            }
            try {
                const ok = await inst.reloadFromBackend()
                if (!ok) allOk = false
                console.log('[ProjectOverview] LibreOffice 活动实例就地重载(' + pane + ':' + fileId + '):', ok)
            } catch (e) {
                allOk = false
                console.warn('[ProjectOverview] LibreOffice 活动实例重载失败:', e)
            }
        }
        return allOk
    },

    // 正文 Cmd/Ctrl 点击统一预览；由用户在浮窗中明确选择分屏查看。
    // 例外：普通单击证据链接（meta.plainClick）且只有一个底稿时直接分屏打开（dev-board#1887）。
    onLibreOpenUrl(payload) {
      this.openDocumentLinkPreview(payload)
    },
    onLibreClose(executor) {
        // An inline pool editor unmount (tab close / LRU evict) emits its
        // executor — drop it from the registry by identity and re-sync the
        // active pointer, so closing a background instance can't clobber the
        // active one.
        const map = this.getLibreExecutorMap()
        if (executor) {
            for (const k of Object.keys(map)) {
                if (map[k] === executor) delete map[k]
            }
        }
        this.syncLibreExecutor()
        if (!this.libreOfficeActive) console.log('[ProjectOverview] LibreOffice editor closed — agent commands unavailable until reopened')
    },
}
