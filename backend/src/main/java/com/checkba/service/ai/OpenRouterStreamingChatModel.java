// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.util.LogSafe;
import com.checkba.util.ProductIdentity;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.ai4j.openai4j.Json;
import dev.ai4j.openai4j.OpenAiHttpException;
import dev.ai4j.openai4j.chat.ChatCompletionChoice;
import dev.ai4j.openai4j.chat.ChatCompletionRequest;
import dev.ai4j.openai4j.chat.ChatCompletionResponse;
import dev.ai4j.openai4j.chat.Delta;
import dev.ai4j.openai4j.shared.StreamOptions;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.StreamingChatLanguageModel;
import dev.langchain4j.model.openai.InternalOpenAiHelper;
import dev.langchain4j.model.openai.OpenAiStreamingResponseBuilder;
import dev.langchain4j.model.output.TokenUsage;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.BufferedSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * OpenAI 兼容流式通道（OpenRouter BYOK / 平台通道，两者都打 OpenRouter）的自有实现。
 *
 * <p><b>为什么不再用 langchain4j 0.36 的 {@code OpenAiStreamingChatModel}</b>（dev-board#364）：
 * <ol>
 *   <li>思考型模型的 {@code delta.reasoning} 在 openai4j 0.23 的 {@code Delta} 里没有对应字段，
 *       反序列化那一刻就丢了，链路上游没有任何钩子能拿到它。要给用户实时看到思考过程、
 *       要让看门狗知道模型还活着，只能自己读这条流。</li>
 *   <li>它的 okhttp-sse 解析器会静默吞掉 SSE 注释行，而 OpenRouter 恰恰用
 *       {@code : OPENROUTER PROCESSING} 注释在模型静默期间保活——这是「上游还在跑」的唯一信号。</li>
 *   <li>它的传输层错误处理有一条 NPE 路径（{@code logResponses=true} 时
 *       {@code ResponseLoggingInterceptor.log(null response)}），历史上靠关掉日志开关绕过；
 *       自己持有 HTTP 层之后这条地雷自然消失。</li>
 * </ol>
 *
 * <p><b>刻意复用、不重写的部分</b>：消息与工具定义到 OpenAI 报文的转换
 * （{@link InternalOpenAiHelper#toOpenAiMessages} / {@link InternalOpenAiHelper#toTools}，
 * 含 ImageContent 多模态编组）、请求体序列化（openai4j 的 {@link Json}，snake_case + NON_NULL）、
 * 流式片段到 {@code Response<AiMessage>} 的组装（{@link OpenAiStreamingResponseBuilder}，
 * 含 tool_calls 按 index 拼接、usage、finish_reason）。这些是协议细节最多、最容易写错的地方，
 * 本类只负责 HTTP + SSE 行协议 + 把 reasoning/注释行多转发两条通道。
 *
 * <p>与 langchain4j 原实现保持一致的请求参数：{@code stream=true}、
 * {@code stream_options.include_usage=true}、{@code temperature=0.7}（0.36 的默认值）。
 * 错误语义也对齐：非 2xx 抛 {@link OpenAiHttpException}（{@code LlmErrorClassifier} 按状态码分类），
 * 连接失败等 IOException 原样回调 {@code onError}。
 *
 * <p>logRequests/logResponses 这类请求体物化的坑在本类不存在：请求体在本进程里走一遍
 * {@link #compact} 去掉缩进就直接发出（从不写进日志），响应按行消费不落整段字符串。
 */
public final class OpenRouterStreamingChatModel implements CancellableStreamingChatModel {

    private static final Logger log = LoggerFactory.getLogger(OpenRouterStreamingChatModel.class);
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    /** langchain4j 0.36 OpenAiStreamingChatModel 的默认温度，保持行为不变。 */
    private static final double DEFAULT_TEMPERATURE = 0.7;
    /** 只用于读 reasoning 与 error 两个 openai4j 不认识的字段；DTO 本身仍交给 openai4j 的注解解析。 */
    private static final ObjectMapper LENIENT = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    /** openai4j {@link dev.ai4j.openai4j.chat.Role} 允许的枚举小写值（仅 ownAccount 路径归一化用）。 */
    private static final java.util.Set<String> VALID_OPENAI_ROLES = java.util.Set.of(
            "system", "user", "assistant", "tool", "function");
    /**
     * 请求体的紧凑序列化器（dev-board#812 K32 ⑧）。
     *
     * <p><b>必须与 openai4j 的 {@code Json.OBJECT_MAPPER} 配置一致、只差缩进</b>：
     * 那个是 {@code new ObjectMapper().enable(INDENT_OUTPUT)}（字节码实证），
     * 所以这里就是一个不开缩进的默认 mapper。DTO 的命名与 NON_NULL 约定都在它们自己的
     * 注解上，不受 mapper 影响。改动它等于改变发出去的报文，先看 compactJson 的 javadoc。
     */
    private static final ObjectMapper COMPACT = new ObjectMapper();

    private final OkHttpClient client;
    private final String endpoint;
    /** 直连 OpenRouter：流末尾的 usage.cost 是本次实扣（dev-board#2512）。测试可改。 */
    boolean providerCostChannel;
    private final String apiKey;
    private final String modelName;
    /** 本模型是否需要显式提示缓存断点，见 {@link #requiresExplicitPromptCache}。 */
    private final boolean explicitPromptCache;
    /** 本模型走不走「易变段拆成第二条 system 消息」那条路，见 {@link #splitsVolatileSystem}。 */
    private final boolean splitVolatile;
    /**
     * 一次性后台调用（{@link StreamBackedChatModel}）：不打缓存断点、不拆 system——同一段 system 不会再发第二次，
     * 断点只会让 Anthropic 按 1.25 倍收一笔没人读的缓存写入。报文与原来的 OpenAiChatModel 同形（摘掉分界标记）。
     */
    private volatile boolean oneShot;
    /** User's own AI account mode: disables platform billing tags and runs an optional final body rewriter. */
    private volatile boolean ownAccount;
    private volatile java.util.function.UnaryOperator<String> ownAccountRewriter;
    /**
     * Output cap sent when the caller sets none (the agent turn). Null = none (OpenRouter then reserves its fixed
     * per-request cap, 131072 for DeepSeek V4, against the balance before the request reaches a provider).
     */
    private volatile Integer defaultOutputCap;
    /** 思考强度；null = 请求体不带 reasoning 字段（dev-board#1061）。 */
    private final String reasoningEffort;
    /** 供应商路由偏好；null = 请求体不带 provider 字段（dev-board#1061）。 */
    private final ProviderRouting providerRouting;

    /** Empty/length-limited responses can still incur provider usage; null means unreported, never zero. */
    public static final class EmptyResponseException extends RuntimeException {
        private final TokenUsage tokenUsage;
        public EmptyResponseException(TokenUsage tokenUsage) {
            super("Stream ended without usable assistant content");
            this.tokenUsage = tokenUsage;
        }
        public TokenUsage tokenUsage() { return tokenUsage; }
    }

    /**
     * OkHttp 每个 host 的并发请求上限（{@code ai.model.open-router.max-requests-per-host}）。
     *
     * <p>不配就是 OkHttp 的默认值 <b>5</b>——而我们所有流量都打同一个 host，
     * 也就是说全进程同时最多 5 轮对话在途。桌面单用户感觉不到，云后端
     * （插件云后端 服务多个插件用户）会在第 6 个并发会话上开始排队：
     * 请求停在 {@code readyAsyncCalls} 里根本没发出去，用户看到的是「一直转圈、没有报错」，
     * 而看门狗的首字节 60s 还会先把它判成死流去重试/切模型，把排队进一步放大。
     *
     * <p>更要命的是这个槽位在<b>整轮工具执行期间</b>都被占着：工具执行与递归 runLoop
     * 都跑在 OkHttp 的回调线程里（{@code consume} 在 {@code onResponse} 的
     * try-with-resources 内），编辑器桥最长 180s、{@code dispatch_subtask} 630s、
     * AI PPT 十几分钟——一轮长任务就吃掉五分之一的全局并发。
     *
     * <p>默认 32。注意 OkHttp 还有一个全局 {@code maxRequests}（默认 64）没有改，
     * 它是外层上限——32 在它之下，两者不冲突。
     */
    static final int DEFAULT_MAX_REQUESTS_PER_HOST = 32;

    /**
     * 进程级共享的底层 HTTP 连接池与调度器（dev-board#1270 [S-3]）。
     *
     * <p>{@code ChatModelFactory.createWritingModel} 每次写作/续写请求都会新建非缓存的
     * {@link OpenRouterStreamingChatModel}，多租户下 {@code streamingModelCache} 也会按 LRU 淘汰；
     * 若每个实例各自 {@code new OkHttpClient.Builder()}，每次都会残留独立的
     * {@code ConnectionPool} 与 {@code Dispatcher} 线程池。通过 {@code SHARED_CLIENT.newBuilder()}
     * 派生实例，既共享底层连接池与调度器，又允许每个实例独立设置超时。
     */
    private static final OkHttpClient SHARED_CLIENT = createSharedClient();

    /**
     * 空闲连接回收时长（Q19）：必须短于上游的 keep-alive（生产 nginx keepalive_timeout 75s）。
     * OkHttp 默认 5 分钟——对端早已关掉的连接还留在池里，下一轮复用它写请求体就是
     * 「Broken pipe / Connection reset」，平台通道又不能在编排层重放（计费），用户第一句话就挂。
     */
    static final long IDLE_CONNECTION_EVICT_SECONDS = 30;

    /**
     * 模型流式请求的分发线程用守护线程（复审 S1-A）：OkHttp 默认的分发线程不是守护线程、空闲 60 秒才退，
     * 退出前一分钟内有过任何一次模型调用（对话或交办），进程就要等它，桌面壳 45 秒后只好强杀。
     * 池子的语义与 OkHttp 默认一致：不限线程数、空闲 60 秒回收、SynchronousQueue 直接交接。
     */
    static java.util.concurrent.ExecutorService daemonDispatcherExecutor() {
        java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
        return new java.util.concurrent.ThreadPoolExecutor(0, Integer.MAX_VALUE, 60, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.SynchronousQueue<>(), r -> {
                    Thread t = new Thread(r, "OkHttp Dispatcher (model) " + n.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                });
    }

    /** 测试用：共享客户端的分发线程池。 */
    static java.util.concurrent.ExecutorService sharedDispatcherExecutor() {
        return SHARED_CLIENT.dispatcher().executorService();
    }

    private static OkHttpClient createSharedClient() {
        okhttp3.Dispatcher dispatcher = new okhttp3.Dispatcher(daemonDispatcherExecutor());
        dispatcher.setMaxRequestsPerHost(DEFAULT_MAX_REQUESTS_PER_HOST);
        return new OkHttpClient.Builder()
                .dispatcher(dispatcher)
                .connectionPool(new okhttp3.ConnectionPool(5, IDLE_CONNECTION_EVICT_SECONDS, java.util.concurrent.TimeUnit.SECONDS))
                .build();
    }

    /**
     * 连接层失败（Q19）：请求还没拿到任何响应、错误出在连接本身（对端已关的复用连接、写请求体时
     * 断管、连接被重置、流在开头就断）。超时不算——那可能是对端已经在处理。
     */
    static boolean isConnectionLevelFailure(IOException e) {
        if (e instanceof java.net.SocketTimeoutException || e instanceof java.io.InterruptedIOException
                && !(e instanceof java.net.SocketException)) {
            return false;
        }
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof java.net.SocketException || t instanceof java.io.EOFException
                    || t instanceof okhttp3.internal.http2.StreamResetException
                    || t instanceof okhttp3.internal.http2.ConnectionShutdownException) {
                return true;
            }
            String m = t.getMessage();
            if (m != null && (m.contains("unexpected end of stream") || m.contains("Broken pipe")
                    || m.contains("Connection reset"))) {
                return true;
            }
        }
        return false;
    }

    public OpenRouterStreamingChatModel(String apiKey, String baseUrl, String modelName, Duration timeout) {
        this(apiKey, baseUrl, modelName, timeout, DEFAULT_MAX_REQUESTS_PER_HOST);
    }

    public OpenRouterStreamingChatModel(String apiKey, String baseUrl, String modelName, Duration timeout,
                                        int maxRequestsPerHost) {
        this(apiKey, baseUrl, modelName, timeout, maxRequestsPerHost, null);
    }

    /**
     * @param reasoningEffort 思考强度（dev-board#1061），非 null 时请求体带
     *        {@code "reasoning":{"effort":...}}；null = 不带（供应商默认）。由
     *        {@link com.checkba.config.AiReasoningProperties#effortFor} 按模型白名单给出。
     */
    public OpenRouterStreamingChatModel(String apiKey, String baseUrl, String modelName, Duration timeout,
                                        int maxRequestsPerHost, String reasoningEffort) {
        this(apiKey, baseUrl, modelName, timeout, maxRequestsPerHost, reasoningEffort, null);
    }

    /**
     * 供应商路由偏好（dev-board#1061）。非 null 时请求体带 OpenRouter 的 {@code "provider"} 对象，
     * 且 {@code requeueAfterSeconds > 0} 时启用「首字节前只收到保活就换一家重发一次」。
     *
     * @param sort              {@code latency} / {@code throughput} / {@code price}
     * @param quantizations     允许的量化档（OpenRouter 枚举值）；空 = 不限制
     * @param allowFallbacks    首选供应商失败时是否允许 OpenRouter 自己换家
     * @param requeueAfterSeconds 首字节前只收到保活多少秒后换家重发；0 = 不重发
     * @param zdr               只走零留存（ZDR）端点：请求体带 {@code provider.zdr=true}
     * @param order             先试的供应商（{@code provider.order}）；配合 allowFallbacks=true 是「优先、不保证」：
     *                          首选不可用时 OpenRouter 照常换到其它家。空 = 不带
     */
    public record ProviderRouting(String sort, List<String> quantizations, boolean allowFallbacks,
                                  int requeueAfterSeconds, boolean zdr, List<String> order,
                                  List<String> only, List<String> ignore, boolean denyDataCollection) {
        public ProviderRouting {
            order = order == null ? List.of() : List.copyOf(order);
            only = only == null ? List.of() : List.copyOf(only);
            ignore = ignore == null ? List.of() : List.copyOf(ignore);
        }

        public ProviderRouting(String sort, List<String> quantizations, boolean allowFallbacks,
                               int requeueAfterSeconds, boolean zdr, List<String> order) {
            this(sort, quantizations, allowFallbacks, requeueAfterSeconds, zdr, order, List.of(), List.of(), false);
        }

        /**
         * International platform policy (platform.intl): zero retention, no data collection, the model's allow-list
         * and the never-use list are hard filters. Sort/quantization/requeue from {@code base} are kept; the
         * preferred-provider order is dropped when an allow-list is set (it would point outside it).
         */
        public static ProviderRouting intl(ProviderRouting base, List<String> only, List<String> ignore) {
            List<String> allow = only == null ? List.of() : only;
            List<String> order = base == null || !allow.isEmpty() ? List.of() : base.order();
            return new ProviderRouting(base == null ? null : base.sort(),
                    base == null ? List.of() : base.quantizations(), base == null || base.allowFallbacks(),
                    base == null ? 0 : base.requeueAfterSeconds(), true, order, allow, ignore, true);
        }

        public ProviderRouting(String sort, List<String> quantizations, boolean allowFallbacks,
                               int requeueAfterSeconds, boolean zdr) {
            this(sort, quantizations, allowFallbacks, requeueAfterSeconds, zdr, List.of());
        }

        public ProviderRouting(String sort, List<String> quantizations, boolean allowFallbacks,
                               int requeueAfterSeconds) {
            this(sort, quantizations, allowFallbacks, requeueAfterSeconds, false);
        }

        /** 只要求零留存、不带其它路由偏好（名单外模型用）：请求体只多 {@code provider.zdr=true}。 */
        static ProviderRouting zdrOnly() {
            return new ProviderRouting(null, List.of(), true, 0, true);
        }

        /** 名单外模型只带隐私路由：强制零留存和/或优先供应商；都没有返回 null（请求体不变）。 */
        static ProviderRouting privacyOnly(boolean zdr, List<String> order) {
            if (!zdr && (order == null || order.isEmpty())) return null;
            return new ProviderRouting(null, List.of(), true, 0, zdr, order);
        }
    }

    public OpenRouterStreamingChatModel(String apiKey, String baseUrl, String modelName, Duration timeout,
                                        int maxRequestsPerHost, String reasoningEffort,
                                        ProviderRouting providerRouting) {
        this.reasoningEffort = apiKey != null && apiKey.startsWith("awdai_") || reasoningEffort == null || reasoningEffort.isBlank() ? null : reasoningEffort.trim();
        this.providerRouting = apiKey != null && apiKey.startsWith("awdai_") ? null : providerRouting;
        this.apiKey = apiKey;
        this.modelName = modelName;
        this.explicitPromptCache = !(apiKey != null && apiKey.startsWith("awdai_")) && requiresExplicitPromptCache(modelName);
        this.splitVolatile = !(apiKey != null && apiKey.startsWith("awdai_")) && splitsVolatileSystem(modelName);
        String base = baseUrl == null ? "" : baseUrl;
        this.providerCostChannel = reportsProviderCost(apiKey, baseUrl);
        this.endpoint = (base.endsWith("/") ? base.substring(0, base.length() - 1) : base) + "/chat/completions";
        Duration t = timeout == null ? Duration.ofSeconds(60) : timeout;
        // 四个超时同值，与 openai4j 0.23 的 OpenAiClient 口径一致：callTimeout 是整通墙钟上限，
        // readTimeout 靠 OpenRouter 的保活注释刷新，不会在模型静默思考时误触发
        int targetMaxPerHost = Math.max(1, maxRequestsPerHost);
        if (targetMaxPerHost != SHARED_CLIENT.dispatcher().getMaxRequestsPerHost()) {
            SHARED_CLIENT.dispatcher().setMaxRequestsPerHost(targetMaxPerHost);
        }
        this.client = SHARED_CLIENT.newBuilder()
                .callTimeout(t)
                .connectTimeout(t)
                .readTimeout(t)
                .writeTimeout(t)
                .build();
    }

    OkHttpClient httpClient() {
        return client;
    }

    @Override
    public String modelName() {
        return modelName;
    }

    /** 本实例注入的思考强度；null = 不注入（给工厂接线测试用）。 */
    String reasoningEffort() {
        return reasoningEffort;
    }

    /** 本实例的供应商路由偏好；null = 不注入（给工厂接线测试用）。 */
    ProviderRouting providerRouting() {
        return providerRouting;
    }

    public Call generateCancellable(List<ChatMessage> messages, int maxOutputTokens,
                                    StreamingResponseHandler<AiMessage> handler) {
        if (maxOutputTokens < 256 || maxOutputTokens > 8192) {
            throw new IllegalArgumentException("Writing output limit must be between 256 and 8192 tokens");
        }
        return send(messages, null, maxOutputTokens, handler);
    }

    @Override
    public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
        generate(messages, (List<ToolSpecification>) null, handler);
    }

    @Override
    public void generate(List<ChatMessage> messages, ToolSpecification toolSpecification,
                         StreamingResponseHandler<AiMessage> handler) {
        // 单工具强制调用形态本仓不用；按 langchain4j 的语义退化成「只提供这一个工具」
        generate(messages, toolSpecification == null ? null : List.of(toolSpecification), handler);
    }

    @Override
    public void generate(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                         StreamingResponseHandler<AiMessage> handler) {
        generateTracked(messages, toolSpecifications, handler);
    }

    /**
     * 聊天主链路的流式生成：与 {@link #generate(List, List, StreamingResponseHandler)}
     * <b>完全同一条路</b>，唯一的差别是把在途的 okhttp {@link Call} 交回给调用方。
     *
     * <p>没有它「停止」就只是一个布尔（计划 K4 / 审计 C-03）：上游会把这一轮生成完，
     * 输出 token 全额计费（平台通道花平台的钱，BYOK 花用户的钱，思考型模型尤其贵），
     * 而且被放弃的那次 AsyncCall 一直占着 Dispatcher 的请求槽位直到上游自己写完。
     * {@code StreamingChatLanguageModel} 接口给不出返回值，所以只能另开这个口子；
     * 编排器按 {@code instanceof} 分派，拿不到句柄的通道（本地 Ollama、脚本模型）行为不变。
     */
    public Call generateTracked(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                                StreamingResponseHandler<AiMessage> handler) {
        return send(messages, toolSpecifications, null, handler);
    }

    /**
     * 与 {@link #generateTracked} 同一条路，但交回的取消句柄总是掐<b>当前</b>那次请求：
     * 首字节前换家重发（dev-board#1061）之后，第一次拿到的 {@link Call} 已经作废，
     * 编排器的「停止」必须打到重发出去的那一次上。
     */
    @Override
    public Runnable generateWithCanceller(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                                          StreamingResponseHandler<AiMessage> handler) {
        return send(messages, toolSpecifications, null, handler)::cancel;
    }

    /**
     * Marks this model as running on the user's own AI account: disables official billing/turn tags,
     * omits the Authorization header when the key is blank, and runs {@code rewriter} after all
     * built-in request body rewrites.
     */
    public OpenRouterStreamingChatModel withOwnAccount(java.util.function.UnaryOperator<String> rewriter) {
        this.ownAccount = true;
        this.ownAccountRewriter = rewriter;
        return this;
    }

    /** Output cap for requests that set none (see {@link #defaultOutputCap}); returns itself. */
    OpenRouterStreamingChatModel withDefaultOutputCap(int cap) {
        this.defaultOutputCap = cap > 0 ? cap : null;
        return this;
    }

    /** International platform channel, paid by the platform account: its calls are reported to the website. */
    private volatile boolean platformChannel;
    /** Website AI gateway channel (China site or international firm gateway), bound to this connection instance. */
    private volatile boolean websiteGateway;

    OpenRouterStreamingChatModel withPlatformChannel() {
        this.platformChannel = true;
        return this;
    }

    OpenRouterStreamingChatModel withWebsiteGateway() {
        this.websiteGateway = true;
        return this;
    }

    public boolean isWebsiteGateway() {
        return !ownAccount && (websiteGateway || (apiKey != null && apiKey.startsWith("awdai_")));
    }

    /** Price caps, looked up on every send (instances are cached, prices are not). Null = the channel has none. */
    private volatile OpenRouterStandardPrices standardPrices;

    OpenRouterStreamingChatModel withStandardPrices(OpenRouterStandardPrices prices) {
        this.standardPrices = prices;
        return this;
    }

    /** Ask for the standard tier by name ({@code service_tier: "default"}). */
    private volatile boolean standardTier;

    OpenRouterStreamingChatModel withStandardTier() {
        this.standardTier = true;
        return this;
    }

    /** 每次发送前执行，抛异常即不发（平台通道的同意闸）；没有为 null。 */
    private volatile Runnable beforeSend;

    OpenRouterStreamingChatModel withBeforeSend(Runnable gate) {
        this.beforeSend = gate;
        return this;
    }

    /** Gateway calls of a closed-weight model on a server: whom the call is for, by country (X-AWD-Person-Country). Null = no header. */
    private volatile java.util.function.Supplier<String> personCountries;

    OpenRouterStreamingChatModel withPersonCountries(java.util.function.Supplier<String> countries) {
        this.personCountries = countries;
        return this;
    }

    /** The check refused a call that had waited its turn; nothing was sent. */
    private static final class SendRefused extends IOException {
        SendRefused(RuntimeException why) { super(why); }
    }

    /** A resend is a new transfer: the check runs again. Returns the refusal, or null when it may go out. */
    private RuntimeException refusedNow() {
        try {
            if (beforeSend != null) beforeSend.run();
            return null;
        } catch (RuntimeException e) {
            return e;
        }
    }

    Integer defaultOutputCap() {
        return defaultOutputCap;
    }

    /**
     * Smallest affordable budget worth retrying with: below this an answer (with reasoning) would be cut off at once.
     */
    static final int AFFORD_RETRY_FLOOR = 2048;

    /**
     * The cap for one retry after a 402 "can only afford N", or null when N is unknown or the cap would fall below
     * {@link #AFFORD_RETRY_FLOOR}. Not "just under N": N is priced at the model's listed rate, while the reservation is
     * made at the rate of the providers the request allows. Live check 2026-12-17 (deepseek-v4-flash, provider.only
     * DeepInfra/Azure, N=16226): 15415, 12000, 10000 and 9000 were refused with weight_exceeds_budget; 8113 and 8000
     * passed. So the retry asks for a little under N/2.
     */
    static Integer affordRetryCap(String errorBody) {
        int n = LlmErrorClassifier.affordableTokens(errorBody);
        if (n < 0) return null;
        int cap = n / 2 - Math.max(64, n / 40);
        return cap < AFFORD_RETRY_FLOOR ? null : cap;
    }

    static String withMaxTokens(String body, int maxTokens) {
        try {
            ObjectNode root = (ObjectNode) LENIENT.readTree(body);
            root.put("max_tokens", maxTokens);
            return LENIENT.writeValueAsString(root);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot encode max_tokens", e);
        }
    }

    /** 标成一次性后台调用（见 {@link #oneShot}）；返回自身。 */
    @Override
    public OpenRouterStreamingChatModel oneShot() {
        this.oneShot = true;
        return this;
    }

    /** {@link StreamBackedChatModel} 用：同一条路，输出上限可选（null = 不带），交回取消句柄。 */
    @Override
    public Runnable generateForBlocking(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                                        Integer maxOutputTokens, StreamingResponseHandler<AiMessage> handler) {
        return send(messages, toolSpecifications, maxOutputTokens, handler)::cancel;
    }

    @Override
    public Runnable consultRound(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                                 String toolChoice, StreamingResponseHandler<AiMessage> handler) {
        return generateConsultRound(messages, toolSpecifications, toolChoice, handler)::cancel;
    }

    /**
     * 一轮生成的在途请求：换家重发会把 call/session 换成新的一份。交给调用方的就是它：
     * {@link #cancel} 总是掐<b>当前</b>那次，重发出去的也掐得到，之后也不再重发。
     */
    private static final class Inflight implements Call {
        volatile Call call;
        volatile StreamSession session;
        volatile boolean cancelled;

        Inflight(Call call, StreamSession session) {
            this.call = call;
            this.session = session;
        }

        @Override public void cancel() {
            cancelled = true;
            call.cancel();
        }

        @Override public boolean isCanceled() { return cancelled || call.isCanceled(); }
        @Override public boolean isExecuted() { return true; }
        @Override public Request request() { return call.request(); }
        @Override public okio.Timeout timeout() { return call.timeout(); }
        @Override public Response execute() { throw new IllegalStateException("Already Executed"); }
        @Override public void enqueue(Callback callback) { throw new IllegalStateException("Already Executed"); }
        @Override public Call clone() { return call.clone(); }
    }

    private Inflight send(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                          Integer maxOutputTokens, StreamingResponseHandler<AiMessage> handler) {
        return send(messages, toolSpecifications, maxOutputTokens, handler, null);
    }

    /**
     * 收尾核验员（mustConsult 子任务）的一轮：始终带 {@code parallel_tool_calls:true}——百炼/Qwen 兼容端点默认 false，
     * 核验员于是一轮只读一个文件、每轮重发整段上下文（W6 staging：12 个文件读了 14 轮，核验费用占整个任务 34%）。
     * {@code toolChoice}：{@code "auto"} 照常；{@code "none"} 本轮只许作答（工具仍声明，历史里的工具调用才合法）；
     * 其余按工具名强制先调它（OpenAI 兼容 tool_choice 的具名函数形态）——qwen3.8-max 拿着读工具却直接写结论（W6）。
     */
    public Call generateConsultRound(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                                     String toolChoice, StreamingResponseHandler<AiMessage> handler) {
        return send(messages, toolSpecifications, null, handler, toolChoice);
    }

    /**
     * QA-only output cap (QA B5-CONT1): {@code AWD_TEST_AGENT_MAX_OUTPUT_TOKENS} caps requests that set no cap of their
     * own (the agent turn), so a test can force a length cut and the continue path. Ignored in official release builds
     * (the desktop shell sets {@code AWD_RELEASE_BUILD}), so an installed app never honours it.
     */
    static Integer testOutputCap(java.util.function.UnaryOperator<String> env) {
        String release = env.apply("AWD_RELEASE_BUILD");
        if ("true".equalsIgnoreCase(release) || "1".equals(release)) return null;
        String raw = env.apply("AWD_TEST_AGENT_MAX_OUTPUT_TOKENS");
        return raw != null && raw.trim().matches("[1-9][0-9]{1,5}") ? Integer.valueOf(raw.trim()) : null;
    }

    private static final Integer TEST_OUTPUT_CAP = testOutputCap(System::getenv);

    private Inflight send(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications,
                          Integer maxOutputTokens, StreamingResponseHandler<AiMessage> handler, String consultToolChoice) {
        if (beforeSend != null) beforeSend.run();
        // 分界标记绝不能漏进报文，三条路各自处理（都在序列化之前做）：
        //   显式缓存（Anthropic/Qwen）→ 留着标记，markSystemForCaching 按它拆 content block；
        //   自动缓存且形态已验证 → 按标记拆成两条 system 消息（dev-board#750，见 splitVolatileSystem）；
        //   其余 → 摘掉标记原样拼接（旧行为）。
        boolean cacheMarkers = explicitPromptCache && !oneShot;
        List<ChatMessage> outbound = cacheMarkers ? messages
                : (splitVolatile && !oneShot ? splitVolatileSystem(messages) : stripVolatileSeparator(messages));
        ChatCompletionRequest.Builder rb = ChatCompletionRequest.builder()
                .stream(true)
                .streamOptions(StreamOptions.builder().includeUsage(true).build())
                .model(modelName)
                .messages(InternalOpenAiHelper.toOpenAiMessages(outbound))
                .temperature(DEFAULT_TEMPERATURE);
        if (toolSpecifications != null && !toolSpecifications.isEmpty()) {
            rb.tools(InternalOpenAiHelper.toTools(toolSpecifications, false));
        }
        if (maxOutputTokens != null) rb.maxTokens(maxOutputTokens);
        else if (TEST_OUTPUT_CAP != null) rb.maxTokens(TEST_OUTPUT_CAP);
        else if (defaultOutputCap != null) rb.maxTokens(defaultOutputCap);
        // openai4j 0.23 的 Json 开着 INDENT_OUTPUT（字节码实证），于是每一个请求体都是
        // 缩进过的漂亮 JSON。工具 schema 嵌套很深（tools→function→parameters→properties→
        // 每个参数），缩进在那上面是个大乘数：本机实测 200 个工具的请求体 213110 字节，
        // 压成紧凑 163026 字节——**每一轮白白多传 23.5%**，而工具规格是每轮都要重发的。
        // 直连 openrouter.ai 实测（故意用不存在的模型，上游读完请求体立刻 400，
        // 所以计时不含 prefill）：紧凑 197796 字节 836ms / 缩进 262694 字节 925ms，
        // 约 90ms/轮；链路越慢省得越多，而目标用户恰恰在慢链路那一头。
        // 语义上与缩进版完全等价（JSON 解析器看不出区别），token 计费也不受影响——
        // 上游是按解析后的结构重新渲染进模型 prompt 的，不是按我们的原始字节。
        String body = compactJson(rb.build());
        if (cacheMarkers) {
            body = markSystemForCaching(body);
        }
        final boolean claude = !ownAccount && !oneShot && isAnthropic(modelName);
        // the website gateway (awdai_) refuses a request with cache markers
        if (claude && cacheMarkers) {
            body = markHistoryForCaching(body, handler instanceof ReasoningStreamingHandler rh ? rh.lastingMessages() : Integer.MAX_VALUE);
            // only OpenRouter knows this field; providerRouting is only set for its address
            if (providerRouting != null && handler instanceof ReasoningStreamingHandler rh) body = withPromptSession(body, rh.promptSession());
        }
        if (reasoningEffort != null) {
            body = withReasoningEffort(body, reasoningEffort);
        }
        if (consultToolChoice != null && toolSpecifications != null && !toolSpecifications.isEmpty()) {
            // Claude refuses a named tool while it thinks, and a changing tool_choice drops its cached history
            String choice = claude && !"none".equals(consultToolChoice) ? "auto" : consultToolChoice;
            body = withConsultRound(body, choice,
                    toolSpecifications.stream().anyMatch(t -> consultToolChoice.equals(t.name())));
        }
        // Explicit routing also applies to bounded writing; local provider requeue remains disabled below.
        if (providerRouting != null) {
            body = withProviderRouting(body, providerRouting);
        }
        if (standardTier) {
            body = withStandardTier(body);
        }
        final OpenRouterStandardPrices prices = standardPrices;
        final OpenRouterStandardPrices.Price priceCap = prices == null ? null : prices.of(modelName);
        body = withMaxPrice(body, priceCap);
        // Default Flash writing keeps its small budget for output; explicit model reasoning is preserved.
        // The verified DeepSeek Flash disable control uses enabled=false, not an unsupported effort tier.
        if (maxOutputTokens != null && (reasoningEffort == null && "qwen/qwen3.7-flash".equals(modelName)
                || "none".equals(reasoningEffort) && "deepseek/deepseek-v4-flash".equals(modelName))) {
            try {
                ObjectNode writing = (ObjectNode) LENIENT.readTree(body);
                writing.set("reasoning", LENIENT.createObjectNode().put("enabled", false));
                body = LENIENT.writeValueAsString(writing);
            } catch (IOException e) { throw new IllegalStateException("Cannot encode writing request", e); }
        }
        java.util.function.UnaryOperator<String> rewriter = ownAccountRewriter;
        if (rewriter != null) {
            body = rewriter.apply(body);
        }

        StreamSession session = new StreamSession(handler, maxOutputTokens != null, ownAccount);
        session.modelForLog = modelName;
        session.offerTools(toolSpecifications);
        // Q24 国际平台通道（非 awdai_）：轮次里的每次生成都记下 OpenRouter 生成 id，按 id 查实扣金额
        // Neither the user's own key nor an own account is ever collected as a platform charge.
        final boolean onPlatform = platformChannel && !ownAccount;
        final String generationTag = apiKey != null && !apiKey.startsWith("awdai_")
                && onPlatform ? TurnGenerations.tagOrNew(turnTagOf(handler)) : null;
        final Object payer = generationTag == null ? null : TurnGenerations.payerNow(apiKey);
        session.payer = payer;
        session.generationTag = generationTag;
        session.platformChannel = onPlatform;
        session.providerCost = !ownAccount && providerCostChannel;
        // Own-account requests never follow redirects (would leak keys or prompts to another host) and never retry.
        // Explicit paid writing requests do not transparently retry a failed connection.
        // International general chat retains its original policy; domestic requests never replay uncertain charges.
        OkHttpClient transport = ownAccount
                ? client.newBuilder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
                : (maxOutputTokens == null && !isWebsiteGateway()
                        ? client : client.newBuilder().retryOnConnectionFailure(false).build());
        // Q19：平台通道（awdai_ 账户 Key）的网关按 X-Request-Id 幂等预扣——同一个 id 重发要么被受理
        // （第一次根本没到网关），要么被拒成 request_already_submitted，绝不重复扣费。
        // 所以这条通道上「连接层失败、还没拿到任何响应」可以用同一个 id 安全重发一次。
        final String requestId = !ownAccount && apiKey != null && apiKey.startsWith("awdai_") ? java.util.UUID.randomUUID().toString() : null;
        // Q24：平台通道把本轮计费标记带给网关（官网据此汇总这一轮的实扣金额）；BYOK 与国际通道从不带
        final String turnTag = requestId != null ? turnTagOf(handler) : null;
        // Set right after the first enqueue. A connection that fails instantly (RST on accept) can reach the
        // retry predicate on OkHttp's dispatcher thread before that assignment, so the predicate waits for it
        // briefly instead of treating "not assigned yet" as "cancelled" (CI flake on Linux, 2026-11-25).
        final java.util.concurrent.atomic.AtomicReference<Inflight> holder = new java.util.concurrent.atomic.AtomicReference<>();
        // The body actually in use: an affordability retry lowers max_tokens, and later resends keep that.
        final java.util.concurrent.atomic.AtomicReference<String> liveBody = new java.util.concurrent.atomic.AtomicReference<>(body);
        final AtomicBoolean connectionRetryUsed = new AtomicBoolean(false);
        java.util.function.Predicate<IOException> retryOnce = requestId == null ? null : e -> {
            Inflight in = holder.get();
            for (int i = 0; in == null && i < 200; i++) {
                try { Thread.sleep(10); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return false; }
                in = holder.get();
            }
            if (in == null || in.cancelled || !isConnectionLevelFailure(e) || !connectionRetryUsed.compareAndSet(false, true)) return false;
            RuntimeException refused = refusedNow();
            if (refused != null) { session.fail(refused); return true; }
            log.warn("Platform AI request {} failed at the connection level ({}); retrying once with the same request id",
                    requestId, e.getClass().getSimpleName());
            in.call = enqueue(transport, liveBody.get(), session, requestId, turnTag, null, null);
            if (in.cancelled) in.call.cancel();
            return true;
        };
        // Two refusals are answered by a resend, each at most once per generation (moving to another provider, below, is
        // separate: once before the first byte and once for a stall):
        // 402 "can only afford N" (OpenRouter reserves max_tokens against the balance up front) with a cap just under N,
        // and a refusal because of the price cap, which may be out of date (see afterRefusal). Nothing was generated or
        // charged. Not for the platform gateway (awdai_), which does its own billing.
        final AtomicBoolean affordRetryUsed = new AtomicBoolean(false);
        final AtomicBoolean capRetryUsed = new AtomicBoolean(false);
        // `sent` is the body of the request that was refused: the live one, or that of a requeue to another provider.
        final java.util.function.BiFunction<StreamSession, java.util.concurrent.atomic.AtomicReference<String>,
                java.util.function.BiPredicate<Integer, String>> refusals = (of, sent) -> requestId != null || ownAccount ? null
                : new java.util.function.BiPredicate<>() {
            @Override public boolean test(Integer status, String errBody) {
                Integer afford = status == 402 ? affordRetryCap(errBody) : null;
                boolean forPrice = OpenRouterStandardPrices.mayResend(modelName, priceCap, status, errBody);
                if (afford == null && !forPrice) return false;
                if (!(forPrice ? capRetryUsed : affordRetryUsed).compareAndSet(false, true)) return false;
                OpenRouterStandardPrices.Price newCap = forPrice ? prices.afterRefusal(modelName, priceCap) : null;
                Inflight in = holder.get();
                for (int i = 0; in == null && i < 200; i++) {   // an instant refusal can get here before the assignment
                    try { Thread.sleep(10); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return false; }
                    in = holder.get();
                }
                if (in == null || in.cancelled || in.session != of) return false;
                RuntimeException refused = refusedNow();
                if (refused != null) { of.fail(refused); return true; }
                java.util.function.UnaryOperator<String> change;
                if (forPrice) {
                    change = b -> withMaxPrice(withoutMaxPrice(b), newCap);
                    if (newCap == null) of.onAnswer = () -> prices.resendWorked(modelName, priceCap);
                } else {
                    log.warn("{}: OpenRouter can only afford part of max_tokens; retrying once with max_tokens={}", modelName, afford);
                    change = b -> withMaxTokens(b, afford);
                }
                sent.updateAndGet(change);
                if (sent != liveBody) liveBody.updateAndGet(change);
                in.call = enqueue(transport, sent.get(), of, null, turnTag, null, this);
                if (in.cancelled) in.call.cancel();
                return true;
            }
        };
        Inflight inflight = new Inflight(enqueue(transport, body, session, requestId, turnTag, retryOnce, refusals.apply(session, liveBody)), session);
        holder.set(inflight);

        // 首字节前排队换家（dev-board#1061）：判定交给 handler 的看门狗（它手里有「保活 vs 真字节」
        // 的计时），动作在这里做——先让旧会话静默（之后它的任何回调都不再转给 handler，
        // 包括我们自己 cancel 换来的那个 IOException），再掐旧请求、带 ignore 重发一次。
        if (maxOutputTokens == null && providerRouting != null && providerRouting.requeueAfterSeconds() > 0
                && handler instanceof ReasoningStreamingHandler rh) {
            java.util.concurrent.atomic.AtomicBoolean used = new java.util.concurrent.atomic.AtomicBoolean(false);
            rh.bindProviderRequeue(providerRouting.requeueAfterSeconds(), () -> {
                if (inflight.cancelled || !rh.mayResend() || refusedNow() != null || !used.compareAndSet(false, true)) return false;
                StreamSession old = inflight.session;
                // 判定与动作之间首字节恰好到了：不掐一条已经开始出字的流
                if (old.sawContent || !old.supersede()) return false;   // 已经到终态（或已出首字节后收尾），不再重发
                String from = old.provider;
                inflight.call.cancel();
                StreamSession next = new StreamSession(handler, false);
                next.modelForLog = modelName;
                next.offerTools(toolSpecifications);
                next.generationTag = generationTag;
                next.platformChannel = onPlatform;
                next.payer = payer;
                next.providerCost = session.providerCost;
                next.onAnswer = old.onAnswer;
                var retryBody = new java.util.concurrent.atomic.AtomicReference<>(withProviderRequeue(liveBody.get(), from, providerRouting.sort()));
                log.warn("Requeueing {} on another provider (was {}): only keep-alive before first byte",
                        modelName, from == null ? "unknown" : from);
                inflight.session = next;
                inflight.call = enqueue(transport, retryBody.get(), next, null, turnTag, null, refusals.apply(next, retryBody));
                if (inflight.cancelled) inflight.call.cancel();   // 停止恰好落在换家这一刻
                return true;
            });
        }
        // 出字后停滞换家（dev-board#2233）：与上面的首字节前换家各用一次。只在知道是哪家停滞时重发，
        // 所以不经 OpenRouter 的通道（百炼等上游不报供应商）天然不触发；平台账户 Key（awdai_）的网关不认 provider，排除。
        if (maxOutputTokens == null && requestId == null && handler instanceof ReasoningStreamingHandler srh) {
            AtomicBoolean stallUsed = new AtomicBoolean(false);
            srh.bindStallRequeue(() -> {
                StreamSession old = inflight.session;
                String from = old.provider;
                if (inflight.cancelled || from == null || from.isBlank() || !srh.mayResend() || refusedNow() != null || !stallUsed.compareAndSet(false, true)) return false;
                if (!old.supersede()) return false;   // 已到终态，不再重发
                inflight.call.cancel();
                StreamSession next = new StreamSession(handler, false);
                next.modelForLog = modelName;
                next.offerTools(toolSpecifications);
                next.generationTag = generationTag;
                next.platformChannel = onPlatform;
                next.payer = payer;
                // 复审 12 R12-2：出字后换家，第一家已经出过字、也会计费，第二家的 usage.cost 不含它——这次调用不报实扣，
                // 估算退回对账差分或 token 全价，绝不少算第一家
                next.providerCost = false;
                srh.onProviderCost(null);
                var retryBody = new java.util.concurrent.atomic.AtomicReference<>(withProviderRequeue(liveBody.get(), from,
                        providerRouting == null ? null : providerRouting.sort()));
                log.warn("Requeueing {} on another provider (was {}): stream stalled after the first token", modelName, from);
                inflight.session = next;
                inflight.call = enqueue(transport, retryBody.get(), next, null, turnTag, null, refusals.apply(next, retryBody));
                if (inflight.cancelled) inflight.call.cancel();
                return true;
            });
        }
        return inflight;
    }

    private static final java.util.regex.Pattern TURN_TAG = java.util.regex.Pattern.compile("^[0-9a-f]{32}$");

    /** 只认 32 位小写十六进制；别的一律不带（网关对畸形值也只是忽略，但没必要发）。 */
    static String turnTagOf(StreamingResponseHandler<AiMessage> handler) {
        String tag = handler instanceof ReasoningStreamingHandler rh ? rh.turnTag() : null;
        if (tag == null) tag = PlatformTurnScope.current();   // 轮次里的辅助流式调用（写作模型等）
        return tag != null && TURN_TAG.matcher(tag).matches() ? tag : null;
    }

    /**
     * 发出一次请求；回调全部转给 session（session 静默后一概不再转给 handler）。
     *
     * @param requestId     非 null 时带 {@code X-Request-Id}（平台网关的幂等键，Q19）
     * @param onConnFailure 非 null 且返回 true = 已接手重发，这次失败不交给 session
     * @param onRefusal     非 null：非 2xx 的状态码与响应体交给它，返回 true = 已接手重发，这次失败不交给 session
     */
    private Call enqueue(OkHttpClient transport, String body, StreamSession session, String requestId,
                         String turnTag, java.util.function.Predicate<IOException> onConnFailure,
                         java.util.function.BiPredicate<Integer, String> onRefusal) {
        Request.Builder rb = new Request.Builder()
                .url(endpoint)
                .header("Accept", "text/event-stream")
                .header("User-Agent", ProductIdentity.userAgent("ai-gateway"))
                .post(RequestBody.create(body, JSON));
        if (!ownAccount || (apiKey != null && !apiKey.isBlank())) {
            rb.header("Authorization", "Bearer " + (apiKey == null ? "" : apiKey));
        }
        if (requestId != null) rb.header("X-Request-Id", requestId);
        if (turnTag != null) rb.header("X-AWD-Turn", turnTag);
        String countries = personCountries == null ? null : personCountries.get();
        if (countries != null) rb.header(com.checkba.service.account.AccountService.PERSON_COUNTRY_HEADER, countries);
        Request request = rb.build();
        session.sentAtNanos = System.nanoTime();
        session.requestChars = body.length();
        // The call can wait for a free slot after the check in send(): asked again when it really starts (dev-board#2989)
        OkHttpClient checked = beforeSend == null ? transport : transport.newBuilder().addInterceptor(chain -> {
            RuntimeException refused = refusedNow();
            if (refused != null) throw new SendRefused(refused);
            return chain.proceed(chain.request());
        }).build();
        Call call = checked.newCall(request);
        call.enqueue(new Callback() {
            @Override
            public void onFailure(Call call, IOException e) {
                if (e instanceof SendRefused refused) { session.fail(refused.getCause()); return; }
                if (onConnFailure != null && !call.isCanceled() && onConnFailure.test(e)) return;
                session.fail(e);
            }

            @Override
            public void onResponse(Call call, Response response) {
                boolean completed = false;
                try (Response r = response) {
                    ResponseBody rb0 = r.body();
                    session.responseId = r.header("X-Request-Id", requestId);
                    if (!r.isSuccessful()) {
                        String errBody = rb0 == null ? "" : rb0.string();
                        if (standardTier) OpenRouterStandardPrices.logRefusal(modelName, r.code(), errBody);
                        if (onRefusal != null && !call.isCanceled() && onRefusal.test(r.code(), errBody)) return;
                        session.fail(new OpenAiHttpException(r.code(), errBody));
                        return;
                    }
                    if (rb0 == null) {
                        session.fail(new IOException("empty response body from " + endpoint));
                        return;
                    }
                    if (ownAccount) {
                        String ct = r.header("Content-Type", "");
                        if (ct != null) {
                            String lowerCt = ct.toLowerCase(java.util.Locale.ROOT);
                            if (lowerCt.contains("application/json") && !lowerCt.contains("text/event-stream")) {
                                session.fail(new OpenAiHttpException(r.code(), rb0.string()));
                                return;
                            }
                        }
                    }
                    // 部分情况下 OpenRouter 在响应头里就带了供应商名（多数流式响应要等首个分片）
                    session.noteProvider(r.header("X-Provider-Name"));
                    completed = session.consume(rb0.source());
                } catch (Throwable t) {
                    session.fail(t);
                    return;
                }
                if (completed) {
                    session.complete();
                }
            }
        });
        return call;
    }

    /** 核验员一轮的请求体：并行工具调用 + tool_choice（"auto" 不写、"none"、或已声明的工具名）；未声明的名字按 auto。 */
    static String withConsultRound(String body, String toolChoice, boolean declared) {
        try {
            ObjectNode root = (ObjectNode) LENIENT.readTree(body);
            root.put("parallel_tool_calls", true);
            if ("none".equals(toolChoice)) {
                root.put("tool_choice", "none");
            } else if (!"auto".equals(toolChoice) && declared) {
                ObjectNode choice = LENIENT.createObjectNode().put("type", "function");
                choice.set("function", LENIENT.createObjectNode().put("name", toolChoice));
                root.set("tool_choice", choice);
            }
            return LENIENT.writeValueAsString(root);
        } catch (IOException | ClassCastException e) {
            log.warn("Could not add consult options to request body: {}", e.getClass().getSimpleName());
            return body;
        }
    }

    /**
     * 往请求体里加 {@code "reasoning":{"effort":...}}（dev-board#1061）。
     * 只由构造时给定的档位触发，名单外的模型请求体一个字节都不变。
     */
    static String withReasoningEffort(String body, String effort) {
        try {
            ObjectNode root = (ObjectNode) LENIENT.readTree(body);
            root.set("reasoning", LENIENT.createObjectNode().put("effort", effort));
            return LENIENT.writeValueAsString(root);
        } catch (IOException | ClassCastException e) {
            // 改写失败只是按供应商默认去想，不能让本轮失败
            log.warn("Could not add reasoning effort to request body: {}", e.getClass().getSimpleName());
            return body;
        }
    }

    /**
     * 往请求体里加 OpenRouter 的供应商路由偏好（dev-board#1061）：
     * {@code "provider":{"sort":...,"quantizations":[...],"allow_fallbacks":...}}。
     */
    static String withProviderRouting(String body, ProviderRouting routing) {
        try {
            ObjectNode root = (ObjectNode) LENIENT.readTree(body);
            ObjectNode p = LENIENT.createObjectNode();
            if (routing.sort() != null && !routing.sort().isBlank()) p.put("sort", routing.sort().trim());
            if (routing.quantizations() != null && !routing.quantizations().isEmpty()) {
                com.fasterxml.jackson.databind.node.ArrayNode q = p.putArray("quantizations");
                for (String s : routing.quantizations()) {
                    if (s != null && !s.isBlank()) q.add(s.trim());
                }
            }
            if (!routing.order().isEmpty()) {
                com.fasterxml.jackson.databind.node.ArrayNode o = p.putArray("order");
                for (String s : routing.order()) {
                    if (s != null && !s.isBlank()) o.add(s.trim());
                }
            }
            p.put("allow_fallbacks", routing.allowFallbacks());
            if (routing.zdr()) p.put("zdr", true);
            if (routing.denyDataCollection()) p.put("data_collection", "deny");
            if (!routing.only().isEmpty()) {
                com.fasterxml.jackson.databind.node.ArrayNode a = p.putArray("only");
                for (String s : routing.only()) if (s != null && !s.isBlank()) a.add(s.trim());
            }
            if (!routing.ignore().isEmpty()) {
                com.fasterxml.jackson.databind.node.ArrayNode a = p.putArray("ignore");
                for (String s : routing.ignore()) if (s != null && !s.isBlank()) a.add(s.trim());
            }
            root.set("provider", p);
            return LENIENT.writeValueAsString(root);
        } catch (IOException | ClassCastException e) {
            // 零留存是硬承诺：加不进去就不发，绝不退回不带过滤的原报文；排序/优先供应商只是偏好，照旧放行
            if (routing.zdr() || routing.denyDataCollection() || !routing.ignore().isEmpty()) throw new IllegalStateException("Cannot add the zero-data-retention filter to the request", e);
            log.warn("Could not add provider routing to request body: {}", e.getClass().getSimpleName());
            return body;
        }
    }

    /** Adds {@code provider.max_price} (USD per million tokens) to whatever the provider object already holds. */
    static String withMaxPrice(String body, OpenRouterStandardPrices.Price price) {
        if (price == null) return body;
        try {
            ObjectNode root = (ObjectNode) LENIENT.readTree(body);
            ObjectNode p = root.get("provider") instanceof ObjectNode o ? o : root.putObject("provider");
            p.putObject("max_price").put("prompt", price.prompt()).put("completion", price.completion());
            return LENIENT.writeValueAsString(root);
        } catch (IOException | ClassCastException e) {
            log.warn("Could not add the price cap to request body: {}", e.getClass().getSimpleName());
            return body;
        }
    }

    static String withoutMaxPrice(String body) {
        try {
            JsonNode root = LENIENT.readTree(body);
            if (root.get("provider") instanceof ObjectNode p) p.remove("max_price");
            return LENIENT.writeValueAsString(root);
        } catch (IOException e) {
            log.warn("Could not remove the price cap from request body: {}", e.getClass().getSimpleName());
            return body;
        }
    }

    /**
     * Standard tier only. Without it OpenRouter also routes open-weight models to endpoints of other tiers.
     */
    static String withStandardTier(String body) {
        try {
            return LENIENT.writeValueAsString(((ObjectNode) LENIENT.readTree(body)).put("service_tier", "default"));
        } catch (IOException | ClassCastException e) {
            log.warn("Could not add the service tier to request body: {}", e.getClass().getSimpleName());
            return body;
        }
    }

    /**
     * 换家重发的请求体：知道刚才是哪一家就 {@code ignore} 它；不知道（首字节前通常拿不到）
     * 就换一档排序（latency ⇄ throughput），让 OpenRouter 大概率挑到另一家。
     * OpenRouter 的 ignore 认供应商显示名（如 "Moonshot AI"），2026-09-29 实测与 slug 等效。
     */
    static String withProviderRequeue(String body, String fromProvider, String sort) {
        try {
            ObjectNode root = (ObjectNode) LENIENT.readTree(body);
            JsonNode existing = root.get("provider");
            ObjectNode p = existing instanceof ObjectNode o ? o : root.putObject("provider");
            if (fromProvider != null && !fromProvider.isBlank()) {
                // Keep the existing never-use list (intl policy); add the provider that just failed.
                JsonNode prior = p.get("ignore");
                com.fasterxml.jackson.databind.node.ArrayNode ignore = p.putArray("ignore");
                if (prior != null && prior.isArray()) prior.forEach(ignore::add);
                ignore.add(fromProvider.trim());
            } else {
                p.put("sort", "throughput".equalsIgnoreCase(sort == null ? "" : sort.trim()) ? "latency" : "throughput");
            }
            return LENIENT.writeValueAsString(root);
        } catch (IOException | ClassCastException e) {
            log.warn("Could not build requeue request body: {}", e.getClass().getSimpleName());
            return body;
        }
    }

    // ==================== 提示缓存（Anthropic 显式断点） ====================

    /**
     * 该模型是否需要我们显式打提示缓存断点。
     *
     * <p>OpenRouter 的分工（2026-09-03 核对 https://openrouter.ai/docs/features/prompt-caching）：
     * OpenAI / Grok / Moonshot / Groq / DeepSeek / Z.AI / Gemini 2.5 <b>自动</b>做前缀缓存，
     * 请求体不需要任何标记；文档原文把 <b>Anthropic 与 Alibaba（Qwen）</b>并列为
     * 「require you to enable it on a per-message basis」——不打标记就一个 token 都不缓存。
     * 这两家都接。
     *
     * <p><b>Qwen 不是可选项</b>：{@code qwen/qwen3.7-flash} 是 {@code ai.auxModel} 与
     * {@code ai.subagentModel} 的默认值，子 Agent 拿它跑完整工具循环（同一段 system 重发几十遍），
     * 而且它是 {@link AllowedModels.Region#GLOBAL}——境内用户唯一够得着的那一档。
     * 白名单里两条 Claude 都是 INTERNATIONAL，境内根本连不上（403 region）。
     *
     * <p><b>判据是双份的</b>：{@link AllowedModels} 的 vendor 是语义锚点，但白名单只收 14 条精选，
     * 而 {@code ai.subagentModel} / {@code ai.auxModel} / 故障转移链都可能被配上白名单外的
     * {@code anthropic/*} / {@code qwen/*} id（带 {@code :beta} 后缀的变体、新发布还没进枚举的型号）。
     * 只认枚举会让那些请求静默按全价跑——多打一个无害的标记，远好过静默不缓存。
     */
    static boolean requiresExplicitPromptCache(String modelId) {
        if (modelId == null || modelId.isBlank()) return false;
        String id = modelId.trim().toLowerCase(java.util.Locale.ROOT);
        if (id.startsWith("anthropic/") || id.startsWith("qwen/") || id.startsWith("alibaba/")) return true;
        AllowedModels m = AllowedModels.fromId(modelId);
        return m != null && (m.getVendor() == AllowedModels.Vendor.ANTHROPIC
                || m.getVendor() == AllowedModels.Vendor.ALIBABA);
    }

    /**
     * 紧凑序列化请求对象——<b>一遍</b>（dev-board#812 K32 ⑧，审查 perf.missed ②）。
     *
     * <p>原来是三遍：{@code Json.toJson} 序列化（带缩进）→ {@code readTree} 解析
     * → {@code writeValueAsString} 再序列化。对象是约 160KB、工具 schema 嵌套很深的请求体，
     * 每轮都做。dev-board#750 当时只量了「紧凑比缩进省 90ms 网络」，没量这两三遍
     * Jackson 全量往返的 CPU。
     *
     * <p><b>为什么现在敢直接换 mapper</b>：openai4j 0.23 的 {@code Json.OBJECT_MAPPER}
     * 经字节码确认就是 {@code new ObjectMapper().enable(INDENT_OUTPUT)}——
     * 没有命名策略、没有 mapper 级的 NON_NULL，那些约定全在 DTO 自己的注解上，
     * 换 mapper 不会动它们。所以「默认 mapper 不开缩进」的输出与
     * {@code compact(Json.toJson(x))} 逐字节相同，由
     * {@code OpenRouterPromptCacheTest.compactSerializationMatchesTheOldThreePassPipeline} 钉住。
     *
     * <p>失败一律退回老三遍管线：序列化不出来只是多传一点，绝不能让本轮对话发不出去。
     */
    static String compactJson(Object requestObject) {
        try {
            return COMPACT.writeValueAsString(requestObject);
        } catch (IOException e) {
            log.warn("Compact serialization failed, falling back to the indent-then-compact path", LogSafe.trace(e));
            return compact(Json.toJson(requestObject));
        }
    }

    /**
     * 去掉 {@link Json#toJson} 加的缩进，其余一字不改。
     *
     * <p>{@link #compactJson} 取代了它在发送路径上的位置；保留它作为兜底，
     * 以及给对拍测试提供「老口径」的参照。
     *
     * <p>失败一律原样返回：压不小只是多传一点，绝不能让本轮对话发不出去。
     */
    static String compact(String body) {
        try {
            return LENIENT.writeValueAsString(LENIENT.readTree(body));
        } catch (IOException e) {
            return body;
        }
    }

    /**
     * 把请求体里<b>第一条</b> system 消息从字符串改写成带
     * {@code "cache_control": {"type": "ephemeral"}} 的 text block。
     *
     * <p><b>按 {@link ContextAssemblerService#SYSTEM_VOLATILE_SEPARATOR} 拆两块</b>：
     * 标记之前（指令主体 + skill + 附件与活跃文档正文）是稳定段，打断点；
     * 标记之后（当前时间/阶段/任务 id/记忆）每轮都变，<b>不打断点</b>——把它包进缓存前缀，
     * 缓存就永远不命中，等于白做。标记本身在这里被吃掉，模型看不到。
     * 没有标记时退化成「整段 system 打一个断点」（旧行为，也是外部调用方的兜底）。
     *
     * <p>为什么要改写而不是构造：openai4j 0.23 的 {@code SystemMessage.content} 是
     * {@code String}（字节码实证），{@code Content} 也只有 type/text/imageUrl 三个字段，
     * 都塞不进 {@code cache_control}。在序列化<b>之后</b>补一刀是改动面最小的做法。
     *
     * <p><b>这里只打一个断点</b>：Anthropic 最多 4 个显式断点，system 的稳定段占一个——
     * 它每轮重发、体量最大（Office 插件会话把最长 20 万字符的正文内联进来）。
     * 历史消息的三个滚动断点由 {@link #markHistoryForCaching} 打，只给 Claude。
     *
     * <p><b>短于最小长度不会报错，只是不缓存</b>：Anthropic 的最小可缓存前缀是
     * Sonnet 4.x / Opus 4-4.1 为 1024 token、Haiku 3.5 为 2048、Opus 4.5+ 与 Haiku 4.5 为 4096。
     * 短 prompt 上这个标记是纯粹的空操作，不必在这里判长度（判了反而要维护一张会腐烂的阈值表）。
     *
     * <p>任何解析/改写失败都原样返回：打不上标记只是不省钱，绝不能让本轮对话失败。
     */
    static String markSystemForCaching(String body) {
        try {
            JsonNode root = LENIENT.readTree(body);
            JsonNode messages = root.path("messages");
            if (!messages.isArray()) return body;
            for (JsonNode m : messages) {
                if (!(m instanceof ObjectNode msg)) continue;
                if (!"system".equals(msg.path("role").asText())) continue;
                JsonNode content = msg.get("content");
                // 已经是数组说明上游形态变了（或本方法被调了两次），不重复改写
                if (content == null || !content.isTextual() || content.asText().isEmpty()) return body;
                String text = content.asText();
                String sep = ContextAssemblerService.SYSTEM_VOLATILE_SEPARATOR;
                // 只按第一个标记切；正文里万一混进第二个标记，多出来的那段留在易变块里更安全
                int at = text.indexOf(sep);
                String stable = at < 0 ? text : text.substring(0, at);
                String tail = at < 0 ? null : text.substring(at + sep.length());

                ObjectNode cached = LENIENT.createObjectNode();
                cached.put("type", "text");
                cached.put("text", stable);
                cached.set("cache_control", LENIENT.createObjectNode().put("type", "ephemeral"));
                var blocks = LENIENT.createArrayNode().add(cached);
                if (tail != null && !tail.isEmpty()) {
                    ObjectNode volatileBlock = LENIENT.createObjectNode();
                    volatileBlock.put("type", "text");
                    volatileBlock.put("text", tail);
                    blocks.add(volatileBlock);
                }
                msg.set("content", blocks);
                return LENIENT.writeValueAsString(root);
            }
            return body;
        } catch (Exception e) {
            log.warn("Failed to mark system prompt for caching, sending request unmarked", LogSafe.trace(e));
            return body;
        }
    }

    static boolean isAnthropic(String modelId) {
        return modelId != null && modelId.trim().toLowerCase(java.util.Locale.ROOT).startsWith("anthropic/");
    }

    /**
     * Rolling cache markers on the last three messages (dev-board#2989). One question makes many requests, each resending
     * everything read so far; without these only the system text is read from the cache.
     *
     * <p>Only the first {@code lasting} messages count: what follows starts with a note that is there for this request alone
     * (dates of the files, standing instructions), so the next request shares nothing from there on. With the system marker
     * that makes the four Anthropic allows. A message without text (tool calls only) is skipped.
     */
    static String markHistoryForCaching(String body, int lasting) {
        try {
            JsonNode root = LENIENT.readTree(body);
            if (!(root.path("messages") instanceof com.fasterxml.jackson.databind.node.ArrayNode messages)) return body;
            int marked = 0;
            for (int i = Math.min(messages.size(), lasting) - 1; i >= 0 && marked < 3; i--) {
                if (!(messages.get(i) instanceof ObjectNode msg) || "system".equals(msg.path("role").asText())) continue;
                if (markLastText(msg)) marked++;
            }
            return marked == 0 ? body : LENIENT.writeValueAsString(root);
        } catch (Exception e) {
            log.warn("Failed to mark the conversation for caching, sending request without it", LogSafe.trace(e));
            return body;
        }
    }

    private static boolean markLastText(ObjectNode msg) {
        JsonNode content = msg.get("content");
        if (content != null && content.isTextual() && !content.asText().isBlank()) {
            ObjectNode block = LENIENT.createObjectNode().put("type", "text").put("text", content.asText());
            msg.set("content", LENIENT.createArrayNode().add(block));
            content = msg.get("content");
        }
        if (content == null || !content.isArray()) return false;
        for (int i = content.size() - 1; i >= 0; i--) {
            if (content.get(i) instanceof ObjectNode block && "text".equals(block.path("type").asText())
                    && !block.path("text").asText().isBlank()) {
                block.set("cache_control", LENIENT.createObjectNode().put("type", "ephemeral"));
                return true;
            }
        }
        return false;
    }

    /** OpenRouter keeps requests with the same {@code session_id} on one host, which is where their prompt cache is. */
    static String withPromptSession(String body, String session) {
        if (session == null || session.isBlank()) return body;
        try {
            ObjectNode root = (ObjectNode) LENIENT.readTree(body);
            root.put("session_id", session);
            return LENIENT.writeValueAsString(root);
        } catch (IOException | ClassCastException e) {
            log.warn("Could not add the session id to request body: {}", e.getClass().getSimpleName());
            return body;
        }
    }

    /**
     * 不做显式缓存的通道：把分界标记从 system 里摘掉，其余一切照旧。
     *
     * <p><b>必须在序列化之前摘</b>：标记是我们内部的约定，一个字节都不许漏进报文。
     *
     * <p>没有任何 system 带标记时返回原列表本身，不做多余的拷贝。
     */
    static List<ChatMessage> stripVolatileSeparator(List<ChatMessage> messages) {
        if (messages == null) return null;
        String sep = ContextAssemblerService.SYSTEM_VOLATILE_SEPARATOR;
        List<ChatMessage> out = null;
        for (int i = 0; i < messages.size(); i++) {
            ChatMessage m = messages.get(i);
            if (!(m instanceof dev.langchain4j.data.message.SystemMessage sm)) continue;
            String text = sm.text();
            if (text == null || !text.contains(sep)) continue;
            if (out == null) out = new java.util.ArrayList<>(messages);
            out.set(i, dev.langchain4j.data.message.SystemMessage.from(text.replace(sep, "")));
        }
        return out == null ? messages : out;
    }

    /**
     * 自动缓存的通道：把标记之后的易变段<b>拆成紧随其后的第二条 system 消息</b>（dev-board#750）。
     *
     * <p><b>要解决的问题</b>：这些供应商做自动前缀缓存，但前缀必须逐字匹配。我们把当前时间
     * （精确到秒）、会话阶段、按本轮提问现查的记忆全拼在 system 的尾巴上，于是<b>整段 system
     * 每轮都不一样</b>。直连 {@code deepseek/deepseek-v4-flash} 实测（33KB system + 200 工具，
     * prompt 51477）：
     * <ul>
     *   <li>两次请求完全相同 → {@code cached_tokens} = 51456（99.9%）；</li>
     *   <li><b>只把 system 末尾的时间戳改 7 秒</b> → {@code cached_tokens} = <b>0</b>
     *       ——不是「命中到时间戳为止」，是整个前缀全丢；</li>
     *   <li>把同一段文字拆成第二条 system 消息 → 预热后 {@code cached_tokens} = <b>40192</b>，
     *       且模型确实读得到它（问「当前系统时间是哪一年」答「2031」）。</li>
     * </ul>
     * TTFT 约 0.7s/轮（命中 2870ms / 未命中 3547ms，4 组配对中位数）；更大的一块是每轮少付
     * 约 4 万个全价输入 token（缓存读价约输入价 1/10）。
     *
     * <p><b>模型读到的文字一字不变</b>，变的只是消息边界：第一条 = 标记之前，第二条 = 标记之后。
     * 易变段为空白时不拆（不发空 system 消息），退化成 {@link #stripVolatileSeparator}。
     *
     * <p>适用范围见 {@link #splitsVolatileSystem}。
     */
    static List<ChatMessage> splitVolatileSystem(List<ChatMessage> messages) {
        if (messages == null) return null;
        String sep = ContextAssemblerService.SYSTEM_VOLATILE_SEPARATOR;
        List<ChatMessage> out = null;
        // 每拆开一条就往后挪一位。**不能用 out.indexOf(m) 去定位**：两条正文相同的 system
        // 消息在 equals 下不可区分，indexOf 会命中前一条，把内容改到别人头上。
        int inserted = 0;
        for (int i = 0; i < messages.size(); i++) {
            ChatMessage m = messages.get(i);
            if (!(m instanceof dev.langchain4j.data.message.SystemMessage sm)) continue;
            String text = sm.text();
            if (text == null) continue;
            int at = text.indexOf(sep);
            if (at < 0) continue;
            String stable = text.substring(0, at);
            String volatilePart = text.substring(at + sep.length());
            if (out == null) out = new java.util.ArrayList<>(messages);
            int idx = i + inserted;
            if (volatilePart.isBlank() || stable.isBlank()) {
                // 有一半是空的就别拆：空 system 消息是白送的报文噪音，而且有的供应商会拒
                out.set(idx, dev.langchain4j.data.message.SystemMessage.from(text.replace(sep, "")));
                continue;
            }
            out.set(idx, dev.langchain4j.data.message.SystemMessage.from(stable));
            out.add(idx + 1, dev.langchain4j.data.message.SystemMessage.from(volatilePart));
            inserted++;
        }
        return out == null ? messages : out;
    }

    /**
     * 逐个实测过「接受两条 system 消息、且确实读得到第二条」的模型（dev-board#750）。
     *
     * <p><b>这是一份实测名单，不是推导出来的规则</b>：判错的代价是 400 打掉用户一整轮对话，
     * 而收益只是省点钱，所以口径是「没有正面证据就不拆」。
     *
     * <p>2026-09-21 探针（直连 openrouter.ai，每个模型一次请求、不预热；
     * 请求 = 稳定 system + 第二条 system（内含只出现在那里的事实「2031年」）+ 问那个事实）：
     * <pre>
     *   deepseek/deepseek-v4-flash    200  答出 2031   放行
     *   deepseek/deepseek-v4-pro      200  答出 2031   放行
     *   z-ai/glm-5.2                  200  答出 2031   放行
     *   moonshotai/kimi-k2.6          200  答出 2031   放行
     *   moonshotai/kimi-k3            200  答出 2031   放行
     *   bytedance-seed/seed-2.0-lite  200  答出 2031   放行
     *   minimax/minimax-m3            200  答出 2031   放行
     *   x-ai/grok-4.5                 200  答出 2031   放行
     *   openai/gpt-5.6-terra          403  —           不放行（见下）
     *   google/gemini-3.6-flash       403  —           不放行（见下）
     * </pre>
     *
     * <p>那两个 403 的原文是 {@code "This model is not available in your region."}——
     * <b>是本机出口被地域拦，不是拒收多条 system</b>（单条 system 的最小请求同样 403，
     * 换走本机系统代理仍 403）。也就是说它们是<b>「未能验证」而不是「验证失败」</b>，
     * 按「没有正面证据就不拆」一律退回拼接。
     *
     * <h3>2026-09-22 复验（dev-board#812 K32 ④）：两条都能连上了，但仍然不加</h3>
     * 本机出口的地域拦截已经没有了，两个候选<b>都通过了接受性探针</b>
     * （HTTP 200 + 答得出只写在第二条 system 里的事实，见
     * {@code MultiSystemSplitLiveProbeTest}，可用
     * {@code RUN_LIVE_MODEL_CHECK=1 OPENROUTER_API_KEY=… mvn test -Dtest=MultiSystemSplitLiveProbeTest} 重跑）。
     *
     * <p><b>但名单的判据不是「能不能拆」，而是「拆了省不省钱」</b>，于是补了一次
     * A/B 缓存对拍（56260 字符稳定段 + 每轮变化的易变段，各 4 轮，读
     * {@code usage.prompt_tokens_details.cached_tokens}）：
     * <pre>
     *   openai/gpt-5.6-terra     A 拼接 cached=0,0,0,0          B 拆开 cached=0,0,0,0
     *                            （prompt 12261 vs 12266：上游确实看到了两条消息，但两种形态都不缓存）
     *   google/gemini-3.6-flash  A 拼接 cached=0,8170,8170,8170 B 拆开 cached=8170,8170,8170,8170
     *                            （prompt 两种形态都是 13801——<b>逐 token 相同</b>，
     *                              证实 OpenRouter 把多条 system 合并成了一个 system_instruction，
     *                              拆开在线上是一个不折不扣的空操作）
     * </pre>
     * 结论：两条都是<b>零收益</b>，一个还要多付几个 token 的消息信封。
     * 「没有正面证据就不拆」这条口径对它们依然成立——只是从前是「连不上所以不知道」，
     * 现在是「连上了，量过了，确实没用」。Google 那条原本推测性的理由
     * （原生接口只有一个 {@code system_instruction}）也由 prompt_tokens 完全相等得到了证实。
     *
     * <p>要改变这个结论，需要的是新的 A/B 数字而不是又一次接受性探针。
     *
     * <p>Anthropic / Qwen 不在此列是另一回事：它们走显式断点（{@link #markSystemForCaching}），
     * system 已经被拆成两个 content block，再动消息边界是多此一举——
     * {@link #splitsVolatileSystem} 里那句提前返回就是为此。
     */
    private static final java.util.Set<String> VERIFIED_MULTI_SYSTEM = java.util.Set.of(
            "deepseek/deepseek-v4-flash",
            "deepseek/deepseek-v4-pro",
            "z-ai/glm-5.2",
            "moonshotai/kimi-k2.6",
            "moonshotai/kimi-k3",
            "bytedance-seed/seed-2.0-lite",
            "minimax/minimax-m3",
            "x-ai/grok-4.5");

    /**
     * 这个模型走不走「第二条 system 消息」那条路。
     *
     * <p>判据只有一条：{@link #VERIFIED_MULTI_SYSTEM} 里逐个实测过的才放行。白名单之外的 id
     * （自配的 {@code ai.auxModel} / {@code ai.subagentModel}、故障转移链上的新型号、
     * {@code :beta} 变体）一律退回拼接——形态未知就不赌。
     */
    static boolean splitsVolatileSystem(String modelId) {
        if (modelId == null || requiresExplicitPromptCache(modelId)) return false;
        return VERIFIED_MULTI_SYSTEM.contains(modelId);
    }

    /**
     * 从 usage 节点读缓存 token 数，没有任何缓存字段时返回 null。
     *
     * <p>两套字段名都认：OpenRouter 统一成 {@code prompt_tokens_details.cached_tokens} /
     * {@code cache_write_tokens}，而部分供应商直通时会露出 Anthropic 原生的
     * {@code cache_read_input_tokens} / {@code cache_creation_input_tokens}。
     * 这些字段 openai4j 0.23 的 {@code Usage} 一个都没有（只有 completion_tokens_details），
     * 所以只能在原始 JSON 上读。
     */
    record CacheUsage(int promptTokens, int cachedTokens, int cacheWriteTokens) {
    }

    /** 一次调用最多记多少美元；超过就当读错了（复审 12 R12-3）。 */
    static final java.math.BigDecimal MAX_PROVIDER_COST = java.math.BigDecimal.valueOf(100_000);
    /** 数字字符串最长多少字符。 */
    static final int MAX_COST_TEXT = 32;
    /** 列的小数位数（token_usage.provider_cost DECIMAL(20,10)）；更细的向上取整，绝不往下截。 */
    static final int PROVIDER_COST_SCALE = 10;
    private static final java.util.regex.Pattern PLAIN_DECIMAL = java.util.regex.Pattern.compile("^\\d{1,6}(?:\\.\\d{1,20})?$");

    /**
     * 最后一个流事件里 {@code usage.cost}（OpenRouter：本次调用记到账上的金额，美元）。可以没有、为 null、为数字或
     * 数字字符串。以下一律当没有（返回 null）：负数、非有限数、读不出的；字符串不是普通小数（不认指数写法）或超过
     * {@value #MAX_COST_TEXT} 字符；数值超过 10 万美元（复审 12 R12-3）；这一块带了 token 数却报 0（复审 12 R12-1）。
     * 小数位超过列宽的向上取整到 {@value #PROVIDER_COST_SCALE} 位。不会抛异常。
     */
    static java.math.BigDecimal providerCostOf(JsonNode usage) {
        if (usage == null || !usage.isObject()) return null;
        JsonNode cost = usage.get("cost");
        if (cost == null || cost.isNull()) return null;
        java.math.BigDecimal value;
        try {
            if (cost.isNumber()) {
                if ((cost.isDouble() || cost.isFloat()) && !Double.isFinite(cost.doubleValue())) return null;
                value = cost.decimalValue();
                // 整数位过多（含 1e1000000000 这类指数）在任何缩放之前就拒掉：比较只看位数，不分配大数
                if (value.precision() - value.scale() > 6) return null;
            } else if (cost.isTextual()) {
                String text = cost.asText().trim();
                if (text.length() > MAX_COST_TEXT || !PLAIN_DECIMAL.matcher(text).matches()) return null;
                value = new java.math.BigDecimal(text);
            } else {
                return null;
            }
            if (value.signum() < 0 || value.compareTo(MAX_PROVIDER_COST) > 0) return null;
            if (value.signum() == 0 && hasTokens(usage)) return null;   // 有 token 却报 0：不是实扣，退回估算
            return value.scale() > PROVIDER_COST_SCALE ? value.setScale(PROVIDER_COST_SCALE, java.math.RoundingMode.CEILING) : value;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean hasTokens(JsonNode usage) {
        return usage.path("prompt_tokens").asLong(0) > 0 || usage.path("completion_tokens").asLong(0) > 0;
    }

    /** 直连 OpenRouter（主机是 openrouter.ai）且不是国内网关凭据：只有它的 usage.cost 是本次实扣。 */
    static boolean reportsProviderCost(String apiKey, String baseUrl) {
        if (apiKey != null && apiKey.startsWith("awdai_")) return false;
        try {
            String host = baseUrl == null ? null : java.net.URI.create(baseUrl.trim()).getHost();
            return host != null && (host.equalsIgnoreCase("openrouter.ai") || host.toLowerCase(java.util.Locale.ROOT).endsWith(".openrouter.ai"));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static CacheUsage cacheUsageOf(JsonNode usage) {
        if (usage == null || !usage.isObject()) return null;
        JsonNode details = usage.path("prompt_tokens_details");
        JsonNode read = details.get("cached_tokens");
        if (read == null) read = usage.get("cache_read_input_tokens");
        JsonNode write = details.get("cache_write_tokens");
        if (write == null) write = usage.get("cache_creation_input_tokens");
        if (read == null && write == null) return null;
        return new CacheUsage(
                usage.path("prompt_tokens").asInt(0),
                read == null ? 0 : read.asInt(0),
                write == null ? 0 : write.asInt(0));
    }

    /**
     * 正文里的 DeepSeek DSML 工具调用（dev-board#2224）：下发过的工具还原成原生调用、追加在已有调用之后，
     * 其余改写成本协议的文本调用；正文没有 DSML 时原样返回。
     */
    static dev.langchain4j.model.output.Response<AiMessage> withDsmlCalls(
            dev.langchain4j.model.output.Response<AiMessage> response, java.util.Set<String> offeredTools) {
        AiMessage message = response.content();
        if (message != null && QwenToolCalls.mayContain(message.text())) {
            // Qwen 模板写进正文的调用（dev-board#2867）：与原生调用完全相同的是回声，拿掉；不同的留给编排器告诉模型没做
            String clean = QwenToolCalls.rewrite(message.text(),
                    message.hasToolExecutionRequests() ? message.toolExecutionRequests() : List.of());
            if (!clean.equals(message.text())) {
                log.info("Rewrote Qwen tool call text: {} chars of text left", clean.length());
                message = !message.hasToolExecutionRequests() ? AiMessage.from(clean)
                        : clean.isBlank() ? AiMessage.from(message.toolExecutionRequests())
                        : AiMessage.from(clean, message.toolExecutionRequests());
                response = dev.langchain4j.model.output.Response.from(message, response.tokenUsage(), response.finishReason());
            }
        }
        if (message == null || !DsmlToolCalls.mayContain(message.text())) return response;
        // 同一条消息已有原生调用：正文里的 DSML 一个都不还原，免得同一调用执行两遍；不同的那些留成文字，编排器会说没做
        DsmlToolCalls.Rewritten r = message.hasToolExecutionRequests()
                ? new DsmlToolCalls.Rewritten(DsmlToolCalls.besideNative(message.text(), message.toolExecutionRequests()), List.of())
                : DsmlToolCalls.rewrite(message.text(), offeredTools);
        if (!r.changed(message.text())) return response;
        List<dev.langchain4j.agent.tool.ToolExecutionRequest> requests = new java.util.ArrayList<>();
        if (message.hasToolExecutionRequests()) requests.addAll(message.toolExecutionRequests());
        int i = 0;
        for (DsmlToolCalls.Call call : r.nativeCalls()) {
            requests.add(dev.langchain4j.agent.tool.ToolExecutionRequest.builder()
                    .id("dsml_" + (i++) + "_" + Long.toHexString(System.nanoTime()))
                    .name(call.name()).arguments(call.argsJson()).build());
        }
        String text = r.text().isBlank() ? null : r.text();
        AiMessage rewritten = requests.isEmpty() ? AiMessage.from(r.text())
                : text == null ? AiMessage.from(requests) : AiMessage.from(text, requests);
        log.info("Rewrote DeepSeek DSML tool call text: {} native, {} chars of text left",
                r.nativeCalls().size(), r.text().length());
        return dev.langchain4j.model.output.Response.from(rewritten, response.tokenUsage(), response.finishReason());
    }

    /** 一次调用的流状态：SSE 行协议 + 终态幂等。 */
    private static final class StreamSession {
        private final StreamingResponseHandler<AiMessage> handler;
        private final ReasoningStreamingHandler reasoningHandler;
        private final OpenAiStreamingResponseBuilder builder = new OpenAiStreamingResponseBuilder();
        private final AtomicBoolean settled = new AtomicBoolean(false);
        private TokenUsage reportedUsage;
        private final boolean privateWriting;
        /** 上游供应商每轮只报一次（每个分片都带同一个值）。 */
        private volatile boolean providerReported;
        /** 本次请求的上游供应商（换家重发时拿它去 ignore）；拿不到是 null。 */
        volatile String provider;
        /** 是否已收到过正文或思考（真字节）；换家重发不掐已经开始出字的流。 */
        volatile boolean sawContent;
        /** 本次请求下发的工具名：DSML 里点到的这些还原成原生调用（dev-board#2224）。 */
        private java.util.Set<String> offeredTools = java.util.Set.of();
        /** DeepSeek 写进正文的 DSML 工具调用：流式时整块扣住，不给用户看协议原文（dev-board#2224）。 */
        private DsmlToolCalls.StreamFilter dsml = new DsmlToolCalls.StreamFilter(java.util.Set.of());

        /** Qwen 模板写进正文的调用，同样整块扣住（dev-board#2867）。 */
        private final QwenToolCalls.StreamFilter qwen = new QwenToolCalls.StreamFilter();

        void offerTools(List<ToolSpecification> specs) {
            java.util.Set<String> names = new java.util.HashSet<>();
            if (specs != null) for (ToolSpecification s : specs) names.add(s.name());
            offeredTools = java.util.Collections.unmodifiableSet(names);
            dsml = new DsmlToolCalls.StreamFilter(offeredTools);
        }

        /** 让本会话静默：之后的数据与终态一概不转给 handler。已到终态时返回 false。 */
        boolean supersede() {
            return settled.compareAndSet(false, true);
        }

        void noteProvider(String name) {
            if (providerReported || name == null || name.isBlank()) return;
            providerReported = true;
            provider = name.trim();
            if (reasoningHandler != null) reasoningHandler.onProvider(provider);
        }

        /** Run once, when the first part of an answer arrives (a provider took the request). */
        volatile Runnable onAnswer;

        /** Q24 国际：OpenRouter 的生成 id 记到本轮标记下（只在内存里），之后按 id 查实扣金额。null = 不记。 */
        volatile String generationTag;
        volatile boolean platformChannel;
        volatile Object payer;
        /** 这条流来自直连 OpenRouter：读 usage.cost（dev-board#2512）。 */
        volatile boolean providerCost;
        /** 最后一个 usage 块里的 cost（已核过范围）；收尾时报给 handler。 */
        private volatile java.math.BigDecimal lastProviderCost;
        private volatile boolean generationReported;
        /** 以下四项只用于日志（零留存拒绝、服务商报错）。 */
        volatile String modelForLog;
        volatile long sentAtNanos;
        volatile int requestChars;
        private final boolean ownAccount;
        volatile String responseId;

        StreamSession(StreamingResponseHandler<AiMessage> handler, boolean privateWriting) {
            this(handler, privateWriting, false);
        }

        StreamSession(StreamingResponseHandler<AiMessage> handler, boolean privateWriting, boolean ownAccount) {
            this.handler = handler;
            this.privateWriting = privateWriting;
            this.ownAccount = ownAccount;
            this.reasoningHandler = handler instanceof ReasoningStreamingHandler rh ? rh : null;
        }

        boolean consume(BufferedSource source) throws IOException {
            StringBuilder data = new StringBuilder();
            String line;
            while ((line = source.readUtf8Line()) != null) {
                if (settled.get()) return false;
                if (line.isEmpty()) {
                    if (data.length() > 0) {
                        boolean done = dispatch(data.toString());
                        data.setLength(0);
                        if (done) return !settled.get();
                    }
                    continue;
                }
                if (line.charAt(0) == ':') {
                    // SSE 注释行：OpenRouter 的 ": OPENROUTER PROCESSING" 保活
                    if (reasoningHandler != null) reasoningHandler.onKeepAlive();
                    continue;
                }
                if (line.startsWith("data:")) {
                    if (data.length() > 0) data.append('\n');
                    data.append(line.substring(5).trim());
                }
                // event:/id:/retry: 行在 chat completions 流里不出现，忽略
            }
            if (data.length() > 0 && dispatch(data.toString())) return !settled.get();
            // 没等到 [DONE] 就 EOF：与 okhttp-sse 的 onClosed 行为一致，按已收到的内容收尾
            return !settled.get();
        }

        /** 返回 true 表示流已终结（[DONE] 或错误），调用方停止读取。 */
        private boolean dispatch(String payload) {
            if ("[DONE]".equals(payload)) {
                return true;
            }
            JsonNode root;
            try {
                root = LENIENT.readTree(payload);
            } catch (IOException e) {
                if (ownAccount) {
                    fail(new IOException("Malformed SSE event"));
                    return true;
                }
                if (privateWriting) log.warn("Unparseable writing SSE chunk ignored");
                else log.warn("Unparseable SSE chunk ignored: {}", LogSafe.chars(payload));
                return false;
            }
            if (ownAccount && (root == null || !root.isObject())) {
                fail(new IOException("Malformed SSE event"));
                return true;
            }
            // OpenRouter 会在 HTTP 200 之后用 data 事件送上游错误（{"error":{"code":429,...}}），
            // 不认这一形态的话本轮会按空回复静默收尾
            JsonNode error = root.get("error");
            if (error != null && error.isObject() && !root.has("choices")) {
                int code = error.path("code").isInt() ? error.path("code").asInt() : 500;
                fail(new OpenAiHttpException(code, payload));
                return true;
            }
            ChatCompletionResponse chunk;
            JsonNode effectiveRoot = root;
            try {
                if (ownAccount) {
                    ObjectNode sanitized = sanitizeOwnAccountChunk(root);
                    effectiveRoot = sanitized;
                    chunk = LENIENT.treeToValue(sanitized, ChatCompletionResponse.class);
                } else {
                    chunk = LENIENT.readValue(payload, ChatCompletionResponse.class);
                }
            } catch (IOException e) {
                if (ownAccount) {
                    fail(new IOException("Malformed SSE chunk"));
                    return true;
                }
                if (privateWriting) log.warn("Writing SSE chunk does not fit ChatCompletionResponse, ignored");
                else log.warn("SSE chunk does not fit ChatCompletionResponse, ignored: {}", LogSafe.chars(payload));
                return false;
            }
            if (!generationReported && generationTag != null) {
                generationReported = true;
                JsonNode gid = root.get("id");
                TurnGenerations.platformCall(generationTag, gid == null ? null : gid.textValue(), payer);
                // 与非流式监听同口径（#2274 评审 S7）：拿不到生成 id 的那一轮，金额标成查不全
            }
            if (!providerReported) {
                // 分片顶层的 provider：排在内容回调之前，TTFT 那条日志才能带上它
                JsonNode p = root.get("provider");
                if (p != null && p.isTextual()) noteProvider(p.asText());
            }
            builder.append(chunk);
            if (!appendToolCallsBesideContent(effectiveRoot)) {
                return true;
            }
            JsonNode usage = effectiveRoot.path("usage");
            if (usage.path("prompt_tokens").isIntegralNumber() && usage.path("completion_tokens").isIntegralNumber()) {
                int input = usage.path("prompt_tokens").asInt(), output = usage.path("completion_tokens").asInt();
                if (input >= 0 && output >= 0) reportedUsage = new TokenUsage(input, output);
            }
            List<ChatCompletionChoice> choices = chunk.choices();
            if (choices != null && !choices.isEmpty()) {
                Runnable answered = onAnswer;
                if (answered != null) {
                    onAnswer = null;
                    answered.run();
                }
                Delta delta = choices.get(0).delta();
                if (delta != null && delta.content() != null) {
                    if (!delta.content().isEmpty()) sawContent = true;
                    String visible = qwen.feed(dsml.feed(delta.content()));
                    // 扣下的 DSML 也是模型在出的真字节：报给看门狗，长参数不被当成断供
                    if (visible.length() < delta.content().length() && reasoningHandler != null) {
                        reasoningHandler.onToolCallDelta();
                    }
                    handler.onNext(visible);
                }
                if (delta != null && delta.toolCalls() != null && !delta.toolCalls().isEmpty() && reasoningHandler != null) {
                    reasoningHandler.onToolCallDelta();
                }
            }
            if (reasoningHandler != null) {
                String reasoning = reasoningDeltaOf(root);
                if (reasoning != null && !reasoning.isEmpty()) {
                    sawContent = true;
                    reasoningHandler.onReasoning(reasoning);
                }
                // usage 只在最后一个 chunk（choices 为空）上出现，所以这里不会重复回调
                CacheUsage cache = (ownAccount && !effectiveRoot.has("usage"))
                        ? null : cacheUsageOf(root.get("usage"));
                if (cache != null) {
                    reasoningHandler.onCacheUsage(
                            cache.promptTokens(), cache.cachedTokens(), cache.cacheWriteTokens());
                }
            }
            // dev-board#2512：OpenRouter 的本次实扣，只给直连 OpenRouter 的通道（国内网关与别的兼容端点不报）。
            // 记最后一个 usage 块里的值（复审 12 F12-2：后面的块没带 cost 就作废前面的），收尾时报一次
            JsonNode usageBlock = root.get("usage");
            if (providerCost && usageBlock != null && usageBlock.isObject()) {
                try {
                    lastProviderCost = providerCostOf(usageBlock);
                } catch (RuntimeException ignored) {
                    lastProviderCost = null;   // 读不了就当没有：绝不影响这一轮
                }
            }
            return false;
        }

        /**
         * langchain4j 0.36 的 {@code OpenAiStreamingResponseBuilder.append} 见到 {@code delta.content} 非 null
         * 就收下正文直接 return，同一分片里的 {@code tool_calls} 被丢掉。百炼 qwen 的每个工具调用分片都带
         * {@code "content":""}（2026-11-11 实录），于是整条工具调用消失、本轮按「只说了一句话」收尾。
         * 两者同在时，把去掉 content 的同一分片再 append 一次，工具调用照常按 index 拼装。
         */
        private boolean appendToolCallsBesideContent(JsonNode root) {
            JsonNode delta = root.path("choices").path(0).path("delta");
            JsonNode content = delta.get("content");
            JsonNode toolCalls = delta.get("tool_calls");
            if (content == null || content.isNull() || toolCalls == null || !toolCalls.isArray() || toolCalls.isEmpty()) return true;
            ObjectNode copy = root.deepCopy();
            ((ObjectNode) copy.path("choices").path(0).path("delta")).remove("content");
            try {
                builder.append(LENIENT.treeToValue(copy, ChatCompletionResponse.class));
            } catch (IOException e) {
                if (ownAccount) {
                    fail(new IOException("Malformed SSE tool call"));
                    return false;
                }
                log.warn("Tool-call part of SSE chunk could not be read, ignored");
            }
            return true;
        }

        /** OpenRouter 统一成 {@code delta.reasoning}；各家原生兼容端点多用 {@code reasoning_content}。 */
        static String reasoningDeltaOf(JsonNode root) {
            JsonNode delta = root.path("choices").path(0).path("delta");
            if (delta.isMissingNode()) return null;
            JsonNode r = delta.get("reasoning");
            if (r == null || r.isNull()) r = delta.get("reasoning_content");
            return r == null || !r.isTextual() ? null : r.asText();
        }

        /**
         * Own-account SSE chunk sanitizer: strictly validates critical fields (choices/delta/content/tool_calls/
         * index/function.name/function.arguments) while stripping or normalizing unused fields whose types often
         * diverge across custom/relay OpenAI-compatible services (created, system_fingerprint, usage details,
         * delta.role, tool_calls[].type). Never called on the official channel.
         */
        private static ObjectNode sanitizeOwnAccountChunk(JsonNode root) throws IOException {
            if (!(root instanceof ObjectNode original)) {
                throw new IOException("Malformed SSE event");
            }
            JsonNode choicesNode = original.get("choices");
            if (choicesNode != null && !choicesNode.isNull()) {
                if (!choicesNode.isArray()) {
                    throw new IOException("Malformed SSE choices");
                }
                for (JsonNode choice : choicesNode) {
                    if (choice == null || !choice.isObject()) {
                        throw new IOException("Malformed SSE choice");
                    }
                    JsonNode delta = choice.get("delta");
                    if (delta != null && !delta.isNull()) {
                        if (!delta.isObject()) {
                            throw new IOException("Malformed SSE delta");
                        }
                        JsonNode content = delta.get("content");
                        if (content != null && !content.isNull() && !content.isTextual()) {
                            throw new IOException("Malformed SSE content");
                        }
                        JsonNode toolCalls = delta.get("tool_calls");
                        if (toolCalls != null && !toolCalls.isNull()) {
                            if (!toolCalls.isArray()) {
                                throw new IOException("Malformed SSE tool_calls");
                            }
                            for (JsonNode tc : toolCalls) {
                                if (tc == null || !tc.isObject()) {
                                    throw new IOException("Malformed SSE tool_call");
                                }
                                JsonNode idx = tc.get("index");
                                if (idx != null && !idx.isNull() && (!idx.isIntegralNumber() || !idx.canConvertToInt())) {
                                    throw new IOException("Malformed SSE tool_call index");
                                }
                                JsonNode fn = tc.get("function");
                                if (fn != null && !fn.isNull()) {
                                    if (!fn.isObject()) {
                                        throw new IOException("Malformed SSE tool_call function");
                                    }
                                    JsonNode fnName = fn.get("name");
                                    if (fnName != null && !fnName.isNull() && !fnName.isTextual()) {
                                        throw new IOException("Malformed SSE tool_call function.name");
                                    }
                                    JsonNode fnArgs = fn.get("arguments");
                                    if (fnArgs != null && !fnArgs.isNull() && !fnArgs.isTextual()) {
                                        throw new IOException("Malformed SSE tool_call function.arguments");
                                    }
                                }
                            }
                        }
                    }
                }
            }

            ObjectNode copy = original.deepCopy();
            copy.remove("created");
            copy.remove("system_fingerprint");

            JsonNode rawUsage = copy.get("usage");
            if (rawUsage != null) {
                ObjectNode cleanUsage = sanitizeOwnAccountUsage(rawUsage);
                if (cleanUsage == null) {
                    copy.remove("usage");
                } else {
                    copy.set("usage", cleanUsage);
                }
            }

            JsonNode copyChoices = copy.get("choices");
            if (copyChoices != null && copyChoices.isArray()) {
                for (JsonNode choice : copyChoices) {
                    JsonNode deltaNode = choice.get("delta");
                    if (deltaNode instanceof ObjectNode deltaObj) {
                        JsonNode role = deltaObj.get("role");
                        if (role != null && !role.isNull()) {
                            if (role.isTextual()) {
                                String lowered = role.asText().toLowerCase(java.util.Locale.ROOT);
                                if (VALID_OPENAI_ROLES.contains(lowered)) {
                                    deltaObj.put("role", lowered);
                                } else {
                                    deltaObj.remove("role");
                                }
                            } else {
                                deltaObj.remove("role");
                            }
                        }
                        JsonNode tcs = deltaObj.get("tool_calls");
                        if (tcs != null && tcs.isArray()) {
                            for (JsonNode tc : tcs) {
                                if (tc instanceof ObjectNode tcObj) {
                                    JsonNode typeNode = tcObj.get("type");
                                    if (typeNode != null && !typeNode.isNull()) {
                                        tcObj.put("type", "function");
                                    }
                                }
                            }
                        }
                    }
                }
            }
            return copy;
        }

        private static ObjectNode sanitizeOwnAccountUsage(JsonNode rawUsage) {
            if (rawUsage == null || !rawUsage.isObject()) return null;
            JsonNode prompt = rawUsage.get("prompt_tokens");
            JsonNode completion = rawUsage.get("completion_tokens");
            if (prompt == null || !prompt.isIntegralNumber() || !prompt.canConvertToInt() || prompt.asInt() < 0) {
                return null;
            }
            if (completion == null || !completion.isIntegralNumber() || !completion.canConvertToInt() || completion.asInt() < 0) {
                return null;
            }
            ObjectNode clean = COMPACT.createObjectNode();
            clean.put("prompt_tokens", prompt.asInt());
            clean.put("completion_tokens", completion.asInt());
            JsonNode total = rawUsage.get("total_tokens");
            if (total != null && total.isIntegralNumber() && total.canConvertToInt() && total.asInt() >= 0) {
                clean.put("total_tokens", total.asInt());
            }
            return clean;
        }

        private void complete() {
            if (!settled.compareAndSet(false, true)) return;
            dev.langchain4j.model.output.Response<AiMessage> response;
            try {
                response = builder.build();
                if (platformChannel) TurnGenerations.finished(generationTag, response != null && response.tokenUsage() != null
                        ? response.tokenUsage() : reportedUsage);
            } catch (Exception e) {
                // settled is already true: calling fail() here would silently discard this terminal.
                handler.onError(new EmptyResponseException(reportedUsage));
                return;
            }
            String held = qwen.feed(dsml.finish()) + qwen.finish();
            if (!held.isEmpty()) handler.onNext(held);
            if (response != null) response = withDsmlCalls(response, offeredTools);
            // 先于下面的空回答判定：空回答照样计费，交办的估算也要这个数（dev-board#2894）
            if (providerCost && lastProviderCost != null && reasoningHandler != null) {
                try {
                    reasoningHandler.onProviderCost(lastProviderCost);
                } catch (RuntimeException ignored) {
                    // 只影响交办的估算；这一轮照常收尾
                }
            }
            if (response == null || response.content() == null
                    || ((response.content().text() == null || response.content().text().isBlank())
                        && !response.content().hasToolExecutionRequests())) {
                handler.onError(new EmptyResponseException(reportedUsage));
                return;
            }
            handler.onComplete(response);
        }

        void fail(Throwable t) {
            if (!settled.compareAndSet(false, true)) return;
            // 零留存拒绝每次记一行（#2274 复审 S-c）：聊天（含故障转移关闭）与后台一次性调用都经这里；只记模型，无内容
            if (t instanceof OpenAiHttpException h && h.code() == 404
                    && LlmErrorClassifier.looksLikeDataPolicyRefusal(h.getMessage())) {
                log.warn("Zero-data-retention refusal (no ZDR endpoint available): model={}", modelForLog);
            }
            if (t instanceof OpenAiHttpException h) {
                log.warn("Model call refused: model={} kind={} refusal={} provider={} ms={} requestChars={} {}", modelForLog,
                        LlmErrorClassifier.classify(t), LlmErrorClassifier.refusal(h.getMessage()),
                        LogSafe.provider(provider),
                        (System.nanoTime() - sentAtNanos) / 1_000_000L, requestChars,
                        LogSafe.upstream(h.code(), h.getMessage(), responseId));
            }
            handler.onError(t);
        }
    }
}
