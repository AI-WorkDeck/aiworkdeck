// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 股权穿透的确定性计算（dev-board#1922）。数据全部虚构，结构仿实录：控股股东一支里没有持有人，
 * 持有人藏在两个小股东背后（一条两层、一条三层），正确合计约 0.0348%。
 */
class EquityPenetrationTest {

    static final String TARGET = "星澜互娱科技（北京）股份有限公司";
    static final String HOLDER = "林知远";

    /** 名称 → 股东表（名称、比例字面量、是否自然人）。 */
    static Map<String, List<EquityPenetration.Holder>> registry() {
        Map<String, List<EquityPenetration.Holder>> m = new HashMap<>();
        m.put(TARGET, List.of(
                company("北京双桨咨询有限公司", "40%"),
                company("北京青禾信息咨询有限公司", "2.7137%"),
                company("天津溯光企业管理咨询中心（有限合伙）", "1.5%"),
                person("李沐", "30%"),
                company("珠海远帆股权投资企业（有限合伙）", "25.7863%")));
        m.put("北京双桨咨询有限公司", List.of(person("赵一鸣", "60%"), person("钱秋", "40%")));
        m.put("北京青禾信息咨询有限公司", List.of(person(HOLDER, "0.983%"), person("孙启明", "99.017%")));
        m.put("天津溯光企业管理咨询中心（有限合伙）", List.of(
                company("天津屿川企业管理咨询中心（有限合伙）", "54.16%"), person("周岚", "45.84%")));
        m.put("天津屿川企业管理咨询中心（有限合伙）", List.of(person(HOLDER, "1%"), person("吴晓", "99%")));
        m.put("珠海远帆股权投资企业（有限合伙）", List.of(person("郑和平", "100%")));
        return m;
    }

    static EquityPenetration.Holder person(String name, String pct) {
        return new EquityPenetration.Holder(name, EquityPenetration.parseFraction(pct), true, "p" + name.hashCode());
    }

    static EquityPenetration.Holder company(String name, String pct) {
        return new EquityPenetration.Holder(name, EquityPenetration.parseFraction(pct), false, null);
    }

    static Function<String, EquityPenetration.Lookup> lookupOf(Map<String, List<EquityPenetration.Holder>> m,
                                                                List<String> calls) {
        return name -> {
            calls.add(name);
            List<EquityPenetration.Holder> h = m.get(name);
            return h == null ? EquityPenetration.Lookup.failed("未查询到相关企业信息") : EquityPenetration.Lookup.ok(h);
        };
    }

    static EquityPenetration.Result run(Map<String, List<EquityPenetration.Holder>> m, String holder) {
        return new EquityPenetration(lookupOf(m, new ArrayList<>()), 5, 40).run(TARGET, holder);
    }

    @Test
    void sumsEveryPathAcrossLevelsNotJustTheControllingShareholder() {
        EquityPenetration.Result r = run(registry(), HOLDER);
        // 2.7137% × 0.983% + 1.5% × 54.16% × 1% = 0.026675671% + 0.008124% = 0.034799671%
        assertEquals(0, new BigDecimal("0.00034799671").compareTo(r.total()), r.total().toPlainString());
        assertEquals(2, r.paths().size());
        assertEquals(0, BigDecimal.ZERO.compareTo(r.direct()));
        assertTrue(r.complete());
        assertEquals(0, BigDecimal.ONE.compareTo(r.coverage().orElseThrow()));
        String report = EquityPenetration.report(r, Arithmetic.parseNumber("38亿"));
        assertTrue(report.startsWith(EquityPenetration.COMPLETE_MARKER), report);
        assertTrue(report.contains("合计持股 0.0348%"), report);
        // 38亿 × 0.034799671% = 1,322,387.50 元（不是 4,112,000 也不是 13,223,875）
        assertTrue(report.contains("1322387.50 元"), report);
        assertTrue(report.contains("132.239万元"), report);
    }

