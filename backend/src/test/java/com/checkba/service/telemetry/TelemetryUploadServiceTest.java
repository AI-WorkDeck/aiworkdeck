// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.telemetry;

import com.checkba.model.entity.TelemetryDailyRollup;
import com.checkba.repository.TelemetryDailyRollupRepository;
import com.checkba.repository.TelemetryEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 病灶：sync() 每轮只补算"昨日"一天。这是一个不常驻 24/7 的桌面应用——用户关了几天
 * 没开（长周末），再打开时 onStartup()/scheduledSync() 只算回前一天，中间那几天
 * telemetry_event 表里明明有数据，却永远不会有对应的 TelemetryDailyRollup 行，
 * 那几天的匿名统计永久静默丢失，没有任何日志或错误信号。
 */
class TelemetryUploadServiceTest {

    TelemetryDailyRollupRepository rollupRepository;
    TelemetryEventRepository eventRepository;
    TelemetryRollupService rollupService;
    TelemetrySettings settings;
    InstallIdentityService identity;
    TelemetryUploadService service;

    @BeforeEach
    void setUp() {
        rollupRepository = mock(TelemetryDailyRollupRepository.class);
        eventRepository = mock(TelemetryEventRepository.class);
        rollupService = mock(TelemetryRollupService.class);
        settings = mock(TelemetrySettings.class);
        identity = mock(InstallIdentityService.class);
        // rollup 上报关掉，sync() 补算完当天缺口后直接返回，不需要再打桩上传链路
        when(settings.rollupEnabled()).thenReturn(false);
        // 默认每天都已经有 rollup 行——测试各自按需覆盖成"缺失"
        when(rollupRepository.findBySiteAndDate(any(), any())).thenAnswer(inv ->
                Optional.of(new TelemetryDailyRollup()));

        service = new TelemetryUploadService(rollupRepository, eventRepository, rollupService,
                settings, identity, "https://example.invalid/telemetry", (url, body) -> 200);
    }

    @Test
    void afterASwitchTheRowsOfTheNewSiteGoToItsAddress() {
        var sites = mock(com.checkba.service.site.SiteProfileService.class);
        when(sites.siteChosen()).thenReturn(true);
        when(sites.mayContact(any())).thenReturn(true);
        when(sites.statisticsSite()).thenReturn("cn");
        when(sites.statisticsAddress(any())).thenAnswer(call -> call.getArgument(0));
        when(settings.rollupEnabled()).thenReturn(true);
        var pending = new TelemetryDailyRollup();
        pending.setDate(LocalDate.now().minusDays(1));
        pending.setPayload("{}");
        when(rollupRepository.findBySiteAndUploadedFalseAndDateAfter(eq("intl"), any())).thenReturn(java.util.List.of(pending));
        var sent = new java.util.ArrayList<String>();
        service = new TelemetryUploadService(rollupRepository, eventRepository, rollupService,
                settings, identity, "https://custom.invalid/telemetry", (url, body) -> {
                    sent.add(url); return 200;
                }, sites);
        // The repository is asked for the rows of the new site only (TelemetryStaysOnItsSiteTest), and they go to its address
        when(sites.statisticsSite()).thenReturn("intl");
        when(sites.statisticsAddress(any())).thenReturn("https://intl.invalid/telemetry");
        service.sync();
        assertEquals(java.util.List.of("https://intl.invalid/telemetry/rollup"), sent);
        verify(rollupRepository).save(pending);
    }

    @Test
    void siteSwitchDuringBatchStopsRemainingUploads() {
        var sites = mock(com.checkba.service.site.SiteProfileService.class);
        when(sites.siteChosen()).thenReturn(true);
        when(sites.mayContact(any())).thenReturn(true);
        when(sites.statisticsSite()).thenReturn("cn");
        when(sites.statisticsAddress(any())).thenAnswer(call -> call.getArgument(0));
        when(settings.rollupEnabled()).thenReturn(true);
        when(settings.eventsEnabled()).thenReturn(true);
        var first = new TelemetryDailyRollup();first.setPayload("{}");
        var second = new TelemetryDailyRollup();second.setPayload("{}");
        when(rollupRepository.findBySiteAndUploadedFalseAndDateAfter(any(), any())).thenReturn(java.util.List.of(first, second));
        var sent = new java.util.ArrayList<String>();
        service = new TelemetryUploadService(rollupRepository, eventRepository, rollupService,
                settings, identity, "https://example.invalid/telemetry", (url, body) -> {
                    sent.add(url);when(sites.statisticsSite()).thenReturn("intl");return 200;
                }, sites);
        service.sync();
        assertEquals(1, sent.size());
        verify(rollupRepository).save(first);
        verify(rollupRepository, never()).save(second);
    }

    @Test
    @DisplayName("昨日无条件重算（late-arriving 事件在临近午夜才落库）")
    void yesterdayIsAlwaysRolledUpUnconditionally() {
        service.sync();

        verify(rollupService).rollupFor("cn", LocalDate.now().minusDays(1));
    }

