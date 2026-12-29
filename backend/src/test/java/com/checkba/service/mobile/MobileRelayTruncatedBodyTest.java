// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.LocalProjectService;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.account.AccountService;
import com.checkba.storage.LocalFileStorageService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageProperties;
import com.checkba.storage.StorageServiceFactory;
import com.checkba.version.ProjectRepoService;
import com.checkba.version.WorkSessionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 回执一发，云端就删掉中转区的原件，所以没收全（或多出字节）的一份不能移到位、不能登记、不能回执。
 * 对端用裸套接字：断在哪里、报不报长度都由测试决定。落盘走真的本地存储。
 */
class MobileRelayTruncatedBodyTest {

    private static final String BODY = "0123456789";

    /** 影像、插件文档镜像、跨设备投送：三处各自取件、落盘、回执。 */
    enum Kind { CAPTURE, DOCUMENT, PUSH }

    /** 报了长度、分块、以断开连接表示结束（三种都是合法的 HTTP/1.1 响应）。 */
    enum Framing { LENGTH, CHUNKED, UNTIL_CLOSE }

    private ServerSocket server;
    private AccountService accountService;
    private ProjectRepository projects;
    private ProjectFileService files;
    private LocalIdentityService identity;
    private StorageServiceFactory storages;
    private MobileRelayClientService service;
    @TempDir Path stateDir;
    @TempDir Path storageDir;

    private final List<ProjectFile> tree = new CopyOnWriteArrayList<>();
    private final AtomicInteger downloads = new AtomicInteger();
    private final List<String> acked = new CopyOnWriteArrayList<>();
    private volatile String inbox = "[]";
    private volatile String commands = "[]";
    private volatile byte[] contentResponse;
    private volatile Runnable onDownload = () -> {};

    @BeforeEach
    void setUp() throws Exception {
        server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        daemon(this::serve);

        accountService = mock(AccountService.class);
        when(accountService.currentKeyOrNull()).thenReturn("awdk_test_key");
        when(accountService.accountFingerprintOrNull()).thenReturn("fp-1234");
        when(accountService.connectionSnapshot()).thenReturn(new AccountService.ConnectionSnapshot(
                "https://www.aiworkdeck.com", "awdk_test_key", "fp-1234", 0));
        when(accountService.isCurrentConnection(any())).thenReturn(true);
        identity = mock(LocalIdentityService.class);
        when(identity.localUserId()).thenReturn(7L);
        Project project = new Project();
        project.setId(42L);
        project.setName("测试项目");
        project.setUserId(7L);
        project.setProjectType("BLANK");
        project.setUid("a6651eca-1111-4222-8333-444455556666");
        projects = mock(ProjectRepository.class);
        when(projects.findByUserIdOrderByCreatedAtDesc(7L)).thenReturn(List.of(project));
        when(projects.findById(42L)).thenReturn(Optional.of(project));

        files = mock(ProjectFileService.class);
        when(files.getFilesByParent(anyLong(), any())).thenAnswer(inv -> tree.stream()
                .filter(f -> java.util.Objects.equals(f.getParentId(), inv.getArgument(1))).toList());
        when(files.filesIncludingRecycled(anyLong())).thenAnswer(inv -> landed());
        when(files.createFolder(anyLong(), any(), anyString(), anyLong()))
                .thenAnswer(inv -> node(inv.getArgument(1), inv.getArgument(2), true));
        when(files.createFolderQuietly(anyLong(), any(), anyString(), anyLong()))
                .thenAnswer(inv -> node(inv.getArgument(1), inv.getArgument(2), true));
        when(files.availablePlace(anyLong(), any(), anyString())).thenAnswer(inv ->
                new ProjectFileService.NewFilePlace(inv.getArgument(2), "projects/42/landed/" + inv.getArgument(2)));
        when(files.registerFile(anyLong(), any(), anyString(), anyString(), anyLong(), anyString(), any(), anyLong()))
                .thenAnswer(inv -> register(inv.getArgument(1), inv.getArgument(2), inv.getArgument(4), inv.getArgument(5), inv.getArgument(6)));
        when(files.registerMirroredFile(anyLong(), any(), anyString(), anyString(), anyLong(), any(), anyLong()))
                .thenAnswer(inv -> register(inv.getArgument(1), inv.getArgument(2), inv.getArgument(4), inv.getArgument(5), null));

        StorageProperties props = new StorageProperties();
        props.getLocal().setRootPath(storageDir.toString());
        storages = mock(StorageServiceFactory.class);
        when(storages.getStorageService()).thenReturn(new LocalFileStorageService(new ProjectStorageResolver(props, null)));

        service = new MobileRelayClientService(true, true, "http://127.0.0.1:" + server.getLocalPort(),
                "https://www.aiworkdeck.com", stateDir.toString(), accountService, identity, projects, files, storages,
                mock(ProjectAiMessageService.class), mock(DesktopRefHandler.class));
        LocalProjectService localProjects = mock(LocalProjectService.class);
        when(localProjects.withReconciliationLock(anyLong(), any()))
                .thenAnswer(inv -> ((Supplier<?>) inv.getArgument(1)).get());
        ReflectionTestUtils.setField(service, "localProjects", localProjects);
        ReflectionTestUtils.setField(service, "documentMirror", new DocumentMirrorWriter(storages,
                new WorkSessionService(mock(ProjectRepoService.class), null, null, null, null, null)));
    }

