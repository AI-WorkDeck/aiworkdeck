// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.service.AppLanguageScope;
import com.checkba.service.ai.PptxServiceClient.PptxGenerationResult;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * dev-board#2886: a picture deck the user chose must not be reported as a failed editable export, and the
 * edition text follows the UI language.
 */
class PptxToolsImageOnlyReplyTest {

    private static PptxGenerationResult imageOnlyChosen() {
        PptxGenerationResult r = new PptxGenerationResult();
        r.setEditable(false);
        return r;
    }

    private static PptxGenerationResult editableFailed(String kind, String detail) {
        PptxGenerationResult r = new PptxGenerationResult();
        r.setEditableRequested(true);
        r.setEditable(false);
        r.editableFellBack(kind, detail);
        return r;
    }

    private static String inLanguage(String lang, java.util.function.Supplier<String> body) {
        AtomicReference<String> out = new AtomicReference<>();
        AppLanguageScope.run(lang, () -> out.set(body.get()));
        return out.get();
    }

    private static boolean hasCjk(String s) {
        return s.codePoints().anyMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN);
    }

    @Test
    void chosenPictureDeckIsDescribedPlainlyWithoutAFailure() {
        String note = inLanguage("zh-CN", () -> PptxTools.editionNote(imageOnlyChosen()));
        assertTrue(note.contains("纯图片版"), note);
        assertFalse(note.contains("未成功"), note);
        assertFalse(note.contains("没有成功"), note);
        assertFalse(note.contains("失败"), note);
    }

    @Test
    void requestedEditableThatFailedStillSaysSoWithTheReason() {
        String note = inLanguage("zh-CN",
                () -> PptxTools.editionNote(editableFailed("task_failed", "render timeout on page 3")));
        assertTrue(note.contains("没有成功"), note);
        assertTrue(note.contains("render timeout on page 3"), note);
    }

    @Test
    void englishUiGetsEnglishForBothOutcomes() {
        String chosen = inLanguage("en-US", () -> PptxTools.editionNote(imageOnlyChosen())
                + PptxTools.editionLabel(imageOnlyChosen()));
        assertFalse(hasCjk(chosen), chosen);
        assertTrue(chosen.contains("Picture deck"), chosen);
        assertFalse(chosen.toLowerCase().contains("fail"), chosen);
        assertFalse(chosen.contains("did not succeed"), chosen);

        String failed = inLanguage("en-US", () -> PptxTools.editionNote(editableFailed("no_download", null)));
        assertFalse(hasCjk(failed), failed);
        assertTrue(failed.contains("did not succeed"), failed);
        assertTrue(failed.contains("returned no file"), failed);
    }

    @Test
    void editableDeckSaysItIsEditable() {
        PptxGenerationResult r = new PptxGenerationResult();
        r.setEditableRequested(true);
        r.setEditable(true);
        assertTrue(inLanguage("zh-CN", () -> PptxTools.editionNote(r)).contains("可编辑版本已生成"));
    }

    @Test
    void failureDetailIsTrimmedAndCapped() {
        PptxGenerationResult r = editableFailed("task_failed", "x".repeat(300));
        assertEquals(201, r.getEditableFailureDetail().length());
        assertTrue(r.getEditableFailureDetail().endsWith("…"));
        PptxGenerationResult blank = editableFailed("task_failed", "   ");
        assertEquals(null, blank.getEditableFailureDetail());
        assertTrue(inLanguage("zh-CN", () -> PptxTools.editionNote(blank)).contains("导出任务失败或超时"));
    }
}
