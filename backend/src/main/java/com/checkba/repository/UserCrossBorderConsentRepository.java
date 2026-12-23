// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.UserCrossBorderConsent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;

public interface UserCrossBorderConsentRepository extends JpaRepository<UserCrossBorderConsent, Long> {

    /** 只取一个值：每次都真的查库。取实体的话，同一个请求里的第二次查会拿到缓存，看不见期间的撤回。 */
    @Query("select c.consentAt from UserCrossBorderConsent c where c.userId = :userId and c.site = :site "
            + "and c.noticeVersion = :version and c.withdrawnAt is null")
    Optional<Instant> validSince(@Param("userId") Long userId, @Param("site") String site, @Param("version") String version);

    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update UserCrossBorderConsent c set c.withdrawnAt = :at where c.userId = :userId and c.withdrawnAt is null")
    int withdraw(@Param("userId") Long userId, @Param("at") Instant at);
}
