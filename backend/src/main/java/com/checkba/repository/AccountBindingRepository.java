// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.AccountBinding;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface AccountBindingRepository extends JpaRepository<AccountBinding, Long> {
    Optional<AccountBinding> findByExternalAccountId(String externalAccountId);

    Optional<AccountBinding> findByUserId(Long userId);
    List<AccountBinding> findByUserIdIn(Collection<Long> userIds);

    long deleteByUserId(Long userId);

    List<AccountBinding> findByIdGreaterThan(Long id);

    /** 官网账户已注销。只取一个值，每次都真的查库；要先锁住 app_users 那一行再问，注销也是先锁它。 */
    @org.springframework.data.jpa.repository.Query("select count(b) > 0 from AccountBinding b where b.userId = :userId and b.closedAt is not null")
    boolean closedOnWebsite(@org.springframework.data.repository.query.Param("userId") Long userId);
}
