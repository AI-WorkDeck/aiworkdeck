// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.checkba.service.mobile.MobileBillingClient.MobileBillingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link HttpMobileBillingClient} 的纯单测（不起 Spring）：未配置即短路、连不上即 UNAVAILABLE、
 * resolve 的"二选一恰好一个"前置条件，以及<b>失败分类</b>。护的是 dev-board#425 最容易退化的几条——
 * 未配置时偷偷发请求、上游故障被吞成"没有账户"、409 的 outTradeNo 被丢掉。
 *
 * <p>失败分类用 JDK 自带的 {@link HttpServer} 起一个本机桩服务，回真实的状态码与响应体：
 * 这几条的判据就在 HTTP 层（空体 vs 带 body 的 404），用 mock 绕过去等于没测。
 */
class HttpMobileBillingClientTest {

    private final ObjectMapper om = new ObjectMapper();

    /** 端口 1 恒连不上，用来制造"连得上地址、连不上服务"的网络失败。 */
    private static final String DEAD_BASE = "http://127.0.0.1:1";

    private HttpServer server;
    private String base;
    /** 桩服务当次要回的 {状态码, 响应体（null = 空体）}。 */
    private final AtomicInteger stubStatus = new AtomicInteger(200);
    private final AtomicReference<String> stubBody = new AtomicReference<>("{}");
    /** 最后一次收到的请求体，用来断言 create 位真的上行了。 */
    private final AtomicReference<String> lastRequest = new AtomicReference<>();
    /** 桩服务收到的请求次数，用来断言 wxvp 不重试。 */
    private final AtomicInteger hits = new AtomicInteger();
    /** 置 true 时桩服务读完请求体直接断开、不回任何响应，模拟「请求已到达但响应丢了」的网络失败。 */
    private final AtomicBoolean stubDrop = new AtomicBoolean(false);

    @Test
    void signInChangesReadsOnePageAndRejectsAnUnreadableOne() throws Exception {
        var page = stubbed(200, "{\"last\":9,\"changes\":[{\"id\":4,\"accountId\":\"acc\",\"all\":false,\"at\":\"2026-12-15T01:02:03.004Z\","
                + "\"keys\":[{\"hash\":\"abc\",\"createdAt\":\"2026-12-14T01:02:03.004Z\"}]},"
                + "{\"id\":5,\"accountId\":\"gone\",\"all\":true,\"deleted\":true,\"at\":\"2026-12-15T01:02:03.004Z\",\"keys\":[]}]}").signInChanges(3);
        assertEquals("cloud", om.readTree(lastRequest.get()).path("reader").asText(), "names itself so the website can tell it has read");
        assertFalse(page.changes().get(0).deleted());
        assertTrue(page.changes().get(1).deleted());
        assertEquals("sign-in-changes", om.readTree(lastRequest.get()).path("action").asText());
        assertEquals(3, om.readTree(lastRequest.get()).path("after").asLong());
        assertEquals(9, page.last());
        assertEquals("abc", page.changes().get(0).keys().get(0).hash());
        assertThrows(MobileBillingException.class, () -> stubbed(200, "{}").signInChanges(0));
    }

    /** dev-board#2970 */
    @Test
    void closedAccountsReadsOnePageAndRejectsAnythingItDoesNotKnow() throws Exception {
        String entry = "{\"accountId\":\"acc\",\"closedAt\":\"2026-12-15T02:00:00.000Z\",\"status\":\"closing\"}";
        var client = stubbed(200, "{\"accounts\":[" + entry + "," + entry.replace("closing", "closed").replace("acc\"", "bcc\"") + "],\"more\":true}");
        var page = client.closedAccounts(java.time.Instant.parse("2026-12-14T00:00:00Z"), "aaa");
        var asked = om.readTree(lastRequest.get());
        assertEquals("closed-accounts 2026-12-14T00:00:00.000Z aaa", asked.path("action").asText() + " " + asked.path("since").asText() + " " + asked.path("after").asText());
        assertEquals(java.util.List.of("acc", "bcc"), page.accounts().stream().map(MobileBillingClient.ClosedAccount::accountId).toList());
        assertEquals(java.time.Instant.parse("2026-12-15T02:00:00Z"), page.accounts().get(0).closedAt());
        assertTrue(page.more());
        client.closedAccounts(null, null);
        assertEquals("{\"action\":\"closed-accounts\"}", lastRequest.get());
        for (String odd : java.util.List.of("{}", "{\"accounts\":[],\"more\":true}", "{\"accounts\":[" + entry + "]}",
                "{\"accounts\":[" + entry.replace("closing", "restored") + "],\"more\":false}",
                "{\"accounts\":[" + entry.replace("acc\"", "\"") + "],\"more\":false}",
                "{\"accounts\":[" + entry.replace("2026", "x") + "],\"more\":false}"))
            assertThrows(MobileBillingException.class, () -> stubbed(200, odd).closedAccounts(null, null), odd);
    }

    /** The website takes three-digit milliseconds only; its own times fall on the hour, where Instant.toString() leaves them out (dev-board#2970). */
    @Test
    void closedAccountsAlwaysSendsTheTimeWithMilliseconds() throws Exception {
        var client = stubbed(200, "{\"accounts\":[],\"more\":false}");
        for (String time : java.util.List.of("2026-12-15T02:00:00.000Z", "2026-12-15T02:00:01.000Z", "2026-12-15T02:00:00.120Z", "2024-02-29T23:00:00.000Z")) {
            client.closedAccounts(java.time.Instant.parse(time), null);
            assertEquals(time, om.readTree(lastRequest.get()).path("since").asText());
        }
    }

