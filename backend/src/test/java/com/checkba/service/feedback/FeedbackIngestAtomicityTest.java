// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.feedback;

import com.checkba.controller.FeedbackIngestController;
import com.checkba.repository.FeedbackAttachmentRepository;
import com.checkba.repository.UserFeedbackRepository;
import com.checkba.storage.ProjectStorageResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

/**
 * dev-board#2587 复核：附件在行写库之后才存，存到一半失败时不能留下「有行、缺附件」的半成品——
 * 否则上传方重试同一个 clientRef 会命中它、被当成已收下，截图永远留在本机，来源名额也会被白退。
 * 这里用真实 JPA 事务（H2）+ 真实 FeedbackService 代理验证整体回滚；测试自身不包事务，让服务自己开。
 */
@DataJpaTest
@Import({FeedbackService.class, FeedbackIngestAtomicityTest.Beans.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class FeedbackIngestAtomicityTest {

    static class Beans {
        @org.springframework.context.annotation.Bean
        FeedbackContextCollector feedbackContextCollector() {
            return new FeedbackContextCollector("cloud-test");
        }

        @org.springframework.context.annotation.Bean
        VoiceTranscriptionService voiceTranscriptionService() {
            return new VoiceTranscriptionService(false, "", "", "", null);
        }
    }

    @TempDir
    static Path root;

    @Autowired
    FeedbackService service;
    @Autowired
    UserFeedbackRepository feedbackRepository;
    @SpyBean
    FeedbackAttachmentRepository attachmentRepository;
    @MockBean
    ProjectStorageResolver storageResolver;

    FeedbackIngestController controller;
    FeedbackIngestGuard guard;

    @BeforeEach
    void setUp() {
        when(storageResolver.globalRoot()).thenReturn(root);
        guard = new FeedbackIngestGuard(feedbackRepository);
        ReflectionTestUtils.setField(guard, "enabled", true);
        ReflectionTestUtils.setField(guard, "perInstallDaily", 20);
        ReflectionTestUtils.setField(guard, "globalDaily", 2000);
        ReflectionTestUtils.setField(guard, "maxAttachments", 4);
        ReflectionTestUtils.setField(guard, "maxAttachmentBytes", 5_242_880L);
        ReflectionTestUtils.setField(guard, "perIpPerMinute", 6);
        ReflectionTestUtils.setField(guard, "perIpHourly", 30);
        controller = new FeedbackIngestController(service, guard, feedbackRepository);
    }

    @AfterEach
    void cleanUp() {
        reset(attachmentRepository);
        attachmentRepository.deleteAll();
        feedbackRepository.deleteAll();
    }

    private static MockHttpServletRequest from(String ip) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr("127.0.0.1");
        r.addHeader("X-Real-IP", ip);
        return r;
    }

    private static String payload(String installId, String clientRef) {
        return "{\"installId\":\"" + installId + "\",\"clientRef\":\"" + clientRef + "\",\"kind\":\"BUG\","
                + "\"text\":\"截图里那一页的修订标记丢了\",\"appVersion\":\"0.97.0\",\"platform\":\"Windows 11\"}";
    }

    private static MockMultipartFile shot(String name, boolean storageFails) {
        return new MockMultipartFile("files", name, "image/png", new byte[]{1, 2, 3}) {
            @Override
            public void transferTo(Path dest) throws IOException, IllegalStateException {
                if (storageFails) throw new IOException("disk unavailable");
                super.transferTo(dest);
            }
        };
    }

    private void assertNothingPersisted() {
        assertEquals(0, feedbackRepository.count(), "行整体回滚");
        assertEquals(0, attachmentRepository.count(), "已写的附件行也一起回滚");
    }

    private void retrySucceedsWithBothScreenshots(String ip) {
        ResponseEntity<?> retry = controller.ingest(payload("shot-user", "7"),
                List.of(shot("a.png", false), shot("b.png", false)), from(ip));
        assertEquals(200, retry.getStatusCode().value());
        assertEquals(1, feedbackRepository.count());
        Long id = feedbackRepository.findAll().get(0).getId();
        assertEquals(2, attachmentRepository.findByFeedbackIdOrderByIdAsc(id).size(), "重试把两张截图都存下了");
        assertTrue(Files.exists(root.resolve("feedback").resolve(String.valueOf(id)).resolve("img-2.png")));
    }

    @Test
    void secondScreenshotFailingOnDiskRollsBackRowAndFirstAttachmentThenRetryStoresBoth() {
        ResponseEntity<?> first = controller.ingest(payload("shot-user", "7"),
                List.of(shot("a.png", false), shot("b.png", true)), from("198.51.100.90"));
        assertEquals(500, first.getStatusCode().value());
        assertNothingPersisted();
        retrySucceedsWithBothScreenshots("198.51.100.90");
    }

    @Test
    void attachmentRowWriteFailingInTheDatabaseRollsBackEverything() {
        AtomicInteger saves = new AtomicInteger();
        doAnswer(inv -> {
            if (saves.incrementAndGet() == 2) throw new org.springframework.dao.DataAccessResourceFailureException("db blip");
            return inv.callRealMethod();
        }).when(attachmentRepository).save(any());
        ResponseEntity<?> first = controller.ingest(payload("shot-user", "7"),
                List.of(shot("a.png", false), shot("b.png", false)), from("198.51.100.91"));
        assertEquals(500, first.getStatusCode().value());
        assertNothingPersisted();

        reset(attachmentRepository);
        retrySucceedsWithBothScreenshots("198.51.100.91");
    }

    @Test
    void storageOutageBurstWithFreshInstallIdsLeavesNoRowsToBypassTheSourceLimit() {
        for (int i = 0; i < 10; i++) {
            controller.ingest(payload("burst-" + i, "1"), List.of(shot("a.png", true)), from("203.0.113.66"));
        }
        assertNothingPersisted();
        // 没落下行，名额都退回了：同一来源接下来照常能收 6 条
        int ok = 0;
        for (int i = 0; i < 6; i++) {
            if (controller.ingest(payload("after-" + i, "1"), List.of(shot("a.png", false)), from("203.0.113.66"))
                    .getStatusCode().value() == 200) ok++;
        }
        assertEquals(6, ok);
    }

    /** dev-board#3198: the inbox stored the feedback, only its answer was lost (502). The next round must not make a second one. */
    @Test
    void feedbackWhoseAnswerWasLostIsSentAgainAndStaysOne() {
        var row = new com.checkba.model.entity.UserFeedback();
        row.setId(9L);
        row.setKind("BUG");
        row.setText("synthetic feedback");
        var local = org.mockito.Mockito.mock(UserFeedbackRepository.class);
        when(local.findByUploadedFalseAndSourceOrderByIdAsc(any(), any())).thenAnswer(i -> row.isUploaded() ? List.of() : List.of(row));
        var localService = org.mockito.Mockito.mock(FeedbackService.class);
        doAnswer(i -> { row.setUploaded(true); return null; }).when(localService).markUploaded(row);
        var identity = org.mockito.Mockito.mock(com.checkba.service.telemetry.InstallIdentityService.class);
        when(identity.installId()).thenReturn("install-lost");
        AtomicInteger posts = new AtomicInteger();
        var uploader = new FeedbackUploadService(local, localService, identity, true, "https://example.invalid/ingest", (url, type, body) -> {
            String text = new String(body, java.nio.charset.StandardCharsets.UTF_8);
            ResponseEntity<?> answer = controller.ingest(text.substring(text.indexOf('{'), text.lastIndexOf('}') + 1), List.of(), from("198.51.100.92"));
            assertEquals(200, answer.getStatusCode().value());
            if (posts.incrementAndGet() == 1) return new FeedbackUploadService.Transport.Response(502, "");
            return new FeedbackUploadService.Transport.Response(200, new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(answer.getBody()));
        });
        uploader.flush();
        assertFalse(row.isUploaded());
        uploader.flush();
        assertTrue(row.isUploaded());
        uploader.flush();
        assertEquals(2, posts.get());
        assertEquals(1, feedbackRepository.count());
    }

    /** The second copy arrives while the first is still being stored: one feedback, one screenshot, the same answer. */
    @Test
    void theSameFeedbackArrivingTwiceAtTheSameMomentStaysOne() throws Exception {
        var together = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 5; round++) {
                String ref = "both-" + round;
                var start = new java.util.concurrent.CountDownLatch(1);
                java.util.concurrent.Callable<ResponseEntity<?>> send = () -> {
                    start.await();
                    return controller.ingest(payload("install-both", ref), List.of(shot("a.png", false)), from("198.51.100.93"));
                };
                var first = together.submit(send);
                var second = together.submit(send);
                start.countDown();
                assertEquals(200, first.get().getStatusCode().value());
                assertEquals(200, second.get().getStatusCode().value());
                assertEquals(first.get().getBody(), second.get().getBody());
                assertEquals(round + 1, feedbackRepository.count());
                assertEquals(round + 1, attachmentRepository.count());
            }
        } finally {
            together.shutdownNow();
        }
    }
}
