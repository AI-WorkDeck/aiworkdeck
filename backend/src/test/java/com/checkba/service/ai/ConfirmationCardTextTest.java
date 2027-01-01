// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.AppLanguageScope;
import com.checkba.service.ai.tools.AgentToolComponent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AssignableTypeFilter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.LongFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** 确认卡的正文说人话：写清删的是哪一行、哪个文件，不出现参数名。 */
class ConfirmationCardTextTest {

    private static final LongFunction<String> FILES = Map.of(143L, "合同.pdf")::get;

    private final FakeTable doc = FakeTable.quote();

    private String card(String tool, String args) {
        return DestructiveConfirmation.question("展示名", args, "q1", tool, FILES,
                p -> tool.startsWith("office_") ? doc.office("table_read", p) : doc.editor("table_read", p)).question();
    }

    private String english(String tool, String args) {
        return AppLanguageScope.call("en-US", () -> card(tool, args));
    }

    // ---------------------------------------------------------------- 表格行、列

    @Test
    @DisplayName("删一行：第几个表格、第几行、行里写了什么（桌面从 1 数，Office 从 0 数，卡上都从 1 数）")
    void oneRow() {
        String want = "删除第 1 个表格的第 5 行：饮水机 | 2 台 | 1,200 元？";
        String desktop = card("doc_table_delete", "{\"axis\":\"row\",\"target\":\"5\",\"count\":1,\"tableIndex\":0}");
        assertTrue(desktop.startsWith(want + "\n\n") && desktop.contains("不留修订痕迹"), desktop);
        assertEquals(want, card("office_table_delete", "{\"axis\":\"row\",\"at\":4,\"count\":1,\"tableIndex\":0}"));
        assertEquals("Delete row 5 from table 1: 饮水机 | 2 台 | 1,200 元?",
                english("office_table_delete", "{\"axis\":\"row\",\"at\":4}"));
    }

    @Test
    @DisplayName("删多行：逐行列出，超过 5 行写另有几行")
    void severalRows() {
        assertEquals("删除第 1 个表格第 4 行起的 2 行？\n\n- 第 4 行：白板 | 4 块 | 800 元\n- 第 5 行：饮水机 | 2 台 | 1,200 元",
                card("office_table_delete", "{\"axis\":\"row\",\"at\":3,\"count\":2}"));
        FakeTable big = new FakeTable();
        String[][] rows = new String[12][];
        for (int i = 0; i < 12; i++) rows[i] = new String[]{"甲" + (i + 1), "乙"};
        big.add(rows);
        doc.tables.set(0, big.tables.get(0));
        String many = card("office_table_delete", "{\"axis\":\"row\",\"at\":1,\"count\":8}");
        assertTrue(many.startsWith("删除第 1 个表格第 2 行起的 8 行？\n\n") && many.contains("- 第 6 行：甲6 | 乙")
                && !many.contains("甲7") && many.endsWith("\n- 另有 3 行"), many);
        String en = english("office_table_delete", "{\"axis\":\"row\",\"at\":1,\"count\":8}");
        assertTrue(en.startsWith("Delete 8 rows starting at row 2 from table 1?\n\n- Row 2: ") && en.endsWith("\n- 3 more rows"), en);
    }

