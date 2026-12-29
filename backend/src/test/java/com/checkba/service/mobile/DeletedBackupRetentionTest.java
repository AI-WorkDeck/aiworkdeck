// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.model.entity.MobileFileBackup;
import com.checkba.service.account.AccountDeletionService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#3025: what happens to a copy held for 30 days: recovery, coming back, running out, and the paths that still delete at once. */
class DeletedBackupRetentionTest extends DesktopBackupFixture {
    @Autowired MobileRelayStoreService relay;
    @Autowired AccountDeletionService deletion;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;

    private String admin() {
        return sessions.issue(users.findByUsername("admin").orElseThrow().getId());
    }

    private void restore(Desktop desktop, int expected) throws Exception {
        var result = json("POST", "/api/admin/deleted-backups/restore", admin(), Map.of("userId", desktop.userId)).path("data");
        assertEquals(expected, result.path("restoredFiles").asInt());
        assertEquals(0, result.path("missingFiles").asInt());
    }

    private void everyRow(Desktop desktop, java.util.function.Consumer<MobileFileBackup> change) {
        for (var row : desktop.rows()) { change.accept(row); backups.save(row); }
    }

    /** The recovery steps in deploy/cloud/README.md, end to end. */
    @Test void supportRestoresAnAccountAndTheOldDesktopCannotDeleteItAgain() throws Exception {
        Desktop desktop = new Desktop(4), other = new Desktop(1);
        Map<String, String> original = desktop.onPhone();
        long full = bytes(desktop.tree);
        desktop.lose(3); desktop.minutes(2);
        other.lose(1); other.minutes(1);

        assertEquals(403, send("GET", "/api/admin/deleted-backups?userId=" + desktop.userId, desktop.session, null).statusCode());
        assertEquals(403, send("POST", "/api/admin/deleted-backups/restore", desktop.session, Map.of("userId", desktop.userId)).statusCode());
        var listed = json("GET", "/api/admin/deleted-backups?userId=" + desktop.userId, admin(), null);
        assertEquals(1, listed.path("data").size());
        assertEquals(3, listed.path("data").get(0).path("files").asInt());
        assertFalse(listed.toString().contains("exhibit"), "file names stay out of the support view");

        restore(desktop, 3);
        desktop.minutes(3);

        assertEquals(original, desktop.onPhone(), "every file reads back on the phone with its own content");
        assertEquals(full, quota.usedBytes(desktop.userId), "restored files count as usage again");
        assertTrue(other.onPhone().isEmpty(), "another account is untouched");
        restore(desktop, 0);

        everyRow(desktop, row -> { if (row.getKeepUntil() != null) row.setKeepUntil(LocalDateTime.now().minusMinutes(1)); });
        desktop.minutes(1);
        assertEquals(3, desktop.rows().stream().filter(MobileFileBackup::isHeld).count(), "later deletions are honoured, with 30 days again");
    }

    @Test void restoreCanBeLimitedToOneComputerAndProject() throws Exception {
        Desktop desktop = new Desktop(2);
        desktop.lose(2); desktop.minutes(1);
        assertEquals(0, service.restoreDeleted(desktop.userId, "another-computer", null).get("restoredFiles"));
        assertEquals(0, service.restoreDeleted(desktop.userId, desktop.device, "43").get("restoredFiles"));
        assertEquals(2, service.restoreDeleted(desktop.userId, desktop.device, "42").get("restoredFiles"));
    }

    @Test void aFileThatComesBackIsBackedUpOnceWhateverTheIndexCallsIt() throws Exception {
        Desktop desktop = new Desktop(3);
        var first = desktop.tree.get(0); var second = desktop.tree.get(1); var third = desktop.tree.get(2);
        desktop.lose(3); desktop.minutes(2);

        desktop.tree.add(first);                                                                     // same row
        desktop.add(12, second.getUid(), second.getName(), "edited meanwhile");                      // same file, new row
        desktop.add(13, UUID.randomUUID().toString(), third.getName(), "synthetic 3");               // re-indexed from scratch
        desktop.minutes(2);

        assertEquals(3, desktop.rows().size(), "no second copy is left");
        assertTrue(desktop.rows().stream().noneMatch(MobileFileBackup::isPendingDeletion));
        assertEquals(Map.of("exhibit-1.pdf", "synthetic 1", "exhibit-2.pdf", "edited meanwhile", "exhibit-3.pdf", "synthetic 3"), desktop.onPhone());
    }

