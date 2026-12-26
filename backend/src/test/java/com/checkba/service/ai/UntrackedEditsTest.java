// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai;

import com.checkba.service.AppLanguageScope;
import com.checkba.service.telemetry.TelemetryService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/** dev-board#2839：电脑版编辑器开不了修订时不写、先问律师，并按答复办。 */
class UntrackedEditsTest {

    private static final List<String> LOCALES = List.of("ar-SA", "de-DE", "el-GR", "en-US", "es-ES", "fr-FR", "hi-IN",
            "id-ID", "it-IT", "ja-JP", "ko-KR", "ms-MY", "nl-NL", "pt-BR", "ru-RU", "th-TH", "tr-TR", "vi-VN", "zh-CN", "zh-TW");
    private static final String CONV = "conv-u";

    private final ObjectMapper json = new ObjectMapper();
    private EditorBridgeService bridge;
    /** 编辑器的下一次回执；同时记下最近一次下发的载荷。 */
    private Map<String, Object> receipt;
    private boolean ok;
    private JsonNode sent;

    @BeforeEach
    void setUp() {
        SseEmitterService sse = mock(SseEmitterService.class);
        bridge = new EditorBridgeService(sse, json, mock(TelemetryService.class));
        doAnswer(inv -> {
            sent = json.readTree(String.valueOf((Object) inv.getArgument(2)));
            bridge.completeEditorAction(sent.get("requestId").asText(), CONV, ok, receipt, ok ? null : "raw worker text");
            return null;
        }).when(sse).send(any(), any(), any());
        bridge.setCurrentConversationId(CONV);
        bridge.clearForNewRun(CONV);
    }

    private JsonNode edit(boolean success, Map<String, Object> data) throws Exception {
        ok = success;
        receipt = data;
        return json.readTree(bridge.executeEditorCommand("find_replace", Map.of("findText", "a", "replaceText", "b")));
    }

    private AskUserQuestion refuse(String fileId) throws Exception {
        JsonNode out = edit(false, Map.of("success", false, "code", "TRACKING_UNAVAILABLE", "fileId", fileId));
        assertEquals("TRACKING_UNAVAILABLE", out.get("code").asText());
        assertTrue(out.get("error").asText().contains("这一步没有写入"), out.toString());
        assertFalse(out.get("error").asText().contains("文档没有改动"), "前面的步骤可能已经改过：" + out);
        AskUserQuestion q = bridge.takeUntrackedQuestion(CONV);
        assertNotNull(q);
        return q;
    }

    private static String answer(AskUserQuestion q, String label) {
        return "<ask_user_answer id=\"" + q.id() + "\">\nQuestion: q\nSelected:\n- " + label + "\n</ask_user_answer>";
    }

    /** 新一轮：清本轮状态，再认答复（编排器里的顺序）。 */
    private String nextTurn(String message) {
        bridge.clearForNewRun(CONV);
        return bridge.applyUntrackedAnswer(CONV, message);
    }

    private String choiceSent(String fileId) throws Exception {
        edit(true, Map.of("success", true));
        JsonNode c = sent.path("untrackedChoices").path(fileId);
        return c.isMissingNode() ? null : c.asText();
    }

    @Test
    @DisplayName("拒写后问一次：三个选项、不给自由输入、读后即清；没拒写就没有问题")
    void asksOnceAfterARefusal() throws Exception {
        edit(true, Map.of("success", true));
        assertNull(bridge.takeUntrackedQuestion(CONV));
        assertFalse(sent.has("untrackedChoices"));
        AskUserQuestion q = refuse("7");
        assertTrue(q.id().startsWith("editor-track-"));
        assertTrue(q.question().contains("没有改动文档"), q.question());
        assertEquals(List.of("直接改", "只写批注", "不要动"), q.options().stream().map(AskUserQuestion.Option::label).toList());
        assertFalse(q.allowOther());
        assertNull(bridge.takeUntrackedQuestion(CONV));
    }

