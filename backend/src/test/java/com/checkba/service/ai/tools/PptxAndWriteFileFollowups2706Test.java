// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.tools;

import com.checkba.config.AiModelProperties;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.User;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.LangText;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.AiDocxExportService;
import com.checkba.service.ai.BackgroundTaskService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.PlatformAiChannel;
import com.checkba.service.ai.PptOutcome;
import com.checkba.service.ai.PptxServiceClient;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.mobile.CloudBillingText;
import com.checkba.service.mobile.CloudNoSpaceException;
import com.checkba.service.mobile.CloudQuotaFullException;
import com.checkba.service.mobile.CloudStorageQuotaService;
import com.checkba.service.mobile.MobileBillingClient;
import com.checkba.service.mobile.MobileBillingFailureException;
import com.checkba.service.mobile.MobileBillingKind;
import com.checkba.service.mobile.MobileBillingService;
import com.checkba.storage.LocalFileStorageService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageProperties;
import com.checkba.storage.StorageServiceFactory;
import com.checkba.version.ProjectRepoService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * dev-board#2706 七个小问题的回归测试（在 Linux 区分大小写盘与 macOS 上均实际执行，不跳过）。
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({CloudStorageQuotaService.class, ProjectFileService.class, AiDocxExportService.class})
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:pptx-filetools-2706;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop",
        "storage.subscription-quota.enabled=true"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PptxAndWriteFileFollowups2706Test {

    @TempDir Path dir;
    @Autowired ProjectFileService service;
    @Autowired AiDocxExportService export;
    @Autowired CloudStorageQuotaService quotaService;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ProjectFileRepository files;
    @Autowired ProjectRepository projects;
    @Autowired UserRepository users;
    @MockBean MobileBillingService billing;
    @MockBean StorageServiceFactory storages;
    @MockBean com.checkba.service.ai.ProjectRagService rag;
    @MockBean com.checkba.version.WorkSessionService sessions;
    @MockBean com.checkba.service.UserService userService;
    @MockBean com.checkba.service.telemetry.TelemetryService telemetry;
    @MockBean com.checkba.service.evidence.EvidenceLinkService evidence;
    @MockBean com.checkba.service.ai.StyleProfileResolver styles;

    private ProjectStorageResolver resolver;
    private LocalFileStorageService storage;
    private Long project;
    private Long user;
    private Path root;

    @BeforeEach
    void setUp() throws Exception {
        LangText.reset();
        StorageProperties props = new StorageProperties();
        props.getLocal().setRootPath(dir.toString());
        resolver = new ProjectStorageResolver(props, null);
        storage = spy(new LocalFileStorageService(resolver));
        when(storages.getStorageService()).thenReturn(storage);
        when(styles.resolve(any(), any())).thenReturn(com.checkba.util.style.StyleProfiles.houseDefault());

        User owner = new User();
        owner.setUsername("u2706-" + java.util.UUID.randomUUID());
        owner.setDisplayName("Test");
        owner.setPassword("test-only");
        owner.setRole("LAWYER");
        user = users.saveAndFlush(owner).getId();

        Project p = new Project();
        p.setName("案卷");
        p.setProjectType("BLANK");
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(user);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(p.getCreatedAt());
        project = projects.saveAndFlush(p).getId();
        root = resolver.projectRoot(project);
        Files.createDirectories(root);
        ProjectContextHolder.setProjectId(String.valueOf(project));
        space(CloudStorageQuotaService.PRO_BYTES);
    }

    @AfterEach
    void tearDown() {
        ProjectContextHolder.clear();
        ToolContextHolder.clear();
        LangText.reset();
        ReflectionTestUtils.setField(quotaService, "enabled", true);
    }

    private void space(long bytes) {
        if (bytes <= 0) {
            when(billing.balance(anyLong())).thenThrow(new MobileBillingFailureException(MobileBillingKind.NOT_CONNECTED, "none"));
        } else {
            doReturn(new MobileBillingClient.BalanceResult(0, "CNY", "paid", Map.of("active", true,
                    "expiresAt", Instant.now().plusSeconds(3600).toString(), "cloudStorageBytes", bytes))).when(billing).balance(anyLong());
        }
    }

    private PptxTools pptxTools(PptxServiceClient client, EditorBridgeService bridge, BackgroundTaskService tasks) {
        ChatModelFactory models = mock(ChatModelFactory.class);
        when(models.modelForOtherProcess(any())).thenAnswer(i -> i.getArgument(0));
        when(models.resolveProvider()).thenReturn(AiModelProperties.Provider.OPENROUTER);
        when(models.resolveOpenRouterApiKey()).thenReturn("sk-test");
        when(models.resolveOpenRouterBaseUrl()).thenReturn("https://openrouter.ai/api/v1");
        when(models.resolveDefaultModel()).thenReturn("deepseek/deepseek-v4");
        AiModelProperties aiProps = mock(AiModelProperties.class);
        when(aiProps.getOpenRouter()).thenReturn(new AiModelProperties.OpenRouter());
        PptxTools tools = new PptxTools(client, service, files, bridge, storages, aiProps, tasks,
                models, mock(PlatformAiChannel.class), resolver,
                mock(com.checkba.service.pack.NativePackService.class));
        if (org.springframework.util.ReflectionUtils.findField(PptxTools.class, "transactionManager") != null) {
            ReflectionTestUtils.setField(tools, "transactionManager", transactions);
        }
        return tools;
    }

    @Test
    @DisplayName("#1 导出可编辑 PPT 的临时名 .pptx-export-… 在版本记录排除表里，且 AI 按名搜文件忽略它")
    void pptxExportTempFileIsExcludedFromVersioningAndAiFileSearch() throws Exception {
        // 1a. Version control info/exclude contains .pptx-export-*
        ProjectRepoService repos = new ProjectRepoService(resolver);
        repos.init(project, "Tester", "tester@example.invalid");
        Path exclude = dir.resolve("repos").resolve("project-" + project + ".git").resolve("info").resolve("exclude");
        String excludeText = Files.readString(exclude, StandardCharsets.UTF_8);
        assertTrue(excludeText.lines().map(String::trim).anyMatch(l -> l.equals(".pptx-export-*")),
                "info/exclude 缺少 .pptx-export-* 规则: " + excludeText);

        // 1b. AI search_project_files ignores .pptx-export-*.pptx
        Files.writeString(root.resolve("report.pptx"), "ok", StandardCharsets.UTF_8);
        Files.writeString(root.resolve(".pptx-export-12345.pptx"), "tmp", StandardCharsets.UTF_8);
        FileTools fileTools = new FileTools(service, files, mock(EditorBridgeService.class), null, resolver, null, export, styles, null);
        String found = fileTools.search_project_files("*.pptx", null);
        assertTrue(found.contains("report.pptx"), found);
        assertFalse(found.contains(".pptx-export-12345.pptx"), "AI 按名搜文件不应返回 .pptx-export- 临时文件: " + found);
    }

    @Test
    @DisplayName("#2 登记成功、收尾出错时保留 PPTX服务项目ID、重名处理与实际登记文件名")
    void finishingUpFailureAfterRegistrationIncludesProjectIdRenameNoticeAndRegisteredName() throws Exception {
        // Seed an existing file so requested "报告.pptx" gets renamed
        service.createFileWithContent(project, null, "报告.pptx", "pptx", user,
                ProjectFileService.ConflictPolicy.FAIL, new byte[]{1, 2}, null);

        PptxServiceClient client = mock(PptxServiceClient.class);
        when(client.isHealthy()).thenReturn(true);
        PptxServiceClient.PptxGenerationResult ok = new PptxServiceClient.PptxGenerationResult();
        ok.setSuccess(true);
        ok.setProjectId("svc-rename-99");
        ok.setPagesCount(6);
        when(client.generatePptxWithProgress(anyString(), anyString(), any(), anyString(), any(), anyBoolean(), any()))
                .thenAnswer(inv -> {
                    Files.write(Path.of((String) inv.getArgument(3)), new byte[]{'P', 'K', 3, 4});
                    return ok;
                });

        EditorBridgeService bridge = mock(EditorBridgeService.class);
        doThrow(new RuntimeException("SSE closed")).when(bridge).sendClientAction(eq("refresh_files"), any(), any());
        BackgroundTaskService tasks = mock(BackgroundTaskService.class);
        when(tasks.registerTask(any(), any(), any(), any())).thenReturn("task-fin");

        // Also test when createOrUpdateFile returns a renamed ProjectFile different from initial requestedName
        ProjectFileService spyFiles = spy(service);
        PptxTools tools = pptxTools(client, bridge, tasks);
        ReflectionTestUtils.setField(tools, "projectFileService", spyFiles);

        String out = tools.performPptGenerationWithProgress("汇报", project, null, "报告", null, "zh",
                "deepseek/deepseek-v4", "conv-1", user, false);

        assertFalse(out.startsWith("错误"), out);
        assertEquals("succeeded", PptOutcome.payload(out, null).get("status"), out);
        assertTrue(out.contains("- 文件名: 报告 (1).pptx"), "应记录实际改名后的文件名: " + out);
        assertTrue(out.contains("svc-rename-99"), "收尾出错返回缺少 PPTX服务项目ID: " + out);
        assertTrue(out.contains("- 重名处理: "), "收尾出错返回缺少重名处理说明: " + out);
        // Also verify when createOrUpdateFile returns a renamed ProjectFile whose name differs from initial place
        ProjectFileService renamedFiles = mock(ProjectFileService.class);
        when(renamedFiles.availablePlace(eq(project), isNull(), eq("报告.pptx")))
                .thenReturn(new ProjectFileService.NewFilePlace("报告.pptx", "projects/" + project + "/报告.pptx"));
        ProjectFile renamedRow = new ProjectFile();
        renamedRow.setId(88L);
        renamedRow.setName("报告 (2).pptx");
        when(renamedFiles.createOrUpdateFile(eq(project), isNull(), eq("报告.pptx"), eq("pptx"), anyLong(), anyString(), anyString(), anyLong()))
                .thenReturn(renamedRow);
        PptxTools renamedTools = pptxTools(client, bridge, tasks);
        ReflectionTestUtils.setField(renamedTools, "projectFileService", renamedFiles);
        ReflectionTestUtils.setField(renamedTools, "transactionManager", null);
        // Clean target so publish can place 报告.pptx in this mocked scenario
        Files.deleteIfExists(root.resolve("报告.pptx"));
        String out2 = renamedTools.performPptGenerationWithProgress("汇报", project, null, "报告", null, "zh",
                "deepseek/deepseek-v4", "conv-1", user, false);
        assertTrue(out2.contains("- 文件名: 报告 (2).pptx"), "收尾出错返回应使用已登记的实际文件名: " + out2);
        assertTrue(out2.contains("svc-rename-99"), out2);
        assertTrue(out2.contains("- 重名处理: "), out2);
    }

    @Test
    @DisplayName("#3 补页登记成功后 rememberServiceProject 抛错，仍返回成功且不删已登记文件")
    void regeneratedDeckSurvivesRememberServiceProjectFailure() throws Exception {
        PptxServiceClient client = mock(PptxServiceClient.class);
        EditorBridgeService bridge = mock(EditorBridgeService.class);
        BackgroundTaskService tasks = mock(BackgroundTaskService.class);
        ProjectFileRepository failingRepo = mock(ProjectFileRepository.class);
        when(failingRepo.save(any(ProjectFile.class))).thenThrow(new RuntimeException("meta save boom"));
        when(failingRepo.existsByProjectIdAndParentIdAndNameIncludingDeleted(anyLong(), any(), anyString())).thenReturn(true);
        PptxTools tools = pptxTools(client, bridge, tasks);
        ReflectionTestUtils.setField(tools, "projectFileRepository", failingRepo);

        // Original deck
        ProjectFile orig = service.createFileWithContent(project, null, "汇报.pptx", "pptx", user,
                ProjectFileService.ConflictPolicy.FAIL, new byte[]{1}, "{\"pptxServiceProjectId\":\"svc-m1\",\"pptxLanguage\":\"zh\"}");

        Path temp = tools.tempNextTo(project, null, "汇报 (补全).pptx");
        Files.write(temp, new byte[]{'P', 'K', 3, 4});

        ProjectFile saved = assertDoesNotThrow(() ->
                tools.saveRegeneratedDeck(temp, project, null, "汇报 (补全).pptx", "svc-m1", "zh"));
        assertNotNull(saved);
        assertNotNull(saved.getId());
        assertEquals("汇报 (补全).pptx", saved.getName());
        assertTrue(Files.exists(root.resolve("汇报 (补全).pptx")), "已登记的补页文件不能被删");
        assertTrue(files.findById(saved.getId()).isPresent());
        assertEquals(orig.getId(), files.findById(orig.getId()).orElseThrow().getId());
    }

    @Test
    @DisplayName("#4 非事务调用 availablePlace 也能看到活跃事务的路径占位（落盘前即见占位），不撞同一路径")
    void availablePlaceSeesActiveTransactionPathClaim() throws Exception {
        ReflectionTestUtils.setField(quotaService, "enabled", false);
        CountDownLatch beforeDiskWrite = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        doAnswer(inv -> {
            beforeDiskWrite.countDown();
            assertTrue(release.await(15, TimeUnit.SECONDS));
            return inv.callRealMethod();
        }).when(storage).save(contains("并发.pptx"), any());

        var pool = Executors.newSingleThreadExecutor();
        try {
            Future<ProjectFile> inFlight = pool.submit(() -> service.createFileWithContent(
                    project, null, "并发.pptx", "pptx", user,
                    ProjectFileService.ConflictPolicy.RENAME, new byte[]{1, 2, 3}, null));
            assertTrue(beforeDiskWrite.await(15, TimeUnit.SECONDS), "事务应已占位但尚未写盘");
            // 磁盘上还没有 并发.pptx：若 availablePlace 看不见 pathClaims，就会撞上同一个名字
            assertFalse(Files.exists(root.resolve("并发.pptx")));
            ProjectFileService.NewFilePlace place = service.availablePlace(project, null, "并发.pptx");
            assertNotEquals("并发.pptx", place.name(), "未在事务里的 availablePlace 不得拿到已被活跃事务占用的路径");
            release.countDown();
            assertNotNull(inFlight.get(15, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            pool.shutdownNow();
            reset(storage);
        }
    }

    @Test
    @DisplayName("#5a 生成 PPT 前先查云端空间，无空间时不调用 pptx-service 且不挂后台任务")
    void pptxGeneratePreflightsCloudSpaceBeforeCallingService() {
        space(0);
        PptxServiceClient client = mock(PptxServiceClient.class);
        when(client.isHealthy()).thenReturn(true);
        BackgroundTaskService tasks = mock(BackgroundTaskService.class);
        PptxTools tools = pptxTools(client, mock(EditorBridgeService.class), tasks);

        String out = tools.performPptGenerationWithProgress("汇报", project, null, "无空间", null, "zh",
                "deepseek/deepseek-v4", "conv-1", user, false);

        assertTrue(out.startsWith("Error: "), out);
        assertTrue(out.contains("没有云端空间"), "应明确提示没有云端空间: " + out);
        verify(client, never()).generatePptxWithProgress(any(), any(), any(), any(), any(), anyBoolean(), any());
        verify(client, never()).generatePptxSync(any(), any(), any(), any(), any(), anyBoolean());
        verify(tasks, never()).registerTask(any(), any(), any(), any());
    }

    @Test
    @DisplayName("#5b 补页前先查云端空间，且登记时空间不足返回明确空间提示而非通用保存失败")
    void missingPagesRetryPreflightsAndReportsSpecificSpaceError() throws Exception {
        ProjectFile orig = service.createFileWithContent(project, null, "缺页.pptx", "pptx", user,
                ProjectFileService.ConflictPolicy.FAIL, new byte[]{1}, "{\"pptxServiceProjectId\":\"svc-miss\",\"pptxLanguage\":\"zh\"}");

        // Case i: no space before retry -> fail before calling regenerateMissingPages
        space(0);
        PptxServiceClient client = mock(PptxServiceClient.class);
        BackgroundTaskService tasks = mock(BackgroundTaskService.class);
        EditorBridgeService bridge = mock(EditorBridgeService.class);
        PptxTools realTools = pptxTools(client, bridge, tasks);
        PptxMissingPagesService missing = new PptxMissingPagesService(realTools, client, service, tasks, bridge);

        String preOut = missing.retry(project, orig.getId(), "conv-1", user, false, "zh");
        assertTrue(preOut.contains("没有云端空间"), "补页前空间不足应报明确提示: " + preOut);
        verify(client, never()).regenerateMissingPages(any(), any(), any(), any(), anyBoolean(), any());
        verify(tasks, never()).registerTask(any(), any(), any(), any());

        // Case ii: space passes preflight, then saveRegeneratedDeck throws CloudQuotaFullException -> specific message, not generic
        space(CloudStorageQuotaService.PRO_BYTES);
        PptxTools mockTools = mock(PptxTools.class);
        when(mockTools.tempNextTo(eq(project), isNull(), anyString())).thenReturn(root.resolve("~$awd-pptx-miss.tmp"));
        when(client.regenerateMissingPages(eq("svc-miss"), eq("zh"), anyString(), any(), eq(false), any())).thenAnswer(inv -> {
            Files.write(Path.of((String) inv.getArgument(2)), new byte[]{'P', 'K', 3, 4});
            var r = new PptxServiceClient.PptxGenerationResult();
            r.setSuccess(true);
            r.setPlannedPages(3);
            r.setPagesCount(3);
            return r;
        });
        when(mockTools.saveRegeneratedDeck(any(), eq(project), isNull(), anyString(), eq("svc-miss"), eq("zh")))
                .thenThrow(new CloudQuotaFullException(CloudBillingText.get("storageLimit"), 100L, 100L));
        PptxMissingPagesService missingOnSave = new PptxMissingPagesService(mockTools, client, service, tasks, bridge);

        String saveOut = missingOnSave.retry(project, orig.getId(), "conv-1", user, false, "zh");
        assertTrue(saveOut.contains(CloudBillingText.get("storageLimit")), "补页保存空间不足应报具体空间提示: " + saveOut);
        assertFalse(saveOut.contains("请再试一次"), "空间不足不应让用户盲目重试: " + saveOut);
    }

    @Test
    @DisplayName("#6 write_file 在同一事务内原子判断同名大小写冲突，不依赖事务外的二次查询（Linux 同样执行）")
    void writeFileChecksCaseVariantInsideWriteFileContentTransaction() throws Exception {
        ProjectFile existing = service.createFileWithContent(project, null, "Notes.md", "md", user,
                ProjectFileService.ConflictPolicy.FAIL, "old".getBytes(StandardCharsets.UTF_8), null);
        // Simulate case-insensitive disk on Linux so this test runs unconditionally on Linux CI too
        String lowerKey = "projects/" + project + "/notes.md";
        String upperKey = existing.getFilePath();
        doAnswer(inv -> lowerKey.equals(inv.getArgument(0)) ? true : inv.callRealMethod()).when(storage).exists(anyString());
        doAnswer(inv -> {
            String a = inv.getArgument(0), b = inv.getArgument(1);
            if ((lowerKey.equals(a) && upperKey.equals(b)) || (upperKey.equals(a) && lowerKey.equals(b))) return true;
            return inv.callRealMethod();
        }).when(storage).isSameFile(anyString(), anyString());

        // Calling writeFileContent directly (bypassing FileTools pre-check) must STILL refuse the case-variant collision inside the transaction!
        IllegalArgumentException err = assertThrows(IllegalArgumentException.class, () ->
                service.writeFileContent(project, null, "notes.md", "md", "new".getBytes(StandardCharsets.UTF_8), user));
        assertTrue(err.getMessage().contains("notes.md"), err.getMessage());
        assertEquals("old", new String(service.getFileBytes(existing.getId()), StandardCharsets.UTF_8));
    }
}
