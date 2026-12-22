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
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * dev-board#2587：生产收件箱一天被灌约 270 条脚本反馈（每轮换新 installId、0.3 秒一条、同一组俄语句子循环，
 * 外加 appVersion=dev 的无头构建）。这里用真实的控制器 + 准入闸 + FeedbackService 重放那种流量，
 * 仓库层用内存列表模拟（与 FeedbackCloudInboxTest 同款）。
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

    @BeforeEach
    void setup() {
        repo = mock(UserFeedbackRepository.class);
        FeedbackAttachmentRepository attachmentRepo = mock(FeedbackAttachmentRepository.class);
        saved = new ArrayList<>();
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
        when(repo.findFirstByInstallIdAndTextAndCreatedAtAfterOrderByIdAsc(anyString(), anyString(), any()))
                .thenAnswer(inv -> saved.stream()
                        .filter(f -> inv.getArgument(0).equals(f.getInstallId()) && inv.getArgument(1).equals(f.getText())
                                && f.getCreatedAt().isAfter(inv.getArgument(2)))
                        .findFirst());
        when(repo.existsByTextAndInstallIdNotAndCreatedAtAfter(anyString(), anyString(), any()))
                .thenAnswer(inv -> saved.stream().anyMatch(f -> inv.getArgument(0).equals(f.getText())
                        && !inv.getArgument(1).equals(f.getInstallId())
                        && f.getCreatedAt().isAfter(inv.getArgument(2))));
        when(repo.countByInstallIdAndCreatedAtAfter(anyString(), any())).thenAnswer(inv -> saved.stream()
                .filter(f -> inv.getArgument(0).equals(f.getInstallId())).count());
        when(repo.countByCreatedAtAfter(any())).thenAnswer(inv -> (long) saved.size());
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

    private static String payload(String installId, String clientRef, String text, String appVersion) {
        return "{\"installId\":\"" + installId + "\",\"clientRef\":\"" + clientRef + "\",\"kind\":\"BUG\","
                + "\"text\":\"" + text + "\",\"page\":\"pages/project-overview/project-overview\","
                + "\"appVersion\":\"" + appVersion + "\",\"platform\":\"linux\"}";
    }

    private int post(String ip, String installId, String clientRef, String text, String appVersion) {
        ResponseEntity<?> resp = controller.ingest(payload(installId, clientRef, text, appVersion), List.of(), from(ip));
        return resp.getStatusCode().value();
    }

    @Test
    void replayOfTwentyFiveSubmissionsFromOneClientInSixtySecondsOnlyAcceptsTheFirstSix() {
        // 原样重放：同一来源，每条换一个新 installId（按安装的日配额因此形同虚设），0.3 秒一条
        int ok = 0, limited = 0;
        for (int i = 0; i < 25; i++) {
            int status = post("203.0.113.7", "fresh-install-" + i, "1", LOOP[i % LOOP.length] + " #" + i, "0.95.0");
            if (status == 200) ok++;
            if (status == 429) limited++;
            clock.addAndGet(300);
        }
        assertEquals(6, ok, "60 秒内同一来源只放行前 6 条");
        assertEquals(19, limited, "其余一律 429（上传方下轮再试，不算上传成功）");
        assertEquals(6, saved.size());

        // 另一个来源不受牵连
        assertEquals(200, post("198.51.100.20", "someone-else", "1", "Экспорт в PDF падает на большом документе.", "0.97.0"));
    }

    @Test
    void perIpHourlyCapHoldsEvenWhenSpreadOverMinutes() {
        int ok = 0;
        for (int i = 0; i < 40; i++) {
            if (post("203.0.113.8", "inst-" + i, "1", "Distinct feedback text number " + i + " for hourly cap", "0.97.0") == 200) ok++;
            clock.addAndGet(61_000); // 每条隔一分多钟，分钟闸不触发
        }
        assertEquals(30, ok, "一小时内同一来源最多 30 条");
        clock.addAndGet(3_600_000);
        assertEquals(200, post("203.0.113.8", "inst-late", "1", "After an hour the window has moved on, accepted again", "0.97.0"));
    }

    @Test
    void sameInstallResendingTheSameTextUnderNewClientRefsIsMergedIntoOneRow() {
        String text = LOOP[1];
        for (int i = 1; i <= 25; i++) {
            // 每条用不同来源，专门隔离出「同一客户端同文去重」这一层
            assertEquals(200, post("192.0.2." + i, "same-install", String.valueOf(i), text, "0.95.0"));
        }
        assertEquals(1, saved.size(), "同一安装同一段话只留第一条");
        assertEquals(UserFeedback.STATUS_NEW, saved.get(0).getStatus());
    }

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
    void textAlreadySentByAnotherInstallIsTaggedNoiseButShortCommonTextIsNot() {
        assertEquals(200, post("203.0.113.10", "run-1", "1", LOOP[2], "0.95.0"));
        clock.addAndGet(120_000);
        assertEquals(200, post("203.0.113.11", "run-2", "1", LOOP[2], "0.95.0"));
        assertEquals(UserFeedback.STATUS_NEW, saved.get(0).getStatus(), "第一次出现照常进队列，由人判断");
        assertEquals(UserFeedback.STATUS_SKIPPED, saved.get(1).getStatus(), "换新安装重灌同一句：打噪声标签");
        assertTrue(saved.get(1).getTriageJson().contains("repeated-text-across-installs"));

        // 很短的话不同用户真会撞上，不能当脚本处理
        assertEquals(200, post("198.51.100.1", "user-a", "1", "导出崩了", "0.97.0"));
        assertEquals(200, post("198.51.100.2", "user-b", "1", "导出崩了", "0.97.0"));
        assertEquals(UserFeedback.STATUS_NEW, saved.get(3).getStatus());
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

        // 跟随站点（未钉地址）：走排除 dev 行的查询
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
