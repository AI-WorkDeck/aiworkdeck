// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.model.entity.*;
import com.checkba.model.entity.lawfirm.*;
import com.checkba.model.entity.pitch.*;
import com.checkba.repository.*;
import com.checkba.service.ProjectCleanupService;
import com.checkba.service.lawfirm.LawFirmAuthority;
import com.checkba.service.lawfirm.LawFirmAuthority.FirmLookup;
import com.checkba.service.lawfirm.LawFirmAuthority.FirmStanding;
import com.checkba.service.mobile.DocumentMirrorWriter;
import com.checkba.service.mobile.MobileBillingClient;
import com.checkba.service.mobile.MobileBillingClient.DeleteAccountResult;
import com.checkba.service.mobile.MobileBillingClient.SignInChanges;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.Column;
import jakarta.persistence.EntityManager;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** What the executor removes after an account was closed, and above all what it leaves alone (dev-board#2715). */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:deletion-executor;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000",
        "security.local-mode=false", "security.admin.allow-all-users=false", "security.awdk-login-enabled=true",
        "security.platform-key-secret=synthetic-test-value", "account.deletion.execution-enabled=true",
        "awd.storage.quarantine.enabled=true"
})
@ActiveProfiles("desktop")
public class AccountDeletionExecutorTest {
    private static final AtomicLong SEQ = new AtomicLong();
    private static final FirmLookup NO_FIRM = new FirmLookup(FirmStanding.CONFIRMED_NO_FIRM, null);

    @Autowired AccountDeletionService deletion;
    @Autowired AccountDeletionExecutor executor;
    @Autowired AccountDeletionExecutionProperties properties;
    @Autowired ProjectCleanupService cleanups;
    @Autowired AccountDeletionJobRepository jobs;
    @Autowired UserRepository users;
    @Autowired AccountBindingRepository bindings;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository members;
    @Autowired MobileTransferRequestRepository transferRows;
    @Autowired EntityManager em;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.checkba.controller.UserController avatars;
    @Autowired com.checkba.service.SystemSettingService settings;
    @Autowired com.checkba.version.memory.MemoryRepoService memoryRepos;
    @Autowired @org.springframework.beans.factory.annotation.Qualifier("memoryEmbeddingStore")
    dev.langchain4j.store.embedding.EmbeddingStore<dev.langchain4j.data.segment.TextSegment> vectors;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired com.checkba.service.mobile.CloudBackupCopyService backupCopies;
    @MockBean MobileBillingClient website;
    @MockBean LawFirmAuthority firms;
    @MockBean com.checkba.service.meeting.MeetingOssClient meetingUploads;
    /** Its timer would take up the queued rows made here. */
    @MockBean com.checkba.service.dd.DdAiService ddJobs;
    @SpyBean com.checkba.service.mobile.MobileRelayBlobStore relay;

    @TempDir static Path root;

