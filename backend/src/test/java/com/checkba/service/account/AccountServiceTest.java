// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.account;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 锁定账户连接契约（商业化改造 PR-B）：
 * - connect 校验通过才落盘，且文件权限 0600（存着明文 awdk_ Key）；
 * - 失败分类：网络不可达 / 鉴权失败 / 业务冲突各走各的分支，5xx 归网络不能清连接；
 * - 任何错误信息都是中文且**不含 Key 明文**；
 * - 官网契约文档记录的两处偏差：ledger 是 {entries:[...]} 包裹，不是裸数组。
 */
class AccountServiceTest {

    private static final String KEY = "awdk_" + "S3cretKeyMaterial0123456789abcdefghij";

    @TempDir
    Path tempDir;

    /** 可编排的出站桩：按入队顺序返回，同时记录收到的请求。 */
    static class StubTransport implements AccountTransport {
        final Deque<Reply> replies = new ArrayDeque<>();
        final List<String> calls = new ArrayList<>();
        final List<String> bodies = new ArrayList<>();
        String lastBearer;

        StubTransport enqueue(int status, String body) {
            replies.add(new Reply(status, body));
            return this;
        }

        StubTransport enqueueNetworkFailure() {
            replies.add(new Reply(Reply.NETWORK_FAILURE, null));
            return this;
        }

        @Override
        public Reply send(String method, String url, String bearerKey, String jsonBody) {
            calls.add(method + " " + url);
            bodies.add(jsonBody == null ? "" : jsonBody);
            lastBearer = bearerKey;
            if (replies.isEmpty()) {
                throw new AssertionError("桩没有为 " + method + " " + url + " 准备响应");
            }
            return replies.poll();
        }

        /** 最近一次 multipart 出站的那一份，供头像上传的形状断言用。 */
        Multipart lastPart;

        @Override
        public Reply sendMultipart(String method, String url, String bearerKey, Multipart part) {
            calls.add(method + " " + url);
            bodies.add("");
            lastBearer = bearerKey;
            lastPart = part;
            if (replies.isEmpty()) {
                throw new AssertionError("桩没有为 " + method + " " + url + " 准备响应");
            }
            return replies.poll();
        }
    }

    @Test
    void compatibilityChallengeUsesAccountTransportAndWhitelistsFields() {
        transport = new StubTransport().enqueue(200, "{\"id\":\"challenge\",\"image\":\"data:image/png;base64,fixture\",\"expiresAt\":123}");
        Map<String, Object> result = service().captchaChallenge(Map.of("phone", "13800138000", "purpose", "reset", "ip", "forged"));
        assertEquals("challenge", result.get("id"));
        assertTrue(transport.calls.get(0).endsWith("/api/auth/captcha-challenge"));
        assertTrue(transport.bodies.get(0).contains("reset"));
        assertFalse(transport.bodies.get(0).contains("forged"));
        assertNull(transport.lastBearer);
    }

    @Test
    void deliveryFailureIsNotAnInvalidPassword() {
        transport = new StubTransport().enqueue(400, "{\"error\":\"sms_send_failed\",\"message\":\"请求过于频繁，60 秒后可重新获取验证码\"}");
        AccountException error = assertThrows(AccountException.class, () -> service().sendLoginCode("13800138000", "token"));
        assertEquals(AccountException.Kind.CONFLICT, error.getKind());
        assertTrue(error.getMessage().contains("60 秒后"));
    }

    private StubTransport transport;

    private AccountService service() {
        return new AccountService(
                com.checkba.service.site.SiteProfileService.pinnedTo("https://www.aiworkdeck.com"),
                tempDir.toString(), transport, null);
    }

    private AccountService connected() {
        transport = new StubTransport().enqueue(200,
                "{\"accountId\":\"acc_9f3a\",\"username\":\"luzhiwei\",\"displayName\":\"陆知微\","
                        + "\"balanceCents\":1980,\"plan\":\"paid\"}");
        AccountService service = service();
        service.connect(KEY);
        return service;
    }

    // ==================== 账户登录（手机号/邮箱直登） ====================

    private static final String ME = "{\"username\":\"luzhiwei\",\"displayName\":\"陆知微\"}";

    @Test
    void verifiedCodeRequiresPasswordWithoutConnecting() {
        transport = new StubTransport().enqueue(200,
                "{\"passwordSetupRequired\":true,\"setupToken\":\"restricted-ticket\",\"account\":\"13800138000\",\"expiresAt\":99}");
        AccountService service = service();
        PasswordSetupRequired stage = assertThrows(PasswordSetupRequired.class,
                () -> service.loginWithPhone("13800138000", "123456"));
        assertEquals("restricted-ticket", stage.challenge().get("setupToken"));
        assertNull(service.currentKeyOrNull());
        assertEquals(1, transport.calls.size(), "must not fetch account profile or connect");
    }

    @Test
    void passwordSetupAndResetUseSeparatePathsAndPreserveWhitespace() {
        transport = new StubTransport().enqueue(200, "{\"ok\":true}").enqueue(200, "{\"ok\":true}");
        AccountService service = service();
        service.passwordOperation("setup", Map.of("setupToken", "ticket", "password", " password "));
        service.passwordOperation("reset", Map.of("phone", "13800138000", "code", "123456", "password", " new-pass "));
        assertTrue(transport.calls.get(0).endsWith("/api/auth/password/setup"));
        assertTrue(transport.calls.get(1).endsWith("/api/auth/password/reset"));
        assertTrue(transport.bodies.get(0).contains(" password "));
        assertNull(service.currentKeyOrNull());
        assertThrows(IllegalArgumentException.class, () -> service.passwordOperation("../exchange-key", Map.of()));
    }

    @Test
    @DisplayName("发验证码：转发到官网 sms-login/send-code，且不带 Bearer（登录阶段还没有 Key）")
    void loginSendCodeForwards() {
        transport = new StubTransport().enqueue(200, "{\"ok\":true}");
        service().sendLoginCode("13800138000", null);
        assertEquals("POST https://www.aiworkdeck.com/api/auth/sms-login/send-code", transport.calls.get(0));
        assertTrue(transport.bodies.get(0).contains("13800138000"), transport.bodies.get(0));
        assertNull(transport.lastBearer, "登录阶段还没有 Key，不该带 Authorization");
    }

    @Test
    @DisplayName("邮箱验证码登录：intl 的验证码账号没有口令，少了这条路他们永远连不上桌面端")
    void emailCodeLoginExchangesKey() {
        transport = new StubTransport()
                .enqueue(200, "{\"key\":\"" + KEY + "\",\"isNewUser\":false}")
                .enqueue(200, ME);
        AccountService service = service();
        service.loginWithEmailCode("alice@example.com", "123456");
        assertEquals("POST https://www.aiworkdeck.com/api/auth/exchange-key", transport.calls.get(0));
        assertTrue(transport.bodies.get(0).contains("alice@example.com"), transport.bodies.get(0));
        assertTrue(transport.bodies.get(0).contains("123456"), transport.bodies.get(0));
    }

    @Test
    @DisplayName("邮箱发码走 mail-login/send-code，且同样透传人机验证 token")
    void emailSendCodeForwards() {
        transport = new StubTransport().enqueue(200, "{\"ok\":true}");
        service().sendLoginCodeByEmail("alice@example.com", "tok-1");
        assertEquals("POST https://www.aiworkdeck.com/api/auth/mail-login/send-code", transport.calls.get(0));
        assertTrue(transport.bodies.get(0).contains("tok-1"), transport.bodies.get(0));
    }

    @Test
    @DisplayName("人机验证 token 必须原样透传——这个请求体是本类拼的，漏掉它桌面端就永远过不了官网那道闸")
    void loginSendCodeForwardsCaptchaToken() {
        transport = new StubTransport().enqueue(200, "{\"ok\":true}");
        service().sendLoginCode("13800138000", "the-captcha-token");
        assertTrue(transport.bodies.get(0).contains("the-captcha-token"),
                "官网启用人机验证后，不带 token 就是 403：" + transport.bodies.get(0));
    }

    @Test
    @DisplayName("人机验证的文案用本地双语，不用官网那句英文——否则中文界面上会冒出英文")
    void captchaMessageIsLocalizedNotUpstreamEnglish() {
        transport = new StubTransport().enqueue(403,
                "{\"error\":\"captcha_failed\",\"message\":\"Verification failed, please try again\"}");
        AccountException e = assertThrows(AccountException.class,
                () -> service().sendLoginCode("13800138000", "bad"));
        assertNotEquals("Verification failed, please try again", e.getMessage(),
                "官网只有英文文案，原样透出去就是中文界面上的英文句子");
        assertTrue(e.getMessage().contains("安全验证") || e.getMessage().contains("security"),
                "应当是本地双语文案：" + e.getMessage());
    }

    @Test
    @DisplayName("官网拒绝人机验证时归为 CONFLICT，不是 UNAUTHORIZED——后者会让上层去清一个还不存在的连接")
    void captchaFailureIsConflictNotUnauthorized() {
        transport = new StubTransport().enqueue(403, "{\"error\":\"captcha_failed\",\"message\":\"nope\"}");
        AccountException e = assertThrows(AccountException.class,
                () -> service().sendLoginCode("13800138000", "bad"));
        assertEquals(AccountException.Kind.CONFLICT, e.getKind());
    }

    @Test
    @DisplayName("拿不到官网的人机验证配置时按「未启用」处理，而不是让人登不进去")
    void captchaConfigFallsBackToDisabled() {
        transport = new StubTransport().enqueue(500, "boom");
        assertNull(service().captchaConfig().get("provider"),
                "配置读不到就渲染不出控件；为此把人挡在门外不划算，发码本身还有限流兜着");
    }

