// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.model.entity.*;
import com.checkba.model.entity.CloudBackupDeletion.Reason;
import com.checkba.repository.*;
import com.checkba.service.account.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static com.checkba.model.entity.CloudBackupDeletion.Reason.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/** dev-board#3176, step 2: a copy goes when the owner or the billing terms decided so, and for no other reason. Billing cleanup is in {@link CloudBillingLifecyclePersistenceTest}. */
class CloudBackupCopyTest extends DesktopBackupFixture {
    @Autowired MobileRelayStoreService relay;
    @Autowired AccountDeletionService closing;
    @Autowired MobileVersionObjectService versions;
    @Autowired MobileVersionObjectRepository versionRows;
    @Autowired CloudBackupDeletionRepository records;
    @Autowired MobileProjectDirRepository directories;
    @Autowired MobileProjectManifestRepository manifests;
    @Autowired CloudCleanupJobRepository cleanups;
    @Autowired MobileRelayBlobStore originals;
    @Autowired PlatformTransactionManager manager;
    final AccountClosureRegister closures = mock(AccountClosureRegister.class);
    final FakeCopies copies = new FakeCopies();
    CloudBackupCopyService copier;

    /** A bucket in memory. */
    static final class FakeCopies implements BackupCopyStore {
        final Map<String, Copy> there = new ConcurrentHashMap<>();
        final Map<String, byte[]> bytes = new ConcurrentHashMap<>();
        final Set<String> stuck = ConcurrentHashMap.newKeySet(), ignored = ConcurrentHashMap.newKeySet();
        Runnable afterListing = () -> {};
        Consumer<String> whileCopying = path -> {};
        @Override public void copy(Long user, String path, long size) {
            whileCopying.accept(path);
            if (there.containsKey(path)) throw new IllegalStateException("there already");
            try { bytes.put(path, Files.readAllBytes(Path.of(path))); } catch (IOException e) { throw new UncheckedIOException(e); }
            there.put(path, new Copy(user, path, bytes.get(path).length, Instant.now()));
        }
        @Override public List<Copy> of(Long user) { return there.values().stream().filter(c -> user.equals(c.userId())).toList(); }
        @Override public List<Copy> all() { var found = List.copyOf(there.values()); afterListing.run(); return found; }
        @Override public void delete(Copy copy) { if (stuck.contains(copy.path())) throw new IllegalStateException("bucket unavailable"); if (!ignored.contains(copy.path())) there.remove(copy.path()); }
        @Override public InputStream open(Copy copy) { return new ByteArrayInputStream(bytes.get(copy.path())); }
    }

    /** The numbers of a comparison count everybody. */
    @BeforeEach void alone() {
        backups.deleteAll(); versionRows.deleteAll(); records.deleteAll();
        copier = service(true, true);
    }
    private CloudBackupCopyService service(boolean enabled, boolean copying) {
        var made = new CloudBackupCopyService(users, backups, versionRows, records, directories, manifests, cleanups, closures, originals, mapper, manager, enabled, copying);
        ReflectionTestUtils.setField(made, "copies", copies);
        return made;
    }

