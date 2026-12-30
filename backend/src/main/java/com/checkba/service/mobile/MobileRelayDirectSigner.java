// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * 签 OSS 下载地址（dev-board#2939）：V4 签名、绑在桶上的自定义域名。
 * 在用的 SDK 3.17.1 预签名只会 V1/V2，设了 V4 也不报错、照签 V1，所以这里按官方 V4 规则自己算；
 * 测试里的固定签名值取自官方 SDK 3.18.5。签名是本地计算，不出站，也不核对象在不在、归谁：由调用方先核。
 */
final class MobileRelayDirectSigner {

    /** 逐块现签现下，够桌面端发出请求就行。 */
    static final Duration TTL = Duration.ofSeconds(90);

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private final String host;
    private final String region;
    private final String bucket;
    private final String accessKeyId;
    private final String accessKeySecret;

    MobileRelayDirectSigner(String host, String region, String bucket, String accessKeyId, String accessKeySecret) {
        this.host = host;
        this.region = region;
        this.bucket = bucket;
        this.accessKeyId = accessKeyId;
        this.accessKeySecret = accessKeySecret;
    }

    MobileRelayBlobStore.SignedDownload sign(String key) {
        return sign(key, Instant.now());
    }

    MobileRelayBlobStore.SignedDownload sign(String key, Instant now) {
        String time = TIME.format(now);
        String day = time.substring(0, 8);
        String scope = day + "/" + region + "/oss/aliyun_v4_request";
        Map<String, String> params = new TreeMap<>(Map.of(
                "response-cache-control", "no-store",
                "response-content-disposition", "attachment",
                "response-content-type", "application/octet-stream",
                "x-oss-credential", accessKeyId + "/" + scope,
                "x-oss-date", time,
                "x-oss-expires", String.valueOf(TTL.toSeconds()),
                "x-oss-signature-version", "OSS4-HMAC-SHA256"));
        String query = params.entrySet().stream().map(e -> e.getKey() + "=" + encode(e.getValue())).collect(Collectors.joining("&"));
        String path = "/" + encode(key).replace("%2F", "/");
        // 走自定义域名时路径里没有桶名，但参与签名的路径必须带上。两个空行是「没有参与签名的请求头」。
        String canonical = "GET\n/" + bucket + path + "\n" + query + "\n\n\nUNSIGNED-PAYLOAD";
        try {
            String toSign = "OSS4-HMAC-SHA256\n" + time + "\n" + scope + "\n" + HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
            byte[] mac = ("aliyun_v4" + accessKeySecret).getBytes(StandardCharsets.UTF_8);
            for (String part : new String[]{day, region, "oss", "aliyun_v4_request", toSign}) mac = hmac(mac, part);
            return new MobileRelayBlobStore.SignedDownload(
                    "https://" + host + path + "?" + query + "&x-oss-signature=" + HexFormat.of().formatHex(mac), now.plus(TTL));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] hmac(byte[] key, String data) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20").replace("*", "%2A").replace("%7E", "~");
    }
}
