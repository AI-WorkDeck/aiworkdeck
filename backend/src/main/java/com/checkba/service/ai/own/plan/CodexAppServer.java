// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own.plan;

import com.checkba.service.ai.ContextAssemblerService;
import com.checkba.service.ai.own.OwnAiProvider;
import com.checkba.brand.BrandConfig;
import com.checkba.util.ProductIdentity;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.model.output.TokenUsage;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared singleton transport for {@code codex app-server} (INTERFACE-PLANS.md §3).
 *
 * <p>Owns ONLY process launch, {@code config.toml} writing, JSON-RPC framing, and event/error
 * translation. Tool bridging and conversation orchestration live in {@link PlanChatModel}.
 *
 * <p>Security & hygiene:
 * <ul>
 *   <li>Rewrites {@code <home>/config.toml} before every launch with read-only sandbox,
 *       {@code approval_policy="never"}, disabled web search/skills/agents/analytics, and all 22
 *       built-in feature toggles disabled (leaving {@code code_mode_host} untouched so MCP works).</li>
 *   <li>Passes zero quoted CLI arguments ({@code ["app-server"]} only) for Windows {@code .cmd} safety.</li>
 *   <li>Auto-declines any server-initiated approval request.</li>
 *   <li>Never logs prompts, emails, MCP tokens, or raw upstream error text.</li>
 *   <li>Kills the entire descendant process tree on plan state change, {@link #shutdown()}, and JVM exit.</li>
 * </ul>
 */
@Component
@Slf4j
public class CodexAppServer {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration DEFAULT_RPC_TIMEOUT = Duration.ofSeconds(30);
    private static final int MODEL_PAGE_LIMIT = 100;
    private static final int MAX_MODEL_PAGES = 20;

    static final List<String> DISABLED_FEATURES = List.of(
            "shell_tool",
            "unified_exec",
            "apps",
            "plugins",
            "hooks",
            "view_image",
            "image_generation",
            "multi_agent",
            "goals",
            "browser_use",
            "browser_use_external",
            "computer_use",
            "in_app_browser",
            "tool_suggest",
            "sleep_tool",
            "memories",
            "workspace_dependencies",
            "skill_mcp_dependency_install",
            "remote_plugin",
            "shell_snapshot",
            "daemon_auto_start",
            "model_catalog_lookup"
    );

    private static final Set<String> HTTP_ERROR_KINDS = Set.of(
            "httpConnectionFailed",
            "responseStreamConnectionFailed",
            "responseStreamDisconnected",
            "responseTooManyFailedAttempts"
    );

    private static final Pattern TRY_AGAIN_AT = Pattern.compile(
            "\\btry again at (?:([a-z]{3}) (\\d{1,2})(?:st|nd|rd|th), (\\d{4}) )?(\\d{1,2}):(\\d{2}) ([ap]m)\\.",
            Pattern.CASE_INSENSITIVE);
    private static final List<String> MONTHS = List.of(
            "jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec");

    public record ModelCatalog(List<OwnAiProvider.ModelOption> models, String defaultModelId) {
    }

    public record ThreadStartRequest(
            String model,
            String baseInstructions,
            String mcpUrl,
            String mcpToken
    ) {
        @Override
        public String toString() {
            return "ThreadStartRequest[model=" + model + ", hasMcp=" + (mcpUrl != null && !mcpUrl.isBlank()) + "]";
        }
    }

    public interface TurnListener {
        default void onKeepAlive() { }
        default void onTextDelta(String delta) { }
        default void onReasoningDelta(String delta) { }
        default void onCompleted(TokenUsage usage) { }
        default void onInterrupted() { }
        default void onError(PlanErrorException error) { }
    }

    public final class TurnHandle {
        private final String threadId;
        private volatile String turnId;
        private final TurnListener listener;
        private final AtomicBoolean finished = new AtomicBoolean(false);
        private volatile TokenUsage lastUsage;
        private volatile ClassifiedError retryError;
        private volatile ClassifiedError terminalError;

        TurnHandle(String threadId, TurnListener listener) {
            this.threadId = threadId;
            this.listener = listener;
        }

        public String threadId() {
            return threadId;
        }

        public String turnId() {
            return turnId;
        }

        void setTurnId(String turnId) {
            if (turnId != null && !turnId.isBlank()) {
                this.turnId = turnId;
            }
        }

        public void interrupt() {
            String tid = this.turnId;
            if (tid == null || tid.isBlank()) return;
            try {
                ObjectNode params = JSON.createObjectNode();
                params.put("threadId", threadId);
                params.put("turnId", tid);
                sendRpcAsync("turn/interrupt", params);
            } catch (Exception ignored) {
                // Best-effort interrupt
            }
        }

        boolean finishCompleted() {
            if (finished.compareAndSet(false, true)) {
                activeTurns.remove(threadId, this);
                planPrograms.clearUsageLimit(PlanProvider.CHATGPT_PLAN);
                listener.onCompleted(lastUsage);
                return true;
            }
            return false;
        }

        boolean finishInterrupted() {
            if (finished.compareAndSet(false, true)) {
                activeTurns.remove(threadId, this);
                listener.onInterrupted();
                return true;
            }
            return false;
        }

        boolean finishError(PlanErrorException error) {
            if (finished.compareAndSet(false, true)) {
                activeTurns.remove(threadId, this);
                if (error != null && error.reason() == PlanErrorReason.USAGE_LIMIT) {
                    planPrograms.recordUsageLimit(PlanProvider.CHATGPT_PLAN, error.resetAtEpochSeconds());
                }
                listener.onError(error);
                return true;
            }
            return false;
        }

        boolean isFinished() {
            return finished.get();
        }
    }

    private record ClassifiedError(PlanErrorReason reason, Long resetAtEpochSeconds) {
        PlanErrorException toException() {
            return new PlanErrorException(PlanProvider.CHATGPT_PLAN, reason, resetAtEpochSeconds);
        }
    }

    private record RateLimitWindow(Double usedPercent, long resetsAtEpochSeconds) {
        boolean isExhausted(long nowSec) {
            if (usedPercent == null || !Double.isFinite(usedPercent) || usedPercent < 100.0) {
                return false;
            }
            return resetsAtEpochSeconds <= 0L || resetsAtEpochSeconds > nowSec;
        }
    }

    private record RateLimitSnapshot(RateLimitWindow primary, RateLimitWindow secondary, String reached) {
        static final RateLimitSnapshot EMPTY = new RateLimitSnapshot(null, null, null);
    }

    private final PlanPrograms planPrograms;
    private final Duration rpcTimeout;
    private final Object lifecycleLock = new Object();
    private final Object writeLock = new Object();
    private final AtomicLong nextRpcId = new AtomicLong(1);
    private final Map<Long, CompletableFuture<JsonNode>> pendingRpcs = new ConcurrentHashMap<>();
    private final Map<String, TurnHandle> activeTurns = new ConcurrentHashMap<>();
    private final Thread shutdownHook;

    private volatile Process process;
    private volatile boolean processIsolatedGroup;
    private volatile BufferedWriter stdinWriter;
    private volatile Path currentEmptyCwd;
    private volatile boolean initialized;
    private volatile RateLimitSnapshot lastRateLimits = RateLimitSnapshot.EMPTY;

    @Autowired
    public CodexAppServer(PlanPrograms planPrograms) {
        this(planPrograms, DEFAULT_RPC_TIMEOUT, true);
    }

    CodexAppServer(PlanPrograms planPrograms, Duration rpcTimeout, boolean registerShutdownHook) {
        this.planPrograms = Objects.requireNonNull(planPrograms, "planPrograms");
        this.rpcTimeout = (rpcTimeout == null || rpcTimeout.isZero() || rpcTimeout.isNegative())
                ? DEFAULT_RPC_TIMEOUT : rpcTimeout;
        this.planPrograms.addChangeListener(provider -> {
            if (provider == PlanProvider.CHATGPT_PLAN) {
                shutdown();
            }
        });
        if (registerShutdownHook) {
            this.shutdownHook = new Thread(this::shutdown, "awd-codex-app-server-shutdown");
            Runtime.getRuntime().addShutdownHook(this.shutdownHook);
        } else {
            this.shutdownHook = null;
        }
    }

    public boolean isRunning() {
        Process p = this.process;
        return p != null && p.isAlive() && initialized;
    }

    /**
     * Generates the deterministic {@code config.toml} written before every launch (INTERFACE-PLANS.md §3).
     */
    static String buildConfigToml() {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("# Managed by the app; rewritten before every launch.\n");
        sb.append("web_search = \"disabled\"\n");
        sb.append("approval_policy = \"never\"\n");
        sb.append("sandbox_mode = \"read-only\"\n");
        sb.append("project_doc_max_bytes = 0\n");
        sb.append("include_permissions_instructions = false\n");
        sb.append("include_environment_context = false\n");
        sb.append("check_for_update_on_startup = false\n\n");
        sb.append("[agents]\n");
        sb.append("enabled = false\n\n");
        sb.append("[skills]\n");
        sb.append("include_instructions = false\n\n");
        sb.append("[analytics]\n");
        sb.append("enabled = false\n\n");
        sb.append("[features]\n");
        for (String feature : DISABLED_FEATURES) {
            sb.append(feature).append(" = false\n");
        }
        return sb.toString();
    }

    static List<String> buildLaunchCommand(List<String> baseCommand, boolean batch, boolean windows) {
        return PlanProcessSupport.buildCommand(baseCommand, List.of("app-server"), batch, windows);
    }

    static List<String> buildLaunchCommand(List<String> baseCommand, boolean windows) {
        return buildLaunchCommand(baseCommand, false, windows);
    }

    public void ensureStarted() {
        if (isRunning()) return;
        synchronized (lifecycleLock) {
            if (isRunning()) return;
            PlanPrograms.ProgramInfo info = planPrograms.requireReady(PlanProvider.CHATGPT_PLAN);
            stopLocked(new PlanErrorException(PlanProvider.CHATGPT_PLAN, PlanErrorReason.OTHER));

            Path homeDir = Path.of(info.home());
            Path emptyCwd = homeDir.resolve("empty-cwd");
            try {
                PlanProcessSupport.ensurePrivateDirectory(homeDir);
                PlanProcessSupport.ensurePrivateDirectory(emptyCwd);
                PlanProcessSupport.writePrivateFileAtomic(homeDir.resolve("config.toml"), buildConfigToml());
            } catch (IOException e) {
                log.warn("Failed to prepare Codex config directory");
                throw new PlanErrorException(PlanProvider.CHATGPT_PLAN, PlanErrorReason.BROKEN);
            }

            PlanProcessSupport.PreparedCommand prepared;
            try {
                List<String> argv = buildLaunchCommand(info.command(), info.batch(), PlanProcessSupport.isWindows());
                prepared = PlanProcessSupport.prepareForLaunch(argv, PlanProcessSupport.isWindows());
            } catch (IllegalArgumentException e) {
                throw new PlanErrorException(PlanProvider.CHATGPT_PLAN, PlanErrorReason.BROKEN);
            }

            ProcessBuilder pb = new ProcessBuilder(prepared.argv());
            pb.directory(emptyCwd.toFile());
            PlanProcessSupport.scrubInheritedEnvironment(pb.environment());
            PlanProcessSupport.applyDesktopEnv(pb.environment(), info.env());
            PlanProcessSupport.keepLoopbackOffProxy(pb.environment());
            pb.environment().put("CODEX_HOME", homeDir.toString());

            Process started;
            try {
                started = pb.start();
            } catch (IOException e) {
                log.warn("Failed to start codex app-server process");
                throw new PlanErrorException(PlanProvider.CHATGPT_PLAN, PlanErrorReason.BROKEN);
            }

            this.process = started;
            this.processIsolatedGroup = prepared.isolatedProcessGroup();
            this.currentEmptyCwd = emptyCwd;
            this.stdinWriter = new BufferedWriter(new OutputStreamWriter(started.getOutputStream(), StandardCharsets.UTF_8));
            this.initialized = false;
            this.lastRateLimits = RateLimitSnapshot.EMPTY;

            startReaderThreads(started);

            try {
                ObjectNode initParams = JSON.createObjectNode();
                ObjectNode clientInfo = initParams.putObject("clientInfo");
                clientInfo.put("name", BrandConfig.get().text("name.ascii").toLowerCase(Locale.ROOT));
                clientInfo.put("title", ProductIdentity.productName());
                clientInfo.put("version", ProductIdentity.version());
                ObjectNode capabilities = initParams.putObject("capabilities");
                capabilities.put("experimentalApi", true);

                sendRpcSync("initialize", initParams);
                sendNotification("initialized", null);
                this.initialized = true;
            } catch (PlanErrorException e) {
                stopLocked(e);
                throw e;
            } catch (RuntimeException e) {
                PlanErrorException broken = new PlanErrorException(PlanProvider.CHATGPT_PLAN, PlanErrorReason.BROKEN);
                stopLocked(broken);
                throw broken;
            }
        }
    }

    public ModelCatalog listModels() {
        ensureStarted();
        List<OwnAiProvider.ModelOption> models = new ArrayList<>();
        String defaultModel = null;
        String cursor = null;
        for (int page = 0; page < MAX_MODEL_PAGES; page++) {
            ObjectNode params = JSON.createObjectNode();
            params.put("limit", MODEL_PAGE_LIMIT);
            params.put("includeHidden", false);
            if (cursor != null) {
                params.put("cursor", cursor);
            }
            JsonNode result = sendRpcSync("model/list", params);
            JsonNode data = result.path("data");
            if (data.isArray()) {
                for (JsonNode row : data) {
                    if (row.path("hidden").asBoolean(false)) continue;
                    String id = textOf(row, "model");
                    if (id == null) id = textOf(row, "id");
                    if (id == null) continue;
                    String name = textOf(row, "displayName");
                    if (name == null) name = id;
                    boolean vision = supportsImageModality(row.get("inputModalities"));
                    models.add(new OwnAiProvider.ModelOption(id, name, vision));
                    if (defaultModel == null && row.path("isDefault").asBoolean(false)) {
                        defaultModel = id;
                    }
                }
            }
            String nextCursor = textOf(result, "nextCursor");
            if (nextCursor == null) break;
            cursor = nextCursor;
        }
        if (defaultModel == null && !models.isEmpty()) {
            defaultModel = models.get(0).id();
        }
        return new ModelCatalog(List.copyOf(models), defaultModel == null ? "" : defaultModel);
    }

    public String startThread(ThreadStartRequest request) {
        Objects.requireNonNull(request, "request");
        ensureStarted();
        ObjectNode params = JSON.createObjectNode();
        params.put("ephemeral", true);
        if (currentEmptyCwd != null) {
            params.put("cwd", currentEmptyCwd.toString());
        }
        if (request.model() != null && !request.model().isBlank()) {
            params.put("model", request.model().trim());
        }
        params.put("approvalPolicy", "never");
        params.put("sandbox", "read-only");
        if (request.baseInstructions() != null && !request.baseInstructions().isBlank()) {
            String stripped = request.baseInstructions().replace(ContextAssemblerService.SYSTEM_VOLATILE_SEPARATOR, "");
            params.put("baseInstructions", stripped);
        }
        if (request.mcpUrl() != null && !request.mcpUrl().isBlank()
                && request.mcpToken() != null && !request.mcpToken().isBlank()) {
            ObjectNode config = params.putObject("config");
            ObjectNode servers = config.putObject("mcp_servers");
            ObjectNode awd = servers.putObject("awd");
            awd.put("url", request.mcpUrl());
            ObjectNode headers = awd.putObject("http_headers");
            headers.put("Authorization", "Bearer " + request.mcpToken());
            awd.put("default_tools_approval_mode", "approve");
            awd.put("tool_timeout_sec", 3600);
            awd.put("required", true);
        }
        JsonNode result = sendRpcSync("thread/start", params);
        String threadId = textOf(result.path("thread"), "id");
        if (threadId == null) {
            threadId = textOf(result, "threadId");
        }
        if (threadId == null) {
            throw new PlanErrorException(PlanProvider.CHATGPT_PLAN, PlanErrorReason.OTHER);
        }
        return threadId;
    }

    public void injectItems(String threadId, List<ObjectNode> items) {
        if (threadId == null || threadId.isBlank() || items == null || items.isEmpty()) return;
        ensureStarted();
        ObjectNode params = JSON.createObjectNode();
        params.put("threadId", threadId);
        ArrayNode arr = params.putArray("items");
        for (ObjectNode item : items) {
            arr.add(item);
        }
        sendRpcSync("thread/inject_items", params);
    }

    public TurnHandle startTurn(String threadId, List<ObjectNode> inputItems, String model,
                                String effort, TurnListener listener) {
        Objects.requireNonNull(threadId, "threadId");
        Objects.requireNonNull(listener, "listener");
        ensureStarted();

        TurnHandle handle = new TurnHandle(threadId, listener);
        activeTurns.put(threadId, handle);

        ObjectNode params = JSON.createObjectNode();
        params.put("threadId", threadId);
        ArrayNode input = params.putArray("input");
        if (inputItems != null) {
            for (ObjectNode item : inputItems) {
                input.add(item);
            }
        }
        if (model != null && !model.isBlank()) {
            params.put("model", model.trim());
        }
        if (effort != null && !effort.isBlank()) {
            params.put("effort", effort.trim());
        }

        try {
            JsonNode result = sendRpcSync("turn/start", params);
            String turnId = textOf(result.path("turn"), "id");
            if (turnId == null) turnId = textOf(result, "turnId");
            handle.setTurnId(turnId);
            return handle;
        } catch (PlanErrorException e) {
            activeTurns.remove(threadId, handle);
            throw e;
        } catch (RuntimeException e) {
            activeTurns.remove(threadId, handle);
            throw new PlanErrorException(PlanProvider.CHATGPT_PLAN, PlanErrorReason.OTHER);
        }
    }

    public void detachThread(String threadId) {
        if (threadId == null) return;
        TurnHandle existing = activeTurns.remove(threadId);
        if (existing != null && !existing.isFinished()) {
            existing.interrupt();
        }
    }

    @PreDestroy
    void close() {
        shutdown();
        PlanProcessSupport.removeShutdownHook(shutdownHook);
    }

    public void shutdown() {
        synchronized (lifecycleLock) {
            stopLocked(new PlanErrorException(PlanProvider.CHATGPT_PLAN, PlanErrorReason.OTHER));
        }
    }

    private void stopLocked(PlanErrorException reason) {
        this.initialized = false;
        BufferedWriter writer = this.stdinWriter;
        this.stdinWriter = null;
        if (writer != null) {
            try { writer.close(); } catch (IOException ignored) { }
        }
        Process p = this.process;
        boolean isolatedGroup = this.processIsolatedGroup;
        this.process = null;
        this.processIsolatedGroup = false;
        if (p != null) {
            PlanProcessSupport.terminateProcessTree(p, isolatedGroup, Duration.ofMillis(500));
        }
        failAllPendingAndTurns(reason);
    }

    private void startReaderThreads(Process p) {
        Thread stdoutThread = new Thread(() -> readStdoutLoop(p), "awd-codex-stdout");
        stdoutThread.setDaemon(true);
        stdoutThread.start();

        Thread stderrThread = new Thread(() -> drainStderr(p), "awd-codex-stderr");
        stderrThread.setDaemon(true);
        stderrThread.start();

        // Watch root process exit independently of stdout EOF: a surviving grandchild may inherit
        // stdout and otherwise keep readLine() blocked forever after the root exits.
        p.onExit().thenRun(() -> {
            if (this.process != p) return;
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (this.process != p) return;
            boolean isolatedGroup = this.processIsolatedGroup;
            PlanProcessSupport.terminateProcessTree(p, isolatedGroup, Duration.ofMillis(300));
            if (this.process == p) {
                this.initialized = false;
                PlanErrorReason exitReason = safeExitCode(p) != 0 ? PlanErrorReason.BROKEN : PlanErrorReason.OTHER;
                failAllPendingAndTurns(new PlanErrorException(PlanProvider.CHATGPT_PLAN, exitReason));
            }
        });
    }

    private void drainStderr(Process p) {
        // Drain stderr without ever logging raw user/provider text.
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8))) {
            while (reader.readLine() != null) {
                // Intentionally discarded to prevent pipe blockage and secret leakage
            }
        } catch (IOException ignored) {
        }
    }

    private void readStdoutLoop(Process p) {
        boolean protocolCorrupted = false;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                JsonNode frame;
                try {
                    frame = JSON.readTree(line);
                } catch (JsonProcessingException malformed) {
                    protocolCorrupted = true;
                    log.warn("Codex app-server emitted malformed JSON frame");
                    break;
                }
                if (frame == null || !frame.isObject()) {
                    protocolCorrupted = true;
                    log.warn("Codex app-server emitted non-object JSON frame");
                    break;
                }
                dispatchFrame(frame);
            }
        } catch (IOException e) {
            log.debug("Codex app-server stdout closed");
        } finally {
            boolean wasCurrent = (this.process == p);
            if (wasCurrent) {
                this.initialized = false;
                boolean isolatedGroup = this.processIsolatedGroup;
                PlanProcessSupport.terminateProcessTree(p, isolatedGroup, Duration.ofMillis(300));
                PlanErrorReason exitReason = protocolCorrupted ? PlanErrorReason.OTHER
                        : (!p.isAlive() && safeExitCode(p) != 0 ? PlanErrorReason.BROKEN : PlanErrorReason.OTHER);
                failAllPendingAndTurns(new PlanErrorException(PlanProvider.CHATGPT_PLAN, exitReason));
            }
        }
    }

    private static int safeExitCode(Process p) {
        try {
            return p.exitValue();
        } catch (IllegalThreadStateException e) {
            return -1;
        }
    }

    private void dispatchFrame(JsonNode frame) {
        boolean hasId = frame.has("id") && !frame.get("id").isNull();
        boolean hasMethod = frame.has("method") && frame.get("method").isTextual();

        if (hasId && !hasMethod) {
            // Response to a client RPC request
            long id = frame.get("id").asLong(-1L);
            CompletableFuture<JsonNode> future = pendingRpcs.remove(id);
            if (future != null) {
                if (frame.has("error") && !frame.get("error").isNull()) {
                    future.completeExceptionally(classifyRpcError(frame.get("error")));
                } else {
                    future.complete(frame.path("result"));
                }
            }
            return;
        }

        if (hasId && hasMethod) {
            // Server-initiated request (e.g. commandExecution/fileChange approval) -> ALWAYS decline
            handleServerRequest(frame.get("id"), frame.get("method").asText());
            return;
        }

        if (hasMethod) {
            handleNotification(frame.get("method").asText(), frame.path("params"));
        }
    }

    private void handleServerRequest(JsonNode id, String method) {
        try {
            ObjectNode reply = JSON.createObjectNode();
            reply.set("id", id);
            if (method.endsWith("/requestApproval")) {
                reply.put("result", "decline");
            } else {
                ObjectNode err = reply.putObject("error");
                err.put("code", -32601);
                err.put("message", "Unsupported server request");
            }
            writeLine(reply);
        } catch (IOException ignored) {
        }
    }

    private void handleNotification(String method, JsonNode params) {
        if ("account/rateLimits/updated".equals(method)) {
            observeRateLimits(params);
            return;
        }
        if ("account/updated".equals(method)) {
            this.lastRateLimits = RateLimitSnapshot.EMPTY;
            planPrograms.clearUsageLimit(PlanProvider.CHATGPT_PLAN);
            return;
        }

        String threadId = extractThreadId(params);
        TurnHandle handle = threadId == null ? null : activeTurns.get(threadId);
        if (handle == null) {
            return;
        }

        handle.listener.onKeepAlive();

        switch (method) {
            case "turn/started" -> {
                String turnId = textOf(params.path("turn"), "id");
                if (turnId == null) turnId = textOf(params, "turnId");
                handle.setTurnId(turnId);
            }
            case "item/agentMessage/delta" -> {
                String delta = params.path("delta").asText("");
                if (!delta.isEmpty()) {
                    handle.listener.onTextDelta(delta);
                }
            }
            case "item/reasoning/summaryTextDelta", "item/reasoning/textDelta" -> {
                String delta = params.path("delta").asText("");
                if (!delta.isEmpty()) {
                    handle.listener.onReasoningDelta(delta);
                }
            }
            case "thread/tokenUsage/updated" -> {
                TokenUsage usage = parseTokenUsage(params);
                if (usage != null) {
                    handle.lastUsage = usage;
                }
            }
            case "error" -> {
                boolean willRetry = params.path("willRetry").asBoolean(false);
                ClassifiedError classified = classifyErrorNode(params.path("error"), null);
                if (willRetry) {
                    if (classified.reason() != PlanErrorReason.OTHER) {
                        handle.retryError = classified;
                    }
                } else {
                    handle.terminalError = classified.reason() == PlanErrorReason.OTHER && handle.retryError != null
                            ? handle.retryError : classified;
                }
            }
            case "turn/completed" -> {
                JsonNode turn = params.path("turn");
                String status = textOf(turn, "status");
                if (status == null) status = textOf(params, "status");
                if ("completed".equals(status)) {
                    handle.finishCompleted();
                } else if ("interrupted".equals(status)) {
                    if (turn.has("error") && !turn.get("error").isNull()) {
                        ClassifiedError err = classifyErrorNode(turn.get("error"), handle.retryError);
                        handle.finishError(err.toException());
                    } else {
                        handle.finishInterrupted();
                    }
                } else {
                    ClassifiedError err = classifyErrorNode(turn.path("error"),
                            handle.terminalError != null ? handle.terminalError : handle.retryError);
                    handle.finishError(err.toException());
                }
            }
            default -> {
                // Keep-alive already refreshed above.
            }
        }
    }

    private void observeRateLimits(JsonNode params) {
        JsonNode rl = params.path("rateLimits");
        if (!rl.isObject()) return;
        String limitId = textOf(rl, "limitId");
        if (limitId != null && !"codex".equals(limitId)) return;
        RateLimitSnapshot prev = this.lastRateLimits;
        RateLimitWindow nextPrimary = updateWindow(prev.primary(), rl, "primary");
        RateLimitWindow nextSecondary = updateWindow(prev.secondary(), rl, "secondary");
        String nextReached = rl.has("rateLimitReachedType")
                ? (rl.get("rateLimitReachedType").isNull() ? null : rl.get("rateLimitReachedType").asText(null))
                : prev.reached();
        this.lastRateLimits = new RateLimitSnapshot(nextPrimary, nextSecondary, nextReached);
    }

    private static RateLimitWindow updateWindow(RateLimitWindow prev, JsonNode rl, String field) {
        if (!rl.has(field)) return prev;
        JsonNode node = rl.get(field);
        if (node == null || node.isNull()) return null;
        if (!node.isObject()) return prev;
        Double used = node.has("usedPercent") && node.get("usedPercent").isNumber()
                ? node.get("usedPercent").asDouble()
                : (prev != null ? prev.usedPercent() : null);
        long resetsAt = node.has("resetsAt") && node.get("resetsAt").isNumber()
                ? normalizeEpochSeconds(node.get("resetsAt").asLong(0L))
                : (prev != null ? prev.resetsAtEpochSeconds() : 0L);
        return new RateLimitWindow(used, resetsAt);
    }

    private PlanErrorException classifyRpcError(JsonNode errorNode) {
        if (errorNode == null || !errorNode.isObject()) {
            return new PlanErrorException(PlanProvider.CHATGPT_PLAN, PlanErrorReason.OTHER);
        }
        ClassifiedError classified = classifyErrorNode(errorNode, null);
        if (classified.reason() == PlanErrorReason.USAGE_LIMIT) {
            planPrograms.recordUsageLimit(PlanProvider.CHATGPT_PLAN, classified.resetAtEpochSeconds());
        }
        return classified.toException();
    }

    ClassifiedError classifyErrorNode(JsonNode errorNode, ClassifiedError fallback) {
        if (errorNode == null || errorNode.isMissingNode() || errorNode.isNull()) {
            return fallback != null ? fallback : new ClassifiedError(PlanErrorReason.OTHER, null);
        }
        String variant = null;
        int httpStatus = 0;
        JsonNode info = errorNode.get("codexErrorInfo");
        if (info != null && info.isTextual()) {
            variant = info.asText();
        } else if (info != null && info.isObject() && info.fieldNames().hasNext()) {
            variant = info.fieldNames().next();
            JsonNode fields = info.get(variant);
            if (fields != null && fields.isObject()) {
                httpStatus = fields.path("httpStatusCode").asInt(0);
            }
        }

        String msg = errorNode.path("message").asText("");
        String details = errorNode.path("additionalDetails").asText("");
        String combined = (msg + " " + details).trim();
        String lower = combined.toLowerCase(Locale.ROOT);

        if ("unauthorized".equals(variant) || (httpStatus == 401 && variant != null && HTTP_ERROR_KINDS.contains(variant))
                || httpStatus == 401) {
            return new ClassifiedError(PlanErrorReason.SIGNED_OUT, null);
        }
        if ("usageLimitExceeded".equals(variant)) {
            Long reset = resolveUsageLimitReset(combined);
            return new ClassifiedError(PlanErrorReason.USAGE_LIMIT, reset);
        }
        if ("contextWindowExceeded".equals(variant)) {
            return new ClassifiedError(PlanErrorReason.CONTEXT, null);
        }
        if ("modelNotFound".equals(variant)) {
            return new ClassifiedError(PlanErrorReason.MODEL_UNAVAILABLE, null);
        }
        if ("rateLimitExceeded".equals(variant) || httpStatus == 429) {
            return new ClassifiedError(PlanErrorReason.RATE_LIMITED, null);
        }
        if ("serverOverloaded".equals(variant)
                || "flexUnavailable".equals(variant)
                || "policyCapacityUnavailable".equals(variant)
                || (httpStatus >= 500 && httpStatus <= 599)) {
            return new ClassifiedError(PlanErrorReason.BUSY, null);
        }
        if ("cyberPolicy".equals(variant)
                || "bioPolicy".equals(variant)
                || "misalignmentPolicyViolation".equals(variant)
                || "tooManyDenials".equals(variant)) {
            return new ClassifiedError(PlanErrorReason.REFUSED, null);
        }
        if (variant != null && HTTP_ERROR_KINDS.contains(variant)) {
            return new ClassifiedError(PlanErrorReason.UNREACHABLE, null);
        }

        // Fallback text classification (never exposing raw text)
        if (lower.contains("unauthorized") || lower.contains("not logged in") || lower.contains("authentication")) {
            return new ClassifiedError(PlanErrorReason.SIGNED_OUT, null);
        }
        if (lower.contains("usage limit") || lower.contains("quota exceeded")) {
            return new ClassifiedError(PlanErrorReason.USAGE_LIMIT, resolveUsageLimitReset(combined));
        }
        if (lower.contains("context window") || lower.contains("context_length_exceeded") || lower.contains("too many tokens")) {
            return new ClassifiedError(PlanErrorReason.CONTEXT, null);
        }
        if (lower.contains("model is not supported") || lower.contains("does not exist") || lower.contains("model_not_found")) {
            return new ClassifiedError(PlanErrorReason.MODEL_UNAVAILABLE, null);
        }
        if (lower.contains("rate limit") || lower.contains("too many requests")) {
            return new ClassifiedError(PlanErrorReason.RATE_LIMITED, null);
        }
        if (lower.contains("overloaded") || lower.contains("service unavailable")) {
            return new ClassifiedError(PlanErrorReason.BUSY, null);
        }
        if (lower.contains("connection refused") || lower.contains("connection reset") || lower.contains("network")) {
            return new ClassifiedError(PlanErrorReason.UNREACHABLE, null);
        }
        if (lower.contains("policy") || lower.contains("refusal") || lower.contains("safety")) {
            return new ClassifiedError(PlanErrorReason.REFUSED, null);
        }
        return fallback != null ? fallback : new ClassifiedError(PlanErrorReason.OTHER, null);
    }

    private Long resolveUsageLimitReset(String text) {
        long nowSec = Instant.now().getEpochSecond();
        RateLimitSnapshot snap = this.lastRateLimits;
        Long parsedText = parseTryAgainAtEpochSeconds(text, ZonedDateTime.now(ZoneId.systemDefault()));
        Long validTextReset = (parsedText != null && parsedText > nowSec) ? parsedText : null;

        boolean creditsDepleted = "workspace_owner_credits_depleted".equals(snap.reached())
                || "workspace_member_credits_depleted".equals(snap.reached());
        if (creditsDepleted) {
            // Credits blocker has no known reset time; never guess.
            return null;
        }

        List<RateLimitWindow> spent = new ArrayList<>(2);
        if (snap.primary() != null && snap.primary().isExhausted(nowSec)) {
            spent.add(snap.primary());
        }
        if (snap.secondary() != null && snap.secondary().isExhausted(nowSec)) {
            spent.add(snap.secondary());
        }

        if (spent.isEmpty()) {
            // Neither window is provably exhausted; only trust explicit text reset if present.
            return validTextReset;
        }
        if (spent.size() == 1) {
            long r = spent.get(0).resetsAtEpochSeconds();
            if (r > nowSec) return r;
            return validTextReset;
        }
        // Both windows exhausted: take the later reset only when both have valid future timestamps.
        long r1 = spent.get(0).resetsAtEpochSeconds();
        long r2 = spent.get(1).resetsAtEpochSeconds();
        if (r1 > nowSec && r2 > nowSec) {
            return Math.max(r1, r2);
        }
        return null;
    }

    static Long parseTryAgainAtEpochSeconds(String text, ZonedDateTime now) {
        if (text == null || text.isBlank()) return null;
        Matcher m = TRY_AGAIN_AT.matcher(text);
        if (!m.find()) return null;
        int hour12 = Integer.parseInt(m.group(4));
        int minute = Integer.parseInt(m.group(5));
        if (hour12 < 1 || hour12 > 12 || minute > 59) return null;
        int hour24 = (hour12 % 12) + ("pm".equalsIgnoreCase(m.group(6)) ? 12 : 0);
        int year = m.group(3) != null ? Integer.parseInt(m.group(3)) : now.getYear();
        int month = m.group(1) != null ? MONTHS.indexOf(m.group(1).toLowerCase(Locale.ROOT)) + 1 : now.getMonthValue();
        int day = m.group(2) != null ? Integer.parseInt(m.group(2)) : now.getDayOfMonth();
        if (month < 1 || month > 12 || day < 1 || day > 31) return null;
        try {
            ZonedDateTime target = ZonedDateTime.of(LocalDateTime.of(year, month, day, hour24, minute), now.getZone());
            return target.plusMinutes(1).toEpochSecond();
        } catch (Exception e) {
            return null;
        }
    }

    private JsonNode sendRpcSync(String method, ObjectNode params) {
        CompletableFuture<JsonNode> future = sendRpcAsync(method, params);
        try {
            return future.get(rpcTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new PlanErrorException(PlanProvider.CHATGPT_PLAN, PlanErrorReason.UNREACHABLE);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PlanErrorException(PlanProvider.CHATGPT_PLAN, PlanErrorReason.OTHER);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof PlanErrorException planErr) {
                throw planErr;
            }
            throw new PlanErrorException(PlanProvider.CHATGPT_PLAN, PlanErrorReason.OTHER);
        }
    }

    private CompletableFuture<JsonNode> sendRpcAsync(String method, ObjectNode params) {
        long id = nextRpcId.getAndIncrement();
        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        pendingRpcs.put(id, future);
        ObjectNode req = JSON.createObjectNode();
        req.put("method", method);
        req.put("id", id);
        if (params != null) {
            req.set("params", params);
        }
        try {
            writeLine(req);
        } catch (IOException e) {
            pendingRpcs.remove(id);
            future.completeExceptionally(new PlanErrorException(PlanProvider.CHATGPT_PLAN, PlanErrorReason.BROKEN));
        }
        return future;
    }

    private void sendNotification(String method, ObjectNode params) {
        ObjectNode msg = JSON.createObjectNode();
        msg.put("method", method);
        if (params != null) {
            msg.set("params", params);
        }
        try {
            writeLine(msg);
        } catch (IOException ignored) {
        }
    }

    private void writeLine(ObjectNode payload) throws IOException {
        synchronized (writeLock) {
            BufferedWriter w = this.stdinWriter;
            if (w == null) {
                throw new IOException("Codex app-server stdin is closed");
            }
            w.write(JSON.writeValueAsString(payload));
            w.newLine();
            w.flush();
        }
    }

    private void failAllPendingAndTurns(PlanErrorException error) {
        for (Map.Entry<Long, CompletableFuture<JsonNode>> entry : pendingRpcs.entrySet()) {
            if (pendingRpcs.remove(entry.getKey(), entry.getValue())) {
                entry.getValue().completeExceptionally(error);
            }
        }
        for (TurnHandle handle : new ArrayList<>(activeTurns.values())) {
            handle.finishError(error);
        }
        activeTurns.clear();
    }

    private static String extractThreadId(JsonNode params) {
        if (params == null || !params.isObject()) return null;
        String id = textOf(params, "threadId");
        if (id != null) return id;
        return textOf(params.path("thread"), "id");
    }

    private static String textOf(JsonNode node, String field) {
        if (node == null || !node.isObject()) return null;
        JsonNode v = node.get(field);
        if (v != null && v.isTextual() && !v.asText().isBlank()) {
            return v.asText();
        }
        return null;
    }

    private static boolean supportsImageModality(JsonNode modalities) {
        if (modalities == null || !modalities.isArray()) {
            // Per app-server spec, missing inputModalities defaults to ["text", "image"].
            return true;
        }
        for (JsonNode m : modalities) {
            if ("image".equalsIgnoreCase(m.asText(""))) return true;
        }
        return false;
    }

    private static TokenUsage parseTokenUsage(JsonNode params) {
        JsonNode usage = params.has("tokenUsage") ? params.path("tokenUsage") : params.path("usage");
        if (!usage.isObject()) return null;
        JsonNode last = usage.has("last") && usage.get("last").isObject() ? usage.get("last") : usage;
        int input = last.path("inputTokens").asInt(last.path("input_tokens").asInt(0));
        int output = last.path("outputTokens").asInt(last.path("output_tokens").asInt(0));
        if (input <= 0 && output <= 0) return null;
        return new TokenUsage(input, output);
    }

    private static long normalizeEpochSeconds(long raw) {
        if (raw <= 0L) return 0L;
        return raw > 10_000_000_000L ? raw / 1000L : raw;
    }
}
