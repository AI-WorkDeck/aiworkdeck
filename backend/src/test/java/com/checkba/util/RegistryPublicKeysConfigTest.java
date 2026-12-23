// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.util;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;

import java.security.MessageDigest;
import java.security.PublicKey;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 打包进客户端的 application.yml 在密钥轮换期间同时带新旧两把公钥（dev-board#2310）。 */
class RegistryPublicKeysConfigTest {

    // SHA-256 of each public key's DER encoding, first 12 hex chars: 2026-07-27 key, the 2026-12-22 key #3, then the
    // 2026-12-23 key #4 (key #3's private part was partly shown on 12-23, so the registry switches to #4 instead).
    // The 2026-12-13 key (08a60e76db07) was dropped before it ever signed anything: its private key was exposed.
    private static final String OLD_DER_SHA256 = "c7fefd2cab0d";
    private static final String NEW_DER_SHA256 = "8e48da4db652";
    private static final String KEY4_DER_SHA256 = "544b019d21aa";
    private static final String DROPPED_DER_SHA256 = "08a60e76db07";

    @Test
    void shippedConfigTrustsOldAndNewKey() throws Exception {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties props = yaml.getObject();
        List<PublicKey> keys = RegistryPublicKeys.parse(props.getProperty("ai.plugins.registry-public-key"));
        assertEquals(3, keys.size(), "old key, key #3 and key #4 must all load");
        assertEquals(OLD_DER_SHA256, sha256Prefix(keys.get(0)));
        assertEquals(NEW_DER_SHA256, sha256Prefix(keys.get(1)));
        assertEquals(KEY4_DER_SHA256, sha256Prefix(keys.get(2)));
        for (PublicKey k : keys) {
            org.junit.jupiter.api.Assertions.assertNotEquals(DROPPED_DER_SHA256, sha256Prefix(k), "exposed key must not be trusted");
        }
    }

    private static String sha256Prefix(PublicKey key) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getEncoded());
        return HexFormat.of().formatHex(digest).substring(0, 12);
    }
}
