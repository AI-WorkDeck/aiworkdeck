// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * LLM 失败分类与退避策略。
 *
 * <p>背景：加固一期只有「瞬时/非瞬时」二分，429 与 5xx 共用 8/16/32s 退避——限流窗口按分钟计，
 * 三次重试会在同一个窗口里连撞三次，等于白烧预算（OpenHands PR#6557 的教训）。
 */
class LlmErrorClassifierTest {

    @Test
    @DisplayName("429 单列为限流：退避 30/60s，比瞬时错误长得多")
    void rateLimitGetsLongerBackoff() {
        LlmErrorClassifier.Kind kind = LlmErrorClassifier.classify(
                new RuntimeException("status code: 429 - rate limit exceeded"));

        assertEquals(LlmErrorClassifier.Kind.RATE_LIMITED, kind);
        assertEquals(2, kind.maxRetries());
        assertEquals(30, kind.retryDelaySeconds(1));
        assertEquals(60, kind.retryDelaySeconds(2));
        assertTrue(kind.userFacingReason().contains("限流"), "文案要说限流，不能说服务不可用");
    }

    @Test
    @DisplayName("5xx/超时/断连是瞬时错误：退避 8/16/32s")
    void serverErrorsUseShortBackoff() {
        for (Throwable err : new Throwable[]{
                new RuntimeException("status code: 502 - bad gateway"),
                new RuntimeException("provider overloaded"),
                new java.net.SocketTimeoutException("timeout"),
                new java.io.IOException("unexpected end of stream")}) {
            LlmErrorClassifier.Kind kind = LlmErrorClassifier.classify(err);
            assertEquals(LlmErrorClassifier.Kind.TRANSIENT, kind, String.valueOf(err));
        }
        LlmErrorClassifier.Kind transient_ = LlmErrorClassifier.Kind.TRANSIENT;
        assertEquals(3, transient_.maxRetries());
        assertEquals(8, transient_.retryDelaySeconds(1));
        assertEquals(16, transient_.retryDelaySeconds(2));
        assertEquals(32, transient_.retryDelaySeconds(3));
    }

    @Test
    @DisplayName("模型下线 404：不重试，直接允许换模型（PR#144 的坑）")
    void modelOfflineGoesStraightToFailover() {
        LlmErrorClassifier.Kind kind = LlmErrorClassifier.classify(
                new RuntimeException("status code: 404 - No endpoints found for vendor/dead-model"));

        assertEquals(LlmErrorClassifier.Kind.MODEL_UNAVAILABLE, kind);
        assertFalse(kind.retryable(), "重试多少次模型也不会回来");
        assertTrue(kind.failoverable(), "必须允许切模型");
    }

    @Test
    @DisplayName("只有 502 表示可能已经处理过；500、503、504、断线都不是（dev-board#3198）")
    void onlyA502MayHaveBeenProcessed() {
        assertTrue(LlmErrorClassifier.isMaybeProcessed(new RuntimeException("x",
                new dev.ai4j.openai4j.OpenAiHttpException(502, "Bad gateway"))));
        assertTrue(LlmErrorClassifier.isMaybeProcessed(new RuntimeException("status code: 502; body: x")));
        for (int code : new int[]{500, 503, 504, 429}) {
            assertFalse(LlmErrorClassifier.isMaybeProcessed(new dev.ai4j.openai4j.OpenAiHttpException(code, "error 502 inside")), "HTTP " + code);
        }
        assertFalse(LlmErrorClassifier.isMaybeProcessed(new java.net.ConnectException("refused")));
        assertFalse(LlmErrorClassifier.isMaybeProcessed((Throwable) null));
    }

    @Test
    @DisplayName("400/401 与未知错误一律 FATAL：既不重试也不切模型")
    void clientErrorsAreFatal() {
        for (String msg : new String[]{
                "status code: 400 - invalid request",
                "status code: 401 - no auth credentials found"}) {
            LlmErrorClassifier.Kind kind = LlmErrorClassifier.classify(new RuntimeException(msg));
            assertEquals(LlmErrorClassifier.Kind.FATAL, kind, msg);
            assertFalse(kind.retryable(), msg);
            assertFalse(kind.failoverable(), msg);
        }
        assertEquals(LlmErrorClassifier.Kind.FATAL,
                LlmErrorClassifier.classify(new IllegalStateException("something odd")),
                "未知错误保守处理：不切模型（切了可能重复扣费探测）");
    }

    @Test
    @DisplayName("403 地域拒绝单列 REGION_BLOCKED：不重试但允许换模型，且候选要收窄成区域无关")
    void regionRejectionIsFailoverable() {
        for (String msg : new String[]{
                "status code: 403 - This model is not available in your region",
                "status code: 403 - {\"error\":{\"code\":\"unsupported_country_region_territory\"}}",
                "status code: 403 - Requests from your Region are not supported"}) {
            LlmErrorClassifier.Kind kind = LlmErrorClassifier.classify(new RuntimeException(msg));
            assertEquals(LlmErrorClassifier.Kind.REGION_BLOCKED, kind, msg);
            assertFalse(kind.retryable(), "同一网络里重试永远撞同一个 403");
            assertTrue(kind.failoverable(), "必须允许切模型，否则用户没有任何出路");
            assertTrue(kind.requiresRegionAgnosticFailover(), "候选必须过滤成区域无关模型");
        }
    }

