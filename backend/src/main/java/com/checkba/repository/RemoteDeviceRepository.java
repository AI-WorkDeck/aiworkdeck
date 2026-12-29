// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.RemoteDevice;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface RemoteDeviceRepository extends JpaRepository<RemoteDevice, String> {
    List<RemoteDevice> findByAccountScopeAndDesktopIdOrderByLastUsedAtDesc(String accountScope, String desktopId);

    Optional<RemoteDevice> findByIdAndAccountScopeAndDesktopId(String id, String accountScope, String desktopId);

    /** 只更新还在的行：整行 save 会把刚撤销的设备又写回来。 */
    @Modifying
    @Transactional
    @Query("update RemoteDevice d set d.lastUsedAt = :at where d.id = :id")
    int touch(@Param("id") String id, @Param("at") LocalDateTime at);

    @Modifying
    @Transactional
    @Query("delete from RemoteDevice d where d.lastUsedAt < :before")
    int deleteUnusedSince(@Param("before") LocalDateTime before);

    @Modifying
    @Transactional
    @Query("delete from RemoteDevice d where d.id = :id and d.accountScope = :accountScope and d.desktopId = :desktopId")
    int revoke(@Param("id") String id, @Param("accountScope") String accountScope, @Param("desktopId") String desktopId);

    @Modifying
    @Transactional
    @Query("delete from RemoteDevice d where d.accountScope <> :accountScope")
    int deleteOfOtherAccounts(@Param("accountScope") String accountScope);
}
