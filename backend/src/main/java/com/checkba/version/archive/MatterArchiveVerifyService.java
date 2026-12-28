// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.archive;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Independent verifier for tamper-evident the product matter archives ({@code awd-matter-manifest-v1}).
 *
 * <p>Checks:
 * <ol>
 *   <li>Zip Slip traversal protection, duplicate ZIP entry rejection, and Zip Bomb limits.</li>
 *   <li>Presence and schema validation of {@code manifest.json}.</li>
 *   <li>Canonical JSON SHA-256 manifest digest verification.</li>
 *   <li>Per-file SHA-256 and exact byte-length verification, plus missing and unexpected extra file checks.</li>
 *   <li>Optional Ed25519 signature verification (with optional pinned expected public key PEM).</li>
 * </ol>
 */
@Service
public class MatterArchiveVerifyService {

    public static final String STATUS_VERIFIED = "verified";
    public static final String STATUS_UNSIGNED_HASHES_OK = "unsigned-hashes-ok";
    public static final String STATUS_TAMPERED = "tampered";
    public static final String STATUS_UNVERIFIABLE_LEGACY = "unverifiable-legacy";

    public static final int MAX_ENTRIES = MatterArchiveExportService.MAX_ARCHIVE_ENTRIES;
    public static final long MAX_TOTAL_UNCOMPRESSED_BYTES = MatterArchiveExportService.MAX_TOTAL_UNCOMPRESSED_BYTES;
    public static final int MAX_MANIFEST_BYTES = MatterArchiveExportService.MAX_MANIFEST_BYTES;
    private static final int IO_BUFFER_SIZE = 64 * 1024;

    private final ArchiveSigningKeyService signingKeyService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    private int maxEntries = MAX_ENTRIES;
    private long maxTotalUncompressedBytes = MAX_TOTAL_UNCOMPRESSED_BYTES;
    private int maxManifestBytes = MAX_MANIFEST_BYTES;

    public MatterArchiveVerifyService(ArchiveSigningKeyService signingKeyService) {
        this.signingKeyService = signingKeyService;
    }

    /** Test-only hook to verify exact ZIP budget enforcement without multi-gigabyte fixtures. */
    void setLimitsForTest(int maxEntries, long maxTotalBytes, int maxManifestBytes) {
        this.maxEntries = maxEntries;
        this.maxTotalUncompressedBytes = maxTotalBytes;
        this.maxManifestBytes = maxManifestBytes;
    }

