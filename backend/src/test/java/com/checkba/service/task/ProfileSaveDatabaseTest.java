// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.task;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectProfileField;
import com.checkba.model.entity.ProjectTask;
import com.checkba.repository.ProjectProfileFieldRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.ProjectTaskRepository;
import com.checkba.service.ProfileChangedException;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ProjectNextStepService;
import com.checkba.service.ProjectProfileService;
import com.checkba.service.ProjectService;
import com.checkba.service.UserClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 档案字段带原值比对的保存、下一步的完成与撤销（dev-board#2641）：每个分支、重发的中间状态与并发，真事务真锁。
 * 本类跑 H2；{@link ProfileSavePostgresTest} 与 {@link ProfileSaveMysqlTest} 用同一组用例跑另外两种库。
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ProjectProfileService.class, ProjectTaskService.class, ProjectNextStepService.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:profile-save;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;"
                + "NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;OPTIMIZE_REUSE_RESULTS=FALSE;LOCK_TIMEOUT=10000",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=update"
})
class ProfileSaveDatabaseTest {

    private static final Long LAWYER = 10L;
    private static final int ROUNDS = 10;

    @Autowired ProjectProfileService profiles;
    @Autowired ProjectNextStepService nextStep;
    @Autowired ProjectTaskService tasks;
    @Autowired ProjectProfileFieldRepository fieldRows;
    @Autowired ProjectTaskRepository taskRows;
    @Autowired ProjectRepository projects;
    @Autowired PlatformTransactionManager transactionManager;
    @MockBean ProjectMemberService members;
    @MockBean ProjectService projectService;

    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private Long project;

    @BeforeEach
    void newProject() {
        project = saveProject();
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
        clock(new UserClock(false, "cn"));
    }

    /** tasks 是事务代理，字段要设在它背后的对象上。 */
    private void clock(UserClock clock) {
        ((ProjectTaskService) AopTestUtils.getUltimateTargetObject(tasks)).userClock = clock;
    }

    private Long saveProject() {
        Project p = new Project();
        p.setName("matter");
        p.setProjectType("BLANK");
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(LAWYER);
        p.setCreatedAt(LocalDateTime.of(2026, 3, 4, 5, 6));
        return projects.save(p).getId();
    }

    private String stored(String key) {
        return fieldRows.findByProjectIdAndFieldKey(project, key).map(ProjectProfileField::getFieldValue).orElse(null);
    }

    private List<ProjectTask> tasksOf(Long projectId) {
        return taskRows.findAll().stream().filter(t -> projectId.equals(t.getProjectId())).toList();
    }

    private static String uid() {
        return UUID.randomUUID().toString();
    }

    private static Object field(Map<String, Object> answer, String name) {
        return ((Map<?, ?>) answer.get("field")).get(name);
    }

    private static Object task(Map<String, Object> answer, String name) {
        return ((Map<?, ?>) answer.get("task")).get(name);
    }

    private Map<String, Object> save(String key, String value, String expected) {
        return profiles.saveUserFieldIfUnchanged(project, key, value, expected);
    }

    // ==================== A：带 expected 的字段保存 ====================

    @Test
    void savesWhenTheStoredValueIsTheExpectedOne() {
        Map<String, Object> first = save("client", " 甲公司\n", null);
        assertEquals(List.of("fieldKey", "label", "fieldValue", "source", "confidence", "evidence", "updatedAt"), List.copyOf(first.keySet()));
        assertEquals("甲公司", first.get("fieldValue"));
        assertEquals("user", first.get("source"));
        assertEquals("乙公司", save("client", "乙公司", "\u3000甲公司 ").get("fieldValue"));
        assertNull(save("client", null, "乙公司").get("fieldValue"));
        assertTrue(fieldRows.findByProjectIdAndFieldKey(project, "client").isEmpty(), "清空是删行");
    }

