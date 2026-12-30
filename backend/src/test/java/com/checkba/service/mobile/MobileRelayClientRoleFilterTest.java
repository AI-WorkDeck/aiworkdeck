// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.ProjectTask;
import com.checkba.model.entity.User;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.ProjectTaskRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ProjectProfileService;
import com.checkba.service.account.AccountService;
import com.checkba.service.ai.tools.WebTools;
import com.checkba.service.task.ProjectTaskService;
import com.checkba.storage.StorageServiceFactory;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 复核：桌面端手机推送（{@link MobileRelayClientService} 的目录 / 日程 / 个人助理摘要三条推送）在客户身份下
 * 不把律师专用内容（「下一步」、事项备注、负责人）推上云。
 *
 * <p>不 mock 任务与档案服务：真 Spring 容器 + 真 H2 + 真 {@link ProjectTaskService} / {@link ProjectProfileService}
 * / {@link ProjectRepository}，只把云中转换成本机回环 HTTP 桩，截下每一个请求体。律师身份为对照组，
 * 证明这三个专用词确实会进入推送（断言非空）。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:relay-role-filter;MODE=PostgreSQL;"
                + "DATABASE_TO_LOWER=TRUE;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1"
})
@ActiveProfiles("desktop")
class MobileRelayClientRoleFilterTest {
    static final String NEXT_STEP = "NEXTSTEPWORD7Q";
    static final String NOTE = "TASKNOTEWORD7Q";
    static final String ASSIGNEE = "ASSIGNEEWORD7Q";
    static final String LAWYER_PROJECT = "LAWYERPROJECTWORD7Q";
    static final String CLIENT_PROJECT = "CLIENTPROJECTWORD7Q";
    static final String VISIBLE_TITLE = "VISIBLETITLEWORD7Q";

    @MockBean WebTools webTools;
    @Autowired ProjectRepository projects;
    @Autowired ProjectTaskRepository taskRepository;
    @Autowired ProjectMemberRepository members;
    @Autowired UserRepository users;
    @Autowired ProjectTaskService tasks;
    @Autowired ProjectProfileService profiles;

    @TempDir Path home;
    HttpServer server;
    MobileRelayClientService client;
    final List<String> captured = new CopyOnWriteArrayList<>();
    final ObjectMapper json = new ObjectMapper();

    User lawyer, clientUser;

