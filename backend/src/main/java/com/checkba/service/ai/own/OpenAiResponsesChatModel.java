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
 * OpenAI Responses API ({@code POST /v1/responses}) streaming model for the user's own OpenAI account.
 *
 * <p>Follows the Responses API contract:
 * <ul>
 *   <li>Flat tool definitions with {@code strict: false}; never sends {@code temperature}.</li>
 *   <li>Stateless ({@code store: false}) with {@code include: ["reasoning.encrypted_content"]};
 *       replays completed reasoning items (with {@code encrypted_content}) and function calls in
 *       their original output order on subsequent turns.</li>
 *   <li>Never executes tools when the response is {@code incomplete}, EOF-truncated, or contains
 *       malformed tool arguments.</li>
 *   <li>Retries once without {@code reasoning.summary} if the account/org rejects summary output.</li>
 * </ul>
 */
public final class OpenAiResponsesChatModel implements CancellableStreamingChatModel {

    private static final MediaType JSON_MEDIA = MediaType.get("application/json; charset=utf-8");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_CACHED_TURNS = 1024;
    private static final int SMALL_REASONING_HEADROOM = 25_000;

    private static final OkHttpClient SHARED_CLIENT = createSharedClient();

    /** Ordered sanitized output items from previous completed turns, keyed by (endpoint, model, callId). */
    private static final Map<String, List<ObjectNode>> OUTPUT_ITEMS_CACHE = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, List<ObjectNode>> eldest) {
                    return size() > MAX_CACHED_TURNS;
                }
            });

    private static OkHttpClient createSharedClient() {
        AtomicInteger n = new AtomicInteger();
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                0, Integer.MAX_VALUE, 60, TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                r -> {
                    Thread t = new Thread(r, "OkHttp Dispatcher (openai-responses) " + n.incrementAndGet());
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

    private final OkHttpClient client;
    private final String endpoint;
    private final String apiKey;
    private final String modelName;
    private volatile boolean oneShot;
    private volatile String effort;
    private volatile boolean summaryRejected;

    public OpenAiResponsesChatModel(String apiKey, String baseUrl, String modelName, Duration timeout) {
        String resolvedBase = (baseUrl == null || baseUrl.isBlank())
                ? OwnAiProvider.OPENAI.defaultBaseUrl() : baseUrl.trim();
        String trimmed = resolvedBase.endsWith("/") ? resolvedBase.substring(0, resolvedBase.length() - 1) : resolvedBase;
        this.endpoint = trimmed + "/responses";
        this.apiKey = apiKey == null ? "" : apiKey;
        this.modelName = Objects.requireNonNull(modelName, "modelName");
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
    OpenAiResponsesChatModel effort(String level) {
        this.effort = level;
        return this;
    }

    @Override
    public OpenAiResponsesChatModel oneShot() {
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
        boolean requestSummary = !oneShot && maxOutputTokens == null && !summaryRejected;
        ObjectNode payload = buildRequestPayload(messages, toolSpecifications, maxOutputTokens, consultToolChoice, requestSummary);
        String body;
        try {
            body = JSON.writeValueAsString(payload);
        } catch (IOException e) {
            handler.onError(new OwnAiException(OwnAiProvider.OPENAI, OwnAiException.Reason.OTHER));
            return () -> {};
        }

        ResponseSession session = new ResponseSession(handler);
        AtomicReference<Call> activeCall = new AtomicReference<>();
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicBoolean retriedWithoutSummary = new AtomicBoolean(false);

        enqueue(body, requestSummary, payload, session, activeCall, cancelled, retriedWithoutSummary);
        return () -> {
            cancelled.set(true);
            session.markCancelled();
            Call c = activeCall.get();
            if (c != null) c.cancel();
            session.fail(new IOException("Canceled"));
        };
    }

    private void enqueue(String body, boolean sentSummary, ObjectNode payload, ResponseSession session,
                         AtomicReference<Call> activeCall, AtomicBoolean cancelled,
                         AtomicBoolean retriedWithoutSummary) {
        Call call;
        try {
            Request.Builder rb = new Request.Builder()
                    .url(endpoint)
                    .header("Accept", "text/event-stream")
                    .header("User-Agent", ProductIdentity.userAgent("ai-gateway"))
                    .post(RequestBody.create(body, JSON_MEDIA));
            if (!apiKey.isBlank()) {
                rb.header("Authorization", "Bearer " + apiKey);
            }
            call = client.newCall(rb.build());
        } catch (Throwable t) {
            session.fail(OwnAiException.translate(OwnAiProvider.OPENAI, t));
            return;
        }
        activeCall.set(call);
        if (cancelled.get()) {
            call.cancel();
            session.fail(new IOException("Canceled"));
            return;
        }
        call.enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                if (cancelled.get()) {
                    session.fail(new IOException("Canceled"));
                } else {
                    session.fail(OwnAiException.translate(OwnAiProvider.OPENAI, e));
                }
            }

            @Override
            public void onResponse(Call call, okhttp3.Response response) {
                boolean completed = false;
                try (okhttp3.Response r = response) {
                    ResponseBody rb0 = r.body();
                    if (!r.isSuccessful()) {
                        String errBody = rb0 == null ? "" : rb0.string();
                        if (sentSummary && !cancelled.get()
                                && isSummaryRejection(r.code(), errBody)
                                && retriedWithoutSummary.compareAndSet(false, true)) {
                            summaryRejected = true;
                            ObjectNode retryPayload = payload.deepCopy();
                            stripSummary(retryPayload);
                            String retryBody = JSON.writeValueAsString(retryPayload);
                            enqueue(retryBody, false, retryPayload, session, activeCall, cancelled, retriedWithoutSummary);
                            return;
                        }
                        session.fail(OwnAiException.fromHttp(OwnAiProvider.OPENAI, r.code(), errBody));
                        return;
                    }
                    if (rb0 == null) {
                        session.fail(new OwnAiException(OwnAiProvider.OPENAI, OwnAiException.Reason.OTHER));
                        return;
                    }
                    String ct = r.header("Content-Type", "");
                    if (isJsonContentType(ct)) {
                        String jsonBody = rb0.string();
                        session.fail(OwnAiException.fromStreamErrorPayload(OwnAiProvider.OPENAI, jsonBody));
                        return;
                    }
                    completed = session.consume(rb0.source());
                } catch (Throwable t) {
                    if (cancelled.get()) {
                        session.fail(new IOException("Canceled"));
                    } else {
                        session.fail(OwnAiException.translate(OwnAiProvider.OPENAI, t));
                    }
                    return;
                }
                if (completed) {
                    session.finish();
                }
            }
        });
    }

    private static boolean isJsonContentType(String contentType) {
        if (contentType == null) return false;
        String lower = contentType.toLowerCase(Locale.ROOT);
        return lower.contains("application/json") && !lower.contains("text/event-stream");
    }

    static boolean isSummaryRejection(int statusCode, String errBody) {
        if (statusCode != 400 && statusCode != 403) return false;
        if (errBody == null || errBody.isBlank()) return false;
        String lower = errBody.toLowerCase(Locale.ROOT);
        if (lower.contains("reasoning.summary")) return true;
        return lower.contains("summary") && (lower.contains("verified")
                || lower.contains("unsupported")
                || lower.contains("invalid")
                || lower.contains("not supported")
                || lower.contains("not allowed")
                || lower.contains("reasoning")
                || lower.contains("organization"));
    }

    private static void stripSummary(ObjectNode payload) {
        JsonNode reasoning = payload.get("reasoning");
        if (reasoning instanceof ObjectNode obj) {
            obj.remove("summary");
            if (obj.isEmpty()) {
                payload.remove("reasoning");
            }
        }
    }

    private ObjectNode buildRequestPayload(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                                           Integer maxOutputTokens, String consultToolChoice, boolean requestSummary) {
        ObjectNode root = JSON.createObjectNode();
        root.put("model", modelName);
        root.put("stream", true);
        root.put("store", false);

        ArrayNode include = root.putArray("include");
        include.add("reasoning.encrypted_content");

        boolean smallRequest = oneShot || maxOutputTokens != null;
        String level = smallRequest ? "low" : effort;
        if (level != null) {
            root.putObject("reasoning").put("effort", level);
        }
        if (!smallRequest && requestSummary) {
            root.withObject("/reasoning").put("summary", "auto");
        }
        if (maxOutputTokens != null) {
            int effectiveMax = Math.max(1, maxOutputTokens) + SMALL_REASONING_HEADROOM;
            root.put("max_output_tokens", effectiveMax);
        }

        ArrayNode input = root.putArray("input");
        if (messages != null) {
            for (ChatMessage msg : messages) {
                appendMessageItems(input, msg);
            }
        }

        if (toolSpecifications != null && !toolSpecifications.isEmpty()) {
            ArrayNode tools = root.putArray("tools");
            for (ToolSpecification spec : toolSpecifications) {
                tools.add(encodeTool(spec));
            }
            if (consultToolChoice != null) {
                root.put("parallel_tool_calls", true);
                if ("none".equals(consultToolChoice)) {
                    root.put("tool_choice", "none");
                } else if (!"auto".equals(consultToolChoice)
                        && toolSpecifications.stream().anyMatch(t -> consultToolChoice.equals(t.name()))) {
                    ObjectNode tc = root.putObject("tool_choice");
                    tc.put("type", "function");
                    tc.put("name", consultToolChoice);
                }
            }
        }
        return root;
    }

    private ObjectNode encodeTool(ToolSpecification spec) {
        ObjectNode tool = JSON.createObjectNode();
        tool.put("type", "function");
        tool.put("name", spec.name());
        if (spec.description() != null && !spec.description().isBlank()) {
            tool.put("description", spec.description());
        }
        Map<String, Object> schema = OwnAiToolArgs.toSchemaMap(spec.parameters());
        schema.putIfAbsent("type", "object");
        schema.putIfAbsent("properties", Map.of());
        tool.set("parameters", JSON.valueToTree(schema));
        tool.put("strict", false);
        return tool;
    }

    private void appendMessageItems(ArrayNode input, ChatMessage msg) {
        if (msg instanceof SystemMessage sm) {
            String text = sm.text();
            if (text != null) {
                text = text.replace(ContextAssemblerService.SYSTEM_VOLATILE_SEPARATOR, "");
            }
            ObjectNode item = JSON.createObjectNode();
            item.put("type", "message");
            item.put("role", "developer");
            ArrayNode content = item.putArray("content");
            content.addObject().put("type", "input_text").put("text", text == null ? "" : text);
            input.add(item);
            return;
        }
        if (msg instanceof UserMessage um) {
            ObjectNode item = JSON.createObjectNode();
            item.put("type", "message");
            item.put("role", "user");
            ArrayNode content = item.putArray("content");
            if (um.contents() != null && !um.contents().isEmpty()) {
                for (Content c : um.contents()) {
                    if (c instanceof TextContent tc) {
                        content.addObject().put("type", "input_text").put("text", tc.text() == null ? "" : tc.text());
                    } else if (c instanceof ImageContent ic) {
                        String url = imageUrlOf(ic.image());
                        if (url != null) {
                            content.addObject()
                                    .put("type", "input_image")
                                    .put("image_url", url)
                                    .put("detail", "auto");
                        }
                    }
                }
            }
            if (content.isEmpty()) {
                content.addObject().put("type", "input_text").put("text", "");
            }
            input.add(item);
            return;
        }
        if (msg instanceof AiMessage ai) {
            List<ObjectNode> cached = lookupCachedOutputItems(ai);
            if (cached != null && !cached.isEmpty()) {
                for (ObjectNode item : cached) {
                    input.add(item.deepCopy());
                }
                return;
            }
            if (ai.text() != null && !ai.text().isEmpty()) {
                ObjectNode m = JSON.createObjectNode();
                m.put("type", "message");
                m.put("role", "assistant");
                m.putArray("content").addObject()
                        .put("type", "output_text")
                        .put("text", ai.text());
                input.add(m);
            }
            if (ai.hasToolExecutionRequests()) {
                for (ToolExecutionRequest req : ai.toolExecutionRequests()) {
                    ObjectNode fc = JSON.createObjectNode();
                    fc.put("type", "function_call");
                    fc.put("call_id", req.id() == null ? "" : req.id());
                    fc.put("name", req.name() == null ? "" : req.name());
                    fc.put("arguments", req.arguments() == null ? "{}" : req.arguments());
                    input.add(fc);
                }
            }
            return;
        }
        if (msg instanceof ToolExecutionResultMessage tr) {
            ObjectNode out = JSON.createObjectNode();
            out.put("type", "function_call_output");
            out.put("call_id", tr.id() == null ? "" : tr.id());
            out.put("output", tr.text() == null ? "" : tr.text());
            input.add(out);
        }
    }

    private static String imageUrlOf(Image image) {
        if (image == null) return null;
        if (image.url() != null) return image.url().toString();
        if (image.base64Data() != null && !image.base64Data().isBlank()) {
            String mime = image.mimeType() == null || image.mimeType().isBlank() ? "image/png" : image.mimeType();
            return "data:" + mime + ";base64," + image.base64Data();
        }
        return null;
    }

    private static Set<String> extractCallIds(List<ToolExecutionRequest> requests) {
        Set<String> ids = new TreeSet<>();
        if (requests == null) return ids;
        for (ToolExecutionRequest req : requests) {
            if (req != null && req.id() != null && !req.id().isBlank()) {
                ids.add(req.id());
            }
        }
        return ids;
    }

    private String cacheKey(Set<String> sortedCallIds) {
        return endpoint + "\0" + modelName + "\0" + String.join("\u001f", sortedCallIds);
    }

    private List<ObjectNode> lookupCachedOutputItems(AiMessage ai) {
        if (!ai.hasToolExecutionRequests()) return null;
        Set<String> ids = extractCallIds(ai.toolExecutionRequests());
        if (ids.isEmpty() || ids.size() != ai.toolExecutionRequests().size()) return null;
        return OUTPUT_ITEMS_CACHE.get(cacheKey(ids));
    }

    private void recordOutputItems(List<ToolExecutionRequest> toolCalls, List<ObjectNode> orderedItems) {
        if (toolCalls == null || toolCalls.isEmpty() || orderedItems == null || orderedItems.isEmpty()) return;
        Set<String> ids = extractCallIds(toolCalls);
        if (ids.isEmpty() || ids.size() != toolCalls.size()) return;
        List<ObjectNode> copies = orderedItems.stream().map(ObjectNode::deepCopy).toList();
        OUTPUT_ITEMS_CACHE.put(cacheKey(ids), copies);
    }

    private static ObjectNode sanitizeOutputItemForReplay(JsonNode item) {
        if (item == null || !item.isObject()) return null;
        String type = item.path("type").asText("");
        if ("reasoning".equals(type)) {
            ObjectNode out = JSON.createObjectNode();
            out.put("type", "reasoning");
            if (item.hasNonNull("id")) out.put("id", item.get("id").asText());
            JsonNode summary = item.get("summary");
            out.set("summary", summary != null && summary.isArray() ? summary.deepCopy() : JSON.createArrayNode());
            if (item.hasNonNull("encrypted_content")) {
                out.put("encrypted_content", item.get("encrypted_content").asText());
            }
            if (item.hasNonNull("content") && item.get("content").isArray()) {
                out.set("content", item.get("content").deepCopy());
            }
            return out;
        }
        if ("function_call".equals(type)) {
            ObjectNode out = JSON.createObjectNode();
            out.put("type", "function_call");
            if (item.hasNonNull("id")) out.put("id", item.get("id").asText());
            out.put("call_id", item.path("call_id").asText(""));
            out.put("name", item.path("name").asText(""));
            out.put("arguments", item.path("arguments").asText(""));
            return out;
        }
        if ("message".equals(type)) {
            ObjectNode out = JSON.createObjectNode();
            out.put("type", "message");
            out.put("role", "assistant");
            if (item.hasNonNull("id")) out.put("id", item.get("id").asText());
            if (item.hasNonNull("phase")) out.put("phase", item.get("phase").asText());
            JsonNode content = item.get("content");
            out.set("content", content != null && content.isArray() ? content.deepCopy() : JSON.createArrayNode());
            return out;
        }
        return null;
    }

    private final class ResponseSession {
        private final StreamingResponseHandler<AiMessage> handler;
        private final ReasoningStreamingHandler reasoningHandler;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicBoolean settled = new AtomicBoolean(false);

        private final StringBuilder textBuffer = new StringBuilder();
        private final TreeMap<Integer, ObjectNode> doneItems = new TreeMap<>();
        private boolean sawCompleted;
        private boolean sawIncomplete;
        private String incompleteReason;
        private boolean sawRefusal;
        private TokenUsage usage;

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
                    data.append(line.substring(5).trim());
                }
            }
            if (data.length() > 0) {
                dispatch(currentEvent, data.toString());
            }
            return !settled.get();
        }

        private boolean dispatch(String eventHeader, String payload) {
            if ("[DONE]".equals(payload)) return true;
            JsonNode root;
            try {
                root = JSON.readTree(payload);
            } catch (IOException e) {
                return false;
            }
            String type = root.path("type").asText(eventHeader == null ? "" : eventHeader);
            switch (type) {
                case "response.output_text.delta" -> {
                    String delta = root.path("delta").asText("");
                    if (!delta.isEmpty()) {
                        textBuffer.append(delta);
                        handler.onNext(delta);
                    }
                }
                case "response.reasoning_summary_text.delta", "response.reasoning_text.delta" -> {
                    String delta = root.path("delta").asText("");
                    if (!delta.isEmpty() && reasoningHandler != null) {
                        reasoningHandler.onReasoning(delta);
                    }
                }
                case "response.function_call_arguments.delta" -> {
                    if (reasoningHandler != null) reasoningHandler.onToolCallDelta();
                }
                case "response.refusal.delta", "response.refusal.done" -> sawRefusal = true;
                case "response.output_item.done" -> {
                    int idx = root.path("output_index").asInt(doneItems.size());
                    JsonNode item = root.get("item");
                    ObjectNode sanitized = sanitizeOutputItemForReplay(item);
                    if (sanitized != null) {
                        doneItems.put(idx, sanitized);
                    }
                    if (item != null && "message".equals(item.path("type").asText())) {
                        for (JsonNode part : item.path("content")) {
                            if ("refusal".equals(part.path("type").asText())) {
                                sawRefusal = true;
                            }
                        }
                    }
                }
                case "response.completed" -> {
                    sawCompleted = true;
                    JsonNode resp = root.path("response");
                    captureUsage(resp.get("usage"));
                    captureOutputFallback(resp.get("output"));
                    return true;
                }
                case "response.incomplete" -> {
                    sawIncomplete = true;
                    JsonNode resp = root.path("response");
                    captureUsage(resp.get("usage"));
                    incompleteReason = resp.path("incomplete_details").path("reason").asText("");
                    return true;
                }
                case "response.failed" -> {
                    JsonNode errNode = root.path("response").get("error");
                    fail(OwnAiException.fromStreamError(OwnAiProvider.OPENAI, errNode));
                    return true;
                }
                case "error" -> {
                    JsonNode errNode = root.has("error") && root.get("error").isObject() ? root.get("error") : root;
                    fail(OwnAiException.fromStreamError(OwnAiProvider.OPENAI, errNode));
                    return true;
                }
                default -> {
                    // Other lifecycle or future events (created, in_progress, content_part.added, etc.)
                    if (reasoningHandler != null) reasoningHandler.onKeepAlive();
                }
            }
            return false;
        }

        private void captureUsage(JsonNode usageNode) {
            if (usageNode == null || !usageNode.isObject()) return;
            if (usageNode.path("input_tokens").isIntegralNumber() && usageNode.path("output_tokens").isIntegralNumber()) {
                int in = usageNode.path("input_tokens").asInt();
                int out = usageNode.path("output_tokens").asInt();
                if (in >= 0 && out >= 0) {
                    usage = new TokenUsage(in, out);
                    JsonNode cached = usageNode.path("input_tokens_details").get("cached_tokens");
                    if (cached != null && cached.isIntegralNumber() && reasoningHandler != null) {
                        reasoningHandler.onCacheUsage(in, cached.asInt(), 0);
                    }
                }
            }
        }

        private void captureOutputFallback(JsonNode outputArray) {
            if (outputArray == null || !outputArray.isArray()) return;
            for (int i = 0; i < outputArray.size(); i++) {
                JsonNode item = outputArray.get(i);
                if (!doneItems.containsKey(i)) {
                    ObjectNode sanitized = sanitizeOutputItemForReplay(item);
                    if (sanitized != null) doneItems.put(i, sanitized);
                }
                if ("message".equals(item.path("type").asText())) {
                    for (JsonNode part : item.path("content")) {
                        if ("refusal".equals(part.path("type").asText())) sawRefusal = true;
                    }
                }
            }
        }

        void finish() {
            if (cancelled.get()) {
                fail(new IOException("Canceled"));
                return;
            }
            if (!settled.compareAndSet(false, true)) return;

            String text = textBuffer.toString();
            if (sawIncomplete) {
                if ("content_filter".equalsIgnoreCase(incompleteReason)) {
                    handler.onError(new OwnAiException(OwnAiProvider.OPENAI, OwnAiException.Reason.REFUSED));
                    return;
                }
                // Incomplete response: NEVER execute tool calls; empty incomplete fails explicitly
                // (never silently returns blank "" from StreamBackedChatModel).
                if (!text.isBlank()) {
                    handler.onComplete(Response.from(AiMessage.from(text), usage, FinishReason.LENGTH));
                } else {
                    handler.onError(new OwnAiException(OwnAiProvider.OPENAI, OwnAiException.Reason.OTHER));
                }
                return;
            }

            if (!sawCompleted) {
                // Stream ended before response.completed: treat as truncated, never execute tools.
                if (!text.isBlank()) {
                    handler.onComplete(Response.from(AiMessage.from(text), usage, FinishReason.LENGTH));
                } else {
                    handler.onError(new OpenRouterStreamingChatModel.EmptyResponseException(usage));
                }
                return;
            }

            List<ObjectNode> ordered = new ArrayList<>(doneItems.values());
            List<ToolExecutionRequest> toolCalls = new ArrayList<>();
            for (ObjectNode item : ordered) {
                if ("function_call".equals(item.path("type").asText())) {
                    toolCalls.add(ToolExecutionRequest.builder()
                            .id(item.path("call_id").asText(""))
                            .name(item.path("name").asText(""))
                            .arguments(item.path("arguments").asText(""))
                            .build());
                }
            }

            if (!toolCalls.isEmpty()) {
                if (!OwnAiToolArgs.areAllValid(toolCalls)) {
                    if (!text.isBlank()) {
                        handler.onComplete(Response.from(AiMessage.from(text), usage, FinishReason.LENGTH));
                    } else {
                        handler.onError(new OpenRouterStreamingChatModel.EmptyResponseException(usage));
                    }
                    return;
                }
                recordOutputItems(toolCalls, ordered);
                AiMessage msg = text.isBlank() ? AiMessage.from(toolCalls) : AiMessage.from(text, toolCalls);
                handler.onComplete(Response.from(msg, usage, FinishReason.TOOL_EXECUTION));
                return;
            }

            if (sawRefusal && text.isBlank()) {
                handler.onError(new OwnAiException(OwnAiProvider.OPENAI, OwnAiException.Reason.REFUSED));
                return;
            }

            if (text.isBlank()) {
                handler.onError(new OpenRouterStreamingChatModel.EmptyResponseException(usage));
                return;
            }

            handler.onComplete(Response.from(AiMessage.from(text), usage, FinishReason.STOP));
        }

        void fail(Throwable error) {
            if (!settled.compareAndSet(false, true)) return;
            if (cancelled.get()) {
                handler.onError(new IOException("Canceled"));
                return;
            }
            handler.onError(OwnAiException.translate(OwnAiProvider.OPENAI, error));
        }
    }
}