    /** dev-board#3046 */
    @Test
    void contentCheckSendsOnlyTheStageAndTheText() throws Exception {
        assertEquals("REVIEW", stubbed(200, "{\"verdict\":\"REVIEW\"}").contentCheck("question", "合成\"问题"));
        assertEquals(om.readTree("{\"action\":\"content-check\",\"stage\":\"question\",\"text\":\"合成\\\"问题\"}"), om.readTree(lastRequest.get()));
        assertEquals("", stubbed(200, "{}").contentCheck("answer", "合成"));
        assertThrows(MobileBillingException.class, () -> stubbed(503, "{\"error\":\"check_failed\"}").contentCheck("answer", "合成"));
        // dev-board#3198: the caller can tell "may have run" from "not available"
        for (int status : new int[]{502, 503}) {
            var failed = assertThrows(MobileBillingException.class, () -> stubbed(status, "{}").contentCheck("answer", "合成"));
            assertEquals(status == 502, com.checkba.service.ai.LlmErrorClassifier.isMaybeProcessed(failed), "" + status);
        }
        stubbed(200, "{\"waived\":1,\"pending\":0}").cloudOperation("acc", "waive-turn", java.util.Map.of("turnTag", "0123456789abcdef0123456789abcdef"));
        assertEquals("waive-turn", om.readTree(lastRequest.get()).path("action").asText());
        assertEquals("acc", om.readTree(lastRequest.get()).path("accountId").asText());
    }

    @Test
    void subscriptionCapabilityIncludesOnlyResolvedAccountWhenPresent() throws Exception {
        var client = stubbed(200, "{\"available\":true,\"productId\":\"pro.monthly.cny.149\"}");
        assertTrue(client.appstoreSubscriptionCapability("account-a").available());
        assertEquals("account-a", om.readTree(lastRequest.get()).path("accountId").asText());
        client.appstoreSubscriptionCapability(null);
        assertFalse(om.readTree(lastRequest.get()).has("accountId"));
        assertEquals("appstore-subscription-capability", om.readTree(lastRequest.get()).path("action").asText());
    }

    @Test
    void subscriptionPrepareAndConfirmUseAccountBoundActions() throws Exception {
        var client = stubbed(200, "{\"productId\":\"pro.monthly.cny.149\",\"appAccountToken\":\"f7331ede-341b-41db-bf3b-d6013b943e9c\"}");
        assertEquals("pro.monthly.cny.149", client.prepareAppstoreSubscription("account-a").productId());
        var prepare = om.readTree(lastRequest.get());
        assertEquals("prepare-appstore-subscription", prepare.path("action").asText());
        assertEquals("account-a", prepare.path("accountId").asText());
        stubBody.set("{\"status\":\"CONFIRMED\",\"subscription\":{\"active\":true}}");
        var result = client.confirmAppstoreSubscription("account-a", "signed.receipt.bytes");
        assertEquals("CONFIRMED", result.status());
        assertEquals(true, result.subscription().get("active"));
        var confirm = om.readTree(lastRequest.get());
        assertEquals("confirm-appstore-subscription", confirm.path("action").asText());
        assertEquals("signed.receipt.bytes", confirm.path("signedTransaction").asText());
        assertEquals(2, hits.get());
    }

    @Test
    void subscriptionPrepareRejectsMalformedToken() {
        var client = stubbed(200, "{\"productId\":\"pro.monthly.cny.149\",\"appAccountToken\":\"not-a-uuid\"}");
        assertThrows(MobileBillingClient.MobileBillingException.class,
                () -> client.prepareAppstoreSubscription("account-a"));
    }

    @BeforeEach
    void startStub() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/internal/account", exchange -> {
            lastRequest.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            hits.incrementAndGet();
            if (stubDrop.get()) {
                exchange.close();
                return;
            }
            String body = stubBody.get();
            byte[] out = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
            if (out.length == 0) {
                // -1 = 明确的"没有响应体"，即官网对 env 未配/secret 不符回的那种空体 404
                exchange.sendResponseHeaders(stubStatus.get(), -1);
            } else {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(stubStatus.get(), out.length);
                exchange.getResponseBody().write(out);
            }
            exchange.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopStub() {
        server.stop(0);
    }

    private HttpMobileBillingClient stubbed(int status, String body) {
        stubStatus.set(status);
        stubBody.set(body);
        return new HttpMobileBillingClient(base, "secret", om);
    }

    @Test
    void balancePreservesSubscriptionSeparatelyFromCash() {
        HttpMobileBillingClient client = stubbed(200, """
                {"balanceCents":0,"currency":"CNY","plan":"paid","subscription":{"active":true,"availableCents":4500,"cloudStorageBytes":3221225472}}
                """);
        var result = client.balance("acct-test");
        assertEquals(0, result.balanceCents());
        assertEquals(true, result.subscription().get("active"));
        assertEquals(4500, result.subscription().get("availableCents"));
        assertEquals(3221225472L, ((Number) result.subscription().get("cloudStorageBytes")).longValue());
    }

    // ==================== 短路与网络 ====================

    @Test
    @DisplayName("base-url/secret 任一未配置：四个动作一律 DISABLED，且不发请求")
    void unconfiguredShortCircuitsToDisabled() {
        for (HttpMobileBillingClient c : new HttpMobileBillingClient[]{
                new HttpMobileBillingClient("", "", om),
                new HttpMobileBillingClient(DEAD_BASE, "", om),
                new HttpMobileBillingClient("", "s", om)}) {
            assertEquals(MobileBillingKind.DISABLED,
                    assertThrows(MobileBillingException.class, () -> c.resolveAccountId("13900000000", null, false)).getKind());
            assertEquals(MobileBillingKind.DISABLED,
                    assertThrows(MobileBillingException.class, () -> c.balance("acct-x")).getKind());
            assertEquals(MobileBillingKind.DISABLED,
                    assertThrows(MobileBillingException.class,
                            () -> c.createRecharge("acct-x", 5000, "idem-0001", null, null, null)).getKind());
            assertEquals(MobileBillingKind.DISABLED,
                    assertThrows(MobileBillingException.class, () -> c.queryRecharge("acct-x", "no-1")).getKind());
        }
    }

    @Test
    @DisplayName("官网连不上：UNAVAILABLE，绝不退化成 NOT_FOUND / 余额 0")
    void unreachableUpstreamIsUnavailable() {
        HttpMobileBillingClient c = new HttpMobileBillingClient(DEAD_BASE, "secret", om);
        assertEquals(MobileBillingKind.UNAVAILABLE,
                assertThrows(MobileBillingException.class, () -> c.balance("acct-x")).getKind());
        assertEquals(MobileBillingKind.UNAVAILABLE,
                assertThrows(MobileBillingException.class,
                        () -> c.createRecharge("acct-x", 5000, "idem-0001", null, null, null)).getKind());
    }

