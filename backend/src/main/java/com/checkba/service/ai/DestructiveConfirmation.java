// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.checkba.service.LangText;

import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 破坏性工具的确认闸（agent-app-control C5 / P2-1）：问题文案、参数摘要与回答判定的唯一口径。
 *
 * <p>编排器在分发 destructive（或 confirm=always）工具之前拦下，用 {@code ask_user} 卡问一次；
 * 待执行的调用（工具名 + 原参数）随本轮存起来，用户在下一轮答「执行」时按原参数重放<b>一次</b>，
 * 其他任何回答都当取消。每次都问，没有「本轮不再询问」。
 */
final class DestructiveConfirmation {

    static final String HEADER_ZH = "确认";
    static final String HEADER_EN = "Confirm";
    static final String RUN_ZH = "执行";
    static final String RUN_EN = "Run";
    static final String CANCEL_ZH = "取消";
    static final String CANCEL_EN = "Cancel";

    private static final int MAX_VALUE_CHARS = 40;
    private static final int MAX_SUMMARY_CHARS = 120;
    private static final int MAX_ITEMS_SHOWN = 2;
    /** 这些字段多半是整篇正文：只报字数，不进摘要。 */
    private static final Set<String> BULK_KEYS = Set.of("content", "text", "body", "html", "markdown", "data",
            "newtext", "replacement", "replace", "markup", "xml", "json", "payload", "prompt");
    private static final Pattern SELECTED = Pattern.compile("(?m)^-\\s*(.+?)\\s*$");

    private DestructiveConfirmation() {}

    static AskUserQuestion question(String displayName, String argsJson, String id) {
        return question(displayName, argsJson, id, null, null);
    }

    /**
     * toolName = move_to_trash 且给了 fileName 解析器时，摘要按人话写文件名与数量（dev-board#2109：
     * 原来是「targetsJson=1 项（143）」）。解析不到的 id 显示为「#id」。
     */
    static AskUserQuestion question(String displayName, String argsJson, String id, String toolName,
                                    java.util.function.LongFunction<String> fileName) {
        String summary = "move_to_trash".equals(toolName) && fileName != null
                ? trashSummary(argsJson, fileName) : summarizeArgs(argsJson);
        String q = LangText.of(
                "确认执行「" + displayName + "」" + (summary.isEmpty() ? "" : "：" + summary) + "？",
                "Confirm running \"" + displayName + "\"" + (summary.isEmpty() ? "" : ": " + summary) + "?");
        // 编辑器删表格行、列不留修订（dev-board#2839）：点「执行」之前就说清楚
        if ("doc_table_delete".equals(toolName)) q += "\n" + UntrackedEdits.text("tableDelete");
        JSONArray options = new JSONArray();
        options.add(new JSONObject().set("label", LangText.of(RUN_ZH, RUN_EN))
                .set("description", LangText.of("按上述参数执行一次", "Run once with the arguments above")));
        options.add(new JSONObject().set("label", LangText.of(CANCEL_ZH, CANCEL_EN))
                .set("description", LangText.of("不执行", "Do not run")));
        return AskUserQuestion.of(q, options.toString(), false, LangText.of(HEADER_ZH, HEADER_EN), id).withoutOther();
    }

