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
                "extraction_run_usage", "lawfirm_bill", "lawfirm_invoice", "lawfirm_collection", "lawfirm_billing_terms",
                "cloud_egress_receipt", "cloud_storage_sample")) {
            assertEquals("RESTRICT_ACCOUNTING", row(table).personalAction(), table);
            assertEquals("RESTRICT_ACCOUNTING", row(table).sharedAction(), table);
            assertEquals("2027-06-30", row(table).reviewDate(), table);
        }
    }

    /** Covers every accounting row, so a newly added one cannot carry another date unnoticed. */
    @Test void everyAccountingRowHasTheAgreedReviewDate() {
        var accounting = DeletionPolicyRegistry.load().policies().stream()
                .filter(p -> p.personalAction().endsWith("ACCOUNTING") || p.sharedAction().endsWith("ACCOUNTING")).toList();
        assertTrue(accounting.size() >= 18);
        accounting.forEach(p -> assertEquals("2027-06-30", p.reviewDate(), p.table()));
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
        for (String table : List.of("app_users", "trial_balance", "image_asset_generation", "dd_notification", "user_memory",
                "user_assistant", "user_assistant_matter", "user_assistant_memory", "assistant_assignment_seen_file",
                "chat_suggestion", "cloud_connection", "project_remote")) {
            assertEquals("DELETE_PERSONAL", row(table).personalAction(), table);
            assertEquals("DELETE_PERSONAL", row(table).sharedAction(), table);
        }
    }

    /** Ending the closing person's own access must happen at closure; it is not shared content waiting for review. */
    @Test void ownLinksInvitationsAndMembershipsAreRevokedNotReviewed() {
        for (String table : List.of("tabular_table_share", "project_invitation", "im_invitation", "project_member", "im_member",
                "lawfirm_committee_appointment")) {
            assertEquals("DELETE_PERSONAL", row(table).personalAction(), table);
            assertEquals("REVOKE_PERSONAL_ACCESS", row(table).sharedAction(), table);
        }
    }

    /** Only the system review cases have retention code today; ordinary feedback still needs closure handling. */
    @Test void ordinaryFeedbackIsNotReportedAsAlreadyHandled() {
        for (String table : List.of("user_feedback", "feedback_attachment", "feedback_handling_event")) {
            assertEquals("SPLIT_ORDINARY_AND_SAFETY", row(table).personalAction(), table);
            assertEquals("SPLIT_ORDINARY_AND_SAFETY", row(table).sharedAction(), table);
        }
    }

    @Test void noRowStillWaitsForADecisionAlreadyMade() {
        DeletionPolicyRegistry.load().policies().forEach(p -> assertFalse(
                (p.basis() + p.personalRule() + p.sharedRule()).contains("待确认") || p.sharedRule().contains("待法务"), p.table()));
    }

    @Test void personFieldsWithoutUserInTheirNameAreListed() {
        assertTrue(row("app_users").identityFields().containsAll(List.of("phone", "email", "verifiedEmail", "displayName")));
        assertTrue(row("platform_turn_charge").identityFields().contains("paidBy"));
        assertTrue(row("lawfirm_workflow").identityFields().contains("applicantId"));
        assertTrue(row("lawfirm_cloud_time_entry").identityFields().containsAll(List.of("lawyerId", "lawyerName")));
        assertTrue(row("lawfirm_invoice").identityFields().containsAll(List.of("buyerName", "recipientEmail", "applicantName", "leadLawyerName")));
        assertTrue(row("lawfirm_collection").identityFields().containsAll(List.of("recordedByName", "payerName")));
        assertTrue(row("project_variables").identityFields().containsAll(List.of("creatorId", "creatorName")));
        assertTrue(row("feedback_handling_event").identityFields().contains("handlerId"));
        assertTrue(row("lawfirm_workflow").identityFields().containsAll(List.of("leadId", "committeeId")));
        assertTrue(row("lawfirm_workflow_clearance").identityFields().contains("targetId"));
        assertTrue(row("mobile_calendar_push_device").identityFields().containsAll(List.of("installationId", "token")));
        assertTrue(row("mobile_calendar_delivery").identityFields().contains("installationId"));
        assertTrue(row("firm_audit_event").identityFields().contains("sourceIp"));
        assertTrue(row("user_activity_log").identityFields().containsAll(List.of("sourceAddress", "deviceCharacteristics")));
        assertTrue(row("addin_git_repo_link").identityFields().containsAll(List.of("tokenEnc", "tokenLast4")));
        assertTrue(row("cloud_connection").identityFields().contains("deviceToken"));
        assertTrue(row("memory_remote").identityFields().contains("secret"));
        assertTrue(row("tabular_table_share").identityFields().containsAll(List.of("tokenHash", "passcodeHash")));
        assertTrue(row("project_invitation").identityFields().contains("accessCode"));
        assertTrue(row("conversation_summary").identityFields().contains("participants"));
        assertTrue(row("message_center_notice").identityFields().contains("sourceName"));
        assertTrue(row("app_users").identityFields().containsAll(List.of("password", "totpSecret")));
        assertTrue(row("hand_deleted_file").parentFields().contains("fileUid"));
        assertTrue(row("im_attachment").parentFields().containsAll(List.of("sourceProjectUid", "sourceFileUid")));
        // Amounts are not credentials.
        assertFalse(row("extraction_run").identityFields().contains("tokensIn"));
    }

    @Test void planNamesStoresThatNoEntityScanCanFind() {
        var stores = new AccountDeletionCountPlan(DeletionPolicyRegistry.load()).prepare().nonJpaStores();
        assertTrue(stores.containsAll(List.of("system_setting:plugin.credentials.*", "system_setting:mcp.user.*", "retained-originals",
                "mirror-previous", ".ocr-cache", "orphaned", "in_process_caches", "meeting_transcription_oss")));
        assertTrue(stores.containsAll(List.of("system_setting:connector.courtlistener.*", "system_setting:user.*.ocr.fallback*",
                "system_setting:price.agreed.*", "system_setting:ai.cloudConsent.pendingNo.*", "system_setting:account.lastAccountId",
                "system_setting:remote_access.enabled_for", "system_setting:remote_access.keep_awake",
                "system_setting:ai.crossBorder.*",
                "system_setting:plugin-background.registrations", "system_setting:clientAgent.*",
                "system_setting:meeting.auto-interview.project.*")));
        assertTrue(stores.containsAll(List.of("mobile_relay_objects", "mobile_backup_objects", "mobile_version_objects",
                "multipart_uploads")));
        assertTrue(stores.contains("system_setting:vault.local_ai_seen"));
        assertTrue(stores.contains("system_setting:ai.visibleLabel.*"));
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

    /** validate() compares sets, so a name listed twice would otherwise pass. */
    @Test void aFieldListedTwiceIsRejected() {
        var twiceParent = policy(List.of("folderId", "folderId"), "DELETE_PERSONAL", null);
        var twiceIdentity = new DeletionPolicyRegistry.Policy("project", ChangedParent.class.getName(), List.of("userId", "userId"),
                List.of("folderId"), "DELETE_PERSONAL", "REVIEW_CONTENT", "personal", "shared", "C3", null);
        for (var bad : List.of(twiceParent, twiceIdentity)) {
            var failure = assertThrows(IllegalStateException.class, () -> new DeletionPolicyRegistry(List.of(bad)));
            assertEquals("Field listed twice: project", failure.getMessage());
        }
    }

    @Table(name = "project")
    static class PersonDetails { Long id; Long userId; String mobile; String realName; String sourceIp; String secret; }
    @Table(name = "project")
    static class UidLink { Long id; Long userId; Long folderId; String parentMatterUid; }

    @Test void personDetailsWithoutAUserIdAndUidLinksAreNoticed() {
        var details = new DeletionPolicyRegistry.Policy("project", PersonDetails.class.getName(), List.of("userId"), List.of(),
                "DELETE_PERSONAL", "REVIEW_CONTENT", "personal", "shared", "C3", null);
        var failure = assertThrows(IllegalStateException.class,
                () -> new DeletionPolicyRegistry(List.of(details)).validate(Set.of(PersonDetails.class)));
        assertEquals("Identity fields changed: project [mobile, realName, secret, sourceIp, userId]", failure.getMessage());
        var link = new DeletionPolicyRegistry.Policy("project", UidLink.class.getName(), List.of("userId"), List.of("folderId"),
                "DELETE_PERSONAL", "REVIEW_CONTENT", "personal", "shared", "C3", null);
        failure = assertThrows(IllegalStateException.class,
                () -> new DeletionPolicyRegistry(List.of(link)).validate(Set.of(UidLink.class)));
        assertEquals("Parent fields changed: project [folderId, parentMatterUid]", failure.getMessage());
    }

    @Test void aReviewDateMustBeARealDate() {
        for (String date : List.of("TBD", "2027-6-30", "2027-02-30"))
            for (String action : List.of("RESTRICT_ACCOUNTING", "DELETE_PERSONAL"))
                assertThrows(IllegalStateException.class,
                        () -> new DeletionPolicyRegistry(List.of(policy(List.of(), action, date))), date + " " + action);
        new DeletionPolicyRegistry(List.of(policy(List.of(), "RESTRICT_ACCOUNTING", "2027-06-30")));
    }

    @Test void unknownActionsAndUndatedAccountingRestrictionsAreRejected() {
        for (var bad : List.of(policy(List.of(), "DELETE_EVERYTHING", null), policy(List.of(), "RESTRICT_ACCOUNTING", null),
                policy(List.of(), "SPLIT_CONTENT_AND_ACCOUNTING", " ")))
            assertThrows(IllegalStateException.class, () -> new DeletionPolicyRegistry(List.of(bad)));
    }
}