    @Test
    @DisplayName("应用关了几天没开：中间跳过的日子在下次启动时被补算")
    void gapDaysWithoutAnyRollupRowAreBackfilled() {
        LocalDate today = LocalDate.now();
        LocalDate gapDay = today.minusDays(3); // 长周末跳过的那天，events 表有数据但从没算过
        when(rollupRepository.findBySiteAndDate("cn", gapDay)).thenReturn(Optional.empty());

        service.sync();

        verify(rollupService).rollupFor("cn", gapDay);
    }

    @Test
    @DisplayName("已经有 rollup 行的老日子不重复计算（只补真正缺失的）")
    void alreadyRolledUpOlderDaysAreNotRecomputed() {
        LocalDate twoDaysAgo = LocalDate.now().minusDays(2);
        // 默认桩已经让 findByDate 一律返回"存在"

        service.sync();

        verify(rollupService, never()).rollupFor("cn", twoDaysAgo);
    }

    @Test
    @DisplayName("回溯窗口有界：不会无限往前找缺口")
    void backfillWindowIsBounded() {
        when(rollupRepository.findBySiteAndDate(any(), any())).thenReturn(Optional.empty()); // 全部"缺失"

        service.sync();

        // 30 天窗口（与 uploadPendingRollups 的补传窗口口径一致）：昨天 + 更早 29 天 = 30 次
        verify(rollupService, times(30)).rollupFor(any(), any());
    }

    @Test
    void freshInstallWithoutASiteChoiceUploadsNothing() {
        var sites = mock(com.checkba.service.site.SiteProfileService.class);
        when(sites.siteChosen()).thenReturn(false);
        when(sites.mayContact(any())).thenReturn(false);
        when(sites.statisticsSite()).thenReturn("cn");
        when(sites.statisticsAddress(any())).thenAnswer(call -> call.getArgument(0));
        when(settings.rollupEnabled()).thenReturn(true);
        var pending = new TelemetryDailyRollup();
        pending.setDate(LocalDate.now().minusDays(1));
        pending.setPayload("{}");
        when(rollupRepository.findBySiteAndUploadedFalseAndDateAfter(any(), any())).thenReturn(java.util.List.of(pending));
        var sent = new java.util.ArrayList<String>();
        service = new TelemetryUploadService(rollupRepository, eventRepository, rollupService,
                settings, identity, "https://custom.invalid/telemetry", (url, body) -> { sent.add(url); return 200; }, sites);
        service.sync();
        assertEquals(java.util.List.of(), sent);
        verify(rollupRepository, never()).save(any());
    }

    private java.util.List<String> eventBatchesSent(int firstAnswer) {
        when(settings.rollupEnabled()).thenReturn(true);
        when(settings.eventsEnabled()).thenReturn(true);
        when(identity.installId()).thenReturn("install");
        var cursor = new java.util.concurrent.atomic.AtomicReference<>(java.time.Instant.EPOCH);
        when(settings.eventsCursor("cn")).thenAnswer(call -> cursor.get());
        org.mockito.Mockito.doAnswer(call -> { cursor.set(call.getArgument(1)); return null; }).when(settings).setEventsCursor(eq("cn"), any());
        var event = new com.checkba.model.entity.TelemetryEvent();
        event.setTs(java.time.Instant.now().minusSeconds(60));
        event.setEventName("opened");
        when(eventRepository.findBySiteAndTsAfterOrderByTsAsc(eq("cn"), any())).thenAnswer(call ->
                event.getTs().isAfter(call.getArgument(1)) ? java.util.List.of(event) : java.util.List.of());
        var sent = new java.util.ArrayList<String>();
        service = new TelemetryUploadService(rollupRepository, eventRepository, rollupService, settings, identity,
                "https://example.invalid/telemetry", (url, body) -> {
                    if (!url.endsWith("/events")) return 200;
                    sent.add(body);
                    return sent.size() == 1 ? firstAnswer : 200;
                });
        service.sync();
        service.sync();
        return sent;
    }

    @Test
    @DisplayName("502：对方可能已经收下，事件没有编号认不出重复，那一批不再发")
    void anEventBatchTheSiteMayHaveStoredIsNotSentAgain() {
        assertEquals(1, eventBatchesSent(502).size());
    }

    @Test
    @DisplayName("503：没有收下，下一轮照常补传")
    void anEventBatchTheSiteDidNotTakeIsSentAgain() {
        assertEquals(2, eventBatchesSent(503).size());
    }