    @AfterEach
    void tearDown() throws Exception {
        service.shutdown();
        server.close();
    }

    static Stream<Arguments> wrongLength() {
        return Stream.of(Kind.values()).flatMap(kind -> Stream.of(Framing.values()).flatMap(framing -> Stream.of(
                // 中途断开
                Arguments.of(kind, framing, "0123", false),
                // 每一段都完整、只是内容本身少了：中间的代理把断掉的上游重新封装时就是这样
                Arguments.of(kind, framing, "0123", true),
                // 多给字节
                Arguments.of(kind, framing, BODY + "EXTRA", true))));
    }

    @ParameterizedTest(name = "{0} {1} sent={2} finished={3}")
    @MethodSource("wrongLength")
    void aBodyOfTheWrongLengthIsNeitherKeptNorAcknowledged(Kind kind, Framing framing, String sent, boolean finished) throws Exception {
        offer(kind, "10");
        contentResponse = response(framing, sent, finished ? sent.length() : BODY.length(), finished);

        service.pollInbox();

        assertEquals(List.of(), acked, "回执会让云端删掉原件");
        assertEquals(List.of(), landed(), "没收对的一份不登记");
        assertEquals(List.of(), storedFiles(), "没收对的一份不留在盘上");
        assertEquals("failed/incomplete", shown(), "用户看得到这一件没取到，原因不是本机空间");

        contentResponse = response(framing, BODY, BODY.length(), true);
        service.pollInbox();

        assertLandedAndAcked();
        assertEquals("saved/", shown());
    }

    /** 一直收不全：第二次起隔 5 分钟、逐次翻倍、最长 6 小时才整份重下一次，其间状态一直看得到。 */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void aFileThatNeverArrivesWholeIsNotDownloadedEveryRound(Kind kind) throws Exception {
        long[] now = {1_000_000};
        service.clock = () -> now[0];
        offer(kind, "10");
        contentResponse = response(Framing.UNTIL_CLOSE, "0123", 4, true);
        service.pollInbox();
        service.pollInbox();
        assertEquals(2, downloads.get());

        for (long minutes : new long[] {5, 10, 20, 40, 80, 160, 320, 360, 360}) {
            int before = downloads.get();
            now[0] += minutes * 60_000 - 1;
            service.pollInbox();
            assertEquals(before, downloads.get(), "还没满 " + minutes + " 分钟");
            assertEquals("failed/incomplete", shown());
            now[0]++;
            service.pollInbox();
            assertEquals(before + 1, downloads.get(), "满 " + minutes + " 分钟");
        }

        int before = downloads.get();
        contentResponse = response(Framing.LENGTH, BODY, BODY.length(), true);
        service.receiveNow();
        for (long end = System.nanoTime() + 5_000_000_000L; acked.isEmpty() && System.nanoTime() < end; ) Thread.sleep(20);
        assertEquals(before + 1, downloads.get(), "点「立即检查」不用等");
        assertLandedAndAcked();
    }

    /** 一直没收全、云端清单里又没有了（过期、被取消）：告诉用户没收下，不悄悄消失，也不再写「稍后重试」。 */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void aFileNoLongerOfferedIsShownAsNotReceived(Kind kind) throws Exception {
        offer(kind, "10");
        contentResponse = response(Framing.UNTIL_CLOSE, "0123", 4, true);
        service.pollInbox();
        assertEquals("failed/incomplete", shown());

        inbox = "[]";
        commands = "[]";
        service.pollInbox();

        assertEquals("failed/gone", shown());
    }

