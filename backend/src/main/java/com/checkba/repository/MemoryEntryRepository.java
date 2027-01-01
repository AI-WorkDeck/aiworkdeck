// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.MemoryEntry;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 记忆条目仓库
 */
@Repository
public interface MemoryEntryRepository extends JpaRepository<MemoryEntry, Long> {

    /**
     * 根据项目ID查找记忆
     */
    @Query("SELECT m FROM MemoryEntry m WHERE m.projectId = :projectId " +
           "AND (m.scope IS NULL OR m.scope IN ('project', 'file')) ORDER BY m.createdAt DESC")
    List<MemoryEntry> findByProjectIdOrderByCreatedAtDesc(@Param("projectId") Long projectId);

    /**
     * 根据项目ID和类型查找记忆
     */
    @Query("SELECT m FROM MemoryEntry m WHERE m.projectId = :projectId AND m.memoryType = :memoryType " +
           "AND (m.scope IS NULL OR m.scope IN ('project', 'file')) ORDER BY m.importanceScore DESC")
    List<MemoryEntry> findByProjectIdAndMemoryTypeOrderByImportanceScoreDesc(
            @Param("projectId") Long projectId, @Param("memoryType") String memoryType);

    /**
     * 根据项目ID查找受保护的记忆
     */
    @Query("SELECT m FROM MemoryEntry m WHERE m.projectId = :projectId AND m.isProtected = true " +
           "AND (m.scope IS NULL OR m.scope IN ('project', 'file'))")
    List<MemoryEntry> findByProjectIdAndIsProtectedTrue(@Param("projectId") Long projectId);

    /**
     * 根据对话ID查找记忆
     */
    @Query("SELECT m FROM MemoryEntry m WHERE m.projectId = :projectId AND m.conversationId = :conversationId " +
           "AND m.scope = 'conversation' ORDER BY m.createdAt DESC")
    List<MemoryEntry> findByProjectIdAndConversationIdOrderByCreatedAtDesc(
            @Param("projectId") Long projectId, @Param("conversationId") String conversationId);

    /**
     * 根据关键词模糊搜索记忆
     */
    @Query("SELECT m FROM MemoryEntry m WHERE m.projectId = :projectId " +
           "AND (m.scope IS NULL OR m.scope IN ('project', 'file')) " +
           "AND (LOWER(m.memoryKey) LIKE LOWER(CONCAT('%', :keyword, '%')) " +
           "OR LOWER(m.memoryValue) LIKE LOWER(CONCAT('%', :keyword, '%'))) " +
           "ORDER BY m.importanceScore DESC")
    List<MemoryEntry> searchByKeyword(@Param("projectId") Long projectId, 
                                       @Param("keyword") String keyword,
                                       Pageable pageable);

    /**
     * 根据项目ID和类型搜索记忆
     */
    @Query("SELECT m FROM MemoryEntry m WHERE m.projectId = :projectId " +
           "AND (m.scope IS NULL OR m.scope IN ('project', 'file')) " +
           "AND (:memoryType IS NULL OR m.memoryType = :memoryType) " +
           "AND (LOWER(m.memoryKey) LIKE LOWER(CONCAT('%', :keyword, '%')) " +
           "OR LOWER(m.memoryValue) LIKE LOWER(CONCAT('%', :keyword, '%'))) " +
           "ORDER BY m.importanceScore DESC")
    List<MemoryEntry> searchByKeywordAndType(@Param("projectId") Long projectId,
                                              @Param("keyword") String keyword,
                                              @Param("memoryType") String memoryType,
                                              Pageable pageable);

    /**
     * 获取项目最重要的记忆
     */
    @Query("SELECT m FROM MemoryEntry m WHERE m.projectId = :projectId " +
           "AND (m.scope IS NULL OR m.scope IN ('project', 'file')) " +
           "ORDER BY m.importanceScore DESC, m.createdAt DESC")
    List<MemoryEntry> findTopImportantMemories(@Param("projectId") Long projectId, Pageable pageable);

    /**
     * 删除过期的记忆
     */
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Modifying
    @Query("DELETE FROM MemoryEntry m WHERE m.expiresAt IS NOT NULL AND m.expiresAt < :now AND m.isProtected = false")
    void deleteExpiredMemories(@Param("now") LocalDateTime now);

