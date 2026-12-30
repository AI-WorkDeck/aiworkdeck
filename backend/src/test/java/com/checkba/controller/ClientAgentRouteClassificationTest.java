// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.service.clientagent.ClientAgentService;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.bind.annotation.*;

import java.lang.reflect.Method;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * The client Q&A agent's case-server routes (dev-board#1896) come in two audiences. Every route must be classified
 * here, so a new one can't slip in without deciding who may call it: lawyer routes go through
 * {@code ClientAgentService.requireLawyer}/{@code mine} (refuse clients), client routes through {@code requireClient}
 * (refuse everyone else). Those gates are exercised in {@code ClientAgentServiceTest}.
 */
class ClientAgentRouteClassificationTest {

    static final Set<String> LAWYER = Set.of(
            "GET /api/projects/{projectId}/client-agent", "PUT /api/projects/{projectId}/client-agent",
            "DELETE /api/projects/{projectId}/client-agent", "POST /api/projects/{projectId}/client-agent/status",
            "GET /api/projects/{projectId}/client-agent/escalations",
            "POST /api/projects/{projectId}/client-agent/escalations/{id}/resolve",
            "POST /api/projects/{projectId}/client-agent/escalations/{id}/read",
            "GET /api/client-agent/escalations/mine",
            "POST /api/projects/{projectId}/client-agent/limit", "GET /api/client-agent/notices/mine",
            "POST /api/projects/{projectId}/client-agent/notices/{key}/read");
    static final Set<String> CLIENT = Set.of(
            "GET /api/client-agent/portal", "GET /api/client-agent/portal/messages",
            "POST /api/client-agent/portal/ask", "POST /api/client-agent/portal/escalate");

    @Test
    void everyRouteIsClassified() {
        Set<String> routes = new TreeSet<>();
        for (Method m : ClientAgentController.class.getDeclaredMethods()) {
            String r = route(m);
            if (r != null) routes.add(r);
        }
        Set<String> expected = new TreeSet<>(LAWYER);
        expected.addAll(CLIENT);
        assertEquals(expected, routes);
        for (String r : CLIENT) assertTrue(r.contains("/api/client-agent/portal"), r);
        for (String r : LAWYER) assertFalse(r.contains("/portal"), r);
    }

    @Test
    void aDesktopBackendDoesNotServeThem() {
        ClientAgentController controller = new ClientAgentController(mock(ClientAgentService.class));
        ReflectionTestUtils.setField(controller, "localMode", true);
        assertThrows(ClientAgentController.NotHere.class, () -> controller.portal("any"));
        assertThrows(ClientAgentController.NotHere.class, () -> controller.get(1L, "any"));
        ResponseEntity<Map<String, Object>> r = controller.onNotHere();
        assertEquals(404, r.getStatusCode().value());
    }

    private static String route(Method m) {
        if (m.isAnnotationPresent(GetMapping.class)) return "GET " + m.getAnnotation(GetMapping.class).value()[0];
        if (m.isAnnotationPresent(PostMapping.class)) return "POST " + m.getAnnotation(PostMapping.class).value()[0];
        if (m.isAnnotationPresent(PutMapping.class)) return "PUT " + m.getAnnotation(PutMapping.class).value()[0];
        if (m.isAnnotationPresent(DeleteMapping.class)) return "DELETE " + m.getAnnotation(DeleteMapping.class).value()[0];
        return null;
    }
}