    @Test void anotherFileTakingTheSameIdDoesNotDestroyAHeldOrRestoredCopy() throws Exception {
        Desktop desktop = new Desktop(1);
        desktop.lose(1); desktop.minutes(1);
        LocalDateTime until = desktop.rows().get(0).getPurgeAfter();

        desktop.add(1, UUID.randomUUID().toString(), "memo.pdf", "another file");
        desktop.minutes(2);
        var held = desktop.rows().stream().filter(MobileFileBackup::isHeld).toList();
        assertEquals(1, held.size());
        assertEquals(until, held.get(0).getPurgeAfter(), "the 30 days do not start again");
        restore(desktop, 1); desktop.minutes(2);
        assertEquals(Map.of("exhibit-1.pdf", "synthetic 1", "memo.pdf", "another file"), desktop.onPhone());

        Desktop restored = new Desktop(1);
        restored.lose(1); restored.minutes(1); restore(restored, 1);
        restored.add(1, UUID.randomUUID().toString(), "memo.pdf", "another file");
        restored.minutes(2);
        assertEquals(1, restored.rows().stream().filter(MobileFileBackup::isHeld).count());
    }

    @Test void theCopyGoesAfterThirtyDaysAndARepeatedDeleteDoesNotExtendIt() throws Exception {
        Desktop desktop = new Desktop(1);
        LocalDateTime start = LocalDateTime.now();
        desktop.lose(1); desktop.minutes(1);
        var row = desktop.rows().get(0);
        assertFalse(row.getPurgeAfter().isBefore(start.plusDays(30)));
        assertFalse(row.getPurgeAfter().isAfter(LocalDateTime.now().plusDays(30)));
        service.delete(desktop.userId, desktop.device, "42", "1");
        assertEquals(row.getPurgeAfter(), desktop.rows().get(0).getPurgeAfter());

        everyRow(desktop, r -> r.setPurgeAfter(LocalDateTime.now().minusSeconds(1)));
        assertEquals(0, quota.usedBytes(desktop.userId), "not metered while it waits for the cleaner");
        assertEquals(0, service.restoreDeleted(desktop.userId, null, null).get("restoredFiles"));
        service.cleanDeleted();
        assertTrue(desktop.rows().isEmpty());
        assertFalse(bytesExist(row));
    }

    @Test void switchingBackupOffDeletingTheProjectAndClosingTheAccountStillDeleteEverythingAtOnce() throws Exception {
        Desktop off = new Desktop(2), project = new Desktop(2), closed = new Desktop(2);
        Map<Desktop, List<MobileFileBackup>> before = new LinkedHashMap<>();
        for (Desktop desktop : List.of(off, project, closed)) {
            before.put(desktop, desktop.rows());
            desktop.lose(1); desktop.minutes(1);
        }
        off.consent(false);
        assertEquals(2, relay.removeDirectoryEntry(project.userId, project.device, "42"));
        deletion.deleteAccount(closed.userId);
        for (Desktop desktop : before.keySet())
            assertTrue(quota.usedBytes(desktop.userId) <= before.get(desktop).get(1).getSize(), "a held copy is not metered again on its way out");
        service.cleanDeleted();
        before.forEach((desktop, rows) -> {
            assertTrue(desktop.rows().isEmpty());
            assertTrue(rows.stream().noneMatch(DesktopBackupFixture::bytesExist));
        });
    }

    @Test void replacedContentStillGoesAtOnce() throws Exception {
        Desktop desktop = new Desktop(1);
        var old = desktop.rows().get(0);
        java.nio.file.Files.writeString(desktop.home.resolve("exhibit-1.pdf"), "second version");
        desktop.minutes(1);
        assertEquals(1, desktop.rows().size());
        assertFalse(bytesExist(old));
        assertEquals(Map.of("exhibit-1.pdf", "second version"), desktop.onPhone());
    }

    /** Rows an older server had marked carry no time. */
    @Test void rowsMarkedBeforeTheUpdateGetThirtyDaysFromTheFirstCleaningUnlessTheyWereReplacedOrRevoked() throws Exception {
        Desktop desktop = new Desktop(2), off = new Desktop(1);
        desktop.tree.clear();
        everyRow(desktop, row -> { row.setPendingDeletion(true); if (row.getFileId().equals("2")) row.setFileId("deleted-" + UUID.randomUUID()); });
        everyRow(off, row -> row.setPendingDeletion(true));
        var owner = users.findById(off.userId).orElseThrow(); owner.setFileCloudBackupEnabled(false); users.save(owner);

        service.cleanDeleted(); service.cleanDeleted();

        assertEquals(1, desktop.rows().size());
        assertTrue(desktop.rows().get(0).isHeld());
        assertTrue(desktop.rows().get(0).getPurgeAfter().isAfter(LocalDateTime.now().plusDays(29)));
        assertTrue(off.rows().isEmpty());
        restore(desktop, 1);
        assertEquals(Map.of("exhibit-1.pdf", "synthetic 1"), desktop.onPhone());
    }

