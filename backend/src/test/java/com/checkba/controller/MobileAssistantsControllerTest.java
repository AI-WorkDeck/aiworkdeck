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
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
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
        MvcResult result = mvc.perform(request).andReturn();
        if (result.getRequest().isAsyncStarted()) result = mvc.perform(asyncDispatch(result)).andReturn();
        return json.readTree(result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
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

    private static MockHttpServletRequestBuilder result(String id, byte[] body) {
        return post("/api/mobile/assignments/relay/" + id + "/result?deviceId=" + DEVICE).contentType(MediaType.APPLICATION_JSON).content(body);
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
        call(mvc, result(taken.path("id").asText(), reply.apply(taken).getBytes(java.nio.charset.StandardCharsets.UTF_8)), owner);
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
        assertEquals("STALE", store.complete(OWNER, DEVICE, seen[0].path("id").asText(), Map.of("ok", true)).name(), "answered once");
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
        for (String kind : List.of("NO_BALANCE", "NOT_SIGNED_IN", "LOCAL_ONLY_CHAT", "LOCAL_ONLY_UNCHECKED")) {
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
        assertEquals("TIMEOUT", call(mvc, get("/api/mobile/assistants"), owner).path("data").path("desktopStatus").asText(),
                "has not come for a request: the relay is off there, or the cloud has just restarted; an update would not help");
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

    /** ProjectOwnershipScanTest 的名单登记这五条路由时以此为据：别人的助理编号和设备编号都到不了那台电脑。 */
    @Test
    void someoneElsesAssistantAndDeviceIdNeverReachTheirDesktop() throws Exception {
        stream.connect(OWNER, DEVICE);
        MockMvc mvc = cloud(true, 5_000);
        String c = "\"conversationId\":\"c1\",\"deviceId\":\"" + DEVICE + "\"";
        for (MockHttpServletRequestBuilder r : List.of(
                get("/api/mobile/assistants/1/assignments?deviceId=" + DEVICE),
                get("/api/mobile/assistants/1/chat?conversationId=c1&deviceId=" + DEVICE),
                post("/api/mobile/assistants/1/chat").content("{\"requestId\":\"r1\",\"text\":\"hi\"," + c + "}"),
                post("/api/mobile/assistants/1/chat/answer").content("{\"questionId\":\"q\",\"optionId\":\"o1\"," + c + "}"),
                post("/api/mobile/assistants/1/chat/stop").content("{" + c + "}"))) {
            JsonNode data = call(mvc, r.contentType(MediaType.APPLICATION_JSON), other).path("data");
            assertEquals("NO_DESKTOP", data.path("desktopStatus").asText());
            assertFalse(data.path("desktopOnline").asBoolean(true));
        }
        assertTrue(store.take(OWNER, DEVICE, "on").isEmpty());
        verify(stream, never()).nudge(anyLong(), anyString(), anyString());
    }

    private static final Function<JsonNode, String> ACCEPTED =
            t -> "{\"ok\":true,\"data\":{\"conversationId\":\"c1\",\"accepted\":true}}";

    @Test
    void sixMessagesAMinutePerUser() throws Exception {
        stream.connect(OWNER, DEVICE);
        MockMvc mvc = cloud(true, 5_000);
        for (int i = 0; i < 6; i++) assertTrue(roundTrip(mvc, send("你好"), ACCEPTED).path("data").path("accepted").asBoolean());
        JsonNode seventh = call(mvc, send("你好"), owner);
        assertEquals(List.of("1", "RATE_LIMITED"), List.of(seventh.path("code").asText(), seventh.path("kind").asText()));
        assertEquals(0, call(mvc, send("你好"), other).path("code").asInt());
        assertEquals(0, roundTrip(mvc, get("/api/mobile/assistants/1/chat"), ACCEPTED).path("code").asInt(), "reading is not limited");
        now.addAndGet(60_000);
        assertEquals(0, roundTrip(mvc, send("你好"), ACCEPTED).path("code").asInt());
    }

    /** dev-board#1918：电脑没收到的不占那 6 次。 */
    @Test
    void messagesTheComputerNeverReceivedAreNotCounted() throws Exception {
        MockMvc mvc = cloud(true, 5_000);
        MockMvc impatient = cloud(true, 50);
        for (int i = 0; i < 7; i++) {
            assertEquals("OFFLINE", call(mvc, send("你好"), owner).path("data").path("desktopStatus").asText());
        }
        stream.connect(OWNER, DEVICE);
        for (int i = 0; i < 7; i++) {
            assertEquals("TIMEOUT", call(impatient, send("你好"), owner).path("data").path("desktopStatus").asText(), "never collected");
        }
        for (int i = 0; i < 6; i++) assertEquals(0, roundTrip(mvc, send("你好"), ACCEPTED).path("code").asInt());
        assertEquals("RATE_LIMITED", call(mvc, send("你好"), owner).path("kind").asText());
    }

    /** 电脑取走了却没回话：可能已经在花钱回答，照样算一次。 */
    @Test
    void aMessageThatWasCollectedCountsEvenWithoutAnAnswer() throws Exception {
        stream.connect(OWNER, DEVICE);
        MockMvc mvc = cloud(true, 300);
        for (int i = 0; i < 6; i++) {
            MvcResult phone = mvc.perform(send("你好").header("X-Session-Id", owner)).andReturn();
            assertNotNull(poll(mvc, "on"));
            assertEquals("TIMEOUT", json.readTree(mvc.perform(asyncDispatch(phone)).andReturn().getResponse().getContentAsString())
                    .path("data").path("desktopStatus").asText());
        }
        assertEquals("RATE_LIMITED", call(mvc, send("你好"), owner).path("kind").asText());
    }

    /** 电脑不在线也不能无限打这个接口：每人每分钟 30 次，超出才说太频繁。 */
    @Test
    void theRouteItselfIsStillProtectedWhileTheComputerIsOffline() throws Exception {
        MockMvc mvc = cloud(true, 100);
        for (int i = 0; i < 30; i++) {
            assertEquals("OFFLINE", call(mvc, send("你好"), owner).path("data").path("desktopStatus").asText());
        }
        assertEquals("RATE_LIMITED", call(mvc, send("你好"), owner).path("kind").asText());
        assertEquals(0, call(mvc, send("你好"), other).path("code").asInt());
        now.addAndGet(60_000);
        assertEquals("OFFLINE", call(mvc, send("你好"), owner).path("data").path("desktopStatus").asText());
    }

    /** dev-board#1918：按门铃时才发现连接断了，马上说离线，不让手机白等 30 秒。 */
    @Test
    void aComputerFoundGoneWhileRingingIsOfflineAtOnce() throws Exception {
        MockMvc mvc = cloud(true, 5_000);
        for (MockHttpServletRequestBuilder r : List.of(get("/api/mobile/assistants"), send("你好"),
                get("/api/mobile/assignments/inbox"), get("/api/mobile/assignments/inbox/3"),
                post("/api/mobile/assignments/inbox/3/decision").contentType(MediaType.APPLICATION_JSON).content("{\"decision\":\"IGNORED\"}"))) {
            stream.connect(OWNER, DEVICE).complete();
            long asked = System.nanoTime();
            JsonNode data = call(mvc, r, owner).path("data");
            assertEquals("OFFLINE", data.path("desktopStatus").asText());
            assertFalse(data.path("desktopOnline").asBoolean());
            assertTrue(System.nanoTime() - asked < 2_500_000_000L, "does not sit out the wait");
            assertTrue(store.take(OWNER, DEVICE, "on").isEmpty(), "withdrawn: a computer coming back later must not act on it");
        }
    }

    /** 门铃断了、但正在主动取件的电脑：门铃没送到不等于离线。 */
    @Test
    void aComputerThatIsCollectingByItselfIsStillReached() throws Exception {
        MockMvc mvc = cloud(true, 5_000);
        String polling = "/api/mobile/assignments/relay/requests?assistants=on&polling=1&deviceId=" + DEVICE;
        assertTrue(call(mvc, get(polling), owner).path("requests").isEmpty());
        JsonNode data = roundTrip(mvc, send("你好"), ACCEPTED).path("data");
        assertEquals("ONLINE", data.path("desktopStatus").asText());
        assertTrue(data.path("accepted").asBoolean());
    }

    /** 每 60 秒兜底来一次的取件（旧版本只有这种）不算在线：下一次可能在一分钟以后。 */
    @Test
    void anOrdinaryCollectionDoesNotMakeAComputerOnline() throws Exception {
        MockMvc mvc = cloud(true, 100);
        call(mvc, get("/api/mobile/assignments/relay/requests?assistants=on&deviceId=" + DEVICE), owner);
        assertEquals("OFFLINE", call(mvc, get("/api/mobile/assistants"), owner).path("data").path("desktopStatus").asText());
    }

    /** 门铃断开的同一刻电脑已经把请求取走了：等它的答复，不说离线。 */
    @Test
    void aRequestAlreadyCollectedWaitsForItsAnswerEvenIfTheDoorbellIsGone() throws Exception {
        stream.connect(OWNER, DEVICE);
        MockMvc mvc = cloud(true, 5_000);
        String[] id = new String[1];
        doAnswer(i -> {
            id[0] = (String) store.take(OWNER, DEVICE, "on").get(0).get("id");
            stream.closeAllOnShutdown();
            return false;
        }).when(stream).nudge(OWNER, DEVICE, "assignment");
        MvcResult phone = mvc.perform(send("你好").header("X-Session-Id", owner)).andReturn();
        assertNotNull(id[0]);
        store.complete(OWNER, DEVICE, id[0], Map.of("ok", true, "data", Map.of("accepted", true)));
        JsonNode data = json.readTree(mvc.perform(asyncDispatch(phone)).andReturn().getResponse().getContentAsString()).path("data");
        assertEquals("ONLINE", data.path("desktopStatus").asText());
        assertTrue(data.path("accepted").asBoolean());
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

    // ---------------------------------------------------------------- waiting, sizes, logs (security review)

    @Test
    void waitingForTheDesktopHoldsNoThreadAndTheFifthAtOnceIsAskedToRetry() throws Exception {
        stream.connect(OWNER, DEVICE);
        MockMvc mvc = cloud(true, 5_000);
        long before = System.nanoTime();
        List<MvcResult> waiting = new ArrayList<>();
        for (int i = 0; i < 3; i++) waiting.add(mvc.perform(get("/api/mobile/assistants").header("X-Session-Id", owner)).andReturn());
        waiting.add(mvc.perform(get("/api/mobile/assignments/inbox").header("X-Session-Id", owner)).andReturn());
        assertTrue(System.nanoTime() - before < 4_000_000_000L, "returned while the desktop has not answered");
        for (MvcResult r : waiting) assertTrue(r.getRequest().isAsyncStarted());
        for (MockHttpServletRequestBuilder r : List.of(get("/api/mobile/assistants"), get("/api/mobile/assignments/inbox"))) {
            JsonNode fifth = call(mvc, r, owner);
            assertEquals(List.of("1", "RELAY_BUSY"), List.of(fifth.path("code").asText(), fifth.path("kind").asText()));
        }
        for (var request : store.take(OWNER, DEVICE, "on")) {
            store.complete(OWNER, DEVICE, (String) request.get("id"), Map.of("ok", true, "data", Map.of()));
        }
        for (MvcResult r : waiting) {
            assertEquals("ONLINE", json.readTree(mvc.perform(asyncDispatch(r)).andReturn().getResponse().getContentAsString())
                    .path("data").path("desktopStatus").asText());
        }
        assertTrue(mvc.perform(get("/api/mobile/assistants").header("X-Session-Id", owner)).andReturn().getRequest().isAsyncStarted(), "free again");
    }

    private static MobileDeviceState device(String id, int minutesAgo) {
        MobileDeviceState d = new MobileDeviceState();
        d.setUserId(OWNER);
        d.setDeviceId(id);
        d.setDeviceName(id);
        d.setLastSeenAt(LocalDateTime.now().minusMinutes(minutesAgo));
        return d;
    }

    /** 手机这次请求按了哪台电脑的门铃（没人答，等到超时）。 */
    private String asked(MockMvc mvc, String path) throws Exception {
        clearInvocations(stream);
        call(mvc, get(path), owner);
        org.mockito.ArgumentCaptor<String> rung = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(stream).nudge(eq(OWNER), rung.capture(), eq("assignment"));
        return rung.getValue();
    }

    /** 走查：同账户两台电脑在线，更活跃的那台是旧版本，手机一直被告知要更新。 */
    @Test
    void anOlderComputerOnlineDoesNotStandInFrontOfOneThatKnowsAssistants() throws Exception {
        when(devices.findByUserId(OWNER)).thenReturn(List.of(device("old", 0), device("off", 1), device("new-b", 3), device("new-a", 2), device("asleep", 0)));
        for (String id : List.of("old", "off", "new-a", "new-b")) stream.connect(OWNER, id);
        MockMvc mvc = cloud(true, 50);
        store.take(OWNER, "old", null);
        store.take(OWNER, "off", "off");
        store.take(OWNER, "asleep", "on");
        assertEquals("new-a", asked(mvc, "/api/mobile/assistants"), "not heard from yet: may well know them");
        store.take(OWNER, "new-b", "on");
        assertEquals("new-b", asked(mvc, "/api/mobile/assistants"));
        store.take(OWNER, "new-a", "on");
        for (String path : List.of("/api/mobile/assistants", "/api/mobile/assistants/1/chat", "/api/mobile/assignments/inbox?assistantId=1")) {
            assertEquals("new-a", asked(mvc, path), path + ": the latest active of the two");
        }
        // 收件箱三个老动作照旧；指明了设备的照手机说的
        assertEquals("old", asked(mvc, "/api/mobile/assignments/inbox"));
        assertEquals("old", asked(mvc, "/api/mobile/assignments/inbox/7"));
        assertEquals("old", asked(mvc, "/api/mobile/assistants?deviceId=old"));
        store.take(OWNER, "new-a", null);
        store.take(OWNER, "new-b", null);
        assertEquals("old", asked(mvc, "/api/mobile/assistants"), "none knows them: the usual one says so");
    }

    /** 0.95 / 0.96 连着门铃却从不取件：不能挡在会立刻答复的电脑前面，让手机每次都等满超时。 */
    @Test
    void aComputerThatNeverCollectsRequestsComesLast() throws Exception {
        when(devices.findByUserId(OWNER)).thenReturn(List.of(device("silent", 0), device("off", 1), device("v97", 2)));
        for (String id : List.of("silent", "off", "v97")) stream.connect(OWNER, id);
        MockMvc mvc = cloud(true, 50);
        store.take(OWNER, "off", "off");
        store.take(OWNER, "v97", null);
        doReturn(90_000L).when(stream).onlineMs(OWNER, "silent");
        assertEquals("silent", asked(mvc, "/api/mobile/assistants"), "just connected: may still come for its requests");
        doReturn(90_001L).when(stream).onlineMs(OWNER, "silent");
        assertEquals("off", asked(mvc, "/api/mobile/assistants"), "answers at once");
        store.take(OWNER, "silent", "on");
        assertEquals("silent", asked(mvc, "/api/mobile/assistants"), "it does collect them");
    }

    @Test
    void theAnswerIsInThePhonesLanguageNotTheDesktops() throws Exception {
        stream.connect(OWNER, DEVICE);
        MockMvc mvc = cloud(true, 5_000);
        MvcResult[] phone = new MvcResult[1];
        com.checkba.service.AppLanguageScope.run("en-US", () -> {
            try {
                phone[0] = mvc.perform(send("hi").header("X-Session-Id", owner)).andReturn();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        String id = poll(mvc, "on").path("id").asText();
        com.checkba.service.AppLanguageScope.run("zh-CN", () -> store.complete(OWNER, DEVICE, id, Map.of("ok", false, "code", "ASSISTANT_BUSY")));
        assertEquals("Still answering. One moment.",
                json.readTree(mvc.perform(asyncDispatch(phone[0])).andReturn().getResponse().getContentAsString()).path("message").asText());
    }

    @Test
    void anOversizedOrUnreadableResultIsRefusedAndThePhoneIsToldAtOnce() throws Exception {
        stream.connect(OWNER, DEVICE);
        MockMvc mvc = cloud(true, 5_000);
        Map<Integer, byte[]> bad = new java.util.LinkedHashMap<>();
        bad.put(413, new byte[MobileAssignmentInboxController.MAX_RESULT_BYTES + 1]);
        bad.put(400, "{\"ok\":tru".getBytes());
        for (var e : bad.entrySet()) {
            MvcResult phone = mvc.perform(get("/api/mobile/assistants/1/chat").header("X-Session-Id", owner)).andReturn();
            String id = poll(mvc, "on").path("id").asText();
            assertEquals(e.getKey(), mvc.perform(result(id, e.getValue()).header("X-Session-Id", owner)).andReturn().getResponse().getStatus());
            assertEquals(1, json.readTree(mvc.perform(asyncDispatch(phone)).andReturn().getResponse().getContentAsString()).path("code").asInt());
        }
        MobileAssignmentRelayStore.Pending pending = store.submit(OWNER, DEVICE, "CHAT_HISTORY", Map.of());
        assertEquals(413, mvc.perform(post("/api/mobile/assignments/relay/" + pending.id() + "/result?deviceId=" + DEVICE)
                .header("X-Session-Id", owner)).andReturn().getResponse().getStatus(), "no Content-Length");
    }

    @Test
    void aResultIsNotEvenReadUnlessTheRequestWasGivenToThatUserAndDevice() throws Exception {
        MobileAssignmentRelayStore.Pending pending = store.submit(OWNER, DEVICE, "CHAT_HISTORY", Map.of());
        MobileAssignmentInboxController controller = new MobileAssignmentInboxController(null, store);
        String[][] strangers = {{other, DEVICE, "403"}, {owner, "desktop-b", "403"}, {owner, null, "403"}};
        for (String[] who : strangers) {
            jakarta.servlet.http.HttpServletRequest request = mock(jakarta.servlet.http.HttpServletRequest.class);
            when(request.getContentLengthLong()).thenReturn(1_000L);
            assertEquals(Integer.parseInt(who[2]), controller.relayResult(pending.id(), who[1], who[0], request).getStatusCode().value());
            verify(request, never()).getInputStream();
        }
        assertFalse(pending.future().isDone());
        // 声明的大小不可信：读的时候再硬顶一次
        jakarta.servlet.http.HttpServletRequest lying = mock(jakarta.servlet.http.HttpServletRequest.class);
        when(lying.getContentLengthLong()).thenReturn(10L);
        when(lying.getInputStream()).thenReturn(new org.springframework.mock.web.DelegatingServletInputStream(
                new java.io.ByteArrayInputStream(new byte[MobileAssignmentInboxController.MAX_RESULT_BYTES + 5])));
        assertEquals(413, controller.relayResult(pending.id(), DEVICE, owner, lying).getStatusCode().value());
    }

    @Test
    void theCloudCapsAConversationItself() throws Exception {
        stream.connect(OWNER, DEVICE);
        MockMvc mvc = cloud(true, 5_000);
        JsonNode data = roundTrip(mvc, get("/api/mobile/assistants/1/chat"), t -> {
            StringBuilder rows = new StringBuilder();
            for (int i = 0; i < 130; i++) {
                rows.append(i == 0 ? "" : ",").append("{\"id\":\"").append(i).append("\",\"truncated\":false,\"text\":\"")
                        .append(i == 129 ? "长".repeat(20_001) : "短").append("\"}");
            }
            return "{\"ok\":true,\"data\":{\"messages\":[" + rows + "]}}";
        }).path("data");
        assertEquals(100, data.path("messages").size());
        assertTrue(data.path("truncated").asBoolean());
        assertEquals("30", data.path("messages").get(0).path("id").asText(), "the latest ones stay");
        assertFalse(data.path("messages").get(0).path("truncated").asBoolean());
        assertEquals(20_000, data.path("messages").get(99).path("text").asText().length());
        assertTrue(data.path("messages").get(99).path("truncated").asBoolean());
    }

    @Test
    void changingTheDeviceOrTheAssistantDoesNotGetRoundTheLimit() throws Exception {
        MockMvc mvc = cloud(true, 5_000);
        for (int i = 0; i < 7; i++) {
            String device = "device-" + i;
            stream.connect(OWNER, device);
            MockHttpServletRequestBuilder message = post("/api/mobile/assistants/" + (i + 1) + "/chat").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"requestId\":\"r" + i + "\",\"text\":\"hi\",\"deviceId\":\"" + device + "\"}");
            if (i == 6) {
                assertEquals("RATE_LIMITED", call(mvc, message, owner).path("kind").asText());
                return;
            }
            MvcResult phone = mvc.perform(message.header("X-Session-Id", owner)).andReturn();
            store.complete(OWNER, device, (String) store.take(OWNER, device, "on").get(0).get("id"), Map.of("ok", true, "data", Map.of()));
            assertEquals("ONLINE", json.readTree(mvc.perform(asyncDispatch(phone)).andReturn().getResponse().getContentAsString())
                    .path("data").path("desktopStatus").asText());
        }
    }

    @Test
    void failuresOnPhoneRoutesAreLoggedByClassNameOnly() throws Exception {
        stream.connect(OWNER, DEVICE);
        MockMvc mvc = cloud(true, 5_000);
        Logger root = (Logger) LoggerFactory.getLogger("com.checkba");
        ListAppender<ILoggingEvent> log = new ListAppender<>();
        log.start();
        root.addAppender(log);
        try {
            // 手机发来的 JSON 写坏了：解析器的话里带正文
            JsonNode broken = call(mvc, post("/api/mobile/assistants/1/chat").contentType(MediaType.APPLICATION_JSON)
                    .content(("{\"text\":" + SECRET + "}").getBytes(java.nio.charset.StandardCharsets.UTF_8)), owner);
            assertEquals(1, broken.path("code").asInt());
            assertFalse(broken.toString().contains("三百万"));
            // 桌面回传写坏了
            MvcResult phone = mvc.perform(get("/api/mobile/assistants/1/chat").header("X-Session-Id", owner)).andReturn();
            call(mvc, result(poll(mvc, "on").path("id").asText(), ("{\"ok\":" + SECRET + "}")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8)), owner);
            mvc.perform(asyncDispatch(phone)).andReturn();
            // 收件箱三条路由：桌面的原话照给手机，不进日志
            for (MockHttpServletRequestBuilder r : List.of(get("/api/mobile/assignments/inbox"), get("/api/mobile/assignments/inbox/3"),
                    post("/api/mobile/assignments/inbox/3/decision").contentType(MediaType.APPLICATION_JSON).content("{\"decision\":\"IGNORED\"}"))) {
                assertEquals(SECRET, roundTrip(mvc, r, t -> "{\"ok\":false,\"error\":\"" + SECRET + "\"}").path("message").asText());
            }
            // 兜底：没预料到的异常
            var request = new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/mobile/assistants/1/chat");
            org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                    new org.springframework.web.context.request.ServletRequestAttributes(request));
            new GlobalExceptionHandler().handleException(new IllegalStateException(SECRET));
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
            root.detachAppender(log);
        }
        assertTrue(log.list.stream().anyMatch(e -> e.getFormattedMessage().contains("IllegalStateException")), "still logged");
        for (ILoggingEvent e : log.list) {
            assertFalse(e.getFormattedMessage().contains("三百万"), e.getFormattedMessage());
            for (var t = e.getThrowableProxy(); t != null; t = t.getCause()) assertFalse(String.valueOf(t.getMessage()).contains("三百万"));
        }
    }

    /** 请求体超过 16 KB 时 nginx 默认先写磁盘：带对话的两组路由必须关掉。 */
    @Test
    void theSampleProxyConfigNeverSpoolsAConversationToDisk() throws Exception {
        String conf = java.nio.file.Files.readString(java.nio.file.Path.of("../deploy/cloud/nginx-addin.conf.example"));
        for (String path : List.of("/api/mobile/assignments/relay/", "/api/mobile/assistants", "/api/mobile/workbench/")) {
            int at = conf.indexOf("location " + path + " {");
            assertTrue(at > 0, path);
            String block = conf.substring(at, conf.indexOf("}", at));
            assertTrue(block.contains("proxy_request_buffering off;") && block.contains("proxy_buffering off;"), block);
            // 比后端大一档：超限由后端回 413、手机当场收到失败；nginx 先拦的话手机要等满超时
            assertTrue(block.contains("client_max_body_size " + (MobileAssignmentInboxController.MAX_RESULT_BYTES / 1024 / 1024 + 1) + "m;"), block);
        }
    }
}
