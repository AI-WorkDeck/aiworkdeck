// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.atlassian.oai.validator.OpenApiInteractionValidator;
import com.atlassian.oai.validator.report.LevelResolver;
import com.atlassian.oai.validator.report.ValidationReport;
import com.checkba.controller.AuthController;
import com.checkba.model.entity.MobileDeviceState;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.model.entity.RemoteDevice;
import com.checkba.repository.AgentInboxItemRepository;
import com.checkba.repository.AgentRunRecordRepository;
import com.checkba.repository.MobileDeviceStateRepository;
import com.checkba.repository.ProjectAiMessageRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRemoteRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.RemoteDeviceRepository;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.ProjectService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountService;
import com.checkba.service.ai.AgentInboxService;
import com.checkba.service.ai.AgentOrchestrator;
import com.checkba.service.ai.AgentRunStateService;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.ChatTurnGuard;
import com.checkba.service.ai.ConversationIssuanceService;
import com.checkba.service.ai.tools.WebTools;
import com.checkba.service.vault.VaultService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.Signature;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.atlassian.oai.validator.mockmvc.OpenApiValidationMatchers.openApi;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 远程工作台的读取全程（dev-board#1918）：真 Spring 容器的云端、真签名、两台电脑，每个回包都合 mobile-v1.yaml（字段穷举）。
 * 云端和电脑在这里共用一个库，所以「云端不落库」比的是读之前和读之后整库有没有多出那段话。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:mobile-workbench-openapi;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.local-mode=false",
        "mobile.relay.workbench-enabled=true",
        "storage.local.root-path=${java.io.tmpdir}/mobile-workbench-openapi-store"
})
@AutoConfigureMockMvc
@ActiveProfiles("desktop")
class MobileWorkbenchOpenApiContractTest {

    static final String CANARY = "zebra-lantern-7431";
    static final LocalDateTime BASE = LocalDateTime.of(2026, 12, 1, 9, 0);

    final OpenApiInteractionValidator validator = OpenApiInteractionValidator.createFor("/openapi/mobile-v1.yaml")
            .withLevelResolver(LevelResolver.create().withLevel("validation.request", ValidationReport.Level.IGNORE)
                    .withLevel("validation.request.path.missing", ValidationReport.Level.ERROR).build()).build();

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper om;
    @Autowired JdbcTemplate jdbc;
    @Autowired DesktopStreamService stream;
    @Autowired MobileAssignmentRelayStore relayStore;
    @Autowired MobileDeviceStateRepository deviceStates;
    @Autowired RemoteDeviceRepository remoteDevices;
    @Autowired ProjectRepository projects;
    @Autowired ProjectFileRepository files;
    @Autowired ProjectRemoteRepository remotes;
    @Autowired ProjectAiMessageRepository rows;
    @Autowired ProjectService projectService;
    @Autowired ProjectMemberService members;
    @Autowired ProjectAiMessageService messages;
    @Autowired AgentInboxService inbox;
    @Autowired AgentInboxItemRepository inboxRows;
    @Autowired AgentRunStateService runStates;
    @Autowired AgentRunRecordRepository runRecords;
    @Autowired ConversationIssuanceService issuance;
    @Autowired ProjectFileAccessService fileAccess;
    @MockBean WebTools webTools;

    final AgentOrchestrator orchestrator = mock(AgentOrchestrator.class);

    final LocalIdentityService identity = mock(LocalIdentityService.class);
    final SecureRandom random = new SecureRandom();
    final AtomicBoolean running = new AtomicBoolean(true);
    final ExecutorService computers = Executors.newCachedThreadPool();
    KeyPair key;
    String sid;
    Long user;

    @BeforeEach
    void setUp() throws Exception {
        key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        String registered = mvc.perform(post("/api/auth/register").contentType(APPLICATION_JSON).characterEncoding("UTF-8")
                        .content("{\"username\":\"workbench_" + System.nanoTime() + "\",\"password\":\"Pass1234!\",\"displayName\":\"Test Lawyer\"}")
                        .with(r -> { r.setRemoteAddr("192.0.2.91"); return r; }))
                .andReturn().getResponse().getContentAsString();
        sid = om.readTree(registered).path("data").path("sessionId").asText();
        user = AuthController.getUserIdFromSession(sid);
        assertNotNull(user, registered);
        when(orchestrator.acceptInboxSubmission(anyString(), anyBoolean())).thenReturn("run-1");
        // 只给手工装的电脑一侧用；云端的登录仍走真会话
        when(identity.localUserId()).thenReturn(user);
    }

