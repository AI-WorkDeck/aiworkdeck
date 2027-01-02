// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.DeviceToken;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface DeviceTokenRepository extends JpaRepository<DeviceToken, Long> {
    Optional<DeviceToken> findByTokenHash(String tokenHash);
    List<DeviceToken> findByUserIdOrderByCreatedAtDesc(Long userId);

    /**
     * 仅更新未撤销行的 lastUsedAt（dev-board#3274）：不走整行实体 save()，
     * 防止 OSIV 一级缓存持有陈旧实体时把并发写入的 revoked_at 覆盖回 NULL，
     * 且返回更新行数 0 时调用方可立即识别该令牌已被并发撤销并拒认。
     */
    @Modifying
    @Transactional
    @Query("UPDATE DeviceToken t SET t.lastUsedAt = :now WHERE t.id = :id AND t.revokedAt IS NULL")
    int touchLastUsedIfActive(@Param("id") Long id, @Param("now") LocalDateTime now);

    // 空转设备令牌清理用：见 DeviceTokenService.purgeIdleTokens。lastUsedAt 从未用过时为
    // null（issue() 不写它），此时按 createdAt 兜底判定，否则永久发出一次就再也不清理。
    // 已软撤销的行（revokedAt IS NOT NULL）保留用于审计取证，不随空转清理删除。
    @Modifying
    @Query("DELETE FROM DeviceToken t WHERE t.revokedAt IS NULL AND (" +
            "(t.lastUsedAt IS NOT NULL AND t.lastUsedAt < :cutoff) OR " +
            "(t.lastUsedAt IS NULL AND t.createdAt < :cutoff))")
    int deleteIdleBefore(@Param("cutoff") LocalDateTime cutoff);

    long deleteByUserId(Long userId);
}