    @Test
    @DisplayName("「直接改」：告诉模型还没写、要重新调用；对这份文件一直有效，换一份文件要重新问")
    void directLastsForThatFileOnly() throws Exception {
        String note = nextTurn(answer(refuse("7"), "直接改"));
        assertTrue(note.contains("还没有写入"), note);
        assertEquals("direct", choiceSent("7"));
        assertNull(choiceSent("8"));
        bridge.cleanupAfterRun(CONV);
        assertNull(nextTurn("再改一处"));
        assertEquals("direct", choiceSent("7"));
    }

    @Test
    @DisplayName("「只写批注」「不要动」只管这一轮")
    void commentsAndStopLastOneTurn() throws Exception {
        assertTrue(nextTurn(answer(refuse("7"), "只写批注")).contains("正文不要改"));
        assertEquals("comments", choiceSent("7"));
        assertNull(nextTurn("再改一处"));
        assertNull(choiceSent("7"));
        String stop = nextTurn(answer(refuse("7"), "不要动"));
        assertTrue(stop.contains("没有写入") && stop.contains("前面已经做成的步骤照实说"), stop);
        assertFalse(stop.contains("告诉律师没有改动"), stop);
        assertEquals("stop", choiceSent("7"));
        JsonNode declined = edit(false, Map.of("success", false, "code", "TRACKING_DECLINED"));
        assertEquals("TRACKING_DECLINED", declined.get("code").asText());
        assertNull(bridge.takeUntrackedQuestion(CONV), "律师已经答过，不再问");
    }

    @Test
    @DisplayName("认不出的答复当「不要动」；别的问题、别的对话、重启前的问题都不算「直接改」")
    void nothingElseCountsAsDirect() throws Exception {
        nextTurn(answer(refuse("7"), "随便"));
        assertEquals("stop", choiceSent("7"));
        AskUserQuestion q = refuse("7");
        assertNull(nextTurn("直接改"));
        assertNull(nextTurn("<ask_user_answer id=\"track-abc\">\nSelected:\n- 直接改\n</ask_user_answer>"));
        assertNotNull(nextTurn("<ask_user_answer id=\"editor-track-gone\">\nSelected:\n- 直接改\n</ask_user_answer>"));
        assertNotNull(bridge.applyUntrackedAnswer("other-conv", answer(q, "直接改")));
        assertNull(choiceSent("7"));
    }

    @Test
    @DisplayName("20 种界面语言：问题能出，三个按钮的文字都认得回来，删表格的提示不为空")
    void everyLanguageRoundTrips() throws Exception {
        List<String> expected = List.of("direct", "comments", "stop");
        for (int i = 0; i < 3; i++) {
            for (String locale : LOCALES) {
                String file = locale + i;
                edit(false, Map.of("code", "TRACKING_UNAVAILABLE", "fileId", file));
                AskUserQuestion[] q = new AskUserQuestion[1];
                String[] table = new String[1];
                AppLanguageScope.run(locale, () -> {
                    q[0] = bridge.takeUntrackedQuestion(CONV);
                    table[0] = DestructiveConfirmation.question("x", "{\"axis\":\"row\",\"target\":\"2\"}", "id", "doc_table_delete", null).question();
                });
                assertEquals(3, q[0].options().size(), locale);
                assertTrue(table[0].contains("\n"), locale + table[0]);
                nextTurn(answer(q[0], q[0].options().get(i).label()));
                assertEquals(expected.get(i), choiceSent(file), locale);
            }
        }
    }

    @Test
    @DisplayName("删表格行、列的确认卡在点「执行」前写明不留修订、可以撤销；别的确认卡不带这句")
    void tableDeleteCardSaysItLeavesNoMark() {
        String q = DestructiveConfirmation.question("删除表格行列", "{\"axis\":\"row\",\"target\":\"2\"}", "id", "doc_table_delete", null).question();
        assertTrue(q.contains("不留修订痕迹") && q.contains("可以撤销"), q);
        assertFalse(DestructiveConfirmation.question("删除", "{}", "id", "move_to_trash", null).question().contains("修订"));
    }
}
