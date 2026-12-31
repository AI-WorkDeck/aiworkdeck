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

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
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

    private final SmsTransport transport;
    private final boolean enabled;
    private final Account primary;
    private final Account backup;
    private final Duration receiptTimeout;

    /** 一个阿里云账号的发信身份；签名与模板归属账号，不能混用。 */
    record Account(String accessKeyId, String accessKeySecret, String signName, String templateCode) {
        boolean complete() {
            return StringUtils.hasText(accessKeyId) && StringUtils.hasText(accessKeySecret)
                    && StringUtils.hasText(signName) && StringUtils.hasText(templateCode);
        }
    }

    private enum Receipt { PENDING, FAILED, DELIVERED }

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
                new Account(backupAccessKeyId, backupAccessKeySecret, backupSignName, backupTemplateCode), RECEIPT_TIMEOUT);
    }

    /** 没有备用账号（测试用）。 */
    public SmsService(SmsTransport transport, boolean enabled, String accessKeyId, String accessKeySecret,
                      String signName, String templateCode) {
        this(transport, enabled, new Account(accessKeyId, accessKeySecret, signName, templateCode),
                new Account("", "", "", ""), RECEIPT_TIMEOUT);
    }

    /** 测试用：可缩短等回执的时长。 */
    SmsService(SmsTransport transport, boolean enabled, Account primary, Account backup, Duration receiptTimeout) {
        this.transport = transport;
        this.enabled = enabled;
        this.primary = primary;
        this.backup = backup;
        this.receiptTimeout = receiptTimeout;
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
     * 首选账号先发；没配备用账号就到此为止。配了的话：首选没受理，当场改由备用账号发；
     * 受理了就在后台等送达回执，明确失败或到点还没送达，由备用账号用同一个码补发。
     */
    @Override
    public void sendVerificationCode(String phone, String code, BooleanSupplier stillNeeded) {
        if (!enabled()) {
            throw new IllegalArgumentException(LangText.of("短信服务未配置", "SMS service is not configured"));
        }
        if (!backup.complete()) {
            submit(primary, phone, code);
            return;
        }
        Instant sentAt = Instant.now();
        String bizId;
        try {
            bizId = submit(primary, phone, code);
        } catch (IllegalArgumentException e) {
            log.warn("短信首选账号没有受理，当场改走备用账号");
            try {
                submit(backup, phone, code);
            } catch (IllegalArgumentException both) {
                log.error("短信两个账号都没有受理，用户收不到验证码");
                throw both;
            }
            return;
        }
        Thread watcher = new Thread(() -> resendUnlessDelivered(phone, code, bizId, sentAt, stillNeeded), "sms-receipt");
        watcher.setDaemon(true);
        watcher.start();
    }

    /** 查不到回执按没送达处理：多发一条好过收不到。进程重启会丢掉这次检查，但内存里的码也一起没了。 */
    private void resendUnlessDelivered(String phone, String code, String bizId, Instant sentAt, BooleanSupplier stillNeeded) {
        Receipt receipt = Receipt.PENDING;
        long deadline = System.nanoTime() + receiptTimeout.toNanos();
        while (receipt == Receipt.PENDING && System.nanoTime() < deadline) {
            try {
                Thread.sleep(receiptTimeout.toMillis() / RECEIPT_POLLS);
            } catch (InterruptedException e) {
                return;
            }
            receipt = receipt(phone, bizId, sentAt);
        }
        if (receipt == Receipt.DELIVERED || !stillNeeded.getAsBoolean()) {
            return;
        }
        try {
            submit(backup, phone, code);
            log.warn("短信首选账号{}，备用账号已补发", receipt == Receipt.FAILED ? "回执失败" : "到点没有送达回执");
        } catch (IllegalArgumentException e) {
            log.error("短信补发失败，用户可能收不到验证码");
        }
    }

    private Receipt receipt(String phone, String bizId, Instant sentAt) {
        SmsTransport.Reply reply = call(primary, Map.of(
                "Action", "QuerySendDetails",
                "PhoneNumber", phone,
                "BizId", bizId,
                "SendDate", SEND_DATE.format(sentAt),
                "PageSize", "1",
                "CurrentPage", "1"));
        try {
            JsonNode node = MAPPER.readTree(reply.body());
            if (reply.status() != 200 || !"OK".equals(node.path("Code").asText())) {
                log.warn("短信回执查询失败: {}", LogSafe.upstream(reply.status(), reply.body(), null));
                return Receipt.PENDING;
            }
            JsonNode detail = node.path("SmsSendDetailDTOs").path("SmsSendDetailDTO").path(0);
            int status = detail.path("SendStatus").asInt(); // 1 等待回执，2 失败，3 送达
            if (status == 2) {
                log.warn("短信回执失败: code={}", receiptCode(detail.path("ErrCode").asText("")));
            }
            return status == 3 ? Receipt.DELIVERED : status == 2 ? Receipt.FAILED : Receipt.PENDING;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            log.warn("短信回执解析失败: {}", LogSafe.chars(reply.body()));
            return Receipt.PENDING;
        }
    }

    /** 运营商回执码（如 MK:0009）不在 LogSafe 的词表里，按形状放行；含 5 位以上连续数字的不写，免得带进号码或验证码。 */
    private static String receiptCode(String value) {
        return value.matches("[A-Za-z0-9:_.-]{1,40}") && !value.matches(".*\\d{5}.*") ? value : "格式不符";
    }

    /** 用一个账号发出，返回阿里云的发送流水号（BizId）。 */
    private String submit(Account account, String phone, String code) {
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
                "TemplateParam", templateParam));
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
            throw new IllegalArgumentException(LangText.of("短信发送过于频繁，请稍后再试", "Too many SMS requests, please try again later"));
        }
        throw new IllegalArgumentException(LangText.of("短信发送失败，请稍后重试", "Failed to send SMS, please retry shortly"));
    }

    private SmsTransport.Reply call(Account account, Map<String, String> actionParams) {
        Map<String, String> params = new TreeMap<>(actionParams);
        params.put("Version", API_VERSION);
        params.put("Format", "JSON");
        params.put("RegionId", "cn-hangzhou");
        params.put("AccessKeyId", account.accessKeyId());
        params.put("SignatureMethod", "HMAC-SHA1");
        params.put("SignatureVersion", "1.0");
        params.put("SignatureNonce", UUID.randomUUID().toString());
        params.put("Timestamp", RPC_TIMESTAMP.format(Instant.now()));
        return transport.postForm(ENDPOINT, signedForm(params, account.accessKeySecret()));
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
