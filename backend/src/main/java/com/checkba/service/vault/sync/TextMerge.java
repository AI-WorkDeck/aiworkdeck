// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault.sync;

import org.eclipse.jgit.diff.RawText;
import org.eclipse.jgit.diff.RawTextComparator;
import org.eclipse.jgit.merge.MergeAlgorithm;
import org.eclipse.jgit.merge.MergeChunk;
import org.eclipse.jgit.merge.MergeResult;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Markdown 的按行三方合并（JGit {@link MergeAlgorithm}，与版本记录的合并同一套算法）。
 * 两边改了不同的行 → 干净合并；改了同一处 → conflict=true，调用方保留对方版本并把本地另存冲突副本，
 * 不往律师的笔记里写 {@code <<<<<<<} 标记。
 */
public final class TextMerge {

    private TextMerge() {}

    public record Result(String text, boolean conflict) {}

    public static Result merge3(String base, String ours, String theirs) {
        String b = base == null ? "" : base;
        String o = ours == null ? "" : ours;
        String t = theirs == null ? "" : theirs;
        if (o.equals(t)) return new Result(o, false);
        if (o.equals(b)) return new Result(t, false);
        if (t.equals(b)) return new Result(o, false);

        List<List<String>> seqs = List.of(lines(b), lines(o), lines(t));
        MergeResult<RawText> result = new MergeAlgorithm().merge(RawTextComparator.DEFAULT,
                raw(b), raw(o), raw(t));
        if (result.containsConflicts()) return new Result(t, true);
        StringBuilder sb = new StringBuilder(Math.max(o.length(), t.length()) + 64);
        for (MergeChunk chunk : result) {
            List<String> seq = seqs.get(chunk.getSequenceIndex());
            for (int i = chunk.getBegin(); i < chunk.getEnd(); i++) sb.append(seq.get(i));
        }
        return new Result(sb.toString(), false);
    }

    /** 按行切分并保留行尾，与 RawText 的行编号一致（最后一行可以没有换行）。 */
    static List<String> lines(String s) {
        List<String> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '\n') {
                out.add(s.substring(start, i + 1));
                start = i + 1;
            }
        }
        if (start < s.length()) out.add(s.substring(start));
        return out;
    }

    private static RawText raw(String s) {
        return new RawText(s.getBytes(StandardCharsets.UTF_8));
    }
}
