// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.model.entity.*;
import com.checkba.model.entity.CloudBackupDeletion.Reason;
import com.checkba.repository.*;
import com.checkba.service.account.AccountClosureRegister;
import com.fasterxml.jackson.databind.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.io.*;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.function.*;
import java.util.stream.Collectors;

/**
 * dev-board#3176: the second copy of persistent backups. A copy goes only when a {@link CloudBackupDeletion} says so and
 * a second, independent fact agrees; an original or a row that is merely gone is reported and its copy stays.
 * Copying and removing both hold the account row's lock, so a copy cannot come back right after it was removed.
 */
@Service
@Slf4j
public class CloudBackupCopyService {
    static final int KEEP_RECORDS_DAYS = 60, MANY = 100, SAMPLES = 5;
    private static final ZoneId ZONE = ZoneId.systemDefault();
    private final UserRepository users;
    private final MobileFileBackupRepository files;
    private final MobileVersionObjectRepository parts;
    private final CloudBackupDeletionRepository records;
    private final MobileProjectDirRepository directories;
    private final MobileProjectManifestRepository manifests;
    private final CloudCleanupJobRepository cleanups;
    private final AccountClosureRegister closures;
    private final MobileRelayBlobStore originals;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final boolean copying;
    /** Null: no second copy on this server. */
    @Autowired(required = false) private BackupCopyStore copies;

    public CloudBackupCopyService(UserRepository users, MobileFileBackupRepository files, MobileVersionObjectRepository parts,
            CloudBackupDeletionRepository records, MobileProjectDirRepository directories, MobileProjectManifestRepository manifests,
            CloudCleanupJobRepository cleanups, AccountClosureRegister closures, MobileRelayBlobStore originals, ObjectMapper json,
            PlatformTransactionManager manager, @Value("${mobile.backup-copy.enabled:false}") boolean enabled,
            @Value("${mobile.backup-copy.copy-enabled:false}") boolean copying) {
        if (copying && !enabled) throw new IllegalStateException("mobile.backup-copy.copy-enabled needs mobile.backup-copy.enabled: never make copies nothing removes");
        this.users = users; this.files = files; this.parts = parts; this.records = records; this.directories = directories;
        this.manifests = manifests; this.cleanups = cleanups; this.closures = closures; this.originals = originals; this.json = json;
        this.tx = new TransactionTemplate(manager); this.copying = copying;
    }

    @Scheduled(initialDelay = 120_000, fixedDelay = 300_000) public void removeOnSchedule() { if (copies != null) removeDue(); }
    @Scheduled(initialDelay = 600_000, fixedDelay = 3_600_000) public void copyOnSchedule() { if (copies != null && copying) copyNew(); }
    @Scheduled(cron = "0 20 5 * * *") public void reconcileOnSchedule() { if (copies != null) reconcile(); else forgetOldRecords(Set.of()); }

    /** For the closure of an account: true once no copy of it is left. */
    public boolean clearedOf(Long user) { return copies == null || copies.of(user).isEmpty(); }

    // ---------- copying ----------

    /** Returns how many copies were made. */
    int copyNew() {
        Set<String> present = paths(copies.all());
        Map<String, Row> missing = live();
        missing.keySet().removeAll(present);
        int made = 0, failed = 0;
        for (Row row : missing.values()) {
            try {
                if (Boolean.TRUE.equals(tx.execute(status -> copyOne(row.user(), row.path(), row.size())))) made++;
            } catch (RuntimeException e) {
                failed++;
                log.warn("backup copy failed: {}", e.getClass().getSimpleName());
            }
        }
        if (failed > 0) log.error("dev-board#3176: {} backup files could not be copied, {} were", failed, made);
        return made;
    }
    private boolean copyOne(Long user, String path, long size) {
        var owner = users.lockStorageOwner(user);
        if (owner.isEmpty() || !owner.get().isFileCloudBackupEnabled() || !live(user, path)) return false;
        // Bytes that are gone cannot be copied; the daily comparison reports them.
        if (!originals.ownedLocator(user, path) || !originals.exists(path)) return false;
        copies.copy(user, path, size);
        return true;
    }

