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
import com.checkba.service.ProjectMemberService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageProperties;
import com.checkba.version.ProjectRepoService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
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
        when(activityLogRepository.findTop500ByProjectIdOrderByTimestampAsc(PROJECT_ID)).thenReturn(List.of(act));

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

        // Generate local Ed25519 signing key
        ArchiveSigningKeyService.SigningKeyStatus keyStatus = signingKeyService.generateLocalKey(false);
        assertTrue(keyStatus.configured());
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
            assertEquals(Boolean.TRUE, validReport.signatureValid());
            assertEquals(keyStatus.keyId(), validReport.keyId());
            assertTrue(validReport.issues().isEmpty());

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

        ArchiveSigningKeyService.SigningKeyStatus keyStatus = signingKeyService.generateLocalKey(false);
        Path pubFile = tempDir.resolve("firm.pub.pem");
        Files.writeString(pubFile, keyStatus.publicKeyPem(), StandardCharsets.UTF_8);

        MatterArchiveExportService.ExportResult exported = exportService.exportToTempFile(PROJECT_ID, true);
        try {
            Process proc;
            try {
                proc = new ProcessBuilder(nodeBin, cliScript.toAbsolutePath().normalize().toString(),
                        exported.archiveFile().toAbsolutePath().toString(),
                        "--pubkey", pubFile.toAbsolutePath().toString(),
                        "--json")
                        .redirectErrorStream(true)
                        .start();
            } catch (java.io.IOException nodeNotInstalled) {
                return; // skip if node is unavailable on this runner
            }
            String stdout = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int code = proc.waitFor();
            assertEquals(0, code, "Standalone Node CLI must verify Java-exported signed archive. Output: " + stdout);
            Map<String, Object> cliReport = mapper.readValue(stdout, new TypeReference<>() {});
            assertEquals("verified", cliReport.get("status"));
            assertEquals(Boolean.TRUE, cliReport.get("valid"));
            assertEquals(exported.manifestDigest(), cliReport.get("manifestDigest"));
            assertEquals(keyStatus.keyId(), cliReport.get("keyId"));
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