    @Test
    @DisplayName("删列：写出这一列的内容")
    void columns() {
        String cells = " 列：数量 | 1 台 | 3 张 | 4 块 | 2 台 | 6 个？";
        String want = "第 1 个表格的第 2" + cells;
        for (String target : List.of("\"B\"", "\"b\"", "\"2\"", "2")) {
            assertTrue(card("doc_table_delete", "{\"axis\":\"col\",\"target\":" + target + ",\"tableIndex\":0}")
                    .contains(target.contains("2") ? want : "第 1 个表格的 B" + cells), target);
        }
        assertTrue(card("doc_table_delete", "{\"axis\":\"col\",\"target\":\"B\",\"count\":2,\"tableIndex\":0}")
                .startsWith("删除第 1 个表格 B 列起的 2 列？\n\n- B 列：数量 | 1 台 | 3 张 | 4 块 | 2 台 | 6 个\n- C 列：金额 | "));
        assertEquals("删除" + want, card("office_table_delete", "{\"axis\":\"col\",\"at\":1}"));
        assertEquals("Delete 2 columns starting at column 1 from table 2?\n\n- Column 1: 项目 | 交货 | 验收\n- Column 2: 说明 | 十日内 | 当场",
                english("office_table_delete", "{\"axis\":\"col\",\"at\":0,\"count\":2,\"tableIndex\":1}"));
    }

    @Test
    @DisplayName("没说哪张表：写明是光标所在的表格，读到了再写它是第几个")
    void cursorTable() {
        doc.cursorTable = 1;
        assertTrue(card("doc_table_delete", "{\"axis\":\"row\",\"target\":\"2\"}")
                .startsWith("删除当前表格（第 2 个表格）的第 2 行：交货 | 十日内？"));
        doc.readFailure = "{\"error\":\"x\"}";
        assertTrue(card("doc_table_delete", "{\"axis\":\"row\",\"target\":\"2\"}").startsWith("删除当前表格的第 2 行？"));
        assertTrue(english("doc_table_delete", "{\"axis\":\"row\",\"target\":\"2\"}")
                .startsWith("Delete row 2 from the current table?"));
    }

    @Test
    @DisplayName("读不到、读回来不对、行号超出、有合并单元格：只写第几个表格、第几行（列），不猜")
    void positionOnlyWhenTheContentIsNotCertain() {
        String args = "{\"axis\":\"row\",\"at\":4,\"tableIndex\":0}";
        String look = "\n\n没能读到内容，请先看一眼这一行再确认。";
        String bare = "删除第 1 个表格的第 5 行？" + look;
        for (String bad : new String[]{"{\"error\":\"超时\"}", "", "not json", "[]", "{}", "{\"cells\":\"x\",\"tableIndex\":0}",
                "{\"tableIndex\":1,\"rowCount\":6,\"colCount\":1,\"cells\":[[\"a\"],[\"a\"],[\"a\"],[\"a\"],[\"a\"],[\"a\"]]}"}) {
            doc.readFailure = bad;
            assertEquals(bare, card("office_table_delete", args), bad);
        }
        doc.readFailure = null;
        assertEquals("删除第 1 个表格的第 9 行？" + look, card("office_table_delete", "{\"axis\":\"row\",\"at\":8}"));
        assertEquals("删除第 1 个表格第 5 行起的 5 行？\n\n没能读到内容，请先看一眼这几行再确认。", card("office_table_delete", "{\"axis\":\"row\",\"at\":4,\"count\":5}"));
        // 读取直接抛异常、没有读取通道，卡照样出
        assertEquals(bare, DestructiveConfirmation.question("x", args, "q", "office_table_delete", null,
                p -> { throw new IllegalStateException("bridge gone"); }).question());
        assertEquals(bare, DestructiveConfirmation.question("x", args, "q", "office_table_delete", null).question());
        // 合并过单元格：列对不齐，不写列的内容
        doc.merged = true;
        assertTrue(card("doc_table_delete", "{\"axis\":\"col\",\"target\":\"B\",\"tableIndex\":0}").startsWith("删除第 1 个表格的 B 列？\n\n没能读到内容，请先看一眼这一列再确认。\n\n"));
        doc.tables.get(0).get(2).remove(1);
        assertEquals("删除第 1 个表格的第 2 列？\n\n没能读到内容，请先看一眼这一列再确认。", card("office_table_delete", "{\"axis\":\"col\",\"at\":1}"));
    }

