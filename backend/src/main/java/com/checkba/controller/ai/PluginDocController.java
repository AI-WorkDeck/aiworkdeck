// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.plugin.api.HostQuotaException;
import com.checkba.service.LangText;
import com.checkba.service.plugin.PluginBridgeException;
import com.checkba.service.plugin.PluginDocService;
import com.checkba.service.plugin.PluginHostFactory;
import com.checkba.service.plugin.PluginProjectGate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 插件文档库 REST（dev-board#2506，桥 docs.*，PLUGIN_SPEC §8.4）。只有宿主的 PluginPane 调它：
 * pluginId 与 projectId 由宿主按当前面板拼进路径。
 *
 * <p>闸序：登录会话 → 插件存在/启用/未封禁 → 项目读（list/get）或写（create/patch/rename/delete）→ 不是客户 →
 * 每 (插件, 用户) 300 次/分钟 → 服务里的配额。业务错误回 200 {@code {code:1, reason:<桥错误码>, message}}。
 */
@RestController
@RequestMapping("/api/plugins/{pluginId}/projects/{projectId}/docs")
public class PluginDocController {

    private final PluginDocService service;
    private final PluginProjectGate gate;
    private final PluginHostFactory hostFactory;

    public PluginDocController(PluginDocService service, PluginProjectGate gate, PluginHostFactory hostFactory) {
        this.service = service;
        this.gate = gate;
        this.hostFactory = hostFactory;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> list(@PathVariable String pluginId, @PathVariable Long projectId,
                                                    @RequestParam(value = "kind", required = false) String kind,
                                                    @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handle(sessionId, pluginId, projectId, false, userId -> Map.of("docs", service.list(pluginId, projectId, kind)));
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@PathVariable String pluginId, @PathVariable Long projectId,
                                                      @RequestBody(required = false) Map<String, Object> body,
                                                      @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Map<String, Object> b = body == null ? Map.of() : body;
        return handle(sessionId, pluginId, projectId, true,
                userId -> Map.of("doc", service.create(pluginId, projectId, userId, b.get("name"), b.get("kind"))));
    }

    @PostMapping("/{docId}/get")
    public ResponseEntity<Map<String, Object>> get(@PathVariable String pluginId, @PathVariable Long projectId,
                                                   @PathVariable String docId,
                                                   @RequestBody(required = false) Map<String, Object> body,
                                                   @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Map<String, Object> b = body == null ? Map.of() : body;
        return handle(sessionId, pluginId, projectId, false,
                userId -> service.get(pluginId, projectId, docId, b.get("prefix"), b.get("keys"), b.get("after"), b.get("limit")));
    }

    @PostMapping("/{docId}/patch")
    public ResponseEntity<Map<String, Object>> patch(@PathVariable String pluginId, @PathVariable Long projectId,
                                                     @PathVariable String docId,
                                                     @RequestBody(required = false) Map<String, Object> body,
                                                     @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Map<String, Object> b = body == null ? Map.of() : body;
        return handle(sessionId, pluginId, projectId, true,
                userId -> service.patch(pluginId, projectId, userId, docId, b.get("set"), b.get("remove"), b.get("ifVersions")));
    }

    @PostMapping("/{docId}/rename")
    public ResponseEntity<Map<String, Object>> rename(@PathVariable String pluginId, @PathVariable Long projectId,
                                                      @PathVariable String docId,
                                                      @RequestBody(required = false) Map<String, Object> body,
                                                      @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Map<String, Object> b = body == null ? Map.of() : body;
        return handle(sessionId, pluginId, projectId, true, userId -> {
            service.rename(pluginId, projectId, userId, docId, b.get("name"));
            return Map.of();
        });
    }

    @DeleteMapping("/{docId}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable String pluginId, @PathVariable Long projectId,
                                                      @PathVariable String docId,
                                                      @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handle(sessionId, pluginId, projectId, true, userId -> {
            service.delete(pluginId, projectId, docId, userId);
            return Map.of();
        });
    }

    interface Body {
        Map<String, Object> apply(Long userId);
    }

    private ResponseEntity<Map<String, Object>> handle(String sessionId, String pluginId, Long projectId, boolean write, Body body) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) return unauthorized();
        try {
            gate.require(pluginId, projectId, userId, write);
            hostFactory.acquireDocQuota(pluginId, userId);
            return ok(body.apply(userId));
        } catch (HostQuotaException e) {
            return error("quota_exceeded", e.getMessage());
        } catch (PluginBridgeException e) {
            return error(e.code(), e.getMessage());
        }
    }

    static ResponseEntity<Map<String, Object>> unauthorized() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(Map.of("code", 4010, "message", LangText.of("请先登录", "Please sign in first")));
    }

    static ResponseEntity<Map<String, Object>> ok(Object data) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", 0);
        m.put("data", data);
        return ResponseEntity.ok(m);
    }

    static ResponseEntity<Map<String, Object>> error(String reason, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", 1);
        m.put("reason", reason);
        m.put("message", message == null ? "" : message);
        return ResponseEntity.ok(m);
    }
}
