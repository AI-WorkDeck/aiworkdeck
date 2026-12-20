// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.extraction;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Pattern;

/** Deterministic section selection with a full outline and explicit source coverage. */
public final class PlaybookChunkService {
    public static final int MAX_DOCUMENT_CHARS = 2_000_000;
    private static final int CHUNK = 4000;
    private static final Pattern PROHIBITION = Pattern.compile("不得|禁止|严禁|不可|must not|shall not|prohibit|never", Pattern.CASE_INSENSITIVE);
    private static final Pattern CJK = Pattern.compile("[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}]+");
    private static final Pattern HEADING = Pattern.compile("(?m)^(?:#{1,6}\\s+|第[^\\r\\n]{1,20}条|(?:Article|Section|Clause)\\s+\\d+|\\d+(?:\\.\\d+)*[.)、]\\s*).{0,80}", Pattern.CASE_INSENSITIVE);
    public record Section(int index, int start, int end, String heading, String text) {}
    public record Selection(String text, int charsRead, int charsTotal, List<Integer> sectionsRead, int sectionsTotal) {}

    private PlaybookChunkService() {}

    public static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    public static String hash(String text) { return hash(text.getBytes(StandardCharsets.UTF_8)); }

    static List<Section> sections(String text) {
        List<Section> sections = new ArrayList<>();
        for (int start = 0; start < text.length();) {
            int end = Math.min(text.length(), start + CHUNK);
            int newline = text.lastIndexOf('\n', end - 1);
            if (end < text.length() && newline > start + CHUNK - 200) end = newline + 1;
            String part = text.substring(start, end);
            var match = HEADING.matcher(part);
            String heading = match.find() ? match.group().strip() : part.lines().filter(s -> !s.isBlank()).findFirst().orElse("").strip();
            if (heading.length() > 20) heading = heading.substring(0, 20);
            sections.add(new Section(sections.size() + 1, start, end, heading, part));
            start = end;
        }
        return sections;
    }

    public static Selection select(String text, String query, int budget) {
        List<Section> all = sections(text);
        if (text.length() <= budget) return new Selection(text, text.length(), text.length(),
                all.stream().map(Section::index).toList(), all.size());
        StringBuilder outline = new StringBuilder("Full section/chunk index (heading or opening text; character ranges are zero-based):\n");
        for (Section s : all) outline.append(s.index()).append(" [").append(s.start()).append('-').append(s.end())
                .append("] ").append(s.heading()).append('\n');
        Set<String> terms = new LinkedHashSet<>();
        Arrays.stream(query.toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+"))
                .filter(s -> s.length() >= 2).forEach(terms::add);
        var cjk = CJK.matcher(query);
        while (cjk.find()) {
            int[] points = cjk.group().codePoints().toArray();
            for (int i = 0; i + 1 < points.length; i++) terms.add(new String(points, i, 2));
        }
        List<Section> ranked = new ArrayList<>(all);
        Map<Integer, Integer> scores = new HashMap<>();
        for (Section section : all) scores.put(section.index(), score(section.text(), terms));
        ranked.sort(Comparator.<Section>comparingInt(s -> scores.get(s.index())).reversed().thenComparingInt(Section::index));
        int remaining = budget - outline.length() - 512;
        List<Section> chosen = new ArrayList<>();
        for (Section s : ranked) if (s.text().length() + 80 <= remaining) {
            chosen.add(s);
            remaining -= s.text().length() + 80;
        }
        chosen.sort(Comparator.comparingInt(Section::index));
        int read = chosen.stream().mapToInt(s -> s.end() - s.start()).sum();
        StringBuilder out = new StringBuilder("Playbook coverage: ").append(read).append('/').append(text.length())
                .append(" characters; sections read: ").append(chosen.stream().map(Section::index).toList())
                .append('/').append(all.size()).append(". Unselected sections were NOT read; do not claim full compliance.\n");
        out.append(outline);
        for (Section s : chosen) out.append("\n[section ").append(s.index()).append("; chars ").append(s.start())
                .append('-').append(s.end()).append("]\n").append(s.text());
        return new Selection(out.toString(), read, text.length(), chosen.stream().map(Section::index).toList(), all.size());
    }

    private static int score(String text, Set<String> terms) {
        int score = PROHIBITION.matcher(text).find() ? 100 : 0;
        String lower = text.toLowerCase(Locale.ROOT);
        for (String term : terms) if (lower.contains(term)) score += 10;
        return score;
    }
}
