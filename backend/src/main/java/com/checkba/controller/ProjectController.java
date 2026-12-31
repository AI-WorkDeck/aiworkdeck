// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.model.dto.ProjectCardDTO;
import com.checkba.model.dto.ProjectCreateRequest;
import com.checkba.model.entity.Project;
import com.checkba.service.LocalProjectService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ProjectService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/projects")
public class ProjectController {

    /** 插件懒建项目的固定名称 */

    private final ProjectService projectService;
    private final ProjectMemberService projectMemberService;
    private final com.checkba.service.LocalProjectService localProjectService;
    private final com.checkba.storage.ProjectStorageResolver storageResolver;

    /**
     * 插件归档绑定（dev-board#297）。可选注入而非构造器参数：既有测试手工 new 本控制器时不受牵连，
     * null 即绑定功能整体关闭（/my 不过滤、ensure-addin-link 报未开放）。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.addin.AddinProjectLinkService addinProjectLinkService;

    /**
     * 「把本机文件夹挂成项目」只在单机桌面版成立——那里的「服务器」就是用户自己的电脑，
     * 读自己的磁盘正是这个功能的意义。共享/云端部署里它等于把任意绝对路径交给任意租户当项目根
     * （/etc、别家事务所的数据目录、应用自身的配置与 plugins 目录），故默认关闭，
     * 仅 desktop profile 打开（security.admin.allow-all-users 的同类开关）。
     */
    @Value("${security.local-folder-projects.enabled:false}")
    private boolean localFolderProjectsEnabled;

    /**
     * 协作事件（spec 2026-09-14 §2.3）：案件库侧「案卷被放进来了」那一条。可选注入，
     * 理由同上面的 addinProjectLinkService——既有测试手工 new 本控制器，null 即不记事件。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.version.cloud.CollabEventService collabEventService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.DeviceTokenService deviceTokenService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.version.WorkSessionService workSessionService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ProjectCreationPolicy projectCreationPolicy;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.audit.FirmAuditLog firmAudit;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ProjectCleanupService cleanups;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.repository.TencentMeetingRecordRepository tencentMeetings;

    public ProjectController(ProjectService projectService, ProjectMemberService projectMemberService,
                             com.checkba.service.LocalProjectService localProjectService,
                             com.checkba.storage.ProjectStorageResolver storageResolver) {
        this.projectService = projectService;
        this.projectMemberService = projectMemberService;
        this.localProjectService = localProjectService;
        this.storageResolver = storageResolver;
    }

    @PostMapping
    public Project createProject(
            @RequestBody ProjectCreateRequest request,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new IllegalArgumentException("请先登录");
        }
        if (projectCreationPolicy != null) {
            projectCreationPolicy.assertRoleAllowedIfPresent(userId);
        }
        var replay = projectService.findCreatedByRequestId(request, userId);
        if (replay.isPresent()) return replay.get();
        Project project = projectService.createProject(request, userId);
        recordSharedIfFromDesktop(project, sessionId, userId);
        return project;
    }

    /**
     * 「{谁} 把案卷放进了案件库」。
     *
     * <p>判据是<b>这次建项目用的是设备令牌</b>：案件库侧的项目只有一条来路——桌面端
     * {@code CloudSyncService.shareToCloud} 带着设备令牌调本端点。刻意不挂在
     * {@code prepare-remote} 上（那条看着更像「共享」）：{@code cloneFromCloud} 也调它，
     * 每有一位同事取回一份，历史里就会多出一条「他把案卷放进了案件库」。
     */
    private void recordSharedIfFromDesktop(Project project, String sessionId, Long userId) {
        if (collabEventService == null || deviceTokenService == null || project == null) return;
        if (sessionId == null
                || !sessionId.startsWith(com.checkba.service.DeviceTokenService.TOKEN_PREFIX)) {
            return;
        }
        var who = deviceTokenService.resolve(sessionId);
        collabEventService.record(com.checkba.version.cloud.CollabEvent.Kind.SHARED,
                project.getId(), userId, who == null ? null : who.tokenId(),
                project.getName() == null ? null : Map.of("name", project.getName()));
    }

