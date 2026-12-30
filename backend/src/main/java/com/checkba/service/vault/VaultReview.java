// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 团队知识库「已核 / 待核」与分类（dev-board#2472，知识库方案 A）：状态记在笔记 front-matter 的 {@code awd-*}
 * 属性里（Obsidian 1.4+ 当作普通属性显示，不改存储格式）。没有这些属性的笔记（Obsidian 里写的、早先存入的）
 * 一律算「待核」。纯函数，不碰磁盘。
 */
public final class VaultReview {

    public static final String CATEGORY = "awd-category";
    public static final String REVIEW = "awd-review";
    public static final String SAVED_BY = "awd-saved-by";
    public static final String SAVED_BY_NAME = "awd-saved-by-name";
    public static final String SAVED_AT = "awd-saved-at";
    public static final String CHECKED_BY = "awd-checked-by";
    public static final String CHECKED_BY_NAME = "awd-checked-by-name";
    public static final String CHECKED_AT = "awd-checked-at";
    public static final String SOURCE = "awd-source";
    public static final String SOURCE_FILE = "awd-source-file";
    public static final String SOURCE_PROJECT = "awd-source-project";
    /** Same for a file on every computer, unlike the two ids above (dev-board#2801). A note drawn from several files lists them, comma-separated. */
    public static final String SOURCE_UID = "awd-source-uid";
    public static final String NAMES_REPLACED = "awd-names-replaced";

    public static final String CHECKED = "checked";
    public static final String PENDING = "pending";

    /** 三栏分类：范本 / 办案指引 / 备忘录；其余为 other。 */
    public static final String TEMPLATE = "template";
    public static final String GUIDE = "guide";
    public static final String MEMO = "memo";
    public static final String OTHER = "other";

    private VaultReview() {
    }

    /** front-matter 里的 {@code key: value}（只取单行标量，去引号）。没有 front-matter 返回空表。 */
    public static Map<String, String> props(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        if (text == null) return out;
        int len = VaultLinks.frontMatterLength(text);
        if (len == 0) return out;
        String fm = text.substring(text.indexOf('\n') + 1, len);
        for (String line : fm.split("\n")) {
            if (line.startsWith(" ") || line.startsWith("\t") || line.startsWith("-")) continue;
            int c = line.indexOf(':');
            if (c <= 0) continue;
            String key = line.substring(0, c).trim();
            String value = unquote(line.substring(c + 1).trim());
            out.put(key, value);
        }
        return out;
    }

    /**
     * 写入或替换 front-matter 属性（value 为 null = 删除该属性）；其余 front-matter 行与正文原样保留。
     * 没有 front-matter 时新建一段。
     */
    public static String withProps(String text, Map<String, String> set) {
        String body = text == null ? "" : text;
        int len = VaultLinks.frontMatterLength(body);
        StringBuilder fm = new StringBuilder();
        Map<String, String> pending = new LinkedHashMap<>(set);
        String rest;
        if (len > 0) {
            int firstNl = body.indexOf('\n');
            String inner = body.substring(firstNl + 1, len);
            // inner 以结束行 --- 结尾；逐行重写，遇到要改的键就替换
            String[] lines = inner.split("\n", -1);
            int end = lines.length - 1;
            while (end >= 0 && !lines[end].trim().equals("---") && !lines[end].trim().equals("...")) end--;
            for (int i = 0; i < end; i++) {
                String line = lines[i];
                int c = line.indexOf(':');
                String key = c > 0 && !line.startsWith(" ") && !line.startsWith("\t") ? line.substring(0, c).trim() : null;
                if (key != null && pending.containsKey(key)) {
                    String v = pending.remove(key);
                    if (v != null) fm.append(key).append(": ").append(quote(v)).append('\n');
                    continue;
                }
                fm.append(line).append('\n');
            }
            rest = body.substring(len);
        } else {
            rest = body;
        }
        for (Map.Entry<String, String> e : pending.entrySet()) {
            if (e.getValue() != null) fm.append(e.getKey()).append(": ").append(quote(e.getValue())).append('\n');
        }
        return "---\n" + fm + "---\n" + rest;
    }

