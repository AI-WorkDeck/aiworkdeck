// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.LangText;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 一轮里真正写进文件的有哪几处，只按工具回执记。
 *
 * <p>用户中途关掉或切走文件后，后面的步骤都没有执行，模型却会凭记忆把没写的那处说成「已改」。
 * 所以每一条「没有执行」的回执后面都附上这份清单（{@link #receipt}），读取类步骤也一样：
 * 关掉文件后模型往往先去读，读不到就直接收尾。
 */
public final class TurnWrites {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** 参数里能让人认出「是哪一处」的字段，按辨认度排。 */
    private static final List<String> PLACE_ARGS = List.of("findText", "searchText", "find", "anchorText",
            "startCell", "cell", "cellAddress", "range", "rangeAddress", "headingText", "expectedText",
            "newText", "text", "content", "value", "title", "fileName");
    /** text_find_replace 的回执是一句话，不是 JSON（前端 executionErrors.js 同一条）。 */
    private static final Pattern TEXT_REPLACED = Pattern.compile(" 中替换 (\\d+) 处（命中 ");
    private static final int LISTED = 30;
    private static final int PLACE_CHARS = 40;

    private final List<String> places = new ArrayList<>();
    private int total;

    /** @param fileName 改的是哪份文件，不知道就给 null；只在真写进时才取 */
    public synchronized void note(String toolName, String argsJson, ToolRegistry.ToolResult result, Supplier<String> fileName) {
        if (result == null || result.output() == null) return;
        if ("dispatch_subtask".equals(toolName)) {
            // 子任务失败也可能已经改过文件，以它自己的变更清单为准（每改一次记一条，只有文件编号）
            for (JsonNode change : json(result.output()).path("fileChanges")) {
                add(LangText.of("子任务改过的文件（id=", "a file changed by a subtask (id=") + change.path("fileId").asText()
                        + LangText.of("）", ")"), 1);
            }
            return;
        }
        if (result.tool() == null || result.tool().meta() == null || result.tool().meta().fileEffect().isEmpty()
                || !result.fileChanged()) return;
        JsonNode args = json(argsJson);
        // 「管理类」工具（修订、工作表、名称…）整个标着会改文件，列出和查看这两个动作其实没改
        String action = args.path("action").asText(args.path("op").asText(""));
        if (action.equalsIgnoreCase("list") || action.equalsIgnoreCase("get")
                || "sheet_define_name".equals(toolName) && action.isBlank()) return; // 它不写 op 就是列出
        JsonNode replaced = json(result.output()).path("replaced");
        Matcher textReplaced = TEXT_REPLACED.matcher("text_find_replace".equals(toolName) ? result.output() : "");
        int count = replaced.isNumber() ? replaced.asInt() : textReplaced.find() ? Integer.parseInt(textReplaced.group(1)) : 1;
        if (count <= 0) return;
        boolean created = "doc_start_stream".equals(toolName) || "ADDED".equals(result.tool().meta().fileEffect());
        add(created ? LangText.of("新建 ", "Created ") + place(toolName, args, null)
                : place(toolName, args, fileName.get()), count);
    }

    private void add(String place, int count) {
        total += count;
        places.add(count > 1 ? place + " ×" + count : place);
    }

    private static String place(String toolName, JsonNode args, String fileName) {
        String what = toolName;
        for (String key : PLACE_ARGS) {
            String value = args.path(key).asText("").replaceAll("\\s+", " ").trim();
            if (value.isEmpty()) continue;
            int cut = value.offsetByCodePoints(0, Math.min(PLACE_CHARS, value.codePointCount(0, value.length())));
            what = "「" + value.substring(0, cut) + (cut < value.length() ? "…" : "") + "」";
            break;
        }
        return fileName == null || fileName.isBlank() ? what : fileName + " " + what;
    }

    /** 这一步没有执行时，把清单接在回执后面；其他结果原样返回。 */
    public synchronized String receipt(String output) {
        if (!EditorBridgeService.isNotExecutedOutput(output)) return output;
        if (total == 0) {
            return output + LangText.of(
                    "\n\n（System Note: 按程序记录，本轮到现在还没有任何修改写进文件。不要把任何一处说成已改；"
                            + "结果未知的步骤要说不确定。）",
                    "\n\n(System Note: By the program's own record, nothing has been written to any file so far in this turn. "
                            + "Do not say any change was made; say you are not sure about steps whose result is unknown.)");
        }
        StringBuilder list = new StringBuilder();
        int shown = Math.min(LISTED, places.size());
        for (int i = 0; i < shown; i++) list.append("\n").append(i + 1).append(". ").append(places.get(i));
        if (shown < places.size()) {
            list.append(LangText.of("\n…另有 " + (places.size() - shown) + " 步，见前面的成功回执",
                    "\n… and " + (places.size() - shown) + " more steps; see the successful results above"));
        }
        return output + LangText.of(
                "\n\n（System Note: 按程序记录，本轮到现在真正写进文件的只有 " + total + " 处：" + list
                        + "\n其余修改都没有写入。回答用户时只能把上面这些说成已改；没列出的一律说没有写入，"
                        + "结果未知的步骤说不确定。之后再写成功的才可以加上。）",
                "\n\n(System Note: By the program's own record, only " + total + " change(s) have been written to files so far in this turn:"
                        + list + "\nNothing else was written. Tell the user only these were made; say every other change was not written, "
                        + "and say you are not sure about steps whose result is unknown. Add a change only after a later step writes it successfully.)");
    }

    synchronized JsonNode snapshot() {
        return MAPPER.createObjectNode().put("total", total).set("places", MAPPER.valueToTree(places));
    }

    synchronized void restore(JsonNode saved) {
        total = saved.path("total").asInt();
        saved.path("places").forEach(p -> places.add(p.asText()));
    }

    private static JsonNode json(String text) {
        try {
            JsonNode node = text == null ? null : MAPPER.readTree(text);
            return node == null ? MAPPER.missingNode() : node;
        } catch (Exception notJson) {
            return MAPPER.missingNode();
        }
    }
}
