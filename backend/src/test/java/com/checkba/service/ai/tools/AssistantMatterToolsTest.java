// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.tools;

import com.checkba.controller.AssignmentController;
import com.checkba.controller.AuthController;
import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.LangText;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ProjectService;
import com.checkba.service.ai.AgentInboxService;
import com.checkba.service.ai.ClientCapabilityService;
import com.checkba.service.ai.PluginService;
import com.checkba.service.ai.SseEmitterService;
import com.checkba.service.ai.ToolRegistry;
import com.checkba.service.ai.context.ProjectContextHolder;
import com.checkba.service.assignment.AssignmentConfirmation;
import com.checkba.service.assignment.AssignmentCost;
import com.checkba.service.assignment.AssignmentService;
import com.checkba.service.assistant.AssignmentTargets;
import com.checkba.service.assistant.AssistantChatPolicy;
import com.checkba.service.assistant.AssistantService;
import com.checkba.service.file.ProjectFileTextExtractor;
import com.checkba.service.task.ProjectTaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** 助理对话的专用工具与交办归属（dev-board#2588 S2）：真库、真权限、真注册表，经 ToolRegistry.execute 走。 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:assistant-tools-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AssistantMatterToolsTest {

    @Autowired UserAssistantRepository assistantRows;
    @Autowired UserAssistantMatterRepository matterRows;
    @Autowired UserAssistantMemoryRepository memoryRows;
    @Autowired AssistantAssignmentRepository assignmentRows;
    @Autowired AssistantAssignmentRunRepository runs;
    @Autowired AssistantAssignmentSeenFileRepository seen;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository projectMembers;
    @Autowired ProjectFileRepository files;
    @Autowired ProjectTaskRepository taskRows;
    @Autowired ProjectTaskFileRepository taskFiles;
    @Autowired TokenUsageRepository usage;
    @Autowired UserRepository users;
    @Autowired PlatformTransactionManager transactions;

    ProjectFileTextExtractor extractor;
    AssistantService assistants;
    AssignmentService assignmentService;
    AssignmentTools assignmentTools;
    AssignmentTargets targets;
    ToolRegistry registry;
    TaskTools taskTools;
    /** 工具看到的文件表：照转真库，单个用例可以让它出错。 */
    ProjectFileRepository listed;
    Long alice;
    Long bob;
    Long covered;
    Long uncovered;
    UserAssistant assistant;

    @BeforeEach
    void setUp() throws Exception {
        LangText.reset();
        ProjectService projectService = spy(new ProjectService(projects, projectMembers, users, files, null, null, null, null,
                null, null, null, null, null, mock(org.springframework.context.ApplicationEventPublisher.class)));
        doAnswer(i -> { projects.deleteById(i.getArgument(0)); return null; }).when(projectService).deleteAssistantWorkspace(any());
        ProjectMemberService members = mock(ProjectMemberService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(members, "projectRepository", projects);
        ReflectionTestUtils.setField(members, "projectMemberRepository", projectMembers);
        ReflectionTestUtils.setField(members, "userRepository", users);
        AssignmentCost cost = spy(new AssignmentCost(runs, usage, null, null, null));
        doNothing().when(cost).refreshRecentAsync();
        assignmentService = new AssignmentService(assignmentRows, runs, members, projects, files, seen, cost);
        assistants = new AssistantService(assistantRows, matterRows, memoryRows, assignmentRows, runs, projects, users,
                projectService, assignmentService, cost, transactions);
        assistants.setChats(mock(com.checkba.service.assistant.AssistantChats.class));
        assignmentService.setAssistants(assistants);
        AssistantChatPolicy policy = new AssistantChatPolicy(assistants, projects, runs, assignmentRows, true);
        targets = new AssignmentTargets(policy, assistants, projects);

        extractor = mock(ProjectFileTextExtractor.class);
        when(extractor.extractText(any())).thenAnswer(inv -> "正文：" + inv.getArgument(0, ProjectFile.class).getName());
        FileTools fileTools = new FileTools(mock(ProjectFileService.class), files, null, null, null, null, null, null, extractor);
        fileTools.setFileAccess(new com.checkba.service.ProjectFileAccessService(members, users, files));
        fileTools.setProjectService(projectService);
        ProjectTaskService tasks = new ProjectTaskService(taskRows, files, taskFiles, users, members, projectService);
        ProjectAiMessageService messages = mock(ProjectAiMessageService.class);
        ClientCapabilityService capabilities = new ClientCapabilityService();
        assignmentTools = new AssignmentTools(assignmentService, messages, mock(SseEmitterService.class), true);
        assignmentTools.setProjects(projects);
        assignmentTools.setTargets(targets);
        listed = mock(ProjectFileRepository.class, org.mockito.AdditionalAnswers.delegatesTo(files));
        taskTools = new TaskTools(tasks);
        taskTools.messages = messages;
        taskTools.assignments = assignmentService;
        when(messages.conversationScopeOf("run-conv")).thenReturn(com.checkba.service.ai.ConversationIssuanceService.ASSIGNMENT_SCOPE);
        taskTools.recentFileRows = listed;
        taskTools.clientCapabilities = capabilities;
        taskTools.fileAccess = new com.checkba.service.ProjectFileAccessService(members, users, files);
        AssistantMatterTools matterTools = new AssistantMatterTools(policy, assistants, listed, fileTools, tasks, messages, capabilities, true);
        // 桌面：按电脑的时区，与用例里的 LocalDateTime.now() 一致
        taskTools.userClock = matterTools.userClock = new com.checkba.service.UserClock(true, "cn");
        registry = new ToolRegistry(List.of(fileTools, taskTools, assignmentTools, matterTools),
                new PluginService(), capabilities);
        registry.setAssistantChatPolicy(policy);
        registry.init();

        alice = user("LAWYER");
        bob = user("LAWYER");
        covered = project(alice, "LITIGATION", "张三案");
        uncovered = project(alice, "LITIGATION", "李四案");
        assistant = assistants.create(alice, "诉讼助理", null, null, "简短", false, List.of(covered));
    }

    @AfterEach
    void tearDown() {
        seen.deleteAll();
        runs.deleteAll();
        assignmentRows.deleteAll();
        memoryRows.deleteAll();
        matterRows.deleteAll();
        assistantRows.deleteAll();
        taskFiles.deleteAll();
        taskRows.deleteAll();
        files.deleteAll();
        projectMembers.deleteAll();
        projects.deleteAll();
        users.deleteAll();
        ProjectContextHolder.clear();
        LangText.reset();
    }

    Long user(String role) {
        User u = new User();
        u.setUsername("tools-" + UUID.randomUUID());
        u.setDisplayName("Test");
        u.setPassword("test-only");
        u.setRole(role);
        return users.save(u).getId();
    }

    Long project(Long owner, String type, String name) {
        Project p = new Project();
        p.setName(name);
        p.setProjectType(type);
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(owner);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(p.getCreatedAt());
        return projects.save(p).getId();
    }

    void member(Long projectId, Long userId, String role) {
        ProjectMember m = new ProjectMember();
        m.setProjectId(projectId);
        m.setUserId(userId);
        m.setRole(role);
        projectMembers.save(m);
    }

    Long file(Long projectId, Long parent, String name, boolean folder) {
        ProjectFile f = new ProjectFile();
        f.setProjectId(projectId);
        f.setParentId(parent);
        f.setIsFolder(folder);
        f.setName(name);
        f.setFileType(folder ? "folder" : "docx");
        f.setSortOrder(0);
        f.setUserId(alice);
        f.setUid(UUID.randomUUID().toString());
        f.setCreatedAt(LocalDateTime.now());
        f.setUpdatedAt(LocalDateTime.of(2026, 12, 1, 9, 0));
        f.setIsDeleted(false);
        return files.save(f).getId();
    }

    /** 在助理对话里调一个工具。 */
    String call(String tool, String args) {
        return call(tool, args, assistant.getHomeProjectId(), alice);
    }

    /** 给模型的那一份：结果 + 工具只写给模型看的（ToolContext.modelNote）；律师看得到的只有结果，见 {@link #visible}。 */
    String call(String tool, String args, Long projectId, Long userId) {
        StringBuilder note = new StringBuilder();
        String out = registry.execute(tool, args, new ToolContext(projectId, "conv-1", userId, "m", List.of(), null, null, null, null, null, null, null, null, note::append)).output() + note;
        assertNull(ProjectContextHolder.getProjectId(), "nothing of this call is left on the thread");
        assertTrue(ProjectContextHolder.mayReadProject(uncovered), "the read limit is lifted with it");
        return out;
    }

    String visible(String tool, String args) {
        return registry.execute(tool, args, new ToolContext(assistant.getHomeProjectId(), "conv-1", alice, "m")).output();
    }

    // ---------------------------------------------------------------- looking at matters

    @Test
    void readsTheMattersItLooksAfter() {
        Long folder = file(covered, null, "证据", true);
        Long exhibit = file(covered, folder, "合同.docx", false);
        file(covered, null, "起诉状.docx", false);
        ProjectTask t = new ProjectTask();
        t.setUid(UUID.randomUUID().toString());
        t.setProjectId(covered);
        t.setTitle("开庭");
        t.setDueDate(LocalDate.of(2027, 1, 15));
        t.setStatus("OPEN");
        t.setSource("user");
        t.setUserId(alice);
        t.setType("HEARING");
        t.setPriority("NORMAL");
        t = taskRows.save(t);

        String matters = call("list_matters", "{}");
        assertTrue(matters.contains("matterId=" + covered + "，张三案，文件 2 份") && !matters.contains("李四案"), matters);
        String list = call("list_matter_files", "{\"matterId\":" + covered + "}");
        assertTrue(list.contains("文件（共 2 份）") && list.contains("fileId=" + exhibit + "，证据/合同.docx，更新于 2026-12-01"), list);
        String inFolder = call("list_matter_files", "{\"matterId\":" + covered + ",\"folder\":\"/证据/\"}");
        assertTrue(inFolder.contains("合同.docx") && !inFolder.contains("起诉状"), inFolder);
        assertEquals("[文件 合同.docx]\n正文：合同.docx", call("read_matter_file", "{\"matterId\":" + covered + ",\"fileId\":" + exhibit + "}"));
        String schedule = call("list_matter_tasks", "{\"matterId\":" + covered + "}");
        assertTrue(schedule.contains("id=" + t.getId() + " | 开庭 | 2027-01-15 周五 | 未完成"), schedule);
    }

    @Test
    void aLongMatterListIsPagedAndCoversEveryFileOnce() {
        for (int i = 0; i < 205; i++) file(covered, null, "f" + i + ".docx", false);
        String first = call("list_matter_files", "{\"matterId\":" + covered + "}");
        assertTrue(first.endsWith("还有 5 份没有列出，nextOffset=200"), first.substring(first.length() - 60));
        String second = call("list_matter_files", "{\"matterId\":" + covered + ",\"offset\":200}");
        Set<String> ids = new HashSet<>();
        var m = java.util.regex.Pattern.compile("fileId=(\\d+)").matcher(first + second);
        while (m.find()) assertTrue(ids.add(m.group(1)));
        assertEquals(205, ids.size());
    }

    /** 走查：问「这周有哪些日期」时没看刚进来的传票。近期文件要一次就拿得到。 */
    @Test
    void recentFilesCanBeListedFirstOrOnTheirOwn() {
        LocalDateTime now = LocalDateTime.now();
        Map<String, Integer> days = new LinkedHashMap<>();
        days.put("旧合同.docx", 400);
        days.put("传票.docx", 1);
        days.put("上月来函.docx", 30);
        days.put("举证通知.docx", 5);
        days.forEach((name, ago) -> {
            ProjectFile f = files.findById(file(covered, null, name, false)).orElseThrow();
            f.setCreatedAt(now.minusDays(ago));
            f.setUpdatedAt(name.startsWith("举证") ? now.minusYears(1) : now.minusDays(ago));   // 导入的文件带着原来的更新时间
            files.save(f);
        });
        assertEquals(List.of("传票", "举证通知", "上月来函", "旧合同"), names(call("list_matter_files", "{\"matterId\":" + covered + ",\"newestFirst\":true}")));
        String recent = call("list_matter_files", "{\"matterId\":" + covered + ",\"recentDays\":14}");
        assertEquals(List.of("传票", "举证通知"), names(recent));
        assertTrue(recent.startsWith("文件（共 2 份）") && recent.contains("举证通知.docx，进来或更新于 " + now.minusDays(5).toLocalDate()), recent);
        assertEquals(List.of("旧合同", "传票", "上月来函", "举证通知"), names(call("list_matter_files", "{\"matterId\":" + covered + "}")), "as before without them");
        assertEquals(4, names(call("list_matter_files", "{\"matterId\":" + covered + ",\"recentDays\":0}")).size());
        files.findAll().stream().filter(f -> f.getName().startsWith("传票") || f.getName().startsWith("举证")).forEach(files::delete);
        String none = call("list_matter_files", "{\"matterId\":" + covered + ",\"recentDays\":14}");
        assertTrue(none.startsWith("最近 14 天没有新进或更新的文件；更早的没有列出"), none);
        assertEquals("这个案件的日程里没有登记日期或任务。\n这个案件的文件里可能还有日程以外的日期。最近 14 天没有新进或更新的文件，更早的没有列出。",
                call("list_matter_tasks", "{\"matterId\":" + covered + "}"));

        for (int i = 0; i < 205; i++) file(covered, null, "f" + i + ".docx", false);
        String first = call("list_matter_files", "{\"matterId\":" + covered + ",\"recentDays\":14}");
        assertTrue(first.endsWith("还有 5 份没有列出，nextOffset=200"), first.substring(first.length() - 60));
        Set<String> all = new HashSet<>(names(first));
        all.addAll(names(call("list_matter_files", "{\"matterId\":" + covered + ",\"recentDays\":14,\"offset\":200}")));
        assertEquals(205, all.size());
    }

    /** 真实模型复验（dev-board#2588）：日程里有一条时模型就不看文件了。有没有日程都点名最近进来的文件。 */
    @Test
    void theScheduleAlwaysNamesTheRecentFiles() {
        LocalDateTime now = LocalDateTime.now();
        Long folder = file(covered, null, "法院", true);
        for (int i = 0; i < 10; i++) {
            ProjectFile f = files.findById(file(covered, i == 0 ? folder : null, "来件" + i + ".docx", false)).orElseThrow();
            f.setCreatedAt(now.minusDays(i));
            f.setUpdatedAt(now.minusYears(1));
            files.save(f);
        }
        ProjectFile old = files.findById(file(covered, null, "旧合同.docx", false)).orElseThrow();
        old.setCreatedAt(now.minusDays(15));
        old.setUpdatedAt(now.minusDays(15));
        files.save(old);
        String empty = call("list_matter_tasks", "{\"matterId\":" + covered + "}");
        ProjectTask t = new ProjectTask();
        t.setProjectId(covered);
        t.setTitle("核对明细");
        t.setUid(java.util.UUID.randomUUID().toString());
        t.setDueDate(LocalDate.now());
        t.setStatus("OPEN");
        t.setSource("user");
        t.setUserId(alice);
        t.setType("TODO");
        t.setPriority("NORMAL");
        taskRows.save(t);
        String withOne = call("list_matter_tasks", "{\"matterId\":" + covered + "}");
        assertTrue(empty.startsWith("这个案件的日程里没有登记日期或任务。") && withOne.startsWith("日程与任务（共 1 项）："), withOne);
        for (String out : List.of(empty, withOne)) {
            assertTrue(out.contains("最近 14 天进来或更新的文件（共 10 份，列出其中 8 份）："), out);
            assertEquals(List.of("法院/来件0", "来件1", "来件2", "来件3", "来件4", "来件5", "来件6", "来件7"), names(out));
            assertTrue(out.contains("，法院/来件0.docx，进来或更新于 " + now.toLocalDate()), out);
            assertTrue(out.endsWith("问到日期时，这些文件还没读就不能说没有别的期限；没有列出的 2 份也算在内，用 list_matter_files（recentDays=14）可以看到。"), out);
        }
        taskRows.deleteAll();
        String en = com.checkba.service.AppLanguageScope.call("en-US", () -> call("list_matter_tasks", "{\"matterId\":" + covered + "}"));
        assertTrue(en.contains("(10, 8 listed)") && en.endsWith("That includes the 2 not listed; list_matter_files (recentDays=14) shows them.") && en.contains(", came in or updated " + now.toLocalDate()), en);
        assertFalse(en.replaceAll("[^ ]*来件\\d\\.docx", "").codePoints().anyMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN), en);
    }

    /** 律师在过程卡里看到、也会落库的那一份：文件名与日期；没有内部编号、写给 AI 的话、过两天就不对的「今天」。 */
    @Test
    void theVisibleScheduleHasNoIdsOrInstructions() {
        file(covered, null, "开庭传票.docx", false);
        ProjectTask t = new ProjectTask();
        t.setUid(UUID.randomUUID().toString());
        t.setProjectId(covered);
        t.setTitle("核对明细");
        t.setDueDate(LocalDate.now());
        t.setStatus("OPEN");
        t.setSource("user");
        t.setUserId(alice);
        t.setType("TODO");
        t.setPriority("NORMAL");
        taskRows.save(t);
        String args = "{\"matterId\":" + covered + "}", out = visible("list_matter_tasks", args), copy = call("list_matter_tasks", args);
        assertTrue(out.contains("这个案件的文件里可能还有日程以外的日期。最近 14 天进来或更新的文件（共 1 份）：\n- 开庭传票.docx，进来或更新于 "), out);
        assertFalse(out.contains("fileId") || out.contains("还没读") || out.contains("今天") || out.contains("本周") || out.contains("系统说明"), out);
        assertTrue(copy.startsWith(out) && copy.contains("今天，本周") && copy.contains("- fileId=") && copy.contains("还没读就不能说没有别的期限"), copy);
    }

    /** 一次导入一批扫描件，时间几乎相同：传票排在前面，没列出的也写明算在内、去哪里看。 */
    @Test
    void aSummonsIsNamedEvenWhenManyFilesCameInTogether() {
        LocalDateTime now = LocalDateTime.now().minusHours(1);
        List<String> in = new ArrayList<>(List.of("开庭传票.pdf", "Hearing_Notice.pdf"));
        for (int i = 0; i < 9; i++) in.add("扫描件" + i + ".pdf");
        in.add("Newsletter.pdf");
        for (Long project : List.of(covered, uncovered)) {
            for (int i = 0; i < in.size(); i++) {
                ProjectFile f = files.findById(file(project, null, in.get(i), false)).orElseThrow();
                f.setCreatedAt(now.plusNanos(i * 1_000_000L));
                files.save(f);
            }
        }
        String matter = call("list_matter_tasks", "{\"matterId\":" + covered + "}");
        String here = taskList(null, covered), named = taskList("李四案", covered);
        for (String out : List.of(matter, here, named)) {
            assertEquals(List.of("Hearing_Notice.pdf", "开庭传票.pdf", "Newsletter.pdf", "扫描件8.pdf", "扫描件7.pdf", "扫描件6.pdf", "扫描件5.pdf", "扫描件4.pdf"),
                    out.lines().filter(l -> l.startsWith("- fileId=")).map(l -> l.split("，")[1]).toList(), out);
            assertTrue(out.contains("没有列出的 4 份也算在内"), out);
        }
        assertTrue(matter.endsWith("用 list_matter_files（recentDays=14）可以看到。"), matter);
        assertTrue(here.endsWith("用 doc_list_project_files 可以看到。"), here);
        assertTrue(named.endsWith("用 search_project_files（scope=all，按文件名片段）可以找到。"), named);
    }

    /** 点名别的项目时列那个项目的文件，不是当前项目的；自己在那个项目里只是客户时一份也不列。 */
    @Test
    void taskListNamesTheFilesOfTheProjectAskedAboutButNoneToItsClient() {
        file(covered, null, "张三来件.docx", false);
        file(uncovered, null, "李四来件.docx", false);
        String named = taskList("李四案", covered);
        assertTrue(named.contains("李四来件") && !named.contains("张三来件") && !named.contains("只列当前项目的文件"), named);
        String here = taskList(null, covered);
        assertTrue(here.contains("张三来件") && !here.contains("李四来件") && here.contains("只列当前项目的文件"), here);

        Long bobs = project(bob, "LITIGATION", "鲍勃项目");
        member(bobs, alice, "CLIENT");
        ProjectFile secret = files.findById(file(bobs, null, "内部策略备忘.docx", false)).orElseThrow();
        secret.setUserId(bob);
        secret.setClientVisible(false);
        files.save(secret);
        ProjectFile shared = files.findById(file(bobs, null, "给客户的函.docx", false)).orElseThrow();
        shared.setClientVisible(true);
        files.save(shared);
        assertEquals("项目「鲍勃项目」在该区间内暂无日程任务。", taskList("鲍勃项目", covered));
    }

    /** 独立文件、随手工作区里的文件可能分属不同的客户，不当作「这个案件的文件」（助理对话里本来就用不了 task_list）。 */
    @Test
    void taskListNamesNoFilesOfAHiddenWorkspace() {
        assertAll(java.util.stream.Stream.of(Project.LOOSE_FILES, Project.SCRATCH).map(type -> () -> {
            Long hidden = project(alice, type, "隐藏");
            file(hidden, null, "别家传票.docx", false);
            assertEquals("你可访问的项目在该区间内暂无日程任务。", taskList(null, hidden), type);
        }));
    }

    /** 近期文件只是附带的：查不出来时照样返回日程，日志里不带文件名。 */
    @Test
    void aFailedFileQueryDoesNotLoseTheSchedule() {
        doThrow(new IllegalStateException("开庭传票.pdf")).when(listed).findByProjectIdAndIsDeletedFalseOrderBySortOrderAsc(any());
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(RecentFiles.class);
        var logged = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        logged.start();
        logger.addAppender(logged);
        try {
            assertEquals("这个案件的日程里没有登记日期或任务。", call("list_matter_tasks", "{\"matterId\":" + covered + "}"));
            assertEquals("你可访问的项目在该区间内暂无日程任务。", taskList(null, covered));
        } finally {
            logger.detachAppender(logged);
        }
        assertEquals(2, logged.list.size());
        for (var e : logged.list) {
            assertEquals(ch.qos.logback.classic.Level.WARN, e.getLevel());
            assertTrue(!e.getFormattedMessage().contains("传票") && e.getThrowableProxy() == null, e.getFormattedMessage());
        }
    }

    /** 普通对话的一轮里调 task_list。 */
    private String taskList(String project, Long projectId) {
        StringBuilder note = new StringBuilder();
        return registry.execute("task_list", project == null ? "{}" : "{\"project\":\"" + project + "\"}",
                new ToolContext(projectId, "conv-2", alice, "m", List.of(), null, "run-1", null, null, null, null, null, null, note::append)).output() + note;
    }

    /** 带了文件夹时，「没有近期文件」只说这个文件夹；文件夹写错了如实说找不到。 */
    @Test
    void nothingRecentInAFolderIsNotSaidOfTheWholeMatter() {
        Long evidence = file(covered, null, "证据", true);
        ProjectFile old = files.findById(file(covered, evidence, "旧合同.docx", false)).orElseThrow();
        old.setCreatedAt(LocalDateTime.now().minusDays(400));
        old.setUpdatedAt(old.getCreatedAt());
        files.save(old);
        file(covered, null, "传票.docx", false);
        file(covered, null, "空的", true);
        String args = "{\"matterId\":" + covered + ",\"folder\":\"%s\"%s}";
        String none = call("list_matter_files", args.formatted("证据", ",\"recentDays\":14"));
        assertTrue(none.startsWith("在〈证据〉里，最近 14 天没有新进或更新的文件") && none.contains("去掉 folder 可以看整个案件"), none);
        for (String recent : List.of(",\"recentDays\":14", "")) {
            String wrong = call("list_matter_files", args.formatted("证剧", recent));
            assertTrue(wrong.startsWith("Error: 这个案件里找不到文件夹〈证剧〉"), wrong);
        }
        assertEquals("这个文件夹里没有文件。", call("list_matter_files", args.formatted("空的", "")));
        assertEquals(List.of("传票"), names(call("list_matter_files", "{\"matterId\":" + covered + ",\"recentDays\":14}")));
    }

    /** 案件多时要挑「最近有新文件的几个」：列案件时就给出日期，不必逐个去列。 */
    @Test
    void theMatterListSaysWhenTheLatestFileCameIn() {
        assertFalse(call("list_matters", "{}").contains("最近一份文件"), "no files yet");
        ProjectFile f = files.findById(file(covered, null, "传票.docx", false)).orElseThrow();
        f.setCreatedAt(LocalDateTime.of(2026, 12, 20, 9, 0));
        files.save(f);
        String matters = call("list_matters", "{}");
        assertTrue(matters.contains("文件 1 份") && matters.contains("，最近一份文件进来或更新于 2026-12-20"), matters);
    }

    private static List<String> names(String list) {
        List<String> out = new ArrayList<>();
        var m = java.util.regex.Pattern.compile("fileId=\\d+，(.+?)\\.docx").matcher(list);
        while (m.find()) out.add(m.group(1));
        return out;
    }

    @Test
    void refusesEverythingOutsideItsScope() throws Exception {
        Long bobs = project(bob, "LITIGATION", "王五案");
        Long asClient = project(bob, "LITIGATION", "客户案");
        member(asClient, alice, "CLIENT");
        Long scratch = project(alice, Project.SCRATCH, "随手");
        Long loose = project(alice, Project.LOOSE_FILES, "散件");
        // 名单里硬塞进去也不行：每次都现查权限与项目类型
        for (Long id : List.of(bobs, asClient, scratch, loose)) {
            UserAssistantMatter row = new UserAssistantMatter();
            row.setAssistantId(assistant.getId());
            row.setProjectId(id);
            row.setCreatedAt(LocalDateTime.now());
            matterRows.save(row);
        }
        for (Long id : List.of(uncovered, bobs, asClient, scratch, loose, assistant.getHomeProjectId(), 999_999L)) {
            Long f = file(id, null, "秘密.docx", false);
            for (String[] c : new String[][]{{"list_matter_files", ""}, {"list_matter_tasks", ""}, {"read_matter_file", ",\"fileId\":" + f}}) {
                String out = call(c[0], "{\"matterId\":" + id + c[1] + "}");
                assertEquals("Error: 这个案件不在你负责的范围里，看不了。", out, c[0] + " " + id);
            }
            // 报一个负责的案件、点别的案件的文件：也不行
            assertEquals("Error: 这个案件里没有这份文件。",
                    call("read_matter_file", "{\"matterId\":" + covered + ",\"fileId\":" + f + "}"));
        }
        assertEquals("Error: 这个案件不在你负责的范围里，看不了。", call("list_matter_files", "{}"));
        verify(extractor, never()).extractText(any());
    }

    @Test
    void losingAccessOrScopeTakesEffectOnTheNextCall() {
        Long shared = project(bob, "LITIGATION", "合办案");
        member(shared, alice, "MEMBER");
        assistants.setMatters(alice, assistant.getId(), false, List.of(covered, shared));
        Long f = file(shared, null, "合同.docx", false);
        String args = "{\"matterId\":" + shared + ",\"fileId\":" + f + "}";
        assertTrue(call("read_matter_file", args).contains("正文"));
        projectMembers.deleteAll();
        assertTrue(call("read_matter_file", args).startsWith("Error:"));
        assistants.setMatters(alice, assistant.getId(), false, List.of());
        assertTrue(call("list_matter_files", "{\"matterId\":" + covered + "}").startsWith("Error:"));
    }

    @Test
    void theOrdinaryReadersCannotReachPastTheScopeEither() {
        Long inScope = file(covered, null, "合同甲.docx", false);
        Long outside = file(uncovered, null, "合同乙.docx", false);
        assertTrue(call("extract_file_text", "{\"fileId\":" + inScope + "}").contains("正文"));
        assertTrue(call("extract_file_text", "{\"fileId\":" + outside + "}").startsWith("Error:"));
        String found = call("search_project_files", "{\"fileNamePattern\":\"合同\",\"scope\":\"all\"}");
        assertTrue(found.contains("合同甲") && !found.contains("合同乙"), found);
        // 案件对话照旧：按本人权限跨项目只读（dev-board#1479）
        assertTrue(call("extract_file_text", "{\"fileId\":" + outside + "}", covered, alice).contains("正文"));
    }

    @Test
    void theContextStaysOnTheChatAndIsClearedEvenWhenReadingThrows() throws Exception {
        Long f = file(covered, null, "坏.docx", false);
        List<String> during = new ArrayList<>();
        doAnswer(inv -> {
            during.add(ProjectContextHolder.getProjectId());
            throw new IllegalStateException("boom");
        }).when(extractor).extractText(any());
        String out = call("read_matter_file", "{\"matterId\":" + covered + ",\"fileId\":" + f + "}");
        assertTrue(out.startsWith("Error"), out);
        assertEquals(List.of(String.valueOf(assistant.getHomeProjectId())), during);
    }

    @Test
    void onlyTheOwnersAssistantChatHasTheTools() {
        for (String tool : AssistantChatPolicy.ONLY_TOOLS) {
            if (!AssistantChatPolicy.ASSISTANT_CHAT_TOOLS.contains(tool)) continue;   // assistant_remember: refused by name, below
            String args = "{\"matterId\":" + covered + ",\"fileId\":1,\"text\":\"x\"}";
            assertEquals("Error: 只有在助理对话里才能这样做。", call(tool, args, covered, alice), tool);
            assertEquals("Error: 只有在助理对话里才能这样做。", call(tool, args, assistant.getHomeProjectId(), bob), tool);
        }
        assistants.delete(alice, assistant.getId());
        assertEquals("Error: 只有在助理对话里才能这样做。", call("list_matters", "{}"), "a deleted assistant");
        // 工作区随助理一起删了：对话的每个入口都先问对这个项目有没有读权限，没有这个项目就起不了一轮
        assertFalse(projects.existsById(assistant.getHomeProjectId()));
    }

    @Test
    void theScheduleOfAMatterCannotBeChangedFromHere() {
        String out = call("task_create", "{\"title\":\"开庭\",\"dueDate\":\"2027-01-15\",\"project\":\"张三案\",\"dateBasis\":\"USER_STATED\"}");
        assertEquals("Error: 助理对话里不能改案件的日程，只能查看负责的案件的日程。", out);
        assertTrue(call("task_list", "{}").startsWith("Error:"));
        assertEquals(0, taskRows.count());
    }

    @Test
    void aLongScheduleSaysWhatItLeftOut() {
        for (int i = 0; i < 203; i++) {
            ProjectTask t = new ProjectTask();
            t.setUid(UUID.randomUUID().toString());
            t.setProjectId(covered);
            t.setTitle("事项" + i);
            t.setDueDate(LocalDate.of(2027, 1, 1).plusDays(i));
            t.setStatus("OPEN");
            t.setSource("user");
            t.setUserId(alice);
            t.setType("HEARING");
            t.setPriority("NORMAL");
            taskRows.save(t);
        }
        String out = call("list_matter_tasks", "{\"matterId\":" + covered + "}");
        assertTrue(out.contains("共 203 项") && out.contains("事项202 ") && !out.contains("| 事项2 |"), out.substring(0, 200));
        assertTrue(out.contains("只列出日期最靠后的 200 项，更早的 3 项没有列出。\n这个案件的文件里可能还有"), out.substring(out.length() - 120));
    }

    @Test
    void aFailedScopeLookupLeavesNothingOnTheThread() {
        Long f = file(covered, null, "合同.docx", false);
        AssistantChatPolicy failing = mock(AssistantChatPolicy.class);
        when(failing.isAssistantWorkspace(any())).thenThrow(new IllegalStateException("db down"));
        when(failing.readableProjects(any(), any())).thenThrow(new IllegalStateException("db down"));
        registry.setAssistantChatPolicy(failing);
        // extract_file_text 在名单里：死在算可读范围那一步；task_list 不在：死在名单那一步
        for (String tool : List.of("extract_file_text", "task_list")) {
            String out = assertDoesNotThrow(() -> call(tool, "{\"fileId\":" + f + "}", covered, alice), tool);
            assertTrue(out.startsWith("Error: 暂时查不到这次对话能看哪些案件"), tool + out);
            assertNull(ProjectContextHolder.getUserId());
            assertNull(ToolContextHolder.get());
        }
    }

    // ---------------------------------------------------------------- remembering

    @Test
    void remembersOnceAndForgets() {
        String refused = call("assistant_remember", "{\"text\":\"催告函已发出\"}");
        assertTrue(refused.startsWith("Error: 助理对话里不能自己存记忆") && memoryRows.count() == 0, refused);
        // 程序照律师的原话存，走的是同一条写入路径
        AssistantChatPolicy policy = new AssistantChatPolicy(assistants, projects, runs, assignmentRows, true);
        for (String words : List.of("客户都用全称", "客户都用全称", "客户来访先发短信")) {
            assertEquals(words, policy.remember(assistant.getHomeProjectId(), alice, words, "conv-1"));
        }
        assertNull(policy.remember(covered, alice, "x", "conv-1"), "a matter chat has no assistant memory");
        List<UserAssistantMemory> rows = assistants.memories(assistant.getId());
        assertEquals(2, rows.size(), "the same text is kept once");
        assertTrue(rows.stream().allMatch(r -> Boolean.TRUE.equals(AssistantService.memoryView(r).get("fromChat"))));

        String several = call("assistant_forget", "{\"text\":\"客户\"}");
        assertTrue(several.startsWith("Error:") && several.contains("先发短信") && several.contains("全称"), several);
        assertEquals("已忘掉：客户来访先发短信", call("assistant_forget", "{\"text\":\"先发短信\"}"));
        assertEquals("已忘掉：客户都用全称", call("assistant_forget", "{\"memoryId\":" + rows.get(1).getId() + "}"));
        assertTrue(assistants.memories(assistant.getId()).isEmpty());
        assertEquals(0, memoryRows.count(), "the rows are gone, not marked");
        assertTrue(call("assistant_forget", "{\"text\":\"没有的\"}").startsWith("Error:"));
    }

    // ---------------------------------------------------------------- standing instructions

    static final String DRAFT = "\"title\":\"新文件摘要\",\"instruction\":\"先出摘要\",\"triggerType\":\"NEW_FILE\"";

    String create(String extra, Long projectId) {
        String args = "{" + DRAFT + extra + "}";
        AssignmentConfirmation.approve("conv-1", args);
        return call("create_assignment", args, projectId, alice);
    }

    @Test
    void aStandingInstructionFromTheAssistantChatLandsOnTheMatterUnderThisAssistant() {
        assertNull(assignmentTools.unavailableReason(assistant.getHomeProjectId(), alice, "conv-1"));
        assertTrue(create("", assistant.getHomeProjectId()).contains("还没说清是哪个案件"));
        assertTrue(create(",\"matterId\":\"甲\"", assistant.getHomeProjectId()).contains("不在你负责的范围里"));
        assertTrue(create(",\"matterId\":" + uncovered, assistant.getHomeProjectId()).contains("不在你负责的范围里"));
        assertEquals(0, assignmentRows.count());

        String ok = create(",\"matterId\":" + covered, assistant.getHomeProjectId());
        assertTrue(ok.endsWith("好，已交给" + assistant.getName() + "：新文件摘要。"), ok);
        AssistantAssignment a = assignmentRows.findAll().get(0);
        assertEquals(covered, a.getProjectId());
        assertEquals(assistant.getId(), a.getAssistantId(), "not the default one, which also covers this matter");
        assertEquals("conv-1", a.getSourceConversationId());
    }

    @Test
    void aMatterChatIsUnchangedAndGoesToTheResolvedAssistant() {
        assistants.ensureDefault(alice);
        String ok = create("", covered);
        assertTrue(ok.endsWith("好，已交给" + assistants.resolveForMatter(alice, covered).getName() + "：新文件摘要。"), ok);
        AssistantAssignment a = assignmentRows.findAll().get(0);
        assertEquals(covered, a.getProjectId());
        assertEquals(assistants.resolveForMatter(alice, covered).getId(), a.getAssistantId());
        assertTrue(create(",\"matterId\":" + uncovered, covered).startsWith("Error:"), "never lands on another matter from here");
        assertEquals(1, assignmentRows.count());
    }

    /** 确认卡「交给：…」与确认后的回话都用这个名字：默认助理没改过名就跟着当前语言，改过的原样。 */
    @Test
    void theCardNamesAnUntouchedDefaultAssistantInTheCurrentLanguage() {
        Long id = assistants.ensureDefault(alice).getId();
        java.util.function.Function<Long, List<String>> named = chat -> java.util.stream.Stream.of("zh-CN", "en-US").map(lang ->
                com.checkba.service.AppLanguageScope.call(lang, () -> targets.resolve("{" + DRAFT + (chat.equals(covered) ? "" : ",\"matterId\":" + covered) + "}", chat, alice).assistantName())).toList();
        Long home = assistantRows.findById(id).orElseThrow().getHomeProjectId();
        for (String stored : List.of("我的助理", "My assistant")) {
            assistants.update(alice, id, stored, null, null);
            assertEquals(List.of("我的助理", "My assistant"), named.apply(covered), "from the matter's chat");
            assertEquals(List.of("我的助理", "My assistant"), named.apply(home), "from its own chat");
        }
        assistants.update(alice, id, "小林", null, null);
        assertEquals(List.of("小林", "小林"), named.apply(covered));
        assertEquals(List.of("小林", "小林"), named.apply(home));
    }

    @Test
    void checkingBeforeTheCardCreatesNoAssistant() {
        Long bobs = project(bob, "LITIGATION", "王五案");
        long before = assistantRows.count();
        AssignmentTargets.Target t = targets.resolve("{" + DRAFT + "}", bobs, bob);
        assertNull(t.problem());
        assertNull(t.assistantName(), "no name to show yet");
        assertEquals(before, assistantRows.count());
        String args = "{" + DRAFT + "}";
        AssignmentConfirmation.approve("conv-1", args);
        assertTrue(call("create_assignment", args, bobs, bob).contains("交办已设好"));
        assertEquals(assistants.findForMatter(bob, bobs).orElseThrow().getId(), assignmentRows.findAll().get(0).getAssistantId(),
                "it is created once the lawyer confirmed");
    }

    @Test
    void theConfirmCardEndpointUsesTheSameTarget() {
        AgentInboxService inbox = mock(AgentInboxService.class);
        when(inbox.consumePendingCallByQuestionId(anyString(), any(), any(), anyString(), anyString(), any())).thenAnswer(inv -> {
            java.util.function.Function<AgentInboxService.PendingCall, Object> action = inv.getArgument(5);
            return action.apply(new AgentInboxService.PendingCall(AssignmentConfirmation.TOOL,
                    "{" + DRAFT + ",\"matterId\":" + inv.getArgument(3) + "}"));
        });
        SseEmitterService sse = mock(SseEmitterService.class);
        AssignmentController controller = new AssignmentController(assignmentService, mock(AssignmentCost.class));
        controller.setConfirmCardDeps(inbox, null, null, sse);
        controller.setTargets(targets);
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(alice);
            Map<String, Object> body = new HashMap<>(Map.of("conversationId", "conv-1", "projectId", assistant.getHomeProjectId(),
                    "questionId", String.valueOf(uncovered), "decision", "CONFIRM"));
            assertThrows(IllegalArgumentException.class, () -> controller.confirmCard(body, "s"));
            assertEquals(0, assignmentRows.count());
            body.put("questionId", String.valueOf(covered));
            @SuppressWarnings("unchecked")
            Map<String, Object> data = (Map<String, Object>) controller.confirmCard(body, "s").getBody().get("data");
            assertTrue(String.valueOf(data.get("reply")).equals("好，已交给" + assistant.getName() + "：新文件摘要。"), data.toString());
        }
        AssistantAssignment a = assignmentRows.findAll().get(0);
        assertEquals(List.of(covered, assistant.getId()), List.of(a.getProjectId(), a.getAssistantId()));
        verify(sse).send(eq("conv-1"), eq("client_action"), eq("{\"action\":\"assignment_changed\",\"projectId\":" + covered + "}"));
    }

    @Test
    void aRunFindsItsAssistantThroughItsStandingInstruction() {
        create(",\"matterId\":" + covered, assistant.getHomeProjectId());
        AssistantAssignment a = assignmentRows.findAll().get(0);
        AssistantAssignmentRun r = new AssistantAssignmentRun();
        r.setAssignmentId(a.getId());
        r.setProjectId(covered);
        r.setUserId(alice);
        r.setIdempotencyKey("k");
        r.setTriggerType(AssistantAssignment.NEW_FILE);
        r.setStatus(AssistantAssignmentRun.RUNNING);
        r.setQueuedAt(LocalDateTime.now());
        r.setConversationId("run-conv");
        runs.save(r);
        AssistantChatPolicy policy = new AssistantChatPolicy(assistants, projects, runs, assignmentRows, true);
        assertEquals(assistant.getId(), policy.assistantForRun("run-conv").orElseThrow().getId());
        assertTrue(policy.assistantForRun("other").isEmpty());
        assertEquals("诉讼助理", assignmentService.entryView(r).get("assistantName"));
    }

    // ---------------------------------------------------------------- 交办运行查本案的日程和待办

    ProjectTask dated(Long projectId, String title, String type) {
        ProjectTask t = new ProjectTask();
        t.setUid(UUID.randomUUID().toString());
        t.setProjectId(projectId);
        t.setTitle(title);
        t.setDueDate(LocalDate.of(2027, 1, 15));
        t.setStatus("OPEN");
        t.setSource("user");
        t.setUserId(alice);
        t.setType(type);
        t.setPriority("NORMAL");
        return taskRows.save(t);
    }

    /** 在交办运行的会话里（assignment 作用域）查日程。 */
    String inRun(String args, Long projectId, Long userId) {
        return registry.execute("task_list", args, new ToolContext(projectId, "run-conv", userId, "m")).output();
    }

    @Test
    void aRunThatNamesAnotherMatterGetsOnlyItsOwnMattersCalendarAndToDos() {
        dated(covered, "张三案开庭", "HEARING");
        dated(covered, "整理证据", "TODO");
        dated(uncovered, "李四案举证", "DEADLINE");
        String chat = call("task_list", "{\"project\":\"李四案\"}", covered, alice);
        assertTrue(chat.contains("李四案举证"), "an ordinary chat may ask about her other matter: " + chat);
        for (String args : List.of("{}", "{\"project\":\"李四案\"}", "{\"project\":\"" + uncovered + "\",\"projectId\":" + uncovered + "}",
                "{\"project\":\"李四案\",\"from\":\"2027-01-01\",\"to\":\"2027-01-31\"}")) {
            String out = inRun(args, covered, alice);
            assertTrue(out.contains("张三案开庭") && out.contains("整理证据") && out.contains("2027-01-15 周五"), args + " → " + out);
            assertFalse(out.contains("李四"), args + " → " + out);
        }
        taskRows.deleteAll(taskRows.findAll().stream().filter(t -> covered.equals(t.getProjectId())).toList());
        String none = inRun("{\"project\":\"李四案\"}", covered, alice);
        assertEquals("本案的日程和待办里没有登记任何事项。", none);
    }

    @Test
    void aRunReadsNoCalendarOnceItsCreatorCanNoLongerReadTheMatter() {
        dated(covered, "张三案开庭", "HEARING");
        member(covered, bob, "MEMBER");
        assertTrue(inRun("{}", covered, bob).contains("张三案开庭"));
        projectMembers.deleteAll();
        var refused = registry.execute("task_list", "{}", new ToolContext(covered, "run-conv", bob, "m"));
        assertFalse(refused.success(), "a refusal is recorded as not read, never as an empty calendar");
        assertEquals("错误：现在不能查看本案的日程和待办。", refused.output());
        member(covered, bob, "CLIENT");
        assertEquals("错误：现在不能查看本案的日程和待办。", inRun("{}", covered, bob), "a client member gets nothing either");
    }

    @Test
    void theLedgerKeepsTheDateRangeOfSuccessfulCalendarReadsOnly() {
        com.checkba.service.ai.FileReadLedger.arm("run-conv");
        try {
            inRun("{\"from\":\"2026-12-22\",\"to\":\"2026-12-28\"}", covered, alice);
            inRun("{\"from\":\"2027-01-01\"}", covered, bob);   // no access: not a read
            inRun("{\"from\":\"soon\"}", covered, alice);       // not a date: not a read
            assertEquals(Set.of(new com.checkba.service.ai.FileReadLedger.DateRange(LocalDate.of(2026, 12, 22), LocalDate.of(2026, 12, 28))),
                    com.checkba.service.ai.FileReadLedger.of("run-conv").scheduleRanges());
        } finally {
            com.checkba.service.ai.FileReadLedger.forget("run-conv");
        }
    }

    @Test
    void aFailedCalendarReadInARunIsAnErrorNotAnEmptyCalendar() {
        ProjectTaskService broken = mock(ProjectTaskService.class);
        when(broken.listByProjectFor(any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("db down"));
        TaskTools tools = new TaskTools(broken);
        tools.messages = taskTools.messages;
        tools.assignments = assignmentService;
        ToolRegistry failing = new ToolRegistry(List.of(tools), new PluginService(), new ClientCapabilityService());
        failing.init();
        var out = failing.execute("task_list", "{}", new ToolContext(covered, "run-conv", alice, "m"));
        assertFalse(out.success());
        assertEquals("错误：本案的日程和待办读取出错，这次没有查到。", out.output());
    }
}