    /** 在 front-matter 之后（没有就在最前面）插入一段，例如存入时的 AI 摘要。 */
    public static String insertAfterProps(String text, String block) {
        String body = text == null ? "" : text;
        int len = VaultLinks.frontMatterLength(body);
        String rest = body.substring(len).replaceFirst("^\\r?\\n", "");
        return body.substring(0, len) + (len > 0 && !body.substring(0, len).endsWith("\n") ? "\n" : "") + block + "\n\n" + rest;
    }

    /**
     * 去掉正文开头的空行（仅含空格/制表符的空行；保留首行非空正文前的缩进，dev-board#2018）。
     * 若原文本自带 front-matter，则保留 front-matter 并去掉其后的空首行。
     */
    public static String stripLeadingBlankLines(String text) {
        if (text == null || text.isEmpty()) return "";
        int fmLen = VaultLinks.frontMatterLength(text);
        if (fmLen > 0) {
            return text.substring(0, fmLen) + trimLeadingBlankLines(text.substring(fmLen));
        }
        return trimLeadingBlankLines(text);
    }

    private static String trimLeadingBlankLines(String s) {
        int i = 0;
        int n = s.length();
        while (i < n) {
            int j = i;
            while (j < n && (s.charAt(j) == ' ' || s.charAt(j) == '\t')) j++;
            if (j < n && s.charAt(j) == '\r') j++;
            if (j < n && s.charAt(j) == '\n') {
                i = j + 1;
            } else {
                break;
            }
        }
        return i == 0 ? s : s.substring(i);
    }

    public static boolean isChecked(Map<String, String> props) {
        return CHECKED.equals(props.get(REVIEW));
    }

    /** 分类：属性优先；否则看最上层文件夹名（整理出来的或 Obsidian 里已有的「范本」「Templates」等）。 */
    public static String category(String path, Map<String, String> props) {
        String c = props.get(CATEGORY);
        if (TEMPLATE.equals(c) || GUIDE.equals(c) || MEMO.equals(c)) return c;
        String p = path == null ? "" : path.toLowerCase(Locale.ROOT);
        int slash = p.indexOf('/');
        String top = slash < 0 ? "" : p.substring(0, slash);
        if (top.isEmpty()) return OTHER;
        if (top.contains("范本") || top.contains("模板") || top.contains("templat")) return TEMPLATE;
        if (top.contains("指引") || top.contains("指南") || top.contains("流程") || top.contains("guide")
                || top.contains("playbook")) return GUIDE;
        if (top.contains("备忘") || top.contains("意见") || top.contains("memo")) return MEMO;
        return OTHER;
    }

    /** 存入时分类要放的文件夹名（按界面语言取一次，之后靠 front-matter 分类，不靠文件夹名）。 */
    public static String folderFor(String category, boolean english) {
        return switch (category == null ? "" : category) {
            case TEMPLATE -> english ? "Templates" : "范本";
            case GUIDE -> english ? "Practice guides" : "办案指引";
            case MEMO -> english ? "Memos" : "备忘录";
            default -> "";
        };
    }

    /**
     * 能不能把这篇标为已核（dev-board#2472，GM 2026-12-17 确认）：
     * 个人知识库只有本人，可以标自己的；团队知识库只有 OWNER/ADMIN 能标，且永远不能标自己存入的。
     */
    public static boolean canCheck(boolean teamVault, String myRole, String me, Map<String, String> props) {
        if (isChecked(props)) return false;
        if (!teamVault) return true;
        if (me == null || me.isBlank()) return false;
        if (!isReviewerRole(myRole)) return false;
        String savedBy = props.get(SAVED_BY);
        return savedBy == null || !savedBy.equals(me);
    }

    public static boolean isReviewerRole(String role) {
        if (role == null) return false;
        String r = role.toUpperCase(Locale.ROOT);
        return r.equals("OWNER") || r.equals("ADMIN");
    }

    static String quote(String v) {
        String s = v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ");
        return "\"" + s + "\"";
    }

    static String unquote(String v) {
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
            return v.substring(1, v.length() - 1).replace("\\\"", "\"").replace("\\\\", "\\");
        }
        if (v.length() >= 2 && v.startsWith("'") && v.endsWith("'")) return v.substring(1, v.length() - 1).replace("''", "'");
        return v;
    }
}
