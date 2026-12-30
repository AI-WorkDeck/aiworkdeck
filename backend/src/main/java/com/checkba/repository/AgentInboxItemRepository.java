// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.AgentInboxItem;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface AgentInboxItemRepository extends JpaRepository<AgentInboxItem, String> {
    @Query("select i.conversationId from AgentInboxItem i where i.id = :id")
    Optional<String> findConversationIdById(@Param("id") String id);
    List<AgentInboxItem> findByConversationIdOrderByPositionAscCreatedAtAsc(String conversationId);
    List<AgentInboxItem> findByConversationIdAndStateOrderByPositionAscCreatedAtAsc(
            String conversationId, String state);
    Optional<AgentInboxItem> findByConversationIdAndUserIdAndClientRequestId(
            String conversationId, Long userId, String clientRequestId);
    /** 手机发来的一条（dev-board#2588）：新对话重发时还没有会话 ID，只能按请求编号找回第一次那条。 */
    Optional<AgentInboxItem> findFirstByUserIdAndProjectIdAndClientRequestId(Long userId, Long projectId, String clientRequestId);
    /** 本人发过的对话消息，新的在前；不含交办运行。 */
    @Query("select i from AgentInboxItem i where i.userId = :userId and (i.clientRequestId is null "
            + "or i.clientRequestId not like 'assignment-run-%') order by i.createdAt desc")
    List<AgentInboxItem> findRecentChatInput(@Param("userId") Long userId, org.springframework.data.domain.Pageable pageable);
    List<AgentInboxItem> findByRunIdAndState(String runId, String state);
    /** 远程一轮的检查点用另一个键（dev-board#1918，见 AgentInboxService 的 REMOTE_CHECKPOINT）。 */
    @Query("select i from AgentInboxItem i where i.userId = :userId and (i.requestJson like '%_restartCheckpoint%' "
            + "or i.requestJson like '%_remoteCheckpoint%')")
    List<AgentInboxItem> findRestartCheckpoints(@Param("userId") Long userId);
    @Query("select i from AgentInboxItem i where i.requestJson like '%_remoteCheckpoint%'")
    List<AgentInboxItem> findRemoteCheckpoints();
    List<AgentInboxItem> findByState(String state);
    void deleteByConversationId(String conversationId);

    @Query("select i.id from AgentInboxItem i where i.id > :cursor order by i.id")
    List<String> findIdsAfter(@Param("cursor") String cursor, org.springframework.data.domain.Pageable pageable);
}
