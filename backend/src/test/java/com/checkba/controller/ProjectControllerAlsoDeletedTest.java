// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.brand.BrandConfig;
import com.checkba.model.entity.Project;
import com.checkba.service.ProjectService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/** 删除确认框问：这个案卷有没有评估材料、腾讯会议逐字稿会一起删（dev-board#3020、#3032）。只有能删的人问得到。 */
class ProjectControllerAlsoDeletedTest {
    /** 数据目录跟着 user.home 走：换成用完即删的，不碰真实用户的，也不留给下一次运行。 */
    @TempDir Path home;
    private final String previousHome = System.getProperty("user.home");

    @BeforeEach void ownHome() { System.setProperty("user.home", home.toString()); }
    @AfterEach void restoreHome() { System.setProperty("user.home", previousHome); }

    @Test void theOwnerIsToldWhetherThereAreAssessments() throws Exception {
        long id = 930_201L;
        ProjectService projects = mock(ProjectService.class);
        Project p = new Project();
        p.setId(id);
        p.setUserId(1L);
        when(projects.getProject(id)).thenReturn(p);
        ProjectController controller = new ProjectController(projects, null, null, null);
        var meetings = mock(com.checkba.repository.TencentMeetingRecordRepository.class);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "tencentMeetings", meetings);
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession("owner")).thenReturn(1L);
            auth.when(() -> AuthController.getUserIdFromSession("colleague")).thenReturn(2L);
            assertEquals(Map.of("code", 0, "data", Map.of("assessments", false, "transcripts", false)), controller.alsoDeleted(id, "owner"));
            Files.createDirectories(BrandConfig.get().dataDir().resolve("plugin-data/dpia-workbench/u1/p" + id));
            when(meetings.existsByProjectId(id)).thenReturn(true);
            assertEquals(Map.of("code", 0, "data", Map.of("assessments", true, "transcripts", true)), controller.alsoDeleted(id, "owner"));
            assertThrows(IllegalArgumentException.class, () -> controller.alsoDeleted(id, "colleague"));
            assertThrows(IllegalArgumentException.class, () -> controller.alsoDeleted(id, "nobody"));
        }
    }
}
