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
    // 见 UserActivityLogService.purgeOld()。定时任务外层没有事务，事务开在这里；
    // 一条语句直接删，不把到期行读进内存。
    @Transactional
    @Modifying
    @Query("delete from UserActivityLog a where a.timestamp < :cutoff")
    int deleteByTimestampBefore(@Param("cutoff") LocalDateTime cutoff);

    /** 注销账号用：删本人的行，某一类动作除外。事务由注销流程提供。 */
    @Modifying
    @Query("delete from UserActivityLog a where a.userId = :userId and a.actionType <> :keptActionType")
    int deleteByUserIdExceptActionType(@Param("userId") Long userId, @Param("keptActionType") String keptActionType);

    /** 律所客户档案「最近往来」：每个项目最后一条工作记录的时间，行为 [projectId, max(timestamp)]。 */
    @Query("select a.projectId, max(a.timestamp) from UserActivityLog a where a.projectId in :projectIds group by a.projectId")
    List<Object[]> latestTimestampByProjectIds(@Param("projectIds") java.util.Collection<Long> projectIds);

    /** 本人在某项目上的工作记录（工作记录汇总 worklog.summary 用；保留期 180 天，上限 20000 条）。 */
    List<UserActivityLog> findTop20000ByUserIdAndProjectIdOrderByTimestampAsc(Long userId, Long projectId);

    /** 项目级防篡改归档导出用：按时间升序分页读取完整活动轨迹（由导出服务脱敏）。 */
    Page<UserActivityLog> findByProjectIdOrderByTimestampAsc(Long projectId, Pageable pageable);

    /** 项目级防篡改归档导出用：统计该项目全部活动记录条数（用于标注完整性/截断边界）。 */
    long countByProjectId(Long projectId);

    /** 兼容保留：按时间升序取该项目最多 500 条活动轨迹。 */
    List<UserActivityLog> findTop500ByProjectIdOrderByTimestampAsc(Long projectId);
}
