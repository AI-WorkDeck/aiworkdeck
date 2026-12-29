// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later AND MIT
//
// decodeCanonicalBase64 and sanitizeName are ported from Orca (https://github.com/stablyai/orca,
// commit a4bea46f4157784d25643d6ab25132f5b726e325, src/shared/.../device-key-proof.ts), rewritten in Java.
//
// MIT License
//
// Copyright (c) 2026 Lovecast Inc.
//
// Permission is hereby granted, free of charge, to any person obtaining a copy
// of this software and associated documentation files (the "Software"), to deal
// in the Software without restriction, including without limitation the rights
// to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
// copies of the Software, and to permit persons to whom the Software is
// furnished to do so, subject to the following conditions:
//
// The above copyright notice and this permission notice shall be included in all
// copies or substantial portions of the Software.
//
// THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
// IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
// FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
// AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
// LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
// OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
// SOFTWARE.

package com.checkba.service.mobile;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;

/**
 * 远程访问的设备证明（dev-board#1918）：算什么、签什么、核对码怎么来。纯函数，不碰状态。
 * 规格 {@code docs/superpowers/specs/2026-12-29-remote-device-protocol.md}；浏览器一侧是
 * {@code shared/remote-device.mjs}，两边用同一份 {@code shared/remote-device-vectors.json} 核对。
 */
final class RemoteDeviceProof {

    static final int KEY_BYTES = 32;
    static final int PAIRING_NONCE_BYTES = 32;
    static final int REQUEST_NONCE_BYTES = 16;
    static final int SIGNATURE_BYTES = 64;

    private static final String DOMAIN = "awd-remote-device/v1";
    /** 名称最长几个字符（UTF-16），和 shared/remote-device.mjs 的 MAX_NAME_CHARS 一致；再长的不收。 */
    static final int MAX_NAME = 64;
    /** Ed25519 公钥的 X.509 外壳（RFC 8410）；后面接 32 字节原始公钥。 */
    private static final byte[] X509_PREFIX = HexFormat.of().parseHex("302a300506032b6570032100");

    private RemoteDeviceProof() {
    }

    static String keyId(byte[] publicKey) {
        return HexFormat.of().formatHex(sha256(fields("key", publicKey)));
    }

    static byte[] commitment(String deviceId, byte[] publicKey, byte[] clientNonce, String name) {
        return sha256(fields("commit", deviceId, publicKey, clientNonce, name));
    }

    static byte[] pairingMessage(String deviceId, String pairingId, byte[] commitment, byte[] desktopNonce) {
        return fields("pair", deviceId, pairingId, commitment, desktopNonce);
    }

    static String code(String deviceId, byte[] publicKey, byte[] clientNonce, String name, String pairingId, byte[] desktopNonce) {
        byte[] digest = sha256(fields("code", deviceId, publicKey, clientNonce, name, pairingId, desktopNonce));
        long n = 0;
        for (int i = 0; i < 6; i++) n = n << 8 | digest[i] & 0xff;
        return String.format(java.util.Locale.ROOT, "%06d", n % 1_000_000);
    }

    static byte[] requestMessage(String deviceId, String action, String body, long ts, byte[] nonce) {
        return fields("request", deviceId, action, sha256(body.getBytes(StandardCharsets.UTF_8)), Long.toString(ts), nonce);
    }

    static boolean verify(byte[] publicKey, byte[] message, byte[] signature) {
        try {
            byte[] encoded = Arrays.copyOf(X509_PREFIX, X509_PREFIX.length + KEY_BYTES);
            System.arraycopy(publicKey, 0, encoded, X509_PREFIX.length, KEY_BYTES);
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(encoded)));
            verifier.update(message);
            return verifier.verify(signature);
        } catch (GeneralSecurityException | RuntimeException e) {
            return false;
        }
    }

    /** 恰好 length 字节、且只认标准写法的 base64；否则 null。 */
    static byte[] decodeCanonicalBase64(Object value, int length) {
        if (!(value instanceof String s) || s.isEmpty() || s.length() > 256) return null;
        try {
            byte[] bytes = Base64.getDecoder().decode(s);
            return bytes.length == length && Base64.getEncoder().encodeToString(bytes).equals(s) ? bytes : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 名称是对方自己报的：去掉控制符和改变文字方向的字符，免得一台设备把自己写成另一台。只用于显示和保存。 */
    static String sanitizeName(String name) {
        String clean = name.replaceAll("[\\p{Cc}\\p{Cf}\\p{Cs}\\p{Zl}\\p{Zp}]", "").replaceAll("\\s+", " ").strip();
        if (clean.length() <= MAX_NAME) return clean;
        return clean.substring(0, Character.isHighSurrogate(clean.charAt(MAX_NAME - 1)) ? MAX_NAME - 1 : MAX_NAME);
    }

    /** 每个字段：4 字节大端长度 + 内容；字符串按 UTF-8。第一个字段是协议名，第二个是用途。 */
    private static byte[] fields(String purpose, Object... values) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        field(out, DOMAIN);
        field(out, purpose);
        for (Object value : values) field(out, value);
        return out.toByteArray();
    }

    private static void field(ByteArrayOutputStream out, Object value) {
        byte[] bytes = value instanceof byte[] b ? b : ((String) value).getBytes(StandardCharsets.UTF_8);
        out.writeBytes(new byte[]{(byte) (bytes.length >>> 24), (byte) (bytes.length >>> 16), (byte) (bytes.length >>> 8), (byte) bytes.length});
        out.writeBytes(bytes);
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
