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
    @MockBean com.checkba.service.quota.StageQuotaService stage;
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

    private String generate(ProjectFileService target, String fileName) {
        PptxServiceClient client = mock(PptxServiceClient.class);
        when(client.isHealthy()).thenReturn(true);
        when(client.generatePptxWithProgress(any(), any(), any(), anyString(), any(), anyBoolean(), any())).thenAnswer(call -> {
            Files.write(Path.of((String) call.getArgument(3)), NEW);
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
        PptxTools tools = new PptxTools(client, target, files, mock(EditorBridgeService.class), storages, models, tasks,
                factory, mock(PlatformAiChannel.class), resolver, mock(com.checkba.service.pack.NativePackService.class));
        return tools.performPptGenerationWithProgress("汇报", PROJECT, null, fileName, null, "zh", null, "conv", 7L, true);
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
}