    /**
     * 批量更新检索命中时间与命中次数（时间衰减 + 复述效应依据；
     * JPQL 批量更新绕过 @PreUpdate，不影响 updatedAt）
     */
    @org.springframework.transaction.annotation.Transactional
    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE MemoryEntry m SET m.lastAccessedAt = :now, m.accessCount = COALESCE(m.accessCount, 0) + 1 WHERE m.id IN :ids")
    void touchLastAccessedAt(@Param("ids") List<Long> ids, @Param("now") LocalDateTime now);

    /**
     * 根据项目ID和用户ID查找记忆
     */
    @Query("SELECT m FROM MemoryEntry m WHERE m.projectId = :projectId AND m.userId = :userId " +
           "AND (m.scope IS NULL OR m.scope IN ('project', 'file')) ORDER BY m.createdAt DESC")
    List<MemoryEntry> findByProjectIdAndUserIdOrderByCreatedAtDesc(
            @Param("projectId") Long projectId, @Param("userId") Long userId);

    /**
     * 按作用域查找用户级记忆（跨项目，如用户偏好）
     */
    @Query("SELECT m FROM MemoryEntry m WHERE m.userId = :userId AND m.scope = :scope " +
           "ORDER BY m.importanceScore DESC, m.updatedAt DESC")
    List<MemoryEntry> findByUserIdAndScope(@Param("userId") Long userId,
                                            @Param("scope") String scope,
                                            Pageable pageable);

    /**
     * 这个用户的全部个人记忆（不分页），找同一标题的个人记忆用；次序与 {@link #findByUserIdAndScope} 相同，
     * 再按 id 兜底，同分同毫秒时每次认的都是同一条（dev-board#2669）。
     */
    @Query("SELECT m FROM MemoryEntry m WHERE m.userId = :userId AND m.scope = 'user' " +
           "ORDER BY m.importanceScore DESC, m.updatedAt DESC, m.id DESC")
    List<MemoryEntry> findAllPersonalByUserId(@Param("userId") Long userId);

    /**
     * 按作用域查找通用知识记忆（跨用户跨项目）
     */
    @Query("SELECT m FROM MemoryEntry m WHERE m.scope = :scope " +
           "AND (LOWER(m.memoryKey) LIKE LOWER(CONCAT('%', :keyword, '%')) " +
           "OR LOWER(m.memoryValue) LIKE LOWER(CONCAT('%', :keyword, '%'))) " +
           "ORDER BY m.importanceScore DESC")
    List<MemoryEntry> searchByScopeAndKeyword(@Param("scope") String scope,
                                               @Param("keyword") String keyword,
                                               Pageable pageable);

    /**
     * 按来源文件查找文件级记忆
     */
    @Query("SELECT m FROM MemoryEntry m WHERE m.projectId = :projectId " +
           "AND m.sourceFileId = :sourceFileId AND m.scope = 'file' " +
           "ORDER BY m.importanceScore DESC")
    List<MemoryEntry> findByProjectIdAndSourceFileIdOrderByImportanceScoreDesc(
            @Param("projectId") Long projectId, @Param("sourceFileId") Long sourceFileId);

    /**
     * 按项目与一组 memoryKey 查找记忆（证据账本的"已被更新"信号检测用）
     */
    @Query("SELECT m FROM MemoryEntry m WHERE m.projectId = :projectId AND m.memoryKey IN :memoryKeys " +
           "AND (m.scope IS NULL OR m.scope IN ('project', 'file'))")
    List<MemoryEntry> findByProjectIdAndMemoryKeyIn(@Param("projectId") Long projectId,
                                                     @Param("memoryKeys") java.util.Collection<String> memoryKeys);

    /** 项目级（不含文件、对话）的记忆，按名称找：核心信息卡逐行对来源用（dev-board#2816）。 */
    @Query("SELECT m FROM MemoryEntry m WHERE m.projectId = :projectId AND TRIM(m.memoryKey) IN :keys " +
           "AND (m.scope IS NULL OR m.scope = 'project')")
    List<MemoryEntry> findProjectLevelByKeys(@Param("projectId") Long projectId, @Param("keys") java.util.Collection<String> keys);

