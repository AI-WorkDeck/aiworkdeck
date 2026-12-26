// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.AssistantAssignment;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

public interface AssistantAssignmentRepository extends JpaRepository<AssistantAssignment, Long> {
    List<AssistantAssignment> findByProjectIdAndUserIdAndStateNotOrderByCreatedAtDesc(Long projectId, Long userId, String state);
    List<AssistantAssignment> findByStateAndTriggerType(String state, String triggerType);
    List<AssistantAssignment> findByStateAndTriggerTypeAndNextFireAtLessThanEqual(String state, String triggerType, LocalDateTime now);
    List<AssistantAssignment> findByStateAndPausedReason(String state, String pausedReason);

    /** 本人的全部交办，含已删除的（助理的本月花费要算上它们）。 */
    List<AssistantAssignment> findByUserId(Long userId);
    List<AssistantAssignment> findByAssistantIdAndUserIdAndStateNotOrderByCreatedAtDesc(Long assistantId, Long userId, String state);
    long countByAssistantIdAndStateNot(Long assistantId, String state);

    /** 还有交办没归到助理名下的用户（dev-board#2588 迁移）；口径同 {@link #adoptUnassigned}。 */
    @Query("select distinct a.userId from AssistantAssignment a where not exists "
            + "(select u.id from UserAssistant u where u.id=a.assistantId and u.userId=a.userId and u.deleted=false)")
    List<Long> findUserIdsWithoutAssistant();

    /** 最近一件交办：迁移时没存过应用语言就按它的界面语言给默认助理起名。 */
    java.util.Optional<AssistantAssignment> findFirstByUserIdOrderByIdDesc(Long userId);

    // 归属只写 assistant_id 一列（dev-board#2588）：不动 version / updatedAt，律师与引擎手里的修改都不会因此落空

    /**
     * 没有归属的交办（含已删除的）全部归到这个助理。归属指向本人已删除或不存在的助理也算没有归属：
     * 新建 / 转交与删除助理并发时会留下这种行，不收回来就不在任何助理的列表、计数、花费里。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update AssistantAssignment a set a.assistantId=:assistantId where a.userId=:userId and not exists "
            + "(select u.id from UserAssistant u where u.id=a.assistantId and u.userId=a.userId and u.deleted=false)")
    int adoptUnassigned(@Param("userId") Long userId, @Param("assistantId") Long assistantId);

    /** 这个助理名下的交办（含已删除的）都在哪些案件里。 */
    @Query("select distinct a.projectId from AssistantAssignment a where a.assistantId=:assistantId")
    List<Long> findProjectIdsOf(@Param("assistantId") Long assistantId);

    long countByAssistantIdAndProjectIdAndStateNot(Long assistantId, Long projectId, String state);

