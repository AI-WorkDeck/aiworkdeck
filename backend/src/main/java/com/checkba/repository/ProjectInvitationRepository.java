// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.ProjectInvitation;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface ProjectInvitationRepository extends JpaRepository<ProjectInvitation, Long> {
    Optional<ProjectInvitation> findByAccessCode(String accessCode);

    List<ProjectInvitation> findByRelatedUserId(Long relatedUserId);
    /**
     * 返回 List 而不是 Optional：(project_id, type) 上没有、也不该有唯一约束——
     * CLIENT_NAMED 天然一个项目多行。而 inviteClient 是先查后建，两个并发的
     * 「生成访问码」会各插一行 CLIENT_GENERIC；声明成 Optional 就走 getSingleResult，
     * 之后每次查都抛 IncorrectResultSizeDataAccessException，这个项目的邀请链接功能
     * 从此永久 500，没有重试也没有自愈，只能有人手工去库里删行。
     * 调用方按 id 取最早的一行，重复时行为稳定。
     */
    List<ProjectInvitation> findByProjectIdAndType(Long projectId, String type);
    Optional<ProjectInvitation> findByProjectIdAndRelatedUserId(Long projectId, Long relatedUserId);

    /**
     * Row lock on one access code (dev-board#2967): sign-in, removal, direct revocation and re-issue of a code take
     * this lock, so client access revocation takes effect immediately and a revoked code stays revoked.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from ProjectInvitation i where i.id = :id")
    Optional<ProjectInvitation> lockById(@Param("id") Long id);

    /** Same lock over a project's codes of the given types, all in one id order. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from ProjectInvitation i where i.projectId = :projectId and i.type in :types order by i.id")
    List<ProjectInvitation> lockByProjectIdAndTypeIn(@Param("projectId") Long projectId, @Param("types") java.util.Collection<String> types);
}