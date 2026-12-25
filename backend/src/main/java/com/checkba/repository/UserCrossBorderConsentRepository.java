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

    /** 还没撤回的那次同意是对哪一版告知的。 */
    @Query("select c.noticeVersion from UserCrossBorderConsent c where c.userId = :userId and c.site = :site and c.withdrawnAt is null")
    Optional<String> versionInForce(@Param("userId") Long userId, @Param("site") String site);

    @Query("select count(c) > 0 from UserCrossBorderConsent c where c.userId = :userId and c.site = :site and c.withdrawnAt is not null")
    boolean saidNo(@Param("userId") Long userId, @Param("site") String site);

    @Query("select c.withdrawnAt from UserCrossBorderConsent c where c.userId = :userId and c.site = :site and c.withdrawnAt is not null")
    Optional<Instant> noSince(@Param("userId") Long userId, @Param("site") String site);

    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(nativeQuery = true, value = "insert into user_cross_border_consent (user_id, site, notice_version, withdrawn_at, recorded) "
            + "values (:userId, :site, :version, :at, true)")
    int insertNo(@Param("userId") Long userId, @Param("site") String site, @Param("version") String version, @Param("at") Instant at);

    /** 撤回过、或是对别的站点 / 旧告知的同意换成新的一次；已经有效的不动。 */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update UserCrossBorderConsent c set c.site = :site, c.noticeVersion = :version, c.consentAt = :at, c.withdrawnAt = null "
            + "where c.userId = :userId and (c.withdrawnAt is not null or c.site <> :site or c.noticeVersion <> :version)")
    int renew(@Param("userId") Long userId, @Param("site") String site, @Param("version") String version, @Param("at") Instant at);

    /** 真的只插入：别人刚插了同一个人的行就报唯一键冲突，由 FirstCreate 重来。save() 遇到这种情况会悄悄覆盖。 */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(nativeQuery = true, value = "insert into user_cross_border_consent (user_id, site, notice_version, consent_at, recorded) "
            + "values (:userId, :site, :version, :at, true)")
    int insert(@Param("userId") Long userId, @Param("site") String site, @Param("version") String version, @Param("at") Instant at);

    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update UserCrossBorderConsent c set c.withdrawnAt = :at where c.userId = :userId and c.site = :site and c.withdrawnAt is null")
    int withdraw(@Param("userId") Long userId, @Param("site") String site, @Param("at") Instant at);

    /** 那一行记的是别的站点：换成本站点的「不」，不把那边的同意时间说成是这边的。 */
    @Transactional
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update UserCrossBorderConsent c set c.site = :site, c.noticeVersion = :version, c.consentAt = null, c.withdrawnAt = :at "
            + "where c.userId = :userId and c.site <> :site")
    int replaceWithNo(@Param("userId") Long userId, @Param("site") String site, @Param("version") String version, @Param("at") Instant at);
}
