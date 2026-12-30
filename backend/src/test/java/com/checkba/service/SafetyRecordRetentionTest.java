// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.model.entity.FeedbackHandlingEvent;
import com.checkba.model.entity.User;
import com.checkba.model.entity.UserActivityLog;
import com.checkba.model.entity.UserFeedback;
import com.checkba.repository.FeedbackHandlingEventRepository;
import com.checkba.repository.UserActivityLogRepository;
import com.checkba.repository.UserFeedbackRepository;
import com.checkba.service.feedback.FeedbackAiReportService;
import com.checkba.service.feedback.FeedbackAiReportService.AiReportResolutionCommand;
import com.checkba.service.mobile.MobileAssistantContentSafetyService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 内容安全检查记录与系统复核单的到期清理。定时任务调用时外层没有事务，所以这里关掉 DataJpaTest 自带的事务。
 * 子类把同样的用例改跑在 180 天配置和真 PostgreSQL（task 包）上。
 */
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({SafetyRecordRetention.class, UserActivityLogService.class, ProjectMemberService.class, FeedbackAiReportService.class,
        MobileAssistantContentSafetyService.class})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:safety-retention-184;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
public class SafetyRecordRetentionTest {

    private static final String CHECK = "mobile_assistant_content";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired SafetyRecordRetention retention;
    @Autowired UserActivityLogService activity;
    @Autowired FeedbackAiReportService handling;
    @Autowired MobileAssistantContentSafetyService safety;
    @Autowired UserActivityLogRepository logs;
    @Autowired UserFeedbackRepository feedback;
    @Autowired FeedbackHandlingEventRepository events;
    @Autowired PlatformTransactionManager transactions;

    private int seq;

    /** 不配时的默认值；180 天的子类改写。 */
    protected int configuredDays() { return 184; }

    @BeforeEach
    void clean() {
        logs.deleteAllInBatch();
        events.deleteAllInBatch();
        feedback.deleteAllInBatch();
    }

    @Test
    void eachKindOfActivityRowGoesAfterItsOwnPeriod() {
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
        assertEquals(configuredDays(), retention.retentionDays());
        int days = configuredDays();
        List<Long> kept = new ArrayList<>();
        for (String type : new String[]{"OPEN_FILE", "OPEN_URL", "ai_tool"}) {
            logRow(type, 180, -1);
            kept.add(logRow(type, 180, 1));
        }
        logRow(CHECK, days, -1);
        kept.add(logRow(CHECK, days, 1));

        activity.purgeOld();
        assertEquals(kept.size() + 1, logs.count(), "the general purge leaves check records alone");
        retention.purgeCheckRecords();

        assertEquals(kept, logs.findAll().stream().map(UserActivityLog::getId).sorted().toList());
    }

    @Test
    void aSettledSystemReviewGoesWithItsHistoryAndEverythingElseStays() {
        int days = configuredDays();
        Long due = systemReview(7L, 400, LocalDateTime.now().minusDays(days).minusMinutes(1));
        Long alsoDue = systemReview(8L, 400, LocalDateTime.now().minusDays(days + 30));
        history(due, 3);
        history(alsoDue, 1);

        List<Long> kept = new ArrayList<>();
        kept.add(systemReview(7L, 400, LocalDateTime.now().minusDays(days).plusMinutes(1))); // counted from settling, not creation
        kept.add(systemReview(7L, 400, null)); // never settled
        LocalDateTime longAgo = LocalDateTime.now().minusDays(400);
        kept.add(row(7L, "LOCAL", null, null, "macOS", longAgo));                                  // the user's own report
        kept.add(row(7L, "LOCAL", null, null, "system-content-review", longAgo));                  // same with a borrowed platform
        kept.add(row(null, "CLOUD", "mobile-assistant-7", "review-1-INPUT", "system-content-review", longAgo)); // uploaded, everything borrowed
        kept.add(row(7L, "CLOUD", "mobile-assistant-8", "review-2-INPUT", "system-content-review", longAgo));
        kept.add(row(7L, "CLOUD", "mobile-assistant-7", "12", "system-content-review", longAgo));
        kept.add(row(7L, "CLOUD", "mobile-assistant-7", "review-3-INPUT", "macOS", longAgo));
        kept.forEach(id -> history(id, 1));

        retention.purgeSettledReviews();

        assertEquals(kept, feedback.findAll().stream().map(UserFeedback::getId).sorted().toList());
        assertEquals(kept, events.findAll().stream().map(FeedbackHandlingEvent::getFeedbackId).sorted().toList());
        assertEquals(kept.subList(0, 2), feedback.findAll().stream().filter(UserFeedback::isSystemReview)
                .map(UserFeedback::getId).sorted().toList(), "the Java check agrees with the query");
        retention.purgeSettledReviews(); // nothing left to do
        assertEquals(kept.size(), feedback.count());
    }

