// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.version;

import com.checkba.model.entity.Project;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LangText;
import com.checkba.service.mobile.ProjectCatalogService;
import com.checkba.service.telemetry.InstallIdentityService;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileBasedConfig;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.util.FS;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * 版本库归属校验（dev-board#2204）。
 *
 * <p>版本库按本机数据库的自增 id 落在 {@code {globalRoot}/repos/project-{id}.git}。两个数据库共用一个
 * 存储根（重置了 local.mv.db 但留着 data/repos、两个配置指向同一个自选存储位置）时，新的「项目 1」会
 * 接手旧「项目 1」的版本库，「保存版本」随后把别人的历史合并进律师的文件夹，文件被替换、被删掉。
 *
 * <p>做法：仓库 config 里记下所属项目的 uid（{@code [awd] projectUid}，顺带记安装 id 备查）；
 * 打开仓库前比对，不符就拒绝并给出恢复办法，<b>不删任何东西</b>。只强制 uid：数据库重置或换库都会
 * 换 uid；安装 id 只记录，因为它写盘失败时会退回进程内随机值，强制比对只会误拦。
 *
 * <p>本机文件夹项目另记文件夹路径（{@code localRoot}）：uid 不同但文件夹是同一个，说明是同一份案卷换了数据库
 * （KW 部署手册「数据库恢复」的「移走 local.mv.db 以全新库启动，再重新打开项目」），这时改记新 uid 继续用，
 * 不能把律师自己这个文件夹的历史拦在外面。托管项目没有自己的文件夹，不放宽。
 *
 * <p>旧仓库（还没有标记）第一次打开时补记，前提是历史与文件夹对得上：HEAD 与主线最新一版里的文件，
 * 文件夹里至少有一个；文件夹是空的也算（没有可丢的东西，用户要从历史里恢复）。对不上就拒绝。
 */
@Component
public class RepoIdentityGuard {

