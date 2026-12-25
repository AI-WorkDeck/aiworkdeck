// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.repository.UserRepository;
import com.checkba.service.AdminAccessService;
import com.checkba.service.LangText;
import com.checkba.service.ai.skill.BuiltinWorkflowVersionService;
import com.checkba.service.ai.skill.SkillDefinition;
import com.checkba.service.ai.skill.SkillMarkdownPackageService;
import com.checkba.service.ai.skill.SkillMarketService;
import com.checkba.service.ai.skill.SkillRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Skill 管理接口（规范见 docs/SKILL_SPEC.md，鉴权模式与 PluginController 一致）：
 * - GET  /list                    Skill 列表（含触发词、工具白名单、生效方式），登录即可查看
 * - POST /{id}/enable             启用 skill（仅 admin）
 * - POST /{id}/disable            禁用 skill（仅 admin）
 * - POST /{id}/activation {mode}  设置生效方式 auto/manual/disabled（仅 admin）
 * - POST /rescan                  重新扫描 skills/ 目录与插件携带的 skill（仅 admin）
 * - GET  /market/list             在线 Skill 广场列表，登录即可查看
 * - POST /market/install {id}     安装/重装在线 skill（仅 admin，重装即更新）
 * - POST /market/uninstall {id}   卸载在线安装的 skill（仅 admin）
 */
@RestController
@RequestMapping("/api/skills")
@RequiredArgsConstructor
public class SkillController {

    private final SkillRegistry skillRegistry;
    private final SkillMarketService skillMarketService;
    private final UserRepository userRepository;
    private final AdminAccessService adminAccessService;
    private final com.checkba.service.telemetry.TelemetryService telemetryService;
    private final com.checkba.service.pack.NativePackService nativePackService;

    @Autowired(required = false)
    private BuiltinWorkflowVersionService builtinWorkflowVersionService;

    public void setBuiltinWorkflowVersionService(BuiltinWorkflowVersionService builtinWorkflowVersionService) {
        this.builtinWorkflowVersionService = builtinWorkflowVersionService;
    }

    @Autowired(required = false)
    private com.checkba.service.ProjectMemberService projectMemberService;

    public void setProjectMemberService(com.checkba.service.ProjectMemberService projectMemberService) {
        this.projectMemberService = projectMemberService;
    }

    /**
     * Built-in workflow versions belong to the signed-in user; a projectId selects that project's choice,
     * so it needs read (list) or write (save/select/delete) permission on the project. Null = allowed.
     */
    private ResponseEntity<Map<String, Object>> workflowAccessDenied(Long userId, String projectId, boolean write) {
        if (userId == null) throw new com.checkba.exception.UnauthorizedException("请先登录"); // 200 + code 4010
        if (projectId == null || projectId.isBlank()) return null;
        Long pid;
        try {
            pid = Long.valueOf(projectId.trim());
        } catch (NumberFormatException e) {
            return ResponseEntity.badRequest().body(error(LangText.of("项目编号无效", "Invalid project ID")));
        }
        boolean allowed = projectMemberService != null && (write
                ? projectMemberService.hasWritePermission(pid, userId)
                : projectMemberService.hasReadPermission(pid, userId));
        return allowed ? null : ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(error(LangText.of("无权限访问该项目", "No access to this project")));
    }

    /** 本机创建 Skill 的发布与台账（一句话写 Skill）。缺席时「发布」不可用、列表照常。 */
    @Autowired(required = false)
    private com.checkba.service.ai.skill.SkillAuthoringService skillAuthoringService;

    public void setSkillAuthoringService(com.checkba.service.ai.skill.SkillAuthoringService skillAuthoringService) {
        this.skillAuthoringService = skillAuthoringService;
    }

    /** 开放标准 SKILL.md 导入/导出与表格审阅 Playbook 解析服务（dev-board#2565）。 */
    @Autowired(required = false)
    private SkillMarkdownPackageService skillMarkdownPackageService;

    public void setSkillMarkdownPackageService(SkillMarkdownPackageService skillMarkdownPackageService) {
        this.skillMarkdownPackageService = skillMarkdownPackageService;
    }