    /**
     * 关键标识的短摘要：文件名/路径/项目名/数量，截断；大段正文只报字数。
     * 不原样回显 JSON，避免把整篇内容塞进确认卡。
     */
    static String summarizeArgs(String argsJson) {
        JSONObject args;
        try {
            args = argsJson == null || argsJson.isBlank() ? new JSONObject() : JSONUtil.parseObj(argsJson);
        } catch (Exception e) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String key : args.keySet()) {
            if (sb.length() >= MAX_SUMMARY_CHARS) break;
            Object v = args.get(key);
            if (v == null) continue;
            String shown = describe(key, v);
            if (shown == null) continue;
            if (sb.length() > 0) sb.append("，");
            sb.append(shown);
        }
        return cut(sb.toString(), MAX_SUMMARY_CHARS);
    }

    private static String describe(String key, Object v) {
        if (v instanceof String s) {
            String t = s.strip();
            if (t.startsWith("[")) {
                try {
                    return describeList(key, JSONUtil.parseArray(t));
                } catch (Exception ignored) {
                    // 不是数组，按普通字符串处理
                }
            }
            if (BULK_KEYS.contains(key.toLowerCase(java.util.Locale.ROOT)) || t.length() > 200) {
                return key + "=" + LangText.of(t.length() + " 字", t.length() + " chars");
            }
            return key + "=" + cut(oneLine(t), MAX_VALUE_CHARS);
        }
        if (v instanceof JSONArray arr) return describeList(key, arr);
        if (v instanceof JSONObject obj) return key + "=" + LangText.of("{" + obj.size() + " 项}", "{" + obj.size() + " fields}");
        return key + "=" + v;
    }

    private static String describeList(String key, JSONArray arr) {
        StringBuilder items = new StringBuilder();
        for (int i = 0; i < Math.min(arr.size(), MAX_ITEMS_SHOWN); i++) {
            if (i > 0) items.append("、");
            Object item = arr.get(i);
            items.append(cut(oneLine(item instanceof JSONObject o ? o.toString() : String.valueOf(item)), MAX_VALUE_CHARS));
        }
        String more = arr.size() > MAX_ITEMS_SHOWN ? LangText.of(" 等", " etc.") : "";
        return key + "=" + LangText.of(arr.size() + " 项（" + items + more + "）", arr.size() + " item(s) (" + items + more + ")");
    }

    /** move_to_trash 的 targetsJson：「合同.docx、证据清单.xlsx 等 3 项」；解析失败退回通用摘要。 */
    static String trashSummary(String argsJson, java.util.function.LongFunction<String> fileName) {
        JSONArray targets;
        try {
            Object raw = JSONUtil.parseObj(argsJson).get("targetsJson");
            targets = raw instanceof JSONArray a ? a : JSONUtil.parseArray(String.valueOf(raw).strip());
        } catch (Exception e) {
            return summarizeArgs(argsJson);
        }
        if (targets.isEmpty()) return summarizeArgs(argsJson);
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < Math.min(targets.size(), MAX_ITEMS_SHOWN); i++) {
            if (i > 0) names.append(LangText.of("、", ", "));
            names.append(cut(oneLine(targetName(targets.get(i), fileName)), MAX_VALUE_CHARS));
        }
        int n = targets.size();
        if (n <= MAX_ITEMS_SHOWN) return names.toString();
        return LangText.of(names + " 等 " + n + " 项", names + " and " + (n - MAX_ITEMS_SHOWN) + " more (" + n + " items)");
    }

    private static String targetName(Object target, java.util.function.LongFunction<String> fileName) {
        String t = String.valueOf(target).strip();
        if (t.matches("\\d{1,18}")) {
            String name = fileName.apply(Long.parseLong(t));
            return name == null || name.isBlank() ? "#" + t : name;
        }
        String path = t.replace('\\', '/').replaceAll("/+$", "");
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    private static String oneLine(String s) {
        return s.replaceAll("\\s+", " ");
    }

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /** 回答是不是「执行」：只认单选的执行/Run（任何界面语言下按钮的写法都算；交办卡是确认/Confirm）；「其他」自由输入、取消、空一律不执行。 */
    static boolean isApproval(String answerMessage) {
        String chosen = singleChoice(answerMessage);
        // 交办确认卡（dev-board#2509）的选项是「确认 / Confirm」，同样只认单选
        return chosen != null && (AgentOrchestrator.everyLocaleForm(RUN_ZH, RUN_EN).contains(chosen)
                || com.checkba.service.assignment.AssignmentConfirmation.isConfirmLabel(chosen));
    }

    /** 回答里唯一选中的那一项；没选、多选或写了「其他」都是 null。 */
    static String singleChoice(String answerMessage) {
        if (answerMessage == null) return null;
        int other = answerMessage.indexOf("\nOther:");
        if (other >= 0 && answerMessage.substring(other + 7).strip().length() > 0) return null;
        int sel = answerMessage.indexOf("Selected:");
        if (sel < 0) return null;
        Matcher m = SELECTED.matcher(answerMessage.substring(sel + 9));
        if (!m.find()) return null;
        String first = m.group(1);
        return m.find() ? null : first;
    }

    static String cancelledNote(String displayName) {
        return LangText.of("用户取消了「" + displayName + "」，未执行。不要重试这个操作；告知用户已取消并继续其他事项。",
                "The user cancelled \"" + displayName + "\"; it was NOT run. Do not retry it; tell the user it was cancelled and continue.");
    }
}