    @Test
    @DisplayName("手机号登录：换 Key 后自动连接并落盘，用户全程看不到 Key")
    void phoneLoginExchangesKeyAndConnects() {
        transport = new StubTransport()
                .enqueue(200, "{\"key\":\"" + KEY + "\",\"isNewUser\":true,\"mustBindPhone\":false}")
                .enqueue(200, ME);
        AccountService service = service();
        Map<String, Object> result = service.loginWithPhone("13800138000", "123456");

        assertEquals("POST https://www.aiworkdeck.com/api/auth/exchange-key", transport.calls.get(0));
        assertEquals("GET https://www.aiworkdeck.com/api/account/me", transport.calls.get(1),
                "换到 Key 之后必须复用 connect 去校验，而不是直接落盘");
        assertEquals(true, result.get("connected"));
        assertEquals(true, result.get("isNewUser"));
        assertEquals("luzhiwei", result.get("username"));
        assertFalse(result.toString().contains(KEY), "返回体不允许出现 Key 明文: " + result);
        assertTrue(Files.exists(tempDir.resolve("account.json")));
        assertTrue(service.isConnected());
    }

    @Test
    @DisplayName("换 Key 请求带上设备名：官网账户页「已连接的设备」靠它显示")
    void exchangeKeyRequestIncludesDeviceName() {
        transport = new StubTransport()
                .enqueue(200, "{\"key\":\"" + KEY + "\",\"isNewUser\":true}")
                .enqueue(200, ME);
        service().loginWithPhone("13800138000", "123456");
        assertTrue(transport.bodies.get(0).contains("\"deviceName\""), transport.bodies.get(0));
    }

    @Test
    @DisplayName("deviceName()：非空、不超 64 字符、带 os 标签")
    void deviceNameIsWellFormed() {
        String name = AccountService.deviceName();
        assertNotNull(name);
        assertFalse(name.isBlank());
        assertTrue(name.length() <= 64, name);
        assertTrue(name.contains("Mac") || name.contains("Windows") || name.contains("Linux") || name.contains("Desktop"),
                name);
    }

    @Test
    @DisplayName("口令登录：国际站主路径，同样换 Key 并连接")
    void passwordLoginExchangesKey() {
        transport = new StubTransport()
                .enqueue(200, "{\"key\":\"" + KEY + "\",\"isNewUser\":false}")
                .enqueue(200, ME);
        Map<String, Object> result = service().loginWithPassword("luzhiwei", "pw12345678");
        assertEquals("POST https://www.aiworkdeck.com/api/auth/exchange-key", transport.calls.get(0));
        assertTrue(transport.bodies.get(0).contains("luzhiwei"));
        assertFalse(transport.bodies.get(0).contains("13800138000"));
        assertEquals(true, result.get("connected"));
        assertEquals(false, result.get("isNewUser"));
    }

    @Test
    @DisplayName("验证码错误：透传官网文案，且绝不落盘")
    void loginFailureSurfacesWebsiteMessageAndPersistsNothing() {
        transport = new StubTransport()
                .enqueue(401, "{\"error\":\"invalid_code\",\"message\":\"验证码错误或已过期\"}");
        AccountService service = service();
        AccountException e = assertThrows(AccountException.class,
                () -> service.loginWithPhone("13800138000", "000000"));
        assertEquals(AccountException.Kind.UNAUTHORIZED, e.getKind());
        assertEquals("验证码错误或已过期", e.getMessage(),
                "登录阶段的 401 是验证码错，不能套用「Key 无效或已被吊销」那句");
        assertFalse(Files.exists(tempDir.resolve("account.json")), "登录失败不得落盘");
        assertFalse(service.isConnected());
    }

    @Test
    @DisplayName("官网没给 message：按 error code 出兜底文案，不是一律「操作失败」")
    void loginFailureFallsBackByErrorCode() {
        transport = new StubTransport().enqueue(401, "{\"error\":\"invalid_credentials\"}");
        AccountException e = assertThrows(AccountException.class,
                () -> service().loginWithPassword("luzhiwei", "wrong"));
        assertTrue(e.getMessage().contains("账号或密码"), e.getMessage());
    }

    @Test
    @DisplayName("超过补绑硬期限：归 CONFLICT 不是 UNAUTHORIZED，且文案给出人工通道")
    void loginBlockedByBindingDeadlineIsConflict() {
        transport = new StubTransport().enqueue(403,
                "{\"error\":\"phone_binding_required\",\"message\":\"该账户尚未绑定手机号，且已超过绑定期限。请邮件联系 hi@aiworkdeck.com 处理\"}");
        AccountException e = assertThrows(AccountException.class,
                () -> service().loginWithPassword("olduser", "pw12345678"));
        // UNAUTHORIZED 会让上层去清本地连接，而这时候根本还没有连接可清
        assertEquals(AccountException.Kind.CONFLICT, e.getKind());
        assertTrue(e.getMessage().contains("hi@aiworkdeck.com"), e.getMessage());
    }

    @Test
    @DisplayName("登录时断网：归 NETWORK，不留下半连接状态")
    void loginNetworkFailureIsNetworkKind() {
        transport = new StubTransport().enqueueNetworkFailure();
        AccountService service = service();
        AccountException e = assertThrows(AccountException.class,
                () -> service.loginWithPhone("13800138000", "123456"));
        assertEquals(AccountException.Kind.NETWORK, e.getKind());
        assertFalse(service.isConnected());
    }

    @Test
    @DisplayName("官网回 200 但没带 key：判 MALFORMED，不能当成功")
    void loginWithoutKeyIsMalformed() {
        transport = new StubTransport().enqueue(200, "{\"isNewUser\":true}");
        AccountException e = assertThrows(AccountException.class,
                () -> service().loginWithPhone("13800138000", "123456"));
        assertEquals(AccountException.Kind.MALFORMED, e.getKind());
    }

    // ==================== connect ====================

    @Test
    @DisplayName("连接成功：落盘 + status 带用户名，且绝不返回 Key 明文")
    void connectPersistsAndNeverExposesKey() {
        AccountService service = connected();

        assertEquals("GET https://www.aiworkdeck.com/api/account/me", transport.calls.get(0));
        assertEquals(KEY, transport.lastBearer, "出站请求必须带 Bearer <key>");

        Map<String, Object> status = service.status();
        assertEquals(true, status.get("connected"));
        assertEquals("luzhiwei", status.get("username"));
        assertEquals("陆知微", status.get("displayName"));
        assertNotNull(status.get("connectedAt"));
        assertFalse(status.toString().contains(KEY), "status 不允许出现 Key 明文: " + status);
        assertTrue(String.valueOf(status.get("keyMasked")).startsWith("awdk_****"));

        assertTrue(Files.exists(tempDir.resolve("account.json")));
        // 新实例（模拟重启）从盘上恢复
        transport = new StubTransport();
        assertTrue(service().isConnected());
    }

    @Test
    @DisplayName("account.json 存明文 Key，权限必须收敛为 0600")
    void accountFileIsOwnerOnly() throws Exception {
        connected();
        Path file = tempDir.resolve("account.json");
        Assumptions.assumeTrue(
                Files.getFileAttributeView(file, PosixFileAttributeView.class) != null, "非 POSIX 文件系统跳过");
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
    }

    @Test
    @DisplayName("401：分类为鉴权失败，中文提示，不落盘")
    void unauthorizedIsClassifiedAndNotPersisted() {
        transport = new StubTransport().enqueue(401, "{\"error\":\"unauthorized\"}");
        AccountException e = assertThrows(AccountException.class, () -> service().connect(KEY));
        assertEquals(AccountException.Kind.UNAUTHORIZED, e.getKind());
        assertTrue(e.getMessage().contains("账户 Key 无效"), e.getMessage());
        assertFalse(e.getMessage().contains(KEY), "错误信息不允许出现 Key 明文");
        assertFalse(Files.exists(tempDir.resolve("account.json")));
    }

    @Test
    @DisplayName("连接超时/断网：分类为网络不可达，中文提示")
    void networkFailureIsClassified() {
        transport = new StubTransport().enqueueNetworkFailure();
        AccountException e = assertThrows(AccountException.class, () -> service().connect(KEY));
        assertEquals(AccountException.Kind.NETWORK, e.getKind());
        assertTrue(e.getMessage().contains("网络"), e.getMessage());
    }

    @Test
    @DisplayName("5xx 归为网络不可达：服务器故障不等于凭据失效，不能据此清连接")
    void serverErrorIsNetworkNotUnauthorized() {
        AccountService service = connected();
        transport.enqueue(503, "gateway down");
        AccountException e = assertThrows(AccountException.class, service::fetchEntitlements);
        assertEquals(AccountException.Kind.NETWORK, e.getKind());
        assertTrue(service.isConnected(), "5xx 之后本地连接必须还在");
    }

    @Test
    @DisplayName("官网维护（dev-board#3198）：说明在维护，连接和凭证都留着；401 照旧算 Key 失效")
    void maintenanceKeepsTheConnectionAndA401StillMeansTheKeyIsGone() {
        AccountService service = connected();
        transport.enqueue(503, com.checkba.service.ServerMaintenance.BODY);
        AccountException down = assertThrows(AccountException.class, service::fetchEntitlements);
        assertEquals(AccountException.Kind.NETWORK, down.getKind());
        assertEquals(com.checkba.service.ServerMaintenance.REASON, down.getReason());
        assertTrue(service.isConnected());
        assertTrue(Files.exists(tempDir.resolve("account.json")));

        transport.enqueue(401, "{\"error\":\"unauthorized\"}");
        AccountException expired = assertThrows(AccountException.class, service::fetchEntitlements);
        assertEquals(AccountException.Kind.UNAUTHORIZED, expired.getKind());
        assertNotEquals(com.checkba.service.ServerMaintenance.REASON, expired.getReason());
    }

