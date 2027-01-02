// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.storage.StorageProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.transport.RefSpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Task 7：服务端 endSession 冲突化——结束工作时主线被同事推进、又跟这段工作撞了车，
 * 走三选一（对比 Task 4 的 DraftAdoptTest：那边是「采纳一稿」撞车，这边是「结束工作」
 * 撞车，语义方向相反——ours=master=同事的，theirs=工作段=我这边的）。
 *
 * fixture 照 DraftAdoptTest（真实 Git 仓库 + HashMap 假仓储）。「同事推进主线」用一个
 * peer 克隆经 file:// 直推服务端 gitDir——工作段期间 HEAD 停在 work/* 分支，master
 * 没有被检出，push 不会被 JGit 的 denyCurrentBranch 拒绝。
 */
class SessionEndConflictTest {

    private Path root;
    private ProjectRepoService repoSvc;
    private ProjectTreeManifestService manifestSvc;
    private WorkSessionService svc;
    private Map<Long, WorkSession> sessions;
    private long nextSessionId;
    private Map<Long, ProjectFile> db;
    private long nextFileId;
    private ProjectFileRepository fileRepo;

    @BeforeEach
    void setUp(@TempDir Path tmp) throws Exception {
        root = tmp;
        Files.createDirectories(root.resolve("projects/7"));
        Files.writeString(root.resolve("projects/7/合同.txt"), "初稿");

        StorageProperties props = new StorageProperties();
        props.getLocal().setRootPath(root.toAbsolutePath().toString());
        repoSvc = new ProjectRepoService(new com.checkba.storage.ProjectStorageResolver(props, null));
        repoSvc.init(7L, "陆知微", "lawyer@example.test");
        try (var r = repoSvc.open(7L)) {
            BareHub.quiesceAutoGc(r); // peer 直推本地仓库，见 BareHub 类注释
        }

        db = new HashMap<>();
        nextFileId = 100L;
        fileRepo = mock(ProjectFileRepository.class);
        when(fileRepo.findByProjectId(any())).thenAnswer(i -> {
            Long pid = i.getArgument(0);
            List<ProjectFile> out = new ArrayList<>();
            for (ProjectFile f : db.values()) if (f.getProjectId().equals(pid)) out.add(f);
            return out;
        });
        when(fileRepo.save(any(ProjectFile.class))).thenAnswer(i -> {
            ProjectFile p = i.getArgument(0);
            if (p.getId() == null) p.setId(nextFileId++);
            db.put(p.getId(), p);
            return p;
        });
        ProjectRepository projectRepo = mock(ProjectRepository.class);
        Project project = new Project();
        project.setId(7L);
        project.setUserId(1L);
        when(projectRepo.findById(7L)).thenReturn(Optional.of(project));
        manifestSvc = new ProjectTreeManifestService(fileRepo, repoSvc, new ObjectMapper(),
                mock(UserRepository.class), projectRepo);

        sessions = new HashMap<>();
        nextSessionId = 1L;
        WorkSessionRepository sessionRepo = mock(WorkSessionRepository.class);
        when(sessionRepo.save(any(WorkSession.class))).thenAnswer(i -> {
            WorkSession s = i.getArgument(0);
            if (s.getId() == null) s.setId(nextSessionId++);
            sessions.put(s.getId(), s);
            return s;
        });
        when(sessionRepo.findFirstByProjectIdAndStatusAndSessionType(any(), any(), any())).thenAnswer(i ->
                sessions.values().stream()
                        .filter(s -> s.getProjectId().equals(i.getArgument(0))
                                && s.getStatus() == i.getArgument(1)
                                && s.getSessionType() == i.getArgument(2))
                        .findFirst());
        when(sessionRepo.findByProjectIdAndStatusAndSessionTypeOrderByStartedAtDesc(any(), any(), any()))
                .thenAnswer(i -> sessions.values().stream()
                        .filter(s -> s.getProjectId().equals(i.getArgument(0))
                                && s.getStatus() == i.getArgument(1)
                                && s.getSessionType() == i.getArgument(2))
                        .sorted(Comparator.comparing(WorkSession::getStartedAt).reversed())
                        .toList());
        when(sessionRepo.findById(any())).thenAnswer(i -> Optional.ofNullable(sessions.get(i.getArgument(0))));

        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.initialize();

        svc = new WorkSessionService(repoSvc, manifestSvc, sessionRepo, scheduler, fileRepo, event -> {});
        svc.setDebounceMillis(60_000); // 测试里不让防抖自己触发，全部手动落版
    }

