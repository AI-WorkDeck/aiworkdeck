// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.team;

import com.checkba.model.entity.TelemetryEvent;
import com.checkba.model.entity.TokenUsage;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.ProjectTaskRepository;
import com.checkba.repository.TelemetryEventRepository;
import com.checkba.repository.TokenUsageRepository;
import com.checkba.service.LocalIdentityService;
import com.checkba.service.SystemSettingService;
import com.checkba.service.account.AccountIdentitySync;
import com.checkba.service.account.AccountService;
import com.checkba.service.account.AccountSwitchCleanup;
import com.checkba.service.ai.ChatModelFactory;
import com.checkba.service.ai.CrossBorderConsentService;
import com.checkba.service.ai.PlatformAiChannel;
import com.checkba.service.ai.PlatformCreditsGate;
import com.checkba.service.ai.PlatformUsageAccountant;
import com.checkba.service.entitlement.EntitlementService;
import com.checkba.service.telemetry.InstallIdentityService;
import com.checkba.version.WorkSession;
import com.checkba.version.WorkSessionRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PR #2848 复核问题（第 1、2、3、4、7 条）的回归测试（先红后绿）。
 */
class TeamUsageReviewFixesTest {

    @TempDir
    Path stateDir;

    Map<String, String> kv;
    SystemSettingService store;
    TeamUsageSettings usageSettings;
    TeamSettingsCache teamSettingsCache;
    TeamProjectNameNotice projectNameNotice;
    WorkSessionRepository workSessions;
    TelemetryEventRepository events;
    TokenUsageRepository tokenUsages;
    ProjectRepository projects;
    ProjectTaskRepository tasks;
    InstallIdentityService identity;
    TeamUsageRollupService rollupService;
    AccountService accountService;
    LocalIdentityService localIdentity;
    TeamUsageUploadService uploadService;
    final ObjectMapper mapper = new ObjectMapper();

    private static final Long USER = 7L;

