// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.util.LogSafe;
import com.checkba.model.entity.ProjectFile;
import com.checkba.service.LangText;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 编辑器桥接服务（后端 ↔ 前端嵌入式 LibreOffice 编辑器）
 *
 * 负责：
 * 1. 发送编辑器操作指令到前端（通过 SSE client_action）
 * 2. 管理请求 ID 与 CompletableFuture 的映射
 * 3. 接收前端执行结果并解锁等待的工具调用
 *
 * 工作流程：
 * 1. Agent 调用文档编辑工具 -> DocumentEditTools 调用 executeEditorCommand
 * 2. EditorBridgeService 生成 requestId，发送 SSE 事件，创建 CompletableFuture
 * 3. 前端执行操作后调用 /api/ai/agent/editor-result 返回结果（旧路由 /wps-result 保留别名）
 * 4. EditorResultController 调用 completeEditorAction 解锁 CompletableFuture
 * 5. executeEditorCommand 获取结果并返回给 DocumentEditTools
 *
 * 历史沿革：原名 WpsActionService（WPS WebOffice 时代）。SSE 出站事件曾处于双轨迁移期，
 * 每条指令按"新名在前、旧名在后"各发一份（editor_command + wps_command、doc_open_file +
 * wps_open_file 等），前端凭"先见新名"判定新后端并丢弃旧名去重。旧名已于 dev-board#816
 * 摘除（出站一律单名），入站的 /wps-result 路由别名仍在 EditorResultController 上保留。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class EditorBridgeService {

    private final SseEmitterService sseEmitterService;
    private final ObjectMapper objectMapper;
    private final com.checkba.service.telemetry.TelemetryService telemetryService;
    // 样式画像解析（dev-board#111）：字段注入、可缺席——构造器不动，手工 new 的测试与 EvalHarness 免改
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private StyleProfileResolver styleProfileResolver;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ProjectFileAccessService fileAccess;

    void setFileAccess(com.checkba.service.ProjectFileAccessService fileAccess) {
        this.fileAccess = fileAccess;
    }

    /**
     * The one gate for every editor command a tool sends (dev-board#2801): the open document may be a file the lawyer
     * keeps from the AI. Commands the app sends for the lawyer run without a tool context and are not stopped.
     */
    private String aiBlockedRefusal(Map<String, Object> params) {
        var context = com.checkba.service.ai.tools.ToolContextHolder.get();
        if (context == null) return null;
        String refusal = com.checkba.service.ProjectFileAccessService.aiRefusal(fileAccess, context.activeFileId());
        String target = params == null || params.get("fileId") == null ? "" : String.valueOf(params.get("fileId")).trim();
        if (refusal != null || target.isEmpty()) return refusal;
        try {
            return com.checkba.service.ProjectFileAccessService.aiRefusal(fileAccess, Long.valueOf(target));
        } catch (NumberFormatException notAnId) {
            return com.checkba.service.ProjectFileAccessService.noRecordNotice();
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AgentInboxService agentInboxService;

    /** 仅测试用：手工 new 的实例挂上解析器。 */
    void setStyleProfileResolver(StyleProfileResolver resolver) {
        this.styleProfileResolver = resolver;
    }

    /** 仅测试用：手工 new 的实例挂上收件箱服务以取当前轮次的 clientRequestId。 */
    void setAgentInboxService(AgentInboxService agentInboxService) {
        this.agentInboxService = agentInboxService;
    }

    /**
     * 画像不是 house-default 时转成 Map（随 doc_open_file / doc_open_file_sync 下发，前端编辑器
     * 就绪后追发 set_style_profile）；是 house-default 或画像为空时返回 null——worker 默认就是
     * house-default，不必白发一条。
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> nonHouseProfileMap(com.checkba.util.style.StyleProfile profile) {
        if (profile == null) return null;
        com.checkba.util.style.StyleProfile house = com.checkba.util.style.StyleProfiles.houseDefault();
        if (profile.root().equals(house.root())) return null;
        return com.checkba.util.style.StyleProfiles.mapper().convertValue(profile.root(), Map.class);
    }

    /** 该文件所在项目的画像（非 house-default 才返回 Map）；解析器缺席或解析失败一律 null。 */
    private Map<String, Object> styleProfileFor(ProjectFile file) {
        if (styleProfileResolver == null || file == null || file.getProjectId() == null) return null;
        try {
            return nonHouseProfileMap(styleProfileResolver.resolve(file.getProjectId(), null));
        } catch (Exception e) {
            log.warn("项目 {} 画像解析失败，打开文件不带画像: {}", file.getProjectId(), e.getMessage());
            return null;
        }
    }

    /**
     * 请求 ID -> 在等的那一轮。
     *
     * <p>连会话一起记：结果回传的鉴权键必须是「这个 requestId 是给哪个会话发的」，
     * 而不是调用方自己报的 conversationId。此前只存 future，控制器又只校验
     * payload 里客户端自报的会话（是他自己的会话就放行）——两把钥匙不是同一把，
     * 拿到别的会话的 requestId 就能把伪造内容作为工具结果塞进那一轮的 Agent 循环，
     * 而那个结果会被当成可信的文档内容驱动后续改文档动作。
     */
    private final ConcurrentHashMap<String, PendingAction> pendingRequests = new ConcurrentHashMap<>();

    // Version writes may start only while their original AI run is still live.
    private final ConcurrentHashMap<String, Object> versionRunTokens = new ConcurrentHashMap<>();

    public Object versionRunToken(String conversationId) {
        return conversationId == null ? null : versionRunTokens.get(conversationId);
    }

    public boolean claimVersionAction(String conversationId, Object token, Runnable claim) {
        if (token == null) return false;
        synchronized (token) {
            if (versionRunTokens.get(conversationId) != token) return false;
            claim.run();
            return true;
        }
    }

    private void retireVersionRun(String conversationId) {
        Object token = versionRunTokens.get(conversationId);
        if (token != null) synchronized (token) { versionRunTokens.remove(conversationId, token); }
    }

    /**
     * 一次在途的编辑器命令：它属于哪个会话，谁在等它，以及它归谁。
     *
     * <p>归属只能定一次（compareAndSet）：页面动手前先来认领，后端放弃等待时先作废。两边抢同一个状态，
     * 所以「后端已经放弃的指令」不可能再被执行，「页面已经开始的指令」也不会被说成没执行。
     * 不看任何一边的时钟。
     *
     * <p>holder：null = 还没人认领；DROPPED = 已作废；其余 = 认领方自带的凭证。凭证让两件事分得清：
     * 网络闪断后同一方重试认领（同一张凭证，照样放行），与另一方来认领（不放行，它说的「没执行」也不算数）。
     */
    private record PendingAction(String conversationId, CompletableFuture<EditorActionResult> future,
                                 java.util.concurrent.atomic.AtomicReference<String> holder) {
        PendingAction(String conversationId, CompletableFuture<EditorActionResult> future) {
            this(conversationId, future, new java.util.concurrent.atomic.AtomicReference<>());
        }
        boolean drop() { return holder.compareAndSet(null, DROPPED); }
        boolean heldBy(String token) { return token != null && !DROPPED.equals(token) && token.equals(holder.get()); }
        boolean take(String token) { return token != null && !DROPPED.equals(token) && (holder.compareAndSet(null, token) || heldBy(token)); }
    }

    private static final String DROPPED = "";

    /**
     * 页面执行一条编辑器命令之前来认领。false = 不许执行：后端已经不等它了、它已经被认领过
     * （同一条指令补发两次）、不属于这段对话，或后端重启过。没带凭证的认领只能成功一次。
     */
    public boolean claimEditorAction(String requestId, String conversationId) {
        return claimEditorAction(requestId, conversationId, java.util.UUID.randomUUID().toString());
    }

    /** 带凭证的认领：同一张凭证重试是同一次认领（前一次的回答在路上丢了），仍然放行。 */
    public boolean claimEditorAction(String requestId, String conversationId, String claimToken) {
        PendingAction pending = requestId == null ? null : pendingRequests.get(requestId);
        boolean mayRun = pending != null && pending.conversationId().equals(conversationId)
                && !pending.future().isDone() && pending.take(claimToken);
        if (!mayRun) log.info("Editor command not handed out: requestId={}, known={}", LogSafe.chars(requestId), pending != null);
        return mayRun;
    }

    /** 没有页面连着多久以后，不再等一条还没人认领的命令（心跳 15 秒一次，断线重连远快于此）。 */
    static long UNCLAIMED_OFFLINE_MS = 15_000;

    /** 撤销的暂停与收尾两步没有页面接手多久就收手：用户在等着，文件此刻也还没动。 */
    static long UNCLAIMED_RESTORE_MS = 10_000;

    /** 页面执行前不来认领的动作：它有自己的恢复流程，后端没有依据说「没执行」。 */
    private static final java.util.Set<String> NEVER_CLAIMED = java.util.Set.of("project_version_action");

    private boolean mayWithdraw(PendingAction pending, String action) {
        return !NEVER_CLAIMED.contains(String.valueOf(action))
                && sseEmitterService.claimsEditorCommands(pending.conversationId());
    }

    /** 后端确知这条命令没有执行。 */
    private static final class NotExecutedException extends Exception {
        NotExecutedException() { super(null, null, false, false); }
    }

    private EditorActionResult awaitResult(PendingAction pending, String action, Object params, int timeoutSeconds)
            throws Exception {
        long started = System.nanoTime(), deadline = started + TimeUnit.SECONDS.toNanos(timeoutSeconds), offlineSince = -1;
        // reload 不在内：文件已经写回，编辑器晚一点载入也比不载入好
        boolean quick = "doc_checkpoint_restore".equals(action)
                && !(params instanceof Map<?, ?> p && "reload".equals(p.get("phase")));
        while (true) {
            long left = deadline - System.nanoTime();
            try {
                return pending.future().get(Math.max(0, Math.min(left, TimeUnit.SECONDS.toNanos(1))), TimeUnit.NANOSECONDS);
            } catch (TimeoutException tick) {
                long now = System.nanoTime();
                boolean expired = now >= deadline;
                if (mayWithdraw(pending, action)) {
                    if (sseEmitterService.isConnected(pending.conversationId())) offlineSince = -1;
                    else if (offlineSince < 0) offlineSince = now;
                    boolean giveUp = expired
                            || quick && now - started >= TimeUnit.MILLISECONDS.toNanos(UNCLAIMED_RESTORE_MS)
                            || offlineSince >= 0 && now - offlineSince >= TimeUnit.MILLISECONDS.toNanos(UNCLAIMED_OFFLINE_MS);
                    if (giveUp && pending.drop()) throw new NotExecutedException();
                }
                if (expired) throw tick;
            }
        }
    }
    
    // 当前活跃的 conversationId（由 AgentOrchestrator 设置）
    private final ThreadLocal<String> currentConversationId = new ThreadLocal<>();

    // ConversationID -> IsStreaming Mode
    private final ConcurrentHashMap<String, Boolean> streamingModes = new ConcurrentHashMap<>();
    
    // 编辑器操作超时时间（秒）——默认值，交互类命令用
    private static final int EDITOR_ACTION_TIMEOUT = 30;

    /**
     * 按 action 分级的超时（秒，dev-board#108）。整文档装载/导出与全文批量改稿远超 30s
     * （150 页实测 find_replace 150 命中 20s+、apply_house_style 30s+），而 worker 不会因为
     * 后端放弃等待就停下——超时后模型被告知失败可能重发一次，造成双改。
     * 与前端 libreofficeExecutorClient.js / zetaOfficeRelay.js 的 ACTION_BUDGET_MS 三处同表。
     */
    static final Map<String, Integer> ACTION_TIMEOUT_SECONDS = Map.ofEntries(
            Map.entry("doc_open_file_sync", 180),
            Map.entry("find_replace", 120),
            Map.entry("apply_house_style", 120),
            Map.entry("resolve_all_revisions", 120),
            Map.entry("resolve_revisions", 120),
            Map.entry("insert_table", 120),
            Map.entry("stream_insert", 120),
            Map.entry("stream_flush", 120),
            Map.entry("apply_style_profile", 120),
            // 表格批量替换（dev-board#804）：一次调用要扫到 20000 格、逐格落笔，
            // 与 find_replace 同量级预算。
            Map.entry("sheet_find_replace", 120),
            Map.entry("export_document", 180),
            // 原生「导出为 PDF」入口转宿主导出（dev-board#886），与 export_document 同量级。
            Map.entry("export_pdf", 180),
            Map.entry("build_merge_draft", 180),
            Map.entry("resolve_merge_mechanics", 180),
            Map.entry("build_comparison_document", 180),
            // 宿主动作（agentClientActions.handleCompareDocxFiles）：取两份字节 + 隐藏引擎原生比较 + 导出 + 落盘，
            // 比 build_comparison_document 多读写两段，给 240 秒；三处同表。
            Map.entry("compare_docx_files", 240),
            // 整段插入类（dev-board#464）：一份十几页的报告经修订逐行落字远超 30s，
            // worker 那边照旧写完，后端却已经放弃等待。
            Map.entry("insert_at_cursor", 120),
            Map.entry("insert_under_heading", 120),
            Map.entry("replace_selection", 120),
            Map.entry("modify_paragraph", 120),
            Map.entry("replace_at_position", 120),
            // ===== 读取类（dev-board#729 ③）=====
            // 本机 telemetry 实测：219 次桥调用里 12 次超时、共空等 362 秒；后端日志 86 次超时
            // 里 79 次是读取类（find_text_locations 41、get_document_text 15 居前）。
            // 读取类此前全部吃 30 秒默认值，而 doc_open_file 是 fire-and-forget——
            // 模型「打开文档 → 立刻读」时，那条读命令正撞在文档装载中（doc_open_file_sync 自己
            // 就给了 180 秒），30 秒必然不够。超时的代价还不止那 30 秒：模型拿到失败会再读一次，
            // 又是一整个 LLM 往返（本机中位 80 秒）。读取类没有副作用，等久一点没有任何风险，
            // 与写入类同档 120 秒。
            Map.entry("get_document_text", 120),
            Map.entry("find_text_locations", 120),
            Map.entry("get_paragraph", 120),
            Map.entry("get_outline", 120),
            Map.entry("get_clauses", 120),
            Map.entry("get_cursor_context", 120),
            Map.entry("get_selection", 120),
            Map.entry("get_formatting", 120),
            Map.entry("get_bookmark_context", 120),
            Map.entry("list_revisions", 120),
            Map.entry("list_comments", 120),
            Map.entry("table_read", 120),
            Map.entry("debug_revisions", 120),
            Map.entry("sheet_get_overview", 120),
            Map.entry("sheet_read_range", 120),
            Map.entry("sheet_search", 120),
            Map.entry("sheet_get_comments", 120),
            Map.entry("slide_get_overview", 120),
            Map.entry("slide_get_page", 120),
            Map.entry("slide_read_notes", 120),
            Map.entry("slide_table_read", 120),
            // ===== sheet_/slide_ 写入类（dev-board#806，审计 B-17）=====
            // 上一批（dev-board#729 ③）只把这两族的读取类抬进了表，写入类一条没进、全部吊在
            // 30 秒默认值上：sheet_write_cells 一次最多两千格、sheet_add_pivot_table 要先建缓存
            // 再建表、slide_add_page 插入前拍全篇标题快照、插入后逐页核对补回——
            // 没有一个是「瞬时交互」。而写入类比读取类危险得多：读取超时只是白等一轮，
            // 写入超时会让模型拿到「失败」重发一次、内容写两遍，
            // 且去重闸 BULK_INSERT_TEXT_PARAM 只覆盖四个 doc_ 插入 action，这两族完全不在闸内。
            // 立的规矩是**整族登记**而不是挑几个——挑着登记必然重演 B-17：
            // 漏一条不报错，只在真机上偶发双写。只挪光标的 sheet_select_range / slide_goto
            // 留在默认值上，由 EditorBridgeSheetSlideTimeoutTest 的白名单守着。
            Map.entry("sheet_write_cells", 120),
            Map.entry("sheet_format_cells", 120),
            Map.entry("sheet_set_borders", 120),
            Map.entry("sheet_edit_rows_cols", 120),
            Map.entry("sheet_merge_cells", 120),
            Map.entry("sheet_sort_range", 120),
            Map.entry("sheet_manage_sheets", 120),
            Map.entry("sheet_freeze_panes", 120),
            Map.entry("sheet_set_row_col", 120),
            Map.entry("sheet_set_autofilter", 120),
            Map.entry("sheet_conditional_format", 120),
            Map.entry("sheet_add_comment", 120),
            Map.entry("sheet_delete_comment", 120),
            Map.entry("sheet_set_data_validation", 120),
            Map.entry("sheet_add_chart", 120),
            Map.entry("sheet_add_image", 120),
            Map.entry("sheet_define_name", 120),
            Map.entry("sheet_protect_sheet", 120),
            Map.entry("sheet_group_rows_cols", 120),
            Map.entry("sheet_add_pivot_table", 120),
            Map.entry("slide_add_image", 120),
            Map.entry("slide_add_chart", 120),
            Map.entry("slide_format_chart", 120),
            Map.entry("slide_set_transition", 120),
            Map.entry("slide_add_page", 120),
            Map.entry("slide_delete_page", 120),
            Map.entry("slide_move_page", 120),
            Map.entry("slide_set_layout", 120),
            Map.entry("slide_add_text_box", 120),
            Map.entry("slide_set_shape_text", 120),
            Map.entry("slide_format_text", 120),
            Map.entry("slide_format_shape", 120),
            Map.entry("slide_add_shape", 120),
            Map.entry("slide_delete_shape", 120),
            Map.entry("slide_set_shape_geometry", 120),
            Map.entry("slide_replace_text", 120),
            Map.entry("slide_add_table", 120),
            Map.entry("slide_table_set_cell", 120),
            Map.entry("slide_table_set_style", 120),
            Map.entry("slide_set_hyperlink", 120),
            Map.entry("slide_write_notes", 120));

    /**
     * 超时回执（dev-board#464）。「后端不再等」不等于「没执行」——worker 打不断，
     * 超时那一刻内容很可能已经落进文档。旧文案（"操作超时。请确保编辑器已打开并可用。"）
     * 被模型读成失败，原样重发一次，用户看到同一份长报告以修订插了两遍。
     */
    static final String TIMEOUT_RESULT_JSON = "{\"error\": \"操作超时：编辑器可能仍在执行该命令，"
            + "内容可能已写入。不要重发同一命令，也不要立刻整篇读回确认——读取命令在同一个编辑器上排队，"
            + "十有八九跟着一起超时（连锁超时，白烧一整轮）。把「这一步结果未知」如实告诉用户，"
            + "由用户在编辑器里看一眼。\", \"code\": \"EDITOR_RESULT_TIMEOUT\", \"outcomeUnknown\": true, \"retryable\": false}";

    /** 命令从没交到编辑器手里：后端已把它作废，页面再收到也不会执行。界面据这个码数「没有写入」的处数。 */
    public static final String EDITOR_NOT_EXECUTED_CODE = "EDITOR_NOT_EXECUTED";

    static String notExecutedResultJson(String reason) {
        return new ObjectMapper().createObjectNode()
                .put("error", (reason == null || reason.isBlank() ? "" : reason.trim() + " ") + LangText.of(
                        "这一步没有写入文档，这条命令已经作废，不会再执行。可以重做同一步。"
                                + "如果最后仍没有做成，必须如实告诉用户这一处没有写入，不要说成已经改好。",
                        "This step was not written to the document, and the command has been withdrawn and will not run later. "
                                + "You may redo the same step. If it still does not succeed, you must tell the user plainly "
                                + "that this change was not written; do not say it was made."))
                .put("code", EDITOR_NOT_EXECUTED_CODE).put("retryable", true).toString();
    }

    static String notExecutedResultJson() {
        return notExecutedResultJson(null);
    }

    /** 用户停止时还没人认领的命令：同样确知没有写入，但不该接着重做。 */
    static String cancelledNotExecutedResultJson() {
        return "{\"error\": \"" + LangText.of(
                "用户已停止本轮生成。这一步没有写入文档，也不会再执行。",
                "The user stopped this run. This step was not written to the document and will not run later.")
                + "\", \"code\": \"" + EDITOR_NOT_EXECUTED_CODE + "\", \"retryable\": false}";
    }

    /**
     * 本轮（run）内已下发过的整段插入：conversationId -> 指纹集合。
     * {@link #clearForNewRun} 在每条新用户消息开始时清空。
     */
    private final ConcurrentHashMap<String, java.util.Set<String>> dispatchedBulkInserts = new ConcurrentHashMap<>();

    /** 会话当前在编辑的文档（去重闸的作用域）：同一段条款插进两份不同合同不算重复。 */
    private final ConcurrentHashMap<String, String> activeDocKeys = new ConcurrentHashMap<>();

    /** 进闸的插入类 action -> 承载正文的参数名。与 ACTION_TIMEOUT_SECONDS 里那四条同一批。 */
    private static final Map<String, String> BULK_INSERT_TEXT_PARAM = Map.of(
            "insert_at_cursor", "text",
            "insert_under_heading", "content",
            "replace_selection", "text",
            "modify_paragraph", "newText");

    /** 短于此长度不进闸：逐条补编号、逐格填表这类重复短插入是正常操作。 */
    static final int BULK_INSERT_MIN_CHARS = 200;

    static int timeoutSecondsFor(String action) {
        // Host-level save/reload handshake, not a worker/relay action.
        if ("doc_checkpoint_restore".equals(action) || "project_version_action".equals(action)) return 180;
        if (action == null) return EDITOR_ACTION_TIMEOUT; // Map.of 对 null 键抛 NPE
        return ACTION_TIMEOUT_SECONDS.getOrDefault(action, EDITOR_ACTION_TIMEOUT);
    }

    /** 记住这个会话此刻在编辑哪份文档（去重闸的作用域键）。 */
    void noteActiveDocument(String conversationId, Object fileId) {
        if (conversationId == null || fileId == null) return;
        activeDocKeys.put(conversationId, String.valueOf(fileId));
    }

    /** 新一轮（新用户消息）开始：清空本轮的整段插入登记、生成物登记与「等组件」标记。 */
    public void clearForNewRun(String conversationId) {
        if (conversationId == null) return;
        retireVersionRun(conversationId);
        versionRunTokens.put(conversationId, new Object());
        dispatchedBulkInserts.remove(conversationId);
        writeMarks.remove(conversationId);
        streamReceipts.remove(conversationId);
        generatedThisRun.remove(conversationId);
        componentWaits.remove(conversationId);
        ocrRouteWaits.remove(conversationId);
        ocrConsentWaits.remove(conversationId);
        untrackedEdits.clearForNewRun(conversationId);
    }

    /** 留不下修订痕迹时律师的答复（dev-board#2839）。 */
    private final UntrackedEdits untrackedEdits = new UntrackedEdits();

    /** 刚才那一步因为留不下修订而没写：要问律师的问题，读后即清；没有则 null。 */
    AskUserQuestion takeUntrackedQuestion(String conversationId) {
        return untrackedEdits.takeQuestion(conversationId);
    }

    /** 本轮消息若是对上面那个问题的答复，记住选择并返回写给模型的现状；否则 null。要排在 {@link #clearForNewRun} 之后。 */
    String applyUntrackedAnswer(String conversationId, String message) {
        return untrackedEdits.applyAnswer(conversationId, message);
    }

    /**
     * 轮次终态收尾（dev-board#1270 [A-2 / P2-1]）：释放可能残留的挂起编辑器请求，
     * 并回收会话级临时状态（{@code activeDocKeys} / {@code streamingModes} / {@code streamWroteContent}
     * 与本轮去重登记），避免长期运行后按 conversationId 无限累积。
     */
    public void cleanupAfterRun(String conversationId) {
        if (conversationId == null) return;
        cancelPendingActions(conversationId);
        clearForNewRun(conversationId);
        retireVersionRun(conversationId);
        activeDocKeys.remove(conversationId);
        streamingModes.remove(conversationId);
        streamWroteContent.remove(conversationId);
    }

    // ==================== 本轮生成物登记（dev-board#1017） ====================

    /**
     * 本轮（run）内已经新建过的文档：conversationId -> (目标键 -> fileId)。
     * {@link #clearForNewRun} 在每条新用户消息开始时清空，作用域与整段插入去重闸完全一致。
     *
     * <p>病灶：编辑器还没就绪时模型拿到失败，转头改用 write_docx / doc_start_stream 再生成一份，
     * 新建走 ConflictPolicy.RENAME 自动加「 (n)」——每重试一次项目里就多一份同名文档，
     * 一轮下来四份。这里让「同一轮、同一目标」的第二次新建直接拿回第一次那份。
     * 跨轮（用户说「重新生成」）仍然新建：那是用户明确要的新一份。
     */
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, Generated>> generatedThisRun =
            new ConcurrentHashMap<>();

    /**
     * 一条登记：fileId，以及 write_docx 写进去的整篇 Markdown 与样式画像参数。
     * markdown 为 null = 这份不是 write_docx 渲染出来的（doc_start_stream 开在编辑器里、pdf_to_word），
     * write_docx 不能拿 Markdown 整篇重写它。
     */
    public record Generated(Long fileId, String markdown, String styleProfileJson) {}

    /** 新建一份 docx 的目标键：目标文件夹 + 文件名（大小写不敏感，缺 .docx 补上）。 */
    public static String newDocxKey(Long parentId, String fileName) {
        String name = fileName == null ? "" : fileName.trim().toLowerCase(java.util.Locale.ROOT);
        if (!name.endsWith(".docx")) name = name + ".docx";
        return "docx|" + (parentId == null || parentId <= 0 ? "root" : parentId) + "|" + name;
    }

    /** pdf_to_word 的目标键：源 PDF + 目标文件夹。 */
    public static String pdfToWordKey(Long sourceFileId, Long parentId) {
        return "pdf2docx|" + sourceFileId + "|" + (parentId == null || parentId <= 0 ? "root" : parentId);
    }

    /** 本轮这个目标已经生成过的 fileId；没有（或拿不到当前会话）返回 null。 */
    public Long generatedInRun(String key) {
        Generated g = generatedEntry(key);
        return g == null ? null : g.fileId();
    }

    /** 本轮这个目标的完整登记；没有（或拿不到当前会话）返回 null。 */
    public Generated generatedEntry(String key) {
        String conversationId = currentConversationId.get();
        if (conversationId == null || key == null) return null;
        java.util.Map<String, Generated> seen = generatedThisRun.get(conversationId);
        return seen == null ? null : seen.get(key);
    }

    /** 登记本轮新建成功的文档。只在真的建成（且对流式写入而言：真的打开了）之后调。 */
    public void noteGenerated(String key, Long fileId) {
        noteGeneratedDocx(key, fileId, null, null);
    }

    /** write_docx 的登记：连同这份文档当前的整篇 Markdown，供同轮重写比对与 append 续写。 */
    public void noteGeneratedDocx(String key, Long fileId, String markdown, String styleProfileJson) {
        String conversationId = currentConversationId.get();
        if (conversationId == null || key == null || fileId == null) return;
        generatedThisRun.computeIfAbsent(conversationId, k -> new ConcurrentHashMap<>())
                .put(key, new Generated(fileId, markdown, styleProfileJson));
    }

    /** 登记指向的文件已经不在了（用户这一轮里删了它）：撤掉，让下一次照常新建。 */
    public void forgetGenerated(String key) {
        String conversationId = currentConversationId.get();
        if (conversationId == null || key == null) return;
        java.util.Map<String, Generated> seen = generatedThisRun.get(conversationId);
        if (seen != null) seen.remove(key);
    }

    /** 给模型的复用说明：本轮已生成过，直接用那一份，不再新建。 */
    public static String reusedGeneratedMessage(String fileName, Long fileId) {
        return LangText.of(
                "本轮已生成过这份文档『" + fileName + "』（文件 ID: " + fileId + "），直接复用它，没有再新建一份。"
                        + "要改内容就对这份文档用 doc_* 编辑工具；编辑器还在加载时等它就绪后重试同一步。",
                "This document \"" + fileName + "\" (file ID: " + fileId + ") was already generated in this run, "
                        + "so it is reused and no new copy was created. Edit it with the doc_* tools; "
                        + "if the editor is still loading, wait for it and retry the same step.");
    }

    // ==================== 等待组件（dev-board#1016） ====================

    /**
     * 本轮已发出 component_required、正在等用户下载组件的会话。
     * 编排器在每个工具执行完之后 {@link #consumeComponentWait} 一次：命中即本轮以「等待组件」收尾，
     * 不再把控制权交回模型——否则模型拿到「已请用户下载」之后会自己找别的路
     * （结构级转换、write_docx、doc_start_stream……）把同一件事再做一遍。
     */
    private final java.util.Set<String> componentWaits = ConcurrentHashMap.newKeySet();

    /** 这个会话刚刚请用户下载了组件吗？读后即清。 */
    public boolean consumeComponentWait(String conversationId) {
        return conversationId != null && componentWaits.remove(conversationId);
    }

    /**
     * 本轮重复整段插入的确定性去重闸（dev-board#464）。
     *
     * <p>提示词层面拦不住：超时被 ToolRegistry 归类成失败、编排器还在末位追一句
     * "the operation did NOT take effect"，模型于是原样重发，而 worker 早已把第一份写完——
     * 用户看到同一份长报告以修订插了两遍。这里照 {@code AgentOrchestrator} 拦 doc_open_file
     * 的先例在分发层直接拦下，不再指望模型自觉。
     *
     * <p>命中条件收得很紧，只挡真正的重复：同一会话、同一轮、同一文档、同一 action，
     * 且**整组参数逐字节相同**（换标题、换段落号、换内容都算另一处插入），正文长度还要
     * 达到 {@link #BULK_INSERT_MIN_CHARS}。
     *
     * @return 命中返回给模型的结构化错误；不命中返回 null，并把这次登记下来。
     */
    String duplicateInsertRejection(String conversationId, String action, Map<String, Object> params) {
        String fingerprint = bulkInsertFingerprint(conversationId, action, params);
        if (fingerprint == null) return null;

        boolean fresh = dispatchedBulkInserts
                .computeIfAbsent(conversationId, k -> java.util.concurrent.ConcurrentHashMap.newKeySet())
                .add(fingerprint);
        if (fresh) return null;

        log.warn("拦下本轮重复整段插入: action={}, conversationId={}", action, conversationId);
        return "{\"error\": \"相同内容本轮已插入过（" + action + "），不要重复插入。"
                + "若上一次调用返回超时，内容很可能已经写入文档——"
                + "请先用 doc_get_document_text(startParagraph=…, maxParagraphs=…) 读回确认，确认没写入再重试。\"}";
    }

    /**
     * 编辑器**明确报错**（不是超时）时把这次登记撤掉：那一次确实没写进文档，
     * 模型换个参数或等编辑器就绪后重试同一段内容不该被闸拦。超时不走这里——
     * 超时的结局未知，宁可挡住重发。
     */
    private void forgetBulkInsert(String conversationId, String action, Map<String, Object> params) {
        String fingerprint = bulkInsertFingerprint(conversationId, action, params);
        if (fingerprint == null) return;
        java.util.Set<String> seen = dispatchedBulkInserts.get(conversationId);
        if (seen != null) seen.remove(fingerprint);
    }

    /** 进闸的整段插入指纹（文档 + action + 整组参数）；不该进闸时返回 null。 */
    private String bulkInsertFingerprint(String conversationId, String action, Map<String, Object> params) {
        if (conversationId == null || action == null || params == null) return null;
        String textParam = BULK_INSERT_TEXT_PARAM.get(action);
        if (textParam == null) return null;
        Object text = params.get(textParam);
        if (!(text instanceof String body) || body.length() < BULK_INSERT_MIN_CHARS) return null;
        return sha256(activeDocKeys.getOrDefault(conversationId, "-")
                + "|" + action + "|" + new java.util.TreeMap<>(params));
    }

    private static String sha256(String s) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e); // JDK 保证有
        }
    }

    /**
     * 设置当前会话 ID（由 AgentOrchestrator 在执行工具前调用）
     */
    public void setCurrentConversationId(String conversationId) {
        currentConversationId.set(conversationId);
    }

    /**
     * 获取当前会话 ID
     */
    public String getCurrentConversationId() {
        return currentConversationId.get();
    }

    /**
     * 清除当前会话 ID。
     * 流式回调运行在可复用的线程池线程上，用完必须清理，否则残留的 conversationId
     * 会在该线程被复用于其它会话时被读到，导致编辑器指令发往错误的会话。
     */
    public void clearCurrentConversationId() {
        currentConversationId.remove();
    }

    /**
     * 本轮流式写入到底有没有往文档里送出过正文（dev-board#465）。
     *
     * <p>「AI 说写好了、文档一片空白、全程无报错」有一半出在这里：模型把正文包进
     * {@code <artifact>}/{@code <process>} 之类协议标签（AgentStreamHandler 的
     * HIDDEN_CONTENT_TAGS 会整段吞掉），或者压根没输出文档正文，doc_stream_data 就只剩
     * 标签之间漏出来的空白——前端照样点亮「正在向文档流式写入内容…」，收尾照样报 finished。
     * 这个标记让编排器在流结束时能判定「一个字都没送出去」，把它当失败讲出来。
     */
    private final ConcurrentHashMap<String, Boolean> streamWroteContent = new ConcurrentHashMap<>();

    public void setStreamingMode(String conversationId, boolean enabled) {
        if (enabled) {
            streamingModes.put(conversationId, true);
            expectWrite(conversationId, "stream");
            // 开启流式即重置本轮的「送出过正文」标记
            streamWroteContent.remove(conversationId);
        } else {
            streamingModes.remove(conversationId);
        }
    }

    public boolean isStreamingMode(String conversationId) {
        return streamingModes.getOrDefault(conversationId, false);
    }

    /** 记一笔「这个 token 里有非空白正文」；空白/空串不算（标签之间漏出来的换行不能算写过）。 */
    public void noteStreamContent(String conversationId, String token) {
        if (conversationId == null || token == null || token.isBlank()) return;
        streamWroteContent.put(conversationId, true);
    }

    /** 本轮流式写入是否送出过非空白正文。 */
    public boolean hasStreamedContent(String conversationId) {
        return streamWroteContent.getOrDefault(conversationId, false);
    }

    // ==================== 写入回执的编辑代次（dev-board#2262） ====================

    /**
     * The turn's last editor write as the editor reported it: the loaded document's session and its edit generation
     * right after the write. Null session/generation = unknown (old editor, failed or unanswered command, a stream
     * whose flush receipt has not arrived). token = the request that may still fill it in; a later request replaces it.
     */
    public record WriteMark(String token, String editSession, Long editGen) {
        public boolean known() { return editSession != null && editGen != null; }
    }

    /** Receipt keys the editor adds to every AI command result; kept out of the tool output the model reads. */
    static final String EDIT_SESSION = "editSession", EDIT_GEN = "editGen";

    private final ConcurrentHashMap<String, WriteMark> writeMarks = new ConcurrentHashMap<>();

    /** The turn's last write receipt, or null when this turn sent nothing to the editor. */
    public WriteMark lastWriteMark(String conversationId) {
        return conversationId == null ? null : writeMarks.get(conversationId);
    }

    /** A known receipt, or one still awaited (the flush receipt), could still prove a save; unknown-and-settled cannot. */
    public boolean mayStillProveWrite(String conversationId) {
        WriteMark mark = lastWriteMark(conversationId);
        return mark != null && (mark.known() || pendingRequests.containsKey(mark.token()));
    }

    private void expectWrite(String conversationId, String token) {
        if (conversationId != null) writeMarks.put(conversationId, new WriteMark(token, null, null));
    }

    /** Fill in the mark only if no later command or stream replaced it (a late answer never wins). */
    private void noteWriteReceipt(String conversationId, String token, boolean success, Object data) {
        if (conversationId == null) return;
        WriteMark mark = success ? markOf(token, data) : new WriteMark(token, null, null);
        writeMarks.computeIfPresent(conversationId, (id, current) -> token.equals(current.token()) ? mark : current);
    }

    static WriteMark markOf(String token, Object data) {
        if (data instanceof Map<?, ?> map && map.get(EDIT_SESSION) instanceof String session
                && !session.isBlank() && session.length() <= 128 && map.get(EDIT_GEN) instanceof Number gen
                && gen.doubleValue() >= 0 && gen.doubleValue() == gen.longValue()) {
            return new WriteMark(token, session, gen.longValue());
        }
        return new WriteMark(token, null, null);
    }

    /** How long the stream-end flush receipt is awaited: the page's own flush budget (10 s) plus margin (dev-board#2407). */
    static long STREAM_END_RECEIPT_TIMEOUT_MS = 12_000;

    /**
     * doc_stream_end: register the editor's flush receipt (it answers on /editor-result with this id once the tail
     * is written). Until then the turn's last write is unknown. Nothing waits on it; a run's end cancels it.
     */
    public String expectStreamEndReceipt(String conversationId) {
        String receiptId = UUID.randomUUID().toString();
        CompletableFuture<EditorActionResult> future = new CompletableFuture<>();
        expectWrite(conversationId, receiptId);
        pendingRequests.put(receiptId, new PendingAction(conversationId, future));
        future.whenComplete((result, error) -> {
            pendingRequests.remove(receiptId);
            if (result != null) noteWriteReceipt(conversationId, receiptId, result.isSuccess(), result.getData());
        });
        // dev-board#2407: a page that never answers (an older page, a lost request) must not hold the summary's save
        // wait for its full length. The page waits at most 10 s for its own flush, then answers.
        future.orTimeout(STREAM_END_RECEIPT_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        streamReceipts.computeIfAbsent(conversationId, k -> new java.util.concurrent.CopyOnWriteArrayList<>())
                .add(future.handle((result, error) -> {
                    if (result != null) {
                        // 旧编辑器给不出版本号时也回失败，但没有 error：那不算没写完整
                        return result.isSuccess() || result.getError() == null || result.getError().isBlank()
                                ? StreamWrite.WRITTEN : StreamWrite.INCOMPLETE;
                    }
                    return error instanceof TimeoutException && sseEmitterService.claimsEditorCommands(conversationId)
                            ? StreamWrite.UNKNOWN : StreamWrite.WRITTEN;
                }));
        return receiptId;
    }

    /** 逐字写进文档的正文最后怎么样了，按严重程度从轻到重排。 */
    public enum StreamWrite { WRITTEN, UNKNOWN, INCOMPLETE }

    private final ConcurrentHashMap<String, List<CompletableFuture<StreamWrite>>> streamReceipts = new ConcurrentHashMap<>();

    /** 本轮各次逐字写入里最差的结果；页面的回执还没到就等它（最多 {@link #STREAM_END_RECEIPT_TIMEOUT_MS}）。 */
    public StreamWrite streamWriteOutcome(String conversationId) {
        StreamWrite worst = StreamWrite.WRITTEN;
        for (CompletableFuture<StreamWrite> receipt : streamReceipts.getOrDefault(conversationId, List.of())) {
            StreamWrite one = receipt.join();
            if (one.compareTo(worst) > 0) worst = one;
        }
        return worst;
    }

    /**
     * 发送打开文件的 SSE 事件到前端
     * 这是一个单向操作，不需要等待结果
     */
    public void sendOpenFileAction(ProjectFile file) {
        String conversationId = currentConversationId.get();
        if (conversationId == null) {
            log.warn("No conversation ID set, cannot send open file action");
            return;
        }

        try {
            Map<String, Object> fields = new java.util.HashMap<>();
            fields.put("fileId", file.getId());
            attachEditorIdentity(fields, conversationId, false);
            fields.put("fileName", file.getName());
            fields.put("fileType", file.getFileType());
            fields.put("wpsFileId", file.getWpsFileId() != null ? file.getWpsFileId() : "");
            fields.put("trackRevisions", true);
            fields.put("userName", com.checkba.brand.BrandConfig.get().text("ids.documentAiAuthor"));
            // 项目有模板画像时随打开指令带下去（只在非 house-default 时），前端在该文件的编辑器
            // 就绪后追发 set_style_profile——worker 是按文档实例起的，画像必须打在打开后的那个
            // worker 上，不能在这里直接发 editor_command（会落到上一份文档或"编辑器未就绪"）。
            Map<String, Object> profile = styleProfileFor(file);
            if (profile != null) fields.put("styleProfile", profile);
            noteActiveDocument(conversationId, file.getId());
            sendClientAction("doc_open_file", conversationId, fields);
            log.info("Sent doc_open_file action for file: {} (id={}, styleProfile={})", LogSafe.chars(file.getName()), file.getId(), profile != null);

        } catch (Exception e) {
            log.error("Failed to send open file action", e);
        }
    }

    /**
     * 发送重新加载文件的 SSE 事件到前端
     * 用于在后端修改文件后通知前端编辑器刷新
     */
    public void sendReloadFileAction(ProjectFile file) {
        String conversationId = currentConversationId.get();
        if (conversationId == null) {
            log.warn("No conversation ID set, cannot send reload file action");
            return;
        }

        try {
            Map<String, Object> fields = Map.of(
                    "fileId", file.getId(),
                    "fileName", file.getName(),
                    "fileType", file.getFileType(),
                    "wpsFileId", file.getWpsFileId() != null ? file.getWpsFileId() : ""
            );
            sendClientAction("doc_reload_file", conversationId, fields);
            log.info("Sent doc_reload_file action for file: {} (id={})", LogSafe.chars(file.getName()), file.getId());

        } catch (Exception e) {
            log.error("Failed to send reload file action", e);
        }
    }

    /**
     * 通知前端重载纯文本标签（text_write_file / text_find_replace 后端直改之后）。
     * 单向、单名（dev-board#37 新增，没有 wps_* 时代的旧名要背）；前端只对
     * 「该文件正开着的文本标签」就地重载，没开着就什么都不做。
     */
    public void sendTextReloadFileAction(ProjectFile file) {
        String conversationId = currentConversationId.get();
        if (conversationId == null) {
            log.warn("No conversation ID set, cannot send text reload file action");
            return;
        }
        try {
            String payload = objectMapper.writeValueAsString(Map.of(
                    "action", "text_reload_file",
                    "fileId", file.getId(),
                    "fileName", file.getName()
            ));
            sseEmitterService.send(conversationId, "client_action", payload);
            log.info("Sent text_reload_file action for file: {} (id={})", LogSafe.chars(file.getName()), file.getId());
        } catch (Exception e) {
            log.error("Failed to send text reload file action", e);
        }
    }

    /**
     * 单名 client_action：显式指定会话，不依赖 ThreadLocal 的当前会话——
     * 插件后台任务跑在自己的线程池上，这里拿不到 currentConversationId。
     * 载荷 = fields + {action}。
     */
    public void sendClientAction(String action, String conversationId, Map<String, Object> fields) {
        if (action == null || conversationId == null) return;
        try {
            java.util.Map<String, Object> payloadMap = new java.util.HashMap<>(fields != null ? fields : Map.of());
            payloadMap.put("action", action);
            sseEmitterService.send(conversationId, "client_action", objectMapper.writeValueAsString(payloadMap));
        } catch (Exception e) {
            log.warn("Failed to send client_action {} to {}: {}", action, conversationId, e.getMessage());
        }
    }

    // Identity comes from the executing tool, never from a model-supplied parameter.
    private void attachEditorIdentity(Map<String, Object> payload, String conversationId, boolean includeTarget) {
        payload.put("conversationId", conversationId);
        var context = com.checkba.service.ai.tools.ToolContextHolder.get();
        if (context == null || !conversationId.equals(context.conversationId())) return;
        if (context.runId() != null) payload.put("editorRunId", context.runId());
        if (includeTarget && context.activeFileId() != null) payload.put("targetFileId", context.activeFileId());
    }

    /**
     * 发送刷新文件树的 SSE 事件到前端
     */
    public void sendRefreshFilesAction() {
        String conversationId = currentConversationId.get();
        if (conversationId == null) {
            log.warn("No conversation ID set, cannot send refresh files action");
            return;
        }

        try {
            String payload = objectMapper.writeValueAsString(Map.of(
                    "action", "refresh_files"
            ));
            
            sseEmitterService.send(conversationId, "client_action", payload);
            log.info("Sent refresh_files action");
            
        } catch (Exception e) {
            log.error("Failed to send refresh files action", e);
        }
    }

    /**
     * 发送 PPT 生成配置请求到前端 (UI Interceptor)
     */
    public void sendPptConfigAction(Map<String, Object> configParams) {
        sendPptConfigAction(configParams, null);
    }

    /**
     * 发送 PPT 生成配置请求到前端 (UI Interceptor)，按需附带一次性官方图片许可（绝不进日志）。
     */
    public void sendPptConfigAction(Map<String, Object> configParams, String officialPermit) {
        String conversationId = currentConversationId.get();
        if (conversationId == null) {
            log.warn("No conversation ID set, cannot send ppt config action");
            return;
        }

        try {
            // Append action type
            java.util.Map<String, Object> payloadMap = new java.util.HashMap<>(configParams != null ? configParams : Map.of());
            payloadMap.put("action", "ppt_config_required");
            if (officialPermit != null && !officialPermit.isBlank()) {
                payloadMap.put("officialPermit", officialPermit);
            }
            String clientRequestId = resolveClientRequestId(conversationId);
            if (clientRequestId != null && !clientRequestId.isBlank()) {
                payloadMap.put("clientRequestId", clientRequestId);
            }
            
            String payload = objectMapper.writeValueAsString(payloadMap);
            
            sseEmitterService.send(conversationId, "client_action", payload);
            log.info("Sent ppt_config_required action");
            
        } catch (Exception e) {
            log.error("Failed to send ppt config action", e);
        }
    }

    private String resolveClientRequestId(String conversationId) {
        if (conversationId == null || agentInboxService == null) return null;
        var context = com.checkba.service.ai.tools.ToolContextHolder.get();
        if (context == null || !conversationId.equals(context.conversationId())) return null;
        String runId = context.runId();
        if (runId == null || runId.isBlank()) return null;
        String clientRequestId = agentInboxService.activeClientRequestId(runId);
        return (clientRequestId == null || clientRequestId.isBlank()) ? null : clientRequestId;
    }

    /**
     * 可选组件缺失（设计 §3.2 / §4.2）：前端收到后弹「要不要下载」，用户确认则
     * POST /api/packs/{packId}/install → （有 modelId 就接着下模型）→
     * host.services.ensure(service) → 自动把原消息重发一次。
     *
     * <p>它不是编辑器命令，不进 libreofficeExecutorClient 的 EDITOR_ACTIONS 白名单——
     * 前端在 ChatInterface 的 onClientAction 接缝里就地拦下（同 ppt_config_required），
     * 不会往下透到执行器（透下去只会得到一句 "Unknown action"）。
     *
     * @param sizeMb 运行时压缩包体积（MB，整数；0 = 未知，前端会去打 /api/packs/{id}/info 补）
     * @param features 解锁功能的文案键（frontend/src/locales/*&#47;components.js 的 features.*）
     * @param trigger 触发它的工具名，只进日志与埋点
     */
    public void sendComponentRequiredAction(String packId, String service, String modelId,
                                            long sizeMb, java.util.List<String> features, String trigger) {
        String conversationId = currentConversationId.get();
        if (conversationId == null) {
            log.warn("No conversation ID set, cannot send component_required for {}", packId);
            return;
        }
        try {
            java.util.Map<String, Object> payloadMap = new java.util.HashMap<>();
            payloadMap.put("action", "component_required");
            payloadMap.put("packId", packId);
            payloadMap.put("service", service);
            payloadMap.put("modelId", modelId);
            payloadMap.put("sizeMb", sizeMb);
            payloadMap.put("features", features == null ? java.util.List.of() : features);
            payloadMap.put("trigger", trigger);
            sseEmitterService.send(conversationId, "client_action", objectMapper.writeValueAsString(payloadMap));
            componentWaits.add(conversationId);
            log.info("Sent component_required for pack {} (trigger={})", packId, trigger);
        } catch (Exception e) {
            log.error("Failed to send component_required for pack " + packId, e);
        }
    }

    private final java.util.Set<String> ocrRouteWaits = java.util.concurrent.ConcurrentHashMap.newKeySet();
    public boolean consumeOcrRouteWait(String conversationId) {
        return conversationId != null && ocrRouteWaits.remove(conversationId);
    }

    /** OCR route choice shares the component wait terminal state and safe continuation. */
    public void sendOcrRouteRequiredAction(Map<String, Object> fields) {
        String conversationId = currentConversationId.get();
        if (conversationId == null) return;
        ocrRouteWaits.add(conversationId);
        sendClientAction("ocr_route_required", conversationId, fields);
        componentWaits.add(conversationId);
    }

    private final java.util.Set<String> ocrConsentWaits = java.util.concurrent.ConcurrentHashMap.newKeySet();
    public boolean consumeOcrConsentWait(String conversationId) {
        return conversationId != null && ocrConsentWaits.remove(conversationId);
    }

    /**
     * AI 读取里有图片/扫描件等用户同意云端识别（dev-board#1901）：在对话里列出文件请用户选
     * 允许本次 / 始终允许 / 跳过，本轮与「等组件」同一种收尾，选完由前端重发原消息。
     */
    public void sendOcrConsentRequiredAction(String conversationId, Map<String, Object> fields) {
        if (conversationId == null || fields == null) return;
        ocrConsentWaits.add(conversationId);
        sendClientAction("ocr_consent_required", conversationId, fields);
        componentWaits.add(conversationId);
    }

    /** 埋点：服务端往返（action 是原语枚举名，params 内容不采集） */
    private void recordBridge(String action, String outcome, String conversationId, long startMs) {
        telemetryService.recordConv("editor.bridge", conversationId, Map.of(
                "action", action == null ? "" : action,
                "outcome", outcome,
                "durationMs", System.currentTimeMillis() - startMs));
    }

    /**
     * 执行编辑器命令并等待前端返回结果
     *
     * @param action 操作类型（如 get_selection, find_replace 等）
     * @param params 操作参数
     * @return 执行结果的 JSON 字符串
     */
    public String executeEditorCommand(String action, Map<String, Object> params) {
        return executeEditorCommand(action, params, timeoutSecondsFor(action));
    }

    /**
     * 这段对话现在有没有连着的前端（编辑器指令经它的 SSE 下发）。轮次结束时后端会关掉 SSE，
     * 此后发出的指令只进补发缓冲、没人执行，只能等满超时（dev-board#1963）。
     */
    public boolean isEditorConnected(String conversationId) {
        return sseEmitterService.isConnected(conversationId);
    }

    /**
     * 同上，但由调用方给等待上限（秒）。给系统自己发起、用户没在等的只读命令用（写后核对，gap P5）：
     * 编辑器不在了（标签关了、页面没了）时不能按读取类的 120 秒干等，否则模型的回答早流完了、
     * 本轮却迟迟不结束。
     */
    public String executeEditorCommand(String action, Map<String, Object> params, int timeoutSeconds) {
        String conversationId = currentConversationId.get();
        if (conversationId == null) {
            return "{\"error\": \"No active conversation. Please ensure a document is open.\"}";
        }

        String blocked = aiBlockedRefusal(params);
        if (blocked != null) {
            recordBridge(action, "ai_blocked", conversationId, System.currentTimeMillis());
            return errorJson(blocked);
        }

        // 本轮重复整段插入直接拦下，一个 worker 命令都不发（dev-board#464）
        String duplicate = duplicateInsertRejection(conversationId, action, params);
        if (duplicate != null) {
            recordBridge(action, "duplicate", conversationId, System.currentTimeMillis());
            return duplicate;
        }
        if ("doc_open_file_sync".equals(action) && params != null) {
            noteActiveDocument(conversationId, params.get("fileId"));
        }

        String requestId = UUID.randomUUID().toString();
        CompletableFuture<EditorActionResult> future = new CompletableFuture<>();
        PendingAction pending = new PendingAction(conversationId, future);
        pendingRequests.put(requestId, pending);
        WriteMark markBefore = writeMarks.get(conversationId);
        long bridgeStartMs = System.currentTimeMillis();
        // Any command may change the document; until its receipt says otherwise the last write is unknown.
        expectWrite(conversationId, requestId);

        try {
            // 构建并发送 SSE 事件。单名（dev-board#816）：双轨期这里对每条命令把整份载荷
            // 按 editor_command / wps_command 各推一遍，正文有多长就白推多长——一条 5000 字的
            // insert_at_cursor 推两万多字节，其中一半注定被前端的 latch 扔掉。
            java.util.Map<String, Object> payloadMap = new java.util.HashMap<>();
            payloadMap.put("action", action);
            payloadMap.put("params", params != null ? params : Map.of());
            payloadMap.put("requestId", requestId);
            payloadMap.put("conversationId", conversationId);
            payloadMap.put("tool", "editor_command");
            attachEditorIdentity(payloadMap, conversationId, true);
            Map<String, String> untrackedChoices = untrackedEdits.choices(conversationId);
            if (!untrackedChoices.isEmpty()) payloadMap.put("untrackedChoices", untrackedChoices);
            sseEmitterService.send(conversationId, "client_action", objectMapper.writeValueAsString(payloadMap));
            log.info("Sent editor command: action={}, requestId={}", action, requestId);

            // 等待前端执行结果
            EditorActionResult result = awaitResult(pending, action, params, timeoutSeconds);
            noteWriteReceipt(conversationId, requestId, result.isSuccess(), result.getData());
            
            if (result.isSuccess()) {
                recordBridge(action, "ok", conversationId, bridgeStartMs);
                Object data = result.getData();
                if (data instanceof Map<?, ?> map && (map.containsKey(EDIT_SESSION) || map.containsKey(EDIT_GEN))) {
                    Map<Object, Object> visible = new java.util.LinkedHashMap<>(map);
                    visible.remove(EDIT_SESSION);
                    visible.remove(EDIT_GEN);
                    data = visible;
                }
                return objectMapper.writeValueAsString(data);
            } else if (isEditorBooting(result)) {
                // 编辑器还在启动（dev-board#1017）：这一步没执行，不是失败，等它就绪重试同一步
                recordBridge(action, "booting", conversationId, bridgeStartMs);
                forgetBulkInsert(conversationId, action, params);
                return editorBootingResultJson();
            } else if (result.getData() instanceof Map<?, ?> refused
                    && EDITOR_NOT_EXECUTED_CODE.equals(String.valueOf(refused.get("code")))) {
                // 页面收到了命令但没有动手（要写的那份文件已经不在眼前）：原话带给模型，并说明可以重做
                recordBridge(action, "not_executed", conversationId, bridgeStartMs);
                forgetUnexecuted(conversationId, requestId, markBefore, action, params);
                return notExecutedResultJson(result.getError());
            } else {
                // 这份文档留不下修订痕迹、一个字都没写时，refusal 是给模型的说明（dev-board#2839）
                String refusal = untrackedRefusal(conversationId, result);
                recordBridge(action, refusal != null ? "untracked" : "error", conversationId, bridgeStartMs);
                // 编辑器明确报错 = 这段确实没写进去，撤掉去重登记（超时不撤，结局未知）
                forgetBulkInsert(conversationId, action, params);
                if (refusal != null) return refusal;
                return errorJson(result.getError(), action != null && action.startsWith("slide_") ? result.getData() : null);
            }

        } catch (NotExecutedException e) {
            log.warn("Editor command withdrawn, no page took it: action={}, requestId={}", action, requestId);
            recordBridge(action, "not_executed", conversationId, bridgeStartMs);
            forgetUnexecuted(conversationId, requestId, markBefore, action, params);
            return notExecutedResultJson();

        } catch (TimeoutException e) {
            log.warn("Editor command timed out: action={}, requestId={}", action, requestId);
            recordBridge(action, "timeout", conversationId, bridgeStartMs);
            return TIMEOUT_RESULT_JSON;

        } catch (java.util.concurrent.CancellationException e) {
            // 用户点了停止：不再等这次回包（最长档位 180 秒）。必须排在下面的
            // catch (Exception) 之前——CancellationException 是 RuntimeException。
            log.info("Editor command abandoned because the user stopped generation: action={}, requestId={}",
                    action, requestId);
            recordBridge(action, "cancelled", conversationId, bridgeStartMs);
            if (mayWithdraw(pending, action) && pending.drop()) {
                forgetUnexecuted(conversationId, requestId, markBefore, action, params);
                return cancelledNotExecutedResultJson();
            }
            return cancelledResultJson();

        } catch (Exception e) {
            log.error("Failed to execute editor command: action={}", action, e);
            recordBridge(action, "error", conversationId, bridgeStartMs);
            return errorJson(e.getMessage());

        } finally {
            pendingRequests.remove(requestId);
        }
    }

    /** 这条命令等于没发过：撤掉整段插入的去重登记，并把本轮最后一次写入的回执退回到它之前。 */
    private void forgetUnexecuted(String conversationId, String requestId, WriteMark before, String action, Map<String, Object> params) {
        forgetBulkInsert(conversationId, action, params);
        writeMarks.computeIfPresent(conversationId, (id, current) -> requestId.equals(current.token()) ? before : current);
    }

    /**
     * 用户停止时的桥回执（计划 K4 ③）。与 {@link #TIMEOUT_RESULT_JSON} 同一个口径：
     * <b>后端不再等，不等于没执行</b>——worker 打不断，这条命令很可能已经落进文档了。
     * 用 {@code "error"} 键是为了让 {@code ToolRegistry.ToolResult.success()} 判成失败
     * （否则面板给这次调用打绿勾），{@code outcomeUnknown} 让模型如实转述而不是原样重发。
     */
    static String cancelledResultJson() {
        return "{\"error\": \"" + LangText.of(
                "用户已停止本轮生成，后端不再等待这条命令的结果。编辑器可能仍在执行它，内容可能已写入。"
                        + "不要重发这条命令，把「这一步已被用户停止、结果未知」如实告诉用户。",
                "The user stopped this run, so the backend is no longer waiting for this command. "
                        + "The editor may still be executing it and the content may already be written. "
                        + "Do not resend it; tell the user this step was stopped and its outcome is unknown.")
                + "\", \"code\": \"EDITOR_RESULT_CANCELLED\", \"outcomeUnknown\": true, \"retryable\": false}";
    }

    /** 前端回执是不是「留不下修订所以没写」：是就返回给模型的说明，并在需要时记下要问律师；不是返回 null。 */
    private String untrackedRefusal(String conversationId, EditorActionResult result) {
        if (!(result.getData() instanceof Map<?, ?> data)) return null;
        String code = String.valueOf(data.get("code"));
        String message;
        if (UntrackedEdits.UNAVAILABLE.equals(code)) {
            if (data.get("fileId") != null) untrackedEdits.noteRefused(conversationId, String.valueOf(data.get("fileId")));
            message = LangText.of("这份文档不能留修订痕迹，所以这一步没有写入。要先由律师决定怎么办，不要换别的工具去改。",
                    "This document can't track changes, so this step was not written. "
                            + "The lawyer has to decide first; do not make the edit with another tool.");
        } else if (UntrackedEdits.DECLINED.equals(code)) {
            message = LangText.of("律师选择了不直接改这份文档，所以这一步没有写入。不要重试，如实告诉律师这一步没有做。",
                    "The lawyer chose not to have this document edited directly, so this step was not written. "
                            + "Do not retry; tell the lawyer that this step was not done.");
        } else {
            return null;
        }
        return objectMapper.createObjectNode().put("error", message).put("code", code).put("retryable", false).toString();
    }

    // ==================== 编辑器启动中（dev-board#1017） ====================

    /** 前端在编辑器仍在启动、等到上限仍未就绪时回的错误码（与 doc-editor 侧约定）。 */
    public static final String EDITOR_BOOTING_CODE = "EDITOR_BOOTING";

    private static final java.util.regex.Pattern BOOTING_CODE_IN_JSON =
            java.util.regex.Pattern.compile("\\\\?\"code\\\\?\"\\s*:\\s*\\\\?\"" + EDITOR_BOOTING_CODE);

    /**
     * 前端回执是不是「编辑器仍在启动」。两处都认：{@code data} 里的 {@code code}
     * （前端按 {"error","code","retryable"} 形状回传时 Jackson 反成 Map），以及 error 串里
     * 带着这个码（只回了一句错误字符串的旧形状）。
     */
    static boolean isEditorBooting(EditorActionResult result) {
        if (result == null || result.isSuccess()) return false;
        Object data = result.getData();
        if (data instanceof Map<?, ?> m && EDITOR_BOOTING_CODE.equals(String.valueOf(m.get("code")))) return true;
        if (data instanceof String str && str.contains(EDITOR_BOOTING_CODE)) return true;
        String err = result.getError();
        return err != null && err.contains(EDITOR_BOOTING_CODE);
    }

    /**
     * 工具输出（桥回执原样、或被工具包进另一段 JSON 字符串里、引号带转义）里是不是带着
     * EDITOR_BOOTING 码。编排器据此不计失败。只认 {@code "code":"EDITOR_BOOTING"} 这个键值形状，
     * 文档正文里碰巧出现这个词不算。
     */
    public static boolean isEditorBootingOutput(String toolOutput) {
        return toolOutput != null && toolOutput.contains(EDITOR_BOOTING_CODE)
                && BOOTING_CODE_IN_JSON.matcher(toolOutput).find();
    }

    private static final java.util.regex.Pattern NOT_EXECUTED_CODE_IN_JSON =
            java.util.regex.Pattern.compile("\\\\?\"code\\\\?\"\\s*:\\s*\\\\?\"" + EDITOR_NOT_EXECUTED_CODE);

    /** 工具输出里是不是带着 {@link #EDITOR_NOT_EXECUTED_CODE} 码；包一层自己的文案会把这个码弄丢，要原样透传。 */
    public static boolean isNotExecutedOutput(String toolOutput) {
        return toolOutput != null && NOT_EXECUTED_CODE_IN_JSON.matcher(toolOutput).find();
    }

    /**
     * 编辑器启动中的回执。仍带 {@code "error"} 键（这一步确实没执行，面板不该打绿勾），
     * 但 {@code retryable=true}：编排器据此不计入连续失败，模型该做的是等一等、重试同一步——
     * 不是改用新建文件或其它通道（dev-board#1017 那四份同名文档就是这么来的）。
     */
    static String editorBootingResultJson() {
        return "{\"error\": \"" + LangText.of(
                "编辑器仍在启动（文档还在加载），这一步没有执行。等它就绪后重试同一步即可；"
                        + "不要改用新建文件、生成副本或其它通道去完成同一件事。",
                "The editor is still starting up (the document is still loading), so this step was not executed. "
                        + "Wait for it to be ready and retry the same step; do not switch to creating a new file, "
                        + "a copy, or any other channel to do the same thing.")
                + "\", \"code\": \"" + EDITOR_BOOTING_CODE + "\", \"retryable\": true}";
    }

    /**
     * 释放该会话所有正卡在桥上的等待（由 {@code AgentOrchestrator.setCancelled} 调）。
     *
     * <p>不这么做的话，「停止」在桥调用中间完全不生效：取消检查点在每个工具执行<b>之前</b>，
     * 而 {@code executeEditorCommand} 正死等在 {@code future.get(timeout)} 上，
     * 超时档位最长 180 秒——实测用户点完停止要再干等三分钟。
     *
     * @return 实际释放掉的在途调用数
     */
    public int cancelPendingActions(String conversationId) {
        if (conversationId == null) return 0;
        retireVersionRun(conversationId);
        int released = 0;
        for (PendingAction pending : pendingRequests.values()) {
            if (conversationId.equals(pending.conversationId()) && pending.future().cancel(false)) {
                released++;
            }
        }
        if (released > 0) {
            log.info("Released {} pending editor action(s) of {} because generation was stopped",
                    released, conversationId);
        }
        return released;
    }

    private String errorJson(String message) {
        return errorJson(message, null);
    }

    /** Partial slide writes must remain distinguishable from operations that never ran. */
    private String errorJson(String message, Object receipt) {
        var result = objectMapper.createObjectNode().put("error",
                message == null || message.isBlank() ? LangText.of("编辑器未返回具体错误，请检查文档状态", "The editor returned no error details; check the document state") : message);
        if (receipt instanceof Map<?, ?> data) {
            for (String key : List.of("created", "retryable", "outcomeUnknown")) {
                if (data.get(key) instanceof Boolean value) result.put(key, value);
            }
            for (String key : List.of("errorCode", "stage")) {
                if (data.get(key) instanceof String value && value.length() <= 128) result.put(key, value);
            }
            for (String key : List.of("slideNumber", "replaced", "row", "col", "cellsOk")) {
                copyReceiptInteger(result, data, key);
            }
            if (data.get("shapeName") instanceof String name && name.length() <= 1024) result.put("shapeName", name);
            if (data.get("hits") instanceof List<?> hits) {
                var output = result.putArray("hits");
                for (Object entry : hits.subList(0, Math.min(50, hits.size()))) {
                    if (!(entry instanceof Map<?, ?> hit)) continue;
                    var item = output.addObject();
                    for (String key : List.of("slideNumber", "row", "col", "replaced")) {
                        copyReceiptInteger(item, hit, key);
                    }
                    if (hit.get("shapeName") instanceof String name && name.length() <= 1024) item.put("shapeName", name);
                }
                if (hits.size() > 50) result.put("hitsTruncated", true);
            }
        }
        return result.toString();
    }

    private static void copyReceiptInteger(com.fasterxml.jackson.databind.node.ObjectNode target,
            Map<?, ?> data, String key) {
        if (data.get(key) instanceof Number value && value.doubleValue() >= 0
                && value.doubleValue() <= Integer.MAX_VALUE && value.doubleValue() == value.intValue()) {
            target.put(key, value.intValue());
        } else if (data.containsKey(key) && data.get(key) == null) {
            target.putNull(key);
        }
    }

    /**
     * 完成编辑器操作（由 EditorResultController 调用）
     * 
     * @param requestId 请求 ID
     * @param success 是否成功
     * @param data 结果数据
     * @param error 错误信息
     */
    public boolean completeEditorAction(String requestId, String conversationId,
                                        boolean success, Object data, String error) {
        return completeEditorAction(requestId, conversationId, success, data, error, null);
    }

    /**
     * 「没成功」只认两种来源：认领到它的那一方（凭证对得上），或还没有任何人认领——后者先作废再接受，
     * 之后谁也领不走。别人正在执行时，没认领到的一方说「没有写入」不算数，否则模型会重做，写进两遍。
     */
    public boolean completeEditorAction(String requestId, String conversationId,
                                        boolean success, Object data, String error, String claimToken) {
        PendingAction pending = pendingRequests.get(requestId);
        if (pending == null) {
            log.warn("No pending request found for requestId={}", requestId);
            return false;
        }
        if (conversationId == null || !conversationId.equals(pending.conversationId())) {
            log.warn("Rejected editor result: requestId={} belongs to another conversation", requestId);
            return false;
        }
        if (!success && !pending.heldBy(claimToken) && !pending.drop()) {
            log.warn("Ignored editor failure from a page that does not hold the command: requestId={}", LogSafe.chars(requestId));
            return false;
        }
        pending.future().complete(new EditorActionResult(success, data, error));
        log.info("Completed editor action: requestId={}, success={}", requestId, success);
        return true;
    }

    /**
     * 编辑器操作结果
     */
    public static class EditorActionResult {
        private final boolean success;
        private final Object data;
        private final String error;

        public EditorActionResult(boolean success, Object data, String error) {
            this.success = success;
            this.data = data;
            this.error = error;
        }

        public boolean isSuccess() {
            return success;
        }

        public Object getData() {
            return data;
        }

        public String getError() {
            return error;
        }
    }
}
