// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.model.dto.ProjectCreateRequest;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.User;
import com.checkba.repository.UserRepository;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectCreationPolicy;
import com.checkba.service.ProjectService;
import com.checkba.service.UserSessionService;
import com.checkba.service.ai.PluginService;
import com.checkba.service.ai.mcp.PluginMcpException;
import com.checkba.service.bidleads.BidLeadSearchResult;
import com.checkba.service.bidleads.BidLeadService;
import com.checkba.service.bidleads.BidLeadStatus;
import com.checkba.service.bidleads.LeadRecord;
import com.checkba.service.platform.GatewayException;
import jakarta.persistence.Column;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class PluginProjectAndBidLeadsControllerTest {

    private static final String SESSION = "test-session-bid-leads-p1a";
    private static final String CLIENT_SESSION = "test-session-client-role";
    private static final String READONLY_SESSION = "test-session-readonly-role";
    private static final Long USER_ID = 42L;
    private static final Long CLIENT_USER_ID = 43L;
    private static final Long READONLY_USER_ID = 44L;

    private PluginService pluginService;
    private ProjectService projectService;
    private UserRepository userRepository;
    private ProjectCreationPolicy creationPolicy;
    private BidLeadService bidLeadService;
    private PluginProjectController projectController;
    private PluginBidLeadsController bidLeadsController;

    @BeforeEach
    void setup() {
        AuthController.registerLocalIdentityService(new LocalIdentityService(null, null, null, null, false));
        UserSessionService sessions = mock(UserSessionService.class);
        when(sessions.resolveUserId(anyString())).thenReturn(null);
        when(sessions.resolveUserId(SESSION)).thenReturn(USER_ID);
        when(sessions.resolveUserId(CLIENT_SESSION)).thenReturn(CLIENT_USER_ID);
        when(sessions.resolveUserId(READONLY_SESSION)).thenReturn(READONLY_USER_ID);
        AuthController.registerUserSessionService(sessions);

        userRepository = mock(UserRepository.class);
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(userWithRole(USER_ID, "USER")));
        when(userRepository.findById(CLIENT_USER_ID)).thenReturn(Optional.of(userWithRole(CLIENT_USER_ID, "CLIENT")));
        when(userRepository.findById(READONLY_USER_ID)).thenReturn(Optional.of(userWithRole(READONLY_USER_ID, "READ_ONLY")));

        pluginService = mock(PluginService.class);
        projectService = mock(ProjectService.class);
        creationPolicy = new ProjectCreationPolicy(userRepository, false);
        bidLeadService = mock(BidLeadService.class);
        projectController = new PluginProjectController(pluginService, projectService, creationPolicy);
        bidLeadsController = new PluginBidLeadsController(pluginService, bidLeadService);
    }

    @AfterEach
    void tearDown() {
        AuthController.registerUserSessionService(null);
        AuthController.registerLocalIdentityService(null);
    }

    private static User userWithRole(Long id, String role) {
        User u = new User();
        u.setId(id);
        u.setUsername("user-" + id);
        u.setDisplayName("User " + id);
        u.setRole(role);
        return u;
    }

    private void mockPlugin(String id, boolean enabled, String revoked, List<String> perms) {
        PluginService.PluginMetadata meta = new PluginService.PluginMetadata();
        meta.setId(id);
        meta.setPermissions(perms);
        when(pluginService.getPlugin(id)).thenReturn(meta);
        when(pluginService.isEnabled(id)).thenReturn(enabled);
        when(pluginService.revokedReason(id)).thenReturn(revoked);
    }

    @Test
    void projectsCreateRejectsUnauthenticatedMissingPermissionAndInvalidParams() {
        ResponseEntity<Map<String, Object>> unauth = projectController.createPluginProject("pitch-materials", Map.of("name", "A"), "bad-session");
        assertEquals(HttpStatus.UNAUTHORIZED, unauth.getStatusCode());

        mockPlugin("pitch-materials", true, null, List.of("file_read", "file_write"));
        ResponseEntity<Map<String, Object>> noPerm = projectController.createPluginProject("pitch-materials", Map.of("name", "A"), SESSION);
        assertEquals(HttpStatus.FORBIDDEN, noPerm.getStatusCode());
        assertEquals("permission_denied", noPerm.getBody().get("errorCode"));

        mockPlugin("pitch-materials", false, null, List.of("project_create"));
        assertEquals(HttpStatus.NOT_FOUND, projectController.createPluginProject("pitch-materials", Map.of("name", "A"), SESSION).getStatusCode());

        mockPlugin("pitch-materials", true, null, List.of("project_create"));
        assertEquals(HttpStatus.BAD_REQUEST, projectController.createPluginProject("pitch-materials", Map.of("name", "   "), SESSION).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, projectController.createPluginProject("pitch-materials", Map.of("name", "///\\\u0000"), SESSION).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, projectController.createPluginProject("pitch-materials", Map.of("name", "A".repeat(121)), SESSION).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, projectController.createPluginProject("pitch-materials", Map.of("name", "A", "projectType", Project.SCRATCH), SESSION).getStatusCode());
        verifyNoInteractions(projectService);
    }

    @Test
    void projectsCreateEnforcesAccountRoleAndTenantPolicyBeforeBothReuseAndCreation() {
        mockPlugin("pitch-materials", true, null, List.of("project_create"));
        Project existing = new Project();
        existing.setId(99L);
        existing.setName("Existing");
        when(projectService.findCreatedByRequestId(any(), any())).thenReturn(Optional.of(existing));

        // CLIENT account denied even when an idempotent project lookup would have matched
        ResponseEntity<Map<String, Object>> clientResp = projectController.createPluginProject(
                "pitch-materials", Map.of("name", "Test", "clientRequestId", "req-1"), CLIENT_SESSION);
        assertEquals(HttpStatus.FORBIDDEN, clientResp.getStatusCode());
        assertEquals("permission_denied", clientResp.getBody().get("errorCode"));

        // Account-level READ_ONLY role denied before reuse or creation
        ResponseEntity<Map<String, Object>> roResp = projectController.createPluginProject(
                "pitch-materials", Map.of("name", "Test", "clientRequestId", "req-1"), READONLY_SESSION);
        assertEquals(HttpStatus.FORBIDDEN, roResp.getStatusCode());
        assertEquals("permission_denied", roResp.getBody().get("errorCode"));

        // Workspace/tenant-level creation disabled blocks even normal USER accounts
        PluginProjectController disabledTenantController = new PluginProjectController(
                pluginService, projectService, new ProjectCreationPolicy(userRepository, true));
        ResponseEntity<Map<String, Object>> disabledResp = disabledTenantController.createPluginProject(
                "pitch-materials", Map.of("name", "Test", "clientRequestId", "req-1"), SESSION);
        assertEquals(HttpStatus.FORBIDDEN, disabledResp.getStatusCode());
        assertEquals("permission_denied", disabledResp.getBody().get("errorCode"));

        verifyNoInteractions(projectService);
    }

    @Test
    @SuppressWarnings("unchecked")
    void projectsCreateNormalizesNameAndBoundsScopedRequestIdToColumnLength() throws Exception {
        mockPlugin("pitch-materials", true, null, List.of("project_create"));
        Field colField = Project.class.getDeclaredField("createRequestId");
        Column col = colField.getAnnotation(Column.class);
        assertNotNull(col);
        assertEquals(Project.MAX_CREATE_REQUEST_ID_LENGTH, col.length());

        Project p = new Project();
        p.setId(202L);
        p.setName(".. foo bar");
        when(projectService.findCreatedByRequestId(any(), eq(USER_ID))).thenReturn(Optional.empty());
        when(projectService.createProject(any(), eq(USER_ID))).thenReturn(p);

        String longRawReqId = "bid-lead:" + "a".repeat(110); // 119 chars (<= 128 allowed, > 100 column limit)
        ResponseEntity<Map<String, Object>> resp = projectController.createPluginProject(
                "pitch-materials",
                Map.of("name", " ../foo/bar:\u0000\u202e  ", "clientRequestId", longRawReqId),
                SESSION);
        assertEquals(HttpStatus.OK, resp.getStatusCode());

        ArgumentCaptor<ProjectCreateRequest> captor = ArgumentCaptor.forClass(ProjectCreateRequest.class);
        verify(projectService).createProject(captor.capture(), eq(USER_ID));
        assertEquals(".. foo bar", captor.getValue().getName());
        String scoped = captor.getValue().getClientRequestId();
        assertNotNull(scoped);
        assertTrue(scoped.length() <= col.length(), "scoped request id must fit DB column length 100: " + scoped.length());
        assertTrue(scoped.startsWith("plugin:h:"));
        // Deterministic & scoped by both userId and pluginId
        assertEquals(scoped, PluginProjectController.buildScopedRequestId(USER_ID, "pitch-materials", longRawReqId));
        assertNotEquals(scoped, PluginProjectController.buildScopedRequestId(USER_ID + 1, "pitch-materials", longRawReqId));
        assertNotEquals(scoped, PluginProjectController.buildScopedRequestId(USER_ID, "other-plugin", longRawReqId));
    }

    @Test
    @SuppressWarnings("unchecked")
    void projectsCreateIsIdempotentByPluginScopedClientRequestId() {
        mockPlugin("pitch-materials", true, null, List.of("project_create"));
        Project p = new Project();
        p.setId(101L);
        p.setName("投标-甲集团-常年法律顾问");

        when(projectService.findCreatedByRequestId(any(), eq(USER_ID)))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(p));
        when(projectService.createProject(any(), eq(USER_ID))).thenReturn(p);

        Map<String, Object> reqBody = Map.of("name", "投标-甲集团-常年法律顾问", "clientRequestId", "lead-5e7ee");
        ResponseEntity<Map<String, Object>> first = projectController.createPluginProject("pitch-materials", reqBody, SESSION);
        assertEquals(HttpStatus.OK, first.getStatusCode());
        Map<String, Object> firstData = (Map<String, Object>) first.getBody().get("data");
        assertEquals("101", firstData.get("projectId"));
        assertEquals("投标-甲集团-常年法律顾问", firstData.get("name"));
        assertEquals(true, firstData.get("created"));

        ArgumentCaptor<ProjectCreateRequest> captor = ArgumentCaptor.forClass(ProjectCreateRequest.class);
        verify(projectService, times(1)).createProject(captor.capture(), eq(USER_ID));
        assertEquals("plugin:pitch-materials:lead-5e7ee", captor.getValue().getClientRequestId());
        assertEquals("BLANK", captor.getValue().getProjectType());

        // Second call with the same clientRequestId reuses the existing project without duplicating.
        ResponseEntity<Map<String, Object>> second = projectController.createPluginProject("pitch-materials", reqBody, SESSION);
        assertEquals(HttpStatus.OK, second.getStatusCode());
        Map<String, Object> secondData = (Map<String, Object>) second.getBody().get("data");
        assertEquals("101", secondData.get("projectId"));
        assertEquals(false, secondData.get("created"));
        verify(projectService, times(1)).createProject(any(), eq(USER_ID));
    }

    @Test
    void bidLeadsControllerEnforcesNetworkPermissionAndWorksWithoutProject() {
        assertEquals(HttpStatus.UNAUTHORIZED, bidLeadsController.invoke("pitch-materials", "status", Map.of(), "bad").getStatusCode());

        mockPlugin("pitch-materials", true, null, List.of("file_read"));
        ResponseEntity<Map<String, Object>> denied = bidLeadsController.invoke("pitch-materials", "search", Map.of("keywords", List.of("法律")), SESSION);
        assertEquals(HttpStatus.FORBIDDEN, denied.getStatusCode());
        assertEquals("permission_denied", denied.getBody().get("errorCode"));
        verifyNoInteractions(bidLeadService);

        mockPlugin("pitch-materials", true, null, List.of("network"));
        when(bidLeadService.status(USER_ID)).thenReturn(new BidLeadStatus(true, "platform-gateway", "platform-gateway:qichacha", true, true, "¥0.36 / 次", "标讯服务已就绪", "rev-1", "¥0.36 / 次"));
        when(bidLeadService.search(eq(USER_ID), any(), any())).thenReturn(new BidLeadSearchResult(List.of(), 0, null, "", "platform-gateway:qichacha", false));
        when(bidLeadService.detail(USER_ID, "lead-1", "¥0.36 / 次")).thenReturn(new LeadRecord("lead-1", "T", "B", "", "", "", "", "", "", "", "", "body", "", List.of(), "platform-gateway:qichacha"));

        assertEquals(HttpStatus.OK, bidLeadsController.invoke("pitch-materials", "status", null, SESSION).getStatusCode());
        assertEquals(HttpStatus.OK, bidLeadsController.invoke("pitch-materials", "search", Map.of("keywords", List.of("法律顾问")), SESSION).getStatusCode());
        assertEquals(HttpStatus.OK, bidLeadsController.invoke("pitch-materials", "detail", Map.of("leadId", "lead-1", "priceShown", "¥0.36 / 次"), SESSION).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, bidLeadsController.invoke("pitch-materials", "detail", Map.of(), SESSION).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, bidLeadsController.invoke("pitch-materials", "delete", Map.of(), SESSION).getStatusCode());
    }

    @Test
    void bidLeadsControllerMapsGatewayExceptionsCleanlyWithout500OrSessionWipeCopy() {
        mockPlugin("pitch-materials", true, null, List.of("network"));

        Map<GatewayException.Kind, String> expectedCodes = Map.of(
                GatewayException.Kind.NOT_CONNECTED, "NOT_CONNECTED",
                GatewayException.Kind.NO_CREDITS, "NO_CREDITS",
                GatewayException.Kind.SERVICE_DISABLED, "SERVICE_DISABLED",
                GatewayException.Kind.BUDGET_EXCEEDED, "BUDGET_EXCEEDED",
                GatewayException.Kind.BAD_REQUEST, "BAD_REQUEST",
                GatewayException.Kind.UPSTREAM_FAILED, "UPSTREAM_FAILED",
                GatewayException.Kind.UNAUTHORIZED, "NOT_CONNECTED"
        );
        for (var entry : expectedCodes.entrySet()) {
            when(bidLeadService.search(eq(USER_ID), any(), any()))
                    .thenThrow(new GatewayException(entry.getKey(), "raw MCP Token Gateway 未授权 登录失效"));
            ResponseEntity<Map<String, Object>> resp = bidLeadsController.invoke(
                    "pitch-materials", "search", Map.of("keywords", List.of("法律顾问")), SESSION);
            assertNotEquals(HttpStatus.INTERNAL_SERVER_ERROR, resp.getStatusCode());
            assertNotEquals(HttpStatus.UNAUTHORIZED, resp.getStatusCode(), "GatewayException must never emit 401 session wipe");
            assertEquals(1, resp.getBody().get("code"));
            assertEquals(entry.getValue(), resp.getBody().get("errorCode"));
            String msg = String.valueOf(resp.getBody().get("message"));
            assertFalse(msg.contains("未授权") || msg.contains("登录失效") || msg.contains("请重新登录"), "must not leak session-wipe wording: " + msg);
            assertFalse(msg.toLowerCase().contains("mcp") || msg.toLowerCase().contains("token") || msg.toLowerCase().contains("gateway"), "must not leak jargon: " + msg);
        }
    }

    @Test
    void bidLeadsSayMaintenanceInsteadOfNotOpen() {
        mockPlugin("pitch-materials", true, null, List.of("network"));
        when(bidLeadService.search(eq(USER_ID), any(), any())).thenThrow(GatewayException.maintenance());
        ResponseEntity<Map<String, Object>> resp = bidLeadsController.invoke(
                "pitch-materials", "search", Map.of("keywords", List.of("法律顾问")), SESSION);
        assertEquals(HttpStatus.CONFLICT, resp.getStatusCode());
        assertEquals("maintenance", resp.getBody().get("reason"));
        assertEquals("正在维护，稍后恢复。", resp.getBody().get("message"));
    }

    @Test
    void bidLeadsControllerPassesTheShownPriceAndReportsAMissingOne() {
        mockPlugin("pitch-materials", true, null, List.of("network"));
        when(bidLeadService.search(eq(USER_ID), any(), eq("¥0.36 / 次")))
                .thenReturn(new BidLeadSearchResult(List.of(), 0, null, "", "platform-gateway:qichacha", false));
        when(bidLeadService.search(eq(USER_ID), any(), isNull()))
                .thenThrow(new PluginMcpException("price_not_shown", 409, "请先查看价格"));

        assertEquals(HttpStatus.OK, bidLeadsController.invoke("pitch-materials", "search",
                Map.of("keywords", List.of("法律"), "priceShown", "¥0.36 / 次"), SESSION).getStatusCode());
        ResponseEntity<Map<String, Object>> refused = bidLeadsController.invoke("pitch-materials", "search",
                Map.of("keywords", List.of("法律")), SESSION);
        assertEquals(HttpStatus.CONFLICT, refused.getStatusCode());
        assertEquals("price_not_shown", refused.getBody().get("errorCode"));
    }

    @Test
    void paidBidLeadCallsAreTiedToTheAccountThatSawThePrice() {
        mockPlugin("pitch-materials", true, null, List.of("network"));
        java.util.List<String> payers = new java.util.ArrayList<>();
        when(bidLeadService.payerSeen(USER_ID, "rev-1")).thenReturn("cn:acct-1#gen-1");
        when(bidLeadService.payerSeen(USER_ID, null)).thenReturn("");
        when(bidLeadService.search(eq(USER_ID), any(), any())).thenAnswer(i -> {
            payers.add(com.checkba.service.platform.PaidCallScope.payer());
            return new BidLeadSearchResult(List.of(), 0, null, "", "p", false);
        });
        when(bidLeadService.detail(eq(USER_ID), any(), any())).thenAnswer(i -> {
            payers.add(com.checkba.service.platform.PaidCallScope.payer());
            return null;
        });

        bidLeadsController.invoke("pitch-materials", "search", Map.of("keywords", List.of("法律"), "connectionRevision", "rev-1"), SESSION);
        bidLeadsController.invoke("pitch-materials", "detail", Map.of("leadId", "L1", "connectionRevision", "rev-1"), SESSION);
        bidLeadsController.invoke("pitch-materials", "search", Map.of("keywords", List.of("法律")), SESSION);

        assertEquals(List.of("cn:acct-1#gen-1", "cn:acct-1#gen-1", ""), payers);
        assertNull(com.checkba.service.platform.PaidCallScope.payer());
    }
}