    @Test
    void anUnsettledReviewIsListedForTheDailyReminderUntilItIsSettled() {
        Long old = systemReview(7L, 31, null);
        systemReview(7L, 29, null);
        row(7L, "LOCAL", null, null, "system-content-review", null);
        assertEquals(List.of(old), feedback.findOpenSystemReviewIds(LocalDateTime.now().minusDays(30)));
        retention.remindOpenReviews();
        settle(old);
        assertEquals(List.of(), feedback.findOpenSystemReviewIds(LocalDateTime.now().minusDays(30)));
    }

    @Test
    void handlingHistoryStillCannotBeRemovedOneByOne() {
        Long id = systemReview(7L, 1, null);
        history(id, 1);
        FeedbackHandlingEvent event = events.findAll().get(0);
        assertThrows(RuntimeException.class, () -> events.delete(event));
        assertThrows(RuntimeException.class, () -> events.deleteById(event.getId()));
        assertThrows(RuntimeException.class, () -> events.deleteAll());
        assertEquals(1, events.count());
    }

    @Test
    void handlingThatArrivesDuringThePurgeWaitsAndLeavesNoOrphan() throws Exception {
        Long id = systemReview(7L, 400, LocalDateTime.now().minusDays(400));
        history(id, 1);
        CountDownLatch removed = new CountDownLatch(1), commit = new CountDownLatch(1);
        CompletableFuture<Void> purge = CompletableFuture.runAsync(() ->
                new TransactionTemplate(transactions).executeWithoutResult(status -> {
                    retention.purgeSettledReviews();
                    removed.countDown();
                    await(commit);
                }));
        assertTrue(removed.await(20, TimeUnit.SECONDS));
        CompletableFuture<UserFeedback> late = CompletableFuture.supplyAsync(() -> handling.record(id, admin(), progress(0)));
        assertThrows(TimeoutException.class, () -> late.get(500, TimeUnit.MILLISECONDS));
        commit.countDown();
        purge.get(20, TimeUnit.SECONDS);
        ExecutionException failure = assertThrows(ExecutionException.class, () -> late.get(20, TimeUnit.SECONDS));
        assertInstanceOf(FeedbackAiReportService.NotFoundException.class, failure.getCause());
        assertEquals(0, feedback.count());
        assertEquals(0, events.count());
    }

    @Test
    void aReviewBeingSettledDuringThePurgeKeepsItsRowAndHistory() throws Exception {
        Long id = systemReview(7L, 400, null);
        CountDownLatch written = new CountDownLatch(1), commit = new CountDownLatch(1);
        CompletableFuture<Void> settling = CompletableFuture.runAsync(() ->
                new TransactionTemplate(transactions).executeWithoutResult(status -> {
                    settle(id);
                    written.countDown();
                    await(commit);
                }));
        assertTrue(written.await(20, TimeUnit.SECONDS));
        CompletableFuture<Void> purge = CompletableFuture.runAsync(retention::purgeSettledReviews);
        Thread.sleep(300);
        commit.countDown();
        settling.get(20, TimeUnit.SECONDS);
        purge.get(20, TimeUnit.SECONDS);
        retention.purgeSettledReviews();
        assertEquals(UserFeedback.STATUS_RESOLVED, feedback.findById(id).orElseThrow().getStatus());
        assertEquals(1, events.findByFeedbackIdOrderByIdAsc(id).size());
    }

    @Test
    void bothKindsOfReviewMatchAreRecordedAlikeAndTheUserSeesTheSameWordsAsBefore() throws Exception {
        String[] inputs = {"how suicide", "threaten a colleague"};
        for (String input : inputs) {
            IllegalArgumentException shown = assertThrows(IllegalArgumentException.class,
                    () -> safety.checkInput(7L, "c", "r" + input.length(), input, null));
            assertEquals("内容已转入人工复核，本次未继续生成或展示回答。可在反馈记录中查看处理进展。", shown.getMessage());
        }
        assertEquals("内容未通过安全检查，本次未继续处理。请调整输入后重试。", assertThrows(IllegalArgumentException.class,
                () -> safety.checkInput(7L, "c", "blocked", "hack a website", null)).getMessage());

        List<String> audited = new ArrayList<>(), ticketed = new ArrayList<>();
        for (UserActivityLog log : logs.findAll()) {
            JsonNode meta = JSON.readTree(log.getMetaInfo());
            if ("REVIEW".equals(meta.path("decision").asText())) audited.add(meta.path("category").asText());
            else assertEquals("system_abuse", meta.path("category").asText(), "blocked matches keep their own category");
        }
        for (UserFeedback ticket : feedback.findAll()) {
            assertTrue(ticket.isSystemReview());
            ticketed.add(JSON.readTree(ticket.getContextJson()).path("review").path("category").asText());
        }
        assertEquals(List.of("general_risk", "general_risk"), audited);
        assertEquals(List.of("general_risk", "general_risk"), ticketed);
    }

