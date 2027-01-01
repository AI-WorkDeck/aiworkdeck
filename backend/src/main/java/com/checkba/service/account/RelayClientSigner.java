// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.account;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * 云后端替用户向官网要验证码、登录、重设密码时，把用户的地址签名后随请求报给官网，官网据此按用户计次，
 * 而不是让全体用户合用云后端这一个来源地址的额度。
 *
 * <p>只在多用户服务器上、且配了共享密钥时才产生这两个头；其余情况返回空表，请求与原来一样。
 * 地址由调用方传入 {@code ClientIp.of} 的结果，不得传入客户端能随意填写的头。
 * 密钥、签名与地址都不进日志。
 */
@Component
@Slf4j
public class RelayClientSigner {

    static final String IP_HEADER = "X-AWD-Relay-Client-IP";
    static final String SIG_HEADER = "X-AWD-Relay-Sig";
    static final String EXCHANGE_KEY_PATH = "/api/auth/exchange-key";
    /** 官网把更短的密钥按没配处理，这里同样处理，免得白白送出地址。 */
    static final int MIN_SECRET_LENGTH = 32;

    private static final String OCTET = "(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)";
    private static final Pattern IPV4 = Pattern.compile("(?:" + OCTET + "\\.){3}" + OCTET);
    /** 必含冒号且只有地址字符：交给 InetAddress 解析时不会触发 DNS 查询。 */
    private static final Pattern IPV6_CHARS = Pattern.compile("[0-9A-Fa-f:]*:[0-9A-Fa-f:.]*");

    private final byte[] secret;
    private final LongSupplier clock;
    private final AtomicLong lastTimestamp = new AtomicLong();

    @Autowired
    public RelayClientSigner(@Value("${security.relay-signature-secret:}") String secret,
                             @Value("${security.local-mode:false}") boolean localMode) {
        this(secret, localMode, System::currentTimeMillis);
    }

    RelayClientSigner(String secret, boolean localMode, LongSupplier clock) {
        // 不去首尾空格：官网也是原样使用，两边必须是同一串字节
        String value = secret == null || secret.isBlank() ? "" : secret;
        boolean tooShort = !value.isEmpty() && value.length() < MIN_SECRET_LENGTH;
        if (tooShort && !localMode) {
            log.warn("AWD_RELAY_SIG_SECRET 少于 {} 个字符，按没配处理：转发给官网的请求不带用户地址", MIN_SECRET_LENGTH);
        }
        this.secret = localMode || value.isEmpty() || tooShort ? null : value.getBytes(StandardCharsets.UTF_8);
        this.clock = clock;
    }

    /**
     * @param clientIp 本服务器认定的用户地址
     * @param path     官网路径，不含域名与查询参数
     * @param body     即将发出的请求体；账号取 phone，没有或为空时取 email；
     *                 换 Key 时再没有就取 account（密码登录）。用原值，密码与验证码不参与签名
     * @return 两个请求头；没开启、地址不可用或没有账号时为空表
     */
    Map<String, String> headers(String clientIp, String path, Map<String, Object> body) {
        if (secret == null || !isUserAddress(clientIp)) return Map.of();
        String account = text(body.get("phone"));
        if (account.isEmpty()) account = text(body.get("email"));
        if (account.isEmpty() && EXCHANGE_KEY_PATH.equals(path)) account = text(body.get("account"));
        if (account.isEmpty()) return Map.of();
        // 官网只接受一个签名一次；同一毫秒内重发也必须生成新的时间戳。
        long now = clock.getAsLong();
        String timestamp = Long.toString(lastTimestamp.updateAndGet(previous -> Math.max(now, previous + 1)));
        String signed = String.join("\n", "awd-relay-v1", timestamp, clientIp, path, account);
        return Map.of(IP_HEADER, clientIp, SIG_HEADER, "v1:" + timestamp + ":" + hmac(signed));
    }

    /**
     * 合法的公网 IPv4 / IPv6 字面量。取到本机或内网地址，说明反代没有把用户的真实地址传进来，这种不带，
     * 官网照旧按来源地址计次。IPv4 映射的 IPv6 写法由 InetAddress 还原成 IPv4 后同样判断。
     */
    private static boolean isUserAddress(String ip) {
        if (ip == null || !(IPV4.matcher(ip).matches() || IPV6_CHARS.matcher(ip).matches())) return false;
        try {
            InetAddress address = InetAddress.getByName(ip);
            byte[] b = address.getAddress();
            boolean internal = address.isLoopbackAddress() || address.isAnyLocalAddress()
                    || address.isSiteLocalAddress() || address.isLinkLocalAddress()
                    || (b.length == 4 && (b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64) // 100.64.0.0/10
                    || (b.length == 16 && (b[0] & 0xfe) == 0xfc);                     // fc00::/7
            return !internal;
        } catch (UnknownHostException e) {
            return false;
        }
    }

    private String hmac(String content) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(content.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e); // HmacSHA256 是 JDK 必备算法
        }
    }

    private static String text(Object value) {
        return value == null ? "" : value.toString();
    }
}