    @DynamicPropertySource
    static void ownStorage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
        registry.add("account.deletion.ledger-file", () -> root.toAbsolutePath().resolve("closures.jsonl").toString());
    }

    @BeforeEach
    void setUp() throws IOException {
        // This home outlives a test and a run, and the numbers start over: folders left there would be taken for older ones.
        Path plugins = com.checkba.brand.BrandConfig.get().dataDir().resolve("plugin-data");
        assertTrue(plugins.toString().contains("test-home"), plugins.toString());
        org.springframework.util.FileSystemUtils.deleteRecursively(plugins);
        when(website.signInChanges(anyLong())).thenReturn(new SignInChanges(List.of(), 0));
        when(website.deleteAccount(anyString())).thenReturn(new DeleteAccountResult(true, null, null));
        when(firms.firmOf(any())).thenReturn(NO_FIRM);
    }

    @AfterEach
    void on() { properties.setExecutionEnabled(true); }

    /** The PostgreSQL tests share one database, and a server whose register lacks these closures would not start. */
    @AfterAll
    static void leaveNoClosures(@Autowired JdbcTemplate jdbc) { jdbc.update("delete from account_deletion_job"); }

    // ---------- when it runs ----------

    @Test
    void nothingIsRemovedWhileTheSwitchIsOff() throws IOException {
        Person p = person();
        Long project = project(p.id, "CASE");
        Path file = file(project, "a.docx");
        deletion.deleteAccount(p.id, List.of(project));
        properties.setExecutionEnabled(false);
        later();
        assertTrue(projects.existsById(project));
        assertTrue(Files.exists(file));
        assertEquals("REGISTERED", only(p).getStatus());
    }

    @Test
    void requestsStillRunningWhenTheAccountClosedGetTimeToFinish() {
        Person p = person();
        Long project = project(p.id, "CASE");
        deletion.deleteAccount(p.id, List.of(project));
        executor.run(Instant.now());
        assertTrue(projects.existsById(project));
        assertEquals("REGISTERED", only(p).getStatus());
    }

    // ---------- projects ----------

    @Test
    void aConfirmedPersonalProjectGoesWithItsFilesAndIsOnlyCalledDoneOnceTheCleanupIs() throws IOException {
        Person p = person();
        Long project = project(p.id, "CASE");
        Path file = file(project, "a.docx");
        deletion.deleteAccount(p.id, List.of(project));
        later();
        assertFalse(projects.existsById(project));
        assertFalse(Files.exists(file));
        assertEquals("RUNNING", only(p).getStatus(), "late writes may still land for ten minutes");

        cleanedUp(project);
        later();
        assertEquals("ONLINE_DONE", only(p).getStatus());
        assertNull(only(p).getFailureKind());
    }

    @Test
    void aProjectNobodyDecidedOnAndOneSharedWithColleaguesStay() throws IOException {
        Person p = person();
        Person colleague = person();
        Long unconfirmed = project(p.id, "CASE");
        Long shared = project(p.id, "CASE");
        member(shared, colleague.id, "PARTICIPANT");
        Path one = file(unconfirmed, "a.docx"), two = file(shared, "b.docx");
        deletion.deleteAccount(p.id, List.of(shared));
        later();
        assertTrue(projects.existsById(unconfirmed) && Files.exists(one));
        assertTrue(projects.existsById(shared) && Files.exists(two));
        assertEquals("NEEDS_REVIEW", only(p).getStatus());
    }

    @Test
    void someoneTurningUpAfterTheDecisionStopsTheDeletion() throws IOException {
        Person p = person();
        Person other = person();
        Long project = project(p.id, "CASE");
        Path file = file(project, "a.docx");
        deletion.deleteAccount(p.id, List.of(project));
        member(project, other.id, "READ_ONLY");
        later();
        assertTrue(projects.existsById(project) && Files.exists(file));
        assertEquals("REVIEW", outcome(p, project));
        assertEquals("NEEDS_REVIEW", only(p).getStatus());
    }

    @Test
    void aFileStoredUnderAnotherProjectStopsTheDeletion() throws IOException {
        Person p = person();
        Person other = person();
        Long theirs = project(other.id, "CASE"), project = project(p.id, "CASE");
        Path kept = file(theirs, "theirs.docx");
        save(blank(ProjectFile.class), Map.of("projectId", project, "name", "x.docx", "isFolder", false,
                "filePath", "projects/" + theirs + "/theirs.docx"));
        deletion.deleteAccount(p.id, List.of(project));
        later();
        assertTrue(Files.exists(kept));
        assertTrue(projects.existsById(project));
        assertEquals("REVIEW", outcome(p, project));
    }

    /** Project numbers start over when a database is replaced; what an older project of that number left is not this person's. */
    @Test
    void contentFromAnOlderProjectOfTheSameNumberStays() throws IOException {
        Person p = person();
        Long next = jdbc.queryForObject("select coalesce(max(id), 0) + 1 from project", Long.class);
        jdbc.execute("alter table project alter column id restart with " + next);
        Path older = write(root.resolve("projects/" + next + "/older.docx"));
        Long project = project(p.id, "CASE");
        assertEquals(next, project);
        assertFalse(Files.exists(older), "moved aside when the new project was created");
        Path parked;
        try (var all = Files.walk(root.resolve("orphaned"))) {
            parked = all.filter(f -> f.getFileName().toString().equals("older.docx")).findFirst().orElseThrow();
        }
        Path mine = file(project, "mine.docx");
        String uid = em.createQuery("select f.uid from ProjectFile f where f.projectId = :p", String.class).setParameter("p", project).getSingleResult();
        Path retained = root.resolve("retained-originals/" + project), mirror = root.resolve("mirror-previous/" + project);
        Path ownOriginal = write(retained.resolve(sha(uid)).resolve("original.bin")), ownNote = write(retained.resolve(".restored-" + sha(uid)));
        Path ownDraft = write(retained.resolve("drafts/" + p.id + "/" + sha(uid) + "/" + sha("session") + "/x/original.bin"));
        Path ownInput = write(retained.resolve("input-recovery/" + sha(p.id + ":" + uid) + "/original.bin"));
        Path ownMirror = write(mirror.resolve(sha("projects/" + project + "/mine.docx") + ".docx"));
        Path oldOriginal = write(retained.resolve(sha("old-uid")).resolve("original.bin"));
        Path oldDraft = write(retained.resolve("drafts/" + p.id + "/" + sha("old-uid") + "/" + sha("session") + "/x/original.bin"));
        Path oldMirror = write(mirror.resolve(sha("projects/" + project + "/older.docx") + ".docx"));

        deletion.deleteAccount(p.id, List.of(project));
        later();
        cleanedUp(project);
        later();

        assertFalse(projects.existsById(project));
        for (Path gone : List.of(mine, ownOriginal, ownNote, ownDraft, ownInput, ownMirror)) assertFalse(Files.exists(gone), gone.toString());
        for (Path stays : List.of(parked, oldOriginal, oldDraft, oldMirror)) assertTrue(Files.exists(stays), stays.toString());
        assertEquals("NEEDS_REVIEW", only(p).getStatus(), "what could not be told apart is written down for a person to look at");
        assertTrue(only(p).getCheckpointJson().contains(sha("old-uid")));
    }

    /** Both numbers in the folder's name start over with a new database, so they alone do not say whose it is. */
    @Test
    void assessmentFilesGoOnlyWhenTheyAreTheClosedPersonsAndNotOlderThanTheProject() throws IOException {
        Path assessments = com.checkba.brand.BrandConfig.get().dataDir().resolve("plugin-data").resolve("dpia-workbench");
        Person p = person(), q = person();
        Long mine = project(p.id, "CASE"), older = project(q.id, "CASE");
        Path own = write(assessments.resolve("u" + p.id + "/p" + mine + "/state.json"));
        Path somebodyElses = write(assessments.resolve("u9" + p.id + "/p" + mine + "/state.json"));
        // Linux stamps files a few milliseconds behind the clock the project's own time comes from.
        Instant created = projects.findById(mine).orElseThrow().getCreatedAt().atZone(java.time.ZoneId.systemDefault()).toInstant();
        Files.setLastModifiedTime(own, java.nio.file.attribute.FileTime.from(created.minusMillis(5)));
        Path before = write(assessments.resolve("u" + q.id + "/p" + older + "/state.json"));
        Files.setLastModifiedTime(before, java.nio.file.attribute.FileTime.from(Instant.now().minus(java.time.Duration.ofDays(400))));

        deletion.deleteAccount(p.id, List.of(mine));
        deletion.deleteAccount(q.id, List.of(older));
        later();
        cleanedUp(mine);
        cleanedUp(older);
        later();

        assertFalse(projects.existsById(mine) || projects.existsById(older));
        assertFalse(Files.exists(own.getParent()));
        assertTrue(Files.exists(somebodyElses));
        assertTrue(Files.exists(before));
        for (Person one : List.of(p, q)) assertEquals("NEEDS_REVIEW", only(one).getStatus());
        assertTrue(only(q).getCheckpointJson().contains("plugin-data/dpia-workbench/u" + q.id + "/p" + older));
    }

    /** The meeting plugin names its folders another way: users/7/projects/12, state.json in it. */
    @Test
    void theMeetingListGoesWithTheProjectAndNoNoteOfTheMeetingsStays() throws IOException {
        Path users = com.checkba.brand.BrandConfig.get().dataDir().resolve("plugin-data/tencent-meeting/users");
        Person p = person(), q = person();
        Long mine = project(p.id, "CASE"), older = project(q.id, "CASE");
        Path own = write(users.resolve(p.id + "/projects/" + mine + "/state.json"));
        Path somebodyElses = write(users.resolve("9" + p.id + "/projects/" + mine + "/state.json"));
        Path before = write(users.resolve(q.id + "/projects/" + older + "/state.json"));
        Files.setLastModifiedTime(before, java.nio.file.attribute.FileTime.from(Instant.now().minus(java.time.Duration.ofDays(400))));
        for (Long user : List.of(p.id, 900_000_000L + p.id))
            save(new com.checkba.model.entity.TencentMeetingDeletion(), Map.of("userId", user, "recordFileId", "rec-" + p.id, "deletedAt", java.time.LocalDateTime.now()));

        deletion.deleteAccount(p.id, List.of(mine));
        deletion.deleteAccount(q.id, List.of(older));
        later();
        cleanedUp(mine);
        cleanedUp(older);
        later();

        assertFalse(projects.existsById(mine) || projects.existsById(older));
        assertFalse(Files.exists(own.getParent()));
        assertTrue(Files.exists(somebodyElses));
        assertTrue(Files.exists(before));
        assertTrue(only(q).getCheckpointJson().contains("plugin-data/tencent-meeting/users/" + q.id + "/projects/" + older));
        assertEquals(List.of(900_000_000L + p.id), em.createQuery("select d.userId from TencentMeetingDeletion d where d.recordFileId = :id", Long.class)
                .setParameter("id", "rec-" + p.id).getResultList(), "only the closed person's notes go");
    }

    @Test
    void contentThatCouldNotBeMovedAsideStopsTheDeletion() throws IOException {
        Person p = person();
        Long project = project(p.id, "CASE");
        Path file = file(project, "a.docx");
        write(root.resolve("orphaned/20260101-000000-project-" + project + "0.json"), "{\"notMoved\":[\"x\"]}");
        Path record = write(root.resolve("orphaned/20260101-000000-project-" + project + ".json"), "{\"notMoved\":[\"x\"]}");
        deletion.deleteAccount(p.id, List.of(project));
        later();
        assertTrue(projects.existsById(project) && Files.exists(file) && Files.exists(record));
        assertEquals("REVIEW", outcome(p, project));
    }

    @Test
    void anotherNumbersRecordDoesNotStopTheDeletion() throws IOException {
        Person p = person();
        Long project = project(p.id, "CASE");
        write(root.resolve("orphaned/20260101-000000-project-" + project + "0.json"), "{\"notMoved\":[\"x\"]}");
        deletion.deleteAccount(p.id, List.of(project));
        later();
        assertFalse(projects.existsById(project));
    }

    // ---------- personal files and rows ----------

    @Test
    void rowsThatArrivedLateGoFromEveryPersonalTableAndOtherPeoplesStay() {
        Person p = person();
        Person other = person();
        deletion.deleteAccount(p.id, List.of());
        Map<Class<?>, String> tables = new LinkedHashMap<>();
        for (Class<?> type : personalTables()) {
            String field = List.of("userId", "recipientId", "accountScope").stream()
                    .filter(f -> org.springframework.util.ReflectionUtils.findField(type, f) != null).findFirst().orElse(null);
            if (field == null || type == User.class) continue;
            tables.put(type, field);
            for (Person who : List.of(p, other)) row(type, field, who);
        }
        assertTrue(tables.size() > 35, "the register lists the personal tables");
        Map<Class<?>, Long> theirs = new HashMap<>();
        tables.forEach((type, field) -> theirs.put(type, count(type, field, other)));
        later();
        for (var t : tables.entrySet()) {
            if (t.getKey() != MobileFileBackup.class && t.getKey() != MobileVersionObject.class)
                assertEquals(0, count(t.getKey(), t.getValue(), p), t.getKey().getSimpleName());
            assertEquals(theirs.get(t.getKey()), count(t.getKey(), t.getValue(), other), t.getKey().getSimpleName());
        }
    }

    @Test
    void rowsUnderAPersonalRowGoWithIt() {
        Person p = person();
        Person other = person();
        deletion.deleteAccount(p.id, List.of());
        Map<Person, List<Object>> children = new LinkedHashMap<>();
        for (Person who : List.of(p, other)) {
            Object connection = row(CloudConnection.class, "userId", who), assistant = row(UserAssistant.class, "userId", who);
            Object assignment = row(AssistantAssignment.class, "userId", who);
            Object device = row(RemoteDevice.class, "accountScope", who);
            children.put(who, List.of(save(blank(ProjectRemote.class), Map.of("connectionId", id(connection))),
                    save(blank(UserAssistantMatter.class), Map.of("assistantId", id(assistant))),
                    save(blank(UserAssistantMemory.class), Map.of("assistantId", id(assistant))),
                    save(blank(AssistantAssignmentSeenFile.class), Map.of("assignmentId", id(assignment))),
                    save(blank(RemoteDeviceNonce.class), Map.of("id", id(device) + "00ff"))));
        }
        later();
        for (Object gone : children.get(p)) assertNull(em.find(gone.getClass(), id(gone)), gone.getClass().getSimpleName());
        for (Object stays : children.get(other)) assertNotNull(em.find(stays.getClass(), id(stays)), stays.getClass().getSimpleName());
    }

    @Test
    void backupsAreWaitedForUntilTheirObjectsAreGone() {
        Person p = person();
        deletion.deleteAccount(p.id, List.of());
        row(MobileFileBackup.class, "userId", p);
        later();
        assertEquals("RUNNING", only(p).getStatus());
        jdbc.update("delete from mobile_file_backup where user_id = ?", p.id);
        later();
        assertEquals("ONLINE_DONE", only(p).getStatus());
    }

    /** A backup the phone deleted waits thirty days; one that turns up after the closure does not get them (PR review). */
    @Test
    void aBackupInItsThirtyDaysThatArrivesLateGoesAtOnce() {
        Person p = person();
        deletion.deleteAccount(p.id, List.of());
        MobileFileBackup late = blank(MobileFileBackup.class);
        late.hold(LocalDateTime.now().plusDays(30));
        save(late, Map.of("userId", p.id));
        assertTrue(late.isHeld());
        later();
        MobileFileBackup now = em.find(MobileFileBackup.class, id(late));
        assertTrue(now.isPendingDeletion());
        assertFalse(now.getPurgeAfter().isAfter(LocalDateTime.now()), "due now, not in thirty days");
        assertEquals(1, jdbc.queryForObject("select count(*) from cloud_backup_deletion where user_id = ? and storage_path = ? and reason = 'ACCOUNT_CLOSED'",
                Integer.class, p.id, now.getStoragePath()), "its second copy may go too (dev-board#3176)");
        assertEquals("RUNNING", only(p).getStatus());
        jdbc.update("delete from mobile_file_backup where user_id = ?", p.id);
        later();
        assertEquals("ONLINE_DONE", only(p).getStatus());
    }

    /** dev-board#3176: the second copy of the backups is in another bucket. */
    @Test
    void anAccountIsNotDoneWhileASecondCopyOfItsBackupsIsLeft() {
        Person p = person();
        var bucket = mock(com.checkba.service.mobile.BackupCopyStore.class);
        when(bucket.of(p.id)).thenReturn(List.of(new com.checkba.service.mobile.BackupCopyStore.Copy(p.id, "mobile-backup/" + p.id + "/a", 1, Instant.now())));
        ReflectionTestUtils.setField(backupCopies, "copies", bucket);
        try {
            deletion.deleteAccount(p.id, List.of());
            later();
            assertEquals("RUNNING", only(p).getStatus());
            when(bucket.of(p.id)).thenReturn(List.of());
            later();
            assertEquals("ONLINE_DONE", only(p).getStatus());
        } finally { ReflectionTestUtils.setField(backupCopies, "copies", null); }
    }

    @Test
    void everyPictureOfThePersonGoesAndCanNoLongerBeFetched() throws IOException {
        Person p = person(), other = person();
        String first = p.id + ".png", second = p.id + "_1700000000000.webp";
        String near = p.id + "1.png", theirs = other.id + "_1700000000000.jpg", odd = p.id + "_notes.txt";
        for (String name : List.of(first, second, near, theirs, odd)) write(root.resolve("avatars/" + name));
        for (String name : List.of(first, second, theirs)) assertEquals(200, avatars.getAvatar(name).getStatusCode().value());

        deletion.deleteAccount(p.id, List.of());
        // Whoever knows the address gets nothing from the moment the account is closed, before any file is removed.
        for (String name : List.of(first, second)) assertEquals(404, avatars.getAvatar(name).getStatusCode().value());
        assertTrue(Files.exists(root.resolve("avatars/" + first)));
        later();
        assertFalse(Files.exists(root.resolve("avatars/" + first)) || Files.exists(root.resolve("avatars/" + second)));
        for (String name : List.of(near, theirs, odd)) assertTrue(Files.exists(root.resolve("avatars/" + name)), name);
        assertEquals(200, avatars.getAvatar(theirs).getStatusCode().value());
        assertEquals(404, avatars.getAvatar("99999999999999999999999.png").getStatusCode().value());
        assertEquals("ONLINE_DONE", only(p).getStatus());
    }

    /** Account numbers start over when a database is replaced; an older picture under this number is somebody else's. */
    @Test
    void aPictureFromBeforeTheAccountExistedIsLeftAndNoted() throws IOException {
        Person p = person();
        Path older = write(root.resolve("avatars/" + p.id + ".jpg")), mine = write(root.resolve("avatars/" + p.id + "_1700000000000.jpg"));
        Files.setLastModifiedTime(older, java.nio.file.attribute.FileTime.from(Instant.now().minus(Duration.ofDays(30))));
        deletion.deleteAccount(p.id, List.of());
        later();
        assertTrue(Files.exists(older));
        assertFalse(Files.exists(mine));
        assertTrue(only(p).getCheckpointJson().contains("avatars/" + p.id + ".jpg"));
        assertEquals(404, avatars.getAvatar(p.id + ".jpg").getStatusCode().value());
    }

    @Test
    void clipboardAndFavouriteFilesGoAndARowIsKeptUntilItsFileIsGone() throws IOException {
        Person p = person();
        Path clip = write(root.resolve("clipboard/" + p.id + "/one")), shot = write(root.resolve("favorites/" + p.id + "/fav.png"));
        // A folder with something in it can't be deleted as a file.
        Path stuck = write(root.resolve("clipboard/" + p.id + "/two/inside"));
        clip(p, "clipboard/" + p.id + "/one");
        Object second = clip(p, "clipboard/" + p.id + "/two");
        save(blank(WebFavorite.class), Map.of("userId", p.id, "imagePath", "favorites/" + p.id + "/fav.png"));
        deletion.deleteAccount(p.id, List.of());
        later();
        assertFalse(Files.exists(clip) || Files.exists(shot));
        assertNotNull(em.find(ClipboardItem.class, id(second)));
        assertEquals("BLOCKED", only(p).getStatus());
        assertNotNull(only(p).getFailureKind());

        Files.delete(stuck);
        later();
        assertFalse(Files.exists(stuck.getParent()));
        assertNull(em.find(ClipboardItem.class, id(second)));
        assertEquals("ONLINE_DONE", only(p).getStatus());
    }

    @Test
    void aClipboardRowPointingAtSomebodyElsesFileDoesNotTakeIt() throws IOException {
        Person p = person();
        Person other = person();
        Path theirs = write(root.resolve("clipboard/" + other.id + "/theirs"));
        clip(p, "clipboard/" + other.id + "/theirs");
        clip(p, "clipboard/" + p.id + "/../" + other.id + "/theirs");
        deletion.deleteAccount(p.id, List.of());
        later();
        assertTrue(Files.exists(theirs));
        assertEquals("NEEDS_REVIEW", only(p).getStatus());
    }

    /** Closing the account deletes these quietly; the register keeps where they were until they are really gone. */
    @Test
    void aPhotoTheClosureCouldNotDeleteIsDeletedLater() throws IOException {
        Person p = person();
        Path stuck = write(root.resolve("mobile-relay/" + p.id + "/photo/inside"));
        save(blank(MobileMediaInbox.class), Map.of("userId", p.id, "storagePath", stuck.getParent().toAbsolutePath().normalize().toString()));
        deletion.deleteAccount(p.id, List.of());
        assertTrue(Files.exists(stuck.getParent()));
        later();
        assertEquals("BLOCKED", only(p).getStatus());
        Files.delete(stuck);
        later();
        assertFalse(Files.exists(stuck.getParent()));
        assertEquals("ONLINE_DONE", only(p).getStatus());
        assertFalse(only(p).getCheckpointJson().contains("photo"), "a finished step keeps no locations");
    }

    @Test
    void aMovedAwayOriginalGoesButOneAProjectFileStillNeedsStays() throws IOException {
        Person p = person();
        Person colleague = person();
        Long shared = project(p.id, "CASE");
        member(shared, colleague.id, "PARTICIPANT");
        Path moved = removal(p, shared, "DETACHED", Map.of());
        Path needed = root.resolve("projects/" + shared + "/needed.jpg");
        file(shared, "needed.jpg");
        ProjectFile row = em.createQuery("select f from ProjectFile f where f.projectId = :p", ProjectFile.class).setParameter("p", shared).getSingleResult();
        Files.delete(needed);
        Path onlyCopy = removal(p, shared, "PREPARED", Map.of("fileId", row.getId(), "fileUid", row.getUid()));
        deletion.deleteAccount(p.id, List.of());
        later();
        assertFalse(Files.exists(moved));
        assertTrue(Files.exists(onlyCopy), "the shared project's file is only here now");
        assertEquals("NEEDS_REVIEW", only(p).getStatus());
    }

    // ---------- conversations, access and accounts ----------

    @Test
    void aConversationNobodyElseWasInGoesAndTheOthersStay() {
        Person p = person();
        Person colleague = person();
        Long shared = project(p.id, "CASE");
        member(shared, colleague.id, "PARTICIPANT");
        String assistant = conversation(p, Map.of("type", "AGENT_DIRECT", "agentPrivate", true, "agentProjectId", shared));
        String alone = conversation(p, Map.of("type", "GROUP"));
        String joined = conversation(p, Map.of("type", "GROUP"));
        save(blank(ImMember.class), Map.of("conversationId", joined, "userId", colleague.id));
        // They wrote here and left again.
        String answered = conversation(p, Map.of("type", "GROUP"));
        save(blank(ImMessage.class), Map.of("conversationId", answered, "senderId", colleague.id));
        String matter = conversation(p, Map.of("type", "GROUP", "projectId", shared));
        deletion.deleteAccount(p.id, List.of());
        later();
        for (String gone : List.of(assistant, alone)) {
            assertNull(em.find(ImConversation.class, gone));
            for (Class<?> part : List.of(ImMember.class, ImMessage.class, ImAttachment.class, ImAgentTurn.class, ImInvitation.class))
                assertEquals(0, parts(part, gone), part.getSimpleName());
        }
        for (String stays : List.of(joined, answered, matter)) {
            assertNotNull(em.find(ImConversation.class, stays));
            assertTrue(parts(ImMessage.class, stays) > 0 && parts(ImAttachment.class, stays) > 0);
        }
    }

    @Test
    void everyWayInOfTheClosedAccountEndsAndOtherPeoplesStay() {
        Person p = person();
        Person colleague = person();
        Long project = project(colleague.id, "CASE");
        member(project, p.id, "PARTICIPANT");
        member(project, colleague.id, "ADMIN");
        String group = conversation(colleague, Map.of("type", "GROUP", "projectId", project));
        save(blank(ImMember.class), Map.of("conversationId", group, "userId", p.id));
        Map<Person, List<Object>> rows = new LinkedHashMap<>();
        for (Person who : List.of(p, colleague)) rows.put(who, List.of(
                save(blank(ImInvitation.class), Map.of("conversationId", group, "issuedBy", who.id)),
                save(blank(ImInvitation.class), Map.of("conversationId", group, "issuedBy", who.id, "usedAt", Instant.now())),
                save(blank(LawFirmCommitteeAppointment.class), Map.of("userId", who.id, "state", "ACCEPTED")),
                save(blank(ProjectInvitation.class), Map.of("projectId", project, "createdBy", who.id)),
                save(blank(TabularTableShare.class), Map.of("projectId", project, "createdBy", who.id, "snapshotJson", "{}", "hasPasscode", true, "passcodeHash", "x"))));
        deletion.deleteAccount(p.id, List.of());
        later();
        assertEquals(0, count(ProjectMember.class, "userId", p));
        assertEquals(0, count(ImMember.class, "userId", p));
        assertEquals(1, count(ProjectMember.class, "userId", colleague));
        assertEquals(1, count(ImMember.class, "userId", colleague));
        List<Object> mine = rows.get(p), theirs = rows.get(colleague);
        assertNull(em.find(ImInvitation.class, ReflectionTestUtils.getField(mine.get(0), "tokenHash")));
        assertNotNull(em.find(ImInvitation.class, ReflectionTestUtils.getField(mine.get(1), "tokenHash")));
        assertNotNull(em.find(ImInvitation.class, ReflectionTestUtils.getField(theirs.get(0), "tokenHash")));
        assertEquals("REVOKED", fresh(mine.get(2)).getState());
        assertEquals("ACCEPTED", fresh(theirs.get(2)).getState());
        assertNotNull(((ProjectInvitation) stored(mine.get(3))).getRevokedAt());
        assertNull(((ProjectInvitation) stored(theirs.get(3))).getRevokedAt());
        TabularTableShare ended = (TabularTableShare) stored(mine.get(4)), open = (TabularTableShare) stored(theirs.get(4));
        assertTrue(ended.getRevokedAt() != null && ended.getSnapshotJson() == null && ended.getPasscodeHash() == null);
        assertNotEquals(((TabularTableShare) mine.get(4)).getTokenHash(), ended.getTokenHash());
        assertTrue(open.getRevokedAt() == null && open.getSnapshotJson() != null);
    }

    @Test
    void aTransfersChargeStaysAndWhatWasSentGoes() throws IOException {
        Person p = person();
        Path stuck = write(root.resolve("mobile-relay/" + p.id + "/transfer/inside"));
        Object row = save(blank(MobileTransferRequest.class), Map.of("userId", p.id, "kind", "PUSH", "status", "STAGED", "fileName", "matter.docx",
                "payloadJson", "{}", "storagePath", stuck.getParent().toAbsolutePath().normalize().toString(), "chargedCredits", 3, "chargeLedgerId", "ledger"));
        deletion.deleteAccount(p.id, List.of());
        MobileTransferRequest kept = (MobileTransferRequest) stored(row);
        assertNotNull(kept, "the charge is an account record");
        assertTrue(kept.getFileName() == null && kept.getPayloadJson() == null && kept.getStoragePath() == null);
        assertEquals("", kept.getProjectKey());
        assertEquals("", kept.getDeviceId());
        assertEquals("EXPIRED", kept.getStatus());
        assertEquals(3, kept.getChargedCredits());
        assertEquals("ledger", kept.getChargeLedgerId());
        assertTrue(transferRows.findByStatusInAndChargedCreditsIsNotNullAndRefundedAtIsNull(List.of("EXPIRED")).stream()
                .noneMatch(r -> r.getUserId().equals(p.id)), "there is no account left to refund to");
        // One that arrived late.
        Path late = write(root.resolve("mobile-relay/" + p.id + "/late"));
        Object second = save(blank(MobileTransferRequest.class), Map.of("userId", p.id, "kind", "PUSH", "status", "STAGED", "fileName", "matter.docx",
                "storagePath", late.toAbsolutePath().normalize().toString()));
        Files.delete(stuck);
        later();
        assertFalse(Files.exists(late) || Files.exists(stuck.getParent()));
        assertNull(((MobileTransferRequest) stored(second)).getFileName());
        assertEquals("ONLINE_DONE", only(p).getStatus());
    }

    @Test
    void whatAnAssignmentCostOutlivesItsProjectWithoutItsText() {
        Person p = person();
        Person colleague = person();
        Long own = project(p.id, "CASE"), shared = project(p.id, "CASE");
        member(shared, colleague.id, "PARTICIPANT");
        List<Object> runs = new ArrayList<>(), assignments = new ArrayList<>();
        for (Long project : List.of(own, shared)) {
            Object assignment = save(blank(AssistantAssignment.class), Map.of("projectId", project, "userId", p.id));
            assignments.add(assignment);
            runs.add(save(blank(AssistantAssignmentRun.class), Map.of("projectId", project, "userId", p.id, "assignmentId", id(assignment), "status", "QUEUED",
                    "did", "synthetic", "needs", "synthetic", "title", "synthetic", "costState", "SETTLED", "costMicros", 1200L, "costCurrency", "USD")));
            // what started a run can name a file
            jdbc.update("update assistant_assignment_run set idempotency_key = ? where id = ?", "file:synthetic statement.docx", id(runs.get(runs.size() - 1)));
        }
        deletion.deleteAccount(p.id, List.of(own));
        later();
        assertFalse(projects.existsById(own));
        for (Object assignment : assignments) assertNull(stored(assignment));
        for (Object run : runs) {
            AssistantAssignmentRun kept = (AssistantAssignmentRun) stored(run);
            assertNotNull(kept);
            assertTrue(kept.getDid() == null && kept.getNeeds() == null && kept.getTitle() == null);
            assertEquals("deleted:" + kept.getId(), kept.getIdempotencyKey());
            assertEquals("FAILED", kept.getStatus());
            assertEquals(1200L, kept.getCostMicros());
        }
    }

    @Test
    void draftHoursGoAndHoursHandedInOrBilledStay() {
        Person p = person();
        Person other = person();
        Object draft = hours(p, Map.of("status", "DRAFT")), handedIn = hours(p, Map.of("status", "SUBMITTED"));
        Object billed = hours(p, Map.of("status", "DRAFT", "billId", 7L)), theirs = hours(other, Map.of("status", "DRAFT"));
        Object draftNote = save(blank(LawFirmTimeEntryAudit.class), Map.of("entryId", id(draft)));
        Object billedNote = save(blank(LawFirmTimeEntryAudit.class), Map.of("entryId", id(billed)));
        Object keeper = save(blank(LawFirmTimekeeper.class), Map.of("userId", p.id, "displayName", "synthetic", "level", "partner", "standardRateCents", 500L));
        deletion.deleteAccount(p.id, List.of());
        later();
        assertNull(stored(draft));
        assertNull(stored(draftNote));
        for (Object stays : List.of(handedIn, billed, theirs, billedNote)) assertNotNull(stored(stays));
        LawFirmTimekeeper kept = (LawFirmTimekeeper) stored(keeper);
        assertTrue(kept.getDisplayName() == null && kept.getLevel() == null);
        assertEquals(500L, kept.getStandardRateCents());
    }

    // ---------- what is private in a shared project ----------

    @Test
    void privatePartsOfASharedProjectGoAndTheProjectsOwnContentStays() {
        Person p = person();
        Person colleague = person();
        Long shared = project(p.id, "CASE");
        member(shared, colleague.id, "PARTICIPANT");
        List<Object> gone = new ArrayList<>(), stays = new ArrayList<>();
        hiddenConversation(p, shared, "assignment", gone);
        hiddenConversation(colleague, shared, "assignment", stays);
        hiddenConversation(p, shared, "litigation-visual", stays);
        hiddenConversation(p, shared, null, stays);
        for (Person who : List.of(p, colleague)) {
            List<Object> mine = who == p ? gone : stays;
            mine.add(save(blank(HarnessEvolutionEntry.class), Map.of("userId", who.id, "projectId", shared, "scope", "user")));
            stays.add(save(blank(HarnessEvolutionEntry.class), Map.of("userId", who.id, "projectId", shared, "scope", "project")));
            mine.add(save(blank(TabularRowAssignment.class), Map.of("projectId", shared, "assigneeUserId", who.id, "assignedBy", colleague.id)));
            mine.add(save(blank(MessageCenterNotice.class), Map.of("recipientId", who.id, "senderId", colleague.id)));
            for (Class<?> type : List.of(ConversationSummary.class, PluginJob.class, PluginAgentSession.class)) {
                // Neither has to be in a project.
                if (type != PluginAgentSession.class) mine.add(save((Object) blank(type), Map.of("userId", who.id)));
                stays.add(save((Object) blank(type), Map.of("userId", who.id, "projectId", shared)));
            }
            mine.add(save(blank(CompletionEntry.class), Map.of("scopeKey", "u:" + who.id)));
        }
        stays.add(save(blank(TabularRowAssignment.class), Map.of("projectId", shared, "assigneeUserId", colleague.id, "assignedBy", p.id)));
        stays.add(save(blank(MessageCenterNotice.class), Map.of("recipientId", colleague.id, "senderId", p.id)));
        stays.add(save(blank(TabularTemplate.class), Map.of("projectId", shared, "createdBy", p.id)));
        stays.add(save(blank(ProjectTranscriptConsent.class), Map.of("projectId", shared, "enabledBy", p.id)));
        stays.add(save(blank(MeetingRecording.class), Map.of("projectId", shared, "createdBy", p.id)));
        stays.add(save(blank(RememberedAiMark.class), Map.of("projectId", shared)));
        ProjectTask task = save(blank(ProjectTask.class), Map.of("projectId", shared, "userId", p.id, "assigneeId", p.id));
        ProjectTask theirs = save(blank(ProjectTask.class), Map.of("projectId", shared, "userId", p.id, "assigneeId", colleague.id));
        deletion.deleteAccount(p.id, List.of());
        later();
        for (Object o : gone) assertNull(stored(o), o.getClass().getSimpleName());
        for (Object o : stays) assertNotNull(stored(o), o.getClass().getSimpleName());
        assertNull(((ProjectTask) stored(task)).getAssigneeId());
        assertEquals(colleague.id, ((ProjectTask) stored(theirs)).getAssigneeId());
    }

    /** Somebody else with the very same name keeps it: rows are told apart by account number, never by the name. */
    @Test
    void theNameKeptNextToWhatThePersonWroteGoesAndEverybodyElsesStays() {
        Person p = person();
        Person colleague = person();
        Long shared = project(p.id, "CASE");
        member(shared, colleague.id, "PARTICIPANT");
        Map<Person, Map<String, Object>> rows = new LinkedHashMap<>();
        for (Person who : List.of(p, colleague)) {
            Person other = who == p ? colleague : p;
            Map<String, Object> mine = new LinkedHashMap<>();
            mine.put("createdByName", save(blank(TabularTemplate.class), Map.of("projectId", shared, "createdBy", who.id, "createdByName", "Same Name",
                    "updatedBy", other.id, "updatedByName", "Same Name")));
            mine.put("authorName", save(blank(TabularCellComment.class), Map.of("projectId", shared, "authorUserId", who.id, "authorName", "Same Name",
                    "resolvedBy", other.id, "resolvedByName", "Same Name")));
            mine.put("actorName", save(blank(TabularAuditEvent.class), Map.of("projectId", shared, "actorUserId", who.id, "actorName", "Same Name")));
            mine.put("creatorName", save(blank(ProjectVariable.class), Map.of("projectId", shared, "creatorId", who.id, "creatorName", "Same Name")));
            ClientAgentEscalation asked = save(blank(ClientAgentEscalation.class), Map.of("projectId", shared, "clientUserId", who.id,
                    "clientName", "Same Name", "handledBy", other.id));
            mine.put("clientName", asked);
            mine.put("question authorName", save(blank(ClientAgentMessage.class), Map.of("projectId", shared, "clientUserId", who.id, "role", "CLIENT", "authorName", "Same Name")));
            mine.put("reply authorName", save(blank(ClientAgentMessage.class), Map.of("projectId", shared, "clientUserId", who.id, "role", "ASSISTANT", "authorName", "Same Name")));
            // Written by the lawyer who handled it, in the other person's thread.
            rows.computeIfAbsent(other, x -> new LinkedHashMap<>()).put("lawyer authorName", save(blank(ClientAgentMessage.class), Map.of("projectId", shared,
                    "clientUserId", who.id, "role", "LAWYER", "escalationId", asked.getId(), "authorName", "Same Name")));
            rows.computeIfAbsent(who, x -> new LinkedHashMap<>()).putAll(mine);
        }
        List<Object> given = new ArrayList<>();
        for (Person[] change : new Person[][]{{p, colleague}, {colleague, p}})
            given.add(save(blank(TabularAuditEvent.class), Map.of("projectId", shared, "eventType", TabularAuditEvent.ASSIGNEE_CHANGED, "oldValue", "Same Name",
                    "newValue", "Same Name", "detailJson", "{\"oldAssigneeUserId\":\"" + change[0].id + "\",\"newAssigneeUserId\":\"" + change[1].id + "\"}")));
        deletion.deleteAccount(p.id, List.of());
        later();
        assertEquals(List.of("已注销用户", "Same Name", "Same Name", "已注销用户"), given.stream().flatMap(e -> java.util.stream.Stream.of(field(stored(e), "oldValue"), field(stored(e), "newValue"))).toList());
        rows.get(p).forEach((what, row) -> assertEquals(what.startsWith("reply") ? "Same Name" : "已注销用户", field(stored(row), lastWord(what)), what));
        rows.get(colleague).forEach((what, row) -> assertEquals("Same Name", field(stored(row), lastWord(what)), what));
        assertEquals("Same Name", field(stored(rows.get(p).get("createdByName")), "updatedByName"));
        assertEquals("已注销用户", field(stored(rows.get(colleague).get("createdByName")), "updatedByName"));
        assertEquals("Same Name", field(stored(rows.get(p).get("authorName")), "resolvedByName"));
        assertEquals("已注销用户", field(stored(rows.get(colleague).get("authorName")), "resolvedByName"));
    }

    /** Unique as far as the column has room, e.g. a three-letter currency. */
    private static String word(int room) {
        String word = "s" + SEQ.incrementAndGet();
        return word.substring(Math.max(0, word.length() - room));
    }

    private static String lastWord(String what) { return what.substring(what.lastIndexOf(' ') + 1); }

    @Test
    void nothingTheClosedAccountStartedGoesOnRunning() {
        Person p = person();
        Person colleague = person();
        Long shared = project(p.id, "CASE");
        member(shared, colleague.id, "PARTICIPANT");
        Map<Person, Map<String, Object>> rows = new LinkedHashMap<>();
        for (Person who : List.of(p, colleague)) {
            Map<String, Object> mine = new HashMap<>();
            for (String state : List.of("QUEUED", "RUNNING", "DONE"))
                mine.put("dd " + state, save(blank(DdAiJob.class), Map.of("projectId", shared, "userId", who.id, "status", state)));
            for (String state : List.of("pending", "remote_pending", "applied"))
                mine.put("inbox " + state, save(blank(AgentInboxItem.class), Map.of("projectId", shared, "userId", who.id, "state", state)));
            for (String state : List.of("RUNNING", "AWAITING_INPUT", "FINISHED"))
                mine.put("run " + state, save(blank(AgentRunRecord.class), Map.of("projectId", shared, "userId", who.id, "status", state)));
            for (String state : List.of("queued", "running", "done"))
                mine.put("plugin " + state, save(blank(PluginJob.class), Map.of("projectId", shared, "userId", who.id, "status", state)));
            for (String state : List.of("queued", "completed"))
                mine.put("turn " + state, save(blank(ImAgentTurn.class), Map.of("requestedBy", who.id, "status", state)));
            mine.put("agent", save(blank(ClientAgent.class), Map.of("projectId", who == p ? shared : project(who.id, "CASE"), "ownerUserId", who.id, "status", "ACTIVE")));
            rows.put(who, mine);
        }
        deletion.deleteAccount(p.id, List.of());
        later();
        Map<String, Object> mine = rows.get(p), theirs = rows.get(colleague);
        for (String gone : List.of("dd QUEUED", "dd RUNNING", "inbox pending", "inbox remote_pending")) assertNull(stored(mine.get(gone)), gone);
        for (String stays : List.of("dd DONE", "inbox applied")) assertNotNull(stored(mine.get(stays)), stays);
        Map<String, String> ended = Map.of("run RUNNING", "ERROR", "run AWAITING_INPUT", "ERROR", "run FINISHED", "FINISHED",
                "plugin queued", "cancelled", "plugin running", "cancelled", "plugin done", "done",
                "turn queued", "failed", "turn completed", "completed", "agent", "PAUSED");
        ended.forEach((row, status) -> assertEquals(status, status(mine.get(row)), row));
        theirs.forEach((row, before) -> {
            if (row.startsWith("inbox")) assertNotNull(stored(before), row);
            else assertEquals(ReflectionTestUtils.getField(before, "status"), status(before), row);
        });
    }

    @Test
    void aSharedPitchEntryIsWithdrawnAndItsTextRemoved() {
        Person p = person();
        Person colleague = person();
        Map<String, Object> entry = Map.of("ownerName", "synthetic", "payloadJson", "{}", "teamIds", "t");
        List<PitchSharedEntry> entries = new ArrayList<>();
        List<PitchEntryUse> uses = new ArrayList<>();
        for (Person who : List.of(p, colleague)) {
            Map<String, Object> values = new HashMap<>(entry);
            values.put("ownerUserId", who.id);
            entries.add(save(blank(PitchSharedEntry.class), values));
            uses.add(save(blank(PitchEntryUse.class), Map.of("usedByUserId", who.id, "usedByName", "synthetic")));
        }
        deletion.deleteAccount(p.id, List.of());
        later();
        PitchSharedEntry mine = (PitchSharedEntry) stored(entries.get(0)), theirs = (PitchSharedEntry) stored(entries.get(1));
        assertNotNull(field(mine, "withdrawnAt"));
        assertTrue(field(mine, "payloadJson") == null && field(mine, "ownerName") == null);
        assertTrue(field(theirs, "withdrawnAt") == null && field(theirs, "payloadJson") != null);
        assertNull(field(stored(uses.get(0)), "usedByName"));
        assertNotNull(field(stored(uses.get(1)), "usedByName"));
    }

    // ---------- feedback, settings, memory ----------

    @Test
    void ordinaryFeedbackLosesThePersonAndAReviewCaseStaysWhole() throws IOException {
        Person p = person();
        Person colleague = person();
        Map<String, UserFeedback> mine = new HashMap<>();
        for (String status : List.of("NEW", "HELD", "FAILED", "EMAILED", "PR_OPENED", "SKIPPED", "RESOLVED")) mine.put(status, feedback(p, status, Map.of()));
        UserFeedback review = feedback(p, "NEW", Map.of("source", "CLOUD", "platform", "system-content-review",
                "installId", "mobile-assistant-" + p.id, "clientRef", "review-1"));
        UserFeedback theirs = feedback(colleague, "NEW", Map.of());
        deletion.deleteAccount(p.id, List.of());
        later();

        for (String status : mine.keySet()) {
            UserFeedback row = mine.get(status);
            UserFeedback now = (UserFeedback) stored(row);
            assertFalse(Files.exists(root.resolve("feedback/" + row.getId())), status);
            assertEquals(0, partsOf(row), status);
            if (List.of("SKIPPED", "RESOLVED").contains(status)) {
                assertNull(now, status);
                continue;
            }
            assertEquals(List.of("EMAILED", "PR_OPENED").contains(status) ? status : "SKIPPED", now.getStatus(), "nothing is left to look into");
            assertEquals("BUG", now.getKind());
            assertEquals("1.0", now.getAppVersion());
            for (String gone : List.of("userId", "installId", "clientRef", "projectId", "text", "voiceTranscript", "page", "platform", "contextJson",
                    "triageJson", "lastError", "resolvedBy", "reporterResponse")) assertNull(field(now, gone), status + " " + gone);
        }
        for (UserFeedback kept : List.of(review, theirs)) {
            assertEquals("synthetic", ((UserFeedback) stored(kept)).getText());
            assertNotNull(((UserFeedback) stored(kept)).getUserId());
            assertEquals(2, partsOf(kept));
            assertTrue(Files.exists(root.resolve("feedback/" + kept.getId() + "/0.png")));
        }
        assertEquals("ONLINE_DONE", only(p).getStatus());
    }

    @Test
    void settingsThatAreCertainlyThePersonsGoAndEveryOtherStays() {
        Person p = person();
        Person colleague = person();
        save(blank(CloudConnection.class), Map.of("userId", p.id, "accountFingerprint", "aaaaaaaaaaaa"));
        save(blank(TrialBalance.class), Map.of("userId", p.id, "accountFingerprint", "bbbbbbbbbbbb"));
        Set<String> gone = new HashSet<>(), stay = new HashSet<>(Set.of("vault.local_ai_seen", "ai.crossBorder.recordHold", "synthetic.other"));
        for (String account : List.of("local", "aaaaaaaaaaaa", "bbbbbbbbbbbb")) {
            gone.addAll(credentials(p.id, account));
            stay.addAll(credentials(colleague.id, account));
            // The same number at the start of a longer one.
            stay.addAll(credentials(p.id * 10, account));
        }
        for (Person who : List.of(p, colleague)) for (String end : List.of("", ".version", ".at"))
            (who == p ? gone : stay).add("user." + who.id + ".ocr.fallback" + end);
        for (Set<String> keys : List.of(gone, stay)) keys.forEach(key -> settings.set(key, "synthetic"));
        settings.set("plugin-background.registrations", "[" + background(p) + "," + background(colleague) + "]");
        deletion.deleteAccount(p.id, List.of());
        later();
        gone.forEach(key -> assertNull(settings.get(key, null), key));
        stay.forEach(key -> assertEquals("synthetic", settings.get(key, null), key));
        assertEquals("[" + background(colleague) + "]", settings.get("plugin-background.registrations", null));
        assertFalse(only(p).getCheckpointJson().contains("credentials\":"));
        assertEquals("ONLINE_DONE", only(p).getStatus());
    }

    @Test
    void anUnreadableListOfBackgroundCallsIsNotReplaced() {
        Person p = person();
        settings.set("plugin-background.registrations", "not json");
        try {
            deletion.deleteAccount(p.id, List.of());
            later();
            assertEquals("not json", settings.get("plugin-background.registrations", null));
            assertEquals("BLOCKED", only(p).getStatus());
        } finally {
            settings.remove("plugin-background.registrations");
        }
    }

    @Test
    void whatWasRememberedAboutThePersonGoesAndWhatTheProjectRemembersStays() throws IOException {
        Person p = person();
        Person colleague = person();
        Long shared = project(colleague.id, "CASE");
        member(shared, p.id, "PARTICIPANT");
        List<MemoryEntry> gone = new ArrayList<>(), stay = new ArrayList<>();
        for (Person who : List.of(p, colleague)) {
            List<MemoryEntry> own = who == p ? gone : stay;
            own.add(remembered(who, "user", null));
            own.add(remembered(who, "user", shared));
            own.add(remembered(who, "global", null));
            own.add(remembered(who, "conversation", null));
            stay.add(remembered(who, "project", shared));
            // In a conversation only this person could open, and in one the whole project reads.
            for (String kind : List.of("assignment", "litigation-visual")) {
                String conversation = UUID.randomUUID().toString();
                Map<String, Object> message = new HashMap<>(Map.of("projectId", shared, "userId", who.id, "role", "USER", "conversationId", conversation));
                message.put("conversationScope", kind);
                save(blank(ProjectAiMessage.class), message);
                (kind.equals("assignment") ? own : stay).add(remembered(who, "conversation", shared, conversation));
            }
        }
        List<Object> goneToo = new ArrayList<>(), stayToo = new ArrayList<>();
        for (Person who : List.of(p, colleague)) {
            List<Object> rows = who == p ? goneToo : stayToo;
            MemoryDocumentSpace space = save(blank(MemoryDocumentSpace.class), Map.of("scope", "user", "ownerKey", who.id.toString()));
            rows.add(space);
            rows.add(save(blank(MemoryDocument.class), Map.of("spaceId", space.getId())));
            rows.add(save(blank(MemoryRemote.class), Map.of("repoKey", "user-" + who.id + "-memory")));
            write(memoryRepos.gitDir("user-" + who.id + "-memory").resolve("HEAD"));
        }
        // A project with the same number as the person.
        stayToo.add(save(blank(MemoryDocumentSpace.class), Map.of("scope", "project", "ownerKey", p.id.toString())));
        deletion.deleteAccount(p.id, List.of());
        later();
        gone.forEach(entry -> assertTrue(stored(entry) == null && !indexed(entry), entry.getScope()));
        stay.forEach(entry -> assertTrue(stored(entry) != null && indexed(entry), entry.getScope()));
        goneToo.forEach(row -> assertNull(stored(row), row.getClass().getSimpleName()));
        stayToo.forEach(row -> assertNotNull(stored(row), row.getClass().getSimpleName()));
        assertFalse(Files.exists(memoryRepos.gitDir("user-" + p.id + "-memory")));
        assertTrue(Files.exists(memoryRepos.gitDir("user-" + colleague.id + "-memory")));
        assertEquals("ONLINE_DONE", only(p).getStatus());
    }

    // ---------- fixtures ----------

    // ---------- stored objects ----------

    /** Account numbers can come back after a database was restored, so what is older than the account is somebody else's. */
    @Test
    void whatStorageStillHoldsForThePersonGoesAndWhatIsOlderThanTheAccountStays() throws IOException {
        Person p = person();
        Path photo = write(root.resolve("mobile-relay/" + p.id + "/unlisted"));
        Path backup = write(root.resolve("mobile-backup/" + p.id + "/unlisted"));
        // Object storage says when to the second, so something stored right after registering can look a moment older.
        Instant registered = users.findById(p.id).orElseThrow().getCreatedAt().atZone(java.time.ZoneId.systemDefault()).toInstant();
        Files.setLastModifiedTime(backup, java.nio.file.attribute.FileTime.from(registered.minusMillis(900)));
        Path older = write(root.resolve("mobile-backup/" + p.id + "/older"));
        Files.setLastModifiedTime(older, java.nio.file.attribute.FileTime.from(Instant.now().minus(Duration.ofDays(9))));
        Path other = write(root.resolve("mobile-backup/" + p.id + "0/theirs"));
        deletion.deleteAccount(p.id, List.of());
        later();
        assertFalse(Files.exists(photo));
        assertFalse(Files.exists(backup));
        assertTrue(Files.exists(older));
        assertTrue(Files.exists(other), "a longer number starting the same way");
        assertEquals("NEEDS_REVIEW", only(p).getStatus());
        assertTrue(only(p).getCheckpointJson().contains("older"));
    }

    @Test
    void storageThatKeepsOldVersionsStopsBeforeAnythingIsDeletedThere() throws IOException {
        Person p = person();
        Path photo = write(root.resolve("mobile-relay/" + p.id + "/photo"));
        Path unlisted = write(root.resolve("mobile-backup/" + p.id + "/unlisted"));
        doThrow(new IllegalStateException("synthetic")).when(relay).requireNoOldVersions();
        deletion.deleteAccount(p.id, List.of());
        jdbc.update("update account_deletion_job set checkpoint_json = replace(checkpoint_json, '\"inbox\":[]', ?) where user_id = ?",
                "\"inbox\":[\"" + photo.toAbsolutePath().normalize() + "\"]", p.id);
        later();
        assertEquals("BLOCKED", only(p).getStatus());
        assertTrue(Files.exists(photo));
        assertTrue(Files.exists(unlisted));
        doNothing().when(relay).requireNoOldVersions();
        later();
        assertFalse(Files.exists(photo));
        assertFalse(Files.exists(unlisted));
        assertEquals("ONLINE_DONE", only(p).getStatus());
    }

    @Test
    void recordingsSentOutForTranscriptionGoWithTheirProject() {
        for (String key : List.of("meeting.asr.access-key-id", "meeting.asr.access-key-secret", "meeting.asr.app-key", "meeting.oss.bucket", "meeting.oss.endpoint"))
            settings.set(key, "synthetic");
        Person p = person();
        Person colleague = person();
        Long own = project(p.id, "CASE"), shared = project(p.id, "CASE");
        member(shared, colleague.id, "PARTICIPANT");
        MeetingRecording mine = save(blank(MeetingRecording.class), Map.of("projectId", own, "createdBy", p.id));
        save(blank(MeetingRecording.class), Map.of("projectId", shared, "createdBy", p.id));
        doThrow(new IllegalStateException("synthetic")).doNothing().when(meetingUploads).deleteAndCheck(any(), anyString());
        deletion.deleteAccount(p.id, List.of(own));
        later();
        cleanedUp(own);
        later();
        assertNull(stored(mine));
        assertEquals("BLOCKED", only(p).getStatus());
        later();
        assertEquals("ONLINE_DONE", only(p).getStatus());
        verify(meetingUploads, atLeastOnce()).deleteAndCheck(any(), eq("awd-meetings/" + own + "/" + mine.getId() + ".mp3"));
        verify(meetingUploads, atLeastOnce()).deleteAndCheck(any(), eq("awd-meetings/" + own + "/" + mine.getId() + ".webm"));
        verify(meetingUploads, never()).deleteAndCheck(any(), startsWith("awd-meetings/" + shared + "/"));
    }

    @Test
    void textRecognisedFromTheProjectsFilesGoesWithThem() throws IOException {
        Person p = person();
        Long own = project(p.id, "CASE");
        byte[] mine = Files.readAllBytes(write(file(own, "scan.pdf"), "synthetic scan " + own)), other = ("another scan " + own).getBytes(StandardCharsets.UTF_8);
        var recognised = new com.checkba.service.ocr.OcrResultCache(root.toAbsolutePath().resolve(".ocr-cache"), 300);
        recognised.put(own, mine, "cloud", "synthetic text");
        recognised.put(own, mine, "local", "synthetic text");
        recognised.put(own + 1_000_000, other, "cloud", "synthetic text");
        deletion.deleteAccount(p.id, List.of(own));
        later();
        assertNull(recognised.get(own, mine, "cloud"));
        assertNull(recognised.get(own, mine, "local"));
        assertNotNull(recognised.get(own + 1_000_000, other, "cloud"));
    }

    @Test
    void recognisedTextStaysWhileAnotherProjectUsesItAndOldResultsWithoutAProjectGo() throws IOException {
        Person p = person();
        Long own = project(p.id, "CASE"), theirs = own + 1_000_000;
        byte[] scan = Files.readAllBytes(write(file(own, "scan.pdf"), "shared scan " + own));
        Path cache = root.toAbsolutePath().resolve(".ocr-cache");
        var recognised = new com.checkba.service.ocr.OcrResultCache(cache, 300);
        recognised.put(own, scan, "both", "synthetic text");
        recognised.put(theirs, scan, "both", "synthetic text");
        // as an earlier version left it: nothing says who used it
        recognised.put(own, scan, "old", "synthetic text");
        try (var marks = Files.list(cache.resolve("used-by/" + own))) {
            for (Path mark : marks.filter(m -> m.toString().contains("-old")).toList()) Files.delete(mark);
        }
        deletion.deleteAccount(p.id, List.of(own));
        later();
        assertFalse(Files.exists(cache.resolve("used-by/" + own)));
        assertNotNull(recognised.get(theirs, scan, "both"));
        assertNull(recognised.get(theirs, scan, "old"));
    }

    private UserFeedback feedback(Person who, String status, Map<String, Object> more) throws IOException {
        Map<String, Object> values = new HashMap<>();
        for (String text : List.of("clientRef", "voiceTranscript", "page", "platform", "contextJson", "triageJson", "lastError", "resolvedBy", "reporterResponse", "text"))
            values.put(text, "synthetic");
        values.putAll(Map.of("userId", who.id, "source", "LOCAL", "installId", "i" + SEQ.incrementAndGet(), "projectId", 1L, "kind", "BUG",
                "appVersion", "1.0", "status", status));
        values.putAll(more);
        UserFeedback row = save(blank(UserFeedback.class), values);
        save(blank(FeedbackAttachment.class), Map.of("feedbackId", row.getId(), "storedName", "0.png"));
        save(FeedbackHandlingEvent.create(row.getId(), "PROGRESS", "synthetic", null, 1L, "synthetic", LocalDateTime.now(), null, null), Map.of());
        write(root.resolve("feedback/" + row.getId() + "/0.png"));
        return row;
    }

    private long partsOf(UserFeedback row) {
        long found = 0;
        for (String part : List.of("FeedbackAttachment", "FeedbackHandlingEvent"))
            found += em.createQuery("select count(x) from " + part + " x where x.feedbackId = :id", Long.class).setParameter("id", row.getId()).getSingleResult();
        return found;
    }

    /** One of each kind of key a connection is kept under, written the way its own service writes it. */
    private static List<String> credentials(Long user, String account) {
        String digest = sha(user + ":" + account).substring(0, 24);
        return List.of("plugin.credentials." + user + "." + account + ".synthetic.main", "plugin.credentials.dd-client." + user + "." + account,
                "mcp.user." + digest, "plugin.credentials.mcp." + digest + ".one", "connector.courtlistener." + digest,
                "plugin.credentials.connector.courtlistener." + digest + ".token");
    }

    private static String background(Person who) {
        return "{\"pluginId\":\"synthetic\",\"userId\":" + who.id + ",\"projectId\":1,\"tool\":\"t\",\"args\":\"{}\"}";
    }

    private MemoryEntry remembered(Person who, String scope, Long project) { return remembered(who, scope, project, null); }

    private MemoryEntry remembered(Person who, String scope, Long project, String conversation) {
        Map<String, Object> values = new HashMap<>(Map.of("userId", who.id, "scope", scope));
        if (project != null) values.put("projectId", project);
        if (conversation != null) values.put("conversationId", conversation);
        MemoryEntry entry = save(blank(MemoryEntry.class), values);
        dev.langchain4j.data.segment.TextSegment text = dev.langchain4j.data.segment.TextSegment.from("synthetic");
        text.metadata().put("memoryId", entry.getId().toString()).put("scope", scope);
        vectors.add(dev.langchain4j.data.embedding.Embedding.from(direction()), text);
        return entry;
    }

    /** As long as the vectors the product stores, which PostgreSQL checks. */
    private static float[] direction() {
        float[] v = new float[1536];
        v[0] = 1;
        return v;
    }

    private boolean indexed(MemoryEntry entry) {
        return vectors.search(dev.langchain4j.store.embedding.EmbeddingSearchRequest.builder().maxResults(1)
                .queryEmbedding(dev.langchain4j.data.embedding.Embedding.from(direction()))
                .filter(dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey("memoryId").isEqualTo(entry.getId().toString()))
                .build()).matches().size() == 1;
    }

    private static Object field(Object entity, String name) { return ReflectionTestUtils.getField(entity, name); }

    private Object status(Object entity) { return field(stored(entity), "status"); }

    /** A question and its answer, and one of everything kept beside a conversation. */
    private void hiddenConversation(Person who, Long project, String scope, List<Object> all) {
        String id = UUID.randomUUID().toString();
        for (String role : List.of("USER", "ASSISTANT")) {
            Map<String, Object> values = new HashMap<>(Map.of("projectId", project, "userId", who.id, "role", role, "conversationId", id));
            values.put("conversationScope", scope);
            Object message = save(blank(ProjectAiMessage.class), values);
            all.add(message);
            all.add(save(blank(ProjectAiMessageAttachment.class), Map.of("messageId", id(message))));
        }
        all.add(save(blank(ConversationSummary.class), Map.of("conversationId", id, "projectId", project, "userId", who.id)));
        all.add(save(blank(ConversationFileChange.class), Map.of("conversationId", id, "projectId", project)));
        all.add(save(blank(AgentTodoList.class), Map.of("conversationId", id)));
        all.add(save(blank(AgentRunRecord.class), Map.of("conversationId", id, "projectId", project, "userId", who.id, "status", "FINISHED")));
        all.add(save(blank(AgentInboxItem.class), Map.of("conversationId", id, "projectId", project, "userId", who.id, "state", "applied")));
        all.add(save(blank(MemoryEntry.class), Map.of("conversationId", id, "projectId", project, "userId", who.id, "scope", "conversation")));
    }

    private Object stored(Object entity) { return em.find(entity.getClass(), id(entity)); }

    private LawFirmCommitteeAppointment fresh(Object entity) { return (LawFirmCommitteeAppointment) stored(entity); }

    private Object hours(Person who, Map<String, Object> more) {
        Map<String, Object> values = new HashMap<>(Map.of("userId", who.id));
        values.putAll(more);
        return save(blank(LawFirmTimeEntry.class), values);
    }

    /** With its owner as member and one of everything a conversation holds. */
    private String conversation(Person owner, Map<String, Object> more) {
        Map<String, Object> values = new HashMap<>(Map.of("id", UUID.randomUUID().toString(), "ownerId", owner.id));
        values.putAll(more);
        String id = save(blank(ImConversation.class), values).getId();
        save(blank(ImMember.class), Map.of("conversationId", id, "userId", owner.id));
        ImMessage message = save(blank(ImMessage.class), Map.of("conversationId", id, "senderId", owner.id));
        save(blank(ImAttachment.class), Map.of("conversationId", id, "uploadedBy", owner.id, "content", new byte[]{1}));
        save(blank(ImAgentTurn.class), Map.of("sourceMessageId", message.getId(), "conversationId", id, "requestedBy", owner.id, "status", "DONE"));
        return id;
    }

    private long parts(Class<?> type, String conversation) {
        return em.createQuery("select count(x) from " + type.getSimpleName() + " x where x.conversationId = :c", Long.class)
                .setParameter("c", conversation).getSingleResult();
    }

    private static List<Class<?>> personalTables() {
        return DeletionPolicyRegistry.load().policies().stream()
                .filter(t -> "DELETE_PERSONAL".equals(t.personalAction()) && "DELETE_PERSONAL".equals(t.sharedAction()))
                .<Class<?>>map(t -> org.springframework.util.ClassUtils.resolveClassName(t.entity(), null)).toList();
    }

    private Object row(Class<?> type, String field, Person who) {
        return save((Object) blank(type), Map.of(field, "accountScope".equals(field) ? "cloud:" + who.id : who.id));
    }

    private long count(Class<?> type, String field, Person who) {
        return em.createQuery("select count(x) from " + type.getSimpleName() + " x where x." + field + " = :v", Long.class)
                .setParameter("v", "accountScope".equals(field) ? "cloud:" + who.id : who.id).getSingleResult();
    }

    private Object clip(Person p, String path) {
        return save(blank(ClipboardItem.class), Map.of("userId", p.id, "type", "IMAGE", "meta", "{\"path\":\"" + path + "\"}"));
    }

    private Path removal(Person p, Long project, String state, Map<String, Object> more) throws IOException {
        String key = "projects/" + project + "/.mobile-moves/" + UUID.randomUUID() + ".pending";
        Map<String, Object> values = new HashMap<>(Map.of("accountScope", "cloud:" + p.id, "projectId", project, "quarantinePath", key, "state", state));
        values.putAll(more);
        save(blank(MobileCaptureRemoval.class), values);
        return write(root.resolve(key));
    }

    private void later() { executor.run(Instant.now().plus(Duration.ofMinutes(11))); }

    /** The cleanup row has been watched for its ten minutes and nothing is left. */
    private void cleanedUp(Long project) {
        jdbc.update("update project_cleanup set created_at = ? where project_id = ?", LocalDateTime.now().minusMinutes(11), project);
        cleanups.sweep();
        assertEquals(0, jdbc.queryForObject("select count(*) from project_cleanup where project_id = ?", Integer.class, project));
    }

    private Path file(Long project, String name) throws IOException {
        String key = "projects/" + project + "/" + name;
        save(blank(ProjectFile.class), Map.of("projectId", project, "name", name, "isFolder", false, "filePath", key));
        return write(root.resolve(key));
    }

    private static Path write(Path file) throws IOException { return write(file, "synthetic"); }

    private static Path write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        return Files.writeString(file, text);
    }

    private static String sha(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private String outcome(Person p, Long project) throws IOException {
        for (JsonNode n : new ObjectMapper().readTree(only(p).getCheckpointJson()).path("projects"))
            if (n.path("id").asLong() == project) return n.path("outcome").asText();
        return null;
    }

    private record Person(Long id, String account) {}

    private Person person() { return person(true); }

    private Person person(boolean bound) {
        long n = SEQ.incrementAndGet();
        User u = new User();
        u.setUsername("closure-" + n);
        u.setPassword("synthetic");
        u.setDisplayName("synthetic " + n);
        u.setCreatedAt(LocalDateTime.now().minusDays(1));
        Long id = users.saveAndFlush(u).getId();
        String account = "acc-" + n;
        if (bound) {
            AccountBinding b = new AccountBinding();
            b.setExternalAccountId(account);
            b.setUserId(id);
            b.setCreatedAt(LocalDateTime.now());
            bindings.saveAndFlush(b);
        }
        return new Person(id, account);
    }

    private Long project(Long owner, String type) {
        Project p = new Project();
        p.setName("synthetic matter");
        p.setProjectType(type);
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(owner);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(LocalDateTime.now());
        return projects.saveAndFlush(p).getId();
    }

    private void member(Long project, Long user, String role) {
        ProjectMember m = new ProjectMember();
        m.setProjectId(project);
        m.setUserId(user);
        m.setRole(role);
        members.saveAndFlush(m);
    }

    private List<AccountDeletionJob> of(Person p) {
        return jobs.findAll().stream().filter(j -> p.id.equals(j.getUserId())).toList();
    }

    private AccountDeletionJob only(Person p) {
        List<AccountDeletionJob> rows = of(p);
        assertEquals(1, rows.size(), "one register row per closed account");
        return rows.get(0);
    }

    private static Object id(Object entity) { return ReflectionTestUtils.getField(entity, entity instanceof ImAgentTurn ? "sourceMessageId" : "id"); }

    private <T> T save(T entity, Map<String, Object> values) {
        values.forEach((k, v) -> ReflectionTestUtils.setField(entity, k, v));
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> em.persist(entity));
        return entity;
    }

    /** An entity with every required column filled with something harmless. */
    private static <T> T blank(Class<T> type) {
        try {
            var constructor = type.getDeclaredConstructor();
            constructor.setAccessible(true);
            T entity = constructor.newInstance();
            for (Field f : type.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                Column c = f.getAnnotation(Column.class);
                boolean ownId = f.isAnnotationPresent(Id.class) && !f.isAnnotationPresent(GeneratedValue.class);
                if (!ownId && (c == null || c.nullable() || f.isAnnotationPresent(Id.class))) continue;
                f.setAccessible(true);
                if (f.get(entity) != null) continue;
                Class<?> t = f.getType();
                f.set(entity, t == String.class ? word(c == null ? 255 : c.length()) : t == Long.class ? (Object) SEQ.incrementAndGet()
                        : t == Integer.class ? (Object) 0 : t == Boolean.class ? (Object) false : t == Instant.class ? Instant.now()
                        : t == LocalDateTime.class ? LocalDateTime.now() : t == LocalDate.class ? LocalDate.now()
                        : t == java.math.BigDecimal.class ? java.math.BigDecimal.ZERO : t.isEnum() ? t.getEnumConstants()[0] : null);
            }
            return entity;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
