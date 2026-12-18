// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.AssistantAssignmentSeenFile;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AssistantAssignmentSeenFileRepository extends JpaRepository<AssistantAssignmentSeenFile, Long> {
    boolean existsByAssignmentIdAndFileUid(Long assignmentId, String fileUid);

    boolean existsByAssignmentIdAndSha256(Long assignmentId, String sha256);

    /** 撤掉排队的运行之后，把它们占着的文件放回「没见过」：只删挂在已不存在的运行上的行。 */
    @org.springframework.data.jpa.repository.Modifying(clearAutomatically = true, flushAutomatically = true)
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Query("delete from AssistantAssignmentSeenFile s where s.assignmentId = :id "
            + "and s.runId is not null and s.runId not in (select r.id from AssistantAssignmentRun r)")
    int deleteOrphaned(@org.springframework.data.repository.query.Param("id") Long assignmentId);

    /** 一次运行没开始就失败了（上限 / 余额 / 登录 / 权限）：它的文件放回「没见过」，恢复后照样读一次。 */
    @org.springframework.data.jpa.repository.Modifying(clearAutomatically = true, flushAutomatically = true)
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Query("delete from AssistantAssignmentSeenFile s where s.runId = :runId")
    int deleteByRunId(@org.springframework.data.repository.query.Param("runId") Long runId);
}
