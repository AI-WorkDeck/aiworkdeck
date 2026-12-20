// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.repository.AssistantAssignmentRepository;
import com.checkba.repository.AssistantAssignmentRunRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LangText;
import com.checkba.service.ProjectMemberService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 接受 / 忽略 / 重试的回包带的是新状态（dev-board#2509）。
 * 一个请求里只有一个持久化上下文（open-in-view，这里是测试事务）：批量 update 之后再读，
 * 不清缓存就读回旧实体，回包里 decision 还是 PENDING。
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:assignment-decision-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class AssignmentDecisionReplyTest {

    static final Long USER = 3L;

    @Autowired AssistantAssignmentRepository assignments;
    @Autowired AssistantAssignmentRunRepository runs;
    @Autowired ProjectFileRepository files;
    @Autowired ProjectRepository projects;

    AssignmentService service;
    AssistantAssignment assignment;

    @BeforeEach
    void setUp() {
        LangText.reset();
        Clock clock = Clock.fixed(LocalDateTime.of(2026, 12, 18, 10, 0).atZone(ZoneId.of("Asia/Shanghai")).toInstant(),
                ZoneId.of("Asia/Shanghai"));
        ProjectMemberService members = mock(ProjectMemberService.class);
        when(members.hasReadPermission(anyLong(), anyLong())).thenReturn(true);
        when(members.isClient(anyLong(), anyLong())).thenReturn(false);
        service = new AssignmentService(assignments, runs, members, projects, files,
                mock(com.checkba.repository.AssistantAssignmentSeenFileRepository.class), mock(AssignmentCost.class), clock);
        AssistantAssignment a = new AssistantAssignment();
        a.setProjectId(7L);
        a.setUserId(USER);
        a.setTitle("新文件摘要");
        a.setInstruction("出摘要和风险清单");
        a.setTriggerType(AssistantAssignment.NEW_FILE);
        a.setState(AssistantAssignment.ACTIVE);
        a.setCapCents(500L);
        a.setCapCurrency("USD");
        a.setActivatedAt(LocalDateTime.of(2026, 12, 18, 9, 0));
        a.setCreatedAt(LocalDateTime.of(2026, 12, 18, 9, 0));
        a.setUpdatedAt(LocalDateTime.of(2026, 12, 18, 9, 0));
        assignment = assignments.save(a);
    }

    @AfterEach
    void tearDown() {
        LangText.reset();
    }

    AssistantAssignmentRun finished(String status, String key) {
        AssistantAssignmentRun r = new AssistantAssignmentRun();
        r.setAssignmentId(assignment.getId());
        r.setProjectId(7L);
        r.setUserId(USER);
        r.setIdempotencyKey(key);
        r.setTriggerType(AssistantAssignment.NEW_FILE);
        r.setTriggerDetail("{\"files\":[]}");
        r.setStatus(status);
        r.setDecision(AssistantAssignmentRun.PENDING);
        r.setQueuedAt(LocalDateTime.of(2026, 12, 18, 9, 30));
        r.setFinishedAt(LocalDateTime.of(2026, 12, 18, 9, 40));
        return runs.save(r);
    }

    @Test
    void acceptAndIgnoreRepliesCarryTheNewDecision() {
        AssistantAssignmentRun accepted = finished(AssistantAssignmentRun.SUCCEEDED, "k-accept");
        AssistantAssignmentRun ignored = finished(AssistantAssignmentRun.SUCCEEDED, "k-ignore");

        // the same reads the controller does after deciding
        service.decide(accepted.getId(), USER, AssistantAssignmentRun.ACCEPTED);
        assertEquals(AssistantAssignmentRun.ACCEPTED,
                service.entryView(service.requireOwnEntry(accepted.getId(), USER)).get("decision"));
        service.decide(ignored.getId(), USER, AssistantAssignmentRun.IGNORED);
        var view = service.entryView(service.requireOwnEntry(ignored.getId(), USER));
        assertEquals(AssistantAssignmentRun.IGNORED, view.get("decision"));
        assertNotNull(runs.findById(ignored.getId()).orElseThrow().getReadAt(), "deciding also marks it read");
    }

    @Test
    void retryLeavesTheOldEntryIgnored() {
        AssistantAssignmentRun failed = finished(AssistantAssignmentRun.FAILED, "k-failed");
        AssistantAssignmentRun fresh = service.retry(failed.getId(), USER);
        assertEquals(AssistantAssignmentRun.QUEUED, fresh.getStatus());
        assertEquals(AssistantAssignmentRun.IGNORED,
                service.entryView(service.requireOwnEntry(failed.getId(), USER)).get("decision"));
    }

    @Test
    void acceptedIsTerminalAtJavaAndSqlLayersWhileIgnoredCanReopen() {
        AssistantAssignmentRun accepted = finished(AssistantAssignmentRun.SUCCEEDED, "k-terminal-accept");
        service.decide(accepted.getId(), USER, AssistantAssignmentRun.ACCEPTED);
        assertEquals(AssistantAssignmentRun.ACCEPTED,
                runs.findById(accepted.getId()).orElseThrow().getDecision());

        // Repeat ACCEPTED is idempotent
        service.decide(accepted.getId(), USER, AssistantAssignmentRun.ACCEPTED);
        assertEquals(AssistantAssignmentRun.ACCEPTED,
                runs.findById(accepted.getId()).orElseThrow().getDecision());

        // Neither IGNORED (two-step bypass) nor PENDING may overwrite ACCEPTED at service layer
        assertThrows(IllegalArgumentException.class,
                () -> service.decide(accepted.getId(), USER, AssistantAssignmentRun.IGNORED));
        assertThrows(IllegalArgumentException.class,
                () -> service.decide(accepted.getId(), USER, AssistantAssignmentRun.PENDING));

        // Atomic SQL predicate also rejects overwriting ACCEPTED directly
        assertEquals(0, runs.updateDecision(accepted.getId(), AssistantAssignmentRun.IGNORED));
        assertEquals(0, runs.updateDecision(accepted.getId(), AssistantAssignmentRun.PENDING));
        assertEquals(AssistantAssignmentRun.ACCEPTED,
                runs.findById(accepted.getId()).orElseThrow().getDecision());

        // IGNORED entries can still reopen cleanly to PENDING
        AssistantAssignmentRun ignored = finished(AssistantAssignmentRun.SUCCEEDED, "k-reopen-ignored");
        service.decide(ignored.getId(), USER, AssistantAssignmentRun.IGNORED);
        service.decide(ignored.getId(), USER, AssistantAssignmentRun.PENDING);
        assertEquals(AssistantAssignmentRun.PENDING,
                runs.findById(ignored.getId()).orElseThrow().getDecision());
    }

    @Test
    void pendingEntryForFileReturnsOnlyPendingSucceededEntryForOwnFile() {
        AssistantAssignmentRun run = finished(AssistantAssignmentRun.SUCCEEDED, "k-pending-file");
        run.setOutputFileId(88L);
        run = runs.save(run);

        var found = service.pendingEntryForFile(7L, USER, 88L);
        assertEquals(true, found.isPresent());
        assertEquals(run.getId(), found.orElseThrow().get("id"));
        assertEquals(true, service.pendingEntryForFile(7L, USER, 999L).isEmpty(), "ordinary file has no pending entry");
        assertEquals(true, service.pendingEntryForFile(7L, 999L, 88L).isEmpty(), "other user cannot see entry");

        // Once accepted, in-document banner lookup returns empty
        service.decide(run.getId(), USER, AssistantAssignmentRun.ACCEPTED);
        assertEquals(true, service.pendingEntryForFile(7L, USER, 88L).isEmpty());
    }
}
