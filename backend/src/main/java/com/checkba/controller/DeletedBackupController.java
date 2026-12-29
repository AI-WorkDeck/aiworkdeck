// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.repository.UserRepository;
import com.checkba.service.AdminAccessService;
import com.checkba.service.LangText;
import com.checkba.service.mobile.MobileBackupService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.function.Supplier;

/** 管理员按账号取回桌面端删掉、仍在 30 天保留期内的云端备份（dev-board#3025）。步骤见 deploy/cloud/README.md；不返回文件名和内容。 */
@Slf4j
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/admin/deleted-backups")
@ConditionalOnProperty(name = "security.awdk-login-enabled", havingValue = "true")
public class DeletedBackupController {

    private final MobileBackupService backups;
    private final UserRepository users;
    private final AdminAccessService adminAccess;

    /** deviceId / projectKey 留空表示该账号的全部。 */
    public record RestoreRequest(Long userId, String deviceId, String projectKey) {}

    @GetMapping
    public ResponseEntity<?> list(@RequestHeader(value = "X-Session-Id", required = false) String sessionId,
                                  @RequestParam Long userId) {
        return asAdmin(sessionId, () -> backups.heldDeletions(userId));
    }

    @PostMapping("/restore")
    public ResponseEntity<?> restore(@RequestHeader(value = "X-Session-Id", required = false) String sessionId,
                                     @RequestBody RestoreRequest request) {
        return asAdmin(sessionId, () -> {
            if (request.userId() == null) throw new IllegalArgumentException(LangText.of("缺少账号编号", "Missing user id"));
            Map<String, Object> result = backups.restoreDeleted(request.userId(), request.deviceId(), request.projectKey());
            log.info("[audit] deleted cloud backups restored by support: adminId={}, userId={}, deviceId={}, projectKey={}, files={}, missing={}",
                    AuthController.getUserIdFromSession(sessionId), request.userId(), request.deviceId(), request.projectKey(),
                    result.get("restoredFiles"), result.get("missingFiles"));
            return result;
        });
    }

    private ResponseEntity<?> asAdmin(String sessionId, Supplier<Object> action) {
        Long adminId = AuthController.getUserIdFromSession(sessionId);
        if (adminId == null || users.findById(adminId).filter(adminAccess::isAdmin).isEmpty()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("code", 1,
                    "message", LangText.of("需要管理员权限", "Admin access required")));
        }
        return ResponseEntity.ok(Map.of("code", 0, "message", "OK", "data", action.get()));
    }
}
