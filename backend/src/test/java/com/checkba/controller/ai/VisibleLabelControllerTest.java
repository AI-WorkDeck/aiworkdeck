// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller.ai;

import com.checkba.controller.AuthController;
import com.checkba.service.ProjectMemberService;
import com.checkba.service.aigc.VisibleLabelFiles;
import com.checkba.service.aigc.VisibleLabelService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Who may see and change the label on the files the AI made (dev-board#3062). */
class VisibleLabelControllerTest {

    private final VisibleLabelFiles files = mock(VisibleLabelFiles.class);
    private final ProjectMemberService members = mock(ProjectMemberService.class);
    private final VisibleLabelController controller = new VisibleLabelController(mock(VisibleLabelService.class), files, members);

    private int look() { return controller.made(1L, "s").getStatusCode().value(); }

    private int remove() {
        return controller.removeFromMade(new VisibleLabelController.Files(1L, Set.of(5L)), "s").getStatusCode().value();
    }

    @Test
    @DisplayName("看要读权限，去掉要写权限；客户和未登录都不行")
    void onlyMembersOfTheProject() {
        try (var auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(null);
            assertEquals(List.of(401, 401), List.of(look(), remove()));
            auth.when(() -> AuthController.getUserIdFromSession("s")).thenReturn(7L);
            assertEquals(List.of(403, 403), List.of(look(), remove()));

            when(members.hasReadPermission(1L, 7L)).thenReturn(true);
            assertEquals(List.of(200, 403), List.of(look(), remove()));
            verify(files, never()).remove(any(), any(), any());

            when(members.hasWritePermission(1L, 7L)).thenReturn(true);
            when(files.remove(1L, Set.of(5L), 7L)).thenReturn(List.of(5L));
            assertEquals(Map.of("files", List.of(5L)), controller.removeFromMade(new VisibleLabelController.Files(1L, Set.of(5L)), "s").getBody());

            when(members.isClient(1L, 7L)).thenReturn(true);
            assertEquals(List.of(403, 403), List.of(look(), remove()));
            assertEquals(403, controller.removeFromMade(new VisibleLabelController.Files(null, null), "s").getStatusCode().value());
        }
    }
}
