// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.controller.AuthController;
import com.checkba.controller.SensitiveController;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.User;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.UserRepository;
import com.checkba.storage.LocalFileStorageService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageProperties;
import com.checkba.storage.StorageServiceFactory;
import com.checkba.version.ProjectRepoService;
import com.checkba.version.ProjectTreeManifestService;
import com.checkba.version.TreeManifest;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** dev-board#2801: the mark lives on the row, follows every derived file and survives going back to an older version. */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:ai-blocked;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop"
})
class AiBlockedPersistenceJpaTest {
    @Autowired ProjectFileRepository files;
    @Autowired ProjectRepository projects;
    @Autowired com.checkba.repository.RememberedAiMarkRepository remembered;
    @Autowired EntityManager em;
    @TempDir Path directory;

    private Long project;
    private LocalFileStorageService storage;
    private ProjectFileService service;
    private SensitiveController redaction;

    private ProjectFileAccessService before;

    @BeforeEach void setup() {
        before = ProjectFileAccessService.decideSources(null); // the one a kept test context left asks another database
        Project p = new Project();
        p.setName("Synthetic"); p.setProjectType("OTHER"); p.setListedCompanyName(""); p.setTargetCompanyName(""); p.setUserId(9L);
        project = projects.saveAndFlush(p).getId();
        StorageProperties properties = new StorageProperties();
        properties.getLocal().setRootPath(directory.resolve("managed").toString());
        properties.getLocal().setTemplatePath(directory.resolve("missing-template.docx").toString());
        ProjectStorageResolver resolver = new ProjectStorageResolver(properties, projects);
        ReflectionTestUtils.setField(resolver, "projectFileRepository", files);
        storage = new LocalFileStorageService(resolver);
        StorageServiceFactory factory = mock(StorageServiceFactory.class);
        when(factory.getStorageService()).thenReturn(storage);
        service = new ProjectFileService(files, mock(com.checkba.service.ai.ProjectRagService.class), factory,
                mock(com.checkba.version.WorkSessionService.class), mock(UserService.class),
                mock(com.checkba.service.telemetry.TelemetryService.class), mock(com.checkba.service.evidence.EvidenceLinkService.class));
        service.setRememberedAiMarks(remembered);
        ProjectMemberService members = mock(ProjectMemberService.class);
        when(members.hasReadPermission(project, 9L)).thenReturn(true);
        when(members.hasWritePermission(project, 9L)).thenReturn(true);
        UserRepository users = mock(UserRepository.class);
        User owner = new User(); owner.setRole("LAWYER");
        when(users.findById(9L)).thenReturn(Optional.of(owner));
        redaction = new SensitiveController(new SensitiveService(), factory, service, members, new ProjectFileAccessService(members, users, files));
    }

    @AfterEach void restore() { ProjectFileAccessService.decideSources(before); }

    private ProjectFile stored(Long parent, String name, byte[] content) {
        ProjectFile f = new ProjectFile();
        f.setProjectId(project); f.setParentId(parent); f.setUserId(9L); f.setIsFolder(false); f.setSortOrder(0);
        f.setName(name); f.setFileType(name.substring(name.lastIndexOf('.') + 1));
        f.setFilePath("projects/" + project + "/" + (parent == null ? "" : "folder/") + name);
        storage.save(f.getFilePath(), new ByteArrayInputStream(content));
        return files.saveAndFlush(f);
    }

    private ProjectFile blocked(Long parent, String name, byte[] content) {
        ProjectFile f = stored(parent, name, content);
        f.setAiBlocked(true);
        ProjectFileAccessService.storeAiBlock(f, files);
        return f;
    }

    private ProjectFile reload(Long id) { em.flush(); em.clear(); return files.findById(id).orElseThrow(); }