    @Test
    @DisplayName("Key 格式不对：本地直接拒绝，一个请求都不发")
    void malformedKeyRejectedWithoutRequest() {
        transport = new StubTransport();
        AccountException e = assertThrows(AccountException.class, () -> service().connect("sk-not-an-awdk"));
        assertEquals(AccountException.Kind.UNAUTHORIZED, e.getKind());
        assertTrue(e.getMessage().contains("awdk_"), e.getMessage());
        assertTrue(transport.calls.isEmpty(), "格式不对不该产生出站请求");
    }

    @Test
    @DisplayName("未连接时拉数据：分类为 NOT_CONNECTED，请求不发出")
    void notConnectedShortCircuits() {
        transport = new StubTransport();
        AccountException e = assertThrows(AccountException.class, () -> service().fetchLedger());
        assertEquals(AccountException.Kind.NOT_CONNECTED, e.getKind());
        assertTrue(transport.calls.isEmpty());
    }

    // ==================== disconnect ====================

    @Test
    @DisplayName("断开：清除本地凭据")
    void disconnectClearsCredential() {
        AccountService service = connected();
        Map<String, Object> status = service.disconnect();
        assertEquals(false, status.get("connected"));
        assertFalse(service.isConnected());
        assertFalse(Files.exists(tempDir.resolve("account.json")));
    }

    @Test
    @DisplayName("退出登录（dev-board#2159）：先让官网吊销本机这把 Key，再删本地凭据")
    void signOutRevokesThisKeyOnTheSite() {
        AccountService service = connected();
        transport.calls.clear();
        transport.enqueue(200, "{\"success\":true}");
        Map<String, Object> status = service.signOut();
        assertEquals(List.of("POST https://www.aiworkdeck.com/api/account/keys/self/revoke"), transport.calls);
        assertEquals(KEY, transport.lastBearer, "the revoke is authenticated by the key being revoked");
        assertEquals(true, status.get("keyRevoked"));
        assertEquals(false, status.get("connected"));
        assertFalse(Files.exists(tempDir.resolve("account.json")));
    }

    @Test
    @DisplayName("退出登录：官网说 Key 已无效（401）也算已失效")
    void signOutTreatsUnauthorizedAsGone() {
        AccountService service = connected();
        transport.enqueue(401, "{\"error\":\"unauthorized\"}");
        assertEquals(true, service.signOut().get("keyRevoked"));
        assertFalse(service.isConnected());
    }

    @Test
    @DisplayName("退出登录：离线或官网尚无该接口时照样断开本地，并报告未吊销")
    void signOutOfflineStillDisconnects() {
        AccountService service = connected();
        transport.enqueueNetworkFailure();
        Map<String, Object> offline = service.signOut();
        assertEquals(false, offline.get("keyRevoked"));
        assertFalse(service.isConnected());

        AccountService again = connected();
        transport.enqueue(404, "{}");
        assertEquals(false, again.signOut().get("keyRevoked"));
        assertFalse(again.isConnected());
    }

    @Test
    @DisplayName("退出登录：没连账户时不发请求")
    void signOutWithoutConnectionSendsNothing() {
        transport = new StubTransport();
        Map<String, Object> status = service().signOut();
        assertEquals(true, status.get("keyRevoked"));
        assertTrue(transport.calls.isEmpty());
    }

    @Test
    @DisplayName("换号重新连接：旧 Key 由官网吊销；同一把 Key 重连不吊销")
    void reconnectWithNewKeyRevokesTheReplacedKey() {
        AccountService service = connected();
        transport.calls.clear();
        transport.enqueue(200, ME).enqueue(200, "{\"success\":true}");
        String next = "awdk_" + "AnotherKeyMaterial0123456789abcdefghij";
        service.connect(next);
        assertEquals(List.of("GET https://www.aiworkdeck.com/api/account/me",
                "POST https://www.aiworkdeck.com/api/account/keys/self/revoke"), transport.calls);
        assertEquals(KEY, transport.lastBearer, "the old key revokes itself");
        assertTrue(service.isConnected());

        transport.calls.clear();
        transport.enqueue(200, ME);
        service.connect(next);
        assertEquals(List.of("GET https://www.aiworkdeck.com/api/account/me"), transport.calls);
    }

    @Test
    @DisplayName("换号时官网连不上：新连接照样成功")
    void reconnectSurvivesRevokeFailure() {
        AccountService service = connected();
        transport.enqueue(200, ME).enqueueNetworkFailure();
        service.connect("awdk_" + "AnotherKeyMaterial0123456789abcdefghij");
        assertTrue(service.isConnected());
    }

    // ==================== 数据拉取 ====================

    @Test
    @DisplayName("ledger 按官网契约解 {entries:[...]}，不是裸数组")
    void ledgerUnwrapsEntries() {
        AccountService service = connected();
        transport.enqueue(200, "{\"entries\":[{\"kind\":\"recharge\",\"amountCents\":1000},"
                + "{\"kind\":\"ai_alloc\",\"amountCents\":-500}]}");
        List<Map<String, Object>> entries = service.fetchLedger();
        assertEquals(2, entries.size());
        assertEquals("ai_alloc", entries.get(1).get("kind"));
    }

    @Test
    @DisplayName("entitlements 解 {entitlements:[...]}，并刷新 lastSyncAt")
    void entitlementsUnwrapAndTouchSync() {
        AccountService service = connected();
        transport.enqueue(200, "{\"entitlements\":[{\"feature\":\"clipboard.unlimited\","
                + "\"purchasedAt\":\"2026-08-01T00:00:00Z\",\"orderId\":\"o1\"}]}");
        List<Map<String, Object>> list = service.fetchEntitlements();
        assertEquals(1, list.size());
        assertEquals("clipboard.unlimited", list.get(0).get("feature"));
        assertNotNull(service.status().get("lastSyncAt"));
    }

    @Test
    @DisplayName("ai-key upgrade requirement prompts an update and preserves the account")
    void aiKeyUpgradeRequiredGivesGuidance() {
        AccountService service = connected();
        transport.enqueue(409, "{\"error\":\"client_upgrade_required\"}");
        AccountException e = assertThrows(AccountException.class, service::fetchAiKey);
        assertEquals(AccountException.Kind.CONFLICT, e.getKind());
        assertEquals("client_upgrade_required", e.getReason());
        assertEquals("请更新客户端后重试", e.getMessage());
        assertEquals(true, service.status().get("connected"));
    }

    @Test
    @DisplayName("ai-key 409 no_credits：引导去充值，且文案不得像掉线")
    void aiKeyNoCreditsGivesGuidance() {
        AccountService service = connected();
        transport.enqueue(409, "{\"error\":\"no_credits\"}");
        AccountException e = assertThrows(AccountException.class, service::fetchAiKey);
        assertEquals(AccountException.Kind.CONFLICT, e.getKind());
        assertEquals("账户余额为空，到官网充值后即可使用平台 AI", e.getMessage());
        for (String marker : new String[] {"登录", "未授权", "请先"}) {
            assertFalse(e.getMessage().contains(marker), "Credits 文案不得含「" + marker + "」");
        }
    }

    @Test
    @DisplayName("ai-key 409 no_allocation：旧版官网的分支仍能给出可读引导")
    void aiKeyLegacyNoAllocationStillHandled() {
        // 官网 Credits 重构后不再返回这个码，但桌面端可能连到尚未升级的官网
        AccountService service = connected();
        transport.enqueue(409, "{\"error\":\"no_allocation\"}");
        AccountException e = assertThrows(AccountException.class, service::fetchAiKey);
        assertEquals(AccountException.Kind.CONFLICT, e.getKind());
        assertEquals("官网尚未为该账户签发 AI 通道密钥，到官网账户页看一下", e.getMessage());
    }

    @Test
    @DisplayName("官网 4xx 带业务机器码时按 REJECTED 透传，不折叠成 Key 无效（dev-board#496 裁决 4）")
    void businessRejectionIsNotFoldedIntoUnauthorized() {
        AccountService service = connected();
        transport.enqueue(403, "{\"error\":\"phone_required\"}");
        AccountException e = assertThrows(AccountException.class, service::fetchTeam);
        assertEquals(AccountException.Kind.REJECTED, e.getKind());
        assertEquals("phone_required", e.getReason());
        assertTrue(e.getMessage().contains("绑定手机号"), e.getMessage());
        for (String banned : new String[] {"登录", "未授权", "请先"}) {
            assertFalse(e.getMessage().contains(banned), "文案红线：" + banned);
        }

        // 403 但没有业务机器码：仍是凭据失效
        transport.enqueue(403, "{\"error\":\"unauthorized\"}");
        AccountException plain = assertThrows(AccountException.class, service::fetchTeam);
        assertEquals(AccountException.Kind.UNAUTHORIZED, plain.getKind());

        // 失效后重新连接，独立验证 409 的业务分类。
        transport.enqueue(200, ME);
        service.connect(KEY);
        // 409 already_in_team 同样带码回来
        transport.enqueue(409, "{\"error\":\"already_in_team\"}");
        AccountException conflict = assertThrows(AccountException.class, service::fetchTeam);
        assertEquals(AccountException.Kind.REJECTED, conflict.getKind());
        assertEquals("already_in_team", conflict.getReason());
    }