    @Test
    @DisplayName("resolve 的 phone/email 必须恰好给一个：给两个或都不给是调用方编程错误")
    void resolveRequiresExactlyOneIdentity() {
        HttpMobileBillingClient c = new HttpMobileBillingClient(DEAD_BASE, "secret", om);
        assertThrows(IllegalStateException.class, () -> c.resolveAccountId("13900000000", "a@example.com", false));
        assertThrows(IllegalStateException.class, () -> c.resolveAccountId(null, null, false));
        assertThrows(IllegalStateException.class, () -> c.resolveAccountId("  ", " ", false));
    }

    // ==================== create 位（复审 C1） ====================

    @Test
    @DisplayName("resolve 把 create 位显式上行：读路径必须是 false，别指望官网的默认值")
    void resolveSendsCreateFlagExplicitly() {
        HttpMobileBillingClient c = stubbed(200, "{\"accountId\":\"acct-1\"}");

        assertEquals("acct-1", c.resolveAccountId("13900000000", null, false));
        assertTrue(lastRequest.get().contains("\"create\":false"), lastRequest.get());

        assertEquals("acct-1", c.resolveAccountId("13900000000", null, true));
        assertTrue(lastRequest.get().contains("\"create\":true"), lastRequest.get());
    }

    // ==================== 404 的两类（复审 C3） ====================

    @Test
    @DisplayName("空体 404 = 鉴权/配置失败：UNAVAILABLE，绝不是「没有账户」")
    void emptyBody404IsUnavailableNotNotFound() {
        HttpMobileBillingClient c = stubbed(404, null);
        MobileBillingException e =
                assertThrows(MobileBillingException.class, () -> c.balance("acct-x"));
        assertEquals(MobileBillingKind.UNAVAILABLE, e.getKind());
    }

    @Test
    @DisplayName("带 body 的 404 = 真业务查无此物：NOT_FOUND，machineError 留给日志")
    void jsonBody404IsNotFound() {
        HttpMobileBillingClient c = stubbed(404, "{\"error\":\"account_not_found\"}");
        MobileBillingException e =
                assertThrows(MobileBillingException.class, () -> c.balance("acct-x"));
        assertEquals(MobileBillingKind.NOT_FOUND, e.getKind());
        assertEquals("account_not_found", e.getMachineError());
    }

    @Test
    @DisplayName("404 回了一页 HTML（反代/网关）：按不可解析处理，仍是 UNAVAILABLE")
    void html404IsUnavailable() {
        HttpMobileBillingClient c = stubbed(404, "<html><body>404 Not Found</body></html>");
        assertEquals(MobileBillingKind.UNAVAILABLE,
                assertThrows(MobileBillingException.class, () -> c.balance("acct-x")).getKind());
    }

    // ==================== 409 与 outTradeNo（复审 C4） ====================

    @Test
    @DisplayName("409 order_already_paid：ALREADY_PAID 且把 outTradeNo 带出来")
    void alreadyPaidCarriesOutTradeNo() {
        HttpMobileBillingClient c = stubbed(409,
                "{\"error\":\"order_already_paid\",\"outTradeNo\":\"RECHARGE202609040001\"}");
        MobileBillingException e = assertThrows(MobileBillingException.class,
                () -> c.createRecharge("acct-x", 5000, "idem-0001", null, null, null));
        assertEquals(MobileBillingKind.ALREADY_PAID, e.getKind());
        assertEquals("RECHARGE202609040001", e.getOutTradeNo());
    }

    @Test
    @DisplayName("409 idempotency_conflict：IDEMPOTENCY_CONFLICT 且带 outTradeNo")
    void idempotencyConflictCarriesOutTradeNo() {
        HttpMobileBillingClient c = stubbed(409,
                "{\"error\":\"idempotency_conflict\",\"outTradeNo\":\"RECHARGE202609040002\"}");
        MobileBillingException e = assertThrows(MobileBillingException.class,
                () -> c.createRecharge("acct-x", 5000, "idem-0001", null, null, null));
        assertEquals(MobileBillingKind.IDEMPOTENCY_CONFLICT, e.getKind());
        assertEquals("RECHARGE202609040002", e.getOutTradeNo());
    }

    @Test
    @DisplayName("409 回放单号：日志不记原始 outTradeNo（dev-board#2701 第 5 轮 R3）")
    void conflictLogsDoNotCarryOutTradeNo() {
        for (String error : new String[]{"order_already_paid", "idempotency_conflict"}) {
            HttpMobileBillingClient c = stubbed(409,
                    "{\"error\":\"" + error + "\",\"outTradeNo\":\"RECHARGE" + com.checkba.util.CapturedLogs.ENGLISH + "\"}");
            try (com.checkba.util.CapturedLogs logs = new com.checkba.util.CapturedLogs(HttpMobileBillingClient.class.getName())) {
                MobileBillingException e = assertThrows(MobileBillingException.class,
                        () -> c.createRecharge("acct-x", 5000, "idem-0001", null, null, null));
                assertEquals("RECHARGE" + com.checkba.util.CapturedLogs.ENGLISH, e.getOutTradeNo());
                logs.assertClean("统一账户");
            }
        }
    }

    @Test
    @DisplayName("其余 4xx → REJECTED；5xx → UNAVAILABLE")
    void otherFailuresKeepTheirOwnKind() {
        HttpMobileBillingClient rejected = stubbed(400, "{\"error\":\"phone_not_supported_on_site\"}");
        MobileBillingException e = assertThrows(MobileBillingException.class,
                () -> rejected.resolveAccountId("13900000000", null, false));
        assertEquals(MobileBillingKind.REJECTED, e.getKind());
        assertEquals("phone_not_supported_on_site", e.getMachineError());

        HttpMobileBillingClient down = stubbed(500, "{\"error\":\"internal_error\"}");
        assertEquals(MobileBillingKind.UNAVAILABLE,
                assertThrows(MobileBillingException.class, () -> down.balance("acct-x")).getKind());
    }

    // ==================== 小程序虚拟支付（dev-board#427） ====================

