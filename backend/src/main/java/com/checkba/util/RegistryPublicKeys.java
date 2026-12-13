// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.util;

import lombok.extern.slf4j.Slf4j;

import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code ai.plugins.registry-public-key} 的解析与验签（插件 JAR/Web 与原生资源包共用）。
 *
 * <p>配置可含一个或多个 Ed25519 SPKI PEM 块（密钥轮换期间新旧公钥并存，dev-board#2310）；
 * 签名在任一公钥下验通即有效。无法解析的块只记一次 WARN、不连累其它块；一个都解析不出 = 未配置。
 */
@Slf4j
public final class RegistryPublicKeys {

    private static final Pattern PEM_BLOCK = Pattern.compile(
            "-----BEGIN PUBLIC KEY-----(.*?)-----END PUBLIC KEY-----", Pattern.DOTALL);
    private static final Map<String, List<PublicKey>> CACHE = new ConcurrentHashMap<>();

    private RegistryPublicKeys() {}

    /** 解析出的全部公钥；配置为空或无一可解析时返回空列表 */
    public static List<PublicKey> parse(String config) {
        if (config == null || config.isBlank()) return List.of();
        return CACHE.computeIfAbsent(config, RegistryPublicKeys::parseUncached);
    }

    /** 签名（Base64）在任一已配置公钥下验通即为 true */
    public static boolean verify(String config, byte[] data, String signatureB64) throws Exception {
        byte[] signature = Base64.getDecoder().decode(signatureB64);
        for (PublicKey key : parse(config)) {
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(key);
            verifier.update(data);
            if (verifier.verify(signature)) return true;
        }
        return false;
    }

    private static List<PublicKey> parseUncached(String config) {
        List<String> blocks = new ArrayList<>();
        Matcher m = PEM_BLOCK.matcher(config);
        while (m.find()) blocks.add(m.group(1));
        // 无 PEM 头时按整段 Base64 处理，与改造前的单公钥解析一致
        if (blocks.isEmpty()) blocks.add(config);
        List<PublicKey> keys = new ArrayList<>();
        for (int i = 0; i < blocks.size(); i++) {
            try {
                byte[] der = Base64.getDecoder().decode(blocks.get(i).replaceAll("\\s", ""));
                keys.add(KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(der)));
            } catch (Exception e) {
                log.warn("Ignoring unparseable public key block #{} in ai.plugins.registry-public-key: {}",
                        i + 1, e.getMessage());
            }
        }
        return List.copyOf(keys);
    }
}