    // ---- helpers ------------------------------------------------------------

    private void write(String relPath, String content) throws Exception {
        Files.writeString(root.resolve("projects/7").resolve(relPath), content);
    }

    /** 写盘 + 手动落一笔存档。 */
    private void writeAndCommit(String relPath, String content) throws Exception {
        write(relPath, content);
        svc.commitNow(7L, 1L, "陆知微", null);
    }

    /** enable + 隐式开段 + 落一笔存档，让工作段真正处于 ACTIVE。 */
    private void enableAndStartSession() {
        svc.enableVersionRecording(7L, "陆知微", "lawyer@example.test");
        svc.onChangeSignal(7L, 1L, "陆知微");
        svc.commitNow(7L, 1L, "陆知微", null);
    }

    private WorkSession sessionOf(long id) {
        return sessions.get(id);
    }

    /** 工作段开着的时候，用 peer 仓库把服务端 master 推进一步。 */
    private void advanceMasterFromPeer(Path peerDir, String content) throws Exception {
        String url = repoSvc.gitDir(7L).toUri().toString();
        try (Git peer = Git.cloneRepository().setURI(url).setDirectory(peerDir.toFile())
                .setBranch("master").call()) {
            Files.writeString(peerDir.resolve("合同.txt"), content);
            peer.add().addFilepattern(".").call();
            peer.commit().setMessage("同事的工作\n\nX-AWD-Kind: session")
                    .setAuthor("同事", "peer@example.com").call();
            peer.push().setRefSpecs(new RefSpec("refs/heads/master:refs/heads/master")).call();
        }
    }

    // ---------------------------------------------------------------------

    @Test
    void endSessionOnAdvancedMainlineWithoutOverlapMergesCleanlyInOneCommit(@TempDir Path peer)
            throws Exception {
        enableAndStartSession();                       // helper：enable + onChangeSignal + commitNow
        writeAndCommit("我的文件.txt", "我的内容");      // 工作段里改不相干的文件
        advanceMasterFromPeer(peer, "同事的第二稿");
        WorkSessionService.SessionEndResult r =
                svc.endSession(7L, 1L, "陆知微", "两不相干");
        assertNull(r.conflict());
        assertNotNull(r.sha());
        // 双亲合并提交、两侧内容都在、清单同提交（地雷 #21 口径）
        List<VersionEntry> log = repoSvc.log(7L, "master", 10);
        assertEquals(2, log.get(0).parents().size());
        assertEquals("两不相干", log.get(0).message());
        assertEquals("同事的第二稿", Files.readString(root.resolve("projects/7/合同.txt")));
        assertEquals("我的内容", Files.readString(root.resolve("projects/7/我的文件.txt")));
        assertNotNull(repoSvc.readBlobAtCommit(7L, r.sha(), ".awd/tree.json"));
    }

    @Test
    void endSessionConflictStaysActiveAndResolvesWithBoth(@TempDir Path peer) throws Exception {
        enableAndStartSession();
        writeAndCommit("合同.txt", "我这边的第二稿");     // 与同事改同一文件 → 冲突
        advanceMasterFromPeer(peer, "同事的第二稿");
        WorkSessionService.SessionEndResult r =
                svc.endSession(7L, 1L, "陆知微", "撞车的工作");
        assertNull(r.sha());
        assertNotNull(r.conflict());
        assertTrue(r.conflict().conflictingPaths().contains("合同.txt"));
        assertEquals(WorkSession.Status.ACTIVE, sessionOf(r.conflict().sessionId()).getStatus());
        assertTrue(repoSvc.repositoryMerging(7L));

        WorkSessionService.SessionEndResult done = svc.resolveSessionEnd(7L,
                r.conflict().sessionId(),
                Map.of("合同.txt", WorkSessionService.Resolution.BOTH), 1L, "陆知微");
        assertNotNull(done.sha());
        assertFalse(repoSvc.repositoryMerging(7L));
        assertEquals(WorkSession.Status.MERGED, sessionOf(r.conflict().sessionId()).getStatus());
        assertEquals("同事的第二稿", Files.readString(root.resolve("projects/7/合同.txt")));
        // BOTH 的副本来自工作段侧
        assertTrue(Files.list(root.resolve("projects/7"))
                .map(p -> p.getFileName().toString())
                .anyMatch(n -> n.contains("来自") && n.contains("撞车的工作")));
        // 裁决结果落进提交尾注（spec 2026-09-14 §2.2）
        assertEquals(List.of(new VersionEntry.Resolution("合同.txt", "BOTH")),
                repoSvc.log(7L, done.sha(), 1).get(0).resolutions());
    }

