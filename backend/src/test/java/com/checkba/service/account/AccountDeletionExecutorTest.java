// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.model.entity.*;
import com.checkba.model.entity.lawfirm.*;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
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
import static org.mockito.Mockito.when;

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
    @Autowired EntityManager em;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.checkba.service.SystemSettingService settings;
    @Autowired PlatformTransactionManager transactionManager;
    @MockBean MobileBillingClient website;
    @MockBean LawFirmAuthority firms;

    @TempDir static Path root;

    @DynamicPropertySource
    static void ownStorage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
    }

    @BeforeEach
    void setUp() {
        when(website.signInChanges(anyLong())).thenReturn(new SignInChanges(List.of(), 0));
        when(website.deleteAccount(anyString())).thenReturn(new DeleteAccountResult(true, null, null));
        when(firms.firmOf(any())).thenReturn(NO_FIRM);
    }

    @AfterEach
    void on() { properties.setExecutionEnabled(true); }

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

    // ---------- fixtures ----------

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

    private static Object id(Object entity) { return ReflectionTestUtils.getField(entity, "id"); }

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
                f.set(entity, t == String.class ? "s" + SEQ.incrementAndGet() : t == Long.class ? (Object) SEQ.incrementAndGet()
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
