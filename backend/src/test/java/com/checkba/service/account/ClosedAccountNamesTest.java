// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.controller.FeedbackController;
import com.checkba.controller.ProjectMemberController;
import com.checkba.model.entity.*;
import com.checkba.model.entity.lawfirm.LawFirmCloudMatter;
import com.checkba.model.entity.lawfirm.LawFirmCloudTimeEntry;
import com.checkba.repository.*;
import com.checkba.service.*;
import com.checkba.service.audit.FirmAuditLog;
import com.checkba.service.clientagent.ClientAgentService;
import com.checkba.service.collab.AccountDirectoryClient;
import com.checkba.service.im.ImService;
import com.checkba.service.lawfirm.LawFirmAuthority;
import com.checkba.service.lawfirm.LawFirmCloudBillingService;
import com.checkba.service.lawfirm.LawFirmWorkflowService;
import com.checkba.service.plugin.PluginDocService;
import com.checkba.service.tabular.TabularCollabService;
import com.checkba.service.tabular.TabularTemplateService;
import com.checkba.version.ProjectRepoService;
import com.checkba.version.VersionEntry;
import com.checkba.version.cloud.CollabEventController;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** On the server, whatever a closed account did is signed "deleted user" wherever a name is shown (dev-board#2715). */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:closed-account-names;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000",
        "security.local-mode=false", "security.admin.allow-all-users=false", "security.awdk-login-enabled=true",
        "security.platform-key-secret=synthetic-test-value"
})
@ActiveProfiles("desktop")
public class ClosedAccountNamesTest {
    private static final String GONE = "已注销用户";
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired UserRepository users;
    @Autowired ProjectRepository projects;
    @Autowired ProjectMemberRepository projectMembers;
    @Autowired UserSessionService sessions;
    @Autowired ProjectMemberController memberEndpoints;
    @Autowired ProjectService projectService;
    @Autowired ProjectAiMessageService conversations;
    @Autowired ProjectAiMessageRepository messages;
    @Autowired ImService im;
    @Autowired TabularCollabService tables;
    @Autowired TabularTemplateService templates;
    @Autowired PluginDocService pluginDocs;
    @Autowired ClientAgentService clientAgents;
    @Autowired CollabEventController collabEvents;
    @Autowired FeedbackController feedback;
    @Autowired FirmAuditLog audit;
    @Autowired LawFirmCloudBillingService hours;
    @Autowired LawFirmWorkflowService workflows;
    @Autowired ProjectRepoService repos;
    @Autowired JdbcTemplate jdbc;
    @MockBean AccountTransport transport;
    @MockBean AccountDirectoryClient directory;
    @MockBean LawFirmAuthority firms;

    @TempDir static Path root;

    @DynamicPropertySource
    static void ownStorage(DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
    }

    // ------------------------------------------------------------------ project

    @Test
    void theOwnersPlaceInTheMemberListSaysDeletedUser() {
        Long owner = user("Former Owner"), colleague = user("Colleague");
        Long project = project(owner, colleague);
        remove(owner);
        jdbc.update("update project set owner_state = 'OWNERLESS' where id = ?", project);
        List<Map<String, Object>> rows = data(memberEndpoints.getMembers(project, sessions.issue(colleague)));
        Map<String, Object> first = rows.get(0);
        assertEquals(owner, first.get("userId"));
        assertEquals(true, first.get("owner"));
        assertEquals(true, first.get("deleted"));
        assertEquals(GONE, first.get("displayName"));
        assertEquals(1, rows.stream().filter(r -> Boolean.TRUE.equals(r.get("owner"))).count());
        assertEquals("Colleague", rows.get(1).get("displayName"));
        assertNull(rows.get(1).get("deleted"));
        assertEquals(GONE, projectService.getUserProjectCardDTOs(colleague).stream().filter(c -> project.equals(c.getId())).findFirst().orElseThrow().getManagerName());
    }

    @Test
    void theWordsFollowTheReadersLanguage() {
        Long owner = user("Former Owner"), colleague = user("Colleague");
        Long project = project(owner, colleague);
        remove(owner);
        String session = sessions.issue(colleague);
        Map<String, Object> reply = AppLanguageScope.call("en-US", () -> memberEndpoints.getMembers(project, session));
        assertEquals("Deleted user", data(reply).get(0).get("displayName"));
    }

