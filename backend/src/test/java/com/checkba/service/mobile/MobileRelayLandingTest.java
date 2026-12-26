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
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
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

    @TempDir Path temp;
    @Autowired ProjectFileRepository files;
    @Autowired PlatformTransactionManager transactions;

    private HttpServer server;
    private ExecutorService serverThreads;
    private MobileRelayClientService relay;
    private ProjectStorageResolver resolver;
    private long projectId;
    private volatile String inbox = "[]";
    private volatile String commands = "[]";
    private final AtomicInteger downloads = new AtomicInteger();
    private final List<String> acked = new CopyOnWriteArrayList<>();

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
                mock(com.checkba.service.quota.StageQuotaService.class),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.evidence.EvidenceLinkService.class));
        ReflectionTestUtils.invokeMethod(target, "setStorageResolverForTest", resolver);
        // 与应用里一样按方法上的 @Transactional 开事务
        ProxyFactory proxy = new ProxyFactory(target);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new TransactionInterceptor(transactions, new AnnotationTransactionAttributeSource()));

        AccountService account = mock(AccountService.class);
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
                (ProjectFileService) proxy.getProxy(), factory, mock(ProjectAiMessageService.class), mock(DesktopRefHandler.class));
    }

    private void answer(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        ex.getRequestBody().readAllBytes();
        byte[] body;
        if (path.endsWith("/content")) {
            downloads.incrementAndGet();
            ex.getResponseHeaders().add("Content-Type", "application/octet-stream");
            body = RECEIVED;
        } else {
            if (path.endsWith("/ack")) acked.add(path);
            String json = switch (path) {
                case "/api/auth/awdk-login" -> "{\"code\":0,\"data\":{\"token\":\"awdt_test\",\"userId\":3,\"username\":\"awd_x\"}}";
                case "/api/mobile/inbox" -> inbox;
                case "/api/mobile/transfer/commands" -> "{\"code\":0,\"commands\":" + commands + ",\"hot\":false}";
                case "/api/mobile/conversations" -> "[]";
                default -> "{\"code\":0}";
            };
            body = json.getBytes(StandardCharsets.UTF_8);
        }
        ex.sendResponseHeaders(200, body.length);
        ex.getResponseBody().write(body);
        ex.close();
    }

    private void offerCapture() {
        inbox = "[{\"id\":21,\"projectKey\":\"" + projectId + "\",\"clientMediaId\":\"" + MEDIA_ID + "\","
                + "\"fileName\":\"现场.jpg\",\"mediaType\":\"image\",\"fileSize\":" + RECEIVED.length + ","
                + "\"capturedAt\":\"2026-10-10T10:00:00\"}]";
    }

    private void offerTransfer() {
        commands = "[{\"id\":3,\"kind\":\"PUSH\",\"projectKey\":\"" + projectId + "\",\"fileName\":\"报告.docx\",\"fileSize\":"
                + RECEIVED.length + "}]";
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
}
