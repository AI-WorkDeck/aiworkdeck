// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.ai4j.openai4j.Json;
import dev.ai4j.openai4j.chat.ChatCompletionRequest;
import dev.ai4j.openai4j.shared.StreamOptions;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.openai.InternalOpenAiHelper;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Anthropic 提示缓存（OpenRouter {@code cache_control: ephemeral}）的请求/响应契约。
 *
 * <p>编排器每轮都是一次无状态请求：system prompt（Office 插件会话里内联着最长 20 万字符的正文）
 * + 全部历史，整篇校对几十轮就把同一段 system 重发几十遍。Anthropic 系模型不做自动前缀缓存，
 * 必须在 content block 上显式打断点，否则每轮都按全价重新读一遍。
 *
 * <p>两条断言方向同等重要：
 * <ol>
 *   <li>Anthropic 模型的 system 必须变成带 {@code cache_control} 的 content block；</li>
 *   <li><b>其它模型的请求体在语义上不变</b>——这是「不影响其它通道」的护栏，
 *       用 {@code Json.toJson} 重建同一个请求，解析成树逐字段对比，改动波及全体模型时它会红。</li>
 * </ol>
 *
 * <p><b>为什么比的是树而不是字节</b>（dev-board#750）：openai4j 的 {@code Json} 开着
 * {@code INDENT_OUTPUT}，于是每个请求体都带着缩进，而工具 schema 嵌套很深——200 个工具的
 * 请求体里有 23.5% 是纯空白，每一轮都要重传一遍。现在发出去之前统一压成紧凑 JSON
 * （{@link OpenRouterStreamingChatModel#compact}），所以字节级快照已经不成立。
 * 护栏真正要守的是「字段一个不多一个不少、值一个没变」，这一点树对比守得住；
 * 「有没有被重新排版」另由 {@link #requestBodyCarriesNoIndentation} 单独钉住。</p>
 */
class OpenRouterPromptCacheTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HttpServer server;
    /** 原始请求体，原样保留不做任何整形——「有没有缩进」这条断言要的就是原始字节。 */
    private volatile String rawRequestBody;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1";
    }

    private void serveStream(String sseBody) {
        server.createContext("/api/v1/chat/completions", ex -> {
            rawRequestBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] bytes = sseBody.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "text/event-stream");
            ex.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
    }

    private static final String TRIVIAL_STREAM =
            "data: {\"id\":\"g\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,"
                    + "\"delta\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\n"
                    + "data: [DONE]\n\n";

    /** 收集终态 + 缓存用量的 handler。 */
    private static class Collector implements ReasoningStreamingHandler {
        final AtomicReference<Response<AiMessage>> done = new AtomicReference<>();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final CountDownLatch settled = new CountDownLatch(1);
        volatile int promptTokens = -1;
        volatile int cachedTokens = -1;
        volatile int cacheWriteTokens = -1;
        volatile int cacheCallbacks = 0;

        @Override public void onNext(String token) { }
        @Override public void onCacheUsage(int prompt, int cached, int written) {
            promptTokens = prompt;
            cachedTokens = cached;
            cacheWriteTokens = written;
            cacheCallbacks++;
        }
        @Override public void onComplete(Response<AiMessage> r) { done.set(r); settled.countDown(); }
        @Override public void onError(Throwable t) { error.set(t); settled.countDown(); }

        void await() throws InterruptedException {
            assertTrue(settled.await(10, TimeUnit.SECONDS), "流必须在 10 秒内到达终态");
        }
    }

    private static final List<ChatMessage> MESSAGES = List.of(
            SystemMessage.from("你是一名律师助理。\n<file>合同正文……</file>"),
            UserMessage.from("这一条有什么风险？"));

    private Collector run(String modelId) throws Exception {
        serveStream(TRIVIAL_STREAM);
        OpenRouterStreamingChatModel model =
                new OpenRouterStreamingChatModel("sk-test", baseUrl(), modelId, Duration.ofSeconds(5));
        Collector c = new Collector();
        model.generate(MESSAGES, c);
        c.await();
        assertNull(c.error.get(), () -> "不该出错：" + c.error.get());
        return c;
    }

    @Test
    @DisplayName("Anthropic 模型：system 变成带 cache_control ephemeral 的单个 text block")
    void anthropicSystemCarriesCacheControl() throws Exception {
        run("anthropic/claude-sonnet-5");

        JsonNode root = MAPPER.readTree(rawRequestBody);
        JsonNode sys = root.path("messages").path(0);
        assertEquals("system", sys.path("role").asText(), rawRequestBody);

        JsonNode content = sys.path("content");
        assertTrue(content.isArray(), "system 必须是 content block 数组，字符串形态挂不上断点：" + rawRequestBody);
        assertEquals(1, content.size(), "本次只打一个断点");
        JsonNode block = content.get(0);
        assertEquals("text", block.path("type").asText());
        assertEquals("你是一名律师助理。\n<file>合同正文……</file>", block.path("text").asText(),
                "正文必须一字不改地搬进 block——改了就是另一段前缀，缓存永远不会命中");
        assertEquals("ephemeral", block.path("cache_control").path("type").asText(), rawRequestBody);

        JsonNode user = root.path("messages").path(1);
        assertEquals("user", user.path("role").asText());
        assertEquals("这一条有什么风险？", user.path("content").path(0).path("text").asText(), "历史断点不改正文");
        assertEquals(2, markers(rawRequestBody), "system 一个、历史一个（只有一条历史消息）：" + rawRequestBody);
    }

    @Test
    @DisplayName("白名单外的 anthropic/ 前缀模型也打断点——判据不能只认枚举")
    void unlistedAnthropicIdAlsoMarked() throws Exception {
        run("anthropic/claude-opus-4.6");
        JsonNode content = MAPPER.readTree(rawRequestBody).path("messages").path(0).path("content");
        assertTrue(content.isArray(), rawRequestBody);
        assertEquals("ephemeral", content.get(0).path("cache_control").path("type").asText());
    }

    @Test
    @DisplayName("非 Anthropic 模型：请求体与改造前逐字段一致（快照护栏）")
    void nonAnthropicRequestBodyIsSemanticallyIdentical() throws Exception {
        run("deepseek/deepseek-v4-flash");

        // 参照口径：Json.toJson(ChatCompletionRequest)，不经任何后处理
        String expected = Json.toJson(ChatCompletionRequest.builder()
                .stream(true)
                .streamOptions(StreamOptions.builder().includeUsage(true).build())
                .model("deepseek/deepseek-v4-flash")
                .messages(InternalOpenAiHelper.toOpenAiMessages(MESSAGES))
                .temperature(0.7)
                .build());

        assertEquals(MAPPER.readTree(expected), MAPPER.readTree(rawRequestBody),
                "非 Anthropic 通道的请求体不许有任何字段级变化");
        assertFalse(rawRequestBody.contains("cache_control"), rawRequestBody);
    }

    @Test
    @DisplayName("请求体不带缩进：工具 schema 上的空白是每轮都要重传的纯浪费（dev-board#750）")
    void requestBodyCarriesNoIndentation() throws Exception {
        run("deepseek/deepseek-v4-flash");

        // Json.toJson 的缩进形态是 `{\n  "` —— 出现它就说明压缩那一步被绕过了
        assertFalse(rawRequestBody.contains("\n"),
                "请求体里不该有换行（说明又回到了缩进 JSON）：" + rawRequestBody);

        String pretty = Json.toJson(ChatCompletionRequest.builder()
                .stream(true)
                .streamOptions(StreamOptions.builder().includeUsage(true).build())
                .model("deepseek/deepseek-v4-flash")
                .messages(InternalOpenAiHelper.toOpenAiMessages(MESSAGES))
                .temperature(0.7)
                .build());
        assertTrue(rawRequestBody.length() < pretty.length(),
                "压缩后必须比缩进版短：compact=" + rawRequestBody.length() + " pretty=" + pretty.length());
    }

    @Test
    @DisplayName("紧凑序列化与老三遍管线逐字节相同（dev-board#812 K32 ⑧）")
    void compactSerializationMatchesTheOldThreePassPipeline() {
        ChatCompletionRequest request = ChatCompletionRequest.builder()
                .stream(true)
                .streamOptions(StreamOptions.builder().includeUsage(true).build())
                .model("deepseek/deepseek-v4-flash")
                .messages(InternalOpenAiHelper.toOpenAiMessages(MESSAGES))
                .temperature(0.7)
                .build();

        // 老口径：序列化（带缩进）→ 解析 → 再序列化
        String threePass = OpenRouterStreamingChatModel.compact(Json.toJson(request));
        // 新口径：一遍
        String onePass = OpenRouterStreamingChatModel.compactJson(request);

        assertEquals(threePass, onePass,
                "换 mapper 不许改变发出去的任何一个字节——openai4j 的 Json 就是一个"
                        + "只开了 INDENT_OUTPUT 的默认 ObjectMapper，命名与 NON_NULL 都在 DTO 注解上");
        assertFalse(onePass.contains("\n"), "一遍序列化同样不能带缩进：" + onePass);
    }

    @Test
    @DisplayName("Ollama 之类的裸模型名不触发断点，也不炸")
    void bareModelNameIsNotMarked() throws Exception {
        run("llama3:latest");
        assertFalse(rawRequestBody.contains("cache_control"), rawRequestBody);
    }

    @Test
    @DisplayName("Qwen 也要显式断点——OpenRouter 文档把 Alibaba 与 Anthropic 并列为必须标记")
    void qwenAlsoCarriesCacheControl() throws Exception {
        // ai.auxModel / ai.subagentModel 的默认值，子 Agent 会拿它跑循环，且它是 Region.GLOBAL
        run("qwen/qwen3.7-flash");
        JsonNode content = MAPPER.readTree(rawRequestBody).path("messages").path(0).path("content");
        assertTrue(content.isArray(), rawRequestBody);
        assertEquals("ephemeral", content.get(0).path("cache_control").path("type").asText());
    }

    // ==================== 易变段分隔标记（跨轮次命中） ====================

    private static final String SEP = ContextAssemblerService.SYSTEM_VOLATILE_SEPARATOR;
    private static final String STABLE = "你是一名律师助理。\n<file>合同正文……</file>";
    private static final String VOLATILE = "# Current Context\n- **Current System Time**: 2026年09月03日 21:30:00 (星期四)";

    private static final List<ChatMessage> SPLIT_MESSAGES = List.of(
            SystemMessage.from(STABLE + SEP + VOLATILE),
            UserMessage.from("这一条有什么风险？"));

    private Collector runSplit(String modelId) throws Exception {
        serveStream(TRIVIAL_STREAM);
        OpenRouterStreamingChatModel model =
                new OpenRouterStreamingChatModel("sk-test", baseUrl(), modelId, Duration.ofSeconds(5));
        Collector c = new Collector();
        model.generate(SPLIT_MESSAGES, c);
        c.await();
        assertNull(c.error.get(), () -> "不该出错：" + c.error.get());
        return c;
    }

    @Test
    @DisplayName("有分隔标记时拆成两个 block：稳定块打断点、易变块不打，标记本身不留在报文里")
    void separatorSplitsSystemIntoCachedPrefixAndVolatileTail() throws Exception {
        runSplit("anthropic/claude-sonnet-5");

        JsonNode content = MAPPER.readTree(rawRequestBody).path("messages").path(0).path("content");
        assertTrue(content.isArray(), rawRequestBody);
        assertEquals(2, content.size(), "稳定块 + 易变块：" + rawRequestBody);

        JsonNode stable = content.get(0);
        assertEquals("text", stable.path("type").asText());
        assertEquals(STABLE, stable.path("text").asText(), "稳定块正文必须一字不差，否则前缀变了永远不命中");
        assertEquals("ephemeral", stable.path("cache_control").path("type").asText());

        JsonNode tail = content.get(1);
        assertEquals("text", tail.path("type").asText());
        assertEquals(VOLATILE, tail.path("text").asText());
        assertTrue(tail.path("text").asText().contains("Current System Time"),
                "每轮变化的时间戳必须落在易变块——留在稳定块里等于缓存永不命中");
        assertTrue(tail.path("cache_control").isMissingNode(), "易变块绝不能打断点：" + rawRequestBody);

        assertFalse(rawRequestBody.contains("awd:volatile"), "分隔标记是内部约定，不发给模型：" + rawRequestBody);
    }

    @Test
    @DisplayName("自动缓存通道：易变段拆成紧随其后的第二条 system，两条拼起来等于原文")
    void autoCachingChannelSplitsVolatileIntoSecondSystemMessage() throws Exception {
        runSplit("deepseek/deepseek-v4-flash");

        JsonNode messages = MAPPER.readTree(rawRequestBody).path("messages");
        assertEquals(3, messages.size(), "稳定 system + 易变 system + 用户消息：" + rawRequestBody);

        JsonNode stable = messages.get(0);
        assertEquals("system", stable.path("role").asText(), rawRequestBody);
        assertTrue(stable.path("content").isTextual(), "自动缓存通道不走 content block 形态");
        assertEquals(STABLE, stable.path("content").asText(),
                "第一条 system 必须一字不差地只含稳定段——多一个每轮变的字节，整个前缀缓存就全丢");
        assertFalse(stable.path("content").asText().contains("Current System Time"),
                "每轮变化的时间戳绝不能留在第一条 system 里：" + rawRequestBody);

        JsonNode tail = messages.get(1);
        assertEquals("system", tail.path("role").asText(), rawRequestBody);
        assertEquals(VOLATILE, tail.path("content").asText(), "第二条 system 就是易变段原文");

        assertEquals("user", messages.get(2).path("role").asText());

        // (a) 模型读到的文字一字不变，变的只是消息边界
        assertEquals(STABLE + VOLATILE,
                stable.path("content").asText() + tail.path("content").asText(),
                "两条拼起来必须与原来那一整串完全相同");

        assertFalse(rawRequestBody.contains("awd:volatile"), rawRequestBody);
        assertFalse(rawRequestBody.contains("cache_control"), rawRequestBody);
    }

    @Test
    @DisplayName("白名单之外的模型退回拼接——形态没验证过就不赌 400")
    void unknownModelKeepsTheSingleConcatenatedSystem() throws Exception {
        runSplit("some-vendor/unverified-model");

        JsonNode messages = MAPPER.readTree(rawRequestBody).path("messages");
        assertEquals(2, messages.size(), "退回旧形态：一条 system + 一条 user：" + rawRequestBody);
        assertEquals(STABLE + VOLATILE, messages.get(0).path("content").asText(),
                "摘掉标记后原样拼接，与改造前一致");
        assertFalse(rawRequestBody.contains("awd:volatile"), rawRequestBody);
    }

    @Test
    @DisplayName("Google 退回拼接：原生只有一个 system_instruction，且本机地域受限验不了")
    void googleKeepsTheSingleConcatenatedSystem() throws Exception {
        runSplit("google/gemini-3.6-flash");
        assertSingleConcatenatedSystem();
    }

    @Test
    @DisplayName("GPT 退回拼接：本机探针拿到的是 403 地域受限，属「未能验证」")
    void unverifiedGptKeepsTheSingleConcatenatedSystem() throws Exception {
        runSplit("openai/gpt-5.6-terra");
        assertSingleConcatenatedSystem();
    }

    /** 没被拆：一条 system（标记摘掉后原样拼接）+ 一条 user。 */
    private void assertSingleConcatenatedSystem() throws Exception {
        JsonNode messages = MAPPER.readTree(rawRequestBody).path("messages");
        assertEquals(2, messages.size(), "不该被拆成两条 system：" + rawRequestBody);
        assertEquals(STABLE + VOLATILE, messages.get(0).path("content").asText(), rawRequestBody);
        assertFalse(rawRequestBody.contains("awd:volatile"), rawRequestBody);
    }

    @Test
    @DisplayName("放行名单只含实测过的 id，且与显式缓存档不重叠")
    void verifiedListIsExactAndDisjointFromExplicitCache() {
        for (String ok : new String[]{"deepseek/deepseek-v4-flash", "deepseek/deepseek-v4-pro",
                "z-ai/glm-5.2", "moonshotai/kimi-k2.6", "moonshotai/kimi-k3",
                "bytedance-seed/seed-2.0-lite", "minimax/minimax-m3", "x-ai/grok-4.5"}) {
            assertTrue(OpenRouterStreamingChatModel.splitsVolatileSystem(ok), ok + " 应当放行");
        }
        // 实测 403（地域受限，验不了）、显式缓存档、白名单外的 id 一律不放行
        for (String no : new String[]{"openai/gpt-5.6-terra", "google/gemini-3.6-flash",
                "anthropic/claude-sonnet-5", "qwen/qwen3.7-flash",
                "some-vendor/unverified-model", "deepseek/deepseek-v4-flash:beta", null}) {
            assertFalse(OpenRouterStreamingChatModel.splitsVolatileSystem(no), no + " 不该放行");
        }
    }

    @Test
    @DisplayName("没有分隔标记（外部调用方 / 旧形态）时一条都不拆")
    void messagesWithoutSeparatorAreLeftAlone() throws Exception {
        run("deepseek/deepseek-v4-flash");

        JsonNode messages = MAPPER.readTree(rawRequestBody).path("messages");
        assertEquals(2, messages.size(), "没有标记就没有易变段，不该凭空多出一条 system：" + rawRequestBody);
        assertEquals("你是一名律师助理。\n<file>合同正文……</file>",
                messages.get(0).path("content").asText());
    }

    @Test
    @DisplayName("易变段为空时不拆（不发空 system 消息）")
    void emptyVolatileTailIsNotSplitOut() {
        String sep = ContextAssemblerService.SYSTEM_VOLATILE_SEPARATOR;
        List<ChatMessage> out = OpenRouterStreamingChatModel.splitVolatileSystem(
                List.of(SystemMessage.from(STABLE + sep), UserMessage.from("q")));
        assertEquals(2, out.size(), "空的易变段不该变成一条空 system 消息");
        assertEquals(STABLE, ((SystemMessage) out.get(0)).text());
    }

    @Test
    @DisplayName("两条正文相同的 system 各自按自己的标记拆，不会串到一起")
    void twoIdenticalSystemMessagesAreSplitIndependently() {
        String sep = ContextAssemblerService.SYSTEM_VOLATILE_SEPARATOR;
        SystemMessage same = SystemMessage.from("S" + sep + "V");
        List<ChatMessage> out = OpenRouterStreamingChatModel.splitVolatileSystem(
                List.of(same, same, UserMessage.from("q")));
        assertEquals(5, out.size(), "两条各拆成两条 + 用户消息：" + out);
        assertEquals("S", ((SystemMessage) out.get(0)).text());
        assertEquals("V", ((SystemMessage) out.get(1)).text());
        assertEquals("S", ((SystemMessage) out.get(2)).text());
        assertEquals("V", ((SystemMessage) out.get(3)).text());
    }

    // ==================== 思考强度（dev-board#1061） ====================

    private String expectedPlainBody(String modelId) {
        return Json.toJson(ChatCompletionRequest.builder()
                .stream(true)
                .streamOptions(StreamOptions.builder().includeUsage(true).build())
                .model(modelId)
                .messages(InternalOpenAiHelper.toOpenAiMessages(MESSAGES))
                .temperature(0.7)
                .build());
    }

    private void runWithEffort(String modelId, String effort) throws Exception {
        serveStream(TRIVIAL_STREAM);
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel(
                "sk-test", baseUrl(), modelId, Duration.ofSeconds(5), 32, effort);
        Collector c = new Collector();
        model.generate(MESSAGES, c);
        c.await();
        assertNull(c.error.get(), () -> "不该出错：" + c.error.get());
    }

    @Test
    @DisplayName("名单外模型：不注入 reasoning，请求体与改造前逐字段一致")
    void modelOutsideReasoningListIsUntouched() throws Exception {
        com.checkba.config.AiReasoningProperties reasoning = new com.checkba.config.AiReasoningProperties();
        reasoning.setModels(List.of("moonshotai/kimi-k3"));
        String effort = reasoning.effortFor("deepseek/deepseek-v4-flash");
        assertNull(effort);
        runWithEffort("deepseek/deepseek-v4-flash", effort);

        assertEquals(MAPPER.readTree(expectedPlainBody("deepseek/deepseek-v4-flash")), MAPPER.readTree(rawRequestBody));
        assertFalse(rawRequestBody.contains("\"reasoning\""), rawRequestBody);
    }

    @Test
    @DisplayName("名单内模型：只多出 reasoning.effort，其余字段一字不变，且仍是紧凑 JSON")
    void listedModelCarriesReasoningEffort() throws Exception {
        com.checkba.config.AiReasoningProperties reasoning = new com.checkba.config.AiReasoningProperties();
        reasoning.setModels(List.of("moonshotai/kimi-k3"));
        String effort = reasoning.effortFor("moonshotai/kimi-k3");
        assertEquals("medium", effort, "默认档位是 medium");
        runWithEffort("moonshotai/kimi-k3", effort);

        com.fasterxml.jackson.databind.node.ObjectNode actual =
                (com.fasterxml.jackson.databind.node.ObjectNode) MAPPER.readTree(rawRequestBody);
        assertEquals("medium", actual.path("reasoning").path("effort").asText(), rawRequestBody);
        assertEquals(1, actual.path("reasoning").size(), "reasoning 里只许有 effort：" + rawRequestBody);
        actual.remove("reasoning");
        assertEquals(MAPPER.readTree(expectedPlainBody("moonshotai/kimi-k3")), actual);
        assertFalse(rawRequestBody.contains("\n"), "注入之后仍然是紧凑 JSON");
    }

    @Test
    @DisplayName("供应商路由开：只多出 provider 对象（sort/quantizations/allow_fallbacks），其余字段一字不变")
    void providerRoutingOnAddsOnlyTheProviderObject() throws Exception {
        serveStream(TRIVIAL_STREAM);
        OpenRouterStreamingChatModel.ProviderRouting routing = new OpenRouterStreamingChatModel.ProviderRouting(
                "latency", List.of("fp8", "bf16", "unknown"), true, 30);
        OpenRouterStreamingChatModel model = new OpenRouterStreamingChatModel(
                "sk-test", baseUrl(), "moonshotai/kimi-k3", Duration.ofSeconds(5), 32, null, routing);
        Collector c = new Collector();
        model.generate(MESSAGES, c);
        c.await();
        assertNull(c.error.get());

        com.fasterxml.jackson.databind.node.ObjectNode actual =
                (com.fasterxml.jackson.databind.node.ObjectNode) MAPPER.readTree(rawRequestBody);
        JsonNode p = actual.path("provider");
        assertEquals("latency", p.path("sort").asText(), rawRequestBody);
        assertEquals(MAPPER.readTree("[\"fp8\",\"bf16\",\"unknown\"]"), p.path("quantizations"));
        assertTrue(p.path("allow_fallbacks").asBoolean(false));
        assertFalse(p.has("ignore"), "首发请求不许带 ignore");
        actual.remove("provider");
        assertEquals(MAPPER.readTree(expectedPlainBody("moonshotai/kimi-k3")), actual);
    }

    @Test
    @DisplayName("供应商路由关（null）：请求体不带 provider 字段，与改造前逐字段一致")
    void providerRoutingOffLeavesBodyUntouched() throws Exception {
        runWithEffort("moonshotai/kimi-k3", null);
        assertEquals(MAPPER.readTree(expectedPlainBody("moonshotai/kimi-k3")), MAPPER.readTree(rawRequestBody));
        assertFalse(rawRequestBody.contains("\"provider\""), rawRequestBody);
    }

    @Test
    @DisplayName("零留存：请求体带 provider.zdr=true；只要零留存时不带排序；换家重发保留 zdr")
    void zdrIsWrittenAndSurvivesRequeue() throws Exception {
        JsonNode only = MAPPER.readTree(OpenRouterStreamingChatModel.withProviderRouting("{\"model\":\"m\"}",
                OpenRouterStreamingChatModel.ProviderRouting.zdrOnly()));
        assertEquals(MAPPER.readTree("{\"allow_fallbacks\":true,\"zdr\":true}"), only.path("provider"));
        JsonNode off = MAPPER.readTree(OpenRouterStreamingChatModel.withProviderRouting("{\"model\":\"m\"}",
                new OpenRouterStreamingChatModel.ProviderRouting("latency", List.of(), true, 30)));
        assertFalse(off.path("provider").has("zdr"), "没开零留存的路由请求体与改动前一致");

        JsonNode requeued = MAPPER.readTree(OpenRouterStreamingChatModel.withProviderRequeue(
                MAPPER.writeValueAsString(only), "DeepInfra", null));
        assertTrue(requeued.path("provider").path("zdr").asBoolean());
        assertEquals("DeepInfra", requeued.path("provider").path("ignore").path(0).asText());
        JsonNode swapped = MAPPER.readTree(OpenRouterStreamingChatModel.withProviderRequeue(
                MAPPER.writeValueAsString(only), null, null));
        assertTrue(swapped.path("provider").path("zdr").asBoolean(), "不知道供应商时换排序也保留 zdr");
    }

    @Test
    @DisplayName("优先供应商：只带 provider.order + allow_fallbacks，不带 zdr；换家时 ignore 与 order 并存")
    void preferredProvidersAreOrderWithFallbacksAndNoZdr() throws Exception {
        JsonNode body = MAPPER.readTree(OpenRouterStreamingChatModel.withProviderRouting("{\"model\":\"m\"}",
                OpenRouterStreamingChatModel.ProviderRouting.privacyOnly(false, List.of("wafer"))));
        assertEquals(MAPPER.readTree("{\"order\":[\"wafer\"],\"allow_fallbacks\":true}"), body.path("provider"));
        assertNull(OpenRouterStreamingChatModel.ProviderRouting.privacyOnly(false, List.of()), "都没有就不带 provider");
        JsonNode requeued = MAPPER.readTree(OpenRouterStreamingChatModel.withProviderRequeue(
                MAPPER.writeValueAsString(body), "Wafer", null));
        assertEquals("wafer", requeued.path("provider").path("order").path(0).asText());
        assertEquals("Wafer", requeued.path("provider").path("ignore").path(0).asText());
    }

    private static final String USAGE_STREAM =
            "data: {\"id\":\"gen-1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,"
                    + "\"delta\":{\"role\":\"assistant\",\"content\":\"标题\"},\"finish_reason\":null}]}\n\n"
                    + "data: {\"id\":\"gen-1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,"
                    + "\"delta\":{\"content\":\"一\"},\"finish_reason\":\"stop\"}],"
                    + "\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":3,\"total_tokens\":15}}\n\n"
                    + "data: [DONE]\n\n";

    private StreamBackedChatModel backgroundModel(Duration timeout, Integer maxTokens) {
        return new StreamBackedChatModel(new OpenRouterStreamingChatModel("sk-or-test", baseUrl(),
                "deepseek/deepseek-v4-flash", timeout, 32, null,
                OpenRouterStreamingChatModel.ProviderRouting.zdrOnly()), timeout, maxTokens);
    }

    @Test
    @DisplayName("后台非流式调用走自有传输：请求体带 provider.zdr 与输出上限，收齐成一条回复与用量")
    void streamBackedBackgroundCallSendsZdrAndReturnsTheWholeReply() throws Exception {
        serveStream(USAGE_STREAM);
        Response<AiMessage> response = backgroundModel(Duration.ofSeconds(5), 64)
                .generate(List.of(UserMessage.from("给这段对话起个标题")));
        assertEquals("标题一", response.content().text());
        assertEquals(12, response.tokenUsage().inputTokenCount());
        assertEquals(3, response.tokenUsage().outputTokenCount());
        JsonNode sent = MAPPER.readTree(rawRequestBody);
        assertEquals(MAPPER.readTree("{\"allow_fallbacks\":true,\"zdr\":true}"), sent.path("provider"));
        assertEquals(64, sent.path("max_tokens").asInt());
        assertTrue(sent.path("stream").asBoolean());
    }

    @Test
    @DisplayName("后台非流式调用：上游报错抛异常；超时掐断请求并抛异常，不无限等")
    void streamBackedBackgroundCallFailsLoudlyOnErrorAndTimeout() {
        server.createContext("/api/v1/chat/completions", ex -> {
            ex.getRequestBody().readAllBytes();
            byte[] b = "{\"error\":{\"message\":\"No endpoints found matching your data policy\",\"code\":404}}"
                    .getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(404, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(OpenRouterStreamingChatModel.class);
        var logs = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        logs.start(); logger.addAppender(logs);
        try {
            assertThrows(RuntimeException.class, () -> backgroundModel(Duration.ofSeconds(5), null)
                    .generate(List.of(UserMessage.from("secret prompt"))));
        } finally { logger.detachAppender(logs); logs.stop(); }
        // 零留存拒绝每次记一行，只记模型（#2274 复审 S-c）
        var refusals = logs.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .filter(m -> m.contains("Zero-data-retention refusal")).toList();
        assertEquals(1, refusals.size(), logs.list.toString());
        assertTrue(refusals.get(0).contains("model="), refusals.get(0));
        assertFalse(refusals.get(0).contains("secret"), refusals.get(0));

        server.removeContext("/api/v1/chat/completions");
        CountDownLatch release = new CountDownLatch(1);
        server.createContext("/api/v1/chat/completions", ex -> {
            ex.getRequestBody().readAllBytes();
            try { release.await(20, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            ex.close();
        });
        long started = System.nanoTime();
        try {
            assertThrows(RuntimeException.class, () -> backgroundModel(Duration.ofSeconds(1), null)
                    .generate(List.of(UserMessage.from("hi"))));
            assertTrue(Duration.ofNanos(System.nanoTime() - started).toSeconds() < 6, "超时要按预算返回");
        } finally {
            release.countDown();
        }
    }

    /** 依次按脚本应答：0 = 收到请求后直接断线；200 = 正常流；其余 = 该状态码。收下每次的请求体。 */
    private List<String> serveScript(int... steps) {
        List<String> bodies = new java.util.concurrent.CopyOnWriteArrayList<>();
        server.createContext("/api/v1/chat/completions", ex -> {
            int step = steps[Math.min(bodies.size(), steps.length - 1)];
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            if (step == 0) {
                // 出了半截正文再断：chunked 没有收尾块
                ex.sendResponseHeaders(200, 0);
                ex.getResponseBody().write(USAGE_STREAM.substring(0, USAGE_STREAM.indexOf("\n\n") + 2).getBytes(StandardCharsets.UTF_8));
                ex.getResponseBody().flush();
                throw new java.io.IOException("drop the connection");
            }
            byte[] b = (step == 200 ? USAGE_STREAM : step == 404
                    ? "{\"error\":{\"message\":\"No endpoints found matching your data policy\",\"code\":404}}"
                    : "{\"error\":{\"message\":\"scripted\",\"code\":" + step + "}}").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(step, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });
        return bodies;
    }

    private Response<AiMessage> backgroundCallWithRetry() {
        return new StreamBackedChatModel(new OpenRouterStreamingChatModel("sk-or-test", baseUrl(),
                "deepseek/deepseek-v4-flash", Duration.ofSeconds(5), 32, null,
                OpenRouterStreamingChatModel.ProviderRouting.zdrOnly()), Duration.ofSeconds(5), null, 3)
                .generate(List.of(UserMessage.from("抽取实体")));
    }

    @Test
    @DisplayName("dev-board#2319：断线与 5xx 后重发，回复完整不掺半截；每次重发都仍只许零留存端点")
    void backgroundCallRetriesDropsAndServerErrorsStillZeroRetention() throws Exception {
        List<String> bodies = serveScript(0, 500, 200);
        assertEquals("标题一", backgroundCallWithRetry().content().text());
        assertEquals(3, bodies.size());
        for (String body : bodies) {
            assertEquals(MAPPER.readTree("{\"allow_fallbacks\":true,\"zdr\":true}"), MAPPER.readTree(body).path("provider"));
            assertEquals("deepseek/deepseek-v4-flash", MAPPER.readTree(body).path("model").asText());
        }
    }

    @Test
    @DisplayName("dev-board#3198：502 表示可能已经处理过，只发一次")
    void backgroundCallDoesNotAskAgainAfterALostAnswer() {
        List<String> bodies = serveScript(502, 200);
        assertThrows(RuntimeException.class, this::backgroundCallWithRetry);
        assertEquals(1, bodies.size());
    }

    @Test
    @DisplayName("dev-board#2319：一直断线时共发 3 次，然后报错")
    void backgroundCallGivesUpAfterThreeAttempts() {
        List<String> bodies = serveScript(0);
        assertThrows(RuntimeException.class, this::backgroundCallWithRetry);
        assertEquals(3, bodies.size());
    }

    @Test
    @DisplayName("dev-board#2319：4xx（含限流、额度）与零留存拒绝不重发")
    void backgroundCallDoesNotRetryClientErrorsOrZeroRetentionRefusals() {
        for (int status : new int[]{400, 401, 402, 403, 404, 429}) {
            List<String> bodies = serveScript(status, 200);
            assertThrows(RuntimeException.class, this::backgroundCallWithRetry, "HTTP " + status);
            assertEquals(1, bodies.size(), "HTTP " + status);
            server.removeContext("/api/v1/chat/completions");
        }
    }

    @Test
    @DisplayName("换家重发的请求体：知道供应商就 ignore 它，不知道就换一档排序")
    void requeueBodyIgnoresKnownProviderOrSwapsSort() throws Exception {
        String base = OpenRouterStreamingChatModel.withProviderRouting("{\"model\":\"m\"}",
                new OpenRouterStreamingChatModel.ProviderRouting("latency", List.of("fp8"), true, 30));
        JsonNode known = MAPPER.readTree(OpenRouterStreamingChatModel.withProviderRequeue(base, "Moonshot AI", "latency"));
        assertEquals("Moonshot AI", known.path("provider").path("ignore").path(0).asText());
        assertEquals("latency", known.path("provider").path("sort").asText(), "ignore 那一档不改排序");
        assertEquals("fp8", known.path("provider").path("quantizations").path(0).asText(), "量化过滤原样保留");

        JsonNode unknown = MAPPER.readTree(OpenRouterStreamingChatModel.withProviderRequeue(base, null, "latency"));
        assertEquals("throughput", unknown.path("provider").path("sort").asText());
        assertFalse(unknown.path("provider").has("ignore"));
        JsonNode back = MAPPER.readTree(OpenRouterStreamingChatModel.withProviderRequeue(base, "  ", "throughput"));
        assertEquals("latency", back.path("provider").path("sort").asText());
    }

    @Test
    @DisplayName("名单为空或档位写错：一律不注入")
    void emptyListOrInvalidEffortInjectsNothing() {
        com.checkba.config.AiReasoningProperties reasoning = new com.checkba.config.AiReasoningProperties();
        assertNull(reasoning.effortFor("moonshotai/kimi-k3"), "空名单 = 不注入");
        reasoning.setModels(List.of("MoonshotAI/Kimi-K3"));
        assertEquals("medium", reasoning.effortFor("moonshotai/kimi-k3"), "精确匹配但忽略大小写");
        assertNull(reasoning.effortFor("moonshotai/kimi-k3:beta"), "不做前缀匹配");
        reasoning.setEffortDefault("turbo");
        assertNull(reasoning.effortFor("moonshotai/kimi-k3"), "非法档位不注入，免得换回一个 400");
        reasoning.setEffortDefault(" LOW ");
        assertEquals("low", reasoning.effortFor("moonshotai/kimi-k3"));
    }

    @Test
    @DisplayName("分片顶层的 provider 只回调一次，且排在首个内容回调之前（TTFT 日志要带上它）")
    void upstreamProviderIsReportedOnceBeforeContent() throws Exception {
        serveStream("data: {\"id\":\"g\",\"provider\":\"Moonshot AI\",\"object\":\"chat.completion.chunk\","
                + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"\",\"reasoning\":\"想\"}}]}\n\n"
                + "data: {\"id\":\"g\",\"provider\":\"Moonshot AI\",\"object\":\"chat.completion.chunk\","
                + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n");
        List<String> order = new java.util.concurrent.CopyOnWriteArrayList<>();
        CountDownLatch settled = new CountDownLatch(1);
        ReasoningStreamingHandler h = new ReasoningStreamingHandler() {
            @Override public void onProvider(String p) { order.add("provider:" + p); }
            @Override public void onReasoning(String r) { order.add("reasoning"); }
            @Override public void onNext(String t) { if (!t.isEmpty()) order.add("token"); }
            @Override public void onComplete(Response<AiMessage> r) { settled.countDown(); }
            @Override public void onError(Throwable t) { order.add("error"); settled.countDown(); }
        };
        new OpenRouterStreamingChatModel("sk-test", baseUrl(), "moonshotai/kimi-k3", Duration.ofSeconds(5))
                .generate(MESSAGES, h);
        assertTrue(settled.await(10, TimeUnit.SECONDS));
        assertEquals(List.of("provider:Moonshot AI", "reasoning", "token"), order);
    }

    @Test
    @DisplayName("usage 里的缓存命中/写入 token 数被读出来（openai4j 的 Usage 丢掉了这两个字段）")
    void cachedTokensAreParsedFromUsage() throws Exception {
        serveStream("data: {\"id\":\"g\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,"
                + "\"delta\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: {\"id\":\"g\",\"choices\":[],\"usage\":{\"prompt_tokens\":10339,"
                + "\"completion_tokens\":60,\"total_tokens\":10399,"
                + "\"prompt_tokens_details\":{\"cached_tokens\":10318,\"cache_write_tokens\":21}}}\n\n"
                + "data: [DONE]\n\n");
        OpenRouterStreamingChatModel model =
                new OpenRouterStreamingChatModel("sk-test", baseUrl(), "anthropic/claude-sonnet-5", Duration.ofSeconds(5));
        Collector c = new Collector();
        model.generate(MESSAGES, c);
        c.await();

        assertNull(c.error.get(), () -> "不该出错：" + c.error.get());
        assertEquals(1, c.cacheCallbacks, "带 usage 的 chunk 只有一个，回调也只该有一次");
        assertEquals(10339, c.promptTokens);
        assertEquals(10318, c.cachedTokens);
        assertEquals(21, c.cacheWriteTokens);
        // 既有的 TokenUsage 通道不受影响
        Response<AiMessage> r = c.done.get();
        assertNotNull(r.tokenUsage());
        assertEquals(10339, r.tokenUsage().inputTokenCount());
    }

    @Test
    @DisplayName("Anthropic 原生字段名（cache_read_input_tokens）也认")
    void anthropicNativeUsageFieldNamesAreAccepted() throws Exception {
        serveStream("data: {\"id\":\"g\",\"choices\":[],\"usage\":{\"prompt_tokens\":2000,"
                + "\"completion_tokens\":10,\"total_tokens\":2010,"
                + "\"cache_read_input_tokens\":1800,\"cache_creation_input_tokens\":200}}\n\n"
                + "data: [DONE]\n\n");
        OpenRouterStreamingChatModel model =
                new OpenRouterStreamingChatModel("sk-test", baseUrl(), "anthropic/claude-sonnet-5", Duration.ofSeconds(5));
        Collector c = new Collector();
        model.generate(MESSAGES, c);
        c.await();

        assertEquals(1800, c.cachedTokens);
        assertEquals(200, c.cacheWriteTokens);
    }

    @Test
    @DisplayName("没有缓存字段时不回调——免得日志里全是 cached=0 的噪音")
    void noCacheFieldsMeansNoCallback() throws Exception {
        serveStream("data: {\"id\":\"g\",\"choices\":[],\"usage\":{\"prompt_tokens\":10,"
                + "\"completion_tokens\":5,\"total_tokens\":15}}\n\n"
                + "data: [DONE]\n\n");
        OpenRouterStreamingChatModel model =
                new OpenRouterStreamingChatModel("sk-test", baseUrl(), "deepseek/deepseek-v4-flash", Duration.ofSeconds(5));
        Collector c = new Collector();
        model.generate(MESSAGES, c);
        c.await();
        assertEquals(0, c.cacheCallbacks);
    }

    @Test
    @DisplayName("后台一次性调用（StreamBackedChatModel）不打 cache_control：只写不读的缓存是 1.25 倍白花（#2274 评审 S3）")
    void oneShotBackgroundCallCarriesNoCacheMarker() throws Exception {
        serveStream(TRIVIAL_STREAM);
        OpenRouterStreamingChatModel delegate =
                new OpenRouterStreamingChatModel("sk-test", baseUrl(), "anthropic/claude-sonnet-5.5", Duration.ofSeconds(5));
        new StreamBackedChatModel(delegate, Duration.ofSeconds(5), null).generate(MESSAGES);
        assertFalse(rawRequestBody.contains("cache_control"), rawRequestBody);
        assertEquals("你是一名律师助理。\n<file>合同正文……</file>",
                MAPPER.readTree(rawRequestBody).path("messages").path(0).path("content").asText(), "system 原样是字符串");
    }

    // ---------------- rolling markers on the conversation, session id (dev-board#2989) ----------------

    private static int markers(String body) { return body.split("\"cache_control\"", -1).length - 1; }

    private OpenRouterStreamingChatModel sessionModel(String modelId, boolean openRouter) {
        return new OpenRouterStreamingChatModel("sk-test", baseUrl(), modelId, Duration.ofSeconds(5), 8, null,
                openRouter ? new OpenRouterStreamingChatModel.ProviderRouting(null, List.of(), true, 0, true, List.of()) : null);
    }

    @Test
    @DisplayName("要求先查资料的轮次：Claude 不点名工具（思考时会被拒绝，换来换去也会让缓存失效），none 照旧；别家不变")
    void claudeIsNeverForcedToANamedTool() throws Exception {
        serveStream(TRIVIAL_STREAM);
        var tool = dev.langchain4j.agent.tool.ToolSpecification.builder().name("law_search").description("d").build();
        for (String[] want : new String[][]{{"anthropic/claude-opus-5.5", "law_search", ""}, {"anthropic/claude-opus-5.5", "none", "none"}}) {
            Collector c = new Collector();
            sessionModel(want[0], true).consultRound(MESSAGES, List.of(tool), want[1], c);
            c.await();
            assertEquals(want[2], MAPPER.readTree(rawRequestBody).path("tool_choice").asText(), "not sent = auto: " + rawRequestBody);
        }
        Collector c = new Collector();
        sessionModel("deepseek/deepseek-v4-pro", true).consultRound(MESSAGES, List.of(tool), "law_search", c);
        c.await();
        assertEquals("law_search", MAPPER.readTree(rawRequestBody).path("tool_choice").path("function").path("name").asText(), rawRequestBody);
    }

    @Test
    @DisplayName("Claude：最后三条有正文的消息各打一个断点；空正文跳过；加上 system 正好是 Anthropic 的 4 个上限")
    void claudeMarksTheLastThreeMessagesWithText() throws Exception {
        String body = "{\"model\":\"m\",\"messages\":[{\"role\":\"system\",\"content\":\"s\"},{\"role\":\"user\",\"content\":\"zero\"},{\"role\":\"user\",\"content\":\"one\"},"
                + "{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[]},{\"role\":\"tool\",\"tool_call_id\":\"t1\",\"content\":\"two\"},"
                + "{\"role\":\"assistant\",\"content\":\"  \"},"
                + "{\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"three\"},{\"type\":\"image_url\",\"image_url\":{\"url\":\"data:x\"}}]}]}";
        String out = OpenRouterStreamingChatModel.markHistoryForCaching(body, Integer.MAX_VALUE);
        JsonNode m = MAPPER.readTree(out).path("messages");
        assertEquals(3, markers(out), out);
        assertEquals("s", m.path(0).path("content").asText(), "system is marked elsewhere");
        assertEquals("zero", m.path(1).path("content").asText(), "only the last three");
        assertEquals("one", m.path(2).path("content").path(0).path("text").asText());
        assertTrue(m.path(3).path("content").isNull(), "a message without text is left alone");
        assertEquals("two", m.path(4).path("content").path(0).path("text").asText());
        assertEquals("t1", m.path(4).path("tool_call_id").asText());
        assertEquals("ephemeral", m.path(4).path("content").path(0).path("cache_control").path("type").asText());
        assertEquals("  ", m.path(5).path("content").asText(), "blank text cannot carry a marker");
        assertEquals("ephemeral", m.path(6).path("content").path(0).path("cache_control").path("type").asText());
        assertTrue(m.path(6).path("content").path(1).path("cache_control").isMissingNode(), out);
    }

    @Test
    @DisplayName("整个请求：Claude 带滚动断点；别家模型的历史消息还是普通字符串，没有断点")
    void onlyClaudeRequestsCarryRollingMarkers() throws Exception {
        List<ChatMessage> talk = List.of(SystemMessage.from(STABLE), UserMessage.from("q1"),
                dev.langchain4j.data.message.AiMessage.from("a1"), UserMessage.from("q2"));
        serveStream(TRIVIAL_STREAM);
        for (String id : List.of("anthropic/claude-opus-5.5", "deepseek/deepseek-v4-pro", "moonshotai/kimi-k3")) {
            Collector c = new Collector();
            new OpenRouterStreamingChatModel("sk-test", baseUrl(), id, Duration.ofSeconds(5)).generate(talk, c);
            c.await();
            JsonNode m = MAPPER.readTree(rawRequestBody).path("messages");
            if (id.startsWith("anthropic/")) {
                assertEquals(4, markers(rawRequestBody), "Anthropic allows four: " + rawRequestBody);
                assertEquals("q1", m.path(1).path("content").path(0).path("text").asText());
                assertEquals("a1", m.path(2).path("content").path(0).path("text").asText());
                assertEquals("q2", m.path(3).path("content").path(0).path("text").asText());
            } else {
                assertEquals("q1", m.path(1).path("content").asText(), id);
                assertEquals("a1", m.path(2).path("content").asText(), id);
                assertEquals("q2", m.path(3).path("content").asText(), id);
            }
        }
    }

    @Test
    @DisplayName("只陪这一次请求的提示不占断点：三条都在时，断点仍落在下一次还会原样再发的消息上，总数不超过四个")
    void markersStayBeforeNotesThatAreGoneInTheNextRequest() throws Exception {
        var guard = new AgentOrchestrator.RunGuard("c", "r", 1);
        guard.standingNote = UserMessage.from("standing note");
        guard.standingSchedule = UserMessage.from("schedule");
        guard.dateFilesNote = UserMessage.from("date files");
        List<ChatMessage> first = List.of(SystemMessage.from(STABLE), UserMessage.from("q1"),
                dev.langchain4j.data.message.AiMessage.from("a1"), UserMessage.from("q2"),
                guard.standingNote, guard.standingSchedule, guard.dateFilesNote);
        assertEquals(4, AgentOrchestrator.lastingMessages(guard, first));
        serveStream(TRIVIAL_STREAM);
        Collector c = new Collector() { @Override public int lastingMessages() { return AgentOrchestrator.lastingMessages(guard, first); } };
        new OpenRouterStreamingChatModel("sk-test", baseUrl(), "anthropic/claude-opus-5.5", Duration.ofSeconds(5)).generate(first, c);
        c.await();
        assertEquals(4, markers(rawRequestBody), rawRequestBody);
        JsonNode m = MAPPER.readTree(rawRequestBody).path("messages");
        for (int i = 1; i <= 3; i++) assertTrue(m.path(i).path("content").isArray(), "marked: " + i);
        for (int i = 4; i <= 6; i++) assertTrue(m.path(i).path("content").isTextual(), "no marker on a note: " + i);

        // later rounds: the standing note is gone, the schedule stays for the turn, the date note is new each time
        guard.standingNote = null;
        List<ChatMessage> later = List.of(SystemMessage.from(STABLE), UserMessage.from("q2"), guard.standingSchedule,
                dev.langchain4j.data.message.AiMessage.from("a2"), guard.dateFilesNote);
        assertEquals(4, AgentOrchestrator.lastingMessages(guard, later));
        guard.dateFilesNote = null;
        assertEquals(5, AgentOrchestrator.lastingMessages(guard, later), "no notes: everything counts");
    }

    @Test
    @DisplayName("会话编号：随机、同一对话不变、不含对话编号；没有对话就没有编号")
    void theSessionIdIsRandomAndStablePerConversation() {
        String conversation = "conv-" + java.util.UUID.randomUUID();
        String id = PromptCacheSessions.of(conversation);
        assertEquals(id, PromptCacheSessions.of(conversation));
        assertNotEquals(id, PromptCacheSessions.of(conversation + "x"));
        assertEquals(4, java.util.UUID.fromString(id).version(), "random, not derived from a name");
        assertFalse(id.contains(conversation));
        assertNull(PromptCacheSessions.of(null));
    }

    @Test
    @DisplayName("session_id 只随 Claude、只发给 OpenRouter；别家模型、别的地址都不带")
    void theSessionIdGoesOnlyWithClaudeToOpenRouter() throws Exception {
        serveStream(TRIVIAL_STREAM);
        for (boolean openRouter : new boolean[]{true, false}) {
            for (String modelId : List.of("anthropic/claude-opus-5.5", "deepseek/deepseek-v4-pro")) {
                Collector c = new Collector() { @Override public String promptSession() { return "random-1"; } };
                sessionModel(modelId, openRouter).generate(MESSAGES, c);
                c.await();
                assertEquals(openRouter && modelId.startsWith("anthropic/") ? "random-1" : "",
                        MAPPER.readTree(rawRequestBody).path("session_id").asText(), modelId + " " + openRouter);
            }
        }
    }
}
