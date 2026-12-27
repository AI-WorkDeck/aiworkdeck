// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import com.checkba.model.entity.Project;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.storage.StorageProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RepoMaintenanceTest {

    @Test
    void gcPreservesEveryReachableVersion(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("projects/7"));
        Files.writeString(root.resolve("projects/7/合同.txt"), "初稿");

        StorageProperties props = new StorageProperties();
        props.getLocal().setRootPath(root.toAbsolutePath().toString());
        ProjectRepoService s = new ProjectRepoService(new com.checkba.storage.ProjectStorageResolver(props, null));
        s.init(7L, "陆知微", "lawyer@example.test");

        for (int i = 1; i <= 5; i++) {
            Files.writeString(root.resolve("projects/7/合同.txt"), "第 " + i + " 稿");
            s.commitAll(7L, "改了 " + i, "auto", null, "陆知微", "lawyer@example.test");
        }

        List<VersionEntry> before = s.log(7L, "HEAD", 100);
        assertEquals(6, before.size());

        s.gc(7L);

        List<VersionEntry> after = s.log(7L, "HEAD", 100);
        assertEquals(before.size(), after.size(), "GC 不得删除任何可达版本");
        for (int i = 0; i < before.size(); i++) {
            assertEquals(before.get(i).sha(), after.get(i).sha(),
                    "GC 前后的版本序列必须逐条相同——历史永不重写");
        }
        // 历史内容仍可取回
        assertEquals("初稿", new String(
                s.readBlobAtCommit(7L, before.get(before.size() - 1).sha(), "合同.txt")));
    }

    /**
     * 每日维护回收存量的已合并工作分支（dev-board#443）：三条判据同时成立才删。
     *
     * A：work/a 真的 NO_FF 合并进了主线 + 库里 MERGED  → 删
     * B：work/b tip 已是主线祖先，但库里还 ACTIVE       → 不删（崩溃后没收尾的工作段，
     *                                                    这条分支是律师改动的唯一容器）
     * C：work/c tip 已是主线祖先，但库里查不到对应行     → 不删（宁可留着）
     * D：draft/d tip 已是主线祖先 + 库里 MERGED          → 不删（前缀不对，稿不回收）
     * E：work/e 库里 MERGED，但 tip 还不是主线祖先       → 不删（状态位与仓库现实对不上，
     *                                                    删了就是真的删历史）
     *
     * 顺带钉死「删引用不删历史」：A 那笔提交在回收 + GC 之后仍从主线可达。
     */
    @Test
    void dailyMaintenanceReclaimsOnlyMergedWorkBranches(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("projects/7"));
        Files.writeString(root.resolve("projects/7/合同.txt"), "初稿");

        StorageProperties props = new StorageProperties();
        props.getLocal().setRootPath(root.toAbsolutePath().toString());
        ProjectRepoService repo = new ProjectRepoService(
                new com.checkba.storage.ProjectStorageResolver(props, null));
        repo.init(7L, "陆知微", "lawyer@example.test");

        // A：在自己的分支上改了东西，再 NO_FF 合并回主线（结束一段工作的真实形状）
        repo.createBranch(7L, "work/a", "HEAD");
        repo.checkoutBranch(7L, "work/a");
        Files.writeString(root.resolve("projects/7/合同.txt"), "A 的改动");
        repo.commitAll(7L, "A 的改动", "auto", null, "陆知微", "lawyer@example.test");
        String aTip = repo.resolveRef(7L, "work/a");
        repo.checkoutBranch(7L, "master");
        assertTrue(repo.merge(7L, "work/a", "第一段工作", "陆知微", "lawyer@example.test").success());

        // B/C/D：从主线当前 tip 开出来、一笔未改，tip 天然已是主线的祖先
        repo.createBranch(7L, "work/b", "HEAD");
        repo.createBranch(7L, "work/c", "HEAD");
        repo.createBranch(7L, "draft/d", "HEAD");
        for (String b : List.of("work/a", "work/b", "work/c", "draft/d")) {
            assertTrue(repo.isAncestor(7L, b, "master"), b + " 的 tip 应已是主线祖先");
        }

        // E：自己有一笔从没并进主线的提交，库里的状态位却写着 MERGED
        repo.createBranch(7L, "work/e", "HEAD");
        repo.checkoutBranch(7L, "work/e");
        Files.writeString(root.resolve("projects/7/未合并.txt"), "E 的改动");
        repo.commitAll(7L, "E 的改动", "auto", null, "陆知微", "lawyer@example.test");
        String eTip = repo.resolveRef(7L, "work/e");
        repo.checkoutBranch(7L, "master");
        assertFalse(repo.isAncestor(7L, "work/e", "master"), "work/e 不该是主线祖先");

        WorkSessionRepository sessions = mock(WorkSessionRepository.class);
        when(sessions.findByProjectIdOrderByStartedAtDesc(7L)).thenReturn(List.of(
                session(1L, "work/a", WorkSession.Status.MERGED, WorkSession.SessionType.WORK),
                session(2L, "work/b", WorkSession.Status.ACTIVE, WorkSession.SessionType.WORK),
                // work/c 故意没有对应行
                session(3L, "draft/d", WorkSession.Status.MERGED, WorkSession.SessionType.DRAFT),
                session(4L, "work/e", WorkSession.Status.MERGED, WorkSession.SessionType.WORK)));

        Project p = new Project();
        p.setId(7L);
        ProjectRepository projects = mock(ProjectRepository.class);
        when(projects.findAll()).thenReturn(List.of(p));

        new RepoMaintenanceJob(projects, repo, workSessionService(repo, sessions)).runDaily();

        List<String> left = repo.listBranches(7L);
        assertFalse(left.contains("work/a"),
                "已合并且库里 MERGED 的工作分支应被回收");
        // assertAll：一次报全部被误删的分支，而不是撞上第一条就停——
        // 去掉某一条判据时要能一眼看到它到底伤了谁。
        assertAll(
                () -> assertTrue(left.contains("work/b"),
                        "库里还 ACTIVE 的工作分支不许删——那是崩溃后没收尾的改动的唯一容器"),
                () -> assertTrue(left.contains("work/c"),
                        "库里查不到对应行的分支不许删——宁可留着"),
                () -> assertTrue(left.contains("draft/d"),
                        "稿分支不许自动回收——律师留着以后再决定"),
                () -> assertTrue(left.contains("work/e"),
                        "库里说 MERGED、但 tip 还不是主线祖先时不许删——删了就是真的删历史"),
                () -> assertTrue(left.contains("master"), "主线永远不许删"));
        assertNotNull(repo.readBlobAtCommit(7L, eTip, "未合并.txt"),
                "work/e 那笔从未并进主线的提交必须还在");

        // 删的是引用不是历史：A 的那笔提交在回收 + GC 之后仍从主线可达
        assertTrue(repo.log(7L, "master", 100).stream().anyMatch(v -> v.sha().equals(aTip)),
                "回收分支引用不得动历史——A 的提交仍须从主线可达");
        assertEquals("A 的改动", new String(repo.readBlobAtCommit(7L, aTip, "合同.txt")));
    }

    /** dev-board#2792: the nightly job rewrote every pack, also of repositories nobody had touched for weeks. */
    @Test
    void nightlyJobLeavesAnUnchangedRepositoryAloneAndRepacksAfterARealChange(@TempDir Path root) throws Exception {
        ProjectRepoService repo = service(root);
        save(root, repo, "二稿");
        RepoMaintenanceJob job = job(repo);

        job.runDaily();
        assertEquals(0, looseObjects(repo), "第一次维护应把对象打进包里");
        var packed = packs(repo);
        assertFalse(packed.isEmpty());

        job.runDaily();
        job.runDaily();
        assertEquals(packed, packs(repo), "没有新改动时，包文件不许重写");

        String third = save(root, repo, "三稿");
        assertTrue(looseObjects(repo) > 0);
        job.runDaily();
        assertNotEquals(packed, packs(repo), "有新版本时仍要重新打包");
        assertEquals(0, looseObjects(repo));
        assertEquals(3, repo.log(7L, "HEAD", 100).size());
        assertEquals("三稿", new String(repo.readBlobAtCommit(7L, third, "合同.txt")));
    }

    /** JGit keeps a replaced pack for an hour; the following night has to remove it, and then rest. */
    @Test
    void packReplacedTooRecentlyToDeleteIsRemovedTheNextNight(@TempDir Path root) throws Exception {
        ProjectRepoService repo = service(root);
        repo.gc(7L);
        save(root, repo, "二稿");
        repo.gc(7L);
        assertEquals(2, packs(repo).size(), "前提：刚被替换的旧包 JGit 当场不删");

        // The hour is over for JGit, while the pack files themselves stay as they are.
        try (var git = repo.open(7L)) {
            git.getConfig().setString("gc", null, "prunePackExpire", "now");
            git.getConfig().save();
        }
        var waiting = packs(repo);
        repo.gc(7L);
        assertEquals(waiting, packs(repo), "等待期内不许重写");
        repo.setGcClockForTest(Clock.offset(Clock.systemUTC(), Duration.ofDays(1)));
        repo.gc(7L);
        var settled = packs(repo);
        assertEquals(1, settled.size(), "旧包第二晚必须删掉，不能因为「没有改动」永远留着");

        repo.setGcClockForTest(Clock.offset(Clock.systemUTC(), Duration.ofDays(60)));
        repo.gc(7L);
        assertEquals(settled, packs(repo), "清干净之后不再重写");
        assertEquals(2, repo.log(7L, "HEAD", 100).size());
    }

    /** Objects of a discarded branch become loose first and may only be deleted after two weeks. */
    @Test
    void discardedObjectsAreStillCleanedUpWhenNothingElseChanges(@TempDir Path root) throws Exception {
        ProjectRepoService repo = service(root);
        repo.createBranch(7L, "work/x", "HEAD");
        repo.checkoutBranch(7L, "work/x");
        String dropped = save(root, repo, "不要了");
        repo.checkoutBranch(7L, "master");
        try (var git = repo.open(7L)) {
            var delete = git.updateRef("refs/heads/work/x");
            delete.setForceUpdate(true);
            delete.delete();
        }
        deleteTree(repo.gitDir(7L).resolve("logs"));
        repo.gc(7L);
        assertTrue(looseObjects(repo) > 0, "前提：未满两周的不可达对象还在");
        var packed = packs(repo);
        repo.gc(7L);
        assertEquals(packed, packs(repo), "等待期内不许每晚重写");

        for (Path loose : loose(repo)) age(loose, Duration.ofDays(16));
        repo.setGcClockForTest(Clock.offset(Clock.systemUTC(), Duration.ofDays(16)));
        repo.gc(7L);
        assertEquals(0, looseObjects(repo), "过了等待期必须补一次清理");
        assertThrows(Exception.class, () -> repo.readBlobAtCommit(7L, dropped, "合同.txt"));
        assertEquals("初稿", new String(repo.readBlobAtCommit(7L, "HEAD", "合同.txt")));
    }

    /** Also true without the stamp of dev-board#2792; the case the stamp can get wrong is the refusal below. */
    @Test
    void failedMaintenanceIsTriedAgain(@TempDir Path root) throws Exception {
        ProjectRepoService repo = service(root);
        Path objects = repo.gitDir(7L).resolve("objects");
        String tip = repo.resolveRef(7L, "HEAD");
        Path commit = objects.resolve(tip.substring(0, 2)).resolve(tip.substring(2));
        byte[] good = Files.readAllBytes(commit);
        commit.toFile().setWritable(true);
        Files.write(commit, new byte[]{1, 2, 3});
        repo.gc(7L);
        assertTrue(packs(repo).isEmpty(), "前提：这次维护失败了");
        Files.write(commit, good);
        repo.gc(7L);
        assertFalse(packs(repo).isEmpty(), "失败的维护不能被记成已完成");
        assertEquals(1, repo.log(7L, "HEAD", 100).size());
    }

    /** JGit returns normally when another cleanup holds gc.pid. Nothing was done, so nothing may be recorded. */
    @Test
    void maintenanceRefusedByAnotherCleanupIsTriedTheNextNight(@TempDir Path root) throws Exception {
        ProjectRepoService repo = service(root);
        Path pid = Files.writeString(repo.gitDir(7L).resolve("gc.pid"), "another cleanup");
        repo.gc(7L);
        assertTrue(packs(repo).isEmpty(), "前提：JGit 让给了另一个清理");
        assertTrue(Files.exists(pid), "别人的锁不许动");
        Files.delete(pid);
        repo.setGcClockForTest(Clock.offset(Clock.systemUTC(), Duration.ofDays(1)));
        repo.gc(7L);
        assertFalse(packs(repo).isEmpty(), "没做成的维护不能被记成已完成");
    }

    /** A repack that was killed leaves a half-written pack, as large as the repository in the worst case. */
    @Test
    void halfWrittenPackOfACrashIsRemovedOnALaterNightWithoutARepack(@TempDir Path root) throws Exception {
        ProjectRepoService repo = service(root);
        Path unfinished = repo.gitDir(7L).resolve("objects/pack/gc_crash.pack_tmp");
        Files.createDirectories(unfinished.getParent());
        Files.writeString(unfinished, "half a pack");
        repo.gc(7L);
        assertTrue(Files.exists(unfinished), "不到一天的可能还有人在写");
        var packed = packs(repo);

        age(unfinished, Duration.ofDays(3));
        Path pid = Files.writeString(repo.gitDir(7L).resolve("gc.pid"), "another cleanup");
        repo.gc(7L);
        assertTrue(Files.exists(unfinished), "另一个清理正在进行时不许动");

        age(pid, Duration.ofDays(2));   // the killed cleanup left its gc.pid behind too
        repo.gc(7L);
        assertFalse(Files.exists(unfinished), "崩溃留下的半个包不能永远留着");
        assertFalse(Files.exists(pid), "用完的锁文件不能挡住后面的整理");
        assertEquals(packed, packs(repo), "清理残留不需要重写");
        assertEquals("初稿", new String(repo.readBlobAtCommit(7L, "HEAD", "合同.txt")));
    }

    @Test
    void aProtectedPackDoesNotCauseARepackEveryNight(@TempDir Path root) throws Exception {
        ProjectRepoService repo = service(root);
        repo.gc(7L);
        Path pack = packs(repo).keySet().iterator().next();
        Path keep = Files.writeString(pack.resolveSibling(pack.getFileName().toString().replace(".pack", ".keep")), "keep");
        save(root, repo, "二稿");
        repo.gc(7L);
        var settled = packs(repo);
        assertEquals(2, settled.size());
        for (int day = 1; day <= 3; day++) {
            repo.setGcClockForTest(Clock.offset(Clock.systemUTC(), Duration.ofDays(day)));
            repo.gc(7L);
            assertEquals(settled, packs(repo), "受保护的包不是等着删的旧包");
        }
        Files.delete(keep);
        repo.gc(7L);
        assertNotEquals(settled, packs(repo), "保护取消后要重新整理");
        assertEquals(2, repo.log(7L, "HEAD", 100).size());
    }

    /** After a clock change a pack that is being written looks old. Only the lock says that somebody is at work. */
    @Test
    void aPackThatIsStillBeingWrittenIsNotDeletedHoweverOldItLooks(@TempDir Path root) throws Exception {
        ProjectRepoService service = service(root);
        Path packDir = service.gitDir(7L).resolve("objects/pack");
        Path pid = service.gitDir(7L).resolve("gc.pid");
        var writing = new java.util.concurrent.CountDownLatch(1);
        var goOn = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (var repo = service.open(7L); var git = new org.eclipse.jgit.api.Git(repo)) {
            var pause = new org.eclipse.jgit.lib.EmptyProgressMonitor() {
                @Override public void beginTask(String title, int total) { pauseOnce(); }
                @Override public void update(int done) { pauseOnce(); }
                private void pauseOnce() {
                    if (writing.getCount() == 0 || unfinishedPacks(packDir).isEmpty()) return;
                    writing.countDown();
                    try { assertTrue(goOn.await(30, java.util.concurrent.TimeUnit.SECONDS)); }
                    catch (InterruptedException e) { throw new IllegalStateException(e); }
                }
            };
            var running = executor.submit(() -> git.gc().setProgressMonitor(pause).call());
            assertTrue(writing.await(30, java.util.concurrent.TimeUnit.SECONDS), "真实的整理要停在写到一半的地方");
            List<Path> unfinished = unfinishedPacks(packDir);

            RepoGcStamp.deleteUnfinishedPacks(repo, Instant.now().plus(Duration.ofDays(2)));

            assertEquals(unfinished, unfinishedPacks(packDir), "别人还在写的包不许删");
            assertTrue(Files.exists(pid), "别人的锁文件也不许删");
            goOn.countDown();
            running.get(30, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            goOn.countDown();
            executor.shutdownNow();
        }
        assertEquals("初稿", new String(service.readBlobAtCommit(7L, "HEAD", "合同.txt")));
    }

    private static List<Path> unfinishedPacks(Path dir) {
        List<Path> found = new ArrayList<>();
        try (var files = Files.newDirectoryStream(dir, "gc_*_tmp")) { files.forEach(found::add); }
        catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        found.sort(null);
        return found;
    }

    /** The new pack is written before the old one goes, so a nearly full disk has to be left alone. */
    @Test
    void repackIsSkippedWithoutRoomAndDoneWhenThereIsRoomAgain(@TempDir Path root) throws Exception {
        ProjectRepoService repo = service(root);
        repo.gc(7L);
        String second = save(root, repo, "二稿");
        Path unfinished = Files.writeString(repo.gitDir(7L).resolve("objects/pack/gc_crash.pack_tmp"), "half a pack");
        age(unfinished, Duration.ofDays(3));
        var before = packs(repo);
        int loose = looseObjects(repo);
        long used = 0;
        for (Path pack : before.keySet()) used += Files.size(pack);
        long repository = used;
        repo.setGcFreeSpaceForTest(dir -> repository + ProjectRepoService.GC_DISK_RESERVE_BYTES);   // loose files not counted
        repo.gc(7L);
        assertEquals(before, packs(repo), "放不下就不许开始写");
        assertEquals(loose, looseObjects(repo));
        assertFalse(Files.exists(unfinished), "空间不够时更要先清掉残留");

        repo.setGcFreeSpaceForTest(dir -> repository + ProjectRepoService.GC_DISK_RESERVE_BYTES + 1024 * 1024);
        repo.gc(7L);
        assertNotEquals(before, packs(repo), "有空间的那一晚要补上");
        assertEquals("二稿", new String(repo.readBlobAtCommit(7L, second, "合同.txt")));
    }

    @Test
    void aDamagedStampOnlyCausesOneMoreRepack(@TempDir Path root) throws Exception {
        ProjectRepoService repo = service(root);
        repo.gc(7L);
        Path stamp = repo.gitDir(7L).resolve("awd-gc-stamp");
        byte[] good = Files.readAllBytes(stamp);
        Files.write(stamp, new byte[]{(byte) 0xff, (byte) 0xfe, 0, 10, (byte) 0x80});
        repo.gc(7L);
        assertEquals(good.length, Files.readAllBytes(stamp).length, "读不懂的印记要能自己修好");
    }

    private static ProjectRepoService service(Path root) throws Exception {
        Files.createDirectories(root.resolve("projects/7"));
        Files.writeString(root.resolve("projects/7/合同.txt"), "初稿");
        StorageProperties props = new StorageProperties();
        props.getLocal().setRootPath(root.toAbsolutePath().toString());
        ProjectRepoService repo = new ProjectRepoService(new com.checkba.storage.ProjectStorageResolver(props, null));
        repo.init(7L, "陆知微", "lawyer@example.test");
        return repo;
    }

    private static String save(Path root, ProjectRepoService repo, String text) throws Exception {
        Files.writeString(root.resolve("projects/7/合同.txt"), text);
        return repo.commitAll(7L, "改了", "auto", null, "陆知微", "lawyer@example.test");
    }

    private static RepoMaintenanceJob job(ProjectRepoService repo) {
        Project p = new Project();
        p.setId(7L);
        ProjectRepository projects = mock(ProjectRepository.class);
        when(projects.findAll()).thenReturn(List.of(p));
        WorkSessionRepository sessions = mock(WorkSessionRepository.class);
        when(sessions.findByProjectIdOrderByStartedAtDesc(7L)).thenReturn(List.of());
        return new RepoMaintenanceJob(projects, repo, workSessionService(repo, sessions));
    }

    /** Path to inode and write time: a rewritten pack differs even when its name is the same. */
    private static Map<Path, String> packs(ProjectRepoService repo) throws Exception {
        Map<Path, String> out = new TreeMap<>();
        try (var files = Files.list(repo.gitDir(7L).resolve("objects/pack"))) {
            for (Path f : files.filter(f -> f.toString().endsWith(".pack")).toList()) {
                var a = Files.readAttributes(f, BasicFileAttributes.class);
                out.put(f, a.fileKey() + " " + a.lastModifiedTime());
            }
        }
        return out;
    }

    private static List<Path> loose(ProjectRepoService repo) throws Exception {
        try (var files = Files.walk(repo.gitDir(7L).resolve("objects"))) {
            return files.filter(f -> f.getParent().getFileName().toString().matches("[0-9a-f]{2}")).toList();
        }
    }

    private static int looseObjects(ProjectRepoService repo) throws Exception {
        return loose(repo).size();
    }

    private static void age(Path file, Duration by) throws Exception {
        Files.setLastModifiedTime(file, FileTime.from(Instant.now().minus(by)));
    }

    private static void deleteTree(Path dir) throws Exception {
        if (!Files.exists(dir)) return;
        try (var files = Files.walk(dir)) {
            for (Path f : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(f);
        }
    }

    private static WorkSession session(long id, String branch,
                                       WorkSession.Status status, WorkSession.SessionType type) {
        WorkSession s = new WorkSession();
        s.setId(id);
        s.setProjectId(7L);
        s.setBranchName(branch);
        s.setStatus(status);
        s.setSessionType(type);
        s.setStartedAt(LocalDateTime.now());
        s.setUserId(1L);
        return s;
    }

    private static WorkSessionService workSessionService(ProjectRepoService repo,
                                                         WorkSessionRepository sessions) {
        ProjectFileRepository files = mock(ProjectFileRepository.class);
        when(files.findByProjectId(any())).thenReturn(new ArrayList<>());
        ProjectTreeManifestService manifest = new ProjectTreeManifestService(
                files, repo, new ObjectMapper(),
                mock(UserRepository.class), mock(ProjectRepository.class));
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.initialize();
        return new WorkSessionService(repo, manifest, sessions, scheduler, files, event -> {});
    }
}
