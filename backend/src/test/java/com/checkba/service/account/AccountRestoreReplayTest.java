// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.ProjectCleanupService;
import com.checkba.service.lawfirm.LawFirmAuthority;
import com.checkba.service.lawfirm.LawFirmAuthority.FirmLookup;
import com.checkba.service.lawfirm.LawFirmAuthority.FirmStanding;
import com.checkba.service.mobile.MobileBillingClient;
import com.checkba.service.mobile.MobileBillingClient.DeleteAccountResult;
import com.checkba.service.mobile.MobileBillingClient.SignInChanges;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterAll;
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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

/** An old copy of the database and the files is really put back here, then closures are carried out again (dev-board#2715). */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:restore-replay;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000",
        "security.local-mode=false", "security.admin.allow-all-users=false", "security.awdk-login-enabled=true",
        "security.platform-key-secret=synthetic-test-value", "account.deletion.execution-enabled=true",
        "awd.storage.quarantine.enabled=true"
})
@ActiveProfiles("desktop")
public class AccountRestoreReplayTest {
    private static final AtomicLong SEQ = new AtomicLong();
    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired AccountDeletionService deletion;
    @Autowired AccountDeletionExecutor executor;
    @Autowired AccountDeletionExecutionProperties properties;
    @Autowired AccountClosureLedger ledger;
    @Autowired AccountRestoreReplay replay;
    @Autowired AccountClosureRetention retention;
    @Autowired AccountClosureRegister register;
    @Autowired ProjectHandoverService handover;
    @Autowired ProjectCleanupService cleanups;
    @Autowired AccountDeletionJobRepository jobs;
    @Autowired UserRepository users;
    @Autowired AccountBindingRepository bindings;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository members;
    @Autowired EntityManager em;
    @Autowired JdbcTemplate jdbc;
    @MockBean MobileBillingClient website;
    @MockBean LawFirmAuthority firms;
    @MockBean com.checkba.service.meeting.MeetingOssClient meetingUploads;

    @TempDir static Path root;
    @TempDir Path outside;
    private Path file, backups;

