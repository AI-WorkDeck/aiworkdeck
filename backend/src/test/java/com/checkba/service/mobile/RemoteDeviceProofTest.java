// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;

/** 与浏览器一侧（shared/tests/remote-device.test.mjs）用同一份固定数据核对（dev-board#1918）。 */
class RemoteDeviceProofTest {

    private static byte[] b64(String s) {
        return Base64.getDecoder().decode(s);
    }

    @Test
    void theFixedDataComesOutTheSameAsInTheBrowser() throws Exception {
        JsonNode v = new ObjectMapper().readTree(Files.readString(Path.of("..", "shared", "remote-device-vectors.json")));
        byte[] key = b64(v.path("publicKey").asText());
        assertEquals(v.path("keyId").asText(), RemoteDeviceProof.keyId(key));
        assertEquals(2, v.path("pairings").size());
        for (JsonNode p : v.path("pairings")) {
            String device = p.path("deviceId").asText(), name = p.path("name").asText(), id = p.path("pairingId").asText();
            byte[] clientNonce = b64(p.path("clientNonce").asText()), desktopNonce = b64(p.path("desktopNonce").asText());
            byte[] commitment = RemoteDeviceProof.commitment(device, key, clientNonce, name);
            assertArrayEquals(b64(p.path("commitment").asText()), commitment);
            byte[] message = RemoteDeviceProof.pairingMessage(device, id, commitment, desktopNonce);
            assertEquals(p.path("messageHex").asText(), HexFormat.of().formatHex(message));
            assertTrue(RemoteDeviceProof.verify(key, message, b64(p.path("sig").asText())));
            assertEquals(p.path("code").asText(), RemoteDeviceProof.code(device, key, clientNonce, name, id, desktopNonce));
        }
        assertEquals(2, v.path("requests").size());
        for (JsonNode r : v.path("requests")) {
            JsonNode q = r.path("params");
            byte[] message = RemoteDeviceProof.requestMessage(r.path("deviceId").asText(), r.path("action").asText(),
                    q.path("body").asText(), q.path("ts").asLong(), b64(q.path("nonce").asText()));
            assertEquals(r.path("messageHex").asText(), HexFormat.of().formatHex(message));
            byte[] sig = b64(q.path("sig").asText());
            assertTrue(RemoteDeviceProof.verify(key, message, sig));
            sig[0] ^= 1;
            assertFalse(RemoteDeviceProof.verify(key, message, sig));
        }
    }

    @Test
    void onlyOneSpellingOfEachValueIsAccepted() {
        assertArrayEquals(new byte[1], RemoteDeviceProof.decodeCanonicalBase64("AA==", 1));
        for (Object bad : new Object[]{"AB==", "AA", " AA==", "AA==\n", "", null, 5, "AAA="}) {
            assertNull(RemoteDeviceProof.decodeCanonicalBase64(bad, 1), String.valueOf(bad));
        }
    }

    @Test
    void namesCannotHideOrReverseText() {
        assertEquals("My phone", RemoteDeviceProof.sanitizeName(" My\u202E \u200B phone\n\u0007"));
        assertEquals(64, RemoteDeviceProof.sanitizeName("x".repeat(200)).length());
        assertEquals("x".repeat(63), RemoteDeviceProof.sanitizeName("x".repeat(63) + "😀"));
    }
}