    @Test
    @DisplayName("不整体放宽 403：key 失效等仍是 FATAL，不许被带进换模型重试")
    void nonRegionForbiddenStaysFatal() {
        for (String msg : new String[]{
                "status code: 403 - Your API key has been disabled",
                "status code: 403 - Forbidden"}) {
            LlmErrorClassifier.Kind kind = LlmErrorClassifier.classify(new RuntimeException(msg));
            assertEquals(LlmErrorClassifier.Kind.FATAL, kind, msg);
            assertFalse(kind.failoverable(), msg);
        }
        // 结构化通道同一口径：403 但响应体没有地域语义
        assertEquals(LlmErrorClassifier.Kind.FATAL, LlmErrorClassifier.classify(
                new dev.ai4j.openai4j.OpenAiHttpException(403,
                        "{\"error\":{\"message\":\"User not found or key revoked\"}}")));
    }

    @Test
    @DisplayName("配额耗尽单列 QUOTA_EXHAUSTED：终局——不重试、不换模型（换哪个都是同一个没钱的账户）")
    void quotaExhaustionIsTerminal() {
        for (String msg : new String[]{
                "status code: 402 - Payment Required",
                "status code: 403 - Insufficient credits",
                "status code: 429 - You exceeded your current quota, please check your plan and billing details",
                "Insufficient Balance"}) {
            LlmErrorClassifier.Kind kind = LlmErrorClassifier.classify(new RuntimeException(msg));
            assertEquals(LlmErrorClassifier.Kind.QUOTA_EXHAUSTED, kind, msg);
            assertFalse(kind.retryable(), msg);
            assertFalse(kind.failoverable(), msg);
        }
        // 结构化通道：OpenRouter 余额耗尽是 402；429 载荷带配额语义时也要判成配额而不是限流
        assertEquals(LlmErrorClassifier.Kind.QUOTA_EXHAUSTED, LlmErrorClassifier.classify(
                new dev.ai4j.openai4j.OpenAiHttpException(402,
                        "{\"error\":{\"message\":\"Insufficient credits. Add more using https://openrouter.ai/credits\"}}")));
        assertEquals(LlmErrorClassifier.Kind.QUOTA_EXHAUSTED, LlmErrorClassifier.classify(
                new dev.ai4j.openai4j.OpenAiHttpException(429,
                        "{\"error\":{\"message\":\"quota exceeded for this billing cycle\"}}")));
    }

    @Test
    @DisplayName("配额判定先于限流：普通 429 仍是 RATE_LIMITED，带配额语义的 429 才是 QUOTA")
    void plainRateLimitStillRateLimited() {
        assertEquals(LlmErrorClassifier.Kind.RATE_LIMITED, LlmErrorClassifier.classify(
                new RuntimeException("status code: 429 - rate limit exceeded, retry shortly")));
    }

    @Test
    @DisplayName("上下文超窗单列 CONTEXT_OVERFLOW：不退避不换模型，交给编排器的强制压缩重试通道")
    void contextOverflowGetsDedicatedRecoveryChannel() {
        for (String msg : new String[]{
                "status code: 400 - This model's maximum context length is 131072 tokens. However, you requested 140000 tokens",
                "status code: 400 - {\"error\":{\"code\":\"context_length_exceeded\"}}",
                "status code: 400 - prompt is too long: 210000 tokens > 200000 maximum",
                "status code: 400 - input length and max_tokens exceed context limit"}) {
            LlmErrorClassifier.Kind kind = LlmErrorClassifier.classify(new RuntimeException(msg));
            assertEquals(LlmErrorClassifier.Kind.CONTEXT_OVERFLOW, kind, msg);
            assertFalse(kind.retryable(), "原样重发必然再撞同一个 400：" + msg);
            assertFalse(kind.failoverable(), "不走故障转移链，走压缩重试通道：" + msg);
        }
        // 结构化通道同一口径
        assertEquals(LlmErrorClassifier.Kind.CONTEXT_OVERFLOW, LlmErrorClassifier.classify(
                new dev.ai4j.openai4j.OpenAiHttpException(400,
                        "{\"error\":{\"message\":\"This model's maximum context length is 131072 tokens\"}}")));
        // 普通 400 仍是 FATAL：判据顺序反了会把参数错误也带进压缩重试
        assertEquals(LlmErrorClassifier.Kind.FATAL, LlmErrorClassifier.classify(
                new RuntimeException("status code: 400 - invalid request: unknown parameter")));
    }

