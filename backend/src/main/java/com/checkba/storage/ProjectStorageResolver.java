// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.storage;

import com.checkba.model.entity.Project;
import com.checkba.repository.ProjectRepository;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 逻辑存储路径 → 物理磁盘路径的唯一映射点。
 *
 * 逻辑路径（storage key）即 ProjectFile.filePath 的格式：
 *   projects/{projectId}/...   —— 项目命名空间
 *   avatars/... clipboard/... favorites/... checkpoints/... ocr/... repos/... —— 全局命名空间
 *
 * 项目命名空间的物理位置由 Project.localRoot 决定：
 *   localRoot 非空（IDE 化本地文件夹项目）→ {localRoot}/...
 *   localRoot 为空（存量托管项目）      → {globalRoot}/projects/{projectId}/...
 * 全局命名空间恒在 {globalRoot} 下。
 *
 * 版本记录的 git 工作树（ProjectRepoService.workTree）与本类 projectRoot 必须同源——
 * 两者都从这里取，"git 提交的内容 = 用户看到的文件" 由此成为契约保证而非巧合。
 */
@Component
public class ProjectStorageResolver {

    private static final Pattern PROJECT_KEY = Pattern.compile("^projects/(\\d+)(?:/(.*))?$");

    private final ProjectRepository projectRepository;
    @org.springframework.beans.factory.annotation.Autowired
    private com.checkba.repository.ProjectFileRepository projectFileRepository;
    /**
     * 全局存储根。可在运行期被 {@code StorageLocationService} 改写（用户自选存储位置，PR-C），
     * 故为 volatile：迁移线程写、各业务线程读。
     */
    private volatile Path globalRoot;
    /** 配置文件里写的默认位置，迁移后仍需展示「默认位置」与判断是否已自选。 */
    private final Path configuredRoot;
    private final Path templateDoc;
    private final long projectSizeLimitBytes;
    private final boolean exemptLocalFolderProjects;
    /** projectId → localRoot（Optional.empty = 存量托管项目）。只缓存确实存在的项目行。 */
    private final Map<Long, Optional<Path>> localRootCache = new ConcurrentHashMap<>();
    private final java.util.Set<Long> deletedProjects = ConcurrentHashMap.newKeySet();

    public ProjectStorageResolver(StorageProperties storageProperties, ProjectRepository projectRepository) {
        this.projectRepository = projectRepository;
        this.configuredRoot = resolveConfiguredPath(storageProperties.getLocal().getRootPath());
        this.globalRoot = configuredRoot;
        this.templateDoc = resolveConfiguredPath(storageProperties.getLocal().getTemplatePath());
        this.projectSizeLimitBytes = storageProperties.getProjectSizeLimit().toBytes();
        this.exemptLocalFolderProjects = storageProperties.isExemptLocalFolderProjects();
    }

    /**
     * 项目总量闸（dev-board#1038）：已有总量 + 本次新增是否超过 {@code storage.project-size-limit}。
     * 开了 {@code storage.exempt-local-folder-projects} 时，本机文件夹项目永不超限。
     */
    public boolean exceedsProjectSizeLimit(long projectId, Long currentTotal, long incomingBytes) {
        if (exemptLocalFolderProjects && (hasLocalRoot(projectId) || isLooseFileWorkspace(projectId))) {
            return false;
        }
        return currentTotal != null && currentTotal + incomingBytes > projectSizeLimitBytes;
    }

    /** 超限提示（带上配置的上限值）。 */
    public String projectSizeLimitMessage() {
        String limit = formatSize(projectSizeLimitBytes);
        return com.checkba.service.LangText.of("项目文件总大小超过" + limit + "限制",
                "Project file storage exceeds the " + limit + " limit");
    }

    private static String formatSize(long bytes) {
        long gb = 1024L * 1024 * 1024;
        long mb = 1024L * 1024;
        if (bytes >= gb && bytes % gb == 0) return (bytes / gb) + "GB";
        if (bytes >= mb && bytes % mb == 0) return (bytes / mb) + "MB";
        return bytes + "B";
    }