    @DynamicPropertySource
    static void ownStorage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
    }

    @BeforeEach
    void setUp() {
        when(website.signInChanges(anyLong())).thenReturn(new SignInChanges(List.of(), 0));
        when(website.deleteAccount(anyString())).thenReturn(new DeleteAccountResult(true, null, null));
        when(firms.firmOf(any())).thenReturn(new FirmLookup(FirmStanding.CONFIRMED_NO_FIRM, null));
        for (String table : List.of("account_deletion_job", "project_cleanup", "project_member", "project_file", "project"))
            jdbc.update("delete from " + table);
        // Another server start would not remember the projects of the test before by their numbers.
        for (String table : List.of("project", "app_users"))
            jdbc.execute("alter table " + table + " alter column id restart with " + SEQ.incrementAndGet() * 1000);
        org.springframework.test.util.ReflectionTestUtils.setField(replay, "applied", false);
        file = outside.resolve("closures.jsonl");
        backups = outside.resolve("backups.json");
        properties.setLedgerFile(file.toString());
        properties.setBackupList(backups.toString());
        properties.setExecutionEnabled(true);
    }

    @AfterEach
    void off() { properties.setLedgerFile(""); }

    /** The PostgreSQL tests share one database, and a server whose register lacks these closures would not start. */
    @AfterAll
    static void leaveNoClosures(@Autowired JdbcTemplate jdbc) { jdbc.update("delete from account_deletion_job"); }

    // ---------- the register outside the database ----------

    @Test
    void aClosureIsWrittenOutsideTheDatabaseOnceAndWithoutAnyNames() throws IOException {
        Person p = person();
        project(p.id);
        deletion.deleteAccount(p.id, List.of());
        ledger.sync();
        String written = Files.readString(file);
        assertTrue(written.contains(only(p).getId()));
        assertFalse(written.contains("synthetic"), "no names, titles or content");
        ledger.sync();
        assertEquals(written, Files.readString(file), "nothing changed, nothing written");
    }

    @Test
    void nothingIsRemovedUntilTheClosureIsWrittenOutsideTheDatabase() throws IOException {
        Person p = person();
        Long project = project(p.id);
        deletion.deleteAccount(p.id, List.of(project));
        properties.setLedgerFile("");
        later();
        assertTrue(projects.existsById(project), "no register file is set up");
        Files.createDirectories(outside.resolve("folder"));
        properties.setLedgerFile(outside.resolve("folder").toString());
        later();
        assertTrue(projects.existsById(project), "it can't be written");
        properties.setLedgerFile(file.toString());
        later();
        assertFalse(projects.existsById(project));
    }

    @Test
    void aLineCutOffByACrashIsWrittenAgainAndADamagedOneStopsEverything() throws IOException {
        Person p = person();
        deletion.deleteAccount(p.id, List.of());
        ledger.sync();
        String whole = Files.readString(file);
        Files.writeString(file, whole.substring(0, whole.length() - 9));
        ledger.requireComplete();
        ledger.sync();
        assertEquals(whole, Files.readString(file));

        Files.writeString(file, "{\"kind\":\n", StandardOpenOption.APPEND);
        assertThrows(IllegalStateException.class, ledger::sync);
        assertThrows(IllegalStateException.class, ledger::requireComplete);
    }

    @Test
    void theFileOfAnotherSiteIsRefused() throws IOException {
        Person p = person();
        deletion.deleteAccount(p.id, List.of());
        ledger.sync();
        Files.writeString(file, Files.readString(file).replaceFirst("\"site\":\"[^\"]*\"", "\"site\":\"elsewhere\""));
        assertThrows(IllegalStateException.class, ledger::requireComplete);
        assertThrows(IllegalStateException.class, ledger::sync);
    }

    // ---------- opening ----------

    @Test
    void anOldCopyOfTheDatabaseIsNotOpened() throws Exception {
        Person p = person();
        ledger.requireComplete();
        Path copy = snapshot();
        deletion.deleteAccount(p.id, List.of());
        ledger.sync();
        ledger.requireComplete();
        restore(copy);
        assertThrows(IllegalStateException.class, ledger::requireComplete, "the closed account is back");
    }

    @Test
    void aCopyFromBetweenTheClosureAndTheDeletionIsNotOpenedEither() throws Exception {
        Person p = person();
        deletion.deleteAccount(p.id, List.of());
        Path copy = snapshot();
        later();
        ledger.sync();
        ledger.requireComplete();
        restore(copy);
        assertThrows(IllegalStateException.class, ledger::requireComplete);
    }

    @Test
    void aDatabaseThatHasDeletedForSomeoneIsNotOpenedWithoutTheFile() throws IOException {
        Person p = person();
        deletion.deleteAccount(p.id, List.of());
        later();
        ledger.requireComplete();
        Files.delete(file);
        assertThrows(IllegalStateException.class, ledger::requireComplete);
    }

    @Test
    void anOldOwnerComingBackIsNotOpened() throws Exception {
        Person p = person(), colleague = person();
        Long shared = project(p.id);
        member(shared, colleague.id);
        deletion.deleteAccount(p.id, List.of());
        ledger.sync();
        Path copy = snapshot();
        handover.claim(shared, colleague.id, revision(shared));
        ledger.sync();
        restore(copy);
        assertThrows(IllegalStateException.class, ledger::requireComplete);
    }

    // ---------- carrying closures out again ----------

    @Test
    void everythingDoneSinceTheCopyIsDoneAgainBeforeOpening() throws Exception {
        Person p = person(), colleague = person(), bystander = person();
        Long own = project(p.id), shared = project(p.id), other = project(bystander.id);
        member(shared, colleague.id);
        Path ownFile = file(own), sharedFile = file(shared), otherFile = file(other);
        Path copy = snapshot();

        deletion.deleteAccount(p.id, List.of(own));
        later();
        cleanedUp(own);
        later();
        handover.claim(shared, colleague.id, revision(shared));
        ledger.sync();
        AccountDeletionJob before = only(p);
        long owners = revision(shared);

        restore(copy);
        write(ownFile);
        assertTrue(users.existsById(p.id) && projects.existsById(own));

        assertFalse(round(), "late writes may still land for ten minutes");
        assertThrows(IllegalStateException.class, ledger::requireComplete, "not finished, so not opened");
        cleanedUp(own);
        assertTrue(round());
        ledger.requireComplete();

        assertFalse(users.existsById(p.id));
        assertFalse(projects.existsById(own));
        assertFalse(Files.exists(ownFile));
        assertTrue(users.existsById(bystander.id) && projects.existsById(other) && Files.exists(otherFile));
        Project claimed = projects.findById(shared).orElseThrow();
        assertEquals(colleague.id, claimed.getUserId());
        assertEquals(Project.OWNER_ACTIVE, claimed.getOwnerState());
        assertEquals(owners, claimed.getOwnerRevision());
        assertEquals("ADMIN", members.findByProjectIdAndUserId(shared, colleague.id).orElseThrow().getRole());
        assertTrue(Files.exists(sharedFile));
        AccountDeletionJob after = only(p);
        assertEquals(before.getId(), after.getId());
        assertEquals("ONLINE_DONE", after.getStatus());
        assertEquals(before.getRequestedAt().truncatedTo(ChronoUnit.MILLIS), after.getRequestedAt().truncatedTo(ChronoUnit.MILLIS));
        assertEquals(before.getClosedAt().truncatedTo(ChronoUnit.MILLIS), after.getClosedAt().truncatedTo(ChronoUnit.MILLIS), "periods never start over");
        assertTrue(replay.report().path("complete").asBoolean());
        assertFalse(replay.report().toString().contains("synthetic"));
    }

    @Test
    void aClosureTheWebsiteHadAgreedToIsFinishedToo() throws Exception {
        Person p = person();
        Path copy = snapshot();
        register.accept(register.prepare(p.id, p.account, List.of()));
        ledger.sync();
        restore(copy);
        round();
        assertFalse(users.existsById(p.id));
        assertEquals(1, of(p).size());
    }

    @Test
    void anAccountNumberNowUsedBySomeoneElseIsLeftAloneAndNothingOpens() throws Exception {
        Person p = person();
        Path copy = snapshot();
        deletion.deleteAccount(p.id, List.of());
        later();
        restore(copy);
        jdbc.update("update app_users set created_at = ? where id = ?", LocalDateTime.now().plusHours(1), p.id);
        Long project = project(p.id);
        assertFalse(round());
        assertFalse(round());
        assertTrue(users.existsById(p.id) && projects.existsById(project));
        assertEquals(1, replay.report().path("problems").size());
        assertThrows(IllegalStateException.class, ledger::requireComplete);
    }

    @Test
    void numbersOfClosedAccountsAndTheirProjectsAreNotGivenOutAgain() throws Exception {
        Path copy = snapshot();
        Person p = person();
        Long project = project(p.id);
        deletion.deleteAccount(p.id, List.of(project));
        later();
        restore(copy);
        round();
        assertTrue(person().id > p.id);
        assertTrue(project(person().id) > project);
    }

    @Test
    void aProjectTheRegisterDoesNotNameWaitsForAPerson() throws Exception {
        Person p = person();
        Long forgotten = project(p.id);
        Path copy = snapshot();
        jdbc.update("delete from project where id = ?", forgotten);
        deletion.deleteAccount(p.id, List.of());
        ledger.sync();
        restore(copy);
        assertTrue(round(), "what waits for a person is closed to everyone, so it doesn't hold up the others");
        assertEquals(Project.OWNER_UNVERIFIED, projects.findById(forgotten).orElseThrow().getOwnerState());
        assertEquals("NEEDS_REVIEW", only(p).getStatus());
    }

    @Test
    void aNewOwnerWhoIsNotInTheCopyLeavesTheProjectWithoutOne() throws Exception {
        Person p = person();
        Long shared = project(p.id);
        Person early = person();
        member(shared, early.id);
        Path copy = snapshot();
        Person late = person();
        member(shared, late.id);
        jdbc.update("update project_member set role = 'ADMIN' where project_id = ? and user_id = ?", shared, late.id);
        deletion.deleteAccount(p.id, List.of());
        handover.claim(shared, late.id, revision(shared));
        ledger.sync();
        long before = revision(shared);
        restore(copy);
        assertTrue(round());
        Project project = projects.findById(shared).orElseThrow();
        assertEquals(Project.OWNER_UNVERIFIED, project.getOwnerState());
        assertTrue(project.getOwnerRevision() > before);
        assertTrue(replay.report().path("ownerless").toString().contains(shared.toString()));
        ledger.requireComplete();
    }

    @Test
    void anInterruptedReplayStartsOverAndStillKeepsTheServerClosed() throws Exception {
        Person p = person();
        Long own = project(p.id);
        Path copy = snapshot();
        deletion.deleteAccount(p.id, List.of(own));
        later();
        cleanedUp(own);
        later();
        ledger.sync();
        restore(copy);
        assertFalse(round());
        org.springframework.test.util.ReflectionTestUtils.setField(replay, "applied", false); // as after a restart
        assertFalse(round());
        cleanedUp(own);
        assertTrue(round());
        assertFalse(projects.existsById(own));
        assertEquals("ONLINE_DONE", only(p).getStatus());
    }

    @Test
    void whatHadBeenRemovedIsNotLeftInPlaceBecauseTheSwitchIsOff() throws Exception {
        Person p = person();
        Path copy = snapshot();
        deletion.deleteAccount(p.id, List.of());
        later();
        ledger.sync();
        restore(copy);
        properties.setExecutionEnabled(false);
        assertFalse(round());
        assertTrue(replay.report().path("problems").toString().contains("execution-enabled"));
        org.springframework.test.util.ReflectionTestUtils.setField(replay, "applied", false);
        assertFalse(round(), "also after a restart");
        properties.setExecutionEnabled(true);
        assertTrue(round());
    }

    @Test
    void filesFromAnOlderCopyThanTheRowsKeepTheServerClosed() throws Exception {
        Person p = person();
        Long own = project(p.id);
        Path ownFile = file(own);
        deletion.deleteAccount(p.id, List.of(own));
        later();
        cleanedUp(own);
        later();
        ledger.sync();
        write(ownFile);
        assertFalse(round());
        assertTrue(replay.report().path("problems").toString().contains("projects/" + own));
        Files.delete(ownFile);
        assertTrue(round());
    }

    // ---------- when the backups are gone ----------

    @Test
    void theRegisterStaysUntilThirtyDaysAfterTheLastBackup() throws IOException {
        Person p = person();
        deletion.deleteAccount(p.id, List.of());
        later();
        Instant now = Instant.now(), last = now.plus(Duration.ofDays(28)).truncatedTo(ChronoUnit.SECONDS);
        assertEquals("ONLINE_DONE", only(p).getStatus());

        retention.run(now);
        assertNull(only(p).getLastCoveredBackupExpiresAt(), "no list yet");
        list(now.plusSeconds(1), true, "2026-01-01T00:00:00Z", last.toString(), "2026-01-02T00:00:00Z", now.plusSeconds(99).toString());
        retention.run(now.plusSeconds(2));
        assertEquals(last, only(p).getLastCoveredBackupExpiresAt());
        assertEquals(last.plus(Duration.ofDays(30)), only(p).getIdentityRemovalDueAt());
        assertEquals("ONLINE_DONE", only(p).getStatus());

        list(now.plusSeconds(3), true, "2026-01-01T00:00:00Z", last.toString(), "2026-01-03T00:00:00Z", null);
        retention.run(now.plusSeconds(4));
        assertNull(only(p).getLastCoveredBackupExpiresAt(), "one backup without an end date");
        assertNull(only(p).getIdentityRemovalDueAt());

        list(now.plusSeconds(5), true, "2026-01-01T00:00:00Z", last.toString());
        retention.run(now.plusSeconds(6));
        assertEquals(last, only(p).getLastCoveredBackupExpiresAt());

        Instant past = last.plus(Duration.ofDays(1)), due = last.plus(Duration.ofDays(30));
        retention.run(past);
        assertEquals("ONLINE_DONE", only(p).getStatus(), "the list is too old to go by");
        list(past, true);
        retention.run(past);
        assertEquals("COMPLETED", only(p).getStatus());
        list(due.minusSeconds(60), true);
        retention.run(due.minusSeconds(60));
        assertEquals(1, of(p).size());

        ledger.sync();
        String job = only(p).getId();
        assertTrue(Files.readString(file).contains(job));
        list(due, true);
        retention.run(due);
        assertEquals(0, of(p).size());
        String left = Files.readString(file);
        assertFalse(left.contains(job) || left.contains(p.account), "who it was is gone from the file as well");
        assertTrue(left.contains("\"expired\":1"));
        ledger.sync();
        ledger.requireComplete();
    }

    @Test
    void aListThatIsNotCompleteDecidesNothing() throws IOException {
        Person p = person();
        deletion.deleteAccount(p.id, List.of());
        later();
        Instant now = Instant.now().plusSeconds(1);
        list(now, false, "2026-01-01T00:00:00Z", now.plusSeconds(60).toString());
        retention.run(now);
        assertNull(only(p).getLastCoveredBackupExpiresAt());
        list(now.minus(Duration.ofDays(3)), true);
        retention.run(now);
        assertNull(only(p).getLastCoveredBackupExpiresAt(), "made before the data was gone");
        Files.writeString(backups, "not a list");
        retention.run(now);
        assertNull(only(p).getLastCoveredBackupExpiresAt());
    }

    // ---------- fixtures ----------

    /** taken, expires, taken, expires… */
    private void list(Instant at, boolean complete, String... times) throws IOException {
        var out = JSON.createObjectNode().put("listedAt", at.toString()).put("complete", complete);
        var all = out.putArray("backups");
        for (int i = 0; i < times.length; i += 2) all.addObject().put("name", "synthetic-" + i).put("takenAt", times[i]).put("expiresAt", times[i + 1]);
        Files.writeString(backups, out.toString());
    }

    protected Path snapshot() throws Exception {
        Path copy = outside.resolve("copy-" + SEQ.incrementAndGet() + ".sql");
        jdbc.query("script drop to '" + copy + "'", row -> { });
        return copy;
    }

    protected void restore(Path copy) throws Exception { jdbc.execute("runscript from '" + copy + "'"); }

    private boolean round() { return replay.round(Instant.now().plus(Duration.ofMinutes(11))); }
    private void later() { executor.run(Instant.now().plus(Duration.ofMinutes(11))); }

    /** As if the ten minutes in which late writes may still land had passed. */
    private void cleanedUp(Long project) {
        jdbc.update("update project_cleanup set created_at = ? where project_id = ?", LocalDateTime.now().minusMinutes(11), project);
        cleanups.sweep();
    }

    private Path file(Long project) throws IOException {
        String key = "projects/" + project + "/a.docx";
        ProjectFile f = new ProjectFile();
        f.setProjectId(project);
        f.setUserId(projects.findById(project).orElseThrow().getUserId());
        f.setName("a.docx");
        f.setIsFolder(false);
        f.setSortOrder(0);
        f.setFilePath(key);
        f.setCreatedAt(LocalDateTime.now());
        f.setUpdatedAt(LocalDateTime.now());
        files.saveAndFlush(f);
        return write(root.resolve(key));
    }

    @Autowired ProjectFileRepository files;

    private static Path write(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        return Files.writeString(file, "synthetic");
    }

    private record Person(Long id, String account) {}

    private Person person() {
        long n = SEQ.incrementAndGet();
        User u = new User();
        u.setUsername("restore-" + n);
        u.setPassword("synthetic");
        u.setDisplayName("synthetic " + n);
        u.setCreatedAt(LocalDateTime.now().minusDays(1));
        Long id = users.saveAndFlush(u).getId();
        AccountBinding b = new AccountBinding();
        b.setExternalAccountId("restore-acc-" + n);
        b.setUserId(id);
        b.setCreatedAt(LocalDateTime.now());
        bindings.saveAndFlush(b);
        return new Person(id, b.getExternalAccountId());
    }

    private Long project(Long owner) {
        Project p = new Project();
        p.setName("synthetic matter");
        p.setProjectType("CASE");
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(owner);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(LocalDateTime.now());
        return projects.saveAndFlush(p).getId();
    }

    private void member(Long project, Long user) {
        ProjectMember m = new ProjectMember();
        m.setProjectId(project);
        m.setUserId(user);
        m.setRole("PARTICIPANT");
        members.saveAndFlush(m);
    }

    private long revision(Long project) {
        Long revision = projects.findById(project).orElseThrow().getOwnerRevision();
        return revision == null ? 0 : revision;
    }

    private List<AccountDeletionJob> of(Person p) { return jobs.findAll().stream().filter(j -> p.id.equals(j.getUserId())).toList(); }

    private AccountDeletionJob only(Person p) {
        assertEquals(1, of(p).size(), "one register row per closed account");
        return of(p).get(0);
    }
}
