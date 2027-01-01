// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.model.entity.*;
import com.checkba.service.meeting.MeetingTranscriptionService;
import com.checkba.service.mobile.MobileRelayBlobStore;
import com.checkba.service.ocr.OcrExportService;
import com.checkba.storage.StorageService;
import com.checkba.storage.StorageServiceFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.ClassUtils;
import org.springframework.util.ReflectionUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * What belongs to a closed account alone, outside projects: its files and the rows of every table the deletion inventory
 * marks as personal (dev-board#2715). A file goes before the row that names it, and the row stays until the file is gone.
 */
@Component
class AccountPersonalData {
    private static final String PERSONAL = "DELETE_PERSONAL";
    /** Rows found through a personal row, and the query that finds that row's id. */
    private static final Map<Class<?>, String> CHILDREN = new LinkedHashMap<>();
    /** Rows that name a file: removed one by one with it. */
    private static final Set<Class<?>> WITH_FILES = Set.of(ClipboardItem.class, WebFavorite.class);
    /** Their own cleanup deletes the object, then the row, and goes on after the account is gone. */
    private static final List<Class<?>> CLEANED_ELSEWHERE = List.of(MobileFileBackup.class, MobileVersionObject.class);

    static {
        CHILDREN.put(ProjectRemote.class, "x.connectionId in (select o.id from CloudConnection o where o.userId = :user)");
        CHILDREN.put(UserAssistantMatter.class, "x.assistantId in (select o.id from UserAssistant o where o.userId = :user)");
        CHILDREN.put(UserAssistantMemory.class, "x.assistantId in (select o.id from UserAssistant o where o.userId = :user)");
        CHILDREN.put(AssistantAssignmentSeenFile.class, "x.assignmentId in (select o.id from AssistantAssignment o where o.userId = :user)");
        // A used one-time number starts with the 64 characters of its device's id.
        CHILDREN.put(RemoteDeviceNonce.class, "exists (select 1 from RemoteDevice o where o.accountScope = concat('cloud:', cast(:user as string)) "
                + "and x.id like concat(o.id, '%'))");
    }

    private final AccountClosureRegister register;
    private final StorageServiceFactory storages;
    private final MobileRelayBlobStore relay;
    private final OcrExportService ocr;
    private final MeetingTranscriptionService meetings;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;
    /** Entity name to the column that names the person. */
    private final Map<String, String> tables = new LinkedHashMap<>();
    @PersistenceContext
    private EntityManager entityManager;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.mobile.CloudBackupCopyService backupCopies;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.mobile.CloudBackupDeletions backupDeletions;

    AccountPersonalData(AccountClosureRegister register, StorageServiceFactory storages, MobileRelayBlobStore relay, OcrExportService ocr,
                        MeetingTranscriptionService meetings, ObjectMapper json,
                        PlatformTransactionManager transactions) {
        this.register = register;
        this.storages = storages;
        this.relay = relay;
        this.ocr = ocr;
        this.meetings = meetings;
        this.json = json;
        this.transaction = new TransactionTemplate(transactions);
        for (var policy : DeletionPolicyRegistry.load().policies()) {
            if (!PERSONAL.equals(policy.personalAction()) || !PERSONAL.equals(policy.sharedAction())) continue;
            Class<?> type = ClassUtils.resolveClassName(policy.entity(), null);
            // The account row itself goes when the account is closed.
            if (type == User.class || CHILDREN.containsKey(type) || WITH_FILES.contains(type) || CLEANED_ELSEWHERE.contains(type)) continue;
            tables.put(type.getSimpleName(), List.of("userId", "recipientId", "accountScope").stream()
                    .filter(field -> ReflectionUtils.findField(type, field) != null).findFirst()
                    .orElseThrow(() -> new IllegalStateException("No way to find one person's rows in " + policy.table())));
        }
    }

    // ---------- files ----------

    /** Clipboard files, screenshots of favourites, photos still in transit and originals moved to another project. */
    boolean deleteFiles(AccountDeletionJob job) {
        Long user = job.getUserId();
        Failures failures = new Failures();
        for (ClipboardItem item : rows("ClipboardItem", ClipboardItem.class, user)) failures.attempt(() ->
                deleteWithFile(job, ClipboardItem.class, item.getId(), pathOf(item), "clipboard/" + user + "/"));
        for (WebFavorite item : rows("WebFavorite", WebFavorite.class, user)) failures.attempt(() ->
                deleteWithFile(job, WebFavorite.class, item.getId(), item.getImagePath(), "favorites/" + user + "/"));
        // With what a request still running at the closure wrote since.
        ObjectNode[] noted = new ObjectNode[1];
        note(job, saved -> {
            register.rememberFiles(saved, user);
            noted[0] = saved;
        });
        ObjectNode checkpoint = noted[0];
        failures.attempt(() -> {
            if (checkpoint.path("inbox").isEmpty()) return;
            relay.requireNoOldVersions();
            for (JsonNode locator : checkpoint.path("inbox")) failures.attempt(() -> deleteFromRelay(job, locator.asText()));
        });
        for (JsonNode moved : checkpoint.path("moved")) failures.attempt(() -> deleteMovedOriginal(job, moved));
        String created = checkpoint.path("accountCreatedAt").asText(null);
        for (String name : storages.getStorageService().list("avatars"))
            if (name.matches(user + "(_\\d+)?\\.(png|jpe?g|gif|webp)")) failures.attempt(() -> deletePicture(job, "avatars/" + name, created));
        failures.rethrow();
        note(job, saved -> {
            saved.remove("inbox");
            saved.remove("moved");
        });
        return true;
    }

    /**
     * What storage still holds under this person's number although no row names it. Numbers can be given out again after a
     * database was restored, so anything older than the account is left for somebody to look at.
     * Storage says when to the second at best, hence the second's grace.
     */
    boolean deleteObjects(AccountDeletionJob job) {
        Long user = job.getUserId();
        relay.requireNoOldVersions();
        relay.abortUploads(user);
        String created = register.read(job.getCheckpointJson()).path("accountCreatedAt").asText(null);
        Failures failures = new Failures();
        for (MobileRelayBlobStore.StoredObject object : relay.stored(user)) failures.attempt(() -> {
            if (created == null || object.modifiedAt().isBefore(Instant.parse(created).minusSeconds(1))) leave(job, object.locator());
            else deleteFromRelay(job, object.locator());
        });
        failures.rethrow();
        return true;
    }

    /** Text recognised from the project's scans is kept outside it, by the content of the file. What names its projects goes with them; this is for older results that do not. */
    void forgetRecognisedText(Long project) {
        StorageService storage = storages.getStorageService();
        for (String path : entityManager.createQuery("select f.filePath from ProjectFile f where f.projectId = :project and f.filePath is not null", String.class)
                .setParameter("project", project).getResultList()) {
            if (!path.toLowerCase(Locale.ROOT).matches(".*\\.(pdf|png|jpe?g|webp|bmp|gif|tiff?)") || !storage.exists(path)) continue;
            try (InputStream in = storage.load(path).getInputStream()) {
                ocr.forget(DigestUtils.sha256Hex(in));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    List<Long> recordings(Long project) {
        return entityManager.createQuery("select m.id from MeetingRecording m where m.projectId = :project", Long.class)
                .setParameter("project", project).getResultList();
    }

    /** Recordings of the deleted projects that were still out for transcription. Their rows are gone; the register kept the numbers. */
    void deleteRecordingUploads(AccountDeletionJob job) {
        Failures failures = new Failures();
        for (JsonNode project : register.read(job.getCheckpointJson()).path("projects"))
            for (JsonNode recording : project.path("recordings"))
                failures.attempt(() -> meetings.deleteUploads(project.path("id").asLong(), recording.asLong()));
        failures.rethrow();
        note(job, saved -> saved.path("projects").forEach(project -> ((ObjectNode) project).remove("recordings")));
    }

    private void deleteWithFile(AccountDeletionJob job, Class<?> type, Long id, String path, String own) {
        if (path != null && !path.isBlank()) {
            String name = path.startsWith(own) ? path.substring(own.length()) : "/";
            if (name.isBlank() || name.contains("/") || name.contains("\\") || name.startsWith("..")) leave(job, path);
            else deleteForCertain(path);
        }
        transaction.executeWithoutResult(status -> {
            Object row = entityManager.find(type, id);
            if (row != null) entityManager.remove(row);
        });
    }

    /** No row lists the pictures, and numbers can be given out again: see {@link #deleteObjects} for the ones left alone. */
    private void deletePicture(AccountDeletionJob job, String path, String created) {
        long modified;
        try {
            modified = storages.getStorageService().load(path).lastModified();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (created == null || Instant.ofEpochMilli(modified).isBefore(Instant.parse(created).minusSeconds(1))) leave(job, path);
        else deleteForCertain(path);
    }

    private void deleteForCertain(String key) {
        StorageService storage = storages.getStorageService();
        if (!storage.exists(key)) return;
        storage.delete(key);
        if (storage.exists(key)) throw new IllegalStateException("still there after deleting");
    }

    private String pathOf(ClipboardItem item) {
        if (item.getMeta() == null || "TEXT".equals(item.getType())) return null;
        try {
            return json.readTree(item.getMeta()).path("path").asText(null);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("unreadable clipboard record", e);
        }
    }

    private void deleteFromRelay(AccountDeletionJob job, String locator) {
        if (!relay.exists(locator)) return;
        if (!relay.ownedLocator(job.getUserId(), locator)) {
            leave(job, locator);
            return;
        }
        relay.deleteQuietly(locator);
        if (relay.exists(locator)) throw new IllegalStateException("still there after deleting");
    }

    /** An interrupted move leaves the only copy of a file here while its project still lists it; that copy is not touched. */
    private void deleteMovedOriginal(AccountDeletionJob job, JsonNode moved) {
        String path = moved.path("path").asText();
        if (!path.matches("projects/\\d+/\\.mobile-moves/[0-9a-fA-F-]{36}\\.pending")) {
            leave(job, path);
            return;
        }
        if (!storages.getStorageService().exists(path)) return;
        boolean listed = entityManager.createQuery("select count(f) from ProjectFile f where f.id = :id and f.uid = :uid", Long.class)
                .setParameter("id", moved.path("file").asLong()).setParameter("uid", moved.path("uid").asText()).getSingleResult() > 0;
        if (listed) leave(job, path);
        else deleteForCertain(path);
    }

    // ---------- rows ----------

    /** Also catches what a request that was already running wrote after the account was gone. */
    boolean deleteRows(AccountDeletionJob job) {
        Long user = job.getUserId();
        transaction.executeWithoutResult(status -> {
            CHILDREN.forEach((type, whose) -> entityManager.createQuery("delete from " + type.getSimpleName() + " x where " + whose)
                    .setParameter("user", user).executeUpdate());
            tables.forEach((entity, field) -> entityManager.createQuery("delete from " + entity + " x where x." + field + " = :whose")
                    .setParameter("whose", "accountScope".equals(field) ? "cloud:" + user : user).executeUpdate());
            List<MobileFileBackup> late = rows("MobileFileBackup", MobileFileBackup.class, user).stream().filter(row -> !row.isPendingDeletion() || row.isHeld()).toList();
            List<MobileVersionObject> lateParts = rows("MobileVersionObject", MobileVersionObject.class, user).stream().filter(row -> !row.isPendingDeletion()).toList();
            late.forEach(MobileFileBackup::purgeNow);
            lateParts.forEach(row -> row.setPendingDeletion(true));
            if (backupDeletions != null) {
                backupDeletions.files(CloudBackupDeletion.Reason.ACCOUNT_CLOSED, late);
                backupDeletions.parts(CloudBackupDeletion.Reason.ACCOUNT_CLOSED, lateParts);
            }
        });
        return CLEANED_ELSEWHERE.stream().allMatch(type -> entityManager.createQuery(
                "select count(x) from " + type.getSimpleName() + " x where x.userId = :user", Long.class).setParameter("user", user).getSingleResult() == 0)
                && (backupCopies == null || backupCopies.clearedOf(user));
    }

    /** How many rows of each table still belong to this person; tables without any are left out. */
    Map<String, Long> remaining(Long user) {
        Map<String, Long> left = new LinkedHashMap<>();
        transaction.executeWithoutResult(status -> {
            tables.forEach((entity, field) -> count(left, entity, "x." + field + " = :whose", "whose", "accountScope".equals(field) ? "cloud:" + user : user));
            CHILDREN.forEach((type, whose) -> count(left, type.getSimpleName(), whose, "user", user));
            for (Class<?> type : WITH_FILES) count(left, type.getSimpleName(), "x.userId = :user", "user", user);
            for (Class<?> type : CLEANED_ELSEWHERE) count(left, type.getSimpleName(), "x.userId = :user", "user", user);
        });
        return left;
    }

    private void count(Map<String, Long> left, String entity, String whose, String name, Object value) {
        long rows = entityManager.createQuery("select count(x) from " + entity + " x where " + whose, Long.class).setParameter(name, value).getSingleResult();
        if (rows > 0) left.put(entity, rows);
    }

    // ---------- shared ----------

    private <T> List<T> rows(String entity, Class<T> type, Long user) {
        return entityManager.createQuery("select x from " + entity + " x where x.userId = :user", type).setParameter("user", user).getResultList();
    }

    /** Not certainly this person's: written down for somebody to look at, never deleted. */
    private void leave(AccountDeletionJob job, String what) {
        note(job, checkpoint -> {
            ArrayNode left = checkpoint.withArray("left");
            for (JsonNode known : left) if (what.equals(known.asText())) return;
            // After a replay it may be known by its digest only.
            String digest = AccountClosureLedger.digest(what);
            left.removeIf(known -> digest.equals(known.asText()));
            left.add(what);
        });
    }

    private void note(AccountDeletionJob job, java.util.function.Consumer<ObjectNode> change) { register.note(job.getId(), change); }

    /** Goes on with the rest after one failure and reports the first at the end. */
    private static final class Failures {
        private RuntimeException first;

        void attempt(Runnable work) {
            try {
                work.run();
            } catch (RuntimeException e) {
                if (first == null) first = e;
            }
        }

        void rethrow() { if (first != null) throw first; }
    }
}
