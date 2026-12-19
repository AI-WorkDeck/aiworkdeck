// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.AssistantAssignmentSeenFile;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AssistantAssignmentSeenFileRepository extends JpaRepository<AssistantAssignmentSeenFile, Long> {
    boolean existsByAssignmentIdAndFileUid(Long assignmentId, String fileUid);

    boolean existsByAssignmentIdAndSha256(Long assignmentId, String sha256);

    /** 这批 uid 里已经见过的，连同每条挂着的运行 id（可空）：[fileUid, runId]。一次查询，走 uk_assignment_seen_file 的前缀。引擎据此判断哪些行已了结、水位可以越过。 */
    @org.springframework.data.jpa.repository.Query("select s.fileUid, s.runId from AssistantAssignmentSeenFile s "
            + "where s.assignmentId = :id and s.fileUid in :uids")
    java.util.List<Object[]> findSeenRuns(@org.springframework.data.repository.query.Param("id") Long assignmentId,
                                          @org.springframework.data.repository.query.Param("uids") java.util.Collection<String> uids);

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

    /**
     * 运行中途因上限停下（CAP_DURING_RUN）那几次留着的「见过」行（复审 17 跟进 G1）：律师恢复 / 调高上限或进入新的月份时删掉，
     * 文件读一次。律师已忽略（含已重试）的那条不放回。
     */
    @org.springframework.data.jpa.repository.Modifying(clearAutomatically = true, flushAutomatically = true)
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Query("delete from AssistantAssignmentSeenFile s where s.assignmentId = :id "
            + "and s.runId in (select r.id from AssistantAssignmentRun r where r.assignmentId = :id "
            + "and r.status = 'FAILED' and r.failureCode = 'CAP_DURING_RUN' and (r.decision is null or r.decision <> 'IGNORED'))")
    int deleteHeldByCapStop(@org.springframework.data.repository.query.Param("id") Long assignmentId);

    /** 运行中途因上限停下那几次留着的文件（uid），与 {@link #deleteHeldByCapStop} 同一口径：暂停期间算作「等着的文件」。 */
    @org.springframework.data.jpa.repository.Query("select s.fileUid from AssistantAssignmentSeenFile s where s.assignmentId = :id "
            + "and s.runId in (select r.id from AssistantAssignmentRun r where r.assignmentId = :id "
            + "and r.status = 'FAILED' and r.failureCode = 'CAP_DURING_RUN' and (r.decision is null or r.decision <> 'IGNORED'))")
    java.util.List<String> findHeldByCapStop(@org.springframework.data.repository.query.Param("id") Long assignmentId);
}
