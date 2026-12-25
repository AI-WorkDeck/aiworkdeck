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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

/**
 * 本地文件夹项目：在访达 / 资源管理器里只改大小写后，对账沿用原来的登记，按 id 挂的标签与待办都保留。
 * 真库、真磁盘。测试自己探测所在的盘分不分大小写。
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:local-rename-case;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LocalProjectRenameCaseTest {

    @TempDir Path dir;
    @Autowired ProjectFileRepository files;
    @Autowired ProjectRepository projects;
    @Autowired PlatformTransactionManager transactions;
    @Autowired com.checkba.repository.FileTagRepository fileTags;
    @Autowired com.checkba.repository.ProjectTaskFileRepository taskFiles;

    private ProjectFileService service;
    private ProjectStorageResolver resolver;
    private Long project;
    private Path root;
    private boolean ignoresCase;

    @BeforeEach
    void setUp() throws Exception {
        LangText.reset();
        Files.writeString(dir.resolve("probe"), "");
        ignoresCase = Files.exists(dir.resolve("PROBE"));
        StorageProperties props = new StorageProperties();
        props.getLocal().setRootPath(dir.resolve("data").toString());
        props.getLocal().setTemplatePath(dir.resolve("none.docx").toString());
        resolver = new ProjectStorageResolver(props, projects);
        StorageServiceFactory storages = mock(StorageServiceFactory.class);
        when(storages.getStorageService()).thenReturn(new LocalFileStorageService(resolver));
        service = new ProjectFileService(files, mock(com.checkba.service.ai.ProjectRagService.class), storages,
                mock(com.checkba.version.WorkSessionService.class), mock(UserService.class),
                mock(com.checkba.service.quota.StageQuotaService.class),
                mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.evidence.EvidenceLinkService.class));
        service.setStorageResolverForTest(resolver);
        Project p = new Project();
        p.setName("案件");
        p.setProjectType("BLANK");
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(1L);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(p.getCreatedAt());
        p.setLocalRoot(dir.resolve("case-folder").toString());
        project = projects.saveAndFlush(p).getId();
        root = resolver.projectRoot(project);
    }

    @AfterEach
    void tearDown() {
        LangText.reset();
        fileTags.deleteAll();
        taskFiles.deleteAll();
        files.deleteAll();
        projects.deleteAll();
    }

    private ProjectFile file(Long parent, String name, String content) {
        return new TransactionTemplate(transactions).execute(status -> service.createFileWithContent(
                project, parent, name, "docx", 1L, ConflictPolicy.FAIL, content.getBytes(), null));
    }

    private ProjectFile folder(Long parent, String name) {
        return new TransactionTemplate(transactions).execute(status -> service.createFolder(project, parent, name, 1L));
    }

    private String key(String relative) {
        return "projects/" + project + "/" + relative;
    }

    private String content(Long id) throws Exception {
        return Files.readString(resolver.resolve(files.findById(id).orElseThrow().getFilePath()));
    }

    private LocalProjectService reconciler() {
        return new LocalProjectService(projects, mock(com.checkba.repository.ProjectMemberRepository.class), files, service,
                mock(ProjectMemberService.class), resolver, mock(org.springframework.context.ApplicationEventPublisher.class),
                mock(com.checkba.service.telemetry.TelemetryService.class), transactions);
    }

    /** 给一份文件挂一个标签和一条待办关联。 */
    private void attach(ProjectFile f) {
        var tag = new com.checkba.model.entity.FileTag();
        tag.setFileId(f.getId());
        tag.setTagId(5L);
        tag.setCreatedBy(1L);
        tag.setCreatedAt(LocalDateTime.now());
        fileTags.saveAndFlush(tag);
        var task = new com.checkba.model.entity.ProjectTaskFile();
        task.setTaskId(9L);
        task.setFileId(f.getId());
        taskFiles.saveAndFlush(task);
    }

    /** 像访达那样改名（两步），再对账两次；回对账后列表里的全部登记。 */
    private List<ProjectFile> renameOutsideAndReconcile(String from, String to) throws Exception {
        Files.move(root.resolve(from), root.resolve("between"));
        Files.move(root.resolve("between"), root.resolve(to));
        for (int i = 0; i < 2; i++) reconciler().reconcileProject(project);
        List<ProjectFile> live = files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(project);
        for (ProjectFile f : live) {
            System.out.println("[name-case] outside rename " + from + " -> " + to + ": row " + f.getId() + " " + f.getName()
                    + " tags=" + tagsOn(f) + " tasks=" + tasksOn(f));
        }
        return live;
    }

    private long tagsOn(ProjectFile f) {
        return fileTags.findAll().stream().filter(t -> f.getId().equals(t.getFileId())).count();
    }

    private long tasksOn(ProjectFile f) {
        return taskFiles.findAll().stream().filter(t -> f.getId().equals(t.getFileId())).count();
    }

    @Test
    @DisplayName("在访达里只改文件的大小写：仍是一条登记，标签与待办都还在，内容可读")
    void aCaseOnlyFileRenameOutsideTheAppKeepsTheRow() throws Exception {
        assumeTrue(ignoresCase, "needs a disk that ignores case");
        ProjectFile report = file(null, "Report.docx", "body");
        attach(report);
        List<ProjectFile> live = renameOutsideAndReconcile("Report.docx", "report.docx");
        assertEquals(List.of("report.docx"), live.stream().map(ProjectFile::getName).toList());
        assertEquals(report.getId(), live.get(0).getId());
        assertEquals(1, tagsOn(live.get(0)));
        assertEquals(1, tasksOn(live.get(0)));
        assertEquals("body", content(report.getId()));
    }

    @Test
    @DisplayName("在访达里只改文件夹的大小写：文件夹与里面的文件仍是原来的登记，标签与待办都还在")
    void aCaseOnlyFolderRenameOutsideTheAppKeepsTheRows() throws Exception {
        assumeTrue(ignoresCase, "needs a disk that ignores case");
        ProjectFile docs = folder(null, "Docs");
        ProjectFile inner = file(docs.getId(), "a.docx", "inner");
        attach(inner);
        List<ProjectFile> live = renameOutsideAndReconcile("Docs", "docs");
        assertEquals(java.util.Map.of(docs.getId(), "docs", inner.getId(), "a.docx"),
                live.stream().collect(java.util.stream.Collectors.toMap(ProjectFile::getId, ProjectFile::getName)));
        assertEquals(1, tagsOn(inner));
        assertEquals(1, tasksOn(inner));
        assertEquals("inner", content(inner.getId()));
        assertEquals(key("docs/a.docx"), files.findById(inner.getId()).orElseThrow().getFilePath());
    }

    @Test
    @DisplayName("分大小写的盘：访达里只差大小写的两个文件、两个文件夹各有各的登记")
    void onACaseSensitiveDiskTwoEntriesStayTwoRows() throws Exception {
        assumeTrue(!ignoresCase, "needs a case-sensitive disk");
        ProjectFile old = file(null, "Report.docx", "old");
        ProjectFile docs = folder(null, "Docs");
        Files.writeString(root.resolve("report.docx"), "new");
        Files.createDirectories(root.resolve("docs"));
        for (int i = 0; i < 2; i++) reconciler().reconcileProject(project);
        assertEquals(List.of("Docs", "Report.docx", "docs", "report.docx"),
                files.findByProjectId(project).stream().map(ProjectFile::getName).sorted().toList());
        assertEquals("Report.docx", files.findById(old.getId()).orElseThrow().getName());
        assertEquals("Docs", files.findById(docs.getId()).orElseThrow().getName());
    }

    @Test
    @DisplayName("老的重复登记：把旧名字那条放进回收站后再对账，另一条照常在、内容可读")
    void binningTheOldRowOfAPairKeepsTheOther() throws Exception {
        assumeTrue(ignoresCase, "needs a disk that ignores case");
        ProjectFile kept = file(null, "report.docx", "body");
        ProjectFile ghost = new ProjectFile();
        ghost.setProjectId(project);
        ghost.setName("Report.docx");
        ghost.setIsFolder(false);
        ghost.setIsDeleted(false);
        ghost.setFilePath(key("Report.docx"));
        ghost.setSortOrder(0);
        ghost.setUserId(1L);
        ghost.setCreatedAt(LocalDateTime.now());
        ghost.setUpdatedAt(ghost.getCreatedAt());
        Long ghostId = files.saveAndFlush(ghost).getId();
        service.delete(ghostId, 1L);
        reconciler().reconcileProject(project);
        assertEquals("body", content(kept.getId()));
        assertFalse(files.findById(kept.getId()).orElseThrow().getIsDeleted());
    }
}
