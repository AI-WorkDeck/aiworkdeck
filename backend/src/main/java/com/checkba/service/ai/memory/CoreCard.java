// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.memory;

import com.checkba.model.entity.MemoryEntry;
import com.checkba.model.entity.ProjectMemory;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 项目核心信息卡（{@link ProjectMemory}）与它的来源记忆对账（dev-board#2816）。卡上的结论、要点、日期、法规是保存项目记忆时
 * 抄的一份，用户在记忆页看不到这份；来源删了或改了，抄的那份也不能再用。
 *
 * <p>结论与要点只有「保存项目记忆」这一个写入者，没有来源就是过时的。日期与法规在 0.38.2 及以前还由对话抽取写过，
 * 那两种写法（「日期1」、只有《…》第…条）没有来源可对，留着不猜。
 */
final class CoreCard {

    private static final Pattern EXTRACTED_DATE_KEY = Pattern.compile("日期\\d+");
    private static final Pattern EXTRACTED_REF = Pattern.compile("《[^》]+》(?:第[一二三四五六七八九十百千]+条)?");

    private CoreCard() {}

    /** 卡上要与来源对的那些名称。 */
    static Set<String> sourceKeys(ProjectMemory pm) {
        Set<String> keys = new HashSet<>();
        if (pm.getKeyVariables() != null) keys.addAll(pm.getKeyVariables().keySet());
        if (pm.getKeyDates() != null) keys.addAll(pm.getKeyDates().keySet());
        if (pm.getCheckConclusions() != null) {
            pm.getCheckConclusions().stream().filter(Objects::nonNull).map(c -> c.get("topic")).filter(Objects::nonNull).forEach(keys::add);
        }
        return keys;
    }

    static boolean hasRefs(ProjectMemory pm) {
        return pm.getLegalRefs() != null && !pm.getLegalRefs().isEmpty();
    }

    /** 只留还有来源的行。返回新对象，不改传入的（它可能正被 JPA 管理）。living：本项目现存的项目级记忆。 */
    static ProjectMemory current(ProjectMemory pm, Collection<MemoryEntry> living) {
        Set<String> lines = new HashSet<>();
        Set<String> refs = new HashSet<>();
        for (MemoryEntry e : living) {
            lines.add(line(key(e), value(e)));
            refs.add(ref(key(e), value(e)));
        }
        ProjectMemory out = copy(pm);
        if (pm.getKeyVariables() != null) {
            Map<String, String> kept = new LinkedHashMap<>(pm.getKeyVariables());
            kept.entrySet().removeIf(e -> !lines.contains(line(e.getKey(), e.getValue())));
            out.setKeyVariables(kept);
        }
        if (pm.getKeyDates() != null) {
            Map<String, String> kept = new LinkedHashMap<>(pm.getKeyDates());
            kept.entrySet().removeIf(e -> !EXTRACTED_DATE_KEY.matcher(e.getKey()).matches() && !lines.contains(line(e.getKey(), e.getValue())));
            out.setKeyDates(kept);
        }
        if (pm.getCheckConclusions() != null) {
            out.setCheckConclusions(new ArrayList<>(pm.getCheckConclusions().stream()
                    .filter(c -> c != null && lines.contains(line(c.get("topic"), c.get("conclusion")))).toList()));
        }
        if (pm.getLegalRefs() != null) {
            out.setLegalRefs(new ArrayList<>(pm.getLegalRefs().stream()
                    .filter(r -> r != null && (refs.contains(r) || EXTRACTED_REF.matcher(r).matches())).toList()));
        }
        return out;
    }

    /** 一条记忆删了或改了：把它抄上去的那几处拿掉。另有一条现存的记忆写着同样的内容时不动。返回有没有改。 */
    static boolean takeOut(ProjectMemory pm, String key, String value, Collection<MemoryEntry> living) {
        if (living.stream().anyMatch(e -> line(key(e), value(e)).equals(line(key, value)))) return false;
        boolean changed = false;
        if (pm.getKeyVariables() != null && value.equals(pm.getKeyVariables().get(key))) {
            Map<String, String> kept = new LinkedHashMap<>(pm.getKeyVariables());
            kept.remove(key);
            pm.setKeyVariables(kept);
            changed = true;
        }
        if (pm.getKeyDates() != null && value.equals(pm.getKeyDates().get(key))) {
            Map<String, String> kept = new LinkedHashMap<>(pm.getKeyDates());
            kept.remove(key);
            pm.setKeyDates(kept);
            changed = true;
        }
        if (pm.getCheckConclusions() != null) {
            List<Map<String, String>> kept = new ArrayList<>(pm.getCheckConclusions());
            if (kept.removeIf(c -> c != null && key.equals(c.get("topic")) && value.equals(c.get("conclusion")))) {
                pm.setCheckConclusions(kept);
                changed = true;
            }
        }
        if (pm.getLegalRefs() != null) {
            List<String> kept = new ArrayList<>(pm.getLegalRefs());
            if (kept.remove(ref(key, value))) {
                pm.setLegalRefs(kept);
                changed = true;
            }
        }
        return clearField(pm, key, value) || changed;
    }

    /** 名称、标的、交易结构这几栏：与 {@code MemoryManager#consolidateIntoProjectMemoryTx} 认同样的名称。 */
    private static boolean clearField(ProjectMemory pm, String key, String value) {
        switch (key.toLowerCase(Locale.ROOT).replaceAll("[\\s_\\-：:]", "")) {
            case "projectname", "项目名称", "项目名", "案件名称" -> { if (value.equals(pm.getProjectName())) { pm.setProjectName(null); return true; } }
            case "projecttype", "项目类型", "交易类型", "案件类型" -> { if (value.equals(pm.getProjectType())) { pm.setProjectType(null); return true; } }
            case "listedcompany", "上市公司", "上市公司名称" -> { if (value.equals(pm.getListedCompany())) { pm.setListedCompany(null); return true; } }
            case "targetcompany", "标的公司", "目标公司", "标的企业" -> { if (value.equals(pm.getTargetCompany())) { pm.setTargetCompany(null); return true; } }
            case "transactionstructure", "交易结构", "交易方案" -> { if (value.equals(pm.getTransactionStructure())) { pm.setTransactionStructure(null); return true; } }
            case "transactionamount", "交易金额", "交易对价", "标的金额" -> {
                try {
                    if (pm.getTransactionAmount() != null
                            && pm.getTransactionAmount().compareTo(new BigDecimal(value.replaceAll("[^\\d.]", ""))) == 0) {
                        pm.setTransactionAmount(null);
                        return true;
                    }
                } catch (NumberFormatException ignored) {
                    // 写入时同样解析不出来，卡上没有这一栏
                }
            }
            default -> { }
        }
        return false;
    }

    static String key(MemoryEntry e) {
        return e.getMemoryKey() == null ? "" : e.getMemoryKey().trim();
    }

    static String value(MemoryEntry e) {
        return MemoryManager.cleanMemoryValue(e.getMemoryValue());
    }

    private static String line(String key, String value) {
        return key + "\n" + value;
    }

    /** 法规那一栏的写法，与写入时一致。 */
    static String ref(String key, String value) {
        return value.contains(key) ? value : key + ": " + value;
    }

    private static ProjectMemory copy(ProjectMemory pm) {
        ProjectMemory out = new ProjectMemory();
        org.springframework.beans.BeanUtils.copyProperties(pm, out);
        return out;
    }
}
