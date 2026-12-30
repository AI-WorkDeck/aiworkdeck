// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import com.checkba.service.LocalIdentityService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.version.objects.LocalVersionObjectStore;
import com.checkba.version.objects.VersionObjectFilters;
import com.checkba.version.objects.VersionObjectPointer;
import com.checkba.version.objects.VersionObjectRepository;
import com.checkba.version.merge.Decision;
import com.checkba.version.merge.MergeRecord;
import org.eclipse.jgit.api.CreateBranchCommand;
import org.eclipse.jgit.api.DiffCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.MergeCommand;
import org.eclipse.jgit.api.MergeResult;
import org.eclipse.jgit.api.ResetCommand;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.RepositoryState;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevFlag;
import org.eclipse.jgit.revwalk.RevObject;
import org.eclipse.jgit.revwalk.RevSort;
import org.eclipse.jgit.revwalk.RevTag;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.treewalk.AbstractTreeIterator;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;
import org.eclipse.jgit.treewalk.EmptyTreeIterator;
import org.eclipse.jgit.treewalk.FileTreeIterator;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.treewalk.filter.PathFilter;
import org.eclipse.jgit.treewalk.filter.PathFilterGroup;
import org.eclipse.jgit.treewalk.filter.TreeFilter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.DataOutputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 每项目一个 Git 仓库的薄封装。只认识 Git 概念，不认识「工作段」——
 * 业务语义在 WorkSessionService。
 *
 * 仓库目录与工作区分离：
 *   gitDir   = {globalRoot}/repos/project-{id}.git（恒在全局 data 根下）
 *   workTree = ProjectStorageResolver.projectRoot(id)（托管项目 = {globalRoot}/projects/{id}；
 *              IDE 化本地文件夹项目 = 用户自选的 localRoot）
 * 这样 .git 不会出现在项目文件夹下被 RAG 扫描、压缩包导出、搜索误伤，
 * 用户自己的文件夹里也永远不会多出我们的 .git。
 */
@Service
public class ProjectRepoService {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.account.AccountNames accountNames;

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(ProjectRepoService.class);

    static {
        JGitFastEnvironment.install();
    }

    /** Only comparison/parsing is memory-bounded; complete downloads and restores use streams. */
    private static final long MAX_BLOB_SIZE_BYTES = 50L * 1024 * 1024;

    /** Small documents stay in Git. Larger files and all audio/video use local immutable objects. */
    @Value("${version.max-tracked-file-size-bytes:52428800}")
    private long maxTrackedFileSizeBytes = DEFAULT_MAX_TRACKED_FILE_SIZE_BYTES;

    static final long DEFAULT_MAX_TRACKED_FILE_SIZE_BYTES = 50L * 1024 * 1024;

    /** 仅供测试覆盖体积阈值（包内可见）。生产路径永远走 Spring 注入/上面的默认值。 */
    void setMaxTrackedFileSizeBytesForTest(long bytes) {
        this.maxTrackedFileSizeBytes = bytes;
    }

    private final ProjectStorageResolver storageResolver;
    private final LocalVersionObjectStore objectStore;
    private DiskUsage diskUsage = DiskUsage.SYSTEM;
    private ICloudFileMaterializer iCloudFileMaterializer = new ICloudFileMaterializer();
    public static final String OBJECT_FORMAT_TRAILER = "X-AWD-Object-Format: 1";

    void setICloudFileMaterializerForTest(ICloudFileMaterializer materializer) {
        this.iCloudFileMaterializer = materializer;
    }

    public LocalVersionObjectStore objects() { return objectStore; }

    /**
     * 逐段溯源的预算钩子（spec 2026-09-14 §4.7）。{@code ObjectProvider} 而不是直接注入：
     * {@code ProvenanceService} 反过来依赖本类，直接注入就成了构造期的循环依赖；
     * 用惰性取用把这个环拆开，本类照旧只依赖 {@code ProjectStorageResolver} 一个东西。
     * 取不到（手工 new 的测试）时预算整条静默跳过——溯源算不算得出来，与提交成不成功无关。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.checkba.version.merge.ProvenanceService>
            provenanceServiceProvider;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.checkba.service.mobile.MobileRelayClientService>
            versionBackupProvider;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<WorkSessionService> workSessionProvider;

    /** 版本库归属校验（dev-board#2204）。手工 new 的测试没有它，整条校验跳过。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RepoIdentityGuard identityGuard;

    void setIdentityGuardForTest(RepoIdentityGuard guard) {
        this.identityGuard = guard;
    }

    /** Refuses (user-facing, nothing written) a repository that belongs to another project. */
    void verifyOwnership(long projectId) {
        verifyIdentity(projectId);
    }

    /** What is on disk, read-only, with the reason for {@link RepoState.Kind#INCOMPLETE_UNSAFE}. */
    RepoState inspectRepository(long projectId) {
        return RepoState.inspect(gitDir(projectId), MAIN_BRANCH);
    }

    private void verifyIdentity(long projectId) {
        if (identityGuard != null) identityGuard.verify(projectId, gitDir(projectId), workTree(projectId));
    }

    /** 版本库目录是不是本项目的（dev-board#2204）。删仓库、删项目之前问；别人的历史一律不删。 */
    public boolean ownsRepository(long projectId) {
        return identityGuard == null || identityGuard.owns(projectId, gitDir(projectId), workTree(projectId));
    }

    private void stampIdentity(long projectId) {
        if (identityGuard != null) identityGuard.stamp(projectId, gitDir(projectId));
    }

    public ProjectRepoService(ProjectStorageResolver storageResolver) {
        this.storageResolver = storageResolver;
        this.objectStore = new LocalVersionObjectStore(storageResolver);
    }

    public Path gitDir(long projectId) {
        return storageResolver.globalRoot().resolve("repos").resolve("project-" + projectId + ".git");
    }

    public Path workTree(long projectId) {
        return storageResolver.projectRoot(projectId);
    }

    boolean hasLocalRoot(long projectId) {
        return storageResolver.hasLocalRootForVersionLock(projectId);
    }

    public void requireVersionRecordingSupported(long projectId) {
        if (storageResolver.isLooseFileWorkspace(projectId)) throw VersionException.userFacing(
                com.checkba.service.LangText.of("独立文件不启用项目版本记录，请先打开项目文件夹",
                        "Open a project folder to use version history"));
    }

    /**
     * Version recording is on: the main branch exists (dev-board#2536). A repository directory alone is not
     * enough — an interrupted first init leaves {@code objects/} and no branch, and treating that as "on" made
     * every later attempt return early, so recording silently never started. See {@link RepoState}.
     */
    public boolean isInitialized(long projectId) {
        return RepoState.hasBranch(gitDir(projectId), MAIN_BRANCH);
    }

    /**
     * A repository directory is there, with or without a branch. Only the git transport and the object
     * channel use this: the team server's repository that waits for the first push has no branch yet.
     */
    public boolean repositoryExists(long projectId) {
        return Files.isDirectory(gitDir(projectId).resolve("objects"));
    }

    /** What is on disk, read-only (dev-board#2536). */
    public RepoState.Kind repoState(long projectId) {
        return RepoState.inspect(gitDir(projectId), MAIN_BRANCH).kind();
    }

    private final Set<String> reportedIncomplete = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * A repository without the main branch that holds something (refs, commits, a stash, staged files,
     * unreadable files): left exactly as it is. Logged once per project and reason in this process.
     */
    VersionException incompleteRepository(long projectId, RepoState state) {
        if (reportedIncomplete.add(projectId + ":" + state.reason())) {
            log.warn("版本库未完成初始化且里面已有内容，不动它（dev-board#2536）: project={}, gitDir={}, found={}",
                    projectId, gitDir(projectId), state.reason());
        }
        return VersionException.userFacing(com.checkba.service.LangText.of(
                "版本记录尚未完整初始化，当前文件仍保留；请联系支持人员修复后再提交",
                "Version history was not initialized completely. Your files are preserved; contact support before submitting"));
    }

    /** Throws (logged once) when the repository has no main branch but holds something we must not touch. */
    void requireCompletable(long projectId) {
        RepoState state = RepoState.inspect(gitDir(projectId), MAIN_BRANCH);
        if (state.kind() == RepoState.Kind.INCOMPLETE_UNSAFE) throw incompleteRepository(projectId, state);
    }

