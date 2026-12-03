// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * 股权穿透的确定性计算（dev-board#1922）。从目标公司往上逐层展开股东，沿每条路径把持股比例相乘，
 * 命中持有人的路径相加；同时记账「哪些股权没穿透到底」，得出覆盖率。
 *
 * <p>为什么要代码算：实录（qwen3.8-max）里模型只查了控股股东一支就断言 0%，用户追问才查全 17 名股东；
 * 最后两处乘法各错 10 倍。这里把递归、乘法、加总和覆盖率都交给代码，模型只负责转述。
 *
 * <p><b>覆盖率</b> = 1 − 未穿透的股权占比。未穿透包括：查询失败、无股东数据、超出层数或查询次数上限、
 * 循环持股被截断、某公司股东比例合计不足 100%。股东比例缺失时无法量化，覆盖率记为未知。
 * 覆盖不完整时<b>不得</b>给出 0% 或「未持有」的结论：找到的只是下限，没找到也只是「已覆盖部分未发现」。
 *
 * <p>纯计算、不出网：查股东的函数由调用方给（{@link EnterpriseDataTools} 接企查查与演示桩，单测接内存表）。
 */
public final class EquityPenetration {

    /** 覆盖不完整时报告首行带这个标记，收尾核对据此拦「0% / 未持有」的结论。 */
    public static final String INCOMPLETE_MARKER = "[equity_coverage_incomplete]";
    public static final String COMPLETE_MARKER = "[equity_coverage_complete]";

    /** 一名股东：名称、持股比例（小数，缺失为 null）、是否自然人、企查查 KeyNo（可空）。 */
    public record Holder(String name, BigDecimal fraction, boolean person, String keyNo) {
    }

    /** 一次股东查询的结果：成功时 holders 非空；失败时 error 写原因。 */
    public record Lookup(List<Holder> holders, String error) {
        public static Lookup ok(List<Holder> holders) {
            return new Lookup(holders, null);
        }

        public static Lookup failed(String error) {
            return new Lookup(List.of(), error);
        }
    }

    /** 一条命中路径：从目标公司到持有人的节点名与每层比例，以及乘积。 */
    public record Path(List<String> names, List<BigDecimal> fractions, BigDecimal product) {
    }

    /** 未穿透的一处：哪家公司、为什么、涉及目标公司多少股权（未知为 null）。 */
    public record Gap(String company, String reason, BigDecimal share) {
    }

    public record Result(String target, String holder, BigDecimal total, BigDecimal direct, List<Path> paths,
                         List<Gap> gaps, BigDecimal unresolved, boolean unknownShare, int lookups,
                         Set<String> holderKeyNos) {
        /** 覆盖率；有比例缺失时为空（无法量化）。 */
        public Optional<BigDecimal> coverage() {
            if (unknownShare) return Optional.empty();
            BigDecimal c = BigDecimal.ONE.subtract(unresolved);
            return Optional.of(c.signum() < 0 ? BigDecimal.ZERO : c);
        }

        public boolean complete() {
            return !unknownShare && unresolved.compareTo(TOLERANCE) <= 0;
        }
    }

    /** 股东比例合计与 100% 的差在这个范围内视为四舍五入，不算缺口。 */
    static final BigDecimal TOLERANCE = new BigDecimal("0.0005");

    private final Function<String, Lookup> lookup;
    private final int maxDepth;
    private final int maxLookups;
    private final Map<String, Lookup> cache = new HashMap<>();
    private int lookups;
    private int expansions;
    private static final int MAX_EXPANSIONS = 5000;

    public EquityPenetration(Function<String, Lookup> lookup, int maxDepth, int maxLookups) {
        this.lookup = lookup;
        this.maxDepth = maxDepth;
        this.maxLookups = maxLookups;
    }

    public Result run(String target, String holder) {
        String want = normalize(holder);
        State s = new State();
        explore(target, BigDecimal.ONE, new ArrayList<>(), new ArrayList<>(), 1, want, s);
        return new Result(target, holder, s.total, s.direct, s.paths, s.gaps, s.unresolved, s.unknownShare,
                lookups, s.keyNos);
    }

    private static final class State {
        BigDecimal total = BigDecimal.ZERO;
        BigDecimal direct = BigDecimal.ZERO;
        BigDecimal unresolved = BigDecimal.ZERO;
        boolean unknownShare;
        final List<Path> paths = new ArrayList<>();
        final List<Gap> gaps = new ArrayList<>();
        final Set<String> keyNos = new LinkedHashSet<>();

