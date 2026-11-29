// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import com.checkba.storage.StorageProperties;
import org.eclipse.jgit.lib.Repository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class ProjectRepoServiceTest {

    private ProjectRepoService svc(Path root) {
        StorageProperties props = new StorageProperties();
        props.getLocal().setRootPath(root.toAbsolutePath().toString());
        return new ProjectRepoService(new com.checkba.storage.ProjectStorageResolver(props, null));
    }

    @Test
    void smallSaveDoesNotRestageUnchangedFilteredBlob(@TempDir Path root) throws Exception {
        StorageProperties props = new StorageProperties();
        props.getLocal().setRootPath(root.toString());
        var stagedLarge = new java.util.concurrent.atomic.AtomicInteger();
        String filter = "jgit://test/unchanged-blob-" + java.util.UUID.randomUUID();
        org.eclipse.jgit.attributes.FilterCommandRegistry.register(filter, (repo, input, output) ->
                new org.eclipse.jgit.attributes.FilterCommand(input, output) {
                    @Override public int run() throws java.io.IOException {
                        byte[] bytes = in.readAllBytes();
                        if (bytes.length > 1024 * 1024 && StackWalker.getInstance().walk(frames ->
                                frames.anyMatch(f -> f.getClassName().equals("org.eclipse.jgit.api.AddCommand")))) {
                            stagedLarge.incrementAndGet();
                        }
                        out.write(bytes);
                        in.close(); out.close();
                        return -1;
                    }
                });
        try {
            ProjectRepoService service = new ProjectRepoService(new com.checkba.storage.ProjectStorageResolver(props, null)) {
                @Override public Repository open(long projectId) {
                    Repository repo = super.open(projectId);
                    for (String name : repo.getConfig().getSubsections("filter")) {
                        repo.getConfig().setString("filter", name, "clean", filter);
                    }
                    return repo;
                }
            };
            Path work = root.resolve("projects/7");
            Files.createDirectories(work);
            byte[] original = new byte[2 * 1024 * 1024];
            new java.util.Random(7).nextBytes(original);
            Files.write(work.resolve("large.dat"), original);
            Files.writeString(work.resolve("note.md"), "before");
            Files.writeString(work.resolve("remove.txt"), "remove");
            service.init(7, "Tester", "tester@example.test");
            stagedLarge.set(0);
            Files.writeString(work.resolve("note.md"), "after");
            Files.delete(work.resolve("remove.txt"));
            Files.writeString(work.resolve("new.txt"), "new");
            String commit = service.commitAll(7, "save", "auto", null, "Tester", "tester@example.test");
            assertNotNull(commit);
            assertEquals(0, stagedLarge.get(), "Unchanged filtered blobs must not be read by AddCommand");
            assertArrayEquals(original, service.readBlobAtCommit(7, commit, "large.dat"));
            assertEquals("after", new String(service.readBlobAtCommit(7, commit, "note.md")));
            assertEquals("new", new String(service.readBlobAtCommit(7, commit, "new.txt")));
            assertTrue(service.pendingChanges(7).isEmpty());
        } finally {
            org.eclipse.jgit.attributes.FilterCommandRegistry.unregister(filter);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"single", "three-way", "resolution"})
    void sessionMergeDoesNotRestageUnchangedFilteredBlob(String mode, @TempDir Path root) throws Exception {
        StorageProperties props = new StorageProperties();
        props.getLocal().setRootPath(root.toString());
        var stagedLarge = new java.util.concurrent.atomic.AtomicInteger();
        var storage = new com.checkba.storage.ProjectStorageResolver(props, null);
        var objects = new com.checkba.version.objects.LocalVersionObjectStore(storage) {
            @Override public ObjectRef put(long projectId, java.io.InputStream source) throws java.io.IOException {
                ObjectRef result = super.put(projectId, source);
                if (result.size() > 1024 * 1024 && StackWalker.getInstance().walk(frames ->
                        frames.anyMatch(f -> f.getClassName().equals("org.eclipse.jgit.api.AddCommand")))) {
                    stagedLarge.incrementAndGet();
                }
                return result;
            }
        };
        ProjectRepoService service = new ProjectRepoService(storage) {
            @Override public Repository open(long projectId) {
                Repository repo = super.open(projectId);
                try {
                    com.checkba.version.objects.VersionObjectFilters.install(repo, objects, projectId, 1024 * 1024);
                } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
                return repo;
            }
        };
        Path work = root.resolve("projects/7");
        Files.createDirectories(work);
        byte[] original = new byte[2 * 1024 * 1024];
        new java.util.Random(7).nextBytes(original);
        Files.write(work.resolve("large.dat"), original);
        Files.writeString(work.resolve("note.md"), "before");
        Files.writeString(work.resolve("remove.txt"), "remove");
        service.init(7, "Tester", "tester@example.test");
        service.createBranch(7, "work/large", "HEAD");
        if (!mode.equals("single")) {
            Files.writeString(work.resolve("main.txt"), "main change");
            service.commitAll(7, "main", "auto", null, "Tester", "tester@example.test");
        }
        service.checkoutBranch(7, "work/large");
        Files.writeString(work.resolve("note.md"), "after");
        Files.delete(work.resolve("remove.txt"));
        Files.writeString(work.resolve("new.txt"), "new");
        String commit = service.commitAll(7, "save", "auto", null, "Tester", "tester@example.test");
        service.checkoutBranch(7, service.mainBranch());
        stagedLarge.set(0);
        var outcome = mode.equals("resolution")
                ? service.mergeNoCommit(7, "work/large", "Session", "Tester", "tester@example.test")
                : service.merge(7, "work/large", "Session", "Tester", "tester@example.test");
        assertTrue(outcome.success());
        if (mode.equals("resolution")) Files.writeString(work.resolve("note.md"), "resolved");
        commit = mode.equals("resolution")
                ? service.commitMergeResolution(7, "Session", java.util.Map.of(), "Tester", "tester@example.test")
                : outcome.mergeSha();
        assertNotNull(commit);
        var entry = service.log(7, "HEAD", 1).get(0);
        assertEquals(2, entry.parents().size());
        assertEquals("session", entry.kind());
        assertEquals("Tester", entry.authorName());
        assertEquals(0, stagedLarge.get(), "Unchanged filtered blobs must not be read by AddCommand");
        assertArrayEquals(original, service.readBlobAtCommit(7, commit, "large.dat"));
        assertEquals(mode.equals("resolution") ? "resolved" : "after", new String(service.readBlobAtCommit(7, commit, "note.md")));
        assertEquals("new", new String(service.readBlobAtCommit(7, commit, "new.txt")));
        assertFalse(Files.exists(work.resolve("remove.txt")));
        try (Repository repo = service.open(7); var walk = new org.eclipse.jgit.revwalk.RevWalk(repo)) {
            var tree = walk.parseCommit(repo.resolve(commit)).getTree();
            assertNull(org.eclipse.jgit.treewalk.TreeWalk.forPath(repo, "remove.txt", tree));
        }
        if (!mode.equals("single")) assertEquals("main change", new String(service.readBlobAtCommit(7, commit, "main.txt")));
        assertTrue(service.pendingChanges(7).isEmpty());
    }

    @Test
    void incrementalStageHandlesFileDirectoryReplacementAndStagedEdits(@TempDir Path root) throws Exception {
        ProjectRepoService service = svc(root);
        Path work = root.resolve("projects/7");
        Files.createDirectories(work.resolve("目录 [1]"));
        Files.writeString(work.resolve("目录 [1]/child.md"), "child");
        Files.writeString(work.resolve("file"), "old file");
        Files.writeString(work.resolve("staged.md"), "original");
        service.init(7, "Tester", "tester@example.test");
        Files.writeString(work.resolve("staged.md"), "staged");
        try (Repository repo = service.open(7); var git = new org.eclipse.jgit.api.Git(repo)) {
            git.add().addFilepattern("staged.md").call();
        }
        Files.writeString(work.resolve("staged.md"), "edited after staging");
        Files.delete(work.resolve("目录 [1]/child.md"));
        Files.delete(work.resolve("目录 [1]"));
        Files.writeString(work.resolve("目录 [1]"), "now a file");
        Files.delete(work.resolve("file"));
        Files.createDirectory(work.resolve("file"));
        Files.writeString(work.resolve("file/新稿.md"), "now a directory");
        String sha = service.commitAll(7, "save", "auto", null, "Tester", "tester@example.test");
        assertEquals("edited after staging", new String(service.readBlobAtCommit(7, sha, "staged.md")));
        assertEquals("now a file", new String(service.readBlobAtCommit(7, sha, "目录 [1]")));
        assertEquals("now a directory", new String(service.readBlobAtCommit(7, sha, "file/新稿.md")));
        assertTrue(service.pendingChanges(7).isEmpty());
    }

    @Test
    void initCreatesRepoWithSeparateGitDirAndWorkTree(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("projects/7"));
        Files.writeString(root.resolve("projects/7/合同.txt"), "初稿");

        ProjectRepoService s = svc(root);
        assertFalse(s.isInitialized(7L));

        s.init(7L, "陆知微", "lawyer@example.test");

        assertTrue(s.isInitialized(7L));
        assertTrue(Files.isDirectory(root.resolve("repos/project-7.git")));
        assertFalse(Files.exists(root.resolve("projects/7/.git")),
                "工作区目录下不得出现 .git");

        try (Repository repo = s.open(7L)) {
            assertEquals(root.resolve("projects/7").toRealPath(),
                    repo.getWorkTree().toPath().toRealPath());
            assertNotNull(repo.resolve("HEAD"), "初始版本应已提交");
        }
    }

    /**
     * blobAt 原来把整份文件字节读进 ByteArrayOutputStream 没有任何体积闸；
     * workTree 就是项目存储根目录、commitAll 全量 add，会议录音/手机端现场影像视频
     * 这类大文件天然会进版本历史，几个并发的历史版本读取请求就能把云端团队服务器
     * 那台只有 1.5GB 堆上限的机器（deploy/cloud/aiworkdeck-cloud.service 的
     * -Xmx1536m）打爆。这里断言超限文件被拒绝而不是被读进堆，小文件不受影响。
     *
     * <p>commitAll 自己也有一道体积闸了（尽调 P3#3，CommitLargeFileFilterTest），
     * 默认阈值同为 50MB——这里关掉它（放宽到 Long.MAX_VALUE），本用例要验证的是
     * **读侧**的闸，不该被写侧的闸挡在提交这一步之前，两条闸各自有独立的测试覆盖。
     */
    @Test
    void readBlobAtCommitRejectsOversizedFileInsteadOfBufferingItIntoHeap(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("projects/7"));
        Files.writeString(root.resolve("projects/7/说明.txt"), "占位");

        ProjectRepoService s = svc(root);
        s.init(7L, "陆知微", "lawyer@example.test");
        s.setMaxTrackedFileSizeBytesForTest(Long.MAX_VALUE);

        // 51MB，超过体积闸（50MB）——量级对应会议录音/手机端现场影像视频这类文件
        Files.write(root.resolve("projects/7/现场影像.mp4"), new byte[51 * 1024 * 1024]);
        String sha = s.commitAll(7L, "上传现场影像", "auto", null, "陆知微", "lawyer@example.test");
        assertNotNull(sha);

        VersionException e = assertThrows(VersionException.class,
                () -> s.readBlobAtCommit(7L, sha, "现场影像.mp4"));
        assertTrue(e.isUserFacing(), "超限应该是用户可见的错误，不是把内部技术异常糊给律师看");
        assertTrue(e.getMessage().contains("MB"), "错误信息要说清是体积超限: " + e.getMessage());

        // 小文件不受影响，体积闸不能误伤正常文档
        byte[] small = s.readBlobAtCommit(7L, sha, "说明.txt");
        assertArrayEquals("占位".getBytes(), small);
    }

    /**
     * 崩溃/被强杀会在 .git/index.lock 留下残留，JGit 的 DirCache 撞上它必抛
     * LockFailedException；进程内的可重入锁（WorkSessionService.repoLock）对磁盘上的
     * 残留文件毫无作用——不清理的话，自动存档会从崩溃那一刻起永久静默失败，
     * 直到有人手工去项目仓库里删这个文件。用 setLastModifiedTime 把 mtime 回拨到
     * 陈旧阈值之外模拟"这把锁已经放了很久"，完全确定性，不需要真的杀进程。
     */
    @Test
    void commitAllRecoversFromStaleIndexLock(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("projects/7"));
        Files.writeString(root.resolve("projects/7/合同.txt"), "初稿");

        ProjectRepoService s = svc(root);
        s.init(7L, "陆知微", "lawyer@example.test");

        Path lockFile = s.gitDir(7L).resolve("index.lock");
        Files.createFile(lockFile);
        Files.setLastModifiedTime(lockFile,
                FileTime.from(Instant.now().minus(Duration.ofMinutes(10))));

        Files.writeString(root.resolve("projects/7/合同.txt"), "二稿");
        String sha = s.commitAll(7L, "改到二稿", "auto", null, "陆知微", "lawyer@example.test");

        assertNotNull(sha, "陈旧锁应被识别并清理，提交应该正常成功而不是抛 VersionException");
        assertFalse(Files.exists(lockFile), "陈旧锁清理后不该再留在磁盘上");
    }

    /**
     * Word/WPS 打开 .docx 会在同目录落一个 `~$合同.docx` 锁文件（dev-board#463）。
     * 它进版本历史的后果不只是噪声：一次「退回」会把这份陈旧锁文件还原回律师的
     * 文件夹，Word 可能据此认为文档「正被他人占用」。排除规则写在
     * $GIT_DIR/info/exclude（gitDir 在工作区之外），不往律师文件夹里写 .gitignore。
     */
    @Test
    void officeLockFilesNeverEnterTheVersionHistory(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("projects/7"));
        Files.writeString(root.resolve("projects/7/合同.docx"), "正文");
        Files.writeString(root.resolve("projects/7/~$合同.docx"), "word lock");

        ProjectRepoService s = svc(root);
        s.init(7L, "陆知微", "lawyer@example.test");

        java.util.List<String> paths = s.listPaths(7L, "HEAD");
        assertTrue(paths.contains("合同.docx"), "基准：普通文档必须被收录: " + paths);
        assertFalse(paths.contains("~$合同.docx"), "Office 锁文件不得进初始版本: " + paths);
        assertFalse(Files.exists(root.resolve("projects/7/.gitignore")),
                "排除规则不得写进律师自己的文件夹");

        // 增量路径：init 之后新出现的锁文件同样不该触发一笔提交
        Files.writeString(root.resolve("projects/7/~$备忘录.docx"), "word lock 2");
        assertNull(s.commitAll(7L, "自动存档", "auto", null, "陆知微", "lawyer@example.test"),
                "只有 Office 锁文件变化时不该产生新版本");
    }

    /**
     * 排除规则必须对**已经存在**的仓库也生效，不能只在 init 那一条路上写。
     * 建仓有三条入口（init / initEmptyForReceive / cloneFromRemote），而
     * prepare-remote 还会删掉整个 gitDir 重建；一切读写又都汇进 open()，
     * 所以 open() 是唯一能覆盖全部情况的落点。幂等：反复打开只留一行。
     */
    @Test
    void excludeRuleIsEnsuredWhenOpeningAPreExistingRepository(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("projects/7"));
        Files.writeString(root.resolve("projects/7/合同.docx"), "正文");

        ProjectRepoService s = svc(root);
        s.init(7L, "陆知微", "lawyer@example.test");

        Path exclude = s.gitDir(7L).resolve("info").resolve("exclude");
        assertTrue(Files.readString(exclude).contains("~$*"), "init 后应有排除规则");

        // 模拟本次修复之前建出来的老仓库：规则不存在
        Files.writeString(exclude, "# 用户自己加的\n*.bak\n");
        try (Repository repo = s.open(7L)) {
            assertNotNull(repo);
        }
        String restored = Files.readString(exclude);
        assertTrue(restored.contains("~$*"), "打开既有仓库时应补上排除规则: " + restored);
        assertTrue(restored.contains("*.bak"), "不得覆盖已有的排除规则: " + restored);

        try (Repository repo = s.open(7L)) {
            assertNotNull(repo);
        }
        long lines = Files.readString(exclude).lines().filter(l -> l.trim().equals("~$*")).count();
        assertEquals(1, lines, "幂等：反复打开只留一行");

        // 老仓库补上规则后，锁文件同样不再进历史
        Files.writeString(root.resolve("projects/7/~$合同.docx"), "word lock");
        assertNull(s.commitAll(7L, "自动存档", "auto", null, "陆知微", "lawyer@example.test"),
                "补上规则后 Office 锁文件不该产生新版本");
    }

    /**
     * D21：桌面壳在数据目录里放了 .awd-backend → 安装目录 resources/backend 的链接（Windows 是 junction，
     * Java 在 Windows 上把它当普通目录走）。律师把家目录或数据目录当成本地文件夹项目时，
     * 这 ~130MB jar 不能进版本历史。这里用真实目录模拟 Windows 上 Java 看到的样子。
     */
    @Test
    void desktopBackendLinkNeverEntersTheVersionHistory(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("projects/9/.aiworkdeck/.awd-backend/lib"));
        Files.writeString(root.resolve("projects/9/.aiworkdeck/.awd-backend/lib/spring-core.jar"), "jar");
        Files.writeString(root.resolve("projects/9/合同.docx"), "正文");

        ProjectRepoService s = svc(root);
        s.init(9L, "测试律师", "lawyer@example.test");

        java.util.List<String> paths = s.listPaths(9L, "HEAD");
        assertTrue(paths.contains("合同.docx"), "基准：普通文档必须被收录: " + paths);
        assertTrue(paths.stream().noneMatch(p -> p.contains(".awd-backend")), ".awd-backend 不得进版本历史: " + paths);
    }
}