    @Test
    @DisplayName("channel=wxvp：三个字段上行，signData/paySig/signature 解回记录")
    void wxvpFieldsGoUpAndSignaturesComeBack() {
        HttpMobileBillingClient c = stubbed(200,
                "{\"present\":\"virtual\",\"outTradeNo\":\"OT-vp-1\",\"amountCents\":1000,"
                        + "\"signData\":\"{}\",\"paySig\":\"aa11\",\"signature\":\"bb22\"}");

        MobileBillingClient.RechargeOrder order = c.createRecharge("acct-x", 1000, "idem-0001",
                "wxvp", "credits_cny_10", "0a1b2c3d4e");

        assertEquals("virtual", order.present());
        assertEquals("aa11", order.paySig());
        assertEquals("bb22", order.signature());
        assertNull(order.codeUrl());
        String sent = lastRequest.get();
        assertTrue(sent.contains("\"channel\":\"wxvp\""), sent);
        assertTrue(sent.contains("\"productId\":\"credits_cny_10\""), sent);
        assertTrue(sent.contains("\"wxCode\":\"0a1b2c3d4e\""), sent);
    }

    @Test
    @DisplayName("channel=wxvp 网络失败只发一次（wxCode 一次性，重试同一 body 必败）；默认通道仍重试一次")
    void wxvpDoesNotRetryOnNetworkFailure() {
        HttpMobileBillingClient c = stubbed(200, "{}");
        stubDrop.set(true);

        MobileBillingException e = assertThrows(MobileBillingException.class,
                () -> c.createRecharge("acct-x", 1000, "idem-0001", "wxvp", "credits_cny_10", "0a1b2c3d4e"));
        assertEquals(MobileBillingKind.UNAVAILABLE, e.getKind());
        assertEquals(1, hits.get(), "wxvp 不许重试");

        hits.set(0);
        assertThrows(MobileBillingException.class,
                () -> c.createRecharge("acct-x", 5000, "idem-0002", null, null, null));
        assertEquals(2, hits.get(), "默认通道维持第一期的重试一次");
    }

    @Test
    @DisplayName("不带 channel（第一期形态）：通道三兄弟一个都不上行")
    void defaultChannelSendsNoChannelFields() {
        HttpMobileBillingClient c = stubbed(200,
                "{\"present\":\"qrcode\",\"outTradeNo\":\"OT-1\",\"amountCents\":5000,\"codeUrl\":\"weixin://x\"}");

        assertEquals("weixin://x",
                c.createRecharge("acct-x", 5000, "idem-0001", null, null, null).codeUrl());
        String sent = lastRequest.get();
        assertFalse(sent.contains("channel"), sent);
        assertFalse(sent.contains("productId"), sent);
        assertFalse(sent.contains("wxCode"), sent);
    }

    @Test
    @DisplayName("400 product_mismatch：REJECTED，但给的是「请更新小程序」而不是「联系客服」")
    void productMismatchHasItsOwnMessage() {
        HttpMobileBillingClient c = stubbed(400, "{\"error\":\"product_mismatch\"}");

        MobileBillingException e = assertThrows(MobileBillingException.class,
                () -> c.createRecharge("acct-x", 9900, "idem-0001", "wxvp", "credits_cny_10", "0a1b"));

        assertEquals(MobileBillingKind.REJECTED, e.getKind());
        assertEquals("product_mismatch", e.getMachineError());
        assertEquals("充值档位与金额不符，请更新小程序后重试", e.getMessage());
    }

    // ==================== iOS 内购（dev-board#426） ====================

    @Test
    @DisplayName("channel=appstore：channel/productId 上行且不带 wxCode，appAccountToken 解回记录")
    void appstoreFieldsGoUpAndTokenComesBack() {
        HttpMobileBillingClient c = stubbed(200,
                "{\"present\":\"native\",\"outTradeNo\":\"OT-ios-1\",\"amountCents\":5000,"
                        + "\"appAccountToken\":\"3f2504e0-4f89-11d3-9a0c-0305e82c3301\"}");

        MobileBillingClient.RechargeOrder order = c.createRecharge("acct-x", 5000, "idem-ios-0001",
                "appstore", "credits.cny.50", null);

        assertEquals("native", order.present());
        assertEquals("3f2504e0-4f89-11d3-9a0c-0305e82c3301", order.appAccountToken());
        assertNull(order.codeUrl());
        assertNull(order.signData());
        String sent = lastRequest.get();
        assertTrue(sent.contains("\"channel\":\"appstore\""), sent);
        assertTrue(sent.contains("\"productId\":\"credits.cny.50\""), sent);
        assertFalse(sent.contains("wxCode"), "appstore 不该往上送 wxCode 键：" + sent);
    }

    @Test
    @DisplayName("channel=wxpay-app：只上行 channel（无 productId/wxCode），七个 SDK 字段解回 appPay")
    void wxpayAppFieldsComeBack() {
        HttpMobileBillingClient c = stubbed(200,
                "{\"present\":\"app\",\"outTradeNo\":\"OT-app-1\",\"amountCents\":5000,"
                        + "\"appId\":\"wxapp1\",\"partnerId\":\"1900000001\",\"prepayId\":\"wx123\","
                        + "\"packageValue\":\"Sign=WXPay\",\"nonceStr\":\"n0nce\",\"timeStamp\":\"1760000000\","
                        + "\"sign\":\"c2lnbg==\"}");

        MobileBillingClient.RechargeOrder order = c.createRecharge("acct-x", 5000, "idem-app-0001",
                "wxpay-app", null, null);

        assertEquals("app", order.present());
        assertEquals("OT-app-1", order.outTradeNo());
        assertEquals("wxapp1", order.appPay().get("appId"));
        assertEquals("1900000001", order.appPay().get("partnerId"));
        assertEquals("wx123", order.appPay().get("prepayId"));
        assertEquals("Sign=WXPay", order.appPay().get("packageValue"));
        assertEquals("n0nce", order.appPay().get("nonceStr"));
        assertEquals("1760000000", order.appPay().get("timeStamp"));
        assertEquals("c2lnbg==", order.appPay().get("sign"));
        assertNull(order.codeUrl());
        String sent = lastRequest.get();
        assertTrue(sent.contains("\"channel\":\"wxpay-app\""), sent);
        assertFalse(sent.contains("productId"), sent);
        assertFalse(sent.contains("wxCode"), sent);
    }

    @Test
    @DisplayName("channel=wxpay-app 网络失败重试一次：幂等键兜底，没有一次性凭证")
    void wxpayAppRetries() {
        HttpMobileBillingClient c = stubbed(200, "{}");
        stubDrop.set(true);

        assertEquals(MobileBillingKind.UNAVAILABLE,
                assertThrows(MobileBillingException.class,
                        () -> c.createRecharge("acct-x", 5000, "idem-app-0002",
                                "wxpay-app", null, null)).getKind());
        assertEquals(2, hits.get());
    }

