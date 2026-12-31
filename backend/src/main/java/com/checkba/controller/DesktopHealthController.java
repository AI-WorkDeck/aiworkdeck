// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

/** LocalModeAccessFilter and LocalModeLoopbackGuard restrict this profile to loopback. */
@RestController
@ConditionalOnProperty(name = "security.local-mode", havingValue = "true")
public class DesktopHealthController {
    private final DataSource dataSource;
    private final ApplicationAvailability availability;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.localcore.LocalCoreBootstrap localCore;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.localcore.LocalCoreApplication localApplication;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.LocalRootWatchService localRootWatchService;

    public DesktopHealthController(DataSource dataSource, ApplicationAvailability availability) {
        this.dataSource = dataSource;
        this.availability = availability;
    }

    /** Full backend path for the startup probe. The early core implements its own narrower readiness. */
    @GetMapping("/api/desktop/startup-health")
    public ResponseEntity<Map<String, Object>> startupHealth() {
        ResponseEntity<Map<String, String>> health = health();
        if (!health.getStatusCode().is2xxSuccessful()) return ResponseEntity.status(health.getStatusCode()).body(Map.of("status", "DOWN"));
        var body = new java.util.HashMap<String, Object>(health.getBody());
        body.put("phase", "full");
        body.put("coreContentProtocol", localApplication == null ? 0 : localApplication.contentProtocolVersion());
        return ResponseEntity.ok(body);
    }

    /** Restarting for an update stops this process, so the desktop asks first. No database: it must answer while one is busy. */
    @GetMapping("/api/desktop/file-work")
    public Map<String, Boolean> fileWork() {
        // In this order: a request asks for its registration before it stops counting.
        return Map.of("running", FileWork.isRunning()
                || (localRootWatchService != null && localRootWatchService.isRegistering()));
    }

    /** Remote servers this backend found under maintenance (dev-board#3198): {@code {maintenance: {until} | null}}. */
    @GetMapping("/api/desktop/maintenance")
    public Map<String, Object> maintenance() {
        var body = new java.util.HashMap<String, Object>();
        body.put("maintenance", com.checkba.service.ServerMaintenance.current());
        return body;
    }

    @GetMapping("/api/desktop/health")
    public ResponseEntity<Map<String, String>> health() {
        // A listening server/database can precede repository validation, runners and ready listeners.
        if (availability.getReadinessState() != ReadinessState.ACCEPTING_TRAFFIC || (localCore != null && !localCore.isFullReady())) {
            return ResponseEntity.status(503).body(Map.of("status", "DOWN"));
        }
        // Desktop Hikari acquisition is bounded to 2s; no business transactions or project locks.
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(1);
            try (ResultSet result = statement.executeQuery("SELECT 1")) {
                if (result.next() && result.getInt(1) == 1) {
                    return ResponseEntity.ok(Map.of("status", "UP", "build",
                            System.getenv().getOrDefault("AWD_BACKEND_BUILD", "")));
                }
            }
        } catch (SQLException ignored) {
            // Do not expose JDBC URLs or credentials through a diagnostic response.
        }
        return ResponseEntity.status(503).body(Map.of("status", "DOWN"));
    }
}
