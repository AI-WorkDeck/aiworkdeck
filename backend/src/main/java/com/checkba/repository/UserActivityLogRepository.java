// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.UserActivityLog;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

public interface UserActivityLogRepository extends JpaRepository<UserActivityLog, Long> {
    // 限制返回最近 500 条：活动日志随每次页面访问/开关文件持续增长，无界全量查询有 OOM/慢查询风险；
    // "最近动态"语义天然有界，500 条足够展示。
    List<UserActivityLog> findTop500ByUserIdOrderByTimestampDesc(Long userId);

    // 工作记录按日期范围查（[from, to)），条数由调用方的 Pageable 封顶（dev-board#1713）。
    List<UserActivityLog> findByUserIdAndTimestampGreaterThanEqualAndTimestampLessThanOrderByTimestampDesc(
            Long userId, LocalDateTime from, LocalDateTime to, Pageable pageable);

    // 保留窗口清理：该表此前没有 TTL/归档/@Scheduled 清理，行数随全量历史使用单调增长。
    // 定时任务外层没有事务，事务开在这里；一条语句直接删，不把到期行读进内存。
    /** 一般类型的到期行，见 UserActivityLogService.purgeOld()；{@code keptActionType} 另有期限，不在这里删。 */
    @Transactional
    @Modifying
    @Query("delete from UserActivityLog a where a.timestamp < :cutoff"
            + " and (a.actionType is null or a.actionType <> :keptActionType)")
    int deleteExpiredExcept(@Param("cutoff") LocalDateTime cutoff, @Param("keptActionType") String keptActionType);

    /** 单独一种类型的到期行，见 SafetyRecordRetention.purgeCheckRecords()。 */
    @Transactional
    @Modifying
    @Query("delete from UserActivityLog a where a.timestamp < :cutoff and a.actionType = :actionType")
    int deleteExpired(@Param("cutoff") LocalDateTime cutoff, @Param("actionType") String actionType);

    /** 注销账号用：删本人的行，某一类动作除外。事务由注销流程提供。 */
    @Modifying
    @Query("delete from UserActivityLog a where a.userId = :userId and a.actionType <> :keptActionType")
    int deleteByUserIdExceptActionType(@Param("userId") Long userId, @Param("keptActionType") String keptActionType);

    /** 律所客户档案「最近往来」：每个项目最后一条工作记录的时间，行为 [projectId, max(timestamp)]。 */
    @Query("select a.projectId, max(a.timestamp) from UserActivityLog a where a.projectId in :projectIds group by a.projectId")
    List<Object[]> latestTimestampByProjectIds(@Param("projectIds") java.util.Collection<Long> projectIds);

    /** 本人在某项目上的工作记录（工作记录汇总 worklog.summary 用；保留期 180 天，上限 20000 条）。 */
    List<UserActivityLog> findTop20000ByUserIdAndProjectIdOrderByTimestampAsc(Long userId, Long projectId);

    /**
     * 项目级防篡改归档导出用：按时间升序分页读取 since 起、类型不在 excludedTypes 内的活动记录（由导出服务脱敏）。
     * since 是保留期下限：每日清理有间隙，库里可能还有超期的行，不能靠清理来保证。
     * action_type 为 null 的行要保留：SQL 里 {@code null not in (...)} 不为真，不单独写 is null 会被一起滤掉。
     * 同一时刻的行再按 id 排，翻页才不会重复或漏行。
     */
    @Query("select a from UserActivityLog a where a.projectId = :projectId and a.timestamp >= :since"
            + " and (a.actionType is null or a.actionType not in :excludedTypes) order by a.timestamp asc, a.id asc")
    Page<UserActivityLog> findForArchive(@Param("projectId") Long projectId, @Param("since") LocalDateTime since,
            @Param("excludedTypes") java.util.Collection<String> excludedTypes, Pageable pageable);

    /** 项目级防篡改归档导出用：与 findForArchive 同一范围的条数（用于标注截断边界）。 */
    @Query("select count(a) from UserActivityLog a where a.projectId = :projectId and a.timestamp >= :since"
            + " and (a.actionType is null or a.actionType not in :excludedTypes)")
    long countForArchive(@Param("projectId") Long projectId, @Param("since") LocalDateTime since,
            @Param("excludedTypes") java.util.Collection<String> excludedTypes);

    /** 兼容保留：按时间升序取该项目最多 500 条活动轨迹。 */
    List<UserActivityLog> findTop500ByProjectIdOrderByTimestampAsc(Long projectId);
}