    private Set<String> copied() { return Set.copyOf(copies.there.keySet()); }
    private List<String> paths(Desktop desktop) { return desktop.rows().stream().sorted(Comparator.comparing(MobileFileBackup::getFileId)).map(MobileFileBackup::getStoragePath).toList(); }
    private String version(Desktop desktop, String content) throws Exception {
        byte[] bytes = content.getBytes();
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        versions.put(desktop.userId, desktop.device, "42", sha, bytes.length, 0, sha, new ByteArrayInputStream(bytes), bytes.length);
        versions.complete(desktop.userId, desktop.device, "42", sha, bytes.length);
        return versionRows.findByUserId(desktop.userId).stream().filter(r -> sha.equals(r.getObjectSha()) && r.getStoragePath() != null && !r.isPendingDeletion()).findFirst().orElseThrow().getStoragePath();
    }
    /** Files and history of one computer, all copied. */
    private Set<String> copyAll(Desktop desktop) {
        Set<String> all = new HashSet<>(paths(desktop));
        versionRows.findByUserId(desktop.userId).stream().map(MobileVersionObject::getStoragePath).filter(Objects::nonNull).forEach(all::add);
        assertEquals(all.size(), copier.copyNew());
        assertEquals(all, copied());
        return all;
    }
    /** Lets days go by: everything written so far gets that much older. */
    private void days(long n) {
        for (var r : records.findAll()) {
            r.setCreatedAt(r.getCreatedAt().minusDays(n));
            if (r.getPurgeAfter() != null) r.setPurgeAfter(r.getPurgeAfter().minusDays(n));
            if (r.getCopyDeleteAfter() != null) r.setCopyDeleteAfter(r.getCopyDeleteAfter().minusDays(n));
            if (r.getCancelledAt() != null) r.setCancelledAt(r.getCancelledAt().minusDays(n));
            if (r.getCopyDeletedAt() != null) r.setCopyDeletedAt(r.getCopyDeletedAt().minusDays(n));
            records.save(r);
        }
        for (var r : backups.findAll()) {
            r.setUpdatedAt(r.getUpdatedAt().minusDays(n));
            if (r.getPurgeAfter() != null) r.setPurgeAfter(r.getPurgeAfter().minusDays(n));
            backups.save(r);
        }
        for (var r : versionRows.findAll()) { r.setUpdatedAt(r.getUpdatedAt().minusDays(n)); versionRows.save(r); }
        copies.there.replaceAll((path, c) -> new BackupCopyStore.Copy(c.userId(), c.path(), c.size(), c.modifiedAt().minus(Duration.ofDays(n))));
    }
    private CloudBackupDeletion record(Reason reason, long user, String path, String evidence) {
        var r = new CloudBackupDeletion();
        r.setReason(reason); r.setUserId(user); r.setStoragePath(path); r.setDeviceId("d"); r.setProjectKey("42"); r.setEvidence(evidence);
        r.setCreatedAt(LocalDateTime.now()); r.setPurgeAfter(LocalDateTime.now().minusMinutes(1)); r.setCopyDeleteAfter(LocalDateTime.now().minusMinutes(1));
        return records.save(r);
    }

    // ---------- what the owner deletes ----------

    @Test void theCopyOfADeletedFileGoesOnDay28AndTheOriginalOnDay30() throws Exception {
        Desktop desktop = new Desktop(2);
        copyAll(desktop);
        String deleted = paths(desktop).get(0), kept = paths(desktop).get(1);
        desktop.lose(1); desktop.minutes(1);
        assertEquals(0, copier.removeDue());
        days(27);
        assertEquals(0, copier.removeDue());
        assertEquals(Set.of(deleted, kept), copied());
        days(1);
        assertEquals(1, copier.removeDue());
        assertEquals(Set.of(kept), copied());
        assertTrue(Files.exists(Path.of(deleted)), "the original keeps its 30 days");
        days(2); service.cleanDeleted();
        assertFalse(Files.exists(Path.of(deleted)));
        assertEquals(0, copier.removeDue(), "nothing left to do");
    }

    @Test void theCopyStillGoesWhenTheCleanerRemovedTheRowFirst() throws Exception {
        Desktop desktop = new Desktop(1);
        copyAll(desktop);
        desktop.lose(1); desktop.minutes(1);
        days(31); service.cleanDeleted();
        assertTrue(desktop.rows().isEmpty());
        assertEquals(1, copier.removeDue());
        assertTrue(copied().isEmpty());
    }

    @Test void aRestoredFileKeepsItsCopy() throws Exception {
        Desktop desktop = new Desktop(1);
        Set<String> all = copyAll(desktop);
        desktop.lose(1); desktop.minutes(1);
        days(29);
        service.restoreDeleted(desktop.userId, null, null);
        assertEquals(0, copier.removeDue());
        assertEquals(all, copied());
    }

