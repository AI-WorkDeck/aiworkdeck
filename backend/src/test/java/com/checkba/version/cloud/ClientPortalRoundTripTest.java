// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.version.cloud;

import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.checkba.config.DdCloudProxyFilter;
import com.checkba.controller.AuthController;
import com.checkba.controller.CloudController;
import com.checkba.model.entity.CloudConnection;
import com.checkba.model.entity.DdItem;
import com.checkba.model.entity.DdRequest;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.ProjectRemote;
import com.checkba.repository.CloudConnectionRepository;
import com.checkba.repository.DdItemRepository;
import com.checkba.repository.DdRequestRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRemoteRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.DdCloudMigrationService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.UserService;
import com.checkba.storage.StorageProperties;
import com.checkba.storage.StorageService;
import com.checkba.storage.StorageServiceFactory;
import com.checkba.version.CloudSyncService;
import com.checkba.version.ProjectRepoService;
import com.checkba.version.ProjectTreeManifestService;
import com.checkba.version.WorkSession;
import com.checkba.version.WorkSessionRepository;
import com.checkba.version.WorkSessionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * 客户门户整条链（dev-board#1050）：Spring 上下文当案件库（local-mode=false，真 HTTP），
 * 手工 new 的桌面栈（CloudSyncService / CloudController / DdCloudProxyFilter / 迁移服务）当律师的
 * 桌面端后端，HTTP seam 不打桩。
 *
 * <p>律师放进案件库 → 本机旧清单首读时迁上去（含附件，走 multipart 原字节转发）→ 代理签码 →
 * 客户在案件库凭码登录 → 草稿不可见 → 律师发布并通知 → 客户上传、留言、申请复核 →
 * 客户删清单 403 → 律师经代理取到客户传的文件 → 律师审核（驳回带理由 / 客户重传回待审核 / 通过 / 撤回）
 * → 补传保留每版底稿、过期审核被拒 → 撤销后码失效、会话看不到案卷。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"security.local-mode=false"})
@ActiveProfiles("desktop")
class ClientPortalRoundTripTest {

    static Path serverRoot;