    @Test
    void whoStartedAConversationOrSentAMessage() {
        Long owner = user("Former Owner"), colleague = user("Colleague");
        Long project = project(owner, colleague);
        for (Long who : List.of(owner, colleague)) {
            ProjectAiMessage m = new ProjectAiMessage();
            m.setProjectId(project);
            m.setUserId(who);
            m.setConversationId("names-" + who);
            m.setRole("USER");
            m.setContent("a synthetic question");
            m.setCreatedAt(LocalDateTime.now());
            messages.saveAndFlush(m);
        }
        remove(owner);
        Map<Object, Object> names = new HashMap<>();
        rows(conversations.listProjectConversations(project, null, null, 20, colleague), "conversations").stream()
                .forEach(r -> names.put(r.get("ownerUserId"), r.get("ownerName")));
        assertEquals(Map.of(owner, GONE, colleague, "Colleague"), names);
        assertEquals(GONE, call(im, "displayName", owner));
        assertEquals("Colleague", call(im, "displayName", colleague));
    }

    @Test
    void whereverANameIsLookedUpByAccountNumber() {
        Long gone = user("Former Lawyer"), colleague = user("Colleague");
        remove(gone);
        for (Object service : List.of(tables, templates)) {
            assertEquals(GONE, call(service, "resolveDisplayName", gone));
            assertEquals("Colleague", call(service, "resolveDisplayName", colleague));
        }
        assertEquals(GONE, call(pluginDocs, "userName", gone));
        assertEquals(GONE, call(clientAgents, "displayName", gone));
        assertEquals(GONE, ((Map<?, ?>) call(collabEvents, "person", gone, new HashMap<Long, User>())).get("displayName"));
        assertEquals("Colleague", ((Map<?, ?>) call(collabEvents, "person", colleague, new HashMap<Long, User>())).get("displayName"));
    }

    // ------------------------------------------------------------------ versions

    @Test
    void versionsSignedByAClosedAccount() throws Exception {
        Long owner = user("Owner"), gone = user("Former Lawyer"), here = user("Colleague");
        String goneName = users.findById(gone).orElseThrow().getUsername(), hereName = users.findById(here).orElseThrow().getUsername();
        Long project = project(owner, here);
        remove(gone);
        repos.init(project, "Owner", "someone@aiworkdeck.local");
        Map<String, String> signed = new LinkedHashMap<>();
        signed.put(goneName + "@collab.aiworkdeck.local", GONE);
        signed.put(goneName + "@local.aiworkdeck.local", GONE);
        signed.put(hereName + "@collab.aiworkdeck.local", "Same Name");
        signed.put(hereName + "@local.aiworkdeck.local", "Same Name");
        // From somebody's own computer, or from before addresses named an account: nothing says whose account it was.
        signed.put("zhang@local.aiworkdeck.local", "Same Name");
        signed.put("Same Name@aiworkdeck.local", "Same Name");
        int n = 0;
        for (String email : signed.keySet()) {
            Files.writeString(Files.createDirectories(repos.workTree(project)).resolve("a.txt"), "synthetic " + n++);
            repos.commitAll(project, "synthetic", "auto", null, "Same Name", email);
        }
        Map<String, String> shown = new HashMap<>();
        for (VersionEntry e : repos.log(project, "HEAD", 50)) if (signed.containsKey(e.authorEmail())) shown.put(e.authorEmail(), e.authorName());
        assertEquals(new HashMap<>(signed), shown);
    }

    // ------------------------------------------------------------------ firm