    @Test
    @DisplayName("账户类信封不许带 4010，否则前端会误清会话/跳登录页")
    void accountMessagesDoNotLookLikeAuthErrors() {
        // PR4-0 起 frontend/src/services/api.js 只认 code === 4010 判定未登录（清 session，
        // 浏览器端还会 reLaunch 登录页），不再做中文子串匹配。账户未连接、未分配额度都与
        // 登录无关：它们经两处 @ExceptionHandler(AccountException) 转信封时必须是 code=1。
        AccountService notConnected = service();
        AccountException notConnectedEx = assertThrows(AccountException.class, notConnected::fetchProfile);

        AccountService service = connected();
        transport.enqueue(409, "{\"error\":\"no_allocation\"}");
        AccountException noAllocationEx = assertThrows(AccountException.class, service::fetchAiKey);

        var accountController = new com.checkba.controller.AccountController(null, null, null, null, null, null, null, null, null, null);
        var keyController = new com.checkba.controller.PlatformAiKeyController(null, null);
        for (AccountException e : new AccountException[] {notConnectedEx, noAllocationEx}) {
            assertEquals(1, accountController.handleAccountException(e).getBody().get("code"),
                    "AccountController 信封不许带 4010：" + e.getMessage());
            assertEquals(1, keyController.handleAccountException(e).getBody().get("code"),
                    "PlatformAiKeyController 信封不许带 4010：" + e.getMessage());
        }
    }

    @Test
    @DisplayName("ai-key 成功：返回 openrouterKey 与 limitUsd")
    void aiKeySuccess() {
        AccountService service = connected();
        transport.enqueue(200, "{\"openrouterKey\":\"sk-or-v1-provisioned\",\"limitUsd\":5.0}");
        Map<String, Object> body = service.fetchAiKey();
        assertEquals("sk-or-v1-provisioned", body.get("openrouterKey"));
        assertEquals(5.0, ((Number) body.get("limitUsd")).doubleValue(), 1e-9);
    }

    @Test
    @DisplayName("ai-key 首次网络失败（官网冷启动）：自动重试一次，用户无需再登录")
    void aiKeyRetriesOnceOnNetworkFailure() {
        AccountService service = connected();
        transport.enqueueNetworkFailure().enqueue(200, "{\"openrouterKey\":\"sk-or-v1-retry\",\"limitUsd\":5.0}");
        assertEquals("sk-or-v1-retry", service.fetchAiKey().get("openrouterKey"));
    }

    @Test
    @DisplayName("ai-key 连续两次网络失败：仍报 NETWORK，不无限重试")
    void aiKeyRetryIsBounded() {
        AccountService service = connected();
        transport.enqueueNetworkFailure().enqueueNetworkFailure();
        assertEquals(AccountException.Kind.NETWORK, assertThrows(AccountException.class, service::fetchAiKey).getKind());
    }

    @Test
    @DisplayName("ai-usage：返回额度三个数，hasKey 区分「未分配额度」")
    void aiUsageReturnsQuota() {
        AccountService service = connected();
        transport.enqueue(200, "{\"configured\":true,\"hasKey\":true,"
                + "\"limitUsd\":5.0,\"usageUsd\":1.25,\"remainingUsd\":3.75}");
        Map<String, Object> body = service.fetchAiUsage();
        assertEquals("GET https://www.aiworkdeck.com/api/account/ai-usage",
                transport.calls.get(transport.calls.size() - 1));
        assertEquals(Boolean.TRUE, body.get("hasKey"));
        assertEquals(3.75, ((Number) body.get("remainingUsd")).doubleValue(), 1e-9);
    }

    @Test
    @DisplayName("ai-usage 端点不存在（旧官网）：抛 MALFORMED 由调用方降级，不拖垮整个用量面板")
    void aiUsageMissingEndpointIsRecoverable() {
        AccountService service = connected();
        transport.enqueue(404, "{}");
        AccountException e = assertThrows(AccountException.class, service::fetchAiUsage);
        assertEquals(AccountException.Kind.MALFORMED, e.getKind());
    }

    @Test
    @DisplayName("官网返回非 JSON：分类为 MALFORMED，不当成鉴权失败")
    void malformedBodyIsClassified() {
        AccountService service = connected();
        transport.enqueue(200, "<html>502 bad gateway</html>");
        AccountException e = assertThrows(AccountException.class, service::fetchLedger);
        assertEquals(AccountException.Kind.MALFORMED, e.getKind());
    }

    // ==================== 会员与充值（dev-board#183/#184） ====================

    @Test
    @DisplayName("membership：全量转发 GET /api/account/membership")
    void fetchMembershipForwards() {
        AccountService service = connected();
        transport.enqueue(200, "{\"growthPoints\":10,\"topupCents\":2000,\"spendCents\":500,"
                + "\"tier\":{\"key\":\"silver\",\"level\":2,\"nameZh\":\"白银\",\"nameEn\":\"Silver\",\"bonusPermille\":10},"
                + "\"nextTier\":null,\"tiers\":[]}");
        Map<String, Object> body = service.fetchMembership();
        assertEquals("GET https://www.aiworkdeck.com/api/account/membership",
                transport.calls.get(transport.calls.size() - 1));
        assertEquals(10, body.get("growthPoints"));
        assertNull(body.get("nextTier"));
    }

    @Test
    @DisplayName("membership：官网 401 只归 UNAUTHORIZED，不触碰 LicenseService——只有 connect() 才写解锁票据")
    void fetchMembershipUnauthorizedDoesNotTouchLicense() {
        com.checkba.service.LicenseService license =
                org.mockito.Mockito.mock(com.checkba.service.LicenseService.class);
        transport = new StubTransport()
                .enqueue(200, ME) // connect() 的 /api/account/me
                .enqueue(401, "{\"error\":\"unauthorized\"}"); // membership
        AccountService service = new AccountService(
                com.checkba.service.site.SiteProfileService.pinnedTo("https://www.aiworkdeck.com"),
                tempDir.toString(), transport, license);
        service.connect(KEY);
        org.mockito.Mockito.reset(license); // connect() 已经合法地碰过一次，只关心 membership 之后

        AccountException e = assertThrows(AccountException.class, service::fetchMembership);
        assertEquals(AccountException.Kind.UNAUTHORIZED, e.getKind());
        org.mockito.Mockito.verifyNoInteractions(license);
    }

    @Test
    @DisplayName("recharge：POST /api/payment/create 带 amount/kind/idempotencyKey，微信站 present:qrcode 原样透传")
    void createRechargeForwardsWechatShape() {
        AccountService service = connected();
        transport.enqueue(200, "{\"success\":true,\"present\":\"qrcode\",\"outTradeNo\":\"T1\","
                + "\"codeUrl\":\"weixin://wxpay/bizpayurl?pr=abc\",\"qrCode\":\"data:image/png;base64,xx\",\"amount\":1000}");
        Map<String, Object> body = service.createRecharge(1000, "idem-key-1");

        assertEquals("POST https://www.aiworkdeck.com/api/payment/create",
                transport.calls.get(transport.calls.size() - 1));
        String reqBody = transport.bodies.get(transport.bodies.size() - 1);
        assertTrue(reqBody.contains("\"amount\":1000"), reqBody);
        assertTrue(reqBody.contains("\"kind\":\"recharge\""), reqBody);
        assertTrue(reqBody.contains("idem-key-1"), reqBody);
        assertEquals(KEY, transport.lastBearer);
        assertEquals("qrcode", body.get("present"));
        assertEquals("T1", body.get("outTradeNo"));
    }

    @Test
    @DisplayName("recharge：Stripe 站 present:redirect 形状原样透传，桌面端不分叉")
    void createRechargeForwardsStripeShape() {
        AccountService service = connected();
        transport.enqueue(200, "{\"success\":true,\"present\":\"redirect\",\"outTradeNo\":\"T2\","
                + "\"amount\":1000,\"redirectUrl\":\"https://checkout.stripe.com/xyz\"}");
        Map<String, Object> body = service.createRecharge(1000, "idem-key-2");
        assertEquals("redirect", body.get("present"));
        assertEquals("https://checkout.stripe.com/xyz", body.get("redirectUrl"));
    }

    @Test
    @DisplayName("recharge：未连接账户直接 NOT_CONNECTED，一个请求都不发")
    void createRechargeNotConnectedShortCircuits() {
        transport = new StubTransport();
        AccountException e = assertThrows(AccountException.class, () -> service().createRecharge(1000, "idem"));
        assertEquals(AccountException.Kind.NOT_CONNECTED, e.getKind());
        assertTrue(transport.calls.isEmpty());
    }

    @Test
    @DisplayName("recharge/status：转发 GET /api/payment/query?outTradeNo=xxx，字段原样透传")
    void queryRechargeForwards() {
        AccountService service = connected();
        transport.enqueue(200, "{\"outTradeNo\":\"T1\",\"status\":\"paid\"}");
        Map<String, Object> body = service.queryRecharge("T1");
        assertEquals("GET https://www.aiworkdeck.com/api/payment/query?outTradeNo=T1",
                transport.calls.get(transport.calls.size() - 1));
        assertEquals("paid", body.get("status"));
    }

    @Test
    @DisplayName("recharge/status：查到 order.status=paid 时作废余额缓存，chip 刷新读到的必须是新余额")
    void queryRechargePaidInvalidatesBalanceCache() {
        AccountService service = connected();
        // 先把 profile 缓存喂热（balanceSnapshot 会拉 profile + membership）
        transport.enqueue(200, "{\"balanceCents\":100,\"plan\":\"paid\"}");
        transport.enqueue(200, "{\"tier\":null}");
        service.balanceSnapshot();
        // 查询到已支付
        transport.enqueue(200, "{\"success\":true,\"order\":{\"outTradeNo\":\"T1\",\"status\":\"paid\"}}");
        service.queryRecharge("T1");
        // 再取余额必须重新出站（缓存已作废），拿到充值后的新值
        transport.enqueue(200, "{\"balanceCents\":10100,\"plan\":\"paid\"}");
        transport.enqueue(200, "{\"tier\":null}");
        Map<String, Object> snapshot = service.balanceSnapshot();
        assertEquals(10100, snapshot.get("balanceCents"));
    }

