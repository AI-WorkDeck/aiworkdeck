// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.ProjectProfileField;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * 项目档案字段仓储。
 *
 * 服务层按固定五键顺序在内存里组装响应，不靠 SQL 排序。
 * 「删项目连带清档案」的 deleteByProjectId 属 Plan 3，本期不预加。
 */
public interface ProjectProfileFieldRepository extends JpaRepository<ProjectProfileField, Long> {

    List<ProjectProfileField> findByProjectId(Long projectId);

    Optional<ProjectProfileField> findByProjectIdAndFieldKey(Long projectId, String fieldKey);

    @Query("SELECT f.id FROM ProjectProfileField f WHERE f.projectId = :projectId AND f.fieldKey = :fieldKey")
    Optional<Long> findIdByProjectIdAndFieldKey(@Param("projectId") Long projectId, @Param("fieldKey") String fieldKey);

    /** 按主键锁一行。不要按 (projectId, fieldKey) 直接锁：行不存在时 MySQL 会锁住间隙，两个项目互相等待成死锁。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT f FROM ProjectProfileField f WHERE f.id = :id")
    Optional<ProjectProfileField> lockById(@Param("id") Long id);

    /**
     * 一批项目的全部档案字段，给项目列表用（客户列 + 「详情」开关里那四项）。
     *
     * 概览页那条按项目逐个查的路径不动。这里换成一次 IN：每个项目最多五行，
     * 与其按键过滤再查第二次，不如一次取完在内存里分组——逐项目查会给已经
     * N+1 的列表页再加一层。
     */
    List<ProjectProfileField> findByProjectIdIn(List<Long> projectIds);
}