    @Test void aRestoredCopyIsReplacedByItsOwnFileButNotByTheFileThatTookItsId() throws Exception {
        for (boolean memoFirst : List.of(true, false)) {
            Desktop desktop = new Desktop(1);
            var exhibit = desktop.tree.get(0);
            desktop.lose(1); desktop.minutes(1); restore(desktop, 1);
            if (memoFirst) { desktop.add(1, UUID.randomUUID().toString(), "memo.pdf", "another file"); desktop.minutes(1); }
            desktop.add(99, exhibit.getUid(), exhibit.getName(), "edited after recovery");
            if (!memoFirst) desktop.add(1, UUID.randomUUID().toString(), "memo.pdf", "another file");
            desktop.minutes(2);
            assertEquals(Map.of("exhibit-1.pdf", "edited after recovery", "memo.pdf", "another file"), desktop.onPhone());
            assertEquals(2, desktop.rows().size());
            assertEquals(bytes(desktop.tree), quota.usedBytes(desktop.userId, true));
        }
    }

    private void markedByTheOlderServer(Desktop desktop) {
        everyRow(desktop, row -> { row.setPendingDeletion(true); row.setPurgeAfter(null); row.setKeepUntil(null); });
    }

    /** The project was deleted on the older server and its bytes could not be removed; the answer must not change on a retry. */
    @Test void aProjectDeletedBeforeTheUpdateStaysDueAtOnceWhileStorageFails() throws Exception {
        Desktop desktop = new Desktop(1);
        relay.removeDirectoryEntry(desktop.userId, desktop.device, "42");
        markedByTheOlderServer(desktop);
        java.nio.file.Path bytes = java.nio.file.Path.of(desktop.rows().get(0).getStoragePath());
        java.nio.file.Files.delete(bytes);
        java.nio.file.Files.createDirectories(bytes.resolve("undeletable"));
        service.cleanDeleted();
        assertEquals(MobileFileBackup.PURGE_NOW, desktop.rows().get(0).getPurgeAfter());

        desktop.minutes(1);   // the project is listed again, with a file list
        assertFalse(desktop.rows().stream().anyMatch(MobileFileBackup::isHeld));
        java.nio.file.Files.delete(bytes.resolve("undeletable"));
        desktop.tree.clear(); service.cleanDeleted();
        assertFalse(java.nio.file.Files.exists(bytes));
    }

    /** Marked by the older server as a single file, then the project goes before the first cleaning of the new one. */
    @Test void aProjectDeletedDuringTheUpdateTakesTheUnsortedRowsWithIt() throws Exception {
        Desktop desktop = new Desktop(2);
        var rows = desktop.rows();
        markedByTheOlderServer(desktop);
        assertEquals(2, relay.removeDirectoryEntry(desktop.userId, desktop.device, "42"));
        assertEquals(0, relay.removeDirectoryEntry(desktop.userId, desktop.device, "42"), "a repeated request queues nothing");
        service.cleanDeleted();
        assertTrue(desktop.rows().isEmpty());
        assertTrue(rows.stream().noneMatch(DesktopBackupFixture::bytesExist));
    }

    /** Only a deleted project loses both its directory entry and its file list; with one of them left the copy is held. */
    @Test void anUnsortedRowIsHeldUnlessTheProjectWasClearlyDeleted() throws Exception {
        Desktop unlisted = new Desktop(1);
        relay.replaceDirectory(unlisted.userId, unlisted.device, "Synthetic", List.of(new MobileRelayStoreService.DirEntry("43", "Another")));
        Desktop listed = new Desktop(1);
        relay.removeDirectoryEntry(listed.userId, listed.device, "42");
        relay.replaceDirectory(listed.userId, listed.device, "Synthetic", List.of(new MobileRelayStoreService.DirEntry("42", "Synthetic")));
        Desktop reopened = new Desktop(1);
        reopened.consent(false); reopened.consent(true);
        List<Desktop> all = List.of(unlisted, listed, reopened);
        all.forEach(this::markedByTheOlderServer);   // all of them first: one cleaning covers every account
        service.cleanDeleted();
        for (Desktop desktop : all) {
            assertEquals(1, desktop.rows().stream().filter(MobileFileBackup::isHeld).count());
            assertEquals(0, quota.usedBytes(desktop.userId, true));
        }
    }

