// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import com.checkba.service.ai.CancellableStreamingChatModel;
import com.checkba.service.ai.ContextAssemblerService;
import com.checkba.service.ai.OpenRouterStreamingChatModel;
import com.checkba.service.ai.ReasoningStreamingHandler;
import com.checkba.util.ProductIdentity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.ConnectionPool;
import okhttp3.Dispatcher;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.ResponseBody;
import okio.BufferedSource;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Anthropic Messages API ({@code POST /v1/messages}) streaming model using direct OkHttp + SSE
 * for the user's own Claude account (zero SDK dependency).
 *
 * <p>Adheres strictly to the Anthropic Messages API contract:
 * <ul>
 *   <li>Explicit {@code x-api-key} and {@code anthropic-version: 2026-10-21} headers; zero retries and no redirects.</li>
 *   <li>Never sends {@code temperature}, {@code top_p}, {@code top_k}, thinking {@code budget_tokens},
 *       or forced specific tool choices.</li>
 *   <li>Uses adaptive thinking ({@code display: "summarized"}, {@code drop_block} binding with
 *       {@code anthropic-beta: thinking-binding-controls-2026-08-01}) on Opus/Sonnet, adding
 *       {@code output_config.effort: "low"} + thinking headroom on small/capped requests; keeps
 *       {@code thinking.type: "disabled"} on Haiku.</li>
 *   <li>Splits system prompts on {@link ContextAssemblerService#SYSTEM_VOLATILE_SEPARATOR} without
 *       ever transmitting the separator.</li>
 *   <li>Preserves exact interleaved order of assistant content blocks (thinking, redacted_thinking,
 *       text, tool_use) with signatures, replaying only on exact tool_use ID-set match.</li>
 *   <li>Only executes tools when {@code stop_reason == tool_use}, {@code message_stop} was received,
 *       and every {@code tool_use} block closed with complete, valid JSON object arguments.</li>
 * </ul>
 */
public final class ClaudeStreamingChatModel implements CancellableStreamingChatModel {

    private static final String DEFAULT_BASE_URL = "https://api.anthropic.com";
    private static final String ANTHROPIC_VERSION = "2026-10-21";
    private static final String THINKING_BINDING_BETA = "thinking-binding-controls-2026-08-01";

    private static final MediaType JSON_MEDIA = MediaType.get("application/json; charset=utf-8");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long DEFAULT_MAX_TOKENS = 64_000L;
    private static final long ONE_SHOT_MAX_TOKENS = 16_000L;
    private static final long SMALL_THINKING_HEADROOM = 8_192L;
    private static final int MAX_CACHED_TURNS = 1024;

    private static final OkHttpClient SHARED_CLIENT = createSharedClient();

    private static OkHttpClient createSharedClient() {
        AtomicInteger n = new AtomicInteger();
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                0, Integer.MAX_VALUE, 60, TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                r -> {
                    Thread t = new Thread(r, "OkHttp Dispatcher (claude-messages) " + n.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                });
        Dispatcher dispatcher = new Dispatcher(exec);
        dispatcher.setMaxRequestsPerHost(32);
        return new OkHttpClient.Builder()
                .dispatcher(dispatcher)
                .connectionPool(new ConnectionPool(5, 30, TimeUnit.SECONDS))
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .build();
    }

    private sealed interface SavedTurnBlock
            permits SavedThinking, SavedRedactedThinking, SavedText, SavedToolUse {
        ObjectNode toJson();
    }

    private record SavedThinking(String thinking, String signature) implements SavedTurnBlock {
        @Override
        public ObjectNode toJson() {
            ObjectNode n = JSON.createObjectNode();
            n.put("type", "thinking");
            n.put("thinking", thinking == null ? "" : thinking);
            n.put("signature", signature == null ? "" : signature);
            return n;
        }
    }

    private record SavedRedactedThinking(String data) implements SavedTurnBlock {
        @Override
        public ObjectNode toJson() {
            ObjectNode n = JSON.createObjectNode();
            n.put("type", "redacted_thinking");
            n.put("data", data == null ? "" : data);
            return n;
        }
    }

    private record SavedText(String text) implements SavedTurnBlock {
        @Override
        public ObjectNode toJson() {
            ObjectNode n = JSON.createObjectNode();
            n.put("type", "text");
            n.put("text", text);
            return n;
        }
    }

    private record SavedToolUse(String id, String name, String argumentsJson) implements SavedTurnBlock {
        @Override
        public ObjectNode toJson() {
            return encodeToolUse(id, name, argumentsJson);
        }
    }

    private record SavedAssistantTurn(Set<String> toolUseIds, List<SavedTurnBlock> blocks) {
    }

    private static final Map<String, SavedAssistantTurn> TURN_CACHE = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, SavedAssistantTurn> eldest) {
                    return size() > MAX_CACHED_TURNS;
                }
            });

    private final OkHttpClient client;
    private final String endpoint;
    private final String endpointKey;
    private final String apiKey;
    private final String modelName;
    private volatile boolean oneShot;
    private volatile String effort;

    public ClaudeStreamingChatModel(String apiKey, String baseUrl, String modelName, Duration timeout) {
        this.modelName = Objects.requireNonNull(modelName, "modelName");
        String resolvedBase = (baseUrl == null || baseUrl.isBlank()) ? DEFAULT_BASE_URL : baseUrl.trim();
        String trimmed = resolvedBase.endsWith("/") ? resolvedBase.substring(0, resolvedBase.length() - 1) : resolvedBase;
        this.endpoint = trimmed.endsWith("/v1") ? trimmed + "/messages" : trimmed + "/v1/messages";
        this.endpointKey = (baseUrl == null || baseUrl.isBlank()) ? "anthropic-default" : trimmed;
        this.apiKey = apiKey == null ? "" : apiKey;
        Duration t = timeout == null ? Duration.ofSeconds(60) : timeout;
        this.client = SHARED_CLIENT.newBuilder()
                .callTimeout(t)
                .connectTimeout(t)
                .readTimeout(t)
                .writeTimeout(t)
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .build();
    }

    @Override
    public String modelName() {
        return modelName;
    }

    /** The level the user picked for a normal turn; null sends none. Small requests always use low. */
    ClaudeStreamingChatModel effort(String level) {
        this.effort = level;
        return this;
    }

    @Override
    public ClaudeStreamingChatModel oneShot() {
        this.oneShot = true;
        return this;
    }

    @Override
    public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
        generateWithCanceller(messages, null, handler);
    }

    @Override
    public void generate(List<ChatMessage> messages, ToolSpecification toolSpecification,
                         StreamingResponseHandler<AiMessage> handler) {
        generateWithCanceller(messages, toolSpecification == null ? null : List.of(toolSpecification), handler);
    }

    @Override
    public void generate(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                         StreamingResponseHandler<AiMessage> handler) {
        generateWithCanceller(messages, toolSpecifications, handler);
    }

    @Override
    public Runnable generateWithCanceller(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                                          StreamingResponseHandler<AiMessage> handler) {
        return send(messages, toolSpecifications, null, null, handler);
    }

    @Override
    public Runnable generateForBlocking(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                                        Integer maxOutputTokens, StreamingResponseHandler<AiMessage> handler) {
        return send(messages, toolSpecifications, maxOutputTokens, null, handler);
    }

    @Override
    public Runnable consultRound(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                                 String toolChoice, StreamingResponseHandler<AiMessage> handler) {
        return send(messages, toolSpecifications, null, toolChoice, handler);
    }

    private Runnable send(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                          Integer maxOutputTokens, String consultToolChoice,
                          StreamingResponseHandler<AiMessage> handler) {
        boolean sendBindingBeta = !isHaikuModel(modelName);
        Call call;
        try {
            ObjectNode payload = buildRequestPayload(messages, toolSpecifications, maxOutputTokens, consultToolChoice);
            String body = JSON.writeValueAsString(payload);
            Request.Builder rb = new Request.Builder()
                    .url(endpoint)
                    .header("Accept", "text/event-stream")
                    .header("anthropic-version", ANTHROPIC_VERSION)
                    .header("User-Agent", ProductIdentity.userAgent("ai-gateway"))
                    .post(RequestBody.create(body, JSON_MEDIA));
            if (!apiKey.isBlank()) {
                rb.header("x-api-key", apiKey);
            }
            if (sendBindingBeta) {
                rb.header("anthropic-beta", THINKING_BINDING_BETA);
            }
            call = client.newCall(rb.build());
        } catch (Throwable t) {
            handler.onError(OwnAiException.translate(OwnAiProvider.CLAUDE, t));
            return () -> {};
        }

        ResponseSession session = new ResponseSession(handler);
        AtomicReference<Call> activeCall = new AtomicReference<>(call);
        AtomicBoolean cancelled = new AtomicBoolean(false);

        if (cancelled.get()) {
            call.cancel();
            session.fail(new IOException("Canceled"));
            return () -> {};
        }

        call.enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                if (cancelled.get()) {
                    session.fail(new IOException("Canceled"));
                } else {
                    session.fail(OwnAiException.translate(OwnAiProvider.CLAUDE, e));
                }
            }

            @Override
            public void onResponse(Call call, okhttp3.Response response) {
                boolean completed = false;
                try (okhttp3.Response r = response) {
                    ResponseBody rb0 = r.body();
                    if (!r.isSuccessful()) {
                        String errBody = rb0 == null ? "" : rb0.string();
                        session.fail(OwnAiException.fromHttp(OwnAiProvider.CLAUDE, r.code(), errBody));
                        return;
                    }
                    if (rb0 == null) {
                        session.fail(new OwnAiException(OwnAiProvider.CLAUDE, OwnAiException.Reason.OTHER));
                        return;
                    }
                    String ct = r.header("Content-Type", "");
                    if (isJsonContentType(ct)) {
                        String jsonBody = rb0.string();
                        session.fail(OwnAiException.fromStreamErrorPayload(OwnAiProvider.CLAUDE, jsonBody));
                        return;
                    }
                    completed = session.consume(rb0.source());
                } catch (Throwable t) {
                    if (cancelled.get()) {
                        session.fail(new IOException("Canceled"));
                    } else {
                        session.fail(OwnAiException.translate(OwnAiProvider.CLAUDE, t));
                    }
                    return;
                }
                if (completed) {
                    session.finish();
                }
            }
        });

        return () -> {
            cancelled.set(true);
            session.markCancelled();
            Call c = activeCall.get();
            if (c != null) c.cancel();
            session.fail(new IOException("Canceled"));
        };
    }

    private static boolean isJsonContentType(String contentType) {
        if (contentType == null) return false;
        String lower = contentType.toLowerCase(Locale.ROOT);
        return lower.contains("application/json") && !lower.contains("text/event-stream");
    }

    private static boolean isHaikuModel(String model) {
        return model != null && model.toLowerCase(Locale.ROOT).contains("haiku");
    }

    private static long maxTokensCapFor(String model) {
        if (model != null && model.toLowerCase(Locale.ROOT).contains("opus")) {
            return 128_000L;
        }
        return 64_000L;
    }

    private ObjectNode buildRequestPayload(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                                           Integer maxOutputTokens, String consultToolChoice) {
        boolean smallRequest = oneShot || maxOutputTokens != null;
        boolean haiku = isHaikuModel(modelName);
        long modelCap = maxTokensCapFor(modelName);
        long requestedMaxTokens;
        if (maxOutputTokens != null) {
            long base = Math.max(1L, maxOutputTokens.longValue());
            requestedMaxTokens = haiku ? base : base + SMALL_THINKING_HEADROOM;
        } else {
            requestedMaxTokens = oneShot ? ONE_SHOT_MAX_TOKENS : DEFAULT_MAX_TOKENS;
        }
        long effectiveMaxTokens = Math.min(modelCap, requestedMaxTokens);

        ObjectNode root = JSON.createObjectNode();
        root.put("model", modelName);
        root.put("max_tokens", effectiveMaxTokens);
        root.put("stream", true);

        // Thinking: Opus/Sonnet reject thinking=disabled, so always use adaptive + display=summarized + drop_block,
        // adding output_config.effort=low on small/capped requests. Haiku keeps thinking=disabled.
        // Never send temperature, top_p, top_k, or thinking budget_tokens.
        if (haiku) {
            root.putObject("thinking").put("type", "disabled");
        } else {
            ObjectNode thinking = root.putObject("thinking");
            thinking.put("type", "adaptive");
            thinking.put("display", "summarized");
            thinking.putObject("block_binding").put("prefix_mismatch_behavior", "drop_block");
            String level = smallRequest ? "low" : effort;
            if (level != null) {
                root.putObject("output_config").put("effort", level);
            }
        }

        // System blocks split on SYSTEM_VOLATILE_SEPARATOR; separator never transmitted.
        ArrayNode systemBlocks = extractSystemBlocks(messages);
        if (!systemBlocks.isEmpty()) {
            root.set("system", systemBlocks);
        }

        // Conversation messages (coalesce adjacent same-role turns for Anthropic's alternation rule).
        ArrayNode converted = convertMessages(messages);
        root.set("messages", converted);

        // Tools: never force a specific tool; only honor "none" when consult round forbids tool use.
        boolean streamingTools = !smallRequest;
        if (toolSpecifications != null && !toolSpecifications.isEmpty()) {
            ArrayNode tools = root.putArray("tools");
            for (ToolSpecification spec : toolSpecifications) {
                tools.add(encodeTool(spec, streamingTools));
            }
            if ("none".equals(consultToolChoice)) {
                root.putObject("tool_choice").put("type", "none");
            }
        }
        return root;
    }

    private ArrayNode extractSystemBlocks(List<ChatMessage> messages) {
        ArrayNode blocks = JSON.createArrayNode();
        if (messages == null) return blocks;
        String sep = ContextAssemblerService.SYSTEM_VOLATILE_SEPARATOR;
        for (ChatMessage msg : messages) {
            if (!(msg instanceof SystemMessage sm)) continue;
            String text = sm.text();
            if (text == null || text.isEmpty()) continue;
            int at = text.indexOf(sep);
            if (at < 0) {
                ObjectNode b = JSON.createObjectNode();
                b.put("type", "text");
                b.put("text", text);
                if (!oneShot) b.putObject("cache_control").put("type", "ephemeral");
                blocks.add(b);
            } else {
                String stable = text.substring(0, at);
                String tail = text.substring(at + sep.length()).replace(sep, "");
                if (!stable.isEmpty()) {
                    ObjectNode b = JSON.createObjectNode();
                    b.put("type", "text");
                    b.put("text", stable);
                    if (!oneShot) b.putObject("cache_control").put("type", "ephemeral");
                    blocks.add(b);
                }
                if (!tail.isEmpty()) {
                    ObjectNode b = JSON.createObjectNode();
                    b.put("type", "text");
                    b.put("text", tail);
                    blocks.add(b);
                }
            }
        }
        return blocks;
    }

    private ArrayNode convertMessages(List<ChatMessage> messages) {
        ArrayNode out = JSON.createArrayNode();
        if (messages == null) return out;
        String currentRole = null;
        List<ObjectNode> currentBlocks = new ArrayList<>();

        for (ChatMessage msg : messages) {
            if (msg instanceof SystemMessage) continue;
            String role;
            List<ObjectNode> blocks = new ArrayList<>();
            if (msg instanceof UserMessage um) {
                role = "user";
                if (um.contents() != null) {
                    for (Content c : um.contents()) {
                        if (c instanceof TextContent tc && tc.text() != null && !tc.text().isBlank()) {
                            ObjectNode tb = JSON.createObjectNode();
                            tb.put("type", "text");
                            tb.put("text", tc.text());
                            blocks.add(tb);
                        } else if (c instanceof ImageContent ic) {
                            ObjectNode img = encodeImage(ic.image());
                            if (img != null) blocks.add(img);
                        }
                    }
                }
                if (blocks.isEmpty()) continue;
            } else if (msg instanceof ToolExecutionResultMessage tr) {
                role = "user";
                ObjectNode res = JSON.createObjectNode();
                res.put("type", "tool_result");
                res.put("tool_use_id", tr.id() == null ? "" : tr.id());
                res.put("content", tr.text() == null ? "" : tr.text());
                blocks.add(res);
            } else if (msg instanceof AiMessage ai) {
                role = "assistant";
                SavedAssistantTurn cachedTurn = lookupTurn(ai);
                if (cachedTurn != null) {
                    for (SavedTurnBlock block : cachedTurn.blocks()) {
                        blocks.add(block.toJson());
                    }
                } else {
                    if (ai.text() != null && !ai.text().isBlank()) {
                        ObjectNode tb = JSON.createObjectNode();
                        tb.put("type", "text");
                        tb.put("text", ai.text());
                        blocks.add(tb);
                    }
                    if (ai.hasToolExecutionRequests()) {
                        for (ToolExecutionRequest req : ai.toolExecutionRequests()) {
                            blocks.add(encodeToolUse(req.id(), req.name(), req.arguments()));
                        }
                    }
                }
                if (blocks.isEmpty()) continue;
            } else {
                continue;
            }

            if (role.equals(currentRole)) {
                currentBlocks.addAll(blocks);
            } else {
                flushMessage(out, currentRole, currentBlocks);
                currentRole = role;
                currentBlocks = new ArrayList<>(blocks);
            }
        }
        flushMessage(out, currentRole, currentBlocks);
        return out;
    }

    private static void flushMessage(ArrayNode out, String role, List<ObjectNode> blocks) {
        if (role == null || blocks.isEmpty()) return;
        ObjectNode msg = JSON.createObjectNode();
        msg.put("role", role);
        ArrayNode content = msg.putArray("content");
        for (ObjectNode b : blocks) {
            content.add(b);
        }
        out.add(msg);
    }

    private static ObjectNode encodeImage(Image image) {
        if (image == null) return null;
        if (image.base64Data() != null && !image.base64Data().isBlank()) {
            String mime = image.mimeType() == null || image.mimeType().isBlank() ? "image/png" : image.mimeType().trim();
            String mediaType = switch (mime) {
                case "image/jpeg", "image/jpg" -> "image/jpeg";
                case "image/gif" -> "image/gif";
                case "image/webp" -> "image/webp";
                default -> "image/png";
            };
            ObjectNode img = JSON.createObjectNode();
            img.put("type", "image");
            ObjectNode src = img.putObject("source");
            src.put("type", "base64");
            src.put("media_type", mediaType);
            src.put("data", image.base64Data());
            return img;
        }
        if (image.url() != null) {
            ObjectNode img = JSON.createObjectNode();
            img.put("type", "image");
            ObjectNode src = img.putObject("source");
            src.put("type", "url");
            src.put("url", image.url().toString());
            return img;
        }
        return null;
    }

    private static ObjectNode encodeToolUse(String id, String name, String argumentsJson) {
        ObjectNode inputObj = JSON.createObjectNode();
        if (argumentsJson != null && !argumentsJson.isBlank()) {
            try {
                JsonNode node = JSON.readTree(argumentsJson);
                if (node instanceof ObjectNode obj) {
                    inputObj = obj.deepCopy();
                }
            } catch (IOException ignored) {
                // Leave empty object if historical arguments cannot be parsed
            }
        }
        ObjectNode tu = JSON.createObjectNode();
        tu.put("type", "tool_use");
        tu.put("id", id == null ? "" : id);
        tu.put("name", name == null ? "" : name);
        tu.set("input", inputObj);
        return tu;
    }

    private static ObjectNode encodeTool(ToolSpecification spec, boolean streamingTools) {
        Map<String, Object> schemaMap = OwnAiToolArgs.toSchemaMap(spec.parameters());
        schemaMap.putIfAbsent("type", "object");
        schemaMap.putIfAbsent("properties", Map.of());
        ObjectNode tool = JSON.createObjectNode();
        tool.put("name", spec.name());
        if (spec.description() != null && !spec.description().isBlank()) {
            tool.put("description", spec.description());
        }
        tool.set("input_schema", JSON.valueToTree(schemaMap));
        if (streamingTools) {
            tool.put("eager_input_streaming", true);
        }
        return tool;
    }

    private static Set<String> extractToolIds(List<ToolExecutionRequest> requests) {
        Set<String> ids = new TreeSet<>();
        if (requests == null) return ids;
        for (ToolExecutionRequest req : requests) {
            if (req != null && req.id() != null && !req.id().isBlank()) {
                ids.add(req.id());
            }
        }
        return ids;
    }

    private String cacheKey(Set<String> sortedToolIds) {
        return endpointKey + "\0" + modelName + "\0" + String.join("\u001f", sortedToolIds);
    }

    private SavedAssistantTurn lookupTurn(AiMessage ai) {
        if (!ai.hasToolExecutionRequests()) return null;
        Set<String> ids = extractToolIds(ai.toolExecutionRequests());
        if (ids.isEmpty() || ids.size() != ai.toolExecutionRequests().size()) return null;
        SavedAssistantTurn cached = TURN_CACHE.get(cacheKey(ids));
        if (cached != null && cached.toolUseIds().equals(ids)) {
            return cached;
        }
        return null;
    }

    private void recordTurn(List<ToolExecutionRequest> toolCalls, List<SavedTurnBlock> orderedBlocks) {
        if (toolCalls == null || toolCalls.isEmpty() || orderedBlocks == null || orderedBlocks.isEmpty()) return;
        Set<String> ids = extractToolIds(toolCalls);
        if (ids.isEmpty() || ids.size() != toolCalls.size()) return;
        TURN_CACHE.put(cacheKey(ids), new SavedAssistantTurn(Set.copyOf(ids), List.copyOf(orderedBlocks)));
    }

    private static final class BlockState {
        enum Kind { TEXT, THINKING, REDACTED_THINKING, TOOL_USE, OTHER }
        final Kind kind;
        final String id;
        final String name;
        final StringBuilder buffer = new StringBuilder();
        final StringBuilder signature = new StringBuilder();
        String redactedData;
        String initialInputJson;
        boolean stopped;
        boolean sawInputJsonDelta;
        boolean hasExplicitEmptyInput;

        BlockState(Kind kind, String id, String name) {
            this.kind = kind;
            this.id = id;
            this.name = name;
        }
    }

    private final class ResponseSession {
        private final StreamingResponseHandler<AiMessage> handler;
        private final ReasoningStreamingHandler reasoningHandler;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicBoolean settled = new AtomicBoolean(false);

        private final StringBuilder textBuffer = new StringBuilder();
        private final TreeMap<Long, BlockState> blocks = new TreeMap<>();
        private String stopReason;
        private boolean sawMessageStop;
        private int inputTokens;
        private int outputTokens;
        private int cacheReadTokens;
        private int cacheWriteTokens;
        private boolean hasUsage;

        ResponseSession(StreamingResponseHandler<AiMessage> handler) {
            this.handler = handler;
            this.reasoningHandler = handler instanceof ReasoningStreamingHandler rh ? rh : null;
        }

        void markCancelled() {
            cancelled.set(true);
        }

        boolean consume(BufferedSource source) throws IOException {
            StringBuilder data = new StringBuilder();
            String currentEvent = null;
            String line;
            while ((line = source.readUtf8Line()) != null) {
                if (settled.get() || cancelled.get()) return false;
                if (line.isEmpty()) {
                    if (data.length() > 0) {
                        boolean done = dispatch(currentEvent, data.toString());
                        data.setLength(0);
                        currentEvent = null;
                        if (done) return !settled.get();
                    }
                    continue;
                }
                if (line.charAt(0) == ':') {
                    if (reasoningHandler != null) reasoningHandler.onKeepAlive();
                    continue;
                }
                if (line.startsWith("event:")) {
                    currentEvent = line.substring(6).trim();
                } else if (line.startsWith("data:")) {
                    if (data.length() > 0) data.append('\n');
                    int start = (line.length() > 5 && line.charAt(5) == ' ') ? 6 : 5;
                    data.append(line.substring(start));
                }
            }
            // Per SSE framing rules, an un-delimited trailing buffer at EOF is not a completed event;
            // missing message_stop lets finish() preserve streamed text as LENGTH or report empty response.
            return !settled.get();
        }

        private boolean dispatch(String eventHeader, String payload) {
            if (reasoningHandler != null) {
                reasoningHandler.onKeepAlive();
            }
            if (payload == null || payload.isBlank()) return false;
            JsonNode root;
            try {
                root = JSON.readTree(payload);
            } catch (IOException e) {
                // Corrupted JSON in a delimited SSE event: abort this turn immediately as unreachable;
                // never execute tools and never mislabel stream corruption as max-output LENGTH.
                fail(new OwnAiException(OwnAiProvider.CLAUDE, OwnAiException.Reason.UNREACHABLE));
                return true;
            }
            if (root == null || !root.isObject()) {
                fail(new OwnAiException(OwnAiProvider.CLAUDE, OwnAiException.Reason.UNREACHABLE));
                return true;
            }

            String type = root.path("type").asText(eventHeader == null ? "" : eventHeader);
            switch (type) {
                case "ping" -> {
                    // Already invoked onKeepAlive() above
                }
                case "error" -> {
                    fail(OwnAiException.fromStreamErrorPayload(OwnAiProvider.CLAUDE, payload));
                    return true;
                }
                case "message_start" -> {
                    JsonNode usageNode = root.path("message").path("usage");
                    if (usageNode.isObject()) {
                        inputTokens = Math.max(0, usageNode.path("input_tokens").asInt(0));
                        outputTokens = Math.max(0, usageNode.path("output_tokens").asInt(0));
                        cacheReadTokens = Math.max(0, usageNode.path("cache_read_input_tokens").asInt(0));
                        cacheWriteTokens = Math.max(0, usageNode.path("cache_creation_input_tokens").asInt(0));
                        hasUsage = true;
                    }
                }
                case "content_block_start" -> {
                    long idx = root.path("index").asLong(blocks.size());
                    JsonNode cb = root.path("content_block");
                    String blockType = cb.path("type").asText("");
                    switch (blockType) {
                        case "text" -> {
                            BlockState bs = new BlockState(BlockState.Kind.TEXT, null, null);
                            String initial = cb.path("text").asText("");
                            if (!initial.isEmpty()) {
                                bs.buffer.append(initial);
                                textBuffer.append(initial);
                                handler.onNext(initial);
                            }
                            blocks.put(idx, bs);
                        }
                        case "thinking" -> {
                            BlockState bs = new BlockState(BlockState.Kind.THINKING, null, null);
                            String initial = cb.path("thinking").asText("");
                            if (!initial.isEmpty()) {
                                bs.buffer.append(initial);
                                if (reasoningHandler != null) reasoningHandler.onReasoning(initial);
                            }
                            String sig = cb.path("signature").asText("");
                            if (!sig.isEmpty()) bs.signature.append(sig);
                            blocks.put(idx, bs);
                        }
                        case "redacted_thinking" -> {
                            BlockState bs = new BlockState(BlockState.Kind.REDACTED_THINKING, null, null);
                            if (cb.hasNonNull("data")) {
                                bs.redactedData = cb.get("data").asText();
                            }
                            blocks.put(idx, bs);
                        }
                        case "tool_use" -> {
                            String id = cb.path("id").asText("");
                            String name = cb.path("name").asText("");
                            BlockState bs = new BlockState(BlockState.Kind.TOOL_USE, id, name);
                            JsonNode initialInput = cb.get("input");
                            if (initialInput != null && initialInput.isObject()) {
                                if (initialInput.size() > 0) {
                                    try {
                                        bs.initialInputJson = JSON.writeValueAsString(initialInput);
                                    } catch (IOException ignored) {
                                        // Will rely on input_json_delta
                                    }
                                } else {
                                    bs.hasExplicitEmptyInput = true;
                                }
                            }
                            blocks.put(idx, bs);
                        }
                        default -> blocks.put(idx, new BlockState(BlockState.Kind.OTHER, null, null));
                    }
                }
                case "content_block_delta" -> {
                    long idx = root.path("index").asLong(-1L);
                    BlockState bs = blocks.get(idx);
                    JsonNode delta = root.path("delta");
                    String deltaType = delta.path("type").asText("");
                    switch (deltaType) {
                        case "text_delta" -> {
                            String text = delta.path("text").asText("");
                            if (!text.isEmpty()) {
                                if (bs != null) bs.buffer.append(text);
                                textBuffer.append(text);
                                handler.onNext(text);
                            }
                        }
                        case "thinking_delta" -> {
                            String thinking = delta.path("thinking").asText("");
                            if (!thinking.isEmpty()) {
                                if (bs != null) bs.buffer.append(thinking);
                                if (reasoningHandler != null) reasoningHandler.onReasoning(thinking);
                            }
                        }
                        case "signature_delta" -> {
                            String sig = delta.path("signature").asText("");
                            if (bs != null && !sig.isEmpty()) bs.signature.append(sig);
                        }
                        case "input_json_delta" -> {
                            if (bs != null) {
                                bs.sawInputJsonDelta = true;
                                JsonNode partialNode = delta.get("partial_json");
                                if (partialNode != null && partialNode.isTextual()) {
                                    String partial = partialNode.asText();
                                    if (!partial.isEmpty()) bs.buffer.append(partial);
                                }
                            }
                            if (reasoningHandler != null) reasoningHandler.onToolCallDelta();
                        }
                        default -> {
                            // Ignore unknown future delta types cleanly
                        }
                    }
                }
                case "content_block_stop" -> {
                    long idx = root.path("index").asLong(-1L);
                    BlockState bs = blocks.get(idx);
                    if (bs != null) bs.stopped = true;
                }
                case "message_delta" -> {
                    JsonNode sr = root.path("delta").get("stop_reason");
                    if (sr != null && sr.isTextual() && !sr.asText().isBlank()) {
                        stopReason = sr.asText();
                    }
                    JsonNode du = root.get("usage");
                    if (du != null && du.isObject()) {
                        if (du.hasNonNull("output_tokens")) {
                            outputTokens = Math.max(outputTokens, du.path("output_tokens").asInt(0));
                        }
                        if (du.hasNonNull("input_tokens")) {
                            inputTokens = Math.max(inputTokens, du.path("input_tokens").asInt(0));
                        }
                        if (du.hasNonNull("cache_read_input_tokens")) {
                            cacheReadTokens = Math.max(cacheReadTokens, du.path("cache_read_input_tokens").asInt(0));
                        }
                        if (du.hasNonNull("cache_creation_input_tokens")) {
                            cacheWriteTokens = Math.max(cacheWriteTokens, du.path("cache_creation_input_tokens").asInt(0));
                        }
                        hasUsage = true;
                    }
                }
                case "message_stop" -> {
                    sawMessageStop = true;
                    return true;
                }
                default -> {
                    // Ignore unknown future event types cleanly
                }
            }
            return false;
        }

        void finish() {
            if (cancelled.get()) {
                fail(new IOException("Canceled"));
                return;
            }
            if (!settled.compareAndSet(false, true)) return;

            int totalInput = inputTokens + cacheReadTokens + cacheWriteTokens;
            TokenUsage tokenUsage = hasUsage ? new TokenUsage(totalInput, outputTokens) : null;
            if (reasoningHandler != null && (cacheReadTokens > 0 || cacheWriteTokens > 0)) {
                reasoningHandler.onCacheUsage(totalInput, cacheReadTokens, cacheWriteTokens);
            }

            if ("refusal".equals(stopReason)) {
                handler.onError(new OwnAiException(OwnAiProvider.CLAUDE, OwnAiException.Reason.REFUSED));
                return;
            }
            if ("model_context_window_exceeded".equals(stopReason)) {
                handler.onError(new OwnAiException(OwnAiProvider.CLAUDE, OwnAiException.Reason.CONTEXT));
                return;
            }

            String text = textBuffer.toString();

            // Tools are ONLY executed when stop_reason == tool_use AND message_stop was received
            // AND every tool_use block closed with complete, valid JSON object arguments.
            if (sawMessageStop && "tool_use".equals(stopReason)) {
                List<ToolExecutionRequest> requests = new ArrayList<>();
                List<SavedTurnBlock> orderedTurnBlocks = new ArrayList<>();
                boolean hasThinking = false;
                boolean allToolBlocksValid = true;
                for (BlockState bs : blocks.values()) {
                    if (bs.kind == BlockState.Kind.THINKING && bs.signature.length() > 0) {
                        orderedTurnBlocks.add(new SavedThinking(bs.buffer.toString(), bs.signature.toString()));
                        hasThinking = true;
                    } else if (bs.kind == BlockState.Kind.REDACTED_THINKING && bs.redactedData != null) {
                        orderedTurnBlocks.add(new SavedRedactedThinking(bs.redactedData));
                        hasThinking = true;
                    } else if (bs.kind == BlockState.Kind.TEXT) {
                        String blockText = bs.buffer.toString();
                        if (!blockText.isBlank()) {
                            orderedTurnBlocks.add(new SavedText(blockText));
                        }
                    } else if (bs.kind == BlockState.Kind.TOOL_USE) {
                        if (!bs.stopped || bs.name == null || bs.name.isBlank()) {
                            allToolBlocksValid = false;
                            break;
                        }
                        String rawArgs;
                        if (bs.sawInputJsonDelta) {
                            rawArgs = bs.buffer.toString();
                        } else if (bs.initialInputJson != null) {
                            rawArgs = bs.initialInputJson;
                        } else if (bs.hasExplicitEmptyInput || bs.stopped) {
                            rawArgs = "{}";
                        } else {
                            allToolBlocksValid = false;
                            break;
                        }
                        if (!OwnAiToolArgs.isValidJsonObject(rawArgs)) {
                            allToolBlocksValid = false;
                            break;
                        }
                        String id = bs.id == null ? "" : bs.id;
                        requests.add(ToolExecutionRequest.builder()
                                .id(id)
                                .name(bs.name)
                                .arguments(rawArgs)
                                .build());
                        orderedTurnBlocks.add(new SavedToolUse(id, bs.name, rawArgs));
                    }
                }
                if (allToolBlocksValid && !requests.isEmpty()) {
                    if (hasThinking) {
                        recordTurn(requests, orderedTurnBlocks);
                    }
                    AiMessage msg = text.isBlank() ? AiMessage.from(requests) : AiMessage.from(text, requests);
                    handler.onComplete(Response.from(msg, tokenUsage, FinishReason.TOOL_EXECUTION));
                    return;
                }
                if (!text.isBlank()) {
                    handler.onComplete(Response.from(AiMessage.from(text), tokenUsage, FinishReason.LENGTH));
                } else {
                    handler.onError(new OpenRouterStreamingChatModel.EmptyResponseException(tokenUsage));
                }
                return;
            }

            boolean truncated = !sawMessageStop || "max_tokens".equals(stopReason);
            if (!text.isBlank()) {
                handler.onComplete(Response.from(AiMessage.from(text), tokenUsage,
                        truncated ? FinishReason.LENGTH : FinishReason.STOP));
            } else {
                handler.onError(new OpenRouterStreamingChatModel.EmptyResponseException(tokenUsage));
            }
        }

        void fail(Throwable error) {
            if (!settled.compareAndSet(false, true)) return;
            if (cancelled.get()) {
                handler.onError(new IOException("Canceled"));
                return;
            }
            handler.onError(OwnAiException.translate(OwnAiProvider.CLAUDE, error));
        }
    }
}
