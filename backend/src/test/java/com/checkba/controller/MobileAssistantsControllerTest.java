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
import com.checkba.service.mobile.DesktopStreamService;
import com.checkba.service.mobile.MobileAssignmentInboxService;
import com.checkba.service.mobile.MobileAssignmentRelayStore;
import com.checkba.service.mobile.MobileAssistantsRelayService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** 手机「助理」的云端一侧（dev-board#2588 S4）：开关、转发、门铃、旧桌面、超时、越权、限流、日志无正文。 */
class MobileAssistantsControllerTest {

    static final Long OWNER = 7001L;
    static final Long OTHER = 7002L;
    static final String DEVICE = "desktop-a";
    static final String SECRET = "宏达案的底价是三百万";

    final ObjectMapper json = new ObjectMapper();
    final AtomicLong now = new AtomicLong(1_000_000L);
    DesktopStreamService stream;
    MobileAssignmentRelayStore store;
    MobileDeviceStateRepository devices;
    final String owner = "owner-session";
    final String other = "other-session";
    Object sessionsBefore;
    Object identityBefore;

    @BeforeEach
    void setUp() {
        LangText.reset();
        stream = spy(new DesktopStreamService());
        store = new MobileAssignmentRelayStore();
        devices = mock(MobileDeviceStateRepository.class);
        // 不用 mockStatic：手机的请求跑在另一条线程上
        com.checkba.service.UserSessionService sessions = mock(com.checkba.service.UserSessionService.class);
        when(sessions.resolveUserId(owner)).thenReturn(OWNER);
        when(sessions.resolveUserId(other)).thenReturn(OTHER);
        sessionsBefore = ReflectionTestUtils.getField(AuthController.class, "staticUserSessionService");
        identityBefore = ReflectionTestUtils.getField(AuthController.class, "staticLocalIdentityService");
        ReflectionTestUtils.setField(AuthController.class, "staticUserSessionService", sessions);
        ReflectionTestUtils.setField(AuthController.class, "staticLocalIdentityService", null);
        MobileDeviceState d = new MobileDeviceState();
        d.setUserId(OWNER);
        d.setDeviceId(DEVICE);
        d.setDeviceName("办公室的电脑");
        d.setLastSeenAt(LocalDateTime.now());
        when(devices.findByUserId(OWNER)).thenReturn(List.of(d));
    }

    @AfterEach
    void tearDown() {
        ReflectionTestUtils.setField(AuthController.class, "staticUserSessionService", sessionsBefore);
        ReflectionTestUtils.setField(AuthController.class, "staticLocalIdentityService", identityBefore);
        LangText.reset();
    }

