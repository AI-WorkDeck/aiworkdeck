// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.sms;

import com.checkba.util.LogSafe;
import com.checkba.service.LangText;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import jakarta.annotation.PreDestroy;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * 阿里云短信（dysmsapi）验证码发送。
 *
 * <p>刻意不引入阿里云 SDK：RPC 签名（HMAC-SHA1）几十行可覆盖，换依赖不值得
 * 破坏补丁通道资格（patch-gate 见 pom 变更即拒，增量更新契约）。签名算法与
 * 线上探测脚本对拍验证过（2026-08-06 真机发送成功受理）。
 *
 * <p>失败文案红线：不得含「登录」「未授权」「请先」子串（licensing 领域地雷 1，
 * 前端 api.js 会把命中的 code=1 message 当掉线清会话）。阿里云返回的原始 Message
 * 只进日志，不进给用户的文案。
 */
@Service
@Slf4j
public class SmsService implements SmsGateway {

    static final String ENDPOINT = "https://dysmsapi.aliyuncs.com/";
    static final String API_VERSION = "2017-05-25";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final DateTimeFormatter RPC_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);
    /** 查回执要的发送日期，阿里云按北京日期算。 */
    private static final DateTimeFormatter SEND_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneId.of("Asia/Shanghai"));

    /** 等送达回执的时长。必须短于 60 秒的重发冷却：补发要先于用户的下一次请求。 */
    static final Duration RECEIPT_TIMEOUT = Duration.ofSeconds(15);
    private static final int RECEIPT_POLLS = 5;
    private static final Duration QUERY_LIMIT = Duration.ofSeconds(3);
    /** 用户等一次发码请求的上限：首选最多用一半，剩下的归备用。 */
    static final Duration SEND_LIMIT = Duration.ofSeconds(10);
    /** 查回执的线程数，以及同时在查和在等的条数上限。 */
    static final int RECEIPT_THREADS = 4;
    static final int MAX_WATCHED = 100;

    private final SmsTransport transport;
    private final boolean enabled;
    private final Account primary;
    private final Account backup;
    private final Duration receiptTimeout;
    private final Duration sendLimit;
    private final ScheduledExecutorService receipts;
    private final Semaphore slots = new Semaphore(MAX_WATCHED);

    /** 一个阿里云账号的发信身份；签名与模板归属账号，不能混用。 */
    record Account(String accessKeyId, String accessKeySecret, String signName, String templateCode) {
        boolean complete() {
            return StringUtils.hasText(accessKeyId) && StringUtils.hasText(accessKeySecret)
                    && StringUtils.hasText(signName) && StringUtils.hasText(templateCode);
        }

        /** 备用账号没填的环境变量名。 */
        List<String> missing() {
            List<String> names = new ArrayList<>();
            if (!StringUtils.hasText(accessKeyId)) names.add("SMS_BACKUP_ACCESS_KEY_ID");
            if (!StringUtils.hasText(accessKeySecret)) names.add("SMS_BACKUP_ACCESS_KEY_SECRET");
            if (!StringUtils.hasText(signName)) names.add("SMS_BACKUP_SIGN_NAME");
            if (!StringUtils.hasText(templateCode)) names.add("SMS_BACKUP_TEMPLATE_CODE");
            return names;
        }
    }

    /** 首选账号已受理、等着看回执的一条。 */
    private record Sent(String phone, String code, String bizId, Instant at, long deadline, BooleanSupplier claimResend) {
    }

    /** UNKNOWN：查询本身出错，不知道送没送达。 */
    private enum Receipt { PENDING, FAILED, DELIVERED, UNKNOWN }

    /** 被拒的原因在号码或发送频率上，换个账号发等于绕过限制。 */
    private static final class NotForBackupException extends IllegalArgumentException {
        NotForBackupException(String message) {
            super(message);
        }
    }

    @Autowired
    public SmsService(SmsTransport transport,
                      @Value("${sms.enabled:false}") boolean enabled,
                      @Value("${sms.access-key-id:}") String accessKeyId,
                      @Value("${sms.access-key-secret:}") String accessKeySecret,
                      @Value("${sms.sign-name:}") String signName,
                      @Value("${sms.template-code:}") String templateCode,
                      @Value("${sms.backup.access-key-id:}") String backupAccessKeyId,
                      @Value("${sms.backup.access-key-secret:}") String backupAccessKeySecret,
                      @Value("${sms.backup.sign-name:}") String backupSignName,
                      @Value("${sms.backup.template-code:}") String backupTemplateCode) {
        this(transport, enabled, new Account(accessKeyId, accessKeySecret, signName, templateCode),
                new Account(backupAccessKeyId, backupAccessKeySecret, backupSignName, backupTemplateCode), RECEIPT_TIMEOUT, SEND_LIMIT);
    }

    /** 没有备用账号（测试用）。 */
    public SmsService(SmsTransport transport, boolean enabled, String accessKeyId, String accessKeySecret,
                      String signName, String templateCode) {
        this(transport, enabled, new Account(accessKeyId, accessKeySecret, signName, templateCode),
                new Account("", "", "", ""), RECEIPT_TIMEOUT, SEND_LIMIT);
    }

    /** 测试用：可缩短等回执和发送的时长。 */
    SmsService(SmsTransport transport, boolean enabled, Account primary, Account backup, Duration receiptTimeout, Duration sendLimit) {
        this.transport = transport;
        this.enabled = enabled;
        this.primary = primary;
        this.backup = backup;
        this.receiptTimeout = receiptTimeout;
        this.sendLimit = sendLimit;
        this.receipts = Executors.newScheduledThreadPool(RECEIPT_THREADS, task -> { // 用到才起线程
            Thread thread = new Thread(task, "sms-receipt");
            thread.setDaemon(true);
            return thread;
        });
        List<String> missing = backup.missing();
        if (!missing.isEmpty() && missing.size() < 4) {
            log.warn("短信备用账号没有启用，还缺: {}", String.join(", ", missing));
        }
    }

    /** 大陆号：规范化后是 11 位裸号，或显式 +86 前缀。 */
    @Override
    public boolean supports(String phone) {
        return phone != null && (phone.startsWith("+86") || !phone.startsWith("+"));
    }

    /** 配置齐全才算启用：开关 + AK/SK + 签名 + 模板缺一不可。 */
    @Override
    public boolean enabled() {
        return enabled && primary.complete();
    }

    /** 发送验证码短信；网关或运营商拒绝时抛业务错误（文案见类注释红线）。 */
    @Override
    public void sendVerificationCode(String phone, String code) {
        sendVerificationCode(phone, code, () -> true);
    }

    /**
     * 首选账号先发；没配备用账号就到此为止。配了的话：首选没受理，当场改由备用账号发（号码不合法、
     * 发送太频繁除外）；受理了就在后台等送达回执，明确失败或到点还没送达，由备用账号用同一个码补发。
     * 备用账号每发一条都先经 {@code claimResend} 占当日名额。
     *
     * <p>「短信两个账号都没有受理」「短信补发失败」「短信回执查不到，没有补发」「短信回执排队已满」
     * 四句由线上监控匹配，不要改字面量。
     */
    @Override
    public void sendVerificationCode(String phone, String code, BooleanSupplier claimResend) {
        if (!enabled()) {
            throw new IllegalArgumentException(LangText.of("短信服务未配置", "SMS service is not configured"));
        }
        if (!backup.complete()) {
            submit(primary, phone, code, SEND_LIMIT);
            return;
        }
        long start = System.nanoTime();
        Instant sentAt = Instant.now();
        String bizId;
        try {
            bizId = submit(primary, phone, code, sendLimit.dividedBy(2));
        } catch (NotForBackupException e) {
            throw e;
        } catch (IllegalArgumentException e) {
            if (!claimResend.getAsBoolean()) {
                log.warn("短信首选账号没有受理，当日条数已满，不改走备用账号");
                throw e;
            }
            log.warn("短信首选账号没有受理，当场改走备用账号");
            try {
                submit(backup, phone, code, sendLimit.minusNanos(System.nanoTime() - start));
            } catch (IllegalArgumentException both) {
                log.error("短信两个账号都没有受理，用户收不到验证码");
                throw both;
            }
            return;
        }
        if (bizId.isEmpty()) {
            log.error("短信回执查不到，没有补发: 发送回包里没有流水号");
            return;
        }
        watch(new Sent(phone, code, bizId, sentAt, System.nanoTime() + receiptTimeout.toNanos(), claimResend));
    }

    /** 排一次回执检查。名额占满就放弃这一条，不能让发码请求等，也不能越积越多。 */
    private void watch(Sent sent) {
        if (!slots.tryAcquire()) {
            log.error("短信回执排队已满，没有查也没有补发");
            return;
        }
        try {
            scheduleCheck(sent);
        } catch (RejectedExecutionException e) { // 正在停机
            slots.release();
        }
    }

    private void scheduleCheck(Sent sent) {
        receipts.schedule(() -> check(sent), receiptTimeout.toMillis() / RECEIPT_POLLS, TimeUnit.MILLISECONDS);
    }

    /**
     * 查一次回执：没结果就排下一次，到点以最后一次为准。只有明确失败、或查得到但还没送达才补发；
     * 查询本身出错不补发，否则漏配查询权限时每个用户都会收到两条。
     * 进程重启会丢掉没做完的检查，但内存里的码也一起没了。
     */
    private void check(Sent sent) {
        boolean again = false;
        try {
            Receipt receipt = receipt(sent);
            if (receipts.isShutdown() || receipt == Receipt.DELIVERED) {
                return;
            }
            if (receipt != Receipt.FAILED && System.nanoTime() < sent.deadline()) {
                scheduleCheck(sent);
                again = true;
                return;
            }
            if (receipt == Receipt.UNKNOWN) {
                log.error("短信回执查不到，没有补发: 查询出错，原因见上文");
                return;
            }
            if (!sent.claimResend().getAsBoolean()) {
                log.info("短信没有送达回执，但验证码已不用等或当日条数已满，不补发");
                return;
            }
            submit(backup, sent.phone(), sent.code(), sendLimit.dividedBy(2));
            log.warn("短信首选账号{}，备用账号已补发", receipt == Receipt.FAILED ? "回执失败" : "到点没有送达回执");
        } catch (RejectedExecutionException e) { // 正在停机
            return;
        } catch (Throwable t) { // 不接住的话线程池会把它吞掉，没人知道
            log.error("短信补发失败，用户可能收不到验证码: {}", LogSafe.why(t));
        } finally {
            if (!again) {
                slots.release();
            }
        }
    }

    /** 测试用：在查和在等的条数。 */
    int watchedForTest() {
        return MAX_WATCHED - slots.availablePermits();
    }

    @PreDestroy
    void stop() {
        receipts.shutdownNow();
    }

    private Receipt receipt(Sent sent) {
        SmsTransport.Reply reply = call(primary, Map.of(
                "Action", "QuerySendDetails",
                "PhoneNumber", sent.phone(),
                "BizId", sent.bizId(),
                "SendDate", SEND_DATE.format(sent.at()),
                "PageSize", "1",
                "CurrentPage", "1"), QUERY_LIMIT);
        if (reply.status() != 200) {
            log.warn("短信回执查询失败: {}", LogSafe.upstream(reply.status(), reply.body(), null));
            return Receipt.UNKNOWN;
        }
        JsonNode node;
        try {
            node = MAPPER.readTree(reply.body());
        } catch (Exception e) {
            log.warn("短信回执解析失败: {}", LogSafe.chars(reply.body()));
            return Receipt.UNKNOWN;
        }
        if (!"OK".equals(node.path("Code").asText())) {
            log.warn("短信回执查询失败: {}", LogSafe.upstream(reply.status(), reply.body(), null));
            return Receipt.UNKNOWN;
        }
        JsonNode detail = node.path("SmsSendDetailDTOs").path("SmsSendDetailDTO").path(0);
        switch (detail.path("SendStatus").asInt()) {
            case 1:
                return Receipt.PENDING;
            case 2:
                log.warn("短信回执失败: code={}", receiptCode(detail.path("ErrCode").asText("")));
                return Receipt.FAILED;
            case 3:
                return Receipt.DELIVERED;
            default:
                log.warn("短信回执里没有这一条的状态");
                return Receipt.UNKNOWN;
        }
    }

    /** 运营商回执码（如 MK:0009）不在 LogSafe 的词表里，按形状放行；含 5 位以上连续数字的不写，免得带进号码或验证码。 */
    private static String receiptCode(String value) {
        return value.matches("[A-Za-z0-9:_.-]{1,40}") && !value.matches(".*\\d{5}.*") ? value : "格式不符";
    }

    /** 用一个账号发出，返回阿里云的发送流水号（BizId）。 */
    private String submit(Account account, String phone, String code, Duration timeout) {
        String templateParam;
        try {
            templateParam = MAPPER.writeValueAsString(Map.of("code", code));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e); // Map.of 序列化不会失败
        }
        SmsTransport.Reply reply = call(account, Map.of(
                "Action", "SendSms",
                "PhoneNumbers", phone,
                "SignName", account.signName(),
                "TemplateCode", account.templateCode(),
                "TemplateParam", templateParam), timeout);
        if (reply.status() != 200) {
            log.warn("短信网关异常: {}", LogSafe.upstream(reply.status(), reply.body(), null));
            throw new IllegalArgumentException(LangText.of("短信发送失败，请稍后重试", "Failed to send SMS, please retry shortly"));
        }
        String resultCode;
        String bizId;
        try {
            JsonNode node = MAPPER.readTree(reply.body());
            resultCode = node.path("Code").asText("");
            bizId = node.path("BizId").asText("");
            if (!"OK".equals(resultCode)) {
                log.warn("短信发送被拒: {}", LogSafe.upstream(reply.status(), reply.body(), null));
            }
        } catch (Exception e) {
            log.warn("短信响应解析失败: {}", LogSafe.chars(reply.body()));
            throw new IllegalArgumentException(LangText.of("短信发送失败，请稍后重试", "Failed to send SMS, please retry shortly"));
        }
        if ("OK".equals(resultCode)) {
            return bizId;
        }
        // 限流类给出可行动文案，其余一律通用文案（阿里云原始 Message 不外露）
        if ("isv.BUSINESS_LIMIT_CONTROL".equals(resultCode)) {
            throw new NotForBackupException(LangText.of("短信发送过于频繁，请稍后再试", "Too many SMS requests, please try again later"));
        }
        if ("isv.MOBILE_NUMBER_ILLEGAL".equals(resultCode)) {
            throw new NotForBackupException(LangText.of("短信发送失败，请稍后重试", "Failed to send SMS, please retry shortly"));
        }
        throw new IllegalArgumentException(LangText.of("短信发送失败，请稍后重试", "Failed to send SMS, please retry shortly"));
    }

    private SmsTransport.Reply call(Account account, Map<String, String> actionParams, Duration timeout) {
        Map<String, String> params = new TreeMap<>(actionParams);
        params.put("Version", API_VERSION);
        params.put("Format", "JSON");
        params.put("RegionId", "cn-hangzhou");
        params.put("AccessKeyId", account.accessKeyId());
        params.put("SignatureMethod", "HMAC-SHA1");
        params.put("SignatureVersion", "1.0");
        params.put("SignatureNonce", UUID.randomUUID().toString());
        params.put("Timestamp", RPC_TIMESTAMP.format(Instant.now()));
        String form = signedForm(params, account.accessKeySecret());
        try {
            return transport.postForm(ENDPOINT, form, null, timeout);
        } catch (RuntimeException e) { // 按网络失败处理，照样走备用账号和告警
            log.warn("短信网关调用异常: {}", LogSafe.why(e));
            return new SmsTransport.Reply(-1, null);
        }
    }

    /**
     * 按阿里云 RPC 风格签名并编码为表单体（POST）。纯函数，供单测对拍。
     *
     * @return {@code Signature=...&K1=V1&...}（键按字典序，RFC3986 百分号编码）
     */
    static String signedForm(Map<String, String> sortedParams, String secret) {
        StringBuilder canonical = new StringBuilder();
        for (Map.Entry<String, String> e : sortedParams.entrySet()) {
            if (canonical.length() > 0) canonical.append('&');
            canonical.append(pctEncode(e.getKey())).append('=').append(pctEncode(e.getValue()));
        }
        String toSign = "POST&%2F&" + pctEncode(canonical.toString());
        String signature;
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec((secret + "&").getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
            signature = Base64.getEncoder().encodeToString(mac.doFinal(toSign.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA1 不可用", e);
        }
        return "Signature=" + pctEncode(signature) + "&" + canonical;
    }

    /** RFC3986 百分号编码（URLEncoder 是表单编码，三处差异必须修正，与阿里云签名规范一致）。 */
    static String pctEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8)
                .replace("+", "%20")
                .replace("*", "%2A")
                .replace("%7E", "~");
    }
}
