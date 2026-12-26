// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.tools;

import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.*;
import com.checkba.service.ai.*;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.storage.LocalFileStorageService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageServiceFactory;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** File tools change only files of the conversation's project, and only for people who may write there. */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:file-tool-access-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop"
})
class ProjectFileToolAccessTest {

    /** Roles in the matter owned by someone else. NONE has no role there; CLIENT_ACCOUNT signs in with an access code. */
    enum Who { NONE, READ_ONLY, CLIENT, CLIENT_ACCOUNT, PARTICIPANT }

    static final long MISSING = 987654321L;

    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository memberRows;
    @Autowired ProjectFileRepository files;
    @Autowired UserRepository users;
    @TempDir Path disk;

    ToolRegistry registry;
    ProjectFileService fileService;
    Long owner, matter, file, folder, inFolder;
    final Map<Who, Long> person = new EnumMap<>(Who.class);
    final Map<Who, Long> ownProject = new EnumMap<>(Who.class);

    @BeforeEach
    void setUp() throws Exception {
        LangText.reset();
        ProjectMemberService members = mock(ProjectMemberService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(members, "projectRepository", projects);
        ReflectionTestUtils.setField(members, "projectMemberRepository", memberRows);
        ReflectionTestUtils.setField(members, "userRepository", users);

        ProjectStorageResolver resolver = mock(ProjectStorageResolver.class);
        when(resolver.resolve(any())).thenAnswer(i -> disk.resolve(i.getArgument(0, String.class)));
        when(resolver.projectRoot(anyLong())).thenAnswer(i -> disk.resolve("projects/" + i.getArgument(0)));
        LocalFileStorageService storage = new LocalFileStorageService(resolver);
        StorageServiceFactory factory = mock(StorageServiceFactory.class);
        when(factory.getStorageService()).thenReturn(storage);
        fileService = new ProjectFileService(files, mock(ProjectRagService.class), factory,
                mock(com.checkba.version.WorkSessionService.class), mock(UserService.class),
                mock(com.checkba.service.quota.StageQuotaService.class), mock(com.checkba.service.telemetry.TelemetryService.class),
                mock(com.checkba.service.evidence.EvidenceLinkService.class));
        FileTools tools = new FileTools(fileService, files, mock(EditorBridgeService.class), null, resolver, null, null, null, null);
        fileService.setProjectMembers(members);
        registry = new ToolRegistry(List.of(tools), new PluginService(), new ClientCapabilityService());
        registry.setProjectMembers(members);
        registry.setAccessPolicy(new ToolAccessPolicy(members, fileService, null, users, new AdminAccessService()));
        registry.init();

        owner = user("LAWYER");
        matter = project(owner);
        file = file(matter, null, "agreement.docx", "agreement.docx", false);
        folder = file(matter, null, "exhibits", "exhibits", true);
        inFolder = file(matter, folder, "exhibits/list.docx", "list.docx", false);
        for (Who w : Who.values()) {
            Long id = user(w == Who.CLIENT_ACCOUNT ? "CLIENT" : "LAWYER");
            person.put(w, id);
            ownProject.put(w, project(id));
            if (w != Who.NONE) {
                ProjectMember m = new ProjectMember();
                m.setProjectId(matter);
                m.setUserId(id);
                m.setRole(w == Who.CLIENT_ACCOUNT ? "CLIENT" : w.name());
                memberRows.save(m);
            }
        }
        files.flush();
    }

    @AfterEach
    void clear() { ProjectContextHolder.clear(); LangText.reset(); }

    private Long user(String role) {
        User u = new User();
        u.setUsername("access-" + UUID.randomUUID());
        u.setDisplayName("Test");
        u.setPassword("test-only");
        u.setRole(role);
        return users.save(u).getId();
    }

    private Long project(Long ownerId) {
        Project p = new Project();
        p.setName("p-" + ownerId);
        p.setProjectType("LITIGATION");
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(ownerId);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(p.getCreatedAt());
        return projects.save(p).getId();
    }

    private Long file(Long projectId, Long parent, String path, String name, boolean isFolder) throws Exception {
        ProjectFile f = new ProjectFile();
        f.setProjectId(projectId);
        f.setParentId(parent);
        f.setIsFolder(isFolder);
        f.setName(name);
        f.setFileType(isFolder ? "folder" : "docx");
        f.setSortOrder(0);
        f.setUserId(owner);
        f.setUid(UUID.randomUUID().toString());
        f.setCreatedAt(LocalDateTime.now());
        f.setUpdatedAt(f.getCreatedAt());
        f.setIsDeleted(false);
        if (!isFolder) {
            f.setFilePath("projects/" + projectId + "/" + path);
            Path onDisk = disk.resolve(f.getFilePath());
            Files.createDirectories(onDisk.getParent());
            Files.writeString(onDisk, "content of " + name);
        }
        return files.save(f).getId();
    }

    private String call(Who w, Long projectId, String tool, String args) {
        String out = registry.execute(tool, args, new ToolContext(projectId, "conv-1", person.get(w), "m")).output();
        files.flush();
        return out;
    }

    /** Every row and every file on disk of the matter. */
    private String state() throws Exception {
        StringBuilder sb = new StringBuilder();
        files.findAll().stream().filter(f -> f.getProjectId().equals(matter)).sorted(Comparator.comparing(ProjectFile::getId))
                .forEach(f -> sb.append(f.getId()).append('|').append(f.getParentId()).append('|').append(f.getName()).append('|')
                        .append(f.getFilePath()).append('|').append(f.getIsDeleted()).append('|').append(f.getUpdatedAt()).append('\n'));
        try (Stream<Path> all = Files.walk(disk.resolve("projects/" + matter))) {
            for (Path p : all.sorted().toList()) sb.append(disk.relativize(p)).append(Files.isDirectory(p) ? "" : "=" + Files.readString(p)).append('\n');
        }
        return sb.toString();
    }

    private static String rename(long id) { return "{\"fileId\":" + id + ",\"newName\":\"renamed\"}"; }

    /** From a conversation in the person's own project, a number of the matter reads like a number never used. */
    @ParameterizedTest
    @EnumSource(Who.class)
    void renameKeepsToTheConversationsProject(Who w) throws Exception {
        String before = state();
        for (Long id : List.of(file, folder, inFolder)) {
            String missing = call(w, ownProject.get(w), "rename_project_file", rename(MISSING));
            String out = call(w, ownProject.get(w), "rename_project_file", rename(id));
            assertEquals(before, state(), out);
            assertEquals(missing.replace("" + MISSING, "N"), out.replace("" + id, "N"));
            assertTrue(out.startsWith("Error"), out);
        }
    }

    /** In the matter itself: people without write access change nothing and learn nothing about the number. */
    @ParameterizedTest
    @EnumSource(value = Who.class, names = {"NONE", "READ_ONLY", "CLIENT", "CLIENT_ACCOUNT"})
    void renameNeedsWriteAccess(Who w) throws Exception {
        String before = state();
        for (Long id : List.of(file, folder, inFolder)) {
            String missing = call(w, matter, "rename_project_file", rename(MISSING));
            String out = call(w, matter, "rename_project_file", rename(id));
            assertEquals(before, state(), out);
            assertEquals(missing.replace("" + MISSING, "N"), out.replace("" + id, "N"));
            assertTrue(out.startsWith("Error"), out);
        }
    }

    /** No project in the conversation: nothing belongs to it, whoever asks. */
    @Test
    void withoutAProjectNothingIsRenamed() throws Exception {
        String before = state();
        String missing = call(Who.PARTICIPANT, null, "rename_project_file", rename(MISSING));
        for (Long id : List.of(file, folder, inFolder)) {
            String out = call(Who.PARTICIPANT, null, "rename_project_file", rename(id));
            assertEquals(before, state(), out);
            assertEquals(missing.replace("" + MISSING, "N"), out.replace("" + id, "N"));
            assertTrue(out.startsWith("Error"), out);
        }
    }

    /** The recycle bin is not part of the project a tool sees. */
    @Test
    void whatIsInTheRecycleBinIsNotRenamed() throws Exception {
        for (Long id : List.of(file, folder, inFolder)) {
            ProjectFile f = files.findById(id).orElseThrow();
            f.setIsDeleted(true);
            files.saveAndFlush(f);
        }
        String before = state();
        String missing = call(Who.PARTICIPANT, matter, "rename_project_file", rename(MISSING));
        for (Long id : List.of(file, folder, inFolder)) {
            String out = call(Who.PARTICIPANT, matter, "rename_project_file", rename(id));
            assertEquals(before, state(), out);
            assertEquals(missing.replace("" + MISSING, "N"), out.replace("" + id, "N"));
            assertTrue(out.startsWith("Error"), out);
        }
    }

    /** Every tool that changes files, given a number of the matter from a conversation in the person's own project. */
    @ParameterizedTest
    @EnumSource(value = Who.class, names = {"CLIENT_ACCOUNT"}, mode = EnumSource.Mode.EXCLUDE)
    void noFileToolReachesAnotherProject(Who w) throws Exception {
        Long mine = file(ownProject.get(w), null, "mine.docx", "mine.docx", false);
        files.flush();
        String before = state();
        Map<String, String> calls = new LinkedHashMap<>();
        calls.put("move_to_trash", "{\"targetsJson\":\"[%d]\"}");
        calls.put("copy_files", "{\"fileIds\":\"[%d]\"}");
        calls.put("copy_files ", "{\"fileIds\":\"[" + mine + "]\",\"targetFolderId\":%d}");
        calls.put("create_folder", "{\"folderName\":\"new\",\"parentFolderId\":%d}");
        calls.put("write_file", "{\"fileName\":\"a.txt\",\"content\":\"x\",\"parentFolderId\":%d}");
        calls.put("write_file ", "{\"mode\":\"overwrite\",\"content\":\"x\",\"fileId\":%d}");
        calls.put("write_docx", "{\"fileName\":\"a.docx\",\"markdownContent\":\"x\",\"parentFolderId\":%d}");
        for (var c : calls.entrySet()) {
            for (Long id : List.of(file, folder, inFolder)) {
                String missing = call(w, ownProject.get(w), c.getKey().trim(), c.getValue().formatted(MISSING));
                String out = call(w, ownProject.get(w), c.getKey().trim(), c.getValue().formatted(id));
                assertEquals(before, state(), c.getKey() + ": " + out);
                assertEquals(missing.replace("" + MISSING, "N"), out.replace("" + id, "N"), c.getKey());
                assertFalse(out.contains("agreement") || out.contains("exhibits"), out);
            }
        }
        // paths are looked up in the conversation's project only
        String moved = call(w, ownProject.get(w), "move_files", "{\"movesJson\":\"[{\\\"sourcePath\\\":\\\"exhibits/list.docx\\\",\\\"destPath\\\":\\\"list.docx\\\"}]\"}");
        assertTrue(moved.startsWith("moved: 0; failed: 1"), moved);
        assertEquals(before, state());
    }

    /** Paths stay inside the conversation's project. */
    @Test
    void aPathDoesNotLeaveTheProject() {
        Long own = ownProject.get(Who.PARTICIPANT);
        for (String path : List.of("../" + matter + "/agreement.docx", disk.resolve("projects/" + matter + "/agreement.docx").toString())) {
            String out = call(Who.PARTICIPANT, own, "read_file", "{\"filePath\":\"" + path + "\"}");
            assertTrue(out.startsWith("Error") && !out.contains("content of"), out);
        }
        String listed = call(Who.PARTICIPANT, own, "list_files", "{\"subPath\":\"../" + matter + "\"}");
        assertFalse(listed.contains("agreement") || listed.contains("exhibits"), listed);
        String found = call(Who.PARTICIPANT, own, "search_project_files", "{\"fileNamePattern\":\"agreement\",\"dirPath\":\"../" + matter + "\"}");
        assertFalse(found.contains("fileId="), found);
    }

    /** Every number in a list must belong to the project. */
    @Test
    void everyNumberInAListIsChecked() throws Exception {
        Long own = ownProject.get(Who.PARTICIPANT);
        Long mine = file(own, null, "mine.docx", "mine.docx", false);
        files.flush();
        String before = state();
        String copied = call(Who.PARTICIPANT, own, "copy_files", "{\"fileIds\":\"[" + mine + "," + file + "]\"}");
        assertTrue(copied.startsWith("Error"), copied);
        assertEquals(1, files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(own).size(), "nothing was copied");
        String trashed = call(Who.PARTICIPANT, own, "move_to_trash", "{\"targetsJson\":\"[" + mine + "," + file + "]\"}");
        assertTrue(trashed.startsWith("trashed: 1; failed: 1"), trashed);
        assertEquals(before, state());
    }

    /** What a read-only member cannot do on the page, a chat does not do for them; the answer says so. */
    @Test
    void aReadOnlyMemberChangesNoFile() throws Exception {
        String before = state();
        String move = "{\"movesJson\":\"[{\\\"sourcePath\\\":\\\"agreement.docx\\\",\\\"destPath\\\":\\\"renamed.docx\\\"}]\"}";
        Map<String, String> calls = new LinkedHashMap<>();
        calls.put("rename_project_file", rename(file));
        calls.put("move_files", move);
        calls.put("move_to_trash", "{\"targetsJson\":\"[" + file + "]\"}");
        calls.put("copy_files", "{\"fileIds\":\"[" + file + "]\"}");
        calls.put("create_folder", "{\"folderName\":\"new\"}");
        calls.put("write_file", "{\"fileName\":\"a.txt\",\"content\":\"x\"}");
        calls.put("write_docx", "{\"fileName\":\"a.docx\",\"markdownContent\":\"x\"}");
        for (var c : calls.entrySet()) {
            assertEquals(ToolAccessPolicy.readOnly(), call(Who.READ_ONLY, matter, c.getKey(), c.getValue()), c.getKey());
            assertEquals(before, state(), c.getKey());
        }
        String done = call(Who.PARTICIPANT, matter, "move_files", move);
        assertTrue(done.startsWith("moved: 1; failed: 0"), done);
        assertEquals("renamed.docx", files.findById(file).orElseThrow().getName());
        assertTrue(call(Who.PARTICIPANT, matter, "move_to_trash", calls.get("move_to_trash")).startsWith("trashed: 1"));
        assertTrue(files.findById(file).orElseThrow().getIsDeleted());
    }

    /** The access is looked up at each call, not once per conversation. */
    @Test
    void losingWriteAccessCountsFromTheNextCall() throws Exception {
        assertTrue(call(Who.PARTICIPANT, matter, "rename_project_file", rename(file)).startsWith("Successfully renamed"));
        ProjectMember m = memberRows.findByProjectIdAndUserId(matter, person.get(Who.PARTICIPANT)).orElseThrow();
        m.setRole("READ_ONLY");
        memberRows.saveAndFlush(m);
        String before = state();
        assertEquals(ToolAccessPolicy.readOnly(), call(Who.PARTICIPANT, matter, "rename_project_file", rename(folder)));
        memberRows.delete(m);
        memberRows.flush();
        assertTrue(call(Who.PARTICIPANT, matter, "rename_project_file", rename(folder)).startsWith("Error"));
        assertEquals(before, state());
    }

    /** The service's own check, for callers that do not come from a page. */
    @Test
    void theServiceChecksTheProjectAndThePerson() throws Exception {
        String before = state();
        for (Long[] c : new Long[][]{{ownProject.get(Who.NONE), person.get(Who.NONE)}, {matter, person.get(Who.NONE)}, {matter, person.get(Who.READ_ONLY)},
                {matter, person.get(Who.CLIENT)}, {matter, null}, {null, owner}}) {
            assertThrows(IllegalArgumentException.class, () -> fileService.rename(c[0], file, "x", c[1]));
            assertThrows(IllegalArgumentException.class, () -> fileService.move(c[0], file, folder, null, c[1]));
            assertThrows(IllegalArgumentException.class, () -> fileService.delete(c[0], file, c[1]));
        }
        assertEquals(before, state());
        fileService.move(matter, file, folder, null, person.get(Who.PARTICIPANT));
        assertEquals(folder, files.findById(file).orElseThrow().getParentId());
    }

    @Test
    void peopleWhoMayWriteStillRename() throws Exception {
        assertTrue(call(Who.PARTICIPANT, matter, "rename_project_file", rename(file)).startsWith("Successfully renamed"));
        assertEquals("renamed.docx", files.findById(file).orElseThrow().getName());
        assertEquals("content of agreement.docx", Files.readString(disk.resolve("projects/" + matter + "/renamed.docx")));
        assertTrue(call(Who.PARTICIPANT, matter, "rename_project_file", rename(folder)).startsWith("Successfully renamed"));
        assertEquals("renamed", files.findById(folder).orElseThrow().getName());

        Long mine = file(ownProject.get(Who.NONE), null, "note.docx", "note.docx", false);
        assertTrue(call(Who.NONE, ownProject.get(Who.NONE), "rename_project_file", rename(mine)).startsWith("Successfully renamed"));
        assertEquals("renamed.docx", files.findById(mine).orElseThrow().getName());
    }
}
