// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the chat is told when an AI PPT run ends (dev-board: image failure UI, partial decks). */
class PptOutcomeTest {

    private static final String OUTDATED = "PPT 组件版本过旧，请到设置 › 组件管理更新";

    private static String successText(PptxServiceClient.PptxGenerationResult r) {
        return PptOutcome.partialHeader(r) + (r.getMissingPages().isEmpty() ? "PPTX 生成成功！\n" : "")
                + "- 文件名: 汇报.pptx\n- 页数: " + r.getPagesCount() + "\n- 文件 ID: 42\n- 存放位置: 项目根目录\n";
    }

    private static PptxServiceClient.PptxGenerationResult result(int planned, int inFile, List<Integer> missing) {
        var r = new PptxServiceClient.PptxGenerationResult();
        r.setPlannedPages(planned);
        r.setPagesCount(inFile);
        r.setMissingPages(missing);
        return r;
    }

    @Test
    void partialDeckIsNotReportedAsSuccessAndListsTheMissingPages() {
        String text = successText(result(5, 2, List.of(1, 2, 5)));
        assertFalse(text.startsWith("PPTX 生成成功"), text);
        assertTrue(text.contains("计划 5 页，其中 3 页没做出来（第 1、2、5 页），文件里实际 2 页"), text);
        Map<String, Object> p = PptOutcome.payload(text, OUTDATED);
        assertEquals("partial", p.get("status"));
        assertNull(p.get("code"));
        assertEquals(5, p.get("plannedPages"));
        assertEquals(2, p.get("slideCount"));
        assertEquals(List.of(1, 2, 5), p.get("missingPages"));
        assertEquals(42L, p.get("fileId"));
        assertEquals("汇报.pptx", p.get("fileName"));
    }

    /** The page list could not be read but the file has fewer slides than planned: still partial, never success. */
    @Test
    void fewerSlidesThanPlannedWithoutAPageListIsPartial() {
        var r = result(6, 4, List.of());
        r.setMissingUnknown(2);
        String text = successText(r);
        assertFalse(text.startsWith("PPTX 生成成功"), text);
        assertTrue(text.contains("计划 6 页，其中 2 页没做出来，文件里实际 4 页"), text);
        Map<String, Object> p = PptOutcome.payload(text, OUTDATED);
        assertEquals("partial", p.get("status"));
        assertEquals(6, p.get("plannedPages"));
        assertEquals(4, p.get("slideCount"));
        assertEquals(List.of(), p.get("missingPages"));
    }

    /** The history line for a partial deck follows the app language (the tool text stays as the model reads it). */
    @Test
    void partialHistoryLineIsLocalised() {
        String text = successText(result(5, 2, List.of(1, 2, 5)));
        assertEquals("5 页里有 3 页没做出来：第 1、2、5 页。文件已保存，现在共 2 页；可以只重新生成缺的页。",
                PptOutcome.partialDisplay(text));
        String en = com.checkba.service.AppLanguageScope.call("en-US", () -> PptOutcome.partialDisplay(text));
        assertEquals("3 of 5 slides could not be made (slide numbers: 1, 2, 5). The file was saved with 2 slides;"
                + " you can regenerate only the missing ones.", en);
    }

    @Test
    void fullDeckIsASuccessWithTheSlideCountFromTheFile() {
        String text = successText(result(6, 6, List.of()));
        assertTrue(text.startsWith("PPTX 生成成功"));
        Map<String, Object> p = PptOutcome.payload(text, OUTDATED);
        assertEquals("succeeded", p.get("status"));
        assertEquals(6, p.get("slideCount"));
        assertEquals(List.of(), p.get("missingPages"));
    }

    /** #2649: a deck saved under a free name links to that name, not the requested one. */
    @Test
    void renamedDeckLinksToTheSavedName() {
        String text = "PPTX 生成成功！\n- 文件名: 尽调汇报 (1).pptx\n- 页数: 6\n- 文件 ID: 43\n"
                + com.checkba.service.ai.tools.PptxTools.RENAMED_LINE + "“尽调汇报.pptx”这个名字已被占用，这次存成了“尽调汇报 (1).pptx”。\n";
        Map<String, Object> p = PptOutcome.payload(text, OUTDATED);
        assertEquals("succeeded", p.get("status"));
        assertEquals("尽调汇报 (1).pptx", p.get("fileName"));
        assertEquals(43L, p.get("fileId"));
    }