    private static byte[] text(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    /** dev-board#484 */
    @Test void transcriptSourcesSurviveSavesAndReachCopiesAndArchives() {
        ProjectFile stale = stored(null, "transcript.txt", text("names"));
        em.detach(stale);
        files.updateTranscriptSources(stale.getId(), "a1", "7");
        stale.setSortOrder(3); files.saveAndFlush(stale); // read before the sources were recorded
        assertEquals("a1", reload(stale.getId()).getTranscriptSources());
        assertEquals(1, files.findMadeFromTranscripts(project).size());
        Long zip = service.compressToZip(project, List.of(stale.getId()), 9L).getId();
        assertEquals("a1", reload(zip).getTranscriptSources()); assertNull(reload(zip).getAiBlocked());
        service.rename(stale.getId(), "renamed.txt", 9L);
        assertEquals("a1", reload(stale.getId()).getTranscriptSources());
    }

    @Test void theMarkSurvivesReloadRenameMoveAndTheRecycleBin() {
        Long folder = service.createFolder(project, null, "folder", 9L).getId();
        Long id = blocked(null, "a.txt", text("secret")).getId();
        service.rename(id, "b.txt", 9L);
        assertFalse(ProjectFileAccessService.canAiRead(reload(id)));
        service.move(id, folder, 0, 9L);
        assertFalse(ProjectFileAccessService.canAiRead(reload(id)));
        service.delete(id, 9L);
        assertFalse(ProjectFileAccessService.canAiRead(reload(id)));
        assertEquals(1, files.findAiBlockedCandidates(project).size());
    }

    @Test void copiesTakeTheMarkEvenInsideAFolder() {
        Long folder = service.createFolder(project, null, "folder", 9L).getId();
        blocked(folder, "a.txt", text("secret"));
        stored(folder, "plain.txt", text("plain"));
        var request = new com.checkba.model.dto.ProjectFileBatchRequest();
        request.setFileIds(List.of(folder));
        service.batchCopy(project, request, 9L);
        em.flush(); em.clear();
        List<ProjectFile> copies = files.findByProjectId(project).stream()
                .filter(f -> !Boolean.TRUE.equals(f.getIsFolder()) && !folder.equals(f.getParentId())).toList();
        assertEquals(2, copies.size());
        for (ProjectFile copy : copies) assertEquals(copy.getName().contains("plain"), ProjectFileAccessService.canAiRead(copy), copy.getName());
    }

    @Test void anArchiveWithOneBlockedFileIsBlockedAndSoIsEverythingTakenOutOfIt() throws Exception {
        Long secret = blocked(null, "a.txt", text("secret")).getId(), plain = stored(null, "plain.txt", text("plain")).getId();
        Long zip = service.compressToZip(project, List.of(plain, secret), 9L).getId();
        assertFalse(ProjectFileAccessService.canAiRead(reload(zip)));
        Long root = service.extractArchive(project, zip, 9L).getId();
        em.flush(); em.clear();
        List<ProjectFile> extracted = files.findByProjectIdAndParentId(project, root);
        assertEquals(2, extracted.size());
        extracted.forEach(f -> assertFalse(ProjectFileAccessService.canAiRead(f), f.getName()));
        Long open = service.compressToZip(project, List.of(plain), 9L).getId();
        assertTrue(ProjectFileAccessService.canAiRead(reload(open)));
    }

    private static byte[] docx(String content) throws Exception {
        try (var doc = new org.apache.poi.xwpf.usermodel.XWPFDocument(); var out = new ByteArrayOutputStream()) {
            doc.createParagraph().createRun().setText(content); doc.write(out); return out.toByteArray();
        }
    }

    private static byte[] xlsx(String content) throws Exception {
        try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            book.createSheet("s").createRow(0).createCell(0).setCellValue(content); book.write(out); return out.toByteArray();
        }
    }

    @Test void restoredFilesAndRecoveryMaterialAreBlockedWhileTheRedactedCopyIsNot() throws Exception {
        for (Map.Entry<String, byte[]> source : Map.of("w.docx", docx("电话13800001111"), "x.xlsx", xlsx("电话13800001111"),
                "t.txt", text("电话13800001111")).entrySet()) {
            Long original = stored(null, source.getKey(), source.getValue()).getId();
            try (var auth = mockStatic(AuthController.class)) {
                auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(9L);
                var made = redaction.desensitizeFile(new SensitiveController.Request(original, List.of("PHONE"), "TOKEN", null, null, "1", null), "s");
                assertEquals(200, made.getStatusCode().value(), source.getKey() + made.getBody());
                Long copy = ((ProjectFile) ((Map<?, ?>) made.getBody()).get("file")).getId();
                assertTrue(ProjectFileAccessService.canAiRead(reload(copy)), source.getKey());
                Long kit = files.findById(copy).orElseThrow().getSensitiveRecoveryFileId();
                ProjectFile material = files.findById(kit).orElseThrow();
                material.setName("renamed.txt"); material.setFilePath("projects/" + project + "/renamed.txt");
                assertFalse(ProjectFileAccessService.canAiRead(material), "a renamed kit stays blocked");
                em.clear();
                var back = redaction.restore(new SensitiveController.Request(copy, null, null, null, null, "1", null), "s");
                assertEquals(200, back.getStatusCode().value(), source.getKey() + back.getBody());
                Long restored = ((ProjectFile) ((Map<?, ?>) back.getBody()).get("file")).getId();
                assertFalse(ProjectFileAccessService.canAiRead(reload(restored)), source.getKey());
                assertTrue(ProjectFileAccessService.canAiRead(files.findById(original).orElseThrow()), "the original changes only when the user says so");
            }
        }
    }

