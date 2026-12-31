// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import dev.ai4j.openai4j.Json;
import dev.ai4j.openai4j.OpenAiHttpException;
import dev.ai4j.openai4j.chat.ChatCompletionRequest;
import dev.ai4j.openai4j.chat.ChatCompletionResponse;
import dev.ai4j.openai4j.chat.ToolChoice;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.openai.InternalOpenAiHelper;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import okhttp3.ConnectionPool;
import okhttp3.Dispatcher;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.ResponseBody;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Non-streaming OpenAI-compatible chat model dedicated to our website AI gateway (dev-board#3172).
 *
 * <p>Unlike langchain4j 0.36's {@code OpenAiChatModel}, whose internal OkHttp client defaults to
 * {@code retryOnConnectionFailure(true)} and keeps idle pooled connections open across calls, this transport:
 * <ul>
 *   <li>disables silent OkHttp connection retries ({@code retryOnConnectionFailure(false)}) so an accepted
 *       paid request is never silently replayed on disconnect;</li>
 *   <li>disables idle connection reuse ({@code ConnectionPool(0, 1, NANOSECONDS)} + {@code Connection: close})
 *       so a peer-closed stale socket never causes a spurious failure on the next call;</li>
 *   <li>disables redirects and attaches a unique {@code X-Request-Id} per call.</li>
 * </ul>
 */
public final class GatewayBlockingChatModel implements ChatLanguageModel, WebsiteGatewayModel {

    private static final MediaType JSON_MEDIA = MediaType.get("application/json; charset=utf-8");
    private static final double DEFAULT_TEMPERATURE = 0.7;

    private static final OkHttpClient BASE_CLIENT = createBaseClient();

    private final OkHttpClient client;
    private final String endpoint;
    private final String apiKey;
    private final String modelName;
    private final Integer maxOutputTokens;
    private final Map<String, String> customHeaders;

    private static OkHttpClient createBaseClient() {
        Dispatcher dispatcher = new Dispatcher(OpenRouterStreamingChatModel.daemonDispatcherExecutor());
        dispatcher.setMaxRequestsPerHost(OpenRouterStreamingChatModel.DEFAULT_MAX_REQUESTS_PER_HOST);
        return new OkHttpClient.Builder()
                .dispatcher(dispatcher)
                .connectionPool(new ConnectionPool(0, 1, TimeUnit.NANOSECONDS))
                .retryOnConnectionFailure(false)
                .followRedirects(false)
                .followSslRedirects(false)
                .build();
    }

    public GatewayBlockingChatModel(String apiKey, String baseUrl, String modelName,
                                    Duration timeout, Integer maxOutputTokens,
                                    Map<String, String> customHeaders) {
        this.apiKey = apiKey;
        String base = baseUrl == null ? "" : baseUrl.trim();
        this.endpoint = (base.endsWith("/") ? base.substring(0, base.length() - 1) : base) + "/chat/completions";
        this.modelName = modelName;
        this.maxOutputTokens = maxOutputTokens;
        this.customHeaders = customHeaders == null || customHeaders.isEmpty() ? Map.of() : Map.copyOf(customHeaders);
        Duration t = timeout == null ? Duration.ofSeconds(60) : timeout;
        this.client = BASE_CLIENT.newBuilder()
                .callTimeout(t)
                .connectTimeout(t)
                .readTimeout(t)
                .writeTimeout(t)
                .build();
    }

    String modelName() {
        return modelName;
    }

    String endpoint() {
        return endpoint;
    }

    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages) {
        return execute(messages, null, null);
    }

    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications) {
        return execute(messages, toolSpecifications, null);
    }

    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages, ToolSpecification toolSpecification) {
        return execute(messages,
                toolSpecification == null ? null : List.of(toolSpecification),
                toolSpecification == null ? null : toolSpecification.name());
    }

    private Response<AiMessage> execute(List<ChatMessage> messages,
                                        List<ToolSpecification> toolSpecifications,
                                        String forcedToolName) {
        ChatCompletionRequest.Builder reqBuilder = ChatCompletionRequest.builder()
                .model(modelName)
                .messages(InternalOpenAiHelper.toOpenAiMessages(messages))
                .temperature(DEFAULT_TEMPERATURE);
        if (maxOutputTokens != null) {
            reqBuilder.maxTokens(maxOutputTokens);
        }
        if (toolSpecifications != null && !toolSpecifications.isEmpty()) {
            reqBuilder.tools(InternalOpenAiHelper.toTools(toolSpecifications, false));
            if (forcedToolName != null && !forcedToolName.isBlank()) {
                reqBuilder.toolChoice(ToolChoice.from(forcedToolName));
            }
        }
        String jsonBody = Json.toJson(reqBuilder.build());

        Request.Builder http = new Request.Builder()
                .url(endpoint)
                .header("Connection", "close")
                .post(RequestBody.create(jsonBody, JSON_MEDIA));
        if (apiKey != null && !apiKey.isBlank()) {
            http.header("Authorization", "Bearer " + apiKey);
        }
        boolean hasRequestId = false;
        for (Map.Entry<String, String> entry : customHeaders.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                http.header(entry.getKey(), entry.getValue());
                if ("X-Request-Id".equalsIgnoreCase(entry.getKey())) {
                    hasRequestId = true;
                }
            }
        }
        if (!hasRequestId) {
            http.header("X-Request-Id", UUID.randomUUID().toString());
        }

        try (okhttp3.Response response = client.newCall(http.build()).execute()) {
            ResponseBody body = response.body();
            String bodyText = body == null ? "" : body.string();
            if (!response.isSuccessful()) {
                throw new OpenAiHttpException(response.code(), bodyText);
            }
            ChatCompletionResponse parsed = Json.fromJson(bodyText, ChatCompletionResponse.class);
            if (parsed == null) {
                return Response.from(AiMessage.from(""));
            }
            TokenUsage usage = parsed.usage() == null ? null : InternalOpenAiHelper.tokenUsageFrom(parsed.usage());
            if (parsed.choices() == null || parsed.choices().isEmpty()) {
                return Response.from(AiMessage.from(""), usage, null);
            }
            AiMessage aiMessage = InternalOpenAiHelper.aiMessageFrom(parsed);
            FinishReason finishReason = InternalOpenAiHelper.finishReasonFrom(parsed.choices().get(0).finishReason());
            return Response.from(aiMessage, usage, finishReason);
        } catch (IOException e) {
            throw new RuntimeException("Website gateway request failed: " + e.getMessage(), e);
        }
    }
}
