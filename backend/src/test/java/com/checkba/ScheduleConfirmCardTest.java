// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba;

import com.checkba.controller.AuthController;
import com.checkba.model.entity.*;
import com.checkba.repository.*;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.MobileChatText;
import com.checkba.service.ai.tools.WebTools;
import com.checkba.service.mcpserver.McpToolProjection;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.chat.StreamingChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.http.MediaType.APPLICATION_JSON;

/**
 * dev-board#2895 on a self-hosted server with a real database: the model calls task_create, and a client who is a member of
 * the matter looks at the schedule before the lawyer answers the card, after confirming and after refusing. Chat goes over
 * HTTP with a scripted model.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:schedule-card;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "security.local-mode=false"
})
@AutoConfigureMockMvc
@ActiveProfiles("desktop")
class ScheduleConfirmCardTest {
    private static final LocalDate DUE = LocalDate.now().plusDays(1);

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper om;
    @Autowired ProjectMemberRepository members;
    @Autowired ProjectTaskRepository tasks;
    @Autowired ProjectAiMessageRepository messages;
    @Autowired MeetingRecordingRepository meetings;
    @Autowired TencentMeetingRecordRepository tencentMeetings;
    @Autowired AgentInboxItemRepository inbox;
    @Autowired McpToolProjection mcp;
    @Autowired com.checkba.service.ai.AgentOrchestrator orchestrator;
    @MockBean ChatModelFactory models;
    @MockBean WebTools webTools;

    @org.junit.jupiter.api.io.TempDir static java.nio.file.Path root;

    @org.springframework.test.context.DynamicPropertySource
    static void ownStorage(org.springframework.test.context.DynamicPropertyRegistry registry) {
        registry.add("storage.local.root-path", () -> root.toAbsolutePath().toString());
    }

    private record Person(Long id, String session) {}

    /** Registered once: sign-up is limited per address. */
    private static Person lawyer, client;
    private static Long matter;

    @BeforeEach void setUp() throws Exception {
        if (lawyer == null) {
            lawyer = register("lawyer");
            client = register("client");
            matter = call(HttpMethod.POST, "/api/projects", Map.of("projectType", "BLANK", "name", "Xinghe"), lawyer).path("id").asLong();
            ProjectMember m = new ProjectMember();
            m.setProjectId(matter); m.setUserId(client.id()); m.setRole("CLIENT");
            members.save(m);
        }
        tasks.deleteAll();
    }

    private Person register(String name) throws Exception {
        String session = om.readTree(mvc.perform(MockMvcRequestBuilders.post("/api/auth/register").contentType(APPLICATION_JSON)
                .content(om.writeValueAsString(Map.of("username", name + System.nanoTime(), "password", "pw123456", "displayName", name))))
                .andReturn().getResponse().getContentAsString()).path("data").path("sessionId").asText();
        return new Person(AuthController.getUserIdFromSession(session), session);
    }

    private JsonNode call(HttpMethod verb, String path, Map<String, Object> body, Person who) throws Exception {
        var request = MockMvcRequestBuilders.request(verb, path).header("X-Session-Id", who.session()).contentType(APPLICATION_JSON);
        if (body != null) request.content(om.writeValueAsString(body));
        var response = mvc.perform(request).andReturn().getResponse();
        assertEquals(200, response.getStatus(), path + " " + response.getContentAsString(StandardCharsets.UTF_8));
        return om.readTree(response.getContentAsString(StandardCharsets.UTF_8));
    }

    /** What the client member gets: the matter's list and count, the calendar and its count. */
    private List<JsonNode> clientSees() throws Exception {
        List<JsonNode> out = new ArrayList<>();
        for (String path : List.of("/api/projects/" + matter + "/tasks", "/api/projects/" + matter + "/tasks/summary",
                "/api/calendar", "/api/calendar/summary")) {
            JsonNode answer = call(HttpMethod.GET, path, null, client);
            assertEquals(0, answer.path("code").asInt(), path + answer);
            out.add(answer.path("data"));
        }
        return out;
    }

    private static AiMessage creates(String... titles) {
        List<ToolExecutionRequest> calls = new ArrayList<>();
        for (String title : titles) {
            calls.add(ToolExecutionRequest.builder().id("c" + calls.size()).name("task_create").arguments("{\"title\":\"" + title
                    + "\",\"dueDate\":\"" + DUE + "\",\"project\":\"Xinghe\",\"dateBasis\":\"USER\",\"dateSource\":\"date from the user\"}").build());
        }
        return AiMessage.from(calls);
    }

    private String conversation() throws Exception {
        return call(HttpMethod.POST, "/api/agent/conversations", Map.of("projectId", matter), lawyer).path("conversationId").asText();
    }

    private void say(String conversation, String message, AiMessage... replies) throws Exception {
        Iterator<AiMessage> script = List.of(replies).iterator();
        when(models.getStreamingChatModel(any())).thenReturn(new StreamingChatLanguageModel() {
            @Override public void generate(List<ChatMessage> messages, StreamingResponseHandler<AiMessage> handler) {
                handler.onComplete(Response.from(script.hasNext() ? script.next() : AiMessage.from("<final>done</final>")));
            }
            @Override public void generate(List<ChatMessage> messages, List<ToolSpecification> tools, StreamingResponseHandler<AiMessage> handler) {
                generate(messages, handler);
            }
        });
        call(HttpMethod.POST, "/api/agent/chat", Map.of("projectId", matter, "conversationId", conversation, "message", message,
                "model", "test/model", "agentMode", "AGENT", "clientRequestId", UUID.randomUUID().toString()), lawyer);
        for (int i = 0; i < 600; i++) {
            Thread.sleep(100);
            if (!script.hasNext() && !orchestrator.hasActiveRun(conversation)) return;
        }
        fail("the turn did not finish");
    }

    /** The card as the phone reads it from the stored reply; null when there is none. */
    private MobileChatText.Question card(String conversation) {
        List<ProjectAiMessage> rows = messages.findByConversationIdOrderByCreatedAtAsc(conversation);
        return MobileChatText.question(rows.get(rows.size() - 1).getContent());
    }

    @Test void aClientSeesNothingUntilTheLawyerConfirms() throws Exception {
        List<JsonNode> before = clientSees();
        String conversation = conversation();
        say(conversation, "What is due next week?", creates("File the evidence list", "Pay the appeal fee", "Hearing"));
        assertEquals(before, clientSees());
        assertEquals(0, tasks.count());

        var card = card(conversation);
        assertNotNull(card);
        assertTrue(card.confirm() && card.choosable() && card.options().size() == 2, card.toString());
        String weekday = com.checkba.service.ai.tools.TaskTools.weekdayDate(DUE);
        for (String shown : List.of("File the evidence list", "Pay the appeal fee", "Hearing", weekday, "Xinghe")) {
            assertTrue(card.text().contains(shown), card.text());
        }

        String yes = card.answer(card.options().get(0));
        say(conversation, yes, AiMessage.from("<final>added</final>"));
        assertEquals(List.of("File the evidence list", "Pay the appeal fee", "Hearing"),
                tasks.findAll().stream().sorted(Comparator.comparing(ProjectTask::getId)).map(ProjectTask::getTitle).toList());
        List<JsonNode> after = clientSees();
        for (int i = 0; i < after.size(); i++) assertNotEquals(before.get(i), after.get(i), "view " + i);
        assertTrue(after.get(0).toString().contains("Hearing") && after.get(2).toString().contains("Hearing"));

        // the same answer again writes nothing more
        say(conversation, yes, AiMessage.from("<final>added</final>"));
        assertEquals(3, tasks.count());
    }

    @Test void refusedOrIgnoredItemsAreNeverWritten() throws Exception {
        List<JsonNode> before = clientSees();
        String refused = conversation(), ignored = conversation();
        say(refused, "What is due next week?", creates("Hearing"));
        var card = card(refused);
        say(refused, card.answer(card.options().get(1)), AiMessage.from("<final>not added</final>"));
        say(refused, card.answer(card.options().get(0)), AiMessage.from("<final>too late</final>"));
        say(ignored, "What is due next week?", creates("Hearing"));
        var left = card(ignored);
        say(ignored, "Thanks. Who is the judge?", AiMessage.from("<final>I do not know.</final>"));
        say(ignored, left.answer(left.options().get(0)), AiMessage.from("<final>too late</final>"));
        assertEquals(0, tasks.count());
        assertEquals(before, clientSees());
    }

    @Test void anExplicitRequestIsSavedWithoutACard() throws Exception {
        String conversation = conversation();
        say(conversation, "Please add the hearing to the schedule", creates("Hearing"), AiMessage.from("<final>added</final>"));
        assertEquals(1, tasks.count());
        assertNull(card(conversation));
    }

    /** One of the two has no usable date: the model gets the error, the other one is neither written nor on a card. */
    @Test void anItemThatFailsItsChecksStopsTheCard() throws Exception {
        String conversation = conversation();
        AiMessage bad = AiMessage.from(List.of(creates("Hearing").toolExecutionRequests().get(0),
                ToolExecutionRequest.builder().id("bad").name("task_create").arguments("{\"title\":\"Fee\",\"dueDate\":\"soon\","
                        + "\"project\":\"Xinghe\",\"dateBasis\":\"USER\",\"dateSource\":\"x\"}").build()));
        say(conversation, "What is due next week?", bad, AiMessage.from("<final>The hearing is tomorrow.</final>"));
        assertNull(card(conversation));
        assertEquals(0, tasks.count());
    }

    /** What the server forgets on a restart: the dates deadline_compute returned live in memory only. */
    private static void restart() throws Exception {
        var clear = Class.forName("com.checkba.service.ai.tools.ComputedDeadlines").getDeclaredMethod("clearForTest");
        clear.setAccessible(true);
        clear.invoke(null);
    }

    private static ToolExecutionRequest tool(String name, String args) {
        return ToolExecutionRequest.builder().id("c-" + name).name(name).arguments(args).build();
    }

    private MobileChatText.Question computedCard(String conversation) throws Exception {
        say(conversation, "When is the delivery due?",
                AiMessage.from(List.of(tool("deadline_compute", "{\"startDate\":\"2026-12-01\",\"amount\":90,\"unit\":\"DAY\"}"))),
                AiMessage.from(List.of(tool("task_create", "{\"title\":\"Delivery\",\"dueDate\":\"2027-03-01\",\"project\":\"Xinghe\","
                        + "\"dateBasis\":\"COMPUTED\",\"dateSource\":\"signed 2026-12-01, 90 days\"}"))));
        assertEquals(0, tasks.count());
        return card(conversation);
    }

    @Test void aComputedDateCanStillBeConfirmedAfterARestart() throws Exception {
        String conversation = conversation();
        var card = computedCard(conversation);
        assertNotNull(card);
        restart();
        String yes = card.answer(card.options().get(0));
        say(conversation, yes, AiMessage.from("<final>added</final>"));
        assertEquals(List.of(LocalDate.of(2027, 3, 1)), tasks.findAll().stream().map(ProjectTask::getDueDate).toList());
        say(conversation, yes, AiMessage.from("<final>added</final>"));
        assertEquals(1, tasks.count());
    }

    /** The model's label alone is not enough: without the fact the server stored, or with another date, nothing is written. */
    @Test void aComputedDateTheServerDidNotStoreIsRefusedAfterARestart() throws Exception {
        for (String stored : Arrays.asList(null, "2027-03-02")) {
            String conversation = conversation();
            var card = computedCard(conversation);
            var row = inbox.findByConversationIdOrderByPositionAscCreatedAtAsc(conversation).get(0);
            var request = (com.fasterxml.jackson.databind.node.ObjectNode) om.readTree(row.getRequestJson());
            var pending = (com.fasterxml.jackson.databind.node.ObjectNode) request.get("_pendingCall");
            var args = (com.fasterxml.jackson.databind.node.ObjectNode) om.readTree(pending.get("argsJson").asText());
            var item = (com.fasterxml.jackson.databind.node.ObjectNode) args.get("items").get(0);
            assertEquals("2027-03-01", item.path("computedDate").asText());
            if (stored == null) item.remove("computedDate"); else item.put("computedDate", stored);
            pending.put("argsJson", args.toString());
            row.setRequestJson(request.toString());
            inbox.save(row);
            restart();
            say(conversation, card.answer(card.options().get(0)), AiMessage.from("<final>not added</final>"));
            assertEquals(0, tasks.count());
        }
    }

    /** "Extract action items" on the meeting pages: the button is the request. */
    @Test void theMeetingButtonsSaveDirectly() throws Exception {
        MeetingRecording own = new MeetingRecording();
        own.setProjectId(matter); own.setTitle("kick-off"); own.setStatus(MeetingRecording.STATUS_TRANSCRIBED); own.setCreatedBy(lawyer.id());
        own.setCreatedAt(LocalDateTime.now()); own.setUpdatedAt(LocalDateTime.now());
        TencentMeetingRecord tencent = new TencentMeetingRecord();
        tencent.setUserId(lawyer.id()); tencent.setMeetingId("m1"); tencent.setRecordFileId("r1"); tencent.setSubject("kick-off");
        tencent.setCreatedAt(LocalDateTime.now()); tencent.setUpdatedAt(LocalDateTime.now());
        String prompt = call(HttpMethod.POST, "/api/meetings/" + meetings.save(own).getId() + "/todos-prompt", null, lawyer).path("prompt").asText();
        String tencentPrompt = call(HttpMethod.POST, "/api/tmeet/meetings/" + tencentMeetings.save(tencent).getId() + "/todos-prompt", null, lawyer)
                .path("data").path("prompt").asText();
        int saved = 0;
        for (String pressed : List.of(prompt, tencentPrompt)) {
            String conversation = conversation();
            say(conversation, pressed, creates("Send the minutes"), AiMessage.from("<final>added</final>"));
            assertEquals(++saved, tasks.count(), pressed);
            assertNull(card(conversation));
        }
        // a text that only looks like it gets the card
        String conversation = conversation();
        say(conversation, prompt.replace("kick-off", "").replaceFirst("\\d+", "999"), creates("Send the minutes"));
        assertNotNull(card(conversation));
        assertEquals(saved, tasks.count());
    }

    /** An outside agent over MCP writes at once, as before. */
    @Test void mcpStillWritesDirectly() {
        mcp.call(mcp.find("task_create").orElseThrow(), new HashMap<>(Map.of("projectId", matter, "title", "Hearing", "dueDate", DUE.toString(), "project", "Xinghe",
                "dateBasis", "USER", "dateSource", "date from the user")), lawyer.id(), "mcp:test");
        assertEquals(1, tasks.count());
    }
}
