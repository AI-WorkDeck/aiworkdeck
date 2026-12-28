// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.archive;

import com.checkba.util.LogSafe;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.UserActivityLog;
import com.checkba.repository.ProjectAiMessageRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserActivityLogRepository;
import com.checkba.service.LangText;
import com.checkba.service.UserActivityLogService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.util.ProductIdentity;
import com.checkba.version.FileChange;
import com.checkba.version.ProjectRepoService;
import com.checkba.version.VersionEntry;
import com.checkba.version.VersionException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Exports a project/matter into a self-contained, cryptographically tamper-evident {@code .zip}
 * archive containing:
 * <ul>
 *   <li>{@code files/} — active matter documents (excluding secrets, credentials, private keys,
 *       de-identification mapping files, and internal metadata directories).</li>
 *   <li>{@code manifest.json} — canonicalized manifest ({@code awd-matter-manifest-v1}) recording
 *       SHA-256 digests and byte sizes for every active document, soft-deleted document, and
 *       historical/deleted Git version, plus a redacted activity &amp; AI/redline audit trail,
 *       a canonical SHA-256 manifest digest, and an optional local Ed25519 signature.</li>
 *   <li>{@code VERIFY.txt} — bilingual (EN + ZH) independent verification instructions.</li>
 * </ul>
 */
@Service
public class MatterArchiveExportService {

    private static final Logger log = LoggerFactory.getLogger(MatterArchiveExportService.class);

    public static final String SCHEMA_VERSION = "awd-matter-manifest-v1";
    /**
     * Archive budget constants shared verbatim with {@link MatterArchiveVerifyService} and
     * {@code scripts/verify-matter-export.mjs} so no successful export can fail verification due
     * to size or entry-count limits.
     */
    public static final int MAX_ARCHIVE_ENTRIES = 10_000;
    public static final long MAX_TOTAL_UNCOMPRESSED_BYTES = 2L * 1024 * 1024 * 1024; // 2 GiB
    public static final int MAX_MANIFEST_BYTES = 32 * 1024 * 1024; // 32 MiB

    /**
     * Time records of opened files and web pages. They are left out of archives; the manifest and
     * VERIFY.txt say so ({@code excludedEventTypes} / {@code eventsScopeNote}). These types and rows
     * older than the retention period are filtered in the database query, so counts and the safety cap only cover rows in scope.
     */
    static final List<String> EXCLUDED_ACTIVITY_TYPES = List.of(
            "OPEN_FILE", "OPEN_URL", "CLOSE_FILE", "CLOSE_URL", "PAGE_VIEW", "WORK");
    static final String ACTIVITY_SCOPE_NOTE =
            "操作记录不含打开文件和网页的时长记录，且仅含系统保留期内的操作记录 / "
            + "The event list excludes time records of opened files and web pages and contains only events within the system retention period";

    private static final int DEFAULT_MAX_HISTORY_COMMITS = 10_000;
    private static final int DEFAULT_MAX_ACTIVITY_EVENTS = 50_000;
    private static final int DEFAULT_MAX_AI_CONVERSATIONS = 10_000;
    private static final int ACTIVITY_PAGE_SIZE = 500;
    private static final int IO_BUFFER_SIZE = 64 * 1024;

    private final ProjectRepository projectRepository;
    private final ProjectFileRepository projectFileRepository;
    private final ProjectStorageResolver storageResolver;
    private final ProjectRepoService repoService;
    private final ArchiveSigningKeyService signingKeyService;
    private final ObjectMapper prettyMapper;

    private int maxArchiveEntries = MAX_ARCHIVE_ENTRIES;
    private long maxTotalUncompressedBytes = MAX_TOTAL_UNCOMPRESSED_BYTES;
    private int maxManifestBytes = MAX_MANIFEST_BYTES;
    private int maxHistoryCommits = DEFAULT_MAX_HISTORY_COMMITS;
    private int maxActivityEvents = DEFAULT_MAX_ACTIVITY_EVENTS;
    private int maxAiConversations = DEFAULT_MAX_AI_CONVERSATIONS;
    private ZoneId persistenceZone = ZoneId.systemDefault();

    @Autowired(required = false)
    private UserActivityLogRepository activityLogRepository;

    @Autowired(required = false)
    private ProjectAiMessageRepository aiMessageRepository;

    public MatterArchiveExportService(
            ProjectRepository projectRepository,
            ProjectFileRepository projectFileRepository,
            ProjectStorageResolver storageResolver,
            ProjectRepoService repoService,
            ArchiveSigningKeyService signingKeyService) {
        this.projectRepository = projectRepository;
        this.projectFileRepository = projectFileRepository;
        this.storageResolver = storageResolver;
        this.repoService = repoService;
        this.signingKeyService = signingKeyService;
        this.prettyMapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    }

    /** Test wiring hooks for optional repositories and deterministic bounds/timezone. */
    void setActivityLogRepositoryForTest(UserActivityLogRepository repo) {
        this.activityLogRepository = repo;
    }

    void setAiMessageRepositoryForTest(ProjectAiMessageRepository repo) {
        this.aiMessageRepository = repo;
    }

    void setLimitsForTest(int maxEntries, long maxTotalBytes, int maxManifestBytes) {
        this.maxArchiveEntries = maxEntries;
        this.maxTotalUncompressedBytes = maxTotalBytes;
        this.maxManifestBytes = maxManifestBytes;
    }

    void setTrailCapsForTest(int maxCommits, int maxEvents, int maxConversations) {
        this.maxHistoryCommits = maxCommits;
        this.maxActivityEvents = maxEvents;
        this.maxAiConversations = maxConversations;
    }

    void setPersistenceZoneForTest(ZoneId zone) {
        this.persistenceZone = zone == null ? ZoneId.systemDefault() : zone;
    }

    public record ExportResult(
            Path archiveFile,
            String suggestedFileName,
            String manifestDigest,
            boolean signed,
            String keyId,
            int activeFileCount,
            int softDeletedFileCount,
            int historyDeletedFileCount,
            int versionCommitCount,
            int activityEventCount
    ) {}

    private record HashAndSize(String sha256, long sizeBytes) {}

    private record ResolvedDeletedDigest(String sha256, Long sizeBytes, String provenance) {}

    private record PaginatedTrail(
            List<Map<String, Object>> items,
            long totalAvailable,
            boolean truncated
    ) {}

    private record ActiveFileCandidate(
            String relPath,
            Path physicalPath,
            ProjectFile dbRow
    ) {}

