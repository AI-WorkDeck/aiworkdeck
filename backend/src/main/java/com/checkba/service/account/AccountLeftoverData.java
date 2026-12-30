// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.model.entity.AccountDeletionJob;
import com.checkba.repository.UserFeedbackRepository;
import com.checkba.service.SystemSettingService;
import com.checkba.service.ai.ConversationIssuanceService;
import com.checkba.service.feedback.FeedbackService;
import com.checkba.service.mobile.CloudProjectCleanupService;
import com.checkba.service.plugin.PluginBackgroundService;
import com.fasterxml.jackson.databind.JsonNode;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.store.embedding.EmbeddingStore;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.FileSystemUtils;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;

/**
 * The closed account's part of what is kept for everybody together (dev-board#2715): feedback, settings and memory.
 * What cannot be told apart as this person's stays.
 */
@Component
class AccountLeftoverData {
    /** Sent in by this person. A review case the system opened is kept for its own fixed time (SafetyRecordRetention). */
    private static final String ORDINARY = " f.userId = :user and not (" + UserFeedbackRepository.SYSTEM_REVIEW + ")";

    private final AccountClosureRegister register;
    private final FeedbackService feedback;
    private final SystemSettingService settings;
    private final PluginBackgroundService background;
    private final CloudProjectCleanupService memories;
    private final ObjectProvider<EmbeddingStore<TextSegment>> vectors;
    private final TransactionTemplate transaction;
    @PersistenceContext
    private EntityManager entityManager;

    AccountLeftoverData(AccountClosureRegister register, FeedbackService feedback, SystemSettingService settings, PluginBackgroundService background,
                        CloudProjectCleanupService memories, @Qualifier("memoryEmbeddingStore") ObjectProvider<EmbeddingStore<TextSegment>> vectors, PlatformTransactionManager transactions) {
        this.register = register;
        this.feedback = feedback;
        this.settings = settings;
        this.background = background;
        this.memories = memories;
        this.vectors = vectors;
        this.transaction = new TransactionTemplate(transactions);
    }

    /**
     * Finished feedback goes. Of feedback still open only its kind, app version, state and conclusion stay, and what
     * nobody had looked into yet is not looked into any more: there is nothing left to read.
     */
    boolean deleteFeedback(AccountDeletionJob job) {
        List<Long> ids = entityManager.createQuery("select f.id from UserFeedback f where" + ORDINARY, Long.class)
                .setParameter("user", job.getUserId()).getResultList();
        for (Long id : ids) deleteFolder(feedback.feedbackDir(id));
        if (!ids.isEmpty()) transaction.executeWithoutResult(status -> {
            for (String statement : List.of("delete from FeedbackAttachment a where a.feedbackId in :ids",
                    // In bulk: one by one these rows refuse to be changed or deleted.
                    "delete from FeedbackHandlingEvent e where e.feedbackId in :ids",
                    "delete from UserFeedback f where f.id in :ids and f.status in ('SKIPPED', 'RESOLVED')",
                    // The version makes a triage that is still running fail instead of writing the text back.
                    "update UserFeedback f set f.version = f.version + 1, f.userId = null, f.installId = null, f.clientRef = null, f.projectId = null, "
                            + "f.text = null, f.voiceTranscript = null, f.page = null, f.platform = null, f.contextJson = null, f.triageJson = null, "
                            + "f.lastError = null, f.resolvedBy = null, f.reporterResponse = null, "
                            + "f.status = case when f.status in ('EMAILED', 'PR_OPENED') then f.status else 'SKIPPED' end where f.id in :ids"))
                entityManager.createQuery(statement).setParameter("ids", ids).executeUpdate();
        });
        return true;
    }

    private static void deleteFolder(Path folder) {
        try {
            FileSystemUtils.deleteRecursively(folder);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) throw new IllegalStateException("still there after deleting");
    }

    /** Only keys that name this person or were computed from them when the account closed. */
    boolean deleteSettings(AccountDeletionJob job) {
        Long user = job.getUserId();
        List<String> keys = new ArrayList<>();
        // With the dot: 1. must not match 12.
        for (String own : List.of("plugin.credentials." + user + ".", "plugin.credentials.dd-client." + user + ".", "user." + user + ".ocr."))
            keys.addAll(settings.getByPrefix(own).keySet());
        for (JsonNode node : register.read(job.getCheckpointJson()).path("credentials")) {
            String digest = node.asText();
            keys.addAll(List.of("mcp.user." + digest, "connector.courtlistener." + digest, "plugin.credentials.connector.courtlistener." + digest + ".token"));
            keys.addAll(settings.getByPrefix("plugin.credentials.mcp." + digest + ".").keySet());
        }
        keys.forEach(settings::remove);
        background.forgetUser(user);
        register.note(job.getId(), checkpoint -> checkpoint.remove("credentials"));
        return true;
    }

    /** What was remembered about the person. What a project remembers stays with it, except from an assignment's own conversation. */
    boolean deleteMemory(AccountDeletionJob job) {
        Long user = job.getUserId();
        List<Long> ids = entityManager.createQuery("select m.id from MemoryEntry m where m.userId = :user and "
                + "(m.scope in ('user', 'global') or m.projectId is null or m.scope = 'conversation' and m.conversationId in "
                + "(select a.conversationId from ProjectAiMessage a where a.userId = :user and a.conversationScope = '"
                + ConversationIssuanceService.ASSIGNMENT_SCOPE + "'))", Long.class).setParameter("user", user).getResultList();
        // First the index: only the row says which entries in it are this person's.
        if (!ids.isEmpty()) vectors.ifAvailable(store -> store.removeAll(metadataKey("memoryId").isIn(ids.stream().map(String::valueOf).toList())));
        memories.deleteClosedAccountMemory(user);
        if (!ids.isEmpty()) transaction.executeWithoutResult(status ->
                entityManager.createQuery("delete from MemoryEntry m where m.id in :ids").setParameter("ids", ids).executeUpdate());
        return true;
    }
}
