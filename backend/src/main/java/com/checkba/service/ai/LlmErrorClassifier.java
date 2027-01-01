// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import java.util.Locale;

/**
 * LLM 调用失败的分类与重试策略（对标 OpenHands：RATE_LIMITED 与 ERROR 分开计状态）。
 *
 * <p>分开的理由是退避窗口不同：429 的限流窗口按分钟计，用 5xx 那套 8/16/32s 退避会在
 * 窗口内连撞三次、把重试预算白白烧光（OpenHands PR#6557 的教训），所以限流走 30/60s。
 * 模型下线（404「No endpoints found」，PR#144 踩过）重试多少次都不会好，直接交给故障转移换模型。
 *
 * <p>REGION_BLOCKED 是 403 的一个子类：OpenRouter 对国际模型在境内网络会返回
 * 403「This model is not available in your region」。以前它和 key 失效、额度禁用一起被归成
 * FATAL，而 FATAL 不允许故障转移，用户只能拿到一条英文的「执行中断」且没有任何重试入口。
 * 单列出来的前提是**不整体放宽 403**——key 失效/额度禁用也是 403，放宽会把它们带进换模型重试，
 * 变成重复扣费探测。
 */
public final class LlmErrorClassifier {

    /**
     * 区域拒绝的稳定标记，进 SSE error 载荷（见 {@link #taggedErrorMessage}）。
     *
     * <p>契约：前端 useAgentStream.js 用 includes 检测这个子串，命中就把上游英文原文换成中文引导。
     * 用 includes 而不是 startsWith，是因为 AgentOrchestrator 还会在前面拼「Stream Error: 」。
     */
    public static final String REGION_BLOCKED_MARKER = "AI_REGION_BLOCKED";

    /** 配额/余额耗尽的稳定标记（契约同 {@link #REGION_BLOCKED_MARKER}：前端 includes 检测换中文引导）。 */
    public static final String QUOTA_EXHAUSTED_MARKER = "AI_QUOTA_EXHAUSTED";

    /** 上下文超窗的稳定标记（契约同上；只在强制压缩重试也失败的终态才会出现在 error 载荷里）。 */
    public static final String CONTEXT_OVERFLOW_MARKER = "AI_CONTEXT_OVERFLOW";

    /**
     * 传输不可达的稳定标记（契约同上）：本机连不上模型网关（dev-board#602）。
     * 断网时上游给的原文往往只有一个主机名（UnknownHostException 的 getMessage() 就是
     * "openrouter.ai"），原样拼给用户等于没有信息。
     *
     * <p>两条进入路径，覆盖面不同，刻意不合并：
     * <ul>
     *   <li>{@link Kind#NETWORK_UNREACHABLE}（DNS/连接/路由三种决定性形态）——分类即带标记；</li>
     *   <li>{@link #isNetworkUnreachable}（再加上握手中断、读超时）——这两类仍按
     *       {@link Kind#TRANSIENT} 正常退避重试与故障转移（慢模型也会超时，误判成终局更贵），
     *       只在**终态载荷**上补标记：跑完整条链还是这个形态，那就是网络的锅。</li>
     * </ul>
     */
    public static final String NETWORK_UNREACHABLE_MARKER = "AI_NETWORK_UNREACHABLE";

    /**
     * 编排器内部一致性错误的稳定标记（契约同上）。
     *
     * <p>与上面三个不同，它不是 LLM 调用的错误分类——{@link #classify} 永远不会产出它，
     * 由 AgentOrchestrator 在 onComplete 回调的 catch 里直接拼上。存在的理由是那条路径
     * 原来把裸 Java 异常文本发给前端（「Callback Error: text cannot be null or blank」），
     * 用户既看不懂也无从处理。
     */
    public static final String INTERNAL_ERROR_MARKER = "AI_INTERNAL_ERROR";

    /**
     * 零留存拒绝（#2274，GM 2026-12-11）：OpenRouter 404「No endpoints found matching your data policy」——
     * 模型本身在，只是此刻没有满足零留存的端点。前端换成「暂时不可用，请重试或换一个模型」，不说「可能已下线」。
     */
    public static final String DATA_POLICY_UNAVAILABLE_MARKER = "AI_DATA_POLICY_UNAVAILABLE";

    /** 模型正常收了尾却没有给出回答（dev-board#2894，{@link Kind#EMPTY_ANSWER}）。 */
    public static final String EMPTY_ANSWER_MARKER = "AI_EMPTY_ANSWER";

    private LlmErrorClassifier() {
    }