    @Test
    @DisplayName("channel=wxpay-app：官网 503 channel_unavailable 是「没开通」，翻成 DISABLED 而不是 UNAVAILABLE")
    void wxpayAppChannelOffIsDisabled() {
        MobileBillingException off = assertThrows(MobileBillingException.class,
                () -> stubbed(503, "{\"error\":\"channel_unavailable\"}").createRecharge("acct-x", 5000, "idem-app-0003",
                        "wxpay-app", null, null));
        assertEquals(MobileBillingKind.DISABLED, off.getKind());
        assertEquals("channel_unavailable", off.getMachineError());
    }

    @Test
    @DisplayName("非 APP 通道：appPay 为 null")
    void otherChannelsHaveNoAppPay() {
        HttpMobileBillingClient c = stubbed(200,
                "{\"present\":\"qrcode\",\"outTradeNo\":\"OT-q\",\"amountCents\":5000,\"codeUrl\":\"weixin://x\"}");
        assertNull(c.createRecharge("acct-x", 5000, "idem-q-00001", null, null, null).appPay());
    }

    @Test
    @DisplayName("channel=appstore 网络失败仍重试一次：没有一次性凭证，建单是幂等的")
    void appstoreRetriesLikeDefaultChannel() {
        HttpMobileBillingClient c = stubbed(200, "{}");
        stubDrop.set(true);

        assertEquals(MobileBillingKind.UNAVAILABLE,
                assertThrows(MobileBillingException.class,
                        () -> c.createRecharge("acct-x", 5000, "idem-ios-0002",
                                "appstore", "credits.cny.50", null)).getKind());
        assertEquals(2, hits.get(), "appstore 与默认通道一样重试一次");
    }

    @Test
    @DisplayName("confirm-appstore 成功：action/accountId/outTradeNo/signedTransaction 上行，回状态")
    void confirmAppstoreSuccess() {
        HttpMobileBillingClient c = stubbed(200,
                "{\"status\":\"paid\",\"paid\":true,\"amountCents\":5000}");

        MobileBillingClient.RechargeStatus s = c.confirmAppstore("acct-x", "OT-ios-1", "jws.a.b");

        assertEquals("paid", s.status());
        assertTrue(s.paid());
        assertEquals(5000L, s.amountCents());
        String sent = lastRequest.get();
        assertTrue(sent.contains("\"action\":\"confirm-appstore\""), sent);
        assertTrue(sent.contains("\"accountId\":\"acct-x\""), sent);
        assertTrue(sent.contains("\"outTradeNo\":\"OT-ios-1\""), sent);
        assertTrue(sent.contains("\"signedTransaction\":\"jws.a.b\""), sent);
    }

    @Test
    @DisplayName("confirm-appstore 缺 outTradeNo：这个键干脆不上行，官网用 appAccountToken 反查")
    void confirmAppstoreOmitsBlankOutTradeNo() {
        HttpMobileBillingClient c = stubbed(200,
                "{\"status\":\"paid\",\"paid\":true,\"amountCents\":5000}");

        assertTrue(c.confirmAppstore("acct-x", null, "jws.a.b").paid());
        assertFalse(lastRequest.get().contains("outTradeNo"), lastRequest.get());
    }

    @Test
    @DisplayName("confirm-appstore 的四种失败：400/409 各有自己的话，404 是 NOT_FOUND，网络是 UNAVAILABLE 且不重试")
    void confirmAppstoreFailuresSpeakPurchaseLanguage() {
        // 400 transaction_invalid：验签没过 / 订单不符。交易还没 finish，重试是真的有用
        MobileBillingException invalid = assertThrows(MobileBillingException.class,
                () -> stubbed(400, "{\"error\":\"transaction_invalid\"}")
                        .confirmAppstore("acct-x", "OT-ios-1", "jws"));
        assertEquals(MobileBillingKind.REJECTED, invalid.getKind());
        assertEquals("transaction_invalid", invalid.getMachineError());
        assertEquals("交易验证失败，请稍后重试", invalid.getMessage());

        // 409 transaction_reused：这个 transactionId 已经入过账
        MobileBillingException reused = assertThrows(MobileBillingException.class,
                () -> stubbed(409, "{\"error\":\"transaction_reused\"}")
                        .confirmAppstore("acct-x", "OT-ios-1", "jws"));
        assertEquals(MobileBillingKind.REJECTED, reused.getKind());
        assertEquals("transaction_reused", reused.getMachineError());
        assertEquals("该交易已使用", reused.getMessage());

        // 404 带 body：查无此单
        MobileBillingException missing = assertThrows(MobileBillingException.class,
                () -> stubbed(404, "{\"error\":\"order_not_found\"}")
                        .confirmAppstore("acct-x", "OT-ios-1", "jws"));
        assertEquals(MobileBillingKind.NOT_FOUND, missing.getKind());
        assertEquals("order_not_found", missing.getMachineError());

        // 网络失败：只发一次。确认是写动作，重发换不来「到底入没入账」的确定性
        HttpMobileBillingClient dropping = stubbed(200, "{}");
        stubDrop.set(true);
        hits.set(0);
        assertEquals(MobileBillingKind.UNAVAILABLE,
                assertThrows(MobileBillingException.class,
                        () -> dropping.confirmAppstore("acct-x", "OT-ios-1", "jws")).getKind());
        assertEquals(1, hits.get(), "confirm 不许重试");
        stubDrop.set(false);

        // 未配置：一律短路
        assertEquals(MobileBillingKind.DISABLED,
                assertThrows(MobileBillingException.class,
                        () -> new HttpMobileBillingClient("", "", om)
                                .confirmAppstore("acct-x", "OT-ios-1", "jws")).getKind());
    }

