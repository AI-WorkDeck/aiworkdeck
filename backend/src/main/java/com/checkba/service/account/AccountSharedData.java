// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.model.entity.AccountDeletionJob;
import com.checkba.model.entity.TabularAuditEvent;
import com.checkba.repository.MobileTransferRequestRepository;
import com.checkba.service.ai.ConversationIssuanceService;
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
                    + "x.idempotencyKey = concat('deleted:', cast(x.id as string)), "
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

    /** In a project others keep: what only this person could see goes, what was still running ends, the project's own content stays. */
    boolean leaveSharedContent(AccountDeletionJob job) {
        Map<String, Object> user = Map.of("user", job.getUserId());
        Map<String, Object> now = Map.of("user", job.getUserId(), "now", LocalDateTime.now());
        Map<String, Object> instant = Map.of("user", job.getUserId(), "now", Instant.now());
        transaction.executeWithoutResult(status -> {
            deleteHiddenConversations(user);
            for (String unattached : List.of("ConversationSummary", "PluginJob", "PluginAgentSession"))
                run("delete from " + unattached + " x where x.userId = :user and x.projectId is null", user);
            run("delete from HarnessEvolutionEntry x where x.userId = :user and (x.scope = 'user' or x.projectId is null)", user);
            run("delete from CompletionEntry x where x.scopeKey = :key", Map.of("key", "u:" + job.getUserId()));
            run("delete from MessageCenterNotice x where x.recipientId = :user", user);
            run("delete from TabularRowAssignment x where x.assigneeUserId = :user", user);
            run("update ProjectTask x set x.assigneeId = null where x.assigneeId = :user", user);
            run("update PitchSharedEntry x set x.withdrawnAt = coalesce(x.withdrawnAt, :now), x.payloadJson = null, x.ownerName = null, "
                    + "x.updatedAt = :now, x.version = x.version + 1 where x.ownerUserId = :user", instant);
            run("update PitchEntryUse x set x.usedByName = null where x.usedByUserId = :user", user);
            hideRecordedNames(job.getUserId());

            run("delete from DdAiJob x where x.userId = :user and x.status in ('QUEUED', 'RUNNING')", user);
            run("delete from AgentInboxItem x where x.userId = :user and x.state <> 'applied'", user);
            run("update AgentRunRecord x set x.status = 'ERROR', x.updatedAt = :now where x.userId = :user and x.status not in ('FINISHED', 'ERROR')", now);
            run("update PluginJob x set x.status = 'cancelled', x.updatedAt = :now where x.userId = :user and x.status in ('queued', 'running')", now);
            run("update ImAgentTurn x set x.status = 'failed', x.updatedAt = :now where x.requestedBy = :user and x.status in ('queued', 'running')", instant);
            // It answered clients at this person's expense. Whoever takes the matter over publishes it again as their own.
            run("update ClientAgent x set x.status = 'PAUSED', x.updatedAt = :now where x.ownerUserId = :user and x.status = 'ACTIVE'", instant);
        });
        return true;
    }

    /** The name kept next to an account number. Never matched by the name itself: somebody else may have the same one. */
    private void hideRecordedNames(Long userId) {
        Map<String, Object> user = Map.of("user", userId, "name", AccountNames.DELETED);
        for (String[] kept : new String[][]{{"TabularTemplate", "createdByName", "createdBy"}, {"TabularTemplate", "updatedByName", "updatedBy"},
                {"TabularCellComment", "authorName", "authorUserId"}, {"TabularCellComment", "resolvedByName", "resolvedBy"},
                {"TabularAuditEvent", "actorName", "actorUserId"}, {"ProjectVariable", "creatorName", "creatorId"},
                {"ClientAgentEscalation", "clientName", "clientUserId"}})
            run("update " + kept[0] + " x set x." + kept[1] + " = :name where x." + kept[2] + " = :user and x." + kept[1] + " is not null", user);
        run("update ClientAgentMessage x set x.authorName = :name where x.role = 'CLIENT' and x.clientUserId = :user", user);
        run("update ClientAgentMessage x set x.authorName = :name where x.role = 'LAWYER' and x.escalationId in "
                + "(select e.id from ClientAgentEscalation e where e.handledBy = :user)", user);
        // Who a row was given to is written out as the old and new value, with the numbers in the detail.
        for (String side : List.of("old", "new"))
            run("update TabularAuditEvent x set x." + side + "Value = :name where x.eventType = :event and x.detailJson like :who", Map.of("name", AccountNames.DELETED,
                    "event", TabularAuditEvent.ASSIGNEE_CHANGED, "who", "%\"" + side + "AssigneeUserId\":\"" + userId + "\"%"));
    }

    /** What an assignment did on its own is in no list of the project's conversations; only the person who gave it could open it. Its memories went before (AccountLeftoverData). */
    private void deleteHiddenConversations(Map<String, Object> user) {
        List<String> hidden = entityManager.createQuery("select distinct m.conversationId from ProjectAiMessage m where m.userId = :user and m.conversationScope = '"
                + ConversationIssuanceService.ASSIGNMENT_SCOPE + "'", String.class).setParameter("user", user.get("user")).getResultList();
        for (String id : hidden) {
            Map<String, Object> conversation = Map.of("id", id);
            run("delete from ProjectAiMessageAttachment x where x.messageId in (select m.id from ProjectAiMessage m where m.conversationId = :id)", conversation);
            for (String part : List.of("ConversationSummary", "ConversationFileChange", "AgentTodoList", "AgentRunRecord", "AgentInboxItem"))
                run("delete from " + part + " x where x.conversationId = :id", conversation);
            run("delete from ProjectAiMessage x where x.conversationId = :id", conversation);
        }
    }

    private void run(String statement, Map<String, Object> values) {
        var query = entityManager.createQuery(statement);
        values.forEach(query::setParameter);
        query.executeUpdate();
    }
}
