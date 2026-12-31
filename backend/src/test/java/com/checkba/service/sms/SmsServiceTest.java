// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.sms;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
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

    /** 假阿里云：按账号给发送结果，按序给回执（最后一条一直重复）；记下每次发送用的账号和请求体。 */
    private static final class FakeAliyun implements SmsTransport {
        final List<String> sends = new CopyOnWriteArrayList<>();
        final List<String> queries = new CopyOnWriteArrayList<>();
        final Map<String, String> sendReply = new ConcurrentHashMap<>(Map.of("ak1", ACCEPTED, "ak2", ACCEPTED));
        final List<String> receipts;

        FakeAliyun(String... receipts) {
            this.receipts = List.of(receipts);
        }

        @Override
        public Reply postForm(String url, String body, String authorization) {
            if (body.contains("Action=QuerySendDetails")) {
                queries.add(body);
                return new Reply(200, receipts.get(Math.min(queries.size(), receipts.size()) - 1));
            }
            sends.add(body);
            return new Reply(200, sendReply.get(body.contains("AccessKeyId=ak1") ? "ak1" : "ak2"));
        }

        SmsService service() {
            return new SmsService(this, true, new SmsService.Account("ak1", "s1", "SignA", "TPL_A"),
                    new SmsService.Account("ak2", "s2", "SignB", "TPL_B"), Duration.ofMillis(100));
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
            new SmsService(aliyun, true, new SmsService.Account("ak1", "s1", "SignA", "TPL_A"),
                    new SmsService.Account(b[0], b[1], b[2], b[3]), Duration.ofMillis(20)).sendVerificationCode(PHONE, CODE);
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
    @DisplayName("到点没有送达回执（含查询被拒、回包不是 JSON）：补发一次")
    void missingReceiptResends() throws Exception {
        for (String reply : new String[]{receipt(1, ""), "{\"Code\":\"isv.DENIED\"}", "not json"}) {
            FakeAliyun aliyun = new FakeAliyun(reply);
            aliyun.service().sendVerificationCode(PHONE, CODE);
            waitUntil(() -> aliyun.sends.size() == 2);
            assertBackupSentSameCode(aliyun.sends.get(1));
        }
    }

    @Test
    @DisplayName("已送达就停；码已用掉或已换新也不补发")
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
