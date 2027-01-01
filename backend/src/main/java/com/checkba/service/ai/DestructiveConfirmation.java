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
    /** 表格卡：最多逐行（列）写几条、一条里最多几格、一格和一条各多少字；最多读 MAX_READ 行、列，读不全就不写内容。 */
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
     * 写出当前这几行（列）的内容。读不到、对不上一律只写位置并请用户自己看一眼，不猜；参数本身不改，执行仍用原调用。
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
            case "doc_table_delete", "office_table_delete" -> tableDeletion(args, toolName, tableReader);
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

    /** 要删的行（列）：start 从 1 起；position 是用户认得的写法（「5」或「B」）；name、index 都为空就是光标所在表格。 */
    private record TableTarget(boolean row, int start, int count, String position, boolean letter, String name, Integer index) {}

    /** 读不出来（执行时必然报错）时为 null。桌面端行列号从 1 起、不传表号就是光标所在表；Office 插件从 0 起、缺省第一张表。 */
    private static TableTarget tableTarget(JSONObject args, String toolName) {
        boolean desktop = "doc_table_delete".equals(toolName);
        String positionKey = desktop ? "target" : "at";
        int offset = desktop ? 0 : 1;
        String axis = String.valueOf(string(args, "axis")).toLowerCase(java.util.Locale.ROOT);
        boolean row = "row".equals(axis);
        if (!row && !"col".equals(axis)) return null;

        String raw = string(args, positionKey);
        Integer n = number(args, positionKey);
        String position;
        boolean letter = false;
        if (n != null && n + offset >= 1) {
            position = String.valueOf(n + offset);
        } else if (!row && desktop && raw != null && raw.matches("[A-Za-z]{1,3}")) {
            position = raw.toUpperCase(java.util.Locale.ROOT);
            letter = true;
        } else {
            return null;
        }
        // Office 插件的工具没有 tableName，传了也不生效
        String name = desktop ? string(args, "tableName") : null;
        boolean noIndex = string(args, "tableIndex") == null;
        Integer index = noIndex ? (desktop ? null : Integer.valueOf(0)) : number(args, "tableIndex");
        if (name == null && !noIndex && (index == null || index < 0)) return null;
        Integer requested = number(args, "count");
        return new TableTarget(row, letter ? columnNumber(position) : n + offset,
                requested == null ? 1 : Math.max(1, requested), position, letter, name, index);
    }

    private static String tableDeletion(JSONObject args, String toolName, Function<Map<String, Object>, String> tableReader) {
        TableTarget target = tableTarget(args, toolName);
        if (target == null) return null;
        boolean row = target.row();
        boolean letter = target.letter();
        int start = target.start();
        int count = target.count();
        String position = target.position();
        TableRead now = readTable(args, target, tableReader);
        String zhTable;
        String enTable;
        if (target.name() != null) {
            zhTable = "表格「" + target.name() + "」";
            enTable = "table \"" + target.name() + "\"";
        } else if (target.index() != null) {
            zhTable = "第 " + (target.index() + 1) + " 个表格";
            enTable = "table " + (target.index() + 1);
        } else {
            zhTable = "当前表格" + (now == null ? "" : "（第 " + (now.tableIndex() + 1) + " 个表格）");
            enTable = "the current table" + (now == null ? "" : " (table " + (now.tableIndex() + 1) + ")");
        }
        String zhUnit = row ? "行" : "列";
        String enUnit = row ? "row" : "column";
        // 「B 列」与「第 2 列」
        String zhPosition = letter ? " " + position + " 列" : "第 " + position + " " + zhUnit;
        List<List<String>> content = now == null ? null : now.content();
        // 没有内容可写：请用户自己看一眼
        String merged = now == null || now.merged() == null ? "" : "\n\n" + now.merged();
        String look = content != null ? "" : "\n\n" + LangText.of(
                "没能读到内容，请先看一眼这" + (count == 1 ? "一" : "几") + zhUnit + "再确认。",
                "The content could not be read. Look at " + (count == 1 ? "this " + enUnit : "these " + enUnit + "s")
                        + " in the document before you confirm.");
        if (count == 1) {
            String line = content == null ? null : tableLine(content.get(0));
            String zhText = line == null ? "" : line.isEmpty() ? "（空" + zhUnit + "）" : "：" + line;
            String enText = line == null ? "" : line.isEmpty() ? " (empty " + enUnit + ")" : ": " + line;
            return LangText.of("删除" + zhTable + "的" + zhPosition + zhText + "？",
                    "Delete " + enUnit + " " + position + " from " + enTable + enText + "?") + look + merged;
        }
        StringBuilder q = new StringBuilder(LangText.of("删除" + zhTable + zhPosition + "起的 " + count + " " + zhUnit + "？",
                "Delete " + count + " " + enUnit + "s starting at " + enUnit + " " + position + " from " + enTable + "?"));
        if (content == null) return q + look + merged;
        q.append('\n');
        for (int i = 0; i < Math.min(count, MAX_LINES); i++) {
            String at = letter ? columnLetters(start + i) : String.valueOf(start + i);
            String text = tableLine(content.get(i));
            q.append("\n- ").append(LangText.of(
                    (letter ? at + " 列" : "第 " + at + " " + zhUnit) + "：" + (text.isEmpty() ? "（空）" : text),
                    (row ? "Row " : "Column ") + at + ": " + (text.isEmpty() ? "(empty)" : text)));
        }
        int more = count - MAX_LINES;
        if (more > 0) q.append("\n- ").append(LangText.of("另有 " + more + " " + zhUnit, more + " more " + (more == 1 ? enUnit : enUnit + "s")));
        return q + merged;
    }

    /** 读到的表格：第几个（0 起）、几行几列；content 是要删的每一行（列）逐格的原文，拿不准时为 null；cells 是读到的全部格子；
     * merged 是关于合并单元格的那一句，没有合并时为 null。 */
    private record TableRead(int tableIndex, int rows, int cols, List<List<String>> content, JSONArray cells, String merged) {}

    /** 读一次当前表格；读不到、回来的不是那张表时为 null。 */
    private static TableRead readTable(JSONObject args, TableTarget target, Function<Map<String, Object>, String> tableReader) {
        if (tableReader == null) return null;
        String name = target.name();
        Integer index = target.index();
        int last = target.start() + target.count() - 1;
        try {
            Map<String, Object> params = new HashMap<>();
            if (index != null) params.put("tableIndex", index);
            if (name != null) params.put("tableName", args.getStr("tableName"));
            // 列一定读全：有合并单元格时取不到的格子在行尾，只读前几列看不出来
            params.put("maxRows", target.row() ? Math.min(last, MAX_READ) : MAX_READ);
            params.put("maxCols", MAX_READ);
            JSONObject table = JSONUtil.parseObj(tableReader.apply(params));
            // 桌面编辑器回 rows / cols，Office 插件回 rowCount / colCount
            Integer rows = table.getInt("rows", table.getInt("rowCount"));
            Integer cols = table.getInt("cols", table.getInt("colCount"));
            Integer readIndex = table.getInt("tableIndex");
            JSONArray cells = table.getJSONArray("cells");
            if (rows == null || cols == null || readIndex == null || cells == null) return null;
            if (name == null && index != null && !index.equals(readIndex)) return null;
            return new TableRead(readIndex, rows, cols, targetContent(table, cells, rows, cols, target.row(), target.start(), last),
                    cells, mergedNote(table, target.row(), target.start(), last));
        } catch (Exception unreadable) {
            return null;
        }
    }

    /**
     * 桌面编辑器报了合并单元格（mergedAcross 横着合并过的行号，mergedDown 竖着合并的格：从哪行起、占几行）时，
     * 卡上要说的那一句。删行只在碰到要删的那几行时说；删列时横着合并的行可能让这一列没法单独删，先说清楚。
     */
    private static String mergedNote(JSONObject table, boolean row, int start, int last) {
        JSONArray across = table.getJSONArray("mergedAcross");
        JSONArray down = table.getJSONArray("mergedDown");
        boolean one = start == last;
        if (!row) {
            return across == null || across.isEmpty() ? null : LangText.of(
                    "表格里有合并过的单元格。" + (one ? "这一列" : "这几列") + "如果不能单独删，就不会删，表格保持原样。",
                    "This table has merged cells. If " + (one ? "this column" : "these columns")
                            + " cannot be deleted without affecting other cells, nothing is deleted and the table stays as it is.");
        }
        boolean touched = false;
        boolean kept = false;
        for (int i = 0; across != null && i < across.size(); i++) {
            touched |= across.getInt(i) >= start && across.getInt(i) <= last;
        }
        for (int i = 0; down != null && i < down.size(); i++) {
            int first = down.getJSONObject(i).getInt("row");
            int end = first + down.getJSONObject(i).getInt("rows") - 1;
            touched |= first <= last && end >= start;
            kept |= first >= start && first <= last && end > last;
        }
        if (!touched) return null;
        return LangText.of((one ? "这一行有合并过的单元格。" : "这几行里有合并过的单元格。")
                        + (kept ? "合并格里的内容会留到下面那一行；留不住就不删，表格保持原样。" : ""),
                (one ? "This row has merged cells." : "These rows have merged cells.")
                        + (kept ? " What a merged cell contains moves to the row below; if it cannot be kept, nothing is deleted." : ""));
    }

    /**
     * 要删的每一行（列）逐格的原文；超出表格、没读全、有合并或拆分单元格（格子对不上行列）时为 null。
     * 例外：桌面编辑器说清了哪些行合并过（mergedAcross），删行就照写这一行——格子都在，只是比别的行少，行尾补了空。
     */
    private static List<List<String>> targetContent(JSONObject table, JSONArray cells, int rows, int cols,
                                                    boolean row, int start, int last) {
        boolean mergedRows = row && table.containsKey("mergedAcross");
        if ((table.containsKey("note") && !mergedRows) || last > (row ? rows : cols) || cells.size() < (row ? last : rows)) return null;
        List<List<String>> content = new ArrayList<>();
        for (int i = start - 1; i < last; i++) {
            List<String> line = new ArrayList<>();
            for (int r = row ? i : 0; r < (row ? i + 1 : rows); r++) {
                JSONArray cellsOfRow = cells.getJSONArray(r);
                if (cellsOfRow.size() != cols) return null;
                if (row) for (Object cell : cellsOfRow) line.add(cellText(cell));
                else line.add(cellText(cellsOfRow.get(i)));
            }
            while (mergedRows && line.size() > 1 && line.get(line.size() - 1).isEmpty()) line.remove(line.size() - 1);
            content.add(line);
        }
        return content;
    }

    private static String cellText(Object cell) {
        return cell == null || cell instanceof cn.hutool.json.JSONNull ? "" : String.valueOf(cell);
    }

    /**
     * 要删的那几行（列）现在的样子：表号、行列数，加逐格原文的指纹（写不出内容的卡用读到的全部格子）。
     * 出卡时存一份，点「执行」后用同样的参数再取一份，不相同就不删。读不到时为 null；不是删表格的工具也为 null。
     * 只存指纹不存原文：挂起的调用随请求落库，而文档正文不落库。
     */
    static String tableSnapshot(String toolName, String argsJson, Function<Map<String, Object>, String> tableReader) {
        if (!"doc_table_delete".equals(toolName) && !"office_table_delete".equals(toolName)) return null;
        JSONObject args = parse(argsJson);
        TableTarget target = args == null ? null : tableTarget(args, toolName);
        TableRead now = target == null ? null : readTable(args, target, tableReader);
        if (now == null) return null;
        String text = now.content() != null ? "lines" + JSONUtil.toJsonStr(now.content()) : "cells" + now.cells();
        if (now.merged() != null) text += now.merged();
        return now.tableIndex() + "/" + now.rows() + "x" + now.cols() + "/" + cn.hutool.crypto.digest.DigestUtil.sha256Hex(text);
    }

    /** 点了「执行」、但表格和出卡时不一样：告诉用户的那一句。 */
    static String tableChanged() {
        return LangText.of("表格在确认期间变了，这次没有删。",
                "The table changed while waiting for confirmation, so nothing was deleted.");
    }

    /** 同上，给模型的：先告诉用户，再重新读表、重新确认。 */
    static String tableChangedNote(String toolName) {
        String read = toolName.replace("_table_delete", "_table_read");
        return tableChanged() + LangText.of("把这句话告诉用户。用户还要删的话，先用 " + read
                        + " 重新读这张表，按现在的行列位置再发起一次删除，让用户重新确认；不要直接重试原来的调用。",
                " Tell the user this. If they still want the deletion, read the table again with " + read
                        + ", then request the deletion again using the current positions so that the user can confirm it. Do not repeat the original call.");
    }

    /** 「饮水机 | 2 台 | 1,200 元」；全空返回空串。 */
    private static String tableLine(List<String> cells) {
        List<String> texts = new ArrayList<>();
        for (String cell : cells.subList(0, Math.min(cells.size(), MAX_CELLS))) {
            texts.add(shorten(oneLine(cell).strip(), MAX_CELL_CHARS));
        }
        boolean more = cells.size() > texts.size();
        if (cells.stream().allMatch(String::isBlank)) return "";
        if (texts.stream().allMatch(String::isEmpty)) return "…";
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
