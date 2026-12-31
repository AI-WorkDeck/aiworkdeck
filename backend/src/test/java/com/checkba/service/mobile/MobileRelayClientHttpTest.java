// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.account.AccountService;
import com.checkba.storage.StorageException;
import com.checkba.storage.StorageService;
import com.checkba.storage.StorageServiceFactory;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ByteArrayResource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CompletableFuture;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 桌面侧客户端对着**真 HTTP 桩**跑完整编排（不 mock 传输层）：
 * - 首次出站自动用 awdk_ 桥接换 awdt_ 并持久化；
 * - 目录推送带 deviceId 与项目清单；同清单第二轮不重复出站；
 * - 取件：下载内容 → 建「现场影像/日期」两级目录 → createFile + 写字节 → ACK；
 * - 同名已落盘（上轮 ACK 丢失）时不重复建文件，直接补 ACK；
 * - 项目不存在时留置（不 ACK，交给云端 TTL）。
 */
class MobileRelayClientHttpTest {

    private static final String MEDIA_ID = "0a1b2c3d-1111-4222-8333-444455556666";

    private HttpServer server;
    private String baseUrl;

    private AccountService accountService;
    private LocalIdentityService localIdentityService;
    private ProjectRepository projectRepository;
    private ProjectFileService projectFileService;
    private StorageServiceFactory storageServiceFactory;
    private StorageService storageService;
    private com.checkba.service.ProjectAiMessageService projectAiMessageService;
    private DesktopRefHandler desktopRefHandler;

    @TempDir
    Path stateDir;

    private final List<String> bridgeBodies = new CopyOnWriteArrayList<>();
    private final List<String> dirBodies = new CopyOnWriteArrayList<>();
    private final List<String> acked = new CopyOnWriteArrayList<>();
    private volatile String inboxJson = "[]";
    /** >0 时，接下来这么多次收件箱列表请求直接断连（patrol 20261202-2250：每隔一轮 SSLHandshakeException）。 */
    private final AtomicInteger dropInboxConnections = new AtomicInteger();
    private volatile String ackResponse = "{\"code\":0}";
    // 为 true 时 /content 只发 10 字节就卡住（Content-Length 声称 1000），直到 stallRelease 放行
    private volatile boolean stallContent;
    private final CountDownLatch stallRelease = new CountDownLatch(1);
    // 目录推送响应体：默认与旧行为一致（普通成功，无截断），尽调 P3#5 的截断告警用例改它。
    private volatile String projectsResponseBody = "{\"code\":0}";

    // 假文件树：parentId+name → ProjectFile
    private final List<ProjectFile> tree = new ArrayList<>();
    private final AtomicLong fileSeq = new AtomicLong(100);
    private final List<String> savedStorageKeys = new ArrayList<>();
    private final List<byte[]> savedBytes = new ArrayList<>();
    // save/createFile 的相对调用顺序：验证 PUSH「字节先落盘后 createFile」的顺序红线
    private final List<String> callOrder = new CopyOnWriteArrayList<>();

    // ==================== 传输命令（dev-board#251 B 侧）测试夹具 ====================
    private volatile String transferCommandsJson = "{\"code\":0,\"commands\":[],\"hot\":false}";
    private volatile int transferCommandsStatus = 200;
    private final AtomicInteger transferCommandsRequests = new AtomicInteger();
    private final List<String> transferFilesBodies = new CopyOnWriteArrayList<>();
    private final List<byte[]> transferUploadBodies = new CopyOnWriteArrayList<>();
    private final List<String> transferFailBodies = new CopyOnWriteArrayList<>();
    private final List<String> transferAcked = new CopyOnWriteArrayList<>();
    private volatile String pushContentType = "application/octet-stream";
    private volatile String pushContentBody = "PUSH-BYTES";

