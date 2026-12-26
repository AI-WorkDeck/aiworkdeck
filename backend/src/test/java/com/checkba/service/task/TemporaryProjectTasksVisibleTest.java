// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.task;

import com.checkba.controller.AuthController;
import com.checkba.controller.CalendarController;
import com.checkba.model.dto.ProjectCardDTO;
import com.checkba.model.entity.Project;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectMemberRepository;
import com.checkba.repository.ProjectProfileFieldRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.ProjectTaskFileRepository;
import com.checkba.repository.ProjectTaskRepository;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ProjectService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * 临时项目（SCRATCH）里建的事项要出现在「我的待办」、日程（/api/calendar）与提醒里，
 * 项目列表照旧不显示临时项目；别人的临时项目、助理工作区里的事项不出现。
 *
 * <p>三处的数据源都是 GET /api/calendar → {@link ProjectTaskService#listForUser}：
 * 「我的待办」不带区间（PersonalTodosPanel 的 loadGlobal()），日程标签带可见区间，
 * 本机提醒带 [今天-30, 今天+14]（taskReminders.js 的 tick）。用真实 H2 仓库、真实 ProjectService。
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:temporary-project-tasks;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop"
})
class TemporaryProjectTasksVisibleTest {

    private static final Long ME = 7L;
    private static final Long OTHER = 8L;

    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository members;
    @Autowired ProjectFileRepository files;
    @Autowired ProjectProfileFieldRepository profileFields;
    @Autowired ProjectTaskRepository taskRepository;
    @Autowired ProjectTaskFileRepository taskFileRepository;

    ProjectService projectService;
    ProjectTaskService taskService;
    CalendarController calendar;

    Project normal;
    Project myScratch;
    Project othersScratch;
    Project myAssistant;
    LocalDate today;

    @BeforeEach
    void setup() {
        var users = mock(com.checkba.repository.UserRepository.class);
        when(users.lockStorageOwner(anyLong())).thenReturn(Optional.of(new com.checkba.model.entity.User()));
        var lawyer = new com.checkba.model.entity.User();
        lawyer.setRole("USER");
        when(users.findById(anyLong())).thenReturn(Optional.of(lawyer));
        projectService = new ProjectService(projects, members, users, files, profileFields, null, null, null,
                null, null, null, null, null, mock(org.springframework.context.ApplicationEventPublisher.class));
        ProjectMemberService memberService = mock(ProjectMemberService.class);
        taskService = new ProjectTaskService(taskRepository, files, taskFileRepository, users, memberService, projectService);
        today = taskService.userClock.now().toLocalDate();
        calendar = new CalendarController(projectService, taskService);

        normal = persistProject(ME, "BLANK", "金冠纾困");
        myScratch = projectService.getOrCreateScratchProject(ME);
        othersScratch = projectService.getOrCreateScratchProject(OTHER);
        myAssistant = projectService.createAssistantWorkspace(ME);
        Project myLooseFiles = persistProject(ME, Project.LOOSE_FILES, "独立文件");
        // 即使别人的临时项目里出现了我的成员行，也不能把它的事项带给我
        var stray = new com.checkba.model.entity.ProjectMember();
        stray.setProjectId(othersScratch.getId());
        stray.setUserId(ME);
        stray.setRole("ADMIN");
        members.save(stray);

        taskService.createTask(normal.getId(), draft("正式项目的事项", today.plusDays(1)), ME);
        taskService.createTask(myScratch.getId(), draft("临时项目的事项", today.plusDays(1)), ME);
        taskService.createTask(othersScratch.getId(), draft("别人临时项目的事项", today.plusDays(1)), OTHER);
        taskService.createTask(myAssistant.getId(), draft("助理工作区的事项", today.plusDays(1)), ME);
        taskService.createTask(myLooseFiles.getId(), draft("独立文件的事项", today.plusDays(20)), ME);
    }

