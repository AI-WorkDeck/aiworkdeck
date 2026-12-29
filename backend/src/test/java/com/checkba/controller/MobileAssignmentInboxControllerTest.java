// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.exception.UnauthorizedException;
import com.checkba.model.entity.AssistantAssignment;
import com.checkba.model.entity.AssistantAssignmentRun;
import com.checkba.model.entity.MobileDeviceState;
import com.checkba.model.entity.Project;
import com.checkba.model.entity.ProjectFile;
import com.checkba.repository.AssistantAssignmentRepository;
import com.checkba.repository.AssistantAssignmentRunRepository;
import com.checkba.repository.AssistantAssignmentSeenFileRepository;
import com.checkba.repository.MobileDeviceStateRepository;
import com.checkba.repository.MobileProjectDirRepository;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.LangText;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.assignment.AssignmentCost;
import com.checkba.service.assignment.AssignmentService;
import com.checkba.service.mobile.DesktopAssignmentRelayHandler;
import com.checkba.service.mobile.DesktopStreamService;
import com.checkba.service.mobile.MobileAssignmentInboxService;
import com.checkba.service.mobile.MobileAssignmentRelayStore;
import com.checkba.service.mobile.PhoneTimes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.async.DeferredResult;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TimeZone;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 手机端「待你决定」交办回报契约与安全测试（dev-board#2509 Slice 3）：
 * 覆盖登录态、属主隔离、项目可读、!isClient、终态 ACCEPTED 不可逆（含 SQL 并发竞态）、
 * 以及桌面离线/未连接/在线实时内存转发的完整边界。
 */
class MobileAssignmentInboxControllerTest {

    static final Long OWNER = 3L;
    static final Long OTHER = 4L;
    static final Long CLIENT = 5L;

    AssistantAssignmentRepository assignments;
    AssistantAssignmentRunRepository runs;
    ProjectMemberService members;
    ProjectRepository projects;
    ProjectFileRepository files;
    AssignmentCost cost;
    AssignmentService assignmentService;
    MobileDeviceStateRepository deviceStates;
    MobileProjectDirRepository projectDirs;
    DesktopStreamService stream;
    MobileAssignmentRelayStore relayStore;
    MobileAssignmentInboxService localInboxService;
    MobileAssignmentInboxController localController;
    MockedStatic<AuthController> auth;

    AssistantAssignment a1;
    AssistantAssignmentRun rPending;
    AssistantAssignmentRun rAccepted;
    AssistantAssignmentRun rFailed;