    @Test
    void missingBranchMakesResultALowerBoundWithCoverage() {
        Map<String, List<EquityPenetration.Holder>> m = registry();
        m.remove("天津屿川企业管理咨询中心（有限合伙）");
        EquityPenetration.Result r = run(m, HOLDER);
        assertFalse(r.complete());
        assertEquals(1, r.paths().size());
        // 未穿透 = 1.5% × 54.16% = 0.8124%
        assertEquals(0, new BigDecimal("0.991876").compareTo(r.coverage().orElseThrow()));
        String report = EquityPenetration.report(r, null);
        assertTrue(report.startsWith(EquityPenetration.INCOMPLETE_MARKER), report);
        assertTrue(report.contains("至少 0.026676%"), report);
        assertTrue(report.contains("下限"), report);
        assertTrue(report.contains("天津屿川企业管理咨询中心（有限合伙）：查询失败"), report);
    }

    @Test
    void absentHolderWithIncompleteCoverageIsNeverZero() {
        Map<String, List<EquityPenetration.Holder>> m = registry();
        m.remove("天津溯光企业管理咨询中心（有限合伙）");
        EquityPenetration.Result r = run(m, "周明川");
        assertFalse(r.complete());
        assertTrue(r.paths().isEmpty());
        String report = EquityPenetration.report(r, Arithmetic.parseNumber("38亿"));
        assertTrue(report.startsWith(EquityPenetration.INCOMPLETE_MARKER), report);
        assertTrue(report.contains("无法确定"), report);
        assertTrue(report.contains("覆盖率 98.5%"), report);
        assertFalse(report.contains("合计持股 0%"), report);
        assertFalse(report.contains("估值换算"), report);
    }

    @Test
    void absentHolderWithFullCoverageIsZero() {
        EquityPenetration.Result r = run(registry(), "周明川");
        assertTrue(r.complete());
        assertTrue(EquityPenetration.report(r, null).contains("合计持股 0%"));
    }

    @Test
    void directHoldingIsSeparatedFromIndirect() {
        Map<String, List<EquityPenetration.Holder>> m = registry();
        List<EquityPenetration.Holder> top = new ArrayList<>(m.get(TARGET));
        top.set(3, person(HOLDER, "30%")); // 李沐的 30% 换成持有人直接持有
        m.put(TARGET, top);
        EquityPenetration.Result r = run(m, HOLDER);
        assertEquals(0, new BigDecimal("0.3").compareTo(r.direct()));
        assertEquals(0, new BigDecimal("0.30034799671").compareTo(r.total()));
        assertTrue(EquityPenetration.report(r, null).contains("直接 30%，间接 0.034800%")
                || EquityPenetration.report(r, null).contains("直接 30%，间接 0.0348%"));
    }

    @Test
    void cycleIsCutAndCountedAsUncovered() {
        Map<String, List<EquityPenetration.Holder>> m = new HashMap<>();
        m.put(TARGET, List.of(company("甲公司", "50%"), person("李沐", "50%")));
        m.put("甲公司", List.of(company("乙公司", "50%"), person(HOLDER, "50%")));
        m.put("乙公司", List.of(company("甲公司", "100%")));
        EquityPenetration.Result r = run(m, HOLDER);
        assertEquals(0, new BigDecimal("0.25").compareTo(r.total()));
        assertFalse(r.complete());
        assertTrue(r.gaps().stream().anyMatch(g -> g.reason().contains("循环持股")));
        // 循环回到甲公司的那 25%（50% × 50% × 100%）记为未穿透
        assertEquals(0, new BigDecimal("0.75").compareTo(r.coverage().orElseThrow()));
    }

    @Test
    void missingPercentageMakesCoverageUnknown() {
        Map<String, List<EquityPenetration.Holder>> m = registry();
        m.put("北京双桨咨询有限公司", List.of(
                new EquityPenetration.Holder("赵一鸣", null, true, null), person("钱秋", "40%")));
        EquityPenetration.Result r = run(m, HOLDER);
        assertFalse(r.complete());
        assertTrue(r.coverage().isEmpty());
        assertTrue(EquityPenetration.report(r, null).contains("无法量化"));
    }

    @Test
    void percentagesNotAddingUpLeaveAGap() {
        Map<String, List<EquityPenetration.Holder>> m = registry();
        m.put("北京双桨咨询有限公司", List.of(person("赵一鸣", "60%")));
        EquityPenetration.Result r = run(m, HOLDER);
        assertFalse(r.complete());
        // 40% × 40% = 16% 没有着落
        assertEquals(0, new BigDecimal("0.84").compareTo(r.coverage().orElseThrow()));
    }

