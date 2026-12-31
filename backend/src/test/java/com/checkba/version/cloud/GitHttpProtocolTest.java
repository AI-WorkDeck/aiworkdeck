// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.cloud;

import com.checkba.model.entity.User;
import com.checkba.repository.UserRepository;
import com.checkba.service.DeviceTokenService;
import com.checkba.service.UserService;
import com.checkba.version.ProjectRepoService;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 对内嵌 smart HTTP 端点做真实 JGit 客户端克隆/推送。
 * 必须 desktop profile：默认 profile 连本机 Postgres，CI 必挂（v1 已知地雷）。
 */
// security.local-mode=false：保持本测试写作时的登录会话语义，并避免 local-mode 的
// LocalIdentityService 静态注册泄漏到同 JVM 后续测试（desktop profile 现默认开启 local-mode）。
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"security.local-mode=false"})
@ActiveProfiles("desktop")
class GitHttpProtocolTest {

    static Path root;

    // 供 @DynamicPropertySource 复用的固定库名——lambda 里如果现算 System.nanoTime()，
    // Spring 每次取值都会重新求值，可能出现 schema 建在一个实例、查询打到另一个同名不同库的
    // h2:mem 实例上（h2:mem 按名字区分库）。这里在类初始化时只算一次，保证全程同一个库。
    private static final String DB_URL = "jdbc:h2:mem:git-http-test-" + System.nanoTime()
            + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE";

    @DynamicPropertySource
    static void storageRoot(DynamicPropertyRegistry registry) throws Exception {
        root = Files.createTempDirectory("git-http-test");
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
        // Task 3 新增：鉴权矩阵要落库真实 User/Project 行。默认 desktop profile 的数据源指向
        // 开发者本机 ~/.aiworkdeck/local.mv.db（真实桌面数据！），不隔离会用测试数据覆盖真实项目行
        // （曾实测踩过：id=8/9 恰好命中本机已有项目，被测试静默改名）。这里换成进程内隔离的 H2。
        registry.add("spring.datasource.url", () -> DB_URL);
    }

    @LocalServerPort
    int port;

    @Autowired
    ProjectRepoService repoService;

    @Autowired
    GitHttpController gitController;

    @Autowired
    com.checkba.version.WorkSessionService sessionService;

    @Autowired
    UserRepository userRepository;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    DeviceTokenService deviceTokenService;

    private final Map<Long, String> tokenByProject = new HashMap<>();

    private String remoteUrl(long projectId) {
        return "http://localhost:" + port + "/git/" + projectId + ".git";
    }

    private void seedProject(long projectId) throws Exception {
        Files.createDirectories(root.resolve("projects/" + projectId));
        Files.writeString(root.resolve("projects/" + projectId + "/合同.txt"), "初稿");
        repoService.init(projectId, "陆知微", "lawyer@example.test");
        seedMembership(projectId);
    }

    /**
     * 只建鉴权矩阵所需的 User/Project/令牌，不初始化 git 仓库——用于测试"已认证但仓库未初始化"的 404。
     * Project.id 是 @GeneratedValue(IDENTITY)：走 JpaRepository.save() 时 Hibernate 无视手动
     * setId() 的值、坚持插入时自增分配，导致行的真实主键跟 git URL 里的 projectId 对不上、
     * 鉴权矩阵永远查不到项目（实测踩过）。这里直接 JDBC 插入指定主键绕开该限制。
     */
    private void seedMembership(long projectId) {
        String username = "git_user_" + projectId;
        User user = new User();
        user.setUsername(username);
        user.setDisplayName(username);
        user.setPassword(UserService.encodePassword("x"));
        user = userRepository.save(user);

        jdbcTemplate.update(
                "insert into project (id, name, project_type, listed_company_name, target_company_name, user_id) "
                        + "values (?, ?, ?, ?, ?, ?)",
                projectId, "git-http-test-" + projectId, "BLANK", "", "", user.getId());

        tokenByProject.put(projectId,
                deviceTokenService.issue(user.getId(), "git-http-test").plaintext());
    }

