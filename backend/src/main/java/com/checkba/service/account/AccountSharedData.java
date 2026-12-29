// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.model.entity.AccountDeletionJob;
import com.checkba.repository.MobileTransferRequestRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * What a closed account leaves in things it shared with others or in account records (dev-board#2715): conversations it was
 * alone in go, every way in ends, and of rows that record what something cost only the text goes.
 */
@Component
class AccountSharedData {
    /** A private assistant chat, or a chat nobody else is in or has written in. A matter's own group is never one of them. */
    private static final String ALONE = "select c.id from ImConversation c where c.ownerId = :user and c.projectId is null and (c.agentPrivate = true "
            + "or not exists (select 1 from ImMember m where m.conversationId = c.id and m.userId <> :user) "
            + "and not exists (select 1 from ImMessage m where m.conversationId = c.id and m.senderId <> :user) "
            + "and not exists (select 1 from ImAttachment a where a.conversationId = c.id and a.uploadedBy <> :user))";
    /** Never handed in to anybody and not on a bill. */
    private static final String DRAFT_HOURS = "x.userId = :user and x.billId is null and x.status in ('DRAFT', 'DISMISSED')";

    private final MobileTransferRequestRepository transfers;
    private final TransactionTemplate transaction;
    @PersistenceContext
    private EntityManager entityManager;

    AccountSharedData(MobileTransferRequestRepository transfers, PlatformTransactionManager transactions) {
        this.transfers = transfers;
        this.transaction = new TransactionTemplate(transactions);
    }

    /** Before the projects: once a project is gone, a chat about it could no longer be told from any other. */
    boolean deleteOwnConversations(AccountDeletionJob job) {
        for (String id : entityManager.createQuery(ALONE, String.class).setParameter("user", job.getUserId()).getResultList())
            transaction.executeWithoutResult(status -> {
                // Asked again under the row lock that joining and writing also take.
                entityManager.createQuery("select c from ImConversation c where c.id = :id").setParameter("id", id)
                        .setLockMode(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE).getResultList();
                if (entityManager.createQuery(ALONE + " and c.id = :id", String.class).setParameter("user", job.getUserId()).setParameter("id", id)
                        .getResultList().isEmpty()) return;
                for (String part : List.of("ImAgentTurn", "ImAttachment", "ImMessage", "ImInvitation", "ImMember"))
                    run("delete from " + part + " x where x.conversationId = :id", Map.of("id", id));
                run("delete from ImConversation x where x.id = :id", Map.of("id", id));
            });
        return true;
    }

    /** Memberships and invitations that others already used stay as they are. */
    boolean endAccess(AccountDeletionJob job) {
        Map<String, Object> user = Map.of("user", job.getUserId());
        Map<String, Object> now = Map.of("user", job.getUserId(), "now", LocalDateTime.now());
        transaction.executeWithoutResult(status -> {
            run("delete from ProjectMember x where x.userId = :user", user);
            run("delete from ImMember x where x.userId = :user", user);
            run("delete from ImInvitation x where x.issuedBy = :user and x.usedAt is null", user);
            run("update LawFirmCommitteeAppointment x set x.state = 'REVOKED', x.updatedAt = :now, x.version = x.version + 1 "
                    + "where x.userId = :user and x.state <> 'REVOKED'", Map.of("user", job.getUserId(), "now", Instant.now()));
            run("update ProjectInvitation x set x.revokedAt = :now where (x.createdBy = :user or x.relatedUserId = :user) and x.revokedAt is null", now);
            // The column is required and unique; no link hashes to this.
            run("update TabularTableShare x set x.revokedAt = coalesce(x.revokedAt, :now), x.tokenHash = concat('closed-', x.id), x.tokenPrefix = '', "
                    + "x.hasPasscode = false, x.passcodeHash = null, x.snapshotJson = null where x.createdBy = :user", now);
        });
        return true;
    }

    /** What something cost stays with the numbers that match it to the ledger; what it was about goes. */
    boolean keepOnlyAccounts(AccountDeletionJob job) {
        Map<String, Object> user = Map.of("user", job.getUserId());
        Map<String, Object> now = Map.of("user", job.getUserId(), "now", LocalDateTime.now());
        transaction.executeWithoutResult(status -> {
            transfers.closeByUserId(job.getUserId(), LocalDateTime.now());
            run("update AssistantAssignmentRun x set x.triggerDetail = null, x.failureMessage = null, x.did = null, x.needs = null, x.remarks = null, "
                    + "x.title = null, x.entryTag = null, x.outputFileId = null, x.pendingRevisionId = null, x.targetFileId = null, "
                    + "x.finishedAt = case when x.status in ('QUEUED', 'RUNNING') then :now else x.finishedAt end, "
                    + "x.failureCode = case when x.status in ('QUEUED', 'RUNNING') then 'ACCOUNT_CLOSED' else x.failureCode end, "
                    + "x.status = case when x.status in ('QUEUED', 'RUNNING') then 'FAILED' else x.status end where x.userId = :user", now);
            run("delete from AssistantAssignment x where x.userId = :user", user);
            run("delete from LawFirmTimeEntryAudit a where a.entryId in (select x.id from LawFirmTimeEntry x where " + DRAFT_HOURS + ")", user);
            run("delete from LawFirmTimeEntry x where " + DRAFT_HOURS, user);
            run("update LawFirmTimekeeper x set x.displayName = null, x.level = null where x.userId = :user", user);
        });
        return true;
    }

    private void run(String statement, Map<String, Object> values) {
        var query = entityManager.createQuery(statement);
        values.forEach(query::setParameter);
        query.executeUpdate();
    }
}
