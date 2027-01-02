// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.util.LogSafe;
import com.checkba.controller.AuthController;
import com.checkba.model.ai.AgentMode;
import com.checkba.service.LangText;
import com.checkba.service.ai.SseEmitterService;
import com.checkba.service.ai.AgentOrchestrator;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 核心 Agent 控制器 (v2)。
 * 取代旧的 AiChatController，使用 SSE 进行全双工（逻辑上）通信。
 */
@RestController
@RequestMapping("/api/agent")
public class AiAgentController {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AiAgentController.class);

    private final SseEmitterService sseEmitterService;
    private final AgentOrchestrator agentOrchestrator;
    private final com.checkba.service.ProjectAiMessageService messageService;
    private final com.checkba.service.ai.BackgroundTaskService backgroundTaskService;

    private final com.checkba.service.ai.tools.PptxTools pptxTools;
    private final com.checkba.service.ai.TodoListService todoListService;
    private final com.checkba.service.ai.AgentRunStateService agentRunStateService;
    private final com.checkba.service.ProjectMemberService projectMemberService;
    private final com.checkba.service.ai.ClientCapabilityService clientCapabilityService;
    private final com.checkba.service.ai.subagent.SubAgentService subAgentService;
    private final com.checkba.service.ai.AgentInboxService agentInboxService;
    private final com.checkba.service.ai.ChatModelFactory chatModelFactory;
    private final com.checkba.service.ProjectFileAccessService fileAccess;
    private final com.checkba.service.ai.ChatTurnGuard chatTurnGuard;
    /** Q24：手工装配的控制器测试里为 null（该端点回 available:false）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ai.TurnCostService turnCostService;

    @org.springframework.beans.factory.annotation.Autowired
    private com.checkba.service.ai.InlineContentCache inlineContentCache;

    /** 字段注入（同 inlineContentCache）：不动构造器，既有手工装配的测试一行不用改。 */
    @org.springframework.beans.factory.annotation.Autowired
    private com.checkba.service.ai.DocumentCheckpointService documentCheckpointService;

    /** 按用户限频（server 模式）。字段注入、可缺省：手工装配的既有测试不用改。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.UserRateLimiter rateLimiter;

    /** dev-board#2226: a click ends the wait after a failed start; a no-op outside the desktop app. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.pack.LocalServiceStarter starter = com.checkba.service.pack.LocalServiceStarter.NONE;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ai.own.ConversationAiAccountService conversationAiAccountService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.beans.factory.annotation.Qualifier("taskExecutor")
    private java.util.concurrent.Executor taskExecutor;

    private static final java.util.concurrent.ExecutorService FALLBACK_PPT_EXECUTOR =
            new java.util.concurrent.ThreadPoolExecutor(
                    1, 4, 60L, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.LinkedBlockingQueue<>(64),
                    r -> {
                        Thread t = new Thread(r, "ppt-gen-worker");
                        t.setDaemon(true);
                        return t;
                    },
                    new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());

    private java.util.concurrent.Executor pptExecutor() {
        return taskExecutor != null ? taskExecutor : FALLBACK_PPT_EXECUTOR;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AiAgentController(SseEmitterService sseEmitterService,
                            AgentOrchestrator agentOrchestrator,
                            com.checkba.service.ProjectAiMessageService messageService,
                            com.checkba.service.ai.BackgroundTaskService backgroundTaskService,
                            com.checkba.service.ai.tools.PptxTools pptxTools,
                            com.checkba.service.ai.TodoListService todoListService,
                            com.checkba.service.ai.AgentRunStateService agentRunStateService,
                            com.checkba.service.ProjectMemberService projectMemberService,
                            com.checkba.service.ai.ClientCapabilityService clientCapabilityService,
                            com.checkba.service.ai.subagent.SubAgentService subAgentService,
                            com.checkba.service.ai.AgentInboxService agentInboxService,
                            com.checkba.service.ai.ChatModelFactory chatModelFactory,
                            com.checkba.service.ProjectFileAccessService fileAccess,
                            com.checkba.service.ai.ChatTurnGuard chatTurnGuard) {
        this.sseEmitterService = sseEmitterService;
        this.agentOrchestrator = agentOrchestrator;
        this.messageService = messageService;
        this.backgroundTaskService = backgroundTaskService;
        this.pptxTools = pptxTools;
        this.todoListService = todoListService;
        this.agentRunStateService = agentRunStateService;
        this.projectMemberService = projectMemberService;
        this.clientCapabilityService = clientCapabilityService;
        this.subAgentService = subAgentService;
        this.agentInboxService = agentInboxService;
        this.chatModelFactory = chatModelFactory;
        this.fileAccess = fileAccess;
        this.chatTurnGuard = chatTurnGuard;
    }

    /**
     * 会话可用性校验：会话尚无消息时视为新会话，任何已登录用户都可占用；
     * 一旦有了历史，只有首条消息的作者可以再连接/续写。
     * conversationId 由前端按 conv-<毫秒时间戳> 生成、并非机密，若不校验归属，
     * 猜到即可接管他人的 SSE 输出流（含文档正文与 editor 指令的 requestId）。
     */
    private boolean canUseConversation(String conversationId, Long userId) {
        // 口径收敛到 ProjectAiMessageService：此前这条规则只在本控制器有，
        // AiChatController 取历史用的是严格归属，导致新会话一进项目就 403
        return messageService.canUseConversation(conversationId, userId);
    }

    /**
     * 建立 SSE 连接。
     * 前端应在进入聊天界面时调用此接口。
     */
    public ResponseEntity<SseEmitter> connect(String conversationId, String sessionId,
            String clientInstance, String lastEventId, HttpServletResponse response) {
        return connect(conversationId, sessionId, clientInstance, lastEventId, response, null);
    }

    public ResponseEntity<SseEmitter> connect(String conversationId, String sessionId, String clientInstance,
            String lastEventId, HttpServletResponse response, String conversationScope) {
        return connect(conversationId, sessionId, clientInstance, lastEventId, response, conversationScope, null);
    }

    public ResponseEntity<SseEmitter> connect(String conversationId, String sessionId, String clientInstance,
            String lastEventId, HttpServletResponse response, String conversationScope, String origin) {
        return connect(conversationId, sessionId, clientInstance, lastEventId, response, conversationScope, origin, false);
    }

    @GetMapping(value = "/connect/{conversationId}", produces = "text/event-stream")
    public ResponseEntity<SseEmitter> connect(@PathVariable String conversationId,
                              @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
                              @RequestHeader(value = "X-Client-Instance", required = false) String clientInstance,
                              @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId,
                              HttpServletResponse response,
                              @RequestParam(required = false) String conversationScope,
                              @RequestHeader(value = "Origin", required = false) String origin,
                              @RequestParam(defaultValue = "false") boolean editorClaim) {
        // 归属校验：emitter 表只按 conversationId 索引且新连接直接覆盖旧连接，
        // 此前 userId 仅用于打日志，任何人猜到会话 ID 即可劫持他人的整条输出流
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (!canUseConversation(conversationId, userId)) {
            return ResponseEntity.status(403).build();
        }

        String scope;
        try {
            scope = com.checkba.service.ai.ConversationIssuanceService.normalizeScope(conversationScope);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().build();
        }
        if (!java.util.Objects.equals(scope, messageService.conversationScopeOf(conversationId))) {
            return ResponseEntity.status(409).build();
        }
        // 网页版连接（web- 实例 id 或网页来源）把会话钉在 WEB：进程重启后登记表清空、
        // 或网页端漏带 clientCapability 时，也不会回落到桌面工具面（W1 设计 §4.6）
        if (com.checkba.service.ai.ClientCapabilityService.isWebClientInstance(clientInstance)
                || clientCapabilityService.isWebOrigin(origin)) {
            clientCapabilityService.markWebClient(conversationId);
        }

        // 添加响应头禁用缓冲，确保流式响应实时到达客户端
        response.setHeader("Cache-Control", "no-cache, no-store, must-revalidate");
        response.setHeader("X-Accel-Buffering", "no");  // 禁用 Nginx 代理缓冲
        response.setHeader("Connection", "keep-alive");
        response.setHeader("Pragma", "no-cache");
        response.setHeader("Expires", "0");

        log.info("Client connecting to SSE: conversationId={}, userId={}", conversationId, userId);
        // clientInstance = 任务窗格实例身份（缺省 null：桌面端与旧版插件不上送，行为不变）。
        // 换了实例时后端做一次性移交而不是无声互顶，见 SseEmitterService.createConnection。
        // lastEventId = SSE 规范的断点续传游标（缺省 null：桌面端与旧版插件不上送，行为不变）。
        // editorClaim = 这个页面执行编辑器命令之前会先认领（/editor-claim）；补发在建连里就开始，所以先登记
        sseEmitterService.setClaimsEditorCommands(conversationId, editorClaim);
        SseEmitter emitter = sseEmitterService.createConnection(conversationId, clientInstance, lastEventId);
        
        // Check for active stream recovery
        // RUNNING 但快照为空（上下文组装中/首 token 未到/纯 function-calling 轮）也必须发
        // state_recovery：前端靠它重建气泡指针，否则后续 text_delta 乃至 bubble_end 全被
        // 空指针守卫丢弃，isStreaming 永久锁死（F-06 确定性 hang）
        boolean running = com.checkba.service.ai.AgentRunStateService.RunStatus.RUNNING.name()
                .equals(agentRunStateService.statusName(conversationId));
        // 载荷除旧的 content（模型 token）外还带按序回放日志：思考、工具过程与正文，
        // 各带服务端时间戳——切走再切回时思考卡与过程卡原样回来（dev-board#1060）
        String recovery = agentOrchestrator.getRecoveryPayload(conversationId, running);
        if (recovery != null) {
            log.info("Recovering active stream for conversation: {} ({} payload chars, {} reasoning chars)",
                    conversationId, recovery.length(), agentOrchestrator.getRecoveryReasoningLength(conversationId));
            sseEmitterService.send(conversationId, "state_recovery", recovery);
        }

        // 重连后把当前任务清单重推给前端（常驻进度卡恢复）
        todoListService.resendToFrontend(conversationId);

        // 告知前端此会话的运行状态（RUNNING=续流中 / PAUSED=渲染继续按钮 /
        // AWAITING_APPROVAL=等审批 / AWAITING_INPUT=等用户回答模型的反问 /
        // null=本进程内没跑过）——切回会话重连时，前端靠它决定展示「运行中」还是纯静态历史。
        // 载荷用 AgentRunStateService.statusName() 原样透出枚举名（大写），新增状态无需改本处代码。
        String runStatus = agentRunStateService.statusName(conversationId);
        sseEmitterService.send(conversationId, "run_state",
                "{\"status\":" + (runStatus == null ? "null" : "\"" + runStatus + "\"") + "}");
        agentInboxService.emitSnapshot(conversationId);

        return ResponseEntity.ok(emitter);
    }

    /**
     * 发送用户消息 (触发 Agent 思考)。
     * 这是一个异步接口，立刻返回 200 OK，后续通过 SSE 推送结果。
     */
    public ResponseEntity<?> startSession(AgentChatRequest request, String sessionId, String appLanguageHeader) {
        return startSession(request, sessionId, appLanguageHeader, null);
    }

    @PostMapping("/chat")
    public ResponseEntity<?> startSession(@RequestBody AgentChatRequest request,
                                          @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
                                          @RequestHeader(value = com.checkba.config.AppLanguageRequestFilter.HEADER,
                                                  required = false) String appLanguageHeader,
                                          @RequestHeader(value = "Origin", required = false) String origin) {
        // 界面语言：请求体优先，缺省时补上请求头里的那个。补这一手是因为编排循环跑在池线程上，
        // 过滤器建的 ThreadLocal 作用域不跟着走——只有随请求体带过去的值才能活到那一轮。
        if (com.checkba.service.AppLanguageScope.normalize(request.getAppLanguage()) == null) {
            request.setAppLanguage(com.checkba.service.AppLanguageScope.normalize(appLanguageHeader));
        }
        Long userId = AuthController.getUserIdFromSession(sessionId);
        // 越权校验：此前未登录也会起循环，且 projectId 完全由请求体给定——
        // ToolRegistry 把 projectId 强制注入工具参数只挡得住 LLM，挡不住 HTTP 调用方，
        // 于是「按项目隔离」的工具反而成了跨租户读写别家文档的入口
        if (userId == null) {
            return chatError(401, LangText.of("请先登录", "Please sign in first"));
        }
        if (rateLimiter != null) rateLimiter.check(com.checkba.service.UserRateLimiter.Kind.CHAT, userId);
        // 项目、会话、消息的检查在 ChatTurnGuard，各入口共用（dev-board#1918）
        com.checkba.service.ai.ChatTurnGuard.Refusal refused = chatTurnGuard.refusal(request, userId);
        if (refused != null) return chatError(refused.status(), refused.message());
        // X39：只能续写本会话最后一条中途断开的回答；其余情况在入口就拒绝，不进收件箱
        if (request.isContinueTurn() && !agentOrchestrator.canContinue(request.getConversationId())) {
            return chatError(409, LangText.of("这条回答不能接着写，请点「重试」重新生成",
                    "This answer can no longer be continued; select Retry to generate it again"));
        }

        // 助理工作区（dev-board#2588）：助理已删除就不收；没有编辑器、没有当前文档，落库的那份请求也按这个记，插话与重放一致
        if (assistantChatPolicy != null && assistantChatPolicy.isAssistantWorkspace(request.getProjectId())) {
            String closed = assistantChatPolicy.closedReason(request.getProjectId(), userId);
            if (closed != null) return chatError(409, closed);
            request.setClientCapability("none");
            request.setActiveContext(null);
        }

        // Resolve before inbox persistence or model execution. A retry must not duplicate a turn.
        try {
            if (request.getContextItems() != null) {
                for (ContextItem item : request.getContextItems()) {
                    restoreInlineContent(request.getConversationId(), item, false);
                }
            }
            restoreInlineContent(request.getConversationId(), request.getActiveContext(), true);
        } catch (com.checkba.service.ai.InlineContentCache.CacheMiss e) {
            return inlineContentCacheMiss();
        }
        com.checkba.service.ai.own.OwnAiConversationScope.Binding ownBinding = conversationAiAccountService == null
                ? com.checkba.service.ai.own.OwnAiConversationScope.Binding.fromStored(request.getOwnAccountProvider())
                : conversationAiAccountService.resolveOrBindForTurn(
                        request.getConversationId(), userId, request.getOwnAccountProvider());
        try {
            if (ownBinding != null) {
                com.checkba.service.ai.own.OwnAiConversationScope.run(ownBinding,
                        () -> chatTurnGuard.requireConsentAndPayment(request, userId));
            } else {
                chatTurnGuard.requireConsentAndPayment(request, userId);
            }
        } catch (com.checkba.service.account.AccountException e) {
            // 旧版插件不看 200 回包里的 code，会一直等下去；它认 SSE 的 error，所以同一句话也从那条路发（dev-board#2650）。
            // 会话里还有别的回合在跑时不发：旧窗格会把它当成那一回合的终态。refused 让新窗格忽略它（以回包为准）
            if (com.checkba.service.ai.CrossBorderConsentService.REASON.equals(e.getReason())
                    && "office".equalsIgnoreCase(request.getClientCapability())
                    && agentOrchestrator.activeRunId(request.getConversationId()) == null) {
                java.util.Map<String, Object> refusal = new java.util.LinkedHashMap<>(com.checkba.service.account.AccountRequired.envelope(e));
                refusal.put("refused", true);
                sseEmitterService.send(request.getConversationId(), "error", cn.hutool.json.JSONUtil.toJsonStr(refusal));
            }
            throw e;
        }

        log.info("Received Agent Chat Request: project={}, conversation={}, mode={}, messageChars={}",
                request.getProjectId(), request.getConversationId(), request.getAgentMode(), request.getMessage().length());

        // 会话级客户端能力登记（Phase C）：lowa（默认，主前端）/ office（Office 插件）/ none（纯对话）；
        // office 会话再按宿主细分（word / excel / powerpoint，缺省 word），工具可见性按宿主过滤
        // 网页来源一律按 web 登记（W1 设计 §4.6）；已钉在 WEB 的会话（含 web- 连接见过的）
        // 把 web 写回请求体，inbox 落库的那份请求重启回放时也不会回落到桌面工具面
        if (clientCapabilityService.isWebOrigin(origin)) {
            clientCapabilityService.markWebClient(request.getConversationId());
        }
        clientCapabilityService.record(request.getConversationId(), request.getClientCapability(),
                request.getOfficeHost(), request.getOfficeFamily());
        if (clientCapabilityService.capabilityOf(request.getConversationId())
                == com.checkba.service.ai.ClientCapabilityService.Capability.WEB) {
            request.setClientCapability("web");
        }

        // "Try again" in the chat is a click too: this turn's tools may make slides, recognise a scan or a recording
        starter.userAsked("pptx-service", "mineru-service", "asr-service");
        try {
            com.checkba.model.entity.AgentInboxItem item = agentInboxService.submit(request, userId);
            // The originating POST renders from this receipt. Suppress input_applied for this one
            // item to avoid a duplicate user bubble; later steering/auto-drain claims do emit it.
            String activeRunId = agentOrchestrator.acceptInboxSubmission(item.getId(), false);
            return ResponseEntity.ok(agentInboxService.receipt(item, activeRunId));
        } catch (com.checkba.service.ai.AgentInboxService.InlineContentUnavailable e) {
            return inlineContentCacheMiss();
        } catch (SecurityException e) {
            return chatError(403, e.getMessage());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(java.util.Map.of("status", "error", "message", e.getMessage()));
        }
    }

    private com.checkba.service.assistant.AssistantChatPolicy assistantChatPolicy;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAssistantChatPolicy(@org.springframework.context.annotation.Lazy com.checkba.service.assistant.AssistantChatPolicy policy) {
        this.assistantChatPolicy = policy;
    }

    private static ResponseEntity<?> inlineContentCacheMiss() {
        return ResponseEntity.status(409).body(java.util.Map.of(
                "status", "error", "code", "INLINE_CONTENT_CACHE_MISS", "retryWithInlineContent", true,
                "message", LangText.of("文档正文缓存已失效，请重新发送全文", "Document content expired; resend the full content")));
    }

    private void restoreInlineContent(String conversationId, ContextItem item, boolean active) {
        if (item == null) return;
        String body = item.getInlineContent();
        String key = active ? null : "attachment:" + java.util.Objects.toString(item.getId(), "");
        // An empty document (new blank Word file) is a body, not a cache lookup: empty bodies are
        // never cached, so resolving a hash for one always misses and 409s every send (dev-board#2537).
        // Covers an explicit empty body and the SHA-256 of "" sent by taskpanes before the fix.
        if ((body != null && body.isEmpty())
                || com.checkba.service.ai.InlineContentCache.isEmptyContentHash(item.getInlineContentHash())) {
            if (body == null) item.setInlineContent("");
            item.setInlineContentHash(null);
            return;
        }
        if ((body == null || body.isEmpty()) && item.getInlineContentHash() != null
                && !item.getInlineContentHash().isBlank()) {
            body = inlineContentCache.get(conversationId, key, item.getInlineContentHash());
            if (body == null) throw new com.checkba.service.ai.InlineContentCache.CacheMiss();
            item.setInlineContent(body);
        }
        // Preserve whole content and its server-computed hash, never a model-budget prefix.
        if (body != null && !body.isEmpty()) inlineContentCache.put(conversationId, key, body);
    }

    private static ResponseEntity<?> chatError(int status, String message) {
        return ResponseEntity.status(status).body(java.util.Map.of("status", "error", "message", message));
    }

    /**
     * 取消正在进行的 AI 生成。
     * 前端调用此接口通知后端停止生成。
     */
    @PostMapping("/cancel/{conversationId}")
    public ResponseEntity<?> cancelGeneration(@PathVariable String conversationId,
                                              @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        // 归属校验：否则任何人猜到会话 ID 就能掐断别人正在跑的生成
        if (!canUseConversation(conversationId, userId)) {
            return ResponseEntity.status(403).body("{\"status\":\"error\", \"message\":\"" +
                    LangText.of("无权操作该会话", "You do not have permission for this conversation") + "\"}");
        }

        log.info("Cancel request received: conv={}, user={}", conversationId, userId);
        
        try {
            // cancelled=false 表示「没打中任何活跃轮次」——那一轮恰好自己收尾了。
            // 这不是错误（不能回 404：前端的错误分支会写成「未能确认后台停止」，更吓人），
            // 但也不能像以前那样恒回 ok 让前端写「已发送停止指令」——那会把
            // 「停止根本没生效」这类真实失效一起掩盖掉（审计 D-10）。
            boolean cancelled = agentOrchestrator.setCancelled(conversationId);
            // Also with no run active: a permit already handed to the PPT window must not outlive the stop
            if (officialImagePermits != null) officialImagePermits.stopConversation(conversationId);
            return ResponseEntity.ok().body("{\"status\":\"ok\", \"cancelled\":" + cancelled
                    + ", \"message\":\"Cancellation requested\"}");
        } catch (Exception e) {
            log.error("Cancel failed", e);
            return ResponseEntity.status(500).body("{\"status\":\"error\", \"message\":\"Cancel failed\"}");
        }
    }

    /**
     * Q24：一轮对话的实扣金额（国内站平台通道）。前端在 bubble_end 之后按 0.5/1.5/4/15 秒轮询，
     * pending 归零才显示；available:false 时保留「查看用量」。凭据与计费标记都不出后端。
     */
    @GetMapping("/turn-cost/{conversationId}/{runId}")
    public ResponseEntity<?> turnCost(@PathVariable String conversationId, @PathVariable String runId,
                                      @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (!canUseConversation(conversationId, userId)) return forbidden();
        Object data = turnCostService == null ? java.util.Map.of("available", false)
                : turnCostService.turnCost(userId, conversationId, runId);
        return ResponseEntity.ok(java.util.Map.of("code", 0, "data", data));
    }

    private static ResponseEntity<?> forbidden() {
        return ResponseEntity.status(403).body(java.util.Map.of("status", "error", "message",
                LangText.of("无权操作该会话", "You do not have permission for this conversation")));
    }

    /**
     * 暂停当前轮次（用户控制）：只置标志，轮次在下一个安全边界（下一次调用模型之前，
     * 与插话同一处）收尾为 PAUSED / reason=user_pause；「继续」走既有续跑。
     * paused=false 表示没有活跃轮次（那一轮已经自己结束了），同 /cancel 不回 404。
     */
    @PostMapping("/pause/{conversationId}")
    public ResponseEntity<?> pauseGeneration(@PathVariable String conversationId,
                                             @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (!canUseConversation(conversationId, userId)) return forbidden();
        boolean paused = agentOrchestrator.requestPause(conversationId);
        log.info("Pause request received: conv={}, user={}, hit={}", conversationId, userId, paused);
        return ResponseEntity.ok(java.util.Map.of("status", "ok", "paused", paused));
    }

    /**
     * 「撤销本次 AI 修改」能不能做：本会话最近一轮的文档快照还在（内存登记，24 小时 TTL，
     * 新一轮开始即被替换）时列出它覆盖的文件，供确认框写清楚会恢复哪几份。
     */
    @GetMapping("/undo/{conversationId}")
    public ResponseEntity<?> undoStatus(@PathVariable String conversationId,
                                        @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (!canUseConversation(conversationId, userId)) return forbidden();
        java.util.List<java.util.Map<String, Object>> files = documentCheckpointService.describeCheckpoint(conversationId, userId);
        return ResponseEntity.ok(java.util.Map.of("status", "ok", "available", !files.isEmpty(), "files", files));
    }

    /**
     * 用户撤销本次 AI 修改：把最近一轮快照覆盖的全部文件恢复到这一轮开始前
     * （与 doc_restore_checkpoint 同一条 prepare → 写回 → reload 路径；用户亲手发起，不过模型确认闸）。
     * 轮次还在跑时拒绝（409 RUN_ACTIVE）：它随时可能再写一笔，恢复与它会互相覆盖。
     */
    @PostMapping("/undo/{conversationId}")
    public ResponseEntity<?> undoRun(@PathVariable String conversationId,
                                     @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (!canUseConversation(conversationId, userId)) return forbidden();
        if (agentOrchestrator.hasActiveRun(conversationId)) {
            return ResponseEntity.status(409).body(java.util.Map.of("status", "error", "code", "RUN_ACTIVE",
                    "message", LangText.of("AI 仍在运行，请等它停下后再撤销", "The AI is still running. Undo after it stops.")));
        }
        log.info("Undo run requested: conv={}, user={}", conversationId, userId);
        var result = documentCheckpointService.restoreForUser(conversationId, userId);
        switch (result.status()) {
            case NO_CHECKPOINT:
                return ResponseEntity.status(404).body(java.util.Map.of("status", "error", "code", "NO_CHECKPOINT",
                        "message", LangText.of("本次修改的快照已不可用，无法撤销",
                                "The snapshot for this run is no longer available, so it cannot be undone")));
            case IN_PROGRESS:
                return ResponseEntity.status(409).body(java.util.Map.of("status", "error", "code", "UNDO_IN_PROGRESS",
                        "message", LangText.of("撤销正在进行中", "An undo is already in progress")));
            case EDITOR_DISCONNECTED:
                return ResponseEntity.status(409).body(java.util.Map.of("status", "error", "code", "EDITOR_DISCONNECTED",
                        "message", LangText.of("编辑器没有连上这段对话。请重新打开这段对话再试一次。",
                                "The editor isn't connected to this conversation. Reopen the conversation and try again.")));
            default:
                break;
        }
        var outcome = result.outcome();
        // dev-board#2604: the next turn must know its edits were undone, not quote them from its earlier reply
        // dev-board#2604: only the files actually restored are reported as undone to the next turn
        if (!outcome.restoredFileIds().isEmpty()) agentOrchestrator.noteUserUndo(userId, conversationId, outcome.restoredFileIds());
        java.util.List<java.util.Map<String, Object>> failures = outcome.failures().stream()
                .map(f -> java.util.Map.<String, Object>of(
                        "fileId", f.fileId(),
                        "name", f.name() == null ? "" : f.name(),
                        "error", f.missing() ? LangText.of("文件已不存在", "The file no longer exists")
                                : (f.error() == null ? "" : f.error()),
                        "unchanged", f.unchanged()))
                .toList();
        String status = failures.isEmpty() ? "ok" : outcome.restored().isEmpty() ? "failed" : "partial";
        return ResponseEntity.ok(java.util.Map.of("status", status, "restored", outcome.restored(), "failures", failures));
    }

    /**
     * 停止一个正在跑的子任务（长任务可控：只掐这一个子任务，主循环继续）。
     *
     * <p>与 /cancel/{conversationId} 的区别：那个掐整轮生成，这个只掐一个 dispatch_subtask，
     * 主循环会拿到「用户停了这个子任务」的结果继续往下走——所以<b>不打运行状态点</b>：
     * 会话仍是 RUNNING，没有新增终止分支（PR#173 契约要求的 mark 只针对轮次终态）。
     *
     * <p>文案只说「正在停止」：cancel(true) 打不断已经发出去的 HTTP 调用，
     * 最坏浪费一次在途 LLM 调用后才真正停下（见 SubAgentService#cancel）。
     */
    @PostMapping("/subtask/cancel")
    public ResponseEntity<?> cancelSubtask(@RequestBody SubtaskCancelRequest request,
                                           @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (!canUseConversation(request.getConversationId(), userId)) {
            return ResponseEntity.status(403).body("{\"status\":\"error\", \"message\":\"" +
                    LangText.of("无权操作该会话", "You do not have permission for this conversation") + "\"}");
        }
        // 第二道校验在服务里：子任务必须登记在这个会话名下（光有会话权限还不够）
        boolean requested = subAgentService.cancel(request.getSubtaskId(), request.getConversationId());
        if (!requested) {
            return ResponseEntity.status(404)
                    .body("{\"status\":\"error\", \"message\":\"" +
                            LangText.of("该子任务已经结束，无需停止", "This subtask has already finished; no need to stop it") + "\"}");
        }
        log.info("Subtask cancel requested: conv={}, subtask={}, user={}",
                request.getConversationId(), request.getSubtaskId(), userId);
        return ResponseEntity.ok().body("{\"status\":\"ok\", \"message\":\"" +
                LangText.of("正在停止该子任务", "Stopping this subtask") + "\"}");
    }

    /**
     * 停止一个正在跑的后台任务（PPT 生成等）。
     *
     * <p>{@code BackgroundTaskService.cancelTask} 早就实现完整，但全仓一个调用方都没有——
     * 前端的进度卡因此只能干等到超时。本端点把它接上。
     *
     * <p>同样只说「正在停止」：取消只改任务簿记并广播 background_task_complete，
     * 已经交给 pptx-service 的活儿会继续跑完、文件照样落盘。
     */
    @PostMapping("/tasks/cancel")
    public ResponseEntity<?> cancelBackgroundTask(@RequestBody TaskCancelRequest request,
                                                  @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (!canUseConversation(request.getConversationId(), userId)) {
            return ResponseEntity.status(403).body("{\"status\":\"error\", \"message\":\"" +
                    LangText.of("无权操作该会话", "You do not have permission for this conversation") + "\"}");
        }
        boolean cancelled = backgroundTaskService.cancelTask(request.getTaskId(), request.getConversationId());
        if (!cancelled) {
            return ResponseEntity.status(404)
                    .body("{\"status\":\"error\", \"message\":\"" +
                            LangText.of("该任务已经结束，无需停止", "This task has already finished; no need to stop it") + "\"}");
        }
        log.info("Background task cancel requested: conv={}, task={}, user={}",
                request.getConversationId(), request.getTaskId(), userId);
        return ResponseEntity.ok().body("{\"status\":\"ok\", \"message\":\"" +
                LangText.of("正在停止该任务", "Stopping this task") + "\"}");
    }

    /**
     * 获取指定会话中当前活跃的后台任务。
     * 用于前端断线重连后恢复进度条显示。
     */
    @GetMapping("/tasks/active")
    public ResponseEntity<?> getActiveTasks(@RequestParam String conversationId,
                                            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        // 归属校验：任务信息带文件名与进度描述，不能按会话 ID 裸查
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (!canUseConversation(conversationId, userId)) {
            return ResponseEntity.status(403).body("{\"status\":\"error\", \"message\":\"" +
                    LangText.of("无权操作该会话", "You do not have permission for this conversation") + "\"}");
        }
        try {
            // Get active tasks from BackgroundTaskService
            java.util.List<com.checkba.model.ai.TaskInfo> tasks = 
                backgroundTaskService.getActiveTasksForConversation(conversationId);
            
            return ResponseEntity.ok(tasks);
        } catch (Exception e) {
            log.error("Failed to get active tasks", e);
            return ResponseEntity.status(500).body("{\"status\":\"error\", \"message\":\"Failed to get tasks\"}");
        }
    }

    /**
     * 回退到某条消息并编辑重发（edit-and-resend）：目标消息<b>连同其后</b>一起删。
     *
     * <p>删之前先把原路径整条存成一条「… · 回退前存档」的新会话——永不静默销毁用户数据。
     * 存档与截断在服务层同一个事务里，存档没成就不截断。
     */
    @PostMapping("/history/rollback")
    public ResponseEntity<?> rollbackHistory(@RequestBody RollbackRequest request,
                                             @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        // 解析一律交给 AuthController：它自己处理 null（local-mode 免登时解析为本机用户）。
        // 这里原本写成 sessionId != null ? … : null，于是整个桌面端——local-mode 根本不发
        // 这个头——回退恒 403。这条与 D-02/D-03 是彼此独立的第三个缺陷，同一个端点上。
        Long userId = AuthController.getUserIdFromSession(sessionId);
        // 归属校验：此前 userId 为 null 也会执行截断（破坏性），且不校验会话归属
        if (userId == null || !messageService.isConversationOwnedBy(request.getConversationId(), userId)) {
            return ResponseEntity.status(403).body("{\"status\":\"error\", \"message\":\"" +
                    LangText.of("无权操作该会话", "You do not have permission for this conversation") + "\"}");
        }
        // 运行中截断会让编排器把已删除的 assistant 行重新插到截断点之后，且工具仍在改文档
        if (agentOrchestrator.hasActiveRun(request.getConversationId())) {
            return ResponseEntity.status(409).body("{\"status\":\"error\", \"message\":\"" + LangText.of(
                    "当前对话仍在运行，请先停止",
                    "This conversation is still running; stop it first") + "\"}");
        }
        Long messageId;
        try {
            messageId = parseMessageId(request.getMessageId());
        } catch (NumberFormatException bad) {
            // 前端自造的 msg-<毫秒>-<序号> 走到这里：说明这条消息还没落库，而调用方也没给
            // clientRequestId。回一句用户读得懂的话，别让它变成「服务器内部错误」。
            log.info("Rollback with a non-numeric messageId: conv={}, raw={}",
                    request.getConversationId(), request.getMessageId());
            return ResponseEntity.badRequest().body("{\"status\":\"error\", \"message\":\"" + LangText.of(
                    "无法定位这条消息，请刷新后重试",
                    "Could not locate that message. Refresh and try again.") + "\"}");
        }
        log.info("Rollback request: conv={}, msgId={}, clientReq={}, user={}", request.getConversationId(),
                messageId, request.getClientRequestId(), userId);

        try {
            String archived = messageService.rollbackWithArchive(request.getConversationId(), messageId,
                    request.getClientRequestId(), userId);
            return ResponseEntity.ok().body("{\"status\":\"ok\", \"archivedConversationId\":\"" + archived + "\"}");
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body("{\"status\":\"error\", \"message\":\"" + e.getMessage() + "\"}");
        } catch (Exception e) {
            log.error("Rollback failed", e);
            return ResponseEntity.status(500).body("{\"status\":\"error\", \"message\":\"Internal Error\"}");
        }
    }

    /** 空白 = 没给（交给 clientRequestId 定位）；非数字 = 前端自造的气泡 id，抛给调用方回 400。 */
    private static Long parseMessageId(String raw) {
        if (raw == null || raw.isBlank()) return null;
        return Long.valueOf(raw.trim());
    }

    /**
     * 执行 PPT 生成 (由前端 UI 确认后调用)
     */
    @PostMapping("/ppt/generate")
    public ResponseEntity<?> performPptGeneration(@RequestBody PptGenerationRequest request,
                                               @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        // 越权校验：此前未登录会顶着写死的 10001 号用户往请求体给定的项目里写文件
        if (userId == null) {
            return ResponseEntity.status(401).body("{\"status\":\"error\", \"message\":\"" +
                    LangText.of("请先登录", "Please sign in first") + "\"}");
        }
        if (rateLimiter != null) rateLimiter.check(com.checkba.service.UserRateLimiter.Kind.CHAT, userId);
        if (request.getProjectId() == null || !projectMemberService.hasWritePermission(request.getProjectId(), userId)
                || fileAccess.isClient(request.getProjectId(), userId)) {
            return ResponseEntity.status(403).body("{\"status\":\"error\", \"message\":\"" +
                    LangText.of("无权写入该项目", "You do not have write access to this project") + "\"}");
        }

        final boolean authorizedOfficial;
        boolean hasPermit = request.getOfficialPermit() != null && !request.getOfficialPermit().isBlank();
        boolean ownWithoutImage = com.checkba.service.ai.own.OfficialImageConfirmation.isOwnAccountWithoutImage(ownAiRouting);
        if (hasPermit || ownWithoutImage) {
            String currentProviderId = ownAiRouting == null ? "" : ownAiRouting.activeProviderId();
            com.checkba.service.ai.own.OfficialImagePermits.Scope expected =
                    com.checkba.service.ai.own.OfficialImagePermits.Scope.forDeck(
                            userId,
                            request.getProjectId(),
                            request.getConversationId(),
                            currentProviderId,
                            request.getTopic(),
                            request.getParentId(),
                            request.getFileName(),
                            request.getStyle(),
                            request.getLanguage());
            // Ask before the permit is taken: after "agree" the same request goes on with the same permit.
            // Inside the official scope, because outside it the check looks at the user's own account and passes.
            if (ownWithoutImage && officialImagePermits != null
                    && officialImagePermits.holds(request.getOfficialPermit(), expected)) {
                com.checkba.service.ai.own.OfficialImagePermits.runAuthorizedOfficial(
                        () -> chatModelFactory.requireImageConsent(userId));
            }
            boolean consumed = officialImagePermits != null
                    && officialImagePermits.consume(request.getOfficialPermit(), expected);
            if (!ownWithoutImage || !consumed) {
                return ResponseEntity.status(409).body(java.util.Map.of(
                        "status", "error",
                        "reason", com.checkba.service.ai.own.OfficialImageConfirmation.REASON_OFFICIAL_PERMIT_INVALID,
                        "message", com.checkba.service.ai.own.OfficialImageConfirmation.permitInvalidMessage()));
            }
            // Inside the official scope: outside it the check looks at the user's own account and passes without checking
            com.checkba.service.ai.own.OfficialImagePermits.runAuthorizedOfficial(
                    () -> chatModelFactory.ensurePaidAccess(userId));
            authorizedOfficial = true;
        } else {
            authorizedOfficial = false;
        }

        if (!authorizedOfficial) chatModelFactory.ensurePaidAccess(userId);

        log.info("Received PPT Generation Request: topic={}, editable={}", LogSafe.chars(request.getTopic()), request.isExportEditable());
        
        // Create final variable for lambda capture
        final Long effectiveUserId = userId;
        
        // 界面语言只在本请求线程上：带到后台线程，生成结果与回复文案才跟随界面语言（dev-board#2886）
        final String uiLanguage = com.checkba.service.AppLanguageScope.current();

        starter.userAsked("pptx-service", "mineru-service");
        // Asynchronous execution via PptxTools (which handles background task creation internally)
        // 平台通道按用户计费：后台线程上显式建立身份作用域，否则多租户下取不到 key
        java.util.concurrent.CompletableFuture.runAsync(() -> com.checkba.service.AppLanguageScope.run(uiLanguage, () ->
            com.checkba.service.ai.PlatformAiUserScope.run(effectiveUserId, () -> {
                try {
                    java.util.function.Supplier<String> task = () -> pptxTools.performPptGenerationWithProgress(
                        request.getTopic(),
                        request.getProjectId(),
                        request.getParentId(),
                        request.getFileName(),
                        request.getStyle(),
                        request.getLanguage(),
                        request.getModelId(),
                        request.getConversationId(),
                        effectiveUserId,
                        request.isExportEditable()
                    );
                    String outcome = authorizedOfficial
                            ? com.checkba.service.ai.own.OfficialImagePermits.callAuthorizedOfficial(task)
                            : task.get();
                    persistPptOutcome(request, effectiveUserId, outcome);
                    notifyPptResult(request.getConversationId(), request.getProjectId(), request.isExportEditable(),
                            outcome, false, null);
                } catch (com.checkba.service.account.AccountException e) {
                    persistPptOutcome(request, effectiveUserId, e.getMessage());
                    if (request.getConversationId() != null) {
                        sseEmitterService.send(request.getConversationId(), "account_action_required",
                                cn.hutool.json.JSONUtil.toJsonStr(com.checkba.service.account.AccountRequired.envelope(e)));
                    }
                    notifyPptResult(request.getConversationId(), request.getProjectId(), request.isExportEditable(),
                            null, false, "ACCOUNT");
                } catch (RuntimeException e) {
                    // 任何没接住的异常也要让对话里立刻知道没生成，不能停在「正在生成」
                    log.error("PPT generation crashed", com.checkba.util.LogSafe.trace(e));
                    notifyPptResult(request.getConversationId(), request.getProjectId(), request.isExportEditable(),
                            null, false, "UNKNOWN");
                }
            })), pptExecutor());

        return ResponseEntity.ok().body("{\"status\":\"ok\", \"message\":\"PPT generation started\"}");
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ai.tools.PptxMissingPagesService pptxMissingPagesService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ai.own.OwnAiRouting ownAiRouting;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ai.own.OfficialImagePermits officialImagePermits;

    /**
     * 只重新生成缺图的页（部分生成的演示文稿），再整份存回同一个文件。结果同样经 {@code ppt_generation_result} 推送。
     */
    @PostMapping("/ppt/retry-missing")
    public ResponseEntity<?> retryMissingPptPages(@RequestBody PptRetryRequest request,
                                                  @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) {
            return ResponseEntity.status(401).body(pptError(LangText.of("请先登录", "Please sign in first")));
        }
        if (rateLimiter != null) rateLimiter.check(com.checkba.service.UserRateLimiter.Kind.CHAT, userId);
        if (request.getProjectId() == null || !projectMemberService.hasWritePermission(request.getProjectId(), userId)
                || fileAccess.isClient(request.getProjectId(), userId)) {
            return ResponseEntity.status(403).body(pptError(LangText.of("无权写入该项目", "You do not have write access to this project")));
        }
        if (request.getConversationId() != null && !canUseConversation(request.getConversationId(), userId)) {
            return ResponseEntity.status(403).body(pptError(LangText.of("无权使用该会话", "You cannot use this conversation")));
        }
        if (pptxMissingPagesService == null
                || pptxMissingPagesService.serviceProjectOf(request.getProjectId(), request.getFileId()) == null) {
            return ResponseEntity.status(404).body(pptError(LangText.of(
                    "找不到这份演示文稿的生成记录，没法只补缺的页；可以重新生成整份",
                    "This presentation's generation record was not found, so the missing slides cannot be redone alone; generate the whole deck again")));
        }

        final boolean authorizedOfficial;
        boolean hasPermit = request.getOfficialPermit() != null && !request.getOfficialPermit().isBlank();
        boolean ownWithoutImage = com.checkba.service.ai.own.OfficialImageConfirmation.isOwnAccountWithoutImage(ownAiRouting);
        if (hasPermit || ownWithoutImage) {
            String providerId = ownAiRouting == null ? "" : ownAiRouting.activeProviderId();
            com.checkba.service.ai.own.OfficialImagePermits.Scope retryScope =
                    com.checkba.service.ai.own.OfficialImagePermits.Scope.forRetry(
                            userId,
                            request.getProjectId(),
                            request.getConversationId(),
                            providerId,
                            request.getFileId(),
                            request.isExportEditable(),
                            request.getLanguage());
            if (!hasPermit) {
                if (officialImagePermits == null) {
                    return ResponseEntity.status(409).body(java.util.Map.of(
                            "status", "error",
                            "reason", com.checkba.service.ai.own.OfficialImageConfirmation.REASON_OFFICIAL_PERMIT_INVALID,
                            "message", com.checkba.service.ai.own.OfficialImageConfirmation.permitInvalidMessage()));
                }
                String issuedPermit = officialImagePermits.issue(retryScope);
                java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
                body.put("status", "error");
                body.put("reason", com.checkba.service.ai.own.OfficialImageConfirmation.REASON_OFFICIAL_IMAGE_REQUIRED);
                body.put("officialPermit", issuedPermit);
                body.put("provider", providerId);
                body.put("message", com.checkba.service.ai.own.OfficialImageConfirmation.retryImageRequiredMessage(providerId));
                return ResponseEntity.status(409).body(body);
            }
            // Ask before the permit is taken: after "agree" the same request goes on with the same permit.
            // Inside the official scope, because outside it the check looks at the user's own account and passes.
            if (ownWithoutImage && officialImagePermits != null
                    && officialImagePermits.holds(request.getOfficialPermit(), retryScope)) {
                com.checkba.service.ai.own.OfficialImagePermits.runAuthorizedOfficial(
                        () -> chatModelFactory.requireImageConsent(userId));
            }
            boolean consumed = officialImagePermits != null
                    && officialImagePermits.consume(request.getOfficialPermit(), retryScope);
            if (!ownWithoutImage || !consumed) {
                return ResponseEntity.status(409).body(java.util.Map.of(
                        "status", "error",
                        "reason", com.checkba.service.ai.own.OfficialImageConfirmation.REASON_OFFICIAL_PERMIT_INVALID,
                        "message", com.checkba.service.ai.own.OfficialImageConfirmation.permitInvalidMessage()));
            }
            // Inside the official scope: outside it the check looks at the user's own account and passes without checking
            com.checkba.service.ai.own.OfficialImagePermits.runAuthorizedOfficial(
                    () -> chatModelFactory.ensurePaidAccess(userId));
            authorizedOfficial = true;
        } else {
            authorizedOfficial = false;
        }

        if (!authorizedOfficial) chatModelFactory.ensurePaidAccess(userId);
        final Long effectiveUserId = userId;
        final String uiLanguage = com.checkba.service.AppLanguageScope.current();
        starter.userAsked("pptx-service", "mineru-service");
        java.util.concurrent.CompletableFuture.runAsync(() -> com.checkba.service.AppLanguageScope.run(uiLanguage, () ->
            com.checkba.service.ai.PlatformAiUserScope.run(effectiveUserId, () -> {
                try {
                    java.util.function.Supplier<String> retryTask = () -> pptxMissingPagesService.retry(
                            request.getProjectId(), request.getFileId(),
                            request.getConversationId(), effectiveUserId, request.isExportEditable(), request.getLanguage());
                    String outcome = authorizedOfficial
                            ? com.checkba.service.ai.own.OfficialImagePermits.callAuthorizedOfficial(retryTask)
                            : retryTask.get();
                    persistPptRetryOutcome(request, effectiveUserId, outcome);
                    notifyPptResult(request.getConversationId(), request.getProjectId(), request.isExportEditable(),
                            outcome, true, null);
                } catch (com.checkba.service.account.AccountException e) {
                    if (request.getConversationId() != null) {
                        sseEmitterService.send(request.getConversationId(), "account_action_required",
                                cn.hutool.json.JSONUtil.toJsonStr(com.checkba.service.account.AccountRequired.envelope(e)));
                    }
                    notifyPptResult(request.getConversationId(), request.getProjectId(), request.isExportEditable(),
                            null, true, "ACCOUNT");
                } catch (RuntimeException e) {
                    log.error("PPT missing-page retry crashed", com.checkba.util.LogSafe.trace(e));
                    notifyPptResult(request.getConversationId(), request.getProjectId(), request.isExportEditable(),
                            null, true, "UNKNOWN");
                }
            })), pptExecutor());
        return ResponseEntity.ok().body("{\"status\":\"ok\"}");
    }

    /** 补页结果也落一条消息：重开对话能看到结果，模型下一轮也知道新文件（契约 D）。 */
    private void persistPptRetryOutcome(PptRetryRequest request, Long userId, String outcome) {
        if (request.getConversationId() == null || outcome == null || outcome.isBlank()) return;
        try {
            var p = com.checkba.service.ai.PptOutcome.payload(outcome, null);
            String display = "partial".equals(p.get("status"))
                    ? com.checkba.service.ai.PptOutcome.partialDisplay(outcome)
                    : "succeeded".equals(p.get("status"))
                    ? LangText.of("缺的页已补上，另存为“" + p.get("fileName") + "”，原文件没有改动。",
                            "The missing slides were added and saved as “" + p.get("fileName") + "”; the original file was not changed.")
                    : outcome.split("\n", 2)[0].trim();
            messageService.saveMessage(String.valueOf(request.getProjectId()), userId,
                    request.getConversationId(), "ASSISTANT", outcome, display);
        } catch (Exception e) {
            log.warn("PPT 补页结果落库失败（不影响已生成的文件）: {}", LogSafe.why(e));
        }
    }

    private static String pptError(String message) {
        return cn.hutool.json.JSONUtil.toJsonStr(java.util.Map.of("status", "error", "message", message));
    }

    /**
     * 生成（或补页）结束后马上告诉对话：成功 / 部分生成 / 没生成及原因代码。此前只落库，界面一直停在
     * 「正在生成」，要从历史里重新打开才看得到失败。
     */
    void notifyPptResult(String conversationId, Long projectId, boolean exportEditable, String outcome,
                         boolean retryOf, String forcedCode) {
        if (conversationId == null) return;
        try {
            java.util.Map<String, Object> payload = new java.util.LinkedHashMap<>();
            payload.put("conversationId", conversationId);
            payload.put("taskId", null);
            payload.putAll(com.checkba.service.ai.PptOutcome.payload(outcome,
                    com.checkba.service.pack.PackText.get("pptComponentOutdated")));
            if (forcedCode != null) {
                payload.put("status", "failed");
                payload.put("code", forcedCode);
            }
            payload.put("projectId", projectId);
            payload.put("exportEditable", exportEditable);
            payload.put("retryOf", retryOf);
            sseEmitterService.send(conversationId, com.checkba.service.ai.PptOutcome.EVENT,
                    cn.hutool.json.JSONUtil.toJsonStr(cn.hutool.json.JSONUtil.parseObj(payload,
                            cn.hutool.json.JSONConfig.create().setIgnoreNullValue(false))));
        } catch (Exception e) {
            log.warn("PPT result notice failed: {}", com.checkba.util.LogSafe.why(e));
        }
    }

    /**
     * PPT 生成结束后把结果落成一条 ASSISTANT 消息。
     *
     * <p>此前这段返回文本被整个丢弃：文件确实生成了，但对话历史里一个字都没有。
     * 后果有两条——① 主 Agent 完全不知道这个文件存在，用户下一句「把刚生成的 PPT 改一下」
     * 它只能重新列文件猜；② 刷新页面后用户自己也看不出发生过什么（进度卡是内存态）。
     *
     * <p>用契约 D 的双通道：{@code content} 给模型（fileId、PPTX 服务项目 ID、可编辑与否、
     * 后续可用工具全在里面），{@code displayContent} 给用户一句人话——那段带工具名的长文本
     * 直接进气泡是机器口吻。落库失败只 log：PPT 已经生成好了，不能因为记一笔失败而报错。
     */
    private void persistPptOutcome(PptGenerationRequest request, Long userId, String outcome) {
        if (request.getConversationId() == null || outcome == null || outcome.isBlank()) {
            return;
        }
        try {
            boolean ok = outcome.startsWith("PPTX 生成成功");
            String label = request.getFileName() != null && !request.getFileName().isBlank()
                    ? request.getFileName()
                    : brief(request.getTopic(), 30);
            // 名字被占用时存成了带序号的新文件：用户看的这句必须是实际文件名
            String renamed = outcome.lines().filter(l -> l.startsWith(com.checkba.service.ai.tools.PptxTools.RENAMED_LINE)).findFirst()
                    .map(l -> l.substring(com.checkba.service.ai.tools.PptxTools.RENAMED_LINE.length())).orElse(null);
            // 失败时首行本来就是可读中文（「PPTX 生成失败: …」/「错误：…」），直接当显示文案
            String display = ok && renamed != null
                    ? LangText.of("已生成 PPT。" + renamed + "可以直接打开，也可以让我继续修改。",
                            "PPT generated. " + renamed + " You can open it directly, or ask me to keep editing it.")
                    : ok
                    ? LangText.of("已生成 PPT：" + label + "。文件已放入项目文件树，可以直接打开，也可以让我继续修改。",
                            "PPT generated: " + label + ". The file has been added to the project file tree — you can open it directly, or ask me to keep editing it.")
                    : outcome.startsWith("PPTX 部分生成")
                    ? com.checkba.service.ai.PptOutcome.partialDisplay(outcome)
                    : outcome.split("\n", 2)[0].trim();
            messageService.saveMessage(String.valueOf(request.getProjectId()), userId,
                    request.getConversationId(), "ASSISTANT", outcome, display);
        } catch (Exception e) {
            log.warn("PPT 生成结果落库失败（不影响已生成的文件）: {}", LogSafe.why(e));
        }
    }

    private String brief(String text, int max) {
        if (text == null) {
            return "";
        }
        String oneLine = text.replaceAll("\\s+", " ").trim();
        return oneLine.length() > max ? oneLine.substring(0, max) + "…" : oneLine;
    }

    /** 子任务停止请求体（两个字段都必填：会话用来鉴权，subtaskId 指定停哪一个） */
    @Data
    public static class SubtaskCancelRequest {
        private String conversationId;
        private String subtaskId;
    }

    /** 后台任务停止请求体（同上，taskId 是 registerTask 返回的 UUID） */
    @Data
    public static class TaskCancelRequest {
        private String conversationId;
        private String taskId;
    }

    @Data
    public static class PptRetryRequest {
        private String conversationId;
        private Long projectId;
        private Long fileId;
        private boolean exportEditable;
        private String language;
        private String officialPermit;
    }

    @Data
    public static class PptGenerationRequest {
        private String topic;
        private Long projectId;
        private Long parentId;
        private String fileName;
        private String style;
        private String language;
        private String modelId;
        private String conversationId;
        private boolean exportEditable;
        private String officialPermit;
    }

    /**
     * 回退（edit-and-resend）请求体。两个定位键任给其一，都给时主键优先。
     *
     * <p><b>messageId 是 String 而不是 Long</b>：本次会话内刚发出的气泡，前端手上只有自造的
     * {@code msg-<毫秒>-<序号>}，声明成 Long 时 Jackson 在进 handler 之前就把整个请求拒了，
     * 用户看到的是「回退失败: 服务器内部错误」，而前端的界面回退、回填输入框、刷新历史
     * 三步全部跳过——最想用这个按钮的时刻它必定失灵（审查 D-02）。现在非数字会走到
     * handler 里，拿到一句说明白的 400。
     */
    @Data
    public static class RollbackRequest {
        private String conversationId;
        /** 目标消息的 project_ai_message 主键（十进制串）；本次会话内刚发的消息还没有主键，留空用下面那个。 */
        private String messageId;
        /** 客户端幂等键：发之前就有，live 气泡靠它定位（见 ProjectAiMessage#clientRequestId）。 */
        private String clientRequestId;

        public String getConversationId() { return conversationId; }
        public void setConversationId(String conversationId) { this.conversationId = conversationId; }
        public String getMessageId() { return messageId; }
        public void setMessageId(String messageId) { this.messageId = messageId; }
        public String getClientRequestId() { return clientRequestId; }
        public void setClientRequestId(String clientRequestId) { this.clientRequestId = clientRequestId; }
    }
    
    public static class AgentChatRequest {
        private Long projectId;
        private String conversationId;
        private String conversationScope;
        private String message;
        /**
         * 可选：这条消息在用户气泡里显示的文本（契约 D「发送内容 ≠ 显示内容」）。
         * 落库进 project_ai_message.display_content；<b>模型永远只看 message</b>。
         * 缺省 null = 与本字段不存在时完全一致（存量客户端不受影响）。
         *
         * <p>用途：点一个按钮/选项时，message 要带模型需要的细节（如计划审批卡回喂的
         * 「已修订 N 处 + 修订版全文」），displayText 只给用户一句人话（「按此推进」）。
         * 反问的选项本来就短、像用户自己打的，message 直接用选项原文、本字段可省。
         */
        private String displayText;
        private String model; // e.g. "anthropic/claude-3.5-sonnet"
        private String mode;  // Agent 模式: ASK, PLAN, AGENT (默认 AGENT)
        private java.util.List<String> fileIds; // Legacy: Context files to inject 
        private java.util.List<ContextItem> contextItems; // New: Full context metadata
        private ContextItem activeContext; // NEW: Auto-detected active tab (current document)
        /** 可选：用户眼前开着的是助理写在自己工作区里的文件（dev-board#2588）。它不属于这个案件，不作 activeContext 带来。 */
        private boolean assistantFileOpen;
        /**
         * 这一轮是从手机或网页远程发起的（dev-board#1918）：只读，见 {@code RemoteTurnPolicy}。随收件箱落库，重试、排队、重启续跑都还在。
         * 由 {@code RemoteTurnPolicy.prepare} 置位；客户端自己带 true 只会收紧它自己这一轮。
         */
        private boolean remoteReadOnly;
        /** 远程回答的是哪一道提问，由 {@code RemoteChatTurns} 写入；同一编号重发时核对，别的地方不用。 */
        private String remoteQuestionId;
        /**
         * @deprecated 单选时代的字段，已收编为「只有一项的 {@link #skillIds}」。
         * 保留只为兼容不发 skillIds 的存量客户端；新客户端一律用 skillIds。
         */
        @Deprecated
        private String pinnedSkillId;
        /**
         * 可选：用户在对话面板里主动选择的 Skill id 列表，本轮<b>强制生效</b>——
         * 同时注入 prompt 与参与工具可见性（两者口径同源，见 SkillRouter.activateForTurn）。
         *
         * <p>与触发词自动命中取<b>并集</b>；无效 id（不存在/已停用/当前语言不可用）静默忽略。
         * <b>无状态</b>：后端不持久化，前端每次请求携带——用户勾掉一个，下一条消息就真的不带它。
         * ASK 模式下整体不生效（该模式不传工具、也不注入 skill 指引）。
         */
        private java.util.List<String> skillIds;
        /** Explicit per-submission opt-in; persisted with inbox payload, absent on old clients means off. */
        @com.fasterxml.jackson.databind.annotation.JsonDeserialize(using = DecisionOptInDeserializer.class)
        private boolean decisionAssistEnabled;
        /**
         * 可选：客户端文档编辑能力（lowa / office / none / web，Phase C；web 见 W1）。
         * 缺省按 lowa 处理，兼容不发送该字段的存量主前端；网页来源的请求一律按 web。
         */
        private String clientCapability;
        /**
         * 可选：clientCapability=office 时的宿主家族（office / wps，缺省 office）。
         * 只用于对话镜像的来源标注（dev-board#298），不参与工具可见性过滤——
         * 两家族的 office_command 契约同构。
         */
        private String officeFamily;
        /**
         * 可选：clientCapability=office 时的宿主细分（word / excel / powerpoint）。
         * 缺省按 word 处理，兼容不发送该字段的存量 Word 插件。
         */
        private String officeHost;
        /**
         * 可选：本轮的界面语言（zh-CN / en-US，容忍 zh / en / en-GB 等写法）。
         *
         * <p>语言必须随请求体走而不是只靠 {@code X-App-Language} 请求头：编排循环跑在
         * taskExecutor 池线程上，HTTP 线程上的 {@link com.checkba.service.AppLanguageScope}
         * 不跟着过去；而且请求体会被 AgentInbox 持久化，排队/续跑的那一轮照样说对语言。
         * 缺省 null = 回落全局 {@code app.language}，桌面端行为不变。
         */
        private String appLanguage;
        /** Running conversations default to steering; queue defers until a successful run finish. */
        private String submissionMode;
        /** Reasoning level the user picked for the model (low/medium/high); null = automatic. */
        private String reasoningEffort;
        /** Optional per-conversation AI account override ("official" or an OwnAiProvider id). */
        private String ownAccountProvider;
        /** Optional idempotency key scoped to conversation + authenticated user. */
        private String clientRequestId;

        public Long getProjectId() { return projectId; }
        public void setProjectId(Long projectId) { this.projectId = projectId; }
        public String getConversationScope() { return conversationScope; }
        public void setConversationScope(String conversationScope) { this.conversationScope = conversationScope; }
        public String getConversationId() { return conversationId; }
        public void setConversationId(String conversationId) { this.conversationId = conversationId; }
        public String getMessage() { return message; }
        public void setMessage(String message) { this.message = message; }
        public String getDisplayText() { return displayText; }
        public void setDisplayText(String displayText) { this.displayText = displayText; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public String getMode() { return mode; }
        public void setMode(String mode) { this.mode = mode; }
        /**
         * 获取解析后的 AgentMode 枚举。
         * 默认返回 AGENT 模式。
         */
        public AgentMode getAgentMode() { return AgentMode.fromString(mode); }
        public java.util.List<String> getFileIds() { return fileIds; }
        public void setFileIds(java.util.List<String> fileIds) { this.fileIds = fileIds; }
        public java.util.List<ContextItem> getContextItems() { return contextItems; }
        public void setContextItems(java.util.List<ContextItem> contextItems) { this.contextItems = contextItems; }
        public ContextItem getActiveContext() { return activeContext; }
        public void setActiveContext(ContextItem activeContext) { this.activeContext = activeContext; }
        @Deprecated
        public String getPinnedSkillId() { return pinnedSkillId; }
        @Deprecated
        public void setPinnedSkillId(String pinnedSkillId) { this.pinnedSkillId = pinnedSkillId; }
        public java.util.List<String> getSkillIds() { return skillIds; }
        public void setSkillIds(java.util.List<String> skillIds) { this.skillIds = skillIds; }
        public boolean isAssistantFileOpen() { return assistantFileOpen; }
        public void setAssistantFileOpen(boolean assistantFileOpen) { this.assistantFileOpen = assistantFileOpen; }
        public boolean isRemoteReadOnly() { return remoteReadOnly; }
        public void setRemoteReadOnly(boolean remoteReadOnly) { this.remoteReadOnly = remoteReadOnly; }
        public String getRemoteQuestionId() { return remoteQuestionId; }
        public void setRemoteQuestionId(String remoteQuestionId) { this.remoteQuestionId = remoteQuestionId; }
        public boolean isDecisionAssistEnabled() { return decisionAssistEnabled; }
        /** X39：接着写上一条中途断开的回答（不新建用户消息，续写追加到同一条回答）。 */
        private boolean continueTurn;
        public boolean isContinueTurn() { return continueTurn; }
        public void setContinueTurn(boolean continueTurn) { this.continueTurn = continueTurn; }
        public void setDecisionAssistEnabled(boolean decisionAssistEnabled) { this.decisionAssistEnabled = decisionAssistEnabled; }

        /** Consent accepts JSON booleans only; Jackson's usual string/number coercion must not opt in. */
        public static class DecisionOptInDeserializer extends com.fasterxml.jackson.databind.JsonDeserializer<Boolean> {
            @Override
            public Boolean deserialize(com.fasterxml.jackson.core.JsonParser parser,
                                       com.fasterxml.jackson.databind.DeserializationContext context) throws java.io.IOException {
                if (parser.currentToken() == com.fasterxml.jackson.core.JsonToken.VALUE_TRUE) return true;
                if (parser.currentToken() == com.fasterxml.jackson.core.JsonToken.VALUE_FALSE) return false;
                throw com.fasterxml.jackson.databind.JsonMappingException.from(parser,
                        "decisionAssistEnabled must be a JSON boolean");
            }

            @Override
            public Boolean getNullValue(com.fasterxml.jackson.databind.DeserializationContext context) {
                return false;
            }
        }
        public String getClientCapability() { return clientCapability; }
        public void setClientCapability(String clientCapability) { this.clientCapability = clientCapability; }
        public String getOfficeHost() { return officeHost; }
        public void setOfficeHost(String officeHost) { this.officeHost = officeHost; }
        public String getOfficeFamily() { return officeFamily; }
        public void setOfficeFamily(String officeFamily) { this.officeFamily = officeFamily; }
        public String getAppLanguage() { return appLanguage; }
        public void setAppLanguage(String appLanguage) { this.appLanguage = appLanguage; }
        public String getSubmissionMode() { return submissionMode; }
        public void setSubmissionMode(String submissionMode) { this.submissionMode = submissionMode; }
        public String getReasoningEffort() { return reasoningEffort; }
        public void setReasoningEffort(String reasoningEffort) { this.reasoningEffort = reasoningEffort; }
        public String getOwnAccountProvider() { return ownAccountProvider; }
        public void setOwnAccountProvider(String ownAccountProvider) { this.ownAccountProvider = ownAccountProvider; }
        public String getClientRequestId() { return clientRequestId; }
        public void setClientRequestId(String clientRequestId) { this.clientRequestId = clientRequestId; }
    }
    
    /**
     * Context item representing a file or folder provided by user.
     */
    public static class ContextItem {
        private String id;
        private String name;
        @com.fasterxml.jackson.annotation.JsonProperty("isDir")
        private boolean isDir;
        private String fileType;
        /**
         * 可选：客户端随请求内联携带的文档正文（Office 插件场景——文档在客户端本地，
         * 后端没有对应 fileId 可读）。非空时上下文组装直接采用它，不再走 read_document。
         */
        private String inlineContent;
        /**
         * 可选：inlineContent 的 SHA-256 十六进制（Office 插件的「正文省传」）。
         * 同一会话内文档没变时客户端只上送本字段、不再重传整篇正文，
         * 后端凭它从 InlineContentCache 取回上一轮的正文；未命中即按「无内联正文」处理。
         */
        private String inlineContentHash;
        /**
         * 可选，只对 activeContext 有意义（dev-board#793 K14 ⑤）：客户端没能把当前文档落盘，
         * 磁盘上那份正文已经不是用户眼前看到的那份。
         *
         * <p>桌面端的自动保存是防抖的（最长 2.5 秒 + 一次导出上传），用户敲完一段话立刻回车问
         * 「我刚改的这段有没有问题」时，发送前的 flushSave 可能超时。此时注入磁盘上那份旧正文
         * 比不注入更坏——末位提醒还斩钉截铁地说「其正文已内联注入…可直接阅读分析」，
         * 模型会拿着改动之前的版本给结论。置 true 即只带壳，让模型走编辑器桥读实时正文。
         */
        private boolean staleBody;
        /**
         * 可选：用户在当前活跃文档中选中的文本片段（dev-board#1430）。
         * 非空时注入 volatileText 的 <active_selection> 并追加末位提醒，
         * 让模型直接针对该选区就地修订或解释，无需先花一轮工具调用去探测选区。
         */
        private String selectionText;
        /**
         * 可选：发送时在 Writer 里取到的「指针」。选区存在时 pointerAnchorId/pointerParagraphIndex 指向选区；
         * 无选区时 cursorParagraphText 是光标所在段落（pointer* 指向该段）。
         * 有 anchorId 就能一步 doc_replace_at_anchor，省掉先查找定位的一轮。
         */
        private String pointerAnchorId;
        private Integer pointerParagraphIndex;
        private String cursorParagraphText;

        /** 可选（dev-board#1479）：附件来自其他项目时的跨项目只读引用标注。 */
        private Long projectId;
        private String projectName;
        private Boolean readOnly;

        public Long getProjectId() { return projectId; }
        public void setProjectId(Long projectId) { this.projectId = projectId; }
        public String getProjectName() { return projectName; }
        public void setProjectName(String projectName) { this.projectName = projectName; }
        public Boolean getReadOnly() { return readOnly; }
        public void setReadOnly(Boolean readOnly) { this.readOnly = readOnly; }

        public boolean isStaleBody() { return staleBody; }
        public void setStaleBody(boolean staleBody) { this.staleBody = staleBody; }
        public String getSelectionText() { return selectionText; }
        public void setSelectionText(String selectionText) { this.selectionText = selectionText; }
        public String getPointerAnchorId() { return pointerAnchorId; }
        public void setPointerAnchorId(String pointerAnchorId) { this.pointerAnchorId = pointerAnchorId; }
        public Integer getPointerParagraphIndex() { return pointerParagraphIndex; }
        public void setPointerParagraphIndex(Integer pointerParagraphIndex) { this.pointerParagraphIndex = pointerParagraphIndex; }
        public String getCursorParagraphText() { return cursorParagraphText; }
        public void setCursorParagraphText(String cursorParagraphText) { this.cursorParagraphText = cursorParagraphText; }

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        @com.fasterxml.jackson.annotation.JsonProperty("isDir")
        public boolean isDir() { return isDir; }
        public void setIsDir(boolean isDir) { this.isDir = isDir; }
        public String getFileType() { return fileType; }
        public void setFileType(String fileType) { this.fileType = fileType; }
        public String getInlineContent() { return inlineContent; }
        public void setInlineContent(String inlineContent) { this.inlineContent = inlineContent; }
        public String getInlineContentHash() { return inlineContentHash; }
        public void setInlineContentHash(String inlineContentHash) { this.inlineContentHash = inlineContentHash; }
    }
}