    /** dev-board#3044：另存的那份刚写到盘上，文件夹对账就先登记了它：沿用那一条，标记跟过去。 */
    @Test
    void theSideBySideCopyReusesTheRowTheFolderCheckAlreadyAdded(@TempDir Path peer) throws Exception {
        ProjectFile origin = row(501L, "合同.txt");
        origin.setAiBlocked(true);
        when(fileRepo.findByProjectIdAndFilePathAndIsDeletedFalse(any(), any())).thenAnswer(i -> {
            String path = i.getArgument(1);
            return List.of(db.computeIfAbsent(900L, id -> row(id, path.substring(path.lastIndexOf('/') + 1))));
        });
        enableAndStartSession();
        writeAndCommit("合同.txt", "我这边的第二稿");
        advanceMasterFromPeer(peer, "同事的第二稿");
        WorkSessionService.SessionEndResult r = svc.endSession(7L, 1L, "陆知微", "撞车的工作");

        svc.resolveSessionEnd(7L, r.conflict().sessionId(),
                Map.of("合同.txt", WorkSessionService.Resolution.BOTH), 1L, "陆知微");

        List<ProjectFile> copies = db.values().stream().filter(f -> f.getName().contains("来自")).toList();
        assertEquals(1, copies.size(), copies.toString());
        assertEquals(900L, copies.get(0).getId());
        assertEquals(true, copies.get(0).getAiBlocked());
    }

    private ProjectFile row(long id, String name) {
        ProjectFile f = new ProjectFile();
        f.setId(id);
        f.setProjectId(7L);
        f.setUserId(1L);
        f.setName(name);
        f.setIsFolder(false);
        f.setIsDeleted(false);
        f.setFileType("txt");
        f.setSortOrder(0);
        f.setFilePath("projects/7/" + name);
        if (id < 900) db.put(id, f);
        return f;
    }

    @Test
    void abortSessionEndReturnsToBranchWithNothingLost(@TempDir Path peer) throws Exception {
        enableAndStartSession();
        writeAndCommit("合同.txt", "我这边的第二稿");
        advanceMasterFromPeer(peer, "同事的第二稿");
        WorkSessionService.SessionEndResult r = svc.endSession(7L, 1L, "陆知微", "撞车的工作");
        assertNotNull(r.conflict());

        String notice = svc.abortSessionEnd(7L);
        assertNotNull(notice);
        assertFalse(repoSvc.repositoryMerging(7L));
        // 回到工作段分支，内容原样
        WorkSession s = sessionOf(r.conflict().sessionId());
        assertEquals(WorkSession.Status.ACTIVE, s.getStatus());
        assertEquals(s.getBranchName(), repoSvc.currentBranch(7L));
        assertEquals("我这边的第二稿", Files.readString(root.resolve("projects/7/合同.txt")));
    }

    // ---- dev-board#3087：结束工作时 .awd/tree.json 冲突自动合并与降级提示 --------

    /**
     * 模拟真实桌面版：主线初始提交就带着 .awd/tree.json，然后再开启工作段。
     * （setUp 直接调 repoSvc.init 绕过了 enableVersionRecording 里的首笔清单写入，
     * 所以需要先把基线清单落到 master，才能复现两分支同时改动 .awd/tree.json 的真实冲突。）
     */
    private void startSessionWithBaselineManifest() {
        manifestSvc.writeToWorkTree(7L, manifestSvc.capture(7L));
        repoSvc.commitAll(7L, "基线清单", "session", null, "陆知微", "lawyer@example.test");
        svc.onChangeSignal(7L, 1L, "陆知微");
        svc.commitNow(7L, 1L, "陆知微", null);
    }