    @Test void switchingBackupOffTakesEveryCopyOfThatAccountOnly() throws Exception {
        Desktop desktop = new Desktop(2), other = new Desktop(1);
        version(desktop, "synthetic history");
        copier.copyNew();
        copies.there.put("nobody-names-it", new BackupCopyStore.Copy(desktop.userId, "nobody-names-it", 1, Instant.now()));
        assertEquals(5, copied().size());
        desktop.consent(false);
        copier.removeDue();
        assertEquals(Set.copyOf(paths(other)), copied(), "also the one no row named");
        assertTrue(copier.clearedOf(desktop.userId));
        assertFalse(copier.clearedOf(other.userId));
    }

    @Test void switchedOnAgainOnlyTheCopiesFromBeforeGo() throws Exception {
        Desktop desktop = new Desktop(1);
        Set<String> before = copyAll(desktop);
        desktop.consent(false);
        service.cleanDeleted();
        desktop.consent(true);
        desktop.worker.syncFileBackups();
        Set<String> after = Set.copyOf(paths(desktop));
        assertTrue(Collections.disjoint(before, after));
        assertEquals(1, copier.copyNew());
        copier.removeDue();
        assertEquals(after, copied());
        copier.removeDue();
        assertEquals(after, copied());
    }

    @Test void theCopiesOfADeletedProjectGo() throws Exception {
        Desktop desktop = new Desktop(2);
        copyAll(desktop);
        relay.removeDirectoryEntry(desktop.userId, desktop.device, "42");
        copier.removeDue();
        assertTrue(copied().isEmpty());
    }

    @Test void deletedHistoryTakesItsCopyAndLeavesTheFiles() throws Exception {
        Desktop desktop = new Desktop(1);
        version(desktop, "synthetic history");
        copyAll(desktop);
        versions.purgeProject(desktop.userId, desktop.device, "42");
        copier.removeDue();
        assertEquals(Set.copyOf(paths(desktop)), copied());
    }

    @Test void aClosedAccountLosesEveryCopy() throws Exception {
        Desktop desktop = new Desktop(2);
        version(desktop, "synthetic history");
        copyAll(desktop);
        closing.deleteAccount(desktop.userId);
        assertEquals(0, copier.removeDue(), "the register does not know this closure");
        assertFalse(copier.clearedOf(desktop.userId));
        when(closures.isClosing(anyLong())).thenReturn(true);
        copier.removeDue();
        assertTrue(copied().isEmpty() && copier.clearedOf(desktop.userId));
    }

    @Test void aReplacedFileLosesTheCopyOfItsOldContentOnly() throws Exception {
        Desktop desktop = new Desktop(1);
        String before = paths(desktop).get(0);
        copyAll(desktop);
        var file = desktop.tree.remove(0);
        desktop.add(1, file.getUid(), file.getName(), "synthetic, edited");
        desktop.worker.syncFileBackups();
        String after = desktop.rows().stream().filter(r -> !r.isPendingDeletion()).findFirst().orElseThrow().getStoragePath();
        assertEquals(1, copier.copyNew());
        assertEquals(1, copier.removeDue());
        assertEquals(Set.of(after), copied());
        assertNotEquals(before, after);
    }

    // ---------- what nobody decided ----------

    @Test void whatMerelyDisappearsKeepsItsCopyAndIsReported() throws Exception {
        Desktop desktop = new Desktop(3);
        String history = version(desktop, "synthetic history");
        Set<String> all = copyAll(desktop);
        var rows = desktop.rows();
        backups.delete(rows.get(0));
        originals.deleteQuietly(rows.get(1).getStoragePath());
        originals.deleteQuietly(history);
        days(40);
        assertEquals(0, copier.removeDue());
        assertEquals(all, copied());
        var report = copier.reconcile();
        assertEquals(2, report.lostOriginal());
        assertEquals(1, report.nobodysCopy() + report.withoutReason(), "on PostgreSQL the database wrote it down");
        assertFalse(report.clean());
        assertEquals(all, copied());
    }

