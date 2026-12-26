// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.ProjectTask;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * 任务仓储（dev-board #49）。
 *
 * 排序恒为 dueDate asc, dueTime asc nulls first（全天事项排在有具体时刻的事项前面）。
 * from/to 为 null 时对应条件跳过，同一条 JPQL 既服务「查全部」又服务「区间过滤」，
 * 不必为两种调用各开一个方法。
 */
public interface ProjectTaskRepository extends JpaRepository<ProjectTask, Long> {

    /** 单项目任务列表，供 ProjectOverviewController /tasks 与 TaskSchedule.vue 用。 */
    @Query("SELECT t FROM ProjectTask t WHERE t.projectId = :projectId "
            + "AND t.dueDate >= :from AND t.dueDate <= :to "
            + "ORDER BY t.dueDate ASC, t.dueTime ASC NULLS FIRST")
    List<ProjectTask> findByProjectIdAndDueDateRange(
            @Param("projectId") Long projectId,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to);

    /** 跨项目聚合，供 CalendarController 用（当前用户可见的全部项目）。 */
    @Query("SELECT t FROM ProjectTask t WHERE t.projectId IN :projectIds "
            + "AND t.dueDate >= :from AND t.dueDate <= :to "
            + "ORDER BY t.dueDate ASC, t.dueTime ASC NULLS FIRST")
    List<ProjectTask> findByProjectIdInAndDueDateRange(
            @Param("projectIds") List<Long> projectIds,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to);

    /**
     * 单项目 + 文件过滤（dev-board#895）：旧列 file_id 命中或关联表 project_task_file 命中任一即算。
     * 单开一个方法而不是在上面那条里加「:fileId IS NULL OR …」——Long 型空参在 PostgreSQL
     * 上推不出类型，容易炸「could not determine data type of parameter」。
     */
    @Query("SELECT t FROM ProjectTask t WHERE t.projectId = :projectId "
            + "AND (t.fileId = :fileId OR t.id IN (SELECT f.taskId FROM ProjectTaskFile f WHERE f.fileId = :fileId)) "
            + "AND t.dueDate >= :from AND t.dueDate <= :to "
            + "ORDER BY t.dueDate ASC, t.dueTime ASC NULLS FIRST")
    List<ProjectTask> findByProjectIdAndFileIdAndDueDateRange(
            @Param("projectId") Long projectId,
            @Param("fileId") Long fileId,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to);

    /** 概览计数用（dev-board#895 summary）：若干项目内指定状态的事项，排序同上。 */
    @Query("SELECT t FROM ProjectTask t WHERE t.projectId IN :projectIds AND t.status = :status "
            + "ORDER BY t.dueDate ASC, t.dueTime ASC NULLS FIRST")
    List<ProjectTask> findByProjectIdInAndStatus(
            @Param("projectIds") List<Long> projectIds,
            @Param("status") String status);

    /** 这个 uid 的任务在哪里：行为 [id, projectId]，不限项目。uid 列没有索引，只在完成 / 撤销下一步时查。 */
    @Query("SELECT t.id, t.projectId FROM ProjectTask t WHERE t.uid = :uid")
    List<Object[]> findIdAndProjectIdByUid(@Param("uid") String uid);

    /** 按主键锁一行（不按 uid 锁：没有索引的条件在 MySQL 上会锁住扫过的每一行）。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM ProjectTask t WHERE t.id = :id")
    Optional<ProjectTask> lockById(@Param("id") Long id);

    /**
     * 让两个时间在库里完全相同：插入时它们各取一次当前时间，会差几微秒。此后任何一次修改都会推进 updatedAt，
     * 于是「updatedAt 等于 createdAt」就是「建出后没有再改过」。
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE ProjectTask t SET t.updatedAt = t.createdAt WHERE t.id = :id")
    int markUntouched(@Param("id") Long id);

    /** 律所客户档案「最近往来」：每个项目在 today 及以前最后一次会议/开庭日程，行为 [projectId, max(dueDate)]。 */
    @Query("SELECT t.projectId, MAX(t.dueDate) FROM ProjectTask t WHERE t.projectId IN :projectIds "
            + "AND t.type IN ('MEETING', 'HEARING') AND t.dueDate <= :today GROUP BY t.projectId")
    List<Object[]> latestMeetingDateByProjectIds(
            @Param("projectIds") java.util.Collection<Long> projectIds,
            @Param("today") LocalDate today);
}
