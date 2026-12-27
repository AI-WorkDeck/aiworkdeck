// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.controller.AuthController;
import com.checkba.controller.ProjectVariableController;
import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.completion.CompletionService;
import com.checkba.service.writing.WritingContextService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Direct API routes of a project, called by a client of that project and by its staff. */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:project-routes-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop"
})
class DirectProjectRoutesTest {
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository projectMembers;
    @Autowired ProjectFileRepository files;
    @Autowired UserRepository users;
    @Autowired ProjectVariableRepository variables;
    @Autowired UserVariableRepository userVariables;
    @Autowired CompletionEntryRepository entries;
    @Autowired DocInsightEntityRepository insights;
    @Autowired ProjectTaskRepository taskRows;
    @Autowired ProjectTaskFileRepository taskFiles;
    @Autowired ProjectProfileFieldRepository profileRows;
    @Autowired AgentRunRecordRepository agentRuns;

    ProjectMemberService members;
    WritingContextService writing;
    CompletionService completion;
    ProjectVariableController variableController;
    Long hidden, shared, owner, project, clientAccount, clientMember, reader, outsider;

    @BeforeEach
    void setUp() {
        members = mock(ProjectMemberService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(members, "projectRepository", projects);
        ReflectionTestUtils.setField(members, "projectMemberRepository", projectMembers);
        ReflectionTestUtils.setField(members, "userRepository", users);
        writing = new WritingContextService(files, variables, mock(DocumentTextService.class), members, List.of());
        completion = new CompletionService(entries, insights, variables, userVariables, members, null, null, null);
        ProjectVariableService variableService = mock(ProjectVariableService.class);
        when(variableService.getVariablesByProject(any())).thenAnswer(i -> variables.findAll());
        variableController = new ProjectVariableController();
        ReflectionTestUtils.setField(variableController, "service", variableService);
        ReflectionTestUtils.setField(variableController, "projectMemberService", members);
        owner = user("LAWYER");
        Project p = new Project();
        p.setName("p"); p.setProjectType("LITIGATION"); p.setListedCompanyName(""); p.setTargetCompanyName("");
        p.setUserId(owner); p.setCreatedAt(LocalDateTime.now()); p.setUpdatedAt(p.getCreatedAt());
        project = projects.save(p).getId();
        clientAccount = member("CLIENT", "CLIENT");
        clientMember = member("LAWYER", "CLIENT_NAMED");
        reader = member("LAWYER", "READ_ONLY");
        outsider = user("LAWYER");
        ProjectFile f = new ProjectFile();
        f.setProjectId(project); f.setIsFolder(false); f.setName("private-memo.docx"); f.setFileType("docx"); f.setSortOrder(0);
        f.setUserId(owner); f.setUid(UUID.randomUUID().toString()); f.setCreatedAt(LocalDateTime.now()); f.setUpdatedAt(f.getCreatedAt());
        f.setIsDeleted(false); f.setClientVisible(false);
        hidden = files.save(f).getId();
        ProjectFile g = new ProjectFile();
        g.setProjectId(project); g.setIsFolder(false); g.setName("shared.docx"); g.setFileType("docx"); g.setSortOrder(0);
        g.setUserId(owner); g.setUid(UUID.randomUUID().toString()); g.setCreatedAt(LocalDateTime.now()); g.setUpdatedAt(g.getCreatedAt());
        g.setIsDeleted(false); g.setClientVisible(true);
        shared = files.save(g).getId();
        ProjectTask t = new ProjectTask();
        t.setUid(UUID.randomUUID().toString()); t.setProjectId(project); t.setTitle("hearing"); t.setDueDate(java.time.LocalDate.of(2027, 1, 15));
        t.setStatus("OPEN"); t.setSource("user"); t.setUserId(owner); t.setType("HEARING"); t.setPriority("NORMAL"); t.setFileId(hidden);
        t.setNotes("private-note"); t.setAssigneeId(owner);
        Long task = taskRows.save(t).getId();
        taskFiles.save(new ProjectTaskFile(task, hidden));
        taskFiles.save(new ProjectTaskFile(task, shared));
        ProjectVariable v = new ProjectVariable();
        v.setProjectId(project); v.setName("floor"); v.setValue("private-floor-price"); v.setType("TEXT"); v.setCreatorId(owner);
        variables.save(v);
    }

    private Long user(String role) {
        User u = new User();
        u.setUsername("r-" + UUID.randomUUID()); u.setDisplayName("T"); u.setPassword("x"); u.setRole(role);
        return users.save(u).getId();
    }

    private Long member(String account, String role) {
        Long id = user(account);
        ProjectMember m = new ProjectMember();
        m.setProjectId(project); m.setUserId(id); m.setRole(role);
        projectMembers.save(m);
        return id;
    }

    private void onlyStaff(String what, java.util.function.Function<Long, String> call) {
        for (Long id : List.of(owner, reader)) assertTrue(call.apply(id).contains("private-"), what);
        List<String> served = new ArrayList<>();
        Map<String, Long> others = new LinkedHashMap<>();
        others.put("clientAccount", clientAccount); others.put("clientMember", clientMember); others.put("outsider", outsider);
        others.forEach((name, id) -> {
            try {
                if (call.apply(id).contains("private-")) served.add(name);
            } catch (IllegalArgumentException refused) { /* expected */ }
        });
        assertEquals(List.of(), served, what);
    }

    @Test void writingSettings() { onlyStaff("writing settings", id -> writing.settings(id, project).toString()); }

    @Test void completionCandidates() { onlyStaff("completion", id -> completion.candidates(id, project, null).toString()); }

    private com.checkba.service.task.ProjectTaskService tasks() {
        ProjectService projectService = new ProjectService(projects, projectMembers, users, files, null, null, null, null,
                null, null, null, null, null, mock(org.springframework.context.ApplicationEventPublisher.class));
        return new com.checkba.service.task.ProjectTaskService(taskRows, files, taskFiles, users, members, projectService);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> taskRoute(Long id, Long fileId) {
        var controller = new com.checkba.controller.ProjectOverviewController(members, null, null, null, tasks(), null);
        try (var auth = Mockito.mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(id);
            return (List<Map<String, Object>>) ((Map<String, Object>) controller.tasks(project, null, null, fileId, "s").getBody().get("data")).get("tasks");
        }
    }

    /** Staff see everything; a client sees the title, status and dates of a task and nothing else. */
    private void clientsSeeTitleStatusAndDates(String what, java.util.function.Function<Long, List<Map<String, Object>>> call) {
        for (Long staff : List.of(owner, reader)) {
            Map<String, Object> row = call.apply(staff).get(0);
            assertEquals(2, ((List<?>) row.get("files")).size(), what);
            assertEquals("private-memo.docx", row.get("fileName"), what);
            assertEquals("private-note", row.get("notes"), what);
            assertEquals(owner, row.get("assigneeId"), what);
        }
        for (Long client : List.of(clientAccount, clientMember)) {
            Map<String, Object> row = new TreeMap<>(call.apply(client).get(0));
            assertEquals("hearing", row.get("title"), what);
            assertEquals("OPEN", row.get("status"), what);
            assertEquals(java.time.LocalDate.of(2027, 1, 15), row.get("dueDate"), what);
            assertEquals(List.of(), row.remove("files"), what);
            row.values().removeIf(Objects::isNull);
            assertTrue(Set.of("id", "uid", "projectId", "projectName", "title", "status", "dueDate", "dueTime").containsAll(row.keySet()), what + row);
        }
    }

    @Test void projectTaskList() { clientsSeeTitleStatusAndDates("GET /projects/{id}/tasks", id -> taskRoute(id, null)); }

    @Test void calendar() { clientsSeeTitleStatusAndDates("calendar", id -> tasks().listForUser(id, null, null)); }

    @SuppressWarnings("unchecked")
    @Test void nextDueOfTheSummaries() {
        java.time.LocalDate day = java.time.LocalDate.of(2027, 1, 10);
        clientsSeeTitleStatusAndDates("next due", id -> List.of((Map<String, Object>) tasks().summarize(id, List.of(project), day).get("nextDue")));
    }

    /** The assistant's task_list and the plugins' calendar service answer with the same fields as the routes. */
    @Test void taskToolAndPluginCalendar() {
        User lead = users.findById(owner).orElseThrow();
        lead.setDisplayName("private-lead");
        users.save(lead);
        var tool = new com.checkba.service.ai.tools.TaskTools(tasks());
        var plugins = new com.checkba.service.plugin.HostServiceRegistry(tasks(), members, null, null, null, null, null);
        plugins.setFileAccess(new ProjectFileAccessService(members, users, files));
        onlyStaff("task_list", id -> tool.task_list(null, null, null, project, id));
        onlyStaff("calendar.list", id -> plugins.invoke("calendar", "list", id, project, Map.of()));
        onlyStaff("calendar.listForUser", id -> plugins.invoke("calendar", "listForUser", id, project, Map.of()));
        for (Long client : List.of(clientAccount, clientMember)) {
            assertTrue(tool.task_list(null, null, null, project, client).contains("hearing"));
            assertTrue(plugins.invoke("calendar", "listForUser", client, project, Map.of()).contains("hearing"));
            for (Map<String, Object> change : List.<Map<String, Object>>of(Map.of("notes", "x"), Map.of("assigneeId", client))) {
                Map<String, Object> args = new HashMap<>(change);
                args.put("taskId", taskRows.findAll().get(0).getId());
                assertThrows(IllegalArgumentException.class, () -> plugins.invoke("calendar", "update", client, project, args));
            }
        }
        assertEquals("private-note", taskRows.findAll().get(0).getNotes());
        assertEquals(owner, taskRows.findAll().get(0).getAssigneeId());
    }

    @Test void tasksOfOneFileAreForStaff() {
        assertEquals(1, taskRoute(owner, hidden).size());
        for (Long file : List.of(hidden, shared, 999999L)) assertEquals(List.of(), taskRoute(clientMember, file));
    }

    /** A task recorded from a next step: hidden from clients in lists, calendar and counts, also after it is reopened. */
    @Test void tasksFromANextStepAreForStaff() {
        var draft = com.checkba.service.task.ProjectTaskService.TaskDraft.basic("private-step", java.time.LocalDate.of(2027, 1, 11), null, null);
        ProjectTask step = tasks().createNextStepTask(project, draft, owner);
        assertEquals("next_step", step.getSource());
        java.time.LocalDate day = java.time.LocalDate.of(2027, 1, 10);
        for (Long staff : List.of(owner, reader)) {
            assertTrue(taskRoute(staff, null).toString().contains("private-step"));
            assertEquals(2, tasks().summarize(staff, List.of(project), day).get("week"));
        }
        for (Long client : List.of(clientAccount, clientMember)) {
            assertEquals(1, taskRoute(client, null).size());
            assertFalse(tasks().listForUser(client, null, null).toString().contains("private-step"));
            Map<String, Object> summary = tasks().summarize(client, List.of(project), day);
            assertEquals(1, summary.get("week"));
            assertFalse(summary.toString().contains("private-step"));
        }
    }

    @Test void nextStepOfTheProfileIsForStaff() {
        for (String key : List.of("client", "nextStep")) {
            ProjectProfileField f = new ProjectProfileField();
            f.setUid(UUID.randomUUID().toString()); f.setProjectId(project); f.setFieldKey(key); f.setFieldValue("private-" + key); f.setSource("user");
            profileRows.save(f);
        }
        ProjectProfileService profiles = new ProjectProfileService(profileRows, projects, members);
        ProjectService cards = new ProjectService(projects, projectMembers, users, files, profileRows, null, null, null,
                null, null, null, null, null, mock(org.springframework.context.ApplicationEventPublisher.class));
        for (Long staff : List.of(owner, reader)) {
            assertTrue(profiles.getProfileFor(staff, project).toString().contains("private-nextStep"));
            assertEquals("private-nextStep", cards.getUserProjectCardDTOs(staff).get(0).getProfile().get("nextStep"));
        }
        for (Long client : List.of(clientAccount, clientMember)) {
            List<Map<String, Object>> fields = profiles.getProfileFor(client, project);
            assertEquals(List.of("client", "matterType", "openedAt", "counterparty"), fields.stream().map(f -> f.get("fieldKey")).toList());
            assertEquals("private-client", fields.get(0).get("fieldValue"));
            assertEquals(Map.of("client", "private-client"), cards.getUserProjectCardDTOs(client).get(0).getProfile());
        }
    }

    /** How many people work on the project and who leads it: on the project card and in the overview, for staff only. */
    @Test void memberCountAndLeadAreForStaff() {
        User lead = users.findById(owner).orElseThrow();
        lead.setDisplayName("private-lead"); lead.setAvatarUrl("private-avatar");
        users.save(lead);
        ProjectService cards = new ProjectService(projects, projectMembers, users, files, profileRows, null, null, null,
                null, null, null, null, null, mock(org.springframework.context.ApplicationEventPublisher.class));
        ProjectOverviewService overview = new ProjectOverviewService(files, projectMembers, projects, agentRuns,
                mock(com.checkba.storage.ProjectStorageResolver.class));
        overview.setFileAccess(new ProjectFileAccessService(members, users, files));
        for (Long staff : List.of(owner, reader)) {
            assertEquals(4, overview.stats(project, staff).get("memberCount"));
            var card = cards.getUserProjectCardDTOs(staff).get(0);
            assertEquals(owner, card.getManagerId());
            assertEquals("private-lead", card.getManagerName());
            assertEquals("private-avatar", card.getManagerAvatarUrl());
        }
        for (Long client : List.of(clientAccount, clientMember)) {
            assertEquals(Set.of("fileCount", "folderCount", "isLocalRoot", "backgroundRuns"), overview.stats(project, client).keySet());
            var card = cards.getUserProjectCardDTOs(client).get(0);
            assertEquals("p", card.getName());
            assertNull(card.getManagerId());
            assertNull(card.getManagerName());
            assertNull(card.getManagerAvatarUrl());
        }
    }

    @Test void variableList() {
        onlyStaff("variables", id -> {
            try (var auth = Mockito.mockStatic(AuthController.class)) {
                auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(id);
                return variableController.getVariables(project, "s").getBody().stream().map(ProjectVariableController.VariableView::value).toList().toString();
            }
        });
    }
}
