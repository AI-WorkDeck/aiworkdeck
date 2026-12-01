// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Obsidian 语法的纯解析：{@code [[Note]]}、{@code [[Note|别名]]}、{@code [[Note#标题]]}、
 * {@code ![[image.png]]} 嵌入与 {@code #tag}（正文与 YAML front-matter 的 tags）。
 *
 * 与 Obsidian 一致：围栏代码块、行内代码、front-matter 里的 {@code [[..]]} 不算链接。
 * 只做解析与文本改写，不碰磁盘；解析目标到文件由 {@link VaultLinkIndex} 负责。
 */
public final class VaultLinks {

    private VaultLinks() {}

    /**
     * 一条 wiki 链接在原文中的位置与组成。target 不含 #heading / |alias。
     * aliasSep 是原文里的别名分隔符：表格里 Obsidian 写成 {@code \|}（转义竖线），改写时原样保留。
     */
    public record WikiLink(int start, int end, boolean embed, String target, String heading, String alias, String aliasSep) {
        /** 改写成指向 newTarget 的同形链接（保留 !、#标题、|别名及其分隔符）。 */
        String withTarget(String newTarget) {
            StringBuilder sb = new StringBuilder();
            if (embed) sb.append('!');
            sb.append("[[").append(newTarget);
            if (heading != null) sb.append('#').append(heading);
            if (alias != null) sb.append(aliasSep).append(alias);
            return sb.append("]]").toString();
        }
    }

    private static final Pattern WIKI = Pattern.compile("(!?)\\[\\[([^\\[\\]\\n]+?)\\]\\]");
    // Obsidian 标签：# 前是行首或空白；字符为字母/数字/_/-//；不能全是数字。
    private static final Pattern TAG = Pattern.compile("(?<![^\\s(])#([\\p{L}\\p{N}_/\\-]+)");
    private static final Pattern FENCE = Pattern.compile("^ {0,3}(`{3,}|~{3,})");
    private static final Pattern ATX_HEADING = Pattern.compile("^ {0,3}#{1,6}(\\s|$)");
    private static final Pattern THEMATIC_BREAK = Pattern.compile("^ {0,3}([-*_])( *\\1){2,} *$");
    private static final Pattern LIST_ITEM = Pattern.compile("^\\s*([-*+]|\\d+[.)])\\s");

    /**
     * 解析 wiki 链接：正文与 front-matter 属性里的都算（Obsidian 1.4+ 的属性链接，如 {@code related: "[[Note]]"}），
     * 围栏代码、缩进代码块、行内代码里的不算。
     */
    public static List<WikiLink> parseLinks(String text) {
        List<WikiLink> out = new ArrayList<>();
        if (text == null || text.isEmpty()) return out;
        String masked = maskNonProse(text, false);
        Matcher m = WIKI.matcher(masked);
        while (m.find()) {
            String inner = text.substring(m.start(2), m.end(2));
            String alias = null;
            String sep = "|";
            int bar = inner.indexOf('|');
            if (bar >= 0) {
                alias = inner.substring(bar + 1);
                if (bar > 0 && inner.charAt(bar - 1) == '\\') {
                    sep = "\\|";
                    bar--;
                }
                inner = inner.substring(0, bar);
            }
            String heading = null;
            int hash = inner.indexOf('#');
            if (hash >= 0) {
                heading = inner.substring(hash + 1);
                inner = inner.substring(0, hash);
            }
            String target = inner.trim();
            // [[#标题]] 是本页内链接，不指向别的文件。
            if (target.isEmpty()) continue;
            out.add(new WikiLink(m.start(), m.end(), !m.group(1).isEmpty(), target, heading, alias, sep));
        }
        return out;
    }

    /** 正文 #tag 与 front-matter tags（小写去重，保持出现顺序）。 */
    public static List<String> parseTags(String text) {
        Set<String> tags = new LinkedHashSet<>();
        if (text == null || text.isEmpty()) return new ArrayList<>();
        tags.addAll(frontMatterTags(text));
        Matcher m = TAG.matcher(maskNonProse(text, true));
        while (m.find()) {
            String t = m.group(1);
            if (t.chars().allMatch(Character::isDigit)) continue;
            tags.add(t.toLowerCase(Locale.ROOT));
        }
        return new ArrayList<>(tags);
    }

    /**
     * 按给定替换表改写原文里的链接，未出现在 replacements 中的链接原样保留。
     * replacements 与 links 一一对应（null 表示不改）。
     */
    static String rewrite(String text, List<WikiLink> links, List<String> newTargets) {
        StringBuilder sb = new StringBuilder(text.length() + 32);
        int pos = 0;
        for (int i = 0; i < links.size(); i++) {
            String nt = newTargets.get(i);
            if (nt == null) continue;
            WikiLink l = links.get(i);
            sb.append(text, pos, l.start()).append(l.withTarget(nt));
            pos = l.end();
        }
        sb.append(text, pos, text.length());
        return sb.toString();
    }

    /** front-matter 的长度（含结尾 --- 行）；没有 front-matter 返回 0。 */
    static int frontMatterLength(String text) {
        if (!text.startsWith("---")) return 0;
        int firstNl = text.indexOf('\n');
        if (firstNl < 0 || !text.substring(0, firstNl).trim().equals("---")) return 0;
        int pos = firstNl + 1;
        while (pos < text.length()) {
            int nl = text.indexOf('\n', pos);
            String line = nl < 0 ? text.substring(pos) : text.substring(pos, nl);
            String tl = line.trim();
            if (tl.equals("---") || tl.equals("...")) return nl < 0 ? text.length() : nl + 1;
            if (nl < 0) break;
            pos = nl + 1;
        }
        return 0;
    }

    /** 解析 front-matter 里的 tags: [a, b] / tags: a / 多行 - a 列表（不引入 YAML 库，覆盖 Obsidian 常见写法）。 */
    static List<String> frontMatterTags(String text) {
        List<String> out = new ArrayList<>();
        int len = frontMatterLength(text);
        if (len == 0) return out;
        String[] lines = text.substring(0, len).split("\\r?\\n");
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            String key = line.replaceFirst("^\\s+", "");
            if (!(key.startsWith("tags:") || key.startsWith("tag:")) || line.startsWith(" ")) continue;
            String rest = key.substring(key.indexOf(':') + 1).trim();
            if (!rest.isEmpty()) {
                rest = rest.replaceAll("^\\[|\\]$", "");
                for (String part : rest.split("[,\\s]+")) addTag(out, part);
            } else {
                for (int j = i + 1; j < lines.length; j++) {
                    String item = lines[j].trim();
                    if (!item.startsWith("-")) break;
                    addTag(out, item.substring(1));
                }
            }
        }
        return out;
    }

    private static void addTag(List<String> out, String raw) {
        String t = raw.trim().replaceAll("^[\"']|[\"']$", "");
        if (t.startsWith("#")) t = t.substring(1);
        if (!t.isEmpty() && !t.equals("---")) out.add(t.toLowerCase(Locale.ROOT));
    }

    /**
     * 把 front-matter、围栏代码块与行内代码替换成等长空格，保证偏移量不变。
     * 换行保留，便于行级规则（标签、围栏）继续工作。
     */
    static String maskNonProse(String text, boolean maskFrontMatter) {
        char[] c = text.toCharArray();
        int fm = frontMatterLength(text);
        if (maskFrontMatter) blank(c, 0, fm);
        int pos = fm;
        String fence = null;
        int fenceStart = -1;
        // CommonMark：缩进代码块不能打断段落；文首、空行、ATX 标题、分隔线、围栏结束之后都可以开始
        boolean canStartCode = true;
        boolean inIndentedCode = false;
        boolean inList = false;
        while (pos < text.length()) {
            int nl = text.indexOf('\n', pos);
            int lineEnd = nl < 0 ? text.length() : nl;
            String line = text.substring(pos, lineEnd);
            Matcher fm2 = FENCE.matcher(line);
            boolean blankLine = line.isBlank();
            if (fence == null) {
                // CommonMark 缩进代码块：4 个空格或制表符开头、前面是空行（不能打断段落），列表里的缩进是列表内容
                boolean indented = line.startsWith("    ") || line.startsWith("\t");
                if (!blankLine && indented && !inList && (canStartCode || inIndentedCode)) {
                    inIndentedCode = true;
                    blank(c, pos, lineEnd);
                    canStartCode = true;
                } else if (fm2.find()) {
                    inIndentedCode = false;
                    fence = fm2.group(1);
                    fenceStart = pos;
                    canStartCode = false;
                } else {
                    if (!blankLine) inIndentedCode = false;
                    if (LIST_ITEM.matcher(line).find()) inList = true;
                    else if (!blankLine && !indented) inList = false;
                    maskInlineCode(c, pos, lineEnd);
                    canStartCode = blankLine || ATX_HEADING.matcher(line).find() || THEMATIC_BREAK.matcher(line).matches();
                }
            } else if (fm2.find() && fm2.group(1).charAt(0) == fence.charAt(0)
                    && fm2.group(1).length() >= fence.length() && line.trim().equals(fm2.group(1))) {
                blank(c, fenceStart, lineEnd);
                fence = null;
                canStartCode = true;
            }
            if (nl < 0) break;
            pos = nl + 1;
        }
        if (fence != null) blank(c, fenceStart, text.length());
        return new String(c);
    }

    private static void maskInlineCode(char[] c, int from, int to) {
        int i = from;
        while (i < to) {
            if (c[i] != '`') { i++; continue; }
            int run = 0;
            while (i + run < to && c[i + run] == '`') run++;
            int close = findRun(c, i + run, to, run);
            if (close < 0) { i += run; continue; }
            blank(c, i, close + run);
            i = close + run;
        }
    }

    private static int findRun(char[] c, int from, int to, int run) {
        int i = from;
        while (i < to) {
            if (c[i] != '`') { i++; continue; }
            int r = 0;
            while (i + r < to && c[i + r] == '`') r++;
            if (r == run) return i;
            i += r;
        }
        return -1;
    }

    private static void blank(char[] c, int from, int to) {
        for (int i = from; i < to && i < c.length; i++) {
            if (c[i] != '\n' && c[i] != '\r') c[i] = ' ';
        }
    }
}
