// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own.plan;

import com.checkba.service.ai.ContextAssemblerService;
import com.checkba.service.ai.ReasoningStreamingHandler;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.ai.tools.ToolContext;
import com.checkba.service.ai.tools.ToolContextHolder;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.image.Image;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Shared lifecycle manager for live subscription-plan conversation sessions across both
 * {@link CodexAppServer} and {@link ClaudeProcess}.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Strict per-{@code (userId, conversationId)} isolation — concurrent conversations and users
 *       never share MCP tokens, threads, processes, or tool-call queues.</li>
 *   <li>Every live session holds one random MCP token via {@link PlanMcpRegistry}, revoked
 *       immediately on {@link #release(String)}, cancellation, error, plan state change, or shutdown.</li>
 *   <li>Never executes tools inside the MCP layer; only bridges tool calls back to
 *       {@code AgentOrchestrator} and delivers orchestrator tool results back to the waiting CLI.</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(name = "security.local-mode", havingValue = "true") // needs PlanMcpEndpoint, which servers do not have
@Slf4j
public class PlanConversationManager {

    static final Duration DEFAULT_CODEX_BATCH_WINDOW = Duration.ofMillis(300);

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectMapper CANONICAL_JSON = JsonMapper.builder()
            .configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true)
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .build();
    private static final ObjectReader STRICT_JSON_READER = JSON.reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    public record ConversationScope(String conversationId, Long userId, Long projectId) {
    }

    private record SessionKey(Long userId, String conversationId) {
    }

    private record ResumeTail(
            int prefixEndIndex,
            String prefixFingerprint,
            List<String> aiToolCallIds,
            List<ToolExecutionResultMessage> toolResults,
            String trailingReminder
    ) {
    }

    private record BufferedClaudeResult(
            String toolUseId,
            String toolName,
            String canonicalArgs,
            PlanMcpRegistry.PlanToolResult outcome
    ) {
    }

    private record PendingCodexEntry(
            String callId,
            PlanMcpRegistry.PlanToolInvocation invocation
    ) {
    }

    private final PlanPrograms planPrograms;
    private final CodexAppServer codexAppServer;
    private final ClaudeProcess claudeProcess;
    private final PlanMcpRegistry mcpRegistry;
    private final PlanMcpEndpoint mcpEndpoint;
    private final Duration codexBatchWindow;
    private final Supplier<String> mcpUrlOverride;
    private final Map<SessionKey, LiveSession> activeSessions = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "awd-plan-batch-timer");
        t.setDaemon(true);
        return t;
    });

    @Autowired
    public PlanConversationManager(PlanPrograms planPrograms,
                                   CodexAppServer codexAppServer,
                                   ClaudeProcess claudeProcess,
                                   PlanMcpRegistry mcpRegistry,
                                   PlanMcpEndpoint mcpEndpoint) {
        this(planPrograms, codexAppServer, claudeProcess, mcpRegistry, mcpEndpoint,
                DEFAULT_CODEX_BATCH_WINDOW, null);
    }

    PlanConversationManager(PlanPrograms planPrograms,
                            CodexAppServer codexAppServer,
                            ClaudeProcess claudeProcess,
                            PlanMcpRegistry mcpRegistry,
                            PlanMcpEndpoint mcpEndpoint,
                            Duration codexBatchWindow,
                            Supplier<String> mcpUrlOverride) {
        this.planPrograms = Objects.requireNonNull(planPrograms, "planPrograms");
        this.codexAppServer = Objects.requireNonNull(codexAppServer, "codexAppServer");
        this.claudeProcess = Objects.requireNonNull(claudeProcess, "claudeProcess");
        this.mcpRegistry = Objects.requireNonNull(mcpRegistry, "mcpRegistry");
        this.mcpEndpoint = mcpEndpoint;
        this.codexBatchWindow = (codexBatchWindow == null || codexBatchWindow.isNegative())
                ? DEFAULT_CODEX_BATCH_WINDOW : codexBatchWindow;
        this.mcpUrlOverride = mcpUrlOverride;
        this.planPrograms.addChangeListener(this::releaseProvider);
    }

    public PlanChatModel modelFor(PlanProvider provider, String modelName) {
        return new PlanChatModel(provider, modelName, this, false, null);
    }

    PlanChatModel modelFor(PlanProvider provider, String modelName, Supplier<ConversationScope> scopeSupplier) {
        return new PlanChatModel(provider, modelName, this, false, scopeSupplier);
    }

    /**
     * Releases the live plan session and MCP token bound to {@code (userId, conversationId)} only,
     * leaving any other user's session with the same {@code conversationId} untouched.
     * Intended to be called from {@code AgentOrchestrator.endRun(guard.userId, guard.conversationId)}.
     */
    public void release(Long userId, String conversationId) {
        if (conversationId == null || conversationId.isBlank()) return;
        SessionKey key = new SessionKey(userId, conversationId);
        LiveSession session = activeSessions.remove(key);
        if (session != null) {
            session.close(false);
        }
        mcpRegistry.revokeConversation(userId, conversationId);
    }

    public void releaseProvider(PlanProvider provider) {
        if (provider == null) return;
        for (Map.Entry<SessionKey, LiveSession> entry : activeSessions.entrySet()) {
            if (entry.getValue().provider == provider) {
                if (activeSessions.remove(entry.getKey(), entry.getValue())) {
                    entry.getValue().close(false);
                }
            }
        }
    }

    @PreDestroy
    public void releaseAll() {
        for (Map.Entry<SessionKey, LiveSession> entry : activeSessions.entrySet()) {
            if (activeSessions.remove(entry.getKey(), entry.getValue())) {
                entry.getValue().close(false);
            }
        }
        mcpRegistry.revokeAll();
        scheduler.shutdownNow();
    }

    public int activeSessionCount() {
        return activeSessions.size();
    }

    private String resolveMcpUrl() {
        if (mcpUrlOverride != null) {
            return mcpUrlOverride.get();
        }
        return mcpEndpoint == null ? null : mcpEndpoint.endpointUrl();
    }

    private static final ThreadLocal<ConversationScope> TURN = new ThreadLocal<>();

    /**
     * Sends one round of a chat turn. Only rounds sent through here keep a live session between rounds;
     * everything else (sub-agents, titles, summaries) is a session of its own that ends with its answer.
     */
    public static <T> T inConversation(Long userId, String conversationId, Long projectId, Supplier<T> send) {
        ConversationScope outer = TURN.get();
        TURN.set(new ConversationScope(conversationId, userId, projectId));
        try {
            return send.get();
        } finally {
            if (outer == null) TURN.remove(); else TURN.set(outer);
        }
    }

    static ConversationScope resolveScope(boolean oneShot, Supplier<ConversationScope> explicitSupplier) {
        if (oneShot) {
            return new ConversationScope("oneshot-" + UUID.randomUUID(), ProjectContextHolder.getUserId(), ProjectContextHolder.getProjectIdAsLong());
        }
        if (explicitSupplier != null) {
            ConversationScope s = explicitSupplier.get();
            if (s != null && s.conversationId() != null && !s.conversationId().isBlank()) {
                return s;
            }
        }
        ConversationScope turn = TURN.get();
        if (turn != null && turn.conversationId() != null && !turn.conversationId().isBlank()) {
            return turn;
        }
        // The thread's own context is only good for "who", never for "which chat": a sub-agent runs on a thread
        // that carries its parent's conversation, and must not take over the parent's session.
        Long userId = ProjectContextHolder.getUserId();
        Long projectId = ProjectContextHolder.getProjectIdAsLong();
        ToolContext toolCtx = ToolContextHolder.get();
        if (userId == null && toolCtx != null) {
            userId = toolCtx.userId();
        }
        if (projectId == null && toolCtx != null) {
            projectId = toolCtx.projectId();
        }
        return new ConversationScope("ephemeral-" + UUID.randomUUID(), userId, projectId);
    }

    Runnable startRound(PlanProvider provider, String modelName, boolean oneShot,
                        Supplier<ConversationScope> scopeSupplier,
                        List<ChatMessage> messages,
                        List<ToolSpecification> toolSpecifications,
                        StreamingResponseHandler<AiMessage> handler) {
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(handler, "handler");

        List<ChatMessage> safeMessages = messages == null ? List.of() : List.copyOf(messages);
        List<ToolSpecification> safeTools = toolSpecifications == null ? List.of() : List.copyOf(toolSpecifications);
        ConversationScope scope = resolveScope(oneShot, scopeSupplier);
        SessionKey key = new SessionKey(scope.userId(), scope.conversationId());
        boolean ephemeral = oneShot || scope.conversationId().startsWith("ephemeral-");

        RoundContext round = new RoundContext(handler);

        // 1. Check whether we can resume an existing live session waiting for tool results
        if (!ephemeral) {
            ResumeTail tail = parseResumeTail(safeMessages);
            if (tail != null) {
                LiveSession existing = activeSessions.get(key);
                if (existing != null && existing.tryResume(provider, modelName, safeMessages, toolNames(safeTools), tail, round)) {
                    return () -> existing.cancelRound(round);
                }
            }
        }

        // 2. Otherwise start a fresh session (release any stale session for this conversation first)
        LiveSession prior = activeSessions.remove(key);
        if (prior != null) {
            prior.close(false);
        }

        LiveSession session = new LiveSession(key, scope, provider, modelName, ephemeral, safeMessages, safeTools);
        if (!ephemeral) {
            activeSessions.put(key, session);
        }
        try {
            session.startFresh(safeMessages, safeTools, round);
        } catch (PlanErrorException planErr) {
            activeSessions.remove(key, session);
            round.deliverError(planErr);
            session.close(false);
            return () -> {};
        } catch (RuntimeException ex) {
            activeSessions.remove(key, session);
            round.deliverError(new PlanErrorException(provider, PlanErrorReason.OTHER));
            session.close(false);
            return () -> {};
        }
        return () -> session.cancelRound(round);
    }

    private static Set<String> toolNames(List<ToolSpecification> tools) {
        Set<String> names = new HashSet<>();
        for (ToolSpecification spec : tools) {
            if (spec != null && spec.name() != null && !spec.name().isBlank()) names.add(spec.name());
        }
        return Set.copyOf(names);
    }

    private static final class RoundContext {
        private final StreamingResponseHandler<AiMessage> handler;
        private final ReasoningStreamingHandler reasoningHandler;
        private final StringBuilder textBuffer = new StringBuilder();
        private final AtomicBoolean terminal = new AtomicBoolean(false);
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private volatile TokenUsage lastUsage;

        RoundContext(StreamingResponseHandler<AiMessage> handler) {
            this.handler = handler;
            this.reasoningHandler = handler instanceof ReasoningStreamingHandler r ? r : null;
        }

        boolean isTerminated() {
            return terminal.get();
        }

        boolean isCancelled() {
            return cancelled.get();
        }

        void onKeepAlive() {
            if (!terminal.get() && reasoningHandler != null) {
                reasoningHandler.onKeepAlive();
            }
        }

        void onTextDelta(String delta) {
            if (terminal.get() || delta == null || delta.isEmpty()) return;
            textBuffer.append(delta);
            handler.onNext(delta);
        }

        void onReasoningDelta(String delta) {
            if (terminal.get() || delta == null || delta.isEmpty()) return;
            if (reasoningHandler != null) {
                reasoningHandler.onReasoning(delta);
            }
        }

        void onToolCallDelta() {
            if (!terminal.get() && reasoningHandler != null) {
                reasoningHandler.onToolCallDelta();
            }
        }

        void updateUsage(TokenUsage usage) {
            if (usage != null) {
                this.lastUsage = usage;
            }
        }

        void deliverStop(TokenUsage usage) {
            if (terminal.compareAndSet(false, true)) {
                TokenUsage effective = usage != null ? usage : lastUsage;
                handler.onComplete(Response.from(AiMessage.from(textBuffer.toString()), effective, FinishReason.STOP));
            }
        }

        void deliverToolBatch(List<ToolExecutionRequest> requests) {
            if (terminal.compareAndSet(false, true)) {
                String text = textBuffer.toString();
                AiMessage msg = text.isEmpty() ? AiMessage.from(requests) : AiMessage.from(text, requests);
                handler.onComplete(Response.from(msg, lastUsage, FinishReason.TOOL_EXECUTION));
            }
        }

        void deliverError(Throwable error) {
            if (terminal.compareAndSet(false, true)) {
                handler.onError(error);
            }
        }

        void deliverCancelled() {
            cancelled.set(true);
            deliverError(new IOException("Canceled"));
        }
    }

    private final class LiveSession {
        private final Object lock = new Object();
        private final SessionKey key;
        private final ConversationScope scope;
        private final PlanProvider provider;
        private final String modelName;
        private final boolean ephemeral;
        private final Set<String> offeredToolNames;
        private final AtomicLong callSeq = new AtomicLong(1);
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private volatile PlanMcpRegistry.Session mcpSession;
        private volatile String codexThreadId;
        private volatile CodexAppServer.TurnHandle codexTurnHandle;
        private volatile ClaudeProcess.Instance claudeInstance;

        private RoundContext activeRound;
        private boolean awaitingResume;
        private int expectedPrefixEndIndex = -1;
        private String expectedPrefixFingerprint;
        private List<String> lastDispatchedToolIds = List.of();
        private final Map<String, ToolExecutionRequest> lastDispatchedById = new LinkedHashMap<>();
        private final Set<String> allDispatchedClaudeIds = new HashSet<>();

        // Codex tool batching & waiting state
        private final List<PendingCodexEntry> pendingCodexBatch = new ArrayList<>();
        private ScheduledFuture<?> codexBatchTimer;
        private final Map<String, PlanMcpRegistry.PlanToolInvocation> waitingCodexById = new LinkedHashMap<>();
        private final Deque<PlanMcpRegistry.PlanToolInvocation> queuedCodexCalls = new ArrayDeque<>();

        // Claude tool matching state (handles MCP call before OR after orchestrator delivers results)
        private final List<PlanMcpRegistry.PlanToolInvocation> arrivedClaudeMcpCalls = new ArrayList<>();
        private final List<BufferedClaudeResult> bufferedClaudeResults = new ArrayList<>();

        // Latest full message snapshot for computing prefix fingerprint when a round hands off tools
        private List<ChatMessage> lastInputMessages;

        LiveSession(SessionKey key, ConversationScope scope, PlanProvider provider, String modelName,
                    boolean ephemeral, List<ChatMessage> initialMessages, List<ToolSpecification> offeredTools) {
            this.key = key;
            this.scope = scope;
            this.provider = provider;
            this.modelName = modelName;
            this.ephemeral = ephemeral;
            this.lastInputMessages = initialMessages;
            this.offeredToolNames = toolNames(offeredTools);
        }

        void startFresh(List<ChatMessage> messages, List<ToolSpecification> tools, RoundContext round) {
            synchronized (lock) {
                this.activeRound = round;
                this.lastInputMessages = messages;
            }

            String mcpUrl = null;
            String mcpToken = null;
            if (!tools.isEmpty()) {
                String endpointUrl = resolveMcpUrl();
                if (endpointUrl == null || endpointUrl.isBlank()) {
                    throw new PlanErrorException(provider, PlanErrorReason.NOT_READY);
                }
                PlanMcpRegistry.Session reg = mcpRegistry.registerSession(
                        scope.conversationId(), scope.userId(), scope.projectId(),
                        tools, this::onMcpToolCall);
                this.mcpSession = reg;
                mcpUrl = endpointUrl;
                mcpToken = reg.token();
            }

            String systemPrompt = extractSystemPrompt(messages);
            List<ChatMessage> nonSystem = extractNonSystemMessages(messages);

            if (provider == PlanProvider.CHATGPT_PLAN) {
                startCodexFresh(systemPrompt, nonSystem, mcpUrl, mcpToken);
            } else {
                startClaudeFresh(systemPrompt, nonSystem, mcpUrl, mcpToken);
            }
        }

        private void startCodexFresh(String systemPrompt, List<ChatMessage> nonSystem,
                                     String mcpUrl, String mcpToken) {
            String threadId = codexAppServer.startThread(
                    new CodexAppServer.ThreadStartRequest(modelName, systemPrompt, mcpUrl, mcpToken));
            this.codexThreadId = threadId;

            List<ChatMessage> history;
            List<ObjectNode> turnInput;
            if (!nonSystem.isEmpty() && nonSystem.get(nonSystem.size() - 1) instanceof UserMessage lastUser) {
                history = nonSystem.subList(0, nonSystem.size() - 1);
                turnInput = encodeCodexTurnInput(lastUser);
            } else {
                history = nonSystem;
                turnInput = List.of(JSON.createObjectNode()
                        .put("type", "text")
                        .put("text", "Continue based on the conversation and tool results above."));
            }

            if (!history.isEmpty()) {
                List<ObjectNode> items = encodeCodexHistoryItems(history);
                if (!items.isEmpty()) {
                    codexAppServer.injectItems(threadId, items);
                }
            }

            CodexAppServer.TurnHandle handle = codexAppServer.startTurn(
                    threadId, turnInput, modelName, null, new CodexAppServer.TurnListener() {
                        @Override public void onKeepAlive() { forwardKeepAlive(); }
                        @Override public void onTextDelta(String delta) { forwardTextDelta(delta); }
                        @Override public void onReasoningDelta(String delta) { forwardReasoningDelta(delta); }
                        @Override public void onCompleted(TokenUsage usage) { onBackendCompleted(usage); }
                        @Override public void onInterrupted() { onBackendInterrupted(); }
                        @Override public void onError(PlanErrorException error) { onBackendError(error); }
                    });
            this.codexTurnHandle = handle;
        }

        private void startClaudeFresh(String systemPrompt, List<ChatMessage> nonSystem,
                                      String mcpUrl, String mcpToken) {
            ClaudeProcess.Instance inst = claudeProcess.launch(
                    new ClaudeProcess.LaunchRequest(modelName, systemPrompt, mcpUrl, mcpToken),
                    new ClaudeProcess.EventListener() {
                        @Override public void onKeepAlive() { forwardKeepAlive(); }
                        @Override public void onTextDelta(String delta) { forwardTextDelta(delta); }
                        @Override public void onReasoningDelta(String delta) { forwardReasoningDelta(delta); }
                        @Override public void onToolCallDelta() { forwardToolCallDelta(); }
                        @Override public void onAssistantToolUseBatch(List<ClaudeProcess.DeclaredToolUse> toolUses) {
                            onClaudeAssistantBatch(toolUses);
                        }
                        @Override public void onCompleted(TokenUsage usage) { onBackendCompleted(usage); }
                        @Override public void onCancelled() { onBackendInterrupted(); }
                        @Override public void onError(PlanErrorException error) { onBackendError(error); }
                    });
            this.claudeInstance = inst;

            ArrayNode contentBlocks = encodeClaudeFirstUserContent(nonSystem);
            inst.sendUserMessage(contentBlocks);
        }

        boolean tryResume(PlanProvider reqProvider, String reqModel, List<ChatMessage> nextMessages,
                          Set<String> reqTools, ResumeTail tail, RoundContext nextRound) {
            List<Runnable> completionsToRun = new ArrayList<>();
            boolean triggerNextCodexBatch = false;

            synchronized (lock) {
                if (closed.get() || !awaitingResume) return false;
                if (this.provider != reqProvider || !Objects.equals(this.modelName, reqModel)) return false;
                // The CLI was given its tools when the session started; a different set needs a new session
                if (!offeredToolNames.equals(reqTools)) return false;
                if (!isBackendAliveLocked()) return false;
                if (tail.prefixEndIndex() != expectedPrefixEndIndex) return false;
                if (!Objects.equals(tail.prefixFingerprint(), expectedPrefixFingerprint)) return false;
                if (!tail.aiToolCallIds().equals(lastDispatchedToolIds)) return false;

                Map<String, ToolExecutionResultMessage> resultById = new LinkedHashMap<>();
                for (ToolExecutionResultMessage r : tail.toolResults()) {
                    if (r.id() != null) {
                        resultById.put(r.id(), r);
                    }
                }
                for (String dispatchedId : lastDispatchedToolIds) {
                    if (!resultById.containsKey(dispatchedId)) {
                        return false;
                    }
                }

                // Commit resume!
                this.awaitingResume = false;
                this.activeRound = nextRound;
                this.lastInputMessages = nextMessages;

                String lastId = lastDispatchedToolIds.get(lastDispatchedToolIds.size() - 1);
                if (provider == PlanProvider.CHATGPT_PLAN) {
                    for (String callId : lastDispatchedToolIds) {
                        ToolExecutionResultMessage r = resultById.get(callId);
                        String text = mergeReminderIfLast(r.text(), callId.equals(lastId) ? tail.trailingReminder() : null);
                        boolean isErr = looksLikeToolError(text);
                        PlanMcpRegistry.PlanToolInvocation waiting = waitingCodexById.remove(callId);
                        if (waiting != null) {
                            PlanMcpRegistry.PlanToolResult outcome = new PlanMcpRegistry.PlanToolResult(text, isErr);
                            completionsToRun.add(() -> waiting.future().complete(outcome));
                        }
                    }
                    if (!queuedCodexCalls.isEmpty()) {
                        while (!queuedCodexCalls.isEmpty()) {
                            PlanMcpRegistry.PlanToolInvocation queued = queuedCodexCalls.poll();
                            String cid = queued.callerToolUseId() != null
                                    ? queued.callerToolUseId() : "plan_call_" + callSeq.getAndIncrement();
                            pendingCodexBatch.add(new PendingCodexEntry(cid, queued));
                        }
                        triggerNextCodexBatch = true;
                    }
                } else {
                    for (String callId : lastDispatchedToolIds) {
                        ToolExecutionResultMessage r = resultById.get(callId);
                        String text = mergeReminderIfLast(r.text(), callId.equals(lastId) ? tail.trailingReminder() : null);
                        boolean isErr = looksLikeToolError(text);
                        PlanMcpRegistry.PlanToolResult outcome = new PlanMcpRegistry.PlanToolResult(text, isErr);
                        ToolExecutionRequest req = lastDispatchedById.get(callId);
                        String toolName = req != null ? req.name() : r.toolName();
                        String canonicalArgs = req != null ? canonicalizeJson(req.arguments()) : "{}";

                        PlanMcpRegistry.PlanToolInvocation arrived = popMatchingArrivedClaudeCallLocked(callId, toolName, canonicalArgs);
                        if (arrived != null) {
                            completionsToRun.add(() -> arrived.future().complete(outcome));
                        } else {
                            bufferedClaudeResults.add(new BufferedClaudeResult(callId, toolName, canonicalArgs, outcome));
                        }
                    }
                }
            }

            // Deliver completions OUTSIDE lock to avoid any lock inversion with HTTP threads
            for (Runnable action : completionsToRun) {
                action.run();
            }
            if (triggerNextCodexBatch) {
                scheduleCodexBatchFlush();
            }
            return true;
        }

        private boolean isBackendAliveLocked() {
            if (provider == PlanProvider.CHATGPT_PLAN) {
                return codexAppServer.isRunning() && codexTurnHandle != null && !codexTurnHandle.isFinished();
            }
            return claudeInstance != null && claudeInstance.isAlive();
        }

        private void onMcpToolCall(PlanMcpRegistry.PlanToolInvocation inv) {
            if (provider == PlanProvider.CHATGPT_PLAN) {
                handleCodexMcpToolCall(inv);
            } else {
                handleClaudeMcpToolCall(inv);
            }
        }

        private void handleCodexMcpToolCall(PlanMcpRegistry.PlanToolInvocation inv) {
            RoundContext roundToKeepAlive = null;
            RoundContext roundToFail = null;
            boolean shouldSchedule = false;

            synchronized (lock) {
                if (closed.get()) {
                    inv.future().complete(new PlanMcpRegistry.PlanToolResult("Session closed", true));
                    return;
                }
                if (!offeredToolNames.contains(inv.toolName()) || !isValidJsonObject(inv.argumentsJson())) {
                    inv.future().complete(new PlanMcpRegistry.PlanToolResult("Invalid tool invocation", true));
                    roundToFail = activeRound;
                    activeRound = null;
                } else if (activeRound == null || activeRound.isTerminated()) {
                    // Tool arrived while orchestrator is still running previous batch: queue for next round!
                    queuedCodexCalls.add(inv);
                } else {
                    roundToKeepAlive = activeRound;
                    String cid = inv.callerToolUseId() != null
                            ? inv.callerToolUseId() : "plan_call_" + callSeq.getAndIncrement();
                    pendingCodexBatch.add(new PendingCodexEntry(cid, inv));
                    if (codexBatchTimer == null) {
                        shouldSchedule = true;
                    }
                }
            }

            if (roundToFail != null) {
                closeAndRemove(false);
                roundToFail.deliverError(new PlanErrorException(PlanProvider.CHATGPT_PLAN, PlanErrorReason.OTHER));
                return;
            }
            if (roundToKeepAlive != null) {
                roundToKeepAlive.onKeepAlive();
                roundToKeepAlive.onToolCallDelta();
            }
            if (shouldSchedule) {
                scheduleCodexBatchFlush();
            }
        }

        private void scheduleCodexBatchFlush() {
            synchronized (lock) {
                if (closed.get() || codexBatchTimer != null || pendingCodexBatch.isEmpty()) return;
                long delayMs = codexBatchWindow.toMillis();
                codexBatchTimer = scheduler.schedule(this::flushCodexBatch, delayMs, TimeUnit.MILLISECONDS);
            }
        }

        private void flushCodexBatch() {
            RoundContext roundToComplete = null;
            List<ToolExecutionRequest> requests = null;
            List<PlanMcpRegistry.PlanToolInvocation> cancelledCalls = null;

            synchronized (lock) {
                codexBatchTimer = null;
                if (pendingCodexBatch.isEmpty()) return;
                if (closed.get() || activeRound == null || activeRound.isTerminated() || activeRound.isCancelled()) {
                    cancelledCalls = new ArrayList<>();
                    for (PendingCodexEntry e : pendingCodexBatch) {
                        cancelledCalls.add(e.invocation());
                    }
                    pendingCodexBatch.clear();
                } else {
                    requests = new ArrayList<>(pendingCodexBatch.size());
                    List<String> ids = new ArrayList<>(pendingCodexBatch.size());
                    lastDispatchedById.clear();
                    for (PendingCodexEntry entry : pendingCodexBatch) {
                        ToolExecutionRequest req = ToolExecutionRequest.builder()
                                .id(entry.callId())
                                .name(entry.invocation().toolName())
                                .arguments(entry.invocation().argumentsJson())
                                .build();
                        requests.add(req);
                        ids.add(entry.callId());
                        lastDispatchedById.put(entry.callId(), req);
                        waitingCodexById.put(entry.callId(), entry.invocation());
                    }
                    pendingCodexBatch.clear();
                    this.lastDispatchedToolIds = List.copyOf(ids);
                    recordResumeAnchorLocked();
                    this.awaitingResume = true;
                    roundToComplete = activeRound;
                    this.activeRound = null;
                }
            }

            if (cancelledCalls != null) {
                for (PlanMcpRegistry.PlanToolInvocation inv : cancelledCalls) {
                    inv.future().complete(new PlanMcpRegistry.PlanToolResult("Cancelled", true));
                }
                return;
            }
            if (roundToComplete != null && requests != null) {
                // Nobody comes back to a one-off session: its next round starts over with the full history
                if (ephemeral) closeAndRemove(false);
                roundToComplete.deliverToolBatch(requests);
            }
        }

        private void handleClaudeMcpToolCall(PlanMcpRegistry.PlanToolInvocation inv) {
            PlanMcpRegistry.PlanToolResult immediate = null;
            RoundContext roundToKeepAlive = null;

            synchronized (lock) {
                if (closed.get()) {
                    inv.future().complete(new PlanMcpRegistry.PlanToolResult("Session closed", true));
                    return;
                }
                String canonicalArgs = canonicalizeJson(inv.argumentsJson());
                immediate = popMatchingBufferedClaudeResultLocked(inv.callerToolUseId(), inv.toolName(), canonicalArgs);
                if (immediate == null) {
                    arrivedClaudeMcpCalls.add(inv);
                    roundToKeepAlive = activeRound;
                }
            }

            if (immediate != null) {
                inv.future().complete(immediate);
            } else if (roundToKeepAlive != null) {
                roundToKeepAlive.onKeepAlive();
                roundToKeepAlive.onToolCallDelta();
            }
        }

        private void onClaudeAssistantBatch(List<ClaudeProcess.DeclaredToolUse> declared) {
            RoundContext roundToComplete = null;
            RoundContext roundToFail = null;
            List<ToolExecutionRequest> requests = null;

            synchronized (lock) {
                if (closed.get() || activeRound == null || activeRound.isTerminated() || activeRound.isCancelled()) {
                    return;
                }
                List<ToolExecutionRequest> built = new ArrayList<>();
                List<String> ids = new ArrayList<>();
                lastDispatchedById.clear();
                for (ClaudeProcess.DeclaredToolUse tu : declared) {
                    String id = (tu.id() == null || tu.id().isBlank())
                            ? "claude_call_" + callSeq.getAndIncrement() : tu.id();
                    if (allDispatchedClaudeIds.contains(id)) {
                        // Never execute the same tool call twice!
                        continue;
                    }
                    if (!offeredToolNames.contains(tu.toolName()) || !isValidJsonObject(tu.argumentsJson())) {
                        roundToFail = activeRound;
                        activeRound = null;
                        break;
                    }
                    ToolExecutionRequest req = ToolExecutionRequest.builder()
                            .id(id)
                            .name(tu.toolName())
                            .arguments(tu.argumentsJson())
                            .build();
                    built.add(req);
                    ids.add(id);
                    lastDispatchedById.put(id, req);
                    allDispatchedClaudeIds.add(id);
                }
                if (roundToFail == null && !built.isEmpty()) {
                    requests = built;
                    this.lastDispatchedToolIds = List.copyOf(ids);
                    recordResumeAnchorLocked();
                    this.awaitingResume = true;
                    roundToComplete = activeRound;
                    this.activeRound = null;
                }
            }

            if (roundToFail != null) {
                closeAndRemove(false);
                roundToFail.deliverError(new PlanErrorException(PlanProvider.CLAUDE_PLAN, PlanErrorReason.OTHER));
                return;
            }
            if (roundToComplete != null && requests != null) {
                // Nobody comes back to a one-off session: its next round starts over with the full history
                if (ephemeral) closeAndRemove(false);
                roundToComplete.deliverToolBatch(requests);
            }
        }

        private void recordResumeAnchorLocked() {
            if (lastInputMessages != null) {
                this.expectedPrefixEndIndex = lastInputMessages.size();
                this.expectedPrefixFingerprint = fingerprintMessages(lastInputMessages, lastInputMessages.size());
            } else {
                // Multi-step resume within the same live session: anchor advances by previous AI + results + optional reminder.
                // We recompute on tryResume by relaxing exact count only when chaining? No — better: store updated messages in tryResume!
            }
        }

        void updateLastInputMessages(List<ChatMessage> messages) {
            synchronized (lock) {
                this.lastInputMessages = messages;
            }
        }

        private void forwardKeepAlive() {
            RoundContext r;
            synchronized (lock) { r = activeRound; }
            if (r != null) r.onKeepAlive();
        }

        private void forwardTextDelta(String delta) {
            RoundContext r;
            synchronized (lock) { r = activeRound; }
            if (r != null) r.onTextDelta(delta);
        }

        private void forwardReasoningDelta(String delta) {
            RoundContext r;
            synchronized (lock) { r = activeRound; }
            if (r != null) r.onReasoningDelta(delta);
        }

        private void forwardToolCallDelta() {
            RoundContext r;
            synchronized (lock) { r = activeRound; }
            if (r != null) r.onToolCallDelta();
        }

        private void onBackendCompleted(TokenUsage usage) {
            RoundContext r;
            synchronized (lock) {
                r = activeRound;
                activeRound = null;
                awaitingResume = false;
            }
            closeAndRemove(false);
            if (r != null) {
                r.deliverStop(usage);
            }
        }

        private void onBackendInterrupted() {
            RoundContext r;
            synchronized (lock) {
                r = activeRound;
                activeRound = null;
                awaitingResume = false;
            }
            closeAndRemove(false);
            if (r != null) {
                if (r.isCancelled()) {
                    r.deliverCancelled();
                } else {
                    r.deliverError(new PlanErrorException(provider, PlanErrorReason.OTHER));
                }
            }
        }

        private void onBackendError(PlanErrorException error) {
            RoundContext r;
            synchronized (lock) {
                r = activeRound;
                activeRound = null;
                awaitingResume = false;
            }
            closeAndRemove(false);
            if (r != null) {
                if (r.isCancelled()) {
                    r.deliverCancelled();
                } else {
                    r.deliverError(error);
                }
            }
        }

        void cancelRound(RoundContext target) {
            target.cancelled.set(true);
            closeAndRemove(true);
            target.deliverCancelled();
        }

        private void closeAndRemove(boolean fromCancel) {
            activeSessions.remove(key, this);
            close(fromCancel);
        }

        void close(boolean fromCancel) {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            List<PlanMcpRegistry.PlanToolInvocation> toFail = new ArrayList<>();
            ScheduledFuture<?> timer;
            RoundContext pendingRound;
            synchronized (lock) {
                pendingRound = this.activeRound;
                this.activeRound = null;
                timer = codexBatchTimer;
                codexBatchTimer = null;
                for (PendingCodexEntry e : pendingCodexBatch) {
                    toFail.add(e.invocation());
                }
                pendingCodexBatch.clear();
                toFail.addAll(waitingCodexById.values());
                waitingCodexById.clear();
                toFail.addAll(queuedCodexCalls);
                queuedCodexCalls.clear();
                toFail.addAll(arrivedClaudeMcpCalls);
                arrivedClaudeMcpCalls.clear();
                bufferedClaudeResults.clear();
                awaitingResume = false;
            }
            if (timer != null) {
                timer.cancel(false);
            }
            for (PlanMcpRegistry.PlanToolInvocation inv : toFail) {
                inv.future().complete(new PlanMcpRegistry.PlanToolResult(fromCancel ? "Cancelled" : "Session closed", true));
            }
            PlanMcpRegistry.Session reg = this.mcpSession;
            this.mcpSession = null;
            if (reg != null) {
                mcpRegistry.revokeSession(reg);
            }
            if (provider == PlanProvider.CHATGPT_PLAN) {
                String tid = this.codexThreadId;
                this.codexThreadId = null;
                if (tid != null) {
                    codexAppServer.detachThread(tid);
                }
            } else {
                ClaudeProcess.Instance inst = this.claudeInstance;
                this.claudeInstance = null;
                if (inst != null) {
                    if (fromCancel) {
                        inst.stop();
                    } else {
                        inst.closeQuietly();
                    }
                }
            }
            // Notify any still-waiting round handler outside the lock so release/replace/releaseAll
            // never leaves the caller hanging; RoundContext guarantees single delivery.
            if (pendingRound != null && !pendingRound.isTerminated()) {
                pendingRound.deliverCancelled();
            }
        }

        private PlanMcpRegistry.PlanToolInvocation popMatchingArrivedClaudeCallLocked(
                String toolUseId, String toolName, String canonicalArgs) {
            boolean hasResultId = toolUseId != null && !toolUseId.isBlank();
            if (hasResultId) {
                for (Iterator<PlanMcpRegistry.PlanToolInvocation> it = arrivedClaudeMcpCalls.iterator(); it.hasNext(); ) {
                    PlanMcpRegistry.PlanToolInvocation inv = it.next();
                    if (toolUseId.equals(inv.callerToolUseId())) {
                        it.remove();
                        return inv;
                    }
                }
            }
            // Only fall back to ordered (name, canonicalArgs) matching for incoming calls that carry NO id;
            // if both sides have an id they MUST be equal so out-of-order calls never swap results.
            for (Iterator<PlanMcpRegistry.PlanToolInvocation> it = arrivedClaudeMcpCalls.iterator(); it.hasNext(); ) {
                PlanMcpRegistry.PlanToolInvocation inv = it.next();
                boolean invHasId = inv.callerToolUseId() != null && !inv.callerToolUseId().isBlank();
                if (hasResultId && invHasId) {
                    continue;
                }
                if (Objects.equals(toolName, inv.toolName())
                        && Objects.equals(canonicalArgs, canonicalizeJson(inv.argumentsJson()))) {
                    it.remove();
                    return inv;
                }
            }
            return null;
        }

        private PlanMcpRegistry.PlanToolResult popMatchingBufferedClaudeResultLocked(
                String callerToolUseId, String toolName, String canonicalArgs) {
            boolean callHasId = callerToolUseId != null && !callerToolUseId.isBlank();
            if (callHasId) {
                for (Iterator<BufferedClaudeResult> it = bufferedClaudeResults.iterator(); it.hasNext(); ) {
                    BufferedClaudeResult item = it.next();
                    if (callerToolUseId.equals(item.toolUseId())) {
                        it.remove();
                        return item.outcome();
                    }
                }
            }
            // Only fall back to ordered (name, canonicalArgs) matching when the call lacks an id
            // (or the buffered result itself has no id); never cross-match two distinct non-blank IDs.
            for (Iterator<BufferedClaudeResult> it = bufferedClaudeResults.iterator(); it.hasNext(); ) {
                BufferedClaudeResult item = it.next();
                boolean itemHasId = item.toolUseId() != null && !item.toolUseId().isBlank();
                if (callHasId && itemHasId) {
                    continue;
                }
                if (Objects.equals(toolName, item.toolName())
                        && Objects.equals(canonicalArgs, item.canonicalArgs())) {
                    it.remove();
                    return item.outcome();
                }
            }
            return null;
        }
    }

    // ---------- Resume detection & message encoding helpers ----------

    private static ResumeTail parseResumeTail(List<ChatMessage> messages) {
        if (messages == null || messages.size() < 2) return null;
        int idx = messages.size() - 1;
        List<UserMessage> trailingUsers = new ArrayList<>();
        while (idx >= 0 && messages.get(idx) instanceof UserMessage um) {
            trailingUsers.add(0, um);
            idx--;
        }
        List<ToolExecutionResultMessage> toolResults = new ArrayList<>();
        while (idx >= 0 && messages.get(idx) instanceof ToolExecutionResultMessage tr) {
            toolResults.add(0, tr);
            idx--;
        }
        if (toolResults.isEmpty() || idx < 0) return null;
        if (!(messages.get(idx) instanceof AiMessage ai) || !ai.hasToolExecutionRequests()) {
            return null;
        }
        List<String> aiIds = ai.toolExecutionRequests().stream()
                .map(ToolExecutionRequest::id)
                .filter(Objects::nonNull)
                .toList();
        if (aiIds.isEmpty()) return null;

        StringBuilder reminder = new StringBuilder();
        for (UserMessage um : trailingUsers) {
            String text = extractUserText(um);
            if (!text.isBlank()) {
                if (!reminder.isEmpty()) reminder.append("\n\n");
                reminder.append(text);
            }
        }
        return new ResumeTail(
                idx,
                fingerprintMessages(messages, idx),
                aiIds,
                List.copyOf(toolResults),
                reminder.isEmpty() ? null : reminder.toString()
        );
    }

    private static String mergeReminderIfLast(String resultText, String reminder) {
        String base = resultText == null ? "" : resultText;
        if (reminder == null || reminder.isBlank()) return base;
        if (base.isEmpty()) return reminder;
        return base + "\n\n" + reminder;
    }

    private static boolean looksLikeToolError(String text) {
        if (text == null) return false;
        String trimmed = text.trim();
        return trimmed.startsWith("Error:") || trimmed.startsWith("ERROR:");
    }

    private static String extractSystemPrompt(List<ChatMessage> messages) {
        StringBuilder sb = new StringBuilder();
        for (ChatMessage m : messages) {
            if (m instanceof SystemMessage sm && sm.text() != null && !sm.text().isBlank()) {
                if (!sb.isEmpty()) sb.append("\n\n");
                sb.append(sm.text().replace(ContextAssemblerService.SYSTEM_VOLATILE_SEPARATOR, ""));
            }
        }
        return sb.toString();
    }

    private static List<ChatMessage> extractNonSystemMessages(List<ChatMessage> messages) {
        List<ChatMessage> out = new ArrayList<>();
        for (ChatMessage m : messages) {
            if (!(m instanceof SystemMessage)) {
                out.add(m);
            }
        }
        return out;
    }

    static List<ObjectNode> encodeCodexTurnInput(UserMessage um) {
        List<ObjectNode> items = new ArrayList<>();
        if (um.contents() != null) {
            for (Content c : um.contents()) {
                if (c instanceof TextContent tc && tc.text() != null && !tc.text().isEmpty()) {
                    items.add(JSON.createObjectNode().put("type", "text").put("text", tc.text()));
                } else if (c instanceof ImageContent ic) {
                    String url = imageDataOrUrl(ic.image());
                    if (url != null) {
                        items.add(JSON.createObjectNode().put("type", "image").put("url", url));
                    }
                }
            }
        }
        if (items.isEmpty()) {
            items.add(JSON.createObjectNode().put("type", "text").put("text", ""));
        }
        return items;
    }

    static List<ObjectNode> encodeCodexHistoryItems(List<ChatMessage> history) {
        List<ObjectNode> items = new ArrayList<>();
        for (ChatMessage msg : history) {
            if (msg instanceof UserMessage um) {
                ObjectNode m = JSON.createObjectNode();
                m.put("type", "message");
                m.put("role", "user");
                ArrayNode content = m.putArray("content");
                if (um.contents() != null) {
                    for (Content c : um.contents()) {
                        if (c instanceof TextContent tc && tc.text() != null && !tc.text().isEmpty()) {
                            content.addObject().put("type", "input_text").put("text", tc.text());
                        } else if (c instanceof ImageContent ic) {
                            String url = imageDataOrUrl(ic.image());
                            if (url != null) {
                                content.addObject().put("type", "input_image").put("image_url", url);
                            }
                        }
                    }
                }
                if (content.isEmpty()) {
                    content.addObject().put("type", "input_text").put("text", "");
                }
                items.add(m);
            } else if (msg instanceof AiMessage ai) {
                if (ai.text() != null && !ai.text().isEmpty()) {
                    ObjectNode m = JSON.createObjectNode();
                    m.put("type", "message");
                    m.put("role", "assistant");
                    m.putArray("content").addObject().put("type", "output_text").put("text", ai.text());
                    items.add(m);
                }
                if (ai.hasToolExecutionRequests()) {
                    for (ToolExecutionRequest req : ai.toolExecutionRequests()) {
                        ObjectNode fc = JSON.createObjectNode();
                        fc.put("type", "function_call");
                        fc.put("call_id", req.id() == null ? "" : req.id());
                        fc.put("name", req.name() == null ? "" : req.name());
                        fc.put("arguments", req.arguments() == null ? "{}" : req.arguments());
                        items.add(fc);
                    }
                }
            } else if (msg instanceof ToolExecutionResultMessage tr) {
                ObjectNode fco = JSON.createObjectNode();
                fco.put("type", "function_call_output");
                fco.put("call_id", tr.id() == null ? "" : tr.id());
                fco.put("output", tr.text() == null ? "" : tr.text());
                items.add(fco);
            }
        }
        return items;
    }

    static ArrayNode encodeClaudeFirstUserContent(List<ChatMessage> nonSystem) {
        ArrayNode blocks = JSON.createArrayNode();
        if (nonSystem.size() == 1 && nonSystem.get(0) instanceof UserMessage singleUser) {
            appendClaudeUserBlocks(blocks, singleUser);
            if (blocks.isEmpty()) {
                blocks.addObject().put("type", "text").put("text", "");
            }
            return blocks;
        }

        // Multiple messages: serialize prior history into the first user message (INTERFACE-PLANS.md §3)
        int split = nonSystem.size();
        UserMessage finalUser = null;
        if (!nonSystem.isEmpty() && nonSystem.get(nonSystem.size() - 1) instanceof UserMessage last) {
            finalUser = last;
            split = nonSystem.size() - 1;
        }

        StringBuilder transcript = new StringBuilder();
        List<ImageContent> historyImages = new ArrayList<>();
        if (split > 0) {
            transcript.append("<conversation_history>\n");
            for (int i = 0; i < split; i++) {
                ChatMessage msg = nonSystem.get(i);
                if (msg instanceof UserMessage um) {
                    transcript.append("[User]\n");
                    if (um.contents() != null) {
                        for (Content c : um.contents()) {
                            if (c instanceof TextContent tc && tc.text() != null) {
                                transcript.append(tc.text()).append('\n');
                            } else if (c instanceof ImageContent ic) {
                                historyImages.add(ic);
                                transcript.append("[Image attached]\n");
                            }
                        }
                    }
                } else if (msg instanceof AiMessage ai) {
                    transcript.append("[Assistant]\n");
                    if (ai.text() != null && !ai.text().isEmpty()) {
                        transcript.append(ai.text()).append('\n');
                    }
                    if (ai.hasToolExecutionRequests()) {
                        for (ToolExecutionRequest req : ai.toolExecutionRequests()) {
                            transcript.append("[Tool Call: ").append(req.name())
                                    .append(" id=").append(req.id() == null ? "" : req.id())
                                    .append(" args=").append(req.arguments() == null ? "{}" : req.arguments())
                                    .append("]\n");
                        }
                    }
                } else if (msg instanceof ToolExecutionResultMessage tr) {
                    transcript.append("[Tool Result: ").append(tr.toolName() == null ? "" : tr.toolName())
                            .append(" id=").append(tr.id() == null ? "" : tr.id()).append("]\n")
                            .append(tr.text() == null ? "" : tr.text()).append('\n');
                }
            }
            transcript.append("</conversation_history>\n");
            blocks.addObject().put("type", "text").put("text", transcript.toString());
            for (ImageContent ic : historyImages) {
                ObjectNode imgBlock = encodeClaudeImage(ic.image());
                if (imgBlock != null) blocks.add(imgBlock);
            }
        }

        if (finalUser != null) {
            appendClaudeUserBlocks(blocks, finalUser);
        } else {
            blocks.addObject().put("type", "text").put("text", "Continue based on the conversation history and tool results above.");
        }
        if (blocks.isEmpty()) {
            blocks.addObject().put("type", "text").put("text", "");
        }
        return blocks;
    }

    private static void appendClaudeUserBlocks(ArrayNode blocks, UserMessage um) {
        if (um.contents() == null) return;
        for (Content c : um.contents()) {
            if (c instanceof TextContent tc && tc.text() != null && !tc.text().isEmpty()) {
                blocks.addObject().put("type", "text").put("text", tc.text());
            } else if (c instanceof ImageContent ic) {
                ObjectNode imgBlock = encodeClaudeImage(ic.image());
                if (imgBlock != null) blocks.add(imgBlock);
            }
        }
    }

    private static ObjectNode encodeClaudeImage(Image img) {
        if (img == null) return null;
        if (img.base64Data() != null && !img.base64Data().isBlank()) {
            String mime = (img.mimeType() == null || img.mimeType().isBlank()) ? "image/png" : img.mimeType().trim();
            ObjectNode block = JSON.createObjectNode();
            block.put("type", "image");
            ObjectNode src = block.putObject("source");
            src.put("type", "base64");
            src.put("media_type", mime);
            src.put("data", img.base64Data());
            return block;
        }
        if (img.url() != null) {
            ObjectNode block = JSON.createObjectNode();
            block.put("type", "image");
            ObjectNode src = block.putObject("source");
            src.put("type", "url");
            src.put("url", img.url().toString());
            return block;
        }
        return null;
    }

    private static String imageDataOrUrl(Image img) {
        if (img == null) return null;
        if (img.base64Data() != null && !img.base64Data().isBlank()) {
            String mime = (img.mimeType() == null || img.mimeType().isBlank()) ? "image/png" : img.mimeType().trim();
            return "data:" + mime + ";base64," + img.base64Data();
        }
        return img.url() != null ? img.url().toString() : null;
    }

    private static String extractUserText(UserMessage um) {
        if (um == null || um.contents() == null) return "";
        StringBuilder sb = new StringBuilder();
        for (Content c : um.contents()) {
            if (c instanceof TextContent tc && tc.text() != null) {
                sb.append(tc.text());
            }
        }
        return sb.toString();
    }

    static boolean isValidJsonObject(String raw) {
        if (raw == null || raw.isBlank()) return false;
        try {
            JsonNode node = STRICT_JSON_READER.readTree(raw);
            return node != null && node.isObject();
        } catch (Exception e) {
            return false;
        }
    }

    static String canonicalizeJson(String raw) {
        if (raw == null || raw.isBlank()) return "{}";
        try {
            JsonNode tree = JSON.readTree(raw);
            Object normalized = CANONICAL_JSON.treeToValue(tree, Object.class);
            return CANONICAL_JSON.writeValueAsString(normalized);
        } catch (Exception e) {
            return raw.trim();
        }
    }

    private static String fingerprintMessages(List<ChatMessage> messages, int exclusiveEnd) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            int limit = Math.min(exclusiveEnd, messages.size());
            for (int i = 0; i < limit; i++) {
                ChatMessage m = messages.get(i);
                md.update(m.type().name().getBytes(StandardCharsets.UTF_8));
                md.update((byte) '|');
                if (m instanceof SystemMessage sm && sm.text() != null) {
                    md.update(sm.text().getBytes(StandardCharsets.UTF_8));
                } else if (m instanceof UserMessage um) {
                    md.update(extractUserText(um).getBytes(StandardCharsets.UTF_8));
                } else if (m instanceof AiMessage ai) {
                    if (ai.text() != null) md.update(ai.text().getBytes(StandardCharsets.UTF_8));
                    if (ai.hasToolExecutionRequests()) {
                        for (ToolExecutionRequest r : ai.toolExecutionRequests()) {
                            md.update((r.id() + ":" + r.name() + ":" + r.arguments()).getBytes(StandardCharsets.UTF_8));
                        }
                    }
                } else if (m instanceof ToolExecutionResultMessage tr) {
                    md.update((tr.id() + ":" + tr.toolName() + ":" + tr.text()).getBytes(StandardCharsets.UTF_8));
                }
                md.update((byte) '\n');
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