    // ==================== 试用计量 v0.1.1（权威在账户站） ====================

    @Test
    @DisplayName("trial：未连接 {connected:false}，一个请求都不发")
    void trialSnapshotNotConnected() {
        transport = new StubTransport();
        assertEquals(false, service().trialSnapshot().get("connected"));
        assertTrue(transport.calls.isEmpty());
    }

    @Test
    @DisplayName("trial：与 /api/account/balance 同一代理——Bearer awdk_ 打 GET /api/account/trial，60 秒内走缓存")
    void trialSnapshotProxiesAndCaches() {
        AccountService service = connected();
        transport.enqueue(200, "{\"granted\":true,\"status\":\"active\",\"remainingDays\":12,\"remainingCalls\":70}");
        Map<String, Object> first = service.trialSnapshot();
        assertEquals("GET https://www.aiworkdeck.com/api/account/trial", transport.calls.get(transport.calls.size() - 1));
        assertEquals(KEY, transport.lastBearer);
        assertEquals(true, first.get("available"));
        @SuppressWarnings("unchecked") Map<String, Object> trial = (Map<String, Object>) first.get("trial");
        assertEquals(70, trial.get("remainingCalls"));
        int calls = transport.calls.size();
        service.trialSnapshot();
        assertEquals(calls, transport.calls.size(), "TTL 内不该再出站");
        service.clearTrialCache();
        transport.enqueue(200, "{\"granted\":true,\"remainingCalls\":69}");
        service.trialSnapshot();
        assertEquals(calls + 1, transport.calls.size());
    }

    @Test
    @DisplayName("trial：官网不可达降级 available:false，不抛")
    void trialSnapshotDegradesOnNetworkFailure() {
        AccountService service = connected();
        transport.enqueueNetworkFailure();
        Map<String, Object> r = service.trialSnapshot();
        assertEquals(true, r.get("connected"));
        assertEquals(false, r.get("available"));
    }

    @Test
    @DisplayName("trial：回合上报 POST /api/account/trial/turns 原样转发 turnId")
    void reportTrialTurnPosts() {
        AccountService service = connected();
        transport.enqueue(200, "{\"counted\":true}");
        Map<String, Object> r = service.reportTrialTurn(service.accountFingerprintOrNull(), Map.of("turnId", "run-1", "outcome", "completed"));
        assertEquals("POST https://www.aiworkdeck.com/api/account/trial/turns", transport.calls.get(transport.calls.size() - 1));
        assertTrue(transport.bodies.get(transport.bodies.size() - 1).contains("run-1"));
        assertEquals(true, r.get("counted"));
    }

    @Test
    void trialReportAfterAccountSwitchNeverSendsUnderNewAccount() {
        AccountService service = connected();
        String owner = service.accountFingerprintOrNull();
        transport.enqueue(200, ME).enqueue(200, "{\"success\":true}"); // /me, then the replaced key is revoked (dev-board#2159)
        service.connect("awdk_SecondSyntheticAccountKey0123456789");
        int calls = transport.calls.size();
        assertTrue(service.reportTrialTurn(owner, Map.of("turnId", "run-a")).isEmpty());
        assertEquals(calls, transport.calls.size());
        service.disconnect();
        assertTrue(service.reportTrialTurn(owner, Map.of("turnId", "run-a")).isEmpty());
        assertEquals(calls, transport.calls.size());
    }

    @Test
    @DisplayName("trial：trial_exhausted / trial_expired 机器码有人话，条款只写「以协议为准」")
    void trialRejectMessages() {
        assertTrue(AccountService.rejectedMessage("trial_exhausted").contains("以协议为准")
                || AccountService.rejectedMessage("trial_exhausted").contains("agreement"));
        assertTrue(AccountService.rejectedMessage("trial_expired").contains("以协议为准")
                || AccountService.rejectedMessage("trial_expired").contains("agreement"));
    }

    @Test
    @DisplayName("balance：未连接账户返回 {connected:false}，一个请求都不发")
    void balanceSnapshotNotConnected() {
        transport = new StubTransport();
        Map<String, Object> result = service().balanceSnapshot();
        assertEquals(false, result.get("connected"));
        assertTrue(transport.calls.isEmpty());
    }

    @Test
    @DisplayName("balance：已连接时装配 profile + membership 摘要（只取四个展示字段）")
    void balanceSnapshotAssemblesProfileAndMembership() {
        AccountService service = connected();
        transport.enqueue(200, "{\"balanceCents\":500,\"plan\":\"free\"}");
        transport.enqueue(200, "{\"tier\":{\"key\":\"silver\",\"level\":2,\"nameZh\":\"白银\",\"nameEn\":\"Silver\",\"bonusPermille\":10}}");

        Map<String, Object> result = service.balanceSnapshot();

        assertEquals(true, result.get("connected"));
        assertEquals(500, result.get("balanceCents"));
        assertEquals("free", result.get("plan"));
        @SuppressWarnings("unchecked")
        Map<String, Object> membership = (Map<String, Object>) result.get("membership");
        assertNotNull(membership);
        assertEquals("silver", membership.get("key"));
        assertEquals(2, membership.get("level"));
        assertFalse(membership.containsKey("bonusPermille"), "balance 只挑四个展示字段，摘要不是全量转发");
    }

    @Test
    @DisplayName("balance：包晴天积分通道透传 billingLine 与 bqtMember")
    void balanceSnapshotPassesBqtMember() {
        AccountService service = connected();
        transport.enqueue(200, "{\"balanceCents\":12345,\"plan\":\"pro\",\"billingLine\":\"bqt\","
                + "\"bqtMember\":{\"points\":\"1234.5\",\"cents\":12345,\"outstandingCents\":0,\"failedCount\":0,"
                + "\"centsPerPoint\":10,\"levelCode\":\"GROWTH\",\"status\":\"ACTIVE\",\"aiWorkbench\":true,"
                + "\"expireAt\":\"2027-01-01T00:00:00Z\",\"fetchedAt\":\"2026-11-05T00:00:00Z\",\"rechargeAllowed\":false}}");
        transport.enqueue(200, "{}");

        Map<String, Object> result = service.balanceSnapshot();

        assertEquals("bqt", result.get("billingLine"));
        @SuppressWarnings("unchecked")
        Map<String, Object> member = (Map<String, Object>) result.get("bqtMember");
        assertEquals("GROWTH", member.get("levelCode"));
        assertEquals("1234.5", member.get("points"));
        assertEquals(12345, member.get("cents"));
    }

    @Test
    @DisplayName("balance：旧官网没有 billingLine 时记 standard、bqtMember 为 null")
    void balanceSnapshotDefaultsToStandardLine() {
        AccountService service = connected();
        transport.enqueue(200, "{\"balanceCents\":500,\"plan\":\"free\"}");
        transport.enqueue(200, "{}");
        Map<String, Object> result = service.balanceSnapshot();
        assertEquals("standard", result.get("billingLine"));
        assertTrue(result.containsKey("bqtMember"));
        assertNull(result.get("bqtMember"));
    }

    @Test
    @DisplayName("balance：普通计费线也透传 bqtMember（绑定了包晴天的账户，积分优先抵 DeepSeek）")
    void balanceSnapshotPassesBqtMemberOnStandardLine() {
        AccountService service = connected();
        transport.enqueue(200, "{\"balanceCents\":500,\"plan\":\"free\",\"billingLine\":\"standard\",\"bqtMember\":{\"points\":\"1\"}}");
        transport.enqueue(200, "{}");
        Map<String, Object> result = service.balanceSnapshot();
        assertEquals("standard", result.get("billingLine"));
        @SuppressWarnings("unchecked")
        Map<String, Object> member = (Map<String, Object>) result.get("bqtMember");
        assertEquals("1", member.get("points"));
    }

    @Test
    @DisplayName("包晴天拒绝码：403 不判凭据失效，充值端点回 bqt_recharge_via_bqt 带 reason")
    void bqtRefusalsDoNotExpireTheAccount() {
        AccountService service = connected();
        transport.enqueue(403, "{\"error\":\"bqt_member_invalid\"}");
        AccountException e = assertThrows(AccountException.class, service::fetchProfile);
        assertEquals(AccountException.Kind.REJECTED, e.getKind());
        assertEquals("bqt_member_invalid", e.getReason());
        assertTrue(service.isConnected(), "会员失效不是 Key 失效，账户必须保持连接");

        transport.enqueue(403, "{\"error\":\"bqt_recharge_via_bqt\"}");
        AccountException recharge = assertThrows(AccountException.class,
                () -> service.createRecharge(5000, "idem"));
        assertEquals("bqt_recharge_via_bqt", recharge.getReason());

        transport.enqueue(402, "{\"error\":\"bqt_insufficient_points\"}");
        AccountException key = assertThrows(AccountException.class, service::fetchAiKey);
        assertEquals("bqt_insufficient_points", key.getReason());
        assertTrue(service.isConnected());
    }

    @Test
    @DisplayName("包晴天拒绝码能从模型网关的异常链里认出来")
    void bqtCodeFoundInErrorChain() {
        RuntimeException err = new RuntimeException("stream failed", new RuntimeException(
                "{\"error\":{\"code\":\"bqt_ai_closed\",\"message\":\"AI closed\"}}"));
        assertEquals("bqt_ai_closed", BqtBilling.errorCodeIn(err));
        assertNull(BqtBilling.errorCodeIn(new RuntimeException("status code: 402 insufficient credits")));
        assertNull(BqtBilling.errorCodeIn("xbqt_ai_closed_y"));
    }

