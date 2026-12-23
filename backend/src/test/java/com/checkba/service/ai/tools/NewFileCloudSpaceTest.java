// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.tools;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.User;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.service.AppLanguageScope;
import com.checkba.service.LangText;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ai.AiDocxExportService;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.ToolRegistry;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.mobile.CloudBillingText;
import com.checkba.service.mobile.CloudStorageQuotaService;
import com.checkba.service.mobile.MobileBillingClient;
import com.checkba.service.mobile.MobileBillingFailureException;
import com.checkba.service.mobile.MobileBillingKind;
import com.checkba.service.mobile.MobileBillingService;
import com.checkba.storage.LocalFileStorageService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageException;
import com.checkba.storage.StorageProperties;
import com.checkba.storage.StorageServiceFactory;
import dev.langchain4j.agent.tool.ToolSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * AI 新建文件遇到云端空间不够：先检查再写，没建成就如实报失败、不留无主文件。
 * 真库、真事务、真额度服务、真磁盘；只有官网余额接口是替身。
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({CloudStorageQuotaService.class, ProjectFileService.class, AiDocxExportService.class})
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:new-file-cloud-space;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop",
        "storage.subscription-quota.enabled=true"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class NewFileCloudSpaceTest {

    private static final String NO_SPACE = "没有生成新文件：这个账户还没有云端空间。";
    private static final String WRITE_HERE = "可以改为直接写进当前打开的文档。";

    enum Route {
        DOCX_ROOT("稿.docx", false), DOCX_FOLDER("稿.docx", true), TEXT_ROOT("稿.txt", false), TEXT_FOLDER("稿.txt", true);
        final String file;
        final boolean folder;
        Route(String file, boolean folder) { this.file = file; this.folder = folder; }
    }

    @TempDir Path dir;
    @Autowired ProjectFileService service;
    @Autowired AiDocxExportService export;
    @Autowired ProjectFileRepository files;
    @Autowired ProjectRepository projects;
    @Autowired UserRepository users;
    @MockBean MobileBillingService billing;
    @MockBean StorageServiceFactory storages;
    @MockBean com.checkba.service.ai.ProjectRagService rag;
    @MockBean com.checkba.version.WorkSessionService sessions;
    @MockBean com.checkba.service.UserService userService;
    @MockBean com.checkba.service.quota.StageQuotaService stage;
    @MockBean com.checkba.service.telemetry.TelemetryService telemetry;
    @MockBean com.checkba.service.evidence.EvidenceLinkService evidence;
    @MockBean com.checkba.service.ai.StyleProfileResolver styles;

    private LocalFileStorageService storage;
    private FileTools tools;
    private Long project;
    private Long folder;
    private Path root;

    @BeforeEach
    void setUp() {
        LangText.reset();
        StorageProperties props = new StorageProperties();
        props.getLocal().setRootPath(dir.toString());
        ProjectStorageResolver resolver = new ProjectStorageResolver(props, null);
        storage = spy(new LocalFileStorageService(resolver));
        when(storages.getStorageService()).thenReturn(storage);
        when(styles.resolve(any(), any())).thenReturn(com.checkba.util.style.StyleProfiles.houseDefault());
        when(stage.isStagingFolder(any())).thenReturn(false);

        User owner = new User();
        owner.setUsername("space-" + java.util.UUID.randomUUID());
        owner.setDisplayName("Test");
        owner.setPassword("test-only");
        owner.setRole("LAWYER");
        Long user = users.saveAndFlush(owner).getId();
        Project p = new Project();
        p.setName("案件");
        p.setProjectType("BLANK");
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(user);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(p.getCreatedAt());
        project = projects.saveAndFlush(p).getId();
        folder = service.createFolder(project, null, "文书", user).getId();
        root = resolver.projectRoot(project);

        tools = new FileTools(service, files, mock(EditorBridgeService.class), null, resolver, null, export, styles, null);
        ProjectContextHolder.setProjectId(String.valueOf(project));
    }

    @AfterEach
    void tearDown() {
        ProjectContextHolder.clear();
        ToolContextHolder.clear();
        LangText.reset();
        files.deleteAll();
    }

    // ---- 额度 ----

    /** 没有订阅：官网回免费账户。 */
    private void noSpace() {
        when(billing.balance(anyLong())).thenThrow(new MobileBillingFailureException(MobileBillingKind.NOT_CONNECTED, "none"));
    }

    private void space(long bytes) {
        doReturn(new MobileBillingClient.BalanceResult(0, "CNY", "paid", Map.of("active", true,
                "expiresAt", Instant.now().plusSeconds(3600).toString(), "cloudStorageBytes", bytes))).when(billing).balance(anyLong());
    }

    /** 1000 字节的空间，已有一份 1000 字节的文件。 */
    private void fullSpace() throws Exception {
        space(CloudStorageQuotaService.PRO_BYTES);
        service.createFileWithContent(project, null, "旧材料.bin", "bin", 1L, ProjectFileService.ConflictPolicy.FAIL,
                new byte[1000], null);
        space(1000);
    }

    // ---- 动作与断言 ----

    private String write(Route r, String content) {
        Long parent = r.folder ? folder : null;
        return r.file.endsWith(".docx")
                ? tools.write_docx(r.file, content, project, parent, null, null)
                : tools.write_file(r.file, content, project, parent, null, null);
    }

    private static boolean success(String out) {
        return new ToolRegistry.ToolResult(out, null, true).success();
    }

    private List<Path> onDisk() throws Exception {
        if (!Files.exists(root)) return List.of();
        try (var walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile).filter(f -> !f.getFileName().toString().equals("旧材料.bin")).toList();
        }
    }

    private List<ProjectFile> rows() {
        return files.findAll().stream().filter(f -> !Boolean.TRUE.equals(f.getIsFolder()))
                .filter(f -> !"旧材料.bin".equals(f.getName())).toList();
    }

    private void assertNothingWasLeft(String out) throws Exception {
        assertAll(
                () -> assertFalse(success(out), "没建成必须判失败：" + out),
                () -> assertTrue(out.startsWith("Error"), out),
                () -> assertFalse(out.contains(dir.toString()) || out.contains(root.toString()), "不许带服务器路径：" + out),
                () -> assertFalse(out.contains("already exists"), out),
                () -> assertEquals(List.of(), onDisk(), "磁盘不留无主文件"),
                () -> assertEquals(0, rows().size(), "项目里不留登记"));
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    @DisplayName("没有云端空间：两个工具的两条路都如实报失败，什么都不留，再调一次还是同一句")
    void noSpaceIsAnHonestFailure(Route route) throws Exception {
        noSpace();
        String first = write(route, "正文");
        assertNothingWasLeft(first);
        assertTrue(first.contains(NO_SPACE), first);
        assertFalse(first.contains(WRITE_HERE), "这里不知道有没有打开的文档，不许建议写进去：" + first);
        assertEquals(first, write(route, "正文"));
        assertEquals(List.of(), onDisk());

        space(CloudStorageQuotaService.PRO_BYTES);
        String later = write(route, "正文");
        assertTrue(success(later), "开通后同名照常建：" + later);
        assertEquals(route.file, rows().get(0).getName());
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    @DisplayName("Office / WPS 任务窗格对话：告诉模型可以改写进当前打开的文档")
    void officeConversationMayWriteIntoTheOpenDocument(Route route) throws Exception {
        noSpace();
        ToolContextHolder.set(new ToolContext(project, "conv", 1L, "m",
                List.of(ToolSpecification.builder().name("office_insert_text").description("x").build())));
        String out = write(route, "正文");
        assertNothingWasLeft(out);
        assertTrue(out.contains(NO_SPACE + WRITE_HERE), out);
        String english = AppLanguageScope.call("en-US", () -> write(route, "text"));
        assertTrue(english.contains("no cloud storage yet") && english.contains("currently open document"), english);
        assertFalse(english.matches("(?s).*\\p{IsHan}.*"), english);
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    @DisplayName("空间用满：沿用现有「空间上限」那句，不说成还没有云端空间")
    void fullSpaceKeepsTheExistingWording(Route route) throws Exception {
        fullSpace();
        String out = write(route, "正文".repeat(20));
        assertNothingWasLeft(out);
        assertTrue(out.contains(CloudBillingText.get("storageLimit")), out);
        assertFalse(out.contains("还没有云端空间"), out);
        assertFalse(write(route, "正文".repeat(20)).contains("already exists"));
        assertEquals(List.of(), onDisk());
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    @DisplayName("空间够：照常建好、登记、内容正确")
    void enoughSpaceCreatesTheFile(Route route) throws Exception {
        space(CloudStorageQuotaService.PRO_BYTES);
        String out = write(route, "正文");
        assertTrue(success(out), out);
        assertEquals(1, rows().size());
        ProjectFile row = rows().get(0);
        assertEquals(route.file, row.getName());
        assertEquals(route.folder ? folder : null, row.getParentId());
        assertEquals(1, onDisk().size());
        assertEquals(Files.size(onDisk().get(0)), row.getFileSize());
        assertEquals(row.getId(), GeneratedFileLocation.createdId(out));
        assertTrue(new com.checkba.service.DocumentTextService(storages).extractText(row).contains("正文"));
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    @DisplayName("按实际字节检查：剩下的空间放得下空白模板、放不下这份内容，也不许超写")
    void theRealSizeIsWhatCounts(Route route) throws Exception {
        space(60_000);
        byte[] noise = new byte[200_000];
        new Random(7).nextBytes(noise);
        String out = write(route, java.util.Base64.getEncoder().encodeToString(noise).replace('/', 'a').replace('+', 'b'));
        assertNothingWasLeft(out);
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    @DisplayName("检查通过、写盘失败：不留登记也不留文件，不带路径")
    void failureAfterTheCheckLeavesNothing(Route route) throws Exception {
        space(CloudStorageQuotaService.PRO_BYTES);
        doThrow(new StorageException("文件保存失败: " + root.resolve("x.tmp") + ": disk")).when(storage).save(anyString(), any());
        String out = write(route, "正文");
        assertNothingWasLeft(out);
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    @DisplayName("磁盘上有同名、项目里没有登记的旧文件：换个序号建新的，旧文件一个字节不动")
    void anUnregisteredFileOnDiskIsNeitherOverwrittenNorInTheWay(Route route) throws Exception {
        space(CloudStorageQuotaService.PRO_BYTES);
        Path stale = (route.folder ? root.resolve("文书") : root).resolve(route.file);
        Files.createDirectories(stale.getParent());
        Files.writeString(stale, "谁的旧文件");
        String out = write(route, "正文");
        assertTrue(success(out), out);
        assertEquals("谁的旧文件", Files.readString(stale));
        assertEquals(1, rows().size());
        String ext = route.file.substring(route.file.indexOf('.'));
        assertEquals("稿 (1)" + ext, rows().get(0).getName());
        assertTrue(out.contains("稿 (1)" + ext), "回执要报真名：" + out);
    }

    @Test
    @DisplayName("已登记的同名文件：write_docx 仍然拒绝，write_file 仍然就地更新")
    void registeredNamesBehaveAsBefore() throws Exception {
        space(CloudStorageQuotaService.PRO_BYTES);
        write(Route.DOCX_ROOT, "第一版");
        byte[] before = Files.readAllBytes(root.resolve("稿.docx"));
        String again = write(Route.DOCX_ROOT, "第二版");
        assertTrue(again.startsWith("Error") && again.contains("already exists"), again);
        assertArrayEquals(before, Files.readAllBytes(root.resolve("稿.docx")));

        write(Route.TEXT_ROOT, "第一版");
        Long id = files.findByProjectIdAndParentIdAndNameAndIsDeletedFalse(project, null, "稿.txt").orElseThrow().getId();
        String updated = write(Route.TEXT_ROOT, "第二版，更长");
        assertEquals(id, GeneratedFileLocation.createdId(updated), updated);
        assertEquals("第二版，更长", Files.readString(root.resolve("稿.txt")));
        assertEquals("第二版，更长".getBytes(StandardCharsets.UTF_8).length, files.findById(id).orElseThrow().getFileSize());
    }

    @Test
    @DisplayName("更新已登记的文本文件时空间不够：原内容不动")
    void updateWithoutSpaceKeepsTheOldContent() throws Exception {
        space(CloudStorageQuotaService.PRO_BYTES);
        write(Route.TEXT_ROOT, "第一版");
        noSpace();
        String out = write(Route.TEXT_ROOT, "第二版，更长");
        assertFalse(success(out), out);
        assertFalse(out.contains(dir.toString()), out);
        assertEquals("第一版", Files.readString(root.resolve("稿.txt")));
    }

    @Test
    @DisplayName("write_docx 文件名带路径：拒绝，不登记出名字含斜杠的文件")
    void aPathIsNotAFileName() throws Exception {
        space(CloudStorageQuotaService.PRO_BYTES);
        for (String name : List.of("文书/稿.docx", "../42/稿.docx")) {
            assertNothingWasLeft(tools.write_docx(name, "正文", project, null, null, null));
        }
    }

    // ---- 同类工具 ----

    @Test
    @DisplayName("新建表格 / 演示 / 流式 Word、复制文件：没有空间时同样如实失败，什么都不留")
    void siblingToolsFailTheSameWay() throws Exception {
        space(CloudStorageQuotaService.PRO_BYTES);
        Long source = service.createFileWithContent(project, null, "旧材料.bin", "bin", 1L,
                ProjectFileService.ConflictPolicy.FAIL, new byte[10], null).getId();
        noSpace();
        EditorBridgeService bridge = mock(EditorBridgeService.class);
        when(bridge.getCurrentConversationId()).thenReturn("conv");
        StorageProperties props = new StorageProperties();
        props.getLocal().setRootPath(dir.toString());
        DocumentEditTools editor = new DocumentEditTools(service, files, bridge, new ProjectStorageResolver(props, null),
                null, null, null, null);
        for (String out : List.of(editor.sheet_create_file("表", project, null), editor.slide_create_file("演示", project, folder),
                editor.doc_start_stream(null, "长稿", project, null), tools.copy_files("[" + source + "]", null))) {
            assertNothingWasLeft(out);
            assertTrue(out.contains(NO_SPACE), out);
            assertFalse(out.contains(WRITE_HERE), out);
        }
        verify(bridge, never()).sendOpenFileAction(any());
        verify(bridge, never()).setStreamingMode(anyString(), org.mockito.ArgumentMatchers.anyBoolean());
    }

    @Test
    @DisplayName("PDF 产出新文件：没有空间时如实失败，临时文件也不留")
    void pdfToolsFailTheSameWay() throws Exception {
        space(CloudStorageQuotaService.PRO_BYTES);
        java.io.ByteArrayOutputStream pdf = new java.io.ByteArrayOutputStream();
        try (var doc = new org.apache.pdfbox.pdmodel.PDDocument()) {
            doc.addPage(new org.apache.pdfbox.pdmodel.PDPage());
            doc.addPage(new org.apache.pdfbox.pdmodel.PDPage());
            doc.save(pdf);
        }
        Long source = service.createFileWithContent(project, null, "卷宗.pdf", "pdf", 1L,
                ProjectFileService.ConflictPolicy.FAIL, pdf.toByteArray(), null).getId();
        noSpace();
        StorageProperties props = new StorageProperties();
        props.getLocal().setRootPath(dir.toString());
        PdfTools pdfTools = new PdfTools(new com.checkba.service.ai.PdfEditService(), service, files, null, null, null,
                new ProjectStorageResolver(props, null), null, null, null, null);
        String out = pdfTools.pdf_delete_pages(source, "1", null);
        assertFalse(success(out), out);
        assertTrue(out.contains(NO_SPACE), out);
        assertEquals(List.of("卷宗.pdf"), onDisk().stream().map(f -> f.getFileName().toString()).toList());
        assertEquals(1, rows().size());
    }

    @Test
    @DisplayName("批量文书：第一份就没有空间时整批如实失败")
    void batchDocumentsFailTheSameWay() throws Exception {
        noSpace();
        String out = new BatchDocumentTools(tools).generate_documents_batch("{{姓名}}.docx", "致{{姓名}}",
                "[{\"姓名\":\"甲\"},{\"姓名\":\"乙\"}]", null, null, "per_record", project, null, null);
        assertNothingWasLeft(out);
        assertTrue(out.contains(NO_SPACE), out);
    }
}