    @lombok.Data
    public static class SkillView {
        private String id;
        private String name;
        /** 英文展示名（skill.yml: name_en），英文界面下前端优先用它；缺省回退 name */
        private String nameEn;
        private String description;
        /** 英文简介（skill.yml: description_en），英文界面下前端优先用它；缺省回退 description */
        private String descriptionEn;
        private List<String> triggers;
        /** 搜索用：中英文名称/简介/触发词（patrol 1204-0720）；英文界面下 name 已换成 nameEn，中文名只在这里 */
        private List<String> searchTerms;
        private List<String> allowedTools;
        private String sourcePluginId;
        private boolean enabled;
        /** 生效方式：auto（命中触发词自动生效）/ manual（只能钉选）/ disabled */
        private String activationMode;
        private String author;
        private String authorUrl;
        private String version;
        private String license;
        /** 随 skill 分发的第三方内容署名（如 vendor 引擎），前端「详细信息」区原样展示 */
        private List<String> credits;
        /**
         * 当前是否真的能生效（SkillRegistry.isAvailable：未停用 + 所属插件启用 + 当前应用语言可用）。
         *
         * <p>本列表刻意<b>不做</b>语言过滤（管理面要能看到全部已安装的 skill），
         * 于是对话面板里那个「主动选择 Skill」的选择器必须靠这个字段自己滤一道——
         * 否则英文界面下用户能勾中一个 zh-only 的 skill，勾了却永远不生效，也没有任何提示。
         */
        private boolean available;
        /** 是否为工程内置的高频核心工作流（懒人模式，dev-board#1431）；前端据此从手动选择器与启停管理列表中隐去，改为展示「内置高频能力」感知入口 */
        private boolean builtinWorkflow;
        /** 依赖的原生资源包 id（skill.yml: requires_pack）；不依赖资源包时为 null */
        private String packId;
        /**
         * 资源是否已就位。**无 requires_pack 时恒 true**；声明了的话 =
         * 「pack 已装」或「随包内置资源在场」（老版本用户的随包资源仍在，不该被逼着重下）。
         * 随列表一起给，省得前端为每行再打一次 /api/packs/{id}/status。
         */
        private boolean packReady = true;
        /** 资源包当前状态（NativePackService.PackStatus.state）；无 requires_pack 时为 null。
         *  广场列表据此只在真在下载时标「下载中」（dev-board#2137）。 */
        private String packState;
        /** 用户在本机经 AI 创建（skill.yml: authored_locally）；只有这类可以「发布到 Marketplace」。 */
        private boolean authoredLocally;
        /** 本机创建时间（ISO-8601），前端据此显示「新建」角标；非本机创建为 null。 */
        private String createdAt;
        /** 本机记录的已发布版本；未发布为 null（发布成功但官网没回版本号时为空串）。 */
        private String publishedVersion;
        /** 开放标准导入格式标记（如 "skill-md"）；非导入为 null。 */
        private String importedFormat;
        /** 溯源信息（来源、作者、许可等）。 */
        private String provenance;
        /** 附带的表格审阅 Playbook 列数（非表格型为 0）。 */
        private int tabularColumnCount;
    }

    /** 描述与触发词可能是管理员导入或自己写的，不给没登录的人看。桌面端本机身份自动解析，不受影响。 */
    @GetMapping("/list")
    public List<SkillView> list(@RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (AuthController.getUserIdFromSession(sessionId) == null) {
            throw new com.checkba.exception.UnauthorizedException("请先登录"); // 200 + code 4010
        }
        return listSkills();
    }

    public List<SkillView> listSkills() {
        return skillRegistry.getSkills().stream()
                .filter(skill -> !skillRegistry.isLeftBehindByUninstalledPlugin(skill))
                .map(this::toView).toList();
    }

    /**
     * 获取 4 个内置常驻工作流在当前用户 + 当前项目下的版本列表与选中态（懒人模式，dev-board#1438）。
     */
    @GetMapping("/builtin-workflows")
    public ResponseEntity<Map<String, Object>> listBuiltinWorkflows(
            @RequestParam(value = "projectId", required = false) String projectId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (builtinWorkflowVersionService == null) {
            Map<String, Object> empty = ok();
            empty.put("workflows", List.of());
            return ResponseEntity.ok(empty);
        }
        Long userId = AuthController.getUserIdFromSession(sessionId);
        ResponseEntity<Map<String, Object>> denied = workflowAccessDenied(userId, projectId, false);
        if (denied != null) return denied;
        Map<String, Object> result = ok();
        result.put("workflows", builtinWorkflowVersionService.listWorkflowStates(userId, projectId));
        return ResponseEntity.ok(result);
    }

