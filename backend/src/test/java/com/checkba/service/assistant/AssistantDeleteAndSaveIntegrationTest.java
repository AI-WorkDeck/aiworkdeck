// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assistant;

import com.checkba.exception.ProjectDeletedException;
import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectService;
import com.checkba.service.ai.AgentRunStateService;
import com.checkba.service.ai.TodoListService;
import com.checkba.storage.ProjectStorageResolver;
import com.checkba.storage.StorageServiceFactory;
import com.checkba.version.WorkSessionService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 删助理与存到案件（dev-board#2588）：真库、真磁盘、真服务，不替换任何一步；版本服务只是旁听。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:assistant-delete-save;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.local-mode=true"
})
@ActiveProfiles("desktop")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class AssistantDeleteAndSaveIntegrationTest {
    /** 出现在这个助理留下的每一处内容里；删完以后整个库里都不该再有。 */
    private static final String MARKER = "marker-qilin-0453";

    @DynamicPropertySource
    static void freshStorage(DynamicPropertyRegistry properties) throws Exception {
        Path root = Files.createTempDirectory("awd-assistant-delete-save-");
        properties.add("storage.local.root-path", root::toString);
    }

    @Autowired AssistantService assistants;
    @Autowired AssistantFiles assistantFiles;
    @Autowired AgentRunStateService runStates;
    @Autowired TodoListService todoLists;
    @Autowired ProjectAiMessageRepository messageRows;
    @Autowired ProjectService projectService;
    @Autowired ProjectAiMessageService messages;
    @Autowired UserAssistantRepository assistantRows;
    @Autowired UserAssistantMatterRepository matterRows;
    @Autowired UserAssistantMemoryRepository memoryRows;
    @Autowired AssistantAssignmentRepository assignments;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository members;
    @Autowired ProjectFileRepository files;
    @Autowired UserRepository users;
    @Autowired ProjectStorageResolver paths;
    @Autowired StorageServiceFactory storage;
    @Autowired EntityManager em;
    @Autowired PlatformTransactionManager transactions;
    @Autowired JdbcTemplate jdbc;
    @SpyBean WorkSessionService workSessions;
    @SpyBean AssistantChats chats;

    Long lawyer;

    @BeforeEach
    void setUp() {
        lawyer = user("LAWYER");
    }

    Long user(String role) {
        User u = new User();
        u.setUsername("t-" + UUID.randomUUID());
        u.setDisplayName("陆知微");
        u.setPassword("test-only");
        u.setRole(role);
        return users.save(u).getId();
    }

    Long matter(Long owner, String type, String name) {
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

    ProjectFile written(Long projectId, String name, String body) throws Exception {
        ProjectFile f = new ProjectFile();
        f.setProjectId(projectId);
        f.setName(name);
        f.setFileType(name.substring(name.lastIndexOf('.') + 1));
        f.setIsFolder(false);
        f.setSortOrder(0);
        f.setUserId(10001L);
        f.setFileSize((long) body.getBytes(StandardCharsets.UTF_8).length);
        f.setFilePath("projects/" + projectId + "/" + name);
        f.setCreatedAt(LocalDateTime.now());
        storage.getStorageService().save(f.getFilePath(), new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        return files.save(f);
    }

    /** 每张表的每个文字列里还有几处出现过 text。 */
    List<String> tablesContaining(String text) {
        List<String> found = new ArrayList<>();
        for (Map<String, Object> c : jdbc.queryForList("select table_name t, column_name c from information_schema.columns "
                + "where lower(table_schema)='public' and (lower(data_type) like 'character%' or lower(data_type) like 'json%')")) {
            Long n = jdbc.queryForObject("select count(*) from \"" + c.get("t") + "\" where cast(\"" + c.get("c") + "\" as varchar) like ?",
                    Long.class, "%" + text + "%");
            if (n != null && n > 0) found.add(c.get("t") + "." + c.get("c"));
        }
        return found;
    }

    @Test
    void deletingAnAssistantLeavesNothingOfItInTheDatabaseOrOnDisk() throws Exception {
        Long matter = matter(lawyer, "BLANK", "甲案");
        UserAssistant def = assistants.ensureDefault(lawyer);
        UserAssistant a = assistants.create(lawyer, "诉讼助理", null, null, "设定 " + MARKER, false, List.of(matter));
        Long home = a.getHomeProjectId();
        assistants.addMemory(lawyer, a.getId(), "记住 " + MARKER, "conv-" + MARKER);
        UserAssistantMemory oldForgotten = assistants.addMemory(lawyer, a.getId(), "早先忘记的 " + MARKER, null);
        oldForgotten.setDeleted(true);
        memoryRows.save(oldForgotten);
        String conversation = "conv-" + UUID.randomUUID();
        Long message = messages.saveMessage(String.valueOf(home), lawyer, conversation, "USER", "问 " + MARKER);
        messages.saveMessage(String.valueOf(home), lawyer, conversation, "ASSISTANT", "答 " + MARKER);
        ProjectFile file = written(home, "回函-" + MARKER + ".txt", MARKER);
        leaveTraces(home, conversation, message, file.getId());
        Path folder = paths.projectRoot(home);
        assertTrue(Files.isRegularFile(folder.resolve(file.getName())));
        AssistantAssignment task = assignment(matter, a.getId());
        // 默认助理与案件里的东西不许受牵连
        assistants.addMemory(lawyer, def.getId(), "默认助理的记忆", null);
        messages.saveMessage(String.valueOf(def.getHomeProjectId()), lawyer, "conv-default", "USER", "默认助理的对话");
        ProjectFile inMatter = written(matter, "合同.txt", "案件里的文件");
        assertTrue(tablesContaining(MARKER).size() > 12, tablesContaining(MARKER).toString());

        assertEquals(1, assistants.delete(lawyer, a.getId()));

        assertEquals(List.of(), tablesContaining(MARKER));
        assertFalse(Files.exists(folder), "the folder on disk");
        assertFalse(projects.existsById(home));
        assertTrue(members.findByProjectId(home).isEmpty());
        assertFalse(assistantRows.existsById(a.getId()));
        assertTrue(matterRows.findByAssistantId(a.getId()).isEmpty());
        assertTrue(messages.listConversations(home, lawyer).isEmpty());
        verify(chats).stop(home);
        AssistantAssignment moved = assignments.findById(task.getId()).orElseThrow();
        assertEquals(List.of(def.getId(), AssistantAssignment.ACTIVE), List.of(moved.getAssistantId(), moved.getState()));

        assertEquals(1, assistants.memories(def.getId()).size());
        assertEquals(1, messages.listConversations(def.getHomeProjectId(), lawyer).size());
        assertTrue(files.existsById(inMatter.getId()));
        assertTrue(Files.isRegularFile(paths.projectRoot(matter).resolve("合同.txt")));
        assertTrue(projects.existsById(matter));
    }

    /** 停完之后、提交之前又起跑的一轮：提交前写下的清掉，提交后（被掐断收尾时）的不再写下。 */
    @Test
    void aTurnThatStartsWhileTheAssistantIsBeingDeletedLeavesNothing() {
        assistants.ensureDefault(lawyer);
        UserAssistant a = assistants.create(lawyer, "诉讼助理", null, null, null, true, null);
        String home = String.valueOf(a.getHomeProjectId()), late = "conv-late-" + UUID.randomUUID();
        Long[] answer = new Long[2];
        doAnswer(i -> {
            i.callRealMethod();
            // 与「先查过项目还在、删完行才插入」同样的结果：经 JPA 新增会被拒绝（dev-board#3020），所以先落在别处再改编号
            ProjectAiMessage refused = new ProjectAiMessage();
            refused.setProjectId(a.getHomeProjectId());
            refused.setUserId(lawyer);
            refused.setRole("USER");
            refused.setContent("refused " + MARKER);
            refused.setConversationId(late);
            refused.setCreatedAt(LocalDateTime.now());
            assertNotNull(ProjectDeletedException.in(assertThrows(RuntimeException.class, () -> messageRows.save(refused))));
            ProjectAiMessage early = new ProjectAiMessage();
            early.setProjectId(-1L);
            early.setUserId(lawyer);
            early.setRole("USER");
            early.setContent("early " + MARKER);
            early.setConversationId(late);
            early.setCreatedAt(LocalDateTime.now());
            messageRows.save(early);
            moveTo(a.getHomeProjectId(), "ProjectAiMessage", late);
            // 掐断后的收尾：状态打点不带项目编号
            runStates.mark(late, AgentRunStateService.RunStatus.CANCELLED);
            answer[0] = messages.saveMessage(home, lawyer, late, "USER", "late " + MARKER);
            answer[1] = messages.upsertAssistantMessage(home, lawyer, late, null, "late " + MARKER);
            return null;
        }).when(chats).cancelAll(a.getHomeProjectId());
        doAnswer(i -> {
            i.callRealMethod();
            runStates.mark(late, AgentRunStateService.RunStatus.RUNNING, a.getHomeProjectId(), lawyer);
            return null;
        }).when(chats).stop(a.getHomeProjectId());

        assistants.delete(lawyer, a.getId());

        assertArrayEquals(new Long[2], answer, "nothing is written for a project that is gone");
        assertEquals(List.of(), tablesContaining(MARKER));
        // 待清理登记里只有会话编号，清完就划掉（ProjectCleanupService）
        assertEquals(List.of("project_cleanup.payload"), tablesContaining(late).stream().map(String::toLowerCase).toList());
        assertEquals("CANCELLED", runStates.statusName(late), "the state in memory is still right");
        runStates.suspendForRestart(late, a.getHomeProjectId(), lawyer);
        assertEquals(List.of("project_cleanup.payload"), tablesContaining(late).stream().map(String::toLowerCase).toList());

        // 项目还在的照旧写
        String matter = String.valueOf(matter(lawyer, "BLANK", "甲案"));
        assertNotNull(messages.saveMessage(matter, lawyer, "conv-kept", "USER", "照旧"));
        assertNotNull(messages.upsertAssistantMessage(matter, lawyer, "conv-kept", null, "照旧"));
        runStates.mark("conv-kept", AgentRunStateService.RunStatus.RUNNING, Long.valueOf(matter), lawyer);
        assertFalse(tablesContaining("conv-kept").stream().filter(t -> t.toLowerCase().contains("run")).toList().isEmpty());
    }

    /** 待办清单只认会话、没有项目编号：没有消息幸存时也要清掉，项目没了以后不再写。 */
    /** 不经过实体新增，写入前的核对看不见。 */
    private void moveTo(Long project, String entity, String conversation) {
        new TransactionTemplate(transactions).executeWithoutResult(status -> assertEquals(1,
                em.createQuery("update " + entity + " e set e.projectId = :p where e.conversationId = :c")
                        .setParameter("p", project).setParameter("c", conversation).executeUpdate()));
    }

    @Test
    void aLateTodoListWithoutAnyMessageIsNotLeftBehind() {
        assistants.ensureDefault(lawyer);
        UserAssistant a = assistants.create(lawyer, "诉讼助理", null, null, null, true, null);
        Long home = a.getHomeProjectId();
        String early = "conv-early-" + UUID.randomUUID(), late = "conv-late-" + UUID.randomUUID();
        String todos = "[{\"content\":\"" + MARKER + "\",\"status\":\"pending\"}]";
        runStates.mark(late, AgentRunStateService.RunStatus.RUNNING, home, lawyer);
        doAnswer(i -> {
            i.callRealMethod();
            // 与「先查过项目还在、删完行才插入」同样的结果：绕过检查直接落行，只有运行记录认得出它是谁的
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                AgentTodoList row = new AgentTodoList();
                row.setConversationId(early);
                row.setTodosJson(todos);
                em.persist(row);
                AgentRunRecord run = new AgentRunRecord();
                run.setConversationId(early);
                run.setProjectId(-1L);
                run.setStatus("RUNNING");
                run.setUpdatedAt(LocalDateTime.now());
                em.persist(run);
            });
            moveTo(home, "AgentRunRecord", early);
            assertFalse(tablesContaining(early).isEmpty());
            return null;
        }).when(chats).cancelAll(home);

        assistants.delete(lawyer, a.getId());
        assertEquals(List.of(), tablesContaining(early));
        todoLists.update(late, todos);
        assertEquals(List.of(), tablesContaining(MARKER));

        Long matter = matter(lawyer, "BLANK", "甲案");
        runStates.mark("conv-todo-kept", AgentRunStateService.RunStatus.RUNNING, matter, lawyer);
        todoLists.update("conv-todo-kept", "[{\"content\":\"照旧\",\"status\":\"pending\"}]");
        assertEquals(List.of("agent_todo_list.todos_json"), tablesContaining("照旧").stream().map(String::toLowerCase).filter(t -> t.contains("todo")).toList());
    }

    @Test
    void onlyAnAssistantsWorkspaceCanBeDeletedThisWay() {
        Long matter = matter(lawyer, "BLANK", "甲案");
        assertThrows(IllegalStateException.class, () -> projectService.deleteAssistantWorkspace(matter));
        assertTrue(projects.existsById(matter));
        projectService.deleteAssistantWorkspace(123456789L);
    }

    /** 每存一次都要告诉版本记录，署存的那个律师；第二次起不经过「建文件夹」，原来就没有信号。 */
    @Test
    void everySaveToAMatterIsSignalledAsTheLawyersChange() throws Exception {
        // 案件是同事建的：署名不能退到项目负责人
        Long matter = matter(user("LAWYER"), "BLANK", "甲案");
        member(matter, "PARTICIPANT");
        UserAssistant a = assistants.create(lawyer, "诉讼助理", null, null, null, false, List.of(matter));
        ProjectFile file = written(a.getHomeProjectId(), "回函.txt", "正文");
        for (String name : List.of("回函.txt", "回函 (2).txt")) {
            clearInvocations(workSessions);
            Map<String, Object> saved = assistantFiles.saveToMatter(lawyer, a.getId(), file.getId(), matter);
            assertEquals(name, saved.get("name"));
            verify(workSessions).onChangeSignal(matter, lawyer, "陆知微");
            ProjectFile copy = files.findById((Long) saved.get("fileId")).orElseThrow();
            assertNull(copy.getParentId(), "in the matter's own folder, not in AI Assistant Files");
            assertEquals("正文", Files.readString(paths.projectRoot(matter).resolve(name)));
        }
        assertTrue(files.existsById(file.getId()));
    }

    @Test
    void aHiddenWorkspaceOrAMatterWhereTheUserIsTheClientIsRefused() throws Exception {
        UserAssistant a = assistants.ensureDefault(lawyer);
        ProjectFile file = written(a.getHomeProjectId(), "回函.txt", "正文");
        Long asClient = matter(user("LAWYER"), "BLANK", "对方的案件");
        member(asClient, "CLIENT");
        clearInvocations(workSessions);
        for (Long target : List.of(matter(lawyer, Project.SCRATCH, "随手"), a.getHomeProjectId(), asClient)) {
            long before = files.findByProjectId(target).size();
            assertThrows(IllegalArgumentException.class, () -> assistantFiles.saveToMatter(lawyer, a.getId(), file.getId(), target));
            assertEquals(before, files.findByProjectId(target).size());
        }
        verify(workSessions, never()).onChangeSignal(anyLong(), any(), any());
    }

    private void member(Long projectId, String role) {
        ProjectMember m = new ProjectMember();
        m.setProjectId(projectId);
        m.setUserId(lawyer);
        m.setRole(role);
        members.save(m);
    }

    private AssistantAssignment assignment(Long matter, Long assistantId) {
        AssistantAssignment a = new AssistantAssignment();
        a.setUserId(lawyer);
        a.setProjectId(matter);
        a.setAssistantId(assistantId);
        a.setTitle("新文件摘要");
        a.setInstruction("先出摘要");
        a.setTriggerType(AssistantAssignment.NEW_FILE);
        a.setState(AssistantAssignment.ACTIVE);
        a.setCapCents(500L);
        a.setCapCurrency("USD");
        a.setActivatedAt(LocalDateTime.now());
        a.setCreatedAt(LocalDateTime.now());
        a.setUpdatedAt(LocalDateTime.now());
        a.setFileWatermark(12L);
        a.setVersion(4L);
        return assignments.save(a);
    }

    /** 对话与文件在别的表里留下的内容。 */
    private void leaveTraces(Long home, String conversation, Long message, Long fileId) {
        LocalDateTime now = LocalDateTime.now();
        ProjectAiMessageAttachment attachment = new ProjectAiMessageAttachment();
        attachment.setMessageId(message);
        attachment.setFileId(String.valueOf(fileId));
        attachment.setName(MARKER);
        attachment.setKind("file");
        AgentInboxItem inbox = new AgentInboxItem();
        inbox.setId(UUID.randomUUID().toString());
        inbox.setConversationId(conversation);
        inbox.setProjectId(home);
        inbox.setUserId(lawyer);
        inbox.setSubmissionMode("QUEUE");
        inbox.setState("applied");
        inbox.setPosition(1L);
        inbox.setRevision(1L);
        inbox.setMessage(MARKER);
        inbox.setRequestJson("{}");
        inbox.setCreatedAt(now);
        inbox.setUpdatedAt(now);
        ConversationSummary summary = new ConversationSummary();
        summary.setConversationId(conversation);
        summary.setSummaryText(MARKER);
        AgentTodoList todos = new AgentTodoList();
        todos.setConversationId(conversation);
        todos.setTodosJson("[\"" + MARKER + "\"]");
        MemoryEntry memory = new MemoryEntry();
        memory.setProjectId(home);
        memory.setUserId(lawyer);
        memory.setMemoryType("fact");
        memory.setMemoryKey(MARKER);
        memory.setMemoryValue(MARKER);
        memory.setCreatedAt(now);
        memory.setUpdatedAt(now);
        ProjectFileTextCache text = new ProjectFileTextCache();
        text.setFileId(fileId);
        text.setFileMtime(1L);
        text.setFileSize(1L);
        text.setSource("text");
        text.setTextContent(MARKER);
        text.setTextChars(MARKER.length());
        text.setCreatedAt(now);
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            for (Object row : List.of(attachment, inbox, summary, todos, memory, text,
                    new ConversationFileChange(conversation, MARKER, "ADDED"))) em.persist(row);
        });
    }
}
