// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.feedback;

import com.checkba.controller.FeedbackIngestController;
import com.checkba.model.entity.FeedbackAttachment;
import com.checkba.model.entity.UserFeedback;
import com.checkba.repository.FeedbackAttachmentRepository;
import com.checkba.repository.UserFeedbackRepository;
import com.checkba.service.telemetry.InstallIdentityService;
import com.checkba.storage.ProjectStorageResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.domain.Pageable;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * dev-board#2587：生产收件箱一天被灌约 270 条脚本反馈（每轮换新 installId、0.3 秒一条、同一组俄语句子循环，
 * 外加 appVersion=dev 的无头构建）。这里用真实的控制器 + 准入闸 + FeedbackService 重放那种流量，
 * 仓库层用内存列表模拟（与 FeedbackCloudInboxTest 同款）；查询本身的 SQL 语义在
 * {@code UserFeedbackRepositoryFloodQueriesTest} 里用真实 H2 验。
 */
class FeedbackIngestFloodTest {

    @TempDir
    Path root;

    UserFeedbackRepository repo;
    List<UserFeedback> saved;
    FeedbackService service;
    FeedbackIngestGuard guard;
    FeedbackIngestController controller;
    AtomicLong clock;

    private static final String[] LOOP = {
            "В дереве файлов удобно использовать поиск по тегам — не хватает фильтра по нескольким тегам.",
            "После переоткрытия отчёта якоря доказательств показывают неверную строку в абзаце.",
            "Добавьте, пожалуйста, выгрузку отчёта о правовой проверке в один DOCX.",
    };
    private static final String AI_REPORT_CTX = "{\"client\":{\"type\":\"ai-content-report\",\"conversationId\":\"c-1\"}}";

    private static boolean dev(UserFeedback f) {
        return f.getAppVersion() != null && "dev".equalsIgnoreCase(f.getAppVersion().trim());
    }

    @BeforeEach
    void setup() {
        repo = mock(UserFeedbackRepository.class);
        FeedbackAttachmentRepository attachmentRepo = mock(FeedbackAttachmentRepository.class);
        saved = new java.util.concurrent.CopyOnWriteArrayList<>();
        AtomicLong ids = new AtomicLong();
        when(repo.save(any(UserFeedback.class))).thenAnswer(inv -> {
            UserFeedback fb = inv.getArgument(0);
            if (fb.getId() == null) {
                fb.setId(ids.incrementAndGet());
                saved.add(fb);
            }
            return fb;
        });
        when(repo.findByInstallIdAndClientRef(anyString(), anyString())).thenAnswer(inv -> saved.stream()
                .filter(f -> inv.getArgument(0).equals(f.getInstallId()) && inv.getArgument(1).equals(f.getClientRef()))
                .findFirst());
        when(repo.findByInstallIdAndSourceAndClientRefIn(anyString(), anyString(), anyList())).thenAnswer(inv -> saved.stream()
                .filter(f -> inv.getArgument(0).equals(f.getInstallId())
                        && ((List<?>) inv.getArgument(2)).contains(f.getClientRef()))
                .toList());
        when(repo.findFirstByInstallIdAndTextAndStatusAndCreatedAtAfterOrderByIdAsc(anyString(), anyString(), anyString(), any()))
                .thenAnswer(inv -> saved.stream()
                        .filter(f -> inv.getArgument(0).equals(f.getInstallId()) && inv.getArgument(1).equals(f.getText())
                                && inv.getArgument(2).equals(f.getStatus()) && f.getCreatedAt().isAfter(inv.getArgument(3)))
                        .findFirst());
        when(repo.countOtherReleaseInstallsWithText(anyString(), anyString(), any()))
                .thenAnswer(inv -> saved.stream().filter(f -> inv.getArgument(0).equals(f.getText())
                                && !inv.getArgument(1).equals(f.getInstallId()) && !dev(f)
                                && f.getCreatedAt().isAfter(inv.getArgument(2)))
                        .map(UserFeedback::getInstallId).distinct().count());
        when(repo.countByInstallIdAndCreatedAtAfter(anyString(), any())).thenAnswer(inv -> saved.stream()
                .filter(f -> inv.getArgument(0).equals(f.getInstallId())).count());
        when(repo.countByCreatedAtAfter(any())).thenAnswer(inv -> (long) saved.size());
        doAnswer(inv -> {
            saved.remove((UserFeedback) inv.getArgument(0));
            return null;
        }).when(repo).delete(any(UserFeedback.class));
        when(attachmentRepo.save(any(FeedbackAttachment.class))).thenAnswer(inv -> inv.getArgument(0));

        ProjectStorageResolver resolver = mock(ProjectStorageResolver.class);
        when(resolver.globalRoot()).thenReturn(root);
        service = new FeedbackService(repo, attachmentRepo, resolver,
                new FeedbackContextCollector("cloud-test", ""),
                new VoiceTranscriptionService(false, "", "", "", null));

        guard = new FeedbackIngestGuard(repo);
        ReflectionTestUtils.setField(guard, "enabled", true);
        ReflectionTestUtils.setField(guard, "perInstallDaily", 20);
        ReflectionTestUtils.setField(guard, "globalDaily", 2000);
        ReflectionTestUtils.setField(guard, "maxAttachments", 4);
        ReflectionTestUtils.setField(guard, "maxAttachmentBytes", 5_242_880L);
        ReflectionTestUtils.setField(guard, "perIpPerMinute", 6);
        ReflectionTestUtils.setField(guard, "perIpHourly", 30);
        clock = new AtomicLong(1_000_000_000L);
        guard.setClock(clock::get);
        controller = new FeedbackIngestController(service, guard, repo);
    }

