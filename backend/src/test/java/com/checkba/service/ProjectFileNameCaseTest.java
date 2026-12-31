// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.ProjectFileService.ConflictPolicy;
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
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.AdditionalAnswers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.FileInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 文件名只差大小写时的规则：只改大小写的改名保留内容；导入按同名处理、加序号；彻底删除不动还有别的登记指着的磁盘文件。
 * 真库、真事务、真磁盘。测试自己探测所在的盘分不分大小写；没有注明的断言两种盘都成立。
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:project-file-name-case;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ProjectFileNameCaseTest {

    private static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");

    @TempDir Path dir;
    @Autowired ProjectFileRepository files;
    @Autowired ProjectRepository projects;
    @Autowired PlatformTransactionManager transactions;

    private ProjectFileService service;
    private ProjectStorageResolver resolver;
    private Long project;
    private Path root;
    private Path source;
    private boolean ignoresCase;

    @BeforeEach
    void setUp() throws Exception {
        LangText.reset();
        Files.writeString(dir.resolve("probe"), "");
        ignoresCase = Files.exists(dir.resolve("PROBE"));
        System.out.println("[name-case] this disk " + (ignoresCase ? "ignores" : "distinguishes") + " upper and lower case");
        source = Files.createDirectories(dir.resolve("source"));
        StorageProperties props = new StorageProperties();
        props.getLocal().setRootPath(dir.resolve("data").toString());
        props.getLocal().setTemplatePath(dir.resolve("none.docx").toString());
        resolver = new ProjectStorageResolver(props, projects);
        service = serviceWith(files);
        useProject(false);
    }

    @AfterEach
    void tearDown() {
        LangText.reset();
        files.deleteAll();
        projects.deleteAll();
    }

    private ProjectFileService serviceWith(ProjectFileRepository repo) {
        StorageServiceFactory storages = mock(StorageServiceFactory.class);
        when(storages.getStorageService()).thenReturn(new LocalFileStorageService(resolver));
        ProjectFileService s = new ProjectFileService(repo, mock(com.checkba.service.ai.ProjectRagService.class), storages,
                mock(com.checkba.version.WorkSessionService.class), mock(UserService.class),
                mock(com.checkba.service.quota.StageQuotaService.class),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.evidence.EvidenceLinkService.class));
        s.setStorageResolverForTest(resolver);
        return s;
    }

    /** 保存文件行时数据库报错；其余照常。 */
    private ProjectFileService failingOnSave() {
        ProjectFileRepository repo = mock(ProjectFileRepository.class, AdditionalAnswers.delegatesTo(files));
        doThrow(new IllegalStateException("database is down")).when(repo).save(any());
        return serviceWith(repo);
    }

    private void useProject(boolean localFolder) {
        Project p = new Project();
        p.setName("案件");
        p.setProjectType("BLANK");
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(1L);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(p.getCreatedAt());
        if (localFolder) p.setLocalRoot(dir.resolve("case-folder").toString());
        project = projects.saveAndFlush(p).getId();
        root = resolver.projectRoot(project);
    }

    private <T> T tx(Supplier<T> work) {
        return new TransactionTemplate(transactions).execute(status -> work.get());
    }

    private void rolledBack(Runnable work) {
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            work.run();
            status.setRollbackOnly();
        });
    }

    private ProjectFile file(Long parent, String name, String content) {
        return tx(() -> service.createFileWithContent(project, parent, name, "docx", 1L, ConflictPolicy.FAIL, content.getBytes(), null));
    }

    private ProjectFile folder(Long parent, String name) {
        return tx(() -> service.createFolder(project, parent, name, 1L));
    }

    /** 直接登记一行指向 path，不经过服务。 */
    private ProjectFile row(Long parent, String name, String path, boolean isFolder, boolean deleted) {
        ProjectFile f = new ProjectFile();
        f.setProjectId(project);
        f.setParentId(parent);
        f.setName(name);
        f.setIsFolder(isFolder);
        f.setIsDeleted(deleted);
        f.setFilePath(path);
        f.setSortOrder(0);
        f.setUserId(1L);
        f.setCreatedAt(LocalDateTime.now());
        f.setUpdatedAt(f.getCreatedAt());
        return files.saveAndFlush(f);
    }

    private String key(String relative) {
        return "projects/" + project + "/" + relative;
    }

    private String content(Long id) throws Exception {
        return Files.readString(resolver.resolve(files.findById(id).orElseThrow().getFilePath()));
    }

    private List<String> names(Path folder) throws Exception {
        try (var list = Files.list(folder)) {
            return list.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    private void assertUnchanged(ProjectFile before, String expected) throws Exception {
        ProjectFile now = files.findById(before.getId()).orElseThrow();
        assertEquals(before.getName(), now.getName());
        assertEquals(before.getFilePath(), now.getFilePath());
        assertEquals(expected, content(before.getId()));
        assertEquals(List.of(before.getName()), names(resolver.resolve(before.getFilePath()).getParent()));
    }

    private interface Work { void run() throws Exception; }

    /** 让 target 所在的文件夹（Windows：target 本身）这段时间里改不了名。 */
    private void whileLocked(Path target, Work work) throws Exception {
        if (WINDOWS) {
            try (FileInputStream open = new FileInputStream(target.toFile())) { work.run(); }
            return;
        }
        Path parent = target.getParent();
        var before = Files.getPosixFilePermissions(parent);
        Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assumeTrue(!Files.isWritable(parent), "running as a user who ignores permissions");
            work.run();
        } finally {
            Files.setPosixFilePermissions(parent, before);
        }
    }

    // ---- 只改大小写的改名 ----

    @ParameterizedTest(name = "本地文件夹项目={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("文件只改大小写：成功，内容不变，磁盘上是新名字")
    void renamingAFileByCaseKeepsItsContent(boolean localFolder) throws Exception {
        useProject(localFolder);
        ProjectFile f = file(null, "Report.docx", "body");
        tx(() -> service.rename(f.getId(), "report.docx", 1L));
        assertEquals("report.docx", files.findById(f.getId()).orElseThrow().getName());
        assertEquals(key("report.docx"), files.findById(f.getId()).orElseThrow().getFilePath());
        assertEquals("body", content(f.getId()));
        assertEquals(List.of("report.docx"), names(root));
    }

    @Test
    @DisplayName("普通改名与移动同样保留内容，不留旧文件")
    void ordinaryRenameAndMoveStillWork() throws Exception {
        ProjectFile f = file(null, "a.docx", "body");
        Long target = folder(null, "F").getId();
        tx(() -> service.rename(f.getId(), "b.docx", 1L));
        tx(() -> service.move(f.getId(), target, null, 1L));
        assertEquals("body", content(f.getId()));
        assertEquals(List.of("F"), names(root));
        assertEquals(List.of("b.docx"), names(root.resolve("F")));
    }

    @ParameterizedTest(name = "新名字={0}")
    @ValueSource(strings = {"report.docx", "other.docx"})
    @DisplayName("磁盘改名失败：报错，登记与文件都不变")
    void aFailedDiskRenameChangesNothing(String newName) throws Exception {
        ProjectFile f = file(null, "Report.docx", "body");
        whileLocked(root.resolve("Report.docx"), () -> assertThrows(IllegalArgumentException.class,
                () -> tx(() -> service.rename(f.getId(), newName, 1L))));
        assertUnchanged(f, "body");
    }

    @ParameterizedTest(name = "新名字={0}")
    @ValueSource(strings = {"report.docx", "other.docx"})
    @DisplayName("数据库保存失败：文件回到原来的名字")
    void aFailedSaveRestoresTheName(String newName) throws Exception {
        ProjectFile f = file(null, "Report.docx", "body");
        ProjectFileService failing = failingOnSave();
        assertThrows(IllegalStateException.class, () -> tx(() -> failing.rename(f.getId(), newName, 1L)));
        assertUnchanged(f, "body");
    }

    @ParameterizedTest(name = "新名字={0}")
    @ValueSource(strings = {"report.docx", "other.docx"})
    @DisplayName("事务回滚：文件回到原来的名字")
    void aRollbackRestoresTheName(String newName) throws Exception {
        ProjectFile f = file(null, "Report.docx", "body");
        rolledBack(() -> service.rename(f.getId(), newName, 1L));
        assertUnchanged(f, "body");
    }

    @ParameterizedTest(name = "本地文件夹项目={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("文件夹只改大小写：里面的文件都在，内容不变")
    void renamingAFolderByCaseKeepsItsFiles(boolean localFolder) throws Exception {
        useProject(localFolder);
        Long folder = folder(null, "Docs").getId();
        ProjectFile f = file(folder, "a.docx", "body");
        tx(() -> service.rename(folder, "docs", 1L));
        assertEquals("docs", files.findById(folder).orElseThrow().getName());
        assertEquals("body", content(f.getId()));
        // 托管项目的文件夹改名只改登记，磁盘目录不动
        assertEquals(List.of(localFolder ? "docs" : "Docs"), names(root));
    }

    @Test
    @DisplayName("文件夹磁盘改名失败、保存失败、事务回滚：目录与文件都在原处")
    void aFailedFolderRenameChangesNothing() throws Exception {
        useProject(true);
        ProjectFile folder = folder(null, "Docs");
        ProjectFile f = file(folder.getId(), "a.docx", "body");

        rolledBack(() -> service.rename(folder.getId(), "docs", 1L));
        assertFolderUnchanged(folder, f);

        ProjectFileRepository repo = mock(ProjectFileRepository.class, AdditionalAnswers.delegatesTo(files));
        doAnswer(call -> {
            ProjectFile saving = call.getArgument(0);
            if (!Boolean.TRUE.equals(saving.getIsFolder())) throw new IllegalStateException("database is down");
            return files.save(saving);
        }).when(repo).save(any());
        ProjectFileService failing = serviceWith(repo);
        assertThrows(IllegalStateException.class, () -> tx(() -> failing.rename(folder.getId(), "docs", 1L)));
        assertFolderUnchanged(folder, f);

        whileLocked(WINDOWS ? root.resolve("Docs/a.docx") : root.resolve("Docs"), () -> assertThrows(
                IllegalArgumentException.class, () -> tx(() -> service.rename(folder.getId(), "docs", 1L))));
        assertFolderUnchanged(folder, f);
    }

    private void assertFolderUnchanged(ProjectFile folder, ProjectFile inside) throws Exception {
        assertEquals("Docs", files.findById(folder.getId()).orElseThrow().getName());
        assertEquals(List.of("Docs"), names(root));
        assertUnchanged(inside, "body");
    }

    @Test
    @DisplayName("分大小写的盘：新名字的目录已经存在时失败，两个目录都不变")
    void onACaseSensitiveDiskAnExistingTargetFolderIsKept() throws Exception {
        assumeTrue(!ignoresCase, "needs a case-sensitive disk");
        useProject(true);
        ProjectFile folder = folder(null, "Docs");
        ProjectFile f = file(folder.getId(), "a.docx", "body");
        Files.createDirectories(root.resolve("docs"));
        Files.writeString(root.resolve("docs/b.docx"), "other");
        assertThrows(IllegalArgumentException.class, () -> tx(() -> service.rename(folder.getId(), "docs", 1L)));
        assertEquals(List.of("Docs", "docs"), names(root));
        assertEquals("body", content(f.getId()));
        assertEquals("other", Files.readString(root.resolve("docs/b.docx")));
    }

    // ---- 导入只差大小写的同名文件 ----

    private Path sourceFile(String name, String content) throws Exception {
        return Files.writeString(source.resolve(name), content);
    }

    @ParameterizedTest(name = "本地文件夹项目={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("导入只差大小写的文件：加序号另存，返回实际名字，原文件不变")
    void importingACaseVariantIsNumbered(boolean localFolder) throws Exception {
        useProject(localFolder);
        ProjectFile old = file(null, "Report.docx", "old");
        Path incoming = sourceFile("report.docx", "new");

        ProjectFile first = tx(() -> service.importLocalPath(project, null, incoming.toString(), 1L)).getRoot();
        assertEquals("report (1).docx", first.getName());
        assertEquals("new", content(first.getId()));
        assertEquals("old", content(old.getId()));

        ProjectFile second = tx(() -> service.importLocalPath(project, null, incoming.toString(), 1L)).getRoot();
        assertEquals("report (2).docx", second.getName());
        assertEquals(List.of("Report.docx", "report (1).docx", "report (2).docx"), names(root));
    }

    @Test
    @DisplayName("完全同名仍然报错，原文件不变")
    void importingTheSameNameIsStillRefused() throws Exception {
        ProjectFile old = file(null, "Report.docx", "old");
        Path incoming = sourceFile("Report.docx", "new");
        assertThrows(IllegalArgumentException.class, () -> tx(() -> service.importLocalPath(project, null, incoming.toString(), 1L)));
        assertUnchanged(old, "old");
    }

    private ProjectFile importFrom(Path incoming) {
        return tx(() -> service.importLocalPath(project, null, incoming.toString(), 1L)).getRoot();
    }

    private static final String COMPOSED = "r\u00e9sum\u00e9.docx";
    private static final String DECOMPOSED = "re\u0301sume\u0301.docx";

    @Test
    @DisplayName("导入名字只差 Unicode 写法的文件：磁盘认作同一个时加序号，原文件不变")
    void importingAnotherUnicodeSpellingIsNumbered() throws Exception {
        ProjectFile old = file(null, COMPOSED, "old");
        assumeTrue(Files.exists(root.resolve(DECOMPOSED)), "needs a disk that treats both spellings as one name");
        ProjectFile saved = importFrom(sourceFile(DECOMPOSED, "new"));
        assertTrue(saved.getName().endsWith(" (1).docx"), saved.getName());
        assertEquals("new", content(saved.getId()));
        assertEquals("old", content(old.getId()));
    }

    @Test
    @DisplayName("系统语言是土耳其语：只差大小写的导入照样加序号，原文件不变")
    void importingACaseVariantUnderTurkishLocaleIsNumbered() throws Exception {
        assumeTrue(ignoresCase, "needs a disk that ignores case");
        java.util.Locale before = java.util.Locale.getDefault();
        java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"));
        try {
            ProjectFile old = file(null, "INVOICE.docx", "old");
            assertEquals("invoice (1).docx", importFrom(sourceFile("invoice.docx", "new")).getName());
            assertEquals("old", content(old.getId()));
        } finally {
            java.util.Locale.setDefault(before);
        }
    }

    @Test
    @DisplayName("导入与回收站里的文件同名：加序号；还原后仍是原来的内容，导入回滚也不影响它")
    void importingTheNameOfABinnedFileIsNumbered() throws Exception {
        ProjectFile old = file(null, "Report.docx", "old");
        tx(() -> { service.delete(old.getId(), 1L); return null; });
        Path incoming = sourceFile("Report.docx", "new");
        rolledBack(() -> service.importLocalPath(project, null, incoming.toString(), 1L));
        assertEquals("old", content(old.getId()));
        assertEquals("Report (1).docx", importFrom(incoming).getName());
        tx(() -> { service.restore(old.getId(), 1L); return null; });
        assertEquals("old", content(old.getId()));
    }

    @Test
    @DisplayName("导入与磁盘上还没登记的文件同名：加序号，那份文件不变")
    void importingTheNameOfAnUnregisteredFileIsNumbered() throws Exception {
        useProject(true);
        Files.createDirectories(root);
        Files.writeString(root.resolve("Report.docx"), "old");
        assertEquals("Report (1).docx", importFrom(sourceFile("Report.docx", "new")).getName());
        assertEquals("old", Files.readString(root.resolve("Report.docx")));
    }

    @Test
    @DisplayName("托管项目的文件夹改名后，导入叫旧名字的文件夹：改名后文件夹里的文件不变")
    void importingAFolderUnderAFormerNameKeepsTheRenamedFoldersFiles() throws Exception {
        ProjectFile folder = folder(null, "A");
        ProjectFile old = file(folder.getId(), "x.docx", "old");
        tx(() -> service.rename(folder.getId(), "B", 1L));
        Path incoming = Files.createDirectories(source.resolve("A"));
        Files.writeString(incoming.resolve("x.docx"), "new");
        var result = tx(() -> service.importLocalPath(project, null, incoming.toString(), 1L));
        assertEquals("new", content(result.getImportedFiles().get(0).getId()));
        assertEquals("old", content(old.getId()));
    }

    @Test
    @DisplayName("导入只差大小写的文件夹：文件夹加序号，原文件夹里的文件不变")
    void importingAFolderCaseVariantIsNumbered() throws Exception {
        useProject(true);
        ProjectFile old = file(folder(null, "Docs").getId(), "a.docx", "old");
        Path incoming = Files.createDirectories(source.resolve("docs"));
        Files.writeString(incoming.resolve("a.docx"), "new");

        var result = tx(() -> service.importLocalPath(project, null, incoming.toString(), 1L));
        assertEquals("docs (1)", result.getRoot().getName());
        assertEquals("new", content(result.getImportedFiles().get(0).getId()));
        assertEquals("old", content(old.getId()));
    }

    @Test
    @DisplayName("导入写不进磁盘、数据库保存失败、事务回滚：不留新文件，原文件不变")
    void aFailedImportLeavesNothingBehind() throws Exception {
        ProjectFile old = file(null, "Report.docx", "old");
        Path incoming = sourceFile("report.docx", "new");

        rolledBack(() -> service.importLocalPath(project, null, incoming.toString(), 1L));
        assertUnchanged(old, "old");

        ProjectFileRepository repo = mock(ProjectFileRepository.class, AdditionalAnswers.delegatesTo(files));
        doAnswer(call -> {
            // 第一次保存建行；字节写完后的第二次保存失败
            if (call.<ProjectFile>getArgument(0).getId() != null) throw new IllegalStateException("database is down");
            return files.save(call.getArgument(0));
        }).when(repo).save(any());
        ProjectFileService failing = serviceWith(repo);
        assertThrows(IllegalStateException.class, () -> tx(() -> failing.importLocalPath(project, null, incoming.toString(), 1L)));
        assertUnchanged(old, "old");

        assumeTrue(!WINDOWS, "a Windows folder cannot be made read-only this way");
        whileLocked(root.resolve("Report.docx"), () -> assertThrows(IllegalArgumentException.class,
                () -> tx(() -> service.importLocalPath(project, null, incoming.toString(), 1L))));
        assertUnchanged(old, "old");
        assertEquals(1, files.count());
    }

    @Test
    @DisplayName("导入文件夹后事务回滚：不留文件，也不留空文件夹")
    void aRolledBackFolderImportLeavesNoFolder() throws Exception {
        useProject(true);
        file(null, "Report.docx", "old");
        Path incoming = Files.createDirectories(source.resolve("docs/inner")).getParent();
        Files.writeString(incoming.resolve("inner/a.docx"), "new");
        rolledBack(() -> service.importLocalPath(project, null, incoming.toString(), 1L));
        assertEquals(List.of("Report.docx"), names(root));
        assertEquals(1, files.count());
    }

    // ---- 彻底删除：还有别的登记指着的磁盘文件不删 ----

    @ParameterizedTest(name = "另一条在回收站={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("两条登记只差大小写：彻底删除一条，另一条的内容还在；最后一条删掉时才删文件")
    void purgingOneOfTwoRowsKeepsTheOthersFile(boolean otherInBin) throws Exception {
        Files.createDirectories(root);
        Files.writeString(root.resolve("Report.docx"), "body");
        if (!ignoresCase) Files.writeString(root.resolve("report.docx"), "body");
        ProjectFile a = row(null, "Report.docx", key("Report.docx"), false, true);
        ProjectFile b = row(null, "report.docx", key("report.docx"), false, otherInBin);

        // 分大小写的盘上它们是两个文件，各删各的
        List<Path> handedToTrash = service.diskPathsForPurge(a.getId());
        tx(() -> { service.permDelete(a.getId(), 1L); return null; });
        assertTrue(files.findById(a.getId()).isEmpty());
        assertEquals("body", content(b.getId()));
        assertEquals(ignoresCase ? List.of() : List.of(root.resolve("Report.docx")), handedToTrash);
        assertEquals(1, names(root).size());

        tx(() -> { service.permDelete(b.getId(), 1L); return null; });
        assertEquals(List.of(), names(root));
    }

    @Test
    @DisplayName("两条登记在同一个文件夹里一起彻底删除：磁盘文件照常删掉")
    void purgingBothRowsTogetherRemovesTheFile() throws Exception {
        Files.createDirectories(root.resolve("F"));
        Files.writeString(root.resolve("F/Report.docx"), "body");
        if (!ignoresCase) Files.writeString(root.resolve("F/report.docx"), "body");
        ProjectFile folder = row(null, "F", null, true, true);
        row(folder.getId(), "Report.docx", key("F/Report.docx"), false, true);
        row(folder.getId(), "report.docx", key("F/report.docx"), false, true);
        tx(() -> { service.permDelete(folder.getId(), 1L); return null; });
        assertFalse(Files.exists(root.resolve("F")));
        assertEquals(0, files.count());
    }

    @Test
    @DisplayName("回收站里的文件夹与活文件夹只差大小写：不把活文件夹的目录和文件交给废纸篓")
    void purgingAFolderKeepsTheDirectoryOthersUse() throws Exception {
        Files.createDirectories(root.resolve("Docs"));
        if (!ignoresCase) Files.createDirectories(root.resolve("docs"));
        Files.writeString(root.resolve("Docs/old.docx"), "old");
        Files.writeString(root.resolve("docs/live.docx"), "live");
        ProjectFile binned = row(null, "Docs", null, true, true);
        row(binned.getId(), "old.docx", key("Docs/old.docx"), false, true);
        ProjectFile live = row(null, "docs", null, true, false);
        ProjectFile kept = row(live.getId(), "live.docx", key("docs/live.docx"), false, false);

        assertEquals(List.of(root.resolve(ignoresCase ? "Docs/old.docx" : "Docs")), service.diskPathsForPurge(binned.getId()));
        tx(() -> { service.permDelete(binned.getId(), 1L); return null; });
        assertEquals("live", content(kept.getId()));
        assertFalse(Files.exists(root.resolve("Docs/old.docx")));
    }

    @Test
    @DisplayName("别的登记的文件放在这个目录里：不把整个目录交给废纸篓")
    void purgingAFolderKeepsFilesRegisteredElsewhere() throws Exception {
        Files.createDirectories(root.resolve("A"));
        Files.writeString(root.resolve("A/live.docx"), "live");
        ProjectFile binned = row(null, "A", null, true, true);
        ProjectFile renamed = row(null, "B", null, true, false);
        ProjectFile kept = row(renamed.getId(), "live.docx", key("A/live.docx"), false, false);
        assertEquals(List.of(), service.diskPathsForPurge(binned.getId()));
        tx(() -> { service.permDelete(binned.getId(), 1L); return null; });
        assertEquals("live", content(kept.getId()));
    }

    @ParameterizedTest(name = "{0} / {1}，系统语言 {2}")
    @org.junit.jupiter.params.provider.CsvSource({"INVOICE.docx,invoice.docx,tr-TR",
            "r\u00e9sum\u00e9.docx,re\u0301sume\u0301.docx,en-US", "\u0390.docx,\u03aa\u0301.docx,en-US"})
    @DisplayName("两条登记的写法不同但磁盘认作同一个文件：彻底删除一条，另一条的内容还在")
    void purgingOneSpellingKeepsTheOthersFile(String binnedName, String liveName, String language) throws Exception {
        java.util.Locale before = java.util.Locale.getDefault();
        java.util.Locale.setDefault(java.util.Locale.forLanguageTag(language));
        try {
            Files.createDirectories(root);
            Files.writeString(root.resolve(binnedName), "body");
            assumeTrue(Files.exists(root.resolve(liveName)), "needs a disk that treats both names as one");
            ProjectFile binned = row(null, binnedName, key(binnedName), false, true);
            ProjectFile live = row(null, liveName, key(liveName), false, false);
            List<Path> handedToTrash = service.diskPathsForPurge(binned.getId());
            tx(() -> { service.permDelete(binned.getId(), 1L); return null; });
            assertEquals("body", content(live.getId()));
            assertEquals(List.of(), handedToTrash);
        } finally {
            java.util.Locale.setDefault(before);
        }
    }

    @Test
    @DisplayName("每个字符与它的大写、小写、拆开和合并的写法都归到同一个")
    void everySpellingOfACharacterFoldsTheSame() {
        for (int c = 0; c <= Character.MAX_CODE_POINT; c++) {
            if (c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE) continue;
            String s = Character.toString(c);
            for (String cased : List.of(s, s.toUpperCase(java.util.Locale.ROOT), s.toLowerCase(java.util.Locale.ROOT))) {
                for (var form : List.of(java.text.Normalizer.Form.NFC, java.text.Normalizer.Form.NFD)) {
                    String spelling = java.text.Normalizer.normalize(cased, form);
                    if (!ProjectFileService.foldPath(s).equals(ProjectFileService.foldPath(spelling))) {
                        fail("U+" + Integer.toHexString(c));
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("名字只是前缀相同的文件夹互不影响：彻底删除 A 时照常交出 A 的目录")
    void purgingAFolderIgnoresSiblingsWithALongerName() throws Exception {
        ProjectFile a = folder(null, "A");
        file(a.getId(), "x.docx", "a");
        ProjectFile kept = file(folder(null, "A1").getId(), "x.docx", "a1");
        tx(() -> { service.delete(a.getId(), 1L); return null; });
        assertEquals(List.of(root.resolve("A")), service.diskPathsForPurge(a.getId()));
        tx(() -> { service.permDelete(a.getId(), 1L); return null; });
        assertFalse(Files.exists(root.resolve("A")));
        assertEquals("a1", content(kept.getId()));
    }

    // ---- 上传、移动、复制、解压、改成另一个文件的名字：不替换没删除的文件 ----

    private ProjectFile uploadRow(String name) {
        return tx(() -> service.createFile(project, null, name, "docx", 3L, null, "w-" + name, 1L));
    }

    private ProjectFile copyTo(Long target, Long id) {
        var request = new com.checkba.model.dto.ProjectFileBatchRequest();
        request.setFileIds(List.of(id));
        request.setTargetParentId(target);
        return tx(() -> service.batchCopy(project, request, 1L)).get(0);
    }

    private ProjectFile zip(String name, String... entries) throws Exception {
        var bytes = new java.io.ByteArrayOutputStream();
        try (var out = new java.util.zip.ZipOutputStream(bytes)) {
            for (int i = 0; i < entries.length; i += 2) {
                out.putNextEntry(new java.util.zip.ZipEntry(entries[i]));
                out.write(entries[i + 1].getBytes());
                out.closeEntry();
            }
        }
        return tx(() -> service.createFileWithContent(project, null, name, "zip", 1L, ConflictPolicy.FAIL, bytes.toByteArray(), null));
    }

    @Test
    @DisplayName("上传：与现有文件只差大小写时按同名拒绝")
    void uploadingACaseVariantIsRefused() throws Exception {
        assumeTrue(ignoresCase, "needs a disk that ignores case");
        ProjectFile old = file(null, "Report.docx", "old");
        assertThrows(IllegalArgumentException.class, () -> uploadRow("report.docx"));
        assertUnchanged(old, "old");
        assertEquals(1, files.count());
    }

    @Test
    @DisplayName("上传：名字只差 Unicode 写法、磁盘认作同一个时按同名拒绝")
    void uploadingAnotherUnicodeSpellingIsRefused() throws Exception {
        String composed = "r\u00e9sum\u00e9.docx", decomposed = "re\u0301sume\u0301.docx";
        ProjectFile old = file(null, composed, "old");
        assumeTrue(Files.exists(root.resolve(decomposed)), "needs a disk that treats both spellings as one name");
        assertThrows(IllegalArgumentException.class, () -> uploadRow(decomposed));
        assertEquals("old", content(old.getId()));
        assertEquals(1, files.count());
    }

    @Test
    @DisplayName("移动文件：目标处有只差大小写的文件时拒绝，两份都不变")
    void movingOntoACaseVariantIsRefused() throws Exception {
        assumeTrue(ignoresCase, "needs a disk that ignores case");
        ProjectFile old = file(null, "Report.docx", "old");
        ProjectFile moving = file(folder(null, "F").getId(), "report.docx", "new");
        assertThrows(IllegalArgumentException.class, () -> tx(() -> service.move(moving.getId(), null, null, 1L)));
        assertEquals("old", content(old.getId()));
        assertUnchanged(moving, "new");
    }

    @ParameterizedTest(name = "本地文件夹项目={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("移动文件夹：目标处有只差大小写的文件夹时拒绝，两边的文件都不变")
    void movingAFolderOntoACaseVariantIsRefused(boolean localFolder) throws Exception {
        assumeTrue(ignoresCase, "needs a disk that ignores case");
        useProject(localFolder);
        ProjectFile old = file(folder(null, "Docs").getId(), "a.docx", "old");
        ProjectFile moving = folder(folder(null, "F").getId(), "docs");
        ProjectFile inside = file(moving.getId(), "a.docx", "new");
        assertThrows(IllegalArgumentException.class, () -> tx(() -> service.move(moving.getId(), null, null, 1L)));
        assertEquals("old", content(old.getId()));
        assertUnchanged(inside, "new");
    }

    @Test
    @DisplayName("复制文件与文件夹：目标处有只差大小写的同名项时加序号，原来的不变")
    void copyingNextToACaseVariantIsNumbered() throws Exception {
        assumeTrue(ignoresCase, "needs a disk that ignores case");
        ProjectFile old = file(null, "Report.docx", "old");
        ProjectFile oldInside = file(folder(null, "Docs").getId(), "a.docx", "old");
        Long from = folder(null, "F").getId();
        ProjectFile source = file(from, "report.docx", "new");
        ProjectFile sourceFolder = folder(from, "docs");
        file(sourceFolder.getId(), "a.docx", "new");

        ProjectFile copy = copyTo(null, source.getId());
        assertEquals("report (1).docx", copy.getName());
        assertEquals("new", content(copy.getId()));
        assertEquals("docs (1)", copyTo(null, sourceFolder.getId()).getName());
        assertEquals("new", Files.readString(root.resolve("docs (1)/a.docx")));
        assertEquals("old", content(old.getId()));
        assertEquals("old", content(oldInside.getId()));
    }

    @Test
    @DisplayName("解压：文件夹与现有文件夹只差大小写时加序号；包里只差大小写的两份都保留")
    void extractingNextToACaseVariantIsNumbered() throws Exception {
        assumeTrue(ignoresCase, "needs a disk that ignores case");
        ProjectFile old = file(folder(null, "Docs").getId(), "a.docx", "old");
        ProjectFile pack = zip("p.zip", "docs/a.docx", "one", "docs/A.docx", "two");
        ProjectFile extracted = tx(() -> service.extractArchive(project, pack.getId(), 1L));
        assertEquals("docs (1)", extracted.getName());
        assertEquals("one", Files.readString(root.resolve("docs (1)/a.docx")));
        assertEquals("two", Files.readString(root.resolve("docs (1)/A (1).docx")));
        assertEquals("old", content(old.getId()));
    }

    @Test
    @DisplayName("改名成与另一份文件只差大小写：按同名拒绝，两份都不变")
    void renamingOntoACaseVariantIsRefused() throws Exception {
        assumeTrue(ignoresCase, "needs a disk that ignores case");
        ProjectFile old = file(null, "Report.docx", "old");
        ProjectFile other = file(null, "other.docx", "new");
        assertThrows(IllegalArgumentException.class, () -> tx(() -> service.rename(other.getId(), "report.docx", 1L)));
        assertEquals("old", content(old.getId()));
        assertEquals("other.docx", files.findById(other.getId()).orElseThrow().getName());
        assertEquals("new", content(other.getId()));
    }

    @Test
    @DisplayName("改名、移动到另一份文件的完全同名处：拒绝，两份都不变")
    void renamingOrMovingOntoTheSameNameIsRefused() throws Exception {
        ProjectFile old = file(null, "Report.docx", "old");
        ProjectFile other = file(null, "other.docx", "other");
        ProjectFile moving = file(folder(null, "F").getId(), "Report.docx", "moving");
        assertThrows(IllegalArgumentException.class, () -> tx(() -> service.rename(other.getId(), "Report.docx", 1L)));
        assertThrows(IllegalArgumentException.class, () -> tx(() -> service.move(moving.getId(), null, null, 1L)));
        for (Object[] kept : new Object[][] {{old, "old"}, {other, "other"}, {moving, "moving"}}) {
            ProjectFile before = (ProjectFile) kept[0], now = files.findById(before.getId()).orElseThrow();
            assertEquals(before.getName(), now.getName());
            assertEquals(before.getFilePath(), now.getFilePath());
            assertEquals(kept[1], content(before.getId()));
        }
        assertEquals(List.of("F", "Report.docx", "other.docx"), names(root));
    }

    @Test
    @DisplayName("分大小写的盘：只差大小写的两个名字是两份文件，上传、移动、改名各自独立；复制按导入的口径加编号")
    void onACaseSensitiveDiskBothNamesAreSeparateFiles() throws Exception {
        assumeTrue(!ignoresCase, "needs a case-sensitive disk");
        ProjectFile old = file(null, "Report.docx", "old");
        ProjectFile uploaded = uploadRow("report.docx");
        assertEquals(key("report.docx"), uploaded.getFilePath());
        Long from = folder(null, "F").getId();
        ProjectFile moving = file(from, "REPORT.docx", "moved");
        tx(() -> service.move(moving.getId(), null, null, 1L));
        // 复制的取名与导入、新建同一口径：只差大小写也算同名（项目会在不分大小写的系统之间同步），加编号
        assertEquals("rePORT (1).docx", copyTo(null, file(from, "rePORT.docx", "copied").getId()).getName());
        ProjectFile other = file(null, "other.docx", "renamed");
        tx(() -> service.rename(other.getId(), "reporT.docx", 1L));
        assertEquals("old", content(old.getId()));
        assertEquals("moved", content(moving.getId()));
        assertEquals("renamed", content(other.getId()));
        assertEquals("copied", Files.readString(root.resolve("rePORT (1).docx")));
    }

    @Test
    @DisplayName("两个文件夹先后用过同一个名字：在文件夹里拖动排序，两份文件都不变")
    void reorderingInsideAFolderKeepsTheFileHeldByAnotherFolder() throws Exception {
        Long a = folder(null, "A").getId(), c = folder(null, "C").getId();
        ProjectFile first = file(a, "x.docx", "first"), second = file(c, "x.docx", "second");
        tx(() -> service.rename(a, "B", 1L));
        tx(() -> service.rename(c, "A", 1L));
        tx(() -> service.move(second.getId(), c, 3, 1L));
        assertEquals(3, files.findById(second.getId()).orElseThrow().getSortOrder());
        assertEquals("first", content(first.getId()));
        assertEquals("second", content(second.getId()));
    }

    @Test
    @DisplayName("移动文件夹时撞名的文件留在原处，之后拖动它排序：两份文件都不变")
    void reorderingAFileThatStayedBehindKeepsBothFiles() throws Exception {
        Long target = folder(null, "T").getId(), a = folder(target, "A").getId();
        ProjectFile first = file(a, "x.docx", "first");
        tx(() -> service.rename(a, "B", 1L));
        Long moved = folder(null, "A").getId();
        ProjectFile second = file(moved, "x.docx", "second"), other = file(moved, "z.docx", "z");
        tx(() -> service.move(moved, target, 0, 1L));
        tx(() -> service.move(second.getId(), moved, 3, 1L));
        assertEquals("first", content(first.getId()));
        assertEquals("second", content(second.getId()));
        assertEquals("z", content(other.getId()));
    }

    // ---- 本地文件夹项目：在访达 / 资源管理器里只改大小写 ----

    @Test
    @DisplayName("在访达里只改大小写：对账后文件和文件夹都还在列表里，内容可读")
    void aCaseOnlyRenameOutsideTheAppKeepsTheEntries() throws Exception {
        assumeTrue(ignoresCase, "needs a disk that ignores case");
        useProject(true);
        file(null, "Report.docx", "body");
        file(folder(null, "Docs").getId(), "a.docx", "inner");
        LocalProjectService local = new LocalProjectService(projects,
                mock(com.checkba.repository.ProjectMemberRepository.class), files, service, mock(ProjectMemberService.class),
                resolver, mock(org.springframework.context.ApplicationEventPublisher.class),
                mock(com.checkba.service.telemetry.TelemetryService.class), transactions);
        for (String[] change : new String[][] {{"Report.docx", "report.docx"}, {"Docs", "docs"}}) {
            Files.move(root.resolve(change[0]), root.resolve("between"));
            Files.move(root.resolve("between"), root.resolve(change[1]));
        }
        for (int i = 0; i < 2; i++) local.reconcileProject(project);

        List<ProjectFile> live = files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(project);
        ProjectFile report = live.stream().filter(f -> f.getName().equals("report.docx")).findFirst().orElseThrow();
        assertEquals("body", content(report.getId()));
        ProjectFile docs = live.stream().filter(f -> f.getName().equals("docs")).findFirst().orElseThrow();
        ProjectFile inner = live.stream().filter(f -> docs.getId().equals(f.getParentId())).findFirst().orElseThrow();
        assertEquals("inner", content(inner.getId()));
    }

    @ParameterizedTest(name = "本地文件夹项目={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("两条登记共用一个文件：把其中一条放进回收站不动磁盘，另一条照常可读")
    void binningOneOfTwoRowsLeavesTheFile(boolean localFolder) throws Exception {
        assumeTrue(ignoresCase, "needs a disk that ignores case");
        useProject(localFolder);
        Files.createDirectories(root);
        Files.writeString(root.resolve("report.docx"), "body");
        ProjectFile ghost = row(null, "Report.docx", key("Report.docx"), false, false);
        ProjectFile kept = row(null, "report.docx", key("report.docx"), false, false);
        tx(() -> { service.delete(ghost.getId(), 1L); return null; });
        assertEquals("body", content(kept.getId()));
        assertEquals(List.of("report.docx"), names(root));
        assertFalse(files.findById(kept.getId()).orElseThrow().getIsDeleted());
    }

    // ---- AI 写文本文件、AI 计划清单 ----

    private String writeFile(Long parent, String name, String text) {
        var tools = new com.checkba.service.ai.tools.FileTools(service, files,
                mock(com.checkba.service.ai.EditorBridgeService.class), null, resolver, null, null, null, null);
        com.checkba.service.ai.context.ProjectContextHolder.setProjectId(String.valueOf(project));
        try {
            return tools.write_file(name, text, project, parent, null, null);
        } finally {
            com.checkba.service.ai.context.ProjectContextHolder.clear();
        }
    }

    @Test
    @DisplayName("write_file：与另一份文件只差大小写时另存带编号的一份，那份文件不变；根目录与子文件夹一样")
    void writingATextFileOntoACaseVariantIsNumbered() throws Exception {
        for (Long parent : new Long[] {null, folder(null, "F").getId()}) {
            ProjectFile old = file(parent, "Notes.md", "old");
            String out = writeFile(parent, "notes.md", "new");
            assertTrue(out.contains("\"file_name\":\"notes (1).md\""), out);
            assertEquals("old", content(old.getId()));
            assertEquals("new", content(com.checkba.service.ai.tools.GeneratedFileLocation.createdId(out)));
        }
        assertEquals(5, files.count());
    }

    @Test
    @DisplayName("write_file：完全同名也另存带编号的一份，两份都在")
    void writingATextFileUnderAnExistingNameKeepsBoth() throws Exception {
        ProjectFile old = file(null, "Notes.md", "old");
        String out = writeFile(null, "Notes.md", "new");
        assertFalse(out.startsWith("Error"), out);
        assertEquals("old", content(old.getId()));
        assertEquals("new", content(com.checkba.service.ai.tools.GeneratedFileLocation.createdId(out)));
        assertEquals(2, files.count());
    }

    @Test
    @DisplayName("AI 计划：与同一对话里的另一份只差大小写时不写，那份不变；完全同名照旧更新")
    void savingAPlanOntoACaseVariantIsRefused() throws Exception {
        ProjectFile plan = tx(() -> service.saveArtifactFile(project, "conv-1", "Plan", "first", 1L));
        assertEquals(plan.getId(), tx(() -> service.saveArtifactFile(project, "conv-1", "Plan", "second", 1L)).getId());
        assertEquals("second", content(plan.getId()));
        assumeTrue(ignoresCase, "needs a disk that ignores case");
        assertThrows(IllegalArgumentException.class, () -> tx(() -> service.saveArtifactFile(project, "conv-1", "plan", "third", 1L)));
        assertEquals("second", content(plan.getId()));
    }
}
