// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.OfficeBridgeService;
import com.checkba.service.ai.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** office_add_comments / doc_add_comments：一次给出整批，逐条写入（dev-board#2826）。 */
class CommentBatchTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    /** 收到的命令，按顺序：命令名 + 参数。 */
    private final List<Map.Entry<String, Map<String, Object>>> sent = new ArrayList<>();
    private Boolean cancelled = false;
    /** Word 文档里各段原文出现的次数，缺省 1。 */
    private final Map<Object, Integer> occurrences = new java.util.HashMap<>();

    @AfterEach
    void clear() {
        ToolContextHolder.clear();
    }

    private void cancellable() {
        ToolContextHolder.set(new ToolContext(1L, "c", 1L, null, List.of(), null, null, null, () -> cancelled,
                null, null, null, null, null));
    }

    /** 旧版插件：只认 search 与单条命令 add_comment，别的一律报「不支持」。 */
    private OfficeEditTools office(Map<String, String> replies) {
        OfficeBridgeService bridge = mock(OfficeBridgeService.class);
        when(bridge.executeOfficeCommand(anyString(), anyString(), anyMap())).thenAnswer(call -> {
            Map<String, Object> args = call.getArgument(2);
            if ("search".equals(call.getArgument(1))) return "{\"count\":" + occurrences.getOrDefault(args.get("query"), 1) + "}";
            sent.add(Map.entry(call.getArgument(1), args));
            if (!"add_comment".equals(call.getArgument(1))) return "{\"error\":\"不支持的命令\"}";
            return replies.getOrDefault(String.valueOf(args.get("anchorText")), "{\"commented\":true}");
        });
        return new OfficeEditTools(bridge, JSON, null, null, null, null, null);
    }

    private DocumentEditTools desktop(Map<String, Integer> occurrences) {
        EditorBridgeService bridge = mock(EditorBridgeService.class);
        when(bridge.executeEditorCommand(anyString(), any())).thenAnswer(call -> {
            Map<String, Object> args = call.getArgument(1);
            sent.add(Map.entry(call.getArgument(0), args));
            if (!"find_text_locations".equals(call.getArgument(0))) return "{\"success\":true}";
            int n = occurrences.getOrDefault(String.valueOf(args.get("keyword")), 0);
            List<Map<String, Object>> matches = new ArrayList<>();
            for (int i = 0; i < n; i++) matches.add(Map.of("matchIndex", i, "anchorId", args.get("keyword") + "#" + i));
            return JSON.writeValueAsString(Map.of("success", true, "count", n, "matches", matches));
        });
        return new DocumentEditTools(null, null, bridge, null, null, null, null, null);
    }

    private static String batch(String... anchorAndComment) throws Exception {
        List<Map<String, String>> items = new ArrayList<>();
        for (int i = 0; i < anchorAndComment.length; i += 2) {
            Map<String, String> item = new LinkedHashMap<>();
            item.put("anchorText", anchorAndComment[i]);
            item.put("comment", anchorAndComment[i + 1]);
            items.add(item);
        }
        return JSON.writeValueAsString(items);
    }

    private static boolean success(String output) {
        return new ToolRegistry.ToolResult(output, null, true).success();
    }

    @Test
    @DisplayName("一条失败不影响其余，回执说明是哪一条；旧版插件只收到它认识的单条命令")
    void oneFailureKeepsTheOthers() throws Exception {
        String out = office(Map.of("乙", "{\"error\":\"没有找到\"}"))
                .office_add_comments("c", batch("甲", "一", "乙", "二", "丙", "三"));

        JsonNode r = JSON.readTree(out);
        assertEquals(2, r.path("added").asInt());
        assertEquals(1, r.path("failed").size());
        assertEquals(2, r.path("failed").get(0).path("index").asInt());
        assertEquals("没有找到", r.path("failed").get(0).path("error").asText());
        assertTrue(success(out));
        assertEquals(List.of("add_comment", "add_comment", "add_comment"), sent.stream().map(Map.Entry::getKey).toList());
        assertEquals(Map.of("anchorText", "丙", "comment", "三"), sent.get(2).getValue());
    }

    @Test
    @DisplayName("过长又读不到正文的原文、空批注只算这一条失败，不下发")
    void invalidItemsFailAlone() throws Exception {
        JsonNode r = JSON.readTree(office(Map.of()).office_add_comments("c", batch("长".repeat(256), "一", "乙", " ", "丙", "三")));
        assertEquals(1, r.path("added").asInt());
        assertEquals(2, r.path("failed").size());
        assertEquals(1, sent.stream().filter(e -> "add_comment".equals(e.getKey())).count());
    }

    @Test
    @DisplayName("中途停止：已写的保留，后面的不再写")
    void stopLeavesCompleteCommentsOnly() throws Exception {
        cancellable();
        OfficeBridgeService bridge = mock(OfficeBridgeService.class);
        when(bridge.executeOfficeCommand(anyString(), anyString(), anyMap())).thenAnswer(call -> {
            if ("search".equals(call.getArgument(1))) return "{\"count\":1}";
            sent.add(Map.entry(call.getArgument(1), call.getArgument(2)));
            if (sent.size() == 2) cancelled = true;
            return "{\"commented\":true}";
        });
        JsonNode r = JSON.readTree(new OfficeEditTools(bridge, JSON, null, null, null, null, null)
                .office_add_comments("c", batch("甲", "一", "乙", "二", "丙", "三", "丁", "四")));
        assertEquals(2, sent.size());
        assertEquals(2, r.path("added").asInt());
        assertEquals("3-4", r.path("notWritten").asText());
    }

    @Test
    @DisplayName("窗口没有回应：不再逐条干等，回执说明哪些没写")
    void timeoutEndsTheBatch() throws Exception {
        String out = office(Map.of("乙", "{\"error\":\"" + OfficeBridgeService.TIMEOUT_PREFIX + "：可能已经写入\"}"))
                .office_add_comments("c", batch("甲", "一", "乙", "二", "丙", "三"));
        JsonNode r = JSON.readTree(out);
        assertEquals(2, sent.size());
        assertEquals("3-3", r.path("notWritten").asText());
        // 可能已经写入的那一条不许出现在「请重发」的 failed 里
        assertEquals(0, r.path("failed").size());
        assertEquals(2, r.path("unknown").asInt());
        assertTrue(r.path("outcomeUnknown").asBoolean());
    }

    @Test
    @DisplayName("找位置时窗口没有回应：这一条没有发出过，算没写，不说「可能已经写入」")
    void timeoutBeforeSendingIsNotAPossibleWrite() throws Exception {
        for (String silent : List.of("search", "get_text")) {
            sent.clear();
            OfficeBridgeService bridge = mock(OfficeBridgeService.class);
            when(bridge.executeOfficeCommand(anyString(), anyString(), anyMap())).thenAnswer(call -> {
                String command = call.getArgument(1);
                Map<String, Object> args = call.getArgument(2);
                if (command.equals(silent) && (silent.equals("get_text") || "乙".equals(args.get("query")))) {
                    return "{\"error\":\"" + OfficeBridgeService.TIMEOUT_PREFIX + "\"}";
                }
                if ("search".equals(command)) return "{\"count\":" + ("乙".equals(args.get("query")) ? 0 : 1) + "}";
                sent.add(Map.entry(command, args));
                return "{\"commented\":true}";
            });
            JsonNode r = JSON.readTree(new OfficeEditTools(bridge, JSON, null, null, null, null, null)
                    .office_add_comments("c", batch("甲", "一", "乙", "二", "丙", "三")));
            assertEquals(1, sent.size(), silent);
            assertFalse(r.has("unknown"), silent);
            assertTrue(r.has("stopped"), silent);
            assertEquals("2-3", r.path("notWritten").asText(), silent);
        }
    }

    @Test
    @DisplayName("一条都没写成按失败回报；格式不对或超过上限时一条都不写")
    void nothingWrittenIsAFailure() throws Exception {
        OfficeEditTools tools = office(Map.of("甲", "{\"error\":\"没有找到\"}"));
        assertFalse(success(tools.office_add_comments("c", batch("甲", "一"))));
        sent.clear();
        String[] many = new String[2 * 101];
        java.util.Arrays.fill(many, "甲");
        for (String bad : new String[]{null, "", "{", batch(many)}) {
            assertTrue(tools.office_add_comments("c", bad).startsWith("Error"), bad);
        }
        // 空清单＝这一段没有新问题：不是失败，也不算改过文档
        var empty = new ToolRegistry.ToolResult(tools.office_add_comments("c", "[]"), null, true);
        assertTrue(empty.success());
        assertFalse(empty.fileChanged());
        assertTrue(sent.isEmpty());
    }

    @Test
    @DisplayName("Word：原文不唯一时不猜位置，这一条失败、不下发")
    void ambiguousPlaceIsRefused() throws Exception {
        occurrences.put("甲", 2);
        JsonNode r = JSON.readTree(office(Map.of()).office_add_comments("c", batch("甲", "一", "乙", "二")));
        assertEquals(1, r.path("added").asInt());
        assertEquals(1, r.path("failed").get(0).path("index").asInt());
        assertEquals(1, sent.size());
    }

    @Test
    @DisplayName("原文用省略号缩写：改用其中最长的一段连续原文，仍须唯一")
    void ellipsisFallsBackToTheLongestExactPiece() throws Exception {
        String quoted = "4.2 ……逾期未签署的，视为已签收…";
        occurrences.put(quoted, 0);
        assertEquals(1, JSON.readTree(office(Map.of()).office_add_comments("c", batch(quoted, "一"))).path("added").asInt());
        assertEquals("逾期未签署的，视为已签收", sent.get(0).getValue().get("anchorText"));

        occurrences.put("逾期未签署的，视为已签收", 2);
        sent.clear();
        assertEquals(1, JSON.readTree(office(Map.of()).office_add_comments("c", batch(quoted, "一"))).path("failed").size());
        assertTrue(sent.isEmpty());

        assertEquals(1, JSON.readTree(desktop(Map.of("逾期未签署的，视为已签收", 1)).doc_add_comments(batch(quoted, "一")))
                .path("added").asInt());
    }

    @Test
    @DisplayName("引了相邻几行：挂在其中全文唯一、最长的一行上（签署栏里两方的行大多相同）")
    void severalLinesUseTheUniqueOne() throws Exception {
        String block = "甲方：某某公司（盖章）\n签署日期：二〇二五年三月十八日";
        occurrences.put(block, 0);
        occurrences.put("签署日期：二〇二五年三月十八日", 2);
        JsonNode r = JSON.readTree(office(Map.of()).office_add_comments("c", batch(block, "一")));
        assertEquals(1, r.path("added").asInt());
        assertEquals("甲方：某某公司（盖章）", sent.get(0).getValue().get("anchorText"));
        assertTrue(r.has("note"));
        assertTrue(r.path("placed").get(0).asText().contains("甲方：某某公司（盖章）"));
    }

    @Test
    @DisplayName("批注里的英文双引号没有转义：照样逐条写入；结构对不上的仍然拒绝")
    void unescapedQuotesAreRead() throws Exception {
        OfficeEditTools tools = office(Map.of());
        JsonNode r = JSON.readTree(tools.office_add_comments("c",
                "[{\"anchorText\":\"甲\",\"comment\":\"此处为\"某某公司\"，应统一\"}, {\"anchorText\":\"乙\",\"comment\":\"第一行\\n第二行\"}]"));
        assertEquals(2, r.path("added").asInt());
        assertEquals("此处为\"某某公司\"，应统一", sent.get(0).getValue().get("comment"));
        assertEquals("第一行\n第二行", sent.get(1).getValue().get("comment"));
        assertTrue(tools.office_add_comments("c", "[{\"anchorText\":\"甲\",\"comment\":\"此\"处\"},{\"x\":1}]").startsWith("Error"));
    }

    /** 正文与引文只差引号写法；search 逐字找，所以数到 0。 */
    private JsonNode loose(String body, String... batch) throws Exception {
        OfficeBridgeService bridge = mock(OfficeBridgeService.class);
        when(bridge.executeOfficeCommand(anyString(), anyString(), anyMap())).thenAnswer(call -> switch ((String) call.getArgument(1)) {
            case "search" -> "{\"count\":0}";
            case "get_text" -> JSON.writeValueAsString(Map.of("text", body));
            default -> {
                sent.add(Map.entry(call.getArgument(1), call.getArgument(2)));
                yield "{\"commented\":true}";
            }
        });
        return JSON.readTree(new OfficeEditTools(bridge, JSON, null, null, null, null, null).office_add_comments("c", batch(batch)));
    }

    @Test
    @DisplayName("引号、全半角、空格写法不同：用文档里的原文写入；这样找到多处的拒绝，不挂第一处")
    void looseMatchUsesTheDocumentTextAndStaysUnique() throws Exception {
        assertEquals(1, loose("一、“货物” （见附件）应合格。", "\"货物\"(见附件)", "一").path("added").asInt());
        assertEquals("“货物” （见附件）", sent.get(0).getValue().get("anchorText"));
        sent.clear();
        assertEquals(1, loose("“货物”合格。\n“货物”完好。", "\"货物\"", "一").path("failed").size());
        // 漏了换行：跨两段的不下发，Word 会退到签署日期那一行的第一处（甲方名下）
        assertEquals(1, loose("甲方：\n签署日期：  年\n乙方：\n签署日期：  年", "乙方：签署日期：  年", "一").path("failed").size());
        assertEquals(1, loose("别的合同", "\"货物\"", "一").path("failed").size());
        assertTrue(sent.isEmpty());
    }

    @Test
    @DisplayName("引文超过 Word 查找上限、或前后多写了几个字：挂在其中全文唯一的一段；对得上的太少、有多处的不猜")
    void longOrPaddedTextUsesAUniquePiece() throws Exception {
        String sentence = "The Supplier shall keep records of the services and give the Customer a copy within ten days of a request. ";
        String clause = "16.4 " + sentence + sentence.replace("Supplier", "Customer") + sentence.replace("records", "accounts");
        assertEquals(1, loose("Heading\n" + clause + "\nEnd", clause, "一").path("added").asInt());
        String used = (String) sent.get(0).getValue().get("anchorText");
        assertTrue(used.length() > 200 && used.length() <= 255 && clause.startsWith(used) && clause.charAt(used.length()) == ' ', used);
        sent.clear();
        assertEquals(1, loose("乙方违约的：\n逾期付款超过三十日且经催告仍未支付；\n其他", "乙方逾期付款超过三十日且经催告仍未支付", "一").path("added").asInt());
        assertEquals("逾期付款超过三十日且经催告仍未支付", sent.get(0).getValue().get("anchorText"));
        sent.clear();
        assertEquals(1, loose("甲方逾期付款超过三十日的。\n丙方逾期付款超过三十日的。", "乙方逾期付款超过三十日的", "一").path("failed").size());
        assertEquals(1, loose("本合同一式两份，双方各执一份。", "本合同一式两份，由登记机关留存其中一份备查归档", "一").path("failed").size());
        assertEquals(1, loose(sentence + "\n" + sentence, (sentence + sentence + sentence).strip(), "一").path("failed").size());
        assertTrue(sent.isEmpty());
    }

    @Test
    @DisplayName("乙方的签署日期与甲方那行一模一样：不许挂到甲方那一行上")
    void repeatedLineIsNeverTakenAsTheFirst() throws Exception {
        String block = "乙方（盖章）：\n签署日期：    年 月 日";
        occurrences.put(block, 0);
        occurrences.put("签署日期：    年 月 日", 2);
        office(Map.of()).office_add_comments("c", batch(block, "一", "签署日期：    年 月 日", "二"));
        assertEquals(List.of("乙方（盖章）："), sent.stream().map(e -> e.getValue().get("anchorText")).toList());
    }

    @Test
    @DisplayName("桌面端回执说结局未知（停止时已发出的那条）：不进「请重发」的 failed，后面的不再写")
    void unknownOutcomeIsNotOfferedForResending() throws Exception {
        String out = office(Map.of("乙", "{\"error\":\"已停止\",\"outcomeUnknown\":true}"))
                .office_add_comments("c", batch("甲", "一", "乙", "二", "丙", "三"));
        JsonNode r = JSON.readTree(out);
        assertEquals(0, r.path("failed").size());
        assertEquals(2, r.path("unknown").asInt());
        assertEquals("3-3", r.path("notWritten").asText());
    }

    @Test
    @DisplayName("桌面编辑器还在启动：第一条就停，回执原样交回，编排器认得出来")
    void bootingEditorEndsTheBatch() throws Exception {
        EditorBridgeService bridge = mock(EditorBridgeService.class);
        String booting = "{\"error\":\"编辑器仍在启动\",\"code\":\"EDITOR_BOOTING\",\"retryable\":true}";
        when(bridge.executeEditorCommand(anyString(), any())).thenReturn(booting);
        String out = new DocumentEditTools(null, null, bridge, null, null, null, null, null)
                .doc_add_comments(batch("甲", "一", "乙", "二"));
        assertEquals(booting, out);
        org.mockito.Mockito.verify(bridge, org.mockito.Mockito.times(1)).executeEditorCommand(anyString(), any());
    }

    @Test
    @DisplayName("桌面编辑器：按原文定位后写入；找不到或不唯一的单独失败；也接受 anchorId")
    void desktopLocatesByText() throws Exception {
        String json = batch("甲", "一", "乙", "二", "丙", "三").replaceFirst("]$", ",{\"anchorId\":\"a9\",\"comment\":\"四\"}]");
        JsonNode r = JSON.readTree(desktop(Map.of("甲", 1, "乙", 2)).doc_add_comments(json));
        assertEquals(2, r.path("added").asInt());
        assertEquals(2, r.path("failed").get(0).path("index").asInt());
        assertEquals(3, r.path("failed").get(1).path("index").asInt());
        assertEquals(List.of(Map.of("anchor", "甲#0", "comment", "一"), Map.of("anchor", "a9", "comment", "四")),
                sent.stream().filter(s -> s.getKey().equals("add_comment")).map(Map.Entry::getValue).toList());
    }
}