    // ---------- removing ----------

    /** Returns how many copies were removed. */
    int removeDue() {
        int removed = 0, refused = 0, failed = 0;
        for (Long id : records.findDue(LocalDateTime.now())) {
            try {
                int n = tx.execute(status -> remove(id));
                if (n < 0) refused++; else removed += n;
            } catch (RuntimeException e) {
                failed++;
                log.warn("removing a backup copy failed: {}", e.getClass().getSimpleName());
            }
        }
        if (failed > 0) log.error("dev-board#3176: {} deletions of backup copies failed and will be tried again", failed);
        if (refused > 0) log.warn("dev-board#3176: {} deletion records are not confirmed by a second fact; their copies stay", refused);
        if (removed >= MANY) log.error("dev-board#3176: {} backup copies were removed in one round", removed);
        return removed;
    }
    /** -1: the second fact does not agree. */
    private int remove(Long id) {
        Long user = records.ownerOf(id).orElse(null);
        if (user == null) return 0;
        var owner = users.lockStorageOwner(user);
        // Read only now, under the lock: support may just have restored the file.
        var record = records.findById(id).orElse(null);
        if (record == null || record.getCancelledAt() != null || record.getCopyDeletedAt() != null) return 0;
        if (!confirmed(record, owner)) return -1;
        var due = targets(record, owner);
        due.forEach(copies::delete);
        if (!due.isEmpty()) {
            Set<String> left = paths(copies.of(user));
            if (due.stream().anyMatch(copy -> left.contains(copy.path()))) throw new IllegalStateException("still there after deleting");
        }
        record.setCopyDeletedAt(LocalDateTime.now());
        records.save(record);
        return due.size();
    }
    private List<BackupCopyStore.Copy> targets(CloudBackupDeletion record, Optional<User> owner) {
        Long user = record.getUserId();
        boolean on = owner.map(User::isFileCloudBackupEnabled).orElse(false);
        Instant decided = record.getCreatedAt().atZone(ZONE).toInstant();
        return copies.of(user).stream()
                .filter(copy -> record.getStoragePath() == null ? !on || copy.modifiedAt().isBefore(decided) : copy.path().equals(record.getStoragePath()))
                .filter(copy -> record.getReason() == Reason.FILE_DELETED ? !live(user, copy.path()) : !stillKept(user, copy.path())).toList();
    }
    private boolean confirmed(CloudBackupDeletion record, Optional<User> owner) {
        Long user = record.getUserId();
        String path = record.getStoragePath(), evidence = record.getEvidence();
        LocalDateTime now = LocalDateTime.now(), written = record.getCreatedAt();
        if (path != null && live(user, path)) return false;
        return switch (record.getReason()) {
            case FILE_DELETED -> {
                var rows = files.findByUserIdAndStoragePath(user, path);
                yield rows.isEmpty() ? !record.getPurgeAfter().isAfter(now)
                        : rows.stream().allMatch(row -> row.isPendingDeletion() && row.getPurgeAfter() != null && !row.getPurgeAfter().isAfter(record.getPurgeAfter()));
            }
            // Switched on again since: the choice in between is what the later time proves.
            case BACKUP_OFF -> owner.map(u -> !u.isFileCloudBackupEnabled()
                    || u.getFileCloudBackupDecidedAt() != null && u.getFileCloudBackupDecidedAt().isAfter(written)).orElseGet(() -> closures.isClosing(user));
            case PROJECT_DELETED -> !directories.existsByUserIdAndDeviceIdAndProjectKey(user, record.getDeviceId(), record.getProjectKey())
                    && manifests.findByUserIdAndDeviceIdAndProjectKey(user, record.getDeviceId(), record.getProjectKey()).isEmpty();
            case HISTORY_DELETED -> parts.findByUserIdAndDeviceIdAndProjectKey(user, record.getDeviceId(), record.getProjectKey()).stream()
                    .noneMatch(row -> !row.isPendingDeletion() && row.getUpdatedAt().isBefore(written));
            case ACCOUNT_CLOSED -> owner.isEmpty() && closures.isClosing(user);
            case REPLACED -> evidence != null && (live(user, evidence) && originals.exists(evidence)
                    || records.findByUserIdAndStoragePathAndCancelledAtIsNull(user, evidence).stream().anyMatch(later -> later.getReason().byOwner()));
            case BILLING_CLEANUP -> evidence != null && cleanups.findById(evidence).filter(job -> user.equals(job.getUserId()) && carriedOut(job, path)).isPresent();
            default -> false;
        };
    }
    private boolean carriedOut(CloudCleanupJob job, String path) {
        if (job.getCompletedItemsJson() == null) return false;
        try {
            Set<String> done = new HashSet<>();
            json.readTree(job.getCompletedItemsJson()).forEach(item -> done.add(item.asText()));
            for (JsonNode item : json.readTree(job.getItemsJson()))
                if (path.equals(item.path("locator").asText(null)) && done.contains(item.path("type").asText() + ":" + item.path("id").asText())) return true;
            return false;
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }
    private record Row(Long user, String path, long size, String sha, LocalDateTime since) {}
    /** Every backup in use, by where its bytes are. */
    private Map<String, Row> live() {
        Map<String, Row> live = new LinkedHashMap<>();
        for (var r : files.findByPendingDeletionFalse()) live.put(r.getStoragePath(), new Row(r.getUserId(), r.getStoragePath(), r.getSize(), r.getSha256(), r.getUpdatedAt()));
        for (var r : parts.findByPendingDeletionFalseAndStoragePathIsNotNull())
            live.put(r.getStoragePath(), new Row(r.getUserId(), r.getStoragePath(), r.getSize(), r.getPartSha(), r.getUpdatedAt()));
        return live;
    }
    private boolean live(Long user, String path) {
        return files.findByUserIdAndStoragePath(user, path).stream().anyMatch(row -> !row.isPendingDeletion())
                || parts.findByUserIdAndStoragePath(user, path).stream().anyMatch(row -> !row.isPendingDeletion());
    }
    /** In use, or a deleted file whose 30 days are not over. */
    private boolean stillKept(Long user, String path) {
        return live(user, path) || files.findByUserIdAndStoragePath(user, path).stream()
                .anyMatch(row -> row.isHeld() && row.getPurgeAfter().isAfter(LocalDateTime.now()));
    }

    // ---------- comparing ----------

    /** Numbers only: names and accounts do not belong in a log. */
    record Report(long overdue, long pastDay29, long withoutReason, long nobodysCopy, long lostOriginal, long notCopied, long differs) {
        boolean clean() { return overdue + pastDay29 + withoutReason + nobodysCopy + lostOriginal + notCopied + differs == 0; }
    }

    Report reconcile() {
        LocalDateTime now = LocalDateTime.now(), yesterday = now.minusDays(1);
        Map<String, Row> live = live();
        Map<String, BackupCopyStore.Copy> there = copies.all().stream().collect(Collectors.toMap(BackupCopyStore.Copy::path, Function.identity()));
        // What is no longer there needs no deleting, whether or not its record was ever confirmed.
        records.findDue(now).stream().flatMap(id -> records.findById(id).stream())
                .filter(r -> r.getStoragePath() != null && !there.containsKey(r.getStoragePath()))
                .map(CloudBackupDeletion::getUserId).distinct().forEach(user -> settle(user, now));

        var open = records.findByCancelledAtIsNull();
        Set<String> explained = open.stream().map(CloudBackupDeletion::getStoragePath).filter(Objects::nonNull).collect(Collectors.toSet());
        Set<Long> whole = open.stream().filter(r -> r.getStoragePath() == null && r.getCopyDeletedAt() == null).map(CloudBackupDeletion::getUserId).collect(Collectors.toSet());
        long overdue = open.stream().filter(r -> r.getCopyDeleteAfter() != null && r.getCopyDeleteAfter().isBefore(yesterday)
                && (r.getStoragePath() == null ? r.getCopyDeletedAt() == null : there.containsKey(r.getStoragePath()))).count();
        long pastDay29 = open.stream().filter(r -> r.getReason() == Reason.FILE_DELETED && r.getPurgeAfter().minusDays(1).isBefore(now) && there.containsKey(r.getStoragePath())).count();
        long withoutReason = open.stream().filter(r -> r.getReason() == Reason.UNEXPLAINED).count();
        long nobodys = there.values().stream().filter(c -> !live.containsKey(c.path()) && !explained.contains(c.path()) && !whole.contains(c.userId())
                && !live(c.userId(), c.path())).count();

        Set<String> stored = new HashSet<>();
        live.values().stream().map(Row::user).distinct().forEach(user -> originals.stored(user).forEach(o -> stored.add(o.locator())));
        // Asked again: people go on working while this runs.
        long lost = live.values().stream().filter(r -> !stored.contains(r.path()) && !explained.contains(r.path()) && live(r.user(), r.path())).count();
        long notCopied = !copying ? 0 : live.values().stream().filter(r -> r.since().isBefore(yesterday) && !there.containsKey(r.path())).count();
        List<Row> copied = new ArrayList<>(live.values().stream().filter(r -> there.containsKey(r.path())).toList());
        long differs = copied.stream().filter(r -> there.get(r.path()).size() != r.size()).count();
        Collections.shuffle(copied);
        differs += copied.stream().limit(SAMPLES).filter(r -> there.get(r.path()).size() == r.size() && !r.sha().equals(sha256(there.get(r.path())))).count();

        var report = new Report(overdue, pastDay29, withoutReason, nobodys, lost, notCopied, differs);
        if (report.clean()) log.info("dev-board#3176: {} backup files and their copies agree", live.size());
        else log.error("dev-board#3176: backup copies need a look: {}", report);
        forgetOldRecords(there.keySet());
        return report;
    }
    /** Looks again under the lock: a copy may have been made, or the file restored, since the list was read. */
    private void settle(Long user, LocalDateTime due) {
        tx.executeWithoutResult(status -> {
            users.lockStorageOwner(user);
            Set<String> now = paths(copies.of(user));
            for (var r : records.findByUserIdAndCancelledAtIsNull(user)) {
                if (r.getCopyDeletedAt() != null || r.getCopyDeleteAfter() == null || r.getCopyDeleteAfter().isAfter(due)) continue;
                if (r.getStoragePath() != null && !now.contains(r.getStoragePath()) && !stillKept(user, r.getStoragePath())) {
                    r.setCopyDeletedAt(due);
                    records.save(r);
                }
            }
        });
    }
    private String sha256(BackupCopyStore.Copy copy) {
        try (InputStream in = new DigestInputStream(copies.open(copy), MessageDigest.getInstance("SHA-256"))) {
            in.transferTo(OutputStream.nullOutputStream());
            return HexFormat.of().formatHex(((DigestInputStream) in).getMessageDigest().digest());
        } catch (IOException e) { throw new UncheckedIOException(e); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    /** A record has done its work once the row, the copy and 60 days are gone. */
    private void forgetOldRecords(Set<String> there) {
        LocalDateTime before = LocalDateTime.now().minusDays(KEEP_RECORDS_DAYS);
        tx.executeWithoutResult(status -> records.deleteAll(records.findByCreatedAtBefore(before).stream().filter(r -> {
            LocalDateTime end = r.getCancelledAt() != null ? r.getCancelledAt() : r.getCopyDeletedAt() != null ? r.getCopyDeletedAt() : r.getPurgeAfter() != null ? r.getPurgeAfter() : r.getCreatedAt();
            if (!end.isBefore(before)) return false;
            if (r.getStoragePath() == null) return copies == null || r.getCopyDeletedAt() != null;
            return !there.contains(r.getStoragePath()) && files.findByUserIdAndStoragePath(r.getUserId(), r.getStoragePath()).isEmpty()
                    && parts.findByUserIdAndStoragePath(r.getUserId(), r.getStoragePath()).isEmpty();
        }).toList()));
    }
    private static Set<String> paths(Collection<BackupCopyStore.Copy> found) { return found.stream().map(BackupCopyStore.Copy::path).collect(Collectors.toSet()); }
}
