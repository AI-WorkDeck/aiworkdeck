// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.sms;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class SmsServiceTest {

    private static SmsService service(SmsTransport transport) {
        return new SmsService(transport, true, "testAk", "testSecret", "京微资易", "SMS_483655011");
    }

    @Test
    @DisplayName("签名对拍：与线上实弹验证过的参考实现逐字节一致")
    void signatureMatchesReferenceVector() {
        Map<String, String> params = new TreeMap<>();
        params.put("AccessKeyId", "testAk");
        params.put("Action", "SendSms");
        params.put("Format", "JSON");
        params.put("PhoneNumbers", "13800000000");
        params.put("RegionId", "cn-hangzhou");
        params.put("SignName", "京微资易");
        params.put("SignatureMethod", "HMAC-SHA1");
        params.put("SignatureNonce", "fixed-nonce");
        params.put("SignatureVersion", "1.0");
        params.put("TemplateCode", "SMS_483655011");
        params.put("TemplateParam", "{\"code\":\"123456\"}");
        params.put("Timestamp", "2026-08-06T08:00:00Z");
        params.put("Version", "2017-05-25");

        String form = SmsService.signedForm(params, "testSecret");
        // 参考签名由已在阿里云真机发送成功的探测脚本对同一输入计算得出
        assertTrue(form.startsWith("Signature=" + SmsService.pctEncode("W4Fg6bZtlyxPvAMi3Leco/yBEBQ=") + "&"),
                "签名不匹配: " + form.substring(0, Math.min(80, form.length())));
        assertTrue(form.contains("PhoneNumbers=13800000000"));
        assertTrue(form.contains("SignName=%E4%BA%AC%E5%BE%AE%E8%B5%84%E6%98%93"));
    }

    @Test
    @DisplayName("百分号编码：修正 URLEncoder 的表单编码三处差异")
    void pctEncodeIsRfc3986() {
        assertEquals("a%20b", SmsService.pctEncode("a b"));
        assertEquals("%2A", SmsService.pctEncode("*"));
        assertEquals("~", SmsService.pctEncode("~"));
        assertEquals("%3D%26", SmsService.pctEncode("=&"));
    }

    @Test
    @DisplayName("网关 OK 正常返回；请求体带齐手机号与模板参数")
    void sendsThroughTransport() {
        AtomicReference<String> captured = new AtomicReference<>();
        SmsService svc = service((url, body, auth) -> {
            captured.set(body);
            assertEquals(SmsService.ENDPOINT, url);
            return new SmsTransport.Reply(200, "{\"Code\":\"OK\",\"BizId\":\"1\"}");
        });
        assertDoesNotThrow(() -> svc.sendVerificationCode("13800000000", "654321"));
        assertTrue(captured.get().contains("PhoneNumbers=13800000000"));
        assertTrue(captured.get().contains("Signature="));
        assertTrue(captured.get().contains(SmsService.pctEncode("{\"code\":\"654321\"}")));
    }

    @Test
    @DisplayName("运营商拒绝：文案通用且不外露阿里云原始 Message，也不含掉线三子串")
    void carrierRejectionUsesSafeMessage() {
        SmsService svc = service((url, body, auth) ->
                new SmsTransport.Reply(200, "{\"Code\":\"isv.MOBILE_NUMBER_ILLEGAL\",\"Message\":\"raw aliyun text\"}"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> svc.sendVerificationCode("13800000000", "111111"));
        assertFalse(e.getMessage().contains("raw aliyun"));
        assertNoLogoutSubstring(e.getMessage());
    }

    @Test
    @DisplayName("限流码给出可行动文案")
    void throttleCodeGetsActionableMessage() {
        SmsService svc = service((url, body, auth) ->
                new SmsTransport.Reply(200, "{\"Code\":\"isv.BUSINESS_LIMIT_CONTROL\"}"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> svc.sendVerificationCode("13800000000", "111111"));
        assertTrue(e.getMessage().contains("频繁"));
        assertNoLogoutSubstring(e.getMessage());
    }

    @Test
    @DisplayName("传输层失败（超时/断网）不炸栈，抛业务错误")
    void transportFailureBecomesBusinessError() {
        SmsService svc = service((url, body, auth) -> new SmsTransport.Reply(-1, "timed out"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> svc.sendVerificationCode("13800000000", "111111"));
        assertNoLogoutSubstring(e.getMessage());
    }

    @Test
    @DisplayName("配置不齐即未启用（缺 AK/SK/签名/模板任一）")
    void incompleteConfigMeansDisabled() {
        assertFalse(new SmsService((u, b, a) -> null, true, "", "s", "sign", "tpl").enabled());
        assertFalse(new SmsService((u, b, a) -> null, true, "ak", "", "sign", "tpl").enabled());
        assertFalse(new SmsService((u, b, a) -> null, true, "ak", "s", "", "tpl").enabled());
        assertFalse(new SmsService((u, b, a) -> null, true, "ak", "s", "sign", "").enabled());
        assertFalse(new SmsService((u, b, a) -> null, false, "ak", "s", "sign", "tpl").enabled());
        assertTrue(new SmsService((u, b, a) -> null, true, "ak", "s", "sign", "tpl").enabled());
    }

    /** licensing 领域地雷 1：这些子串会被前端当成掉线清会话。 */
    private static void assertNoLogoutSubstring(String message) {
        assertFalse(message.contains("登录"), message);
        assertFalse(message.contains("未授权"), message);
        assertFalse(message.contains("请先"), message);
    }

    @Test
    @DisplayName("服务商回包里的号码与原话不进日志，错误码照记")
    void repliesAreLoggedByCodeOnly() {
        for (String[] c : new String[][]{{"200", "{\"Code\":\"isv.MOBILE_NUMBER_ILLEGAL\",\"Message\":\"13800138000 " + com.checkba.util.CapturedLogs.MARK + "\"}", "code=isv.MOBILE_NUMBER_ILLEGAL"},
                {"400", "{\"Code\":\"SignatureDoesNotMatch\",\"Message\":\"" + com.checkba.util.CapturedLogs.MARK + "\"}", "HTTP 400 code=SignatureDoesNotMatch"},
                {"200", com.checkba.util.CapturedLogs.MARK, "短信响应解析失败: ["}}) {
            SmsService svc = service((url, body, auth) -> new SmsTransport.Reply(Integer.parseInt(c[0]), c[1]));
            try (var logs = new com.checkba.util.CapturedLogs("com.checkba")) {
                assertThrows(IllegalArgumentException.class, () -> svc.sendVerificationCode("13800138000", "654321"));
                assertFalse(logs.assertClean(c[2]).contains("13800138000"));
            }
        }
    }

    // ---- 备用账号 ----

    private static final String PHONE = "13800138000";
    private static final String CODE = "654321";
    private static final String ACCEPTED = "{\"Code\":\"OK\",\"BizId\":\"biz-1\"}";
    private static final String REJECTED = "{\"Code\":\"isv.AMOUNT_NOT_ENOUGH\",\"Message\":\"" + PHONE + "\"}";

    private static final SmsService.Account A = new SmsService.Account("ak1", "s1", "SignA", "TPL_A");
    private static final SmsService.Account B = new SmsService.Account("ak2", "s2", "SignB", "TPL_B");
    private static final String QUERY_ALARM = "短信回执查不到，没有补发";
    private static final String FULL_ALARM = "短信回执排队已满，没有查也没有补发";
    private static final String RESEND_ALARM = "短信补发失败，用户可能收不到验证码";

    /** 假阿里云：按账号给发送结果，按序给回执（最后一条一直重复）；记下每次请求的内容、线程和限时。 */
    private static class FakeAliyun implements SmsTransport {
        final List<String> sends = new CopyOnWriteArrayList<>();
        final List<Duration> sendLimits = new CopyOnWriteArrayList<>();
        final List<String> queries = new CopyOnWriteArrayList<>();
        final Set<Thread> queryThreads = ConcurrentHashMap.newKeySet();
        final Map<String, String> sendReply = new ConcurrentHashMap<>(Map.of("ak1", ACCEPTED, "ak2", ACCEPTED));
        final List<String> receipts;
        volatile int queryStatus = 200;

        FakeAliyun(String... receipts) {
            this.receipts = List.of(receipts);
        }

        @Override
        public Reply postForm(String url, String body, String authorization) {
            throw new AssertionError("发送和查询都要限时");
        }

        @Override
        public Reply postForm(String url, String body, String authorization, Duration timeout) {
            if (body.contains("Action=QuerySendDetails")) {
                queryThreads.add(Thread.currentThread());
                queries.add(body);
                return query(receipts.get(Math.min(queries.size(), receipts.size()) - 1));
            }
            sendLimits.add(timeout);
            sends.add(body);
            return send(sendReply.get(body.contains("AccessKeyId=ak1") ? "ak1" : "ak2"), timeout);
        }

        Reply query(String body) {
            return new Reply(queryStatus, body);
        }

        Reply send(String body, Duration timeout) {
            return new Reply(200, body);
        }

        SmsService service() {
            return service(Duration.ofMillis(100));
        }

        SmsService service(Duration receiptTimeout) {
            return new SmsService(this, true, A, B, receiptTimeout, SmsService.SEND_LIMIT);
        }
    }

    private static String receipt(int status, String errCode) {
        return "{\"Code\":\"OK\",\"SmsSendDetailDTOs\":{\"SmsSendDetailDTO\":[{\"SendStatus\":" + status
                + ",\"ErrCode\":\"" + errCode + "\",\"PhoneNum\":\"" + PHONE + "\",\"Content\":\"" + CODE + "\"}]}}";
    }

    private static void waitUntil(BooleanSupplier done) throws InterruptedException {
        for (int i = 0; i < 500 && !done.getAsBoolean(); i++) Thread.sleep(10);
        assertTrue(done.getAsBoolean(), "5 秒内没等到");
    }

    private static void assertBackupSentSameCode(String body) {
        assertTrue(body.contains("AccessKeyId=ak2") && body.contains("SignName=SignB") && body.contains("TemplateCode=TPL_B"), body);
        assertTrue(body.contains("PhoneNumbers=" + PHONE) && body.contains(SmsService.pctEncode("{\"code\":\"" + CODE + "\"}")), body);
    }

    @Test
    @DisplayName("备用账号四项缺一即不启用：只发一次、不查回执")
    void incompleteBackupChangesNothing() throws Exception {
        for (int missing = 0; missing < 4; missing++) {
            String[] b = {"ak2", "s2", "SignB", "TPL_B"};
            b[missing] = "";
            FakeAliyun aliyun = new FakeAliyun(receipt(2, "MK:0009"));
            new SmsService(aliyun, true, A, new SmsService.Account(b[0], b[1], b[2], b[3]),
                    Duration.ofMillis(20), SmsService.SEND_LIMIT).sendVerificationCode(PHONE, CODE);
            Thread.sleep(60);
            assertEquals(1, aliyun.sends.size());
            assertEquals(0, aliyun.queries.size());
        }
    }

    @Test
    @DisplayName("首选账号没受理：当场用备用账号发同一个码，用户无感")
    void rejectedPrimaryFallsBackImmediately() {
        FakeAliyun aliyun = new FakeAliyun(receipt(3, "DELIVERED"));
        aliyun.sendReply.put("ak1", REJECTED);
        assertDoesNotThrow(() -> aliyun.service().sendVerificationCode(PHONE, CODE));
        assertEquals(2, aliyun.sends.size());
        assertBackupSentSameCode(aliyun.sends.get(1));
        assertEquals(0, aliyun.queries.size());
    }

    @Test
    @DisplayName("两个账号都没受理：抛业务错误，日志有固定字样")
    void bothRejected() {
        FakeAliyun aliyun = new FakeAliyun(receipt(1, ""));
        aliyun.sendReply.putAll(Map.of("ak1", REJECTED, "ak2", REJECTED));
        try (var logs = new com.checkba.util.CapturedLogs("com.checkba")) {
            var e = assertThrows(IllegalArgumentException.class, () -> aliyun.service().sendVerificationCode(PHONE, CODE));
            assertNoLogoutSubstring(e.getMessage());
            assertFalse(logs.assertClean("短信两个账号都没有受理").contains(PHONE));
        }
    }

    @Test
    @DisplayName("回执失败：备用账号用同一个码补发一次；日志只有错误码，没有号码和验证码")
    void failedReceiptResendsOnce() throws Exception {
        FakeAliyun aliyun = new FakeAliyun(receipt(1, ""), receipt(2, "MK:0009"));
        try (var logs = new com.checkba.util.CapturedLogs("com.checkba")) {
            aliyun.service().sendVerificationCode(PHONE, CODE);
            waitUntil(() -> logs.text().contains("备用账号已补发"));
            Thread.sleep(150);
            String out = logs.assertClean("短信回执失败: code=MK:0009");
            assertFalse(out.contains(PHONE) || out.contains(CODE), out);
        }
        assertEquals(2, aliyun.sends.size());
        assertBackupSentSameCode(aliyun.sends.get(1));
        String query = aliyun.queries.get(0);
        assertTrue(query.contains("AccessKeyId=ak1") && query.contains("BizId=biz-1") && query.contains("PhoneNumber=" + PHONE), query);
        assertTrue(query.matches(".*SendDate=\\d{8}(&.*)?"), query);
    }

    @Test
    @DisplayName("查得到、但到点仍没送达：补发一次")
    void undeliveredByDeadlineResends() throws Exception {
        FakeAliyun aliyun = new FakeAliyun(receipt(1, ""));
        aliyun.service().sendVerificationCode(PHONE, CODE);
        waitUntil(() -> aliyun.sends.size() == 2);
        assertBackupSentSameCode(aliyun.sends.get(1));
        Thread.sleep(150);
        assertEquals(2, aliyun.sends.size());
    }

    @Test
    @DisplayName("回执查询出错（没权限、接口报错、超时、不是 JSON、没有这一条、抛异常）：不补发，打告警字样")
    void brokenQueryNeverResends() throws Exception {
        String empty = "{\"Code\":\"OK\",\"SmsSendDetailDTOs\":{\"SmsSendDetailDTO\":[]}}";
        String[][] cases = {{"200", "{\"Code\":\"isv.DENIED\"}"}, {"403", "{\"Code\":\"Forbidden.RAM\"}"},
                {"500", receipt(2, "MK:0009")}, {"-1", "timed out"}, {"200", "not json"}, {"200", empty}, {"200", null}, {"0", "throw"}};
        for (String[] c : cases) {
            FakeAliyun aliyun = new FakeAliyun("") {
                @Override
                Reply query(String ignored) {
                    if ("throw".equals(c[1])) throw new IllegalStateException(PHONE);
                    return new Reply(Integer.parseInt(c[0]), c[1]);
                }
            };
            try (var logs = new com.checkba.util.CapturedLogs("com.checkba")) {
                aliyun.service().sendVerificationCode(PHONE, CODE);
                waitUntil(() -> logs.text().contains("ERROR com.checkba.service.sms.SmsService " + QUERY_ALARM));
                Thread.sleep(50);
                assertFalse(logs.text().contains(PHONE), logs.text());
            }
            assertEquals(1, aliyun.sends.size(), c[0] + " " + c[1]);
        }
    }

    @Test
    @DisplayName("查询偶尔出错一次不算：以最后一次为准")
    void oneBrokenQueryIsRetried() throws Exception {
        FakeAliyun aliyun = new FakeAliyun("not json", receipt(2, "MK:0009"));
        aliyun.service().sendVerificationCode(PHONE, CODE);
        waitUntil(() -> aliyun.sends.size() == 2);
    }

    @Test
    @DisplayName("受理了但没给流水号：不查、不补发，打告警字样")
    void missingBizIdNeverResends() throws Exception {
        FakeAliyun aliyun = new FakeAliyun(receipt(2, "MK:0009"));
        aliyun.sendReply.put("ak1", "{\"Code\":\"OK\"}");
        try (var logs = new com.checkba.util.CapturedLogs("com.checkba")) {
            aliyun.service().sendVerificationCode(PHONE, CODE);
            logs.assertClean(QUERY_ALARM);
        }
        Thread.sleep(150);
        assertEquals(0, aliyun.queries.size());
        assertEquals(1, aliyun.sends.size());
    }

    @Test
    @DisplayName("发送太频繁、号码不合法：不换备用账号，照原来的提示返回")
    void numberProblemsDoNotSwitchAccounts() {
        for (String[] c : new String[][]{{"isv.BUSINESS_LIMIT_CONTROL", "短信发送过于频繁，请稍后再试"},
                {"isv.MOBILE_NUMBER_ILLEGAL", "短信发送失败，请稍后重试"}}) {
            FakeAliyun aliyun = new FakeAliyun(receipt(3, "DELIVERED"));
            aliyun.sendReply.put("ak1", "{\"Code\":\"" + c[0] + "\"}");
            var e = assertThrows(IllegalArgumentException.class, () -> aliyun.service().sendVerificationCode(PHONE, CODE));
            assertTrue(e.getMessage().contains(c[1]), e.getMessage());
            assertEquals(1, aliyun.sends.size());
        }
    }

    @Test
    @DisplayName("当日名额已满：首选没受理也不改走备用账号")
    void noSwitchWithoutQuota() {
        FakeAliyun aliyun = new FakeAliyun(receipt(3, "DELIVERED"));
        aliyun.sendReply.put("ak1", REJECTED);
        assertThrows(IllegalArgumentException.class, () -> aliyun.service().sendVerificationCode(PHONE, CODE, () -> false));
        assertEquals(1, aliyun.sends.size());
    }

    @Test
    @DisplayName("首选、备用都卡到超时：用户最多等一份发送时限，不是两份")
    void bothAccountsShareOneTimeLimit() {
        assertTrue(SmsService.SEND_LIMIT.compareTo(Duration.ofSeconds(10)) <= 0);
        Duration limit = Duration.ofMillis(600);
        FakeAliyun stuck = new FakeAliyun(receipt(1, "")) {
            @Override
            Reply send(String body, Duration timeout) {
                sleep(timeout.toMillis());
                return new Reply(-1, "timed out");
            }
        };
        long start = System.nanoTime();
        assertThrows(IllegalArgumentException.class, () ->
                new SmsService(stuck, true, A, B, Duration.ofMillis(100), limit).sendVerificationCode(PHONE, CODE));
        long tookMs = (System.nanoTime() - start) / 1_000_000;
        assertEquals(2, stuck.sends.size());
        assertTrue(stuck.sendLimits.get(0).multipliedBy(2).compareTo(limit) <= 0, "首选用掉太多，备用来不及发: " + stuck.sendLimits);
        assertTrue(stuck.sendLimits.get(0).plus(stuck.sendLimits.get(1)).compareTo(limit) <= 0, stuck.sendLimits.toString());
        assertTrue(tookMs < 1100, tookMs + " ms");
    }

    @Test
    @DisplayName("发码请求不等回执：查询卡住时照样马上返回，查询不在请求线程里跑")
    void requestDoesNotWaitForReceipts() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        FakeAliyun aliyun = blockedQueries(release);
        SmsService svc = aliyun.service();
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(3), () -> svc.sendVerificationCode(PHONE, CODE));
            waitUntil(() -> aliyun.queries.size() == 1);
            assertTrue(aliyun.queryThreads.iterator().next().getName().startsWith("sms-receipt"));
            assertEquals(1, aliyun.sends.size());
        } finally {
            release.countDown();
            svc.stop();
        }
    }

    @Test
    @DisplayName("回执检查有上限：最多 4 个线程、100 条；满了照常发码，只打告警字样；停机时收掉")
    void receiptChecksAreBounded() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        FakeAliyun aliyun = blockedQueries(release);
        SmsService svc = aliyun.service();
        try (var logs = new com.checkba.util.CapturedLogs("com.checkba")) {
            // 限时：查询要是跑到请求线程里会一直卡住，得报错，不能把整套测试挂死
            assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
                for (int i = 0; i < SmsService.MAX_WATCHED; i++) svc.sendVerificationCode(PHONE, CODE);
            });
            assertFalse(logs.text().contains(FULL_ALARM));
            assertDoesNotThrow(() -> svc.sendVerificationCode(PHONE, CODE));
            logs.assertClean(FULL_ALARM);
            assertEquals(SmsService.MAX_WATCHED + 1, aliyun.sends.size());
            waitUntil(() -> aliyun.queries.size() == SmsService.RECEIPT_THREADS);
            Thread.sleep(200);
            assertEquals(SmsService.RECEIPT_THREADS, aliyun.queryThreads.size());
            assertEquals(SmsService.RECEIPT_THREADS, aliyun.queries.size());
            svc.stop();
            waitUntil(() -> aliyun.queryThreads.stream().noneMatch(Thread::isAlive));
            assertEquals(SmsService.MAX_WATCHED + 1, aliyun.sends.size(), "停机不触发补发");
            assertFalse(logs.text().contains(QUERY_ALARM) || logs.text().contains(RESEND_ALARM), "停机不误报");
            assertDoesNotThrow(() -> svc.sendVerificationCode(PHONE, CODE));
        } finally {
            release.countDown();
            svc.stop();
        }
    }

    @Test
    @DisplayName("查完就让出名额：送达、补发、查询出错、抛异常之后都能再排满")
    void slotsAreReleased() throws Exception {
        for (String reply : new String[]{receipt(3, ""), receipt(2, ""), "not json", "throw"}) {
            FakeAliyun aliyun = new FakeAliyun("throw".equals(reply) ? receipt(2, "") : reply);
            BooleanSupplier claim = () -> {
                if ("throw".equals(reply)) throw new IllegalStateException();
                return true;
            };
            SmsService svc = aliyun.service(Duration.ofMillis(5));
            try (var logs = new com.checkba.util.CapturedLogs("com.checkba")) {
                for (int i = 0; i < 3 * SmsService.MAX_WATCHED; i++) {
                    svc.sendVerificationCode(PHONE, CODE, claim);
                    if (i % 50 == 49) waitUntil(() -> svc.watchedForTest() == 0);
                }
                assertFalse(logs.text().contains(FULL_ALARM), reply);
            } finally {
                svc.stop();
            }
        }
    }

    @Test
    @DisplayName("后台检查里抛任何异常或错误都接住，打告警字样，不带原文")
    void unexpectedFailureIsLogged() throws Exception {
        for (Throwable t : new Throwable[]{new IllegalStateException(PHONE), new StackOverflowError(PHONE)}) {
            FakeAliyun aliyun = new FakeAliyun(receipt(2, "MK:0009"));
            try (var logs = new com.checkba.util.CapturedLogs("com.checkba")) {
                aliyun.service().sendVerificationCode(PHONE, CODE, () -> {
                    if (t instanceof Error e) throw e;
                    throw (RuntimeException) t;
                });
                waitUntil(() -> logs.text().contains(RESEND_ALARM));
                assertFalse(logs.text().contains(PHONE), logs.text());
            }
        }
    }

    @Test
    @DisplayName("发送时网关抛异常：按没受理处理，照样走备用账号；都抛就打告警字样")
    void transportExceptionCountsAsRejection() {
        for (boolean backupWorks : new boolean[]{true, false}) {
            FakeAliyun aliyun = new FakeAliyun(receipt(3, "")) {
                @Override
                Reply send(String body, Duration timeout) {
                    if (backupWorks && sends.size() == 2) return new Reply(200, body);
                    throw new IllegalStateException("boom");
                }
            };
            try (var logs = new com.checkba.util.CapturedLogs("com.checkba")) {
                if (backupWorks) {
                    assertDoesNotThrow(() -> aliyun.service().sendVerificationCode(PHONE, CODE));
                } else {
                    assertThrows(IllegalArgumentException.class, () -> aliyun.service().sendVerificationCode(PHONE, CODE));
                    logs.assertClean("短信两个账号都没有受理，用户收不到验证码");
                }
            }
            assertEquals(2, aliyun.sends.size());
        }
    }

    @Test
    @DisplayName("备用账号只填了一部分：启动时提示缺哪几个变量，不写值；全空或全填不提示")
    void partialBackupIsReportedAtStartup() {
        SmsService.Account none = new SmsService.Account("", "", "", "");
        SmsService.Account partial = new SmsService.Account("akPartial", "", " ", "TPL_PART");
        for (SmsService.Account backup : new SmsService.Account[]{none, partial, B}) {
            try (var logs = new com.checkba.util.CapturedLogs("com.checkba")) {
                new SmsService(new FakeAliyun(""), true, A, backup, SmsService.RECEIPT_TIMEOUT, SmsService.SEND_LIMIT);
                String out = logs.text();
                assertEquals(backup == partial, out.contains("短信备用账号没有启用，还缺: SMS_BACKUP_ACCESS_KEY_SECRET, SMS_BACKUP_SIGN_NAME"), out);
                assertFalse(out.contains("akPartial") || out.contains("TPL_PART"), out);
            }
        }
    }

    private static FakeAliyun blockedQueries(CountDownLatch release) {
        return new FakeAliyun(receipt(1, "")) {
            @Override
            Reply query(String body) {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    return new Reply(-1, "interrupted");
                }
                return new Reply(200, body);
            }
        };
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    @DisplayName("已送达就停；占不到名额（码已用掉、换新或当日已满）也不补发")
    void noResendWhenDeliveredOrNoLongerNeeded() throws Exception {
        FakeAliyun delivered = new FakeAliyun(receipt(3, "DELIVERED"));
        delivered.service().sendVerificationCode(PHONE, CODE);
        FakeAliyun used = new FakeAliyun(receipt(2, "MK:0009"));
        CountDownLatch asked = new CountDownLatch(1);
        used.service().sendVerificationCode(PHONE, CODE, () -> {
            asked.countDown();
            return false;
        });
        assertTrue(asked.await(5, TimeUnit.SECONDS));
        waitUntil(() -> delivered.queries.size() == 1);
        Thread.sleep(200);
        assertEquals(1, delivered.queries.size());
        assertEquals(1, delivered.sends.size());
        assertEquals(1, used.sends.size());
    }

    @Test
    @DisplayName("补发也没受理：不影响已返回的请求，只写一行固定字样")
    void failedResendIsLogged() throws Exception {
        FakeAliyun aliyun = new FakeAliyun(receipt(2, "MK:0009"));
        aliyun.sendReply.put("ak2", REJECTED);
        try (var logs = new com.checkba.util.CapturedLogs("com.checkba")) {
            assertDoesNotThrow(() -> aliyun.service().sendVerificationCode(PHONE, CODE));
            waitUntil(() -> logs.text().contains("短信补发失败"));
            assertFalse(logs.assertClean("code=isv.AMOUNT_NOT_ENOUGH").contains(PHONE));
        }
        assertEquals(2, aliyun.sends.size());
    }
}
