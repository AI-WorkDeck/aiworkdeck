// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.dto.ProjectFileBatchRequest;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.storage.LocalFileStorageService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageProperties;
import com.checkba.storage.StorageServiceFactory;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 目标名字被回收站里的文件，或磁盘上有、项目里没登记的文件占着时：复制、解压自动加编号；移动、改名报同名，什么都不写。
 * 两种情况下旧文件的内容都不变，回收站里的照样能直接还原。真实磁盘存储、真实查询；每种情形各跑两种项目：
 * 绑定本机文件夹的，和内容在应用数据目录里的。
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:occupied-place;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class ProjectFileOccupiedPlaceTest {

    enum Kind { LOCAL_FOLDER, MANAGED }
    enum Old { A_TRASHED, B_UNREGISTERED }

    private static final long P = 1L;
    private static final long USER = 1L;
    private static final String OLD = "OLD-旧内容";
    private static final String NEW = "NEW-新内容";
    private static final String NAME = "合同.txt";
    private static final String FOLDER = "材料";

    @TempDir Path temp;
    @Autowired ProjectFileRepository files;
    @Autowired EntityManager em;
    private ProjectFileService service;
    private Path projectDir;

    @AfterEach
    void tearDown() { LangText.reset(); }

    private void setUp(Kind kind) throws Exception {
        LangText.reset();
        Project project = new Project();
        project.setId(P);
        projectDir = kind == Kind.LOCAL_FOLDER ? temp.resolve("matter") : temp.resolve("storage/projects/" + P);
        if (kind == Kind.LOCAL_FOLDER) project.setLocalRoot(projectDir.toString());
        Files.createDirectories(projectDir);
        ProjectRepository projects = mock(ProjectRepository.class);
        when(projects.findById(P)).thenReturn(Optional.of(project));
        StorageProperties properties = new StorageProperties();
        properties.getLocal().setRootPath(temp.resolve("storage").toString());
        properties.getLocal().setTemplatePath(temp.resolve("missing.docx").toString());
        ProjectStorageResolver resolver = new ProjectStorageResolver(properties, projects);
        StorageServiceFactory factory = mock(StorageServiceFactory.class);
        when(factory.getStorageService()).thenReturn(new LocalFileStorageService(resolver));
        service = new ProjectFileService(files, mock(com.checkba.service.ai.ProjectRagService.class),
                factory, mock(com.checkba.version.WorkSessionService.class), mock(UserService.class),
                mock(com.checkba.service.quota.StageQuotaService.class),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.evidence.EvidenceLinkService.class));
        service.setStorageResolverForTest(resolver);
    }

    private static final String EACH = "{0}, {1}";

    // ---- 复制、解压：加编号，旧文件不动 ----

    @ParameterizedTest(name = EACH) @CsvSource({"LOCAL_FOLDER,A_TRASHED", "MANAGED,A_TRASHED", "LOCAL_FOLDER,B_UNREGISTERED", "MANAGED,B_UNREGISTERED"})
    @DisplayName("新建并自动改名：加编号，旧文件不动")
    void creatingWithRenameIsNumbered(Kind kind, Old old) throws Exception {
        setUp(kind);
        Long[] oldIds = occupyFile(old);
        numbered(NAME, oldIds, "合同 (1).txt", "合同 (1).txt", () -> service.createFileWithContent(P, null, NAME, "txt", USER,
                ProjectFileService.ConflictPolicy.RENAME, NEW.getBytes(StandardCharsets.UTF_8), null));
    }

    /** 根目录的 合同.txt 是旧的；把 来源/合同.txt 复制到根目录。 */
    @ParameterizedTest(name = EACH) @CsvSource({"LOCAL_FOLDER,A_TRASHED", "MANAGED,A_TRASHED", "LOCAL_FOLDER,B_UNREGISTERED", "MANAGED,B_UNREGISTERED"})
    @DisplayName("复制文件：加编号，旧文件不动")
    void copyingAFileIsNumbered(Kind kind, Old old) throws Exception {
        setUp(kind);
        Long[] oldIds = occupyFile(old);
        Long src = file(folder(null, "来源"), NAME, NEW);
        numbered(NAME, oldIds, "合同 (1).txt", "合同 (1).txt", () -> service.batchCopy(P, batch(src), USER).get(0));
    }

    /** 根目录的 材料/合同.txt 是旧的；把 来源/材料（内有 合同.txt）复制到根目录。 */
    @ParameterizedTest(name = EACH) @CsvSource({"LOCAL_FOLDER,A_TRASHED", "MANAGED,A_TRASHED", "LOCAL_FOLDER,B_UNREGISTERED", "MANAGED,B_UNREGISTERED"})
    @DisplayName("复制文件夹：加编号，旧文件夹里的文件不动")
    void copyingAFolderIsNumbered(Kind kind, Old old) throws Exception {
        setUp(kind);
        Long[] oldIds = occupyFolder(old);
        Long src = folder(folder(null, "来源"), FOLDER);
        file(src, NAME, NEW);
        numbered(FOLDER + "/" + NAME, oldIds, "材料 (1)", "材料 (1)/合同.txt", () -> service.batchCopy(P, batch(src), USER).get(0));
    }

    /** 根目录的 材料/合同.txt 是旧的；解压根目录的 材料.zip（内有顶层条目 合同.txt）。 */
    @ParameterizedTest(name = EACH) @CsvSource({"LOCAL_FOLDER,A_TRASHED", "MANAGED,A_TRASHED", "LOCAL_FOLDER,B_UNREGISTERED", "MANAGED,B_UNREGISTERED"})
    @DisplayName("解压：文件夹加编号，旧文件夹里的文件不动")
    void extractingIsNumbered(Kind kind, Old old) throws Exception {
        setUp(kind);
        Long[] oldIds = occupyFolder(old);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry(NAME));
            zip.write(NEW.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        Long zipId = service.createFileWithContent(P, null, FOLDER + ".zip", "zip", USER,
                ProjectFileService.ConflictPolicy.FAIL, out.toByteArray(), null).getId();
        numbered(FOLDER + "/" + NAME, oldIds, "材料 (1)", "材料 (1)/合同.txt", () -> service.extractArchive(P, zipId, USER));
    }

    // ---- 移动、改名：报同名，什么都不写 ----

    /** 根目录的 合同.txt 是旧的；把 来源/合同.txt 移到根目录。 */
    @ParameterizedTest(name = EACH) @CsvSource({"LOCAL_FOLDER,A_TRASHED", "MANAGED,A_TRASHED", "LOCAL_FOLDER,B_UNREGISTERED", "MANAGED,B_UNREGISTERED"})
    @DisplayName("移动文件：报同名，两份文件都不动")
    void movingAFileIsRefused(Kind kind, Old old) throws Exception {
        setUp(kind);
        Long[] oldIds = occupyFile(old);
        Long src = file(folder(null, "来源"), NAME, NEW);
        refused(NAME, oldIds, src, src, () -> service.move(src, null, null, USER));
    }

    /** 根目录的 合同.txt 是旧的；把根目录的 草稿.txt 改名为 合同.txt。 */
    @ParameterizedTest(name = EACH) @CsvSource({"LOCAL_FOLDER,A_TRASHED", "MANAGED,A_TRASHED", "LOCAL_FOLDER,B_UNREGISTERED", "MANAGED,B_UNREGISTERED"})
    @DisplayName("改名文件：报同名，两份文件都不动")
    void renamingAFileIsRefused(Kind kind, Old old) throws Exception {
        setUp(kind);
        Long[] oldIds = occupyFile(old);
        Long src = file(null, "草稿.txt", NEW);
        refused(NAME, oldIds, src, src, () -> service.rename(src, NAME, USER));
    }

    /** 根目录的 材料/合同.txt 是旧的；把 来源/材料（内有 合同.txt）移到根目录。 */
    @ParameterizedTest(name = EACH) @CsvSource({"LOCAL_FOLDER,A_TRASHED", "MANAGED,A_TRASHED", "LOCAL_FOLDER,B_UNREGISTERED", "MANAGED,B_UNREGISTERED"})
    @DisplayName("移动文件夹：报同名，两边的文件都不动")
    void movingAFolderIsRefused(Kind kind, Old old) throws Exception {
        setUp(kind);
        Long[] oldIds = occupyFolder(old);
        Long src = folder(folder(null, "来源"), FOLDER);
        Long inside = file(src, NAME, NEW);
        refused(FOLDER + "/" + NAME, oldIds, src, inside, () -> service.move(src, null, null, USER));
    }

    /** 根目录的 材料/合同.txt 是旧的；把根目录的 草稿夹（内有 合同.txt）改名为 材料。 */
    @ParameterizedTest(name = EACH) @CsvSource({"LOCAL_FOLDER,A_TRASHED", "MANAGED,A_TRASHED", "LOCAL_FOLDER,B_UNREGISTERED", "MANAGED,B_UNREGISTERED"})
    @DisplayName("改名文件夹：报同名，两边的文件都不动")
    void renamingAFolderIsRefused(Kind kind, Old old) throws Exception {
        setUp(kind);
        Long[] oldIds = occupyFolder(old);
        Long src = folder(null, "草稿夹");
        Long inside = file(src, NAME, NEW);
        refused(FOLDER + "/" + NAME, oldIds, src, inside, () -> service.rename(src, FOLDER, USER));
    }

    @Test
    @DisplayName("文件夹改过名后在里面拖动排序：新位置上没登记的文件不动，排序的文件也不动")
    void reorderingInARenamedFolderKeepsAnUnregisteredFile() throws Exception {
        setUp(Kind.MANAGED);
        Long dir = folder(null, "旧名"), src = file(dir, NAME, NEW);
        service.rename(dir, FOLDER, USER);
        Path stray = Files.createDirectories(projectDir.resolve(FOLDER)).resolve(NAME);
        Files.writeString(stray, OLD);
        service.move(src, dir, 3, USER);
        service.move(dir, null, 5, USER);
        sync();
        assertEquals(3, row(src).getSortOrder());
        assertEquals(OLD, Files.readString(stray));
        assertEquals(NEW, content(src));
    }

    // ---- 自己占着的位置不算 ----

    @ParameterizedTest @EnumSource(Kind.class)
    @DisplayName("改成原名、移到原位置：照常成功")
    void keepingTheSameNameOrPlaceIsAllowed(Kind kind) throws Exception {
        setUp(kind);
        Long dir = folder(null, FOLDER), src = file(dir, NAME, NEW);
        service.rename(src, NAME, USER);
        service.move(src, dir, 2, USER);
        service.rename(dir, FOLDER, USER);
        service.move(dir, null, 2, USER);
        sync();
        assertEquals("projects/1/材料/合同.txt", row(src).getFilePath());
        assertEquals(NEW, content(src));
    }

    @ParameterizedTest @EnumSource(Kind.class)
    @DisplayName("文件夹移走再移回、改名再改回：照常成功")
    void returningAFolderToItsOldPlaceIsAllowed(Kind kind) throws Exception {
        setUp(kind);
        Long dir = folder(null, FOLDER), src = file(dir, NAME, NEW), other = folder(null, "别处");
        service.move(dir, other, null, USER);
        service.move(dir, null, null, USER);
        service.rename(dir, "改过的名字", USER);
        service.rename(dir, FOLDER, USER);
        sync();
        assertEquals(FOLDER, row(dir).getName());
        assertEquals("projects/1/材料/合同.txt", row(src).getFilePath());
        assertEquals(NEW, content(src));
    }

    // ---- 搭场景 ----

    /** 返回 {要还原的行, 装着旧内容的文件行}；未登记时为 null。 */
    private Long[] occupyFile(Old old) throws Exception {
        if (old == Old.B_UNREGISTERED) {
            Files.writeString(projectDir.resolve(NAME), OLD);
            return null;
        }
        Long id = file(null, NAME, OLD);
        service.delete(id, USER);
        return new Long[]{id, id};
    }

    private Long[] occupyFolder(Old old) throws Exception {
        if (old == Old.B_UNREGISTERED) {
            Files.createDirectories(projectDir.resolve(FOLDER));
            Files.writeString(projectDir.resolve(FOLDER).resolve(NAME), OLD);
            return null;
        }
        Long dir = folder(null, FOLDER);
        Long id = file(dir, NAME, OLD);
        service.delete(dir, USER);
        return new Long[]{dir, id};
    }

    private Long folder(Long parent, String name) { return service.createFolder(P, parent, name, USER).getId(); }

    private Long file(Long parent, String name, String content) {
        return service.createFileWithContent(P, parent, name, "txt", USER, ProjectFileService.ConflictPolicy.FAIL,
                content.getBytes(StandardCharsets.UTF_8), null).getId();
    }

    private ProjectFileBatchRequest batch(Long id) {
        ProjectFileBatchRequest request = new ProjectFileBatchRequest();
        request.setFileIds(List.of(id));
        request.setTargetParentId(null);
        return request;
    }

    // ---- 执行与断言 ----

    private interface Op { ProjectFile run() throws Exception; }

    private void numbered(String oldRelative, Long[] oldIds, String newName, String newRelative, Op op) throws Exception {
        sync();
        assertEquals(OLD, read(oldRelative), "动作之前旧内容在原路径上");
        String created = op.run().getName();
        sync();
        assertAll(
                () -> assertEquals(OLD, read(oldRelative), "旧文件原路径上的内容"),
                () -> assertEquals(newName, created),
                () -> assertEquals(NEW, read(newRelative), "新文件的内容"),
                () -> assertRestores(oldIds));
    }

    /** src 是被移动或改名的那一项，file 是装着新内容的文件（移动文件时两者相同）。 */
    private void refused(String oldRelative, Long[] oldIds, Long src, Long file, Op op) throws Exception {
        sync();
        assertEquals(OLD, read(oldRelative), "动作之前旧内容在原路径上");
        ProjectFile before = row(src);
        String filePath = row(file).getFilePath();
        sync();
        Exception error = null;
        try { op.run(); } catch (Exception e) { error = e; }
        Exception thrown = error;
        sync();
        assertAll(
                () -> assertEquals(OLD, read(oldRelative), "旧文件原路径上的内容"),
                () -> assertEquals(IllegalArgumentException.class, thrown == null ? null : thrown.getClass()),
                () -> assertTrue(thrown != null && thrown.getMessage().contains("已存在同名文件/文件夹"), "报错：" + thrown),
                () -> assertEquals(before.getName(), row(src).getName()),
                () -> assertTrue(Objects.equals(before.getParentId(), row(src).getParentId()), "所在文件夹不变"),
                () -> assertEquals(filePath, row(file).getFilePath()),
                () -> assertEquals(NEW, content(file), "被移动或改名的文件的内容"),
                () -> assertRestores(oldIds));
    }

    /** 回收站里的旧文件能直接还原，磁盘上有它，内容是旧的。 */
    private void assertRestores(Long[] oldIds) throws Exception {
        if (oldIds == null) return;
        service.restore(oldIds[0], USER);
        sync();
        assertEquals(false, row(oldIds[1]).getIsDeleted());
        assertEquals(OLD, content(oldIds[1]), "从回收站还原出来的内容");
    }

    private ProjectFile row(Long id) { return files.findById(id).orElseThrow(); }

    private String content(Long id) throws Exception {
        return read(row(id).getFilePath().substring(("projects/" + P + "/").length()));
    }

    private String read(String relative) throws Exception {
        Path path = projectDir.resolve(relative);
        return Files.exists(path) ? Files.readString(path) : "磁盘上没有文件";
    }

    private void sync() { em.flush(); em.clear(); }
}
