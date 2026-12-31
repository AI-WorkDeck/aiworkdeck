// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.model.entity.*;
import com.checkba.model.entity.CloudBackupDeletion.Reason;
import com.checkba.repository.*;
import com.checkba.service.account.AccountDeletionService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

import static com.checkba.model.entity.CloudBackupDeletion.Reason.*;
import static org.junit.jupiter.api.Assertions.*;

/** dev-board#3176, step 1: whatever removes a persistent backup writes down why, in the same transaction. */
class CloudBackupDeletionRecordTest extends DesktopBackupFixture {
    @Autowired MobileRelayStoreService relay;
    @Autowired AccountDeletionService closing;
    @Autowired MobileVersionObjectService versions;
    @Autowired MobileVersionObjectRepository versionRows;
    @Autowired CloudBackupDeletionRepository records;
    @Autowired MobileRelayBlobStore blobs;
    @Autowired PlatformTransactionManager manager;
    @Autowired CloudBackupDeletions deletions;

    /** Nothing that is marked or gone may be without a record. */
    @AfterEach void everyDeletionHasAReason() {
        for (var row : backups.findAll()) if (row.isPendingDeletion()) assertFalse(reasons(row.getStoragePath()).isEmpty(), row.getFileId());
        for (var row : versionRows.findAll()) if (row.isPendingDeletion() && row.getStoragePath() != null) assertFalse(reasons(row.getStoragePath()).isEmpty());
        assertTrue(records.findAll().stream().noneMatch(r -> r.getReason() == UNEXPLAINED));
    }

    private Set<Reason> reasons(String path) {
        return records.findAll().stream().filter(r -> path.equals(r.getStoragePath()) && r.getCancelledAt() == null)
                .map(CloudBackupDeletion::getReason).collect(Collectors.toSet());
    }
    private Set<Reason> ofAccount(long user) {
        return records.findAll().stream().filter(r -> r.getUserId() == user && r.getStoragePath() == null).map(CloudBackupDeletion::getReason).collect(Collectors.toSet());
    }
    private List<String> paths(Desktop desktop) { return desktop.rows().stream().map(MobileFileBackup::getStoragePath).toList(); }
    private String version(Desktop desktop, String content) throws Exception {
        byte[] bytes = content.getBytes();
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        versions.put(desktop.userId, desktop.device, "42", sha, bytes.length, 0, sha, new ByteArrayInputStream(bytes), bytes.length);
        versions.complete(desktop.userId, desktop.device, "42", sha, bytes.length);
        return versionRows.findByUserId(desktop.userId).stream().filter(r -> sha.equals(r.getObjectSha()) && r.getPartIndex() == 0).findFirst().orElseThrow().getStoragePath();
    }

    @Test void aDeletedFileIsRecordedWithItsLastDay() throws Exception {
        Desktop desktop = new Desktop(2);
        var kept = desktop.rows().stream().filter(r -> r.getFileId().equals("2")).findFirst().orElseThrow().getStoragePath();
        desktop.lose(1); desktop.minutes(1);
        var row = desktop.rows().stream().filter(MobileFileBackup::isHeld).findFirst().orElseThrow();
        var record = records.findAll().stream().filter(r -> row.getStoragePath().equals(r.getStoragePath())).findFirst().orElseThrow();
        assertEquals(FILE_DELETED, record.getReason());
        assertEquals(row.getPurgeAfter(), record.getPurgeAfter());
        assertEquals(row.getPurgeAfter().minusDays(2), record.getCopyDeleteAfter());
        assertTrue(reasons(kept).isEmpty(), "a file nobody deleted has no record");
    }

    @Test void aRestoredFileCancelsItsRecord() throws Exception {
        Desktop desktop = new Desktop(1);
        desktop.lose(1); desktop.minutes(1);
        String path = paths(desktop).get(0);
        service.restoreDeleted(desktop.userId, null, null);
        assertTrue(reasons(path).isEmpty());
        assertNotNull(records.findAll().stream().filter(r -> path.equals(r.getStoragePath())).findFirst().orElseThrow().getCancelledAt());
    }

    @Test void switchingBackupOffIsRecordedPerFileAndForTheAccount() throws Exception {
        Desktop desktop = new Desktop(2);
        String history = version(desktop, "synthetic history");
        var paths = paths(desktop);
        desktop.consent(false);
        for (String path : paths) assertEquals(Set.of(BACKUP_OFF), reasons(path));
        assertEquals(Set.of(BACKUP_OFF), reasons(history));
        assertEquals(Set.of(BACKUP_OFF), ofAccount(desktop.userId));
        service.cleanDeleted(); versions.cleanDeleted();
        assertTrue(desktop.rows().isEmpty() && versionRows.findByUserId(desktop.userId).isEmpty());
    }

