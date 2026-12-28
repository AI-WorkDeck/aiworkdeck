// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.model.entity.User;
import com.checkba.repository.ProjectFileRepository;
import com.checkba.repository.UserRepository;

import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The real file access rules for a lawyer account, on top of a test's (mocked) project membership. */
public final class TestFileAccess {
    private TestFileAccess() {}

    public static ProjectFileAccessService of(ProjectMemberService members) {
        User lawyer = new User();
        lawyer.setRole("LAWYER");
        UserRepository users = mock(UserRepository.class);
        when(users.findById(any())).thenReturn(Optional.of(lawyer));
        return new ProjectFileAccessService(members, users, mock(ProjectFileRepository.class));
    }
}
