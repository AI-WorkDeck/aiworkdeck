// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.config.GlobalExceptionHandler;
import com.checkba.controller.ProjectFileController;
import com.checkba.controller.TagController;
import com.checkba.model.dto.ProjectFileBatchRequest;
import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.*;
import com.checkba.service.ProjectOwnershipGuard.OwnerlessProjectException;
import com.checkba.service.clientagent.ClientAgentService;
import com.checkba.service.collab.AccountDirectoryClient;
import com.checkba.service.evidence.Ulid;
import com.checkba.service.im.ImService;
import com.checkba.service.tabular.TabularCollabService;
import com.checkba.version.cloud.CloudGitWriteGuard;
import com.checkba.version.cloud.GitAccessDeniedException;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.event.spi.EventSource;
import org.hibernate.event.spi.PreInsertEvent;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Every way into a project whose owner closed their account (dev-board#2715): nothing is added or changed, reading and
 * cleaning up go on. New tables with a project number are refused unless they are listed with a reason.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:project-ownerless-writes;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000",
        "security.local-mode=false", "security.admin.allow-all-users=false", "security.awdk-login-enabled=true",
        "security.platform-key-secret=synthetic-test-value"
})
@ActiveProfiles("desktop")
public class ProjectOwnerlessWritesTest {
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired ProjectWriteGate gate;
    @Autowired ProjectMemberService members;
    @Autowired ImService im;
    @Autowired DdWorkflowService dueDiligence;
    @Autowired TagController tagEndpoints;
    @Autowired ProjectFileController fileEndpoints;
    @Autowired ClientAgentService clientAgents;
    @Autowired CloudGitWriteGuard gitWrites;
    @Autowired GlobalExceptionHandler errors;
    @Autowired UserSessionService sessions;
    @Autowired UserRepository users;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository projectMembers;
    @Autowired ProjectFileRepository files;
    @Autowired ProjectInvitationRepository invitations;
    @Autowired TagRepository tags;
    @Autowired TabularCollabService tables;
    @Autowired TabularCellCommentRepository comments;
    @Autowired PluginDocRepository pluginDocs;
    @Autowired ClientAgentRepository agents;
    @Autowired ClientAgentMessageRepository agentMessages;
    @Autowired ClientAgentEscalationRepository escalations;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;
    @PersistenceContext EntityManager entityManager;
    @MockBean AccountTransport transport;
    @MockBean AccountDirectoryClient directory;

    // Not a @TempDir: JGit measures a repository's file clock in the background, and a file appearing there fails its removal.
    private static final Path root = Path.of("target", "ownerless-writes-" + java.util.UUID.randomUUID());

