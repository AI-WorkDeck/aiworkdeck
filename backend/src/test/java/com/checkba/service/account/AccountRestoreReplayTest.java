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
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.TimeZone;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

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

    @Autowired ScheduledAnnotationBeanPostProcessor scheduled;
    @Autowired AccountDeletionService deletion;
    @Autowired AccountDeletionExecutor executor;
    @Autowired AccountDeletionExecutionProperties properties;
    @Autowired AccountClosureLedger ledger;
    @Autowired AccountRestoreReplay replay;
    @Autowired AccountClosureRetention retention;
    @Autowired AccountClosureRegister register;
    @Autowired ProjectHandoverService handover;
    @Autowired SignInChangeService notices;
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
    /** The real one runs whatever is queued in the database the PostgreSQL tests share, also after this class is done. */
    @MockBean com.checkba.service.dd.DdAiService ddJobs;

    @TempDir static Path root;
    @TempDir Path outside;
    private Path file, backups;

    @DynamicPropertySource
    static void ownStorage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
    }

    @BeforeEach
    void setUp() throws Exception {
        // The tests cut the register short and look at it. A scheduled job that fires meanwhile writes the missing
        // line back (dev-board#3128), so the jobs that write to it are cancelled; the tests call what they need.
        for (Object job : List.of(ledger, deletion, executor, notices, retention)) scheduled.postProcessBeforeDestruction(job, "");
        // This home outlives a test and a run, and the numbers start over: folders left there would be taken for older ones.
        Path plugins = com.checkba.brand.BrandConfig.get().dataDir().resolve("plugin-data");
        assertTrue(plugins.toString().contains("test-home"), plugins.toString());
        org.springframework.util.FileSystemUtils.deleteRecursively(plugins);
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

    /** The database is older than the file then, so what was cut off can be the only word of a closure (review of #2912). */
    @Test
    void afterARestoreALineCutOffStopsEverythingAndStaysAsItIs() throws Exception {
        Person first = person(), second = person();
        Path copy = snapshot();
        deletion.deleteAccount(first.id, List.of());
        ledger.sync();
        deletion.deleteAccount(second.id, List.of());
        ledger.sync();
        String whole = Files.readString(file), cut = whole.substring(0, whole.length() - 12);
        assertTrue(cut.substring(cut.lastIndexOf('\n') + 1).contains(only(second).getId()));
        restore(copy);
        Files.writeString(file, cut);
        String why = assertThrows(IllegalStateException.class, this::round).getMessage();
        assertTrue(why.contains(file.toString()) && why.contains("complete copy"), why);
        assertFalse(why.contains(second.account), why);
        assertEquals(cut, Files.readString(file));
        assertTrue(users.existsById(first.id), "nothing is carried out from such a file");

        org.springframework.test.util.ReflectionTestUtils.setField(ledger, "isolated", true);
        try {
            assertThrows(IllegalStateException.class, ledger::afterSingletonsInstantiated, "the server doesn't start");
            assertThrows(IllegalStateException.class, ledger::sync);
            assertEquals(cut, Files.readString(file));
            Files.writeString(file, whole);
            ledger.afterSingletonsInstantiated();
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(ledger, "isolated", false);
        }
        assertTrue(round());
        assertFalse(users.existsById(second.id));
    }

    @Test
    void aLineCutOffIsDroppedOnlyWhenThisDatabaseWillWriteItAgain() throws Exception {
        Person first = person(), second = person();
        deletion.deleteAccount(first.id, List.of());
        ledger.sync();
        Path copy = snapshot();
        deletion.deleteAccount(second.id, List.of());
        ledger.sync();
        String closed = Files.readString(file);
        String last = closed.substring(closed.lastIndexOf('\n', closed.length() - 2) + 1), known = closed.substring(0, closed.length() - last.length());
        assertTrue(last.contains(only(second).getId()));
        for (int bytes : new int[]{1, 30, last.length() - 1}) {
            String cut = known + last.substring(0, bytes);
            Files.writeString(file, cut);
            ledger.requireComplete();
            assertEquals(cut, Files.readString(file), "starting doesn't write");
            ledger.sync();
            assertEquals(closed, Files.readString(file), "and all of it is there again");
        }
        // The same half line, but a database from before it: nothing here would write it again.
        String id = only(second).getId();
        known = known.lines().filter(line -> !line.contains(id)).collect(java.util.stream.Collectors.joining("\n", "", "\n"));
        String cut = known + last.substring(0, last.length() - 12);
        Files.writeString(file, cut);
        restore(copy);
        String why = assertThrows(IllegalStateException.class, ledger::requireComplete).getMessage();
        assertTrue(why.contains(file.toString()), why);
        assertThrows(IllegalStateException.class, ledger::sync);
        assertThrows(IllegalStateException.class, () -> ledger.begin(only(first).getId()));
        assertEquals(cut, Files.readString(file));
    }

    @Test
    void aChangeOfOwnerCutOffIsWrittenAgainToo() throws Exception {
        Person owner = person(), other = person();
        Long matter = project(owner.id);
        member(matter, other.id);
        Person closing = person();
        deletion.deleteAccount(closing.id, List.of());
        ledger.sync();
        Path copy = snapshot();
        String known = Files.readString(file);
        var invitation = handover.invite(matter, owner.id, other.id, revision(matter));
        handover.accept(matter, invitation.id(), other.id, revision(matter));
        ledger.sync();
        String changed = Files.readString(file);
        assertTrue(changed.substring(known.length()).startsWith("{\"kind\":\"owner\""));
        String cut = changed.substring(0, changed.length() - 12);
        Files.writeString(file, cut);
        ledger.requireComplete();
        ledger.sync();
        assertEquals(changed, Files.readString(file));

        Files.writeString(file, cut);
        restore(copy);
        assertThrows(IllegalStateException.class, ledger::requireComplete);
        assertEquals(cut, Files.readString(file));
    }

    /** Were it left for the timer, the next change could come first and nothing would match the half line any more. */
    @Test
    void aLineCutOffIsWrittenAgainBeforeAnythingElseHappens() throws IOException {
        Person owner = person(), other = person();
        Long matter = project(owner.id);
        member(matter, other.id);
        var invitation = handover.invite(matter, owner.id, other.id, revision(matter));
        handover.accept(matter, invitation.id(), other.id, revision(matter));
        ledger.sync();
        String whole = Files.readString(file);
        Files.writeString(file, whole.substring(0, whole.length() - 12));
        ledger.afterSingletonsInstantiated();
        assertEquals(whole, Files.readString(file));
    }

    /** That line is written before the database says so; nothing was removed yet. */
    @Test
    void theStartOfARemovalCutOffIsWrittenAgainToo() throws IOException {
        Person p = person();
        deletion.deleteAccount(p.id, List.of());
        ledger.sync();
        String registered = Files.readString(file);
        ledger.begin(only(p).getId());
        String begun = Files.readString(file);
        Files.writeString(file, begun.substring(0, begun.length() - 12));
        ledger.requireComplete();
        ledger.begin(only(p).getId());
        assertEquals(begun, Files.readString(file));
        assertTrue(begun.startsWith(registered));
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void droppingALineCutOffIsLoggedWithoutAnythingPersonal(CapturedOutput output) throws IOException {
        Person p = person();
        deletion.deleteAccount(p.id, List.of());
        ledger.sync();
        String whole = Files.readString(file), id = only(p).getId();
        Files.writeString(file, whole.substring(0, whole.length() - 9));
        int from = output.getAll().length();
        ledger.requireComplete();
        String logged = output.getAll().substring(from);
        assertTrue(logged.contains("WARN") && logged.contains(file.toString()), logged);
        for (String part : List.of(p.account, id, "\"kind\"")) assertFalse(logged.contains(part), logged);
    }

    /** Within the minute the timer takes, a broken server would lose what was already deleted. */
    @Test
    void aClosureAndANewOwnerAreWrittenDownRightAway() throws IOException {
        Person p = person();
        deletion.deleteAccount(p.id, List.of());
        assertTrue(Files.exists(file) && Files.readString(file).contains(only(p).getId()));

        Person owner = person(), other = person();
        Long matter = project(owner.id);
        member(matter, other.id);
        var invitation = handover.invite(matter, owner.id, other.id, revision(matter));
        handover.accept(matter, invitation.id(), other.id, revision(matter));
        assertTrue(Files.readString(file).contains("\"kind\":\"owner\",\"project\":" + matter + ","));

        Person elsewhere = person();
        var change = new MobileBillingClient.SignInChange(1, elsewhere.account, true, Instant.now(), List.of(), true);
        when(website.signInChanges(anyLong())).thenAnswer(call -> new SignInChanges(call.<Long>getArgument(0) < 1 ? List.of(change) : List.of(), 1));
        jdbc.update("delete from system_setting where config_key = ?", SignInChangeService.CURSOR);
        notices.catchUp();
        assertFalse(users.existsById(elsewhere.id));
        assertTrue(Files.readString(file).contains(only(elsewhere).getId()), "closed on the website");

        Person last = person();
        properties.setLedgerFile(outside.resolve("not-there/closures.jsonl").toString());
        deletion.deleteAccount(last.id, List.of());
        assertFalse(users.existsById(last.id), "a file that can't be written stops the cleanup, not the closure");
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

    @Test
    void theFileHoldsNoPathsBecauseTheyCanCarryNames() throws IOException {
        Person p = person();
        jdbc.update("insert into mobile_media_inbox (user_id, device_id, project_key, client_media_id, file_name, media_type, file_size, storage_path, created_at) "
                + "values (?, 'd', 'k', ?, 'a.pdf', 'image', 100, ?, now())", p.id, "m" + p.id, root.resolve("elsewhere/张三_13800138000_离婚协议.pdf").toString());
        favourite(p, "other-folder/wangwu@example.com_身份证.png");
        deletion.deleteAccount(p.id, List.of());
        ledger.sync();
        assertTrue(only(p).getCheckpointJson().contains("张三"), "the database keeps it to find the file");
        later();
        ledger.sync();
        assertTrue(only(p).getCheckpointJson().contains("wangwu"), "a person has to be able to find what was left");
        String written = Files.readString(file);
        for (String part : List.of("张三", "13800138000", "离婚", "wangwu", "example.com", "身份证", "elsewhere", "other-folder"))
            assertFalse(written.contains(part), part);
    }

    // ---------- opening ----------

    @Test
    void anOlderCopyOfTheFileIsRefused() throws IOException {
        Person first = person(), second = person();
        deletion.deleteAccount(first.id, List.of());
        later();
        ledger.sync();
        String older = Files.readString(file);
        deletion.deleteAccount(second.id, List.of());
        ledger.sync();
        String undone = Files.readString(file);
        later();
        ledger.sync();
        for (String copy : List.of(older, undone)) {
            Files.writeString(file, copy);
            String why = assertThrows(IllegalStateException.class, ledger::requireComplete).getMessage();
            assertTrue(why.contains(only(second).getId()) && !why.contains(only(first).getId()), why);
            assertThrows(IllegalStateException.class, this::round, "nor is anything carried out from it");
            assertEquals(copy, Files.readString(file), "and it isn't filled up as if nothing were wrong");
        }
    }

    @Test
    void aFileWithoutItsFirstLineIsRefused() throws IOException {
        Person p = person();
        deletion.deleteAccount(p.id, List.of());
        later();
        ledger.sync();
        String whole = Files.readString(file);
        for (String copy : List.of("", "{\"kind\":\"ledger\",\"site\":\"elsew", whole.substring(0, whole.indexOf('\n')))) {
            Files.writeString(file, copy);
            assertThrows(IllegalStateException.class, ledger::requireComplete);
            assertThrows(IllegalStateException.class, ledger::sync);
            assertThrows(IllegalStateException.class, this::round);
            assertEquals(copy, Files.readString(file));
        }
    }

    @Test
    void aServerThatLostPowerStartsAgainAndTheFileCatchesUp() throws IOException {
        Person p = person();
        deletion.deleteAccount(p.id, List.of());
        later();
        assertEquals("ONLINE_DONE", only(p).getStatus());
        assertFalse(Files.readString(file).contains("ONLINE_DONE"), "the next minute would have written it");
        ledger.requireComplete();
        ledger.sync();
        assertTrue(Files.readString(file).contains("ONLINE_DONE"));
        ledger.requireComplete();
    }

    @Test
    void theFileSaysADeletionStartsBeforeTheDatabaseDoes() throws IOException {
        Person p = person();
        deletion.deleteAccount(p.id, List.of());
        ledger.sync();
        String registered = Files.readString(file);
        later();
        assertTrue(Files.readString(file).startsWith(registered));
        assertTrue(Files.readString(file).substring(registered.length()).contains("\"status\":\"RUNNING\""));
        // Power went between the two.
        jdbc.update("update account_deletion_job set status = 'REGISTERED', version = 0 where user_id = ?", p.id);
        Files.writeString(file, registered.replaceFirst("\"version\":\\d+", "\"version\":0") + registered.substring(registered.indexOf('\n') + 1)
                .replaceFirst("\"version\":\\d+", "\"version\":0").replace("\"REGISTERED\"", "\"RUNNING\""));
        ledger.requireComplete();
        later();
        ledger.sync();
        ledger.requireComplete();
        assertEquals("ONLINE_DONE", only(p).getStatus());
    }

    @Test
    void aClosureThatIsOverMayBeGoneFromTheFileFirst() {
        Person p = person();
        deletion.deleteAccount(p.id, List.of());
        later();
        ledger.sync();
        ledger.forget(only(p).getId());
        assertThrows(IllegalStateException.class, ledger::requireComplete, "not over yet");
        var due = only(p);
        due.setIdentityRemovalDueAt(Instant.now().minusSeconds(1));
        jobs.saveAndFlush(due);
        ledger.requireComplete();
    }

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
    void anAccountWithoutATimeOfItsOwnCannotBeToldApartAndIsLeftAlone() throws Exception {
        for (boolean hereToo : List.of(true, false)) {
            Person p = person();
            if (hereToo) jdbc.update("update app_users set created_at = null where id = ?", p.id);
            Path copy = snapshot();
            deletion.deleteAccount(p.id, List.of());
            later();
            restore(copy);
            jdbc.update("update app_users set username = 'someone-else', created_at = null where id = ?", p.id);
            assertFalse(round());
            assertFalse(round());
            assertTrue(users.existsById(p.id));
            assertTrue(replay.report().path("problems").toString().contains("account " + p.id));
            assertThrows(IllegalStateException.class, ledger::requireComplete);
            jdbc.update("delete from account_deletion_job");
            jdbc.update("delete from app_users where id = ?", p.id);
            Files.delete(file);
            org.springframework.test.util.ReflectionTestUtils.setField(replay, "applied", false);
        }
    }

    @Test
    void aNewOwnerWhoCannotBeToldApartGetsNothing() throws Exception {
        Person p = person(), colleague = person();
        jdbc.update("update app_users set created_at = null where id = ?", colleague.id);
        Long shared = project(p.id);
        member(shared, colleague.id);
        Path copy = snapshot();
        deletion.deleteAccount(p.id, List.of());
        handover.claim(shared, colleague.id, revision(shared));
        ledger.sync();
        restore(copy);
        round();
        assertEquals(Project.OWNER_UNVERIFIED, projects.findById(shared).orElseThrow().getOwnerState());
        assertTrue(replay.report().path("ownerless").toString().contains(shared.toString()));
    }

    /** H2 keeps the zone a connection was opened in; a server that starts in another one has none of those. */
    private void startedIn(String zone) {
        TimeZone.setDefault(TimeZone.getTimeZone(zone));
        org.h2.util.DateTimeUtils.resetCalendar();
        ((com.zaxxer.hikari.HikariDataSource) jdbc.getDataSource()).getHikariPoolMXBean().softEvictConnections();
    }

    @Test
    void anotherTimeZoneOnTheNewServerChangesNothing() throws Exception {
        TimeZone before = TimeZone.getDefault();
        try {
            startedIn("Asia/Shanghai");
            Person p = person(), colleague = person();
            Long shared = project(p.id);
            member(shared, colleague.id);
            Path copy = snapshot();
            deletion.deleteAccount(p.id, List.of());
            handover.claim(shared, colleague.id, revision(shared));
            later();
            ledger.sync();
            restore(copy);
            startedIn("UTC");
            round();
            assertFalse(users.existsById(p.id));
            assertEquals(colleague.id, projects.findById(shared).orElseThrow().getUserId());
        } finally {
            startedIn(before.getID());
        }
    }

    /** The runbook cuts the server off from everything but its database and its own object storage. */
    @Test
    void aWholeReplayAsksNobodyOutside() throws Exception {
        Person p = person(), colleague = person(), bystander = person();
        Long own = project(p.id), shared = project(p.id);
        for (Long id : List.of(own, shared)) jdbc.update("update project set cloud_billing_owner_id = ?, cloud_ownership = 'PERSONAL' where id = ?", p.id, id);
        member(shared, colleague.id);
        file(own);
        file(shared);
        jdbc.update("update project_file set file_size = 9 where project_id in (?, ?)", own, shared);
        favourite(p, "favorites/" + p.id + "/a.png");
        for (Person metered : List.of(p, colleague))
            jdbc.update("insert into cloud_storage_sample (user_id, observed_at, stored_bytes) values (?, now(), ?)", metered.id, metered == p ? 18 : 0);
        Path copy = snapshot();
        deletion.deleteAccount(p.id, List.of(own));
        later();
        cleanedUp(own);
        later();
        handover.claim(shared, colleague.id, revision(shared));
        jdbc.update("update project set cloud_billing_owner_id = ? where id = ?", colleague.id, shared);
        jdbc.update("update project set owner_revision = owner_revision + 1 where id = ?", shared);
        ledger.sync();
        restore(copy);

        reset(website, firms);
        when(website.cloudOperation(any(), any(), any())).thenThrow(new IllegalStateException("cut off"));
        ASKED.clear();
        cutOff = true;
        postpaid(true);
        try {
            assertFalse(round());
            cleanedUp(own);
            assertTrue(round(), () -> replay.report().toString());
        } finally {
            postpaid(false);
            cutOff = false;
        }
        verifyNoInteractions(website, firms);
        assertEquals(List.of(), ASKED);
        assertFalse(users.existsById(p.id) || projects.existsById(own));
        assertEquals(colleague.id, projects.findById(shared).orElseThrow().getUserId());
        assertEquals(9, jdbc.queryForObject("select stored_bytes from cloud_storage_sample where user_id = ? order by id desc limit 1", Long.class, colleague.id),
                "noted here, to be charged for once the server may go out again");
        assertEquals(0, jdbc.queryForObject("select count(*) from cloud_storage_sample where user_id = ?", Long.class, bystander.id));
    }

    @Test
    void whatWasLeftForAPersonIsStillKnownAfterwards() throws Exception {
        Person p = person();
        Long own = project(p.id);
        Path ownFile = file(own);
        favourite(p, "other-folder/a.png");
        deletion.deleteAccount(p.id, List.of(own));
        later();
        cleanedUp(own);
        later();
        var job = only(p);
        String left = "projects/" + own + "/a.docx";
        job.setCheckpointJson(job.getCheckpointJson().replace("\"outcome\":\"DELETE\"", "\"outcome\":\"DELETE\",\"left\":[\"" + left + "\"]"));
        jobs.saveAndFlush(job);
        ledger.sync();
        assertFalse(Files.readString(file).contains(left));
        write(ownFile);

        assertTrue(round(), () -> replay.report().toString());
        JsonNode kept = JSON.readTree(only(p).getCheckpointJson());
        assertEquals("[\"" + left + "\"]", kept.path("projects").path(0).path("left").toString(), "the path itself where the database has it");
        assertEquals("[\"other-folder/a.png\"]", kept.path("left").toString());

        jdbc.update("delete from account_deletion_job");
        assertTrue(round(), () -> "only the file knows it: " + replay.report());
        assertEquals("NEEDS_REVIEW", only(p).getStatus());
    }

    @Test
    void numbersGivenOutLaterThanTheClosedOnesStayTaken() throws Exception {
        Person p = person();
        for (int i = 0; i < 3; i++) person();
        deletion.deleteAccount(p.id, List.of());
        ledger.sync();
        round();
        person();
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

    private static final List<URI> ASKED = new CopyOnWriteArrayList<>();
    private static volatile boolean cutOff;

    /** Every HTTP client of the JDK asks here before it connects. Set before the server is built, as clients remember it. */
    static {
        ProxySelector usual = ProxySelector.getDefault();
        ProxySelector.setDefault(new ProxySelector() {
            @Override public List<Proxy> select(URI uri) {
                if (cutOff) {
                    ASKED.add(uri);
                    throw new IllegalStateException("cut off from " + uri.getHost());
                }
                return usual.select(uri);
            }
            @Override public void connectFailed(URI uri, SocketAddress at, IOException e) { usual.connectFailed(uri, at, e); }
        });
    }

    @Autowired com.checkba.service.mobile.CloudStorageQuotaService quota;

    private void postpaid(boolean on) {
        Object target = org.springframework.test.util.AopTestUtils.getUltimateTargetObject(quota);
        for (String field : List.of("postpaidEnabled", "isolated")) org.springframework.test.util.ReflectionTestUtils.setField(target, field, on);
    }

    private void favourite(Person p, String image) {
        jdbc.update("insert into web_favorite (user_id, title, source_url, image_path, created_at) values (?, 't', 'https://example.invalid', ?, now())", p.id, image);
    }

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