    @Test
    @DisplayName("日汇总回 502：下一轮再发同一天同一份，收下后不再发（收件端按安装编号加日期覆盖）")
    void aDailyTotalWhoseAnswerWasLostIsSentAgainUnchanged() {
        when(settings.rollupEnabled()).thenReturn(true);
        var day = new TelemetryDailyRollup();
        day.setDate(LocalDate.now().minusDays(1));
        day.setPayload("{\"installId\":\"install\",\"date\":\"2026-12-30\"}");
        when(rollupRepository.findBySiteAndUploadedFalseAndDateAfter(any(), any())).thenAnswer(call ->
                day.isUploaded() ? java.util.List.of() : java.util.List.of(day));
        var sent = new java.util.ArrayList<String>();
        service = new TelemetryUploadService(rollupRepository, eventRepository, rollupService, settings, identity,
                "https://example.invalid/telemetry", (url, body) -> { sent.add(body); return sent.size() == 1 ? 502 : 200; });
        for (int i = 0; i < 3; i++) service.sync();
        assertEquals(2, sent.size());
        assertEquals(sent.get(0), sent.get(1));
    }

    /** dev-board#3198: the site keeps the last copy to arrive, so an old one arriving late must not win over a new one. */
    @Test
    @DisplayName("日汇总：旧的晚到，不盖掉新的")
    void anOlderDailyTotalArrivingLateDoesNotReplaceTheNewOne() {
        var stored = new java.util.concurrent.ConcurrentHashMap<String, String>();
        settings = new TelemetrySettings(settingsIn(stored));
        var day = new TelemetryDailyRollup();
        day.setDate(LocalDate.now().minusDays(1));
        day.setPayload("10");
        when(rollupRepository.findBySiteAndUploadedFalseAndDateAfter(any(), any())).thenAnswer(call ->
                day.isUploaded() ? java.util.List.of() : java.util.List.of(day));
        var onItsWay = new java.util.ArrayList<String>();
        var atTheSite = new java.util.ArrayList<String>(); // the last one is what the site shows
        TelemetryUploadService.HttpTransport site = (url, body) -> {
            if (onItsWay.isEmpty()) {
                onItsWay.add(body);
                throw new java.net.http.HttpTimeoutException("no answer");
            }
            atTheSite.add(body);
            return 200;
        };
        sentThrough(site).sync();
        day.setPayload("25");
        sentThrough(site).sync(); // also after a restart: nothing but the stored settings is shared
        assertEquals(java.util.List.of(), atTheSite, "the older copy may still arrive");

        atTheSite.addAll(onItsWay); // now it does
        stored.put(TelemetrySettings.KEY_ROLLUP_SENT_AT + ".cn", java.time.Instant.now().minusSeconds(601).toString());
        sentThrough(site).sync();
        assertEquals(java.util.List.of("10", "25"), atTheSite);
        assertEquals("", stored.get(TelemetrySettings.KEY_ROLLUP_SENT_AT + ".cn"));
    }

    @Test
    void aSiteThatWasNeverReachedOrSaidNoIsAskedAgainAtOnce() {
        for (int first : new int[]{0, 503, 500}) {
            settings = new TelemetrySettings(settingsIn(new java.util.concurrent.ConcurrentHashMap<>()));
            var day = new TelemetryDailyRollup();
            day.setPayload("{}");
            when(rollupRepository.findBySiteAndUploadedFalseAndDateAfter(any(), any())).thenReturn(java.util.List.of(day));
            var asked = new java.util.concurrent.atomic.AtomicInteger();
            var upload = sentThrough((url, body) -> {
                if (asked.incrementAndGet() > 1) return 200;
                if (first == 0) throw new java.net.ConnectException("refused");
                return first;
            });
            upload.sync();
            upload.sync();
            assertEquals(2, asked.get());
        }
    }

    @Test
    void twoRoundsAtTheSameTimeNeverHaveTwoDailyTotalsOnTheirWay() throws Exception {
        settings = new TelemetrySettings(settingsIn(new java.util.concurrent.ConcurrentHashMap<>()));
        var day = new TelemetryDailyRollup();
        day.setPayload("{}");
        when(rollupRepository.findBySiteAndUploadedFalseAndDateAfter(any(), any())).thenReturn(java.util.List.of(day));
        var now = new java.util.concurrent.atomic.AtomicInteger();
        var most = new java.util.concurrent.atomic.AtomicInteger();
        var upload = sentThrough((url, body) -> {
            most.accumulateAndGet(now.incrementAndGet(), Math::max);
            Thread.sleep(100);
            now.decrementAndGet();
            return 200;
        });
        Thread other = new Thread(upload::sync);
        other.start();
        upload.sync();
        other.join();
        assertEquals(1, most.get());
    }

    private TelemetryUploadService sentThrough(TelemetryUploadService.HttpTransport site) {
        return new TelemetryUploadService(rollupRepository, eventRepository, rollupService, settings, identity,
                "https://example.invalid/telemetry", site);
    }

    private static com.checkba.service.SystemSettingService settingsIn(java.util.Map<String, String> stored) {
        var store = mock(com.checkba.service.SystemSettingService.class);
        when(store.get(any(), any())).thenAnswer(i -> stored.getOrDefault(i.<String>getArgument(0), i.getArgument(1)));
        org.mockito.Mockito.doAnswer(i -> stored.put(i.getArgument(0), i.getArgument(1))).when(store).set(any(), any());
        return store;
    }
}