    @Test
    @DisplayName("结构化 403 也走响应体判地域：message 里没有「status code」字样")
    void structuredForbiddenUsesResponseBody() {
        Throwable err = new RuntimeException("Error while streaming response",
                new dev.ai4j.openai4j.OpenAiHttpException(403,
                        "{\"error\":{\"message\":\"This model is not available in your region\"}}"));

        assertEquals(LlmErrorClassifier.Kind.REGION_BLOCKED, LlmErrorClassifier.classify(err));
    }

    @Test
    @DisplayName("上游改文案就退化成 FATAL：退化方向安全（不换模型、只是文案回英文原文）")
    void unrecognizedForbiddenWordingDegradesToFatal() {
        assertEquals(LlmErrorClassifier.Kind.FATAL, LlmErrorClassifier.classify(
                new RuntimeException("status code: 403 - geo restriction applies")));
    }

    @Test
    @DisplayName("SSE 载荷标记：区域拒绝/配额耗尽/上下文超窗三类加前缀，前端靠 includes 命中")
    void machineReadableMarkersOnTaggedKinds() {
        String tagged = LlmErrorClassifier.taggedErrorMessage(
                LlmErrorClassifier.Kind.REGION_BLOCKED, "403 not available in your region");
        assertTrue(tagged.contains(LlmErrorClassifier.REGION_BLOCKED_MARKER));
        assertTrue(("Stream Error: " + tagged).contains(LlmErrorClassifier.REGION_BLOCKED_MARKER));

        assertTrue(LlmErrorClassifier.taggedErrorMessage(
                        LlmErrorClassifier.Kind.QUOTA_EXHAUSTED, "Insufficient credits")
                .contains(LlmErrorClassifier.QUOTA_EXHAUSTED_MARKER));
        assertTrue(LlmErrorClassifier.taggedErrorMessage(
                        LlmErrorClassifier.Kind.CONTEXT_OVERFLOW, "maximum context length exceeded")
                .contains(LlmErrorClassifier.CONTEXT_OVERFLOW_MARKER));

        assertEquals("boom", LlmErrorClassifier.taggedErrorMessage(
                LlmErrorClassifier.Kind.FATAL, "boom"), "其余分类不许引入噪声前缀");
        assertEquals("boom", LlmErrorClassifier.taggedErrorMessage(
                LlmErrorClassifier.Kind.RATE_LIMITED, "boom"), "其余分类不许引入噪声前缀");
    }

    @Test
    @DisplayName("OpenAI 兼容通道的结构化状态码优先：message 是原始响应体，没有「status code」字样")
    void structuredStatusCodeWinsOverTextMatching() {
        Throwable err = new RuntimeException("wrapper",
                new dev.ai4j.openai4j.OpenAiHttpException(429,
                        "{\"error\":{\"message\":\"Provider returned error\",\"code\":429}}"));

        assertEquals(LlmErrorClassifier.Kind.RATE_LIMITED, LlmErrorClassifier.classify(err));
    }

    @Test
    @DisplayName("异常链就近优先：内层状态码不被外层包装的通用文案盖掉")
    void nearestCauseWins() {
        Throwable err = new RuntimeException("Error while streaming response",
                new RuntimeException("status code: 503 - service unavailable"));

        assertEquals(LlmErrorClassifier.Kind.TRANSIENT, LlmErrorClassifier.classify(err));
    }

    @Test
    @DisplayName("断网：传输类失败的终态载荷带 AI_NETWORK_UNREACHABLE，前端才能说「网络连接异常」（dev-board#602）")
    void networkUnreachableIsTaggedForTheFrontend() {
        // 断网现场的四种形态（桌面端 POST /chat 打的是本机后端，失败发生在后端去连模型网关这一跳）
        Throwable[] offline = {
                new java.net.UnknownHostException("openrouter.ai"),
                new java.net.ConnectException("Connection refused"),
                new javax.net.ssl.SSLHandshakeException("Remote host terminated the handshake"),
                new java.net.SocketTimeoutException("connect timed out"),
                // 包装过一层同样要认出来：上游原文常被 langchain4j 包成「Error while streaming response」
                new RuntimeException("Error while streaming response", new java.net.UnknownHostException("openrouter.ai")),
                // 出站 HTTP 的自家包装（CloudSyncService 等）
                new IllegalStateException("云端不可达: openrouter.ai"),
        };
        for (Throwable err : offline) {
            assertTrue(LlmErrorClassifier.isNetworkUnreachable(err),
                    "应当认出传输类失败：" + err);
            String tagged = LlmErrorClassifier.taggedErrorMessage(LlmErrorClassifier.classify(err), err);
            assertTrue(("Stream Error: " + tagged).contains(LlmErrorClassifier.NETWORK_UNREACHABLE_MARKER),
                    "终态载荷必须带标记，否则用户只看到一句英文主机名：" + tagged);
        }
    }