    @BeforeEach
    void setUp() {
        LangText.reset();
        assignments = mock(AssistantAssignmentRepository.class);
        runs = mock(AssistantAssignmentRunRepository.class);
        members = mock(ProjectMemberService.class);
        projects = mock(ProjectRepository.class);
        files = mock(ProjectFileRepository.class);
        cost = mock(AssignmentCost.class);
        deviceStates = mock(MobileDeviceStateRepository.class);
        projectDirs = mock(MobileProjectDirRepository.class);
        stream = new DesktopStreamService();
        relayStore = new MobileAssignmentRelayStore();

        when(members.hasReadPermission(anyLong(), anyLong())).thenReturn(true);
        when(members.isClient(anyLong(), anyLong())).thenReturn(false);
        when(members.isClient(7L, CLIENT)).thenReturn(true);
        when(members.isClient(8L, CLIENT)).thenReturn(true);

        Project p7 = new Project();
        p7.setId(7L);
        p7.setName("东湖股权并购案");
        Project p8 = new Project();
        p8.setId(8L);
        p8.setName("星海建设工程纠纷");
        when(projects.findById(7L)).thenReturn(Optional.of(p7));
        when(projects.findById(8L)).thenReturn(Optional.of(p8));

        ProjectFile draftFile = new ProjectFile();
        draftFile.setId(901L);
        draftFile.setName("补充协议摘要与风险清单（草稿）.docx");
        draftFile.setIsDeleted(false);
        when(files.findById(901L)).thenReturn(Optional.of(draftFile));

        assignmentService = new AssignmentService(assignments, runs, members, projects, files,
                mock(AssistantAssignmentSeenFileRepository.class), cost);

        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-20T09:30:00Z"), ZoneOffset.UTC);
        localInboxService = new MobileAssignmentInboxService(
                true, assignmentService, runs, assignments, projects, cost,
                stream, relayStore, deviceStates, projectDirs, fixedClock, 2_000L);
        localController = new MobileAssignmentInboxController(localInboxService, relayStore);

        auth = mockStatic(AuthController.class);
        auth.when(() -> AuthController.getUserIdFromSession("owner")).thenReturn(OWNER);
        auth.when(() -> AuthController.getUserIdFromSession("other")).thenReturn(OTHER);
        auth.when(() -> AuthController.getUserIdFromSession("client")).thenReturn(CLIENT);
        auth.when(() -> AuthController.getUserIdFromSession(null)).thenReturn(null);

        a1 = new AssistantAssignment();
        a1.setId(1L);
        a1.setProjectId(7L);
        a1.setUserId(OWNER);
        a1.setTitle("新文件摘要与风险清单");
        a1.setInstruction("新文件进入时出摘要和风险清单");
        a1.setTriggerType(AssistantAssignment.NEW_FILE);
        a1.setState(AssistantAssignment.ACTIVE);
        when(assignments.findById(1L)).thenReturn(Optional.of(a1));

        rPending = new AssistantAssignmentRun();
        rPending.setId(101L);
        rPending.setAssignmentId(1L);
        rPending.setProjectId(7L);
        rPending.setUserId(OWNER);
        rPending.setStatus(AssistantAssignmentRun.SUCCEEDED);
        rPending.setDecision(AssistantAssignmentRun.PENDING);
        rPending.setTitle("补充协议摘要与风险清单");
        rPending.setDid("已通读对方发来的补充协议，整理核心条款变化与 3 项付款风险。");
        rPending.setNeeds("请确认第 4 条违约金上限是否接受，以及是否退回修改。");
        rPending.setRemarks("仅依据本次收到的 PDF 文本整理，未核对主合同附件二。");
        rPending.setOutputFileId(901L);
        rPending.setTriggerType(AssistantAssignment.NEW_FILE);
        rPending.setTriggerDetail("{\"files\":[{\"id\":55,\"name\":\"补充协议(2026版).pdf\"}]}");
        rPending.setCostState(AssistantAssignmentRun.COST_SETTLED);
        rPending.setCostMicros(40_000L);
        rPending.setCostCurrency("USD");
        rPending.setQueuedAt(LocalDateTime.of(2026, 12, 20, 9, 10));
        rPending.setFinishedAt(LocalDateTime.of(2026, 12, 20, 9, 12));

        rAccepted = new AssistantAssignmentRun();
        rAccepted.setId(102L);
        rAccepted.setAssignmentId(1L);
        rAccepted.setProjectId(7L);
        rAccepted.setUserId(OWNER);
        rAccepted.setStatus(AssistantAssignmentRun.SUCCEEDED);
        rAccepted.setDecision(AssistantAssignmentRun.ACCEPTED);
        rAccepted.setTitle("尽调问卷初审结论");
        rAccepted.setDid("已核对 18 项回复并标注 2 处缺漏。");
        rAccepted.setTriggerType(AssistantAssignment.NEW_FILE);
        rAccepted.setCostState(AssistantAssignmentRun.COST_SETTLED);
        rAccepted.setCostMicros(20_000L);
        rAccepted.setCostCurrency("USD");
        rAccepted.setReadAt(LocalDateTime.of(2026, 12, 20, 8, 5));
        rAccepted.setQueuedAt(LocalDateTime.of(2026, 12, 20, 8, 0));
        rAccepted.setFinishedAt(LocalDateTime.of(2026, 12, 20, 8, 2));

        rFailed = new AssistantAssignmentRun();
        rFailed.setId(103L);
        rFailed.setAssignmentId(1L);
        rFailed.setProjectId(8L);
        rFailed.setUserId(OWNER);
        rFailed.setStatus(AssistantAssignmentRun.FAILED);
        rFailed.setDecision(AssistantAssignmentRun.PENDING);
        rFailed.setFailureCode("NO_BALANCE");
        rFailed.setPausedAssignment(true);
        rFailed.setTriggerType(AssistantAssignment.NEW_FILE);
        rFailed.setQueuedAt(LocalDateTime.of(2026, 12, 20, 7, 0));
        rFailed.setFinishedAt(LocalDateTime.of(2026, 12, 20, 7, 1));

        when(runs.findById(101L)).thenReturn(Optional.of(rPending));
        when(runs.findById(102L)).thenReturn(Optional.of(rAccepted));
        when(runs.findById(103L)).thenReturn(Optional.of(rFailed));
        when(runs.findByUserIdAndStatusInOrderByFinishedAtDesc(eq(OWNER), any()))
                .thenReturn(List.of(rPending, rAccepted, rFailed));
        when(runs.findByUserIdAndStatusInOrderByFinishedAtDesc(eq(OTHER), any())).thenReturn(List.of());
        when(runs.findByUserIdAndStatusInOrderByFinishedAtDesc(eq(CLIENT), any())).thenReturn(List.of());

        when(runs.updateDecision(anyLong(), anyString())).thenAnswer(inv -> {
            Long id = inv.getArgument(0);
            String dec = inv.getArgument(1);
            AssistantAssignmentRun target = id.equals(101L) ? rPending : id.equals(102L) ? rAccepted : rFailed;
            // 模拟 SQL 层终态 ACCEPTED 保护：and (r.decision is null or r.decision <> 'ACCEPTED')
            if (AssistantAssignmentRun.ACCEPTED.equals(target.getDecision())) {
                return 0;
            }
            target.setDecision(dec);
            return 1;
        });
    }

