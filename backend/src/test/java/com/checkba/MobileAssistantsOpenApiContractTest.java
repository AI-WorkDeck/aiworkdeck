// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba;

import com.atlassian.oai.validator.OpenApiInteractionValidator;
import com.atlassian.oai.validator.report.LevelResolver;
import com.atlassian.oai.validator.report.ValidationReport;
import com.checkba.controller.AuthController;
import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.model.entity.MobileDeviceState;
import com.checkba.model.entity.Project;
import com.checkba.repository.AssistantAssignmentRepository;
import com.checkba.repository.AssistantAssignmentRunRepository;
import com.checkba.repository.MobileDeviceStateRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectAiMessageService;
import com.checkba.service.account.AccountException;
import com.checkba.service.ai.AgentRunStateService;
import com.checkba.service.ai.AskUserQuestion;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.tools.WebTools;
import com.checkba.service.assistant.AssistantService;
import com.checkba.service.mobile.DesktopAssignmentRelayHandler;
import com.checkba.service.mobile.DesktopStreamService;
import com.checkba.service.mobile.MobileAssignmentRelayStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.atlassian.oai.validator.mockmvc.OpenApiValidationMatchers.openApi;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 手机「助理」六条路由的 OpenAPI 契约（dev-board#2588）：真 Spring 容器里从手机请求走到桌面处理器再回来，
 * 每个回包都合 mobile-v1.yaml（字段穷举）。不调用模型：发送在账户核对那一步被拒。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:mobile-assistants-openapi;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.local-mode=false",
        "storage.local.root-path=${java.io.tmpdir}/mobile-assistants-openapi-store"
})
@AutoConfigureMockMvc
@ActiveProfiles("desktop")
class MobileAssistantsOpenApiContractTest {

    private static OpenApiInteractionValidator validator;

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper om;
    @Autowired private MobileDeviceStateRepository deviceStates;
    @Autowired private DesktopStreamService stream;
    @Autowired private MobileAssignmentRelayStore relayStore;
    @Autowired private DesktopAssignmentRelayHandler desktop;
    @Autowired private AssistantService assistants;
    @Autowired private com.checkba.service.mobile.DesktopAssistantRelayService desktopRelay;
    @Autowired private ProjectRepository projects;
    @Autowired private AssistantAssignmentRepository assignments;
    @Autowired private AssistantAssignmentRunRepository runs;
    @Autowired private ProjectAiMessageService messages;
    @Autowired private AgentRunStateService runStates;
    @SpyBean private ChatModelFactory models;
    @SpyBean private LocalIdentityService localIdentity;
    @MockBean private WebTools webTools;

    @BeforeAll
    static void loadSpec() {
        validator = OpenApiInteractionValidator.createFor("/openapi/mobile-v1.yaml")
                .withLevelResolver(LevelResolver.create()
                        .withLevel("validation.request", ValidationReport.Level.IGNORE)
                        .withLevel("validation.request.path.missing", ValidationReport.Level.ERROR)
                        .build())
                .build();
    }