    @Test
    void theFirmsLogAndItsHours() {
        Long gone = user("Former Lawyer"), colleague = user("Colleague");
        remove(gone);
        Map<Long, String> expected = new LinkedHashMap<>();
        expected.put(gone, GONE);
        expected.put(colleague, "Recorded Name");
        expected.forEach((who, name) -> {
            FirmAuditEvent e = new FirmAuditEvent();
            e.setActorUserId(who);
            e.setActorName("Recorded Name");
            e.setTargetType("USER");
            e.setTargetId(String.valueOf(who));
            e.setTargetLabel("Recorded Name");
            Map<?, ?> view = call(audit, "view", e);
            assertEquals(name, view.get("actorName"));
            assertEquals(name, view.get("targetLabel"));
            assertEquals("Recorded Name", e.getActorName(), "the chained record itself is never changed");
            e.setTargetType("PROJECT");
            assertEquals("Recorded Name", ((Map<?, ?>) call(audit, "view", e)).get("targetLabel"));

            LawFirmCloudMatter matter = new LawFirmCloudMatter();
            matter.setOwnerId(who);
            matter.setOwnerName("Recorded Name");
            LawFirmAuthority.Member me = org.mockito.Mockito.mock(LawFirmAuthority.Member.class);
            assertEquals(name, ((Map<?, ?>) call(hours, "matterView", matter, me)).get("ownerName"));
            LawFirmCloudTimeEntry entry = new LawFirmCloudTimeEntry();
            entry.setLawyerId(who);
            entry.setLawyerName("Recorded Name");
            entry.setWorkDate(LocalDate.of(2026, 1, 5));
            assertEquals(name, ((Map<?, ?>) call(hours, "entryView", entry)).get("lawyerName"));
        });
        when(firms.requireMember(any(), any())).thenThrow(new IllegalArgumentException("not a member"));
        LawFirmAuthority.Member me = org.mockito.Mockito.mock(LawFirmAuthority.Member.class);
        assertEquals(GONE, call(workflows, "displayName", me, gone));
        assertNull(call(workflows, "displayName", me, colleague), "somebody who only left the firm still has an account");
    }

    @Test
    void whoHandledFeedback() {
        Long gone = user("Former Reviewer"), colleague = user("Colleague");
        String goneName = users.findById(gone).orElseThrow().getUsername();
        remove(gone);
        FeedbackHandlingEvent e = org.mockito.Mockito.mock(FeedbackHandlingEvent.class);
        when(e.getHandlerId()).thenReturn(gone);
        when(e.getHandlerName()).thenReturn(goneName);
        assertEquals(GONE, ((Map<?, ?>) call(feedback, "eventView", e)).get("handlerName"));
        when(e.getHandlerId()).thenReturn(colleague);
        assertEquals(goneName, ((Map<?, ?>) call(feedback, "eventView", e)).get("handlerName"));
        UserFeedback fb = new UserFeedback();
        fb.setUserId(gone);
        fb.setResolvedBy(goneName);
        Map<?, ?> view = call(feedback, "brief", fb);
        assertEquals(GONE, view.get("username"));
        assertEquals(GONE, view.get("resolvedBy"));
    }

    // ------------------------------------------------------------------ helpers

    @SuppressWarnings("unchecked")
    private static <T> T call(Object bean, String method, Object... args) {
        return (T) ReflectionTestUtils.invokeMethod((Object) AopTestUtils.getTargetObject(bean), method, args);
    }

    private static List<Map<String, Object>> data(Map<String, Object> reply) { return rows(reply, "data"); }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Map<String, Object> reply, String key) { return (List<Map<String, Object>>) reply.get(key); }

    /** Names as the website bridge gives them, which is how every account on the server came to be. */
    private Long user(String name) {
        User u = new User();
        u.setUsername("awd_names" + SEQ.incrementAndGet());
        u.setPassword("synthetic");
        u.setDisplayName(name);
        return users.saveAndFlush(u).getId();
    }

    private void remove(Long user) { jdbc.update("delete from app_users where id = ?", user); }

    private Long project(Long owner, Long colleague) {
        Project p = new Project();
        p.setName("synthetic matter");
        p.setProjectType("CASE");
        p.setListedCompanyName("");
        p.setTargetCompanyName("");
        p.setUserId(owner);
        p.setCreatedAt(LocalDateTime.now());
        p.setUpdatedAt(LocalDateTime.now());
        Long id = projects.saveAndFlush(p).getId();
        ProjectMember m = new ProjectMember();
        m.setProjectId(id);
        m.setUserId(colleague);
        m.setRole("PARTICIPANT");
        projectMembers.saveAndFlush(m);
        return id;
    }
}
