// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.User;
import com.checkba.repository.AgentRunRecordRepository;
import com.checkba.repository.ProjectAiMessageRepository;
import com.checkba.repository.ProjectInvitationRepository;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ProjectService;
import com.checkba.service.ai.AgentRunStateService;
import com.checkba.service.ai.ConversationIssuanceService;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

/** 最近对话接口走真实的库：查询条数不随案件数增长，以及谁的、哪些案件的对话会出现。 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:recent-conversations;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.generate_statistics=true"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED) // 不共用持久化上下文，重复的主键查询也计入条数
class RecentConversationsDatabaseTest {

    @Autowired private UserRepository users;
    @Autowired private ProjectRepository projects;
    @Autowired private ProjectMemberRepository members;
    @Autowired private ProjectInvitationRepository invitations;
    @Autowired private ProjectAiMessageRepository messages;
    @Autowired private AgentRunRecordRepository runRecords;
    @Autowired private EntityManagerFactory emf;

    private RecentConversationsController controller;
    private Statistics stats;
    private Long me, colleague;

    @BeforeEach
    void setup() {
        controller = new RecentConversationsController(
                new ProjectService(projects, members, users, null, null, null, null, null, null, null, null, null, null, null),
                new ProjectMemberService(members, users, projects, invitations),
                new ProjectAiMessageService(messages, mock(ConversationIssuanceService.class), runRecords, users),
                mock(AgentRunStateService.class));
        stats = emf.unwrap(SessionFactory.class).getStatistics();
        me = user("USER");
        colleague = user("USER");
    }

    @Test
    void statementCountDoesNotGrowWithTheNumberOfProjects() {
        addCases(2);
        long few = statements(6);
        addCases(20);
        long many = statements(66);

        assertEquals(few, many, "statements for 8 and 88 projects");
        assertTrue(many <= 8, "statements: " + many);
    }

    /** 每份：自建、参与、管理、以客户身份参加的案件各一个；前三个要出现。 */
    private void addCases(int n) {
        for (int i = 0; i < n; i++) {
            say(project(me, "GENERAL"), me);
            say(joined("PARTICIPANT"), me);
            say(joined("ADMIN"), me);
            say(joined("CLIENT"), me);
        }
    }

    private long statements(int expectedProjects) {
        stats.clear();
        assertEquals(expectedProjects, recent(me).size());
        return stats.getPrepareStatementCount();
    }

    @Test
    void showsOnlyMyOwnConversationsInProjectsICanStillWorkOn() {
        Long own = project(me, "GENERAL"), scratch = project(me, Project.SCRATCH), shared = joined("PARTICIPANT");
        String mine = say(shared, me);
        say(shared, colleague);
        say(own, me);
        say(scratch, me);

        say(project(me, Project.ASSISTANT), me);
        say(project(colleague, "GENERAL"), me);
        for (String role : List.of("CLIENT", "CLIENT_NAMED", "CLIENT_GENERIC")) say(joined(role), me);
        Long left = joined("PARTICIPANT");
        say(left, me);
        members.deleteAll(members.findByProjectId(left));
        Long deleted = project(me, "GENERAL");
        say(deleted, me);
        projects.deleteById(deleted);

        Map<Long, Map<String, Object>> out = recent(me);

        assertEquals(Set.of(own, scratch, shared), out.keySet());
        assertEquals(1, out.get(shared).get("total"));
        assertEquals(mine, ((Map<?, ?>) ((List<?>) out.get(shared).get("conversations")).get(0)).get("conversationId"));
    }

    @Test
    void ownerStaysOwnerWhateverTheMemberRowSays() {
        Long own = project(me, "GENERAL");
        member(own, me, "CLIENT");
        say(own, me);

        assertEquals(Set.of(own), recent(me).keySet());
    }

    @Test
    void clientAccountGetsNothingEvenInItsOwnProject() {
        Long client = user("client");
        say(project(client, "GENERAL"), client);

        assertTrue(recent(client).isEmpty());
    }

    private Map<Long, Map<String, Object>> recent(Long userId) {
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(userId);
            return controller.recent(6, "s");
        }
    }

    private Long user(String role) {
        User u = new User();
        u.setUsername("u" + System.nanoTime());
        u.setDisplayName("测试");
        u.setPassword("x");
        u.setRole(role);
        u.setSubscriptionType("FREE");
        return users.save(u).getId();
    }

    private Long project(Long owner, String type) {
        Project p = new Project();
        p.setUserId(owner);
        p.setName("测试案件");
        p.setProjectType(type);
        p.setListedCompanyName("合成公司");
        p.setTargetCompanyName("合成标的");
        return projects.save(p).getId();
    }

    private Long joined(String role) {
        Long id = project(colleague, "GENERAL");
        member(id, me, role);
        return id;
    }

    private void member(Long projectId, Long userId, String role) {
        ProjectMember m = new ProjectMember();
        m.setProjectId(projectId);
        m.setUserId(userId);
        m.setRole(role);
        members.save(m);
    }

    private String say(Long projectId, Long userId) {
        ProjectAiMessage m = new ProjectAiMessage();
        m.setProjectId(projectId);
        m.setUserId(userId);
        m.setConversationId("c-" + projectId + "-" + userId);
        m.setRole("USER");
        m.setContent("问题");
        m.setCreatedAt(LocalDateTime.now());
        messages.save(m);
        return m.getConversationId();
    }
}