    /** 同事在 master 上带文件与清单一起推进；treeMutation 为 null 表示清单损坏。 */
    private void advanceMasterWithManifest(Path peerDir, Map<String, String> filesToWrite,
                                           Consumer<ObjectNode> treeMutation) throws Exception {
        ObjectMapper om = new ObjectMapper();
        String url = repoSvc.gitDir(7L).toUri().toString();
        try (Git peer = Git.cloneRepository().setURI(url).setDirectory(peerDir.toFile())
                .setBranch("master").call()) {
            BareHub.quiesceAutoGc(peer.getRepository());
            for (var e : filesToWrite.entrySet()) {
                Path target = peerDir.resolve(e.getKey());
                if (target.getParent() != null) Files.createDirectories(target.getParent());
                Files.writeString(target, e.getValue());
            }
            Path tree = peerDir.resolve(".awd/tree.json");
            if (treeMutation == null) {
                Files.writeString(tree, "{坏了");
            } else {
                ObjectNode json = (ObjectNode) om.readTree(Files.readAllBytes(tree));
                treeMutation.accept(json);
                Files.writeString(tree, om.writerWithDefaultPrettyPrinter().writeValueAsString(json));
            }
            peer.add().addFilepattern(".").call();
            peer.commit().setMessage("同事的工作\n\nX-AWD-Kind: session")
                    .setAuthor("同事", "peer@example.com").call();
            peer.push().setRefSpecs(new RefSpec("refs/heads/master:refs/heads/master")).call();
        }
    }

    private void addManifestNode(ObjectNode tree, String name, String uid, Boolean aiBlocked) {
        ArrayNode nodes = tree.withArray("nodes");
        ObjectNode node = nodes.addObject();
        node.putNull("id");
        node.putNull("parentId");
        node.put("name", name);
        node.put("isFolder", false);
        node.put("fileType", "txt");
        node.put("sortOrder", nodes.size());
        node.putNull("filePath");
        node.put("isDeleted", false);
        node.putNull("userId");
        node.put("uid", uid);
        node.putNull("parentUid");
        node.put("relPath", name);
        node.put("author", "peer");
        if (aiBlocked != null) node.put("aiBlocked", aiBlocked);
        else node.putNull("aiBlocked");
    }

    private ProjectFile findRowByName(String name) {
        return db.values().stream()
                .filter(f -> name.equals(f.getName()) && !Boolean.TRUE.equals(f.getIsDeleted()))
                .findFirst().orElse(null);
    }

    /**
     * dev-board#3087 场景 (a)：结束工作时只有 .awd/tree.json 冲突（两边各新增不同文件，
     * 均修改清单且各自带「不给 AI 看」标记）。程序必须自动合并清单直接收尾，
     * 不弹窗、不卡在 MERGING、不丢任何一边的文件与「不给 AI 看」标记。
     */
    @Test
    void endSessionAutoMergesManifestOnlyConflictWithoutLosingFilesOrAiMarks(@TempDir Path peer)
            throws Exception {
        ProjectFile contract = row(501L, "合同.txt");
        contract.setUid("u-contract");
        startSessionWithBaselineManifest();

        // 我这边新增普通文件 + 密件，写入数据库与工作段提交（改动 .awd/tree.json）
        ProjectFile myDoc = row(502L, "我的文件.txt");
        myDoc.setUid("u-my-doc");
        ProjectFile mySecret = row(503L, "我的密件.txt");
        mySecret.setUid("u-my-secret");
        mySecret.setAiBlocked(true);
        write("我的文件.txt", "我的普通内容");
        writeAndCommit("我的密件.txt", "我的保密内容");

        // 同事在 master 上新增不同文件 + 密件，并把共享的合同标为不给 AI 看（同时改动 .awd/tree.json）
        advanceMasterWithManifest(peer,
                Map.of("同事文件.txt", "同事的普通内容", "同事密件.txt", "同事的保密内容"),
                tree -> {
                    for (JsonNode n : tree.withArray("nodes")) {
                        if ("合同.txt".equals(n.path("relPath").asText())) {
                            ((ObjectNode) n).put("aiBlocked", true);
                        }
                    }
                    addManifestNode(tree, "同事文件.txt", "u-peer-doc", null);
                    addManifestNode(tree, "同事密件.txt", "u-peer-secret", true);
                });

        WorkSessionService.SessionEndResult r = svc.endSession(7L, 1L, "陆知微", "仅清单冲突收尾");

        assertNull(r.conflict(), "只有内部清单冲突时不能弹空裁决窗");
        assertNotNull(r.sha(), "应自动合并清单并生成双亲合并提交");
        assertFalse(repoSvc.repositoryMerging(7L), "收尾后不能停在 MERGING");
        assertEquals(WorkSession.Status.MERGED, sessions.values().iterator().next().getStatus());

        // 两边文件全部在盘上且在库里
        assertEquals("初稿", Files.readString(root.resolve("projects/7/合同.txt")));
        assertEquals("我的普通内容", Files.readString(root.resolve("projects/7/我的文件.txt")));
        assertEquals("我的保密内容", Files.readString(root.resolve("projects/7/我的密件.txt")));
        assertEquals("同事的普通内容", Files.readString(root.resolve("projects/7/同事文件.txt")));
        assertEquals("同事的保密内容", Files.readString(root.resolve("projects/7/同事密件.txt")));

        assertNotNull(findRowByName("合同.txt"));
        assertNotNull(findRowByName("我的文件.txt"));
        assertNotNull(findRowByName("我的密件.txt"));
        assertNotNull(findRowByName("同事文件.txt"));
        assertNotNull(findRowByName("同事密件.txt"));

        // 两边的「不给 AI 看」标记在数据库和合并后的清单里都保留，未标记文件不误标
        assertEquals(Boolean.TRUE, findRowByName("我的密件.txt").getAiBlocked());
        assertEquals(Boolean.TRUE, findRowByName("同事密件.txt").getAiBlocked());
        assertEquals(Boolean.TRUE, findRowByName("合同.txt").getAiBlocked());
        assertNull(findRowByName("我的文件.txt").getAiBlocked());
        assertNull(findRowByName("同事文件.txt").getAiBlocked());

        TreeManifest merged = manifestSvc.readAtRef(7L, r.sha());
        assertNotNull(merged);
        Map<String, TreeManifest.Node> byRel = new HashMap<>();
        for (TreeManifest.Node n : merged.nodes()) byRel.put(n.relPath(), n);
        assertEquals(Boolean.TRUE, byRel.get("我的密件.txt").aiBlocked());
        assertEquals(Boolean.TRUE, byRel.get("同事密件.txt").aiBlocked());
        assertEquals(Boolean.TRUE, byRel.get("合同.txt").aiBlocked());
        assertNotEquals(Boolean.TRUE, byRel.get("我的文件.txt").aiBlocked());
        assertNotEquals(Boolean.TRUE, byRel.get("同事文件.txt").aiBlocked());
    }

