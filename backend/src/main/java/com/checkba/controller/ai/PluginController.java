// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.util.LogSafe;
import com.checkba.controller.AuthController;
import com.checkba.repository.UserRepository;
import com.checkba.service.AdminAccessService;
import com.checkba.service.LangText;
import com.checkba.service.ai.PluginService;
import com.checkba.service.ai.PluginContributionService;
import com.checkba.service.ai.ToolRegistry;
import com.checkba.service.ai.tools.ToolContext;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 插件广场接口（manifest 规范 v1 见 docs/PLUGIN_SPEC.md）：
 * - GET  /list          插件列表（含工具清单、权限声明、启用状态），登录即可查看
 * - POST /{id}/enable   启用插件（仅 admin）
 * - POST /{id}/disable  禁用插件（仅 admin）
 * - POST /rescan        重新扫描 plugins/ 目录（仅 admin）
 * - GET  /market/list          在线插件广场列表，登录即可查看
 * - POST /market/install {id}  验签安装（仅 admin，装后默认禁用待确认）
 * - POST /market/uninstall{id} 卸载（仅 admin）
 * - POST /market/sync-revoked  手动同步平台封禁列表（仅 admin）
 *
 * 在线安装的安全模型见 docs/PLUGIN_DISTRIBUTION.md。
 */
@RestController
@RequestMapping("/api/plugins")
@RequiredArgsConstructor
public class PluginController {

    private final PluginService pluginService;
    private final com.checkba.service.ai.PluginMarketService pluginMarketService;
    private final com.checkba.service.ai.PluginRevocationService revocationService;
    private final UserRepository userRepository;
    private final AdminAccessService adminAccessService;
    private final com.checkba.service.telemetry.TelemetryService telemetryService;
    private final ToolRegistry toolRegistry;
    private final com.checkba.service.ProjectMemberService projectMemberService;
    /** 声明式贡献点（规范 v2.9 P4）：模板/画像/设置 */
    private final com.checkba.service.ai.PluginContributionService contributionService;
    // 以下四个只服务 aiComplete（规范 v2.7 P2 桥 ai.request 的服务端落点）
    private final com.checkba.service.plugin.PluginHostFactory pluginHostFactory;
    private final com.checkba.service.ai.ChatModelFactory chatModelFactory;
    private final com.checkba.service.ai.TokenUsageService tokenUsageService;

    @lombok.Data
    public static class PluginView {
        private String id;
        private String name;
        private String version;
        private String description;
        private String icon;
        private String author;
        private String homepage;
        private String frontendEntry;
        private List<String> permissions;
        private List<PluginService.PluginToolInfo> tools;
        private int toolCount;
        private boolean enabled;
        /** 上手引导（manifest.guide，规范 v2.5）；null 时前端按描述/工具清单兜底 */
        private PluginService.PluginGuide guide;
        /** 被平台封禁时的原因；非空表示该插件已下架，界面应标红并禁止启用 */
        private String revokedReason;
        /** manifest.minHostVersion（规范 v2.7 P0）；null = 不限 */
        private String minHostVersion;
        /** 宿主版本低于 minHostVersion 时的原因文案；非空表示插件不生效，界面应提示升级客户端 */
        private String incompatibleReason;
        /** 是否本机 dev 免签直装（.awd-dev 标记）；实验 API（x- 前缀桥方法）只对它开放 */
        private boolean devInstalled;
        /** Host-observed install source: local, bundled, or signature-verified market. */
        private String installationSource;
        /** manifest.contributes（规范 v2.8 起）：广场展示与审查用，null = 无贡献内容 */
        private PluginService.Contributes contributes;
        /**
         * 权限升高、待用户批准的工具变更（见 PluginToolApprovals）：每条 {name, label, reasons, before, after}，
         * before/after 只含 access/confirm/mcp。批准前这些工具对 Agent、面板直调与对外 MCP 都不可用。
         */
        private List<Map<String, Object>> pendingToolChanges;
        /** 批准时原样带回的当前定义摘要；查看期间插件又变了，批准会被拒绝 */
        private String toolApprovalToken;
    }

