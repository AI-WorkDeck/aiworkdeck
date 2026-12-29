// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ocr;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class OcrResultCacheTest {
    private static final long CASE = 1, OTHER = 2;
    private static final byte[] SCAN = {7, 7, 7};

    @TempDir Path dir;

    @Test
    void sameBytesAndVariantHitDifferentBytesOrVariantMiss() {
        OcrResultCache cache = new OcrResultCache(dir, 10);
        cache.put(CASE, new byte[]{1, 2, 3}, "cloud-layout", "{\"pages\":[1]}");
        assertEquals("{\"pages\":[1]}", cache.get(CASE, new byte[]{1, 2, 3}, "cloud-layout"));
        assertNull(cache.get(CASE, new byte[]{1, 2, 4}, "cloud-layout"), "content changed: recognize again");
        assertNull(cache.get(CASE, new byte[]{1, 2, 3}, "local-layout"), "route is part of the key");
    }

    @Test
    void oldestEntriesAreEvictedBeyondTheCap() throws Exception {
        OcrResultCache cache = new OcrResultCache(dir, 2);
        cache.put(CASE, new byte[]{1}, "v", "a");
        Thread.sleep(20);
        cache.put(CASE, new byte[]{2}, "v", "b");
        Thread.sleep(20);
        cache.put(CASE, new byte[]{3}, "v", "c");
        assertNull(cache.get(CASE, new byte[]{1}, "v"));
        assertEquals("b", cache.get(CASE, new byte[]{2}, "v"));
        assertEquals("c", cache.get(CASE, new byte[]{3}, "v"));
        assertEquals(2, entries().size());
    }

    @Test
    void unreadableCacheIsAMissNotAFailure() throws Exception {
        OcrResultCache cache = new OcrResultCache(dir, 10);
        cache.put(CASE, new byte[]{9}, "v", "ok");
        Files.write(entries().get(0), new byte[]{0, 1, 2});
        assertNull(cache.get(CASE, new byte[]{9}, "v"));
        assertNull(new OcrResultCache(dir.resolve("missing/deeper"), 10).get(CASE, new byte[]{9}, "v"));
    }

    @Test
    void variantCannotEscapeTheCacheDirectory() {
        OcrResultCache cache = new OcrResultCache(dir, 10);
        assertThrows(IllegalArgumentException.class, () -> cache.put(CASE, new byte[]{1}, "../x", "a"));
    }

    @Test
    void whatOnlyTheDeletedCaseUsedGoesWithIt() throws Exception {
        OcrResultCache cache = new OcrResultCache(dir, 10);
        cache.put(CASE, SCAN, "cloud-layout", "a");
        cache.put(CASE, SCAN, "local-text", "b");
        cache.put(OTHER, new byte[]{8}, "cloud-layout", "c");

        cache.release(CASE);

        assertEquals(1, entries().size(), "the deleted case's recognized text is still on the disk");
        assertEquals("c", cache.get(OTHER, new byte[]{8}, "cloud-layout"));
        assertNoTrace(CASE);
        cache.release(CASE); // a second pass has nothing to do and does not fail
    }

    @Test
    void aScanInTwoCasesStaysUntilBothAreGone() throws Exception {
        OcrResultCache cache = new OcrResultCache(dir, 10);
        cache.put(CASE, SCAN, "v", "text");
        assertEquals("text", cache.get(OTHER, SCAN, "v")); // the other case only ever read it

        cache.release(CASE);
        assertEquals("text", cache.get(OTHER, SCAN, "v"), "deleting one case took the other's result");

        cache.release(OTHER);
        assertTrue(entries().isEmpty());
    }

    @Test
    void anEntryThatCannotBeDeletedIsReportedSoThatItIsTriedAgain() throws Exception {
        OcrResultCache cache = new OcrResultCache(dir, 10);
        cache.put(CASE, SCAN, "v", "text");
        Path entry = entries().get(0);
        byte[] text = Files.readAllBytes(entry);
        Files.delete(entry);
        Files.createDirectory(entry);
        Files.write(entry.resolve("in-the-way"), text);

        assertThrows(java.io.IOException.class, () -> cache.release(CASE));

        Files.delete(entry.resolve("in-the-way"));
        Files.delete(entry);
        Files.write(entry, text);
        cache.release(CASE);
        assertTrue(entries().isEmpty(), "the second try no longer knew what belonged to the case");
    }

    @Test
    void oneEntryThatCannotBeDeletedDoesNotKeepTheOthers() throws Exception {
        OcrResultCache cache = new OcrResultCache(dir, 10);
        for (byte n = 1; n <= 6; n++) cache.put(CASE, new byte[]{n}, "v", "text");
        Path stuck = entries().get(0);
        Files.delete(stuck);
        Files.createDirectories(stuck.resolve("in-the-way"));

        assertThrows(java.io.IOException.class, () -> cache.release(CASE));

        assertEquals(java.util.List.of(stuck), entries());
    }

    @Test
    void aLinkInPlaceOfTheRecordIsNotFollowed() throws Exception {
        Path outside = Files.createDirectories(dir.resolve("somewhere-else")), theirs = Files.write(outside.resolve("theirs"), new byte[]{1});
        Files.createDirectories(dir.resolve("used-by"));
        Files.createSymbolicLink(dir.resolve("used-by").resolve(Long.toString(CASE)), outside);
        new OcrResultCache(dir, 10).release(CASE);
        assertTrue(Files.exists(theirs));
    }

    @Test
    void whatWasReadLastIsEvictedLast() throws Exception {
        OcrResultCache cache = new OcrResultCache(dir, 2);
        cache.put(CASE, new byte[]{1}, "v", "a");
        age(entries().get(0), 2);
        cache.put(CASE, new byte[]{2}, "v", "b");
        for (Path entry : entries()) if (Files.getLastModifiedTime(entry).toInstant().isAfter(java.time.Instant.now().minusSeconds(3600))) age(entry, 1);
        assertEquals("a", cache.get(CASE, new byte[]{1}, "v"));
        cache.put(CASE, new byte[]{3}, "v", "c");
        assertEquals("a", cache.get(CASE, new byte[]{1}, "v"));
        assertNull(cache.get(CASE, new byte[]{2}, "v"));
    }

    @Test
    void whatCannotBeTiedToTheCaseIsNotKept() throws Exception {
        Files.write(dir.resolve("used-by"), new byte[]{1}); // the record of who uses it cannot be written
        OcrResultCache cache = new OcrResultCache(dir, 10);
        cache.put(CASE, SCAN, "v", "text");
        assertTrue(entries().isEmpty());
    }

    @Test
    void entriesFromBeforeAreKeptWhileInUseAndDroppedAfterAMonth() throws Exception {
        OcrResultCache cache = new OcrResultCache(dir, 10);
        Path unused = legacy(new byte[]{1}, 30), recent = legacy(new byte[]{2}, 29);
        legacy(new byte[]{3}, 31);
        assertEquals("old", cache.get(CASE, new byte[]{3}, "v")); // used again, and now known to be CASE's

        cache.sweep(id -> true);

        assertFalse(Files.exists(unused));
        assertTrue(Files.exists(recent), "unused for less than a month");
        assertEquals("old", cache.get(CASE, new byte[]{3}, "v"));
    }

    @Test
    void anEntryOfACaseThatStillExistsHasNoTimeLimit() throws Exception {
        OcrResultCache cache = new OcrResultCache(dir, 10);
        cache.put(CASE, SCAN, "v", "text");
        age(entries().get(0), 400);
        cache.sweep(id -> true);
        assertEquals("text", cache.get(CASE, SCAN, "v"));
    }

    @Test
    void theSweepCatchesUpWithACaseThatIsGone() throws Exception {
        OcrResultCache cache = new OcrResultCache(dir, 10);
        cache.put(CASE, SCAN, "v", "written after the case was deleted");
        cache.put(OTHER, new byte[]{8}, "v", "alive");
        cache.sweep(id -> id == OTHER);
        assertEquals(1, entries().size());
        assertEquals("alive", cache.get(OTHER, new byte[]{8}, "v"));
        assertNoTrace(CASE);
    }

    @Test
    void theSweepRemovesHalfWrittenFilesOfAnEarlierRun() throws Exception {
        OcrResultCache cache = new OcrResultCache(dir, 10);
        Path left = Files.write(dir.resolve("put-1.tmp"), new byte[]{1}), now = Files.write(dir.resolve("put-2.tmp"), new byte[]{1});
        age(left, 2);
        cache.sweep(id -> true);
        assertFalse(Files.exists(left));
        assertTrue(Files.exists(now), "may still be being written");
    }

    @Test
    void anEvictedEntryLeavesNoRecordBehind() throws Exception {
        OcrResultCache cache = new OcrResultCache(dir, 1);
        cache.put(CASE, SCAN, "v", "a");
        age(entries().get(0), 1);
        cache.put(OTHER, new byte[]{8}, "v", "b");
        assertEquals(1, entries().size());
        assertNoTrace(CASE);
    }

    private java.util.List<Path> entries() throws java.io.IOException {
        try (var files = Files.list(dir)) { return files.filter(p -> p.toString().endsWith(".json.gz")).toList(); }
    }

    /** An entry as the previous version wrote it: nothing says whose it is. */
    private Path legacy(byte[] scan, int daysAgo) throws Exception {
        Path other = Files.createDirectories(dir.resolve("before"));
        new OcrResultCache(other, 10).put(CASE, scan, "v", "old");
        try (var files = Files.list(other)) {
            Path made = files.filter(p -> p.toString().endsWith(".json.gz")).findFirst().orElseThrow();
            Path entry = Files.move(made, dir.resolve(made.getFileName()));
            age(entry, daysAgo);
            return entry;
        }
    }

    private static void age(Path file, int days) throws java.io.IOException {
        Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.from(java.time.Instant.now().minus(java.time.Duration.ofDays(days))));
    }

    private void assertNoTrace(long id) throws java.io.IOException {
        try (var all = Files.walk(dir)) {
            assertEquals(java.util.List.of(), all.filter(Files::isRegularFile).filter(p -> p.getParent().endsWith(Long.toString(id))).toList());
        }
    }
}
