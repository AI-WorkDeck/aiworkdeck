// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.util.LogSafe;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.Tag;
import com.checkba.model.dto.ProjectFileBatchRequest;
import com.checkba.exception.UnauthorizedException;
import com.checkba.service.FileTagService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ProjectMemberService;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 项目文件管理控制器
 */
@RestController
@RequestMapping("/api/projects/{projectId}/files")
@RequiredArgsConstructor
@lombok.extern.slf4j.Slf4j
public class ProjectFileController {

    private final ProjectFileService projectFileService;
    private final ProjectMemberService projectMemberService;
    private final com.checkba.service.ProjectFileAccessService fileAccess;
    private final FileTagService fileTagService;
    /** 导入本机文件后的后置钩子，与 FileController.uploadFile 上传完成时同源。 */
    private final com.checkba.service.ai.ProjectRagService projectRagService;
    private final com.checkba.service.ai.AutoTaggingService autoTaggingService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ProjectFilePdfService projectFilePdfService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.LocalRootWatchService localRootWatchService;

    void setLocalRootWatchServiceForTest(com.checkba.service.LocalRootWatchService localRootWatchService) {
        this.localRootWatchService = localRootWatchService;
    }

    /** {@link FileWork}, plus the registration of the written files that a watched folder still owes afterwards. */
    private <T> T fileWork(Long projectId, java.util.function.Supplier<T> work) {
        return FileWork.run(() -> {
            try {
                return work.get();
            } finally {
                // Asked for before the request stops counting, so that there is no gap between the two.
                if (localRootWatchService != null) localRootWatchService.reconcileSoon(projectId);
            }
        });
    }

    void setProjectFilePdfServiceForTest(com.checkba.service.ProjectFilePdfService projectFilePdfService) {
        this.projectFilePdfService = projectFilePdfService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ProjectFileCleanCopyService cleanCopyService;

    void setCleanCopyServiceForTest(com.checkba.service.ProjectFileCleanCopyService cleanCopyService) {
        this.cleanCopyService = cleanCopyService;
    }

    /**
     * 单机模式判别位。import-local 让调用方指名服务器磁盘上的绝对路径，
     * 只有「服务器就是用户这台电脑」时才成立，故仅 desktop profile 打开。
     */
    @org.springframework.beans.factory.annotation.Value("${security.local-mode:false}")
    private boolean localMode;

    /**
     * 按相对路径解析 fileId（计划审阅 dev-board#1022）：历史回放没有 artifact saved 事件，
     * 前端取对话里「已保存到项目文件：」那行的路径来反查。
     * GET /api/projects/{projectId}/files/resolve?path=AI 助手文件/<会话夹>/<名>.md
     */
    @GetMapping("/resolve")
    public ResponseEntity<?> resolveByPath(
            @PathVariable Long projectId,
            @RequestParam("path") String path,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new UnauthorizedException("请先登录");
        }
        checkFileTreeAccess(projectId, userId);
        return projectFileService.resolveByRelativePath(projectId, path)
                .<ResponseEntity<?>>map(f -> ResponseEntity.ok(Map.of(
                        "fileId", f.getId(),
                        "name", f.getName(),
                        "parentId", f.getParentId() == null ? 0L : f.getParentId())))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * 获取文件列表（指定父文件夹）
     * GET /api/projects/{projectId}/files?parentId=xxx
     * GET /api/projects/{projectId}/files?tree=true 获取完整文件树
     * GET /api/projects/{projectId}/files?ids=1,2 仅获取指定存活文件，不加载标签
     */
    @GetMapping
    public ResponseEntity<?> getFiles(
            @PathVariable Long projectId,
            @RequestParam(required = false) Long parentId,
            @RequestParam(required = false) Boolean tree,
            @RequestParam(required = false) String ids,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new UnauthorizedException("请先登录");
        }
        
        checkFileTreeAccess(projectId, userId);

        // 恢复标签只需少量文件；参数校验放在权限闸后，空列表不能退回整棵树。
        if (ids != null) {
            if (ids.isBlank()) return ResponseEntity.ok(Collections.emptyList());
            String[] values = ids.split(",", -1);
            if (values.length > 200) {
                return ResponseEntity.badRequest().body(Map.of("code", 400, "message",
                        com.checkba.service.LangText.of("一次最多查询 200 个文件", "At most 200 file IDs are allowed")));
            }
            List<Long> fileIds = new ArrayList<>(values.length);
            try {
                for (String value : values) {
                    long id = Long.parseLong(value.trim());
                    if (id <= 0) throw new NumberFormatException();
                    fileIds.add(id);
                }
            } catch (NumberFormatException e) {
                return ResponseEntity.badRequest().body(Map.of("code", 400, "message",
                        com.checkba.service.LangText.of("文件 ID 必须为正整数", "File IDs must be positive integers")));
            }
            return ResponseEntity.ok(projectFileService.getFilesByIds(projectId, fileIds));
        }

        // 如果请求完整文件树
        List<ProjectFile> files;
        if (Boolean.TRUE.equals(tree)) {
            files = projectFileService.getFileTree(projectId);
        } else {
            // 否则返回指定父文件夹下的文件
            files = projectFileService.getFilesByParent(projectId, parentId);
        }
        
        // Populate tags
        if (!files.isEmpty()) {
            Map<Long, List<Tag>> tagsMap = fileTagService.getTagsByFileIds(files.stream().map(ProjectFile::getId).collect(Collectors.toList()));
            files.forEach(f -> f.setTags(tagsMap.getOrDefault(f.getId(), Collections.emptyList())));
        }
        
        return ResponseEntity.ok(files);
    }
    
