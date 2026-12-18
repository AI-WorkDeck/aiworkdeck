// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.TokenUsage;
import com.checkba.repository.AssistantAssignmentRepository;
import com.checkba.repository.AssistantAssignmentRunRepository;
import com.checkba.repository.AssistantAssignmentSeenFileRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.TokenUsageRepository;
import com.checkba.service.LangText;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.account.AccountException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/**
 * 交办引擎（dev-board#2509）：H2 上的真实仓库 + 假运行器 + 可拨的时钟。
 * 每个用例直接调 fireDueSchedules / sweepNewFiles / dispatch / recover，不经调度线程。
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:assignment-engine-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AssignmentEngineTest {

    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    static final Long PROJECT = 7L;
    static final Long USER = 3L;

    @Autowired AssistantAssignmentRepository assignments;
    @Autowired AssistantAssignmentRunRepository runs;
    @Autowired AssistantAssignmentSeenFileRepository seen;
    @Autowired ProjectFileRepository files;
    @Autowired ProjectRepository projects;
    @Autowired TokenUsageRepository usage;
    @Autowired PlatformTransactionManager transactions;

    MutableClock clock;
    FakeRunner runner;
    ProjectMemberService members;
    AssignmentCost cost;
    AssignmentService service;
    AssignmentOutputs outputs;
    AssignmentEngine engine;
    final Map<Long, String> shas = new HashMap<>();
    final int[] hashCalls = {0};

    @BeforeEach
    void setUp() {
        LangText.reset();
        clock = new MutableClock(LocalDateTime.of(2026, 12, 16, 10, 0), ZONE);   // a Wednesday
        runner = new FakeRunner();
        members = mock(ProjectMemberService.class);
        when(members.hasReadPermission(anyLong(), anyLong())).thenReturn(true);
        when(members.isClient(anyLong(), anyLong())).thenReturn(false);
        cost = spy(new AssignmentCost(runs, usage, null, null, null, clock));
        doNothing().when(cost).refreshRecentAsync();
        service = new AssignmentService(assignments, runs, members, projects, files, cost, clock);
        outputs = mock(AssignmentOutputs.class);
        when(outputs.save(any(), any(), any(), any())).thenAnswer(inv -> {
            ProjectFile f = new ProjectFile();
            f.setId(900L + inv.getArgument(1, AssistantAssignmentRun.class).getId());
            f.setName("out.docx");
            return f;
        });
        engine = new AssignmentEngine(assignments, runs, seen, files, service, cost, runner, outputs,
                new TransactionTemplate(transactions), true, clock, f -> {
                    hashCalls[0]++;
                    return shas.get(f.getId());
                });
    }

    @AfterEach
    void tearDown() {
        seen.deleteAll();
        runs.deleteAll();
        assignments.deleteAll();
        files.deleteAll();
        usage.deleteAll();
        LangText.reset();
    }

    // ---------------------------------------------------------------- helpers

    AssistantAssignment assignment(String trigger) {
        AssistantAssignment a = new AssistantAssignment();
        a.setProjectId(PROJECT);
        a.setUserId(USER);
        a.setTitle("新文件摘要");
        a.setInstruction("先出摘要和风险清单");
        a.setTriggerType(trigger);
        a.setState(AssistantAssignment.ACTIVE);
        a.setCapCents(500L);
        a.setCapCurrency("USD");
        a.setAppLanguage("zh-CN");
        a.setModelId("deepseek/deepseek-v4-flash");
        a.setActivatedAt(clock.now().minusHours(1));
        a.setCreatedAt(clock.now().minusHours(1));
        a.setUpdatedAt(clock.now().minusHours(1));
        return assignments.save(a);
    }

    AssistantAssignment daily(String time, LocalDateTime nextFireAt) {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        a.setFrequency(AssistantAssignment.DAILY);
        a.setTimeOfDay(time);
        a.setNextFireAt(nextFireAt);
        return assignments.save(a);
    }

    ProjectFile file(String name, String uid, String sha, LocalDateTime createdAt) {
        ProjectFile f = new ProjectFile();
        f.setProjectId(PROJECT);
        f.setIsFolder(false);
        f.setName(name);
        f.setFileType("pdf");
        f.setFileSize(1234L);
        f.setSortOrder(0);
        f.setUserId(USER);
        f.setUid(uid);
        f.setCreatedAt(createdAt);
        f.setUpdatedAt(createdAt);
        f.setIsDeleted(false);
        f = files.save(f);
        shas.put(f.getId(), sha);
        return f;
    }

    AssistantAssignmentRun queued(AssistantAssignment a, String key) {
        AssistantAssignmentRun r = new AssistantAssignmentRun();
        r.setAssignmentId(a.getId());
        r.setProjectId(a.getProjectId());
        r.setUserId(a.getUserId());
        r.setIdempotencyKey(key);
        r.setTriggerType(a.getTriggerType());
        r.setTriggerDetail("{\"scheduledFor\":\"2026-12-16 09:00\"}");
        r.setStatus(AssistantAssignmentRun.QUEUED);
        r.setQueuedAt(clock.now());
        return runs.save(r);
    }

    AssistantAssignmentRun running(AssistantAssignment a, String key, String conversation) {
        AssistantAssignmentRun r = queued(a, key);
        r.setStatus(AssistantAssignmentRun.RUNNING);
        r.setStartedAt(clock.now().minusMinutes(2));
        r.setConversationId(conversation);
        r.setAgentRunId("run-" + key);
        r.setCostState(AssistantAssignmentRun.COST_PENDING);
        return runs.save(r);
    }

    List<AssistantAssignmentRun> runsOf(AssistantAssignment a) {
        return runs.findAll().stream().filter(r -> r.getAssignmentId().equals(a.getId())).toList();
    }

    AssistantAssignmentRun reload(AssistantAssignmentRun r) {
        return runs.findById(r.getId()).orElseThrow();
    }

    AssistantAssignment reload(AssistantAssignment a) {
        return assignments.findById(a.getId()).orElseThrow();
    }

    // ---------------------------------------------------------------- new files

    @Test
    void sameFileVersionNeverQueuesTwice() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        ProjectFile f = file("起诉状.pdf", "uid-1", "sha-a", clock.now().minusMinutes(5));

        assertEquals(1, engine.sweepNewFiles());
        assertEquals(0, engine.sweepNewFiles(), "second sweep of the same version queues nothing");

        // touched without a content change
        f.setUpdatedAt(clock.now().minusMinutes(1));
        files.save(f);
        assertEquals(0, engine.sweepNewFiles());

        // restore from trash re-creates the row with the same uid + sha
        f.setIsDeleted(true);
        files.save(f);
        file("起诉状.pdf", "uid-1", "sha-a", clock.now().minusMinutes(1));
        assertEquals(0, engine.sweepNewFiles());

        assertEquals(1, runsOf(a).size());
    }

    @Test
    void editingAFileThatAlreadyTriggeredNeitherQueuesNorDelaysOtherNewFiles() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        ProjectFile f = file("合同.docx", "uid-2", "sha-1", clock.now().minusMinutes(5));
        assertEquals(1, engine.sweepNewFiles());

        // the lawyer keeps editing the triggered file (still inside the quiet window) while a new file arrives
        shas.put(f.getId(), "sha-2");
        f.setUpdatedAt(clock.now().minusSeconds(2));
        files.save(f);
        file("对方来函.pdf", "uid-3", "sha-3", clock.now().minusMinutes(1));
        assertEquals(1, engine.sweepNewFiles(), "the edit is ignored and does not hold back the new file");

        List<AssistantAssignmentRun> all = runsOf(a);
        assertEquals(2, all.size());
        AssistantAssignmentRun second = all.stream().max(Comparator.comparing(AssistantAssignmentRun::getId)).orElseThrow();
        List<?> triggered = (List<?>) AssignmentService.triggerView(second).get("files");
        assertEquals(1, triggered.size());
        assertTrue(second.getTriggerDetail().contains("uid-3"));
        assertEquals(0, engine.sweepNewFiles());
    }

    @Test
    void aCopyWithIdenticalBytesUnderANewUidDoesNotTriggerAndIsNotHashedAgain() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        file("起诉状.pdf", "uid-1", "sha-same", clock.now().minusMinutes(5));
        assertEquals(1, engine.sweepNewFiles());

        ProjectFile copy = file("起诉状 副本.pdf", "uid-copy", "sha-same", clock.now().minusMinutes(1));
        assertEquals(0, engine.sweepNewFiles());
        assertTrue(seen.existsByAssignmentIdAndFileUid(a.getId(), "uid-copy"), "the copy's uid is recorded as seen");

        int before = hashCalls[0];
        copy.setUpdatedAt(clock.now().minusSeconds(30));   // bust the hash cache
        files.save(copy);
        assertEquals(0, engine.sweepNewFiles());
        assertEquals(before, hashCalls[0], "a seen uid is dropped before hashing");
        assertEquals(1, runsOf(a).size());
    }

    @Test
    void twoIdenticalFilesInOneBatchMakeOneEntry() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        file("证据.pdf", "uid-x", "sha-dup", clock.now().minusMinutes(2));
        file("证据(1).pdf", "uid-y", "sha-dup", clock.now().minusMinutes(1));
        assertEquals(1, engine.sweepNewFiles());
        AssistantAssignmentRun r = runsOf(a).get(0);
        assertEquals(1, ((List<?>) AssignmentService.triggerView(r).get("files")).size());
        assertTrue(seen.existsByAssignmentIdAndFileUid(a.getId(), "uid-y"));
        assertEquals(0, engine.sweepNewFiles());
    }

    @Test
    void aRestoredRowWithTheSameUidDoesNotTriggerEvenWithOtherBytes() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        ProjectFile f = file("答辩状.pdf", "uid-r", "sha-r1", clock.now().minusMinutes(5));
        assertEquals(1, engine.sweepNewFiles());
        f.setIsDeleted(true);
        files.save(f);
        file("答辩状.pdf", "uid-r", "sha-r2", clock.now().minusMinutes(1));
        assertEquals(0, engine.sweepNewFiles());
        assertEquals(1, runsOf(a).size());
    }

    @Test
    void aLaterFileRunsAloneWithoutTheAlreadySeenOne() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        file("答辩状.pdf", "uid-a", "sha-a", clock.now().minusMinutes(5));
        assertEquals(1, engine.sweepNewFiles());

        file("补充证据.pdf", "uid-b", "sha-b", clock.now().minusMinutes(1));
        assertEquals(1, engine.sweepNewFiles());

        List<AssistantAssignmentRun> all = runsOf(a);
        assertEquals(2, all.size());
        AssistantAssignmentRun second = all.stream().max(Comparator.comparing(AssistantAssignmentRun::getId)).orElseThrow();
        List<?> triggered = (List<?>) AssignmentService.triggerView(second).get("files");
        assertEquals(1, triggered.size(), "the already-seen file is not sent again");
    }

    @Test
    void severalFilesInsideTheQuietWindowMakeOneRun() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        file("证据一.pdf", "u-1", "s-1", clock.now().minusSeconds(40));
        file("证据二.pdf", "u-2", "s-2", clock.now().minusSeconds(30));
        file("证据三.pdf", "u-3", "s-3", clock.now().minusSeconds(20));

        assertEquals(1, engine.sweepNewFiles());
        List<AssistantAssignmentRun> all = runsOf(a);
        assertEquals(1, all.size());
        Map<String, Object> trigger = AssignmentService.triggerView(all.get(0));
        assertEquals(3, ((List<?>) trigger.get("files")).size());
        assertTrue(all.get(0).getIdempotencyKey().startsWith("files:"));
    }

    @Test
    void aFileStillChangingDelaysTheWholeBatch() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        file("a.pdf", "u-a", "s-a", clock.now().minusMinutes(1));
        ProjectFile b = file("b.pdf", "u-b", "s-b", clock.now().minusMinutes(1));
        b.setUpdatedAt(clock.now().minusSeconds(5));
        files.save(b);

        assertEquals(0, engine.sweepNewFiles());
        assertTrue(runsOf(a).isEmpty());

        clock.advanceSeconds(20);
        assertEquals(1, engine.sweepNewFiles());
        assertEquals(2, ((List<?>) AssignmentService.triggerView(runsOf(a).get(0)).get("files")).size());
    }

    @Test
    void assistantFilesBlankDraftsOldFilesAndEmptyFilesAreIgnored() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        ProjectFile byAi = file("AI 写的.docx", "u-ai", "s-ai", clock.now().minusMinutes(2));
        byAi.setUserId(AssignmentOutputs.AGENT_USER_ID);
        files.save(byAi);

        ProjectFile folder = new ProjectFile();
        folder.setProjectId(PROJECT);
        folder.setIsFolder(true);
        folder.setName(com.checkba.service.AiAssistantFiles.FOLDER_NAME);
        folder.setSortOrder(0);
        folder.setUserId(USER);
        folder.setIsDeleted(false);
        folder.setCreatedAt(clock.now().minusDays(3));
        folder = files.save(folder);
        ProjectFile inside = file("计划.md", "u-in", "s-in", clock.now().minusMinutes(2));
        inside.setParentId(folder.getId());
        files.save(inside);

        ProjectFile blank = file("新建文档.docx", "u-blank", "s-blank", clock.now().minusMinutes(2));
        blank.setMetaJson(ProjectFile.BLANK_DRAFT_META);
        files.save(blank);

        ProjectFile empty = file("空.txt", "u-empty", "s-empty", clock.now().minusMinutes(2));
        empty.setFileSize(0L);
        files.save(empty);

        file("旧文件.pdf", "u-old", "s-old", clock.now().minusHours(2));   // before activation

        assertEquals(0, engine.sweepNewFiles());
        assertTrue(runsOf(a).isEmpty());
    }

    // ---------------------------------------------------------------- schedules

    @Test
    void scheduleFiresOnceAtItsTime() {
        clock.set(LocalDateTime.of(2026, 12, 16, 8, 59, 50));
        AssistantAssignment a = daily("09:00", LocalDateTime.of(2026, 12, 16, 9, 0));

        assertEquals(0, engine.fireDueSchedules());
        clock.set(LocalDateTime.of(2026, 12, 16, 9, 0));
        assertEquals(1, engine.fireDueSchedules());
        clock.advanceSeconds(20);
        assertEquals(0, engine.fireDueSchedules());

        assertEquals(1, runsOf(a).size());
        assertEquals("sched:2026-12-16T09:00", runsOf(a).get(0).getIdempotencyKey());
        assertEquals(LocalDateTime.of(2026, 12, 17, 9, 0), reload(a).getNextFireAt());
    }

    @Test
    void missedTicksWhileTheEngineWasOffProduceExactlyOneRun() {
        AssistantAssignment a = daily("09:00", LocalDateTime.of(2026, 12, 14, 9, 0));   // two days missed

        assertEquals(1, engine.fireDueSchedules());
        assertEquals(0, engine.fireDueSchedules());

        assertEquals(1, runsOf(a).size());
        LocalDateTime next = reload(a).getNextFireAt();
        assertTrue(next.isAfter(clock.now()));
        assertEquals(LocalDateTime.of(2026, 12, 17, 9, 0), next);
    }

    @Test
    void engineIsInertOutsideLocalMode() {
        AssignmentEngine off = new AssignmentEngine(assignments, runs, seen, files, service, cost, runner, outputs,
                new TransactionTemplate(transactions), false, clock, f -> shas.get(f.getId()));
        AssistantAssignment a = daily("09:00", LocalDateTime.of(2026, 12, 14, 9, 0));
        queued(a, "k1");
        assertEquals(0, off.fireDueSchedules());
        off.dispatch();
        assertTrue(runner.started.isEmpty());
    }

    // ---------------------------------------------------------------- dispatch

    @Test
    void claimIsExclusive() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = queued(a, "k1");
        assertEquals(1, runs.claim(r.getId(), clock.now()));
        assertEquals(0, runs.claim(r.getId(), clock.now()), "second claim must get nothing");

        engine.dispatch();
        assertTrue(runner.started.isEmpty(), "a row someone else claimed is never started again");
    }

    @Test
    void globalCapIsTwoAndOneRunPerAssignment() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignment b = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignment c = assignment(AssistantAssignment.SCHEDULE);
        queued(a, "a1");
        queued(a, "a2");
        queued(b, "b1");
        queued(c, "c1");

        engine.dispatch();

        assertEquals(2, runner.started.size());
        assertEquals(2, runs.countByStatus(AssistantAssignmentRun.RUNNING));
        assertEquals(1, runs.countByAssignmentIdAndStatus(a.getId(), AssistantAssignmentRun.RUNNING));
        assertEquals(1, runs.countByAssignmentIdAndStatus(b.getId(), AssistantAssignmentRun.RUNNING));

        engine.dispatch();   // still running: nothing more starts
        assertEquals(2, runner.started.size());
    }

    @Test
    void finishedRunIsHarvestedOnceWithItsEntry() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        queued(a, "k1");
        engine.dispatch();
        AssistantAssignmentRun r = runsOf(a).get(0);
        runner.polls.put(r.getId(), AssignmentRunner.Poll.finished(
                "<entry><title>本周变化</title><did>读了 3 份新文件。</did><needs>请核对第二份的金额。</needs></entry>\n# 正文"));

        engine.dispatch();
        engine.dispatch();

        AssistantAssignmentRun done = reload(r);
        assertEquals(AssistantAssignmentRun.SUCCEEDED, done.getStatus());
        assertEquals("读了 3 份新文件。", done.getDid());
        assertEquals("请核对第二份的金额。", done.getNeeds());
        assertEquals(AssistantAssignmentRun.PENDING, done.getDecision());
        assertNotNull(done.getOutputFileId());
        verify(outputs, times(1)).save(any(), any(), any(), any());
    }

    @Test
    void restartHarvestsARunWhoseConversationFinished() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = running(a, "k1", "conv-1");
        runner.polls.put(r.getId(), AssignmentRunner.Poll.finished("没有 entry 块的回答"));

        engine.recover();
        engine.dispatch();

        AssistantAssignmentRun done = reload(r);
        assertEquals(AssistantAssignmentRun.SUCCEEDED, done.getStatus());
        assertEquals(AssignmentTexts.didFallback(), done.getDid());
        verify(outputs, times(1)).save(any(), any(), any(), any());
        assertTrue(runner.started.isEmpty());
        assertTrue(engine.recovered());
    }

    @Test
    void restartWithoutAnAnswerFailsAsInterruptedAndIsNotRerun() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = running(a, "k1", "conv-1");
        runner.polls.put(r.getId(), AssignmentRunner.Poll.running());

        engine.recover();
        engine.dispatch();

        AssistantAssignmentRun failed = reload(r);
        assertEquals(AssistantAssignmentRun.FAILED, failed.getStatus());
        assertEquals(AssignmentTexts.INTERRUPTED, failed.getFailureCode());
        assertTrue(runner.started.isEmpty(), "start must not be called again after a restart");
        assertEquals(AssistantAssignment.ACTIVE, reload(a).getState());
    }

    @Test
    void noBalanceFailsAtPreflightAndPausesTheAssignment() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = queued(a, "k1");
        runner.paidAccess = new AccountException(AccountException.Kind.CONFLICT, "余额不足", "no_credits");

        engine.dispatch();

        AssistantAssignmentRun failed = reload(r);
        assertEquals(AssistantAssignmentRun.FAILED, failed.getStatus());
        assertEquals(AssignmentTexts.NO_BALANCE, failed.getFailureCode());
        assertTrue(failed.getPausedAssignment());
        assertEquals(AssistantAssignmentRun.COST_NONE, failed.getCostState());
        AssistantAssignment paused = reload(a);
        assertEquals(AssistantAssignment.PAUSED, paused.getState());
        assertEquals(AssignmentTexts.NO_BALANCE, paused.getPausedReason());
        assertTrue(runner.started.isEmpty());
    }

    @Test
    void notSignedInPausesWithItsOwnReason() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        queued(a, "k1");
        runner.paidAccess = new AccountException(AccountException.Kind.NOT_CONNECTED, "未连接");
        engine.dispatch();
        assertEquals(AssignmentTexts.NOT_SIGNED_IN, reload(a).getPausedReason());
    }

    @Test
    void monthlyCapReachedFailsPausesAndResumesNextMonth() {
        AssistantAssignment a = daily("09:00", LocalDateTime.of(2026, 12, 17, 9, 0));
        AssistantAssignmentRun spent = queued(a, "earlier");
        spent.setStatus(AssistantAssignmentRun.SUCCEEDED);
        spent.setFinishedAt(clock.now().minusDays(1));
        spent.setCostState(AssistantAssignmentRun.COST_SETTLED);
        spent.setCostMicros(6_000_000L);
        spent.setCostCurrency("USD");
        runs.save(spent);
        AssistantAssignmentRun r = queued(a, "k1");

        engine.dispatch();

        AssistantAssignmentRun failed = reload(r);
        assertEquals(AssistantAssignmentRun.FAILED, failed.getStatus());
        assertEquals(AssignmentTexts.CAP, failed.getFailureCode());
        assertTrue(failed.getPausedAssignment());
        assertEquals(AssistantAssignment.PAUSED, reload(a).getState());
        assertEquals(AssignmentTexts.CAP, reload(a).getPausedReason());
        assertTrue(runner.started.isEmpty());

        engine.fireDueSchedules();   // same month: stays paused
        assertEquals(AssistantAssignment.PAUSED, reload(a).getState());

        clock.set(LocalDateTime.of(2027, 1, 1, 0, 0, 30));
        engine.fireDueSchedules();
        AssistantAssignment resumed = reload(a);
        assertEquals(AssistantAssignment.ACTIVE, resumed.getState());
        assertNull(resumed.getPausedReason());
        assertTrue(resumed.getNextFireAt().isAfter(clock.now()));
    }

    @Test
    void modelErrorFailsTheRunButKeepsTheAssignmentActive() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        queued(a, "k1");
        engine.dispatch();
        AssistantAssignmentRun r = runsOf(a).get(0);
        runner.polls.put(r.getId(), AssignmentRunner.Poll.failed(AssignmentTexts.MODEL_ERROR, "模型暂时不可用，请稍后重试"));

        engine.dispatch();

        AssistantAssignmentRun failed = reload(r);
        assertEquals(AssistantAssignmentRun.FAILED, failed.getStatus());
        assertEquals(AssignmentTexts.MODEL_ERROR, failed.getFailureCode());
        assertFalse(failed.getPausedAssignment());
        assertEquals(AssistantAssignment.ACTIVE, reload(a).getState());
        String body = AssignmentService.entryBody(failed);
        assertTrue(body.contains("模型暂时不可用"), body);
        assertFalse(body.contains("完成了"), "a failure is never worded as done");
    }

    @Test
    void creditsRunningOutMidRunFailAsNoBalanceAndPauseLikeThePreflight() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        queued(a, "k1");
        engine.dispatch();
        AssistantAssignmentRun r = runsOf(a).get(0);
        runner.polls.put(r.getId(), AssignmentRunner.Poll.failed(AssignmentTexts.NO_BALANCE, null));

        engine.dispatch();

        AssistantAssignmentRun failed = reload(r);
        assertEquals(AssistantAssignmentRun.FAILED, failed.getStatus());
        assertEquals(AssignmentTexts.NO_BALANCE, failed.getFailureCode());
        assertTrue(failed.getPausedAssignment());
        AssistantAssignment paused = reload(a);
        assertEquals(AssistantAssignment.PAUSED, paused.getState());
        assertEquals(AssignmentTexts.NO_BALANCE, paused.getPausedReason());
    }

    @Test
    void aQuestionFromTheAssistantBecomesAFailureWithTheQuestion() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        queued(a, "k1");
        engine.dispatch();
        AssistantAssignmentRun r = runsOf(a).get(0);
        runner.polls.put(r.getId(), AssignmentRunner.Poll.needsInput("要按哪一版合同比对？"));
        engine.dispatch();
        AssistantAssignmentRun failed = reload(r);
        assertEquals(AssignmentTexts.NEEDS_INPUT, failed.getFailureCode());
        assertTrue(AssignmentService.entryBody(failed).endsWith("要按哪一版合同比对？"));
        assertEquals(AssistantAssignment.ACTIVE, reload(a).getState());
    }

    @Test
    void aRunThatDoesNotFinishIn15MinutesIsCancelled() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = running(a, "k1", "conv-1");
        r.setStartedAt(clock.now().minusMinutes(16));
        runs.save(r);
        runner.polls.put(r.getId(), AssignmentRunner.Poll.running());

        engine.dispatch();

        assertEquals(AssignmentTexts.TIMEOUT, reload(r).getFailureCode());
        assertEquals(List.of(r.getId()), runner.cancelled);
    }

    @Test
    void unknownCostIsPendingNotZero() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        queued(a, "k1");
        engine.dispatch();
        AssistantAssignmentRun r = runsOf(a).get(0);
        runner.polls.put(r.getId(), AssignmentRunner.Poll.finished("<entry><title>t</title><did>d</did></entry>body"));
        engine.dispatch();

        TokenUsage platform = new TokenUsage();
        platform.setConversationId(reload(r).getConversationId());
        platform.setModel("deepseek/deepseek-v4-flash");
        platform.setPromptTokens(1000);
        platform.setCompletionTokens(200);
        platform.setTotalTokens(1200);
        platform.setCostSource("platform");
        platform.setCost(null);
        usage.save(platform);

        cost.settle(reload(r));

        AssistantAssignmentRun after = reload(r);
        assertEquals(AssistantAssignmentRun.COST_PENDING, after.getCostState());
        Map<String, Object> view = AssignmentCost.view(after);
        assertEquals("PENDING", view.get("state"));
        assertNull(view.get("cents"), "an unknown cost is never shown as 0");
        assertTrue(cost.monthSpent(reload(a), clock.now()).pending());
    }

    @Test
    void retryCreatesExactlyOneNewRunAndIgnoresTheOldOne() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = running(a, "k1", "conv-1");
        runner.polls.put(r.getId(), AssignmentRunner.Poll.failed(AssignmentTexts.MODEL_ERROR, null));
        engine.dispatch();
        // dispatch may have started nothing else; the failed row is ours
        assertEquals(AssistantAssignmentRun.FAILED, reload(r).getStatus());

        AssistantAssignmentRun first = service.retry(r.getId(), USER);
        AssistantAssignmentRun second = service.retry(r.getId(), USER);

        assertEquals(first.getId(), second.getId());
        assertEquals("retry:" + r.getId(), first.getIdempotencyKey());
        assertEquals(r.getTriggerDetail(), first.getTriggerDetail());
        assertEquals(AssistantAssignmentRun.IGNORED, reload(r).getDecision());
        assertEquals(2, runsOf(a).size());
        assertFalse(service.canRetry(reload(r), a));
        assertThrows(IllegalArgumentException.class, () -> service.retry(first.getId(), USER),
                "only a failed run can be retried");
    }

    @Test
    void deletedAssignmentsDropTheirQueuedRuns() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        queued(a, "k1");
        service.delete(a.getId(), USER);
        engine.dispatch();
        assertTrue(runsOf(a).isEmpty());
        assertTrue(runner.started.isEmpty());
    }

    // ---------------------------------------------------------------- fakes

    static final class FakeRunner implements AssignmentRunner {
        final List<Long> started = new ArrayList<>();
        final List<Long> cancelled = new ArrayList<>();
        final Map<Long, Poll> polls = new HashMap<>();
        RuntimeException paidAccess;

        @Override public void ensurePaidAccess(Long userId) {
            if (paidAccess != null) throw paidAccess;
        }

        @Override public Started start(AssistantAssignmentRun run, AssistantAssignment assignment, String prompt) {
            assertTrue(prompt.contains(assignment.getInstruction()));
            started.add(run.getId());
            return new Started("conv-" + UUID.randomUUID(), "run-" + run.getId());
        }

        @Override public Poll poll(AssistantAssignmentRun run) {
            return polls.getOrDefault(run.getId(), Poll.running());
        }

        @Override public void cancel(AssistantAssignmentRun run) {
            cancelled.add(run.getId());
        }
    }

    static final class MutableClock extends Clock {
        private Instant instant;
        private final ZoneId zone;

        MutableClock(LocalDateTime at, ZoneId zone) {
            this.zone = zone;
            set(at);
        }

        void set(LocalDateTime at) { instant = at.atZone(zone).toInstant(); }
        void advanceSeconds(long s) { instant = instant.plusSeconds(s); }
        LocalDateTime now() { return LocalDateTime.ofInstant(instant, zone); }

        @Override public ZoneId getZone() { return zone; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return instant; }
    }
}