    @Test
    @DisplayName("balance：TTL 窗口内重复调用不再打官网——profile 60 秒、membership 10 分钟")
    void balanceSnapshotCachesWithinTtl() {
        AccountService service = connected();
        transport.enqueue(200, "{\"balanceCents\":500,\"plan\":\"free\"}");
        transport.enqueue(200, "{\"tier\":{\"key\":\"silver\"}}");
        service.balanceSnapshot();
        int callsAfterFirst = transport.calls.size();

        service.balanceSnapshot();
        service.balanceSnapshot();

        assertEquals(callsAfterFirst, transport.calls.size(), "TTL 窗口内不该再发官网请求");
    }

    @Test
    @DisplayName("balance：换账户后 clearBalanceCache 令缓存整体作废，下一次调用重新拉取新数据")
    void balanceSnapshotInvalidatedAfterClear() {
        AccountService service = connected();
        transport.enqueue(200, "{\"balanceCents\":500,\"plan\":\"free\"}");
        transport.enqueue(200, "{\"tier\":{\"key\":\"silver\"}}");
        service.balanceSnapshot();
        int callsBefore = transport.calls.size();

        service.clearBalanceCache();
        transport.enqueue(200, "{\"balanceCents\":900,\"plan\":\"paid\"}");
        transport.enqueue(200, "{\"tier\":{\"key\":\"gold\"}}");
        Map<String, Object> result = service.balanceSnapshot();

        assertTrue(transport.calls.size() > callsBefore, "清缓存之后必须重新发请求，不能继续吃旧值");
        assertEquals(900, result.get("balanceCents"),
                "换账户没清缓存的话，新账户会在 TTL 到期前一直看到上一个账户的余额");
    }

    @Test
    @DisplayName("balance：官网不可达时降级为 {connected:true, available:false}，同 usage 端点的口径")
    void balanceSnapshotDegradesWhenUnreachable() {
        AccountService service = connected();
        transport.enqueueNetworkFailure();
        Map<String, Object> result = service.balanceSnapshot();
        assertEquals(true, result.get("connected"));
        assertEquals(false, result.get("available"));
        assertNull(result.get("balanceCents"), "降级态不该带一个假的余额数字");
    }

    @Test
    @DisplayName("balance：membership 拉取失败单独降级为 null，不拖垮已经拿到的余额")
    void balanceSnapshotMembershipDegradesIndependently() {
        AccountService service = connected();
        transport.enqueue(200, "{\"balanceCents\":500,\"plan\":\"free\"}");
        transport.enqueueNetworkFailure(); // membership 这一路失败
        Map<String, Object> result = service.balanceSnapshot();
        assertEquals(true, result.get("connected"));
        assertEquals(500, result.get("balanceCents"), "余额段不该被 membership 的失败一起拖垮");
        assertTrue(result.containsKey("membership"), "字段形状必须稳定：即使拿不到也要有这个键");
        assertNull(result.get("membership"));
    }

    // ==================== 配置红线 ====================