    @ExceptionHandler(com.checkba.service.ProjectFileAccessService.FileAccessDeniedException.class)
    public ResponseEntity<Map<String, Object>> onFileAccessDenied(
            com.checkba.service.ProjectFileAccessService.FileAccessDeniedException e) {
        return ResponseEntity.status(403).body(Map.of("code", 403, "message", e.getMessage()));
    }

    @GetMapping("/{fileId}/access")
    public Map<String, Object> getFileAccess(@PathVariable Long projectId, @PathVariable Long fileId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) throw new UnauthorizedException("请先登录");
        checkFileInProject(fileId, projectId);
        ProjectFile file = projectFileService.getFile(fileId);
        fileAccess.requireRead(file, userId);
        return Map.of("code", 0, "data", Map.of("fileId", fileId, "clientVisible", file.getClientVisible(),
                "canManageAccess", fileAccess.canManageAccess(file, userId)));
    }

    @PutMapping("/{fileId}/access")
    public ResponseEntity<Map<String, Object>> updateFileAccess(@PathVariable Long projectId,
            @PathVariable Long fileId, @RequestBody Map<String, Object> request,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) throw new UnauthorizedException("请先登录");
        if (!projectMemberService.hasReadPermission(projectId, userId)) throw new com.checkba.service.ProjectFileAccessService.FileAccessDeniedException();
        checkFileInProject(fileId, projectId);
        if (!(request.get("clientVisible") instanceof Boolean visible)) {
            return ResponseEntity.badRequest().body(Map.of("code", 400, "message", com.checkba.service.LangText.of("clientVisible 必须为布尔值", "clientVisible must be a boolean")));
        }
        ProjectFile file = fileAccess.setClientVisible(projectFileService.getFile(fileId), userId, visible);
        return ResponseEntity.ok(Map.of("code", 0, "data", Map.of("fileId", fileId,
                "clientVisible", file.getClientVisible(), "canManageAccess", fileAccess.canManageAccess(file, userId))));
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.UserActivityLogService activityLog;

    void setActivityLogForTest(com.checkba.service.UserActivityLogService activityLog) { this.activityLog = activityLog; }

    /** Set or undo 「不给 AI 看」 (dev-board#2801): body {aiBlocked: boolean, redactedFileId?: number}. */
    @PutMapping("/{fileId}/ai-access")
    public ResponseEntity<Map<String, Object>> updateAiAccess(@PathVariable Long projectId,
            @PathVariable Long fileId, @RequestBody Map<String, Object> request,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        if (!com.checkba.service.AiBlockedFeature.on()) { // switched off for this release: no new marks (dev-board#2801)
            return ResponseEntity.status(404).body(Map.of("code", 404, "message", com.checkba.service.LangText.of("不支持这个操作", "This operation is not supported")));
        }
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) throw new UnauthorizedException("请先登录");
        if (!projectMemberService.hasReadPermission(projectId, userId)) throw new com.checkba.service.ProjectFileAccessService.FileAccessDeniedException();
        checkFileInProject(fileId, projectId);
        Object copy = request.get("redactedFileId");
        if (!(request.get("aiBlocked") instanceof Boolean blocked) || (copy != null && !(copy instanceof Integer) && !(copy instanceof Long))) {
            return ResponseEntity.badRequest().body(Map.of("code", 400, "message", com.checkba.service.LangText.of("aiBlocked 必须为布尔值", "aiBlocked must be a boolean")));
        }
        ProjectFile file = fileAccess.setAiBlocked(projectFileService.getFile(fileId), userId, blocked, copy == null ? null : ((Number) copy).longValue());
        if (activityLog != null) {
            activityLog.logActivity(userId, blocked ? "file_ai_block" : "file_ai_allow", fileId, file.getName(), null, null, projectId);
        }
        if (projectRagService != null) projectRagService.refreshProjectKnowledge(String.valueOf(projectId));
        return ResponseEntity.ok(Map.of("code", 0, "data", Map.of("fileId", fileId, "aiBlocked", Boolean.TRUE.equals(file.getAiBlocked()))));
    }

    private void checkFileTreeAccess(Long projectId, Long userId) {
         if (!projectMemberService.hasReadPermission(projectId, userId)) {
              throw new IllegalArgumentException(com.checkba.service.LangText.of("无权访问该项目", "You do not have access to this project"));
         }
         if (fileAccess.isClient(projectId, userId)) {
             throw new IllegalArgumentException(com.checkba.service.LangText.of("客户无权访问资源管理器", "Clients do not have access to the Explorer"));
         }
    }

    /**
     * 写操作的权限闸。checkFileTreeAccess 只要求读权限，而 READ_ONLY 等非
     * ADMIN/PARTICIPANT 角色本就只该浏览：此前增删改（含彻底删除）全部只过读权限闸，
     * 只读成员可销毁整个项目的文档。语义与 extractArchive、CloudController.requireWriteMember 一致。
     */
    private void checkFileWriteAccess(Long projectId, Long userId) {
        checkFileTreeAccess(projectId, userId);
        if (!projectMemberService.hasWritePermission(projectId, userId)) {
            throw new IllegalArgumentException(com.checkba.service.LangText.of("无权修改该项目的文件", "You do not have permission to modify files in this project"));
        }
    }

    /** 删除类操作：与写权限相同，但案卷没有负责人时仍可清理（dev-board#2715）。 */
    private void checkFileCleanupAccess(Long projectId, Long userId) {
        checkFileTreeAccess(projectId, userId);
        if (!projectMemberService.hasCleanupPermission(projectId, userId)) {
            throw new IllegalArgumentException(com.checkba.service.LangText.of("无权修改该项目的文件", "You do not have permission to modify files in this project"));
        }
    }

    /**
     * 校验目标文件确实属于当前 projectId，防止越权操作他人项目的文件（IDOR）。
     * checkFileTreeAccess 只校验用户是 URL 中 projectId 的成员；按全局 fileId 操作的接口
     * 若不校验归属，成员可传入他人项目的 fileId 进行读/写/删。
     */
    private void checkFileInProject(Long fileId, Long projectId) {
        ProjectFile file = projectFileService.getFile(fileId); // 文件不存在会抛异常
        if (!projectId.equals(file.getProjectId())) {
            throw new IllegalArgumentException(com.checkba.service.LangText.of("文件不属于该项目", "This file does not belong to this project"));
        }
    }

    /**
     * 校验创建/移动时指定的父目录：必须是本项目内未删除的文件夹（parentId 为空表示根目录）。
     * 此前 parentId 完全不校验：前端对话框/拖拽目标缓存的目录 id 若在提交前被另一端软删除，
     * 新节点仍会以 isDeleted=false 挂到已删除的父目录下，接口返回 200 看着成功，
     * 但 getFileTree/getFilesByParent 只取 isDeleted=false 的行，永远拼不出它的路径，
     * 节点在所有树视图里凭空消失。跨项目 parentId 同理。
     */
    private void checkParentFolder(Long parentId, Long projectId) {
        if (parentId == null) {
            return;
        }
        ProjectFile parent = projectFileService.getFile(parentId); // 不存在会抛异常
        if (!projectId.equals(parent.getProjectId())
                || !Boolean.TRUE.equals(parent.getIsFolder())
                || Boolean.TRUE.equals(parent.getIsDeleted())) {
            throw new IllegalArgumentException(com.checkba.service.LangText.of(
                    "目标文件夹不存在或已被删除", "The target folder does not exist or has been deleted"));
        }
    }

    /**
     * 创建文件夹
     * POST /api/projects/{projectId}/files/folder
     */
    @PostMapping("/folder")
    public ProjectFile createFolder(
            @PathVariable Long projectId,
            @RequestBody CreateFolderRequest request,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new UnauthorizedException("请先登录");
        }
        checkFileWriteAccess(projectId, userId);
        checkParentFolder(request.getParentId(), projectId);
        return projectFileService.createFolder(projectId, request.getParentId(), request.getName(), userId);
    }

    /**
     * 压缩包条目列表（预览）
     * GET /api/projects/{projectId}/files/{fileId}/archive/entries
     */
    @GetMapping("/{fileId}/archive/entries")
    public Map<String, Object> listArchiveEntries(
            @PathVariable Long projectId,
            @PathVariable Long fileId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new UnauthorizedException("请先登录");
        }
        checkFileTreeAccess(projectId, userId);
        checkFileInProject(fileId, projectId);
        List<Map<String, Object>> entries = projectFileService.listArchiveEntries(fileId);
        Map<String, Object> resp = new HashMap<>();
        resp.put("entries", entries);
        resp.put("total", entries.size());
        return resp;
    }

    @GetMapping("/{fileId}/archive/entry")
    @com.checkba.service.mobile.CloudMeteredDownload
    public ResponseEntity<byte[]> readArchiveEntry(
            @PathVariable Long projectId,
            @PathVariable Long fileId,
            @RequestParam("path") String path,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) throw new UnauthorizedException("请先登录");
        checkFileTreeAccess(projectId, userId);
        checkFileInProject(fileId, projectId);
        ProjectFileService.ArchiveEntryContent entry = projectFileService.readArchiveEntry(fileId, path);
        com.checkba.service.mobile.CloudDownloadContext.mark(userId,"archive:"+projectId+":"+fileId+":"+java.nio.file.Path.of(path).normalize());
        String name = entry.name().toLowerCase(java.util.Locale.ROOT);
        // Use an explicit passive-media allowlist: HTML/SVG/XML must never execute at the API origin.
        String extension = name.substring(name.lastIndexOf('.') + 1);
        String mediaType = switch (extension) {
            case "jpg", "jpeg" -> "image/jpeg";
            case "png" -> "image/png";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            case "bmp" -> "image/bmp";
            case "avif" -> "image/avif";
            case "pdf" -> "application/pdf";
            case "mp3" -> "audio/mpeg";
            case "m4a" -> "audio/mp4";
            case "wav" -> "audio/wav";
            case "mp4" -> "video/mp4";
            case "webm" -> "video/webm";
            case "txt", "md", "csv", "json", "log" -> "text/plain;charset=UTF-8";
            default -> "application/octet-stream";
        };
        return ResponseEntity.ok()
                .header("Content-Type", mediaType)
                .header("Content-Disposition", org.springframework.http.ContentDisposition.attachment()
                        .filename(entry.name(), java.nio.charset.StandardCharsets.UTF_8).build().toString())
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", "sandbox; default-src 'none'")
                .header("Cache-Control", "private, no-store")
                .contentLength(entry.bytes().length)
                .body(entry.bytes());
    }

    @PostMapping("/{fileId}/archive/import-entry")
    public ProjectFile importArchiveEntry(
            @PathVariable Long projectId,
            @PathVariable Long fileId,
            @RequestBody ImportArchiveEntryRequest request,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) throw new UnauthorizedException("请先登录");
        checkFileWriteAccess(projectId, userId);
        checkFileInProject(fileId, projectId);
        Long parentId = request.getParentId();
        if (Long.valueOf(0L).equals(parentId)) parentId = null;
        checkParentFolder(parentId, projectId);
        return projectFileService.importArchiveEntry(projectId, fileId, request.getPath(), parentId, userId);
    }

    /**
     * 解压压缩包到其所在目录下的新文件夹
     * POST /api/projects/{projectId}/files/{fileId}/archive/extract
     */
    @PostMapping("/{fileId}/archive/extract")
    public ProjectFile extractArchive(
            @PathVariable Long projectId,
            @PathVariable Long fileId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new UnauthorizedException("请先登录");
        }
        checkFileTreeAccess(projectId, userId);
        checkFileInProject(fileId, projectId);
        // 解压会写入项目资源，要求写权限（读权限成员只能浏览条目）
        if (!projectMemberService.hasWritePermission(projectId, userId)) {
            throw new IllegalArgumentException(com.checkba.service.LangText.of("无权在该项目中解压文件", "You do not have permission to extract files in this project"));
        }
        return fileWork(projectId, () -> projectFileService.extractArchive(projectId, fileId, userId));
    }

    /**
     * 创建文件
     * POST /api/projects/{projectId}/files/file
     */
    @PostMapping("/file")
    public ProjectFile createFile(
            @PathVariable Long projectId,
            @RequestBody CreateFileRequest request,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new UnauthorizedException("请先登录");
        }
        checkFileWriteAccess(projectId, userId);
        checkParentFolder(request.getParentId(), projectId);
        // 存储键一律由服务端按 projectId + 目录结构生成：请求体里的 filePath 曾被原样落库，
        // 可指向他人项目的文件，再借这条记录下载/覆盖对方的文档。
        // wpsFileId 同理由服务端生成（dev-board#1035）：客户端传的一律忽略，免得撞号或冒用会话文件夹的标记
        // uniqueName：同名自动加序号，新文件不与任何已有文件（含回收站里的、磁盘上没登记的）共用存储路径
        if (request.isUniqueName()) {
            ProjectFile unique = projectFileService.createFile(projectId, request.getParentId(), request.getName(),
                    request.getFileType(), request.getFileSize(), null, projectFileService.generateWpsFileId(projectId),
                    userId, ProjectFileService.ConflictPolicy.RENAME);
            unique.setUniquePath(true);
            return unique;
        }
        ProjectFile created = projectFileService.createFile(
                projectId,
                request.getParentId(),
                request.getName(),
                request.getFileType(),
                request.getFileSize(),
                null,
                projectFileService.generateWpsFileId(projectId),
                userId
        );
        // 不带文件大小 = 工作台里的「新建空白」（上传 / 导入 / 截图都带大小）：记下来源，
        // 编辑器对创建者本人不开修订记录（dev-board#1910）。只认 Word，表格与演示没有修订之争。
        if (created != null && request.getFileSize() == null && "docx".equalsIgnoreCase(request.getFileType())) {
            projectFileService.markBlankDraft(created);
        }
        return created;
    }

    /** 欢迎页「先试一件事」的示例文件（全部虚构）。POST /api/projects/{projectId}/files/sample {kind: contract|scan, reuse?: 上次建的文件编号} */
    @PostMapping("/sample")
    public ProjectFile createSample(
            @PathVariable Long projectId,
            @RequestBody Map<String, String> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) throw new UnauthorizedException("请先登录");
        checkFileWriteAccess(projectId, userId);
        String reuse = body.get("reuse");
        return projectFileService.createSample(projectId, com.checkba.storage.SampleDocuments.of(body.get("kind")),
                reuse != null && reuse.matches("\\d{1,18}") ? Long.valueOf(reuse) : null,
                body.get("reuseName"), userId);
    }

    /** 已完成的 DOCX 比对稿一次性入库；绝不创建空白占位文件。 */
    @PostMapping(value = "/comparison", consumes = "multipart/form-data")
    public ResponseEntity<?> createComparison(
            @PathVariable Long projectId,
            @RequestParam Long baseFileId,
            @RequestParam Long revisedFileId,
            @RequestParam String baseSha256,
            @RequestParam String revisedSha256,
            @RequestPart("file") org.springframework.web.multipart.MultipartFile file,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) throws java.io.IOException {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) throw new UnauthorizedException("请先登录");
        checkFileWriteAccess(projectId, userId);
        try {
            ProjectFile created = projectFileService.createComparison(projectId, baseFileId,
                    revisedFileId, baseSha256, revisedSha256, file.getBytes(), userId);
            // 与普通上传完成后同源；service 返回时事务和最终字节已提交。
            java.util.concurrent.CompletableFuture.runAsync(() -> {
                try { projectRagService.refreshProjectKnowledgeIncremental(String.valueOf(projectId), created.getFilePath()); }
                catch (Exception e) { log.warn("比对稿索引失败 fileId={}", created.getId(), LogSafe.trace(e)); }
                try { autoTaggingService.autoTagFile(projectId, created.getId(), created.getFilePath(), userId); }
                catch (Exception e) { log.warn("比对稿自动标签失败 fileId={}", created.getId(), LogSafe.trace(e)); }
            });
            return ResponseEntity.ok(created);
        } catch (ProjectFileService.ComparisonSourceChangedException e) {
            return ResponseEntity.status(409).body(Map.of("code", -1, "reason", "SOURCE_CHANGED",
                    "message", e.getMessage()));
        }
    }

    /**
     * 从本机绝对路径导入进项目（桌面端「拖入资源管理器 = 复制进项目目录」，dev-board#409）。
     * POST /api/projects/{projectId}/files/import-local  body: { sourcePath, parentId }
     *
     * <p>只在单机模式（{@code security.local-mode=true}）开放。这条接口让调用方指名一个
     * 服务器上的绝对路径去读，只有在「服务器就是用户自己这台电脑」时才成立——local-mode
     * 由 {@code LocalModeLoopbackGuard} 强制绑回环、{@code LocalModeAccessFilter} 逐请求
     * 校验来源，请求只可能来自本机。团队服务器上开着它，等于让任意成员把服务器磁盘上的
     * 任意文件复制进自己的项目（同 open-local 那道闸的理由）。
     *
     * <p>{@code sourcePath} 可以是一个普通文件，也可以是一个目录（资源管理器收整个文件夹
     * 的拖入）：目录会连同子目录整棵复制进来，树里的符号链接与特殊文件跳过并计数。
     *
     * <p>返回体：
     * <pre>
     * {
     *   "data": &lt;ProjectFile&gt;,    // 顶层创建出来的行：导入文件时是文件行，导入目录时是那个文件夹行
     *   "importedFileCount": int,  // 本次真正复制进来的文件数（不含文件夹）
     *   "skippedCount": int        // 树里被跳过的条目数（符号链接、特殊文件、读不到的条目）
     * }
     * </pre>
     *
     * <p>后置钩子（RAG 增量索引 + 自动打标签）对<b>每一个</b>导入的文件各跑一次，与
     * {@code FileController.uploadFile} 上传完成时完全一致。
     */
    @PostMapping("/import-local")
    public Map<String, Object> importLocal(
            @PathVariable Long projectId,
            @RequestBody ImportLocalRequest request,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new UnauthorizedException("请先登录");
        }
        if (!localMode) {
            throw new IllegalArgumentException(com.checkba.service.LangText.of(
                    "当前部署不支持从本机路径导入文件", "This deployment does not support importing files from a local path"));
        }
        checkFileWriteAccess(projectId, userId);
        checkParentFolder(request.getParentId(), projectId);

        ProjectFileService.ImportLocalResult result = fileWork(projectId, () -> projectFileService.importLocalPath(
                projectId, request.getParentId(), request.getSourcePath(), userId));

        // 与上传完成后同一套异步钩子（同步跑会把大文档的索引耗时挂在这次请求上）。
        // 导入目录时一次可能进来几百个文件，用一条异步任务顺序跑完，不按文件数铺线程。
        final List<ProjectFile> importedFiles = List.copyOf(result.getImportedFiles());
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            for (ProjectFile imported : importedFiles) {
                String storagePath = imported.getFilePath();
                try {
                    projectRagService.refreshProjectKnowledgeIncremental(String.valueOf(projectId), storagePath);
                } catch (Exception e) {
                    log.error("导入本机文件后 RAG 索引失败: fileId={}", imported.getId(), LogSafe.trace(e));
                }
                try {
                    autoTaggingService.autoTagFile(projectId, imported.getId(), storagePath, userId);
                } catch (Exception e) {
                    log.error("导入本机文件后自动打标签失败: fileId={}", imported.getId(), LogSafe.trace(e));
                }
            }
        });

        Map<String, Object> response = new HashMap<>();
        response.put("data", result.getRoot());
        response.put("importedFileCount", importedFiles.size());
        response.put("skippedCount", result.getSkippedCount());
        return response;
    }

    /**
     * 重命名文件或文件夹
     * PUT /api/projects/{projectId}/files/{fileId}/rename
     */
    @PutMapping("/{fileId}/rename")
    public ProjectFile rename(
            @PathVariable Long projectId,
            @PathVariable Long fileId,
            @RequestBody RenameRequest request,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new UnauthorizedException("请先登录");
        }
        checkFileWriteAccess(projectId, userId);
        checkFileInProject(fileId, projectId);
        return projectFileService.rename(fileId, request.getName(), userId);
    }

    /**
     * 删除文件或文件夹
     * DELETE /api/projects/{projectId}/files/{fileId}
     */
    @DeleteMapping("/{fileId}")
    public Map<String, Object> delete(
            @PathVariable Long projectId,
            @PathVariable Long fileId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new UnauthorizedException("请先登录");
        }
        checkFileCleanupAccess(projectId, userId);
        checkFileInProject(fileId, projectId);
        projectFileService.deleteByHand(fileId, userId);
        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        result.put("message", com.checkba.service.LangText.of("删除成功", "Deleted successfully"));
        return result;
    }

    /**
     * 批量删除文件或文件夹（支持文件夹递归删除）
     * POST /api/projects/{projectId}/files/batch/delete
     */
    @PostMapping("/batch/delete")
    public Map<String, Object> batchDelete(
            @PathVariable Long projectId,
            @RequestBody ProjectFileBatchRequest request,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new UnauthorizedException("请先登录");
        }
        checkFileCleanupAccess(projectId, userId);
        fileWork(projectId, () -> { projectFileService.batchDelete(projectId, request, userId); return null; });
        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        result.put("message", com.checkba.service.LangText.of("删除成功", "Deleted successfully"));
        result.put("data", new HashMap<>());
        return result;
    }

    /**
     * 批量移动文件或文件夹（支持文件夹递归移动：同步更新子文件 filePath 并移动物理文件）
     * POST /api/projects/{projectId}/files/batch/move
     */
    @PostMapping("/batch/move")
    public Map<String, Object> batchMove(
            @PathVariable Long projectId,
            @RequestBody ProjectFileBatchRequest request,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new UnauthorizedException("请先登录");
        }
        checkFileWriteAccess(projectId, userId);
        List<ProjectFile> moved = fileWork(projectId, () -> projectFileService.batchMove(projectId, request, userId));
        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        result.put("message", com.checkba.service.LangText.of("移动成功", "Moved successfully"));
        Map<String, Object> data = new HashMap<>();
        data.put("files", moved);
        result.put("data", data);
        return result;
    }

    /**
     * 批量复制文件或文件夹（支持文件夹递归复制：同步复制物理文件）
     * POST /api/projects/{projectId}/files/batch/copy
     */
    @PostMapping("/batch/copy")
    public Map<String, Object> batchCopy(
            @PathVariable Long projectId,
            @RequestBody ProjectFileBatchRequest request,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new UnauthorizedException("请先登录");
        }
        checkFileWriteAccess(projectId, userId);
        List<ProjectFile> created = fileWork(projectId, () -> projectFileService.batchCopy(projectId, request, userId));
        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        result.put("message", com.checkba.service.LangText.of("复制成功", "Copied successfully"));
        Map<String, Object> data = new HashMap<>();
        data.put("files", created);
        result.put("data", data);
        return result;
    }

    /**
     * 将单个文件（Word/PPT/Excel/图片）转为 PDF 并存入同一目录（dev-board#1291）。
     * POST /api/projects/{projectId}/files/{fileId}/convert-pdf
     */
    @PostMapping("/{fileId}/convert-pdf")
    public Map<String, Object> convertToPdf(
            @PathVariable Long projectId,
            @PathVariable Long fileId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new UnauthorizedException("请先登录");
        }
        checkFileWriteAccess(projectId, userId);
        checkFileInProject(fileId, projectId);
        var conversion = projectFilePdfService.convertFileToPdfReport(projectId, fileId, userId);
        ProjectFile created = conversion.file();
        triggerPostFileCreationHooks(projectId, created, userId);
        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        result.put("message", com.checkba.service.LangText.of("已转为 PDF", "Converted to PDF"));
        result.put("data", created);
        // dev-board#1967：Word 按最终稿视图转出时隐去的未处理修订数，前端据此提示
        result.put("revisionsHidden", conversion.revisionsHidden());
        return result;
    }

    /**
     * 「导出对外稿 → 清洁稿」（dev-board#2460）：接受全部修订、去掉批注，另存为新文件。源文件不动。
     * POST /api/projects/{projectId}/files/{fileId}/clean-copy  body: {"parentId": 12, "name": "…-清洁稿.docx"}
     */
    @PostMapping("/{fileId}/clean-copy")
    public Map<String, Object> cleanCopy(
            @PathVariable Long projectId,
            @PathVariable Long fileId,
            @RequestBody(required = false) Map<String, Object> body,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new UnauthorizedException("请先登录");
        }
        checkFileWriteAccess(projectId, userId);
        checkFileInProject(fileId, projectId);
        if (cleanCopyService == null) throw new IllegalStateException("clean copy unavailable");
        Object parent = body == null ? null : body.get("parentId");
        Long parentId = parent == null || String.valueOf(parent).isBlank() ? null : Long.valueOf(String.valueOf(parent));
        String name = body == null || body.get("name") == null ? null : String.valueOf(body.get("name"));
        var copy = cleanCopyService.create(projectId, fileId, parentId, name, userId);
        triggerPostFileCreationHooks(projectId, copy.file(), userId);
        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        result.put("message", com.checkba.service.LangText.of("已生成清洁稿", "Clean copy created"));
        result.put("data", copy.file());
        result.put("revisionsAccepted", copy.revisions());
        result.put("commentsRemoved", copy.comments());
        return result;
    }

    /**
     * 右键「打印」：返回可打印的 PDF 字节（Office/图片现转，PDF 原样），不落新文件，只要读权限。
     * GET /api/projects/{projectId}/files/{fileId}/print-pdf
     */
    @GetMapping("/{fileId}/print-pdf")
    @com.checkba.service.mobile.CloudMeteredDownload
    public ResponseEntity<byte[]> printPdf(
            @PathVariable Long projectId,
            @PathVariable Long fileId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) throw new UnauthorizedException("请先登录");
        checkFileTreeAccess(projectId, userId);
        checkFileInProject(fileId, projectId);
        byte[] pdf = projectFilePdfService.renderPrintablePdf(projectId, fileId, userId);
        com.checkba.service.mobile.CloudDownloadContext.mark(userId, "print:" + projectId + ":" + fileId);
        return ResponseEntity.ok()
                .header("Content-Type", "application/pdf")
                .header("X-Content-Type-Options", "nosniff")
                .header("Cache-Control", "private, no-store")
                .contentLength(pdf.length)
                .body(pdf);
    }

    /**
     * 编辑器自己导出的 PDF 不经后端，源文件的 AIGC 标识会丢；下载前由这里补上（dev-board#3049）。不落文件，只要读权限。
     * POST /api/projects/{projectId}/files/{fileId}/pdf-label  body: PDF 字节；204 = 不用补，照原样用
     */
    @PostMapping("/{fileId}/pdf-label")
    public ResponseEntity<byte[]> labelExportedPdf(
            @PathVariable Long projectId,
            @PathVariable Long fileId,
            @RequestBody byte[] pdf,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) throw new UnauthorizedException("请先登录");
        checkFileTreeAccess(projectId, userId);
        checkFileInProject(fileId, projectId);
        byte[] labelled = projectFilePdfService.labelExportedPdf(projectId, fileId, userId, pdf);
        if (labelled == null) return ResponseEntity.noContent().build();
        return ResponseEntity.ok()
                .header("Content-Type", "application/pdf")
                .header("X-Content-Type-Options", "nosniff")
                .header("Cache-Control", "private, no-store")
                .body(labelled);
    }

    /**
     * 右键「压缩为 ZIP」：把选中的文件/文件夹（文件夹连子孙）打成一个 zip，存在首项所在目录。
     * POST /api/projects/{projectId}/files/batch/zip
     */
    @PostMapping("/batch/zip")
    public Map<String, Object> compressToZip(
            @PathVariable Long projectId,
            @RequestBody ProjectFileBatchRequest request,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) throw new UnauthorizedException("请先登录");
        checkFileWriteAccess(projectId, userId);
        ProjectFile created = projectFileService.compressToZip(projectId, request == null ? null : request.getFileIds(), userId);
        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        result.put("message", com.checkba.service.LangText.of("已压缩", "Compressed"));
        result.put("data", created);
        return result;
    }

    /**
     * 将多个文件分别转为 PDF 后按顺序合并为一个 PDF（dev-board#1291）。
     * POST /api/projects/{projectId}/files/batch/merge-pdf
     */
    @PostMapping("/batch/merge-pdf")
    public Map<String, Object> mergeToPdf(
            @PathVariable Long projectId,
            @RequestBody ProjectFileBatchRequest request,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new UnauthorizedException("请先登录");
        }
        checkFileWriteAccess(projectId, userId);
        List<Long> fileIds = request == null ? null : request.getFileIds();
        var conversion = projectFilePdfService.mergeFilesToPdfReport(projectId, fileIds, userId,
                request == null ? null : request.getProgressId());
        ProjectFile created = conversion.file();
        triggerPostFileCreationHooks(projectId, created, userId);
        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        result.put("message", com.checkba.service.LangText.of("已合并为 PDF", "Merged into PDF"));
        result.put("data", created);
        result.put("revisionsHidden", conversion.revisionsHidden());
        return result;
    }

    /**
     * 进行中的合并正在处理第几份（dev-board#2485）；没有这个进度号或已结束时为 0。
     * GET /api/projects/{projectId}/files/batch/merge-pdf/progress
     */
    @GetMapping("/batch/merge-pdf/progress")
    public Map<String, Object> mergeToPdfProgress(
            @PathVariable Long projectId,
            @RequestParam String progressId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new UnauthorizedException("请先登录");
        }
        checkFileWriteAccess(projectId, userId);
        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        result.put("data", Map.of("current", projectFilePdfService.mergeProgress(projectId, progressId, userId)));
        return result;
    }

    private void triggerPostFileCreationHooks(Long projectId, ProjectFile created, Long userId) {
        if (created == null || (projectRagService == null && autoTaggingService == null)) return;
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            if (projectRagService != null) {
                try {
                    projectRagService.refreshProjectKnowledgeIncremental(String.valueOf(projectId), created.getFilePath());
                } catch (Exception e) {
                    log.warn("生成 PDF 后 RAG 索引失败 fileId={}", created.getId(), LogSafe.trace(e));
                }
            }
            if (autoTaggingService != null) {
                try {
                    autoTaggingService.autoTagFile(projectId, created.getId(), created.getFilePath(), userId);
                } catch (Exception e) {
                    log.warn("生成 PDF 后自动标签失败 fileId={}", created.getId(), LogSafe.trace(e));
                }
            }
        });
    }

    /**
     * 移动文件或文件夹（拖拽排序）
     * PUT /api/projects/{projectId}/files/{fileId}/move
     */
    @PutMapping("/{fileId}/move")
    public ProjectFile move(
            @PathVariable Long projectId,
            @PathVariable Long fileId,
            @RequestBody MoveRequest request,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new UnauthorizedException("请先登录");
        }
        checkFileWriteAccess(projectId, userId);
        checkFileInProject(fileId, projectId);
        checkParentFolder(request.getParentId(), projectId);
        return projectFileService.move(fileId, request.getParentId(), request.getSortOrder(), userId);
    }

    /**
     * 获取文件详情
     * GET /api/projects/{projectId}/files/{fileId}
     */
    @GetMapping("/{fileId}")
    public ProjectFile getFile(
            @PathVariable Long projectId,
            @PathVariable Long fileId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new UnauthorizedException("请先登录");
        }
        checkFileTreeAccess(projectId, userId);
        checkFileInProject(fileId, projectId);
        return projectFileService.getFile(fileId);
    }

    /**
     * 获取回收站文件列表
     * GET /api/projects/{projectId}/files/recycle-bin
     */
    @GetMapping("/recycle-bin")
    public List<ProjectFile> getRecycleBinFiles(
            @PathVariable Long projectId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new UnauthorizedException("请先登录");
        }
        checkFileTreeAccess(projectId, userId);
        return projectFileService.getRecycleBinFiles(projectId);
    }
    
    /**
     * 还原文件或文件夹
     * POST /api/projects/{projectId}/files/{fileId}/restore
     */
    @PostMapping("/{fileId}/restore")
    public Map<String, Object> restoreFile(
            @PathVariable Long projectId,
            @PathVariable Long fileId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new UnauthorizedException("请先登录");
        }
        checkFileWriteAccess(projectId, userId);
        checkFileInProject(fileId, projectId);
        projectFileService.restore(fileId, userId);
        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        result.put("message", com.checkba.service.LangText.of("还原成功", "Restored successfully"));
        return result;
    }
    
    /**
     * 彻底删除文件或文件夹
     * DELETE /api/projects/{projectId}/files/{fileId}/permanent
     */
    @DeleteMapping("/{fileId}/permanent")
    public Map<String, Object> permDelete(
            @PathVariable Long projectId,
            @PathVariable Long fileId,
            @RequestParam(value = "diskHandled", required = false, defaultValue = "false") boolean diskHandled,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new UnauthorizedException("请先登录");
        }
        checkFileCleanupAccess(projectId, userId);
        // 记录已经不在 = 彻底删除的目标已经达成，回成功（幂等）。常见于回收站批量彻底删除：
        // 先删的父文件夹级联带走了子行，紧接着对子行的请求此前在 checkFileInProject 就抛
        // 「文件不存在」——全站 HTTP 恒 200 + code:1，前端等的 404 永远不来，于是 100/104 失败、
        // 重试次次失败、回收站永远清不空（v0.49.0 BUG-03）。不存在的行没有可越权的东西；
        // 仍存在的行照旧先过归属校验。
        if (projectFileService.findFile(fileId).isPresent()) {
            checkFileInProject(fileId, projectId);
            // diskHandled 只在 local-mode 认（dev-board#1051）：桌面壳已把 permanent/disk-paths
            // 报出的路径送进系统废纸篓，这里只清行。服务端部署不认——那里没有人替它删磁盘。
            projectFileService.permDeleteByHand(fileId, userId, localMode && diskHandled);
        }
        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        result.put("message", com.checkba.service.LangText.of("彻底删除成功", "Permanently deleted successfully"));
        return result;
    }

    /**
     * 彻底删除这一项（含子孙）会从磁盘移走的物理绝对路径（dev-board#1051）。
     * GET /api/projects/{projectId}/files/{fileId}/permanent/disk-paths
     *
     * 桌面壳的彻底删除三步：取这里的路径 → 主进程 shell.trashItem 送进系统废纸篓 →
     * 全部成功才调 DELETE .../permanent?diskHandled=true 清行。本机文件夹项目的文件就是律师自己
     * 文件夹里的真文件，直接 Files.delete 找不回来。路径是服务器磁盘上的绝对路径，
     * 只有「服务器就是用户这台电脑」时才有意义，故仅 local-mode 开放（同 import-local）。
     * 行已不在时回空表（幂等，与彻底删除一致）。
     */
    @GetMapping("/{fileId}/permanent/disk-paths")
    public Map<String, Object> permDeleteDiskPaths(
            @PathVariable Long projectId,
            @PathVariable Long fileId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new UnauthorizedException("请先登录");
        }
        if (!localMode) {
            throw new IllegalArgumentException(com.checkba.service.LangText.of(
                    "当前部署不支持查询本机磁盘路径", "This deployment does not expose local disk paths"));
        }
        checkFileCleanupAccess(projectId, userId);
        List<String> paths = Collections.emptyList();
        if (projectFileService.findFile(fileId).isPresent()) {
            checkFileInProject(fileId, projectId);
            paths = projectFileService.diskPathsForPurge(fileId).stream()
                    .map(java.nio.file.Path::toString)
                    .collect(Collectors.toList());
        }
        Map<String, Object> result = new HashMap<>();
        result.put("code", 0);
        result.put("data", Map.of("paths", paths));
        return result;
    }

    private Long getUserIdFromSession(String sessionId) {
        return AuthController.getUserIdFromSession(sessionId);
    }

    static class CreateFolderRequest {
        private Long parentId;
        private String name;

        public Long getParentId() { return parentId; }
        public void setParentId(Long parentId) { this.parentId = parentId; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
    }

    @Data
    static class ImportArchiveEntryRequest {
        private String path;
        private Long parentId;
    }

    static class CreateFileRequest {
        private Long parentId;
        private String name;
        private String fileType;
        private Long fileSize;
        private boolean uniqueName;

        public boolean isUniqueName() { return uniqueName; }
        public void setUniqueName(boolean uniqueName) { this.uniqueName = uniqueName; }
        public Long getParentId() { return parentId; }
        public void setParentId(Long parentId) { this.parentId = parentId; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getFileType() { return fileType; }
        public void setFileType(String fileType) { this.fileType = fileType; }
        public Long getFileSize() { return fileSize; }
        public void setFileSize(Long fileSize) { this.fileSize = fileSize; }
    }

    static class ImportLocalRequest {
        private String sourcePath;
        private Long parentId;

        public String getSourcePath() { return sourcePath; }
        public void setSourcePath(String sourcePath) { this.sourcePath = sourcePath; }
        public Long getParentId() { return parentId; }
        public void setParentId(Long parentId) { this.parentId = parentId; }
    }

    static class RenameRequest {
        private String name;

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
    }

    static class MoveRequest {
        private Long parentId;
        private Integer sortOrder;

        public Long getParentId() { return parentId; }
        public void setParentId(Long parentId) { this.parentId = parentId; }
        public Integer getSortOrder() { return sortOrder; }
        public void setSortOrder(Integer sortOrder) { this.sortOrder = sortOrder; }
    }
    
    @Data
    static class AddTagRequest {
        private Long tagId;
    }

    /**
     * 给文件打标签
     * POST /api/projects/{projectId}/files/{fileId}/tags
     */
    @PostMapping("/{fileId}/tags")
    public void addTagToFile(
            @PathVariable Long projectId,
            @PathVariable Long fileId,
            @RequestBody AddTagRequest request,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new IllegalArgumentException("请先登录");
        }
        checkFileWriteAccess(projectId, userId);
        checkFileInProject(fileId, projectId);
        fileTagService.addTagToFile(fileId, request.getTagId(), userId);
    }

    /**
     * 移除文件标签
     * DELETE /api/projects/{projectId}/files/{fileId}/tags/{tagId}
     */
    @DeleteMapping("/{fileId}/tags/{tagId}")
    public void removeTagFromFile(
            @PathVariable Long projectId,
            @PathVariable Long fileId,
            @PathVariable Long tagId,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Long userId = getUserIdFromSession(sessionId);
        if (userId == null) {
            throw new IllegalArgumentException("请先登录");
        }
        checkFileWriteAccess(projectId, userId);
        checkFileInProject(fileId, projectId);
        fileTagService.removeTagFromFile(fileId, tagId);
    }
}

