// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.exception.UnauthorizedException;
import com.checkba.service.mobile.RemoteDeviceService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 设置 → 远程访问（dev-board#1918）：开关、保持电脑唤醒、允许新设备、撤销。只在电脑本机注册；
 * 路径刻意不在 /api/mobile/ 下：那里连设备令牌（awdt_）都能到，允许设备的事只能由坐在电脑前的人做。
 */
@RestController
@RequestMapping("/api/remote-access")
@ConditionalOnProperty(name = "security.local-mode", havingValue = "true")
public class RemoteAccessController {

    private final RemoteDeviceService service;

    public RemoteAccessController(RemoteDeviceService service) {
        this.service = service;
    }

    @GetMapping
    public Map<String, Object> view(@RequestHeader(value = "X-Session-Id", required = false) String session) {
        requireUser(session);
        return reply();
    }

    @PutMapping
    public Map<String, Object> setEnabled(@RequestBody Map<String, Object> body,
                                          @RequestHeader(value = "X-Session-Id", required = false) String session) {
        requireUser(session);
        service.setEnabled(flag(body, "enabled"));
        return reply();
    }

    @PutMapping("/keep-awake")
    public Map<String, Object> setKeepAwake(@RequestBody Map<String, Object> body,
                                            @RequestHeader(value = "X-Session-Id", required = false) String session) {
        requireUser(session);
        service.setKeepAwake(body.get("mode") instanceof String mode ? mode : null);
        return reply();
    }

    @PostMapping("/adding")
    public Map<String, Object> startAdding(@RequestHeader(value = "X-Session-Id", required = false) String session) {
        requireUser(session);
        service.startAdding();
        return reply();
    }

    @PostMapping("/pending/{id}")
    public Map<String, Object> decide(@PathVariable("id") String id, @RequestBody Map<String, Object> body,
                                      @RequestHeader(value = "X-Session-Id", required = false) String session) {
        requireUser(session);
        service.decide(id, flag(body, "allow"));
        return reply();
    }

    @DeleteMapping("/devices/{id}")
    public Map<String, Object> revoke(@PathVariable("id") String id,
                                      @RequestHeader(value = "X-Session-Id", required = false) String session) {
        requireUser(session);
        service.revoke(id);
        return reply();
    }

    private Map<String, Object> reply() {
        return Map.of("code", 0, "data", service.view());
    }

    private static boolean flag(Map<String, Object> body, String name) {
        if (body.get(name) instanceof Boolean b) return b;
        throw new IllegalArgumentException("Missing " + name);
    }

    private static void requireUser(String session) {
        if (AuthController.getUserIdFromSession(session) == null) throw new UnauthorizedException("请先登录");
    }
}