    /**
     * 一份项目记忆文件背后那条记忆现在的名称与内容。只取值，不把实体装进会话：
     * 装进来以后再加锁读到的仍是旧的那份，两处同时保存时后一处会盖掉前一处。
     */
    @Query("SELECT m.projectId, m.memoryKey, m.memoryValue FROM MemoryEntry m, MemoryDocument d " +
           "WHERE d.spaceId = :spaceId AND d.path = :path AND d.deleted = false AND m.uid = d.sourceMemoryUid " +
           "AND m.projectId IS NOT NULL AND (m.scope IS NULL OR m.scope = 'project')")
    List<Object[]> findCardSource(@Param("spaceId") String spaceId, @Param("path") String path);

    @Query("SELECT m FROM MemoryEntry m WHERE m.projectId = :projectId AND m.memoryType = 'reference' " +
           "AND (m.scope IS NULL OR m.scope = 'project')")
    List<MemoryEntry> findProjectLevelReferences(@Param("projectId") Long projectId);

    /** Markdown 文档派生索引与 Git 同步按跨机器稳定 uid 对接。 */
    java.util.Optional<MemoryEntry> findFirstByUid(String uid);

    /** 只属于某一次对话的记忆：项目里的其他人与其他对话都不该看到（dev-board#2668）。 */
    @Query("SELECT m.uid FROM MemoryEntry m WHERE m.projectId = :projectId AND m.scope = 'conversation' AND m.uid IS NOT NULL")
    java.util.Set<String> findConversationOnlyUids(@Param("projectId") Long projectId);

    /** Notes of one conversation that {@link #deleteExpiredMemories} is about to remove; their pages go first. */
    @Query("SELECT m.uid FROM MemoryEntry m WHERE m.scope = 'conversation' AND m.uid IS NOT NULL " +
           "AND m.expiresAt IS NOT NULL AND m.expiresAt < :now AND m.isProtected = false")
    java.util.Set<String> findExpiredConversationUids(@Param("now") LocalDateTime now);

    /**
     * Removes the note only if it is still an expired, unprotected note of one conversation; the row may have been
     * protected, renewed or moved to another scope since it was selected. Returns the number of rows removed.
     */
    @org.springframework.data.jpa.repository.Modifying
    @Query("DELETE FROM MemoryEntry m WHERE m.uid = :uid AND m.scope = 'conversation' " +
           "AND m.expiresAt IS NOT NULL AND m.expiresAt < :now AND m.isProtected = false")
    int deleteIfStillExpiredConversation(@Param("uid") String uid, @Param("now") LocalDateTime now);

    /** Every note of a project that takes up storage, the notes of one conversation included (cloud storage quota). */
    @Query("SELECT m FROM MemoryEntry m WHERE m.projectId = :projectId " +
           "AND (m.scope IS NULL OR m.scope IN ('project', 'file', 'conversation'))")
    List<MemoryEntry> findAccountedByProjectId(@Param("projectId") Long projectId);

    /**
     * Git 记忆同步：项目领域的全部行（按传入的作用域，项目领域是 project/file；conversation 不进仓库）
     */
    List<MemoryEntry> findByProjectIdAndScopeIn(Long projectId, java.util.Collection<String> scopes);

    /**
     * Git 记忆同步：用户领域的全部行（user/global 作用域）
     */
    List<MemoryEntry> findByUserIdAndScopeIn(Long userId, java.util.Collection<String> scopes);

    /**
     * 统计项目的记忆数量
     */
    @Query("SELECT COUNT(m) FROM MemoryEntry m WHERE m.projectId = :projectId " +
           "AND (m.scope IS NULL OR m.scope IN ('project', 'file'))")
    long countByProjectId(@Param("projectId") Long projectId);

    /**
     * 统计项目各类型记忆数量
     */
    @Query("SELECT m.memoryType, COUNT(m) FROM MemoryEntry m WHERE m.projectId = :projectId " +
           "AND (m.scope IS NULL OR m.scope IN ('project', 'file')) GROUP BY m.memoryType")
    List<Object[]> countByProjectIdGroupByType(@Param("projectId") Long projectId);
}
