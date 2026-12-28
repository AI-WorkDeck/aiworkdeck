// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import com.checkba.controller.AuthController;
import com.checkba.exception.UnauthorizedException;
import com.checkba.service.LangText;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** The "version history uses" line in Settings (dev-board#2792). Local desktop only, like the storage location. */
@RestController
public class VersionUsageController {

    private final VersionUsageService usage;
    private final boolean localMode;

    public VersionUsageController(VersionUsageService usage,
                                  @Value("${security.local-mode:false}") boolean localMode) {
        this.usage = usage;
        this.localMode = localMode;
    }

    @GetMapping("/api/storage/version-usage")
    public Map<String, Object> usage(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            @RequestParam(defaultValue = "false") boolean refresh) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) throw new UnauthorizedException(LangText.of("请先登录", "Please sign in first"));
        if (!localMode) {
            throw new IllegalArgumentException(LangText.of("该功能仅在本机单机版可用",
                    "This feature is only available in the local desktop edition"));
        }
        return Map.of("code", 0, "data", usage.usage(userId, refresh));
    }
}
