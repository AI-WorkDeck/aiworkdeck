// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** When a note is certainly a copy of a file kept from the AI (dev-board#2801). */
public class VaultAiMarksTest {

    private static final LocalDateTime CREATED = LocalDateTime.of(2026, 12, 20, 9, 0);
    private static final String BEFORE = at(CREATED.minusDays(1)), AFTER = at(CREATED.plusDays(1));

    public static VaultAiMarks nothing() {
        return keeping();
    }

    public static VaultAiMarks keeping(String... uids) {
        VaultAiMarks marks = mock(VaultAiMarks.class);
        when(marks.current()).thenReturn(new VaultAiMarks.Marks(Set.of(uids), Set.of(), Map.of(), null));
        when(marks.onDisk()).thenReturn(path -> false);
        return marks;
    }

    @Test void theUidDecidesAloneWhenANoteHasOne() {
        assertTrue(blocks("lin", VaultReview.SOURCE_UID, "u1"));
        assertFalse(blocks("lin", VaultReview.SOURCE_UID, "u2", VaultReview.SOURCE_FILE, "7", VaultReview.SOURCE_PROJECT, "3",
                VaultReview.SOURCE, "合同.docx"), "the same ids on another computer are another file");
    }

    @Test void aNoteDrawnFromSeveralFilesIsACopyOfEachOfThem() {
        assertTrue(blocks("lin", VaultReview.SOURCE_UID, "u0,u1"));
        assertFalse(blocks("lin", VaultReview.SOURCE_UID, "u0,u2"));
    }

    @Test void idsAloneAreNotEnough() {
        String[] ids = {VaultReview.SOURCE_FILE, "7", VaultReview.SOURCE_PROJECT, "3"};
        assertFalse(blocks("lin", ids));
        assertTrue(blocks("lin", with(ids, VaultReview.SOURCE, "项目 / 文件夹 / 合同.docx")));
        assertFalse(blocks("lin", with(ids, VaultReview.SOURCE, "别的合同.docx")));
        assertTrue(blocks("lin", with(ids, VaultReview.SAVED_BY, "lin", VaultReview.SAVED_AT, AFTER)), "renamed since, saved by me");
        assertFalse(blocks("lin", with(ids, VaultReview.SAVED_BY, "lin", VaultReview.SAVED_AT, BEFORE)), "older than the file");
        assertFalse(blocks("lin", with(ids, VaultReview.SAVED_BY, "wang", VaultReview.SAVED_AT, AFTER)));
        assertFalse(blocks(null, with(ids, VaultReview.SAVED_AT, AFTER)), "signed out: nobody's ids");
        assertFalse(blocks("lin", VaultReview.SOURCE_FILE, "7", VaultReview.SOURCE_PROJECT, "4", VaultReview.SOURCE, "合同.docx"));
    }

    @Test void theSameBytesAreTheSameFile() {
        VaultAiMarks.Marks marks = marks("lin");
        assertTrue(marks.blocks(note("原文", "hash")));
        assertFalse(marks.blocks(note("原文", "other")));
    }

    @Test void equalMarksKeepTheSearchIndex() {
        assertEquals(marks("lin"), marks("lin"));
    }

    private static VaultService.NoteView note(String content, String revision) {
        return new VaultService.NoteView("a.md", content, revision, java.util.List.of(), java.util.List.of(), false, null);
    }

    private static VaultAiMarks.Marks marks(String me) {
        return new VaultAiMarks.Marks(Set.of("u1"), Set.of("hash"), new java.util.HashMap<>(Map.of(7L, new VaultAiMarks.Origin(3L, "合同.docx", CREATED))), me);
    }

    private static boolean blocks(String me, String... props) {
        Map<String, String> set = new LinkedHashMap<>();
        for (int i = 0; i < props.length; i += 2) set.put(props[i], props[i + 1]);
        return marks(me).blocks(note(VaultReview.withProps("正文", set), "other"));
    }

    private static String[] with(String[] ids, String... more) {
        return java.util.stream.Stream.of(ids, more).flatMap(java.util.Arrays::stream).toArray(String[]::new);
    }

    private static String at(LocalDateTime time) {
        return Instant.from(time.atZone(ZoneId.systemDefault())).toString();
    }
}