    @Test
    @DisplayName("传输类标记不误伤：限流/配额/地域/普通服务端错误都不带它")
    void networkMarkerDoesNotLeakIntoOtherFailures() {
        Throwable rateLimited = new RuntimeException("status code: 429 - rate limit exceeded");
        assertFalse(LlmErrorClassifier.isNetworkUnreachable(rateLimited));
        assertFalse(LlmErrorClassifier.taggedErrorMessage(LlmErrorClassifier.classify(rateLimited), rateLimited)
                .contains(LlmErrorClassifier.NETWORK_UNREACHABLE_MARKER));

        Throwable region = new RuntimeException("status code: 403 - This model is not available in your region");
        String regionTagged = LlmErrorClassifier.taggedErrorMessage(LlmErrorClassifier.classify(region), region);
        assertTrue(regionTagged.contains(LlmErrorClassifier.REGION_BLOCKED_MARKER));
        assertFalse(regionTagged.contains(LlmErrorClassifier.NETWORK_UNREACHABLE_MARKER),
                "一个载荷上不能同时挂两个标记，前端的 includes 链会按顺序命中错的那条");

        Throwable serverError = new RuntimeException("status code: 502 - bad gateway");
        assertFalse(LlmErrorClassifier.isNetworkUnreachable(serverError),
                "5xx 是服务端自己的错，网络是通的，说「检查网络」会把用户带偏");
    }

    @Test
    @DisplayName("本机连不上对端（DNS/连接/路由）单列为 NETWORK_UNREACHABLE：只重试 1 次、不换模型")
    void unreachableHostIsItsOwnKind() {
        for (Throwable err : new Throwable[]{
                new java.net.UnknownHostException("openrouter.ai"),
                new java.net.ConnectException("Connection refused"),
                // macOS 上 ConnectException 的 message 常常就是这句：文本匹配会把它当成瞬时超时，
                // 所以判据必须落在异常类型上而不是 message
                new java.net.ConnectException("Operation timed out"),
                new java.net.NoRouteToHostException("No route to host"),
                new RuntimeException("Error while streaming response",
                        new java.net.UnknownHostException("openrouter.ai")),
        }) {
            LlmErrorClassifier.Kind kind = LlmErrorClassifier.classify(err);
            assertEquals(LlmErrorClassifier.Kind.NETWORK_UNREACHABLE, kind, "应判为本机不可达：" + err);
            assertEquals(1, kind.maxRetries(), "给网络一次回来的机会就够，不烧 8/16/32 三轮");
            assertEquals(2, kind.retryDelaySeconds(1));
            assertFalse(kind.failoverable(),
                    "本机 DNS/连接都不通，换哪个模型都是同一条死路——转移只会把用户再拖一轮");
            assertTrue(LlmErrorClassifier.taggedErrorMessage(kind, err)
                    .contains(LlmErrorClassifier.NETWORK_UNREACHABLE_MARKER));
        }
    }

    @Test
    @DisplayName("握手中断与读超时维持 TRANSIENT：慢模型也会超时，误判成终局代价更高")
    void handshakeAndTimeoutStayTransient() {
        for (Throwable err : new Throwable[]{
                new javax.net.ssl.SSLHandshakeException("Remote host terminated the handshake"),
                new java.net.SocketTimeoutException("timeout"),
        }) {
            LlmErrorClassifier.Kind kind = LlmErrorClassifier.classify(err);
            assertEquals(LlmErrorClassifier.Kind.TRANSIENT, kind, "不许收进终局分类：" + err);
            assertEquals(3, kind.maxRetries());
            // 但终态载荷仍然要带标记：重试与转移都跑完还是这个形态，就是网络的锅
            assertTrue(LlmErrorClassifier.taggedErrorMessage(kind, err)
                    .contains(LlmErrorClassifier.NETWORK_UNREACHABLE_MARKER));
        }
    }

    @Test
    @DisplayName("零留存拒绝（404 + data policy）单列：不重试，只许换到零留存模型，文案说暂时不可用；普通 404 照旧")
    void zeroRetentionRefusalIsItsOwnKind() {
        LlmErrorClassifier.Kind kind = LlmErrorClassifier.classify(new RuntimeException(
                "status code: 404 - No endpoints found matching your data policy (Zero data retention)"));
        assertEquals(LlmErrorClassifier.Kind.DATA_POLICY_UNAVAILABLE, kind);
        assertFalse(kind.retryable());
        assertTrue(kind.failoverable());
        assertTrue(kind.requiresZeroRetentionFailover());
        assertFalse(kind.userFacingReason().contains("下线"), "模型没下线");
        assertTrue(LlmErrorClassifier.Kind.MODEL_UNAVAILABLE != kind);
        assertEquals(LlmErrorClassifier.Kind.MODEL_UNAVAILABLE, LlmErrorClassifier.classify(
                new RuntimeException("status code: 404 - No endpoints found for vendor/dead-model")), "普通 404 不受影响");
        assertFalse(LlmErrorClassifier.Kind.MODEL_UNAVAILABLE.requiresZeroRetentionFailover());
    }

