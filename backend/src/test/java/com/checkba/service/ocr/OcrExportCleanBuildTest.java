// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ocr;

import cn.hutool.json.JSONObject;
import com.checkba.service.OcrService;
import com.checkba.service.ai.PdfEditService;
import com.checkba.service.ai.PptxServiceClient;
import com.checkba.service.pack.BuildProfile;
import com.checkba.service.pack.ModelPresence;
import com.checkba.service.pack.NativePackService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Clean Enterprise Build: explorer OCR keeps its local engine without pptx-runtime (dev-board#1941). */
class OcrExportCleanBuildTest {

    @AfterEach
    void standardProfile() {
        System.clearProperty(BuildProfile.PROPERTY);
    }

    private static OcrExportService service(PptxServiceClient pptx, NativePackService packs, ModelPresence models) {
        return new OcrExportService(mock(OcrService.class), pptx, packs, models, mock(PdfEditService.class), mock(OcrResultCache.class));
    }

    @Test
    @DisplayName("local OCR is ready with mineru alone in the clean build, but needs pptx-runtime too in the standard build")
    void readinessRule() {
        NativePackService packs = mock(NativePackService.class);
        ModelPresence models = mock(ModelPresence.class);
        when(packs.isReady("mineru-runtime")).thenReturn(true);
        when(packs.isReady("pptx-runtime")).thenReturn(false);
        when(models.installed("mineru-models")).thenReturn(true);
        OcrExportService svc = service(mock(PptxServiceClient.class), packs, models);

        System.setProperty(BuildProfile.PROPERTY, "clean");
        assertTrue(svc.localReady());
        System.clearProperty(BuildProfile.PROPERTY);
        if (System.getenv(BuildProfile.ENV) == null) assertFalse(svc.localReady());
    }

    @Test
    @DisplayName("local() asks the OCR service health, not pptx-service health, and returns the markdown")
    void localUsesTheOcrHealthProbe() throws Exception {
        PptxServiceClient pptx = mock(PptxServiceClient.class);
        when(pptx.isLocalOcrHealthy()).thenReturn(true);
        when(pptx.ocrPdfLocal(anyString(), anyBoolean())).thenReturn(new JSONObject().set("markdown", "# 正文"));
        OcrResultCache cache = mock(OcrResultCache.class);
        OcrExportService svc = new OcrExportService(mock(OcrService.class), pptx, mock(NativePackService.class),
                mock(ModelPresence.class), mock(PdfEditService.class), cache);

        var result = svc.local(7L, new byte[]{1}, new byte[]{2}, false);

        assertEquals("# 正文", result.markdown());
        verify(pptx, never()).isHealthy();
    }
}