    private record VersionSnapshot(
            String commitSha,
            String shortSha,
            String changeType,
            String sha256,
            Long sizeBytes,
            String createdAt,
            String deletedAt,
            String authorName,
            String kind,
            String milestone,
            String message
    ) {
        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("commitSha", commitSha);
            m.put("shortSha", shortSha);
            m.put("changeType", changeType);
            m.put("sha256", sha256);
            m.put("sizeBytes", sizeBytes);
            m.put("createdAt", createdAt);
            m.put("deletedAt", deletedAt);
            m.put("authorName", authorName);
            m.put("kind", kind);
            m.put("milestone", milestone);
            m.put("message", message);
            return m;
        }
    }

    /**
     * Exports a matter into a temporary {@code .zip} file on disk. Caller is responsible for
     * deleting {@link ExportResult#archiveFile()} after streaming/reading it.
     *
     * @param projectId matter ID
     * @param sign      {@code Boolean.TRUE} to require Ed25519 signature, {@code Boolean.FALSE} to
     *                  force unsigned, or {@code null} to sign automatically when a local key exists
     */
    public ExportResult exportToTempFile(long projectId, Boolean sign) {
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> VersionException.userFacing(
                        LangText.of("未找到该项目", "Project not found")));

        boolean shouldSign;
        if (Boolean.TRUE.equals(sign)) {
            if (!signingKeyService.getStatus(projectId).configured()) {
                throw VersionException.userFacing(LangText.of(
                        "当前项目尚未配置 Ed25519 签名密钥，请先生成签名密钥或以仅 SHA-256 模式导出",
                        "No Ed25519 signing key is configured for this matter. Generate a signing key or export without signature."));
            }
            shouldSign = true;
        } else if (Boolean.FALSE.equals(sign)) {
            shouldSign = false;
        } else {
            shouldSign = signingKeyService.getStatus(projectId).configured();
        }

        Instant exportedAt = Instant.now();
        Path projectRoot = storageResolver.projectRoot(projectId);
        Path projectRootReal = resolveRealRoot(projectRoot);

        // 1. Collect DB rows (active + soft-deleted) and identify sensitive mapping/recovery exclusions.
        List<ProjectFile> allDbFiles = projectFileRepository.findByProjectId(projectId);
        Map<Long, ProjectFile> byId = new HashMap<>();
        Set<Long> excludedRecoveryFileIds = new HashSet<>();
        for (ProjectFile pf : allDbFiles) {
            if (pf.getId() != null) byId.put(pf.getId(), pf);
            if (pf.getSensitiveRecoveryFileId() != null) {
                excludedRecoveryFileIds.add(pf.getSensitiveRecoveryFileId());
            }
        }

        int excludedSecretCount = 0;
        int excludedInternalCount = 0;

        TreeMap<String, ActiveFileCandidate> activeCandidates = new TreeMap<>();
        Map<String, List<ProjectFile>> softDeletedByPath = new TreeMap<>();
        Set<String> excludedDbPaths = new HashSet<>();

        for (ProjectFile pf : allDbFiles) {
            if (Boolean.TRUE.equals(pf.getIsFolder())) continue;
            String relPath = deriveRelativePath(projectId, pf, byId);
            if (Boolean.TRUE.equals(pf.getSensitiveMapping())
                    || (pf.getId() != null && excludedRecoveryFileIds.contains(pf.getId()))) {
                if (relPath != null) excludedDbPaths.add(relPath);
                excludedSecretCount++;
                continue;
            }
            if (relPath == null) {
                excludedInternalCount++;
                continue;
            }
            SecretPathFilter.ExclusionReason reason = SecretPathFilter.classifyExclusion(relPath);
            if (reason != SecretPathFilter.ExclusionReason.NONE) {
                excludedDbPaths.add(relPath);
                if (reason == SecretPathFilter.ExclusionReason.SECRET_OR_CREDENTIAL) {
                    excludedSecretCount++;
                } else {
                    excludedInternalCount++;
                }
                continue;
            }

            if (Boolean.TRUE.equals(pf.getIsDeleted())) {
                softDeletedByPath.computeIfAbsent(relPath, ignored -> new ArrayList<>()).add(pf);
            } else {
                Path phys = resolvePhysicalPath(pf, projectRoot, relPath);
                if (projectRootReal != null && SecretPathFilter.isSafeFileInsideRoot(projectRootReal, phys)) {
                    activeCandidates.putIfAbsent(relPath, new ActiveFileCandidate(relPath, phys, pf));
                }
            }
        }

        // Also scan physical projectRoot for any live regular files not yet indexed in ProjectFile
        // (common for local folder projects before reconciliation finishes).
        if (projectRootReal != null && Files.isDirectory(projectRootReal)) {
            int[] extraExcluded = new int[2]; // [0]=secret, [1]=internal
            scanUnindexedPhysicalFiles(projectRootReal, activeCandidates, softDeletedByPath.keySet(), excludedDbPaths, extraExcluded);
            excludedSecretCount += extraExcluded[0];
            excludedInternalCount += extraExcluded[1];
        }

        // Fail fast if entry count (active files + manifest.json + VERIFY.txt) exceeds verifier limit.
        if (activeCandidates.size() + 2 > maxArchiveEntries) {
            throw VersionException.userFacing(LangText.of(
                    "项目文件数量超过防篡改归档上限（最多 " + (maxArchiveEntries - 2) + " 个文件），请分批归档",
                    "This matter exceeds the tamper-evident archive limit (" + (maxArchiveEntries - 2) + " files maximum). Split the matter before exporting."));
        }

        // 2. Inspect JGit version history (read-only) for per-file historical versions & deleted-in-history files.
        boolean versionEnabled = repoService != null && repoService.isInitialized(projectId);
        String headCommitSha = null;
        boolean historyTruncated = false;
        long totalCommitCount = 0L;
        List<Map<String, Object>> commitSummaries = new ArrayList<>();
        Map<String, List<VersionSnapshot>> fileVersionMap = new HashMap<>();
        Set<String> allHistoryPaths = new HashSet<>();

        if (versionEnabled) {
            headCommitSha = repoService.resolveRef(projectId, repoService.mainBranch());
            int fetchLimit = maxHistoryCommits == Integer.MAX_VALUE ? Integer.MAX_VALUE : maxHistoryCommits + 1;
            List<VersionEntry> fetched = repoService.log(projectId, repoService.mainBranch(), fetchLimit);
            List<VersionEntry> commits;
            if (fetched.size() > maxHistoryCommits) {
                historyTruncated = true;
                commits = fetched.subList(0, maxHistoryCommits);
                totalCommitCount = Math.max(fetched.size(), repoService.countCommits(projectId, repoService.mainBranch()));
            } else {
                commits = fetched;
                totalCommitCount = fetched.size();
            }
            // Reverse to chronological order (oldest -> newest) for intuitive audit trail.
            List<VersionEntry> chrono = new ArrayList<>(commits);
            Collections.reverse(chrono);

            for (VersionEntry entry : chrono) {
                String parentRef = (entry.parents() != null && !entry.parents().isEmpty())
                        ? entry.parents().get(0)
                        : (entry.sha() + "^");
                List<FileChange> rawChanges = repoService.diffNameStatus(projectId, parentRef, entry.sha());
                List<Map<String, Object>> visibleChanges = new ArrayList<>();

                for (FileChange fc : rawChanges) {
                    String safePath = SecretPathFilter.normalizeSafeRelativePath(fc.path());
                    if (safePath == null
                            || excludedDbPaths.contains(safePath)
                            || SecretPathFilter.classifyExclusion(safePath) != SecretPathFilter.ExclusionReason.NONE) {
                        continue;
                    }
                    Map<String, Object> cm = new LinkedHashMap<>();
                    cm.put("path", safePath);
                    cm.put("type", fc.type().name());
                    visibleChanges.add(cm);

                    allHistoryPaths.add(safePath);
                    String commitTime = formatInstant(entry.when());
                    String blobSha = null;
                    Long blobSize = null;
                    String deletedAt = null;

                    if (fc.type() == FileChange.Type.DELETE) {
                        deletedAt = commitTime;
                    } else {
                        HashAndSize hs = hashGitBlob(projectId, entry.sha(), safePath);
                        if (hs != null) {
                            blobSha = hs.sha256();
                            blobSize = hs.sizeBytes();
                        }
                    }

                    VersionSnapshot snap = new VersionSnapshot(
                            entry.sha(),
                            entry.sha().length() >= 12 ? entry.sha().substring(0, 12) : entry.sha(),
                            fc.type().name(),
                            blobSha,
                            blobSize,
                            commitTime,
                            deletedAt,
                            SecretPathFilter.redactText(entry.authorName(), 120),
                            entry.kind(),
                            SecretPathFilter.redactText(entry.milestone(), 120),
                            SecretPathFilter.redactText(firstLine(entry.message()), 240)
                    );
                    fileVersionMap.computeIfAbsent(safePath, ignored -> new ArrayList<>()).add(snap);
                }

                Map<String, Object> commitMap = new LinkedHashMap<>();
                commitMap.put("sha", entry.sha());
                commitMap.put("shortSha", entry.sha().length() >= 12 ? entry.sha().substring(0, 12) : entry.sha());
                commitMap.put("parents", entry.parents() == null ? List.of() : entry.parents());
                commitMap.put("timestamp", formatInstant(entry.when()));
                commitMap.put("authorName", SecretPathFilter.redactText(entry.authorName(), 120));
                commitMap.put("kind", entry.kind());
                commitMap.put("milestone", SecretPathFilter.redactText(entry.milestone(), 120));
                commitMap.put("message", SecretPathFilter.redactText(firstLine(entry.message()), 240));
                commitMap.put("changes", visibleChanges);
                commitSummaries.add(commitMap);
            }
        }

        // 3. Collect redacted Activity Log & AI/Redline conversation audit trail (paginated, no silent truncation).
        PaginatedTrail activityEventsTrail = collectRedactedActivityEvents(projectId,
                LocalDateTime.ofInstant(exportedAt, persistenceZone).minusDays(UserActivityLogService.RETENTION_DAYS));
        PaginatedTrail aiConversationsTrail = collectRedactedAiConversations(projectId);
        List<Map<String, Object>> activityEvents = activityEventsTrail.items();
        List<Map<String, Object>> aiConversations = aiConversationsTrail.items();

        // 4. Stream active files directly into a temporary ZIP while hashing every exported byte
        //    and enforcing the exact verifier byte/entry budgets.
        Path tempZip;
        try {
            tempZip = Files.createTempFile("awd-matter-archive-", ".zip");
        } catch (IOException e) {
            throw new IllegalStateException("Failed to create temporary archive file", e);
        }

        long totalActiveBytes = 0L;
        long totalArchiveBytes = 0L;
        int softDeletedCount = 0;
        int historyDeletedCount = 0;
        List<Map<String, Object>> manifestFiles = new ArrayList<>();

        try (OutputStream fos = Files.newOutputStream(tempZip);
             ZipOutputStream zos = new ZipOutputStream(fos, StandardCharsets.UTF_8)) {

            // Stream active files in sorted order and compute exact SHA-256 of streamed bytes.
            Map<String, HashAndSize> exportedHashes = new TreeMap<>();
            for (ActiveFileCandidate candidate : activeCandidates.values()) {
                String zipEntryName = "files/" + candidate.relPath();
                long remainingBudget = maxTotalUncompressedBytes - totalArchiveBytes;
                HashAndSize hs = writeFileEntryToZip(zos, zipEntryName, candidate.physicalPath(), remainingBudget);
                exportedHashes.put(candidate.relPath(), hs);
                totalActiveBytes += hs.sizeBytes();
                totalArchiveBytes += hs.sizeBytes();
            }

            // Build unified sorted file entries (active + soft-deleted + deleted-in-history).
            Set<String> allPaths = new HashSet<>();
            allPaths.addAll(activeCandidates.keySet());
            allPaths.addAll(softDeletedByPath.keySet());
            allPaths.addAll(allHistoryPaths);

            List<String> sortedPaths = new ArrayList<>(allPaths);
            sortedPaths.sort(Comparator.naturalOrder());

            for (String path : sortedPaths) {
                ActiveFileCandidate active = activeCandidates.get(path);
                List<ProjectFile> deletedRows = new ArrayList<>(softDeletedByPath.getOrDefault(path, List.of()));
                deletedRows.sort(Comparator
                        .comparing(ProjectFile::getDeletedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(ProjectFile::getId, Comparator.nullsLast(Comparator.naturalOrder())));
                List<VersionSnapshot> versions = fileVersionMap.getOrDefault(path, List.of());

                List<Map<String, Object>> versionMaps = new ArrayList<>(versions.size());
                for (VersionSnapshot vs : versions) {
                    versionMaps.add(vs.toMap());
                }

                if (active != null) {
                    Map<String, Object> entry = new LinkedHashMap<>();
                    HashAndSize hs = exportedHashes.get(path);
                    ProjectFile pf = active.dbRow();
                    entry.put("path", path);
                    entry.put("archiveEntry", "files/" + path);
                    entry.put("status", "active");
                    entry.put("fileId", pf == null ? null : pf.getId());
                    entry.put("fileUid", pf == null ? null : pf.getUid());
                    entry.put("name", pf != null ? pf.getName() : fileNameOf(path));
                    entry.put("fileType", pf != null ? pf.getFileType() : extensionOf(path));
                    entry.put("sha256", hs.sha256());
                    entry.put("sizeBytes", hs.sizeBytes());
                    entry.put("digestProvenance", "exported_bytes");
                    entry.put("createdAt", pf != null ? formatLocalDateTime(pf.getCreatedAt()) : null);
                    entry.put("updatedAt", pf != null ? formatLocalDateTime(pf.getUpdatedAt()) : null);
                    entry.put("deletedAt", null);
                    entry.put("versions", versionMaps);
                    manifestFiles.add(entry);
                }

                // Always preserve every soft-deleted record even if a new active file replaced the same path.
                // Never attribute a replacement file's active digest or a later row's deletion to an earlier deleted record.
                Set<Integer> claimedDeleteBoundaries = new HashSet<>();
                for (int idx = 0; idx < deletedRows.size(); idx++) {
                    ProjectFile deletedRow = deletedRows.get(idx);
                    ProjectFile nextRow = (idx + 1 < deletedRows.size())
                            ? deletedRows.get(idx + 1)
                            : (active != null ? active.dbRow() : null);
                    softDeletedCount++;
                    boolean pathReused = active != null || deletedRows.size() > 1;
                    ResolvedDeletedDigest resolved = resolveSoftDeletedDigest(
                            deletedRow, nextRow, active, pathReused, projectRoot, projectRootReal, path,
                            versions, claimedDeleteBoundaries);
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("path", path);
                    entry.put("archiveEntry", null);
                    entry.put("status", "soft_deleted");
                    entry.put("fileId", deletedRow.getId());
                    entry.put("fileUid", deletedRow.getUid());
                    entry.put("name", deletedRow.getName());
                    entry.put("fileType", deletedRow.getFileType());
                    entry.put("sha256", resolved.sha256());
                    entry.put("sizeBytes", resolved.sizeBytes());
                    entry.put("digestProvenance", resolved.provenance());
                    entry.put("createdAt", formatLocalDateTime(deletedRow.getCreatedAt()));
                    entry.put("updatedAt", formatLocalDateTime(deletedRow.getUpdatedAt()));
                    String deletedAtIso = formatLocalDateTime(deletedRow.getDeletedAt());
                    if (deletedAtIso == null && !pathReused) {
                        deletedAtIso = lastDeletedAtFromVersions(versions);
                    }
                    entry.put("deletedAt", deletedAtIso != null ? deletedAtIso : formatInstant(exportedAt));
                    entry.put("versions", active == null && deletedRows.size() == 1 ? versionMaps : List.of());
                    manifestFiles.add(entry);
                }

                if (active == null && deletedRows.isEmpty()) {
                    historyDeletedCount++;
                    VersionSnapshot lastKnownBlob = lastNonNullShaVersion(versions);
                    String deletedAtIso = lastDeletedAtFromVersions(versions);
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("path", path);
                    entry.put("archiveEntry", null);
                    entry.put("status", "deleted_in_history");
                    entry.put("fileId", null);
                    entry.put("fileUid", null);
                    entry.put("name", fileNameOf(path));
                    entry.put("fileType", extensionOf(path));
                    entry.put("sha256", lastKnownBlob == null ? null : lastKnownBlob.sha256());
                    entry.put("sizeBytes", lastKnownBlob == null ? null : lastKnownBlob.sizeBytes());
                    entry.put("digestProvenance", lastKnownBlob == null ? "unavailable" : "git_history_blob");
                    entry.put("createdAt", versions.isEmpty() ? null : versions.get(0).createdAt());
                    entry.put("updatedAt", versions.isEmpty() ? null : versions.get(versions.size() - 1).createdAt());
                    entry.put("deletedAt", deletedAtIso);
                    entry.put("versions", versionMaps);
                    manifestFiles.add(entry);
                }
            }

            // 5. Assemble manifest body, compute canonical SHA-256 digest, and optionally sign.
            Map<String, Object> manifest = new LinkedHashMap<>();
            manifest.put("schemaVersion", SCHEMA_VERSION);
            manifest.put("exportedAt", formatInstant(exportedAt));
            manifest.put("appVersion", ProductIdentity.version());

            Map<String, Object> matterMeta = new LinkedHashMap<>();
            matterMeta.put("id", project.getId());
            matterMeta.put("uid", project.getUid());
            matterMeta.put("name", project.getName());
            matterMeta.put("projectType", project.getProjectType());
            manifest.put("matter", matterMeta);

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("activeFileCount", activeCandidates.size());
            summary.put("softDeletedFileCount", softDeletedCount);
            summary.put("historyDeletedFileCount", historyDeletedCount);
            summary.put("totalActiveBytes", totalActiveBytes);
            summary.put("versionCommitCount", commitSummaries.size());
            summary.put("totalVersionCommitCount", totalCommitCount);
            summary.put("historyTruncated", historyTruncated);
            summary.put("activityEventCount", activityEvents.size());
            summary.put("totalActivityEventCount", activityEventsTrail.totalAvailable());
            summary.put("aiConversationCount", aiConversations.size());
            summary.put("totalAiConversationCount", aiConversationsTrail.totalAvailable());
            summary.put("activityTruncated", activityEventsTrail.truncated() || aiConversationsTrail.truncated());
            summary.put("excludedSecretFileCount", excludedSecretCount);
            summary.put("excludedInternalFileCount", excludedInternalCount);
            manifest.put("summary", summary);

            manifest.put("files", manifestFiles);

            Map<String, Object> versionHistory = new LinkedHashMap<>();
            versionHistory.put("enabled", versionEnabled);
            versionHistory.put("headCommitSha", headCommitSha);
            versionHistory.put("complete", !historyTruncated);
            versionHistory.put("truncated", historyTruncated);
            versionHistory.put("exportedCommitCount", commitSummaries.size());
            versionHistory.put("totalCommits", totalCommitCount);
            versionHistory.put("commits", commitSummaries);
            manifest.put("versionHistory", versionHistory);

            Map<String, Object> activityTrail = new LinkedHashMap<>();
            activityTrail.put("redacted", true);
            // Never "complete": EXCLUDED_ACTIVITY_TYPES are always left out. eventsTruncated only
            // means the safety cap was reached.
            activityTrail.put("eventsComplete", false);
            activityTrail.put("excludedEventTypes", EXCLUDED_ACTIVITY_TYPES);
            activityTrail.put("eventsScopeNote", ACTIVITY_SCOPE_NOTE);
            activityTrail.put("eventsTruncated", activityEventsTrail.truncated());
            activityTrail.put("exportedEventCount", activityEvents.size());
            activityTrail.put("totalEventCount", activityEventsTrail.totalAvailable());
            activityTrail.put("aiConversationsComplete", !aiConversationsTrail.truncated());
            activityTrail.put("aiConversationsTruncated", aiConversationsTrail.truncated());
            activityTrail.put("exportedAiConversationCount", aiConversations.size());
            activityTrail.put("totalAiConversationCount", aiConversationsTrail.totalAvailable());
            activityTrail.put("events", activityEvents);
            activityTrail.put("aiConversations", aiConversations);
            manifest.put("activityTrail", activityTrail);

            // Normalize lone UTF-16 surrogates to U+FFFD on the manifest structure BEFORE computing
            // the canonical digest AND before Jackson writes manifest.json so both operate on the
            // exact same UTF-8 string domain (round-trip identical across Java and Node.js).
            manifest = CanonicalJson.normalizeManifestMap(manifest);

            String manifestDigestHex = CanonicalJson.manifestDigest(manifest);
            Map<String, Object> digestBlock = new LinkedHashMap<>();
            digestBlock.put("algorithm", "SHA-256");
            digestBlock.put("canonicalization", CanonicalJson.CANONICALIZATION_ID);
            digestBlock.put("value", manifestDigestHex);
            manifest.put("digest", digestBlock);

            ArchiveSigningKeyService.SignatureBlock sigBlock = null;
            if (shouldSign) {
                sigBlock = signingKeyService.signManifestDigest(projectId, manifestDigestHex).orElse(null);
            }
            manifest.put("signature", sigBlock == null ? null : sigBlock.toMap());

            byte[] manifestJsonBytes = (prettyMapper.writeValueAsString(manifest) + "\n")
                    .getBytes(StandardCharsets.UTF_8);
            if (manifestJsonBytes.length > maxManifestBytes) {
                throw VersionException.userFacing(LangText.of(
                        "归档清单体积超过安全上限（32 MiB），无法导出可核验归档",
                        "Archive manifest exceeds the 32 MiB verification safety limit and cannot be exported."));
            }

            byte[] verifyTxtBytes = buildVerifyTxt(project, exportedAt, manifestDigestHex,
                    sigBlock, activeCandidates.size(), softDeletedCount, historyDeletedCount,
                    historyTruncated, activityEventsTrail.truncated() || aiConversationsTrail.truncated())
                    .getBytes(StandardCharsets.UTF_8);

            if (totalArchiveBytes + manifestJsonBytes.length + verifyTxtBytes.length > maxTotalUncompressedBytes) {
                throw VersionException.userFacing(LangText.of(
                        "归档解压后总大小超过 2 GiB 安全上限，请拆分后导出",
                        "Archive uncompressed size exceeds the 2 GiB verification limit. Split the matter before exporting."));
            }

            writeBytesEntryToZip(zos, "manifest.json", manifestJsonBytes);
            writeBytesEntryToZip(zos, "VERIFY.txt", verifyTxtBytes);

            zos.finish();

            String suggestedName = buildArchiveFileName(project.getName(), exportedAt);
            return new ExportResult(
                    tempZip,
                    suggestedName,
                    manifestDigestHex,
                    sigBlock != null,
                    sigBlock == null ? null : sigBlock.keyId(),
                    activeCandidates.size(),
                    softDeletedCount,
                    historyDeletedCount,
                    commitSummaries.size(),
                    activityEvents.size()
            );
        } catch (Exception e) {
            try {
                Files.deleteIfExists(tempZip);
            } catch (IOException ignored) {
                // ignore cleanup failure
            }
            if (e instanceof VersionException ve) throw ve;
            if (e instanceof IllegalArgumentException iae) throw iae;
            throw new IllegalStateException("Failed to export tamper-evident matter archive", e);
        }
    }

    private HashAndSize writeFileEntryToZip(
            ZipOutputStream zos, String zipEntryName, Path physicalFile, long remainingBudget)
            throws IOException {
        ZipEntry ze = new ZipEntry(zipEntryName);
        ze.setLastModifiedTime(Files.getLastModifiedTime(physicalFile));
        zos.putNextEntry(ze);

        MessageDigest sha = CanonicalJson.newSha256();
        long size = 0L;
        byte[] buf = new byte[IO_BUFFER_SIZE];
        try (InputStream in = Files.newInputStream(physicalFile);
             DigestInputStream din = new DigestInputStream(in, sha)) {
            int read;
            while ((read = din.read(buf)) != -1) {
                size += read;
                if (size > remainingBudget) {
                    throw VersionException.userFacing(LangText.of(
                            "归档解压后总大小超过 2 GiB 安全上限，请拆分后导出",
                            "Archive uncompressed size exceeds the 2 GiB verification limit. Split the matter before exporting."));
                }
                zos.write(buf, 0, read);
            }
        }
        zos.closeEntry();
        return new HashAndSize(CanonicalJson.hex(sha.digest()), size);
    }

    private static void writeBytesEntryToZip(ZipOutputStream zos, String entryName, byte[] data) throws IOException {
        ZipEntry ze = new ZipEntry(entryName);
        ze.setSize(data.length);
        zos.putNextEntry(ze);
        zos.write(data);
        zos.closeEntry();
    }

    private HashAndSize hashGitBlob(long projectId, String commitSha, String relPath) {
        try (InputStream in = repoService.openBlobAtCommit(projectId, commitSha, relPath)) {
            if (in == null) return null;
            return hashStream(in);
        } catch (Exception e) {
            log.debug("Could not hash historical blob {}@{}: {}", LogSafe.chars(relPath), commitSha, LogSafe.why(e));
            return null;
        }
    }

    private ResolvedDeletedDigest resolveSoftDeletedDigest(
            ProjectFile row,
            ProjectFile nextRowOnPath,
            ActiveFileCandidate active,
            boolean pathReused,
            Path projectRoot,
            Path projectRootReal,
            String relPath,
            List<VersionSnapshot> versions,
            Set<Integer> claimedDeleteBoundaries) {
        // 1. Only hash disk bytes if the path was NOT reused (or the deleted row points to a distinct physical path).
        Path phys = resolvePhysicalPath(row, projectRoot, relPath);
        boolean distinctFromActive = active == null || !isSameRealPath(phys, active.physicalPath());
        if (!pathReused && distinctFromActive && projectRootReal != null
                && SecretPathFilter.isSafeFileInsideRoot(projectRootReal, phys)) {
            try (InputStream in = Files.newInputStream(phys)) {
                HashAndSize hs = hashStream(in);
                return new ResolvedDeletedDigest(hs.sha256(), hs.sizeBytes(), "trash_disk_bytes");
            } catch (IOException ignored) {
                // fall through to history lookup
            }
        }

        // 2. When path was NOT reused, the last known git blob for this path unambiguously belongs to this file.
        if (!pathReused) {
            VersionSnapshot last = lastNonNullShaVersion(versions);
            if (last != null && last.sha256() != null) {
                return new ResolvedDeletedDigest(last.sha256(),
                        last.sizeBytes() != null ? last.sizeBytes() : row.getFileSize(),
                        "git_history_blob");
            }
            return new ResolvedDeletedDigest(null, row.getFileSize(), "unavailable");
        }

        // 3. When the path WAS reused (replaced by a newer active file or multiple deletions at same path),
        //    only attribute a git blob if there is an explicit, unclaimed DELETE commit boundary strictly
        //    within THIS row's lifetime window (and never after a subsequent row on the same path existed).
        Instant createdInstant = toInstant(row.getCreatedAt());
        Instant deletedInstant = toInstant(row.getDeletedAt());
        if (createdInstant == null || deletedInstant == null) {
            return new ResolvedDeletedDigest(null, row.getFileSize(), "ambiguous_repeated_path");
        }
        Instant createdSec = createdInstant.truncatedTo(ChronoUnit.SECONDS);
        Instant deletedSec = deletedInstant.truncatedTo(ChronoUnit.SECONDS);

        Instant nextRowCreatedInstant = nextRowOnPath != null ? toInstant(nextRowOnPath.getCreatedAt()) : null;
        if (nextRowOnPath != null && nextRowCreatedInstant == null) {
            // A subsequent row existed on this path without a creation timestamp; cannot prove boundary isolation.
            return new ResolvedDeletedDigest(null, row.getFileSize(), "ambiguous_repeated_path");
        }
        Instant nextRowCreatedSec = nextRowCreatedInstant == null
                ? null
                : nextRowCreatedInstant.truncatedTo(ChronoUnit.SECONDS);

        List<Integer> candidates = new ArrayList<>();
        for (int i = 1; i < versions.size(); i++) {
            if (claimedDeleteBoundaries.contains(i)) continue;
            VersionSnapshot cur = versions.get(i);
            VersionSnapshot prev = versions.get(i - 1);
            if (!"DELETE".equals(cur.changeType()) || prev.sha256() == null) continue;
            Instant delCommitAt = parseInstantOrNull(cur.deletedAt());
            Instant prevCommitAt = parseInstantOrNull(prev.createdAt());
            if (delCommitAt == null) continue;

            // The DELETE commit and its predecessor blob must not precede this row's creation.
            if (delCommitAt.isBefore(createdSec)) {
                continue;
            }
            if (prevCommitAt != null && prevCommitAt.isBefore(createdSec)) {
                continue;
            }

            // If a newer row succeeded this row on the same path, the DELETE commit MUST precede that
            // newer row's existence (never let an earlier soft-deleted row steal a later row's DELETE).
            if (nextRowCreatedSec != null) {
                if (delCommitAt.isAfter(nextRowCreatedSec)) {
                    continue;
                }
                if (nextRowCreatedSec.isAfter(deletedSec) && !delCommitAt.isBefore(nextRowCreatedSec)) {
                    continue;
                }
                if (prevCommitAt != null && nextRowCreatedSec.isAfter(deletedSec)
                        && !prevCommitAt.isBefore(nextRowCreatedSec)) {
                    continue;
                }
                // Same-second creation/deletion requires an explicit subsequent ADD commit in Git to
                // prove this DELETE happened before the replacement rather than deleting the replacement.
                if (delCommitAt.equals(nextRowCreatedSec)) {
                    boolean followedByAdd = (i + 1 < versions.size())
                            && "ADD".equals(versions.get(i + 1).changeType());
                    if (!followedByAdd) {
                        continue;
                    }
                }
            }

            // If a subsequent ADD at this path happened strictly before this row's deletedAt,
            // this DELETE boundary belongs to an earlier generation, not this row.
            if (i + 1 < versions.size()) {
                Instant nextAddAt = parseInstantOrNull(versions.get(i + 1).createdAt());
                if ("ADD".equals(versions.get(i + 1).changeType())
                        && nextAddAt != null && nextAddAt.isBefore(deletedSec)) {
                    continue;
                }
            }
            candidates.add(i);
        }

        if (candidates.size() == 1) {
            int deleteIdx = candidates.get(0);
            claimedDeleteBoundaries.add(deleteIdx);
            VersionSnapshot prev = versions.get(deleteIdx - 1);
            return new ResolvedDeletedDigest(prev.sha256(),
                    prev.sizeBytes() != null ? prev.sizeBytes() : row.getFileSize(),
                    "git_deletion_boundary");
        }

        // Do NOT guess or borrow a replacement or later row's digest.
        return new ResolvedDeletedDigest(null, row.getFileSize(), "ambiguous_repeated_path");
    }

    private static boolean isSameRealPath(Path a, Path b) {
        if (a == null || b == null) return false;
        try {
            return Files.exists(a) && Files.exists(b) && Files.isSameFile(a, b);
        } catch (IOException ignored) {
            return a.toAbsolutePath().normalize().equals(b.toAbsolutePath().normalize());
        }
    }

    private static Instant parseInstantOrNull(String iso) {
        if (iso == null || iso.isBlank()) return null;
        try {
            return Instant.parse(iso);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static HashAndSize hashStream(InputStream in) throws IOException {
        MessageDigest sha = CanonicalJson.newSha256();
        long size = 0L;
        byte[] buf = new byte[IO_BUFFER_SIZE];
        int read;
        while ((read = in.read(buf)) != -1) {
            sha.update(buf, 0, read);
            size += read;
        }
        return new HashAndSize(CanonicalJson.hex(sha.digest()), size);
    }

    private void scanUnindexedPhysicalFiles(
            Path projectRootReal,
            TreeMap<String, ActiveFileCandidate> activeCandidates,
            Set<String> softDeletedPaths,
            Set<String> excludedDbPaths,
            int[] extraExcluded) {
        try {
            Files.walkFileTree(projectRootReal, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(projectRootReal)) return FileVisitResult.CONTINUE;
                    if (Files.isSymbolicLink(dir)) return FileVisitResult.SKIP_SUBTREE;
                    Path rel = projectRootReal.relativize(dir);
                    String norm = SecretPathFilter.normalizeSafeRelativePath(rel.toString());
                    if (norm == null || SecretPathFilter.classifyExclusion(norm + "/_") == SecretPathFilter.ExclusionReason.INTERNAL_METADATA) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (Files.isSymbolicLink(file) || !attrs.isRegularFile()) return FileVisitResult.CONTINUE;
                    String rel = SecretPathFilter.normalizeSafeRelativePath(projectRootReal.relativize(file).toString());
                    if (rel == null) return FileVisitResult.CONTINUE;
                    if (activeCandidates.containsKey(rel) || softDeletedPaths.contains(rel) || excludedDbPaths.contains(rel)) {
                        return FileVisitResult.CONTINUE;
                    }
                    SecretPathFilter.ExclusionReason reason = SecretPathFilter.classifyExclusion(rel);
                    if (reason != SecretPathFilter.ExclusionReason.NONE) {
                        if (reason == SecretPathFilter.ExclusionReason.SECRET_OR_CREDENTIAL) extraExcluded[0]++;
                        else extraExcluded[1]++;
                        return FileVisitResult.CONTINUE;
                    }
                    if (SecretPathFilter.isSafeFileInsideRoot(projectRootReal, file)) {
                        activeCandidates.put(rel, new ActiveFileCandidate(rel, file, null));
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.debug("Physical scan skipped for {}: {}", LogSafe.chars(projectRootReal), LogSafe.why(e));
        }
    }

    private PaginatedTrail collectRedactedActivityEvents(long projectId, LocalDateTime since) {
        if (activityLogRepository == null) return new PaginatedTrail(List.of(), 0L, false);
        long totalAvailable = activityLogRepository.countForArchive(projectId, since, EXCLUDED_ACTIVITY_TYPES);
        List<Map<String, Object>> out = new ArrayList<>();
        int pageNum = 0;
        boolean truncated = false;
        while (out.size() < maxActivityEvents) {
            int remaining = maxActivityEvents - out.size();
            int pageSize = Math.min(ACTIVITY_PAGE_SIZE, remaining);
            Page<UserActivityLog> page = activityLogRepository.findForArchive(
                    projectId, since, EXCLUDED_ACTIVITY_TYPES, PageRequest.of(pageNum, pageSize));
            if (page == null || page.isEmpty()) break;
            for (UserActivityLog row : page.getContent()) {
                if (out.size() >= maxActivityEvents) {
                    truncated = true;
                    break;
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", row.getId());
                m.put("actionType", row.getActionType());
                m.put("targetName", SecretPathFilter.redactText(row.getTargetName(), 240));
                m.put("timestamp", formatLocalDateTime(row.getTimestamp()));
                m.put("durationMs", row.getDuration());
                m.put("metaInfo", SecretPathFilter.redactText(row.getMetaInfo(), 240));
                // Explicitly omit sourceAddress, sourcePort, deviceCharacteristics, and raw user secrets.
                out.add(m);
            }
            if (!page.hasNext()) break;
            if (out.size() >= maxActivityEvents) {
                truncated = true;
                break;
            }
            pageNum++;
        }
        if (totalAvailable < out.size()) {
            totalAvailable = out.size();
        }
        if (totalAvailable > out.size()) {
            truncated = true;
        }
        return new PaginatedTrail(out, totalAvailable, truncated);
    }

    private PaginatedTrail collectRedactedAiConversations(long projectId) {
        if (aiMessageRepository == null) return new PaginatedTrail(List.of(), 0L, false);
        List<Object[]> rows = aiMessageRepository.findArchiveAuditSummariesByProjectId(projectId);
        if (rows == null || rows.isEmpty()) return new PaginatedTrail(List.of(), 0L, false);
        long totalAvailable = rows.size();
        boolean truncated = rows.size() > maxAiConversations;
        List<Map<String, Object>> out = new ArrayList<>(Math.min(rows.size(), maxAiConversations));
        for (Object[] r : rows) {
            if (out.size() >= maxAiConversations) break;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("conversationId", r[0] == null ? null : String.valueOf(r[0]));
            m.put("firstAt", r[1] instanceof LocalDateTime ldt ? formatLocalDateTime(ldt) : null);
            m.put("lastAt", r[2] instanceof LocalDateTime ldt ? formatLocalDateTime(ldt) : null);
            m.put("messageCount", r[3] instanceof Number n ? n.longValue() : 0L);
            m.put("title", r[4] == null ? null : SecretPathFilter.redactText(String.valueOf(r[4]), 160));
            m.put("sourceChannel", r[5] == null ? null : String.valueOf(r[5]));
            out.add(m);
        }
        return new PaginatedTrail(out, totalAvailable, truncated);
    }

    private String deriveRelativePath(long projectId, ProjectFile pf, Map<Long, ProjectFile> byId) {
        String fp = pf.getFilePath();
        String prefix = "projects/" + projectId + "/";
        if (fp != null && !fp.isBlank()) {
            String slash = fp.replace('\\', '/');
            if (slash.startsWith(prefix)) {
                String safe = SecretPathFilter.normalizeSafeRelativePath(slash.substring(prefix.length()));
                if (safe != null) return safe;
            }
        }
        // Fallback: reconstruct relative path from folder parent chain.
        List<String> segments = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        ProjectFile cur = pf;
        while (cur != null && (cur.getId() == null || seen.add(cur.getId()))) {
            if (cur.getName() != null && !cur.getName().isBlank()) {
                segments.add(cur.getName());
            }
            Long parentId = cur.getParentId();
            cur = parentId == null ? null : byId.get(parentId);
        }
        Collections.reverse(segments);
        return SecretPathFilter.normalizeSafeRelativePath(String.join("/", segments));
    }

    private Path resolvePhysicalPath(ProjectFile pf, Path projectRoot, String relPath) {
        if (pf.getFilePath() != null && !pf.getFilePath().isBlank()) {
            try {
                return storageResolver.resolve(pf.getFilePath());
            } catch (Exception ignored) {
                // fall back to projectRoot + relPath
            }
        }
        return projectRoot.resolve(relPath).normalize();
    }

    private static Path resolveRealRoot(Path root) {
        try {
            if (root != null && Files.exists(root)) {
                return root.toRealPath();
            }
        } catch (IOException ignored) {
            // project folder may not exist yet for an empty matter
        }
        return root == null ? null : root.toAbsolutePath().normalize();
    }

    private static VersionSnapshot lastNonNullShaVersion(List<VersionSnapshot> versions) {
        for (int i = versions.size() - 1; i >= 0; i--) {
            if (versions.get(i).sha256() != null) return versions.get(i);
        }
        return null;
    }

    private static String lastDeletedAtFromVersions(List<VersionSnapshot> versions) {
        for (int i = versions.size() - 1; i >= 0; i--) {
            if (versions.get(i).deletedAt() != null) return versions.get(i).deletedAt();
        }
        return null;
    }

    private static String firstLine(String msg) {
        if (msg == null) return null;
        int nl = msg.indexOf('\n');
        return nl >= 0 ? msg.substring(0, nl).trim() : msg.trim();
    }

    private static String fileNameOf(String path) {
        int idx = path.lastIndexOf('/');
        return idx >= 0 ? path.substring(idx + 1) : path;
    }

    private static String extensionOf(String path) {
        String name = fileNameOf(path);
        int dot = name.lastIndexOf('.');
        return (dot > 0 && dot < name.length() - 1) ? name.substring(dot + 1).toLowerCase() : "";
    }

    private static String formatInstant(Instant instant) {
        return instant == null ? null : DateTimeFormatter.ISO_INSTANT.format(instant);
    }

    private Instant toInstant(LocalDateTime ldt) {
        return ldt == null ? null : ldt.atZone(persistenceZone).toInstant();
    }

    private String formatLocalDateTime(LocalDateTime ldt) {
        return ldt == null ? null : DateTimeFormatter.ISO_INSTANT.format(toInstant(ldt));
    }

    private static String buildArchiveFileName(String matterName, Instant exportedAt) {
        String safeName = (matterName == null || matterName.isBlank()) ? "matter" : matterName.trim();
        safeName = safeName.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]+", "_").replaceAll("\\s+", "-");
        if (safeName.length() > 64) safeName = safeName.substring(0, 64);
        String stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC).format(exportedAt);
        return safeName + "-archive-" + stamp + ".zip";
    }

    private static String buildVerifyTxt(
            Project project,
            Instant exportedAt,
            String manifestDigestHex,
            ArchiveSigningKeyService.SignatureBlock sig,
            int activeCount,
            int softDeletedCount,
            int historyDeletedCount,
            boolean historyTruncated,
            boolean activityTruncated) {
        StringBuilder sb = new StringBuilder(1024);
        sb.append(LangText.en("[[brand]] Tamper-Evident Matter Archive\n"));
        sb.append(LangText.zh("[[brand]] 防篡改案卷归档\n"));
        sb.append("=========================================\n\n");
        sb.append("Matter / 案卷: ").append(project.getName()).append(" (ID: ").append(project.getId()).append(")\n");
        sb.append("Exported (UTC) / 导出时间: ").append(formatInstant(exportedAt)).append("\n");
        sb.append("Schema / 格式版本: ").append(SCHEMA_VERSION).append("\n");
        sb.append("Files / 文件数: ").append(activeCount).append(" active");
        if (softDeletedCount > 0 || historyDeletedCount > 0) {
            sb.append(", ").append(softDeletedCount).append(" soft-deleted, ")
              .append(historyDeletedCount).append(" deleted in history (preserved in manifest.json)");
        }
        sb.append("\n");
        if (historyTruncated || activityTruncated) {
            sb.append("Notice / 完整性提示: Trail safety cap reached (historyTruncated=").append(historyTruncated)
              .append(", activityTruncated=").append(activityTruncated)
              .append("); see manifest.json counts.\n");
        }
        sb.append("Event list scope / 操作记录范围: ").append(ACTIVITY_SCOPE_NOTE).append("\n");
        sb.append("Manifest SHA-256 / 清单摘要: ").append(manifestDigestHex).append("\n");
        if (sig != null) {
            sb.append("Ed25519 Signature / 数字签名: PRESENT (keyId=").append(sig.keyId())
              .append(", pubkeySha256=").append(sig.publicKeySha256()).append(")\n");
        } else {
            sb.append("Ed25519 Signature / 数字签名: UNSIGNED (SHA-256 integrity seal only)\n");
        }
        sb.append("\n");
        sb.append("Contents / 归档内容\n");
        sb.append("-------------------\n");
        sb.append("- files/        Exported matter documents (secrets & internal metadata excluded)\n");
        sb.append("- manifest.json Canonical SHA-256 digests, version history (incl. deletions), redacted activity trail\n");
        sb.append("- VERIFY.txt    These independent verification instructions\n\n");
        sb.append("1. Verify with the standalone CLI (Node.js >= 18, zero external dependencies)\n");
        sb.append("   使用独立命令行工具核验（仅需 Node.js >= 18，零第三方依赖）：\n\n");
        sb.append("   node scripts/verify-matter-export.mjs <archive.zip>\n");
        sb.append("   node scripts/verify-matter-export.mjs <archive.zip> --pubkey <firm-public-key.pem>\n\n");
        sb.append(LangText.en("2. Verify inside [[brand]]\n"));
        sb.append(LangText.zh("   在 [[brand]] 内核验：\n\n"));
        sb.append("   Open the matter menu -> Verify archive... and select this .zip file.\n");
        sb.append("   打开项目菜单 -> 核验案卷归档…，选择本 .zip 文件即可自动比对全部哈希与签名。\n\n");
        sb.append("3. Manual spot-check with standard OS tools\n");
        sb.append("   使用系统自带工具手动抽检单个文件：\n\n");
        sb.append("   unzip -q <archive.zip> -d verified-archive\n");
        sb.append("   shasum -a 256 verified-archive/files/<path>   # macOS / Linux\n");
        sb.append("   certutil -hashfile verified-archive\\files\\<path> SHA256   # Windows\n");
        sb.append("   Compare the output against the matching entry's \"sha256\" field in manifest.json.\n");
        return sb.toString();
    }
}