    public enum Kind {
        /** 429 / rate limit：退避更长，盖过按分钟计的限流窗口 */
        RATE_LIMITED(2, 30),
        /** 5xx / 超时 / 断连：短退避快速重放 */
        TRANSIENT(3, 8),
        /** 模型下线或不可用（404）：重试无意义，直接换模型 */
        MODEL_UNAVAILABLE(0, 0),
        /**
         * 零留存端点此刻都不可用（404 + data policy）：不重试；故障转移只许换到同样强制零留存的模型
         * （{@link #requiresZeroRetentionFailover}），一个都没有就终态提示，绝不落到会留存提示的模型上。
         */
        DATA_POLICY_UNAVAILABLE(0, 0),
        /**
         * 流正常结束、没有正文也没有工具调用（dev-board#2894，{@code EmptyResponseException}）：这一次照样计费，
         * 所以不在同一模型上重试；编排器一轮只换一次模型，本轮已改过东西时不换。
         */
        EMPTY_ANSWER(0, 0),
        /** 地域拒绝（403 + 地域语义）：同一网络重试永远不会好，只能换到区域无关的模型 */
        REGION_BLOCKED(0, 0),
        /**
         * 配额/余额耗尽（402，或 4xx + 配额语义）：终局。很多服务商余额耗尽也回 429，
         * 但它不是限流——退避重试、换模型都是白烧（同一账户下换哪个模型都没钱），
         * 混进 RATE_LIMITED 会让用户盯着「限流等待中」干等两轮才拿到真实原因（对标 dsh：QUOTA 先于 429 判定）。
         */
        QUOTA_EXHAUSTED(0, 0),
        /**
         * 上下文超窗（400 + 上下文语义）：服务商已经证实消息栈装不下了。不退避重试
         * （原样重发必然再撞一次），也不走故障转移（备选模型窗口未必更大，且换模型不解决根因）；
         * 编排器对它有专用恢复通道——强制压缩消息栈、确实缩小了才同 depth 重放一次（对标 dsh context-overflow）。
         */
        CONTEXT_OVERFLOW(0, 0),
        /**
         * 本机连不上模型网关（DNS 解析不了 / 连接被拒 / 没有路由）：断网的决定性形态。
         *
         * <p>给 1 次 2 秒的重试，是因为网络可能下一秒就回来（切 Wi-Fi、VPN 重连）；
         * 不给三轮 8/16/32——没网的时候那只是让用户对着转圈等一分钟。
         * 不走故障转移：本机的 DNS/连接都不通，换哪个模型都是同一条死路，转移只会把用户
         * 再拖一轮（dev-board#602）。
         */
        NETWORK_UNREACHABLE(1, 2),
        /** 参数/鉴权错误等：重放也不会好，且可能重复扣费探测 */
        FATAL(0, 0);

        private final int maxRetries;
        private final int baseDelaySeconds;

        Kind(int maxRetries, int baseDelaySeconds) {
            this.maxRetries = maxRetries;
            this.baseDelaySeconds = baseDelaySeconds;
        }

        public boolean retryable() {
            return maxRetries > 0;
        }

        public int maxRetries() {
            return maxRetries;
        }

        /** 第 attempt 次重试（从 1 起）的退避秒数：指数退避，限流 30/60，瞬时 8/16/32。 */
        public long retryDelaySeconds(int attempt) {
            if (!retryable()) return 0;
            int capped = Math.max(1, Math.min(attempt, maxRetries));
            return (long) baseDelaySeconds << (capped - 1);
        }

        /**
         * 允许换模型继续。FATAL 不换（未知错误保守处理）；配额耗尽不换（同一账户换模型照样没钱，
         * 换了只是多一次必败的扣费探测）；上下文超窗不换（走专用的压缩重试通道，不走故障转移链）；
         * 本机不可达不换（DNS/连接都不通，换模型只是换一个同样连不上的主机名）。
         */
        public boolean failoverable() {
            return this != FATAL && this != QUOTA_EXHAUSTED && this != CONTEXT_OVERFLOW
                    && this != NETWORK_UNREACHABLE;
        }

        /**
         * 故障转移候选必须收窄成「区域无关」的模型（AllowedModels.Region.GLOBAL）。
         *
         * <p>区域拒绝下换一个同样是国际档的模型只会再撞一次 403，白花一次请求；
         * 接线在 AgentOrchestrator 挑候选的地方。
         */
        public boolean requiresRegionAgnosticFailover() {
            return this == REGION_BLOCKED;
        }

        /** 故障转移候选必须收窄成强制零留存的模型（ai.provider-routing.zdr-models）。 */
        public boolean requiresZeroRetentionFailover() {
            return this == DATA_POLICY_UNAVAILABLE;
        }

