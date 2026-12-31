// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.config.AiModelProperties;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.AppLanguageScope;
import com.checkba.service.LangText;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ProjectFileService.ConflictPolicy;
import com.checkba.service.ai.BackgroundTaskService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.PlatformAiChannel;
import com.checkba.service.ai.PptxServiceClient;
import com.checkba.storage.LocalFileStorageService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageProperties;
import com.checkba.storage.StorageServiceFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.AdditionalAnswers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * pptx_generate 只新建文件：名字被占用（项目里、回收站里、磁盘上没登记的）就存成带序号的新文件，已有文件不变，
 * 并说明实际文件名。真库、真事务、真磁盘；只有 PPT 服务是替身。
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(ProjectFileService.class)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:pptx-generate-naming;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PptxGenerateNamingTest {

    private static final long PROJECT = 42L;
    private static final byte[] OLD = {'P', 'K', 3, 4, 'o', 'l', 'd'};
    private static final byte[] NEW = {'P', 'K', 3, 4, 'n', 'e', 'w', '!'};

    @TempDir Path dir;
    @Autowired ProjectFileService service;
    @Autowired ProjectFileRepository files;
    @MockBean StorageServiceFactory storages;
    @MockBean com.checkba.service.ai.ProjectRagService rag;
    @MockBean com.checkba.version.WorkSessionService sessions;
    @MockBean com.checkba.service.UserService userService;
    @MockBean com.checkba.service.telemetry.TelemetryService telemetry;
    @MockBean com.checkba.service.evidence.EvidenceLinkService evidence;
    @MockBean com.checkba.service.mobile.CloudStorageQuotaService quota;

    private ProjectStorageResolver resolver;
    private Path root;

    @BeforeEach
    void setUp() {
        LangText.reset();
        StorageProperties props = new StorageProperties();
        props.getLocal().setRootPath(dir.toString());
        resolver = new ProjectStorageResolver(props, null);
        when(storages.getStorageService()).thenReturn(new LocalFileStorageService(resolver));
        root = dir.resolve("projects/" + PROJECT);
    }

    @AfterEach
    void tearDown() {
        LangText.reset();
        files.deleteAll();
    }

    private final List<String> taskFailures = new java.util.concurrent.CopyOnWriteArrayList<>();

    private String generate(ProjectFileService target, String fileName) {
        return generate(target, null, fileName, NEW);
    }

    private String generate(ProjectFileService target, Long parentId, String fileName, byte[] deck) {
        PptxServiceClient client = mock(PptxServiceClient.class);
        when(client.isHealthy()).thenReturn(true);
        when(client.generatePptxWithProgress(any(), any(), any(), anyString(), any(), anyBoolean(), any())).thenAnswer(call -> {
            Files.write(Path.of((String) call.getArgument(3)), deck);
            var done = new PptxServiceClient.PptxGenerationResult();
            done.setSuccess(true);
            done.setProjectId("svc-1");
            done.setPagesCount(3);
            done.setEditable(true);
            return done;
        });
        AiModelProperties models = mock(AiModelProperties.class);
        when(models.getOpenRouter()).thenReturn(new AiModelProperties.OpenRouter());
        ChatModelFactory factory = mock(ChatModelFactory.class);
        when(factory.resolveProvider()).thenReturn(AiModelProperties.Provider.OPENROUTER);
        when(factory.resolveOpenRouterApiKey()).thenReturn("sk-test");
        when(factory.resolveOpenRouterBaseUrl()).thenReturn("https://openrouter.ai/api/v1");
        BackgroundTaskService tasks = mock(BackgroundTaskService.class);
        when(tasks.registerTask(any(), any(), any(), any())).thenReturn("task-1");
        doAnswer(call -> taskFailures.add(call.getArgument(1))).when(tasks).failTask(any(), any());
        PptxTools tools = new PptxTools(client, target, files, mock(EditorBridgeService.class), storages, models, tasks,
                factory, mock(PlatformAiChannel.class), resolver, mock(com.checkba.service.pack.NativePackService.class));
        tools.setAigcLabelsForTest(labels);
        return tools.performPptGenerationWithProgress("汇报", PROJECT, parentId, fileName, null, language, null, "conv", 7L, true);
    }

    /** Output language passed to the generation (recorded in the file so a missing-page retry draws in it). */
    private String language = "zh";

    private PptxTools bareTools() {
        return new PptxTools(mock(PptxServiceClient.class), service, files, mock(EditorBridgeService.class), storages,
                mock(AiModelProperties.class), mock(BackgroundTaskService.class), mock(ChatModelFactory.class),
                mock(PlatformAiChannel.class), resolver, mock(com.checkba.service.pack.NativePackService.class));
    }

    private ProjectFile existing(String name) {
        return service.createFileWithContent(PROJECT, null, name, "pptx", 7L, ConflictPolicy.FAIL, OLD, null);
    }

    private List<String> onDisk() throws Exception {
        try (var list = Files.list(root)) {
            return list.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    private void assertSavedAs(String out, String name) throws Exception {
        assertTrue(out.startsWith("PPTX 生成成功"), out);
        assertTrue(out.contains("- 文件名: " + name + "\n"), out);
        assertArrayEquals(NEW, Files.readAllBytes(root.resolve(name)));
        ProjectFile row = files.findByProjectIdAndParentIdAndNameAndIsDeletedFalse(PROJECT, null, name).orElseThrow();
        assertEquals("projects/" + PROJECT + "/" + name, row.getFilePath());
        assertEquals((long) NEW.length, row.getFileSize());
    }

    private static void assertSaysRenamed(String out, String from, String to) {
        assertTrue(out.contains("“" + from + "”这个名字已被占用") && out.contains("存成了“" + to + "”，原来的文件没有改动"), out);
    }

    @Test
    @DisplayName("项目里已有同名文件：另存为带序号的新文件，再来一次接着编号")
    void aFileInTheProjectIsKept() throws Exception {
        ProjectFile old = existing("汇报.pptx");
        String wps = old.getWpsFileId();

        String out = generate(service, "汇报");
        assertArrayEquals(OLD, Files.readAllBytes(root.resolve("汇报.pptx")));
        assertSavedAs(out, "汇报 (1).pptx");
        assertSaysRenamed(out, "汇报.pptx", "汇报 (1).pptx");
        assertEquals(wps, files.findById(old.getId()).orElseThrow().getWpsFileId());

        assertSavedAs(generate(service, "汇报"), "汇报 (2).pptx");
        assertEquals(List.of("汇报 (1).pptx", "汇报 (2).pptx", "汇报.pptx"), onDisk(), "不留临时文件");
    }

    @Test
    @DisplayName("回收站里有同名文件：它的内容不变，还原后仍是原来那份")
    void aFileInTheRecycleBinIsKept() throws Exception {
        ProjectFile old = existing("汇报.pptx");
        service.delete(old.getId(), 7L);

        String out = generate(service, "汇报");
        assertArrayEquals(OLD, Files.readAllBytes(root.resolve("汇报.pptx")));
        assertSavedAs(out, "汇报 (1).pptx");
        assertSaysRenamed(out, "汇报.pptx", "汇报 (1).pptx");

        service.restore(old.getId(), 7L);
        assertArrayEquals(OLD, service.getFileBytes(old.getId()));
    }

    @Test
    @DisplayName("磁盘上有、项目里没登记的同名文件也不动")
    void anUnregisteredFileOnDiskIsKept() throws Exception {
        Files.createDirectories(root);
        Files.write(root.resolve("汇报.pptx"), OLD);

        String out = generate(service, "汇报");
        assertArrayEquals(OLD, Files.readAllBytes(root.resolve("汇报.pptx")));
        assertSavedAs(out, "汇报 (1).pptx");
        assertSaysRenamed(out, "汇报.pptx", "汇报 (1).pptx");
    }

    @Test
    @DisplayName("生成时把输出语言记进文件元数据：只补缺的页时照它出图（英文稿不变成中文）")
    void theDeckLanguageIsRecordedWithTheFile() throws Exception {
        language = "en";
        generate(service, "English deck");
        ProjectFile row = files.findByProjectIdAndParentIdAndNameAndIsDeletedFalse(PROJECT, null, "English deck.pptx").orElseThrow();
        var meta = cn.hutool.json.JSONUtil.parseObj(row.getMetaJson());
        assertEquals("svc-1", meta.getStr(PptxTools.SERVICE_PROJECT_META));
        assertEquals("en", meta.getStr(PptxTools.LANGUAGE_META));
    }

    @Test
    @DisplayName("补好缺页的整份另存为新文件：原文件一个字节不动，再补一次用下一个空名字")
    void aCompletedDeckIsSavedNextToTheOriginal() throws Exception {
        ProjectFile original = existing("汇报.pptx");
        PptxTools tools = bareTools();
        Path temp = tools.tempNextTo(PROJECT, null, "汇报 (补全).pptx");
        assertEquals(root, temp.getParent(), "the temporary file is in the destination folder (same disk)");
        assertTrue(temp.getFileName().toString().startsWith("~$awd-pptx-"));
        Files.write(temp, NEW);
        ProjectFile made = tools.saveRegeneratedDeck(temp, PROJECT, null, "汇报 (补全).pptx", "svc-1", "en");
        assertEquals("汇报 (补全).pptx", made.getName());
        assertArrayEquals(NEW, Files.readAllBytes(root.resolve("汇报 (补全).pptx")));
        assertArrayEquals(OLD, Files.readAllBytes(root.resolve("汇报.pptx")), "the original is not overwritten");
        assertEquals("en", cn.hutool.json.JSONUtil.parseObj(files.findById(made.getId()).orElseThrow().getMetaJson())
                .getStr(PptxTools.LANGUAGE_META));
        Path again = tools.tempNextTo(PROJECT, null, "汇报 (补全).pptx");
        Files.write(again, NEW);
        assertEquals("汇报 (补全) (1).pptx", tools.saveRegeneratedDeck(again, PROJECT, null, "汇报 (补全).pptx", "svc-1", "en").getName());
        assertEquals(original.getId(), files.findByProjectIdAndParentIdAndNameAndIsDeletedFalse(PROJECT, null, "汇报.pptx").orElseThrow().getId());
    }

    @Test
    @DisplayName("名字没被占用：用要求的名字，不提重名")
    void aFreeNameIsUsedAsIs() throws Exception {
        existing("别的.pptx");
        String out = generate(service, "汇报");
        assertSavedAs(out, "汇报.pptx");
        assertFalse(out.contains(PptxTools.RENAMED_LINE), out);
        assertEquals(List.of("别的.pptx", "汇报.pptx"), onDisk());
    }

    @Test
    @DisplayName("登记失败：不留新文件，已有文件不变")
    void aFailedRegistrationLeavesNothingBehind() throws Exception {
        existing("汇报.pptx");
        ProjectFileService failing = mock(ProjectFileService.class, AdditionalAnswers.delegatesTo(service));
        doThrow(new IllegalStateException("no space")).when(failing)
                .createOrUpdateFile(any(), any(), any(), any(), any(), any(), any(), any());

        String out = generate(failing, "汇报");
        assertArrayEquals(OLD, Files.readAllBytes(root.resolve("汇报.pptx")));
        assertTrue(out.startsWith("错误："), out);
        assertFalse(out.contains(dir.toString()), out);
        assertEquals(List.of("汇报.pptx"), onDisk());
        assertEquals(1, files.count());
    }

    @Test
    @DisplayName("英文界面用英文说明")
    void theNoteFollowsTheAppLanguage() {
        existing("Deck.pptx");
        String[] out = new String[1];
        AppLanguageScope.run("en-US", () -> out[0] = generate(service, "Deck"));
        assertTrue(out[0].contains("saved as “Deck (1).pptx”. The existing file was not changed."), out[0]);
    }

    // ---- 进位 ----

    /** 两个生成都先算好名字再一起往下走：每一轮两份都要在，各自是自己的正文，返回的名字与登记一致。 */
    @Test
    @DisplayName("两个生成抢同一个名字：两份都保留")
    void twoGenerationsForOneNameKeepBoth() throws Exception {
        for (int round = 0; round < 60; round++) {
            String name = "C" + round;
            var barrier = new java.util.concurrent.CyclicBarrier(2);
            var calls = new java.util.concurrent.ConcurrentHashMap<Thread, Integer>();
            ProjectFileService together = mock(ProjectFileService.class, AdditionalAnswers.delegatesTo(service));
            doAnswer(call -> {
                var place = service.availablePlace(call.getArgument(0), call.getArgument(1), call.getArgument(2));
                // 第一次取名是给临时文件找文件夹，第二次才是定名
                if (calls.merge(Thread.currentThread(), 1, Integer::sum) == 2) barrier.await(30, java.util.concurrent.TimeUnit.SECONDS);
                return place;
            }).when(together).availablePlace(any(), any(), any());
            var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                byte[] one = ("PK one " + round).getBytes(), two = ("PK two " + round).getBytes();
                var a = pool.submit(() -> generate(together, null, name, one));
                var b = pool.submit(() -> generate(together, null, name, two));
                String first = savedName(a.get()), second = savedName(b.get());
                assertEquals(java.util.Set.of(name + ".pptx", name + " (1).pptx"), java.util.Set.of(first, second));
                assertArrayEquals(one, contentOf(null, first));
                assertArrayEquals(two, contentOf(null, second));
            } finally {
                pool.shutdownNow();
            }
        }
        assertEquals(120, onDisk().size(), "不留临时文件");
    }

    private static String savedName(String out) {
        assertTrue(out.startsWith("PPTX 生成成功"), out);
        return out.lines().filter(l -> l.startsWith("- 文件名: ")).findFirst().orElseThrow().substring("- 文件名: ".length());
    }

    /** 按登记去磁盘上取内容。 */
    private byte[] contentOf(Long parentId, String name) throws Exception {
        return service.getFileBytes(files.findByProjectIdAndParentIdAndNameAndIsDeletedFalse(PROJECT, parentId, name).orElseThrow().getId());
    }

    private void assertFailedWithoutPaths(String out) throws Exception {
        assertTrue(out.startsWith("错误："), out);
        assertEquals(1, taskFailures.size());
        for (String said : List.of(out, taskFailures.get(0))) {
            assertFalse(said.contains(dir.toString()) || said.contains("projects/"), said);
        }
        try (var walk = Files.walk(dir)) {
            assertEquals(List.of(), walk.filter(p -> p.getFileName().toString().startsWith("~$")).toList(), "临时文件清掉");
        }
    }

    @Test
    @DisplayName("名字被失效的链接占着：说明没存成，话里没有路径")
    void aNameThatCannotBeTakenIsExplainedWithoutPaths() throws Exception {
        Files.createDirectories(root);
        Files.createSymbolicLink(root.resolve("L.pptx"), root.resolve("nowhere"));
        assertFailedWithoutPaths(generate(service, "L"));
        assertEquals(List.of("L.pptx"), onDisk());
        assertEquals(0, files.count());
    }

    @Test
    @DisplayName("生成期间目标文件夹进了回收站：报错，不写到别处")
    void aFolderDeletedDuringGenerationStopsTheSave() throws Exception {
        existing("Q.pptx");
        ProjectFile folder = service.createFolder(PROJECT, null, "F", 7L);
        ProjectFileService late = mock(ProjectFileService.class, AdditionalAnswers.delegatesTo(service));
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(call -> {
            if (calls.incrementAndGet() == 2) service.delete(folder.getId(), 7L);
            return service.availablePlace(call.getArgument(0), call.getArgument(1), call.getArgument(2));
        }).when(late).availablePlace(any(), any(), any());
        String out = generate(late, folder.getId(), "Q", NEW);
        assertFailedWithoutPaths(out);
        assertTrue(out.contains("目标文件夹已不在项目里"), out);
        assertArrayEquals(OLD, Files.readAllBytes(root.resolve("Q.pptx")));
        try (var walk = Files.walk(root)) {
            assertEquals(List.of("Q.pptx"), walk.filter(Files::isRegularFile).map(p -> p.getFileName().toString()).toList());
        }
        assertEquals(2, files.count());
    }

    // ---- 子文件夹（后台线程上没有项目上下文） ----

    @Test
    @DisplayName("存进子文件夹；同名在项目里、回收站里、磁盘上时都加序号，原文件不变")
    void savesIntoASubfolderAndKeepsWhatIsThere() throws Exception {
        assertNull(com.checkba.service.ai.context.ProjectContextHolder.getProjectIdAsLong());
        Long folder = service.createFolder(PROJECT, null, "F", 7L).getId();
        assertEquals("新.pptx", savedName(generate(service, folder, "新", NEW)));
        assertArrayEquals(NEW, Files.readAllBytes(root.resolve("F/新.pptx")));

        ProjectFile live = service.createFileWithContent(PROJECT, folder, "活.pptx", "pptx", 7L, ConflictPolicy.FAIL, OLD, null);
        ProjectFile binned = service.createFileWithContent(PROJECT, folder, "删.pptx", "pptx", 7L, ConflictPolicy.FAIL, OLD, null);
        service.delete(binned.getId(), 7L);
        Files.write(root.resolve("F/散.pptx"), OLD);
        for (String name : List.of("活", "删", "散")) {
            String out = generate(service, folder, name, NEW);
            assertEquals(name + " (1).pptx", savedName(out));
            assertSaysRenamed(out, name + ".pptx", name + " (1).pptx");
            assertArrayEquals(OLD, Files.readAllBytes(root.resolve("F/" + name + ".pptx")));
            assertArrayEquals(NEW, contentOf(folder, name + " (1).pptx"));
        }
        assertArrayEquals(OLD, service.getFileBytes(live.getId()));
    }

    @Test
    @DisplayName("别的项目的文件夹、文件、已删除的文件夹、不存在的编号都不接受")
    void onlyALiveFolderOfThisProjectIsAccepted() throws Exception {
        ProjectFile foreign = service.createFolder(43L, null, "G", 7L);
        ProjectFile file = existing("a.pptx");
        ProjectFile binned = service.createFolder(PROJECT, null, "H", 7L);
        service.delete(binned.getId(), 7L);
        for (Long id : List.of(foreign.getId(), file.getId(), binned.getId(), 987654L)) {
            assertEquals("错误：指定的父文件夹不存在或不是文件夹，ID=" + id, generate(service, id, "新", NEW));
        }
        assertEquals(List.of("a.pptx"), onDisk());
    }

    // ---- 保存中的临时文件不给别处看见 ----

    @Test
    @DisplayName("列目录、按名搜索与知识检索都跳过 ~$ 开头的文件")
    void filesBeingSavedAreNotListed() throws Exception {
        existing("a.pptx");
        Files.writeString(root.resolve("~$awd-pptx-x.tmp"), "half written");
        Files.writeString(root.resolve("note.txt"), "text");
        FileTools tools = new FileTools(service, files, mock(EditorBridgeService.class), null, resolver, null, null, null, null);
        com.checkba.service.ai.context.ProjectContextHolder.setProjectId("" + PROJECT);
        try {
            String listed = tools.list_files(PROJECT, null), found = tools.search_project_files("*", null);
            assertTrue(listed.contains("note.txt") && found.contains("note.txt"), listed + found);
            assertFalse(listed.contains("~$") || found.contains("~$"), listed + found);
        } finally {
            com.checkba.service.ai.context.ProjectContextHolder.clear();
        }
        var scanner = mock(com.checkba.service.ai.ProjectRagService.class, CALLS_REAL_METHODS);
        List<dev.langchain4j.data.document.Document> scanned = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                scanner, "scanDirectory", root, new dev.langchain4j.data.document.parser.TextDocumentParser(), "",
                (java.util.function.Predicate<java.nio.file.Path>) path -> false);
        assertTrue(scanned.stream().anyMatch(d -> d.text().equals("text")));
        assertTrue(scanned.stream().noneMatch(d -> d.text().equals("half written")));
    }

    private com.checkba.service.aigc.AigcFileLabels labels;

    @Test
    @DisplayName("dev-board#3049：生成的 PPT 带 AIGC 标识；补页沿用原编号，旧文件没有的按新生成的盖")
    void generatedDecksCarryTheAigcRecord(@TempDir Path home) throws Exception {
        labels = com.checkba.service.aigc.AigcTestLabels.mainland(home, true);
        generate(service, null, "汇报.pptx", com.checkba.service.aigc.AigcTestLabels.sample("pptx"));
        assertEquals(List.of(), taskFailures);
        var entry = com.checkba.service.aigc.AigcTestLabels.entryOf(Files.readAllBytes(root.resolve("汇报.pptx")), "pptx", home, "pptx-generate");
        assertEquals("conv", entry.conversationId());
        assertEquals(7L, entry.userId());

        ProjectFile made = files.findAll().stream().filter(f -> "汇报.pptx".equals(f.getName())).findFirst().orElseThrow();
        PptxTools tools = bareTools();
        tools.setAigcLabelsForTest(labels);
        Path temp = dir.resolve("again.pptx");
        Files.write(temp, com.checkba.service.aigc.AigcTestLabels.sample("pptx"));
        tools.labelRegeneratedDeck(made, temp, 7L, "conv-2");
        assertEquals(entry.id(), com.checkba.service.aigc.AigcTestLabels.numberIn(Files.readAllBytes(temp), "pptx"));

        Files.write(root.resolve("汇报.pptx"), com.checkba.service.aigc.AigcTestLabels.sample("pptx"));
        Files.write(temp, com.checkba.service.aigc.AigcTestLabels.sample("pptx"));
        tools.labelRegeneratedDeck(made, temp, 7L, "conv-2");
        assertEquals("conv-2", com.checkba.service.aigc.AigcTestLabels.entryOf(Files.readAllBytes(temp), "pptx", home, "pptx-complete").conversationId());
    }

    @Test
    @DisplayName("dev-board#3049：导出的可编辑 PPT 带 AIGC 标识")
    void theEditableExportCarriesTheAigcRecord(@TempDir Path home) throws Exception {
        PptxServiceClient client = mock(PptxServiceClient.class);
        doAnswer(call -> { Files.write(Path.of((String) call.getArgument(1)), com.checkba.service.aigc.AigcTestLabels.sample("pptx")); return null; })
                .when(client).downloadPptx(anyString(), anyString());
        PptxTools tools = new PptxTools(client, service, files, mock(EditorBridgeService.class), storages,
                mock(AiModelProperties.class), mock(BackgroundTaskService.class), mock(ChatModelFactory.class),
                mock(PlatformAiChannel.class), resolver, mock(com.checkba.service.pack.NativePackService.class));
        tools.setAigcLabelsForTest(com.checkba.service.aigc.AigcTestLabels.mainland(home, true));
        var ctx = mock(com.checkba.service.ai.tools.ToolContext.class);
        when(ctx.projectId()).thenReturn(PROJECT);
        when(ctx.conversationId()).thenReturn("conv-3");
        com.checkba.service.ai.tools.ToolContextHolder.set(ctx);
        try {
            assertEquals("可编辑.pptx", tools.saveEditableExportToProject("/files/x.pptx", "可编辑.pptx", null));
        } finally {
            com.checkba.service.ai.tools.ToolContextHolder.clear();
        }
        assertEquals("conv-3", com.checkba.service.aigc.AigcTestLabels.entryOf(Files.readAllBytes(root.resolve("可编辑.pptx")), "pptx", home, "pptx-export").conversationId());
    }
}
