// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba;

import com.checkba.controller.AuthController;
import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.tools.WebTools;
import com.checkba.service.mobile.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

/**
 * Routes that answer with text taken from tasks or from the next step (plugin tools, project memory, phone sync, message
 * centre, AI conversations), which {@link ClientMemberRoutesTest} cannot reach with its generic requests. Each is called by
 * every kind of client member and, for the counterpart, by the lawyer.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:client-derived-text;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1;OPTIMIZE_REUSE_RESULTS=FALSE",
        "security.local-mode=false", "security.admin.allow-all-users=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("desktop")
class ClientDerivedTextHttpTest {
    private static final String NOTE = "zz-note", STEP = "zz-next-step", RECORDED = "zz-recorded-step", ASSIGNEE = "zz-assignee";
    private static final String ALL = String.join(" ", NOTE, STEP, RECORDED, ASSIGNEE);
    private static final String PLUGIN = "/api/plugins/hello-agent-tools/tools/";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper om;
    @Autowired UserRepository users;
    @Autowired ProjectMemberRepository members;
    @Autowired ProjectTaskRepository tasks;
    @Autowired ProjectFileRepository files;
    @Autowired ProjectAiMessageRepository messages;
    @Autowired MessageCenterNoticeRepository notices;
    @Autowired MobileProjectSummaryRepository summaries;
    @Autowired MobileAssistantTurnRepository turns;
    @SpyBean CloudStorageQuotaService quota;
    @SpyBean com.checkba.service.UserClock clock;
    @MockBean ChatModelFactory models;
    @SpyBean com.checkba.service.mobile.MobileBillingService billing;
    @MockBean WebTools webTools;
    // This HTTP fixture must not start the application's public registry poll.
    @MockBean com.checkba.service.ai.PluginRevocationService revocations;

    private static int addresses;
    private final List<String> given = new CopyOnWriteArrayList<>();
    private Person lawyer, colleague;
    private long project;
    /** An account of its own with each client role in the project, and an account that is a client everywhere. */
    private final Map<String, Person> clients = new LinkedHashMap<>();

    @org.springframework.test.context.DynamicPropertySource
    static void ownStorage(org.springframework.test.context.DynamicPropertyRegistry registry) throws java.io.IOException {
        Path root = Files.createTempDirectory("client-derived-text-");
        Path plugin = Files.createDirectories(root.resolve("plugins/hello-agent-tools/web"));
        Files.writeString(plugin.resolve("index.html"), "<html></html>");
        Files.copy(Path.of("..", "examples", "hello-agent-tools", "manifest.json"), plugin.resolveSibling("manifest.json"));
        registry.add("storage.local.root-path", root::toString);
        registry.add("ai.plugins.dir", () -> root.resolve("plugins").toString());
        registry.add("ai.skills.dir", () -> root.resolve("skills").toString());
    }

    private record Person(Long id, String session) {}

    private Person register(String name) throws Exception {
        int address = ++addresses;
        String body = om.writeValueAsString(Map.of("username", "p" + System.nanoTime(), "password", "pw123456", "displayName", name));
        String session = om.readTree(mvc.perform(MockMvcRequestBuilders.post("/api/auth/register").contentType(MediaType.APPLICATION_JSON).content(body)
                .with(r -> { r.setRemoteAddr("10.4." + address / 200 + "." + address % 200); return r; })).andReturn().getResponse().getContentAsString()).path("data").path("sessionId").asText();
        return new Person(AuthController.getUserIdFromSession(session), session);
    }

    private void join(Person p, String role) {
        ProjectMember m = new ProjectMember();
        m.setProjectId(project); m.setUserId(p.id()); m.setRole(role);
        members.save(m);
    }

    /** Whatever comes back, refusals included. */
    private String ask(Person who, HttpMethod verb, String path, Object body) throws Exception {
        var request = MockMvcRequestBuilders.request(verb, java.net.URI.create(path)).header("X-Session-Id", who.session()).contentType(MediaType.APPLICATION_JSON);
        if (body != null) request.content(om.writeValueAsString(body));
        return mvc.perform(request).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private JsonNode read(Person who, HttpMethod verb, String path, Object body) throws Exception { return om.readTree(ask(who, verb, path, body)); }

    private static void nothingForLawyers(String what, String answer) {
        for (String mark : List.of(NOTE, STEP, RECORDED, ASSIGNEE)) assertFalse(answer.contains(mark), what + ": " + answer);
    }

    @BeforeEach
    void setUp() throws Exception {
        given.clear();
        doReturn(java.time.ZonedDateTime.parse("2026-12-25T12:00:00+08:00[Asia/Shanghai]")).when(clock).now();
        ChatLanguageModel model = mock(ChatLanguageModel.class, call -> {
            if (!"generate".equals(call.getMethod().getName())) return RETURNS_DEFAULTS.answer(call);
            given.add(Arrays.deepToString(call.getRawArguments()));
            return Response.from(AiMessage.from("ok"));
        });
        when(models.getPlatformAnswerModel(any(),anyInt(),any())).thenReturn(new ChatModelFactory.PlatformChatModel(model, "synthetic"));
        doReturn("ALLOW").when(billing).contentCheck(any(), any());
        doReturn(1_000_000_000L).when(quota).subscriptionQuota(any());
        lawyer = register("lawyer");
        colleague = register(ASSIGNEE);
        project = read(lawyer, HttpMethod.POST, "/api/projects", Map.of("projectType", "BLANK", "name", "matter")).path("id").asLong();
        join(colleague, "PARTICIPANT");
        clients.clear();
        for (String role : List.of("CLIENT", "CLIENT_NAMED", "CLIENT_GENERIC")) { clients.put(role, register("client")); join(clients.get(role), role); }
        Person account = register("client");
        clients.put("client account", account);
        join(account, "CLIENT");
        User u = users.findById(account.id()).orElseThrow();
        u.setRole("CLIENT");
        users.save(u);
        ProjectFile file = new ProjectFile();
        file.setProjectId(project); file.setIsFolder(false); file.setName("synthetic-attachment.docx");
        file.setSortOrder(0); file.setUserId(lawyer.id()); files.save(file);
        String due = clock.now().toLocalDate().toString();
        read(lawyer, HttpMethod.POST, "/api/tasks", Map.of("projectId", project, "title", "hearing", "dueDate", due,
                "notes", NOTE, "assigneeId", colleague.id(), "fileId", file.getId(), "remindBefore", 15));
        read(lawyer, HttpMethod.POST, "/api/tasks", Map.of("projectId", project, "title", RECORDED, "dueDate", due, "origin", "next_step"));
        read(lawyer, HttpMethod.POST, "/api/tasks", Map.of("projectId", project, "title", RECORDED + "-earlier",
                "dueDate", clock.now().toLocalDate().minusDays(1).toString(), "origin", "next_step"));
        read(lawyer, HttpMethod.PUT, "/api/projects/" + project + "/profile/nextStep", Map.of("value", STEP));
    }

    @Test
    void taskViewSchema() throws Exception {
        List<JsonNode> staffRows = new ArrayList<>();
        collectTaskViews(read(lawyer, HttpMethod.GET, "/api/projects/" + project + "/tasks", null), staffRows);
        assertEquals(1, staffRows.size());
        assertEquals("synthetic-attachment.docx", staffRows.get(0).path("fileName").asText());
        assertEquals(ASSIGNEE, staffRows.get(0).path("assigneeName").asText());
        assertEquals(15, staffRows.get(0).path("remindBefore").asInt());
        Set<String> populated = Set.of("id", "uid", "projectId", "projectName", "title", "status", "dueDate", "dueTime");
        for (String route : List.of("/api/projects/" + project + "/tasks", "/api/projects/" + project + "/tasks/summary",
                "/api/calendar", "/api/calendar/summary")) {
            for (var client : clients.entrySet()) {
                JsonNode response = read(client.getValue(), HttpMethod.GET, route, null);
                assertEquals(0, response.path("code").asInt(-1), route);
                if (route.endsWith("/summary")) {
                    assertEquals(0, response.path("data").path("overdue").asInt(-1), route);
                    assertEquals(1, response.path("data").path("today").asInt(-1), route);
                    assertEquals(1, response.path("data").path("week").asInt(-1), route);
                }
                nothingForLawyers(route, response.toString());
                List<JsonNode> rows = new ArrayList<>();
                collectTaskViews(response, rows);
                assertEquals(1, rows.size(), route + " / " + client.getKey());
                JsonNode row = rows.get(0);
                assertEquals("OPEN", row.path("status").asText());
                assertFalse(row.path("dueDate").asText().isEmpty());
                row.fields().forEachRemaining(field -> {
                    if (!populated.contains(field.getKey())) {
                        assertTrue(field.getValue().isNull()
                                || ("files".equals(field.getKey()) && field.getValue().isArray() && field.getValue().isEmpty()),
                                route + " / " + field.getKey());
                    }
                });
            }
        }
    }

    private static void collectTaskViews(JsonNode value, List<JsonNode> rows) {
        if (value.isObject() && "hearing".equals(value.path("title").asText())) rows.add(value);
        if (value.isContainerNode()) value.forEach(child -> collectTaskViews(child, rows));
    }

    @Test
    void pluginTools() throws Exception {
        Object here = Map.of("projectId", project, "args", Map.of());
        String full = ask(lawyer, HttpMethod.POST, PLUGIN + "hello_agent_tools_list_tasks", here);
        for (String mark : List.of(NOTE, RECORDED, ASSIGNEE)) assertTrue(full.contains(mark), full);
        long before = tasks.count();
        for (var c : clients.entrySet()) {
            String refused = ask(c.getValue(), HttpMethod.POST, PLUGIN + "hello_agent_tools_list_tasks", here);
            nothingForLawyers(c.getKey(), refused);
            assertFalse(refused.contains("hearing"), refused);
            // from a project of their own the tool lists all their projects: this one with title, status and date only
            long own = read(c.getValue(), HttpMethod.POST, "/api/projects", Map.of("projectType", "BLANK", "name", "own")).path("id").asLong();
            String listed = ask(c.getValue(), HttpMethod.POST, PLUGIN + "hello_agent_tools_list_tasks", Map.of("projectId", own, "args", Map.of()));
            nothingForLawyers(c.getKey(), listed);
            if (c.getKey().startsWith("CLIENT")) assertTrue(listed.contains("hearing"), listed);
            ask(c.getValue(), HttpMethod.POST, PLUGIN + "hello_agent_tools_add_task",
                    Map.of("projectId", own, "args", Map.of("projectId", project, "title", "x", "dueDate", "2027-01-05")));
        }
        assertEquals(before, tasks.count());
    }

    @Test
    void projectMemory() throws Exception {
        String spaces = "/api/ai/memory/spaces?projectId=" + project, space = null;
        for (JsonNode s : read(lawyer, HttpMethod.GET, spaces, null).path("data")) if ("project".equals(s.path("scope").asText())) space = s.path("id").asText();
        assertNotNull(space);
        assertEquals(200, read(lawyer, HttpMethod.PUT, "/api/ai/memory/file", Map.of("spaceId", space, "path", "plan.md", "content", ALL, "expectedRevision", 0)).path("code").asInt());
        String at = "?spaceId=" + space;
        assertTrue(ask(lawyer, HttpMethod.GET, "/api/ai/memory/file" + at + "&path=plan.md", null).contains(NOTE));
        assertTrue(ask(lawyer, HttpMethod.GET, "/api/ai/memory/download" + at + "&path=plan.md", null).contains(STEP));
        for (var c : clients.entrySet()) {
            JsonNode listed = read(c.getValue(), HttpMethod.GET, spaces, null);
            assertEquals(200, listed.path("code").asInt());
            for (JsonNode s : listed.path("data")) if ("project".equals(s.path("scope").asText())) {
                assertFalse(s.path("readable").asBoolean());
                assertFalse(s.toString().contains(space) || s.toString().contains("matter"), s.toString());
            }
            for (String route : List.of("files" + at, "file" + at + "&path=plan.md", "download" + at + "&path=plan.md")) {
                JsonNode refused = read(c.getValue(), HttpMethod.GET, "/api/ai/memory/" + route, null);
                assertEquals(403, refused.path("code").asInt(), route);
                nothingForLawyers(c.getKey() + " " + route, refused.toString());
            }
            assertEquals(403, read(c.getValue(), HttpMethod.PUT, "/api/ai/memory/file", Map.of("spaceId", space, "path", "plan.md", "content", "x", "expectedRevision", 1)).path("code").asInt());
            assertEquals(403, read(c.getValue(), HttpMethod.DELETE, "/api/ai/memory/file" + at + "&path=plan.md&expectedRevision=1", null).path("code").asInt());
        }
    }

    /** The phone reads what the same account's computer pushed. Same device and project keys, so only the account separates them. */
    @Test
    void phoneSync() throws Exception {
        String conversation = UUID.randomUUID().toString(), request = UUID.randomUUID().toString();
        Map<String, Person> everyone = new LinkedHashMap<>(clients);
        everyone.put("lawyer", lawyer);
        for (Person p : everyone.values()) {
            for (var set : Map.of("/api/mobile/backup-consent", MobileBackupService.CONSENT_VERSION, "/api/mobile/calendar/settings", MobileCalendarService.CONSENT_VERSION).entrySet())
                assertEquals(0, read(p, HttpMethod.PUT, set.getKey(), Map.of("enabled", true, "consentVersion", set.getValue())).path("code").asInt(), set.getKey());
            assertEquals(0, read(p, HttpMethod.PUT, "/api/mobile/assistant/settings", Map.of("enabled", true, "consentVersion", MobileAssistantService.CONSENT_VERSION)).path("code").asInt());
            assertEquals(0, read(p, HttpMethod.PUT, "/api/mobile/projects", Map.of("deviceId", "desk", "deviceName", "desk",
                    "projects", List.of(Map.of("key", "1", "name", "matter")))).path("code").asInt());
        }
        assertEquals(0, read(lawyer, HttpMethod.PUT, "/api/mobile/calendar/snapshots", Map.of("deviceId", "desk", "timeZone", "UTC", "sourceUpdatedAt", Instant.now().toString(),
                "events", List.of(Map.of("projectKey", "1", "taskId", "1", "title", RECORDED, "dueDate", "2027-01-05", "status", "OPEN")))).path("code").asInt());
        MobileProjectSummary s = new MobileProjectSummary();
        s.setUserId(lawyer.id()); s.setDeviceId("desk"); s.setProjectKey("1"); s.setProjectName("matter"); s.setSourceUpdatedAt(Instant.now().toString());
        s.setSourceHash("h"); s.setBackupHash("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");   // no backed-up files
        s.setContext(ALL); s.setSummary(ALL); s.setSourcesJson("[]"); s.setStatus("ready"); s.setUpdatedAt(Instant.now());
        summaries.save(s);
        MobileAssistantTurn t = new MobileAssistantTurn();
        t.setUserId(lawyer.id()); t.setConversationId(conversation); t.setRequestId(request); t.setQuestion("q"); t.setAnswer(ALL); t.setStatus("completed");
        t.setAttemptRevision(1); t.setSourcesJson("[]"); t.setCreatedAt(Instant.now());
        turns.save(t);
        List<String> routes = List.of("calendar/events", "assistant/summaries", "assistant/summaries?query=matter", "assistant/conversations/" + conversation, "assistant/requests/" + request);
        for (String route : routes) assertTrue(ask(lawyer, HttpMethod.GET, "/api/mobile/" + route, null).contains(route.startsWith("calendar") ? RECORDED : NOTE), route);
        List<String> more = List.of("projects", "devices", "catalog", "inbox?deviceId=desk", "conversations/inbox?deviceId=desk", "assignments/inbox", "assignments/relay/requests?deviceId=desk",
                "assistants", "ref/requests?deviceId=desk", "transfer/commands?deviceId=desk", "assistant/conversations/" + conversation + "/desktop-copies", "assistant/desktop-copies/pending?deviceId=desk", "assistant/status");
        for (var c : clients.entrySet()) {
            for (String route : routes) nothingForLawyers(c.getKey() + " " + route, ask(c.getValue(), HttpMethod.GET, "/api/mobile/" + route, null));
            for (String route : more) nothingForLawyers(c.getKey() + " " + route, ask(c.getValue(), HttpMethod.GET, "/api/mobile/" + route, null));
            nothingForLawyers(c.getKey() + " copy", ask(c.getValue(), HttpMethod.POST, "/api/mobile/assistant/conversations/" + conversation + "/copy-to-project", Map.of("projectId", project)));
            given.clear();
            nothingForLawyers(c.getKey() + " chat", ask(c.getValue(), HttpMethod.POST, "/api/mobile/assistant/chat",
                    Map.of("conversationId", UUID.randomUUID().toString(), "requestId", UUID.randomUUID().toString(), "message", "what is next in this matter?")));
            assertFalse(given.isEmpty(), "the assistant was asked");
            nothingForLawyers(c.getKey() + " handed to the model", given.toString());
        }
    }

    /** A notice about the project written while they were on the lawyers' side is not shown once they are a client. */
    @Test
    void messageCentre() throws Exception {
        Map<String, Person> everyone = new LinkedHashMap<>(clients);
        everyone.put("lawyer", lawyer);
        for (var p : everyone.entrySet()) {
            MessageCenterNotice n = new MessageCenterNotice();
            n.setId(UUID.randomUUID().toString()); n.setRecipientId(p.getValue().id()); n.setSenderId(colleague.id()); n.setSourceId("probe"); n.setSourceKind("BUSINESS"); n.setSourceName("probe");
            n.setEventKey("e"); n.setProjectId(project); n.setKind("task"); n.setTitle(RECORDED); n.setBody(ALL); n.setActionState("none"); n.setTargetJson("{\"kind\":\"calendar\"}");
            n.setPayloadHash("h"); n.setCreatedAt(Instant.now()); n.setUpdatedAt(Instant.now());
            notices.save(n);
            String listed = ask(p.getValue(), HttpMethod.POST, "/api/message-center/action", Map.of("action", "list", "params", Map.of()));
            String opened = ask(p.getValue(), HttpMethod.POST, "/api/message-center/action", Map.of("action", "target", "params", Map.of("id", "notice:" + n.getId())));
            if (p.getValue() == lawyer) assertTrue(listed.contains(NOTE), listed);
            else { nothingForLawyers(p.getKey(), listed); nothingForLawyers(p.getKey(), opened); }
        }
    }

    @Test
    void conversationsAndChat() throws Exception {
        String conversation = "conv-" + UUID.randomUUID();
        for (String role : List.of("USER", "ASSISTANT")) {
            ProjectAiMessage m = new ProjectAiMessage();
            m.setProjectId(project); m.setUserId(lawyer.id()); m.setRole(role); m.setContent(ALL); m.setConversationId(conversation); m.setConversationTitle(STEP); m.setCreatedAt(LocalDateTime.now());
            messages.save(m);
        }
        String history = "/api/ai/history?projectId=" + project + "&conversationId=" + conversation;
        assertTrue(ask(lawyer, HttpMethod.GET, history, null).contains(NOTE));
        Map<String, Object> chat = Map.of("projectId", project, "conversationId", conversation, "message", "what is next?", "agentMode", "ASK", "clientCapability", "none");
        for (var c : clients.entrySet()) {
            given.clear();
            for (String route : List.of(history, "/api/ai/conversations?projectId=" + project, "/api/ai/conversations/search?projectId=" + project + "&q=zz", "/api/projects/" + project + "/conversations",
                    "/api/ai/conversation/" + conversation + "/metadata", "/api/agent/undo/" + conversation, "/api/agent/inbox/" + conversation, "/api/agent/tasks/active?conversationId=" + conversation))
                nothingForLawyers(c.getKey() + " " + route, ask(c.getValue(), HttpMethod.GET, route, null));
            for (String route : List.of("/api/agent/undo/" + conversation, "/api/agent/tasks/cancel", "/api/agent/subtask/cancel", "/api/ai/conversation/" + conversation + "/fork"))
                nothingForLawyers(c.getKey() + " " + route, ask(c.getValue(), HttpMethod.POST, route, chat));
            assertFalse(read(c.getValue(), HttpMethod.POST, "/api/agent/conversations", Map.of("projectId", project)).hasNonNull("conversationId"), "no conversation is opened in the project");
            assertEquals(403, mvc.perform(MockMvcRequestBuilders.post("/api/agent/chat").header("X-Session-Id", c.getValue().session())
                    .contentType(MediaType.APPLICATION_JSON).content(om.writeValueAsString(chat))).andReturn().getResponse().getStatus());
            assertEquals(List.of(), given, "the model is not asked");
        }
    }
}