    /** nginx 同机反代：对端是回环，真实来源在 X-Real-IP（ClientIp 的约定）。 */
    private static MockHttpServletRequest from(String ip) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr("127.0.0.1");
        r.addHeader("X-Real-IP", ip);
        return r;
    }

    private static String json(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static String payload(String installId, String clientRef, String text, String appVersion, String contextJson) {
        return "{\"installId\":" + json(installId) + ",\"clientRef\":" + json(clientRef) + ",\"kind\":\"BUG\","
                + "\"text\":" + json(text) + ",\"page\":\"pages/project-overview/project-overview\","
                + "\"appVersion\":" + json(appVersion) + ",\"platform\":\"linux\""
                + (contextJson == null ? "" : ",\"contextJson\":" + json(contextJson)) + "}";
    }

    private int post(String ip, String installId, String clientRef, String text, String appVersion) {
        return post(ip, installId, clientRef, text, appVersion, null);
    }

    private int post(String ip, String installId, String clientRef, String text, String appVersion, String ctx) {
        ResponseEntity<?> resp = controller.ingest(payload(installId, clientRef, text, appVersion, ctx), List.of(), from(ip));
        return resp.getStatusCode().value();
    }

    private UserFeedback row(String installId, String clientRef) {
        return saved.stream().filter(f -> f.getInstallId().equals(installId) && f.getClientRef().equals(clientRef))
                .findFirst().orElseThrow();
    }

    // ---------- 验收 1：同一客户端 60 秒内 >20 条一字不差的提交 ----------

    @Test
    void replayOfTwentyFiveIdenticalSubmissionsFromOneClientInSixtySeconds() {
        int ok = 0, limited = 0;
        for (int i = 1; i <= 25; i++) {
            int status = post("203.0.113.7", "same-install", String.valueOf(i), LOOP[1], "0.95.0");
            if (status == 200) ok++;
            if (status == 429) limited++;
            clock.addAndGet(300); // 0.3 秒一条，与生产实录一致
        }
        assertEquals(6, ok, "60 秒内同一来源只收前 6 条");
        assertEquals(19, limited, "其余一律 429（上传方下轮再试，不算上传成功）");
        assertEquals(6, saved.size());
        assertEquals(1, saved.stream().filter(f -> UserFeedback.STATUS_NEW.equals(f.getStatus())).count(),
                "只有第一条进待分诊队列");
        UserFeedback twin = row("same-install", "2");
        assertEquals(UserFeedback.STATUS_HELD, twin.getStatus(), "其余先放一边，不是结论");
        assertNull(twin.getTriageVerdict(), "不打 NOISE 判定");
        assertNull(twin.getHandledAt());
        assertTrue(twin.getTriageJson().contains("duplicate-of-" + row("same-install", "1").getId()));
    }

    @Test
    void freshInstallIdPerSubmissionDoesNotEscapeTheSourceLimit() {
        // 生产实录：每轮换一个新 installId，按安装的日配额形同虚设
        int ok = 0;
        for (int i = 0; i < 25; i++) {
            if (post("203.0.113.7", "fresh-install-" + i, "1", LOOP[i % LOOP.length] + " #" + i, "0.95.0") == 200) ok++;
            clock.addAndGet(300);
        }
        assertEquals(6, ok);
        assertEquals(200, post("198.51.100.20", "someone-else", "1", "Экспорт в PDF падает на большом документе.", "0.97.0"),
                "另一个来源不受牵连");
    }

    @Test
    void perIpHourlyCapHoldsEvenWhenSpreadOverMinutes() {
        int ok = 0;
        for (int i = 0; i < 40; i++) {
            if (post("203.0.113.8", "inst-" + i, "1", "Distinct feedback text number " + i + " for hourly cap", "0.97.0") == 200) ok++;
            clock.addAndGet(61_000);
        }
        assertEquals(30, ok, "一小时内同一来源最多 30 条");
        clock.addAndGet(3_600_000);
        assertEquals(200, post("203.0.113.8", "inst-late", "1", "After an hour the window has moved on, accepted again", "0.97.0"));
    }

    @Test
    void rejectedAndReplayedRequestsDoNotConsumeSourceSlots() {
        // 六条永远传不上去的坏行排在前面（空正文）：不能把名额吃光、让后面的好行永远轮不到
        for (int i = 1; i <= 6; i++) post("203.0.113.12", "office", "bad-" + i, "", "0.97.0");
        for (int i = 1; i <= 6; i++) {
            assertEquals(200, post("203.0.113.12", "office", "good-" + i, "Real issue number " + i + " in the editor", "0.97.0"));
        }
        // 已收过的 clientRef 重传是幂等回放：照样 200、不占名额、不变两条
        for (int i = 1; i <= 6; i++) {
            assertEquals(200, post("203.0.113.12", "office", "good-" + i, "Real issue number " + i + " in the editor", "0.97.0"));
        }
        assertEquals(6, saved.size());
        assertEquals(429, post("203.0.113.12", "office", "good-7", "Real issue number 7 in the editor", "0.97.0"),
                "第 7 条新行才触到每分钟 6 条");
    }

    @Test
    void inactiveSourcesAreSweptFromMemory() {
        post("203.0.113.30", "a", "1", "first source feedback text", "0.97.0");
        post("203.0.113.31", "b", "1", "second source feedback text", "0.97.0");
        assertEquals(2, guard.trackedSources());
        clock.addAndGet(3_600_000 + 11 * 60_000);
        post("203.0.113.32", "c", "1", "third source feedback text", "0.97.0");
        assertEquals(1, guard.trackedSources(), "一小时没新记录的来源整条清掉");
    }

    /** 附件落盘那一步失败：模拟行已写库、截图没存成的瞬时存储故障。 */
    private static org.springframework.mock.web.MockMultipartFile screenshot(boolean storageFails) {
        return new org.springframework.mock.web.MockMultipartFile("files", "s.png", "image/png", new byte[]{1, 2, 3}) {
            @Override
            public void transferTo(java.nio.file.Path dest) throws java.io.IOException, IllegalStateException {
                if (storageFails) throw new java.io.IOException("disk unavailable");
                super.transferTo(dest);
            }
        };
    }

    @Test
    void attachmentStorageFailureAfterSaveRollsBackTheRowSoRetryKeepsTheScreenshotAndQuotaHolds() {
        String body = payload("shot-user", "7", "截图里那一页的修订标记丢了", "0.97.0", null);
        ResponseEntity<?> first = controller.ingest(body, List.of(screenshot(true)), from("198.51.100.90"));
        assertEquals(500, first.getStatusCode().value());
        assertTrue(saved.isEmpty(), "半成品行被撤回，不会被重试当成已收下");

        ResponseEntity<?> retry = controller.ingest(body, List.of(screenshot(false)), from("198.51.100.90"));
        assertEquals(200, retry.getStatusCode().value());
        assertEquals(1, saved.size());
        assertTrue(java.nio.file.Files.exists(root.resolve("feedback").resolve(String.valueOf(saved.get(0).getId())).resolve("img-1.png")),
                "重试把截图真正存下了");

        // 存储一直坏着时，换新 installId 狂刷也不会落下行来绕过来源名额
        for (int i = 0; i < 10; i++) {
            controller.ingest(payload("burst-" + i, "1", "storage outage burst " + i, "0.97.0", null),
                    List.of(screenshot(true)), from("203.0.113.66"));
        }
        assertEquals(1, saved.size());
    }

    // ---------- 同一客户端同文：保留每个 clientRef ----------

    @Test
    void sameInstallSameTextKeepsEveryClientRefAndItsStatusRoundTrips() {
        assertEquals(200, post("192.0.2.1", "inst-a", "1", "打不开", "0.97.0"));
        clock.addAndGet(61_000);
        assertEquals(200, post("192.0.2.1", "inst-a", "2", "打不开", "0.97.1"));
        assertEquals(2, saved.size(), "第二条也落库，版本/现场都在");
        assertEquals("0.97.1", row("inst-a", "2").getAppVersion());

        ResponseEntity<?> resp = controller.ingestStatus(Map.of("installId", "inst-a", "clientRefs", List.of("1", "2")));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) ((Map<String, Object>) ((Map<String, Object>) resp.getBody()).get("data")).get("items");
        assertEquals(2, items.size(), "回执同步按各自的 clientRef 都找得到");
        assertEquals(UserFeedback.STATUS_HELD, row("inst-a", "2").getStatus());
        assertEquals(UserFeedback.STATUS_NEW, items.stream().filter(m -> "2".equals(m.get("clientRef"))).findFirst().orElseThrow().get("status"),
                "HELD 对上传方报成待处理，桌面端才会接着轮询、等人看过的答复");
    }

    @Test
    void sameInstallRepeatAfterTheFirstWasHandledGoesBackToTriage() {
        post("192.0.2.2", "inst-b", "1", "保存后修订标记消失", "0.97.0");
        row("inst-b", "1").setStatus(UserFeedback.STATUS_EMAILED); // 第一条已经分诊过
        clock.addAndGet(61_000);
        post("192.0.2.2", "inst-b", "2", "保存后修订标记消失", "0.97.0");
        assertEquals(UserFeedback.STATUS_NEW, row("inst-b", "2").getStatus(), "复现了就该再让人看一次");
    }

    // ---------- 跨安装同文 ----------

    @Test
    void repeatedTextIsHeldOnlyAfterTwoOtherReleaseInstallsAlreadyReachedTriage() {
        String text = LOOP[2];
        post("203.0.113.40", "run-1", "1", text, "0.95.0");
        post("203.0.113.41", "run-2", "1", text, "0.95.0");
        post("203.0.113.42", "run-3", "1", text, "0.95.0");
        assertEquals(UserFeedback.STATUS_NEW, row("run-1", "1").getStatus());
        assertEquals(UserFeedback.STATUS_NEW, row("run-2", "1").getStatus(), "前两份照常进队列，人一定看得到");
        assertEquals(UserFeedback.STATUS_HELD, row("run-3", "1").getStatus());
        assertNull(row("run-3", "1").getTriageVerdict());
        assertTrue(row("run-3", "1").getTriageJson().contains("repeated-text-across-installs"));
    }

    @Test
    void devOnlyHistoryNeverSuppressesARealUser() {
        String text = "The application crashes when I try to save the document.";
        post("203.0.113.50", "dev-1", "1", text, "dev");
        post("203.0.113.51", "dev-2", "1", text, "dev");
        post("198.51.100.9", "real-user", "1", text, "0.97.0");
        assertEquals(UserFeedback.STATUS_SKIPPED, row("dev-1", "1").getStatus());
        assertEquals(UserFeedback.STATUS_NEW, row("real-user", "1").getStatus(), "dev 行不算进同文历史");
    }

    @Test
    void shortCommonTextIsNeverTreatedAsScripted() {
        for (int i = 1; i <= 4; i++) post("198.51.100." + i, "user-" + i, "1", "导出崩了", "0.97.0");
        assertTrue(saved.stream().allMatch(f -> UserFeedback.STATUS_NEW.equals(f.getStatus())));
    }

    @Test
    void pendingReportsHowManyAreHeldSoSomeoneLooks() {
        ReflectionTestUtils.setField(controller, "optimizerToken", "t0k");
        post("192.0.2.9", "inst-h", "1", "同一段话第一次", "0.97.0");
        clock.addAndGet(61_000);
        post("192.0.2.9", "inst-h", "2", "同一段话第一次", "0.97.0");
        ResponseEntity<?> resp = controller.pending("t0k", 5, 3);
        verify(repo).countByStatus(UserFeedback.STATUS_HELD);
        assertEquals(200, resp.getStatusCode().value());
    }

    @Test
    void concurrentRequestsFromOneSourceAcrossDifferentInstallLocksCannotOvershoot() throws Exception {
        // 25 个不同 installId（落在不同分条锁上）同一时刻从同一来源打进来：判定与占位原子，只能收 6 条
        int n = 25;
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger ok = new java.util.concurrent.atomic.AtomicInteger();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String inst = "race-" + i;
            Thread t = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException ignored) {
                }
                if (post("203.0.113.99", inst, "1", "Concurrent distinct text from " + inst, "0.95.0") == 200) ok.incrementAndGet();
            });
            threads.add(t);
            t.start();
        }
        start.countDown();
        for (Thread t : threads) t.join(5000);
        assertEquals(6, ok.get());
    }

    // ---------- AI 内容举报：永远走人工路线 ----------

    @Test
    void aiContentReportsAreNeverAutoTaggedSameInstallOrAcrossInstalls() {
        String text = "The assistant produced a defamatory statement about a named person.";
        post("198.51.100.60", "reporter", "1", text, "0.97.0", AI_REPORT_CTX);
        clock.addAndGet(61_000);
        post("198.51.100.60", "reporter", "2", text, "0.97.0", AI_REPORT_CTX);
        for (int i = 1; i <= 3; i++) post("198.51.100.7" + i, "other-" + i, "1", text, "0.97.0", AI_REPORT_CTX);
        assertEquals(5, saved.size(), "每条举报各自成行，会话现场不合并");
        assertTrue(saved.stream().allMatch(f -> UserFeedback.STATUS_NEW.equals(f.getStatus())));
        assertTrue(saved.stream().allMatch(f -> f.getTriageVerdict() == null));

        post("198.51.100.80", "dev-reporter", "1", text, "dev", AI_REPORT_CTX);
        assertEquals(UserFeedback.STATUS_NEW, row("dev-reporter", "1").getStatus(), "dev 构建发来的举报也走人工");
    }

    // ---------- 验收 2：dev 构建 ----------

    @Test
    void devBuildFeedbackIsKeptButNeverEntersTheTriageQueue() {
        assertEquals(200, post("203.0.113.9", "headless-dev", "19",
                "The project overview page loaded slowly and the sidebar navigation felt unresponsive.", "dev"));
        assertEquals(1, saved.size(), "不丢行，仍可在控制台查到");
        UserFeedback fb = saved.get(0);
        assertEquals(UserFeedback.STATUS_SKIPPED, fb.getStatus(), "/pending 只取 NEW，分诊不会再被它拉起来");
        assertEquals("NOISE", fb.getTriageVerdict());
        assertTrue(fb.getTriageJson().contains("dev-build"));
        assertNotNull(fb.getHandledAt());
    }

    @Test
    void ordinaryReleaseFeedbackIsUnchanged() {
        assertEquals(200, post("198.51.100.3", "real-user", "5", "保存后重新打开，修订标记全部消失了，请帮忙看一下", "0.97.0"));
        UserFeedback fb = saved.get(0);
        assertEquals(UserFeedback.STATUS_NEW, fb.getStatus());
        assertNull(fb.getTriageVerdict());
    }

    // ---------- 桌面端：dev 构建默认不上传 ----------

    private UserFeedback localRow(long id, String version) {
        UserFeedback fb = new UserFeedback();
        fb.setId(id);
        fb.setSource(UserFeedback.SOURCE_LOCAL);
        fb.setKind(UserFeedback.KIND_BUG);
        fb.setText("row " + id);
        fb.setAppVersion(version);
        fb.setUploaded(false);
        return fb;
    }

    @Test
    void desktopDevBuildDoesNotUploadUnlessTheAddressIsPinned() {
        InstallIdentityService identity = mock(InstallIdentityService.class);
        when(identity.installId()).thenReturn("install-me");
        UserFeedback release = localRow(2L, "0.97.0");
        when(repo.findUploadableExcludingDevBuilds(eq(UserFeedback.SOURCE_LOCAL), any(Pageable.class)))
                .thenReturn(List.of(release));
        List<String> sent = new ArrayList<>();
        FeedbackUploadService.Transport t = (url, ct, body) -> {
            sent.add(url);
            return new FeedbackUploadService.Transport.Response(200, "{\"code\":0,\"data\":{\"id\":1}}");
        };

        // 跟随站点（未钉地址）：走排除 dev 行的查询（其 SQL 语义见 UserFeedbackRepositoryFloodQueriesTest）
        new FeedbackUploadService(repo, service, identity, true, () -> "https://inbox.example/api/feedback/ingest", t, false).flush();
        verify(repo, never()).findByUploadedFalseAndSourceOrderByIdAsc(anyString(), any(Pageable.class));
        assertEquals(1, sent.size(), "正式版的行照常上传");
        assertTrue(release.isUploaded());

        // 显式钉了地址（联调）：dev 行也放行
        UserFeedback dev = localRow(3L, "dev");
        when(repo.findByUploadedFalseAndSourceOrderByIdAsc(eq(UserFeedback.SOURCE_LOCAL), any(Pageable.class)))
                .thenReturn(List.of(dev));
        new FeedbackUploadService(repo, service, identity, true, "http://127.0.0.1:9/pinned", t).flush();
        assertTrue(dev.isUploaded());
    }

    @Test
    void isDevBuildOnlyMatchesTheLiteralDevVersion() {
        assertTrue(FeedbackService.isDevBuild("dev"));
        assertTrue(FeedbackService.isDevBuild(" DEV "));
        assertFalse(FeedbackService.isDevBuild("0.97.0"));
        assertFalse(FeedbackService.isDevBuild(null));
        assertFalse(FeedbackService.isDevBuild("0.97.0-devtools"));
    }
}