    /** 等桌面回应的路由是异步的：第二次分发才有回包。 */
    private org.springframework.test.web.servlet.ResultActions perform(
            org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request) throws Exception {
        var started = mvc.perform(request);
        var result = started.andReturn();
        return result.getRequest().isAsyncStarted()
                ? mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch(result)) : started;
    }

    private JsonNode call(MockHttpServletRequestBuilder request, String sid) throws Exception {
        if (sid != null) request.header("X-Session-Id", sid);
        return om.readTree(perform(request).andExpect(status().isOk()).andExpect(openApi().isValid(validator))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static MockHttpServletRequestBuilder body(String path, String json) {
        return post(path).contentType(APPLICATION_JSON).characterEncoding("UTF-8").content(json);
    }

    private static final String SEND = "{\"requestId\":\"3f0f8a52-6d2b-4d0e-9b57-0c8f2f7a1d11\",\"text\":\"你好\"}";

    @Test
    void everyReplyMatchesTheContract() throws Exception {
        assertTrue(desktop.assistantsEnabled(), "on unless switched off");
        assertEquals(4010, call(get("/api/mobile/assistants"), null).path("code").asInt());
        String registered = mvc.perform(body("/api/auth/register", "{\"username\":\"assistants_" + System.nanoTime()
                + "\",\"password\":\"Pass1234!\",\"displayName\":\"Test Lawyer\"}").with(r -> { r.setRemoteAddr("192.0.2.89"); return r; }))
                .andReturn().getResponse().getContentAsString();
        String sid = om.readTree(registered).path("data").path("sessionId").asText();
        Long user = AuthController.getUserIdFromSession(sid);
        assertNotNull(user, registered);

        // 桌面不在线：六条路由都是空数据加状态
        String chat = "/api/mobile/assistants/1/chat";
        for (MockHttpServletRequestBuilder r : List.of(get("/api/mobile/assistants"), get("/api/mobile/assistants/1/assignments"),
                get(chat), body(chat, SEND), body(chat + "/answer", "{\"conversationId\":\"c1\",\"questionId\":\"q1\",\"optionId\":\"approve\"}"),
                body(chat + "/stop", "{\"conversationId\":\"c1\"}"))) {
            assertEquals("NO_DESKTOP", call(r, sid).path("data").path("desktopStatus").asText());
        }

        LocalDateTime now = LocalDateTime.now().withNano(0);
        Project matter = new Project();
        matter.setName("东湖股权并购案");
        matter.setProjectType("BLANK");
        matter.setListedCompanyName("东湖科技");
        matter.setTargetCompanyName("西湖材料");
        matter.setUserId(user);
        matter.setCreatedAt(now);
        matter.setUpdatedAt(now);
        matter = projects.saveAndFlush(matter);
        var assistant = assistants.ensureDefault(user);
        AssistantAssignment a = new AssistantAssignment();
        a.setProjectId(matter.getId());
        a.setUserId(user);
        a.setAssistantId(assistant.getId());
        a.setTitle("本周进展");
        a.setInstruction("每周一列出本周期限");
        a.setTriggerType(AssistantAssignment.SCHEDULE);
        a.setFrequency("WEEKLY");
        a.setDayOfWeek(1);
        a.setTimeOfDay("09:00");
        a.setState(AssistantAssignment.ACTIVE);
        a.setCapCents(500L);
        a.setCapCurrency("USD");
        a.setNextFireAt(now.plusDays(3));
        a.setActivatedAt(now);
        a.setCreatedAt(now);
        a.setUpdatedAt(now);
        a = assignments.saveAndFlush(a);
        AssistantAssignmentRun run = new AssistantAssignmentRun();
        run.setAssignmentId(a.getId());
        run.setProjectId(matter.getId());
        run.setUserId(user);
        run.setIdempotencyKey("assistants-openapi-" + System.nanoTime());
        run.setTriggerType(AssistantAssignment.SCHEDULE);
        run.setStatus(AssistantAssignmentRun.SUCCEEDED);
        run.setDecision(AssistantAssignmentRun.PENDING);
        run.setTitle("本周期限");
        run.setPendingRevisionId(9L);
        run.setProposedEditCount(2);
        run.setPausedAssignment(false);
        run.setCostState(AssistantAssignmentRun.COST_NONE);
        run.setQueuedAt(now);
        run.setStartedAt(now);
        run.setFinishedAt(now);
        runs.saveAndFlush(run);
        String conversation = "conv-openapi-" + user;
        messages.saveMessage(String.valueOf(assistant.getHomeProjectId()), user, conversation, "USER", "看看文件");
        messages.saveMessage(String.valueOf(assistant.getHomeProjectId()), user, conversation, "ASSISTANT",
                "先问一句。" + AskUserQuestion.of("看哪个案件？", "[\"甲案\",\"乙案\"]", false, "", "ask-1").toMarkup());
        runStates.mark(conversation, AgentRunStateService.RunStatus.AWAITING_INPUT, assistant.getHomeProjectId(), user);

        when(localIdentity.localUserId()).thenReturn(user);
        doThrow(new AccountException(AccountException.Kind.CONFLICT, "AI 额度已用完", "no_credits")).when(models).ensurePaidAccess(any());
        String device = "macbook-assistants-" + user;
        MobileDeviceState state = new MobileDeviceState();
        state.setUserId(user);
        state.setDeviceId(device);
        state.setDeviceName("Test MacBook");
        state.setLastSeenAt(now);
        deviceStates.save(state);
        stream.connect(user, device);

        AtomicBoolean running = new AtomicBoolean(true);
        ExecutorService responder = Executors.newSingleThreadExecutor();
        responder.submit(() -> {
            while (running.get()) {
                for (Map<String, Object> request : relayStore.take(user, device, "on")) {
                    relayStore.complete(user, device, String.valueOf(request.get("id")), desktop.handle(request));
                }
                Thread.sleep(10);
            }
            return null;
        });
        try {
            JsonNode list = call(get("/api/mobile/assistants"), sid).path("data");
            assertEquals("ONLINE", list.path("desktopStatus").asText());
            assertEquals("东湖股权并购案", list.path("assistants").get(0).path("recentMatterName").asText());
            assertEquals(1, list.path("pendingTotal").asInt());
            String base = "/api/mobile/assistants/" + assistant.getId();
            JsonNode task = call(get(base + "/assignments"), sid).path("data").path("assignments").get(0);
            assertEquals("SUCCEEDED", task.path("lastRun").path("status").asText());
            JsonNode entry = call(get("/api/mobile/assignments/inbox?assistantId=" + assistant.getId()), sid).path("data").path("entries").get(0);
            assertEquals(2, entry.path("revisionProposal").path("editCount").asInt());

            JsonNode history = call(get(base + "/chat").param("conversationId", conversation), sid).path("data");
            assertEquals("ask-1", history.path("question").path("id").asText());
            assertEquals(2, history.path("messages").size());
            var relayHandler = org.springframework.test.util.AopTestUtils.<Object>getTargetObject(desktopRelay);
            org.springframework.test.util.ReflectionTestUtils.setField(relayHandler, "detail", "minimal");
            try {
                assertTrue(call(get("/api/mobile/assistants"), sid).path("data").path("assistants").get(0).path("recentMatterName").isNull());
                assertTrue(call(get(base + "/assignments"), sid).path("data").path("assignments").get(0).path("instruction").isNull());
            } finally {
                org.springframework.test.util.ReflectionTestUtils.setField(relayHandler, "detail", "full");
            }
            JsonNode refused = call(body(base + "/chat", SEND), sid);
            assertEquals("AI 额度已用完", refused.path("message").asText());
            assertEquals("NO_BALANCE", refused.path("kind").asText());
            assertTrue(history.path("failure").isNull() && history.has("failure"));
            assertEquals("ASSISTANT_GONE", call(get("/api/mobile/assistants/999999/chat"), sid).path("kind").asText());
            assertEquals("ASSISTANT_GONE", call(get("/api/mobile/assignments/inbox?assistantId=999999"), sid).path("kind").asText());
            assertFalse(call(body(base + "/chat/answer", "{\"conversationId\":\"" + conversation + "\",\"questionId\":\"old\",\"optionId\":\"o1\"}"), sid)
                    .path("data").path("accepted").asBoolean());
            assertFalse(call(body(base + "/chat/stop", "{\"conversationId\":\"" + conversation + "\"}"), sid)
                    .path("data").path("stopped").asBoolean());
            runStates.mark(conversation, AgentRunStateService.RunStatus.ERROR, assistant.getHomeProjectId(), user);
            JsonNode failure = call(get(base + "/chat").param("conversationId", conversation), sid).path("data").path("failure");
            assertTrue(failure.path("kind").isNull() && !failure.path("message").asText().isBlank(), failure.toString());
            messages.markLocalOnly(messages.listByConversationIdPage(conversation, null, 1).get(0).getId());
            JsonNode closed = call(body(base + "/chat/answer", "{\"conversationId\":\"" + conversation + "\",\"questionId\":\"ask-1\",\"optionId\":\"o1\"}"), sid);
            assertEquals("LOCAL_ONLY_CHAT", closed.path("kind").asText());
            assertTrue(closed.path("message").asText().contains("只用本机 AI"), closed.toString());
            // 每分钟 6 条只算电脑收到的：开头没有电脑时那一条不算，上面被拒的算一条
            for (int i = 0; i < 5; i++) call(body(base + "/chat", SEND), sid);
            assertEquals("RATE_LIMITED", call(body(base + "/chat", SEND), sid).path("kind").asText());
        } finally {
            running.set(false);
            responder.shutdownNow();
        }
    }
}
