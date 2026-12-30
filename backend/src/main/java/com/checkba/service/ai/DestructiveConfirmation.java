// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.checkba.service.LangText;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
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
    /** 表格卡：最多逐行（列）写几条、一条里最多几格、一格和一条各多少字；目标比 MAX_READ 还靠后就不读内容。 */
    private static final int MAX_LINES = 5;
    private static final int MAX_CELLS = 8;
    private static final int MAX_CELL_CHARS = 30;
    private static final int MAX_LINE_CHARS = 90;
    private static final int MAX_READ = 500;
    /** 聊天区按 Markdown 渲染：单元格里带这些写法时会变样，或把图片、链接真的加载出来。 */
    private static final Pattern MARKDOWN = Pattern.compile("[*`<\\\\]|~~|--|\\+-|\\]\\(|\\]\\[|\\[\\[|__|\\b_|_\\b|&#?\\w+;"
            + "|(?i:https?://|\\((?:c|r|tm|p)\\))");
    private static final Pattern SELECTED = Pattern.compile("(?m)^-\\s*(.+?)\\s*$");

    private DestructiveConfirmation() {}

    static AskUserQuestion question(String displayName, String argsJson, String id) {
        return question(displayName, argsJson, id, null, null);
    }

    /**
     * 内置的受控工具各有一句人话问题（dev-board#3111）；其余（插件工具等）写「确认执行某工具：参数值」，不写参数名。
     * move_to_trash 给了 fileName 解析器时写文件名与数量（dev-board#2109）；解析不到的 id 显示为「#id」。
     */
    static AskUserQuestion question(String displayName, String argsJson, String id, String toolName,
                                    java.util.function.LongFunction<String> fileName) {
        return question(displayName, argsJson, id, toolName, fileName, null);
    }

    /**
     * 同上，另给 tableReader（只读：table_read 的参数 → 编辑器或 Office 插件的原始回包）时，删表格行、列的卡
     * 写出当前这几行（列）的内容。读不到、对不上一律只写位置，不猜；参数本身不改，执行仍用原调用。
     */
    static AskUserQuestion question(String displayName, String argsJson, String id, String toolName,
                                    java.util.function.LongFunction<String> fileName,
                                    Function<Map<String, Object>, String> tableReader) {
        String q = sentence(toolName, argsJson, fileName, tableReader);
        if (q == null) {
            // 表格删除与 PDF 脱敏的参数读不出来时不猜、也不露出从 0 起的下标，只问工具名
            String summary = "doc_table_delete".equals(toolName) || "office_table_delete".equals(toolName)
                    || "pdf_redact".equals(toolName) ? ""
                    : "move_to_trash".equals(toolName) && fileName != null
                            ? trashSummary(argsJson, fileName) : summarizeArgs(argsJson);
            q = LangText.of(
                    "确认执行「" + displayName + "」" + (summary.isEmpty() ? "" : "：" + summary) + "？",
                    "Confirm running \"" + displayName + "\"" + (summary.isEmpty() ? "" : ": " + summary) + "?");
        }
        // 编辑器删表格行、列不留修订（dev-board#2839）：点「执行」之前就说清楚
        if ("doc_table_delete".equals(toolName)) q += "\n\n" + UntrackedEdits.text("tableDelete");
        JSONArray options = new JSONArray();
        options.add(new JSONObject().set("label", LangText.of(RUN_ZH, RUN_EN))
                .set("description", LangText.of("按上面说的执行一次", "Run once as described above")));
        options.add(new JSONObject().set("label", LangText.of(CANCEL_ZH, CANCEL_EN))
                .set("description", LangText.of("不执行", "Do not run")));
        return AskUserQuestion.of(q, options.toString(), false, LangText.of(HEADER_ZH, HEADER_EN), id).withoutOther();
    }

    /** 工具的专属问句；不认识的工具、或参数读不出来时为 null。 */
    private static String sentence(String toolName, String argsJson, java.util.function.LongFunction<String> fileName,
                                   Function<Map<String, Object>, String> tableReader) {
        if (toolName == null) return null;
        JSONObject args = parse(argsJson);
        if (args == null) return null;
        return switch (toolName) {
            // 桌面端行列号从 1 起、不传表号就是光标所在表；Office 插件从 0 起、缺省第一张表
            case "doc_table_delete" -> tableDeletion(args, "target", 0, null, tableReader);
            case "office_table_delete" -> tableDeletion(args, "at", 1, 0, tableReader);
            case "office_ppt_delete_slide" -> {
                Integer n = number(args, "slideNumber");
                yield n == null || n < 1 ? null : LangText.of("删除第 " + n + " 张幻灯片？", "Delete slide " + n + "?");
            }
            case "doc_restore_checkpoint" -> {
                String reason = string(args, "reason");
                yield LangText.of(
                        "丢弃本轮全部修改，恢复文档？" + (reason == null ? "" : "原因：" + reason),
                        "Discard all changes made in this turn and restore the document?"
                                + (reason == null ? "" : " Reason: " + reason));
            }
            case "version_restore" -> {
                String ref = string(args, "ref");
                if (ref == null) yield null;
                String shortRef = ref.substring(0, Math.min(8, ref.length()));
                yield LangText.of("恢复到历史版本 " + shortRef + "？", "Restore version " + shortRef + "?");
            }
            case "memory_delete" -> {
                String path = string(args, "path");
                if (path == null) yield null;
                String scope = String.valueOf(string(args, "scope")).toLowerCase(java.util.Locale.ROOT);
                String zh = switch (scope) {
                    case "user" -> "个人";
                    case "project" -> "项目";
                    case "team" -> "团队";
                    case "firm" -> "律所";
                    default -> "";
                };
                String en = switch (scope) {
                    case "user" -> "personal ";
                    case "project", "team", "firm" -> scope + " ";
                    default -> "";
                };
                yield LangText.of("删除" + zh + "记忆文件「" + path + "」？", "Delete the " + en + "memory file \"" + path + "\"?");
            }
            case "pdf_redact" -> redaction(args, fileName);
            default -> null;
        };
    }

    private static String tableDeletion(JSONObject args, String positionKey, int offset, Integer defaultTable,
                                        Function<Map<String, Object>, String> tableReader) {
        String axis = String.valueOf(string(args, "axis")).toLowerCase(java.util.Locale.ROOT);
        boolean row = "row".equals(axis);
        if (!row && !"col".equals(axis)) return null;

        String raw = string(args, positionKey);
        Integer n = number(args, positionKey);
        String position;
        boolean letter = false;
        if (n != null && n + offset >= 1) {
            position = String.valueOf(n + offset);
        } else if (!row && offset == 0 && raw != null && raw.matches("[A-Za-z]{1,3}")) {
            position = raw.toUpperCase(java.util.Locale.ROOT);
            letter = true;
        } else {
            return null;
        }

        String zhTable;
        String enTable;
        // Office 插件的工具没有 tableName，传了也不生效
        String name = offset == 0 ? string(args, "tableName") : null;
        Integer index = string(args, "tableIndex") == null ? defaultTable : number(args, "tableIndex");
        if (name != null) {
            zhTable = "表格「" + name + "」";
            enTable = "table \"" + name + "\"";
        } else if (index != null && index >= 0) {
            zhTable = "第 " + (index + 1) + " 个表格";
            enTable = "table " + (index + 1);
        } else if (string(args, "tableIndex") == null) {
            zhTable = "当前表格";
            enTable = "the current table";
        } else {
            return null;
        }

        Integer requested = number(args, "count");
        int count = requested == null ? 1 : Math.max(1, requested);
        int start = letter ? columnNumber(position) : n + offset;
        TableLines now = readTable(args, row, start, count, name, index, tableReader);
        if (now != null && name == null && index == null) {
            zhTable += "（第 " + (now.tableIndex() + 1) + " 个表格）";
            enTable += " (table " + (now.tableIndex() + 1) + ")";
        }
        List<String> lines = now == null ? List.of() : now.lines();
        String zhUnit = row ? "行" : "列";
        String enUnit = row ? "row" : "column";
        // 「B 列」与「第 2 列」
        String zhPosition = letter ? " " + position + " 列" : "第 " + position + " " + zhUnit;
        if (count == 1) {
            String zhText = lines.isEmpty() ? "" : lines.get(0).isEmpty() ? "（空" + zhUnit + "）" : "：" + lines.get(0);
            String enText = lines.isEmpty() ? "" : lines.get(0).isEmpty() ? " (empty " + enUnit + ")" : ": " + lines.get(0);
            return LangText.of("删除" + zhTable + "的" + zhPosition + zhText + "？",
                    "Delete " + enUnit + " " + position + " from " + enTable + enText + "?");
        }
        StringBuilder q = new StringBuilder(LangText.of("删除" + zhTable + zhPosition + "起的 " + count + " " + zhUnit + "？",
                "Delete " + count + " " + enUnit + "s starting at " + enUnit + " " + position + " from " + enTable + "?"));
        if (lines.isEmpty()) return q.toString();
        q.append('\n');
        for (int i = 0; i < lines.size(); i++) {
            String at = letter ? columnLetters(start + i) : String.valueOf(start + i);
            String text = lines.get(i);
            q.append("\n- ").append(LangText.of(
                    (letter ? at + " 列" : "第 " + at + " " + zhUnit) + "：" + (text.isEmpty() ? "（空）" : text),
                    (row ? "Row " : "Column ") + at + ": " + (text.isEmpty() ? "(empty)" : text)));
        }
        int more = count - lines.size();
        if (more > 0) q.append("\n- ").append(LangText.of("另有 " + more + " " + zhUnit, more + " more " + (more == 1 ? enUnit : enUnit + "s")));
        return q.toString();
    }

    /** 读到的内容：表格实际是第几个（0 起），以及要删的前几行（列）各写成一条文字，空行（列）是空串。 */
    private record TableLines(int tableIndex, List<String> lines) {}

    /** 读一次当前表格，取出要删的行（列）；任何对不上的情况都返回 null。start 从 1 起。 */
    private static TableLines readTable(JSONObject args, boolean row, int start, int count, String name, Integer index,
                                        Function<Map<String, Object>, String> tableReader) {
        int last = start + Math.min(count, MAX_LINES) - 1;
        if (tableReader == null || last > MAX_READ) return null;
        try {
            Map<String, Object> params = new HashMap<>();
            if (index != null) params.put("tableIndex", index);
            if (name != null) params.put("tableName", args.getStr("tableName"));
            params.put("maxRows", row ? last : MAX_CELLS);
            params.put("maxCols", row ? MAX_CELLS : last);
            JSONObject table = JSONUtil.parseObj(tableReader.apply(params));
            // 桌面编辑器回 rows / cols，Office 插件回 rowCount / colCount
            Integer rows = table.getInt("rows", table.getInt("rowCount"));
            Integer cols = table.getInt("cols", table.getInt("colCount"));
            Integer readIndex = table.getInt("tableIndex");
            JSONArray cells = table.getJSONArray("cells");
            if (rows == null || cols == null || readIndex == null || cells == null) return null;
            if (name == null && index != null && !index.equals(readIndex)) return null;
            // 要删的范围超出表格：执行会报错，不写内容
            if ((long) start + count - 1 > (row ? rows : cols)) return null;
            if (!row) {
                // 有合并单元格时格子对不上列
                if (table.containsKey("note")) return null;
                for (int r = 0; r < cells.size(); r++) {
                    if (cells.getJSONArray(r).size() != cells.getJSONArray(0).size()) return null;
                }
            }
            List<String> lines = new ArrayList<>();
            for (int i = start - 1; i < last; i++) {
                List<Object> line = new ArrayList<>();
                if (row) line.addAll(cells.getJSONArray(i));
                else for (int r = 0; r < cells.size(); r++) line.add(cells.getJSONArray(r).get(i));
                lines.add(tableLine(line, row ? cols : rows));
            }
            return new TableLines(readIndex, lines);
        } catch (Exception unreadable) {
            return null;
        }
    }

    /** 「饮水机 | 2 台 | 1,200 元」；全空返回空串。total 是这一行（列）实际的格数。 */
    private static String tableLine(List<Object> cells, int total) {
        List<String> texts = new ArrayList<>();
        for (Object cell : cells.subList(0, Math.min(cells.size(), MAX_CELLS))) {
            texts.add(cell == null || cell instanceof cn.hutool.json.JSONNull ? ""
                    : shorten(oneLine(String.valueOf(cell)).strip(), MAX_CELL_CHARS));
        }
        boolean more = total > texts.size();
        if (texts.stream().allMatch(String::isEmpty)) return more ? "…" : "";
        String line = shorten(String.join(" | ", texts), MAX_LINE_CHARS) + (more ? " | …" : "");
        return MARKDOWN.matcher(line).find() ? "`" + line.replace('`', '\'') + "`" : line;
    }

    /** 截断，不把一个字（如表情、生僻字）切成两半。 */
    private static String shorten(String s, int max) {
        if (s.length() <= max) return s;
        return s.substring(0, Character.isHighSurrogate(s.charAt(max - 1)) ? max - 1 : max) + "…";
    }

    private static int columnNumber(String letters) {
        int n = 0;
        for (char c : letters.toCharArray()) n = n * 26 + (c - 'A' + 1);
        return n;
    }

    private static String columnLetters(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = n; i > 0; i = (i - 1) / 26) sb.insert(0, (char) ('A' + (i - 1) % 26));
        return sb.toString();
    }

    private static String redaction(JSONObject args, java.util.function.LongFunction<String> fileName) {
        // 读原值：string() 会截断到单值显示上限，数组就解析不出来了
        Object raw = args.get("textsJson");
        if (raw == null) return null;
        JSONArray texts;
        try {
            texts = raw instanceof JSONArray a ? a : JSONUtil.parseArray(String.valueOf(raw).strip());
        } catch (Exception e) {
            return null;
        }
        if (texts.isEmpty()) return null;
        String items = describeList(texts);
        String fileId = string(args, "fileId");
        if (fileId == null || !fileId.matches("\\d{1,18}")) return null;
        String name = fileName == null ? null : fileName.apply(Long.parseLong(fileId));
        // pageIndex 从 0 起
        Integer page = number(args, "pageIndex");
        boolean onePage = page != null && page >= 0;
        if (!onePage && string(args, "pageIndex") != null) return null;
        String zhFile = name == null || name.isBlank() ? "文件 #" + fileId + " " : "「" + name + "」";
        String enFile = name == null || name.isBlank() ? "file #" + fileId : "\"" + name + "\"";
        return LangText.of(
                "永久涂黑" + zhFile + (onePage ? "第 " + (page + 1) + " 页" : "") + "中的 " + items + "？此操作无法撤销。",
                "Permanently redact " + items + " in " + enFile + (onePage ? ", page " + (page + 1) : "")
                        + "? This cannot be undone.");
    }

    private static JSONObject parse(String argsJson) {
        try {
            return argsJson == null || argsJson.isBlank() ? new JSONObject() : JSONUtil.parseObj(argsJson);
        } catch (Exception e) {
            return null;
        }
    }

    private static String string(JSONObject args, String key) {
        Object v = args.get(key);
        if (v == null || v instanceof cn.hutool.json.JSONNull) return null;
        String s = oneLine(String.valueOf(v)).strip();
        return s.isEmpty() || "null".equalsIgnoreCase(s) ? null : cut(s, MAX_VALUE_CHARS);
    }

    private static Integer number(JSONObject args, String key) {
        String s = string(args, key);
        return s != null && s.matches("-?\\d{1,6}") ? Integer.valueOf(s) : null;
    }

    /**
     * 没有专属问句的工具：只列参数值（文件名/路径/项目名/编号），不带参数名；大段正文只报字数。
     * 不原样回显 JSON，避免把整篇内容塞进确认卡。
     */
    static String summarizeArgs(String argsJson) {
        JSONObject args = parse(argsJson);
        if (args == null) return "";
        StringBuilder sb = new StringBuilder();
        for (String key : args.keySet()) {
            if (sb.length() >= MAX_SUMMARY_CHARS) break;
            if ("conversationId".equals(key)) continue;
            String shown = describe(key, args.get(key));
            if (shown == null || shown.isEmpty()) continue;
            if (sb.length() > 0) sb.append(LangText.of("，", ", "));
            sb.append(shown);
        }
        return cut(sb.toString(), MAX_SUMMARY_CHARS);
    }

    /** 开关值离开参数名就没有意思，不显示；编号类写成「#5」。 */
    private static String describe(String key, Object v) {
        if (v == null || v instanceof cn.hutool.json.JSONNull || v instanceof Boolean) return null;
        if (v instanceof JSONArray arr) return describeList(arr);
        if (v instanceof JSONObject obj) return describeObject(obj);
        String t = String.valueOf(v).strip();
        if (t.startsWith("[")) {
            try {
                return describeList(JSONUtil.parseArray(t));
            } catch (Exception ignored) {
                // 不是数组，按普通字符串处理
            }
        }
        if (BULK_KEYS.contains(key.toLowerCase(java.util.Locale.ROOT)) || t.length() > 200) {
            return LangText.of(t.length() + " 字的内容", t.length() + " characters of text");
        }
        boolean id = "id".equals(key) || "ids".equals(key) || key.endsWith("Id") || key.endsWith("Ids");
        if (id && t.matches("\\d{1,18}")) return "#" + t;
        return cut(oneLine(t), MAX_VALUE_CHARS);
    }

    private static String describeObject(JSONObject obj) {
        StringBuilder sb = new StringBuilder();
        for (String key : obj.keySet()) {
            String shown = describe(key, obj.get(key));
            if (shown == null || shown.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(shown);
        }
        return cut(sb.toString(), MAX_VALUE_CHARS);
    }

    private static String describeList(JSONArray arr) {
        StringBuilder items = new StringBuilder();
        for (int i = 0; i < Math.min(arr.size(), MAX_ITEMS_SHOWN); i++) {
            Object item = arr.get(i);
            String part = item instanceof JSONObject o ? describeObject(o) : cut(oneLine(String.valueOf(item)), MAX_VALUE_CHARS);
            if (part.isEmpty()) continue;
            if (items.length() > 0) items.append(LangText.of("、", ", "));
            items.append(part);
        }
        return items.length() == 0 ? "" : withTotal(items.toString(), arr.size());
    }

    private static String withTotal(String shown, int n) {
        if (n <= MAX_ITEMS_SHOWN) return shown;
        return LangText.of(shown + " 等 " + n + " 项", shown + " and " + (n - MAX_ITEMS_SHOWN) + " more (" + n + " items)");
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
        return withTotal(names.toString(), targets.size());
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
