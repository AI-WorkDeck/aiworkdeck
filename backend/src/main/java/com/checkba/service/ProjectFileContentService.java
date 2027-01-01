// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.mobile.CloudStorageQuotaService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageException;
import com.checkba.storage.StorageService;
import com.checkba.storage.StorageServiceFactory;
import com.checkba.version.WorkSessionService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * Coordinates HTTP content uploads and text_* writes with version snapshots. JPA remains authoritative.
 * Structural operations, watcher reconciliation and other internal writers are not covered by this entry.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ProjectFileContentService {
    private final ProjectFileRepository files;
    private final StorageServiceFactory storageFactory;
    private final ProjectMemberService members;
    private final ProjectFileAccessService access;
    private final ProjectStorageResolver storageResolver;
    private final WorkSessionService sessions;
    private final PlatformTransactionManager transactionManager;
    private final CloudStorageQuotaService quota;
    @PersistenceContext private EntityManager entityManager;
    /**
     * fileId -> (editor session -> highest applied save seq). Only read and written under the project's
     * content lock, so check-then-publish-then-record is atomic per file. In-memory on purpose: an upload
     * still in flight dies with the process, so a restart cannot let an older request land later.
     */
    private final Map<Long, Map<String, Long>> appliedSaves = new ConcurrentHashMap<>();
    /**
     * fileId -> (editor document session -> highest edit generation in a COMPLETE save; dev-board#2262).
     * The generation is read by the editor at export time, so it says what the saved bytes contain.
     * Sessions are per loaded document: a number from before an editor restart or reload never counts.
     */
    private final Map<Long, Map<String, Long>> savedEditGens = new ConcurrentHashMap<>();
    private static final int MAX_SAVE_SESSIONS_PER_FILE = 32;
    /** dev-board#2775: refuses a save over a file that changed on disk and keeps it as a copy. */
    private final SaveConflictGuard conflicts = new SaveConflictGuard();
    private ProjectFileService projectFiles;
    @Value("${storage.subscription-quota.enabled:false}") private boolean subscriptionQuotaEnabled;

    /** Files sent in parts whose total size has not been announced yet. */
    private final java.util.Set<Long> unfinishedUploads = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Setter, not constructor: ProjectFileService is only needed to keep a refused save as a copy (dev-board#2775). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setProjectFileService(@org.springframework.context.annotation.Lazy ProjectFileService projectFiles) {
        this.projectFiles = projectFiles;
    }

    /**
     * repeated: these bytes were already stored, a request whose answer was lost was sent again (dev-board#3198).
     * sha256: of the bytes this upload published, only when the editor sent baseSha256 (dev-board#2775).
     * textLoss: set when the save was not written over the file because it would lose text; it went to a copy.
     */
    public record UploadResult(ProjectFile file, String path, boolean complete, boolean postProcess, boolean repeated, String sha256,
                               TextLossCopy textLoss) {
        public UploadResult(ProjectFile file, String path, boolean complete, boolean postProcess) { this(file, path, complete, postProcess, false, null, null); }
        public UploadResult(ProjectFile file, String path, boolean complete, boolean postProcess, boolean repeated) { this(file, path, complete, postProcess, repeated, null, null); }
    }

    /**
     * dev-board#2775: the copy that holds a save the text check kept off the file; first = made by this save;
     * previous = the copy earlier saves went to, left alone because it was changed or is open elsewhere (else null).
     */
    public record TextLossCopy(ProjectFile copy, boolean first, List<DocxTextGuard.Loss> losses, ProjectFile previous) {}
    /**
     * One editor instance's monotonic save order (query saveSession/saveSeq). Null = unfenced legacy caller.
     * editSession/editGen (dev-board#2262): the loaded document's session and its edit generation at export;
     * null when the editor did not send them.
     */
    public record SaveOrder(String session, long seq, String editSession, Long editGen, Map<String, Integer> intentionalRemovals) {
        public SaveOrder(String session, long seq) { this(session, seq, null, null, Map.of()); }
        public SaveOrder(String session, long seq, String editSession, Long editGen) { this(session, seq, editSession, editGen, Map.of()); }
    }
    public record TextResult(ProjectFile file, String before, String after, boolean changed) {}

    public record OriginalState(com.checkba.storage.RetainedOriginalStore.Snapshot original, String currentSha256, String fileUid,
                                com.checkba.storage.RetainedOriginalStore.Restoration restoration) {}

    public OriginalState originalState(long fileId, long projectId, Long actor) {
        return withContentLock(projectId, () -> {
            ProjectFile file = transaction().execute(status -> { freshContext(); return authorizedFile(fileId, projectId, actor); });
            try {
                var original = originals(projectId).snapshot(file.getUid());
                Path current = StringUtils.hasText(file.getFilePath()) ? storageResolver.resolve(file.getFilePath()) : null;
                return new OriginalState(original, current == null || Files.notExists(current) ? null : contentSha256(current), file.getUid(), originals(projectId).restoration(file.getUid()));
            } catch (IOException error) { throw originalUnavailable(error); }
        });
    }

    public java.util.List<com.checkba.storage.PendingOfficeDraftStore.Draft> officeDrafts(long fileId, long projectId, Long actor) {
        return withContentLock(projectId, () -> {
            ProjectFile file = transaction().execute(status -> { freshContext(); return authorizedFile(fileId, projectId, actor); });
            try { return new com.checkba.storage.PendingOfficeDraftStore(originals(projectId)).list(actor, file.getUid()); }
            catch (IOException error) { throw originalUnavailable(error); }
        });
    }

    public record KeptFile(long fileId, String fileUid, String fileName, String kind, String id,
                           long size, String keptAt, String version, String documentSession) {}

    private void requireRecoveryManager(long projectId, Long actor) {
        if (actor == null || !members.hasWritePermission(projectId, actor) || access.isClient(projectId, actor))
            throw new ContentWriteException(403, "RECOVERY_FORBIDDEN", "RECOVERY_FORBIDDEN");
    }
    public java.util.List<KeptFile> keptFiles(long projectId, Long actor) {
        return withContentLock(projectId, () -> {
            var rows = transaction().execute(status -> { freshContext(); requireRecoveryManager(projectId, actor); return files.findByProjectId(projectId); });
            var result = new java.util.ArrayList<KeptFile>();
            try {
                for (var file : rows) {
                    if (Boolean.TRUE.equals(file.getIsFolder()) || !StringUtils.hasText(file.getUid())) continue;
                    for (var entry : originals(projectId).entries(file.getUid()))
                        result.add(new KeptFile(file.getId(), file.getUid(), file.getName(), entry.kind(), entry.id(), entry.size(), entry.keptAt(), entry.version(), null));
                    for (var draft : new com.checkba.storage.PendingOfficeDraftStore(originals(projectId)).list(actor, file.getUid()))
                        result.add(new KeptFile(file.getId(), file.getUid(), file.getName(), "draft", draft.id(), draft.size(), draft.savedAt(), draft.sha256(), draft.context().documentSession()));
                }
                return java.util.List.copyOf(result);
            } catch (IOException error) { throw originalUnavailable(error); }
        });
    }
    public boolean deleteKeptFile(long projectId, Long actor, KeptFile entry) {
        return withContentLock(projectId, () -> {
            var file = transaction().execute(status -> {
                freshContext(); requireRecoveryManager(projectId, actor);
                var found = files.findById(entry.fileId()).orElseThrow(() -> new ContentWriteException(404, "ORIGINAL_NOT_FOUND", "ORIGINAL_NOT_FOUND"));
                if (!Objects.equals(found.getProjectId(), projectId) || !Objects.equals(found.getUid(), entry.fileUid()))
                    throw new ContentWriteException(409, "IDENTITY_CHANGED", "IDENTITY_CHANGED");
                return found;
            });
            try {
                if ("draft".equals(entry.kind())) {
                    var context = new com.checkba.storage.PendingOfficeDraftStore.Context(actor, file.getUid(), entry.documentSession());
                    return new com.checkba.storage.PendingOfficeDraftStore(originals(projectId)).complete(context, entry.id(), entry.version());
                }
                return originals(projectId).delete(file.getUid(), entry.id(), entry.version());
            } catch (IOException error) { throw originalUnavailable(error); }
        });
    }

    public record RecoveryBytes(InputStream stream, long size) {}

    public RecoveryBytes officeDraft(long fileId, long projectId, Long actor, String session, String id, String sha256) {
        return withContentLock(projectId, () -> {
            ProjectFile file = transaction().execute(status -> { freshContext(); return authorizedFile(fileId, projectId, actor); });
            if (session == null || session.isBlank() || session.length() > 128)
                throw new ContentWriteException(400, "INVALID_SAVE_REQUEST", "INVALID_SAVE_REQUEST");
            var context = new com.checkba.storage.PendingOfficeDraftStore.Context(actor, file.getUid(), session);
            var store = new com.checkba.storage.PendingOfficeDraftStore(originals(projectId));
            try {
                var draft = store.latest(context);
                if (draft == null || !draft.id().equals(id) || !draft.sha256().equals(sha256))
                    throw new ContentWriteException(404, "OFFICE_DRAFT_UNAVAILABLE", "OFFICE_DRAFT_UNAVAILABLE");
                return new RecoveryBytes(store.open(context, id), draft.size());
            } catch (IOException error) { throw originalUnavailable(error); }
        });
    }

    /** The caller drains editor saves before restoring; the SHA fence rejects a stale restore request. */
    public UploadResult restoreOriginal(long fileId, long projectId, Long actor, String expectedSha256) {
        return restoreOriginal(fileId, projectId, actor, expectedSha256, null);
    }

    public UploadResult restoreOriginal(long fileId, long projectId, Long actor, String expectedSha256, String expectedUid) {
        return restoreOriginal(fileId, projectId, actor, expectedSha256, expectedUid, java.util.Set.of());
    }

    public UploadResult restoreOriginal(long fileId, long projectId, Long actor, String expectedSha256, String expectedUid, java.util.Set<String> accepted) {
        return withContentLock(projectId, () -> {
            ProjectFile file = transaction().execute(status -> { freshContext(); return uploadTarget(fileId, projectId, actor, null, true); });
            if (expectedUid != null && !expectedUid.equals(file.getUid()))
                throw new ContentWriteException(409, "IDENTITY_CHANGED", "IDENTITY_CHANGED");
            try {
                var originals = originals(projectId);
                var original = originals.snapshot(file.getUid());
                if (original == null) throw new ContentWriteException(404, "ORIGINAL_NOT_FOUND", "ORIGINAL_NOT_FOUND");
                Path source = storageResolver.resolve(file.getFilePath());
                String current = contentSha256(source);
                if (expectedSha256 == null || !current.equals(expectedSha256))
                    throw new ContentWriteException(409, "CONTENT_CONFLICT", "CONTENT_CONFLICT");
                if (current.equals(original.sha256())) return new UploadResult(file, file.getFilePath(), true, false);
                // Restoring must not destroy the only copy of the edited version either.
                var context = new com.checkba.storage.PendingOfficeDraftStore.Context(actor, file.getUid(), "before-restore-" + current);
                boolean keptCurrent = false;
                if (!accepted.contains(com.checkba.service.office.OfficeSaveGuard.consent(context, "originalStoreFull"))
                        && !accepted.contains(com.checkba.service.office.OfficeSaveGuard.consent(context, "originalUnavailable"))) {
                    try { new com.checkba.storage.PendingOfficeDraftStore(originals).write(context, source, original.sha256(), java.util.List.of(), 0); keptCurrent = true; }
                    catch (IOException failure) {
                        var guard = new com.checkba.service.office.OfficeSaveGuard(originals);
                        var issue = com.checkba.service.office.OfficeSaveGuard.finding(context, com.checkba.service.office.OfficeSaveGuard.storageKind(failure), 1);
                        throw new OfficeLossException("OFFICE_CONTENT_LOSS", guard.keepDecision(source, source, context, 0, java.util.List.of(issue), accepted));
                    }
                }
                ProjectFile fresh = transaction().execute(status -> { freshContext(); return uploadTarget(fileId, projectId, actor, null, true); });
                if (!Objects.equals(file.getUid(), fresh.getUid()) || !Objects.equals(file.getFilePath(), fresh.getFilePath())
                        || !Objects.equals(file.getExternalPath(), fresh.getExternalPath()) || !current.equals(contentSha256(source)))
                    throw new ContentWriteException(409, "CONTENT_CONFLICT", "CONTENT_CONFLICT");
                try (var input = originals.open(file.getUid())) { storage().save(file.getFilePath(), input); }
                touch(file, file.getFilePath(), original.size());
                try {
                    String name = Long.toString(actor);
                    var people = members.getMemberUsers(projectId);
                    if (people != null) for (var person : people) if (Objects.equals(person.getId(), actor)) name = person.getDisplayName() == null ? person.getUsername() : person.getDisplayName();
                    var owner = members.getProjectOwner(projectId);
                    if (owner != null && Objects.equals(owner.getId(), actor)) name = owner.getDisplayName() == null ? owner.getUsername() : owner.getDisplayName();
                    if (!StringUtils.hasText(name)) name = Long.toString(actor);
                    originals.noteRestoration(file.getUid(), new com.checkba.storage.RetainedOriginalStore.Restoration(actor, keptCurrent ? name : "", java.time.Instant.now().toString(), original.sha256()));
                } catch (IOException | RuntimeException markerFailure) { log.warn("Original restored; custodian notice could not be recorded"); }
                return new UploadResult(file, file.getFilePath(), true, true);
            } catch (IOException error) { throw originalUnavailable(error); }
        });
    }

    private com.checkba.storage.RetainedOriginalStore originals(long projectId) {
        return com.checkba.storage.RetainedOriginalStore.forProject(storageResolver.globalRoot(), projectId);
    }

    private static ContentWriteException originalUnavailable(IOException error) {
        String reason = "ORIGINAL_STORE_FULL".equals(error.getMessage()) ? "ORIGINAL_STORE_FULL" : "ORIGINAL_UNAVAILABLE";
        return new ContentWriteException(507, reason, reason);
    }

    private static String contentSha256(Path path) throws IOException {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(path)) {
                byte[] buffer = new byte[65536];
                for (int n; (n = input.read(buffer)) != -1;) digest.update(buffer, 0, n);
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    public static class ContentWriteException extends RuntimeException {
        private final int status;
        private final String reason;
        public ContentWriteException(int status, String reason, String message) {
            super(message); this.status = status; this.reason = reason;
        }
        public int status() { return status; }
        public String reason() { return reason; }
    }

    public static final class OfficeLossException extends ContentWriteException {
        private final com.checkba.storage.PendingOfficeDraftStore.Draft draft;
        OfficeLossException(String reason, com.checkba.storage.PendingOfficeDraftStore.Draft draft) {
            super(422, reason, reason); this.draft = draft;
        }
        public com.checkba.storage.PendingOfficeDraftStore.Draft draft() { return draft; }
    }

    private void guardOfficeUpload(ProjectFile file, Long actor, Path staged, long incoming, Long offset, String totalSize,
                                  SaveOrder saveOrder, java.util.Set<String> accepted, boolean retainOriginal) {
        if (!com.checkba.service.office.OfficeSaveGuard.supports(file.getFileType())
                || !StringUtils.hasText(file.getFilePath()) || !storage().exists(file.getFilePath())) return;
        try {
            long size = Files.size(staged);
            boolean partial = offset != null && offset > 0;
            if (StringUtils.hasText(totalSize)) {
                try { partial |= Long.parseLong(totalSize) != size; }
                catch (NumberFormatException invalid) { partial = true; }
            }
            if (partial && com.checkba.service.office.OfficeSaveGuard.supports(file.getFileType())) throw new ContentWriteException(409, "OFFICE_COMPLETE_EXPORT_REQUIRED", "OFFICE_COMPLETE_EXPORT_REQUIRED");
            if (saveOrder == null && (StringUtils.hasText(totalSize) || offset == null && incoming == size)
                    && replacesNothing(file.getFilePath(), staged)) return;
            String session = saveOrder == null ? java.util.UUID.randomUUID().toString()
                    : StringUtils.hasText(saveOrder.editSession()) ? saveOrder.editSession() : saveOrder.session();
            var context = new com.checkba.storage.PendingOfficeDraftStore.Context(actor, file.getUid(), session);
            var pending = new com.checkba.service.office.OfficeSaveGuard(originals(file.getProjectId())).check(
                    storageResolver.resolve(file.getFilePath()), staged, file.getFileType(), context,
                    saveOrder == null ? 0 : saveOrder.seq(), accepted, retainOriginal, saveOrder == null ? Map.of() : saveOrder.intentionalRemovals());
            if (pending != null) throw new OfficeLossException("OFFICE_CONTENT_LOSS", pending);
        } catch (com.checkba.service.office.OfficeSaveGuard.DecisionRequired failure) {
            throw new OfficeLossException(failure.getMessage(), failure.draft());
        } catch (IOException failure) { throw originalUnavailable(failure); }
    }

    /**
     * A new file's own content arriving (the protected copy of a legacy document): the stored file is still the blank document
     * creation put there, or already these very bytes (a retry after a lost answer). Nothing of the user's can be lost, so
     * a file this server cannot inspect is taken as it is (dev-board#3193). Decided from the stored bytes, never from a client's word.
     */
    private boolean replacesNothing(String key, Path staged) throws IOException {
        return storage().isUntouchedTemplate(key) || Files.mismatch(storageResolver.resolve(key), staged) < 0;
    }

    private record UploadSource(String uid, String key, String externalPath, String type, Path path, String sha256) {}

    private UploadSource uploadSource(ProjectFile file) {
        Path path = StringUtils.hasText(file.getFilePath()) ? storageResolver.resolve(file.getFilePath()) : null;
        try {
            return new UploadSource(file.getUid(), file.getFilePath(), file.getExternalPath(), file.getFileType(), path,
                    path == null || Files.notExists(path) ? null : contentSha256(path));
        } catch (IOException error) { throw originalUnavailable(error); }
    }

    private void requireInspectedSource(UploadSource inspected, ProjectFile current) {
        if (!inspected.equals(uploadSource(current)))
            throw new ContentWriteException(409, "CONTENT_CONFLICT", "CONTENT_CONFLICT");
    }

    /** Receive each complete HTTP request outside the repository lock and outside a DB transaction. */
    public UploadResult upload(long fileId, long projectId, Long actor, InputStream input, long incoming,
                               Long offset, boolean mustExist, String totalSize) throws IOException {
        return upload(fileId, projectId, actor, input, incoming, offset, mustExist, totalSize, null);
    }

    /** saveOrder fences a late, older upload from the same editor session (409 STALE_SAVE, nothing written). */
    public UploadResult upload(long fileId, long projectId, Long actor, InputStream input, long incoming,
                               Long offset, boolean mustExist, String totalSize, SaveOrder saveOrder) throws IOException {
        return upload(fileId, projectId, actor, input, incoming, offset, mustExist, totalSize, saveOrder, java.util.Set.of());
    }

    public UploadResult upload(long fileId, long projectId, Long actor, InputStream input, long incoming,
                               Long offset, boolean mustExist, String totalSize, SaveOrder saveOrder,
                               java.util.Set<String> acceptedOfficeLosses) throws IOException {
        requireNoTransaction();
        if (subscriptionQuotaEnabled && incoming < 0) throw new IllegalArgumentException("Cloud uploads require Content-Length");
        Path staged = Files.createTempFile("awd-content-upload-", ".tmp");
        try {
            Files.copy(input, staged, StandardCopyOption.REPLACE_EXISTING);
            // dev-board#2775: the base FileController received with this request (see SaveConflictGuard).
            SaveConflictGuard.Expected expected = SaveConflictGuard.take(fileId, offset);
            String base = expected == null ? null : expected.base();
            String stagedSha = base == null ? null : SaveConflictGuard.sha256(staged);
            // The text baseline applies to a whole file in one request only. The words of what is being saved are
            // read before taking the lock when the baseline asks for a compare (NONE).
            SaveConflictGuard.Expected textExpected = expected == null || StringUtils.hasText(totalSize) ? null : expected;
            DocxTextGuard.Snapshot savedText = textExpected != null && textExpected.baseline() == SaveConflictGuard.TextBaseline.NONE
                    ? DocxTextGuard.read(staged) : null;
            boolean wrongCoreLink = textExpected != null && DocxTextGuard.wrongCoreLink(staged);
            Object outcome = withContentLock(projectId, () -> {
                if (base != null) {
                    // Before the Office loss check and any version work: a refused save changes nothing here.
                    requireFreshSave(fileId, saveOrder);
                    ProjectFile onDisk = transaction().execute(status -> {
                        freshContext(); return uploadTarget(fileId, projectId, actor, offset, mustExist);
                    });
                    var changed = conflicts.check(onDisk, base, stagedSha, saveOrder == null ? null : saveOrder.session(), storageResolver::resolve);
                    if (changed != null) return changed;
                    // The text baseline says the save would lose text: the file stays as it is (before the revision-count check).
                    var lost = conflicts.checkText(onDisk, textExpected, stagedSha, saveOrder == null ? null : saveOrder.session(),
                            () -> savedText != null ? savedText : DocxTextGuard.read(staged), storageResolver::resolve);
                    // Whatever the baseline says: Word would show the title, author and subject of this file empty.
                    if (lost == null && wrongCoreLink && "docx".equalsIgnoreCase(onDisk.getFileType())) {
                        lost = new SaveConflictGuard.TextLoss(onDisk, java.util.List.of(SaveConflictGuard.OPEN_LOSS));
                    }
                    if (lost != null) { recordAppliedSave(fileId, saveOrder); return lost; }
                }
                requireFreshSave(fileId, saveOrder);
                ProjectFile checked = transaction().execute(status -> {
                    freshContext(); return uploadTarget(fileId, projectId, actor, offset, mustExist);
                });
                UploadSource inspected = uploadSource(checked);
                boolean retainOriginal = false;
                if (com.checkba.service.office.OfficeSaveGuard.supports(checked.getFileType())
                        && StringUtils.hasText(checked.getFilePath()) && storage().exists(checked.getFilePath()) && (saveOrder == null || !appliedSaves.getOrDefault(fileId, Map.of()).containsKey(saveOrder.session()))) {
                    ProjectFile original = transaction().execute(status -> {
                        freshContext();
                        return uploadTarget(fileId, projectId, actor, offset, true);
                    });
                    requireInspectedSource(inspected, original);
                    // Before quota/DB locks: Git uses this same content lock, and only the first
                    // save in an editor session needs the incoming version recorded.
                    boolean standalone = StringUtils.hasText(original.getExternalPath());
                    // dev-board#3186: a save the open-time check could not judge (UNCHECKED) is written over the file; its
                    // opened bytes are kept here too, so "恢复原件" works without the version history.
                    boolean unchecked = textExpected != null && textExpected.baseline() == SaveConflictGuard.TextBaseline.UNCHECKED;
                    boolean versioned = !standalone && sessions.recordVersionedOriginalBeforeSave(projectId, original.getFilePath(), actor);
                    retainOriginal = standalone || unchecked || !versioned;
                }
                guardOfficeUpload(checked, actor, staged, incoming, offset, totalSize, saveOrder, acceptedOfficeLosses, retainOriginal);
                UploadResult result;
                if (subscriptionQuotaEnabled) {
                    // Same order as project deletion: repo -> transaction -> quota owner. The owner
                    // lock survives the local publication and the strict quota metadata update.
                    result = transaction().execute(status -> {
                        freshContext();
                        ProjectFile file = uploadTarget(fileId, projectId, actor, offset, mustExist);
                        Long checkedOwner = entityManager.find(com.checkba.model.entity.Project.class, projectId).getUserId();
                        quota.requireFileCapacity(file, incoming, offset != null && offset > 0);
                        // Quota may wait for its owner row or balance lookup. Its refresh(file) does
                        // not refresh cached project/member/user ACLs. Keep the checked file identity,
                        // clear the read context (DB locks remain), then authorize the actual target.
                        String checkedPath = file.getFilePath();
                        Long checkedSize = file.getFileSize();
                        freshContext();
                        file = uploadTarget(fileId, projectId, actor, offset, mustExist);
                        Long currentOwner = entityManager.find(com.checkba.model.entity.Project.class, projectId).getUserId();
                        if (!Objects.equals(checkedOwner, currentOwner)
                                || !Objects.equals(checkedPath, file.getFilePath())
                                || !Objects.equals(checkedSize, file.getFileSize())) {
                            throw new ContentWriteException(400, "WRITE_CONTEXT_CHANGED", LangText.of(
                                    "文件或项目状态已变化，请重试保存", "The file or project changed; please retry saving"));
                        }
                        requireInspectedSource(inspected, file);
                        String path = uploadPath(file);
                        UploadResult published = publishUpload(file, path, staged, offset, totalSize, saveOrder);
                        int count = files.updateContentMetadataIfCurrent(fileId, projectId, path,
                                storage().getSize(path), null);
                        if (count != 1) throw new IllegalStateException("Uploaded bytes could not be recorded for quota accounting");
                        return published;
                    });
                } else {
                    ProjectFile file = transaction().execute(status -> {
                        freshContext();
                        ProjectFile current = uploadTarget(fileId, projectId, actor, offset, mustExist);
                        requireInspectedSource(inspected, current);
                        uploadPath(current);
                        return current;
                    });
                    result = publishUpload(file, file.getFilePath(), staged, offset, totalSize, saveOrder);
                }
                recordAppliedSave(fileId, saveOrder);
                // Only a complete save is a base: the hash of one chunk is not the hash of the file.
                if (stagedSha != null && result.complete()) {
                    conflicts.recordLastSave(fileId, saveOrder == null ? null : saveOrder.session(), stagedSha);
                    result = new UploadResult(result.file(), result.path(), result.complete(), result.postProcess(), result.repeated(), stagedSha, null);
                }
                if (result.complete()) {
                    Long size = null;
                    try { long measured = storage().getSize(result.path()); if (measured > 0) size = measured; }
                    catch (Exception ignored) { /* Preserve upload's existing best-effort size refresh. */ }
                    touch(result.file(), result.path(), size);
                    recordSavedEditGen(fileId, saveOrder == null ? null : saveOrder.editSession(),
                            saveOrder == null ? null : saveOrder.editGen());
                    if (saveOrder != null && com.checkba.service.office.OfficeSaveGuard.supports(checked.getFileType())
                            && StringUtils.hasText(checked.getUid())) {
                        String documentSession = StringUtils.hasText(saveOrder.editSession()) ? saveOrder.editSession() : saveOrder.session();
                        try { new com.checkba.storage.PendingOfficeDraftStore(originals(projectId)).completeThrough(
                                new com.checkba.storage.PendingOfficeDraftStore.Context(actor, checked.getUid(), documentSession), saveOrder.seq()); }
                        catch (IOException cleanup) { log.warn("Saved document; its recovery draft could not be removed", cleanup); }
                    }
                }
                return result;
            });
            // Outside the content lock: the copy is a new file, and staged is still here.
            if (outcome instanceof SaveConflictGuard.ChangedOnDisk changed) {
                throw conflicts.keepAsCopy(changed, staged, stagedSha, actor, saveOrder == null ? null : saveOrder.session(),
                        projectFiles, storageResolver::resolve);
            }
            if (outcome instanceof SaveConflictGuard.TextLoss lost) {
                return keepTextLossCopy(lost, staged, stagedSha, actor, saveOrder);
            }
            return (UploadResult) outcome;
        } finally {
            try { Files.deleteIfExists(staged); }
            catch (Exception e) { log.warn("未能清理上传暂存文件: {}", staged, e); }
        }
    }

    /** The fresh read, pure transformation and publication share the snapshot lock. Null means no change. */
    public TextResult mutateText(long fileId, long projectId, Long actor, Consumer<ProjectFile> validate,
                                 boolean readExisting, UnaryOperator<String> transform, long maximumBytes) {
        requireNoTransaction();
        return withContentLock(projectId, () -> {
            ProjectFile file = transaction().execute(status -> {
                freshContext();
                ProjectFile current = authorizedFile(fileId, projectId, actor);
                validate.accept(current);
                return current;
            });
            if (!StringUtils.hasText(file.getFilePath())) throw new IllegalStateException("文件没有存储路径: " + fileId);
            String before = "";
            if (readExisting) {
                try (InputStream in = storage().load(file.getFilePath()).getInputStream()) {
                    byte[] bytes = in.readNBytes(Math.toIntExact(maximumBytes + 1));
                    if (bytes.length > maximumBytes) throw new IllegalStateException("文件过大，拒绝整篇改写。");
                    before = new String(bytes, StandardCharsets.UTF_8);
                } catch (IOException e) { throw new StorageException("读取文本失败", e); }
            }
            String after = transform.apply(before);
            if (after == null) return new TextResult(file, before, before, false);
            byte[] bytes = after.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > maximumBytes) throw new IllegalStateException("内容过大，拒绝写入。");
            storage().save(file.getFilePath(), new ByteArrayInputStream(bytes));
            touch(file, file.getFilePath(), (long) bytes.length);
            return new TextResult(file, before, after, true);
        });
    }

    private void requireFreshSave(long fileId, SaveOrder order) {
        if (order == null) return;
        Long applied = appliedSaves.getOrDefault(fileId, Map.of()).get(order.session());
        if (applied != null && order.seq() < applied) {
            throw new ContentWriteException(409, "STALE_SAVE", LangText.of(
                    "该编辑器已保存过更新的内容，本次较早的保存已忽略",
                    "A newer save from this editor already landed; this older save was ignored"));
        }
    }

    private void recordAppliedSave(long fileId, SaveOrder order) {
        if (order == null) return;
        appliedSaves.computeIfAbsent(fileId, id -> new LinkedHashMap<>(16, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                return size() > MAX_SAVE_SESSIONS_PER_FILE;
            }
        }).merge(order.session(), order.seq(), Math::max);
    }

    /** Record a COMPLETE save of fileId whose bytes contain every edit up to editGen of editSession. */
    public void recordSavedEditGen(long fileId, String editSession, Long editGen) {
        if (editSession == null || editSession.isBlank() || editGen == null) return;
        savedEditGens.computeIfAbsent(fileId, id -> java.util.Collections.synchronizedMap(
                new LinkedHashMap<>(16, 0.75f, true) {
                    @Override protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                        return size() > MAX_SAVE_SESSIONS_PER_FILE;
                    }
                })).merge(editSession, editGen, Math::max);
    }

    /** True only if a complete save of this file, from this editor session, contains edit generation editGen. */
    public boolean savedThrough(long fileId, String editSession, long editGen) {
        if (editSession == null) return false;
        Long saved = savedEditGens.getOrDefault(fileId, Map.of()).get(editSession);
        return saved != null && saved >= editGen;
    }

    private ProjectFile uploadTarget(long id, long projectId, Long actor, Long offset, boolean mustExist) {
        ProjectFile file = authorizedFile(id, projectId, actor);
        Long total = files.sumSizeByProjectId(projectId);
        if (storageResolver.exceedsProjectSizeLimit(projectId, total, 0L)) {
            throw new ContentWriteException(400, null, storageResolver.projectSizeLimitMessage());
        }
        if (mustExist && (offset == null || offset == 0)
                && StringUtils.hasText(file.getFilePath()) && !storage().exists(file.getFilePath())) {
            throw new ContentWriteException(409, "FILE_MOVED", LangText.of(
                    "文件已被移动、改名或删除，本次改动尚未保存",
                    "The file was moved, renamed or deleted; your changes have not been saved"));
        }
        return file;
    }

    private ProjectFile authorizedFile(long id, long projectId, Long actor) {
        ProjectFile file = files.findById(id).orElseThrow(() -> new ContentWriteException(
                404, null, LangText.of("文件不存在", "File not found")));
        if (!Objects.equals(file.getProjectId(), projectId) || actor == null
                || !members.hasWritePermission(projectId, actor) || access.isClient(projectId, actor)) {
            throw new ContentWriteException(403, null, LangText.of("无权上传到该文件", "You do not have permission to upload to this file"));
        }
        // dev-board#2021: a tab left open on a file that went to the Recycle Bin kept autosaving into it
        // (the plain-text editor never sends mustExist). Binned rows take no writes from any path.
        if (Boolean.TRUE.equals(file.getIsDeleted())) throw inRecycleBin();
        return file;
    }

    public static ContentWriteException inRecycleBin() {
        return new ContentWriteException(409, "FILE_IN_RECYCLE_BIN", LangText.of(
                "文件已移入回收站，本次改动尚未保存", "The file is in the Recycle Bin; your changes have not been saved"));
    }

    private UploadResult publishUpload(ProjectFile file, String path, Path staged, Long offset, String totalSize, SaveOrder saveOrder) {
        String saved = path;
        boolean repeated = false;
        try {
            long len = Files.size(staged);
            if (offset != null && offset > 0) {
                long current = storage().getSize(path);
                if (current != offset) {
                    if (current < offset + len) throw new ContentWriteException(409, "UPLOAD_OFFSET_MISMATCH", LangText.of(
                            "上传分块位置不一致，请重新上传", "Upload chunk offset mismatch; please upload again"));
                    if (!alreadyStored(path, offset, staged)) throw new ContentWriteException(409, "UPLOAD_CONTENT_MISMATCH", LangText.of(
                            "这个位置已经存有不同的内容，这一段没有写入", "Different content is already stored at this position; this part was not written"));
                    repeated = true;
                }
            } else if (len > 0 && storage().exists(path)) {
                // An explicit position 0 is the first of several parts unless it is the whole announced file. When it
                // arrives again after later parts, replacing the file would cut those off. Without a position the
                // upload is a whole file; only an editor's save with the very same bytes counts as sent again.
                long current = storage().getSize(path);
                boolean firstOfSeveral = offset != null && !isWhole(len, totalSize);
                if (firstOfSeveral ? current >= len : (offset != null || saveOrder != null) && current == len)
                    repeated = alreadyStored(path, 0, staged);
            }
            if (!repeated) try (InputStream input = Files.newInputStream(staged)) {
                saved = offset != null && offset > 0 ? storage().append(path, input) : storage().save(path, input);
            }
        } catch (IOException e) { throw new StorageException("读取上传临时文件失败", e); }
        boolean complete = true;
        boolean postProcess = (offset == null || offset == 0) && !repeated;
        if (!StringUtils.hasText(totalSize)) {
            if (offset != null) unfinishedUploads.add(file.getId());
        } else {
            complete = false;
            try { complete = storage().getSize(saved) >= Long.parseLong(totalSize); }
            catch (Exception e) { log.warn("Failed to check upload completion", e); }
            // The last part may have been stored before anyone knew it was the last: its repeat, which announces the
            // total, is then the one that finishes the file.
            postProcess = complete && (unfinishedUploads.remove(file.getId()) || !repeated);
        }
        return new UploadResult(file, saved, complete, postProcess, repeated);
    }

    private static boolean isWhole(long length, String totalSize) {
        try { return StringUtils.hasText(totalSize) && Long.parseLong(totalSize.trim()) <= length; }
        catch (NumberFormatException notANumber) { return false; }
    }

    private boolean alreadyStored(String path, long offset, Path part) throws IOException {
        try (InputStream stored = storage().load(path).getInputStream(); InputStream sent = Files.newInputStream(part)) {
            stored.skipNBytes(offset);
            byte[] expected;
            while ((expected = sent.readNBytes(1 << 16)).length > 0)
                if (!java.util.Arrays.equals(expected, stored.readNBytes(expected.length))) return false;
            return true;
        }
    }

    /**
     * dev-board#2775: a save the text check kept off the file goes to a copy next to it: the first such save makes
     * the copy, later saves of the same opening overwrite it. The copy is overwritten only while it still holds what
     * this editor last wrote there and no other program has it open; otherwise (edited in another tab or in Word,
     * open in Word, deleted, not writable) it is left as it is and the save goes to a new copy, with the one left
     * behind as {@code previous}. Throws TEXT_LOSS_NOT_KEPT when no copy can be written.
     */
    private UploadResult keepTextLossCopy(SaveConflictGuard.TextLoss lost, Path staged, String stagedSha, Long actor, SaveOrder order) {
        ProjectFile file = lost.file();
        String key = SaveConflictGuard.textLossKey(file.getId(), order == null ? null : order.session(), order == null ? null : order.editSession());
        // One at a time per opening: two overlapping saves must not make two copies.
        synchronized (conflicts.copyLock(key)) {
            ProjectFile previous = null;
            try {
                if (projectFiles != null) {
                    SaveConflictGuard.KeptCopy kept = conflicts.textLossCopy(key);
                    if (kept != null) {
                        previous = projectFiles.findFile(kept.copyId()).filter(f -> !Boolean.TRUE.equals(f.getIsDeleted())).orElse(null);
                        if (overwriteTextLossCopy(file.getId(), file.getProjectId(), order, key, kept, previous, staged, stagedSha)) {
                            return new UploadResult(file, file.getFilePath(), true, false, false, null, new TextLossCopy(previous, false, lost.losses(), null));
                        }
                    }
                    String meta = "{\"origin\":\"save-text-loss\",\"sourceFileId\":" + file.getId() + "}";
                    ProjectFile created = projectFiles.createFileWithContent(file.getProjectId(), file.getParentId(), SaveConflictText.copyName(file.getName()),
                            file.getFileType(), actor, ProjectFileService.ConflictPolicy.RENAME, Files.readAllBytes(staged), meta);
                    if (created != null && created.getId() != null) {
                        conflicts.rememberTextLossCopy(key, created.getId(), stagedSha);
                        log.warn("Save kept off the file (text would be lost): fileId={}, copyId={}, previousCopyId={}", file.getId(), created.getId(),
                                previous == null ? null : previous.getId());
                        return new UploadResult(file, file.getFilePath(), true, false, false, null, new TextLossCopy(created, true, lost.losses(), previous));
                    }
                }
            } catch (ContentWriteException refused) {
                throw refused; // an older save arriving late, or the project is busy: the editor handles both
            } catch (IOException | RuntimeException failure) {
                log.warn("Save kept off the file (text would be lost); the copy could not be written: fileId={}", file.getId(), failure);
            }
            throw new SaveConflictGuard.TextLossNotKeptException(lost.losses());
        }
    }

    /** False = the copy must not or cannot be overwritten; it is unchanged. */
    private boolean overwriteTextLossCopy(long fileId, long projectId, SaveOrder order, String key, SaveConflictGuard.KeptCopy kept, ProjectFile copy,
                                          Path staged, String stagedSha) {
        return withContentLock(projectId, () -> {
            // The file's own check ran before this lock was free again: a newer save may be in the copy by now.
            requireFreshSave(fileId, order);
            if (copy == null || !StringUtils.hasText(copy.getFilePath())) return false;
            try {
                Path onDisk = storageResolver.resolve(copy.getFilePath());
                String current = SaveConflictGuard.currentSha256(copy, storageResolver::resolve);
                if (current == null || !current.equals(kept.sha256()) && !current.equals(stagedSha)
                        || SaveConflictGuard.openInAnotherProgram(onDisk)) return false;
                String path;
                try (InputStream input = Files.newInputStream(staged)) { path = storage().save(copy.getFilePath(), input); }
                conflicts.rememberTextLossCopy(key, copy.getId(), stagedSha);
                Long size = null;
                try { long measured = storage().getSize(path); if (measured > 0) size = measured; }
                catch (Exception ignored) { /* best effort, as for a normal save */ }
                touch(copy, path, size);
                return true;
            } catch (IOException | RuntimeException failure) {
                // Windows: another program holds the copy.
                log.warn("The copy could not be overwritten; the save goes to a new one: fileId={}, copyId={}", fileId, copy.getId(), failure);
                return false;
            }
        });
    }

    /** The disk write has already succeeded: optional metadata failure must not turn it into a failed save. */
    private void touch(ProjectFile file, String path, Long size) {
        try {
            Integer count = transaction().execute(status -> {
                freshContext();
                return files.updateContentMetadataIfCurrent(file.getId(), file.getProjectId(), path, size, LocalDateTime.now());
            });
            if (!Integer.valueOf(1).equals(count)) {
                log.warn("内容已发布，但文件位置/状态已改变，未覆盖元数据: fileId={}", file.getId());
            }
        } catch (Exception e) { log.warn("内容已发布，回写文件元数据失败: fileId={}", file.getId(), e); }
    }

    private String uploadPath(ProjectFile file) {
        if (StringUtils.hasText(file.getFilePath())) return file.getFilePath();
        String name = StringUtils.hasText(file.getName()) ? file.getName() : String.valueOf(file.getId());
        if (file.getFileType() != null && !name.endsWith("." + file.getFileType())) name += "." + file.getFileType();
        StringBuilder parentPath = new StringBuilder();
        ProjectFile current = file;
        int depth = 0;
        while (current.getParentId() != null && depth++ < 20) {
            current = files.findById(current.getParentId()).orElse(null);
            if (current == null) break;
            if (!parentPath.isEmpty()) parentPath.insert(0, "/");
            parentPath.insert(0, current.getName());
        }
        String path = "projects/" + file.getProjectId() + "/" + (parentPath.isEmpty() ? "" : parentPath + "/") + name;
        file.setFilePath(path);
        files.save(file);
        return path;
    }

    private void freshContext() {
        // Only entered in our own transaction, after rejecting callers with pending writes. An OSIV
        // context may still contain the upload preflight's file, owner, global role and membership.
        entityManager.clear();
    }
    private TransactionTemplate transaction() { return new TransactionTemplate(transactionManager); }
    private StorageService storage() { return storageFactory.getStorageService(); }
    private <T> T withContentLock(long projectId, java.util.function.Supplier<T> body) {
        boolean[] entered = {false};
        try {
            return sessions.withFileContentWriteLock(projectId, () -> { entered[0] = true; return body.get(); });
        } catch (com.checkba.version.VersionException e) {
            if (!entered[0] && "VERSION_BUSY".equals(e.getKind())) {
                throw new ContentWriteException(423, "VERSION_BUSY", e.getMessage());
            }
            if (!entered[0] && e.isUserFacing() && e.getKind() == null) {
                throw new ContentWriteException(404, "FILE_MOVED", e.getMessage());
            }
            throw e;
        }
    }
    private void requireNoTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Content writes cannot enter with an active database transaction");
        }
    }
}
