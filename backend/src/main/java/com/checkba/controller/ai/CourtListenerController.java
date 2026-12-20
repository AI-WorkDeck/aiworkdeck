// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.service.legal.courtlistener.CourtListenerConnectorService;
import com.checkba.service.legal.courtlistener.CourtListenerException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController
@RequestMapping("/api/connectors/courtlistener")
public class CourtListenerController {
    private final CourtListenerConnectorService connector;

    public CourtListenerController(CourtListenerConnectorService connector) { this.connector = connector; }

    @GetMapping
    public Map<String, Object> status(@RequestHeader(value = "X-Session-Id", required = false) String session) {
        return connector.status(AuthController.getUserIdFromSession(session));
    }

    @PutMapping
    public Map<String, Object> save(@RequestHeader(value = "X-Session-Id", required = false) String session,
            @RequestHeader("X-MCP-Scope") String scope,
            @RequestBody CourtListenerConnectorService.Update update) {
        return connector.save(AuthController.getUserIdFromSession(session), update, scope);
    }

    @PostMapping("/test")
    public Map<String, Object> test(@RequestHeader(value = "X-Session-Id", required = false) String session,
            @RequestHeader("X-MCP-Scope") String scope) {
        return connector.testConnection(AuthController.getUserIdFromSession(session), scope);
    }

    @ExceptionHandler(CourtListenerException.class)
    public ResponseEntity<?> error(CourtListenerException error) {
        return ResponseEntity.status(error.status()).body(Map.of(
                "code", 1, "errorCode", error.code(), "message", error.getMessage()));
    }
}