    /** 同 /api/skills/list：没登录的人看不到这台服务器装了什么、工具的批准凭据是什么。桌面端不受影响。 */
    @GetMapping("/list")
    public List<PluginView> list(@RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (com.checkba.controller.AuthController.getUserIdFromSession(sessionId) == null) {
            throw new com.checkba.exception.UnauthorizedException("请先登录"); // 200 + code 4010
        }
        return listPlugins();
    }

    public List<PluginView> listPlugins() {
        return pluginService.getPlugins().stream().map(this::toView).toList();
    }

    @PostMapping("/{id}/enable")
    public ResponseEntity<Map<String, Object>> enablePlugin(
            @PathVariable("id") String pluginId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return setEnabled(pluginId, true, sessionId);
    }

    @PostMapping("/{id}/disable")
    public ResponseEntity<Map<String, Object>> disablePlugin(
            @PathVariable("id") String pluginId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return setEnabled(pluginId, false, sessionId);
    }

    /**
     * 批准插件当前的工具定义（权限升高的工具在此之前对 Agent 不可用）。仅管理员；
     * body {token} 必须等于列表里的 toolApprovalToken，插件在用户查看期间又变了就拒绝。
     */
    @PostMapping("/{id}/tool-approval")
    public ResponseEntity<Map<String, Object>> approveToolChanges(
            @PathVariable("id") String pluginId,
            @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, String> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (!isAdmin(sessionId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(LangText.of("仅管理员可操作", "Administrator permission required")));
        }
        String token = body == null ? null : body.get("token");
        if (token == null || token.isBlank()) {
            return ResponseEntity.badRequest().body(error(LangText.of("缺少批准凭据", "Approval token is required")));
        }
        try {
            pluginService.approveToolChanges(pluginId, token);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(error(LangText.of("插件不存在: ", "Plugin not found: ") + pluginId));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(error(e.getMessage()));
        }
        telemetryService.record("plugin.lifecycle", Map.of("pluginId", pluginId, "op", "approve-tools"));
        return ResponseEntity.ok(ok());
    }

    @PostMapping("/rescan")
    public ResponseEntity<Map<String, Object>> rescan(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (!isAdmin(sessionId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(LangText.of("仅管理员可操作", "Administrator permission required")));
        }
        pluginService.rescan();
        Map<String, Object> result = ok();
        result.put("pluginCount", pluginService.getPlugins().size());
        result.put("toolCount", pluginService.getPluginTools().size());
        return ResponseEntity.ok(result);
    }

