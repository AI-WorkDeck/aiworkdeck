// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.account.AccountService;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageServiceFactory;
import com.checkba.version.ProjectRepoService;
import com.checkba.version.WorkSession;
import com.checkba.version.WorkSessionRepository;
import com.checkba.version.WorkSessionService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 插件文档快照更新项目里的文件：真磁盘、真数据库、真版本库，云端用本机 HTTP 桩。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:document-mirror-landing;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "mobile.relay.enabled=false",
        "version.auto-enable=false"
})
@ActiveProfiles("desktop")
class DocumentMirrorLandingTest {

    private static final long USER = 9000L;
    private static final String NAME = "股权转让协议.docx";

    /** 内存库的项目号每次从头数，存储根也要每次新建，否则会撞上一轮留下的文件。 */
    private static final Path STORAGE_ROOT = newStorageRoot();

    private static Path newStorageRoot() {
        try { return Files.createTempDirectory("document-mirror-"); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }

    @DynamicPropertySource
    static void freshStorage(DynamicPropertyRegistry properties) {
        properties.add("storage.local.root-path", STORAGE_ROOT::toString);
    }

    @Autowired private ProjectRepository projects;
    @Autowired private ProjectFileRepository rows;
    @Autowired private ProjectFileService files;
    @Autowired private StorageServiceFactory storage;
    @Autowired private ProjectStorageResolver resolver;
    @Autowired private WorkSessionService sessions;
    @Autowired private WorkSessionRepository sessionRows;
    @Autowired private ProjectRepoService repo;
    @TempDir Path stateDir;

    private HttpServer server;
    private MobileRelayClientService relay;
    private DocumentMirrorWriter writer;
    private long now = 1_000_000_000L;
    private long projectId;
    private volatile String inbox = "[]";
    private volatile byte[] content = new byte[0];
    private volatile String ackResponse = "{\"code\":0}";
    private final List<String> acked = new CopyOnWriteArrayList<>();
    private int nextItem = 1;

    @BeforeEach
    void setUp() throws Exception {
        Project project = new Project();
        project.setName("虚构项目");
        project.setProjectType("BLANK");
        project.setListedCompanyName("");
        project.setTargetCompanyName("");
        project.setUserId(USER);
        project.setUid(UUID.randomUUID().toString());
        project.setCreatedAt(LocalDateTime.now());
        project.setUpdatedAt(LocalDateTime.now());
        projectId = projects.save(project).getId();

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            byte[] body;
            int status = 200;
            if (path.equals("/api/auth/awdk-login")) body = utf8("{\"code\":0,\"data\":{\"token\":\"awdt_test_token\",\"userId\":3,\"username\":\"x\"}}");
            else if (path.equals("/api/mobile/inbox")) body = utf8(inbox);
            else if (path.startsWith("/api/mobile/inbox/") && path.endsWith("/content")) {
                ex.getResponseHeaders().add("Content-Type", "application/octet-stream");
                body = content;
            } else if (path.startsWith("/api/mobile/inbox/") && path.endsWith("/ack")) {
                acked.add(path);
                body = utf8(ackResponse);
            } else { status = 404; body = utf8("not found"); }
            ex.sendResponseHeaders(status, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();

        AccountService account = mock(AccountService.class);
        when(account.connectionSnapshot()).thenReturn(new AccountService.ConnectionSnapshot(
                "https://www.aiworkdeck.com", "awdk_test_key", "fp-1", 0));
        when(account.isCurrentConnection(any())).thenReturn(true);
        when(account.currentKeyOrNull()).thenReturn("awdk_test_key");
        when(account.accountFingerprintOrNull()).thenReturn("fp-1");
        LocalIdentityService identity = mock(LocalIdentityService.class);
        when(identity.localUserId()).thenReturn(USER);
        relay = new MobileRelayClientService(true, true, "http://127.0.0.1:" + server.getAddress().getPort(),
                "https://www.aiworkdeck.com", stateDir.toString(), account, identity, projects, files, storage,
                mock(ProjectAiMessageService.class), mock(DesktopRefHandler.class));
        restart();
    }

    @AfterEach
    void tearDown() {
        relay.shutdown();
        server.stop(0);
    }

    /** 程序重启：上一份快照写了什么、上次何时留底，都不记得了。 */
    private void restart() {
        writer = new DocumentMirrorWriter(storage, sessions);
        writer.clock = () -> now;
        ReflectionTestUtils.setField(relay, "documentMirror", writer);
    }

    private static byte[] utf8(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    private void offer(String text) {
        content = utf8(text);
        inbox = "[{\"id\":" + nextItem++ + ",\"projectKey\":\"" + projectId + "\",\"clientMediaId\":\"" + UUID.randomUUID()
                + "\",\"fileName\":\"" + NAME + "\",\"mediaType\":\"document\",\"fileSize\":" + content.length + "}]";
    }

    /** 来一份快照并取一次件；返回这一份有没有回执。 */
    private boolean land(String text) {
        offer(text);
        return poll();
    }

    private boolean poll() {
        int before = acked.size();
        relay.pollInbox();
        return acked.size() > before;
    }

    private ProjectFile row() {
        List<ProjectFile> found = rows.findByProjectId(projectId).stream().filter(f -> NAME.equals(f.getName())).toList();
        assertEquals(1, found.size());
        return found.get(0);
    }

    private Path disk() { return resolver.resolve(row().getFilePath()); }

    private String onDisk() throws Exception { return Files.readString(disk()); }

    private Path keptDir() { return resolver.globalRoot().resolve("mirror-previous").resolve(Long.toString(projectId)); }

    /** 留底有且只有一份，返回内容。 */
    private String kept() throws Exception {
        try (var list = Files.list(keptDir())) {
            List<Path> all = list.toList();
            assertEquals(1, all.size(), all.toString());
            assertTrue(all.get(0).getFileName().toString().endsWith(".docx"));
            return Files.readString(all.get(0));
        }
    }

    private String phase() {
        return ((List<?>) relay.receiveStatus(Long.toString(projectId)).get("items")).stream()
                .map(i -> String.valueOf(((Map<?, ?>) i).get("phase"))).reduce((a, b) -> b).orElseThrow();
    }

    /** 首次收到的那份会照旧发信号；等它处理完，再开版本记录，工作区与主线一致、没有工作段。 */
    private void enableVersions() throws Exception {
        awaitSignals();
        sessions.enableVersionRecording(projectId, "陆知微", "lawyer@example.test");
        assertTrue(repo.isInitialized(projectId));
        assertTrue(sessions.activeSession(projectId).isEmpty());
    }

    private void awaitSignals() throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (map("deferredSignals").containsKey(projectId)
                || ((Set<?>) ReflectionTestUtils.getField(sessions, "signalTasks")).contains(projectId)) {
            assertTrue(System.currentTimeMillis() < deadline, "signals never settled");
            Thread.sleep(20);
        }
    }

    private Map<?, ?> map(String field) { return (Map<?, ?>) ReflectionTestUtils.getField(sessions, field); }

    /** 本类手建取件服务；正式装配里也得真的接上，接不上时每份更新都会失败。 */
    @Test
    void theRunningServiceIsWiredToTheWriter(@Autowired MobileRelayClientService bean) {
        assertNotNull(ReflectionTestUtils.getField(bean, "documentMirror"));
    }

    // ==================== 留底 ====================

    @Test
    void firstSnapshotCreatesTheFileAndKeepsNothing() throws Exception {
        assertTrue(land("快照一"));
        assertEquals("快照一", onDisk());
        assertEquals("docx", row().getFileType());
        assertEquals("saved", phase());
        assertFalse(Files.exists(keptDir()));
    }

    @Test
    void desktopEditIsKeptAndLaterSnapshotsInTheWindowDoNotReplaceIt() throws Exception {
        land("快照一");
        enableVersions();
        String head = repo.resolveRef(projectId, "HEAD");
        Files.writeString(disk(), "律师在桌面改的");

        assertTrue(land("快照二"));
        assertEquals("快照二", onDisk());
        assertEquals("律师在桌面改的", kept());

        now += 60_000;
        assertTrue(land("快照三"));
        now += 60_000;
        assertTrue(land("快照四"));
        assertEquals("快照四", onDisk());
        assertEquals("律师在桌面改的", kept(), "窗口内的快照不得冲掉桌面改过的那一份");
        assertEquals(head, repo.resolveRef(projectId, "HEAD"), "更新快照不存版");

        now += DocumentMirrorWriter.KEEP_INTERVAL_MS;
        assertTrue(land("快照五"));
        assertEquals("快照四", kept(), "过了窗口才更新留底");
    }

    @Test
    void withoutVersionRecordingExactlyOneCopyFollowsTheNewestDesktopEdit() throws Exception {
        land("快照一");
        assertFalse(repo.isInitialized(projectId));
        Files.writeString(disk(), "桌面第一次改");
        land("快照二");
        assertEquals("桌面第一次改", kept());

        now += 60_000;   // 还在窗口内，但又是桌面改过的内容：一定留
        Files.writeString(disk(), "桌面第二次改");
        land("快照三");
        assertEquals("桌面第二次改", kept());
        assertEquals("快照三", onDisk());
    }

    @Test
    void afterARestartTheOldContentIsKeptAndTheSameSnapshotAgainChangesNothing() throws Exception {
        land("快照一");
        Files.writeString(disk(), "律师在桌面改的");
        ackResponse = "{\"code\":1}";
        land("快照二");
        assertEquals("savedPendingAck", phase());

        restart();
        ackResponse = "{\"code\":0}";
        assertTrue(poll(), "回执没送到的同一份重来一次");
        assertEquals("快照二", onDisk());
        assertEquals("律师在桌面改的", kept(), "内容相同，没有东西要留");

        restart();
        land("快照三");
        assertEquals("快照二", kept(), "不知道旧内容是谁写的，就留");
    }

    @Test
    void whenNothingCanBeKeptTheFileIsNotReplacedAndNotAcknowledged() throws Exception {
        land("快照一");
        Files.writeString(disk(), "律师在桌面改的");
        Files.createDirectories(keptDir().getParent());
        Files.writeString(keptDir(), "占住留底目录的位置");

        assertFalse(land("快照二"));
        assertEquals("律师在桌面改的", onDisk());
        assertEquals("failed", phase());
        assertNoPendingFile();

        Files.delete(keptDir());
        assertTrue(poll(), "下一轮重试");
        assertEquals("快照二", onDisk());
        assertEquals("律师在桌面改的", kept());
    }

    @Test
    void unreadableOldContentIsNotTakenForAlreadyKept() throws Exception {
        land("快照一");
        Files.writeString(disk(), "律师在桌面改的");
        Assumptions.assumeTrue(disk().toFile().setReadable(false) && !Files.isReadable(disk()));
        try {
            assertFalse(land("快照二"));
        } finally {
            disk().toFile().setReadable(true);
        }
        assertEquals("律师在桌面改的", onDisk());
    }

    @Test
    void whileTheVersionLockIsBusyTheSnapshotWaitsForTheNextRound() throws Exception {
        land("快照一");
        Files.writeString(disk(), "律师在桌面改的");
        CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1);
        Thread holder = new Thread(() -> sessions.runLocked(projectId, () -> {
            held.countDown();
            try { release.await(20, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        }));
        holder.start();
        try {
            assertTrue(held.await(5, TimeUnit.SECONDS));
            assertFalse(land("快照二"));
            assertEquals("律师在桌面改的", onDisk());
            assertEquals("pending", phase(), "不是用户要处理的事，不标失败");
            assertNoPendingFile();
        } finally {
            release.countDown();
            holder.join();
        }
        assertTrue(poll());
        assertEquals("律师在桌面改的", kept());
    }

    private void assertNoPendingFile() throws Exception {
        try (var list = Files.list(disk().getParent())) {
            assertEquals(List.of(NAME), list.map(p -> p.getFileName().toString()).toList());
        }
    }

    // ==================== 工作段与自动上传 ====================

    /** 更新快照前后，工作段、闲置结束计时、自动存档计时、主线都不变。 */
    @Test
    void updatingASnapshotDoesNotStartWork() throws Exception {
        land("快照一");
        enableVersions();
        long sessionCount = sessionRows.count();
        String head = repo.resolveRef(projectId, "HEAD");
        String branch = repo.currentBranch(projectId);
        Files.writeString(disk(), "律师在桌面改的");

        land("快照二");
        now += DocumentMirrorWriter.KEEP_INTERVAL_MS;
        land("快照三");
        assertEquals("快照二", kept());
        awaitSignals();

        assertTrue(sessions.activeSession(projectId).isEmpty(), "没有进入「工作中」");
        assertEquals(sessionCount, sessionRows.count());
        assertFalse(map("idleTimers").containsKey(projectId), "没有排闲置结束（它会触发自动上传）");
        assertFalse(map("pending").containsKey(projectId), "没有排自动存档");
        assertEquals(head, repo.resolveRef(projectId, "HEAD"));
        assertEquals(branch, repo.currentBranch(projectId));
    }

    @Test
    void updatingASnapshotLeavesWorkInProgressAsItIs() throws Exception {
        land("快照一");
        enableVersions();
        sessions.onChangeSignal(projectId, USER, "陆知微");
        WorkSession work = sessions.activeSession(projectId).orElseThrow();
        LocalDateTime lastActivity = LocalDateTime.of(2026, 1, 2, 3, 4);
        work.setLastActivityAt(lastActivity);
        sessionRows.save(work);
        Object idleTimer = map("idleTimers").get(projectId);
        Object autosave = map("pending").get(projectId);
        assertNotNull(idleTimer);
        assertNotNull(autosave);
        String head = repo.resolveRef(projectId, "HEAD");
        Files.writeString(disk(), "律师在桌面改的");

        land("快照二");
        awaitSignals();

        WorkSession after = sessions.activeSession(projectId).orElseThrow();
        assertEquals(work.getId(), after.getId());
        assertEquals(lastActivity, after.getLastActivityAt());
        assertSame(idleTimer, map("idleTimers").get(projectId), "闲置结束的时刻不变");
        assertSame(autosave, map("pending").get(projectId));
        assertEquals(head, repo.resolveRef(projectId, "HEAD"));
        assertEquals("律师在桌面改的", kept());
    }

    /** 收件途中正好存版：临时文件不进版本。 */
    @Test
    void theIncomingTemporaryFileIsNeverSavedInAVersion() throws Exception {
        land("快照一");
        enableVersions();
        StorageServiceFactory watched = mock(StorageServiceFactory.class);
        List<String> pendingNames = new CopyOnWriteArrayList<>();
        when(watched.getStorageService()).thenAnswer(i -> {
            // 顶替之前的那一刻：临时文件已经落在项目文件夹里
            if (pendingNames.isEmpty()) {
                try (var list = Files.list(disk().getParent())) {
                    list.map(p -> p.getFileName().toString()).filter(n -> !NAME.equals(n)).forEach(pendingNames::add);
                }
                Files.writeString(disk(), "律师在桌面改的");
                assertNotNull(sessions.commitNow(projectId, USER, "陆知微", null));
            }
            return storage.getStorageService();
        });
        writer = new DocumentMirrorWriter(watched, sessions);
        ReflectionTestUtils.setField(relay, "documentMirror", writer);

        assertTrue(land("快照二"));
        assertEquals(1, pendingNames.size());
        assertTrue(pendingNames.get(0).startsWith("~$awd-mirror-"), pendingNames.get(0));
        List<String> saved = repo.listPaths(projectId, "HEAD");
        assertTrue(saved.stream().anyMatch(p -> p.endsWith(NAME)));
        assertTrue(saved.stream().noneMatch(p -> p.endsWith(pendingNames.get(0))), saved.toString());
    }
}
