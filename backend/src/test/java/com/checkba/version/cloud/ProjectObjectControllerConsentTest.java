// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.version.cloud;

import com.checkba.service.DeviceTokenService;
import com.checkba.version.ProjectRepoService;
import com.checkba.version.WorkSessionService;
import com.checkba.version.objects.LocalVersionObjectStore.ObjectRef;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * C54: on the official case server a paid (non-free) part is accepted only when the uploader's account consented to
 * file cloud backup; the free allowance never asks. Refusals are 409 with a named code the desktop maps.
 */
class ProjectObjectControllerConsentTest {
    GitAccessService access = mock(GitAccessService.class);
    ProjectRepoService repos = mock(ProjectRepoService.class);
    ProjectObjectTransferService transfers = mock(ProjectObjectTransferService.class);
    ProjectObjectPlanService plans = mock(ProjectObjectPlanService.class);
    ObjectConsentGate gate = mock(ObjectConsentGate.class);
    ProjectObjectController controller;
    HttpServletRequest request = mock(HttpServletRequest.class);
    long size = 1000;
    ObjectRef object = new ObjectRef("a".repeat(64), size);

    @BeforeEach
    void setup() {
        when(repos.repositoryExists(7L)).thenReturn(true);
        when(access.authorize(any(), eq(7L), eq(true))).thenReturn(new DeviceTokenService.ResolvedToken(9L, 3L));
        when(request.getContentLengthLong()).thenReturn(size);
        controller = new ProjectObjectController(access, repos, mock(WorkSessionService.class), transfers);
        ReflectionTestUtils.setField(controller, "plans", plans);
        ReflectionTestUtils.setField(controller, "consent", gate);
    }

    @Test
    void aPaidPartWithoutConsentIsRefusedBeforeAnyByteIsStored() throws Exception {
        doThrow(new ObjectConsentGate.ConsentRefused("CONSENT_REQUIRED", "no")).when(gate).require(9L);
        assertThrows(ObjectConsentGate.ConsentRefused.class,
                () -> controller.put(7L, object.sha256(), 0, size, "b".repeat(64), null, request));
        verifyNoInteractions(transfers);
        var response = controller.consentRefused(new ObjectConsentGate.ConsentRefused("CONSENT_REQUIRED", "no"));
        assertEquals(409, response.getStatusCode().value());
        assertEquals("CONSENT_REQUIRED", response.getBody().get("code"));
        assertEquals(false, response.getBody().get("retryable"));
        var unavailable = controller.consentRefused(new ObjectConsentGate.ConsentRefused("CONSENT_CHECK_UNAVAILABLE", "later"));
        assertEquals(409, unavailable.getStatusCode().value());
        assertEquals(true, unavailable.getBody().get("retryable"));
    }

    /** Live check: refused before its body was read, Tomcat cut the connection and clients saw a broken pipe. */
    @Test
    void theRefusedPartIsReadBeforeTheAnswerSoClientsGetThe409() throws Exception {
        doThrow(new ObjectConsentGate.ConsentRefused("CONSENT_REQUIRED", "no")).when(gate).require(9L);
        var body = new java.io.ByteArrayInputStream(new byte[(int) size]);
        when(request.getInputStream()).thenReturn(new jakarta.servlet.ServletInputStream() {
            public int read() { return body.read(); }
            public int read(byte[] b, int off, int len) { return body.read(b, off, len); }
            public boolean isFinished() { return body.available() == 0; }
            public boolean isReady() { return true; }
            public void setReadListener(jakarta.servlet.ReadListener l) { }
        });
        assertThrows(ObjectConsentGate.ConsentRefused.class,
                () -> controller.put(7L, object.sha256(), 0, size, "b".repeat(64), null, request));
        assertEquals(0, body.available(), "the whole part was read before the 409");
    }

    @Test
    void aPaidPartWithConsentIsStored() throws Exception {
        controller.put(7L, object.sha256(), 0, size, "b".repeat(64), null, request);
        verify(gate).require(9L);
        verify(transfers).putPart(eq(7L), eq(object), eq(0), anyString(), any(), any(), isNull());
    }

    @Test
    void theFreeAllowanceNeverAsks() throws Exception {
        controller.put(7L, object.sha256(), 0, size, "b".repeat(64), "free", request);
        when(plans.isFreePlan(7L, object)).thenReturn(true);
        controller.put(7L, object.sha256(), 0, size, "b".repeat(64), null, request); // a free object's retried part, no header
        verifyNoInteractions(gate);
    }
}