    /**
     * 版本历史在磁盘上占了多少（Git 与本地版本对象目录求和）。
     * 只给 /status 展示用——律师要能看见"留底占了多少地方"才敢放心让它默认开着。
     * 只统计目录项，不读取或压缩文件内容。
     */
    public long repoSizeBytes(long projectId) {
        long total = 0;
        Path dir = gitDir(projectId);
        try {
            if (Files.isDirectory(dir)) {
                try (var walk = Files.walk(dir)) {
                    for (Path file : walk.filter(p -> Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)).toList()) {
                        total = Math.addExact(total, Files.size(file));
                    }
                }
            }
            return Math.addExact(total, billableObjectBytes(projectId));
        } catch (IOException e) {
            log.warn("统计版本记录占用失败: project={}", projectId, e);
            return total;
        }
    }

    /**
     * What this project's history takes on this disk: the repository and the stored large files (dev-board#2792).
     * Unlike {@link #repoSizeBytes} it counts the space given to the files, not their length, subtracts nothing,
     * and reports an error instead of a number that is too small.
     */
    public long diskUsageBytes(long projectId) throws IOException {
        // Only sha256/: the old copies that "free up space" keeps for a moment are not versions.
        // Without this an unplugged disk would look like "no history".
        Files.readAttributes(storageResolver.globalRoot(), java.nio.file.attribute.BasicFileAttributes.class);
        return Math.addExact(diskUsage.bytes(gitDir(projectId)), diskUsage.bytes(objectStore.objectsRoot(projectId)));
    }

    /** True where the system cannot tell the space given to files, so {@link #diskUsageBytes} is an estimate. */
    public boolean diskUsageIsEstimate() { return diskUsage.approximate(); }

    void setDiskUsageForTest(DiskUsage diskUsage) { this.diskUsage = diskUsage; }

    /**
     * 删掉整个版本库目录（关闭版本记录用，dev-board#438）。
     *
     * <p><b>只动 gitDir 与本项目版本对象目录，绝不碰工作区</b>——工作区里是律师自己的文件，关闭版本记录
     * 不该改动其中任何一个字节（也包括不做"切回主线"这类还原：律师此刻磁盘上看到的
     * 就是他要留下的那一份）。这是本方法与「历史永不重写」那条铁律唯一的例外口子：
     * 律师显式要求把留底整个删掉，删的是整座仓库，不是改写其中某段历史。
     */
    public void deleteRepository(long projectId) {
        Path dir = gitDir(projectId);
        if (!ownsRepository(projectId)) throw RepoIdentityGuard.foreignRepository(dir);
        if (identityGuard != null) identityGuard.forget(dir);
        if (!Files.isDirectory(dir)) {
            try { objectStore.deleteProject(projectId); }
            catch (IOException e) { throw new VersionException("删除版本对象失败", e); }
            return;
        }
        try (java.util.stream.Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    log.warn("删除版本库文件失败: {}", p, e);
                }
            });
        } catch (IOException e) {
            throw new VersionException("删除版本库失败: project=" + projectId, e);
        }
        if (Files.exists(dir)) {
            throw new VersionException("删除版本库失败（目录仍在）: project=" + projectId);
        }
        try { objectStore.deleteProject(projectId); }
        catch (IOException e) { throw new VersionException("删除版本对象失败", e); }
        log.info("版本记录已关闭，历史已删除: project={}", projectId);
    }

    public Repository open(long projectId) {
        verifyIdentity(projectId);
        ensureExcludes(projectId);
        try {
            finishStagedIndex(projectId);   // a crash between the first commit and placing its index (dev-board#2536)
        } catch (Exception e) {
            log.warn("补上初始版本的暂存区失败: project={}", projectId, e);
        }
        try {
            Repository repo = new VersionObjectRepository(new FileRepositoryBuilder()
                    .setGitDir(gitDir(projectId).toFile())
                    .setWorkTree(workTree(projectId).toFile())
                    .setMustExist(true).setup());
            VersionObjectFilters.install(repo, objectStore, projectId, maxTrackedFileSizeBytes);
            return repo;
        } catch (IOException e) {
            throw new VersionException("打开版本记录失败: project=" + projectId, e);
        }
    }

    /** Office（Word/WPS）打开文档时落在同目录的锁文件，绝不该进版本历史（dev-board#463）。 */
    private static final String EXCLUDE_RULE_OFFICE_LOCK = "~$*";
    private static final String EXCLUDE_RULE_NESTED_METADATA = "/*/**/.awd/";
    /** 重型依赖与虚拟环境目录，与 LocalProjectService.isIgnoredDirectoryName 对齐（dev-board#1427）。 */
    private static final List<String> DEFAULT_EXCLUDE_RULES = List.of(
            EXCLUDE_RULE_OFFICE_LOCK,
            EXCLUDE_RULE_NESTED_METADATA,
            // Half-written comparison and archive files of ProjectFileService, left behind by a crash (dev-board#2792).
            "/.awd/*.tmp",
            // Editable PPTX export staging files written next to the target before atomic move (dev-board#2706).
            ".pptx-export-*",
            ".mobile-moves/", // Recoverable mobile-move originals are not version content.
            // The desktop shell's link to the installed backend (D21, desktop/main/services/backend-link.js).
            // Java on Windows walks a junction as a plain directory, so a project rooted at or above the
            // data dir would otherwise version ~130 MB of the app's jars.
            ".awd-backend/",
            "node_modules/",
            "bower_components/",
            "__pycache__/",
            "site-packages/",
            "venv/",
            "virtualenv/",
            ".venv/",
            "Pods/"
    );

    /**
     * 幂等地把排除规则写进 {@code $GIT_DIR/info/exclude}（dev-board#463 / dev-board#1427）。
     *
     * <p>写在 gitDir 而不是工作区的 .gitignore：gitDir 恒在
     * {@code {globalRoot}/repos/project-{id}.git}，律师自己的文件夹里不会多出一个
     * 他没写过的文件，而且与他自带的 .gitignore 叠加生效、互不覆盖
     * （JGitAddBehaviorProbeTest.probeInfoExcludeInsteadOfWritingGitignoreIntoUserFolder
     * 已经把这条 JGit 行为钉死）。
     *
     * <p>落点选在 {@link #open} 与 {@link #init} 两处：建仓有三条入口
     * （{@link #init}/{@link #initEmptyForReceive}/{@link #cloneFromRemote}），
     * prepare-remote 还会删掉整个 gitDir 重建，而一切读写又都汇进 {@code open}，
     * 只有它能覆盖已经存在的老仓库与另外两条建仓路径。init 里额外调一次是因为
     * 它自己不走 open，规则必须早于那笔 {@code add(".")}。
     *
     * <p>同时排除任意层级子文件夹的 .awd 及重型依赖目录，保留当前根的清单。只追加缺失规则，不动已有行；
     * 写失败只记日志——版本记录是保险，
     * 不能因为一条排除规则写不下去就让开仓/提交整个失败。
     */
    private void ensureExcludes(long projectId) {
        Path gitDir = gitDir(projectId);
        if (!Files.isDirectory(gitDir)) return; // 仓库还不存在，交给调用方原本的错误路径
        Path exclude = gitDir.resolve("info").resolve("exclude");
        try {
            String current = Files.exists(exclude) ? Files.readString(exclude) : "";
            Set<String> existingLines = current.lines()
                    .map(String::trim)
                    .collect(java.util.stream.Collectors.toSet());
            StringBuilder missing = new StringBuilder();
            for (String rule : DEFAULT_EXCLUDE_RULES) {
                if (!existingLines.contains(rule)) {
                    missing.append(rule).append("\n");
                }
            }
            if (missing.isEmpty()) return;
            Files.createDirectories(exclude.getParent());
            String sep = current.isEmpty() || current.endsWith("\n") ? "" : "\n";
            Files.writeString(exclude, sep + missing,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.warn("写入版本库排除规则失败: project={} ({})", projectId, e.getMessage());
        }
    }

    /**
     * 建仓库并落一笔「初始版本」。初始化中断留下的空仓（{@link RepoState.Kind#INCOMPLETE_EMPTY}）在原处续建，不删不重建；
     * 里面已有任何东西的（引用、提交、stash、暂存区）一律不动并记日志；团队服务器上等待首推的空仓
     * （{@link RepoState.Kind#AWAITING_FIRST_PUSH}）绝不给它落提交（dev-board#2536）。
     *
     * <p>Every write before the first commit goes through an exact name we own ({@link RepoState#OUR_LEFTOVERS}):
     * config and HEAD are written to {@code *.awd-repair} and moved into place, and the first commit is staged into
     * {@code index.awd-repair}. The real {@code index} is only written once the main branch exists, so a failure never
     * leaves an index someone else could mistake for staged work, and nothing that is not ours is ever deleted.
     */
    public void init(long projectId, String authorName, String authorEmail) {
        requireVersionRecordingSupported(projectId);
        RepoState state = RepoState.inspect(gitDir(projectId), MAIN_BRANCH);
        switch (state.kind()) {
            case READY -> {
                // Opening verifies the identity: another project's history is refused, not silently "already on".
                try (Repository ignored = open(projectId)) { return; }
            }
            case INCOMPLETE_UNSAFE -> throw incompleteRepository(projectId, state);
            case AWAITING_FIRST_PUSH -> throw awaitingFirstPush(projectId);
            case INCOMPLETE_EMPTY -> verifyIdentity(projectId);   // another project's empty repository: refused, untouched
            case ABSENT -> { }
        }
        final long initStartNs = System.nanoTime();
        try {
            Files.createDirectories(workTree(projectId));
            completeEmptyLayout(projectId, true, false);
        } catch (IOException e) {
            throw new VersionException("开启版本记录失败: project=" + projectId, e);
        }
        final long layoutMs = (System.nanoTime() - initStartNs) / 1_000_000L;
        if (state.kind() == RepoState.Kind.INCOMPLETE_EMPTY) {
            log.info("续建中断的版本库（dev-board#2536）: project={}", projectId);
        }
        Path staging = gitDir(projectId).resolve(RepoState.REPAIR_INDEX);
        final long openStartNs = System.nanoTime();
        long openRepoMs = 0L, stageMs = 0L, commitMs = 0L;
        try (Repository repo = new VersionObjectRepository(new FileRepositoryBuilder()
                .setGitDir(gitDir(projectId).toFile())
                .setIndexFile(staging.toFile())
                .setInitialBranch(MAIN_BRANCH)
                .setWorkTree(workTree(projectId).toFile()).setup())) {
            openRepoMs = (System.nanoTime() - openStartNs) / 1_000_000L;
            ensureExcludes(projectId);
            VersionObjectFilters.install(repo, objectStore, projectId, maxTrackedFileSizeBytes);
            try (Git git = new Git(repo)) {
                final long stageStartNs = System.nanoTime();
                stageAll(git);
                stageMs = (System.nanoTime() - stageStartNs) / 1_000_000L;
                afterStagingForTest.run();
                final long commitStartNs = System.nanoTime();
                git.commit()
                   .setMessage(com.checkba.service.LangText.of("初始版本", "Initial version") + "\n\nX-AWD-Kind: session\n" + OBJECT_FORMAT_TRAILER)
                   .setAuthor(authorName, authorEmail)
                   .setCommitter(authorName, authorEmail)
                   .setAllowEmpty(true)
                   .call();
                commitMs = (System.nanoTime() - commitStartNs) / 1_000_000L;
            }
        } catch (Exception e) {
            discardOwnStaging(projectId);
            throw new VersionException("开启版本记录失败: project=" + projectId, e);
        }
        final long publishStartNs = System.nanoTime();
        publishStagedIndex(projectId);
        final long publishMs = (System.nanoTime() - publishStartNs) / 1_000_000L;
        final long totalMs = (System.nanoTime() - initStartNs) / 1_000_000L;
        if (totalMs >= 500L) {
            log.info("版本记录已开启: project={}, layoutMs={}, openRepoMs={}, stageMs={}, commitMs={}, publishMs={}, totalMs={}",
                    projectId, layoutMs, openRepoMs, stageMs, commitMs, publishMs, totalMs);
        } else {
            log.info("版本记录已开启: project={}", projectId);
        }
    }

    /** Test seam: runs between staging and the first commit in {@link #init}. */
    private Runnable afterStagingForTest = () -> { };

    void setAfterStagingForTest(Runnable hook) {
        this.afterStagingForTest = hook == null ? () -> { } : hook;
    }

    private VersionException awaitingFirstPush(long projectId) {
        log.info("等待首推的空仓不落提交（dev-board#2536）: project={}", projectId);
        return VersionException.userFacing(com.checkba.service.LangText.of(
                "这个项目正在等待团队案件库的第一次上传，暂时不能保存版本",
                "This project is waiting for its first upload to the Team Case Library; versions cannot be saved yet"));
    }

    /**
     * init failed before the main branch was written. Only our own staging file is removed, and only when no
     * staging lock is held (another init may be staging into it). The real index is never touched.
     */
    private void discardOwnStaging(long projectId) {
        Path git = gitDir(projectId);
        try {
            if (Files.exists(git.resolve(RepoState.REPAIR_INDEX_LOCK), LinkOption.NOFOLLOW_LINKS)) return;
            Files.deleteIfExists(git.resolve(RepoState.REPAIR_INDEX));
        } catch (Exception e) {
            log.warn("初始化失败后清理暂存失败: project={}", projectId, e);
        }
    }

    /**
     * After the first commit: the staging index becomes the real index. A real index that already holds entries is
     * not ours and is kept (our staging is dropped; the next save re-stages). A crash between the commit and this
     * move is finished by {@link #finishStagedIndex} on the next open.
     */
    private void publishStagedIndex(long projectId) {
        try {
            finishStagedIndex(projectId);
        } catch (Exception e) {
            log.warn("初始版本的暂存区没能就位，下次打开时补上: project={}", projectId, e);
        }
    }

    private void finishStagedIndex(long projectId) throws IOException {
        Path git = gitDir(projectId);
        Path staging = git.resolve(RepoState.REPAIR_INDEX);
        if (!Files.isRegularFile(staging, LinkOption.NOFOLLOW_LINKS) || !RepoState.hasBranch(git, MAIN_BRANCH)) return;
        // Someone else is writing the index, or our staging is still being written: not now.
        if (Files.exists(git.resolve("index.lock"), LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.exists(git.resolve(RepoState.REPAIR_INDEX_LOCK), LinkOption.NOFOLLOW_LINKS)) return;
        try {
            if (Files.size(staging) == 0) {   // an empty leftover is only ever deleted, never placed
                Files.deleteIfExists(staging);
                return;
            }
            if (!RepoState.isIndex(staging)) {
                log.warn("版本库里的 {} 读不出来，不动它（dev-board#2536）: project={}", RepoState.REPAIR_INDEX, projectId);
                return;
            }
            Path index = git.resolve("index");
            if (Files.exists(index, LinkOption.NOFOLLOW_LINKS)) {
                int entries;
                try {
                    entries = org.eclipse.jgit.dircache.DirCache.read(index.toFile(), org.eclipse.jgit.util.FS.DETECTED).getEntryCount();
                } catch (Exception e) {
                    entries = -1;
                }
                if (entries != 0) {
                    log.warn("版本库已有暂存区，不覆盖（dev-board#2536）: project={}", projectId);
                    Files.deleteIfExists(staging);
                    return;
                }
            }
            Files.move(staging, index, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.NoSuchFileException alreadyPlaced) {
            // init() and a reader's open() raced; the other one placed it.
        }
    }

    /**
     * Lay out, in place, a repository that holds nothing but an empty layout (dev-board#2536): the directories, the
     * core config keys create() would write (only those still unset; anything else in the config stays), this
     * project's identity stamp, and HEAD pointing at the main branch when HEAD is missing. Config and HEAD are written
     * to {@link RepoState#REPAIR_CONFIG} / {@link RepoState#REPAIR_HEAD} and moved into place, so a crash leaves only
     * names the next repair recognises. The caller has checked the state under the project's repository lock; our own
     * leftovers it saw are removed first (they hold nothing the project folder does not).
     */
    private void completeEmptyLayout(long projectId, boolean bare, boolean awaitingFirstPush) throws IOException {
        Path git = gitDir(projectId);
        for (String dir : List.of("objects/pack", "objects/info", "refs/heads", "refs/tags")) {
            Files.createDirectories(git.resolve(dir));
        }
        for (String leftover : RepoState.OUR_LEFTOVERS) {
            Path file = git.resolve(leftover);
            // A young staging lock may belong to a repair running right now (another process): leave it.
            if (leftover.equals(RepoState.REPAIR_INDEX_LOCK) && Files.exists(file, LinkOption.NOFOLLOW_LINKS)
                    && Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toInstant()
                            .isAfter(Instant.now().minus(RepoState.STALE_LOCK_AGE))) continue;
            Files.deleteIfExists(file);
        }
        var config = new org.eclipse.jgit.storage.file.FileBasedConfig(git.resolve("config").toFile(), org.eclipse.jgit.util.FS.DETECTED);
        try {
            config.load();
        } catch (org.eclipse.jgit.errors.ConfigInvalidException e) {
            throw new IOException("corrupted config", e);
        }
        setIfUnset(config, "repositoryformatversion", "0");
        setIfUnset(config, "filemode", String.valueOf(org.eclipse.jgit.util.FS.DETECTED.supportsExecute()));
        setIfUnset(config, "bare", String.valueOf(bare));
        setIfUnset(config, "logallrefupdates", String.valueOf(!bare));
        if (org.eclipse.jgit.util.SystemReader.getInstance().isMacOS()) setIfUnset(config, "precomposeunicode", "true");
        if (awaitingFirstPush) config.setBoolean(RepoIdentityGuard.SECTION, null, RepoState.KEY_AWAITING_FIRST_PUSH, true);
        // Rewrite the config only when something other than the stamp time would change: a retry after a failure past
        // this step must see the same repository, or the retry bound would reset every time (dev-board#2536).
        boolean stampNeeded = identityGuard != null && !identityGuard.stampMatches(projectId, config);
        boolean stamped = stampNeeded && identityGuard.applyStamp(projectId, config);
        String text = config.toText();
        boolean exists = Files.isRegularFile(git.resolve("config"), LinkOption.NOFOLLOW_LINKS);
        if (!exists || !text.equals(Files.readString(git.resolve("config"), StandardCharsets.UTF_8))) {
            replaceThrough(git, RepoState.REPAIR_CONFIG, "config", text);
        }
        if (identityGuard != null && (stamped || !stampNeeded)) identityGuard.markVerified(projectId, git);
        if (!Files.exists(git.resolve(Constants.HEAD), LinkOption.NOFOLLOW_LINKS)) {
            replaceThrough(git, RepoState.REPAIR_HEAD, Constants.HEAD, "ref: " + Constants.R_HEADS + MAIN_BRANCH + "\n");
        }
    }

    /** Write {@code text} to the exact name {@code via} and move it over {@code target}. */
    private static void replaceThrough(Path git, String via, String target, String text) throws IOException {
        replaceThrough(git, via, target, text, (channel, bytes) -> {
            while (bytes.hasRemaining()) channel.write(bytes);
        }, Files::deleteIfExists);
    }

    interface RepairWrite { void write(FileChannel channel, ByteBuffer bytes) throws IOException; }
    interface RepairDelete { void delete(Path path) throws IOException; }

    /** Test seam: the write and the cleanup delete are injectable (e.g. a full disk). */
    static void replaceThrough(Path git, String via, String target, String text,
                               RepairWrite write, RepairDelete delete) throws IOException {
        Path tmp = git.resolve(via);
        boolean created = false;
        try {
            try (var channel = FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                created = true;
                write.write(channel, ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)));
                channel.force(true);
            }
        } catch (IOException e) {
            if (!created) throw e;   // not ours (e.g. it already existed): leave it
            // e.g. a full disk: do not strand a truncated file of ours. The channel is closed by now: Windows
            // refuses to delete an open file, and that refusal would hide the original error.
            try {
                delete.delete(tmp);
            } catch (IOException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
        Files.move(tmp, git.resolve(target), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private static boolean setIfUnset(org.eclipse.jgit.lib.Config config, String key, String value) {
        if (config.getString("core", null, key) != null) return false;
        config.setString("core", null, key, value);
        return true;
    }

    /**
     * Synchronous core handoff primitive. The caller holds the project repository lock and has
     * already checked identity, policy and the journal. Only the Git index receives before-images;
     * working files remain untouched. An existing HEAD is never changed by this operation.
     */
    public String initWithCoreBaseline(long projectId, String authorName, String authorEmail,
                                       String batchId, Map<String, Path> beforeImages) {
        return initWithCoreBaseline(projectId, authorName, authorEmail, batchId, beforeImages, () -> {});
    }

    public String initWithCoreBaseline(long projectId, String authorName, String authorEmail,
                                       String batchId, Map<String, Path> beforeImages, Runnable beforeStaging) {
        requireVersionRecordingSupported(projectId);
        Path git = gitDir(projectId);
        Path marker = git.resolveSibling(git.getFileName() + ".core-baseline.pending");
        try {
            requireNoSymlinks(git);
            if (Files.exists(git, LinkOption.NOFOLLOW_LINKS)) {
                verifyIdentity(projectId);
                try (Repository repo = coreBaselineRepository(projectId)) {
                    ObjectId head = repo.resolve(Constants.HEAD);
                    if (head != null) {
                        try (var walk = new RevWalk(repo)) { walk.parseCommit(head); }
                        return head.name();
                    }
                    if (!repo.getRefDatabase().getRefsByPrefix(Constants.R_REFS).isEmpty())
                        throw new IOException("An unborn repository with existing refs cannot be initialized");
                }
            }
            if (batchId == null || !batchId.matches("[A-Za-z0-9_-]{1,128}") || beforeImages == null || beforeImages.isEmpty())
                throw new IOException("Invalid core baseline batch");
            Path work = workTree(projectId).toAbsolutePath().normalize();
            if (git.startsWith(work) || work.startsWith(git))
                throw new IOException("Core baseline metadata must be outside the working tree");
            var images = new TreeMap<String, Path>();
            var fingerprints = new TreeMap<String, LocalVersionObjectStore.ObjectRef>();
            for (var image : beforeImages.entrySet()) {
                String relative = image.getKey();
                if (relative == null || relative.isBlank() || Path.of(relative).isAbsolute() || relative.startsWith("/") || relative.indexOf('\\') >= 0
                        || relative.indexOf('\0') >= 0)
                    throw new IOException("Invalid core baseline path");
                for (String part : relative.split("/", -1)) {
                    if (part.isEmpty() || part.equals(".") || part.equals("..") || part.equalsIgnoreCase(".git"))
                        throw new IOException("Invalid core baseline path");
                }
                requireRegularSnapshot(image.getValue());
                requireRegularSnapshot(workTree(projectId).resolve(relative));
                try (InputStream input = Files.newInputStream(image.getValue(), LinkOption.NOFOLLOW_LINKS)) {
                    fingerprints.put(relative, LocalVersionObjectStore.fingerprint(input));
                }
                images.put(relative, image.getValue());
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var out = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
                out.writeLong(projectId);
                for (var image : fingerprints.entrySet()) {
                    byte[] path = image.getKey().getBytes(StandardCharsets.UTF_8);
                    out.writeInt(path.length); out.write(path);
                    out.writeUTF(image.getValue().sha256()); out.writeLong(image.getValue().size());
                }
            }
            byte[] expectedMarker = ("awd-core-baseline-v1\n" + batchId + "\n"
                    + HexFormat.of().formatHex(digest.digest()) + "\n").getBytes(StandardCharsets.UTF_8);
            if (Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
                requireRegularSnapshot(marker);
                try (InputStream input = Files.newInputStream(marker, LinkOption.NOFOLLOW_LINKS)) {
                    if (!java.util.Arrays.equals(expectedMarker, input.readNBytes(expectedMarker.length + 1)))
                        throw new IOException("Core baseline batch does not match pending initialization");
                }
            } else {
                if (Files.exists(git, LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("Unmarked unborn repository cannot receive a core baseline");
                Files.createDirectories(git.getParent());
                Path temporary = Files.createTempFile(git.getParent(), ".core-baseline-", ".tmp");
                try {
                    try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                        ByteBuffer bytes = ByteBuffer.wrap(expectedMarker);
                        while (bytes.hasRemaining()) channel.write(bytes);
                        channel.force(true);
                    }
                    Files.move(temporary, marker, StandardCopyOption.ATOMIC_MOVE);
                    syncDirectory(git.getParent());
                } finally { Files.deleteIfExists(temporary); }
            }
            beforeStaging.run();
            // This marker owns only an uncommitted private repository. Rebuild its interrupted
            // creation/index safely; an unmarked receive repository or any existing ref was rejected.
            if (Files.exists(git, LinkOption.NOFOLLOW_LINKS)) {
                try (var paths = Files.walk(git)) {
                    for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
                }
            }
            String head;
            try (Repository repo = coreBaselineRepository(projectId)) {
                repo.create(true);
                stampIdentity(projectId);
                ensureExcludes(projectId);
                VersionObjectFilters.install(repo, objectStore, projectId, maxTrackedFileSizeBytes);
                try (Git command = new Git(repo)) {
                    stageAll(command);
                    var index = repo.lockDirCache();
                    try {
                        var editor = index.editor();
                        for (var image : images.entrySet()) {
                            var entry = index.getEntry(image.getKey());
                            if (entry == null) continue; // Keep .gitignore and the existing excludes authoritative.
                            requireRegularSnapshot(work.resolve(image.getKey()));
                            if (entry.getFileMode() != org.eclipse.jgit.lib.FileMode.REGULAR_FILE
                                    && entry.getFileMode() != org.eclipse.jgit.lib.FileMode.EXECUTABLE_FILE)
                                throw new IOException("Core baseline target is not a regular indexed file");
                            MessageDigest contentHash = MessageDigest.getInstance("SHA-256");
                            ObjectId blob;
                            requireRegularSnapshot(image.getValue());
                            try (var input = new DigestInputStream(Files.newInputStream(image.getValue(), LinkOption.NOFOLLOW_LINKS), contentHash)) {
                                blob = VersionObjectFilters.insertSnapshot(repo, image.getKey(), input);
                            }
                            if (!fingerprints.get(image.getKey()).sha256().equals(HexFormat.of().formatHex(contentHash.digest())))
                                throw new IOException("Core baseline image changed while reading");
                            editor.add(new org.eclipse.jgit.dircache.DirCacheEditor.PathEdit(image.getKey()) {
                                @Override public void apply(org.eclipse.jgit.dircache.DirCacheEntry item) {
                                    item.setObjectId(blob);
                                    item.setLength(0); item.setLastModified(Instant.EPOCH);
                                }
                            });
                        }
                        if (!editor.commit()) throw new IOException("Core baseline index could not be published");
                    } finally { index.unlock(); }
                    head = command.commit().setMessage(com.checkba.service.LangText.of("初始版本", "Initial version")
                                    + "\n\nX-AWD-Kind: session\n" + OBJECT_FORMAT_TRAILER)
                            .setAuthor(authorName, authorEmail)
                            .setCommitter(authorName, authorEmail)
                            .setAllowEmpty(true).call().getName();
                }
            }
            Files.delete(marker);
            syncDirectory(git.getParent());
            return head;
        } catch (VersionException error) {
            throw error;
        } catch (Exception error) {
            throw new VersionException("初始化修改前版本失败: project=" + projectId, error);
        }
    }

    private Repository coreBaselineRepository(long projectId) throws IOException {
        return new VersionObjectRepository(new FileRepositoryBuilder()
                .setGitDir(gitDir(projectId).toFile()).setWorkTree(workTree(projectId).toFile()).setup());
    }

    /** Read-only HEAD check for handoff; unlike open(), it does not add exclude rules to an unborn repo. */
    String coreBaselineHead(long projectId) throws IOException {
        requireNoSymlinks(gitDir(projectId));
        if (!Files.exists(gitDir(projectId), LinkOption.NOFOLLOW_LINKS)) return null;
        verifyIdentity(projectId);
        try (Repository repo = coreBaselineRepository(projectId); var walk = new RevWalk(repo)) {
            ObjectId head = repo.resolve(Constants.HEAD);
            return head == null ? null : walk.parseCommit(head).name();
        }
    }

    private static void requireNoSymlinks(Path path) throws IOException {
        if (path == null || !path.isAbsolute() || !path.equals(path.normalize())) throw new IOException("Invalid snapshot path");
        for (Path current = path; current != null; current = current.getParent()) {
            if (Files.isSymbolicLink(current)) throw new IOException("Symbolic snapshot path is not supported");
        }
    }

    private static void requireRegularSnapshot(Path path) throws IOException {
        requireNoSymlinks(path);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Snapshot file is unavailable");
    }

    private static void syncDirectory(Path path) throws IOException {
        try (var channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) { channel.force(true); }
    }

    private static final String KIND_TRAILER = "X-AWD-Kind: ";
    private static final String NOTE_TRAILER = "X-AWD-Note: ";
    /**
     * 冲突裁决结果（spec 2026-09-14 §2.2）：{@code <path>=<MAIN|DRAFT|BOTH>; ...}。
     * 三个裁决合并调用点（结束工作裁决 / 采纳裁决 / 取回最新稿裁决）共用这一行；
     * 干净合并不带这条尾注。path 里的 {@code % ; =} 与换行走 URL 编码，见
     * {@link #encodeResolutionPath}。
     */
    private static final String RESOLUTIONS_TRAILER = "X-AWD-Resolutions: ";
    /**
     * 这一次裁决的语境（spec 2026-09-14 §4.6）：{@code adopt|cloud|session-end}。
     * 所有裁决提交都写（**含只有整份三选一、一处逐段合并都没有的**）：裁决尾注里只有裸的
     * MAIN/DRAFT，同一个标签在三语境里指向的物理侧完全不同，没有这一行，提交历史就只能
     * 把「留了你这边」猜着写，结束工作撞车那一档会把话说反。
     */
    private static final String MERGE_CONTEXT_TRAILER = "X-AWD-Merge-Context: ";
    /**
     * 三方合并的逐文件记录（spec 2026-09-14 §4.6）：
     * {@code <path>=<mode>:<list>; ...}，按路径排序；{@code mode} ∈ {@code auto|manual}，
     * {@code auto} 的 list 是 {@code M<n>,T<m>}（两边各合入几处），
     * {@code manual} 的 list 是逐处 {@code <key><side><action>} 用 {@code ,} 连接
     * （{@code X}/{@code F} 没有 side，写成 {@code p9X}、{@code p20F}）。
     * 只有整份三选一的裁决不带这条尾注。
     */
    private static final String MERGES_TRAILER = "X-AWD-Merges: ";

    /**
     * {@code .git/index.lock} 陈旧锁的判定阈值。commitAll/commitNow 等一切改仓库状态的
     * 路径统一经 {@code WorkSessionService.repoLock(projectId)} 这把进程内可重入锁串行化，
     * 也就是说走到这里、真正要执行 {@code git.add()}/{@code git.commit()} 的线程，
     * 在本进程范围内已经是唯一一个——此刻磁盘上如果还留着 index.lock，只可能是上一次
     * 进程崩溃/被强杀时没来得及删掉的残留，不会是本进程内的另一个线程正持有
     * （那不可能，锁已经在我们手上）。mtime 阈值是防唯一的理论例外：另一个独立进程
     * 这一刻真的在写同一个仓库（不应该发生——见 gitDir/workTree 契约与红线——但万一
     * 发生，新鲜的 index.lock 不该被当场删掉抢别人的锁）。5 分钟远超一次提交应该花的时间
     * （提交的是律师项目里的文档，不是会议录音那类大文件——issue 6 已经把单文件读取
     * 体积闸在 50MB，写入路径这边正常文档提交是秒级操作）。
     */
    private static final Duration STALE_INDEX_LOCK_AGE = Duration.ofMinutes(5);

    /**
     * 清理陈旧的 index.lock——不清理的话，JGit 的 DirCache 撞上残留锁必抛
     * LockFailedException，此后每一次提交都会同样失败，而进程内的可重入锁对磁盘上的
     * 残留文件毫无作用，版本记录会从崩溃那一刻起永久静默停摆，直到有人手工删文件。
     * 探测/清理本身失败不阻断——让后续真实的 git 操作把原因（多半还是
     * LockFailedException）抛给外层，不在这里吞掉或伪造成功。
     */
    private void clearStaleIndexLock(long projectId) {
        Path lockFile = gitDir(projectId).resolve("index.lock");
        try {
            if (!Files.exists(lockFile)) return;
            FileTime mtime = Files.getLastModifiedTime(lockFile);
            if (mtime.toInstant().isBefore(Instant.now().minus(STALE_INDEX_LOCK_AGE))) {
                Files.delete(lockFile);
                log.warn("清理陈旧的 .git/index.lock（mtime={}）: project={}", mtime, projectId);
            }
        } catch (IOException e) {
            log.warn("陈旧 index.lock 探测/清理失败: project={}", projectId, e);
        }
    }

    /** Commit the working tree, persisting externalized snapshots before their Git pointers. No cloud I/O. */
    /**
     * C23：提交工作区里除 {@code excluded} 之外的全部改动（客户交材料之前，先把服务端别处的待存改动
     * 以系统名义单独存一版，客户那一版就只含他自己的文件）。没有可提交的回 null。
     */
    public String commitAllExcept(long projectId, Collection<String> excluded, String message, String kind,
                                  String note, String authorName, String authorEmail) {
        clearStaleIndexLock(projectId);
        try (Repository repo = open(projectId); Git git = new Git(repo)) {
            Status pre = git.status().call();
            if (pre.isClean()) return null;
            stageAll(git, pre);
            if (excluded != null && !excluded.isEmpty()) {
                var reset = git.reset();
                excluded.forEach(reset::addPath);
                reset.call();
            }
            Status staged = git.status().call();
            if (staged.getAdded().isEmpty() && staged.getChanged().isEmpty() && staged.getRemoved().isEmpty()) return null;
            StringBuilder msg = new StringBuilder(message).append("\n\n")
                    .append(KIND_TRAILER).append(kind).append('\n').append(OBJECT_FORMAT_TRAILER);
            if (note != null && !note.isBlank()) msg.append('\n').append(NOTE_TRAILER).append(note);
            return git.commit()
                    .setMessage(msg.toString())
                    .setAuthor(authorName, authorEmail)
                    .setCommitter(authorName, authorEmail)
                    .call().getName();
        } catch (Exception e) {
            throw new VersionException("提交失败: project=" + projectId, e);
        }
    }

    public String commitAll(long projectId, String message, String kind, String note,
                            String authorName, String authorEmail) {
        clearStaleIndexLock(projectId);
        try (Repository repo = open(projectId); Git git = new Git(repo)) {
            Status pre = git.status().call();
            boolean trackedNestedMetadata = false;
            var index = repo.readDirCache();
            for (int i = 0; i < index.getEntryCount(); i++) {
                if (isNestedProjectMetadata(index.getEntry(i).getPathString())) {
                    trackedNestedMetadata = true;
                    break;
                }
            }
            if (pre.isClean() && !trackedNestedMetadata) return null;
            stageAll(git, pre);
            StringBuilder msg = new StringBuilder(message).append("\n\n")
                    .append(KIND_TRAILER).append(kind).append('\n').append(OBJECT_FORMAT_TRAILER);
            if (note != null && !note.isBlank()) msg.append('\n').append(NOTE_TRAILER).append(note);
            RevCommit c = git.commit()
                    .setMessage(msg.toString())
                    .setAllowEmpty(true)
                    .setAuthor(authorName, authorEmail)
                    .setCommitter(authorName, authorEmail)
                    .call();
            List<String> touched = new ArrayList<>(pre.getUntracked());
            touched.addAll(pre.getModified());
            precomputeProvenance(projectId, c.getName(), touched);
            return c.getName();
        } catch (Exception e) {
            throw new VersionException("提交失败: project=" + projectId, e);
        }
    }

    /**
     * 这一版落定之后，把本次动过的文档的逐段溯源在后台先算好（spec 2026-09-14 §4.7）。
     *
     * <p>整段包在 try/catch 里，而且只在提交**已经成功**之后调：裁决窗口是数据安全窗口，
     * 一个只为侧栏提速的旁路绝不能把律师刚刚裁决完的提交推回去。
     */
    private void precomputeProvenance(long projectId, String sha, Collection<String> relPaths) {
        try {
            if (provenanceServiceProvider == null || sha == null || relPaths == null || relPaths.isEmpty()) {
                return;
            }
            com.checkba.version.merge.ProvenanceService provenance = provenanceServiceProvider.getIfAvailable();
            if (provenance == null) return;
            provenance.precomputeAsync(projectId, sha, new ArrayList<>(new LinkedHashSet<>(relPaths)));
        } catch (Exception e) {
            log.debug("预算逐段溯源失败（不影响提交）: project={} sha={}", projectId, sha, e);
        }
    }

    private static List<String> filesOnDisk(Repository repo) throws IOException {
        List<String> files = new ArrayList<>();
        try (var walk = new org.eclipse.jgit.treewalk.TreeWalk(repo)) {
            walk.addTree(new org.eclipse.jgit.treewalk.FileTreeIterator(repo));
            walk.setFilter(new org.eclipse.jgit.treewalk.filter.NotIgnoredFilter(0));
            walk.setRecursive(true);
            while (walk.next()) files.add(walk.getPathString());
        }
        return files;
    }

    private void stageAll(Git git) throws Exception {
        stageAll(git, null);
    }

    private void stageAll(Git git, Status changes) throws Exception {
        iCloudFileMaterializer.requireLocalBytes(git.getRepository().getWorkTree().toPath());
        Set<String> paths = changes == null ? null : new java.util.TreeSet<>();
        if (paths != null) {
            paths.addAll(changes.getModified());
            paths.addAll(changes.getMissing());
            paths.addAll(changes.getUntracked());
            paths.addAll(changes.getConflicting());
        }
        // A legacy user file may literally contain the pointer magic. Force it through clean once
        // before this commit declares the new format, including raw files imported by a mixed-format merge.
        Repository repo = git.getRepository();
        var index = repo.lockDirCache();
        try {
            var editor = index.editor();
            for (int i = 0; i < index.getEntryCount(); i++) {
                var entry = index.getEntry(i);
                if (entry.getStage() != 0 || entry.getFileMode().getObjectType() != Constants.OBJ_BLOB) continue;
                ObjectLoader loader = repo.open(entry.getObjectId());
                if (loader.getSize() > VersionObjectPointer.MAX_BYTES) continue;
                byte[] bytes = loader.getBytes();
                Path file = repo.getWorkTree().toPath().resolve(entry.getPathString());
                if (VersionObjectPointer.parse(bytes) != null && Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        && Files.size(file) == bytes.length && java.util.Arrays.equals(bytes, Files.readAllBytes(file))) {
                    if (paths != null) paths.add(entry.getPathString());
                    editor.add(new org.eclipse.jgit.dircache.DirCacheEditor.PathEdit(entry.getPathString()) {
                        @Override public void apply(org.eclipse.jgit.dircache.DirCacheEntry e) {
                            e.setLength(0); e.setLastModified(java.time.Instant.EPOCH);
                        }
                    });
                }
            }
            editor.commit();
        } finally { index.unlock(); }
        VersionObjectFilters.addNewFiles(repo, changes == null ? filesOnDisk(repo) : changes.getUntracked());
        VersionObjectFilters.staging(() -> {
            if (paths == null) {
                git.add().addFilepattern(".").call();
                git.add().addFilepattern(".").setUpdate(true).call();
            } else if (!paths.isEmpty()) {
                // Re-adding unchanged filtered blobs recompresses the entire project while
                // holding the save lock. Preserve their existing index entries instead.
                var add = git.add();
                var update = git.add().setUpdate(true);
                for (String path : paths) { add.addFilepattern(path); update.addFilepattern(path); }
                add.call();
                update.call();
            }
            removeNestedMetadataFromIndex(repo);
            return null;
        });
        // C12：暂存会把工作区里没有的「仅在本机」文件记成删除——放回 HEAD 的条目，提交里保住它的指针
        Set<String> localOnly = localOnlyMissingPaths(repo);
        if (!localOnly.isEmpty()) {
            var reset = git.reset();
            localOnly.forEach(reset::addPath);
            reset.call();
        }
    }

    /**
     * 从 {@code start} 往回、新在前地列出最多 {@code limit} 笔提交，**并且拓扑有序**：
     * 子提交一定排在它的父提交之前（口径同 {@link #history} 的 COMMIT_TIME_DESC + TOPO）。
     *
     * <p>只按提交时间倒序（{@code git.log()} 的默认）不够：Git 的提交时间只精确到秒，
     * 同一秒里「甲结束一段工作（NO_FF 合并）」与「乙在它上面落的自动存档」时间戳相同，
     * 父提交就可能排到子提交前面。{@code ProvenanceService.foldMap} 与前端
     * {@code VersionTimeline.grouped} 都按「新在前、session 开组、其后的 auto 归它」折叠，
     * 这一错位会把乙的自动存档折进甲那段工作——逐段溯源把乙改的段落署成甲
     * （dev-board#1012 / #762，app-e2e J14-③ 的间歇红）。
     */
    private static List<RevCommit> newestFirst(Repository repo, ObjectId start, int limit) throws IOException {
        List<RevCommit> out = new ArrayList<>();
        try (RevWalk walk = new RevWalk(repo)) {
            walk.sort(RevSort.COMMIT_TIME_DESC);
            walk.sort(RevSort.TOPO, true);
            walk.markStart(walk.parseCommit(start));
            for (RevCommit c : walk) {
                if (limit > 0 && out.size() >= limit) break;
                out.add(c);
            }
        }
        return out;
    }

    public List<VersionEntry> log(long projectId, String ref, int limit) {
        List<VersionEntry> out = new ArrayList<>();
        try (Repository repo = open(projectId)) {
            ObjectId start = repo.resolve(ref);
            if (start == null) return out;
            Map<String, String> milestones = milestonesIn(repo);
            for (RevCommit c : newestFirst(repo, start, limit)) {
                out.add(toEntry(c, milestones));
            }
            return out;
        } catch (Exception e) {
            throw new VersionException("读取历史失败: project=" + projectId, e);
        }
    }

    /** Counts total reachable commits on {@code ref} without retaining commit bodies in memory. */
    public long countCommits(long projectId, String ref) {
        try (Repository repo = open(projectId)) {
            ObjectId start = repo.resolve(ref);
            if (start == null) return 0L;
            long count = 0L;
            try (RevWalk walk = new RevWalk(repo)) {
                walk.setRetainBody(false);
                walk.markStart(walk.parseCommit(start));
                for (RevCommit ignored : walk) {
                    count++;
                }
            }
            return count;
        } catch (Exception e) {
            throw new VersionException("统计历史版本数失败: project=" + projectId, e);
        }
    }

    /**
     * {@code fromRef..toRef} 之间的提交（可达 to、不可达 from），最多 {@code cap} 条，
     * 新的在前。任一 ref 解析不出就回空列表——「算不出来」不是错误（口径同
     * {@link #resolveRef}/{@link #mergeBase}），调用方自己决定怎么退化。
     *
     * <p>当前唯一用途：云端状态里的「同事交了新稿 · N 版」要数一数
     * {@code master..origin/master} 有几版、都是谁提交的（spec 2026-09-14 §2.5）。
     */
    public List<VersionEntry> commitsBetween(long projectId, String fromRef, String toRef, int cap) {
        List<VersionEntry> out = new ArrayList<>();
        try (Repository repo = open(projectId); Git git = new Git(repo)) {
            ObjectId from = repo.resolve(fromRef);
            ObjectId to = repo.resolve(toRef);
            if (to == null) return out;
            Map<String, String> milestones = milestonesIn(repo);
            var cmd = git.log().add(to).setMaxCount(cap);
            if (from != null) cmd = cmd.not(from);
            for (RevCommit c : cmd.call()) {
                out.add(toEntry(c, milestones));
            }
            return out;
        } catch (Exception e) {
            throw new VersionException("读取区间历史失败: project=" + projectId, e);
        }
    }

    /**
     * 与 {@link #log} 相同，但只保留改动过 relPath 的提交（单文件历史）。
     *
     * <p>刻意不用 JGit 的 {@code addPath}（也就是 git 的默认历史简化）：那条路径会把
     * 「相对第一父提交 TREESAME」的合并提交整条剪掉，而「结束本次工作」的合并恰恰是
     * NO_FF 合并、对工作分支这一父天然 TREESAME——律师命名的工作段节点会在单文件
     * 历史里全部消失，只剩自动存档。这里改为自己走全量历史，逐条按「相对第一父提交
     * 的 diff」判断是否触及该文件；对合并节点来说这份 diff 正是这段工作对该文件的
     * 净变化，也正是律师想看的那一条。单项目仓库很小，全量走历史的开销可接受。
     * 注意 limit **没有服务端上限**：VersionController.timeline（:243）的 @RequestParam
     * 默认 50、原样直传到这里的 setMaxCount，调用方传多大就走多大。（旧注释曾自称
     * 「上限 100」，全链核对过，那个钳制从来不存在。）
     */
    public List<VersionEntry> logForPath(long projectId, String ref, String relPath, int limit) {
        List<VersionEntry> out = new ArrayList<>();
        try (Repository repo = open(projectId); Git git = new Git(repo);
             RevWalk walk = new RevWalk(repo)) {
            ObjectId start = repo.resolve(ref);
            if (start == null) return out;
            Map<String, String> milestones = milestonesIn(repo);
            TreeFilter pathFilter = PathFilter.create(relPath);
            for (RevCommit c : newestFirst(repo, start, limit)) {
                RevCommit commit = walk.parseCommit(c.getId());
                // 根提交没有父版本 → 与空树比较，它自己带进来的文件也算「触及」。
                ObjectId firstParent = commit.getParentCount() == 0
                        ? null : commit.getParent(0).getId();
                if (!diffEntries(repo, git, walk, firstParent, commit.getId(), pathFilter).isEmpty()) {
                    out.add(toEntry(c, milestones));
                }
            }
            return out;
        } catch (Exception e) {
            throw new VersionException("读取历史失败: project=" + projectId, e);
        }
    }

    /**
     * 这份文件**最近一次有名字的版本**（dev-board#672 复测，2026-09-16 用户拍板）。
     *
     * <p>编辑器顶上那条小条不再逐段跟光标，改成文件级指示器，用的就是这一条。
     * 折叠口径与 {@code ProvenanceService.foldMap} 逐字相同（{@code session} 开组、其后
     * 更旧的 {@code auto} 折进它），只是施加在**这份文件自己的历史**上——组头就是第一条
     * 非 auto，所以这里等价于「沿这份文件的历史从新往旧走，第一条 kind != auto 的版本」。
     * 折叠落在这份文件自己的历史里是对的而不是巧合：一段工作收尾时的 NO_FF 合并节点
     * 带着这段工作对该文件的净变化（见 {@link #logForPath} 那条地雷），所以 auto 的归宿
     * 必然也「触及」这个路径。
     *
     * <p>还没收尾那段工作里的 auto 比任何命名版本都新、找不到归宿，照旧不算有名字
     * （与溯源出参侧的折叠同一条规则）：跳过它们，报更旧的那一版。
     *
     * <p>早停：命中第一条就返回，不像 {@link #logForPath} 那样把整个窗口走完。
     *
     * @param maxScan 最多看多少笔提交（防着一份很老的文件把整部历史走穿）
     * @return 窗口内没有任何命名版本触及过这个路径时 null
     */
    public VersionEntry latestNamedVersionForPath(long projectId, String ref, String relPath, int maxScan) {
        if (relPath == null || relPath.isBlank()) return null;
        try (Repository repo = open(projectId); Git git = new Git(repo);
             RevWalk walk = new RevWalk(repo)) {
            ObjectId start = repo.resolve(ref);
            if (start == null) return null;
            Map<String, String> milestones = milestonesIn(repo);
            TreeFilter pathFilter = PathFilter.create(relPath);
            for (RevCommit c : newestFirst(repo, start, Math.max(1, maxScan))) {
                // kind 缺失按 auto 处理，与 toEntry 同口径
                String kind = extractTrailer(c.getFullMessage(), KIND_TRAILER);
                if (kind == null || "auto".equals(kind)) continue;
                RevCommit commit = walk.parseCommit(c.getId());
                if (touchesPath(repo, git, walk, commit, pathFilter)) {
                    return toEntry(c, milestones);
                }
            }
            return null;
        } catch (Exception e) {
            throw new VersionException("读取文件最近的命名版本失败: project=" + projectId, e);
        }
    }

    /**
     * 这份文件磁盘上的内容是不是已经领先版本记录了——编辑器顶上那条小条的
     * 「本机未保存的改动」就是这一位（dev-board#672 复测）。
     *
     * <p>**只读**：走单路径 {@code status}，一次 {@code add} 都不做。{@code git add} 在合并
     * 窗口里的语义是「这个冲突我解决了」（见 {@link #pendingChanges} 的注释），而这条小条会
     * 随编辑器每次落版刷新，绝不能带副作用；顺带也省掉了全仓 {@code add "."} 的开销。
     *
     * <p>读不出来时保守地报「不脏」：这是一个锦上添花的指示器，宁可少说一句，
     * 也不要在正文上方挂一句站不住的「本机未保存的改动」。
     */
    public boolean isPathDirty(long projectId, String relPath) {
        if (relPath == null || relPath.isBlank()) return false;
        try (Repository repo = open(projectId); Git git = new Git(repo)) {
            Status st = git.status().addPath(relPath).call();
            return !st.getModified().isEmpty() || !st.getChanged().isEmpty()
                    || !st.getAdded().isEmpty() || !st.getRemoved().isEmpty()
                    || !st.getMissing().isEmpty() || !st.getUntracked().isEmpty()
                    || !st.getConflicting().isEmpty();
        } catch (Exception e) {
            log.warn("读取单文件未提交改动失败: project={} path={}", projectId, relPath, e);
            return false;
        }
    }

    // ==================== 统一历史（spec 2026-09-14 §2.4） ====================

    /**
     * 一条参与这次 walk 的引用。{@code type} 只有 {@code "remote"} 有特殊语义
     * （它决定这条引用算「案件库那一侧」还是「本机这一侧」，进而决定每一行的
     * {@code remote} 位）；其余取值（mainline / draft / local）只作为标签原样带出去。
     * {@code name} 是给律师看的那个词，由调用方给——本类不认识「稿」这种业务概念。
     *
     * <p>{@code keepTip} = 这条线的尖端必须成行，哪怕它是一笔自动存档
     * （{@code includeAuto=false} 本来会把它折掉）。由调用方按业务语义决定：
     * 一条线要是尖端之外再没有别的版本，折掉尖端就等于把整条线从历史里抹掉，
     * 标签与泳道分叉一起没了。本类照样不认识「稿」，只认这个开关。
     */
    public record HistoryRoot(String ref, String type, String name, boolean keepTip) {
        public HistoryRoot(String ref, String type, String name) {
            this(ref, type, name, false);
        }
    }

    /** 打在某一版上的引用标签（这一版正是某条线的尖端）。 */
    public record RefLabel(String type, String name) {}

    /** 相对第一父提交的 name-status 计数（已滤掉 {@code .awd/}）。 */
    public record ChangeCounts(int added, int modified, int deleted, int renamed) {}

    /**
     * 历史里的一行。{@code remote} = 只有案件库那条线能走到它、本机主线与各稿都走不到
     * （也就是「同事交了、我还没取回」的那几版）。
     * {@code autoCount} 是折叠进这一行的自动存档数（{@code includeAuto=false} 时）——
     * 只含**属于这一段工作**的那几笔（历史结构决定，与筛选条件无关）。
     */
    public record HistoryRow(VersionEntry entry, List<RefLabel> refs, boolean remote,
                             int autoCount, ChangeCounts changes) {}

    /** 一页历史。{@code nextCursor} 为 null 表示没有更多了。 */
    public record HistoryPage(List<HistoryRow> rows, String nextCursor) {}

    /**
     * 筛选条件。全部可空/可缺省：
     * {@code cursor} 是上一页最后一行的 sha（从它**之后**继续）；
     * {@code relPath} 非空时只留触及该文件的版本（口径同 {@link #logForPath}）；
     * {@code author} 匹配作者邮箱或展示名（都按整串比，不做模糊）；
     * {@code q} 是标题/完整消息的子串（不区分大小写）；
     * {@code from}/{@code to} 含端。
     */
    public record HistoryQuery(int limit, String cursor, String author, String relPath,
                               String q, Instant from, Instant to, boolean includeAuto) {}

    /**
     * 一次 walk 最多看这么多提交（只数游标之后的）。防的是「筛选条件把所有行都排除掉」
     * 时把整部历史走穿——那种情况下多走几万条也变不出一行来。
     */
    static final int HISTORY_MAX_SCAN = 20000;

    /**
     * 主线 + 各稿 + 案件库最新稿的合并历史，也就是 {@code git log --graph --all} 那一份
     * （spec 2026-09-14 §2.4）。按提交时间倒序，同时要求拓扑有序——
     * {@link RevSort#TOPO} 保证每个父提交一定排在它全部子提交之后，
     * 这既是泳道图能连得上线的前提，也是下面那两个 {@link RevFlag} 能正确传播的前提。
     *
     * <p>{@code remote} 位用 JGit 的旗标传播算：案件库那条线的尖端点上 REMOTE，
     * 本机各条线的尖端点上 LOCAL，{@link RevWalk#carry} 让旗标顺着父边一路带下去；
     * 一条提交拿到 REMOTE 却没拿到 LOCAL，就是本机还走不到的那种。
     * 这比「先把本机历史整个 walk 一遍收进 Set 再比对」便宜一趟完整历史。
     */
    public HistoryPage history(long projectId, List<HistoryRoot> roots, HistoryQuery query) {
        int limit = Math.max(1, query.limit());
        List<MutableRow> picked = new ArrayList<>();
        String nextCursor = null;

        try (Repository repo = open(projectId); Git git = new Git(repo);
             RevWalk walk = new RevWalk(repo); RevWalk diffWalk = new RevWalk(repo)) {
            walk.sort(RevSort.COMMIT_TIME_DESC);
            walk.sort(RevSort.TOPO, true);
            RevFlag localSide = walk.newFlag("AWD_LOCAL");
            RevFlag remoteSide = walk.newFlag("AWD_REMOTE");
            walk.carry(localSide);
            walk.carry(remoteSide);

            Map<String, List<RefLabel>> tips = new LinkedHashMap<>();
            Set<String> keepTips = new LinkedHashSet<>();
            boolean anyRoot = false;
            for (HistoryRoot r : roots == null ? List.<HistoryRoot>of() : roots) {
                if (r == null || r.ref() == null || r.ref().isBlank()) continue;
                ObjectId id = repo.resolve(r.ref());
                if (id == null) continue;
                RevCommit tip;
                try {
                    tip = walk.parseCommit(id);
                } catch (Exception e) {
                    continue; // 引用指向的不是提交（理论上不会有）——跳过而不是让整页失败
                }
                tip.add("remote".equals(r.type()) ? remoteSide : localSide);
                walk.markStart(tip);
                anyRoot = true;
                tips.computeIfAbsent(tip.getName(), k -> new ArrayList<>())
                        .add(new RefLabel(r.type(), r.name()));
                if (r.keepTip()) keepTips.add(tip.getName());
            }
            if (!anyRoot) return new HistoryPage(List.of(), null);

            Map<String, String> milestones = milestonesIn(repo);
            TreeFilter pathFilter = query.relPath() == null || query.relPath().isBlank()
                    ? null : PathFilter.create(query.relPath());

            boolean cursorPending = query.cursor() != null && !query.cursor().isBlank();
            int scanned = 0;

            // 自动存档的归属：walk 是新→旧，一段工作的几笔自动存档紧跟在这段工作那条
            // 提交的**后面**，所以「归谁」就是「往上数最近的那条非自动提交」。三条纪律：
            //  · 归属只看历史结构，**与筛选条件无关**——折叠态的自动存档一律不过筛子，
            //    否则关键词一变，同一段工作的「自动存档 N 次」就跟着变（手工走查 2026-09-14）；
            //  · 归属的那条提交要是**没有进这一页**（被筛掉了、或者它是上一页的最后一行），
            //    它名下的自动存档一并不计——绝不能顺延到下一条命中的行上；
            //  · 顶上那几笔（还没收尾的这段工作）没有更旧的归属可言，只能归给紧随其后的
            //    第一条非自动提交；那一条也被筛掉的话，同样一并不计。
            // 例外是 keepTip 那几条线的尖端：它们照常成行（标签与折叠计数都落在它身上），
            // 不然一条只有自动存档的线会整个从历史里消失（dev-board 真机实测 B1）。
            MutableRow autoOwner = null;     // 归属行，且它确实进了这一页
            boolean autoOwnerSeen = false;   // 是否已经遇到过一条非自动提交
            int leadingAutos = 0;

            for (RevCommit c : walk) {
                if (cursorPending) {
                    if (c.getName().equals(query.cursor())) {
                        cursorPending = false;
                        // 游标那一行是上一页的最后一行，它已经把自己名下的自动存档数过了——
                        // 这一页认它作归属但不计数，否则同一笔会在两页里各算一次。
                        autoOwnerSeen = true;
                    }
                    continue;
                }
                if (++scanned > HISTORY_MAX_SCAN) {
                    log.warn("历史扫描超过上限，提前收尾: project={}, scanned={}", projectId, scanned);
                    break;
                }
                VersionEntry entry = toEntry(c, milestones);
                boolean isAuto = "auto".equals(entry.kind());

                if (isAuto && !query.includeAuto() && !keepTips.contains(c.getName())) {
                    if (autoOwner != null) autoOwner.autoCount++;
                    else if (!autoOwnerSeen) leadingAutos++;
                    continue;
                }

                // 走到这里就是一条候选行：从它起，后面那批自动存档改归它。
                int carried = autoOwnerSeen ? 0 : leadingAutos;
                leadingAutos = 0;
                autoOwnerSeen = true;
                autoOwner = null;            // 先当它进不了这一页，真进了再认回来

                if (!matchesFilters(entry, query)) continue;
                if (pathFilter != null && !touchesPath(repo, git, diffWalk, c, pathFilter)) continue;

                if (picked.size() >= limit) {
                    // 这一页满了，而后面还有实打实的一行——留下游标，下一页从它之后接着走
                    nextCursor = picked.get(picked.size() - 1).entry.sha();
                    break;
                }
                MutableRow row = new MutableRow();
                row.entry = entry;
                row.id = c.getId();
                row.firstParent = c.getParentCount() == 0 ? null : c.getParent(0).getId();
                row.refs = tips.getOrDefault(c.getName(), List.of());
                row.remote = c.has(remoteSide) && !c.has(localSide);
                row.autoCount = carried;
                picked.add(row);
                autoOwner = row;
            }

            List<HistoryRow> rows = new ArrayList<>(picked.size());
            for (MutableRow r : picked) {
                rows.add(new HistoryRow(r.entry, r.refs, r.remote, r.autoCount,
                        countChanges(repo, git, diffWalk, r.firstParent, r.id)));
            }
            return new HistoryPage(rows, nextCursor);
        } catch (VersionException e) {
            throw e;
        } catch (Exception e) {
            throw new VersionException("读取统一历史失败: project=" + projectId, e);
        }
    }

    /** history() 的中间态：记录挑中的行，等走完整趟 walk 再算变更计数。 */
    private static final class MutableRow {
        VersionEntry entry;
        ObjectId id;
        ObjectId firstParent;
        List<RefLabel> refs = List.of();
        boolean remote;
        int autoCount;
    }

    /** 作者 / 关键词 / 日期三道便宜的筛子（路径那道贵，放在后面单独做）。 */
    private static boolean matchesFilters(VersionEntry e, HistoryQuery q) {
        if (q.from() != null && e.when() != null && e.when().isBefore(q.from())) return false;
        if (q.to() != null && e.when() != null && e.when().isAfter(q.to())) return false;
        if (q.author() != null && !q.author().isBlank()) {
            String a = q.author().trim();
            boolean hit = a.equalsIgnoreCase(e.authorEmail()) || a.equalsIgnoreCase(e.authorName());
            if (!hit) return false;
        }
        if (q.q() != null && !q.q().isBlank()) {
            String needle = q.q().trim().toLowerCase(Locale.ROOT);
            String title = e.message() == null ? "" : e.message().toLowerCase(Locale.ROOT);
            String note = e.note() == null ? "" : e.note().toLowerCase(Locale.ROOT);
            if (!title.contains(needle) && !note.contains(needle)) return false;
        }
        return true;
    }

    /**
     * 这一版有没有动过这个文件。口径与 {@link #logForPath} 一致：比的是**相对第一父提交**
     * 的 diff（根提交与空树比），合并节点拿到的正是这段工作对该文件的净变化。
     * 算不出来时保守地留下这一行——宁可多显示一行，也不要因为一次读取失败让某一版
     * 从单文件历史里凭空消失。
     */
    private boolean touchesPath(Repository repo, Git git, RevWalk walk, RevCommit c, TreeFilter filter) {
        try {
            ObjectId firstParent = c.getParentCount() == 0 ? null : c.getParent(0).getId();
            return !diffEntries(repo, git, walk, firstParent, c.getId(), filter).isEmpty();
        } catch (Exception e) {
            log.warn("按文件筛历史时读取变更失败，保留该版: sha={}", c.getName(), e);
            return true;
        }
    }

    /** 相对第一父提交的增删改名计数。算不出来给全 0（一行的计数不值得让整页失败）。 */
    private ChangeCounts countChanges(Repository repo, Git git, RevWalk walk,
                                      ObjectId firstParent, ObjectId id) {
        int added = 0, modified = 0, deleted = 0, renamed = 0;
        try {
            for (FileChange fc : diffEntries(repo, git, walk, firstParent, id, null)) {
                if (fc.path() == null || fc.path().startsWith(".awd/")) continue;
                switch (fc.type()) {
                    case ADD -> added++;
                    case MODIFY -> modified++;
                    case DELETE -> deleted++;
                    case RENAME -> renamed++;
                }
            }
        } catch (Exception e) {
            log.warn("统计某一版的变更计数失败: sha={}", id == null ? null : id.getName(), e);
        }
        return new ChangeCounts(added, modified, deleted, renamed);
    }

    private VersionEntry toEntry(RevCommit c, Map<String, String> milestones) {
        String full = c.getFullMessage();
        String kind = extractTrailer(full, KIND_TRAILER);
        String note = extractTrailer(full, NOTE_TRAILER);
        List<String> parents = new ArrayList<>();
        for (RevCommit p : c.getParents()) parents.add(p.getName());
        return new VersionEntry(
                c.getName(),
                c.getShortMessage(),
                // 提交作者名是**写进 Git 历史的快照**，读时本地化只能落在出参上：历史永不
                // 重写，作者名还派生了提交邮箱（WorkSessionService.email），改写入侧等于同一个
                // 人在中英文界面下留下两种署名，把版本库里的身份劈成两半。单机模式下作者名
                // 就是库里那个中文哨兵「本机用户」，英文界面的时间线会照原样显示中文
                // （dev-board#351）；这里按当前界面语言替换后再交给 UI，真实用户名（含云端
                // 协作方的署名）一个字都不动，Git 对象一字节都没碰。
                // On the server, a colleague whose account is gone is shown as a deleted user (dev-board#2715).
                com.checkba.service.account.AccountNames.author(accountNames, LocalIdentityService.displayNameOf(c.getAuthorIdent().getName()),
                        c.getAuthorIdent().getEmailAddress()),
                // 邮箱是账户级身份的唯一可靠线索（见 VersionAuthorResolver），原值直出：
                // 它不是给人看的字符串，不做本地化、不做任何改写。
                c.getAuthorIdent().getEmailAddress(),
                Instant.ofEpochSecond(c.getCommitTime()),
                kind == null ? "auto" : kind,
                note,
                parents,
                milestones.get(c.getName()),
                parseResolutions(extractTrailer(full, RESOLUTIONS_TRAILER)),
                extractTrailer(full, MERGE_CONTEXT_TRAILER),
                parseMerges(extractTrailer(full, MERGES_TRAILER)));
    }

    private String extractTrailer(String fullMessage, String prefix) {
        for (String line : fullMessage.split("\n")) {
            String t = line.trim();
            if (t.startsWith(prefix)) return t.substring(prefix.length()).trim();
        }
        return null;
    }

    // ==================== 裁决尾注（spec 2026-09-14 §2.2） ====================

    /**
     * {@code <path>=<KEPT>; ...} 尾注文本。空/全 null 的裁决表回 null（干净合并不带这条）。
     * 顺序按路径排序：同一次裁决在任何机器上生成同一行文本，diff 与人眼比对都稳定。
     */
    static String resolutionsTrailerValue(Map<String, String> resolutions) {
        if (resolutions == null || resolutions.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (String path : new java.util.TreeSet<>(resolutions.keySet())) {
            String kept = resolutions.get(path);
            if (path == null || kept == null || kept.isBlank()) continue;
            if (sb.length() > 0) sb.append("; ");
            sb.append(encodeResolutionPath(path)).append('=').append(kept);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /**
     * 只编码会破坏这一行格式的五个字符（{@code %} 必须第一个换，否则会二次编码）：
     * 分隔符 {@code ;} {@code =}、转义符本身 {@code %}，以及会把尾注截成两行的换行。
     * 中文文件名原样留着——尾注是人也要读的（律师把仓库 clone 出去用 git log 看）。
     */
    static String encodeResolutionPath(String path) {
        return path.replace("%", "%25")
                .replace(";", "%3B")
                .replace("=", "%3D")
                .replace("\r", "%0D")
                .replace("\n", "%0A");
    }

    /** {@link #encodeResolutionPath} 的逆运算，接受任意 %XX。 */
    static String decodeResolutionPath(String encoded) {
        StringBuilder sb = new StringBuilder(encoded.length());
        for (int i = 0; i < encoded.length(); i++) {
            char c = encoded.charAt(i);
            if (c == '%' && i + 2 < encoded.length()) {
                try {
                    sb.append((char) Integer.parseInt(encoded.substring(i + 1, i + 3), 16));
                    i += 2;
                    continue;
                } catch (NumberFormatException ignored) {
                    // 不是合法的 %XX：原样留着那个 %，别把用户的文件名吃掉
                }
            }
            sb.append(c);
        }
        return sb.toString();
    }

    /** 尾注文本 → 裁决清单；没有这条尾注（干净合并/普通存档）回空列表。 */
    static List<VersionEntry.Resolution> parseResolutions(String trailerValue) {
        if (trailerValue == null || trailerValue.isBlank()) return List.of();
        List<VersionEntry.Resolution> out = new ArrayList<>();
        for (String part : trailerValue.split(";")) {
            String item = part.trim();
            if (item.isEmpty()) continue;
            int at = item.lastIndexOf('=');
            if (at <= 0 || at == item.length() - 1) continue;
            out.add(new VersionEntry.Resolution(
                    decodeResolutionPath(item.substring(0, at)),
                    item.substring(at + 1).trim()));
        }
        return out;
    }

    // ==================== 三方合并尾注（spec 2026-09-14 §4.6） ====================

    /**
     * 逐处裁决清单的条数上限。提交说明是每次 {@code git log} 都要整条读出来的东西，
     * 一份 800 段的长文书逐处记下去能把一条说明撑到几十 KB；超出的部分记个总数
     * （{@code +N}）就够——这一行是给律师看的说明，不是可回放的操作日志。
     */
    static final int MERGES_TRAILER_MAX_ITEMS = 500;

    private static final Set<String> MERGE_MODES = Set.of("auto", "manual");
    /**
     * 三个裁决语境的字面量（spec 2026-09-14 §4.6）。写进用户产物的提交尾注，
     * 三个调用点（采纳 / 云端取回 / 结束工作）各拿一个，别再各自写字符串。
     */
    public static final String MERGE_CONTEXT_ADOPT = "adopt";
    public static final String MERGE_CONTEXT_CLOUD = "cloud";
    public static final String MERGE_CONTEXT_SESSION_END = "session-end";

    private static final Set<String> MERGE_CONTEXTS =
            Set.of(MERGE_CONTEXT_ADOPT, MERGE_CONTEXT_CLOUD, MERGE_CONTEXT_SESSION_END);
    private static final Set<String> DECISION_ACTIONS = Set.of("A", "R", "X", "F", "N");
    private static final Set<String> DECISION_SIDES = Set.of("M", "T");

    /**
     * {@code <path>=<mode>:<list>; ...} 尾注文本，空表/全是脏数据回 null
     * （只有整份三选一的裁决不带这条）。顺序按路径排序，与
     * {@link #resolutionsTrailerValue} 同一个理由：同一次合并在任何机器上生成同一行文本。
     */
    static String mergesTrailerValue(List<MergeRecord> merges) {
        if (merges == null || merges.isEmpty()) return null;
        List<MergeRecord> sorted = merges.stream()
                .filter(m -> m != null && m.path() != null && !m.path().isBlank()
                        && m.mode() != null && MERGE_MODES.contains(m.mode()))
                .sorted(Comparator.comparing(MergeRecord::path))
                .toList();
        StringBuilder sb = new StringBuilder();
        for (MergeRecord m : sorted) {
            // 自动合并只记两侧各合几处；相邻、已自动合入的单元（action N）追加成 Np3T 这样的项——
            // 老的读侧按首字母只认 M/T，多出来的项原样跳过，兼容
            String list = "auto".equals(m.mode())
                    ? "M" + Math.max(0, m.mainCount()) + ",T" + Math.max(0, m.otherCount())
                        + neighborItems(m.decisions())
                    : manualDecisionList(m.decisions());
            if (sb.length() > 0) sb.append("; ");
            sb.append(encodeResolutionPath(m.path())).append('=')
              .append(m.mode()).append(':').append(list);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /** 自动合并那一笔里的相邻单元：{@code ,Np3T,Np5M}（上限同逐处裁决）。 */
    private static String neighborItems(List<Decision> decisions) {
        if (decisions == null || decisions.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int written = 0;
        for (Decision d : decisions) {
            if (d == null || !"N".equals(d.action())) continue;
            String one = decisionItem(d);
            if (one == null || written >= MERGES_TRAILER_MAX_ITEMS) continue;
            sb.append(",N").append(one, 0, one.length() - 1);
            written++;
        }
        return sb.toString();
    }

    /** 逐处裁决：{@code p3MA,p7TA,p9X,p20F}，超过上限截断并追加 {@code +N}。 */
    private static String manualDecisionList(List<Decision> decisions) {
        if (decisions == null || decisions.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int written = 0;
        int skipped = 0;
        for (Decision d : decisions) {
            String one = decisionItem(d);
            if (one == null) continue;              // 脏数据不写进用户产物
            if (written >= MERGES_TRAILER_MAX_ITEMS) { skipped++; continue; }
            if (sb.length() > 0) sb.append(',');
            sb.append(one);
            written++;
        }
        if (skipped > 0) {
            if (sb.length() > 0) sb.append(',');
            sb.append('+').append(skipped);
        }
        return sb.toString();
    }

    /**
     * 一处裁决的写法：{@code <key><side><action>}。{@code X}（律师自己改的）与
     * {@code F}（另一边只改了格式）没有侧别。side/action 不合法的条目回 null 被丢掉——
     * 写进去的是用户产物，宁可少记一条，也不能留一条解不回来的。
     */
    private static String decisionItem(Decision d) {
        if (d == null || d.key() == null || d.key().isBlank()) return null;
        String action = d.action() == null ? "" : d.action().trim();
        if (!DECISION_ACTIONS.contains(action)) return null;
        String side = d.side() == null ? "" : d.side().trim();
        if ("A".equals(action) || "R".equals(action) || "N".equals(action)) {
            if (!DECISION_SIDES.contains(side)) return null;
        } else {
            side = "";
        }
        return encodeMergeKey(d.key()) + side + action;
    }

    /**
     * 单元键的编码：路径那五个字符之外再加一个 {@code ,}（逐处清单的分隔符）。
     * 正常的键（{@code p12}/{@code t1.2.3}/{@code s3}/{@code Sheet1!B7}）一个字符都不会变，
     * 这层只是防工作表名里带分隔符时把一行截成几条假记录。逆运算与路径共用
     * {@link #decodeResolutionPath}（{@code %2C} 也是合法的 %XX）。
     */
    private static String encodeMergeKey(String key) {
        return encodeResolutionPath(key).replace(",", "%2C");
    }

    /** 尾注文本 → 逐文件合并记录；没有这条尾注（只有整份三选一/普通存档）回空列表。 */
    static List<VersionEntry.MergeSummary> parseMerges(String trailerValue) {
        if (trailerValue == null || trailerValue.isBlank()) return List.of();
        List<VersionEntry.MergeSummary> out = new ArrayList<>();
        for (String part : trailerValue.split(";")) {
            String item = part.trim();
            if (item.isEmpty()) continue;
            // 路径里的 = 已经编码成 %3D，所以第一个 = 就是分隔符；mode 到第一个 : 为止
            int at = item.indexOf('=');
            if (at <= 0 || at == item.length() - 1) continue;
            String path = decodeResolutionPath(item.substring(0, at));
            String rest = item.substring(at + 1);
            int colon = rest.indexOf(':');
            if (colon <= 0) continue;
            String mode = rest.substring(0, colon).trim();
            String list = rest.substring(colon + 1).trim();
            if ("auto".equals(mode)) {
                int mainCount = 0;
                int otherCount = 0;
                List<Decision> neighbors = new ArrayList<>();
                for (String tok : list.split(",")) {
                    String t = tok.trim();
                    if (t.length() < 2) continue;
                    if (t.charAt(0) == 'N') {
                        // 相邻、已自动合入的单元：Np3T → (p3, T, N)
                        Decision d = parseDecisionItem(t.substring(1) + "N");
                        if (d != null) neighbors.add(d);
                        continue;
                    }
                    try {
                        int n = Integer.parseInt(t.substring(1));
                        if (t.charAt(0) == 'M') mainCount = n;
                        else if (t.charAt(0) == 'T') otherCount = n;
                    } catch (NumberFormatException ignored) {
                        // 手工改花了的尾注：这一项不算数，别让整条历史读不出来
                    }
                }
                out.add(new VersionEntry.MergeSummary(path, "auto", List.copyOf(neighbors), mainCount, otherCount));
            } else if ("manual".equals(mode)) {
                List<Decision> decisions = new ArrayList<>();
                for (String tok : list.split(",")) {
                    Decision d = parseDecisionItem(tok.trim());
                    if (d != null) decisions.add(d);
                }
                out.add(new VersionEntry.MergeSummary(path, "manual", List.copyOf(decisions), 0, 0));
            }
        }
        return out;
    }

    /** {@link #decisionItem} 的逆运算；{@code +7}（截断计数）不是一处裁决，回 null。 */
    private static Decision parseDecisionItem(String item) {
        if (item.isEmpty() || item.charAt(0) == '+') return null;
        String action = item.substring(item.length() - 1);
        if (!DECISION_ACTIONS.contains(action)) return null;
        String head = item.substring(0, item.length() - 1);
        String side = "";
        if ("A".equals(action) || "R".equals(action) || "N".equals(action)) {
            if (head.isEmpty()) return null;
            side = head.substring(head.length() - 1);
            if (!DECISION_SIDES.contains(side)) return null;
            head = head.substring(0, head.length() - 1);
        }
        if (head.isEmpty()) return null;
        return new Decision(decodeResolutionPath(head), side, action);
    }

    /**
     * 工作区相对 HEAD 的未提交变更，绝不写索引或对象库。
     * 常见状态直接从只读 status 归类；只有暂存与工作区交叠的路径才比较 HEAD，
     * 避免把「暂存后还原原文」误报成修改，也避免给未跟踪的大文件计算内容哈希。
     * 合并窗口沿用待裁决文件数语义，不能把查询当作解决冲突的 git add。
     */
    public List<FileChange> pendingChanges(long projectId) {
        try (Repository repo = open(projectId); Git git = new Git(repo)) {
            Status st = git.status().call();
            RepositoryState state = repo.getRepositoryState();
            if (state == RepositoryState.MERGING || state == RepositoryState.MERGING_RESOLVED) {
                return st.getConflicting().stream().sorted()
                        .map(p -> new FileChange(p, FileChange.Type.MODIFY)).toList();
            }
            Map<String, FileChange.Type> changes = new java.util.TreeMap<>();
            for (String p : st.getUntracked()) changes.put(p, FileChange.Type.ADD);
            for (String p : st.getAdded()) {
                if (!st.getMissing().contains(p)) changes.put(p, FileChange.Type.ADD);
            }
            for (String p : st.getChanged()) changes.put(p, FileChange.Type.MODIFY);
            for (String p : st.getModified()) {
                if (!st.getAdded().contains(p)) changes.put(p, FileChange.Type.MODIFY);
            }
            for (String p : st.getMissing()) {
                if (!st.getAdded().contains(p)) changes.put(p, FileChange.Type.DELETE);
            }
            for (String p : st.getRemoved()) changes.put(p, FileChange.Type.DELETE);

            Set<String> mixed = new LinkedHashSet<>(st.getChanged());
            mixed.retainAll(st.getModified());
            // rm --cached 后文件可能仍在磁盘，且可能被 ignore，不只看 untracked。
            for (String p : st.getRemoved()) {
                if (Files.exists(repo.getWorkTree().toPath().resolve(p), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    mixed.add(p);
                }
            }
            if (!mixed.isEmpty()) {
                mixed.forEach(changes::remove);
                try (ObjectReader reader = repo.newObjectReader()) {
                    CanonicalTreeParser head = new CanonicalTreeParser();
                    head.reset(reader, repo.resolve("HEAD^{tree}"));
                    for (DiffEntry entry : git.diff().setOldTree(head)
                            .setNewTree(new FileTreeIterator(repo))
                            .setPathFilter(PathFilterGroup.createFromStrings(mixed)).call()) {
                        boolean deleted = entry.getChangeType() == DiffEntry.ChangeType.DELETE;
                        changes.put(deleted ? entry.getOldPath() : entry.getNewPath(),
                                switch (entry.getChangeType()) {
                                    case ADD, COPY -> FileChange.Type.ADD;
                                    case DELETE -> FileChange.Type.DELETE;
                                    default -> FileChange.Type.MODIFY;
                                });
                    }
                }
            }
            // C12：「仅在共享人电脑上」的文件在工作区里本就没有，不是删除
            Set<String> localOnly = localOnlyMissingPaths(repo);
            return changes.entrySet().stream()
                    .filter(e -> !localOnly.contains(e.getKey()))
                    .map(e -> new FileChange(e.getKey(), e.getValue())).toList();
        } catch (Exception e) {
            throw new VersionException("读取未提交变更失败: project=" + projectId, e);
        }
    }

    public List<FileChange> diffNameStatus(long projectId, String fromRef, String toRef) {
        try (Repository repo = open(projectId); Git git = new Git(repo);
             RevWalk walk = new RevWalk(repo)) {
            ObjectId from = repo.resolve(fromRef);
            ObjectId to = repo.resolve(toRef);
            return diffEntries(repo, git, walk, from, to, null);
        } catch (Exception e) {
            throw new VersionException("读取变更清单失败: project=" + projectId, e);
        }
    }

    /**
     * 两个提交之间的 name-status 变更清单。{@code from} 为 null 时与空树比较——
     * 根提交没有父版本（形如 sha^ 的 ref resolve 不出来），必须让它自己的文件以
     * ADD 呈现，而不是静默返回空列表。{@code pathFilter} 为 null 表示不过滤。
     * 调用方负责仓库/walk 的生命周期（logForPath 会在一次打开里调很多轮）。
     */
    private List<FileChange> diffEntries(Repository repo, Git git, RevWalk walk,
                                         ObjectId from, ObjectId to, TreeFilter pathFilter)
            throws Exception {
        List<FileChange> out = new ArrayList<>();
        if (to == null) return out;

        AbstractTreeIterator fromTree;
        CanonicalTreeParser toTree = new CanonicalTreeParser();
        try (ObjectReader reader = repo.newObjectReader()) {
            if (from == null) {
                fromTree = new EmptyTreeIterator();
            } else {
                CanonicalTreeParser t = new CanonicalTreeParser();
                t.reset(reader, walk.parseCommit(from).getTree());
                fromTree = t;
            }
            toTree.reset(reader, walk.parseCommit(to).getTree());

            DiffCommand diff = git.diff().setOldTree(fromTree).setNewTree(toTree);
            if (pathFilter != null) diff.setPathFilter(pathFilter);
            for (DiffEntry d : diff.call()) {
                out.add(new FileChange(
                        d.getChangeType() == DiffEntry.ChangeType.DELETE
                                ? d.getOldPath() : d.getNewPath(),
                        switch (d.getChangeType()) {
                            case ADD, COPY -> FileChange.Type.ADD;
                            case DELETE -> FileChange.Type.DELETE;
                            case RENAME -> FileChange.Type.RENAME;
                            default -> FileChange.Type.MODIFY;
                        }));
            }
        }
        return out;
    }

    /** 取某一版里某个相对路径的完整字节；该版中不存在该文件时返回 null。 */
    public byte[] readBlobAtCommit(long projectId, String ref, String relPath) {
        try (Repository repo = open(projectId); RevWalk walk = new RevWalk(repo)) {
            ObjectId commitId = repo.resolve(ref);
            return blobAt(repo, walk, commitId, relPath);
        } catch (VersionException e) {
            throw e;
        } catch (Exception e) {
            throw new VersionException("读取历史文件失败: project=" + projectId, e);
        }
    }

    /** readBlobAtCommit 的内核，接收已打开的 Repository/RevWalk（abortMerge 会逐路径调很多轮）。 */
    private byte[] blobAt(Repository repo, RevWalk walk, ObjectId commitId, String relPath)
            throws IOException {
        if (commitId == null) return null;
        RevCommit commit = walk.parseCommit(commitId);
        ObjectLoader loader = loaderAt(repo, commit, relPath);
        if (loader == null) return null;
        var pointer = pointerAt(repo, commit, loader);
        long size = pointer == null ? loader.getSize() : pointer.size();
        if (size > MAX_BLOB_SIZE_BYTES) {
            throw VersionException.userFacing(com.checkba.service.LangText.of(
                    "这份文件超过 50MB，暂不支持内容对比；仍可恢复完整版本",
                    "This file exceeds 50MB and cannot be compared; its complete version can still be restored"));
        }
        try (InputStream in = contentStream(repo, loader, pointer)) {
            return in.readNBytes((int) size);
        }
    }

    private ObjectLoader loaderAt(Repository repo, RevCommit commit, String path) throws IOException {
        try (TreeWalk tree = TreeWalk.forPath(repo, path, commit.getTree())) {
            return tree == null ? null : repo.open(tree.getObjectId(0));
        }
    }

    private LocalVersionObjectStore.ObjectRef pointerAt(Repository repo, RevCommit commit, ObjectLoader loader)
            throws IOException {
        if (!hasObjectFormat(commit) || loader.getSize() > VersionObjectPointer.MAX_BYTES) return null;
        return VersionObjectPointer.parse(loader.getBytes(VersionObjectPointer.MAX_BYTES));
    }

    public static boolean hasObjectFormat(RevCommit commit) {
        return commit.getFullMessage().lines().anyMatch(OBJECT_FORMAT_TRAILER::equals);
    }

    private long projectIdOf(Repository repo) {
        String directory = repo.getDirectory().getName();
        if (!directory.matches("project-[0-9]+\\.git")) throw new VersionException("Invalid project repository");
        return Long.parseLong(directory.substring(8, directory.length() - 4));
    }

    private InputStream contentStream(Repository repo, ObjectLoader loader, LocalVersionObjectStore.ObjectRef pointer)
            throws IOException {
        if (pointer == null) return loader.openStream();
        long projectId = projectIdOf(repo);
        requireLocalObject(projectId, pointer);
        return objectStore.open(projectId, pointer.sha256());
    }

    /** Full content, streamed; the caller must close the stream. Null means the path is absent. */
    public InputStream openBlobAtCommit(long projectId, String ref, String path) {
        Repository repo = open(projectId);
        try (RevWalk walk = new RevWalk(repo)) {
            ObjectId id = repo.resolve(ref + "^{commit}");
            if (id == null) { repo.close(); return null; }
            RevCommit commit = walk.parseCommit(id);
            ObjectLoader loader = loaderAt(repo, commit, path);
            if (loader == null) { repo.close(); return null; }
            InputStream stream = contentStream(repo, loader, pointerAt(repo, commit, loader));
            return new java.io.FilterInputStream(stream) {
                @Override public void close() throws IOException {
                    try { super.close(); } finally { repo.close(); }
                }
            };
        } catch (Exception e) {
            repo.close();
            throw new VersionException("读取版本内容失败: project=" + projectId, e);
        }
    }

    /** -1 means absent; never reads the full file into memory. */
    public long blobSizeAtCommit(long projectId, String ref, String path) {
        try (Repository repo = open(projectId); RevWalk walk = new RevWalk(repo)) {
            ObjectId id = repo.resolve(ref + "^{commit}");
            if (id == null) return -1;
            RevCommit commit = walk.parseCommit(id);
            ObjectLoader loader = loaderAt(repo, commit, path);
            if (loader == null) return -1;
            var pointer = pointerAt(repo, commit, loader);
            return pointer == null ? loader.getSize() : pointer.size();
        } catch (IOException e) { throw new VersionException("读取版本大小失败", e); }
    }

    /** Atomic per-file restore, also supports pre-object-store Git blobs of any size. */
    private boolean localOnlyPointerAt(long projectId, String ref, String path) {
        var plans = objectPlans == null ? null : objectPlans.getIfAvailable();
        if (plans == null || !plans.hasLocalOnly(projectId)) return false;
        try (Repository repo = open(projectId); RevWalk walk = new RevWalk(repo)) {
            ObjectId id = repo.resolve(ref + "^{commit}");
            if (id == null) return false;
            RevCommit commit = walk.parseCommit(id);
            ObjectLoader loader = loaderAt(repo, commit, path);
            if (loader == null) return false;
            var pointer = pointerAt(repo, commit, loader);
            return pointer != null && declaredLocalOnly(projectId, pointer);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * C12：一个曾被声明「仅在本机」的对象后来到了案件库（共享人开了备份）：把 HEAD 里指向它、工作区里还没有的
     * 路径物化出来。只在主线上做；其余情况下一次落库照常带上。
     */
    /** Writes an object that arrived late into every HEAD path pointing at it; true when they are all on disk now. */
    public boolean materializeArrivedObject(long projectId, LocalVersionObjectStore.ObjectRef object) {
        try (Repository repo = open(projectId)) {
            if (repo.resolve("HEAD^{commit}") == null || !MAIN_BRANCH.equals(repo.getBranch())) return false;
            boolean all = true;
            // Every path that holds the object, not only the ones written now: if a refresh failed (index.lock held),
            // the record stays and the retry finds the file already there; it still needs its stat refreshed.
            List<String> verified = new ArrayList<>();
            for (var e : pointerPathsAt(repo, "HEAD").entrySet()) {
                if (!e.getValue().contains(object)) continue;
                Path target = workTree(projectId).resolve(e.getKey());
                if (!Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) copyBlobAtCommit(projectId, "HEAD", e.getKey(), target);
                all &= Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS);
                if (writtenAs(target, object)) verified.add(e.getKey());
            }
            refreshIndexStat(repo, verified);
            return all;
        } catch (IOException | RuntimeException e) {
            log.warn("物化后到的版本对象失败（下一次落库会补上）: project={}", projectId, e);
            return false;
        }
    }

    /** The bytes on disk are the arrived object (size, then SHA-256); only then may the index call the file clean. */
    private static boolean writtenAs(Path file, LocalVersionObjectStore.ObjectRef object) {
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) != object.size()) return false;
            try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                return LocalVersionObjectStore.fingerprint(in).equals(object);
            }
        } catch (IOException e) { return false; }
    }

    /**
     * The files just written were verified to be HEAD's content (see {@link #writtenAs}), but their index entries still carry the size and time of
     * the pointer stub the checkout wrote (and then removed) for the placeholder. Status trusts a size difference
     * without reading content, so the arrived recording showed as a 「修改」 unless the entry happened to be racily
     * smudged. Record the new file's stat, like {@code git update-index --refresh}, only where the index still
     * points at HEAD's blob.
     */
    private static void refreshIndexStat(Repository repo, List<String> paths) throws IOException {
        if (paths.isEmpty()) return;
        ObjectId head = repo.resolve("HEAD^{tree}");
        if (head == null) return;
        var index = repo.lockDirCache();
        try {
            var editor = index.editor();
            boolean any = false;
            for (String path : paths) {
                var entry = index.getEntry(path);
                if (entry == null || entry.getStage() != 0) continue;
                try (TreeWalk walk = TreeWalk.forPath(repo, path, head)) {
                    if (walk == null || !walk.getObjectId(0).equals(entry.getObjectId())) continue;
                }
                Path file = repo.getWorkTree().toPath().resolve(path);
                long size = Files.size(file);
                Instant modified = Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toInstant();
                editor.add(new org.eclipse.jgit.dircache.DirCacheEditor.PathEdit(path) {
                    @Override public void apply(org.eclipse.jgit.dircache.DirCacheEntry e) {
                        e.setLength(size); e.setLastModified(modified);
                    }
                });
                any = true;
            }
            if (any && !editor.commit()) throw new IOException("Index could not be refreshed");
        } finally { index.unlock(); }
    }

    public void copyBlobAtCommit(long projectId, String ref, String path, Path target) {
        Path work = workTree(projectId).toAbsolutePath().normalize();
        Path normalized = target.toAbsolutePath().normalize();
        if (!normalized.startsWith(work) || normalized.equals(work)) throw new VersionException("非法路径");
        if (isNestedProjectMetadata(work.relativize(normalized).toString().replace('\\', '/'))) return;
        try {
            for (Path parent = normalized.getParent(); parent != null && !parent.equals(work); parent = parent.getParent()) {
                if (Files.isSymbolicLink(parent)) throw new IOException("Restore directory is a symbolic link");
            }
            // C12：这一版里该路径指向一个「仅在共享人电脑上」的对象：不写文件，旧版本留下的旧字节也删掉，
            // 网页端不能把旧内容当成现在的版本展示（lane W 复核）。
            var declaredPointer = localOnlyPointerAt(projectId, ref, path);
            if (declaredPointer) { Files.deleteIfExists(normalized); return; }
            try (InputStream in = openBlobAtCommit(projectId, ref, path)) {
                if (in == null) { Files.deleteIfExists(normalized); return; }
                Files.createDirectories(normalized.getParent());
                Path temporary = Files.createTempFile(normalized.getParent(), ".awd-restore-", ".tmp");
                try {
                    Files.copy(in, temporary, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    try {
                        Files.move(temporary, normalized, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                        Files.move(temporary, normalized, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                } finally { Files.deleteIfExists(temporary); }
            }
        } catch (IOException e) { throw new VersionException("还原版本内容失败: " + path, e); }
    }

    /**
     * Points the index at {@code ref} without touching the worktree (git reset --mixed). Used after the server
     * materializes a received version: a stale index made pendingChanges fall back to a HEAD-vs-disk diff that
     * compares full media bytes against their pointers, so every large object read as a server edit.
     */
    public void resetIndexTo(long projectId, String ref) {
        try (Repository repo = open(projectId); Git git = new Git(repo)) {
            git.reset().setMode(ResetCommand.ResetType.MIXED).setRef(ref).call();
        } catch (Exception e) {
            throw new VersionException("更新版本索引失败: project=" + projectId, e);
        }
    }

    public List<LocalVersionObjectStore.ObjectRef> objectPointersAt(long projectId, String ref, boolean includeHistory) {
        try (Repository repo = open(projectId)) { return objectPointersAt(repo, ref, includeHistory); }
    }

    /**
     * C12：主线（含历史）里以大对象指针保存的文件路径，供「交稿前要开文件云端备份」的说明点名。
     * 最多 {@code limit} 个；读不出来返回空表（说明照常给，只是不点名）。
     */
    public List<String> objectPointerPaths(long projectId, String ref, boolean includeHistory, int limit) {
        return objectPointerPaths(projectId, ref, includeHistory, limit, o -> true);
    }

    /** Paths whose pointer passes {@code only} (e.g. objects the case library doesn't hold yet). */
    public List<String> objectPointerPaths(long projectId, String ref, boolean includeHistory, int limit,
                                           java.util.function.Predicate<LocalVersionObjectStore.ObjectRef> only) {
        java.util.LinkedHashSet<String> paths = new java.util.LinkedHashSet<>();
        try (Repository repo = open(projectId); RevWalk walk = new RevWalk(repo)) {
            ObjectId id = repo.resolve(ref + "^{commit}");
            if (id == null) return List.of();
            walk.markStart(walk.parseCommit(id));
            for (RevCommit commit : walk) {
                if (hasObjectFormat(commit)) {
                    try (TreeWalk tree = new TreeWalk(repo)) {
                        tree.addTree(commit.getTree());
                        tree.setRecursive(true);
                        while (tree.next() && paths.size() < limit) {
                            if (tree.getFileMode(0).getObjectType() != Constants.OBJ_BLOB) continue;
                            var pointer = pointerAt(repo, commit, repo.open(tree.getObjectId(0)));
                            if (pointer != null && only.test(pointer)) paths.add(tree.getPathString());
                        }
                    }
                }
                if (!includeHistory || paths.size() >= limit) break;
            }
        } catch (Exception e) {
            return List.of();
        }
        return new ArrayList<>(paths);
    }

    /** Also accepts an unaccepted receive-pack commit id. Only explicitly marked commits contain pointers. */
    public List<LocalVersionObjectStore.ObjectRef> objectPointersAt(Repository repo, String ref, boolean includeHistory) {
        try (RevWalk walk = new RevWalk(repo)) {
            ObjectId id = repo.resolve(ref + "^{commit}");
            if (id == null) return List.of();
            RevCommit tip = walk.parseCommit(id);
            walk.markStart(tip);
            Map<String, LocalVersionObjectStore.ObjectRef> objects = new LinkedHashMap<>();
            for (RevCommit commit : walk) {
                if (hasObjectFormat(commit)) {
                    try (TreeWalk tree = new TreeWalk(repo)) {
                        tree.addTree(commit.getTree());
                        tree.setRecursive(true);
                        while (tree.next()) {
                            if (tree.getFileMode(0).getObjectType() != Constants.OBJ_BLOB) continue;
                            ObjectLoader loader = repo.open(tree.getObjectId(0));
                            var pointer = pointerAt(repo, commit, loader);
                            if (pointer != null) {
                                var prior = objects.putIfAbsent(pointer.sha256(), pointer);
                                if (prior != null && prior.size() != pointer.size()) throw new IOException("Conflicting object sizes");
                            }
                        }
                    }
                }
                if (!includeHistory) break;
            }
            return List.copyOf(objects.values());
        } catch (IOException e) { throw new VersionException("读取版本对象索引失败", e); }
    }

    /** The project's own files, as version history sees them (dev-board#2792). */
    List<Path> projectFiles(long projectId) throws IOException {
        try (Repository repo = open(projectId)) {
            Path root = repo.getWorkTree().toPath();
            return filesOnDisk(repo).stream().map(root::resolve).toList();
        }
    }

    /** False for a file that is only in iCloud and would have to be downloaded first. */
    boolean isLocalFile(Path file) { return iCloudFileMaterializer.isLocal(file); }

    /** Where every version can be reached from: all branches, drafts and other refs, and HEAD. */
    List<String> historyTips(long projectId) throws IOException {
        Set<String> tips = new java.util.TreeSet<>();
        try (Repository repo = open(projectId); RevWalk walk = new RevWalk(repo)) {
            List<ObjectId> ids = new ArrayList<>();
            for (var ref : repo.getRefDatabase().getRefs()) if (ref.getObjectId() != null) ids.add(ref.getObjectId());
            ObjectId head = repo.resolve("HEAD");
            if (head != null) ids.add(head);
            for (ObjectId id : ids) {
                if (walk.peel(walk.parseAny(id)) instanceof RevCommit commit) tips.add(commit.name());
            }
        }
        return List.copyOf(tips);
    }

    /** Every stored object that a version reachable from {@code tips} needs. Fails when a version cannot be read. */
    List<LocalVersionObjectStore.ObjectRef> objectPointersFrom(long projectId, List<String> tips) throws IOException {
        Set<LocalVersionObjectStore.ObjectRef> objects = new LinkedHashSet<>();
        try (Repository repo = open(projectId); RevWalk walk = new RevWalk(repo)) {
            for (String tip : tips) walk.markStart(walk.parseCommit(ObjectId.fromString(tip)));
            Set<ObjectId> seen = new java.util.HashSet<>();   // most files are the same in most versions
            for (RevCommit commit : walk) {
                if (!hasObjectFormat(commit) || !seen.add(commit.getTree().getId())) continue;
                try (TreeWalk tree = new TreeWalk(repo)) {
                    tree.addTree(commit.getTree());
                    tree.setRecursive(true);
                    while (tree.next()) {
                        if (tree.getFileMode(0).getObjectType() != Constants.OBJ_BLOB || !seen.add(tree.getObjectId(0))) continue;
                        var pointer = pointerAt(repo, commit, repo.open(tree.getObjectId(0)));
                        if (pointer != null) objects.add(pointer);
                    }
                }
            }
        }
        return List.copyOf(objects);
    }

    private Map<String, Set<LocalVersionObjectStore.ObjectRef>> pointerPathsAt(Repository repo, String ref) throws IOException {
        Map<String, Set<LocalVersionObjectStore.ObjectRef>> paths = new LinkedHashMap<>();
        try (RevWalk walk = new RevWalk(repo)) {
            ObjectId id = repo.resolve(ref + "^{commit}");
            if (id == null) return paths;
            RevCommit commit = walk.parseCommit(id);
            if (!hasObjectFormat(commit)) return paths;
            try (TreeWalk tree = new TreeWalk(repo)) {
                tree.addTree(commit.getTree());
                tree.setRecursive(true);
                while (tree.next()) {
                    if (tree.getFileMode(0).getObjectType() != Constants.OBJ_BLOB) continue;
                    var pointer = pointerAt(repo, commit, repo.open(tree.getObjectId(0)));
                    if (pointer != null) paths.put(tree.getPathString(), new LinkedHashSet<>(Set.of(pointer)));
                }
            }
        }
        return paths;
    }

    private void requireLocalObject(long projectId, LocalVersionObjectStore.ObjectRef object) throws IOException {
        try { objectStore.verify(projectId, object); }
        catch (IOException unavailable) {
            var backup = versionBackupProvider == null ? null : versionBackupProvider.getIfAvailable();
            if (backup == null) throw unavailable;
            Runnable restore = () -> {
                try {
                    backup.restoreVersionObject(projectId, object);
                    objectStore.verify(projectId, object);
                } catch (IOException e) { throw new java.io.UncheckedIOException(e); }
            };
            var sessions = workSessionProvider == null ? null : workSessionProvider.getIfAvailable();
            try {
                if (sessions == null) restore.run();
                else sessions.runLocked(projectId, restore);
            } catch (java.io.UncheckedIOException e) { throw e.getCause(); }
        }
    }

    /** Remove only application metadata from the index; never touch the working files. */
    private void removeNestedMetadataFromIndex(Repository repo) throws IOException {
        var index = repo.lockDirCache();
        try {
            var editor = index.editor();
            for (int i = 0; i < index.getEntryCount(); i++) {
                String path = index.getEntry(i).getPathString();
                if (isNestedProjectMetadata(path)) {
                    editor.add(new org.eclipse.jgit.dircache.DirCacheEditor.DeletePath(path));
                }
            }
            editor.commit();
        } finally { index.unlock(); }
    }

    /**
     * Append a metadata-only migration to a local branch before checkout. Merely excluding
     * paths on the next commit is too late: opening a work session first checks out a branch.
     * Old commits remain intact, and no child metadata is ever removed from the working tree.
     */
    private void migrateNestedMetadataBranch(Repository repo, String name) throws IOException {
        Ref ref = repo.findRef(name);
        if (ref == null || ref.getObjectId() == null) return;
        ref = ref.getLeaf();
        if (!ref.getName().startsWith(Constants.R_HEADS)) return;
        boolean current = ref.getName().equals(repo.getFullBranch());
        try (RevWalk walk = new RevWalk(repo); TreeWalk tree = new TreeWalk(repo)) {
            RevCommit previous = walk.parseCommit(ref.getObjectId());
            tree.addTree(previous.getTree());
            tree.setRecursive(true);
            var filtered = org.eclipse.jgit.dircache.DirCache.newInCore();
            var builder = filtered.builder();
            boolean removed = false;
            while (tree.next()) {
                if (isNestedProjectMetadata(tree.getPathString())) {
                    removed = true;
                    continue;
                }
                var entry = new org.eclipse.jgit.dircache.DirCacheEntry(tree.getPathString());
                entry.setFileMode(tree.getFileMode(0));
                entry.setObjectId(tree.getObjectId(0));
                builder.add(entry);
            }
            builder.finish();
            if (removed) {
                try (var inserter = repo.newObjectInserter()) {
                    var commit = new org.eclipse.jgit.lib.CommitBuilder();
                    commit.setTreeId(filtered.writeTree(inserter));
                    commit.setParentId(previous);
                    var author = new org.eclipse.jgit.lib.PersonIdent(com.checkba.brand.BrandConfig.get().name(), "system@aiworkdeck.local");
                    commit.setAuthor(author);
                    commit.setCommitter(author);
                    commit.setMessage("整理项目记录\n\nX-AWD-Kind: auto\n"
                            + (hasObjectFormat(previous) ? OBJECT_FORMAT_TRAILER : ""));
                    ObjectId migrated = inserter.insert(commit);
                    inserter.flush();
                    var update = repo.updateRef(ref.getName());
                    update.setExpectedOldObjectId(previous);
                    update.setNewObjectId(migrated);
                    var result = update.update();
                    if (result != org.eclipse.jgit.lib.RefUpdate.Result.FAST_FORWARD
                            && result != org.eclipse.jgit.lib.RefUpdate.Result.NO_CHANGE) {
                        throw new IOException("Cannot migrate nested project metadata: " + result);
                    }
                }
            }
            if (current) removeNestedMetadataFromIndex(repo);
        }
    }

    static boolean isNestedProjectMetadata(String path) {
        return path.contains("/.awd/") || path.endsWith("/.awd");
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<com.checkba.version.cloud.ProjectObjectPlanService> objectPlans;

    /** C12：版本对象占用里减去已完成的免费对象——配额、账单与仓库大小展示同一口径（lane W 复核）。 */
    public long billableObjectBytes(long projectId) throws IOException {
        long usage = objectStore.usageBytes(projectId);
        var plans = objectPlans == null ? null : objectPlans.getIfAvailable();
        return plans == null ? usage : Math.max(0, usage - plans.completedFreeBytes(projectId));
    }

    /** C12：HEAD 里指向这些对象（sha256）的路径——服务端工作区里免费对象的那份副本不计费。 */
    public Set<String> headPathsPointingTo(long projectId, Set<String> sha256s) {
        if (sha256s == null || sha256s.isEmpty()) return Set.of();
        Set<String> out = new LinkedHashSet<>();
        try (Repository repo = open(projectId)) {
            if (repo.resolve("HEAD^{commit}") == null) return Set.of();
            for (var e : pointerPathsAt(repo, "HEAD").entrySet())
                if (e.getValue().stream().anyMatch(o -> sha256s.contains(o.sha256()))) out.add(e.getKey());
        } catch (IOException | RuntimeException e) {
            return Set.of();
        }
        return out;
    }

    /**
     * C12 (lane C step 2): checkout / merge / reset materialize every pointer at the target, but an object the
     * sharer declared local-only never arrives, so the smudge threw 「Version object is unavailable」 halfway through
     * and left the worktree half-applied. Leave those out of the materialize set, then remove the pointer stub the
     * checkout wrote in their place: the path stays absent (the tree shows the placeholder, status skips it).
     */
    private <T> T materializingExceptLocalOnly(Repository repo, Map<String, Set<LocalVersionObjectStore.ObjectRef>> paths,
                                               VersionObjectFilters.Action<T> action) throws Exception {
        var plans = objectPlans == null ? null : objectPlans.getIfAvailable();
        long projectId = projectIdOf(repo);
        if (plans == null || !plans.hasLocalOnly(projectId)) return VersionObjectFilters.materializing(repo, paths, action);
        Map<String, Set<LocalVersionObjectStore.ObjectRef>> fetch = new LinkedHashMap<>();
        Map<String, Set<LocalVersionObjectStore.ObjectRef>> localOnly = new LinkedHashMap<>();
        paths.forEach((path, refs) -> {
            for (var ref : refs) {
                (declaredLocalOnly(projectId, ref) ? localOnly : fetch).computeIfAbsent(path, k -> new LinkedHashSet<>()).add(ref);
            }
        });
        T result = VersionObjectFilters.materializing(repo, fetch, action);
        Path work = repo.getWorkTree().toPath();
        for (var e : localOnly.entrySet()) {
            Path file = work.resolve(e.getKey());
            if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS) || Files.size(file) > VersionObjectPointer.MAX_BYTES) continue;
            var pointer = VersionObjectPointer.parse(Files.readAllBytes(file));
            if (pointer != null && e.getValue().contains(pointer)) Files.delete(file);
        }
        return result;
    }

    /** C12：这个对象不在本机/案件库，而是共享人声明了「仅在本机」（大小一致）。 */
    boolean declaredLocalOnly(long projectId, LocalVersionObjectStore.ObjectRef object) {
        var plans = objectPlans == null ? null : objectPlans.getIfAvailable();
        if (plans == null || !plans.hasLocalOnly(projectId) || !plans.isDeclaredLocalOnly(projectId, object)) return false;
        // W note: never hash large objects on every status call — presence with the right size is enough here
        try {
            Path stored = objectStore.path(projectId, object.sha256());
            return !(Files.isRegularFile(stored, java.nio.file.LinkOption.NOFOLLOW_LINKS) && Files.size(stored) == object.size());
        } catch (IOException | RuntimeException e) { return true; }
    }

    /**
     * C12（lane W 复核）：HEAD 里那些对象被声明为「仅在共享人电脑上」、因而工作区里本就没有的路径。
     * 状态与暂存都要跳过它们——否则工作区缺文件会被当成删除，push 前的自动存档把它从历史里删掉，
     * 或者每次 push 前都多出一笔空的自动存档（#1761 那种被拒）。没有任何声明的案卷直接返回空集。
     */
    Set<String> localOnlyMissingPaths(Repository repo) {
        long projectId;
        try { projectId = projectIdOf(repo); } catch (RuntimeException e) { return Set.of(); }
        var plans = objectPlans == null ? null : objectPlans.getIfAvailable();
        if (plans == null || !plans.hasLocalOnly(projectId)) return Set.of();
        Set<String> out = new LinkedHashSet<>();
        try {
            if (repo.resolve("HEAD^{commit}") == null) return Set.of();
            for (var e : pointerPathsAt(repo, "HEAD").entrySet()) {
                if (Files.exists(repo.getWorkTree().toPath().resolve(e.getKey()), java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
                // A colleague's placeholder: the record, not the cache, decides — the object may already be cached
                // while the file is not written yet (lane C r2: that gap became an automatic 「删除」 of the sharer's
                // evidence). The sharer's own file is real: deleting it is still recorded.
                if (!e.getValue().isEmpty() && e.getValue().stream().allMatch(o -> declaredLocalOnly(projectId, o)
                        || plans.declaration(projectId, o).map(r -> !Boolean.TRUE.equals(r.getMine())).orElse(false))) out.add(e.getKey());
            }
        } catch (IOException e) {
            return Set.of();
        }
        return out;
    }

    /** Explicit restore only: validate old manifests and recover objects before worktree mutation. */
    public void requireObjectsAt(Repository repo, String ref) {
        try {
            // Older versions may have tracked a child project's metadata before nesting was
            // supported. Keep that history readable, but do not let checkout overwrite it.
            try (RevWalk walk = new RevWalk(repo)) {
                ObjectId id = repo.resolve(ref);
                if (id != null) {
                    try (TreeWalk tree = new TreeWalk(repo)) {
                        tree.addTree(walk.parseCommit(id).getTree());
                        tree.setRecursive(true);
                        while (tree.next()) {
                            if (isNestedProjectMetadata(tree.getPathString())) {
                                throw VersionException.userFacing(com.checkba.service.LangText.of(
                                        "这份旧版本包含子文件夹的项目记录，无法直接恢复；请从版本记录中打开所需文件另存",
                                        "This older version contains a nested folder's project metadata. Open the needed files from version history and save a copy instead"));
                            }
                        }
                    }
                }
            }
            for (var object : objectPointersAt(repo, ref, false)) {
                // C12：被声明为「仅在共享人电脑上」的对象不算缺失（物化时跳过，见 copyBlobAtCommit）
                if (declaredLocalOnly(projectIdOf(repo), object)) continue;
                requireLocalObject(projectIdOf(repo), object);
            }
        } catch (IOException e) {
            throw VersionException.userFacing(com.checkba.service.LangText.of(
                    "这份版本的文件内容尚未完整保存在本机，请完成同步后重试；当前文件未被替换",
                    "This version's files are not available locally. Complete synchronization before retrying; current files were not replaced"));
        }
    }

    public void requireObjectsAt(long projectId, String ref) {
        try (Repository repo = open(projectId)) { requireObjectsAt(repo, ref); }
    }

    private static final String MAIN_BRANCH = "master";

    public String mainBranch() { return MAIN_BRANCH; }

    /** 解析 ref 为完整 sha；不存在返回 null（不抛异常，调用方自己判断）。 */
    public String resolveRef(long projectId, String ref) {
        try (Repository repo = open(projectId)) {
            ObjectId id = repo.resolve(ref);
            return id == null ? null : id.getName();
        } catch (Exception e) {
            throw new VersionException("解析版本失败: project=" + projectId + " ref=" + ref, e);
        }
    }

    /**
     * 这个引用/sha 是不是真的指向本仓库里存在的一次提交。
     *
     * <p>为什么不能用 {@link #resolveRef} 代替：JGit 的 {@code Repository.resolve} 对一个
     * **格式合法但库里根本没有**的完整 sha 会原样把 ObjectId 还给你（它只做解析，
     * 不做存在性检查），要等到拿它去 diff 才炸成技术档异常。所以「这一版在不在」
     * 必须单独问一次——「对比这两版」的两个入参是律师自己选的，
     * 找不到就该说人话，不能掉进通用的「操作失败」。
     *
     * <p>缺对象/类型不对一律回 false；其余异常照常上抛（那是仓库本身出问题，
     * 不该被说成「找不到这一版」）。
     */
    public boolean commitExists(long projectId, String ref) {
        if (ref == null || ref.isBlank()) return false;
        try (Repository repo = open(projectId); RevWalk walk = new RevWalk(repo)) {
            ObjectId id = repo.resolve(ref);
            if (id == null) return false;
            walk.parseCommit(id);
            return true;
        } catch (org.eclipse.jgit.errors.MissingObjectException
                 | org.eclipse.jgit.errors.IncorrectObjectTypeException e) {
            return false;
        } catch (Exception e) {
            throw new VersionException("检查版本是否存在失败: project=" + projectId + " ref=" + ref, e);
        }
    }

    public void createBranch(long projectId, String name, String startPointRef) {
        try (Repository repo = open(projectId); Git git = new Git(repo)) {
            migrateNestedMetadataBranch(repo, startPointRef);
            git.branchCreate()
               .setName(name)
               .setStartPoint(startPointRef)
               .setUpstreamMode(CreateBranchCommand.SetupUpstreamMode.NOTRACK)
               .call();
        } catch (Exception e) {
            throw new VersionException("创建分支失败: " + name, e);
        }
    }

    public void checkoutBranch(long projectId, String name) {
        try (Repository repo = open(projectId); Git git = new Git(repo)) {
            migrateNestedMetadataBranch(repo, "HEAD");
            migrateNestedMetadataBranch(repo, name);
            requireObjectsAt(repo, "HEAD");
            requireObjectsAt(repo, name);
            materializingExceptLocalOnly(repo, pointerPathsAt(repo, name),
                    () -> git.checkout().setName(name).call());
        } catch (VersionException e) {
            throw e;
        } catch (Exception e) {
            throw new VersionException("切换分支失败: " + name, e);
        }
    }

    public String currentBranch(long projectId) {
        try (Repository repo = open(projectId)) {
            return repo.getBranch();
        } catch (Exception e) {
            throw new VersionException("读取当前分支失败: project=" + projectId, e);
        }
    }

    public List<String> listBranches(long projectId) {
        List<String> out = new ArrayList<>();
        try (Repository repo = open(projectId); Git git = new Git(repo)) {
            for (Ref r : git.branchList().call()) {
                out.add(Repository.shortenRefName(r.getName()));
            }
            return out;
        } catch (Exception e) {
            throw new VersionException("读取分支列表失败: project=" + projectId, e);
        }
    }

    public void deleteBranch(long projectId, String name, boolean force) {
        try (Repository repo = open(projectId); Git git = new Git(repo)) {
            git.branchDelete().setBranchNames(name).setForce(force).call();
        } catch (Exception e) {
            throw new VersionException("删除分支失败: " + name, e);
        }
    }

    /**
     * 把 branchName 合并进当前分支。
     * 冲突时把工作区硬重置回合并前的 HEAD——spec 第七节要求合并失败后两份稿件都还在，
     * 稿件分支本身未被触碰，所以只需还原当前分支的工作区。
     *
     * 强制禁用快进（setFastForward(NO_FF)）：单人场景下主线在工作期间几乎不变，
     * 合并默认就是可快进的——而快进只挪 ref，不产生提交，调用方传入的 message
     * （标题 + kind=session 尾注）会无处可去，时间线上就出不来这个工作段的命名
     * 节点。禁用快进后，任何真实的合并都会走「产生合并提交」这条路径，工作段
     * 永远有自己的节点。这正是 git --no-ff 的用途。
     *
     * JGit 的 MergeCommand 没有 setAuthor/setCommitter，真正产生新提交的三方合并
     * 如果让 setCommit(true) 自动建提交，作者会退化成 new PersonIdent(repo)——
     * 读不到 git config 时再退化成 JVM user.name，署名就不是操作者本人了。
     * 这里改用 setCommit(false)：JGit 只把合并结果准备到工作区/索引，MERGE_HEAD
     * 仍留在磁盘上；随后手工调用 git.commit() 并显式 setAuthor，JGit 的
     * CommitCommand 会从 MERGE_HEAD 读出另一父提交、连同当前 HEAD 一起写成
     * 双亲的合并提交，提交后自动清理 MERGE_HEAD/MERGE_MSG。
     * 「已是最新」（ALREADY_UP_TO_DATE，工作段期间主线和分支都没有任何新提交）
     * 不受 setCommit(false) 影响——JGit 内部这条路径完全绕开 commit 标志，
     * 不产生新提交，此处直接沿用 JGit 给出的结果，不必也不应手工再建提交。
     */
    public MergeOutcome merge(long projectId, String branchName, String message,
                              String authorName, String authorEmail) {
        return mergeCore(projectId, branchName, message, authorName, authorEmail, true, true);
    }

    /**
     * 与 {@link #merge} 同形（NO_FF、setCommit(false)、干净路径手工署名提交），
     * 唯一区别：冲突时**不** reset——仓库留在 MERGING 态，索引记录冲突路径，
     * 供上层三选一（{@link #abortMerge} 无损中止 / 手工裁决后 {@link #commitMergeResolution}
     * 产出双亲裁决提交）。干净路径与 merge() 完全等价，行为不应分叉，两者共用
     * {@link #mergeCore}，仅冲突时是否 reset --hard 这一个开关不同。
     */
    public MergeOutcome mergeKeepingConflicts(long projectId, String branchName, String message,
                                              String authorName, String authorEmail) {
        return mergeCore(projectId, branchName, message, authorName, authorEmail, false, true);
    }

    /**
     * 与 {@link #mergeKeepingConflicts} 同形（NO_FF、冲突时不 reset），唯一区别：
     * **干净合并也不提交**，仓库停在 MERGED_NOT_COMMITTED（JGit 探针实证：对应的
     * {@code RepositoryState} 是 {@code MERGING_RESOLVED}，{@link #repositoryMerging}
     * 覆盖得到，MERGE_HEAD 仍在磁盘上），{@code mergeSha} 返回 null，由调用方在
     * 补齐工作区内容后用 {@link #commitMergeResolution} 落成同一个双亲提交。
     *
     * 存在的理由：采纳一稿的干净路径与冲突路径必须以同一种方式提交。让干净路径
     * 自动提交，落库的 {@code .awd/tree.json} 就是 Git 对两份 JSON 做的文本合并，
     * 而数据库随后才被清单并集改写——已提交的清单与数据库当场分叉，而且分叉不会
     * 有任何提交去弥合。不提交，就能让「先按数据库算出清单、再连同裁决结果一起
     * 收进采纳提交」这一条路同时服务两种情况。
     *
     * 「已是最新」（ALREADY_UP_TO_DATE）例外：JGit 这条路径根本不进入合并流程，
     * 不留 MERGE_HEAD、状态是 SAFE（探针实证），无从「稍后提交」——照旧返回它给出的
     * newHead 作为 mergeSha，调用方据此知道这里没有待提交的合并。
     */
    public MergeOutcome mergeNoCommit(long projectId, String branchName, String message,
                                      String authorName, String authorEmail) {
        return mergeCore(projectId, branchName, message, authorName, authorEmail, false, false);
    }

    /**
     * merge()/mergeKeepingConflicts()/mergeNoCommit() 共用的核心逻辑，两个开关：
     * resetOnConflict 为 true 对应 merge() 的「失败即还原」，为 false 对应保留
     * MERGING 态待裁决；commitOnClean 为 true 表示干净合并当场手工署名提交，
     * 为 false 表示留在 MERGED_NOT_COMMITTED 交给调用方（见 {@link #mergeNoCommit}）。
     */
    private MergeOutcome mergeCore(long projectId, String branchName, String message,
                                   String authorName, String authorEmail,
                                   boolean resetOnConflict, boolean commitOnClean) {
        try (Repository repo = open(projectId); Git git = new Git(repo)) {
            migrateNestedMetadataBranch(repo, "HEAD");
            migrateNestedMetadataBranch(repo, branchName);
            ObjectId target = repo.resolve(branchName);
            if (target == null) throw new VersionException("分支不存在: " + branchName);

            requireObjectsAt(repo, "HEAD");
            requireObjectsAt(repo, branchName);
            String fullMessage = message + "\n\n" + KIND_TRAILER + "session\n" + OBJECT_FORMAT_TRAILER;
            Map<String, Set<LocalVersionObjectStore.ObjectRef>> materialized = pointerPathsAt(repo, "HEAD");
            pointerPathsAt(repo, branchName).forEach((path, refs) -> materialized.computeIfAbsent(path, p -> new LinkedHashSet<>()).addAll(refs));
            MergeResult r = materializingExceptLocalOnly(repo, materialized, () -> git.merge()
                    .include(target)
                    .setMessage(fullMessage)
                    .setFastForward(MergeCommand.FastForwardMode.NO_FF)
                    .setCommit(false)
                    .call());

            MergeResult.MergeStatus st = r.getMergeStatus();
            if (st.isSuccessful()) {
                String mergeSha;
                if (st == MergeResult.MergeStatus.ALREADY_UP_TO_DATE) {
                    mergeSha = r.getNewHead() == null ? null : r.getNewHead().getName();
                } else if (commitOnClean) {
                    // Merge already populated the index. Re-adding the whole tree would
                    // re-filter unchanged legacy blobs while holding the project save lock.
                    stageAll(git, git.status().call());
                    RevCommit mergeCommit = git.commit()
                            .setMessage(fullMessage)
                            .setAuthor(authorName, authorEmail)
                            .setCommitter(authorName, authorEmail)
                            .call();
                    mergeSha = mergeCommit.getName();
                } else {
                    mergeSha = null; // MERGED_NOT_COMMITTED，等调用方提交
                }
                return new MergeOutcome(true, false, Collections.emptyList(), mergeSha);
            }

            List<String> conflicts = r.getConflicts() == null
                    ? Collections.emptyList()
                    : new ArrayList<>(r.getConflicts().keySet());
            if (resetOnConflict) {
                materializingExceptLocalOnly(repo, pointerPathsAt(repo, "HEAD"),
                        () -> git.reset().setMode(ResetCommand.ResetType.HARD).setRef("HEAD").call());
            } else {
                // C28: JGit writes <<<<<<< markers into the conflicting files. The lawyer may open them in Word or
                // Finder while choosing, so put back the pre-merge (HEAD) bytes; the conflict stays in the index and
                // every choice is copied from the two commits (applyResolution), never read from this file.
                Path work = workTree(projectId);
                for (String p : conflicts) copyBlobAtCommit(projectId, "HEAD", p, work.resolve(p));
            }
            return new MergeOutcome(false, false, conflicts, null);
        } catch (VersionException e) {
            throw e;
        } catch (Exception e) {
            throw new VersionException("合并失败: " + branchName, e);
        }
    }

    /** 仓库是否处于保留冲突态的合并中（MERGING）或冲突已全部标记解决但尚未提交（MERGING_RESOLVED）。 */
    public boolean repositoryMerging(long projectId) {
        try (Repository repo = open(projectId)) {
            RepositoryState st = repo.getRepositoryState();
            return st == RepositoryState.MERGING || st == RepositoryState.MERGING_RESOLVED;
        } catch (Exception e) {
            throw new VersionException("读取仓库状态失败: project=" + projectId, e);
        }
    }

    /**
     * 索引里仍带着冲突标记的路径，排序后返回；不在合并中时是空列表。
     *
     * 与 {@code MergeOutcome.conflictingPaths()} 的区别是它可以在任何时候重新读出来——
     * 合并冲突留在磁盘上（MERGING 态），进程重启、律师关掉页面再回来，都要能重新问出
     * 「还有哪些文件等着做选择」。只读：这里用 status 而不是 pendingChanges，不做任何 add。
     */
    public List<String> conflictingPaths(long projectId) {
        try (Repository repo = open(projectId); Git git = new Git(repo)) {
            return git.status().call().getConflicting().stream().sorted().toList();
        } catch (Exception e) {
            throw new VersionException("读取冲突文件失败: project=" + projectId, e);
        }
    }

    /** MERGING 态下另一父提交（被合并分支的 tip）的 sha；不在合并中时返回 null。 */
    public String mergeHeadRef(long projectId) {
        try (Repository repo = open(projectId)) {
            ObjectId id = repo.resolve("MERGE_HEAD");
            return id == null ? null : id.getName();
        } catch (Exception e) {
            throw new VersionException("读取合并头失败: project=" + projectId, e);
        }
    }

    /**
     * 无损中止一次保留冲突态的合并：把**这次合并触及的那些路径**还原成 HEAD 的样子，
     * 然后清掉合并态（MERGE_HEAD/MERGE_MSG），RepositoryState 回到 SAFE。只还原文件，
     * 不碰任何提交——历史永不重写。
     *
     * 刻意**不用** {@code reset --hard HEAD}：裁决窗口期版本捕获整体关闭（见
     * {@link WorkSessionService#onChangeSignal} 的 MERGING 守卫），律师在这期间对**别的**
     * 文件做的编辑只在磁盘上、一笔都没进历史；全树 reset 会把它们连根销毁，而按钮旁边
     * 的提示还写着「你的两份稿件都还在」。这里只处理「冲突路径 ∪ HEAD↔MERGE_HEAD 的
     * 差异」——正是合并自己写进工作区的那些文件，窗口外的编辑分毫不动。
     *
     * 三步：索引按这些路径重置回 HEAD（清掉冲突暂存记录）→ 逐路径把 HEAD 的字节写回
     * 工作区（HEAD 里没有的、也就是稿独有的新增文件，从磁盘删掉）→ 清 MERGE_HEAD/
     * MERGE_MSG。非 MERGING/MERGING_RESOLVED 态调用是真正的 no-op（先查 RepositoryState
     * 直接 return）——崩溃恢复路径可能在任意状态下盲调此方法。
     */
    public void abortMerge(long projectId) {
        try (Repository repo = open(projectId); Git git = new Git(repo);
             RevWalk walk = new RevWalk(repo)) {
            RepositoryState st = repo.getRepositoryState();
            if (st != RepositoryState.MERGING && st != RepositoryState.MERGING_RESOLVED) return;

            ObjectId head = repo.resolve(Constants.HEAD);
            ObjectId mergeHead = repo.resolve(Constants.MERGE_HEAD);

            LinkedHashSet<String> paths = new LinkedHashSet<>(git.status().call().getConflicting());
            if (mergeHead != null) {
                for (FileChange c : diffEntries(repo, git, walk, head, mergeHead, null)) {
                    paths.add(c.path());
                }
            }

            if (!paths.isEmpty()) {
                requireObjectsAt(repo, "HEAD");
                ResetCommand reset = git.reset().setRef(Constants.HEAD);
                for (String p : paths) reset.addPath(p);
                reset.call();

                Path work = workTree(projectId);
                for (String p : paths) {
                    Path target = work.resolve(p);
                    copyBlobAtCommit(projectId, "HEAD", p, target);
                }
            }

            repo.writeMergeCommitMsg(null);
            repo.writeMergeHeads(null);
        } catch (Exception e) {
            throw new VersionException("中止合并失败: project=" + projectId, e);
        }
    }

    /**
     * 冲突裁决后提交：MERGING/MERGING_RESOLVED 态下把工作区（律师裁决后的最终内容）
     * 整体 add（含 update，覆盖被裁决删除的路径）后手工署名提交。MERGE_HEAD 仍在
     * 磁盘上，JGit 的 CommitCommand 会自动读出它作为第二父提交、连同当前 HEAD 一起
     * 写成双亲的合并提交（第 1 期 Task 4 修署名时已验证过的机制，见 {@link #merge}）。
     * 提交后 JGit 自动清理 MERGE_HEAD/MERGE_MSG，RepositoryState 回到 SAFE。
     * 非 MERGING 态调用是编程错误（没有可裁决的合并），抛技术档异常。
     */
    public String commitMergeResolution(long projectId, String message,
                                        String authorName, String authorEmail) {
        return commitMergeResolution(projectId, message, null, authorName, authorEmail);
    }

    /**
     * 带裁决清单的版本（spec 2026-09-14 §2.2）：{@code resolutions} 是
     * {@code path → MAIN|DRAFT|BOTH}，非空时追加 {@link #RESOLUTIONS_TRAILER} 尾注。
     * 值用字符串而不是 {@code WorkSessionService.Resolution}：本类只认识 Git 概念，
     * 反向依赖业务层会把两个类缠成一个环。
     */
    public String commitMergeResolution(long projectId, String message,
                                        Map<String, String> resolutions,
                                        String authorName, String authorEmail) {
        return commitMergeResolution(projectId, message, resolutions, null, null,
                authorName, authorEmail);
    }

    /**
     * 三方合并那一档（spec 2026-09-14 §4.6）：在裁决清单之外再记下
     * <b>这一次是在哪个语境里裁决的</b>（{@code mergeContext} ∈ {@code adopt|cloud|session-end}）
     * 与 <b>哪些文件是逐处合并的</b>（{@code merges}）。
     *
     * <p>语境这一行是所有裁决提交都写的，包括这一版只有整份三选一的：裁决尾注里只有裸的
     * MAIN/DRAFT，同一个标签在三语境里指向的物理侧完全不同（方向表见 version-control.md），
     * 没有它，提交历史只能把「留了你这边」猜着写，结束工作撞车那一档会把话说反。
     * 语境值不在三个之内时只记一条 warn 并跳过这一行——**不为一行说明把律师的裁决提交打回去**，
     * 裁决窗口里提交失败的代价比少一行尾注大得多。
     */
    public String commitMergeResolution(long projectId, String message,
                                        Map<String, String> resolutions,
                                        List<MergeRecord> merges, String mergeContext,
                                        String authorName, String authorEmail) {
        try (Repository repo = open(projectId); Git git = new Git(repo)) {
            RepositoryState st = repo.getRepositoryState();
            if (st != RepositoryState.MERGING && st != RepositoryState.MERGING_RESOLVED) {
                throw new VersionException("当前不在合并冲突状态: project=" + projectId);
            }
            // 这一次裁决动了哪些路径——要在 add 之前问，add 完索引就干净了。
            // 同时复用为增量暂存候选；读不到时保留原全量暂存兜底，不阻断裁决提交。
            Set<String> touched = new LinkedHashSet<>();
            Status before = null;
            try {
                before = git.status().call();
                touched.addAll(before.getConflicting());
                touched.addAll(before.getModified());
                touched.addAll(before.getChanged());
                touched.addAll(before.getUntracked());
                touched.addAll(before.getAdded());
            } catch (Exception e) {
                log.debug("裁决提交前读工作区状态失败（回退全量暂存，跳过溯源预算）: project={}", projectId, e);
            }

            stageAll(git, before);

            String fullMessage = message + "\n\n" + KIND_TRAILER + "session\n" + OBJECT_FORMAT_TRAILER;
            String resolutionLine = resolutionsTrailerValue(resolutions);
            if (resolutionLine != null) {
                fullMessage = fullMessage + "\n" + RESOLUTIONS_TRAILER + resolutionLine;
            }
            if (mergeContext != null && !mergeContext.isBlank()) {
                if (MERGE_CONTEXTS.contains(mergeContext.trim())) {
                    fullMessage = fullMessage + "\n" + MERGE_CONTEXT_TRAILER + mergeContext.trim();
                } else {
                    log.warn("未知的裁决语境，这一版不写语境尾注: project={} ctx={}", projectId, mergeContext);
                }
            }
            String mergesLine = mergesTrailerValue(merges);
            if (mergesLine != null) {
                fullMessage = fullMessage + "\n" + MERGES_TRAILER + mergesLine;
            }
            RevCommit c = git.commit()
                    .setMessage(fullMessage)
                    .setAuthor(authorName, authorEmail)
                    .setCommitter(authorName, authorEmail)
                    .call();
            precomputeProvenance(projectId, c.getName(), touched);
            return c.getName();
        } catch (VersionException e) {
            throw e;
        } catch (Exception e) {
            throw new VersionException("裁决提交失败: project=" + projectId, e);
        }
    }

    private static final String MILESTONE_TAG_PREFIX = "refs/tags/awd/milestone/";

    /** 标记重要版本：附注标签，名字放 tag message。同一版本重打则覆盖旧名。 */
    public void tagMilestone(long projectId, String sha, String name) {
        try (Repository repo = open(projectId); Git git = new Git(repo);
             RevWalk walk = new RevWalk(repo)) {
            ObjectId id = repo.resolve(sha);
            // 律师点的是时间线上的节点，正常不会不存在；真出现（并发 GC/脏客户端）
            // 时这句话对他有意义、也不含任何内部标识，走 userFacing 直接回显。
            if (id == null) throw VersionException.userFacing(com.checkba.service.LangText.of("这一版已经不存在了", "This version no longer exists"));
            git.tag()
               .setObjectId(walk.parseCommit(id))
               .setName("awd/milestone/" + sha.substring(0, Math.min(12, sha.length())))
               .setMessage(name)
               .setAnnotated(true)
               .setForceUpdate(true)
               .call();
        } catch (VersionException e) { throw e; }
        catch (Exception e) { throw new VersionException("标记重要版本失败", e); }
    }

    /** 全部重要版本：完整 sha → 里程碑名。 */
    public Map<String, String> listMilestones(long projectId) {
        try (Repository repo = open(projectId)) {
            return milestonesIn(repo);
        } catch (Exception e) {
            throw new VersionException("读取重要版本失败: project=" + projectId, e);
        }
    }

    /**
     * 按 sha 成批取版本记录（一次开仓库读完）。逐段溯源要把几十个 sha 翻成
     * 「谁 · 哪一天 · 那一版叫什么」，一个 sha 开一次仓库不合算。
     * 解析不出来的 sha 直接不进结果表，不抛异常——溯源是只读的锦上添花。
     */
    public Map<String, VersionEntry> entriesByShas(long projectId, Collection<String> shas) {
        Map<String, VersionEntry> out = new LinkedHashMap<>();
        if (shas == null || shas.isEmpty()) return out;
        try (Repository repo = open(projectId); RevWalk walk = new RevWalk(repo)) {
            Map<String, String> milestones = milestonesIn(repo);
            for (String sha : shas) {
                if (sha == null || sha.isBlank()) continue;
                try {
                    ObjectId id = repo.resolve(sha);
                    if (id == null) continue;
                    out.put(sha, toEntry(walk.parseCommit(id), milestones));
                } catch (Exception e) {
                    log.warn("读取版本记录失败: project={} sha={}", projectId, sha, e);
                }
            }
        } catch (Exception e) {
            log.warn("成批读取版本记录失败: project={}", projectId, e);
        }
        return out;
    }

    /** log() 与 listMilestones() 共用的读取逻辑，接收已打开的 Repository，避免重复开仓库。 */
    private Map<String, String> milestonesIn(Repository repo) throws IOException {
        Map<String, String> out = new HashMap<>();
        try (RevWalk walk = new RevWalk(repo)) {
            for (Ref ref : repo.getRefDatabase().getRefsByPrefix(MILESTONE_TAG_PREFIX)) {
                try {
                    RevObject obj = walk.parseAny(ref.getObjectId());
                    if (obj instanceof RevTag tag) {
                        out.put(walk.peel(tag).getName(), tag.getFullMessage().strip());
                    }
                } catch (Exception e) {
                    log.warn("解析里程碑失败: {}", ref.getName(), e);
                }
            }
        }
        return out;
    }

    // ==================== 远端（v2 云端协作） ====================

    private static final String ORIGIN = "origin";
    private static final String ORIGIN_MASTER = "refs/remotes/origin/master";

    /**
     * 案件库那条线在本机的引用名。对外暴露是因为「本机领先 N 版」要拿它当
     * {@link #commitsBetween} 的起点（spec 2026-09-14 §2.4），常量本身不改名——
     * 它在本类里还有十几处内部用法。
     */
    public String originMasterRef() { return ORIGIN_MASTER; }
    private static final String MILESTONE_SPEC =
            "+refs/tags/awd/milestone/*:refs/tags/awd/milestone/*";

    /** 建/改 origin。幂等：已存在则改 URL。 */
    public void setRemoteOrigin(long projectId, String url) {
        try (Repository repo = open(projectId); Git git = new Git(repo)) {
            org.eclipse.jgit.transport.URIish uri = new org.eclipse.jgit.transport.URIish(url);
            if (repo.getConfig().getSubsections("remote").contains(ORIGIN)) {
                org.eclipse.jgit.api.RemoteSetUrlCommand cmd = git.remoteSetUrl();
                cmd.setRemoteName(ORIGIN);
                cmd.setRemoteUri(uri);
                cmd.call();
            } else {
                org.eclipse.jgit.api.RemoteAddCommand cmd = git.remoteAdd();
                cmd.setName(ORIGIN);
                cmd.setUri(uri);
                cmd.call();
            }
        } catch (Exception e) {
            throw new VersionException("配置云端地址失败: project=" + projectId, e);
        }
    }

    /** Called only by explicit share/clone, under the project repository lock. */
    public void bindCloudEpoch(long projectId,String url,String username,String token) {
        try(Repository repo=open(projectId)) {CloudGitEpochClient.bind(repo.getConfig(),url,username,token);}
        catch(VersionException e){throw e;}
        catch(IOException e){throw new VersionException("Bind cloud permission failed",e);}
    }
    public java.util.Map<String,String> cloudWriteHeaders(long projectId,String url,String username,String token) {
        try(Repository repo=open(projectId)) {return CloudGitEpochClient.frozenHeaders(repo.getConfig(),url,username,token);}
        catch(VersionException e){throw e;}
        catch(IOException e){throw new VersionException("Verify cloud permission failed",e);}
    }

    /** 读 origin URL；未配置返回 null。 */
    public String remoteOriginUrl(long projectId) {
        try (Repository repo = open(projectId)) {
            String url = repo.getConfig().getString("remote", ORIGIN, "url");
            return (url == null || url.isBlank()) ? null : url;
        } catch (Exception e) {
            throw new VersionException("读取云端地址失败: project=" + projectId, e);
        }
    }

    /** 抓 master + 里程碑标签；返回抓完后的 origin/master sha（远端空仓返回 null）。 */
    public String fetchFromOrigin(long projectId, String username, String token) {
        try (Repository repo = open(projectId); Git git = new Git(repo)) {
            git.fetch()
                    .setRemote(ORIGIN)
                    .setTransportConfigCallback(CloudGitEpochClient.transport(repo.getConfig().getString("remote", ORIGIN, "url"),username,token))
                    .setCredentialsProvider(
                            new org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider(
                                    username == null ? "" : username, token == null ? "" : token))
                    .setRefSpecs(new org.eclipse.jgit.transport.RefSpec(
                            "+refs/heads/master:" + ORIGIN_MASTER),
                            new org.eclipse.jgit.transport.RefSpec(MILESTONE_SPEC))
                    .setTimeout(60)
                    .call();
            return originMasterSha(projectId);
        } catch (org.eclipse.jgit.api.errors.TransportException e) {
            if (isEmptyRemoteFetchFailure(e)) {
                return null;
            }
            throw new VersionException("从云端更新失败: project=" + projectId, e);
        } catch (Exception e) {
            throw new VersionException("从云端更新失败: project=" + projectId, e);
        }
    }

    /** C24: where the routine cloud check fetches the library's master, before it is published as origin/master. */
    static final String CHECK_FETCH_REF = "refs/awd/check/origin-master";

    /**
     * C24 (lane C thread dump): the network half of the routine cloud check, safe to run without the repo lock.
     * Fetches the library's master into {@link #CHECK_FETCH_REF} (never origin/master: an open merge window
     * must not see it move) plus milestone tags; returns the fetched sha, or null for a library nobody pushed to.
     * {@link #publishCheckedOrigin} then moves origin/master under the lock.
     */
    public String fetchOriginForCheck(long projectId, String username, String token) {
        try (Repository repo = open(projectId); Git git = new Git(repo)) {
            git.fetch()
                    .setRemote(ORIGIN)
                    .setTransportConfigCallback(CloudGitEpochClient.transport(repo.getConfig().getString("remote", ORIGIN, "url"),username,token))
                    .setCredentialsProvider(
                            new org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider(
                                    username == null ? "" : username, token == null ? "" : token))
                    .setRefSpecs(new org.eclipse.jgit.transport.RefSpec("+refs/heads/master:" + CHECK_FETCH_REF),
                            new org.eclipse.jgit.transport.RefSpec(MILESTONE_SPEC))
                    .setTimeout(60)
                    .call();
            ObjectId fetched = repo.resolve(CHECK_FETCH_REF);
            return fetched == null ? null : fetched.getName();
        } catch (org.eclipse.jgit.api.errors.TransportException e) {
            if (isEmptyRemoteFetchFailure(e)) return null;
            throw new VersionException("从云端更新失败: project=" + projectId, e);
        } catch (Exception e) {
            throw new VersionException("从云端更新失败: project=" + projectId, e);
        }
    }

    /** C24: moves origin/master to what {@link #fetchOriginForCheck} fetched (caller holds the repo lock). */
    public void publishCheckedOrigin(long projectId, String sha) {
        if (sha == null) return;
        try (Repository repo = open(projectId)) {
            RefUpdate update = repo.updateRef(ORIGIN_MASTER);
            update.setNewObjectId(ObjectId.fromString(sha));
            update.setForceUpdate(true);
            RefUpdate.Result result = update.update();
            if (result != RefUpdate.Result.NEW && result != RefUpdate.Result.FORCED
                    && result != RefUpdate.Result.FAST_FORWARD && result != RefUpdate.Result.NO_CHANGE) {
                throw new VersionException("更新云端引用失败: project=" + projectId + " result=" + result);
            }
        } catch (VersionException e) {
            throw e;
        } catch (Exception e) {
            throw new VersionException("更新云端引用失败: project=" + projectId, e);
        }
    }

    /**
     * 判别「远端裸仓从未有人推过、连 refs/heads/master 都不存在」这一 fetch 失败形态。
     * JGit 对显式 refspec fetch 空仓库固定抛
     * "Remote does not have refs/heads/master available for fetch."
     * （FetchProcess.expandSingle 经 JGitText.remoteDoesNotHaveSpec 生成，消息原样透传到
     * FetchCommand 包装后的 org.eclipse.jgit.api.errors.TransportException），
     * 与认证失败、网络不通等其它 TransportException 区分开——只有这一种返回 null，其余仍抛异常。
     */
    private boolean isEmptyRemoteFetchFailure(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String msg = t.getMessage();
            if (msg != null && msg.contains("does not have") && msg.contains("available for fetch")) {
                return true;
            }
        }
        return false;
    }

    /** 本地已知的 origin/master（不联网）；没有返回 null。 */
    public String originMasterSha(long projectId) {
        return resolveRef(projectId, ORIGIN_MASTER);
    }

    public record PushOutcome(boolean pushed, boolean rejected, String message) {}

    /**
     * 推 master（非强制——被拒即「主线被别人推进」，走返回值不走异常）
     * + 里程碑标签（强制——重命名即覆盖是 tagMilestone 的既有语义，随行到云端）。
     */
    public PushOutcome pushMainlineToOrigin(long projectId, String username, String token) {
        try (Repository repo = open(projectId); Git git = new Git(repo)) {
            Iterable<org.eclipse.jgit.transport.PushResult> results = git.push()
                    .setRemote(ORIGIN)
                    .setTransportConfigCallback(CloudGitEpochClient.transport(repo.getConfig(),repo.getConfig().getString("remote", ORIGIN, "url"),username,token))
                    .setCredentialsProvider(
                            new org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider(
                                    username == null ? "" : username, token == null ? "" : token))
                    .setRefSpecs(new org.eclipse.jgit.transport.RefSpec(
                            "refs/heads/master:refs/heads/master"),
                            new org.eclipse.jgit.transport.RefSpec(MILESTONE_SPEC))
                    .setTimeout(60)
                    .call();
            boolean rejected = false;
            StringBuilder msg = new StringBuilder();
            for (org.eclipse.jgit.transport.PushResult r : results) {
                for (org.eclipse.jgit.transport.RemoteRefUpdate u : r.getRemoteUpdates()) {
                    switch (u.getStatus()) {
                        case OK, UP_TO_DATE -> { }
                        default -> {
                            rejected = true;
                            msg.append(u.getRemoteName()).append(':').append(u.getStatus()).append(' ');
                        }
                    }
                }
            }
            return new PushOutcome(!rejected, rejected, msg.toString().trim());
        } catch (VersionException e) { throw e;
        } catch (Exception e) {
            throw new VersionException("上传到云端失败: project=" + projectId, e);
        }
    }

    /**
     * 快进 master 到 targetRef（含工作区）——云端更新（Task 9）判定「本地未分叉」后走这条路。
     * 非快进（历史已分叉）或工作区有冲突一律抛技术档异常：调用方（CloudSyncService）已经
     * 用 {@code isAncestor} 判过快进条件、且已 dockCurrentLine 保证工作区干净，真出现即
     * 编程错误，不给 userFacing 粉饰。
     */
    public void fastForwardMainline(long projectId, String targetRef) {
        try (Repository repo = open(projectId); Git git = new Git(repo)) {
            var target = repo.resolve(targetRef);
            if (target == null) throw new VersionException("目标版本不存在: " + targetRef);
            requireObjectsAt(repo, "HEAD");
            requireObjectsAt(repo, targetRef);
            var result = materializingExceptLocalOnly(repo, pointerPathsAt(repo, targetRef), () -> git.merge()
                    .include(target)
                    .setFastForward(MergeCommand.FastForwardMode.FF_ONLY)
                    .call());
            if (!result.getMergeStatus().isSuccessful()) {
                throw new VersionException("快进失败: " + result.getMergeStatus());
            }
        } catch (VersionException e) {
            throw e;
        } catch (Exception e) {
            throw new VersionException("快进主线失败: project=" + projectId, e);
        }
    }

    /** ancestorRef 是否在 descendantRef 的历史里（快进判定/主线被推进判定）。 */
    public boolean isAncestor(long projectId, String ancestorRef, String descendantRef) {
        try (Repository repo = open(projectId);
             org.eclipse.jgit.revwalk.RevWalk walk = new org.eclipse.jgit.revwalk.RevWalk(repo)) {
            var a = repo.resolve(ancestorRef);
            var d = repo.resolve(descendantRef);
            if (a == null || d == null) return false;
            return walk.isMergedInto(walk.parseCommit(a), walk.parseCommit(d));
        } catch (Exception e) {
            throw new VersionException("比较版本先后失败: project=" + projectId, e);
        }
    }

    /**
     * 两个 ref 的合并基线提交（两条历史分叉前最近的共同祖先）；任一 ref 解析不出、
     * 或两者根本没有公共祖先（不相关历史），返回 null——与 {@link #resolveRef} 同口径，
     * 不可得是正常情况，调用方自己决定怎么退化，不抛异常。
     */
    public String mergeBase(long projectId, String refA, String refB) {
        try (Repository repo = open(projectId);
             org.eclipse.jgit.revwalk.RevWalk walk = new org.eclipse.jgit.revwalk.RevWalk(repo)) {
            ObjectId a = repo.resolve(refA);
            ObjectId b = repo.resolve(refB);
            if (a == null || b == null) return null;
            walk.setRevFilter(org.eclipse.jgit.revwalk.filter.RevFilter.MERGE_BASE);
            walk.markStart(walk.parseCommit(a));
            walk.markStart(walk.parseCommit(b));
            RevCommit base = walk.next();
            return base == null ? null : base.getName();
        } catch (Exception e) {
            throw new VersionException("计算合并基线失败: project=" + projectId, e);
        }
    }

    /**
     * 只建仓不落提交：等着接收共享方的首推。共享方的首推要带完整历史进来，服务端
     * 先落初始提交会造出两条无关历史（unrelated histories），永远合不上，所以这里
     * 只建仓、把 HEAD 指到 master，不调用 commit。已初始化则 no-op（幂等）。
     */
    public void initEmptyForReceive(long projectId) {
        requireVersionRecordingSupported(projectId);
        RepoState state = RepoState.inspect(gitDir(projectId), MAIN_BRANCH);
        if (state.kind() == RepoState.Kind.READY) return;
        if (state.kind() == RepoState.Kind.INCOMPLETE_UNSAFE) throw incompleteRepository(projectId, state);
        // Absent, an interrupted init, or an earlier prepare: becomes the receive target in place (dev-board#2536).
        if (state.kind() != RepoState.Kind.ABSENT) verifyIdentity(projectId);
        try {
            Files.createDirectories(workTree(projectId));
            completeEmptyLayout(projectId, false, true);
        } catch (Exception e) {
            throw new VersionException("初始化云端仓库失败: project=" + projectId, e);
        }
    }

    /** 从云端整仓克隆（gitDir/workTree 分离布局与 init 一致）。 */
    public void cloneFromRemote(long projectId, String url, String username, String token) {
        cloneFromRemote(projectId, url, username, token, () -> {});
    }

    public void cloneFromRemote(long projectId, String url, String username, String token, Runnable beforeCheckout) {
        requireVersionRecordingSupported(projectId);
        // 新项目行才会走到克隆：目标目录已经存在，只能是另一个项目（另一份数据库）留下的历史（dev-board#2204）
        if (Files.exists(gitDir(projectId), LinkOption.NOFOLLOW_LINKS)) throw RepoIdentityGuard.foreignRepository(gitDir(projectId));
        try {
            Files.createDirectories(workTree(projectId));
            Git.cloneRepository()
                    .setURI(url)
                    .setTransportConfigCallback(CloudGitEpochClient.transport(url,username,token))
                    .setGitDir(gitDir(projectId).toFile())
                    .setDirectory(workTree(projectId).toFile())
                    .setBranch(MAIN_BRANCH)
                    .setNoCheckout(true)
                    .setCredentialsProvider(
                            new org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider(
                                    username == null ? "" : username, token == null ? "" : token))
                    .setTimeout(120)
                    .call()
                    .close();
            stampIdentity(projectId);
            bindCloudEpoch(projectId,url,username,token);
            try (Repository repo = open(projectId); Git git = new Git(repo)) {
                beforeCheckout.run();
                requireObjectsAt(repo, "HEAD");
                materializingExceptLocalOnly(repo, pointerPathsAt(repo, "HEAD"),
                        () -> git.checkout().setName(MAIN_BRANCH).call());
            }
        } catch (VersionException e) {
            throw e;
        } catch (Exception e) {
            throw new VersionException("从云端接入项目失败: project=" + projectId, e);
        }
    }

    /** 该版全部文件路径（首推物化用）。 */
    public List<String> listPaths(long projectId, String ref) {
        try (Repository repo = open(projectId); RevWalk walk = new RevWalk(repo)) {
            ObjectId id = repo.resolve(ref);
            if (id == null) return List.of();
            RevCommit commit = walk.parseCommit(id);
            List<String> out = new ArrayList<>();
            try (TreeWalk tw = new TreeWalk(repo)) {
                tw.addTree(commit.getTree());
                tw.setRecursive(true);
                while (tw.next()) out.add(tw.getPathString());
            }
            return out;
        } catch (Exception e) {
            throw new VersionException("读取版本文件列表失败: project=" + projectId, e);
        }
    }

    private java.time.Clock gcClock = java.time.Clock.systemUTC();

    void setGcClockForTest(java.time.Clock clock) { this.gcClock = clock; }

    /** 重打包后磁盘上至少还要剩这么多，别的程序和下一次保存要用。 */
    static final long GC_DISK_RESERVE_BYTES = 1024L * 1024 * 1024;

    private java.util.function.ToLongFunction<java.io.File> gcFreeSpace = java.io.File::getUsableSpace;

    void setGcFreeSpaceForTest(java.util.function.ToLongFunction<java.io.File> freeSpace) { this.gcFreeSpace = freeSpace; }

    /**
     * 重打包并清理不可达对象。
     * 只动不可达对象（失败的合并、已丢弃工作段的悬空提交）——
     * 可达历史一个不动，这是「历史永不重写」的一部分。
     *
     * <p>自上次重打包以来没有任何变化的仓库整个跳过（dev-board#2792）：重打包会把包文件从头写一遍，
     * 含视频的老仓库每晚白写好几 GB。失败、JGit 因别的清理占着 {@code gc.pid} 而没做、
     * 或磁盘放不下新包时都不落印记，下一晚照常再试。
     */
    public void gc(long projectId) {
        try (Repository repo = open(projectId)) {
            RepoGcStamp.deleteUnfinishedPacks(repo, gcClock.instant());
            if (RepoGcStamp.isCurrent(repo, gcClock.instant())) return;
            // Git.gc() 不说到底做没做；GC.gc() 在被 gc.pid 挡下时返回空列表。
            var gc = new org.eclipse.jgit.internal.storage.file.GC(
                    (org.eclipse.jgit.internal.storage.file.FileRepository) repo);
            gc.setPackConfig(new org.eclipse.jgit.storage.pack.PackConfig(repo));
            // 新包写完才删旧包，最多要多占一份仓库的大小。
            var size = gc.getStatistics();
            long needed = size.sizeOfPackedObjects + size.sizeOfLooseObjects + GC_DISK_RESERVE_BYTES;
            long free = gcFreeSpace.applyAsLong(repo.getDirectory());
            if (free < needed) {
                log.warn("磁盘空间不够，跳过仓库维护: project={} 需要={} 可用={}", projectId, needed, free);
                return;
            }
            var packsBefore = RepoGcStamp.packs(repo);
            if (gc.gc().get().isEmpty()) {
                log.info("仓库维护这次没有执行，下一晚再试: project={}", projectId);
                return;
            }
            RepoGcStamp.write(repo, packsBefore, gcClock.instant());
        } catch (Exception e) {
            log.warn("仓库维护失败: project={}", projectId, e);
        }
    }
}