    @Test
    @DisplayName("googleplay 下单与 confirm-googleplay 成功：action/productId/purchaseToken 上行，空 outTradeNo 省略")
    void googleplayCreateAndConfirmSuccess() {
        HttpMobileBillingClient createClient = stubbed(200,
                "{\"outTradeNo\":\"OT-gp-1\",\"amountCents\":1000,\"status\":\"pending\",\"present\":\"native\"}");
        MobileBillingClient.RechargeOrder order = createClient.createRecharge(
                "acct-x", 1000L, "idem-gp-1", "googleplay", "credits.usd.10", null);
        assertEquals("OT-gp-1", order.outTradeNo());
        assertEquals("native", order.present());
        assertTrue(lastRequest.get().contains("\"channel\":\"googleplay\""), lastRequest.get());
        assertTrue(lastRequest.get().contains("\"productId\":\"credits.usd.10\""), lastRequest.get());

        HttpMobileBillingClient confirmClient = stubbed(200,
                "{\"status\":\"paid\",\"paid\":true,\"amountCents\":7200}");
        MobileBillingClient.RechargeStatus s = confirmClient.confirmGooglePlay(
                "acct-x", "OT-gp-1", "credits.usd.10", "tok-1");
        assertEquals("paid", s.status());
        assertTrue(s.paid());
        assertEquals(7200L, s.amountCents());
        String sent = lastRequest.get();
        assertTrue(sent.contains("\"action\":\"confirm-googleplay\""), sent);
        assertTrue(sent.contains("\"accountId\":\"acct-x\""), sent);
        assertTrue(sent.contains("\"outTradeNo\":\"OT-gp-1\""), sent);
        assertTrue(sent.contains("\"productId\":\"credits.usd.10\""), sent);
        assertTrue(sent.contains("\"purchaseToken\":\"tok-1\""), sent);

        assertTrue(confirmClient.confirmGooglePlay("acct-x", null, "credits.usd.10", "tok-1").paid());
        assertFalse(lastRequest.get().contains("outTradeNo"), lastRequest.get());
    }

    @Test
    @DisplayName("confirm-googleplay 的失败映射与不重试/未配置短路")
    void confirmGooglePlayFailures() {
        MobileBillingException invalid = assertThrows(MobileBillingException.class,
                () -> stubbed(400, "{\"error\":\"transaction_invalid\"}")
                        .confirmGooglePlay("acct-x", "OT-gp-1", "credits.usd.10", "tok"));
        assertEquals(MobileBillingKind.REJECTED, invalid.getKind());
        assertEquals("transaction_invalid", invalid.getMachineError());
        assertEquals("交易验证失败，请稍后重试", invalid.getMessage());

        MobileBillingException reused = assertThrows(MobileBillingException.class,
                () -> stubbed(409, "{\"error\":\"transaction_reused\"}")
                        .confirmGooglePlay("acct-x", "OT-gp-1", "credits.usd.10", "tok"));
        assertEquals(MobileBillingKind.REJECTED, reused.getKind());
        assertEquals("transaction_reused", reused.getMachineError());
        assertEquals("该交易已使用", reused.getMessage());

        HttpMobileBillingClient dropping = stubbed(200, "{}");
        stubDrop.set(true);
        hits.set(0);
        assertEquals(MobileBillingKind.UNAVAILABLE,
                assertThrows(MobileBillingException.class,
                        () -> dropping.confirmGooglePlay("acct-x", "OT-gp-1", "credits.usd.10", "tok")).getKind());
        assertEquals(1, hits.get(), "confirm-googleplay 不许重试");
        stubDrop.set(false);

        assertEquals(MobileBillingKind.DISABLED,
                assertThrows(MobileBillingException.class,
                        () -> new HttpMobileBillingClient("", "", om)
                                .confirmGooglePlay("acct-x", "OT-gp-1", "credits.usd.10", "tok")).getKind());
    }

    // ==================== 注销传导（dev-board#434） ====================

    @Test
    @DisplayName("delete-account 200 {deleted:true}：删成功，action 与 accountId 上行")
    void deleteAccountSuccess() {
        HttpMobileBillingClient c = stubbed(200, "{\"deleted\":true}");

        MobileBillingClient.DeleteAccountResult r = c.deleteAccount("acct-x");

        assertTrue(r.deleted());
        assertNull(r.blocker());
        assertTrue(lastRequest.get().contains("\"action\":\"delete-account\""), lastRequest.get());
        assertTrue(lastRequest.get().contains("\"accountId\":\"acct-x\""), lastRequest.get());
    }

    @Test
    @DisplayName("delete-account 200 {deleted:false}：带 blocker 与官网给的可读 message 回来")
    void deleteAccountBlockedCarriesReason() {
        HttpMobileBillingClient c = stubbed(200,
                "{\"deleted\":false,\"blocker\":\"refundable_balance\",\"message\":\"账上还有可退余额\"}");

        MobileBillingClient.DeleteAccountResult r = c.deleteAccount("acct-x");

        assertFalse(r.deleted());
        assertEquals("refundable_balance", r.blocker());
        assertEquals("账上还有可退余额", r.message());
    }

    @Test
    @DisplayName("delete-account 带 body 的 404：官网本来就没有这个账户 = 已删，不是失败")
    void deleteAccountNotFoundCountsAsDeleted() {
        HttpMobileBillingClient c = stubbed(404, "{\"error\":\"account_not_found\"}");
        assertTrue(c.deleteAccount("acct-x").deleted());
    }

    @Test
    @DisplayName("delete-account 空体 404 / 5xx / 连不上：一律抛 UNAVAILABLE，绝不当成「已经删了」")
    void deleteAccountFailuresAreLoud() {
        assertEquals(MobileBillingKind.UNAVAILABLE,
                assertThrows(MobileBillingException.class,
                        () -> stubbed(404, null).deleteAccount("acct-x")).getKind());
        assertEquals(MobileBillingKind.UNAVAILABLE,
                assertThrows(MobileBillingException.class,
                        () -> stubbed(502, "{\"error\":\"key_disable_failed\"}").deleteAccount("acct-x")).getKind());
        assertEquals(MobileBillingKind.UNAVAILABLE,
                assertThrows(MobileBillingException.class,
                        () -> new HttpMobileBillingClient(DEAD_BASE, "secret", om).deleteAccount("acct-x"))
                        .getKind());
        assertEquals(MobileBillingKind.DISABLED,
                assertThrows(MobileBillingException.class,
                        () -> new HttpMobileBillingClient("", "", om).deleteAccount("acct-x")).getKind());
    }

    // ==================== 微信手机号一键登录（dev-board#534） ====================

