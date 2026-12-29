// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tmeet;

import com.checkba.model.entity.TencentMeetingRecord;
import com.checkba.model.entity.TencentMeetingSyncConfig;
import com.checkba.repository.TencentMeetingRecordRepository;
import com.checkba.repository.TencentMeetingSyncConfigRepository;
import com.checkba.service.ProjectFileService;
import com.checkba.storage.StorageServiceFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

class TencentMeetingServiceTest {

    private TmeetCliService tmeetCliService;
    private TencentMeetingRecordRepository recordRepository;
    private TencentMeetingSyncConfigRepository configRepository;
    private ProjectFileService projectFileService;
    private StorageServiceFactory storageServiceFactory;
    private TencentMeetingService service;

    @BeforeEach
    void setUp() {
        tmeetCliService = Mockito.mock(TmeetCliService.class);
        recordRepository = Mockito.mock(TencentMeetingRecordRepository.class);
        configRepository = Mockito.mock(TencentMeetingSyncConfigRepository.class);
        projectFileService = Mockito.mock(ProjectFileService.class);
        storageServiceFactory = Mockito.mock(StorageServiceFactory.class);

        service = new TencentMeetingService(
                tmeetCliService, recordRepository, configRepository,
                projectFileService, storageServiceFactory,
                Mockito.mock(com.checkba.service.ProjectMemberService.class)
        );
    }

    @Test
    void testGetOrCreateConfig_NewUser() {
        when(configRepository.findByUserId(101L)).thenReturn(Optional.empty());
        when(configRepository.save(any(TencentMeetingSyncConfig.class)))
                .thenAnswer(inv -> inv.getArgument(0));

        TencentMeetingSyncConfig config = service.getOrCreateConfig(101L);
        assertNotNull(config);
        assertEquals(101L, config.getUserId());
        assertTrue(config.getAutoSync());
        assertEquals(60, config.getSyncIntervalMinutes());
        assertEquals(7, config.getSyncDays());
    }

    @Test
    void testRenderTranscriptText() {
        TencentMeetingRecord record = new TencentMeetingRecord();
        record.setTranscriptJson("[{\"startTime\":\"00:05\",\"speakerName\":\"张三\",\"text\":\"会议开始\"},"
                + "{\"startTime\":\"00:15\",\"speakerName\":\"李四\",\"text\":\"收到，讨论第一项\"}]");

        String text = service.renderTranscriptText(record);
        assertTrue(text.contains("[00:05] 张三：会议开始"));
        assertTrue(text.contains("[00:15] 李四：收到，讨论第一项"));
    }

    @Test
    void testKickoffPrompts() {
        TencentMeetingRecord record = new TencentMeetingRecord();
        record.setId(88L);
        record.setSubject("股权架构与投资人会议");
        record.setMeetingCode("123456789");
        record.setStartTime(LocalDateTime.of(2026, 10, 2, 14, 30));
        record.setDuration("45:00");
        record.setSpeakersJson("[\"张三\",\"李四\"]");

        String minutesPrompt = service.buildMinutesKickoffPrompt(record);
        assertTrue(minutesPrompt.startsWith("腾讯会议纪要："), "纪要 prompt 必须以触发词开头以命中 skill 注入");
        assertTrue(minutesPrompt.contains("股权架构与投资人会议"));
        assertTrue(minutesPrompt.contains("123456789"));
        assertTrue(minutesPrompt.contains("recordId=88"));
        assertTrue(minutesPrompt.contains("meeting_get_transcript") && minutesPrompt.contains("source=tencent"));

        String todosPrompt = service.buildTodosKickoffPrompt(record);
        assertTrue(todosPrompt.startsWith("腾讯会议待办："), "待办 prompt 必须以触发词开头以命中 skill 注入");
        assertTrue(todosPrompt.contains("task_create"));
        assertTrue(todosPrompt.contains("recordId=88"));
    }