    private Project persistProject(Long userId, String type, String name) {
        Project p = new Project();
        p.setName(name);
        p.setProjectType(type);
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(userId);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(p.getCreatedAt());
        return projects.save(p);
    }

    /** 提前一天提醒（1440 分钟），同新建 DEADLINE 的默认值。 */
    private static ProjectTaskService.TaskDraft draft(String title, LocalDate due) {
        return new ProjectTaskService.TaskDraft(title, due, null, "DEADLINE", null, null, null, 1440, null);
    }

    private static List<Object> titles(List<Map<String, Object>> tasks) {
        return tasks.stream().map(t -> t.get("title")).toList();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> data(Map<String, Object> body) {
        return (Map<String, Object>) body.get("data");
    }

    @Test
    @DisplayName("我的待办（/api/calendar 不带区间）：临时项目的事项与正式项目的一样出现")
    void myTodosIncludeTemporaryProjectTasks() {
        List<Map<String, Object>> tasks = taskService.listForUser(ME, null, null);

        assertTrue(titles(tasks).contains("正式项目的事项"), tasks.toString());
        assertTrue(titles(tasks).contains("临时项目的事项"), tasks.toString());
        Map<String, Object> scratch = tasks.stream().filter(t -> "临时项目的事项".equals(t.get("title"))).findFirst().orElseThrow();
        assertEquals(myScratch.getId(), scratch.get("projectId"));
        assertEquals(myScratch.getName(), scratch.get("projectName"));
        assertTrue(titles(tasks).contains("独立文件的事项"), tasks.toString());
        // 别人的临时项目、助理工作区不进来
        assertFalse(titles(tasks).contains("别人临时项目的事项"), tasks.toString());
        assertFalse(titles(tasks).contains("助理工作区的事项"), tasks.toString());
    }

    @Test
    @DisplayName("日程（GET /api/calendar 与 /summary）：临时项目的事项在可见区间里，计数也算上")
    void calendarIncludesTemporaryProjectTasks() {
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("sess")).thenReturn(ME);

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> tasks = (List<Map<String, Object>>) data(calendar.list(today, today.plusDays(6), "sess").getBody()).get("tasks");
            assertTrue(titles(tasks).contains("临时项目的事项"), tasks.toString());
            assertTrue(titles(tasks).contains("正式项目的事项"), tasks.toString());
            assertFalse(titles(tasks).contains("别人临时项目的事项"), tasks.toString());
            assertFalse(titles(tasks).contains("助理工作区的事项"), tasks.toString());

            Map<String, Object> summary = data(calendar.summary("sess").getBody());
            assertEquals(2, summary.get("week"), summary.toString());
        }
    }

    @Test
    @DisplayName("提醒（taskReminders 拉 [今天-30, 今天+14]）：临时项目的事项带着 remindBefore 到场")
    void remindersReceiveTemporaryProjectTasks() {
        List<Map<String, Object>> window = taskService.listForUser(ME, today.minusDays(30), today.plusDays(14));

        Map<String, Object> scratch = window.stream().filter(t -> "临时项目的事项".equals(t.get("title"))).findFirst().orElse(null);
        assertTrue(scratch != null, window.toString());
        assertEquals(1440, scratch.get("remindBefore"));
        assertEquals(today.plusDays(1), scratch.get("dueDate"));
        assertFalse(titles(window).contains("别人临时项目的事项"), window.toString());
    }

    @Test
    @DisplayName("项目列表（/api/projects/my 与 getUserProjects）仍不显示临时项目与助理工作区")
    void projectListStillHidesTemporaryProject() {
        List<Long> listed = projectService.getUserProjects(ME).stream().map(Project::getId).toList();
        assertEquals(List.of(normal.getId()), listed);

        List<Long> cards = projectService.getUserProjectCardDTOs(ME).stream().map(ProjectCardDTO::getId).toList();
        assertEquals(List.of(normal.getId()), cards);
    }
}
