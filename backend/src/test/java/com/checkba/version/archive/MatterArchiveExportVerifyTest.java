// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.archive;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.UserActivityLog;
import com.checkba.repository.ProjectAiMessageRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserActivityLogRepository;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageProperties;
import com.checkba.version.ProjectRepoService;
import com.checkba.version.VersionException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.EdECPrivateKey;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

class MatterArchiveExportVerifyTest {

    @TempDir
    Path tempDir;

    private ProjectRepository projectRepository;
    private ProjectFileRepository projectFileRepository;
    private UserActivityLogRepository activityLogRepository;
    private ProjectAiMessageRepository aiMessageRepository;
    private ProjectStorageResolver storageResolver;
    private ProjectRepoService repoService;
    private ArchiveSigningKeyService signingKeyService;
    private MatterArchiveExportService exportService;
    private MatterArchiveVerifyService verifyService;
    private final ObjectMapper mapper = new ObjectMapper();

    private static final long PROJECT_ID = 42L;

    @BeforeEach
    void setUp() throws Exception {
        projectRepository = Mockito.mock(ProjectRepository.class);
        projectFileRepository = Mockito.mock(ProjectFileRepository.class);
        activityLogRepository = Mockito.mock(UserActivityLogRepository.class);
        aiMessageRepository = Mockito.mock(ProjectAiMessageRepository.class);

        StorageProperties props = new StorageProperties();
        props.getLocal().setRootPath(tempDir.resolve("data").toString());
        props.getLocal().setTemplatePath(tempDir.resolve("template.docx").toString());

        storageResolver = new ProjectStorageResolver(props, projectRepository);
        repoService = new ProjectRepoService(storageResolver);
        signingKeyService = new ArchiveSigningKeyService(storageResolver, "");
        exportService = new MatterArchiveExportService(
                projectRepository, projectFileRepository, storageResolver, repoService, signingKeyService);
        exportService.setActivityLogRepositoryForTest(activityLogRepository);
        exportService.setAiMessageRepositoryForTest(aiMessageRepository);
        verifyService = new MatterArchiveVerifyService(signingKeyService);

        Project project = new Project();
        project.setId(PROJECT_ID);
        project.setUid("matter-uid-42");
        project.setName("Acme M&A Dispute");
        project.setProjectType("LITIGATION");
        when(projectRepository.findById(PROJECT_ID)).thenReturn(Optional.of(project));
    }