    @BeforeEach
    void setup() throws Exception {
        String run = UUID.randomUUID().toString().substring(0, 8);
        lawyer = user("lawyer-" + run, ASSIGNEE, "USER");
        clientUser = user("client-" + run, "Client " + run, "CLIENT");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/mobile", ex -> {
            String path = ex.getRequestURI().getPath();
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            captured.add(ex.getRequestMethod() + " " + ex.getRequestURI() + "\n" + body);
            Object data = Map.of();
            if (path.endsWith("/settings") || path.endsWith("/status"))
                data = Map.of("enabled", true, "subscriptionActive", true, "backupEnabled", true);
            else if (path.equals("/api/mobile/assistant/summaries")) data = List.of();
            byte[] response = json.writeValueAsBytes(Map.of("code", 0, "data", data));
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, response.length);
            ex.getResponseBody().write(response);
            ex.close();
        });
        server.start();
    }

    @AfterEach
    void cleanup() {
        if (client != null) client.shutdown();
        if (server != null) server.stop(0);
    }

    /** 对照组：律师本人推送，三个专用词都进了推送内容——证明下面客户组的 0 次不是空断言。 */
    @Test
    void lawyerControlPushContainsAllThreeStaffOnlyWords() throws Exception {
        Project p = lawyerProject();
        runAllPushesAs(lawyer.getId());
        String all = String.join("\n", captured);
        System.out.println("[relay-audit] lawyer control captured " + captured.size() + " requests: counts nextStep="
                + count(all, NEXT_STEP) + " note=" + count(all, NOTE) + " assignee=" + count(all, ASSIGNEE)
                + " project=" + count(all, LAWYER_PROJECT));
        assertTrue(count(all, LAWYER_PROJECT) > 0, "lawyer project must be pushed: " + p.getId());
        assertTrue(count(all, NEXT_STEP) > 0, all);
        assertTrue(count(all, NOTE) > 0, all);
        assertTrue(count(all, ASSIGNEE) > 0, all);
    }

    /**
     * 客户成员：律师的项目在本机库里、客户是该项目的 CLIENT_NAMED 成员；客户自己另有一个项目（保证推送真的发生）。
     * 推送内容里不得出现律师项目名与三个专用词。
     */
    @Test
    void clientMemberPushNeverCarriesLawyerProjectOrStaffOnlyWords() throws Exception {
        Project lawyerOwned = lawyerProject();
        member(lawyerOwned.getId(), clientUser.getId(), "CLIENT_NAMED");
        Project own = project(CLIENT_PROJECT, clientUser.getId());
        task(own.getId(), VISIBLE_TITLE, "user", null, null, clientUser.getId());
        runAllPushesAs(clientUser.getId());
        String all = String.join("\n", captured);
        System.out.println("[relay-audit] client member captured " + captured.size() + " requests: counts nextStep="
                + count(all, NEXT_STEP) + " note=" + count(all, NOTE) + " assignee=" + count(all, ASSIGNEE)
                + " lawyerProject=" + count(all, LAWYER_PROJECT) + " clientProject=" + count(all, CLIENT_PROJECT)
                + " visibleTitle=" + count(all, VISIBLE_TITLE));
        assertTrue(count(all, CLIENT_PROJECT) > 0, "push must actually have happened");
        assertTrue(count(all, VISIBLE_TITLE) > 0, "calendar push must actually have happened");
        assertEquals(0, count(all, LAWYER_PROJECT), all);
        assertEquals(0, count(all, NEXT_STEP), all);
        assertEquals(0, count(all, NOTE), all);
        assertEquals(0, count(all, ASSIGNEE), all);
    }

    /**
     * 最坏情形：律师专用内容就落在本机客户账号自己名下的项目里（库里所有者 = 客户、账号角色 = CLIENT），
     * 推送会带上这个项目，只能靠按看的人过滤去掉三类内容。
     */
    @Test
    void accountLevelClientOwningTheProjectStillGetsStaffOnlyContentStripped() throws Exception {
        Project p = project(LAWYER_PROJECT, clientUser.getId());
        fillStaffOnlyContent(p.getId());
        task(p.getId(), VISIBLE_TITLE, "user", null, null, clientUser.getId());
        runAllPushesAs(clientUser.getId());
        String all = String.join("\n", captured);
        System.out.println("[relay-audit] account-level client captured " + captured.size() + " requests: counts nextStep="
                + count(all, NEXT_STEP) + " note=" + count(all, NOTE) + " assignee=" + count(all, ASSIGNEE)
                + " project=" + count(all, LAWYER_PROJECT) + " visibleTitle=" + count(all, VISIBLE_TITLE));
        assertTrue(count(all, LAWYER_PROJECT) > 0, "push must actually have happened");
        assertTrue(count(all, VISIBLE_TITLE) > 0, "calendar push must actually have happened");
        assertEquals(0, count(all, NEXT_STEP), all);
        assertEquals(0, count(all, NOTE), all);
        assertEquals(0, count(all, ASSIGNEE), all);
    }

    // ---------------------------------------------------------------- fixtures

    private void runAllPushesAs(Long localUserId) throws Exception {
        Files.writeString(home.resolve("mobile-relay.json"), json.writeValueAsString(Map.of(
                "deviceId", "audit-device", "token", "awdt_audit", "accountFingerprint", "audit-owner",
                "serverUrl", "http://127.0.0.1:" + server.getAddress().getPort())));
        AccountService account = mock(AccountService.class);
        when(account.currentKeyOrNull()).thenReturn("awdk_audit");
        when(account.accountFingerprintOrNull()).thenReturn("audit-owner");
        when(account.connectionSnapshot()).thenAnswer(i -> new AccountService.ConnectionSnapshot(
                "https://www.aiworkdeck.com", "awdk_audit", "audit-owner", account.connectionVersion()));
        when(account.isCurrentConnection(any())).thenReturn(true);
        LocalIdentityService identity = mock(LocalIdentityService.class);
        when(identity.localUserId()).thenReturn(localUserId);
        client = new MobileRelayClientService(true, true, "http://127.0.0.1:" + server.getAddress().getPort(), "",
                home.toString(), account, identity, projects, mock(ProjectFileService.class),
                mock(StorageServiceFactory.class), mock(ProjectAiMessageService.class), mock(DesktopRefHandler.class));
        ReflectionTestUtils.setField(client, "mobileTasks", tasks);
        ReflectionTestUtils.setField(client, "mobileProfiles", profiles);
        // The three real outbound pushes that carry project content: directory, calendar snapshot, assistant summary.
        client.pushDirectory();
        client.syncMobileCalendar();
        client.syncMobileAssistant();
    }

    private Project lawyerProject() {
        Project p = project(LAWYER_PROJECT, lawyer.getId());
        fillStaffOnlyContent(p.getId());
        return p;
    }

    /** 「下一步」（档案字段 + 由下一步记下的事项）、事项备注、负责人，各带一个独特专用词。 */
    private void fillStaffOnlyContent(Long projectId) {
        profiles.saveUserField(projectId, "nextStep", NEXT_STEP + " profile");
        task(projectId, NEXT_STEP + " task", ProjectTaskService.SOURCE_NEXT_STEP, null, null, lawyer.getId());
        task(projectId, "Ordinary task", "user", NOTE + " internal note", lawyer.getId(), lawyer.getId());
    }

    private User user(String username, String displayName, String role) {
        User u = new User();
        u.setUsername(username);
        u.setDisplayName(displayName);
        u.setPassword("x");
        u.setRole(role);
        return users.save(u);
    }

    private Project project(String name, Long ownerId) {
        Project p = new Project();
        p.setName(name);
        p.setProjectType("BLANK");
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(ownerId);
        p.setCreatedAt(LocalDateTime.now());
        return projects.save(p);
    }

    private void member(Long projectId, Long userId, String role) {
        ProjectMember m = new ProjectMember();
        m.setProjectId(projectId);
        m.setUserId(userId);
        m.setRole(role);
        m.setJoinedAt(LocalDateTime.now());
        members.save(m);
    }

    private void task(Long projectId, String title, String source, String notes, Long assigneeId, Long creator) {
        ProjectTask t = new ProjectTask();
        t.setUid(UUID.randomUUID().toString());
        t.setProjectId(projectId);
        t.setTitle(title);
        t.setDueDate(LocalDate.now().plusDays(3));
        t.setStatus("OPEN");
        t.setSource(source);
        t.setUserId(creator);
        t.setNotes(notes);
        t.setAssigneeId(assigneeId);
        t.setRemindBefore(60);
        t.setCreatedAt(LocalDateTime.now());
        t.setUpdatedAt(LocalDateTime.now());
        taskRepository.save(t);
    }

    private static int count(String haystack, String needle) {
        int n = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + 1)) n++;
        return n;
    }
}
