// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.controller;

import com.checkba.service.ai.PptxServiceClient;
import com.checkba.service.pack.LocalServiceStarter;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.ObjectProvider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/** dev-board#2226: the desktop stops an idle service only when this endpoint says it is not in use. */
class PackControllerInUseTest {

    @Test
    @SuppressWarnings("unchecked")
    void eachComponentReportsItsOwnWork() {
        PptxServiceClient pptx = mock(PptxServiceClient.class);
        ObjectProvider<PptxServiceClient> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(pptx);
        LocalServiceStarter starter = new LocalServiceStarter("", "");
        PackController controller = new PackController(null, null, null, null, null, null, null, provider, starter);
        try (MockedStatic<AuthController> auth = mockStatic(AuthController.class)) {
            auth.when(() -> AuthController.getUserIdFromSession(any())).thenReturn(1L);
            for (String pack : new String[] {"pptx-runtime", "mineru-runtime", "kokoro-runtime", "asr-runtime", "other"}) {
                assertInUse(controller, pack, false);
            }
            when(pptx.inUse()).thenReturn(true);
            assertInUse(controller, "pptx-runtime", true);
            assertInUse(controller, "mineru-runtime", true);
            assertInUse(controller, "asr-runtime", false);
            try (var lease = starter.use("asr-service")) {
                assertInUse(controller, "asr-runtime", true);
                assertInUse(controller, "kokoro-runtime", false);
            }
            try (var lease = starter.use("kokoro-service")) {
                assertInUse(controller, "kokoro-runtime", true);
            }
            assertInUse(controller, "kokoro-runtime", false);
        }
    }

    private static void assertInUse(PackController controller, String pack, boolean expected) {
        assertEquals(expected, controller.inUse(pack, "s").getBody().get("inUse"), pack);
    }
}
