// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.task;

import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.model.entity.ProjectTask;
import com.checkba.model.entity.User;
import com.checkba.repository.*;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ProjectService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Complements the HTTP route inventory with an independent, closed task-view schema. */
class TaskViewContractTest {
    private static final Set<String> CONTENT = Set.of("title", "status", "dueDate", "dueTime");
    // Existing navigation identifiers are not task content.
    private static final Set<String> IDENTITY = Set.of("id", "uid", "projectId", "projectName");
    private final ProjectTaskRepository tasks = mock(ProjectTaskRepository.class);
    private final ProjectMemberService members = mock(ProjectMemberService.class);
    private final ProjectService projects = mock(ProjectService.class);
    private final UserRepository users = mock(UserRepository.class);
    private final ProjectFileRepository files = mock(ProjectFileRepository.class);
    private final ProjectTaskService service = new ProjectTaskService(tasks,
            files, mock(ProjectTaskFileRepository.class),
            users, members, projects);
    private final LocalDate today = LocalDate.of(2026, 12, 25);

    @BeforeEach
    void prepare() {
        when(members.isClient(10L, 20L)).thenReturn(true);
        User staff = new User(); staff.setId(30L); staff.setRole("USER"); staff.setDisplayName("Synthetic assignee");
        when(users.findById(30L)).thenReturn(Optional.of(staff));
        when(users.findAllById(any())).thenReturn(List.of(staff));
        ProjectFile file = new ProjectFile(); file.setId(40L); file.setName("Synthetic attachment.docx");
        when(files.findAllById(any())).thenReturn(List.of(file));
        Project p = new Project();
        p.setId(10L); p.setName("Synthetic matter");
        when(projects.getTaskVisibleProjects(20L)).thenReturn(List.of(p));
    }

    private ProjectTask task(long id, String source) {
        ProjectTask t = new ProjectTask();
        t.setId(id); t.setUid("synthetic-" + id); t.setProjectId(10L);
        t.setTitle("Meeting " + id); t.setStatus("OPEN"); t.setSource(source);
        t.setDueDate(today); t.setDueTime(LocalTime.of(9, 30));
        t.setType("MEETING"); t.setPriority("HIGH"); t.setNotes("Preparation text");
        t.setAssigneeId(30L); t.setUserId(30L); t.setFileId(40L); t.setRemindBefore(15);
        t.setCreatedAt(today.atStartOfDay()); t.setUpdatedAt(today.atTime(8, 0));
        return t;
    }

    private static void assertView(Map<String, Object> row) {
        assertEquals("Meeting 1", row.get("title"));
        assertEquals("OPEN", row.get("status"));
        assertEquals(LocalDate.of(2026, 12, 25), row.get("dueDate"));
        assertEquals(LocalTime.of(9, 30), row.get("dueTime"));
        row.forEach((key, value) -> {
            if (!CONTENT.contains(key) && !IDENTITY.contains(key)) {
                // Preserve the established wire shape: non-content fields are null,
                // with the one legacy empty collection. New populated fields fail.
                assertEquals("files".equals(key) ? List.of() : null, value, key);
            }
        });
    }

    @Test
    void projectCalendarAndSummaryUseTheSameView() {
        ProjectTask overdueStep = task(3, "next_step"); overdueStep.setDueDate(today.minusDays(1));
        List<ProjectTask> rows = List.of(task(1, "user"), task(2, "next_step"), overdueStep);
        when(tasks.findByProjectIdAndDueDateRange(eq(10L), any(), any())).thenReturn(rows);
        when(tasks.findByProjectIdInAndDueDateRange(anyList(), any(), any())).thenReturn(rows);
        when(tasks.findByProjectIdInAndStatus(List.of(10L), "OPEN")).thenReturn(rows);
        List<Map<String, Object>> project = service.listByProjectFor(20L, 10L, null, null, null);
        assertEquals(1, project.size());
        assertView(project.get(0));
        List<Map<String, Object>> calendar = service.listForUser(20L, null, null);
        assertEquals(1, calendar.size());
        assertView(calendar.get(0));
        Map<String, Object> summary = service.summarize(20L, List.of(10L), today);
        assertEquals(1, summary.get("today"));
        assertEquals(1, summary.get("week"));
        assertEquals(0, summary.get("overdue"));
        assertView((Map<String, Object>) summary.get("nextDue"));
        assertTrue(service.listByProjectFor(20L, 10L, null, null, 40L).isEmpty());
        // The same application path must still provide the full staff response.
        List<Map<String, Object>> staff = service.listByProjectFor(30L, 10L, null, null, null);
        assertEquals(3, staff.size());
        assertEquals("Preparation text", staff.get(0).get("notes"));
        assertEquals(30L, staff.get(0).get("assigneeId"));
        assertEquals("Synthetic assignee", staff.get(0).get("assigneeName"));
        assertEquals("Synthetic attachment.docx", staff.get(0).get("fileName"));
        assertEquals(15, staff.get(0).get("remindBefore"));
    }

    @Test
    void futureFieldValuesFollowTheExistingProjection() {
        for (Object value : List.of("future text", 42L, true, List.of("text"), Map.of("nested", "text"))) {
            Map<String, Object> row = new LinkedHashMap<>(service.toResponseMap(task(1, "user")));
            row.put("futureField", value);
            List<Map<String, Object>> projected = ReflectionTestUtils.invokeMethod(service, "forViewer", 20L, List.of(row));
            assertNotNull(projected);
            assertEquals(1, projected.size());
            assertView(projected.get(0));
        }
    }

    @Test
    void theSchemaOracleRejectsAnExtraPopulatedField() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("title", "Meeting 1"); row.put("status", "OPEN");
        row.put("dueDate", today); row.put("dueTime", LocalTime.of(9, 30));
        assertView(row);
        row.put("futureField", "synthetic counterexample");
        assertThrows(AssertionError.class, () -> assertView(row));
    }
}
