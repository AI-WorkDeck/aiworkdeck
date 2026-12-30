// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 一份只有表格的假文档，按桌面编辑器（office_thread.js 的 table_read / table_delete_*）和
 * Office 插件（officeExecutor.js 同名命令）的真实规则读和删。{@link #removed} 记下真正删掉的内容，
 * 用来核对「卡上写的行，就是执行时删的行」。
 */
final class FakeTable {

    final List<List<List<String>>> tables = new ArrayList<>();
    final List<List<String>> removed = new ArrayList<>();
    final List<String> commands = new ArrayList<>();
    final List<Integer> timeouts = new ArrayList<>();
    /** 每次 table_read 收到的参数。 */
    final List<Map<String, Object>> reads = new ArrayList<>();
    int cursorTable;
    String readFailure;
    boolean merged;

    static FakeTable quote() {
        FakeTable doc = new FakeTable();
        doc.add(new String[][]{{"品名", "数量", "金额"}, {"投影仪", "1 台", "5,000 元"}, {"会议桌", "3 张", "2,400 元"},
                {"白板", "4 块", "800 元"}, {"饮水机", "2 台", "1,200 元"}, {"文件柜", "6 个", "3,600 元"}});
        doc.add(new String[][]{{"项目", "说明"}, {"交货", "十日内"}, {"验收", "当场"}});
        return doc;
    }

    void add(String[][] rows) {
        List<List<String>> table = new ArrayList<>();
        for (String[] row : rows) table.add(new ArrayList<>(List.of(row)));
        tables.add(table);
    }

    /** 桌面编辑器：行号从 1 开始，列是字母或从 1 开始的列号，表格序号从 0 开始，不传用光标所在表格。 */
    String editor(String action, Map<String, Object> p) {
        commands.add(action);
        if ("table_read".equals(action)) reads.add(Map.copyOf(p));
        if ("table_read".equals(action) && readFailure != null) return readFailure;
        int index = p.get("tableIndex") == null ? cursorTable : (Integer) p.get("tableIndex");
        if (index < 0 || index >= tables.size()) return "{\"error\":\"表格序号越界\"}";
        List<List<String>> table = tables.get(index);
        if ("table_read".equals(action)) {
            int rows = Math.min(table.size(), p.get("maxRows") == null ? 200 : (Integer) p.get("maxRows"));
            int cols = Math.min(table.get(0).size(), p.get("maxCols") == null ? 30 : (Integer) p.get("maxCols"));
            JSONArray cells = new JSONArray();
            boolean missing = merged;
            // 一行里合并过单元格：剩下的格子往前挤，末尾的名字取不到，补空串；只有读到那里才会带 note
            for (int r = 0; r < rows; r++) {
                List<String> line = new ArrayList<>(table.get(r).subList(0, Math.min(cols, table.get(r).size())));
                for (; line.size() < cols; missing = true) line.add("");
                cells.add(new JSONArray(line));
            }
            JSONObject out = new JSONObject().set("success", true).set("tableIndex", index).set("tables", tables.size())
                    .set("rows", table.size()).set("cols", table.get(0).size()).set("cells", cells);
            if (missing) out.set("note", "有 1 个网格位置取不到（表格存在合并或拆分单元格）");
            return out.toString();
        }
        String at = String.valueOf(p.get("position"));
        int start = at.matches("\\d+") ? Integer.parseInt(at) - 1 : Character.toUpperCase(at.charAt(0)) - 'A';
        return delete(action, table, start, p.get("count") == null ? 1 : Math.max(1, (Integer) p.get("count")));
    }

    /** Office / WPS 插件：行、列、表格都从 0 开始，表格缺省第 0 张。 */
    String office(String command, Map<String, Object> a) {
        commands.add(command);
        if ("table_read".equals(command)) reads.add(Map.copyOf(a));
        if ("table_read".equals(command) && readFailure != null) return readFailure;
        int index = (Integer) a.get("tableIndex");
        if (index >= tables.size()) return "{\"error\":\"tableIndex 越界\"}";
        List<List<String>> table = tables.get(index);
        if ("table_read".equals(command)) {
            return new JSONObject().set("tableIndex", index).set("tableCount", tables.size()).set("rowCount", table.size())
                    .set("colCount", table.get(0).size()).set("cells", new JSONArray(table)).toString();
        }
        return delete(command, table, (Integer) a.get("position"), (Integer) a.get("count"));
    }

    private String delete(String action, List<List<String>> table, int start, int count) {
        for (int i = 0; i < count; i++) {
            if ("table_delete_row".equals(action)) {
                removed.add(table.remove(start));
            } else {
                List<String> col = new ArrayList<>();
                for (List<String> row : table) col.add(row.remove(start));
                removed.add(col);
            }
        }
        return "{\"success\":true}";
    }
}
