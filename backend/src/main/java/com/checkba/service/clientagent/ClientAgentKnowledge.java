// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.clientagent;

import java.util.*;

/**
 * Keyword retrieval over the notes a lawyer published to a client agent (dev-board#1896). No embeddings: notes are
 * cut into heading/paragraph chunks and scored by the question's words (latin words, numbers and CJK bigrams),
 * weighted by how rare each word is across the chunks. Deterministic, so the desktop test chat and the case server
 * pick the same excerpts for the same question.
 */
public final class ClientAgentKnowledge {

    public record Doc(String path, String content) {}
    public record Chunk(String path, String heading, String text) {}
    public record Hit(Chunk chunk, double score) {}

    /** Publishing caps: what one agent may carry to the case server. */
    public static final int MAX_DOCS = 300;
    public static final int MAX_TOTAL_CHARS = 2_000_000;
    static final int CHUNK_CHARS = 1200;
    static final int CONTEXT_CHARS = 9000;
    static final int MAX_HITS = 6;

    private final List<Chunk> chunks;
    private final Map<String, Integer> df = new HashMap<>();

    public ClientAgentKnowledge(List<Doc> docs) {
        List<Chunk> all = new ArrayList<>();
        for (Doc d : docs == null ? List.<Doc>of() : docs) all.addAll(chunk(d));
        chunks = List.copyOf(all);
        for (Chunk c : chunks) for (String t : new HashSet<>(terms(c.path() + " " + c.heading() + " " + c.text()))) df.merge(t, 1, Integer::sum);
    }

    public int chunkCount() { return chunks.size(); }

    /** Best chunks for the question, within {@link #CONTEXT_CHARS}; empty when nothing shares a word with it. */
    public List<Hit> search(String question) {
        Set<String> q = new LinkedHashSet<>(terms(question));
        if (q.isEmpty() || chunks.isEmpty()) return List.of();
        int n = chunks.size();
        List<Hit> hits = new ArrayList<>();
        for (Chunk c : chunks) {
            String body = (c.text()).toLowerCase(Locale.ROOT);
            String title = (c.path() + " " + c.heading()).toLowerCase(Locale.ROOT);
            double s = 0;
            for (String t : q) {
                double idf = Math.log(1 + (double) n / df.getOrDefault(t, n));
                if (body.contains(t)) s += idf;
                if (title.contains(t)) s += idf * 0.5;
            }
            if (s > 0) hits.add(new Hit(c, s));
        }
        hits.sort(Comparator.comparingDouble(Hit::score).reversed());
        // A single shared bigram in a long question is noise: keep hits within reach of the best one.
        double floor = hits.isEmpty() ? 0 : hits.get(0).score() * 0.25;
        List<Hit> out = new ArrayList<>();
        int used = 0;
        for (Hit h : hits) {
            if (out.size() >= MAX_HITS || h.score() < floor) break;
            if (used + h.chunk().text().length() > CONTEXT_CHARS && !out.isEmpty()) continue;
            out.add(h); used += h.chunk().text().length();
        }
        return out;
    }

    /** Note titles (file names without .md), for the "what can you help with" outline. */
    public static List<String> titles(List<Doc> docs, int limit) {
        List<String> out = new ArrayList<>();
        for (Doc d : docs) { if (out.size() >= limit) break; out.add(title(d.path())); }
        return out;
    }

    public static String title(String path) {
        String p = path == null ? "" : path;
        String name = p.substring(p.lastIndexOf('/') + 1);
        return name.toLowerCase(Locale.ROOT).endsWith(".md") ? name.substring(0, name.length() - 3) : name;
    }

    static List<Chunk> chunk(Doc d) {
        String text = stripFrontMatter(d.content() == null ? "" : d.content()).replace("\r\n", "\n");
        List<Chunk> out = new ArrayList<>();
        String heading = title(d.path());
        StringBuilder buf = new StringBuilder();
        for (String para : text.split("\n\\s*\n")) {
            String p = para.strip();
            if (p.isEmpty()) continue;
            if (p.startsWith("#")) {
                String first = p.lines().findFirst().orElse("");
                if (buf.length() > 0) { out.add(new Chunk(d.path(), heading, buf.toString())); buf.setLength(0); }
                heading = first.replaceFirst("^#+\\s*", "");
            }
            while (p.length() > CHUNK_CHARS) {
                if (buf.length() > 0) { out.add(new Chunk(d.path(), heading, buf.toString())); buf.setLength(0); }
                out.add(new Chunk(d.path(), heading, p.substring(0, CHUNK_CHARS)));
                p = p.substring(CHUNK_CHARS);
            }
            if (buf.length() + p.length() + 2 > CHUNK_CHARS && buf.length() > 0) { out.add(new Chunk(d.path(), heading, buf.toString())); buf.setLength(0); }
            if (buf.length() > 0) buf.append("\n\n");
            buf.append(p);
        }
        if (buf.length() > 0) out.add(new Chunk(d.path(), heading, buf.toString()));
        return out;
    }

    private static String stripFrontMatter(String s) {
        if (!s.startsWith("---\n") && !s.startsWith("---\r\n")) return s;
        int end = s.indexOf("\n---", 3);
        if (end < 0) return s;
        int next = s.indexOf('\n', end + 1);
        return next < 0 ? "" : s.substring(next + 1);
    }

    /** Lower-cased latin words and numbers (2+ chars), plus CJK bigrams. Also used by the Team Vault AI retrieval. */
    public static List<String> terms(String s) {
        List<String> out = new ArrayList<>();
        if (s == null) return out;
        String lower = s.toLowerCase(Locale.ROOT);
        StringBuilder word = new StringBuilder();
        StringBuilder cjk = new StringBuilder();
        for (int i = 0; i <= lower.length(); i++) {
            char c = i < lower.length() ? lower.charAt(i) : ' ';
            boolean han = Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN;
            if (Character.isLetterOrDigit(c) && !han) word.append(c);
            else { if (word.length() >= 2) out.add(word.toString()); word.setLength(0); }
            if (han) cjk.append(c);
            else { addBigrams(cjk, out); cjk.setLength(0); }
        }
        return out;
    }

    private static void addBigrams(CharSequence run, List<String> out) {
        if (run.length() == 1) return;
        for (int i = 0; i + 1 < run.length(); i++) out.add(run.subSequence(i, i + 2).toString());
    }
}
