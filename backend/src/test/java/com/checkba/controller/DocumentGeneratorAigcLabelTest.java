// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.controller;

import com.checkba.service.aigc.AigcTestLabels;
import com.checkba.service.document.DocumentGeneratorSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/** dev-board#3049: the settings page explains the record only where files get one. */
class DocumentGeneratorAigcLabelTest {

    @Test
    void theExplanationIsShownOnTheMainlandDesktopOnly(@TempDir Path dir) {
        var controller = new DocumentGeneratorController(mock(DocumentGeneratorSettings.class), null);
        assertEquals(false, controller.getSettings().get("aigcLabel"));
        controller.setAigcLabelsForTest(AigcTestLabels.international(dir));
        assertEquals(false, controller.getSettings().get("aigcLabel"));
        controller.setAigcLabelsForTest(AigcTestLabels.mainland(dir, true));
        assertEquals(true, controller.getSettings().get("aigcLabel"));
        // files made earlier still carry the record after the user switched to an own key
        controller.setAigcLabelsForTest(AigcTestLabels.mainland(dir, false));
        assertEquals(true, controller.getSettings().get("aigcLabel"));
    }
}
