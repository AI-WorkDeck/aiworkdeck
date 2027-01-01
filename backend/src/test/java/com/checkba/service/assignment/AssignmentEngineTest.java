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
import com.checkba.service.AiAssistantFiles;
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
import static org.mockito.ArgumentMatchers.anyBoolean;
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
    @Autowired jakarta.persistence.EntityManager entities;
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
        service = new AssignmentService(assignments, runs, members, projects, files, seen, cost, clock);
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

    @Test
    @org.junit.jupiter.api.DisplayName("助理 S2：负责范围收窄后，已有交办照常运行、仍归原助理（dev-board#2588）")
    void aRunGoesAheadUnderItsAssistantAfterTheScopeWasNarrowed() {
        com.checkba.service.assistant.AssistantService assistants = mock(com.checkba.service.assistant.AssistantService.class);
        com.checkba.model.entity.UserAssistant narrowed = new com.checkba.model.entity.UserAssistant();
        narrowed.setId(55L);
        narrowed.setName("诉讼助理");
        when(assistants.findForAssignment(any())).thenReturn(java.util.Optional.of(narrowed));
        when(assistants.covers(narrowed, PROJECT)).thenReturn(false);
        service.setAssistants(assistants);
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        a.setAssistantId(55L);
        a = assignments.save(a);
        file("答辩状.docx", "uid-scope", "sha-scope", clock.now().minusMinutes(5));
        assertEquals(1, engine.sweepNewFiles());
        engine.dispatch();
        assertEquals(AssistantAssignmentRun.RUNNING, runsOf(a).get(0).getStatus());
        assertEquals(List.of(runsOf(a).get(0).getId()), runner.started, "it was handed to the chat engine, not just claimed");
        assertEquals(55L, reload(a).getAssistantId());
        assertEquals(AssistantAssignment.ACTIVE, reload(a).getState());
        verify(assistants).covers(narrowed, PROJECT);
    }

    // ---------------------------------------------------------------- new files

    @Test
    @org.junit.jupiter.api.DisplayName("复审 17 跟进 G1：月上限在运行中途到了 → 一条失败回报、以 CAP_LOW 暂停；月花费回到上限以下也不自动恢复、不重跑；调高上限后这份文件读一次")
    void theCapReachedDuringARunPausesAndTheFileRunsOnceAfterTheCapIsRaised() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        file("答辩状.docx", "uid-cap", "sha-cap", clock.now().minusMinutes(5));
        assertEquals(1, engine.sweepNewFiles());
        engine.dispatch();
        AssistantAssignmentRun r = runsOf(a).get(0);
        runner.polls.put(r.getId(), AssignmentRunner.Poll.failed(AssignmentTexts.CAP_DURING_RUN, null));
        engine.dispatch();

        AssistantAssignmentRun failed = reload(r);
        assertEquals(AssistantAssignmentRun.FAILED, failed.getStatus());
        assertEquals(AssignmentTexts.CAP_DURING_RUN, failed.getFailureCode());
        assertTrue(failed.getPausedAssignment());
        assertEquals(AssignmentTexts.CAP_LOW, reload(a).getPausedReason());
        assertEquals("本月上限已到", AssignmentTexts.failureHeading(failed.getFailureCode(), null));
        assertTrue(service.entryBody(failed).contains("本月上限在这次运行中到了"), service.entryBody(failed));
        runs.updateCost(failed.getId(), AssistantAssignmentRun.COST_SETTLED, 120_000L, "USD");   // $0.12 of $5.00: well under the cap

        // The walk's loop (guard walk G1): the month is under the cap, so the late-figure resume used to lift the pause
        for (int tick = 0; tick < 5; tick++) {
            clock.advanceSeconds(3600);
            service.resumeWhenCostKnown(clock.now());
            engine.sweepNewFiles();
            engine.dispatch();
        }
        assertEquals(AssistantAssignment.PAUSED, reload(a).getState(), "not lifted by the month being under the cap");
        assertEquals(1, runsOf(a).size(), "no second run, exactly one entry");

        service.update(a.getId(), USER, null, 1000L, null);   // the lawyer raises the cap: resumes
        assertEquals(AssistantAssignment.ACTIVE, reload(a).getState());
        assertEquals(1, engine.sweepNewFiles(), "the file is read once more");
        engine.dispatch();
        assertEquals(0, engine.sweepNewFiles(), "and only once");
        assertEquals(2, runsOf(a).size());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("复审 18 R18-2：只改文字（上限不变）、调低上限、调高了却仍不够，都不解除上限暂停、不放回留着的文件；调高到够了才恢复，文件读一次")
    void onlyARaisedCapThatClearsTheBlockLiftsACapPause() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        file("答辩状.docx", "uid-edit", "sha-edit", clock.now().minusMinutes(5));
        assertEquals(1, engine.sweepNewFiles());
        engine.dispatch();
        AssistantAssignmentRun r = runsOf(a).get(0);
        runner.polls.put(r.getId(), AssignmentRunner.Poll.failed(AssignmentTexts.CAP_DURING_RUN, null));
        engine.dispatch();
        runs.updateCost(r.getId(), AssistantAssignmentRun.COST_SETTLED, 2_900_000L, "USD");   // $2.90 of $5.00
        assertEquals(AssignmentTexts.CAP_LOW, reload(a).getPausedReason());
        long held = seen.count();

        service.update(a.getId(), USER, "先出摘要、风险清单和下一步", 500L, null);   // the edit dialog sends the same cap
        assertEquals(AssistantAssignment.PAUSED, reload(a).getState(), "a text-only edit leaves the pause");
        assertEquals(AssignmentTexts.CAP_LOW, reload(a).getPausedReason());
        assertEquals(held, seen.count(), "and the held file rows");

        service.update(a.getId(), USER, null, 400L, null);   // lowered: $1.10 would be left, still not a raise
        assertEquals(AssistantAssignment.PAUSED, reload(a).getState(), "a lowered cap leaves the pause");
        assertEquals(held, seen.count());

        runs.updateCost(r.getId(), AssistantAssignmentRun.COST_SETTLED, 3_950_000L, "USD");   // the site settles $3.95
        service.update(a.getId(), USER, null, 410L, null);   // raised, but $0.15 left is under the $0.20 floor
        assertEquals(AssistantAssignment.PAUSED, reload(a).getState(), "a raise that still leaves the block stays paused");
        assertEquals(held, seen.count());
        assertEquals(0, engine.sweepNewFiles());
        assertEquals(1, runsOf(a).size());

        service.update(a.getId(), USER, null, 1000L, null);   // raised enough: resumes
        assertEquals(AssistantAssignment.ACTIVE, reload(a).getState());
        assertEquals(1, engine.sweepNewFiles(), "the held file is read once");
        engine.dispatch();
        assertEquals(0, engine.sweepNewFiles());
        assertEquals(2, runsOf(a).size());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("复审 19 跟进 4：回报的 canRetry 与界面同一条规则——上限、额度、费用未定、模型不可用、出错暂停这几类不能重试（接口也拒）；其余照常可以")
    void canRetryFollowsTheSameRuleAsTheEntry() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        String[] noRetry = {AssignmentTexts.CAP, AssignmentTexts.CAP_LOW, AssignmentTexts.CAP_UNCONFIRMED, AssignmentTexts.CAP_DURING_RUN,
                AssignmentTexts.COST_UNKNOWN, AssignmentTexts.MODEL_GONE, AssignmentTexts.NO_BALANCE, AssignmentTexts.ERROR};
        String[] retry = {AssignmentTexts.MODEL_ERROR, AssignmentTexts.EMPTY, AssignmentTexts.DRAFT_NOT_WRITTEN, AssignmentTexts.TIMEOUT,
                AssignmentTexts.INTERRUPTED, AssignmentTexts.NOT_SIGNED_IN, AssignmentTexts.NO_ACCESS, AssignmentTexts.TOO_MANY_STEPS};
        int k = 0;
        for (String code : noRetry) {
            AssistantAssignmentRun r = failedEntry(a, "nr-" + k++, code);
            assertEquals(false, service.entryView(r).get("canRetry"), code);
            assertThrows(IllegalArgumentException.class, () -> service.retry(r.getId(), USER), code + ": the API refuses it too");
        }
        for (String code : retry) {
            AssistantAssignmentRun r = failedEntry(a, "r-" + k++, code);
            assertEquals(true, service.entryView(r).get("canRetry"), code);
        }
    }

    private AssistantAssignmentRun failedEntry(AssistantAssignment a, String key, String code) {
        AssistantAssignmentRun r = queued(a, key);
        r.setStatus(AssistantAssignmentRun.FAILED);
        r.setFailureCode(code);
        r.setFinishedAt(clock.now());
        r.setDecision(AssistantAssignmentRun.PENDING);
        r.setCostState(AssistantAssignmentRun.COST_NONE);
        return runs.save(r);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("复审 19 跟进 5：暂停期间等着的文件（暂停后进来的、上限中途停下那次留着的）照样报份数")
    void filesWaitingUnderAPauseAreCounted() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        file("答辩状.docx", "uid-w1", "sha-w1", clock.now().minusMinutes(5));
        assertEquals(1, engine.sweepNewFiles());
        engine.dispatch();
        AssistantAssignmentRun r = runsOf(a).get(0);
        runner.polls.put(r.getId(), AssignmentRunner.Poll.failed(AssignmentTexts.CAP_DURING_RUN, null));
        engine.dispatch();
        assertEquals(AssignmentTexts.CAP_LOW, reload(a).getPausedReason());
        file("第2号函.docx", "uid-w2", "sha-w2", clock.now().minusMinutes(1));   // arrives while paused
        @SuppressWarnings("unchecked")
        Map<String, Object> waiting = (Map<String, Object>) service.assignmentView(reload(a)).get("waitingFiles");
        assertNotNull(waiting, "the list reports what waits under the pause");
        assertEquals(2, waiting.get("count"), "the held file and the one that came in while paused");
        assertEquals(List.of("uid-w2", "uid-w1"), waiting.get("keys"));
    }

    @Test
    @org.junit.jupiter.api.DisplayName("复审 17 跟进 G1：同一份文件，不管上一次怎么结束（上限中途停、出错、超时、没写出结果、步骤太多、中断），没有律师的动作或新的月份，引擎不再开跑第二次")
    void aFileIsNeverStartedTwiceWithoutAHumanAction() {
        String[] endings = {AssignmentTexts.CAP_DURING_RUN, AssignmentTexts.MODEL_ERROR, AssignmentTexts.EMPTY,
                AssignmentTexts.TOO_MANY_STEPS, AssignmentTexts.TIMEOUT, AssignmentTexts.INTERRUPTED};
        for (String ending : endings) {
            AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
            file("来函-" + ending + ".docx", "uid-" + ending, "sha-" + ending, clock.now().minusMinutes(5));
            assertEquals(1, engine.sweepNewFiles(), ending);
            engine.dispatch();
            AssistantAssignmentRun r = runsOf(a).get(0);
            switch (ending) {
                case AssignmentTexts.TIMEOUT -> clock.advanceSeconds(16 * 60);
                case AssignmentTexts.INTERRUPTED -> { }
                default -> runner.polls.put(r.getId(), AssignmentRunner.Poll.failed(ending, null));
            }
            if (AssignmentTexts.INTERRUPTED.equals(ending)) engine.recover();
            else engine.dispatch();
            assertEquals(AssistantAssignmentRun.FAILED, reload(r).getStatus(), ending);
            assertEquals(ending, reload(r).getFailureCode(), ending);
            runs.updateCost(r.getId(), AssistantAssignmentRun.COST_SETTLED, 10_000L, "USD");
            // Whatever lifts the pause automatically (or none was set), the file is not started again
            assignments.resumeIfPausedFor(a.getId(), AssignmentTexts.CAP_LOW, null, clock.now());
            for (int tick = 0; tick < 3; tick++) {
                clock.advanceSeconds(3600);
                service.resumeWhenCostKnown(clock.now());
                engine.sweepNewFiles();
                engine.dispatch();
            }
            assertEquals(1, runsOf(a).size(), ending + ": started once");
            assertEquals(1, runner.started.stream().filter(id -> id.equals(r.getId())).count(), ending);
            assignments.markDeleted(a.getId(), clock.now());
            files.deleteAll();   // the next instruction starts on an empty matter
        }
    }

    @Test
    @org.junit.jupiter.api.DisplayName("复审 17 跟进 G2：本月剩下的不到单次下限（$0.20）→ 不开跑、不调模型、不计费，一条回报，以 CAP_LOW 暂停；剩下的够了就照常跑")
    void tooLittleLeftThisMonthDoesNotStartARun() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        a.setCapCents(100L);
        assignments.save(a);
        AssistantAssignmentRun spent = queued(a, "earlier");
        spent.setStatus(AssistantAssignmentRun.FAILED);
        spent.setFinishedAt(clock.now().minusMinutes(30));
        spent.setFailureCode(AssignmentTexts.EMPTY);
        runs.save(spent);
        runs.updateCost(spent.getId(), AssistantAssignmentRun.COST_SETTLED, 810_000L, "USD");   // $0.81 of $1.00: $0.19 left
        file("第3号函.docx", "uid-low", "sha-low", clock.now().minusMinutes(5));
        assertEquals(1, engine.sweepNewFiles());
        engine.dispatch();

        AssistantAssignmentRun r = runsOf(a).stream().filter(x -> !x.getId().equals(spent.getId())).findFirst().orElseThrow();
        assertEquals(AssistantAssignmentRun.FAILED, r.getStatus());
        assertEquals(AssignmentTexts.CAP_LOW, r.getFailureCode());
        assertEquals(AssistantAssignmentRun.COST_NONE, r.getCostState(), "no model call, no cost");
        assertTrue(runner.started.isEmpty(), "the run was not started");
        assertEquals(AssignmentTexts.CAP_LOW, reload(a).getPausedReason());
        assertEquals("本月剩余额度不够再跑一次", AssignmentTexts.failureHeading(AssignmentTexts.CAP_LOW, null));
        assertTrue(service.entryBody(r).contains("本月剩余额度不够再跑一次，已暂停。调高上限后恢复。"), service.entryBody(r));
        service.resumeWhenCostKnown(clock.now());
        assertEquals(AssistantAssignment.PAUSED, reload(a).getState(), "not lifted automatically");
        assertThrows(IllegalArgumentException.class, () -> service.update(a.getId(), USER, null, null, AssistantAssignment.ACTIVE),
                "a hand resume with too little left says so");

        service.update(a.getId(), USER, null, 500L, null);   // raise the cap: $4.19 left
        assertEquals(AssistantAssignment.ACTIVE, reload(a).getState());
        assertEquals(1, engine.sweepNewFiles(), "the file was never started, so it is read now");
        engine.dispatch();
        assertEquals(1, runner.started.size());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("花费闸第一级：到了单次上限的运行照常收尾存稿；回报带 stoppedReadingAtLimit，「已看」那一行写明几份里读了几份")
    void aRunThatStoppedReadingIsSavedAndSaysSo() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        Long readOne = files.save(file("起诉状.docx", "u-l1", "s-l1", clock.now())).getId();
        files.save(file("租赁合同.docx", "u-l2", "s-l2", clock.now()));
        files.save(file("证据目录.docx", "u-l3", "s-l3", clock.now()));
        queued(a, "k1");
        engine.dispatch();
        AssistantAssignmentRun r = runsOf(a).get(0);
        runner.stoppedReading = true;
        runner.stoppedReason = AssignmentTexts.STOPPED_ROUNDS;
        runner.answeredModel = "Kimi K3";
        runner.reads = new com.checkba.service.ai.FileReadLedger.Reads(java.util.Set.of(readOne), java.util.Set.of());
        String tag = r.getEntryTag(), body = AssignmentPrompt.bodyTag(tag);
        runner.polls.put(r.getId(), AssignmentRunner.Poll.finished("<" + body + ">\n# 摘要\n要点。\n</" + body + ">\n<" + tag
                + "><title>摘要</title><did>读了 1 份。</did></" + tag + ">"));
        org.mockito.ArgumentCaptor<AssignmentPrompt.Entry> saved = org.mockito.ArgumentCaptor.forClass(AssignmentPrompt.Entry.class);
        engine.dispatch();

        verify(outputs).save(any(), any(), saved.capture(), any());
        assertEquals("已看：3 份文件中的 1 份（起诉状.docx）。没有查看日程和待办。", saved.getValue().basis());
        AssistantAssignmentRun done = reload(r);
        assertEquals(AssistantAssignmentRun.SUCCEEDED, done.getStatus());
        assertTrue(done.getStoppedReadingAtLimit());
        assertEquals(true, service.entryView(done).get("stoppedReadingAtLimit"));
        assertEquals("Kimi K3", service.entryView(done).get("answeredModel"), "the run names the backup model that wrote the result");
        assertEquals("ROUNDS", service.entryView(done).get("stoppedReadingReason"), "the round limit says so, not the spending limit");
        done.setStoppedReadingReason(null);   // a row from before the reason existed reads as the spending limit
        assertEquals("SPEND", service.entryView(done).get("stoppedReadingReason"));
        assertEquals(AssistantAssignment.ACTIVE, reload(a).getState(), "level 1 does not pause");
    }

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
        engine.dispatch();   // first run is running; the next new file gets its own run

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
        engine.dispatch();   // the first run is now running, so the next file gets a run of its own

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

    // ---------------------------------------------------------------- 复审 15 F15-2: one instruction failing again and again

    static final Long BROKEN_PROJECT = 99L;

    /** A NEW_FILE instruction whose every sweep throws (its project's permission lookup fails). */
    AssistantAssignment brokenInstruction() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        a.setProjectId(BROKEN_PROJECT);
        a = assignments.save(a);
        when(members.hasReadPermission(BROKEN_PROJECT, USER)).thenThrow(new IllegalStateException("lookup failed"));
        return a;
    }

    List<AssistantAssignmentRun> errorEntries(AssistantAssignment a) {
        return runsOf(a).stream().filter(r -> AssignmentTexts.ERROR.equals(r.getFailureCode())).toList();
    }

    @Test
    @org.junit.jupiter.api.DisplayName("复审 15 F15-2：连续出错计数、退避（5s/15s/45s/2min），第 5 次以 ERROR 暂停，恰好一条回报、不调模型；别的交办照常")
    void anInstructionThatKeepsFailingBacksOffThenPausesWithOneEntry() {
        AssistantAssignment broken = brokenInstruction();
        AssistantAssignment healthy = daily("09:00", clock.now().minusMinutes(1));
        long[] waits = {5, 15, 45, 120};
        for (int n = 1; n <= 4; n++) {
            engine.sweepNewFiles();
            AssistantAssignment now = reload(broken);
            assertEquals(n, now.getFailureCount());
            assertEquals(clock.now().plusSeconds(waits[n - 1]), now.getFailureRetryAt());
            engine.sweepNewFiles();   // inside the backoff: skipped, not counted, not logged
            assertEquals(n, reload(broken).getFailureCount());
            clock.advanceSeconds(waits[n - 1]);
        }
        assertEquals(AssistantAssignment.ACTIVE, reload(broken).getState());
        engine.sweepNewFiles();   // the fifth failure in a row

        AssistantAssignment paused = reload(broken);
        assertEquals(AssistantAssignment.PAUSED, paused.getState());
        assertEquals(AssignmentTexts.ERROR, paused.getPausedReason());
        List<AssistantAssignmentRun> entries = errorEntries(broken);
        assertEquals(1, entries.size());
        AssistantAssignmentRun entry = entries.get(0);
        assertEquals(AssistantAssignmentRun.FAILED, entry.getStatus());
        assertEquals(AssistantAssignmentRun.COST_NONE, entry.getCostState());
        assertTrue(entry.getPausedAssignment());
        assertNull(entry.getConversationId(), "no model call");
        assertTrue(runner.started.isEmpty());
        String body = service.entryBody(entry);
        assertEquals("这条交办出了问题，已经暂停。可以在“交办”列表里恢复；如果再次暂停，请把这条回报反馈给我们。", body);
        assertFalse(body.contains("lookup failed"), "no exception text in front of the lawyer");
        assertFalse(service.canRetry(entry, paused), "no 重试 on this entry");

        clock.advanceSeconds(600);
        engine.sweepNewFiles();
        engine.sweepNewFiles();
        assertEquals(1, errorEntries(broken).size(), "a paused instruction is not swept again");

        assertEquals(1, engine.fireDueSchedules(), "the other instruction carries on");
        assertNull(reload(healthy).getFailureCount());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("复审 15 F15-2：一次成功清掉连续出错的记录")
    void aSuccessResetsTheCount() {
        AssistantAssignment broken = brokenInstruction();
        engine.sweepNewFiles();
        clock.advanceSeconds(5);
        engine.sweepNewFiles();
        assertEquals(2, reload(broken).getFailureCount());
        org.mockito.Mockito.reset(members);
        when(members.hasReadPermission(anyLong(), anyLong())).thenReturn(true);
        when(members.isClient(anyLong(), anyLong())).thenReturn(false);
        clock.advanceSeconds(15);
        engine.sweepNewFiles();
        assertNull(reload(broken).getFailureCount());
        assertNull(reload(broken).getFailureRetryAt());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("复审 15 F15-2：重启不清零、不多出第二条回报；恢复清掉计数")
    void aRestartKeepsTheCountAndResumeClearsIt() {
        AssistantAssignment broken = brokenInstruction();
        long[] waits = {5, 15, 45};
        for (long w : waits) {
            engine.sweepNewFiles();
            clock.advanceSeconds(w);
        }
        assertEquals(3, reload(broken).getFailureCount());

        AssignmentEngine restarted = freshEngine();
        restarted.sweepNewFiles();
        assertEquals(4, reload(broken).getFailureCount(), "the count survives the restart");
        clock.advanceSeconds(120);
        restarted.sweepNewFiles();
        assertEquals(AssignmentTexts.ERROR, reload(broken).getPausedReason());
        assertEquals(1, errorEntries(broken).size());

        AssignmentEngine again = freshEngine();
        clock.advanceSeconds(300);
        again.sweepNewFiles();
        again.sweepNewFiles();
        assertEquals(1, errorEntries(broken).size(), "exactly one entry per pause across restarts");

        org.mockito.Mockito.reset(members);   // the lawyer can open the project again
        when(members.hasReadPermission(anyLong(), anyLong())).thenReturn(true);
        when(members.isClient(anyLong(), anyLong())).thenReturn(false);
        service.update(broken.getId(), USER, null, null, AssistantAssignment.ACTIVE);
        AssistantAssignment resumed = reload(broken);
        assertEquals(AssistantAssignment.ACTIVE, resumed.getState());
        assertNull(resumed.getPausedReason());
        assertNull(resumed.getFailureCount(), "resume starts the count afresh");
        assertNull(resumed.getFailureRetryAt());
    }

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

    /** The queued run is dispatched and finishes, so the next sweep may queue the next batch. */
    private AssistantAssignmentRun runAndFinish(AssistantAssignment a) {
        AssistantAssignmentRun q = runs.findByAssignmentIdAndStatus(a.getId(), AssistantAssignmentRun.QUEUED).get(0);
        engine.dispatch();
        runner.polls.put(q.getId(), AssignmentRunner.Poll.finished("读完了"));
        engine.dispatch();
        // settled like a real platform run (a submitted run with nothing recorded would hold the next one as unknown)
        runs.updateCost(q.getId(), AssistantAssignmentRun.COST_SETTLED, 10_000L, "USD");
        return reload(q);
    }

    private long queuedCount(AssistantAssignment a) {
        return runs.findByAssignmentIdAndStatus(a.getId(), AssistantAssignmentRun.QUEUED).size();
    }

    @Test
    void aBulkImportDrainsInSequenceTwentyAtATimeWithOneQueuedRun() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        for (int i = 0; i < 45; i++) file(String.format("证据%02d.pdf", i), "bulk-" + i, "sha-bulk-" + i, clock.now().minusMinutes(5));

        assertEquals(1, engine.sweepNewFiles());
        assertEquals(0, engine.sweepNewFiles(), "never a second queued run");
        assertEquals(1, queuedCount(a));
        AssistantAssignmentRun first = runAndFinish(a);
        assertEquals(20, ((List<?>) AssignmentService.triggerView(first).get("files")).size());
        assertEquals(25, AssignmentService.triggerView(first).get("waiting"));
        assertTrue(first.getTriggerDetail().contains("bulk-0\"") && first.getTriggerDetail().contains("bulk-19\""), "oldest first");
        String body = service.entryBody(first);
        assertTrue(body.contains("另有 25 份新文件排在下一次运行"), body);
        assertFalse(seen.existsByAssignmentIdAndFileUid(a.getId(), "bulk-20"), "the overflow is not marked seen");

        assertEquals(1, engine.sweepNewFiles());
        assertEquals(1, queuedCount(a));
        AssistantAssignmentRun second = runAndFinish(a);
        assertEquals(20, ((List<?>) AssignmentService.triggerView(second).get("files")).size());
        assertEquals(5, AssignmentService.triggerView(second).get("waiting"));

        assertEquals(1, engine.sweepNewFiles());
        AssistantAssignmentRun third = runAndFinish(a);
        assertEquals(5, ((List<?>) AssignmentService.triggerView(third).get("files")).size());
        assertEquals(0, AssignmentService.triggerView(third).get("waiting"));
        assertFalse(service.entryBody(third).contains("排在下一次"));

        assertEquals(0, engine.sweepNewFiles());
        assertEquals(3, runsOf(a).size());
    }

    @Test
    void aPauseInTheMiddleOfABulkImportStopsTheRestUntilResumed() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        for (int i = 0; i < 45; i++) file(String.format("证据%02d.pdf", i), "bp-" + i, "sha-bp-" + i, clock.now().minusMinutes(5));
        assertEquals(1, engine.sweepNewFiles());
        runAndFinish(a);
        assertEquals(1, engine.sweepNewFiles());   // second batch queued

        service.update(a.getId(), USER, null, null, AssistantAssignment.PAUSED);
        assertEquals(0, queuedCount(a), "pausing closes the queued run");
        assertFalse(seen.existsByAssignmentIdAndFileUid(a.getId(), "bp-20"), "its files go back to unseen");
        for (int i = 0; i < 3; i++) assertEquals(0, engine.sweepNewFiles());
        assertEquals(1, runsOf(a).size(), "nothing more runs while paused");

        service.update(a.getId(), USER, null, null, AssistantAssignment.ACTIVE);
        assertEquals(1, engine.sweepNewFiles());
        AssistantAssignmentRun next = runsOf(a).stream().filter(r -> AssistantAssignmentRun.QUEUED.equals(r.getStatus()))
                .findFirst().orElseThrow();
        assertEquals(20, ((List<?>) AssignmentService.triggerView(next).get("files")).size());
        assertEquals(5, AssignmentService.triggerView(next).get("waiting"));
        assertTrue(next.getTriggerDetail().contains("bp-20\""), "resumes with the oldest unread file");
    }

    @Test
    void filesArrivingWhileARunIsQueuedJoinIt() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        file("一.pdf", "j-1", "sj-1", clock.now().minusMinutes(5));
        assertEquals(1, engine.sweepNewFiles());
        file("二.pdf", "j-2", "sj-2", clock.now().minusMinutes(1));
        assertEquals(0, engine.sweepNewFiles());
        List<AssistantAssignmentRun> all = runsOf(a);
        assertEquals(1, all.size());
        assertEquals(2, ((List<?>) AssignmentService.triggerView(all.get(0)).get("files")).size());
        assertEquals(0, AssignmentService.triggerView(all.get(0)).get("waiting"));
    }

    @Test
    void pausingClosesQueuedRunsAndResumingPicksTheirFilesUpOnce() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        file("一.pdf", "p-1", "sp-1", clock.now().minusMinutes(5));
        assertEquals(1, engine.sweepNewFiles());

        service.update(a.getId(), USER, null, null, AssistantAssignment.PAUSED);
        assertTrue(runsOf(a).isEmpty(), "the queued run is closed, not kept for later");
        assertFalse(seen.existsByAssignmentIdAndFileUid(a.getId(), "p-1"), "its file counts as not yet seen");
        file("暂停期间.pdf", "p-2", "sp-2", clock.now().minusMinutes(2));
        assertEquals(0, engine.sweepNewFiles(), "nothing runs while paused");

        service.update(a.getId(), USER, null, null, AssistantAssignment.ACTIVE);
        assertEquals(1, engine.sweepNewFiles());
        List<AssistantAssignmentRun> all = runsOf(a);
        assertEquals(1, all.size());
        assertEquals(2, ((List<?>) AssignmentService.triggerView(all.get(0)).get("files")).size());
        assertEquals(0, engine.sweepNewFiles());
    }

    @Test
    void anUnreadableFileHoldsTheBatchAtMostAMinuteThenTheOthersRun() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        file("ok.pdf", "h-ok", "sha-ok", clock.now().minusMinutes(5));
        file("broken.pdf", "h-broken", null, clock.now().minusMinutes(5));
        assertEquals(0, engine.sweepNewFiles(), "held briefly so files that arrive together run together");
        clock.advanceSeconds(70);
        assertEquals(1, engine.sweepNewFiles());
        String detail = runsOf(a).get(0).getTriggerDetail();
        assertTrue(detail.contains("h-ok") && !detail.contains("broken.pdf"), detail);
        assertTrue(detail.contains("\"held\":[\"h-broken\"]"), "the unreadable one is noted for the entry: " + detail);
        // a later file is not held up by the broken one either
        engine.dispatch();
        file("later.pdf", "h-later", "sha-later", clock.now().minusMinutes(1));
        assertEquals(1, engine.sweepNewFiles());
    }

    @Test
    void aFileThatNeverStopsChangingDoesNotStarveTheOthers() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        file("ok.pdf", "c-ok", "sha-c-ok", clock.now().minusMinutes(5));
        ProjectFile busy = file("syncing.pdf", "c-busy", "sha-busy", clock.now().minusMinutes(5));
        for (int i = 0; i < 3; i++) {
            busy.setUpdatedAt(clock.now());
            busy.setFileSize(busy.getFileSize() + 1);
            files.save(busy);
            assertEquals(0, engine.sweepNewFiles());
            clock.advanceSeconds(20);
        }
        busy.setUpdatedAt(clock.now());
        busy.setFileSize(busy.getFileSize() + 1);
        files.save(busy);
        assertEquals(1, engine.sweepNewFiles());
        assertTrue(runsOf(a).get(0).getTriggerDetail().contains("c-ok"));
        assertFalse(runsOf(a).get(0).getTriggerDetail().contains("c-busy"));
    }

    @Test
    void afterTheClockJumpsBackAFileStillFires() {
        AssignmentDraft draft = new AssignmentDraft("新文件摘要", "先出摘要和风险清单", AssistantAssignment.NEW_FILE, null, null, null).validate();
        AssistantAssignment a = service.create(draft, PROJECT, USER, "conv", "deepseek/deepseek-v4-flash", "zh-CN");
        // the system clock was set back an hour: the new row's createdAt is before the activation time
        ProjectFile f = file("对方来函.pdf", "jump-1", "sha-jump", clock.now().minusHours(1));
        assertTrue(f.getCreatedAt().isBefore(a.getActivatedAt()));
        assertEquals(1, engine.sweepNewFiles());
    }

    @Test
    void aFutureDatedFileSettlesBySteadinessNotByItsTimestamp() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        file("来自快一小时的电脑.pdf", "future-1", "sha-future", clock.now().plusHours(1));
        assertEquals(0, engine.sweepNewFiles());
        clock.advanceSeconds(20);
        assertEquals(1, engine.sweepNewFiles(), "unchanged for 15 real seconds counts as settled");
        assertEquals(1, runsOf(a).size());
    }

    @Test
    void recoveryKitsAndMappingFilesNeverTrigger() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        ProjectFile mapping = file("映射表.xlsx", "s-map", "sha-map", clock.now().minusMinutes(5));
        mapping.setSensitiveMapping(true);
        files.save(mapping);
        file("合同.awd-recovery", "s-kit", "sha-kit", clock.now().minusMinutes(5));
        assertEquals(0, engine.sweepNewFiles());
        assertTrue(runsOf(a).isEmpty());
    }

    @Test
    void theSchedulerDoesNotResurrectAnInstructionDeletedMeanwhile() {
        AssistantAssignment a = daily("09:00", clock.now().minusMinutes(5));
        AssistantAssignmentRepository racing = mock(AssistantAssignmentRepository.class,
                org.mockito.AdditionalAnswers.delegatesTo(assignments));
        doAnswer(inv -> {
            List<AssistantAssignment> stale = assignments.findByStateAndTriggerTypeAndNextFireAtLessThanEqual(
                    inv.getArgument(0), inv.getArgument(1), inv.getArgument(2));
            service.delete(a.getId(), USER);   // the lawyer deletes it while the tick holds the stale row
            return stale;
        }).when(racing).findByStateAndTriggerTypeAndNextFireAtLessThanEqual(any(), any(), any());
        AssignmentEngine raced = new AssignmentEngine(racing, runs, seen, files, service, cost, runner, outputs,
                new TransactionTemplate(transactions), true, clock, f -> shas.get(f.getId()));

        assertEquals(0, raced.fireDueSchedules());
        assertEquals(AssistantAssignment.DELETED, reload(a).getState());
        assertTrue(runsOf(a).isEmpty());
    }

    @Test
    void aCapPauseClosesTheOtherQueuedRuns() {
        AssistantAssignment a = daily("09:00", LocalDateTime.of(2026, 12, 17, 9, 0));
        AssistantAssignmentRun spent = queued(a, "earlier");
        spent.setStatus(AssistantAssignmentRun.SUCCEEDED);
        spent.setFinishedAt(clock.now().minusDays(1));
        spent.setCostState(AssistantAssignmentRun.COST_SETTLED);
        spent.setCostMicros(6_000_000L);
        spent.setCostCurrency("USD");
        runs.save(spent);
        AssistantAssignmentRun first = queued(a, "sched:1");
        AssistantAssignmentRun second = queued(a, "sched:2");

        engine.dispatch();

        assertEquals(AssistantAssignmentRun.FAILED, reload(first).getStatus());
        assertTrue(runs.findById(second.getId()).isEmpty(), "the backlog is closed when the cap pauses it");
        assertTrue(runner.started.isEmpty());
    }

    @Test
    void quittingAfterSubmittingKeepsTheCostUnknownNotNone() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = queued(a, "k1");
        runner.startFailure = new IllegalStateException("app closing");
        engine.dispatch();
        AssistantAssignmentRun failed = reload(r);
        assertEquals(AssignmentTexts.START_FAILED, failed.getFailureCode());
        assertNotNull(failed.getConversationId(), "the conversation was stored before submitting");
        assertEquals(AssistantAssignmentRun.COST_PENDING, failed.getCostState(), "maybe billed: settle it, do not show 0");

        // a run left RUNNING with a stored conversation, no answer: interrupted, pending inbox withdrawn, cost pending
        AssistantAssignmentRun left = running(a, "k2", "conv-left");
        engine.recover();
        AssistantAssignmentRun interrupted = reload(left);
        assertEquals(AssignmentTexts.INTERRUPTED, interrupted.getFailureCode());
        assertEquals(AssistantAssignmentRun.COST_PENDING, interrupted.getCostState());
        assertTrue(runner.cancelled.contains(left.getId()));
    }

    /** PR review of dev-board#2715: a quota reservation before the refusal would be spent on nothing. */
    @Test
    void aMatterWithoutAnOwnerStopsTheRunBeforeAnythingIsReserved() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = queued(a, "k1");
        ProjectRepository gone = mock(ProjectRepository.class);
        when(gone.countWithoutOwner(PROJECT)).thenReturn(1L);
        var guard = new com.checkba.service.ProjectOwnershipGuard(gone, new org.springframework.mock.env.MockEnvironment());
        doAnswer(inv -> { guard.requireWritable(inv.getArgument(0)); return null; }).when(members).requireActiveOwner(anyLong());
        engine.dispatch();
        AssistantAssignmentRun failed = reload(r);
        assertEquals(AssistantAssignmentRun.FAILED, failed.getStatus());
        assertEquals("NO_OWNER", failed.getFailureCode());
        assertEquals(AssistantAssignment.PAUSED, reload(a).getState());
        assertEquals("NO_OWNER", reload(a).getPausedReason());
        assertTrue(runner.started.isEmpty() && runner.issued.isEmpty());
        verify(cost, never()).capBlock(any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            AssignmentTexts.MODEL_GONE, AssignmentTexts.NO_ACCESS, AssignmentTexts.NOT_SIGNED_IN, AssignmentTexts.NO_BALANCE,
            AssignmentTexts.MODEL_ERROR, AssignmentTexts.INTERRUPTED})
    @org.junit.jupiter.api.DisplayName("走查 B2：会话已开、模型请求一次都没发出去就失败 → 立刻记不计费（NONE），不挂「结算中」、不挡上限闸")
    void aRunThatNeverCalledTheModelClosesAsNone(String code) {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = running(a, "k1", "conv-precall");
        runner.sent.put("conv-precall", false);
        runner.polls.put(r.getId(), AssignmentRunner.Poll.failed(code, null));
        engine.dispatch();
        AssistantAssignmentRun failed = reload(r);
        assertEquals(AssistantAssignmentRun.FAILED, failed.getStatus());
        assertEquals(AssistantAssignmentRun.COST_NONE, failed.getCostState(), code);
        assertTrue(runner.released.contains(r.getId()));
        assertNull(cost.capBlock(reload(a), clock.now()), "nothing unknown is left to block the next run");
    }

    @Test
    @org.junit.jupiter.api.DisplayName("走查 B2：发过请求、或不知道发没发（重启之后）→ 仍按结算中")
    void aRunThatCalledTheModelOrMayHaveStaysPending() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun called = running(a, "k1", "conv-called");
        runner.sent.put("conv-called", true);
        runner.polls.put(called.getId(), AssignmentRunner.Poll.failed(AssignmentTexts.MODEL_ERROR, null));
        AssistantAssignmentRun unknown = running(a, "k2", "conv-unknown");
        runner.polls.put(unknown.getId(), AssignmentRunner.Poll.failed(AssignmentTexts.MODEL_ERROR, null));
        engine.dispatch();
        assertEquals(AssistantAssignmentRun.COST_PENDING, reload(called).getCostState());
        assertEquals(AssistantAssignmentRun.COST_PENDING, reload(unknown).getCostState());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("走查 B2：会话已存、提交时抛错且没发出请求 → 撤掉提交，记不计费")
    void aStartThatThrowsBeforeAnyModelCallIsWithdrawnAndCostsNothing() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = queued(a, "k1");
        runner.startFailure = new IllegalStateException("inbox refused");
        runner.sentByDefault = false;
        engine.dispatch();
        AssistantAssignmentRun failed = reload(r);
        assertEquals(AssignmentTexts.START_FAILED, failed.getFailureCode());
        assertNotNull(failed.getConversationId());
        assertEquals(AssistantAssignmentRun.COST_NONE, failed.getCostState());
        assertTrue(runner.cancelled.contains(r.getId()), "a submission that may have landed is withdrawn");
    }

    @Test
    void harvestingAgainAfterACrashReusesTheSavedOutput() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = running(a, "k1", "conv-crash");
        ProjectFile saved = file("周报 2026-12-16 0950.docx", "out-1", "sha-out", clock.now().minusMinutes(1));
        r.setOutputFileId(saved.getId());   // saved before the app quit; status was never set
        runs.save(r);
        runner.polls.put(r.getId(), AssignmentRunner.Poll.finished("<entry><title>周报</title><did>列了进展。</did></entry>正文"));

        engine.recover();

        org.mockito.Mockito.verify(outputs, org.mockito.Mockito.never()).save(any(), any(), any(), any());
        AssistantAssignmentRun done = reload(r);
        assertEquals(AssistantAssignmentRun.SUCCEEDED, done.getStatus());
        assertEquals(saved.getId(), done.getOutputFileId());
    }

    @Test
    void deletingNeverRemovesARunThatWasClaimedMeanwhile() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = queued(a, "k1");
        AssistantAssignmentRunRepository racing = mock(AssistantAssignmentRunRepository.class,
                org.mockito.AdditionalAnswers.delegatesTo(runs));
        doAnswer(inv -> {
            List<AssistantAssignmentRun> list = runs.findByAssignmentIdAndStatus(inv.getArgument(0), inv.getArgument(1));
            runs.claim(r.getId(), clock.now());   // the engine claims it while delete holds the stale list
            return list;
        }).when(racing).findByAssignmentIdAndStatus(any(), any());
        doAnswer(inv -> {
            runs.claim(r.getId(), clock.now());   // the engine claims it just before the delete statement runs
            return runs.deleteQueued(inv.getArgument(0));
        }).when(racing).deleteQueued(any());
        AssignmentService raced = new AssignmentService(assignments, racing, members, projects, files, seen, cost, clock);

        raced.delete(a.getId(), USER);

        assertTrue(runs.findById(r.getId()).isPresent(), "a running (maybe billed) run keeps its row");
        assertEquals(AssistantAssignmentRun.RUNNING, reload(r).getStatus());
    }

    @Test
    void aUserEditDoesNotUndoAnEnginePauseThatHappenedMeanwhile() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        AssistantAssignmentRepository racing = mock(AssistantAssignmentRepository.class,
                org.mockito.AdditionalAnswers.delegatesTo(assignments));
        boolean[] once = {true};
        doAnswer(inv -> {
            var found = assignments.findById(inv.getArgument(0));
            if (once[0]) {
                once[0] = false;
                clock.advanceSeconds(1);
                assignments.pauseIfActive(a.getId(), AssignmentTexts.CAP, clock.now());   // the engine pauses for the cap
            }
            return found;
        }).when(racing).findById(any());
        AssignmentService raced = new AssignmentService(racing, runs, members, projects, files, seen, cost, clock);

        raced.update(a.getId(), USER, "只出摘要", null, null);

        AssistantAssignment now = reload(a);
        assertEquals("只出摘要", now.getInstruction(), "the lawyer's edit is kept");
        assertEquals(AssistantAssignment.PAUSED, now.getState(), "and the engine's pause is not undone");
        assertEquals(AssignmentTexts.CAP, now.getPausedReason());
    }

    @Test
    void pausingWhileFilesAreBeingHashedWritesNoRun() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        file("一.pdf", "hp-1", "sha-hp-1", clock.now().minusMinutes(5));
        AssignmentEngine pausing = new AssignmentEngine(assignments, runs, seen, files, service, cost, runner, outputs,
                new TransactionTemplate(transactions), true, clock, f -> {
                    service.update(a.getId(), USER, null, null, AssistantAssignment.PAUSED);
                    return shas.get(f.getId());
                });
        assertEquals(0, pausing.sweepNewFiles());
        assertTrue(runsOf(a).isEmpty());
        assertFalse(seen.existsByAssignmentIdAndFileUid(a.getId(), "hp-1"), "the file is not marked seen either");
    }

    @Test
    void aScheduledInstructionNeverGetsASecondCatchUpRun() {
        AssistantAssignment a = daily("09:00", LocalDateTime.of(2026, 12, 14, 9, 0));
        queued(a, "sched:2026-12-14T09:00");   // Monday's run never started before the app closed
        a.setNextFireAt(LocalDateTime.of(2026, 12, 15, 9, 0));
        assignments.save(a);

        assertEquals(0, engine.fireDueSchedules());
        assertEquals(1, runsOf(a).size());
        assertTrue(reload(a).getNextFireAt().isAfter(clock.now()), "the schedule still moves on");
    }

    @Test
    void aFailedStartupRecoveryIsRetriedByTheNextTick() throws Exception {
        AssistantAssignmentRunRepository flaky = mock(AssistantAssignmentRunRepository.class,
                org.mockito.AdditionalAnswers.delegatesTo(runs));
        int[] calls = {0};
        doAnswer(inv -> {
            if (calls[0]++ == 0) throw new org.springframework.dao.DataAccessResourceFailureException("db not ready");
            return runs.findByStatus(inv.getArgument(0));
        }).when(flaky).findByStatus(any());
        AssignmentEngine e = new AssignmentEngine(assignments, flaky, seen, files, service, cost, runner, outputs,
                new TransactionTemplate(transactions), true, clock, f -> shas.get(f.getId()));
        assertThrows(RuntimeException.class, e::recover);
        assertFalse(e.recovered());

        e.dispatchTick();
        for (int i = 0; i < 100 && !e.recovered(); i++) Thread.sleep(20);
        assertTrue(e.recovered(), "the tick retries recovery instead of leaving the engine off");
    }

    @Test
    void recoveryKeepsARealFailureReasonAndPauses() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = running(a, "k1", "conv-quota");
        runner.polls.put(r.getId(), AssignmentRunner.Poll.failed(AssignmentTexts.NO_BALANCE, null));
        engine.recover();
        assertEquals(AssignmentTexts.NO_BALANCE, reload(r).getFailureCode());
        assertEquals(AssistantAssignment.PAUSED, reload(a).getState());
        assertEquals(AssignmentTexts.NO_BALANCE, reload(a).getPausedReason());
    }

    @Test
    void signedOutMidRunPausesWithItsOwnReason() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = running(a, "k1", "conv-out");
        runner.polls.put(r.getId(), AssignmentRunner.Poll.failed(AssignmentTexts.NOT_SIGNED_IN, null));
        engine.dispatch();
        assertEquals(AssistantAssignment.PAUSED, reload(a).getState());
        assertEquals(AssignmentTexts.NOT_SIGNED_IN, reload(a).getPausedReason());
    }

    @Test
    void aModelThatIsGonePausesAndResumingUsesTheDefault() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = running(a, "k1", "conv-model");
        runner.polls.put(r.getId(), AssignmentRunner.Poll.failed(AssignmentTexts.MODEL_GONE, null));
        engine.dispatch();
        assertEquals(AssignmentTexts.MODEL_GONE, reload(a).getPausedReason());
        assertEquals("PAUSED/MODEL_GONE", service.assignmentView(reload(a)).get("state") + "/" + service.assignmentView(reload(a)).get("pausedReason"));
        String body = service.entryBody(reload(r));
        assertTrue(body.contains("恢复") && !body.contains("模型列表"), body);
        assertTrue(reload(r).getPausedAssignment(), "the entry says the instruction is paused");

        service.update(a.getId(), USER, null, null, AssistantAssignment.ACTIVE);
        assertEquals(AssistantAssignment.ACTIVE, reload(a).getState());
        assertNull(reload(a).getModelId(), "resume falls back to the current default model");
    }

    @Test
    void theRunTimeoutCountsRealMinutesAcrossADaylightSavingJump() {
        ZoneId ny = ZoneId.of("America/New_York");
        MutableClock nyClock = new MutableClock(LocalDateTime.of(2027, 3, 14, 3, 0), ny);   // just after spring-forward
        AssignmentEngine e = new AssignmentEngine(assignments, runs, seen, files, service, cost, runner, outputs,
                new TransactionTemplate(transactions), true, nyClock, f -> shas.get(f.getId()));
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = running(a, "k1", "conv-dst");
        r.setStartedAt(LocalDateTime.of(2027, 3, 14, 1, 58));   // two real minutes ago
        runs.save(r);
        e.dispatch();
        assertEquals(AssistantAssignmentRun.RUNNING, reload(r).getStatus(), "2 real minutes is not a 15-minute timeout");
        assertTrue(runner.cancelled.isEmpty());
    }

    @Test
    void filesOfARunThatFailedOnTheCapAreReadOnceAfterResume() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        AssistantAssignmentRun spent = queued(a, "earlier");
        spent.setStatus(AssistantAssignmentRun.SUCCEEDED);
        spent.setFinishedAt(clock.now().minusHours(2));
        spent.setCostState(AssistantAssignmentRun.COST_SETTLED);
        spent.setCostMicros(6_000_000L);
        spent.setCostCurrency("USD");
        runs.save(spent);
        file("鉴定申请书.docx", "cap-1", "sha-cap-1", clock.now().minusMinutes(5));
        assertEquals(1, engine.sweepNewFiles());
        engine.dispatch();   // fails on the cap and pauses
        assertEquals(AssistantAssignment.PAUSED, reload(a).getState());

        service.update(a.getId(), USER, null, 5000L, null);   // the lawyer raises the cap: auto-resume
        assertEquals(AssistantAssignment.ACTIVE, reload(a).getState());
        assertEquals(1, engine.sweepNewFiles(), "the unread file is picked up once");
        assertEquals(0, engine.sweepNewFiles());
    }

    @Test
    void aRunFinishedBeforeARestartIsHarvestedWithItsStoredEntryTag() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = running(a, "k1", "conv-restart");
        String previousProcessTag = "entry-0a1b2c3d-000000000000";   // signed with the old process's key
        r.setEntryTag(previousProcessTag);
        runs.save(r);
        runner.polls.put(r.getId(), AssignmentRunner.Poll.finished("# 正文\n<" + previousProcessTag + "><title>本周进展</title>"
                + "<did>读了 2 份文件，列出 1 处风险。</did></" + previousProcessTag + ">"));

        engine.recover();

        AssistantAssignmentRun done = reload(r);
        assertEquals(AssistantAssignmentRun.SUCCEEDED, done.getStatus());
        assertEquals("读了 2 份文件，列出 1 处风险。", done.getDid());
        assertEquals("本周进展", done.getTitle());
    }

    @Test
    void theEntryTagIsStoredBeforeTheRunStartsAndUsedInThePrompt() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = queued(a, "k1");
        engine.dispatch();
        String tag = reload(r).getEntryTag();
        assertNotNull(tag);
        assertTrue(runner.lastPrompt.contains("<" + tag + ">"), "the prompt asks for the stored tag");
    }

    @Test
    void aScheduledRunsFileListLeavesOutRecoveryKitsAndMappingFiles() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        file("起诉状.pdf", "sch-1", "sha-sch-1", clock.now().minusDays(1));
        ProjectFile mapping = file("脱敏映射表.xlsx", "sch-2", "sha-sch-2", clock.now().minusDays(1));
        mapping.setSensitiveMapping(true);
        files.save(mapping);
        file("合同.awd-recovery", "sch-3", "sha-sch-3", clock.now().minusDays(1));
        queued(a, "sched:x");
        engine.dispatch();
        assertTrue(runner.lastPrompt.contains("起诉状.pdf"), runner.lastPrompt);
        assertFalse(runner.lastPrompt.contains("脱敏映射表"), runner.lastPrompt);
        assertFalse(runner.lastPrompt.contains(".awd-recovery"), runner.lastPrompt);
    }

    @Test
    void aFailureThatPausesWritesTheRunRowOnce() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = running(a, "k1", "conv-once");
        runner.polls.put(r.getId(), AssignmentRunner.Poll.failed(AssignmentTexts.NO_BALANCE, null));
        AssistantAssignmentRunRepository counting = mock(AssistantAssignmentRunRepository.class,
                org.mockito.AdditionalAnswers.delegatesTo(runs));
        AssignmentEngine e = new AssignmentEngine(assignments, counting, seen, files, service, cost, runner, outputs,
                new TransactionTemplate(transactions), true, clock, f -> shas.get(f.getId()));
        e.dispatch();
        verify(counting, times(1)).save(any());   // no second full-row write that could undo a settle / ignore / retry
        assertTrue(reload(r).getPausedAssignment());
        assertEquals(AssistantAssignment.PAUSED, reload(a).getState());
    }

    @Test
    void twoEditsAtTheSameInstantBothSurvive() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        AssistantAssignmentRepository racing = mock(AssistantAssignmentRepository.class,
                org.mockito.AdditionalAnswers.delegatesTo(assignments));
        boolean[] once = {true};
        doAnswer(inv -> {
            var found = assignments.findById(inv.getArgument(0));
            if (once[0]) {
                once[0] = false;
                service.update(a.getId(), USER, "只出摘要", null, null);   // another edit, same clock instant
            }
            return found;
        }).when(racing).findById(any());
        AssignmentService raced = new AssignmentService(racing, runs, members, projects, files, seen, cost, clock);

        raced.update(a.getId(), USER, null, 800L, null);

        AssistantAssignment now = reload(a);
        assertEquals("只出摘要", now.getInstruction(), "the other edit is not overwritten");
        assertEquals(800L, now.getCapCents());
    }

    @Test
    void resumingByHandAcceptsTheUnknownCostAndTheSameRunNeverPausesItAgain() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        // a submitted run that recorded nothing and has no gateway answer yet (well inside the hour)
        AssistantAssignmentRun cut = running(a, "k-cut", "conv-cut");
        cut.setStatus(AssistantAssignmentRun.FAILED);
        cut.setFinishedAt(clock.now().minusMinutes(5));
        runs.save(cut);
        AssistantAssignmentRun next = queued(a, "k-next");
        engine.dispatch();
        assertEquals(AssistantAssignment.PAUSED, reload(a).getState());
        assertEquals(AssignmentTexts.COST_UNKNOWN, reload(a).getPausedReason());

        service.update(a.getId(), USER, null, null, AssistantAssignment.ACTIVE);   // the lawyer resumes now

        assertEquals(AssistantAssignment.ACTIVE, reload(a).getState());
        assertTrue(reload(cut).getCostAccepted(), "the acceptance is recorded on the run");
        AssistantAssignmentRun again = queued(a, "k-again");
        engine.dispatch();
        assertEquals(AssistantAssignment.ACTIVE, reload(a).getState(), "the same unknown run does not pause it again");
        assertTrue(runner.started.contains(again.getId()));
        assertEquals(AssistantAssignmentRun.FAILED, reload(next).getStatus());
    }

    /** A finished, submitted run that recorded nothing and that the gateway never answers for. */
    private AssistantAssignmentRun unconfirmedRun(AssistantAssignment a, String key, LocalDateTime finished) {
        AssistantAssignmentRun r = running(a, key, "conv-" + key);
        r.setStatus(AssistantAssignmentRun.FAILED);
        r.setFinishedAt(finished);
        return runs.save(r);
    }

    @Test
    void withCostReportingDownAllMonthAnHourlyInstructionStopsAfterFiveUnconfirmedRuns() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);   // cap $5.00 -> stand-in $1.00 a run
        int started = 0;
        for (int hour = 0; hour < 48 && AssistantAssignment.ACTIVE.equals(reload(a).getState()); hour++) {
            AssistantAssignmentRun q = queued(a, "h" + hour);
            engine.dispatch();
            if (runner.started.contains(q.getId())) {
                started++;
                // the run ends with nothing recorded; the gateway never answers
                AssistantAssignmentRun done = reload(q);
                done.setStatus(AssistantAssignmentRun.FAILED);
                done.setFinishedAt(clock.now());
                runs.save(done);
            }
            clock.advanceSeconds(3_600 + 120);   // an hour later: the 1-hour rule accepts it
            service.resumeWhenCostKnown(clock.now());
        }
        assertEquals(5, started, "five unconfirmed runs at a fifth of the cap each, then the cap holds");
        AssistantAssignment paused = reload(a);
        assertEquals(AssistantAssignment.PAUSED, paused.getState());
        assertEquals(AssignmentTexts.CAP, paused.getPausedReason());
        Map<String, Object> view = service.assignmentView(paused);
        @SuppressWarnings("unchecked") Map<String, Object> spent = (Map<String, Object>) view.get("spentMonth");
        assertEquals(5, spent.get("unconfirmedRuns"));
        assertEquals(true, spent.get("capReachedWithUnconfirmed"));
        AssistantAssignmentRun last = runsOf(a).stream().filter(r -> AssignmentTexts.CAP_UNCONFIRMED.equals(r.getFailureCode()))
                .findFirst().orElseThrow();
        String body = service.entryBody(last);
        assertTrue(body.contains("含 5 次未确认的运行") && body.contains("调高上限"), body);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("因上限暂停、本月合计只有结算中的 token 估算 → capReachedWithUnconfirmed；只有已结算的 → 否；调高上限照常恢复")
    void capReachedOnPendingEstimatesSaysSoAndRaisingTheCapResumes() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);   // $5.00 cap
        a.setState(AssistantAssignment.PAUSED);
        a.setPausedReason(AssignmentTexts.CAP);
        a = assignments.save(a);

        // only pending token estimates in the month: $6.00, no stand-ins
        doReturn(new AssignmentCost.Money(600, "USD", true, true, false, 0)).when(cost).monthSpent(any(), any());
        @SuppressWarnings("unchecked") Map<String, Object> pending =
                (Map<String, Object>) service.assignmentView(reload(a)).get("spentMonth");
        assertEquals(0, pending.get("unconfirmedRuns"));
        assertEquals(true, pending.get("capReachedWithUnconfirmed"));

        // only settled runs: the same total is a real figure
        doReturn(new AssignmentCost.Money(600, "USD", false, false, false, 0)).when(cost).monthSpent(any(), any());
        @SuppressWarnings("unchecked") Map<String, Object> settled =
                (Map<String, Object>) service.assignmentView(reload(a)).get("spentMonth");
        assertEquals(false, settled.get("capReachedWithUnconfirmed"));

        // raising the cap above the pending estimates resumes it
        doReturn(new AssignmentCost.Money(600, "USD", true, true, false, 0)).when(cost).monthSpent(any(), any());
        service.update(a.getId(), USER, null, 1000L, null);
        assertEquals(AssistantAssignment.ACTIVE, reload(a).getState());
    }

    @Test
    void aLateFigureReplacesTheStandIn() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = unconfirmedRun(a, "late", clock.now().minusHours(2));
        runs.markCostAccepted(r.getId());
        assertEquals(100, cost.monthSpent(a, clock.now()).cents(), "a fifth of the $5.00 cap stands in");
        runs.updateCost(r.getId(), AssistantAssignmentRun.COST_SETTLED, 230_000L, "USD");   // $0.23 arrives
        AssignmentCost.Money m = cost.monthSpent(a, clock.now());
        assertEquals(23, m.cents());
        assertEquals(0, m.unconfirmedRuns());
    }

    @Test
    void handResumeWhileTheGatewayReportsPendingResumesAndCountsTheStandIn() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = unconfirmedRun(a, "pend", clock.now().minusMinutes(5));
        queued(a, "next");
        engine.dispatch();
        assertEquals(AssignmentTexts.COST_UNKNOWN, reload(a).getPausedReason());

        service.update(a.getId(), USER, null, null, AssistantAssignment.ACTIVE);

        assertEquals(AssistantAssignment.ACTIVE, reload(a).getState());
        assertTrue(reload(r).getCostAccepted());
        assertEquals(1, cost.monthSpent(a, clock.now()).unconfirmedRuns());
        AssistantAssignmentRun again = queued(a, "again");
        engine.dispatch();
        assertTrue(runner.started.contains(again.getId()), "stays resumed through the next trigger");
    }

    @Test
    void quittingWithARunInFlightReturnsAtOnceAndTheEngineStops() throws Exception {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = running(a, "k1", "conv-flight");
        java.util.concurrent.CountDownLatch never = new java.util.concurrent.CountDownLatch(1);
        FakeRunner stuck = new FakeRunner() {
            @Override public void cancel(AssistantAssignmentRun run) {
                try { never.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }   // the turn never ends
            }
        };
        stuck.polls.put(r.getId(), AssignmentRunner.Poll.finished("迟到的回答"));
        AssignmentEngine e = new AssignmentEngine(assignments, runs, seen, files, service, cost, stuck, outputs,
                new TransactionTemplate(transactions), true, clock, f -> shas.get(f.getId()));

        long t0 = System.nanoTime();
        e.onContextClosed();
        assertTrue(System.nanoTime() - t0 < 1_000_000_000L, "context close does not wait on the run");

        e.dispatch();          // a tick that slipped in after close does nothing
        e.sweepNewFiles();
        e.fireDueSchedules();
        assertEquals(AssistantAssignmentRun.RUNNING, reload(r).getStatus(), "left for recover() at next start");
        org.mockito.Mockito.verify(outputs, org.mockito.Mockito.never()).save(any(), any(), any(), any());
        never.countDown();
    }

    @Test
    void raisingTheCapAfterFiveUnconfirmedRunsResumesTheInstruction() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);   // $5.00 cap
        for (int i = 0; i < 5; i++) {
            AssistantAssignmentRun u = unconfirmedRun(a, "u" + i, clock.now().minusHours(2));
            runs.markCostAccepted(u.getId());
        }
        queued(a, "next");
        engine.dispatch();
        assertEquals(AssignmentTexts.CAP, reload(a).getPausedReason());

        service.update(a.getId(), USER, null, 1000L, null);   // raise to $10.00

        assertEquals(AssistantAssignment.ACTIVE, reload(a).getState(), "stand-ins were fixed at $1.00 each, so $5.00 < $10.00");
        assertEquals(500, cost.monthSpent(a, clock.now()).cents());
    }

    @Test
    void aRefusedHandResumeShowsTheCapAsTheReason() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        for (int i = 0; i < 4; i++) {
            AssistantAssignmentRun u = unconfirmedRun(a, "c" + i, clock.now().minusHours(2));
            runs.markCostAccepted(u.getId());
        }
        unconfirmedRun(a, "c-fresh", clock.now().minusMinutes(5));   // the fifth, not yet accepted
        queued(a, "next");
        engine.dispatch();
        assertEquals(AssignmentTexts.COST_UNKNOWN, reload(a).getPausedReason());

        assertThrows(IllegalArgumentException.class,
                () -> service.update(a.getId(), USER, null, null, AssistantAssignment.ACTIVE));
        AssistantAssignment after = reload(a);
        assertEquals(AssistantAssignment.PAUSED, after.getState());
        assertEquals(AssignmentTexts.CAP, after.getPausedReason(), "the list shows what actually blocks it");
    }

    @Test
    void theEntryViewCarriesTheNumberOfFilesWaitingForTheNextRun() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        for (int i = 0; i < 23; i++) file("件" + i + ".pdf", "w-" + i, "sha-w-" + i, clock.now().minusMinutes(5));
        assertEquals(1, engine.sweepNewFiles());
        AssistantAssignmentRun r = runsOf(a).get(0);
        assertEquals(3, service.entryView(r).get("waitingFiles"));
    }

    @Test
    void capErrorsNameTheCurrency() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.update(a.getId(), USER, null, 50L, null));
        assertTrue(e.getMessage().contains("$1") && e.getMessage().contains("$10,000"), e.getMessage());
    }

    @Test
    void aRowInsideTheAssistantFolderNeverTriggersWhoeverOwnsItAndAtAnyDepth() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        ProjectFile root = folderRow(AiAssistantFiles.FOLDER_NAME, null);
        ProjectFile sub = folderRow("交办", root.getId());
        ProjectFile watcherRow = file("本案进展简报 2026-12-18 0746.docx", "w-blank", "sha-blank", clock.now().minusMinutes(5));
        watcherRow.setParentId(sub.getId());
        files.save(watcherRow);   // user-owned, no marker: what the folder watcher adds
        ProjectFile orphan = file("草稿.docx", "w-orphan", "sha-orphan", clock.now().minusMinutes(5));
        orphan.setFilePath("projects/7/AI Assistant Files/交办/草稿.docx");   // parent chain missing, path still says where it is
        files.save(orphan);
        assertEquals(0, engine.sweepNewFiles());
        assertTrue(runsOf(a).isEmpty());
    }

    private ProjectFile folderRow(String name, Long parent) {
        ProjectFile f = new ProjectFile();
        f.setProjectId(PROJECT);
        f.setIsFolder(true);
        f.setName(name);
        f.setParentId(parent);
        f.setSortOrder(0);
        f.setUserId(USER);
        f.setCreatedAt(clock.now().minusDays(1));
        f.setUpdatedAt(clock.now().minusDays(1));
        f.setIsDeleted(false);
        return files.save(f);
    }

    // ---------------------------------------------------------------- dispatch

    @Test
    void claimIsExclusive() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = queued(a, "k1");
        // someone else claims the row between the engine listing it as QUEUED and claiming it
        AssistantAssignmentRunRepository racing = mock(AssistantAssignmentRunRepository.class,
                org.mockito.AdditionalAnswers.delegatesTo(runs));
        doAnswer(inv -> {
            runs.claim(inv.getArgument(0), inv.getArgument(1));
            return runs.claim(inv.getArgument(0), inv.getArgument(1));
        }).when(racing).claim(any(), any());
        AssignmentEngine raced = new AssignmentEngine(assignments, racing, seen, files, service, cost, runner, outputs,
                new TransactionTemplate(transactions), true, clock, f -> shas.get(f.getId()));

        raced.dispatch();

        assertTrue(runner.started.isEmpty(), "a row someone else claimed is never started by this engine");
        assertEquals(0, runs.claim(r.getId(), clock.now()), "second claim must get nothing");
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
        String tag = r.getEntryTag();   // the tag stored at start is the only one accepted
        runner.polls.put(r.getId(), AssignmentRunner.Poll.finished("# 正文\n<" + tag + "><title>本周变化</title>"
                + "<did>读了 3 份新文件。</did><needs>请核对第二份的金额。</needs></" + tag + ">"));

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
    @org.junit.jupiter.api.DisplayName("dev-board#2509 A/B + 复审 19 跟进 2：回报块 <remarks> 进回报的 remarks、不进存稿，块外过程话丢弃；引擎按读取记录写「已看」一行")
    void remarksGoToTheEntryAndTheEngineWritesWhatTheDraftIsBasedOn() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        List<Long> ok = new ArrayList<>();
        for (int i = 1; i <= 7; i++) ok.add(files.save(file("合同" + i + ".docx", "u-ok-" + i, "s" + i, clock.now())).getId());
        Long bad = files.save(file("补充协议.pdf", "u-bad", "sb", clock.now())).getId();
        queued(a, "k1");
        engine.dispatch();
        AssistantAssignmentRun r = runsOf(a).get(0);
        String tag = r.getEntryTag(), body = AssignmentPrompt.bodyTag(tag);
        java.util.Set<Long> read = new java.util.LinkedHashSet<>(ok);
        runner.reads = new com.checkba.service.ai.FileReadLedger.Reads(read, java.util.Set.of(bad));
        String workingNote = "全部文件已读完，现在撰写正文。";
        String remarks = "注意：补充协议为加密扫描件，未能打开。";
        String doc = "# 本周变化\n依据文件：伪造的.docx。\n要点（来源：合同1第3条）。";
        runner.polls.put(r.getId(), AssignmentRunner.Poll.finished(workingNote + "\n<" + body + ">\n" + doc + "\n</" + body + ">\n<" + tag
                + "><title>本周变化</title><did>读了 7 份。</did><remarks>" + remarks + "</remarks></" + tag + ">"));
        org.mockito.ArgumentCaptor<AssignmentPrompt.Entry> saved = org.mockito.ArgumentCaptor.forClass(AssignmentPrompt.Entry.class);

        engine.dispatch();

        verify(outputs).save(any(), any(), saved.capture(), any());
        AssignmentPrompt.Entry e = saved.getValue();
        assertEquals(doc, e.body(), "the draft holds the body block only; the forged line stays where the model wrote it");
        assertFalse(e.body().contains(remarks));
        assertFalse(e.body().contains(workingNote));
        assertEquals("已看：8 份文件中的 7 份（合同1.docx、合同2.docx、合同3.docx、合同4.docx、合同5.docx等）。没有查看日程和待办。"
                + "未能读取：补充协议.pdf，本稿未包含其内容。", e.basis());
        assertFalse(e.basis().matches(".*\\d{3,}.*"), "names only, never ids: " + e.basis());
        AssistantAssignmentRun done = reload(r);
        assertEquals(remarks, done.getRemarks());
        assertEquals(remarks, service.entryView(done).get("remarks"));
        @SuppressWarnings("unchecked") Map<String, Object> last = (Map<String, Object>) service.assignmentView(reload(a)).get("lastRun");
        assertEquals(done.getId(), last.get("entryId"), "the row's 上次 … opens this run's entry (s1 #12c)");
    }

    private String savedBasis(String trigger, com.checkba.service.ai.FileReadLedger.Reads reads, String key) {
        AssistantAssignment a = assignment(trigger);
        queued(a, key);
        engine.dispatch();
        AssistantAssignmentRun r = runsOf(a).get(0);
        runner.reads = reads;
        String tag = r.getEntryTag(), body = AssignmentPrompt.bodyTag(tag);
        runner.polls.put(r.getId(), AssignmentRunner.Poll.finished("<" + body + ">\n# 本周\n没有要办的事。\n</" + body + ">\n<" + tag
                + "><title>本周</title><did>d</did></" + tag + ">"));
        org.mockito.ArgumentCaptor<AssignmentPrompt.Entry> saved = org.mockito.ArgumentCaptor.forClass(AssignmentPrompt.Entry.class);
        clearInvocations(outputs);
        engine.dispatch();
        verify(outputs).save(any(), any(), saved.capture(), any());
        return saved.getValue().basis();
    }

    @Test
    @org.junit.jupiter.api.DisplayName("每一份结果开头由程序写明看了什么：查成、没查、出错、没有记录各说各的；新文件触发的也一样")
    void everyResultStartsWithWhatWasRead() {
        Long one = files.save(file("甲.docx", "u-s1", "s-s1", clock.now())).getId();
        Long two = files.save(file("乙.docx", "u-s2", "s-s2", clock.now())).getId();
        java.util.Set<Long> none = java.util.Set.of(), both = new java.util.LinkedHashSet<>(List.of(one, two));
        java.util.function.BiFunction<java.util.Set<Long>, Boolean, com.checkba.service.ai.FileReadLedger.Reads> reads =
                (read, schedule) -> new com.checkba.service.ai.FileReadLedger.Reads(read, none, none, schedule);
        String s = AssistantAssignment.SCHEDULE;
        assertEquals("已看：日程和待办、全部 2 份文件（甲.docx、乙.docx）。", savedBasis(s, reads.apply(both, true), "h1"));
        assertEquals("已看：2 份文件中的 1 份（甲.docx）。没有查看日程和待办（读取出错）。",
                savedBasis(s, reads.apply(java.util.Set.of(one), false), "h2"));
        assertEquals("已看：日程和待办。没有读到任何文件。", savedBasis(s, reads.apply(none, true), "h3"));
        assertEquals("没有查看日程和待办。没有读到任何文件。", savedBasis(s, reads.apply(none, null), "h4"));
        assertEquals("这次没有留下读取记录，无法确认看了哪些内容，包括日程和待办。", savedBasis(s, null, "h5"));
        // 范围以外的文件（如以前的草稿）不计数
        assertEquals("已看：日程和待办、2 份文件中的 1 份（甲.docx）。", savedBasis(s, reads.apply(java.util.Set.of(one, 99999L), true), "h6"));
    }

    @Test
    void aNewFileRunThatNeverLookedAtTheCalendarSaysSo() {
        Long one = files.save(file("甲.docx", "u-n1", "s-n1", clock.now())).getId();
        files.save(file("乙.docx", "u-n2", "s-n2", clock.now()));
        assertEquals("已看：2 份文件中的 1 份（甲.docx）。没有查看日程和待办。", savedBasis(AssistantAssignment.NEW_FILE,
                new com.checkba.service.ai.FileReadLedger.Reads(java.util.Set.of(one), java.util.Set.of()), "n1"));
    }

    @Test
    void theHeaderSaysTheAssistantFolderWasNotReadOnlyWhenItHoldsAFile() {
        Long one = files.save(file("甲.docx", "u-f1", "s-f1", clock.now())).getId();
        var reads = new com.checkba.service.ai.FileReadLedger.Reads(java.util.Set.of(one), java.util.Set.of(), java.util.Set.of(), true);
        String without = "已看：日程和待办、全部 1 份文件（甲.docx）。";
        assertEquals(without, savedBasis(AssistantAssignment.SCHEDULE, reads, "f1"), "no such folder");
        ProjectFile folder = file(com.checkba.service.AiAssistantFiles.FOLDER_NAME, "u-f2", null, clock.now());
        folder.setIsFolder(true);
        folder.setFileType("folder");
        folder = files.save(folder);
        assertEquals(without, savedBasis(AssistantAssignment.SCHEDULE, reads, "f2"), "an empty folder is not mentioned");
        ProjectFile draft = file("上次的草稿.docx", "u-f3", "s-f3", clock.now());
        draft.setParentId(folder.getId());
        files.save(draft);
        assertEquals(without + "没有看“AI 助手文件”文件夹。", savedBasis(AssistantAssignment.SCHEDULE, reads, "f3"), "and its files are not in the total");
    }

    @Test
    void theHeaderStatesTheDateRangeWhenOnlyARangeOfTheCalendarWasRead() {
        var from = java.time.LocalDate.of(2026, 12, 22);
        var to = java.time.LocalDate.of(2026, 12, 28);
        var week = new com.checkba.service.ai.FileReadLedger.DateRange(from, to);
        var later = new com.checkba.service.ai.FileReadLedger.DateRange(from, null);
        var earlier = new com.checkba.service.ai.FileReadLedger.DateRange(null, to);
        var all = new com.checkba.service.ai.FileReadLedger.DateRange(null, null);
        Map<java.util.Set<com.checkba.service.ai.FileReadLedger.DateRange>, List<String>> cases = Map.of(
                java.util.Set.of(week), List.of("（2026-12-22 至 2026-12-28）", " (2026-12-22 to 2026-12-28)"),
                java.util.Set.of(later), List.of("（2026-12-22 起）", " (from 2026-12-22)"),
                java.util.Set.of(earlier), List.of("（至 2026-12-28）", " (up to 2026-12-28)"),
                java.util.Set.of(week, later), List.of("（多个日期范围）", " (several date ranges)"),
                java.util.Set.of(all), List.of("", ""),
                java.util.Set.of(week, all), List.of("", ""));
        cases.forEach((ranges, shown) -> {
            var reads = new com.checkba.service.ai.FileReadLedger.Reads(java.util.Set.of(), java.util.Set.of(), java.util.Set.of(), true, ranges);
            assertEquals("已看：日程和待办" + shown.get(0) + "。本案没有文件。", engine.basisLine(reads, java.util.Set.of(), false));
            assertEquals("Read: calendar and to-dos" + shown.get(1) + ". This matter has no files.",
                    com.checkba.service.AppLanguageScope.call("en-US", () -> engine.basisLine(reads, java.util.Set.of(), false)));
        });
    }

    @Test
    void theHeaderLineInEnglishAndWithPartialOrUncountableFiles() {
        java.util.function.Function<java.util.function.Supplier<String>, String> en = t -> com.checkba.service.AppLanguageScope.call("en-US", t::get);
        List<String> two = List.of("a.docx", "b.docx");
        assertEquals("Read: calendar and to-dos, 2 of 12 files (a.docx, b.docx).", en.apply(() -> AssignmentTexts.seen(true, java.util.Set.of(), two, 2, 0, 12)));
        assertEquals("Read: all 7 files (a.docx, b.docx and others; 3 read only in part). Calendar and to-dos were not read (error).",
                en.apply(() -> AssignmentTexts.seen(false, java.util.Set.of(), two, 7, 3, 7)));
        assertEquals("Read: 1 of 3 files (a.docx). Calendar and to-dos were not read.", en.apply(() -> AssignmentTexts.seen(null, java.util.Set.of(), List.of("a.docx"), 1, 0, 3)));
        assertEquals("The “AI Assistant Files” folder was not read.", en.apply(AssignmentTexts::assistantFolderNotRead));
        assertEquals("已看：全部 7 份文件（a.docx、b.docx等，其中 3 份只读了一部分）。没有查看日程和待办。", AssignmentTexts.seen(null, java.util.Set.of(), two, 7, 3, 7));
        assertEquals("已看：日程和待办、2 份文件（a.docx、b.docx）。", AssignmentTexts.seen(true, java.util.Set.of(), two, 2, 0, -1));
        assertEquals("已看：日程和待办。本案没有文件。", AssignmentTexts.seen(true, java.util.Set.of(), List.of(), 0, 0, 0));
    }

    @Test
    @org.junit.jupiter.api.DisplayName("复审 16 R16-2 / R16-3：「已看」只点这次运行范围内的文件；没读到文末的标（部分）")
    void theBasisLineNamesOnlyTheRunsFilesAndMarksPartialReads() {
        AssignmentEngine e = engine;
        Long a = files.save(file("甲.docx", "u-a", "s-a", clock.now())).getId();
        Long b = files.save(file("乙.docx", "u-b", "s-b", clock.now())).getId();
        Long c = files.save(file("丙.docx", "u-c", "s-c", clock.now())).getId();
        Long draft = files.save(file("上次的摘要.docx", "u-d", "s-d", clock.now())).getId();
        Long kit = files.save(file("合同.awd-recovery", "u-k", "s-k", clock.now())).getId();
        var reads = new com.checkba.service.ai.FileReadLedger.Reads(new java.util.LinkedHashSet<>(List.of(a, b, c, draft)),
                java.util.Set.of(kit), java.util.Set.of(b));
        assertEquals("已看：全部 3 份文件（甲.docx、乙.docx（部分）、丙.docx）。没有查看日程和待办。", e.basisLine(reads, java.util.Set.of(a, b, c), false),
                "an earlier draft and a recovery kit outside the run's set are never named");
        String en = com.checkba.service.AppLanguageScope.call("en-US", () -> e.basisLine(reads, java.util.Set.of(a, b, c), false));
        assertEquals("Read: all 3 files (甲.docx, 乙.docx (part), 丙.docx). Calendar and to-dos were not read.", en);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("复审 17 跟进 G4：读取提前收起时，没读的份数（本次运行的文件减去读了全部或一部分的）照样写出；都读了一部分时靠（部分）标记")
    void aRunThatStoppedEarlyCountsWhatItDidNotRead() {
        AssignmentEngine e = engine;
        Long letter = files.save(file("第1号函.docx", "u-g1", "s-g1", clock.now())).getId();
        Long contract = files.save(file("设备租赁合同.docx", "u-g2", "s-g2", clock.now())).getId();
        Long log = files.save(file("设备运行日志汇编.docx", "u-g3", "s-g3", clock.now())).getId();
        Long ledger = files.save(file("备件更换台账汇编.docx", "u-g4", "s-g4", clock.now())).getId();
        java.util.Set<Long> matter = java.util.Set.of(letter, contract, log, ledger);
        var stopped = new com.checkba.service.ai.FileReadLedger.Reads(new java.util.LinkedHashSet<>(List.of(letter, contract, log)),
                java.util.Set.of(), java.util.Set.of(log));
        assertEquals("已看：4 份文件中的 3 份（第1号函.docx、设备租赁合同.docx、设备运行日志汇编.docx（部分））。没有查看日程和待办。",
                e.basisLine(stopped, matter, false));
        var allPartly = new com.checkba.service.ai.FileReadLedger.Reads(new java.util.LinkedHashSet<>(List.of(letter, contract, log, ledger)),
                java.util.Set.of(), java.util.Set.of(log, ledger));
        String line = e.basisLine(allPartly, matter, false);
        assertTrue(line.startsWith("已看：全部 4 份文件（"), line);
        assertTrue(line.contains("设备运行日志汇编.docx（部分）") && line.contains("备件更换台账汇编.docx（部分）"), line);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("复审 18 R18-1 (c)：写稿那一轮没写出草稿 → 失败回报（草稿没有写成），不存任何文件、不暂停")
    void aDraftThatWasNotWrittenFailsAndSavesNoFile() {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        queued(a, "k-draft");
        engine.dispatch();
        AssistantAssignmentRun r = runsOf(a).get(0);
        runner.polls.put(r.getId(), AssignmentRunner.Poll.failed(AssignmentTexts.DRAFT_NOT_WRITTEN, null));
        runner.stoppedReading = true;   // reading was closed at the spending limit before the draft failed (walk guard3)
        engine.dispatch();
        AssistantAssignmentRun failed = reload(r);
        assertTrue(failed.getStoppedReadingAtLimit(), "a failed run still records that it stopped reading");
        assertEquals(AssignmentTexts.STOPPED_SPEND, failed.getStoppedReadingReason());
        assertEquals("SPEND", service.entryView(failed).get("stoppedReadingReason"));
        assertEquals(AssistantAssignmentRun.FAILED, failed.getStatus());
        assertNull(failed.getOutputFileId());
        verify(outputs, never()).save(any(), any(), any(), any());
        assertEquals(AssistantAssignment.ACTIVE, reload(a).getState());
        assertEquals("草稿没有写成", AssignmentTexts.failureHeading(AssignmentTexts.DRAFT_NOT_WRITTEN, null));
        assertEquals("AI 助手读了文件，但写稿那一步没有完成，结果没有存成文件。下次触发时照常运行。", service.entryBody(failed));
        assertEquals("The draft was not written", com.checkba.service.AppLanguageScope.call("en-US",
                () -> AssignmentTexts.failureHeading(AssignmentTexts.DRAFT_NOT_WRITTEN, null)));
    }

    @Test
    @org.junit.jupiter.api.DisplayName("复审 17 跟进 G5：AI 助手没写出结果的回报，标题说什么没成，正文一句白话")
    void anEmptyResultSaysWhatFailed() {
        assertEquals("这次没有写出结果", AssignmentTexts.failureHeading(AssignmentTexts.EMPTY, null));
        assertEquals("AI 助手这次没有写出结果，没有存成文件。下次触发时照常运行。", AssignmentTexts.failure(AssignmentTexts.EMPTY, null));
        assertEquals("No result was written this time",
                com.checkba.service.AppLanguageScope.call("en-US", () -> AssignmentTexts.failureHeading(AssignmentTexts.EMPTY, null)));
    }

    @Test
    @org.junit.jupiter.api.DisplayName("dev-board#2509 B：没有读取记录（应用重启过）照实说无法确认；没有对应文件行的编号不点名、不计数")
    void theLineSaysOnlyWhatTheRecordShows() {
        AssignmentEngine e = engine;
        assertEquals("这次没有留下读取记录，无法确认看了哪些内容，包括日程和待办。", e.basisLine(null, null, false));
        Long one = files.save(file("答辩状.docx", "u-1", "s-1", clock.now())).getId();
        String en = com.checkba.service.AppLanguageScope.call("en-US", () -> e.basisLine(
                new com.checkba.service.ai.FileReadLedger.Reads(java.util.Set.of(one), java.util.Set.of(one + 1000)), null, false));
        assertEquals("Read: 1 file (答辩状.docx). Calendar and to-dos were not read.", en, "a failed id with no file row is left out");
    }

    /** 跑完一次、返回交给存稿的正文；text 是模型写在正文块里的字。 */
    private String savedBody(String language, String key, String text) {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        a.setAppLanguage(language);
        a = assignments.save(a);
        queued(a, key);
        engine.dispatch();
        AssistantAssignmentRun r = runsOf(a).get(0);
        String tag = r.getEntryTag(), body = AssignmentPrompt.bodyTag(tag);
        runner.polls.put(r.getId(), AssignmentRunner.Poll.finished("<" + body + ">\n" + text + "\n</" + body + ">\n<" + tag
                + "><title>t</title><did>d</did></" + tag + ">"));
        org.mockito.ArgumentCaptor<AssignmentPrompt.Entry> saved = org.mockito.ArgumentCaptor.forClass(AssignmentPrompt.Entry.class);
        clearInvocations(outputs);
        engine.dispatch();
        verify(outputs).save(any(), any(), saved.capture(), any());
        return saved.getValue().body();
    }

    @Test
    @org.junit.jupiter.api.DisplayName("存稿写到已发出、送达、提交或付款时，文末由程序加一句以回执或原件为准；只加一次，没写到就不加")
    void aResultThatSaysSomethingWasSentEndsWithTheReceiptReminder() {
        String zh = "文中写到已发出、送达、提交或付款，或据此计算期限的，请先以回执或原件为准。";
        String en = "Where this says something was sent, served, filed or paid, or counts a deadline from it, please check the receipt or original first.";
        String more = "\n承租方应当在收到后十五日内付清欠付的租金，逾期未付的，出租方可以解除租赁合同。";
        String sentZh = "# 本周\n催告函已于2026-12-25发出。" + more, sentEn = "# This week\nThe demand letter (租金催告函.docx) Was sent on 25 December 2026.";
        assertEquals(sentZh + "\n\n" + zh, savedBody("zh-CN", "k-zh", sentZh));
        assertEquals(sentEn + "\n\n" + en, savedBody("en-US", "k-en", sentEn));
        assertEquals(sentEn + "\n\n" + en, savedBody("zh-CN", "k-en-in-zh", sentEn), "the result's language, not the run's");
        assertEquals(sentZh + "\n\n" + zh, savedBody("en-US", "k-zh-in-en", sentZh), "the result's language, not the run's");
        for (String live : List.of("2026年12月25日寄出《租金催告函》，同日 11:36 由承租方前台签收。", "催告函于 2026年12月25日送达。")) {
            assertEquals(live + more + "\n\n" + zh, savedBody("zh-CN", "k-live", live + more), "a date and a bare verb, without 已");
        }
        String none = "本周没有登记的日程，文件里也没有需要处理的事项。";
        assertEquals(none, savedBody("zh-CN", "k-none", none));
        assertEquals(sentZh + "\n\n" + zh, savedBody("zh-CN", "k-again", sentZh + "\n\n" + zh), "never twice");
        assertEquals("", AssignmentTexts.receiptReminder(sentZh + "\n\n" + zh + "\n"));
        assertEquals("", AssignmentTexts.receiptReminder(sentEn + "\n\n" + en + "\n"));
        assertEquals("", AssignmentTexts.receiptReminder(null));
    }

    @Test
    @org.junit.jupiter.api.DisplayName("文末那一句跟正文的文字走：繁体正文用繁体，日文、韩文正文用英文；三种写法都不重复加")
    void theReceiptReminderFollowsTheScriptOfTheResult() {
        String tw = "文中寫到已發出、送達、提交或付款，或據此計算期限的，請先以回執或原件為準。";
        String en = "Where this says something was sent, served, filed or paid, or counts a deadline from it, please check the receipt or original first.";
        String sentTw = "# 本週\n催告函已於2026年12月25日送達，承租方應於收到後十五日內付清租金。（租赁合同.docx）";
        assertEquals(sentTw + "\n\n" + tw, savedBody("zh-TW", "k-tw", sentTw));
        assertEquals(sentTw + "\n\n" + tw, savedBody("zh-CN", "k-tw-in-cn", sentTw), "decided by the result, not the run");
        assertEquals(tw, AssignmentTexts.receiptReminder("律師函已發出。"), "the same phrases in Traditional characters");
        assertEquals(sentTw + "\n\n" + tw, savedBody("zh-TW", "k-tw-again", sentTw + "\n\n" + tw), "never twice");
        String ja = "# 今週\n催告書は2026年12月25日に送達されました。支払期限は翌日から起算します。";
        assertEquals(ja + "\n\n" + en, savedBody("ja-JP", "k-ja", ja));
        assertEquals(en, AssignmentTexts.receiptReminder("최고서 送達 완료. 임대료 지급 기한은 다음 날부터 起算."));
    }

    // ---------------------------------------------------------------- dev-board#2810: late charges the AI worked out

    static final String NOTICE = "文中有的违约金或利息金额，在能读到的文件里没有找到，可能是 AI 算的，请核对后再用。";
    private static final String CONTRACT = "月租金人民币3万元。每逾期一日，按欠付金额的万分之五支付违约金。应付 30,000，合计应付 120,000，欠付 90,000。单方解除的，另付违约金伍万元整。";
    private static final String LIST = "把欠了几个月租金、合同怎么约定的，列给我";

    /** 案件里有这些文件（文件名 → 正文；null = 读不了）。 */
    private void matterFiles(Map<String, String> contents) throws Exception {
        files.deleteAll();
        var extractor = mock(com.checkba.service.file.ProjectFileTextExtractor.class);
        when(extractor.extract(any())).thenAnswer(inv -> {
            String text = contents.get(inv.getArgument(0, ProjectFile.class).getName());
            if (text.isEmpty()) throw new java.io.IOException("cannot be read");
            return text;
        });
        for (String name : contents.keySet()) file(name, UUID.randomUUID().toString(), "s", clock.now());
        engine.setMatterAmounts(new MatterAmounts(files, extractor));
        runner.given = new java.util.TreeSet<>();
    }

    /** 收尾后的运行行；存下的草稿交给 outputs 的那一份在 saved 里。 */
    private AssignmentPrompt.Entry saved;

    private AssistantAssignmentRun finishedRun(String instruction, String language, String key, String body, String did, String needs, String remarks) {
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        a.setInstruction(instruction);
        a.setAppLanguage(language);
        a = assignments.save(a);
        queued(a, key);
        engine.dispatch();
        AssistantAssignmentRun r = runsOf(a).get(0);
        String tag = r.getEntryTag(), bodyTag = AssignmentPrompt.bodyTag(tag);
        runner.polls.put(r.getId(), AssignmentRunner.Poll.finished("<" + bodyTag + ">\n" + body + "\n</" + bodyTag + ">\n<" + tag + "><title>欠租梳理</title><did>"
                + did + "</did><needs>" + needs + "</needs><remarks>" + remarks + "</remarks></" + tag + ">"));
        clearInvocations(outputs);
        engine.dispatch();
        org.mockito.ArgumentCaptor<AssignmentPrompt.Entry> kept = org.mockito.ArgumentCaptor.forClass(AssignmentPrompt.Entry.class);
        verify(outputs).save(any(), any(), kept.capture(), any());
        saved = kept.getValue();
        return reload(r);
    }

    private String did(String instruction, String language, String key, String body) {
        String out = finishedRun(instruction, language, key, body, "列出欠租。", "n", "r").getDid();
        assertEquals(body, saved.body(), "not one word of the draft is changed, and the sentence is never in it");
        return out;
    }

    /** 提醒在回报「做了什么」的最前面；草稿文件正文、需要你决定什么、助理说明里都没有，模型写的字一个不改。 */
    @Test
    void theNoticeComesFirstInTheReportAndNeverInTheDraft() throws Exception {
        matterFiles(Map.of("合同.txt", CONTRACT));
        String body = "| 月份 | 欠付金额 | 逾期天数 | 违约金（万分之五/日） |\n|---|---|---|---|\n| 10月 | 30,000 | 81天 | 12,150元 |\n| 11月 | 30,000 | 50天 | 7,500元 |\n"
                + "| 12月 | 30,000 | 20天 | 3,000元 |\n| 合计 | | | 22,650元 |\n\n欠付租金合计90,000元。";
        AssistantAssignmentRun done = finishedRun(LIST, "zh-CN", "k-lc-10x", body, "列出欠租9万元，估算违约金22,650元。", "请核对违约金22,650元。", "违约金约22,650元，仅供参考。");
        assertEquals(NOTICE + "（指：12,150元、7,500元、3,000元等）\n列出欠租9万元，估算违约金22,650元。", done.getDid());
        assertEquals("请核对违约金22,650元。", done.getNeeds());
        assertEquals("违约金约22,650元，仅供参考。", done.getRemarks());
        assertEquals(body, saved.body());
        String file = AssignmentOutputs.buildDraftMarkdown("t", saved);
        assertTrue(file.contains("22,650元"));
        for (String part : List.of("可能是 AI 算的", "能读到的文件", "（指：")) assertFalse(file.contains(part), file);
        assertTrue(service.entryBody(done).startsWith(NOTICE), "the message list and the phone show the same text");
    }

    /** 要没要求算、读没读全、超时、查不了、重启过，都是同一句。 */
    @Test
    void oneSentenceForEveryCase() throws Exception {
        String asked = "每周五把欠租的违约金算到当天，列出算式", body = "违约金合计2,265元。", expected = NOTICE + "（指：2,265元）\n列出欠租。";
        matterFiles(Map.of("合同.txt", CONTRACT));
        assertEquals(expected, did(LIST, "zh-CN", "k-1", body));
        assertEquals(expected, did(asked, "zh-CN", "k-2", body));
        runner.given = null;
        assertEquals(expected, did(LIST, "zh-CN", "k-3", body), "restarted");
        matterFiles(Map.of("合同.txt", CONTRACT, "扫描件.pdf", ""));
        assertEquals(expected, did(LIST, "zh-CN", "k-4", body));
        MatterAmounts late = mock(MatterAmounts.class);
        when(late.of(any(), any(), anyBoolean(), anyBoolean())).thenReturn(new MatterAmounts.Found(new java.util.TreeSet<>(), true));
        engine.setMatterAmounts(late);
        assertEquals(expected, did(LIST, "zh-CN", "k-5", body));
        when(late.of(any(), any(), anyBoolean(), anyBoolean())).thenReturn(new MatterAmounts.Found(new java.util.TreeSet<>(), false));
        assertEquals("列出欠租。", did(LIST, "zh-CN", "k-6", body), "a file holds an amount nobody can read for sure: say nothing");
        engine.setMatterAmounts(null);
        assertEquals(expected, did(LIST, "zh-CN", "k-7", body));
    }

    @Test
    void amountsWithASourceAndRatesAndDaysAreNotNamed() throws Exception {
        matterFiles(Map.of("合同.txt", CONTRACT, "函.txt", "已收违约金 6,001 元", "上周草稿.txt", "违约金合计2,265元"));
        for (String body : List.of("单方解除的，违约金 5 万元（合同第六条）。已收违约金 6,001 元。", "合同约定每日万分之五的违约金，折合年化约18.25%；10月租金已逾期81天，欠付租金90,000元。",
                "违约金每日千分之三，年化约109.5%，已逾期81天。")) assertEquals("列出欠租。", did(LIST, "zh-CN", "k-src" + body.length(), body));
        runner.given.add(new java.math.BigDecimal("777"));
        assertEquals("列出欠租。", did(LIST, "zh-CN", "k-cal", "日程写着交违约金777元。"), "the calendar or the lawyer's own words");
        assertEquals("列出欠租。", did(LIST, "zh-CN", "k-file", "违约金合计2,265元。"));
        for (ProjectFile f : files.findAll()) if ("上周草稿.txt".equals(f.getName())) {
            f.setMetaJson(AssignmentOutputs.mergedMeta(null, 1L, 2L));   // 是助理自己以前写的草稿
            files.save(f);
        }
        assertEquals(NOTICE + "（指：2,265元）\n列出欠租。", did(LIST, "zh-CN", "k-draft", "违约金合计2,265元。"));
    }

    /** dev-board#2969：法条、利率没有出处的，提醒在回报最前面，草稿里没有；文件里有的不说；账本丢了（运行中途重启、记满了）、文件没查完的，说没核对完，不点名。 */
    @Test
    void anArticleWithoutASourceIsPointedOutInTheReportAndNeverInTheDraft() throws Exception {
        String law = "未核实：下列法条或利率在能读到的文件和法律数据库结果里没有找到出处，引用前请核对。", body = "按《民法典》第585条可以调低，上限约年利率24%。";
        matterFiles(Map.of("合同.txt", CONTRACT));
        runner.legal = new com.checkba.service.ai.LegalSourceCheck.Basis(List.of());
        assertEquals(law + "（《民法典》第585条、年利率24%）\n列出欠租。", did(LIST, "zh-CN", "k-law", body));
        assertFalse(AssignmentOutputs.buildDraftMarkdown("t", saved).contains("没有找到出处"));
        assertEquals(NOTICE + "（指：2,265元）\n" + law + "（《民法典》第585条）\n列出欠租。", did(LIST, "zh-CN", "k-law-both", "违约金合计2,265元。《民法典》第585条允许酌减。"));
        String longDid = "列出欠租。".repeat(300), cut = finishedRun(LIST, "zh-CN", "k-law-long", "违约金合计2,265元。" + body, longDid, "n", "r").getDid();
        assertTrue(cut.length() == 1000 && cut.contains(NOTICE) && cut.contains(law) && cut.contains("列出欠租。".repeat(100)), cut);
        matterFiles(Map.of("合同.txt", CONTRACT, "函.txt", "《民法典》第五百八十五条，年利率24%"));
        assertEquals("列出欠租。", did(LIST, "zh-CN", "k-law-file", body));
        matterFiles(Map.of("合同.txt", CONTRACT));
        runner.legal = null;
        String unfinishedZh = "这次没能核对完法条出处，引用前请自行核实。";
        assertEquals(unfinishedZh + "\n列出欠租。", did(LIST, "zh-CN", "k-law-lost", body), "restarted: nobody knows what the run was given");
        assertFalse(AssignmentOutputs.buildDraftMarkdown("t", saved).contains("没能核对完"));
        assertEquals("The sources of the cited legal provisions could not be fully checked this time. Please verify them yourself before relying on them.\n列出欠租。",
                did("List the rent", "en-US", "k-law-lost-en", "Under Article 585 of the Civil Code it can be reduced."));
        assertFalse(AssignmentOutputs.buildDraftMarkdown("t", saved).contains("could not be fully checked"));
        assertEquals("列出欠租。", did(LIST, "zh-CN", "k-law-lost-rate", "上限约年利率24%。"), "no article cited");
        assertEquals(NOTICE + "（指：2,265元）\n" + unfinishedZh + "\n列出欠租。", did(LIST, "zh-CN", "k-law-lost-both", "违约金合计2,265元。《民法典》第585条允许酌减。"));
        runner.legal = new com.checkba.service.ai.LegalSourceCheck.Basis(List.of());
        MatterAmounts unfinished = mock(MatterAmounts.class);
        when(unfinished.of(any(), any(), anyBoolean(), anyBoolean())).thenReturn(new MatterAmounts.Found(new java.util.TreeSet<>(), false));
        engine.setMatterAmounts(unfinished);
        assertEquals(unfinishedZh + "\n列出欠租。", did(LIST, "zh-CN", "k-law-unfinished", body));
        assertFalse(AssignmentOutputs.buildDraftMarkdown("t", saved).contains("没能核对完"));
        runner.legal = new com.checkba.service.ai.LegalSourceCheck.Basis(List.of(com.checkba.service.ai.LegalSourceCheck.collect("《民法典》第五百八十五条，年利率24%", false)));
        assertEquals("列出欠租。", did(LIST, "zh-CN", "k-law-unfinished-given", body), "the run was given this article");
    }

    @Test
    void theNoticeNamesUpToThreeAmountsInTheResultsLanguage() throws Exception {
        matterFiles(Map.of("合同.txt", CONTRACT));
        Map<String, String> zh = new java.util.LinkedHashMap<>();
        zh.put("违约金约2,265元。", "（指：2,265元）");
        zh.put("违约金10月1,215元、11月750元、12月 300 元。", "（指：1,215元、750元、300 元）");
        zh.put("违约金1,215元、750元、300元，合计2,265元。", "（指：1,215元、750元、300元等）");
        zh.put("违约金合计2,265元。以上违约金 2,265 元仅供参考；违约金2,265.00元。", "（指：2,265元）");
        zh.put("解除合同的违约金50,000元，逾期违约金2,265元。", "（指：2,265元）");
        int n = 0;
        for (var e : zh.entrySet()) assertEquals(NOTICE + e.getValue() + "\n列出欠租。", did(LIST, "zh-CN", "k-n" + n++, e.getKey()));
        assertTrue(did(LIST, "zh-TW", "k-tw", "違約金1,215元、750元、300元，合計2,265元，請核對。")
                .startsWith("文中有的違約金或利息金額，在能讀到的文件裡沒有找到，可能是 AI 算的，請核對後再用。（指：1,215元、750元、300元等）\n"));
        String en = "Some penalty or interest amounts were not found in the files that could be read and may have been calculated by AI. Please check them before use.";
        assertTrue(did("List the rent", "en-US", "k-en1", "Late charges come to RMB 2,265 in total.").startsWith(en + " (Amounts: RMB 2,265.)\n"));
        assertTrue(did("List the rent", "en-US", "k-en4", "| Month | Late charge |\n|---|---|\n| October | 22,650 |\n| November | 7,500 |\n| December | 3,000 |\n| Total | 33,150 |")
                .startsWith(en + " (Amounts: 22,650; 7,500; 3,000; and others.)\n"));
    }

    @Test
    void aLongReportStillFitsItsColumn() throws Exception {
        matterFiles(Map.of("合同.txt", CONTRACT));
        AssistantAssignmentRun done = finishedRun(LIST, "zh-CN", "k-long", "违约金2,265元。", "长".repeat(1_000), "n", "r");
        assertEquals(1_000, done.getDid().length());
        assertTrue(done.getDid().startsWith(NOTICE + "（指：2,265元）\n长"));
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
        String body = service.entryBody(failed);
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
        assertTrue(service.entryBody(failed).endsWith("要按哪一版合同比对？"));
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

    static class FakeRunner implements AssignmentRunner {
        final List<Long> started = new ArrayList<>();
        final List<Long> cancelled = new java.util.concurrent.CopyOnWriteArrayList<>();
        final Map<Long, Poll> polls = new HashMap<>();
        RuntimeException paidAccess;

        @Override public void ensurePaidAccess(Long userId) {
            if (paidAccess != null) throw paidAccess;
        }

        RuntimeException startFailure;
        Runnable onStart;
        String lastPrompt = "";

        boolean platform = true;

        @Override public boolean platformChannel() {
            return platform;
        }

        final List<Long> issued = new ArrayList<>();

        @Override public String issue(AssistantAssignmentRun run, AssistantAssignment assignment) {
            issued.add(run.getId());
            return "conv-" + UUID.randomUUID();
        }

        @Override public Started start(AssistantAssignmentRun run, AssistantAssignment assignment, String prompt, String conversationId) {
            assertTrue(prompt.contains(assignment.getInstruction()));
            assertEquals(conversationId, run.getConversationId(), "the conversation is stored before submitting");
            if (startFailure != null) throw startFailure;
            started.add(run.getId());
            if (onStart != null) onStart.run();
            lastPrompt = prompt;
            return new Started(conversationId, "run-" + run.getId());
        }

        @Override public Poll poll(AssistantAssignmentRun run) {
            return polls.getOrDefault(run.getId(), Poll.running());
        }

        @Override public void cancel(AssistantAssignmentRun run) {
            cancelled.add(run.getId());
        }

        com.checkba.service.ai.FileReadLedger.Reads reads;
        java.util.NavigableSet<java.math.BigDecimal> given;
        com.checkba.service.ai.LegalSourceCheck.Basis legal;

        @Override public com.checkba.service.ai.LegalSourceCheck.Basis legalSources(AssistantAssignmentRun run) {
            return legal;
        }

        @Override public java.util.NavigableSet<java.math.BigDecimal> givenAmounts(AssistantAssignmentRun run) {
            return given;
        }

        boolean stoppedReading;

        @Override public boolean stoppedReadingAtLimit(AssistantAssignmentRun run) {
            return stoppedReading;
        }

        String stoppedReason;
        String answeredModel;

        @Override public String answeredModel(AssistantAssignmentRun run) {
            return answeredModel;
        }

        @Override public String stoppedReadingReason(AssistantAssignmentRun run) {
            return !stoppedReading ? null : stoppedReason != null ? stoppedReason : AssignmentTexts.STOPPED_SPEND;
        }

        @Override public com.checkba.service.ai.FileReadLedger.Reads fileReads(AssistantAssignmentRun run) {
            return reads;
        }

        /** 编排器记下的「发没发过模型请求」：按会话；没登记 = 不知道（null）。 */
        final Map<String, Boolean> sent = new HashMap<>();
        Boolean sentByDefault;
        final List<Long> released = new ArrayList<>();

        @Override public Boolean modelRequestsSent(AssistantAssignmentRun run) {
            return sent.getOrDefault(run.getConversationId(), sentByDefault);
        }

        @Override public void release(AssistantAssignmentRun run) {
            released.add(run.getId());
        }
    }

    // ---------------------------------------------------------------- 删案卷时正在跑的交办（dev-board#3032）

    /** What deleting the case does to its runs: the content goes, what they cost stays (dev-board#3020). */
    private void closeRunsOf(Long project) {
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(s -> {
            entities.createQuery(com.checkba.service.ProjectService.CLOSE_ASSIGNMENT_RUNS).setParameter("pid", project)
                    .setParameter("now", clock.now()).executeUpdate();
            entities.clear();
        });
    }

    private void assertClosedWithoutContent(AssistantAssignmentRun run) {
        AssistantAssignmentRun r = reload(run);
        assertEquals("FAILED deleted:" + r.getId(), r.getStatus() + " " + r.getIdempotencyKey());
        assertNotNull(r.getFinishedAt());
        for (String text : java.util.Arrays.asList(r.getTriggerDetail(), r.getFailureMessage(), r.getDid(), r.getNeeds(), r.getRemarks(), r.getTitle(), r.getEntryTag()))
            assertNull(text);
    }

    @Test
    void deletingTheCaseStopsItsRunAndNoOther() throws Exception {
        AssistantAssignment here = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignment elsewhere = assignment(AssistantAssignment.SCHEDULE);
        elsewhere.setProjectId(8L);
        elsewhere = assignments.save(elsewhere);
        queued(here, "k-here");
        queued(elsewhere, "k-elsewhere");
        engine.dispatch();
        Long mine = runsOf(here).get(0).getId();
        assertEquals(2, runner.started.size());

        closeRunsOf(PROJECT);   // the deletion has committed: the rows are closed, only the model is still working
        engine.onProjectDeleted(new com.checkba.service.ProjectService.ProjectDeletedEvent(PROJECT));

        for (int i = 0; i < 200 && runner.cancelled.isEmpty(); i++) Thread.sleep(10);
        assertEquals(List.of(mine), runner.cancelled);
        assertEquals(AssistantAssignmentRun.RUNNING, runsOf(elsewhere).get(0).getStatus());
    }

    @Test
    void aRunWhoseCaseIsDeletedWhileItStartsIsWithdrawnAndKeepsNoContent() {
        com.checkba.service.DeletedCases cases = new com.checkba.service.DeletedCases(transactions);
        engine.setPresence(cases.presence);
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = queued(a, "k-start");
        runner.onStart = () -> {
            cases.delete(PROJECT);
            closeRunsOf(PROJECT);
        };

        engine.dispatch();

        assertEquals(List.of(r.getId()), runner.cancelled);
        assertClosedWithoutContent(r);
    }

    @Test
    void aRunIsNotStartedForADeletedCase() {
        com.checkba.service.DeletedCases cases = new com.checkba.service.DeletedCases(transactions);
        engine.setPresence(cases.presence);
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        queued(a, "k-gone");
        cases.delete(PROJECT);

        engine.dispatch();

        assertTrue(runner.issued.isEmpty(), "no conversation is issued for the deleted case");
        assertTrue(runner.started.isEmpty(), "no model is asked");
    }

    @Test
    void aFinishedRunWhoseCaseIsGoneWritesNoResult() {
        com.checkba.service.DeletedCases cases = new com.checkba.service.DeletedCases(transactions);
        engine.setPresence(cases.presence);
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = running(a, "k-done", "conv-done");
        runner.polls.put(r.getId(), AssignmentRunner.Poll.finished("正文"));
        org.mockito.Mockito.doAnswer(inv -> {
            cases.delete(PROJECT);
            closeRunsOf(PROJECT);
            return null;   // what AssignmentOutputs answers when the case is gone
        }).when(outputs).save(any(), any(), any(), any());

        engine.dispatch();

        assertClosedWithoutContent(r);
        assertEquals(List.of(r.getId()), runner.released, "nothing of it stays in memory");
    }

    @Test
    void aFailedRunWhoseCaseIsGoneIsNotWrittenBack() {
        com.checkba.service.DeletedCases cases = new com.checkba.service.DeletedCases(transactions);
        engine.setPresence(cases.presence);
        AssistantAssignment a = assignment(AssistantAssignment.SCHEDULE);
        AssistantAssignmentRun r = running(a, "k-failed", "conv-failed");
        runner.polls.put(r.getId(), AssignmentRunner.Poll.failed(AssignmentTexts.MODEL_ERROR, "案卷里的一句话"));
        cases.delete(PROJECT);

        engine.dispatch();

        assertNull(reload(r).getFailureMessage());
    }

    @Test
    void nothingIsQueuedForADeletedCase() {
        com.checkba.service.DeletedCases cases = new com.checkba.service.DeletedCases(transactions);
        engine.setPresence(cases.presence);
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        file("答辩状.docx", "uid-gone", "sha-gone", clock.now().minusMinutes(5));
        cases.delete(PROJECT);

        assertEquals(0, engine.sweepNewFiles());

        assertTrue(runsOf(a).isEmpty());
        assertEquals(0, seen.count());
    }

    // ---------------------------------------------------------------- 拍摄走查 F1：等待落定时列表先说一句

    @Test
    @org.junit.jupiter.api.DisplayName("新文件进来、还在等它落定：列表行带 waitingFiles（份数 + 前三个名字），开跑后消失、改成在跑")
    @SuppressWarnings("unchecked")
    void theViewSaysNewFilesAreWaitingUntilTheRunStarts() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        assertNull(service.assignmentView(a).get("waitingFiles"), "nothing new yet");
        // 刚进来（5 秒前）：还没落定，扫描不入队，但列表已经知道
        file("答辩状.pdf", "w-1", "sha-w1", clock.now().minusSeconds(5));
        file("证据目录.pdf", "w-2", "sha-w2", clock.now().minusSeconds(4));
        assertEquals(0, engine.sweepNewFiles(), "still inside the quiet window");
        Map<String, Object> waiting = (Map<String, Object>) service.assignmentView(reload(a)).get("waitingFiles");
        assertNotNull(waiting);
        assertEquals(2, waiting.get("count"));
        assertEquals(List.of("答辩状.pdf", "证据目录.pdf"), waiting.get("names"));
        assertEquals(0, hashCalls[0], "the view never reads a file");
        // 落定、入队：不再「等」，lastRun 是 QUEUED（AI 面板与列表当作在跑）
        clock.advanceSeconds(20);
        assertEquals(1, engine.sweepNewFiles());
        Map<String, Object> view = service.assignmentView(reload(a));
        assertNull(view.get("waitingFiles"));
        assertEquals(AssistantAssignmentRun.QUEUED, ((Map<String, Object>) view.get("lastRun")).get("status"));
        assertNull(((Map<String, Object>) view.get("lastRun")).get("entryId"), "a queued run has no entry yet");
        // 暂停的交办照样报等着的份数（复审 19 跟进 5，界面说「等恢复后再读」而不是「稍后开始」）；定时的不说「等」
        file("又一份.pdf", "w-3", "sha-w3", clock.now());
        AssistantAssignment paused = reload(a);
        paused.setState(AssistantAssignment.PAUSED);
        assertEquals(1, ((Map<String, Object>) service.assignmentView(paused).get("waitingFiles")).get("count"));
        assertNull(service.assignmentView(daily("09:00", clock.now().plusHours(1))).get("waitingFiles"));
    }

    @Test
    @org.junit.jupiter.api.DisplayName("5 秒一扫也便宜：没有新行、或新行全都见过时，不读文件、不算哈希、不查树骨架")
    void aSweepWithNothingNewDoesNoFileIo() {
        ProjectFileRepository counting = mock(ProjectFileRepository.class, org.mockito.AdditionalAnswers.delegatesTo(files));
        AssignmentService svc = new AssignmentService(assignments, runs, members, projects, counting, seen, cost, clock);
        AssignmentEngine e = new AssignmentEngine(assignments, runs, seen, counting, svc, cost, runner, outputs,
                new TransactionTemplate(transactions), true, clock, f -> { hashCalls[0]++; return shas.get(f.getId()); });
        file("旧文件.pdf", "old-1", "sha-old", clock.now().minusHours(3));
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        a.setFileWatermark(files.maxIdInProject(PROJECT));
        assignments.save(a);

        for (int i = 0; i < 5; i++) assertEquals(0, e.sweepNewFiles());
        assertEquals(0, hashCalls[0]);
        verify(counting, never()).findTreeSkeletonByProjectId(anyLong());

        // 一份新文件读过、入队之后：之后每轮只剩「水位之后的行」与一条「见过」的 IN 查询
        file("新文件.pdf", "new-1", "sha-new", clock.now().minusMinutes(1));
        assertEquals(1, e.sweepNewFiles());
        int hashed = hashCalls[0];
        clearInvocations(counting);
        for (int i = 0; i < 5; i++) assertEquals(0, e.sweepNewFiles());
        assertEquals(hashed, hashCalls[0], "seen files are not hashed again");
        verify(counting, never()).findTreeSkeletonByProjectId(anyLong());
        verify(counting, times(5)).findByProjectIdAndIsFolderFalseAndIsDeletedFalseAndIdGreaterThan(anyLong(), anyLong());
    }

    // ---------------------------------------------------------------- 拍摄走查 F1 复审：新文件水位前移

    /** 这件交办所有还没结束的运行记为成功（扮演跑完了的运行）。 */
    void finishRuns(AssistantAssignment a) {
        for (AssistantAssignmentRun r : runsOf(a)) {
            if (AssignmentService.TERMINAL.contains(r.getStatus())) continue;
            r.setStatus(AssistantAssignmentRun.SUCCEEDED);
            r.setFinishedAt(clock.now());
            runs.save(r);
        }
    }

    AssistantAssignment watermarked() {
        AssistantAssignment a = assignment(AssistantAssignment.NEW_FILE);
        Long max = files.maxIdInProject(PROJECT);
        a.setFileWatermark(max == null ? 0L : max);
        return assignments.save(a);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("文件都跑完之后，水位越过它们：稳态一次扫描取回 0 行，也不查「见过」")
    void afterTheFilesHaveRunTheSweepReadsNothing() {
        AssistantAssignment a = watermarked();
        for (int i = 0; i < 30; i++) file("材料" + i + ".pdf", "wm-" + i, "sha-wm-" + i, clock.now().minusMinutes(5));
        // 30 份：每次最多读 20 份，两次运行
        for (int round = 0; round < 3; round++) {
            engine.sweepNewFiles();
            finishRuns(a);
        }
        assertEquals(2, runsOf(a).size());
        engine.sweepNewFiles();
        assertNotEquals(files.maxIdInProject(PROJECT), reload(a).getFileWatermark(), "not past rows younger than an hour");
        clock.advanceSeconds(3600);
        engine.sweepNewFiles();   // 进来超过一小时：这一轮把水位推过去
        Long last = files.maxIdInProject(PROJECT);
        assertEquals(last, reload(a).getFileWatermark(), "the watermark is past every settled file");
        assertTrue(files.findByProjectIdAndIsFolderFalseAndIsDeletedFalseAndIdGreaterThan(PROJECT, last).isEmpty());

        AssistantAssignmentSeenFileRepository seenSpy = mock(AssistantAssignmentSeenFileRepository.class,
                org.mockito.AdditionalAnswers.delegatesTo(seen));
        AssignmentService svc = new AssignmentService(assignments, runs, members, projects, files, seenSpy, cost, clock);
        AssignmentEngine e = new AssignmentEngine(assignments, runs, seenSpy, files, svc, cost, runner, outputs,
                new TransactionTemplate(transactions), true, clock, f -> { hashCalls[0]++; return shas.get(f.getId()); });
        int hashed = hashCalls[0];
        for (int i = 0; i < 5; i++) assertEquals(0, e.sweepNewFiles());
        verify(seenSpy, never()).findSeenRuns(anyLong(), any());
        assertEquals(hashed, hashCalls[0]);
        assertEquals(2, runsOf(a).size(), "nothing runs twice");
    }

    @Test
    @org.junit.jupiter.api.DisplayName("还在等落定的、排队中的、还没内容的文件挡住水位：只越过它前面连续了结的那一段")
    void aWaitingFileBlocksTheAdvance() {
        AssistantAssignment a = watermarked();
        long start = reload(a).getFileWatermark();
        ProjectFile done = file("已读.pdf", "b-1", "sha-b1", clock.now().minusMinutes(5));
        assertEquals(1, engine.sweepNewFiles());
        assertEquals(start, reload(a).getFileWatermark(), "a queued run's files are not settled: pause could put them back");
        finishRuns(a);
        clock.advanceSeconds(3600);
        ProjectFile waiting = file("刚进来.pdf", "b-2", "sha-b2", clock.now().minusSeconds(3));
        ProjectFile later = file("后面一份.pdf", "b-3", "sha-b3", clock.now().minusSeconds(3));
        assertEquals(0, engine.sweepNewFiles(), "still inside the quiet window");
        assertEquals(done.getId(), reload(a).getFileWatermark(), "advances to the settled file, not past the waiting one");
        // 一份还没内容的（大小 0）：写进内容后会算新文件，挡住
        clock.advanceSeconds(20);
        assertEquals(1, engine.sweepNewFiles());
        finishRuns(a);
        ProjectFile empty = file("空的.pdf", "b-4", null, clock.now().minusMinutes(5));
        empty.setFileSize(0L);
        files.save(empty);
        clock.advanceSeconds(3600);
        engine.sweepNewFiles();
        assertEquals(later.getId(), reload(a).getFileWatermark(), "stops before the empty file");
        // AI 助手自己产出的（永远不算新文件）不挡
        ProjectFile own = file("交办产出.docx", "b-5", "sha-b5", clock.now().minusMinutes(5));
        own.setMetaJson("{\"origin\":\"assignment\"}");
        files.save(own);
        empty.setFileSize(10L);
        empty.setUpdatedAt(clock.now().minusMinutes(1));
        files.save(empty);
        shas.put(empty.getId(), "sha-b4");
        assertEquals(1, engine.sweepNewFiles(), "the empty file got its content and counts now");
        finishRuns(a);
        clock.advanceSeconds(3600);
        engine.sweepNewFiles();
        assertEquals(own.getId(), reload(a).getFileWatermark(), "excluded-forever files are passed");
    }

    @Test
    @org.junit.jupiter.api.DisplayName("暂停撤回排队的运行、文件放回「没见过」：水位没越过它们，恢复后照样读一次")
    void pauseAndResumeStillReadsTheFilesOnce() {
        AssistantAssignment a = watermarked();
        long start = reload(a).getFileWatermark();
        file("暂停前进来的.pdf", "p2-1", "sha-p2-1", clock.now().minusMinutes(5));
        assertEquals(1, engine.sweepNewFiles());
        engine.sweepNewFiles();
        assertEquals(start, reload(a).getFileWatermark());
        service.update(a.getId(), USER, null, null, AssistantAssignment.PAUSED);
        assertTrue(runsOf(a).isEmpty(), "the queued run was withdrawn");
        assertFalse(seen.existsByAssignmentIdAndFileUid(a.getId(), "p2-1"), "its file is back to unseen");
        assertEquals(start, reload(a).getFileWatermark(), "the watermark never moved past it");
        service.update(a.getId(), USER, null, null, AssistantAssignment.ACTIVE);
        assertEquals(1, engine.sweepNewFiles(), "read after resume");
        finishRuns(a);
        clock.advanceSeconds(3600);
        engine.sweepNewFiles();
        assertEquals(0, engine.sweepNewFiles(), "and only once");
        assertEquals(1, runsOf(a).size());
        assertTrue(reload(a).getFileWatermark() > start);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("决定：在交办读到之前就进了回收站、水位越过之后才还原的文件，不算新文件")
    void aFileRestoredFromTrashAfterTheWatermarkPassedIsNotNew() {
        AssistantAssignment a = watermarked();
        ProjectFile trashed = file("删掉的.pdf", "t-1", "sha-t1", clock.now().minusMinutes(5));
        trashed.setIsDeleted(true);
        files.save(trashed);
        ProjectFile kept = file("留下的.pdf", "t-2", "sha-t2", clock.now().minusMinutes(5));
        assertEquals(1, engine.sweepNewFiles());
        finishRuns(a);
        clock.advanceSeconds(3600);
        engine.sweepNewFiles();
        assertEquals(kept.getId(), reload(a).getFileWatermark());
        trashed.setIsDeleted(false);
        files.save(trashed);
        assertEquals(0, engine.sweepNewFiles());
        assertEquals(1, runsOf(a).size());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("复审 F11-1：读不到、已放弃的文件不再算「在等」，也不挡水位")
    void aFileGivenUpAsUnreadableIsNoLongerWaiting() {
        AssistantAssignment a = watermarked();
        ProjectFile broken = file("加密扫描件.pdf", "u-1", null, clock.now().minusMinutes(5));   // 哈希读不到
        assertNotNull(service.assignmentView(reload(a)).get("waitingFiles"));
        for (int i = 0; i < AssignmentEngine.MAX_HASH_ATTEMPTS; i++) {
            assertEquals(0, engine.sweepNewFiles());
            clock.advanceSeconds(5);
        }
        assertNull(service.assignmentView(reload(a)).get("waitingFiles"), "given up: not waiting any more");
        assertEquals(1, runsOf(a).size(), "one 没能读取 entry instead");
        clock.advanceSeconds(3600);
        engine.sweepNewFiles();
        assertEquals(broken.getId(), reload(a).getFileWatermark(), "and it does not hold the watermark");
    }

    // ---------------------------------------------------------------- 读不到的文件不许悄悄跳过

    /** 一直扫到引擎放弃（落定后约 5 分钟），每轮 5 秒，顺带派发。 */
    void sweepUntilGivenUp(AssignmentEngine e) {
        for (int i = 0; i < AssignmentEngine.MAX_HASH_ATTEMPTS + 2; i++) {
            e.sweepNewFiles();
            e.dispatch();
            clock.advanceSeconds(5);
        }
    }

    AssignmentEngine freshEngine() {   // 扮演重启：同一个库，内存里的计数全没了
        return new AssignmentEngine(assignments, runs, seen, files, service, cost, runner, outputs,
                new TransactionTemplate(transactions), true, clock, f -> { hashCalls[0]++; return shas.get(f.getId()); });
    }

    @Test
    @org.junit.jupiter.api.DisplayName("读不到的文件：恰好一条「没能读取」的回报（FAILED / UNREADABLE、不计费、不调模型）；重启不会多出第二条")
    void anUnreadableFileGivesExactlyOneEntryAndNoModelCall() {
        AssistantAssignment a = watermarked();
        ProjectFile broken = file("加密扫描件.pdf", "ur-1", null, clock.now().minusMinutes(5));
        sweepUntilGivenUp(engine);
        List<AssistantAssignmentRun> all = runsOf(a);
        assertEquals(1, all.size());
        AssistantAssignmentRun r = all.get(0);
        assertEquals(AssistantAssignmentRun.FAILED, r.getStatus());
        assertEquals(AssignmentTexts.UNREADABLE, r.getFailureCode());
        assertEquals(AssistantAssignmentRun.COST_NONE, r.getCostState());
        assertNull(r.getConversationId());
        assertTrue(runner.started.isEmpty(), "no model call");
        assertEquals("没能读取“加密扫描件.pdf”，这份文件没有处理。", service.entryBody(r));
        assertEquals("加密扫描件.pdf", AssignmentService.triggerLabel(r, reload(a)));
        assertTrue(service.canRetry(r, reload(a)));
        assertNull(service.assignmentView(reload(a)).get("waitingFiles"));
        // 重启：内存里的计数与放弃状态都没了，但见过表里有它——不再读、不多出一条
        int hashed = hashCalls[0];
        sweepUntilGivenUp(freshEngine());
        assertEquals(1, runsOf(a).size(), "a restart does not add a second entry");
        assertEquals(hashed, hashCalls[0], "and does not try the file again");
        assertTrue(reload(r).getTriggerDetail().contains("\"id\":" + broken.getId()), "the entry names the file it skipped");
    }

    @Test
    @org.junit.jupiter.api.DisplayName("重试「没能读取」：还读不到就原样留着、不排运行；读得到了就跑一次，旧的那条记为已忽略（已重新排队）")
    void retryingAnUnreadableEntryRunsOnceWhenTheFileIsReadable() {
        AssistantAssignment a = watermarked();
        ProjectFile broken = file("扫描件.pdf", "ur-2", null, clock.now().minusMinutes(5));
        sweepUntilGivenUp(engine);
        AssistantAssignmentRun entry = runsOf(a).get(0);
        IllegalArgumentException still = assertThrows(IllegalArgumentException.class, () -> service.retry(entry.getId(), USER));
        assertTrue(still.getMessage().contains("仍然读不到“扫描件.pdf”"), still.getMessage());
        assertEquals(AssistantAssignmentRun.PENDING, reload(entry).getDecision(), "the entry stays as it was");
        assertEquals(1, runsOf(a).size(), "no run queued, no duplicate");
        shas.put(broken.getId(), "sha-now-readable");
        AssistantAssignmentRun again = service.retry(entry.getId(), USER);
        assertEquals(AssistantAssignmentRun.QUEUED, again.getStatus());
        assertEquals(AssistantAssignmentRun.IGNORED, reload(entry).getDecision(), "the old entry reads 已重新排队");
        assertEquals(again.getId(), service.retry(entry.getId(), USER).getId(), "a second click is the same run");
        engine.dispatch();
        assertEquals(List.of(again.getId()), runner.started, "the instruction runs once on that file");
        assertTrue(reload(again).getTriggerDetail().contains("扫描件.pdf"));
    }

    @Test
    @org.junit.jupiter.api.DisplayName("还在复制（大小一直在变）的文件：一条「没能读取」都没有")
    void aFileStillBeingCopiedGivesNoEntry() {
        AssistantAssignment a = watermarked();
        ProjectFile copying = file("大文件.zip", "cp-1", null, clock.now());
        for (int i = 0; i < AssignmentEngine.MAX_HASH_ATTEMPTS * 2; i++) {
            copying.setFileSize(copying.getFileSize() + 1000);
            copying.setUpdatedAt(clock.now());
            copying = files.save(copying);
            engine.sweepNewFiles();
            clock.advanceSeconds(5);
        }
        assertTrue(runsOf(a).isEmpty());
        assertEquals(0, hashCalls[0], "never read while it changes");
    }

    @Test
    @org.junit.jupiter.api.DisplayName("一批三份、一份读不到：那两份照常跑，回报里说有 1 份没能读取；另有一条「没能读取」")
    void aBatchWithOneUnreadableFileSaysSoInItsEntry() {
        AssistantAssignment a = watermarked();
        file("起诉状.pdf", "bt-1", "sha-bt-1", clock.now().minusMinutes(5));
        ProjectFile bad = file("证据扫描.pdf", "bt-2", null, clock.now().minusMinutes(5));
        file("答辩状.pdf", "bt-3", "sha-bt-3", clock.now().minusMinutes(5));
        // 一分钟内整批等它，过了就先跑那两份
        for (int i = 0; i < 14; i++) { engine.sweepNewFiles(); clock.advanceSeconds(5); }
        List<AssistantAssignmentRun> batch = runsOf(a);
        assertEquals(1, batch.size());
        AssistantAssignmentRun run = batch.get(0);
        assertTrue(run.getTriggerDetail().contains("起诉状.pdf") && run.getTriggerDetail().contains("答辩状.pdf")
                && !run.getTriggerDetail().contains("证据扫描.pdf"), run.getTriggerDetail());
        run.setStatus(AssistantAssignmentRun.SUCCEEDED);
        run.setDid("读了两份文件。");
        run.setFinishedAt(clock.now());
        run = runs.save(run);
        assertEquals("读了两份文件。", service.entryBody(run), "not given up yet: nothing said");
        sweepUntilGivenUp(engine);
        List<AssistantAssignmentRun> unreadable = runsOf(a).stream()
                .filter(r -> AssignmentTexts.UNREADABLE.equals(r.getFailureCode())).toList();
        assertEquals(1, unreadable.size());
        assertTrue(unreadable.get(0).getTriggerDetail().contains("\"id\":" + bad.getId()));
        assertEquals("读了两份文件。\n另有 1 份文件没能读取，没有处理，各有一条单独的回报。", service.entryBody(reload(run)));
        assertEquals(2, runsOf(a).size());
    }

    // ---------------------------------------------------------------- 复审 R14-1：孤儿见过行、一件出错不拦别的

    @Test
    @org.junit.jupiter.api.DisplayName("复审 R14-1：见过行挂着已不存在的运行，不抛错，那份文件照常读一次")
    void anOrphanedSeenRowDoesNotThrowAndTheFileRunsOnce() {
        AssistantAssignment a = watermarked();
        file("孤儿.pdf", "or-1", "sha-or-1", clock.now().minusMinutes(5));
        com.checkba.model.entity.AssistantAssignmentSeenFile orphan = new com.checkba.model.entity.AssistantAssignmentSeenFile();
        orphan.setAssignmentId(a.getId()); orphan.setFileUid("or-1"); orphan.setSha256("sha-or-1");
        orphan.setRunId(987654L); orphan.setCreatedAt(clock.now());
        seen.save(orphan);
        assertDoesNotThrow(() -> service.assignmentView(reload(a)));
        assertNotNull(service.assignmentView(reload(a)).get("waitingFiles"), "a seen row whose run is gone counts as not seen");
        assertEquals(1, engine.sweepNewFiles());
        assertEquals(0, engine.sweepNewFiles());
        assertEquals(1, runsOf(a).size(), "runs once");
    }

    @Test
    @org.junit.jupiter.api.DisplayName("复审 R14-1：暂停时只删了排队的运行就崩了（孤儿见过行留着），恢复后下一轮照常读那份文件")
    void aCrashBetweenTheTwoDeletesRecoversOnTheNextSweep() {
        AssistantAssignment a = watermarked();
        file("崩溃前.pdf", "cr-1", "sha-cr-1", clock.now().minusMinutes(5));
        assertEquals(1, engine.sweepNewFiles());
        assignments.pauseIfActive(a.getId(), AssignmentTexts.USER, clock.now());
        assertEquals(1, runs.deleteQueuedExceptRetries(a.getId()));   // 第一步做了，第二步（deleteOrphaned）没做
        assertTrue(seen.existsByAssignmentIdAndFileUid(a.getId(), "cr-1"), "the orphan is left behind");
        service.update(a.getId(), USER, null, null, AssistantAssignment.ACTIVE);
        assertEquals(1, engine.sweepNewFiles(), "recovers: the file is read again once");
        assertEquals(0, engine.sweepNewFiles());
        assertEquals(1, runsOf(a).size());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("复审 R14-1：一件交办出错（扫描、派发）不拦另一件")
    void oneFailingInstructionDoesNotStopAnother() {
        AssistantAssignment broken = watermarked();
        AssistantAssignment fine = watermarked();
        file("共同的新文件.pdf", "iso-1", "sha-iso-1", clock.now().minusMinutes(5));
        // 扫描：坏的那件在查「见过」时抛错
        AssistantAssignmentSeenFileRepository flaky = mock(AssistantAssignmentSeenFileRepository.class, org.mockito.AdditionalAnswers.delegatesTo(seen));
        doThrow(new IllegalStateException("boom")).when(flaky).findSeenRuns(org.mockito.ArgumentMatchers.eq(broken.getId()), any());
        AssignmentService svc = new AssignmentService(assignments, runs, members, projects, files, flaky, cost, clock);
        AssignmentEngine e = new AssignmentEngine(assignments, runs, flaky, files, svc, cost, runner, outputs,
                new TransactionTemplate(transactions), true, clock, f -> shas.get(f.getId()));
        assertEquals(1, e.sweepNewFiles(), "the other instruction still queues its run");
        assertEquals(1, runsOf(fine).size());
        assertTrue(runsOf(broken).isEmpty());
        // 派发：坏的那件开跑前的上限检查抛错，另一件照常开跑
        queued(broken, "sched:boom");
        doThrow(new IllegalStateException("boom")).when(cost).capBlock(org.mockito.ArgumentMatchers.argThat(x -> x != null && broken.getId().equals(x.getId())), any());
        assertDoesNotThrow(() -> e.dispatch());
        assertTrue(runner.started.contains(runsOf(fine).get(0).getId()), "the other run started");
    }

    @Test
    @org.junit.jupiter.api.DisplayName("代价：5000 份已跑完的文件之后，水位不动时每轮取回 5000 行；前移之后取回 0 行")
    void costOfASweepOnABusyMatter() {
        AssistantAssignment a = watermarked();
        long original = reload(a).getFileWatermark();
        AssistantAssignmentRun done = queued(a, "files:bulk");
        done.setStatus(AssistantAssignmentRun.SUCCEEDED);
        done.setFinishedAt(clock.now());
        done = runs.save(done);
        List<ProjectFile> rows = new java.util.ArrayList<>();
        for (int i = 0; i < 5000; i++) {
            ProjectFile f = new ProjectFile();
            f.setProjectId(PROJECT); f.setIsFolder(false); f.setIsDeleted(false); f.setName("f" + i + ".pdf");
            f.setFileType("pdf"); f.setFileSize(1234L); f.setSortOrder(0); f.setUserId(USER); f.setUid("bulk-" + i);
            f.setCreatedAt(clock.now().minusMinutes(5)); f.setUpdatedAt(clock.now().minusMinutes(5));
            rows.add(f);
        }
        files.saveAll(rows);
        List<com.checkba.model.entity.AssistantAssignmentSeenFile> marks = new java.util.ArrayList<>();
        for (int i = 0; i < 5000; i++) {
            com.checkba.model.entity.AssistantAssignmentSeenFile m = new com.checkba.model.entity.AssistantAssignmentSeenFile();
            m.setAssignmentId(a.getId()); m.setFileUid("bulk-" + i); m.setSha256("s" + i); m.setRunId(done.getId()); m.setCreatedAt(clock.now());
            marks.add(m);
        }
        seen.saveAll(marks);
        // 水位不动（修复前）：每轮都要把 5000 行取回来、分 10 批查「见过」
        AssistantAssignment stale = reload(a);
        for (int i = 0; i < 3; i++) service.scanNewFiles(stale);   // 预热
        long t0 = System.nanoTime();
        AssignmentService.NewFileScan scan = null;
        for (int i = 0; i < 10; i++) scan = service.scanNewFiles(stale);
        double staleMs = (System.nanoTime() - t0) / 10 / 1e6;
        assertTrue(scan.candidates().isEmpty());
        // 前移（进来超过一小时之后）
        clock.advanceSeconds(3600);
        engine.sweepNewFiles();
        AssistantAssignment moved = reload(a);
        assertTrue(moved.getFileWatermark() > original);
        t0 = System.nanoTime();
        for (int i = 0; i < 10; i++) engine.sweepNewFiles();
        double movedMs = (System.nanoTime() - t0) / 10 / 1e6;
        assertTrue(files.findByProjectIdAndIsFolderFalseAndIsDeletedFalseAndIdGreaterThan(PROJECT, moved.getFileWatermark()).isEmpty());
        System.out.printf("[assignment-sweep-cost] 5000 settled rows: stale watermark %.1f ms/scan (5000 rows, 10 seen lookups + 1 run lookup); "
                + "advanced watermark %.2f ms/sweep (0 rows)%n", staleMs, movedMs);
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

    /** The way the service sets it: a plain save leaves the mark as it is. */
    private void mark(ProjectFile f, boolean blocked) {
        files.saveAndFlush(f);
        assertEquals(1, files.updateAiBlock(f.getId(), blocked, clock.now(), null, null, false));
        entities.clear();
    }

    @Test
    @org.junit.jupiter.api.DisplayName("a new file kept from the AI starts no run, and is read once it is switched back")
    void aNewFileKeptFromTheAiWaitsUntilItIsSwitchedBack() {
        AssistantAssignment a = watermarked();
        long start = reload(a).getFileWatermark();
        ProjectFile kept = file("青禾示例有限公司合同.pdf", "kept-1", "sha-kept-1", clock.now().minusMinutes(5));
        mark(kept, true);
        assertEquals(0, engine.sweepNewFiles());
        clock.advanceSeconds(7200);
        assertEquals(0, engine.sweepNewFiles());
        assertEquals(start, reload(a).getFileWatermark(), "the watermark does not pass it");
        mark(kept, false);
        engine.sweepNewFiles();
        engine.sweepNewFiles();
        assertEquals(1, runsOf(a).size(), "read once after a lawyer switched it back");
    }

    @Test
    @org.junit.jupiter.api.DisplayName("a file marked while its run waits, and other marked files, are not named in the prompt")
    void aRunNamesNoFileKeptFromTheAi() {
        watermarked();
        ProjectFile trigger = file("青禾示例有限公司合同.pdf", "kept-2", "sha-kept-2", clock.now().minusMinutes(5));
        ProjectFile other = file("青禾示例有限公司章程.pdf", "kept-3", "sha-kept-3", clock.now().minusDays(9));
        file("普通材料.pdf", "kept-4", "sha-kept-4", clock.now().minusMinutes(5));
        mark(other, true);
        assertEquals(1, engine.sweepNewFiles());
        mark(trigger, true);
        engine.dispatch();
        assertTrue(runner.lastPrompt.contains("普通材料.pdf"), runner.lastPrompt);
        assertTrue(runner.lastPrompt.contains("一份不给 AI 看的文件"), runner.lastPrompt);
        assertFalse(runner.lastPrompt.contains("青禾示例有限公司"), runner.lastPrompt);
    }
}
