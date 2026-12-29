// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.entity.User;
import com.checkba.repository.UserRepository;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProjectCreationPolicyTest {

    private static User user(Long id, String role) {
        User u = new User();
        u.setId(id);
        u.setRole(role);
        return u;
    }

    @Test
    void allowsStandardCreatorRolesAndDoesNotDependOnUnrelatedProjectMemberships() {
        UserRepository repo = mock(UserRepository.class);
        when(repo.findById(1L)).thenReturn(Optional.of(user(1L, "USER")));
        when(repo.findById(2L)).thenReturn(Optional.of(user(2L, "ADMIN")));
        when(repo.findById(3L)).thenReturn(Optional.of(user(3L, "LAWYER")));
        when(repo.findById(4L)).thenReturn(Optional.of(user(4L, "PARTNER")));

        ProjectCreationPolicy policy = new ProjectCreationPolicy(repo, false);
        assertDoesNotThrow(() -> policy.assertAllowed(1L));
        assertDoesNotThrow(() -> policy.assertAllowed(2L));
        assertDoesNotThrow(() -> policy.assertAllowed(3L));
        assertDoesNotThrow(() -> policy.assertAllowed(4L));
    }

    @Test
    void blocksClientReadOnlyGuestUnknownAndWorkspaceDisabledAccounts() {
        UserRepository repo = mock(UserRepository.class);
        when(repo.findById(10L)).thenReturn(Optional.of(user(10L, "CLIENT")));
        when(repo.findById(11L)).thenReturn(Optional.of(user(11L, "CLIENT_VIEWER")));
        when(repo.findById(12L)).thenReturn(Optional.of(user(12L, "READ_ONLY")));
        when(repo.findById(13L)).thenReturn(Optional.of(user(13L, "GUEST")));
        when(repo.findById(14L)).thenReturn(Optional.of(user(14L, "   ")));
        when(repo.findById(99L)).thenReturn(Optional.empty());
        when(repo.findById(1L)).thenReturn(Optional.of(user(1L, "USER")));

        ProjectCreationPolicy policy = new ProjectCreationPolicy(repo, false);
        for (Long deniedId : new Long[]{null, 10L, 11L, 12L, 13L, 14L, 99L}) {
            assertThrows(ProjectCreationPolicy.ProjectCreationForbiddenException.class,
                    () -> policy.assertAllowed(deniedId), "expected forbidden for userId=" + deniedId);
        }

        // assertRoleAllowedIfPresent blocks existing CLIENT / READ_ONLY accounts too
        assertThrows(ProjectCreationPolicy.ProjectCreationForbiddenException.class,
                () -> policy.assertRoleAllowedIfPresent(10L));
        assertThrows(ProjectCreationPolicy.ProjectCreationForbiddenException.class,
                () -> policy.assertRoleAllowedIfPresent(12L));

        // Workspace/tenant-level disable blocks all users
        ProjectCreationPolicy disabled = new ProjectCreationPolicy(repo, true);
        assertThrows(ProjectCreationPolicy.ProjectCreationForbiddenException.class,
                () -> disabled.assertAllowed(1L));
        assertThrows(ProjectCreationPolicy.ProjectCreationForbiddenException.class,
                () -> disabled.assertRoleAllowedIfPresent(1L));
    }
}
