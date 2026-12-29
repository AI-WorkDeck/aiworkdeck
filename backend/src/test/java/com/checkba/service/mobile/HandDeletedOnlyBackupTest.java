// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.*;
import com.checkba.service.account.AccountService;
import com.checkba.storage.StorageServiceFactory;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.AutowireCapableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * dev-board#3025: only what the user deletes in the app leaves the cloud. A real project folder, its index, the folder
 * check and the backup worker, against the real cloud controllers. The case numbers are the ones of the #2815 review.
 */
class HandDeletedOnlyBackupTest extends DesktopBackupFixture {
    enum Plan { PAID, ENDED }

    @Autowired LocalProjectService localProjects;
    @Autowired ProjectFileService projectFiles;
    @Autowired ProjectFileRepository fileRows;
    @Autowired ProjectRepository projects;
    @Autowired StorageServiceFactory storages;
    @Autowired MobileBillingService billing;
    @Autowired AutowireCapableBeanFactory beans;
    private final List<MobileRelayClientService> workers = new ArrayList<>();

    @AfterEach void stopWorkers() {
        workers.forEach(MobileRelayClientService::shutdown);
        ReflectionTestUtils.setField(quota, "postpaidEnabled", false);
    }

    private void plan(Plan plan, long bytes) {
        when(website.balance(anyString())).thenReturn(new MobileBillingClient.BalanceResult(0L, "CNY", "paid", Map.of(
                "active", plan == Plan.PAID, "expiresAt", plan == Plan.PAID ? "2030-01-01T00:00:00Z" : "2026-01-01T00:00:00Z",
                "cloudStorageBytes", bytes)));
        ((Map<?, ?>) ReflectionTestUtils.getField(billing, "balanceCache")).clear();
    }

    private void plan(Plan plan) { plan(plan, 3L << 30); }

    /** One computer whose project folder is backed up. The person on the computer and the cloud account have different numbers. */
    private final class Computer {
        final long owner, account;
        final String ownerSession, session;
        final Path root;
        final long projectId;
        final MobileRelayClientService worker;

        Computer(String... names) throws Exception {
            String id = "computer-" + UUID.randomUUID();
            owner = accounts.register(id, "synthetic-only", "Owner").getId();
            account = accounts.register("cloud-" + id, "synthetic-only", "Account").getId();
            ownerSession = sessions.issue(owner); session = sessions.issue(account);
            AccountBinding binding = new AccountBinding();
            binding.setUserId(account); binding.setExternalAccountId("cloud-" + id); binding.setCreatedAt(LocalDateTime.now());
            bindings.save(binding);
            root = Files.createDirectories(ROOT.resolve(id).resolve("Matter")).toRealPath();
            for (String name : names) write(name, "synthetic " + name);
            projectId = localProjects.openLocalFolder(root.toString(), false, "Synthetic", null, owner).project().getId();

            Path state = Files.createDirectories(ROOT.resolve(id).resolve("state"));
            mapper.writeValue(state.resolve("mobile-relay.json").toFile(), Map.of("deviceId", id,
                    "token", tokens.issue(account, "Synthetic desktop").plaintext(), "accountFingerprint", "fixture", "serverUrl", url()));
            var signedIn = mock(AccountService.class);
            when(signedIn.currentKeyOrNull()).thenReturn("awdk_synthetic_unused");
            when(signedIn.accountFingerprintOrNull()).thenReturn("fixture");
            when(signedIn.connectionSnapshot()).thenAnswer(i -> new AccountService.ConnectionSnapshot(
                    "https://www.aiworkdeck.com", "awdk_synthetic_unused", "fixture", signedIn.connectionVersion()));
            when(signedIn.isCurrentConnection(any())).thenReturn(true);
            var identity = mock(LocalIdentityService.class);
            when(identity.localUserId()).thenReturn(owner);
            worker = new MobileRelayClientService(true, true, url(), url(), state.toString(), signedIn, identity, projects,
                    projectFiles, storages, mock(ProjectAiMessageService.class), mock(DesktopRefHandler.class));
            beans.autowireBean(worker);
            workers.add(worker);
            json("PUT", "/api/mobile/backup-consent", session, Map.of("enabled", true, "consentVersion", MobileBackupService.CONSENT_VERSION));
            minutes(1);
            assertEquals(names.length, inCloud().size(), "everything is backed up to begin with");
        }

        void write(String name, String content) throws IOException {
            Files.createDirectories(root.resolve(name).getParent());
            Files.writeString(root.resolve(name), content);
        }

