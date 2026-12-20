// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.archive;

import com.checkba.controller.AuthController;
import com.checkba.service.ProjectMemberService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MatterArchiveControllerTest {

    private MatterArchiveExportService exportService;
    private MatterArchiveVerifyService verifyService;
    private ArchiveSigningKeyService signingKeyService;
    private ProjectMemberService memberService;
    private MatterArchiveController controller;

    private static final long PROJECT_ID = 77L;
    private static final long USER_ID = 9L;
    private static final String SESSION_ID = "test-session";

    @BeforeEach
    void setUp() {
        exportService = Mockito.mock(MatterArchiveExportService.class);
        verifyService = Mockito.mock(MatterArchiveVerifyService.class);
        signingKeyService = Mockito.mock(ArchiveSigningKeyService.class);
        memberService = Mockito.mock(ProjectMemberService.class);
        controller = new MatterArchiveController(exportService, verifyService, signingKeyService, memberService);
    }

    @Test
    void clientRoleCannotExportOrReadSigningStatus() {
        when(memberService.hasReadPermission(PROJECT_ID, USER_ID)).thenReturn(true);
        when(memberService.isClient(PROJECT_ID, USER_ID)).thenReturn(true);

        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession(SESSION_ID)).thenReturn(USER_ID);
            assertThrows(IllegalArgumentException.class, () -> controller.signingStatus(PROJECT_ID, SESSION_ID));
            assertThrows(IllegalArgumentException.class, () -> controller.exportArchive(PROJECT_ID, false, SESSION_ID));
        }
    }

    @Test
    void nonMemberCannotAccessArchiveEndpoints() {
        when(memberService.hasReadPermission(PROJECT_ID, USER_ID)).thenReturn(false);

        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession(SESSION_ID)).thenReturn(USER_ID);
            assertThrows(IllegalArgumentException.class, () -> controller.signingStatus(PROJECT_ID, SESSION_ID));
            assertThrows(IllegalArgumentException.class, () -> controller.exportArchive(PROJECT_ID, null, SESSION_ID));
        }
    }

    @Test
    void nonAdminWriterCannotGenerateOrRotateSigningKey() {
        when(memberService.hasReadPermission(PROJECT_ID, USER_ID)).thenReturn(true);
        when(memberService.isClient(PROJECT_ID, USER_ID)).thenReturn(false);
        doThrow(new IllegalArgumentException("only project administrators"))
                .when(memberService).checkAdminPermission(PROJECT_ID, USER_ID);

        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession(SESSION_ID)).thenReturn(USER_ID);
            assertThrows(IllegalArgumentException.class, () -> controller.generateSigningKey(PROJECT_ID, false, SESSION_ID));
            assertThrows(IllegalArgumentException.class, () -> controller.generateSigningKey(PROJECT_ID, true, SESSION_ID));
            verify(signingKeyService, never()).generateProjectKey(eq(PROJECT_ID), any(Boolean.class));
        }
    }

    @Test
    void projectAdminGeneratesProjectScopedSigningKeyOnly() {
        when(memberService.hasReadPermission(PROJECT_ID, USER_ID)).thenReturn(true);
        when(memberService.isClient(PROJECT_ID, USER_ID)).thenReturn(false);
        ArchiveSigningKeyService.SigningKeyStatus stubStatus = new ArchiveSigningKeyService.SigningKeyStatus(
                true, "Ed25519", "project-local", "project", "abcd1234abcd1234", "a".repeat(64),
                "-----BEGIN PUBLIC KEY-----\nTEST\n-----END PUBLIC KEY-----\n"
        );
        when(signingKeyService.generateProjectKey(PROJECT_ID, true)).thenReturn(stubStatus);

        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession(SESSION_ID)).thenReturn(USER_ID);
            var resp = controller.generateSigningKey(PROJECT_ID, true, SESSION_ID);
            assertEquals(200, resp.getStatusCode().value());
            verify(memberService).checkAdminPermission(PROJECT_ID, USER_ID);
            verify(signingKeyService).generateProjectKey(PROJECT_ID, true);
        }
    }

    @Test
    void authenticatedUserCanVerifyUploadedArchive() throws Exception {
        MatterArchiveVerifyService.VerificationReport stub = new MatterArchiveVerifyService.VerificationReport(
                MatterArchiveVerifyService.STATUS_VERIFIED,
                true, true, true, false, "abcd1234abcd1234", "a".repeat(64),
                true, "b".repeat(64), "awd-matter-manifest-v1", "Matter A", PROJECT_ID,
                "2026-12-20T00:00:00Z", "0.95.2", 3, 1, 0, 5, 2, false, false, List.of()
        );
        when(verifyService.verify(any(), eq(null))).thenReturn(stub);

        MockMultipartFile file = new MockMultipartFile("file", "archive.zip", "application/zip",
                "PK\u0003\u0004dummy".getBytes(StandardCharsets.UTF_8));
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession(SESSION_ID)).thenReturn(USER_ID);
            var resp = controller.verifyArchive(null, file, null, SESSION_ID);
            assertEquals(200, resp.getStatusCode().value());
            Map<String, Object> body = resp.getBody();
            assertNotNull(body);
            assertEquals(0, body.get("code"));
            @SuppressWarnings("unchecked")
            Map<String, Object> data = (Map<String, Object>) body.get("data");
            assertEquals("verified", data.get("status"));
            assertEquals(true, data.get("valid"));
        }
    }
}
