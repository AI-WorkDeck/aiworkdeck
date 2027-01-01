// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.mobile;

import com.checkba.model.entity.AccountBinding;
import com.checkba.model.entity.MobileMediaInbox;
import com.checkba.model.entity.MobileTransferRequest;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.User;
import com.checkba.repository.AccountBindingRepository;
import com.checkba.repository.MobileMediaInboxRepository;
import com.checkba.repository.MobileTransferRequestRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.tools.WebTools;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.test.context.ActiveProfiles;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 跨设备文件传输服务（dev-board#251，spec 2.6）：状态机、requestId 幂等、在线闸、
 * 属主校验、配额共池、TTL 退款重试、billing 未配置的 DISABLED 文案、200MB 上限。
 *
 * <p>装配用真实 Spring 容器（同 MobileRelayEndpointIntegrationTest 的 H2 + 本地存储配方）：
 * ProjectFileService 依赖链很深（RAG/版本记录/额度/埋点/证据链接），手工 new 成本远高于
 * 起一个真实上下文；{@link TransferBillingClient} 用 @MockBean 换成可控桩，
 * 覆盖 quote/charge/refund 三个动作而不真的打网络。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:mobile-transfer-test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.local-mode=false",
        "storage.local.root-path=${java.io.tmpdir}/mobile-transfer-test-store",
        "mobile.transfer.billing.base-url=http://127.0.0.1:1",
        "mobile.transfer.billing.secret=test-secret"
})
@ActiveProfiles("desktop")
class MobileTransferServiceTest {

    @Autowired
    private MobileTransferService service;
    @Autowired
    private MobileTransferRequestRepository transferRepository;
    @Autowired
    private MobileMediaInboxRepository mediaInboxRepository;
    @Autowired
    private MobileRelayStoreService relayStore;
    @Autowired
    private AccountBindingRepository accountBindingRepository;
    @Autowired
    private ProjectRepository projectRepository;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private ProjectFileService projectFileService;
    @Autowired
    private com.checkba.storage.StorageServiceFactory storageFactory;
    @Autowired
    private org.springframework.transaction.PlatformTransactionManager transactions;
    @Autowired
    private com.checkba.repository.MobileProjectManifestRepository manifests;
    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbc;

    @MockBean
    private TransferBillingClient billing;
    @SpyBean
    private MobileRelayBlobStore blobStoreSpy;
    @SpyBean
    private ProjectFileService projectFileServiceSpy;
    // 拉起完整上下文时 WebTools 会尝试联网初始化搜索工具，与 MobileRelayEndpointIntegrationTest
    // 一样 mock 掉，避免测试环境里的无关网络依赖
    @MockBean
    private WebTools webTools;
    // 门铃流（dev-board#719）：建了要 B 处理的命令行后按一下门铃，这里只验证「按了」
    @MockBean
    private DesktopStreamService desktopStream;

    private static final Long USER_A = 9001L;
    private static final Long USER_B = 9002L;

    @BeforeEach
    void setUp() {
        reset(billing, desktopStream);
        reset(blobStoreSpy, projectFileServiceSpy);
        bindAccount(USER_A, "acct-a");
        bindAccount(USER_B, "acct-b");
        directory(USER_A, "dev-a", "42", "1");
        directory(USER_A, "dev-b", "1");
        directory(999L, "dev-x", "42");
    }

    /** 只有还在电脑目录里的案卷才能传（dev-board#3063）。 */
    private void directory(Long userId, String deviceId, String... keys) {
        relayStore.replaceDirectory(userId, deviceId, deviceId, java.util.Arrays.stream(keys)
                .map(key -> new MobileRelayStoreService.DirEntry(key, "Synthetic " + key)).toList());
    }

    /**
     * Spring 测试上下文按配置缓存复用（同一个内存 H2 实例贯穿本类全部用例），配额相关用例
     * 会故意占满 USER_A 的配额——不清干净会把后面所有用到 USER_A 的用例一起拖垮。
     */
    @AfterEach
    void tearDown() {
        transferRepository.deleteAll();
        mediaInboxRepository.deleteAll();
    }

    private void bindAccount(Long userId, String accountId) {
        if (accountBindingRepository.findByUserId(userId).isPresent()) return;
        AccountBinding b = new AccountBinding();
        b.setUserId(userId);
        b.setExternalAccountId(accountId);
        b.setCreatedAt(LocalDateTime.now());
        accountBindingRepository.save(b);
    }

    private String newRequestId() {
        return UUID.randomUUID().toString();
    }

    private Project newProject(Long userId, String name) {
        // 负责人没有账户行的项目是只读的（dev-board#2715）
        if (!userRepository.existsById(userId)) {
            jdbc.update("insert into app_users (id, username, display_name, password, role, subscription_type) values (?, ?, 'u', 'x', 'USER', 'FREE')", userId, "transfer-" + userId);
        }
        Project p = new Project();
        p.setName(name);
        p.setProjectType("MAJOR_ASSET_RESTRUCTURING");
        p.setListedCompanyName("listco");
        p.setTargetCompanyName("targetco");
        p.setUserId(userId);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(LocalDateTime.now());
        return projectRepository.save(p);
    }

    // ==================== LIST：在线闸 + requestId 幂等 ====================