    @Test
    @DisplayName("wx-phone 成功：action/code 上行，回大陆手机号")
    void wxPhoneSuccess() {
        HttpMobileBillingClient c = stubbed(200, "{\"phone\":\"13800000001\"}");

        assertEquals("13800000001", c.wxPhone("0a1b2c3d4e"));

        String sent = lastRequest.get();
        assertTrue(sent.contains("\"action\":\"wx-phone\""), sent);
        assertTrue(sent.contains("\"code\":\"0a1b2c3d4e\""), sent);
    }

    @Test
    @DisplayName("wx-phone 的三种失败各自翻成登录场景的话，绝不共用计费那句「联系客服」")
    void wxPhoneFailuresSpeakLoginLanguage() {
        // 本机没配 base-url/secret：短路，且这一条的文案是登录场景的，不是「未开通统一账户充值」
        MobileBillingException localOff = assertThrows(MobileBillingException.class,
                () -> new HttpMobileBillingClient("", "", om).wxPhone("0a1b"));
        assertEquals(MobileBillingKind.DISABLED, localOff.getKind());
        assertTrue(localOff.getMessage().contains("未开通微信一键登录"), localOff.getMessage());
        assertEquals(0, hits.get(), "未配置不许发请求");

        // 官网未配小程序 AppSecret：503 wx_not_configured 与本机没配是同一个结论
        MobileBillingException notConfigured = assertThrows(MobileBillingException.class,
                () -> stubbed(503, "{\"error\":\"wx_not_configured\"}").wxPhone("0a1b"));
        assertEquals(MobileBillingKind.DISABLED, notConfigured.getKind());
        assertTrue(notConfigured.getMessage().contains("未开通微信一键登录"), notConfigured.getMessage());

        // code 无效 → 401
        MobileBillingException expired = assertThrows(MobileBillingException.class,
                () -> stubbed(401, "{\"error\":\"invalid_wx_code\"}").wxPhone("0a1b"));
        assertEquals(MobileBillingKind.REJECTED, expired.getKind());
        assertEquals("invalid_wx_code", expired.getMachineError());
        assertTrue(expired.getMessage().contains("微信授权已过期"), expired.getMessage());

        // 非大陆号 → 400
        MobileBillingException region = assertThrows(MobileBillingException.class,
                () -> stubbed(400, "{\"error\":\"unsupported_region\"}").wxPhone("0a1b"));
        assertEquals(MobileBillingKind.REJECTED, region.getKind());
        assertTrue(region.getMessage().contains("仅支持中国大陆手机号"), region.getMessage());
    }

    @Test
    @DisplayName("wx-phone：code 一次性，网络失败只发一次；官网回的号形状不对按上游故障处理")
    void wxPhoneNeverRetriesAndValidatesShape() {
        HttpMobileBillingClient c = stubbed(200, "{}");
        stubDrop.set(true);
        assertEquals(MobileBillingKind.UNAVAILABLE,
                assertThrows(MobileBillingException.class, () -> c.wxPhone("0a1b")).getKind());
        assertEquals(1, hits.get(), "code 一次性，不许重试");

        stubDrop.set(false);
        for (String bad : new String[]{"{}", "{\"phone\":\"\"}", "{\"phone\":\"+8613800000001\"}"}) {
            assertEquals(MobileBillingKind.UNAVAILABLE,
                    assertThrows(MobileBillingException.class,
                            () -> stubbed(200, bad).wxPhone("0a1b")).getKind(),
                    bad);
        }
    }

    @Test
    @DisplayName("plan 是 paid/free 的计费档位，不是套餐名；上游不给才是 null")
    void planIsBillingTierNotPlanName() {
        assertEquals("paid", stubbed(200,
                "{\"balanceCents\":123,\"currency\":\"CNY\",\"plan\":\"paid\"}").balance("a").plan());
        assertEquals("free", stubbed(200,
                "{\"balanceCents\":0,\"currency\":\"CNY\",\"plan\":\"free\"}").balance("a").plan());
        assertNull(stubbed(200, "{\"balanceCents\":0,\"currency\":\"CNY\"}").balance("a").plan());
        // 币种（dev-board#2827）：官网没说就是 null，不补成人民币
        assertEquals("USD", stubbed(200, "{\"balanceCents\":0,\"currency\":\"USD\"}").currency("a"));
        assertNull(stubbed(200, "{\"balanceCents\":0}").currency("a"));
    }

    // ==================== Pro via WeChat APP pay ====================

    @Test
    @DisplayName("pro-quote: request carries action + accountId; available and unavailable shapes parse")
    void proQuoteRequestAndShapes() throws Exception {
        HttpMobileBillingClient c = stubbed(200, "{\"available\":true,\"skuId\":\"pro_monthly_intro\","
                + "\"amountCents\":9900,\"standardAmountCents\":14900,\"introEligible\":true,"
                + "\"introRemainingMonths\":3,\"days\":30}");
        MobileBillingClient.ProQuote q = c.proQuote("acct-x");
        var sent = om.readTree(lastRequest.get());
        assertEquals("pro-quote", sent.path("action").asText());
        assertEquals("acct-x", sent.path("accountId").asText());
        assertEquals(2, sent.size(), sent.toString());
        assertEquals(new MobileBillingClient.ProQuote(true, null, "pro_monthly_intro", 9900, 14900, true, 3, 30), q);

        stubBody.set("{\"available\":false,\"reason\":\"appstore_subscription_active\"}");
        assertEquals(MobileBillingClient.ProQuote.unavailable("appstore_subscription_active"), c.proQuote("acct-x"));

        c.proQuote(null);
        var anonymous = om.readTree(lastRequest.get());
        assertTrue(anonymous.path("accountId").isMissingNode(), "no account: no accountId key");
    }

