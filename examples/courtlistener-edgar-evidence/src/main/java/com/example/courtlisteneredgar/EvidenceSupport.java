// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.example.courtlisteneredgar;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.StringJoiner;

/** 两个 Provider 共用的小工具：内容哈希（锚点漂移检测的基础）与日期解析。 */
final class EvidenceSupport {

    private EvidenceSupport() {
    }

    /**
     * sha256(字段以 分隔)。evidenceId 与 contentHash 只由来源内容决定、不掺检索时间，
     * 同一内容重复检索必然得到同一序列（契约的幂等重放）；来源内容变更时哈希随之变更，
     * 宿主即可检出"锚点漂移"——同一 evidenceId 指向的内容已不是当初那份。
     */
    static String sha256(String... parts) {
        StringJoiner joiner = new StringJoiner("");
        for (String part : parts) {
            joiner.add(part == null ? "" : part);
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(joiner.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /** 宽容解析 ISO 日期（yyyy-MM-dd，可带时间尾巴）；解析不了返回 null，不编造。 */
    static LocalDate parseDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim().substring(0, Math.min(10, raw.trim().length())));
        } catch (Exception e) {
            return null;
        }
    }

    /** 去掉搜索摘要里的 HTML 标签（CourtListener 的 snippet 带 <em> 高亮）。 */
    static String stripTags(String html) {
        if (html == null) {
            return null;
        }
        String plain = html.replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();
        return plain.isEmpty() ? null : plain;
    }
}