    @Test
    @DisplayName("LIST：对方设备不在线时当场拒绝")
    void listRejectsWhenDeviceOffline() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.list(USER_A, "dev-never-seen", "42", newRequestId()));
        assertTrue(e.getMessage().contains("不在线"), "实际: " + e.getMessage());
    }

    @Test
    @DisplayName("LIST：在线时建行为 PENDING；requestId 幂等，重复调用返回同一行且不重复建行")
    void listCreatesRowAndIsIdempotent() {
        relayStore.touchDevice(USER_A, "dev-a");
        String requestId = newRequestId();

        MobileTransferRequest first = service.list(USER_A, "dev-a", "42", requestId);
        assertEquals("LIST", first.getKind());
        assertEquals("PENDING", first.getStatus());

        MobileTransferRequest second = service.list(USER_A, "dev-a", "42", requestId);
        assertEquals(first.getId(), second.getId());
        assertEquals(1, transferRepository.count());
    }

    // ==================== PULL：在线闸 + 大小上限 + 扣费幂等 + 状态机 ====================

    @Test
    @DisplayName("PULL：超过 200MB 一律拒绝，且不触发扣费")
    void pullRejectsOverSizeLimit() {
        relayStore.touchDevice(USER_A, "dev-a");
        long overLimit = MobileTransferService.MAX_TRANSFER_BYTES + 1;
        assertThrows(IllegalArgumentException.class, () -> service.pull(
                USER_A, "dev-a", "42", "file-1", "big.mov", overLimit, newRequestId()));
        verify(billing, never()).charge(anyString(), anyLong(), anyString(), anyString());
    }

    @Test
    @DisplayName("PULL：requestId 幂等——重复调用只扣一次费，第二次直接返回既有行")
    void pullChargesOnceAndIsIdempotent() {
        relayStore.touchDevice(USER_A, "dev-a");
        when(billing.charge(eq("acct-a"), eq(100L), anyString(), anyString()))
                .thenReturn(new TransferBillingClient.ChargeResult(5, "ledger-1"));
        String requestId = newRequestId();

        MobileTransferRequest first = service.pull(USER_A, "dev-a", "42", "file-1", "a.pdf", 100, requestId);
        assertEquals("PULL", first.getKind());
        assertEquals("PENDING", first.getStatus());
        assertEquals(5, first.getChargedCredits());
        assertEquals("ledger-1", first.getChargeLedgerId());

        MobileTransferRequest second = service.pull(USER_A, "dev-a", "42", "file-1", "a.pdf", 100, requestId);
        assertEquals(first.getId(), second.getId());
        verify(billing, times(1)).charge(eq("acct-a"), eq(100L), eq("xfer-" + requestId), eq(requestId));
        assertEquals(1, transferRepository.count());
    }

    @Test
    @DisplayName("PULL：账户未绑定官网账户时拒绝，不调用计费")
    void pullRejectsWhenAccountNotBound() {
        relayStore.touchDevice(999L, "dev-x");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> service.pull(
                999L, "dev-x", "42", "file-1", "a.pdf", 100, newRequestId()));
        assertTrue(e.getMessage().contains("未与官网账户关联"), "实际: " + e.getMessage());
        verifyNoInteractions(billing);
    }

    @Test
    @DisplayName("PULL：余额不足（NO_CREDITS）翻成可读文案，不建行")
    void pullTranslatesNoCreditsException() {
        relayStore.touchDevice(USER_A, "dev-a");
        when(billing.charge(anyString(), anyLong(), anyString(), anyString()))
                .thenThrow(new TransferBillingClient.TransferBillingException(
                        TransferBillingClient.TransferBillingException.Kind.NO_CREDITS,
                        "余额不足", 8, 120L));
        String requestId = newRequestId();
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> service.pull(
                USER_A, "dev-a", "42", "file-1", "a.pdf", 100, requestId));
        assertEquals("账户余额不足，请前往官网充值后重试", e.getMessage());
        assertTrue(transferRepository.findByUserIdAndRequestId(USER_A, requestId).isEmpty());
    }

    @Test
    @DisplayName("上传/取件/落项目 状态机：PENDING -> STAGED（upload）-> DELIVERED（save-to-project）；已 DELIVERED 再调幂等返回")
    void pullFullLifecycleAndIdempotentDelivery() throws Exception {
        relayStore.touchDevice(USER_A, "dev-a");
        when(billing.charge(anyString(), anyLong(), anyString(), anyString()))
                .thenReturn(new TransferBillingClient.ChargeResult(3, "ledger-2"));

        String requestId = newRequestId();
        MobileTransferRequest row = service.pull(USER_A, "dev-a", "42", "file-1", "hello.txt", 5, requestId);

        byte[] bytes = "hello".getBytes(StandardCharsets.UTF_8);
        service.upload(USER_A, row.getId(), new ByteArrayInputStream(bytes), bytes.length);
        MobileTransferRequest staged = transferRepository.findById(row.getId()).orElseThrow();
        assertEquals("STAGED", staged.getStatus());
        assertNotNull(staged.getStoragePath());

        // 幂等：已 STAGED 重传直接 ok，不重复写 blob 记录状态
        service.upload(USER_A, row.getId(), new ByteArrayInputStream(bytes), bytes.length);
        assertEquals("STAGED", transferRepository.findById(row.getId()).orElseThrow().getStatus());

        Project project = newProject(USER_A, "落地项目");
        Map<String, Object> result = service.saveToProject(USER_A, row.getId(), project.getId());
        assertNotNull(result.get("fileId"));
        MobileTransferRequest delivered = transferRepository.findById(row.getId()).orElseThrow();
        assertEquals("DELIVERED", delivered.getStatus());
        assertNull(delivered.getStoragePath(), "投递后 blob 定位符要清空");

        // 幂等：再次 save-to-project 找到同一个文件，不重复落盘/不报错
        Map<String, Object> again = service.saveToProject(USER_A, row.getId(), project.getId());
        assertEquals(result.get("fileId"), again.get("fileId"));

        List<ProjectFile> root = projectFileService.getFilesByParent(project.getId(), null);
        assertTrue(root.stream().anyMatch(f -> Boolean.TRUE.equals(f.getIsFolder()) && "跨设备文件".equals(f.getName())));
    }

    private static final byte[] PULLED = "拉取到的内容\r\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] HELD = "项目里原有的另一份\r\n".getBytes(StandardCharsets.UTF_8);

    private MobileTransferRequest stagedPull() {
        relayStore.touchDevice(USER_A, "dev-a");
        when(billing.charge(anyString(), anyLong(), anyString(), anyString()))
                .thenReturn(new TransferBillingClient.ChargeResult(1, "ledger-held"));
        MobileTransferRequest row = service.pull(USER_A, "dev-a", "42", "file-1", "合同.docx", PULLED.length, newRequestId());
        service.upload(USER_A, row.getId(), new ByteArrayInputStream(PULLED), PULLED.length);
        return transferRepository.findById(row.getId()).orElseThrow();
    }

    private String stored(String path) throws Exception {
        try (var in = storageFactory.getStorageService().load(path).getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** 拉取要落的位置先放一份别的内容。 */
    private String holdPlace(Long projectId, MobileTransferRequest row) {
        String path = "projects/" + projectId + "/跨设备文件/" + row.getCreatedAt().toLocalDate() + "/"
                + MobileTransferService.landedFileName(row.getFileName(), row.getRequestId());
        storageFactory.getStorageService().save(path, new ByteArrayInputStream(HELD));
        return path;
    }

    private ProjectFile registerHeld(Long projectId, MobileTransferRequest row, String path) {
        ProjectFile root = projectFileService.createFolder(projectId, null, "跨设备文件", USER_A);
        ProjectFile day = projectFileService.createFolder(projectId, root.getId(), row.getCreatedAt().toLocalDate().toString(), USER_A);
        return projectFileService.registerFile(projectId, day.getId(), path.substring(path.lastIndexOf('/') + 1), "docx",
                (long) HELD.length, path, null, USER_A);
    }

    private void assertSavedBeside(MobileTransferRequest row, Long projectId, String held) throws Exception {
        Map<String, Object> result = service.saveToProject(USER_A, row.getId(), projectId);
        ProjectFile saved = projectFileService.filesIncludingRecycled(projectId).stream()
                .filter(f -> f.getId().equals(result.get("fileId"))).findFirst().orElseThrow();
        assertAll(
                () -> assertEquals(new String(HELD, StandardCharsets.UTF_8), stored(held), "the file already there must keep its bytes"),
                () -> assertEquals(new String(PULLED, StandardCharsets.UTF_8), stored(saved.getFilePath()), "the pulled content must be saved"));
        assertEquals("DELIVERED", transferRepository.findById(row.getId()).orElseThrow().getStatus());
        assertEquals(result, service.saveToProject(USER_A, row.getId(), projectId), "saving again finds the same file");
    }

    @Test
    @DisplayName("save-to-project：位置上有没登记的同名文件，那份内容不变，拉取的另存")
    void saveToProjectKeepsAnUnregisteredFile() throws Exception {
        MobileTransferRequest row = stagedPull();
        Long projectId = newProject(USER_A, "占位-未登记").getId();
        assertSavedBeside(row, projectId, holdPlace(projectId, row));
    }

    @Test
    @DisplayName("save-to-project：位置被回收站里的同名文件占着，那份内容不变，拉取的另存")
    void saveToProjectKeepsARecycledFile() throws Exception {
        MobileTransferRequest row = stagedPull();
        Long projectId = newProject(USER_A, "占位-回收站").getId();
        String held = holdPlace(projectId, row);
        projectFileService.delete(registerHeld(projectId, row, held).getId(), USER_A);
        assertSavedBeside(row, projectId, held);
    }

    @Test
    @DisplayName("save-to-project：在用的同名文件是另一份内容，不当成已保存，两份都在")
    void saveToProjectDoesNotMistakeAnotherFileForThePulledOne() throws Exception {
        MobileTransferRequest row = stagedPull();
        Long projectId = newProject(USER_A, "占位-在用").getId();
        String held = holdPlace(projectId, row);
        registerHeld(projectId, row, held);
        assertSavedBeside(row, projectId, held);
    }

    @Test
    @DisplayName("save-to-project：登记失败时已放好的、原有的与中转原件都在，重试能存下")
    void saveToProjectFailedRegistrationKeepsEverythingElse() throws Exception {
        MobileTransferRequest row = stagedPull();
        Long projectId = newProject(USER_A, "占位-登记失败").getId();
        String held = holdPlace(projectId, row);
        String numbered = held.replace(".docx", " (1).docx");
        List<Boolean> placed = new java.util.ArrayList<>();
        doAnswer(call -> {
            placed.add(storageFactory.getStorageService().exists(numbered));
            throw new IllegalStateException("registration refused");
        }).when(projectFileServiceSpy).registerFile(anyLong(), any(), anyString(), any(), any(), anyString(), any(), anyLong());
        assertThrows(IllegalStateException.class, () -> service.saveToProject(USER_A, row.getId(), projectId));
        reset(projectFileServiceSpy);
        assertEquals(List.of(true), placed, "the file was in place when the registration failed");
        assertEquals(new String(PULLED, StandardCharsets.UTF_8), stored(numbered),
                "another save may already have registered this file, so it must stay");
        assertEquals("STAGED", transferRepository.findById(row.getId()).orElseThrow().getStatus());
        assertSavedBeside(row, projectId, held);
    }

    @Test
    @DisplayName("save-to-project：登记失败留下的那份，重试时直接登记，不多出一份")
    void saveToProjectRetryRegistersWhatTheFailedSaveLeft() throws Exception {
        MobileTransferRequest row = stagedPull();
        Long projectId = newProject(USER_A, "登记失败-重试").getId();
        List<String> placed = new java.util.ArrayList<>();
        doAnswer(call -> {
            placed.add(call.getArgument(5));
            throw new IllegalStateException("registration refused");
        }).when(projectFileServiceSpy).registerFile(anyLong(), any(), anyString(), any(), any(), anyString(), any(), anyLong());
        assertThrows(IllegalStateException.class, () -> service.saveToProject(USER_A, row.getId(), projectId));
        reset(projectFileServiceSpy);
        assertEquals(1, placed.size());
        assertEquals(new String(PULLED, StandardCharsets.UTF_8), stored(placed.get(0)));
        Map<String, Object> result = service.saveToProject(USER_A, row.getId(), projectId);
        List<ProjectFile> files = projectFileService.filesIncludingRecycled(projectId).stream()
                .filter(f -> !Boolean.TRUE.equals(f.getIsFolder())).toList();
        assertEquals(1, files.size());
        assertEquals(result.get("fileId"), files.get(0).getId());
        assertEquals(placed.get(0), files.get(0).getFilePath());
    }

    @Test
    @DisplayName("save-to-project：数据库没提交成功，中转原件还在，重试能存下且只有一份")
    void saveToProjectKeepsTheOriginalWhenTheCommitFails() throws Exception {
        MobileTransferRequest row = stagedPull();
        String original = row.getStoragePath();
        Long projectId = newProject(USER_A, "提交失败").getId();
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(status -> {
            service.saveToProject(USER_A, row.getId(), projectId);
            status.setRollbackOnly();
        });
        MobileTransferRequest after = transferRepository.findById(row.getId()).orElseThrow();
        assertEquals("STAGED", after.getStatus());
        assertEquals(original, after.getStoragePath());
        assertTrue(blobStoreSpy.exists(original), "the relay original must outlive a failed commit");

        Map<String, Object> result = service.saveToProject(USER_A, row.getId(), projectId);
        List<ProjectFile> files = projectFileService.filesIncludingRecycled(projectId).stream()
                .filter(f -> !Boolean.TRUE.equals(f.getIsFolder())).toList();
        assertEquals(1, files.size());
        assertEquals(result.get("fileId"), files.get(0).getId());
        assertEquals(new String(PULLED, StandardCharsets.UTF_8), stored(files.get(0).getFilePath()));
        MobileTransferRequest saved = transferRepository.findById(row.getId()).orElseThrow();
        assertEquals("DELIVERED", saved.getStatus());
        assertNull(saved.getStoragePath());
        assertFalse(blobStoreSpy.exists(original));
    }

    @Test
    @DisplayName("save-to-project：存好以后原件没删掉，位置不丢，定时清理再删")
    void saveToProjectRemembersAnOriginalItCouldNotDelete() {
        MobileTransferRequest row = stagedPull();
        String original = row.getStoragePath();
        Long projectId = newProject(USER_A, "原件没删掉").getId();
        doNothing().when(blobStoreSpy).deleteQuietly(original);
        service.saveToProject(USER_A, row.getId(), projectId);
        MobileTransferRequest saved = transferRepository.findById(row.getId()).orElseThrow();
        assertEquals("DELIVERED", saved.getStatus());
        assertEquals(original, saved.getStoragePath(), "a copy that still exists must stay on record");

        reset(blobStoreSpy);
        service.cleanupExpired();
        MobileTransferRequest cleaned = transferRepository.findById(row.getId()).orElseThrow();
        assertEquals("DELIVERED", cleaned.getStatus());
        assertNull(cleaned.getStoragePath());
        assertFalse(blobStoreSpy.exists(original));
    }

    @Test
    @DisplayName("save-to-project：位置上没登记的文件就是同一份内容，直接登记，不另存")
    void saveToProjectRegistersTheSameContentAlreadyInPlace() throws Exception {
        MobileTransferRequest row = stagedPull();
        Long projectId = newProject(USER_A, "占位-同一份").getId();
        String path = holdPlace(projectId, row);
        storageFactory.getStorageService().save(path, new ByteArrayInputStream(PULLED));
        Map<String, Object> result = service.saveToProject(USER_A, row.getId(), projectId);
        List<ProjectFile> rows = projectFileService.filesIncludingRecycled(projectId);
        assertEquals(1, rows.size());
        assertEquals(rows.get(0).getId(), result.get("fileId"));
        assertEquals(path, rows.get(0).getFilePath());
    }

    @Test
    @DisplayName("save-to-project：projectId 不属于当前用户时拒绝")
    void saveToProjectRejectsNonOwnedProject() {
        relayStore.touchDevice(USER_A, "dev-a");
        when(billing.charge(anyString(), anyLong(), anyString(), anyString()))
                .thenReturn(new TransferBillingClient.ChargeResult(1, "ledger-3"));
        MobileTransferRequest row = service.pull(USER_A, "dev-a", "42", "file-1", "a.pdf", 10, newRequestId());
        byte[] bytes = "x".getBytes(StandardCharsets.UTF_8);
        service.upload(USER_A, row.getId(), new ByteArrayInputStream(bytes), bytes.length);

        Project othersProject = newProject(USER_B, "别人的项目");
        assertThrows(IllegalArgumentException.class,
                () -> service.saveToProject(USER_A, row.getId(), othersProject.getId()));
    }

    @Test
    @DisplayName("传输请求只认属主：他人 id 访问一律拒绝")
    void ownershipIsEnforced() {
        relayStore.touchDevice(USER_A, "dev-a");
        MobileTransferRequest row = service.list(USER_A, "dev-a", "42", newRequestId());
        assertThrows(IllegalArgumentException.class, () -> service.get(USER_B, row.getId()));
        assertThrows(IllegalArgumentException.class, () -> service.cancel(USER_B, row.getId()));
    }

    @Test
    void listTruncationMetadataSurvivesDesktopAndServerLimits() {
        relayStore.touchDevice(USER_A, "dev-a");
        List<Map<String, Object>> files = java.util.stream.IntStream.range(0, 2001)
                .mapToObj(i -> Map.<String, Object>of("id", "" + i, "name", "f" + i, "path", "f" + i, "size", 1L))
                .toList();
        for (boolean desktopCapped : new boolean[]{false, true}) {
            MobileTransferRequest row = service.list(USER_A, "dev-a", "42", newRequestId());
            service.submitFiles(USER_A, row.getId(), desktopCapped ? files.subList(0, 2000) : files,
                    desktopCapped ? 2001 : null);
            Map<?, ?> result = (Map<?, ?>) service.get(USER_A, row.getId()).get("transfer");
            assertEquals(2000, result.get("count"));
            assertEquals(2001, result.get("totalCount"));
            assertEquals(true, result.get("truncated"));
            assertEquals(2000, ((List<?>) result.get("files")).size());
        }
    }

    @Test
    void listLegacyBoundaryIsUnknownButExplicitExactBoundaryIsComplete() {
        relayStore.touchDevice(USER_A, "dev-a");
        List<Map<String, Object>> files = java.util.Collections.nCopies(2000,
                Map.of("id", "1", "name", "f", "path", "f", "size", 1));
        for (boolean hasTotal : new boolean[]{false, true}) {
            MobileTransferRequest row = service.list(USER_A, "dev-a", "42", newRequestId());
            service.submitFiles(USER_A, row.getId(), files, hasTotal ? 2000 : null);
            Map<?, ?> result = (Map<?, ?>) service.get(USER_A, row.getId()).get("transfer");
            assertEquals(2000, result.get("count"));
            assertEquals(hasTotal ? 2000 : null, result.get("totalCount"));
            assertEquals(!hasTotal, result.get("truncated"));
        }
    }

    @Test
    void listOldStoredArrayIsStillReadable() throws Exception {
        relayStore.touchDevice(USER_A, "dev-a");
        for (int count : new int[]{0, 1, 2000}) {
            MobileTransferRequest row = service.list(USER_A, "dev-a", "42", newRequestId());
            row.setStatus("DONE");
            row.setPayloadJson(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(
                    java.util.Collections.nCopies(count, Map.of("id", "7", "name", "f", "path", "f", "size", 1))));
            transferRepository.save(row);
            Map<?, ?> result = (Map<?, ?>) service.get(USER_A, row.getId()).get("transfer");
            assertEquals(count, result.get("count"));
            assertEquals(count < 2000 ? count : null, result.get("totalCount"));
            assertEquals(count == 2000, result.get("truncated"));
        }
    }

    // ==================== PUSH：属主校验 + 配额共池 ====================

    @Test
    @DisplayName("PUSH：fileId 所属项目不是当前用户的，拒绝且不扣费")
    void pushRejectsFileNotOwnedByUser() {
        Project othersProject = newProject(USER_B, "别人的项目");
        ProjectFile folder = projectFileService.createFolder(othersProject.getId(), null, "文件夹", USER_B);
        ProjectFile file = projectFileService.createFile(othersProject.getId(), folder.getId(), "a.txt",
                "txt", 3L, null, null, USER_B);

        assertThrows(IllegalArgumentException.class, () -> service.push(
                USER_A, "dev-a", "1", file.getId(), newRequestId()));
        verify(billing, never()).charge(anyString(), anyLong(), anyString(), anyString());
    }

    @Test
    @DisplayName("PUSH：配额共池——影像中转占满配额时投送被拒，且扣的费会被立即退回")
    void pushRejectsWhenQuotaFullAndRefundsTheCharge() throws Exception {
        Project project = newProject(USER_A, "我的项目");
        ProjectFile folder = projectFileService.createFolder(project.getId(), null, "文件夹", USER_A);
        ProjectFile file = projectFileService.createFile(project.getId(), folder.getId(), "a.txt",
                "txt", 5L, null, null, USER_A);

        // 用影像中转占满配额（配额共池：media + transfer 两表之和）
        MobileMediaInbox big = new MobileMediaInbox();
        big.setUserId(USER_A);
        big.setDeviceId("dev-a");
        big.setProjectKey("42");
        big.setClientMediaId(UUID.randomUUID().toString());
        big.setFileName("huge.mov");
        big.setMediaType("video");
        big.setFileSize(MobileRelayStoreService.QUOTA_BYTES);
        big.setStoragePath("placeholder-blob-path");
        big.setCreatedAt(LocalDateTime.now());
        mediaInboxRepository.saveAndFlush(big);

        when(billing.charge(eq("acct-a"), anyLong(), anyString(), anyString()))
                .thenReturn(new TransferBillingClient.ChargeResult(2, "ledger-4"));

        String requestId = newRequestId();
        assertThrows(IllegalArgumentException.class,
                () -> service.push(USER_A, "dev-b", "1", file.getId(), requestId));

        verify(billing, times(1)).charge(eq("acct-a"), anyLong(), anyString(), anyString());
        verify(billing, times(1)).refund(eq("acct-a"), eq("ledger-4"), eq("xferrf-" + requestId));
        assertTrue(transferRepository.findByUserIdAndRequestId(USER_A, requestId).isEmpty(),
                "配额检查失败不该留下一行 PUSH 记录");
    }

    @Test
    @DisplayName("PUSH：读取项目文件失败时扣的费要立即退回")
    void pushRefundsTheChargeWhenReadingFileFails() throws Exception {
        Project project = newProject(USER_A, "我的项目");
        ProjectFile file = projectFileService.createFile(project.getId(), null, "a.txt",
                "txt", 5L, null, null, USER_A);
        when(billing.charge(eq("acct-a"), anyLong(), anyString(), anyString()))
                .thenReturn(new TransferBillingClient.ChargeResult(1, "ledger-r1"));
        doThrow(new java.io.IOException("boom")).when(projectFileServiceSpy).getFileBytes(file.getId());

        String requestId = newRequestId();
        assertThrows(IllegalStateException.class,
                () -> service.push(USER_A, "dev-b", "1", file.getId(), requestId));

        verify(billing, times(1)).refund(eq("acct-a"), eq("ledger-r1"), eq("xferrf-" + requestId));
        assertTrue(transferRepository.findByUserIdAndRequestId(USER_A, requestId).isEmpty());
    }

    @Test
    @DisplayName("PUSH：暂存 blob 失败时扣的费要立即退回")
    void pushRefundsTheChargeWhenStagingFails() throws Exception {
        Project project = newProject(USER_A, "我的项目");
        ProjectFile file = projectFileService.createFile(project.getId(), null, "a.txt",
                "txt", 5L, null, null, USER_A);
        when(billing.charge(eq("acct-a"), anyLong(), anyString(), anyString()))
                .thenReturn(new TransferBillingClient.ChargeResult(1, "ledger-r2"));
        doThrow(new IllegalStateException("disk full")).when(blobStoreSpy).put(any(), anyString(), any(), anyLong());

        String requestId = newRequestId();
        assertThrows(IllegalStateException.class,
                () -> service.push(USER_A, "dev-b", "1", file.getId(), requestId));

        verify(billing, times(1)).refund(eq("acct-a"), eq("ledger-r2"), eq("xferrf-" + requestId));
        assertTrue(transferRepository.findByUserIdAndRequestId(USER_A, requestId).isEmpty());
    }

    @Test
    @DisplayName("PUSH：正常投送建 STAGED 行并携带扣费结果，requestId 幂等不重复扣费")
    void pushCreatesStagedRowAndIsIdempotent() {
        Project project = newProject(USER_A, "我的项目");
        ProjectFile folder = projectFileService.createFolder(project.getId(), null, "文件夹", USER_A);
        ProjectFile file = projectFileService.createFile(project.getId(), folder.getId(), "a.txt",
                "txt", 5L, null, null, USER_A);
        when(billing.charge(eq("acct-a"), eq(5L), anyString(), anyString()))
                .thenReturn(new TransferBillingClient.ChargeResult(1, "ledger-5"));

        String requestId = newRequestId();
        MobileTransferRequest row = service.push(USER_A, "dev-b", "1", file.getId(), requestId);
        assertEquals("PUSH", row.getKind());
        assertEquals("STAGED", row.getStatus());
        assertNotNull(row.getStoragePath());

        MobileTransferRequest again = service.push(USER_A, "dev-b", "1", file.getId(), requestId);
        assertEquals(row.getId(), again.getId());
        verify(billing, times(1)).charge(eq("acct-a"), eq(5L), anyString(), anyString());
    }

    // ==================== 门铃：新命令行即刻叫 B 来取 ====================

    @Test
    @DisplayName("同一投送请求重复到达：后到的那次不删先到那份的中转原件，接收端仍能取到")
    void aDuplicatePushKeepsTheContentOfTheFirst() throws Exception {
        when(billing.charge(any(), anyLong(), anyString(), anyString()))
                .thenReturn(new TransferBillingClient.ChargeResult(2, "ledger-dup"));
        Project p = newProject(USER_A, "重复投送的项目");
        byte[] content = "duplicate push".getBytes(StandardCharsets.UTF_8);
        ProjectFile file = projectFileService.createFile(p.getId(), null, "dup.txt", "txt",
                (long) content.length, null, null, USER_A);
        storageFactory.getStorageService().save(file.getFilePath(), new ByteArrayInputStream(content));
        // 有账户行时两次投送会排队，撞不到一起；没有行可锁时才会
        jdbc.update("delete from app_users where id = ?", USER_A);
        String requestId = newRequestId();
        var first = new java.util.concurrent.atomic.AtomicReference<MobileTransferRequest>();
        var entered = new java.util.concurrent.atomic.AtomicBoolean();
        // 后到的那次已经查过「没有这一行」、写好暂存；先到的那次在它建行之前提交
        doAnswer(call -> {
            Object stored = call.callRealMethod();
            if (entered.compareAndSet(false, true)) {
                Thread other = new Thread(() -> first.set(service.push(USER_A, "dev-b", "1", file.getId(), requestId)));
                other.start();
                other.join(30_000);
            }
            return stored;
        }).when(blobStoreSpy).put(eq(USER_A), eq(requestId), any(), anyLong());

        try {
            MobileTransferRequest second = service.push(USER_A, "dev-b", "1", file.getId(), requestId);
            assertEquals(first.get().getId(), second.getId());
        } catch (RuntimeException conflict) {
            // 撞约束后事务不能再读时报错也可以：客户端用同一编号重试即拿到先到的那一行
            if (first.get() == null) throw conflict;
        }

        assertNotNull(first.get(), "先到的那次应已存好");
        MobileTransferRequest row = transferRepository.findByUserIdAndRequestId(USER_A, requestId).orElseThrow();
        assertEquals("STAGED", row.getStatus());
        try (var in = service.content(USER_A, row.getId()).stream()) {
            assertArrayEquals(content, in.readAllBytes());
        }
        assertEquals(row.getId(), service.push(USER_A, "dev-b", "1", file.getId(), requestId).getId());
    }

    @Test
    @DisplayName("同一投送请求同时到达：后到的等先到的办完，只扣一次、不退款、原件只写一次")
    void simultaneousDuplicatePushesChargeAndStageOnce() throws Exception {
        User user = new User();
        user.setUsername("push-" + UUID.randomUUID());
        user.setPassword("x");
        user.setDisplayName("投送测试");
        Long userId = userRepository.save(user).getId();
        bindAccount(userId, "acct-dup");
        directory(userId, "dev-b", "1");
        when(billing.charge(any(), anyLong(), anyString(), anyString()))
                .thenReturn(new TransferBillingClient.ChargeResult(2, "ledger-same"));
        Project p = newProject(userId, "同时投送的项目");
        byte[] content = "simultaneous push".getBytes(StandardCharsets.UTF_8);
        ProjectFile file = projectFileService.createFile(p.getId(), null, "same.txt", "txt",
                (long) content.length, null, null, userId);
        storageFactory.getStorageService().save(file.getFilePath(), new ByteArrayInputStream(content));
        String requestId = newRequestId();
        var firstStaging = new java.util.concurrent.CountDownLatch(1);
        var secondDone = new java.util.concurrent.CountDownLatch(1);
        var puts = new java.util.concurrent.atomic.AtomicInteger();
        // 先到的停在暂存这一步，让后到的有机会往下走；后到的若也走到暂存，就让它失败
        doAnswer(call -> {
            if (puts.incrementAndGet() > 1) throw new IllegalStateException("disk full");
            firstStaging.countDown();
            secondDone.await(700, java.util.concurrent.TimeUnit.MILLISECONDS);
            return call.callRealMethod();
        }).when(blobStoreSpy).put(eq(userId), eq(requestId), any(), anyLong());

        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> service.push(userId, "dev-b", "1", file.getId(), requestId));
            assertTrue(firstStaging.await(30, java.util.concurrent.TimeUnit.SECONDS));
            var second = pool.submit(() -> {
                try {
                    return service.push(userId, "dev-b", "1", file.getId(), requestId);
                } finally {
                    secondDone.countDown();
                }
            });
            Long id = first.get(30, java.util.concurrent.TimeUnit.SECONDS).getId();
            verify(billing, never()).refund(any(), any(), any());
            assertEquals(id, second.get(30, java.util.concurrent.TimeUnit.SECONDS).getId());
            verify(billing, times(1)).charge(any(), anyLong(), anyString(), anyString());
            verify(billing, never()).refund(any(), any(), any());
            assertEquals(1, puts.get());
            try (var in = service.content(userId, id).stream()) {
                assertArrayEquals(content, in.readAllBytes());
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("LIST/PULL/PUSH 建行后各按一次门铃（kind=transfer）；按不响也不影响建行")
    void newCommandRowsNudgeTheTargetDesktop() {
        relayStore.touchDevice(USER_A, "dev-a");
        when(desktopStream.nudge(anyLong(), anyString(), anyString())).thenReturn(false);
        when(billing.charge(eq("acct-a"), anyLong(), anyString(), anyString()))
                .thenReturn(new TransferBillingClient.ChargeResult(1, "ledger-n"));

        service.list(USER_A, "dev-a", "42", newRequestId());
        verify(desktopStream, times(1)).nudge(USER_A, "dev-a", "transfer");

        service.pull(USER_A, "dev-a", "42", "file-1", "a.pdf", 10, newRequestId());
        verify(desktopStream, times(2)).nudge(USER_A, "dev-a", "transfer");

        Project project = newProject(USER_A, "门铃项目");
        ProjectFile folder = projectFileService.createFolder(project.getId(), null, "文件夹", USER_A);
        ProjectFile file = projectFileService.createFile(project.getId(), folder.getId(), "n.txt",
                "txt", 5L, null, null, USER_A);
        MobileTransferRequest pushed = service.push(USER_A, "dev-b", "1", file.getId(), newRequestId());
        assertEquals("STAGED", pushed.getStatus());
        verify(desktopStream).nudge(USER_A, "dev-b", "transfer");
    }

    @Test
    @DisplayName("门铃抛异常不许挡住建行（B 的 60 秒轮询兜底）")
    void nudgeFailureNeverBreaksCommandCreation() {
        relayStore.touchDevice(USER_A, "dev-a");
        when(desktopStream.nudge(anyLong(), anyString(), anyString())).thenThrow(new IllegalStateException("boom"));

        MobileTransferRequest row = service.list(USER_A, "dev-a", "42", newRequestId());
        assertEquals("PENDING", row.getStatus());
    }

    @Test
    @DisplayName("同一 requestId 重放不再按门铃：LIST/PULL/PUSH 三条路口径一致")
    void idempotentReplayDoesNotRingTheDoorbellAgain() {
        relayStore.touchDevice(USER_A, "dev-a");
        when(desktopStream.nudge(anyLong(), anyString(), anyString())).thenReturn(true);
        when(billing.charge(eq("acct-a"), anyLong(), anyString(), anyString()))
                .thenReturn(new TransferBillingClient.ChargeResult(1, "ledger-replay"));

        String listId = newRequestId();
        service.list(USER_A, "dev-a", "42", listId);
        service.list(USER_A, "dev-a", "42", listId);
        verify(desktopStream, times(1)).nudge(USER_A, "dev-a", "transfer");

        String pullId = newRequestId();
        service.pull(USER_A, "dev-a", "42", "file-1", "a.pdf", 10, pullId);
        service.pull(USER_A, "dev-a", "42", "file-1", "a.pdf", 10, pullId);
        verify(desktopStream, times(2)).nudge(USER_A, "dev-a", "transfer");

        Project project = newProject(USER_A, "门铃重放项目");
        ProjectFile folder = projectFileService.createFolder(project.getId(), null, "文件夹", USER_A);
        ProjectFile file = projectFileService.createFile(project.getId(), folder.getId(), "n.txt",
                "txt", 5L, null, null, USER_A);
        String pushId = newRequestId();
        service.push(USER_A, "dev-b", "1", file.getId(), pushId);
        service.push(USER_A, "dev-b", "1", file.getId(), pushId);
        verify(desktopStream, times(1)).nudge(USER_A, "dev-b", "transfer");
    }

    @Test
    @DisplayName("在线闸拒绝时不按门铃")
    void rejectedCommandDoesNotNudge() {
        assertThrows(IllegalArgumentException.class,
                () -> service.list(USER_A, "dev-never-seen", "42", newRequestId()));
        verify(desktopStream, never()).nudge(anyLong(), anyString(), anyString());
    }

    // ==================== billing 未配置：DISABLED 文案 ====================

    @Test
    @DisplayName("billing 未配置（DISABLED）：quote 直接给出可读文案，不发请求")
    void quoteFailsWithDisabledMessageWhenBillingUnconfigured() {
        when(billing.quote(anyString(), anyLong()))
                .thenThrow(new TransferBillingClient.TransferBillingException(
                        TransferBillingClient.TransferBillingException.Kind.DISABLED,
                        "跨设备传输未在此服务器开通"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.quote(USER_A, 1024));
        assertEquals("跨设备传输未在此服务器开通", e.getMessage());
    }

    @Test
    @DisplayName("billing 网络失败（UNAVAILABLE）翻成「稍后再试」，绝不免费放行")
    void chargeUnavailableNeverFreelyProceeds() {
        relayStore.touchDevice(USER_A, "dev-a");
        when(billing.charge(anyString(), anyLong(), anyString(), anyString()))
                .thenThrow(new TransferBillingClient.TransferBillingException(
                        TransferBillingClient.TransferBillingException.Kind.UNAVAILABLE, "计费服务暂不可用，请稍后再试"));
        String requestId = newRequestId();
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> service.pull(
                USER_A, "dev-a", "42", "file-1", "a.pdf", 100, requestId));
        assertTrue(e.getMessage().contains("暂不可用"), "实际: " + e.getMessage());
        assertTrue(transferRepository.findByUserIdAndRequestId(USER_A, requestId).isEmpty());
    }

    // ==================== fail/cancel：退款 ====================

    @Test
    @DisplayName("cancel：LIST PENDING 可取消（不扣费，不发起退款）")
    void cancelListRequestNoRefundNeeded() {
        relayStore.touchDevice(USER_A, "dev-a");
        MobileTransferRequest row = service.list(USER_A, "dev-a", "42", newRequestId());
        service.cancel(USER_A, row.getId());
        assertEquals("FAILED", transferRepository.findById(row.getId()).orElseThrow().getStatus());
        verifyNoInteractions(billing);
    }

    @Test
    @DisplayName("cancel：PULL PENDING 取消会触发退款")
    void cancelPullRequestRefunds() {
        relayStore.touchDevice(USER_A, "dev-a");
        when(billing.charge(anyString(), anyLong(), anyString(), anyString()))
                .thenReturn(new TransferBillingClient.ChargeResult(4, "ledger-6"));
        MobileTransferRequest row = service.pull(USER_A, "dev-a", "42", "file-1", "a.pdf", 10, newRequestId());

        service.cancel(USER_A, row.getId());

        MobileTransferRequest after = transferRepository.findById(row.getId()).orElseThrow();
        assertEquals("FAILED", after.getStatus());
        assertNotNull(after.getRefundedAt());
        verify(billing).refund(eq("acct-a"), eq("ledger-6"), eq("xferrf-" + row.getRequestId()));
    }

    @Test
    @DisplayName("fail：B 报确定性失败——已扣费的行退款+删 blob；已经是终态的再调是幂等 no-op")
    void failRefundsAndIsIdempotent() {
        relayStore.touchDevice(USER_A, "dev-a");
        when(billing.charge(anyString(), anyLong(), anyString(), anyString()))
                .thenReturn(new TransferBillingClient.ChargeResult(2, "ledger-7"));
        MobileTransferRequest row = service.pull(USER_A, "dev-a", "42", "file-1", "a.pdf", 10, newRequestId());

        service.fail(USER_A, row.getId(), "项目不存在");
        MobileTransferRequest failed = transferRepository.findById(row.getId()).orElseThrow();
        assertEquals("FAILED", failed.getStatus());
        assertEquals("项目不存在", failed.getErrorMessage());
        assertNotNull(failed.getRefundedAt());

        // 再调一次：已是终态，幂等 no-op，不重复退款
        service.fail(USER_A, row.getId(), "again");
        verify(billing, times(1)).refund(anyString(), anyString(), anyString());
    }

    // ==================== TTL 退款重试 ====================

    @Test
    @DisplayName("TTL 清扫：PULL PENDING 超 24 小时过期+删 blob+退款；退款失败时下一轮清扫继续重试")
    void cleanupExpiresPullPendingAndRetriesFailedRefund() {
        relayStore.touchDevice(USER_A, "dev-a");
        when(billing.charge(anyString(), anyLong(), anyString(), anyString()))
                .thenReturn(new TransferBillingClient.ChargeResult(6, "ledger-8"));
        // 第一轮清扫退款失败，第二轮成功——验证"下一轮清扫兜底重试"这条不变式
        doThrow(new RuntimeException("网络抖动"))
                .doNothing()
                .when(billing).refund(eq("acct-a"), eq("ledger-8"), anyString());

        MobileTransferRequest row = service.pull(USER_A, "dev-a", "42", "file-1", "a.pdf", 10, newRequestId());
        row = transferRepository.findById(row.getId()).orElseThrow();
        row.setCreatedAt(LocalDateTime.now().minusHours(25));
        row.setUpdatedAt(row.getCreatedAt());
        transferRepository.saveAndFlush(row);

        service.cleanupExpired();
        MobileTransferRequest afterFirstSweep = transferRepository.findById(row.getId()).orElseThrow();
        assertEquals("EXPIRED", afterFirstSweep.getStatus());
        assertNull(afterFirstSweep.getRefundedAt(), "第一轮退款失败，refundedAt 应留空等下一轮重试");

        service.cleanupExpired();
        MobileTransferRequest afterSecondSweep = transferRepository.findById(row.getId()).orElseThrow();
        assertNotNull(afterSecondSweep.getRefundedAt(), "第二轮清扫应该补上退款");

        verify(billing, times(2)).refund(eq("acct-a"), eq("ledger-8"), anyString());
    }

    @Test
    @DisplayName("TTL 清扫：LIST PENDING 超 10 分钟过期（不扣费，不需要退款）")
    void cleanupExpiresListPending() {
        relayStore.touchDevice(USER_A, "dev-a");
        MobileTransferRequest row = service.list(USER_A, "dev-a", "42", newRequestId());
        row = transferRepository.findById(row.getId()).orElseThrow();
        row.setCreatedAt(LocalDateTime.now().minusMinutes(11));
        row.setUpdatedAt(row.getCreatedAt());
        transferRepository.saveAndFlush(row);

        service.cleanupExpired();
        assertEquals("EXPIRED", transferRepository.findById(row.getId()).orElseThrow().getStatus());
        verifyNoInteractions(billing);
    }

    // ==================== 案卷删除后（dev-board#3063） ====================

    @Test
    @DisplayName("案卷删除：办完的记录只留费用，文件名、清单、文件编号和失败原因都清掉；别的案卷、设备、用户的不动")
    void aDeletedCaseLeavesOnlyWhatTheChargeNeeds() {
        List<MobileTransferRequest> gone = List.of(finished(USER_A, "dev-a", "42", "PULL", "DELIVERED"),
                finished(USER_A, "dev-a", "42", "LIST", "DONE"), finished(USER_A, "dev-a", "42", "PULL", "FAILED"),
                finished(USER_A, "dev-a", "42", "PUSH", "EXPIRED"));
        List<MobileTransferRequest> kept = List.of(finished(USER_A, "dev-a", "1", "PULL", "DELIVERED"),
                finished(USER_A, "dev-b", "42", "PULL", "DELIVERED"), finished(USER_B, "dev-a", "42", "PULL", "DELIVERED"));

        service.endForDeletedProject(USER_A, "dev-a", "42");

        for (MobileTransferRequest before : gone) {
            MobileTransferRequest after = transferRepository.findById(before.getId()).orElseThrow();
            assertNoContent(after);
            assertEquals(before.getStatus(), after.getStatus());
            assertEquals(before.getRequestId(), after.getRequestId());
            assertEquals(7, after.getChargedCredits());
            assertEquals("ledger-old", after.getChargeLedgerId());
            assertEquals(10L, after.getFileSize());
            assertNotNull(after.getRefundedAt());
        }
        for (MobileTransferRequest before : kept) {
            MobileTransferRequest after = transferRepository.findById(before.getId()).orElseThrow();
            assertEquals("secret.pdf", after.getFileName());
            assertEquals("[\"secret.pdf\"]", after.getPayloadJson());
            assertEquals("file-9", after.getRemoteFileId());
            assertEquals("could not read secret.pdf", after.getErrorMessage());
        }
        verify(billing, never()).refund(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("案卷删除：没办完的结束并退款一次，中转原件删掉；再来一次什么都不变")
    void whatWasStillOpenIsEndedAndRefundedOnce() throws Exception {
        relayStore.touchDevice(USER_A, "dev-a");
        when(billing.charge(anyString(), anyLong(), anyString(), anyString()))
                .thenReturn(new TransferBillingClient.ChargeResult(4, "ledger-pull"), new TransferBillingClient.ChargeResult(5, "ledger-staged"),
                        new TransferBillingClient.ChargeResult(6, "ledger-push"));
        MobileTransferRequest listing = service.list(USER_A, "dev-a", "42", newRequestId());
        MobileTransferRequest pulling = service.pull(USER_A, "dev-a", "42", "file-1", "secret.pdf", 10, newRequestId());
        MobileTransferRequest staged = service.pull(USER_A, "dev-a", "42", "file-2", "secret.pdf", 5, newRequestId());
        service.upload(USER_A, staged.getId(), new ByteArrayInputStream("bytes".getBytes(StandardCharsets.UTF_8)), 5);
        MobileTransferRequest pushed = service.push(USER_A, "dev-a", "42", ownFile().getId(), newRequestId());
        List<String> originals = List.of(transferRepository.findById(staged.getId()).orElseThrow().getStoragePath(), pushed.getStoragePath());
        for (String original : originals) assertTrue(blobStoreSpy.exists(original));

        for (int time = 0; time < 2; time++) {
            service.endForDeletedProject(USER_A, "dev-a", "42");

            for (MobileTransferRequest before : List.of(listing, pulling, staged, pushed)) {
                MobileTransferRequest after = transferRepository.findById(before.getId()).orElseThrow();
                assertEquals("FAILED", after.getStatus());
                assertNoContent(after);
                assertNull(after.getStoragePath());
                assertEquals(before.getChargedCredits(), after.getChargedCredits());
                assertEquals(before.getChargeLedgerId() != null, after.getRefundedAt() != null);
            }
            for (String original : originals) assertFalse(blobStoreSpy.exists(original), "中转原件还在");
            verify(billing, times(3)).refund(anyString(), anyString(), anyString());
        }
        verify(billing).refund("acct-a", "ledger-pull", "xferrf-" + pulling.getRequestId());
        verify(billing).refund("acct-a", "ledger-staged", "xferrf-" + staged.getRequestId());
        verify(billing).refund("acct-a", "ledger-push", "xferrf-" + pushed.getRequestId());
    }

    @Test
    @DisplayName("案卷删除：当时没退成的，照旧由定时补退退掉")
    void aRefundThatFailedIsRetriedAfterTheCaseIsGone() {
        relayStore.touchDevice(USER_A, "dev-a");
        when(billing.charge(anyString(), anyLong(), anyString(), anyString()))
                .thenReturn(new TransferBillingClient.ChargeResult(4, "ledger-late"));
        doThrow(new RuntimeException("offline")).doNothing().when(billing).refund(anyString(), eq("ledger-late"), anyString());
        MobileTransferRequest row = service.pull(USER_A, "dev-a", "42", "file-1", "secret.pdf", 10, newRequestId());

        service.endForDeletedProject(USER_A, "dev-a", "42");
        MobileTransferRequest ended = transferRepository.findById(row.getId()).orElseThrow();
        assertEquals("FAILED", ended.getStatus());
        assertNoContent(ended);
        assertNull(ended.getRefundedAt());

        service.cleanupExpired();
        assertNotNull(transferRepository.findById(row.getId()).orElseThrow().getRefundedAt());
    }

    @Test
    @DisplayName("案卷删除：电脑晚到的清单不再收，文件名不会写回来")
    void aLateFileListIsRefused() {
        relayStore.touchDevice(USER_A, "dev-a");
        MobileTransferRequest row = service.list(USER_A, "dev-a", "42", newRequestId());
        relayStore.removeDirectoryEntry(USER_A, "dev-a", "42");
        service.endForDeletedProject(USER_A, "dev-a", "42");

        assertThrows(IllegalArgumentException.class, () -> service.submitFiles(USER_A, row.getId(),
                List.of(Map.of("id", "1", "name", "secret.pdf", "path", "secret.pdf", "size", 1)), 1));

        assertNoContent(transferRepository.findById(row.getId()).orElseThrow());
        assertTrue(manifests.findByUserIdAndDeviceIdAndProjectKey(USER_A, "dev-a", "42").isEmpty());
    }

    @Test
    @DisplayName("案卷删除：目录已撤、传输还没结束的空当里交来的清单也不收")
    void aFileListSentBetweenTheTwoStepsIsRefused() {
        relayStore.touchDevice(USER_A, "dev-a");
        MobileTransferRequest row = service.list(USER_A, "dev-a", "42", newRequestId());
        relayStore.removeDirectoryEntry(USER_A, "dev-a", "42");

        assertThrows(IllegalArgumentException.class, () -> service.submitFiles(USER_A, row.getId(),
                List.of(Map.of("id", "1", "name", "secret.pdf", "path", "secret.pdf", "size", 1)), 1));

        assertTrue(manifests.findByUserIdAndDeviceIdAndProjectKey(USER_A, "dev-a", "42").isEmpty());
    }

    @Test
    @DisplayName("案卷删除：正在删时到的查清单、拉取和清单应答都等它删完，再说项目不存在，不扣费")
    void whatArrivesDuringTheDeletionWaitsForItAndIsRefused() throws Exception {
        User user = new User();
        user.setUsername("deleting-" + UUID.randomUUID());
        user.setPassword("x");
        user.setDisplayName("Synthetic");
        Long userId = userRepository.save(user).getId();
        bindAccount(userId, "acct-deleting");
        directory(userId, "dev-a", "42", "1");
        relayStore.touchDevice(userId, "dev-a");
        when(billing.charge(any(), anyLong(), anyString(), anyString()))
                .thenReturn(new TransferBillingClient.ChargeResult(2, "ledger-none"));
        Long listing = service.list(userId, "dev-a", "42", newRequestId()).getId();
        var deleting = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            var deletion = pool.submit(() -> new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(status -> {
                relayStore.removeDirectoryEntry(userId, "dev-a", "42");
                deleting.countDown();
                try {
                    release.await(8, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }));
            assertTrue(deleting.await(20, java.util.concurrent.TimeUnit.SECONDS));
            Map<String, java.util.concurrent.Future<?>> late = new java.util.LinkedHashMap<>();
            late.put("list", pool.submit(() -> service.list(userId, "dev-a", "42", newRequestId())));
            late.put("pull", pool.submit(() -> service.pull(userId, "dev-a", "42", "file-1", "secret.pdf", 10, newRequestId())));
            late.put("submit", pool.submit(() -> service.submitFiles(userId, listing,
                    List.of(Map.of("id", "1", "name", "secret.pdf", "path", "secret.pdf", "size", 1)), 1)));
            Thread.sleep(700);
            late.forEach((what, call) -> assertFalse(call.isDone(), what + " 没有等案卷删完"));
            release.countDown();
            deletion.get(20, java.util.concurrent.TimeUnit.SECONDS);
            for (var call : late.values()) {
                var refused = assertThrows(java.util.concurrent.ExecutionException.class, () -> call.get(20, java.util.concurrent.TimeUnit.SECONDS));
                assertEquals("项目不存在", refused.getCause().getMessage());
            }
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        assertEquals(1, transferRepository.findByUserId(userId).size());
        assertTrue(manifests.findByUserIdAndDeviceIdAndProjectKey(userId, "dev-a", "42").isEmpty());
        verify(billing, never()).charge(any(), anyLong(), anyString(), anyString());
    }

    @Test
    @DisplayName("案卷删除：已经不在电脑目录里的案卷，查清单、拉取、投送都在扣费之前拒绝")
    void nothingNewStartsForACaseThatIsGone() throws Exception {
        relayStore.touchDevice(USER_A, "dev-a");
        when(billing.charge(anyString(), anyLong(), anyString(), anyString()))
                .thenReturn(new TransferBillingClient.ChargeResult(4, "ledger-none"));
        Long file = ownFile().getId();
        relayStore.removeDirectoryEntry(USER_A, "dev-a", "42");

        for (org.junit.jupiter.api.function.Executable start : List.<org.junit.jupiter.api.function.Executable>of(
                () -> service.list(USER_A, "dev-a", "42", newRequestId()),
                () -> service.pull(USER_A, "dev-a", "42", "file-1", "secret.pdf", 10, newRequestId()),
                () -> service.pullIntoProject(USER_A, "dev-a", "42", "file-1", "secret.pdf", 10, newRequestId(), null),
                () -> service.push(USER_A, "dev-a", "42", file, newRequestId()))) {
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, start);
            assertTrue(refused.getMessage().contains("项目不存在"), refused.getMessage());
        }

        assertEquals(0, transferRepository.count());
        verify(billing, never()).charge(anyString(), anyLong(), anyString(), anyString());
        verify(desktopStream, never()).nudge(any(), any(), any());
    }

    @Test
    @DisplayName("案卷删除：删除前读到的旧行后存，也不会把文件名写回来")
    void anOlderCopyOfTheRowDoesNotBringTheNameBack() {
        Long id = finished(USER_A, "dev-a", "42", "PULL", "DELIVERED").getId();
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(status -> {
            MobileTransferRequest older = transferRepository.findById(id).orElseThrow();
            java.util.concurrent.CompletableFuture.runAsync(() -> service.endForDeletedProject(USER_A, "dev-a", "42")).join();
            older.setFileSize(11L);
        });
        MobileTransferRequest after = transferRepository.findById(id).orElseThrow();
        assertEquals(11L, after.getFileSize());
        assertNoContent(after);
    }

    /** 早已办完的一笔：每一列能带内容的都带着。 */
    private MobileTransferRequest finished(Long userId, String deviceId, String key, String kind, String status) {
        MobileTransferRequest row = new MobileTransferRequest();
        row.setUserId(userId); row.setRequestId(newRequestId()); row.setKind(kind); row.setStatus(status);
        row.setDeviceId(deviceId); row.setProjectKey(key); row.setRemoteFileId("file-9"); row.setFileName("secret.pdf");
        row.setFileSize(10L); row.setPayloadJson("[\"secret.pdf\"]"); row.setErrorMessage("could not read secret.pdf");
        row.setChargedCredits(7); row.setChargeLedgerId("ledger-old"); row.setRefundedAt(LocalDateTime.now());
        row.setCreatedAt(LocalDateTime.now()); row.setUpdatedAt(LocalDateTime.now());
        return transferRepository.saveAndFlush(row);
    }

    private ProjectFile ownFile() throws Exception {
        Project project = newProject(USER_A, "Synthetic source");
        byte[] content = "synthetic".getBytes(StandardCharsets.UTF_8);
        ProjectFile file = projectFileService.createFile(project.getId(), null, "secret.txt", "txt", (long) content.length, null, null, USER_A);
        storageFactory.getStorageService().save(file.getFilePath(), new ByteArrayInputStream(content));
        return file;
    }

    /** 失败的仍要说一句为什么，但不能带文件名。 */
    private static void assertNoContent(MobileTransferRequest row) {
        assertNull(row.getFileName());
        assertNull(row.getPayloadJson());
        assertNull(row.getRemoteFileId());
        if ("FAILED".equals(row.getStatus())) assertEquals("电脑上已删除这个项目，传输已结束", row.getErrorMessage());
        else assertNull(row.getErrorMessage());
    }
}