    @Test
    @DisplayName("有合并或拆分单元格：不把有字的行写成空行，不写别的列的内容")
    void mergedCellsNeverShowWrongContent() {
        // 桌面：第 3 行整行合并过，按名字取不到的格子都是空串
        doc.readFailure = "{\"success\":true,\"tableIndex\":0,\"tables\":1,\"rows\":3,\"cols\":3,"
                + "\"cells\":[[\"甲\",\"乙\",\"丙\"],[\"一\",\"二\",\"三\"],[\"\",\"\",\"\"]],\"note\":\"有 3 个网格位置取不到\"}";
        String row = "{\"axis\":\"row\",\"target\":\"3\",\"tableIndex\":0}";
        String zh = card("doc_table_delete", row);
        assertTrue(zh.startsWith("删除第 1 个表格的第 3 行？\n\n没能读到内容，请先看一眼这一行再确认。\n\n") && !zh.contains("空行"), zh);
        String en = english("doc_table_delete", row);
        assertTrue(en.startsWith("Delete row 3 from table 1?\n\nThe content could not be read. "
                + "Look at this row in the document before you confirm.\n\n"), en);
        // WPS：两行都是 2 格，表格其实有 3 列
        doc.readFailure = "{\"tableIndex\":0,\"tableCount\":1,\"rowCount\":2,\"colCount\":3,"
                + "\"cells\":[[\"A1+B1\",\"C1\"],[\"A2\",\"B2+C2\"]]}";
        assertEquals("删除第 1 个表格的第 2 列？\n\n没能读到内容，请先看一眼这一列再确认。",
                card("office_table_delete", "{\"axis\":\"col\",\"at\":1}"));
        assertEquals("Delete 2 columns starting at column 1 from table 1?\n\nThe content could not be read. "
                + "Look at these columns in the document before you confirm.",
                english("office_table_delete", "{\"axis\":\"col\",\"at\":0,\"count\":2}"));
        assertEquals("删除第 1 个表格的第 2 行？\n\n没能读到内容，请先看一眼这一行再确认。",
                card("office_table_delete", "{\"axis\":\"row\",\"at\":1}"));
        // 桌面删 B 列：标题行前两格合并，缺的名字在 C 列；只读到 B 列就看不出来
        doc.readFailure = null;
        doc.tables.get(0).set(1, new ArrayList<>(List.of("合并的标题", "右边一格")));
        String col = card("doc_table_delete", "{\"axis\":\"col\",\"target\":\"B\",\"tableIndex\":0}");
        assertTrue(col.startsWith("删除第 1 个表格的 B 列？\n\n没能读到内容") && !col.contains("右边一格"), col);
    }

