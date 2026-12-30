// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.config.DesktopMode;
import com.checkba.model.entity.Project;
import com.checkba.repository.ProjectRepository;
import com.checkba.service.account.AccountClosureText;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

/**
 * Whether a project still has an owner (dev-board#2715). When the owner has closed their account the project stays
 * readable and can be cleaned up, but nothing may be added or changed until someone takes it over. Looks only at the
 * owner, never at quota or billing: the case library runs with quota off and needs this just as much. The desktop
 * app is one person's own computer and is never held back.
 */
@Service
public class ProjectOwnershipGuard {
    /** Nobody can add to this project until it has an owner again. */
    public static final class OwnerlessProjectException extends IllegalArgumentException {
        public static final String REASON = "project_ownerless";

        OwnerlessProjectException() { super(AccountClosureText.get("projectWithoutOwner", java.util.Map.of())); }

        /** The persistence layer wraps whatever is thrown while it saves. */
        public static OwnerlessProjectException in(Throwable e) {
            for (int depth = 0; e != null && depth < 20; depth++, e = e.getCause()) {
                if (e instanceof OwnerlessProjectException found) return found;
            }
            return null;
        }
    }

    private final ProjectRepository projects;
    private final boolean desktop;

    public ProjectOwnershipGuard(ProjectRepository projects, Environment environment) {
        this.projects = projects;
        this.desktop = DesktopMode.isDesktop(environment);
    }

    public boolean hasActiveOwner(Long projectId) {
        return desktop || projectId == null || projects.countWithoutOwner(projectId) == 0;
    }

    /** True only for a decided closure; an owner who is merely missing is undecided and not ownerless. */
    public boolean isOwnerless(Long projectId) {
        return !desktop && projectId != null && Project.OWNER_OWNERLESS.equals(projects.readOwnerState(projectId));
    }

    /** For every way of adding or changing project content, including those that don't ask for a member's role. */
    public void requireWritable(Long projectId) {
        if (!hasActiveOwner(projectId)) throw new OwnerlessProjectException();
    }
}