    @Test
    void testSyncMeetings_NotAnnotatedWithMethodLevelTransactional() throws Exception {
        java.lang.reflect.Method m = TencentMeetingService.class.getMethod(
                "syncMeetings", Long.class, Long.class, boolean.class);
        assertFalse(m.isAnnotationPresent(org.springframework.transaction.annotation.Transactional.class),
                "syncMeetings 包含外部 CLI 子进程循环，不得挂方法级 @Transactional 占住连接池");
    }

    private void loggedIn() {
        com.checkba.service.tmeet.dto.TmeetAuthStatus auth = new com.checkba.service.tmeet.dto.TmeetAuthStatus();
        auth.setLoggedIn(true);
        when(tmeetCliService.getAuthStatus()).thenReturn(auth);
    }

    private static TencentMeetingSyncConfig cfg(boolean autoSync) {
        TencentMeetingSyncConfig c = new TencentMeetingSyncConfig();
        c.setUserId(7L);
        c.setAutoSync(autoSync);
        c.setSyncDays(7);
        return c;
    }

    @Test
    void syncDoesNotClobberConfigChangedDuringRun() {
        loggedIn();
        when(configRepository.findByUserId(7L)).thenReturn(Optional.of(cfg(true)), Optional.of(cfg(false)));
        List<TencentMeetingSyncConfig> saved = new ArrayList<>();
        when(configRepository.save(any(TencentMeetingSyncConfig.class))).thenAnswer(inv -> {
            TencentMeetingSyncConfig c = inv.getArgument(0);
            saved.add(c);
            return c;
        });

        service.syncMeetings(7L, null, false);

        TencentMeetingSyncConfig last = saved.get(saved.size() - 1);
        assertEquals("SUCCESS", last.getLastSyncStatus());
        assertFalse(last.getAutoSync());
    }

    @Test
    void secondConcurrentSyncRejected() throws Exception {
        loggedIn();
        when(configRepository.findByUserId(7L)).thenAnswer(inv -> Optional.of(cfg(true)));
        when(configRepository.save(any(TencentMeetingSyncConfig.class))).thenAnswer(inv -> inv.getArgument(0));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(tmeetCliService.listEndedMeetings(any(), any(), Mockito.anyInt(), any())).thenAnswer(inv -> {
            entered.countDown();
            release.await(10, TimeUnit.SECONDS);
            return List.of();
        });
        Thread first = new Thread(() -> service.syncMeetings(7L, null, false));
        first.start();
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            assertThrows(IllegalStateException.class, () -> service.syncMeetings(7L, null, false));
        } finally {
            release.countDown();
            first.join();
        }
        // 结束后可再次同步
        assertDoesNotThrow(() -> service.syncMeetings(7L, null, false));
    }

    /** 权限检查通过之后案卷才被删（dev-board#3032）：关联和导出都不写。 */
    @Test
    void aCaseDeletedJustAfterThePermissionCheckReceivesNothing() {
        var permissions = Mockito.mock(com.checkba.service.ProjectMemberService.class);
        when(permissions.hasWritePermission(5L, 7L)).thenReturn(true);
        service = new TencentMeetingService(tmeetCliService, recordRepository, configRepository,
                projectFileService, storageServiceFactory, permissions);
        var presence = Mockito.mock(com.checkba.service.ProjectPresence.class);
        when(presence.lock(5L)).thenReturn(false);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "presence", presence);
        TencentMeetingRecord record = new TencentMeetingRecord();
        record.setId(3L);
        record.setUserId(7L);
        record.setSubject("Synthetic meeting");
        when(recordRepository.findById(3L)).thenReturn(Optional.of(record));

        assertThrows(IllegalArgumentException.class, () -> service.linkProject(3L, 5L, 7L));
        assertThrows(IllegalArgumentException.class, () -> service.exportToProjectDoc(3L, 5L, 7L));

        Mockito.verify(recordRepository, Mockito.never()).save(any());
        Mockito.verifyNoInteractions(storageServiceFactory);
    }
}
