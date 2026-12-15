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
}
