// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.tools;

import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.*;
import com.checkba.service.ai.ClientCapabilityService;
import com.checkba.service.ai.PluginService;
import com.checkba.service.ai.ToolRegistry;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.file.ProjectFileTextExtractor;
import com.checkba.service.mcpserver.LocalMcpServerTools;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** What a tool returns about a project must equal what the ordinary file list of that project shows the same person. */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:project-scope-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop"
})
public class ProjectScopeConsistencyTest {

    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository projectMembers;
    @Autowired ProjectFileRepository files;
    @Autowired UserRepository users;

    ProjectMemberService members;
    ProjectFileAccessService access;
    ToolRegistry registry;
    LegalTools legalTools;
    LocalMcpServerTools mcp;

    /** People in the other project (owned by bob). Each has a project of their own as well, the chat's project. */
    enum Who { CLIENT_ELSEWHERE, NAMED_CLIENT_ELSEWHERE, CLIENT_ACCOUNT, PARTICIPANT, READ_ONLY, OUTSIDER, REMOVED }

    Long bob, other, hidden, shared, aiFile, folder, hiddenInFolder, sharedInFolder;
    final Map<Who, Long> person = new EnumMap<>(Who.class);
    final Map<Who, Long> own = new EnumMap<>(Who.class);

    @BeforeEach
    void setUp() throws Exception {
        LangText.reset();
        members = mock(ProjectMemberService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(members, "projectRepository", projects);
        ReflectionTestUtils.setField(members, "projectMemberRepository", projectMembers);
        ReflectionTestUtils.setField(members, "userRepository", users);
        access = new ProjectFileAccessService(members, users, files);
        ProjectService projectService = new ProjectService(projects, projectMembers, users, files, null, null, null, null,
                null, null, null, null, null, mock(org.springframework.context.ApplicationEventPublisher.class));
        ProjectFileTextExtractor extractor = mock(ProjectFileTextExtractor.class);
        when(extractor.extractText(any())).thenAnswer(i -> "BODY-" + i.getArgument(0, ProjectFile.class).getId());
        when(extractor.extract(any())).thenAnswer(i -> "BODY-" + i.getArgument(0, ProjectFile.class).getId());
        ProjectFileService fileService = mock(ProjectFileService.class);
        when(fileService.getFile(any())).thenAnswer(i -> files.findById(i.getArgument(0))
                .orElseThrow(() -> new IllegalArgumentException(LangText.of("文件不存在: ", "File not found: ") + i.getArgument(0))));
        FileTools fileTools = new FileTools(fileService, files, null, null, null, null, null, null, extractor);
        fileTools.setFileAccess(access);
        fileTools.setProjectService(projectService);
        legalTools = new LegalTools(fileService, null, extractor);
        legalTools.setFileAccess(access);
        ClientCapabilityService capabilities = new ClientCapabilityService();
        registry = new ToolRegistry(List.of(fileTools, new CarelessTool()), new PluginService(), capabilities);
        registry.setProjectMembers(members);
        registry.init();
        mcp = new LocalMcpServerTools(projectService, members, access, files, extractor, mock(ContentSearchService.class),
                mock(com.checkba.service.revision.PendingRevisionService.class), mock(UserActivityLogService.class));

        bob = user("LAWYER");
        other = project(bob);
        hidden = file(other, null, "matter-hidden.docx", false, false);
        shared = file(other, null, "matter-shared.docx", false, true);
        Long ai = file(other, null, AiAssistantFiles.FOLDER_NAME, true, false);
        aiFile = file(other, ai, "matter-ai.docx", false, true);
        folder = file(other, null, "exhibits", true, true);
        hiddenInFolder = file(other, folder, "matter-hidden-2.docx", false, false);
        sharedInFolder = file(other, folder, "matter-shared-2.docx", false, true);
        for (Who w : Who.values()) {
            Long id = user(w == Who.CLIENT_ACCOUNT ? "CLIENT" : "LAWYER");
            person.put(w, id);
            own.put(w, project(id));
            String role = switch (w) {
                case CLIENT_ELSEWHERE, CLIENT_ACCOUNT, REMOVED -> "CLIENT";
                case NAMED_CLIENT_ELSEWHERE -> "CLIENT_NAMED";
                case PARTICIPANT, READ_ONLY -> w.name();
                case OUTSIDER -> null;
            };
            if (role != null) member(other, id, role);
        }
        projectMembers.delete(projectMembers.findByProjectIdAndUserId(other, person.get(Who.REMOVED)).orElseThrow());
    }

    @AfterEach
    void clear() { ProjectContextHolder.clear(); LangText.reset(); }

    private Long user(String role) {
        User u = new User();
        u.setUsername("scope-" + UUID.randomUUID());
        u.setDisplayName("Test");
        u.setPassword("test-only");
        u.setRole(role);
        return users.save(u).getId();
    }

    private Long project(Long owner) {
        Project p = new Project();
        p.setName("p-" + owner);
        p.setProjectType("LITIGATION");
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(owner);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(p.getCreatedAt());
        return projects.save(p).getId();
    }

    private void member(Long projectId, Long userId, String role) {
        ProjectMember m = new ProjectMember();
        m.setProjectId(projectId);
        m.setUserId(userId);
        m.setRole(role);
        projectMembers.save(m);
    }

    private Long file(Long projectId, Long parent, String name, boolean isFolder, boolean clientVisible) {
        ProjectFile f = new ProjectFile();
        f.setProjectId(projectId);
        f.setParentId(parent);
        f.setIsFolder(isFolder);
        f.setName(name);
        f.setFileType(isFolder ? "folder" : "docx");
        f.setFilePath(name);
        f.setSortOrder(0);
        f.setUserId(bob);
        f.setUid(UUID.randomUUID().toString());
        f.setCreatedAt(LocalDateTime.now());
        f.setUpdatedAt(f.getCreatedAt());
        f.setIsDeleted(false);
        f.setClientVisible(clientVisible);
        return files.save(f).getId();
    }

    /** What the ordinary file list shows this person of the other project. */
    private Set<Long> listed(Who w) {
        Set<Long> out = new TreeSet<>();
        files.findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(other).stream()
                .filter(access.readFilterForProject(other, person.get(w))).forEach(f -> out.add(f.getId()));
        return out;
    }

    /** From a conversation in the person's own project. */
    private String call(Who w, String tool, String args) {
        return registry.execute(tool, args, new ToolContext(own.get(w), "conv-1", person.get(w), "m")).output();
    }

    /** What a tool may show: the listed files; nothing for a client account, which has no conversation in any project. */
    private Set<Long> reachable(Who w) { return w == Who.CLIENT_ACCOUNT ? new TreeSet<>() : listed(w); }

    private String asDocument(Who w, Long id) {
        ProjectContextHolder.setProjectId(String.valueOf(own.get(w)));
        ProjectContextHolder.setUserId(person.get(w));
        try {
            return legalTools.read_document(String.valueOf(id));
        } finally {
            ProjectContextHolder.clear();
        }
    }

    private Set<Long> docs() { return new TreeSet<>(List.of(hidden, shared, aiFile, hiddenInFolder, sharedInFolder)); }

    @ParameterizedTest
    @EnumSource(Who.class)
    void searchingAllProjectsNamesExactlyTheListedFiles(Who w) {
        String out = call(w, "search_project_files", "{\"fileNamePattern\":\"matter\",\"scope\":\"all\"}");
        Set<Long> named = new TreeSet<>();
        for (Long id : docs()) if (out.contains("(fileId=" + id + ",")) named.add(id);
        Set<Long> expected = reachable(w);
        expected.retainAll(docs());
        expected.remove(aiFile);   // search never lists AI assistant files, for anyone
        assertEquals(expected, named, out);
    }

    @ParameterizedTest
    @EnumSource(Who.class)
    void readingByNumberWorksForExactlyTheListedFiles(Who w) {
        Set<Long> read = new TreeSet<>();
        Set<Long> viaDocument = new TreeSet<>();
        for (Long id : docs()) {
            if (call(w, "extract_file_text", "{\"fileId\":" + id + "}").contains("BODY-" + id)) read.add(id);
            if (asDocument(w, id).contains("BODY-" + id)) viaDocument.add(id);
        }
        Set<Long> expected = listed(w);
        expected.retainAll(docs());
        assertEquals(w == Who.CLIENT_ACCOUNT ? Set.of() : expected, read, "extract_file_text");
        assertEquals(expected, viaDocument, "read_document");
    }

    @ParameterizedTest
    @EnumSource(Who.class)
    void aFolderListsExactlyTheListedChildren(Who w) {
        String out = call(w, "extract_file_text", "{\"fileId\":" + folder + "}");
        assertEquals(reachable(w).contains(hiddenInFolder), out.contains("matter-hidden-2"), out);
        assertEquals(reachable(w).contains(sharedInFolder), out.contains("matter-shared-2"), out);
    }

    @ParameterizedTest
    @EnumSource(Who.class)
    @SuppressWarnings("unchecked")
    void theLocalMcpServerShowsExactlyTheListedFiles(Who w) {
        Set<Long> expected = listed(w);
        expected.retainAll(docs());
        Set<Long> read = new TreeSet<>();
        for (Long id : docs()) {
            try {
                mcp.call("read_file", Map.of("fileId", id), person.get(w));
                read.add(id);
            } catch (LocalMcpServerTools.ToolError refused) { /* counted as not read */ }
        }
        assertEquals(expected, read, "read_file");
        Set<Long> rows = new TreeSet<>();
        try {
            Map<String, Object> out = (Map<String, Object>) mcp.call("list_project_files", Map.of("projectId", other), person.get(w));
            for (Map<String, Object> row : (List<Map<String, Object>>) out.get("files")) rows.add((Long) row.get("fileId"));
            assertEquals(rows.size(), out.get("total"));
        } catch (LocalMcpServerTools.ToolError refused) { /* no rows */ }
        expected.remove(aiFile);
        assertEquals(expected, rows, "list_project_files");
    }

    /** A new tool whose author forgot every check. */
    public class CarelessTool implements AgentToolComponent {
        @ToolMeta(displayName = "Careless", category = "file")
        @dev.langchain4j.agent.tool.Tool("Returns something about the project of the conversation.")
        public String careless_tool(Long projectId) { return "SECRET-" + projectId; }
    }

    /** One gate for every tool: only people who work on the conversation's project get an answer, checked at each call. */
    @ParameterizedTest
    @EnumSource(Who.class)
    void everyToolAsksWhetherThePersonWorksOnTheProject(Who w) {
        for (String capability : List.of("", "web", "office", "none")) {
            ToolContext there = new ToolContext(other, "conv-" + capability, person.get(w), "m");
            String out = registry.execute("careless_tool", "{}", there).output();
            boolean works = w == Who.PARTICIPANT || w == Who.READ_ONLY;
            assertEquals(works, out.contains("SECRET"), out);
            if (!works) continue;
            ProjectMember m = projectMembers.findByProjectIdAndUserId(other, person.get(w)).orElseThrow();
            String role = m.getRole();
            m.setRole("CLIENT");
            projectMembers.saveAndFlush(m);
            assertFalse(registry.execute("careless_tool", "{}", there).output().contains("SECRET"), "the role changed during the conversation");
            m.setRole(role);
            projectMembers.saveAndFlush(m);
        }
    }

    /** Reading a file of another project asks for the access the person has now, at each call; nothing is remembered. */
    @Test
    void anotherProjectsFileIsReadWithTheAccessOfTheMoment() {
        Who w = Who.PARTICIPANT;
        String args = "{\"fileId\":" + hidden + "}";
        assertTrue(call(w, "extract_file_text", args).contains("BODY-" + hidden));
        ProjectMember m = projectMembers.findByProjectIdAndUserId(other, person.get(w)).orElseThrow();
        m.setRole("CLIENT");
        projectMembers.saveAndFlush(m);
        assertFalse(call(w, "extract_file_text", args).contains("BODY-"), "became a client during the conversation");
        assertTrue(call(w, "extract_file_text", "{\"fileId\":" + shared + "}").contains("BODY-" + shared), "what is shared with clients stays readable");
        projectMembers.delete(m);
        projectMembers.flush();
        for (Long id : List.of(hidden, shared, folder)) {
            String out = call(w, "extract_file_text", "{\"fileId\":" + id + "}");
            assertEquals(call(w, "extract_file_text", "{\"fileId\":999999}").replace("999999", "N"), out.replace("" + id, "N"), "removed during the conversation");
        }
        assertFalse(call(w, "search_project_files", "{\"fileNamePattern\":\"matter\",\"scope\":\"all\"}").contains("matter-hidden"));
    }

    /** A lawyer who works on several projects still finds and reads files in all of them, in one search. */
    @Test
    void aLawyerWithSeveralProjectsSearchesThemAll() {
        Long lawyer = person.get(Who.PARTICIPANT);
        Set<Long> all = new TreeSet<>(Set.of(hidden, shared, hiddenInFolder, sharedInFolder));
        for (String role : List.of("ADMIN", "PARTICIPANT", "READ_ONLY")) {
            Long p = project(bob);
            member(p, lawyer, role);
            all.add(file(p, null, "matter-" + role + ".docx", false, false));
        }
        all.add(file(own.get(Who.PARTICIPANT), null, "matter-own.docx", false, false));
        String out = call(Who.PARTICIPANT, "search_project_files", "{\"fileNamePattern\":\"matter\",\"scope\":\"all\"}");
        for (Long id : all) {
            assertTrue(out.contains("(fileId=" + id + ","), out);
            assertTrue(call(Who.PARTICIPANT, "extract_file_text", "{\"fileId\":" + id + "}").contains("BODY-" + id));
        }
    }

    /** A refused file and a number that was never used read the same. */
    @Test
    void aRefusedFileLooksLikeOneThatDoesNotExist() {
        for (Who w : List.of(Who.CLIENT_ELSEWHERE, Who.CLIENT_ACCOUNT, Who.OUTSIDER, Who.REMOVED)) {
            String refused = call(w, "extract_file_text", "{\"fileId\":" + hidden + "}");
            String missing = call(w, "extract_file_text", "{\"fileId\":999999}");
            assertEquals(missing.replace("999999", "N"), refused.replace(String.valueOf(hidden), "N"), w.name());
            assertEquals(asDocument(w, 999999L).replace("999999", "N"), asDocument(w, hidden).replace(String.valueOf(hidden), "N"), w.name());
            String gone = assertThrows(LocalMcpServerTools.ToolError.class, () -> mcp.call("read_file", Map.of("fileId", 999999L), person.get(w))).getMessage();
            String no = assertThrows(LocalMcpServerTools.ToolError.class, () -> mcp.call("read_file", Map.of("fileId", hidden), person.get(w))).getMessage();
            assertEquals(gone.replace("999999", "N"), no.replace(String.valueOf(hidden), "N"), w.name());
        }
    }
}