    private static final String DB_URL = "jdbc:h2:mem:client-portal-test-" + System.nanoTime()
            + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE";

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) throws Exception {
        serverRoot = Files.createTempDirectory("client-portal-test");
        registry.add("storage.local.root-path", () -> serverRoot.toAbsolutePath().toString());
        registry.add("spring.datasource.url", () -> DB_URL);
    }

    @org.springframework.beans.factory.annotation.Autowired com.checkba.repository.DdSubmissionRepository submissionRows;
    @org.springframework.beans.factory.annotation.Autowired ProjectFileRepository storedFiles;

    @LocalServerPort
    int port;

    @Autowired
    UserService userService;

    private String serverUrl() {
        return "http://localhost:" + port;
    }

    // ---- 桌面侧 ------------------------------------------------------------

    private static final long LOCAL_PROJECT = 7L;
    private static final long LOCAL_USER = 1L;

    private final Map<Long, DdRequest> localRequests = new HashMap<>();
    private final Map<Long, DdItem> localItems = new HashMap<>();

    private CloudSyncService desktopCloud(Path root) {
        Map<Long, ProjectFile> fileDb = new HashMap<>();
        ProjectFileRepository fileRepo = mock(ProjectFileRepository.class);
        when(fileRepo.findByProjectId(any())).thenAnswer(i -> {
            List<ProjectFile> out = new ArrayList<>();
            for (ProjectFile f : fileDb.values()) if (f.getProjectId().equals(i.getArgument(0))) out.add(f);
            return out;
        });
        long[] nextFileId = {100L};
        when(fileRepo.save(any(ProjectFile.class))).thenAnswer(i -> {
            ProjectFile p = i.getArgument(0);
            if (p.getId() == null) p.setId(nextFileId[0]++);
            fileDb.put(p.getId(), p);
            return p;
        });
        ProjectFile file = new ProjectFile();
        file.setId(100L);
        file.setProjectId(LOCAL_PROJECT);
        file.setIsFolder(false);
        file.setName("委托合同.txt");
        file.setSortOrder(0);
        file.setFilePath("projects/7/委托合同.txt");
        file.setUserId(LOCAL_USER);
        file.setIsDeleted(false);
        file.setCreatedAt(LocalDateTime.now());
        fileDb.put(100L, file);

        Map<Long, Project> projectDb = new HashMap<>();
        ProjectRepository projectRepo = mock(ProjectRepository.class);
        when(projectRepo.save(any(Project.class))).thenAnswer(i -> {
            Project p = i.getArgument(0);
            projectDb.put(p.getId(), p);
            return p;
        });
        when(projectRepo.findById(any())).thenAnswer(i -> Optional.ofNullable(projectDb.get(i.getArgument(0))));
        Project project = new Project();
        project.setId(LOCAL_PROJECT);
        project.setName("某公司股权收购尽调");
        project.setUserId(LOCAL_USER);
        projectRepo.save(project);

        StorageProperties props = new StorageProperties();
        props.getLocal().setRootPath(root.toAbsolutePath().toString());
        ProjectRepoService repoSvc = new ProjectRepoService(new com.checkba.storage.ProjectStorageResolver(props, projectRepo));
        ProjectTreeManifestService manifestSvc = new ProjectTreeManifestService(fileRepo, repoSvc, new ObjectMapper(),
                mock(UserRepository.class), projectRepo);

        Map<Long, WorkSession> sessions = new HashMap<>();
        long[] nextSessionId = {1L};
        WorkSessionRepository sessionRepo = mock(WorkSessionRepository.class);
        when(sessionRepo.save(any(WorkSession.class))).thenAnswer(i -> {
            WorkSession se = i.getArgument(0);
            if (se.getId() == null) se.setId(nextSessionId[0]++);
            sessions.put(se.getId(), se);
            return se;
        });
        when(sessionRepo.findFirstByProjectIdAndStatusAndSessionType(any(), any(), any())).thenAnswer(i ->
                sessions.values().stream()
                        .filter(se -> se.getProjectId().equals(i.getArgument(0))
                                && se.getStatus() == i.getArgument(1)
                                && se.getSessionType() == i.getArgument(2))
                        .findFirst());
        when(sessionRepo.findByProjectIdAndStatusAndSessionTypeOrderByStartedAtDesc(any(), any(), any()))
                .thenAnswer(i -> List.of());
        when(sessionRepo.findById(any())).thenAnswer(i -> Optional.ofNullable(sessions.get(i.getArgument(0))));
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.initialize();
        WorkSessionService sessionSvc = new WorkSessionService(repoSvc, manifestSvc, sessionRepo, scheduler, fileRepo,
                event -> { });
        sessionSvc.setDebounceMillis(60_000);

        Map<Long, CloudConnection> conns = new HashMap<>();
        long[] nextConnId = {1L};
        CloudConnectionRepository connRepo = mock(CloudConnectionRepository.class);
        when(connRepo.save(any(CloudConnection.class))).thenAnswer(i -> {
            CloudConnection c = i.getArgument(0);
            if (c.getId() == null) c.setId(nextConnId[0]++);
            conns.put(c.getId(), c);
            return c;
        });
        when(connRepo.findById(any())).thenAnswer(i -> Optional.ofNullable(conns.get(i.getArgument(0))));

        Map<Long, ProjectRemote> remotes = new HashMap<>();
        long[] nextRemoteId = {1L};
        ProjectRemoteRepository remoteRepo = mock(ProjectRemoteRepository.class);
        when(remoteRepo.save(any(ProjectRemote.class))).thenAnswer(i -> {
            ProjectRemote r = i.getArgument(0);
            if (r.getId() == null) r.setId(nextRemoteId[0]++);
            remotes.put(r.getId(), r);
            return r;
        });
        when(remoteRepo.findByProjectId(any())).thenAnswer(i -> remotes.values().stream()
                .filter(r -> r.getProjectId().equals(i.getArgument(0))).findFirst());
        when(remoteRepo.findByConnectionId(any())).thenAnswer(i -> remotes.values().stream()
                .filter(r -> r.getConnectionId().equals(i.getArgument(0))).toList());
        org.mockito.Mockito.doAnswer(i -> { remotes.remove(((ProjectRemote) i.getArgument(0)).getId()); return null; })
                .when(remoteRepo).delete(any(ProjectRemote.class));

        try {
            Files.createDirectories(root.resolve("projects/7"));
            Files.writeString(root.resolve("projects/7/委托合同.txt"), "初稿");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        sessionSvc.enableVersionRecording(LOCAL_PROJECT, "律师甲", "lawyer@example.com");
        return new CloudSyncService(repoSvc, sessionSvc, manifestSvc, fileRepo, connRepo, remoteRepo, projectRepo);
    }

    /** 本机早先建过的一份清单（放进案件库之前）：两级、第二项带一份已上传的附件。 */
    private DdCloudMigrationService migrationWithLocalChecklist(CloudSyncService cloud, byte[] attachment) {
        DdRequest req = new DdRequest();
        req.setId(501L);
        req.setProjectId(LOCAL_PROJECT);
        req.setName("本机旧清单");
        req.setCreatedBy(LOCAL_USER);
        localRequests.put(req.getId(), req);
        DdItem parent = item(601L, null, "主体资格", 1, "PENDING", null);
        DdItem child = item(602L, 601L, "营业执照", 2, "APPROVED", 900L);
        localItems.put(parent.getId(), parent);
        localItems.put(child.getId(), child);

        DdRequestRepository reqRepo = mock(DdRequestRepository.class);
        when(reqRepo.findByProjectIdOrderByCreatedAtDesc(any())).thenAnswer(i -> localRequests.values().stream()
                .filter(r -> r.getProjectId().equals(i.getArgument(0))).toList());
        when(reqRepo.save(any(DdRequest.class))).thenAnswer(i -> i.getArgument(0));
        DdItemRepository itemRepo = mock(DdItemRepository.class);
        when(itemRepo.findByDdRequestIdOrderBySortOrderAsc(any())).thenAnswer(i -> localItems.values().stream()
                .filter(it -> it.getDdRequestId().equals(i.getArgument(0)))
                .sorted(java.util.Comparator.comparing(DdItem::getSortOrder)).toList());
        ProjectFileRepository fileRepo = mock(ProjectFileRepository.class);
        ProjectFile uploaded = new ProjectFile();
        uploaded.setId(900L);
        uploaded.setProjectId(LOCAL_PROJECT);
        uploaded.setName("营业执照副本.pdf");
        uploaded.setFilePath("projects/7/client_uploads/1_license.pdf");
        when(fileRepo.findById(900L)).thenReturn(Optional.of(uploaded));
        StorageService storage = mock(StorageService.class);
        when(storage.load("projects/7/client_uploads/1_license.pdf")).thenReturn(new ByteArrayResource(attachment));
        StorageServiceFactory factory = mock(StorageServiceFactory.class);
        when(factory.getStorageService()).thenReturn(storage);
        return new DdCloudMigrationService(cloud, reqRepo, itemRepo, fileRepo, factory);
    }

    private static DdItem item(long id, Long parentId, String title, int order, String status, Long fileId) {
        DdItem i = new DdItem();
        i.setId(id);
        i.setDdRequestId(501L);
        i.setParentId(parentId);
        i.setTitle(title);
        i.setSortOrder(order);
        i.setStatus(status);
        i.setUploadedFileId(fileId);
        return i;
    }

    /** 过一遍桌面端的 DdCloudProxyFilter（就是律师前端打本机 /api/dd/* 的那条路）。 */
    private MockHttpServletResponse viaDesktop(DdCloudProxyFilter filter, String method, String path,
                                               String query, byte[] body, String contentType) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest(method, path);
        req.setQueryString(query);
        if (body != null) req.setContent(body);
        if (contentType != null) req.setContentType(contentType);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(req, resp, chain);
        assertNull(chain.getRequest(), "放进案件库的案卷不该落到本机 DdController: " + path);
        return resp;
    }

    /** 律师在桌面端点「通过 / 驳回 / 撤回」：PUT /api/dd/items/{id}/status?projectId=7 经代理到案件库。 */
    private MockHttpServletResponse review(DdCloudProxyFilter filter, long requestId, long itemId, String status, String reason)
            throws Exception {
        JSONObject detail = JSONUtil.parseObj(viaDesktop(filter, "GET", "/api/dd/requests/" + requestId,
                "projectId=7", null, null).getContentAsString(StandardCharsets.UTF_8));
        return reviewSnapshot(filter, findItem(detail, itemId), status, reason);
    }

    private MockHttpServletResponse reviewSnapshot(DdCloudProxyFilter filter, JSONObject item, String status, String reason)
            throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("status", status);
        body.put("submissionId", item.getLong("currentSubmissionId"));
        body.put("revision", item.getLong("revision"));
        if (reason != null) body.put("reason", reason);
        return viaDesktop(filter, "PUT", "/api/dd/items/" + item.getLong("id") + "/status", "projectId=7",
                JSONUtil.toJsonStr(body).getBytes(StandardCharsets.UTF_8), "application/json");
    }

    private JSONObject findItem(JSONObject detail, long itemId) {
        return detail.getJSONArray("items").stream().map(o -> (JSONObject) o)
                .filter(item -> item.getLong("id") == itemId).findFirst().orElseThrow();
    }

    private HttpResponse submit(long itemId, String session, Path file, String key) {
        return HttpRequest.post(serverUrl() + "/api/dd/items/" + itemId + "/submissions")
                .header("X-Session-Id", session).form("files", file.toFile())
                .form("idempotencyKey", key).form("aiConsent", "false").execute();
    }

    // ---- 案件库侧（客户直连） -------------------------------------------------

    /** 旧会话已结束：按未登录拒绝（HTTP 401 或统一 200 + code 4010），不是「已登录但无权限」。 */
    private static void assertSignedOut(HttpResponse response, String surface) {
        String body = response.body();
        boolean signedOut = response.getStatus() == 401
                || (JSONUtil.isTypeJSONObject(body) && JSONUtil.parseObj(body).getInt("code", 0) == 4010);
        assertTrue(signedOut, "被移出客户的旧会话不能再进入" + surface + ": " + response.getStatus() + " " + body);
    }

    private HttpResponse clientCall(cn.hutool.http.Method method, String path, String session, String json) {
        HttpRequest req = HttpRequest.of(serverUrl() + path).method(method).header("X-Session-Id", session);
        if (json != null) req.header("Content-Type", "application/json").body(json);
        return req.execute();
    }

    private JSONObject clientLogin(String code) {
        return JSONUtil.parseObj(HttpRequest.post(serverUrl() + "/api/auth/client-login")
                .header("Content-Type", "application/json")
                .body(JSONUtil.toJsonStr(Map.of("accessCode", code)))
                .execute().body());
    }

    // ---- 测试 ---------------------------------------------------------------

    /**
     * dev-board#2143 (privacy): "Remove from client library" (also offered when deleting a shared case) deletes the
     * case-library copy, so every client code and session stops working, and unbinds the local case. A refusal from
     * the case server changes nothing locally (the desktop then must not delete the local case either).
     */
    @Test
    void removingTheCaseFromTheClientLibraryEndsClientAccess(@TempDir Path desktopRoot) throws Exception {
        userService.register("lawyerB", "pw123456", "律师乙");
        CloudSyncService cloud = desktopCloud(desktopRoot);
        CloudConnection conn = cloud.connect(serverUrl(), "lawyerB", "pw123456", "测试机", LOCAL_USER);
        long rid = ((Number) cloud.shareToCloud(LOCAL_PROJECT, conn.getId(), LOCAL_USER).get("remoteProjectId")).longValue();
        ProjectMemberService pms = mock(ProjectMemberService.class);
        when(pms.hasReadPermission(LOCAL_PROJECT, LOCAL_USER)).thenReturn(true);
        when(pms.hasWritePermission(LOCAL_PROJECT, LOCAL_USER)).thenReturn(true);
        when(pms.isClient(LOCAL_PROJECT, LOCAL_USER)).thenReturn(false);
        CloudController cloudController = new CloudController(cloud, null, pms, null, null);
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession(any())).thenReturn(LOCAL_USER);
            @SuppressWarnings("unchecked")
            Map<String, Object> invite = (Map<String, Object>) cloudController
                    .inviteClient(LOCAL_PROJECT, Map.of("clientName", "合成客户"), "s").getBody().get("data");
            String code = (String) invite.get("accessCode");
            JSONObject login = clientLogin(code);
            assertEquals(0, login.getInt("code"), login.toString());
            String clientSession = login.getJSONObject("data").getStr("sessionId");
            assertEquals(1, JSONUtil.parseArray(clientCall(cn.hutool.http.Method.GET, "/api/projects/my", clientSession, null).body()).size());

            // Asked before the removal: does the library hold assessments of this case? (dev-board#3020)
            assertEquals(Map.of("assessments", false), cloudController.libraryAlsoDeleted(LOCAL_PROJECT, "s").getBody().get("data"));
            String previousHome = System.getProperty("user.home");
            System.setProperty("user.home", desktopRoot.resolve("library-home").toString());
            try {
                Files.createDirectories(com.checkba.brand.BrandConfig.get().dataDir().resolve("plugin-data/dpia-workbench/u1/p" + rid));
                assertEquals(Map.of("assessments", true), cloudController.libraryAlsoDeleted(LOCAL_PROJECT, "s").getBody().get("data"));
            } finally {
                System.setProperty("user.home", previousHome);
            }

            // A refusal (here: a remote id that isn't ours) leaves everything as it was.
            ProjectRemoteRepository remotes = (ProjectRemoteRepository) org.springframework.test.util.ReflectionTestUtils.getField(cloud, "remoteRepository");
            ProjectRemote binding = remotes.findByProjectId(LOCAL_PROJECT).orElseThrow();
            binding.setRemoteProjectId("999999");
            assertThrows(RuntimeException.class, () -> cloudController.removeFromLibrary(LOCAL_PROJECT, "s"));
            assertTrue(remotes.findByProjectId(LOCAL_PROJECT).isPresent(), "a refused removal keeps the binding");
            binding.setRemoteProjectId(String.valueOf(rid));
            assertEquals(0, clientLogin(code).getInt("code"), "and the client still has access (nothing was removed)");

            assertEquals(0, cloudController.removeFromLibrary(LOCAL_PROJECT, "s").getBody().get("code"));
            assertEquals(false, cloud.cloudStatus(LOCAL_PROJECT, LOCAL_USER).get("linked"), "the local case is unbound");
            assertEquals(1, clientLogin(code).getInt("code"), "the access code no longer works");
            assertEquals(0, JSONUtil.parseArray(clientCall(cn.hutool.http.Method.GET, "/api/projects/my", clientSession, null).body()).size(),
                    "the old client session sees no case");
            JSONObject read = JSONUtil.parseObj(clientCall(cn.hutool.http.Method.GET, "/api/dd/projects/" + rid, clientSession, null).body());
            assertEquals(1, read.getInt("code"), "the old client session reads nothing: " + read);
            JSONObject lawyerRead = JSONUtil.parseObj(clientCall(cn.hutool.http.Method.GET, "/api/projects/" + rid, conn.getDeviceToken(), null).body());
            assertEquals(1, lawyerRead.getInt("code", 1), "the remote copy is gone: " + lawyerRead);
            assertTrue(Files.exists(desktopRoot.resolve("projects/7/委托合同.txt")), "local files stay");
        }
    }

    @Test
    void lawyerSharesInvitesClientChecklistAndRevokeRoundTrip(@TempDir Path desktopRoot) throws Exception {
        userService.register("lawyerA", "pw123456", "律师甲");
        CloudSyncService cloud = desktopCloud(desktopRoot);
        CloudConnection conn = cloud.connect(serverUrl(), "lawyerA", "pw123456", "测试机", LOCAL_USER);
        long rid = ((Number) cloud.shareToCloud(LOCAL_PROJECT, conn.getId(), LOCAL_USER).get("remoteProjectId")).longValue();

        byte[] oldAttachment = "%PDF-1.4 本机旧附件".getBytes(StandardCharsets.UTF_8);
        DdCloudMigrationService migration = migrationWithLocalChecklist(cloud, oldAttachment);
        ProjectMemberService pms = mock(ProjectMemberService.class);
        when(pms.hasReadPermission(LOCAL_PROJECT, LOCAL_USER)).thenReturn(true);
        when(pms.hasWritePermission(LOCAL_PROJECT, LOCAL_USER)).thenReturn(true);
        when(pms.isClient(LOCAL_PROJECT, LOCAL_USER)).thenReturn(false);
        DdCloudProxyFilter filter = new DdCloudProxyFilter(cloud, migration, pms, true);
        CloudController cloudController = new CloudController(cloud, null, pms, null, null);

        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            // 桌面 local-mode：本机请求一律解析为本机用户（只影响本线程；案件库在 Tomcat 线程上不受影响）
            auth.when(() -> AuthController.getUserIdFromSession(any())).thenReturn(LOCAL_USER);

            // ① 首读清单列表：本机旧清单被推上去（两级 + 附件 + 审核状态），本机行记下案件库 id
            MockHttpServletResponse list = viaDesktop(filter, "GET", "/api/dd/projects/7", null, null, null);
            assertEquals(200, list.getStatus());
            JSONArray lists = JSONUtil.parseArray(list.getContentAsString(StandardCharsets.UTF_8));
            assertEquals(1, lists.size(), list.getContentAsString(StandardCharsets.UTF_8));
            long migratedId = lists.getJSONObject(0).getLong("id");
            assertEquals("本机旧清单", lists.getJSONObject(0).getStr("name"));
            assertEquals(migratedId, localRequests.get(501L).getCloudRequestId());
            // 再读一次不会重复迁移
            viaDesktop(filter, "GET", "/api/dd/projects/7", null, null, null);
            JSONObject migratedDetail = JSONUtil.parseObj(viaDesktop(filter, "GET", "/api/dd/requests/" + migratedId,
                    "projectId=7", null, null).getContentAsString(StandardCharsets.UTF_8));
            JSONArray migratedItems = migratedDetail.getJSONArray("items");
            assertEquals(2, migratedItems.size());
            JSONObject license = migratedItems.stream().map(o -> (JSONObject) o)
                    .filter(o -> "营业执照".equals(o.getStr("title"))).findFirst().orElseThrow();
            JSONObject subject = migratedItems.stream().map(o -> (JSONObject) o)
                    .filter(o -> "主体资格".equals(o.getStr("title"))).findFirst().orElseThrow();
            assertEquals(subject.getLong("id"), license.getLong("parentId"), "层级要保留");
            assertEquals("APPROVED", license.getStr("status"), "审核状态要保留");
            assertNotNull(license.getLong("uploadedFileId"), "附件要经 multipart 原字节转发传上去");
            MockHttpServletResponse migratedFile = viaDesktop(filter, "GET",
                    "/api/dd/items/" + license.getLong("id") + "/file", "projectId=7&token=x", null, null);
            assertArrayEquals(oldAttachment, migratedFile.getContentAsByteArray());

            // ② 代理签码：码落在案件库，回执带门户地址与有效期
            @SuppressWarnings("unchecked")
            Map<String, Object> invite = (Map<String, Object>) cloudController
                    .inviteClient(LOCAL_PROJECT, Map.of("clientName", "某公司 张总"), "s").getBody().get("data");
            String code = (String) invite.get("accessCode");
            assertNotNull(code);
            assertEquals(serverUrl() + "/client/", invite.get("clientUrl"));
            assertTrue(String.valueOf(invite.get("expiresAt")).startsWith(
                    LocalDateTime.now().plusDays(30).toLocalDate().toString()), String.valueOf(invite.get("expiresAt")));
            long clientUserId = ((Number) invite.get("clientUserId")).longValue();

            // ③ 客户在案件库凭码登录，只看得到这一份
            JSONObject login = clientLogin(code);
            assertEquals(0, login.getInt("code"), login.toString());
            String clientSession = login.getJSONObject("data").getStr("sessionId");
            assertEquals(rid, login.getJSONObject("data").getLong("projectId"));
            assertEquals("CLIENT", login.getJSONObject("data").getJSONObject("user").getStr("role"));
            JSONArray myProjects = JSONUtil.parseArray(clientCall(cn.hutool.http.Method.GET, "/api/projects/my",
                    clientSession, null).body());
            assertEquals(1, myProjects.size());
            assertEquals(rid, myProjects.getJSONObject(0).getLong("id"));

            // ④ 新建与迁入的清单均为草稿，律师确认发布前客户不可见
            byte[] createBody = JSONUtil.toJsonStr(Map.of("name", "第一轮尽调清单", "content", "公司章程\n股东名册"))
                    .getBytes(StandardCharsets.UTF_8);
            MockHttpServletResponse created = viaDesktop(filter, "POST", "/api/dd/projects/7", null, createBody,
                    "application/json");
            long requestId = JSONUtil.parseObj(created.getContentAsString(StandardCharsets.UTF_8)).getLong("id");
            JSONArray clientLists = JSONUtil.parseArray(clientCall(cn.hutool.http.Method.GET,
                    "/api/dd/projects/" + rid, clientSession, null).body());
            assertEquals(0, clientLists.size(), "草稿不能出现在客户清单中");
            assertEquals(403, clientCall(cn.hutool.http.Method.GET, "/api/dd/requests/" + requestId,
                    clientSession, null).getStatus());
            assertEquals(403, clientCall(cn.hutool.http.Method.GET, "/api/dd/requests/" + migratedId,
                    clientSession, null).getStatus());
            byte[] publishBody = "{\"aiReviewEnabled\":false}".getBytes(StandardCharsets.UTF_8);
            for (long id : List.of(migratedId, requestId, requestId)) {
                MockHttpServletResponse published = viaDesktop(filter, "POST", "/api/dd/requests/" + id + "/publish",
                        "projectId=7", publishBody, "application/json");
                assertEquals(200, published.getStatus(), published.getContentAsString(StandardCharsets.UTF_8));
                assertEquals("PUBLISHED", JSONUtil.parseObj(published.getContentAsString(StandardCharsets.UTF_8)).getStr("status"));
            }
            clientLists = JSONUtil.parseArray(clientCall(cn.hutool.http.Method.GET,
                    "/api/dd/projects/" + rid, clientSession, null).body());
            assertEquals(2, clientLists.size());
            JSONArray publishedNotifications = JSONUtil.parseArray(clientCall(cn.hutool.http.Method.GET,
                    "/api/dd/notifications?projectId=" + rid, clientSession, null).body());
            assertEquals(2, publishedNotifications.size(), "重复发布不应重复通知客户");
            assertTrue(publishedNotifications.stream().allMatch(o -> "PUBLISHED".equals(((JSONObject) o).getStr("kind"))));
            long publicationNoticeId = publishedNotifications.getJSONObject(0).getLong("id");
            JSONObject readNotice = JSONUtil.parseObj(clientCall(cn.hutool.http.Method.POST,
                    "/api/dd/notifications/" + publicationNoticeId + "/read", clientSession, "{}").body());
            assertNotNull(readNotice.getStr("readAt"));

            JSONArray legacyHistory = JSONUtil.parseArray(clientCall(cn.hutool.http.Method.GET,
                    "/api/dd/items/" + license.getLong("id") + "/submissions", clientSession, null).body());
            assertEquals(1, legacyHistory.size());
            JSONObject legacyVersion = legacyHistory.getJSONObject(0);
            assertNotNull(legacyVersion.getStr("submittedAt"));
            // 律师带进来的原件按普通文件规则：律师共享给客户之后客户才看得到、打得开
            assertEquals(0, legacyVersion.getJSONArray("files").size());
            long legacyFileId = submissionRows.findById(legacyVersion.getLong("id")).orElseThrow().getFileIds().get(0);
            String legacyPath = "/api/dd/items/" + license.getLong("id") + "/submissions/" + legacyVersion.getLong("id") + "/files/" + legacyFileId;
            assertEquals(403, clientCall(cn.hutool.http.Method.GET, legacyPath, clientSession, null).getStatus());
            var legacyFile = storedFiles.findById(legacyFileId).orElseThrow();
            legacyFile.setClientVisible(true);
            storedFiles.save(legacyFile);
            assertEquals(legacyFileId, JSONUtil.parseArray(clientCall(cn.hutool.http.Method.GET,
                    "/api/dd/items/" + license.getLong("id") + "/submissions", clientSession, null).body())
                    .getJSONObject(0).getJSONArray("files").getJSONObject(0).getLong("fileId"));
            assertArrayEquals(oldAttachment, clientCall(cn.hutool.http.Method.GET,
                    "/api/dd/items/" + license.getLong("id") + "/submissions/" + legacyVersion.getLong("id") + "/files/" + legacyFileId,
                    clientSession, null).bodyBytes(), "发布迁入清单后仍可读取原始底稿");

            JSONObject detail = JSONUtil.parseObj(clientCall(cn.hutool.http.Method.GET,
                    "/api/dd/requests/" + requestId, clientSession, null).body());
            long itemId = detail.getJSONArray("items").getJSONObject(0).getLong("id");

            // ⑤ 客户能传文件、能留言；相同幂等标识重试不会再生成材料版本或通知
            byte[] clientFile = "客户上传的章程".getBytes(StandardCharsets.UTF_8);
            Path tmp = Files.createTempFile(desktopRoot, "charter", ".txt");
            Files.write(tmp, clientFile);
            HttpResponse up = submit(itemId, clientSession, tmp, "charter-v1");
            assertEquals(200, up.getStatus(), up.body());
            JSONObject firstSubmission = JSONUtil.parseObj(up.body());
            long firstSubmissionId = firstSubmission.getLong("id");
            assertEquals("UPLOADED", firstSubmission.getStr("reviewStatus"), up.body());
            assertEquals("MANUAL_REQUIRED", firstSubmission.getStr("aiStatus"));
            assertEquals(1, firstSubmission.getInt("version"));
            HttpResponse retried = submit(itemId, clientSession, tmp, "charter-v1");
            assertEquals(200, retried.getStatus(), retried.body());
            assertEquals(firstSubmissionId, JSONUtil.parseObj(retried.body()).getLong("id"));
            JSONArray lawyerNotifications = JSONUtil.parseArray(viaDesktop(filter, "GET", "/api/dd/notifications",
                    "projectId=7", null, null).getContentAsString(StandardCharsets.UTF_8));
            assertEquals(1, lawyerNotifications.stream().filter(o -> "SUBMISSION".equals(((JSONObject) o).getStr("kind"))).count());
            HttpResponse comment = clientCall(cn.hutool.http.Method.POST, "/api/dd/items/" + itemId + "/comments",
                    clientSession, JSONUtil.toJsonStr(Map.of("content", "已上传")));
            assertEquals(200, comment.getStatus());
            assertFalse(JSONUtil.parseObj(comment.body()).containsKey("code"), comment.body());

            // ⑥ 客户删清单 / 改条目 → 403（公网上的真实越权面）
            assertEquals(403, clientCall(cn.hutool.http.Method.DELETE, "/api/dd/requests/" + requestId,
                    clientSession, null).getStatus());
            assertEquals(403, clientCall(cn.hutool.http.Method.PUT, "/api/dd/items/" + itemId + "/status",
                    clientSession, JSONUtil.toJsonStr(Map.of("status", "APPROVED"))).getStatus());
            // 律师这一侧照常：清单还在
            JSONArray afterDelete = JSONUtil.parseArray(viaDesktop(filter, "GET", "/api/dd/projects/7", null, null, null)
                    .getContentAsString(StandardCharsets.UTF_8));
            assertEquals(2, afterDelete.size());

            // ⑦ 律师经代理取到客户传的文件（本机 /api/files 的 id 空间与案件库不同，必须走清单项取件口）
            MockHttpServletResponse got = viaDesktop(filter, "GET", "/api/dd/items/" + itemId + "/file",
                    "projectId=7", null, null);
            assertEquals(200, got.getStatus());
            assertArrayEquals(clientFile, got.getContentAsByteArray());

            // ⑦½ 律师审核（dev-board#1057）：经代理驳回（带理由）→ 客户读到状态与理由 → 客户改状态 403
            //     → 客户重传回到待审核 → 律师通过 → 客户不能再传 → 律师撤回通过；没上传的条目不能通过（400）
            long untouchedItem = detail.getJSONArray("items").getJSONObject(1).getLong("id");
            MockHttpServletResponse early = review(filter, requestId, untouchedItem, "APPROVED", null);
            assertEquals(400, early.getStatus(), early.getContentAsString(StandardCharsets.UTF_8));
            assertEquals(400, review(filter, requestId, itemId, "REJECTED", "  ").getStatus(), "驳回必须带理由");
            MockHttpServletResponse rejected = review(filter, requestId, itemId, "REJECTED", "章程缺最后一页");
            assertEquals(200, rejected.getStatus(), rejected.getContentAsString(StandardCharsets.UTF_8));
            assertEquals("REJECTED", JSONUtil.parseObj(rejected.getContentAsString(StandardCharsets.UTF_8)).getStr("status"));

            JSONObject clientSees = JSONUtil.parseObj(clientCall(cn.hutool.http.Method.GET,
                    "/api/dd/requests/" + requestId, clientSession, null).body());
            JSONObject seenItem = clientSees.getJSONArray("items").stream().map(o -> (JSONObject) o)
                    .filter(o -> o.getLong("id") == itemId).findFirst().orElseThrow();
            assertEquals("REJECTED", seenItem.getStr("status"));
            assertEquals("章程缺最后一页", clientSees.getJSONObject("rejectReasons").getStr(String.valueOf(itemId)),
                    clientSees.toString());
            JSONArray seenComments = JSONUtil.parseArray(clientCall(cn.hutool.http.Method.GET,
                    "/api/dd/items/" + itemId + "/comments", clientSession, null).body());
            assertTrue(seenComments.stream().map(o -> ((JSONObject) o).getStr("content"))
                    .anyMatch("驳回：章程缺最后一页"::equals), seenComments.toString());

            assertEquals(403, clientCall(cn.hutool.http.Method.PUT, "/api/dd/items/" + itemId + "/status",
                    clientSession, JSONUtil.toJsonStr(Map.of("status", "UPLOADED"))).getStatus());

            HttpResponse appealed = clientCall(cn.hutool.http.Method.POST, "/api/dd/items/" + itemId + "/appeal",
                    clientSession, JSONUtil.toJsonStr(Map.of("submissionId", firstSubmissionId, "reason", "请律师再核对最后一页")));
            assertEquals(200, appealed.getStatus(), appealed.body());
            assertEquals("UPLOADED", JSONUtil.parseObj(appealed.body()).getStr("reviewStatus"));
            assertNotNull(JSONUtil.parseObj(appealed.body()).getStr("appealedAt"));
            lawyerNotifications = JSONUtil.parseArray(viaDesktop(filter, "GET", "/api/dd/notifications",
                    "projectId=7", null, null).getContentAsString(StandardCharsets.UTF_8));
            JSONObject appealNotice = lawyerNotifications.stream().map(o -> (JSONObject) o)
                    .filter(o -> "APPEAL".equals(o.getStr("kind"))).findFirst().orElseThrow();
            assertEquals(firstSubmissionId, appealNotice.getLong("submissionId"));
            MockHttpServletResponse marked = viaDesktop(filter, "POST", "/api/dd/notifications/" + appealNotice.getLong("id") + "/read",
                    "projectId=7", "{}".getBytes(StandardCharsets.UTF_8), "application/json");
            assertEquals(200, marked.getStatus(), marked.getContentAsString(StandardCharsets.UTF_8));
            assertNotNull(JSONUtil.parseObj(marked.getContentAsString(StandardCharsets.UTF_8)).getStr("readAt"));
            assertEquals(404, clientCall(cn.hutool.http.Method.POST,
                    "/api/dd/notifications/" + appealNotice.getLong("id") + "/read", clientSession, "{}").getStatus(),
                    "客户不能读取或标记只发给律师的申诉通知");
            assertEquals(200, review(filter, requestId, itemId, "REJECTED", "复核后仍缺最后一页，请补传").getStatus());
            JSONObject beforeResubmit = JSONUtil.parseObj(clientCall(cn.hutool.http.Method.GET,
                    "/api/dd/requests/" + requestId, clientSession, null).body());
            JSONObject supersededSnapshot = findItem(beforeResubmit, itemId);
            JSONObject reviewedAppeal = beforeResubmit.getJSONObject("submissionsByItem").getJSONObject(String.valueOf(itemId));
            assertEquals("REJECTED", reviewedAppeal.getStr("reviewStatus"));
            assertNotNull(reviewedAppeal.getStr("reviewedAt"));

            byte[] correctedFile = "客户补传的完整章程，含最后一页".getBytes(StandardCharsets.UTF_8);
            Files.write(tmp, correctedFile);
            HttpResponse reUp = submit(itemId, clientSession, tmp, "charter-v2");
            assertEquals(200, reUp.getStatus(), reUp.body());
            JSONObject secondSubmission = JSONUtil.parseObj(reUp.body());
            assertEquals("UPLOADED", secondSubmission.getStr("reviewStatus"), "驳回后重传回到待审核");
            assertEquals(2, secondSubmission.getInt("version"));
            assertFalse(firstSubmissionId == secondSubmission.getLong("id"));
            assertEquals(409, reviewSnapshot(filter, supersededSnapshot, "APPROVED", null).getStatus(), "旧页面不能误确认补传的新版本");
            JSONArray history = JSONUtil.parseArray(clientCall(cn.hutool.http.Method.GET,
                    "/api/dd/items/" + itemId + "/submissions", clientSession, null).body());
            assertEquals(2, history.size());
            assertEquals(2, history.getJSONObject(0).getInt("version"));
            assertEquals(1, history.getJSONObject(1).getInt("version"));
            for (int i = 0; i < history.size(); i++) {
                JSONObject version = history.getJSONObject(i);
                JSONObject metadata = version.getJSONArray("files").getJSONObject(0);
                assertNotNull(metadata.getStr("name"));
                assertTrue(metadata.getLong("fileSize") > 0);
                MockHttpServletResponse original = viaDesktop(filter, "GET", "/api/dd/items/" + itemId + "/submissions/"
                        + version.getLong("id") + "/files/" + metadata.getLong("fileId"), "projectId=7", null, null);
                assertEquals(200, original.getStatus());
                assertArrayEquals(i == 0 ? correctedFile : clientFile, original.getContentAsByteArray(), "每版原件必须保留");
            }

            assertEquals(200, review(filter, requestId, itemId, "APPROVED", null).getStatus());
            JSONArray reviewNotifications = JSONUtil.parseArray(clientCall(cn.hutool.http.Method.GET,
                    "/api/dd/notifications?projectId=" + rid, clientSession, null).body());
            assertTrue(reviewNotifications.stream().map(o -> (JSONObject) o)
                    .anyMatch(o -> "REVIEW".equals(o.getStr("kind"))
                            && secondSubmission.getLong("id").equals(o.getLong("submissionId"))),
                    "律师确认材料后应通知本版提交者");
            HttpResponse afterApprove = submit(itemId, clientSession, tmp, "charter-v3");
            assertEquals(409, afterApprove.getStatus(), "已通过的条目不再收材料: " + afterApprove.body());
            MockHttpServletResponse withdrawn = review(filter, requestId, itemId, "UPLOADED", null);
            assertEquals(200, withdrawn.getStatus());
            assertEquals("UPLOADED", JSONUtil.parseObj(withdrawn.getContentAsString(StandardCharsets.UTF_8)).getStr("status"));

            // ⑧ 撤销：案件库上移出客户 → 码失效、旧会话立即结束（dev-board#2967），每个入口都按未登录拒绝
            ResponseEntity<Map<String, Object>> removed = cloudController.removeMember(LOCAL_PROJECT, clientUserId, "s");
            assertEquals(0, removed.getBody().get("code"));
            JSONObject again = clientLogin(code);
            assertEquals(1, again.getInt("code"));
            assertTrue(again.getStr("message").contains("失效") || again.getStr("message").contains("no longer"),
                    again.toString());
            // dev-board#2144 → #2967: the removed client's old session reaches no surface; it is no longer signed in.
            assertSignedOut(clientCall(cn.hutool.http.Method.GET, "/api/projects/my", clientSession, null), "项目列表");
            assertSignedOut(clientCall(cn.hutool.http.Method.GET, "/api/dd/requests/" + requestId, clientSession, null), "清单");
            assertSignedOut(clientCall(cn.hutool.http.Method.GET, "/api/projects/" + rid + "/files", clientSession, null), "案卷文件");
            assertSignedOut(clientCall(cn.hutool.http.Method.POST, "/api/im/action", clientSession,
                    JSONUtil.toJsonStr(Map.of("action", "projectGroup", "projectId", rid))), "项目沟通");
            assertSignedOut(clientCall(cn.hutool.http.Method.GET, "/api/client-agent/portal", clientSession, null), "AI 问答助手");
            assertSignedOut(clientCall(cn.hutool.http.Method.GET, "/api/dd/projects/" + rid, clientSession, null), "尽调清单");
        }
    }
}
