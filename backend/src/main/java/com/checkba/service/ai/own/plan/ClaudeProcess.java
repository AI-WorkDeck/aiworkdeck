// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own.plan;

import com.checkba.service.ai.ContextAssemblerService;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Per-conversation transport manager for {@code claude -p --input-format stream-json --output-format stream-json}
 * (INTERFACE-PLANS.md §3).
 *
 * <p>Owns ONLY CLI launch, owner-only temp files ({@code mcp-config.json} with {@code ${AWD_MCP_TOKEN}},
 * {@code settings.json} with {@code {"disableAllHooks":true}}, {@code system-prompt.txt}), stdin
 * NDJSON writing, stdout NDJSON event/error translation, and process-tree cleanup.
 *
 * <p>Never writes the real MCP token to disk, never passes {@code --fallback-model}, never logs
 * prompts/tokens/emails/raw errors, and cleans up every child process and temp file on stop,
 * plan state change, or JVM exit.
 */
@Component
@Slf4j
public class ClaudeProcess {

    public static final String MCP_TOOL_PREFIX = "mcp__awd__";
    static final String MCP_TOKEN_ENV_VAR = "AWD_MCP_TOKEN";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern HTTP_STATUS_PATTERN = Pattern.compile(
            "(?:API Error:\\s*|\\bHTTP\\s+)(\\d{3})\\b", Pattern.CASE_INSENSITIVE);

    public record LaunchRequest(
            String model,
            String systemPrompt,
            String mcpUrl,
            String mcpToken
    ) {
        public boolean hasMcp() {
            return mcpUrl != null && !mcpUrl.isBlank() && mcpToken != null && !mcpToken.isBlank();
        }

        @Override
        public String toString() {
            return "LaunchRequest[model=" + model + ", hasMcp=" + hasMcp() + "]";
        }
    }

    public record DeclaredToolUse(String id, String toolName, String argumentsJson) {
        @Override
        public String toString() {
            return "DeclaredToolUse[id=" + id + ", toolName=" + toolName + "]";
        }
    }

    public interface EventListener {
        default void onKeepAlive() { }
        default void onTextDelta(String delta) { }
        default void onReasoningDelta(String delta) { }
        default void onToolCallDelta() { }
        default void onAssistantToolUseBatch(List<DeclaredToolUse> toolUses) { }
        default void onCompleted(TokenUsage usage) { }
        default void onCancelled() { }
        default void onError(PlanErrorException error) { }
    }

    public final class Instance {
        private final Process process;
        private final boolean isolatedProcessGroup;
        private final BufferedWriter stdinWriter;
        private final Path tempDir;
        private final EventListener listener;
        private final Object writeLock = new Object();
        private final Object cleanupLock = new Object();
        private final AtomicBoolean stopped = new AtomicBoolean(false);
        private final AtomicBoolean terminal = new AtomicBoolean(false);
        private boolean cleanedUp;
        private final AtomicBoolean sawSystemInit = new AtomicBoolean(false);
        private final AtomicBoolean sawManagedMcpError = new AtomicBoolean(false);
        private final AtomicBoolean sawRateLimitRejected = new AtomicBoolean(false);
        private volatile long rateLimitResetEpochSeconds;
        private volatile PlanErrorReason assistantErrorReason;
        private final AtomicInteger streamedTextBlocksInCurrentMessage = new AtomicInteger(0);
        private volatile int inputTokens;
        private volatile int outputTokens;

        Instance(Process process, boolean isolatedProcessGroup, Path tempDir, EventListener listener) {
            this.process = process;
            this.isolatedProcessGroup = isolatedProcessGroup;
            this.stdinWriter = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
            this.tempDir = tempDir;
            this.listener = listener;
        }

        public boolean isAlive() {
            return process.isAlive() && !stopped.get() && !terminal.get();
        }

        public Path tempDir() {
            return tempDir;
        }

