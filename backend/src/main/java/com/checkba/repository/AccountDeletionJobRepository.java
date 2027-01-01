// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.AccountDeletionJob;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/** Closure register (dev-board#2715). Lock order: the account row, then the register row, then project rows. */
public interface AccountDeletionJobRepository extends JpaRepository<AccountDeletionJob, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select j from AccountDeletionJob j where j.id = :id")
    Optional<AccountDeletionJob> lockById(String id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select j from AccountDeletionJob j where j.siteId = :site and j.instanceId = :instance and j.userId = :user "
            + "and j.status in :statuses order by j.requestedAt")
    List<AccountDeletionJob> lockOf(String site, String instance, Long user, Collection<String> statuses);

    /** Moves a request on only from the state it was left in, so a closure finished by the other route stays finished. */
    @Modifying(flushAutomatically = true)
    @Query("update AccountDeletionJob j set j.status = :to, j.failureKind = :failure, j.version = j.version + 1 "
            + "where j.id = :id and j.status = 'PREPARING'")
    int leavePreparing(String id, String to, String failure);

    /** The website's notice about a closure the app had already registered: one row, now under the website's event. */
    @Modifying(flushAutomatically = true)
    @Query("update AccountDeletionJob j set j.eventId = :event, j.version = j.version + 1, "
            + "j.requestedAt = case when j.requestedAt > :at then :at else j.requestedAt end "
            + "where j.siteId = :site and j.instanceId = :instance and j.externalAccountId = :account "
            + "and j.status not in ('PREPARING', 'ABORTED') and j.eventId like 'app:%'")
    int claim(String site, String instance, String account, String event, Instant at);

    @Query("select j.id from AccountDeletionJob j where j.siteId = :site and j.instanceId = :instance "
            + "and j.status = 'REGISTERED' and j.ownershipDecidedAt is null order by j.requestedAt")
    List<String> undecided(String site, String instance);

    @Query("select j from AccountDeletionJob j where j.siteId = :site and j.instanceId = :instance "
            + "and j.status = 'ACCEPTED' and j.requestedAt < :before order by j.requestedAt")
    List<AccountDeletionJob> acceptedBefore(String site, String instance, Instant before);

    /** Decided closures not finished yet, once the requests still running at the time have had time to end. */
    @Query("select j.id from AccountDeletionJob j where j.siteId = :site and j.instanceId = :instance "
            + "and j.status in ('REGISTERED', 'RUNNING', 'BLOCKED') and j.ownershipDecidedAt is not null and j.closedAt < :before order by j.closedAt")
    List<String> executable(String site, String instance, Instant before);

    /** Whether this person's closure has been accepted, so they can no longer be anyone's new project owner. */
    @Query("select count(j) > 0 from AccountDeletionJob j where j.siteId = :site and j.instanceId = :instance "
            + "and j.userId = :user and j.status not in ('PREPARING', 'ABORTED')")
    boolean isClosing(String site, String instance, Long user);

    /** Closures whose data is gone from here, for as long as the register keeps them. */
    @Query("select j.id from AccountDeletionJob j where j.siteId = :site and j.instanceId = :instance and j.status in ('ONLINE_DONE', 'COMPLETED')")
    List<String> finished(String site, String instance);

    /** Moves the version past the one written down outside the database. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update AccountDeletionJob j set j.version = :version where j.id = :id")
    int moveVersion(String id, long version);
}
