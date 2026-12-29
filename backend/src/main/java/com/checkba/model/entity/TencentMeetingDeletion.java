// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.model.entity;

import jakarta.persistence.*;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 随案卷删掉的腾讯会议（dev-board#3032）：同步时认得它，不再自动导回来；本人点「重新导入」时去掉这一行。
 * 只记编号和时间，不存主题、发言人或正文，也不记是哪个案卷。
 */
@Data
@Entity
@Table(name = "tencent_meeting_deletion", uniqueConstraints =
        @UniqueConstraint(name = "uk_tmeet_deletion_user_file", columnNames = {"user_id", "record_file_id"}))
public class TencentMeetingDeletion {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "record_file_id", nullable = false, length = 128)
    private String recordFileId;

    @Column(name = "deleted_at", nullable = false)
    private LocalDateTime deletedAt;
}
