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
        return MockMvcBuilders.standaloneSetup(new MobileWorkbenchController(new MobileWorkbenchRelayService(inbox, enabled)),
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
                "PROJECT_GONE", "CONVERSATION_GONE", "CONTENT_WITHHELD")) {
            MvcResult waiting = send(mvc, "owner", body(DEVICE, "WB_HELLO", Map.of("body", "{}")));
            giveBack(mvc, poll(mvc, "on").path(0).path("id").asText(), "?deviceId=" + DEVICE, "{\"ok\":false,\"code\":\"" + kind + "\",\"error\":\"x\"}");
            JsonNode b = answer(mvc, waiting);
            assertEquals(List.of("1", kind), List.of(b.path("code").asText(), b.path("kind").asText()));
            assertTrue(b.path("message").asText().length() > 4, b.toString());
        }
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