    /**
     * 配置路径 → 绝对路径的唯一实现（此前被 LocalFileStorageService /
     * ProjectRepoService / ProjectRagService 各复制一份）。
     * 相对路径基于 user.dir 解析；dev 态 user.dir 是 backend 目录时上提一级到仓库根。
     */
    public static Path resolveConfiguredPath(String configured) {
        Path p = Paths.get(configured);
        if (p.isAbsolute()) {
            return p.normalize();
        }
        String userDir = System.getProperty("user.dir");
        Path base = Paths.get(userDir);
        if (userDir.endsWith("backend")) {
            base = base.getParent();
        }
        return base.resolve(configured).normalize();
    }

    /** 全局存储根（data 根）。全局命名空间与托管项目都在它下面。 */
    public Path globalRoot() {
        return globalRoot;
    }

    /** 配置文件里的默认存储根（未自选存储位置时与 {@link #globalRoot()} 相同）。 */
    public Path configuredRoot() {
        return configuredRoot;
    }

    /**
     * 切换全局存储根。**只由 {@code StorageLocationService} 在迁移成功后调用**——
     * 它负责把数据先复制到位并校验，这里只做指针切换。
     *
     * 之所以能安全地热切：数据库里存的是逻辑路径（{@code projects/{id}/...}），
     * 物理位置全部经本类解析；git 仓库的 gitDir/workTree 也每次现算
     * （见 ProjectRepoService），没有任何绝对路径被持久化。
     */
    public void relocate(Path newRoot) {
        if (newRoot == null) throw new StorageException("存储位置不能为空");
        this.globalRoot = newRoot.toAbsolutePath().normalize();
    }

    /** 新建文档模板路径。 */
    public Path templateDoc() {
        return templateDoc;
    }

    /** 项目物理根目录：localRoot 非空取之，否则 {globalRoot}/projects/{id}。 */
    public Path projectRoot(long projectId) {
        return localRoot(projectId)
                .orElseGet(() -> globalRoot.resolve("projects").resolve(String.valueOf(projectId)));
    }

    /** 项目是否为 IDE 化本地文件夹项目（localRoot 非空）。 */
    public boolean hasLocalRoot(long projectId) {
        return localRoot(projectId).isPresent();
    }

