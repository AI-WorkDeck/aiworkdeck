// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.FeedbackHandlingEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface FeedbackHandlingEventRepository extends JpaRepository<FeedbackHandlingEvent, Long> {

    List<FeedbackHandlingEvent> findByFeedbackIdOrderByIdAsc(Long feedbackId);

    /**
     * 只给 {@code SafetyRecordRetention} 用：到期的系统复核单连同处置历史一起删。处置历史对业务代码仍是
     * 只追加（实体回调拒绝改和删）；这里是批量语句，不经过实体回调，别的地方不要调用。
     */
    @Modifying
    @Query("delete from FeedbackHandlingEvent e where e.feedbackId in :feedbackIds")
    int deleteForExpiredReviews(@Param("feedbackIds") List<Long> feedbackIds);
}