    @Test
    void depthAndLookupLimitsAreReportedAsGaps() {
        EquityPenetration.Result shallow = new EquityPenetration(lookupOf(registry(), new ArrayList<>()), 2, 40)
                .run(TARGET, HOLDER);
        assertFalse(shallow.complete());
        assertTrue(shallow.gaps().stream().anyMatch(g -> g.reason().contains("层数上限")));
        EquityPenetration.Result budget = new EquityPenetration(lookupOf(registry(), new ArrayList<>()), 5, 2)
                .run(TARGET, HOLDER);
        assertFalse(budget.complete());
        assertTrue(budget.gaps().stream().anyMatch(g -> g.reason().contains("查询次数上限")));
    }

    @Test
    void sharedParentIsLookedUpOnce() {
        Map<String, List<EquityPenetration.Holder>> m = new HashMap<>();
        m.put(TARGET, List.of(company("甲公司", "50%"), company("乙公司", "50%")));
        m.put("甲公司", List.of(company("丙公司", "100%")));
        m.put("乙公司", List.of(company("丙公司", "100%")));
        m.put("丙公司", List.of(person(HOLDER, "10%"), person("李沐", "90%")));
        List<String> calls = new ArrayList<>();
        EquityPenetration.Result r = new EquityPenetration(lookupOf(m, calls), 5, 40).run(TARGET, HOLDER);
        assertEquals(0, new BigDecimal("0.1").compareTo(r.total()));
        assertEquals(1, calls.stream().filter("丙公司"::equals).count());
        assertTrue(r.complete());
    }

    @Test
    void sameNameDifferentPeopleIsFlagged() {
        Map<String, List<EquityPenetration.Holder>> m = new HashMap<>();
        m.put(TARGET, List.of(company("甲公司", "50%"), company("乙公司", "50%")));
        m.put("甲公司", List.of(new EquityPenetration.Holder(HOLDER, BigDecimal.ONE, true, "p-one")));
        m.put("乙公司", List.of(new EquityPenetration.Holder(HOLDER, BigDecimal.ONE, true, "p-two")));
        assertTrue(EquityPenetration.report(run(m, HOLDER), null).contains("同名不同人"));
    }

    @Test
    void personDetection() {
        assertTrue(EquityPenetration.isPerson("林知远", "自然人股东", null));
        assertFalse(EquityPenetration.isPerson("林知远", "企业法人", null));
        assertTrue(EquityPenetration.isPerson("林知远", "", "pabc"));
        assertFalse(EquityPenetration.isPerson("某某", "", "c123"));
        assertFalse(EquityPenetration.isPerson("天津溯光企业管理咨询中心（有限合伙）", null, null));
        assertTrue(EquityPenetration.isPerson("林知远", null, null));
    }

    @Test
    void parsesQichachaPartnersShapes() {
        String partners = "\"Partners\":[{\"StockName\":\"林知远\",\"StockType\":\"自然人股东\",\"StockPercent\":\"0.983%\",\"KeyNo\":\"p1\"},"
                + "{\"StockName\":\"北京双桨咨询有限公司\",\"StockType\":\"企业法人\",\"StockPercent\":\"99.017%\",\"KeyNo\":\"c1\"}]";
        for (String raw : List.of("{\"Status\":\"200\",\"Result\":{\"Name\":\"x\"," + partners + "}}",
                "{\"Name\":\"x\"," + partners + "}")) {
            EquityPenetration.Lookup l = EnterpriseDataTools.parsePartners(raw);
            assertEquals(2, l.holders().size(), raw);
            assertTrue(l.holders().get(0).person());
            assertFalse(l.holders().get(1).person());
            assertEquals(0, new BigDecimal("0.00983").compareTo(l.holders().get(0).fraction()));
        }
        assertTrue(EnterpriseDataTools.parsePartners("这是一段说明文字").error() != null);
        assertTrue(EnterpriseDataTools.parsePartners("{\"Name\":\"x\"}").error() != null);
    }
}
