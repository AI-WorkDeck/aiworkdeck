// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba;

import com.checkba.controller.SensitiveController;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.RememberedAiMarkRepository;
import com.checkba.service.AiBlockedFeature;
import com.checkba.service.LocalProjectService;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectFileService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.version.BareHub;
import com.checkba.version.IncomingFiles;
import com.checkba.version.ProjectRepoService;
import com.checkba.version.ProjectTreeManifestService;
import com.checkba.version.WorkSessionService;
import com.checkba.version.WorkSessionService.Resolution;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.storage.file.FileBasedConfig;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.util.FS;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * 本地文件夹项目：文件先写到盘上、过一会儿才登记和打标的几处（同事的版本、另一稿、退回、恢复原文）。
 * 中间这段时间文件夹对账照常跑，「不给 AI 看」的文件一刻也不能让 AI 读到（dev-board#3044）。
 */
@SpringBootTest(properties = {
        "AWD_BACKEND_ACCESS_TOKEN=synthetic-test-launch",
        "spring.datasource.url=jdbc:h2:mem:incoming-files;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1"
})
@AutoConfigureMockMvc
@DirtiesContext
@ActiveProfiles("desktop")
class LocalFolderIncomingFilesTest {
    private static final String SECRET = "密件.txt", CONTRACT = "合同.txt", ME = "陆知微";
    @TempDir static Path temp;
    private static String previousHome;