    @DynamicPropertySource
    static void ownStorage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
    }

    // ------------------------------------------------------------------ new rows

    @Test
    void everyTableWithAProjectNumberIsRefusedUnlessListed() {
        Case c = projectCase();
        loseOwner(c.project);
        Set<String> accepted = new TreeSet<>(), known = new TreeSet<>();
        SessionFactoryImplementor factory = entityManager.getEntityManagerFactory().unwrap(SessionFactoryImplementor.class);
        factory.getMappingMetamodel().forEachEntityDescriptor(entity -> {
            String[] fields = entity.getPropertyNames();
            for (int i = 0; i < fields.length; i++) {
                if (!fields[i].equals("projectId") || entity.getPropertyTypes()[i].getReturnedClass() != Long.class) continue;
                String name = entity.getMappedClass().getSimpleName() + ".projectId";
                known.add(name);
                Object[] row = new Object[fields.length];
                row[i] = c.project;
                newTransaction().executeWithoutResult(tx -> {
                    tx.setRollbackOnly();
                    try {
                        gate.onPreInsert(new PreInsertEvent(null, null, row, entity, entityManager.unwrap(EventSource.class)));
                        accepted.add(name);
                    } catch (OwnerlessProjectException refused) { /* what is wanted */ }
                });
            }
        });
        // Outliving the project is no reason to be written to while nobody is responsible for it.
        assertEquals(new TreeSet<>(ProjectWriteGate.WITHOUT_OWNER.keySet()), accepted);
        assertTrue(known.containsAll(Set.of("AssistantAssignmentRun.projectId", "ExtractionRun.projectId")));
        assertTrue(Collections.disjoint(accepted, Set.of("AssistantAssignmentRun.projectId", "ExtractionRun.projectId")));
        assertTrue(ProjectWriteGate.WITHOUT_OWNER.values().stream().noneMatch(String::isBlank));
        assertTrue(known.size() > 60, "found " + known.size());
    }

    @Test
    void aProjectWithAnOwnerTakesNewRows() {
        Case c = projectCase();
        for (String state : new String[]{null, Project.OWNER_ACTIVE}) {
            jdbc.update("update project set owner_state = ? where id = ?", state, c.project);
            assertNotNull(tag(c.project, "tag " + state));
        }
    }

    @Test
    void aSaveUnderWayWhenTheOwnerLeavesIsUndone() {
        Case c = projectCase();
        Throwable failure = assertThrows(Throwable.class, () -> newTransaction().executeWithoutResult(tx -> {
            tag(c.project, "too late");
            loseOwner(c.project);
        }));
        assertNotNull(OwnerlessProjectException.in(failure), () -> "" + failure);
        assertEquals(0, count("project_tag", c.project));
    }

    @Test
    void theReasonSurvivesTheDatabaseLayer() {
        Case c = projectCase();
        loseOwner(c.project);
        RuntimeException wrapped = assertThrows(RuntimeException.class, () -> tag(c.project, "refused"));
        for (Exception e : new Exception[]{wrapped, new IllegalStateException(wrapped)}) {
            Map<String, Object> body = errors.handleException(e).getBody();
            assertEquals(1, body.get("code"));
            assertEquals("project_ownerless", body.get("reason"));
            assertEquals(AccountClosureText.get("projectWithoutOwner", Map.of()), body.get("message"));
        }
    }

    // ------------------------------------------------------------------ group chat

    @Test
    void theGroupChatIsReadOnly() {
        Case c = projectCase();
        String chat = group(c.project, c.participant);
        im.execute(c.participant, "send", Map.of("conversationId", chat, "clientMessageId", "before", "text", "before"));
        loseOwner(c.project);
        assertOwnerless(() -> im.execute(c.participant, "send", Map.of("conversationId", chat, "clientMessageId", "after", "text", "after")));
        assertOwnerless(() -> im.execute(c.participant, "upload", Map.of("conversationId", chat, "name", "a.txt",
                "base64", Base64.getEncoder().encodeToString("synthetic".getBytes()))));
        assertEquals(chat, group(c.project, c.participant));
        assertTrue(String.valueOf(im.execute(c.participant, "messages", Map.of("conversationId", chat))).contains("before"));
        assertEquals(1, jdbc.queryForObject("select count(*) from im_message where conversation_id = ?", Integer.class, chat));
    }

    @Test
    void noGroupIsStartedWithoutAnOwner() {
        Case c = projectCase();
        loseOwner(c.project);
        assertOwnerless(() -> im.execute(c.participant, "projectGroup", Map.of("projectId", c.project)));
        assertEquals(0, count("im_conversation", c.project));
    }

    // ------------------------------------------------------------------ paths that only ask who may read

    @Test
    void clientsCannotHandInMaterials() {
        Case c = projectCase();
        Long client = client(c.project);
        assertDoesNotThrow(() -> dueDiligence.requireContributor(c.project, client));
        loseOwner(c.project);
        assertOwnerless(() -> dueDiligence.requireContributor(c.project, client));
    }

    @Test
    void aTagIsNeitherRenamedNorRemoved() {
        Case c = projectCase();
        Long id = tag(c.project, "before").getId();
        loseOwner(c.project);
        String session = sessions.issue(c.participant);
        TagController.UpdateTagRequest change = new TagController.UpdateTagRequest();
        change.setName("after");
        assertOwnerless(() -> tagEndpoints.updateTag(c.project, id, change, session));
        assertEquals("before", tags.findById(id).orElseThrow().getName());
        assertOwnerless(() -> tagEndpoints.deleteTag(c.project, id, session));
        assertTrue(tags.findById(id).isPresent());
    }

    @Test
    void aCommentOnAReviewTableIsNotMarkedResolved() {
        Case c = projectCase();
        PluginDoc table = new PluginDoc();
        table.setId(Ulid.next());
        table.setPluginId("synthetic");
        table.setProjectId(c.project);
        table.setKind("review");
        table.setName("synthetic");
        table.setCreatedAt(LocalDateTime.now());
        table.setUpdatedAt(LocalDateTime.now());
        pluginDocs.saveAndFlush(table);
        TabularCellComment comment = new TabularCellComment();
        comment.setId(Ulid.next());
        comment.setPluginId("synthetic");
        comment.setProjectId(c.project);
        comment.setTableRef(table.getId());
        comment.setFileId(1L);
        comment.setColumnId("c1");
        comment.setAuthorUserId(c.participant);
        comment.setBody("synthetic");
        comment.setCreatedAt(LocalDateTime.now());
        comment.setUpdatedAt(LocalDateTime.now());
        comments.saveAndFlush(comment);
        loseOwner(c.project);
        assertOwnerless(() -> tables.resolveComment("synthetic", c.project, table.getId(), comment.getId(), c.participant, true));
        assertFalse(comments.findById(comment.getId()).orElseThrow().isResolved());
    }

    /** Projects from before the state column: nothing in it, and the owner's account was already removed (PR review). */
    @Test
    void anOldProjectWhoseOwnersAccountIsGoneTakesNothingEither() {
        for (String state : new String[]{null, Project.OWNER_ACTIVE}) {
            Case c = projectCase();
            assertNotNull(tag(c.project, "before"));
            jdbc.update("update project set owner_state = ? where id = ?", state, c.project);
            jdbc.update("delete from app_users where id = ?", c.owner);
            assertEquals(1, projects.countWithoutOwner(c.project));
            assertOwnerless(() -> tag(c.project, "after"));
            assertEquals(1, count("project_tag", c.project));
        }
    }

    // ------------------------------------------------------------------ cleaning up

    @Test
    void membersCanStillDeleteFiles() {
        Case c = projectCase();
        Long one = file(c.project, c.owner, "one.txt"), two = file(c.project, c.owner, "two.txt");
        loseOwner(c.project);
        String session = sessions.issue(c.participant), reader = sessions.issue(c.reader);
        assertThrows(IllegalArgumentException.class, () -> fileEndpoints.delete(c.project, one, reader));
        fileEndpoints.delete(c.project, one, session);
        assertTrue(files.findById(one).orElseThrow().getIsDeleted());
        ProjectFileBatchRequest batch = new ProjectFileBatchRequest();
        batch.setFileIds(List.of(two));
        fileEndpoints.batchDelete(c.project, batch, session);
        assertTrue(files.findById(two).orElseThrow().getIsDeleted());
        fileEndpoints.permDelete(c.project, one, false, session);
        assertTrue(files.findById(one).isEmpty());
    }

    @Test
    void whileUndecidedOnlyAnAdministratorDeletes() {
        Case c = projectCase();
        Long id = file(c.project, c.owner, "one.txt");
        jdbc.update("update project set owner_state = 'UNVERIFIED' where id = ?", c.project);
        assertThrows(IllegalArgumentException.class, () -> fileEndpoints.delete(c.project, id, sessions.issue(c.participant)));
        fileEndpoints.delete(c.project, id, sessions.issue(c.admin));
        assertTrue(files.findById(id).orElseThrow().getIsDeleted());
    }

    // ------------------------------------------------------------------ the client Q&A assistant

    @Test
    void lawyersKeepSeeingAndClosingWhatClientsAsked() {
        Case c = projectCase();
        Long client = client(c.project);
        ClientAgent agent = agent(c);
        Long open = escalation(agent, client), answered = escalation(agent, client);
        loseOwner(c.project);
        assertEquals(2, clientAgents.escalations(c.project, c.participant).size());
        assertEquals(2, clientAgents.mine(c.participant).size());
        assertEquals("ACTIVE", clientAgents.get(c.project, c.participant).get("status"));
        clientAgents.markRead(c.project, c.participant, open);
        assertEquals("DONE", clientAgents.resolve(c.project, c.participant, open, null).get("status"));
        assertOwnerless(() -> clientAgents.resolve(c.project, c.participant, answered, "a reply nobody may post now"));
        assertEquals("OPEN", escalations.findById(answered).orElseThrow().getStatus());
        // The former owner and people who may only read are no better off than before.
        for (Long other : new Long[]{c.owner, c.reader, c.outsider})
            assertThrows(ClientAgentService.Forbidden.class, () -> clientAgents.escalations(c.project, other));
    }

    @Test
    void theAssistantCanBeStoppedButNotStartedOrChanged() {
        Case c = projectCase();
        agent(c);
        loseOwner(c.project);
        assertEquals("PAUSED", clientAgents.setStatus(c.project, c.participant, "PAUSED").get("status"));
        assertOwnerless(() -> clientAgents.setStatus(c.project, c.participant, "ACTIVE"));
        assertOwnerless(() -> clientAgents.setLimit(c.project, c.participant, 100));
        assertOwnerless(() -> clientAgents.publish(c.project, c.participant, Map.of()));
        clientAgents.delete(c.project, c.participant);
        assertTrue(agents.findByProjectId(c.project).isEmpty());
    }

    @Test
    void aClientIsToldWhyAQuestionIsNotTakenAndCanStillAskForTheLawyer() {
        Case c = projectCase();
        Long client = client(c.project);
        ClientAgent agent = agent(c);
        message(agent, client, "CLIENT", "a synthetic question");
        Long answer = message(agent, client, "AI", "a synthetic answer");
        loseOwner(c.project);
        assertOwnerless(() -> clientAgents.ask(client, "another question", "k1"));
        assertEquals(2, count("client_agent_message", c.project));
        clientAgents.requestLawyer(client, answer);
        assertEquals(1, escalations.countByProjectIdAndStatus(c.project, "OPEN"));
    }

    // ------------------------------------------------------------------ Git

    @Test
    void gitSaysWhyAndTakesNothing() {
        Case c = projectCase();
        AtomicInteger written = new AtomicInteger();
        gitWrites.write(c.project, null, written::incrementAndGet);
        assertEquals(1, written.get());
        loseOwner(c.project);
        Map<?, ?> access = (Map<?, ?>) gitWrites.state(c.project, null).get("cloudAccess");
        assertEquals(false, access.get("canWrite"));
        assertEquals("project_ownerless", access.get("reason"));
        assertInstanceOf(Number.class, access.get("epoch"));
        assertEquals(403, assertThrows(GitAccessDeniedException.class,
                () -> gitWrites.write(c.project, null, written::incrementAndGet)).statusCode());
        assertEquals(1, written.get());
    }

    // ------------------------------------------------------------------ helpers

    private record Case(Long project, Long owner, Long admin, Long participant, Long reader, Long outsider) {}

    private static void assertOwnerless(org.junit.jupiter.api.function.Executable call) {
        Throwable failure = assertThrows(Throwable.class, call);
        assertNotNull(OwnerlessProjectException.in(failure), () -> "refused for another reason: " + failure);
    }

    /** In a transaction of its own, like a closure that is registered while something else is being saved. */
    private void loseOwner(Long project) {
        newTransaction().executeWithoutResult(tx -> jdbc.update("update project set owner_state = 'OWNERLESS' where id = ?", project));
    }

    private TransactionTemplate newTransaction() {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return tx;
    }

    private int count(String table, Long project) {
        return jdbc.queryForObject("select count(*) from " + table + " where project_id = ?", Integer.class, project);
    }

    @SuppressWarnings("unchecked")
    private String group(Long project, Long user) {
        return String.valueOf(((Map<String, Object>) im.execute(user, "projectGroup", Map.of("projectId", project))).get("id"));
    }

    private Case projectCase() {
        Long owner = user("owner", null);
        Project p = new Project();
        p.setName("synthetic matter");
        p.setProjectType("CASE");
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(owner);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(LocalDateTime.now());
        Long id = projects.saveAndFlush(p).getId();
        return new Case(id, owner, member(id, "ADMIN", null), member(id, "PARTICIPANT", null), member(id, "READ_ONLY", null), user("outsider", null));
    }

    private Long member(Long project, String role, String accountRole) {
        ProjectMember m = new ProjectMember();
        m.setProjectId(project);
        m.setUserId(user(role.toLowerCase(Locale.ROOT), accountRole));
        m.setRole(role);
        return projectMembers.saveAndFlush(m).getUserId();
    }

    /** Someone the lawyers gave an access code of their own. */
    private Long client(Long project) {
        Long id = member(project, "CLIENT_NAMED", "CLIENT");
        ProjectInvitation code = new ProjectInvitation();
        code.setProjectId(project);
        code.setAccessCode("synthetic-" + SEQ.incrementAndGet());
        code.setType("CLIENT_NAMED");
        code.setRelatedUserId(id);
        code.setCreatedAt(LocalDateTime.now());
        invitations.saveAndFlush(code);
        return id;
    }

    private Long user(String name, String role) {
        User u = new User();
        u.setUsername("nowner-" + name + "-" + SEQ.incrementAndGet());
        u.setPassword("synthetic");
        u.setDisplayName(name);
        if (role != null) u.setRole(role);
        return users.saveAndFlush(u).getId();
    }

    private Tag tag(Long project, String name) {
        Tag t = new Tag();
        t.setProjectId(project);
        t.setName(name);
        t.setCreatedAt(LocalDateTime.now());
        t.setUpdatedAt(LocalDateTime.now());
        return tags.saveAndFlush(t);
    }

    private Long file(Long project, Long user, String name) {
        ProjectFile f = new ProjectFile();
        f.setProjectId(project);
        f.setUserId(user);
        f.setName(name);
        f.setIsFolder(false);
        f.setSortOrder(0);
        f.setFilePath("projects/" + project + "/" + name);
        f.setCreatedAt(LocalDateTime.now());
        f.setUpdatedAt(LocalDateTime.now());
        return files.saveAndFlush(f).getId();
    }

    private ClientAgent agent(Case c) {
        ClientAgent a = new ClientAgent();
        a.setProjectId(c.project);
        a.setOwnerUserId(c.admin);
        a.setDefinitionJson("{}");
        a.setStatus("ACTIVE");
        a.setVersion(1);
        a.setPublishedAt(Instant.now());
        a.setUpdatedAt(Instant.now());
        return agents.saveAndFlush(a);
    }

    private Long message(ClientAgent agent, Long client, String role, String text) {
        ClientAgentMessage m = new ClientAgentMessage();
        m.setAgentId(agent.getId());
        m.setProjectId(agent.getProjectId());
        m.setClientUserId(client);
        m.setRole(role);
        m.setText(text);
        m.setStatus("done");
        m.setCreatedAt(Instant.now());
        return agentMessages.saveAndFlush(m).getId();
    }

    private Long escalation(ClientAgent agent, Long client) {
        ClientAgentEscalation e = new ClientAgentEscalation();
        e.setAgentId(agent.getId());
        e.setProjectId(agent.getProjectId());
        e.setClientUserId(client);
        e.setQuestionMessageId(message(agent, client, "CLIENT", "a synthetic question"));
        e.setQuestion("a synthetic question");
        e.setReason("ASKED_FOR_LAWYER");
        e.setStatus("OPEN");
        e.setCreatedAt(Instant.now());
        return escalations.saveAndFlush(e).getId();
    }
}