    @Test
    @DisplayName("这几行（列）有合并过的单元格：卡上写明，并写出行里的内容；没碰到合并格的行不写")
    void mergedCellsAreSaidOnTheCard() {
        // 5 行 3 列：第 2 行前两格横着合并；「会议设备」从第 4 行起竖着合并两行
        doc.readFailure = "{\"success\":true,\"tableIndex\":0,\"tables\":1,\"rows\":5,\"cols\":3,\"cells\":[[\"类别\",\"品名\",\"金额\"],"
                + "[\"办公用品\",\"300 元\",\"\"],[\"家具\",\"会议桌\",\"2,400 元\"],[\"会议设备\",\"投影仪\",\"5,000 元\"],[\"\",\"白板\",\"800 元\"]],"
                + "\"note\":\"有 1 个网格位置取不到\",\"mergedAcross\":[2],\"mergedDown\":[{\"cell\":\"A4\",\"row\":4,\"rows\":2}]}";
        String keep = "合并格里的内容会留到下面那一行；留不住就不删，表格保持原样。";
        assertTrue(merged("row", "4", 1).startsWith("删除第 1 个表格的第 4 行：会议设备 | 投影仪 | 5,000 元？\n\n这一行有合并过的单元格。" + keep + "\n\n"), merged("row", "4", 1));
        assertTrue(merged("row", "5", 1).startsWith("删除第 1 个表格的第 5 行： | 白板 | 800 元？\n\n这一行有合并过的单元格。\n\n"), merged("row", "5", 1));
        assertTrue(merged("row", "2", 1).startsWith("删除第 1 个表格的第 2 行：办公用品 | 300 元？\n\n这一行有合并过的单元格。\n\n"), merged("row", "2", 1));
        // 整个合并格都在要删的范围里：内容一起删，不说会留下
        assertTrue(merged("row", "4", 2).contains("- 第 5 行： | 白板 | 800 元\n\n这几行里有合并过的单元格。\n\n"), merged("row", "4", 2));
        assertTrue(merged("row", "3", 2).contains("这几行里有合并过的单元格。" + keep), merged("row", "3", 2));
        for (String plain : List.of("1", "3")) assertFalse(merged("row", plain, 1).contains("合并"), plain);
        assertTrue(merged("col", "B", 1).startsWith("删除第 1 个表格的 B 列？\n\n没能读到内容，请先看一眼这一列再确认。\n\n"
                + "表格里有合并过的单元格。这一列如果不能单独删，就不会删，表格保持原样。\n\n"), merged("col", "B", 1));
        String en = english("doc_table_delete", "{\"axis\":\"row\",\"target\":\"4\",\"tableIndex\":0}");
        assertTrue(en.startsWith("Delete row 4 from table 1: 会议设备 | 投影仪 | 5,000 元?\n\nThis row has merged cells. "
                + "What a merged cell contains moves to the row below; if it cannot be kept, nothing is deleted.\n\n"), en);
    }

    private String merged(String axis, String target, int count) {
        return card("doc_table_delete", "{\"axis\":\"" + axis + "\",\"target\":\"" + target + "\",\"count\":" + count + ",\"tableIndex\":0}");
    }

    @Test
    @DisplayName("参数不成立（执行时必然报错）：卡照样出，不露参数名")
    void invalidArgumentsStillGiveACard() {
        for (String args : new String[]{"{\"axis\":\"cell\",\"target\":\"5\"}", "{\"axis\":\"row\",\"target\":\"B\"}", "{\"axis\":\"row\"}",
                "{\"axis\":\"row\",\"target\":\"0\"}", "{\"axis\":\"col\",\"target\":\"B2\"}", "{\"axis\":\"row\",\"at\":-1}", "{}", "", "oops"}) {
            for (String tool : List.of("doc_table_delete", "office_table_delete")) {
                assertTrue(card(tool, args).startsWith("确认执行「展示名」？"), tool + args);
            }
        }
    }

    @Test
    @DisplayName("内容太长就截断；空行写明是空行；像 Markdown 的内容照原样显示，图片和链接不会被加载")
    void longBlankAndMarkdownContent() {
        doc.tables.get(0).set(4, new ArrayList<>(List.of("很长的条款".repeat(60), "第一行\n第二行", "")));
        String cut = card("office_table_delete", "{\"axis\":\"row\",\"at\":4}");
        assertTrue(cut.length() < 120 && cut.contains("…") && cut.contains("第一行 第二行"), cut);
        doc.tables.get(0).set(4, new ArrayList<>(List.of("", " ", "")));
        assertEquals("删除第 1 个表格的第 5 行（空行）？", card("office_table_delete", "{\"axis\":\"row\",\"at\":4}"));
        doc.tables.get(0).set(4, new ArrayList<>(List.of("![x](https://a.example/p.png)", "2*3*4", "____")));
        assertEquals("删除第 1 个表格的第 5 行：`![x](https://a.example/p.png) | 2*3*4 | ____`？",
                card("office_table_delete", "{\"axis\":\"row\",\"at\":4}"));
    }

