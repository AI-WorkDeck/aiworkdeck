// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.plugin.api.HostQuotaException;
import com.checkba.service.ai.extraction.ExtractionRunService;
import com.checkba.service.plugin.PluginBridgeException;
import com.checkba.service.plugin.PluginHostFactory;
import com.checkba.service.plugin.PluginProjectGate;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 服务端抽取运行 REST（dev-board#2506，桥 extract.* 与 ai.status，PLUGIN_SPEC §8.4）。只有宿主 PluginPane 调它。
 *
 * <p>闸序：登录会话 → 插件存在/启用/未封禁 → manifest 声明 file_read 与 ai（服务端是权威）→ 项目权限
 * （发起/确认/停止/继续要写权限，看状态与结果要读权限）→ 不是客户 → 服务里逐个文件校验与上限。
 * 业务错误回 200 {@code {code:1, reason:<桥错误码>, message}}。
 */
@RestController
public class ExtractionController {

    private static final String BASE = "/api/plugins/{pluginId}/projects/{projectId}/extract";

    private final ExtractionRunService service;
    private final PluginProjectGate gate;
    private final PluginHostFactory hostFactory;

    public ExtractionController(ExtractionRunService service, PluginProjectGate gate, PluginHostFactory hostFactory) {
        this.service = service;
        this.gate = gate;
        this.hostFactory = hostFactory;
    }

    @PostMapping(BASE + "/runs")
    public ResponseEntity<Map<String, Object>> start(@PathVariable String pluginId, @PathVariable Long projectId,
                                                     @RequestBody(required = false) Map<String, Object> body,
                                                     @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handle(sessionId, pluginId, projectId, true, false, userId -> service.start(pluginId, projectId, userId, body));
    }

    @GetMapping(BASE + "/runs/{runId}")
    public ResponseEntity<Map<String, Object>> status(@PathVariable String pluginId, @PathVariable Long projectId,
                                                      @PathVariable String runId,
                                                      @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handle(sessionId, pluginId, projectId, false, false, userId -> service.status(pluginId, projectId, runId));
    }

    @GetMapping(BASE + "/tables/{tableId}/active-run")
    public ResponseEntity<Map<String, Object>> activeRun(@PathVariable String pluginId, @PathVariable Long projectId,
                                                         @PathVariable String tableId,
                                                         @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handle(sessionId, pluginId, projectId, false, false, userId -> service.activeRun(pluginId, projectId, tableId));
    }

    @GetMapping(BASE + "/tables/{tableId}/cells")
    public ResponseEntity<Map<String, Object>> cells(@PathVariable String pluginId, @PathVariable Long projectId,
                                                     @PathVariable String tableId,
                                                     @RequestParam(value = "sinceSeq", required = false) Long sinceSeq,
                                                     @RequestParam(value = "limit", required = false) Integer limit,
                                                     @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handle(sessionId, pluginId, projectId, false, false,
                userId -> service.results(pluginId, projectId, tableId, sinceSeq, limit));
    }

    @PostMapping(BASE + "/runs/{runId}/confirm")
    public ResponseEntity<Map<String, Object>> confirm(@PathVariable String pluginId, @PathVariable Long projectId,
                                                       @PathVariable String runId,
                                                       @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handle(sessionId, pluginId, projectId, true, false, userId -> {
            service.confirm(pluginId, projectId, userId, runId);
            return Map.of();
        });
    }

    @PostMapping(BASE + "/runs/{runId}/cancel")
    public ResponseEntity<Map<String, Object>> cancel(@PathVariable String pluginId, @PathVariable Long projectId,
                                                      @PathVariable String runId,
                                                      @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handle(sessionId, pluginId, projectId, true, false, userId -> {
            service.cancel(pluginId, projectId, runId);
            return Map.of();
        });
    }

    @PostMapping(BASE + "/runs/{runId}/resume")
    public ResponseEntity<Map<String, Object>> resume(@PathVariable String pluginId, @PathVariable Long projectId,
                                                      @PathVariable String runId,
                                                      @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handle(sessionId, pluginId, projectId, true, false, userId -> {
            service.resume(pluginId, projectId, userId, runId);
            return Map.of();
        });
    }

    /** extract.estimate（film round 2 #5）：开跑前的预估。闸门同 extract.start（写权限、file_read + ai），读文件计 docs.* 配额。 */
    @PostMapping(BASE + "/estimate")
    public ResponseEntity<Map<String, Object>> estimate(@PathVariable String pluginId, @PathVariable Long projectId,
                                                        @RequestBody(required = false) Map<String, Object> body,
                                                        @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handle(sessionId, pluginId, projectId, true, true, userId -> service.estimate(pluginId, projectId, userId, body));
    }

    /** extract.passage：只读，配额同 docs.*。 */
    @PostMapping(BASE + "/passage")
    public ResponseEntity<Map<String, Object>> passage(@PathVariable String pluginId, @PathVariable Long projectId,
                                                       @RequestBody(required = false) Map<String, Object> body,
                                                       @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handle(sessionId, pluginId, projectId, false, true, userId -> service.passage(pluginId, projectId, body));
    }

    /** extract.parseDrl（dev-board#2556）：从尽调清单解析建议列。闸门同 extract.start（写权限、file_read + ai），计入 docs.* 配额。 */
    @PostMapping(BASE + "/parse-drl")
    public ResponseEntity<Map<String, Object>> parseDrl(@PathVariable String pluginId, @PathVariable Long projectId,
                                                        @RequestBody(required = false) Map<String, Object> body,
                                                        @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return handle(sessionId, pluginId, projectId, true, true, userId -> service.parseDrl(pluginId, projectId, userId, body));
    }

    /** ai.status：不需要项目；只查插件启用与 ai 权限。 */
    @GetMapping("/api/plugins/{pluginId}/ai/status")
    public ResponseEntity<Map<String, Object>> aiStatus(@PathVariable String pluginId,
                                                        @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) return PluginDocController.unauthorized();
        try {
            gate.requirePlugin(pluginId, "ai");
            return PluginDocController.ok(service.aiStatus(userId));
        } catch (PluginBridgeException e) {
            return PluginDocController.error(e.code(), e.getMessage());
        }
    }

    interface Body {
        Map<String, Object> apply(Long userId);
    }

    private ResponseEntity<Map<String, Object>> handle(String sessionId, String pluginId, Long projectId, boolean write,
                                                       boolean docQuota, Body body) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) return PluginDocController.unauthorized();
        try {
            gate.require(pluginId, projectId, userId, write, "file_read", "ai");
            if (docQuota) hostFactory.acquireDocQuota(pluginId, userId);
            return PluginDocController.ok(body.apply(userId));
        } catch (HostQuotaException e) {
            return PluginDocController.error("quota_exceeded", e.getMessage());
        } catch (PluginBridgeException e) {
            return PluginDocController.error(e.code(), e.getMessage());
        }
    }
}
