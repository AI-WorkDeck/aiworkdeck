// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import java.util.List;

/** Read-only planning artifact. No repository, SQL, network, identity lookup or side effects. */
public final class AccountDeletionCountPlan {
    public record TablePlan(String table, List<String> identityFields, List<String> parentFields,
                            String personalAction, String sharedAction, String reviewDate,
                            Long count, String countStatus) {}
    public record Plan(boolean executionEnabled, List<TablePlan> tables, List<String> nonJpaStores) {}
    /** Stores no entity scan can find. Each needs its own handler or a stated reason for having none. */
    private static final List<String> NON_JPA_STORES = List.of(
            "memory_embedding_store", "project_doc_embedding", "telemetry_daily_rollup", // physical tables without an entity
            "system_setting:plugin.credentials.*", "system_setting:mcp.user.*",
            "managed_files", "retained-originals", "mirror-previous", ".ocr-cache", "orphaned",
            "feedback_files", "web_favorite_images", "mobile_capture_quarantine", "vault-onboarding",
            "object_versions", "project_git", "memory_git", "vault",
            "meeting_transcription_oss", "tingwu_tasks", "asr_gateway_tasks",
            "in_process_caches", "pptx-service", "mineru-service", "backups");
    private final DeletionPolicyRegistry registry;
    public AccountDeletionCountPlan(DeletionPolicyRegistry registry) { this.registry = registry; }

    public Plan prepare() {
        return new Plan(false, registry.policies().stream().map(p -> new TablePlan(p.table(),
                p.identityFields(), p.parentFields(), p.personalAction(), p.sharedAction(), p.reviewDate(),
                null, "NOT_COUNTED_REQUIRES_VERIFIED_SCOPE")).toList(),
                NON_JPA_STORES);
    }
}