    @Test
    void ed25519SeedDerivationMatchesJcaPublicKey() throws Exception {
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] seed = ((EdECPrivateKey) kp.getPrivate()).getBytes().orElseThrow();
        byte[] derivedRaw = ArchiveSigningKeyService.Ed25519PublicFromSeed.derivePublicKey(seed);
        byte[] jcaSpki = kp.getPublic().getEncoded();
        byte[] jcaRaw = new byte[32];
        System.arraycopy(jcaSpki, jcaSpki.length - 32, jcaRaw, 0, 32);
        assertArrayEquals(jcaRaw, derivedRaw, "RFC 8032 derived Ed25519 public key must match JCA exactly");
    }

    @Test
    void exportAndVerifyUnsigned_preservesSoftDeletedAndHistoryDeletedAndExcludesSecrets() throws Exception {
        Path root = storageResolver.projectRoot(PROJECT_ID);
        Files.createDirectories(root.resolve("Contracts"));
        Files.writeString(root.resolve("Contracts/SPA.txt"), "Purchase price is $10,000,000.", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("Notes.md"), "Initial legal memo", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("OldDraft.txt"), "Draft that will be deleted from git history", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("TrashDoc.txt"), "Soft deleted evidence file", StandardCharsets.UTF_8);

        // Secrets & credentials that MUST be excluded from archive
        Files.writeString(root.resolve(".env"), "TEST_ENV_ENTRY=placeholder-value", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("firm-private.pem"), "SYNTHETIC_PEM_BODY_FOR_EXCLUSION_TEST\n", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("credentials.json"), "{\"credential\":\"placeholder\"}", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("deid-mapping.json"), "{\"PERSON_1\":\"John Doe\"}", StandardCharsets.UTF_8);

        // Initialize real JGit version history: commit 1 -> modify SPA & delete OldDraft -> commit 2
        repoService.init(PROJECT_ID, "Counsel Zhang", "zhang@firm.local");
        Files.writeString(root.resolve("Contracts/SPA.txt"), "Purchase price is $12,500,000 (revised).", StandardCharsets.UTF_8);
        Files.delete(root.resolve("OldDraft.txt"));
        repoService.commitAll(PROJECT_ID, "Revise SPA price and remove superseded draft", "session", null, "Counsel Zhang", "zhang@firm.local");

        ProjectFile spa = makeFile(1L, "SPA.txt", "projects/42/Contracts/SPA.txt", "txt", false, null);
        ProjectFile notes = makeFile(2L, "Notes.md", "projects/42/Notes.md", "md", false, null);
        ProjectFile trashed = makeFile(3L, "TrashDoc.txt", "projects/42/TrashDoc.txt", "txt", true, LocalDateTime.of(2026, 12, 19, 10, 0));
        ProjectFile mapping = makeFile(4L, "deid-mapping.json", "projects/42/deid-mapping.json", "json", false, null);
        mapping.setSensitiveMapping(true);
        when(projectFileRepository.findByProjectId(PROJECT_ID)).thenReturn(List.of(spa, notes, trashed, mapping));

        String syntheticApiToken = "sk-" + "a".repeat(20);
        String syntheticBearer = "Bearer " + "b".repeat(24);
        String syntheticAwdKey = "awdk_" + "c".repeat(12);
        UserActivityLog act = new UserActivityLog();
        act.setId(100L);
        act.setProjectId(PROJECT_ID);
        act.setActionType("EDIT_FILE");
        act.setTargetName("SPA.txt");
        act.setTimestamp(LocalDateTime.of(2026, 12, 19, 11, 30));
        act.setDuration(45_000L);
        act.setSourceAddress("10.0.0.99");
        act.setMetaInfo("{\"note\":\"used " + syntheticBearer + " and " + syntheticApiToken + "\"}");
        when(activityLogRepository.countForArchive(eq(PROJECT_ID), any(), any())).thenReturn(1L);
        when(activityLogRepository.findForArchive(eq(PROJECT_ID), any(), any(), any(Pageable.class)))
                .thenAnswer(inv -> {
                    Pageable p = inv.getArgument(3);
                    if (p.getPageNumber() == 0) {
                        return new PageImpl<>(List.of(act), p, 1L);
                    }
                    return new PageImpl<>(List.of(), p, 1L);
                });

        List<Object[]> aiRows = new ArrayList<>();
        aiRows.add(new Object[]{
                "conv-1",
                LocalDateTime.of(2026, 12, 19, 11, 0),
                LocalDateTime.of(2026, 12, 19, 11, 15),
                6L,
                "Review SPA indemnity with key " + syntheticAwdKey,
                "desktop"
        });
        when(aiMessageRepository.findArchiveAuditSummariesByProjectId(PROJECT_ID)).thenReturn(aiRows);

        MatterArchiveExportService.ExportResult exported = exportService.exportToTempFile(PROJECT_ID, false);
        try {
            assertFalse(exported.signed());
            assertEquals(2, exported.activeFileCount());
            assertEquals(1, exported.softDeletedFileCount());
            assertEquals(1, exported.historyDeletedFileCount());

            byte[] zipBytes = Files.readAllBytes(exported.archiveFile());
            Map<String, byte[]> entries = readAllZipEntries(zipBytes);

            assertTrue(entries.containsKey("manifest.json"));
            assertTrue(entries.containsKey("VERIFY.txt"));
            assertTrue(entries.containsKey("files/Contracts/SPA.txt"));
            assertTrue(entries.containsKey("files/Notes.md"));

            // Secret & soft-deleted files must NOT be in files/
            assertFalse(entries.containsKey("files/.env"));
            assertFalse(entries.containsKey("files/firm-private.pem"));
            assertFalse(entries.containsKey("files/credentials.json"));
            assertFalse(entries.containsKey("files/deid-mapping.json"));
            assertFalse(entries.containsKey("files/TrashDoc.txt"));

            String manifestText = new String(entries.get("manifest.json"), StandardCharsets.UTF_8);
            assertTrue(manifestText.contains("EDIT_FILE"), "Activity row must be exported, or the redaction checks below prove nothing");
            assertFalse(manifestText.contains(syntheticApiToken), "API key must be redacted from activity trail");
            assertFalse(manifestText.contains(syntheticBearer), "Bearer token must be redacted from activity trail");
            assertFalse(manifestText.contains(syntheticAwdKey), "Account token must be redacted from AI title");
            assertFalse(manifestText.contains("10.0.0.99"), "IP address must not leak into archive");
            assertFalse(manifestText.contains("BEGIN PRIVATE KEY"), "Private key must never appear in archive");

            Map<String, Object> manifest = mapper.readValue(manifestText, new TypeReference<>() {});
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> filesList = (List<Map<String, Object>>) manifest.get("files");
            Map<String, Object> trashEntry = filesList.stream()
                    .filter(f -> "TrashDoc.txt".equals(f.get("path")))
                    .findFirst().orElseThrow();
            assertEquals("soft_deleted", trashEntry.get("status"));
            assertNotNull(trashEntry.get("deletedAt"), "Soft-deleted entry must preserve deletedAt");
            assertNotNull(trashEntry.get("sha256"), "Soft-deleted entry must preserve SHA-256");

            Map<String, Object> historyDeletedEntry = filesList.stream()
                    .filter(f -> "OldDraft.txt".equals(f.get("path")))
                    .findFirst().orElseThrow();
            assertEquals("deleted_in_history", historyDeletedEntry.get("status"));
            assertNotNull(historyDeletedEntry.get("deletedAt"), "History-deleted file must preserve deletedAt");
            assertNotNull(historyDeletedEntry.get("sha256"), "History-deleted file must preserve prior blob SHA-256");

            // Verify unsigned archive passes with unsigned-hashes-ok
            MatterArchiveVerifyService.VerificationReport report =
                    verifyService.verify(new ByteArrayInputStream(zipBytes), null);
            assertEquals(MatterArchiveVerifyService.STATUS_UNSIGNED_HASHES_OK, report.status());
            assertTrue(report.valid());
            assertFalse(report.signed());
            assertTrue(report.manifestDigestValid());
            assertEquals(2, report.checkedFileCount());
            assertEquals(1, report.softDeletedFileCount());
            assertEquals(1, report.historyDeletedFileCount());
            assertTrue(report.issues().isEmpty());
        } finally {
            Files.deleteIfExists(exported.archiveFile());
        }
    }

    @Test
    void exportAndVerifySigned_detectsByteFlipMetadataTamperAndWrongPublicKey() throws Exception {
        Path root = storageResolver.projectRoot(PROJECT_ID);
        Files.createDirectories(root);
        Files.writeString(root.resolve("Contract.txt"), "Original contract clause 1.", StandardCharsets.UTF_8);

        ProjectFile contract = makeFile(10L, "Contract.txt", "projects/42/Contract.txt", "txt", false, null);
        when(projectFileRepository.findByProjectId(PROJECT_ID)).thenReturn(List.of(contract));

        // Generate per-project Ed25519 signing key
        ArchiveSigningKeyService.SigningKeyStatus keyStatus = signingKeyService.generateProjectKey(PROJECT_ID, false);
        assertTrue(keyStatus.configured());
        assertEquals("project", keyStatus.scope());
        assertNotNull(keyStatus.keyId());
        assertNotNull(keyStatus.publicKeyPem());
        assertFalse(keyStatus.publicKeyPem().contains("PRIVATE KEY"));

        MatterArchiveExportService.ExportResult exported = exportService.exportToTempFile(PROJECT_ID, true);
        try {
            assertTrue(exported.signed());
            assertEquals(keyStatus.keyId(), exported.keyId());
            byte[] originalZip = Files.readAllBytes(exported.archiveFile());

            // 1. Valid signed archive passes (both self-contained and with pinned public key)
            MatterArchiveVerifyService.VerificationReport validReport =
                    verifyService.verify(new ByteArrayInputStream(originalZip), keyStatus.publicKeyPem());
            assertEquals(MatterArchiveVerifyService.STATUS_VERIFIED, validReport.status());
            assertTrue(validReport.valid());
            assertTrue(validReport.signed());
            assertTrue(validReport.pinnedKeyChecked());
            assertEquals(Boolean.TRUE, validReport.signatureValid());
            assertEquals(keyStatus.keyId(), validReport.keyId());
            assertTrue(validReport.issues().isEmpty());

            MatterArchiveVerifyService.VerificationReport embeddedOnlyReport =
                    verifyService.verify(new ByteArrayInputStream(originalZip), null);
            assertEquals(MatterArchiveVerifyService.STATUS_VERIFIED, embeddedOnlyReport.status());
            assertFalse(embeddedOnlyReport.pinnedKeyChecked());

            // 2. Flip 1 byte in exported file -> FAIL (FILE_HASH_MISMATCH)
            byte[] flippedFileZip = modifyZipEntry(originalZip, "files/Contract.txt", bytes -> {
                byte[] copy = bytes.clone();
                copy[0] = (byte) (copy[0] ^ 0x01);
                return copy;
            });
            MatterArchiveVerifyService.VerificationReport flipReport =
                    verifyService.verify(new ByteArrayInputStream(flippedFileZip), null);
            assertEquals(MatterArchiveVerifyService.STATUS_TAMPERED, flipReport.status());
            assertFalse(flipReport.valid());
            assertTrue(flipReport.issues().stream().anyMatch(i -> "FILE_HASH_MISMATCH".equals(i.code())));

            // 3. Tamper with manifest metadata -> FAIL (MANIFEST_DIGEST_MISMATCH)
            byte[] tamperedManifestZip = modifyZipEntry(originalZip, "manifest.json", bytes -> {
                String text = new String(bytes, StandardCharsets.UTF_8).replace("Acme M&A Dispute", "Forged Matter Name");
                return text.getBytes(StandardCharsets.UTF_8);
            });
            MatterArchiveVerifyService.VerificationReport manifestTamperReport =
                    verifyService.verify(new ByteArrayInputStream(tamperedManifestZip), null);
            assertEquals(MatterArchiveVerifyService.STATUS_TAMPERED, manifestTamperReport.status());
            assertFalse(manifestTamperReport.valid());
            assertFalse(manifestTamperReport.manifestDigestValid());
            assertTrue(manifestTamperReport.issues().stream().anyMatch(i -> "MANIFEST_DIGEST_MISMATCH".equals(i.code())));

            // 4. Tamper with manifest AND recompute digest without private key -> FAIL (SIGNATURE_INVALID)
            byte[] forgedDigestZip = modifyZipEntry(originalZip, "manifest.json", bytes -> {
                try {
                    Map<String, Object> m = mapper.readValue(bytes, new TypeReference<>() {});
                    @SuppressWarnings("unchecked")
                    Map<String, Object> matter = (Map<String, Object>) m.get("matter");
                    matter.put("name", "Forged With Recomputed Digest");
                    String newDigest = CanonicalJson.manifestDigest(m);
                    @SuppressWarnings("unchecked")
                    Map<String, Object> digest = (Map<String, Object>) m.get("digest");
                    digest.put("value", newDigest);
                    return mapper.writeValueAsBytes(m);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            MatterArchiveVerifyService.VerificationReport forgedDigestReport =
                    verifyService.verify(new ByteArrayInputStream(forgedDigestZip), null);
            assertEquals(MatterArchiveVerifyService.STATUS_TAMPERED, forgedDigestReport.status());
            assertFalse(forgedDigestReport.valid());
            assertTrue(forgedDigestReport.issues().stream().anyMatch(i -> "SIGNATURE_INVALID".equals(i.code())));

            // 5. Wrong Ed25519 public key -> FAIL (SIGNATURE_KEY_MISMATCH)
            KeyPair wrongKp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            String wrongPubPem = ArchiveSigningKeyService.encodePublicKeyPem(wrongKp.getPublic());
            MatterArchiveVerifyService.VerificationReport wrongKeyReport =
                    verifyService.verify(new ByteArrayInputStream(originalZip), wrongPubPem);
            assertEquals(MatterArchiveVerifyService.STATUS_TAMPERED, wrongKeyReport.status());
            assertFalse(wrongKeyReport.valid());
            assertTrue(wrongKeyReport.issues().stream().anyMatch(i -> "SIGNATURE_KEY_MISMATCH".equals(i.code())));

            // 6. Extra undeclared file injected -> FAIL (UNEXPECTED_FILE)
            byte[] extraFileZip = addZipEntry(originalZip, "files/Injected.txt", "evil".getBytes(StandardCharsets.UTF_8));
            MatterArchiveVerifyService.VerificationReport extraReport =
                    verifyService.verify(new ByteArrayInputStream(extraFileZip), null);
            assertEquals(MatterArchiveVerifyService.STATUS_TAMPERED, extraReport.status());
            assertTrue(extraReport.issues().stream().anyMatch(i -> "UNEXPECTED_FILE".equals(i.code())));

            // 7. Zip Slip path traversal entry -> FAIL (UNSAFE_ARCHIVE_PATH)
            byte[] slipZip = addZipEntry(originalZip, "../escape.txt", "evil".getBytes(StandardCharsets.UTF_8));
            MatterArchiveVerifyService.VerificationReport slipReport =
                    verifyService.verify(new ByteArrayInputStream(slipZip), null);
            assertEquals(MatterArchiveVerifyService.STATUS_TAMPERED, slipReport.status());
            assertTrue(slipReport.issues().stream().anyMatch(i -> "UNSAFE_ARCHIVE_PATH".equals(i.code())));
        } finally {
            Files.deleteIfExists(exported.archiveFile());
        }
    }

    @Test
    void legacyZipWithoutManifestReturnsUnverifiableLegacy() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("plain.txt"));
            zos.write("hello".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        MatterArchiveVerifyService.VerificationReport report =
                verifyService.verify(new ByteArrayInputStream(baos.toByteArray()), null);
        assertEquals(MatterArchiveVerifyService.STATUS_UNVERIFIABLE_LEGACY, report.status());
        assertFalse(report.valid());
        assertTrue(report.issues().stream().anyMatch(i -> "MANIFEST_MISSING".equals(i.code())));
    }

    @Test
    void unsignedArchiveFailsWhenExpectedPublicKeyPinned() throws Exception {
        Path root = storageResolver.projectRoot(PROJECT_ID);
        Files.createDirectories(root);
        Files.writeString(root.resolve("A.txt"), "content", StandardCharsets.UTF_8);
        when(projectFileRepository.findByProjectId(PROJECT_ID))
                .thenReturn(List.of(makeFile(1L, "A.txt", "projects/42/A.txt", "txt", false, null)));

        MatterArchiveExportService.ExportResult exported = exportService.exportToTempFile(PROJECT_ID, false);
        try {
            KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            String pubPem = ArchiveSigningKeyService.encodePublicKeyPem(kp.getPublic());
            try (InputStream in = Files.newInputStream(exported.archiveFile())) {
                MatterArchiveVerifyService.VerificationReport report = verifyService.verify(in, pubPem);
                assertEquals(MatterArchiveVerifyService.STATUS_TAMPERED, report.status());
                assertTrue(report.issues().stream().anyMatch(i -> "SIGNATURE_MISSING".equals(i.code())));
            }
        } finally {
            Files.deleteIfExists(exported.archiveFile());
        }
    }

    @Test
    void javaExportedArchiveVerifiesWithStandaloneNodeCli() throws Exception {
        Path cliScript = Path.of("scripts/verify-matter-export.mjs");
        if (!Files.isRegularFile(cliScript)) {
            cliScript = Path.of("../scripts/verify-matter-export.mjs");
        }
        if (!Files.isRegularFile(cliScript)) {
            return; // skip if run outside repo tree
        }
        String nodeBin = System.getenv("AWD_NODE_BIN");
        if (nodeBin == null || nodeBin.isBlank()) nodeBin = "node";

        Path root = storageResolver.projectRoot(PROJECT_ID);
        Files.createDirectories(root);
        Files.writeString(root.resolve("Brief.txt"), "Cross-language Java->Node verification payload.\n", StandardCharsets.UTF_8);
        when(projectFileRepository.findByProjectId(PROJECT_ID))
                .thenReturn(List.of(makeFile(20L, "Brief.txt", "projects/42/Brief.txt", "txt", false, null)));

        ArchiveSigningKeyService.SigningKeyStatus keyStatus = signingKeyService.generateProjectKey(PROJECT_ID, false);
        Path pubFile = tempDir.resolve("firm.pub.pem");
        Files.writeString(pubFile, keyStatus.publicKeyPem(), StandardCharsets.UTF_8);

        MatterArchiveExportService.ExportResult exported = exportService.exportToTempFile(PROJECT_ID, true);
        try {
            Process proc = null;
            try {
                proc = new ProcessBuilder(nodeBin, cliScript.toAbsolutePath().normalize().toString(),
                        exported.archiveFile().toAbsolutePath().toString(),
                        "--pubkey", pubFile.toAbsolutePath().toString(),
                        "--json")
                        .redirectErrorStream(true)
                        .start();
            } catch (java.io.IOException nodeNotInstalled) {
                Assumptions.abort("node is not installed; the standalone verifier was not run");
            }
            String stdout = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int code = proc.waitFor();
            assertEquals(0, code, "Standalone Node CLI must verify Java-exported signed archive. Output: " + stdout);
            Map<String, Object> cliReport = mapper.readValue(stdout, new TypeReference<>() {});
            assertEquals("verified", cliReport.get("status"));
            assertEquals(Boolean.TRUE, cliReport.get("valid"));
            assertEquals(Boolean.TRUE, cliReport.get("pinnedKeyChecked"));
            assertEquals(exported.manifestDigest(), cliReport.get("manifestDigest"));
            assertEquals(keyStatus.keyId(), cliReport.get("keyId"));
        } finally {
            Files.deleteIfExists(exported.archiveFile());
        }
    }

    @Test
    void signingKeysAreIsolatedPerProjectAndExternalOverrideIsReadOnly() throws Exception {
        long projectA = 101L;
        long projectB = 202L;
        ArchiveSigningKeyService.SigningKeyStatus keyA = signingKeyService.generateProjectKey(projectA, false);
        ArchiveSigningKeyService.SigningKeyStatus keyB = signingKeyService.generateProjectKey(projectB, false);
        assertNotEquals(keyA.keyId(), keyB.keyId(), "Separate projects must have independent signing identities");

        // Rotating project A must NOT affect project B
        ArchiveSigningKeyService.SigningKeyStatus rotatedA = signingKeyService.generateProjectKey(projectA, true);
        assertNotEquals(keyA.keyId(), rotatedA.keyId());
        assertEquals(keyB.keyId(), signingKeyService.getStatus(projectB).keyId());

        // External installation key configured via env/property cannot be overwritten from project API
        Path externalPem = tempDir.resolve("external-install.pkcs8.pem");
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        String pemHeader = "-----BEGIN " + "PRIVATE KEY-----\n";
        String pemFooter = "\n-----END " + "PRIVATE KEY-----\n";
        Files.writeString(externalPem,
                pemHeader + java.util.Base64.getEncoder().encodeToString(kp.getPrivate().getEncoded()) + pemFooter,
                StandardCharsets.UTF_8);
        ArchiveSigningKeyService externalService = new ArchiveSigningKeyService(storageResolver, externalPem.toString());
        assertEquals("configured", externalService.getStatus(projectA).source());
        assertEquals("installation", externalService.getStatus(projectA).scope());
        assertThrows(VersionException.class, () -> externalService.generateProjectKey(projectA, true));
    }

    @Test
    void pathReuseAfterSoftDeleteDoesNotMisattributeReplacementDigest() throws Exception {
        Path root = storageResolver.projectRoot(PROJECT_ID);
        Files.createDirectories(root);

        // 1. Overwrite-without-DELETE-commit case: old file replaced in-place at same path
        Files.writeString(root.resolve("Memo.txt"), "Original memo v1 content", StandardCharsets.UTF_8);
        repoService.init(PROJECT_ID, "Lawyer", "lawyer@firm.local");
        Files.writeString(root.resolve("Memo.txt"), "Completely new replacement memo content", StandardCharsets.UTF_8);
        repoService.commitAll(PROJECT_ID, "Replace memo", "session", null, "Lawyer", "lawyer@firm.local");

        ProjectFile deletedOld = makeFile(30L, "Memo.txt", "projects/42/Memo.txt", "txt", true, LocalDateTime.of(2026, 12, 19, 10, 0));
        deletedOld.setFileSize(24L);
        ProjectFile activeNew = makeFile(31L, "Memo.txt", "projects/42/Memo.txt", "txt", false, null);
        when(projectFileRepository.findByProjectId(PROJECT_ID)).thenReturn(List.of(deletedOld, activeNew));

        MatterArchiveExportService.ExportResult exported = exportService.exportToTempFile(PROJECT_ID, false);
        try {
            Map<String, byte[]> entries = readAllZipEntries(Files.readAllBytes(exported.archiveFile()));
            Map<String, Object> manifest = mapper.readValue(entries.get("manifest.json"), new TypeReference<>() {});
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> files = (List<Map<String, Object>>) manifest.get("files");
            Map<String, Object> activeEntry = files.stream()
                    .filter(f -> "Memo.txt".equals(f.get("path")) && "active".equals(f.get("status")))
                    .findFirst().orElseThrow();
            Map<String, Object> deletedEntry = files.stream()
                    .filter(f -> "Memo.txt".equals(f.get("path")) && "soft_deleted".equals(f.get("status")))
                    .findFirst().orElseThrow();
            assertNotNull(activeEntry.get("sha256"));
            assertNull(deletedEntry.get("sha256"),
                    "Soft-deleted record must NEVER inherit replacement file's digest when no DELETE commit boundary exists");
            assertEquals("ambiguous_repeated_path", deletedEntry.get("digestProvenance"));
        } finally {
            Files.deleteIfExists(exported.archiveFile());
        }
    }

    @Test
    void pathReuseWithExplicitGitDeleteCommitAttributesPreDeletionDigest() throws Exception {
        Path root = storageResolver.projectRoot(PROJECT_ID);
        Files.createDirectories(root);

        byte[] originalBytes = "Original deleted file bytes".getBytes(StandardCharsets.UTF_8);
        String originalSha = CanonicalJson.sha256Hex(originalBytes);
        Files.write(root.resolve("Order.txt"), originalBytes);
        repoService.init(PROJECT_ID, "Lawyer", "lawyer@firm.local");

        // Explicitly delete & commit DELETE, then recreate at same path & commit ADD
        Files.delete(root.resolve("Order.txt"));
        repoService.commitAll(PROJECT_ID, "Delete Order.txt", "session", null, "Lawyer", "lawyer@firm.local");
        byte[] replacementBytes = "Brand new Order.txt bytes".getBytes(StandardCharsets.UTF_8);
        String replacementSha = CanonicalJson.sha256Hex(replacementBytes);
        Files.write(root.resolve("Order.txt"), replacementBytes);
        repoService.commitAll(PROJECT_ID, "Create new Order.txt", "session", null, "Lawyer", "lawyer@firm.local");

        LocalDateTime now = LocalDateTime.now();
        ProjectFile deletedOld = makeFile(40L, "Order.txt", "projects/42/Order.txt", "txt", true, now);
        deletedOld.setCreatedAt(now.minusMinutes(5));
        ProjectFile activeNew = makeFile(41L, "Order.txt", "projects/42/Order.txt", "txt", false, null);
        activeNew.setCreatedAt(now.plusSeconds(5));
        when(projectFileRepository.findByProjectId(PROJECT_ID)).thenReturn(List.of(deletedOld, activeNew));

        MatterArchiveExportService.ExportResult exported = exportService.exportToTempFile(PROJECT_ID, false);
        try {
            Map<String, byte[]> entries = readAllZipEntries(Files.readAllBytes(exported.archiveFile()));
            Map<String, Object> manifest = mapper.readValue(entries.get("manifest.json"), new TypeReference<>() {});
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> files = (List<Map<String, Object>>) manifest.get("files");
            Map<String, Object> activeEntry = files.stream()
                    .filter(f -> "Order.txt".equals(f.get("path")) && "active".equals(f.get("status")))
                    .findFirst().orElseThrow();
            Map<String, Object> deletedEntry = files.stream()
                    .filter(f -> "Order.txt".equals(f.get("path")) && "soft_deleted".equals(f.get("status")))
                    .findFirst().orElseThrow();
            assertEquals(replacementSha, activeEntry.get("sha256"));
            assertEquals(originalSha, deletedEntry.get("sha256"),
                    "Explicit Git DELETE boundary must attribute original pre-deletion blob digest");
            assertEquals("git_deletion_boundary", deletedEntry.get("digestProvenance"));
        } finally {
            Files.deleteIfExists(exported.archiveFile());
        }
    }

    @Test
    void repeatedPathSoftDeletedAWithoutGitDeleteDoesNotStealBsGitDelete() throws Exception {
        Path root = storageResolver.projectRoot(PROJECT_ID);
        Files.createDirectories(root);

        // A is written and initialized, then soft-deleted in DB WITHOUT a Git DELETE commit.
        Files.writeString(root.resolve("Filing.txt"), "Original Filing A content", StandardCharsets.UTF_8);
        repoService.init(PROJECT_ID, "Lawyer", "lawyer@firm.local");

        // B replaces A at the same path (Git sees MODIFY, no DELETE for A), then B is deleted WITH a Git DELETE.
        byte[] bytesB = "Replacement Filing B content".getBytes(StandardCharsets.UTF_8);
        String shaB = CanonicalJson.sha256Hex(bytesB);
        Files.write(root.resolve("Filing.txt"), bytesB);
        repoService.commitAll(PROJECT_ID, "Replace with Filing B", "session", null, "Lawyer", "lawyer@firm.local");
        Files.delete(root.resolve("Filing.txt"));
        repoService.commitAll(PROJECT_ID, "Delete Filing B", "session", null, "Lawyer", "lawyer@firm.local");

        LocalDateTime now = LocalDateTime.now();
        ProjectFile rowA = makeFile(45L, "Filing.txt", "projects/42/Filing.txt", "txt", true, now.minusMinutes(5));
        rowA.setCreatedAt(now.minusMinutes(10));
        rowA.setFileSize(25L);

        ProjectFile rowB = makeFile(46L, "Filing.txt", "projects/42/Filing.txt", "txt", true, now);
        rowB.setCreatedAt(now.minusMinutes(2));
        rowB.setFileSize((long) bytesB.length);

        when(projectFileRepository.findByProjectId(PROJECT_ID)).thenReturn(List.of(rowA, rowB));

        MatterArchiveExportService.ExportResult exported = exportService.exportToTempFile(PROJECT_ID, false);
        try {
            Map<String, byte[]> entries = readAllZipEntries(Files.readAllBytes(exported.archiveFile()));
            Map<String, Object> manifest = mapper.readValue(entries.get("manifest.json"), new TypeReference<>() {});
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> files = (List<Map<String, Object>>) manifest.get("files");
            Map<String, Object> entryA = files.stream()
                    .filter(f -> Long.valueOf(45L).equals(((Number) f.get("fileId")).longValue()))
                    .findFirst().orElseThrow();
            Map<String, Object> entryB = files.stream()
                    .filter(f -> Long.valueOf(46L).equals(((Number) f.get("fileId")).longValue()))
                    .findFirst().orElseThrow();

            assertNull(entryA.get("sha256"),
                    "Earlier soft-deleted row A (without Git DELETE) must NOT steal later row B's DELETE digest");
            assertEquals("ambiguous_repeated_path", entryA.get("digestProvenance"));

            assertEquals(shaB, entryB.get("sha256"),
                    "Later deleted row B must retain its own pre-deletion Git blob digest");
            assertEquals("git_deletion_boundary", entryB.get("digestProvenance"));
        } finally {
            Files.deleteIfExists(exported.archiveFile());
        }
    }

    @Test
    void trailCapsReportExplicitTruncationAndExactTotals() throws Exception {
        Path root = storageResolver.projectRoot(PROJECT_ID);
        Files.createDirectories(root);
        Files.writeString(root.resolve("Doc.txt"), "v1", StandardCharsets.UTF_8);
        repoService.init(PROJECT_ID, "Lawyer", "lawyer@firm.local");
        Files.writeString(root.resolve("Doc.txt"), "v2", StandardCharsets.UTF_8);
        repoService.commitAll(PROJECT_ID, "Commit 2", "session", null, "Lawyer", "lawyer@firm.local");
        Files.writeString(root.resolve("Doc.txt"), "v3", StandardCharsets.UTF_8);
        repoService.commitAll(PROJECT_ID, "Commit 3", "session", null, "Lawyer", "lawyer@firm.local");

        when(projectFileRepository.findByProjectId(PROJECT_ID))
                .thenReturn(List.of(makeFile(50L, "Doc.txt", "projects/42/Doc.txt", "txt", false, null)));

        List<UserActivityLog> threeEvents = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            UserActivityLog ev = new UserActivityLog();
            ev.setId((long) i);
            ev.setProjectId(PROJECT_ID);
            ev.setActionType("ai_tool");
            ev.setTargetName("Doc.txt");
            ev.setTimestamp(LocalDateTime.of(2026, 12, 19, 10, i));
            threeEvents.add(ev);
        }
        when(activityLogRepository.countForArchive(eq(PROJECT_ID), any(), any())).thenReturn(3L);
        when(activityLogRepository.findForArchive(eq(PROJECT_ID), any(), any(), any(Pageable.class)))
                .thenAnswer(inv -> {
                    Pageable p = inv.getArgument(3);
                    int start = (int) p.getOffset();
                    int end = Math.min(start + p.getPageSize(), threeEvents.size());
                    List<UserActivityLog> slice = start >= threeEvents.size() ? List.of() : threeEvents.subList(start, end);
                    return new PageImpl<>(slice, p, threeEvents.size());
                });

        exportService.setTrailCapsForTest(1, 2, 10);
        MatterArchiveExportService.ExportResult exported = exportService.exportToTempFile(PROJECT_ID, false);
        try {
            byte[] zipBytes = Files.readAllBytes(exported.archiveFile());
            Map<String, byte[]> entries = readAllZipEntries(zipBytes);
            Map<String, Object> manifest = mapper.readValue(entries.get("manifest.json"), new TypeReference<>() {});
            @SuppressWarnings("unchecked")
            Map<String, Object> vh = (Map<String, Object>) manifest.get("versionHistory");
            assertEquals(Boolean.FALSE, vh.get("complete"));
            assertEquals(Boolean.TRUE, vh.get("truncated"));
            assertEquals(1, ((Number) vh.get("exportedCommitCount")).intValue());
            assertTrue(((Number) vh.get("totalCommits")).longValue() >= 3L);

            @SuppressWarnings("unchecked")
            Map<String, Object> at = (Map<String, Object>) manifest.get("activityTrail");
            assertEquals(Boolean.FALSE, at.get("eventsComplete"));
            assertEquals(Boolean.TRUE, at.get("eventsTruncated"));
            assertEquals(2, ((Number) at.get("exportedEventCount")).intValue());
            assertEquals(3L, ((Number) at.get("totalEventCount")).longValue());

            MatterArchiveVerifyService.VerificationReport report =
                    verifyService.verify(new ByteArrayInputStream(zipBytes), null);
            assertTrue(report.valid());
            assertTrue(report.historyTruncated());
            assertTrue(report.activityTruncated());
        } finally {
            Files.deleteIfExists(exported.archiveFile());
        }
    }

    @Test
    void secretRedactionCoversPkcs8PemPrivateKeysAndSurrogateSafeTruncation() {
        String pkcs8Pem = "prefix " + "-----BEGIN " + "PRIVATE KEY-----\nMIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcw\n-----END " + "PRIVATE KEY----- suffix";
        String redacted = SecretPathFilter.redactText(pkcs8Pem, 500);
        assertFalse(redacted.contains("PRIVATE KEY"), "PKCS#8 PEM private key must be redacted");
        assertTrue(redacted.contains("[REDACTED]"));

        String encryptedPem = "-----BEGIN " + "ENCRYPTED PRIVATE KEY-----\nSYNTHETICDATA\n-----END " + "ENCRYPTED PRIVATE KEY-----";
        assertEquals("[REDACTED]", SecretPathFilter.redactText(encryptedPem, 500));

        // Unterminated PEM block that extends past truncation length must still be redacted BEFORE truncation
        String longUnterminatedPem = "lead " + "-----BEGIN " + "PRIVATE KEY-----\n" + "A".repeat(400);
        String redactedShort = SecretPathFilter.redactText(longUnterminatedPem, 40);
        assertFalse(redactedShort.contains("PRIVATE KEY"));
        assertTrue(redactedShort.contains("[REDACTED]"));

        // Truncating right on a UTF-16 surrogate pair boundary (emoji U+1F4DC = 2 chars) must NOT leave a lone high surrogate
        String emojiStr = "abc\uD83D\uDCDCdef";
        String truncated = SecretPathFilter.redactText(emojiStr, 4);
        assertEquals("abc...", truncated);
        for (int i = 0; i < truncated.length(); i++) {
            assertFalse(Character.isSurrogate(truncated.charAt(i)), "Truncation must not emit lone UTF-16 surrogates");
        }
    }

    @Test
    void nonUtcPersistenceTimezoneConvertsLocalDateTimeToExactUtcInstant() throws Exception {
        Path root = storageResolver.projectRoot(PROJECT_ID);
        Files.createDirectories(root);
        Files.writeString(root.resolve("Tz.txt"), "timezone check", StandardCharsets.UTF_8);

        ProjectFile pf = makeFile(60L, "Tz.txt", "projects/42/Tz.txt", "txt", false, null);
        pf.setCreatedAt(LocalDateTime.of(2026, 12, 19, 10, 0, 0));
        when(projectFileRepository.findByProjectId(PROJECT_ID)).thenReturn(List.of(pf));

        exportService.setPersistenceZoneForTest(ZoneId.of("Asia/Shanghai")); // UTC+8
        MatterArchiveExportService.ExportResult exported = exportService.exportToTempFile(PROJECT_ID, false);
        try {
            Map<String, byte[]> entries = readAllZipEntries(Files.readAllBytes(exported.archiveFile()));
            Map<String, Object> manifest = mapper.readValue(entries.get("manifest.json"), new TypeReference<>() {});
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> files = (List<Map<String, Object>>) manifest.get("files");
            assertEquals("2026-12-19T02:00:00Z", files.get(0).get("createdAt"),
                    "Asia/Shanghai 10:00 must convert to 02:00Z, not blindly stamped as 10:00Z");
        } finally {
            Files.deleteIfExists(exported.archiveFile());
        }
    }

    @Test
    void exportLimitsMatchVerifierLimitsAndFailCleanly() throws Exception {
        Path root = storageResolver.projectRoot(PROJECT_ID);
        Files.createDirectories(root);
        Files.writeString(root.resolve("A.txt"), "a".repeat(200), StandardCharsets.UTF_8);
        Files.writeString(root.resolve("B.txt"), "b".repeat(200), StandardCharsets.UTF_8);
        when(projectFileRepository.findByProjectId(PROJECT_ID)).thenReturn(List.of(
                makeFile(70L, "A.txt", "projects/42/A.txt", "txt", false, null),
                makeFile(71L, "B.txt", "projects/42/B.txt", "txt", false, null)
        ));

        // 1. Entry count cap: 2 files + 2 metadata = 4 > 3
        exportService.setLimitsForTest(3, MatterArchiveExportService.MAX_TOTAL_UNCOMPRESSED_BYTES, MatterArchiveExportService.MAX_MANIFEST_BYTES);
        VersionException entryEx = assertThrows(VersionException.class, () -> exportService.exportToTempFile(PROJECT_ID, false));
        assertTrue(entryEx.isUserFacing());

        // 2. Total byte cap: 300 < 400
        exportService.setLimitsForTest(100, 300L, MatterArchiveExportService.MAX_MANIFEST_BYTES);
        VersionException sizeEx = assertThrows(VersionException.class, () -> exportService.exportToTempFile(PROJECT_ID, false));
        assertTrue(sizeEx.isUserFacing());

        // 3. Manifest byte cap: 128 bytes
        exportService.setLimitsForTest(100, MatterArchiveExportService.MAX_TOTAL_UNCOMPRESSED_BYTES, 128);
        VersionException manifestEx = assertThrows(VersionException.class, () -> exportService.exportToTempFile(PROJECT_ID, false));
        assertTrue(manifestEx.isUserFacing());
    }

    @Test
    void verifierBoundsDirectoryEntriesAndRejectsDuplicatesImmediately() throws Exception {
        // Directory entry budget test
        ByteArrayOutputStream dirZip = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(dirZip)) {
            for (int i = 0; i < 6; i++) {
                zos.putNextEntry(new ZipEntry("files/dir" + i + "/"));
                zos.closeEntry();
            }
        }
        verifyService.setLimitsForTest(5, MatterArchiveVerifyService.MAX_TOTAL_UNCOMPRESSED_BYTES, MatterArchiveVerifyService.MAX_MANIFEST_BYTES);
        MatterArchiveVerifyService.VerificationReport dirReport =
                verifyService.verify(new ByteArrayInputStream(dirZip.toByteArray()), null);
        assertEquals(MatterArchiveVerifyService.STATUS_TAMPERED, dirReport.status());
        assertTrue(dirReport.issues().stream().anyMatch(i -> "ARCHIVE_TOO_MANY_ENTRIES".equals(i.code())));

        // Duplicate entry (via normalized path alias files/./A.txt) must fail immediately
        verifyService.setLimitsForTest(100, MatterArchiveVerifyService.MAX_TOTAL_UNCOMPRESSED_BYTES, MatterArchiveVerifyService.MAX_MANIFEST_BYTES);
        ByteArrayOutputStream dupZip = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(dupZip)) {
            zos.putNextEntry(new ZipEntry("files/A.txt"));
            zos.write("first".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("files/./A.txt"));
            zos.write("second".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        MatterArchiveVerifyService.VerificationReport dupReport =
                verifyService.verify(new ByteArrayInputStream(dupZip.toByteArray()), null);
        assertEquals(MatterArchiveVerifyService.STATUS_TAMPERED, dupReport.status());
        assertEquals(1, dupReport.issues().size());
        assertEquals("DUPLICATE_ARCHIVE_ENTRY", dupReport.issues().get(0).code());
    }

    @Test
    void canonicalJsonEnforcesCrossLanguageSafeIntegerAndUnicodeDomain() {
        assertEquals("9007199254740991", CanonicalJson.stringify(9007199254740991L));
        assertEquals("-9007199254740991", CanonicalJson.stringify(-9007199254740991L));
        assertThrows(IllegalArgumentException.class, () -> CanonicalJson.stringify(9007199254740992L));
        assertThrows(IllegalArgumentException.class, () -> CanonicalJson.stringify(-9007199254740992L));
        assertThrows(IllegalArgumentException.class, () -> CanonicalJson.stringify(0.0000001d));
        assertThrows(IllegalArgumentException.class, () -> CanonicalJson.stringify(1.0d));

        // Lone UTF-16 surrogate normalizes to U+FFFD (UTF-8 bytes ef bf bd) identically to Node.js
        String lone = "\uD800";
        String canonicalLone = CanonicalJson.stringify(lone);
        assertEquals("\"\uFFFD\"", canonicalLone);
        assertEquals("22efbfbd22", CanonicalJson.hex(canonicalLone.getBytes(StandardCharsets.UTF_8)));

        // Valid surrogate pair (emoji) stays intact
        String emoji = "\uD83D\uDCDC";
        assertEquals("\"" + emoji + "\"", CanonicalJson.stringify(emoji));
    }

    @Test
    void verifierRejectsDuplicateDirectoryEntriesAndNonEmptyDirectoryPayloads() throws Exception {
        // 1. Duplicate directory entries (alias files/./sub/ collides with files/sub/)
        ByteArrayOutputStream dupDirZip = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(dupDirZip)) {
            zos.putNextEntry(new ZipEntry("files/sub/"));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("files/./sub/"));
            zos.closeEntry();
        }
        MatterArchiveVerifyService.VerificationReport dupDirReport =
                verifyService.verify(new ByteArrayInputStream(dupDirZip.toByteArray()), null);
        assertEquals(MatterArchiveVerifyService.STATUS_TAMPERED, dupDirReport.status());
        assertEquals("DUPLICATE_ARCHIVE_ENTRY", dupDirReport.issues().get(0).code());

        // 2. Non-empty directory entry carrying payload bytes must be rejected and counted against budget
        ByteArrayOutputStream payloadDirZip = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(payloadDirZip)) {
            zos.putNextEntry(new ZipEntry("files/sub/"));
            zos.write("hidden-dir-payload".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        MatterArchiveVerifyService.VerificationReport payloadDirReport =
                verifyService.verify(new ByteArrayInputStream(payloadDirZip.toByteArray()), null);
        assertEquals(MatterArchiveVerifyService.STATUS_TAMPERED, payloadDirReport.status());
        assertEquals("DIRECTORY_HAS_PAYLOAD", payloadDirReport.issues().get(0).code());

        // 3. Non-empty directory entry exceeding total byte budget hits ARCHIVE_SIZE_LIMIT_EXCEEDED without unbounded drain
        verifyService.setLimitsForTest(100, 8L, MatterArchiveVerifyService.MAX_MANIFEST_BYTES);
        MatterArchiveVerifyService.VerificationReport bombDirReport =
                verifyService.verify(new ByteArrayInputStream(payloadDirZip.toByteArray()), null);
        assertEquals(MatterArchiveVerifyService.STATUS_TAMPERED, bombDirReport.status());
        assertEquals("ARCHIVE_SIZE_LIMIT_EXCEEDED", bombDirReport.issues().get(0).code());
    }

    @Test
    void loneSurrogateInMatterMetadataRoundTripsIdenticallyAcrossJavaAndNodeVerifiers() throws Exception {
        Project projectWithLoneSurrogate = new Project();
        projectWithLoneSurrogate.setId(PROJECT_ID);
        projectWithLoneSurrogate.setUid("matter-uid-42");
        projectWithLoneSurrogate.setName("Dispute \uD800 Matter");
        projectWithLoneSurrogate.setProjectType("LITIGATION");
        when(projectRepository.findById(PROJECT_ID)).thenReturn(Optional.of(projectWithLoneSurrogate));

        Path root = storageResolver.projectRoot(PROJECT_ID);
        Files.createDirectories(root);
        Files.writeString(root.resolve("Brief.txt"), "Lone surrogate round-trip body\n", StandardCharsets.UTF_8);
        when(projectFileRepository.findByProjectId(PROJECT_ID))
                .thenReturn(List.of(makeFile(80L, "Brief.txt", "projects/42/Brief.txt", "txt", false, null)));

        ArchiveSigningKeyService.SigningKeyStatus keyStatus = signingKeyService.generateProjectKey(PROJECT_ID, false);
        MatterArchiveExportService.ExportResult exported = exportService.exportToTempFile(PROJECT_ID, true);
        try {
            byte[] zipBytes = Files.readAllBytes(exported.archiveFile());
            Map<String, byte[]> entries = readAllZipEntries(zipBytes);
            String manifestText = new String(entries.get("manifest.json"), StandardCharsets.UTF_8);
            assertTrue(manifestText.contains("Dispute \uFFFD Matter"),
                    "Exported manifest.json must encode normalized U+FFFD, never '?'");
            assertFalse(manifestText.contains("Dispute ? Matter"));

            // Java verifier must succeed on the actual exported ZIP
            MatterArchiveVerifyService.VerificationReport javaReport =
                    verifyService.verify(new ByteArrayInputStream(zipBytes), keyStatus.publicKeyPem());
            assertEquals(MatterArchiveVerifyService.STATUS_VERIFIED, javaReport.status(),
                    "Java verifier must accept exported ZIP with normalized lone surrogate: " + javaReport.issues());
            assertTrue(javaReport.valid());
            assertEquals(exported.manifestDigest(), javaReport.manifestDigest());
            assertEquals("Dispute \uFFFD Matter", javaReport.matterName());

            // Standalone Node CLI must ALSO verify the exact same ZIP and compute the identical digest
            Path cliScript = Path.of("scripts/verify-matter-export.mjs");
            if (!Files.isRegularFile(cliScript)) {
                cliScript = Path.of("../scripts/verify-matter-export.mjs");
            }
            if (Files.isRegularFile(cliScript)) {
                String nodeBin = System.getenv("AWD_NODE_BIN");
                if (nodeBin == null || nodeBin.isBlank()) nodeBin = "node";
                Path pubFile = tempDir.resolve("surrogate-firm.pub.pem");
                Files.writeString(pubFile, keyStatus.publicKeyPem(), StandardCharsets.UTF_8);
                Process proc = null;
                try {
                    proc = new ProcessBuilder(nodeBin, cliScript.toAbsolutePath().normalize().toString(),
                            exported.archiveFile().toAbsolutePath().toString(),
                            "--pubkey", pubFile.toAbsolutePath().toString(),
                            "--json")
                            .redirectErrorStream(true)
                            .start();
                } catch (java.io.IOException nodeNotInstalled) {
                    Assumptions.abort("node is not installed; the standalone verifier was not run");
                }
                String stdout = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                int code = proc.waitFor();
                assertEquals(0, code, "Node CLI must verify Java lone-surrogate ZIP identically: " + stdout);
                Map<String, Object> cliReport = mapper.readValue(stdout, new TypeReference<>() {});
                assertEquals("verified", cliReport.get("status"));
                assertEquals(exported.manifestDigest(), cliReport.get("manifestDigest"));
                assertEquals("Dispute \uFFFD Matter", cliReport.get("matterName"));
            }
        } finally {
            Files.deleteIfExists(exported.archiveFile());
        }
    }

    private static ProjectFile makeFile(Long id, String name, String path, String type, boolean deleted, LocalDateTime deletedAt) {
        ProjectFile pf = new ProjectFile();
        pf.setId(id);
        pf.setProjectId(PROJECT_ID);
        pf.setIsFolder(false);
        pf.setName(name);
        pf.setFilePath(path);
        pf.setFileType(type);
        pf.setSortOrder(0);
        pf.setUserId(1L);
        pf.setUid("uid-" + id);
        pf.setCreatedAt(LocalDateTime.of(2026, 12, 19, 9, 0));
        pf.setUpdatedAt(LocalDateTime.of(2026, 12, 19, 9, 30));
        pf.setIsDeleted(deleted);
        pf.setDeletedAt(deletedAt);
        return pf;
    }

    private static Map<String, byte[]> readAllZipEntries(byte[] zipBytes) throws Exception {
        Map<String, byte[]> out = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if (!e.isDirectory()) {
                    out.put(e.getName(), zis.readAllBytes());
                }
                zis.closeEntry();
            }
        }
        return out;
    }

    private static byte[] modifyZipEntry(byte[] zipBytes, String targetName, java.util.function.UnaryOperator<byte[]> transform)
            throws Exception {
        Map<String, byte[]> entries = readAllZipEntries(zipBytes);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                byte[] data = targetName.equals(e.getKey()) ? transform.apply(e.getValue()) : e.getValue();
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(data);
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    private static byte[] addZipEntry(byte[] zipBytes, String newName, byte[] newBytes) throws Exception {
        Map<String, byte[]> entries = readAllZipEntries(zipBytes);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue());
                zos.closeEntry();
            }
            zos.putNextEntry(new ZipEntry(newName));
            zos.write(newBytes);
            zos.closeEntry();
        }
        return baos.toByteArray();
    }
}