    @Test
    @DisplayName("零留存拒绝按 HTTP 404 + data policy 判，措辞变体也认；非 404 带 data policy 不算")
    void zeroRetentionRefusalByStatusCodeAndWordingVariant() {
        assertEquals(LlmErrorClassifier.Kind.DATA_POLICY_UNAVAILABLE, LlmErrorClassifier.classify(
                new dev.ai4j.openai4j.OpenAiHttpException(404,
                        "{\"error\":{\"message\":\"No endpoints found matching your data policy (Zero data retention)\"}}")));
        assertEquals(LlmErrorClassifier.Kind.DATA_POLICY_UNAVAILABLE, LlmErrorClassifier.classify(
                new dev.ai4j.openai4j.OpenAiHttpException(404,
                        "{\"error\":{\"message\":\"No endpoints available matching your guardrail restrictions and data policy\"}}")),
                "措辞变体");
        assertEquals(LlmErrorClassifier.Kind.MODEL_UNAVAILABLE, LlmErrorClassifier.classify(
                new dev.ai4j.openai4j.OpenAiHttpException(404, "{\"error\":{\"message\":\"No endpoints found for x/y\"}}")));
        org.junit.jupiter.api.Assertions.assertNotEquals(LlmErrorClassifier.Kind.DATA_POLICY_UNAVAILABLE,
                LlmErrorClassifier.classify(new RuntimeException("status code: 400 - violates data policy")));
    }

    @Test
    @DisplayName("没有给出回答（#2894）按异常类型单列，包在别的异常里也认；不在同一模型上重试，带自己的标记")
    void emptyAnswerIsItsOwnKind() {
        var empty = new OpenRouterStreamingChatModel.EmptyResponseException(null);
        for (Throwable err : List.of(empty, new RuntimeException("status code: 502 - wrapped", new RuntimeException(empty)))) {
            LlmErrorClassifier.Kind kind = LlmErrorClassifier.classify(err);
            assertEquals(LlmErrorClassifier.Kind.EMPTY_ANSWER, kind);
            assertFalse(kind.retryable());
            assertTrue(kind.failoverable());
            assertTrue(LlmErrorClassifier.taggedErrorMessage(kind, err).startsWith("AI_EMPTY_ANSWER: "));
            assertEquals("emptyAnswer", AiFailureNotices.keyFor(kind, err));
        }
        assertEquals("没有给出回答", LlmErrorClassifier.Kind.EMPTY_ANSWER.userFacingReason());
    }

    /** dev-board#3198: the AI service answered with its maintenance body; the notice says so instead of "something went wrong". */
    @Test
    void maintenanceHasItsOwnNotice() {
        var err = new RuntimeException("stream failed", new RuntimeException("status code: 503; body: {\"code\":503,\"maintenance\":{\"until\":null},\"message\":\"x\"}"));
        assertEquals("maintenance", AiFailureNotices.keyFor(null, err));
        assertNotEquals("maintenance", AiFailureNotices.keyFor(null, new RuntimeException("503 Service Unavailable")));
        assertTrue(AiFailureNotices.text("maintenance").contains("正在维护"));
        String body = "{\"maintenance\":{\"until\":null}}";
        assertEquals("maintenance", AiFailureNotices.keyFor(null, new dev.ai4j.openai4j.OpenAiHttpException(503, body)));
        // The same words in the body of another status are only quoted text
        for (int status : new int[]{400, 500, 502}) {
            assertNotEquals("maintenance", AiFailureNotices.keyFor(null, new dev.ai4j.openai4j.OpenAiHttpException(status, body)), "" + status);
            assertNotEquals("maintenance", AiFailureNotices.keyFor(null, new RuntimeException("status code: " + status + " - " + body)), "" + status);
        }
    }