    private Map<String, Object> upload(Desktop desktop, String uid, String path, String content, String hashed) throws Exception {
        byte[] bytes = content.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String sha = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(hashed.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        return service.put(desktop.userId, desktop.device, "42", "99", uid, path, path, null, sha, new java.io.ByteArrayInputStream(bytes), bytes.length);
    }

    /** A new file at the same place hides the restored copy, but only once the new one is safely stored. */
    @Test void aRestoredCopyStaysVisibleUntilTheNewFileAtItsPlaceIsStored() throws Exception {
        Desktop desktop = new Desktop(2);
        desktop.lose(1); desktop.minutes(1); restore(desktop, 1);
        Map<String, String> before = desktop.onPhone();
        long used = quota.usedBytes(desktop.userId, true);
        String uid = UUID.randomUUID().toString();

        assertThrows(IllegalArgumentException.class, () -> upload(desktop, uid, "exhibit-1.pdf", "new file", "other bytes"));
        assertEquals(before, desktop.onPhone(), "a damaged upload changes nothing");
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(status -> {
            try { upload(desktop, uid, "exhibit-1.pdf", "new file", "new file"); } catch (Exception e) { throw new AssertionError(e); }
            status.setRollbackOnly();
        });
        service.cleanDeleted();
        assertEquals(before, desktop.onPhone(), "nor does an upload the database did not keep");
        assertEquals(used, quota.usedBytes(desktop.userId, true));

        everyRow(desktop, row -> { if (row.getKeepUntil() != null) row.setKeepUntil(LocalDateTime.now().plusDays(3)); });
        LocalDateTime start = LocalDateTime.now();
        upload(desktop, uid, "exhibit-1.pdf", "new file", "new file");
        service.cleanDeleted();
        assertEquals(Map.of("exhibit-1.pdf", "new file", "exhibit-2.pdf", "synthetic 2"), desktop.onPhone());
        var held = desktop.rows().stream().filter(MobileFileBackup::isHeld).toList();
        assertEquals(1, held.size());
        assertFalse(held.get(0).getPurgeAfter().isBefore(start.plusDays(30)), "30 days from now, not what was left of the protection");
        assertEquals(used - "synthetic 1".length() + "new file".length(), quota.usedBytes(desktop.userId, true));
    }

    @Test void aCopyHiddenByANewFileCanBeRestoredAgainBesideIt() throws Exception {
        for (long id : List.of(99L, 1L)) {   // a new row, or the rebuilt index gives the old number to the new file
            Desktop desktop = new Desktop(1);
            desktop.lose(1); desktop.minutes(1); restore(desktop, 1);
            var file = desktop.add(id, UUID.randomUUID().toString(), "exhibit-1.pdf", "new file");
            desktop.minutes(3);
            assertEquals(Map.of("exhibit-1.pdf", "new file"), desktop.onPhone());
            assertEquals(bytes(desktop.tree), quota.usedBytes(desktop.userId, true));

            restore(desktop, 1); desktop.minutes(3);
            Map<String, String> both = Map.of("exhibit-1.pdf", "new file", "exhibit-1 (2).pdf", "synthetic 1");
            assertEquals(both, desktop.onPhone(), "neither replaces the other");

            java.nio.file.Files.writeString(desktop.home.resolve("exhibit-1.pdf"), "new file, edited");
            desktop.minutes(2);
            assertEquals(Map.of("exhibit-1.pdf", "new file, edited", "exhibit-1 (2).pdf", "synthetic 1"), desktop.onPhone());
            assertEquals(2, desktop.rows().size());

            desktop.tree.remove(file); desktop.minutes(1); restore(desktop, 1); desktop.minutes(1);
            assertEquals(2, desktop.onPhone().size(), "its own name is free again, so nothing is renamed twice");
        }
    }

    @Test void twoHeldCopiesOfOnePlaceAreRestoredSideBySideTheLatestUnderItsOwnName() throws Exception {
        Desktop desktop = new Desktop(1);
        desktop.lose(1); desktop.minutes(1);
        desktop.add(99, UUID.randomUUID().toString(), "exhibit-1.pdf", "new file"); desktop.minutes(1);
        desktop.lose(1); desktop.minutes(1);
        restore(desktop, 2);
        assertEquals(Map.of("exhibit-1.pdf", "new file", "exhibit-1 (2).pdf", "synthetic 1"), desktop.onPhone());
    }

    @Test void aNumberedNameKeepsItsFolderExtensionAndLength() {
        assertEquals("a.b/deed (2).pdf", MobileBackupService.numbered("a.b/deed.pdf", 2, 1024));
        assertEquals("a.b/deed (3)", MobileBackupService.numbered("a.b/deed", 3, 1024));
        assertEquals("dee (12).pdf", MobileBackupService.numbered("deeds.pdf", 12, 12));
    }
}