    @BeforeEach
    void setUp() {
        kv = new HashMap<>();
        store = mock(SystemSettingService.class);
        when(store.get(anyString(), anyString())).thenAnswer(i -> kv.getOrDefault(i.getArgument(0), i.getArgument(1)));
        when(store.get(anyString(), org.mockito.ArgumentMatchers.isNull())).thenAnswer(i -> kv.get(i.getArgument(0)));
        doAnswer(i -> {
            kv.put(i.getArgument(0), i.getArgument(1));
            return null;
        }).when(store).set(anyString(), anyString());

        usageSettings = new TeamUsageSettings(store);
        teamSettingsCache = new TeamSettingsCache(store);
        projectNameNotice = new TeamProjectNameNotice(store);

        workSessions = mock(WorkSessionRepository.class);
        events = mock(TelemetryEventRepository.class);
        tokenUsages = mock(TokenUsageRepository.class);
        projects = mock(ProjectRepository.class);
        tasks = mock(ProjectTaskRepository.class);
        when(workSessions.findByUserIdAndStartedAtBetween(anyLong(), any(), any())).thenReturn(List.of());
        when(events.findByTsBetween(any(), any())).thenReturn(List.of());
        when(tokenUsages.findByCreatedAtAfter(any())).thenReturn(List.of());
        when(projects.findByUserIdOrderByCreatedAtDesc(anyLong())).thenReturn(List.of());

        identity = new InstallIdentityService(stateDir.toString());
        rollupService = new TeamUsageRollupService(
                workSessions, events, tokenUsages, projects, tasks, identity, teamSettingsCache);

        accountService = mock(AccountService.class);
        localIdentity = mock(LocalIdentityService.class);
        when(localIdentity.isLocalMode()).thenReturn(true);
        when(localIdentity.localUserId()).thenReturn(USER);
        when(accountService.isConnected()).thenReturn(true);
        when(accountService.currentAccountIdOrNull()).thenReturn("acc-1");

        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.registerBean(TeamUsageUploadService.class, () -> new TeamUsageUploadService(
                    usageSettings, rollupService, accountService, localIdentity, teamSettingsCache, projectNameNotice));
            ctx.refresh();
            uploadService = ctx.getBean(TeamUsageUploadService.class);
        }
    }

    private Map<String, Object> teamPayload(String teamId, String firmId, String boardEnabledAt,
                                            String firmJoinedAt, String myJoinedAt,
                                            String consentEpoch, boolean memberConsentRequired) {
        Map<String, Object> team = new LinkedHashMap<>();
        team.put("id", teamId);
        team.put("name", "Team " + teamId);
        team.put("shareProjectNames", false);
        team.put("workloadBoardEnabled", true);
        team.put("workloadBoardEnabledAt", boardEnabledAt);
        team.put("firmId", firmId);
        team.put("firmJoinedAt", firmJoinedAt);
        team.put("consentEpoch", consentEpoch);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("team", team);
        body.put("myAccountId", "acc-1");
        body.put("myRole", "MEMBER");
        body.put("myJoinedAt", myJoinedAt);
        body.put("memberConsentRequired", memberConsentRequired);
        return body;
    }

    private WorkSession mergedWork(LocalDate day, int startHour, int minutes) {
        WorkSession s = new WorkSession();
        s.setProjectId(101L);
        s.setUserId(USER);
        s.setSessionType(WorkSession.SessionType.WORK);
        s.setStatus(WorkSession.Status.MERGED);
        LocalDateTime start = day.atTime(startHour, 0);
        s.setStartedAt(start);
        s.setEndedAt(start.plusMinutes(minutes));
        return s;
    }

    // ==================== 第 1 条：同意之前与关闭期间不补传 ====================

    @Test
    @DisplayName("第 1 条：同意之前产生的历史记录绝不补传，关闭后再打开也不补关闭期间的日子")
    void preConsentAndRevocationGapAreNeverBackfilled() throws Exception {
        LocalDate today = LocalDate.now();
        LocalDate d5 = today.minusDays(5);
        LocalDate d3 = today.minusDays(3);
        LocalDate d2 = today.minusDays(2);
        LocalDate d1 = today.minusDays(1);

        // 本机 5 天前至昨天每天都有工时
        when(workSessions.findByUserIdAndStartedAtBetween(anyLong(), any(), any())).thenAnswer(inv -> {
            LocalDateTime from = inv.getArgument(1);
            LocalDate day = from.toLocalDate();
            if (day.equals(d5) || day.equals(d3) || day.equals(d2) || day.equals(d1)) {
                return List.of(mergedWork(day, 10, 60));
            }
            return List.of();
        });

        // 管理者在 d2 12:00 才开启看板，用户今天才打开共享开关
        Instant boardOnAt = d2.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant();
        Instant joinedAt = d5.atTime(8, 0).atZone(ZoneId.systemDefault()).toInstant();
        when(accountService.fetchTeam()).thenReturn(teamPayload(
                "team-A", null, boardOnAt.toString(), null, joinedAt.toString(), "team:team-A", false));

        // 用户先开启又关掉再在今天开启 -> 同意时刻在今天，今天之前的 d5/d3/d2/d1 全在同意之前，一天都不该传
        usageSettings.setEnabled(true);
        usageSettings.setEnabled(false);
        usageSettings.setEnabled(true);

        List<String> uploadedJsons = new ArrayList<>();
        doAnswer(i -> {
            uploadedJsons.add(i.getArgument(0));
            return Map.of("ok", true);
        }).when(accountService).uploadTeamUsage(anyString());

        uploadService.uploadNow();

        assertEquals(0, uploadedJsons.size(),
                "用户今天才同意共享，同意之前（含关闭重开期间）的历史天数一行都不许补传，实际传了: " + uploadedJsons);
    }

    // ==================== 第 2 条：换团队或换账户自动关共享并重征同意 ====================

    @Test
    @DisplayName("第 2 条：换团队后立即关闭本地共享开关、重置项目名决定，不向新团队上传")
    void teamChangeDisablesSharingAndResetsProjectNameDecision() {
        LocalDate d1 = LocalDate.now().minusDays(1);
        when(workSessions.findByUserIdAndStartedAtBetween(anyLong(), any(), any()))
                .thenReturn(List.of(mergedWork(d1, 10, 60)));

        Instant earlier = LocalDate.now().minusDays(10).atStartOfDay(ZoneId.systemDefault()).toInstant();
        when(accountService.fetchTeam()).thenReturn(teamPayload(
                "team-A", null, earlier.toString(), null, earlier.toString(), "team:team-A", false));

        // 先在 team-A 同意共享并同意项目名
        usageSettings.setEnabled(true);
        projectNameNotice.decide(true);
        teamSettingsCache.remember(Map.of("id", "team-A", "shareProjectNames", true, "workloadBoardEnabled", true));
        // 触发一次 sync 建立 team-A 归属
        uploadService.uploadNow();

        // 现在官网返回成员已换到 team-B
        when(accountService.fetchTeam()).thenReturn(teamPayload(
                "team-B", null, earlier.toString(), null, earlier.toString(), "team:team-B", false));
        org.mockito.Mockito.clearInvocations(accountService);

        Map<String, Object> result = uploadService.uploadNow();

        assertFalse(usageSettings.enabled(), "换团队后本机共享开关必须自动关闭");
        assertFalse(projectNameNotice.decided(), "换团队后项目名决定必须重置");
        assertEquals(true, result.get("skipped"));
        verify(accountService, never()).uploadTeamUsage(anyString());
    }

    @Test
    @DisplayName("第 2 条：换账户或退出登录时必须同时关闭本机共享开关，不得继承上一个账户的同意")
    void accountSwitchDisablesSharingSwitch() {
        usageSettings.setEnabled(true);
        projectNameNotice.decide(true);

        AccountSwitchCleanup cleanup = new AccountSwitchCleanup(
                accountService, mock(EntitlementService.class), mock(PlatformAiChannel.class),
                mock(PlatformCreditsGate.class), mock(PlatformUsageAccountant.class), mock(ChatModelFactory.class),
                usageSettings, teamSettingsCache, projectNameNotice, store,
                mock(AccountIdentitySync.class), mock(CrossBorderConsentService.class));

        cleanup.afterConnect();

        assertFalse(usageSettings.enabled(), "换账户后本机共享开关必须关回 false");
        assertFalse(projectNameNotice.decided(), "换账户后项目名决定必须清零");
    }

    // ==================== 第 3 条：换律所强制关共享并重征同意 ====================

    @Test
    @DisplayName("第 3 条：团队更换律所（memberConsentRequired=true）时自动关闭本机共享并停止上传")
    void firmSwitchDisablesSharingAndBlocksUploadUntilReconsent() {
        LocalDate d1 = LocalDate.now().minusDays(1);
        when(workSessions.findByUserIdAndStartedAtBetween(anyLong(), any(), any()))
                .thenReturn(List.of(mergedWork(d1, 10, 60)));

        Instant earlier = LocalDate.now().minusDays(10).atStartOfDay(ZoneId.systemDefault()).toInstant();
        when(accountService.fetchTeam()).thenReturn(teamPayload(
                "team-A", "firm-2", earlier.toString(), Instant.now().toString(),
                earlier.toString(), "firm:firm-2:2026-12-29T00:00:00Z", true));

        usageSettings.setEnabled(true);
        projectNameNotice.decide(true);

        Map<String, Object> result = uploadService.uploadNow();

        assertFalse(usageSettings.enabled(), "换律所要求重新同意时必须立刻关闭本机共享开关");
        assertFalse(projectNameNotice.decided(), "换律所后必须重新征求项目名决定");
        assertEquals(true, result.get("skipped"));
        verify(accountService, never()).uploadTeamUsage(anyString());
    }

    // ==================== 第 4 条：上传途中关开关立即停止 ====================

    @Test
    @DisplayName("第 4 条：多日补传中途用户关掉共享开关，下一天立刻停止不再上传")
    void turningSharingOffMidLoopStopsRemainingDaysImmediately() {
        LocalDate today = LocalDate.now();
        LocalDate d3 = today.minusDays(3);
        LocalDate d2 = today.minusDays(2);
        LocalDate d1 = today.minusDays(1);

        when(workSessions.findByUserIdAndStartedAtBetween(anyLong(), any(), any())).thenAnswer(inv -> {
            LocalDate day = ((LocalDateTime) inv.getArgument(1)).toLocalDate();
            if (day.equals(d3) || day.equals(d2) || day.equals(d1)) {
                return List.of(mergedWork(day, 10, 60));
            }
            return List.of();
        });

        Instant earlier = today.minusDays(10).atStartOfDay(ZoneId.systemDefault()).toInstant();
        when(accountService.fetchTeam()).thenReturn(teamPayload(
                "team-A", null, earlier.toString(), null, earlier.toString(), "team:team-A", false));

        usageSettings.setEnabled(true);
        kv.put("team.usage.enabledAt", earlier.toString());

        AtomicInteger uploads = new AtomicInteger();
        doAnswer(inv -> {
            if (uploads.incrementAndGet() == 1) {
                // 上传完第一天（d3）后用户立刻关掉开关
                usageSettings.setEnabled(false);
            }
            return Map.of("ok", true);
        }).when(accountService).uploadTeamUsage(anyString());

        uploadService.uploadNow();

        assertEquals(1, uploads.get(), "第 1 天传完就关了开关，第 2、3 天绝不许再传");
        assertFalse(usageSettings.alreadyUploaded(d2), "被拦停的日子不得记成已传");
        assertFalse(usageSettings.alreadyUploaded(d1), "被拦停的日子不得记成已传");
    }

    // ==================== 第 7 条：未结束工作段不记已传 + payload 带 deviceId ====================

    @Test
    @DisplayName("第 7 条：某天还有 ACTIVE 工作段时，那天先跳过且不记为已传")
    void dayWithActiveWorkSessionIsNotMarkedUploaded() {
        LocalDate d1 = LocalDate.now().minusDays(1);
        WorkSession active = new WorkSession();
        active.setProjectId(101L);
        active.setUserId(USER);
        active.setSessionType(WorkSession.SessionType.WORK);
        active.setStatus(WorkSession.Status.ACTIVE);
        active.setStartedAt(d1.atTime(9, 0));
        active.setEndedAt(null);

        when(workSessions.findByUserIdAndStartedAtBetween(anyLong(), any(), any())).thenAnswer(inv -> {
            LocalDate day = ((LocalDateTime) inv.getArgument(1)).toLocalDate();
            return day.equals(d1) ? List.of(active) : List.of();
        });

        Instant earlier = LocalDate.now().minusDays(10).atStartOfDay(ZoneId.systemDefault()).toInstant();
        when(accountService.fetchTeam()).thenReturn(teamPayload(
                "team-A", null, earlier.toString(), null, earlier.toString(), "team:team-A", false));

        usageSettings.setEnabled(true);
        kv.put("team.usage.enabledAt", earlier.toString());

        uploadService.uploadNow();

        assertFalse(usageSettings.alreadyUploaded(d1),
                "当天还有未结束的 ACTIVE 工作段时，绝不能把那天记成已传（否则收尾后永远补不上）");
        verify(accountService, never()).uploadTeamUsage(anyString());
    }

    @Test
    @DisplayName("第 7 条：上报 payload 带设备标识 deviceId，稳定且与匿名 installId 隔离")
    void rollupPayloadIncludesIsolatedTeamDeviceId() {
        LocalDate day = LocalDate.of(2026, 12, 20);
        when(workSessions.findByUserIdAndStartedAtBetween(anyLong(), any(), any()))
                .thenReturn(List.of(mergedWork(day, 9, 45)));

        Map<String, Object> payload = rollupService.rollupFor(day, USER);
        Object deviceId = payload.get("deviceId");

        assertNotNull(deviceId, "payload 必须携带 deviceId 供官网按设备分开存再相加");
        assertTrue(deviceId.toString().matches("[0-9a-f]{32}"),
                "deviceId 应为 32 位十六进制派生标识，实际 " + deviceId);
        assertNotEquals(identity.installId(), deviceId.toString(),
                "team deviceId 必须与匿名 installId 密码学隔离");
    }

    @Test
    @DisplayName("第 1 条：同意当天只统计同意时刻之后产生的工作段、事件与 token")
    void consentDayCountsOnlyWorkAfterConsentInstant() {
        LocalDate day = LocalDate.of(2026, 12, 20);
        Instant consentAt = day.atTime(14, 0).atZone(ZoneId.systemDefault()).toInstant();

        WorkSession before = mergedWork(day, 10, 60);
        WorkSession after = mergedWork(day, 15, 35);
        when(workSessions.findByUserIdAndStartedAtBetween(anyLong(), any(), any()))
                .thenReturn(List.of(before, after));

        TelemetryEvent evBefore = new TelemetryEvent();
        evBefore.setEventName("ai.turn");
        evBefore.setTs(day.atTime(11, 0).atZone(ZoneId.systemDefault()).toInstant());
        TelemetryEvent evAfter = new TelemetryEvent();
        evAfter.setEventName("ai.turn");
        evAfter.setTs(day.atTime(15, 10).atZone(ZoneId.systemDefault()).toInstant());
        when(events.findByTsBetween(any(), any())).thenReturn(List.of(evBefore, evAfter));

        TokenUsage tokBefore = new TokenUsage();
        tokBefore.setUserId(USER);
        tokBefore.setProjectId(101L);
        tokBefore.setTotalTokens(500);
        tokBefore.setCostSource("platform");
        tokBefore.setCreatedAt(day.atTime(11, 0));

        TokenUsage tokAfter = new TokenUsage();
        tokAfter.setUserId(USER);
        tokAfter.setProjectId(101L);
        tokAfter.setTotalTokens(120);
        tokAfter.setCostSource("platform");
        tokAfter.setCreatedAt(day.atTime(15, 15));
        when(tokenUsages.findByCreatedAtAfter(any())).thenReturn(List.of(tokBefore, tokAfter));

        Map<String, Object> payload = rollupService.rollupFor(day, USER, consentAt);

        assertEquals(35L, payload.get("activeMinutes"), "只应计入 14:00 之后的 35 分钟");
        assertEquals(1L, payload.get("aiTurns"), "只应计入 14:00 之后的 1 次 ai.turn");
        @SuppressWarnings("unchecked")
        Map<String, Object> tokens = (Map<String, Object>) payload.get("tokens");
        assertEquals(120L, tokens.get("platform"), "只应计入 14:00 之后的 120 token");
    }

    @Test
    @DisplayName("第 4 条：多日补传中途账户切换，下一天立刻停止不再上传")
    void accountChangeMidLoopStopsRemainingDaysImmediately() {
        LocalDate today = LocalDate.now();
        LocalDate d2 = today.minusDays(2);
        LocalDate d1 = today.minusDays(1);

        when(workSessions.findByUserIdAndStartedAtBetween(anyLong(), any(), any())).thenAnswer(inv -> {
            LocalDate day = ((LocalDateTime) inv.getArgument(1)).toLocalDate();
            return (day.equals(d2) || day.equals(d1)) ? List.of(mergedWork(day, 10, 40)) : List.of();
        });

        Instant earlier = today.minusDays(10).atStartOfDay(ZoneId.systemDefault()).toInstant();
        when(accountService.fetchTeam()).thenReturn(teamPayload(
                "team-A", null, earlier.toString(), null, earlier.toString(), "team:team-A", false));

        usageSettings.setEnabled(true);
        kv.put("team.usage.enabledAt", earlier.toString());

        AtomicInteger uploads = new AtomicInteger();
        doAnswer(inv -> {
            if (uploads.incrementAndGet() == 1) {
                when(accountService.currentAccountIdOrNull()).thenReturn("acc-2");
            }
            return Map.of("ok", true);
        }).when(accountService).uploadTeamUsage(anyString());

        Map<String, Object> res = uploadService.uploadNow();

        assertEquals(1, uploads.get(), "账户在传完 d2 后已变，d1 绝不能继续传");
        assertEquals("scope_changed", res.get("reason"));
        assertFalse(usageSettings.alreadyUploaded(d1));
    }

    @Test
    @DisplayName("第 4 条：多日补传中途用户把项目名决定改为只传匿名编号，后续天数立即生效")
    void projectNameDecisionChangeMidLoopTakesEffectOnNextDay() throws Exception {
        LocalDate today = LocalDate.now();
        LocalDate d2 = today.minusDays(2);
        LocalDate d1 = today.minusDays(1);

        com.checkba.model.entity.Project proj = new com.checkba.model.entity.Project();
        proj.setId(101L);
        proj.setName("敏感客户并购案");
        when(projects.findById(101L)).thenReturn(java.util.Optional.of(proj));

        when(workSessions.findByUserIdAndStartedAtBetween(anyLong(), any(), any())).thenAnswer(inv -> {
            LocalDate day = ((LocalDateTime) inv.getArgument(1)).toLocalDate();
            return (day.equals(d2) || day.equals(d1)) ? List.of(mergedWork(day, 10, 40)) : List.of();
        });

        Instant earlier = today.minusDays(10).atStartOfDay(ZoneId.systemDefault()).toInstant();
        Map<String, Object> body = teamPayload(
                "team-A", null, earlier.toString(), null, earlier.toString(), "team:team-A", false);
        @SuppressWarnings("unchecked")
        Map<String, Object> teamMap = (Map<String, Object>) body.get("team");
        teamMap.put("shareProjectNames", true);
        when(accountService.fetchTeam()).thenReturn(body);

        usageSettings.setEnabled(true);
        kv.put("team.usage.enabledAt", earlier.toString());
        projectNameNotice.decide(true);

        List<String> sent = new ArrayList<>();
        doAnswer(inv -> {
            sent.add(inv.getArgument(0));
            if (sent.size() == 1) {
                projectNameNotice.decide(false);
            }
            return Map.of("ok", true);
        }).when(accountService).uploadTeamUsage(anyString());

        uploadService.uploadNow();

        assertEquals(2, sent.size());
        assertTrue(sent.get(0).contains("敏感客户并购案"), "第 1 天在拒绝前应带项目名");
        assertFalse(sent.get(1).contains("敏感客户并购案"), "第 2 天改为只传匿名编号后绝不能再带项目名");
    }

    // ==================== 官网 #392 联动：统一起算日 / replaceLegacy / 403 处理 ====================

    @Test
    @DisplayName("联动一：桌面直接采用官网下发的 usageStartDate，同时仍受本机 enabledAt 约束")
    void usesServerUsageStartDateDirectlyAndStillRespectsLocalConsent() throws Exception {
        LocalDate today = LocalDate.now();
        LocalDate d4 = today.minusDays(4);
        LocalDate d3 = today.minusDays(3);
        LocalDate d2 = today.minusDays(2);
        LocalDate d1 = today.minusDays(1);

        when(workSessions.findByUserIdAndStartedAtBetween(anyLong(), any(), any())).thenAnswer(inv -> {
            LocalDate day = ((LocalDateTime) inv.getArgument(1)).toLocalDate();
            if (day.equals(d4) || day.equals(d3) || day.equals(d2) || day.equals(d1)) {
                return List.of(mergedWork(day, 10, 45));
            }
            return List.of();
        });

        // 官网即使把 boardEnabledAt 记在 10 天前，只要官网算出的 usageStartDate = d2，桌面必须直接用 d2（不传 d4/d3）
        Instant earlier = today.minusDays(10).atStartOfDay(ZoneId.systemDefault()).toInstant();
        Map<String, Object> body = teamPayload(
                "team-A", null, earlier.toString(), null, earlier.toString(), "team:team-A", false);
        body.put("usageStartDate", d2.toString());
        when(accountService.fetchTeam()).thenReturn(body);

        usageSettings.setEnabled(true);
        kv.put("team.usage.enabledAt", earlier.toString());

        List<String> sentDates = new ArrayList<>();
        doAnswer(inv -> {
            Map<?, ?> parsed = mapper.readValue((String) inv.getArgument(0), Map.class);
            sentDates.add(String.valueOf(parsed.get("date")));
            return Map.of("ok", true);
        }).when(accountService).uploadTeamUsage(anyString());

        uploadService.uploadNow();

        assertEquals(List.of(d2.toString(), d1.toString()), sentDates,
                "桌面必须直接采用官网 usageStartDate，跳过 d4/d3，只传 d2 与 d1");
    }

    @Test
    @DisplayName("联动三：老桌面升级到新桌面沿用已上报台账不重传旧日，重传旧日时带 replaceLegacy，第二台新机不带")
    void legacyUpgradeInheritsLedgerAndOnlyMarksReplaceLegacyForOwnLegacyDays() throws Exception {
        LocalDate today = LocalDate.now();
        LocalDate d2 = today.minusDays(2);
        LocalDate d1 = today.minusDays(1);

        when(workSessions.findByUserIdAndStartedAtBetween(anyLong(), any(), any())).thenAnswer(inv -> {
            LocalDate day = ((LocalDateTime) inv.getArgument(1)).toLocalDate();
            if (day.equals(d2) || day.equals(d1)) return List.of(mergedWork(day, 10, 50));
            return List.of();
        });

        Instant earlier = today.minusDays(10).atStartOfDay(ZoneId.systemDefault()).toInstant();
        Map<String, Object> body = teamPayload(
                "team-A", null, earlier.toString(), null, earlier.toString(), "team:team-A", false);
        body.put("usageStartDate", today.minusDays(5).toString());
        when(accountService.fetchTeam()).thenReturn(body);

        // 模拟 0.99.0 老桌面升级前状态：已开启、已传过 d2、没有 enabledAt 与 consentScope
        kv.put(TeamUsageSettings.KEY_ENABLED, "true");
        kv.put(TeamUsageSettings.KEY_UPLOADED_DATES, d2.toString());
        kv.put(TeamUsageSettings.KEY_LAST_UPLOAD_AT, d2.atTime(23, 0).atZone(ZoneId.systemDefault()).toInstant().toString());

        List<Map<?, ?>> payloads = new ArrayList<>();
        doAnswer(inv -> {
            payloads.add(mapper.readValue((String) inv.getArgument(0), Map.class));
            return Map.of("ok", true);
        }).when(accountService).uploadTeamUsage(anyString());

        uploadService.uploadNow();

        assertEquals(1, payloads.size(), "升级后沿用旧台账，绝不重传老版本已报过的 d2，只传新日子 d1");
        assertEquals(d1.toString(), payloads.get(0).get("date"));
        assertFalse(Boolean.TRUE.equals(payloads.get(0).get("replaceLegacy")), "新日子不带 replaceLegacy");

        // 若本机确实需要重传老版本报过的 d2（例如台账被清除后重传该日），必须带上 replaceLegacy=true
        kv.put(TeamUsageSettings.KEY_UPLOADED_DATES, d1.toString());
        payloads.clear();
        uploadService.uploadNow();

        assertEquals(1, payloads.size(), "重传 d2 应发出 1 条");
        assertEquals(d2.toString(), payloads.get(0).get("date"));
        assertEquals(Boolean.TRUE, payloads.get(0).get("replaceLegacy"),
                "重传本机老版本报过的 d2 必须带上 replaceLegacy=true 以原子替换 legacy 行");
    }

    @Test
    @DisplayName("联动四：上报遇 403 date_before_usage_start / date_before_firm_join 跳过该日继续后续合法日")
    void handles403DateBeforeStartBySkippingAndContinuing() throws Exception {
        LocalDate today = LocalDate.now();
        LocalDate d2 = today.minusDays(2);
        LocalDate d1 = today.minusDays(1);

        when(workSessions.findByUserIdAndStartedAtBetween(anyLong(), any(), any())).thenAnswer(inv -> {
            LocalDate day = ((LocalDateTime) inv.getArgument(1)).toLocalDate();
            if (day.equals(d2) || day.equals(d1)) return List.of(mergedWork(day, 10, 40));
            return List.of();
        });

        Instant earlier = today.minusDays(10).atStartOfDay(ZoneId.systemDefault()).toInstant();
        Map<String, Object> body = teamPayload(
                "team-A", null, earlier.toString(), null, earlier.toString(), "team:team-A", false);
        body.put("usageStartDate", d2.toString());
        when(accountService.fetchTeam()).thenReturn(body);

        usageSettings.setEnabled(true);
        kv.put("team.usage.enabledAt", earlier.toString());

        List<String> succeededDates = new ArrayList<>();
        doAnswer(inv -> {
            Map<?, ?> parsed = mapper.readValue((String) inv.getArgument(0), Map.class);
            String date = String.valueOf(parsed.get("date"));
            if (d2.toString().equals(date)) {
                throw new com.checkba.service.account.AccountException(
                        com.checkba.service.account.AccountException.Kind.REJECTED,
                        "早于起算日", "date_before_usage_start");
            }
            succeededDates.add(date);
            return Map.of("ok", true);
        }).when(accountService).uploadTeamUsage(anyString());

        Map<String, Object> res = uploadService.uploadNow();

        assertEquals(1, res.get("uploaded"), "d2 被 403 date_before_usage_start 跳过后，d1 仍应成功上报");
        assertEquals(List.of(d1.toString()), succeededDates);
    }

    @Test
    @DisplayName("联动四：上报途中收到 403 workload_board_off 立即清缓存并转为 firm_not_opted_in 跳过")
    void handles403WorkloadBoardOffMidLoopCleanly() {
        LocalDate d1 = LocalDate.now().minusDays(1);
        when(workSessions.findByUserIdAndStartedAtBetween(anyLong(), any(), any())).thenAnswer(inv -> {
            LocalDate day = ((LocalDateTime) inv.getArgument(1)).toLocalDate();
            return day.equals(d1) ? List.of(mergedWork(day, 10, 40)) : List.of();
        });

        Instant earlier = LocalDate.now().minusDays(10).atStartOfDay(ZoneId.systemDefault()).toInstant();
        when(accountService.fetchTeam()).thenReturn(teamPayload(
                "team-A", null, earlier.toString(), null, earlier.toString(), "team:team-A", false));

        usageSettings.setEnabled(true);
        kv.put("team.usage.enabledAt", earlier.toString());
        doAnswer(inv -> {
            throw new com.checkba.service.account.AccountException(
                    com.checkba.service.account.AccountException.Kind.REJECTED,
                    "看板关闭", "workload_board_off");
        }).when(accountService).uploadTeamUsage(anyString());

        Map<String, Object> res = uploadService.uploadNow();

        assertEquals(true, res.get("skipped"));
        assertEquals("firm_not_opted_in", res.get("reason"));
        assertFalse(teamSettingsCache.workloadBoardEnabled(), "收到 workload_board_off 后应立即把本机缓存置为 false");
    }
}
