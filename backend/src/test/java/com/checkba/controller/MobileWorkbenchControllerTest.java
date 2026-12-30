// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.checkba.config.GlobalExceptionHandler;
import com.checkba.model.entity.MobileDeviceState;
import com.checkba.repository.MobileDeviceStateRepository;
import com.checkba.repository.MobileProjectDirRepository;
import com.checkba.service.LangText;
import com.checkba.service.UserSessionService;
import com.checkba.service.mobile.DesktopStreamService;
import com.checkba.service.mobile.MobileAssignmentInboxService;
import com.checkba.service.mobile.MobileAssignmentRelayStore;
import com.checkba.service.mobile.MobileAssistantsRelayService;
import com.checkba.service.mobile.MobileWorkbenchRelayService;
import com.checkba.service.mobile.RemoteDeviceService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** 远程工作台的云端转交和本机设置接口（dev-board#1918）：登录、开关、旧版本、原样转交、日志无正文。 */
class MobileWorkbenchControllerTest {

    static final Long OWNER = 7001L;
    static final String DEVICE = "desktop-a";
    /** 空格、转义和非 ASCII 都要一字不差：它是签过的字符串。 */
    static final String BODY = "{\"b\": 1,  \"a\":\"canary \\u4f60 好\"}";

    final ObjectMapper json = new ObjectMapper();
    DesktopStreamService stream;
    MobileAssignmentRelayStore store;
    MobileDeviceStateRepository devices;
    MobileAssistantsRelayService sends;
    Object sessionsBefore;
    Object identityBefore;

    @BeforeEach
    void setUp() {
        LangText.reset();
        stream = spy(new DesktopStreamService());
        store = new MobileAssignmentRelayStore();
        devices = mock(MobileDeviceStateRepository.class);
        UserSessionService sessions = mock(UserSessionService.class);
        when(sessions.resolveUserId("owner")).thenReturn(OWNER);
        when(sessions.resolveUserId("other")).thenReturn(7002L);
        sessionsBefore = ReflectionTestUtils.getField(AuthController.class, "staticUserSessionService");
        identityBefore = ReflectionTestUtils.getField(AuthController.class, "staticLocalIdentityService");
        ReflectionTestUtils.setField(AuthController.class, "staticUserSessionService", sessions);
        ReflectionTestUtils.setField(AuthController.class, "staticLocalIdentityService", null);
        MobileDeviceState d = new MobileDeviceState();
        d.setUserId(OWNER);
        d.setDeviceId(DEVICE);
        d.setDeviceName("Test computer");
        d.setLastSeenAt(LocalDateTime.now());
        when(devices.findByUserId(OWNER)).thenReturn(List.of(d));
    }

    @AfterEach
    void tearDown() {
        ReflectionTestUtils.setField(AuthController.class, "staticUserSessionService", sessionsBefore);
        ReflectionTestUtils.setField(AuthController.class, "staticLocalIdentityService", identityBefore);
        LangText.reset();
    }