    @AfterEach
    void tearDown() {
        auth.close();
        LangText.reset();
    }

    @Test
    void unauthenticatedRequestsAreRefusedWithUnauthorizedException() {
        assertThrows(UnauthorizedException.class, () -> localController.listInbox(null, "pending", null, null, null));
        assertThrows(UnauthorizedException.class, () -> localController.entry(101L, null, null));
        assertThrows(UnauthorizedException.class, () -> localController.decide(101L, Map.of("decision", "ACCEPTED"), null));
        assertThrows(UnauthorizedException.class, () -> localController.takeRelayRequests("dev-1", null));
        assertThrows(UnauthorizedException.class, () -> relayResult(localController, "req-1", Map.of("ok", true), null));
    }

    @Test
    @SuppressWarnings("unchecked")
    void ownerListsFiltersAndReadsDetailWithAllRequiredFields() {
        Map<String, Object> pendingData = (Map<String, Object>) body(localController.listInbox(null, "pending", null, null, "owner")).get("data");
        assertEquals(Boolean.TRUE, pendingData.get("desktopOnline"));
        assertEquals("ONLINE", pendingData.get("desktopStatus"));
        assertEquals(2L, pendingData.get("pendingCount"));
        assertEquals(2L, pendingData.get("unreadCount"));
        List<Map<String, Object>> pendingEntries = (List<Map<String, Object>>) pendingData.get("entries");
        assertEquals(2, pendingEntries.size());
        assertEquals(101L, pendingEntries.get(0).get("id"));
        assertEquals(Boolean.TRUE, pendingEntries.get(0).get("nonDestructive"));
        assertNotNull(pendingEntries.get(0).get("outputFile"));
        assertEquals("仅依据本次收到的 PDF 文本整理，未核对主合同附件二。", pendingEntries.get(0).get("remarks"));

        // 按项目筛选
        Map<String, Object> project7Data = (Map<String, Object>) body(localController.listInbox(7L, "pending", null, null, "owner")).get("data");
        List<Map<String, Object>> p7Entries = (List<Map<String, Object>>) project7Data.get("entries");
        assertEquals(1, p7Entries.size());
        assertEquals(101L, p7Entries.get(0).get("id"));

        // 按已处理筛选
        Map<String, Object> handledData = (Map<String, Object>) body(localController.listInbox(null, "handled", null, null, "owner")).get("data");
        List<Map<String, Object>> handledEntries = (List<Map<String, Object>>) handledData.get("entries");
        assertEquals(1, handledEntries.size());
        assertEquals(102L, handledEntries.get(0).get("id"));

        // 单条详情
        Map<String, Object> detailData = (Map<String, Object>) body(localController.entry(101L, null, "owner")).get("data");
        Map<String, Object> entry = (Map<String, Object>) detailData.get("entry");
        assertEquals("补充协议摘要与风险清单", entry.get("title"));
        assertEquals("已通读对方发来的补充协议，整理核心条款变化与 3 项付款风险。", entry.get("did"));
        assertEquals("请确认第 4 条违约金上限是否接受，以及是否退回修改。", entry.get("needs"));
        assertEquals(Boolean.TRUE, entry.get("nonDestructive"));
        // 一律 UTC：手机按自己的时区显示，也看不出电脑在哪个时区
        assertEquals(List.of("2026-12-20T09:10:00Z", "2026-12-20T09:12:00Z"), List.of(entry.get("createdAt"), entry.get("finishedAt")));
        MobileAssignmentInboxService shanghai = new MobileAssignmentInboxService(true, assignmentService, runs, assignments, projects, cost,
                stream, relayStore, deviceStates, projectDirs, Clock.fixed(Instant.parse("2026-12-20T09:30:00Z"), java.time.ZoneId.of("Asia/Shanghai")), 2_000L);
        assertEquals("2026-12-20T01:12:00Z",
                ((Map<String, Object>) shanghai.getEntry(OWNER, 101L, null).join().get("entry")).get("finishedAt"));
        Map<String, Object> outputFile = (Map<String, Object>) entry.get("outputFile");
        assertEquals("补充协议摘要与风险清单（草稿）.docx", outputFile.get("name"));
    }