    /**
     * 新建或编辑内置常驻工作流的自定义版本（系统默认版只读兜底）。
     */
    @PostMapping("/builtin-workflows/{id}/versions")
    public ResponseEntity<Map<String, Object>> saveBuiltinWorkflowVersion(
            @PathVariable("id") String skillId,
            @RequestParam(value = "projectId", required = false) String queryProjectId,
            @RequestBody BuiltinWorkflowVersionService.SaveVersionRequest body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (builtinWorkflowVersionService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(error(LangText.of("内置工作流版本服务未就绪", "Builtin workflow version service unavailable")));
        }
        Long userId = AuthController.getUserIdFromSession(sessionId);
        String effectiveProjectId = (body != null && body.getProjectId() != null && !body.getProjectId().isBlank())
                ? body.getProjectId()
                : queryProjectId;
        ResponseEntity<Map<String, Object>> denied = workflowAccessDenied(userId, effectiveProjectId, true);
        if (denied != null) return denied;
        try {
            var updated = builtinWorkflowVersionService.saveCustomVersion(userId, effectiveProjectId, skillId, body);
            Map<String, Object> result = ok();
            result.put("workflow", updated);
            result.put("workflows", builtinWorkflowVersionService.listWorkflowStates(userId, effectiveProjectId));
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(error(e.getMessage()));
        }
    }

    /**
     * 切换当前项目或全局默认选用的内置常驻工作流版本。
     */
    @PostMapping("/builtin-workflows/{id}/select")
    public ResponseEntity<Map<String, Object>> selectBuiltinWorkflowVersion(
            @PathVariable("id") String skillId,
            @RequestParam(value = "projectId", required = false) String queryProjectId,
            @RequestBody BuiltinWorkflowVersionService.SelectVersionRequest body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (builtinWorkflowVersionService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(error(LangText.of("内置工作流版本服务未就绪", "Builtin workflow version service unavailable")));
        }
        Long userId = AuthController.getUserIdFromSession(sessionId);
        String effectiveProjectId = (body != null && body.getProjectId() != null && !body.getProjectId().isBlank())
                ? body.getProjectId()
                : queryProjectId;
        String versionId = body != null ? body.getVersionId() : null;
        String scope = body != null ? body.getScope() : null;
        ResponseEntity<Map<String, Object>> denied = workflowAccessDenied(userId, effectiveProjectId, true);
        if (denied != null) return denied;
        try {
            var updated = builtinWorkflowVersionService.selectVersion(userId, effectiveProjectId, skillId, versionId, scope);
            Map<String, Object> result = ok();
            result.put("workflow", updated);
            result.put("workflows", builtinWorkflowVersionService.listWorkflowStates(userId, effectiveProjectId));
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(error(e.getMessage()));
        }
    }

    /**
     * 删除一个用户自定义版本（若正被当前项目或全局选用，自动回退到系统默认版）。
     */
    @PostMapping("/builtin-workflows/{id}/versions/{versionId}/delete")
    public ResponseEntity<Map<String, Object>> deleteBuiltinWorkflowVersion(
            @PathVariable("id") String skillId,
            @PathVariable("versionId") String versionId,
            @RequestParam(value = "projectId", required = false) String queryProjectId,
            @RequestBody(required = false) Map<String, String> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (builtinWorkflowVersionService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(error(LangText.of("内置工作流版本服务未就绪", "Builtin workflow version service unavailable")));
        }
        Long userId = AuthController.getUserIdFromSession(sessionId);
        String effectiveProjectId = (body != null && body.get("projectId") != null && !body.get("projectId").isBlank())
                ? body.get("projectId")
                : queryProjectId;
        ResponseEntity<Map<String, Object>> denied = workflowAccessDenied(userId, effectiveProjectId, true);
        if (denied != null) return denied;
        try {
            var updated = builtinWorkflowVersionService.deleteCustomVersion(userId, effectiveProjectId, skillId, versionId);
            Map<String, Object> result = ok();
            result.put("workflow", updated);
            result.put("workflows", builtinWorkflowVersionService.listWorkflowStates(userId, effectiveProjectId));
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(error(e.getMessage()));
        }
    }