    @Test void damagedAndRepairedHistoryKeepsItsCopies() throws Exception {
        Desktop desktop = new Desktop(1);
        String lost = version(desktop, "synthetic history"), damaged = version(desktop, "synthetic other");
        copyAll(desktop);
        originals.deleteQuietly(lost);
        version(desktop, "synthetic history");
        Files.writeString(Path.of(damaged), "synthetic 0ther");
        assertThrows(IOException.class, () -> version(desktop, "synthetic other"));
        days(40);
        versions.cleanDeleted();
        assertEquals(0, copier.removeDue());
        assertTrue(copied().containsAll(Set.of(lost, damaged)));
        versions.purgeProject(desktop.userId, desktop.device, "42");
        copier.removeDue();
        assertEquals(Set.copyOf(paths(desktop)), copied(), "now the owner deletes that history");
    }

    /** A reason written by mistake: the second fact says otherwise. */
    @Test void aReasonAloneIsNotEnough() throws Exception {
        for (Reason reason : List.of(FILE_DELETED, BACKUP_OFF, PROJECT_DELETED, HISTORY_DELETED, ACCOUNT_CLOSED, REPLACED, BILLING_CLEANUP)) {
            alone(); copies.there.clear();
            Desktop desktop = new Desktop(1);
            String history = version(desktop, "synthetic history"), file = paths(desktop).get(0);
            Set<String> all = copyAll(desktop);
            var made = new ArrayList<CloudBackupDeletion>();
            for (String path : List.of(file, history)) made.add(record(reason, desktop.userId, path, null));
            if (reason == BACKUP_OFF || reason == ACCOUNT_CLOSED) made.add(record(reason, desktop.userId, null, null));
            assertEquals(0, copier.removeDue(), reason.name());
            assertEquals(all, copied(), reason.name());
            for (var r : made) assertNull(records.findById(r.getId()).orElseThrow().getCopyDeletedAt(), reason + " is still open");
        }
    }

    /** The same with rows that are marked, so that only the second fact is left to stop it. */
    @Test void aMarkedRowIsNotASecondFact() throws Exception {
        for (Reason reason : List.of(PROJECT_DELETED, ACCOUNT_CLOSED, REPLACED, BILLING_CLEANUP, BACKUP_OFF, FILE_DELETED)) {
            alone(); copies.there.clear();
            Desktop desktop = new Desktop(1);
            Set<String> all = copyAll(desktop);
            var row = desktop.rows().get(0);
            row.setPendingDeletion(true); row.setPurgeAfter(reason == FILE_DELETED ? LocalDateTime.now().plusDays(20) : LocalDateTime.now().minusDays(1)); backups.save(row);
            var r = record(reason, desktop.userId, row.getStoragePath(), "no such object or job");
            r.setDeviceId(desktop.device); records.save(r);
            assertTrue(directories.existsByUserIdAndDeviceIdAndProjectKey(desktop.userId, desktop.device, "42")
                    || manifests.findByUserIdAndDeviceIdAndProjectKey(desktop.userId, desktop.device, "42").isPresent());
            assertEquals(0, copier.removeDue(), reason.name());
            assertEquals(all, copied(), reason.name());
        }
    }

