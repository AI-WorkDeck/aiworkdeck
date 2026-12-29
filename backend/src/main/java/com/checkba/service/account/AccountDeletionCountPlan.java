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
    private final DeletionPolicyRegistry registry;
    public AccountDeletionCountPlan(DeletionPolicyRegistry registry) { this.registry = registry; }

    public Plan prepare() {
        return new Plan(false, registry.policies().stream().map(p -> new TablePlan(p.table(),
                p.identityFields(), p.parentFields(), p.personalAction(), p.sharedAction(), p.reviewDate(),
                null, "NOT_COUNTED_REQUIRES_VERIFIED_SCOPE")).toList(),
                List.of("memory_embedding_store", "project_doc_embedding", "telemetry_daily_rollup",
                        "managed_files", "object_versions", "project_git", "memory_git", "vault", "backups"));
    }
}