        /** The folder check, the desktop's backup run and the cloud cleaner. */
        void minutes(int n) {
            for (int i = 0; i < n; i++) { localProjects.reconcileProject(projectId); worker.syncFileBackups(); service.cleanDeleted(); }
        }

        /** Paths of the copies the user can still get back, with their bytes really there. */
        Set<String> inCloud() {
            Set<String> out = new TreeSet<>();
            for (var row : backups.findByUserId(account)) if (!row.isPendingDeletion()) {
                assertTrue(bytesExist(row), row.getPath());
                assertTrue(out.add(row.getPath()), "two copies of " + row.getPath());
            }
            return out;
        }

        ProjectFile row(String name) {
            return fileRows.findByProjectId(projectId).stream().filter(f -> f.getName().equals(name)).findFirst().orElseThrow();
        }

        void inApp(String method, String path, Object body) throws Exception {
            assertEquals(0, json(method, "/api/projects/" + projectId + "/files" + path, ownerSession, body).path("code").asInt(), path);
        }

        void delete(String name) throws Exception { inApp("DELETE", "/" + row(name).getId(), null); }

        int missing() { return worker.backupConsent().path("missingBackups").asInt(-1); }
    }

    private static String[] exhibits(int count) {
        String[] out = new String[count];
        for (int i = 0; i < count; i++) out[i] = "exhibit-" + (i + 1) + ".pdf";
        return out;
    }

    private static void removeTree(Path path) throws IOException {
        if (!Files.exists(path)) return;
        try (var all = Files.walk(path)) { for (Path p : all.sorted(Comparator.reverseOrder()).toList()) Files.delete(p); }
    }

    // ---- Missing is not deleted ----

    /** 2A to 2D: a folder copied in part, with or without the hidden .awd folder. */
    @ParameterizedTest(name = "{0}: {1} of 10 missing, .awd kept: {2}")
    @CsvSource({"PAID,1,false", "PAID,5,false", "PAID,9,false", "PAID,10,true", "ENDED,1,false", "ENDED,5,false", "ENDED,9,false", "ENDED,10,true"})
    void partlyCopiedProjectKeepsEveryBackup(Plan plan, int missing, boolean keepAwd) throws Exception {
        Computer computer = new Computer(exhibits(10));
        plan(plan);
        for (int i = 1; i <= missing; i++) Files.delete(computer.root.resolve("exhibit-" + i + ".pdf"));
        if (keepAwd) Files.createDirectories(computer.root.resolve(".awd")); else removeTree(computer.root.resolve(".awd"));
        computer.minutes(3);
        assertEquals(Set.of(exhibits(10)), computer.inCloud());
        assertEquals(missing, computer.missing());
    }

    /** 3B: a disconnected disk leaves an empty folder behind. The plan ends, is renewed, and the disk comes back. */
    @Test void emptyMountPointKeepsEveryBackupWhileExpiredAndAfterRenewal() throws Exception {
        Computer computer = new Computer(exhibits(3));
        plan(Plan.ENDED);
        Path disk = computer.root.resolveSibling("disk");
        Files.move(computer.root, disk); Files.createDirectory(computer.root);
        computer.minutes(2);
        assertEquals(Set.of(exhibits(3)), computer.inCloud());
        assertEquals(3, computer.missing());
        plan(Plan.PAID);
        computer.minutes(2);
        assertEquals(Set.of(exhibits(3)), computer.inCloud());
        assertEquals(3, computer.missing());

        plan(Plan.ENDED);
        Files.delete(computer.root); Files.move(disk, computer.root);
        computer.minutes(2);
        assertEquals(Set.of(exhibits(3)), computer.inCloud());
        assertEquals(0, computer.missing(), "the files are back, even though the index numbered them again");
        plan(Plan.PAID);
        computer.minutes(2);
        assertEquals(Set.of(exhibits(3)), computer.inCloud(), "one copy each");
        assertEquals(0, computer.missing());
    }

    /** 3E: iCloud replaced the parent folder with a placeholder. */
    @ParameterizedTest @EnumSource(Plan.class)
    void parentFolderMovedToICloudKeepsItsBackups(Plan plan) throws Exception {
        Computer computer = new Computer("kept.pdf", "Evidence/exhibit.pdf");
        plan(plan);
        removeTree(computer.root.resolve("Evidence"));
        Files.writeString(computer.root.resolve(".Evidence.icloud"), "placeholder");
        computer.minutes(2);
        assertEquals(Set.of("kept.pdf", "Evidence/exhibit.pdf"), computer.inCloud());
        assertEquals(1, computer.missing());
    }