    @AfterEach
    void tearDown() {
        running.set(false);
        computers.shutdownNow();
    }

    /** 一台在线、已打开远程访问、已允许这把钥匙的电脑。 */
    private void computer(String deviceId, ProjectService itsProjects, boolean on) {
        AccountService account = mock(AccountService.class);
        when(account.billingAccountOrNull()).thenReturn("cn:account-1");
        SystemSettingService settings = mock(SystemSettingService.class);
        Map<String, String> stored = new HashMap<>();
        when(settings.get(anyString(), any())).thenAnswer(i -> stored.getOrDefault(i.<String>getArgument(0), i.getArgument(1)));
        org.mockito.Mockito.doAnswer(i -> stored.put(i.getArgument(0), i.getArgument(1))).when(settings).set(anyString(), anyString());
        RemoteDeviceService service = new RemoteDeviceService(true, account, settings, remoteDevices, jdbc, () -> deviceId, System::currentTimeMillis);
        service.setWorkbench(new DesktopWorkbenchRelayService(identity, itsProjects, members, files, remotes, messages,
                orchestrator, inbox, mock(VaultService.class), new RemoteChatTurns(new RemoteTurnPolicy(true),
                new ChatTurnGuard(members, fileAccess, messages, mock(ChatModelFactory.class), orchestrator), issuance, messages, inbox, inboxRows,
                orchestrator, runStates, runRecords, mock(ChatModelFactory.class))));
        if (on) service.setEnabled(true);

        MobileDeviceState state = new MobileDeviceState();
        state.setUserId(user);
        state.setDeviceId(deviceId);
        state.setDeviceName("Test " + deviceId);
        state.setLastSeenAt(LocalDateTime.now());
        deviceStates.save(state);
        stream.connect(user, deviceId);
        computers.submit(() -> {
            while (running.get()) {
                for (Map<String, Object> request : relayStore.take(user, deviceId, "on", service.capability())) {
                    @SuppressWarnings("unchecked") Map<String, Object> params = (Map<String, Object>) request.get("params");
                    relayStore.complete(user, deviceId, String.valueOf(request.get("id")), service.handle(String.valueOf(request.get("action")), params));
                }
                Thread.sleep(10);
            }
            return null;
        });
    }

    private void allow(String deviceId) {
        byte[] encoded = key.getPublic().getEncoded();
        byte[] publicKey = Arrays.copyOfRange(encoded, encoded.length - 32, encoded.length);
        RemoteDevice d = new RemoteDevice();
        d.setId(RemoteDeviceProof.keyId(publicKey));
        d.setPublicKey(Base64.getEncoder().encodeToString(publicKey));
        d.setName("Test Phone");
        d.setAccountScope("cn:account-1");
        d.setDesktopId(deviceId);
        d.setAllowedAt(LocalDateTime.now(java.time.ZoneOffset.UTC));
        d.setLastUsedAt(d.getAllowedAt());
        remoteDevices.save(d);
    }

    private Map<String, Object> signed(String deviceId, String action, Map<String, Object> body) throws Exception {
        String text = om.writeValueAsString(body);
        long ts = System.currentTimeMillis();
        byte[] nonce = new byte[16];
        random.nextBytes(nonce);
        Signature s = Signature.getInstance("Ed25519");
        s.initSign(key.getPrivate());
        s.update(RemoteDeviceProof.requestMessage(deviceId, action, text, ts, nonce));
        byte[] encoded = key.getPublic().getEncoded();
        return new HashMap<>(Map.of("keyId", RemoteDeviceProof.keyId(Arrays.copyOfRange(encoded, encoded.length - 32, encoded.length)),
                "ts", ts, "nonce", Base64.getEncoder().encodeToString(nonce), "body", text, "sig", Base64.getEncoder().encodeToString(s.sign())));
    }

