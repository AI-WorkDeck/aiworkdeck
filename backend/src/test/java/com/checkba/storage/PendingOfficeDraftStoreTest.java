// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.storage;

import com.checkba.service.office.OfficePackageLoss;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PendingOfficeDraftStoreTest {
    @TempDir Path root;
    private static final String SOURCE = "0".repeat(64);
    private static final List<OfficePackageLoss.Finding> LOSS = List.of(new OfficePackageLoss.Finding("smartArt", 4, "1".repeat(64)));
    private final PendingOfficeDraftStore.Context context = new PendingOfficeDraftStore.Context(3, "file-one", "document-session");

    private PendingOfficeDraftStore store(long limit) { return new PendingOfficeDraftStore(new RetainedOriginalStore(root.resolve("recovery"), limit)); }

    @Test void durableDraftSurvivesReopeningAndDoesNotTouchItsSource() throws Exception {
        Path candidate = Files.write(root.resolve("export.docx"), new byte[]{0, -1, 42});
        var saved = store(100).write(context, candidate, SOURCE, LOSS, 1);
        var reopened = store(100);
        assertEquals(saved, reopened.latest(context));
        try (var input = reopened.open(context, saved.id())) { assertArrayEquals(new byte[]{0, -1, 42}, input.readAllBytes()); }
        assertArrayEquals(new byte[]{0, -1, 42}, Files.readAllBytes(candidate));
    }

    @Test void newerRevisionSurvivesALateOldRequestAndOldSaveAcknowledgement() throws Exception {
        var store = store(100);
        Path candidate = Files.writeString(root.resolve("export.docx"), "first");
        var first = store.write(context, candidate, SOURCE, LOSS, 1);
        Files.writeString(candidate, "latest");
        var latest = store.write(context, candidate, SOURCE, LOSS, 2);
        Files.writeString(candidate, "old");
        assertThrows(IOException.class, () -> store.write(context, candidate, SOURCE, LOSS, 1));
        assertFalse(store.complete(context, first.id(), first.sha256()));
        try (var input = store.open(context, latest.id())) { assertEquals("latest", new String(input.readAllBytes())); }
        assertTrue(store.complete(context, latest.id(), latest.sha256()));
        assertNull(store.latest(context));
    }

    @Test void repeatedRevisionOnlyAcknowledgesTheSameBytesAndSource() throws Exception {
        var store = store(100);
        Path candidate = Files.writeString(root.resolve("export.docx"), "first");
        var first = store.write(context, candidate, SOURCE, LOSS, 1);
        assertEquals(first, store.write(context, candidate, SOURCE, LOSS, 1));
        Files.writeString(candidate, "different");
        assertThrows(IOException.class, () -> store.write(context, candidate, SOURCE, LOSS, 1));
        Files.writeString(candidate, "first");
        assertThrows(IOException.class, () -> store.write(context, candidate, "f".repeat(64), LOSS, 1));
        assertEquals(first, store.latest(context));
    }

    @Test void confirmedPublicationOnlyClearsDraftsThroughThatRevision() throws Exception {
        var store = store(100);
        Path candidate = Files.writeString(root.resolve("export.docx"), "latest");
        var latest = store.write(context, candidate, SOURCE, LOSS, 3);
        assertFalse(store.completeThrough(context, 2));
        assertEquals(latest, store.latest(context));
        assertTrue(store.completeThrough(context, 4));
        assertNull(store.latest(context));
    }

    @Test void originalsAndDraftsShareOneBudgetAndNoOriginalIsEvicted() throws Exception {
        var originals = new RetainedOriginalStore(root.resolve("recovery"), 10);
        Path original = Files.writeString(root.resolve("original.docx"), "first");
        originals.retain("file-one", original);
        var store = new PendingOfficeDraftStore(originals);
        Path candidate = Files.writeString(root.resolve("export.docx"), "four");
        var kept = store.write(context, candidate, SOURCE, LOSS, 1);
        Files.writeString(candidate, "sixsix");
        assertThrows(IOException.class, () -> store.write(context, candidate, SOURCE, LOSS, 2));
        assertEquals(kept, store.latest(context));
        try (var input = store.open(context, kept.id())) { assertEquals("four", new String(input.readAllBytes())); }
        try (var input = originals.open("file-one")) { assertEquals("first", new String(input.readAllBytes())); }
    }

    @Test void actorsFilesAndOpenDocumentsHaveSeparateDrafts() throws Exception {
        var store = store(100);
        var otherActor = new PendingOfficeDraftStore.Context(4, "file-one", "document-session");
        var otherFile = new PendingOfficeDraftStore.Context(3, "file-two", "document-session");
        var otherWindow = new PendingOfficeDraftStore.Context(3, "file-one", "another-session");
        Path candidate = Files.writeString(root.resolve("export.docx"), "first");
        var saved = store.write(context, candidate, SOURCE, LOSS, 1);
        assertNull(store.latest(otherActor)); assertNull(store.latest(otherFile)); assertNull(store.latest(otherWindow));
        assertThrows(IOException.class, () -> store.open(otherActor, saved.id()));
        assertEquals(List.of(saved), store.list(3, "file-one"));
        assertTrue(store.list(4, "file-one").isEmpty());
    }

    @Test void corruptedDraftCannotBeReadOrMistakenForACompletedSave() throws Exception {
        var store = store(100);
        var saved = store.write(context, Files.writeString(root.resolve("export.docx"), "draft"), SOURCE, LOSS, 1);
        try (var paths = Files.walk(root.resolve("recovery/drafts"))) {
            var payload = paths.filter(p -> p.getFileName().toString().equals("original.bin")).findFirst().orElseThrow();
            Files.writeString(payload, "wrong");
        }
        assertThrows(IOException.class, () -> store.open(context, saved.id()));
        assertThrows(IOException.class, () -> store.complete(context, saved.id(), saved.sha256()));
    }
}
