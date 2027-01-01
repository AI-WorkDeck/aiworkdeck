// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import com.checkba.service.ai.CancellableStreamingChatModel;
import com.checkba.service.ai.OpenRouterStreamingChatModel;
import com.checkba.service.ai.ReasoningStreamingHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.ai4j.openai4j.OpenAiHttpException;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.Response;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * OpenAI Chat Completions transport for the user's own DeepSeek, OpenRouter, and custom
 * OpenAI-compatible accounts.
 *
 * <p>Delegates HTTP/SSE framing to {@link OpenRouterStreamingChatModel#withOwnAccount} and adds:
 * <ul>
 *   <li>DeepSeek multi-turn {@code reasoning_content} replay, automatically disabling thinking when
 *       any assistant tool-call turn after the last user message lacks cached reasoning, when an output
 *       cap is set, when a specific tool is forced, or on one-shot requests.</li>
 *   <li>Refusal to execute tools when the answer is truncated ({@link FinishReason#LENGTH}) or any
 *       tool argument is incomplete/invalid JSON.</li>
 *   <li>Translation of provider/transport failures into {@link OwnAiException} without leaking keys
 *       or upstream bodies, while preserving {@code IOException("Canceled")} and
 *       {@link OpenRouterStreamingChatModel.EmptyResponseException}.</li>
 * </ul>
 */
public final class OpenAiFormatChatModel implements CancellableStreamingChatModel {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_CACHED_REASONING = 2048;
    private static final Map<String, String> REASONING_CACHE = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                    return size() > MAX_CACHED_REASONING;
                }
            });

    private record CallOptions(Integer maxOutputTokens, boolean forcedToolChoice, boolean oneShot) {
    }

    private final ThreadLocal<CallOptions> currentCall = new ThreadLocal<>();
    private final OwnAiProvider provider;
    private final String normalizedBaseUrl;
    private final String modelName;
    private final OpenRouterStreamingChatModel delegate;
    private volatile boolean oneShot;
    private volatile boolean customRejectsStreamOptions;

    public OpenAiFormatChatModel(OwnAiProvider provider, String apiKey, String baseUrl,
                                 String modelName, Duration timeout) {
        this(provider, apiKey, baseUrl, modelName, timeout, 32);
    }

    public OpenAiFormatChatModel(OwnAiProvider provider, String apiKey, String baseUrl,
                                 String modelName, Duration timeout, int maxRequestsPerHost) {
        Objects.requireNonNull(provider, "provider");
        if (provider != OwnAiProvider.DEEPSEEK && provider != OwnAiProvider.OPENROUTER && provider != OwnAiProvider.CUSTOM) {
            throw new IllegalArgumentException("Unsupported provider for OpenAI format: " + provider);
        }
        String resolvedBase = (baseUrl == null || baseUrl.isBlank()) ? provider.defaultBaseUrl() : baseUrl.trim();
        if (resolvedBase == null || resolvedBase.isBlank()) {
            throw new IllegalArgumentException("Base URL is required for provider: " + provider.id());
        }
        this.provider = provider;
        this.normalizedBaseUrl = resolvedBase.endsWith("/") ? resolvedBase.substring(0, resolvedBase.length() - 1) : resolvedBase;
        this.modelName = Objects.requireNonNull(modelName, "modelName");
        this.delegate = new OpenRouterStreamingChatModel(apiKey, this.normalizedBaseUrl, this.modelName, timeout, maxRequestsPerHost)
                .withOwnAccount(this::rewriteRequestBody);
    }

    public OwnAiProvider provider() {
        return provider;
    }

    @Override
    public String modelName() {
        return modelName;
    }

    @Override
    public OpenAiFormatChatModel oneShot() {
        this.oneShot = true;
        this.delegate.oneShot();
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
        return runCall(new CallOptions(null, false, oneShot), handler,
                wrapped -> delegate.generateWithCanceller(messages, toolSpecifications, wrapped));
    }

    @Override
    public Runnable generateForBlocking(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                                        Integer maxOutputTokens, StreamingResponseHandler<AiMessage> handler) {
        return runCall(new CallOptions(maxOutputTokens, false, oneShot), handler,
                wrapped -> delegate.generateForBlocking(messages, toolSpecifications, maxOutputTokens, wrapped));
    }

    @Override
    public Runnable consultRound(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                                 String toolChoice, StreamingResponseHandler<AiMessage> handler) {
        boolean forced = toolChoice != null && !toolChoice.isBlank()
                && !"auto".equals(toolChoice) && !"none".equals(toolChoice)
                && toolSpecifications != null
                && toolSpecifications.stream().anyMatch(t -> toolChoice.equals(t.name()));
        return runCall(new CallOptions(null, forced, oneShot), handler,
                wrapped -> delegate.consultRound(messages, toolSpecifications, toolChoice, wrapped));
    }

    private Runnable runCall(CallOptions options, StreamingResponseHandler<AiMessage> handler,
                             java.util.function.Function<StreamingResponseHandler<AiMessage>, Runnable> starter) {
        AtomicReference<Runnable> activeCancel = new AtomicReference<>();
        AtomicBoolean retriedWithoutStreamOptions = new AtomicBoolean(false);
        OwnHandler wrapped = new OwnHandler(handler, retryError -> {
            if (provider != OwnAiProvider.CUSTOM) return false;
            if (!isStreamOptionsRejection(retryError)) return false;
            if (!retriedWithoutStreamOptions.compareAndSet(false, true)) return false;
            customRejectsStreamOptions = true;
            return true;
        }, self -> {
            currentCall.set(options);
            try {
                Runnable nextCancel = starter.apply(self);
                activeCancel.set(nextCancel);
                // A cancel that landed while the resend was starting only stopped the first request.
                if (nextCancel != null && self instanceof OwnHandler own && own.cancelled.get()) nextCancel.run();
            } finally {
                currentCall.remove();
            }
        });
        currentCall.set(options);
        try {
            // The resend may already have stored its own canceller: never overwrite it with the first one.
            activeCancel.compareAndSet(null, starter.apply(wrapped));
        } catch (Throwable t) {
            wrapped.deliverError(t);
            return () -> {};
        } finally {
            currentCall.remove();
        }
        return () -> {
            wrapped.markCancelled();
            Runnable inner = activeCancel.get();
            if (inner != null) inner.run();
            wrapped.deliverError(new IOException("Canceled"));
        };
    }

    static boolean isStreamOptionsRejection(Throwable error) {
        for (Throwable t = error; t != null; t = (t.getCause() == t ? null : t.getCause())) {
            if (t instanceof OpenAiHttpException http) {
                int code = http.code();
                if (code != 400 && code != 422) return false;
                String msg = http.getMessage();
                return msg != null && msg.toLowerCase(Locale.ROOT).contains("stream_options");
            }
        }
        return false;
    }

    private String rewriteRequestBody(String body) {
        CallOptions opts = currentCall.get();
        if (opts == null) opts = new CallOptions(null, false, oneShot);
        if (provider == OwnAiProvider.DEEPSEEK) {
            return rewriteDeepSeekBody(body, opts);
        }
        if (provider == OwnAiProvider.CUSTOM) {
            return rewriteCustomBody(body);
        }
        return body;
    }

    private String rewriteDeepSeekBody(String body, CallOptions opts) {
        try {
            JsonNode parsed = JSON.readTree(body);
            if (!(parsed instanceof ObjectNode root)) return body;
            JsonNode messagesNode = root.get("messages");
            boolean hasTools = root.has("tools") && root.get("tools").isArray() && !root.get("tools").isEmpty();
            int lastUserIdx = -1;
            if (messagesNode != null && messagesNode.isArray()) {
                for (int i = 0; i < messagesNode.size(); i++) {
                    if ("user".equals(messagesNode.get(i).path("role").asText())) {
                        lastUserIdx = i;
                    }
                }
            }
            int scanStart = hasTools ? 0 : (lastUserIdx + 1);
            boolean missingReasoning = false;
            Map<ObjectNode, String> toInject = new LinkedHashMap<>();
            if (messagesNode != null && messagesNode.isArray()) {
                for (int i = scanStart; i < messagesNode.size(); i++) {
                    JsonNode m = messagesNode.get(i);
                    if (!(m instanceof ObjectNode msg)) continue;
                    if (!"assistant".equals(msg.path("role").asText())) continue;
                    if (msg.hasNonNull("reasoning_content") && !msg.get("reasoning_content").asText().isEmpty()) {
                        continue;
                    }
                    JsonNode toolCalls = msg.get("tool_calls");
                    String cached;
                    if (toolCalls != null && toolCalls.isArray() && !toolCalls.isEmpty()) {
                        cached = lookupReasoningByToolCalls(toolCalls);
                    } else if (hasTools) {
                        String text = extractTextContent(msg.get("content"));
                        if (text == null || text.isEmpty()) continue;
                        cached = lookupReasoningByText(text);
                    } else {
                        continue;
                    }
                    if (cached != null) {
                        toInject.put(msg, cached);
                    } else {
                        missingReasoning = true;
                    }
                }
            }
            boolean disableThinking = missingReasoning
                    || opts.maxOutputTokens() != null
                    || opts.forcedToolChoice()
                    || opts.oneShot();
            if (disableThinking) {
                root.set("thinking", JSON.createObjectNode().put("type", "disabled"));
                if (messagesNode != null && messagesNode.isArray()) {
                    for (JsonNode m : messagesNode) {
                        if (m instanceof ObjectNode msg) msg.remove("reasoning_content");
                    }
                }
            } else {
                for (Map.Entry<ObjectNode, String> entry : toInject.entrySet()) {
                    entry.getKey().put("reasoning_content", entry.getValue());
                }
            }
            return JSON.writeValueAsString(root);
        } catch (IOException e) {
            return body;
        }
    }

    private static String extractTextContent(JsonNode contentNode) {
        if (contentNode == null || contentNode.isNull()) return null;
        if (contentNode.isTextual()) return contentNode.asText();
        if (contentNode.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode part : contentNode) {
                if ("text".equals(part.path("type").asText()) && part.path("text").isTextual()) {
                    sb.append(part.path("text").asText());
                }
            }
            return sb.toString();
        }
        return null;
    }

    /** Custom OpenAI-compatible servers: omit temperature, flatten system cache blocks, and drop stream_options if rejected. */
    private String rewriteCustomBody(String body) {
        try {
            JsonNode parsed = JSON.readTree(body);
            if (!(parsed instanceof ObjectNode root)) return body;
            boolean changed = false;
            if (root.remove("temperature") != null) {
                changed = true;
            }
            if (customRejectsStreamOptions && root.remove("stream_options") != null) {
                changed = true;
            }
            JsonNode messages = root.get("messages");
            if (messages != null && messages.isArray()) {
                for (JsonNode m : messages) {
                    if (!(m instanceof ObjectNode msg) || !"system".equals(msg.path("role").asText())) continue;
                    JsonNode content = msg.get("content");
                    if (content == null || !content.isArray()) continue;
                    StringBuilder flat = new StringBuilder();
                    boolean allText = true;
                    for (JsonNode part : content) {
                        if ("text".equals(part.path("type").asText()) && part.path("text").isTextual()) {
                            flat.append(part.path("text").asText());
                        } else {
                            allText = false;
                            break;
                        }
                    }
                    if (allText) {
                        msg.put("content", flat.toString());
                        changed = true;
                    }
                }
            }
            return changed ? JSON.writeValueAsString(root) : body;
        } catch (IOException e) {
            return body;
        }
    }

    private String toolCallCacheKey(Set<String> sortedIds) {
        return normalizedBaseUrl + "\0" + modelName + "\0tc\0" + String.join("\u001f", sortedIds);
    }

    private String textCacheKey(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            return normalizedBaseUrl + "\0" + modelName + "\0txt\0" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private String lookupReasoningByToolCalls(JsonNode toolCalls) {
        Set<String> ids = new TreeSet<>();
        int count = 0;
        for (JsonNode tc : toolCalls) {
            count++;
            String id = tc.path("id").asText(null);
            if (id != null && !id.isBlank()) {
                ids.add(id);
            }
        }
        if (ids.isEmpty() || ids.size() != count) return null;
        return REASONING_CACHE.get(toolCallCacheKey(ids));
    }

    private String lookupReasoningByText(String text) {
        if (text == null || text.isEmpty()) return null;
        return REASONING_CACHE.get(textCacheKey(text));
    }

    private void recordReasoningForTools(List<ToolExecutionRequest> requests, String reasoning) {
        if (requests == null || requests.isEmpty() || reasoning == null || reasoning.isEmpty()) return;
        Set<String> ids = new TreeSet<>();
        for (ToolExecutionRequest req : requests) {
            if (req != null && req.id() != null && !req.id().isBlank()) {
                ids.add(req.id());
            }
        }
        if (ids.isEmpty() || ids.size() != requests.size()) return;
        REASONING_CACHE.put(toolCallCacheKey(ids), reasoning);
    }

    private void recordReasoningForText(String text, String reasoning) {
        if (text == null || text.isEmpty() || reasoning == null || reasoning.isEmpty()) return;
        REASONING_CACHE.put(textCacheKey(text), reasoning);
    }

    private final class OwnHandler implements ReasoningStreamingHandler {
        private final StreamingResponseHandler<AiMessage> downstream;
        private final ReasoningStreamingHandler downstreamReasoning;
        private final java.util.function.Predicate<Throwable> shouldRetry;
        private final java.util.function.Consumer<StreamingResponseHandler<AiMessage>> retryStarter;
        private final StringBuilder reasoningBuffer = new StringBuilder();
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicBoolean settled = new AtomicBoolean(false);

        OwnHandler(StreamingResponseHandler<AiMessage> downstream,
                   java.util.function.Predicate<Throwable> shouldRetry,
                   java.util.function.Consumer<StreamingResponseHandler<AiMessage>> retryStarter) {
            this.downstream = downstream;
            this.downstreamReasoning = downstream instanceof ReasoningStreamingHandler rh ? rh : null;
            this.shouldRetry = shouldRetry;
            this.retryStarter = retryStarter;
        }

        void markCancelled() {
            cancelled.set(true);
        }

        @Override
        public void onNext(String token) {
            if (!settled.get() && !cancelled.get()) {
                downstream.onNext(token);
            }
        }

        @Override
        public void onReasoning(String reasoningDelta) {
            if (settled.get() || cancelled.get()) return;
            if (reasoningDelta != null && !reasoningDelta.isEmpty()) {
                if (provider == OwnAiProvider.DEEPSEEK) {
                    reasoningBuffer.append(reasoningDelta);
                }
                if (downstreamReasoning != null) {
                    downstreamReasoning.onReasoning(reasoningDelta);
                }
            }
        }

        @Override
        public void onKeepAlive() {
            if (!settled.get() && !cancelled.get() && downstreamReasoning != null) {
                downstreamReasoning.onKeepAlive();
            }
        }

        @Override
        public void onToolCallDelta() {
            if (!settled.get() && !cancelled.get() && downstreamReasoning != null) {
                downstreamReasoning.onToolCallDelta();
            }
        }

        @Override
        public void onCacheUsage(int promptTokens, int cachedTokens, int cacheWriteTokens) {
            if (!settled.get() && !cancelled.get() && downstreamReasoning != null) {
                downstreamReasoning.onCacheUsage(promptTokens, cachedTokens, cacheWriteTokens);
            }
        }

        @Override
        public void onProviderCost(BigDecimal costUsd) {
            // Own accounts never report official platform cost.
        }

        @Override
        public void onProvider(String p) {
            if (!settled.get() && !cancelled.get() && downstreamReasoning != null) {
                downstreamReasoning.onProvider(p);
            }
        }

        @Override
        public boolean mayResend() {
            return false;
        }

        @Override
        public void bindProviderRequeue(int afterSeconds, BooleanSupplier requeue) {
            // Own accounts do not use OpenRouter platform requeue.
        }

        @Override
        public void bindStallRequeue(BooleanSupplier requeue) {
            // Own accounts do not use OpenRouter platform stall requeue.
        }

        @Override
        public void onComplete(Response<AiMessage> response) {
            if (cancelled.get()) {
                deliverError(new IOException("Canceled"));
                return;
            }
            if (!settled.compareAndSet(false, true)) return;
            if (response != null && response.finishReason() == FinishReason.CONTENT_FILTER) {
                downstream.onError(new OwnAiException(provider, OwnAiException.Reason.REFUSED));
                return;
            }
            AiMessage msg = response == null ? null : response.content();
            if (msg != null && msg.hasToolExecutionRequests()) {
                boolean truncated = response.finishReason() == FinishReason.LENGTH;
                boolean validArgs = OwnAiToolArgs.areAllValid(msg.toolExecutionRequests());
                if (truncated || !validArgs) {
                    if (msg.text() != null && !msg.text().isBlank()) {
                        FinishReason reason = truncated ? FinishReason.LENGTH : response.finishReason();
                        downstream.onComplete(Response.from(AiMessage.from(msg.text()), response.tokenUsage(), reason));
                    } else {
                        downstream.onError(new OpenRouterStreamingChatModel.EmptyResponseException(response.tokenUsage()));
                    }
                    return;
                }
                if (provider == OwnAiProvider.DEEPSEEK && reasoningBuffer.length() > 0) {
                    recordReasoningForTools(msg.toolExecutionRequests(), reasoningBuffer.toString());
                }
            } else if (msg != null && provider == OwnAiProvider.DEEPSEEK && reasoningBuffer.length() > 0
                    && msg.text() != null && !msg.text().isEmpty()) {
                recordReasoningForText(msg.text(), reasoningBuffer.toString());
            }
            downstream.onComplete(response);
        }

        @Override
        public void onError(Throwable error) {
            if (!cancelled.get() && !settled.get() && shouldRetry.test(error)) {
                reasoningBuffer.setLength(0);
                try {
                    retryStarter.accept(this);
                    return;
                } catch (Throwable retryFail) {
                    deliverError(retryFail);
                    return;
                }
            }
            deliverError(error);
        }

        void deliverError(Throwable error) {
            if (!settled.compareAndSet(false, true)) return;
            if (cancelled.get()) {
                downstream.onError(new IOException("Canceled"));
                return;
            }
            downstream.onError(OwnAiException.translate(provider, normalizedBaseUrl, error));
        }
    }
}