    /**
     * dev-board#3087 场景 (b)：.awd/tree.json 与普通文件同时冲突。
     * 裁决窗只列出普通文件（不露 .awd/tree.json），用户裁决后清单自动合并收尾，
     * 两边非冲突文件与「不给 AI 看」标记全部保留。
     */
    @Test
    void endSessionWithManifestAndNormalFileConflictResolvesCleanlyAndKeepsAllFilesAndAiMarks(@TempDir Path peer)
            throws Exception {
        ProjectFile contract = row(501L, "合同.txt");
        contract.setUid("u-contract");
        startSessionWithBaselineManifest();

        ProjectFile mySecret = row(502L, "我的密件.txt");
        mySecret.setUid("u-my-secret");
        mySecret.setAiBlocked(true);
        write("合同.txt", "我这边的第二稿");
        writeAndCommit("我的密件.txt", "我的保密内容");

        advanceMasterWithManifest(peer,
                Map.of("合同.txt", "同事的第二稿", "同事密件.txt", "同事的保密内容"),
                tree -> addManifestNode(tree, "同事密件.txt", "u-peer-secret", true));

        WorkSessionService.SessionEndResult r = svc.endSession(7L, 1L, "陆知微", "混合冲突收尾");

        assertNull(r.sha());
        assertNotNull(r.conflict());
        assertTrue(repoSvc.conflictingPaths(7L).contains(ProjectTreeManifestService.MANIFEST_PATH),
                "防假阳性：索引里 .awd/tree.json 确实同时冲突");
        assertEquals(List.of("合同.txt"), r.conflict().conflictingPaths(),
                "裁决清单只展示普通文件，不展示内部清单");

        WorkSessionService.SessionEndResult done = svc.resolveSessionEnd(7L,
                r.conflict().sessionId(),
                Map.of("合同.txt", WorkSessionService.Resolution.BOTH), 1L, "陆知微");

        assertNotNull(done.sha());
        assertFalse(repoSvc.repositoryMerging(7L));
        assertEquals(WorkSession.Status.MERGED, sessionOf(r.conflict().sessionId()).getStatus());
        assertEquals("同事的第二稿", Files.readString(root.resolve("projects/7/合同.txt")));
        assertEquals("我的保密内容", Files.readString(root.resolve("projects/7/我的密件.txt")));
        assertEquals("同事的保密内容", Files.readString(root.resolve("projects/7/同事密件.txt")));
        assertEquals(Boolean.TRUE, findRowByName("我的密件.txt").getAiBlocked());
        assertEquals(Boolean.TRUE, findRowByName("同事密件.txt").getAiBlocked());
    }

