// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.own;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.core.http.StreamResponse;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.models.beta.AnthropicBeta;
import com.anthropic.models.beta.messages.BetaBase64ImageSource;
import com.anthropic.models.beta.messages.BetaCacheControlEphemeral;
import com.anthropic.models.beta.messages.BetaContentBlockParam;
import com.anthropic.models.beta.messages.BetaImageBlockParam;
import com.anthropic.models.beta.messages.BetaMessageParam;
import com.anthropic.models.beta.messages.BetaRawContentBlockDelta;
import com.anthropic.models.beta.messages.BetaRawContentBlockDeltaEvent;
import com.anthropic.models.beta.messages.BetaRawContentBlockStartEvent;
import com.anthropic.models.beta.messages.BetaRawContentBlockStopEvent;
import com.anthropic.models.beta.messages.BetaRawMessageDeltaEvent;
import com.anthropic.models.beta.messages.BetaRawMessageStartEvent;
import com.anthropic.models.beta.messages.BetaRawMessageStreamEvent;
import com.anthropic.models.beta.messages.BetaRedactedThinkingBlockParam;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.BetaTextBlockParam;
import com.anthropic.models.beta.messages.BetaThinkingBlockBinding;
import com.anthropic.models.beta.messages.BetaThinkingBlockParam;
import com.anthropic.models.beta.messages.BetaThinkingConfigAdaptive;
import com.anthropic.models.beta.messages.BetaThinkingConfigDisabled;
import com.anthropic.models.beta.messages.BetaThinkingPrefixMismatchBehavior;
import com.anthropic.models.beta.messages.BetaTool;
import com.anthropic.models.beta.messages.BetaToolChoiceNone;
import com.anthropic.models.beta.messages.BetaToolResultBlockParam;
import com.anthropic.models.beta.messages.BetaToolUnion;
import com.anthropic.models.beta.messages.BetaToolUseBlock;
import com.anthropic.models.beta.messages.BetaToolUseBlockParam;
import com.anthropic.models.beta.messages.BetaUrlImageSource;
import com.anthropic.models.beta.messages.MessageCreateParams;
import com.checkba.service.ai.CancellableStreamingChatModel;
import com.checkba.service.ai.ContextAssemblerService;
import com.checkba.service.ai.OpenRouterStreamingChatModel;
import com.checkba.service.ai.ReasoningStreamingHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import dev.langchain4j.model.chat.request.json.JsonSchemaElementHelper;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Anthropic Messages API streaming model built on the official {@code com.anthropic:anthropic-java} SDK
 * for the user's own Claude account.
 *
 * <p>Adheres strictly to the Claude contract:
 * <ul>
 *   <li>Explicit API key only (never {@code fromEnv}), {@code maxRetries(0)}.</li>
 *   <li>Never sends {@code temperature}, {@code top_p}, {@code top_k}, thinking {@code budget_tokens},
 *       or forced specific tool choices.</li>
 *   <li>Uses adaptive thinking with {@code drop_block} binding ({@code thinking-binding-controls-2026-08-01})
 *       on normal chat turns, and disables thinking on one-shot / capped calls.</li>
 *   <li>Splits system prompts on {@link ContextAssemblerService#SYSTEM_VOLATILE_SEPARATOR} without
 *       ever transmitting the separator.</li>
 *   <li>Only executes tools when {@code stop_reason == tool_use} and every tool block stopped cleanly
 *       with complete, valid JSON object arguments.</li>
 * </ul>
 */
public final class ClaudeStreamingChatModel implements CancellableStreamingChatModel {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long DEFAULT_MAX_TOKENS = 16_384L;
    private static final long ONE_SHOT_MAX_TOKENS = 4_096L;
    private static final int MAX_CACHED_THINKING = 1024;

    private static final ExecutorService STREAM_EXECUTOR = createDaemonExecutor("claude-stream");
    private static final ExecutorService HTTP_DISPATCHER = createDaemonExecutor("claude-okhttp");

    private static ExecutorService createDaemonExecutor(String prefix) {
        AtomicInteger n = new AtomicInteger();
        return new ThreadPoolExecutor(
                0, Integer.MAX_VALUE, 60, TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                r -> {
                    Thread t = new Thread(r, prefix + "-" + n.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                });
    }

    private sealed interface SavedThinkingBlock permits SavedThinking, SavedRedactedThinking {
        BetaContentBlockParam toParam();
    }

    private record SavedThinking(String thinking, String signature) implements SavedThinkingBlock {
        @Override
        public BetaContentBlockParam toParam() {
            return BetaContentBlockParam.ofThinking(
                    BetaThinkingBlockParam.builder()
                            .thinking(thinking)
                            .signature(signature)
                            .build());
        }
    }

    private record SavedRedactedThinking(String data) implements SavedThinkingBlock {
        @Override
        public BetaContentBlockParam toParam() {
            return BetaContentBlockParam.ofRedactedThinking(
                    BetaRedactedThinkingBlockParam.builder()
                            .data(data)
                            .build());
        }
    }

    private static final Map<String, List<SavedThinkingBlock>> THINKING_CACHE = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, List<SavedThinkingBlock>> eldest) {
                    return size() > MAX_CACHED_THINKING;
                }
            });

    private final AnthropicClient client;
    private final String endpointKey;
    private final String modelName;
    private volatile boolean oneShot;

    public ClaudeStreamingChatModel(String apiKey, String baseUrl, String modelName, Duration timeout) {
        this.modelName = Objects.requireNonNull(modelName, "modelName");
        this.endpointKey = (baseUrl == null || baseUrl.isBlank()) ? "anthropic-default" : baseUrl.trim();
        Duration t = timeout == null ? Duration.ofSeconds(60) : timeout;
        AnthropicOkHttpClient.Builder builder = AnthropicOkHttpClient.builder()
                .apiKey(apiKey == null ? "" : apiKey)
                .maxRetries(0)
                .timeout(t)
                .dispatcherExecutorService(HTTP_DISPATCHER);
        if (baseUrl != null && !baseUrl.isBlank()) {
            builder.baseUrl(baseUrl.trim());
        }
        this.client = builder.build();
    }

    @Override
    public String modelName() {
        return modelName;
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
        return startStream(messages, toolSpecifications, null, null, handler);
    }

    @Override
    public Runnable generateForBlocking(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                                        Integer maxOutputTokens, StreamingResponseHandler<AiMessage> handler) {
        return startStream(messages, toolSpecifications, maxOutputTokens, null, handler);
    }

    @Override
    public Runnable consultRound(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                                 String toolChoice, StreamingResponseHandler<AiMessage> handler) {
        return startStream(messages, toolSpecifications, null, toolChoice, handler);
    }

    private Runnable startStream(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                                 Integer maxOutputTokens, String consultToolChoice,
                                 StreamingResponseHandler<AiMessage> handler) {
        MessageCreateParams params;
        try {
            params = buildParams(messages, toolSpecifications, maxOutputTokens, consultToolChoice);
        } catch (Throwable t) {
            handler.onError(OwnAiException.translate(OwnAiProvider.CLAUDE, t));
            return () -> {};
        }

        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicBoolean settled = new AtomicBoolean(false);
        AtomicReference<StreamResponse<BetaRawMessageStreamEvent>> activeStream = new AtomicReference<>();
        AtomicReference<Thread> workerThread = new AtomicReference<>();

        Runnable deliverCanceled = () -> {
            if (settled.compareAndSet(false, true)) {
                handler.onError(new IOException("Canceled"));
            }
        };

        STREAM_EXECUTOR.execute(() -> {
            workerThread.set(Thread.currentThread());
            if (cancelled.get()) {
                deliverCanceled.run();
                return;
            }
            ReasoningStreamingHandler reasoningHandler = handler instanceof ReasoningStreamingHandler rh ? rh : null;
            StreamAccumulator acc = new StreamAccumulator(handler, reasoningHandler);
            try (StreamResponse<BetaRawMessageStreamEvent> stream = client.beta().messages().createStreaming(params)) {
                activeStream.set(stream);
                if (cancelled.get()) {
                    closeQuietly(stream);
                    deliverCanceled.run();
                    return;
                }
                Iterator<BetaRawMessageStreamEvent> it = stream.stream().iterator();
                while (it.hasNext()) {
                    if (cancelled.get()) {
                        closeQuietly(stream);
                        deliverCanceled.run();
                        return;
                    }
                    acc.accept(it.next());
                }
            } catch (Throwable t) {
                if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                    deliverCanceled.run();
                    return;
                }
                if (settled.compareAndSet(false, true)) {
                    handler.onError(translateClaudeError(t));
                }
                return;
            } finally {
                activeStream.set(null);
                workerThread.set(null);
                Thread.interrupted(); // clear interrupt status before returning thread to pool
            }

            if (cancelled.get()) {
                deliverCanceled.run();
                return;
            }
            if (!settled.compareAndSet(false, true)) return;
            acc.finish(this::recordThinking);
        });

        return () -> {
            cancelled.set(true);
            StreamResponse<BetaRawMessageStreamEvent> s = activeStream.getAndSet(null);
            closeQuietly(s);
            Thread t = workerThread.get();
            if (t != null) t.interrupt();
            deliverCanceled.run();
        };
    }

    private static void closeQuietly(StreamResponse<?> s) {
        if (s != null) {
            try {
                s.close();
            } catch (Exception ignored) {
                // Best-effort close on cancellation
            }
        }
    }

    private MessageCreateParams buildParams(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                                            Integer maxOutputTokens, String consultToolChoice) {
        MessageCreateParams.Builder builder = MessageCreateParams.builder()
                .model(modelName)
                .maxTokens(maxOutputTokens != null ? maxOutputTokens.longValue()
                        : (oneShot ? ONE_SHOT_MAX_TOKENS : DEFAULT_MAX_TOKENS));

        // Thinking: adaptive + drop_block on normal turns; disabled on one-shot or capped turns.
        // Never send temperature, top_p, top_k, or thinking budget.
        if (!oneShot && maxOutputTokens == null) {
            builder.addBeta(AnthropicBeta.THINKING_BINDING_CONTROLS_2026_08_01);
            builder.thinking(BetaThinkingConfigAdaptive.builder()
                    .blockBinding(BetaThinkingBlockBinding.builder()
                            .prefixMismatchBehavior(BetaThinkingPrefixMismatchBehavior.DROP_BLOCK)
                            .build())
                    .build());
        } else {
            builder.thinking(BetaThinkingConfigDisabled.builder().build());
        }

        // System blocks split on SYSTEM_VOLATILE_SEPARATOR; separator never transmitted.
        List<BetaTextBlockParam> systemBlocks = extractSystemBlocks(messages);
        if (!systemBlocks.isEmpty()) {
            builder.systemOfBetaTextBlockParams(systemBlocks);
        }

        // Conversation messages (coalesce adjacent same-role turns for Anthropic's alternation rule).
        List<BetaMessageParam> converted = convertMessages(messages);
        if (!converted.isEmpty()) {
            builder.messages(converted);
        }

        // Tools: never force a specific tool; only honor "none" when consult round forbids tool use.
        if (toolSpecifications != null && !toolSpecifications.isEmpty()) {
            List<BetaToolUnion> tools = new ArrayList<>(toolSpecifications.size());
            for (ToolSpecification spec : toolSpecifications) {
                tools.add(BetaToolUnion.ofBetaTool(encodeTool(spec)));
            }
            builder.tools(tools);
            if ("none".equals(consultToolChoice)) {
                builder.toolChoice(BetaToolChoiceNone.builder().build());
            }
        }
        return builder.build();
    }

    private List<BetaTextBlockParam> extractSystemBlocks(List<ChatMessage> messages) {
        List<BetaTextBlockParam> blocks = new ArrayList<>();
        if (messages == null) return blocks;
        String sep = ContextAssemblerService.SYSTEM_VOLATILE_SEPARATOR;
        for (ChatMessage msg : messages) {
            if (!(msg instanceof SystemMessage sm)) continue;
            String text = sm.text();
            if (text == null || text.isEmpty()) continue;
            int at = text.indexOf(sep);
            if (at < 0) {
                BetaTextBlockParam.Builder b = BetaTextBlockParam.builder().text(text);
                if (!oneShot) b.cacheControl(BetaCacheControlEphemeral.builder().build());
                blocks.add(b.build());
            } else {
                String stable = text.substring(0, at);
                String tail = text.substring(at + sep.length()).replace(sep, "");
                if (!stable.isEmpty()) {
                    BetaTextBlockParam.Builder b = BetaTextBlockParam.builder().text(stable);
                    if (!oneShot) b.cacheControl(BetaCacheControlEphemeral.builder().build());
                    blocks.add(b.build());
                }
                if (!tail.isEmpty()) {
                    blocks.add(BetaTextBlockParam.builder().text(tail).build());
                }
            }
        }
        return blocks;
    }

    private List<BetaMessageParam> convertMessages(List<ChatMessage> messages) {
        List<BetaMessageParam> out = new ArrayList<>();
        if (messages == null) return out;
        String currentRole = null;
        List<BetaContentBlockParam> currentBlocks = new ArrayList<>();

        for (ChatMessage msg : messages) {
            if (msg instanceof SystemMessage) continue;
            String role;
            List<BetaContentBlockParam> blocks = new ArrayList<>();
            if (msg instanceof UserMessage um) {
                role = "user";
                if (um.contents() != null) {
                    for (Content c : um.contents()) {
                        if (c instanceof TextContent tc && tc.text() != null && !tc.text().isEmpty()) {
                            blocks.add(BetaContentBlockParam.ofText(
                                    BetaTextBlockParam.builder().text(tc.text()).build()));
                        } else if (c instanceof ImageContent ic) {
                            BetaImageBlockParam img = encodeImage(ic.image());
                            if (img != null) blocks.add(BetaContentBlockParam.ofImage(img));
                        }
                    }
                }
                if (blocks.isEmpty()) {
                    blocks.add(BetaContentBlockParam.ofText(BetaTextBlockParam.builder().text("").build()));
                }
            } else if (msg instanceof ToolExecutionResultMessage tr) {
                role = "user";
                blocks.add(BetaContentBlockParam.ofToolResult(
                        BetaToolResultBlockParam.builder()
                                .toolUseId(tr.id() == null ? "" : tr.id())
                                .content(tr.text() == null ? "" : tr.text())
                                .build()));
            } else if (msg instanceof AiMessage ai) {
                role = "assistant";
                List<SavedThinkingBlock> cachedThinking = lookupThinking(ai);
                if (cachedThinking != null) {
                    for (SavedThinkingBlock tb : cachedThinking) {
                        blocks.add(tb.toParam());
                    }
                }
                if (ai.text() != null && !ai.text().isEmpty()) {
                    blocks.add(BetaContentBlockParam.ofText(
                            BetaTextBlockParam.builder().text(ai.text()).build()));
                }
                if (ai.hasToolExecutionRequests()) {
                    for (ToolExecutionRequest req : ai.toolExecutionRequests()) {
                        blocks.add(BetaContentBlockParam.ofToolUse(encodeToolUse(req)));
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

    private static void flushMessage(List<BetaMessageParam> out, String role, List<BetaContentBlockParam> blocks) {
        if (role == null || blocks.isEmpty()) return;
        if ("user".equals(role)) {
            out.add(BetaMessageParam.ofUserOfContentBlockParams(List.copyOf(blocks)));
        } else {
            out.add(BetaMessageParam.ofAssistantOfContentBlockParams(List.copyOf(blocks)));
        }
    }

    private static BetaImageBlockParam encodeImage(Image image) {
        if (image == null) return null;
        if (image.base64Data() != null && !image.base64Data().isBlank()) {
            String mime = image.mimeType() == null || image.mimeType().isBlank() ? "image/png" : image.mimeType().trim();
            BetaBase64ImageSource.MediaType mediaType = switch (mime) {
                case "image/jpeg", "image/jpg" -> BetaBase64ImageSource.MediaType.IMAGE_JPEG;
                case "image/gif" -> BetaBase64ImageSource.MediaType.IMAGE_GIF;
                case "image/webp" -> BetaBase64ImageSource.MediaType.IMAGE_WEBP;
                default -> BetaBase64ImageSource.MediaType.IMAGE_PNG;
            };
            return BetaImageBlockParam.builder()
                    .source(BetaBase64ImageSource.builder()
                            .mediaType(mediaType)
                            .data(image.base64Data())
                            .build())
                    .build();
        }
        if (image.url() != null) {
            return BetaImageBlockParam.builder()
                    .source(BetaUrlImageSource.builder().url(image.url().toString()).build())
                    .build();
        }
        return null;
    }

    private static BetaToolUseBlockParam encodeToolUse(ToolExecutionRequest req) {
        BetaToolUseBlockParam.Input.Builder inputBuilder = BetaToolUseBlockParam.Input.builder();
        if (req.arguments() != null && !req.arguments().isBlank()) {
            try {
                JsonNode node = JSON.readTree(req.arguments());
                if (node != null && node.isObject()) {
                    node.fields().forEachRemaining(e ->
                            inputBuilder.putAdditionalProperty(e.getKey(), JsonValue.fromJsonNode(e.getValue())));
                }
            } catch (IOException ignored) {
                // Leave empty object if historical arguments cannot be parsed
            }
        }
        return BetaToolUseBlockParam.builder()
                .id(req.id() == null ? "" : req.id())
                .name(req.name() == null ? "" : req.name())
                .input(inputBuilder.build())
                .build();
    }

    @SuppressWarnings("unchecked")
    private static BetaTool encodeTool(ToolSpecification spec) {
        Map<String, Object> schemaMap = spec.parameters() == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(JsonSchemaElementHelper.toMap(spec.parameters()));
        BetaTool.InputSchema.Builder schemaBuilder = BetaTool.InputSchema.builder();
        BetaTool.InputSchema.Properties.Builder propsBuilder = BetaTool.InputSchema.Properties.builder();
        Object propsObj = schemaMap.get("properties");
        if (propsObj instanceof Map<?, ?> propsMap) {
            for (Map.Entry<?, ?> entry : propsMap.entrySet()) {
                propsBuilder.putAdditionalProperty(String.valueOf(entry.getKey()), JsonValue.from(entry.getValue()));
            }
        }
        schemaBuilder.properties(propsBuilder.build());
        Object reqObj = schemaMap.get("required");
        if (reqObj instanceof List<?> reqList && !reqList.isEmpty()) {
            List<String> required = new ArrayList<>(reqList.size());
            for (Object item : reqList) required.add(String.valueOf(item));
            schemaBuilder.required(required);
        }
        BetaTool.Builder toolBuilder = BetaTool.builder()
                .name(spec.name())
                .inputSchema(schemaBuilder.build());
        if (spec.description() != null && !spec.description().isBlank()) {
            toolBuilder.description(spec.description());
        }
        return toolBuilder.build();
    }

    private String cacheKey(String toolUseId) {
        return endpointKey + "\0" + modelName + "\0" + toolUseId;
    }

    private List<SavedThinkingBlock> lookupThinking(AiMessage ai) {
        if (ai.hasToolExecutionRequests()) {
            for (ToolExecutionRequest req : ai.toolExecutionRequests()) {
                if (req.id() != null && !req.id().isBlank()) {
                    List<SavedThinkingBlock> cached = THINKING_CACHE.get(cacheKey(req.id()));
                    if (cached != null) return cached;
                }
            }
        }
        return null;
    }

    private void recordThinking(List<ToolExecutionRequest> toolCalls, List<SavedThinkingBlock> blocks) {
        if (toolCalls == null || toolCalls.isEmpty() || blocks == null || blocks.isEmpty()) return;
        List<SavedThinkingBlock> copy = List.copyOf(blocks);
        for (ToolExecutionRequest req : toolCalls) {
            if (req != null && req.id() != null && !req.id().isBlank()) {
                THINKING_CACHE.put(cacheKey(req.id()), copy);
            }
        }
    }

    static Throwable translateClaudeError(Throwable error) {
        if (error instanceof OwnAiException) return error;
        if (error instanceof OpenRouterStreamingChatModel.EmptyResponseException) return error;
        if (OwnAiException.isCancellation(error)) return error;
        for (Throwable t = error; t != null; t = (t.getCause() == t ? null : t.getCause())) {
            if (t instanceof AnthropicServiceException ase) {
                StringBuilder bodyForClassify = new StringBuilder();
                ase.errorType().ifPresent(et -> bodyForClassify.append(et.asString()).append(' '));
                ase.errorCode().ifPresent(ec -> bodyForClassify.append(ec).append(' '));
                ase.apiMessage().ifPresent(m -> bodyForClassify.append(m).append(' '));
                try {
                    JsonValue body = ase.body();
                    if (body != null) bodyForClassify.append(body);
                } catch (RuntimeException ignored) {
                    // Ignore serialization issues when classifying
                }
                return OwnAiException.fromHttp(OwnAiProvider.CLAUDE, ase.statusCode(), bodyForClassify.toString());
            }
        }
        // Check if an SSE error event was wrapped in an AnthropicException
        String rawMsg = error == null ? null : error.getMessage();
        if (rawMsg != null && (rawMsg.contains("overloaded_error") || rawMsg.contains("rate_limit_error")
                || rawMsg.contains("authentication_error") || rawMsg.contains("invalid_request_error")
                || rawMsg.contains("api_error"))) {
            return OwnAiException.fromStreamErrorPayload(OwnAiProvider.CLAUDE, rawMsg);
        }
        return OwnAiException.translate(OwnAiProvider.CLAUDE, error);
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

        BlockState(Kind kind, String id, String name) {
            this.kind = kind;
            this.id = id;
            this.name = name;
        }
    }

    private static final class StreamAccumulator {
        private final StreamingResponseHandler<AiMessage> handler;
        private final ReasoningStreamingHandler reasoningHandler;
        private final StringBuilder textBuffer = new StringBuilder();
        private final TreeMap<Long, BlockState> blocks = new TreeMap<>();
        private BetaStopReason stopReason;
        private boolean sawMessageStop;
        private int inputTokens;
        private int outputTokens;
        private int cacheReadTokens;
        private int cacheWriteTokens;
        private boolean hasUsage;

        StreamAccumulator(StreamingResponseHandler<AiMessage> handler, ReasoningStreamingHandler reasoningHandler) {
            this.handler = handler;
            this.reasoningHandler = reasoningHandler;
        }

        void accept(BetaRawMessageStreamEvent event) {
            if (event.isMessageStart()) {
                BetaRawMessageStartEvent start = event.asMessageStart();
                var u = start.message().usage();
                inputTokens = (int) Math.max(0, u.inputTokens());
                outputTokens = (int) Math.max(0, u.outputTokens());
                cacheReadTokens = (int) Math.max(0, u.cacheReadInputTokens().orElse(0L));
                cacheWriteTokens = (int) Math.max(0, u.cacheCreationInputTokens().orElse(0L));
                hasUsage = true;
            } else if (event.isContentBlockStart()) {
                BetaRawContentBlockStartEvent start = event.asContentBlockStart();
                long idx = start.index();
                var cb = start.contentBlock();
                if (cb.isText()) {
                    BlockState bs = new BlockState(BlockState.Kind.TEXT, null, null);
                    String initial = cb.asText().text();
                    if (initial != null && !initial.isEmpty()) {
                        textBuffer.append(initial);
                        handler.onNext(initial);
                    }
                    blocks.put(idx, bs);
                } else if (cb.isThinking()) {
                    BlockState bs = new BlockState(BlockState.Kind.THINKING, null, null);
                    String initial = cb.asThinking().thinking();
                    if (initial != null && !initial.isEmpty()) {
                        bs.buffer.append(initial);
                        if (reasoningHandler != null) reasoningHandler.onReasoning(initial);
                    }
                    String sig = cb.asThinking().signature();
                    if (sig != null && !sig.isEmpty()) bs.signature.append(sig);
                    blocks.put(idx, bs);
                } else if (cb.isRedactedThinking()) {
                    BlockState bs = new BlockState(BlockState.Kind.REDACTED_THINKING, null, null);
                    bs.redactedData = cb.asRedactedThinking().data();
                    blocks.put(idx, bs);
                } else if (cb.isToolUse()) {
                    BetaToolUseBlock tu = cb.asToolUse();
                    BlockState bs = new BlockState(BlockState.Kind.TOOL_USE, tu.id(), tu.name());
                    JsonValue initialInput = tu._input();
                    if (initialInput != null && !initialInput.isMissing()) {
                        try {
                            String serialized = JSON.writeValueAsString(initialInput);
                            if (serialized != null && !serialized.isBlank() && !"{}".equals(serialized)) {
                                bs.initialInputJson = serialized;
                            }
                        } catch (IOException ignored) {
                            // Input will arrive via input_json_delta
                        }
                    }
                    blocks.put(idx, bs);
                } else {
                    blocks.put(idx, new BlockState(BlockState.Kind.OTHER, null, null));
                }
            } else if (event.isContentBlockDelta()) {
                BetaRawContentBlockDeltaEvent deltaEvent = event.asContentBlockDelta();
                BlockState bs = blocks.get(deltaEvent.index());
                BetaRawContentBlockDelta delta = deltaEvent.delta();
                if (delta.isText()) {
                    String text = delta.asText().text();
                    if (text != null && !text.isEmpty()) {
                        textBuffer.append(text);
                        handler.onNext(text);
                    }
                } else if (delta.isThinking()) {
                    String thinking = delta.asThinking().thinking();
                    if (thinking != null && !thinking.isEmpty()) {
                        if (bs != null) bs.buffer.append(thinking);
                        if (reasoningHandler != null) reasoningHandler.onReasoning(thinking);
                    }
                } else if (delta.isSignature()) {
                    String sig = delta.asSignature().signature();
                    if (bs != null && sig != null) bs.signature.append(sig);
                } else if (delta.isInputJson()) {
                    String partial = delta.asInputJson().partialJson();
                    if (bs != null && partial != null) bs.buffer.append(partial);
                    if (reasoningHandler != null) reasoningHandler.onToolCallDelta();
                }
            } else if (event.isContentBlockStop()) {
                BetaRawContentBlockStopEvent stop = event.asContentBlockStop();
                BlockState bs = blocks.get(stop.index());
                if (bs != null) bs.stopped = true;
            } else if (event.isMessageDelta()) {
                BetaRawMessageDeltaEvent md = event.asMessageDelta();
                md.delta().stopReason().ifPresent(r -> stopReason = r);
                var du = md.usage();
                if (du != null) {
                    outputTokens = (int) Math.max(outputTokens, du.outputTokens());
                    du.inputTokens().ifPresent(v -> inputTokens = (int) Math.max(inputTokens, v));
                    du.cacheReadInputTokens().ifPresent(v -> cacheReadTokens = (int) Math.max(cacheReadTokens, v));
                    du.cacheCreationInputTokens().ifPresent(v -> cacheWriteTokens = (int) Math.max(cacheWriteTokens, v));
                    hasUsage = true;
                }
            } else if (event.isMessageStop()) {
                sawMessageStop = true;
            }
        }

        void finish(java.util.function.BiConsumer<List<ToolExecutionRequest>, List<SavedThinkingBlock>> thinkingRecorder) {
            int totalInput = inputTokens + cacheReadTokens + cacheWriteTokens;
            TokenUsage tokenUsage = hasUsage ? new TokenUsage(totalInput, outputTokens) : null;
            if (reasoningHandler != null && (cacheReadTokens > 0 || cacheWriteTokens > 0)) {
                reasoningHandler.onCacheUsage(totalInput, cacheReadTokens, cacheWriteTokens);
            }

            if (BetaStopReason.REFUSAL.equals(stopReason)) {
                handler.onError(new OwnAiException(OwnAiProvider.CLAUDE, OwnAiException.Reason.REFUSED));
                return;
            }
            if (BetaStopReason.MODEL_CONTEXT_WINDOW_EXCEEDED.equals(stopReason)) {
                handler.onError(new OwnAiException(OwnAiProvider.CLAUDE, OwnAiException.Reason.CONTEXT));
                return;
            }

            String text = textBuffer.toString();

            // Tools are ONLY executed when stop_reason == tool_use AND the stream completed cleanly
            // AND every tool_use block closed with complete, valid JSON object arguments.
            if (sawMessageStop && BetaStopReason.TOOL_USE.equals(stopReason)) {
                List<ToolExecutionRequest> requests = new ArrayList<>();
                List<SavedThinkingBlock> thinkingBlocks = new ArrayList<>();
                boolean allToolBlocksValid = true;
                for (BlockState bs : blocks.values()) {
                    if (bs.kind == BlockState.Kind.THINKING && bs.signature.length() > 0) {
                        thinkingBlocks.add(new SavedThinking(bs.buffer.toString(), bs.signature.toString()));
                    } else if (bs.kind == BlockState.Kind.REDACTED_THINKING && bs.redactedData != null) {
                        thinkingBlocks.add(new SavedRedactedThinking(bs.redactedData));
                    } else if (bs.kind == BlockState.Kind.TOOL_USE) {
                        if (!bs.stopped || bs.name == null || bs.name.isBlank()) {
                            allToolBlocksValid = false;
                            break;
                        }
                        String rawArgs = bs.buffer.length() > 0
                                ? bs.buffer.toString()
                                : (bs.initialInputJson != null ? bs.initialInputJson : "{}");
                        if (!OwnAiToolArgs.isValidJsonObject(rawArgs)) {
                            allToolBlocksValid = false;
                            break;
                        }
                        requests.add(ToolExecutionRequest.builder()
                                .id(bs.id == null ? "" : bs.id)
                                .name(bs.name)
                                .arguments(rawArgs)
                                .build());
                    }
                }
                if (allToolBlocksValid && !requests.isEmpty()) {
                    if (!thinkingBlocks.isEmpty()) {
                        thinkingRecorder.accept(requests, thinkingBlocks);
                    }
                    AiMessage msg = text.isBlank() ? AiMessage.from(requests) : AiMessage.from(text, requests);
                    handler.onComplete(Response.from(msg, tokenUsage, FinishReason.TOOL_EXECUTION));
                    return;
                }
                // Invalid or truncated tool arguments -> never execute tools.
                if (!text.isBlank()) {
                    handler.onComplete(Response.from(AiMessage.from(text), tokenUsage, FinishReason.LENGTH));
                } else {
                    handler.onError(new OpenRouterStreamingChatModel.EmptyResponseException(tokenUsage));
                }
                return;
            }

            boolean truncated = !sawMessageStop || BetaStopReason.MAX_TOKENS.equals(stopReason);
            if (!text.isBlank()) {
                handler.onComplete(Response.from(AiMessage.from(text), tokenUsage,
                        truncated ? FinishReason.LENGTH : FinishReason.STOP));
            } else {
                handler.onError(new OpenRouterStreamingChatModel.EmptyResponseException(tokenUsage));
            }
        }
    }
}
