// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class DeletionPolicyRegistryTest {
    static Set<Class<?>> entities() throws Exception {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Entity.class));
        var result = new HashSet<Class<?>>();
        for (var bean : scanner.findCandidateComponents("com.checkba")) {
            Class<?> type = Class.forName(bean.getBeanClassName(), false, DeletionPolicyRegistryTest.class.getClassLoader());
            if (type.getProtectionDomain().getCodeSource().getLocation().equals(
                    com.checkba.model.entity.User.class.getProtectionDomain().getCodeSource().getLocation())) result.add(type);
        }
        return result;
    }

    @Test void everyProductionEntityHasAnExplicitPolicy() throws Exception {
        var registry = DeletionPolicyRegistry.load();
        registry.validate(entities());
        assertTrue(registry.policies().size() >= 168);
    }

    @Table(name = "unregistered_private_material")
    static class NewPrivateMaterial { Long userId; }

    @Test void addingAnEntityWithUserIdWithoutPolicyFails() throws Exception {
        var types = entities(); types.add(NewPrivateMaterial.class);
        assertThrows(IllegalStateException.class, () -> DeletionPolicyRegistry.load().validate(types));
    }

    @Table(name = "project")
    static class ChangedProject { Long userId; Long newlyAddedOwnerUserId; }

    @Test void addingAnIdentityFieldToAnExistingTableFails() {
        var policy = new DeletionPolicyRegistry.Policy("project", ChangedProject.class.getName(),
                java.util.List.of("userId"), java.util.List.of(), "DELETE_PERSONAL", "REVIEW_CONTENT", "personal", "shared", "C3", null);
        var failure = assertThrows(IllegalStateException.class,
                () -> new DeletionPolicyRegistry(java.util.List.of(policy)).validate(Set.of(ChangedProject.class)));
        assertTrue(failure.getMessage().startsWith("Identity fields changed"));
    }

    @Test void removingAPolicyFailsEvenForAChildWithoutUserId() throws Exception {
        var original = DeletionPolicyRegistry.load();
        var rows = original.policies().stream().filter(p -> !p.table().equals("project_task_file")).toList();
        assertThrows(IllegalStateException.class, () -> new DeletionPolicyRegistry(rows).validate(entities()));
    }

    @Test void planIsNonExecutingAndDoesNotInventZeroCounts() {
        assertFalse(new AccountDeletionExecutionProperties().isExecutionEnabled());
        var plan = new AccountDeletionCountPlan(DeletionPolicyRegistry.load()).prepare();
        assertFalse(plan.executionEnabled());
        assertTrue(plan.tables().stream().allMatch(t -> t.count() == null));
        assertTrue(plan.tables().stream().anyMatch(t -> t.table().equals("project_task_file") && t.parentFields().contains("taskId")));
        for (String table : Set.of("token_usage", "platform_turn_charge", "client_agent_hold", "client_agent_spend")) {
            var row = plan.tables().stream().filter(t -> t.table().equals(table)).findFirst().orElseThrow();
            assertEquals("RESTRICT_ACCOUNTING", row.personalAction());
            assertEquals("2027-06-30", row.reviewDate());
        }
        assertEquals("DELETE_PERSONAL", plan.tables().stream().filter(t -> t.table().equals("trial_balance")).findFirst().orElseThrow().personalAction());
    }

    @Test void duplicateTableRegistrationIsRejected() {
        var row = DeletionPolicyRegistry.load().policies().get(0);
        assertThrows(IllegalStateException.class, () -> new DeletionPolicyRegistry(java.util.List.of(row, row)));
    }

    private static DeletionPolicyRegistry.Policy row(String table) {
        return DeletionPolicyRegistry.load().policies().stream().filter(p -> p.table().equals(table)).findFirst().orElseThrow();
    }

    /** 12-29 decision Q4: no billing or accounting record is deleted in this round, personal or shared. */
    @Test void accountingRecordsAreRestrictedOnBothSides() {
        for (String table : List.of("token_usage", "platform_turn_charge", "client_agent_hold", "client_agent_spend",
                "extraction_run_usage", "lawfirm_bill", "lawfirm_invoice", "lawfirm_collection", "lawfirm_billing_terms")) {
            assertEquals("RESTRICT_ACCOUNTING", row(table).personalAction(), table);
            assertEquals("RESTRICT_ACCOUNTING", row(table).sharedAction(), table);
            assertEquals("2027-06-30", row(table).reviewDate(), table);
        }
    }

    /** Content and money in one table: a plain delete would remove charge records or billed hours. */
    @Test void tablesMixingContentAndMoneyAreNeverPlainDeletes() {
        for (String table : List.of("assistant_assignment_run", "extraction_run", "mobile_transfer_request", "lawfirm_timekeeper",
                "lawfirm_time_entry", "lawfirm_time_entry_audit", "lawfirm_cloud_time_entry")) {
            assertEquals("SPLIT_CONTENT_AND_ACCOUNTING", row(table).personalAction(), table);
            assertEquals("SPLIT_CONTENT_AND_ACCOUNTING", row(table).sharedAction(), table);
            assertEquals("2027-06-30", row(table).reviewDate(), table);
        }
    }

    /** A project taken over by someone else keeps its recordings; only the personal project case deletes them. */
    @Test void sharedMeetingRecordsAreNotDeletedWithTheRecorder() {
        assertEquals("DELETE_PERSONAL", row("meeting_recording").personalAction());
        assertEquals("REVIEW_CONTENT", row("meeting_recording").sharedAction());
        assertEquals("REVIEW_CONTENT", row("memory_remote").sharedAction());
    }

    @Test void recordsWithoutSharedOrAccountingUseAreDeletedOnBothSides() {
        for (String table : List.of("app_users", "trial_balance", "image_asset_generation", "dd_notification")) {
            assertEquals("DELETE_PERSONAL", row(table).personalAction(), table);
            assertEquals("DELETE_PERSONAL", row(table).sharedAction(), table);
        }
    }

    @Test void personFieldsWithoutUserInTheirNameAreListed() {
        assertTrue(row("app_users").identityFields().containsAll(List.of("phone", "email", "verifiedEmail", "displayName")));
        assertTrue(row("platform_turn_charge").identityFields().contains("paidBy"));
        assertTrue(row("lawfirm_workflow").identityFields().contains("applicantId"));
        assertTrue(row("lawfirm_cloud_time_entry").identityFields().containsAll(List.of("lawyerId", "lawyerName")));
        assertTrue(row("lawfirm_invoice").identityFields().containsAll(List.of("buyerName", "recipientEmail", "applicantName", "leadLawyerName")));
        assertTrue(row("lawfirm_collection").identityFields().containsAll(List.of("recordedByName", "payerName")));
        assertTrue(row("project_variables").identityFields().containsAll(List.of("creatorId", "creatorName")));
    }

    @Test void planNamesStoresThatNoEntityScanCanFind() {
        var stores = new AccountDeletionCountPlan(DeletionPolicyRegistry.load()).prepare().nonJpaStores();
        assertTrue(stores.containsAll(List.of("system_setting:plugin.credentials.*", "system_setting:mcp.user.*", "retained-originals",
                "mirror-previous", ".ocr-cache", "orphaned", "in_process_caches", "meeting_transcription_oss")));
    }

    private static DeletionPolicyRegistry.Policy policy(List<String> parents, String action, String reviewDate) {
        return new DeletionPolicyRegistry.Policy("project", ChangedParent.class.getName(), List.of("userId"), parents,
                action, "REVIEW_CONTENT", "personal", "shared", "C3", reviewDate);
    }

    @Table(name = "project")
    static class ChangedParent { Long id; Long userId; Long folderId; }

    @Test void aNewOrMissingParentLinkFails() {
        new DeletionPolicyRegistry(List.of(policy(List.of("folderId"), "DELETE_PERSONAL", null))).validate(Set.of(ChangedParent.class));
        for (var parents : List.of(List.<String>of(), List.of("folderId", "goneId"))) {
            var failure = assertThrows(IllegalStateException.class, () -> new DeletionPolicyRegistry(
                    List.of(policy(parents, "DELETE_PERSONAL", null))).validate(Set.of(ChangedParent.class)));
            assertTrue(failure.getMessage().startsWith("Parent fields changed"));
        }
    }

    @Test void unknownActionsAndUndatedAccountingRestrictionsAreRejected() {
        for (var bad : List.of(policy(List.of(), "DELETE_EVERYTHING", null), policy(List.of(), "RESTRICT_ACCOUNTING", null),
                policy(List.of(), "SPLIT_CONTENT_AND_ACCOUNTING", " ")))
            assertThrows(IllegalStateException.class, () -> new DeletionPolicyRegistry(List.of(bad)));
    }
}