        /**
         * 给用户看的一句话原因（按应用语言二选一，进 SSE 文本流）。
         * enum 不是 Spring bean，语言经 {@link com.checkba.service.LangText} 静态桥取。
         * 英文措辞是谓语形态：拼进故障转移文案「Model "X" &lt;reason&gt;; …」要成句。
         */
        public String userFacingReason() {
            return switch (this) {
                case RATE_LIMITED -> com.checkba.service.LangText.of("触发了限流", "hit a rate limit");
                case MODEL_UNAVAILABLE -> com.checkba.service.LangText.of("当前不可用（可能已下线）",
                        "is currently unavailable (possibly retired)");
                case DATA_POLICY_UNAVAILABLE -> com.checkba.service.LangText.of("暂时不可用",
                        "is temporarily unavailable");
                case EMPTY_ANSWER -> com.checkba.service.LangText.of("没有给出回答", "gave no answer");
                case REGION_BLOCKED -> com.checkba.service.LangText.of("在当前网络环境不可用（服务商按地域拒绝）",
                        "is unavailable on the current network (rejected by the provider for this region)");
                case QUOTA_EXHAUSTED -> com.checkba.service.LangText.of("账户余额不足",
                        "ran out of account balance");
                case CONTEXT_OVERFLOW -> com.checkba.service.LangText.of("上下文超出模型窗口",
                        "exceeded the model's context window");
                case NETWORK_UNREACHABLE -> com.checkba.service.LangText.of(
                        "在本机连不上（网络不通）", "could not be reached from this machine (the network is down)");
                case TRANSIENT -> com.checkba.service.LangText.of("连续多次响应失败",
                        "failed to respond several times in a row");
                case FATAL -> com.checkba.service.LangText.of("调用失败", "failed to be called");
            };
        }
    }

    /**
     * 给 SSE error 载荷加机器可读标记：地域拒绝/配额耗尽/上下文超窗三类的上游原文都是英文，
     * 原样拼给用户等于没有信息，前端据标记换成中文引导（useAgentStream.js 用 includes 检测）。
     *
     * <p>其余分类原样返回，避免给既有文案引入噪声。
     */
    public static String taggedErrorMessage(Kind kind, String raw) {
        String body = raw == null ? "" : raw;
        if (body.startsWith(com.checkba.service.ai.own.OwnAiException.MARKER + ":")) {
            return body;
        }
        return switch (kind) {
            case REGION_BLOCKED -> REGION_BLOCKED_MARKER + ": " + body;
            case QUOTA_EXHAUSTED -> QUOTA_EXHAUSTED_MARKER + ": " + body;
            case CONTEXT_OVERFLOW -> CONTEXT_OVERFLOW_MARKER + ": " + body;
            case NETWORK_UNREACHABLE -> NETWORK_UNREACHABLE_MARKER + ": " + body;
            case DATA_POLICY_UNAVAILABLE -> DATA_POLICY_UNAVAILABLE_MARKER + ": " + body;
            case EMPTY_ANSWER -> EMPTY_ANSWER_MARKER + ": " + body;
            default -> body;
        };
    }

    /**
     * 带异常链的载荷标记（生产路径用这一个）。在 {@link #taggedErrorMessage(Kind, String)}
     * 之外多做一件事：地域/配额/超窗之外的失败，若异常链看着是「本机根本没连上模型网关」，
     * 补上 {@link #NETWORK_UNREACHABLE_MARKER}。
     *
     * <p>为什么要吃 Throwable 而不是 message：断网的判据在异常**类型**上
     * （UnknownHostException 的 getMessage() 只有一个主机名），只看字符串认不出来。
     *
     * @param kind 可为 null（取消分支等拿不到分类的路径），此时只做传输类判定
     */
    public static String taggedErrorMessage(Kind kind, Throwable err) {
        com.checkba.service.ai.own.OwnAiException own = findOwnAi(err);
        if (own != null) {
            return own.taggedMessage();
        }
        String raw = err == null || err.getMessage() == null ? "" : err.getMessage();
        if (kind != null) {
            String tagged = taggedErrorMessage(kind, raw);
            // 已经挂了标记的（地域/配额/超窗）不再叠第二个：前端是一条 includes 链，
            // 两个标记同时在会命中靠前的那条，把更准的原因盖掉
            if (!tagged.equals(raw)) return tagged;
        }
        return isNetworkUnreachable(err) ? NETWORK_UNREACHABLE_MARKER + ": " + raw : raw;
    }

    static com.checkba.service.ai.own.OwnAiException findOwnAi(Throwable err) {
        for (Throwable t = err; t != null; t = (t.getCause() == t ? null : t.getCause())) {
            if (t instanceof com.checkba.service.ai.own.OwnAiException own) return own;
        }
        return null;
    }

    private static Kind classifyOwnAi(com.checkba.service.ai.own.OwnAiException.Reason reason) {
        return switch (reason) {
            case RATE_LIMITED -> Kind.RATE_LIMITED;
            case BUSY -> Kind.TRANSIENT;
            case UNREACHABLE -> Kind.NETWORK_UNREACHABLE;
            case CONTEXT -> Kind.CONTEXT_OVERFLOW;
            case NO_BALANCE -> Kind.QUOTA_EXHAUSTED;
            case REGION -> Kind.REGION_BLOCKED;
            case MODEL_UNAVAILABLE -> Kind.MODEL_UNAVAILABLE;
            case NO_KEY, NOT_READY, INVALID_KEY, NO_ACCESS, REFUSED, OTHER -> Kind.FATAL;
        };
    }