    /**
     * Version locks must not permanently classify an unresolved local project as managed.
     * Unlike ordinary file resolution, lookup failures and absent rows remain failures here;
     * computeIfAbsent callers can retry without retaining an incorrectly isolated lock.
     */
    public boolean hasLocalRootForVersionLock(long projectId) {
        Optional<Path> cached = localRootCache.get(projectId);
        if (cached != null) return cached.isPresent();
        // Explicit no-database test mode, also used by localRoot(). Production injects the repository.
        if (projectRepository == null) return false;
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> new StorageException("无法确定版本锁所属项目: " + projectId));
        Optional<Path> root = Optional.ofNullable(project.getLocalRoot())
                .filter(StringUtils::hasText).map(value -> Paths.get(value).normalize());
        localRootCache.put(projectId, root);
        return root.isPresent();
    }

    public boolean isLooseFileWorkspace(long projectId) {
        return projectRepository != null && projectRepository.findById(projectId)
                .map(Project::isLooseFileWorkspace).orElse(false);
    }

    /** Only a registered exact key can reach a loose file. Sibling paths grant no access. */
    public boolean isExternalFileKey(String storageKey) {
        if (storageKey == null) return false;
        Matcher matcher = PROJECT_KEY.matcher(storageKey.replace('\\', '/'));
        return matcher.matches() && matcher.group(2) != null
                && matcher.group(2).startsWith("loose/")
                && isLooseFileWorkspace(Long.parseLong(matcher.group(1)));
    }

    /** The stable file UID survives both display-name changes and external-path reconciliation. */
    public void retainExternalOriginal(String storageKey, Path source) throws java.io.IOException {
        if (!isExternalFileKey(storageKey) || projectFileRepository == null)
            throw new java.io.IOException("ORIGINAL_FILE_UNAVAILABLE");
        long projectId = Long.parseLong(storageKey.split("/", 3)[1]);
        var files = projectFileRepository.findByProjectIdAndFilePathAndIsDeletedFalse(projectId, storageKey);
        if (files.size() != 1 || !StringUtils.hasText(files.get(0).getUid()))
            throw new java.io.IOException("ORIGINAL_FILE_UNAVAILABLE");
        RetainedOriginalStore.forProject(globalRoot(), projectId).retain(files.get(0).getUid(), source);
    }

    /** localRoot 变更（重新定位/新建）后必须调用，否则解析继续走旧缓存。 */
    public void invalidate(long projectId) {
        localRootCache.remove(projectId);
    }

    /** 案卷已删（dev-board#3020）：此后 {@code projects/<编号>/} 下不再接受写入，目录不会被重新建出来。编号不会重用。 */
    public void markDeleted(long projectId) {
        deletedProjects.add(projectId);
        localRootCache.remove(projectId);
    }

    public boolean isDeleted(long projectId) {
        return deletedProjects.contains(projectId);
    }

    /** 这个存储键属于已删除的案卷。 */
    boolean belongsToDeletedProject(String storageKey) {
        Matcher m = PROJECT_KEY.matcher(storageKey.replace('\\', '/'));
        return m.matches() && isDeleted(Long.parseLong(m.group(1)));
    }

    /**
     * 逻辑路径 → 物理路径。含越界围栏：normalize 后必须仍落在对应根内，
     * 防 "../" 逃出（项目命名空间的根是 projectRoot，全局命名空间的根是 globalRoot）。
     */
    public Path resolve(String storageKey) {
        if (storageKey == null || storageKey.isBlank()) {
            throw new StorageException("非法文件路径（空）");
        }
        String normalized = storageKey.replace('\\', '/');
        Matcher m = PROJECT_KEY.matcher(normalized);
        if (isExternalFileKey(normalized)) {
            if (projectFileRepository == null) throw new StorageException("本机文件映射不可用");
            long projectId = Long.parseLong(normalized.split("/", 3)[1]);
            var files = projectFileRepository.findByProjectIdAndFilePathAndIsDeletedFalse(projectId, normalized);
            var file = files.stream().filter(f -> StringUtils.hasText(f.getExternalPath())).findFirst()
                    .orElseThrow(() -> new StorageException("未登记的本机文件路径"));
            Path external = Paths.get(file.getExternalPath());
            if (!external.isAbsolute()) {
                throw new StorageException("本机文件位置已变化，请重新打开文件");
            }
            try {
                // Check all path components, including a parent directory replaced by a symlink.
                if (java.nio.file.Files.exists(external, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        && !external.toRealPath().equals(external)) {
                    throw new StorageException("本机文件位置已变化，请重新打开文件");
                }
            } catch (java.io.IOException e) {
                throw new StorageException("无法读取原文件，请重新打开文件", e);
            }
            return external;
        }
        Path base;
        String remainder;
        if (m.matches()) {
            base = projectRoot(Long.parseLong(m.group(1))).normalize();
            remainder = m.group(2) == null ? "" : m.group(2);
        } else {
            base = globalRoot;
            remainder = normalized;
        }
        Path resolved = remainder.isEmpty() ? base : base.resolve(remainder).normalize();
        if (!resolved.startsWith(base)) {
            throw new StorageException("非法文件路径（越出存储根）: " + storageKey);
        }
        return resolved;
    }

    private Optional<Path> localRoot(long projectId) {
        if (isDeleted(projectId)) return Optional.empty();
        Optional<Path> cached = localRootCache.get(projectId);
        if (cached != null) {
            return cached;
        }
        if (projectRepository == null) {
            // 测试态：无仓库注入，一律按托管项目处理
            return Optional.empty();
        }
        Optional<Project> row;
        try {
            row = projectRepository.findById(projectId);
        } catch (Exception e) {
            // 解析失败不阻断文件操作，按托管路径兜底（且不缓存，下次重查）
            return Optional.empty();
        }
        if (row.isEmpty()) {
            // 项目行不存在（并发创建窗口/已删除）：不缓存，避免建好后仍走空缓存
            return Optional.empty();
        }
        Optional<Path> result = row.map(Project::getLocalRoot)
                .filter(StringUtils::hasText)
                .map(s -> Paths.get(s).normalize());
        localRootCache.put(projectId, result);
        return result;
    }
}