    @Test
    @DisplayName("读表格只读需要的范围，不读整张大表")
    void readsOnlyWhatItNeeds() {
        List<Map<String, Object>> asked = new ArrayList<>();
        DestructiveConfirmation.question("x", "{\"axis\":\"row\",\"target\":\"5\",\"count\":2,\"tableIndex\":3,\"tableName\":\"T\"}", "q",
                "doc_table_delete", null, p -> { asked.add(p); return "{}"; });
        assertEquals(1, asked.size());
        assertEquals(3, asked.get(0).get("tableIndex"));
        assertEquals("T", asked.get(0).get("tableName"));
        assertEquals(6, asked.get(0).get("maxRows"));
    }

    // ---------------------------------------------------------------- 其他要确认的工具

    /** 新增要确认的工具而没给它写卡面文字时，这里会红。 */
    @Test
    @DisplayName("全部内置的要确认的工具：一张也不露参数名（中英）")
    void noBuiltinCardShowsAParameterName() {
        ToolRegistry registry = realRegistry();
        TreeSet<String> gated = new TreeSet<>();
        Map<String, String> args = Map.of(
                "doc_table_delete", "{\"axis\":\"row\",\"target\":\"5\",\"count\":1,\"tableIndex\":0,\"tableName\":\"\"}",
                "office_table_delete", "{\"axis\":\"row\",\"at\":4,\"count\":1,\"tableIndex\":0}",
                "office_ppt_delete_slide", "{\"slideNumber\":3}",
                "doc_restore_checkpoint", "{\"confirmation\":\"discard_current_turn_changes\",\"reason\":\"改乱了\"}",
                "version_restore", "{\"ref\":\"1a2b3c4d5e6f7a8b9c0d1a2b3c4d5e6f7a8b9c0d\"}",
                "memory_delete", "{\"scope\":\"user\",\"path\":\"a.md\",\"expectedRevision\":1}",
                "pdf_redact", "{\"fileId\":143,\"textsJson\":\"[\\\"张三\\\"]\",\"pageIndex\":0}",
                "move_to_trash", "{\"targetsJson\":\"[143]\"}");
        for (String name : registry.toolNamesLongestFirst()) {
            if (!registry.requiresConfirmation(name) || "create_assignment".equals(name)) continue;
            gated.add(name);
            var params = registry.resolve(name).orElseThrow().spec().parameters();
            for (String locale : List.of("zh-CN", "en-US")) {
                String q = AppLanguageScope.call(locale, () -> card(name, args.get(name)));
                assertFalse(q.contains("=") || q.startsWith("确认执行「") && !"move_to_trash".equals(name), name + ": " + q);
                assertFalse(q.contains("discard_current"), q);
                assertTrue(params != null && !params.properties().isEmpty(), name);
                for (String p : params.properties().keySet()) {
                    if (List.of("path", "reason").contains(p)) continue;   // 本身就是普通英文单词
                    assertFalse(java.util.regex.Pattern.compile("\\b" + p + "\\b").matcher(q).find(), name + " " + p + ": " + q);
                }
            }
        }
        assertEquals(new TreeSet<>(args.keySet()), gated, "有新的工具要确认：在 DestructiveConfirmation 里给它写一句人话");
    }

    private static ToolRegistry realRegistry() {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AssignableTypeFilter(AgentToolComponent.class));
        var objenesis = new org.objenesis.ObjenesisStd();
        List<AgentToolComponent> beans = new ArrayList<>();
        for (var candidate : scanner.findCandidateComponents("com.checkba")) {
            try {
                Class<?> type = Class.forName(candidate.getBeanClassName());
                if (type.getProtectionDomain().getCodeSource().getLocation().getPath().contains("test-classes")
                        || java.lang.reflect.Modifier.isAbstract(type.getModifiers())) continue;
                beans.add((AgentToolComponent) objenesis.newInstance(type));
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException(e);
            }
        }
        ToolRegistry registry = new ToolRegistry(beans, mock(PluginService.class), new ClientCapabilityService());
        registry.init();
        return registry;
    }
}