    /** 请求体必须先读完再持 repoLock：首次读取时让另一线程抢同一把锁，抢不到就说明读取方正握着它。 */
    @Test
    void receivePackReadsBodyBeforeTakingTheProjectLock() throws Exception {
        seedProject(19L);
        java.util.concurrent.atomic.AtomicBoolean lockHeldDuringRead = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicBoolean probed = new java.util.concurrent.atomic.AtomicBoolean();
        byte[] flush = "0000".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        var in = new java.io.ByteArrayInputStream(flush);
        var request = new org.springframework.mock.web.MockHttpServletRequest() {
            @Override
            public jakarta.servlet.ServletInputStream getInputStream() {
                return new jakarta.servlet.ServletInputStream() {
                    @Override public boolean isFinished() { return in.available() == 0; }
                    @Override public boolean isReady() { return true; }
                    @Override public void setReadListener(jakarta.servlet.ReadListener listener) { }
                    @Override public int read() {
                        if (probed.compareAndSet(false, true)) {
                            var acquired = new java.util.concurrent.CountDownLatch(1);
                            Thread probe = new Thread(() -> sessionService.runLocked(19L, acquired::countDown));
                            probe.setDaemon(true);
                            probe.start();
                            try {
                                lockHeldDuringRead.set(!acquired.await(1, java.util.concurrent.TimeUnit.SECONDS));
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        return in.read();
                    }
                };
            }
        };
        request.setMethod("POST");
        request.addHeader("Authorization", "Basic " + java.util.Base64.getEncoder().encodeToString(
                ("git_user:" + tokenByProject.get(19L)).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        gitController.receivePack("19", request, new org.springframework.mock.web.MockHttpServletResponse());

        assertTrue(probed.get(), "请求体应当被读取过");
        assertFalse(lockHeldDuringRead.get(), "读取网络请求体时不该持有项目 repoLock");
    }

    @Test
    void cloneOverHttpGetsSeedContent(@TempDir Path clientDir) throws Exception {
        seedProject(7L);
        try (Git client = Git.cloneRepository()
                .setURI(remoteUrl(7L))
                .setDirectory(clientDir.toFile())
                .setCredentialsProvider(
                        new UsernamePasswordCredentialsProvider("git_user", tokenByProject.get(7L)))
                .call()) {
            assertEquals("初稿", Files.readString(clientDir.resolve("合同.txt")));
        }
    }

    @Test
    void pushOverHttpAdvancesServerMaster(@TempDir Path clientDir) throws Exception {
        seedProject(8L);
        try (Git client = Git.cloneRepository()
                .setURI(remoteUrl(8L))
                .setDirectory(clientDir.toFile())
                .setCredentialsProvider(
                        new UsernamePasswordCredentialsProvider("git_user", tokenByProject.get(8L)))
                .call()) {
            Files.writeString(clientDir.resolve("合同.txt"), "第二稿");
            client.add().addFilepattern(".").call();
            client.commit().setMessage("修改").setAuthor("客户端", "c@example.com").call();
            client.push()
                    .setRemote("origin")
                    .setRefSpecs(new RefSpec("refs/heads/master:refs/heads/master"))
                    .setCredentialsProvider(
                            new UsernamePasswordCredentialsProvider("git_user", tokenByProject.get(8L)))
                    .call();
            ObjectId clientHead = client.getRepository().resolve("master");
            assertEquals(clientHead.getName(), repoService.resolveRef(8L, "master"));
        }
    }

    @Test
    void unknownProjectReturns404(@TempDir Path clientDir) throws Exception {
        // 只建鉴权矩阵（认证/权限均通过），但不 repoService.init——测的是仓库未初始化的 404，
        // 不是鉴权失败；鉴权检查现在排在 isInitialized 前面，没有合法凭据永远拿不到 404。
        seedMembership(999L);
        Exception e = assertThrows(Exception.class, () -> Git.cloneRepository()
                .setURI(remoteUrl(999L))
                .setDirectory(clientDir.toFile())
                .setCredentialsProvider(
                        new UsernamePasswordCredentialsProvider("git_user", tokenByProject.get(999L)))
                .call());
        // JGit 6.9 的 CloneCommand 把 fetch 阶段的 TransportException 包成
        // InvalidRemoteException，顶层 message 固定是 "Invalid remote: origin"，
        // 真正的 404 信息在 cause 里（如 "... not found"）——查全链而不是只查顶层。
        String chain = e.getMessage() + " " + (e.getCause() == null ? "" : e.getCause().getMessage());
        assertTrue(chain.contains("404") || chain.contains("not found") || chain.contains("无法"));
    }

    @Test
    void wrongTokenIsRejected(@TempDir Path clientDir) throws Exception {
        seedProject(9L);
        Exception e = assertThrows(Exception.class, () -> Git.cloneRepository()
                .setURI(remoteUrl(9L))
                .setDirectory(clientDir.toFile())
                .setCredentialsProvider(new UsernamePasswordCredentialsProvider("u", "awdt_bad"))
                .call());
        assertTrue(e.getMessage().contains("not authorized")
                || e.getMessage().contains("401") || e.getMessage().contains("403"));
    }

    @Test
    void objectsMustArriveBeforeRefsAndCloneRestoresCompleteMedia(@TempDir Path machines) throws Exception {
        long remote = 72001L;
        seedMembership(remote);
        repoService.initEmptyForReceive(remote);
        ProjectRepoService sender = isolated(machines.resolve("sender"));
        Files.createDirectories(sender.workTree(1));
        Path media = sender.workTree(1).resolve("录音.mp4");
        // Cross the 32 MiB HTTP boundary without retaining the full file in memory.
        try (var out = Files.newOutputStream(media)) {
            byte[] block = new byte[64 * 1024];
            new java.util.Random(17).nextBytes(block);
            for (int i = 0; i < 513; i++) out.write(block);
        }
        Files.writeString(sender.workTree(1).resolve("说明.txt"), "小文档仍在版本库中");
        sender.init(1, "Synthetic sender", "test@example.com");
        sender.setRemoteOrigin(1, remoteUrl(remote));
        String token = tokenByProject.get(remote);
        var rejected = sender.pushMainlineToOrigin(1, "test", token);
        assertFalse(rejected.pushed(), "Receiving only Git pointers must never publish an incomplete version");
        assertNull(repoService.resolveRef(remote, "master"));

        var provider = org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
        var consent = org.mockito.Mockito.mock(com.checkba.service.mobile.MobileRelayClientService.class);
        org.mockito.Mockito.when(provider.getIfAvailable()).thenReturn(consent);
        var sync = new ProjectObjectSyncService(sender, provider, new com.fasterxml.jackson.databind.ObjectMapper());
        sync.upload(1, remoteUrl(remote), "test", token);
        assertTrue(sender.pushMainlineToOrigin(1, "test", token).pushed());
        var ref = sender.objects().list(1).get(0);
        repoService.objects().verify(remote, ref);

        ProjectRepoService receiver = isolated(machines.resolve("receiver"));
        var receive = new ProjectObjectSyncService(receiver, provider, new com.fasterxml.jackson.databind.ObjectMapper());
        receiver.cloneFromRemote(2, remoteUrl(remote), "test", token,
                () -> receive.download(2, remoteUrl(remote), "test", token, "HEAD"));
        assertEquals(-1, Files.mismatch(media, receiver.workTree(2).resolve("录音.mp4")));
        assertEquals("小文档仍在版本库中", Files.readString(receiver.workTree(2).resolve("说明.txt")));
        assertTrue(receiver.pendingChanges(2).isEmpty());
        org.mockito.Mockito.verify(consent, org.mockito.Mockito.atLeastOnce()).requireVersionObjectCloudConsent();

        // C12b: a colleague without cloud backup edits text on a case whose history already holds the
        // uploaded object. Nothing new needs uploading, so submitting must not ask for their consent.
        var colleagueProvider = org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
        var noBackup = org.mockito.Mockito.mock(com.checkba.service.mobile.MobileRelayClientService.class);
        org.mockito.Mockito.doThrow(com.checkba.version.VersionException.userFacing("backup off"))
                .when(noBackup).requireVersionObjectCloudConsent();
        org.mockito.Mockito.when(colleagueProvider.getIfAvailable()).thenReturn(noBackup);
        var colleague = new ProjectObjectSyncService(receiver, colleagueProvider, new com.fasterxml.jackson.databind.ObjectMapper());
        Files.writeString(receiver.workTree(2).resolve("说明.txt"), "同事改了一行");
        assertNotNull(receiver.commitAll(2, "edit", "auto", null, "Synthetic colleague", "colleague@example.test"));
        colleague.upload(2, remoteUrl(remote), "test", token);
        // The server may autosave its own worktree right before accepting a push (dockDirtyMainlineForReceive),
        // so the first push can be non-fast-forward. The real client then integrates and re-pushes
        // (CloudSyncUploadRepushTest); do the same here. Consent is what this case is about.
        var pushed = receiver.pushMainlineToOrigin(2, "test", token);
        if (!pushed.pushed()) {
            try (var repo = receiver.open(2); Git git = new Git(repo)) {
                var credentials = new UsernamePasswordCredentialsProvider("test", token);
                git.fetch().setRemote("origin").setCredentialsProvider(credentials).call();
                var merge = git.merge().include(repo.resolve("refs/remotes/origin/master"))
                        .setMessage("integrate").call();
                assertTrue(merge.getMergeStatus().isSuccessful(), String.valueOf(merge.getMergeStatus()));
            }
            colleague.upload(2, remoteUrl(remote), "test", token);
            pushed = receiver.pushMainlineToOrigin(2, "test", token);
        }
        assertTrue(pushed.pushed(), pushed.message());
        org.mockito.Mockito.verify(noBackup, org.mockito.Mockito.never()).requireVersionObjectCloudConsent();

        // C12: a new large object within the free allowance (50 MB/file) goes up free with backup off.
        try (var out = Files.newOutputStream(receiver.workTree(2).resolve("新录音.mp4"))) {
            byte[] block = new byte[64 * 1024];
            new java.util.Random(29).nextBytes(block);
            for (int i = 0; i < 513; i++) out.write(block);
        }
        assertNotNull(receiver.commitAll(2, "media", "auto", null, "Synthetic colleague", "colleague@example.test"));
        colleague.upload(2, remoteUrl(remote), "test", token);
        assertEquals(2, repoService.objects().list(remote).size(), "shared free, no backup needed");

        // Access is project scoped, even when another account knows the exact object digest.
        seedMembership(72002L);
        String auth = java.util.Base64.getEncoder().encodeToString(("test:" + tokenByProject.get(72002L))
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(remoteUrl(remote)
                + "/awd-objects/" + ref.sha256() + "?size=" + ref.size()))
                .header("Authorization", "Basic " + auth).GET().build();
        assertEquals(403, java.net.http.HttpClient.newHttpClient().send(request,
                java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode());
    }

    /** A project memory repository takes notes of the project and turns away notes kept for one conversation. */
    @Test
    void projectMemoryRepositoryTurnsAwayNotesOfOneConversation(@TempDir Path dir) throws Exception {
        seedMembership(73001L);
        Path clientDir = dir.resolve("work"), checkDir = dir.resolve("check");
        String url = "http://localhost:" + port + "/git/project-73001-memory.git";
        var credentials = new UsernamePasswordCredentialsProvider("git_user", tokenByProject.get(73001L));
        String note = "---\nuid: 11111111-2222-3333-4444-555555555555\nscope: %s\nmemoryKey: k\n---\n%s\n";
        try (Git client = Git.init().setDirectory(clientDir.toFile()).setInitialBranch("master").call()) {
            Files.createDirectories(clientDir.resolve("project"));
            Files.writeString(clientDir.resolve("project/aaaaaaaa-0000-0000-0000-000000000001.md"), note.formatted("project", "a note of the project"));
            client.add().addFilepattern(".").call();
            client.commit().setMessage("project note").setAuthor("t", "t@example.test").call();
            assertEquals(org.eclipse.jgit.transport.RemoteRefUpdate.Status.OK, pushStatus(client, url, credentials));

            Files.createDirectories(clientDir.resolve("conversation"));
            Files.writeString(clientDir.resolve("conversation/aaaaaaaa-0000-0000-0000-000000000002.md"), note.formatted("conversation", "synthetic private text"));
            client.add().addFilepattern(".").call();
            client.commit().setMessage("conversation note").setAuthor("t", "t@example.test").call();
            assertEquals(org.eclipse.jgit.transport.RemoteRefUpdate.Status.REJECTED_OTHER_REASON, pushStatus(client, url, credentials));
        }
        try (Git check = Git.cloneRepository().setURI(url).setDirectory(checkDir.toFile())
                .setCredentialsProvider(credentials).call()) {
            assertTrue(Files.exists(checkDir.resolve("project/aaaaaaaa-0000-0000-0000-000000000001.md")));
            assertFalse(Files.exists(checkDir.resolve("conversation")));
        }
    }

    private static org.eclipse.jgit.transport.RemoteRefUpdate.Status pushStatus(Git client, String url,
            UsernamePasswordCredentialsProvider credentials) throws Exception {
        for (var result : client.push().setRemote(url).setRefSpecs(new RefSpec("refs/heads/master:refs/heads/master"))
                .setCredentialsProvider(credentials).call()) {
            for (var update : result.getRemoteUpdates()) return update.getStatus();
        }
        return null;
    }

    private static ProjectRepoService isolated(Path directory) {
        var properties = new com.checkba.storage.StorageProperties();
        properties.getLocal().setRootPath(directory.toString());
        return new ProjectRepoService(new com.checkba.storage.ProjectStorageResolver(properties, null));
    }
}