    private MockMvc cloud(boolean enabled) {
        MobileAssignmentInboxService inbox = new MobileAssignmentInboxService(false, null, null, null, null, null,
                stream, store, devices, mock(MobileProjectDirRepository.class), Clock.systemDefaultZone(), 5_000);
        return MockMvcBuilders.standaloneSetup(new MobileWorkbenchController(new MobileWorkbenchRelayService(inbox, sends = new MobileAssistantsRelayService(false, inbox, null, true), enabled)),
                        new MobileAssignmentInboxController(inbox, store))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private String body(String device, String action, Map<String, Object> params) throws Exception {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("deviceId", device);
        m.put("action", action);
        m.put("params", params);
        return json.writeValueAsString(m);
    }

    private MvcResult send(MockMvc mvc, String session, String body) throws Exception {
        MockHttpServletRequestBuilder r = post("/api/mobile/workbench/call").contentType(MediaType.APPLICATION_JSON)
                .content(body.getBytes(StandardCharsets.UTF_8));
        if (session != null) r.header("X-Session-Id", session);
        return mvc.perform(r).andReturn();
    }

    private JsonNode answer(MockMvc mvc, MvcResult r) throws Exception {
        if (r.getRequest().isAsyncStarted()) r = mvc.perform(asyncDispatch(r)).andReturn();
        return json.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode poll(MockMvc mvc, String workbench) throws Exception {
        return answer(mvc, mvc.perform(get("/api/mobile/assignments/relay/requests?assistants=on&deviceId=" + DEVICE
                + (workbench == null ? "" : "&workbench=" + workbench)).header("X-Session-Id", "owner")).andReturn()).path("requests");
    }

    private JsonNode giveBack(MockMvc mvc, String id, String query, String body) throws Exception {
        return answer(mvc, mvc.perform(post("/api/mobile/assignments/relay/" + id + "/result" + query).header("X-Session-Id", "owner")
                .contentType(MediaType.APPLICATION_JSON).content(body.getBytes(StandardCharsets.UTF_8))).andReturn());
    }

    @Test
    void offByDefaultAndSignInComesFirst() throws Exception {
        stream.connect(OWNER, DEVICE);
        String hello = body(DEVICE, "WB_HELLO", Map.of("body", "{}"));
        assertEquals(4010, answer(cloud(false), send(cloud(false), null, hello)).path("code").asInt());
        assertEquals("REMOTE_DISABLED", answer(cloud(false), send(cloud(false), "owner", hello)).path("kind").asText());
        assertTrue(store.take(OWNER, DEVICE, "on", "on").isEmpty());
        for (Class<?> c : List.of(MobileWorkbenchRelayService.class, RemoteDeviceService.class)) {
            assertTrue(java.util.Arrays.stream(c.getConstructors()).flatMap(k -> java.util.Arrays.stream(k.getParameters()))
                    .map(p -> p.getAnnotation(org.springframework.beans.factory.annotation.Value.class))
                    .anyMatch(v -> v != null && v.value().equals("${mobile.relay.workbench-enabled:false}")), c.getSimpleName());
        }
    }

    @Test
    void theSignedTextReachesTheComputerUnchangedAndNothingExtraDoes() throws Exception {
        stream.connect(OWNER, DEVICE);
        MockMvc mvc = cloud(true);
        MvcResult waiting = send(mvc, "owner", body(DEVICE, "WB_HELLO",
                Map.of("body", BODY, "ts", 1_800_000_000_000L, "keyId", "k", "nonce", "n", "sig", "s", "extra", "x")));
        JsonNode taken = poll(mvc, "on").path(0);
        assertEquals("WB_HELLO", taken.path("action").asText());
        assertEquals(BODY, taken.path("params").path("body").asText());
        assertEquals(1_800_000_000_000L, taken.path("params").path("ts").asLong());
        assertEquals(5, taken.path("params").size(), taken.toString());
        String id = taken.path("id").asText();
        giveBack(mvc, id, "", "{\"ok\":true,\"data\":{\"allowed\":false}}");           // 没说自己是哪台电脑
        giveBack(mvc, id, "?deviceId=desktop-b", "{\"ok\":true,\"data\":{\"allowed\":false}}");
        giveBack(mvc, id, "?deviceId=" + DEVICE, "{\"ok\":true,\"data\":{\"allowed\":true}}");
        JsonNode data = answer(mvc, waiting).path("data");
        assertTrue(data.path("allowed").asBoolean(), data.toString());
        assertEquals("ONLINE", data.path("desktopStatus").asText());
    }

    @Test
    void anOldComputerNeedsAnUpdateAndASwitchedOffOneSaysSo() throws Exception {
        stream.connect(OWNER, DEVICE);
        MockMvc mvc = cloud(true);
        String hello = body(DEVICE, "WB_HELLO", Map.of("body", "{}"));
        MvcResult old = send(mvc, "owner", hello);
        assertTrue(poll(mvc, null).isEmpty());
        assertEquals("UPDATE_REQUIRED", answer(mvc, old).path("data").path("desktopStatus").asText());
        MvcResult off = send(mvc, "owner", hello);
        assertTrue(poll(mvc, "off").isEmpty());
        assertEquals("REMOTE_OFF", answer(mvc, off).path("kind").asText());
    }

    /** 按门铃时才发现连接断了：马上说离线，请求也撤回；门铃不通但在主动取件的电脑照样能收到。 */
    @Test
    void aComputerFoundGoneIsOfflineAtOnceAndOneCollectingByItselfIsStillReached() throws Exception {
        MockMvc mvc = cloud(true);
        String hello = body(DEVICE, "WB_HELLO", Map.of("body", "{}"));
        stream.connect(OWNER, DEVICE).complete();
        long asked = System.nanoTime();
        assertEquals("OFFLINE", answer(mvc, send(mvc, "owner", hello)).path("data").path("desktopStatus").asText());
        assertTrue(System.nanoTime() - asked < 2_500_000_000L, "does not sit out the wait");
        assertTrue(poll(mvc, "on").isEmpty(), "withdrawn");
        poll(mvc, "on&polling=1");
        MvcResult waiting = send(mvc, "owner", hello);
        String id = poll(mvc, "on&polling=1").path(0).path("id").asText();
        giveBack(mvc, id, "?deviceId=" + DEVICE, "{\"ok\":true,\"data\":{\"allowed\":true}}");
        assertEquals("ONLINE", answer(mvc, waiting).path("data").path("desktopStatus").asText());
    }

    /** 离线、没回应、旧版本、开关关着：四种结果各不相同（后两种见上一条）。 */
    @Test
    void anOfflineComputerAndASilentOneAreToldApart() throws Exception {
        MockMvc mvc = cloud(true);
        String projects = body(DEVICE, "WB_PROJECTS", Map.of("body", "{}"));
        assertEquals("OFFLINE", answer(mvc, send(mvc, "owner", projects)).path("data").path("desktopStatus").asText());
        stream.connect(OWNER, DEVICE);
        MvcResult silent = send(mvc, "owner", projects);
        assertEquals(1, poll(mvc, "on").size());
        assertEquals("TIMEOUT", answer(mvc, silent).path("data").path("desktopStatus").asText());
    }

    @Test
    void theComputersRefusalsKeepTheirKind() throws Exception {
        stream.connect(OWNER, DEVICE);
        MockMvc mvc = cloud(true);
        for (String kind : List.of("DEVICE_NOT_ALLOWED", "REQUEST_EXPIRED", "REQUEST_REPEATED", "REQUEST_INVALID", "ADDING_CLOSED", "PAIRING_LIMIT", "PAIRING_GONE",
                "PROJECT_GONE", "CONVERSATION_GONE", "CONTENT_WITHHELD", "AI_BUSY", "ANSWER_ON_COMPUTER", "CONVERSATION_CHANGED",
                "MESSAGE_ID_REUSED", "CONVERSATION_READ_ONLY", "ACCOUNT_ON_COMPUTER", "COMPUTER_NOT_READY")) {
            MvcResult waiting = send(mvc, "owner", body(DEVICE, "WB_HELLO", Map.of("body", "{}")));
            giveBack(mvc, poll(mvc, "on").path(0).path("id").asText(), "?deviceId=" + DEVICE, "{\"ok\":false,\"code\":\"" + kind + "\",\"error\":\"x\"}");
            JsonNode b = answer(mvc, waiting);
            assertEquals(List.of("1", kind), List.of(b.path("code").asText(), b.path("kind").asText()));
            assertTrue(b.path("message").asText().length() > 4, b.toString());
        }
    }

    private String asking(String action, String project, String requestId) throws Exception {
        return body(DEVICE, action, Map.of("body", "{" + project + "\"text\":\"canary\",\"requestId\":\"" + requestId + "\"}"));
    }

    /** 发一条并由电脑收下（refusal 为空）或拒绝；被云端限次挡下时电脑什么也收不到。 */
    private JsonNode turn(MockMvc mvc, String action, String requestId, String refusal) throws Exception {
        return turn(mvc, action, "\"projectId\":1,", requestId, refusal);
    }

    private JsonNode turn(MockMvc mvc, String action, String project, String requestId, String refusal) throws Exception {
        MvcResult waiting = send(mvc, "owner", asking(action, project, requestId));
        JsonNode taken = poll(mvc, "on").path(0);
        if (taken.isMissingNode()) return answer(mvc, waiting);
        giveBack(mvc, taken.path("id").asText(), "?deviceId=" + DEVICE, refusal == null ? "{\"ok\":true,\"data\":{\"accepted\":true}}"
                : "{\"ok\":false,\"code\":\"" + refusal + "\",\"error\":\"x\"}");
        return answer(mvc, waiting);
    }

    @Test
    void sendingIsLimitedButStoppingAndResendingAreNot() throws Exception {
        stream.connect(OWNER, DEVICE);
        MockMvc mvc = cloud(true);
        for (int i = 0; i < 8; i++) assertEquals("AI_BUSY", turn(mvc, "WB_SEND", "refused-" + i, "AI_BUSY").path("kind").asText(), "a refusal costs nothing");
        for (int i = 0; i < 6; i++) assertEquals(0, turn(mvc, i % 2 == 0 ? "WB_SEND" : "WB_ANSWER", "accepted-" + i, null).path("code").asInt());
        assertEquals("RATE_LIMITED", turn(mvc, "WB_SEND", "accepted-6", null).path("kind").asText());
        assertTrue(turn(mvc, "WB_SEND", "accepted-3", null).path("data").path("accepted").asBoolean(), "the same number again takes no place");
        for (int i = 0; i < 40; i++) assertEquals(0, turn(mvc, "WB_STOP", "stopping-" + i, null).path("code").asInt());
        assertEquals("RATE_LIMITED", turn(mvc, "WB_ANSWER", "accepted-7", null).path("kind").asText());
        // 重发也算在每分钟的总次数里
        int more = 0;
        while (more < 40 && turn(mvc, "WB_SEND", "accepted-3", null).path("code").asInt() == 0) more++;
        assertTrue(more > 0 && more < 30, "resending is bounded too: " + more);
        assertEquals(0, turn(mvc, "WB_STOP", "stopping-x", null).path("code").asInt());
    }

    /** 编号只在一个项目里认：换个项目就是另一条消息。读不出项目的也照常占一条。 */
    @Test
    void theSameNumberInAnotherProjectIsAnotherMessage() throws Exception {
        stream.connect(OWNER, DEVICE);
        MockMvc mvc = cloud(true);
        for (int i = 1; i <= 6; i++) assertEquals(0, turn(mvc, "WB_SEND", "\"projectId\":" + i + ",", "one-number", null).path("code").asInt());
        assertEquals("RATE_LIMITED", turn(mvc, "WB_SEND", "\"projectId\":7,", "one-number", null).path("kind").asText());
        assertEquals(0, turn(mvc, "WB_SEND", "\"projectId\":6,", "one-number", null).path("code").asInt());
        // 2^64+1 取成 long 就是 1，不能和项目 1 混在一起
        for (String unreadable : List.of("", "\"projectId\":\"1\",", "\"projectId\":1.0,", "\"projectId\":null,", "\"projectId\":18446744073709551617,")) {
            MockMvc fresh = cloud(true);
            assertEquals(0, turn(fresh, "WB_SEND", "one-number", null).path("code").asInt());
            for (int i = 0; i < 5; i++) assertEquals(0, turn(fresh, "WB_SEND", unreadable, "one-number", null).path("code").asInt());
            assertEquals("RATE_LIMITED", turn(fresh, "WB_SEND", unreadable, "one-number", null).path("kind").asText(), unreadable);
        }
    }

    /** 两份同时在路上，一份被拒、一份被收下：仍占一条；两份都被拒才退还。 */
    @Test
    void twoCopiesOnTheWayTakeOnePlaceUntilBothAreRefused() throws Exception {
        stream.connect(OWNER, DEVICE);
        for (boolean secondAccepted : List.of(true, false)) {
            MockMvc mvc = cloud(true);
            String asked = asking("WB_SEND", "\"projectId\":1,", "two-copies");
            MvcResult a = send(mvc, "owner", asked), b = send(mvc, "owner", asked);
            JsonNode taken = poll(mvc, "on");
            assertEquals(2, taken.size());
            String busy = "{\"ok\":false,\"code\":\"AI_BUSY\",\"error\":\"x\"}";
            giveBack(mvc, taken.path(0).path("id").asText(), "?deviceId=" + DEVICE, busy);
            giveBack(mvc, taken.path(1).path("id").asText(), "?deviceId=" + DEVICE, secondAccepted ? "{\"ok\":true,\"data\":{\"accepted\":true}}" : busy);
            answer(mvc, a);
            answer(mvc, b);
            for (int i = 0; i < (secondAccepted ? 5 : 6); i++) assertEquals(0, turn(mvc, "WB_SEND", "accepted-" + i, null).path("code").asInt());
            assertEquals("RATE_LIMITED", turn(mvc, "WB_SEND", "accepted-6", null).path("kind").asText(), "second accepted: " + secondAccepted);
        }
    }

    /** 别的请求占满名额时，也要停得下正在写的回答。 */
    @Test
    void stoppingGetsThroughWhenEverythingElseIsWaiting() throws Exception {
        stream.connect(OWNER, DEVICE);
        MockMvc mvc = cloud(true);
        for (int i = 0; i < MobileAssignmentRelayStore.MAX_PENDING_PER_USER; i++) send(mvc, "owner", body(DEVICE, "WB_HISTORY", Map.of("body", "{}")));
        assertEquals("RELAY_BUSY", answer(mvc, send(mvc, "owner", body(DEVICE, "WB_HISTORY", Map.of("body", "{}")))).path("kind").asText());
        MvcResult stopping = send(mvc, "owner", body(DEVICE, "WB_STOP", Map.of("body", "{}")));
        String id = null;
        for (JsonNode r : poll(mvc, "on")) if ("WB_STOP".equals(r.path("action").asText())) id = r.path("id").asText();
        assertNotNull(id, "the computer must be told to stop");
        giveBack(mvc, id, "?deviceId=" + DEVICE, "{\"ok\":true,\"data\":{\"stopped\":true}}");
        assertTrue(answer(mvc, stopping).path("data").path("stopped").asBoolean());
    }

    @Test
    void theAssistantsAndTheWorkbenchShareOneAllowance() throws Exception {
        stream.connect(OWNER, DEVICE);
        MockMvc mvc = cloud(true);
        for (int i = 0; i < 6; i++) ReflectionTestUtils.invokeMethod(sends, "reserveSend", OWNER);
        assertEquals("RATE_LIMITED", turn(mvc, "WB_SEND", "accepted-0", null).path("kind").asText());
    }

    @Test
    void whatNeverReachedTheComputerTakesNoPlaceAndWhatMayHaveDoes() throws Exception {
        MockMvc mvc = cloud(true);
        for (int i = 0; i < 8; i++) assertEquals("OFFLINE", turn(mvc, "WB_SEND", "offline-" + i, null).path("data").path("desktopStatus").asText());
        stream.connect(OWNER, DEVICE);
        MvcResult silent = send(mvc, "owner", body(DEVICE, "WB_SEND", Map.of("body", "{\"projectId\":1,\"requestId\":\"silent-1\"}")));
        assertEquals(1, poll(mvc, "on").size());
        assertEquals("TIMEOUT", answer(mvc, silent).path("data").path("desktopStatus").asText());
        for (int i = 0; i < 5; i++) assertEquals(0, turn(mvc, "WB_SEND", "accepted-" + i, null).path("code").asInt());
        assertEquals("RATE_LIMITED", turn(mvc, "WB_SEND", "accepted-5", null).path("kind").asText());
        assertEquals(0, turn(mvc, "WB_SEND", "silent-1", null).path("code").asInt(), "asking again about the uncertain one is free");
    }

    @Test
    void anotherAccountCannotReachThisComputerAndOddShapesAreRefused() throws Exception {
        stream.connect(OWNER, DEVICE);
        MockMvc mvc = cloud(true);
        JsonNode other = answer(mvc, send(mvc, "other", body(DEVICE, "WB_HELLO", Map.of("body", "{}"))));
        assertNotEquals("ONLINE", other.path("data").path("desktopStatus").asText());
        for (String odd : List.of(body(null, "WB_HELLO", Map.of()), body(DEVICE, "CHAT_SEND", Map.of()), body(DEVICE, "wb_hello", Map.of()),
                body(DEVICE, "WB_HELLO", Map.of("sig", "x".repeat(257))), body(DEVICE, "WB_HELLO", Map.of("body", Map.of("a", 1))),
                body(DEVICE, "WB_HELLO", Map.of("ts", "1")), body(DEVICE, "WB_HELLO", Map.of("body", "x".repeat(64 * 1024 + 1))))) {
            assertEquals("REQUEST_INVALID", answer(mvc, send(mvc, "owner", odd)).path("kind").asText());
        }
        assertTrue(poll(mvc, "on").isEmpty());
    }

    @Test
    void theServerLogsNoContent() throws Exception {
        stream.connect(OWNER, DEVICE);
        MockMvc mvc = cloud(true);
        Logger root = (Logger) LoggerFactory.getLogger("com.checkba");
        Level before = root.getLevel();
        ListAppender<ILoggingEvent> log = new ListAppender<>();
        log.start();
        root.setLevel(Level.TRACE);
        root.addAppender(log);
        try {
            MvcResult waiting = send(mvc, "owner", body(DEVICE, "WB_HELLO", Map.of("body", BODY, "sig", "canary-sig", "keyId", "canary-key", "name", "canary-name")));
            giveBack(mvc, poll(mvc, "on").path(0).path("id").asText(), "?deviceId=" + DEVICE, "{\"ok\":false,\"code\":\"DEVICE_NOT_ALLOWED\",\"error\":\"canary-reply\"}");
            answer(mvc, waiting);
            for (int i = 0; i < 8; i++) turn(mvc, "WB_SEND", "canary-id-" + i, i == 0 ? "AI_BUSY" : null);
            answer(mvc, send(mvc, "owner", "{\"params\": canary}"));
        } finally {
            root.detachAppender(log);
            root.setLevel(before);
        }
        assertFalse(log.list.isEmpty());
        for (ILoggingEvent e : log.list) assertFalse(e.getFormattedMessage().contains("canary"), e.getFormattedMessage());
    }

    // ---------------------------------------------------------------- 本机设置接口

    @Test
    void theSettingsRoutesNeedTheLocalUserAndPassTheChoiceOn() throws Exception {
        RemoteDeviceService service = mock(RemoteDeviceService.class);
        when(service.view()).thenReturn(Map.of("enabled", true));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new RemoteAccessController(service)).setControllerAdvice(new GlobalExceptionHandler()).build();
        assertEquals(4010, answer(mvc, mvc.perform(get("/api/remote-access")).andReturn()).path("code").asInt());
        verifyNoInteractions(service);
        for (MockHttpServletRequestBuilder r : List.of(get("/api/remote-access"),
                put("/api/remote-access").contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":true}"),
                put("/api/remote-access/keep-awake").contentType(MediaType.APPLICATION_JSON).content("{\"mode\":\"auto\"}"),
                post("/api/remote-access/adding"),
                post("/api/remote-access/pending/p1").contentType(MediaType.APPLICATION_JSON).content("{\"allow\":false}"),
                delete("/api/remote-access/devices/d1"))) {
            JsonNode b = answer(mvc, mvc.perform(r.header("X-Session-Id", "owner")).andReturn());
            assertTrue(b.path("data").path("enabled").asBoolean(), b.toString());
        }
        verify(service).setEnabled(true);
        verify(service).setKeepAwake("auto");
        verify(service).startAdding();
        verify(service).decide("p1", false);
        verify(service).revoke("d1");
        JsonNode vague = answer(mvc, mvc.perform(post("/api/remote-access/pending/p1").contentType(MediaType.APPLICATION_JSON)
                .content("{}").header("X-Session-Id", "owner")).andReturn());
        assertEquals(1, vague.path("code").asInt());
        verify(service, times(1)).decide(any(), anyBoolean());
    }
}