    /** Compatibility endpoint: plugins and chat now share the typed default workspace. */
    @PostMapping("/ensure-addin-default")
    public Map<String, Object> ensureAddinDefaultProject(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) throw new IllegalArgumentException(com.checkba.service.LangText.of("请先登录", "Please sign in first"));
        var ensured = projectService.ensureScratchProject(userId);
        Project project = ensured.project();
        return Map.of("created", ensured.created(), "project", Map.of(
                "id", project.getId(), "name", project.getName(), "projectType", project.getProjectType(), "isDefault", true));
    }

    /**
     * IDE 化本地文件夹项目：打开/新建本地文件夹作为项目。
     * body: { localRoot: 绝对路径, createFolder: 是否先建目录, name: 可选项目名, openFileName: 可选，随后要打开的根级文件名 }
     * 同一 localRoot 重复打开返回既有项目（reused=true），并幂等重扫导入。
     */
    @PostMapping("/open-local")
    public Map<String, Object> openLocalFolder(
            @RequestBody Map<String, Object> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new IllegalArgumentException("请先登录");
        }
        if (!localFolderProjectsEnabled) {
            throw new IllegalArgumentException(com.checkba.service.LangText.of("当前部署未开放「打开本机文件夹」功能", "This deployment does not support opening a local folder"));
        }
        LocalProjectService.OpenLocalResult r;
        try {
            r = FileWork.run(() -> localProjectService.openLocalFolder(
                    (String) body.get("localRoot"),
                    Boolean.TRUE.equals(body.get("createFolder")),
                    (String) body.get("name"),
                    (String) body.get("openFileName"),
                    userId, Boolean.TRUE.equals(body.get("allowNested"))));
        } catch (LocalProjectService.NestedFolderConfirmationRequired e) {
            return Map.of("code", 0, "data", Map.of(
                    "requiresNestedConfirmation", true, "overlappingProjectNames", e.projectNames()));
        }
        Map<String, Object> data = new HashMap<>();
        data.put("projectId", r.project().getId());
        data.put("name", r.project().getName());
        data.put("reused", r.reused());
        data.put("openFileId", r.openFileId());
        data.put("importedCount", r.importedCount());
        data.put("truncated", r.truncated());
        data.put("truncatedCount", r.truncatedCount());
        data.put("truncatedCountCapped", r.truncatedCountCapped());
        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        result.put("data", data);
        return result;
    }

    @PostMapping("/open-local-file")
    public Map<String, Object> openLocalFile(@RequestBody Map<String, Object> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) throw new IllegalArgumentException("请先登录");
        if (!localFolderProjectsEnabled) {
            throw new IllegalArgumentException(com.checkba.service.LangText.of(
                    "当前部署未开放打开本机文件功能", "This deployment does not support opening local files"));
        }
        LocalProjectService.OpenLocalFileResult r = localProjectService.openLocalFile((String) body.get("path"), userId);
        return Map.of("code", 0, "data", Map.of("projectId", r.project().getId(),
                "projectType", r.project().getProjectType(), "file", r.file(), "reused", r.reused()));
    }

    /**
     * 项目物理根目录（「在 Finder 中显示」用）。托管项目也有物理目录，一样可用。
     */
    @GetMapping("/{id}/local-path")
    public Map<String, Object> getLocalPath(
            @PathVariable Long id,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new IllegalArgumentException("请先登录");
        }
        if (!projectMemberService.hasReadPermission(id, userId) || projectMemberService.isClient(id, userId)) {
            throw new IllegalArgumentException(com.checkba.service.LangText.of("无权访问此项目", "You do not have access to this project"));
        }
        java.nio.file.Path root = storageResolver.projectRoot(id);
        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        result.put("data", Map.of(
                "path", root.toString(),
                "exists", java.nio.file.Files.isDirectory(root),
                "isLocalRoot", storageResolver.hasLocalRoot(id)));
        return result;
    }

    /** Hand-built instances in older tests have none. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.account.ProjectHandoverService handover;

    /** The project's own fields with, beside them, who may give it a new owner and what its owner asks of this person (dev-board#2715). */
    public record Details(@com.fasterxml.jackson.annotation.JsonUnwrapped Project project,
                          @com.fasterxml.jackson.annotation.JsonUnwrapped com.checkba.service.account.ProjectHandoverService.Standing owner,
                          @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                          com.checkba.service.account.ProjectHandoverService.Asked handoverInvitation) {}

    @GetMapping("/{id}")
    public Details getProject(
            @PathVariable Long id,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        // 越权校验：此前无鉴权，可枚举任意项目元数据
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new IllegalArgumentException("请先登录");
        }
        if (!projectMemberService.hasReadPermission(id, userId)) {
            throw new IllegalArgumentException(com.checkba.service.LangText.of("无权访问此项目", "You do not have access to this project"));
        }
        Project project = projectService.getProject(id);
        var owner = handover == null ? null : handover.standing(id, userId);
        if (!projectMemberService.isClient(id, userId)) return new Details(project, owner, handover == null ? null : handover.askedOf(id, userId));
        // 客户不看律师电脑上的文件夹位置；返回副本，不改受管实体
        Project shown = new Project();
        org.springframework.beans.BeanUtils.copyProperties(project, shown);
        shown.setLocalRoot(null);
        return new Details(shown, owner, null);
    }

    /**
     * 重命名项目
     */
    @PutMapping("/{id}")
    public Project updateProject(
            @PathVariable Long id,
            @RequestBody Map<String, String> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new IllegalArgumentException("请先登录");
        }
        
        Project project = projectService.getProject(id);
        if (!project.getUserId().equals(userId)) {
            throw new IllegalArgumentException(com.checkba.service.LangText.of("无权修改此项目", "You do not have permission to modify this project"));
        }

        String newName = body.get("name");
        return projectService.updateProjectName(id, newName);
    }

    /**
     * 获取当前用户的项目列表
     */
    @GetMapping("/my")
    public List<ProjectCardDTO> getMyProjects(@RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new IllegalArgumentException("请先登录");
        }
        // 归档绑定的影子项目滤掉（dev-board#297）：界面上这份工作显示为「选中了那个桌面项目」，
        // 不在「我的项目」里重复出现一个同名云项目。桌面端 link 表恒空，无副作用。
        return filterLinkedShadows(projectService.getUserProjectCardDTOs(userId), userId);
    }

    private List<ProjectCardDTO> filterLinkedShadows(List<ProjectCardDTO> cards, Long userId) {
        if (addinProjectLinkService == null || cards.isEmpty()) {
            return cards;
        }
        java.util.Set<Long> linked = addinProjectLinkService.linkedCloudProjectIds(userId);
        if (linked.isEmpty()) {
            return cards;
        }
        return cards.stream().filter(c -> !linked.contains(c.getId()))
                .collect(java.util.stream.Collectors.toList());
    }

    /**
     * 插件归档绑定（dev-board#297）：选中远程设备分组的桌面项目 = find-or-create 云端影子
     * 容器项目并建立映射。body {deviceId, projectKey, name}；返回该映射（含影子项目 id）。
     */
    @PostMapping("/ensure-addin-link")
    public Map<String, Object> ensureAddinLink(
            @RequestBody Map<String, String> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new IllegalArgumentException("请先登录");
        }
        if (addinProjectLinkService == null) {
            throw new IllegalArgumentException(com.checkba.service.LangText.of(
                    "当前部署未开放插件归档绑定", "This deployment does not support add-in archive binding"));
        }
        com.checkba.model.entity.AddinProjectLink link = addinProjectLinkService.ensureLink(
                userId, body.get("deviceId"), body.get("projectKey"), body.get("name"));
        Map<String, Object> result = new HashMap<>();
        result.put("projectId", link.getCloudProjectId());
        result.put("deviceId", link.getDeviceId());
        result.put("projectKey", link.getProjectKey());
        return result;
    }

    /**
     * 当前用户的全部归档绑定（裸数组）：插件端重建本地「影子项目 ↔ 桌面项目」映射用
     * （Office 清 webview 缓存后 localStorage 会丢，映射的权威源在服务端）。
     */
    @GetMapping("/addin-links")
    public List<Map<String, Object>> listAddinLinks(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new IllegalArgumentException("请先登录");
        }
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        if (addinProjectLinkService == null) {
            return out;
        }
        for (com.checkba.model.entity.AddinProjectLink link : addinProjectLinkService.listLinks(userId)) {
            Map<String, Object> m = new HashMap<>();
            m.put("projectId", link.getCloudProjectId());
            m.put("deviceId", link.getDeviceId());
            m.put("projectKey", link.getProjectKey());
            out.add(m);
        }
        return out;
    }

    /**
     * 删除确认框要写明的、别处问不到的内容（dev-board#3020）：插件给这个案卷存的评估材料，
     * 以及只归在这个案卷下、不在录音列表里的腾讯会议逐字稿（dev-board#3032）。
     */
    @GetMapping("/{id}/also-deleted")
    public Map<String, Object> alsoDeleted(
            @PathVariable Long id,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) throws java.io.IOException {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) throw new IllegalArgumentException(com.checkba.service.LangText.of("请先登录", "Please sign in first"));
        if (!projectService.getProject(id).getUserId().equals(userId)) {
            throw new IllegalArgumentException(com.checkba.service.LangText.of("无权删除此项目", "You do not have permission to delete this project"));
        }
        boolean assessments = !com.checkba.service.plugin.PluginCaseFiles.assessments(com.checkba.brand.BrandConfig.get().dataDir(), id).isEmpty();
        return Map.of("code", 0, "data", Map.of("assessments", assessments,
                "transcripts", tencentMeetings != null && tencentMeetings.existsByProjectId(id)));
    }

    /**
     * 删除项目
     */
    @DeleteMapping("/{id}")
    public Map<String, Object> deleteProject(
            @PathVariable Long id,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new IllegalArgumentException("请先登录");
        }

        Project project = projectService.getProject(id);
        // 检查权限：只有项目创建者可以删除
        if (!project.getUserId().equals(userId)) {
            throw new IllegalArgumentException(com.checkba.service.LangText.of("无权删除此项目", "You do not have permission to delete this project"));
        }
        // 助理自有工作区随助理走，不能当项目删（dev-board#2588）
        if (project.isAssistantWorkspace()) {
            throw new IllegalArgumentException(com.checkba.service.LangText.of("这是助理的对话记录，不能当项目删除；不需要这个助理时，请删除助理。",
                    "This holds an assistant's conversations and can't be deleted as a project. If you no longer need the assistant, delete the assistant."));
        }

        projectService.deleteProject(id);
        // Only the owner gets here, so this lands in the firm of the case; numbers only, no name of the case (dev-board#3020).
        if (firmAudit != null) firmAudit.record(com.checkba.service.audit.FirmAuditLog.event("DATA", "PROJECT_DELETED")
                .actor(userId).project(id).target("PROJECT", id, null));

        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        result.put("message", com.checkba.service.LangText.of("删除成功", "Deleted successfully"));
        // 插件替它存在本机的那一份这会儿删不掉时如实说，稍后会接着删（dev-board#3032）
        if (cleanups != null) result.put("data", Map.of("pluginFilesLater", cleanups.pluginFilesLeft(id)));
        return result;
    }

    @PostMapping("/scratch")
    public ResponseEntity<?> getOrCreateScratchProject(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of(
                    "code", 401,
                    "message", com.checkba.service.LangText.of("请先登录", "Please sign in first")
            ));
        }
        Project scratch = projectService.getOrCreateScratchProject(userId);
        return ResponseEntity.ok(Map.of("code", 0, "data", scratch));
    }

    @PostMapping("/{id}/promote")
    public ResponseEntity<?> promoteScratchProject(
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, String> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of(
                    "code", 401,
                    "message", com.checkba.service.LangText.of("请先登录", "Please sign in first")
            ));
        }
        try {
            String name = body != null ? body.get("name") : null;
            String projectType = body != null ? body.get("projectType") : null;
            Project promoted = projectService.promoteScratchProject(id, name, projectType, userId);
            return ResponseEntity.ok(Map.of("code", 0, "data", promoted));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("code", 400, "message", e.getMessage()));
        }
    }

    @GetMapping("/exit-projects")
    public Map<String, List<Long>> exitProjects(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) throw new IllegalArgumentException(com.checkba.service.LangText.of("请先登录", "Please sign in first"));
        if (workSessionService == null) return Map.of("projectIds", List.of());
        java.util.Set<Long> changed = workSessionService.sessionChangedProjectIds();
        java.time.LocalDateTime startedAt = workSessionService.sessionStartedAt();
        List<Long> ids = filterLinkedShadows(projectService.getUserProjectCardDTOs(userId), userId).stream()
                .filter(card -> changed.contains(card.getId()) || (card.getLastActivityAt() != null
                        && !card.getLastActivityAt().isBefore(startedAt)))
                .map(com.checkba.model.dto.ProjectCardDTO::getId)
                .toList();
        return Map.of("projectIds", ids);
    }

    private Long getUserIdFromSession(String sessionId) {
        return AuthController.getUserIdFromSession(sessionId);
    }
}