    @Test void aDeletedProjectIsRecorded() throws Exception {
        Desktop desktop = new Desktop(2);
        var paths = paths(desktop);
        relay.removeDirectoryEntry(desktop.userId, desktop.device, "42");
        for (String path : paths) assertEquals(Set.of(PROJECT_DELETED), reasons(path));
    }

    @Test void deletedHistoryIsRecorded() throws Exception {
        Desktop desktop = new Desktop(1);
        String history = version(desktop, "synthetic history");
        versions.purgeProject(desktop.userId, desktop.device, "42");
        assertEquals(Set.of(HISTORY_DELETED), reasons(history));
        assertTrue(reasons(paths(desktop).get(0)).isEmpty(), "the project's files stay");
    }

    @Test void aClosedAccountIsRecorded() throws Exception {
        Desktop desktop = new Desktop(1);
        String history = version(desktop, "synthetic history"), file = paths(desktop).get(0);
        closing.deleteAccount(desktop.userId);
        assertEquals(Set.of(ACCOUNT_CLOSED), reasons(file));
        assertEquals(Set.of(ACCOUNT_CLOSED), reasons(history));
        assertEquals(Set.of(ACCOUNT_CLOSED), ofAccount(desktop.userId));
    }

    @Test void aReplacedFileIsRecordedWithTheObjectThatTookItsPlace() throws Exception {
        Desktop desktop = new Desktop(1);
        String before = paths(desktop).get(0);
        var file = desktop.tree.remove(0);
        desktop.add(1, file.getUid(), file.getName(), "synthetic, edited");
        desktop.worker.syncFileBackups();
        String after = desktop.rows().stream().filter(r -> !r.isPendingDeletion()).findFirst().orElseThrow().getStoragePath();
        assertNotEquals(before, after);
        assertEquals(Set.of(REPLACED), reasons(before));
        assertEquals(after, records.findAll().stream().filter(r -> before.equals(r.getStoragePath())).findFirst().orElseThrow().getEvidence());
        assertTrue(reasons(after).isEmpty());
    }

    @Test void lostAndDamagedHistoryIsRecordedButNeverAsTheOwnersWish() throws Exception {
        Desktop desktop = new Desktop(1);
        String lost = version(desktop, "synthetic history");
        blobs.deleteQuietly(lost);
        assertNotEquals(lost, version(desktop, "synthetic history"));
        assertEquals(Set.of(MISSING_REPAIR), reasons(lost));

        String damaged = version(desktop, "synthetic other");
        java.nio.file.Files.writeString(java.nio.file.Path.of(damaged), "synthetic 0ther");
        assertThrows(java.io.IOException.class, () -> version(desktop, "synthetic other"));
        assertEquals(Set.of(QUARANTINED), reasons(damaged));
        assertFalse(MISSING_REPAIR.byOwner() || QUARANTINED.byOwner() || UPLOAD_FAILED.byOwner() || LEGACY.byOwner() || UNEXPLAINED.byOwner());

        versions.purgeProject(desktop.userId, desktop.device, "42");
        assertEquals(Set.of(MISSING_REPAIR, HISTORY_DELETED), reasons(lost), "later the owner does delete that history: its lost part goes with it");
    }

    @Test void aRolledBackDeletionLeavesNoRecord() throws Exception {
        Desktop desktop = new Desktop(1);
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            service.delete(desktop.userId, desktop.device, "42", "1");
            status.setRollbackOnly();
        });
        assertFalse(desktop.rows().get(0).isPendingDeletion());
        assertTrue(reasons(paths(desktop).get(0)).isEmpty());
    }

    /** In a transaction of its own it would stay when the deletion is rolled back. */
    @Test void aReasonCannotBeWrittenOutsideTheDeletionsTransaction() throws Exception {
        var row = new Desktop(1).rows().get(0);
        assertThrows(org.springframework.transaction.IllegalTransactionStateException.class, () -> deletions.file(BACKUP_OFF, row, null));
        assertTrue(reasons(row.getStoragePath()).isEmpty());
    }

    @Test void aMarkFromAnOlderServerIsHeldOnceAndRecorded() throws Exception {
        Desktop desktop = new Desktop(1);
        var row = desktop.rows().get(0);
        row.setPendingDeletion(true); row.setPurgeAfter(null); backups.save(row);
        service.cleanDeleted();
        assertEquals(Set.of(FILE_DELETED), reasons(row.getStoragePath()));
        assertTrue(desktop.rows().get(0).getPurgeAfter().isAfter(LocalDateTime.now().plusDays(29)));
    }
}