    /**
     * dev-board#3087：仅内部清单冲突但对方清单损坏无法自动合并时，
     * 必须安全退回工作分支（不卡在空裁决窗口的 MERGING 态），并给出用户看得懂的说明和继续办法（无工程术语）。
     */
    @Test
    void endSessionRestoresBranchAndGivesPlainGuidanceWhenManifestCannotBeAutoMerged(@TempDir Path peer)
            throws Exception {
        ProjectFile contract = row(501L, "合同.txt");
        contract.setUid("u-contract");
        startSessionWithBaselineManifest();

        WorkSession active = sessions.values().iterator().next();
        ProjectFile myDoc = row(502L, "我的文件.txt");
        myDoc.setUid("u-my-doc");
        writeAndCommit("我的文件.txt", "我的内容");

        advanceMasterWithManifest(peer, Map.of("同事文件.txt", "同事内容"), null);

        VersionException e = assertThrows(VersionException.class,
                () -> svc.endSession(7L, 1L, "陆知微", "清单损坏收尾"));

        assertTrue(e.isUserFacing(), "合并不了时必须给用户看得懂的提示，不能退化成通用技术报错");
        String msg = e.getMessage();
        assertFalse(msg.contains(".awd") || msg.contains("tree.json") || msg.toLowerCase().contains("json")
                || msg.toLowerCase().contains("git") || msg.contains("清单") || msg.contains("分支")
                || msg.contains("主线"), "提示不能包含工程术语: " + msg);
        assertTrue(msg.contains("改动都还在") && (msg.contains("重试") || msg.contains("继续")),
                "提示要说明改动安全并给出继续办法: " + msg);

        assertFalse(repoSvc.repositoryMerging(7L), "不能把仓库留在空的 MERGING 态");
        assertEquals(active.getBranchName(), repoSvc.currentBranch(7L), "必须切回用户自己的工作分支");
        assertEquals(WorkSession.Status.ACTIVE, sessions.get(active.getId()).getStatus());
        assertEquals("我的内容", Files.readString(root.resolve("projects/7/我的文件.txt")));
    }

    /**
     * dev-board#3087：普通文件 + 损坏的内部清单同时冲突，用户做完普通文件裁决后清单合并不了时，
     * 给出看得懂的说明和继续办法，用户点「先不收尾」可无损退回工作分支。
     */
    @Test
    void resolveSessionEndGivesPlainGuidanceWhenManifestIsCorrupted(@TempDir Path peer) throws Exception {
        ProjectFile contract = row(501L, "合同.txt");
        contract.setUid("u-contract");
        startSessionWithBaselineManifest();

        WorkSession active = sessions.values().iterator().next();
        writeAndCommit("合同.txt", "我这边的第二稿");
        advanceMasterWithManifest(peer, Map.of("合同.txt", "同事的第二稿"), null);

        WorkSessionService.SessionEndResult r = svc.endSession(7L, 1L, "陆知微", "损坏清单混合冲突");
        assertNotNull(r.conflict());
        assertEquals(List.of("合同.txt"), r.conflict().conflictingPaths());

        VersionException e = assertThrows(VersionException.class,
                () -> svc.resolveSessionEnd(7L, r.conflict().sessionId(),
                        Map.of("合同.txt", WorkSessionService.Resolution.DRAFT), 1L, "陆知微"));

        assertTrue(e.isUserFacing());
        String msg = e.getMessage();
        assertFalse(msg.contains(".awd") || msg.contains("tree.json") || msg.toLowerCase().contains("json")
                || msg.toLowerCase().contains("git") || msg.contains("清单") || msg.contains("分支")
                || msg.contains("主线"), "提示不能包含工程术语: " + msg);
        assertTrue(msg.contains("先不收尾"), "裁决窗里失败时要告诉用户可点先不收尾退出来: " + msg);

        // 用户按提示点「先不收尾」能无损回到工作分支
        svc.abortSessionEnd(7L);
        assertFalse(repoSvc.repositoryMerging(7L));
        assertEquals(active.getBranchName(), repoSvc.currentBranch(7L));
        assertEquals("我这边的第二稿", Files.readString(root.resolve("projects/7/合同.txt")));
    }
}
