// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class RetainedOriginalStoreTest {
    @TempDir Path root;

    @Test void retainsExactFirstBytesAcrossSavesAndProcessRestart() throws Exception {
        Path source = Files.write(root.resolve("contract.docx"), new byte[]{0, 1, -1, 42});
        Path recovery = root.resolve("recovery");
        var store = new RetainedOriginalStore(recovery, 100);
        var first = store.retain("projects/7/loose/one/contract.docx", source);
        Files.writeString(source, "edited");
        var reopened = new RetainedOriginalStore(recovery, 100);
        assertEquals(first, reopened.retain("projects/7/loose/one/contract.docx", source));
        try (var input = reopened.open("projects/7/loose/one/contract.docx")) {
            assertArrayEquals(new byte[]{0, 1, -1, 42}, input.readAllBytes());
        }
        assertEquals("edited", Files.readString(source));
    }

    @Test void budgetFailureKeepsSourceAndNeverEvictsAnotherOriginal() throws Exception {
        var store = new RetainedOriginalStore(root.resolve("recovery"), 5);
        Path first = Files.writeString(root.resolve("one.docx"), "first");
        Path second = Files.writeString(root.resolve("two.xlsx"), "second");
        store.retain("one", first);
        assertThrows(IOException.class, () -> store.retain("two", second));
        assertEquals("second", Files.readString(second));
        assertNull(store.snapshot("two"));
        try (var input = store.open("one")) { assertEquals("first", new String(input.readAllBytes())); }
    }

    @Test void unavailableRecoveryStorageBlocksRetentionWithoutChangingSource() throws Exception {
        Path recovery = Files.writeString(root.resolve("recovery"), "blocked");
        Path source = Files.writeString(root.resolve("contract.pptx"), "original");
        assertThrows(IOException.class, () -> new RetainedOriginalStore(recovery, 100).retain("one", source));
        assertEquals("original", Files.readString(source));
    }

    @Test void rejectsCorruptRetainedBytesInsteadOfClaimingProtection() throws Exception {
        Path recovery = root.resolve("recovery");
        var store = new RetainedOriginalStore(recovery, 100);
        Path source = Files.writeString(root.resolve("contract.docx"), "original");
        store.retain("one", source);
        try (var paths = Files.walk(recovery)) {
            Path bytes = paths.filter(p -> p.getFileName().toString().equals("original.bin")).findFirst().orElseThrow();
            Files.writeString(bytes, "damaged!");
        }
        assertThrows(IOException.class, () -> store.retain("one", source));
        assertThrows(IOException.class, () -> store.open("one"));
        assertEquals("original", Files.readString(source));
    }

    @Test void identicalNamesAndChangedNamesDoNotMixFileIdentities() throws Exception {
        var store = new RetainedOriginalStore(root.resolve("recovery"), 100);
        Path source = Files.writeString(root.resolve("contract.docx"), "first");
        store.retain("projects/7/loose/one/contract.docx", source);
        Files.writeString(source, "second");
        store.retain("projects/8/loose/two/contract.docx", source);
        Path renamed = Files.move(source, root.resolve("renamed.docx.bak"));
        store.retain("projects/8/loose/two/contract.docx", renamed);
        try (var input = store.open("projects/7/loose/one/contract.docx")) { assertEquals("first", new String(input.readAllBytes())); }
        try (var input = store.open("projects/8/loose/two/contract.docx")) { assertEquals("second", new String(input.readAllBytes())); }
    }
    @Test void explicitDeletionChecksIdentityAndVersionAndNeverEvictsOtherEntries() throws Exception {
        var store = new RetainedOriginalStore(root.resolve("recovery"), 100);
        var file = Files.writeString(root.resolve("source"), "original");
        store.retain("one", file); store.retain("two", file);
        var entry = store.entries("one").get(0);
        assertThrows(IOException.class, () -> store.delete("two", entry.id(), entry.version()));
        assertFalse(store.delete("one", entry.id(), "old-version"));
        assertTrue(store.delete("one", entry.id(), entry.version()));
        assertNull(store.snapshot("one")); assertNotNull(store.snapshot("two"));
    }

    @Test void staleStagingIsDeletedOnlyAfterTheWriterReleasesTheSharedLock() throws Exception {
        var store = new RetainedOriginalStore(root.resolve("recovery"), 100);
        var created = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var writer = executor.submit(() -> store.locked(() -> {
                Path pending = Files.createDirectory(store.root().resolve(".pending-active"));
                Files.writeString(pending.resolve("original.bin"), "unfinished"); created.countDown();
                try { release.await(); } catch (InterruptedException e) { throw new IOException(e); }
                assertTrue(Files.exists(pending)); return null;
            }));
            assertTrue(created.await(5, java.util.concurrent.TimeUnit.SECONDS));
            var reader = executor.submit(() -> store.entries("one"));
            assertThrows(java.util.concurrent.TimeoutException.class, () -> reader.get(100, java.util.concurrent.TimeUnit.MILLISECONDS));
            release.countDown(); writer.get(5, java.util.concurrent.TimeUnit.SECONDS); reader.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertFalse(Files.exists(store.root().resolve(".pending-active")));
        } finally { release.countDown(); executor.shutdownNow(); }
    }

}
