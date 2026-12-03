// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * 内存里的 vault 链接索引：文件清单 + 每篇笔记解析出的链接与标签。
 *
 * 解析规则对齐 Obsidian：大小写不敏感；{@code [[名字]]} 先按文件名匹配（无扩展名补 .md），
 * 目标带 / 时按路径后缀匹配；多处同名时依次取「vault 根相对路径完全一致」「与源笔记同一文件夹」
 * 「路径层级最浅」「字典序最小」。链接的反查（反向链接、未解析链接）在查询时现算，
 * 这样新增文件让旧的悬空链接变成可解析时无需额外失效逻辑。
 *
 * 路径一律是 vault 根相对、以 / 分隔的字符串。非线程安全，由 {@link VaultService} 串行访问。
 */
public final class VaultLinkIndex {

    public record Note(List<VaultLinks.WikiLink> links, List<String> tags) {}

    /** 一条反向链接：哪篇笔记、第几行、那一行的文字。 */
    public record Backlink(String source, int line, String context) {}

    private final Map<String, Note> notes = new HashMap<>();
    /** 小写文件名（含扩展名）→ 所有同名文件路径。 */
    private final Map<String, List<String>> byName = new HashMap<>();
    /** 全部路径有序：文件夹整体删除/改名时按前缀取区间，O(k log N)，不必扫全表。 */
    private final java.util.TreeSet<String> sorted = new java.util.TreeSet<>();

    public void clear() {
        notes.clear();
        byName.clear();
        sorted.clear();
    }

    /** 删掉 prefix 本身及其下的全部文件。 */
    public void removeUnder(String prefix) {
        remove(prefix);
        for (String p : new ArrayList<>(sorted.subSet(prefix + "/", prefix + "/\uffff"))) remove(p);
    }

    /** prefix 文件夹下的全部文件（有序）。 */
    public List<String> under(String prefix) {
        return new ArrayList<>(sorted.subSet(prefix + "/", prefix + "/\uffff"));
    }

    public int size() {
        return sorted.size();
    }