    // ==================== 插件对话镜像（dev-board#298）测试夹具 ====================
    private volatile String convSyncJson = "[]";
    private volatile int convSyncStatus = 200;
    private final AtomicInteger convSyncRequests = new AtomicInteger();
    private final List<String> convAckBodies = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/auth/awdk-login", ex -> {
            bridgeBodies.add(readBody(ex.getRequestBody()));
            respond(ex, 200, "{\"code\":0,\"data\":{\"token\":\"awdt_test_token\",\"userId\":3,\"username\":\"awd_x\"}}");
        });
        server.createContext("/api/mobile/projects", ex -> {
            dirBodies.add(readBody(ex.getRequestBody()));
            respond(ex, 200, projectsResponseBody);
        });
        server.createContext("/api/mobile/inbox", ex -> {
            String path = ex.getRequestURI().getPath();
            if (path.endsWith("/content") && stallContent) {
                ex.getResponseHeaders().add("Content-Type", "application/octet-stream");
                ex.sendResponseHeaders(200, 1000);
                OutputStream os = ex.getResponseBody();
                os.write(new byte[10]);
                os.flush();
                try { stallRelease.await(10, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                ex.close();
            } else if (path.endsWith("/content")) {
                ex.getResponseHeaders().add("Content-Type", "application/octet-stream");
                respond(ex, 200, "JPEG-BYTES");
            } else if (path.endsWith("/ack")) {
                acked.add(path);
                respond(ex, 200, ackResponse);
            } else if (dropInboxConnections.getAndDecrement() > 0) {
                // 代理/服务器已关掉的复用连接：不回任何字节就断开（客户端读到 EOF / 握手被终止）
                ex.close();
            } else {
                respond(ex, 200, inboxJson);
            }
        });
        server.createContext("/api/mobile/transfer", ex -> {
            String path = ex.getRequestURI().getPath();
            if (path.equals("/api/mobile/transfer/commands")) {
                transferCommandsRequests.incrementAndGet();
                if (transferCommandsStatus != 200) {
                    respond(ex, transferCommandsStatus, "not found");
                } else {
                    respond(ex, 200, transferCommandsJson);
                }
            } else if (path.endsWith("/files")) {
                transferFilesBodies.add(readBody(ex.getRequestBody()));
                respond(ex, 200, "{\"code\":0}");
            } else if (path.endsWith("/upload")) {
                transferUploadBodies.add(ex.getRequestBody().readAllBytes());
                respond(ex, 200, "{\"code\":0}");
            } else if (path.endsWith("/content")) {
                ex.getResponseHeaders().add("Content-Type", pushContentType);
                respond(ex, 200, pushContentBody);
            } else if (path.endsWith("/ack")) {
                transferAcked.add(path);
                respond(ex, 200, "{\"code\":0}");
            } else if (path.endsWith("/fail")) {
                transferFailBodies.add(readBody(ex.getRequestBody()));
                respond(ex, 200, "{\"code\":0}");
            } else {
                respond(ex, 404, "not found");
            }
        });
        server.createContext("/api/mobile/conversations", ex -> {
            String path = ex.getRequestURI().getPath();
            if (path.endsWith("/ack")) {
                convAckBodies.add(readBody(ex.getRequestBody()));
                respond(ex, 200, "{\"code\":0,\"deleted\":1}");
            } else {
                convSyncRequests.incrementAndGet();
                if (convSyncStatus != 200) {
                    respond(ex, convSyncStatus, "not found");
                } else {
                    respond(ex, 200, convSyncJson);
                }
            }
        });
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        }));
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        accountService = mock(AccountService.class);
        when(accountService.connectionSnapshot()).thenAnswer(i -> new AccountService.ConnectionSnapshot(
                "https://www.aiworkdeck.com", accountService.currentKeyOrNull(), accountService.accountFingerprintOrNull(), accountService.connectionVersion()));
        when(accountService.isCurrentConnection(any())).thenAnswer(i -> {
            AccountService.ConnectionSnapshot snapshot = i.getArgument(0);
            return java.util.Objects.equals(snapshot.key(), accountService.currentKeyOrNull())
                    && java.util.Objects.equals(snapshot.fingerprint(), accountService.accountFingerprintOrNull());
        });
        when(accountService.currentKeyOrNull()).thenReturn("awdk_test_key");
        when(accountService.accountFingerprintOrNull()).thenReturn("fp-1234");

        localIdentityService = mock(LocalIdentityService.class);
        when(localIdentityService.localUserId()).thenReturn(7L);

        projectRepository = mock(ProjectRepository.class);
        Project p42 = new Project();
        p42.setId(42L);
        p42.setName("金冠纾困");
        p42.setUserId(7L);
        p42.setProjectType("BLANK");p42.setUid("a6651eca-1111-4222-8333-444455556666");
        when(projectRepository.findByUserIdOrderByCreatedAtDesc(7L)).thenReturn(List.of(p42));
        when(projectRepository.findById(42L)).thenReturn(Optional.of(p42));
        when(projectRepository.findById(999L)).thenReturn(Optional.empty());

        projectFileService = mock(ProjectFileService.class);
        when(projectFileService.getFilesByParent(anyLong(), any()))
                .thenAnswer(inv -> {
                    Long parent = inv.getArgument(1);
                    List<ProjectFile> out = new ArrayList<>();
                    for (ProjectFile f : tree) {
                        if (parent == null ? f.getParentId() == null : parent.equals(f.getParentId())) out.add(f);
                    }
                    return out;
                });
        when(projectFileService.getFileTree(anyLong())).thenAnswer(inv -> new ArrayList<>(tree));
        when(projectFileService.getFile(anyLong())).thenAnswer(inv -> {
            Long fileId = inv.getArgument(0);
            return tree.stream().filter(f -> fileId.equals(f.getId())).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("文件不存在: " + fileId));
        });
        when(projectFileService.createFolder(anyLong(), any(), anyString(), anyLong()))
                .thenAnswer(inv -> addNode(inv.getArgument(1), inv.getArgument(2), true));
        when(projectFileService.createFolderQuietly(anyLong(), any(), anyString(), anyLong()))
                .thenAnswer(inv -> addNode(inv.getArgument(1), inv.getArgument(2), true));
        when(projectFileService.createFile(anyLong(), any(), anyString(), anyString(), anyLong(), any(), any(), anyLong()))
                .thenAnswer(inv -> {
                    callOrder.add("createFile:" + inv.getArgument(2));
                    ProjectFile f = addNode(inv.getArgument(1), inv.getArgument(2), false);
                    // 第 4 个入参就是落库的 fileType，假树必须原样记下来：前端整条
                    // 「能不能打开」的判定读的就是它（dev-board#417）
                    f.setFileType(inv.getArgument(3));
                    f.setFilePath("projects/42/" + f.getName());
                    return f;
                });

        // 影像与投送的落盘：位置都空着，登记时把路径与编号原样记下
        when(projectFileService.filesIncludingRecycled(anyLong())).thenAnswer(inv ->
                tree.stream().filter(f -> !Boolean.TRUE.equals(f.getIsFolder())).toList());
        when(projectFileService.availablePlace(anyLong(), any(), anyString())).thenAnswer(inv -> {
            StringBuilder path = new StringBuilder(inv.getArgument(2, String.class));
            for (Long id = inv.getArgument(1); id != null; ) {
                ProjectFile folder = projectFileService.getFile(id);
                path.insert(0, folder.getName() + "/");
                id = folder.getParentId();
            }
            return new ProjectFileService.NewFilePlace(inv.getArgument(2), "projects/42/" + path);
        });
        when(projectFileService.registerFile(anyLong(), any(), anyString(), anyString(), anyLong(), anyString(), any(), anyLong()))
                .thenAnswer(inv -> {
                    callOrder.add("registerFile:" + inv.getArgument(2));
                    ProjectFile f = addNode(inv.getArgument(1), inv.getArgument(2), false);
                    f.setFileType(inv.getArgument(3));
                    f.setFilePath(inv.getArgument(5));
                    f.setMetaJson(inv.getArgument(6));
                    return f;
                });

        storageService = mock(StorageService.class);
        when(storageService.exists(anyString())).thenReturn(true);
        when(storageService.save(anyString(), any(InputStream.class))).thenAnswer(inv -> {
            callOrder.add("save:" + inv.getArgument(0));
            savedStorageKeys.add(inv.getArgument(0));
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            inv.getArgument(1, InputStream.class).transferTo(buf);
            savedBytes.add(buf.toByteArray());
            return inv.getArgument(0);
        });
        doAnswer(inv -> {
            callOrder.add("move:" + inv.getArgument(0) + "->" + inv.getArgument(1));
            return null;
        }).when(storageService).move(anyString(), anyString());
        doAnswer(inv -> {
            callOrder.add("moveNew:" + inv.getArgument(0) + "->" + inv.getArgument(1));
            return null;
        }).when(storageService).moveNew(anyString(), anyString());
        when(projectFileService.registerMirroredFile(anyLong(), any(), anyString(), anyString(), anyLong(), any(), anyLong()))
                .thenAnswer(inv -> {
                    callOrder.add("registerMirroredFile:" + inv.getArgument(2));
                    ProjectFile f = addNode(inv.getArgument(1), inv.getArgument(2), false);
                    f.setFileType(inv.getArgument(3));
                    f.setFilePath(inv.getArgument(5));
                    return f;
                });
        storageServiceFactory = mock(StorageServiceFactory.class);
        when(storageServiceFactory.getStorageService()).thenReturn(storageService);
        projectAiMessageService = mock(com.checkba.service.ProjectAiMessageService.class);
        desktopRefHandler = mock(DesktopRefHandler.class);
    }

    /** 本类建的每个服务都在收尾关停后台循环（dev-board#2107），否则热轮询会活过本测试打到别人的端口。 */
    private final List<MobileRelayClientService> created = new ArrayList<>();

    @AfterEach
    void tearDown() {
        created.forEach(MobileRelayClientService::shutdown);
        server.stop(0);
        // 热窗口测试会调低这两个包可见常量，不重置会污染后面的测试（真等 120 秒才退出循环）
        MobileRelayClientService.TRANSFER_HOT_WINDOW_MS = 120_000L;
        MobileRelayClientService.TRANSFER_HOT_POLL_INTERVAL_MS = 5_000L;
    }

    private ProjectFile addNode(Long parentId, String name, boolean folder) {
        ProjectFile f = new ProjectFile();
        f.setId(fileSeq.getAndIncrement());
        f.setProjectId(42L);
        f.setParentId(parentId);
        f.setName(name);
        f.setIsFolder(folder);
        tree.add(f);
        return f;
    }

    private MobileRelayClientService service() {
        MobileRelayClientService service = track(new MobileRelayClientService(true, true, baseUrl,
                "https://www.aiworkdeck.com", stateDir.toString(),
                accountService, localIdentityService, projectRepository,
                projectFileService, storageServiceFactory, projectAiMessageService, desktopRefHandler));
        var localProjects = mock(com.checkba.service.LocalProjectService.class);
        when(localProjects.withReconciliationLock(anyLong(), any())).thenAnswer(inv ->
                ((java.util.function.Supplier<?>) inv.getArgument(1)).get());
        org.springframework.test.util.ReflectionTestUtils.setField(service, "localProjects", localProjects);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "documentMirror", new DocumentMirrorWriter(
                storageServiceFactory, new com.checkba.version.WorkSessionService(
                        mock(com.checkba.version.ProjectRepoService.class), null, null, null, null, null)));
        return service;
    }

    private MobileRelayClientService track(MobileRelayClientService service) {
        created.add(service);
        return service;
    }

    private static String readBody(InputStream in) throws java.io.IOException {
        return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange ex, int status, String body) throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
        ex.close();
    }

    @Test void relayDestinationFollowsCurrentAccountSiteAndRejectsLookalikeHost() {
        var client = track(new MobileRelayClientService(true, true, "", "https://www.aiworkdeck.com",
                stateDir.toString(), accountService, localIdentityService, projectRepository,
                projectFileService, storageServiceFactory, projectAiMessageService, desktopRefHandler));
        assertEquals("https://addin.aiworkdeck.com", org.springframework.test.util.ReflectionTestUtils.invokeMethod(client, "relayBaseUrl", "https://www.aiworkdeck.com"));
        assertEquals("https://addin.workdeck.ai", org.springframework.test.util.ReflectionTestUtils.invokeMethod(client, "relayBaseUrl", "https://workdeck.ai"));
        assertEquals("https://addin.aiworkdeck.com", org.springframework.test.util.ReflectionTestUtils.invokeMethod(client, "relayBaseUrl", "https://workdeck.ai.evil.test"));
    }

    @Test
    void archiveMoveWorkerUsesFrozenSessionAndReportsActualFileProof() throws Exception {
        MobileRelayClientService svc=service();
        MobileCaptureMoveFiles helper=mock(MobileCaptureMoveFiles.class);
        org.springframework.test.util.ReflectionTestUtils.setField(svc,"captureMoveFiles",helper);
        String request=java.util.UUID.randomUUID().toString(),commandId=java.util.UUID.randomUUID().toString(),fileUid=java.util.UUID.randomUUID().toString();
        var command=new MobileMediaMoveService.Command(request,commandId,System.currentTimeMillis()+300000,"REMOVE_SOURCE",svc.deviceId(),"42",MEDIA_ID,"a".repeat(64),3,"exact/path.jpg",8L,fileUid);
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper();List<String> proofs=new CopyOnWriteArrayList<>();List<String> tokens=new CopyOnWriteArrayList<>();
        server.createContext("/api/mobile/media/moves",ex->{
            tokens.add(ex.getRequestHeaders().getFirst("X-Session-Id"));
            if(ex.getRequestURI().getPath().endsWith("/commands")) respond(ex,200,mapper.writeValueAsString(Map.of("code",0,"commands",List.of(command))));
            else {proofs.add(readBody(ex.getRequestBody()));respond(ex,200,"{\"code\":0}");}
        });
        when(helper.execute(anyString(),eq(7L),any(),any())).thenAnswer(i->{i.getArgument(3,Runnable.class).run();return new MobileCaptureMoveFiles.Verified(8L,fileUid,"a".repeat(64));});
        svc.pollInbox(); // Empty inbox must not starve move commands.
        assertEquals(1,proofs.size());var proof=mapper.readTree(proofs.get(0));
        assertEquals(commandId,proof.path("commandId").asText());assertEquals(fileUid,proof.path("fileUid").asText());assertTrue(proof.path("success").asBoolean());
        assertEquals(List.of("awdt_test_token","awdt_test_token"),tokens);
    }

    @Test
    void archiveMoveWorkerNeverDeletesOrAcknowledgesAfterAccountSwitch() throws Exception {
        MobileRelayClientService svc=service();MobileCaptureMoveFiles helper=mock(MobileCaptureMoveFiles.class);
        org.springframework.test.util.ReflectionTestUtils.setField(svc,"captureMoveFiles",helper);
        var command=new MobileMediaMoveService.Command(java.util.UUID.randomUUID().toString(),java.util.UUID.randomUUID().toString(),System.currentTimeMillis()+300000,
                "REMOVE_SOURCE",svc.deviceId(),"42",MEDIA_ID,"a".repeat(64),3,"exact/path.jpg",null,null);
        var mapper=new com.fasterxml.jackson.databind.ObjectMapper();AtomicInteger proofs=new AtomicInteger();
        server.createContext("/api/mobile/media/moves",ex->{
            if(ex.getRequestURI().getPath().endsWith("/commands")) {
                when(accountService.accountFingerprintOrNull()).thenReturn("another-account");
                respond(ex,200,mapper.writeValueAsString(Map.of("code",0,"commands",List.of(command))));
            } else {proofs.incrementAndGet();respond(ex,200,"{\"code\":0}");}
        });
        svc.pollMediaMoves();verifyNoInteractions(helper);assertEquals(0,proofs.get());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"cloud", "backup"})
    void catalogImportDownloadsOriginalBeforeMetadataAndNeverAcknowledgesCloudCopies(String source) throws Exception {
        String uid = "11111111-1111-4111-8111-111111111111";
        String fileUid = "22222222-2222-4222-8222-222222222222";
        server.createContext("/api/mobile/catalog/" + uid + "/files", exchange -> {
            if (exchange.getRequestURI().getPath().endsWith("/content")) {
                exchange.getResponseHeaders().add("Content-Type", "application/octet-stream");
                respond(exchange, 200, "ORIGINAL");
            } else respond(exchange, 200, "{\"files\":[{\"uid\":\"" + fileUid + "\",\"source\":\"" + source + "\",\"name\":\"a.docx\",\"size\":8}]}");
        });
        server.createContext("/api/mobile/preview/catalog/" + uid + "/files/" + fileUid + "/content", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/octet-stream");
            respond(exchange, 200, "ORIGINAL");
        });
        when(storageService.load(anyString())).thenAnswer(inv -> new ByteArrayResource(savedBytes.get(savedBytes.size()-1)));
        MobileRelayClientService svc = service();
        ProjectCatalogService identities = mock(ProjectCatalogService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(svc, "projectCatalog", identities);
        var result = svc.importCatalogFile(42L, uid, fileUid, null, svc.catalogAccountScope());
        verify(identities).preserveImportedFileUid(any(ProjectFile.class), eq(fileUid));
        assertNotNull(result.get("fileId")); assertArrayEquals("ORIGINAL".getBytes(StandardCharsets.UTF_8), savedBytes.get(0));
        assertTrue(callOrder.get(0).startsWith("save:")); assertTrue(callOrder.get(1).startsWith("moveNew:"));
        assertTrue(callOrder.get(2).startsWith("registerFile:")); assertTrue(transferAcked.isEmpty());
        svc.importCatalogFile(42L, uid, fileUid, null, svc.catalogAccountScope());
        assertEquals(1, savedBytes.size(), "Retry reuses the successful local copy");
    }

    @Test
    void catalogImportRejectsTruncatedBytesWithoutCreatingMetadataOrAck() throws Exception {
        server.createContext("/api/mobile/transfer/900", exchange -> {
            if (exchange.getRequestURI().getPath().endsWith("/content")) {
                exchange.getResponseHeaders().add("Content-Type", "application/octet-stream"); respond(exchange,200,"short");
            } else respond(exchange,200,"{\"code\":0,\"transfer\":{\"status\":\"STAGED\",\"fileName\":\"a.docx\",\"fileSize\":100}}");
        });
        when(storageService.load(anyString())).thenAnswer(inv -> new ByteArrayResource(savedBytes.get(savedBytes.size()-1)));
        MobileRelayClientService svc = service();
        assertThrows(IllegalStateException.class, () -> svc.importCatalogFile(42L,"","",900L,svc.catalogAccountScope()));
        verify(projectFileService,never()).registerFile(anyLong(),any(),anyString(),anyString(),anyLong(),any(),any(),anyLong());
        assertTrue(transferAcked.isEmpty()); verify(storageService).delete(contains(".catalog-"));
    }

    @Test
    void accountSwitchDuringDownloadCannotLandFileOrAckUsingAnotherAccount() throws Exception {
        List<String> tokens = new CopyOnWriteArrayList<>();
        server.createContext("/api/mobile/transfer/901", exchange -> {
            tokens.add(exchange.getRequestHeaders().getFirst("X-Session-Id"));
            if (exchange.getRequestURI().getPath().endsWith("/content")) {
                when(accountService.accountFingerprintOrNull()).thenReturn("switched-account");
                exchange.getResponseHeaders().add("Content-Type", "application/octet-stream"); respond(exchange,200,"ORIGINAL");
            } else if(exchange.getRequestURI().getPath().endsWith("/ack")) {
                transferAcked.add("wrong-ack");respond(exchange,200,"{\"code\":0}");
            } else respond(exchange,200,"{\"code\":0,\"transfer\":{\"status\":\"STAGED\",\"fileName\":\"a.docx\",\"fileSize\":8}}");
        });
        when(storageService.load(anyString())).thenAnswer(inv -> new ByteArrayResource(savedBytes.get(savedBytes.size()-1)));
        MobileRelayClientService svc=service();String scope=svc.catalogAccountScope();
        assertThrows(IllegalStateException.class,()->svc.importCatalogFile(42L,"","",901L,scope));
        assertEquals(List.of("awdt_test_token","awdt_test_token"),tokens);
        verify(projectFileService,never()).registerFile(anyLong(),any(),anyString(),anyString(),anyLong(),any(),any(),anyLong());
        assertTrue(transferAcked.isEmpty());assertEquals(1,bridgeBodies.size(),"No new-account rebind during download");
        verify(storageService).delete(contains(".catalog-"));
    }

    @Test
    void relayOutageIsNotReportedAsSignedOut() {
        // Q20 (firstday-1125): signed in, relay unreachable → the catalogue said 「请先连接账户」
        server.removeContext("/api/auth/awdk-login");
        server.createContext("/api/auth/awdk-login", ex -> respond(ex, 503, "{\"code\":503}"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> service().catalog());
        assertFalse(e.getMessage().contains("请先连接账户") || e.getMessage().contains("Connect your account first"), e.getMessage());
        assertTrue(e.getMessage().contains("云端") || e.getMessage().contains("cloud service"), e.getMessage());
    }

    @Test
    void accountSwitchWhileCatalogueLoadsCannotRelabelOldRowsWithNewScope() {
        server.createContext("/api/mobile/catalog",exchange->{
            when(accountService.accountFingerprintOrNull()).thenReturn("switched-account");
            respond(exchange,200,"[{\"projectUid\":\"old-account\",\"name\":\"A\",\"locations\":[]}]");
        });
        assertThrows(IllegalArgumentException.class,()->service().catalog());
        assertEquals(1,bridgeBodies.size());
    }

    @Test
    void catalogAccountScopeRejectsOldRendererAfterAccountSwitch() {
        MobileRelayClientService svc=service(); String scope=svc.catalogAccountScope();
        svc.requireCatalogAccountScope(scope);
        when(accountService.accountFingerprintOrNull()).thenReturn("another-account");
        assertThrows(IllegalArgumentException.class,()->svc.requireCatalogAccountScope(scope));
        assertThrows(IllegalArgumentException.class,()->svc.requireCatalogAccountScope(""));
        assertTrue(bridgeBodies.isEmpty(),"No out-of-account transfer may be sent");
    }

    @Test
    @DisplayName("目录推送：首次出站先桥接，请求带 deviceId 与项目清单；同清单第二轮不重复出站")
    void pushDirectoryBridgesAndDedupes() {
        MobileRelayClientService svc = service();
        svc.pushDirectory();

        assertEquals(1, bridgeBodies.size(), "应自动桥接一次");
        assertTrue(bridgeBodies.get(0).contains("awdk_test_key"));
        assertEquals(1, dirBodies.size());
        assertTrue(dirBodies.get(0).contains("\"key\":\"42\""));
        assertTrue(dirBodies.get(0).contains("金冠纾困"));
        assertTrue(dirBodies.get(0).contains("\"projectType\":\"BLANK\""));
        assertTrue(dirBodies.get(0).contains("\"owned\":true"));
        assertTrue(dirBodies.get(0).contains("a6651eca-1111-4222-8333-444455556666"));
        assertTrue(dirBodies.get(0).contains(svc.deviceId()));

        svc.pushDirectory();
        assertEquals(1, dirBodies.size(), "清单没变不该重复出站");
        assertEquals(1, bridgeBodies.size(), "令牌已持久化，不该重复桥接");
    }

    /** The cloud stored the new name and only its answer was lost; the old name coming back must still be sent. */
    @Test
    void aDirectoryWhoseAnswerWasLostIsSentAgainEvenWhenItIsBackToTheLastConfirmedOne() {
        Project project = projectRepository.findByUserIdOrderByCreatedAtDesc(7L).get(0);
        String name = project.getName();
        var status = new java.util.concurrent.atomic.AtomicInteger(200);
        server.removeContext("/api/mobile/projects");
        server.createContext("/api/mobile/projects", ex -> {
            dirBodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = (status.get() == 200 ? "{\"code\":0,\"count\":1,\"totalCount\":1,\"truncated\":false}" : "<html>502</html>")
                    .getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status.get(), out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        MobileRelayClientService svc = service();
        svc.pushDirectory();
        project.setName("Renamed fixture");
        status.set(502);
        svc.pushDirectory();
        project.setName(name);
        status.set(200);
        svc.pushDirectory();
        assertEquals(3, dirBodies.size());
        assertTrue(dirBodies.get(2).contains(name));
        assertTrue(dirBodies.get(2).contains("\"sourceUpdatedAt\""));
        svc.pushDirectory();
        assertEquals(3, dirBodies.size(), "Confirmed and unchanged: not sent again");
    }

    /** Refused as older than what the cloud has: sent again at once with a later time, and not taken for stored until it is. */
    @Test
    void aDirectoryRefusedAsOlderIsSentAgainAndNotTakenForStored() {
        long newest = java.time.Instant.now().plusSeconds(240).toEpochMilli();
        var refuse = new java.util.concurrent.atomic.AtomicInteger(3);
        server.removeContext("/api/mobile/projects");
        server.createContext("/api/mobile/projects", ex -> {
            dirBodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(ex, 200, refuse.getAndDecrement() > 0
                    ? "{\"code\":1,\"reason\":\"OLDER_SOURCE\",\"newestSourceAt\":" + newest + ",\"message\":\"older\"}"
                    : "{\"code\":0,\"count\":1,\"totalCount\":1,\"truncated\":false}");
        });
        MobileRelayClientService svc = service();
        svc.pushDirectory();
        assertEquals(2, dirBodies.size(), "Once more in the same round, not endlessly");
        assertTrue(dirBodies.get(1).contains("\"sourceUpdatedAt\":\"" + java.time.Instant.ofEpochMilli(newest + 1) + "\""));
        svc.pushDirectory();
        assertEquals(4, dirBodies.size(), "Refused twice: still not stored, so the next round sends it");
        svc.pushDirectory();
        assertEquals(4, dirBodies.size(), "Stored and unchanged");
    }

    @Test
    @DisplayName("助理自有工作区不进手机目录：与正式项目并存时只推正式项目，只有它时一条都不发")
    void pushDirectoryLeavesOutAssistantWorkspaces() {
        Project home = new Project();
        home.setId(77L); home.setName("助理工作区"); home.setProjectType(Project.ASSISTANT); home.setUserId(7L);
        List<Project> existing = projectRepository.findByUserIdOrderByCreatedAtDesc(7L);
        when(projectRepository.findByUserIdOrderByCreatedAtDesc(7L)).thenReturn(List.of(home));
        service().pushDirectory();
        assertTrue(dirBodies.isEmpty());

        List<Project> both = new java.util.ArrayList<>(existing);
        both.add(home);
        when(projectRepository.findByUserIdOrderByCreatedAtDesc(7L)).thenReturn(both);
        service().pushDirectory();
        assertEquals(1, dirBodies.size());
        assertTrue(dirBodies.get(0).contains("\"key\":\"42\""));
        assertFalse(dirBodies.get(0).contains("\"key\":\"77\""));
        assertFalse(dirBodies.get(0).contains("ASSISTANT"));
    }

    /**
     * 尽调模块 P3 稳定性余项 #5（dev-board#100）：服务端目录条数超上限时不再整批拒绝，
     * 改成截断 + 在响应体里带 truncated/count 字段。桌面端必须把这件事吼出来（WARN 级
     * 日志、点名总数/已同步数），不能让"HTTP 200 = 全部同步成功"的默认假设吞掉「其实
     * 只同步了一部分」——旧代码整批拒绝时至少会在 log.warn 里带上 status/body，本条要
     * 核验新的"部分成功"响应形态下告警同样不会被静默吃掉。
     */
    @Test
    @DisplayName("目录推送被服务端截断：必须 WARN 级明确告警总数与已同步数，不能当普通成功悄悄放过")
    void pushDirectoryTruncationIsLoudlyWarned() {
        projectsResponseBody = "{\"code\":0,\"count\":1000,\"totalCount\":1005,\"truncated\":true}";
        MobileRelayClientService svc = service();

        ch.qos.logback.classic.Logger logbackLogger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(MobileRelayClientService.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logbackLogger.addAppender(appender);
        try {
            svc.pushDirectory();
        } finally {
            logbackLogger.detachAppender(appender);
        }

        assertEquals(1, dirBodies.size(), "推送本身仍要正常发出去（截断是服务端的事，不是客户端拒绝推送）");
        boolean warnedWithNumbers = appender.list.stream().anyMatch(e ->
                e.getLevel() == ch.qos.logback.classic.Level.WARN
                        && e.getFormattedMessage().contains("1005")
                        && e.getFormattedMessage().contains("1000"));
        assertTrue(warnedWithNumbers, "截断必须有一条 WARN 日志点名总数(1005)与已同步数(1000)，实际日志：" +
                appender.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                        .collect(java.util.stream.Collectors.joining(" | ")));
    }

    /**
     * 空清单防顶掉（线上实测）：本机常态跑着 e2e/dev/优化者多个后端实例，凡是不改
     * user.home 的实例都共享同一份 ~/.aiworkdeck/mobile-relay.json 的 relay 身份——
     * 测试实例本地库是空的，一次空清单推送就把真桌面端在云端的目录整批顶成 0 行。
     * 本地项目列表为空时干脆不出站（服务端另有同语义守卫，双保险）。
     */
    @Test
    @DisplayName("本地项目列表为空：跳过目录推送，一条出站都不发")
    void pushDirectorySkipsWhenLocalProjectListEmpty() {
        when(projectRepository.findByUserIdOrderByCreatedAtDesc(7L)).thenReturn(List.of());
        service().pushDirectory();

        assertTrue(dirBodies.isEmpty(), "空清单不该出站——那会顶掉真桌面端的云端目录");
        assertTrue(bridgeBodies.isEmpty(), "没有出站需求就不该触发桥接");
    }

    /**
     * dev-board#2189: deleting the last project left it in the account catalogue, because an empty list is never
     * pushed. The deleted key is removed by a targeted DELETE before the push; a failure keeps the marker.
     */
    @Test
    void deletedLastProjectLeavesTheCloudDirectoryAndAFailedRemovalIsRetried(@TempDir Path dataRoot) throws Exception {
        when(projectRepository.findByUserIdOrderByCreatedAtDesc(7L)).thenReturn(List.of());
        when(projectRepository.existsById(5L)).thenReturn(false);
        when(projectRepository.existsById(42L)).thenReturn(true);
        var resolver = mock(com.checkba.storage.ProjectStorageResolver.class);
        when(resolver.globalRoot()).thenReturn(dataRoot);
        var markers = new MobileDirectoryPurgeMarkers(resolver);
        markers.mark(5L); markers.mark(42L);
        List<String> calls = java.util.Collections.synchronizedList(new ArrayList<>());
        AtomicInteger status = new AtomicInteger(404);
        server.removeContext("/api/mobile/projects");
        server.createContext("/api/mobile/projects", ex -> {
            calls.add(ex.getRequestMethod() + " " + ex.getRequestURI().getQuery());
            if (status.get() == 200) respond(ex, 200, "{\"code\":0,\"backupsQueued\":2}");
            else respond(ex, status.get(), "{}");
        });
        var client = service();
        org.springframework.test.util.ReflectionTestUtils.setField(client, "directoryPurgeMarkers", markers);

        client.pushDirectory(); // older cloud without the endpoint
        assertEquals(1, calls.size(), calls.toString());
        assertTrue(calls.get(0).startsWith("DELETE deviceId=") && calls.get(0).endsWith("&projectKey=5"), calls.toString());
        assertEquals(List.of(5L, 42L), markers.pending(), "a failed removal is kept; a project that still exists (delete not committed) is not sent");

        status.set(200);
        client.pushDirectory();
        assertEquals(2, calls.size(), "only the DELETE; an empty list is still never pushed: " + calls);
        assertEquals(List.of(42L), markers.pending());
        client.pushDirectory();
        assertEquals(2, calls.size(), "nothing left to remove");
    }

    private void statusFixture(String key) {
        inboxJson = "[{\"id\":9,\"projectKey\":\"" + key + "\",\"clientMediaId\":\"" + MEDIA_ID + "\","
                + "\"fileName\":\"现场录音.m4a\",\"mediaType\":\"audio\",\"fileSize\":10,"
                + "\"capturedAt\":\"2026-10-10T10:00:00\"}]";
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> firstReceipt(MobileRelayClientService svc) {
        return ((List<Map<String, Object>>) svc.receiveStatus("42").get("items")).get(0);
    }

    @Test
    void stalledInboxBodyDownloadTimesOutAndReleasesThePollGuard() throws Exception {
        statusFixture("42");
        stallContent = true;
        var svc = service();
        svc.inboxBodyDeadline = java.time.Duration.ofMillis(500);
        when(storageService.save(anyString(), any(InputStream.class))).thenAnswer(inv -> {
            inv.getArgument(1, InputStream.class).readAllBytes();
            return inv.getArgument(0);
        });
        try {
            var run = CompletableFuture.runAsync(svc::pollInbox);
            assertDoesNotThrow(() -> run.get(8, TimeUnit.SECONDS), "卡住的下载必须在期限内放弃，不能永远占着 pollInbox");
        } finally { stallRelease.countDown(); }
        assertEquals(false, svc.receiveStatus("42").get("checking"));
        assertTrue(acked.isEmpty(), "字节没收全不能确认");
        verify(projectFileService, never()).createFile(anyLong(), any(), anyString(), anyString(), anyLong(),
                any(), any(), any());
    }

    @Test
    void receiveStatusTracksActualSavingAndBlocksDuplicatePoll() throws Exception {
        statusFixture("42");
        var svc = service();
        CountDownLatch saving = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(storageService.save(anyString(), any(InputStream.class))).thenAnswer(inv -> {
            saving.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            savedBytes.add(inv.getArgument(1, InputStream.class).readAllBytes());
            return inv.getArgument(0);
        });
        var run = CompletableFuture.runAsync(svc::pollInbox);
        try {
            assertTrue(saving.await(5, TimeUnit.SECONDS), "必须真的到达落盘步骤");
            assertEquals("receiving", firstReceipt(svc).get("phase"));
            assertEquals(true, svc.receiveStatus("42").get("checking"));
            assertTrue(acked.isEmpty(), "字节未落盘不能确认");
            svc.pollInbox();
            verify(storageService, times(1)).save(anyString(), any(InputStream.class));
        } finally { release.countDown(); }
        run.get(5, TimeUnit.SECONDS);
        assertEquals("saved", firstReceipt(svc).get("phase"));
        assertEquals("现场录音/2026-10-10/现场录音-0a1b2c3d.m4a", firstReceipt(svc).get("savedPath"));
        assertEquals("JPEG-BYTES", new String(savedBytes.get(0), StandardCharsets.UTF_8));
        assertEquals(1, acked.size());
        assertEquals(false, svc.receiveStatus("42").get("checking"));
        assertTrue((Long) svc.receiveStatus("42").get("lastCheckedAt") > 0);
    }

    @Test
    void receiveStatusFailureCanRecoverAndClearsOnAccountSwitch() throws Exception {
        statusFixture("42");
        var svc = service();
        when(storageService.save(anyString(), any(InputStream.class)))
                .thenThrow(new StorageException("disk full")).thenReturn("saved");
        svc.pollInbox();
        assertEquals("failed", firstReceipt(svc).get("phase"));
        assertEquals("save", firstReceipt(svc).get("message"));
        assertTrue(acked.isEmpty());
        svc.pollInbox();
        assertEquals("saved", firstReceipt(svc).get("phase"));
        assertEquals(1, acked.size());
        when(accountService.accountFingerprintOrNull()).thenReturn("different-account");
        assertEquals(List.of(), svc.receiveStatus("42").get("items"));
    }

    // dev-board#2517: grey 「连接中断」 only for an account that has actually received through the phone on this
    // device; a first-day user whose relay keeps failing must never see it.
    private static void pollTimes(MobileRelayClientService svc, int n) { for (int i = 0; i < n; i++) svc.pollInbox(); }

    @Test
    void neverUsedAccountGetsNoConnectionLostAfterFiveFailedChecks() {
        var svc = service();
        svc.pollInbox(); // empty inbox: the relay works, but nothing ever came from a phone
        dropInboxConnections.set(1000);
        pollTimes(svc, 6);
        assertEquals(false, svc.receiveStatus("42").get("connectionLost"));
    }

    @Test
    void usedAccountGetsConnectionLostAfterFiveFailedChecksAndItClearsOnTheFirstSuccess() {
        statusFixture("42");
        var svc = service();
        svc.pollInbox(); // something arrived from the phone
        inboxJson = "[]";
        dropInboxConnections.set(1000);
        pollTimes(svc, 4);
        assertEquals(false, svc.receiveStatus("42").get("connectionLost"), "four failed checks are not yet an outage");
        svc.pollInbox();
        assertEquals(true, svc.receiveStatus("42").get("connectionLost"));
        dropInboxConnections.set(0);
        svc.pollInbox();
        assertEquals(false, svc.receiveStatus("42").get("connectionLost"));
    }

    @Test
    void phoneUseSurvivesARestartAndBelongsToTheAccount() {
        statusFixture("42");
        service().pollInbox();
        inboxJson = "[]";
        dropInboxConnections.set(1000);
        var restarted = service();
        pollTimes(restarted, 5);
        assertEquals(true, restarted.receiveStatus("42").get("connectionLost"), "the record of phone use is kept on disk");
        when(accountService.accountFingerprintOrNull()).thenReturn("another-account");
        var other = service();
        pollTimes(other, 5);
        assertEquals(false, other.receiveStatus("42").get("connectionLost"), "another account on this device never used it");
    }

    @Test
    void documentMirrorsFromTheOfficeAddinDoNotCountAsPhoneUse() {
        inboxJson = "[{\"id\":11,\"projectKey\":\"42\",\"clientMediaId\":\"" + MEDIA_ID + "\","
                + "\"fileName\":\"合同.docx\",\"mediaType\":\"document\",\"fileSize\":10,"
                + "\"capturedAt\":\"2026-10-10T10:00:00\"}]";
        var svc = service();
        svc.pollInbox();
        inboxJson = "[]";
        dropInboxConnections.set(1000);
        pollTimes(svc, 5);
        assertEquals(false, svc.receiveStatus("42").get("connectionLost"), "a Word/WPS document mirror is not a phone");
    }

    @Test
    void signingInAgainToTheSameAccountKeepsThePhoneUseRecord() {
        when(accountService.currentAccountIdOrNull()).thenReturn("acct-1");
        statusFixture("42");
        service().pollInbox();
        inboxJson = "[]";
        // every sign-in issues a new key, so the key fingerprint changes; the website account id does not
        when(accountService.accountFingerprintOrNull()).thenReturn("fp-after-signing-in-again");
        dropInboxConnections.set(1000);
        var again = service();
        pollTimes(again, 5);
        assertEquals(true, again.receiveStatus("42").get("connectionLost"), "same account after a new sign-in");
        when(accountService.currentAccountIdOrNull()).thenReturn("acct-2");
        when(accountService.accountFingerprintOrNull()).thenReturn("fp-of-another-account");
        var other = service();
        pollTimes(other, 5);
        assertEquals(false, other.receiveStatus("42").get("connectionLost"), "a different account never used it");
    }

    @Test
    void phoneUseLinesAreSaltedPerDeviceAndStillMatchAfterARestart(@TempDir Path otherHome) throws Exception {
        when(accountService.currentAccountIdOrNull()).thenReturn("acct-1");
        statusFixture("42");
        service().pollInbox();
        track(new MobileRelayClientService(true, true, baseUrl, "https://www.aiworkdeck.com", otherHome.toString(),
                accountService, localIdentityService, projectRepository, projectFileService, storageServiceFactory,
                projectAiMessageService, desktopRefHandler)).pollInbox();
        List<String> here = Files.readAllLines(stateDir.resolve("mobile-receive-used"));
        List<String> there = Files.readAllLines(otherHome.resolve("mobile-receive-used"));
        assertEquals(1, here.size());
        assertEquals(1, there.size());
        assertNotEquals(here, there, "the same account must not give the same line on two devices");
        inboxJson = "[]";
        dropInboxConnections.set(1000);
        var restarted = service();
        pollTimes(restarted, 5);
        assertEquals(true, restarted.receiveStatus("42").get("connectionLost"), "same home after a restart still matches");
    }

    @Test
    void droppedConnectionOnInboxPollIsRetriedOnceInsteadOfFlashingNeedsAttention() {
        var svc = service();
        dropInboxConnections.set(1);
        svc.pollInbox();
        assertEquals("", svc.receiveStatus("42").get("error"), "one dropped connection must not turn the status bar red");
        assertNotEquals(0L, svc.receiveStatus("42").get("lastCheckedAt"));
        // a real outage (every attempt fails) is still reported
        dropInboxConnections.set(10);
        svc.pollInbox();
        assertEquals("connection", svc.receiveStatus("42").get("error"));
    }

    @Test
    void handshakeTerminatedOrEarlyEofIsRetriedOnceThenSurfaces() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        assertEquals("ok", MobileRelayClientService.retryTransientOnce(() -> {
            if (calls.incrementAndGet() == 1) throw new javax.net.ssl.SSLHandshakeException("Remote host terminated the handshake");
            return "ok";
        }));
        assertEquals(2, calls.get());
        calls.set(0);
        assertEquals("ok", MobileRelayClientService.retryTransientOnce(() -> {
            if (calls.incrementAndGet() == 1) throw new IOException("wrapped", new java.io.EOFException("EOF reached while reading"));
            return "ok";
        }));
        calls.set(0);
        assertThrows(javax.net.ssl.SSLHandshakeException.class, () -> MobileRelayClientService.retryTransientOnce(() -> {
            calls.incrementAndGet();
            throw new javax.net.ssl.SSLHandshakeException("down");
        }));
        assertEquals(2, calls.get(), "retried once, not forever");
        calls.set(0);
        assertThrows(java.net.http.HttpTimeoutException.class, () -> MobileRelayClientService.retryTransientOnce(() -> {
            calls.incrementAndGet();
            throw new java.net.http.HttpTimeoutException("timed out");
        }));
        assertEquals(1, calls.get(), "timeouts are not retried");
    }

    @Test
    void receiveStatusDoesNotClaimSuccessForMissingProjectOrBadResponse() {
        statusFixture("999");
        var svc = service();
        svc.pollInbox();
        assertEquals("failed", firstReceipt(svc).get("phase"));
        assertEquals("project", firstReceipt(svc).get("message"));
        assertTrue(acked.isEmpty());
        inboxJson = "{\"code\":4010}";
        svc.pollInbox();
        assertEquals("connection", svc.receiveStatus("42").get("error"));
    }

    @Test
    void oldAccountInboxResponseCannotUpdateNewAccountsCheckState() throws Exception {
        server.removeContext("/api/mobile/inbox");
        for (String response : List.of("[]", "{\"code\":1}")) {
            when(accountService.accountFingerprintOrNull()).thenReturn("old-account");
            var svc = service();
            CountDownLatch requested = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            server.createContext("/api/mobile/inbox", ex -> {
                requested.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("test timed out");
                    respond(ex, 200, response);
                } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            var run = CompletableFuture.runAsync(svc::pollInbox);
            try {
                assertTrue(requested.await(5, TimeUnit.SECONDS), "旧账户请求必须真的在途");
                when(accountService.accountFingerprintOrNull()).thenReturn("new-account");
                assertEquals(0L, svc.receiveStatus("42").get("lastCheckedAt"));
                assertEquals(false, svc.receiveStatus("42").get("checking"));
            } finally { release.countDown(); }
            run.get(5, TimeUnit.SECONDS);
            assertEquals(0L, svc.receiveStatus("42").get("lastCheckedAt"));
            assertEquals("", svc.receiveStatus("42").get("error"));
            server.removeContext("/api/mobile/inbox");
        }
    }

    @Test
    void receiveStatusDistinguishesSavedBytesFromCloudAcknowledgement() {
        statusFixture("42");
        ackResponse = "{\"code\":1}";
        var svc = service();
        svc.pollInbox();
        assertEquals("savedPendingAck", firstReceipt(svc).get("phase"));
        assertEquals(1, savedBytes.size());
        ackResponse = "{\"code\":0}";
        svc.pollInbox();
        assertEquals("saved", firstReceipt(svc).get("phase"));
        assertEquals(1, savedBytes.size(), "确认重试不重复落盘");
    }

    @Test
    void organizedCaptureUsesFrozenNameAndRepairsTagsBeforeAckWithoutDuplicateBytes() {
        statusFixture("42");
        inboxJson=inboxJson.replace("\"fileName\":\"", "\"fileName\":\"整理_");
        // Include the metadata delivered by the server, never invoke a model on the receiving desktop.
        inboxJson=inboxJson.replace("\"mediaType\":", "\"organization\":{\"state\":\"ready\",\"originalName\":\"capture.jpg\",\"fileName\":\"整理_capture.jpg\",\"tags\":[\"营业执照\"]},\"mediaType\":");
        var organizer=mock(MobileCaptureOrganizationService.class);
        var svc=service();
        org.springframework.test.util.ReflectionTestUtils.setField(svc,"captureOrganization",organizer);
        doThrow(new IllegalStateException("temporary tag storage failure")).doNothing().when(organizer).attach(any(),any(),any(),any());
        svc.pollInbox();
        assertEquals(1,savedBytes.size());assertTrue(acked.isEmpty(),"标签/来源元数据失败应重试同件，尚不ACK");
        svc.pollInbox();
        assertEquals(1,savedBytes.size(),"稳定生成名使重试只补标签和ACK，不重复原件");
        assertEquals(1,acked.size());
        verify(organizer,times(2)).attach(eq(7L),eq(42L),any(),argThat(result->"ready".equals(result.get("state"))));
    }

    @Test
    @SuppressWarnings("unchecked")
    void receiveStatusIdentifiesSameNamedProjectsByKeyAndPath() {
        Project other = new Project();
        other.setId(43L); other.setName("金冠纾困"); other.setUserId(7L); other.setLocalRoot("/synthetic/second-project");
        when(projectRepository.findById(43L)).thenReturn(Optional.of(other));
        var svc = service();
        Map<String, Object> first = (Map<String, Object>) svc.receiveStatus("42").get("project");
        Map<String, Object> second = (Map<String, Object>) svc.receiveStatus("43").get("project");
        assertEquals(first.get("name"), second.get("name"));
        assertNotEquals(first.get("key"), second.get("key"));
        assertEquals("/synthetic/second-project", second.get("path"));
        assertEquals(svc.deviceId(), svc.receiveStatus("42").get("deviceId"));
        assertFalse(svc.receiveStatus("42").containsKey("token"));
    }

    @Test
    @DisplayName("取件全链路：下载→现场影像/日期两级目录→写字节+登记→ACK")
    void pollInboxLandsAndAcks() {
        inboxJson = "[{\"id\":9,\"projectKey\":\"42\",\"clientMediaId\":\"" + MEDIA_ID + "\","
                + "\"fileName\":\"IMG_0001.jpg\",\"mediaType\":\"image\",\"fileSize\":10,"
                + "\"capturedAt\":\"2026-08-19T21:00:00\",\"createdAt\":\"2026-08-20T09:00:00\"}]";
        service().pollInbox();

        assertTrue(tree.stream().anyMatch(f -> Boolean.TRUE.equals(f.getIsFolder()) && "现场影像".equals(f.getName())));
        assertTrue(tree.stream().anyMatch(f -> Boolean.TRUE.equals(f.getIsFolder()) && "2026-08-19".equals(f.getName())));
        assertTrue(tree.stream().anyMatch(f -> !Boolean.TRUE.equals(f.getIsFolder())
                && "IMG_0001-0a1b2c3d.jpg".equals(f.getName())));
        assertEquals(1, savedBytes.size());
        assertEquals("JPEG-BYTES", new String(savedBytes.get(0), StandardCharsets.UTF_8));
        assertTrue(callOrder.contains("moveNew:" + savedStorageKeys.get(0)
                + "->projects/42/现场影像/2026-08-19/IMG_0001-0a1b2c3d.jpg"), callOrder.toString());
        assertEquals(List.of("/api/mobile/inbox/9/ack"), acked);
    }

    @Test
    @DisplayName("音频取件（mediaType=audio）：落「现场录音/日期」而不是「现场影像」，storagePath 同构")
    void pollInboxLandsAudioIntoAudioFolder() {
        inboxJson = "[{\"id\":11,\"projectKey\":\"42\",\"clientMediaId\":\"" + MEDIA_ID + "\","
                + "\"fileName\":\"现场谈话.m4a\",\"mediaType\":\"audio\",\"fileSize\":10,"
                + "\"capturedAt\":\"2026-08-19T21:00:00\",\"createdAt\":\"2026-08-20T09:00:00\"}]";
        service().pollInbox();

        assertTrue(tree.stream().anyMatch(f -> Boolean.TRUE.equals(f.getIsFolder()) && "现场录音".equals(f.getName())));
        assertFalse(tree.stream().anyMatch(f -> "现场影像".equals(f.getName())), "音频不该建影像根目录");
        assertTrue(tree.stream().anyMatch(f -> !Boolean.TRUE.equals(f.getIsFolder())
                && "现场谈话-0a1b2c3d.m4a".equals(f.getName())));
        assertEquals(1, savedStorageKeys.size());
        assertTrue(savedStorageKeys.get(0).startsWith("projects/42/现场录音/2026-08-19/"),
                "storagePath 必须与 ensureFolder 的目录同构，实际: " + savedStorageKeys.get(0));
        assertEquals(List.of("/api/mobile/inbox/11/ack"), acked);
    }

    @Test
    @DisplayName("落库 fileType 必须是扩展名而不是 mediaType（dev-board#417）：写成 image/video/audio 时前端整条打开链路判定不支持，点开只弹「无法打开文件」")
    void pollInboxStoresExtensionNotMediaTypeAsFileType() {
        inboxJson = "[{\"id\":9,\"projectKey\":\"42\",\"clientMediaId\":\"" + MEDIA_ID + "\","
                + "\"fileName\":\"IMG_0001.jpg\",\"mediaType\":\"image\",\"fileSize\":10,"
                + "\"capturedAt\":\"2026-08-19T21:00:00\"}]";
        service().pollInbox();

        ProjectFile landed = tree.stream()
                .filter(f -> "IMG_0001-0a1b2c3d.jpg".equals(f.getName()))
                .findFirst().orElseThrow(() -> new AssertionError("影像没落库"));
        assertEquals("jpg", landed.getFileType(),
                "project_file.file_type 全仓语义是扩展名（前端 isFileTypeSupported / isAudioFile / "
                        + "FileTypeIcon 都按扩展名判），落 mediaType 会让手机传来的照片点不开");
    }

    @Test
    @DisplayName("落库 fileType（音频）：m4a 而不是 audio，否则资源管理器右键「转写」永远不出现（dev-board#228 白做）")
    void pollInboxStoresAudioExtensionAsFileType() {
        inboxJson = "[{\"id\":11,\"projectKey\":\"42\",\"clientMediaId\":\"" + MEDIA_ID + "\","
                + "\"fileName\":\"现场谈话.m4a\",\"mediaType\":\"audio\",\"fileSize\":10,"
                + "\"capturedAt\":\"2026-08-19T21:00:00\"}]";
        service().pollInbox();

        ProjectFile landed = tree.stream()
                .filter(f -> "现场谈话-0a1b2c3d.m4a".equals(f.getName()))
                .findFirst().orElseThrow(() -> new AssertionError("录音没落库"));
        assertEquals("m4a", landed.getFileType());
    }

    @Test
    @DisplayName("落库 fileType：文件名没有扩展名时退回 mediaType，不写空串")
    void pollInboxFallsBackToMediaTypeWhenNameHasNoExtension() {
        inboxJson = "[{\"id\":12,\"projectKey\":\"42\",\"clientMediaId\":\"" + MEDIA_ID + "\","
                + "\"fileName\":\"noext\",\"mediaType\":\"image\",\"fileSize\":10,"
                + "\"capturedAt\":\"2026-08-19T21:00:00\"}]";
        service().pollInbox();

        ProjectFile landed = tree.stream()
                .filter(f -> "noext-0a1b2c3d".equals(f.getName()))
                .findFirst().orElseThrow(() -> new AssertionError("影像没落库"));
        assertEquals("image", landed.getFileType());
    }

    @Test
    @DisplayName("幂等：同一编号已落盘（上轮 ACK 丢失）不重复建文件，直接补 ACK")
    void pollInboxSkipsAlreadyLanded() {
        ProjectFile root = addNode(null, "现场影像", true);
        ProjectFile day = addNode(root.getId(), "2026-08-19", true);
        MobileRelayClientService relay = service();
        addNode(day.getId(), "IMG_0001-0a1b2c3d.jpg", false).setMetaJson("{\"mobileCaptureId\":\"" + MEDIA_ID
                + "\",\"mobileCaptureSource\":\""
                + org.springframework.test.util.ReflectionTestUtils.invokeMethod(relay, "documentOrigin") + "\"}");

        inboxJson = "[{\"id\":9,\"projectKey\":\"42\",\"clientMediaId\":\"" + MEDIA_ID + "\","
                + "\"fileName\":\"IMG_0001.jpg\",\"mediaType\":\"image\",\"fileSize\":10,"
                + "\"capturedAt\":\"2026-08-19T21:00:00\"}]";
        relay.pollInbox();

        assertTrue(savedBytes.isEmpty(), "不该再写一份字节");
        assertEquals(List.of("/api/mobile/inbox/9/ack"), acked, "但必须补 ACK");
    }

    @Test
    @DisplayName("落盘失败（save 抛 IOException）：不留孤行且不误 ACK，下一轮重新下载而不是直接补 ACK")
    void pollInboxFailedSaveLeavesNoOrphanRowAndRedownloadsNextRound() {
        inboxJson = "[{\"id\":9,\"projectKey\":\"42\",\"clientMediaId\":\"" + MEDIA_ID + "\","
                + "\"fileName\":\"IMG_0001.jpg\",\"mediaType\":\"image\",\"fileSize\":10,"
                + "\"capturedAt\":\"2026-08-19T21:00:00\"}]";

        AtomicInteger saveCalls = new AtomicInteger();
        when(storageService.save(anyString(), any(InputStream.class))).thenAnswer(inv -> {
            InputStream in = inv.getArgument(1, InputStream.class);
            if (saveCalls.getAndIncrement() == 0) {
                // 模拟落盘中途失败（磁盘满/网络中断），底层 IOException 包成 StorageException 冒出来
                in.close();
                throw new StorageException("模拟磁盘写入失败", new IOException("disk full"));
            }
            savedStorageKeys.add(inv.getArgument(0));
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            in.transferTo(buf);
            savedBytes.add(buf.toByteArray());
            return inv.getArgument(0);
        });

        // 第一轮：落盘失败
        service().pollInbox();

        assertTrue(tree.stream().noneMatch(f -> !Boolean.TRUE.equals(f.getIsFolder())
                        && f.getName() != null && f.getName().startsWith("IMG_0001")),
                "落盘失败后不该留一条指向空壳的 project_file 记录");
        assertTrue(savedBytes.isEmpty(), "失败这次不该被记成保存成功");
        assertTrue(acked.isEmpty(), "字节都没落好就不许 ACK，否则云端会删原件、影像永久丢失");

        // 第二轮：必须重新下载（不能因为第一轮留下的痕迹被幂等判据当成"已完成"直接补 ACK）
        service().pollInbox();

        assertEquals(1, savedBytes.size(), "第二轮必须重新下载并落盘一次");
        assertEquals("JPEG-BYTES", new String(savedBytes.get(0), StandardCharsets.UTF_8));
        assertEquals(List.of("/api/mobile/inbox/9/ack"), acked, "这次真落好了才允许 ACK");
        assertTrue(tree.stream().anyMatch(f -> !Boolean.TRUE.equals(f.getIsFolder())
                && "IMG_0001-0a1b2c3d.jpg".equals(f.getName())));
    }

    @Test
    @DisplayName("项目不存在：留置不 ACK（交给云端 7 天 TTL）")
    void pollInboxLeavesOrphanItems() {
        inboxJson = "[{\"id\":9,\"projectKey\":\"999\",\"clientMediaId\":\"" + MEDIA_ID + "\","
                + "\"fileName\":\"IMG_0001.jpg\",\"mediaType\":\"image\",\"fileSize\":10}]";
        service().pollInbox();
        assertTrue(acked.isEmpty());
        assertTrue(savedBytes.isEmpty());
    }

    @Test
    @DisplayName("令牌失效（HTTP 200 + code 4010 信封）：作废重桥接并重试，不把拒绝当成功")
    void staleTokenEnvelopeTriggersRebridge() throws Exception {
        // 预置一个「旧令牌」state：桥接过、指纹一致，authed 会直接带它出站
        java.nio.file.Files.writeString(stateDir.resolve("mobile-relay.json"),
                "{\"deviceId\":\"dev-persisted\",\"token\":\"awdt_stale\",\"accountFingerprint\":\"fp-1234\",\"serverUrl\":\"" + baseUrl + "\"}");

        // 目录端点：旧令牌回 4010 信封（HTTP 200），新令牌才收下
        server.removeContext("/api/mobile/projects");
        server.createContext("/api/mobile/projects", ex -> {
            String sid = ex.getRequestHeaders().getFirst("X-Session-Id");
            dirBodies.add(readBody(ex.getRequestBody()));
            if ("awdt_stale".equals(sid)) {
                respond(ex, 200, "{\"code\":4010,\"message\":\"请先登录\"}");
            } else {
                respond(ex, 200, "{\"code\":0}");
            }
        });

        MobileRelayClientService svc = service();
        svc.pushDirectory();

        assertEquals(1, bridgeBodies.size(), "4010 信封必须触发重桥接");
        assertEquals(2, dirBodies.size(), "重桥接后应重试一次");

        // 重试也被拒的话绝不能记成「已推送」：下一轮必须再出站
        server.removeContext("/api/mobile/projects");
        server.createContext("/api/mobile/projects", ex -> {
            dirBodies.add(readBody(ex.getRequestBody()));
            respond(ex, 200, "{\"code\":4010,\"message\":\"请先登录\"}");
        });
        MobileRelayClientService svc2 = service();
        svc2.pushDirectory();
        int after = dirBodies.size();
        svc2.pushDirectory();
        assertTrue(dirBodies.size() > after, "被拒的推送不得被哈希去重当成功吞掉");
    }

    @Test
    @DisplayName("内容下载拿到 JSON 信封（非 octet-stream）：不落盘不 ACK")
    void contentEnvelopeIsNotWrittenAsMedia() {
        server.removeContext("/api/mobile/inbox");
        server.createContext("/api/mobile/inbox", ex -> {
            String path = ex.getRequestURI().getPath();
            if (path.endsWith("/content")) {
                ex.getResponseHeaders().add("Content-Type", "application/json");
                respond(ex, 200, "{\"code\":4010,\"message\":\"请先登录\"}");
            } else if (path.endsWith("/ack")) {
                acked.add(path);
                respond(ex, 200, "{\"code\":0}");
            } else {
                respond(ex, 200, inboxJson);
            }
        });
        inboxJson = "[{\"id\":9,\"projectKey\":\"42\",\"clientMediaId\":\"" + MEDIA_ID + "\","
                + "\"fileName\":\"IMG_0001.jpg\",\"mediaType\":\"image\",\"fileSize\":10}]";
        service().pollInbox();
        assertTrue(savedBytes.isEmpty(), "JSON 信封绝不能被当成照片字节落盘");
        assertTrue(acked.isEmpty(), "没落盘就不许 ACK");
    }

    @Test
    @DisplayName("账户未连接 / 非 local-mode：一条出站都不发")
    void inactiveWhenNoAccountOrNotLocalMode() {
        when(accountService.currentKeyOrNull()).thenReturn(null);
        service().pushDirectory();
        service().pollInbox();
        assertTrue(bridgeBodies.isEmpty());
        assertTrue(dirBodies.isEmpty());

        when(accountService.currentKeyOrNull()).thenReturn("awdk_test_key");
        MobileRelayClientService notLocal = track(new MobileRelayClientService(true, false, baseUrl,
                "https://www.aiworkdeck.com", stateDir.toString(),
                accountService, localIdentityService, projectRepository,
                projectFileService, storageServiceFactory, projectAiMessageService, desktopRefHandler));
        notLocal.pushDirectory();
        assertTrue(dirBodies.isEmpty(), "非 local-mode（云端/团队服务器）绝不出站");
    }

    // ==================== 跨设备文件传输（dev-board#251 B 侧） ====================

    @Test
    @DisplayName("传输命令 LIST：清单按 parentId 逐级拼路径上报，保留文件夹和父子关系")
    void transferListCommandReportsFileTreeWithPaths() {
        ProjectFile folder = addNode(null, "合同", true);
        ProjectFile f1 = addNode(folder.getId(), "结算书.docx", false);
        f1.setFileSize(2048L);
        ProjectFile f2 = addNode(null, "备忘录.txt", false);
        f2.setFileSize(100L);

        transferCommandsJson = "{\"code\":0,\"commands\":[{\"id\":1,\"kind\":\"LIST\",\"projectKey\":\"42\"}],\"hot\":false}";
        service().pollInbox();

        assertEquals(1, transferFilesBodies.size());
        String body = transferFilesBodies.get(0);
        assertTrue(body.contains("\"path\":\"合同/结算书.docx\""), body);
        assertTrue(body.contains("\"size\":2048"), body);
        assertTrue(body.contains("\"path\":\"备忘录.txt\""), body);
        assertTrue(body.contains("\"size\":100"), body);
        assertTrue(body.contains("\"name\":\"合同\""), "文件夹必须进入清单: " + body);
        assertTrue(body.contains("\"isFolder\":true"), body);
        assertTrue(body.contains("\"parentId\":\"" + folder.getId() + "\""), body);
    }

    @Test
    void transferListReportsTotalBeyondUploadLimitWithoutReadingFileBytes() throws Exception {
        addNode(null, "文件夹", true);
        for (int i = 0; i < 2001; i++) addNode(null, "file-" + i + ".txt", false);
        transferCommandsJson = "{\"code\":0,\"commands\":[{\"id\":1,\"kind\":\"LIST\",\"projectKey\":\"42\"}],\"hot\":false}";
        service().pollInbox();
        assertEquals(1, transferFilesBodies.size());
        var body = new com.fasterxml.jackson.databind.ObjectMapper().readTree(transferFilesBodies.get(0));
        assertEquals(2000, body.path("files").size());
        assertEquals(2002, body.path("totalCount").asInt());
        verify(storageService, never()).load(anyString());
    }

    @Test
    @DisplayName("传输命令 PULL：本机文件流式回传，multipart 请求体含文件字节与 filename")
    void transferPullCommandUploadsFileBytes() {
        ProjectFile file = addNode(null, "合同.docx", false);
        file.setFilePath("projects/42/合同.docx");
        when(storageService.load("projects/42/合同.docx"))
                .thenReturn(new ByteArrayResource("CONTRACT-BYTES".getBytes(StandardCharsets.UTF_8)));

        transferCommandsJson = "{\"code\":0,\"commands\":[{\"id\":2,\"kind\":\"PULL\",\"projectKey\":\"42\","
                + "\"remoteFileId\":\"" + file.getId() + "\",\"fileName\":\"合同.docx\",\"fileSize\":14}],\"hot\":false}";
        service().pollInbox();

        assertEquals(1, transferUploadBodies.size());
        String raw = new String(transferUploadBodies.get(0), StandardCharsets.UTF_8);
        assertTrue(raw.contains("filename=\"合同.docx\""), raw);
        assertTrue(raw.contains("CONTRACT-BYTES"), raw);
    }

    @Test
    @DisplayName("传输命令 PUSH：落两级目录、字节先落盘后登记、成功后 ACK")
    void transferPushCommandLandsFileThenAcks() {
        pushContentType = "application/octet-stream";
        pushContentBody = "PUSH-BYTES";
        transferCommandsJson = "{\"code\":0,\"commands\":[{\"id\":3,\"kind\":\"PUSH\",\"projectKey\":\"42\","
                + "\"fileName\":\"report.docx\",\"fileSize\":10}],\"hot\":false}";
        service().pollInbox();

        String today = LocalDate.now().toString();
        assertTrue(tree.stream().anyMatch(f -> Boolean.TRUE.equals(f.getIsFolder()) && "跨设备文件".equals(f.getName())));
        assertTrue(tree.stream().anyMatch(f -> Boolean.TRUE.equals(f.getIsFolder()) && today.equals(f.getName())));
        assertTrue(tree.stream().anyMatch(f -> !Boolean.TRUE.equals(f.getIsFolder())
                && "report-t3.docx".equals(f.getName())));
        assertEquals(1, savedBytes.size());
        assertEquals("PUSH-BYTES", new String(savedBytes.get(0), StandardCharsets.UTF_8));
        assertTrue(savedStorageKeys.get(0).startsWith("projects/42/跨设备文件/" + today + "/"),
                savedStorageKeys.get(0));
        assertEquals(List.of("/api/mobile/transfer/3/ack"), transferAcked);

        int saveIdx = callOrder.indexOf("save:" + savedStorageKeys.get(0));
        int moveIdx = callOrder.indexOf("moveNew:" + savedStorageKeys.get(0)
                + "->projects/42/跨设备文件/" + today + "/report-t3.docx");
        int createIdx = callOrder.indexOf("registerFile:report-t3.docx");
        assertTrue(saveIdx >= 0 && saveIdx < moveIdx && moveIdx < createIdx,
                "字节必须先落盘、移到位再登记，实际顺序: " + callOrder);
    }

    @Test
    @DisplayName("传输命令：项目不存在或不属本机用户，POST /fail 触发云端退款（不是留置）")
    void transferCommandProjectNotFoundReportsFail() {
        transferCommandsJson = "{\"code\":0,\"commands\":[{\"id\":4,\"kind\":\"PUSH\",\"projectKey\":\"999\","
                + "\"fileName\":\"x.docx\",\"fileSize\":1}],\"hot\":false}";
        service().pollInbox();

        assertEquals(1, transferFailBodies.size());
        assertTrue(transferFailBodies.get(0).contains("项目不存在或已删除"), transferFailBodies.get(0));
        assertTrue(transferAcked.isEmpty());
    }

    @Test
    @DisplayName("传输命令 PUSH：/content 返回非 octet-stream（JSON 信封）不落盘不 ACK 不 FAIL")
    void transferPushCommandRejectsNonOctetStreamContent() {
        pushContentType = "application/json";
        pushContentBody = "{\"code\":4010,\"message\":\"请先登录\"}";
        transferCommandsJson = "{\"code\":0,\"commands\":[{\"id\":5,\"kind\":\"PUSH\",\"projectKey\":\"42\","
                + "\"fileName\":\"x.docx\",\"fileSize\":1}],\"hot\":false}";
        service().pollInbox();

        assertTrue(savedBytes.isEmpty(), "JSON 信封绝不能被当成文件字节落盘");
        assertTrue(transferAcked.isEmpty());
        assertTrue(transferFailBodies.isEmpty(), "内容下载失败是瞬态问题，不该报确定性失败");
    }

    @Test
    @DisplayName("/transfer/commands 404（旧服务器）：静默跳过，进程内记住不再打这个端点")
    void transferCommands404IsSilentlySkippedAfterFirstAttempt() {
        transferCommandsStatus = 404;
        MobileRelayClientService svc = service();
        svc.pollInbox();
        svc.pollInbox();
        svc.pollInbox();

        assertEquals(1, transferCommandsRequests.get(), "404 后不该再打这个端点");
    }

    @Test
    @DisplayName("hot=true：进入热窗口短轮询，至少再拉一次 /commands（不真等 120 秒）")
    void hotFlagTriggersShortPolling() throws Exception {
        MobileRelayClientService.TRANSFER_HOT_WINDOW_MS = 300L;
        MobileRelayClientService.TRANSFER_HOT_POLL_INTERVAL_MS = 30L;
        transferCommandsJson = "{\"code\":0,\"commands\":[],\"hot\":true}";

        service().pollInbox();
        // 只断言下限不断言恰好一次：pollInbox 的 finally 里 pollTransferCommands 之后还有
        // pollConversationSync（dev-board#298），热循环后台线程在这段间隙里可能已经抢跑了
        // 第二次 /commands——「恰好 1」在 CI 上是时序赌博（2026-08-30 实红过）。
        assertTrue(transferCommandsRequests.get() >= 1);

        // 热循环在独立后台线程按 30ms 间隔追加轮询；轮询到 hot:true 会不断顺延窗口，
        // 这里只等到看见第二次请求就够，不需要等窗口真正过期。
        long deadline = System.currentTimeMillis() + 2000;
        while (transferCommandsRequests.get() < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(transferCommandsRequests.get() >= 2, "热窗口内应至少再拉一次 /commands");
    }

    @Test
    @DisplayName("shutdown()：热循环立即停，不再对服务器发 /commands（dev-board#2107：曾对已关端口续轮询两分钟，打到后面测试的服务器）")
    void shutdownStopsTheHotLoop() throws Exception {
        MobileRelayClientService.TRANSFER_HOT_WINDOW_MS = 60_000L;
        MobileRelayClientService.TRANSFER_HOT_POLL_INTERVAL_MS = 30L;
        transferCommandsJson = "{\"code\":0,\"commands\":[],\"hot\":true}";
        MobileRelayClientService svc = service();
        svc.pollInbox();
        long deadline = System.currentTimeMillis() + 2000;
        while (transferCommandsRequests.get() < 3 && System.currentTimeMillis() < deadline) Thread.sleep(20);
        assertTrue(transferCommandsRequests.get() >= 3, "前提：热循环在跑");

        svc.shutdown();
        Thread.sleep(150); // 至多一轮已在途的请求落地
        int afterShutdown = transferCommandsRequests.get();
        Thread.sleep(400); // 十几个轮询间隔
        assertEquals(afterShutdown, transferCommandsRequests.get(), "shutdown 之后热循环仍在轮询");
        svc.pollInbox();
        Thread.sleep(150);
        assertEquals(afterShutdown + 1, transferCommandsRequests.get(), "关停后一次显式轮询不应再拉起热循环");
    }

    // ==================== 插件文档镜像（dev-board#299） ====================

    @Test
    @DisplayName("document 类型：落「插件文档/<原名>」固定路径，temp save → 原子 move → 建/更库 → ACK 的顺序")
    void documentMirrorLandsWithAtomicOverwrite() {
        inboxJson = "[{\"id\":21,\"projectKey\":\"42\",\"clientMediaId\":\"" + MEDIA_ID + "\","
                + "\"fileName\":\"股权转让协议.docx\",\"mediaType\":\"document\",\"fileSize\":10}]";
        when(storageService.exists("projects/42/插件文档/股权转让协议.docx")).thenReturn(false);
        when(storageService.load(anyString())).thenReturn(new ByteArrayResource("JPEG-BYTES".getBytes(StandardCharsets.UTF_8)));
        service().pollInbox();

        assertEquals(1, savedStorageKeys.stream().filter(k -> !k.startsWith("mirror-previous/42/")).count());
        String tmpKey = savedStorageKeys.get(0);
        assertTrue(tmpKey.startsWith("projects/42/插件文档/~$awd-mirror-"), "字节必须先写临时 key：" + tmpKey);
        String moveStep = callOrder.stream().filter(s -> s.startsWith("move:")).findFirst().orElse("");
        assertEquals("move:" + tmpKey + "->projects/42/插件文档/股权转让协议.docx", moveStep,
                "move 必须从临时 key 顶替到无 marker 的最终路径（路径唯一是覆盖语义的锚点）");
        int saveIdx = callOrder.indexOf("save:" + tmpKey);
        int moveIdx = callOrder.indexOf(moveStep);
        int dbIdx = callOrder.indexOf("registerMirroredFile:股权转让协议.docx");
        assertTrue(saveIdx >= 0 && moveIdx > saveIdx && dbIdx > moveIdx,
                "顺序必须是 save→move→registerMirroredFile（字节先落、库后动），实际：" + callOrder);
        assertEquals(1, acked.size(), "落盘完成才 ACK");
    }

    @Test
    @DisplayName("document 落盘失败：不 ACK、不动库，旧文件因走临时 key 而完好")
    void documentMirrorSaveFailureLeavesOldFileAndNoAck() throws Exception {
        when(storageService.save(anyString(), any(InputStream.class)))
                .thenThrow(new com.checkba.storage.StorageException("disk full"));
        inboxJson = "[{\"id\":22,\"projectKey\":\"42\",\"clientMediaId\":\"" + MEDIA_ID + "\","
                + "\"fileName\":\"a.docx\",\"mediaType\":\"document\",\"fileSize\":9}]";
        service().pollInbox();

        assertTrue(acked.isEmpty(), "没落成不许 ACK（留在中转区下轮重试）");
        assertTrue(callOrder.stream().noneMatch(s -> s.startsWith("registerMirroredFile:")),
                "字节没落好绝不动库");
    }

    // ==================== 插件对话镜像（dev-board#298 桌面侧） ====================

    @Test
    @DisplayName("对话镜像：可导入的行导入并 ACK，项目缺失的行留置不 ACK，标题以云端下发为准")
    void conversationSyncImportsAcksAndLeavesOrphans() {
        convSyncJson = "[{\"id\":1,\"projectKey\":\"42\",\"conversationId\":\"conv-1-abc\","
                + "\"sourceMessageId\":11,\"role\":\"USER\",\"content\":\"问\",\"amountNote\":\"请核对\",\"sourceChannel\":\"wps-word\","
                + "\"title\":\"合同审查\",\"messageCreatedAt\":\"2026-08-30T10:00:00\"},"
                + "{\"id\":2,\"projectKey\":\"999\",\"conversationId\":\"conv-2-def\","
                + "\"sourceMessageId\":12,\"role\":\"USER\",\"content\":\"孤儿\",\"sourceChannel\":\"office-word\","
                + "\"messageCreatedAt\":\"2026-08-30T10:00:01\"}]";
        com.checkba.model.entity.ProjectAiMessage saved = new com.checkba.model.entity.ProjectAiMessage();
        saved.setConversationId("conv-1-abc");
        when(projectAiMessageService.importExternalMessage(anyLong(), anyLong(), anyString(), anyString(),
                anyString(), any(), any(), any(), any(), any())).thenReturn(saved);

        service().pollInbox();

        verify(projectAiMessageService).importExternalMessage(eq(42L), eq(7L), eq("conv-1-abc"),
                eq("USER"), eq("问"), any(), eq("wps-word"), eq(11L),
                eq(java.time.LocalDateTime.of(2026, 8, 30, 10, 0, 0)), eq("请核对"));
        verify(projectAiMessageService, never()).importExternalMessage(eq(999L), anyLong(), anyString(),
                anyString(), anyString(), any(), any(), any(), any(), any());
        verify(projectAiMessageService).updateConversationTitle("conv-1-abc", "合同审查");
        assertEquals(1, convAckBodies.size());
        assertTrue(convAckBodies.get(0).contains("[1]"),
                "只 ACK 导入过的行（id=1），项目缺失的 id=2 留置：" + convAckBodies.get(0));
    }

    @Test
    @DisplayName("/conversations/inbox 404（旧服务器）：静默跳过，进程内记住不再打这个端点")
    void conversationSync404IsSilentlySkippedAfterFirstAttempt() {
        convSyncStatus = 404;
        MobileRelayClientService svc = service();
        svc.pollInbox();
        svc.pollInbox();
        assertEquals(1, convSyncRequests.get(), "404 后不该再打这个端点");
    }
    @Test
    void backupDoesNotReadAnyFileWithoutBothConsentAndSubscription() {
        var decision = new java.util.concurrent.atomic.AtomicReference<>("{\"enabled\":false,\"subscriptionActive\":true}");
        server.createContext("/api/mobile/backup-consent", ex -> respond(ex, 200, decision.get()));
        MobileRelayClientService client = service();
        client.syncFileBackups();
        decision.set("{\"enabled\":true,\"subscriptionActive\":false}");
        client.syncFileBackups();
        verify(projectFileService, never()).getFileTree(anyLong());
        verifyNoInteractions(storageService);
        assertTrue(dirBodies.isEmpty());
    }

    @Test
    void standaloneWorkspaceIsNotPublishedOrBackedUpEvenWithConsent() {
        Project loose = new Project(); loose.setId(43L); loose.setName("Standalone files");
        loose.setProjectType(Project.LOOSE_FILES); loose.setUserId(7L);
        when(projectRepository.findByUserIdOrderByCreatedAtDesc(7L)).thenReturn(List.of(loose));
        server.createContext("/api/mobile/backup-consent", ex -> respond(ex, 200, "{\"enabled\":true,\"subscriptionActive\":true}"));
        server.createContext("/api/mobile/backup/files", ex -> respond(ex, 200, "{\"files\":[]}"));
        var client = service();
        client.pushDirectory();
        client.syncFileBackups();
        assertTrue(dirBodies.isEmpty());
        verify(projectFileService, never()).getFileTree(anyLong());
        verifyNoInteractions(storageService);
    }

    @Test
    void backupUploadsSupportedBytesOnceAndIncludesEmptyFolders() throws Exception {
        server.createContext("/api/mobile/backup-consent", ex -> respond(ex, 200, "{\"enabled\":true,\"subscriptionActive\":true}"));
        byte[] bytes = "synthetic-backup-pdf".getBytes(StandardCharsets.UTF_8);
        String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        var folder = addNode(null, "空目录", true);
        var file = addNode(null, "资料.pdf", false);
        file.setUid("79db0af1-8912-4b62-b659-58b7baabca17"); file.setFilePath("synthetic/doc.pdf");
        file.setAiBlocked(true);
        addNode(null, "script.exe", false).setFilePath("synthetic/script.exe");
        when(storageService.load("synthetic/doc.pdf")).thenReturn(new ByteArrayResource(bytes));
        List<String> manifests = new CopyOnWriteArrayList<>();
        List<byte[]> uploads = new CopyOnWriteArrayList<>();
        server.createContext("/api/mobile/backup/manifest", ex -> { manifests.add(readBody(ex.getRequestBody())); respond(ex, 200, "{\"code\":0}"); });
        server.createContext("/api/mobile/backup/files", ex -> {
            if (ex.getRequestMethod().equals("PUT")) {
                assertTrue(ex.getRequestURI().getRawQuery().contains("sha256=" + hash));
                uploads.add(ex.getRequestBody().readAllBytes()); respond(ex, 200, "{\"sha256\":\"" + hash + "\"}");
            } else respond(ex, 200, uploads.isEmpty() ? "{\"files\":[]}" : "{\"files\":[{\"projectKey\":\"42\",\"id\":\"" + file.getId() + "\",\"sha256\":\"" + hash + "\",\"name\":\"资料.pdf\",\"path\":\"资料.pdf\"}]}");
        });
        var client = service(); client.syncFileBackups(); client.syncFileBackups();
        assertEquals(1, uploads.size());
        assertTrue(new String(uploads.get(0), StandardCharsets.UTF_8).contains("synthetic-backup-pdf"));
        var data = new com.fasterxml.jackson.databind.ObjectMapper().readTree(manifests.get(0));
        assertEquals(3, data.path("files").size());
        assertTrue(data.path("files").get(0).path("isFolder").asBoolean());
        assertEquals(folder.getId().toString(), data.path("files").get(0).path("id").asText());
        assertFalse(data.path("files").get(0).has("aiBlocked"));
        assertTrue(data.path("files").get(1).path("aiBlocked").asBoolean(), "kept from the AI, still backed up");
        verify(storageService, never()).load("synthetic/script.exe");
    }

    /** dev-board#3025: deleting a project has its own purge marker; one that is merely not in the index keeps its backups. */
    @Test
    void backupOfAProjectThatIsNotOnThisComputerIsKept() throws Exception {
        server.createContext("/api/mobile/backup-consent", ex -> respond(ex, 200, "{\"enabled\":true,\"subscriptionActive\":true}"));
        AtomicInteger deletes = new AtomicInteger();
        server.createContext("/api/mobile/backup/manifest", ex -> respond(ex, 200, "{\"code\":0}"));
        server.createContext("/api/mobile/backup/files", ex -> {
            if (ex.getRequestMethod().equals("DELETE")) { deletes.incrementAndGet(); respond(ex, 200, "{\"code\":0}"); }
            else respond(ex, 200, "{\"files\":[{\"id\":\"10\",\"projectKey\":\"99\"},{\"id\":\"11\",\"projectKey\":\"98\"}]}");
        });
        var client = service();
        var markers = mock(MobileDirectoryPurgeMarkers.class);
        when(markers.pending()).thenReturn(List.of(98L));
        org.springframework.test.util.ReflectionTestUtils.setField(client, "directoryPurgeMarkers", markers);
        client.syncFileBackups();
        assertEquals(0, deletes.get());
        assertEquals(1, client.backupConsent().path("missingBackups").asInt(), "the project being deleted is not missing");
    }

    @Test
    void backupKeepsTheEarlierCopyWhenFileExceedsTransferLimit() throws Exception {
        server.createContext("/api/mobile/backup-consent", ex -> respond(ex, 200, "{\"enabled\":true,\"subscriptionActive\":true}"));
        var file = addNode(null, "large.pdf", false);
        file.setFilePath("synthetic/large.pdf");
        var resource = mock(org.springframework.core.io.Resource.class);
        when(resource.contentLength()).thenReturn(MobileTransferService.MAX_TRANSFER_BYTES + 1);
        when(storageService.load("synthetic/large.pdf")).thenReturn(resource);
        AtomicInteger deletes = new AtomicInteger();
        server.createContext("/api/mobile/backup/manifest", ex -> respond(ex, 200, "{\"code\":0}"));
        server.createContext("/api/mobile/backup/files", ex -> {
            if (ex.getRequestMethod().equals("DELETE")) { deletes.incrementAndGet(); respond(ex, 200, "{\"code\":0}"); }
            else respond(ex, 200, "{\"files\":[{\"id\":\"" + file.getId() + "\",\"projectKey\":\"42\"}]}");
        });
        service().syncFileBackups();
        assertEquals(0, deletes.get());
        verify(resource, never()).getInputStream();
    }

    /**
     * C12 (lane C r2): a colleague's 「仅在 X 的电脑上」 placeholder has no bytes on this computer. It used to abort the
     * whole backup run every minute (「文件不存在」), so no other file was backed up either. Skip it, back up the rest,
     * and never delete an earlier backup copy because of a missing file.
     */
    @Test
    void aFileMissingOnDiskIsSkippedTheRestIsBackedUpAndNoBackupIsDeleted() throws Exception {
        server.createContext("/api/mobile/backup-consent", ex -> respond(ex, 200, "{\"enabled\":true,\"subscriptionActive\":true}"));
        var missing = addNode(null, "证据10.pdf", false);
        missing.setUid("0b8a2f62-5d1c-4f43-9a0e-3e7c6d1f2a10"); missing.setFilePath("synthetic/missing.pdf");
        var present = addNode(null, "资料.pdf", false);
        present.setUid("79db0af1-8912-4b62-b659-58b7baabca17"); present.setFilePath("synthetic/doc.pdf");
        when(storageService.exists("synthetic/missing.pdf")).thenReturn(false);
        when(storageService.load("synthetic/missing.pdf")).thenThrow(new com.checkba.storage.StorageException("文件不存在: synthetic/missing.pdf"));
        byte[] bytes = "synthetic-backup-pdf".getBytes(StandardCharsets.UTF_8);
        String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        when(storageService.load("synthetic/doc.pdf")).thenReturn(new ByteArrayResource(bytes));
        AtomicInteger uploads = new AtomicInteger(), deletes = new AtomicInteger();
        server.createContext("/api/mobile/backup/manifest", ex -> respond(ex, 200, "{\"code\":0}"));
        server.createContext("/api/mobile/backup/files", ex -> {
            switch (ex.getRequestMethod()) {
                case "PUT" -> { uploads.incrementAndGet(); ex.getRequestBody().readAllBytes(); respond(ex, 200, "{\"sha256\":\"" + hash + "\"}"); }
                case "DELETE" -> { deletes.incrementAndGet(); respond(ex, 200, "{\"code\":0}"); }
                default -> respond(ex, 200, "{\"files\":[{\"projectKey\":\"42\",\"id\":\"" + missing.getId() + "\",\"sha256\":\"" + "a".repeat(64) + "\"}]}");
            }
        });
        service().syncFileBackups();
        assertEquals(1, uploads.get(), "the present file is still backed up");
        assertEquals(0, deletes.get(), "the earlier backup of the missing file is kept");
        // lane C r3: load() logs ERROR 「文件不存在」 before it throws — once a minute. Ask first, never load it.
        verify(storageService, never()).load("synthetic/missing.pdf");
    }

    @Test
    void backupAccountSwitchStopsBeforeUploadingFileBytes() throws Exception {
        server.createContext("/api/mobile/backup-consent", ex -> respond(ex, 200, "{\"enabled\":true,\"subscriptionActive\":true}"));
        AtomicInteger uploads = new AtomicInteger();
        server.createContext("/api/mobile/backup/files", ex -> {
            if (ex.getRequestMethod().equals("PUT")) uploads.incrementAndGet();
            respond(ex, 200, "{\"files\":[]}");
        });
        server.createContext("/api/mobile/backup/manifest", ex -> {
            when(accountService.accountFingerprintOrNull()).thenReturn("other-account");
            respond(ex, 200, "{\"code\":0}");
        });
        var file = addNode(null, "fixture.pdf", false);
        file.setUid("79db0af1-8912-4b62-b659-58b7baabca17"); file.setFilePath("synthetic/doc.pdf");
        when(storageService.load(anyString())).thenReturn(new ByteArrayResource(new byte[]{1,2,3}));
        service().syncFileBackups();
        assertEquals(0, uploads.get());
        verify(storageService, never()).load(anyString());
    }


    @Test
    void versionObjectWorkerDoesNotReadLocalBytesWithoutCloudConsent() throws Exception {
        server.createContext("/api/mobile/backup-consent", ex -> respond(ex,200,"{\"enabled\":false,\"subscriptionActive\":true}"));
        var objects=mock(com.checkba.version.objects.LocalVersionObjectStore.class);
        var client=service();org.springframework.test.util.ReflectionTestUtils.setField(client,"versionObjectStore",objects);
        client.syncVersionObjectBackups();verifyNoInteractions(objects);
        assertEquals("disabled",client.backupConsent().path("objectBackup").path("state").asText());
        assertThrows(com.checkba.version.VersionException.class,client::requireVersionObjectCloudConsent);
    }

    /**
     * dev-board#2028: a project whose history was deleted (history turned off, or project deleted) has its
     * cloud copies purged by the worker. A purge the server can't take yet (older cloud, offline) keeps the
     * marker for the next run and never blocks other uploads.
     */
    @Test
    void deletedHistoryIsPurgedFromTheCloudAndAFailedPurgeIsRetriedWithoutBlockingUploads() throws Exception {
        server.createContext("/api/mobile/backup-consent", ex -> respond(ex,200,"{\"enabled\":true,\"subscriptionActive\":true}"));
        byte[] bytes={9,8,7};
        String hash=java.util.HexFormat.of().formatHex(digest(bytes));
        var objects=mock(com.checkba.version.objects.LocalVersionObjectStore.class);
        when(objects.pendingCloudPurges()).thenReturn(List.of(7L));
        when(objects.list(42L)).thenReturn(List.of(new com.checkba.version.objects.LocalVersionObjectStore.ObjectRef(hash,bytes.length)));
        List<String> events=java.util.Collections.synchronizedList(new ArrayList<>());
        java.util.concurrent.atomic.AtomicInteger purgeStatus=new java.util.concurrent.atomic.AtomicInteger(405);
        server.createContext("/api/mobile/backup/version-objects", ex->{
            String q=String.valueOf(ex.getRequestURI().getQuery());
            if(ex.getRequestMethod().equals("DELETE")) {
                events.add("DELETE "+q);
                if(purgeStatus.get()==200) respond(ex,200,"{\"pendingDeletion\":2}");
                else respond(ex,purgeStatus.get(),"{}");
            } else {events.add(ex.getRequestMethod()+" "+ex.getRequestURI().getPath());respond(ex,200,"{\"parts\":[],\"complete\":true,\"sha256\":\""+hash+"\",\"size\":3}");}
        });
        var client=service();org.springframework.test.util.ReflectionTestUtils.setField(client,"versionObjectStore",objects);

        // older cloud without the endpoint: marker kept, other projects still back up
        client.syncVersionObjectBackups();
        assertTrue(events.get(0).startsWith("DELETE ") && events.get(0).contains("projectKey=7") && events.get(0).contains("deviceId="), events.toString());
        assertTrue(events.stream().anyMatch(e->e.startsWith("GET /api/mobile/backup/version-objects/"+hash)), events.toString());
        verify(objects,never()).clearCloudPurge(anyLong());

        // the server takes it: marker cleared
        events.clear();purgeStatus.set(200);
        client.syncVersionObjectBackups();
        assertTrue(events.get(0).startsWith("DELETE "), events.toString());
        verify(objects).clearCloudPurge(7L);
    }

    /** dev-board#2265: without a plan nothing is read or uploaded, but history deleted here still leaves the cloud. */
    @Test
    void deletedHistoryIsStillPurgedAfterThePlanEnded() throws Exception {
        var consent=new java.util.concurrent.atomic.AtomicReference<>("{\"enabled\":false,\"subscriptionActive\":false,\"cloudAccess\":{\"canWrite\":false,\"canRead\":true}}");
        server.createContext("/api/mobile/backup-consent", ex -> respond(ex,200,consent.get()));
        var objects=mock(com.checkba.version.objects.LocalVersionObjectStore.class);
        when(objects.pendingCloudPurges()).thenReturn(List.of(7L));
        List<String> events=java.util.Collections.synchronizedList(new ArrayList<>());
        server.createContext("/api/mobile/backup/version-objects", ex->{events.add(ex.getRequestMethod());respond(ex,200,"{\"pendingDeletion\":1}");});
        var client=service();org.springframework.test.util.ReflectionTestUtils.setField(client,"versionObjectStore",objects);
        client.syncVersionObjectBackups();
        assertTrue(events.isEmpty(),"backup is off: nothing to say to the cloud");
        consent.set(consent.get().replace("\"enabled\":false","\"enabled\":true"));
        client.syncVersionObjectBackups();
        assertEquals(List.of("DELETE"),events);
        verify(objects).clearCloudPurge(7L);verify(objects,never()).list(anyLong());
        assertEquals("disabled",client.backupConsent().path("objectBackup").path("state").asText());
    }

    /**
     * dev-board#2265, plan ended with backup still on: a real project folder, its index rows and the cloud list.
     * Every request other than reading the list and DELETE is recorded as a write.
     */
    private final class EndedPlan {
        final Path root = stateDir.resolve("matter");
        final List<String> removed = new CopyOnWriteArrayList<>();
        final List<String> writes = new CopyOnWriteArrayList<>();
        final List<Map<String, Object>> copies = new ArrayList<>();
        final Project project = projectRepository.findById(42L).orElseThrow();
        final List<com.checkba.model.entity.HandDeletedFile> byHand = new ArrayList<>();
        final com.checkba.repository.HandDeletedFileRepository records = mock(com.checkba.repository.HandDeletedFileRepository.class);
        volatile Runnable whenListed = () -> { };
        MobileRelayClientService client;
        String device;

        EndedPlan() throws Exception {
            Files.createDirectories(root);
            when(records.findAll()).thenAnswer(inv -> List.copyOf(byHand));
            when(projectFileService.filesIncludingRecycled(42L)).thenAnswer(inv -> tree.stream().filter(f -> !f.getIsFolder()).toList());
            when(projectFileService.getFileTree(42L)).thenAnswer(inv -> tree.stream().filter(f -> !Boolean.TRUE.equals(f.getIsDeleted())).toList());
            when(storageService.exists(anyString())).thenAnswer(inv -> Files.exists(root.resolve(inv.getArgument(0, String.class))));
            when(storageService.load(anyString())).thenAnswer(inv -> new org.springframework.core.io.FileSystemResource(root.resolve(inv.getArgument(0, String.class))));
            server.createContext("/api/mobile/backup-consent", ex -> respond(ex, 200,
                    "{\"enabled\":true,\"subscriptionActive\":false,\"cloudAccess\":{\"canWrite\":false,\"canRead\":true,\"reason\":\"subscription\"}}"));
            server.createContext("/api/mobile/backup/", ex -> {
                String query = String.valueOf(ex.getRequestURI().getRawQuery());
                if (ex.getRequestMethod().equals("DELETE")) {
                    removed.add(query.replaceAll(".*fileId=|&.*", "")); respond(ex, 200, "{\"code\":0}");
                } else if (ex.getRequestMethod().equals("GET")) {
                    // As the cloud does: only the copies this device made.
                    var mine = query.contains("deviceId=" + device) ? copies : List.of();
                    whenListed.run();
                    respond(ex, 200, new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(Map.of("files", mine)));
                } else { writes.add(ex.getRequestURI().getPath()); respond(ex, 200, "{\"code\":0}"); }
            });
            client = service();
            device = client.deviceId();
            org.springframework.test.util.ReflectionTestUtils.setField(client, "handDeletedFiles", records);
        }

        /** A file on disk, in the index and in the cloud. */
        ProjectFile backedUp(String name) throws Exception {
            byte[] bytes = ("synthetic " + name).getBytes(StandardCharsets.UTF_8);
            ProjectFile file = addNode(null, name, false);
            file.setUid(java.util.UUID.randomUUID().toString()); file.setFilePath(name); file.setFileSize((long) bytes.length);
            Files.write(root.resolve(name), bytes);
            copies.add(new java.util.HashMap<>(Map.of("id", file.getId().toString(), "projectKey", "42", "uid", file.getUid(), "name", name,
                    "path", name, "size", bytes.length, "sha256", java.util.HexFormat.of().formatHex(digest(bytes)))));
            return file;
        }

        /** Deleted in Finder: the folder check has already dropped the row. */
        void deleteOutside(ProjectFile file) throws Exception { Files.delete(root.resolve(file.getFilePath())); tree.remove(file); }

        /** Deleted by the user in the app: in the recycle bin, bytes in place. */
        void deleteInApp(ProjectFile file) {
            file.setIsDeleted(true);
            var record = new com.checkba.model.entity.HandDeletedFile();
            record.setProjectId(42L); record.setFileUid(file.getUid());
            byHand.add(record);
        }

        void sync(String... expected) {
            removed.clear();
            client.syncFileBackups();
            assertEquals(List.of(expected), removed);
            assertTrue(writes.isEmpty(), "nothing may be uploaded without a plan: " + writes);
        }
    }

    @Test
    void afterThePlanEndedOnlyFilesDeletedInTheAppLeaveTheCloudAndNothingIsUploaded() throws Exception {
        var ended = new EndedPlan();
        ended.backedUp("kept.pdf"); ProjectFile outside = ended.backedUp("outside.pdf"), inApp = ended.backedUp("in-app.pdf");
        ended.sync();
        ended.deleteOutside(outside);
        ended.deleteInApp(inApp);
        Files.writeString(ended.root.resolve("kept.pdf"), "edited after expiry");
        // Another file now has this number: what was deleted by hand is not the file that was backed up.
        ProjectFile reused = ended.backedUp("reused.pdf"); reused.setUid(java.util.UUID.randomUUID().toString()); ended.deleteInApp(reused);
        ended.sync(inApp.getId().toString());
        verify(ended.records).deleteAll(List.of(ended.byHand.get(0)));
        assertEquals(2, ended.client.backupConsent().path("missingBackups").asInt());
        assertTrue(dirBodies.isEmpty());
    }

    @Test
    void afterThePlanEndedAFailedListingRemovesNothing() throws Exception {
        var ended = new EndedPlan();
        ended.backedUp("kept.pdf"); ProjectFile gone = ended.backedUp("gone.pdf"); ended.deleteInApp(gone);
        // The project with the deleted file lists fine; another one fails afterwards.
        Project other = new Project(); other.setId(43L); other.setUserId(7L); other.setName("Other");
        when(projectRepository.findByUserIdOrderByCreatedAtDesc(7L)).thenReturn(List.of(ended.project, other));
        when(projectFileService.filesIncludingRecycled(43L)).thenThrow(new IllegalStateException("database busy"));
        ended.sync();
        doReturn(List.of()).when(projectFileService).filesIncludingRecycled(43L);
        ended.sync(gone.getId().toString());
    }

    @Test
    void afterThePlanEndedAnotherComputerRemovesNothing() throws Exception {
        var ended = new EndedPlan();
        ended.backedUp("kept.pdf"); ProjectFile gone = ended.backedUp("gone.pdf"); ended.deleteInApp(gone);
        // Another computer: its own device id, so the old computer's copies are never even listed.
        var here = ended.client;
        Path elsewhere = Files.createDirectories(stateDir.resolve("new-computer"));
        ended.client = track(new MobileRelayClientService(true, true, baseUrl, "https://www.aiworkdeck.com", elsewhere.toString(),
                accountService, localIdentityService, projectRepository, projectFileService, storageServiceFactory, projectAiMessageService, desktopRefHandler));
        org.springframework.test.util.ReflectionTestUtils.setField(ended.client, "handDeletedFiles", ended.records);
        assertNotEquals(here.deviceId(), ended.client.deviceId());
        ended.sync();
        ended.client = here;
        ended.sync(gone.getId().toString());
    }

    @Test
    void afterThePlanEndedSignedOutOrSwitchedAccountsRemoveNothing() throws Exception {
        var ended = new EndedPlan();
        ended.backedUp("kept.pdf"); ended.deleteInApp(ended.backedUp("gone.pdf"));
        String key = accountService.currentKeyOrNull(), fingerprint = accountService.accountFingerprintOrNull();
        when(accountService.currentKeyOrNull()).thenReturn(null);
        when(accountService.accountFingerprintOrNull()).thenReturn(null);
        ended.sync();
        when(accountService.currentKeyOrNull()).thenReturn(key);
        when(accountService.accountFingerprintOrNull()).thenReturn(fingerprint);
        ended.whenListed = () -> when(accountService.accountFingerprintOrNull()).thenReturn("another-account");
        ended.sync();
    }

    /** dev-board#3025: large version files that are only missing here are never deleted from the cloud; that takes an explicit history deletion. */
    @Test
    void versionObjectsMissingOnThisComputerAreNeverDeletedFromTheCloud() throws Exception {
        server.createContext("/api/mobile/backup-consent", ex -> respond(ex,200,"{\"enabled\":true,\"subscriptionActive\":true}"));
        List<String> calls=java.util.Collections.synchronizedList(new ArrayList<>());
        server.createContext("/api/mobile/backup/version-objects", ex->{calls.add(ex.getRequestMethod());respond(ex,200,"{\"parts\":[],\"complete\":true}");});
        var objects=mock(com.checkba.version.objects.LocalVersionObjectStore.class);
        when(objects.list(42L)).thenReturn(List.of(new com.checkba.version.objects.LocalVersionObjectStore.ObjectRef("a".repeat(64),3)),List.of());
        var client=service();org.springframework.test.util.ReflectionTestUtils.setField(client,"versionObjectStore",objects);
        client.syncVersionObjectBackups();client.syncVersionObjectBackups();
        assertEquals(List.of("GET"),calls);
        assertEquals("synced",client.backupConsent().path("objectBackup").path("state").asText());
    }

    /** dev-board#2240 review F1: one account's full quota must not pause or label another account's backups. */
    @Test
    void aFullQuotaPauseDoesNotCarryOverToAnotherAccount() throws Exception {
        server.createContext("/api/mobile/backup-consent", ex -> respond(ex,200,"{\"enabled\":true,\"subscriptionActive\":true}"));
        byte[] bytes={9,8,7};String hash=java.util.HexFormat.of().formatHex(digest(bytes));
        var objects=mock(com.checkba.version.objects.LocalVersionObjectStore.class);
        when(objects.list(42L)).thenReturn(List.of(new com.checkba.version.objects.LocalVersionObjectStore.ObjectRef(hash,bytes.length)));
        AtomicInteger asked=new AtomicInteger();var full=new java.util.concurrent.atomic.AtomicBoolean(true);
        server.createContext("/api/mobile/backup/version-objects", ex->{
            asked.incrementAndGet();
            respond(ex,200,full.get() ? "{\"code\":1,\"reason\":\"QUOTA_FULL\",\"usedBytes\":3221225470,\"quotaBytes\":3221225472,\"message\":\"x\"}"
                    : "{\"parts\":[],\"complete\":true,\"sha256\":\""+hash+"\",\"size\":3}");
        });
        var client=service();org.springframework.test.util.ReflectionTestUtils.setField(client,"versionObjectStore",objects);
        client.syncVersionObjectBackups();client.syncVersionObjectBackups();
        assertEquals(1,asked.get());
        assertEquals("quota_full",client.backupConsent().path("objectBackup").path("state").asText());

        // another account signs in on this desktop; its cloud space is not full
        when(accountService.accountFingerprintOrNull()).thenReturn("another-account");full.set(false);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(()->{
            client.syncVersionObjectBackups();
            assertEquals("synced",client.backupConsent().path("objectBackup").path("state").asText());
        });
        assertTrue(asked.get()>=2,"the new account is asked at once, not after the old account's hour");
    }

    /** dev-board#2240 review F2: a history deletion that failed before the pause is still sent while paused. */
    @Test
    void aPendingHistoryDeletionIsSentWhileBackupIsPausedForQuota() throws Exception {
        server.createContext("/api/mobile/backup-consent", ex -> respond(ex,200,"{\"enabled\":true,\"subscriptionActive\":true}"));
        byte[] bytes={9,8,7};String hash=java.util.HexFormat.of().formatHex(digest(bytes));
        var objects=mock(com.checkba.version.objects.LocalVersionObjectStore.class);
        when(objects.list(42L)).thenReturn(List.of(new com.checkba.version.objects.LocalVersionObjectStore.ObjectRef(hash,bytes.length)));
        when(objects.pendingCloudPurges()).thenReturn(List.of(7L));
        AtomicInteger deletes=new AtomicInteger();AtomicInteger asked=new AtomicInteger();
        server.createContext("/api/mobile/backup/version-objects", ex->{
            if(ex.getRequestMethod().equals("DELETE")) {
                // the first deletion fails (network), later ones are taken
                if(deletes.incrementAndGet()==1) respond(ex,500,"{}"); else respond(ex,200,"{\"pendingDeletion\":1}");
                return;
            }
            asked.incrementAndGet();
            respond(ex,200,"{\"code\":1,\"reason\":\"QUOTA_FULL\",\"usedBytes\":3221225470,\"quotaBytes\":3221225472,\"message\":\"x\"}");
        });
        var client=service();org.springframework.test.util.ReflectionTestUtils.setField(client,"versionObjectStore",objects);
        client.syncVersionObjectBackups(); // deletion fails, upload refused: paused with the marker still pending
        assertEquals(1,deletes.get());assertEquals(1,asked.get());
        client.syncVersionObjectBackups(); // paused, but the deletion is sent again
        assertEquals(2,deletes.get(),"the pending deletion is retried during the pause");
        assertEquals(1,asked.get(),"no upload while paused");
        verify(objects).clearCloudPurge(7L);
    }

    /** dev-board#2240: a full cloud space is asked once, shown with its reason, and asked again only when something changed. */
    @Test
    void fullCloudSpacePausesBackupUntilSomethingChanges() throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> consent=new java.util.concurrent.atomic.AtomicReference<>("{\"enabled\":true,\"subscriptionActive\":true}");
        server.createContext("/api/mobile/backup-consent", ex -> respond(ex,200,consent.get()));
        byte[] bytes={9,8,7};String hash=java.util.HexFormat.of().formatHex(digest(bytes));
        var objects=mock(com.checkba.version.objects.LocalVersionObjectStore.class);
        when(objects.list(42L)).thenReturn(List.of(new com.checkba.version.objects.LocalVersionObjectStore.ObjectRef(hash,bytes.length)));
        List<Long> purges=new ArrayList<>();
        when(objects.pendingCloudPurges()).thenAnswer(i->List.copyOf(purges));
        doAnswer(i->{purges.clear();return null;}).when(objects).clearCloudPurge(anyLong());
        AtomicInteger asked=new AtomicInteger();var full=new java.util.concurrent.atomic.AtomicBoolean(true);
        server.createContext("/api/mobile/backup/version-objects", ex->{
            if(ex.getRequestMethod().equals("DELETE")) {respond(ex,200,"{\"pendingDeletion\":1}");return;}
            asked.incrementAndGet();
            respond(ex,200,full.get() ? "{\"code\":1,\"reason\":\"QUOTA_FULL\",\"usedBytes\":3221225470,\"quotaBytes\":3221225472,\"message\":\"x\"}"
                    : "{\"parts\":[],\"complete\":true,\"sha256\":\""+hash+"\",\"size\":3}");
        });
        var client=service();org.springframework.test.util.ReflectionTestUtils.setField(client,"versionObjectStore",objects);

        for(int i=0;i<10;i++) client.syncVersionObjectBackups();
        assertEquals(1,asked.get(),"ten minutes of checks, one refused request");
        var status=client.backupConsent().path("objectBackup");
        assertEquals("quota_full",status.path("state").asText());
        assertTrue(status.path("lastError").asText().contains("3 GB"),status.toString());

        consent.set("{\"enabled\":true,\"subscriptionActive\":true,\"cloudAccess\":{\"canWrite\":true,\"epoch\":2}}");
        client.syncVersionObjectBackups();client.syncVersionObjectBackups();
        assertEquals(2,asked.get(),"a plan or access change is tried once");

        purges.add(7L);
        client.syncVersionObjectBackups();
        assertEquals(3,asked.get(),"deleting history is tried at once");
        Object pause=org.springframework.test.util.ReflectionTestUtils.getField(client,"quotaPause");
        long wait=((MobileRelayClientService.QuotaPause)pause).untilMillis()-System.currentTimeMillis();
        assertTrue(wait<=MobileRelayClientService.QUOTA_RECHECK_MS,"the cloud still deletes: ask again soon, not in an hour");

        full.set(false);
        client.backupConsent(true);
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(()->{
            client.syncVersionObjectBackups();
            assertEquals("synced",client.backupConsent().path("objectBackup").path("state").asText());
        });
        verify(objects,never()).importObject(anyLong(),any(),any());
    }

    @Test
    void versionObjectWorkerResumesPartsAndReportsVerifiedCompletion() throws Exception {
        server.createContext("/api/mobile/backup-consent", ex -> respond(ex,200,"{\"enabled\":true,\"subscriptionActive\":true}"));
        byte[] bytes=new byte[(int)MobileVersionObjectService.PART_BYTES+3];new java.util.Random(8).nextBytes(bytes);
        String hash=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        var objects=mock(com.checkba.version.objects.LocalVersionObjectStore.class);
        when(objects.list(42L)).thenReturn(List.of(new com.checkba.version.objects.LocalVersionObjectStore.ObjectRef(hash,bytes.length)));
        when(objects.open(42L,hash)).thenAnswer(inv->new java.io.ByteArrayInputStream(bytes));
        AtomicInteger attempts=new AtomicInteger();List<Integer> uploaded=new ArrayList<>();AtomicInteger complete=new AtomicInteger();
        server.createContext("/api/mobile/backup/version-objects/", ex->{
            String path=ex.getRequestURI().getPath();
            if(ex.getRequestMethod().equals("GET")) respond(ex,200,"{\"parts\":[0],\"complete\":false}");
            else if(path.endsWith("/complete")){complete.incrementAndGet();respond(ex,200,"{\"complete\":true,\"sha256\":\""+hash+"\"}");}
            else {
                assertTrue(path.endsWith("/parts/1"));byte[] part=ex.getRequestBody().readAllBytes();
                assertArrayEquals(java.util.Arrays.copyOfRange(bytes,bytes.length-3,bytes.length),part);
                uploaded.add(1);
                if(attempts.getAndIncrement()==0) respond(ex,503,"offline");
                else {
                    String partHash=java.util.HexFormat.of().formatHex(digest(part));
                    respond(ex,200,"{\"sha256\":\""+partHash+"\",\"size\":3}");
                }
            }
        });
        var client=service();org.springframework.test.util.ReflectionTestUtils.setField(client,"versionObjectStore",objects);
        client.syncVersionObjectBackups();assertEquals(0,complete.get());
        assertEquals("pending",client.backupConsent().path("objectBackup").path("state").asText());
        client.syncVersionObjectBackups();assertEquals(List.of(1,1),uploaded);assertEquals(1,complete.get());
        assertEquals("synced",client.backupConsent().path("objectBackup").path("state").asText());
        verify(objects,never()).importObject(anyLong(),any(),any());
    }

    private static byte[] digest(byte[] bytes) {
        try{return java.security.MessageDigest.getInstance("SHA-256").digest(bytes);}
        catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }

    @Test
    void versionObjectWorkerKeepsLocalObjectsAndExplainsQuotaOrOldServer() throws Exception {
        server.createContext("/api/mobile/backup-consent", ex -> respond(ex,200,"{\"enabled\":true,\"subscriptionActive\":true}"));
        byte[] bytes={1,2};String hash=java.util.HexFormat.of().formatHex(digest(bytes));
        var objects=mock(com.checkba.version.objects.LocalVersionObjectStore.class);
        when(objects.list(42L)).thenReturn(List.of(new com.checkba.version.objects.LocalVersionObjectStore.ObjectRef(hash,2)));
        when(objects.open(42L,hash)).thenAnswer(inv->new java.io.ByteArrayInputStream(bytes));
        AtomicInteger mode=new AtomicInteger();
        server.createContext("/api/mobile/backup/version-objects/", ex->{
            if(mode.get()==1) respond(ex,404,"not found");
            else if(ex.getRequestMethod().equals("GET")) respond(ex,200,"{\"parts\":[],\"complete\":false}");
            else respond(ex,200,"{\"code\":1,\"message\":\"持久云空间不足\"}");
        });
        var client=service();org.springframework.test.util.ReflectionTestUtils.setField(client,"versionObjectStore",objects);
        client.syncVersionObjectBackups();var status=client.backupConsent().path("objectBackup");
        assertEquals("pending",status.path("state").asText());assertTrue(status.path("lastError").asText().contains("空间不足"));
        mode.set(1);client.syncVersionObjectBackups();assertTrue(client.backupConsent().path("objectBackup").path("lastError").asText().contains("暂不支持"));
        verify(objects,never()).importObject(anyLong(),any(),any());
    }

    @Test
    void versionObjectAccountChangeBeforeContentRequestStopsUpload() throws Exception {
        server.createContext("/api/mobile/backup-consent", ex -> respond(ex,200,"{\"enabled\":true,\"subscriptionActive\":true}"));
        var objects=mock(com.checkba.version.objects.LocalVersionObjectStore.class);
        when(objects.list(42L)).thenReturn(List.of(new com.checkba.version.objects.LocalVersionObjectStore.ObjectRef("a".repeat(64),2)));
        AtomicInteger uploads=new AtomicInteger();
        server.createContext("/api/mobile/backup/version-objects/", ex->{
            if(ex.getRequestMethod().equals("GET")) {when(accountService.accountFingerprintOrNull()).thenReturn("changed");respond(ex,200,"{\"parts\":[]}");}
            else {uploads.incrementAndGet();respond(ex,200,"{}");}
        });
        var client=service();org.springframework.test.util.ReflectionTestUtils.setField(client,"versionObjectStore",objects);
        client.syncVersionObjectBackups();assertEquals(0,uploads.get());verify(objects,never()).open(anyLong(),anyString());
    }

    @Test
    void versionObjectRevokedAfterStatusDoesNotOpenOrUploadSnapshot() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean enabled=new java.util.concurrent.atomic.AtomicBoolean(true);
        server.createContext("/api/mobile/backup-consent", ex -> respond(ex,200,"{\"enabled\":"+enabled.get()+",\"subscriptionActive\":true}"));
        var objects=mock(com.checkba.version.objects.LocalVersionObjectStore.class);
        when(objects.list(42L)).thenReturn(List.of(new com.checkba.version.objects.LocalVersionObjectStore.ObjectRef("a".repeat(64),2)));
        AtomicInteger uploads=new AtomicInteger();
        server.createContext("/api/mobile/backup/version-objects/", ex->{
            if(ex.getRequestMethod().equals("GET")){enabled.set(false);respond(ex,200,"{\"parts\":[]}");}
            else {uploads.incrementAndGet();respond(ex,200,"{}");}
        });
        var client=service();org.springframework.test.util.ReflectionTestUtils.setField(client,"versionObjectStore",objects);
        client.syncVersionObjectBackups();assertEquals(0,uploads.get());verify(objects,never()).open(anyLong(),anyString());
        assertEquals("disabled",client.backupConsent().path("objectBackup").path("state").asText());
    }

    @Test
    void versionObjectBackupRoundTripRestoresVerifiedBytesAndRejectsCorruption() throws Exception {
        server.createContext("/api/mobile/backup-consent", ex -> respond(ex,200,"{\"enabled\":true,\"subscriptionActive\":true}"));
        var resolver=mock(com.checkba.storage.ProjectStorageResolver.class);
        when(resolver.globalRoot()).thenReturn(stateDir.resolve("version-storage"));
        var store=new com.checkba.version.objects.LocalVersionObjectStore(resolver);
        byte[] original="immutable synthetic audio snapshot".getBytes(StandardCharsets.UTF_8);
        var ref=store.put(42L,new java.io.ByteArrayInputStream(original));
        java.util.concurrent.atomic.AtomicReference<byte[]> remote=new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicBoolean complete=new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicBoolean corrupt=new java.util.concurrent.atomic.AtomicBoolean();
        server.createContext("/api/mobile/backup/version-objects/", ex->{
            String path=ex.getRequestURI().getPath();
            if(path.endsWith("/parts/0") && ex.getRequestMethod().equals("PUT")) {
                byte[] bytes=ex.getRequestBody().readAllBytes();remote.set(bytes);
                respond(ex,200,"{\"sha256\":\""+java.util.HexFormat.of().formatHex(digest(bytes))+"\",\"size\":"+bytes.length+"}");
            } else if(path.endsWith("/complete")) {
                complete.set(true);respond(ex,200,"{\"complete\":true,\"sha256\":\""+ref.sha256()+"\"}");
            } else if(path.endsWith("/parts/0")) {
                byte[] bytes=remote.get().clone();if(corrupt.get())bytes[0]^=1;
                ex.getResponseHeaders().add("Content-Type","application/octet-stream");
                ex.sendResponseHeaders(200,bytes.length);try(var output=ex.getResponseBody()){output.write(bytes);}ex.close();
            } else respond(ex,200,"{\"parts\":[],\"complete\":"+complete.get()+",\"sha256\":\""+ref.sha256()+"\",\"size\":"+ref.size()+"}");
        });
        var client=service();org.springframework.test.util.ReflectionTestUtils.setField(client,"versionObjectStore",store);
        client.syncVersionObjectBackups();assertArrayEquals(original,remote.get());assertTrue(complete.get());
        java.nio.file.Files.delete(store.path(42L,ref.sha256()));corrupt.set(true);
        assertThrows(IOException.class,()->client.restoreVersionObject(42L,ref));
        assertFalse(java.nio.file.Files.exists(store.path(42L,ref.sha256())));
        corrupt.set(false);client.restoreVersionObject(42L,ref);
        try(var input=store.open(42L,ref.sha256())){assertArrayEquals(original,input.readAllBytes());}
        assertThrows(IllegalArgumentException.class,()->client.restoreVersionObject(999L,ref));
    }

    // ==================== 历史大文件分块直连（dev-board#2939） ====================

    private static final String DIRECT_HOST = "files-dl.acmedesk.example";

    /** 云端、对象存储与桌面端：对象已备份完成，本机的那份已删。对象存储用同一个本机端口顶替，地址本身照真的核。 */
    private final class DirectRig {
        final byte[] original;
        final com.checkba.version.objects.LocalVersionObjectStore store;
        final com.checkba.version.objects.LocalVersionObjectStore.ObjectRef ref;
        final MobileRelayClientService client;
        final AtomicInteger asked = new AtomicInteger(), relayed = new AtomicInteger(), partFiles = new AtomicInteger();
        volatile boolean tempFull;
        final List<com.sun.net.httpserver.Headers> bucketRequests = new CopyOnWriteArrayList<>();
        final AtomicLong now = new AtomicLong(1_000);
        volatile int offerStatus = 200;
        volatile boolean offered = true;
        volatile java.util.function.IntPredicate corrupt = index -> false;
        volatile Runnable beforeBucketAnswers = () -> { };

        private static int partNumber(String text) {
            try {
                return Integer.parseInt(text);
            } catch (NumberFormatException notANumber) {
                throw new AssertionError("请求的分块编号不是数字: " + text, notANumber);
            }
        }

        DirectRig(int size) throws Exception {
            original = new byte[size];
            new java.util.Random(7).nextBytes(original);
            var resolver = mock(com.checkba.storage.ProjectStorageResolver.class);
            when(resolver.globalRoot()).thenReturn(stateDir.resolve("version-storage"));
            store = new com.checkba.version.objects.LocalVersionObjectStore(resolver);
            ref = store.put(42L, new java.io.ByteArrayInputStream(original));
            server.createContext("/api/mobile/backup/version-objects/", ex -> {
                String path = ex.getRequestURI().getPath();
                if (path.endsWith("/direct")) {
                    asked.incrementAndGet();
                    int index = partNumber(path.split("/parts/")[1].split("/")[0]);
                    byte[] part = part(index);
                    respond(ex, offerStatus, offered ? "{\"direct\":true,\"url\":\"https://" + DIRECT_HOST + "/bucket/" + index
                            + "?x-oss-signature=SYNTHETIC-SIGNATURE\",\"size\":" + part.length + ",\"sha256\":\""
                            + java.util.HexFormat.of().formatHex(digest(part)) + "\"}" : "{\"direct\":false}");
                } else if (path.contains("/parts/")) {
                    relayed.incrementAndGet();
                    bytes(ex, part(partNumber(path.split("/parts/")[1])));
                } else respond(ex, 200, "{\"complete\":true,\"sha256\":\"" + ref.sha256() + "\",\"size\":" + ref.size() + "}");
            });
            server.createContext("/bucket/", ex -> {
                bucketRequests.add(ex.getRequestHeaders());
                beforeBucketAnswers.run();
                int index = partNumber(ex.getRequestURI().getPath().substring("/bucket/".length()));
                byte[] part = part(index);
                if (corrupt.test(index)) part[part.length - 1] ^= 1;
                bytes(ex, part);
            });
            client = service();
            org.springframework.test.util.ReflectionTestUtils.setField(client, "versionObjectStore", store);
            org.springframework.test.util.ReflectionTestUtils.setField(client, "directDownloads", new DirectDownloader(now::get) {
                @Override java.net.URI address(String url, java.util.Collection<String> hosts) throws java.io.IOException {
                    var real = super.address(url, hosts);
                    return java.net.URI.create(baseUrl + real.getRawPath() + "?" + real.getRawQuery());
                }

                @Override java.nio.file.Path newPart() throws java.io.IOException {
                    if (tempFull) throw new java.io.IOException("No space left on device");
                    partFiles.incrementAndGet();
                    return super.newPart();
                }
            });
        }

        private byte[] part(int index) {
            int start = (int) (index * MobileVersionObjectService.PART_BYTES);
            return java.util.Arrays.copyOfRange(original, start, (int) Math.min(original.length, start + MobileVersionObjectService.PART_BYTES));
        }

        private void bytes(com.sun.net.httpserver.HttpExchange ex, byte[] part) throws java.io.IOException {
            ex.getResponseHeaders().add("Content-Type", "application/octet-stream");
            ex.sendResponseHeaders(200, part.length);
            try (OutputStream out = ex.getResponseBody()) { out.write(part); }
            ex.close();
        }

        void restore() throws Exception {
            java.nio.file.Files.deleteIfExists(store.path(42L, ref.sha256()));
            client.restoreVersionObject(42L, ref);
            try (var input = store.open(42L, ref.sha256())) { assertArrayEquals(original, input.readAllBytes()); }
        }
    }

    private static void withDirectHost(com.checkba.brand.BrandTestSupport.Code code) throws Exception {
        com.checkba.brand.BrandTestSupport.withChange("acme", brand -> ((com.fasterxml.jackson.databind.node.ObjectNode)
                brand.at("/sites/cn/hosts")).putArray("fileDownloads").add(DIRECT_HOST), code);
    }

    @Test
    void versionObjectDirectMixesGoodDirectPartsWithServerPartsAndSendsNoCredentials() throws Exception {
        withDirectHost(() -> {
            var rig = new DirectRig((int) MobileVersionObjectService.PART_BYTES + 7);
            rig.restore();
            assertEquals(2, rig.bucketRequests.size());
            assertEquals(0, rig.relayed.get(), "两块都直接取到，不再经服务器");
            for (var headers : rig.bucketRequests) for (String name : List.of("X-Session-Id", "Authorization", "Cookie", "X-Cloud-Epoch", "Referer")) {
                assertFalse(headers.containsKey(name), name);
            }
            rig.corrupt = index -> index == 0;
            try (var logs = new com.checkba.util.CapturedLogs(MobileRelayClientService.class.getName())) {
                rig.restore();
                assertTrue(logs.text().contains("Direct download"), logs.text());
                assertFalse(logs.text().contains("SYNTHETIC-SIGNATURE") || logs.text().contains(DIRECT_HOST), logs.text());
            }
            assertEquals(1, rig.relayed.get(), "只有坏的那一块经服务器重取");
        });
    }

    @Test
    void versionObjectDirectStopsAfterThreeFailuresAndResumesHalfAnHourLater() throws Exception {
        withDirectHost(() -> {
            var rig = new DirectRig(40);
            rig.corrupt = index -> true;
            for (int i = 0; i < 5; i++) rig.restore();
            assertEquals(3, rig.asked.get());
            assertEquals(5, rig.relayed.get());
            rig.corrupt = index -> false;
            rig.now.addAndGet(DirectDownloader.PAUSE_MS);
            rig.restore();
            assertEquals(4, rig.asked.get());
            assertEquals(5, rig.relayed.get());
        });
    }

    @Test
    void versionObjectDirectRespectsOldServersAndServersThatDoNotOfferIt() throws Exception {
        withDirectHost(() -> {
            var rig = new DirectRig(40);
            rig.offered = false;
            for (int i = 0; i < 4; i++) rig.restore();
            assertEquals(4, rig.asked.get(), "没给地址不算失败");
            rig.offerStatus = 404;
            for (int i = 0; i < 3; i++) rig.restore();
            assertEquals(5, rig.asked.get(), "旧服务器只问一次");
            assertEquals(7, rig.relayed.get());
            assertEquals(0, rig.bucketRequests.size());
            assertEquals(0, rig.partFiles.get(), "确认可以直连以后才建临时文件");
        });
    }

    @Test
    void versionObjectDirectUsesTheServerWhenItsTemporaryFileCannotBeCreated() throws Exception {
        withDirectHost(() -> {
            var rig = new DirectRig(40);
            rig.tempFull = true;
            rig.restore();
            assertEquals(1, rig.relayed.get());
            assertEquals(0, rig.bucketRequests.size());
        });
    }

    @Test
    void versionObjectDirectNeverContinuesUnderAnotherAccount() throws Exception {
        withDirectHost(() -> {
            var fingerprint = new java.util.concurrent.atomic.AtomicReference<>("fp-1234");
            when(accountService.accountFingerprintOrNull()).thenAnswer(inv -> fingerprint.get());
            var rig = new DirectRig(40);
            rig.beforeBucketAnswers = () -> fingerprint.set("fp-other");
            assertThrows(IllegalArgumentException.class, rig::restore);
            assertEquals(0, rig.relayed.get());
            assertFalse(java.nio.file.Files.exists(rig.store.path(42L, rig.ref.sha256())));
        });
    }

    @Test
    void versionObjectDirectIsNotAskedForWhileTheBrandListsNoHost() throws Exception {
        var rig = new DirectRig(40);
        rig.restore();
        assertEquals(0, rig.asked.get(), "默认品牌的清单是空的：不多发任何请求");
        assertEquals(1, rig.relayed.get());
    }
}