    @DynamicPropertySource static void storage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> temp.resolve("data").toString());
    }
    @BeforeAll static void isolateHome() {
        previousHome = System.getProperty("user.home");
        System.setProperty("user.home", temp.resolve("home").toString());
    }
    @AfterAll static void restoreHome() { System.setProperty("user.home", previousHome); }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper om;
    @Autowired ApplicationContext context;
    @Autowired ProjectFileRepository files;
    @Autowired ProjectRepository projects;
    @Autowired RememberedAiMarkRepository remembered;
    @Autowired LocalProjectService localProjects;
    @Autowired ProjectFileAccessService access;
    @Autowired ProjectStorageResolver places;
    @Autowired ProjectRepoService repo;
    @Autowired WorkSessionService versions;
    @Autowired SensitiveController sensitive;
    @MockitoSpyBean ProjectTreeManifestService manifests;
    @MockitoSpyBean ProjectFileService service;

    private static int matters;
    private final ExecutorService other = Executors.newCachedThreadPool();
    private final List<String> registeredEarly = new CopyOnWriteArrayList<>();
    private Path root;
    private long project;
    private long user;

    @AfterEach void stop() { other.shutdownNow(); }

    // ---- 冲突等人裁决 ----

    @Test void whileAConflictWaitsTheAiCannotReadWhatAColleagueMarked() throws Exception {
        var conflict = conflictWith(tree -> node(tree, SECRET, true), Map.of(SECRET, "原告刘某", "普通.txt", "公开内容"));
        reconcileElsewhere();
        assertKept(SECRET);
        assertReadable("普通.txt");
        restart();
        assertKept(SECRET);
        // 律师这时自己放进来的文件照常出现
        write("新放.txt", "我自己的");
        reconcileElsewhere();
        assertReadable("新放.txt");
        ProjectFile kept = rowAt(SECRET);
        assertNotNull(access.aiRefusal(kept));
        assertTrue(access.aiBlockedFiles(project).stream().anyMatch(f -> f.getId().equals(kept.getId())), "its name is hidden too");

        versions.resolveSessionEnd(project, conflict.sessionId(), Map.of(CONTRACT, Resolution.BOTH), user, ME);
        reconcileElsewhere();
        assertEquals(Boolean.TRUE, rowAt(SECRET).getAiBlocked());
        assertKept(SECRET);
        assertReadable("普通.txt");
        assertReadable("新放.txt");
        assertReadable(CONTRACT);
        assertSingleRows();
        assertNoneIncoming();
    }

    @Test void anUnreadableListFromTheColleagueKeepsEverythingTheyBrought() throws Exception {
        conflictWith(null, Map.of(SECRET, "原告刘某"));
        reconcileElsewhere();
        assertKept(SECRET);
        assertKept(CONTRACT);
        restart();
        assertKept(SECRET);
        write("新放.txt", "我自己的");
        reconcileElsewhere();
        assertReadable("新放.txt");

        versions.abortSessionEnd(project);
        reconcileElsewhere();
        assertFalse(Files.exists(root.resolve(SECRET)));
        assertReadable(CONTRACT);
        assertReadable("新放.txt");
        assertEquals(List.of(), remembered.findByProjectIdAndFileUidIsNull(project));
        assertNoneIncoming();
    }

    /** 清单读不出来、又没有别的标记可依的文件：登记后留下「推测」的标记，律师可以改回。 */
    @Test void whatAnUnreadableListBroughtEndsUpWithAGuessedMark() throws Exception {
        session();
        peer(null, Map.of(SECRET, "原告刘某"));
        context.getBean(IncomingFiles.class).receive(project, "HEAD", List.of("master"), () -> {
            try { write(SECRET, "原告刘某"); } catch (Exception e) { throw new IllegalStateException(e); }
            return null;
        });
        reconcileElsewhere();
        assertNoneIncoming();
        assertKept(SECRET);
        assertEquals(Boolean.TRUE, rowAt(SECRET).getAiBlocked());
        assertEquals(Boolean.TRUE, rowAt(SECRET).getAiBlockGuessed());
        api(HttpMethod.PUT, "/api/projects/" + project + "/files/" + rowAt(SECRET).getId() + "/ai-access", Map.of("aiBlocked", false));
        reconcileElsewhere();
        assertReadable(SECRET);
    }

    // ---- 总开关关着（0.100.0，dev-board#2801）：只给同事清单里明确标了的文件留标记 ----

    /** 同事那一版没有清单：处理完后不留永久标记，也不同步给同事。 */
    @Test void switchedOffAMissingListLeavesNoMark() throws Exception {
        boolean before = AiBlockedFeature.set(false);
        try {
            receiveFromPeer(MISSING_TREE);
            assertNull(rowAt(SECRET).getAiBlocked());
            assertReadable(SECRET);
            assertNoMarkSynced();
        } finally { AiBlockedFeature.set(before); }
    }

    /** 同事那一版的清单读不出来：同上。 */
    @Test void switchedOffAnUnreadableListLeavesNoMark() throws Exception {
        boolean before = AiBlockedFeature.set(false);
        try {
            receiveFromPeer(null);
            assertNull(rowAt(SECRET).getAiBlocked());
            assertReadable(SECRET);
            assertNoMarkSynced();
        } finally { AiBlockedFeature.set(before); }
    }

    /** 清单里明确标了的照样留标记，同一版带来的别的文件不标。 */
    @Test void switchedOffOnlyWhatTheListMarksIsKept() throws Exception {
        boolean before = AiBlockedFeature.set(false);
        try {
            session();
            peer(tree -> node(tree, SECRET, true), Map.of(SECRET, "原告刘某", "普通.txt", "公开内容"));
            context.getBean(IncomingFiles.class).receive(project, "HEAD", List.of("master"), () -> {
                try { write(SECRET, "原告刘某"); write("普通.txt", "公开内容"); } catch (Exception e) { throw new IllegalStateException(e); }
                return null;
            });
            reconcileElsewhere();
            assertNoneIncoming();
            assertEquals(Boolean.TRUE, rowAt(SECRET).getAiBlocked());
            assertKept(SECRET);
            assertNull(rowAt("普通.txt").getAiBlocked());
            assertReadable("普通.txt");
        } finally { AiBlockedFeature.set(before); }
    }

    /** 没有清单时，恢复材料与本机已知是复敏出来的那份仍留标记（不靠清单）。 */
    @Test void switchedOffRecoveryMaterialAndRestoredFilesKeepTheirMarkWithoutAList() throws Exception {
        boolean before = AiBlockedFeature.set(false);
        try {
            session();
            write(RESTORED, "联系人刘某 13800000000");
            reconcileElsewhere();
            versions.commitNow(project, user, ME, "复敏出来的那份");
            files.markAiBlockRestored(rowAt(RESTORED).getId()); // 本机已知是复敏出来的；标记本身还没人定
            assertEquals(Boolean.TRUE, rowAt(RESTORED).getAiBlockRestored());
            assertNull(rowAt(RESTORED).getAiBlocked());
            peer(MISSING_TREE, Map.of(RECOVERY, "加密材料", RESTORED, "联系人刘某 13900000000"));
            context.getBean(IncomingFiles.class).receive(project, "HEAD", List.of("master"), () -> {
                try { write(RECOVERY, "加密材料"); write(RESTORED, "联系人刘某 13900000000"); } catch (Exception e) { throw new IllegalStateException(e); }
                return null;
            });
            reconcileElsewhere();
            assertNoneIncoming();
            assertAll(() -> assertEquals(Boolean.TRUE, rowAt(RECOVERY).getAiBlocked(), "recovery material"),
                    () -> assertEquals(Boolean.TRUE, rowAt(RESTORED).getAiBlocked(), "restored file"));
        } finally { AiBlockedFeature.set(before); }
    }
    private static final String RECOVERY = "复敏/联系方式.awd-recovery", RESTORED = "复敏/联系方式.txt";

    /** 开着时照旧：没有清单的那一版带来的文件都留推测的标记。 */
    @Test void switchedOnAMissingListStillEndsUpWithAGuessedMark() throws Exception {
        boolean before = AiBlockedFeature.set(true);
        try {
            receiveFromPeer(MISSING_TREE);
            assertEquals(Boolean.TRUE, rowAt(SECRET).getAiBlocked());
            assertEquals(Boolean.TRUE, rowAt(SECRET).getAiBlockGuessed());
            assertKept(SECRET);
        } finally { AiBlockedFeature.set(before); }
    }

    private static final Consumer<ObjectNode> MISSING_TREE = tree -> { };

    private void receiveFromPeer(Consumer<ObjectNode> change) throws Exception {
        session();
        peer(change, Map.of(SECRET, "原告刘某"));
        context.getBean(IncomingFiles.class).receive(project, "HEAD", List.of("master"), () -> {
            try { write(SECRET, "原告刘某"); } catch (Exception e) { throw new IllegalStateException(e); }
            return null;
        });
        reconcileElsewhere();
        assertNoneIncoming();
    }

    private void assertNoMarkSynced() {
        assertTrue(manifests.capture(project).nodes().stream().noneMatch(n -> Boolean.TRUE.equals(n.aiBlocked())), "no mark goes to colleagues");
    }

    /** 律师自己点了「可以给 AI 看」，就按律师的。 */
    @Test void theLawyersOwnChoiceWinsWhileItWaits() throws Exception {
        conflictWith(tree -> node(tree, SECRET, true), Map.of(SECRET, "原告刘某"));
        reconcileElsewhere();
        assertKept(SECRET);
        api(HttpMethod.PUT, "/api/projects/" + project + "/files/" + rowAt(SECRET).getId() + "/ai-access", Map.of("aiBlocked", false));
        assertReadable(SECRET);
    }

    /** 冲突那一份自己被同事标了：两份都留时，两份都不给看。 */
    @Test void bothCopiesOfAFileTheColleagueMarkedAreKept() throws Exception {
        var conflict = conflictWith(tree -> tree.withArray("nodes").forEach(n -> {
            if (CONTRACT.equals(n.path("relPath").asText())) ((ObjectNode) n).put("aiBlocked", true);
        }), Map.of());
        reconcileElsewhere();
        assertKept(CONTRACT);
        List<String> readable = duringManifestSync("合同");
        versions.resolveSessionEnd(project, conflict.sessionId(), Map.of(CONTRACT, Resolution.BOTH), user, ME);
        assertEquals(2, disk().stream().filter(p -> p.startsWith("合同")).count());
        assertEquals(List.of(), readable);
        reconcileElsewhere();
        List<ProjectFile> copies = live().stream().filter(f -> f.getName().startsWith("合同")).toList();
        assertEquals(2, copies.size());
        assertTrue(copies.stream().noneMatch(ProjectFileAccessService::canAiRead), copies.toString());
        assertSingleRows();
    }

    /** 原文件在文件树里没有行，另存的那一份就没有行可以继承标记，由后面的对账登记：照样不给看。 */
    @Test void aCopyWhoseOriginalHasNoRowIsKeptToo() throws Exception {
        var conflict = conflictWith(tree -> tree.withArray("nodes").forEach(n -> {
            if (CONTRACT.equals(n.path("relPath").asText())) ((ObjectNode) n).put("aiBlocked", true);
        }), Map.of());
        files.delete(rowAt(CONTRACT));
        versions.resolveSessionEnd(project, conflict.sessionId(), Map.of(CONTRACT, Resolution.BOTH), user, ME);
        restart();
        reconcileElsewhere();
        List<String> copies = disk().stream().filter(p -> p.startsWith("合同")).toList();
        assertEquals(2, copies.size());
        for (String copy : copies) assertKept(copy);
        assertSingleRows();
    }

    @Test void aFolderTheReconcileAlreadyRegisteredIsUsedNotRepeated() throws Exception {
        var conflict = conflictWith(tree -> {
            long folder = node(tree, "同事的夹", null);
            ((ObjectNode) last(tree)).put("isFolder", true).putNull("fileType");
            node(tree, "同事的夹/" + SECRET, true);
            ((ObjectNode) last(tree)).put("parentId", folder).put("parentUid", "peer-同事的夹");
        }, Map.of("同事的夹/" + SECRET, "原告刘某"));
        reconcileElsewhere();
        long registered = live().stream().filter(f -> f.getName().equals("同事的夹")).findFirst().orElseThrow().getId();
        assertKept("同事的夹/" + SECRET);
        versions.resolveSessionEnd(project, conflict.sessionId(), Map.of(CONTRACT, Resolution.MAIN), user, ME);
        // 对账会把重复的并回去，所以对账之前先看一次
        assertEquals(List.of(registered), live().stream().filter(f -> f.getName().equals("同事的夹")).map(ProjectFile::getId).toList());
        assertSingleRows();
        reconcileElsewhere();
        assertEquals(List.of(registered), live().stream().filter(f -> f.getName().equals("同事的夹")).map(ProjectFile::getId).toList());
        assertEquals(registered, rowAt("同事的夹/" + SECRET).getParentId());
        assertKept("同事的夹/" + SECRET);
        assertSingleRows();
    }

    /** 版本记录目录属于另一个项目：版本记录暂停，文件照常可用（dev-board#2204）。 */
    @Test void aRepositoryOfAnotherProjectDoesNotStopTheFiles() throws Exception {
        session();
        versions.commitNow(project, user, ME, "起点");
        Path git = repo.gitDir(project);
        FileBasedConfig config = new FileBasedConfig(git.resolve("config").toFile(), FS.DETECTED);
        config.load();
        config.setString("awd", null, "projectUid", "another-project");
        config.setString("awd", null, "localRoot", "/another/folder");
        config.save();
        ((Map<?, ?>) ReflectionTestUtils.getField(ReflectionTestUtils.getField(repo, "identityGuard"), "verified")).clear();
        assertFalse(repo.ownsRepository(project));
        for (String left : new String[]{null, "MERGE_HEAD", "awd-incoming"}) {
            if (left != null) Files.writeString(git.resolve(left), left.equals("MERGE_HEAD") ? "0".repeat(40) + "\n"
                    : "{\"head\":null,\"paths\":[\"" + CONTRACT + "\"]}");
            restart();
            write("新放" + left + ".txt", "我自己的");
            reconcileElsewhere();
            assertReadable("新放" + left + ".txt");
            assertReadable(CONTRACT);
        }
    }

    // ---- 短间隙：盘上已经有了，登记还没跟上 ----

    @Test void aCleanMergeNeverShowsAMarkedFile() throws Exception {
        // 我这边只改已有文件的内容：两边都动清单会在 tree.json 上撞车，就不是干净合并了
        write0("我的.txt", "原来的");
        session();
        write("我的.txt", "我的");
        versions.commitNow(project, user, ME, "我的一步");
        peer(tree -> node(tree, SECRET, true), Map.of(SECRET, "原告刘某"));
        List<String> readable = duringManifestSync();
        assertNull(versions.endSession(project, user, ME, "两不相干").conflict());
        assertEquals(List.of(), readable);
        assertEquals(List.of(), registeredEarly, "the reconcile stays out until the list is in");
        reconcileElsewhere();
        assertKept(SECRET);
        assertSingleRows();
        assertNoneIncoming();
    }

    /** dev-board#3087 场景 (a)：真实 JPA + 本地文件夹下，仅 .awd/tree.json 冲突自动合并，两边文件与「不给 AI 看」标记全保留。 */
    @Test void aManifestOnlyConflictAutoMergesAndKeepsBothSidesFilesAndMarks() throws Exception {
        session();
        write("我的普通.txt", "我的普通内容");
        write("我的密件.txt", "我的保密内容");
        reconcileElsewhere();
        block("我的密件.txt");
        versions.commitNow(project, user, ME, "我新增了两份文件");

        peer(tree -> {
            // node() 从 CONTRACT 复制模板，先建未标记节点再给 CONTRACT 打标
            node(tree, "同事普通.txt", null);
            node(tree, SECRET, true);
            tree.withArray("nodes").forEach(n -> {
                if (CONTRACT.equals(n.path("relPath").asText())) ((ObjectNode) n).put("aiBlocked", true);
            });
        }, Map.of("同事普通.txt", "同事普通内容", SECRET, "原告刘某"));

        List<String> readable = duringManifestSync();
        var result = versions.endSession(project, user, ME, "两边都新增文件");
        assertNull(result.conflict(), "仅内部清单冲突不得弹空裁决窗");
        assertNotNull(result.sha());
        assertFalse(repo.repositoryMerging(project));
        assertEquals(List.of(), readable);
        assertEquals(List.of(), registeredEarly, "the reconcile stays out until the list is in");

        reconcileElsewhere();
        assertEquals(Set.of(CONTRACT, "我的普通.txt", "我的密件.txt", "同事普通.txt", SECRET), disk());
        assertKept("我的密件.txt");
        assertKept(SECRET);
        assertKept(CONTRACT);
        assertReadable("我的普通.txt");
        assertReadable("同事普通.txt");
        assertSingleRows();
        assertNoneIncoming();
    }

    /** dev-board#3087 场景 (b)：真实 JPA + 本地文件夹下，.awd/tree.json 与普通文件同时冲突，裁决后两边文件与「不给 AI 看」标记全保留。 */
    @Test void aManifestAndNormalFileConflictKeepsBothSidesFilesAndMarksAfterResolution() throws Exception {
        session();
        write(CONTRACT, "我这边的第二稿");
        write("我的密件.txt", "我的保密内容");
        reconcileElsewhere();
        block("我的密件.txt");
        versions.commitNow(project, user, ME, "我改了合同并新增密件");

        peer(tree -> node(tree, SECRET, true), Map.of(CONTRACT, "同事的第二稿", SECRET, "原告刘某"));

        var end = versions.endSession(project, user, ME, "混合冲突");
        assertNotNull(end.conflict());
        assertEquals(List.of(CONTRACT), end.conflict().conflictingPaths());
        reconcileElsewhere();
        assertKept(SECRET);
        assertKept("我的密件.txt");

        var resolved = versions.resolveSessionEnd(project, end.conflict().sessionId(),
                Map.of(CONTRACT, Resolution.BOTH), user, ME);
        assertNotNull(resolved.sha());
        assertFalse(repo.repositoryMerging(project));
        reconcileElsewhere();
        assertKept("我的密件.txt");
        assertKept(SECRET);
        assertTrue(disk().contains("我的密件.txt"));
        assertTrue(disk().contains(SECRET));
        assertEquals(2, disk().stream().filter(p -> p.startsWith("合同")).count());
        assertSingleRows();
        assertNoneIncoming();
    }

    @Test void changingDraftsNeverShowsAMarkedFile() throws Exception {
        session();
        versions.commitNow(project, user, ME, "起点");
        long draft = versions.createDraft(project, null, "第二稿", user, ME).draft().getId();
        write(SECRET, "原告刘某");
        reconcileElsewhere();
        block(SECRET);
        versions.commitNow(project, user, ME, "稿上加密件");
        versions.switchToMainline(project, user, ME);
        reconcileElsewhere();
        assertFalse(Files.exists(root.resolve(SECRET)));
        // 标记只记在那一稿的清单里（稿是从同事那里来的），本机的行还没人决定过
        files.findByProjectId(project).stream().filter(f -> SECRET.equals(f.getName()))
                .forEach(f -> files.updateAiBlock(f.getId(), null, null, null, null, false));
        remembered.deleteAll();
        List<String> readable = duringManifestSync();
        versions.switchToDraft(project, draft, user, ME);
        assertEquals(List.of(), readable);
        reconcileElsewhere();
        assertKept(SECRET);
        assertSingleRows();
        versions.switchToMainline(project, user, ME);
        versions.discardSession(project, user);
        assertTrue(versions.adoptDraft(project, draft, user, ME).success());
        assertEquals(List.of(), readable);
        reconcileElsewhere();
        assertKept(SECRET);
        assertSingleRows();
        assertNoneIncoming();
    }

    @Test void goingBackToAnEarlierVersionNeverShowsAMarkedFile() throws Exception {
        write0(SECRET, "原告刘某");
        session();
        block(SECRET);
        String earlier = versions.commitNow(project, user, ME, "有密件");
        Files.delete(root.resolve(SECRET));
        reconcileElsewhere();
        versions.commitNow(project, user, ME, "删了密件");
        List<String> readable = duringManifestSync();
        versions.revertTo(project, earlier, user, ME);
        assertEquals(List.of(), readable);
        reconcileElsewhere();
        assertKept(SECRET);
        assertSingleRows();
        assertNoneIncoming();
    }

    // ---- 恢复原文 ----

    @Test void aRestoredOriginalIsNeverRegisteredWithoutItsMark() throws Exception {
        long redacted = redacted();
        List<String> readable = new CopyOnWriteArrayList<>();
        Set<String> before = paths();
        doAnswer(call -> {
            reconcileElsewhere();
            live().stream().filter(f -> !Boolean.TRUE.equals(f.getIsFolder()) && !before.contains(f.getFilePath())).filter(ProjectFileAccessService::canAiRead)
                    .forEach(f -> readable.add(f.getFilePath()));
            return call.callRealMethod();
        }).when(service).createAiBlockedFile(any(), any(), any(), any(), any(), any(), any(), any());
        assertEquals(200, restore(redacted).getStatusCode().value());
        assertEquals(List.of(), readable);
        reconcileElsewhere();
        List<ProjectFile> added = live().stream().filter(f -> !before.contains(f.getFilePath())).toList();
        assertEquals(1, added.size(), added.toString());
        assertFalse(ProjectFileAccessService.canAiRead(added.get(0)));
        assertTrue(Files.readString(places.resolve(added.get(0).getFilePath())).contains("13800138000"));
        assertSingleRows();
    }

    @Test void aRestoreThatFailsLeavesNoOriginalBehind() throws Exception {
        for (boolean atCommit : new boolean[]{false, true}) {
            long redacted = redacted();
            reconcileElsewhere();
            Set<String> before = paths(), onDisk = disk();
            doAnswer(call -> {
                reconcileElsewhere();
                if (!atCommit) throw new IllegalStateException("synthetic");
                Object saved = call.callRealMethod();
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void beforeCommit(boolean readOnly) { throw new IllegalStateException("synthetic"); }
                });
                return saved;
            }).when(service).createAiBlockedFile(any(), any(), any(), any(), any(), any(), any(), any());
            assertEquals(500, restore(redacted).getStatusCode().value());
            reset(service);
            assertEquals(onDisk, disk(), "atCommit=" + atCommit);
            reconcileElsewhere();
            assertEquals(before, paths(), "atCommit=" + atCommit);
        }
    }

    // ---- 辅助 ----

    private long redacted() throws Exception {
        newRoot();
        write("联系方式.txt", "电话 13800138000，请尽快联系。");
        open();
        ResponseEntity<?> made = sensitive.executeAs(new SensitiveController.Request(rowAt("联系方式.txt").getId(), List.of("PHONE"), "TOKEN",
                null, null, "synthetic-1", null), user, "desensitize");
        assertEquals(200, made.getStatusCode().value(), String.valueOf(made.getBody()));
        return ((ProjectFile) ((Map<?, ?>) made.getBody()).get("file")).getId();
    }
    private ResponseEntity<?> restore(long redacted) {
        return sensitive.executeAs(new SensitiveController.Request(redacted, null, null, null, null, "synthetic-1", null), user, "restore");
    }
    private Set<String> paths() { return live().stream().map(ProjectFile::getFilePath).collect(Collectors.toSet()); }
    private Set<String> disk() throws Exception {
        try (Stream<Path> all = Files.walk(root)) {
            return all.filter(Files::isRegularFile).map(p -> root.relativize(p).toString())
                    .filter(p -> !p.startsWith(".")).collect(Collectors.toCollection(TreeSet::new));
        }
    }

    /** 清单每次要同步进登记之前（盘上已经写好），让对账跑一遍并看 AI 读不读得到。 */
    private List<String> duringManifestSync() { return duringManifestSync("密件"); }
    private List<String> duringManifestSync(String prefix) {
        List<String> readable = new CopyOnWriteArrayList<>();
        Answer<Object> look = call -> {
            reconcileElsewhere();
            var kept = access.aiBlockedOnDisk(project, places);
            disk().stream().filter(rel -> rel.startsWith(prefix) && !kept.test(root.resolve(rel))).forEach(rel -> readable.add("disk " + rel));
            List<ProjectFile> rows = live().stream().filter(f -> f.getFilePath() != null && f.getName().startsWith(prefix)).toList();
            rows.forEach(f -> registeredEarly.add(f.getFilePath()));
            rows.stream().filter(ProjectFileAccessService::canAiRead).forEach(f -> readable.add("row " + f.getId()));
            return call.callRealMethod();
        };
        doAnswer(look).when(manifests).unionApply(anyLong(), any(), any());
        doAnswer(look).when(manifests).applyToDatabase(anyLong(), any());
        doAnswer(look).when(manifests).restoreToDatabase(anyLong(), any(), any());
        return readable;
    }

    /** 软件重启：内存里的都没了，盘上和库里的还在。 */
    private void restart() {
        if (context.containsBean("incomingFiles")) {
            ((Map<?, ?>) ReflectionTestUtils.getField(context.getBean("incomingFiles"), "known")).clear();
        }
    }
    private void assertNoneIncoming() { assertFalse(Files.exists(repo.gitDir(project).resolve("awd-incoming"))); }

    private void session() throws Exception {
        if (root == null) newRoot();
        write(CONTRACT, "第一稿");
        open();
        versions.enableVersionRecording(project, ME, "local@example.com");
        try (Git git = Git.open(repo.gitDir(project).toFile())) { BareHub.quiesceAutoGc(git.getRepository()); }
        versions.onChangeSignal(project, user, ME);
    }
    private void write0(String rel, String text) throws Exception { newRoot(); write(rel, text); }

    /** 同事与我改了同一份合同，另外还带来 more；change 为 null 时同事的清单是坏的。 */
    private WorkSessionService.SessionEndConflict conflictWith(Consumer<ObjectNode> change, Map<String, String> more) throws Exception {
        session();
        write(CONTRACT, "我这边的第二稿");
        versions.commitNow(project, user, ME, "我改了合同");
        Map<String, String> brought = new HashMap<>(more);
        brought.put(CONTRACT, "同事的第二稿");
        peer(change, brought);
        var conflict = versions.endSession(project, user, ME, "撞车").conflict();
        assertNotNull(conflict);
        assertEquals(List.of(CONTRACT), conflict.conflictingPaths());
        return conflict;
    }
    private void peer(Consumer<ObjectNode> change, Map<String, String> brought) throws Exception {
        Path dir = temp.resolve("peer" + project);
        try (Git git = Git.cloneRepository().setURI(repo.gitDir(project).toUri().toString()).setDirectory(dir.toFile())
                .setBranch("master").call()) {
            BareHub.quiesceAutoGc(git.getRepository());
            for (var e : brought.entrySet()) {
                Files.createDirectories(dir.resolve(e.getKey()).getParent());
                Files.writeString(dir.resolve(e.getKey()), e.getValue());
            }
            Path tree = dir.resolve(".awd/tree.json");
            if (change == null) Files.writeString(tree, "{坏了");
            else if (change == MISSING_TREE) git.rm().addFilepattern(".awd/tree.json").call();
            else {
                ObjectNode json = (ObjectNode) om.readTree(Files.readAllBytes(tree));
                change.accept(json);
                Files.writeString(tree, om.writerWithDefaultPrettyPrinter().writeValueAsString(json));
            }
            git.add().addFilepattern(".").call();
            git.commit().setMessage("同事的工作\n\nX-AWD-Kind: session").setAuthor("同事", "peer@example.com").call();
            git.push().setRefSpecs(new RefSpec("refs/heads/master:refs/heads/master")).call();
        }
    }
    private long node(ObjectNode tree, String rel, Boolean blocked) {
        ArrayNode nodes = tree.withArray("nodes");
        ObjectNode made = null;
        for (JsonNode n : nodes) if (CONTRACT.equals(n.path("relPath").asText())) made = n.deepCopy();
        long id = 900_000 + nodes.size();
        made.put("id", id).put("name", rel.substring(rel.lastIndexOf('/') + 1)).put("relPath", rel).put("uid", "peer-" + rel);
        if (made.hasNonNull("filePath")) made.put("filePath", "projects/" + project + "/" + rel);
        if (blocked != null) made.put("aiBlocked", blocked);
        nodes.add(made);
        return id;
    }
    private static JsonNode last(ObjectNode tree) { JsonNode nodes = tree.path("nodes"); return nodes.get(nodes.size() - 1); }

    private void assertKept(String rel) {
        assertFalse(ProjectFileAccessService.canAiRead(rowAt(rel)), rel + " row");
        assertTrue(access.aiBlockedOnDisk(project, places).test(root.resolve(rel)), rel + " on disk");
        assertTrue(access.aiBlockedOnDisk(places).test(root.resolve(rel)), rel + " on disk, any project");
    }
    private void assertReadable(String rel) {
        assertTrue(ProjectFileAccessService.canAiRead(rowAt(rel)), rel + " row");
        assertFalse(access.aiBlockedOnDisk(project, places).test(root.resolve(rel)), rel + " on disk");
    }
    private void assertSingleRows() {
        Map<String, Long> count = live().stream().filter(f -> f.getFilePath() != null || Boolean.TRUE.equals(f.getIsFolder()))
                .collect(Collectors.groupingBy(f -> f.getParentId() + "/" + f.getName(), Collectors.counting()));
        assertEquals(List.of(), count.entrySet().stream().filter(e -> e.getValue() > 1).map(Object::toString).toList());
    }
    private void reconcileElsewhere() throws Exception {
        other.submit(() -> localProjects.reconcileProject(project)).get(30, TimeUnit.SECONDS);
    }
    private void newRoot() throws Exception { root = Files.createDirectories(temp.resolve("m" + ++matters)); }
    private void write(String rel, String text) throws Exception {
        Files.createDirectories(root.resolve(rel).getParent());
        Files.writeString(root.resolve(rel), text);
    }
    private void open() throws Exception {
        project = api(HttpMethod.POST, "/api/projects/open-local", Map.of("localRoot", root.toString(), "name", "案件" + matters))
                .path("data").path("projectId").asLong();
        user = projects.findById(project).orElseThrow().getUserId();
    }
    private void block(String rel) throws Exception {
        api(HttpMethod.PUT, "/api/projects/" + project + "/files/" + rowAt(rel).getId() + "/ai-access", Map.of("aiBlocked", true));
    }
    private List<ProjectFile> live() {
        return files.findByProjectId(project).stream().filter(f -> !Boolean.TRUE.equals(f.getIsDeleted())).toList();
    }
    private ProjectFile rowAt(String rel) {
        return live().stream().filter(f -> ("projects/" + project + "/" + rel).equals(f.getFilePath())).findFirst()
                .orElseThrow(() -> new AssertionError("no row at " + rel));
    }
    private JsonNode api(HttpMethod method, String path, Object body) throws Exception {
        var res = mvc.perform(request(method, path).header("X-AWD-Local-Token", "synthetic-test-launch")
                .contentType(APPLICATION_JSON).content(om.writeValueAsString(body))).andReturn().getResponse();
        assertEquals(200, res.getStatus(), path);
        JsonNode json = om.readTree(res.getContentAsByteArray());
        assertEquals(0, json.path("code").asInt(0), () -> path + " " + json);
        return json;
    }
}