    /**
     * 异常链里是否有「本机连不上对端」的证据（dev-board#602 断网现场的形态）。
     *
     * <p>收进来的四个类型：解析不了域名（UnknownHostException）、连接被拒/没有路由
     * （ConnectException / NoRouteToHostException）、TLS 握手被中途掐断
     * （SSLHandshakeException，断网时死代理的典型回声）、连接超时（SocketTimeoutException）。
     * 外加自家出站 HTTP 包装的「云端不可达」。
     *
     * <p>刻意不收 5xx 与限流：那些说明网络是通的、是对端在报错，让用户去「检查网络」是误导。
     * SocketTimeoutException 是这里最宽的一条（模型很慢也会超时），可接受的理由是这个标记
     * 只作用于**终态**载荷——走到那里说明退避重试与故障转移链都已经跑完还是不行。
     */
    public static boolean isNetworkUnreachable(Throwable err) {
        for (Throwable t = err; t != null; t = (t.getCause() == t ? null : t.getCause())) {
            if (t instanceof java.net.UnknownHostException
                    || t instanceof java.net.ConnectException
                    || t instanceof java.net.NoRouteToHostException
                    || t instanceof javax.net.ssl.SSLHandshakeException
                    || t instanceof java.net.SocketTimeoutException) {
                return true;
            }
            String msg = t.getMessage();
            if (msg != null && msg.contains("云端不可达")) return true;
            // Q19：连接在我们这头被掐断（Broken pipe / Connection reset）。传输层已经用同一个
            // 请求号重试过一次仍失败，才会走到终态：给「网络连不上」的引导，不给 Java 原文。
            if (t instanceof java.net.SocketException && msg != null
                    && (msg.contains("Broken pipe") || msg.contains("Connection reset"))) return true;
        }
        return false;
    }

    /**
     * OpenRouter refusing the model for our account: 403 "... violation of provider Terms Of Service"
     * (closed-weight models on the intl account). Stays FATAL for classification; the orchestrator's intl safety net reads this.
     */
    public static boolean isProviderTermsRefusal(Throwable err) {
        for (Throwable t = err; t != null; t = (t.getCause() == t ? null : t.getCause())) {
            String msg = t.getMessage();
            boolean tos = msg != null && msg.toLowerCase(Locale.ROOT).contains("terms of service");
            if (t instanceof dev.ai4j.openai4j.OpenAiHttpException http) return http.code() == 403 && tos;
            if (tos && msg.contains("403")) return true;
        }
        return false;
    }