    /** 登记一个文件；.md 需同时给出正文用于解析链接，其余附件 content 传 null。 */
    public void put(String path, String content) {
        remove(path);
        byName.computeIfAbsent(baseName(path).toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(path);
        sorted.add(path);
        if (isNote(path)) {
            String text = content == null ? "" : content;
            notes.put(path, new Note(VaultLinks.parseLinks(text), VaultLinks.parseTags(text)));
        }
    }

    public void remove(String path) {
        String key = baseName(path).toLowerCase(Locale.ROOT);
        List<String> same = byName.get(key);
        if (same != null) {
            same.remove(path);
            if (same.isEmpty()) byName.remove(key);
        }
        notes.remove(path);
        sorted.remove(path);
    }

    public boolean contains(String path) {
        return sorted.contains(path);
    }

    /** 与 path 只差大小写的已登记文件（大小写不敏感的文件系统上它们是同一个文件）；没有返回 null。 */
    public String caseVariant(String path) {
        List<String> same = byName.get(baseName(path).toLowerCase(Locale.ROOT));
        if (same == null) return null;
        for (String p : same) if (!p.equals(path) && p.equalsIgnoreCase(path)) return p;
        return null;
    }

    public Note note(String path) {
        return notes.get(path);
    }

    public Collection<String> notePaths() {
        return notes.keySet();
    }

    /** 所有已登记文件（笔记+附件）。 */
    public List<String> allPaths() {
        return new ArrayList<>(sorted);
    }

    /** 把链接目标解析成文件路径；解析不到返回 null。 */
    public String resolve(String target, String sourcePath) {
        if (target == null) return null;
        String t = target.trim().replace('\\', '/');
        while (t.startsWith("/")) t = t.substring(1);
        if (t.isEmpty()) return null;
        String name = baseName(t).toLowerCase(Locale.ROOT);
        List<String> candidates = new ArrayList<>();
        addAll(candidates, byName.get(name));
        if (!name.endsWith(".md")) addAll(candidates, byName.get(name + ".md"));
        if (candidates.isEmpty()) return null;
        String tl = t.toLowerCase(Locale.ROOT);
        if (t.contains("/")) {
            candidates.removeIf(p -> !pathMatches(p.toLowerCase(Locale.ROOT), tl));
            if (candidates.isEmpty()) return null;
        }
        String srcDir = sourcePath == null ? "" : parent(sourcePath);
        candidates.sort(Comparator
                .comparing((String p) -> !isExactRootPath(p.toLowerCase(Locale.ROOT), tl))
                .thenComparing(p -> !parent(p).equalsIgnoreCase(srcDir))
                .thenComparingInt(p -> p.split("/").length)
                .thenComparing(p -> p));
        return candidates.get(0);
    }

    /**
     * 指向 path 的最短链接文本：文件名唯一时用文件名（笔记去掉 .md），否则用完整相对路径。
     * 与 Obsidian 默认「尽可能简短的形式」一致。
     */
    public String linkText(String path) {
        String base = baseName(path);
        List<String> same = byName.get(base.toLowerCase(Locale.ROOT));
        String text = (same != null && same.size() > 1) ? path : base;
        return isNote(text) ? text.substring(0, text.length() - 3) : text;
    }

    /** 所有链到 path 的笔记（按来源路径排序），带行号与该行文字。contents 提供来源原文用于摘取上下文。 */
    public List<Backlink> backlinks(String path, java.util.function.Function<String, String> contents) {
        List<Backlink> out = new ArrayList<>();
        for (String src : sortedNotes()) {
            if (src.equals(path)) continue;
            String text = null;
            for (VaultLinks.WikiLink l : notes.get(src).links()) {
                if (!path.equals(resolve(l.target(), src))) continue;
                if (text == null) text = contents.apply(src);
                out.add(new Backlink(src, lineOf(text, l.start()), lineText(text, l.start())));
            }
        }
        return out;
    }

    /** 未解析的链接：目标文字（原样）→ 引用它的笔记。 */
    public Map<String, List<String>> unresolved() {
        Map<String, List<String>> out = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (String src : sortedNotes()) {
            for (VaultLinks.WikiLink l : notes.get(src).links()) {
                if (resolve(l.target(), src) != null) continue;
                List<String> srcs = out.computeIfAbsent(l.target(), k -> new ArrayList<>());
                if (!srcs.contains(src)) srcs.add(src);
            }
        }
        return out;
    }

    /** 标签 → 带该标签的笔记数。 */
    public Map<String, Integer> tags() {
        Map<String, Integer> out = new TreeMap<>();
        for (Note n : notes.values()) for (String t : n.tags()) out.merge(t, 1, Integer::sum);
        return out;
    }

    /** 链到 moves 中任一旧路径的笔记（旧路径）。 */
    public List<String> notesLinkingTo(Map<String, String> moves) {
        List<String> out = new ArrayList<>();
        for (String src : sortedNotes()) {
            for (VaultLinks.WikiLink l : notes.get(src).links()) {
                if (moves.containsKey(resolve(l.target(), src))) {
                    out.add(src);
                    break;
                }
            }
        }
        return out;
    }

    /** 本索引套用 moves（旧路径→新路径）后的副本；只为计算新链接文本用。 */
    public VaultLinkIndex withMoves(Map<String, String> moves) {
        VaultLinkIndex copy = new VaultLinkIndex();
        for (List<String> paths : byName.values()) {
            for (String p : paths) copy.put(moves.getOrDefault(p, p), null);
        }
        return copy;
    }

    /**
     * 重命名/移动后改写一篇笔记里的链接：凡在旧状态下解析到 moves 中旧路径的链接，
     * 换成新状态下指向新路径的最短文本；#标题、|别名、! 嵌入保持原样。没有改动时返回原文。
     */
    public static String rewriteForMoves(String content, String sourceOldPath, VaultLinkIndex before,
                                         VaultLinkIndex after, Map<String, String> moves) {
        List<VaultLinks.WikiLink> links = VaultLinks.parseLinks(content);
        List<String> targets = new ArrayList<>(links.size());
        boolean changed = false;
        for (VaultLinks.WikiLink l : links) {
            String newPath = moves.get(before.resolve(l.target(), sourceOldPath));
            String nt = newPath == null ? null : after.linkText(newPath);
            if (nt != null && nt.equals(l.target())) nt = null;
            targets.add(nt);
            changed |= nt != null;
        }
        return changed ? VaultLinks.rewrite(content, links, targets) : content;
    }

    /** 名字或路径包含 query 的文件，供 [[ 补全：文件名前缀命中优先。 */
    public List<String> suggest(String query, int limit) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        Map<String, Integer> score = new LinkedHashMap<>();
        for (List<String> paths : byName.values()) {
            for (String p : paths) {
                String pl = p.toLowerCase(Locale.ROOT);
                String bl = baseName(pl);
                int s = q.isEmpty() ? 2 : bl.startsWith(q) ? 0 : bl.contains(q) ? 1 : pl.contains(q) ? 2 : -1;
                if (s >= 0) score.put(p, s * 10 + (isNote(p) ? 0 : 5));
            }
        }
        return score.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().thenComparing(Map.Entry.comparingByKey()))
                .limit(limit)
                .map(Map.Entry::getKey)
                .toList();
    }

    // ---- 小工具 ----

    static boolean isNote(String path) {
        return path.toLowerCase(Locale.ROOT).endsWith(".md");
    }

    static String baseName(String path) {
        int i = path.lastIndexOf('/');
        return i < 0 ? path : path.substring(i + 1);
    }

    static String parent(String path) {
        int i = path.lastIndexOf('/');
        return i < 0 ? "" : path.substring(0, i);
    }

    private List<String> sortedNotes() {
        return notes.keySet().stream().sorted().toList();
    }

    private static boolean pathMatches(String pathLower, String targetLower) {
        return isExactRootPath(pathLower, targetLower)
                || pathLower.endsWith("/" + targetLower) || pathLower.endsWith("/" + targetLower + ".md");
    }

    private static boolean isExactRootPath(String pathLower, String targetLower) {
        return pathLower.equals(targetLower) || pathLower.equals(targetLower + ".md");
    }

    private static void addAll(List<String> into, List<String> from) {
        if (from == null) return;
        for (String p : from) if (!into.contains(p)) into.add(p);
    }

    private static int lineOf(String text, int offset) {
        int line = 1;
        for (int i = 0; i < offset && i < text.length(); i++) if (text.charAt(i) == '\n') line++;
        return line;
    }

    private static String lineText(String text, int offset) {
        int s = text.lastIndexOf('\n', Math.max(0, offset - 1)) + 1;
        if (offset == 0) s = 0;
        int e = text.indexOf('\n', offset);
        String line = text.substring(s, e < 0 ? text.length() : e).trim();
        return line.length() > 200 ? line.substring(0, 200) + "…" : line;
    }
}