    private JsonNode send(String session, String deviceId, String action, Map<String, Object> params) throws Exception {
        MockHttpServletRequestBuilder request = post("/api/mobile/workbench/call").contentType(APPLICATION_JSON).characterEncoding("UTF-8")
                .content(om.writeValueAsString(Map.of("deviceId", deviceId, "action", action, "params", params)));
        if (session != null) request.header("X-Session-Id", session);
        var started = mvc.perform(request);
        var result = started.andReturn();
        return om.readTree((result.getRequest().isAsyncStarted() ? mvc.perform(asyncDispatch(result)) : started)
                .andExpect(status().isOk()).andExpect(openApi().isValid(validator))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode call(String deviceId, String action, Map<String, Object> body) throws Exception {
        return send(sid, deviceId, action, signed(deviceId, action, body));
    }

    private Project project(String name) {
        Project p = new Project();
        p.setName(name);
        p.setProjectType("BLANK");
        p.setListedCompanyName("Test Co");
        p.setTargetCompanyName("Test Target");
        p.setUserId(user);
        p.setCreatedAt(BASE);
        p.setUpdatedAt(BASE);
        return projects.saveAndFlush(p);
    }

    private ProjectAiMessage say(Project p, String conversation, String role, String text, LocalDateTime at) {
        ProjectAiMessage m = new ProjectAiMessage();
        m.setProjectId(p.getId());
        m.setUserId(user);
        m.setConversationId(conversation);
        m.setConversationTitle("Title " + CANARY);
        m.setRole(role);
        m.setContent(text);
        m.setCreatedAt(at);
        return rows.saveAndFlush(m);
    }

    /** 整库导出里带着那段话的语句数。 */
    private long copiesInTheDatabase() {
        return jdbc.queryForList("SCRIPT", String.class).stream().filter(line -> line != null && line.contains(CANARY)).count();
    }

    @Test
    void everythingReadIsInTheContractAndNothingIsKeptOnTheWay() throws Exception {
        computer("desktop-a", projectService, true);
        allow("desktop-a");
        Project p = project("Matter " + CANARY);
        String conversation = "conv-" + CANARY;
        for (int i = 0; i < 60; i++) say(p, conversation, i % 2 == 0 ? "USER" : "ASSISTANT", CANARY + " 第 " + i + " 条", BASE.plusSeconds(i));
        long before = copiesInTheDatabase();
        assertTrue(before > 0, "the dump does show stored text");

        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        Logger ours = (Logger) LoggerFactory.getLogger("com.checkba");
        Level oursBefore = ours.getLevel();
        ListAppender<ILoggingEvent> log = new ListAppender<>();
        log.start();
        ours.setLevel(Level.TRACE);
        root.addAppender(log);
        try {
            assertEquals(4010, send(null, "desktop-a", "WB_PROJECTS", signed("desktop-a", "WB_PROJECTS", Map.of())).path("code").asInt());
            JsonNode listed = call("desktop-a", "WB_PROJECTS", Map.of()).path("data");
            assertEquals("ONLINE", listed.path("desktopStatus").asText(), listed.toString());
            assertEquals(p.getName(), listed.path("projects").get(0).path("name").asText());
            JsonNode chats = call("desktop-a", "WB_CONVERSATIONS", Map.of("projectId", p.getId())).path("data");
            assertEquals(conversation, chats.path("conversations").get(0).path("id").asText());
            assertTrue(chats.has("nextCursor") && chats.path("nextCursor").isNull(), "null is spelled out");
            JsonNode page = call("desktop-a", "WB_HISTORY", Map.of("projectId", p.getId(), "conversationId", conversation)).path("data");
            assertEquals(50, page.path("messages").size());
            JsonNode older = call("desktop-a", "WB_HISTORY", Map.of("projectId", p.getId(), "conversationId", conversation,
                    "before", page.path("nextBefore").asText())).path("data");
            assertEquals(10, older.path("messages").size());
            assertEquals(CANARY + " 第 0 条", older.path("messages").get(0).path("text").asText());
            assertEquals("CONVERSATION_GONE", call("desktop-a", "WB_HISTORY", Map.of("projectId", p.getId(), "conversationId", "x" + CANARY)).path("kind").asText());
            assertEquals("PROJECT_GONE", call("desktop-a", "WB_CONVERSATIONS", Map.of("projectId", 99_999_999)).path("kind").asText());
            assertEquals("REQUEST_INVALID", call("desktop-a", "WB_CONVERSATIONS", Map.of("projectId", CANARY)).path("kind").asText());
        } finally {
            root.detachAppender(log);
            ours.setLevel(oursBefore);
        }
        assertEquals(before, copiesInTheDatabase());
        assertFalse(log.list.isEmpty());
        for (ILoggingEvent e : log.list) {
            assertFalse(e.getFormattedMessage().contains(CANARY), e.getLoggerName() + " " + e.getFormattedMessage());
            for (var t = e.getThrowableProxy(); t != null; t = t.getCause()) assertFalse(String.valueOf(t.getMessage()).contains(CANARY));
        }
    }

    /** 没签名、改过参数、重放、没允许、撤销之后：每个动作都读不到、也发不出东西。 */
    @Test
    void everyActionNeedsAFreshSignedRequestFromAnAllowedDevice() throws Exception {
        computer("desktop-a", projectService, true);
        Project p = project("Guarded matter");
        say(p, "guarded", "USER", "guarded words", BASE);
        Map<String, Object> plain = Map.of("projectId", p.getId(), "conversationId", "guarded");
        Map<String, Map<String, Object>> bodies = new HashMap<>();
        for (String action : DesktopWorkbenchRelayService.ACTIONS) bodies.put(action, plain);
        bodies.put("WB_SEND", message(p, "guarded", "more", "guarded-send"));
        bodies.put("WB_ANSWER", reply(p, "guarded-q", asked(p, "guarded-q"), "Li", "guarded-answer"));
        for (String action : DesktopWorkbenchRelayService.ACTIONS) {
            assertEquals("DEVICE_NOT_ALLOWED", call("desktop-a", action, bodies.get(action)).path("kind").asText(), action);
        }
        allow("desktop-a");
        for (String action : DesktopWorkbenchRelayService.ACTIONS) {
            Map<String, Object> good = signed("desktop-a", action, bodies.get(action));
            Map<String, Object> changed = new HashMap<>(good);
            changed.put("body", om.writeValueAsString(Map.of("projectId", p.getId(), "conversationId", "other")));
            Map<String, Object> bare = new HashMap<>(good);
            bare.remove("sig");
            for (Map<String, Object> bad : List.of(changed, bare, Map.<String, Object>of("body", "{}"))) {
                JsonNode reply = send(sid, "desktop-a", action, bad);
                assertEquals(1, reply.path("code").asInt(), reply.toString());
                assertFalse(reply.toString().contains("uarded"), reply.toString());
            }
            String otherAction = action.equals("WB_PROJECTS") ? "WB_HISTORY" : "WB_PROJECTS";
            assertEquals(1, send(sid, "desktop-a", otherAction, good).path("code").asInt(), "signed for another action");
            assertEquals(0, inboxRows.findAll().stream().filter(r -> r.getConversationId().startsWith("guarded") && action.equals(
                    r.getConversationId().equals("guarded") ? "WB_SEND" : "WB_ANSWER")).count(), action);
            JsonNode accepted = send(sid, "desktop-a", action, good);
            assertEquals(0, accepted.path("code").asInt(), accepted.toString());
            assertEquals("REQUEST_REPEATED", send(sid, "desktop-a", action, good).path("kind").asText());
        }
        remoteDevices.deleteAll();
        for (String action : DesktopWorkbenchRelayService.ACTIONS) {
            assertEquals("DEVICE_NOT_ALLOWED", call("desktop-a", action, bodies.get(action)).path("kind").asText(), action);
        }
    }

    private String asked(Project p, String conversation) {
        say(p, conversation, "USER", "start", BASE);
        ProjectAiMessage m = say(p, conversation, "ASSISTANT",
                "<question kind=\"ask_user\" id=\"ask-1\">Which " + CANARY + "?<option>Zhang</option><option>Li</option></question>", BASE.plusSeconds(1));
        runStates.mark(conversation, AgentRunStateService.RunStatus.AWAITING_INPUT, p.getId(), user);
        return "q" + m.getId();
    }

    private static Map<String, Object> message(Project p, String conversation, String text, String requestId) {
        Map<String, Object> body = new HashMap<>(Map.of("projectId", p.getId(), "newMessage", true, "text", text, "requestId", requestId));
        body.put("conversationId", conversation);
        body.put("questionId", null);
        return body;
    }

    private static Map<String, Object> reply(Project p, String conversation, String question, String text, String requestId) {
        return new HashMap<>(Map.of("projectId", p.getId(), "conversationId", conversation, "questionId", question, "text", text, "requestId", requestId));
    }

    /** 发消息、看到提问、回答、停止走一遍；说的话只在电脑自己的两张表里，不进日志。 */
    @Test
    void sendingAnsweringAndStoppingAreInTheContractAndTheWordsStayOnTheComputer() throws Exception {
        computer("desktop-a", projectService, true);
        allow("desktop-a");
        Project p = project("Sending matter");
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        Logger ours = (Logger) LoggerFactory.getLogger("com.checkba");
        Level oursBefore = ours.getLevel();
        ListAppender<ILoggingEvent> log = new ListAppender<>();
        log.start();
        ours.setLevel(Level.TRACE);
        root.addAppender(log);
        String conversation = "asked-" + System.nanoTime();
        try {
            JsonNode opened = call("desktop-a", "WB_SEND", message(p, null, "new " + CANARY, "contract-1")).path("data");
            assertTrue(opened.path("accepted").asBoolean(), opened.toString());
            JsonNode again = call("desktop-a", "WB_SEND", message(p, null, "new " + CANARY, "contract-1")).path("data");
            assertEquals(opened.path("conversationId"), again.path("conversationId"));

            String question = asked(p, conversation);
            JsonNode shown = call("desktop-a", "WB_HISTORY", Map.of("projectId", p.getId(), "conversationId", conversation)).path("data").path("question");
            assertEquals(question, shown.path("id").asText(), shown.toString());
            assertEquals("CONVERSATION_CHANGED", call("desktop-a", "WB_SEND", message(p, conversation, "Li", "contract-2")).path("kind").asText());
            assertTrue(call("desktop-a", "WB_ANSWER", reply(p, conversation, question, "Li " + CANARY, "contract-2")).path("data").path("accepted").asBoolean());
            when(orchestrator.hasActiveRun(conversation)).thenReturn(true);
            assertEquals("AI_BUSY", call("desktop-a", "WB_SEND", message(p, conversation, "and", "contract-3")).path("kind").asText());
            assertEquals("MESSAGE_ID_REUSED", call("desktop-a", "WB_SEND", message(p, null, "other", "contract-1")).path("kind").asText());
            when(orchestrator.setCancelled(conversation)).thenReturn(true);
            Map<String, Object> which = Map.of("projectId", p.getId(), "conversationId", conversation);
            assertTrue(call("desktop-a", "WB_STOP", which).path("data").path("stopped").asBoolean());
            when(orchestrator.setCancelled(conversation)).thenReturn(false);
            JsonNode idle = call("desktop-a", "WB_STOP", which).path("data").path("stopped");
            assertTrue(idle.isBoolean() && !idle.asBoolean());
        } finally {
            root.detachAppender(log);
            ours.setLevel(oursBefore);
        }
        assertEquals(2, inboxRows.findAll().stream().filter(r -> p.getId().equals(r.getProjectId())).count());
        List<String> holding = jdbc.queryForList("SCRIPT", String.class).stream().filter(l -> l != null && l.contains(CANARY))
                .map(l -> l.split("\\(", 2)[0].toLowerCase(Locale.ROOT)).toList();
        assertFalse(holding.isEmpty());
        for (String statement : holding) {
            assertTrue(statement.contains("agent_inbox") || statement.contains("ai_message") || statement.contains("\"project\"") || statement.contains(".project "), statement);
        }
        for (ILoggingEvent e : log.list) assertFalse(e.getFormattedMessage().contains(CANARY), e.getLoggerName() + " " + e.getFormattedMessage());
    }

    @Test
    void twoComputersWithTheSameProjectNumberStayApart() throws Exception {
        Project onA = project("On computer A");
        Project onB = new Project();
        onB.setId(onA.getId());
        onB.setName("On computer B");
        onB.setUserId(user);
        onB.setUpdatedAt(BASE);
        ProjectService projectsOnB = mock(ProjectService.class);
        when(projectsOnB.getUserProjects(user)).thenReturn(List.of(onB));
        computer("desktop-a", projectService, true);
        computer("desktop-b", projectsOnB, true);
        computer("desktop-off", projectsOnB, false);
        allow("desktop-a");
        assertEquals("DEVICE_NOT_ALLOWED", call("desktop-b", "WB_PROJECTS", Map.of()).path("kind").asText(), "allowed on A only");
        assertEquals("REMOTE_OFF", call("desktop-off", "WB_PROJECTS", Map.of()).path("kind").asText());

        JsonNode a = call("desktop-a", "WB_PROJECTS", Map.of()).path("data");
        assertEquals(List.of("desktop-a", "On computer A"), List.of(a.path("deviceId").asText(), a.path("projects").get(0).path("name").asText()));
        remoteDevices.deleteAll();
        allow("desktop-b");
        JsonNode b = call("desktop-b", "WB_PROJECTS", Map.of()).path("data");
        assertEquals(List.of("desktop-b", "On computer B"), List.of(b.path("deviceId").asText(), b.path("projects").get(0).path("name").asText()));
        assertEquals(a.path("projects").get(0).path("id"), b.path("projects").get(0).path("id"));
        assertEquals(1, send(sid, "desktop-b", "WB_PROJECTS", signed("desktop-a", "WB_PROJECTS", Map.of())).path("code").asInt(), "signed for A");
    }

    @Test
    void anAbsentComputerIsAStatusNotAnError() throws Exception {
        JsonNode none = call("desktop-a", "WB_PROJECTS", Map.of());
        assertEquals(0, none.path("code").asInt());
        assertEquals("NO_DESKTOP", none.path("data").path("desktopStatus").asText());
        assertFalse(none.path("data").has("projects"));
    }
}
