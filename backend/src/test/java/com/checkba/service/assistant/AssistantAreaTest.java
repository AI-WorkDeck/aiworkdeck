// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assistant;

import com.checkba.config.GlobalExceptionHandler;
import com.checkba.controller.AssignmentController;
import com.checkba.controller.AssistantController;
import com.checkba.controller.AuthController;
import com.checkba.model.dto.ProjectCreateRequest;
import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.AppLanguageScope;
import com.checkba.service.LangText;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ProjectService;
import com.checkba.service.assignment.AssignmentCost;
import com.checkba.service.assignment.AssignmentDraft;
import com.checkba.service.assignment.AssignmentService;
import com.checkba.service.mobile.MobileAssignmentInboxService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.sql.Connection;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 助理（dev-board#2588）：迁移、默认助理、权限、负责范围、记忆、归属与汇总，真库真服务。 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:assistant-area-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AssistantAreaTest {

    @Autowired UserAssistantRepository assistantRows;
    @Autowired UserAssistantMatterRepository matterRows;
    @Autowired UserAssistantMemoryRepository memoryRows;
    @Autowired AssistantAssignmentRepository assignments;
    @Autowired AssistantAssignmentRunRepository runs;
    @Autowired AssistantAssignmentSeenFileRepository seen;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository projectMembers;
    @Autowired ProjectFileRepository files;
    @Autowired TokenUsageRepository usage;
    @Autowired UserRepository users;
    @Autowired PlatformTransactionManager transactions;
    @Autowired JdbcTemplate jdbc;
    @Autowired jakarta.persistence.EntityManagerFactory emf;

    ProjectService projectService;
    AssignmentService assignmentService;
    AssistantService service;
    AssistantChats chats;
    AssistantMigration migration;
    com.checkba.service.ScratchTransferService transfers;
    MockMvc mvc;
    MockedStatic<AuthController> auth;
    Long alice;
    Long bob;

    @BeforeEach
    void setUp() {
        LangText.reset();
        // 真删工作区要整套存储与版本服务，在 AssistantDeleteAndSaveIntegrationTest 里测；这里只删项目行
        projectService = spy(new ProjectService(projects, projectMembers, users, files, null, null, null, null,
                null, null, null, null, null, mock(org.springframework.context.ApplicationEventPublisher.class)));
        doAnswer(i -> { projects.deleteById(i.getArgument(0)); return null; }).when(projectService).deleteAssistantWorkspace(anyLong());
        ProjectMemberService members = mock(ProjectMemberService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(members, "projectRepository", projects);
        ReflectionTestUtils.setField(members, "projectMemberRepository", projectMembers);
        ReflectionTestUtils.setField(members, "userRepository", users);
        AssignmentCost cost = spy(new AssignmentCost(runs, usage, null, null, null));
        doNothing().when(cost).refreshRecentAsync();
        assignmentService = new AssignmentService(assignments, runs, members, projects, files, seen, cost);
        service = new AssistantService(assistantRows, matterRows, memoryRows, assignments, runs, projects, users,
                projectService, assignmentService, cost, transactions);
        chats = mock(AssistantChats.class);
        service.setChats(chats);
        assignmentService.setAssistants(service);
        migration = new AssistantMigration(assignments, service);
        MobileAssignmentInboxService inbox = new MobileAssignmentInboxService(true, assignmentService, runs, assignments,
                projects, cost, null, null, null, null, Clock.systemDefaultZone(), 1000);
        transfers = mock(com.checkba.service.ScratchTransferService.class);
        AssistantFiles assistantFiles = new AssistantFiles(service, files, projects, members, transfers);
        mvc = MockMvcBuilders.standaloneSetup(new AssistantController(service, inbox, cost, assistantFiles), new AssignmentController(assignmentService, cost))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        alice = user("LAWYER");
        bob = user("LAWYER");
        auth = mockStatic(AuthController.class);
        auth.when(() -> AuthController.getUserIdFromSession("alice")).thenReturn(alice);
        auth.when(() -> AuthController.getUserIdFromSession("bob")).thenReturn(bob);
        auth.when(() -> AuthController.getUserIdFromSession(null)).thenReturn(null);
    }

    @AfterEach
    void tearDown() {
        auth.close();
        seen.deleteAll();
        files.deleteAll();
        runs.deleteAll();
        assignments.deleteAll();
        memoryRows.deleteAll();
        matterRows.deleteAll();
        assistantRows.deleteAll();
        projectMembers.deleteAll();
        projects.deleteAll();
        users.deleteAll();
        LangText.reset();
    }

    // ---------------------------------------------------------------- fixtures

    Long user(String role) {
        User u = new User();
        u.setUsername("assistant-" + UUID.randomUUID());
        u.setDisplayName("Test");
        u.setPassword("test-only");
        u.setRole(role);
        return users.save(u).getId();
    }

    Long project(Long owner, String type, String name) {
        Project p = new Project();
        p.setName(name);
        p.setProjectType(type);
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(owner);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(p.getCreatedAt());
        return projects.save(p).getId();
    }

    void member(Long projectId, Long userId, String role) {
        ProjectMember m = new ProjectMember();
        m.setProjectId(projectId);
        m.setUserId(userId);
        m.setRole(role);
        projectMembers.save(m);
    }

    AssistantAssignment assignment(Long userId, Long projectId, String state, Long assistantId) {
        AssistantAssignment a = new AssistantAssignment();
        a.setUserId(userId);
        a.setProjectId(projectId);
        a.setAssistantId(assistantId);
        a.setTitle("新文件摘要");
        a.setInstruction("先出摘要");
        a.setTriggerType(AssistantAssignment.NEW_FILE);
        a.setState(state);
        a.setCapCents(500L);
        a.setCapCurrency("USD");
        a.setAppLanguage("en-US");
        a.setActivatedAt(LocalDateTime.now());
        a.setCreatedAt(LocalDateTime.now());
        a.setUpdatedAt(LocalDateTime.now());
        a.setFileWatermark(12L);
        a.setVersion(4L);
        return assignments.save(a);
    }

    AssistantAssignmentRun run(AssistantAssignment a, String status, String decision, String costState, Long micros) {
        AssistantAssignmentRun r = new AssistantAssignmentRun();
        r.setAssignmentId(a.getId());
        r.setProjectId(a.getProjectId());
        r.setUserId(a.getUserId());
        r.setIdempotencyKey("files:" + UUID.randomUUID());
        r.setTriggerType(AssistantAssignment.NEW_FILE);
        r.setTriggerDetail("{\"files\":[{\"id\":5,\"name\":\"a.docx\",\"uid\":\"u5\"}]}");
        r.setStatus(status);
        r.setDecision(decision);
        r.setCostState(costState);
        r.setCostMicros(micros);
        r.setCostCurrency(micros == null ? null : "USD");
        r.setQueuedAt(LocalDateTime.now());
        if (!AssistantAssignmentRun.QUEUED.equals(status)) r.setFinishedAt(LocalDateTime.now());
        return runs.save(r);
    }

    static AssignmentDraft draft() {
        return AssignmentDraft.fromArgsJson("{\"title\":\"摘要\",\"instruction\":\"先出摘要\",\"triggerType\":\"NEW_FILE\"}");
    }

    /** ProjectService is not a Spring bean here, so its {@code @Transactional} needs a hand. */
    <T> T inTx(java.util.function.Supplier<T> body) {
        return new org.springframework.transaction.support.TransactionTemplate(transactions).execute(s -> body.get());
    }

    /** 一次 HTTP 请求：open-in-view 让整个请求共用一个会话，先载入的实体一直是同一个旧对象。 */
    void inOneRequest(Runnable body) {
        var em = emf.createEntityManager();
        TransactionSynchronizationManager.bindResource(emf, new EntityManagerHolder(em));
        try {
            body.run();
        } finally {
            TransactionSynchronizationManager.unbindResource(emf);
            em.close();
        }
    }

    Long home(Long userId) {
        return service.ensureDefault(userId).getHomeProjectId();
    }

    UserAssistant scoped(Long userId, String name, Long... projectIds) {
        return service.create(userId, name, null, "litigation", null, false, List.of(projectIds));
    }

    // ---------------------------------------------------------------- migration

    @Test
    void startupMovesEveryAssignmentToItsOwnersDefaultAndChangesNothingElse() {
        Long p1 = project(alice, "BLANK", "甲案");
        Long p2 = project(bob, "BLANK", "乙案");
        AssistantAssignment live = assignment(alice, p1, AssistantAssignment.ACTIVE, null);
        AssistantAssignment deleted = assignment(alice, p1, AssistantAssignment.DELETED, null);
        AssistantAssignment bobs = assignment(bob, p2, AssistantAssignment.PAUSED, null);
        AssistantAssignmentRun r = run(live, AssistantAssignmentRun.SUCCEEDED, AssistantAssignmentRun.PENDING,
                AssistantAssignmentRun.COST_SETTLED, 123_456L);
        AssistantAssignmentSeenFile s = new AssistantAssignmentSeenFile();
        s.setAssignmentId(live.getId());
        s.setFileUid("u5");
        s.setSha256("ab");
        s.setRunId(r.getId());
        s.setCreatedAt(LocalDateTime.now());
        seen.save(s);
        String assignmentRows = "select * from assistant_assignment order by id";
        String runRows = "select * from assistant_assignment_run order by id";
        String seenRows = "select * from assistant_assignment_seen_file order by id";
        List<Map<String, Object>> before = jdbc.queryForList(assignmentRows);
        List<Map<String, Object>> runsBefore = jdbc.queryForList(runRows);
        List<Map<String, Object>> seenBefore = jdbc.queryForList(seenRows);
        assertEquals(1, runsBefore.size());
        assertEquals(1, seenBefore.size());

        migration.onStartup();

        UserAssistant a = only(alice);
        UserAssistant b = only(bob);
        assertTrue(a.getIsDefault() && a.getCoversAll() && b.getIsDefault() && b.getCoversAll());
        assertEquals("My assistant", a.getName(), "no stored app language: named in the language the assignment was set up in");
        assertEquals(a.getId(), assignments.findById(live.getId()).orElseThrow().getAssistantId());
        assertEquals(a.getId(), assignments.findById(deleted.getId()).orElseThrow().getAssistantId());
        assertEquals(b.getId(), assignments.findById(bobs.getId()).orElseThrow().getAssistantId());
        List<Map<String, Object>> after = jdbc.queryForList(assignmentRows);
        assertEquals(runsBefore, jdbc.queryForList(runRows));
        assertEquals(seenBefore, jdbc.queryForList(seenRows));
        for (int i = 0; i < before.size(); i++) {
            assertNull(before.get(i).remove("ASSISTANT_ID"));
            assertNotNull(after.get(i).remove("ASSISTANT_ID"));
        }
        assertEquals(before, after, "only assistant_id is written");

        List<Map<String, Object>> settled = jdbc.queryForList(assignmentRows);
        List<Map<String, Object>> assistantsSettled = jdbc.queryForList("select * from user_assistant order by id");
        migration.onStartup();
        service.listView(alice);
        assertEquals(settled, jdbc.queryForList(assignmentRows));
        assertEquals(assistantsSettled, jdbc.queryForList("select * from user_assistant order by id"));
    }

    @Test
    void oneUserFailingDoesNotStopTheOthersOrTheStartup() {
        Long gone = 987_654L;
        assignment(gone, project(alice, "BLANK", "甲案"), AssistantAssignment.ACTIVE, null);
        AssistantAssignment ok = assignment(bob, project(bob, "BLANK", "乙案"), AssistantAssignment.ACTIVE, null);
        assertDoesNotThrow(() -> migration.onStartup());
        assertEquals(only(bob).getId(), assignments.findById(ok.getId()).orElseThrow().getAssistantId());
        assertTrue(assistantRows.findByUserIdAndDeletedFalseOrderByIsDefaultDescIdAsc(gone).isEmpty());
    }

    private UserAssistant only(Long userId) {
        List<UserAssistant> own = assistantRows.findByUserIdAndDeletedFalseOrderByIsDefaultDescIdAsc(userId);
        assertEquals(1, own.size());
        return own.get(0);
    }

    @Test
    void concurrentFirstVisitsShareOneDefaultAssistantAndOneWorkspace() throws Exception {
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<Long>> tasks = new ArrayList<>();
            for (int n = 0; n < 4; n++) tasks.add(pool.submit(() -> {
                start.await();
                return service.ensureDefault(alice).getId();
            }));
            start.countDown();
            Set<Long> ids = new HashSet<>();
            for (var task : tasks) ids.add(task.get(20, TimeUnit.SECONDS));
            assertEquals(1, ids.size());
        } finally {
            pool.shutdownNow();
        }
        UserAssistant a = only(alice);
        assertEquals(1, projects.findByUserIdOrderByCreatedAtDesc(alice).size());
        Project home = projects.findById(a.getHomeProjectId()).orElseThrow();
        assertEquals(Project.ASSISTANT, home.getProjectType());
        assertTrue(home.getVersionOptOut());
        assertEquals("ADMIN", projectMembers.findByProjectIdAndUserId(home.getId(), alice).orElseThrow().getRole());
        assertEquals("我的助理", a.getName());
    }

    /**
     * #3035: pin the H2 2.3.232 commit/cache-invalidation window instead of racing a start latch.
     * A has inserted but not committed; B caches the empty query. After A's store commits and
     * releases the owner lock, B must read the committed assistant even before H2 invalidates
     * A's table result caches. Both services use real repositories and database transactions.
     * PostgreSQL has no such result cache; there we pause just after the JDBC commit instead.
     * Upstream mechanism: https://github.com/h2database/h2database/issues/4208
     */
    @Test
    void firstVisitRechecksTheDatabaseAfterWaitingForTheOwnerLock() throws Exception {
        CountDownLatch inserted = new CountDownLatch(1);
        CountDownLatch readEmpty = new CountDownLatch(1);
        CountDownLatch readerDone = new CountDownLatch(1);
        AtomicBoolean storeCommitted = new AtomicBoolean();
        UserAssistantRepository writerRows = mock(UserAssistantRepository.class, delegatesTo(assistantRows));
        UserAssistantRepository readerRows = mock(UserAssistantRepository.class, delegatesTo(assistantRows));
        AtomicBoolean firstRead = new AtomicBoolean(true);

        doAnswer(call -> {
            UserAssistant saved = assistantRows.save(call.getArgument(0));
            Connection connection = DataSourceUtils.getConnection(Objects.requireNonNull(jdbc.getDataSource()));
            try {
                if (connection.isWrapperFor(org.h2.jdbc.JdbcConnection.class)) {
                    org.h2.engine.SessionLocal session = (org.h2.engine.SessionLocal)
                            connection.unwrap(org.h2.jdbc.JdbcConnection.class).getSession();
                    org.h2.mvstore.tx.Transaction actual = session.getTransaction();
                    org.h2.mvstore.tx.Transaction gated = mock(org.h2.mvstore.tx.Transaction.class, delegatesTo(actual));
                    doAnswer(commit -> {
                        actual.commit();
                        storeCommitted.set(true);
                        await(readerDone);
                        return null;
                    }).when(gated).commit();
                    // Do not fabricate a query result or change a cache counter: delay only this
                    // existing call boundary in SessionLocal.commit, before markUsedTablesAsUpdated.
                    ReflectionTestUtils.setField(session, "transaction", gated);
                } else {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override public void afterCommit() {
                            storeCommitted.set(true);
                            await(readerDone);
                        }
                    });
                }
            } finally {
                DataSourceUtils.releaseConnection(connection, jdbc.getDataSource());
            }
            inserted.countDown();
            await(readEmpty);
            return saved;
        }).when(writerRows).save(any(UserAssistant.class));
        doAnswer(call -> {
            var result = assistantRows.findFirstByUserIdAndIsDefaultTrueAndDeletedFalseOrderByIdAsc(call.getArgument(0));
            if (firstRead.getAndSet(false)) {
                assertTrue(result.isEmpty(), "B really read before A committed");
                readEmpty.countDown();
            }
            return result;
        }).when(readerRows).findFirstByUserIdAndIsDefaultTrueAndDeletedFalseOrderByIdAsc(alice);
        AssistantService writer = anotherService(writerRows);
        AssistantService reader = anotherService(readerRows);
        var pool = Executors.newFixedThreadPool(2);
        try {
            Future<Long> first = pool.submit(() -> writer.ensureDefault(alice).getId());
            Future<Long> second = pool.submit(() -> {
                try {
                    await(inserted);
                    // Keep B's physical connection: otherwise a pool may give its second query
                    // a different, uncached connection and the test would miss the window.
                    return new TransactionTemplate(transactions).execute(status -> reader.ensureDefault(alice).getId());
                } finally {
                    readerDone.countDown();
                }
            });
            assertEquals(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS));
            assertTrue(storeCommitted.get());
            assertEquals(1, assistantRows.findByUserIdAndDeletedFalseOrderByIsDefaultDescIdAsc(alice).size());
            assertEquals(1, projects.findByUserIdOrderByCreatedAtDesc(alice).size());
        } finally {
            readEmpty.countDown();
            readerDone.countDown();
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(20, TimeUnit.SECONDS));
        }
    }

    private AssistantService anotherService(UserAssistantRepository rows) {
        return new AssistantService(rows, matterRows, memoryRows, assignments, runs, projects, users,
                projectService, assignmentService, mock(AssignmentCost.class), transactions);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(20, TimeUnit.SECONDS), "controlled transaction did not reach its barrier");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    @Test
    void existingDuplicateDefaultsRemainAccessibleWithoutChangingTheirContent() {
        UserAssistant first = service.ensureDefault(alice);
        UserAssistant second = service.create(alice, "Second assistant", null, null, "Keep this persona", true, null);
        jdbc.update("update user_assistant set is_default=true where id=?", second.getId());
        Long matter = project(alice, "BLANK", "Synthetic matter");
        assignment(alice, matter, AssistantAssignment.ACTIVE, first.getId());
        assignment(alice, matter, AssistantAssignment.PAUSED, second.getId());
        for (UserAssistant assistant : List.of(first, second)) {
            jdbc.update("insert into project_ai_message (project_id,user_id,role,content,created_at) values (?,?,?,?,?)",
                    assistant.getHomeProjectId(), alice, "USER", "Synthetic chat " + assistant.getId(), LocalDateTime.now());
        }
        List<String> tables = List.of("user_assistant", "project", "project_member", "project_ai_message", "assistant_assignment");
        Map<String, List<Map<String, Object>>> before = new LinkedHashMap<>();
        tables.forEach(table -> before.put(table, jdbc.queryForList("select * from " + table + " order by id")));
        try {
            migration.onStartup();
            migration.onStartup();
            assertEquals(first.getId(), service.ensureDefault(alice).getId());
            assertEquals(first.getId(), service.ensureDefault(alice).getId());
            assertEquals(first.getHomeProjectId(), service.requireOwnForChat(alice, first.getId()).getHomeProjectId());
            assertEquals(second.getHomeProjectId(), service.requireOwnForChat(alice, second.getId()).getHomeProjectId());
            tables.forEach(table -> assertEquals(before.get(table), jdbc.queryForList("select * from " + table + " order by id"), table));
            assertEquals(1L, jdbc.queryForObject("select count(*) from (select user_id from user_assistant "
                    + "where is_default=true and deleted=false group by user_id having count(*)>1) duplicate_users", Long.class));
        } finally {
            jdbc.update("delete from project_ai_message where user_id=?", alice);
        }
    }

    /** 删助理与新建 / 转交并发：交办最后写下的是一个已删除的助理。 */
    @Test
    void assignmentsLeftOnADeletedOrMissingAssistantAreTakenBack() {
        Long matter = project(alice, "BLANK", "甲案");
        Long def = service.ensureDefault(alice).getId();
        Long kept = scoped(alice, "诉讼助理", matter).getId();
        Long removed = scoped(alice, "旧助理", matter).getId();
        service.delete(alice, removed);
        Long bobs = service.ensureDefault(bob).getId();
        AssistantAssignment late = assignment(alice, matter, AssistantAssignment.ACTIVE, removed);
        AssistantAssignment missing = assignment(alice, matter, AssistantAssignment.ACTIVE, 987_654L);
        AssistantAssignment foreign = assignment(alice, matter, AssistantAssignment.ACTIVE, bobs);
        AssistantAssignment fine = assignment(alice, matter, AssistantAssignment.ACTIVE, kept);
        run(late, "SUCCEEDED", "PENDING", "SETTLED", 1_000_000L);
        String rows = "select * from assistant_assignment order by id";
        List<Map<String, Object>> before = jdbc.queryForList(rows);
        assertEquals(List.of(alice), assignments.findUserIdsWithoutAssistant(), "startup picks these up too");

        Map<String, Object> list = service.listView(alice);

        for (AssistantAssignment a : List.of(late, missing, foreign)) {
            assertEquals(def, assignments.findById(a.getId()).orElseThrow().getAssistantId());
        }
        assertEquals(kept, assignments.findById(fine.getId()).orElseThrow().getAssistantId());
        assertEquals(3, service.assignmentsView(alice, def).size());
        assertEquals(1L, list.get("pendingTotal"));
        List<Map<String, Object>> after = jdbc.queryForList(rows);
        before.forEach(row -> row.remove("ASSISTANT_ID"));
        after.forEach(row -> row.remove("ASSISTANT_ID"));
        assertEquals(before, after, "only assistant_id is written");
        assertTrue(assignments.findUserIdsWithoutAssistant().isEmpty());
    }

    // ---------------------------------------------------------------- hidden workspace

    @Test
    void aMissingWorkspaceIsRebuiltByTheDefaultLookupTheListAndTheDetail() {
        UserAssistant def = service.ensureDefault(alice);
        projects.deleteById(def.getHomeProjectId());
        assertWorkspace(service.ensureDefault(alice).getHomeProjectId(), def.getId());

        UserAssistant extra = service.create(alice, "诉讼助理", null, null, null, null, null);
        projects.deleteById(extra.getHomeProjectId());
        assertWorkspace((Long) service.detailView(alice, extra.getId()).get("homeProjectId"), extra.getId());

        projects.deleteById(assistantRows.homeProjectIdOf(extra.getId()));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) service.listView(alice).get("assistants");
        assertWorkspace((Long) rows.get(1).get("homeProjectId"), extra.getId());
        assertEquals(2, projects.findByUserIdOrderByCreatedAtDesc(alice).size());
    }

    private void assertWorkspace(Long projectId, Long assistantId) {
        assertEquals(Project.ASSISTANT, projects.findById(projectId).orElseThrow().getProjectType());
        assertEquals("ADMIN", projectMembers.findByProjectIdAndUserId(projectId, alice).orElseThrow().getRole());
        assertEquals(assistantId, service.findByHomeProject(projectId).orElseThrow().getId());
    }

    @Test
    void aWorkspaceAnotherRequestJustRebuiltIsNotRebuiltAgain() {
        UserAssistant a = service.ensureDefault(alice);
        projects.deleteById(a.getHomeProjectId());
        inOneRequest(() -> {
            assistantRows.findById(a.getId()).orElseThrow();
            Long rebuilt = project(alice, Project.ASSISTANT, "助理工作区");
            jdbc.update("update user_assistant set home_project_id=? where id=?", rebuilt, a.getId());
            assertEquals(rebuilt, service.detailView(alice, a.getId()).get("homeProjectId"));
        });
        assertEquals(1, projects.findByUserIdOrderByCreatedAtDesc(alice).size());
    }

    @Test
    void theHiddenWorkspaceIsNotAProject() {
        Long matter = project(alice, "BLANK", "甲案");
        Long home = home(alice);
        assertEquals(List.of(matter), projectService.getUserProjects(alice).stream().map(Project::getId).toList());
        assertThrows(IllegalArgumentException.class, () -> inTx(() -> projectService.promoteScratchProject(home, "x", "BLANK", alice)));
        assertEquals(Project.ASSISTANT, projects.findById(home).orElseThrow().getProjectType());
        ProjectCreateRequest request = new ProjectCreateRequest();
        request.setProjectType(Project.ASSISTANT);
        assertThrows(IllegalArgumentException.class, () -> projectService.createProject(request, alice));
        Long scratch = inTx(() -> projectService.getOrCreateScratchProject(alice)).getId();
        assertEquals("BLANK", inTx(() -> projectService.promoteScratchProject(scratch, "x", Project.ASSISTANT, alice)).getProjectType());

        assertEquals(service.ensureDefault(alice).getId(), service.findByHomeProject(home).orElseThrow().getId());
        assertTrue(service.findByHomeProject(matter).isEmpty());
    }

    // ---------------------------------------------------------------- access

    @Test
    void someoneElsesAssistantIs404Everywhere() throws Exception {
        Long id = service.ensureDefault(alice).getId();
        String base = "/api/assistants/" + id;
        String json = "{\"name\":\"x\",\"text\":\"x\",\"coversAll\":true}";
        for (var request : List.of(get(base), put(base).contentType(MediaType.APPLICATION_JSON).content(json), delete(base),
                get(base + "/matters"), put(base + "/matters").contentType(MediaType.APPLICATION_JSON).content(json),
                get(base + "/memories"), post(base + "/memories").contentType(MediaType.APPLICATION_JSON).content(json),
                put(base + "/memories/1").contentType(MediaType.APPLICATION_JSON).content(json), delete(base + "/memories/1"),
                get(base + "/assignments"), get(base + "/entries"))) {
            mvc.perform(request.header("X-Session-Id", "bob")).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value(1));
        }
        mvc.perform(get(base).header("X-Session-Id", "alice")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.persona").isNotEmpty());
        mvc.perform(get("/api/assistants")).andExpect(jsonPath("$.code").value(4010));
    }

    @Test
    void scopeAcceptsOnlyMattersTheUserMayUse() {
        Long own = project(alice, "BLANK", "甲案");
        Long shared = project(bob, "BLANK", "乙案");
        member(shared, alice, "PARTICIPANT");
        Long asClient = project(bob, "BLANK", "丙案");
        member(asClient, alice, "CLIENT");
        Long foreign = project(bob, "BLANK", "丁案");
        Long scratch = inTx(() -> projectService.getOrCreateScratchProject(alice)).getId();
        Long loose = project(alice, Project.LOOSE_FILES, "独立文件");
        UserAssistant a = scoped(alice, "诉讼助理", own, shared);
        assertEquals(Set.of(own, shared), ids(service.coveredMatters(a)));

        for (Long bad : List.of(asClient, foreign, scratch, loose, a.getHomeProjectId(), 999_999L)) {
            assertThrows(IllegalArgumentException.class, () -> service.setMatters(alice, a.getId(), false, List.of(own, bad)));
            assertThrows(IllegalArgumentException.class, () -> scoped(alice, "x", bad));
            assertFalse(service.covers(service.ensureDefault(alice), bad), "coversAll never reaches " + bad);
        }
        assertEquals(Set.of(own, shared), ids(service.coveredMatters(a)), "a refused change leaves the scope as it was");
        assertEquals(Set.of(own, shared), ids(service.coveredMatters(service.ensureDefault(alice))));

        service.setMatters(alice, a.getId(), false, List.of(shared));
        assertEquals(Set.of(shared), ids(service.coveredMatters(a)));
        // the matter is deleted, or access is lost: the leftover row is ignored
        projects.deleteById(shared);
        assertTrue(service.coveredMatters(a).isEmpty());
        assertFalse(service.covers(a, shared));
        assertEquals(0L, service.detailView(alice, a.getId()).get("matterCount"));
    }

    @Test
    void clientAccountsHaveNoAssistants() {
        Long client = user("CLIENT");
        assertThrows(IllegalArgumentException.class, () -> service.ensureDefault(client));
        assertThrows(IllegalArgumentException.class, () -> service.create(client, "x", null, null, null, null, null));
        assertTrue(assistantRows.findByUserIdAndDeletedFalseOrderByIsDefaultDescIdAsc(client).isEmpty());
        assertTrue(projects.findByUserIdOrderByCreatedAtDesc(client).isEmpty());
    }

    private static Set<Long> ids(List<Project> list) {
        return list.stream().map(Project::getId).collect(java.util.stream.Collectors.toSet());
    }

    // ---------------------------------------------------------------- delete and ownership of assignments

    @Test
    void theDefaultStaysAndADeletedAssistantHandsItsAssignmentsOver() throws Exception {
        Long matter = project(alice, "BLANK", "甲案");
        UserAssistant def = service.ensureDefault(alice);
        UserAssistant extra = scoped(alice, "诉讼助理", matter);
        AssistantAssignment live = assignment(alice, matter, AssistantAssignment.ACTIVE, extra.getId());
        AssistantAssignment gone = assignment(alice, matter, AssistantAssignment.DELETED, extra.getId());

        mvc.perform(delete("/api/assistants/" + def.getId()).header("X-Session-Id", "alice")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(1));
        assertEquals(2, assistantRows.findByUserIdAndDeletedFalseOrderByIsDefaultDescIdAsc(alice).size());

        mvc.perform(delete("/api/assistants/" + extra.getId()).header("X-Session-Id", "alice")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.movedAssignments").value(1));
        assertEquals(def.getId(), assignments.findById(live.getId()).orElseThrow().getAssistantId());
        assertEquals(def.getId(), assignments.findById(gone.getId()).orElseThrow().getAssistantId());
        assertFalse(assistantRows.existsById(extra.getId()));
        assertTrue(matterRows.findByAssistantId(extra.getId()).isEmpty());
        verify(projectService).deleteAssistantWorkspace(extra.getHomeProjectId());
        verify(projectService, never()).deleteAssistantWorkspace(def.getHomeProjectId());
        verify(chats, never()).stop(def.getHomeProjectId());
        assertTrue(service.findByHomeProject(extra.getHomeProjectId()).isEmpty());
        mvc.perform(get("/api/assistants/" + extra.getId()).header("X-Session-Id", "alice")).andExpect(status().isNotFound());
    }

    /** 走查：缩小负责范围后，交办留在了不再负责该案件的助理名下。 */
    @Test
    void narrowingTheScopeHandsOverOnlyWhatIsNoLongerCovered() throws Exception {
        Long kept = project(alice, "BLANK", "甲案"), dropped = project(alice, "BLANK", "乙案");
        UserAssistant def = service.ensureDefault(alice);
        UserAssistant extra = scoped(alice, "诉讼助理", kept, dropped);
        AssistantAssignment stays = assignment(alice, kept, AssistantAssignment.ACTIVE, extra.getId());
        AssistantAssignment moves = assignment(alice, dropped, AssistantAssignment.PAUSED, extra.getId());
        AssistantAssignment gone = assignment(alice, dropped, AssistantAssignment.DELETED, extra.getId());

        mvc.perform(put("/api/assistants/" + extra.getId() + "/matters").header("X-Session-Id", "alice")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"coversAll\":false,\"projectIds\":[" + kept + "]}"))
                .andExpect(jsonPath("$.data.movedAssignments").value(1))
                .andExpect(jsonPath("$.data.movedTo", hasSize(1))).andExpect(jsonPath("$.data.movedTo[0]").value(def.getName()))
                .andExpect(jsonPath("$.data.movedToDefault").value(true))
                .andExpect(jsonPath("$.data.matters", hasSize(2)));
        assertEquals(extra.getId(), assignments.findById(stays.getId()).orElseThrow().getAssistantId());
        AssistantAssignment moved = assignments.findById(moves.getId()).orElseThrow();
        assertEquals(def.getId(), moved.getAssistantId());
        assertEquals(List.of(moves.getVersion(), AssistantAssignment.PAUSED), List.of(moved.getVersion(), moved.getState()), "only assistant_id is written");
        assertEquals(def.getId(), assignments.findById(gone.getId()).orElseThrow().getAssistantId());

        // the default gives up the matter: the one assistant that covers it takes over
        service.setMatters(alice, extra.getId(), false, List.of(kept, dropped));
        Map<String, Object> out = service.setMatters(alice, def.getId(), false, List.of(kept));
        assertEquals(List.of(1L, List.of("诉讼助理")), List.of(out.get("movedAssignments"), out.get("movedTo")));
        assertEquals(false, out.get("movedToDefault"));
        assertEquals(extra.getId(), assignments.findById(moves.getId()).orElseThrow().getAssistantId());
        // now nobody else covers it, not even the default: it stays where it is
        out = service.setMatters(alice, extra.getId(), false, List.of(kept));
        assertEquals(0L, out.get("movedAssignments"));
        assertEquals(extra.getId(), assignments.findById(moves.getId()).orElseThrow().getAssistantId());
    }

    /** 手机或桌面刚读到这个助理、它就被删了：不许替它再建一个隐藏工作区。 */
    @Test
    void aDeletedAssistantDoesNotGetItsWorkspaceBack() {
        service.ensureDefault(alice);
        UserAssistant extra = scoped(alice, "诉讼助理", project(alice, "BLANK", "甲案"));
        service.delete(alice, extra.getId());
        long before = projects.count();
        clearInvocations(projectService);
        assertThrows(AssistantException.class, () -> ReflectionTestUtils.invokeMethod(service, "withHome", extra));
        verify(projectService, never()).createAssistantWorkspace(anyLong());
        assertEquals(before, projects.count());
    }

    /** 它还在回答、停不下来：什么都不删。 */
    @Test
    void anAssistantThatIsStillAnsweringIsNotDeleted() throws Exception {
        UserAssistant extra = scoped(alice, "诉讼助理", project(alice, "BLANK", "甲案"));
        service.addMemory(alice, extra.getId(), "客户喜欢短邮件", null);
        doThrow(new AssistantException(409, "busy")).when(chats).stop(extra.getHomeProjectId());
        mvc.perform(delete("/api/assistants/" + extra.getId()).header("X-Session-Id", "alice")).andExpect(status().isConflict());
        assertTrue(assistantRows.existsById(extra.getId()));
        assertEquals(1, service.memories(extra.getId()).size());
        verify(projectService, never()).deleteAssistantWorkspace(anyLong());
    }

    @Test
    void theMatterListSaysWhichOnesTheUserMayWrite() {
        Long own = project(alice, "BLANK", "甲案"), readOnly = project(bob, "BLANK", "乙案");
        member(readOnly, alice, "READ_ONLY");
        List<?> rows = (List<?>) service.mattersView(alice, service.ensureDefault(alice).getId()).get("matters");
        assertEquals(Map.of(own, true, readOnly, false), rows.stream().map(r -> (Map<?, ?>) r)
                .collect(java.util.stream.Collectors.toMap(r -> r.get("projectId"), r -> r.get("writable"))));
    }

    @Test
    void aDeletedAssistantsAssignmentsGoToWhoeverCoversEachMatter() {
        Long one = project(alice, "BLANK", "甲案"), two = project(alice, "BLANK", "乙案"), nobody = project(alice, "BLANK", "丙案");
        UserAssistant def = service.ensureDefault(alice);
        UserAssistant other = scoped(alice, "非诉助理", two);
        UserAssistant leaving = scoped(alice, "诉讼助理", one, two, nobody);
        service.setMatters(alice, def.getId(), false, List.of(one));
        AssistantAssignment a = assignment(alice, one, AssistantAssignment.ACTIVE, leaving.getId());
        AssistantAssignment b = assignment(alice, two, AssistantAssignment.ACTIVE, leaving.getId());
        AssistantAssignment c = assignment(alice, nobody, AssistantAssignment.ACTIVE, leaving.getId());
        assertEquals(3, service.delete(alice, leaving.getId()));
        assertEquals(List.of(def.getId(), other.getId(), def.getId()), java.util.stream.Stream.of(a, b, c)
                .map(x -> assignments.findById(x.getId()).orElseThrow().getAssistantId()).toList());
    }

    /** 走查：助理写的文件只在它的隐藏工作区里，存不进案件。 */
    @Test
    void aFileTheAssistantWroteIsSavedToAMatterItCoversAndTheUserMayWrite() throws Exception {
        Long matter = project(alice, "BLANK", "甲案"), uncovered = project(alice, "BLANK", "乙案"), readOnly = project(bob, "BLANK", "丙案");
        member(readOnly, alice, "READ_ONLY");
        UserAssistant a = scoped(alice, "诉讼助理", matter, readOnly);
        Long fileId = file(a.getHomeProjectId(), "回函.docx"), inMatter = file(matter, "合同.docx");
        Long othersFile = file(service.ensureDefault(alice).getHomeProjectId(), "备忘.docx");
        ProjectFile copy = new ProjectFile();
        copy.setId(99L);
        copy.setName("回函.docx");
        when(transfers.copyToRoot(fileId, matter, 10001L, alice)).thenReturn(copy);

        for (Object[] bad : new Object[][] {{"bob", fileId, matter, 404}, {"alice", inMatter, matter, 404}, {"alice", othersFile, matter, 404},
                {"alice", 123456L, matter, 404}, {"alice", fileId, a.getHomeProjectId(), 200}, {"alice", fileId, uncovered, 200}, {"alice", fileId, readOnly, 200}}) {
            mvc.perform(post("/api/assistants/" + a.getId() + "/files/" + bad[1] + "/save-to-matter").header("X-Session-Id", bad[0])
                            .contentType(MediaType.APPLICATION_JSON).content("{\"projectId\":" + bad[2] + "}"))
                    .andExpect(status().is((Integer) bad[3])).andExpect(jsonPath("$.code").value(1));
        }
        mvc.perform(post("/api/assistants/" + a.getId() + "/files/" + fileId + "/save-to-matter").header("X-Session-Id", "alice"))
                .andExpect(jsonPath("$.code").value(1));
        verifyNoInteractions(transfers);

        mvc.perform(post("/api/assistants/" + a.getId() + "/files/" + fileId + "/save-to-matter").header("X-Session-Id", "alice")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"projectId\":" + matter + "}"))
                .andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data.fileId").value(99))
                .andExpect(jsonPath("$.data.projectId").value(matter)).andExpect(jsonPath("$.data.projectName").value("甲案"));
    }

    private Long file(Long projectId, String name) {
        ProjectFile f = new ProjectFile();
        f.setProjectId(projectId);
        f.setName(name);
        f.setFileType("docx");
        f.setIsFolder(false);
        f.setSortOrder(0);
        f.setUserId(10001L);
        f.setCreatedAt(LocalDateTime.now());
        return files.save(f).getId();
    }

    @Test
    void newAssignmentsGoToTheOneAssistantCoveringTheMatterElseTheDefault() {
        Long both = project(alice, "BLANK", "甲案");
        Long onlyExtra = project(alice, "BLANK", "乙案");
        Long nobody = project(alice, "BLANK", "丙案");
        UserAssistant extra = scoped(alice, "诉讼助理", both, onlyExtra);
        UserAssistant def = service.ensureDefault(alice);
        assertEquals(def.getId(), service.resolveForMatter(alice, both).getId(), "two cover it: the default");
        service.setMatters(alice, def.getId(), false, List.of(both));
        assertEquals(def.getId(), service.resolveForMatter(alice, both).getId());
        assertEquals(extra.getId(), service.resolveForMatter(alice, onlyExtra).getId());
        assertEquals(def.getId(), service.resolveForMatter(alice, nobody).getId());

        AssistantAssignment created = assignmentService.create(draft(), onlyExtra, alice, "conv-1", null, "zh-CN");
        assertEquals(extra.getId(), created.getAssistantId());
        Map<String, Object> view = assignmentService.assignmentView(created);
        assertEquals(extra.getId(), view.get("assistantId"));
        assertEquals("诉讼助理", view.get("assistantName"));
        assertEquals(false, view.get("assistantIsDefault"));
        assertEquals(true, assignmentService.assignmentView(assignmentService.create(draft(), nobody, alice, "conv-1", null, "zh-CN")).get("assistantIsDefault"));
    }

    @Test
    void anAssignmentMovesOnlyToAnAssistantThatCoversItsMatter() throws Exception {
        Long matter = project(alice, "BLANK", "甲案");
        Long other = project(alice, "BLANK", "乙案");
        UserAssistant def = service.ensureDefault(alice);
        UserAssistant covering = scoped(alice, "诉讼助理", matter);
        UserAssistant elsewhere = scoped(alice, "非诉助理", other);
        Long bobs = service.ensureDefault(bob).getId();
        AssistantAssignment a = assignment(alice, matter, AssistantAssignment.ACTIVE, def.getId());
        String url = "/api/assignments/" + a.getId();

        mvc.perform(put(url).header("X-Session-Id", "alice").contentType(MediaType.APPLICATION_JSON)
                .content("{\"instruction\":\"新内容\",\"assistantId\":" + elsewhere.getId() + "}")).andExpect(jsonPath("$.code").value(1));
        mvc.perform(put(url).header("X-Session-Id", "alice").contentType(MediaType.APPLICATION_JSON)
                .content("{\"assistantId\":" + bobs + "}")).andExpect(status().isNotFound());
        AssistantAssignment same = assignments.findById(a.getId()).orElseThrow();
        assertEquals(def.getId(), same.getAssistantId());
        assertEquals("先出摘要", same.getInstruction(), "a refused move saves nothing else either");

        mvc.perform(put(url).header("X-Session-Id", "alice").contentType(MediaType.APPLICATION_JSON)
                .content("{\"instruction\":\"新内容\",\"assistantId\":" + covering.getId() + "}"))
                .andExpect(jsonPath("$.data.assistantId").value(covering.getId()))
                .andExpect(jsonPath("$.data.assistantName").value("诉讼助理"))
                .andExpect(jsonPath("$.data.instruction").value("新内容"));
        mvc.perform(get("/api/projects/" + matter + "/assignments").header("X-Session-Id", "alice"))
                .andExpect(jsonPath("$.data[0].assistantId").value(covering.getId()));
    }

    @Test
    void sendingTheCurrentAssistantBackIsNotAMove() throws Exception {
        Long matter = project(alice, "BLANK", "甲案");
        UserAssistant def = service.ensureDefault(alice);
        UserAssistant extra = scoped(alice, "诉讼助理", matter);
        AssistantAssignment a = assignment(alice, matter, AssistantAssignment.ACTIVE, extra.getId());
        AssistantAssignment unowned = assignment(alice, matter, AssistantAssignment.ACTIVE, null);
        // the default first: with nobody left to take it over, the narrowed assistant keeps its assignment
        service.setMatters(alice, def.getId(), false, List.of());
        service.setMatters(alice, extra.getId(), false, List.of());
        for (var each : Map.of(a.getId(), extra.getId(), unowned.getId(), def.getId()).entrySet()) {
            mvc.perform(put("/api/assignments/" + each.getKey()).header("X-Session-Id", "alice").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"instruction\":\"新内容\",\"assistantId\":" + each.getValue() + "}"))
                    .andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data.instruction").value("新内容"))
                    .andExpect(jsonPath("$.data.assistantId").value(each.getValue()));
        }
        mvc.perform(put("/api/assignments/" + a.getId()).header("X-Session-Id", "alice").contentType(MediaType.APPLICATION_JSON)
                .content("{\"assistantId\":" + def.getId() + "}")).andExpect(jsonPath("$.code").value(1));
    }

    // ---------------------------------------------------------------- profile, avatar, templates, memories

    @Test
    void createAndEditCheckEveryField() throws Exception {
        mvc.perform(post("/api/assistants").header("X-Session-Id", "alice").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\" 诉讼 助理 \",\"templateKey\":\"litigation\"}"))
                .andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data.name").value("诉讼 助理"))
                .andExpect(jsonPath("$.data.avatar").value("pine:诉")).andExpect(jsonPath("$.data.coversAll").value(true))
                .andExpect(jsonPath("$.data.isDefault").value(false)).andExpect(jsonPath("$.data.templateKey").value("litigation"))
                .andExpect(jsonPath("$.data.persona").value(AssistantTemplates.persona("litigation")));
        Long id = service.ensureDefault(alice).getId();
        for (String bad : List.of("", "  ", "字".repeat(41))) {
            assertThrows(IllegalArgumentException.class, () -> service.update(alice, id, bad, null, null));
            assertThrows(IllegalArgumentException.class, () -> service.create(alice, bad, null, null, null, null, null));
        }
        for (String bad : List.of("red:甲", "pine:甲乙", "pine:", "pine: ", "甲")) {
            assertThrows(IllegalArgumentException.class, () -> service.update(alice, id, null, bad, null), bad);
        }
        assertThrows(IllegalArgumentException.class, () -> service.create(alice, "x", null, "tax", null, null, null));
        assertThrows(IllegalArgumentException.class, () -> service.update(alice, id, null, null, "字".repeat(4001)));
        service.update(alice, id, "小王", "plum:王", "字".repeat(4000));
        Map<String, Object> d = service.detailView(alice, id);
        assertEquals("小王", d.get("name"));
        assertEquals("plum:王", d.get("avatar"));
        assertEquals(4000, ((String) d.get("persona")).length());
        service.update(alice, id, null, null, "");
        assertEquals("", service.detailView(alice, id).get("persona"));
        assertEquals("小王", service.detailView(alice, id).get("name"), "fields left out stay as they are");
    }

    @Test
    void changingTheScopeKeepsAProfileEditMadeMeanwhile() {
        Long matter = project(alice, "BLANK", "甲案");
        Long id = service.ensureDefault(alice).getId();
        inOneRequest(() -> {
            assistantRows.findById(id).orElseThrow();
            jdbc.update("update user_assistant set name='新名字', persona='新设定' where id=?", id);
            assertEquals(false, service.setMatters(alice, id, false, List.of(matter)).get("coversAll"));
        });
        UserAssistant a = assistantRows.findById(id).orElseThrow();
        assertEquals("新名字", a.getName());
        assertEquals("新设定", a.getPersona());
        assertFalse(a.getCoversAll());
        assertEquals(Set.of(matter), ids(service.coveredMatters(a)));
    }

    @Test
    void aProfileEditAndADeleteKeepWhatChangedMeanwhile() {
        Long id = service.create(alice, "诉讼助理", null, null, "旧设定", true, null).getId();
        inOneRequest(() -> {
            assistantRows.findById(id).orElseThrow();
            jdbc.update("update user_assistant set covers_all=false, persona='新设定' where id=?", id);
            UserAssistant saved = service.update(alice, id, "小王", null, null);
            assertEquals("小王", saved.getName());
            assertEquals("新设定", saved.getPersona());
        });
        assertFalse(assistantRows.findById(id).orElseThrow().getCoversAll());
        inOneRequest(() -> {
            assistantRows.findById(id).orElseThrow();
            jdbc.update("update user_assistant set name='小李' where id=?", id);
            service.delete(alice, id);
        });
        assertFalse(assistantRows.existsById(id));
    }

    /** 默认助理的名字按首次的语言写进库；没改过名时，确认卡等后端写的话跟着当前语言，库里的不动。 */
    @Test
    void anUntouchedDefaultNameFollowsTheLanguageAndARenamedOneStays() {
        UserAssistant a = new UserAssistant();
        a.setIsDefault(true);
        for (String stored : List.of("我的助理", "My assistant")) {
            a.setName(stored);
            assertEquals("我的助理", AssistantTemplates.displayName(a));
            assertEquals("My assistant", AppLanguageScope.call("fr-FR", () -> AssistantTemplates.displayName(a)));
            assertEquals(stored, a.getName());
        }
        a.setName("小林");
        assertEquals("小林", AppLanguageScope.call("en-US", () -> AssistantTemplates.displayName(a)));
        a.setIsDefault(false);
        a.setName("My assistant");
        assertEquals("My assistant", AssistantTemplates.displayName(a), "someone's own assistant that happens to have the name");
    }

    @Test
    void templatesFollowTheLanguageAndFallBackToEnglish() throws Exception {
        mvc.perform(get("/api/assistants/templates").header("X-Session-Id", "alice"))
                .andExpect(jsonPath("$.data", hasSize(4))).andExpect(jsonPath("$.data[1].name").value("诉讼助理"));
        List<Map<String, Object>> zh = AssistantTemplates.list();
        List<Map<String, Object>> en = AppLanguageScope.call("en-US", AssistantTemplates::list);
        assertEquals(List.of("blank", "litigation", "nonlitigation", "contract"), zh.stream().map(t -> t.get("key")).toList());
        assertEquals(en, AppLanguageScope.call("fr-FR", AssistantTemplates::list));
        for (int i = 0; i < 4; i++) {
            assertNotEquals(zh.get(i).get("persona"), en.get(i).get("persona"));
            assertTrue(((String) zh.get(i).get("persona")).length() <= 300);
            assertTrue(((String) en.get(i).get("persona")).split("\\s+").length <= 300);
        }
    }

    @Test
    void memoriesCanBeAddedEditedAndForgotten() throws Exception {
        Long id = service.ensureDefault(alice).getId();
        String base = "/api/assistants/" + id + "/memories";
        mvc.perform(post(base).header("X-Session-Id", "alice").contentType(MediaType.APPLICATION_JSON)
                .content("{\"text\":\" 客户喜欢短邮件 \"}")).andExpect(jsonPath("$.data.text").value("客户喜欢短邮件"))
                .andExpect(jsonPath("$.data.fromChat").value(false));
        Long second = service.addMemory(alice, id, "字".repeat(500), "conv-9").getId();
        mvc.perform(get(base).header("X-Session-Id", "alice")).andExpect(jsonPath("$.data", hasSize(2)))
                .andExpect(jsonPath("$.data[0].id").value(second)).andExpect(jsonPath("$.data[0].fromChat").value(true));
        for (String bad : new String[] {null, " ", "字".repeat(501)}) {
            assertThrows(IllegalArgumentException.class, () -> service.addMemory(alice, id, bad, null));
            assertThrows(IllegalArgumentException.class, () -> service.updateMemory(alice, id, second, bad));
        }
        mvc.perform(put(base + "/" + second).header("X-Session-Id", "alice").contentType(MediaType.APPLICATION_JSON)
                .content("{\"text\":\"周五前交初稿\"}")).andExpect(jsonPath("$.data.text").value("周五前交初稿"));
        Long other = service.create(alice, "另一个", null, null, null, null, null).getId();
        assertEquals(404, assertThrows(AssistantException.class,
                () -> service.deleteMemory(alice, other, second)).getStatus(), "a memory belongs to one assistant");
        mvc.perform(delete(base + "/" + second).header("X-Session-Id", "alice")).andExpect(jsonPath("$.code").value(0));
        assertFalse(memoryRows.existsById(second), "forgotten means the row is gone");
        assertEquals(List.of("客户喜欢短邮件"), service.memories(id).stream().map(UserAssistantMemory::getText).toList());
        mvc.perform(delete(base + "/" + second).header("X-Session-Id", "alice")).andExpect(status().isNotFound());
    }

    // ---------------------------------------------------------------- counts

    @Test
    void countsAndMonthlySpendMatchTheData() throws Exception {
        Long p1 = project(alice, "BLANK", "甲案");
        Long p2 = project(alice, "BLANK", "乙案");
        Long lost = project(bob, "BLANK", "丙案");
        Long def = service.ensureDefault(alice).getId();
        Long extra = scoped(alice, "诉讼助理", p2).getId();
        AssistantAssignment a1 = assignment(alice, p1, AssistantAssignment.ACTIVE, def);
        AssistantAssignment a2 = assignment(alice, p1, AssistantAssignment.PAUSED, def);
        assignment(alice, p1, AssistantAssignment.COMPLETED, def);
        AssistantAssignment removed = assignment(alice, p1, AssistantAssignment.DELETED, def);
        AssistantAssignment unreachable = assignment(alice, lost, AssistantAssignment.ACTIVE, def);
        AssistantAssignment b1 = assignment(alice, p2, AssistantAssignment.ACTIVE, extra);
        AssistantAssignmentRun waiting = run(a1, "SUCCEEDED", "PENDING", "SETTLED", 1_230_000L);       // $1.23
        run(a1, "FAILED", "PENDING", "NONE", null);
        run(a1, "SUCCEEDED", "ACCEPTED", "ESTIMATE", 500_000L);                                        // $0.50
        run(a1, "RUNNING", "PENDING", "NONE", null);
        run(a2, "QUEUED", "PENDING", "NONE", null);
        run(removed, "SUCCEEDED", "IGNORED", "SETTLED", 100_000L);                                     // $0.10
        run(unreachable, "SUCCEEDED", "PENDING", "NONE", null);
        AssistantAssignmentRun lastMonth = run(a1, "SUCCEEDED", "IGNORED", "SETTLED", 9_000_000L);
        lastMonth.setQueuedAt(LocalDateTime.now().withDayOfMonth(1).minusDays(2));
        runs.save(lastMonth);
        AssistantAssignmentRun unsettled = run(b1, "SUCCEEDED", "PENDING", "PENDING", null);
        unsettled.setConversationId("conv-unknown");
        runs.save(unsettled);

        mvc.perform(get("/api/assistants").header("X-Session-Id", "alice"))
                .andExpect(jsonPath("$.data.pendingTotal").value(3)).andExpect(jsonPath("$.data.assistants", hasSize(2)))
                .andExpect(jsonPath("$.data.assistants[0].id").value(def))
                .andExpect(jsonPath("$.data.assistants[0].matterCount").value(2))
                .andExpect(jsonPath("$.data.assistants[0].pendingCount").value(2))
                .andExpect(jsonPath("$.data.assistants[0].runningCount").value(2))
                .andExpect(jsonPath("$.data.assistants[0].activeAssignmentCount").value(1))
                .andExpect(jsonPath("$.data.assistants[0].monthSpent.cents").value(183))
                .andExpect(jsonPath("$.data.assistants[0].monthSpent.currency").value("USD"))
                .andExpect(jsonPath("$.data.assistants[0].monthSpent.pending").value(false))
                .andExpect(jsonPath("$.data.assistants[0].monthSpent.estimate").value(true))
                .andExpect(jsonPath("$.data.assistants[0].monthSpent.unknown").value(false))
                .andExpect(jsonPath("$.data.assistants[1].matterCount").value(1))
                .andExpect(jsonPath("$.data.assistants[1].pendingCount").value(1))
                .andExpect(jsonPath("$.data.assistants[1].runningCount").value(0))
                .andExpect(jsonPath("$.data.assistants[1].monthSpent.pending").value(true))
                .andExpect(jsonPath("$.data.assistants[1].monthSpent.unknown").value(true));

        mvc.perform(get("/api/assistants/" + def + "/assignments").header("X-Session-Id", "alice"))
                .andExpect(jsonPath("$.data", hasSize(3))).andExpect(jsonPath("$.data[0].projectName").value("甲案"))
                .andExpect(jsonPath("$.data[0].assistantId").value(def));
        mvc.perform(get("/api/assistants/" + def + "/entries").header("X-Session-Id", "alice"))
                .andExpect(jsonPath("$.data.pendingCount").value(2)).andExpect(jsonPath("$.data.entries", hasSize(2)))
                .andExpect(jsonPath("$.data.entries[0].assistantId").value(def));
        mvc.perform(get("/api/assistants/" + def + "/entries?status=handled&limit=1").header("X-Session-Id", "alice"))
                .andExpect(jsonPath("$.data.pendingCount").value(2)).andExpect(jsonPath("$.data.entries", hasSize(1)));
        assignmentService.decide(waiting.getId(), alice, "ACCEPTED");
        assertEquals(2L, service.listView(alice).get("pendingTotal"));
    }

    @Test
    void spendInTwoCurrenciesWithoutARateIsMarkedUnknown() {
        Long p = project(alice, "BLANK", "甲案");
        Long def = service.ensureDefault(alice).getId();
        run(assignment(alice, p, AssistantAssignment.ACTIVE, def), "SUCCEEDED", "PENDING", "SETTLED", 1_000_000L);
        AssistantAssignment yuan = assignment(alice, p, AssistantAssignment.ACTIVE, def);
        yuan.setCapCurrency("CNY");
        assignments.save(yuan);
        AssistantAssignmentRun r = run(yuan, "SUCCEEDED", "PENDING", "SETTLED", 5_000_000L);
        r.setCostCurrency("CNY");
        runs.save(r);
        @SuppressWarnings("unchecked")
        Map<String, Object> spent = (Map<String, Object>) service.detailView(alice, def).get("monthSpent");
        assertEquals(100L, spent.get("cents"), "never 1:1");
        assertEquals(true, spent.get("unknown"));
    }
}