    private MockMvc cloud(boolean enabled, long waitMillis) {
        MobileAssignmentInboxService inbox = new MobileAssignmentInboxService(false, null, null, null, null, null,
                stream, store, devices, mock(MobileProjectDirRepository.class), Clock.systemDefaultZone(), waitMillis);
        return MockMvcBuilders.standaloneSetup(
                        new MobileAssistantsController(new MobileAssistantsRelayService(false, inbox, null, enabled, now::get)),
                        new MobileAssignmentInboxController(inbox, store))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private JsonNode call(MockMvc mvc, MockHttpServletRequestBuilder request, String session) throws Exception {
        if (session != null) request.header("X-Session-Id", session);
        return json.readTree(mvc.perform(request).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static MockHttpServletRequestBuilder send(String text) {
        return post("/api/mobile/assistants/1/chat").contentType(MediaType.APPLICATION_JSON).characterEncoding("UTF-8")
                .content("{\"requestId\":\"3f0f8a52-6d2b-4d0e-9b57-0c8f2f7a1d11\",\"conversationId\":\"c1\",\"text\":\"" + text + "\"}");
    }

    private JsonNode poll(MockMvc mvc, String capability) throws Exception {
        String url = "/api/mobile/assignments/relay/requests?deviceId=" + DEVICE + (capability == null ? "" : "&assistants=" + capability);
        for (int i = 0; i < 200; i++) {
            JsonNode taken = call(mvc, get(url), owner).path("requests");
            if (!taken.isEmpty()) return taken.get(0);
            Thread.sleep(10);
        }
        return null;
    }

    /** 手机发一次请求，桌面用 capability 取件并按 reply 回，返回手机收到的。 */
    private JsonNode roundTrip(MockMvc mvc, MockHttpServletRequestBuilder request, Function<JsonNode, String> reply) throws Exception {
        CompletableFuture<JsonNode> phone = CompletableFuture.supplyAsync(() -> {
            try {
                return call(mvc, request, owner);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        JsonNode taken = poll(mvc, "on");
        assertNotNull(taken);
        call(mvc, post("/api/mobile/assignments/relay/" + taken.path("id").asText() + "/result")
                .contentType(MediaType.APPLICATION_JSON).characterEncoding("UTF-8").content(reply.apply(taken)), owner);
        return phone.get();
    }

    @Test
    void signedOutIs4010AndTheSwitchOffIsItsOwnKind() throws Exception {
        stream.connect(OWNER, DEVICE);
        MockMvc off = cloud(false, 200);
        assertEquals(4010, call(off, get("/api/mobile/assistants"), null).path("code").asInt());
        for (MockHttpServletRequestBuilder r : List.of(get("/api/mobile/assistants"), get("/api/mobile/assistants/1/assignments"),
                get("/api/mobile/assistants/1/chat"), send("你好"))) {
            JsonNode body = call(off, r, owner);
            assertEquals(1, body.path("code").asInt());
            assertEquals("ASSISTANTS_DISABLED", body.path("kind").asText());
        }
        assertTrue(store.take(OWNER, DEVICE, "on").isEmpty(), "nothing is handed to the desktop");
    }

    @Test
    void aRequestRingsTheDesktopAndItsAnswerComesBackInTheOnlineShell() throws Exception {
        stream.connect(OWNER, DEVICE);
        MockMvc mvc = cloud(true, 5_000);
        JsonNode[] seen = new JsonNode[1];
        JsonNode body = roundTrip(mvc, send("举证还缺什么？"), taken -> {
            seen[0] = taken;
            return "{\"ok\":true,\"data\":{\"conversationId\":\"c1\",\"accepted\":true}}";
        });
        assertEquals("CHAT_SEND", seen[0].path("action").asText());
        assertEquals("举证还缺什么？", seen[0].path("params").path("text").asText());
        assertEquals(1, seen[0].path("params").path("assistantId").asInt());
        assertTrue(seen[0].path("params").path("userId").isMissingNode());
        verify(stream).nudge(OWNER, DEVICE, "assignment");
        assertEquals(0, body.path("code").asInt());
        JsonNode data = body.path("data");
        assertTrue(data.path("accepted").asBoolean() && data.path("desktopOnline").asBoolean());
        assertEquals(List.of("ONLINE", DEVICE, "办公室的电脑", "c1"), List.of(data.path("desktopStatus").asText(),
                data.path("deviceId").asText(), data.path("deviceName").asText(), data.path("conversationId").asText()));
        assertEquals("STALE", store.complete(OWNER, seen[0].path("id").asText(), Map.of("ok", true)).name(), "answered once");
    }

    @Test
    void theDesktopsRefusalsKeepTheirKind() throws Exception {
        stream.connect(OWNER, DEVICE);
        MockMvc mvc = cloud(true, 5_000);
        JsonNode busy = roundTrip(mvc, send("你好"), t -> "{\"ok\":false,\"code\":\"ASSISTANT_BUSY\",\"error\":\"x\"}");
        assertEquals(List.of("1", "ASSISTANT_BUSY", "它还在回答，请稍等。"),
                List.of(busy.path("code").asText(), busy.path("kind").asText(), busy.path("message").asText()));
        for (MockHttpServletRequestBuilder r : List.of(get("/api/mobile/assistants/9/chat"), get("/api/mobile/assignments/inbox?assistantId=9"))) {
            JsonNode gone = roundTrip(mvc, r, t -> "{\"ok\":false,\"code\":\"ASSISTANT_GONE\",\"error\":\"x\"}");
            assertEquals(List.of("ASSISTANT_GONE", "这个助理不存在"), List.of(gone.path("kind").asText(), gone.path("message").asText()));
        }
        for (String kind : List.of("NO_BALANCE", "NOT_SIGNED_IN")) {
            JsonNode account = roundTrip(mvc, send("你好"), t -> "{\"ok\":false,\"code\":\"" + kind + "\",\"error\":\"桌面的话\"}");
            assertEquals(List.of(kind, "桌面的话"), List.of(account.path("kind").asText(), account.path("message").asText()));
        }
        JsonNode refused = roundTrip(mvc, get("/api/mobile/assistants/9/chat"), t -> "{\"ok\":false,\"code\":\"SOMETHING\",\"error\":\"没找到\"}");
        assertEquals("没找到", refused.path("message").asText());
        assertFalse(refused.has("kind"));
    }

    @Test
    void anOutdatedDesktopIsToldToUpdateAndOneWithTheSwitchOffIsNot() throws Exception {
        stream.connect(OWNER, DEVICE);
        MockMvc mvc = cloud(true, 5_000);
        for (String capability : new String[]{null, "off"}) {
            CompletableFuture<JsonNode> phone = CompletableFuture.supplyAsync(() -> {
                try {
                    return call(mvc, get("/api/mobile/assistants"), owner);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            while (!phone.isDone()) {
                String url = "/api/mobile/assignments/relay/requests?deviceId=" + DEVICE + (capability == null ? "" : "&assistants=off");
                assertTrue(call(mvc, get(url), owner).path("requests").isEmpty(), "never handed over");
                Thread.sleep(10);
            }
            JsonNode body = phone.get();
            if (capability == null) {
                assertEquals("UPDATE_REQUIRED", body.path("data").path("desktopStatus").asText());
                assertFalse(body.path("data").path("desktopOnline").asBoolean());
                assertTrue(body.path("data").path("pendingTotal").isNull());
            } else {
                assertEquals("ASSISTANTS_DISABLED", body.path("kind").asText());
            }
        }
        JsonNode future = roundTrip(mvc, get("/api/mobile/assistants"), t -> "{\"ok\":false,\"code\":\"UNKNOWN_ACTION\",\"error\":\"x\"}");
        assertEquals("UPDATE_REQUIRED", future.path("data").path("desktopStatus").asText());
    }

    @Test
    void anOutdatedDesktopsUnfilteredInboxIsNotPassedOffAsOneAssistants() throws Exception {
        stream.connect(OWNER, DEVICE);
        MockMvc mvc = cloud(true, 5_000);
        String everything = "{\"ok\":true,\"data\":{\"pendingCount\":4,\"unreadCount\":4,\"totalCount\":4,\"projects\":[],\"entries\":[{\"id\":1}]}}";
        for (String capability : new String[]{null, "on"}) {
            CompletableFuture<JsonNode> phone = CompletableFuture.supplyAsync(() -> {
                try {
                    return call(mvc, get("/api/mobile/assignments/inbox?assistantId=2"), owner);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            JsonNode taken = poll(mvc, capability);
            assertEquals(2, taken.path("params").path("assistantId").asInt());
            store.complete(OWNER, taken.path("id").asText(), json.readValue(everything, Map.class));
            JsonNode data = phone.get().path("data");
            assertEquals(capability == null ? "UPDATE_REQUIRED" : "ONLINE", data.path("desktopStatus").asText());
            assertEquals(capability == null ? 0 : 1, data.path("entries").size());
        }
    }

    @Test
    void offlineAndTimeoutGiveEmptyDataAndAReplyThatComesTooLateIsStale() throws Exception {
        MockMvc mvc = cloud(true, 100);
        JsonNode offline = call(mvc, get("/api/mobile/assistants"), owner).path("data");
        assertEquals("OFFLINE", offline.path("desktopStatus").asText());
        assertTrue(offline.path("assistants").isArray() && offline.path("pendingTotal").isNull());
        assertEquals("NO_DESKTOP", call(mvc, get("/api/mobile/assistants"), other).path("data").path("desktopStatus").asText());

        stream.connect(OWNER, DEVICE);
        assertEquals("UPDATE_REQUIRED", call(mvc, get("/api/mobile/assistants"), owner).path("data").path("desktopStatus").asText(),
                "connected, but has never come for a request: a version from before the relay");
        store.take(OWNER, DEVICE, "on");
        JsonNode sent = call(mvc, send("你好"), owner).path("data");
        assertEquals("TIMEOUT", sent.path("desktopStatus").asText());
        assertFalse(sent.path("accepted").asBoolean());
        assertTrue(store.take(OWNER, DEVICE, "on").isEmpty(), "a timed-out message is withdrawn, not delivered later");
        JsonNode late = call(mvc, post("/api/mobile/assignments/relay/gone/result")
                .contentType(MediaType.APPLICATION_JSON).content("{\"ok\":true}"), owner);
        assertTrue(late.path("stale").asBoolean());
    }

    @Test
    void anotherUserCanNeitherTakeNorAnswerIt() throws Exception {
        MockMvc mvc = cloud(true, 5_000);
        MobileAssignmentRelayStore.Pending pending = store.submit(OWNER, DEVICE, "CHAT_SEND", Map.of("text", SECRET));
        assertTrue(call(mvc, get("/api/mobile/assignments/relay/requests?assistants=on&deviceId=" + DEVICE), other).path("requests").isEmpty());
        int status = mvc.perform(post("/api/mobile/assignments/relay/" + pending.id() + "/result").header("X-Session-Id", other)
                .contentType(MediaType.APPLICATION_JSON).content("{\"ok\":true}")).andReturn().getResponse().getStatus();
        assertEquals(403, status);
        assertFalse(pending.future().isDone());
    }

    @Test
    void sixMessagesAMinutePerUser() throws Exception {
        MockMvc mvc = cloud(true, 100);
        for (int i = 0; i < 6; i++) assertEquals(0, call(mvc, send("你好"), owner).path("code").asInt());
        JsonNode seventh = call(mvc, send("你好"), owner);
        assertEquals(List.of("1", "RATE_LIMITED"), List.of(seventh.path("code").asText(), seventh.path("kind").asText()));
        assertEquals(0, call(mvc, send("你好"), other).path("code").asInt());
        assertEquals(0, call(mvc, get("/api/mobile/assistants/1/chat"), owner).path("code").asInt(), "reading is not limited");
        now.addAndGet(60_000);
        assertEquals(0, call(mvc, send("你好"), owner).path("code").asInt());
    }

    @Test
    void malformedInputNeverReachesTheDesktop() throws Exception {
        stream.connect(OWNER, DEVICE);
        MockMvc mvc = cloud(true, 100);
        for (MockHttpServletRequestBuilder bad : List.of(send(""), send("长".repeat(8_001)),
                get("/api/mobile/assistants/1/chat?conversationId=../x"), get("/api/mobile/assistants/1/chat?after=m1"),
                get("/api/mobile/assistants/0/chat"),
                post("/api/mobile/assistants/1/chat/answer").contentType(MediaType.APPLICATION_JSON).content("{\"conversationId\":\"c1\"}"),
                post("/api/mobile/assistants/1/chat/stop").contentType(MediaType.APPLICATION_JSON).content("{}"))) {
            assertEquals(1, call(mvc, bad, owner).path("code").asInt());
        }
        verify(stream, never()).nudge(anyLong(), anyString(), anyString());
    }

    @Test
    void theCloudLogsNeverContainWhatWasSaid() throws Exception {
        stream.connect(OWNER, DEVICE);
        MockMvc mvc = cloud(true, 5_000);
        Logger ours = (Logger) LoggerFactory.getLogger("com.checkba");
        Level before = ours.getLevel();
        ListAppender<ILoggingEvent> log = new ListAppender<>();
        log.start();
        ours.setLevel(Level.TRACE);
        ours.addAppender(log);
        try {
            roundTrip(mvc, send(SECRET), t -> "{\"ok\":true,\"data\":{\"conversationId\":\"c1\",\"accepted\":true}}");
            roundTrip(mvc, get("/api/mobile/assistants/1/chat?conversationId=c1"),
                    t -> "{\"ok\":true,\"data\":{\"messages\":[{\"id\":\"1\",\"role\":\"assistant\",\"text\":\"" + SECRET + "\"}]}}");
            JsonNode refused = roundTrip(mvc, send(SECRET), t -> "{\"ok\":false,\"error\":\"" + SECRET + "\"}");
            assertEquals(SECRET, refused.path("message").asText());
        } finally {
            ours.detachAppender(log);
            ours.setLevel(before);
        }
        assertTrue(log.list.stream().anyMatch(e -> e.getFormattedMessage().contains("CHAT_SEND")), "the relay did log");
        for (ILoggingEvent e : log.list) {
            assertFalse(e.getFormattedMessage().contains("三百万"), e.getFormattedMessage());
            assertTrue(e.getThrowableProxy() == null || !String.valueOf(e.getThrowableProxy().getMessage()).contains("三百万"));
        }
    }
}
