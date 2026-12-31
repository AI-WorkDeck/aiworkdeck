// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.util.LogSafe;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.ai.ProjectRagService;
import com.checkba.storage.StorageServiceFactory;
import com.checkba.version.WorkSessionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 项目文件服务
 */
@Service
public class ProjectFileService {

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DdOriginalGuard ddOriginalGuard;

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ProjectFileService.class);

    @org.springframework.beans.factory.annotation.Autowired
    private com.checkba.service.mobile.CloudStorageQuotaService cloudStorageQuota;

    private final ProjectFileRepository projectFileRepository;
    private final ProjectRagService projectRagService;
    private final StorageServiceFactory storageServiceFactory;
    private final WorkSessionService workSessionService;
    private final UserService userService;
    private final com.checkba.service.telemetry.TelemetryService telemetryService;
    /** 彻底删除时级联清 evidence_link_target（单向依赖：EvidenceLinkService 不注入本类）。 */
    private final com.checkba.service.evidence.EvidenceLinkService evidenceLinkService;

    /**
     * 本地文件夹项目（{@code Project.localRoot} 非空）的物理路径解析。字段注入而不是构造器参数：
     * 本类的构造器被多个测试类手工 new，缺席时（那些测试）物理目录维护整体跳过，行为同旧。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.storage.ProjectStorageResolver storageResolver;

    /**
     * 改动信号的署名查不到人时（AI 路径的占位 userId 10001 等）退到项目负责人（BUG-59）。
     * 字段注入，理由同上：手工 new 的测试实例缺席时行为同旧。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.repository.ProjectRepository projectRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    /** Null only where a test builds this service by hand. */
    private com.checkba.repository.RememberedAiMarkRepository rememberedAiMarks;

    @org.springframework.beans.factory.annotation.Autowired
    void setRememberedAiMarks(com.checkba.repository.RememberedAiMarkRepository rememberedAiMarks) {
        this.rememberedAiMarks = rememberedAiMarks;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.checkba.repository.ProjectAiMessageRepository aiMessageRepository;

    /** Null only where a test builds this service by hand. */
    private com.checkba.repository.HandDeletedFileRepository handDeletedFiles;

    @org.springframework.beans.factory.annotation.Autowired
    void setHandDeletedFiles(com.checkba.repository.HandDeletedFileRepository handDeletedFiles) {
        this.handDeletedFiles = handDeletedFiles;
    }

    /** Null only where a test builds this service by hand; archives are then unpacked in place. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ExtractionStaging extractions;

    /** 手工 new 出来的实例（测试）补上解析器。 */
    void setStorageResolverForTest(com.checkba.storage.ProjectStorageResolver resolver) {
        this.storageResolver = resolver;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ProjectFileService(ProjectFileRepository projectFileRepository,
                              ProjectRagService projectRagService,
                              StorageServiceFactory storageServiceFactory,
                              WorkSessionService workSessionService,
                              UserService userService,
                              com.checkba.service.telemetry.TelemetryService telemetryService,
                              com.checkba.service.evidence.EvidenceLinkService evidenceLinkService) {
        this.evidenceLinkService = evidenceLinkService;
        this.projectFileRepository = projectFileRepository;
        this.projectRagService = projectRagService;
        this.storageServiceFactory = storageServiceFactory;
        this.workSessionService = workSessionService;
        this.userService = userService;
        this.telemetryService = telemetryService;
    }

    /**
     * 获取项目的文件树（指定父文件夹下的文件列表）
     */
    public List<ProjectFile> getFilesByParent(Long projectId, Long parentId) {
        if (projectId == null) {
            throw new IllegalArgumentException(LangText.of("项目 ID 不能为空", "Project ID must not be empty"));
        }
        return projectFileRepository.findByProjectIdAndParentIdOrderBySortOrderAsc(projectId, parentId);
    }

    /**
     * 获取项目的完整文件树（递归获取所有文件和文件夹）
     */
    public List<ProjectFile> getFileTree(Long projectId) {
        if (projectId == null) {
            throw new IllegalArgumentException(LangText.of("项目 ID 不能为空", "Project ID must not be empty"));
        }
        return projectFileRepository.findByProjectIdOrderBySortOrderAsc(projectId);
    }

    /** 项目里 AI 可以读的文件：不含文件夹、已删除的、不给 AI 看的和助手自己的草稿（挪出 AI 助手文件夹的也认得）。 */
    public List<ProjectFile> listAiReadableFiles(Long projectId) {
        java.util.Set<Long> assistant = AiAssistantFiles.subtreeIds(projectId, projectFileRepository);
        return projectFileRepository.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(projectId).stream()
                .filter(f -> !com.checkba.service.assignment.AssignmentRunFiles.excluded(f, assistant)
                        && !com.checkba.service.assignment.AssignmentRunFiles.writtenByRun(f)).toList();
    }

    /** 按需读取标签快照中的文件，范围约束由数据库执行，不扫描完整文件树。 */
    public List<ProjectFile> getFilesByIds(Long projectId, List<Long> fileIds) {
        if (projectId == null) {
            throw new IllegalArgumentException(LangText.of("项目 ID 不能为空", "Project ID must not be empty"));
        }
        if (fileIds.isEmpty()) return List.of();
        return projectFileRepository.findByProjectIdAndIdInAndIsDeletedFalse(projectId, fileIds);
    }

    /** Hidden folders the app creates for itself (same set as the frontend's HIDDEN_SYSTEM_FOLDER_NAMES). */
    static final java.util.Set<String> SYSTEM_FOLDER_NAMES = java.util.Set.of(".stagezone", "__staging_area__");

    /**
     * 创建文件夹
     */
    @Transactional
    public ProjectFile createFolder(Long projectId, Long parentId, String name, Long userId) {
        return createFolder(projectId, parentId, name, userId, true);
    }

    /**
     * C23：尽调材料的目录由系统按清单建出来，不是这个人在「改案卷」——不发版本变更信号，否则客户一上传就以
     * 客户名义开出工作段。材料本身由 {@code WorkSessionService.recordSubmission} 单独存版。
     */
    @Transactional
    public ProjectFile createFolderQuietly(Long projectId, Long parentId, String name, Long userId) {
        return createFolder(projectId, parentId, name, userId, false);
    }

    private ProjectFile createFolder(Long projectId, Long parentId, String name, Long userId, boolean signal) {
        if (projectId == null) {
            throw new IllegalArgumentException(LangText.of("项目 ID 不能为空", "Project ID must not be empty"));
        }
        parentId = resolveParentId(projectId, parentId);
        if (!StringUtils.hasText(name)) {
            throw new IllegalArgumentException(LangText.of("文件夹名称不能为空", "Folder name must not be empty"));
        }
        validateNodeName(name);
        name = name.trim();
        if (userId == null) {
            throw new IllegalArgumentException(LangText.of("用户 ID 不能为空", "User ID must not be empty"));
        }
        requirePath(buildPhysicalPath(projectId, parentId, name));

        // 检查同名文件夹是否存在
        if (projectFileRepository.existsByProjectIdAndParentIdAndNameAndIdNot(projectId, parentId, name, -1L)) {
            throw new IllegalArgumentException(LangText.of("该文件夹下已存在同名文件夹: ", "A folder with this name already exists: ") + name);
        }

        // 获取当前父文件夹下的最大排序序号（单条聚合查询，见 ProjectFileRepository.maxSortOrder）
        Integer maxSortOrder = projectFileRepository.maxSortOrder(projectId, parentId);

        ProjectFile folder = new ProjectFile();
        folder.setProjectId(projectId);
        folder.setParentId(parentId);
        folder.setIsFolder(true);
        folder.setName(name);
        folder.setSortOrder((maxSortOrder == null ? -1 : maxSortOrder) + 1);
        folder.setUserId(userId);
        folder.setCreatedAt(LocalDateTime.now());
        folder.setUpdatedAt(LocalDateTime.now());

        ProjectFile savedFolder = projectFileRepository.save(folder);
        materializeLocalFolder(savedFolder);
        // C27（lane C）：打开案卷时前端会建好隐藏的暂存区目录（.stagezone）。那是软件自己的系统目录，不是律师在改案卷——
        // 原来它也发版本变更信号，刚取回的案卷就以取回人的名义开出一段只改了清单的工作，下一次取回被拒。
        // C23：客户材料入库走 createFolderQuietly（signal=false），自己记版本，不另开工作段。
        if (signal && !SYSTEM_FOLDER_NAMES.contains(savedFolder.getName())) signalChange(projectId, userId);
        return savedFolder;
    }

    /**
     * 归一并校验父节点 ID：{@code null} 与 {@code 0} 都是「项目根」，其余必须是本项目里
     * 一个活着的文件夹，否则当场报错。
     *
     * <p>为什么必须放在服务层（dev-board#457）：同样的检查此前只长在
     * {@code ProjectFileController.checkParentFolder} 上，AI 工具、插件宿主、内部落盘服务
     * 都不经过 HTTP 那一层。Agent 的 {@code create_folder} 把「放根目录」写成
     * {@code parentFolderId=0}（LLM 的惯用写法），库里并没有 id=0 这一行，于是：
     * 前端 {@code normalizeParentId} 把 0 当根画出来，看着是一个普通的根文件夹；
     * 后端的同名查重 {@code (:parentId IS NULL AND pf.parentId IS NULL OR pf.parentId = :parentId)}
     * 却把 0 与 NULL 当两个不同的父节点，根下同名的那个不算冲突。本地文件夹对账器
     * 随后按 {@code rowKey("root/名字")} 找不到这条 parent_id=0 的行，就再建一条真正的根行
     * ——资源管理器顶部于是多出一个重复节点，刷新重启都在（孤儿那条的物理路径在断链处
     * 落回根目录，目录确实存在，删除同步就判它「还在」，永不清理）。
     *
     * <p>0 归一成 null 而不是报错：它表达的意思本来就是「根」，报错只会让模型再猜一轮。
     * 不存在/别的项目/不是文件夹/已删除的父节点则一律拒绝——那些落库之后都是谁也点不开
     * 的孤儿行。
     */
    public Long resolveParentId(Long projectId, Long parentId) {
        if (parentId == null || parentId == 0L) {
            return null;
        }
        ProjectFile parent = projectFileRepository.findById(parentId)
                .orElseThrow(() -> new IllegalArgumentException(
                        LangText.of("目标文件夹不存在或已被删除: ", "Target folder does not exist or has been deleted: ") + parentId));
        if (!Objects.equals(projectId, parent.getProjectId())
                || !Boolean.TRUE.equals(parent.getIsFolder())
                || Boolean.TRUE.equals(parent.getIsDeleted())) {
            throw new IllegalArgumentException(
                    LangText.of("目标文件夹不存在或已被删除: ", "Target folder does not exist or has been deleted: ") + parentId);
        }
        return parentId;
    }

    /**
     * 校验文件/文件夹名合法性：不得含路径分隔符或为 "." / ".."，
     * 否则该名字会被 buildPhysicalPath 逐级拼进物理路径，导致文件写到项目目录之外。
     */
    private void validateNodeName(String name) {
        String n = name == null ? "" : name.trim();
        if (n.contains("/") || n.contains("\\") || ".".equals(n) || "..".equals(n)) {
            throw new IllegalArgumentException(LangText.of("名称包含非法字符: ", "Name contains invalid characters: ") + name);
        }
    }

    /**
     * 存储键必须落在本项目自己的子树内。此前调用方传什么就原样存什么（HTTP 请求体
     * 的 filePath 也直通到这里），可以指向别的项目或全局命名空间（repos/、clipboard/ 等），
     * 再借文件记录所属项目的读写权限下载/覆盖他人租户的文件。
     */
    private String requireProjectScopedPath(Long projectId, String filePath) {
        String key = filePath.replace('\\', '/');
        if (!key.startsWith("projects/" + projectId + "/") || ("/" + key + "/").contains("/../")) {
            throw new IllegalArgumentException(LangText.of("非法文件路径: ", "Invalid file path: ") + filePath);
        }
        return key;
    }

    /**
     * 构建文件的物理存储路径
     * 格式: projects/{projectId}/{logical_path}/{fileName}
     */
    private String buildPhysicalPath(Long projectId, Long parentId, String fileName) {
        StringBuilder pathBuilder = new StringBuilder();
        
        // 构建逻辑路径
        Long currentParentId = parentId;
        int depth = 0;
        // 防止无限循环
        while (currentParentId != null && depth < 20) {
            Optional<ProjectFile> parentOpt = projectFileRepository.findById(currentParentId);
            if (parentOpt.isPresent()) {
                ProjectFile parent = parentOpt.get();
                if (pathBuilder.length() > 0) {
                    pathBuilder.insert(0, "/");
                }
                pathBuilder.insert(0, parent.getName());
                currentParentId = parent.getParentId();
            } else {
                break;
            }
            depth++;
        }
        
        // 构建完整路径
        // 格式: projects/{projectId}/{logicalPath}/{fileName}
        // 物理根目录配置为 data，所以最终路径为 data/projects/{projectId}/{logicalPath}/{fileName}
        String logicalPath = pathBuilder.toString();
        String safeName = fileName;
        
        if (StringUtils.hasText(logicalPath)) {
            return String.format("projects/%d/%s/%s", projectId, logicalPath, safeName);
        } else {
            return String.format("projects/%d/%s", projectId, safeName);
        }
    }

    /**
     * 创建或更新文件 (如果存在则更新元数据)
     */
    @Transactional
    public ProjectFile createOrUpdateFile(Long projectId, Long parentId, String name, String fileType, 
                                  Long fileSize, String filePath, String wpsFileId, Long userId) {
        return createOrUpdateFile(projectId, parentId, name, fileType, fileSize, filePath, wpsFileId, userId, true);
    }

    /** 插件回传已落盘的快照：登记首次收到的文件也不是本机用户开始工作。 */
    @Transactional
    public ProjectFile registerMirroredFile(Long projectId, Long parentId, String name, String fileType,
                                            Long fileSize, String filePath, Long userId) {
        if (!StringUtils.hasText(filePath)) throw new IllegalArgumentException("filePath must not be blank");
        return createOrUpdateFile(projectId, parentId, name, fileType, fileSize, filePath, null, userId, false);
    }

    private ProjectFile createOrUpdateFile(Long projectId, Long parentId, String name, String fileType,
                                           Long fileSize, String filePath, String wpsFileId, Long userId, boolean signal) {
        if (StringUtils.hasText(filePath)) requirePath(requireProjectScopedPath(projectId, filePath));
        Optional<ProjectFile> existing = projectFileRepository.findByProjectIdAndParentIdAndNameAndIsDeletedFalse(projectId, parentId, name);
        if (existing.isPresent()) {
            ProjectFile f = existing.get();
            requireManagedFile(f);
            if (cloudStorageQuota != null && cloudStorageQuota.isEnabled()) {
                cloudStorageQuota.lockFileForWrite(f);
                // Metadata updates cannot hide physical bytes or orphan the previous storage key.
                if (StringUtils.hasText(filePath) && !Objects.equals(f.getFilePath(), requireProjectScopedPath(projectId, filePath))) {
                    throw new IllegalArgumentException("Use the file move operation to change a cloud storage path");
                }
                fileSize = cloudStorageQuota.measuredBytes(f);
            }
            f.setFileSize(fileSize);
            f.setUpdatedAt(LocalDateTime.now());
            // If wpsFileId is provided, update it (or keep existing if new is null?? usually overwrite)
            if (StringUtils.hasText(wpsFileId)) {
                f.setWpsFileId(wpsFileId);
            }
            // Ensure path is consistent if changed?
            if (StringUtils.hasText(filePath)) {
                f.setFilePath(requireProjectScopedPath(projectId, filePath));
            }
            log.info("Updating existing file in DB: {}", LogSafe.chars(name));
            return projectFileRepository.save(f);
        } else {
            return createFileInternal(projectId, parentId, name, fileType, fileSize, filePath, wpsFileId, userId,
                    ConflictPolicy.FAIL, null, null, signal);
        }
    }

    /** 新建文件遇到同名时的处置策略。 */
    public enum ConflictPolicy {
        /**
         * 同名文件在用时抛异常（前端 REST 路径走这条）。名字只被旧内容占着（回收站里的，或磁盘上没登记的）时
         * 自动加 "(n)"，旧内容不动；调用方给了 filePath 的是登记那个位置已有的文件，不改名。
         */
        FAIL,
        /** 同名自动改名 "name (n).ext" 直到不冲突（后端内部落盘调用点，如导出/OCR 批量保存）。 */
        RENAME
    }

    /**
     * 创建文件（同名文件在用时报错，见 {@link ConflictPolicy#FAIL}）；返回的名字可能带编号，以返回值为准
     */
    @Transactional
    public ProjectFile createFile(Long projectId, Long parentId, String name, String fileType,
                                  Long fileSize, String filePath, String wpsFileId, Long userId) {
        return createFile(projectId, parentId, name, fileType, fileSize, filePath, wpsFileId, userId, ConflictPolicy.FAIL);
    }

    /**
     * 创建文件，可选同名冲突策略：FAIL（默认，同名文件在用时报错）或 RENAME（自动加 "(n)" 直到不冲突）。
     */
    @Transactional
    public ProjectFile createFile(Long projectId, Long parentId, String name, String fileType,
                                  Long fileSize, String filePath, String wpsFileId, Long userId,
                                  ConflictPolicy policy) {
        return createFileInternal(projectId, parentId, name, fileType, fileSize, filePath, wpsFileId, userId, policy,
                null, null);
    }

    /**
     * 建一份带完整内容的文件（dev-board#2509 交办结果）：不先物化空白模板再写正文——项目文件夹里只出现一次，
     * 出现时就是完整的（落盘走存储的「同目录 ~$ 临时文件 + 原子替换」，文件夹监听忽略 ~$ 开头的名字）。
     * metaJson 与文件行同一次保存，没有「行建了、元数据还没写」的空当。其他调用方照旧走 {@link #createFile}。
     */
    @Transactional
    public ProjectFile createFileWithContent(Long projectId, Long parentId, String name, String fileType, Long userId,
                                             ConflictPolicy policy, byte[] content, String metaJson) {
        return createFileWithContent(projectId, parentId, name, fileType, userId, policy, content, metaJson, null);
    }

    /** 同上，另带调用方的 wpsFileId（AI 导出的 Word 用）。 */
    @Transactional
    public ProjectFile createFileWithContent(Long projectId, Long parentId, String name, String fileType, Long userId,
                                             ConflictPolicy policy, byte[] content, String metaJson, String wpsFileId) {
        if (content == null) throw new IllegalArgumentException("content must not be null");
        return createFileInternal(projectId, parentId, name, fileType, (long) content.length, null, wpsFileId, userId, policy,
                content, metaJson);
    }

    /**
     * 欢迎页的示例文件，落在根目录。reuseId、reuseName 是上次点示例时建的那份：还在本项目、没改名且内容一字未动就给回去，
     * 其余情况一律另建。不按名称或内容去找，也从不删除示例文件（dev-board#2750）。
     */
    @Transactional
    public ProjectFile createSample(Long projectId, com.checkba.storage.SampleDocuments sample, Long reuseId,
                                    String reuseName, Long userId) {
        ProjectFile last = reuseId == null ? null : projectFileRepository.findById(reuseId).orElse(null);
        if (last != null && Objects.equals(reuseName, last.getName())
                && isUntouchedSample(last, projectId, sample)) return last;
        return createFileWithContent(projectId, null, sample.fileName(), sample.fileType(), userId,
                ConflictPolicy.RENAME, sample.content(), null);
    }

    private boolean isUntouchedSample(ProjectFile file, Long projectId, com.checkba.storage.SampleDocuments sample) {
        if (!Objects.equals(projectId, file.getProjectId()) || Boolean.TRUE.equals(file.getIsDeleted())
                || Boolean.TRUE.equals(file.getIsFolder()) || !StringUtils.hasText(file.getFilePath())
                || StringUtils.hasText(file.getExternalPath())) return false;
        try {
            return contentEquals(file.getFilePath(), sample.content());
        } catch (java.io.IOException | RuntimeException e) {
            log.warn("Sample file could not be compared, treating it as changed: fileId={}", file.getId(), LogSafe.trace(e));
            return false;
        }
    }

    /** 登记一份已经写在 filePath 上的文件；metaJson 与文件行同一次保存（手机影像、跨设备投送落盘用）。 */
    @Transactional
    public ProjectFile registerFile(Long projectId, Long parentId, String name, String fileType, Long fileSize,
                                    String filePath, String metaJson, Long userId) {
        if (!StringUtils.hasText(filePath)) throw new IllegalArgumentException("filePath must not be blank");
        return createFileInternal(projectId, parentId, name, fileType, fileSize, filePath, null, userId,
                ConflictPolicy.FAIL, null, metaJson);
    }

    /** 项目里登记过的全部文件，含回收站里的，不含文件夹。 */
    public List<ProjectFile> filesIncludingRecycled(Long projectId) {
        return projectFileRepository.findByProjectId(projectId).stream()
                .filter(f -> !Boolean.TRUE.equals(f.getIsFolder())).toList();
    }

    /** 给已登记的文件（含回收站里的）补一项元数据，其余内容不变；已有这一项，或原元数据不是 JSON 对象时不动。 */
    @Transactional
    public void addMetaValue(Long fileId, String key, String value) {
        ProjectFile file = projectFileRepository.findById(fileId).orElseThrow();
        try {
            com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper();
            com.fasterxml.jackson.databind.JsonNode meta = StringUtils.hasText(file.getMetaJson())
                    ? json.readTree(file.getMetaJson()) : json.createObjectNode();
            if (!(meta instanceof com.fasterxml.jackson.databind.node.ObjectNode object) || object.has(key)) return;
            file.setMetaJson(json.writeValueAsString(object.put(key, value)));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            log.warn("文件 {} 的元数据无法解析，不补写 {}", fileId, key);
            return;
        }
        projectFileRepository.save(file);
    }

    /**
     * write_file 新建：一次建好带内容的文件，从不覆盖已有的（dev-board#3122）。名字被占着就按 RENAME 规则加编号另存，
     * 在用的、回收站里的、磁盘上没登记的都算占着，只差大小写或 Unicode 写法也算。先查空间再写盘；
     * 失败时整笔回滚，不留没有登记的文件。改已有的文件走 {@link #overwriteBinaryContent}。
     */
    @Transactional
    public ProjectFile writeFileContent(Long projectId, Long parentId, String name, String fileType, byte[] content,
                                        Long userId) {
        parentId = resolveParentId(projectId, parentId);
        // 先取得所有者锁再看有哪些名字：官方云里排在前面的那一笔已经提交，看得到
        if (cloudStorageQuota != null) cloudStorageQuota.requireProjectCapacity(projectId, 0);
        java.util.Set<String> used = getAllChildrenIncludingDeleted(projectId, parentId).stream()
                .map(f -> foldPath(f.getName())).collect(java.util.stream.Collectors.toSet());
        String free = resolveConflictingName(projectId, parentId, name.trim(), used);
        return createFileWithContent(projectId, parentId, free, fileType, userId, ConflictPolicy.RENAME, content, null);
    }

    /** 生成耗时文件（如 PPT）前在事务外预检云端空间：不占所有者锁与数据库连接，无空间或已满时当场拒绝（dev-board#2706）。 */
    public void requireCloudSpaceForNewFile(Long projectId) {
        if (cloudStorageQuota != null && projectId != null) {
            cloudStorageQuota.preflightProjectCapacity(projectId, 1L);
        }
    }

    /** 官方云落盘登记事务内获取所有者写锁（不重复查余额，由随后的 createOrUpdateFile 校验容量）（dev-board#2706）。 */
    @Transactional
    public void lockProjectForNewFile(Long projectId) {
        if (cloudStorageQuota != null && cloudStorageQuota.isEnabled() && projectId != null) {
            cloudStorageQuota.requireProjectCapacity(projectId, 0L);
        }
    }

    /** 这个位置上叫这个名字的在用文件或文件夹，只差大小写也算；文件优先，其次完全同名的优先；没有回 null。 */
    public ProjectFile liveEntryNamed(Long projectId, Long parentId, String name) {
        return projectFileRepository.findByProjectIdAndParentId(projectId, parentId).stream()
                .filter(f -> !Boolean.TRUE.equals(f.getIsDeleted()))
                .filter(f -> foldPath(name).equals(foldPath(f.getName())))
                .min(java.util.Comparator.comparing((ProjectFile f) -> Boolean.TRUE.equals(f.getIsFolder()))
                        .thenComparing(f -> !name.equals(f.getName())))
                .orElse(null);
    }

    private ProjectFile createFileInternal(Long projectId, Long parentId, String name, String fileType,
                                           Long fileSize, String filePath, String wpsFileId, Long userId,
                                           ConflictPolicy policy, byte[] content, String metaJson) {
        return createFileInternal(projectId, parentId, name, fileType, fileSize, filePath, wpsFileId, userId,
                policy, content, metaJson, true);
    }

    private ProjectFile createFileInternal(Long projectId, Long parentId, String name, String fileType,
                                           Long fileSize, String filePath, String wpsFileId, Long userId,
                                           ConflictPolicy policy, byte[] content, String metaJson, boolean signal) {
        if (projectId == null) {
            throw new IllegalArgumentException(LangText.of("项目 ID 不能为空", "Project ID must not be empty"));
        }
        parentId = resolveParentId(projectId, parentId);
        if (!StringUtils.hasText(name)) {
            throw new IllegalArgumentException(LangText.of("文件名不能为空", "File name must not be empty"));
        }
        if (userId == null) {
            throw new IllegalArgumentException(LangText.of("用户 ID 不能为空", "User ID must not be empty"));
        }

        // 先查空间再定名：官方云在这里取得所有者锁，两个同名新建排队，后来的看得到先来的名字与磁盘文件
        if (cloudStorageQuota != null) cloudStorageQuota.requireProjectCapacity(projectId, fileSize == null ? 0 : fileSize);

        String finalName = name.trim();
        if (policy == ConflictPolicy.FAIL && StringUtils.hasText(filePath)) {
            ProjectFile found = registeredFromDisk(projectId, parentId, finalName, requireProjectScopedPath(projectId, filePath));
            if (found != null) {
                found.setFileType(fileType);
                found.setFileSize(fileSize);
                found.setUserId(userId);
                if (!StringUtils.hasText(found.getWpsFileId())) found.setWpsFileId(wpsFileId);
                if (metaJson != null) found.setMetaJson(metaJson);
                found.setUpdatedAt(LocalDateTime.now());
                ProjectFile kept = projectFileRepository.save(found);
                if (signal) signalChange(projectId, userId);
                return kept;
            }
        }
        if (policy == ConflictPolicy.RENAME) {
            finalName = resolveConflictingName(projectId, parentId, finalName);
        } else if (!StringUtils.hasText(filePath) && !claimPath(buildPhysicalPath(projectId, parentId, finalName))
                || projectFileRepository.existsByProjectIdAndParentIdAndNameAndIdNot(projectId, parentId, finalName, -1L)) {
            // 检查同名文件是否存在（与 RENAME 对称：按 trim 后的名字查，落库的也是 trim 后的名字）
            throw new IllegalArgumentException(LangText.of("该文件夹下已存在同名文件: ", "A file with this name already exists: ") + finalName);
        }
        // 调用方给了路径的不查：那是登记磁盘上已有的文件，不是要往这个位置写新内容
        if (policy == ConflictPolicy.FAIL && !StringUtils.hasText(filePath)
                && diskNameUsedByLiveRow(projectId, parentId, finalName, null)) {
            throw new IllegalArgumentException(LangText.of("该文件夹下已存在同名文件: ", "A file with this name already exists: ") + finalName);
        }
        // 名字只被旧内容占着：加编号另放，旧内容不动
        if (policy == ConflictPolicy.FAIL && !StringUtils.hasText(filePath)
                && nameHeldByOldContent(projectId, parentId, finalName)) {
            finalName = resolveConflictingName(projectId, parentId, finalName);
        }

        // 获取当前父文件夹下的最大排序序号（单条聚合查询，见 ProjectFileRepository.maxSortOrder）
        Integer maxSortOrder = projectFileRepository.maxSortOrder(projectId, parentId);

        // 如果未提供 filePath，则自动构建
        if (!StringUtils.hasText(filePath)) {
            filePath = buildPhysicalPath(projectId, parentId, finalName);
        }
        filePath = requireProjectScopedPath(projectId, filePath);

        ProjectFile file = new ProjectFile();
        file.setProjectId(projectId);
        file.setParentId(parentId);
        file.setIsFolder(false);
        file.setName(finalName.trim());
        file.setFileType(fileType);
        file.setFileSize(fileSize);
        file.setFilePath(filePath);
        file.setWpsFileId(wpsFileId);
        file.setSortOrder((maxSortOrder == null ? -1 : maxSortOrder) + 1);
        file.setUserId(userId);
        file.setCreatedAt(LocalDateTime.now());
        file.setUpdatedAt(LocalDateTime.now());
        if (metaJson != null) file.setMetaJson(metaJson);

        ProjectFile savedFile = projectFileRepository.save(file);

        // 从模板物化物理文件。此前这里调的是 load()——靠「读不到就造一个」的副作用来建文件，
        // 于是读路径也被迫保留那个副作用，任何一份正文丢失的文档都会被静默读成空白模板。
        // 建与读拆开后，这里明确表达「创建」，load() 得以回归纯读（文件不存在就报错）。
        boolean officialCloud = cloudStorageQuota != null && cloudStorageQuota.isEnabled();
        // 带内容建文件在自托管与桌面也清理：提交失败时不留没有登记的文件。原先就在的文件一律不删。
        boolean cleansUp = officialCloud || content != null && cloudStorageQuota != null;
        boolean existedBeforeTemplate = cleansUp && storageServiceFactory.getStorageService().exists(filePath);
        if (cleansUp && !existedBeforeTemplate) removeNewCloudFileOnRollback(projectId, filePath, content);
        try {
            if (content != null) {
                storageServiceFactory.getStorageService().save(filePath, new java.io.ByteArrayInputStream(content));
            } else {
                storageServiceFactory.getStorageService().createFromTemplate(filePath);
            }
            if (officialCloud) cloudStorageQuota.requireCurrentProjectUsage(projectId);
            log.info("物理文件创建成功: {}", LogSafe.chars(filePath));
        } catch (Exception e) {
            if (officialCloud) {
                if (!existedBeforeTemplate && storageServiceFactory.getStorageService().exists(filePath)) {
                    storageServiceFactory.getStorageService().delete(filePath);
                }
                throw e;
            }
            // 带内容建文件（交办结果）写不进去就整笔回滚：不留一行没有文件的记录
            if (content != null) throw new IllegalStateException(
                    LangText.of("文件写入失败: ", "Failed to write file: ") + e.getMessage(), e);
            log.warn("物理文件创建失败（首次保存时会重新写入）: {}", LogSafe.chars(filePath), e);
        }

        if (signal) signalChange(projectId, userId);
        return savedFile;
    }

    /**
     * 调用方先把文件写到 filePath 再来登记，这中间文件夹对账可能已经替它登记了一条（dev-board#3044）：沿用那一条，
     * 编号与「不给 AI 看」都不变。对账建的行没有 metaJson；带着的是别处登记过的文件，照旧按同名处理。
     */
    private ProjectFile registeredFromDisk(Long projectId, Long parentId, String name, String filePath) {
        if (cloudStorageQuota != null && cloudStorageQuota.isEnabled()) return null; // 官方云没有本地文件夹对账
        requirePath(filePath);
        return projectFileRepository.findByProjectIdAndFilePathAndIsDeletedFalse(projectId, filePath).stream()
                .filter(f -> !Boolean.TRUE.equals(f.getIsFolder()) && !StringUtils.hasText(f.getMetaJson())
                        && Objects.equals(f.getParentId(), parentId) && name.equals(f.getName()))
                .findFirst().orElse(null);
    }

    /**
     * 记下「这是用户自己新建的空白稿」（dev-board#1910）。只在 metaJson 为空时写：别的来源元数据不覆盖。
     * 编辑器拿 {@code origin=blank} 且创建者是当前用户时，对作者本人不开修订记录；AI 改稿照常留痕。
     */
    @Transactional
    public void markBlankDraft(ProjectFile file) {
        if (file == null || file.getId() == null || StringUtils.hasText(file.getMetaJson())) return;
        file.setMetaJson(ProjectFile.BLANK_DRAFT_META);
        projectFileRepository.save(file);
    }

    /** 比对基于下载时的两份快照；保存前发生变化必须重新比对。 */
    public static class ComparisonSourceChangedException extends IllegalArgumentException {
        public ComparisonSourceChangedException() {
            super(LangText.of("原文档已发生变化，请重新比对", "A source document changed; compare again"));
        }
    }

    @Transactional
    public ProjectFile createComparison(Long projectId, Long baseFileId, Long revisedFileId,
            String baseSha256, String revisedSha256, byte[] bytes, Long userId) {
        if (projectId == null || userId == null || baseFileId == null || revisedFileId == null
                || baseFileId.equals(revisedFileId)) {
            throw new IllegalArgumentException(LangText.of("请选择两份不同的 DOCX 文档", "Select two different DOCX documents"));
        }
        ProjectFile base = requireComparisonSource(projectId, baseFileId, baseSha256);
        ProjectFile revised = requireComparisonSource(projectId, revisedFileId, revisedSha256);
        Long parentId = resolveParentId(projectId, base.getParentId());
        if (bytes == null || bytes.length == 0) throw new IllegalArgumentException("Empty comparison document");
        // 完成批注并集和移动修订；同时核对接受/拒绝后的正文完整对应两份来源。
        // finalizer 已校验 ZIP/XML，避免再用 POI 完整加载一遍大文档。
        try {
            bytes = DocxComparisonFinalizer.finalizeComparison(getFileBytes(baseFileId), getFileBytes(revisedFileId), bytes);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException(LangText.of("比对稿不是有效的 DOCX 文档", "The comparison is not a valid DOCX document"), e);
        }
        requireWithinProjectSizeLimit(projectId, bytes.length);
        if (cloudStorageQuota != null) cloudStorageQuota.requireProjectCapacity(projectId, bytes.length);
        String name = resolveConflictingName(projectId, parentId, comparisonStem(base.getName())
                + LangText.of("与", " vs ") + comparisonStem(revised.getName()) + LangText.of("（比对稿）.docx", " (comparison).docx"));
        validateNodeName(name);
        String path = requireProjectScopedPath(projectId, buildPhysicalPath(projectId, parentId, name));
        String staging = "projects/" + projectId + "/.awd/comparison-" + UUID.randomUUID() + ".tmp";
        var storage = storageServiceFactory.getStorageService();
        boolean[] published = {false};
        boolean transactional = org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive();
        if (transactional) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        /** 清理排在释放路径占用之前，见 claimPath。 */
                        @Override public int getOrder() { return LOWEST_PRECEDENCE - 1; }
                        @Override public void afterCommit() {
                            // afterCommit 仍绑定已提交的 EntityManager；工作段写入必须另开事务。
                            try {
                                if (transactionManager == null) { signalChange(projectId, userId); return; }
                                var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
                                tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                                tx.executeWithoutResult(status -> signalChange(projectId, userId));
                            } catch (RuntimeException e) {
                                log.warn("比对稿已保存，版本变更信号失败", e);
                            }
                        }
                        @Override public void afterCompletion(int status) {
                            if (status != STATUS_COMMITTED && published[0]) cleanupComparisonFile(path);
                            cleanupComparisonFile(staging);
                        }
                    });
        }
        try {
            storage.save(staging, new java.io.ByteArrayInputStream(bytes));
            // 再核对一次，覆盖校验结果包期间来源刚好被保存的窗口。
            requireComparisonSource(projectId, baseFileId, baseSha256);
            requireComparisonSource(projectId, revisedFileId, revisedSha256);
            storage.moveNew(staging, path);
            published[0] = true;
            ProjectFile result = new ProjectFile();
            result.setProjectId(projectId);
            result.setParentId(parentId);
            result.setIsFolder(false);
            result.setName(name);
            result.setFileType("docx");
            result.setFileSize((long) bytes.length);
            result.setFilePath(path);
            result.setWpsFileId(generateWpsFileId(projectId));
            Integer order = projectFileRepository.maxSortOrder(projectId, parentId);
            result.setSortOrder((order == null ? -1 : order) + 1);
            result.setUserId(userId);
            ProjectFileAccessService.inheritAiBlock(result, base, revised);
            result.setCreatedAt(LocalDateTime.now());
            result.setUpdatedAt(LocalDateTime.now());
            ProjectFile saved = projectFileRepository.saveAndFlush(result);
            if (!transactional) signalChange(projectId, userId);
            return saved;
        } catch (RuntimeException e) {
            if (published[0]) { cleanupComparisonFile(path); published[0] = false; }
            cleanupComparisonFile(staging);
            throw e;
        }
    }

    private ProjectFile requireComparisonSource(Long projectId, Long id, String sha256) {
        ProjectFile file = getFile(id);
        if (!projectId.equals(file.getProjectId()) || Boolean.TRUE.equals(file.getIsFolder())
                || Boolean.TRUE.equals(file.getIsDeleted()) || !"docx".equalsIgnoreCase(file.getFileType())) {
            throw new IllegalArgumentException(LangText.of("只能比对本项目内的 DOCX 文档", "Only DOCX documents in this project can be compared"));
        }
        if (sha256 == null || !sha256.matches("[a-fA-F0-9]{64}")) throw new IllegalArgumentException("Invalid source SHA-256");
        try (var in = storageServiceFactory.getStorageService().load(file.getFilePath()).getInputStream()) {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            for (int n; (n = in.read(buffer)) != -1;) digest.update(buffer, 0, n);
            if (!java.util.HexFormat.of().formatHex(digest.digest()).equalsIgnoreCase(sha256)) {
                throw new ComparisonSourceChangedException();
            }
        } catch (java.io.IOException | java.security.NoSuchAlgorithmException e) {
            throw new IllegalArgumentException(LangText.of("无法读取原文档，请重新打开后比对", "Cannot read the source document; reopen it and compare again"), e);
        }
        return file;
    }

    private String comparisonStem(String name) {
        String stem = name == null ? "document" : name.replaceFirst("(?i)\\.docx$", "");
        return stem.substring(0, Math.min(stem.length(), 60));
    }

    private void cleanupComparisonFile(String path) {
        try { storageServiceFactory.getStorageService().delete(path); }
        catch (RuntimeException e) { log.warn("清理未完成的比对稿失败", e); }
    }

    /**
     * 项目总量闸，与 FileController.uploadFile 同一套口径（storage.project-size-limit，
     * 桌面端本机文件夹项目豁免，dev-board#1038）。超限抛 IllegalArgumentException。
     * 手工 new 的测试实例没有解析器时按默认 20GB 判。
     */
    private void requireWithinProjectSizeLimit(Long projectId, long incomingBytes) {
        Long total = projectFileRepository.sumSizeByProjectId(projectId);
        if (storageResolver != null) {
            if (storageResolver.exceedsProjectSizeLimit(projectId, total, incomingBytes)) {
                throw new IllegalArgumentException(storageResolver.projectSizeLimitMessage());
            }
            return;
        }
        long fallback = new com.checkba.storage.StorageProperties().getProjectSizeLimit().toBytes();
        if (total != null && total + incomingBytes > fallback) {
            throw new IllegalArgumentException(LangText.of("项目文件总大小超过20GB限制", "Project file storage exceeds the 20GB limit"));
        }
    }

    /**
     * 从本机绝对路径复制一份进项目目录（dev-board#409：桌面端「拖入 = 复制进来」）。
     *
     * <p>为什么不走 HTTP 上传：桌面端项目就是本机的一个文件夹，而微信/Finder 拖过来的
     * File 对象指向的是那一次拖拽的临时目录——等 createFile 那一趟往返回来，blob 常常
     * 已经失效（Chromium 报 ERR_UPLOAD_FILE_CHANGED，xhr 只给一句 Network Error），
     * 于是三次重试全挂，而 createFile 已经按模板物化出的空白 docx 就那么留在用户目录里。
     * 同一台机器上把字节 copy 过去既没有这个窗口，也不必让 5GB 的证据包在本机绕一圈 HTTP。
     *
     * <p>除了字节来源，其余一律与「一次传完的上传」等同：行由 {@link #createFile} 建
     * （filePath 服务端生成、同名仍是 FAIL、signalChange 照发），随后覆盖模板落盘并回写
     * 大小与修改时间。落盘失败或事务回滚时把这次新建的文件删掉——用户目录里不留空白占位。
     * 位置已被别的文件占着时加序号另存（{@link #importName}），返回行里是实际名字。
     */
    @Transactional
    public ProjectFile importLocalFile(Long projectId, Long parentId, String sourcePath, Long userId) {
        java.nio.file.Path source = resolveImportSource(projectId, userId, sourcePath);
        if (!java.nio.file.Files.isRegularFile(source, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throwIfSourceAccessDenied(source, sourcePath);
            // 目录与不存在的路径都落在这里：这个入口一次只收一个普通文件（目录走 importLocalPath）
            throw new IllegalArgumentException(LangText.of("源文件不存在或不是普通文件: ", "Source file does not exist or is not a regular file: ") + sourcePath);
        }
        long size;
        try {
            size = java.nio.file.Files.size(source);
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException(LangText.of("无法读取源文件: ", "Cannot read source file: ") + sourcePath);
        }
        requireWithinProjectSizeLimit(projectId, size);

        parentId = resolveParentId(projectId, parentId);
        String name = importName(projectId, parentId, source.getFileName().toString());
        int dot = name.lastIndexOf('.');
        String ext = dot > 0 ? name.substring(dot + 1).toLowerCase() : "";
        boolean isNew = removeOnRollbackIfNew(projectId, parentId, name);
        // wpsFileId 的形状与前端上传通道生成的一致（project_{pid}_doc_{ts}_{rand}），
        // 编辑器/上传接口的双查逻辑对两条路径没有区别
        String wpsFileId = "project_" + projectId + "_doc_" + System.currentTimeMillis()
                + "_" + UUID.randomUUID().toString().substring(0, 7);

        ProjectFile created = createFile(projectId, parentId, name, ext, size, null, wpsFileId, userId);

        try (java.io.InputStream in = java.nio.file.Files.newInputStream(source)) {
            storageServiceFactory.getStorageService().save(created.getFilePath(), in);
        } catch (Exception e) {
            log.warn("导入本机文件失败，回滚: source={}, target={}", LogSafe.chars(sourcePath), LogSafe.chars(created.getFilePath()), e);
            try {
                if (isNew) storageServiceFactory.getStorageService().delete(created.getFilePath());
            } catch (Exception ignored) {
                // 删不掉不影响「这次导入失败」这个结论
            }
            throw new IllegalArgumentException(LangText.of("复制文件失败: ", "Failed to copy file: ") + name);
        }

        created.setFileSize(size);
        created.setUpdatedAt(LocalDateTime.now());
        return projectFileRepository.save(created);
    }

    /**
     * 导入时用的名字。活着的完全同名项原样返回，由 createFile / createFolder 照旧拒绝；其余一律按 RENAME 规则取一个
     * 空着的名字：回收站里的、磁盘上的（含只差大小写或 Unicode 写法、磁盘认作同一个的）都算占用，导入不写到已有文件上。
     */
    private String importName(Long projectId, Long parentId, String sourceName) {
        String name = sourceName.trim();
        return projectFileRepository.existsByProjectIdAndParentIdAndNameAndIdNot(projectId, parentId, name, -1L)
                ? name : resolveConflictingName(projectId, parentId, name);
    }

    /** 这个位置现在磁盘上没有东西时登记一次撤销：事务回滚就删掉这次新建的文件（或空文件夹）。返回是否登记了。 */
    private boolean removeOnRollbackIfNew(Long projectId, Long parentId, String name) {
        String path = buildPhysicalPath(projectId, parentId, name);
        var storage = storageServiceFactory.getStorageService();
        if (storage.exists(path)) return false;
        onRollback(() -> { if (storage.exists(path)) storage.delete(path); });
        return true;
    }

    private static final java.util.concurrent.atomic.AtomicInteger UNDO_ORDER =
            new java.util.concurrent.atomic.AtomicInteger(Integer.MAX_VALUE);

    /** 事务回滚后撤销一步磁盘操作；后登记的先撤销。不在事务里时不登记。 */
    private void onRollback(Runnable undo) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) return;
        int order = UNDO_ORDER.decrementAndGet();
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override public int getOrder() { return order; }

                    @Override public void afterCompletion(int status) {
                        if (status != STATUS_ROLLED_BACK) return;
                        try { undo.run(); }
                        catch (Exception e) { log.error("Could not undo a disk change after rollback", LogSafe.trace(e)); }
                    }
                });
    }

    /**
     * import-local 两条路（单个文件 / 整个目录）共用的入口校验：项目与用户非空、路径可解析、
     * 必须是绝对路径、末段不是符号链接。「是不是普通文件」留给各自的调用点判断。
     */
    private java.nio.file.Path resolveImportSource(Long projectId, Long userId, String sourcePath) {
        if (projectId == null) {
            throw new IllegalArgumentException(LangText.of("项目 ID 不能为空", "Project ID must not be empty"));
        }
        if (userId == null) {
            throw new IllegalArgumentException(LangText.of("用户 ID 不能为空", "User ID must not be empty"));
        }
        return resolveLocalSourcePath(sourcePath);
    }

    /**
     * 「调用方指名一个本机绝对路径让服务端去读」这类入口共用的路径校验（import-local 与
     * 剪贴板按路径存文件，dev-board B14）：非空、可解析、必须是绝对路径、末段不是符号链接。
     * 只做路径形态校验；是不是普通文件、大小上限、local-mode 闸由各调用点自己把。
     */
    public static java.nio.file.Path resolveLocalSourcePath(String sourcePath) {
        if (!StringUtils.hasText(sourcePath)) {
            throw new IllegalArgumentException(LangText.of("源文件路径不能为空", "Source path must not be empty"));
        }
        java.nio.file.Path source;
        try {
            source = java.nio.file.Paths.get(sourcePath).normalize();
        } catch (Exception e) {
            throw new IllegalArgumentException(LangText.of("源文件路径非法: ", "Invalid source path: ") + sourcePath);
        }
        if (!source.isAbsolute()) {
            throw new IllegalArgumentException(LangText.of("源文件路径必须是绝对路径: ", "Source path must be absolute: ") + sourcePath);
        }
        // 符号链接不跟随：跟随了就等于允许调用方拿一个链接把项目目录外的任意文件复制进来。
        // 只看末段——祖先目录是链接是常态（macOS 的 /var -> /private/var 就是），拿
        // toRealPath 去比会把正常的临时目录路径一并误伤。
        if (java.nio.file.Files.isSymbolicLink(source)) {
            throw new IllegalArgumentException(LangText.of("不支持导入符号链接: ", "Symbolic links are not supported: ") + sourcePath);
        }
        return source;
    }

    /** 一次 import-local 的产物：顶层行（文件或文件夹）、真正落盘的文件行、被跳过的条目数。 */
    public static class ImportLocalResult {
        private final ProjectFile root;
        private final List<ProjectFile> importedFiles;
        private final int skippedCount;

        public ImportLocalResult(ProjectFile root, List<ProjectFile> importedFiles, int skippedCount) {
            this.root = root;
            this.importedFiles = importedFiles;
            this.skippedCount = skippedCount;
        }

        /** 顶层创建出来的行：导入单个文件时是文件行，导入目录时是那个文件夹行。 */
        public ProjectFile getRoot() {
            return root;
        }

        /** 本次真正复制进来的文件行（不含文件夹），后置钩子按它逐个跑。 */
        public List<ProjectFile> getImportedFiles() {
            return importedFiles;
        }

        /** 树里被跳过的条目数：符号链接、设备/管道等特殊文件、读不到的条目。 */
        public int getSkippedCount() {
            return skippedCount;
        }
    }

    /**
     * 从本机绝对路径导入：普通文件复制一份进来（{@link #importLocalFile}），
     * 目录则把整棵树复制进来——资源管理器现在也收整个文件夹的拖入。
     *
     * <p>入口校验（绝对路径、不跟随符号链接、单机模式与归属由控制器把）一律不变，
     * 只把原来那条「必须是普通文件」的拒绝换成分流：普通文件走老路，目录走
     * {@link #importLocalDirectory}，其余形态（不存在、设备/管道等）照旧拒绝。
     */
    @Transactional
    public ImportLocalResult importLocalPath(Long projectId, Long parentId, String sourcePath, Long userId) {
        java.nio.file.Path source = resolveImportSource(projectId, userId, sourcePath);
        if (java.nio.file.Files.isRegularFile(source, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            ProjectFile created = importLocalFile(projectId, parentId, sourcePath, userId);
            return new ImportLocalResult(created, List.of(created), 0);
        }
        if (java.nio.file.Files.isDirectory(source, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return importLocalDirectory(projectId, parentId, source, userId);
        }
        throwIfSourceAccessDenied(source, sourcePath);
        throw new IllegalArgumentException(LangText.of("源文件不存在或不是普通文件: ", "Source file does not exist or is not a regular file: ") + sourcePath);
    }

    private static void throwIfSourceAccessDenied(java.nio.file.Path source, String sourcePath) {
        try {
            java.nio.file.Files.readAttributes(
                    source,
                    java.nio.file.attribute.BasicFileAttributes.class,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS);
        } catch (java.nio.file.AccessDeniedException e) {
            throw new IllegalArgumentException(LangText.branded(
                    "无权读取源文件（请在 macOS「系统设置 → 隐私与安全性 → 完全磁盘访问权限」中开启 [[brand]]）: ",
                    "Permission denied reading source file (grant Full Disk Access to [[brand]] in macOS System Settings): ")
                    + sourcePath);
        } catch (java.nio.file.FileSystemException e) {
            String reason = e.getReason() != null ? e.getReason() : e.getMessage();
            if (reason != null && (reason.contains("Operation not permitted") || reason.contains("Permission denied"))) {
                throw new IllegalArgumentException(LangText.branded(
                        "无权读取源文件（请在 macOS「系统设置 → 隐私与安全性 → 完全磁盘访问权限」中开启 [[brand]]）: ",
                        "Permission denied reading source file (grant Full Disk Access to [[brand]] in macOS System Settings): ")
                        + sourcePath);
            }
        } catch (Exception ignored) {
            // NoSuchFileException 等按原有的「源文件不存在或不是普通文件」处理
        }
    }

    /**
     * 把整个目录复制进项目：顶层建一个同名文件夹行，子目录建文件夹行，普通文件逐个走
     * {@link #importLocalFile}（复制逻辑只有那一份）。
     *
     * <p>三条与单文件路径对齐的规矩：
     * <ul>
     * <li><b>顶层同名报错</b>——用的就是 {@link #createFolder} 那道同名查重，不改名不覆盖；
     *     位置已被占着时加序号，规则同单个文件（{@link #importName}）；</li>
     * <li><b>额度先算后拷</b>——先摊平整棵树、把普通文件的字节加总，与
     *     {@code sumSizeByProjectId} 一起过项目总量闸，拦住时一行不建、一个字节不落盘；</li>
     * <li><b>跳过而不是报错</b>——树里的符号链接（跟随了等于把项目目录外的文件复制进来）、
     *     设备/管道等特殊文件、读不到的条目只计数；点开头的目录与 {@code ~$} 锁文件
     *     按磁盘扫描同一条规则（{@link LocalProjectService#isIgnoredEntryName}）静默略过，
     *     {@code .awd}/{@code .git} 这些项目自己的元数据目录都在里面。</li>
     * </ul>
     *
     * <p>版本变更信号不额外发：createFolder/createFile 各自已经 signalChange，与逐个文件
     * 拖进来时的行为一致。
     */
    private ImportLocalResult importLocalDirectory(Long projectId, Long parentId,
                                                   java.nio.file.Path source, Long userId) {
        java.nio.file.Path topName = source.getFileName();
        if (topName == null) {
            throw new IllegalArgumentException(LangText.of("源文件路径非法: ", "Invalid source path: ") + source);
        }

        // 先摊平成一张有序计划（父目录一定排在孩子前面），再动手：额度必须在复制之前判定
        java.util.LinkedHashMap<java.nio.file.Path, Boolean> plan = new java.util.LinkedHashMap<>();
        final long[] totalBytes = {0L};
        final int[] skipped = {0};
        try {
            java.nio.file.Files.walkFileTree(source, java.util.Collections.emptySet(), Integer.MAX_VALUE,
                    new java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                @Override
                public java.nio.file.FileVisitResult preVisitDirectory(
                        java.nio.file.Path dir, java.nio.file.attribute.BasicFileAttributes attrs) {
                    if (dir.equals(source)) {
                        return java.nio.file.FileVisitResult.CONTINUE;
                    }
                    if (dir.getFileName().toString().startsWith(".")) {
                        return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                    }
                    plan.put(dir, Boolean.TRUE);
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override
                public java.nio.file.FileVisitResult visitFile(
                        java.nio.file.Path file, java.nio.file.attribute.BasicFileAttributes attrs) {
                    if (LocalProjectService.isIgnoredEntryName(file.getFileName().toString())) {
                        return java.nio.file.FileVisitResult.CONTINUE;
                    }
                    if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
                        skipped[0]++;
                        return java.nio.file.FileVisitResult.CONTINUE;
                    }
                    plan.put(file, Boolean.FALSE);
                    totalBytes[0] += attrs.size();
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override
                public java.nio.file.FileVisitResult visitFileFailed(
                        java.nio.file.Path file, java.io.IOException exc) {
                    log.warn("导入目录时无法访问，跳过: {} ({})", LogSafe.chars(file), exc.getMessage());
                    skipped[0]++;
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException(LangText.of("无法读取源目录: ", "Cannot read source directory: ") + source);
        }

        requireWithinProjectSizeLimit(projectId, totalBytes[0]);

        ProjectFile rootFolder = importFolder(projectId, resolveParentId(projectId, parentId), topName.toString(), userId);
        java.util.Map<java.nio.file.Path, Long> dirIds = new java.util.HashMap<>();
        dirIds.put(source, rootFolder.getId());
        List<ProjectFile> imported = new ArrayList<>();
        for (java.util.Map.Entry<java.nio.file.Path, Boolean> entry : plan.entrySet()) {
            java.nio.file.Path path = entry.getKey();
            Long dirId = dirIds.get(path.getParent());
            if (dirId == null) {
                continue; // 父目录被跳过，整条分支一起放弃
            }
            if (Boolean.TRUE.equals(entry.getValue())) {
                ProjectFile folder = importFolder(projectId, dirId, path.getFileName().toString(), userId);
                dirIds.put(path, folder.getId());
            } else {
                imported.add(importLocalFile(projectId, dirId, path.toString(), userId));
            }
        }
        return new ImportLocalResult(rootFolder, imported, skipped[0]);
    }

    private ProjectFile importFolder(Long projectId, Long parentId, String sourceName, Long userId) {
        String name = importName(projectId, parentId, sourceName);
        removeOnRollbackIfNew(projectId, parentId, name);
        return createFolder(projectId, parentId, name, userId);
    }

    /**
     * RENAME 策略：同名时在扩展名前插入 " (n)" 直到不冲突，上限 1000 次尝试
     * （超出后大概率是查询本身有问题，抛错比死循环/无限重试更安全）。
     *
     * <p>「冲突」同时看两处，任一命中都继续加序号：
     * <ul>
     * <li>数据库里<b>含回收站</b>的同名行（{@code existsByProjectIdAndParentIdAndNameIncludingDeleted}，
     *     不过滤 isDeleted；常规查重的 {@code existsByProjectIdAndParentIdAndNameAndIdNot} 只看活着的行）。
     *     软删除只翻 isDeleted 不动磁盘，回收站里那份「a.pdf」的字节仍躺在按名字算出的 filePath 上；
     *     若只查活着的行就把「a.pdf」判为可用，调用方随后 save/move(REPLACE_EXISTING) 会把回收站文件盖掉，
     *     律师一还原拿到的是新文件的内容。</li>
     * <li>物理目标路径已存在（行被彻底删了但文件残留、或外部写入）。</li>
     * </ul>
     */
    private String resolveConflictingName(Long projectId, Long parentId, String name) {
        return resolveConflictingName(projectId, parentId, name, java.util.Set.of());
    }

    /** 同上，另避开 used 里的名字（{@link #foldPath} 之后的写法）。 */
    private String resolveConflictingName(Long projectId, Long parentId, String name, java.util.Set<String> used) {
        if (!used.contains(foldPath(name)) && claimPath(buildPhysicalPath(projectId, parentId, name))
                && !conflictingNameTaken(projectId, parentId, name)) {
            return name;
        }
        String base = name;
        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0 && dot < name.length() - 1) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        for (int i = 1; i <= 1000; i++) {
            String candidate = base + " (" + i + ")" + ext;
            if (!used.contains(foldPath(candidate)) && claimPath(buildPhysicalPath(projectId, parentId, candidate))
                    && !conflictingNameTaken(projectId, parentId, candidate)) {
                return candidate;
            }
        }
        throw new IllegalArgumentException(LangText.of("该文件夹下同名文件过多，请手动改名: ", "Too many files with this name in this folder; please rename manually: ") + name);
    }

    /** 同一文件夹下该名字是否已被占用（含回收站与磁盘上的同名文件）；脱敏副本据此加序号。 */
    public boolean isNameTaken(Long projectId, Long parentId, String candidate) {
        return conflictingNameTaken(projectId, parentId == null || parentId == 0L ? null : parentId, candidate);
    }

    /** 新文件的名字与它的存储路径，由 {@link #availablePlace} 一起算出，两者总是对应的。 */
    public record NewFilePlace(String name, String filePath) {}

    /**
     * 新文件在这个文件夹里能用的位置：没被占用就是原名，被占用（口径同上）按 RENAME 规则加 " (n)"。
     * 文件夹不在本项目里、已删除或不是文件夹时抛 IllegalArgumentException。
     */
    public NewFilePlace availablePlace(Long projectId, Long parentId, String name) {
        parentId = resolveParentId(projectId, parentId);
        String free = resolveConflictingName(projectId, parentId, name.trim());
        return new NewFilePlace(free, buildPhysicalPath(projectId, parentId, free));
    }

    /** 新建的文件会不会落在旧内容身上：同一文件夹的回收站里有同名的，或磁盘上那个位置已经有东西。要在排除在用的同名文件之后问。 */
    private boolean nameHeldByOldContent(Long projectId, Long parentId, String name) {
        return storageServiceFactory.getStorageService().exists(buildPhysicalPath(projectId, parentId, name))
                || getAllChildrenIncludingDeleted(projectId, parentId).stream()
                        .anyMatch(r -> Boolean.TRUE.equals(r.getIsDeleted()) && name.equals(r.getName()));
    }

    private boolean conflictingNameTaken(Long projectId, Long parentId, String candidate) {
        if (projectFileRepository.existsByProjectIdAndParentIdAndNameIncludingDeleted(projectId, parentId, candidate)) {
            return true;
        }
        String physicalPath = buildPhysicalPath(projectId, parentId, candidate);
        return storageServiceFactory.getStorageService().exists(physicalPath);
    }

    private ProjectMemberService projectMembers;

    @org.springframework.beans.factory.annotation.Autowired
    public void setProjectMembers(@org.springframework.context.annotation.Lazy ProjectMemberService projectMembers) {
        this.projectMembers = projectMembers;
    }

    /** 这个人能否改这个项目里的文件；缺项目、缺用户或查不了权限都算不能。 */
    public boolean canWrite(Long projectId, Long userId) {
        return projectId != null && userId != null && projectMembers != null
                && projectMembers.hasWritePermission(projectId, userId);
    }

    // ---- 带项目编号的改名 / 移动 / 删除：不经过 Controller 的入口（AI 工具）用这几个 ----

    /** 文件必须属于该项目、不在回收站里，调用人必须能写；否则与「文件不存在」同一句。 */
    private void requireWritable(Long projectId, Long fileId, Long userId) {
        ProjectFile file = fileId == null ? null : projectFileRepository.findById(fileId).orElse(null);
        if (file == null || Boolean.TRUE.equals(file.getIsDeleted())
                || !Objects.equals(projectId, file.getProjectId()) || !canWrite(projectId, userId)) {
            throw new IllegalArgumentException(LangText.of("文件不存在: ", "File not found: ") + fileId);
        }
    }

    @Transactional
    public ProjectFile rename(Long projectId, Long fileId, String newName, Long userId) {
        requireWritable(projectId, fileId, userId);
        return rename(fileId, newName, userId);
    }

    @Transactional
    public ProjectFile move(Long projectId, Long fileId, Long newParentId, Integer newSortOrder, Long userId) {
        requireWritable(projectId, fileId, userId);
        return move(fileId, newParentId, newSortOrder, userId);
    }

    @Transactional
    public void delete(Long projectId, Long fileId, Long userId) {
        requireWritable(projectId, fileId, userId);
        delete(fileId, userId);
    }

    /**
     * 重命名文件或文件夹。前置条件：调用方已完成归属与权限校验；AI 工具等入口用带 projectId 的重载。
     */
    @Transactional
    public ProjectFile rename(Long fileId, String newName, Long userId) {
        if (fileId == null) {
            throw new IllegalArgumentException(LangText.of("文件 ID 不能为空", "File ID must not be empty"));
        }
        if (!StringUtils.hasText(newName)) {
            throw new IllegalArgumentException(LangText.of("新名称不能为空", "New name must not be empty"));
        }
        validateNodeName(newName);

        ProjectFile file = projectFileRepository.findById(fileId)
                .orElseThrow(() -> new IllegalArgumentException(LangText.of("文件不存在: ", "File not found: ") + fileId));

        requireManagedFile(file);

        if (cloudStorageQuota != null) cloudStorageQuota.lockFileForWrite(file);

        // 权限检查已移至 Controller 层，这里不再检查创建者身份

        String oldName = file.getName();
        String oldFilePath = file.getFilePath();
        // 本地文件夹项目里的文件夹：改名前记下它在磁盘上的目录，落库后整体搬过去（dev-board#885）
        java.nio.file.Path oldLocalDir = Boolean.TRUE.equals(file.getIsFolder())
                ? localFolderDir(file.getProjectId(), file.getParentId(), oldName) : null;
        
        // 处理文件名：如果是文件，确保保留文件后缀
        String finalNewName = newName.trim();
        if (!file.getIsFolder()) {
            // 检查原文件名是否有后缀
            String oldExtension = "";
            int lastDotIndex = oldName.lastIndexOf('.');
            if (lastDotIndex > 0 && lastDotIndex < oldName.length() - 1) {
                oldExtension = oldName.substring(lastDotIndex);
            }
            
            // 如果新名称不包含后缀，但原名称有后缀，则保留原后缀
            if (!finalNewName.contains(".") && StringUtils.hasText(oldExtension)) {
                finalNewName = finalNewName + oldExtension;
            }
            // 如果新名称不包含后缀，且原名称也没有后缀，但 fileType 存在，则添加 fileType 后缀
            else if (!finalNewName.contains(".") && !StringUtils.hasText(oldExtension) 
                    && StringUtils.hasText(file.getFileType())) {
                finalNewName = finalNewName + "." + file.getFileType();
            }
        }

        requirePaths(physicalKey(file), buildPhysicalPath(file.getProjectId(), file.getParentId(), finalNewName));

        // 检查同名文件是否存在。必须用补完后缀的最终名字来查——用户只填主名时后缀会被自动补回，
        // 拿裸名字查重会放过与既有同后缀文件的碰撞，物理路径又由名字派生，会覆盖掉对方的内容。
        if (projectFileRepository.existsByProjectIdAndParentIdAndNameAndIdNot(
                file.getProjectId(), file.getParentId(), finalNewName, fileId)
                || placeHeldByOldContent(file, file.getParentId(), finalNewName)) {
            throw new IllegalArgumentException(LangText.of("该文件夹下已存在同名文件/文件夹: ", "A file or folder with this name already exists: ") + finalNewName);
        }

        // 更新文件名
        file.setName(finalNewName);
        file.setUpdatedAt(LocalDateTime.now());

        // 如果是文件（非文件夹），需要更新 filePath 并重命名物理文件
        if (!file.getIsFolder() && StringUtils.hasText(oldFilePath)) {
            if (diskNameUsedByLiveRow(file.getProjectId(), file.getParentId(), finalNewName, fileId)) {
                throw new IllegalArgumentException(LangText.of("该文件夹下已存在同名文件/文件夹: ", "A file or folder with this name already exists: ") + finalNewName);
            }
            // 构建新的文件路径
            String newFilePath = buildPhysicalPath(file.getProjectId(), file.getParentId(), finalNewName);
            file.setFilePath(newFilePath);
            
            // 重命名物理文件
            try {
                movePhysicalFile(oldFilePath, newFilePath);
                log.info("物理文件重命名成功: fileId={}, oldPath={}, newPath={}", fileId, LogSafe.chars(oldFilePath), LogSafe.chars(newFilePath));
            } catch (Exception e) {
                // 文件还在原处就整笔不改；原文件本来就不在时只改登记
                if (storageServiceFactory.getStorageService().exists(oldFilePath)) {
                    throw new IllegalArgumentException(LangText.of(
                            "文件没能改名，原文件没有改动。可能正被其他程序占用，或名称里有系统不支持的字符",
                            "The file could not be renamed and was left unchanged. It may be in use by another program, or the name may contain characters the system does not support"));
                }
                log.warn("物理文件重命名失败，继续更新数据库记录: fileId={}, oldPath={}, newPath={}", 
                    fileId, LogSafe.chars(oldFilePath), LogSafe.chars(newFilePath), e);
                // 如果物理文件重命名失败，回滚 filePath
                file.setFilePath(oldFilePath);
            }
        }

        ProjectFile renamed = projectFileRepository.save(file);
        if (oldLocalDir != null) {
            relocateLocalFolder(oldLocalDir, renamed);
        }
        signalChange(renamed.getProjectId(), userId);
        return renamed;
    }

    /**
     * 本地文件夹项目里，文件已在 Finder 里被改名 / 移动（磁盘上已经是新位置）：
     * 只把这一行改指到新位置，<b>不碰磁盘</b>、id 不变（BUG-14 / v0.49.0 C4-03）。
     * 与 {@link #rename} 的区别：那条是应用发起的改名，要自己搬物理文件；这里物理文件
     * 已经被外部搬好了，再 move 一次只会失败并把 filePath 回滚到旧路径。
     * 保留 id 是关键：已打开的编辑器按 id 保存，id 不变保存才会落到新路径。
     */
    @Transactional
    public ProjectFile relinkExternallyMoved(Long fileId, Long newParentId, String newName, String logicalPath, Long userId) {
        ProjectFile file = projectFileRepository.findById(fileId)
                .orElseThrow(() -> new IllegalArgumentException(LangText.of("文件不存在: ", "File not found: ") + fileId));
        requireManagedFile(file);
        String newPath = requireProjectScopedPath(file.getProjectId(), logicalPath);
        if (pathBusy(file.getProjectId(), file.getFilePath()) || pathBusy(file.getProjectId(), newPath)) {
            throw new PathBusyException();
        }
        // 对账读完清单之后应用自己改过这一行，或新位置已经有登记：不是外部改名
        var storage = storageServiceFactory.getStorageService();
        if (Boolean.TRUE.equals(file.getIsDeleted()) || storage != null && storage.exists(file.getFilePath())
                || projectFileRepository.existsByProjectIdAndParentIdAndNameAndIdNot(file.getProjectId(), newParentId, newName, fileId)) {
            throw new IllegalArgumentException("File is no longer missing or its new place is already registered: " + fileId);
        }
        file.setParentId(newParentId);
        file.setName(newName);
        file.setFilePath(newPath);
        file.setUpdatedAt(LocalDateTime.now());
        ProjectFile saved = projectFileRepository.save(file);
        log.info("外部改名/移动已对齐: fileId={}, newPath={}", fileId, LogSafe.chars(saved.getFilePath()));
        signalChange(saved.getProjectId(), userId);
        return saved;
    }

    /**
     * 软删除文件或文件夹（移入回收站）
     */
    @Transactional
    public void delete(Long fileId, Long userId) {
        if (fileId == null) {
            throw new IllegalArgumentException(LangText.of("文件 ID 不能为空", "File ID must not be empty"));
        }

        ProjectFile file = projectFileRepository.findById(fileId)
                .orElseThrow(() -> new IllegalArgumentException(LangText.of("文件不存在: ", "File not found: ") + fileId));

        // 权限检查已移至 Controller 层，这里不再检查创建者身份

        // 递归软删除
        softDeleteRecursive(file);
        signalChange(file.getProjectId(), userId);
    }

    /**
     * The user deletes a file or folder in the app. Only the deletions made through these ByHand methods and
     * {@link #batchDelete} take the cloud backup with them (dev-board#3025); the AI, clean-up code and the folder
     * check use the plain ones.
     */
    @Transactional
    public void deleteByHand(Long fileId, Long userId) {
        rememberDeletedByHand(fileId, false);
        delete(fileId, userId);
    }

    /** The user empties the recycle bin, see {@link #deleteByHand}. */
    @Transactional
    public void permDeleteByHand(Long fileId, Long userId, boolean diskHandled) {
        rememberDeletedByHand(fileId, true);
        permDelete(fileId, userId, diskHandled);
    }

    /** {@code recycled}: also what was already in the recycle bin below this folder. */
    private void rememberDeletedByHand(Long fileId, boolean recycled) {
        // The official cloud has no backups of its own files.
        if (handDeletedFiles == null || cloudStorageQuota != null && cloudStorageQuota.isEnabled()) return;
        ProjectFile top = fileId == null ? null : projectFileRepository.findById(fileId).orElse(null);
        if (top == null) return;
        List<ProjectFile> tree = new ArrayList<>();
        collectSubtree(top, tree);
        java.util.Set<String> known = new java.util.HashSet<>();
        for (var row : handDeletedFiles.findByProjectId(top.getProjectId())) known.add(row.getFileUid());
        for (ProjectFile file : tree) {
            if (Boolean.TRUE.equals(file.getIsFolder()) || !StringUtils.hasText(file.getUid())
                    || !recycled && Boolean.TRUE.equals(file.getIsDeleted()) || !known.add(file.getUid())) continue;
            var row = new com.checkba.model.entity.HandDeletedFile();
            row.setProjectId(file.getProjectId());
            row.setFileUid(file.getUid());
            row.setDeletedAt(LocalDateTime.now());
            handDeletedFiles.save(row);
        }
    }

    /** These files are back, or left the disk without the user deleting them. */
    private void forgetDeletedByHand(ProjectFile top) {
        if (handDeletedFiles == null) return;
        var rows = handDeletedFiles.findByProjectId(top.getProjectId());
        if (rows.isEmpty()) return;
        List<ProjectFile> tree = new ArrayList<>();
        collectSubtree(top, tree);
        java.util.Set<String> live = new java.util.HashSet<>();
        for (ProjectFile file : tree) if (!Boolean.TRUE.equals(file.getIsDeleted())) live.add(file.getUid());
        handDeletedFiles.deleteAll(rows.stream().filter(row -> live.contains(row.getFileUid())).toList());
    }

    private void softDeleteRecursive(ProjectFile file) {
        requireManagedFile(file);
        // 如果是文件夹，递归软删除子文件
        if (Boolean.TRUE.equals(file.getIsFolder())) {
            List<ProjectFile> children = projectFileRepository.findByProjectIdAndParentIdAndIsDeletedFalseOrderBySortOrderAsc(
                    file.getProjectId(), file.getId());
            for (ProjectFile child : children) {
                softDeleteRecursive(child);
            }
        }
        
        // 标记为已删除
        file.setIsDeleted(true);
        file.setDeletedAt(LocalDateTime.now());
        projectFileRepository.save(file);
    }

    /**
     * 彻底删除文件或文件夹（物理删除 + 数据库删除）。
     * 幂等：行已经不在（同一批里先删的父文件夹级联带走了它）就是目标已达成，直接返回——
     * 此前这里抛「文件不存在」，回收站批量彻底删除 100/104 失败、重试次次失败（v0.49.0 BUG-03）。
     */
    @Transactional
    public void permDelete(Long fileId, Long userId) {
        if (fileId == null) {
            throw new IllegalArgumentException(LangText.of("文件 ID 不能为空", "File ID must not be empty"));
        }

        // 注意：findById 默认查所有（包括 isDeleted=true）
        ProjectFile file = projectFileRepository.findById(fileId).orElse(null);
        if (file == null) {
            log.info("彻底删除：记录已不存在，按已删除处理 fileId={}", fileId);
            return;
        }

        // 权限检查已移至 Controller 层，这里不再检查创建者身份
        if (cloudStorageQuota != null) cloudStorageQuota.lockFileForCleanup(file);
        purgeRecursive(file, true);
    }

    /**
     * 彻底删除，但磁盘这一半已由调用方处理（dev-board#1051）：桌面壳先把
     * {@link #diskPathsForPurge} 报出的路径送进系统废纸篓，成功后再调这里只清行。
     * diskHandled=false 时与 {@link #permDelete(Long, Long)} 完全相同。
     */
    @Transactional
    public void permDelete(Long fileId, Long userId, boolean diskHandled) {
        if (!diskHandled || (cloudStorageQuota != null && cloudStorageQuota.isEnabled())) {
            // A client cannot attest that bytes on the official cloud disk have been deleted.
            permDelete(fileId, userId);
            return;
        }
        if (fileId == null) {
            throw new IllegalArgumentException(LangText.of("文件 ID 不能为空", "File ID must not be empty"));
        }
        ProjectFile file = projectFileRepository.findById(fileId).orElse(null);
        if (file == null) {
            log.info("彻底删除（磁盘已由调用方处理）：记录已不存在，按已删除处理 fileId={}", fileId);
            return;
        }
        purgeRecursive(file, false);
    }

    /**
     * 彻底删除这一行（含子孙）时会从磁盘移走的物理绝对路径（dev-board#1051）。
     * 与 {@link #permDelete(Long, Long)} 的磁盘半边同一份判定（缓存区目录、还有别的登记指着的
     * 路径都不在其中），再把落在另一条路径之下的路径去掉——移走文件夹目录已经带走了它们，
     * 逐个再送一次废纸篓只会留下一堆零散条目。行已不在时回空表（幂等，与 permDelete 一致）。
     */
    public List<java.nio.file.Path> diskPathsForPurge(Long fileId) {
        ProjectFile file = fileId == null ? null : projectFileRepository.findById(fileId).orElse(null);
        if (file == null || storageResolver == null) {
            return List.of();
        }
        requireManagedFile(file);
        List<java.nio.file.Path> resolved = new ArrayList<>();
        for (String key : collectPhysicalTargets(file)) {
            resolved.add(storageResolver.resolve(key));
        }
        List<java.nio.file.Path> out = new ArrayList<>();
        for (java.nio.file.Path p : resolved) {
            boolean covered = resolved.stream().anyMatch(o -> !o.equals(p) && p.startsWith(o));
            if (!covered && !out.contains(p)) out.add(p);
        }
        return out;
    }

    /**
     * 本地文件夹项目对账专用：磁盘上已经不存在的行直接出索引（连同子孙，含其中回收站里的行），
     * <b>不进回收站、不碰磁盘</b>。回收站只收律师在应用里亲手删的东西——软删除不动磁盘，
     * 还原得回来；Finder 里删掉的字节已经不在了，进回收站既还原不出内容、彻底删除又撞
     * 「文件不存在」，一次外部清理 100 个文件就在回收站里留 100 条幽灵（v0.49.0 BUG-02，
     * 0.48 BUG-005 同源）。内容若要找回，走版本记录（本次变化照常发版本信号）。
     *
     * @return 行确实存在并被移除时为 true；已经不在（父文件夹先被移除时级联带走）为 false
     */
    @Transactional
    public boolean forgetVanished(Long fileId, Long userId) {
        ProjectFile file = fileId == null ? null : projectFileRepository.findById(fileId).orElse(null);
        if (file == null) {
            return false;
        }
        forgetDeletedByHand(file);
        purgeRecursive(file, false);
        signalChange(file.getProjectId(), userId);
        return true;
    }

    /**
     * 同上，但先占住对账看到的那条路径，再读最新的行判一次（dev-board#3044）：对账读完清单之后，应用自己可能正在、
     * 或已经把它改了名、移走。先占后读，读到的就是对方提交之后的样子。没有移除时回 false。
     * {@code beforeForget} 在确定要移除之后、同一事务里跑：没移除的行不能留下「曾经不见过」的记忆。
     */
    @Transactional
    public boolean forgetVanished(Long projectId, Long fileId, String path, Long userId,
                                  java.util.function.Predicate<ProjectFile> stillMissing,
                                  java.util.function.Consumer<ProjectFile> beforeForget) {
        if (pathBusy(projectId, path)) return false;
        ProjectFile file = projectFileRepository.findById(fileId).orElse(null);
        if (file == null || Boolean.TRUE.equals(file.getIsDeleted())
                || !path.equals(physicalKey(file)) || !stillMissing.test(file)) return false;
        beforeForget.accept(file);
        return forgetVanished(fileId, userId);
    }

    /** 递归移除行（子孙含已软删除的，否则删不干净）；deletePhysical=false 时一个字节都不碰磁盘。 */
    private void purgeRecursive(ProjectFile file, boolean deletePhysical) {
        requireManagedFile(file);
        if (deletePhysical) {
            deletePhysicalTargets(collectPhysicalTargets(file));
        }
        purgeRows(file);
    }

    private void requireManagedFile(ProjectFile file) {
        if (ddOriginalGuard != null) ddOriginalGuard.requireMutableTree(file);
        if (StringUtils.hasText(file.getExternalPath())) throw new IllegalArgumentException(LangText.of(
                "独立文件请在 Finder 或资源管理器中移动、改名或删除",
                "Move, rename or delete standalone files in Finder or File Explorer"));
    }

    /** 这一行在磁盘上对应的逻辑路径：文件取 filePath，文件夹按祖先链现拼。 */
    private String physicalKey(ProjectFile file) {
        if (Boolean.TRUE.equals(file.getIsFolder())) {
            return buildPhysicalPath(file.getProjectId(), file.getParentId(), file.getName());
        }
        return file.getFilePath();
    }

    /**
     * 彻底删除要从磁盘移走的逻辑路径，子孙在前、文件夹在后（文件夹目录要等里面删空才删得掉）。
     * 子孙含已软删除的，否则删不干净。磁盘半边（删字节 / 送废纸篓）与行半边（{@link #purgeRows}）
     * 共用这一份判定。
     */
    private List<String> collectPhysicalTargets(ProjectFile file) {
        List<String> out = new ArrayList<>();
        List<ProjectFile> purging = new ArrayList<>();
        collectSubtree(file, purging);
        java.util.Set<Long> ids = new java.util.HashSet<>();
        for (ProjectFile f : purging) ids.add(f.getId());
        OtherRows others = otherRows(file.getProjectId(), ids);
        for (ProjectFile f : purging) collectPhysicalTarget(f, others, out);
        return out;
    }

    /** 子孙在前、自己在后。 */
    private void collectSubtree(ProjectFile file, List<ProjectFile> out) {
        if (Boolean.TRUE.equals(file.getIsFolder())) {
            for (ProjectFile child : getAllChildrenIncludingDeleted(file.getProjectId(), file.getId())) {
                collectSubtree(child, out);
            }
        }
        out.add(file);
    }

    private void collectPhysicalTarget(ProjectFile file, OtherRows others, List<String> out) {
        String filePath = physicalKey(file);
        // 根级文件缓存区：回收站里的旧缓存区与活着的缓存区同名同位置，物理目录是同一个——
        // 按目录删会把活着的缓存区里的文件字节一起删掉。子文件已按各自 filePath 收进来了。
        if (StringUtils.hasText(filePath) && !isRootStagingFolder(file)
                && !physicalPathUsedByOtherRow(file, filePath, others)) {
            out.add(filePath);
        }
    }

    private void deletePhysicalTargets(List<String> paths) {
        for (String path : paths) {
            try {
                storageServiceFactory.getStorageService().delete(path);
                log.info("物理文件/文件夹彻底删除成功: path={}", LogSafe.chars(path));
            } catch (Exception e) {
                if (cloudStorageQuota != null && cloudStorageQuota.isEnabled()) {
                    throw new IllegalStateException("Cloud file deletion failed; retaining its storage record", e);
                }
                log.warn("物理文件/文件夹彻底删除失败，继续删除数据库记录: path={}", LogSafe.chars(path), e);
            }
        }
    }

    /** 只删行（含子孙）与行上挂的派生数据，不碰磁盘。 */
    private void purgeRows(ProjectFile file) {
        Long fileId = file.getId();
        if (Boolean.TRUE.equals(file.getIsFolder())) {
            for (ProjectFile child : getAllChildrenIncludingDeleted(file.getProjectId(), fileId)) {
                purgeRows(child);
            }
        }

        // 记录文件路径用于向量库刷新
        String filePath = physicalKey(file);

        // 证据链接级联：删该文件的 target，target 清空的 link 标 orphan（软删不走这里，面板灰显即可）
        evidenceLinkService.onFilePurged(file.getProjectId(), fileId);

        // dev-board#2801: earlier versions still hold the file, and going back to one must bring it back marked
        if (rememberedAiMarks != null && filePath != null && !Boolean.TRUE.equals(file.getIsFolder())
                && ProjectFileAccessService.isKeptFromAi(file)) {
            com.checkba.model.entity.RememberedAiMark mark = new com.checkba.model.entity.RememberedAiMark();
            mark.setProjectId(file.getProjectId());
            mark.setFilePath(filePath);
            mark.setFileUid(file.getUid() == null ? "" : file.getUid());
            mark.setBlockedAt(file.getAiBlockedAt());
            mark.setRedactedFileId(file.getAiRedactedFileId());
            rememberedAiMarks.save(mark);
        }

        ProjectFileAccessService.beforePurge(file, projectFileRepository);
        // 删除数据库记录
        projectFileRepository.deleteById(fileId);

        // 触发向量库增量刷新（文件删除）
        if (file.getProjectId() != null && filePath != null) {
            projectRagService.refreshProjectKnowledgeIncremental(
                    String.valueOf(file.getProjectId()), filePath);
        }
    }

    /**
     * 这次彻底删除之外的全部登记（含回收站里的，还原要用那份字节）占着哪些磁盘位置。键是 {@link #foldPath} 归一后的写法。
     * occupied 收每个文件的路径和它的各级目录；文件夹自己的路径要现算，先按名字分组，用到时再算。
     */
    private record OtherRows(java.util.Map<String, java.util.Set<String>> occupied,
                             java.util.Map<String, List<ProjectFile>> foldersByName) {}

    private OtherRows otherRows(Long projectId, java.util.Set<Long> purging) {
        OtherRows others = new OtherRows(new java.util.HashMap<>(), new java.util.HashMap<>());
        if (projectId == null) return others;
        for (ProjectFile r : projectFileRepository.findByProjectId(projectId)) {
            if (purging.contains(r.getId())) continue;
            if (Boolean.TRUE.equals(r.getIsFolder())) {
                if (r.getName() != null) others.foldersByName().computeIfAbsent(foldPath(r.getName()), k -> new ArrayList<>()).add(r);
                continue;
            }
            for (String path = r.getFilePath(); StringUtils.hasText(path);
                 path = path.contains("/") ? path.substring(0, path.lastIndexOf('/')) : null) {
                // 这个目录登记过，它的上级也都登记过
                if (!others.occupied().computeIfAbsent(foldPath(path), k -> new java.util.HashSet<>()).add(path)) break;
            }
        }
        return others;
    }

    /**
     * 这个物理路径是否还有别的登记指着（dev-board#1020）：有就只删行、不碰磁盘。软删除不动磁盘，所以回收站里的
     * 旧 A 与后来新建的 A 可以是同一个目录或同一个文件；只差大小写或 Unicode 写法的两个路径，由磁盘说是不是同一个。
     * 文件夹另看有没有别的登记的文件放在这个目录里——桌面端是把整个目录送进废纸篓的。
     */
    private boolean physicalPathUsedByOtherRow(ProjectFile file, String filePath, OtherRows others) {
        var storage = storageServiceFactory.getStorageService();
        boolean inUse = others.occupied().getOrDefault(foldPath(filePath), java.util.Set.of()).stream()
                .anyMatch(path -> storage.isSameFile(filePath, path));
        if (!inUse && Boolean.TRUE.equals(file.getIsFolder()) && file.getName() != null) {
            inUse = others.foldersByName().getOrDefault(foldPath(file.getName()), List.of()).stream()
                    .map(r -> buildPhysicalPath(r.getProjectId(), r.getParentId(), r.getName()))
                    .anyMatch(path -> foldPath(path).equals(foldPath(filePath)) && storage.isSameFile(filePath, path));
        }
        if (inUse) {
            log.info("彻底删除：物理路径还有别的登记指着，只删记录不删磁盘 fileId={}, path={}", file.getId(), LogSafe.chars(filePath));
        }
        return inUse;
    }

    /** 挑出「可能是同一个磁盘位置」的写法：不分大小写、不分 Unicode 组合形式，与系统语言无关。只用来挑候选，以磁盘为准。 */
    static String foldPath(String path) {
        String folded = java.text.Normalizer.normalize(path, java.text.Normalizer.Form.NFC)
                .toLowerCase(java.util.Locale.ROOT).toUpperCase(java.util.Locale.ROOT);
        // 有些字母转成大写会拆成「字母 + 附加符号」，最后再归一一次，两种写法才对得上
        return java.text.Normalizer.normalize(folded, java.text.Normalizer.Form.NFD);
    }

    /**
     * 往这个文件夹里放一个叫 name 的文件（夹），会不会落在另一个没删除的文件（夹）身上：磁盘上已经有它，
     * 而且另一条活着的登记指着同一个。精确查重只比名字，不分大小写的磁盘上还要问这一句。
     */
    private boolean diskNameUsedByLiveRow(Long projectId, Long parentId, String name, Long selfId) {
        return diskNameUsedByOtherLiveRow(projectId, parentId, name, r -> r.getId().equals(selfId));
    }

    private boolean diskNameUsedByOtherLiveRow(Long projectId, Long parentId, String name,
                                               java.util.function.Predicate<ProjectFile> exclude) {
        var storage = storageServiceFactory.getStorageService();
        String path = buildPhysicalPath(projectId, parentId, name);
        if (!storage.exists(path)) return false;
        return projectFileRepository.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(projectId).stream()
                .filter(r -> !exclude.test(r))
                .anyMatch(r -> {
                    boolean folder = Boolean.TRUE.equals(r.getIsFolder());
                    if (folder && !foldPath(name).equals(foldPath(r.getName()))) return false;
                    String other = folder ? buildPhysicalPath(projectId, r.getParentId(), r.getName()) : r.getFilePath();
                    return other != null && foldPath(path).equals(foldPath(other)) && storage.isSameFile(path, other);
                });
    }

    /**
     * 把 file 移动或改名到这个位置，会不会占掉旧内容的名字：同名的在回收站里，或磁盘上已经有一份没登记的。
     * file 自己现在的位置不算。要在改动 file 之前问。
     */
    private boolean placeHeldByOldContent(ProjectFile file, Long parentId, String name) {
        Long projectId = file.getProjectId();
        boolean samePlace = Objects.equals(file.getParentId(), parentId) && name.equals(file.getName());
        if (!samePlace && getAllChildrenIncludingDeleted(projectId, parentId).stream()
                .anyMatch(r -> Boolean.TRUE.equals(r.getIsDeleted()) && name.equals(r.getName()))) {
            return true;
        }
        String path = buildPhysicalPath(projectId, parentId, name);
        if (!Boolean.TRUE.equals(file.getIsFolder())) return heldByAnotherFile(path, file.getFilePath());
        if (samePlace) return false;
        if (localFolderDir(projectId, parentId, name) != null) {
            return heldByAnotherFile(path, buildPhysicalPath(projectId, file.getParentId(), file.getName()));
        }
        // 托管项目的目录可以是移走后留下的空壳，或装着改过名的文件夹里的文件：只看里面的文件会不会撞上旧文件
        return childrenHeldByOldContent(file, path);
    }

    /** 托管项目：文件夹落到 folderPath 后，里面有没有文件会撞上一份不在用的旧文件。撞上在用的不算，那一份会留在原处。 */
    private boolean childrenHeldByOldContent(ProjectFile folder, String folderPath) {
        for (ProjectFile child : projectFileRepository.findByProjectIdAndParentIdOrderBySortOrderAsc(folder.getProjectId(), folder.getId())) {
            String path = folderPath + "/" + child.getName();
            if (Boolean.TRUE.equals(child.getIsFolder())
                    ? childrenHeldByOldContent(child, path)
                    : heldByAnotherFile(path, child.getFilePath()) && !usedByLiveFile(folder.getProjectId(), path)) {
                return true;
            }
        }
        return false;
    }

    private boolean usedByLiveFile(Long projectId, String path) {
        return projectFileRepository.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(projectId).stream()
                .map(ProjectFile::getFilePath)
                .anyMatch(other -> other != null && foldPath(path).equals(foldPath(other))
                        && storageServiceFactory.getStorageService().isSameFile(path, other));
    }

    /** path 上已经有东西，而且不是 ownPath 那一份自己。 */
    private boolean heldByAnotherFile(String path, String ownPath) {
        var storage = storageServiceFactory.getStorageService();
        return StringUtils.hasText(ownPath) && storage.exists(path) && !storage.isSameFile(path, ownPath);
    }

    /** 往这个位置写会不会落在另一份在用的文件身上。完全同名的那条登记不算：调用方把它当作更新同一份。 */
    public boolean nameHeldByAnotherLiveFile(Long projectId, Long parentId, String name) {
        Long parent = parentId == null || parentId == 0L ? null : parentId;
        // 与查占用共用同一次查询，直接排除同一父目录下完全同名的存活文件行：
        // 避免并发新建在「先查同名」与「再查占用」之间提交，把完全同名的文件误判成只差大小写或写法（dev-board#2907）。
        return diskNameUsedByOtherLiveRow(projectId, parent, name,
                r -> !Boolean.TRUE.equals(r.getIsFolder())
                        && Objects.equals(r.getParentId(), parent)
                        && Objects.equals(name, r.getName()));
    }

    private List<ProjectFile> getAllChildrenIncludingDeleted(Long projectId, Long parentId) {
        return projectFileRepository.findByProjectIdAndParentId(projectId, parentId);
    }
    
    /**
     * 还原文件
     */
    @Transactional
    public void restore(Long fileId, Long userId) {
         ProjectFile file = projectFileRepository.findById(fileId)
                .orElseThrow(() -> new IllegalArgumentException(LangText.of("文件不存在: ", "File not found: ") + fileId));
         
         // 权限检查已移至 Controller 层，这里不再检查创建者身份

         if (projectFileRepository.existsByProjectIdAndParentIdAndNameAndIdNot(
                 file.getProjectId(), file.getParentId(), file.getName(), fileId)) {
             throw new IllegalArgumentException(LangText.of(
                     "原位置已存在同名文件/文件夹，请先重命名后再还原: ",
                     "A file or folder with this name already exists at the original location; rename it before restoring: ") + file.getName());
         }
         restoreRecursive(file);
         forgetDeletedByHand(file);
         signalChange(file.getProjectId(), userId);
    }
    
    private void restoreRecursive(ProjectFile file) {
        file.setIsDeleted(false);
        file.setDeletedAt(null);
        projectFileRepository.save(file);
        // 本地文件夹项目：恢复出来的文件夹若在磁盘上没有目录，下一轮对账会把它当成外部删除摘出索引
        materializeLocalFolder(file);
        
        // 递归还原所有子文件
        if (Boolean.TRUE.equals(file.getIsFolder())) {
            List<ProjectFile> children = getAllChildrenIncludingDeleted(file.getProjectId(), file.getId());
            for (ProjectFile child : children) {
                // 注意：如果只还原文件夹，但不想还原之前的子文件？
                // 现在的逻辑是：软删除时，递归删除了所有子文件。
                // 还原时，如果递归还原，那就全都回来了。
                // 这是一个简单的策略。
                // 为了避免还原出"本来就是已删除"的文件（比如在文件夹删除之前就删除了的文件），
                // 我们可能需要更复杂的逻辑（比如 deleteTransactionId）。
                // 但当前 MVP，递归还原即可。
                restoreRecursive(child);
            }
        }
    }
    
    /**
     * 获取回收站文件列表
     */
    public List<ProjectFile> getRecycleBinFiles(Long projectId) {
         // 根级文件缓存区的空壳不列出（dev-board#1019）：工作台每次打开懒建缓存区，v0.49.0 前
         // 本地文件夹项目的对账又把「磁盘上没目录」的空缓存区送进回收站，一个项目能攒几十个。
         // 前端按名字把系统文件夹藏起来、标题却按条数计数——删光可见行后永远剩「回收站 (N)」、
         // 列表却是空的。空壳里什么都没有，列出来也只是一行律师看不懂的内部目录名。
         // 装着文件的缓存区照常列出：子行还原时要靠它做「先还原上层」的锚点。
         List<ProjectFile> rows = projectFileRepository.findByProjectIdAndIsDeletedTrueOrderByDeletedAtDesc(projectId);
         List<ProjectFile> out = new ArrayList<>(rows.size());
         for (ProjectFile f : rows) {
             if (isRootStagingFolder(f) && projectFileRepository.countByParentId(f.getId()) == 0) continue;
             out.add(f);
         }
         return out;
    }

    /**
     * 移动文件或文件夹（拖拽排序）
     */
    @Transactional
    public ProjectFile move(Long fileId, Long newParentId, Integer newSortOrder, Long userId) {
        if (fileId == null) {
            throw new IllegalArgumentException(LangText.of("文件 ID 不能为空", "File ID must not be empty"));
        }

        ProjectFile file = projectFileRepository.findById(fileId)
                .orElseThrow(() -> new IllegalArgumentException(LangText.of("文件不存在: ", "File not found: ") + fileId));

        requireManagedFile(file);

        if (cloudStorageQuota != null) cloudStorageQuota.lockFileForWrite(file);

        // 权限检查已移至 Controller 层，这里不再检查创建者身份

        // 目标父节点归一并校验（0/null 都是根）。要取到 file 才知道项目 ID，所以不在方法首行，
        // 但必须早于下面每一处用到 newParentId 的地方——同名查重、落库都读它。
        newParentId = resolveParentId(file.getProjectId(), newParentId);

        // 检查不能移动到自己的子文件夹中
        if (file.getIsFolder() && newParentId != null) {
            if (isDescendant(fileId, newParentId)) {
                throw new IllegalArgumentException(LangText.of("不能将文件夹移动到自己的子文件夹中", "You cannot move a folder into its own subfolder"));
            }
        }

        requirePaths(physicalKey(file), buildPhysicalPath(file.getProjectId(), newParentId, file.getName()));

        // 检查目标文件夹下是否存在同名文件
        // 注意：newParentId 为 null 表示移动到根目录
        Long targetParentId = newParentId;
        boolean changesFolder = !Objects.equals(file.getParentId(), targetParentId);
        if (projectFileRepository.existsByProjectIdAndParentIdAndNameAndIdNot(
                file.getProjectId(), targetParentId, file.getName(), fileId)
                || changesFolder && (diskNameUsedByLiveRow(file.getProjectId(), targetParentId, file.getName(), fileId)
                || placeHeldByOldContent(file, targetParentId, file.getName()))) {
            throw new IllegalArgumentException(LangText.of("目标文件夹下已存在同名文件/文件夹: ", "A file or folder with this name already exists in the target folder: ") + file.getName());
        }

        String oldFilePath = file.getFilePath();
        Long oldParentId = file.getParentId();
        java.nio.file.Path oldLocalDir = Boolean.TRUE.equals(file.getIsFolder())
                ? localFolderDir(file.getProjectId(), oldParentId, file.getName()) : null;
        
        // 更新父文件夹和排序序号
        file.setParentId(newParentId);
        if (newSortOrder != null) {
            file.setSortOrder(newSortOrder);
        }
        file.setUpdatedAt(LocalDateTime.now());

        // 如果是文件（非文件夹），需要更新 filePath 并移动物理文件
        if (!file.getIsFolder()) {
            ProjectFile movedFile = moveSingleFileWithPhysical(file, oldFilePath, oldParentId);
            signalChange(movedFile.getProjectId(), userId);
            return movedFile;
        }

        // 文件夹移动：需要同步更新子文件的 filePath，并移动所有子文件的物理文件
        ProjectFile savedFolder = projectFileRepository.save(file);
        if (oldLocalDir != null) {
            // 本地文件夹项目：整个目录一次搬走（空子文件夹也跟着走，原位置不留空壳）
            relocateLocalFolder(oldLocalDir, savedFolder);
            signalChange(savedFolder.getProjectId(), userId);
            return savedFolder;
        }
        try {
            moveFolderDescendantPhysicalFiles(savedFolder);
        } catch (Exception e) {
            log.warn("文件夹移动：同步移动子文件物理文件失败（数据库已更新 parentId）: folderId={}", savedFolder.getId(), e);
        }
        signalChange(savedFolder.getProjectId(), userId);
        return savedFolder;
    }

    /**
     * 用户在界面里批量删除（支持文件夹递归删除），同 {@link #deleteByHand}
     */
    @Transactional
    public void batchDelete(Long projectId, com.checkba.model.dto.ProjectFileBatchRequest request, Long userId) {
        if (request == null || request.getFileIds() == null || request.getFileIds().isEmpty()) {
            throw new IllegalArgumentException(LangText.of("fileIds 不能为空", "fileIds must not be empty"));
        }
        for (Long id : request.getFileIds()) {
            if (id == null) continue;
            // 归属校验：防止越权批量删除他人项目的文件（delete(id,...) 本身不校验 projectId）
            ProjectFile owned = projectFileRepository.findById(id).orElse(null);
            if (owned != null && !Objects.equals(owned.getProjectId(), projectId)) {
                throw new IllegalArgumentException(LangText.of("跨项目删除不支持: ", "Cross-project deletion is not supported: ") + id);
            }
            try {
                deleteByHand(id, userId);
            } catch (IllegalArgumentException e) {
                // 忽略文件不存在的错误，实现幂等删除（消息可能是中文或英文，两个都要匹配）
                if (e.getMessage() != null && (e.getMessage().contains("文件不存在") || e.getMessage().contains("File not found"))) {
                    log.warn("批量删除时忽略不存在的文件: {}", id);
                    continue;
                }
                throw e;
            } catch (Exception e) {
                log.error("删除文件失败: " + id, e);
                throw e;
            }
        }
        // 信号已由循环内 delete(id, userId) 各自发出，这里不再重复发送
    }

    /**
     * 批量移动（支持文件夹递归移动）
     */
    @Transactional
    public List<ProjectFile> batchMove(Long projectId, com.checkba.model.dto.ProjectFileBatchRequest request, Long userId) {
        if (request == null || request.getFileIds() == null || request.getFileIds().isEmpty()) {
            throw new IllegalArgumentException(LangText.of("fileIds 不能为空", "fileIds must not be empty"));
        }
        List<ProjectFile> result = new ArrayList<>();
        for (Long id : request.getFileIds()) {
            if (id == null) continue;
            // 归属校验：防止越权批量移动他人项目的文件（move(id,...) 本身不校验 projectId）
            ProjectFile owned = projectFileRepository.findById(id).orElse(null);
            if (owned != null && !Objects.equals(owned.getProjectId(), projectId)) {
                throw new IllegalArgumentException(LangText.of("跨项目移动不支持: ", "Cross-project move is not supported: ") + id);
            }
            result.add(move(id, request.getTargetParentId(), null, userId));
        }
        // 信号已由循环内 move(...) 各自发出，这里不再重复发送
        return result;
    }

    /**
     * 批量复制（支持文件夹递归复制）
     */
    @Transactional
    public List<ProjectFile> batchCopy(Long projectId, com.checkba.model.dto.ProjectFileBatchRequest request, Long userId) {
        if (request == null || request.getFileIds() == null || request.getFileIds().isEmpty()) {
            throw new IllegalArgumentException(LangText.of("fileIds 不能为空", "fileIds must not be empty"));
        }
        if (request.getTargetParentId() == null && projectId == null) {
            // 防御性校验
            throw new IllegalArgumentException(LangText.of("projectId 不能为空", "projectId must not be empty"));
        }
        // 复制这条路径自己拼行、不经过 createFolder/createFile，父节点归一得在这里做一次
        // （dev-board#457）。顺带修掉一个连带问题：targetParentId=0 时下面那句
        // Objects.equals(source.getParentId(), targetParentId) 对根下的源文件恒为 false，
        // 「【副本】」前缀不会加，复制出来的就是一个同名行。
        Long targetParentId = resolveParentId(projectId, request.getTargetParentId());
        List<ProjectFile> createdRoots = new ArrayList<>();
        for (Long id : request.getFileIds()) {
            if (id == null) continue;
            ProjectFile source = projectFileRepository.findById(id)
                    .orElseThrow(() -> new IllegalArgumentException(LangText.of("文件不存在: ", "File not found: ") + id));
            if (!Objects.equals(source.getProjectId(), projectId)) {
                throw new IllegalArgumentException(LangText.of("跨项目复制不支持", "Cross-project copy is not supported"));
            }
            createdRoots.add(copyRecursive(projectId, source, targetParentId, userId, false));
        }
        signalChange(projectId, userId);
        return createdRoots;
    }

    private ProjectFile moveSingleFileWithPhysical(ProjectFile file, String oldFilePath, Long oldParentId) {
        // 文件的实际位置可以和文件夹名不一致（托管项目的文件夹改名不动磁盘）：按名字算出的位置被另一份文件占着时只更新登记
        if (StringUtils.hasText(oldFilePath)
                && !diskNameUsedByLiveRow(file.getProjectId(), file.getParentId(), file.getName(), file.getId())
                && !heldByAnotherFile(buildPhysicalPath(file.getProjectId(), file.getParentId(), file.getName()), oldFilePath)) {
            String newFilePath = buildPhysicalPath(file.getProjectId(), file.getParentId(), file.getName());
            file.setFilePath(newFilePath);
            try {
                movePhysicalFile(oldFilePath, newFilePath);
                log.info("物理文件移动成功: fileId={}, oldPath={}, newPath={}", file.getId(), LogSafe.chars(oldFilePath), LogSafe.chars(newFilePath));
            } catch (Exception e) {
                log.warn("物理文件移动失败，继续更新数据库记录: fileId={}, oldPath={}, newPath={}",
                        file.getId(), LogSafe.chars(oldFilePath), LogSafe.chars(newFilePath), e);
                file.setFilePath(oldFilePath);
                file.setParentId(oldParentId);
            }
        }
        return projectFileRepository.save(file);
    }

    /**
     * 文件夹移动后：递归更新其子孙文件的 filePath，并移动物理文件
     */
    private void moveFolderDescendantPhysicalFiles(ProjectFile folder) throws Exception {
        if (folder == null || !Boolean.TRUE.equals(folder.getIsFolder())) return;
        List<ProjectFile> children = projectFileRepository.findByProjectIdAndParentIdOrderBySortOrderAsc(folder.getProjectId(), folder.getId());
        for (ProjectFile child : children) {
            if (Boolean.TRUE.equals(child.getIsFolder())) {
                moveFolderDescendantPhysicalFiles(child);
                continue;
            }
            String oldPath = child.getFilePath();
            if (!StringUtils.hasText(oldPath)) continue;
            String newPath = buildPhysicalPath(child.getProjectId(), child.getParentId(), child.getName());
            if (oldPath.equals(newPath)) continue;
            // 那个位置是另一份文件：这一份留在原处，登记不变
            if (diskNameUsedByLiveRow(child.getProjectId(), child.getParentId(), child.getName(), child.getId())
                    || heldByAnotherFile(newPath, oldPath)) continue;
            try {
                movePhysicalFile(oldPath, newPath);
                child.setFilePath(newPath);
                child.setUpdatedAt(LocalDateTime.now());
                projectFileRepository.save(child);
            } catch (Exception e) {
                log.warn("移动子文件物理文件失败: fileId={}, oldPath={}, newPath={}", child.getId(), LogSafe.chars(oldPath), LogSafe.chars(newPath), e);
            }
        }
    }

    /**
     * 复制一份文件，内容没复制成就抛错、整笔回滚，不留没有文件的登记（dev-board#3131）。
     * {@link #batchCopy} 在自托管与桌面版上只记日志；复制完马上要用内容的走这里。
     */
    @Transactional
    public ProjectFile copyFileOrFail(ProjectFile source, Long targetParentId, Long userId) {
        ProjectFile copy = copyRecursive(source.getProjectId(), source, resolveParentId(source.getProjectId(), targetParentId), userId, true);
        signalChange(source.getProjectId(), userId);
        return copy;
    }

    /** 递归复制文件/文件夹。mustCopy：内容没复制成就抛错，让外层事务整笔回滚。 */
    private ProjectFile copyRecursive(Long projectId, ProjectFile source, Long targetParentId, Long userId, boolean mustCopy) {
        if (Boolean.TRUE.equals(source.getIsFolder())) {
            String desiredName = source.getName();
            if (Objects.equals(source.getParentId(), targetParentId)) {
                desiredName = LangText.of("【副本】", "Copy of ") + desiredName;
            }
            String newFolderName = resolveConflictingName(projectId, targetParentId, desiredName.trim());
            ProjectFile newFolder = new ProjectFile();
            newFolder.setProjectId(projectId);
            newFolder.setParentId(targetParentId);
            newFolder.setIsFolder(true);
            newFolder.setName(newFolderName);
            newFolder.setSortOrder(0);
            newFolder.setUserId(userId);
            newFolder.setCreatedAt(LocalDateTime.now());
            newFolder.setUpdatedAt(LocalDateTime.now());
            ProjectFile savedFolder = projectFileRepository.save(newFolder);
            materializeLocalFolder(savedFolder);

            List<ProjectFile> children = projectFileRepository.findByProjectIdAndParentIdOrderBySortOrderAsc(projectId, source.getId());
            for (ProjectFile child : children) {
                copyRecursive(projectId, child, savedFolder.getId(), userId, mustCopy);
            }
            return savedFolder;
        }

        // file
        if (cloudStorageQuota != null && cloudStorageQuota.isEnabled()) {
            cloudStorageQuota.lockFileForWrite(source);
            cloudStorageQuota.requireProjectCapacity(projectId, cloudStorageQuota.measuredBytes(source));
        }
        String desiredName = source.getName();
        if (Objects.equals(source.getParentId(), targetParentId)) {
            desiredName = LangText.of("【副本】", "Copy of ") + desiredName;
        }
        String newName = resolveConflictingName(projectId, targetParentId, desiredName.trim());
        ProjectFile newFile = new ProjectFile();
        newFile.setProjectId(projectId);
        newFile.setParentId(targetParentId);
        newFile.setIsFolder(false);
        newFile.setName(newName);
        newFile.setFileType(source.getFileType());
        newFile.setFileSize(source.getFileSize());
        String newPath = buildPhysicalPath(projectId, targetParentId, newName);
        newFile.setFilePath(newPath);
        newFile.setWpsFileId(generateWpsFileId(projectId));
        newFile.setSortOrder(0);
        newFile.setUserId(userId);
        ProjectFileAccessService.inheritAiBlock(newFile, source);
        newFile.setCreatedAt(LocalDateTime.now());
        newFile.setUpdatedAt(LocalDateTime.now());
        ProjectFile saved = projectFileRepository.save(newFile);

        // copy physical
        if (StringUtils.hasText(source.getFilePath())) {
            boolean officialCloud = cloudStorageQuota != null && cloudStorageQuota.isEnabled();
            if (officialCloud) removeNewCloudFileOnRollback(projectId, newPath, null);
            try {
                copyPhysicalFile(source.getFilePath(), newPath);
                // 写成了才登记清理：这时磁盘上的就是自己写的那份，不会删到别人的
                if (mustCopy && !officialCloud && cloudStorageQuota != null) removeNewCloudFileOnRollback(projectId, newPath, null);
            } catch (Exception e) {
                // IllegalArgumentException 的文案会原样给用户看，别的异常只显示「服务器内部错误」；磁盘上的细节只进日志
                if (mustCopy) {
                    log.warn("复制文件失败: fileId={}", source.getId(), e);
                    throw new IllegalArgumentException(LangText.of("文件「" + source.getName() + "」没有复制成功，请检查磁盘空间后重试。",
                            "Could not copy \"" + source.getName() + "\". Check the free disk space and try again."), e);
                }
                if (officialCloud) throw new IllegalStateException("Cloud file copy failed", e);
                log.warn("复制物理文件失败: sourcePath={}, targetPath={}", LogSafe.chars(source.getFilePath()), LogSafe.chars(newPath), e);
            }
        }
        return saved;
    }

    /**
     * 只差大小写或 Unicode 组合写法的名字，在 Mac 与 Windows 上通常是同一个磁盘文件：占用时算同一个，实际路径与名字不变。
     * 旧行里的反斜杠、多余的斜杠也归到同一种写法。
     */
    private static String pathKey(String path) {
        return ProjectFileAccessService.pathKey(path.replace('\\', '/')).toLowerCase(java.util.Locale.ROOT);
    }

    /** 正在被某个未结束的操作使用的路径（归一后的键）→ 占用它的操作。 */
    private final java.util.concurrent.ConcurrentMap<String, PathClaims> pathClaims = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 新建文件先占住存储路径，再查登记与磁盘，占到事务结束（含回滚清理）为止。返回 false = 另一个还没提交的事务正在用它，
     * 登记里查不到，按「名字已被占用」处理；不等待，所以不会与数据库锁、版本锁互相等死，也不占着连接排队。
     * 官方云由所有者行锁排队，不走这里。只在本进程内有效：自托管与桌面都是一个后端进程、文件在本机磁盘。
     */
    private boolean claimPath(String path) {
        if (!StringUtils.hasText(path)) return true; // 历史遗留的行没有路径，也就没有磁盘文件可占
        if (cloudStorageQuota != null && cloudStorageQuota.isEnabled()) return true;
        String key = pathKey(path);
        // 即使调用方当前不在事务里（如 availablePlace），也必须看见活跃事务已占住的路径（dev-board#2706）
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            return !pathClaims.containsKey(key);
        }
        PathClaims mine = (PathClaims) org.springframework.transaction.support.TransactionSynchronizationManager.getResource(this);
        if (mine == null) {
            mine = new PathClaims();
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(mine);
            mine.resume();
        }
        PathClaims holder = pathClaims.putIfAbsent(key, mine);
        if (holder == null) mine.keys.add(key);
        return holder == null || holder == mine;
    }

    /** 另一个事务正占着这条路径时最多等多久。 */
    private static final long PATH_WAIT_MILLIS = 3_000;

    /**
     * 同 {@link #claimPath}，但占不到时稍等：名字已经定了、不能换个编号的操作用（建文件夹、改名、移动、登记已写好的文件）。
     * 等到之后再查登记，就看得到对方提交的行。等不到就报错，不另建一条。
     */
    private void requirePath(String path) {
        long deadline = System.nanoTime() + PATH_WAIT_MILLIS * 1_000_000;
        while (!claimPath(path)) {
            if (System.nanoTime() - deadline > 0) throw pathInUse(path);
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw pathInUse(path);
            }
        }
    }

    private static IllegalArgumentException pathInUse(String path) {
        return new IllegalArgumentException(LangText.of("「" + path.substring(path.lastIndexOf('/') + 1) + "」正被另一个操作使用，请稍后再试",
                "\"" + path.substring(path.lastIndexOf('/') + 1) + "\" is being used by another operation; please try again shortly"));
    }

    /** 改名、移动要占新旧两个位置：总按同一顺序占，两笔互相交叉的操作才不会各占一半、都等到超时。旧行可能没有路径。 */
    private void requirePaths(String a, String b) {
        java.util.stream.Stream.of(a, b).filter(StringUtils::hasText)
                .sorted(java.util.Comparator.comparing(ProjectFileService::pathKey)).forEach(this::requirePath);
    }

    /** 自己写文件、自己存行的服务，在写盘之前占住位置：到本事务结束为止，文件夹对账不会另外登记它。 */
    public void reserveNewPath(String path) {
        requirePath(path);
    }

    /**
     * 对账用（dev-board#3044）：这条路径或它上面的文件夹（含整个项目，见 {@link #holdProject}），正被另一个没结束的操作使用。
     * 磁盘上已经看得到、登记里还查不到，不能当成外部放进来的文件。回 true 时已经登记好：那个操作一结束就再对账一次，提交与回滚都算。
     */
    public boolean pathHeld(Long projectId, String path) {
        if (!StringUtils.hasText(path)) return false;
        if (extractions != null && extractions.leftover(projectId, path)) return true;
        if (pathClaims.isEmpty()) return false;
        Object mine = org.springframework.transaction.support.TransactionSynchronizationManager.getResource(this);
        String root = projectKey(projectId), key = pathKey(path);
        while (true) {
            PathClaims holder = pathClaims.get(key);
            if (holder != null && holder != mine && holder.reconcileAfter(projectId)) return true;
            if (key.length() <= root.length()) return false;
            key = key.substring(0, Math.max(0, key.lastIndexOf('/')));
        }
    }

    /**
     * 对账在自己的事务里落库之前用：占住这条路径，占不到或上面的文件夹正被占用（见 {@link #pathHeld}）回 true。
     * 回 true 时不留下新占的路径：占着上级文件夹的那一方接下来可能就要用它。
     */
    public boolean pathBusy(Long projectId, String path) {
        if (!StringUtils.hasText(path)) return false;
        String key = pathKey(path);
        long deadline = System.nanoTime() + PATH_WAIT_MILLIS * 1_000_000;
        while (!pathHeld(projectId, path)) {
            PathClaims before = (PathClaims) org.springframework.transaction.support.TransactionSynchronizationManager.getResource(this);
            boolean alreadyMine = before != null && pathClaims.get(key) == before;
            if (claimPath(path)) {
                if (!pathHeld(projectId, path)) return false;
                PathClaims mine = (PathClaims) org.springframework.transaction.support.TransactionSynchronizationManager.getResource(this);
                if (!alreadyMine && mine != null) mine.release(key);
                return true;
            }
            if (System.nanoTime() - deadline > 0) {
                log.warn("占用者已结束但路径没有释放，这一轮对账跳过: {}", LogSafe.chars(path));
                return true;
            }
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000); // 对方刚结束，正在释放
        }
        return true;
    }

    private static String projectKey(Long projectId) { return pathKey("projects/" + projectId); }

    /**
     * 版本操作用：先写盘、后登记，中间不是一个事务。body 期间对账让开整个项目，结束后补一轮；应用自己新建、改名文件不受影响。
     * 不用对账锁：约定的顺序是「目录锁 → 内容写入锁」，而版本操作已经拿着后者。同一线程可以嵌套，同一项目由版本锁保证只有一笔。
     */
    public <T> T holdProject(Long projectId, java.util.function.Supplier<T> body) {
        String key = projectKey(projectId);
        PathClaims mine = new PathClaims();
        PathClaims holder = pathClaims.putIfAbsent(key, mine);
        if (holder != null) return body.get();
        mine.keys.add(key);
        try {
            return body.get();
        } finally {
            mine.end();
        }
    }

    /** 对账要改的路径正被另一个事务使用，留给它结束后的那次对账。 */
    static final class PathBusyException extends RuntimeException {}

    /** 对账让开过的事务结束了，这个项目要再对一次账。 */
    public record ReconcileDeferred(long projectId) {}

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.context.ApplicationEventPublisher events;

    /** 一个事务（或一次版本操作）占住的路径。嵌套的新事务是另一个占用者，所以挂起时要解绑。 */
    private final class PathClaims implements org.springframework.transaction.support.TransactionSynchronization {
        private final List<String> keys = new ArrayList<>();
        private final java.util.Set<Long> waitingProjects = new java.util.HashSet<>();
        private boolean done;

        /** false = 已经结束，路径正在释放，不会再有人通知。 */
        synchronized boolean reconcileAfter(long projectId) {
            if (!done) waitingProjects.add(projectId);
            return !done;
        }
        private void release(String key) {
            keys.remove(key);
            pathClaims.remove(key, this);
        }
        private synchronized java.util.Set<Long> finish() {
            done = true;
            return waitingProjects;
        }

        @Override public void resume() {
            org.springframework.transaction.support.TransactionSynchronizationManager.bindResource(ProjectFileService.this, this);
        }
        @Override public void suspend() {
            org.springframework.transaction.support.TransactionSynchronizationManager.unbindResourceIfPossible(ProjectFileService.this);
        }
        @Override public void afterCompletion(int status) {
            suspend();
            end();
        }
        private void end() {
            java.util.Set<Long> waiting = finish();
            keys.forEach(key -> pathClaims.remove(key, this));
            if (events != null) waiting.forEach(id -> events.publishEvent(new ReconcileDeferred(id)));
        }
    }

    /**
     * 回滚时删掉本次新写的文件。written 非空时，磁盘内容还等于它才删：自托管与桌面上用户可能已用自己的文件换掉它。
     * 别的新建不会用到同一路径（见 {@link #claimPath}）。null = 官方云的模板与复制，全程持有所有者锁。
     */
    private void removeNewCloudFileOnRollback(Long projectId, String path, byte[] written) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) return;
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    /** 排在释放路径占用之前。 */
                    @Override public int getOrder() { return LOWEST_PRECEDENCE - 1; }
                    @Override public void afterCompletion(int status) {
                        if (status == STATUS_COMMITTED) return;
                        try {
                            if (written != null && !contentEquals(path, written)) return;
                            cloudStorageQuota.removeRolledBackFile(projectId, path);
                        }
                        catch (Exception e) { log.error("Cloud rollback could not remove new file: {}", LogSafe.chars(path), e); }
                    }
                });
    }

    /** 覆盖前的内容；不在事务里（没有回滚可言）或原先没有文件时为 null。 */
    private byte[] bytesToRestore(String key) {
        var storage = storageServiceFactory.getStorageService();
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()
                || !storage.exists(key)) return null;
        try (var in = storage.load(key).getInputStream()) {
            return in.readAllBytes();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** 覆盖后事务回滚：把原内容写回去，免得登记说没改、磁盘上却已经改了。期间被别人再写过就不动。 */
    private void restoreContentOnRollback(String key, byte[] before, byte[] written) {
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override public void afterCompletion(int status) {
                        if (status != STATUS_ROLLED_BACK) return;
                        try {
                            if (contentEquals(key, written))
                                storageServiceFactory.getStorageService().save(key, new java.io.ByteArrayInputStream(before));
                        } catch (Exception e) { log.error("Rollback could not restore the previous content: {}", LogSafe.chars(key), LogSafe.trace(e)); }
                    }
                });
    }

    /** 磁盘上现在的内容是否就是 written；文件不在时为 false。 */
    private boolean contentEquals(String key, byte[] written) throws java.io.IOException {
        var storage = storageServiceFactory.getStorageService();
        if (!storage.exists(key)) return false;
        try (var in = storage.load(key).getInputStream()) { return java.util.Arrays.equals(in.readAllBytes(), written); }
    }

    public String generateWpsFileId(Long projectId) {
        // 与前端生成规则保持一致的风格（无需完全一致，但确保全局唯一）
        String rand = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        return String.format("project_%d_doc_%d_%s", projectId, System.currentTimeMillis(), rand);
    }

    private void copyPhysicalFile(String sourcePath, String targetPath) throws Exception {
        var resource = storageServiceFactory.getStorageService().load(sourcePath);
        try (var inputStream = resource.getInputStream()) {
            storageServiceFactory.getStorageService().save(targetPath, inputStream);
        }
    }
    
    /**
     * 移动/重命名物理文件：同一块盘上一步完成，失败时文件留在原处；事务回滚时搬回去。
     * 新旧路径只差大小写时，在不分大小写的磁盘上是同一个文件，因此不能拆成「写新、删旧」两步。
     */
    private void movePhysicalFile(String oldPath, String newPath) throws Exception {
        // 同目录排序没有路径变化，不能把原文件复制到自身后再删除。
        if (Objects.equals(oldPath, newPath)) return;
        try {
            var storage = storageServiceFactory.getStorageService();
            storage.move(oldPath, newPath);
            onRollback(() -> {
                if (!storage.exists(oldPath) || storage.isSameFile(oldPath, newPath)) storage.move(newPath, oldPath);
            });
            log.info("物理文件移动/重命名成功: {} -> {}", LogSafe.chars(oldPath), LogSafe.chars(newPath));
        } catch (Exception e) {
            log.error("物理文件移动/重命名失败: {} -> {}", LogSafe.chars(oldPath), LogSafe.chars(newPath), e);
            throw e;
        }
    }

    // ===== 本地文件夹项目的物理目录（dev-board#885）=====================================
    // 本地文件夹项目（Project.localRoot 非空）的对账（LocalProjectService.reconcileProject）
    // 以磁盘为真相源：「行在库、目录不在盘」= 律师在 Finder 里删了它 → 出索引（forgetVanished，不进回收站）。
    // 所以应用里对文件夹做的每一件事都必须同步落到磁盘上，否则下一次任意磁盘变化触发的
    // 对账就会把它当成「已删除」。此前新建/恢复/复制只落库不建目录——空文件夹在新建文档、
    // 保存、版本记录写 .awd/ 之后必进回收站，恢复了还会再进；改名/移动也不动目录，
    // 于是改名被对账撤回、移动在原位置导回一个幽灵。托管项目不走对账，这里一律不碰。

    /** 本地文件夹项目里这个文件夹对应的磁盘目录；托管项目或解析器缺席时回 null。 */
    private java.nio.file.Path localFolderDir(Long projectId, Long parentId, String name) {
        if (storageResolver == null || projectId == null || !StringUtils.hasText(name)
                || !storageResolver.hasLocalRoot(projectId)) {
            return null;
        }
        try {
            return storageResolver.resolve(buildPhysicalPath(projectId, parentId, name));
        } catch (Exception e) {
            log.warn("解析本地文件夹目录失败: project={}, name={} ({})", projectId, LogSafe.chars(name), e.getMessage());
            return null;
        }
    }

    /**
     * 本地文件夹项目：确保文件夹在磁盘上有目录。失败只记日志——行已经在库里了。
     * 根下的文件缓存区（{@code __staging_area__}）例外：它是工作台每次打开都会懒建的应用内部
     * 文件夹，律师自己的文件夹里不该凭空多出一个空的它（有文件移进来时写文件自会带出目录）；
     * 对账那侧同样不因它不在盘上而把它送进回收站，见 LocalProjectService.reconcileProject。
     */
    private void materializeLocalFolder(ProjectFile folder) {
        if (folder == null || !Boolean.TRUE.equals(folder.getIsFolder())) return;
        if (isRootStagingFolder(folder)) return;
        java.nio.file.Path dir = localFolderDir(folder.getProjectId(), folder.getParentId(), folder.getName());
        if (dir == null) return;
        try {
            java.nio.file.Files.createDirectories(dir);
        } catch (Exception e) {
            log.warn("本地文件夹项目：建目录失败 folderId={}, dir={} ({})", folder.getId(), LogSafe.chars(dir), e.getMessage());
        }
    }

    /**
     * 本地文件夹项目：文件夹改名/移动后，把磁盘上的整个目录搬到新位置，再把子孙文件的
     * filePath 改到新前缀。搬不动时抛错让事务回滚——数据库与磁盘一旦分叉，下一轮对账会把
     * 新名字那一行连同子孙一起从索引里摘掉，比「这次没改成」糟得多。
     */
    private void relocateLocalFolder(java.nio.file.Path oldDir, ProjectFile folder) {
        java.nio.file.Path newDir = localFolderDir(folder.getProjectId(), folder.getParentId(), folder.getName());
        if (newDir == null) return;
        try {
            // 比字符串：Windows 的 Path.equals 不分大小写，只改大小写会被当成没有变化
            if (!oldDir.toString().equals(newDir.toString()) && java.nio.file.Files.isDirectory(oldDir)) {
                java.nio.file.Files.createDirectories(newDir.getParent());
                moveDirectory(oldDir, newDir);
                onRollback(() -> {
                    try { moveDirectory(newDir, oldDir); }
                    catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
                });
            } else {
                java.nio.file.Files.createDirectories(newDir);
            }
        } catch (DirectoryLeftAsideException e) {
            log.error("本地文件夹项目：改名没有完成，目录留在临时名 {} folderId={}", e.leftAs, folder.getId(), LogSafe.trace(e));
            throw new IllegalArgumentException(LangText.of(
                    "文件夹改名没有完成。里面的文件都在，文件夹现在的名字是“" + e.leftAs + "”（隐藏文件夹），请在访达或资源管理器里把它改回原来的名字",
                    "The folder could not be renamed. Its files are all there, but the folder is now called “" + e.leftAs + "” (a hidden folder). Change it back to its original name in Finder or File Explorer"));
        } catch (Exception e) {
            log.warn("本地文件夹项目：搬目录失败 {} -> {} ({})", LogSafe.chars(oldDir), LogSafe.chars(newDir), e.getMessage());
            throw new IllegalArgumentException(LangText.of(
                    "文件夹在磁盘上没能改名或移动，可能有文件正被其他程序占用，请关闭后重试",
                    "The folder could not be renamed or moved on disk; a file inside may be in use by another program. Close it and try again"));
        }
        rewriteDescendantFilePaths(folder);
    }

    /** 只改大小写时两步都没走完：目录停在临时名 leftAs 下，内容完整。 */
    static class DirectoryLeftAsideException extends java.io.IOException {
        final String leftAs;

        DirectoryLeftAsideException(String leftAs, Exception cause) {
            super(cause);
            this.leftAs = leftAs;
        }
    }

    /**
     * 搬一个目录；目标已存在时失败，目录留在原来的名字下。只改大小写时要借临时名走两步，第二步失败会搬回原名；
     * 连搬回也失败时，目录停在 {@code .awd-rename-<UUID>}，抛 {@link DirectoryLeftAsideException} 说明。
     */
    static void moveDirectory(java.nio.file.Path from, java.nio.file.Path to) throws java.io.IOException {
        boolean caseOnly = from.getParent().equals(to.getParent())
                && from.getFileName().toString().equalsIgnoreCase(to.getFileName().toString());
        if (!caseOnly) {
            java.nio.file.Files.move(from, to);
            return;
        }
        // 大小写不敏感的文件系统上 Files.move("A","a") 判为同一个文件、什么都不做，借一个临时名过渡
        java.nio.file.Path hop = from.resolveSibling(".awd-rename-" + UUID.randomUUID());
        java.nio.file.Files.move(from, hop);
        try {
            java.nio.file.Files.move(hop, to);
        } catch (java.io.IOException | RuntimeException e) {
            try {
                java.nio.file.Files.move(hop, from);
            } catch (java.io.IOException | RuntimeException stuck) {
                e.addSuppressed(stuck);
                throw new DirectoryLeftAsideException(hop.getFileName().toString(), e);
            }
            throw e;
        }
    }

    /** 缓存区文件夹名（与前端 stagingArea.js 的 folderName 必须一致）。 */
    public static final String STAGING_FOLDER_NAME = "__staging_area__";

    /** 根下的文件缓存区文件夹（应用内部，磁盘上可以没有目录）。 */
    public static boolean isRootStagingFolder(ProjectFile f) {
        return f != null && Boolean.TRUE.equals(f.getIsFolder()) && f.getParentId() == null
                && STAGING_FOLDER_NAME.equals(f.getName());
    }

    /** 目录整体搬走后，子孙文件（含回收站里的，它们的字节也跟着搬了）的 filePath 跟上新前缀。 */
    private void rewriteDescendantFilePaths(ProjectFile folder) {
        List<ProjectFile> children = projectFileRepository.findByProjectIdAndParentIdOrderBySortOrderAsc(
                folder.getProjectId(), folder.getId());
        for (ProjectFile child : children) {
            if (Boolean.TRUE.equals(child.getIsFolder())) {
                rewriteDescendantFilePaths(child);
                continue;
            }
            if (!StringUtils.hasText(child.getFilePath())) continue;
            String newPath = buildPhysicalPath(child.getProjectId(), child.getParentId(), child.getName());
            if (!newPath.equals(child.getFilePath())) {
                child.setFilePath(newPath);
                child.setUpdatedAt(LocalDateTime.now());
                projectFileRepository.save(child);
            }
        }
    }

    /**
     * 检查 targetId 是否是 sourceId 的后代
     */
    private boolean isDescendant(Long sourceId, Long targetId) {
        if (targetId == null) {
            return false;
        }
        ProjectFile target = projectFileRepository.findById(targetId).orElse(null);
        if (target == null) {
            return false;
        }
        if (target.getParentId() == null) {
            return false;
        }
        if (target.getParentId().equals(sourceId)) {
            return true;
        }
        return isDescendant(sourceId, target.getParentId());
    }

    /**
     * 获取文件详情
     */
    public ProjectFile getFile(Long fileId) {
        return projectFileRepository.findById(fileId)
                .orElseThrow(() -> new IllegalArgumentException(LangText.of("文件不存在: ", "File not found: ") + fileId));
    }

    /** Persist only server-created recovery associations; ordinary file metadata does not expose them. */
    @Transactional
    public void linkSensitiveRecovery(ProjectFile document, ProjectFile recovery) {
        if (document.getId() == null || recovery.getId() == null
                || Objects.equals(document.getId(), recovery.getId())
                || !Objects.equals(document.getProjectId(), recovery.getProjectId())
                || Boolean.TRUE.equals(document.getIsDeleted()) || Boolean.TRUE.equals(recovery.getIsDeleted())
                || Boolean.TRUE.equals(document.getIsFolder()) || Boolean.TRUE.equals(recovery.getIsFolder())
                || !"awd-recovery".equals(recovery.getFileType())) {
            throw new IllegalArgumentException(LangText.of("恢复材料无法与该文件关联", "Recovery material cannot be associated with this file"));
        }
        recovery.setAiBlocked(true); // holds after a rename as well (dev-board#2801)
        ProjectFileAccessService.storeAiBlock(recovery, projectFileRepository);
        document.setSensitiveRecoveryFileId(recovery.getId());
        projectFileRepository.saveAndFlush(document);
    }

    /** Flag (or unflag, for "start a new mapping") the server-created project mapping file (dev-board#1897). */
    @Transactional
    public void markSensitiveMapping(ProjectFile file, boolean mapping) {
        if (file.getId() == null || Boolean.TRUE.equals(file.getIsFolder()) || Boolean.TRUE.equals(file.getIsDeleted())
                || !"awd-recovery".equals(file.getFileType())) {
            throw new IllegalArgumentException(LangText.of("该文件不能作为脱敏映射表", "This file cannot be used as the mapping list"));
        }
        file.setSensitiveMapping(mapping ? Boolean.TRUE : null);
        file.setAiBlocked(true); // a retired mapping still holds the originals
        ProjectFileAccessService.storeAiBlock(file, projectFileRepository);
        projectFileRepository.saveAndFlush(file);
    }

    /** A restored document holds the originals again: marked in the transaction that creates it (dev-board#2801). */
    @Transactional
    public ProjectFile createAiBlockedFile(Long projectId, Long parentId, String name, String fileType,
                                           Long fileSize, String filePath, String wpsFileId, Long userId) {
        ProjectFile created = createFile(projectId, parentId, name, fileType, fileSize, filePath, wpsFileId, userId);
        created.setAiBlocked(true);
        created.setAiBlockGuessed(null);
        created.setAiBlockRestored(true); // only the words of the refusal depend on it (dev-board#2801)
        ProjectFileAccessService.storeAiBlock(created, projectFileRepository);
        return created;
    }

    /** 按 id 查行（含回收站里的）；不存在时回空，不抛错。 */
    public Optional<ProjectFile> findFile(Long fileId) {
        return fileId == null ? Optional.empty() : projectFileRepository.findById(fileId);
    }

    /**
     * 读取文件字节内容 (支持 Local/OSS)
     */
    public byte[] getFileBytes(Long fileId) throws java.io.IOException {
        ProjectFile file = getFile(fileId);
        if (file == null || !StringUtils.hasText(file.getFilePath())) {
            return null;
        }
        var resource = storageServiceFactory.getStorageService().load(file.getFilePath());
        try (var inputStream = resource.getInputStream()) {
            return inputStream.readAllBytes();
        }
    }

    /** Bounded ingestion read; the limit applies to actual bytes, not mutable file metadata. */
    public byte[] getFileBytes(Long fileId, int maxBytes) throws java.io.IOException {
        ProjectFile file = getFile(fileId);
        if (file == null || !StringUtils.hasText(file.getFilePath())) return null;
        var resource = storageServiceFactory.getStorageService().load(file.getFilePath());
        try (var input = resource.getInputStream()) {
            byte[] bytes = input.readNBytes(maxBytes + 1);
            if (bytes.length > maxBytes) throw new FileReadLimitException();
            return bytes;
        }
    }

    public static class FileReadLimitException extends java.io.IOException {}

    /**
     * 用一段 UTF-8 文本整篇覆盖文件字节（计划审阅「放弃修改」写回基线，dev-board#1022）。
     *
     * <p>收尾与 {@code FileController.uploadFile} / {@code TextFileEditTools.writeBack} 同构：
     * 字节落盘 → 回写 fileSize / updatedAt → signalChange 进版本记录。存储键口径同
     * TextFileEditTools：filePath 优先，回退 wpsFileId。字节写失败直接抛，不发信号。
     */
    @Transactional
    public ProjectFile overwriteTextContent(Long projectId, Long fileId, String text, Long userId) {
        return overwriteBinaryContent(projectId, fileId,
                (text == null ? "" : text).getBytes(java.nio.charset.StandardCharsets.UTF_8), userId);
    }

    /**
     * 用一段字节整篇覆盖已有文件（write_docx 同轮重写本轮自己生成的那份 docx，tasks-10 t04）。
     * 收尾与 {@link #overwriteTextContent} 完全相同：落盘 → 回写 fileSize / updatedAt → signalChange 进版本记录。
     */
    @Transactional
    public ProjectFile overwriteBinaryContent(Long projectId, Long fileId, byte[] bytes, Long userId) {
        ProjectFile file = getFile(fileId);
        if (!Objects.equals(projectId, file.getProjectId())) {
            throw new IllegalArgumentException(LangText.of("文件不属于该项目", "This file does not belong to this project"));
        }
        if (Boolean.TRUE.equals(file.getIsFolder())) {
            throw new IllegalArgumentException(LangText.of("文件夹不能写入内容", "Cannot write content into a folder"));
        }
        String key = StringUtils.hasText(file.getFilePath()) ? file.getFilePath() : file.getWpsFileId();
        if (!StringUtils.hasText(key)) {
            throw new IllegalStateException("文件没有存储路径: " + fileId);
        }
        if (cloudStorageQuota != null) {
            cloudStorageQuota.requireFileCapacity(file, bytes.length, false);
            key = StringUtils.hasText(file.getFilePath()) ? file.getFilePath() : file.getWpsFileId();
        }
        byte[] before = bytesToRestore(key);
        storageServiceFactory.getStorageService().save(key, new java.io.ByteArrayInputStream(bytes));
        if (before != null) restoreContentOnRollback(key, before, bytes);
        file.setFileSize((long) bytes.length);
        file.setUpdatedAt(LocalDateTime.now());
        ProjectFile saved = projectFileRepository.save(file);
        signalChange(projectId, userId);
        return saved;
    }

    /** AI 助手文件夹在库里的真名；界面与对话里的中文显示名是「AI 助手文件」。 */
    private static final String AI_ASSISTANT_FOLDER = "AI Assistant Files";
    private static final String AI_ASSISTANT_FOLDER_ZH = "AI 助手文件";

    /**
     * 按「AI 助手文件/&lt;会话夹&gt;/&lt;名&gt;」这种相对路径解析文件（计划审阅 dev-board#1022）。
     *
     * <p>路径来自对话里「已保存到项目文件：」那行，首段是 AI 助手文件夹的显示名，中英两种写法都接受；
     * 反斜杠视同斜杠、首尾斜杠忽略。逐层匹配复用 {@link #findByRelativePath}（只走未删除的文件树行）。
     */
    public Optional<ProjectFile> resolveByRelativePath(Long projectId, String relativePath) {
        if (projectId == null || relativePath == null || relativePath.isBlank()) {
            return Optional.empty();
        }
        String path = relativePath.trim().replace('\\', '/');
        while (path.startsWith("/")) path = path.substring(1);
        while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        if (path.isEmpty()) {
            return Optional.empty();
        }
        int slash = path.indexOf('/');
        String first = slash < 0 ? path : path.substring(0, slash);
        String rest = slash < 0 ? "" : path.substring(slash);
        if (AI_ASSISTANT_FOLDER.equals(first) || AI_ASSISTANT_FOLDER_ZH.equals(first)) {
            Optional<ProjectFile> hit = findByRelativePath(projectId, AI_ASSISTANT_FOLDER + rest);
            return hit.isPresent() ? hit : findByRelativePath(projectId, AI_ASSISTANT_FOLDER_ZH + rest);
        }
        return findByRelativePath(projectId, path);
    }

    /** 相对路径索引里「项目根」的键：parent_id 为 NULL 与历史遗留的 0 都是根（见 resolveParentId）。 */
    private static final Long PATH_ROOT = 0L;

    /**
     * 按项目内相对路径（如 {@code 合同/主合同.docx}）找未删除的条目（dev-board#718，参考材料读取）。
     *
     * <p>只沿文件树（数据库里未删除的行）逐层按名称匹配，从不碰文件系统，所以路径不可能逃出项目；
     * 空段、{@code .}、{@code ..}、首尾的 {@code /} 一律视为找不到。中间段只匹配文件夹，
     * 末段同名时优先文件。口径与 {@link #listRelativePaths} 同源：清单里的每条路径都能解析回同一行。
     */
    public Optional<ProjectFile> findByRelativePath(Long projectId, String relPath) {
        if (projectId == null || relPath == null || relPath.isEmpty()) {
            return Optional.empty();
        }
        String[] segments = relPath.split("/", -1);
        for (String seg : segments) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                return Optional.empty();
            }
        }
        java.util.Map<Long, List<ProjectFile>> children = liveChildrenIndex(projectId);
        Long parentKey = PATH_ROOT;
        ProjectFile current = null;
        for (int i = 0; i < segments.length; i++) {
            boolean last = i == segments.length - 1;
            ProjectFile match = null;
            for (ProjectFile c : children.getOrDefault(parentKey, List.of())) {
                if (!segments[i].equals(c.getName())) {
                    continue;
                }
                boolean folder = Boolean.TRUE.equals(c.getIsFolder());
                if (!last && !folder) {
                    continue;
                }
                if (match == null || (last && Boolean.TRUE.equals(match.getIsFolder()) && !folder)) {
                    match = c;
                }
            }
            if (match == null) {
                return Optional.empty();
            }
            current = match;
            parentKey = match.getId();
        }
        return Optional.ofNullable(current);
    }

    /**
     * 列出项目内全部未删除的文件（不含文件夹）及其相对路径（dev-board#718，参考材料清单）。
     * 清单都是给模型看的，设为不给 AI 看的文件不在里面（dev-board#2801）。
     *
     * @param keyword 文件名包含的关键字，忽略大小写；null 或空白表示不过滤
     * @param limit   按路径排序后截取的条数
     */
    public List<java.util.Map.Entry<String, ProjectFile>> listRelativePaths(Long projectId, String keyword, int limit) {
        if (projectId == null || limit <= 0) {
            return List.of();
        }
        String kw = keyword == null ? "" : keyword.trim().toLowerCase(java.util.Locale.ROOT);
        java.util.Map<Long, List<ProjectFile>> children = liveChildrenIndex(projectId);
        List<java.util.Map.Entry<String, ProjectFile>> out = new ArrayList<>();
        java.util.Deque<java.util.Map.Entry<String, Long>> pending = new java.util.ArrayDeque<>();
        java.util.Set<Long> visited = new java.util.HashSet<>();
        pending.push(java.util.Map.entry("", PATH_ROOT));
        while (!pending.isEmpty()) {
            java.util.Map.Entry<String, Long> dir = pending.pop();
            for (ProjectFile c : children.getOrDefault(dir.getValue(), List.of())) {
                String path = dir.getKey().isEmpty() ? c.getName() : dir.getKey() + "/" + c.getName();
                if (Boolean.TRUE.equals(c.getIsFolder())) {
                    // visited 防御异常数据里的父子环
                    if (visited.add(c.getId())) {
                        pending.push(java.util.Map.entry(path, c.getId()));
                    }
                } else if (ProjectFileAccessService.canAiRead(c) && (kw.isEmpty() || (c.getName() != null
                        && c.getName().toLowerCase(java.util.Locale.ROOT).contains(kw)))) {
                    out.add(java.util.Map.entry(path, c));
                }
            }
        }
        out.sort(java.util.Map.Entry.comparingByKey());
        return out.size() > limit ? List.copyOf(out.subList(0, limit)) : out;
    }

    /** 项目内未删除的行按父节点分组（根统一记在 {@link #PATH_ROOT} 下）。 */
    private java.util.Map<Long, List<ProjectFile>> liveChildrenIndex(Long projectId) {
        java.util.Map<Long, List<ProjectFile>> children = new java.util.HashMap<>();
        for (ProjectFile f : projectFileRepository.findByProjectIdOrderBySortOrderAsc(projectId)) {
            if (Boolean.TRUE.equals(f.getIsDeleted()) || f.getName() == null) {
                continue;
            }
            Long parent = f.getParentId() == null ? PATH_ROOT : f.getParentId();
            children.computeIfAbsent(parent, k -> new ArrayList<>()).add(f);
        }
        return children;
    }
    /**
     * 保存 Artifact 文件 (AI 助手工作计划/任务清单)
     * 路径: /AI Assistant Files/{conversationId}/{filename}.md
     * 若 conversationId 对应的文件夹不存在，则创建（并将 wpsFileId 设为 conversationId 以便后续查找）
     */
    @Transactional
    public ProjectFile saveArtifactFile(Long projectId, String conversationId, String filename, String content, Long userId) {
        if (projectId == null || !StringUtils.hasText(filename)) {
            return null;
        }

        // 1. 确保 "AI Assistant Files" 根目录存在
        ProjectFile rootFolder = ensureFolder(projectId, null, "AI Assistant Files", userId);

        // 2. 确保 conversationId 子目录存在
        // 查找逻辑: 先按 wpsFileId = conversationId 查 (支持已重命名的情况)
        // 如果没找到，再按 Name = conversationId 查 (旧数据兼容)
        // 如果都没找到，创建新的，name=conversationId, wpsFileId=conversationId
        ProjectFile convFolder = ensureConversationFolder(projectId, rootFolder.getId(), conversationId, userId);

        // 3. 保存文件
        String finalName = filename.endsWith(".md") ? filename : filename + ".md";
        requirePath(buildPhysicalPath(projectId, convFolder.getId(), finalName));
        if (nameHeldByAnotherLiveFile(projectId, convFolder.getId(), finalName)) {
            throw new IllegalArgumentException(LangText.of("该文件夹下已存在同名文件: ", "A file with this name already exists: ") + finalName);
        }
        
        // 检查是否存在
        Optional<ProjectFile> existing = projectFileRepository.findByProjectIdAndParentIdAndNameAndIsDeletedFalse(
            projectId, convFolder.getId(), finalName
        );
        
        if (existing.isPresent()) {
            // 更新内容
            ProjectFile file = existing.get();
            if (cloudStorageQuota != null) cloudStorageQuota.requireFileCapacity(file,
                    content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length, false);
            try {
                // 更新物理文件
                storageServiceFactory.getStorageService().save(file.getFilePath(), new java.io.ByteArrayInputStream(content.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                file.setFileSize((long) content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
                file.setUpdatedAt(LocalDateTime.now());
                return projectFileRepository.save(file);
            } catch (Exception e) {
                log.error("更新 Artifact 文件失败: fileId=" + file.getId(), e);
                throw new RuntimeException("Save artifact failed", e);
            }
        } else {
            // 创建新文件
            if (cloudStorageQuota != null) cloudStorageQuota.requireProjectCapacity(projectId,
                    content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
            // 名字只被旧内容占着：加编号另放，旧内容不动
            if (nameHeldByOldContent(projectId, convFolder.getId(), finalName)) {
                finalName = resolveConflictingName(projectId, convFolder.getId(), finalName);
            }
            String logicalPath = "AI Assistant Files/" + convFolder.getName() + "/" + finalName;
            String physicalPath = buildPhysicalPath(projectId, convFolder.getId(), finalName);
            
            ProjectFile file = new ProjectFile();
            file.setProjectId(projectId);
            file.setParentId(convFolder.getId());
            file.setIsFolder(false);
            file.setName(finalName);
            file.setFileType("md");
            file.setFileSize((long) content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
            file.setFilePath(physicalPath);
            file.setWpsFileId(generateWpsFileId(projectId));
            file.setSortOrder(0);
            file.setUserId(userId);
            file.setCreatedAt(LocalDateTime.now());
            file.setUpdatedAt(LocalDateTime.now());
            
            ProjectFile saved = projectFileRepository.save(file);
            
            try {
                storageServiceFactory.getStorageService().save(physicalPath, new java.io.ByteArrayInputStream(content.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            } catch (Exception e) {
                log.error("创建 Artifact 物理文件失败: fileId=" + saved.getId(), e);
                 // 稍微清理一下
                 projectFileRepository.delete(saved);
                 throw new RuntimeException("Create artifact file failed", e);
            }
            return saved;
        }
    }

    /** 查这个名字的在用行；没有就占住路径再查一次——刚才可能正有另一个事务在建它。 */
    private Optional<ProjectFile> findOrReserve(Long projectId, Long parentId, String name) {
        Optional<ProjectFile> found = projectFileRepository.findByProjectIdAndParentIdAndNameAndIsDeletedFalse(projectId, parentId, name);
        if (found.isPresent()) return found;
        requirePath(buildPhysicalPath(projectId, parentId, name));
        return projectFileRepository.findByProjectIdAndParentIdAndNameAndIsDeletedFalse(projectId, parentId, name);
    }

    private ProjectFile ensureFolder(Long projectId, Long parentId, String name, Long userId) {
        Optional<ProjectFile> folderOpt = findOrReserve(projectId, parentId, name);
        if (folderOpt.isPresent()) {
            return folderOpt.get();
        }
        return createFolder(projectId, parentId, name, userId);
    }

    /**
     * 从项目根起逐级确保文件夹存在（"a/b/c" → 三段），返回最深一级。
     * 空白段跳过；某段已存在但是文件而不是文件夹时抛 IllegalArgumentException（不会把文件当目录往下钻）。
     * 插件宿主 Files.createFolderPath、AI 工具 move_file 的目标目录补建、会议录音目录都走这里，
     * 同名查找口径（未删除、同父、同名）只在这一处。
     */
    @Transactional
    public ProjectFile ensureFolderPath(Long projectId, Long userId, List<String> segments) {
        if (projectId == null) {
            throw new IllegalArgumentException(LangText.of("项目 ID 不能为空", "Project ID must not be empty"));
        }
        ProjectFile current = null;
        Long parentId = null;
        if (segments != null) {
            for (String raw : segments) {
                String seg = raw == null ? "" : raw.trim();
                if (seg.isEmpty()) continue;
                Optional<ProjectFile> existing = findOrReserve(projectId, parentId, seg);
                if (existing.isPresent()) {
                    if (!Boolean.TRUE.equals(existing.get().getIsFolder())) {
                        throw new IllegalArgumentException(LangText.of(
                                "路径段已存在但不是文件夹: ", "Path segment exists but is not a folder: ") + seg);
                    }
                    current = existing.get();
                } else {
                    current = createFolder(projectId, parentId, seg, userId);
                }
                parentId = current.getId();
            }
        }
        if (current == null) {
            throw new IllegalArgumentException(LangText.of("文件夹路径不能为空", "Folder path must not be empty"));
        }
        return current;
    }

    private Optional<ProjectFile> liveConversationFolder(Long projectId, String conversationId) {
        return projectFileRepository.findByWpsFileId(conversationId).stream()
                .filter(f -> Objects.equals(projectId, f.getProjectId()) && !Boolean.TRUE.equals(f.getIsDeleted()))
                .findFirst();
    }

    private ProjectFile ensureConversationFolder(Long projectId, Long parentId, String conversationId, Long userId) {
        // 1. Try by wpsFileId (Robust lookup) — exclude deleted/trashed folders before findFirst (dev-board#2117)
        // 只认本项目的未删除会话夹：既保证案卷隔离，也避免回收站旧夹导致重复新建目录；已有目录一律不改名。
        Optional<ProjectFile> byWpsId = liveConversationFolder(projectId, conversationId);
        if (byWpsId.isPresent()) {
            return byWpsId.get();
        }
        
        // 2. Try by Name (Fallback / Initial creation if wpsId wasn't set) — keep legacy conv-id folder name unchanged
        Optional<ProjectFile> byName = findOrReserve(projectId, parentId, conversationId);
        if (byName.isPresent()) {
            // Found by name. Let's update wpsFileId for future robustness if empty
            ProjectFile f = byName.get();
            if (!StringUtils.hasText(f.getWpsFileId())) {
                f.setWpsFileId(conversationId);
                projectFileRepository.save(f);
            }
            return f;
        }
        
        // 上一步占住了会话编号这个位置；占的时候可能等过同一会话的另一次保存，它建的夹以标题为名，只能按编号再查一次（dev-board#3044）
        byWpsId = liveConversationFolder(projectId, conversationId);
        if (byWpsId.isPresent()) {
            return byWpsId.get();
        }

        // 3. Create New (dev-board#2117: readable name chosen once at creation; never renamed later)
        String preferred = preferredConversationFolderName(projectId, conversationId);
        String baseName = preferred != null ? preferred : conversationId;
        String initialName = resolveUniqueChildFolderName(projectId, parentId, baseName, conversationId);
        // 夹名是标题，不是会话编号：真正要用的位置也要占住（dev-board#3044）。等到了别人刚建好的，就换下一个空名。
        for (String held = null; !initialName.equals(held); ) {
            held = initialName;
            requirePath(buildPhysicalPath(projectId, parentId, held));
            initialName = resolveUniqueChildFolderName(projectId, parentId, baseName, conversationId);
        }
        ProjectFile folder = new ProjectFile();
        folder.setProjectId(projectId);
        folder.setParentId(parentId);
        folder.setIsFolder(true);
        folder.setName(initialName);
        folder.setSortOrder(0);
        folder.setUserId(userId);
        folder.setCreatedAt(LocalDateTime.now());
        folder.setUpdatedAt(LocalDateTime.now());
        folder.setWpsFileId(conversationId); // CRITICAL: Link ID to Folder
        
        ProjectFile saved = projectFileRepository.save(folder);
        materializeLocalFolder(saved);
        return saved;
    }

    /**
     * 为「AI Assistant Files」下的会话子目录推导人类可读名称（dev-board#2117）：
     * 优先取该会话在本项目中的 conversationTitle，其次取首条用户消息的摘要；均无则返回 null（退回 conversationId）。
     */
    String preferredConversationFolderName(Long projectId, String conversationId) {
        if (aiMessageRepository == null || projectId == null || !StringUtils.hasText(conversationId)) return null;
        List<com.checkba.model.entity.ProjectAiMessage> msgs = aiMessageRepository.findByConversationIdOrderByCreatedAtAsc(conversationId);
        if (msgs == null || msgs.isEmpty()) return null;
        String firstUser = null;
        for (com.checkba.model.entity.ProjectAiMessage m : msgs) {
            if (!Objects.equals(projectId, m.getProjectId())) continue;
            if (StringUtils.hasText(m.getConversationTitle()) && !conversationId.equals(m.getConversationTitle().trim())) {
                String clean = sanitizeConversationFolderTitle(m.getConversationTitle());
                if (clean != null) return clean;
            }
            if (firstUser == null && "USER".equalsIgnoreCase(m.getRole())) {
                String candidate = StringUtils.hasText(m.getDisplayContent()) ? m.getDisplayContent() : m.getContent();
                if (StringUtils.hasText(candidate)) firstUser = candidate;
            }
        }
        if (firstUser == null) return null;
        // 去掉协议标签，保留人话前缀
        String stripped = stripAngleBracketTags(firstUser);
        return sanitizeConversationFolderTitle(stripped);
    }

    /** 线性去掉尖括号协议标签（如 {@code <ask_user_answer ...>}），避免正则回溯或残留告警。 */
    private static String stripAngleBracketTags(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int depth = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '<') {
                depth++;
                out.append(' ');
            } else if (c == '>' && depth > 0) {
                depth--;
            } else if (depth == 0) {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static final int MAX_CONVERSATION_FOLDER_LEN = 30;
    private static final java.util.regex.Pattern WINDOWS_RESERVED_FOLDER_NAME =
            java.util.regex.Pattern.compile("^(?:con|prn|aux|nul|clock\\$|com[0-9\\u00b9\\u00b2\\u00b3]|lpt[0-9\\u00b9\\u00b2\\u00b3])(?:\\..*)?$",
                    java.util.regex.Pattern.CASE_INSENSITIVE);

    /**
     * 清理会话文件夹名（dev-board#2117）：
     * - 替换路径非法字符与换行/空白为单空格；
     * - 剔除控制字符、改变文字方向的隐藏字符（Unicode Cf/bidi）及孤立代理项；
     * - 按完整 Unicode 字符截断至最多 30 个 UTF-16 单元，绝不切半代理对（如表情符号）；
     * - 去掉结尾的点和空格；结果为空、以点开头（如 .awd/.git）或 Windows 保留名（CON/NUL/COM1/aux.txt 等）返回 null（退回会话编号）。
     */
    static String sanitizeConversationFolderTitle(String raw) {
        if (!StringUtils.hasText(raw)) return null;
        StringBuilder cleaned = new StringBuilder(raw.length());
        boolean lastSpace = true;
        for (int i = 0; i < raw.length(); ) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            if (cp >= 0xD800 && cp <= 0xDFFF) {
                // Lone surrogate
                continue;
            }
            if (cp == '\\' || cp == '/' || cp == ':' || cp == '*' || cp == '?'
                    || cp == '"' || cp == '<' || cp == '>' || cp == '|'
                    || cp == '\r' || cp == '\n' || cp == '\t' || Character.isWhitespace(cp)) {
                if (!lastSpace) {
                    cleaned.append(' ');
                    lastSpace = true;
                }
                continue;
            }
            int type = Character.getType(cp);
            if (cp < 0x20 || cp == 0x7F || type == Character.CONTROL || type == Character.FORMAT) {
                continue;
            }
            cleaned.appendCodePoint(cp);
            lastSpace = false;
        }
        String s = cleaned.toString().trim();
        if (s.length() > MAX_CONVERSATION_FOLDER_LEN) {
            StringBuilder trunc = new StringBuilder(MAX_CONVERSATION_FOLDER_LEN);
            for (int i = 0; i < s.length(); ) {
                int cp = s.codePointAt(i);
                int charCount = Character.charCount(cp);
                if (trunc.length() + charCount > MAX_CONVERSATION_FOLDER_LEN) {
                    break;
                }
                trunc.appendCodePoint(cp);
                i += charCount;
            }
            s = trunc.toString().trim();
        }
        while (s.endsWith(".") || s.endsWith(" ")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.isEmpty() || s.startsWith(".") || WINDOWS_RESERVED_FOLDER_NAME.matcher(s).matches()) {
            return null;
        }
        return s;
    }

    /**
     * 同级目录下凡是本项目已有或曾用过的夹名（包括已进回收站的目录、既有文件物理路径占用的旧目录名、
     * 以及本项目其他会话历史消息里出现过「AI 助手文件/&lt;夹名&gt;/」或「AI Assistant Files/&lt;夹名&gt;/」的目录名）
     * 一律视为占用并加 (2)/(3) 避让，确保历史对话里的路径绝不会打开别的会话的文件（dev-board#2117）。
     */
    private String resolveUniqueChildFolderName(Long projectId, Long parentId, String desired, String currentConversationId) {
        List<ProjectFile> siblings = projectFileRepository.findByProjectIdAndParentIdOrderBySortOrderAsc(projectId, parentId);
        Set<String> taken = new HashSet<>();
        for (ProjectFile sib : siblings) {
            if (sib.getName() != null) taken.add(sib.getName().toLowerCase(Locale.ROOT));
        }
        for (ProjectFile row : projectFileRepository.findByProjectId(projectId)) {
            String segment = aiAssistantChildFolderFromPath(row.getFilePath());
            if (segment != null) taken.add(segment.toLowerCase(Locale.ROOT));
        }
        if (!isChildFolderNameTaken(projectId, currentConversationId, taken, desired)) return desired;
        for (int n = 2; n < 1000; n++) {
            String candidate = desired + " (" + n + ")";
            if (!isChildFolderNameTaken(projectId, currentConversationId, taken, candidate)) return candidate;
        }
        return desired + " (" + System.currentTimeMillis() + ")";
    }

    private boolean isChildFolderNameTaken(Long projectId, String currentConversationId, Set<String> taken, String candidate) {
        if (taken.contains(candidate.toLowerCase(Locale.ROOT))) {
            return true;
        }
        return isFolderNameReferencedByOtherConversationMessages(projectId, currentConversationId, candidate);
    }

    private boolean isFolderNameReferencedByOtherConversationMessages(Long projectId, String currentConversationId, String candidate) {
        if (aiMessageRepository == null || projectId == null || !StringUtils.hasText(candidate)) return false;
        String escaped = escapeLikePattern(candidate.toLowerCase(Locale.ROOT));
        String zhPattern = "%" + AI_ASSISTANT_FOLDER_ZH.toLowerCase(Locale.ROOT) + "/" + escaped + "/%";
        String enPattern = "%" + AI_ASSISTANT_FOLDER.toLowerCase(Locale.ROOT) + "/" + escaped + "/%";
        String exclude = currentConversationId == null ? "" : currentConversationId;
        return !aiMessageRepository.findFirstOtherConversationMessageMatchingFolderPath(
                projectId, exclude, zhPattern, enPattern, org.springframework.data.domain.PageRequest.of(0, 1)).isEmpty();
    }

    private static String escapeLikePattern(String literal) {
        return literal.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    private static String aiAssistantChildFolderFromPath(String filePath) {
        if (!StringUtils.hasText(filePath)) return null;
        String normalized = filePath.replace('\\', '/');
        String marker = "AI Assistant Files/";
        int idx = normalized.indexOf(marker);
        if (idx < 0) return null;
        int start = idx + marker.length();
        int slash = normalized.indexOf('/', start);
        if (slash <= start) return null;
        return normalized.substring(start, slash);
    }

    // ===== 压缩包（zip/7z/rar）预览与解压 =====================================
    // zip/7z 走 commons-compress（zip 用 GBK 兜底解码 Windows 中文名，UTF-8 标志位
    // 的条目仍按 UTF-8）；rar 走 junrar（仅 RAR4，RAR5/加密包报友好错误）。

    public static final java.util.Set<String> ARCHIVE_TYPES = java.util.Set.of("zip", "7z", "rar");
    private static final long MAX_ARCHIVE_BYTES = 1024L * 1024 * 1024;      // 整包载入内存，1GB 上限
    private static final long MAX_EXTRACT_TOTAL = 8L * 1024 * 1024 * 1024;  // 解压后总量上限（防 zip bomb）
    private static final int MAX_ARCHIVE_ENTRIES = 5000;
    private static final int MAX_ARCHIVE_ENTRY_BYTES = 128 * 1024 * 1024;

    public record ArchiveEntryContent(String name, byte[] bytes) { }

    /** Read one entry without importing it into the project. Never trust the declared size alone. */
    public ArchiveEntryContent readArchiveEntry(Long fileId, String path) {
        String requested = normalizeEntryPath(path);
        if (requested == null) throw new IllegalArgumentException(LangText.of("请选择压缩包内的文件", "Select a file in the archive"));
        ProjectFile archive = getFile(fileId);
        if (Boolean.TRUE.equals(archive.getIsDeleted())) {
            throw new IllegalArgumentException(LangText.of("压缩包已被删除", "The archive has been deleted"));
        }
        ArchiveEntryContent[] result = { null };
        int[] count = { 0 };
        try {
            walkArchiveEntry(archive, (raw, dir, size, content) -> {
                if (++count[0] > MAX_ARCHIVE_ENTRIES) {
                    throw new IllegalArgumentException(LangText.of("压缩包条目过多", "Too many entries in the archive"));
                }
                String normalized = normalizeEntryPath(raw);
                if (!requested.equals(normalized)) return;
                if (result[0] != null) {
                    throw new IllegalArgumentException(LangText.of("压缩包内存在重复路径，无法确定文件", "The archive contains an ambiguous duplicate path"));
                }
                if (dir || content == null) {
                    throw new IllegalArgumentException(LangText.of("请先解压文件夹，再预览或拖拽其中的文件", "Extract the folder before previewing or dragging its files"));
                }
                if (size > MAX_ARCHIVE_ENTRY_BYTES) throw archiveEntryTooLarge();
                try (java.io.InputStream in = content.call()) {
                    result[0] = new ArchiveEntryContent(normalized.substring(normalized.lastIndexOf('/') + 1),
                            readArchiveEntryBytes(in));
                }
            });
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException(archiveErrorMessage(e), e);
        }
        if (result[0] == null) throw new IllegalArgumentException(LangText.of("压缩包中找不到该文件", "File not found in the archive"));
        return result[0];
    }

    /** Local ZIPs are seekable: previewing a photo must not load the entire archive into memory. */
    private void walkArchiveEntry(ProjectFile archive, ArchiveVisitor visitor) throws Exception {
        if ("zip".equals(archiveType(archive))) {
            var resource = storageServiceFactory.getStorageService().load(archive.getFilePath());
            if (resource.isFile()) {
                java.nio.file.Path archivePath = resource.getFile().toPath();
                if (java.nio.file.Files.size(archivePath) > MAX_ARCHIVE_BYTES) {
                    throw new IllegalArgumentException(LangText.of("压缩包过大（上限 1GB）", "Archive too large (limit 1GB)"));
                }
                try (var zip = org.apache.commons.compress.archivers.zip.ZipFile.builder()
                        .setPath(archivePath).setCharset(java.nio.charset.StandardCharsets.UTF_8).get()) {
                    var entries = zip.getEntries();
                    while (entries.hasMoreElements()) {
                        var entry = entries.nextElement();
                        visitor.visit(zipEntryName(entry), entry.isDirectory(), entry.getSize(), () -> zip.getInputStream(entry));
                    }
                }
                return;
            }
        }
        walkArchive(archiveType(archive), loadArchiveBytes(archive), visitor);
    }

    private byte[] readArchiveEntryBytes(java.io.InputStream in) throws java.io.IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            if ((long) out.size() + read > MAX_ARCHIVE_ENTRY_BYTES) throw archiveEntryTooLarge();
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private IllegalArgumentException archiveEntryTooLarge() {
        return new IllegalArgumentException(LangText.of(
                "单个文件超过 128MB，请先解压后操作", "This file exceeds 128MB; extract the archive first"));
    }

    /** Publish a complete new file without overwriting an unindexed file already on disk. */
    @Transactional
    public ProjectFile importArchiveEntry(Long projectId, Long fileId, String path, Long parentId, Long userId) {
        if (projectId == null || userId == null) throw new IllegalArgumentException("Project and user are required");
        ProjectFile archive = getFile(fileId);
        if (!projectId.equals(archive.getProjectId())) throw new IllegalArgumentException(LangText.of("文件不属于该项目", "This file does not belong to this project"));
        parentId = resolveParentId(projectId, parentId);
        ArchiveEntryContent entry = readArchiveEntry(fileId, path);
        String name = entry.name().trim();
        validateNodeName(name);
        if (projectFileRepository.existsByProjectIdAndParentIdAndNameAndIdNot(projectId, parentId, name, -1L)) {
            throw new IllegalArgumentException(LangText.of("该文件夹下已存在同名文件: ", "A file with this name already exists: ") + name);
        }
        requireWithinProjectSizeLimit(projectId, entry.bytes().length);
        if (cloudStorageQuota != null) cloudStorageQuota.requireProjectCapacity(projectId, entry.bytes().length);
        int dot = name.lastIndexOf('.');
        String ext = dot > 0 ? name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT) : "";
        if (ext.length() > 32) ext = ext.substring(0, 32);
        String target = requireProjectScopedPath(projectId, buildPhysicalPath(projectId, parentId, name));
        if (!claimPath(target)) {
            throw new IllegalArgumentException(LangText.of("该文件夹下已存在同名文件: ", "A file with this name already exists: ") + name);
        }
        String staging = "projects/" + projectId + "/.awd/archive-" + UUID.randomUUID() + ".tmp";
        var storage = storageServiceFactory.getStorageService();
        boolean[] published = {false};
        boolean transactional = org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive();
        if (transactional) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        /** 清理排在释放路径占用之前，见 claimPath。 */
                        @Override public int getOrder() { return LOWEST_PRECEDENCE - 1; }
                        @Override public void afterCommit() {
                            try {
                                if (transactionManager == null) { signalChange(projectId, userId); return; }
                                var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
                                tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                                tx.executeWithoutResult(status -> signalChange(projectId, userId));
                            } catch (RuntimeException e) {
                                log.warn("归档文件已导入，版本变更信号失败", e);
                            }
                        }
                        @Override public void afterCompletion(int status) {
                            if (status != STATUS_COMMITTED && published[0]) cleanupArchiveImport(target);
                            cleanupArchiveImport(staging);
                        }
                    });
        }
        try {
            storage.save(staging, new java.io.ByteArrayInputStream(entry.bytes()));
            // moveNew is the no-overwrite boundary, including files Finder has created since the last scan.
            storage.moveNew(staging, target);
            published[0] = true;
            ProjectFile created = new ProjectFile();
            created.setProjectId(projectId);
            created.setParentId(parentId);
            created.setIsFolder(false);
            created.setName(name);
            created.setFileType(ext);
            created.setFileSize((long) entry.bytes().length);
            created.setFilePath(target);
            created.setWpsFileId(generateWpsFileId(projectId));
            Integer order = projectFileRepository.maxSortOrder(projectId, parentId);
            created.setSortOrder((order == null ? -1 : order) + 1);
            created.setUserId(userId);
            ProjectFileAccessService.inheritAiBlock(created, archive);
            created.setCreatedAt(LocalDateTime.now());
            created.setUpdatedAt(LocalDateTime.now());
            ProjectFile saved = projectFileRepository.saveAndFlush(created);
            if (!transactional) signalChange(projectId, userId);
            return saved;
        } catch (RuntimeException e) {
            if (published[0]) { cleanupArchiveImport(target); published[0] = false; }
            cleanupArchiveImport(staging);
            if (e instanceof com.checkba.storage.StorageException) {
                if (e.getCause() instanceof java.nio.file.FileAlreadyExistsException) {
                    throw new IllegalArgumentException(LangText.of("目标目录已有同名文件，未覆盖: ", "The destination already contains this file; it was not overwritten: ") + name, e);
                }
                throw new IllegalArgumentException(LangText.of("保存解压文件失败，请重试", "Failed to save the extracted file; please retry"), e);
            }
            throw e;
        }
    }

    private void cleanupArchiveImport(String path) {
        try { storageServiceFactory.getStorageService().delete(path); }
        catch (RuntimeException e) { log.warn("清理未完成的归档导入文件失败", e); }
    }

    /** 条目访问器：list 与 extract 共用同一套格式遍历逻辑。content 仅文件条目非 null。 */
    private interface ArchiveVisitor {
        void visit(String path, boolean dir, long size, java.util.concurrent.Callable<java.io.InputStream> content) throws Exception;
    }

    /** 压缩包条目列表（预览用）。 */
    public List<java.util.Map<String, Object>> listArchiveEntries(Long fileId) {
        ProjectFile pf = getFile(fileId);
        byte[] bytes = loadArchiveBytes(pf);
        List<java.util.Map<String, Object>> entries = new ArrayList<>();
        try {
            walkArchive(archiveType(pf), bytes, (path, dir, size, content) -> {
                String norm = normalizeEntryPath(path);
                if (norm == null) return; // 系统噪音（__MACOSX/.DS_Store）或空路径
                if (entries.size() >= MAX_ARCHIVE_ENTRIES) throw new IllegalArgumentException(LangText.of("压缩包条目过多（上限 ", "Too many entries in the archive (limit ") + MAX_ARCHIVE_ENTRIES + LangText.of("）", ")"));
                java.util.Map<String, Object> e = new java.util.LinkedHashMap<>();
                e.put("path", norm);
                e.put("name", norm.substring(norm.lastIndexOf('/') + 1));
                e.put("dir", dir);
                e.put("size", dir ? 0L : Math.max(0L, size));
                entries.add(e);
            });
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException(archiveErrorMessage(e), e);
        }
        return entries;
    }

    /**
     * 解压到压缩包所在目录下的新文件夹（重名自动加 " (n)"），逐条目建文件夹/文件
     * 记录并写入字节。返回新建的根文件夹。
     *
     * <p>官方云直接写到正式位置，由空间配额那套在失败时清理；其余先写暂存处，见 {@link #extractStaged}。
     */
    @Transactional
    public ProjectFile extractArchive(Long projectId, Long fileId, Long userId) {
        ProjectFile pf = getFile(fileId);
        if (!projectId.equals(pf.getProjectId())) throw new IllegalArgumentException(LangText.of("文件不属于该项目", "This file does not belong to this project"));
        byte[] bytes = loadArchiveBytes(pf);

        String baseName = pf.getName();
        int dot = baseName.lastIndexOf('.');
        if (dot > 0) baseName = baseName.substring(0, dot);
        // 整个包只有一个顶层文件夹时，以它为根（不再套一层「包名/顶层名/…」，patrol 20261204-1040）
        String topFolder = singleTopFolder(pf, bytes);
        String stripPrefix = topFolder == null ? null : topFolder + "/";
        if (topFolder != null) baseName = topFolder;
        String folderName = resolveConflictingName(projectId, pf.getParentId(), baseName.trim());
        if (extractions != null && !(cloudStorageQuota != null && cloudStorageQuota.isEnabled())
                && org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            return extractStaged(projectId, pf, bytes, folderName, stripPrefix, userId);
        }
        ProjectFile root = createFolder(projectId, pf.getParentId(), folderName, userId);

        // 条目路径 -> 已建文件夹 id 缓存；计数与总量护栏
        java.util.Map<String, Long> folderIds = new java.util.HashMap<>();
        long[] totals = { 0L, 0L, 0L }; // files, folders, bytes
        try {
            walkArchive(archiveType(pf), bytes, (path, dir, size, content) -> {
                String norm = normalizeEntryPath(path);
                if (norm == null) return;
                if (stripPrefix != null) {
                    if (!norm.startsWith(stripPrefix)) return; // 顶层文件夹自身的目录条目
                    norm = norm.substring(stripPrefix.length());
                }
                if (totals[0] + totals[1] >= MAX_ARCHIVE_ENTRIES) throw new IllegalArgumentException(LangText.of("压缩包条目过多（上限 ", "Too many entries in the archive (limit ") + MAX_ARCHIVE_ENTRIES + LangText.of("）", ")"));
                String[] segs = norm.split("/");
                // 逐级确保父文件夹存在（目录条目建到最后一级，文件条目建到倒数第二级）
                Long parentId = root.getId();
                int folderDepth = dir ? segs.length : segs.length - 1;
                StringBuilder prefix = new StringBuilder();
                for (int i = 0; i < folderDepth; i++) {
                    prefix.append(segs[i]).append('/');
                    String key = prefix.toString();
                    Long cached = folderIds.get(key);
                    if (cached == null) {
                        ProjectFile f = ensureFolder(projectId, parentId, segs[i], userId);
                        cached = f.getId();
                        folderIds.put(key, cached);
                        totals[1]++;
                    }
                    parentId = cached;
                }
                if (dir || content == null) return;

                byte[] data;
                try (java.io.InputStream in = content.call()) {
                    data = in.readAllBytes();
                }
                totals[2] += data.length;
                if (totals[2] > MAX_EXTRACT_TOTAL) throw new IllegalArgumentException(LangText.of("解压后总量超过上限", "Extracted size exceeds the limit"));
                String fileName = resolveConflictingName(projectId, parentId, segs[segs.length - 1].trim());
                String ext = "";
                int d2 = fileName.lastIndexOf('.');
                if (d2 > 0 && d2 < fileName.length() - 1) ext = fileName.substring(d2 + 1).toLowerCase();
                if (ext.length() > 32) ext = ext.substring(0, 32);
                ProjectFile rec = createFile(projectId, parentId, fileName, ext, (long) data.length,
                        null, generateWpsFileId(projectId), userId);
                ProjectFileAccessService.inheritAiBlock(projectFileRepository, rec, pf);
                storageServiceFactory.getStorageService().save(rec.getFilePath(), new java.io.ByteArrayInputStream(data));
                totals[0]++;
            });
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException(archiveErrorMessage(e), e);
        }
        log.info("解压完成: {} -> 文件夹「{}」({} 文件 / {} 文件夹, {} bytes)", LogSafe.chars(pf.getName()), LogSafe.chars(folderName), totals[0], totals[1], totals[2]);
        return root;
    }

    /** 解压出来的一层文件夹：{@code path} 相对最外层，空串是最外层自己。 */
    private static final class Unpacked {
        final Long id;
        final String path;
        final java.util.Set<String> names = new java.util.HashSet<>();
        final java.util.Map<String, Unpacked> folders = new java.util.HashMap<>();
        int nextOrder;

        Unpacked(Long id, String path) { this.id = id; this.path = path; }

        String child(String name) { return path.isEmpty() ? name : path + "/" + name; }
    }

    /**
     * 先解到项目内 .awd/ 下的暂存处，全部校验和登记做完，提交前才整个移到正式位置（dev-board#3044）。
     * 最外层文件夹的路径已由 {@link #resolveConflictingName} 占住，占到事务结束，对账让开它下面的一切；
     * 所以这里逐条建行不再逐条占路径，重名只看这个包自己写出来的。失败时盘上和登记都回到之前。
     */
    private ProjectFile extractStaged(Long projectId, ProjectFile archive, byte[] bytes, String folderName, String stripPrefix, Long userId) {
        if (!StringUtils.hasText(folderName)) throw new IllegalArgumentException(LangText.of("文件夹名称不能为空", "Folder name must not be empty"));
        if (userId == null) throw new IllegalArgumentException(LangText.of("用户 ID 不能为空", "User ID must not be empty"));
        validateNodeName(folderName);
        Long parentId = resolveParentId(projectId, archive.getParentId());
        String target = requireProjectScopedPath(projectId, buildPhysicalPath(projectId, parentId, folderName));
        Integer lastOrder = projectFileRepository.maxSortOrder(projectId, parentId);
        ProjectFile root = projectFileRepository.save(unpackedRow(projectId, parentId, folderName, true, (lastOrder == null ? -1 : lastOrder) + 1, userId));

        ExtractionStaging.Unpack unpack = extractions.begin(projectId, target, root.getUid());
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    /** 清理排在释放路径占用之前，见 claimPath。 */
                    @Override public int getOrder() { return LOWEST_PRECEDENCE - 1; }
                    @Override public void afterCompletion(int status) {
                        unpack.finish(status == STATUS_COMMITTED ? Boolean.TRUE : status == STATUS_ROLLED_BACK ? Boolean.FALSE : null);
                    }
                });
        var storage = storageServiceFactory.getStorageService();
        boolean foldersOnDisk = storageResolver.hasLocalRoot(projectId);
        Unpacked top = new Unpacked(root.getId(), "");
        long[] totals = { 0L, 0L, 0L }; // files, folders, bytes
        try {
            if (foldersOnDisk) java.nio.file.Files.createDirectories(storageResolver.resolve(unpack.key("")));
            walkArchive(archiveType(archive), bytes, (path, dir, size, content) -> {
                String norm = normalizeEntryPath(path);
                if (norm == null) return;
                if (stripPrefix != null) {
                    if (!norm.startsWith(stripPrefix)) return; // 顶层文件夹自身的目录条目
                    norm = norm.substring(stripPrefix.length());
                }
                if (totals[0] + totals[1] >= MAX_ARCHIVE_ENTRIES) throw new IllegalArgumentException(LangText.of("压缩包条目过多（上限 ", "Too many entries in the archive (limit ") + MAX_ARCHIVE_ENTRIES + LangText.of("）", ")"));
                String[] segs = norm.split("/");
                Unpacked in = top;
                for (int i = 0; i < (dir ? segs.length : segs.length - 1); i++) {
                    Unpacked next = in.folders.get(segs[i]);
                    if (next == null) {
                        String at = in.child(segs[i]);
                        if (!in.names.add(segs[i])) {
                            throw new IllegalArgumentException(LangText.of("该文件夹下已存在同名文件: ", "A file with this name already exists: ") + segs[i]);
                        }
                        validateNodeName(segs[i]);
                        next = new Unpacked(projectFileRepository.save(unpackedRow(projectId, in.id, segs[i], true, in.nextOrder++, userId)).getId(), at);
                        if (foldersOnDisk) java.nio.file.Files.createDirectories(storageResolver.resolve(unpack.key(at)));
                        unpack.folder(at);
                        in.folders.put(segs[i], next);
                        totals[1]++;
                    }
                    in = next;
                }
                if (dir || content == null) return;

                byte[] data;
                try (java.io.InputStream stream = content.call()) {
                    data = stream.readAllBytes();
                }
                totals[2] += data.length;
                if (totals[2] > MAX_EXTRACT_TOTAL) throw new IllegalArgumentException(LangText.of("解压后总量超过上限", "Extracted size exceeds the limit"));
                String wanted = segs[segs.length - 1];
                int dot = wanted.lastIndexOf('.');
                boolean hasExt = dot > 0 && dot < wanted.length() - 1;
                String name = wanted;
                // 不分大小写的磁盘上 a.docx 与 A.docx 是同一个文件，所以除了名字还要看暂存处
                for (int i = 1; in.names.contains(name) || storage.exists(unpack.key(in.child(name))); i++) {
                    if (i > 1000) throw new IllegalArgumentException(LangText.of("该文件夹下同名文件过多，请手动改名: ", "Too many files with this name in this folder; please rename manually: ") + wanted);
                    name = hasExt ? wanted.substring(0, dot) + " (" + i + ")" + wanted.substring(dot) : wanted + " (" + i + ")";
                }
                validateNodeName(name);
                String ext = hasExt ? wanted.substring(dot + 1).toLowerCase() : "";
                String at = in.child(name);
                ProjectFile row = unpackedRow(projectId, in.id, name, false, in.nextOrder++, userId);
                row.setFileType(ext.length() > 32 ? ext.substring(0, 32) : ext);
                row.setFileSize((long) data.length);
                row.setFilePath(requireProjectScopedPath(projectId, target + "/" + at));
                row.setWpsFileId(generateWpsFileId(projectId));
                ProjectFileAccessService.inheritAiBlock(row, archive);
                projectFileRepository.save(row);
                storage.save(unpack.key(at), new java.io.ByteArrayInputStream(data));
                in.names.add(name);
                unpack.file(at);
                totals[0]++;
            });
            projectFileRepository.flush(); // 登记有问题要在移过去之前就失败
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException(archiveErrorMessage(e), e);
        }
        unpack.publish(storage);
        signalChange(projectId, userId);
        log.info("解压完成: {} -> 文件夹「{}」({} 文件 / {} 文件夹, {} bytes)", LogSafe.chars(archive.getName()), LogSafe.chars(folderName), totals[0], totals[1], totals[2]);
        return root;
    }

    private static ProjectFile unpackedRow(Long projectId, Long parentId, String name, boolean folder, int order, Long userId) {
        ProjectFile row = new ProjectFile();
        row.setProjectId(projectId);
        row.setParentId(parentId);
        row.setIsFolder(folder);
        row.setName(name);
        row.setSortOrder(order);
        row.setUserId(userId);
        row.setCreatedAt(LocalDateTime.now());
        row.setUpdatedAt(LocalDateTime.now());
        return row;
    }

    /** 所有条目都在同一个顶层文件夹下时返回该文件夹名，否则 null。 */
    private String singleTopFolder(ProjectFile pf, byte[] bytes) {
        String[] top = { null };
        boolean[] single = { true, false }; // single, sawNested
        try {
            walkArchive(archiveType(pf), bytes, (path, dir, size, content) -> {
                String norm = normalizeEntryPath(path);
                if (norm == null || !single[0]) return;
                int slash = norm.indexOf('/');
                String first = slash < 0 ? norm : norm.substring(0, slash);
                if (slash < 0 && !dir) { single[0] = false; return; } // 顶层有文件
                if (slash >= 0) single[1] = true;
                if (top[0] == null) top[0] = first;
                else if (!top[0].equals(first)) single[0] = false;
            });
        } catch (Exception e) {
            return null; // 解压主流程会给出正式错误
        }
        return single[0] && single[1] ? top[0] : null;
    }

    /**
     * 右键「压缩为 ZIP」：把选中的文件/文件夹（文件夹连子孙）打成一个 zip，存在首项所在目录
     * （重名自动加序号）。单项取其名，多项为「首项名等N项.zip」。条目数与总量沿用解压的护栏。
     */
    @Transactional
    public ProjectFile compressToZip(Long projectId, List<Long> fileIds, Long userId) {
        if (fileIds == null || fileIds.stream().noneMatch(Objects::nonNull)) {
            throw new IllegalArgumentException(LangText.of("请选择要压缩的文件", "Please select files to compress"));
        }
        List<ProjectFile> roots = new ArrayList<>();
        for (Long id : new java.util.LinkedHashSet<>(fileIds)) {
            if (id == null) continue;
            ProjectFile f = getFile(id);
            if (!Objects.equals(projectId, f.getProjectId()) || Boolean.TRUE.equals(f.getIsDeleted())) {
                throw new IllegalArgumentException(LangText.of("文件不存在或不属于该项目", "File does not exist or does not belong to this project"));
            }
            roots.add(f);
        }
        // dev-board#2084: AI 助手文件不进压缩包。混在选择里（如根目录全选）就跳过，只选了它们则明确拒绝；
        // 从上层文件夹往下打包时整棵子树跳过。
        java.util.Set<Long> aiAssistant = AiAssistantFiles.subtreeIds(projectId, projectFileRepository);
        roots.removeIf(r -> aiAssistant.contains(r.getId()));
        if (roots.isEmpty()) {
            throw new IllegalArgumentException(AiAssistantFiles.refusal());
        }
        ProjectFile first = roots.get(0);
        String stem = first.getName();
        int dot = Boolean.TRUE.equals(first.getIsFolder()) ? -1 : stem.lastIndexOf('.');
        if (dot > 0) stem = stem.substring(0, dot);
        String zipName = roots.size() == 1 ? stem + ".zip"
                : stem + LangText.of("等" + roots.size() + "项.zip", "_and_" + (roots.size() - 1) + "_more.zip");

        java.nio.file.Path tmp = null;
        try {
            tmp = java.nio.file.Files.createTempFile("awd-zip-", ".zip");
            long[] totals = { 0L, 0L }; // entries, bytes
            List<ProjectFile> blocked = new ArrayList<>(); // one blocked file makes the whole archive blocked (dev-board#2801); transcript exports pass their sources on (dev-board#484)
            java.util.Set<String> used = new java.util.HashSet<>();
            try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(
                    java.nio.file.Files.newOutputStream(tmp), java.nio.charset.StandardCharsets.UTF_8)) {
                for (ProjectFile root : roots) {
                    zipRecursive(zos, root, "", used, totals, aiAssistant, blocked);
                }
            }
            long size = java.nio.file.Files.size(tmp);
            ProjectFile created = createFile(projectId, first.getParentId(), zipName, "zip", size,
                    null, generateWpsFileId(projectId), userId, ConflictPolicy.RENAME);
            ProjectFileAccessService.inheritAiBlock(projectFileRepository, created, blocked.toArray(ProjectFile[]::new));
            try (java.io.InputStream in = java.nio.file.Files.newInputStream(tmp)) {
                storageServiceFactory.getStorageService().save(created.getFilePath(), in);
            }
            signalChange(projectId, userId);
            log.info("压缩完成: {} 项 -> 「{}」({} 条目, {} bytes)", roots.size(), LogSafe.chars(created.getName()), totals[0], totals[1]);
            return created;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException(LangText.of("压缩失败: ", "Compression failed: ") + e.getMessage(), e);
        } finally {
            if (tmp != null) {
                try { java.nio.file.Files.deleteIfExists(tmp); } catch (java.io.IOException ignored) { }
            }
        }
    }

    private void zipRecursive(java.util.zip.ZipOutputStream zos, ProjectFile node, String prefix,
                              java.util.Set<String> used, long[] totals, java.util.Set<Long> skip, List<ProjectFile> blocked) throws Exception {
        if (++totals[0] > MAX_ARCHIVE_ENTRIES) {
            throw new IllegalArgumentException(LangText.of("文件过多，无法压缩（上限 ", "Too many files to compress (limit ") + MAX_ARCHIVE_ENTRIES + LangText.of("）", ")"));
        }
        boolean folder = Boolean.TRUE.equals(node.getIsFolder());
        String entryName = uniqueEntryName(prefix, node.getName(), folder, used);
        if (folder) {
            zos.putNextEntry(new java.util.zip.ZipEntry(entryName));
            zos.closeEntry();
            for (ProjectFile child : projectFileRepository.findByProjectIdAndParentIdAndIsDeletedFalseOrderBySortOrderAsc(node.getProjectId(), node.getId())) {
                if (skip.contains(child.getId())) continue;
                zipRecursive(zos, child, entryName, used, totals, skip, blocked);
            }
            return;
        }
        if (!ProjectFileAccessService.canAiRead(node) || node.getTranscriptSources() != null || node.getTranscriptRecordings() != null) blocked.add(node);
        zos.putNextEntry(new java.util.zip.ZipEntry(entryName));
        if (StringUtils.hasText(node.getFilePath())) {
            try (java.io.InputStream in = storageServiceFactory.getStorageService().load(node.getFilePath()).getInputStream()) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    totals[1] += n;
                    if (totals[1] > MAX_ARCHIVE_BYTES) {
                        throw new IllegalArgumentException(LangText.of("文件总量超过 1GB，无法压缩", "Total size exceeds 1GB and cannot be compressed"));
                    }
                    zos.write(buf, 0, n);
                }
            }
        }
        zos.closeEntry();
    }

    /** 同一 zip 内条目名去重（跨目录选中的同名项、选中项与其子孙同时被选）："a.pdf" → "a (2).pdf"。 */
    private static String uniqueEntryName(String prefix, String name, boolean folder, java.util.Set<String> used) {
        String suffix = folder ? "/" : "";
        String candidate = prefix + name + suffix;
        int dot = folder ? -1 : name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 2; !used.add(candidate); i++) {
            candidate = prefix + base + " (" + i + ")" + ext + suffix;
        }
        return candidate;
    }

    private String archiveType(ProjectFile pf) {
        String t = pf.getFileType() == null ? "" : pf.getFileType().toLowerCase();
        if (!ARCHIVE_TYPES.contains(t)) throw new IllegalArgumentException(LangText.of("不支持的压缩包类型: ", "Unsupported archive type: ") + t);
        return t;
    }

    private byte[] loadArchiveBytes(ProjectFile pf) {
        if (pf.getFileSize() != null && pf.getFileSize() > MAX_ARCHIVE_BYTES) {
            throw new IllegalArgumentException(LangText.of("压缩包过大（上限 1GB）", "Archive too large (limit 1GB)"));
        }
        try {
            byte[] bytes = getFileBytes(pf.getId());
            if (bytes == null || bytes.length == 0) throw new IllegalArgumentException(LangText.of("压缩包为空或不存在", "The archive is empty or does not exist"));
            if (bytes.length > MAX_ARCHIVE_BYTES) throw new IllegalArgumentException(LangText.of("压缩包过大（上限 1GB）", "Archive too large (limit 1GB)"));
            return bytes;
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException(LangText.of("读取压缩包失败: ", "Failed to read archive: ") + e.getMessage(), e);
        }
    }

    /**
     * 规范化条目路径：统一分隔符、去空段；含 ".." 的直接拒绝（zip-slip）；
     * 返回 null 表示应跳过（__MACOSX / .DS_Store / 空路径）。
     */
    private String normalizeEntryPath(String raw) {
        if (raw == null) return null;
        String p = raw.replace('\\', '/');
        if (p.startsWith("/") || p.matches("^[A-Za-z]:.*") || p.chars().anyMatch(c -> c < 32 || c == 127)) {
            throw new IllegalArgumentException(LangText.of("压缩包含非法路径: ", "Archive contains an invalid path: ") + raw);
        }
        List<String> segs = new ArrayList<>();
        for (String s : p.split("/")) {
            String seg = s.trim();
            if (seg.isEmpty() || ".".equals(seg)) continue;
            if ("..".equals(seg)) throw new IllegalArgumentException(LangText.of("压缩包含非法路径: ", "Archive contains an invalid path: ") + raw);
            segs.add(seg);
        }
        if (segs.isEmpty()) return null;
        if ("__MACOSX".equals(segs.get(0)) || ".DS_Store".equals(segs.get(segs.size() - 1))) return null;
        return String.join("/", segs);
    }

    private void walkArchive(String type, byte[] bytes, ArchiveVisitor visitor) throws Exception {
        switch (type) {
            case "zip": {
                try (org.apache.commons.compress.archivers.zip.ZipFile zf = openZip(bytes)) {
                    var en = zf.getEntries();
                    while (en.hasMoreElements()) {
                        var e = en.nextElement();
                        visitor.visit(zipEntryName(e), e.isDirectory(), e.getSize(), () -> zf.getInputStream(e));
                    }
                }
                return;
            }
            case "7z": {
                try (org.apache.commons.compress.archivers.sevenz.SevenZFile sz =
                             org.apache.commons.compress.archivers.sevenz.SevenZFile.builder()
                                     .setSeekableByteChannel(new org.apache.commons.compress.utils.SeekableInMemoryByteChannel(bytes))
                                     .get()) {
                    org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry e;
                    while ((e = sz.getNextEntry()) != null) {
                        final var entry = e;
                        visitor.visit(e.getName(), e.isDirectory(), e.getSize(), () -> sz.getInputStream(entry));
                    }
                }
                return;
            }
            case "rar": {
                try (com.github.junrar.Archive ar = new com.github.junrar.Archive(new java.io.ByteArrayInputStream(bytes))) {
                    for (com.github.junrar.rarfile.FileHeader h : ar.getFileHeaders()) {
                        if (h.isEncrypted()) throw new IllegalArgumentException(LangText.of("加密压缩包暂不支持", "Encrypted archives are not supported yet"));
                        visitor.visit(h.getFileName(), h.isDirectory(), h.getFullUnpackSize(), () -> ar.getInputStream(h));
                    }
                }
                return;
            }
            default:
                throw new IllegalArgumentException(LangText.of("不支持的压缩包类型: ", "Unsupported archive type: ") + type);
        }
    }

    /**
     * 打开 zip：按 UTF-8 打开（commons-compress 对 UTF-8 用替换字符宽松解码，
     * 任何包都能打开）；无 EFS 标志位的条目名再经 zipEntryName 按原始字节
     * 启发式修正。
     */
    private org.apache.commons.compress.archivers.zip.ZipFile openZip(byte[] bytes) throws java.io.IOException {
        return org.apache.commons.compress.archivers.zip.ZipFile.builder()
                .setSeekableByteChannel(new org.apache.commons.compress.utils.SeekableInMemoryByteChannel(bytes))
                .setCharset(java.nio.charset.StandardCharsets.UTF_8)
                .get();
    }

    /**
     * 条目名解码：带 UTF-8(EFS) 标志位的直接用；否则取原始字节做严格 UTF-8 →
     * 严格 GBK 的启发式（macOS zip 写 UTF-8 名不设标志位；旧版 Windows 写 GBK 名）。
     * 都失败就保留宽松解码结果，至少不炸整个包。
     */
    private String zipEntryName(org.apache.commons.compress.archivers.zip.ZipArchiveEntry e) {
        byte[] raw = e.getRawName();
        if (raw == null || (e.getGeneralPurposeBit() != null && e.getGeneralPurposeBit().usesUTF8ForNames())) {
            return e.getName();
        }
        for (java.nio.charset.Charset cs : new java.nio.charset.Charset[]{
                java.nio.charset.StandardCharsets.UTF_8, java.nio.charset.Charset.forName("GBK")}) {
            try {
                return cs.newDecoder()
                        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                        .decode(java.nio.ByteBuffer.wrap(raw)).toString();
            } catch (java.nio.charset.CharacterCodingException ignored) { /* 下一个编码 */ }
        }
        return e.getName();
    }

    private String archiveErrorMessage(Exception e) {
        String name = e.getClass().getSimpleName();
        String msg = e.getMessage() == null ? "" : e.getMessage();
        if (name.contains("UnsupportedRarV5") || msg.contains("rar 5")) {
            return LangText.of("RAR5 格式暂不支持，请转存为 zip 或 RAR4 后重试", "RAR5 format is not supported yet; please re-save as zip or RAR4 and try again");
        }
        if (name.contains("PasswordRequired") || msg.toLowerCase().contains("password") || msg.contains("加密")) {
            return LangText.of("加密压缩包暂不支持", "Encrypted archives are not supported yet");
        }
        log.warn("压缩包解析失败", e);
        return LangText.of("压缩包解析失败：文件可能已损坏或格式不受支持", "Failed to parse the archive: the file may be corrupted or the format is unsupported");
    }

    /**
     * 通知版本记录：项目文件发生了变更。
     * 版本记录是保险不是主流程——任何异常只记日志，绝不阻断文件操作。
     */
    void signalChange(Long projectId, Long userId) {
        signalChange(projectId, userId, false);
    }

    /** diskScan：来自本地文件夹对账，见 {@link com.checkba.version.WorkSessionService#onDiskScanSignal}。 */
    void signalChange(Long projectId, Long userId, boolean diskScan) {
        if (projectId == null) return;
        // 埋点：仅计数，不带任何文件/项目信息
        telemetryService.record("file.changed", null);
        try {
            String name = signatureNameOrNull(userId);
            if (name == null) {
                // 查不到人（AI 路径的占位 userId 10001、异步任务没有会话用户）：退到项目负责人，
                // userId 一并换掉——否则这一笔成了工作段最后的操作者，空闲自动结束时
                // 整段署成泛称「用户」，邮箱也对不上「是不是我」（BUG-59）。
                Long ownerId = projectOwnerId(projectId);
                String ownerName = ownerId == null || ownerId.equals(userId) ? null : signatureNameOrNull(ownerId);
                if (ownerName != null) {
                    userId = ownerId;
                    name = ownerName;
                }
            }
            String signer = name != null ? name : LangText.of("用户", "User");
            if (diskScan) workSessionService.onDiskScanSignal(projectId, userId, signer);
            else workSessionService.onChangeSignal(projectId, userId, signer);
        } catch (Exception e) {
            log.warn("发送版本变更信号失败: project={}", projectId, e);
        }
    }

    private String signatureNameOrNull(Long userId) {
        if (userId == null) return null;
        try {
            return UserService.signatureName(userService.getUserById(userId));
        } catch (Exception e) {
            log.warn("解析用户名失败: userId={}", userId, e);
            return null;
        }
    }

    private Long projectOwnerId(Long projectId) {
        if (projectRepository == null) return null;
        try {
            return projectRepository.findById(projectId)
                    .map(com.checkba.model.entity.Project::getUserId).orElse(null);
        } catch (Exception e) {
            log.warn("读取项目负责人失败: project={}", projectId, e);
            return null;
        }
    }
}
