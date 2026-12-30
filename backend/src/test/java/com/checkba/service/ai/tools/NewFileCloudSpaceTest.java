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
    @Autowired CloudStorageQuotaService quotaService;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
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
    @DisplayName("已登记的同名文件：write_docx 仍然拒绝，write_file 另存带编号的一份")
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
        assertNotEquals(id, GeneratedFileLocation.createdId(updated), updated);
        assertEquals("第一版", Files.readString(root.resolve("稿.txt")));
        assertEquals("第一版".getBytes(StandardCharsets.UTF_8).length, files.findById(id).orElseThrow().getFileSize());
        assertEquals("第二版，更长", Files.readString(root.resolve("稿 (1).txt")));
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

    // ---- 撤销与回滚：只许动本次自己写出的字节 ----

    /** 两种「别人的同名文件」：回收站里的、磁盘上没登记的。 */
    enum Theirs { TRASHED, UNREGISTERED }

    private static final byte[] THEIR_BYTES = "别人的内容，一个字节都不许动".getBytes(StandardCharsets.UTF_8);

    /** 在 parent 下放一份别人的同名文件；回收站那种返回行 ID，没登记那种返回 null。 */
    private Long putTheirs(Theirs kind, Long parent, String name) throws Exception {
        if (kind == Theirs.TRASHED) {
            Long id = service.createFileWithContent(project, parent, name, "bin", 1L,
                    ProjectFileService.ConflictPolicy.FAIL, THEIR_BYTES, null).getId();
            service.delete(id, 1L);
            return id;
        }
        Path file = theirs(parent, name);
        Files.createDirectories(file.getParent());
        Files.write(file, THEIR_BYTES);
        return null;
    }

    private Path theirs(Long parent, String name) {
        return (parent == null ? root : root.resolve("文书")).resolve(name);
    }

    private void assertTheirsIntact(Long trashedId, Long parent, String name) throws Exception {
        assertTrue(Files.exists(theirs(parent, name)), "别人的同名文件被删掉了");
        assertArrayEquals(THEIR_BYTES, Files.readAllBytes(theirs(parent, name)));
        if (trashedId != null) {
            service.restore(trashedId, 1L);
            assertArrayEquals(THEIR_BYTES, service.getFileBytes(trashedId), "要能还原，且内容不变");
        }
    }

    @ParameterizedTest
    @EnumSource(Theirs.class)
    @DisplayName("加载项导出：建记录 → 上传失败 → 撤掉记录，同名的别人的文件原样还在")
    void takingBackAnUploadRecordNeverTouchesAnotherFile(Theirs kind) throws Exception {
        space(CloudStorageQuotaService.PRO_BYTES);
        Long trashed = putTheirs(kind, null, "document.pdf");
        var members = mock(com.checkba.service.ProjectMemberService.class);
        when(members.hasReadPermission(any(), any())).thenReturn(true);
        when(members.hasWritePermission(any(), any())).thenReturn(true);
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                new com.checkba.controller.ProjectFileController(service, members,
                        mock(com.checkba.service.ProjectFileAccessService.class), null, null, null, null))
                .setControllerAdvice(new com.checkba.config.GlobalExceptionHandler()).build();
        try (var auth = mockStatic(com.checkba.controller.AuthController.class)) {
            auth.when(() -> com.checkba.controller.AuthController.getUserIdFromSession("s")).thenReturn(1L);
            var created = new com.fasterxml.jackson.databind.ObjectMapper().readTree(mvc.perform(
                    org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/projects/" + project + "/files/file")
                            .header("X-Session-Id", "s").contentType("application/json")
                            .content("{\"name\":\"document.pdf\",\"fileType\":\"pdf\",\"fileSize\":9,\"uniqueName\":true}"))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
            Long id = created.path("id").asLong();
            assertTrue(id > 0, created.toString());
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(
                    "/api/projects/" + project + "/files/" + id + "/permanent").header("X-Session-Id", "s"));
            assertTrue(files.findById(id).isEmpty(), "刚建的记录要撤掉");
            assertTheirsIntact(trashed, null, "document.pdf");
            assertEquals(1, onDisk().size(), "自己的占位文件不留");
            assertEquals("document (1).pdf", created.path("name").asText());
            assertTrue(created.path("uniquePath").asBoolean(), "回执要告诉客户端可以安全撤掉");
        }
    }

    @ParameterizedTest
    @EnumSource(Theirs.class)
    @DisplayName("诉讼出图：登记后搬不进去 → 撤掉记录，同名的别人的文件原样还在")
    void aDiagramThatCannotBeMovedInNeverTouchesAnotherFile(Theirs kind) throws Exception {
        space(CloudStorageQuotaService.PRO_BYTES);
        Long trashed = putTheirs(kind, folder, "关系图.svg");
        Path work = Files.createDirectories(dir.resolve("work"));
        Path src = Files.writeString(work.resolve("关系图.svg"), "<svg/>");
        Path blocked = Files.writeString(work.resolve("blocker"), "x");
        ProjectStorageResolver cannotMove = mock(ProjectStorageResolver.class);
        when(cannotMove.resolve(anyString())).thenReturn(blocked.resolve("sub/关系图.svg"));
        LitigationVisualTools diagrams = new LitigationVisualTools(null, null, service, files, cannotMove, null);

        assertNull(diagrams.registerArtifact(project, folder, src, "litviz"));

        assertEquals(0, rows().stream().filter(f -> !Boolean.TRUE.equals(f.getIsDeleted())).count(), "登记要撤掉");
        assertTheirsIntact(trashed, folder, "关系图.svg");
        assertEquals(1, onDisk().size(), "自己的占位文件不留");
    }

    @ParameterizedTest
    @EnumSource(Theirs.class)
    @DisplayName("诉讼出图：同名图的文件夹在回收站里（或没登记），新图另起文件夹，不写进那个目录")
    void aDiagramFolderInTheRecycleBinIsNotReused(Theirs kind) throws Exception {
        space(CloudStorageQuotaService.PRO_BYTES);
        Long trashed = putTheirs(kind, folder, "关系图.svg");
        if (kind == Theirs.TRASHED) service.delete(folder, 1L);
        else files.deleteById(folder);
        LitigationVisualTools diagrams = new LitigationVisualTools(null, null, service, files, null, null);
        ProjectFile chosen = diagrams.diagramFolder(project, null, "文书", List.of("关系图.svg"));
        assertEquals("文书 (2)", chosen.getName());
        assertArrayEquals(THEIR_BYTES, Files.readAllBytes(theirs(folder, "关系图.svg")));
    }

    @Test
    @DisplayName("真的执行撤销：行和自己的占位文件都没了")
    void discardRemovesItsOwnRowAndBytes() throws Exception {
        space(CloudStorageQuotaService.PRO_BYTES);
        ProjectFile made = service.createFile(project, null, "占位.pdf", "pdf", 5L, null, "w", 1L,
                ProjectFileService.ConflictPolicy.RENAME);
        assertEquals(1, onDisk().size());
        NewFileFailure.discard(service, made, 1L);
        assertTrue(files.findById(made.getId()).isEmpty());
        assertEquals(List.of(), onDisk());
    }

    /** 写盘之后、事务提交那一刻失败。 */
    private void commitFails() {
        doAnswer(i -> {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override public void beforeCommit(boolean readOnly) { throw new IllegalStateException("commit refused"); }
                    });
            return null;
        }).when(sessions).onChangeSignal(anyLong(), anyLong(), any());
    }

    /** 额度关闭 = 自托管与桌面。 */
    private void quotaOff(org.junit.jupiter.api.function.Executable body) throws Exception {
        Object target = org.springframework.test.util.AopTestUtils.getTargetObject(quotaService);
        org.springframework.test.util.ReflectionTestUtils.setField(target, "enabled", false);
        try { body.execute(); }
        catch (Exception | Error e) { throw e; }
        catch (Throwable e) { throw new IllegalStateException(e); }
        finally { org.springframework.test.util.ReflectionTestUtils.setField(target, "enabled", true); }
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    @DisplayName("写盘后提交失败：官方云与自托管 / 桌面都不留没有登记的文件")
    void aFailedCommitLeavesNothing(Route route) throws Exception {
        space(CloudStorageQuotaService.PRO_BYTES);
        commitFails();
        assertNothingWasLeft(write(route, "正文"));
        quotaOff(() -> assertNothingWasLeft(write(route, "正文")));
    }

    @Test
    @DisplayName("覆盖已有文件：写盘失败或提交失败，旧内容与登记都不变，且判失败")
    void aFailedUpdateKeepsTheOldContentAndRow() throws Exception {
        space(CloudStorageQuotaService.PRO_BYTES);
        write(Route.TEXT_ROOT, "第一版");
        long size = rows().get(0).getFileSize();
        Long id = rows().get(0).getId();
        for (boolean off : new boolean[]{false, true}) {
            org.junit.jupiter.api.function.Executable update = () -> {
                assertThrows(RuntimeException.class, () -> overwrite(id, "第二版，更长"));
                assertEquals("第一版", Files.readString(root.resolve("稿.txt")));
                assertEquals(1, rows().size());
                assertEquals(size, rows().get(0).getFileSize());
                assertEquals(1, onDisk().size());
            };
            doThrow(new StorageException("disk")).doCallRealMethod().when(storage).save(anyString(), any());
            if (off) quotaOff(update); else assertDoesNotThrow(update);
            doCallRealMethod().when(storage).save(anyString(), any());
            commitFails();
            if (off) quotaOff(update); else assertDoesNotThrow(update);
            reset(sessions);
        }
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    @DisplayName("额度关闭（自托管 / 桌面）：没有订阅也照常新建")
    void withoutQuotaEverythingWorksAsBefore(Route route) throws Exception {
        noSpace();
        quotaOff(() -> {
            String out = write(route, "正文");
            assertTrue(success(out), out);
            assertEquals(route.file, rows().get(0).getName());
            assertEquals(1, onDisk().size());
            assertEquals(Files.size(onDisk().get(0)), rows().get(0).getFileSize());
        });
        verify(billing, never()).balance(anyLong());
    }

    @Test
    @DisplayName("同时新建同名文件：各占各的名字与内容，后写的不盖掉先写的")
    void concurrentSameNamesKeepBothContents() throws Exception {
        space(CloudStorageQuotaService.PRO_BYTES);
        var start = new java.util.concurrent.CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            var jobs = new java.util.ArrayList<java.util.concurrent.Future<ProjectFile>>();
            for (int n = 0; n < 4; n++) {
                byte[] mine = ("第" + n + "份").getBytes(StandardCharsets.UTF_8);
                jobs.add(pool.submit(() -> {
                    start.await();
                    return service.createFileWithContent(project, null, "同名.txt", "txt", 1L,
                            ProjectFileService.ConflictPolicy.RENAME, mine, null);
                }));
            }
            start.countDown();
            for (int n = 0; n < 4; n++) {
                ProjectFile made = jobs.get(n).get(30, java.util.concurrent.TimeUnit.SECONDS);
                assertEquals("第" + n + "份", new String(service.getFileBytes(made.getId()), StandardCharsets.UTF_8));
            }
            assertEquals(4, rows().stream().map(ProjectFile::getFilePath).distinct().count());
        } finally { pool.shutdownNow(); }
    }

    @Test
    @DisplayName("失败说明去掉绝对路径：带空格、括号、Windows 写法、紧跟中文都不漏；网址与相对路径保留")
    void absolutePathsNeverReachTheModel() {
        for (String path : List.of("/Users/x/Library/Application Support/AI WorkDeck/data/稿 (1).docx",
                "/srv/app/data/projects/7/a b/稿.docx", "C:\\Users\\张 三\\My Files (旧)\\稿.docx", "C:/Users/x y/稿.docx",
                "\\\\server\\share dir\\稿.docx")) {
            for (String message : List.of("文件保存失败: " + path + ": 磁盘已满", path + " (磁盘已满)", "保存到" + path + ": 磁盘已满",
                    path + " -> " + path + ": 磁盘已满", "x:" + path)) {
                String out = NewFileFailure.error(new IllegalStateException(message));
                for (String leak : List.of("Users", "Support", "srv", "server", "share", "My Files", "张 三", "WorkDeck", "a b", "稿")) {
                    assertFalse(out.contains(leak), leak + " <- " + message + " => " + out);
                }
                if (message.contains("磁盘已满")) assertTrue(out.contains("磁盘已满"), message + " => " + out);
            }
        }
        for (String kept : List.of("见 https://example.com/data/help 说明", "文书/甲 乙/稿.docx 已存在", "2026/12/23 失败")) {
            assertTrue(NewFileFailure.error(new IllegalStateException(kept)).endsWith(kept), kept);
        }
    }

    /** 写盘之后先发生 meanwhile，然后提交失败。 */
    private void commitFailsAfter(org.junit.jupiter.api.function.Executable meanwhile) {
        doAnswer(i -> {
            try { meanwhile.execute(); } catch (Throwable e) { throw new IllegalStateException(e); }
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override public void beforeCommit(boolean readOnly) { throw new IllegalStateException("commit refused"); }
                    });
            return null;
        }).when(sessions).onChangeSignal(anyLong(), anyLong(), any());
    }

    private void inBothDeployments(org.junit.jupiter.api.function.Executable body) throws Exception {
        space(CloudStorageQuotaService.PRO_BYTES);
        assertDoesNotThrow(body);
        quotaOff(body);
    }

    @Test
    @DisplayName("新建回滚清理：磁盘上已经不是本次写入的内容（别人换过）→ 不删")
    void rollbackLeavesAReplacedFileAlone() throws Exception {
        Path file = root.resolve("稿.txt");
        inBothDeployments(() -> {
            commitFailsAfter(() -> Files.write(file, THEIR_BYTES));
            assertFalse(success(write(Route.TEXT_ROOT, "正文")));
            assertTrue(Files.exists(file), "别人换上去的文件被删掉了");
            assertArrayEquals(THEIR_BYTES, Files.readAllBytes(file));
            assertEquals(0, rows().size());
            Files.delete(file);
        });
    }

    /** 覆盖已有文件只走这一条（write_file 的 mode=overwrite 也落到这里）；新建从不覆盖。 */
    private void overwrite(Long id, String content) {
        service.overwriteBinaryContent(project, id, content.getBytes(StandardCharsets.UTF_8), 1L);
    }

    @Test
    @DisplayName("覆盖回滚写回：期间别人已经改过内容 → 不动")
    void rollbackDoesNotRestoreOverANewerEdit() throws Exception {
        space(CloudStorageQuotaService.PRO_BYTES);
        write(Route.TEXT_ROOT, "第一版");
        Long id = rows().get(0).getId();
        Path file = root.resolve("稿.txt");
        inBothDeployments(() -> {
            commitFailsAfter(() -> Files.write(file, THEIR_BYTES));
            assertThrows(RuntimeException.class, () -> overwrite(id, "第二版"));
            assertArrayEquals(THEIR_BYTES, Files.readAllBytes(file));
        });
    }

    @Test
    @DisplayName("新建回滚清理：该路径已被别人登记（内容恰好相同）→ 不删")
    void rollbackLeavesAFileSomeoneElseRegistered() throws Exception {
        Path file = root.resolve("稿.txt");
        inBothDeployments(() -> {
            commitFailsAfter(() -> {
                var tx = new org.springframework.transaction.support.TransactionTemplate(transactions);
                tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                tx.executeWithoutResult(status -> {
                    ProjectFile other = new ProjectFile();
                    other.setProjectId(project);
                    other.setName("稿.txt");
                    other.setFileType("txt");
                    other.setIsFolder(false);
                    other.setSortOrder(0);
                    other.setUserId(2L);
                    other.setFilePath("projects/" + project + "/稿.txt");
                    files.saveAndFlush(other);
                });
            });
            assertFalse(success(write(Route.TEXT_ROOT, "正文")));
            assertEquals(1, rows().size());
            assertTrue(Files.exists(file), "别人登记的文件被删掉了");
            assertEquals("正文", Files.readString(file));
            files.delete(rows().get(0));
            Files.delete(file);
        });
    }

    // ---- 并发新建同名：额度开启（官方云）与关闭（自托管 / 桌面）----

    private static final int ROUNDS = 25;

    /** 各在自己的线程里同时起跑；返回每一个的结果，抛了就是那个异常。 */
    @SafeVarargs
    private List<Object> together(java.util.concurrent.Callable<Object>... jobs) throws Exception {
        var gate = new java.util.concurrent.CyclicBarrier(jobs.length);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(jobs.length);
        try {
            var running = new java.util.ArrayList<java.util.concurrent.Future<Object>>();
            for (var job : jobs) running.add(pool.submit(() -> {
                ProjectContextHolder.setProjectId(String.valueOf(project));
                try {
                    gate.await(30, java.util.concurrent.TimeUnit.SECONDS);
                    return job.call();
                } catch (Exception e) {
                    return e;
                } finally { ProjectContextHolder.clear(); }
            }));
            var results = new java.util.ArrayList<Object>();
            for (var r : running) results.add(r.get(60, java.util.concurrent.TimeUnit.SECONDS));
            return results;
        } finally { pool.shutdownNow(); }
    }

    /** 额度关闭时没有人排队：两个新建都写完盘才放行提交，保证真的重叠。 */
    private void bothWriteBeforeEitherCommits() {
        var written = new java.util.concurrent.CyclicBarrier(2);
        doAnswer(i -> written.await(30, java.util.concurrent.TimeUnit.SECONDS)).when(sessions).onChangeSignal(anyLong(), anyLong(), any());
    }

    private Object create(String name, String content, ProjectFileService.ConflictPolicy policy) {
        return service.createFileWithContent(project, null, name, "txt", 1L, policy, content.getBytes(StandardCharsets.UTF_8), null);
    }

    /** 每行登记各有自己的路径，磁盘上正好是这些文件。 */
    private void assertEveryRowHasItsOwnFile() throws Exception {
        var paths = rows().stream().map(ProjectFile::getFilePath).toList();
        assertEquals(paths.size(), new java.util.HashSet<>(paths).size(), "两行登记指向同一个文件：" + paths);
        for (String path : paths) assertTrue(storage.exists(path), "登记了却没有文件：" + path);
        assertEquals(paths.size(), onDisk().size());
    }

    private void clearFiles() throws Exception {
        reset(sessions);
        files.deleteAll(rows());
        for (Path f : onDisk()) Files.delete(f);
    }

    @Test
    @DisplayName("四个同时新建同名文件：各占各的名字与内容，两种部署都是")
    void parallelCreatesKeepEveryContent() throws Exception {
        inBothDeployments(() -> {
            for (int k = 0; k < ROUNDS; k++) {
                List<Object> made = together(() -> create("同名.txt", "0", ProjectFileService.ConflictPolicy.RENAME),
                        () -> create("同名.txt", "1", ProjectFileService.ConflictPolicy.RENAME),
                        () -> create("同名.txt", "2", ProjectFileService.ConflictPolicy.RENAME),
                        () -> create("同名.txt", "3", ProjectFileService.ConflictPolicy.RENAME));
                for (int n = 0; n < 4; n++) {
                    ProjectFile one = assertInstanceOf(ProjectFile.class, made.get(n), "第 " + k + " 轮：" + made.get(n));
                    assertEquals("" + n, new String(service.getFileBytes(one.getId()), StandardCharsets.UTF_8), "第 " + k + " 轮内容被盖掉");
                }
                assertEquals(4, rows().size());
                assertEveryRowHasItsOwnFile();
                clearFiles();
            }
        });
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"Contract.txt,contract.txt", "R\u00e9sum\u00e9.txt,Re\u0301sume\u0301.txt"})
    @DisplayName("同时新建两个只差大小写、或只差 Unicode 组合写法的名字：磁盘不区分时也各占各的文件")
    void namesTheDiskTreatsAsOneKeepBothContents(String first, String second) throws Exception {
        assertNotEquals(first, second);
        Path probe = Files.createFile(dir.resolve(first));
        boolean oneFile = Files.exists(dir.resolve(second));
        Files.delete(probe);
        org.junit.jupiter.api.Assumptions.assumeTrue(oneFile, "这块盘把两种写法当成两个文件");
        inBothDeployments(() -> {
            for (int k = 0; k < ROUNDS; k++) {
                if (!quotaService.isEnabled()) bothWriteBeforeEitherCommits();
                List<Object> made = together(() -> create(first, "0", ProjectFileService.ConflictPolicy.RENAME),
                        () -> create(second, "1", ProjectFileService.ConflictPolicy.RENAME));
                for (int n = 0; n < 2; n++) {
                    ProjectFile one = assertInstanceOf(ProjectFile.class, made.get(n), "第 " + k + " 轮：" + made.get(n));
                    assertEquals("" + n, new String(service.getFileBytes(one.getId()), StandardCharsets.UTF_8), "第 " + k + " 轮内容被盖掉");
                }
                assertEquals(2, rows().size());
                assertEveryRowHasItsOwnFile();
                clearFiles();
            }
        });
    }

    @ParameterizedTest
    @EnumSource(Route.class)
    @DisplayName("两个工具调用同时写同名文件：都说成功时，两份内容都在")
    void parallelToolCallsKeepBothTexts(Route route) throws Exception {
        inBothDeployments(() -> {
            for (int k = 0; k < ROUNDS; k++) {
                boolean overlapping = !quotaService.isEnabled();
                if (overlapping) bothWriteBeforeEitherCommits();
                List<Object> out = together(() -> write(route, "MARK0"), () -> write(route, "MARK1"));
                for (Object o : out) assertTrue(o instanceof String text && success(text), "第 " + k + " 轮：" + o);
                assertEveryRowHasItsOwnFile();
                var all = new StringBuilder();
                for (ProjectFile f : rows()) all.append(new com.checkba.service.DocumentTextService(storages).extractText(f));
                // 官方云里 write_file 可能排在前一个提交之后才开始：那是对同一份文件的更新，不是并发新建
                if (overlapping || route.file.endsWith(".docx")) assertEquals(2, rows().size());
                if (rows().size() == 2) assertTrue(all.toString().contains("MARK0") && all.toString().contains("MARK1"), "第 " + k + " 轮少了一份：" + all);
                clearFiles();
            }
        });
    }

    @Test
    @DisplayName("同名同内容同时新建，一个提交失败：清理不碰另一个的文件，失败的名字随后可用")
    void aFailedCreateNeverRemovesTheOtherOnesFile() throws Exception {
        inBothDeployments(() -> {
            for (int k = 0; k < ROUNDS; k++) {
                boolean overlapping = !quotaService.isEnabled();
                var written = new java.util.concurrent.CyclicBarrier(2);
                var cleanedUp = new java.util.concurrent.CountDownLatch(1);
                ThreadLocal<Boolean> fails = ThreadLocal.withInitial(() -> false);
                doAnswer(i -> {
                    if (overlapping) written.await(30, java.util.concurrent.TimeUnit.SECONDS);
                    if (fails.get()) {
                        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                                new org.springframework.transaction.support.TransactionSynchronization() {
                                    @Override public void beforeCommit(boolean readOnly) { throw new IllegalStateException("commit refused"); }
                                });
                    } else if (overlapping) {
                        // 对方回滚清理完，这边才提交
                        assertTrue(cleanedUp.await(30, java.util.concurrent.TimeUnit.SECONDS));
                    }
                    return null;
                }).when(sessions).onChangeSignal(anyLong(), anyLong(), any());
                List<Object> out = together(() -> {
                    fails.set(true);
                    try { return create("同名.txt", "一样", ProjectFileService.ConflictPolicy.RENAME); }
                    finally { cleanedUp.countDown(); }
                }, () -> create("同名.txt", "一样", ProjectFileService.ConflictPolicy.RENAME));
                assertInstanceOf(IllegalStateException.class, out.get(0));
                ProjectFile good = assertInstanceOf(ProjectFile.class, out.get(1), "第 " + k + " 轮：" + out.get(1));
                assertEquals("一样", new String(service.getFileBytes(good.getId()), StandardCharsets.UTF_8));
                assertEquals(1, rows().size());
                assertEveryRowHasItsOwnFile();
                reset(sessions);
                String free = "同名.txt".equals(good.getName()) ? "同名 (1).txt" : "同名.txt";
                assertInstanceOf(ProjectFile.class, create(free, "再来", ProjectFileService.ConflictPolicy.FAIL));
                clearFiles();
            }
        });
    }

    @Test
    @DisplayName("同名就报错的新建同时来两个：只成一个，另一个说已存在")
    void parallelStrictCreatesLetExactlyOneThrough() throws Exception {
        inBothDeployments(() -> {
            for (int k = 0; k < ROUNDS; k++) {
                List<Object> out = together(() -> create("同名.txt", "0", ProjectFileService.ConflictPolicy.FAIL),
                        () -> create("同名.txt", "1", ProjectFileService.ConflictPolicy.FAIL));
                assertEquals(1, out.stream().filter(ProjectFile.class::isInstance).count(), "第 " + k + " 轮：" + out);
                assertTrue(out.stream().anyMatch(o -> o instanceof IllegalArgumentException e && e.getMessage().contains("已存在同名文件")), "" + out);
                assertEquals("" + (out.get(0) instanceof ProjectFile ? 0 : 1), Files.readString(root.resolve("同名.txt")));
                assertEveryRowHasItsOwnFile();
                clearFiles();
            }
        });
    }

    @Test
    @DisplayName("额度关闭：同时把两份同名文件复制到根目录，两份内容都在")
    void parallelCopiesKeepBothContents() throws Exception {
        space(CloudStorageQuotaService.PRO_BYTES);
        Long other = service.createFolder(project, null, "另一处", 1L).getId();
        quotaOff(() -> {
            for (int k = 0; k < ROUNDS; k++) {
                var sources = new java.util.ArrayList<Long>();
                for (Long parent : List.of(folder, other)) sources.add(service.createFileWithContent(project, parent, "同名.txt", "txt", 1L,
                        ProjectFileService.ConflictPolicy.FAIL, ("来自" + parent).getBytes(StandardCharsets.UTF_8), null).getId());
                bothWriteBeforeEitherCommits();
                List<Object> out = together(() -> copyToRoot(sources.get(0)), () -> copyToRoot(sources.get(1)));
                for (int n = 0; n < 2; n++) {
                    ProjectFile copy = assertInstanceOf(ProjectFile.class, out.get(n), "" + out.get(n));
                    assertArrayEquals(service.getFileBytes(sources.get(n)), service.getFileBytes(copy.getId()), "第 " + k + " 轮内容被盖掉");
                }
                assertEveryRowHasItsOwnFile();
                clearFiles();
            }
        });
    }

    private Object copyToRoot(Long id) {
        var request = new com.checkba.model.dto.ProjectFileBatchRequest();
        request.setFileIds(List.of(id));
        return service.batchCopy(project, request, 1L).get(0);
    }

    @Test
    @DisplayName("额度关闭：同一线程里嵌套的新事务也不用外层还没提交的名字；外层自己再用不受影响")
    void aNestedTransactionPicksAnotherName() throws Exception {
        quotaOff(() -> {
            var outer = new org.springframework.transaction.support.TransactionTemplate(transactions);
            var nested = new org.springframework.transaction.support.TransactionTemplate(transactions);
            nested.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            outer.executeWithoutResult(status -> {
                create("同名.txt", "外", ProjectFileService.ConflictPolicy.RENAME);
                nested.executeWithoutResult(s -> create("同名.txt", "内", ProjectFileService.ConflictPolicy.RENAME));
                nested.executeWithoutResult(s -> {
                    s.setRollbackOnly();
                    var e = assertThrows(IllegalArgumentException.class, () -> create("同名.txt", "内二", ProjectFileService.ConflictPolicy.FAIL));
                    assertTrue(e.getMessage().contains("已存在同名文件"), e.getMessage());
                });
                create("同名.txt", "外二", ProjectFileService.ConflictPolicy.RENAME);
            });
            assertEquals(3, rows().size());
            assertEveryRowHasItsOwnFile();
            assertEquals("外", Files.readString(root.resolve("同名.txt")));
            assertEquals("内", Files.readString(root.resolve("同名 (1).txt")));
        });
    }

    @Test
    @DisplayName("额度关闭：回滚清理做完之前名字一直占着，别人写不进正要删的路径")
    void theNameStaysTakenUntilTheCleanupIsDone() throws Exception {
        quotaOff(() -> {
            commitFails();
            var meanwhile = new java.util.ArrayList<Object>();
            doAnswer(i -> {
                meanwhile.addAll(together(() -> create("占.txt", "一样", ProjectFileService.ConflictPolicy.FAIL)));
                return i.callRealMethod();
            }).when(storage).delete(anyString());
            assertThrows(IllegalStateException.class, () -> create("占.txt", "一样", ProjectFileService.ConflictPolicy.RENAME));
            assertEquals(1, meanwhile.size());
            assertTrue(meanwhile.get(0) instanceof IllegalArgumentException e && e.getMessage().contains("已存在同名文件"), "" + meanwhile);
            assertEquals(List.of(), onDisk());
        });
    }

    @Test
    @DisplayName("额度关闭：事务一结束名字就放开，提交、回滚都是，别的线程马上能用")
    void aNameIsFreeOnceTheTransactionEnds() throws Exception {
        quotaOff(() -> {
            for (boolean fails : new boolean[]{false, true, false, true}) {
                if (fails) commitFails();
                if (fails) assertThrows(IllegalStateException.class, () -> create("占.txt", "一", ProjectFileService.ConflictPolicy.RENAME));
                else create("占.txt", "一", ProjectFileService.ConflictPolicy.RENAME);
                clearFiles();
                Object next = together(() -> create("占.txt", "二", ProjectFileService.ConflictPolicy.FAIL)).get(0);
                assertInstanceOf(ProjectFile.class, next, "" + next);
                clearFiles();
            }
        });
    }

    // ---- write_file 新建从不覆盖（dev-board#3122）----

    private String writeText(Long parent, String name, String content) {
        return tools.write_file(name, content, project, parent, null, null);
    }

    private String contentOf(String receipt) throws Exception {
        return new String(service.getFileBytes(GeneratedFileLocation.createdId(receipt)), StandardCharsets.UTF_8);
    }

    private static com.fasterxml.jackson.databind.JsonNode json(String receipt) throws Exception {
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(receipt);
    }

    /** 两种部署 × 根目录与子文件夹。 */
    private void everywhere(org.junit.jupiter.api.function.ThrowingConsumer<Long> body) throws Exception {
        inBothDeployments(() -> {
            for (Long parent : new Long[]{null, folder}) {
                body.accept(parent);
                clearFiles();
            }
        });
    }

    @Test
    @DisplayName("write_file 先后写同名：两份都在；回执写明实际文件名与原文件编号，中英文都是")
    void writingTheSameNameAgainKeepsBoth() throws Exception {
        everywhere(parent -> {
            String first = writeText(parent, "稿.txt", "MARK0");
            assertTrue(json(first).path("message").isMissingNode(), "名字没变就不多说：" + first);
            String second = writeText(parent, "稿.txt", "MARK1");
            assertEquals("MARK0", contentOf(first));
            assertEquals("MARK1", contentOf(second));
            assertEquals("稿.txt", json(first).path("file_name").asText());
            assertEquals("稿 (1).txt", json(second).path("file_name").asText());
            String id = String.valueOf(GeneratedFileLocation.createdId(first));
            String said = json(second).path("message").asText();
            assertTrue(said.contains("稿 (1).txt") && said.contains("fileId=" + id) && said.contains("mode=overwrite"), second);
            String third = AppLanguageScope.call("en-US", () -> writeText(parent, "稿.txt", "MARK2"));
            said = json(third).path("message").asText();
            assertEquals("稿 (2).txt", json(third).path("file_name").asText());
            assertTrue(said.contains("was not changed") && said.contains("fileId=" + id), third);
            assertEquals("MARK2", contentOf(third));
            assertEquals(3, rows().size());
            assertEveryRowHasItsOwnFile();
        });
    }

    @Test
    @DisplayName("write_file 查名字时另一份同名的正好写完：两份都在，都报对自己的名字")
    void aSameNameWrittenDuringTheNameCheckKeepsBoth() throws Exception {
        everywhere(parent -> {
            var other = new java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<String>>();
            doAnswer(call -> {
                if (other.get() == null) {
                    other.set(new java.util.concurrent.CompletableFuture<>());
                    var writing = other.get();
                    new Thread(() -> {
                        ProjectContextHolder.setProjectId(String.valueOf(project));
                        try { writing.complete(writeText(parent, "稿.txt", "MARK0")); }
                        catch (Throwable e) { writing.completeExceptionally(e); }
                        finally { ProjectContextHolder.clear(); }
                    }).start();
                    // 官方云里对方可能正排在这一笔后面，等不到就继续
                    try { writing.get(1, java.util.concurrent.TimeUnit.SECONDS); }
                    catch (java.util.concurrent.TimeoutException queued) { /* 对方在排队 */ }
                }
                return call.callRealMethod();
            }).when(storage).exists(anyString());
            String mine = writeText(parent, "稿.txt", "MARK1");
            String theirs = other.get().get(30, java.util.concurrent.TimeUnit.SECONDS);
            doCallRealMethod().when(storage).exists(anyString());
            assertTrue(success(mine) && success(theirs), mine + theirs);
            assertEquals("MARK1", contentOf(mine));
            assertEquals("MARK0", contentOf(theirs));
            assertEquals(java.util.Set.of("稿.txt", "稿 (1).txt"),
                    java.util.Set.of(json(mine).path("file_name").asText(), json(theirs).path("file_name").asText()));
            assertEquals(2, rows().size());
            assertEveryRowHasItsOwnFile();
        });
    }

    @Test
    @DisplayName("write_file 只差大小写也算同名：另存带编号的一份，磁盘分不分大小写都一样")
    void aNameDifferingOnlyInCaseIsNumbered() throws Exception {
        everywhere(parent -> {
            String first = writeText(parent, "Notes.md", "MARK0");
            String second = writeText(parent, "notes.md", "MARK1");
            assertTrue(success(second), second);
            assertEquals("notes (1).md", json(second).path("file_name").asText());
            assertTrue(json(second).path("message").asText().contains("fileId=" + GeneratedFileLocation.createdId(first)), second);
            String third = writeText(parent, "NOTES.md", "MARK2");
            assertEquals("NOTES (2).md", json(third).path("file_name").asText(), "编号也不与 notes (1).md 只差大小写");
            assertEquals("MARK0", contentOf(first));
            assertEquals("MARK1", contentOf(second));
            assertEquals("MARK2", contentOf(third));
            assertEveryRowHasItsOwnFile();
        });
    }

    @Test
    @DisplayName("write_file 的名字被磁盘上没登记的文件占着：另存带编号的一份，那个文件不动，回执不给编号")
    void anUnregisteredFileIsNeverOverwritten() throws Exception {
        everywhere(parent -> {
            Path held = (parent == null ? root : root.resolve("文书")).resolve("稿.txt");
            Files.createDirectories(held.getParent());
            Files.write(held, THEIR_BYTES);
            String out = writeText(parent, "稿.txt", "MARK1");
            assertEquals("稿 (1).txt", json(out).path("file_name").asText());
            assertTrue(json(out).path("message").asText().contains("稿 (1).txt"), out);
            assertFalse(out.contains("fileId="), "没有登记就没有编号可给：" + out);
            assertEquals("MARK1", contentOf(out));
            assertArrayEquals(THEIR_BYTES, Files.readAllBytes(held));
            assertEquals(1, rows().size());
        });
    }
}
