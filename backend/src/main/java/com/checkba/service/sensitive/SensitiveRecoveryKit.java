// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.sensitive;

import com.checkba.service.LangText;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import javax.crypto.*;
import javax.crypto.spec.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.*;

/** Stateless encrypted mapping. No server-side key or plaintext mapping file is persisted. */
public final class SensitiveRecoveryKit {
    private static final String PREFIX = "AWD-RECOVERY-1:";
    private static final ObjectMapper JSON = new ObjectMapper();
    private SensitiveRecoveryKit() {}

    public static boolean isRecoveryFile(String name) {
        return name != null && name.toLowerCase(Locale.ROOT).endsWith(".awd-recovery");
    }

    public static String aiReadNotice() {
        return LangText.of("加密恢复材料仅供复敏功能使用，不作为 AI 参考材料读取", "Encrypted recovery material is only for restoration and is not read as AI reference material");
    }

    public static void validatePassword(String password) {
        if (password == null || password.isBlank() || password.length() > 1024) {
            throw new IllegalArgumentException(LangText.of("请输入复敏密码（最多1024个字符），请妥善保管", "Enter a restoration password (up to 1024 characters); please keep it safe"));
        }
    }

    public static String encrypt(Map<String, String> mapping, String password) throws Exception {
        validatePassword(password);
        if (mapping.size() > 20000) throw new IllegalArgumentException(LangText.of("敏感实体超过20000项，请拆分文件处理", "More than 20,000 sensitive entities found; please split the file before processing"));
        String kit = seal(PREFIX, JSON.writeValueAsBytes(mapping), password);
        if (kit.length() > 8_000_000) throw new IllegalArgumentException(LangText.of("复敏映射超过8MB，请拆分文件处理", "Restoration mapping exceeds 8 MB; please split the file before processing"));
        return kit;
    }

    /** Project mapping envelope (dev-board#1897): same KDF/cipher, distinct prefix so it is never read as a per-file kit. */
    public static boolean isProjectMapping(String content) {
        return content != null && content.startsWith(SensitiveMapping.PREFIX);
    }

    static String seal(String prefix, byte[] plain, String password) throws Exception {
        validatePassword(password);
        byte[] salt = new byte[16], iv = new byte[12];
        SecureRandom random = new SecureRandom(); random.nextBytes(salt); random.nextBytes(iv);
        byte[] encrypted = cipher(Cipher.ENCRYPT_MODE, password, salt, iv, prefix).doFinal(plain);
        return prefix + Base64.getEncoder().encodeToString(
                ByteBuffer.allocate(28 + encrypted.length).put(salt).put(iv).put(encrypted).array());
    }

    /** Throws a generic exception on any failure; callers map it to one user-facing message. */
    static byte[] open(String prefix, String content, String password) throws Exception {
        validatePassword(password);
        if (content == null || content.length() > 8_000_000 || !content.startsWith(prefix)) throw new IllegalArgumentException();
        byte[] payload = Base64.getDecoder().decode(content.substring(prefix.length()));
        if (payload.length < 44) throw new IllegalArgumentException();
        return cipher(Cipher.DECRYPT_MODE, password, Arrays.copyOfRange(payload, 0, 16), Arrays.copyOfRange(payload, 16, 28), prefix)
                .doFinal(Arrays.copyOfRange(payload, 28, payload.length));
    }

    public static Map<String, String> decrypt(String kit, String password) {
        try {
            byte[] plain = open(PREFIX, kit, password);
            Map<String, String> mapping = JSON.readValue(plain, new TypeReference<LinkedHashMap<String, String>>() {});
            if (mapping.size() > 20000 || mapping.entrySet().stream().anyMatch(e ->
                    !SensitiveTextEngine.TOKEN.matcher(e.getKey()).matches() || e.getValue() == null)) throw new IllegalArgumentException();
            return mapping;
        } catch (Exception e) {
            // Never reflect parsing errors or decrypted material into responses/logs.
            throw new IllegalArgumentException(LangText.of("复敏文件无效、已损坏或密码不正确", "Invalid or corrupted restoration file, or incorrect password"));
        }
    }

    private static Cipher cipher(int mode, String password, byte[] salt, byte[] iv, String prefix) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, 210_000, 256);
        byte[] key;
        try { key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(); }
        finally { spec.clearPassword(); }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        try { cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv)); }
        finally { Arrays.fill(key, (byte) 0); }
        cipher.updateAAD(prefix.getBytes(StandardCharsets.UTF_8));
        return cipher;
    }
}