    @Test
    @DisplayName("create-pro: body shape and present=app PayReq fields come back")
    void createProRequestAndAppPay() throws Exception {
        HttpMobileBillingClient c = stubbed(200,
                "{\"present\":\"app\",\"outTradeNo\":\"OT-pro-1\",\"amountCents\":9900,\"skuId\":\"pro_monthly_intro\","
                        + "\"appId\":\"wxapp1\",\"partnerId\":\"1900000001\",\"prepayId\":\"wx123\","
                        + "\"packageValue\":\"Sign=WXPay\",\"nonceStr\":\"n0nce\",\"timeStamp\":\"1760000000\","
                        + "\"sign\":\"c2lnbg==\"}");
        MobileBillingClient.RechargeOrder order = c.createPro("acct-x", "pro_monthly_intro", 9900, "idem-pro-0001");

        var sent = om.readTree(lastRequest.get());
        assertEquals("create-pro", sent.path("action").asText());
        assertEquals("acct-x", sent.path("accountId").asText());
        assertEquals("pro_monthly_intro", sent.path("skuId").asText());
        assertEquals(9900, sent.path("amountCents").asLong());
        assertEquals("idem-pro-0001", sent.path("idempotencyKey").asText());
        assertEquals(5, sent.size(), sent.toString());
        assertEquals("app", order.present());
        assertEquals("OT-pro-1", order.outTradeNo());
        assertEquals(9900, order.amountCents());
        assertEquals("wx123", order.appPay().get("prepayId"));
        assertEquals("c2lnbg==", order.appPay().get("sign"));
        assertEquals(7, order.appPay().size());
    }

    @Test
    @DisplayName("create-pro retries once on network failure (same idempotency key)")
    void createProRetries() {
        HttpMobileBillingClient c = stubbed(200, "{}");
        stubDrop.set(true);
        assertEquals(MobileBillingKind.UNAVAILABLE, assertThrows(MobileBillingException.class,
                () -> c.createPro("acct-x", "pro_monthly", 14900, "idem-pro-0002")).getKind());
        assertEquals(2, hits.get());
    }

    @Test
    @DisplayName("create-pro error mapping: 503 disabled/channel_unavailable, 409 appstore, 400 product_mismatch, 409 paid")
    void createProErrorMapping() {
        for (String err : new String[]{"disabled", "channel_unavailable"}) {
            MobileBillingException off = assertThrows(MobileBillingException.class,
                    () -> stubbed(503, "{\"error\":\"" + err + "\"}")
                            .createPro("acct-x", "pro_monthly", 14900, "idem-pro-0003"));
            assertEquals(MobileBillingKind.DISABLED, off.getKind(), err);
            assertEquals(err, off.getMachineError());
            assertEquals("App 内购买 Pro 暂未开通", off.getMessage());
        }

        MobileBillingException apple = assertThrows(MobileBillingException.class,
                () -> stubbed(409, "{\"error\":\"appstore_subscription_active\"}")
                        .createPro("acct-x", "pro_monthly", 14900, "idem-pro-0004"));
        assertEquals(MobileBillingKind.REJECTED, apple.getKind());
        assertEquals("appstore_subscription_active", apple.getMachineError());
        assertTrue(apple.getMessage().startsWith("你已有有效的 Apple Pro 订阅"), apple.getMessage());

        MobileBillingException stale = assertThrows(MobileBillingException.class,
                () -> stubbed(400, "{\"error\":\"product_mismatch\",\"skuId\":\"pro_monthly\",\"amountCents\":14900}")
                        .createPro("acct-x", "pro_monthly_intro", 9900, "idem-pro-0005"));
        assertEquals(MobileBillingKind.REJECTED, stale.getKind());
        assertEquals("product_mismatch", stale.getMachineError());
        assertEquals("价格已更新，请重新打开订阅页", stale.getMessage());

        MobileBillingException paid = assertThrows(MobileBillingException.class,
                () -> stubbed(409, "{\"error\":\"order_already_paid\",\"outTradeNo\":\"OT-pro-paid\"}")
                        .createPro("acct-x", "pro_monthly", 14900, "idem-pro-0006"));
        assertEquals(MobileBillingKind.ALREADY_PAID, paid.getKind());
        assertEquals("OT-pro-paid", paid.getOutTradeNo());

        MobileBillingException conflict = assertThrows(MobileBillingException.class,
                () -> stubbed(409, "{\"error\":\"idempotency_conflict\",\"outTradeNo\":\"OT-pro-c\"}")
                        .createPro("acct-x", "pro_monthly", 14900, "idem-pro-0007"));
        assertEquals(MobileBillingKind.IDEMPOTENCY_CONFLICT, conflict.getKind());
        assertEquals("OT-pro-c", conflict.getOutTradeNo());

        // A generic 5xx without a known error stays UNAVAILABLE (not swallowed as DISABLED)
        assertEquals(MobileBillingKind.UNAVAILABLE, assertThrows(MobileBillingException.class,
                () -> stubbed(500, "{\"error\":\"internal\"}")
                        .createPro("acct-x", "pro_monthly", 14900, "idem-pro-0008")).getKind());
    }

    /** dev-board#2701：注销链路的日志只记白名单里的机器码，其余一律记成 unknown。 */
    @org.junit.jupiter.api.Test
    void logsKeepOnlyShortMachineCodes() {
        assertEquals("open_orders", HttpMobileBillingClient.logCategory("open_orders"));
        assertEquals("unknown", HttpMobileBillingClient.logCategory("请联系 13800000000 处理 https://x.example/a?token=1"));
        assertEquals("unknown", HttpMobileBillingClient.logCategory("a".repeat(65)));
        assertEquals("unknown", HttpMobileBillingClient.logCategory("13800000000"));
        assertEquals("unknown", HttpMobileBillingClient.logCategory("awdk_synthetic_test_value"));
        assertNull(HttpMobileBillingClient.logCategory(null));
    }

    /** dev-board#2701 第 4 轮：日志点本身不写出回包里形似手机号或令牌的错误码。 */
    @org.junit.jupiter.api.Test
    void loggingSitesDropPhoneAndTokenShapedCodes() {
        String phone = "13800000000";
        String token = "awdk_synthetic_test_value";
        try (var logs = new com.checkba.util.CapturedLogs(HttpMobileBillingClient.class.getName())) {
            stubbed(200, "{\"deleted\":false,\"blocker\":\"" + phone + "\"}").deleteAccount("acct-x");
            stubbed(404, "{\"error\":\"" + token + "\"}").deleteAccount("acct-x");
            assertThrows(MobileBillingException.class,
                    () -> stubbed(403, "{\"error\":\"" + phone + "\"}").balance("acct-x"));
            String out = logs.text();
            assertFalse(out.contains(phone), out);
            assertFalse(out.contains(token), out);
            assertTrue(out.contains("unknown"), out);
        }
    }
}