        void gap(String company, String reason, BigDecimal share) {
            gaps.add(new Gap(company, reason, share));
            if (share == null) unknownShare = true;
            else unresolved = unresolved.add(share, Arithmetic.MC);
        }
    }

    private void explore(String company, BigDecimal mass, List<String> names, List<BigDecimal> fractions,
                         int depth, String want, State s) {
        String key = normalize(company);
        if (names.stream().map(EquityPenetration::normalize).anyMatch(key::equals)) {
            s.gap(company, "循环持股（已截断）", mass);
            return;
        }
        if (depth > maxDepth) {
            s.gap(company, "超出穿透层数上限 " + maxDepth, mass);
            return;
        }
        if (++expansions > MAX_EXPANSIONS) {
            s.gap(company, "路径过多，已停止展开", mass);
            return;
        }
        Lookup found = cache.get(key);
        if (found == null) {
            if (lookups >= maxLookups) {
                s.gap(company, "超出查询次数上限 " + maxLookups, mass);
                return;
            }
            lookups++;
            found = lookup.apply(company);
            if (found == null) found = Lookup.failed("无返回");
            cache.put(key, found);
        }
        if (found.error() != null || found.holders().isEmpty()) {
            s.gap(company, found.error() != null ? "查询失败：" + found.error() : "无股东数据", mass);
            return;
        }
        List<String> nextNames = new ArrayList<>(names);
        nextNames.add(company);
        BigDecimal known = BigDecimal.ZERO;
        boolean missingFraction = false;
        for (Holder h : found.holders()) {
            if (h.fraction() == null) {
                missingFraction = true;
                // 比例缺失：这名股东背后有多少股权无从量化。若恰好就是持有人，也只能如实报告
                s.gap(company + " / " + h.name(), "股东比例缺失", null);
                continue;
            }
            known = known.add(h.fraction(), Arithmetic.MC);
            BigDecimal share = mass.multiply(h.fraction(), Arithmetic.MC);
            List<BigDecimal> nextFractions = new ArrayList<>(fractions);
            nextFractions.add(h.fraction());
            if (normalize(h.name()).equals(want)) {
                List<String> pathNames = new ArrayList<>(nextNames);
                pathNames.add(h.name());
                s.paths.add(new Path(pathNames, nextFractions, share));
                s.total = s.total.add(share, Arithmetic.MC);
                if (depth == 1) s.direct = s.direct.add(share, Arithmetic.MC);
                if (h.keyNo() != null && !h.keyNo().isBlank()) s.keyNos.add(h.keyNo());
                continue;
            }
            if (h.person()) continue; // 自然人到底了，不是持有人
            explore(h.name(), share, nextNames, nextFractions, depth + 1, want, s);
        }
        BigDecimal missing = BigDecimal.ONE.subtract(known);
        if (!missingFraction && missing.compareTo(TOLERANCE) > 0) {
            s.gap(company, "股东比例合计仅 " + Arithmetic.percent(known), mass.multiply(missing, Arithmetic.MC));
        }
    }

    private static final Pattern ORG_SUFFIX = Pattern.compile(
            "公司|企业|合伙|中心|集团|基金|事务所|合作社|研究院|研究所|委员会|管理局|银行|信托|大学|学院|厂|店|社|会|局|院|所|部"
                    + "|(?i)\\b(?:ltd|limited|inc|llc|corp|corporation|company|co\\.|gmbh|lp|plc|fund|holdings?)\\b");

    /**
     * 判断股东是不是自然人：企查查 StockType 写了「自然人」即是；写了别的类型即不是；
     * 没写时看 KeyNo（自然人以 p 开头），再看名称有没有机构后缀。
     */
    public static boolean isPerson(String name, String stockType, String keyNo) {
        if (stockType != null && !stockType.isBlank()) return stockType.contains("自然人");
        if (keyNo != null && !keyNo.isBlank()) return keyNo.startsWith("p");
        return name != null && !ORG_SUFFIX.matcher(name).find();
    }

    /** 比例字面量 → 小数：「2.7137%」→ 0.027137；没有百分号的按百分数读；空、「-」或无法解析为 null。 */
    public static BigDecimal parseFraction(String text) {
        if (text == null) return null;
        String t = text.trim().replace("％", "%");
        if (t.isEmpty() || t.equals("-")) return null;
        if (!t.endsWith("%")) t = t + "%";
        Arithmetic.Num n = Arithmetic.parseNumber(t);
        return n == null ? null : n.value();
    }

