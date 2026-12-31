// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.ProjectHandoverRequest;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** Changed only while the project row is locked, except when an account closes or a request runs out. */
public interface ProjectHandoverRequestRepository extends JpaRepository<ProjectHandoverRequest, Long> {
    String NOTICES = "project-handover";

    static String noticeKey(Long request) { return "invitation:" + request; }

    List<ProjectHandoverRequest> findByProjectIdAndState(Long projectId, String state);

    Optional<ProjectHandoverRequest> findFirstByProjectIdAndFromUserIdAndExpectedRevisionOrderByIdDesc(Long projectId, Long from, Long revision);

    interface People {
        Long getFromUserId();
        Long getToUserId();
    }

    @Query("select r.fromUserId as fromUserId, r.toUserId as toUserId from ProjectHandoverRequest r where r.id = :id and r.projectId = :project")
    Optional<People> peopleOf(@Param("id") Long id, @Param("project") Long project);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from ProjectHandoverRequest r where r.id = :id")
    Optional<ProjectHandoverRequest> lockById(@Param("id") Long id);

    @Query("select r.id from ProjectHandoverRequest r where r.state = 'PENDING' and (r.fromUserId = :user or r.toUserId = :user)")
    List<Long> openOf(@Param("user") Long user);

    @Query("select r.id from ProjectHandoverRequest r where r.state = 'PENDING' and r.expiresAt <= :now")
    List<Long> runOut(@Param("now") Instant now);

    /** @param at null for a request that ran out: it ended when it expired */
    @Modifying(flushAutomatically = true, clearAutomatically = false)
    @Query("update ProjectHandoverRequest r set r.state = :state, r.decidedAt = :at where r.id in :ids and r.state = 'PENDING'")
    int end(@Param("ids") List<Long> ids, @Param("state") String state, @Param("at") Instant at);

    /** Single columns, without the recipients' account locks: whether an invitation still stands is decided by its own row. */
    @Modifying(flushAutomatically = true, clearAutomatically = false)
    @Query("update MessageCenterNotice n set n.actionState = :state, n.updatedAt = :now where n.sourceId = '" + NOTICES + "' and n.eventKey in :keys and n.actionState = 'pending'")
    int settleNotices(@Param("keys") List<String> keys, @Param("state") String state, @Param("now") Instant now);

    @Modifying
    @Query("delete from ProjectHandoverRequest r where r.state <> 'PENDING' and coalesce(r.decidedAt, r.expiresAt) < :before")
    int forget(@Param("before") Instant before);

    /** Ends requests nobody answered. */
    default void end(List<Long> ids, String state, Instant decided, Instant now) {
        if (ids.isEmpty()) return;
        end(ids, state, decided);
        settleNotices(ids.stream().map(ProjectHandoverRequestRepository::noticeKey).toList(), "cancelled", now);
    }
}