    @Test
    void failuresCarryAPlainReasonCode() {
        assertEquals("IMAGES_BUSY", code("错误：PPTX 生成失败: " + PptxServiceClient.imageFailure("busy", null)));
        assertEquals("IMAGE_MODEL_UNAVAILABLE", code("错误：PPTX 生成失败: " + PptxServiceClient.imageFailure("model_unavailable", null)));
        assertEquals("ACCOUNT", code("错误：PPTX 生成失败: " + PptxServiceClient.imageFailure("account", null)));
        assertEquals("IMAGES_FAILED", code("错误：PPTX 生成失败: " + PptxServiceClient.imageFailure(null, null)));
        assertEquals("IMAGES_FAILED", code("错误：PPTX 生成失败: Image generation failed"), "an older pack gives no kind");
        assertEquals("TEXT_FAILED", code("错误：PPTX 生成失败: Description generation failed"));
        assertEquals("TEXT_FAILED", code("错误：PPTX 生成过程中出错: Failed to generate outline: {}"));
        assertEquals("SERVICE_UNAVAILABLE", code("错误：PPTX 生成服务当前不可用（本机的 PPT 服务组件没有就绪）。"));
        assertEquals("COMPONENT_OUTDATED", code(PptOutcome.notStarted("ai-ppt-component", OUTDATED)));
        assertEquals("SERVICE_UNAVAILABLE", code(PptOutcome.notStarted("ai-ppt-component", "组件没有响应")));
        assertEquals("NOT_CONFIGURED", code(PptOutcome.notStarted("ai-ppt", "AI PPT 需要 OpenRouter 的 API Key")));
        assertEquals("SAVE_FAILED", code("错误：PPT 已生成，但没能存进项目文件夹，已有的文件没有改动。请换一个文件名重新生成。"));
        assertEquals("SAVE_FAILED", code("错误：PPT 已生成，但目标文件夹已不在项目里，没有存进项目。请换一个文件夹重新生成。"));
        assertEquals("SAVE_FAILED", code("Error: The presentation was generated but could not be saved to the project folder."));
        assertEquals("SAVE_FAILED", code("错误：PPTX 已生成但注册到数据库失败。\n- 文件名: a.pptx"));
        assertEquals("UNKNOWN", code("错误：PPTX 生成过程中出错: boom"));
        Map<String, Object> p = PptOutcome.payload("错误：PPTX 生成失败: Image generation failed", OUTDATED);
        assertEquals("failed", p.get("status"));
        assertNull(p.get("fileId"), "no file card for a failed run");
        assertNull(p.get("slideCount"));
    }

    private static String code(String outcome) {
        return (String) PptOutcome.payload(outcome, OUTDATED).get("code");
    }

    @Test
    void missingPagesFollowTheOutlineOrderNotTheListOrder() {
        JSONObject project = JSONUtil.parseObj("{\"pages\":["
                + "{\"page_id\":\"c\",\"order_index\":2,\"generated_image_url\":\"/files/p/pages/c.png\"},"
                + "{\"page_id\":\"a\",\"order_index\":0,\"generated_image_url\":null},"
                + "{\"page_id\":\"e\",\"order_index\":4,\"generated_image_url\":null},"
                + "{\"page_id\":\"b\",\"order_index\":1,\"generated_image_url\":null},"
                + "{\"page_id\":\"d\",\"order_index\":3,\"generated_image_url\":\"/files/p/pages/d.png\"}]}");
        assertEquals(List.of(1, 2, 5), PptxServiceClient.missingPages(project));
        assertEquals(List.of("a", "b", "e"), PptxServiceClient.missingPageIds(project), "only these are drawn again");
    }

    @Test
    void zeroSucceededAndMainFailureKindAreReadFromTheTask() {
        JSONObject task = JSONUtil.parseObj("{\"status\":\"COMPLETED\",\"progress\":{\"total\":5,\"completed\":0,"
                + "\"failed\":5,\"failure_kinds\":{\"busy\":4,\"other\":1}}}");
        assertTrue(PptxServiceClient.noneSucceeded(task));
        assertEquals("busy", PptxServiceClient.mainFailureKind(task));
        JSONObject partial = JSONUtil.parseObj("{\"status\":\"COMPLETED\",\"progress\":{\"total\":5,\"completed\":2,\"failed\":3}}");
        assertFalse(PptxServiceClient.noneSucceeded(partial));
        assertNull(PptxServiceClient.mainFailureKind(partial), "older packs report no kinds");
    }

    @Test
    void slideCountIsTakenFromTheFile(@TempDir Path dir) throws Exception {
        Path deck = dir.resolve("deck.pptx");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(deck))) {
            for (String name : List.of("[Content_Types].xml", "ppt/presentation.xml", "ppt/slides/slide1.xml",
                    "ppt/slides/slide2.xml", "ppt/slides/_rels/slide1.xml.rels", "ppt/slideLayouts/slideLayout1.xml")) {
                zip.putNextEntry(new ZipEntry(name));
                zip.write("<x/>".getBytes());
                zip.closeEntry();
            }
        }
        assertEquals(2, PptxServiceClient.countSlides(deck));
        assertEquals(-1, PptxServiceClient.countSlides(dir.resolve("missing.pptx")));
    }
}