    public record VerificationIssue(String code, String path, String message) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("code", code);
            m.put("path", path);
            m.put("message", message);
            return m;
        }
    }

    public record VerificationReport(
            String status,
            boolean valid,
            boolean signed,
            Boolean signatureValid,
            boolean pinnedKeyChecked,
            String keyId,
            String publicKeySha256,
            boolean manifestDigestValid,
            String manifestDigest,
            String schemaVersion,
            String matterName,
            Long matterId,
            String exportedAt,
            String appVersion,
            int checkedFileCount,
            int softDeletedFileCount,
            int historyDeletedFileCount,
            int versionCommitCount,
            int activityEventCount,
            boolean historyTruncated,
            boolean activityTruncated,
            List<VerificationIssue> issues
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("status", status);
            m.put("valid", valid);
            m.put("signed", signed);
            m.put("signatureValid", signatureValid);
            m.put("pinnedKeyChecked", pinnedKeyChecked);
            m.put("keyId", keyId);
            m.put("publicKeySha256", publicKeySha256);
            m.put("manifestDigestValid", manifestDigestValid);
            m.put("manifestDigest", manifestDigest);
            m.put("schemaVersion", schemaVersion);
            m.put("matterName", matterName);
            m.put("matterId", matterId);
            m.put("exportedAt", exportedAt);
            m.put("appVersion", appVersion);
            m.put("checkedFileCount", checkedFileCount);
            m.put("softDeletedFileCount", softDeletedFileCount);
            m.put("historyDeletedFileCount", historyDeletedFileCount);
            m.put("versionCommitCount", versionCommitCount);
            m.put("activityEventCount", activityEventCount);
            m.put("historyTruncated", historyTruncated);
            m.put("activityTruncated", activityTruncated);
            m.put("issues", issues.stream().map(VerificationIssue::toMap).toList());
            return m;
        }
    }

    private record EntryDigest(String sha256, long sizeBytes) {}

    public VerificationReport verify(InputStream zipInputStream, String expectedPublicKeyPem) {
        List<VerificationIssue> issues = new ArrayList<>();
        Map<String, EntryDigest> fileDigests = new HashMap<>();
        Set<String> seenEntries = new HashSet<>();
        byte[] manifestBytes = null;
        int entryCount = 0;
        long totalBytes = 0L;

        try (ZipInputStream zis = new ZipInputStream(zipInputStream, StandardCharsets.UTF_8)) {
            ZipEntry entry;
            byte[] buf = new byte[IO_BUFFER_SIZE];
            while ((entry = zis.getNextEntry()) != null) {
                // Count EVERY entry (including directories) against the archive entry budget.
                entryCount++;
                if (entryCount > maxEntries) {
                    issues.add(new VerificationIssue("ARCHIVE_TOO_MANY_ENTRIES", null,
                            "Archive exceeds maximum allowed entry count"));
                    return failedReport(STATUS_TAMPERED, issues);
                }

                String rawName = entry.getName();
                if (entry.isDirectory()) {
                    // Validate directory path safety, duplicate names, and reject non-empty directory payloads
                    // through the bounded byte-budget reader BEFORE closeEntry() so zero bytes can be drained uncounted.
                    String dirNoSlash = stripTrailingSlashes(rawName);
                    String normalizedDir = dirNoSlash.isEmpty()
                            ? null
                            : SecretPathFilter.normalizeSafeRelativePath(dirNoSlash);
                    if (normalizedDir == null) {
                        issues.add(new VerificationIssue("UNSAFE_ARCHIVE_PATH", rawName,
                                "Archive contains an unsafe or path-traversal entry: " + rawName));
                        return failedReport(STATUS_TAMPERED, issues);
                    }
                    if (!seenEntries.add(normalizedDir)) {
                        issues.add(new VerificationIssue("DUPLICATE_ARCHIVE_ENTRY", normalizedDir,
                                "Archive contains duplicate entry: " + normalizedDir));
                        return failedReport(STATUS_TAMPERED, issues);
                    }
                    long declaredDirSize = entry.getSize();
                    if (declaredDirSize > maxTotalUncompressedBytes - totalBytes) {
                        issues.add(new VerificationIssue("ARCHIVE_SIZE_LIMIT_EXCEEDED", normalizedDir,
                                "Archive exceeds safe uncompressed size limit"));
                        return failedReport(STATUS_TAMPERED, issues);
                    }
                    if (declaredDirSize > 0) {
                        issues.add(new VerificationIssue("DIRECTORY_HAS_PAYLOAD", normalizedDir,
                                "Directory entry must not contain payload bytes: " + normalizedDir));
                        return failedReport(STATUS_TAMPERED, issues);
                    }
                    int dirRead;
                    while ((dirRead = zis.read(buf)) != -1) {
                        if (dirRead > 0) {
                            totalBytes += dirRead;
                            if (totalBytes > maxTotalUncompressedBytes) {
                                issues.add(new VerificationIssue("ARCHIVE_SIZE_LIMIT_EXCEEDED", normalizedDir,
                                        "Archive exceeds safe uncompressed size limit"));
                                return failedReport(STATUS_TAMPERED, issues);
                            }
                            issues.add(new VerificationIssue("DIRECTORY_HAS_PAYLOAD", normalizedDir,
                                    "Directory entry must not contain payload bytes: " + normalizedDir));
                            return failedReport(STATUS_TAMPERED, issues);
                        }
                    }
                    zis.closeEntry();
                    continue;
                }

                String normalized = SecretPathFilter.normalizeSafeRelativePath(rawName);
                if (normalized == null) {
                    issues.add(new VerificationIssue("UNSAFE_ARCHIVE_PATH", rawName,
                            "Archive contains an unsafe or path-traversal entry: " + rawName));
                    return failedReport(STATUS_TAMPERED, issues);
                }
                if (!seenEntries.add(normalized)) {
                    issues.add(new VerificationIssue("DUPLICATE_ARCHIVE_ENTRY", normalized,
                            "Archive contains duplicate entry: " + normalized));
                    return failedReport(STATUS_TAMPERED, issues);
                }

                long declaredSize = entry.getSize();
                if (declaredSize > maxTotalUncompressedBytes - totalBytes) {
                    issues.add(new VerificationIssue("ARCHIVE_SIZE_LIMIT_EXCEEDED", normalized,
                            "Archive exceeds safe uncompressed size limit"));
                    return failedReport(STATUS_TAMPERED, issues);
                }

                if ("manifest.json".equals(normalized)) {
                    if (declaredSize > maxManifestBytes) {
                        issues.add(new VerificationIssue("MANIFEST_TOO_LARGE", normalized,
                                "manifest.json exceeds safe size limit"));
                        return failedReport(STATUS_TAMPERED, issues);
                    }
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    long entryBytes = 0L;
                    int read;
                    while ((read = zis.read(buf)) != -1) {
                        entryBytes += read;
                        totalBytes += read;
                        if (entryBytes > maxManifestBytes || totalBytes > maxTotalUncompressedBytes) {
                            issues.add(new VerificationIssue("MANIFEST_TOO_LARGE", normalized,
                                    "manifest.json exceeds safe size limit"));
                            return failedReport(STATUS_TAMPERED, issues);
                        }
                        baos.write(buf, 0, read);
                    }
                    if (declaredSize >= 0 && declaredSize != entryBytes) {
                        issues.add(new VerificationIssue("ZIP_ENTRY_SIZE_MISMATCH", normalized,
                                "ZIP entry declared size does not match decompressed size: " + normalized));
                        return failedReport(STATUS_TAMPERED, issues);
                    }
                    manifestBytes = baos.toByteArray();
                } else if ("VERIFY.txt".equals(normalized)) {
                    // Drain VERIFY.txt within global size guard.
                    long entryBytes = 0L;
                    int read;
                    while ((read = zis.read(buf)) != -1) {
                        entryBytes += read;
                        totalBytes += read;
                        if (totalBytes > maxTotalUncompressedBytes) {
                            issues.add(new VerificationIssue("ARCHIVE_SIZE_LIMIT_EXCEEDED", normalized,
                                    "Archive exceeds safe uncompressed size limit"));
                            return failedReport(STATUS_TAMPERED, issues);
                        }
                    }
                    if (declaredSize >= 0 && declaredSize != entryBytes) {
                        issues.add(new VerificationIssue("ZIP_ENTRY_SIZE_MISMATCH", normalized,
                                "ZIP entry declared size does not match decompressed size: " + normalized));
                        return failedReport(STATUS_TAMPERED, issues);
                    }
                } else if (normalized.startsWith("files/")) {
                    MessageDigest sha = CanonicalJson.newSha256();
                    long entryBytes = 0L;
                    int read;
                    while ((read = zis.read(buf)) != -1) {
                        sha.update(buf, 0, read);
                        entryBytes += read;
                        totalBytes += read;
                        if (totalBytes > maxTotalUncompressedBytes) {
                            issues.add(new VerificationIssue("ARCHIVE_SIZE_LIMIT_EXCEEDED", normalized,
                                    "Archive exceeds safe uncompressed size limit"));
                            return failedReport(STATUS_TAMPERED, issues);
                        }
                    }
                    if (declaredSize >= 0 && declaredSize != entryBytes) {
                        issues.add(new VerificationIssue("ZIP_ENTRY_SIZE_MISMATCH", normalized,
                                "ZIP entry declared size does not match decompressed size: " + normalized));
                        return failedReport(STATUS_TAMPERED, issues);
                    }
                    fileDigests.put(normalized, new EntryDigest(CanonicalJson.hex(sha.digest()), entryBytes));
                } else {
                    issues.add(new VerificationIssue("UNEXPECTED_FILE", normalized,
                            "Archive contains unexpected top-level file outside files/: " + normalized));
                    // Drain stream safely
                    long entryBytes = 0L;
                    int read;
                    while ((read = zis.read(buf)) != -1) {
                        entryBytes += read;
                        totalBytes += read;
                        if (totalBytes > maxTotalUncompressedBytes) {
                            issues.add(new VerificationIssue("ARCHIVE_SIZE_LIMIT_EXCEEDED", normalized,
                                    "Archive exceeds safe uncompressed size limit"));
                            return failedReport(STATUS_TAMPERED, issues);
                        }
                    }
                    if (declaredSize >= 0 && declaredSize != entryBytes) {
                        issues.add(new VerificationIssue("ZIP_ENTRY_SIZE_MISMATCH", normalized,
                                "ZIP entry declared size does not match decompressed size: " + normalized));
                        return failedReport(STATUS_TAMPERED, issues);
                    }
                }
                zis.closeEntry();
            }
        } catch (IOException e) {
            issues.add(new VerificationIssue("INVALID_ZIP", null, "File is not a valid ZIP archive"));
            return failedReport(STATUS_UNVERIFIABLE_LEGACY, issues);
        }

        if (entryCount == 0 && manifestBytes == null) {
            issues.add(new VerificationIssue("EMPTY_OR_INVALID_ZIP", null, "Archive is empty or not a valid ZIP"));
            return failedReport(STATUS_UNVERIFIABLE_LEGACY, issues);
        }

        if (manifestBytes == null) {
            issues.add(new VerificationIssue("MANIFEST_MISSING", "manifest.json",
                    com.checkba.service.LangText.en("Archive does not contain manifest.json (legacy or non-[[brand]] ZIP)")));
            return failedReport(STATUS_UNVERIFIABLE_LEGACY, issues);
        }

        Map<String, Object> manifest;
        try {
            manifest = objectMapper.readValue(manifestBytes, new TypeReference<>() {});
        } catch (Exception e) {
            issues.add(new VerificationIssue("MANIFEST_INVALID_JSON", "manifest.json",
                    "manifest.json cannot be parsed as valid JSON"));
            return failedReport(STATUS_TAMPERED, issues);
        }

        String schemaVersion = asString(manifest.get("schemaVersion"));
        if (!MatterArchiveExportService.SCHEMA_VERSION.equals(schemaVersion)) {
            issues.add(new VerificationIssue("UNSUPPORTED_SCHEMA", "manifest.json",
                    "Unsupported or missing manifest schemaVersion: " + schemaVersion));
            return failedReport(STATUS_UNVERIFIABLE_LEGACY, issues);
        }

        Map<String, Object> matterMap = asMap(manifest.get("matter"));
        String matterName = matterMap == null ? null : asString(matterMap.get("name"));
        Long matterId = matterMap == null ? null : asLong(matterMap.get("id"));
        String exportedAt = asString(manifest.get("exportedAt"));
        String appVersion = asString(manifest.get("appVersion"));

        // 1. Canonical manifest digest verification
        Map<String, Object> digestMap = asMap(manifest.get("digest"));
        String declaredDigestAlgo = digestMap == null ? null : asString(digestMap.get("algorithm"));
        String declaredCanonicalization = digestMap == null ? null : asString(digestMap.get("canonicalization"));
        String declaredDigestValue = digestMap == null ? null : asString(digestMap.get("value"));
        String computedDigest;
        boolean manifestDigestValid = false;
        try {
            computedDigest = CanonicalJson.manifestDigest(manifest);
            if (!"SHA-256".equals(declaredDigestAlgo) || declaredDigestValue == null) {
                issues.add(new VerificationIssue("MANIFEST_DIGEST_MISSING", "manifest.json",
                        "Manifest is missing SHA-256 digest metadata"));
            } else if (declaredCanonicalization != null && !CanonicalJson.CANONICALIZATION_ID.equals(declaredCanonicalization)) {
                issues.add(new VerificationIssue("UNSUPPORTED_CANONICALIZATION", "manifest.json",
                        "Unsupported manifest canonicalization: " + declaredCanonicalization));
            } else if (!computedDigest.equalsIgnoreCase(declaredDigestValue)) {
                issues.add(new VerificationIssue("MANIFEST_DIGEST_MISMATCH", "manifest.json",
                        "Manifest metadata was altered after export (canonical SHA-256 mismatch)"));
            } else {
                manifestDigestValid = true;
            }
        } catch (Exception e) {
            computedDigest = null;
            issues.add(new VerificationIssue("MANIFEST_CANONICALIZATION_FAILED", "manifest.json",
                    "Failed to canonicalize manifest: " + e.getMessage()));
        }

        // 2. Per-file SHA-256 & missing/extra verification
        List<Object> manifestFilesRaw = asList(manifest.get("files"));
        Set<String> declaredActiveEntries = new HashSet<>();
        int checkedFileCount = 0;
        int softDeletedCount = 0;
        int historyDeletedCount = 0;

        if (manifestFilesRaw == null) {
            issues.add(new VerificationIssue("MANIFEST_FILES_MISSING", "manifest.json",
                    "Manifest is missing the files array"));
        } else {
            for (Object item : manifestFilesRaw) {
                Map<String, Object> fm = asMap(item);
                if (fm == null) {
                    issues.add(new VerificationIssue("MANIFEST_FILE_ENTRY_INVALID", "manifest.json",
                            "Manifest contains a non-object file entry"));
                    continue;
                }
                String status = asString(fm.get("status"));
                String relPath = asString(fm.get("path"));
                String archiveEntry = asString(fm.get("archiveEntry"));

                if ("soft_deleted".equals(status)) {
                    softDeletedCount++;
                    continue;
                }
                if ("deleted_in_history".equals(status)) {
                    historyDeletedCount++;
                    continue;
                }
                if (!"active".equals(status)) {
                    issues.add(new VerificationIssue("UNKNOWN_FILE_STATUS", relPath,
                            "Unknown file status in manifest: " + status));
                    continue;
                }

                String expectedEntry = archiveEntry != null ? archiveEntry : ("files/" + relPath);
                String safeExpected = SecretPathFilter.normalizeSafeRelativePath(expectedEntry);
                if (safeExpected == null || !safeExpected.startsWith("files/")) {
                    issues.add(new VerificationIssue("UNSAFE_MANIFEST_PATH", expectedEntry,
                            "Manifest declares unsafe archiveEntry path: " + expectedEntry));
                    continue;
                }
                declaredActiveEntries.add(safeExpected);

                EntryDigest actual = fileDigests.get(safeExpected);
                if (actual == null) {
                    issues.add(new VerificationIssue("MISSING_FILE", safeExpected,
                            "Declared file is missing from archive: " + safeExpected));
                    continue;
                }

                String expectedSha = asString(fm.get("sha256"));
                Long expectedSize = asLong(fm.get("sizeBytes"));
                checkedFileCount++;

                if (expectedSha == null || !expectedSha.equalsIgnoreCase(actual.sha256())) {
                    issues.add(new VerificationIssue("FILE_HASH_MISMATCH", safeExpected,
                            "File content hash does not match manifest: " + safeExpected));
                } else if (expectedSize != null && expectedSize != actual.sizeBytes()) {
                    issues.add(new VerificationIssue("FILE_SIZE_MISMATCH", safeExpected,
                            "File byte size does not match manifest: " + safeExpected));
                }
            }
        }

        // Reject any extra files in files/ that are not declared in manifest.json.
        for (String presentEntry : fileDigests.keySet()) {
            if (!declaredActiveEntries.contains(presentEntry)) {
                issues.add(new VerificationIssue("UNEXPECTED_FILE", presentEntry,
                        "Archive contains an undeclared file: " + presentEntry));
            }
        }

        // 3. Ed25519 signature verification (always verify against declared digest if valid, or computed digest).
        Map<String, Object> sigMap = asMap(manifest.get("signature"));
        String digestToVerify = (declaredDigestValue != null && declaredDigestValue.matches("^[0-9a-fA-F]{64}$"))
                ? declaredDigestValue.toLowerCase()
                : (computedDigest != null ? computedDigest : "");

        ArchiveSigningKeyService.SignatureCheckResult sigResult;
        boolean hasExpectedPin = expectedPublicKeyPem != null && !expectedPublicKeyPem.isBlank();
        if (!digestToVerify.isEmpty()) {
            sigResult = signingKeyService.verifySignature(digestToVerify, sigMap, expectedPublicKeyPem);
            if (sigResult.errorCode() != null) {
                issues.add(new VerificationIssue(sigResult.errorCode(), "manifest.json", sigResult.errorMessage()));
            }
        } else {
            sigResult = new ArchiveSigningKeyService.SignatureCheckResult(sigMap != null, Boolean.FALSE,
                    hasExpectedPin, null, null, "SIGNATURE_UNVERIFIABLE",
                    "Cannot verify signature without valid manifest digest");
            if (sigMap != null) {
                issues.add(new VerificationIssue("SIGNATURE_UNVERIFIABLE", "manifest.json",
                        "Cannot verify signature without valid manifest digest"));
            }
        }

        int versionCommitCount = 0;
        boolean historyTruncated = false;
        Map<String, Object> vh = asMap(manifest.get("versionHistory"));
        if (vh != null) {
            List<Object> commits = asList(vh.get("commits"));
            if (commits != null) versionCommitCount = commits.size();
            historyTruncated = Boolean.TRUE.equals(vh.get("truncated"));
        }

        int activityEventCount = 0;
        boolean activityTruncated = false;
        Map<String, Object> at = asMap(manifest.get("activityTrail"));
        if (at != null) {
            List<Object> evs = asList(at.get("events"));
            if (evs != null) activityEventCount = evs.size();
            activityTruncated = Boolean.TRUE.equals(at.get("eventsTruncated"))
                    || Boolean.TRUE.equals(at.get("aiConversationsTruncated"));
        }

        boolean allClean = issues.isEmpty() && manifestDigestValid;
        String finalStatus;
        if (!allClean) {
            finalStatus = STATUS_TAMPERED;
        } else if (sigResult.signed() && Boolean.TRUE.equals(sigResult.valid())) {
            finalStatus = STATUS_VERIFIED;
        } else {
            finalStatus = STATUS_UNSIGNED_HASHES_OK;
        }

        return new VerificationReport(
                finalStatus,
                STATUS_VERIFIED.equals(finalStatus) || STATUS_UNSIGNED_HASHES_OK.equals(finalStatus),
                sigResult.signed(),
                sigResult.valid(),
                sigResult.pinnedKeyChecked(),
                sigResult.keyId(),
                sigResult.publicKeySha256(),
                manifestDigestValid,
                computedDigest,
                schemaVersion,
                matterName,
                matterId,
                exportedAt,
                appVersion,
                checkedFileCount,
                softDeletedCount,
                historyDeletedCount,
                versionCommitCount,
                activityEventCount,
                historyTruncated,
                activityTruncated,
                issues
        );
    }

    private static VerificationReport failedReport(String status, List<VerificationIssue> issues) {
        return new VerificationReport(
                status, false, false, null, false, null, null,
                false, null, null, null, null, null, null,
                0, 0, 0, 0, 0, false, false, issues
        );
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object o) {
        return o instanceof List<?> l ? (List<Object>) l : null;
    }

    private static String asString(Object o) {
        return o instanceof String s ? s : null;
    }

    private static String stripTrailingSlashes(String s) {
        if (s == null || s.isEmpty()) return "";
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '/') {
            end--;
        }
        return s.substring(0, end);
    }

    private static Long asLong(Object o) {
        return o instanceof Number n ? n.longValue() : null;
    }
}
