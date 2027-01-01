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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;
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
import java.util.concurrent.ConcurrentHashMap;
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
    @Autowired private com.checkba.service.LocalProjectService localProjects;
    @TempDir Path stateDir;

    private HttpServer server;
    private AccountService account;
    private com.sun.net.httpserver.HttpHandler cloud;
    private MobileRelayClientService relay;
    private DocumentMirrorWriter writer;
    private long now = 1_000_000_000L;
    private long projectId;
    private volatile String inbox = "[]";
    private volatile byte[] content = new byte[0];
    private volatile String ackResponse = "{\"code\":0}";
    private final List<String> acked = new CopyOnWriteArrayList<>();
    private int nextItem = 1;
    /** 逐件给不同内容（没登记的给 content）；brokenIds 里的下载失败。 */
    private final Map<String, String> contentById = new ConcurrentHashMap<>();
    private final Set<String> brokenIds = ConcurrentHashMap.newKeySet();
    /** 内容发一半就断开，只断一次。 */
    private final Set<String> truncatedIds = ConcurrentHashMap.newKeySet();
    private final CountDownLatch firstGaveUp = new CountDownLatch(1);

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
        cloud = ex -> {
            String path = ex.getRequestURI().getPath();
            byte[] body;
            int status = 200;
            if (path.equals("/api/auth/awdk-login")) body = utf8("{\"code\":0,\"data\":{\"token\":\"awdt_test_token\",\"userId\":3,\"username\":\"x\"}}");
            else if (path.equals("/api/mobile/inbox")) body = utf8(inbox);
            else if (path.startsWith("/api/mobile/inbox/") && path.endsWith("/content")) {
                String id = path.split("/")[4];
                if (truncatedIds.remove(id)) {
                    // 说好 1000 字节，发 10 个就断开
                    ex.getResponseHeaders().add("Content-Type", "application/octet-stream");
                    ex.sendResponseHeaders(200, 1000);
                    ex.getResponseBody().write(new byte[10]);
                    ex.getResponseBody().flush();
                    ex.close();
                    return;
                }
                if (brokenIds.contains(id)) { status = 500; body = utf8("broken"); }
                else {
                    ex.getResponseHeaders().add("Content-Type", "application/octet-stream");
                    body = contentById.containsKey(id) ? utf8(contentById.get(id)) : content;
                }
            } else if (path.startsWith("/api/mobile/inbox/") && path.endsWith("/ack")) {
                acked.add(path);
                body = utf8(ackResponse);
            } else { status = 404; body = utf8("not found"); }
            ex.sendResponseHeaders(status, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        };
        server.createContext("/", cloud);
        server.start();

        account = mock(AccountService.class);
        when(account.currentAccountIdOrNull()).thenReturn("acct-1");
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
        ReflectionTestUtils.setField(relay, "localProjects", localProjects);
        restart();
    }

    @AfterEach
    void tearDown() {
        relay.shutdown();
        server.stop(0);
    }

    /** 程序重启：换一个新的写入器，内存里什么都没有。 */
    private void restart() {
        writer = new DocumentMirrorWriter(storage, sessions);
        writer.clock = () -> now;
        ReflectionTestUtils.setField(relay, "documentMirror", writer);
    }

    private static byte[] utf8(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    private void offer(String text) {
        content = utf8(text);
        inbox = "[{\"id\":" + nextItem++ + ",\"projectKey\":\"" + projectId + "\",\"clientMediaId\":\"" + UUID.randomUUID()
                + "\",\"fileName\":\"" + NAME + "\",\"mediaType\":\"document\",\"fileSize\":" + content.length
                + ",\"createdAt\":\"" + LocalDateTime.of(2026, 12, 1, 9, 0).plusMinutes(nextItem) + "\"}]";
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
            List<Path> all = list.filter(p -> !p.toString().endsWith("-state")).toList();
            assertEquals(1, all.size(), all.toString());
            assertTrue(all.get(0).getFileName().toString().endsWith(".docx"));
            return Files.readString(all.get(0));
        }
    }

    private Path stateFile() { return resolver.resolve(DocumentMirrorWriter.stateKey(projectId, row().getFilePath())); }

    private String phase() {
        return ((List<?>) relay.receiveStatus(Long.toString(projectId)).get("items")).stream()
                .map(i -> String.valueOf(((Map<?, ?>) i).get("phase"))).reduce((a, b) -> b).orElseThrow();
    }

    /** 等既有信号处理完，再开版本记录，工作区与主线一致、没有工作段。 */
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

    // ==================== 留底 ====================

    @Test
    void firstSnapshotCreatesTheFileAndKeepsNothing() throws Exception {
        assertTrue(land("快照一"));
        assertEquals("快照一", onDisk());
        assertEquals("docx", row().getFileType());
        assertEquals("saved", phase());
        try (var list = Files.list(keptDir())) {
            assertEquals(List.of(stateFile()), list.toList(), "只记下这份快照的哈希，没有旧内容可留");
        }
        assertTrue(Files.readString(stateFile()).matches("[0-9a-f]{64} - 1 2026-12-01T09:02 [0-9a-f]{64}"), "只有哈希、时刻与编号");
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
    void afterARestartTheWindowStillProtectsTheKeptDesktopEdit() throws Exception {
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
        now += 60_000;
        land("快照三");
        assertEquals("快照三", onDisk());
        assertEquals("律师在桌面改的", kept(), "重启后十分钟内的快照不换掉桌面改动的留底");

        restart();
        now += DocumentMirrorWriter.KEEP_INTERVAL_MS;
        land("快照四");
        assertEquals("快照三", kept(), "窗口从上次留底算起");
    }

    @Test
    void withoutAReadableStateFileTheOldContentIsAlwaysKept() throws Exception {
        land("快照一");
        Files.writeString(disk(), "律师在桌面改的");
        land("快照二");
        assertEquals("律师在桌面改的", kept());

        Files.writeString(stateFile(), "损坏");
        land("快照三");
        assertEquals("快照二", kept(), "读不懂：不知道旧内容是谁写的，就留");

        Files.delete(stateFile());
        land("快照四");
        assertEquals("快照三", kept(), "没有状态文件：同上");
    }

    @Test
    void oldContentInTheRecycleBinIsKeptWhenASnapshotWithTheSameNameArrives() throws Exception {
        land("快照一");
        ProjectFile old = row();
        byte[] oldBytes = utf8("删除前律师在桌面改的");
        Files.write(disk(), oldBytes);
        files.delete(old.getId(), USER);

        assertTrue(land("快照二"));

        ProjectFile live = rows.findByProjectId(projectId).stream()
                .filter(f -> NAME.equals(f.getName()) && !Boolean.TRUE.equals(f.getIsDeleted()))
                .reduce((a, b) -> fail("one live file expected")).orElseThrow();
        assertEquals("快照二", Files.readString(resolver.resolve(live.getFilePath())));
        try (var list = Files.list(keptDir())) {
            List<Path> kept = list.filter(p -> p.toString().endsWith(".docx")).toList();
            assertEquals(1, kept.size(), kept.toString());
            assertArrayEquals(oldBytes, Files.readAllBytes(kept.get(0)));
        }
    }

    // ==================== 同一文件积压的几份快照 ====================

    private static final String T1 = "2026-12-25T09:00:00.123456", T2 = "2026-12-25T09:05:00";

    /** 收件箱里同一文件的两份，旧的（901）在前；桌面上有一份改过、没留过底的内容。 */
    private void backlog() throws Exception {
        land("快照零");
        acked.clear();
        Files.writeString(disk(), "律师在桌面改的");
        contentById.put("901", "较旧");
        contentById.put("902", "较新");
        inbox = "[" + backlogItem(901, T1) + "," + backlogItem(902, T2) + "]";
    }

    private String backlogItem(int id, String createdAt) {
        return "{\"id\":" + id + ",\"projectKey\":\"" + projectId + "\",\"clientMediaId\":\"" + UUID.randomUUID()
                + "\",\"fileName\":\"" + NAME + "\",\"mediaType\":\"document\",\"fileSize\":" + utf8(contentById.get("" + id)).length
                + ",\"createdAt\":\"" + createdAt + "\"}";
    }

    private static String ack(int id) { return "/api/mobile/inbox/" + id + "/ack"; }

    /** 较新的已落、较旧的还没回执；再取一次件，较旧的只回执，盘上、留底与状态文件都不动。 */
    private void assertOlderIsOnlyAcknowledged() throws Exception {
        assertEquals("较新", onDisk());
        assertEquals(List.of(ack(902)), acked);
        assertEquals("律师在桌面改的", kept());
        String state = Files.readString(stateFile());
        inbox = "[" + backlogItem(901, T1) + "]";
        relay.pollInbox();
        assertEquals(List.of(ack(902), ack(901)), acked);
        assertEquals("较新", onDisk());
        assertEquals("律师在桌面改的", kept());
        assertEquals(state, Files.readString(stateFile()));
        assertEquals("saved", phase());
        assertNoPendingFile();
    }

    @Test
    void whenTheLockFreesMidRoundTheOlderSnapshotDoesNotReplaceTheNewer() throws Exception {
        backlog();
        CountDownLatch held = new CountDownLatch(1);
        Thread holder = new Thread(() -> sessions.runLocked(projectId, () -> {
            held.countDown();
            // 等到第一份放弃再放开，第二份就能拿到锁
            try { firstGaveUp.await(20, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        }));
        holder.start();
        assertTrue(held.await(5, TimeUnit.SECONDS));
        DocumentMirrorWriter releasing = org.mockito.Mockito.spy(writer);
        org.mockito.Mockito.doAnswer(i -> {
            try {
                return i.callRealMethod();
            } catch (RuntimeException e) {
                firstGaveUp.countDown();
                holder.join();
                throw e;
            }
        }).when(releasing).replace(org.mockito.ArgumentMatchers.anyLong(), any(), any(), any(), any());
        ReflectionTestUtils.setField(relay, "documentMirror", releasing);

        relay.pollInbox();
        assertOlderIsOnlyAcknowledged();
    }

    /** 较旧的一直下载不下来：较新的照常落盘，较旧的随后被回执，不再卡着。 */
    @Test
    void anOlderSnapshotThatNeverDownloadsDoesNotHoldBackTheNewer() throws Exception {
        backlog();
        brokenIds.add("901");
        relay.pollInbox();
        assertOlderIsOnlyAcknowledged();
    }

    @Test
    void afterARestartTheOlderSnapshotStillDoesNotReplaceTheNewer() throws Exception {
        backlog();
        brokenIds.add("901");
        relay.pollInbox();
        brokenIds.clear();
        restart();
        assertOlderIsOnlyAcknowledged();
    }

    /** 落了盘、回执没送到的重来：只补回执，不盖掉较新的，也不盖掉此后在桌面上的修改。 */
    @Test
    void aSnapshotWhoseAcknowledgementWasLostIsNotLandedAgain() throws Exception {
        backlog();
        ackResponse = "{\"code\":1}";
        relay.pollInbox();
        assertEquals("较新", onDisk());
        assertEquals("savedPendingAck", phase());
        Files.writeString(disk(), "落盘之后又在桌面改的");
        ackResponse = "{\"code\":0}";
        acked.clear();
        relay.pollInbox();
        assertEquals(List.of(ack(901), ack(902)), acked);
        assertEquals("落盘之后又在桌面改的", onDisk());
        assertEquals("律师在桌面改的", kept());
    }

    /** 创建时间相同：编号大的后到，照落；编号小的重来时挡下。 */
    @Test
    void withTheSameCreationTimeTheLaterNumberWins() throws Exception {
        backlog();
        inbox = "[" + backlogItem(901, T1) + "," + backlogItem(902, T1) + "]";
        relay.pollInbox();
        assertEquals("较新", onDisk());
        inbox = "[" + backlogItem(901, T1) + "]";
        relay.pollInbox();
        assertEquals("较新", onDisk());
    }

    /** 换了云端：编号从头数、时区也可能更早，时间与编号都显得更旧的一份照样落盘；此后在新云端内规则照旧。 */
    @Test
    void afterSwitchingToAnotherCloudANewerSnapshotStillLands() throws Exception {
        backlog();
        relay.pollInbox();
        assertEquals("较新", onDisk());
        HttpServer other = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        other.createContext("/", cloud);
        other.start();
        try {
            ReflectionTestUtils.setField(relay, "configuredBaseUrl", "http://127.0.0.1:" + other.getAddress().getPort());
            contentById.put("5", "另一个云端的较新一份");
            contentById.put("4", "另一个云端的较旧一份");
            acked.clear();
            inbox = "[" + backlogItem(5, "2026-12-25T01:10:00") + "]";
            relay.pollInbox();
            assertEquals("另一个云端的较新一份", onDisk());
            inbox = "[" + backlogItem(4, "2026-12-25T01:05:00") + "]";
            relay.pollInbox();
            assertEquals("另一个云端的较新一份", onDisk());
            assertEquals(List.of(ack(5), ack(4)), acked);
            assertFalse(Files.readString(stateFile()).matches("(?s).*(127\\.0\\.0\\.1|acct-).*"), "只存哈希");
        } finally {
            other.stop(0);
        }
    }

    /** 先后分不清的各种情形：照常落盘；被换下的桌面改动照样留底。 */
    @ParameterizedTest
    @ValueSource(strings = {"没有记录", "记录损坏", "条目缺创建时间", "创建时间读不懂", "条目缺编号", "换了云端", "换了账号"})
    void whenTheOrderCannotBeToldTheSnapshotLandsAndTheOldContentIsKept(String unknown) throws Exception {
        backlog();
        relay.pollInbox();
        assertEquals("较新", onDisk());
        Files.writeString(disk(), "律师后来又在桌面改的");
        String older = backlogItem(901, T1);
        HttpServer other = null;
        switch (unknown) {
            case "没有记录" -> Files.delete(stateFile());
            case "记录损坏" -> Files.writeString(stateFile(), "损坏");
            case "条目缺创建时间" -> older = older.replace(",\"createdAt\":\"" + T1 + "\"", "");
            case "创建时间读不懂" -> older = older.replace(T1, "昨天");
            case "条目缺编号" -> { older = older.replace("\"id\":901,", ""); contentById.put("0", "较旧"); }
            case "换了账号" -> when(account.currentAccountIdOrNull()).thenReturn("acct-2");
            case "换了云端" -> {
                other = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                other.createContext("/", cloud);
                other.start();
                ReflectionTestUtils.setField(relay, "configuredBaseUrl", "http://127.0.0.1:" + other.getAddress().getPort());
            }
            default -> fail(unknown);
        }
        acked.clear();
        inbox = "[" + older + "]";
        try {
            relay.pollInbox();
        } finally {
            if (other != null) other.stop(0);
        }
        assertEquals("较旧", onDisk());
        assertEquals("律师后来又在桌面改的", kept());
        assertEquals(1, acked.size());
    }

    /** 同一账号重新登录：钥匙指纹变了，账号编号没变，记录照样有效。 */
    @Test
    void signingInAgainToTheSameAccountKeepsTheRecord() throws Exception {
        backlog();
        brokenIds.add("901");
        relay.pollInbox();
        when(account.connectionSnapshot()).thenReturn(new AccountService.ConnectionSnapshot(
                "https://www.aiworkdeck.com", "awdk_new_key", "fp-2", 1));
        when(account.currentKeyOrNull()).thenReturn("awdk_new_key");
        when(account.accountFingerprintOrNull()).thenReturn("fp-2");
        assertOlderIsOnlyAcknowledged();
    }

    // ==================== 没有完整落盘的不算「已落最新」 ====================

    /** 较新的一份没做完（下载一半断开、替换前失败、替换后登记失败）：较旧的照样落盘，不会被挡下；较新的随后重来。 */
    @ParameterizedTest
    @ValueSource(strings = {"下载一半断开", "替换前失败", "登记失败"})
    void anUnfinishedNewerSnapshotDoesNotSkipTheOlder(String failure) throws Exception {
        backlog();
        switch (failure) {
            case "下载一半断开" -> truncatedIds.add("902");
            case "替换前失败" -> {
                com.checkba.storage.StorageService disk = org.mockito.Mockito.spy(storage.getStorageService());
                org.mockito.Mockito.doThrow(new com.checkba.storage.StorageException("in use")).doCallRealMethod()
                        .when(disk).move(any(), any());
                StorageServiceFactory watched = mock(StorageServiceFactory.class);
                when(watched.getStorageService()).thenReturn(disk);
                writer = new DocumentMirrorWriter(watched, sessions);
                writer.clock = () -> now;
                ReflectionTestUtils.setField(relay, "documentMirror", writer);
            }
            case "登记失败" -> failFirstRegistration();
            default -> fail(failure);
        }
        String newer = "[" + backlogItem(902, T2) + "]";
        inbox = newer;
        relay.pollInbox();
        assertEquals(List.of(), acked);
        assertEquals("登记失败".equals(failure) ? "较新" : "律师在桌面改的", onDisk());
        assertNoPendingFile();

        inbox = "[" + backlogItem(901, T1) + "]";
        relay.pollInbox();
        assertEquals(List.of(ack(901)), acked);
        assertEquals("较旧", onDisk());

        inbox = newer;
        relay.pollInbox();
        assertEquals(List.of(ack(901), ack(902)), acked);
        assertEquals("较新", onDisk());
        assertEquals("律师在桌面改的", kept());
    }

    // ==================== 替换之后的步骤没做成 ====================

    /** 第一次登记失败，之后照常。 */
    private void failFirstRegistration() {
        java.util.concurrent.atomic.AtomicBoolean first = new java.util.concurrent.atomic.AtomicBoolean(true);
        DocumentMirrorWriter real = writer, failing = org.mockito.Mockito.spy(writer);
        org.mockito.Mockito.doAnswer(i -> {
            if (!first.getAndSet(false)) return i.callRealMethod();
            real.replace(i.getArgument(0), i.getArgument(1), i.getArgument(2), i.getArgument(3),
                    () -> { throw new IllegalStateException("database"); });
            return null;
        }).when(failing).replace(org.mockito.ArgumentMatchers.anyLong(), any(), any(), any(), any());
        ReflectionTestUtils.setField(relay, "documentMirror", failing);
    }

    @Test
    void whenRegistrationFailsTheNextSnapshotDoesNotReplaceTheKeptDesktopEdit() throws Exception {
        backlog();
        failFirstRegistration();
        relay.pollInbox();
        assertOlderIsOnlyAcknowledged();
    }

    @Test
    void aSnapshotWhoseRegistrationFailedIsRegisteredOnTheNextRound() throws Exception {
        failFirstRegistration();
        assertFalse(land("快照一"));
        assertTrue(rows.findByProjectId(projectId).stream().noneMatch(f -> NAME.equals(f.getName())));
        assertTrue(poll());
        assertEquals("快照一", onDisk());
    }

    @Test
    void whenTheLastRecordCannotBeWrittenTheNextSnapshotDoesNotReplaceTheKeptDesktopEdit() throws Exception {
        backlog();
        java.util.concurrent.atomic.AtomicInteger refused = new java.util.concurrent.atomic.AtomicInteger();
        com.checkba.storage.StorageService disk = org.mockito.Mockito.spy(storage.getStorageService());
        org.mockito.Mockito.doAnswer(i -> {
            String key = i.getArgument(0);
            byte[] bytes = i.<java.io.InputStream>getArgument(1).readAllBytes();
            // 901 只在登记完成之后的那一次写进状态文件
            if (key.endsWith("-state") && new String(bytes, StandardCharsets.UTF_8).contains(" 901 ")
                    && refused.getAndIncrement() == 0) throw new com.checkba.storage.StorageException("disk full");
            return storage.getStorageService().save(key, new java.io.ByteArrayInputStream(bytes));
        }).when(disk).save(any(), any());
        StorageServiceFactory watched = mock(StorageServiceFactory.class);
        when(watched.getStorageService()).thenReturn(disk);
        writer = new DocumentMirrorWriter(watched, sessions);
        writer.clock = () -> now;
        ReflectionTestUtils.setField(relay, "documentMirror", writer);

        relay.pollInbox();
        assertEquals(1, refused.get());
        assertOlderIsOnlyAcknowledged();
    }

    /** 创建时间不带时区：云端时钟回拨、或编号从头数，都不能把较新的当成旧的丢掉。 */
    @Test
    void aSnapshotIsOnlySkippedWhenBothTimeAndNumberAreNotNewer() throws Exception {
        backlog();
        relay.pollInbox();
        contentById.put("903", "时钟回拨之后的");
        inbox = "[" + backlogItem(903, T1) + "]";
        relay.pollInbox();
        assertEquals("时钟回拨之后的", onDisk());
        contentById.put("5", "编号从头数之后的");
        inbox = "[" + backlogItem(5, "2026-12-26T09:00:00") + "]";
        relay.pollInbox();
        assertEquals("编号从头数之后的", onDisk());
    }

    /** 没有「已落最新」的记录：照常落盘。 */
    @Test
    void withoutAReadableRecordASnapshotStillLands() throws Exception {
        for (String broken : new String[] {"损坏", null}) {
            backlog();
            relay.pollInbox();
            assertEquals("较新", onDisk());
            if (broken == null) Files.delete(stateFile()); else Files.writeString(stateFile(), broken);
            inbox = "[" + backlogItem(901, T1) + "]";
            relay.pollInbox();
            assertEquals("较旧", onDisk());
            assertEquals("较新", kept(), "被换下的那份照样留底");
        }
    }

    /** 收件途中的临时文件：列目录、按名搜索与知识检索都看不到。 */
    @Test
    void theIncomingTemporaryFileIsHiddenFromAiTools(@Autowired com.checkba.service.ai.tools.FileTools tools) throws Exception {
        land("快照一");
        Path folder = disk().getParent();
        Files.writeString(folder.resolve("~$awd-mirror-x.tmp"), "half written");
        Files.writeString(folder.resolve("note.txt"), "text");
        String relative = resolver.projectRoot(projectId).relativize(folder).toString();
        com.checkba.service.ai.context.ProjectContextHolder.setProjectId(Long.toString(projectId));
        com.checkba.service.ai.context.ProjectContextHolder.setUserId(USER);
        try {
            String listed = tools.list_files(projectId, relative), found = tools.search_project_files("*", null);
            assertTrue(listed.contains("note.txt") && found.contains("note.txt"), listed + found);
            assertFalse(listed.contains("~$"), listed);
            assertFalse(found.contains("~$"), found);
        } finally {
            com.checkba.service.ai.context.ProjectContextHolder.clear();
        }
        var scanner = mock(com.checkba.service.ai.ProjectRagService.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        List<dev.langchain4j.data.document.Document> scanned = ReflectionTestUtils.invokeMethod(scanner, "scanDirectory",
                folder, new dev.langchain4j.data.document.parser.TextDocumentParser(), "",
                (java.util.function.Predicate<java.nio.file.Path>) path -> false);
        assertTrue(scanned.stream().anyMatch(d -> d.text().equals("text")));
        assertTrue(scanned.stream().noneMatch(d -> d.text().equals("half written")));
    }

    @Test
    void whenNothingCanBeKeptTheFileIsNotReplacedAndNotAcknowledged() throws Exception {
        land("快照一");
        Files.writeString(disk(), "律师在桌面改的");
        Files.delete(stateFile());
        Files.delete(keptDir());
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

    @Test
    void localReconciliationWaitsForMirrorRegistration() throws Exception {
        Project project = projects.findById(projectId).orElseThrow();
        project.setLocalRoot(Files.createDirectory(stateDir.resolve("local-project")).toString());
        projects.save(project);
        assertTrue(land("first snapshot"));
        enableVersions();
        var diskStorage = org.mockito.Mockito.spy(storage.getStorageService());
        CountDownLatch moved = new CountDownLatch(1), release = new CountDownLatch(1), scanning = new CountDownLatch(1);
        org.mockito.Mockito.doAnswer(inv -> {
            inv.callRealMethod();
            moved.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return null;
        }).when(diskStorage).move(any(), any());
        StorageServiceFactory watched = mock(StorageServiceFactory.class);
        when(watched.getStorageService()).thenReturn(diskStorage);
        ReflectionTestUtils.setField(relay, "documentMirror", new DocumentMirrorWriter(watched, sessions));
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var receiving = executor.submit(() -> land("second snapshot with a different size"));
            assertTrue(moved.await(5, TimeUnit.SECONDS));
            var scan = executor.submit(() -> {
                scanning.countDown();
                return localProjects.reconcileProject(projectId);
            });
            assertTrue(scanning.await(5, TimeUnit.SECONDS));
            // Let the old, uncoordinated scanner finish while publication is paused. The fixed scanner waits.
            try { scan.get(250, TimeUnit.MILLISECONDS); }
            catch (java.util.concurrent.TimeoutException expected) { }
            release.countDown();
            assertTrue(receiving.get(5, TimeUnit.SECONDS));
            var scanned = scan.get(5, TimeUnit.SECONDS);
            awaitSignals();
            assertAll(
                    () -> assertEquals(0, scanned.changed(), "the received bytes are already registered"),
                    () -> assertTrue(sessions.activeSession(projectId).isEmpty(), "a scan of a mirror must not start work"),
                    () -> assertEquals("second snapshot with a different size", onDisk()));
        } finally {
            release.countDown();
            executor.shutdown();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void firstAndLaterSnapshotsDoNotStartWorkWithVersionsAlreadyEnabled(boolean localFolder, boolean folderExists) throws Exception {
        if (localFolder) {
            Project project = projects.findById(projectId).orElseThrow();
            project.setLocalRoot(Files.createDirectory(stateDir.resolve("local-project")).toString());
            projects.save(project);
        }
        if (folderExists) files.createFolderQuietly(projectId, null, "插件文档", USER);
        enableVersions();
        String head = repo.resolveRef(projectId, "HEAD");
        for (String text : List.of("first snapshot", "second snapshot", "third snapshot")) {
            assertTrue(land(text));
            if (localFolder) assertEquals(0, localProjects.reconcileProject(projectId).changed());
            awaitSignals();
            assertEquals(text, onDisk());
            assertTrue(sessions.activeSession(projectId).isEmpty(), "receiving a snapshot must not open work");
            assertFalse(map("idleTimers").containsKey(projectId));
            assertFalse(map("pending").containsKey(projectId));
            assertEquals(head, repo.resolveRef(projectId, "HEAD"));
            assertEquals(1, sessions.changedCountLocked(projectId), "version panel still reports the received difference");
        }
        assertFalse(repo.pendingChanges(projectId).isEmpty(), "received content remains visible as an unsaved difference");

        // Receiving must not disable ordinary editing, including external changes discovered by a scan.
        if (localFolder) {
            Files.writeString(disk(), "a desktop edit with a different size");
            assertTrue(localProjects.reconcileProject(projectId).changed() > 0);
        } else if (folderExists) {
            files.createFile(projectId, null, "desktop-edit.txt", "txt", 0L, null, null, USER);
        } else {
            files.createFolder(projectId, null, "user-created-folder", USER);
        }
        awaitSignals();
        assertTrue(sessions.activeSession(projectId).isPresent());
    }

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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void updatingASnapshotLeavesWorkInProgressAsItIs(boolean firstSnapshot) throws Exception {
        if (!firstSnapshot) land("快照一");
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
        if (!firstSnapshot) Files.writeString(disk(), "律师在桌面改的");

        land("快照二");
        awaitSignals();

        WorkSession after = sessions.activeSession(projectId).orElseThrow();
        assertEquals(work.getId(), after.getId());
        assertEquals(lastActivity, after.getLastActivityAt());
        assertSame(idleTimer, map("idleTimers").get(projectId), "闲置结束的时刻不变");
        assertSame(autosave, map("pending").get(projectId));
        assertEquals(head, repo.resolveRef(projectId, "HEAD"));
        if (!firstSnapshot) assertEquals("律师在桌面改的", kept());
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
                if (pendingNames.isEmpty()) return storage.getStorageService(); // 下载之前先看状态文件的那一次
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
