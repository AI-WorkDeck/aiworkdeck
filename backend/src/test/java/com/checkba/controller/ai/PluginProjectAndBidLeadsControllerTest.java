// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.model.dto.ProjectCreateRequest;
import com.checkba.model.entity.Project;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectService;
import com.checkba.service.UserSessionService;
import com.checkba.service.ai.PluginService;
import com.checkba.service.bidleads.BidLeadSearchResult;
import com.checkba.service.bidleads.BidLeadService;
import com.checkba.service.bidleads.BidLeadStatus;
import com.checkba.service.bidleads.LeadRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class PluginProjectAndBidLeadsControllerTest {

    private static final String SESSION = "test-session-bid-leads-p1a";
    private static final Long USER_ID = 42L;

    private PluginService pluginService;
    private ProjectService projectService;
    private BidLeadService bidLeadService;
    private PluginProjectController projectController;
    private PluginBidLeadsController bidLeadsController;

    @BeforeEach
    void setup() {
        AuthController.registerLocalIdentityService(new LocalIdentityService(null, null, null, null, false));
        UserSessionService sessions = mock(UserSessionService.class);
        when(sessions.resolveUserId(anyString())).thenReturn(null);
        when(sessions.resolveUserId(SESSION)).thenReturn(USER_ID);
        AuthController.registerUserSessionService(sessions);
        pluginService = mock(PluginService.class);
        projectService = mock(ProjectService.class);
        bidLeadService = mock(BidLeadService.class);
        projectController = new PluginProjectController(pluginService, projectService);
        bidLeadsController = new PluginBidLeadsController(pluginService, bidLeadService);
    }

    @AfterEach
    void tearDown() {
        AuthController.registerUserSessionService(null);
        AuthController.registerLocalIdentityService(null);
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
        assertEquals(HttpStatus.BAD_REQUEST, projectController.createPluginProject("pitch-materials", Map.of("name", "A", "projectType", Project.SCRATCH), SESSION).getStatusCode());
        verifyNoInteractions(projectService);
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
        when(bidLeadService.status(USER_ID)).thenReturn(new BidLeadStatus(true, "byo-mcp", "byo-mcp:qichacha-tender", "qichacha-tender", true, true, true, false, List.of("search_tenders"), "ok"));
        when(bidLeadService.search(eq(USER_ID), any())).thenReturn(new BidLeadSearchResult(List.of(), 0, null, "", "byo-mcp:qichacha-tender", false));
        when(bidLeadService.detail(USER_ID, "lead-1")).thenReturn(new LeadRecord("lead-1", "T", "B", "", "", "", "", "", "", "", "", "body", "", List.of(), "byo-mcp:qichacha-tender"));

        assertEquals(HttpStatus.OK, bidLeadsController.invoke("pitch-materials", "status", null, SESSION).getStatusCode());
        assertEquals(HttpStatus.OK, bidLeadsController.invoke("pitch-materials", "search", Map.of("keywords", List.of("法律顾问")), SESSION).getStatusCode());
        assertEquals(HttpStatus.OK, bidLeadsController.invoke("pitch-materials", "detail", Map.of("leadId", "lead-1"), SESSION).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, bidLeadsController.invoke("pitch-materials", "detail", Map.of(), SESSION).getStatusCode());
        assertEquals(HttpStatus.BAD_REQUEST, bidLeadsController.invoke("pitch-materials", "delete", Map.of(), SESSION).getStatusCode());
    }
}
