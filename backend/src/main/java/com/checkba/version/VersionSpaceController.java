// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import com.checkba.controller.AuthController;
import com.checkba.exception.UnauthorizedException;
import com.checkba.service.LangText;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** "Free Up Space" in Settings (dev-board#2792). Local desktop only, and only the signed-in user's own projects. */
@RestController
@RequestMapping("/api/storage/version-space")
public class VersionSpaceController {

    private static final String SESSION = "X-Session-Id";

    private final VersionSpaceService space;
    private final boolean localMode;

    public VersionSpaceController(VersionSpaceService space, @Value("${security.local-mode:false}") boolean localMode) {
        this.space = space;
        this.localMode = localMode;
    }

    @GetMapping
    public Map<String, Object> status(@RequestHeader(value = SESSION, required = false) String sessionId) {
        return ok(space.status(user(sessionId)));
    }

    @PostMapping("/check")
    public Map<String, Object> check(@RequestHeader(value = SESSION, required = false) String sessionId) {
        return ok(space.check(user(sessionId)));
    }

    @PostMapping("/release")
    public Map<String, Object> release(@RequestHeader(value = SESSION, required = false) String sessionId) {
        return ok(space.release(user(sessionId)));
    }

    @PostMapping("/stop")
    public Map<String, Object> stop(@RequestHeader(value = SESSION, required = false) String sessionId) {
        return ok(space.stop(user(sessionId)));
    }

    private static Map<String, Object> ok(Object data) { return Map.of("code", 0, "data", data); }

    private long user(String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) throw new UnauthorizedException(LangText.of("请先登录", "Please sign in first"));
        if (!localMode) {
            throw new IllegalArgumentException(LangText.of("该功能仅在本机单机版可用",
                    "This feature is only available in the local desktop edition"));
        }
        return userId;
    }
}
