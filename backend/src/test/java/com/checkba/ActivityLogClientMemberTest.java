// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba;

import com.checkba.controller.AuthController;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectMember;
import com.checkba.model.entity.User;
import com.checkba.model.entity.UserActivityLog;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserActivityLogRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.UserActivityLogService;
import com.checkba.service.mobile.MobileAssistantContentSafetyService;
import com.checkba.service.mobile.MobileBillingService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** 客户成员不记录工作时长：上报照常回成功，不落库；服务端自己写的审计行不受影响。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:activity-client;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.local-mode=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("desktop")
class ActivityLogClientMemberTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper om;
    @Autowired UserRepository users;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository members;
    @Autowired UserActivityLogRepository logs;
    @Autowired UserActivityLogService activityLogs;
    @Autowired MobileAssistantContentSafetyService contentSafety;
    @SpyBean MobileBillingService billing;

    @TempDir static Path root;

    @DynamicPropertySource
    static void ownStorage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
    }

    private record Account(Long id, String session) {}

    private JsonNode send(String path, Object body, String session) throws Exception {
        var request = post(path).contentType(MediaType.APPLICATION_JSON).content(om.writeValueAsString(body));
        if (session != null) request.header("X-Session-Id", session);
        var response = mvc.perform(request).andReturn().getResponse();
        assertEquals(200, response.getStatus());
        return om.readTree(response.getContentAsString());
    }

    private Account account(String role) throws Exception {
        String session = send("/api/auth/register", Map.of("username", role + System.nanoTime(),
                "password", "pw123456", "displayName", role), null).path("data").path("sessionId").asText();
        Long id = AuthController.getUserIdFromSession(session);
        User user = users.findById(id).orElseThrow();
        user.setRole(role);
        users.save(user);
        return new Account(id, session);
    }

    private Long project(Long ownerId) {
        Project project = new Project();
        project.setName("p");
        project.setProjectType("OTHER");
        project.setListedCompanyName("");
        project.setTargetCompanyName("");
        project.setUserId(ownerId);
        return projects.save(project).getId();
    }

    private void join(Long projectId, Long userId, String role) {
        ProjectMember member = new ProjectMember();
        member.setProjectId(projectId);
        member.setUserId(userId);
        member.setRole(role);
        members.save(member);
    }

    /** 与网页端 logActivity 发出的请求体同形；projectId 为 null 时按旧版不带该键。 */
    private void report(Account who, String actionType, Long projectId) throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("actionType", actionType, "targetId", 7,
                "targetName", "a.docx", "duration", 5000, "metaInfo", ""));
        if (projectId != null) body.put("projectId", projectId);
        assertEquals(om.readTree("{\"code\":0,\"message\":\"Logged\"}"),
                send("/api/activity/log", body, who.session()));
    }

    private List<UserActivityLog> rows(Account who) {
        return logs.findTop500ByUserIdOrderByTimestampDesc(who.id());
    }

    @Test
    void reportsOfAClientAccountAreAnsweredAndNotStored() throws Exception {
        Account client = account("CLIENT");
        Long projectId = project(account("USER").id());
        join(projectId, client.id(), "CLIENT");

        for (String type : List.of("OPEN_FILE", "OPEN_URL")) {
            report(client, type, null);
            report(client, type, projectId);
        }

        assertEquals(0, rows(client).size());
    }

    @Test
    void aClientAccountIsNotStoredForAProjectItIsNotInOrThatDoesNotExist() throws Exception {
        Account client = account("CLIENT");
        Long notJoined = project(account("USER").id());

        report(client, "OPEN_FILE", notJoined);
        report(client, "OPEN_FILE", 999_999L);

        assertEquals(0, rows(client).size());
    }

    @Test
    void aClientMemberOfTheReportedProjectIsNotStoredThereOnly() throws Exception {
        Account member = account("USER");
        Long asClient = project(account("USER").id());
        join(asClient, member.id(), "CLIENT_GENERIC");
        Long own = project(member.id());

        report(member, "OPEN_FILE", asClient);
        report(member, "OPEN_FILE", own);

        assertEquals(List.of(own), rows(member).stream().map(UserActivityLog::getProjectId).toList());
    }

    @Test
    void reportsOfStaffAreStoredWithAndWithoutAProject() throws Exception {
        Account owner = account("USER"), colleague = account("USER");
        Long projectId = project(owner.id());
        join(projectId, colleague.id(), "PARTICIPANT");

        for (Account who : List.of(owner, colleague)) {
            report(who, "OPEN_FILE", projectId);
            report(who, "OPEN_URL", null);
            assertEquals(2, rows(who).size());
            assertEquals(List.of(5000L, 5000L), rows(who).stream().map(UserActivityLog::getDuration).toList());
        }
    }

    @Test
    void onlyFileAndPageSessionsAreStoredFromReports() throws Exception {
        Account staff = account("USER");

        for (String type : List.of("mobile_assistant_content", "ai_tool", "WORK", "LOGIN", "open_file", "")) report(staff, type, null);
        report(staff, "OPEN_FILE", null);

        assertEquals(List.of("OPEN_FILE"), rows(staff).stream().map(UserActivityLog::getActionType).toList());
    }

    @Test
    void auditRowsWrittenByTheServerForAClientAccountAreStored() throws Exception {
        Account client = account("CLIENT");
        doReturn("ALLOW").when(billing).contentCheck(any(), any());

        contentSafety.checkInput(client.id(), "c1", "r1", "今天有哪些日程",
                new UserActivityLogService.RequestMetadata("127.0.0.1", 1, "test"));
        activityLogs.logActivity(client.id(), "ai_tool", null, "read_file", 1L, "{}", null);

        assertEquals(List.of("ai_tool", "mobile_assistant_content"),
                rows(client).stream().map(UserActivityLog::getActionType).sorted().toList());
    }
}