    @Test
    void refusesAndShowsTheCurrentValueWhenItIsAnotherOne() {
        save("client", "甲公司", null);
        for (String expected : new String[]{null, "", "乙公司"}) {
            ProfileChangedException e = assertThrows(ProfileChangedException.class, () -> save("client", "丙公司", expected));
            assertEquals("甲公司", e.getField().get("fieldValue"));
            assertEquals("client", e.getField().get("fieldKey"));
            assertNotNull(e.getField().get("updatedAt"));
        }
        assertThrows(ProfileChangedException.class, () -> save("client", null, "乙公司"), "清空同样要比对");
        ProfileChangedException cleared = assertThrows(ProfileChangedException.class, () -> save("counterparty", "丙公司", "甲公司"));
        assertNull(cleared.getField().get("fieldValue"));
        assertEquals("甲公司", stored("client"));
        assertNull(stored("counterparty"));
    }

    @Test
    void sendingTheSameSaveAgainSucceeds() {
        save("client", "甲公司", null);
        String rowUid = fieldRows.findByProjectIdAndFieldKey(project, "client").orElseThrow().getUid();
        assertEquals("甲公司", save("client", " 甲公司", null).get("fieldValue"));
        assertEquals(rowUid, fieldRows.findByProjectIdAndFieldKey(project, "client").orElseThrow().getUid());
        save("client", "", "甲公司");
        assertNull(save("client", "", "甲公司").get("fieldValue"));
    }

    @Test
    void theDerivedOpeningDateIsNotAStoredValue() {
        Map<String, Object> shown = profiles.getProfile(project).get(2);
        assertEquals("2026-03-04", shown.get("fieldValue"));
        assertEquals("default", shown.get("source"));
        ProfileChangedException e = assertThrows(ProfileChangedException.class, () -> save("openedAt", "2026-01-01", "2026-03-04"));
        assertEquals("default", e.getField().get("source"));
        assertEquals("2026-01-01", save("openedAt", "2026-01-01", null).get("fieldValue"));
        assertEquals("2026-03-04", save("openedAt", null, "2026-01-01").get("fieldValue"), "清空后回落建档时间");
    }

    @Test
    void savingOverAnAiValueLocksItAsTyped() {
        profiles.applyAiSuggestion(project, "client", "甲公司", 0.9, "第一条");
        Map<String, Object> saved = save("client", "甲公司", "甲公司");
        assertEquals("user", saved.get("source"));
        assertNull(saved.get("confidence"));
        assertNull(saved.get("evidence"));
    }