    @Test
    @DisplayName("base-url 配成 http 直接拒绝：明文 Key 不允许走未加密通道")
    void httpBaseUrlRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new AccountService(com.checkba.service.site.SiteProfileService.pinnedTo("http://www.aiworkdeck.com"), tempDir.toString(), new StubTransport(), null));
        assertTrue(e.getMessage().contains("https"), e.getMessage());
    }

    @Test
    @DisplayName("dev-board#1899：在默认站点上登录成功 = 选了这个站点，写下 site.json（组件包/广场/更新检查才放行）")
    void connectRecordsTheSiteChoice() {
        com.checkba.service.site.SiteProperties props = new com.checkba.service.site.SiteProperties();
        props.setDefaultSite("cn");
        for (String[] row : new String[][]{{"cn", "https://www.aiworkdeck.com"}, {"intl", "https://www.workdeck.ai"}}) {
            com.checkba.service.site.SiteProperties.Site s = new com.checkba.service.site.SiteProperties.Site();
            s.setEnabled(true);
            s.setBaseUrl(row[1]);
            props.getSites().put(row[0], s);
        }
        com.checkba.service.site.SiteProfileService sites = new com.checkba.service.site.SiteProfileService(
                true, "https://www.aiworkdeck.com", "cn", tempDir.toString(), props);
        assertFalse(sites.siteChosen());

        transport = new StubTransport().enqueue(200, ME);
        new AccountService(sites, tempDir.toString(), transport, null).connect(KEY);

        assertTrue(sites.siteChosen());
        assertEquals("cn", com.checkba.service.site.SiteStateFile.read(tempDir).site());
    }

    @Test
    @DisplayName("连上账户必须一并落解锁票据——不落的话「登录成功」但 launch 页会把人原地弹回解锁页")
    void connectAlsoMarksLicenseUnlocked() {
        java.util.concurrent.atomic.AtomicReference<String> marked = new java.util.concurrent.atomic.AtomicReference<>();
        com.checkba.service.LicenseService license =
                org.mockito.Mockito.mock(com.checkba.service.LicenseService.class);
        org.mockito.Mockito.doAnswer(inv -> { marked.set(inv.getArgument(0)); return null; })
                .when(license).markAccountUnlocked(org.mockito.ArgumentMatchers.anyString());

        transport = new StubTransport().enqueue(200, "{\"username\":\"u\"}");
        new AccountService(com.checkba.service.site.SiteProfileService.pinnedTo("https://www.aiworkdeck.com"),
                tempDir.toString(), transport, license).connect(KEY);

        assertEquals(KEY, marked.get(),
                "解锁状态的唯一数据源是 license 票据；只写账户状态等于登录了却仍是未解锁");
    }

    @Test
    @DisplayName("回环 http 放行：本地起官网联调用，流量不出本机网卡")
    void loopbackHttpAllowed() {
        assertDoesNotThrow(() -> new AccountService(com.checkba.service.site.SiteProfileService.pinnedTo("http://localhost:3000"), tempDir.toString(), new StubTransport(), null));
        assertDoesNotThrow(() -> new AccountService(com.checkba.service.site.SiteProfileService.pinnedTo("http://127.0.0.1:3000"), tempDir.toString(), new StubTransport(), null));
    }

    // ==================== 团队层级的出站形状（设计 §10.3） ====================

    @Test
    @DisplayName("层级动作的方法与路径逐条对齐官网契约；改律所名出站必须仍是 PATCH")
    void teamHierarchyOutboundShape() {
        AccountService service = connected();
        for (int i = 0; i < 7; i++) transport.enqueue(200, "{\"ok\":true}");

        service.joinTeam(" ABCD1234 ");
        service.regenerateTeamJoinCode();
        service.createFirm("某某律师事务所");
        service.joinFirm("FIRMCODE");
        service.updateFirm("改了名的所");
        service.regenerateFirmJoinCode();
        service.removeFirmTeam("t 7");

        String base = "https://www.aiworkdeck.com/api/account/team";
        assertEquals("POST " + base + "/join", transport.calls.get(1));
        assertTrue(transport.bodies.get(1).contains("ABCD1234"), transport.bodies.get(1));
        assertFalse(transport.bodies.get(1).contains(" ABCD1234"), "邀请码要去掉首尾空白，粘贴常带空格");
        assertEquals("POST " + base + "/join-code/regenerate", transport.calls.get(2));
        assertEquals("POST " + base + "/firm", transport.calls.get(3));
        assertEquals("POST " + base + "/firm/join", transport.calls.get(4));
        assertEquals("PATCH " + base + "/firm", transport.calls.get(5),
                "本机那一跳是 PUT（uni.request 没有 PATCH），出站到官网必须仍是 PATCH");
        assertEquals("POST " + base + "/firm/join-code/regenerate", transport.calls.get(6));
        assertEquals("DELETE " + base + "/firm/teams/t+7", transport.calls.get(7),
                "路径段必须编码：带 ../ 或 ? 的 teamId 会改写请求的目标端点");
    }

    @Test
    @DisplayName("summary 带上 scope；老签名默认 team，不静默变成全所")
    void teamSummaryCarriesScope() {
        AccountService service = connected();
        transport.enqueue(200, "{\"range\":7}").enqueue(200, "{\"range\":30}");

        service.fetchTeamSummary(7);
        service.fetchTeamSummary(30, "firm");

        assertEquals("GET https://www.aiworkdeck.com/api/account/team/summary?range=7&scope=team",
                transport.calls.get(1));
        assertEquals("GET https://www.aiworkdeck.com/api/account/team/summary?range=30&scope=firm",
                transport.calls.get(2));
    }

    /** 文案红线：不得含「登录」「未授权」「请先」——api.js 用这三个子串判掉线并清会话。 */
    private static void assertNotMistakenForLogout(String message) {
        assertNotNull(message);
        assertFalse(message.contains("登录"), "文案不得含「登录」: " + message);
        assertFalse(message.contains("未授权"), "文案不得含「未授权」: " + message);
        assertFalse(message.contains("请先"), "文案不得含「请先」: " + message);
    }

    // ==================== 个人档案与头像（spec 2026-09-10 §5） ====================

    private static final String PROFILE_ME =
            "{\"accountId\":\"acc_9f3a\",\"username\":\"upoxwcdtg\",\"displayName\":\"185****5325\","
                    + "\"avatarUpdatedAt\":\"2026-09-10T03:04:05.000Z\",\"displayNameIsDefault\":true}";

    @Test
    @DisplayName("身份视图：一次 GET /me 拉齐，avatarUrl 按 accountId + 版本拼，**不回 username**")
    void profileIdentityShape() {
        AccountService service = connected();
        transport.enqueue(200, PROFILE_ME);

        Map<String, Object> view = service.profileIdentity();

        assertEquals("GET https://www.aiworkdeck.com/api/account/me", transport.calls.get(1));
        assertEquals("acc_9f3a", view.get("accountId"));
        assertEquals("185****5325", view.get("displayName"));
        assertEquals("https://www.aiworkdeck.com/api/avatar/acc_9f3a?v=2026-09-10T03%3A04%3A05.000Z",
                view.get("avatarUrl"));
        assertEquals(Boolean.TRUE, view.get("displayNameIsDefault"));
        assertFalse(view.containsKey("username"),
                "用户名退成内部标识，身份视图里一个字都不回（spec 2026-09-10 §2 裁决 5）");
    }

    @Test
    @DisplayName("没传过头像：avatarUpdatedAt 为 null → avatarUrl 为 null，不拼一个必然 404 的地址")
    void profileIdentityWithoutAvatar() {
        AccountService service = connected();
        transport.enqueue(200, "{\"accountId\":\"acc_9f3a\",\"displayName\":\"陆知微\",\"avatarUpdatedAt\":null}");

        Map<String, Object> view = service.profileIdentity();

        assertNull(view.get("avatarUrl"));
        assertEquals(Boolean.FALSE, view.get("displayNameIsDefault"), "缺字段按 false，不当成默认名去骚扰用户");
    }

    @Test
    @DisplayName("改昵称：本机 PUT，出站到官网必须是 PATCH /api/account/profile（uni.request 没有 PATCH）")
    void updateDisplayNameOutboundShape() {
        AccountService service = connected();
        transport.enqueue(200, "{\"displayName\":\"陆知微\",\"bio\":null}");

        Map<String, Object> res = service.updateDisplayName("  陆知微  ");

        assertEquals("PATCH https://www.aiworkdeck.com/api/account/profile", transport.calls.get(1));
        assertTrue(transport.bodies.get(1).contains("陆知微"), transport.bodies.get(1));
        assertFalse(transport.bodies.get(1).contains("  陆知微"), "首尾空白要去掉");
        assertEquals("陆知微", res.get("displayName"));
        assertEquals("陆知微", service.status().get("displayName"), "account.json 里那份也要跟着刷新");
    }

    @Test
    @DisplayName("昵称不合规：官网 400 invalid_display_name 要说人话，别折叠成「Key 无效」")
    void invalidDisplayNameIsABusinessRejection() {
        AccountService service = connected();
        transport.enqueue(400, "{\"error\":\"invalid_display_name\"}");

        AccountException e = assertThrows(AccountException.class, () -> service.updateDisplayName("x".repeat(99)));

        assertEquals(AccountException.Kind.REJECTED, e.getKind());
        assertEquals("invalid_display_name", e.getReason());
        assertTrue(e.getMessage().contains("昵称"), e.getMessage());
        assertNotMistakenForLogout(e.getMessage());
    }

    @Test
    @DisplayName("传头像：multipart 字段名固定 file，出站带 Bearer，回包给出新的 avatarUrl")
    void uploadAvatarOutboundShape() {
        AccountService service = connected();
        transport.enqueue(200, "{\"avatarUpdatedAt\":\"2026-09-10T09:00:00.000Z\"}");

        Map<String, Object> res = service.uploadAvatar("PNGDATA".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                "me.png", "image/png");

        assertEquals("POST https://www.aiworkdeck.com/api/account/avatar", transport.calls.get(1));
        assertEquals(KEY, transport.lastBearer);
        assertEquals("file", transport.lastPart.fieldName(), "官网收的字段名就是 file");
        assertEquals("me.png", transport.lastPart.filename());
        assertEquals("image/png", transport.lastPart.contentType());
        assertEquals("2026-09-10T09:00:00.000Z", res.get("avatarUpdatedAt"));
        assertEquals("https://www.aiworkdeck.com/api/avatar/acc_9f3a?v=2026-09-10T09%3A00%3A00.000Z",
                res.get("avatarUrl"));
    }

    @Test
    @DisplayName("传头像之后：60 秒 profile 缓存里的 avatarUpdatedAt 要跟着新值走，否则下一次身份同步把刚写好的头像回滚")
    void uploadAvatarKeepsProfileCacheFresh() {
        AccountService service = connected();
        // ① 上传前打开一次设置页：把「这个账户还没传过头像」那一份烤进 60 秒缓存
        transport.enqueue(200, "{\"accountId\":\"acc_9f3a\",\"displayName\":\"陆知微\",\"avatarUpdatedAt\":null}");
        assertNull(service.profileIdentity().get("avatarUrl"));

        // ② 传头像成功，官网回了新的版本号
        transport.enqueue(200, "{\"avatarUpdatedAt\":\"2026-09-13T12:25:08.001Z\"}");
        Map<String, Object> uploaded = service.uploadAvatar(new byte[]{1}, "me.png", "image/png");

        // ③ 紧接着的一次身份视图（GET /api/account/status 与 /api/account/profile 都走这里）
        //    必须已经是新头像：AccountIdentitySync.refresh() 拿这份去回写本机 User 行，
        //    它要是还捧着上传前那个 null，刚写好的头像当场被清空。
        assertEquals(uploaded.get("avatarUrl"), service.profileIdentity().get("avatarUrl"),
                "缓存里那份 avatarUpdatedAt 还停在上传前，身份同步会把本机头像回滚成空");
    }

    @Test
    @DisplayName("删头像之后：缓存里那份 avatarUpdatedAt 也要跟着清，否则删掉的头像过一会儿自己回来")
    void deleteAvatarKeepsProfileCacheFresh() {
        AccountService service = connected();
        transport.enqueue(200, PROFILE_ME);
        assertNotNull(service.profileIdentity().get("avatarUrl"));

        transport.enqueue(200, "{\"avatarUpdatedAt\":null}");
        service.deleteAvatar();

        assertNull(service.profileIdentity().get("avatarUrl"),
                "缓存里还留着删之前的版本号，身份同步会把本机头像又写回去");
    }

    @Test
    @DisplayName("官网回包缺 avatarUpdatedAt：算失败，不能回一个「成功但没有头像」让本机行被清空")
    void uploadAvatarWithoutVersionIsNotASuccess() {
        AccountService service = connected();
        transport.enqueue(200, "{\"ok\":true}");

        AccountException e = assertThrows(AccountException.class,
                () -> service.uploadAvatar(new byte[]{1}, "me.png", "image/png"));

        assertEquals(AccountException.Kind.MALFORMED, e.getKind());
        assertNotMistakenForLogout(e.getMessage());
    }

    @Test
    @DisplayName("老 account.json 里没有 accountId：补拉一次 /me，不把头像地址拼成半截")
    void uploadAvatarBackfillsAccountIdForLegacyState() {
        // 本次改造之前落的盘只有 key/username/displayName
        transport = new StubTransport().enqueue(200, "{\"username\":\"luzhiwei\",\"displayName\":\"陆知微\"}");
        AccountService service = service();
        service.connect(KEY);
        transport.enqueue(200, "{\"avatarUpdatedAt\":\"2026-09-10T09:00:00.000Z\"}")
                .enqueue(200, PROFILE_ME);

        Map<String, Object> res = service.uploadAvatar(new byte[]{1}, "me.png", "image/png");

        assertEquals("GET https://www.aiworkdeck.com/api/account/me", transport.calls.get(2));
        assertEquals("https://www.aiworkdeck.com/api/avatar/acc_9f3a?v=2026-09-10T09%3A00%3A00.000Z",
                res.get("avatarUrl"));
        assertEquals("acc_9f3a", service.status().get("accountId"), "补拉到的 accountId 要落盘，下次不用再问");
    }

    @Test
    @DisplayName("图片太大：官网 413 too_large 也要说人话")
    void oversizedAvatarIsABusinessRejection() {
        AccountService service = connected();
        transport.enqueue(413, "{\"error\":\"too_large\"}");

        AccountException e = assertThrows(AccountException.class,
                () -> service.uploadAvatar(new byte[]{1}, "big.png", "image/png"));

        assertEquals(AccountException.Kind.REJECTED, e.getKind());
        assertEquals("too_large", e.getReason());
        assertNotMistakenForLogout(e.getMessage());
    }

    @Test
    @DisplayName("删头像：DELETE 到官网，回 avatarUpdatedAt=null / avatarUrl=null")
    void deleteAvatarOutboundShape() {
        AccountService service = connected();
        transport.enqueue(200, "{\"avatarUpdatedAt\":null}");

        Map<String, Object> res = service.deleteAvatar();

        assertEquals("DELETE https://www.aiworkdeck.com/api/account/avatar", transport.calls.get(1));
        assertTrue(res.containsKey("avatarUpdatedAt"));
        assertNull(res.get("avatarUpdatedAt"));
        assertTrue(res.containsKey("avatarUrl"));
        assertNull(res.get("avatarUrl"));
    }

    @Test
    @DisplayName("未连接账户：四个动作一律 NOT_CONNECTED，一次出站都不发")
    void profileActionsRequireAConnectedAccount() {
        transport = new StubTransport();
        AccountService service = service();

        assertEquals(AccountException.Kind.NOT_CONNECTED,
                assertThrows(AccountException.class, service::profileIdentity).getKind());
        assertEquals(AccountException.Kind.NOT_CONNECTED,
                assertThrows(AccountException.class, () -> service.updateDisplayName("张三")).getKind());
        assertEquals(AccountException.Kind.NOT_CONNECTED,
                assertThrows(AccountException.class,
                        () -> service.uploadAvatar(new byte[]{1}, "a.png", "image/png")).getKind());
        assertEquals(AccountException.Kind.NOT_CONNECTED,
                assertThrows(AccountException.class, service::deleteAvatar).getKind());
        assertTrue(transport.calls.isEmpty(), "未连接时不该有任何出站: " + transport.calls);
    }

    @Test
    @DisplayName("尾部斜杠归一化：不能拼出 //api/account/me")
    void trailingSlashStripped() {
        transport = new StubTransport().enqueue(200, "{\"username\":\"u\"}");
        new AccountService(com.checkba.service.site.SiteProfileService.pinnedTo("https://www.aiworkdeck.com/"), tempDir.toString(), transport, null).connect(KEY);
        assertEquals("GET https://www.aiworkdeck.com/api/account/me", transport.calls.get(0));
    }

    @Test
    @DisplayName("Circle 联盟所邀请码登录与账户页绑定：透传 inviteCode 并同步带律所后缀的 displayName")
    void circleFirmInviteCodeLoginAndRedeem() {
        transport = new StubTransport()
                .enqueue(200, "{\"key\":\"" + KEY + "\",\"isNewUser\":true}")
                .enqueue(200, "{\"accountId\":\"acc_partner\",\"username\":\"alice\",\"displayName\":\"Alice (Example)\",\"balanceCents\":2000,\"plan\":\"free\"}");
        AccountService service = service();
        Map<String, Object> loggedIn = service.loginWithEmailCode("alice@example.test", "123456", "KW-TEST-2026");
        assertTrue(transport.bodies.get(0).contains("\"inviteCode\":\"KW-TEST-2026\""));
        assertEquals("Alice (Example)", loggedIn.get("displayName"));

        transport.enqueue(200, "{\"ok\":true,\"kind\":\"circle_firm\",\"code\":\"KW-TESTB-2026\",\"firmName\":\"Example Firm\",\"suffix\":\"Example Firm\",\"amountCents\":2000,\"balanceCents\":4000,\"displayName\":\"Alice (Example Firm)\"}");
        Map<String, Object> redeemed = service.redeemCode("KW-TESTB-2026");
        assertEquals("POST https://www.aiworkdeck.com/api/account/redeem", transport.calls.get(2));
        assertEquals("Alice (Example Firm)", redeemed.get("displayName"));
        assertEquals("Alice (Example Firm)", service.currentDisplayNameOrNull());
    }

    @Test
    @DisplayName("包晴天律师扫码：创建会话并轮询确认后自动连接落盘")
    void bqtLawyerScanCreateAndPollConnects() {
        transport = new StubTransport()
                .enqueue(200, "{\"qrid\":\"qr_123\",\"qrDataUrl\":\"data:image/png;base64,xxx\",\"expiresAt\":999999}")
                .enqueue(200, "{\"status\":\"pending\"}")
                .enqueue(200, "{\"status\":\"confirmed\",\"key\":\"" + KEY + "\",\"isNewUser\":true,\"qingtian\":{\"monthlyCoins\":1000,\"remainingCoins\":1000,\"centsPerCoin\":10}}")
                .enqueue(200, "{\"accountId\":\"acc_bqt\",\"username\":\"bqt_lawyer\",\"displayName\":\"张律师\",\"balanceCents\":10000,\"plan\":\"free\"}");
        AccountService service = service();
        Map<String, Object> created = service.createBqtScanSession();
        assertEquals("qr_123", created.get("qrid"));
        assertEquals("POST https://www.aiworkdeck.com/api/auth/bqt-scan/create", transport.calls.get(0));

        Map<String, Object> pending = service.pollBqtScanStatus("qr_123", "private-poll-token");
        assertEquals("pending", pending.get("status"));
        assertEquals("private-poll-token", transport.lastBearer);
        assertThrows(IllegalArgumentException.class, () -> service.pollBqtScanStatus("qr_123", ""));
        assertFalse(service.isConnected());

        Map<String, Object> confirmed = service.pollBqtScanStatus("qr_123", "private-poll-token");
        assertEquals("confirmed", confirmed.get("status"));
        assertTrue(service.isConnected());
        assertEquals("张律师", confirmed.get("displayName"));
        assertNotNull(confirmed.get("qingtian"));
    }

    private static String profileWithOffer(String sku, long cents) {
        return "{\"accountId\":\"a1\",\"subscription\":{\"introOffer\":{\"recommendedSkuId\":\"" + sku
                + "\",\"recommendedAmountCents\":" + cents + "}}}";
    }

    @Test
    @DisplayName("个人 Pro 建单用官网此刻给的 sku 与价格；403 pro_purchase_disabled 不掉线")
    void subscriptionOrderUsesThePriceTheWebsiteGives() {
        transport = new StubTransport()
                .enqueue(200, "{\"username\":\"u\"}")
                .enqueue(200, profileWithOffer("pro_monthly_intro", 199))
                .enqueue(200, "{\"success\":true,\"present\":\"redirect\",\"outTradeNo\":\"PRO-1\",\"redirectUrl\":\"https://pay.example/1\"}");
        AccountService service = service();
        service.connect(KEY);

        Map<String, Object> created = service.createSubscriptionOrder("idem-1");
        assertEquals("pro_monthly_intro", created.get("skuId"));
        assertEquals(199L, ((Number) created.get("amount")).longValue());
        String order = transport.bodies.get(transport.bodies.size() - 1);
        assertTrue(order.contains("\"skuId\":\"pro_monthly_intro\""), order);
        assertTrue(order.contains("\"amount\":199"), order);

        transport.enqueue(200, profileWithOffer("pro_monthly_intro", 199));
        transport.enqueue(403, "{\"code\":\"pro_purchase_disabled\",\"error\":\"Pro 购买暂未开放\"}");
        AccountException ex = assertThrows(AccountException.class, () -> service.createSubscriptionOrder("idem-2"));
        assertEquals(AccountException.Kind.REJECTED, ex.getKind());
        assertEquals("pro_purchase_disabled", ex.getReason());
        assertTrue(service.isConnected(), "pro_purchase_disabled 属于业务开关，绝不能清掉本地连接");
    }

    @Test
    @DisplayName("首次价刚好用完（409）：重新问一次官网，按它新给的价格下单，不用代码里的数")
    void subscriptionOrderAsksAgainWhenTheIntroPriceRanOut() {
        transport = new StubTransport()
                .enqueue(200, "{\"username\":\"u\"}")
                .enqueue(200, profileWithOffer("pro_monthly_intro", 880))
                .enqueue(409, "{\"code\":\"intro_quota_exhausted\",\"error\":\"体验价已用完\"}")
                .enqueue(200, profileWithOffer("pro_monthly", 13900))
                .enqueue(200, "{\"success\":true,\"present\":\"qrcode\",\"outTradeNo\":\"PRO-STD-1\",\"qrCode\":\"weixin://wxpay/std\"}");
        AccountService service = service();
        service.connect(KEY);

        Map<String, Object> created = service.createSubscriptionOrder("idem-1");
        assertEquals("pro_monthly", created.get("skuId"));
        assertEquals(13900L, ((Number) created.get("amount")).longValue());
        assertEquals("pro_monthly", ((Map<?, ?>) created.get("introOffer")).get("recommendedSkuId"),
                "窗口按这份说明价格，必须是重新问到的那份");
        assertEquals("PRO-STD-1", created.get("outTradeNo"));
        String order = transport.bodies.get(transport.bodies.size() - 1);
        assertTrue(order.contains("\"amount\":13900"), order);
        assertTrue(order.contains("idem-1:std"), order);
    }

    @Test
    @DisplayName("官网没给 Pro 价格：不下单，不拿旧价格顶上")
    void subscriptionOrderWithoutAPriceIsNotSent() {
        transport = new StubTransport()
                .enqueue(200, "{\"username\":\"u\"}")
                .enqueue(200, "{\"accountId\":\"a1\",\"subscription\":{\"active\":false}}");
        AccountService service = service();
        service.connect(KEY);

        assertThrows(AccountException.class, () -> service.createSubscriptionOrder("idem-1"));
        assertTrue(transport.calls.stream().noneMatch(c -> String.valueOf(c).contains("/api/payment/create")),
                String.valueOf(transport.calls));
        assertTrue(service.isConnected());
    }

    @Test
    @DisplayName("dev-board#3062：可见标识的记录带账户 Key 发出，正文只有四项；查条款版本不带 Key")
    void theVisibleLabelRecordCarriesFourFieldsAndTheTermsAreAskedWithoutTheKey() throws Exception {
        AccountService service = connected();
        var connection = new AccountService.ConnectionSnapshot("https://www.aiworkdeck.com", KEY, "fp", 1);
        transport.calls.clear();
        transport.bodies.clear();
        transport.enqueue(200, "{}");
        Map<String, Object> fields = Map.of("id", "r1", "answer", "off", "answeredAt", 5L, "termsVersion", "v1");
        assertEquals(200, service.sendVisibleLabelRecord(connection, fields));
        assertEquals(List.of("POST https://www.aiworkdeck.com/api/account/ai-label"), transport.calls);
        assertEquals(KEY, transport.lastBearer);
        assertEquals(java.util.Set.of("id", "answer", "answeredAt", "termsVersion"),
                new com.fasterxml.jackson.databind.ObjectMapper().readValue(transport.bodies.get(0), Map.class).keySet());

        transport.enqueue(200, "{\"termsVersion\":\"2027-01-15\"}");
        assertEquals("2027-01-15", service.visibleLabelTerms(connection));
        assertEquals("GET https://www.aiworkdeck.com/api/account/ai-label", transport.calls.get(1));
        assertNull(transport.lastBearer);
        transport.enqueue(404, "");
        assertEquals("", service.visibleLabelTerms(connection), "官网还没有这个接口：当作没有条款");
        transport.enqueue(200, "{\"termsVersion\":null}");
        assertEquals("", service.visibleLabelTerms(connection));
        transport.enqueue(500, "");
        assertNull(service.visibleLabelTerms(connection), "没问到，不等于没有条款");
        transport.enqueue(200, "{\"termsVersion\":\"<b>\"}");
        assertNull(service.visibleLabelTerms(connection));
    }
}
