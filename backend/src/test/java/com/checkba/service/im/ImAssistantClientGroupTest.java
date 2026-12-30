// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.im;

import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.*;
import com.checkba.service.ai.*;
import com.checkba.service.ai.memory.document.MemoryOrganizationGateway;
import com.checkba.service.file.ProjectFileTextExtractor;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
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
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

/**
 * What the assistant of a project group is given when a client is in the group. Real rows, permissions and context
 * assembly; only the model is a stand-in, and the assertions are on the messages handed to it, not on an answer.
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:im-assistant-client-group;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop"
})
@Import({ImService.class, ProjectMemberService.class, ClientInvitationService.class, ProjectProfileService.class,
        ProjectFileAccessService.class, ImSharedProjectContext.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ImAssistantClientGroupTest {
    private static final String NOTE = "zz-note", STEP = "zz-next-step", RECORDED = "zz-recorded-step", ASSIGNEE = "zz-assignee";

    @Autowired ImService im;
    @Autowired ClientInvitationService codes;
    @Autowired ImSharedProjectContext shared;
    @Autowired ProjectMemberService memberService;
    @Autowired UserRepository users;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository projectMembers;
    @Autowired ProjectTaskRepository tasks;
    @Autowired ProjectProfileFieldRepository profile;
    @Autowired ProjectFileRepository files;
    @Autowired ImConversationRepository conversations;
    @Autowired ImMemberRepository members;
    @Autowired ImMessageRepository messages;
    @Autowired ImAttachmentRepository attachments;
    @Autowired ImAgentTurnRepository turns;
    @Autowired PlatformTransactionManager transactions;
    @MockBean LocalIdentityService localIdentity;
    @MockBean ProjectFileTextExtractor extractor;

    /** Every way a client can be in the group: with an access code, or with their own account and one of the three client roles. */
    enum Kind { ACCESS_CODE, CLIENT, CLIENT_NAMED, CLIENT_GENERIC }

    final List<String> given = new ArrayList<>();
    final Deque<Runnable> jobs = new ArrayDeque<>();
    ChatLanguageModel model;
    Long lawyer, colleague;
    long project;

    @BeforeEach
    void setup() {
        given.clear();
        model = mock(ChatLanguageModel.class);
        when(model.generate(any(ChatMessage[].class))).thenAnswer(call -> {
            given.add(Arrays.toString(call.getArguments()));
            return Response.from(AiMessage.from("ok"));
        });
        ChatModelFactory models = mock(ChatModelFactory.class);
        when(models.getPlatformAnswerModel(any(),anyInt(),any())).thenReturn(new ChatModelFactory.PlatformChatModel(model, "synthetic"));
        ImAgentService agent = new ImAgentService(conversations, members, messages, attachments, turns, users, mock(MemoryOrganizationGateway.class),
                models, mock(TokenUsageService.class), transactions, extractor, jobs::add);
        ReflectionTestUtils.setField(agent, "projectPermissions", memberService);
        ReflectionTestUtils.setField(agent, "sharedProjects", shared);
        ReflectionTestUtils.setField(im, "agents", agent);
        lawyer = user("lawyer");
        colleague = user(ASSIGNEE);
        Project p = new Project();
        p.setName("matter"); p.setProjectType("BLANK"); p.setListedCompanyName(""); p.setTargetCompanyName(""); p.setUserId(lawyer);
        project = projects.saveAndFlush(p).getId();
        join(colleague, "PARTICIPANT");
        task("hearing", "user");
        task(RECORDED, "next_step");
        ProjectProfileField next = new ProjectProfileField();
        next.setUid(UUID.randomUUID().toString()); next.setProjectId(project); next.setFieldKey("nextStep"); next.setFieldValue(STEP); next.setSource("user");
        profile.saveAndFlush(next);
    }

    private Long user(String name) {
        User u = new User();
        u.setUsername("group-" + UUID.randomUUID()); u.setPassword("not-a-credential"); u.setDisplayName(name); u.setRole("USER"); u.setSubscriptionType("FREE");
        u.setCreatedAt(LocalDateTime.now()); u.setUpdatedAt(LocalDateTime.now());
        return users.saveAndFlush(u).getId();
    }

    private void join(Long user, String role) {
        ProjectMember m = new ProjectMember();
        m.setProjectId(project); m.setUserId(user); m.setRole(role);
        projectMembers.saveAndFlush(m);
    }

    private void task(String title, String source) {
        ProjectTask t = new ProjectTask();
        t.setUid(UUID.randomUUID().toString()); t.setProjectId(project); t.setTitle(title); t.setDueDate(LocalDate.now().plusDays(1)); t.setStatus("OPEN");
        t.setSource(source); t.setUserId(lawyer); t.setType("TODO"); t.setPriority("NORMAL"); t.setNotes(NOTE); t.setAssigneeId(colleague);
        tasks.saveAndFlush(t);
    }

    private Long client(Kind kind) {
        if (kind == Kind.ACCESS_CODE) return codes.issueClientCode(project, lawyer, "client", false).clientUserId();
        Long id = user("client");
        join(id, kind.name());
        return id;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> call(Long user, String action, Map<String, Object> params) {
        return (Map<String, Object>) im.execute(user, action, params);
    }

    private String enter(Long user) { return String.valueOf(call(user, "projectGroup", Map.of("projectId", project)).get("id")); }

    private String ask(Long user, String group) {
        Object id = call(user, "send", Map.of("conversationId", group, "clientMessageId", UUID.randomUUID().toString(), "text", "what is next, who does it, any notes?")).get("id");
        call(user, "agentReply", Map.of("conversationId", group, "messageId", id));
        while (!jobs.isEmpty()) jobs.poll().run();
        return String.valueOf(turns.findById(((Number) id).longValue()).orElseThrow().getStatus());
    }

    /** Exactly one plain call with the messages: no tools are offered, so nothing else reaches the model. */
    private String handedToTheModel() {
        assertEquals(1, given.size());
        verify(model).generate(any(ChatMessage[].class));
        verifyNoMoreInteractions(model);
        return given.get(0);
    }

    private void nothingForLawyersOnly(String prompt) {
        for (String mark : List.of(NOTE, STEP, RECORDED, ASSIGNEE, "#" + colleague)) assertFalse(prompt.contains(mark), mark + " in " + prompt);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aLawyerAsksInAGroupWithAClient(Kind kind) {
        enter(client(kind));
        String group = enter(lawyer);
        assertEquals("completed", ask(lawyer, group));
        nothingForLawyersOnly(handedToTheModel());
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aClientCannotAskAtAll(Kind kind) {
        Long client = client(kind);
        String group = enter(client);
        assertThrows(IllegalArgumentException.class, () -> ask(client, group));
        verifyNoInteractions(model);
    }

    /** Still in the group while the project access is suspended: with access back they read every reply since they joined. */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void aLawyerAsksWhileTheClientInTheGroupHasNoProjectAccess(Kind kind) {
        Long client = client(kind);
        enter(client);
        String group = enter(lawyer);
        projectMembers.delete(projectMembers.findByProjectIdAndUserId(project, client).orElseThrow());
        assertTrue(members.findByConversationIdAndUserId(group, client).isPresent());
        assertEquals("completed", ask(lawyer, group));
        nothingForLawyersOnly(handedToTheModel());
    }

    /** The stand-in extractor answers with the name, so a name in the prompt followed by "body of" shows the text was handed over. */
    private ProjectFile file(Long owner, Long folder, String name, boolean isFolder, boolean visible) {
        ProjectFile f = new ProjectFile();
        f.setProjectId(project); f.setParentId(folder); f.setIsFolder(isFolder); f.setName(name); f.setFileType(isFolder ? "folder" : "txt"); f.setSortOrder(0); f.setUserId(owner);
        f.setUid(UUID.randomUUID().toString()); f.setCreatedAt(LocalDateTime.now()); f.setUpdatedAt(f.getCreatedAt());
        f.setFilePath("projects/" + project + "/" + name); f.setIsDeleted(false); f.setClientVisible(visible);
        return files.saveAndFlush(f);
    }

    private void readableText() throws Exception {
        when(extractor.extract(any())).thenAnswer(call -> "body of " + call.<ProjectFile>getArgument(0).getName());
    }

    private void onlyTheSharedFile(String prompt) {
        assertTrue(prompt.contains("body of shared.txt"), prompt);
        for (String name : List.of("internal.txt", "upload-of-A.txt", "plan.txt")) assertFalse(prompt.contains(name), name + " in " + prompt);
    }

    /** One client may read the project, the other may not at the moment: what the first uploaded for the lawyers stays out either way. */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void filesWithOneClientPresentAndOneAway(Kind kind) throws Exception {
        readableText();
        Long a = client(kind), b = client(kind);
        file(lawyer, null, "shared.txt", false, true);
        file(lawyer, null, "internal.txt", false, false);
        file(a, null, "upload-of-A.txt", false, false);
        Long own = file(lawyer, null, AiAssistantFiles.FOLDER_NAME, true, false).getId();
        file(lawyer, own, "plan.txt", false, true);
        enter(a); enter(b);
        String group = enter(lawyer);
        assertEquals("completed", ask(lawyer, group));
        memberService.removeMember(project, b, lawyer);
        assertEquals("completed", ask(lawyer, group));
        assertEquals(2, given.size());
        for (String prompt : given) onlyTheSharedFile(prompt);
    }

    /** A file is no longer shared with clients by the time the answer is ready: the answer is not posted, although the client is away. */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void aFileHiddenFromClientsWhileTheModelAnswers(Kind kind) throws Exception {
        readableText();
        Long client = client(kind);
        ProjectFile shared = file(lawyer, null, "shared.txt", false, true);
        enter(client);
        String group = enter(lawyer);
        projectMembers.delete(projectMembers.findByProjectIdAndUserId(project, client).orElseThrow());
        hideWhileAnswering(shared);
        assertEquals("failed", ask(lawyer, group));
        assertTrue(given.get(0).contains("body of shared.txt"));
        assertFalse(call(lawyer, "messages", Map.of("conversationId", group)).toString().contains("zz-answer"));
    }

    private void hideWhileAnswering(ProjectFile file) {
        when(model.generate(any(ChatMessage[].class))).thenAnswer(call -> {
            given.add(Arrays.toString(call.getArguments()));
            file.setClientVisible(false);
            files.saveAndFlush(file);
            return Response.from(AiMessage.from("zz-answer"));
        });
    }

    /** With lawyers only every file is used, and hiding one from clients meanwhile does not matter. */
    @Test
    void filesInALawyersOnlyGroup() throws Exception {
        readableText();
        file(lawyer, null, "internal.txt", false, false);
        Long own = file(lawyer, null, AiAssistantFiles.FOLDER_NAME, true, false).getId();
        file(lawyer, own, "plan.txt", false, true);
        hideWhileAnswering(file(lawyer, null, "shared.txt", false, true));
        enter(colleague);
        String group = enter(lawyer);
        assertEquals("completed", ask(lawyer, group));
        String prompt = handedToTheModel();
        for (String name : List.of("shared.txt", "internal.txt", "plan.txt")) assertTrue(prompt.contains("body of " + name), prompt);
        assertTrue(call(lawyer, "messages", Map.of("conversationId", group)).toString().contains("zz-answer"));
    }

    /** The counterpart: with lawyers only, the next step is part of the matter profile. Tasks are never handed over in any group. */
    @Test
    void lawyersOnly() {
        enter(colleague);
        String group = enter(lawyer);
        assertEquals("completed", ask(lawyer, group));
        String prompt = handedToTheModel();
        assertTrue(prompt.contains(STEP), prompt);
        for (String mark : List.of(NOTE, RECORDED, ASSIGNEE)) assertFalse(prompt.contains(mark), mark);
    }
}