    static final String SECTION = "awd";
    static final String KEY_PROJECT_UID = "projectUid";
    static final String KEY_INSTALL_ID = "installId";
    static final String KEY_STAMPED_AT = "stampedAt";
    static final String KEY_LOCAL_ROOT = "localRoot";
    private static final String MAIN_BRANCH = "master";

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RepoIdentityGuard.class);

    private final ObjectProvider<ProjectRepository> projects;
    private final ObjectProvider<ProjectCatalogService> catalog;
    private final ObjectProvider<InstallIdentityService> installIdentity;

    /** gitDir → 已核对的 uid。同一进程里数据库不会被换掉；存储根迁移会换 gitDir 路径。 */
    private final Map<String, String> verified = new ConcurrentHashMap<>();

    public RepoIdentityGuard(ObjectProvider<ProjectRepository> projects,
                             ObjectProvider<ProjectCatalogService> catalog,
                             ObjectProvider<InstallIdentityService> installIdentity) {
        this.projects = projects;
        this.catalog = catalog;
        this.installIdentity = installIdentity;
    }

    /**
     * 打开已有仓库前调用。仓库归属对不上时抛出面向用户的 {@link VersionException}；
     * 没有标记的旧仓库在历史与文件夹对得上时补记标记。
     */
    public void verify(long projectId, Path gitDir, Path workTree) {
        // dev-board#2536: a config is read even without objects/ — an empty directory stamped by another project is
        // still that project's and must be refused, not taken over.
        if (!Files.isDirectory(gitDir.resolve("objects"))
                && !Files.isRegularFile(gitDir.resolve("config"), LinkOption.NOFOLLOW_LINKS)) return;
        Identity me = identity(projectId);
        if (me == null) return;
        String expected = me.uid();
        String key = gitDir.toAbsolutePath().normalize().toString();
        if (expected.equals(verified.get(key))) return;

        String stamped = readStamp(gitDir);
        if (stamped == null) {
            // dev-board#2536: a repository without a HEAD commit is being created or was left half-made; it is not
            // a legacy repository. Stamping it here wrote config.lock while create() was saving the same config,
            // and init failed. Its creator (init / initEmptyForReceive / clone) stamps it; never cache it as verified.
            if (!hasHeadCommit(gitDir)) return;
            if (!historyMatchesFolder(gitDir, workTree)) {
                log.warn("版本库与项目文件夹对不上，拒绝接手（dev-board#2204）: project={}, gitDir={}", projectId, gitDir);
                throw foreignRepository(gitDir);
            }
            writeStamp(gitDir, me);
            log.info("旧版本库补记归属: project={}, uid={}", projectId, expected);
        } else if (!stamped.equals(expected) && me.localRoot() != null
                && me.localRoot().equals(readStampedLocalRoot(gitDir))) {
            writeStamp(gitDir, me);
            log.info("同一文件夹换了数据库，版本库改记新 uid（dev-board#2204）: project={}, old={}, new={}",
                    projectId, stamped, expected);
        } else if (!stamped.equals(expected)) {
            log.warn("版本库属于另一个项目，拒绝打开（dev-board#2204）: project={}, expected={}, repo={}, gitDir={}",
                    projectId, expected, stamped, gitDir);
            throw foreignRepository(gitDir);
        }
        verified.put(key, expected);
    }

    /** 新建（init / 克隆 / 接收首推）之后调用：把仓库记到这个项目名下。 */
    public void stamp(long projectId, Path gitDir) {
        Identity me = identity(projectId);
        if (me == null) return;
        writeStamp(gitDir, me);
        verified.put(gitDir.toAbsolutePath().normalize().toString(), me.uid());
    }

    /**
     * 删仓库（关闭版本记录、删项目）之前问一句：这个目录是不是本项目的。别人的历史一律不删。
     * 目录不存在、没有数据库可查时按「是」处理（没有可保护的东西 / 手工 new 的测试）。
     */
    public boolean owns(long projectId, Path gitDir, Path workTree) {
        if (!Files.exists(gitDir, LinkOption.NOFOLLOW_LINKS)) return true;
        Identity me = identity(projectId);
        if (me == null) return true;
        String stamped = readStamp(gitDir);
        if (stamped != null) return stamped.equals(me.uid())
                || (me.localRoot() != null && me.localRoot().equals(readStampedLocalRoot(gitDir)));
        return historyMatchesFolder(gitDir, workTree);
    }

    /** 仓库被删掉（关闭版本记录、删项目）之后调用。 */
    public void forget(Path gitDir) {
        verified.remove(gitDir.toAbsolutePath().normalize().toString());
    }

    /** 本项目的身份：uid，本机文件夹项目另带规范化后的文件夹路径（托管项目为 null）。 */
    record Identity(String uid, String localRoot) {}

    private Identity identity(long projectId) {
        ProjectRepository repo = projects.getIfAvailable();
        if (repo == null) return null;
        Project project = repo.findById(projectId).orElse(null);
        if (project == null) return null;
        String uid = project.getUid();
        if (uid == null || uid.isBlank()) {
            ProjectCatalogService svc = catalog.getIfAvailable();
            if (svc == null) return null;
            uid = svc.ensureProjectUid(project);
        }
        if (uid == null || uid.isBlank()) return null;
        String root = project.getLocalRoot();
        return new Identity(uid, root == null || root.isBlank() ? null : Path.of(root).toAbsolutePath().normalize().toString());
    }

    /** 版本库或项目记忆库上写着的归属（案卷 uid）；没有写、没有这个库都是 null，读不出来抛错。 */
    public static String stampOf(Path gitDir) { return readStamp(gitDir); }

    static String readStamp(Path gitDir) {
        try {
            FileBasedConfig config = new FileBasedConfig(gitDir.resolve("config").toFile(), FS.DETECTED);
            config.load();
            String uid = config.getString(SECTION, null, KEY_PROJECT_UID);
            return uid == null || uid.isBlank() ? null : uid;
        } catch (Exception e) {
            throw new VersionException("读取版本库归属失败: " + gitDir, e);
        }
    }

    static String readStampedLocalRoot(Path gitDir) {
        try {
            FileBasedConfig config = new FileBasedConfig(gitDir.resolve("config").toFile(), FS.DETECTED);
            config.load();
            String root = config.getString(SECTION, null, KEY_LOCAL_ROOT);
            return root == null || root.isBlank() ? null : root;
        } catch (Exception e) {
            throw new VersionException("读取版本库归属失败: " + gitDir, e);
        }
    }

    private void writeStamp(Path gitDir, Identity me) {
        try {
            FileBasedConfig config = new FileBasedConfig(gitDir.resolve("config").toFile(), FS.DETECTED);
            config.load();
            setStamp(config, me);
            config.save();
        } catch (Exception e) {
            throw new VersionException("记录版本库归属失败: " + gitDir, e);
        }
    }

    private void setStamp(org.eclipse.jgit.lib.Config config, Identity me) {
        config.setString(SECTION, null, KEY_PROJECT_UID, me.uid());
        if (me.localRoot() != null) config.setString(SECTION, null, KEY_LOCAL_ROOT, me.localRoot());
        else config.unset(SECTION, null, KEY_LOCAL_ROOT);
        InstallIdentityService install = installIdentity.getIfAvailable();
        if (install != null) config.setString(SECTION, null, KEY_INSTALL_ID, install.installId());
        config.setString(SECTION, null, KEY_STAMPED_AT, Instant.now().toString());
    }

    /**
     * The repair writes the whole config itself (one atomic write through an exact name, dev-board#2536): put this
     * project's stamp into it. Returns false when there is no identity to stamp (no database). Call
     * {@link #markVerified} once the config is on disk.
     */
    boolean applyStamp(long projectId, org.eclipse.jgit.lib.Config config) {
        Identity me = identity(projectId);
        if (me == null) return false;
        setStamp(config, me);
        return true;
    }

    /** The config already carries this project's stamp (uid, folder, install id); only the stamp time would change. */
    boolean stampMatches(long projectId, org.eclipse.jgit.lib.Config config) {
        Identity me = identity(projectId);
        if (me == null) return true;
        if (!me.uid().equals(config.getString(SECTION, null, KEY_PROJECT_UID))) return false;
        if (!java.util.Objects.equals(me.localRoot(), config.getString(SECTION, null, KEY_LOCAL_ROOT))) return false;
        InstallIdentityService install = installIdentity.getIfAvailable();
        return install == null || install.installId().equals(config.getString(SECTION, null, KEY_INSTALL_ID));
    }

    void markVerified(long projectId, Path gitDir) {
        Identity me = identity(projectId);
        if (me != null) verified.put(gitDir.toAbsolutePath().normalize().toString(), me.uid());
    }

    /**
     * 旧仓库的补记条件：HEAD 与主线最新一版各自（非空时）至少有一个文件在文件夹里；
     * 文件夹里没有用户文件时也算对得上。
     */
    static boolean historyMatchesFolder(Path gitDir, Path workTree) {
        if (!hasUserFiles(workTree)) return true;
        if (!Files.isDirectory(gitDir.resolve("objects"))) return true;
        try (Repository repo = new FileRepositoryBuilder().setGitDir(gitDir.toFile()).setMustExist(true).build()) {
            for (String ref : new String[]{Constants.HEAD, Constants.R_HEADS + MAIN_BRANCH}) {
                ObjectId tip = repo.resolve(ref);
                if (tip == null) continue;
                Boolean overlap = treeOverlapsFolder(repo, tip, workTree);
                if (overlap != null && !overlap) return false;
            }
            return true;
        } catch (IOException e) {
            throw new VersionException("核对版本库归属失败: " + gitDir, e);
        }
    }

    /** HEAD resolves to a commit. Read-only; a repository that cannot be read counts as "no" (nothing is written). */
    static boolean hasHeadCommit(Path gitDir) {
        try (Repository repo = new FileRepositoryBuilder().setGitDir(gitDir.toFile()).setMustExist(true).build();
             RevWalk walk = new RevWalk(repo)) {
            ObjectId head = repo.resolve(Constants.HEAD);
            if (head == null) return false;
            walk.parseCommit(head);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** null = 这一版没有用户文件（不作判断）。 */
    private static Boolean treeOverlapsFolder(Repository repo, ObjectId tip, Path workTree) throws IOException {
        boolean any = false;
        try (RevWalk walk = new RevWalk(repo); TreeWalk tw = new TreeWalk(repo)) {
            tw.addTree(walk.parseCommit(tip).getTree());
            tw.setRecursive(true);
            while (tw.next()) {
                String path = tw.getPathString();
                if (isMetadata(path)) continue;
                any = true;
                if (Files.exists(workTree.resolve(path), LinkOption.NOFOLLOW_LINKS)) return true;
            }
        }
        return any ? false : null;
    }

    private static boolean hasUserFiles(Path workTree) {
        if (!Files.isDirectory(workTree)) return false;
        try (Stream<Path> walk = Files.walk(workTree)) {
            return walk.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .map(p -> workTree.relativize(p).toString().replace('\\', '/'))
                    .anyMatch(p -> !isMetadata(p));
        } catch (IOException e) {
            throw new VersionException("读取项目文件夹失败: " + workTree, e);
        }
    }

    private static boolean isMetadata(String relPath) {
        return relPath.startsWith(".awd/") || relPath.contains("/.awd/") || relPath.equals(".DS_Store")
                || relPath.endsWith("/.DS_Store");
    }

    static VersionException foreignRepository(Path gitDir) {
        return VersionException.foreignRepository(LangText.of(
                "这个项目的版本记录目录属于另一个项目（" + gitDir + "）。为保护您的文件，版本记录已暂停，文件夹里没有任何改动。"
                        + "请把该目录移到别处或改名，然后重新打开项目，系统会为本项目新建版本记录。",
                "The version-history folder for this project belongs to a different project (" + gitDir + "). "
                        + "Version history is paused to protect your files; nothing in your folder was changed. "
                        + "Move or rename that folder, then reopen the project to start a new history for it."),
                String.valueOf(gitDir));
    }
}