    @Test void goingBackToAnOlderTreeNeitherDropsTheMarkNorUndoesTheLawyersSwitch() {
        ProjectRepoService repo = mock(ProjectRepoService.class);
        when(repo.workTree(project)).thenReturn(directory);
        UserRepository users = mock(UserRepository.class);
        ObjectMapper json = new ObjectMapper();
        ProjectTreeManifestService trees = new ProjectTreeManifestService(files, repo, json, users, projects);
        Long id = stored(null, "a.txt", text("secret")).getId();
        TreeManifest before = trees.capture(project);
        assertFalse(json.valueToTree(before).toString().contains("aiBlocked"), "an unmarked project keeps its old manifest");
        ProjectFile f = files.findById(id).orElseThrow(); f.setAiBlocked(true); ProjectFileAccessService.storeAiBlock(f, files);
        TreeManifest marked = trees.capture(project);

        trees.applyToDatabase(project, before);
        assertFalse(ProjectFileAccessService.canAiRead(reload(id)));

        f = files.findById(id).orElseThrow(); f.setAiBlocked(false); ProjectFileAccessService.storeAiBlock(f, files);
        trees.applyToDatabase(project, marked);
        assertTrue(ProjectFileAccessService.canAiRead(reload(id)));

        files.deleteById(id); em.flush(); em.clear();
        trees.applyToDatabase(project, marked);
        em.flush(); em.clear();
        ProjectFile revived = files.findByProjectId(project).stream().filter(x -> "a.txt".equals(x.getName())).findFirst().orElseThrow();
        assertFalse(ProjectFileAccessService.canAiRead(revived), "a row rebuilt from the tree keeps the mark");
    }

    private final ProjectRepoService repo = mock(ProjectRepoService.class);

    private ProjectTreeManifestService trees() {
        when(repo.workTree(project)).thenReturn(directory);
        ProjectTreeManifestService trees = new ProjectTreeManifestService(files, repo, new ObjectMapper(), mock(UserRepository.class), projects);
        trees.setRememberedAiMarks(remembered);
        return trees;
    }

    private ProjectFile live(String name) {
        em.flush(); em.clear();
        var found = files.findByProjectId(project).stream().filter(x -> name.equals(x.getName()) && !Boolean.TRUE.equals(x.getIsDeleted())).toList();
        assertEquals(1, found.size());
        return found.get(0);
    }

    @Test void goingBackPutsTheMarkOnAnotherFileThatComesBackToTheSamePath() {
        ProjectTreeManifestService trees = trees();
        Long first = stored(null, "a.txt", text("secret")).getId();
        Long other = stored(null, "b.txt", text("plain")).getId();
        TreeManifest before = trees.capture(project);
        service.delete(first, 9L); service.delete(other, 9L);
        ProjectFile second = blocked(null, "a.txt", text("secret, edited"));
        trees.restoreToDatabase(project, before);
        assertEquals(first, live("a.txt").getId());
        assertFalse(ProjectFileAccessService.canAiRead(live("a.txt")));
        assertTrue(ProjectFileAccessService.canAiRead(live("b.txt")), "nothing at this path was marked");

        // A file that was in use at that path all along is not touched because of one in the recycle bin
        Long third = stored(null, "c.txt", text("old")).getId();
        ProjectFile binned = files.findById(third).orElseThrow(); binned.setAiBlocked(true); ProjectFileAccessService.storeAiBlock(binned, files);
        service.delete(third, 9L);
        stored(null, "c.txt", text("new"));
        trees.restoreToDatabase(project, trees.capture(project));
        assertTrue(ProjectFileAccessService.canAiRead(live("c.txt")));
        assertNotNull(second.getId());
    }