    /** dev-board#3198: only HTTP 503 whose whole body is valid JSON with a maintenance object at the top level. */
    @Test
    void maintenanceTakesAValidBodyWithTheObjectAtTheTop() {
        String body = "{\"code\":503,\"maintenance\":{\"until\":null}}";
        assertTrue(LlmErrorClassifier.isMaintenance(new RuntimeException("x", new dev.ai4j.openai4j.OpenAiHttpException(503, body))));
        for (String said : List.of("status code: 503; body: " + body, "HTTP 503 - " + body, "HTTP 503: " + body + "\n")) {
            assertTrue(LlmErrorClassifier.isMaintenance(new RuntimeException(said)), said);
        }
        for (String other : List.of(
                "<html><script>var x = {\"maintenance\": {}}</script></html>",   // a page that quotes it
                "{\"error\":{\"maintenance\":{\"until\":null}}}",               // not at the top
                "{\"error\":\"said {\\\"maintenance\\\": {}}\"}",                // inside a text
                "{\"maintenance\":{\"until\":null}",                            // cut short
                "{\"maintenance\":{\"until\":null}} <html></html>",             // something after it
                "[" + body + "]", "{\"maintenance\":true}", "{\"maintenance\":null}")) {
            assertFalse(LlmErrorClassifier.isMaintenance(new dev.ai4j.openai4j.OpenAiHttpException(503, other)), other);
            assertFalse(LlmErrorClassifier.isMaintenance(new RuntimeException("status code: 503; body: " + other)), other);
        }
        // No HTTP status, or a 503 that is not the status
        assertFalse(LlmErrorClassifier.isMaintenance(new RuntimeException(body)));
        assertFalse(LlmErrorClassifier.isMaintenance(new RuntimeException("status code: 500; body: {\"error\":\"HTTP 503\"} " + body)));
        assertFalse(LlmErrorClassifier.isMaintenance(new dev.ai4j.openai4j.OpenAiHttpException(500, "HTTP 503 " + body)));
    }

    @Test
    @DisplayName("dev-board#3172：官网网关 409 service_unavailable 与 nginx 405 不算没扣费、不重试不换模型、走专属提示")
    void gatewayUncertain409AndNginx405AreNotSurelyUnchargedAndGetOwnNotice() {
        String unfinished409 = "{\"error\":\"service_unavailable\",\"message\":\"The server did not finish responding. Your request may already have been processed. Please check the result before trying again.\"}";
        var http409 = new dev.ai4j.openai4j.OpenAiHttpException(409, unfinished409);
        var wrapped409 = new RuntimeException("Error while streaming response", http409);
        for (Throwable err : List.of(http409, wrapped409)) {
            LlmErrorClassifier.Kind kind = LlmErrorClassifier.classify(err);
            assertEquals(LlmErrorClassifier.Kind.FATAL, kind);
            assertFalse(kind.retryable());
            assertFalse(kind.failoverable());
            assertFalse(LlmErrorClassifier.isSurelyUncharged(err), "gateway 409 service_unavailable may have been charged");
            assertEquals("requestOutcomeUncertain", AiFailureNotices.keyFor(kind, err));
        }

        String nginx405 = "<html>\r\n<head><title>405 Not Allowed</title></head>\r\n<body>\r\n<center><h1>405 Not Allowed</h1></center>\r\n<hr><center>nginx</center>\r\n</body>\r\n</html>\r\n";
        var http405 = new dev.ai4j.openai4j.OpenAiHttpException(405, nginx405);
        LlmErrorClassifier.Kind kind405 = LlmErrorClassifier.classify(http405);
        assertEquals(LlmErrorClassifier.Kind.FATAL, kind405);
        assertFalse(kind405.retryable());
        assertFalse(kind405.failoverable());
        assertFalse(LlmErrorClassifier.isSurelyUncharged(http405), "legacy nginx 405 on POST may have been processed");
        assertEquals("requestOutcomeUncertain", AiFailureNotices.keyFor(kind405, http405));
    }

    @Test
    @DisplayName("dev-board#3172：别的供应商的 409 与非 nginx 405 行为不变；503 仍按没扣费算")
    void otherProviders409AndJson405KeepExistingBehavior() {
        for (Throwable other409 : List.of(
                new dev.ai4j.openai4j.OpenAiHttpException(409, "{\"error\":\"conflict\",\"message\":\"Resource conflict\"}"),
                new dev.ai4j.openai4j.OpenAiHttpException(409, "{\"error\":{\"type\":\"conflict\",\"message\":\"Another request in progress\"}}"),
                new dev.ai4j.openai4j.OpenAiHttpException(405, "{\"error\":\"method_not_allowed\"}"))) {
            LlmErrorClassifier.Kind kind = LlmErrorClassifier.classify(other409);
            assertEquals(LlmErrorClassifier.Kind.FATAL, kind);
            assertTrue(LlmErrorClassifier.isSurelyUncharged(other409), "other provider 409/405 stays uncharged: " + other409);
            assertEquals("unknown", AiFailureNotices.keyFor(kind, other409), "other provider 409/405 keeps unknown notice: " + other409);
        }

        var connectRefused503 = new dev.ai4j.openai4j.OpenAiHttpException(
                503, "{\"error\":\"service_unavailable\",\"message\":\"The service is updating, please try again in a moment.\"}");
        assertEquals(LlmErrorClassifier.Kind.TRANSIENT, LlmErrorClassifier.classify(connectRefused503));
        assertTrue(LlmErrorClassifier.isSurelyUncharged(connectRefused503));
        assertEquals("serverError", AiFailureNotices.keyFor(LlmErrorClassifier.Kind.TRANSIENT, connectRefused503, true),
                "connect-refused 503.json did not reach upstream -> serverError, not uncertain");
    }

