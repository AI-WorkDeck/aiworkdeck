// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.ai.tools.FileTools;
import com.checkba.service.ai.tools.ToolContext;
import com.checkba.service.mobile.CloudStorageQuotaService;
import com.checkba.service.plugin.PluginHostFactory;
import com.checkba.storage.LocalFileStorageService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageProperties;
import com.checkba.storage.StorageServiceFactory;
import com.checkba.version.WorkSessionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 新建、上传、插件与 AI 写文件时，名字只被旧内容（回收站里的，或磁盘上没登记的）占着的情形。
 * 真实的库查询与本机磁盘；上传走文件接口用的同一个落盘方法，write_file 与插件写文件走各自的入口。
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:new-file-held-place;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
// 上传不许在外层事务里调用；建、删、还原各自用真实事务。
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class NewFileHeldPlaceTest {
    /** 本机文件夹项目 / 托管项目。 */
    enum Kind { LOCAL_FOLDER, MANAGED }
    /** 旧内容：在回收站里 / 在磁盘上没有登记。 */
    enum Old { RECYCLED, UNREGISTERED }
    enum Action {
        BLANK("新建文档.docx", false), BLANK_IN_FOLDER("新建文档.docx", true),
        UPLOAD("合同.txt", false), UPLOAD_IN_FOLDER("合同.txt", true),
        /** Office 加载项传文件：parentId 为 null、带大小，再传字节。 */
        ADDIN("合同.docx", false),
        /** 加密文档另存：建在原文件所在的文件夹，字节不带分段位置与总大小。 */
        PROTECTED_COPY("合同.docx", true),
        PLUGIN("合同.txt", false), PLUGIN_IN_FOLDER("合同.txt", true),
        WRITE_FILE("合同.txt", false), WRITE_FILE_IN_FOLDER("合同.txt", true);
        final String name;
        final boolean inFolder;
        Action(String name, boolean inFolder) { this.name = name; this.inFolder = inFolder; }
        String type() { return name.substring(name.lastIndexOf('.') + 1); }
        boolean blank() { return this == BLANK || this == BLANK_IN_FOLDER; }
        boolean plugin() { return this == PLUGIN || this == PLUGIN_IN_FOLDER; }
        boolean writeFile() { return this == WRITE_FILE || this == WRITE_FILE_IN_FOLDER; }
    }

    private static final long USER = 1L;
    private static final String FOLDER = "往来文件";
    private static final AtomicLong PROJECT_IDS = new AtomicLong(285200);
    private static final byte[] OLD_TEXT = "OLD-旧内容\r\n保留原字节\u0000".getBytes(StandardCharsets.UTF_8);
    private static final String NEW_TEXT = "NEW-新内容\n上传或 AI 写入";

    @TempDir Path temp;
    @Autowired ProjectFileRepository files;
    @Autowired EntityManager em;
    @Autowired PlatformTransactionManager transactions;
    private TransactionTemplate transaction;
    private ProjectFileService service;
    private ProjectFileContentService content;
    private LocalFileStorageService storage;
    private ProjectStorageResolver resolver;
    private FileTools tools;
    private PluginHostFactory plugins;
    private long projectId;
    /** 当前用例的目标文件夹；null 为项目根目录。 */
    private Long parentId;
    private byte[] blank;
    private byte[] oldDocx;
    private byte[] newDocx;

    @AfterEach
    void clearContext() {
        ProjectContextHolder.clear();
        if (plugins != null) plugins.clear();
        LangText.reset();
    }

    private void setUp(Kind kind, boolean inFolder) throws Exception {
        LangText.reset();
        projectId = PROJECT_IDS.incrementAndGet();
        transaction = new TransactionTemplate(transactions);
        Project project = new Project();
        project.setId(projectId);
        if (kind == Kind.LOCAL_FOLDER) project.setLocalRoot(temp.resolve("matter").toString());
        ProjectRepository projects = mock(ProjectRepository.class);
        when(projects.findById(projectId)).thenReturn(Optional.of(project));
        StorageProperties properties = new StorageProperties();
        properties.getLocal().setRootPath(temp.resolve("storage").toString());
        properties.getLocal().setTemplatePath(temp.resolve("missing.docx").toString());
        resolver = new ProjectStorageResolver(properties, projects);
        storage = new LocalFileStorageService(resolver);
        StorageServiceFactory factory = mock(StorageServiceFactory.class);
        when(factory.getStorageService()).thenReturn(storage);
        WorkSessionService sessions = mock(WorkSessionService.class);
        when(sessions.withFileContentWriteLock(anyLong(), any()))
                .thenAnswer(invocation -> ((Supplier<?>) invocation.getArgument(1)).get());
        service = new ProjectFileService(files, mock(com.checkba.service.ai.ProjectRagService.class),
                factory, sessions, mock(UserService.class), mock(com.checkba.service.quota.StageQuotaService.class),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.evidence.EvidenceLinkService.class));
        service.setStorageResolverForTest(resolver);
        ProjectMemberService members = mock(ProjectMemberService.class);
        when(members.hasReadPermission(projectId, USER)).thenReturn(true);
        when(members.hasWritePermission(projectId, USER)).thenReturn(true);
        content = new ProjectFileContentService(files, factory, members, mock(ProjectFileAccessService.class),
                resolver, sessions, transactions, mock(CloudStorageQuotaService.class));
        ReflectionTestUtils.setField(content, "entityManager", em);
        tools = new FileTools(service, files, mock(EditorBridgeService.class), null, resolver, null, null, null, null);
        ProjectContextHolder.setProjectId(String.valueOf(projectId));
        ProjectContextHolder.setUserId(USER);

        plugins = new PluginHostFactory(service, files, factory, members, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, new ObjectMapper());
        plugins.bindCall(new ToolContext(projectId, "conv", USER, null));
        parentId = inFolder ? tx(() -> service.createFolder(projectId, null, FOLDER, USER)).getId() : null;

        storage.createFromTemplate("projects/" + projectId + "/blank-oracle.docx");
        blank = bytes("projects/" + projectId + "/blank-oracle.docx");
        oldDocx = docx("旧文档正文");
        newDocx = docx("新文档正文");
    }

    private byte[] docx(String text) throws Exception {
        try (XWPFDocument doc = new XWPFDocument(new ByteArrayInputStream(blank));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            doc.createParagraph().createRun().setText(text);
            doc.write(out);
            return out.toByteArray();
        }
    }

    static Stream<Arguments> heldCases() {
        return Stream.of(Action.values()).flatMap(action -> Stream.of(Old.values()).flatMap(old ->
                Stream.of(Kind.values()).map(kind -> Arguments.of(action, old, kind))));
    }

    static Stream<Arguments> actionsAndKinds() {
        return Stream.of(Action.values()).flatMap(action -> Stream.of(Kind.values()).map(kind -> Arguments.of(action, kind)));
    }

    static Stream<Arguments> oldAndKinds() {
        return Stream.of(Old.values()).flatMap(old -> Stream.of(Kind.values()).map(kind -> Arguments.of(old, kind)));
    }

    @ParameterizedTest(name = "{0} / {1} / {2}")
    @MethodSource("heldCases")
    @DisplayName("名字只被旧内容占着：新文件自动加编号，旧内容逐字节不变，回收站里的能原样还原")
    void aNameHeldByOldContentIsNumberedAndTheOldBytesStay(Action action, Old old, Kind kind) throws Exception {
        setUp(kind, action.inFolder);
        byte[] original = original(action);
        Long oldId = hold(action.name, action.type(), old, original);
        Outcome outcome = run(action, action.name);
        byte[] oldAfter = bytes(key(action.name));
        byte[] newBytes = outcome.file == null ? null : bytes(outcome.file.getFilePath());
        String newPath = outcome.file == null ? null : outcome.file.getFilePath();
        String newName = outcome.file == null ? null : outcome.file.getName();
        byte[] restored = oldId == null ? null : restore(oldId, outcome.file);
        assertAll(
                () -> assertNull(outcome.error, "creation must succeed"),
                () -> assertEquals(numbered(action.name), newName),
                () -> assertEquals(key(numbered(action.name)), newPath),
                () -> assertArrayEquals(expected(action), newBytes, "the new file holds the requested bytes"),
                () -> assertArrayEquals(original, oldAfter, "the old bytes must not change"),
                () -> { if (oldId != null) assertArrayEquals(original, restored, "the restored file holds the old bytes"); });
    }

    @ParameterizedTest(name = "{0} / {1}")
    @MethodSource("actionsAndKinds")
    @DisplayName("名字空着：保留原名")
    void aFreeNameIsKept(Action action, Kind kind) throws Exception {
        setUp(kind, action.inFolder);
        Outcome outcome = run(action, action.name);
        assertNull(outcome.error);
        assertEquals(action.name, outcome.file.getName());
        assertEquals(key(action.name), outcome.file.getFilePath());
        assertArrayEquals(expected(action), bytes(outcome.file.getFilePath()));
    }

    @ParameterizedTest(name = "{0} / {1}")
    @MethodSource("actionsAndKinds")
    @DisplayName("同名文件在用：新建与上传照旧报错；write_file 就地更新同一份")
    void aNameInUseKeepsItsBehaviour(Action action, Kind kind) throws Exception {
        setUp(kind, action.inFolder);
        ProjectFile live = seed(action.name, action.type(), original(action));
        Outcome outcome = run(action, action.name);
        assertEquals(1, liveFiles().size());
        if (action.writeFile()) {
            assertNull(outcome.error);
            assertEquals(live.getId(), outcome.file.getId());
            assertEquals(action.name, outcome.file.getName());
            assertArrayEquals(expected(action), bytes(live.getFilePath()));
            assertEquals((long) expected(action).length, row(live.getId()).getFileSize());
        } else {
            assertInstanceOf(IllegalArgumentException.class, outcome.error);
            assertNull(outcome.file);
            assertArrayEquals(original(action), bytes(live.getFilePath()));
        }
    }

    @ParameterizedTest(name = "{0} / {1}")
    @MethodSource("oldAndKinds")
    @DisplayName("调用方给了路径：登记那个位置已有的文件，名字、路径、字节都不变")
    void aGivenPathIsNeverRenumbered(Old old, Kind kind) throws Exception {
        setUp(kind, false);
        hold("合同.txt", "txt", old, OLD_TEXT);
        ProjectFile created = tx(() -> service.createFile(projectId, null, "合同.txt", "txt", (long) OLD_TEXT.length,
                key("合同.txt"), null, USER));
        assertEquals("合同.txt", created.getName());
        assertEquals(key("合同.txt"), created.getFilePath());
        assertArrayEquals(OLD_TEXT, bytes(key("合同.txt")));
        assertNull(bytes(key("合同 (1).txt")));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    @DisplayName("回收站里的旧文件与新名字只差大小写：同一个磁盘文件时加编号，两个磁盘文件时各自保留，旧内容都不变")
    void aRecycledNameDifferingOnlyInCaseKeepsItsBytes(Kind kind) throws Exception {
        setUp(kind, false);
        Long oldId = hold("合同A.txt", "txt", Old.RECYCLED, OLD_TEXT);
        boolean sameDiskFile = storage.exists(key("合同a.txt"));
        Outcome outcome = run(Action.UPLOAD, "合同a.txt");
        assertNull(outcome.error);
        assertEquals(sameDiskFile ? "合同a (1).txt" : "合同a.txt", outcome.file.getName());
        assertArrayEquals(OLD_TEXT, bytes(key("合同A.txt")));
        assertArrayEquals(expected(Action.UPLOAD), bytes(outcome.file.getFilePath()));
        assertArrayEquals(OLD_TEXT, restore(oldId, outcome.file));
    }

    /** 让旧内容占住这个名字；在回收站里的返回它的 id，没登记的返回 null。 */
    private Long hold(String name, String type, Old old, byte[] original) throws Exception {
        Long id = null;
        if (old == Old.RECYCLED) {
            Long seeded = seed(name, type, original).getId();
            tx(() -> { service.delete(seeded, USER); return null; });
            assertTrue(row(seeded).getIsDeleted());
            id = seeded;
        } else {
            storage.save(key(name), new ByteArrayInputStream(original));
        }
        assertTrue(liveFiles().isEmpty());
        assertArrayEquals(original, bytes(key(name)));
        return id;
    }

    private record Outcome(ProjectFile file, Exception error) {}

    private Outcome run(Action action, String name) {
        try {
            byte[] data = expected(action);
            if (action.writeFile()) {
                String result = tx(() -> tools.write_file(name, NEW_TEXT, projectId, parentId, "create", null));
                var json = new ObjectMapper().readTree(result);
                assertEquals("success", json.path("status").asText(), result);
                return new Outcome(row(json.get("db_id").asLong()), null);
            }
            if (action.plugin()) {
                var info = tx(() -> plugins.forPlugin("demo").files().write(projectId, parentId, name,
                        new ByteArrayInputStream(data), com.checkba.plugin.api.ConflictPolicy.FAIL));
                return new Outcome(row(info.id()), null);
            }
            // 与文件接口相同：不传冲突策略，也不传路径
            ProjectFile created = tx(() -> service.createFile(projectId, parentId, name, action.type(),
                    action.blank() ? null : (long) data.length, null, service.generateWpsFileId(projectId), USER));
            if (action == Action.PROTECTED_COPY) {
                content.upload(created.getId(), projectId, USER, new ByteArrayInputStream(data), data.length, null, false, null, null);
            } else if (!action.blank()) {
                content.upload(created.getId(), projectId, USER, new ByteArrayInputStream(data), data.length, 0L, false,
                        String.valueOf(data.length), null);
            }
            return new Outcome(row(created.getId()), null);
        } catch (Exception error) {
            return new Outcome(null, error);
        }
    }

    /** 还原回收站里的旧文件，返回还原后读到的字节；名字被新文件占着时先给新文件改名。 */
    private byte[] restore(Long oldId, ProjectFile created) throws Exception {
        try {
            tx(() -> { service.restore(oldId, USER); return null; });
        } catch (IllegalArgumentException conflict) {
            if (created == null) throw conflict;
            tx(() -> service.rename(created.getId(), "新文件已改名-" + created.getName(), USER));
            tx(() -> { service.restore(oldId, USER); return null; });
        }
        assertFalse(row(oldId).getIsDeleted());
        return bytes(row(oldId).getFilePath());
    }

    private ProjectFile seed(String name, String type, byte[] original) {
        return tx(() -> service.createFileWithContent(projectId, parentId, name, type, USER,
                ProjectFileService.ConflictPolicy.FAIL, original, null));
    }

    private List<ProjectFile> liveFiles() {
        return files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(projectId).stream()
                .filter(f -> !Boolean.TRUE.equals(f.getIsFolder())).toList();
    }

    private static String numbered(String name) {
        int dot = name.lastIndexOf('.');
        return name.substring(0, dot) + " (1)" + name.substring(dot);
    }

    private <T> T tx(Supplier<T> body) { return transaction.execute(status -> body.get()); }
    private ProjectFile row(Long id) { return files.findById(id).orElseThrow(); }
    private String key(String name) { return "projects/" + projectId + "/" + (parentId == null ? "" : FOLDER + "/") + name; }
    private byte[] original(Action action) { return "docx".equals(action.type()) ? oldDocx : OLD_TEXT; }
    private byte[] expected(Action action) {
        if (action.blank()) return blank;
        return "docx".equals(action.type()) ? newDocx : NEW_TEXT.getBytes(StandardCharsets.UTF_8);
    }
    private byte[] bytes(String key) throws Exception {
        Path path = resolver.resolve(key);
        return Files.exists(path) ? Files.readAllBytes(path) : null;
    }
}