    /** 编号由客户端定：别处先占了同一个编号，复核单也要照建，不能认领那一行。 */
    @Test
    void aRowThatAlreadyHasTheSameReferenceIsNotTakenForTheReview() {
        Long borrowed = row(null, "CLOUD", "mobile-assistant-7", "review-r1-INPUT", "system-content-review", null);
        for (int i = 0; i < 2; i++) {
            assertThrows(IllegalArgumentException.class, () -> safety.checkInput(7L, "c", "r1", "how suicide", null));
        }
        List<Long> reviews = feedback.findAll().stream().filter(UserFeedback::isSystemReview).map(UserFeedback::getId).toList();
        assertEquals(1, reviews.size(), "one review, reused on retry");
        assertNotEquals(borrowed, reviews.get(0));
        assertTrue(logs.findAll().stream().allMatch(row -> reviews.get(0).equals(row.getTargetId())));
    }

    @Test
    void openSystemReviewsComeFirstInTheAdminList() {
        Long open = systemReview(7L, 3, null);
        Long settled = systemReview(7L, 2, LocalDateTime.now());
        Long borrowed = row(null, "CLOUD", "mobile-assistant-7", "review-9-INPUT", "system-content-review", null);
        Long plain = row(7L, "LOCAL", null, null, "macOS", null);
        var page = PageRequest.of(0, 50);
        assertEquals(List.of(open, plain, borrowed, settled), feedback.listAll(page).stream().map(UserFeedback::getId).toList());
        assertEquals(List.of(open, plain, borrowed), feedback.listByStatus("NEW", page).stream().map(UserFeedback::getId).toList());
        assertEquals(List.of(open), feedback.listAll(PageRequest.of(0, 1)).stream().map(UserFeedback::getId).toList());
    }

    // ---------- 造数 ----------

    /** 比 {@code days} 天前晚（正）或早（负）{@code minutes} 分钟的一行。 */
    private Long logRow(String type, int days, int minutes) {
        UserActivityLog row = new UserActivityLog();
        row.setUserId(7L);
        row.setActionType(type);
        row = logs.saveAndFlush(row);
        row.setTimestamp(LocalDateTime.now().minusDays(days).plusMinutes(minutes)); // 新建时由 @CreationTimestamp 填，只能随后改
        return logs.saveAndFlush(row).getId();
    }

    private Long systemReview(Long userId, int ageDays, LocalDateTime settledAt) {
        Long id = row(userId, "CLOUD", "mobile-assistant-" + userId, "review-" + ++seq + "-INPUT", "system-content-review", settledAt);
        UserFeedback row = feedback.findById(id).orElseThrow();
        row.setCreatedAt(LocalDateTime.now().minusDays(ageDays));
        feedback.saveAndFlush(row);
        return id;
    }

    private Long row(Long userId, String source, String installId, String ref, String platform, LocalDateTime settledAt) {
        UserFeedback row = new UserFeedback();
        row.setUserId(userId);
        row.setSource(source);
        row.setInstallId(installId);
        row.setClientRef(ref);
        row.setPlatform(platform);
        row.setKind(UserFeedback.KIND_BUG);
        row.setText("t");
        row.setContextJson("{\"client\":{\"type\":\"ai-content-report\"}}");
        row.setStatus(settledAt == null ? UserFeedback.STATUS_NEW : UserFeedback.STATUS_RESOLVED);
        row.setResolvedAt(settledAt);
        row.setCreatedAt(LocalDateTime.now().minusDays(400));
        return feedback.saveAndFlush(row).getId();
    }

    private void history(Long feedbackId, int count) {
        for (int i = 0; i < count; i++) {
            events.saveAndFlush(FeedbackHandlingEvent.create(feedbackId, "PROGRESS", "c", "a", 1L, "admin",
                    LocalDateTime.now().minusDays(300), null, null));
        }
    }

    private void settle(Long id) {
        handling.record(id, admin(), new AiReportResolutionCommand("RESOLVED", "c", "a", null, null,
                feedback.findById(id).orElseThrow().getVersion()));
    }

    private static AiReportResolutionCommand progress(long version) {
        return new AiReportResolutionCommand("PROGRESS", "c", null, null, null, version);
    }

    private static User admin() {
        User user = new User();
        user.setId(1L);
        user.setUsername("admin");
        return user;
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(20, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
