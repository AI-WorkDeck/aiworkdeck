// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import java.util.HashSet;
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
        assertTrue(registry.policies().size() >= 169);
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
}