    /** 门铃与热窗口直接取投送命令，不经过收件轮询：这一次运行还没轮询过收件箱、或刚换了账户，也要照样显示。 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aTransferTriggeredByTheDoorbellIsShownToo(boolean accountJustSwitched) throws Exception {
        if (accountJustSwitched) {
            service.pollInbox();
            when(accountService.accountFingerprintOrNull()).thenReturn("fp-5678");
        }
        offer(Kind.PUSH, "10");
        contentResponse = response(Framing.UNTIL_CLOSE, "0123", 4, true);
        service.pollTransferCommands();
        assertEquals("failed/incomplete", shown());

        commands = "[]";
        service.pollTransferCommands();
        assertEquals("failed/gone", shown());
    }

    /** 下载途中换了账户：前一个账户的失败既不显示给后一个账户，也不算进它的等待次数。 */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void aFailureFromThePreviousAccountIsNotCounted(Kind kind) throws Exception {
        service.clock = () -> 1_000_000;
        offer(kind, "10");
        contentResponse = response(Framing.UNTIL_CLOSE, "0123", 4, true);
        onDownload = () -> when(accountService.accountFingerprintOrNull()).thenReturn("fp-5678");
        poll(kind);
        assertEquals("", shown());

        onDownload = () -> {};
        poll(kind);
        assertEquals("failed/incomplete", shown());
        poll(kind);
        assertEquals(3, downloads.get(), "后一个账户第一次没收全，下一轮就重取");
    }

    private void poll(Kind kind) {
        if (kind == Kind.PUSH) service.pollTransferCommands(); else service.pollInbox();
    }

    /** 收件状态里唯一一件的「阶段/原因」。 */
    private String shown() {
        List<?> items = (List<?>) service.receiveStatus("42").get("items");
        assertTrue(items.size() <= 1, items.toString());
        return items.isEmpty() ? "" : ((Map<?, ?>) items.get(0)).get("phase") + "/" + ((Map<?, ?>) items.get(0)).get("message");
    }

    /** 报了 10 字节却多发：多出来的不属于这个响应，HttpClient 只交出前 10 字节，收到的就是完整的一份。 */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void bytesAfterTheDeclaredLengthAreNotPartOfTheFile(Kind kind) throws Exception {
        offer(kind, "10");
        contentResponse = response(Framing.LENGTH, BODY + "EXTRA", BODY.length(), true);

        service.pollInbox();

        assertLandedAndAcked();
    }

    static Stream<Arguments> kindsAndFramings() {
        return Stream.of(Kind.values()).flatMap(kind -> Stream.of(Framing.values()).map(f -> Arguments.of(kind, f)));
    }

    /** 列表没给大小：响应报了长度就按它收；两样都没有就无从判断收全没有，留在云端，不回执。 */
    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("kindsAndFramings")
    void withoutASizeInTheListTheDeclaredLengthDecides(Kind kind, Framing framing) throws Exception {
        for (String missing : new String[] {null, "null"}) {
            offer(kind, missing);
            contentResponse = response(framing, BODY, BODY.length(), true);
            service.pollInbox();
            if (framing == Framing.LENGTH) {
                assertLandedAndAcked();
                return;
            }
            assertEquals(List.of(), acked);
            assertEquals(List.of(), landed());
            assertEquals(List.of(), storedFiles());
        }
    }

    @Test
    void anEmptyFileIsStillReceived() throws Exception {
        offer(Kind.PUSH, "0");
        contentResponse = response(Framing.LENGTH, "", 0, true);

        service.pollInbox();

        assertEquals(1, landed().size());
        assertEquals(1, acked.size());
    }

    private void assertLandedAndAcked() throws IOException {
        assertEquals(1, landed().size());
        assertEquals(BODY.length(), landed().get(0).getFileSize(), "登记的大小是实际收到的字节数，列表没给大小时也一样");
        assertEquals(BODY, Files.readString(storageDir.resolve(landed().get(0).getFilePath())));
        assertEquals(1, storedFiles().size(), storedFiles().toString());
        assertEquals(1, acked.size());
    }

    private void offer(Kind kind, String size) {
        String fileSize = size == null ? "" : ",\"fileSize\":" + size;
        if (kind == Kind.PUSH) {
            commands = "[{\"id\":3,\"kind\":\"PUSH\",\"projectKey\":\"42\",\"fileName\":\"report.docx\"" + fileSize + "}]";
        } else {
            inbox = "[{\"id\":9,\"projectKey\":\"42\",\"clientMediaId\":\"0a1b2c3d-1111-4222-8333-444455556666\","
                    + "\"fileName\":\"" + (kind == Kind.DOCUMENT ? "a.docx\",\"mediaType\":\"document\"" : "a.jpg\",\"mediaType\":\"image\"")
                    + ",\"capturedAt\":\"2026-08-19T21:00:00\",\"createdAt\":\"2026-08-20T09:00:00\"" + fileSize + "}]";
        }
    }