        public void sendUserMessage(ArrayNode contentBlocks) {
            if (stopped.get() || terminal.get()) {
                throw new PlanErrorException(PlanProvider.CLAUDE_PLAN, PlanErrorReason.OTHER);
            }
            ObjectNode envelope = JSON.createObjectNode();
            envelope.put("type", "user");
            ObjectNode message = envelope.putObject("message");
            message.put("role", "user");
            message.set("content", contentBlocks == null ? JSON.createArrayNode() : contentBlocks);
            try {
                synchronized (writeLock) {
                    stdinWriter.write(JSON.writeValueAsString(envelope));
                    stdinWriter.newLine();
                    stdinWriter.flush();
                }
            } catch (IOException e) {
                emitError(new PlanErrorException(PlanProvider.CLAUDE_PLAN, PlanErrorReason.BROKEN));
                throw new PlanErrorException(PlanProvider.CLAUDE_PLAN, PlanErrorReason.BROKEN);
            }
        }

        public void stop() {
            if (stopped.compareAndSet(false, true)) {
                cleanupProcessAndFiles();
                if (terminal.compareAndSet(false, true)) {
                    listener.onCancelled();
                }
            }
        }

        public void closeQuietly() {
            stopped.set(true);
            terminal.set(true);
            cleanupProcessAndFiles();
        }

        private void cleanupProcessAndFiles() {
            synchronized (cleanupLock) {
                if (cleanedUp) {
                    return;
                }
                cleanedUp = true;
                liveInstances.remove(this);
                try {
                    synchronized (writeLock) {
                        stdinWriter.close();
                    }
                } catch (IOException ignored) {
                }
                PlanProcessSupport.terminateProcessTree(process, isolatedProcessGroup, Duration.ofMillis(500));
                PlanProcessSupport.deleteQuietly(tempDir);
            }
        }

        void startReaders() {
            Thread stdoutThread = new Thread(this::readStdoutLoop, "awd-claude-stdout");
            stdoutThread.setDaemon(true);
            stdoutThread.start();

            Thread stderrThread = new Thread(this::readStderrLoop, "awd-claude-stderr");
            stderrThread.setDaemon(true);
            stderrThread.start();

            // Watch root process exit independently of stdout EOF so an inherited stdout FD in a
            // grandchild cannot keep readLine() hanging or leave an orphan alive.
            process.onExit().thenRun(() -> {
                if (stopped.get() || terminal.get()) return;
                try {
                    Thread.sleep(150);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                if (stopped.get() || terminal.get()) return;
                PlanErrorException failure = buildUnexpectedExitError(false);
                cleanupProcessAndFiles();
                emitError(failure);
            });
        }

        private void readStderrLoop() {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String lower = line.toLowerCase(Locale.ROOT);
                    if (lower.contains("managed-mcp.json")) {
                        sawManagedMcpError.set(true);
                    }
                    // Never log raw stderr lines.
                }
            } catch (IOException ignored) {
            }
        }