    /** Marked and past its time, so that nothing but the second fact protects the copy. */
    private String marked(Desktop desktop, int index) {
        var row = desktop.rows().stream().sorted(Comparator.comparing(MobileFileBackup::getFileId)).toList().get(index);
        row.setPendingDeletion(true); row.setPurgeAfter(LocalDateTime.now().minusDays(1)); backups.save(row);
        return row.getStoragePath();
    }
    private void noProject(Desktop desktop) {
        directories.deleteAll(directories.findAll().stream().filter(r -> r.getUserId().equals(desktop.userId)).toList());
        manifests.deleteAll(manifests.findAll().stream().filter(r -> r.getUserId().equals(desktop.userId)).toList());
    }
    private MobileProjectManifest manifest(Desktop desktop) {
        var row = new MobileProjectManifest();
        row.setUserId(desktop.userId); row.setDeviceId(desktop.device); row.setProjectKey("42"); row.setPayloadJson("{}"); row.setUpdatedAt(LocalDateTime.now());
        return manifests.save(row);
    }

    @Test void aProjectIsDeletedOnlyWhenBothItsEntryAndItsFileListAreGone() throws Exception {
        Desktop desktop = new Desktop(1);
        Set<String> all = copyAll(desktop);
        var r = record(PROJECT_DELETED, desktop.userId, marked(desktop, 0), null);
        r.setDeviceId(desktop.device); records.save(r);
        noProject(desktop);
        var list = manifest(desktop);
        assertEquals(0, copier.removeDue(), "its file list is there");
        manifests.delete(list);
        var entry = new MobileProjectDir();
        entry.setUserId(desktop.userId); entry.setDeviceId(desktop.device); entry.setProjectKey("42"); entry.setName("Synthetic"); entry.setUpdatedAt(LocalDateTime.now());
        entry = directories.save(entry);
        assertEquals(0, copier.removeDue(), "its entry is there");
        assertEquals(all, copied());
        directories.delete(entry);
        assertEquals(1, copier.removeDue());
    }

    @Test void theOldContentStaysWhileTheNewContentHasNoBytes() throws Exception {
        Desktop desktop = new Desktop(2);
        Set<String> all = copyAll(desktop);
        String before = marked(desktop, 0), after = paths(desktop).get(1);
        record(REPLACED, desktop.userId, before, after);
        byte[] bytes = Files.readAllBytes(Path.of(after));
        originals.deleteQuietly(after);
        assertEquals(0, copier.removeDue());
        assertEquals(all, copied());
        Files.write(Path.of(after), bytes);
        assertEquals(1, copier.removeDue());
        assertEquals(Set.of(after), copied());
    }

    @Test void aWholeAccountsReasonLeavesADeletedFileItsThirtyDays() throws Exception {
        Desktop desktop = new Desktop(2);
        Set<String> all = copyAll(desktop);
        desktop.lose(1); desktop.minutes(1);
        assertTrue(desktop.rows().stream().anyMatch(MobileFileBackup::isHeld));
        copies.there.put("nobody-names-it", new BackupCopyStore.Copy(desktop.userId, "nobody-names-it", 1, Instant.now()));
        var user = users.findById(desktop.userId).orElseThrow();
        user.setFileCloudBackupEnabled(false); users.save(user);
        record(BACKUP_OFF, desktop.userId, null, null);
        assertEquals(1, copier.removeDue());
        assertEquals(all, copied());
    }

    // ---------- copying ----------

    @Test void onlyFilesInUseAreCopiedAndOnlyOnce() throws Exception {
        Desktop desktop = new Desktop(3);
        desktop.lose(1); desktop.minutes(1);
        String gone = desktop.rows().stream().filter(r -> !r.isPendingDeletion()).findFirst().orElseThrow().getStoragePath();
        originals.deleteQuietly(gone);
        assertEquals(1, copier.copyNew());
        assertEquals(0, copier.copyNew());
        var user = users.findById(desktop.userId).orElseThrow();
        user.setFileCloudBackupEnabled(false); users.save(user);
        copies.there.clear();
        assertEquals(0, copier.copyNew(), "the owner has it switched off");
    }