    /** 助理不再负责这个案件：它在这个案件里的交办（含已删除的）转给另一个。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update AssistantAssignment a set a.assistantId=:to where a.assistantId=:from and a.projectId=:projectId")
    int moveMatter(@Param("from") Long from, @Param("projectId") Long projectId, @Param("to") Long to);

    /** 删助理：它名下的交办（含已删除的）全部转给另一个。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update AssistantAssignment a set a.assistantId=:to where a.assistantId=:from")
    int moveAll(@Param("from") Long from, @Param("to") Long to);

    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update AssistantAssignment a set a.assistantId=:assistantId where a.id=:id and a.state<>'DELETED'")
    int assignTo(@Param("id") Long id, @Param("assistantId") Long assistantId);

    // 引擎只做带条件的定点更新（dev-board#2509 P2）：整行 save 会把律师刚删除 / 暂停的交办写回 ACTIVE

    /** 定时交办到点：只在仍是 ACTIVE、且 nextFireAt 还是读到的那个值时推进；返回 1 才入队。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update AssistantAssignment a set a.nextFireAt=:next, a.updatedAt=:now, a.version=coalesce(a.version, 0) + 1 "
            + "where a.id=:id and a.state='ACTIVE' and a.nextFireAt=:due")
    int advanceSchedule(@Param("id") Long id, @Param("due") LocalDateTime due, @Param("next") LocalDateTime next,
                        @Param("now") LocalDateTime now);

    /** 日期临近交办到点认领：清空 nextFireAt 防止再次触发，状态保持 ACTIVE 等运行收尾后再转 COMPLETED。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update AssistantAssignment a set a.nextFireAt=null, a.updatedAt=:now, a.version=coalesce(a.version, 0) + 1 "
            + "where a.id=:id and a.state='ACTIVE' and a.triggerType='DATE_APPROACHING' and a.nextFireAt=:due")
    int claimDateTrigger(@Param("id") Long id, @Param("due") LocalDateTime due, @Param("now") LocalDateTime now);

    /** 日期临近交办运行成功后转入 COMPLETED，不再重复触发。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update AssistantAssignment a set a.state='COMPLETED', a.nextFireAt=null, a.updatedAt=:now, a.version=coalesce(a.version, 0) + 1 "
            + "where a.id=:id and a.state='ACTIVE' and a.triggerType='DATE_APPROACHING' and a.nextFireAt is null")
    int completeDateTriggerIfActive(@Param("id") Long id, @Param("now") LocalDateTime now);

    /** 日期临近交办在关机期间已过目标日期（不再有意义）：直接转 COMPLETED，不入队运行。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update AssistantAssignment a set a.state='COMPLETED', a.nextFireAt=null, a.updatedAt=:now, a.version=coalesce(a.version, 0) + 1 "
            + "where a.id=:id and a.state='ACTIVE' and a.triggerType='DATE_APPROACHING' and a.nextFireAt=:due")
    int completeExpiredDateTrigger(@Param("id") Long id, @Param("due") LocalDateTime due, @Param("now") LocalDateTime now);

    /** 关联项目日程改期后同步目标日期与下次触发时间。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update AssistantAssignment a set a.targetDate=:newTargetDate, a.targetLabel=:newTargetLabel, "
            + "a.nextFireAt=:newNextFireAt, a.updatedAt=:now, a.version=coalesce(a.version, 0) + 1 "
            + "where a.id=:id and a.state='ACTIVE' and a.triggerType='DATE_APPROACHING' and a.targetDate=:oldTargetDate")
    int syncDateTriggerFromTask(@Param("id") Long id, @Param("oldTargetDate") LocalDate oldTargetDate,
                                @Param("newTargetDate") LocalDate newTargetDate, @Param("newTargetLabel") String newTargetLabel,
                                @Param("newNextFireAt") LocalDateTime newNextFireAt, @Param("now") LocalDateTime now);

    /**
     * 新文件水位前移（拍摄走查 F1 复审）：越过从旧水位起连续已了结的行，之后的扫描只取更新的行。
     * 只在仍是 ACTIVE、且水位还是读到的那个值时写；不动 updatedAt（不是律师的改动）。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update AssistantAssignment a set a.fileWatermark=:to, a.version=coalesce(a.version, 0) + 1 "
            + "where a.id=:id and a.state='ACTIVE' and a.fileWatermark=:from and :to > :from")
    int advanceFileWatermark(@Param("id") Long id, @Param("from") Long from, @Param("to") Long to);

    /** 引擎暂停（上限 / 余额 / 登录 / 权限）：只暂停仍是 ACTIVE 的。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update AssistantAssignment a set a.state='PAUSED', a.pausedReason=:reason, a.pausedAt=:now, a.updatedAt=:now, a.version=coalesce(a.version, 0) + 1 "
            + "where a.id=:id and a.state='ACTIVE'")
    int pauseIfActive(@Param("id") Long id, @Param("reason") String reason, @Param("now") LocalDateTime now);

    /**
     * 引擎一步出错（复审 15 F15-2）：连续出错次数加一，记下次再试的时间。只改仍是 ACTIVE 的；不动版本号（不是律师改的内容，
     * 不该让律师手里的修改落空）。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update AssistantAssignment a set a.failureCount=coalesce(a.failureCount, 0) + 1, a.failureRetryAt=:retry "
            + "where a.id=:id and a.state='ACTIVE'")
    int noteStepFailure(@Param("id") Long id, @Param("retry") LocalDateTime retry);

    /** 引擎这一步成功了：清掉连续出错的记录。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update AssistantAssignment a set a.failureCount=null, a.failureRetryAt=null "
            + "where a.id=:id and (a.failureCount is not null or a.failureRetryAt is not null)")
    int clearStepFailures(@Param("id") Long id);

    /** 新的月份自动恢复：只恢复仍因上限暂停的。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update AssistantAssignment a set a.state='ACTIVE', a.pausedReason=null, a.pausedAt=null, "
            + "a.nextFireAt=:next, a.updatedAt=:now, a.version=coalesce(a.version, 0) + 1 where a.id=:id and a.state='PAUSED' and a.pausedReason=:reason")
    int resumeIfPausedFor(@Param("id") Long id, @Param("reason") String reason, @Param("next") LocalDateTime next,
                          @Param("now") LocalDateTime now);

    /** 暂停中的日期临近交办在自动恢复时已过目标日期或已成功：直接转 COMPLETED，不留 nextFireAt=null 的僵尸 ACTIVE。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update AssistantAssignment a set a.state='COMPLETED', a.pausedReason=null, a.pausedAt=null, "
            + "a.nextFireAt=null, a.updatedAt=:now, a.version=coalesce(a.version, 0) + 1 "
            + "where a.id=:id and a.state='PAUSED' and a.pausedReason=:reason and a.triggerType='DATE_APPROACHING'")
    int completePausedDateTriggerIfFor(@Param("id") Long id, @Param("reason") String reason, @Param("now") LocalDateTime now);

    /** 律师删除：只改状态，不整行写回别的字段。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update AssistantAssignment a set a.state='DELETED', a.nextFireAt=null, a.updatedAt=:now, a.version=coalesce(a.version, 0) + 1 where a.id=:id")
    int markDeleted(@Param("id") Long id, @Param("now") LocalDateTime now);

    /**
     * 律师的修改（内容 / 上限 / 暂停恢复）：乐观锁，按读到时的版本号比对（复审 N3）——这期间后台或另一次修改动过它
     * （每次写都把 version 加一）就落空，调用方重读后再改。不按 updatedAt：同一毫秒的两次写、时钟回拨都会误判成没变。
     * 不用 JPA {@code @Version}：这里的写都是 JPQL 批量更新，自己加一更直接；旧行的 null 按 0（coalesce）。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update AssistantAssignment a set a.instruction=:#{#x.instruction}, a.capCents=:#{#x.capCents}, "
            + "a.state=:#{#x.state}, a.pausedReason=:#{#x.pausedReason}, a.pausedAt=:#{#x.pausedAt}, "
            + "a.nextFireAt=:#{#x.nextFireAt}, a.activatedAt=:#{#x.activatedAt}, a.modelId=:#{#x.modelId}, "
            + "a.targetDate=:#{#x.targetDate}, a.leadDays=:#{#x.leadDays}, a.targetLabel=:#{#x.targetLabel}, "
            + "a.sourceTaskId=:#{#x.sourceTaskId}, a.outputMode=:#{#x.outputMode}, "
            + "a.failureCount=:#{#x.failureCount}, a.failureRetryAt=:#{#x.failureRetryAt}, a.updatedAt=:now, a.version=coalesce(a.version, 0) + 1 "
            + "where a.id=:#{#x.id} and a.state<>'DELETED' and coalesce(a.version, 0)=:expected")
    int saveIfUnchanged(@Param("x") AssistantAssignment changed, @Param("expected") long expectedVersion,
                        @Param("now") LocalDateTime now);

    /** 有没有指定了具体模型的交办（dev-board#2817 升级改动）。 */
    @Query("select count(a) from AssistantAssignment a where a.state<>'DELETED' and a.modelId<>'' and lower(a.modelId)<>'auto'")
    long countWithNamedModel();

    /** 模型编号不在 offered 里的清空（= 用默认模型）；只改模型，不动状态与别的字段。空与 auto 不动。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update AssistantAssignment a set a.modelId=null, a.version=coalesce(a.version, 0) + 1 "
            + "where a.state<>'DELETED' and a.modelId<>'' and lower(a.modelId)<>'auto' and a.modelId not in :offered")
    int clearUnofferedModels(@Param("offered") List<String> offered);

    /** 入队前在同一事务里复核：仍是 ACTIVE 才写运行行。 */
    @Query("select a.state from AssistantAssignment a where a.id=:id")
    String stateOf(@Param("id") Long id);

    /** 恢复被拒时把暂停原因改成真正挡着的那个（复审 F3）；只改仍是 PAUSED、原因还是 from 的。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update AssistantAssignment a set a.pausedReason=:to, a.updatedAt=:now, a.version=coalesce(a.version, 0) + 1 "
            + "where a.id=:id and a.state='PAUSED' and a.pausedReason=:from")
    int changePausedReason(@Param("id") Long id, @Param("from") String from, @Param("to") String to,
                           @Param("now") LocalDateTime now);
}