        private void readStdoutLoop() {
            boolean protocolCorrupted = false;
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (stopped.get() || terminal.get()) break;
                    if (line.isBlank()) continue;
                    JsonNode frame;
                    try {
                        frame = JSON.readTree(line);
                    } catch (JsonProcessingException malformed) {
                        protocolCorrupted = true;
                        log.warn("Claude process emitted malformed JSON frame");
                        break;
                    }
                    if (frame == null || !frame.isObject()) {
                        protocolCorrupted = true;
                        log.warn("Claude process emitted non-object JSON frame");
                        break;
                    }
                    handleFrame(frame);
                }
            } catch (IOException e) {
                log.debug("Claude process stdout closed");
            } finally {
                if (!stopped.get() && !terminal.get()) {
                    PlanErrorException failure = buildUnexpectedExitError(protocolCorrupted);
                    cleanupProcessAndFiles();
                    emitError(failure);
                } else {
                    cleanupProcessAndFiles();
                }
            }
        }

        private PlanErrorException buildUnexpectedExitError(boolean protocolCorrupted) {
            if (assistantErrorReason != null) {
                return new PlanErrorException(PlanProvider.CLAUDE_PLAN, assistantErrorReason,
                        assistantErrorReason == PlanErrorReason.USAGE_LIMIT ? positiveOrNull(rateLimitResetEpochSeconds) : null);
            }
            if (sawRateLimitRejected.get()) {
                return new PlanErrorException(PlanProvider.CLAUDE_PLAN, PlanErrorReason.USAGE_LIMIT,
                        positiveOrNull(rateLimitResetEpochSeconds));
            }
            if (sawManagedMcpError.get()) {
                return new PlanErrorException(PlanProvider.CLAUDE_PLAN, PlanErrorReason.OTHER);
            }
            if (protocolCorrupted) {
                return new PlanErrorException(PlanProvider.CLAUDE_PLAN, PlanErrorReason.OTHER);
            }
            if (!sawSystemInit.get()) {
                return new PlanErrorException(PlanProvider.CLAUDE_PLAN, PlanErrorReason.BROKEN);
            }
            return new PlanErrorException(PlanProvider.CLAUDE_PLAN, PlanErrorReason.OTHER);
        }

        private void handleFrame(JsonNode frame) {
            listener.onKeepAlive();
            String type = frame.path("type").asText("");
            switch (type) {
                case "system" -> {
                    if ("init".equals(frame.path("subtype").asText(""))) {
                        sawSystemInit.set(true);
                    }
                }
                case "stream_event" -> handleStreamEvent(frame.path("event"));
                case "rate_limit_event" -> handleRateLimitEvent(frame.path("rate_limit_info"));
                case "assistant" -> handleAssistantFrame(frame);
                case "result" -> handleResultFrame(frame);
                default -> {
                    // Keep-alive already refreshed.
                }
            }
        }

        private void handleStreamEvent(JsonNode event) {
            if (!event.isObject()) return;
            String eventType = event.path("type").asText("");
            switch (eventType) {
                case "message_start" -> {
                    streamedTextBlocksInCurrentMessage.set(0);
                    JsonNode usage = event.path("message").path("usage");
                    if (usage.isObject()) {
                        int in = usage.path("input_tokens").asInt(0);
                        if (in > 0) inputTokens = in;
                    }
                }
                case "content_block_delta" -> {
                    JsonNode delta = event.path("delta");
                    String deltaType = delta.path("type").asText("");
                    if ("text_delta".equals(deltaType)) {
                        String text = delta.path("text").asText("");
                        if (!text.isEmpty()) {
                            streamedTextBlocksInCurrentMessage.incrementAndGet();
                            listener.onTextDelta(text);
                        }
                    } else if ("thinking_delta".equals(deltaType)) {
                        String thinking = delta.path("thinking").asText("");
                        if (!thinking.isEmpty()) {
                            listener.onReasoningDelta(thinking);
                        }
                    } else if ("input_json_delta".equals(deltaType)) {
                        listener.onToolCallDelta();
                    }
                }
                case "message_delta" -> {
                    JsonNode usage = event.path("usage");
                    if (usage.isObject()) {
                        int out = usage.path("output_tokens").asInt(0);
                        if (out > 0) outputTokens = out;
                    }
                }
                default -> {
                    // ping, content_block_start/stop, message_stop -> keep-alive already called
                }
            }
        }

        private void handleRateLimitEvent(JsonNode info) {
            if (!info.isObject()) return;
            String status = info.path("status").asText("");
            long resetRaw = info.path("resetsAt").asLong(info.path("resets_at").asLong(0L));
            long resetSec = normalizeEpochSeconds(resetRaw);
            if ("rejected".equalsIgnoreCase(status)) {
                sawRateLimitRejected.set(true);
                if (resetSec > 0L) {
                    rateLimitResetEpochSeconds = resetSec;
                }
            } else if ("allowed".equalsIgnoreCase(status)) {
                sawRateLimitRejected.set(false);
                planPrograms.clearUsageLimit(PlanProvider.CLAUDE_PLAN);
            }
        }

        private void handleAssistantFrame(JsonNode frame) {
            // Check typed error on assistant frame first
            String err = frame.path("error").asText("");
            if (!err.isBlank()) {
                assistantErrorReason = classifyAssistantError(frame, err);
                return;
            }
            JsonNode message = frame.path("message");
            if (!message.isObject()) return;

            JsonNode usage = message.path("usage");
            if (usage.isObject()) {
                int in = usage.path("input_tokens").asInt(0);
                int out = usage.path("output_tokens").asInt(0);
                if (in > 0) inputTokens = in;
                if (out > 0) outputTokens = out;
            }

            String stopReason = message.path("stop_reason").asText("");
            JsonNode content = message.path("content");
            if (!content.isArray()) return;

            boolean streamedAnyText = streamedTextBlocksInCurrentMessage.getAndSet(0) > 0;
            List<DeclaredToolUse> toolUses = new ArrayList<>();
            boolean hasMalformedTool = false;

            for (JsonNode block : content) {
                if (!block.isObject()) continue;
                String blockType = block.path("type").asText("");
                if ("text".equals(blockType) && !streamedAnyText) {
                    String text = block.path("text").asText("");
                    if (!text.isEmpty()) {
                        listener.onTextDelta(text);
                    }
                } else if ("tool_use".equals(blockType)) {
                    String rawName = block.path("name").asText("");
                    String toolName = stripMcpPrefix(rawName);
                    if (toolName == null || toolName.isBlank()) {
                        continue;
                    }
                    JsonNode input = block.get("input");
                    if (input == null || !input.isObject()) {
                        hasMalformedTool = true;
                        continue;
                    }
                    String id = block.path("id").asText("");
                    try {
                        String argsJson = JSON.writeValueAsString(input);
                        toolUses.add(new DeclaredToolUse(id, toolName, argsJson));
                    } catch (JsonProcessingException e) {
                        hasMalformedTool = true;
                    }
                }
            }

            if ("max_tokens".equals(stopReason) || hasMalformedTool) {
                // Truncated or malformed tool call: NEVER emit executable tool uses.
                return;
            }
            if (!toolUses.isEmpty()) {
                listener.onAssistantToolUseBatch(List.copyOf(toolUses));
            }
        }

        private void handleResultFrame(JsonNode frame) {
            boolean isError = frame.path("is_error").asBoolean(false);
            String subtype = frame.path("subtype").asText("");
            boolean errorSubtype = subtype.startsWith("error_");

            JsonNode usage = frame.path("usage");
            if (usage.isObject()) {
                int in = usage.path("input_tokens").asInt(0);
                int out = usage.path("output_tokens").asInt(0);
                if (in > 0) inputTokens = in;
                if (out > 0) outputTokens = out;
            }

            if (isError || errorSubtype || assistantErrorReason != null) {
                PlanErrorException error = classifyResultError(frame);
                emitError(error);
            } else {
                emitCompleted();
            }
        }

        private PlanErrorReason classifyAssistantError(JsonNode frame, String errCode) {
            String lower = errCode.trim().toLowerCase(Locale.ROOT);
            if ("authentication_failed".equals(lower)) {
                int status = extractHttpStatus(frame, extractAssistantText(frame));
                if (status >= 500 && status <= 599) return PlanErrorReason.BUSY;
                if (status == 403) return PlanErrorReason.OTHER;
                return PlanErrorReason.SIGNED_OUT;
            }
            if ("model_not_found".equals(lower)) {
                return PlanErrorReason.MODEL_UNAVAILABLE;
            }
            if ("rate_limit".equals(lower) || "rate_limit_error".equals(lower)) {
                return sawRateLimitRejected.get() ? PlanErrorReason.USAGE_LIMIT : PlanErrorReason.RATE_LIMITED;
            }
            return PlanErrorReason.OTHER;
        }

        private PlanErrorException classifyResultError(JsonNode frame) {
            String resultText = frame.path("result").asText("");
            StringBuilder errorsBuf = new StringBuilder(resultText);
            JsonNode errorsArr = frame.path("errors");
            if (errorsArr.isArray()) {
                for (JsonNode e : errorsArr) {
                    if (e.isTextual()) errorsBuf.append(' ').append(e.asText());
                }
            }
            String combined = errorsBuf.toString();
            String lower = combined.toLowerCase(Locale.ROOT);
            int httpStatus = extractHttpStatus(frame, combined);

            if (assistantErrorReason == PlanErrorReason.SIGNED_OUT) {
                return new PlanErrorException(PlanProvider.CLAUDE_PLAN, PlanErrorReason.SIGNED_OUT);
            }
            if (sawRateLimitRejected.get()) {
                return new PlanErrorException(PlanProvider.CLAUDE_PLAN, PlanErrorReason.USAGE_LIMIT,
                        positiveOrNull(rateLimitResetEpochSeconds));
            }
            if (assistantErrorReason != null && assistantErrorReason != PlanErrorReason.OTHER) {
                return new PlanErrorException(PlanProvider.CLAUDE_PLAN, assistantErrorReason);
            }
            if (sawManagedMcpError.get() || lower.contains("managed-mcp.json")) {
                return new PlanErrorException(PlanProvider.CLAUDE_PLAN, PlanErrorReason.OTHER);
            }
            if (httpStatus == 401 || lower.contains("authentication_failed")
                    || lower.contains("not logged in") || lower.contains("token_revoked")) {
                return new PlanErrorException(PlanProvider.CLAUDE_PLAN, PlanErrorReason.SIGNED_OUT);
            }
            if (httpStatus == 429) {
                if (lower.contains("usage limit") || lower.contains("weekly") || lower.contains("session limit")
                        || lower.contains("plan limit")) {
                    return new PlanErrorException(PlanProvider.CLAUDE_PLAN, PlanErrorReason.USAGE_LIMIT,
                            positiveOrNull(rateLimitResetEpochSeconds));
                }
                return new PlanErrorException(PlanProvider.CLAUDE_PLAN, PlanErrorReason.RATE_LIMITED);
            }
            if (httpStatus == 404 || lower.contains("model_not_found") || lower.contains("model not found")) {
                return new PlanErrorException(PlanProvider.CLAUDE_PLAN, PlanErrorReason.MODEL_UNAVAILABLE);
            }
            if (httpStatus == 413 || lower.contains("prompt is too long") || lower.contains("context length")
                    || lower.contains("context window") || lower.contains("too many tokens")) {
                return new PlanErrorException(PlanProvider.CLAUDE_PLAN, PlanErrorReason.CONTEXT);
            }
            if ((httpStatus >= 500 && httpStatus <= 599) || lower.contains("overloaded")
                    || lower.contains("service unavailable") || lower.contains("bad gateway")) {
                return new PlanErrorException(PlanProvider.CLAUDE_PLAN, PlanErrorReason.BUSY);
            }
            if (lower.contains("econnrefused") || lower.contains("enotfound") || lower.contains("network")
                    || lower.contains("connection reset") || lower.contains("fetch failed")) {
                return new PlanErrorException(PlanProvider.CLAUDE_PLAN, PlanErrorReason.UNREACHABLE);
            }
            if (lower.contains("refusal") || lower.contains("content_policy") || lower.contains("usage policy")) {
                return new PlanErrorException(PlanProvider.CLAUDE_PLAN, PlanErrorReason.REFUSED);
            }
            return new PlanErrorException(PlanProvider.CLAUDE_PLAN, PlanErrorReason.OTHER);
        }

        private void emitCompleted() {
            if (terminal.compareAndSet(false, true)) {
                planPrograms.clearUsageLimit(PlanProvider.CLAUDE_PLAN);
                TokenUsage usage = (inputTokens > 0 || outputTokens > 0)
                        ? new TokenUsage(inputTokens, outputTokens) : null;
                listener.onCompleted(usage);
            }
        }

        private void emitError(PlanErrorException error) {
            if (terminal.compareAndSet(false, true)) {
                if (error != null && error.reason() == PlanErrorReason.USAGE_LIMIT) {
                    planPrograms.recordUsageLimit(PlanProvider.CLAUDE_PLAN, error.resetAtEpochSeconds());
                }
                listener.onError(error);
            }
        }
    }

    private final PlanPrograms planPrograms;
    private final Set<Instance> liveInstances = ConcurrentHashMap.newKeySet();
    private final Thread shutdownHook;

    @Autowired
    public ClaudeProcess(PlanPrograms planPrograms) {
        this(planPrograms, true);
    }

    ClaudeProcess(PlanPrograms planPrograms, boolean registerShutdownHook) {
        this.planPrograms = Objects.requireNonNull(planPrograms, "planPrograms");
        this.planPrograms.addChangeListener(provider -> {
            if (provider == PlanProvider.CLAUDE_PLAN) {
                stopAll();
            }
        });
        if (registerShutdownHook) {
            this.shutdownHook = new Thread(this::stopAll, "awd-claude-process-shutdown");
            Runtime.getRuntime().addShutdownHook(this.shutdownHook);
        } else {
            this.shutdownHook = null;
        }
    }

    public int liveCount() {
        return liveInstances.size();
    }

    static String buildMcpConfigJson(String mcpUrl) {
        ObjectNode root = JSON.createObjectNode();
        ObjectNode servers = root.putObject("mcpServers");
        if (mcpUrl != null && !mcpUrl.isBlank()) {
            ObjectNode awd = servers.putObject("awd");
            awd.put("type", "http");
            awd.put("url", mcpUrl);
            ObjectNode headers = awd.putObject("headers");
            headers.put("Authorization", "Bearer ${" + MCP_TOKEN_ENV_VAR + "}");
        }
        try {
            return JSON.writeValueAsString(root);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    static List<String> buildLaunchCommand(List<String> baseCommand, String model,
                                           Path mcpConfigFile, Path settingsFile,
                                           Path systemPromptFile, boolean hasMcp,
                                           boolean batch, boolean windows) {
        List<String> args = new ArrayList<>();
        args.add("-p");
        args.add("--input-format");
        args.add("stream-json");
        args.add("--output-format");
        args.add("stream-json");
        args.add("--include-partial-messages");
        args.add("--verbose");
        if (model != null && !model.isBlank()) {
            args.add("--model");
            args.add(model.trim());
        }
        args.add("--tools");
        args.add("");
        args.add("--strict-mcp-config");
        args.add("--mcp-config");
        args.add(mcpConfigFile.toString());
        args.add("--setting-sources");
        args.add("");
        args.add("--settings");
        args.add(settingsFile.toString());
        args.add("--disable-slash-commands");
        args.add("--no-chrome");
        args.add("--no-session-persistence");
        args.add("--permission-mode");
        args.add("dontAsk");
        if (hasMcp) {
            args.add("--allowedTools");
            args.add("mcp__awd");
        }
        args.add("--system-prompt-file");
        args.add(systemPromptFile.toString());
        return PlanProcessSupport.buildCommand(baseCommand, args, batch, windows);
    }

    static List<String> buildLaunchCommand(List<String> baseCommand, String model,
                                           Path mcpConfigFile, Path settingsFile,
                                           Path systemPromptFile, boolean hasMcp, boolean windows) {
        return buildLaunchCommand(baseCommand, model, mcpConfigFile, settingsFile, systemPromptFile, hasMcp, false, windows);
    }

    public Instance launch(LaunchRequest request, EventListener listener) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(listener, "listener");
        PlanPrograms.ProgramInfo info = planPrograms.requireReady(PlanProvider.CLAUDE_PLAN);

        Path homeDir = Path.of(info.home());
        Path tempDir = homeDir.resolve("awd-tmp").resolve("run-" + UUID.randomUUID());
        Path mcpConfigFile = tempDir.resolve("mcp-config.json");
        Path settingsFile = tempDir.resolve("settings.json");
        Path systemPromptFile = tempDir.resolve("system-prompt.txt");
        Path emptyCwd = tempDir.resolve("cwd");

        try {
            PlanProcessSupport.ensurePrivateDirectory(homeDir);
            PlanProcessSupport.ensurePrivateDirectory(tempDir);
            PlanProcessSupport.ensurePrivateDirectory(emptyCwd);
            PlanProcessSupport.writePrivateFileAtomic(mcpConfigFile, buildMcpConfigJson(request.hasMcp() ? request.mcpUrl() : null));
            PlanProcessSupport.writePrivateFileAtomic(settingsFile, "{\"disableAllHooks\":true}");
            String sysPrompt = request.systemPrompt() == null ? ""
                    : request.systemPrompt().replace(ContextAssemblerService.SYSTEM_VOLATILE_SEPARATOR, "");
            PlanProcessSupport.writePrivateFileAtomic(systemPromptFile, sysPrompt);
        } catch (IOException e) {
            PlanProcessSupport.deleteQuietly(tempDir);
            log.warn("Failed to prepare Claude temp config files");
            throw new PlanErrorException(PlanProvider.CLAUDE_PLAN, PlanErrorReason.BROKEN);
        }

        PlanProcessSupport.PreparedCommand prepared;
        try {
            List<String> argv = buildLaunchCommand(info.command(), request.model(),
                    mcpConfigFile, settingsFile, systemPromptFile, request.hasMcp(),
                    info.batch(), PlanProcessSupport.isWindows());
            prepared = PlanProcessSupport.prepareForLaunch(argv, PlanProcessSupport.isWindows());
        } catch (IllegalArgumentException e) {
            PlanProcessSupport.deleteQuietly(tempDir);
            throw new PlanErrorException(PlanProvider.CLAUDE_PLAN, PlanErrorReason.BROKEN);
        }

        ProcessBuilder pb = new ProcessBuilder(prepared.argv());
        pb.directory(emptyCwd.toFile());
        Map<String, String> env = pb.environment();
        PlanProcessSupport.scrubInheritedEnvironment(env);
        PlanProcessSupport.applyDesktopEnv(env, info.env());
        PlanProcessSupport.keepLoopbackOffProxy(env);
        env.put("CLAUDE_CONFIG_DIR", homeDir.toString());
        env.put("ENABLE_TOOL_SEARCH", "false");
        env.put("MCP_TOOL_TIMEOUT", "3600000");
        env.put("CLAUDE_CODE_DISABLE_AUTO_MEMORY", "1");
        env.put("CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC", "1");
        if (request.hasMcp()) {
            env.put(MCP_TOKEN_ENV_VAR, request.mcpToken());
        }

        Process started;
        try {
            started = pb.start();
        } catch (IOException e) {
            PlanProcessSupport.deleteQuietly(tempDir);
            log.warn("Failed to start Claude process");
            throw new PlanErrorException(PlanProvider.CLAUDE_PLAN, PlanErrorReason.BROKEN);
        }

        Instance instance = new Instance(started, prepared.isolatedProcessGroup(), tempDir, listener);
        liveInstances.add(instance);
        instance.startReaders();
        return instance;
    }

    @PreDestroy
    void close() {
        stopAll();
        PlanProcessSupport.removeShutdownHook(shutdownHook);
    }

    public void stopAll() {
        for (Instance instance : new ArrayList<>(liveInstances)) {
            instance.stop();
        }
        liveInstances.clear();
    }

    static String stripMcpPrefix(String rawName) {
        if (rawName == null || rawName.isBlank()) return null;
        if (rawName.startsWith(MCP_TOOL_PREFIX)) {
            return rawName.substring(MCP_TOOL_PREFIX.length());
        }
        return null;
    }

    private static String extractAssistantText(JsonNode frame) {
        JsonNode content = frame.path("message").path("content");
        if (!content.isArray()) return "";
        StringBuilder sb = new StringBuilder();
        for (JsonNode block : content) {
            if ("text".equals(block.path("type").asText(""))) {
                sb.append(block.path("text").asText("")).append('\n');
            }
        }
        return sb.toString();
    }

    private static int extractHttpStatus(JsonNode frame, String text) {
        int s = frame.path("api_error_status").asInt(frame.path("apiErrorStatus").asInt(0));
        if (s >= 100 && s <= 599) return s;
        if (text != null) {
            Matcher m = HTTP_STATUS_PATTERN.matcher(text);
            if (m.find()) {
                return Integer.parseInt(m.group(1));
            }
        }
        return 0;
    }

    private static long normalizeEpochSeconds(long raw) {
        if (raw <= 0L) return 0L;
        return raw > 10_000_000_000L ? raw / 1000L : raw;
    }

    private static Long positiveOrNull(long value) {
        return value > 0L ? value : null;
    }
}
