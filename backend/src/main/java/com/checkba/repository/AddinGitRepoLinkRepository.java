// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.AddinGitRepoLink;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 插件关联的 git 仓库（dev-board#720）。
 *
 * <p>查询全部带 userId：关联行里有那个人的访问令牌，按 id 单独查是一条越权读的口子。
 */
public interface AddinGitRepoLinkRepository extends JpaRepository<AddinGitRepoLink, Long> {

    List<AddinGitRepoLink> findByUserIdAndCloudProjectId(Long userId, Long cloudProjectId);

    Optional<AddinGitRepoLink> findByIdAndUserId(Long id, Long userId);

    Optional<AddinGitRepoLink> findByUserIdAndCloudProjectIdAndProviderAndOwnerAndRepo(
            Long userId, Long cloudProjectId, String provider, String owner, String repo);

    /** 只记最近一次读取的结果。不用 save：读取期间这一行可能已随项目或账户删掉，save 会把它连同令牌写回来。 */
    @Transactional
    @Modifying
    @Query("update AddinGitRepoLink l set l.lastOkAt = :okAt, l.lastError = :error where l.id = :id")
    int recordResult(@Param("id") Long id, @Param("okAt") LocalDateTime okAt, @Param("error") String error);

    /** 注销账户：这个人在所有项目里的关联连同令牌一起删。 */
    long deleteByUserId(Long userId);

    @Transactional
    long deleteByCloudProjectId(Long cloudProjectId);
}