    @PostMapping("/{id}/enable")
    public ResponseEntity<Map<String, Object>> enableSkill(
            @PathVariable("id") String skillId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return setEnabled(skillId, true, sessionId);
    }

    @PostMapping("/{id}/disable")
    public ResponseEntity<Map<String, Object>> disableSkill(
            @PathVariable("id") String skillId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        return setEnabled(skillId, false, sessionId);
    }

    /** 设置生效方式（三档）：body {"mode": "auto"|"manual"|"disabled"} */
    @PostMapping("/{id}/activation")
    public ResponseEntity<Map<String, Object>> setActivation(
            @PathVariable("id") String skillId,
            @RequestBody Map<String, String> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (!isAdmin(sessionId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(LangText.of("仅管理员可操作", "Administrator permission required")));
        }
        String raw = body == null ? null : body.get("mode");
        SkillRegistry.ActivationMode mode = SkillRegistry.ActivationMode.parse(raw).orElse(null);
        if (mode == null) {
            return ResponseEntity.badRequest().body(error(LangText.of("生效方式无效: ", "Invalid activation mode: ") + raw));
        }
        try {
            skillRegistry.setActivationMode(skillId, mode);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(error(LangText.of("Skill 不存在: ", "Skill not found: ") + skillId));
        }
        return ResponseEntity.ok(ok());
    }

    @PostMapping("/rescan")
    public ResponseEntity<Map<String, Object>> rescan(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (!isAdmin(sessionId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(LangText.of("仅管理员可操作", "Administrator permission required")));
        }
        skillRegistry.rescan();
        Map<String, Object> result = ok();
        result.put("skillCount", skillRegistry.getSkills().size());
        return ResponseEntity.ok(result);
    }

