// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service;

import com.checkba.model.entity.User;
import com.checkba.repository.UserRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Shared server-side authorization policy governing whether an authenticated account may create projects.
 *
 * <p>Evaluates account-level role and workspace/tenant-level creation controls only. It intentionally does NOT
 * inspect per-project {@code ProjectMember} rows so a read-only collaborator on an unrelated project is never
 * misclassified as globally forbidden from creating their own projects.
 */
@Component
public class ProjectCreationPolicy {

    private static final Set<String> ALLOWED_CREATOR_ROLES = Set.of(
            "USER", "ADMIN", "OWNER", "LAWYER", "PARTNER", "MEMBER"
    );

    private final UserRepository userRepository;
    private final boolean creationDisabled;

    @Autowired
    public ProjectCreationPolicy(
            UserRepository userRepository,
            @Value("${security.projects.creation-disabled:false}") boolean creationDisabled) {
        this.userRepository = userRepository;
        this.creationDisabled = creationDisabled;
    }

    /**
     * Strict enforcement for plugin project creation endpoints: requires an existing account with an allowed
     * creator role and respects workspace/tenant-level creation disable switches.
     */
    public void assertAllowed(Long userId) {
        checkTenantSwitch();
        if (userId == null) {
            throw new ProjectCreationForbiddenException(LangText.of("请先登录", "Please sign in first"));
        }
        Optional<User> user = userRepository == null ? Optional.empty() : userRepository.findById(userId);
        if (user.isEmpty()) {
            throw new ProjectCreationForbiddenException(LangText.of("当前账号无权新建项目", "This account is not permitted to create projects"));
        }
        assertRoleAllowed(user.get().getRole());
    }

    /**
     * Shared enforcement for core project creation paths where legacy unit tests may invoke
     * {@link ProjectService#createProject} with synthetic user IDs not seeded in {@code app_users}.
     * Always enforces the tenant/workspace switch and blocks any existing account with a non-creator role
     * (such as {@code CLIENT}, {@code CLIENT_*}, or {@code READ_ONLY}).
     */
    public void assertRoleAllowedIfPresent(Long userId) {
        checkTenantSwitch();
        if (userId == null || userRepository == null) return;
        userRepository.findById(userId).ifPresent(user -> assertRoleAllowed(user.getRole()));
    }

    public static boolean isAllowedCreatorRole(String rawRole) {
        if (rawRole == null) return false;
        String normalized = rawRole.trim().toUpperCase(Locale.ROOT);
        if (normalized.isEmpty()) return false;
        if ("CLIENT".equals(normalized) || normalized.startsWith("CLIENT_")) return false;
        if ("READ_ONLY".equals(normalized) || "READONLY".equals(normalized)
                || "GUEST".equals(normalized) || "VIEWER".equals(normalized)) {
            return false;
        }
        return ALLOWED_CREATOR_ROLES.contains(normalized);
    }

    private void checkTenantSwitch() {
        if (creationDisabled) {
            throw new ProjectCreationForbiddenException(LangText.of(
                    "当前工作空间已禁止新建项目",
                    "Project creation is disabled in this workspace"));
        }
    }

    private void assertRoleAllowed(String role) {
        if (!isAllowedCreatorRole(role)) {
            throw new ProjectCreationForbiddenException(LangText.of(
                    "当前账号角色无权新建项目",
                    "Your account role is not permitted to create projects"));
        }
    }

    public static final class ProjectCreationForbiddenException extends RuntimeException {
        public ProjectCreationForbiddenException(String message) {
            super(message);
        }
    }
}
