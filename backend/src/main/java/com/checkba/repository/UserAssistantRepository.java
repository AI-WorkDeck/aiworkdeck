// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.UserAssistant;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface UserAssistantRepository extends JpaRepository<UserAssistant, Long> {
    /** 默认助理在前，其余按建立先后。 */
    List<UserAssistant> findByUserIdAndDeletedFalseOrderByIsDefaultDescIdAsc(Long userId);
    Optional<UserAssistant> findFirstByUserIdAndIsDefaultTrueAndDeletedFalseOrderByIdAsc(Long userId);

    /** Call only after locking the owner row; FOR UPDATE also bypasses H2's previous query result cache. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<UserAssistant> findTopByUserIdAndIsDefaultTrueAndDeletedFalseOrderByIdAsc(Long userId);

    Optional<UserAssistant> findByIdAndUserIdAndDeletedFalse(Long id, Long userId);
    Optional<UserAssistant> findFirstByHomeProjectIdAndDeletedFalse(Long homeProjectId);

    /** 直接问库：请求里已载入的实体可能是旧的。 */
    @Query("select a.homeProjectId from UserAssistant a where a.id=:id")
    Long homeProjectIdOf(@Param("id") Long id);

    // 改已有的行只用定点更新：整行 save 会把请求开头读到的旧值写回去，盖掉别处刚改的列

    /** 只改传了的（null = 不动）。 */
    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update UserAssistant a set a.name=coalesce(:name, a.name), a.avatar=coalesce(:avatar, a.avatar), "
            + "a.persona=coalesce(:persona, a.persona), a.updatedAt=:now where a.id=:id")
    int updateProfile(@Param("id") Long id, @Param("name") String name, @Param("avatar") String avatar,
                      @Param("persona") String persona, @Param("now") LocalDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update UserAssistant a set a.coversAll=:coversAll, a.updatedAt=:now where a.id=:id")
    int updateCoversAll(@Param("id") Long id, @Param("coversAll") boolean coversAll, @Param("now") LocalDateTime now);

    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("update UserAssistant a set a.homeProjectId=:homeProjectId where a.id=:id")
    int updateHomeProject(@Param("id") Long id, @Param("homeProjectId") Long homeProjectId);

    @Modifying(clearAutomatically = true, flushAutomatically = true) @Transactional
    @Query("delete from UserAssistant a where a.id=:id")
    void deleteRow(@Param("id") Long id);
}