    @Test void oneFileThatCannotBeCopiedDoesNotStopTheOthers() throws Exception {
        Desktop desktop = new Desktop(3);
        String bad = paths(desktop).get(0);
        copies.whileCopying = path -> { if (path.equals(bad)) throw new IllegalStateException("bucket unavailable"); };
        assertEquals(2, copier.copyNew());
        copies.whileCopying = path -> {};
        assertEquals(1, copier.copyNew());
    }

    /** Otherwise the copy would come back right after it was removed, and nothing would remove it again. */
    @Test void switchingOffWaitsForACopyInProgressAndThenTakesItToo() throws Exception {
        Desktop desktop = new Desktop(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            var off = new Future<?>[1];
            copies.whileCopying = path -> {
                off[0] = pool.submit(() -> { desktop.consent(false); return copier.removeDue(); });
                assertThrows(TimeoutException.class, () -> off[0].get(300, TimeUnit.MILLISECONDS), "must wait for the owner's row");
            };
            assertEquals(1, copier.copyNew());
            off[0].get(10, TimeUnit.SECONDS);
            assertTrue(copied().isEmpty());
            copies.whileCopying = path -> {};
            assertEquals(0, copier.copyNew());
        } finally { pool.shutdownNow(); }
    }

    /** Otherwise support restores the file while its copy goes, and nobody notices before the next comparison. */
    @Test void removingWaitsForARestoreInProgressAndThenKeepsTheCopy() throws Exception {
        Desktop desktop = new Desktop(1);
        Set<String> all = copyAll(desktop);
        desktop.lose(1); desktop.minutes(1);
        days(29);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> removing = new TransactionTemplate(manager).execute(status -> {
                service.restoreDeleted(desktop.userId, null, null);
                Future<Integer> started = pool.submit(copier::removeDue);
                assertThrows(TimeoutException.class, () -> started.get(500, TimeUnit.MILLISECONDS), "must wait for the owner's row");
                assertEquals(all, copied(), "nothing may go before the restore is decided");
                return started;
            });
            assertEquals(0, removing.get(10, TimeUnit.SECONDS));
            assertEquals(all, copied());
        } finally { pool.shutdownNow(); }
    }

    @Test void copyingIsRefusedWhereNothingRemovesCopies() {
        assertThrows(IllegalStateException.class, () -> service(false, true));
        assertDoesNotThrow(() -> service(true, false));
        assertDoesNotThrow(() -> service(false, false));
    }

    // ---------- failures, comparing, old records ----------

    @Test void aFailedDeletionIsTriedAgainAndDoesNotStopTheOthers() throws Exception {
        Desktop first = new Desktop(1), second = new Desktop(1);
        copier.copyNew();
        copies.stuck.addAll(paths(first));
        String stuck = paths(first).get(0);
        first.consent(false); second.consent(false);
        copier.removeDue();
        assertEquals(Set.of(stuck), copied());
        assertFalse(copier.clearedOf(first.userId));
        copies.stuck.clear();
        copier.removeDue();
        assertTrue(copied().isEmpty());
    }

    @Test void aDeletionTheBucketDidNotCarryOutStaysOpen() throws Exception {
        Desktop desktop = new Desktop(1);
        copyAll(desktop);
        copies.ignored.addAll(copied());
        desktop.consent(false);
        copier.removeDue();
        assertFalse(copier.clearedOf(desktop.userId));
        assertTrue(records.findAll().stream().allMatch(r -> r.getCopyDeletedAt() == null));
        copies.ignored.clear();
        copier.removeDue();
        assertTrue(copier.clearedOf(desktop.userId));
        assertTrue(records.findAll().stream().allMatch(r -> r.getCopyDeletedAt() != null));
    }

    /** A closed record is never looked at again, so one closed too early would leave its copy forever. */
    @Test void comparingClosesARecordOnlyWhenNoCopyIsThereNow() throws Exception {
        Desktop desktop = new Desktop(1);
        String path = marked(desktop, 0);
        Long id = record(PROJECT_DELETED, desktop.userId, path, null).getId();
        copies.afterListing = () -> copies.there.put(path, new BackupCopyStore.Copy(desktop.userId, path, 1, Instant.now()));
        copier.reconcile();
        assertNull(records.findById(id).orElseThrow().getCopyDeletedAt(), "the copy came after the list was read");
        copies.afterListing = () -> {}; copies.there.clear();
        copier.reconcile();
        assertNotNull(records.findById(id).orElseThrow().getCopyDeletedAt());
    }

    @Test void comparingWaitsForARestoreInProgressAndLeavesItsRecordCancelled() throws Exception {
        Desktop desktop = new Desktop(1);
        String path = paths(desktop).get(0);
        desktop.lose(1); desktop.minutes(1);
        days(29);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> comparing = new TransactionTemplate(manager).execute(status -> {
                service.restoreDeleted(desktop.userId, null, null);
                Future<?> started = pool.submit(copier::reconcile);
                assertThrows(TimeoutException.class, () -> started.get(500, TimeUnit.MILLISECONDS), "must wait for the owner's row");
                return started;
            });
            comparing.get(10, TimeUnit.SECONDS);
            var record = records.findAll().stream().filter(r -> path.equals(r.getStoragePath())).findFirst().orElseThrow();
            assertNotNull(record.getCancelledAt());
            assertNull(record.getCopyDeletedAt());
        } finally { pool.shutdownNow(); }
    }

    @Test void whatAgreesIsReportedClean() throws Exception {
        Desktop desktop = new Desktop(3);
        version(desktop, "synthetic history");
        copyAll(desktop);
        desktop.lose(1); desktop.minutes(1);
        assertEquals(new CloudBackupCopyService.Report(0, 0, 0, 0, 0, 0, 0), copier.reconcile());
        days(28); copier.removeDue(); days(3); service.cleanDeleted();
        assertEquals(new CloudBackupCopyService.Report(0, 0, 0, 0, 0, 0, 0), copier.reconcile());
    }

    @Test void copiesThatStayTooLongAreReported() throws Exception {
        Desktop desktop = new Desktop(1);
        copyAll(desktop);
        desktop.lose(1); desktop.minutes(1);
        days(28);
        assertEquals(0, copier.reconcile().overdue());
        days(1);
        copies.stuck.addAll(copied());
        copier.removeDue();
        var report = copier.reconcile();
        assertEquals(1, report.overdue());
        assertEquals(1, report.pastDay29());
    }

    @Test void missingAndDifferentCopiesAreReported() throws Exception {
        Desktop desktop = new Desktop(3);
        copyAll(desktop);
        var paths = paths(desktop);
        copies.there.remove(paths.get(0));
        assertEquals(0, copier.reconcile().notCopied(), "not a day old yet");
        days(2);
        copies.there.computeIfPresent(paths.get(1), (path, c) -> new BackupCopyStore.Copy(c.userId(), path, c.size() + 1, c.modifiedAt()));
        copies.bytes.put(paths.get(2), "synthetic X".getBytes());
        assertEquals(new CloudBackupCopyService.Report(0, 0, 0, 0, 0, 1, 2), copier.reconcile());
        assertEquals(0, service(true, false).reconcile().notCopied(), "copying is off");
    }

    @Test void recordsAreForgottenSixtyDaysAfterTheirWorkIsDone() throws Exception {
        Desktop desktop = new Desktop(2);
        copyAll(desktop);
        desktop.lose(1); desktop.minutes(1);
        days(28); copier.removeDue(); days(3); service.cleanDeleted();
        copier.reconcile();
        assertEquals(1, records.count());
        days(58); copier.reconcile();
        assertEquals(0, records.count());

        desktop.lose(1); desktop.minutes(1);
        copies.stuck.addAll(copied());
        days(100); service.cleanDeleted(); copier.reconcile();
        assertEquals(1, records.count(), "its copy is still there");
    }
}