    private static final java.util.regex.Pattern CAN_ONLY_AFFORD =
            java.util.regex.Pattern.compile("can only afford (\\d{1,9})", java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern LIMIT_SOURCE =
            java.util.regex.Pattern.compile("\"limit_source\"\\s*:\\s*\"([a-z_]{1,64})\"");

    /**
     * OpenRouter's up-front reservation refusal (402): "You requested up to M tokens, but can only afford N".
     * Returns N, or -1 when the text is not there. Reads a response body or an exception chain.
     */
    static int affordableTokens(String body) {
        if (body == null) return -1;
        java.util.regex.Matcher m = CAN_ONLY_AFFORD.matcher(body);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    static int affordableTokens(Throwable err) {
        for (Throwable t = err; t != null; t = (t.getCause() == t ? null : t.getCause())) {
            int n = affordableTokens(t.getMessage());
            if (n >= 0) return n;
        }
        return -1;
    }

    /**
     * {@code error.metadata.limit_source} of an OpenRouter 402: {@code openrouter_credits} = the account balance behind
     * the key (for the intl platform that is our account, not the user's wallet); {@code openrouter_key_limit} = the
     * key's own limit (the intl platform sets it from the user's wallet). Null when absent.
     */
    static String limitSource(Throwable err) {
        for (Throwable t = err; t != null; t = (t.getCause() == t ? null : t.getCause())) {
            String msg = t.getMessage();
            if (msg == null) continue;
            java.util.regex.Matcher m = LIMIT_SOURCE.matcher(msg);
            if (m.find()) return m.group(1);
        }
        return null;
    }

    /**
     * The balance of the account that pays for this request is too low: refused by the gateway (402) or already when its key
     * was fetched (409 no_credits). Our own OpenRouter account running dry is not that, and no user can top it up (dev-board#3010).
     */
    public static boolean isPayerBalance(Throwable err) {
        for (Throwable t = err; t != null; t = (t.getCause() == t ? null : t.getCause())) {
            if (t instanceof com.checkba.service.account.AccountException account) return "no_credits".equals(account.getReason());
        }
        return classify(err) == Kind.QUOTA_EXHAUSTED && !"openrouter_credits".equals(limitSource(err));
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper GATEWAY_ERROR_JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /**
     * Extracts the machine error code from our website gateway JSON payloads, supporting both the Next.js nested
     * format ({@code {"error":{"code":"usage_pending",...}}}, {@code lib/platform-ai/proxy.ts:39}) and nginx flat
     * format ({@code {"error":"service_unavailable",...}}, {@code deploy/nginx/unfinished.json}). Returns null when
     * absent or not a string code (for example OpenRouter numeric {@code "code":500}).
     */
    static String gatewayErrorCode(String body) {
        if (body == null) return null;
        int start = body.indexOf('{');
        int end = body.lastIndexOf('}');
        if (start < 0 || end <= start) return null;
        try {
            com.fasterxml.jackson.databind.JsonNode root = GATEWAY_ERROR_JSON.readTree(body.substring(start, end + 1));
            if (root == null || !root.isObject()) return null;
            com.fasterxml.jackson.databind.JsonNode error = root.get("error");
            if (error == null || error.isNull()) return null;
            if (error.isTextual()) {
                String code = error.asText().trim();
                return code.isEmpty() ? null : code.toLowerCase(Locale.ROOT);
            }
            if (error.isObject()) {
                com.fasterxml.jackson.databind.JsonNode codeNode = error.get("code");
                if (codeNode != null && codeNode.isTextual()) {
                    String code = codeNode.asText().trim();
                    return code.isEmpty() ? null : code.toLowerCase(Locale.ROOT);
                }
            }
            return null;
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Failures guaranteed to have happened before the request ever reached the gateway (offline, DNS failure,
     * connection refused, no route, TLS handshake failure, or TCP connect timeout).
     */
    public static boolean isUnsentConnectionFailure(Throwable err) {
        for (Throwable t = err; t != null; t = (t.getCause() == t ? null : t.getCause())) {
            if (t instanceof java.net.UnknownHostException
                    || t instanceof java.net.ConnectException
                    || t instanceof java.net.NoRouteToHostException
                    || t instanceof javax.net.ssl.SSLHandshakeException) {
                return true;
            }
            String msg = t.getMessage();
            if (msg != null) {
                if (msg.contains("云端不可达")) return true;
                if (msg.toLowerCase(Locale.ROOT).contains("connect timed out")) return true;
            }
        }
        return false;
    }

    /**
     * Our website gateway returned an uncertain outcome where the request may already have been accepted and processed
     * (dev-board#3172): HTTP 409 ({@code service_unavailable}, {@code request_already_submitted}, or
     * {@code request_id_conflict}), HTTP 503 ({@code usage_pending} or unfinished-response {@code service_unavailable}),
     * HTTP 502 ({@code upstream_failed}), mid-stream SSE error events mapped to HTTP 500 ({@code usage_pending} or
     * {@code upstream_failed}), or legacy nginx HTML {@code 405 Not Allowed} on POST. Other providers' 409/503/500
     * responses and own-AI accounts return false.
     */
    public static boolean isGatewayUncertainOutcome(Throwable err) {
        if (findOwnAi(err) != null) return false;
        for (Throwable t = err; t != null; t = (t.getCause() == t ? null : t.getCause())) {
            if (t instanceof dev.ai4j.openai4j.OpenAiHttpException http) {
                return isGatewayUncertainStatus(http.code(), http.getMessage());
            }
        }
        return false;
    }

    /**
     * For requests sent through our website gateway (dev-board#3172), failures where the request may already have
     * been accepted before failing: timeout, disconnect / mid-stream cut, 502/504, 408, usage_pending /
     * unfinished 503, mid-stream SSE usage_pending / upstream_failed, and gateway 409/405. Unsent failures
     * (offline, DNS, connect refused, no route, TLS handshake, connect timed out) return false so the user still
     * receives the network-check notice.
     */
    public static boolean isWebsiteGatewayUncertainFailure(Throwable err) {
        if (err == null || findOwnAi(err) != null) return false;
        if (isGatewayUncertainOutcome(err)) return true;
        if (isUnsentConnectionFailure(err)) return false;
        if (emptyAnswer(err) != null) return false;
        for (Throwable t = err; t != null; t = (t.getCause() == t ? null : t.getCause())) {
            if (t instanceof com.checkba.service.account.AccountException
                    || t instanceof ChatModelFactory.ModelNotConfiguredException
                    || t instanceof ChatModelFactory.RegionNotAllowedException) {
                return false;
            }
            if (t instanceof dev.ai4j.openai4j.OpenAiHttpException http) {
                int code = http.code();
                return code == 502 || code == 504 || code == 408
                        || isGatewayUncertainStatus(code, http.getMessage());
            }
        }
        for (Throwable t = err; t != null; t = (t.getCause() == t ? null : t.getCause())) {
            if (t instanceof java.net.SocketTimeoutException
                    || t instanceof java.util.concurrent.TimeoutException
                    || t instanceof java.io.InterruptedIOException
                    || t instanceof java.io.IOException) {
                return true;
            }
        }
        return classify(err) == Kind.TRANSIENT;
    }

    static boolean isGatewayUncertainStatus(int code, String body) {
        if (body == null) return false;
        String errorCode = gatewayErrorCode(body);
        if (code == 409) {
            return "service_unavailable".equals(errorCode)
                    || "request_already_submitted".equals(errorCode)
                    || "request_id_conflict".equals(errorCode);
        }
        if (code == 503) {
            if ("usage_pending".equals(errorCode)) return true;
            if ("service_unavailable".equals(errorCode)) {
                String b = body.toLowerCase(Locale.ROOT);
                return b.contains("may already have been processed") || b.contains("did not finish responding");
            }
            return false;
        }
        if (code == 500) {
            // Website mid-stream SSE errors (proxy.ts:293) carry string error.code ("usage_pending" / "upstream_failed");
            // OpenRouterStreamingChatModel maps non-int error.code to OpenAiHttpException(500, payload).
            return "usage_pending".equals(errorCode) || "upstream_failed".equals(errorCode);
        }
        if (code == 502) {
            return "upstream_failed".equals(errorCode);
        }
        if (code == 405) {
            String b = body.toLowerCase(Locale.ROOT);
            return b.contains("405 not allowed") && (b.contains("<html") || b.contains("nginx"));
        }
        return false;
    }

    /**
     * Surely nothing was charged for this failed request: it never left, or was refused before a model ran. False when in doubt
     * (a timeout, a broken connection, a gateway error, or our website gateway's uncertain 503/409/405), because the model may have
     * answered all the same (dev-board#3010, dev-board#3172).
     */
    public static boolean isSurelyUncharged(Throwable err) {
        for (Throwable t = err; t != null; t = (t.getCause() == t ? null : t.getCause())) {
            if (t instanceof com.checkba.service.account.AccountException || t instanceof ChatModelFactory.RegionNotAllowedException) return true;
            if (t instanceof dev.ai4j.openai4j.OpenAiHttpException http)
                return (http.code() == 503 && !isGatewayUncertainStatus(http.code(), http.getMessage()))
                        || (http.code() >= 400 && http.code() < 500 && http.code() != 408
                                && !isGatewayUncertainStatus(http.code(), http.getMessage()));
        }
        return classify(err) == Kind.NETWORK_UNREACHABLE;
    }

    private static final java.util.regex.Pattern BAD_GATEWAY =
            java.util.regex.Pattern.compile("(?i)(?:status code:?|HTTP)\\s*502\\b");

    /**
     * 502：请求已经交给对方，处理到一半断开（dev-board#3198）。对方可能已经答完并计费，所以这一问不自动重发，
     * 也不自动换模型再问，由用户确认后自己决定。504 与断线不归这里。
     */
    public static boolean isMaybeProcessed(Throwable err) {
        for (Throwable t = err; t != null; t = (t.getCause() == t ? null : t.getCause())) {
            if (t instanceof dev.ai4j.openai4j.OpenAiHttpException http) return http.code() == 502;
            if (isMaybeProcessed(t.getMessage())) return true;
        }
        return false;
    }

    public static boolean isMaybeProcessed(String message) {
        return message != null && BAD_GATEWAY.matcher(message).find();
    }

    /** A wrapped text that is only the status 503 and then the whole body. */
    private static final java.util.regex.Pattern STATUS_503_AND_BODY = java.util.regex.Pattern.compile(
            "(?is)^\\s*(?:status code:?|HTTP)\\s*503[\\s;:,-]*(?:body:?\\s*)?(\\{.*)$");

    /**
     * The service said it is closed for maintenance (dev-board#3198): HTTP 503 whose whole body is valid JSON with a
     * {@code maintenance} object at the top level. The same words anywhere else are only text that somebody quoted.
     */
    public static boolean isMaintenance(Throwable err) {
        for (Throwable t = err; t != null; t = (t.getCause() == t ? null : t.getCause())) {
            if (t instanceof com.checkba.service.account.AccountException a
                    && com.checkba.service.ServerMaintenance.REASON.equals(a.getReason())) return true;
            if (t instanceof com.checkba.service.platform.GatewayException g && g.isMaintenance()) return true;
            String said = t.getMessage();
            if (said == null) continue;
            if (t instanceof dev.ai4j.openai4j.OpenAiHttpException http) {
                if (com.checkba.service.ServerMaintenance.in(http.code(), said)) return true;
                continue;
            }
            java.util.regex.Matcher body = STATUS_503_AND_BODY.matcher(said);
            if (body.find() && com.checkba.service.ServerMaintenance.in(503, body.group(1))) return true;
        }
        return false;
    }

    /** 异常链上的「没有给出回答」；没有返回 null。 */
    static OpenRouterStreamingChatModel.EmptyResponseException emptyAnswer(Throwable err) {
        for (Throwable t = err; t != null; t = (t.getCause() == t ? null : t.getCause())) {
            if (t instanceof OpenRouterStreamingChatModel.EmptyResponseException empty) return empty;
        }
        return null;
    }

    /**
     * 按异常链分类。就近优先：链上先出现的判定生效，避免外层包装异常的通用文案盖过内层状态码。
     */
    public static Kind classify(Throwable err) {
        // 按类型认、整条链都看：外层包装异常的文案不许先把它判成别的
        if (findOwnAi(err) == null && emptyAnswer(err) != null) return Kind.EMPTY_ANSWER;
        for (Throwable t = err; t != null; t = (t.getCause() == t ? null : t.getCause())) {
            if (t instanceof com.checkba.service.ai.own.OwnAiException own) {
                return classifyOwnAi(own.reason());
            }
            if (t instanceof ChatModelFactory.RegionNotAllowedException) return Kind.REGION_BLOCKED;
            // 结构化状态码优先：OpenAI 兼容通道（含 OpenRouter）的 message 是原始响应体，
            // 里面不一定出现「status code: NNN」字样，靠文本匹配会把 429 当未知错误直接终局
            if (t instanceof dev.ai4j.openai4j.OpenAiHttpException http) {
                // 带上响应体：403 要靠体内的地域语义才能和 key 失效/额度禁用区分开
                return classifyStatusCode(http.code(), http.getMessage());
            }
            // 本机根本没连上对端：判据落在异常**类型**上，不能落在 message——macOS 上
            // ConnectException 的 message 常常就是 "Operation timed out"，交给文本匹配会被
            // 当成瞬时超时、白退避三轮（dev-board#602）。握手中断与读超时不收进来：
            // 慢模型也会超时，误判成终局比多重试两轮贵。
            if (t instanceof java.net.UnknownHostException
                    || t instanceof java.net.ConnectException
                    || t instanceof java.net.NoRouteToHostException) {
                return Kind.NETWORK_UNREACHABLE;
            }
            String msg = t.getMessage();
            if (msg != null) {
                Kind byMessage = classifyMessage(msg);
                if (byMessage != null) {
                    return byMessage;
                }
            }
            if (t instanceof java.net.SocketTimeoutException
                    || t instanceof java.util.concurrent.TimeoutException
                    || t instanceof java.net.ConnectException
                    || t instanceof java.io.InterruptedIOException
                    || t instanceof java.io.IOException) {
                return Kind.TRANSIENT;
            }
        }
        return Kind.FATAL;
    }

    /** HTTP 状态码到分类的映射（与文本匹配分支保持同一口径）。 */
    public static Kind classifyStatusCode(int code) {
        return classifyStatusCode(code, null);
    }

    /**
     * 带响应体的状态码映射。403 只有在体内出现地域语义时才收窄成 REGION_BLOCKED，
     * 其余 403（key 失效、额度禁用）保持 FATAL——它们换模型重试等于重复扣费探测。
     *
     * <p>配额判定先于 429：余额耗尽很多服务商也回 429（OpenRouter 则是 402），
     * 顺序反了会把「没钱了」当限流退避重试两轮、再换模型白探一次，用户最后才看到真实原因。
     */
    /**
     * 日志用：拒绝属于哪一种固定说法（评测脚本据此认出「这个模型在本出口用不了」，不当瞬时故障重跑）。
     * 只给类别名，不带原文；都不是就是 "-"。
     */
    static String refusal(String body) {
        String b = body == null ? "" : body.toLowerCase(Locale.ROOT);
        if (b.contains("terms of service") || b.contains("prohibited due to a violation")) return "provider_terms";
        if (b.contains("no endpoints")) return "no_endpoints";
        return looksLikeRegionRejection(b) ? "region" : "-";
    }

    public static Kind classifyStatusCode(int code, String body) {
        if (code == 402) return Kind.QUOTA_EXHAUSTED;
        if (code >= 400 && code < 500 && looksLikeQuotaExhaustion(body)) return Kind.QUOTA_EXHAUSTED;
        if (code == 429) return Kind.RATE_LIMITED;
        if (code == 404 && looksLikeDataPolicyRefusal(body)) return Kind.DATA_POLICY_UNAVAILABLE;
        if (code == 404) return Kind.MODEL_UNAVAILABLE;
        if (code == 403 && looksLikeRegionRejection(body)) return Kind.REGION_BLOCKED;
        if (code == 400 && looksLikeContextOverflow(body)) return Kind.CONTEXT_OVERFLOW;
        if (code >= 500) return Kind.TRANSIENT;
        return Kind.FATAL;
    }

    /**
     * 地域拒绝的文本判据。**这是文本匹配**：上游一改文案就会退化成 FATAL，
     * 退化方向是安全的（不换模型、不重试、只是错误文案回到英文原文），所以宁可漏判不可误判。
     *
     * <p>措辞与大小写在各家之间都不一样：OpenRouter 是「This model is not available in your region」，
     * OpenAI 系用错误码 unsupported_country_region_territory，所以多个子串择一命中。
     * 最后那条裸 "region" 只在状态码已经确定是 403 的前提下生效——最坏情况是多花一次换模型的请求
     * （候选还受 triedModels 去重约束），不会变成循环探测。
     */
    private static boolean looksLikeRegionRejection(String body) {
        if (body == null) return false;
        String b = body.toLowerCase(Locale.ROOT);
        return b.contains("not available in your region")
                || b.contains("not available in your country")
                || b.contains("unsupported_country_region_territory")
                || b.contains("country, region, or territory")
                || b.contains("unsupported region")
                || b.contains("region is not supported")
                || b.contains("region");
    }

    /**
     * 配额/余额耗尽的文本判据（对标 dsh isQuotaExceededError，措辞集合按各家实况收敛）。
     * 文本匹配的退化方向：上游改文案会退化成 RATE_LIMITED（429 时）或 FATAL，
     * 两者都不会造成额外扣费循环，只是文案不够准。
     */
    private static boolean looksLikeQuotaExhaustion(String body) {
        if (body == null) return false;
        String b = body.toLowerCase(Locale.ROOT);
        return b.contains("insufficient credits") || b.contains("insufficient quota")
                || b.contains("insufficient balance") || b.contains("insufficient_quota")
                || b.contains("quota exceeded") || b.contains("quota exhausted")
                || b.contains("exceeded your current quota")
                || b.contains("out of credits") || b.contains("credits exhausted")
                || b.contains("balance is insufficient") || b.contains("余额不足")
                || com.checkba.service.account.TopUp.isUsedUp(b);
    }

    /**
     * 上下文超窗的文本判据（400 前提下才调用）。措辞按 OpenAI 系 / Anthropic 系 / OpenRouter 收敛，
     * 刻意不收裸 "tokens"——429 的 tokens-per-minute 限流文案会误伤（虽然状态码已挡住，仍防御性收紧）。
     */
    private static boolean looksLikeContextOverflow(String body) {
        if (body == null) return false;
        String b = body.toLowerCase(Locale.ROOT);
        return b.contains("context_length_exceeded")
                || b.contains("maximum context length")
                || b.contains("context window")
                || b.contains("prompt is too long")
                || b.contains("input is too long")
                || b.contains("exceed context limit")
                || b.contains("too many tokens");
    }

    /** OpenRouter 原文：「No endpoints found matching your data policy (Zero data retention)」（2026-12-10 实测）。 */
    static boolean looksLikeDataPolicyRefusal(String body) {
        if (body == null) return false;
        String b = body.toLowerCase(Locale.ROOT);
        // 只认 "data policy"（#2274 复审 S-a）：措辞变体（"No endpoints available matching your … data policy"）
        // 不能落回通用 404 —— 那条路会换到不零留存的模型、还说「可能已下线」。404 由调用方判定。
        return b.contains("data policy");
    }

    private static Kind classifyMessage(String msg) {
        String m = msg.toLowerCase(Locale.ROOT);
        // 配额耗尽先于限流：余额耗尽很多服务商也回 429，但它是终局而非瞬时
        if (m.contains("status code: 402") || looksLikeQuotaExhaustion(m)) {
            return Kind.QUOTA_EXHAUSTED;
        }
        if (m.contains("status code: 429") || m.contains("rate limit") || m.contains("too many requests")) {
            return Kind.RATE_LIMITED;
        }
        // 零留存拒绝先于通用 404：同样是 404 + "No endpoints found"，但后面跟着 data policy
        if ((m.contains("status code: 404") || m.contains("no endpoints")) && looksLikeDataPolicyRefusal(m)) {
            return Kind.DATA_POLICY_UNAVAILABLE;
        }
        // 模型下线：OpenRouter 用 404 + "No endpoints found" 表达，与「路径写错」无法区分，
        // 一律当作换模型信号——换掉之后即便原因是别的，也比原地重试有机会跑通
        if (m.contains("status code: 404") || m.contains("no endpoints found")
                || m.contains("model not found") || m.contains("is not a valid model")) {
            return Kind.MODEL_UNAVAILABLE;
        }
        // 地域拒绝先于通用 403 判定：顺序反了就永远命中不到（403 全被 FATAL 吃掉）
        if (m.contains("status code: 403") && looksLikeRegionRejection(m)) {
            return Kind.REGION_BLOCKED;
        }
        // 上下文超窗先于通用 400 判定（同上：顺序反了永远命中不到）
        if (m.contains("status code: 400") && looksLikeContextOverflow(m)) {
            return Kind.CONTEXT_OVERFLOW;
        }
        if (m.contains("status code: 400") || m.contains("status code: 401")
                || m.contains("status code: 403")) {
            return Kind.FATAL;
        }
        if (m.contains("status code: 5") || m.contains("overloaded")
                || m.contains("timeout") || m.contains("timed out")
                || m.contains("connection reset") || m.contains("stream was reset")
                || m.contains("unexpected end of stream") || m.contains("canceled")) {
            return Kind.TRANSIENT;
        }
        return null;
    }
}