    private List<ProjectFile> landed() {
        return tree.stream().filter(f -> !Boolean.TRUE.equals(f.getIsFolder())).toList();
    }

    /** 项目目录里的全部文件，含临时文件；镜像自己的状态文件在 mirror-previous/ 下，不算。 */
    private List<String> storedFiles() throws IOException {
        Path root = storageDir.resolve("projects");
        if (!Files.exists(root)) return List.of();
        try (Stream<Path> all = Files.walk(root)) {
            return all.filter(Files::isRegularFile).map(p -> root.relativize(p).toString()).toList();
        }
    }

    private ProjectFile register(Long parentId, String name, long size, String path, String meta) {
        ProjectFile f = node(parentId, name, false);
        f.setFileSize(size);
        f.setFilePath(path);
        f.setMetaJson(meta);
        return f;
    }

    private ProjectFile node(Long parentId, String name, boolean folder) {
        ProjectFile f = new ProjectFile();
        f.setId(100L + tree.size());
        f.setProjectId(42L);
        f.setParentId(parentId);
        f.setName(name);
        f.setIsFolder(folder);
        tree.add(f);
        return f;
    }

    // ==================== 对端 ====================

    /** @param finished 分块时写不写结束标记；另两种封装断开就是断开，只看字节数与 declared */
    private static byte[] response(Framing framing, String sent, int declared, boolean finished) {
        String head = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nConnection: close\r\n";
        String text = switch (framing) {
            case LENGTH -> head + "Content-Length: " + declared + "\r\n\r\n" + sent;
            case CHUNKED -> head + "Transfer-Encoding: chunked\r\n\r\n" + Integer.toHexString(sent.length()) + "\r\n" + sent
                    + "\r\n" + (finished ? "0\r\n\r\n" : "");
            case UNTIL_CLOSE -> head + "\r\n" + sent;
        };
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    private static void daemon(Runnable work) {
        Thread thread = new Thread(work, "truncated-body-peer");
        thread.setDaemon(true);
        thread.start();
    }

    private void serve() {
        while (!server.isClosed()) {
            try {
                Socket socket = server.accept();
                daemon(() -> answer(socket));
            } catch (IOException closed) {
                return;
            }
        }
    }

    private void answer(Socket socket) {
        try (socket) {
            InputStream in = socket.getInputStream();
            String request = head(in);
            String path = request.split(" ")[1].replaceAll("\\?.*", "");
            java.util.regex.Matcher length = java.util.regex.Pattern.compile("(?i)\r\ncontent-length: (\\d+)").matcher(request);
            if (length.find()) in.readNBytes(Integer.parseInt(length.group(1)));
            OutputStream out = socket.getOutputStream();
            if (path.endsWith("/content")) {
                downloads.incrementAndGet();
                onDownload.run();
                out.write(contentResponse);
            } else {
                if (path.endsWith("/ack")) acked.add(path);
                String json = switch (path) {
                    case "/api/auth/awdk-login" -> "{\"code\":0,\"data\":{\"token\":\"awdt_test_token\",\"userId\":3,\"username\":\"awd_x\"}}";
                    case "/api/mobile/inbox" -> inbox;
                    case "/api/mobile/transfer/commands" -> "{\"code\":0,\"hot\":false,\"commands\":" + commands + "}";
                    case "/api/mobile/conversations/sync" -> "[]";
                    default -> "{\"code\":0}";
                };
                byte[] body = json.getBytes(StandardCharsets.UTF_8);
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\nContent-Length: "
                        + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                out.write(body);
            }
            out.flush();
            // 先半关再等对方关：直接 close 时没读完的数据会让对端收到 RST，测的就不是「正常断开」了
            socket.shutdownOutput();
            socket.setSoTimeout(2000);
            in.transferTo(OutputStream.nullOutputStream());
        } catch (IOException | NumberFormatException ignored) {
            // 客户端发现长度不对，先关了连接
        }
    }

    private static String head(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        for (int b; !head.toString(StandardCharsets.US_ASCII).endsWith("\r\n\r\n") && (b = in.read()) >= 0; ) head.write(b);
        return head.toString(StandardCharsets.US_ASCII);
    }
}
