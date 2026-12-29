// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.service.ai.AgentOrchestrator;
import com.checkba.service.mobile.RemoteDeviceService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.function.IntSupplier;

/** Whether the desktop shell should keep this computer awake now (dev-board#1918); the shell asks every few seconds. */
@RestController
@ConditionalOnProperty(name = "security.local-mode", havingValue = "true")
public class DesktopKeepAwakeController {
    private final RemoteDeviceService remote;
    private final IntSupplier activeRuns;
    private final byte[] controlToken;

    @Autowired
    public DesktopKeepAwakeController(RemoteDeviceService remote, ObjectProvider<AgentOrchestrator> orchestrator) {
        this(remote, () -> orchestrator.getObject().activeRunCount(), System.getenv("AWD_BACKEND_CONTROL_TOKEN"));
    }

    DesktopKeepAwakeController(RemoteDeviceService remote, IntSupplier activeRuns, String controlToken) {
        this.remote = remote;
        this.activeRuns = activeRuns;
        this.controlToken = controlToken == null ? new byte[0] : controlToken.getBytes(StandardCharsets.UTF_8);
    }

    @GetMapping("/api/desktop/keep-awake")
    public ResponseEntity<Map<String, Object>> keepAwake(
            @RequestHeader(value = "X-AWD-Backend-Control-Token", required = false) String token) {
        if (controlToken.length == 0 || token == null
                || !MessageDigest.isEqual(controlToken, token.getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.status(403).build();
        }
        String mode = remote.keepAwake();
        boolean hold = "on".equals(mode) || "auto".equals(mode) && activeRuns.getAsInt() > 0;
        return ResponseEntity.ok(Map.of("mode", mode, "hold", hold));
    }
}
