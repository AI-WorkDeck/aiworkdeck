// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.entity.UserFeedback;
import com.checkba.repository.FeedbackHandlingEventRepository;
import com.checkba.repository.UserActivityLogRepository;
import com.checkba.repository.UserFeedbackRepository;
import com.checkba.service.mobile.MobileAssistantContentSafetyService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 个人助理内容安全检查产生的两类记录按同一个期限保存，到期删除：
 * <ul>
 *   <li>检查记录（{@code user_activity_log} 的 {@code mobile_assistant_content} 行）：自写入日起算；</li>
 *   <li>系统发起的复核单及其处置历史：自结案起算，没结案的不删，满 {@link #REMIND_AFTER_DAYS} 天起每天提醒。
 *       起算点只写在 {@link UserFeedbackRepository#REVIEW_EXPIRED}。</li>
 * </ul>
 * 期限由各服务器配置（{@code safety-records.retention-days}），不从当前站点推断：服务器上取不到可靠的站点。
 * 用户自己提交的反馈与举报不在此列，永不删除。
 */
@Slf4j
@Service
public class SafetyRecordRetention {

    static final int MIN_RETENTION_DAYS = 180;
    public static final int REMIND_AFTER_DAYS = 30;

    private final UserActivityLogRepository activityLogs;
    private final UserFeedbackRepository feedback;
    private final FeedbackHandlingEventRepository events;
    private final int retentionDays;

    public SafetyRecordRetention(UserActivityLogRepository activityLogs, UserFeedbackRepository feedback,
                                 FeedbackHandlingEventRepository events,
                                 @Value("${safety-records.retention-days:184}") int retentionDays) {
        this.activityLogs = activityLogs;
        this.feedback = feedback;
        this.events = events;
        this.retentionDays = Math.max(MIN_RETENTION_DAYS, retentionDays);
        log.info("内容安全检查记录与系统复核单保存 {} 天", this.retentionDays);
    }

    public int retentionDays() {
        return retentionDays;
    }

    @Scheduled(fixedDelay = 24 * 60 * 60 * 1000, initialDelay = 16 * 60 * 1000)
    public void purgeCheckRecords() {
        int removed = activityLogs.deleteExpired(cutoff(), MobileAssistantContentSafetyService.ACTION_TYPE);
        if (removed > 0) log.info("清理到期内容安全检查记录 {} 条", removed);
    }

    /** 先锁住到期的单子，再删处置历史，最后删单子，同一事务。 */
    @Scheduled(fixedDelay = 24 * 60 * 60 * 1000, initialDelay = 17 * 60 * 1000)
    @Transactional
    public void purgeSettledReviews() {
        List<Long> ids = feedback.lockExpiredSystemReviews(cutoff()).stream().map(UserFeedback::getId).toList();
        if (ids.isEmpty()) return;
        int history = events.deleteForExpiredReviews(ids);
        int reviews = feedback.deleteByIds(ids);
        log.info("清理到期系统复核单 {} 件、处置记录 {} 条", reviews, history);
    }

    /** 每天一次，直到结案。固定时刻而不是固定间隔：重启不会多提醒。 */
    @Scheduled(cron = "0 0 9 * * *")
    public void remindOpenReviews() {
        List<Long> ids = feedback.findOpenSystemReviewIds(LocalDateTime.now().minusDays(REMIND_AFTER_DAYS));
        if (!ids.isEmpty()) {
            log.warn("有 {} 件系统发起的内容安全复核超过 {} 天没有结案，请到反馈控制台处理：{}", ids.size(), REMIND_AFTER_DAYS, ids);
        }
    }

    private LocalDateTime cutoff() {
        return LocalDateTime.now().minusDays(retentionDays);
    }
}