    @Test
    @DisplayName("dev-board#3172 Items 11 & 12：网站网关嵌套 JSON（proxy.ts）与扁平 JSON（nginx）均正确识别，流中错误事件同样走可能已处理提示；未发出的网络错仍说检查网络")
    void websiteGatewayUncertainFailuresVsUnsentNetworkErrorsAndUnchargedAccounting() {
        // Verbatim nested JSON from aiworkdeck-website lib/platform-ai/proxy.ts:21-40, 259, 288-294
        String nestedUsagePending = "{\"error\":{\"code\":\"usage_pending\",\"type\":\"usage_pending\",\"message\":\"本次用量待核对，可到账户页查看\"}}";
        String nestedAlreadySubmitted = "{\"error\":{\"code\":\"request_already_submitted\",\"type\":\"request_already_submitted\",\"message\":\"该请求已受理，请勿重复提交\"}}";
        String nestedIdConflict = "{\"error\":{\"code\":\"request_id_conflict\",\"type\":\"request_id_conflict\",\"message\":\"请求编号已用于其他内容\"}}";
        String nestedUpstreamFailed = "{\"error\":{\"code\":\"upstream_failed\",\"type\":\"upstream_failed\",\"message\":\"模型服务暂时不可用\"}}";
        // Verbatim flat JSON from aiworkdeck-website deploy/nginx/unfinished.json
        String flatUnfinished = "{\"error\":\"service_unavailable\",\"message\":\"The server did not finish responding. Your request may already have been processed. Please check the result before trying again.\"}";

        var usagePending503Nested = new dev.ai4j.openai4j.OpenAiHttpException(503, nestedUsagePending);
        var usagePending503Flat = new dev.ai4j.openai4j.OpenAiHttpException(503, "{\"error\":\"usage_pending\",\"message\":\"Usage verification is pending.\"}");
        var usagePendingSse500 = new dev.ai4j.openai4j.OpenAiHttpException(500, nestedUsagePending);
        var upstreamFailedSse500 = new dev.ai4j.openai4j.OpenAiHttpException(500, nestedUpstreamFailed);
        var upstreamFailed502 = new dev.ai4j.openai4j.OpenAiHttpException(502, nestedUpstreamFailed);
        var unfinished503 = new dev.ai4j.openai4j.OpenAiHttpException(503, flatUnfinished);
        var alreadySubmitted409Nested = new dev.ai4j.openai4j.OpenAiHttpException(409, nestedAlreadySubmitted);
        var alreadySubmitted409Flat = new dev.ai4j.openai4j.OpenAiHttpException(409, "{\"error\":\"request_already_submitted\",\"message\":\"This request was already accepted\"}");
        var idConflict409Nested = new dev.ai4j.openai4j.OpenAiHttpException(409, nestedIdConflict);
        var badGateway502 = new dev.ai4j.openai4j.OpenAiHttpException(502, "<html>Bad Gateway</html>");
        var gatewayTimeout504 = new dev.ai4j.openai4j.OpenAiHttpException(504, "<html>Gateway Timeout</html>");
        var readTimeout = new java.net.SocketTimeoutException("Read timed out");
        var callTimeout = new java.io.InterruptedIOException("timeout");
        var connReset = new java.net.SocketException("Connection reset");
        var brokenPipe = new java.net.SocketException("Broken pipe");
        var eof = new java.io.EOFException("unexpected end of stream");

        for (Throwable uncertain : List.of(usagePending503Nested, usagePending503Flat,
                usagePendingSse500, upstreamFailedSse500, upstreamFailed502,
                unfinished503, alreadySubmitted409Nested, alreadySubmitted409Flat, idConflict409Nested,
                badGateway502, gatewayTimeout504, readTimeout, callTimeout, connReset, brokenPipe, eof)) {
            assertFalse(LlmErrorClassifier.isSurelyUncharged(uncertain),
                    "must NOT treat uncertain failure as surely uncharged: " + uncertain);
            assertEquals("requestOutcomeUncertain",
                    AiFailureNotices.keyFor(LlmErrorClassifier.classify(uncertain), uncertain, true),
                    "website gateway must show requestOutcomeUncertain for: " + uncertain);
        }

        // Gateway-specific nested & flat error payloads show requestOutcomeUncertain even via 2-arg keyFor
        for (Throwable gwSpecific : List.of(usagePending503Nested, usagePending503Flat,
                usagePendingSse500, upstreamFailedSse500, upstreamFailed502,
                alreadySubmitted409Nested, alreadySubmitted409Flat, idConflict409Nested)) {
            assertEquals("requestOutcomeUncertain", AiFailureNotices.keyFor(null, gwSpecific),
                    "2-arg keyFor must recognize website gateway code: " + gwSpecific);
        }

        // Website 503 codes refused BEFORE running any model (proxy.ts:22-33) stay surely uncharged + serverError
        for (String code : List.of("not_configured", "client_upgrade_required", "catalog_unavailable",
                "model_not_activated", "upstream_permission_denied", "reconciliation_required")) {
            var refused503 = new dev.ai4j.openai4j.OpenAiHttpException(
                    503, "{\"error\":{\"code\":\"" + code + "\",\"type\":\"" + code + "\",\"message\":\"refused\"}}");
            assertTrue(LlmErrorClassifier.isSurelyUncharged(refused503), "refused 503 must stay uncharged: " + code);
            assertEquals("serverError", AiFailureNotices.keyFor(LlmErrorClassifier.Kind.TRANSIENT, refused503, true),
                    "refused 503 must stay serverError: " + code);
        }

        // Website 4xx codes refused BEFORE running any model (proxy.ts:22-34) stay surely uncharged & keep their own kind
        assertTrue(LlmErrorClassifier.isSurelyUncharged(new dev.ai4j.openai4j.OpenAiHttpException(
                401, "{\"error\":{\"code\":\"unauthorized\",\"type\":\"unauthorized\",\"message\":\"账户凭据无效\"}}")));
        assertTrue(LlmErrorClassifier.isSurelyUncharged(new dev.ai4j.openai4j.OpenAiHttpException(
                402, "{\"error\":{\"code\":\"no_credits\",\"type\":\"no_credits\",\"message\":\"平台 AI 可用额度不足\"}}")));
        assertTrue(LlmErrorClassifier.isSurelyUncharged(new dev.ai4j.openai4j.OpenAiHttpException(
                402, "{\"error\":{\"code\":\"circle_paid_credits_required\",\"type\":\"circle_paid_credits_required\",\"message\":\"Circle 联盟所赠送额度仅限 DeepSeek 模型使用\"}}")));
        assertTrue(LlmErrorClassifier.isSurelyUncharged(new dev.ai4j.openai4j.OpenAiHttpException(
                400, "{\"error\":{\"code\":\"invalid_request\",\"type\":\"invalid_request\",\"message\":\"模型请求参数不受支持\"}}")));
        assertTrue(LlmErrorClassifier.isSurelyUncharged(new dev.ai4j.openai4j.OpenAiHttpException(
                413, "{\"error\":{\"code\":\"input_too_large\",\"type\":\"input_too_large\",\"message\":\"输入内容超过模型请求上限\"}}")));
        assertTrue(LlmErrorClassifier.isSurelyUncharged(new dev.ai4j.openai4j.OpenAiHttpException(
                404, "{\"error\":{\"code\":\"model_unavailable\",\"type\":\"model_unavailable\",\"message\":\"该模型当前不可用\"}}")));
        assertTrue(LlmErrorClassifier.isSurelyUncharged(new dev.ai4j.openai4j.OpenAiHttpException(
                429, "{\"error\":{\"code\":\"busy\",\"type\":\"busy\",\"message\":\"并发请求较多，请稍后重试\"}}")));

        // Direct channel (websiteGateway=false) keeps original notices for timeout/disconnect/502/OpenRouter 500
        assertEquals("networkUnreachable", AiFailureNotices.keyFor(LlmErrorClassifier.Kind.TRANSIENT, readTimeout, false));
        assertEquals("networkUnreachable", AiFailureNotices.keyFor(LlmErrorClassifier.Kind.TRANSIENT, connReset, false));
        assertEquals("maybeProcessed", AiFailureNotices.keyFor(LlmErrorClassifier.Kind.TRANSIENT, badGateway502, false));
        assertEquals("serverError", AiFailureNotices.keyFor(LlmErrorClassifier.Kind.TRANSIENT,
                new dev.ai4j.openai4j.OpenAiHttpException(500, "{\"error\":{\"code\":500,\"message\":\"Provider returned error\"}}"), false));

        // Unsent failures on website gateway MUST still show networkUnreachable ("检查网络"), never requestOutcomeUncertain
        for (Throwable unsent : List.of(
                new java.net.UnknownHostException("workdeck.ai"),
                new java.net.ConnectException("Connection refused"),
                new java.net.NoRouteToHostException("No route to host"),
                new javax.net.ssl.SSLHandshakeException("Remote host terminated the handshake"),
                new java.net.SocketTimeoutException("connect timed out"))) {
            assertEquals("networkUnreachable",
                    AiFailureNotices.keyFor(LlmErrorClassifier.classify(unsent), unsent, true),
                    "unsent failure must stay networkUnreachable: " + unsent);
        }

        // Unsent DNS/Connect/NoRoute stay surely uncharged; plain OpenRouter 503 stays surely uncharged
        assertTrue(LlmErrorClassifier.isSurelyUncharged(new java.net.UnknownHostException("workdeck.ai")));
        assertTrue(LlmErrorClassifier.isSurelyUncharged(new java.net.ConnectException("Connection refused")));
        assertTrue(LlmErrorClassifier.isSurelyUncharged(
                new dev.ai4j.openai4j.OpenAiHttpException(503, "{\"error\":{\"message\":\"refused\"}}")));
    }
}
