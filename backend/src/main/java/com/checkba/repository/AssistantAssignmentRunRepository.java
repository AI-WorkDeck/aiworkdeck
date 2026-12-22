// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.AssistantAssignmentRun;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface AssistantAssignmentRunRepository extends JpaRepository<AssistantAssignmentRun, Long> {
    Optional<AssistantAssignmentRun> findByAssignmentIdAndIdempotencyKey(Long assignmentId, String idempotencyKey);
    List<AssistantAssignmentRun> findByStatus(String status);
    List<AssistantAssignmentRun> findByStatusOrderByQueuedAtAsc(String status);
    long countByStatus(String status);
    long countByAssignmentIdAndStatus(Long assignmentId, String status);
    List<AssistantAssignmentRun> findByAssignmentIdAndStatus(Long assignmentId, String status);
    List<AssistantAssignmentRun> findByAssignmentIdAndQueuedAtGreaterThanEqual(Long assignmentId, LocalDateTime since);
    Optional<AssistantAssignmentRun> findFirstByAssignmentIdAndStatusInOrderByFinishedAtDesc(Long assignmentId, Collection<String> statuses);
    List<AssistantAssignmentRun> findByUserIdAndStatusInOrderByFinishedAtDesc(Long userId, Collection<String> statuses);
    List<AssistantAssignmentRun> findByUserIdAndQueuedAtGreaterThanEqual(Long userId, LocalDateTime since);

    /** 按助理与案件数回报（dev-board#2588）：[assistantId, projectId, 待决定数, 排队或在跑数]。待决定口径同手机收件箱。 */
    @Query("select a.assistantId, r.projectId, "
            + "sum(case when r.status in ('SUCCEEDED','FAILED') and (r.decision is null or r.decision='PENDING') then 1 else 0 end), "
            + "sum(case when r.status in ('QUEUED','RUNNING') then 1 else 0 end) "
            + "from AssistantAssignmentRun r, AssistantAssignment a where a.id=r.assignmentId and r.userId=:userId "
            + "group by a.assistantId, r.projectId")
    List<Object[]> countByAssistantAndProject(@Param("userId") Long userId);
    List<AssistantAssignmentRun> findByCostStateAndFinishedAtGreaterThanEqual(String costState, LocalDateTime since);

    /** 原子认领：只有 QUEUED 的行能变成 RUNNING，返回 1 才算拿到。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update AssistantAssignmentRun r set r.status='RUNNING', r.startedAt=:now where r.id=:id and r.status='QUEUED'")
    int claim(@Param("id") Long id, @Param("now") LocalDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update AssistantAssignmentRun r set r.costState=:state, r.costMicros=:micros, r.costCurrency=:currency where r.id=:id")
    int updateCost(@Param("id") Long id, @Param("state") String state, @Param("micros") Long micros,
                   @Param("currency") String currency);

    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update AssistantAssignmentRun r set r.decision=:decision where r.id=:id and r.status in ('SUCCEEDED','FAILED') and (r.decision is null or r.decision <> 'ACCEPTED')")
    int updateDecision(@Param("id") Long id, @Param("decision") String decision);

    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update AssistantAssignmentRun r set r.readAt=:now where r.id=:id and r.readAt is null")
    int markRead(@Param("id") Long id, @Param("now") LocalDateTime now);

    // 只删还没开始的（dev-board#2509 review 2）：与 claim 同一个状态条件，删除与派发并发时，
    // 已被认领成 RUNNING 的行（可能已经在花钱）绝不会被删掉

    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("delete from AssistantAssignmentRun r where r.assignmentId=:id and r.status='QUEUED'")
    int deleteQueued(@Param("id") Long assignmentId);

    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("delete from AssistantAssignmentRun r where r.assignmentId=:id and r.status='QUEUED' "
            + "and (r.idempotencyKey is null or r.idempotencyKey not like 'retry:%')")
    int deleteQueuedExceptRetries(@Param("id") Long assignmentId);

    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("delete from AssistantAssignmentRun r where r.id=:id and r.status='QUEUED'")
    int deleteIfQueued(@Param("id") Long runId);

    long countByAssignmentIdAndStatusInAndIdempotencyKeyStartingWith(Long assignmentId, java.util.Collection<String> statuses,
                                                                     String keyPrefix);

    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update AssistantAssignmentRun r set r.costAccepted=true where r.id=:id")
    int markCostAccepted(@Param("id") Long runId);

    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update AssistantAssignmentRun r set r.standInMicros=:micros, r.standInCurrency=:currency "
            + "where r.id=:id and r.standInMicros is null")
    int freezeStandIn(@Param("id") Long runId, @Param("micros") Long micros, @Param("currency") String currency);

    /** 这条会话对应的运行（一次运行一个会话）。 */
    java.util.Optional<AssistantAssignmentRun> findFirstByConversationIdOrderByIdDesc(String conversationId);

    /** Slice 2：按待审修订 ID 反查所属的交办运行（在编辑器内接受或拒绝修订时同步更新回报状态）。 */
    java.util.Optional<AssistantAssignmentRun> findFirstByPendingRevisionIdOrderByIdDesc(Long pendingRevisionId);

    boolean existsByAssignmentIdAndIdempotencyKeyAndStatus(Long assignmentId, String idempotencyKey, String status);

    /** Slice 2 SF-1：查询同一交办、同一目标日期的全部尝试记录（含 baseKey 与 :rN 恢复尝试），按 id 倒序。 */
    @Query("select r from AssistantAssignmentRun r where r.assignmentId=:assignmentId "
            + "and (r.idempotencyKey=:baseKey or r.idempotencyKey like concat(:baseKey, ':r%')) order by r.id desc")
    List<AssistantAssignmentRun> findDateTriggerAttempts(@Param("assignmentId") Long assignmentId,
                                                         @Param("baseKey") String baseKey);

    /** 查找指定产出文件对应的待处理（PENDING）成功交办运行，供编辑器顶部决定条使用（Round-5 P1 #4c）。 */
    java.util.Optional<AssistantAssignmentRun> findFirstByProjectIdAndUserIdAndOutputFileIdAndStatusAndDecisionOrderByIdDesc(
            Long projectId, Long userId, Long outputFileId, String status, String decision);
}