    /** 名称比对口径：去空白、全半角括号统一。 */
    public static String normalize(String name) {
        if (name == null) return "";
        return name.replaceAll("\\s+", "").replace('（', '(').replace('）', ')');
    }

    /** 给模型看的报告。首行是覆盖标记，结论句按覆盖情况区分，不让「没查全」被读成「没有」。 */
    public static String report(Result r, Arithmetic.Num valuation) {
        StringBuilder b = new StringBuilder();
        b.append(r.complete() ? COMPLETE_MARKER : INCOMPLETE_MARKER).append('\n');
        b.append("股权穿透：").append(r.holder()).append(" → ").append(r.target()).append('\n');
        String coverage = r.coverage().map(Arithmetic::percent).orElse("无法量化（有股东比例缺失）");
        BigDecimal indirect = r.total().subtract(r.direct());
        if (r.complete()) {
            b.append("结论：合计持股 ").append(Arithmetic.percent(r.total()))
                    .append("（直接 ").append(Arithmetic.percent(r.direct()))
                    .append("，间接 ").append(Arithmetic.percent(indirect)).append("）。")
                    .append("目标公司全部股权已穿透到自然人或该持有人，覆盖率 100%。\n");
        } else if (!r.paths().isEmpty()) {
            b.append("结论：已确认至少 ").append(Arithmetic.percent(r.total()))
                    .append("（直接 ").append(Arithmetic.percent(r.direct()))
                    .append("，间接 ").append(Arithmetic.percent(indirect)).append("），这是下限。")
                    .append("覆盖率 ").append(coverage).append("，未穿透部分可能还有其持股，实际比例可能更高。\n");
        } else {
            b.append("结论：无法确定。已穿透部分（覆盖率 ").append(coverage).append("）未发现 ").append(r.holder())
                    .append("；未穿透部分仍可能有其持股，不能据此回答 0% 或「未持有」，须向用户说明覆盖范围。\n");
        }
        if (valuation != null && !r.paths().isEmpty()) {
            BigDecimal value = r.total().multiply(valuation.value(), Arithmetic.MC);
            b.append("估值换算：").append(Arithmetic.format(valuation.value(), BigDecimal.ONE, "")).append(" 元 × ")
                    .append(Arithmetic.percent(r.total())).append(" = ")
                    .append(value.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()).append(" 元（约 ")
                    .append(Arithmetic.format(value, new BigDecimal("10000"), "万元")).append("）")
                    .append(r.complete() ? "" : "，按下限计").append("。\n");
        }
        if (!r.paths().isEmpty()) {
            b.append("命中路径（").append(r.paths().size()).append(" 条，逐层比例相乘后相加）：\n");
            int i = 1;
            for (Path p : r.paths()) {
                b.append(i++).append(". ");
                for (int k = 0; k < p.fractions().size(); k++) {
                    b.append(p.names().get(k)).append(" ←").append(Arithmetic.percent(p.fractions().get(k))).append("— ");
                }
                b.append(p.names().get(p.names().size() - 1)).append(" = ").append(Arithmetic.percent(p.product())).append('\n');
            }
        }
        if (r.holderKeyNos().size() > 1) {
            b.append("注意：命中的「").append(r.holder()).append("」对应 ").append(r.holderKeyNos().size())
                    .append(" 个不同的企查查主体编号，可能是同名不同人，请向用户确认。\n");
        }
        if (!r.gaps().isEmpty()) {
            b.append("未穿透（").append(r.gaps().size()).append(" 处）：\n");
            Map<String, Integer> shown = new LinkedHashMap<>();
            for (Gap g : r.gaps()) {
                if (shown.size() >= 20) {
                    b.append("……其余 ").append(r.gaps().size() - 20).append(" 处略\n");
                    break;
                }
                shown.merge(g.company(), 1, Integer::sum);
                b.append("- ").append(g.company()).append("：").append(g.reason());
                if (g.share() != null) b.append("（涉及目标公司 ").append(Arithmetic.percent(g.share())).append(" 股权）");
                b.append('\n');
            }
        }
        b.append("查询企业 ").append(r.lookups()).append(" 家。以上数字由代码计算，转述时请原样引用，不要自行重算。");
        return b.toString();
    }
}
