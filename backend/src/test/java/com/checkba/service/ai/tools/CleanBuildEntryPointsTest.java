// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.PptxServiceClient;
import com.checkba.service.pack.BuildProfile;
import com.checkba.service.pack.NativePackService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * Clean Enterprise Build (dev-board#1941, A3 b1): the pptx tools that CleanBuildGatingTest does not cover
 * (outline create/refine, inspect, project pages, and the generate path behind /api/agent/ppt/generate) say
 * "not included in this edition" and never touch the pptx service, instead of "retry later" or a raw
 * connection error.
 */
class CleanBuildEntryPointsTest {

    @BeforeEach
    void cleanProfile() { System.setProperty(BuildProfile.PROPERTY, "clean"); }

    @AfterEach
    void standardProfile() { System.clearProperty(BuildProfile.PROPERTY); }

    private static void assertNotIncluded(String out) {
        assertTrue(out.contains("不包含在本版本"), out);
        assertFalse(out.contains("稍后重试") || out.contains("确认下载") || out.startsWith("错误") || out.startsWith("Error"), out);
    }

    @Test
    @DisplayName("pptx_outline, pptx_inspect_format, pptx_get_project_pages and the /api/agent/ppt/generate path say 'not included' without calling the service")
    void everyPptxEntryPointSaysNotIncluded() {
        PptxServiceClient client = mock(PptxServiceClient.class);
        EditorBridgeService bridge = mock(EditorBridgeService.class);
        NativePackService packs = mock(NativePackService.class);
        PptxTools tools = new PptxTools(client, null, null, bridge, null, null, null, null, null, null, packs);

        assertNotIncluded(tools.pptx_outline("create", "季度汇报", "zh", null, null));
        assertNotIncluded(tools.pptx_outline("refine", null, "zh", "proj-1", "加一页"));
        assertNotIncluded(tools.pptx_inspect_format(5L, null));
        assertNotIncluded(tools.pptx_get_project_pages("proj-1"));
        assertNotIncluded(tools.performPptGenerationWithProgress("季度汇报", 3L, null, "汇报", null, "zh", null, "conv-1", 1L, true));

        verifyNoInteractions(client, bridge, packs);
    }

    @Test
    @DisplayName("standard build: no 'not included' notice")
    void standardBuildHasNoNotice() {
        System.clearProperty(BuildProfile.PROPERTY);
        if (System.getenv(BuildProfile.ENV) != null) return;
        assertNull(PptxTools.notIncludedInThisEdition());
    }
}