    @ParameterizedTest @EnumSource(Plan.class)
    void deletingInFinderOrByAnythingButTheUserKeepsTheBackup(Plan plan) throws Exception {
        Computer computer = new Computer("kept.pdf", "finder.pdf", "assistant.pdf");
        plan(plan);
        Files.delete(computer.root.resolve("finder.pdf"));
        projectFiles.delete(computer.projectId, computer.row("assistant.pdf").getId(), computer.owner);
        computer.minutes(2);
        assertEquals(Set.of("kept.pdf", "finder.pdf", "assistant.pdf"), computer.inCloud());
        assertEquals(1, computer.missing(), "the recycle bin still has the other one");
    }

    /** EMPIRICAL_FOCUS1B_COUNTEREXAMPLE: a paid plan on an account that never connected usage billing. */
    @Test void paidPlanWithoutUsageBillingKeepsUploadingInTheBackground() throws Exception {
        Computer computer = new Computer("first.pdf");
        when(website.cloudOperation(anyString(), anyString(), any())).thenThrow(new MobileBillingFailureException(MobileBillingKind.NOT_CONNECTED, "not connected"));
        ReflectionTestUtils.setField(quota, "postpaidEnabled", true);
        assertTrue(computer.worker.backupConsent().path("cloudAccess").path("canWrite").asBoolean());
        computer.write("second.pdf", "synthetic second");
        computer.minutes(1);
        assertEquals(Set.of("first.pdf", "second.pdf"), computer.inCloud());
    }

    // ---- Deleted in the app ----

    @ParameterizedTest @EnumSource(Plan.class)
    void deletingInTheAppRemovesTheBackupWithOrWithoutAPlan(Plan plan) throws Exception {
        Computer computer = new Computer("kept.pdf", "one.pdf", "two.pdf", "three.pdf", "Folder/inside.pdf");
        plan(plan);
        computer.delete("one.pdf");
        computer.inApp("POST", "/batch/delete", Map.of("fileIds", List.of(computer.row("two.pdf").getId(), computer.row("three.pdf").getId())));
        computer.delete("Folder");
        computer.minutes(1);
        assertEquals(Set.of("kept.pdf"), computer.inCloud());
        assertEquals(0, computer.missing());
    }

    @ParameterizedTest @EnumSource(Plan.class)
    void emptyingTheRecycleBinCountsAsDeletingInTheApp(Plan plan) throws Exception {
        Computer computer = new Computer("kept.pdf", "Folder/assistant.pdf");
        projectFiles.delete(computer.projectId, computer.row("Folder").getId(), computer.owner);
        plan(plan);
        computer.minutes(1);
        assertEquals(2, computer.inCloud().size());
        computer.inApp("DELETE", "/" + computer.row("Folder").getId() + "/permanent", null);
        computer.minutes(1);
        assertEquals(Set.of("kept.pdf"), computer.inCloud());
    }

    @Test void aRestoredFileIsNoLongerDeletedByHand() throws Exception {
        Computer computer = new Computer("kept.pdf", "back.pdf");
        long id = computer.row("back.pdf").getId();
        computer.inApp("DELETE", "/" + id, null);
        computer.inApp("POST", "/" + id + "/restore", null);
        Files.delete(computer.root.resolve("back.pdf"));
        computer.minutes(2);
        assertEquals(Set.of("kept.pdf", "back.pdf"), computer.inCloud());
        assertEquals(1, computer.missing());
    }

    @Test void aFileDeletedByHandAndRestoredLaterIsBackedUpAgain() throws Exception {
        Computer computer = new Computer("kept.pdf", "back.pdf");
        long id = computer.row("back.pdf").getId();
        computer.inApp("DELETE", "/" + id, null);
        computer.minutes(1);
        assertEquals(Set.of("kept.pdf"), computer.inCloud());
        computer.inApp("POST", "/" + id + "/restore", null);
        computer.minutes(1);
        assertEquals(Set.of("kept.pdf", "back.pdf"), computer.inCloud());
        Files.delete(computer.root.resolve("back.pdf"));
        computer.minutes(2);
        assertEquals(Set.of("kept.pdf", "back.pdf"), computer.inCloud());
    }

