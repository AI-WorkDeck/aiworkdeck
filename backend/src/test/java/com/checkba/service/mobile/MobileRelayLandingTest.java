// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.UserService;
import com.checkba.service.account.AccountService;
import com.checkba.storage.LocalFileStorageService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageProperties;
import com.checkba.storage.StorageServiceFactory;
import com.checkba.version.WorkSessionService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 手机影像与跨设备投送的落盘：字节先写到定好的位置，再带着这个路径登记。
 * 真实的登记、本机磁盘与 HTTP；登记的名字与路径必须就是写字节的那一个，重收同一份不再多一份。
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:mobile-relay-landing;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class MobileRelayLandingTest {

    private static final long USER = 1L;
    private static final AtomicLong PROJECT_IDS = new AtomicLong(285700);
    private static final String MEDIA_ID = "0a1b2c3d-1111-4222-8333-444455556666";
    private static final byte[] RECEIVED = "刚收到的内容\r\n\u0000".getBytes(StandardCharsets.UTF_8);
    private static final byte[] OTHER = "本机上的另一份内容\r\n\u0000".getBytes(StandardCharsets.UTF_8);

    @TempDir Path temp;
    @Autowired ProjectFileRepository files;
    @Autowired PlatformTransactionManager transactions;

    private HttpServer server;
    private ExecutorService serverThreads;
    private MobileRelayClientService relay;
    private ProjectFileService service;
    private AccountService account;
    private ProjectStorageResolver resolver;
    private long projectId;
    private volatile String inbox = "[]";
    private volatile String commands = "[]";
    /** 为真时云端不认「已收到」的回执，同一份留在云端等下一轮。 */
    private volatile boolean ackRefused;
    /** 清单里的大小在返回时按当时的正文现算，与真服务器一致。 */
    private static final String SIZE = "@size@";
    /** 云端这一次给的内容。 */
    private volatile byte[] offered = RECEIVED;
    /** 不为空时：下一次登记不成功，抛错前先做这一步（参数是登记的入参）。 */
    private volatile FailedRegistration failedRegistration;
    private final AtomicInteger downloads = new AtomicInteger();
    private final List<String> acked = new CopyOnWriteArrayList<>();

    private static final String CLOUD_PROJECT = "11111111-1111-4111-8111-111111111111";
    private static final String CLOUD_FILE = "22222222-2222-4222-8222-222222222222";
    /** 取回的那条传输在云端的状态。 */
    private volatile String transferStatus = "STAGED";

    private interface FailedRegistration { void before(Object[] args) throws Exception; }

    @AfterEach
    void tearDown() {
        if (relay != null) relay.shutdown();
        if (server != null) server.stop(0);
        if (serverThreads != null) serverThreads.shutdownNow();
    }

    private void setUp(boolean localFolder) throws Exception {
        projectId = PROJECT_IDS.incrementAndGet();
        Project project = new Project();
        project.setId(projectId);
        project.setUserId(USER);
        if (localFolder) project.setLocalRoot(temp.resolve("matter").toString());
        ProjectRepository projects = mock(ProjectRepository.class);
        when(projects.findById(projectId)).thenReturn(Optional.of(project));
        when(projects.findByUserIdOrderByCreatedAtDesc(USER)).thenReturn(List.of(project));
        StorageProperties properties = new StorageProperties();
        properties.getLocal().setRootPath(temp.resolve("storage").toString());
        properties.getLocal().setTemplatePath(temp.resolve("missing.docx").toString());
        resolver = new ProjectStorageResolver(properties, projects);
        StorageServiceFactory factory = mock(StorageServiceFactory.class);
        when(factory.getStorageService()).thenReturn(new LocalFileStorageService(resolver));
        ProjectFileService target = new ProjectFileService(files, mock(com.checkba.service.ai.ProjectRagService.class),
                factory, mock(WorkSessionService.class), mock(UserService.class),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.evidence.EvidenceLinkService.class));
        ReflectionTestUtils.invokeMethod(target, "setStorageResolverForTest", resolver);
        // 与应用里一样按方法上的 @Transactional 开事务
        ProxyFactory proxy = new ProxyFactory(target);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice((org.aopalliance.intercept.MethodInterceptor) call -> {
            FailedRegistration failing = failedRegistration;
            String method = call.getMethod().getName();
            // 带路径的 createFile 与 registerFile 前六个入参相同，都是「登记已写好的文件」
            boolean registers = "registerFile".equals(method)
                    || "createFile".equals(method) && call.getArguments().length > 5 && call.getArguments()[5] != null;
            if (failing == null || !registers) return call.proceed();
            failedRegistration = null;
            failing.before(call.getArguments());
            throw new IllegalStateException("registration refused");
        });
        proxy.addAdvice(new TransactionInterceptor(transactions, new AnnotationTransactionAttributeSource()));
        service = (ProjectFileService) proxy.getProxy();

        account = mock(AccountService.class);
        when(account.currentKeyOrNull()).thenReturn("awdk_test");
        when(account.accountFingerprintOrNull()).thenReturn("fp-1234");
        when(account.currentAccountIdOrNull()).thenReturn("acct-1");
        when(account.connectionSnapshot()).thenReturn(
                new AccountService.ConnectionSnapshot("https://www.aiworkdeck.com", "awdk_test", "fp-1234", 0));
        when(account.isCurrentConnection(any())).thenReturn(true);
        LocalIdentityService identity = mock(LocalIdentityService.class);
        when(identity.localUserId()).thenReturn(USER);

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverThreads = Executors.newCachedThreadPool(r -> { Thread t = new Thread(r); t.setDaemon(true); return t; });
        server.setExecutor(serverThreads);
        server.createContext("/", this::answer);
        server.start();
        relay = new MobileRelayClientService(true, true, "http://127.0.0.1:" + server.getAddress().getPort(),
                "https://www.aiworkdeck.com", temp.resolve("state").toString(), account, identity, projects,
                service, factory, mock(ProjectAiMessageService.class), mock(DesktopRefHandler.class));
    }

    private void answer(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        ex.getRequestBody().readAllBytes();
        byte[] body;
        if (path.endsWith("/content")) {
            downloads.incrementAndGet();
            ex.getResponseHeaders().add("Content-Type", "application/octet-stream");
            body = offered;
        } else {
            if (path.endsWith("/ack")) acked.add(path);
            String json = switch (path) {
                case "/api/auth/awdk-login" -> "{\"code\":0,\"data\":{\"token\":\"awdt_test\",\"userId\":3,\"username\":\"awd_x\"}}";
                case "/api/mobile/inbox" -> inbox.replace(SIZE, "" + offered.length);
                case "/api/mobile/transfer/commands" -> "{\"code\":0,\"commands\":" + commands.replace(SIZE, "" + offered.length) + ",\"hot\":false}";
                case "/api/mobile/conversations" -> "[]";
                case "/api/mobile/transfer/5" -> "{\"code\":0,\"transfer\":{\"status\":\"" + transferStatus
                        + "\",\"fileName\":\"合同.docx\",\"fileSize\":" + offered.length + "}}";
                case "/api/mobile/catalog/" + CLOUD_PROJECT + "/files" -> "{\"files\":[{\"uid\":\"" + CLOUD_FILE
                        + "\",\"source\":\"cloud\",\"name\":\"合同.docx\",\"size\":" + offered.length + "}]}";
                default -> path.endsWith("/ack") && ackRefused ? "{\"code\":1}" : "{\"code\":0}";
            };
            body = json.getBytes(StandardCharsets.UTF_8);
        }
        ex.sendResponseHeaders(200, body.length);
        ex.getResponseBody().write(body);
        ex.close();
    }

    private void offerCapture() { offerCapture(MEDIA_ID); }

    private void offerCapture(String mediaId) {
        inbox = "[{\"id\":21,\"projectKey\":\"" + projectId + "\",\"clientMediaId\":\"" + mediaId + "\","
                + "\"fileName\":\"现场.jpg\",\"mediaType\":\"image\",\"fileSize\":" + SIZE + ","
                + "\"capturedAt\":\"2026-10-10T10:00:00\"}]";
    }

    private void offerTransfer() {
        commands = "[{\"id\":3,\"kind\":\"PUSH\",\"projectKey\":\"" + projectId + "\",\"fileName\":\"报告.docx\",\"fileSize\":"
                + SIZE + "}]";
    }

    /** 恰好登记一份：名字是定好的那个，登记的路径读出来就是刚收到的内容。 */
    private ProjectFile assertLanded(String name, String folder) throws Exception {
        List<ProjectFile> rows = files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(projectId).stream()
                .filter(f -> !Boolean.TRUE.equals(f.getIsFolder())).toList();
        assertEquals(1, rows.size());
        ProjectFile row = rows.get(0);
        String key = "projects/" + projectId + "/" + folder + "/" + name;
        assertAll(
                () -> assertEquals(name, row.getName()),
                () -> assertEquals(key, row.getFilePath()),
                () -> assertArrayEquals(RECEIVED, Files.readAllBytes(resolver.resolve(row.getFilePath()))));
        return row;
    }

    private ProjectFile assertCapture() throws Exception {
        return assertLanded(MobileRelayClientService.landedFileName("现场.jpg", MEDIA_ID), "现场影像/2026-10-10");
    }

    private ProjectFile assertTransfer() throws Exception {
        return assertLanded("报告-t3.docx", "跨设备文件/" + LocalDate.now());
    }

    @ParameterizedTest(name = "本机文件夹项目={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("手机影像落盘：登记的路径就是写字节的位置，名字不带编号")
    void aCaptureIsRegisteredWhereItsBytesWereWritten(boolean localFolder) throws Exception {
        setUp(localFolder);
        offerCapture();
        relay.pollInbox();
        assertCapture();
        assertEquals(List.of("/api/mobile/inbox/21/ack"), acked);
    }

    @ParameterizedTest(name = "本机文件夹项目={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("同一份影像重收：不再登记一份，名字与内容不变")
    void aCaptureReceivedAgainChangesNothing(boolean localFolder) throws Exception {
        setUp(localFolder);
        offerCapture();
        relay.pollInbox();
        Long id = assertCapture().getId();
        relay.pollInbox();
        assertEquals(id, assertCapture().getId());
        assertEquals(1, downloads.get());
        assertEquals(2, acked.size());
    }

    @ParameterizedTest(name = "本机文件夹项目={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("跨设备投送落盘：登记的路径就是写字节的位置，名字不带编号")
    void aTransferIsRegisteredWhereItsBytesWereWritten(boolean localFolder) throws Exception {
        setUp(localFolder);
        offerTransfer();
        relay.pollInbox();
        assertTransfer();
        assertEquals(List.of("/api/mobile/transfer/3/ack"), acked);
    }

    @ParameterizedTest(name = "本机文件夹项目={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("同一条投送重收：不再登记一份，名字与内容不变")
    void aTransferReceivedAgainChangesNothing(boolean localFolder) throws Exception {
        setUp(localFolder);
        offerTransfer();
        relay.pollInbox();
        Long id = assertTransfer().getId();
        relay.pollInbox();
        assertEquals(id, assertTransfer().getId());
        assertEquals(2, acked.size());
    }

    /** 收下一次但回执没被认；本机这份改过内容后删进回收站；云端再给同一份。 */
    private void assertRecycledCopySurvivesResend(ProjectFile landed) throws Exception {
        assertEquals(1, acked.size());
        assertEquals(1, downloads.get());
        Path place = resolver.resolve(landed.getFilePath());
        Files.write(place, OTHER);
        service.delete(landed.getId(), USER);
        List<Long> rowsBefore = rowIds();
        List<String> diskBefore = diskFiles();
        ackRefused = false;

        relay.pollInbox();

        assertEquals(2, acked.size(), "the second round must have been completed");
        ProjectFile recycled = files.findById(landed.getId()).orElseThrow();
        assertTrue(recycled.getIsDeleted());
        assertEquals(text(OTHER), text(Files.readAllBytes(resolver.resolve(recycled.getFilePath()))),
                "the recycled file must keep its bytes");
        assertAll(
                () -> assertEquals(1, downloads.get(), "the second round only acknowledges"),
                () -> assertEquals(rowsBefore, rowIds(), "no row may be added"),
                () -> assertEquals(diskBefore, diskFiles(), "no file may be added"));
    }

    /** 全部登记行，含文件夹与回收站里的。 */
    private List<Long> rowIds() {
        return files.findByProjectId(projectId).stream().map(ProjectFile::getId).sorted().toList();
    }

    private List<String> diskFiles() throws IOException {
        try (var walk = Files.walk(temp)) {
            return walk.filter(Files::isRegularFile).filter(p -> !p.startsWith(temp.resolve("state")))
                    .map(Path::toString).sorted().toList();
        }
    }

    /** 接收位置上先放一份没有登记的同名文件，再收。 */
    private void assertUnregisteredFileSurvives(String folder, String name) throws Exception {
        Path place = resolver.resolve("projects/" + projectId + "/" + folder + "/" + name);
        Files.createDirectories(place.getParent());
        Files.write(place, OTHER);

        relay.pollInbox();

        assertEquals(1, acked.size(), "the round must have been completed");
        List<ProjectFile> rows = files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(projectId).stream()
                .filter(f -> !Boolean.TRUE.equals(f.getIsFolder())).toList();
        assertEquals(1, rows.size());
        assertAll(
                () -> assertEquals(text(RECEIVED), text(Files.readAllBytes(resolver.resolve(rows.get(0).getFilePath()))),
                        "the registered file holds the received bytes"),
                () -> assertEquals(text(OTHER), text(Files.readAllBytes(place)), "the unregistered file must keep its bytes"));
    }

    private static String text(byte[] bytes) { return new String(bytes, StandardCharsets.UTF_8); }

    @ParameterizedTest(name = "本机文件夹项目={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("影像回执没送达、本机这份改过并删进回收站后重收：回收站里那份逐字节不变")
    void aCaptureReceivedAgainKeepsTheRecycledCopy(boolean localFolder) throws Exception {
        setUp(localFolder);
        ackRefused = true;
        offerCapture();
        relay.pollInbox();
        assertRecycledCopySurvivesResend(assertCapture());
    }

    @ParameterizedTest(name = "本机文件夹项目={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("投送回执没送达、本机这份改过并删进回收站后重收：回收站里那份逐字节不变")
    void aTransferReceivedAgainKeepsTheRecycledCopy(boolean localFolder) throws Exception {
        setUp(localFolder);
        ackRefused = true;
        offerTransfer();
        relay.pollInbox();
        assertRecycledCopySurvivesResend(assertTransfer());
    }

    @ParameterizedTest(name = "本机文件夹项目={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("影像的位置上已有没登记的同名文件：那份内容不变，收到的内容照样登记")
    void aCaptureKeepsAnUnregisteredFileInItsPlace(boolean localFolder) throws Exception {
        setUp(localFolder);
        offerCapture();
        assertUnregisteredFileSurvives("现场影像/2026-10-10", MobileRelayClientService.landedFileName("现场.jpg", MEDIA_ID));
    }

    @ParameterizedTest(name = "本机文件夹项目={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("投送的位置上已有没登记的同名文件：那份内容不变，收到的内容照样登记")
    void aTransferKeepsAnUnregisteredFileInItsPlace(boolean localFolder) throws Exception {
        setUp(localFolder);
        offerTransfer();
        assertUnregisteredFileSurvives("跨设备文件/" + LocalDate.now(), "报告-t3.docx");
    }

    private static final String CAPTURE_NAME = MobileRelayClientService.landedFileName("现场.jpg", MEDIA_ID);

    /** 全部文件行，含回收站里的。 */
    private List<ProjectFile> allFiles() {
        return files.findByProjectId(projectId).stream().filter(f -> !Boolean.TRUE.equals(f.getIsFolder())).toList();
    }

    private String content(ProjectFile file) throws IOException {
        return text(Files.readAllBytes(resolver.resolve(file.getFilePath())));
    }

    private Path hold(String folder, String name, byte[] bytes) throws IOException {
        Path place = resolver.resolve("projects/" + projectId + "/" + folder + "/" + name);
        Files.createDirectories(place.getParent());
        return Files.write(place, bytes);
    }

    private long temporaryFiles() throws IOException {
        try (var walk = Files.walk(temp)) {
            return walk.filter(p -> p.getFileName().toString().startsWith("~$")).count();
        }
    }

    /** 位置被占着，第一次换名存下；回执没送达再收，还是那一份。 */
    private void assertRenamedCopyIsRecognised(String numbered) throws Exception {
        ackRefused = true;
        relay.pollInbox();
        List<ProjectFile> first = allFiles();
        assertEquals(1, first.size());
        assertEquals(numbered, first.get(0).getName());
        ackRefused = false;
        relay.pollInbox();
        assertEquals(2, acked.size());
        assertEquals(1, downloads.get(), "the second round only acknowledges");
        assertEquals(List.of(first.get(0).getId()), allFiles().stream().map(ProjectFile::getId).toList());
        assertEquals(text(RECEIVED), content(allFiles().get(0)));
        assertEquals(0, temporaryFiles());
    }

    @ParameterizedTest(name = "本机文件夹项目={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("换了名字的影像重收：不再多出一份")
    void aRenamedCaptureReceivedAgainChangesNothing(boolean localFolder) throws Exception {
        setUp(localFolder);
        hold("现场影像/2026-10-10", CAPTURE_NAME, OTHER);
        offerCapture();
        assertRenamedCopyIsRecognised("现场-0a1b2c3d (1).jpg");
    }

    @ParameterizedTest(name = "本机文件夹项目={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("换了名字的投送重收：不再多出一份")
    void aRenamedTransferReceivedAgainChangesNothing(boolean localFolder) throws Exception {
        setUp(localFolder);
        hold("跨设备文件/" + LocalDate.now(), "报告-t3.docx", OTHER);
        offerTransfer();
        assertRenamedCopyIsRecognised("报告-t3 (1).docx");
    }

    /** 两份的预定路径相同、编号不同：先到的那份不变，后到的另存，各读出各的内容。 */
    private void assertBothKept(ProjectFile first) throws Exception {
        relay.pollInbox();
        assertEquals(2, acked.size());
        List<ProjectFile> rows = allFiles();
        assertEquals(2, rows.size());
        ProjectFile second = rows.stream().filter(f -> !f.getId().equals(first.getId())).findFirst().orElseThrow();
        assertFalse(second.getIsDeleted());
        assertAll(
                () -> assertNotEquals(first.getFilePath(), second.getFilePath()),
                () -> assertEquals(text(RECEIVED), content(first)),
                () -> assertEquals(text(offered), content(second)));
    }

    @ParameterizedTest(name = "先到的在回收站={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("另一份影像的编号前 8 位与原名都相同：两份内容都在")
    void anotherCaptureWithTheSamePlaceIsKept(boolean recycled) throws Exception {
        setUp(true);
        offerCapture();
        relay.pollInbox();
        ProjectFile first = assertCapture();
        if (recycled) service.delete(first.getId(), USER);
        offered = OTHER;
        offerCapture("0a1b2c3d-9999-4222-8333-444455556666");
        assertBothKept(first);
    }

    @ParameterizedTest(name = "先到的在回收站={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("另一个账号的投送编号与原名都相同：两份内容都在")
    void anotherTransferWithTheSamePlaceIsKept(boolean recycled) throws Exception {
        setUp(true);
        offerTransfer();
        relay.pollInbox();
        ProjectFile first = assertTransfer();
        if (recycled) service.delete(first.getId(), USER);
        offered = OTHER;
        when(account.currentAccountIdOrNull()).thenReturn("acct-2");
        assertBothKept(first);
    }

    @ParameterizedTest(name = "本机文件夹项目={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("日期文件夹整个删进回收站后重收：只补回执，不另存、不再建文件夹")
    void aCaptureInARecycledDayFolderIsRecognised(boolean localFolder) throws Exception {
        setUp(localFolder);
        ackRefused = true;
        offerCapture();
        relay.pollInbox();
        ProjectFile landed = assertCapture();
        service.delete(landed.getParentId(), USER);
        List<Long> before = files.findByProjectId(projectId).stream().map(ProjectFile::getId).sorted().toList();
        ackRefused = false;

        relay.pollInbox();

        assertEquals(2, acked.size());
        assertEquals(1, downloads.get());
        assertEquals(before, files.findByProjectId(projectId).stream().map(ProjectFile::getId).sorted().toList());
        assertTrue(files.findById(landed.getId()).orElseThrow().getIsDeleted());
        assertEquals(text(RECEIVED), content(landed));
    }

    @ParameterizedTest(name = "本机文件夹项目={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("投送隔天重收：认得出前一天收到的那份，不另存")
    void aTransferReceivedAgainOnAnotherDayIsRecognised(boolean localFolder) throws Exception {
        setUp(localFolder);
        ackRefused = true;
        offerTransfer();
        relay.pollInbox();
        ProjectFile landed = assertTransfer();
        // 把收到的那份挪成「前一天」的样子：文件夹名、存储路径与磁盘位置都是昨天的
        String yesterday = LocalDate.now().minusDays(1).toString();
        ProjectFile day = files.findById(landed.getParentId()).orElseThrow();
        Path from = resolver.resolve(landed.getFilePath());
        day.setName(yesterday);
        files.saveAndFlush(day);
        landed.setFilePath("projects/" + projectId + "/跨设备文件/" + yesterday + "/报告-t3.docx");
        files.saveAndFlush(landed);
        Files.createDirectories(resolver.resolve(landed.getFilePath()).getParent());
        Files.move(from, resolver.resolve(landed.getFilePath()));
        ackRefused = false;

        relay.pollInbox();

        assertEquals(2, acked.size());
        assertEquals(1, downloads.get());
        assertEquals(List.of(landed.getId()), allFiles().stream().map(ProjectFile::getId).toList());
        assertEquals(text(RECEIVED), content(landed));
    }

    @ParameterizedTest(name = "影像={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("位置上没登记的文件内容与收到的一致：直接登记那一份，不另存")
    void anUnregisteredFileWithTheSameContentIsRegistered(boolean capture) throws Exception {
        setUp(true);
        if (capture) {
            hold("现场影像/2026-10-10", CAPTURE_NAME, RECEIVED);
            offerCapture();
        } else {
            hold("跨设备文件/" + LocalDate.now(), "报告-t3.docx", RECEIVED);
            offerTransfer();
        }
        Path place = resolver.resolve("projects/" + projectId + "/" + (capture
                ? "现场影像/2026-10-10/" + CAPTURE_NAME : "跨设备文件/" + LocalDate.now() + "/报告-t3.docx"));
        FileTime written = FileTime.from(Instant.parse("2026-01-02T03:04:05Z"));
        Files.setLastModifiedTime(place, written);
        Object identity = Files.readAttributes(place, BasicFileAttributes.class).fileKey();
        relay.pollInbox();
        if (capture) assertCapture(); else assertTransfer();
        assertEquals(1, acked.size());
        assertEquals(0, temporaryFiles());
        assertEquals(written, Files.getLastModifiedTime(place), "the file already there must not be written again");
        assertEquals(identity, Files.readAttributes(place, BasicFileAttributes.class).fileKey(),
                "the file already there must not be replaced");
    }

    @ParameterizedTest(name = "内容一致={0}, 在回收站={1}")
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    @DisplayName("早期登记没有编号：内容一致才算同一份并补上编号，不一致就另存")
    void anEarlierRowWithoutAnIdIsMatchedByContent(boolean same, boolean recycled) throws Exception {
        setUp(true);
        offerCapture();
        relay.pollInbox();
        ProjectFile earlier = assertCapture();
        earlier.setMetaJson("{\"kept\":1}");
        files.saveAndFlush(earlier);
        if (recycled) service.delete(earlier.getId(), USER);
        if (!same) offered = OTHER;

        if (!same) {
            assertBothKept(earlier);
            assertEquals("{\"kept\":1}", files.findById(earlier.getId()).orElseThrow().getMetaJson());
            return;
        }
        relay.pollInbox();
        relay.pollInbox();
        assertEquals(3, acked.size());
        assertEquals(2, downloads.get(), "once matched, the row is recognised by its id");
        assertEquals(1, allFiles().size());
        ProjectFile row = allFiles().get(0);
        assertEquals(recycled, row.getIsDeleted());
        assertEquals("{\"kept\":1,\"mobileCaptureId\":\"" + MEDIA_ID + "\",\"mobileCaptureSource\":\"" + source() + "\"}",
                row.getMetaJson());
        assertEquals(0, temporaryFiles());
    }

    @Test
    @DisplayName("早期登记内容一致、编号却补不上：另存一份，不凭那一行补回执；再收一次认得出")
    void anEarlierRowThatCannotCarryTheIdGetsASeparateCopy() throws Exception {
        setUp(true);
        offerCapture();
        relay.pollInbox();
        ProjectFile earlier = assertCapture();
        earlier.setMetaJson("[]");
        files.saveAndFlush(earlier);

        relay.pollInbox();
        assertEquals(2, allFiles().size());
        relay.pollInbox();
        assertEquals(2, allFiles().size());
        assertEquals(2, downloads.get());
        assertEquals("[]", files.findById(earlier.getId()).orElseThrow().getMetaJson());
        for (ProjectFile row : allFiles()) {
            assertEquals(text(RECEIVED), text(Files.readAllBytes(resolver.resolve(row.getFilePath()))));
        }
    }

    private String source() { return ReflectionTestUtils.invokeMethod(relay, "documentOrigin"); }

    @ParameterizedTest(name = "先到的在回收站={0}, 内容一致={1}")
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    @DisplayName("另一个账号的影像编号相同：两份都在，各记各的来源")
    void aCaptureWithTheSameIdFromAnotherAccountIsKept(boolean recycled, boolean same) throws Exception {
        setUp(true);
        offerCapture();
        relay.pollInbox();
        ProjectFile first = assertCapture();
        String firstMeta = first.getMetaJson();
        if (recycled) service.delete(first.getId(), USER);
        if (!same) offered = OTHER;
        when(account.currentAccountIdOrNull()).thenReturn("acct-2");
        assertBothKept(first);
        assertEquals(2, downloads.get());
        for (ProjectFile row : allFiles()) {
            if (row.getId().equals(first.getId())) assertEquals(firstMeta, row.getMetaJson());
            else assertEquals("{\"mobileCaptureId\":\"" + MEDIA_ID + "\",\"mobileCaptureSource\":\"" + source() + "\"}",
                    row.getMetaJson());
        }
    }

    @ParameterizedTest(name = "内容一致={0}, 在回收站={1}")
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    @DisplayName("早期登记有影像编号没有来源、已改过名：内容一致才算同一份并补上来源，不一致就另存")
    void anEarlierRowWithoutASourceIsMatchedByContent(boolean same, boolean recycled) throws Exception {
        setUp(true);
        offerCapture();
        relay.pollInbox();
        ProjectFile landed = assertCapture();
        service.rename(landed.getId(), "现场照片.jpg", USER);
        ProjectFile earlier = files.findById(landed.getId()).orElseThrow();
        String earlierMeta = "{\"mobileCaptureId\":\"" + MEDIA_ID + "\"}";
        earlier.setMetaJson(earlierMeta);
        files.saveAndFlush(earlier);
        if (recycled) service.delete(earlier.getId(), USER);
        if (!same) {
            offered = OTHER;
            assertBothKept(earlier);
            assertEquals(earlierMeta, files.findById(earlier.getId()).orElseThrow().getMetaJson());
            return;
        }
        relay.pollInbox();
        relay.pollInbox();
        assertEquals(3, acked.size());
        assertEquals(2, downloads.get(), "once matched, the row is recognised by its id and source");
        assertEquals(1, allFiles().size());
        ProjectFile row = allFiles().get(0);
        assertEquals(recycled, row.getIsDeleted());
        assertEquals("{\"mobileCaptureId\":\"" + MEDIA_ID + "\",\"mobileCaptureSource\":\"" + source() + "\"}",
                row.getMetaJson());
    }

    private void offer(boolean capture) {
        if (capture) offerCapture(); else offerTransfer();
    }

    /** 收到的那一份本来要放的位置。 */
    private Path place(boolean capture) {
        return resolver.resolve("projects/" + projectId + "/" + (capture ? "现场影像/2026-10-10/" + CAPTURE_NAME
                : "跨设备文件/" + LocalDate.now() + "/报告-t3.docx"));
    }

    /** 按 registerFile 的入参登记，元数据换成给定的：文件夹监听抢先登记时就是这样。 */
    private ProjectFile registeredByWatcher(Object[] args, String meta) {
        return service.registerFile((Long) args[0], (Long) args[1], (String) args[2], (String) args[3], (Long) args[4],
                (String) args[5], meta, USER);
    }

    @ParameterizedTest(name = "影像={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("登记失败、没有任何一行指着刚放好的文件：删掉它、不补回执，下一轮重新收下")
    void aFailedRegistrationLeavesNoFileBehind(boolean capture) throws Exception {
        setUp(true);
        offer(capture);
        List<Path> placed = new CopyOnWriteArrayList<>();
        failedRegistration = args -> placed.add(Files.exists(place(capture)) ? place(capture) : temp);
        relay.pollInbox();
        assertEquals(List.of(place(capture)), placed, "the file was in place when the registration failed");
        assertEquals(List.of(), acked);
        assertEquals(List.of(), allFiles());
        assertEquals(List.of(), diskFiles());

        relay.pollInbox();
        assertEquals(1, acked.size());
        if (capture) assertCapture(); else assertTransfer();
        assertEquals(1, diskFiles().size());
    }

    @ParameterizedTest(name = "影像={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("登记失败、监听已登记且内容一致：认下那一行并补上编号，重收不再多一份")
    void aFileRegisteredByTheWatcherIsClaimed(boolean capture) throws Exception {
        setUp(true);
        offer(capture);
        failedRegistration = args -> registeredByWatcher(args, "{\"kept\":1}");
        relay.pollInbox();
        ProjectFile row = capture ? assertCapture() : assertTransfer();
        assertEquals(1, acked.size());
        assertEquals(capture ? "{\"kept\":1,\"mobileCaptureId\":\"" + MEDIA_ID + "\",\"mobileCaptureSource\":\"" + source() + "\"}"
                : "{\"kept\":1,\"mobileTransferId\":\"" + source() + ":3\"}", row.getMetaJson());
        relay.pollInbox();
        assertEquals(1, downloads.get());
        assertEquals(1, allFiles().size());
        assertEquals(1, diskFiles().size());
    }

    @ParameterizedTest(name = "影像={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("登记失败、监听登记后又删进回收站：字节保留，只补回执，不做后续步骤")
    void aFileRecycledAfterTheWatcherRegisteredItKeepsItsBytes(boolean capture) throws Exception {
        setUp(true);
        MobileCaptureMoveFiles moves = mock(MobileCaptureMoveFiles.class);
        ReflectionTestUtils.setField(relay, "captureMoveFiles", moves);
        offer(capture);
        failedRegistration = args -> service.delete(registeredByWatcher(args, null).getId(), USER);
        relay.pollInbox();
        assertEquals(1, allFiles().size());
        ProjectFile row = allFiles().get(0);
        assertTrue(row.getIsDeleted());
        assertEquals(text(RECEIVED), content(row));
        assertEquals(1, acked.size());
        verify(moves, never()).rememberCapture(any(), any(), any());
        relay.pollInbox();
        assertEquals(1, downloads.get());
        assertEquals(1, allFiles().size());
    }

    @ParameterizedTest(name = "影像={0}, 监听已登记={1}")
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    @DisplayName("登记失败、位置上已换成别的内容：不删、不认、不补回执，下一轮另存")
    void aFileReplacedBeforeTheRegistrationFailedIsLeftAlone(boolean capture, boolean registered) throws Exception {
        setUp(true);
        offer(capture);
        failedRegistration = args -> {
            Files.write(place(capture), OTHER);
            if (registered) registeredByWatcher(args, null);
        };
        relay.pollInbox();
        assertEquals(List.of(), acked);
        assertEquals(text(OTHER), text(Files.readAllBytes(place(capture))));
        assertEquals(registered ? 1 : 0, allFiles().size());
        if (registered) assertNull(allFiles().get(0).getMetaJson());

        relay.pollInbox();
        assertEquals(1, acked.size());
        assertEquals(text(OTHER), text(Files.readAllBytes(place(capture))));
        assertEquals(registered ? 2 : 1, allFiles().size());
        assertEquals(1, allFiles().stream().filter(f -> f.getMetaJson() != null).count());
        assertEquals(text(RECEIVED), content(allFiles().stream().filter(f -> f.getMetaJson() != null).findFirst().orElseThrow()));
        assertEquals(2, diskFiles().size());
    }

    @ParameterizedTest(name = "影像={0}, 元数据={1}")
    @CsvSource(delimiter = '|', value = {"true|{\"mobileCaptureId\":\"another\"}", "false|{\"mobileTransferId\":\"another:3\"}",
            "true|[]", "false|[]"})
    @DisplayName("登记失败、那一行写着别的编号，或编号补不上：不删、不认、不补回执")
    void aRowThatCannotCarryTheIdIsNotClaimed(boolean capture, String meta) throws Exception {
        setUp(true);
        offer(capture);
        failedRegistration = args -> registeredByWatcher(args, meta);
        relay.pollInbox();
        assertEquals(List.of(), acked);
        assertEquals(1, allFiles().size());
        assertEquals(meta, allFiles().get(0).getMetaJson());
        assertEquals(text(RECEIVED), text(Files.readAllBytes(place(capture))));
    }

    // ==================== 从云端目录或传输取回一份（importCatalogFile） ====================

    /** 取回一份，返回登记的那一行。 */
    private ProjectFile fetch(boolean transfer) {
        Object id = relay.importCatalogFile(projectId, transfer ? "" : CLOUD_PROJECT, transfer ? "" : CLOUD_FILE,
                transfer ? 5L : null, relay.catalogAccountScope()).get("fileId");
        return files.findById((Long) id).orElseThrow();
    }

    private static String fetchedName(boolean transfer) {
        return "合同-" + (transfer ? "transfer-5" : CLOUD_FILE) + ".docx";
    }

    private Path fetchedPlace(boolean transfer) {
        return resolver.resolve("projects/" + projectId + "/云端文件/" + fetchedName(transfer));
    }

    private long unfinishedFetches() throws IOException {
        try (var walk = Files.walk(temp)) {
            return walk.filter(p -> p.getFileName().toString().endsWith(".tmp")).count();
        }
    }

    @ParameterizedTest(name = "本机文件夹项目={0}, 传输={1}")
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    @DisplayName("取回过的一份改过并删进回收站后再取回：回收站里那份逐字节不变，新取回的另存")
    void aFileFetchedAgainKeepsTheRecycledCopy(boolean localFolder, boolean transfer) throws Exception {
        setUp(localFolder);
        ProjectFile first = fetch(transfer);
        assertEquals(text(RECEIVED), content(first));
        Files.write(resolver.resolve(first.getFilePath()), OTHER);
        service.delete(first.getId(), USER);

        ProjectFile second = fetch(transfer);

        assertNotEquals(first.getId(), second.getId());
        ProjectFile recycled = files.findById(first.getId()).orElseThrow();
        assertTrue(recycled.getIsDeleted());
        assertAll(
                () -> assertEquals(text(OTHER), content(recycled), "the recycled file must keep its bytes"),
                () -> assertEquals(text(RECEIVED), content(second)),
                () -> assertEquals(0, unfinishedFetches()));
        assertEquals(second.getId(), fetch(transfer).getId(), "the copy just fetched is recognised");
    }

    @ParameterizedTest(name = "本机文件夹项目={0}, 传输={1}")
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    @DisplayName("取回的位置上已有没登记的同名文件：那份内容不变，取回的另存")
    void aFetchKeepsAnUnregisteredFileInItsPlace(boolean localFolder, boolean transfer) throws Exception {
        setUp(localFolder);
        hold("云端文件", fetchedName(transfer), OTHER);
        ProjectFile row = fetch(transfer);
        assertAll(
                () -> assertEquals(text(OTHER), text(Files.readAllBytes(fetchedPlace(transfer))),
                        "the unregistered file must keep its bytes"),
                () -> assertEquals(text(RECEIVED), content(row)),
                () -> assertEquals(0, unfinishedFetches()));
        assertEquals(row.getId(), fetch(transfer).getId(), "the copy just fetched is recognised");
    }

    @ParameterizedTest(name = "传输={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("取回后账户核对不过：位置上原有的文件还在")
    void anAccountChangeAfterTheDownloadKeepsTheFileInItsPlace(boolean transfer) throws Exception {
        setUp(true);
        hold("云端文件", fetchedName(transfer), OTHER);
        when(account.accountFingerprintOrNull()).thenAnswer(call -> {
            try (var walk = Files.walk(temp.resolve("matter"))) {
                boolean placed = walk.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".docx"))
                        .anyMatch(p -> { try { return text(Files.readAllBytes(p)).equals(text(RECEIVED)); } catch (IOException e) { return false; } });
                return placed ? "fp-other" : "fp-1234";
            }
        });
        assertThrows(RuntimeException.class, () -> fetch(transfer));
        assertEquals(List.of(), acked);
        assertTrue(Files.exists(fetchedPlace(transfer)), "the file already there must not be deleted");
        assertEquals(text(OTHER), text(Files.readAllBytes(fetchedPlace(transfer))));
        for (ProjectFile row : allFiles()) assertEquals(text(RECEIVED), content(row));
    }

    @ParameterizedTest(name = "传输={0}, 监听已登记={1}")
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    @DisplayName("取回后登记失败、位置上已换成别的内容：不删")
    void aFetchedFileReplacedBeforeTheRegistrationFailedIsLeftAlone(boolean transfer, boolean registered) throws Exception {
        setUp(true);
        failedRegistration = args -> {
            Files.write(fetchedPlace(transfer), OTHER);
            if (registered) registeredByWatcher(args, null);
        };
        assertThrows(IllegalStateException.class, () -> fetch(transfer));
        assertEquals(List.of(), acked);
        assertTrue(Files.exists(fetchedPlace(transfer)), "content that is not the fetched one must not be deleted");
        assertEquals(text(OTHER), text(Files.readAllBytes(fetchedPlace(transfer))));
        assertEquals(registered ? 1 : 0, allFiles().size());
    }

    @ParameterizedTest(name = "传输={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("取回后登记失败、位置上原有没登记的文件：原有的不删不改")
    void aFailedRegistrationKeepsTheFileAlreadyInThePlace(boolean transfer) throws Exception {
        setUp(true);
        hold("云端文件", fetchedName(transfer), OTHER);
        failedRegistration = args -> { };
        assertThrows(IllegalStateException.class, () -> fetch(transfer));
        assertEquals(List.of(), acked);
        assertTrue(Files.exists(fetchedPlace(transfer)), "the file already there must not be deleted");
        assertEquals(text(OTHER), text(Files.readAllBytes(fetchedPlace(transfer))));
        assertEquals(1, diskFiles().size());
    }

    @ParameterizedTest(name = "传输={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("取回后登记失败、监听已登记同一份：那一行的文件还在")
    void aFetchedFileRegisteredByTheWatcherKeepsItsBytes(boolean transfer) throws Exception {
        setUp(true);
        failedRegistration = args -> registeredByWatcher(args, null);
        try { fetch(transfer); } catch (IllegalStateException allowed) { }
        assertEquals(1, allFiles().size());
        assertTrue(Files.exists(resolver.resolve(allFiles().get(0).getFilePath())), "a registered file must keep its bytes");
        assertEquals(text(RECEIVED), content(allFiles().get(0)));
        assertEquals(allFiles().get(0).getId(), fetch(transfer).getId());
        assertEquals(1, allFiles().size());
    }

    @ParameterizedTest(name = "内容一致={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("在用的同名文件没有编号：内容一致才算取回过，不一致就另存，之后才补回执")
    void aSameNamedFileWithoutAnIdIsMatchedByContent(boolean same) throws Exception {
        setUp(true);
        ProjectFile earlier = fetch(true);
        earlier.setMetaJson(null);
        files.saveAndFlush(earlier);
        if (!same) Files.write(resolver.resolve(earlier.getFilePath()), OTHER);
        ProjectFile row = fetch(true);
        assertEquals(2, acked.size());
        assertEquals(same, earlier.getId().equals(row.getId()));
        assertEquals(text(same ? RECEIVED : OTHER), content(earlier));
        assertEquals(text(RECEIVED), content(row));
        assertNotNull(row.getMetaJson());
        assertEquals(0, unfinishedFetches());
        transferStatus = "DELIVERED";
        assertEquals(row.getId(), fetch(true).getId());
        assertEquals(2, downloads.get());
    }
}
