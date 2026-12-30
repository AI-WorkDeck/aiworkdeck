// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.meeting;

import com.checkba.model.entity.ProjectTranscriptConsent;
import com.checkba.repository.ProjectRepository;
import com.checkba.repository.ProjectTranscriptConsentRepository;
import com.checkba.service.LangText;
import com.checkba.service.ProjectFileAccessService;
import com.checkba.service.ProjectMemberService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.LocalDateTime;
import java.util.Objects;

/** Hidden consent bookkeeping. B/F must separately require a published notice, sender and send-time policy. */
@Service
@RequiredArgsConstructor
public class TranscriptConsentService {
    private final ProjectTranscriptConsentRepository consents;
    private final ProjectRepository projects;
    private final ProjectMemberService members;
    private final ProjectFileAccessService access;
    private final TransactionTemplate transactions;

    /** These values will come from the server's published notice, never directly from a client request. */
    public record Scope(String provider, String noticeVersion, String sourceRulesVersion) {
        public Scope {
            if (!valid(provider) || !valid(noticeVersion) || !valid(sourceRulesVersion))
                throw new IllegalArgumentException(LangText.of("请先查看最新的名单使用说明。", "Read the latest case list notice first."));
        }
        private static boolean valid(String value) { return value != null && !value.isBlank() && value.length() <= 100; }
    }

    public boolean hasConsent(Long userId, Long projectId, Scope scope) {
        requireAccess(userId, projectId, false);
        return consents.findByProjectId(projectId).map(row -> matches(row, scope)).orElse(false);
    }

    // Package scope until a real sender and the published privacy text are connected. No HTTP enable route exists.
    void rememberChoice(Long userId, Long projectId, Scope scope) {
        transactions.executeWithoutResult(tx -> {
            lock(userId, projectId);
            var row = consents.findByProjectId(projectId).orElseGet(() -> {
                var created = new ProjectTranscriptConsent(); created.setProjectId(projectId); return created;
            });
            if (matches(row, scope)) return; // same rule's new terms do not invalidate or repeat the choice
            row.setProvider(scope.provider()); row.setNoticeVersion(scope.noticeVersion());
            row.setSourceRulesVersion(scope.sourceRulesVersion()); row.setEnabled(true);
            row.setEnabledBy(userId); row.setEnabledAt(LocalDateTime.now());
            consents.saveAndFlush(row);
        });
    }

    public void disable(Long userId, Long projectId) {
        transactions.executeWithoutResult(tx -> {
            lock(userId, projectId);
            consents.findByProjectId(projectId).filter(ProjectTranscriptConsent::isEnabled).ifPresent(row -> {
                row.setEnabled(false); row.setDisabledBy(userId); row.setDisabledAt(LocalDateTime.now());
                consents.saveAndFlush(row);
            });
        });
    }

    private static boolean matches(ProjectTranscriptConsent row, Scope scope) {
        return row.isEnabled() && scope != null && Objects.equals(row.getProvider(), scope.provider())
                && Objects.equals(row.getNoticeVersion(), scope.noticeVersion())
                && Objects.equals(row.getSourceRulesVersion(), scope.sourceRulesVersion());
    }
    private void lock(Long userId, Long projectId) {
        requireAccess(userId, projectId, true);
        projects.lockForImWrite(projectId).orElseThrow(TranscriptConsentService::denied);
        requireAccess(userId, projectId, true);
    }
    private void requireAccess(Long userId, Long projectId, boolean write) {
        if (userId == null || projectId == null || access.isClient(projectId, userId)
                || !(write ? members.hasWritePermission(projectId, userId) : members.hasReadPermission(projectId, userId))) throw denied();
    }
    private static IllegalArgumentException denied() {
        return new IllegalArgumentException(LangText.of("无权更改或查看这份案卷名单的使用设置。", "You cannot view or change the case list settings."));
    }
}