    @Test void deletingByHandWhileStorageIsFullMakesRoomForTheWaitingFile() throws Exception {
        Computer computer = new Computer("old.pdf");
        plan(Plan.PAID, quota.usedBytes(computer.account) + 5);
        computer.write("waiting.pdf", "synthetic waiting");
        computer.minutes(2);
        assertEquals(Set.of("old.pdf"), computer.inCloud());
        computer.delete("old.pdf");
        computer.minutes(2);
        assertEquals(Set.of("waiting.pdf"), computer.inCloud());
    }

    @Test void nothingIsDeletedWhenAnyProjectCannotBeRead() throws Exception {
        Computer computer = new Computer("kept.pdf", "one.pdf");
        computer.delete("one.pdf");
        var broken = mock(ProjectFileService.class, i -> { throw new IllegalStateException("database busy"); });
        ReflectionTestUtils.setField(computer.worker, "projectFileService", broken);
        computer.worker.syncFileBackups();
        assertEquals(2, computer.inCloud().size());
        ReflectionTestUtils.setField(computer.worker, "projectFileService", projectFiles);
        computer.worker.syncFileBackups();
        assertEquals(Set.of("kept.pdf"), computer.inCloud());
    }

    // ---- The user decides about the missing ones ----

    @SuppressWarnings("unchecked")
    @ParameterizedTest @EnumSource(Plan.class)
    void theUserDeletesTheMissingBackupsTheyWereShown(Plan plan) throws Exception {
        Computer computer = new Computer("kept.pdf", "Folder/gone.pdf", "returns.pdf", "later.pdf");
        plan(plan);
        for (String name : List.of("Folder/gone.pdf", "returns.pdf")) Files.delete(computer.root.resolve(name));
        computer.minutes(1);
        var shown = computer.worker.missingBackups();
        var files = (List<Map<String, Object>>) shown.get("files");
        assertEquals(Set.of("Folder/gone.pdf", "returns.pdf"), new HashSet<>(files.stream().map(f -> f.get("path")).toList()));
        assertEquals("Synthetic", files.get(0).get("projectName"));

        computer.write("returns.pdf", "synthetic returns.pdf");
        Files.delete(computer.root.resolve("later.pdf"));
        localProjects.reconcileProject(computer.projectId);
        var left = computer.worker.deleteMissingBackups((String) shown.get("accountScope"), mapper.valueToTree(files));
        assertEquals(Set.of("kept.pdf", "returns.pdf", "later.pdf"), computer.inCloud());
        assertEquals(List.of("later.pdf"), ((List<Map<String, Object>>) left.get("files")).stream().map(f -> f.get("path")).toList());
        assertEquals(1, computer.missing());
        assertThrows(RuntimeException.class, () -> computer.worker.deleteMissingBackups("another account", mapper.valueToTree(files)));
    }

    @Test void theReminderChangesOnlyWhenTheMissingFilesDo() throws Exception {
        Computer computer = new Computer(exhibits(3));
        assertEquals("", computer.worker.backupConsent().path("missingBackupsKey").asText("-"));
        Files.delete(computer.root.resolve("exhibit-1.pdf"));
        computer.minutes(1);
        String first = computer.worker.backupConsent().path("missingBackupsKey").asText();
        computer.minutes(1);
        assertEquals(first, computer.worker.backupConsent().path("missingBackupsKey").asText());
        // Another size than exhibit-2: the folder check takes a lone file of the same size and type for a renamed one.
        computer.write("exhibit-1.pdf", "exhibit-1.pdf, another copy");
        Files.delete(computer.root.resolve("exhibit-2.pdf"));
        computer.minutes(1);
        assertEquals(1, computer.missing());
        assertNotEquals(first, computer.worker.backupConsent().path("missingBackupsKey").asText());
    }

    /** Another document was put where the missing one had been: one current copy, and the old one stays recoverable. */
    @Test void anotherFileAtTheSamePlaceTakesOverAndTheOldCopyIsHeld() throws Exception {
        Computer computer = new Computer("kept.pdf", "contract.pdf");
        Files.delete(computer.root.resolve("contract.pdf"));
        computer.minutes(2);
        computer.write("contract.pdf", "a different document");
        computer.minutes(2);
        assertEquals(Set.of("kept.pdf", "contract.pdf"), computer.inCloud());
        assertEquals(1, backups.findByUserId(computer.account).stream().filter(MobileFileBackup::isHeld).count());
        assertEquals(0, computer.missing());
    }
}