    /**
     * 在线广场列表；注册表不可达返回 {code:1, message}，不影响本地插件区块。
     *
     * 要求登录：响应里带 purchased / accountConnected，属账户隐私，团队服务器部署下不能匿名可读
     * （与 EntitlementController 同口径）。
     */
    @GetMapping("/market/list")
    public ResponseEntity<Map<String, Object>> listMarket(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (AuthController.getUserIdFromSession(sessionId) == null) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(LangText.of("未登录", "Not signed in")));
        }
        try {
            Map<String, Object> result = ok();
            result.put("plugins", pluginMarketService.listMarket());
            // 付费项按钮形态取决于账户是否已连接（未连接显示「需连接账户」），随列表一起给
            result.put("accountConnected", pluginMarketService.accountConnected());
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            return ResponseEntity.ok(error(e.getMessage()));
        }
    }

    /** 验签安装；成功后插件处于禁用状态，需用户在广场确认启用 */
    @PostMapping("/market/install")
    public ResponseEntity<Map<String, Object>> installMarketPlugin(
            @org.springframework.web.bind.annotation.RequestBody Map<String, String> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (!isAdmin(sessionId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(LangText.of("仅管理员可操作", "Administrator permission required")));
        }
        try {
            String id = pluginMarketService.install(body == null ? null : body.get("id"));
            telemetryService.record("plugin.lifecycle", Map.of("pluginId", id, "op", "install"));
            Map<String, Object> result = ok();
            result.put("id", id);
            result.put("pendingEnable", true);
            return ResponseEntity.ok(result);
        } catch (com.checkba.service.account.AccountException e) {
            // 付费项未连账户：交全局处理器回 4011，前端就地弹登录层（登录后置，dev-board#1046）
            throw e;
        } catch (Exception e) {
            return ResponseEntity.ok(error(e.getMessage()));
        }
    }

    @PostMapping("/market/uninstall")
    public ResponseEntity<Map<String, Object>> uninstallMarketPlugin(
            @org.springframework.web.bind.annotation.RequestBody Map<String, String> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (!isAdmin(sessionId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(LangText.of("仅管理员可操作", "Administrator permission required")));
        }
        try {
            String id = body == null ? null : body.get("id");
            pluginMarketService.uninstall(id);
            if (id != null) {
                telemetryService.record("plugin.lifecycle", Map.of("pluginId", id, "op", "uninstall"));
            }
            return ResponseEntity.ok(ok());
        } catch (Exception e) {
            return ResponseEntity.ok(error(e.getMessage()));
        }
    }

    /** 手动同步平台封禁列表（自动同步为启动时 + 每 24 小时） */
    @PostMapping("/market/sync-revoked")
    public ResponseEntity<Map<String, Object>> syncRevoked(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (!isAdmin(sessionId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(LangText.of("仅管理员可操作", "Administrator permission required")));
        }
        Map<String, Object> result = ok();
        result.put("disabled", revocationService.sync());
        return ResponseEntity.ok(result);
    }

    private ResponseEntity<Map<String, Object>> setEnabled(String pluginId, boolean enabled, String sessionId) {
        if (!isAdmin(sessionId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(LangText.of("仅管理员可操作", "Administrator permission required")));
        }
        try {
            pluginService.setEnabled(pluginId, enabled);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(error(LangText.of("插件不存在: ", "Plugin not found: ") + pluginId));
        } catch (IllegalStateException e) {
            // 被平台封禁的插件不允许重新启用
            return ResponseEntity.ok(error(e.getMessage()));
        }
        telemetryService.record("plugin.lifecycle",
                Map.of("pluginId", pluginId, "op", enabled ? "enable" : "disable"));
        return ResponseEntity.ok(ok());
    }

    /**
     * Web 面板直调本插件工具（规范 v2.5）：绕过模型，不绕过任何安全闸——
     * 登录会话 + 项目写权限 + 工具必须是该插件 manifest 声明的；
     * 之后走与 AI 链路同一个 {@link com.checkba.service.ai.ToolRegistry#execute}，
     * manifest 权限校验、宿主 SPI 配额、projectId/userId 以服务端为准的规则全部照旧。
     * 请求体：{"projectId": 123, "args": {...}}；args 里与 ToolContext 同名的参数会被服务端值覆盖。
     */
    @PostMapping("/{id}/tools/{tool}")
    public ResponseEntity<Map<String, Object>> invokeTool(
            @PathVariable("id") String pluginId,
            @PathVariable("tool") String toolName,
            @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(error(LangText.of("请先登录", "Please sign in first")));
        }
        PluginService.PluginMetadata meta = pluginService.getPlugin(pluginId);
        if (meta == null || !pluginService.isEnabled(pluginId) || pluginService.revokedReason(pluginId) != null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(error(LangText.of("插件不存在或未启用: ", "Plugin not found or disabled: ") + pluginId));
        }
        boolean declared = meta.getTools() != null && meta.getTools().stream()
                .anyMatch(t -> toolName.equals(t.getName()));
        if (!declared) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(error(LangText.of("该插件未声明此工具: ", "Tool not declared by this plugin: ") + toolName));
        }
        Object pidRaw = body == null ? null : body.get("projectId");
        Long projectId = pidRaw instanceof Number n ? n.longValue() : null;
        if (projectId == null || !projectMemberService.hasWritePermission(projectId, userId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(LangText.of("无权限访问该项目", "No access to this project")));
        }
        Object args = body.get("args");
        String argsJson;
        try {
            argsJson = args == null ? "{}" : new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(args);
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(error(LangText.of("args 不是合法 JSON 对象", "args is not a valid JSON object")));
        }
        ToolRegistry.ToolResult result = toolRegistry.execute(toolName,
                argsJson, new ToolContext(projectId, null, userId, null), "plugin-ui");
        Map<String, Object> out = new HashMap<>();
        out.put("code", result.found() ? 0 : 1);
        out.put("output", "tencent_meeting_action".equals(toolName) && args instanceof Map<?, ?> m && "status".equals(m.get("action"))
                && !isAdmin(sessionId) ? askAdministratorToSignIn(result.output()) : result.output());
        return ResponseEntity.ok(out);
    }

    /**
     * 腾讯会议账号整台机器共用，登录要管理员。面板只在「连接不可用」时显示后端给的话、并把登录按钮置灰，
     * 所以没有人登录时对普通账号这样回；已登录的原样返回。面板自己能识别管理员后删掉这一段。
     */
    static String askAdministratorToSignIn(String output) {
        try {
            cn.hutool.json.JSONObject json = cn.hutool.json.JSONUtil.parseObj(output);
            cn.hutool.json.JSONObject data = json.getJSONObject("data");
            if (data == null || data.getBool("loggedIn", false) || !data.getBool("cliAvailable", false)) return output;
            data.set("cliAvailable", false).set("loginPending", false).set("message", LangText.of(
                    "腾讯会议还没有登录。只有管理员可以登录，请联系管理员。",
                    "Tencent Meeting is not signed in. Only an administrator can sign in; contact an administrator."));
            return json.toString();
        } catch (RuntimeException notJson) {
            return output;
        }
    }

    /** ai.request 的 prompt+system 合计上限（字符）：面板内一次性辅助推理，不是对话通道 */
    static final int AI_REQUEST_MAX_CHARS = 16000;

    /**
     * Web 插件桥 ai.request 的服务端落点（规范 v2.7 P2）：插件经平台 Credits 通道调辅助模型，
     * 免带 Key——计费/配额/审计全在宿主。安全闸自上而下对齐 invokeTool：
     * 登录会话 → 插件启用未封禁 → manifest 声明 {@code ai} 权限（服务端是权威）→ 项目写权限（带了 projectId 才查；
     * 全局视图不带，按用户记账、不归项目，dev-board#2069）
     * → 长度上限 → 每插件 10 次/分钟频控 → PlatformAiUserScope 里调辅助模型并记账。
     * 响应恒 200：{@code {code:0, text, modelId}} 或 {@code {code:1, error}}。
     */
    @PostMapping("/{id}/ai/complete")
    public ResponseEntity<Map<String, Object>> aiComplete(
            @PathVariable("id") String pluginId,
            @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(error(LangText.of("请先登录", "Please sign in first")));
        }
        PluginService.PluginMetadata meta = pluginService.getPlugin(pluginId);
        if (meta == null || !pluginService.isEnabled(pluginId) || pluginService.revokedReason(pluginId) != null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(error(LangText.of("插件不存在或未启用: ", "Plugin not found or disabled: ") + pluginId));
        }
        if (meta.getPermissions() == null || !meta.getPermissions().contains("ai")) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(error(LangText.of("插件未声明 ai 权限", "Plugin does not declare the 'ai' permission")));
        }
        // A global view (e.g. AI Firm's firm desk) has no project (dev-board#2069): the call is then billed to the
        // user with no project attribution. Any projectId that is sent must be one the user can write.
        Object pidRaw = body == null ? null : body.get("projectId");
        boolean scoped = pidRaw != null && !"".equals(pidRaw);
        Long projectId = !scoped ? null : pidRaw instanceof Number n ? Long.valueOf(n.longValue())
                : pidRaw instanceof String s && s.matches("\\d{1,18}") ? Long.valueOf(s) : null;
        if (scoped && (projectId == null || !projectMemberService.hasWritePermission(projectId, userId))) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(LangText.of("无权限访问该项目", "No access to this project")));
        }
        if (body == null) {
            return ResponseEntity.ok(errorCoded("invalid_params", LangText.of("prompt 不能为空", "prompt is required")));
        }
        String prompt = body.get("prompt") instanceof String s ? s : null;
        String system = body.get("system") instanceof String s ? s : null;
        String purpose = body.get("purpose") instanceof String s ? s : "";
        if (prompt == null || prompt.isBlank()) {
            return ResponseEntity.ok(errorCoded("invalid_params", LangText.of("prompt 不能为空", "prompt is required")));
        }
        int total = prompt.length() + (system == null ? 0 : system.length());
        if (total > AI_REQUEST_MAX_CHARS) {
            return ResponseEntity.ok(errorCoded("quota_exceeded",
                    LangText.of("prompt+system 超过 " + AI_REQUEST_MAX_CHARS + " 字符上限",
                            "prompt+system exceeds the " + AI_REQUEST_MAX_CHARS + " character limit")));
        }
        try {
            pluginHostFactory.acquireAiQuota(pluginId);
        } catch (com.checkba.plugin.api.HostQuotaException e) {
            return ResponseEntity.ok(errorCoded("quota_exceeded", e.getMessage()));
        }
        try {
            dev.langchain4j.model.chat.ChatLanguageModel model =
                    com.checkba.service.ai.PlatformAiUserScope.call(userId, () -> chatModelFactory.getAuxChatModel());
            String modelId = chatModelFactory.modelIdOf(model);
            java.util.List<dev.langchain4j.data.message.ChatMessage> messages = new java.util.ArrayList<>();
            if (system != null && !system.isBlank()) {
                messages.add(dev.langchain4j.data.message.SystemMessage.from(system));
            }
            messages.add(dev.langchain4j.data.message.UserMessage.from(prompt));
            dev.langchain4j.model.output.Response<dev.langchain4j.data.message.AiMessage> r =
                    com.checkba.service.ai.PlatformAiUserScope.call(userId,
                            () -> model.generate(messages));
            try {
                if (r.tokenUsage() != null) {
                    tokenUsageService.recordUsage(projectId, userId, modelId, r.tokenUsage(), null);
                }
            } catch (Exception e) {
                org.slf4j.LoggerFactory.getLogger(PluginController.class)
                        .warn("plugin {} ai.request usage record failed: {}", pluginId, LogSafe.why(e));
            }
            org.slf4j.LoggerFactory.getLogger(PluginController.class)
                    .info("plugin {} ai.request purpose={} model={} tokens={}", pluginId, purpose, modelId, r.tokenUsage());
            Map<String, Object> out = ok();
            out.put("text", r.content() == null ? "" : r.content().text());
            out.put("modelId", modelId);
            return ResponseEntity.ok(out);
        } catch (Exception e) {
            // Panels send "ai_failed" again by themselves; these two must not be (dev-board#3198)
            String code = com.checkba.service.ai.LlmErrorClassifier.isMaybeProcessed(e) ? "maybe_processed"
                    : com.checkba.service.ai.LlmErrorClassifier.isMaintenance(e) ? "maintenance" : "ai_failed";
            return ResponseEntity.ok(errorCoded(code, e.getMessage()));
        }
    }

    private static Map<String, Object> errorCoded(String errorCode, String message) {
        Map<String, Object> result = new HashMap<>();
        result.put("code", 1);
        result.put("errorCode", errorCode);
        result.put("message", message);
        return result;
    }

    // ==================== 声明式贡献点（规范 v2.9 P4）====================

    /** 全部已启用插件贡献的文书模板（新建入口与 AI 工具面共用这份清单） */
    @GetMapping("/contributed/templates")
    public ResponseEntity<Map<String, Object>> listContributedTemplates(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (AuthController.getUserIdFromSession(sessionId) == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(error(LangText.of("请先登录", "Please sign in first")));
        }
        Map<String, Object> result = ok();
        result.put("templates", contributionService.listTemplates());
        return ResponseEntity.ok(result);
    }

    /** 从贡献模板创建项目文件：登录 + 项目写权限（与 invokeTool 同档） */
    @PostMapping("/contributed/templates/create")
    public ResponseEntity<Map<String, Object>> createFromTemplate(
            @org.springframework.web.bind.annotation.RequestBody Map<String, Object> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(error(LangText.of("请先登录", "Please sign in first")));
        }
        Object pidRaw = body.get("projectId");
        Long projectId = pidRaw instanceof Number n ? n.longValue() : null;
        if (projectId == null || !projectMemberService.hasWritePermission(projectId, userId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(LangText.of("无权限访问该项目", "No access to this project")));
        }
        Object parentRaw = body.get("parentId");
        Long parentId = parentRaw instanceof Number n ? n.longValue() : null;
        try {
            var file = contributionService.createFromTemplate(projectId, userId,
                    String.valueOf(body.get("pluginId")), String.valueOf(body.get("templateId")),
                    parentId, body.get("name") == null ? null : String.valueOf(body.get("name")));
            Map<String, Object> result = ok();
            result.put("fileId", file.getId());
            result.put("name", file.getName());
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            return ResponseEntity.ok(error(e.getMessage()));
        }
    }

    /** 已启用插件贡献的样式画像清单 + 当前选中项 */
    @GetMapping("/contributed/style-profiles")
    public ResponseEntity<Map<String, Object>> listContributedStyleProfiles(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (AuthController.getUserIdFromSession(sessionId) == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(error(LangText.of("请先登录", "Please sign in first")));
        }
        Map<String, Object> result = ok();
        result.put("profiles", contributionService.listStyleProfiles());
        return ResponseEntity.ok(result);
    }

    /** 选定/清除全局默认画像（admin，与启停同口径）；ref 形如 "<pluginId>:<profileId>"，空 = 清除 */
    @PostMapping("/contributed/style-profiles/select")
    public ResponseEntity<Map<String, Object>> selectContributedStyleProfile(
            @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, String> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (!isAdmin(sessionId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(LangText.of("仅管理员可操作", "Administrator permission required")));
        }
        try {
            contributionService.selectStyleProfile(body == null ? null : body.get("ref"));
            return ResponseEntity.ok(ok());
        } catch (Exception e) {
            return ResponseEntity.ok(error(e.getMessage()));
        }
    }

    /** 已启用插件贡献的外观皮肤主题清单 + 当前选中项 */
    @GetMapping("/contributed/themes")
    public ResponseEntity<Map<String, Object>> listContributedThemes(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (AuthController.getUserIdFromSession(sessionId) == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(error(LangText.of("请先登录", "Please sign in first")));
        }
        Map<String, Object> result = ok();
        result.put("selected", contributionService.selectedThemeRef());
        result.put("themes", contributionService.listThemes());
        return ResponseEntity.ok(result);
    }

    /** 选定/清除全局外观皮肤；ref 形如 "<pluginId>:<themeId>"，空或 "default" = 恢复默认 */
    @PostMapping("/contributed/themes/select")
    public ResponseEntity<Map<String, Object>> selectContributedTheme(
            @org.springframework.web.bind.annotation.RequestBody(required = false) Map<String, String> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (!isAdmin(sessionId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(LangText.of("仅管理员可操作", "Administrator permission required")));
        }
        try {
            contributionService.selectTheme(body == null ? null : body.get("ref"));
            Map<String, Object> result = ok();
            result.put("selected", contributionService.selectedThemeRef());
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            return ResponseEntity.ok(error(e.getMessage()));
        }
    }

    /** 插件设置：声明 + 当前值（secret 只回显尾 4 位） */
    public ResponseEntity<Map<String, Object>> getPluginSettings(String pluginId, String sessionId) {
        return getPluginSettings(pluginId, null, sessionId);
    }

    @GetMapping("/{id}/settings")
    public ResponseEntity<Map<String, Object>> getPluginSettings(
            @PathVariable("id") String pluginId,
            @org.springframework.web.bind.annotation.RequestParam(required = false) Long projectId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(error("Sign in required"));
        if (pluginService.getPlugin(pluginId) == null) return ResponseEntity.status(HttpStatus.NOT_FOUND).body(error("Plugin not found"));
        if (projectId != null && (!projectMemberService.hasReadPermission(projectId, userId)
                || projectMemberService.isClient(projectId, userId))) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error("No access to this project"));
        }
        Map<String, Object> result = ok();
        result.put("settings", contributionService.settingsView(pluginId, userId, projectId));
        return ResponseEntity.ok(result);
    }

    public ResponseEntity<Map<String, Object>> savePluginSettings(String pluginId, Map<String, Object> values, String sessionId) {
        return savePluginSettings(pluginId, values, null, sessionId);
    }

    @PostMapping("/{id}/settings")
    public ResponseEntity<Map<String, Object>> savePluginSettings(
            @PathVariable("id") String pluginId,
            @org.springframework.web.bind.annotation.RequestBody Map<String, Object> values,
            @org.springframework.web.bind.annotation.RequestParam(required = false) Long projectId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(error("Sign in required"));
        synchronized (pluginService) {
        PluginService.PluginMetadata meta = pluginService.getPlugin(pluginId);
        if (meta == null || meta.getSettings() == null) return ResponseEntity.status(HttpStatus.NOT_FOUND).body(error("Plugin settings not found"));
        try {
            for (String key : values.keySet()) {
                PluginService.PluginSettingDecl decl = meta.getSettings().stream().filter(d -> key.equals(d.getKey())).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("Undeclared setting"));
                String scope = PluginContributionService.settingScope(decl);
                if ("installation".equals(scope) && !isAdmin(sessionId)) return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error("Administrator permission required"));
                if ("project".equals(scope) && (projectId == null || !projectMemberService.hasWritePermission(projectId, userId))) {
                    return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error("No access to this project"));
                }
            }
            contributionService.saveSettings(pluginId, values, userId, projectId);
            return ResponseEntity.ok(ok());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(error(e.getMessage()));
        }
        }
    }

    private PluginView toView(PluginService.PluginMetadata meta) {
        String id = meta.getId();
        PluginView view = new PluginView();
        view.setId(id);
        view.setName(pluginService.localize(id, meta.getName()));
        view.setVersion(meta.getVersion());
        view.setDescription(pluginService.localize(id, meta.getDescription()));
        view.setIcon(meta.getIcon());
        view.setAuthor(pluginService.localize(id, meta.getAuthor()));
        view.setHomepage(meta.getHomepage());
        view.setFrontendEntry(meta.getFrontendEntry());
        view.setPermissions(meta.getPermissions() == null ? List.of() : meta.getPermissions());
        if (meta.getTools() == null) {
            view.setTools(List.of());
        } else {
            view.setTools(meta.getTools().stream().map(tool -> {
                PluginService.PluginToolInfo copy = new PluginService.PluginToolInfo();
                copy.setName(tool.getName());
                copy.setDescription(pluginService.localize(id, tool.getDescription()));
                copy.setPermissions(tool.getPermissions());
                // 决定 Agent 能做什么的五个字段也进列表：PluginPane 的授权指纹据此识别工具定义变化
                copy.setAccess(tool.getAccess());
                copy.setConfirm(tool.getConfirm());
                copy.setMcp(tool.getMcp());
                copy.setHandler(tool.getHandler());
                copy.setInputSchema(tool.getInputSchema());
                return copy;
            }).toList());
        }
        view.setToolCount(view.getTools().size());
        view.setGuide(localizeGuide(id, meta.getGuide()));
        view.setEnabled(pluginService.isEnabled(id));
        view.setRevokedReason(pluginService.revokedReason(id));
        view.setMinHostVersion(meta.getMinHostVersion());
        view.setIncompatibleReason(pluginService.incompatibleReason(id));
        view.setDevInstalled(pluginService.isDevInstalled(id));
        view.setInstallationSource(pluginService.installationSource(id));
        view.setContributes(localizeContributes(id, meta.getContributes()));
        var approval = pluginService.toolApprovalView(id);
        view.setPendingToolChanges(approval.changes().stream().map(PluginController::changeView).toList());
        view.setToolApprovalToken(approval.token());
        return view;
    }

    private static Map<String, Object> changeView(com.checkba.service.ai.PluginToolApprovals.Change c) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("name", c.name());
        out.put("label", c.label());
        out.put("kind", c.after().kind());
        out.put("reasons", c.reasons());
        out.put("before", c.before() == null ? null : definitionView(c.before()));
        out.put("after", definitionView(c.after()));
        return out;
    }

    private static Map<String, Object> definitionView(com.checkba.service.ai.PluginToolApprovals.Definition d) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("access", d.access());
        out.put("confirm", d.confirm());
        out.put("mcp", d.mcp());
        return out;
    }

    private PluginService.PluginGuide localizeGuide(String pluginId, PluginService.PluginGuide guide) {
        if (guide == null) {
            return null;
        }
        PluginService.PluginGuide copy = new PluginService.PluginGuide();
        copy.setIntro(pluginService.localize(pluginId, guide.getIntro()));
        if (guide.getSteps() != null) {
            copy.setSteps(guide.getSteps().stream()
                    .map(step -> pluginService.localize(pluginId, step))
                    .toList());
        }
        if (guide.getQuickActions() != null) {
            copy.setQuickActions(guide.getQuickActions().stream().map(qa -> {
                PluginService.PluginQuickAction qaCopy = new PluginService.PluginQuickAction();
                qaCopy.setLabel(pluginService.localize(pluginId, qa.getLabel()));
                qaCopy.setPrompt(pluginService.localize(pluginId, qa.getPrompt()));
                qaCopy.setHint(pluginService.localize(pluginId, qa.getHint()));
                return qaCopy;
            }).toList());
        }
        return copy;
    }

    private PluginService.Contributes localizeContributes(String pluginId, PluginService.Contributes contributes) {
        if (contributes == null) {
            return null;
        }
        PluginService.Contributes copy = new PluginService.Contributes();
        copy.setCapabilities(contributes.getCapabilities());
        copy.setMcpServers(contributes.getMcpServers());
        copy.setConnections(contributes.getConnections());
        if (contributes.getViews() != null) {
            copy.setViews(contributes.getViews().stream().map(v -> {
                PluginService.PluginViewDecl vc = new PluginService.PluginViewDecl();
                vc.setId(v.getId());
                vc.setName(pluginService.localize(pluginId, v.getName()));
                vc.setEntry(v.getEntry());
                vc.setPlacement(v.getPlacement());
                vc.setScope(v.getScope());
                vc.setDefaultDock(v.getDefaultDock());
                vc.setAllowedDocks(v.getAllowedDocks());
                vc.setEntryPoint(v.getEntryPoint());
                return vc;
            }).toList());
        }
        if (contributes.getThemes() != null) {
            copy.setThemes(contributes.getThemes().stream().map(theme -> {
                PluginService.ThemeDecl tc = new PluginService.ThemeDecl();
                tc.setId(theme.getId());
                tc.setName(pluginService.localize(pluginId, theme.getName()));
                tc.setDescription(pluginService.localize(pluginId, theme.getDescription()));
                tc.setFile(theme.getFile());
                return tc;
            }).toList());
        }
        if (contributes.getTemplates() != null) {
            copy.setTemplates(contributes.getTemplates().stream().map(t -> {
                PluginService.TemplateDecl tc = new PluginService.TemplateDecl();
                tc.setId(t.getId());
                tc.setName(pluginService.localize(pluginId, t.getName()));
                tc.setGenre(t.getGenre());
                tc.setFile(t.getFile());
                tc.setDescription(pluginService.localize(pluginId, t.getDescription()));
                tc.setLanguage(t.getLanguage());
                return tc;
            }).toList());
        }
        if (contributes.getStyleProfiles() != null) {
            copy.setStyleProfiles(contributes.getStyleProfiles().stream().map(sp -> {
                PluginService.StyleProfileDecl spc = new PluginService.StyleProfileDecl();
                spc.setId(sp.getId());
                spc.setName(pluginService.localize(pluginId, sp.getName()));
                spc.setFile(sp.getFile());
                return spc;
            }).toList());
        }
        if (contributes.getEvidenceSources() != null) {
            copy.setEvidenceSources(contributes.getEvidenceSources().stream().map(es -> {
                PluginService.EvidenceSourceDecl esc = new PluginService.EvidenceSourceDecl();
                esc.setSourceId(es.getSourceId());
                esc.setName(pluginService.localize(pluginId, es.getName()));
                esc.setDescription(pluginService.localize(pluginId, es.getDescription()));
                esc.setTransport(es.getTransport());
                esc.setServer(es.getServer());
                esc.setTool(es.getTool());
                return esc;
            }).toList());
        }
        return copy;
    }

    /** 与 AdminConfigController 相同的管理员判定：session -> userId -> AdminAccessService（桌面单机全员管理员的唯一出口） */
    private boolean isAdmin(String sessionId) {
        Long userId = AuthController.getUserIdFromSession(sessionId);
        if (userId == null) {
            return false;
        }
        return userRepository.findById(userId)
                .map(adminAccessService::isAdmin)
                .orElse(false);
    }

    private Map<String, Object> ok() {
        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        return result;
    }

    private Map<String, Object> error(String message) {
        Map<String, Object> result = new HashMap<>();
        result.put("code", 1);
        result.put("message", message);
        return result;
    }
}
