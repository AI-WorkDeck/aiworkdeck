// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.service.mobile.MobileRelayClientService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * The desktop shell reports that the computer woke up (dev-board#1918), so the cloud connection is rebuilt at once.
 * Needs the per-child control token, like {@link DesktopShutdownController}; the local access filter still applies.
 */
@RestController
@ConditionalOnProperty(name = "security.local-mode", havingValue = "true")
public class DesktopPowerController {
    private final MobileRelayClientService relay;
    private final byte[] controlToken;

    @Autowired
    public DesktopPowerController(MobileRelayClientService relay) {
        this(relay, System.getenv("AWD_BACKEND_CONTROL_TOKEN"));
    }

    DesktopPowerController(MobileRelayClientService relay, String controlToken) {
        this.relay = relay;
        this.controlToken = controlToken == null ? new byte[0] : controlToken.getBytes(StandardCharsets.UTF_8);
    }

    @PostMapping("/api/desktop/resumed")
    public ResponseEntity<Void> resumed(
            @RequestHeader(value = "X-AWD-Backend-Control-Token", required = false) String token) {
        if (controlToken.length == 0 || token == null
                || !MessageDigest.isEqual(controlToken, token.getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.status(403).build();
        }
        relay.reconnectAfterWake();
        return ResponseEntity.noContent().build();
    }
}
