// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.ProjectAiMessageAttachment;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ProjectAiMessageAttachmentRepository
        extends JpaRepository<ProjectAiMessageAttachment, Long> {

    /** 历史回灌：一次把整条会话的附件取回来，绝不按消息逐条查（N+1）。 */
    List<ProjectAiMessageAttachment> findByMessageIdInOrderByIdAsc(List<Long> messageIds);

    @org.springframework.data.jpa.repository.Query("SELECT a FROM ProjectAiMessageAttachment a "
            + "WHERE a.messageId = :messageId AND a.id > :afterId ORDER BY a.id ASC")
    List<ProjectAiMessageAttachment> findPageAfter(
            @org.springframework.data.repository.query.Param("messageId") Long messageId,
            @org.springframework.data.repository.query.Param("afterId") Long afterId,
            org.springframework.data.domain.Pageable pageable);

    /** Whether any of these files was attached in the conversation up to that time (dev-board#2801). */
    @org.springframework.data.jpa.repository.Query("SELECT COUNT(a) > 0 FROM ProjectAiMessageAttachment a WHERE a.fileId IN :fileIds "
            + "AND a.messageId IN (SELECT m.id FROM ProjectAiMessage m WHERE m.conversationId = :conversationId AND m.createdAt <= :until)")
    boolean attachedUntil(@org.springframework.data.repository.query.Param("conversationId") String conversationId,
                          @org.springframework.data.repository.query.Param("fileIds") List<String> fileIds,
                          @org.springframework.data.repository.query.Param("until") java.time.LocalDateTime until);

    /** 会话被删除时一并清掉。 */
    void deleteByMessageIdIn(List<Long> messageIds);
}