    /**
     * 在线广场列表；注册表不可达返回 {code:1, message}，不影响本地区块。
     *
     * 要求登录：响应里带 purchased / accountConnected，属账户隐私，团队服务器部署下不能匿名可读
     * （与 EntitlementController 同口径——同一份「买了什么」不能一边设防一边敞开）。
     */
    @GetMapping("/market/list")
    public ResponseEntity<Map<String, Object>> listMarket(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (AuthController.getUserIdFromSession(sessionId) == null) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(LangText.of("未登录", "Not signed in")));
        }
        try {
            Map<String, Object> result = ok();
            result.put("skills", skillMarketService.listMarket());
            // 付费项按钮形态取决于账户是否已连接（未连接显示「需连接账户」），随列表一起给，
            // 省得前端为一个布尔再打一次 /api/account/status
            result.put("accountConnected", skillMarketService.accountConnected());
            return ResponseEntity.ok(result);
        } catch (Exception e) {
            return ResponseEntity.ok(error(e.getMessage()));
        }
    }

    @PostMapping("/market/install")
    public ResponseEntity<Map<String, Object>> installMarketSkill(
            @RequestBody Map<String, String> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (!isAdmin(sessionId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(LangText.of("仅管理员可操作", "Administrator permission required")));
        }
        try {
            String id = skillMarketService.install(body == null ? null : body.get("id"));
            Map<String, Object> result = ok();
            result.put("id", id);
            return ResponseEntity.ok(result);
        } catch (com.checkba.service.account.AccountException e) {
            // 付费项未连账户：交全局处理器回 4011，前端就地弹登录层（登录后置，dev-board#1046）
            throw e;
        } catch (Exception e) {
            return ResponseEntity.ok(error(e.getMessage()));
        }
    }

    /**
     * 把本机创建的 Skill 发布到官网 Marketplace（以已连接账户为作者）。
     * 失败时 {@code reason} 带官网机器码（如 {@code id_taken}）或 {@code not_connected}，前端据此给出去向。
     */
    @PostMapping("/{id}/publish")
    public ResponseEntity<Map<String, Object>> publishSkill(
            @PathVariable("id") String id,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (!isAdmin(sessionId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(LangText.of("仅管理员可操作", "Administrator permission required")));
        }
        if (skillAuthoringService == null) {
            return ResponseEntity.ok(error(LangText.of("当前环境不支持发布 Skill", "Publishing skills is not available here")));
        }
        try {
            var result = skillAuthoringService.publish(id);
            Map<String, Object> body = ok();
            Map<String, Object> data = new HashMap<>();
            data.put("id", result.id());
            data.put("version", result.version());
            data.put("updated", result.updated());
            body.put("data", data);
            return ResponseEntity.ok(body);
        } catch (com.checkba.service.account.AccountException e) {
            Map<String, Object> body = error(e.getMessage());
            String reason = e.getKind() == com.checkba.service.account.AccountException.Kind.NOT_CONNECTED
                    ? "not_connected" : e.getReason();
            if (reason != null) body.put("reason", reason);
            return ResponseEntity.ok(body);
        } catch (Exception e) {
            return ResponseEntity.ok(error(e.getMessage()));
        }
    }

    @PostMapping("/market/uninstall")
    public ResponseEntity<Map<String, Object>> uninstallMarketSkill(
            @RequestBody Map<String, String> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (!isAdmin(sessionId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(LangText.of("仅管理员可操作", "Administrator permission required")));
        }
        try {
            skillMarketService.uninstall(body == null ? null : body.get("id"));
            return ResponseEntity.ok(ok());
        } catch (Exception e) {
            return ResponseEntity.ok(error(e.getMessage()));
        }
    }

    // ==================== 开放标准 SKILL.md 导入/导出（dev-board#2565） ====================

    @lombok.Data
    public static class SkillMdFilePayload {
        private String path;
        private String content;
    }

    @lombok.Data
    public static class SkillMdImportRequest {
        private String markdown;
        private String fileName;
        private List<SkillMdFilePayload> files;
        private boolean overwrite;
    }

    /** 预览解析 SKILL.md（不落盘、不执行脚本），供前端导入前展示元数据与安全提示。 */
    @PostMapping("/import/skill-md/preview")
    public ResponseEntity<Map<String, Object>> previewSkillMd(
            @RequestBody SkillMdImportRequest body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (AuthController.getUserIdFromSession(sessionId) == null) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(LangText.of("未登录", "Not signed in")));
        }
        if (skillMarkdownPackageService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(error(LangText.of("SKILL.md 导入服务未就绪", "SKILL.md import service is unavailable")));
        }
        try {
            var parsed = skillMarkdownPackageService.parse(
                    body == null ? null : body.getMarkdown(),
                    body == null ? null : body.getFileName(),
                    toCompanionFiles(body == null ? null : body.getFiles()));
            Map<String, Object> result = ok();
            result.put("preview", toPreviewMap(parsed));
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(error(e.getMessage()));
        }
    }

    /** 安全导入开放标准 SKILL.md（仅落盘声明式指令与只读参考，不执行脚本）。 */
    @PostMapping("/import/skill-md")
    public ResponseEntity<Map<String, Object>> importSkillMd(
            @RequestBody SkillMdImportRequest body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (!isAdmin(sessionId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(LangText.of("仅管理员可操作", "Administrator permission required")));
        }
        if (skillMarkdownPackageService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(error(LangText.of("SKILL.md 导入服务未就绪", "SKILL.md import service is unavailable")));
        }
        try {
            var parsed = skillMarkdownPackageService.parse(
                    body == null ? null : body.getMarkdown(),
                    body == null ? null : body.getFileName(),
                    toCompanionFiles(body == null ? null : body.getFiles()));
            var imported = skillMarkdownPackageService.importPackage(parsed, body != null && body.isOverwrite());
            Map<String, Object> result = ok();
            result.put("skill", toView(imported.skill()));
            result.put("overwritten", imported.overwritten());
            result.put("skippedScripts", parsed.skippedScripts());
            result.put("warnings", parsed.warnings());
            result.put("tabularColumns", parsed.tabularColumns());
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(error(e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.ok(error(e.getMessage()));
        }
    }

    /** 支持上传 .zip 压缩包形式的 SKILL.md 文件夹（可先 previewOnly=true 预览）。 */
    @PostMapping("/import/skill-md/zip")
    public ResponseEntity<Map<String, Object>> importSkillMdZip(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "overwrite", defaultValue = "false") boolean overwrite,
            @RequestParam(value = "previewOnly", defaultValue = "false") boolean previewOnly,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (previewOnly) {
            if (AuthController.getUserIdFromSession(sessionId) == null) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(LangText.of("未登录", "Not signed in")));
            }
        } else if (!isAdmin(sessionId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(LangText.of("仅管理员可操作", "Administrator permission required")));
        }
        if (skillMarkdownPackageService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(error(LangText.of("SKILL.md 导入服务未就绪", "SKILL.md import service is unavailable")));
        }
        try {
            if (file == null || file.isEmpty()) {
                return ResponseEntity.badRequest().body(error(LangText.of("请选择文件", "Please choose a file")));
            }
            var parsed = skillMarkdownPackageService.parseZip(file.getBytes(), file.getOriginalFilename());
            if (previewOnly) {
                Map<String, Object> result = ok();
                result.put("preview", toPreviewMap(parsed));
                return ResponseEntity.ok(result);
            }
            var imported = skillMarkdownPackageService.importPackage(parsed, overwrite);
            Map<String, Object> result = ok();
            result.put("skill", toView(imported.skill()));
            result.put("overwritten", imported.overwritten());
            result.put("skippedScripts", parsed.skippedScripts());
            result.put("warnings", parsed.warnings());
            result.put("tabularColumns", parsed.tabularColumns());
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(error(e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.ok(error(e.getMessage()));
        }
    }

    /** 导出任意已安装 Skill 为开放标准 SKILL.md。 */
    @GetMapping("/export/skill-md")
    public ResponseEntity<Map<String, Object>> exportSkillMd(
            @RequestParam("id") String skillId,
            @RequestParam(value = "lang", required = false) String lang,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (AuthController.getUserIdFromSession(sessionId) == null) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(LangText.of("未登录", "Not signed in")));
        }
        if (skillMarkdownPackageService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(error(LangText.of("SKILL.md 导出服务未就绪", "SKILL.md export service is unavailable")));
        }
        if (skillId == null || skillId.isBlank() || skillRegistry.getSkill(skillId.trim()).isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(error(LangText.of("Skill 不存在：", "Skill not found: ") + skillId));
        }
        try {
            var exported = skillMarkdownPackageService.exportSkillMarkdown(skillId, lang);
            Map<String, Object> result = ok();
            result.put("skillId", exported.skillId());
            result.put("fileName", exported.fileName());
            result.put("content", exported.content());
            if (exported.tableColumnsYaml() != null) {
                result.put("tableColumnsYaml", exported.tableColumnsYaml());
            }
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(error(e.getMessage()));
        }
    }

    /** 零 AI 成本解析 table-columns.yaml / SKILL.md 为表格审阅 Playbook 列定义。 */
    @PostMapping("/import/tabular-skill")
    public ResponseEntity<Map<String, Object>> parseTabularSkill(
            @RequestBody SkillMdImportRequest body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (AuthController.getUserIdFromSession(sessionId) == null) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(LangText.of("未登录", "Not signed in")));
        }
        if (skillMarkdownPackageService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(error(LangText.of("SKILL.md 解析服务未就绪", "SKILL.md parser service is unavailable")));
        }
        try {
            var parsed = skillMarkdownPackageService.parseTabularPlaybook(
                    body == null ? null : body.getMarkdown(),
                    body == null ? null : body.getFileName(),
                    toCompanionFiles(body == null ? null : body.getFiles()));
            Map<String, Object> result = ok();
            result.putAll(parsed);
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(error(e.getMessage()));
        }
    }

    private static List<SkillMarkdownPackageService.CompanionFile> toCompanionFiles(List<SkillMdFilePayload> files) {
        if (files == null || files.isEmpty()) return List.of();
        List<SkillMarkdownPackageService.CompanionFile> out = new ArrayList<>();
        for (SkillMdFilePayload f : files) {
            if (f != null && f.getPath() != null) {
                out.add(new SkillMarkdownPackageService.CompanionFile(f.getPath(), f.getContent()));
            }
        }
        return out;
    }

    private Map<String, Object> toPreviewMap(SkillMarkdownPackageService.ParsedSkillPackage parsed) {
        SkillDefinition existing = skillRegistry.getSkill(parsed.id()).orElse(null);
        boolean alreadyExists = existing != null || skillRegistry.isTakenOnDisk(parsed.id());
        boolean canOverwrite = existing != null
                && !existing.isBuiltinWorkflow()
                && existing.getSourcePluginId() == null
                && (SkillMarkdownPackageService.IMPORTED_FORMAT_SKILL_MD.equals(existing.getImportedFormat())
                || existing.isAuthoredLocally());
        Map<String, Object> preview = new LinkedHashMap<>();
        preview.put("id", parsed.id());
        preview.put("name", parsed.name());
        preview.put("nameEn", parsed.nameEn());
        preview.put("description", parsed.description());
        preview.put("version", parsed.version());
        preview.put("author", parsed.author());
        preview.put("license", parsed.license());
        preview.put("kind", parsed.kind());
        preview.put("category", parsed.category());
        preview.put("provenance", parsed.provenance());
        preview.put("languages", parsed.languages());
        preview.put("triggers", parsed.triggers());
        preview.put("referenceFiles", parsed.referenceFiles());
        preview.put("tabularColumns", parsed.tabularColumns());
        preview.put("skippedScripts", parsed.skippedScripts());
        preview.put("warnings", parsed.warnings());
        preview.put("alreadyExists", alreadyExists);
        preview.put("canOverwrite", canOverwrite);
        return preview;
    }

    private ResponseEntity<Map<String, Object>> setEnabled(String skillId, boolean enabled, String sessionId) {
        if (!isAdmin(sessionId)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(error(LangText.of("仅管理员可操作", "Administrator permission required")));
        }
        try {
            skillRegistry.setEnabled(skillId, enabled);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(error(LangText.of("Skill 不存在: ", "Skill not found: ") + skillId));
        }
        telemetryService.record("skill.lifecycle",
                Map.of("skillId", skillId, "op", enabled ? "enable" : "disable"));
        return ResponseEntity.ok(ok());
    }

    private SkillView toView(SkillDefinition skill) {
        SkillView view = new SkillView();
        view.setId(skill.getId());
        view.setName(skill.getName());
        view.setNameEn(skill.getNameEn());
        view.setDescription(skill.getDescription());
        view.setDescriptionEn(skill.getDescriptionEn());
        view.setTriggers(skill.getTriggers());
        view.setSearchTerms(com.checkba.service.ai.MarketSearchTerms.of(null, skill.getName(), skill.getNameEn(),
                skill.getDescription(), skill.getDescriptionEn(), skill.getTriggers(), skill.getTriggersEn()));
        view.setAllowedTools(skill.getAllowedTools());
        view.setSourcePluginId(skill.getSourcePluginId());
        view.setEnabled(skillRegistry.isEnabled(skill.getId()));
        view.setActivationMode(skillRegistry.activationMode(skill.getId()).name().toLowerCase());
        view.setAuthor(skill.getAuthor());
        view.setAuthorUrl(skill.getAuthorUrl());
        view.setVersion(skill.getVersion());
        // The panel engine ships in the app patch; an old Resources/skills file (or
        // a reinstalled text-only skill) must not misreport the executable version.
        if ("desensitize".equals(skill.getId()) && skill.getSourcePluginId() == null) {
            view.setVersion(com.checkba.service.SensitiveService.VERSION);
            view.setDescription(com.checkba.service.SensitiveService.DESCRIPTION);
        }
        if (LangText.isEnglish()) {
            if (skill.getNameEn() != null && !skill.getNameEn().isBlank()) {
                view.setName(skill.getNameEn());
            }
            if (skill.getDescriptionEn() != null && !skill.getDescriptionEn().isBlank()) {
                view.setDescription(skill.getDescriptionEn());
            }
        }
        view.setLicense(skill.getLicense());
        view.setCredits(skill.getCredits());
        view.setAvailable(skillRegistry.isAvailable(skill));
        view.setBuiltinWorkflow(skill.isBuiltinWorkflow());
        if (skill.isAuthoredLocally()) {
            view.setAuthoredLocally(true);
            view.setCreatedAt(skill.getCreatedAt());
            if (skillAuthoringService != null) {
                view.setPublishedVersion(skillAuthoringService.publishedVersion(skill.getId()));
            }
        }
        if (skill.getImportedFormat() != null && !skill.getImportedFormat().isBlank()) {
            view.setImportedFormat(skill.getImportedFormat());
            if (view.getCreatedAt() == null) {
                view.setCreatedAt(skill.getCreatedAt());
            }
        }
        if (skill.getProvenance() != null && !skill.getProvenance().isBlank()) {
            view.setProvenance(skill.getProvenance());
        }
        view.setTabularColumnCount(skill.getTabularColumnCount());
        String packId = skill.getRequiresPack();
        if (packId != null && !packId.isBlank()) {
            view.setPackId(packId);
            view.setPackReady(nativePackService.resourceReady(packId));
            view.setPackState(nativePackService.status(packId).getState());
        }
        return view;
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