    @Test
    void anUnknownFieldAndAMissingProjectAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> save("nope", "x", null));
        assertThrows(IllegalArgumentException.class, () -> profiles.saveUserFieldIfUnchanged(-1L, "client", "x", null));
    }

    @Test
    void theOldSaveWithoutExpectedOverwrites() {
        profiles.saveUserField(project, "client", "甲公司");
        assertEquals("乙公司", profiles.saveUserField(project, "client", " 乙公司 ").get("fieldValue"));
        assertEquals("\u3000丙", profiles.saveUserField(project, "client", "\u3000丙").get("fieldValue"), "旧写法只去半角空白，不改");
        assertEquals("丁", save("client", "丁", "丙").get("fieldValue"), "比对时两边都归一化");
    }

    /** 事实：回包在提交之前组装，改已有的值时 updatedAt 还是上一次的；新建时是新的。比对因此用值，不用时间。 */
    @Test
    void theAnswerOfAnUpdateCarriesThePreviousUpdatedAt() throws Exception {
        for (boolean compared : new boolean[]{false, true}) {
            String key = compared ? "client" : "counterparty";
            Map<String, Object> created = compared ? save(key, "一", null) : profiles.saveUserField(project, key, "一");
            LocalDateTime inserted = fieldRows.findByProjectIdAndFieldKey(project, key).orElseThrow().getUpdatedAt();
            assertTrue(java.time.Duration.between(LocalDateTime.parse((String) created.get("updatedAt")), inserted).abs().toMillis() < 2);
            Thread.sleep(30);
            Map<String, Object> updated = compared ? save(key, "二", "一") : profiles.saveUserField(project, key, "二");
            assertEquals(inserted, LocalDateTime.parse((String) updated.get("updatedAt")), "回包里是旧的");
            assertTrue(fieldRows.findByProjectIdAndFieldKey(project, key).orElseThrow().getUpdatedAt().isAfter(inserted), "库里是新的");
        }
    }

    // ==================== B：完成下一步 ====================

    @Test
    void completingRecordsADoneTaskAndClearsTheStep() {
        save("nextStep", "约客户谈调解", null);
        String uid = uid();
        Map<String, Object> done = nextStep.complete(project, LAWYER, " 约客户谈调解 ", uid.toUpperCase());
        assertEquals(List.of("field", "task"), List.copyOf(done.keySet()));
        assertNull(field(done, "fieldValue"));
        assertNull(stored("nextStep"));
        ProjectTask t = tasksOf(project).get(0);
        assertEquals(1, tasksOf(project).size());
        assertEquals(List.of(uid, "约客户谈调解", "DONE", "next_step", "TODO", "NORMAL", LAWYER),
                List.of(t.getUid(), t.getTitle(), t.getStatus(), t.getSource(), t.getType(), t.getPriority(), t.getUserId()));
        assertNull(t.getNotes());
        assertNull(t.getAssigneeId());
        assertNull(t.getRemindBefore());
        assertNull(t.getFileId());
        assertNull(t.getDueTime());
        assertEquals(t.getCreatedAt(), t.getUpdatedAt());
        assertEquals(t.getId(), task(done, "id"));
        assertEquals(t.getUpdatedAt(), task(done, "updatedAt"));
    }

    @Test
    void aLongStepKeepsItsFullTextInTheNotes() {
        String exact = "一".repeat(500);
        save("nextStep", exact, null);
        Map<String, Object> done = nextStep.complete(project, LAWYER, exact, uid());
        assertEquals(exact, task(done, "title"));
        assertNull(task(done, "notes"));

        String longer = "二".repeat(499) + "⚖".repeat(2) + "\n三";
        save("nextStep", longer, null);
        String uid = uid();
        done = nextStep.complete(project, LAWYER, longer, uid);
        assertEquals(longer.substring(0, 500), task(done, "title"));
        assertEquals(longer, task(done, "notes"));
        assertEquals(false, nextStep.restore(project, uid, longer).get("taskKept"));
        assertEquals(longer, stored("nextStep"));

        String pair = "二".repeat(499) + "\uD83D\uDE00尾";
        save("nextStep", pair, longer);
        assertEquals("二".repeat(499), task(nextStep.complete(project, LAWYER, pair, uid()), "title"), "不切开一个表情");
    }

    @Test
    void completingAnotherTextOrNothingDoesNothing() {
        ProfileChangedException empty = assertThrows(ProfileChangedException.class, () -> nextStep.complete(project, LAWYER, "甲", uid()));
        assertNull(empty.getField().get("fieldValue"));
        IllegalArgumentException nothing = assertThrows(IllegalArgumentException.class, () -> nextStep.complete(project, LAWYER, null, uid()));
        assertFalse(nothing instanceof ProfileChangedException);
        save("nextStep", "乙", null);
        for (String expected : new String[]{"甲", null, " "}) {
            ProfileChangedException e = assertThrows(ProfileChangedException.class, () -> nextStep.complete(project, LAWYER, expected, uid()));
            assertEquals("乙", e.getField().get("fieldValue"));
        }
        assertEquals("乙", stored("nextStep"));
        assertEquals(0, tasksOf(project).size());
    }

    @Test
    void sendingTheSameCompletionAgainChangesNothing() {
        save("nextStep", "甲", null);
        String uid = uid();
        Object id = task(nextStep.complete(project, LAWYER, "甲", uid), "id");

        Map<String, Object> again = nextStep.complete(project, LAWYER, "甲", uid);
        assertEquals(id, task(again, "id"));
        assertNull(field(again, "fieldValue"));

        save("nextStep", "别人新写的", null);
        again = nextStep.complete(project, LAWYER, "甲", uid);
        assertEquals(id, task(again, "id"));
        assertEquals("别人新写的", field(again, "fieldValue"));

        save("nextStep", "甲", "别人新写的");
        again = nextStep.complete(project, LAWYER, "甲", uid);
        assertEquals("甲", field(again, "fieldValue"), "又写回同一句也不算新的完成");
        assertEquals("甲", stored("nextStep"));
        assertEquals(1, tasksOf(project).size());
    }

    @Test
    void aFailureLeavesBothTablesAsTheyWere() {
        save("nextStep", "甲", null);
        clock(new UserClock(false, "cn") {
            @Override public java.time.ZonedDateTime now() { throw new IllegalStateException("boom"); }
        });
        assertThrows(IllegalStateException.class, () -> nextStep.complete(project, LAWYER, "甲", uid()));
        assertEquals("甲", stored("nextStep"));
        assertEquals(0, tasksOf(project).size());
    }

    @Test
    void theDateFollowsTheSiteAndOnADesktopTheComputer() {
        assertEquals(LocalDate.of(2026, 12, 24), dateAt(false, "cn", "2026-12-23T17:00:00Z"));
        assertEquals(LocalDate.of(2026, 12, 23), dateAt(false, "intl", "2026-12-23T17:00:00Z"));
        TimeZone before = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Pago_Pago"));   // UTC-11
            assertEquals(LocalDate.of(2026, 12, 23), dateAt(true, "cn", "2026-12-24T00:30:00Z"));
            assertEquals(LocalDate.of(2026, 12, 24), dateAt(false, "cn", "2026-12-24T00:30:00Z"), "服务器不看自己的时区");
            assertEquals(LocalDate.of(2026, 12, 24), dateAt(false, "intl", "2026-12-24T00:30:00Z"), "服务器不看自己的时区");
        } finally {
            TimeZone.setDefault(before);
        }
    }

    /** 不经过数据库：JDBC 驱动缓存了 JVM 时区，中途换时区读回来的日期会偏一天。 */
    private static LocalDate dateAt(boolean localMode, String site, String now) {
        ProjectTaskRepository rows = mock(ProjectTaskRepository.class);
        AtomicReference<ProjectTask> saved = new AtomicReference<>();
        when(rows.save(any())).thenAnswer(call -> {
            saved.set(call.getArgument(0));
            return saved.get();
        });
        when(rows.findById(any())).thenAnswer(call -> Optional.of(saved.get()));
        ProjectTaskService service = new ProjectTaskService(rows, null, null, null, null, null);
        service.userClock = new UserClock(localMode, site, Clock.fixed(Instant.parse(now), ZoneOffset.UTC));
        return service.recordDoneNextStep(1L, uid(), "甲", LAWYER).getDueDate();
    }

    // ==================== uid ====================

    @Test
    void aUidOfAnotherProjectAnswersLikeAMalformedOne() {
        Long other = saveProject();
        profiles.saveUserField(other, "nextStep", "甲");
        String theirs = uid();
        nextStep.complete(other, LAWYER, "甲", theirs);
        profiles.saveUserField(project, "nextStep", "甲");
        List<String> answers = new ArrayList<>();
        for (String uid : new String[]{theirs, null, "", "abc", "1-1-1-1-1", theirs + "0", "{" + theirs + "}", " " + theirs}) {
            for (Callable<?> call : List.<Callable<?>>of(() -> nextStep.complete(project, LAWYER, "甲", uid),
                    () -> nextStep.complete(project, LAWYER, "不是这句", uid),
                    () -> nextStep.restore(project, uid, "甲"), () -> nextStep.restore(project, uid, "不是这句"))) {
                RuntimeException e = assertThrows(RuntimeException.class, call::call);
                answers.add(e.getClass().getName() + e.getMessage());
            }
        }
        assertEquals(1, answers.stream().distinct().count(), answers.toString());
        assertEquals("甲", stored("nextStep"));
        assertEquals(1, tasksOf(other).size());
        assertEquals(0, tasksOf(project).size());
    }

    // ==================== C：撤销 ====================

    private String completed(String text) {
        save("nextStep", text, null);
        String uid = uid();
        nextStep.complete(project, LAWYER, text, uid);
        return uid;
    }

    @Test
    void restoringWritesTheTextBackAndDeletesTheTask() {
        String uid = completed("甲");
        Map<String, Object> undone = nextStep.restore(project, uid, " 甲 ");
        assertEquals(List.of("field", "taskKept"), List.copyOf(undone.keySet()));
        assertEquals("甲", field(undone, "fieldValue"));
        assertEquals("user", field(undone, "source"));
        assertEquals(false, undone.get("taskKept"));
        assertEquals("甲", stored("nextStep"));
        assertEquals(0, tasksOf(project).size());

        Map<String, Object> again = nextStep.restore(project, uid, "甲");
        assertEquals("甲", field(again, "fieldValue"));
        assertEquals(false, again.get("taskKept"));

        save("nextStep", "别人新写的", "甲");
        assertThrows(ProfileChangedException.class, () -> nextStep.restore(project, uid, "甲"));
        assertEquals("别人新写的", stored("nextStep"));
    }

    @Test
    void restoringLeavesANewerTextAlone() {
        String uid = completed("甲");
        save("nextStep", "别人新写的", null);
        ProfileChangedException e = assertThrows(ProfileChangedException.class, () -> nextStep.restore(project, uid, "甲"));
        assertEquals("别人新写的", e.getField().get("fieldValue"));
        assertEquals("别人新写的", stored("nextStep"));
        assertEquals(1, tasksOf(project).size());
    }

    @Test
    void restoringFinishesFromEveryStateInBetween() {
        String retyped = completed("甲");
        save("nextStep", "甲", null);   // 别人已把同一句写回，任务还在
        assertEquals(false, nextStep.restore(project, retyped, "甲").get("taskKept"));
        assertEquals(0, tasksOf(project).size());

        save("nextStep", null, "甲");
        String deleted = completed("乙");   // 任务已被人删掉，这一句还空着
        tasks.deleteTask(tasksOf(project).get(0).getId());
        assertEquals("乙", field(nextStep.restore(project, deleted, "乙"), "fieldValue"));

        save("nextStep", null, "乙");
        assertThrows(IllegalArgumentException.class, () -> nextStep.restore(project, uid(), " "));
        assertNull(stored("nextStep"));
    }

    @Test
    void aTaskThatWasChangedIsKept() {
        // 完成时建的任务当天到期：钉住今天，改到的那天才一定不是同一天
        clock(new UserClock(false, "cn", Clock.fixed(Instant.parse("2026-12-24T04:00:00Z"), ZoneOffset.UTC)));
        List<Map<String, Object>> changes = List.of(Map.of("title", "改过"), Map.of("notes", "加了备注"), Map.of("status", "OPEN"),
                Map.of("dueDate", "2026-12-25"), Map.of("assigneeId", 11), Map.of("priority", "HIGH"));
        when(members.hasReadPermission(project, 11L)).thenReturn(true);
        for (Map<String, Object> change : changes) {
            String uid = completed("甲");
            Long id = tasksOf(project).get(0).getId();
            tasks.updateTask(id, change);
            for (int i = 0; i < 2; i++) {   // 第二次是重发
                Map<String, Object> undone = nextStep.restore(project, uid, "甲");
                assertEquals(true, undone.get("taskKept"), change.toString());
                assertEquals("甲", field(undone, "fieldValue"));
            }
            assertEquals(1, tasksOf(project).size());
            tasks.deleteTask(id);
            save("nextStep", null, "甲");
        }
        // 保存了但一个字没改：没有动过
        String uid = completed("甲");
        tasks.updateTask(tasksOf(project).get(0).getId(), Map.of("title", "甲"));
        assertEquals(false, nextStep.restore(project, uid, "甲").get("taskKept"));
    }

    @Test
    void anOrdinaryTaskIsNeverDeleted() {
        ProjectTask mine = tasks.createTask(project, null, "甲", LocalDate.of(2026, 12, 24), null, LAWYER);
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> taskRows.markUntouched(mine.getId()));
        assertEquals(true, nextStep.restore(project, mine.getUid(), "甲").get("taskKept"));
        assertEquals(1, tasksOf(project).size());
    }

    // ==================== 并发 ====================

    private record Outcome(Map<String, Object> answer, Throwable error) {
        boolean ok() { return error == null; }
        boolean changed() { return error instanceof ProfileChangedException; }
    }

    private static Outcome outcome(Future<Map<String, Object>> f) throws Exception {
        try {
            return new Outcome(f.get(30, TimeUnit.SECONDS), null);
        } catch (ExecutionException e) {
            return new Outcome(null, e.getCause());
        }
    }

    /** 先占住项目行，等两个请求都到了锁前再放开：两边一定重叠。 */
    private List<Outcome> atOnce(Callable<Map<String, Object>> a, Callable<Map<String, Object>> b) throws Exception {
        List<Future<Map<String, Object>>> started = new ArrayList<>();
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            projects.lockForImWrite(project).orElseThrow();
            started.add(pool.submit(a));
            started.add(pool.submit(b));
            pause(60);
            assertTrue(started.stream().noneMatch(Future::isDone), "两个请求都应在等项目行");
        });
        return List.of(outcome(started.get(0)), outcome(started.get(1)));
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void exactlyOne(List<Outcome> both) {
        assertEquals(1, both.stream().filter(Outcome::ok).count(), both.toString());
        assertEquals(1, both.stream().filter(Outcome::changed).count(), both.toString());
    }

    @Test
    void ofTwoFirstSavesExactlyOneWins() throws Exception {
        for (int i = 0; i < ROUNDS; i++) {
            newProject();
            List<Outcome> both = atOnce(() -> save("nextStep", "A", null), () -> save("nextStep", "B", null));
            exactlyOne(both);
            assertEquals(both.get(0).ok() ? "A" : "B", stored("nextStep"));
        }
    }

    @Test
    void ofTwoSavesOverTheSameValueExactlyOneWins() throws Exception {
        for (int i = 0; i < ROUNDS; i++) {
            newProject();
            save("client", "原来", null);
            List<Outcome> both = atOnce(() -> save("client", "A", "原来"), () -> save("client", null, "原来"));
            exactlyOne(both);
            assertEquals(both.get(0).ok() ? "A" : null, stored("client"));
        }
    }

    @Test
    void aSaveAndACompletionExactlyOneWins() throws Exception {
        for (int i = 0; i < ROUNDS; i++) {
            newProject();
            save("nextStep", "原来", null);
            List<Outcome> both = atOnce(() -> save("nextStep", "A", "原来"), () -> nextStep.complete(project, LAWYER, "原来", uid()));
            exactlyOne(both);
            assertEquals(both.get(0).ok() ? "A" : null, stored("nextStep"));
            assertEquals(both.get(0).ok() ? 0 : 1, tasksOf(project).size());
        }
    }

    @Test
    void theSameCompletionTwiceAtOnceRecordsOneTask() throws Exception {
        for (int i = 0; i < ROUNDS; i++) {
            newProject();
            save("nextStep", "原来", null);
            String uid = uid();
            Callable<Map<String, Object>> complete = () -> nextStep.complete(project, LAWYER, "原来", uid);
            List<Outcome> both = atOnce(complete, complete);
            assertTrue(both.stream().allMatch(Outcome::ok), both.toString());
            assertEquals(task(both.get(0).answer(), "id"), task(both.get(1).answer(), "id"));
            assertEquals(1, tasksOf(project).size());
            assertNull(stored("nextStep"));
        }
    }

    @Test
    void theSameRestoreTwiceAtOnceSucceedsTwice() throws Exception {
        for (int i = 0; i < ROUNDS; i++) {
            newProject();
            String uid = completed("甲");
            Callable<Map<String, Object>> restore = () -> nextStep.restore(project, uid, "甲");
            List<Outcome> both = atOnce(restore, restore);
            assertTrue(both.stream().allMatch(Outcome::ok), both.toString());
            assertEquals(0, tasksOf(project).size());
            assertEquals("甲", stored("nextStep"));
        }
    }

    /** 旧客户端的写入不锁项目行：它改到一半时来的比对必须等它提交，再按新值判断。 */
    @Test
    void anUncommittedOldStyleWriteIsWaitedFor() throws Exception {
        for (String action : List.of("first save", "save", "complete", "restore")) {
            newProject();
            String uid = action.equals("restore") ? completed("甲") : uid();
            if (action.equals("save") || action.equals("complete")) save("nextStep", "原来", null);
            Callable<Map<String, Object>> call = switch (action) {
                case "first save" -> () -> save("nextStep", "B", null);
                case "save" -> () -> save("nextStep", "B", "原来");
                case "complete" -> () -> nextStep.complete(project, LAWYER, "原来", uid);
                default -> () -> nextStep.restore(project, uid, "甲");
            };
            List<Future<Map<String, Object>>> started = new ArrayList<>();
            new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
                ProjectProfileField row = fieldRows.findByProjectIdAndFieldKey(project, "nextStep").orElseGet(() -> {
                    ProjectProfileField f = new ProjectProfileField();
                    f.setProjectId(project);
                    f.setFieldKey("nextStep");
                    f.setUid(uid());
                    return f;
                });
                row.setFieldValue("旧客户端写的");
                row.setSource("user");
                fieldRows.saveAndFlush(row);
                started.add(pool.submit(call));
                pause(300);
                assertFalse(started.get(0).isDone(), action + " 应在等对方提交");
            });
            Outcome late = outcome(started.get(0));
            assertTrue(late.changed(), action + ": " + late);
            assertEquals("旧客户端写的", stored("nextStep"));
            assertEquals(action.equals("restore") ? 1 : 0, tasksOf(project).size());
        }
    }

    /** 有人正在改那条任务：撤销等他提交，看到改过就不删。 */
    @Test
    void anUncommittedChangeOfTheTaskKeepsIt() throws Exception {
        String uid = completed("甲");
        Long id = tasksOf(project).get(0).getId();
        List<Future<Map<String, Object>>> started = new ArrayList<>();
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            tasks.updateTask(id, Map.of("notes", "补一句"));
            taskRows.flush();
            started.add(pool.submit(() -> nextStep.restore(project, uid, "甲")));
            pause(300);
            assertFalse(started.get(0).isDone());
        });
        Outcome undone = outcome(started.get(0));
        assertTrue(undone.ok(), undone.toString());
        assertEquals(true, undone.answer().get("taskKept"));
        assertEquals("补一句", tasksOf(project).get(0).getNotes());
    }

    /** 两个项目同时第一次填同一个字段，互不等待也不死锁（MySQL 的间隙锁）。 */
    @Test
    void firstSavesOfDifferentProjectsDoNotBlockEachOther() throws Exception {
        for (int i = 0; i < ROUNDS; i++) {
            Long a = saveProject();
            Long b = saveProject();
            Future<Map<String, Object>> fa = pool.submit(() -> profiles.saveUserFieldIfUnchanged(a, "client", "A", null));
            Future<Map<String, Object>> fb = pool.submit(() -> profiles.saveUserFieldIfUnchanged(b, "client", "B", null));
            assertEquals("A", fa.get(30, TimeUnit.SECONDS).get("fieldValue"));
            assertEquals("B", fb.get(30, TimeUnit.SECONDS).get("fieldValue"));
        }
    }
}
