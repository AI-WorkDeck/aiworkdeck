// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.service.AppLanguageScope;
import com.checkba.service.LangText;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ProjectFileService.ConflictPolicy;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.ToolRegistry;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.storage.LocalFileStorageService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageProperties;
import com.checkba.storage.StorageServiceFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 纯文本写入工具不写 Word / Excel / PPT / PDF：拒绝、说明该用的工具、已有文件不变。真库、真磁盘。 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(ProjectFileService.class)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:write-file-office-target;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class WriteFileOfficeTargetTest {

    private static final long PROJECT = 42L;
    private static final byte[] OLD = {'P', 'K', 3, 4, 'o', 'l', 'd'};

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

    private FileTools tools;
    private TextFileEditTools textTools;

    @BeforeEach
    void setUp() {
        LangText.reset();
        StorageProperties props = new StorageProperties();
        props.getLocal().setRootPath(dir.toString());
        ProjectStorageResolver resolver = new ProjectStorageResolver(props, null);
        when(storages.getStorageService()).thenReturn(new LocalFileStorageService(resolver));
        tools = new FileTools(service, files, mock(EditorBridgeService.class), null, resolver, null, null, null, null);
        textTools = new TextFileEditTools(files, mock(com.checkba.service.ProjectFileContentService.class), sessions,
                mock(EditorBridgeService.class), userService);
        ProjectContextHolder.setProjectId("" + PROJECT);
    }

    @AfterEach
    void tearDown() {
        ProjectContextHolder.clear();
        LangText.reset();
        files.deleteAll();
    }

    private static void assertRefused(String out, String tool) {
        assertTrue(out.startsWith("Error"), out);
        assertFalse(new ToolRegistry.ToolResult(out, null, true).success(), out);
        assertTrue(out.contains(tool), out);
    }

    @ParameterizedTest
    @CsvSource({"合同.docx,doc_*", "旧稿.DOC,write_docx", "台账.xlsx,sheet_*", "汇报.pptx,slide_*", "传票.pdf,pdf_*"})
    @DisplayName("已有同名文件：根目录、子文件夹、覆盖模式都拒绝，内容与登记不变")
    void existingOfficeFilesAreKept(String name, String tool) throws Exception {
        String type = name.substring(name.lastIndexOf('.') + 1).toLowerCase();
        Long folder = service.createFolder(PROJECT, null, "文书", 7L).getId();
        for (Long parent : new Long[] {null, folder}) {
            ProjectFile old = service.createFileWithContent(PROJECT, parent, name, type, 7L, ConflictPolicy.FAIL, OLD, null);
            assertRefused(tools.write_file(name, "正文", PROJECT, parent, null, null), tool);
            assertRefused(textTools.overwriteText(old.getId(), "正文"), tool);
            assertArrayEquals(OLD, service.getFileBytes(old.getId()));
        }
        assertEquals(3, files.count());
    }

    @Test
    @DisplayName("没有同名文件也不建：不留下打不开的文件")
    void noUnreadableOfficeFileIsCreated() throws Exception {
        assertRefused(tools.write_file("新稿.docx", "正文", PROJECT, null, null, null), "write_docx");
        assertEquals(0, files.count());
        try (var walk = Files.walk(dir)) { assertEquals(List.of(), walk.filter(Files::isRegularFile).toList()); }
    }

    @Test
    @DisplayName("纯文本照常写；英文界面用英文说明")
    void plainTextStillWorks() {
        String out = tools.write_file("a.docx.md", "正文", PROJECT, null, null, null);
        assertTrue(new ToolRegistry.ToolResult(out, null, true).success(), out);
        AppLanguageScope.run("en-US", () -> {
            String refused = tools.write_file("a.pdf", "x", PROJECT, null, null, null);
            assertTrue(refused.contains("Nothing was written") && refused.contains("pdf_*"), refused);
        });
    }
}