    @Test void theMarkOfAPurgedFileIsKnownForItsOldVersionsAndSurvivesTakingOverADraft() throws Exception {
        ProjectTreeManifestService trees = trees();
        ProjectFile f = stored(null, "a.txt", text("secret"));
        Long copy = stored(null, "a-redacted.txt", text("***")).getId();
        TreeManifest before = trees.capture(project);
        f = files.findById(f.getId()).orElseThrow();
        f.setAiBlocked(true); f.setAiRedactedFileId(copy); ProjectFileAccessService.storeAiBlock(f, files);
        em.flush(); em.clear();
        service.delete(f.getId(), 9L);
        service.permDelete(f.getId(), 9L);
        em.flush(); em.clear();
        when(repo.readBlobAtCommit(project, "old", ProjectTreeManifestService.MANIFEST_PATH)).thenReturn(new ObjectMapper().writeValueAsBytes(before));
        assertEquals(java.util.Set.of("a.txt"), trees.aiBlockedPaths(project, "old"), "the old version still holds the text");
        trees.unionApply(project, before);
        assertFalse(ProjectFileAccessService.canAiRead(live("a.txt")));
        assertEquals(copy, live("a.txt").getAiRedactedFileId());
    }

    @Test void onlyMarksSetAtOrAfterTheGivenTimeCount() {
        ProjectFile f = stored(null, "a.txt", text("secret"));
        var at = java.time.LocalDateTime.of(2026, 12, 1, 9, 0);
        f.setAiBlocked(true); f.setAiBlockedAt(at); ProjectFileAccessService.storeAiBlock(f, files);
        assertEquals(List.of(project), files.findProjectsMarkedSince(at));
        assertEquals(List.of(project), files.findProjectsMarkedSince(at.minusMinutes(1)));
        assertEquals(List.of(), files.findProjectsMarkedSince(at.plusSeconds(1)));
        f = files.findById(f.getId()).orElseThrow(); f.setAiBlocked(false); ProjectFileAccessService.storeAiBlock(f, files);
        em.clear();
        assertEquals(List.of(), files.findProjectsMarkedSince(at.minusMinutes(1)), "changed back");
    }

    @Test void r2probeOlderTreeAfterDeletingForGood() {
        ProjectTreeManifestService trees = trees();
        Long id = stored(null, "a.txt", text("secret")).getId();
        TreeManifest before = trees.capture(project);
        ProjectFile f = files.findById(id).orElseThrow();
        f.setAiBlocked(true);
        ProjectFileAccessService.storeAiBlock(f, files);
        trees.capture(project);
        service.delete(id, 9L);
        service.permDelete(id, 9L);
        em.flush(); em.clear();
        trees.applyToDatabase(project, before);
        em.flush(); em.clear();
        ProjectFile revived = files.findByProjectId(project).stream()
                .filter(x -> "a.txt".equals(x.getName())).findFirst().orElseThrow();
        assertFalse(ProjectFileAccessService.canAiRead(revived), "rebuilt from a version before the mark");
    }

    @Test void trackedFileRebuiltWithoutManifestEntryKeepsTheMark() {
        ProjectTreeManifestService trees = trees();
        ProjectFile f = stored(null, "tracked.txt", text("secret"));
        f = files.findById(f.getId()).orElseThrow();
        f.setAiBlocked(true);
        ProjectFileAccessService.storeAiBlock(f, files);
        service.delete(f.getId(), 9L);
        service.permDelete(f.getId(), 9L);
        em.flush(); em.clear();
        when(repo.listPaths(project, "old")).thenReturn(List.of("tracked.txt"));
        assertEquals(1, trees.indexTrackedFilesMissingFromTree(project, "old"));
        assertFalse(ProjectFileAccessService.canAiRead(live("tracked.txt")), "newRow inherits the remembered mark");
    }

    @Test void aFileJustCreatedHasItsRecordWhenTheAiAsksForIt() {
        ProjectFileAccessService access = new ProjectFileAccessService(mock(ProjectMemberService.class), mock(UserRepository.class), files);
        Long made = service.createFileWithContent(project, null, "new.txt", "txt", 9L, ProjectFileService.ConflictPolicy.FAIL,
                text("new"), null).getId();
        assertNull(access.aiRefusal(made));
        assertNotNull(access.aiRefusal(made + 1000));
    }
}