    /** 桌面中转出去的、云端自己写的（lastSeenAt）时间都只有 UTC 与纯日期两种写法，电脑在哪个时区都一样。 */
    @ParameterizedTest
    @ValueSource(strings = {"Asia/Shanghai", "America/Los_Angeles"})
    void noReplyToThePhoneTellsTheComputersTimeZone(String zone) {
        TimeZone machine = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone(zone));
        try {
            rPending.setTriggerDetail("{\"scheduledFor\":\"2026-12-20 09:00\",\"targetDate\":\"2027-01-15\"}");
            Clock clock = Clock.fixed(Instant.parse("2026-12-20T09:30:00Z"), java.time.ZoneId.systemDefault());
            MobileAssignmentInboxController desktop = new MobileAssignmentInboxController(new MobileAssignmentInboxService(true, assignmentService,
                    runs, assignments, projects, cost, stream, relayStore, deviceStates, projectDirs, clock, 2_000L), relayStore);
            assertEquals(7, times(desktop.listInbox(null, "all", null, null, "owner")), "three entries, one of them scheduled");
            assertEquals(3, times(desktop.entry(101L, null, "owner")));
            assertEquals(3, times(desktop.decide(101L, Map.of("decision", "IGNORED"), "owner")));

            MobileDeviceState state = new MobileDeviceState();
            state.setUserId(OWNER);
            state.setDeviceId("dev-1");
            state.setLastSeenAt(LocalDateTime.of(2026, 12, 20, 9, 0, 0, 123_456_789));
            when(deviceStates.findByUserId(OWNER)).thenReturn(List.of(state));
            MobileAssignmentInboxController cloud = new MobileAssignmentInboxController(new MobileAssignmentInboxService(false, assignmentService,
                    runs, assignments, projects, cost, stream, relayStore, deviceStates, projectDirs, clock, 200L), relayStore);
            assertEquals(1, times(cloud.listInbox(null, "all", null, null, "owner")), "offline: last seen, from the stored row");
            stream.connect(OWNER, "dev-1");
            assertEquals(1, times(cloud.entry(101L, null, "owner")), "timed out: last seen, from the live connection");
        } finally {
            TimeZone.setDefault(machine);
        }
    }

    private static int times(DeferredResult<Map<String, Object>> reply) {
        return PhoneTimes.check(new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(body(reply)));
    }

    @Test
    void ownershipClientAndReadPermissionAreStrictlyEnforced() {
        // 另一用户被拒
        assertThrows(IllegalArgumentException.class, () -> localController.entry(101L, null, "other"));
        assertThrows(IllegalArgumentException.class, () -> localController.decide(101L, Map.of("decision", "ACCEPTED"), "other"));

        // 客户（isClient=true）被拒
        assertThrows(IllegalArgumentException.class, () -> localController.listInbox(7L, "pending", null, null, "client"));
        // 即使某条误落到 client 名下，!isClient 仍拦截
        AssistantAssignmentRun clientOwnedRun = new AssistantAssignmentRun();
        clientOwnedRun.setId(201L);
        clientOwnedRun.setAssignmentId(1L);
        clientOwnedRun.setProjectId(7L);
        clientOwnedRun.setUserId(CLIENT);
        clientOwnedRun.setStatus(AssistantAssignmentRun.SUCCEEDED);
        clientOwnedRun.setDecision(AssistantAssignmentRun.PENDING);
        when(runs.findById(201L)).thenReturn(Optional.of(clientOwnedRun));
        when(runs.findByUserIdAndStatusInOrderByFinishedAtDesc(eq(CLIENT), any())).thenReturn(List.of(clientOwnedRun));
        @SuppressWarnings("unchecked")
        Map<String, Object> clientList = (Map<String, Object>) body(localController.listInbox(null, "all", null, null, "client")).get("data");
        assertEquals(0L, clientList.get("pendingCount"));
        assertTrue(((List<?>) clientList.get("entries")).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> localController.entry(201L, null, "client"));
        assertThrows(IllegalArgumentException.class, () -> localController.decide(201L, Map.of("decision", "ACCEPTED"), "client"));

        // 失去项目读权限后被拒
        when(members.hasReadPermission(7L, OWNER)).thenReturn(false);
        assertThrows(IllegalArgumentException.class, () -> localController.listInbox(7L, "pending", null, null, "owner"));
        assertThrows(IllegalArgumentException.class, () -> localController.entry(101L, null, "owner"));
        assertThrows(IllegalArgumentException.class, () -> localController.decide(101L, Map.of("decision", "ACCEPTED"), "owner"));
        verify(runs, never()).updateDecision(anyLong(), anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void acceptIsTerminalImmutableWhileIgnoreCanBeUndone() {
        // 忽略与撤销忽略
        Map<String, Object> ignored = (Map<String, Object>) body(localController.decide(101L, Map.of("decision", "IGNORED"), "owner")).get("data");
        assertEquals("IGNORED", ((Map<String, Object>) ignored.get("entry")).get("decision"));
        assertEquals(1L, ignored.get("pendingCount"));

        Map<String, Object> undone = (Map<String, Object>) body(localController.decide(101L, Map.of("decision", "PENDING"), "owner")).get("data");
        assertEquals("PENDING", ((Map<String, Object>) undone.get("entry")).get("decision"));
        assertEquals(2L, undone.get("pendingCount"));

        // 接受后变终态，且 pendingCount 立即下降
        Map<String, Object> accepted = (Map<String, Object>) body(localController.decide(101L, Map.of("decision", "ACCEPTED"), "owner")).get("data");
        assertEquals("ACCEPTED", ((Map<String, Object>) accepted.get("entry")).get("decision"));
        assertEquals(1L, accepted.get("pendingCount"));

        // 重复 ACCEPTED 保持幂等
        Map<String, Object> acceptedAgain = (Map<String, Object>) body(localController.decide(101L, Map.of("decision", "ACCEPTED"), "owner")).get("data");
        assertEquals("ACCEPTED", ((Map<String, Object>) acceptedAgain.get("entry")).get("decision"));

        // 终态 ACCEPTED 拒绝任何回退/改写
        assertThrows(IllegalArgumentException.class, () -> localController.decide(101L, Map.of("decision", "IGNORED"), "owner"));
        assertThrows(IllegalArgumentException.class, () -> localController.decide(101L, Map.of("decision", "PENDING"), "owner"));
        assertThrows(IllegalArgumentException.class, () -> localController.decide(102L, Map.of("decision", "IGNORED"), "owner"));
        assertThrows(IllegalArgumentException.class, () -> localController.decide(102L, Map.of("decision", "PENDING"), "owner"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void cloudRelayReturnsGracefulOfflineStatesWithoutFakeZero() {
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-20T09:30:00Z"), ZoneOffset.UTC);
        MobileAssignmentInboxService cloudService = new MobileAssignmentInboxService(
                false, assignmentService, runs, assignments, projects, cost,
                stream, relayStore, deviceStates, projectDirs, fixedClock, 250L);
        MobileAssignmentInboxController cloudController = new MobileAssignmentInboxController(cloudService, relayStore);

        // 1. 从未连过桌面端 → NO_DESKTOP，pendingCount 必须为 null（绝不能伪报 0）
        when(deviceStates.findByUserId(OWNER)).thenReturn(List.of());
        when(projectDirs.findByUserIdOrderByUpdatedAtDesc(OWNER)).thenReturn(List.of());
        Map<String, Object> noDesktop = (Map<String, Object>) body(cloudController.listInbox(null, "pending", null, null, "owner")).get("data");
        assertEquals(Boolean.FALSE, noDesktop.get("desktopOnline"));
        assertEquals("NO_DESKTOP", noDesktop.get("desktopStatus"));
        assertNull(noDesktop.get("pendingCount"));
        assertUndecided("NO_DESKTOP", cloudController);

        // 2. 桌面端已知但离线 → OFFLINE，带 lastSeenAt，pendingCount 为 null
        MobileDeviceState state = new MobileDeviceState();
        state.setUserId(OWNER);
        state.setDeviceId("macbook-1");
        state.setDeviceName("韩律师的 MacBook Pro");
        state.setLastSeenAt(LocalDateTime.of(2026, 12, 20, 8, 45));
        when(deviceStates.findByUserId(OWNER)).thenReturn(List.of(state));
        Map<String, Object> offline = (Map<String, Object>) body(cloudController.listInbox(null, "pending", null, null, "owner")).get("data");
        assertEquals(Boolean.FALSE, offline.get("desktopOnline"));
        assertEquals("OFFLINE", offline.get("desktopStatus"));
        assertEquals("macbook-1", offline.get("deviceId"));
        assertEquals("韩律师的 MacBook Pro", offline.get("deviceName"));
        assertNotNull(offline.get("lastSeenAt"));
        assertNull(offline.get("pendingCount"));
        assertUndecided("OFFLINE", cloudController);

        // 3. 桌面端在线但未及时回应（或 desktop 端显式关闭中转开关）→ TIMEOUT，pendingCount 为 null，且超时请求立即摘除（0 秒残留）
        stream.connect(OWNER, "macbook-1");
        Map<String, Object> timedOut = (Map<String, Object>) body(cloudController.listInbox(null, "pending", null, null, "owner")).get("data");
        assertEquals(Boolean.FALSE, timedOut.get("desktopOnline"));
        assertEquals("TIMEOUT", timedOut.get("desktopStatus"));
        assertNull(timedOut.get("pendingCount"));
        // B-1：超时后请求已从 relayStore 立即取消，桌面端无法滞后取走
        assertTrue(((List<?>) cloudController.takeRelayRequests("macbook-1", "owner").get("requests")).isEmpty());

        // DECIDE 超时同样立即取消，绝不残留写请求
        assertUndecided("TIMEOUT", cloudController);
        assertTrue(((List<?>) cloudController.takeRelayRequests("macbook-1", "owner").get("requests")).isEmpty());
    }

    /** 等手机这次请求的回包；等待期间不占线程，结果可能晚一点才到。 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(DeferredResult<Map<String, Object>> reply) {
        long until = System.currentTimeMillis() + 5_000;
        while (!reply.hasResult() && System.currentTimeMillis() < until) Thread.onSpinWait();
        if (reply.getResult() instanceof RuntimeException failed) throw failed;
        return (Map<String, Object>) reply.getResult();
    }

    private static ResponseEntity<Map<String, Object>> relayResult(MobileAssignmentInboxController controller, String id,
                                                                   Map<String, Object> result, String session) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setContent(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsBytes(result));
        return controller.relayResult(id, null, session, request);
    }

    /** 决定没有送到：与列表同一个在线状态外壳，entry 为空，不冒充成功（dev-board#2588）。 */
    @SuppressWarnings("unchecked")
    private static void assertUndecided(String status, MobileAssignmentInboxController controller) {
        Map<String, Object> body = body(controller.decide(101L, Map.of("decision", "ACCEPTED"), "owner"));
        Map<String, Object> data = (Map<String, Object>) body.get("data");
        assertEquals(0, body.get("code"));
        assertEquals(status, data.get("desktopStatus"));
        assertEquals(Boolean.FALSE, data.get("desktopOnline"));
        assertTrue(data.containsKey("entry") && data.get("entry") == null);
        assertTrue(data.containsKey("pendingCount") && data.get("pendingCount") == null);
    }

    @Test
    @SuppressWarnings("unchecked")
    void detailRejectsNonTerminalRunsNormalizesNullDecisionAndValidatesDeviceIdLength() {
        // SF-2：非终态（QUEUED / RUNNING）在详情接口被拒，不泄露超出 mobile-v1.yaml 枚举的状态
        AssistantAssignmentRun running = new AssistantAssignmentRun();
        running.setId(301L);
        running.setAssignmentId(1L);
        running.setProjectId(7L);
        running.setUserId(OWNER);
        running.setStatus(AssistantAssignmentRun.RUNNING);
        running.setTriggerType(AssistantAssignment.NEW_FILE);
        running.setQueuedAt(LocalDateTime.of(2026, 12, 20, 9, 20));
        when(runs.findById(301L)).thenReturn(Optional.of(running));
        assertThrows(IllegalArgumentException.class, () -> localController.entry(301L, null, "owner"));

        // SF-2：历史行 decision 为 null 时归一为 PENDING
        AssistantAssignmentRun nullDecision = new AssistantAssignmentRun();
        nullDecision.setId(302L);
        nullDecision.setAssignmentId(1L);
        nullDecision.setProjectId(7L);
        nullDecision.setUserId(OWNER);
        nullDecision.setStatus(AssistantAssignmentRun.SUCCEEDED);
        nullDecision.setDecision(null);
        nullDecision.setTitle("空状态测试");
        nullDecision.setTriggerType(AssistantAssignment.NEW_FILE);
        nullDecision.setQueuedAt(LocalDateTime.of(2026, 12, 20, 9, 21));
        nullDecision.setFinishedAt(LocalDateTime.of(2026, 12, 20, 9, 22));
        when(runs.findById(302L)).thenReturn(Optional.of(nullDecision));
        Map<String, Object> detail = (Map<String, Object>) body(localController.entry(302L, null, "owner")).get("data");
        assertEquals(AssistantAssignmentRun.PENDING, ((Map<String, Object>) detail.get("entry")).get("decision"));

        // N-4：超长 deviceId（> 64 字符）在 list/entry/decide 一致拒绝
        String overlongDeviceId = "d".repeat(65);
        assertThrows(IllegalArgumentException.class, () -> localController.listInbox(null, "pending", overlongDeviceId, null, "owner"));
        assertThrows(IllegalArgumentException.class, () -> localController.entry(101L, overlongDeviceId, "owner"));
        assertThrows(IllegalArgumentException.class,
                () -> localController.decide(101L, Map.of("decision", "ACCEPTED", "deviceId", overlongDeviceId), "owner"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void cloudRelayLiveRoundTripAndCrossUserIsolation() throws Exception {
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-20T09:30:00Z"), ZoneOffset.UTC);
        MobileAssignmentInboxService cloudService = new MobileAssignmentInboxService(
                false, assignmentService, runs, assignments, projects, cost,
                stream, relayStore, deviceStates, projectDirs, fixedClock, 3_000L);
        MobileAssignmentInboxController cloudController = new MobileAssignmentInboxController(cloudService, relayStore);

        LocalIdentityService localIdentity = mock(LocalIdentityService.class);
        when(localIdentity.localUserId()).thenReturn(OWNER);
        DesktopAssignmentRelayHandler desktopHandler = new DesktopAssignmentRelayHandler(localInboxService, localIdentity);

        MobileDeviceState state = new MobileDeviceState();
        state.setUserId(OWNER);
        state.setDeviceId("macbook-live");
        state.setDeviceName("办公室 Mac");
        state.setLastSeenAt(LocalDateTime.of(2026, 12, 20, 9, 29));
        when(deviceStates.findByUserId(OWNER)).thenReturn(List.of(state));
        stream.connect(OWNER, "macbook-live");

        // 在线列表往返 + 跨用户劫持防护
        CompletableFuture<Map<String, Object>> mobileCall = cloudService.listInbox(OWNER, null, "pending", null, null);

        List<Map<String, Object>> taken = List.of();
        long deadline = System.currentTimeMillis() + 2_000L;
        while (taken.isEmpty() && System.currentTimeMillis() < deadline) {
            taken = (List<Map<String, Object>>) cloudController.takeRelayRequests("macbook-live", "owner").get("requests");
            if (taken.isEmpty()) Thread.sleep(15);
        }
        assertEquals(1, taken.size());
        String reqId = (String) taken.get(0).get("id");

        // 另一用户试图伪造回传 → 403，且原请求保留
        ResponseEntity<Map<String, Object>> hijacked = relayResult(cloudController, reqId, Map.of("ok", true, "data", Map.of()), "other");
        assertEquals(403, hijacked.getStatusCode().value());

        // 属主桌面端正常处理并回传
        Map<String, Object> desktopResult = desktopHandler.handle(taken.get(0));
        ResponseEntity<Map<String, Object>> delivered = relayResult(cloudController, reqId, desktopResult, "owner");
        assertEquals(200, delivered.getStatusCode().value());

        Map<String, Object> data = mobileCall.get(3, TimeUnit.SECONDS);
        assertEquals(Boolean.TRUE, data.get("desktopOnline"));
        assertEquals("ONLINE", data.get("desktopStatus"));
        assertEquals("macbook-live", data.get("deviceId"));
        assertEquals(2L, ((Number) data.get("pendingCount")).longValue());
        assertEquals(2, ((List<?>) data.get("entries")).size());

        // 重复回传应视为 STALE（不报错、不持久化）
        ResponseEntity<Map<String, Object>> stale = relayResult(cloudController, reqId, desktopResult, "owner");
        assertEquals(Boolean.TRUE, stale.getBody().get("stale"));
    }
}
