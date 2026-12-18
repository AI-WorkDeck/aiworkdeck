// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.vault;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 存入团队知识库前找出并替换文件里明确出现的当事人名称（dev-board#2472，知识库方案 A）。
 *
 * <p>只认两类写法：带组织形式后缀的全称（「…有限公司」「…律师事务所」「… Co., Ltd.」），以及全称后面
 * 「（以下简称“…”）」定义的简称；另加项目上登记的公司名。地址、金额、联系人等不在这里处理，界面上指向
 * 「文件脱敏」工具细查。每个当事人按出现顺序换成〔甲方名称〕〔乙方名称〕…，简称跟它的全称用同一个占位。
 */
public final class VaultClientNames {

    /** 全称：2–30 个汉字/字母/括号，以组织形式结尾。 */
    private static final Pattern ZH_ORG = Pattern.compile(
            "[\\p{IsHan}A-Za-z0-9（）()]{2,30}?(?:股份有限公司|有限责任公司|有限公司|集团公司|合伙企业（有限合伙）|合伙企业|律师事务所|会计师事务所|研究院|银行)");
    private static final Pattern EN_ORG = Pattern.compile(
            "\\b(?:[A-Z][A-Za-z&'\\-]*\\s+){1,6}(?:Co\\.,?\\s*Ltd\\.?|Limited|Ltd\\.?|Inc\\.?|LLC|LLP|Corporation|Corp\\.?|GmbH|PLC)");
    /** 全称后 40 字以内的「以下简称“X”」「下称"X"」「hereinafter "X"」。 */
    private static final Pattern ALIAS = Pattern.compile(
            "(?:以下简称|以下称|下称|简称)\\s*[:：]?\\s*[“\"「『]([^”\"」』]{2,12})[”\"」』]|hereinafter(?:\\s+referred\\s+to\\s+as)?\\s*[“\"]([^”\"]{2,30})[”\"]");
    /** 不算当事人的泛称（否则「本公司」「银行」会被当成名字）。 */
    private static final List<String> GENERIC = List.of("本公司", "该公司", "贵公司", "我公司", "对方公司", "目标公司",
            "有限公司", "股份有限公司", "银行", "甲方", "乙方", "丙方", "双方", "各方", "披露方", "接收方");

    public record Party(String name, List<String> aliases) {}

    private VaultClientNames() {
    }

    /** 文本里出现的当事人（按首次出现排序），extra = 项目上登记的公司名（文中确实出现才算）。 */
    public static List<Party> detect(String text, List<String> extra) {
        String t = text == null ? "" : text;
        Map<String, Integer> first = new LinkedHashMap<>();
        Map<String, List<String>> aliases = new LinkedHashMap<>();
        collect(t, ZH_ORG, first);
        collect(t, EN_ORG, first);
        if (extra != null) {
            for (String e : extra) {
                if (e == null) continue;
                String n = e.trim();
                if (n.length() >= 2 && !GENERIC.contains(n) && t.contains(n)) first.putIfAbsent(n, t.indexOf(n));
            }
        }
        // 中文没有空格分词，「本协议由东岳电子有限公司」会整段命中；同一名称在别处（如抬头「甲方：」后）
        // 干净出现过时，带前缀的那条以它结尾——只留干净的
        List<String> names = new ArrayList<>(first.keySet());
        names.removeIf(n -> names.stream().anyMatch(o -> !o.equals(n) && n.endsWith(o)));
        for (String n : names) aliases.put(n, new ArrayList<>());
        Matcher m = ALIAS.matcher(t);
        while (m.find()) {
            String alias = (m.group(1) != null ? m.group(1) : m.group(2)).trim();
            if (alias.length() < 2 || GENERIC.contains(alias)) continue;
            String owner = null;
            int best = -1;
            for (String n : names) {
                int at = t.lastIndexOf(n, m.start());
                if (at >= 0 && m.start() - (at + n.length()) <= 40 && at > best) {
                    best = at;
                    owner = n;
                }
            }
            if (owner != null && !owner.equals(alias) && !aliases.get(owner).contains(alias)) aliases.get(owner).add(alias);
        }
        names.sort(Comparator.comparingInt(first::get));
        List<Party> out = new ArrayList<>();
        for (String n : names) out.add(new Party(n, List.copyOf(aliases.get(n))));
        return out;
    }

    /**
     * 补上常见简称：中文全称前 4 个字（「东岳电子科技股份有限公司」→「东岳电子」），文件名、笔记名常用这种写法。
     * 只在要替换时使用，全称至少 8 个汉字才补，避免把「北京公司」之类太短的前缀当简称。
     */
    public static List<Party> withShortForms(List<Party> parties) {
        List<Party> out = new ArrayList<>();
        for (Party p : parties) {
            List<String> aliases = new ArrayList<>(p.aliases());
            String n = p.name();
            // 公司名 = 地名 + 字号 + 行业 + 组织形式：先去掉开头的行政区划（「北京市」「海淀区」），简称取字号起的 4 个字。
            // 「北京市海淀区星辰科技有限公司」→「星辰科技」，不会取成「北京市海」误伤「北京市海淀区人民法院」
            String rest = n;
            for (int i = 0; i < 3; i++) {
                java.util.regex.Matcher m = LEADING_PLACE.matcher(rest);
                if (!m.find()) break;
                rest = rest.substring(m.end());
            }
            if (n.length() >= 8 && rest.length() >= 6 && rest.substring(0, 4).codePoints().allMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN)) {
                String shortForm = rest.substring(0, 4);
                if (!GENERIC.contains(shortForm) && !aliases.contains(shortForm)) aliases.add(shortForm);
            }
            out.add(new Party(n, List.copyOf(aliases)));
        }
        return out;
    }

    private static final java.util.regex.Pattern LEADING_PLACE =
            java.util.regex.Pattern.compile("^\\p{IsHan}{1,5}?(?:省|自治区|市|区|县)(?=\\p{IsHan}{4})");

    /** 当事人表：文中识别出的 + 项目登记的公司名（不论正文里有没有出现；空白文本、模板也要挡住项目名）。 */
    public static List<Party> withProjectCompanies(List<Party> parties, List<String> projectCompanies) {
        List<Party> all = new ArrayList<>(parties);
        for (String c : projectCompanies == null ? List.<String>of() : projectCompanies) {
            String n = c == null ? "" : c.trim();
            if (n.isEmpty() || all.stream().anyMatch(p -> p.name().equals(n) || p.aliases().contains(n))) continue;
            all.add(new Party(n, List.of()));
        }
        return all;
    }

    /** 写进知识库的正文、笔记名、来源（dev-board#2472）。 */
    public record Scrubbed(String markdown, String name, String source, boolean replaced, List<Party> bodyParties) {}

    /**
     * 存入知识库前把客户名称去掉：全称、文中简称、4 字简称（「东岳电子保密协议」这类标题与文件名），
     * 4 字简称不取含行政区划字的前缀（见 withShortForms）。
     * 团队库的来源只留文件名：项目名、文件夹名常带客户名称，且项目已由 awd-source-project 记下；
     * 团队库里笔记名与来源不论是否勾选替换都要换。
     */
    public static Scrubbed scrub(String markdown, String name, String fileName, String fullSource,
                                 List<Party> detected, List<String> projectCompanies,
                                 boolean team, boolean replaceBody, boolean english) {
        List<Party> body = withProjectCompanies(detected, projectCompanies);
        List<Party> names = withShortForms(body);
        boolean replaced = replaceBody && !body.isEmpty();
        boolean scrubNames = team || replaced;
        return new Scrubbed(
                replaced ? replace(markdown, names, english) : markdown,
                scrubNames ? replace(name, names, english) : name,
                team ? replace(fileName, names, english) : (replaced ? replace(fullSource, names, english) : fullSource),
                replaced, body);
    }

    /** 按顺序把当事人换成占位（全称和简称同一个占位；长的先换，避免全称被简称切开）。 */
    public static String replace(String text, List<Party> parties, boolean english) {
        if (text == null || parties == null || parties.isEmpty()) return text;
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < parties.size(); i++) {
            String ph = placeholder(i, english);
            map.put(parties.get(i).name(), ph);
            for (String a : parties.get(i).aliases()) map.putIfAbsent(a, ph);
        }
        List<String> keys = new ArrayList<>(map.keySet());
        keys.sort(Comparator.comparingInt(String::length).reversed());
        String out = text;
        // 先换成不会互相命中的临时记号，再换成占位，免得「〔甲方名称〕」里的字被后面的名字再命中
        for (int i = 0; i < keys.size(); i++) out = out.replace(keys.get(i), "\u0000" + i + "\u0000");
        for (int i = 0; i < keys.size(); i++) out = out.replace("\u0000" + i + "\u0000", map.get(keys.get(i)));
        return out;
    }

    static String placeholder(int i, boolean english) {
        String[] zh = {"甲", "乙", "丙", "丁", "戊", "己", "庚", "辛", "壬", "癸"};
        if (english) {
            String letter = i < 26 ? String.valueOf((char) ('A' + i)) : String.valueOf(i + 1);
            return "[Party " + letter + " name]";
        }
        return "〔" + (i < zh.length ? zh[i] : String.valueOf(i + 1)) + "方名称〕";
    }

    private static void collect(String t, Pattern p, Map<String, Integer> first) {
        Matcher m = p.matcher(t);
        while (m.find()) {
            String n = m.group().trim();
            // 去掉前面粘上的「与」「和」「及」「由」等连接字（中文没有空格分词）
            String prev;
            do {
                prev = n;
                n = n.replaceFirst("^(?:本协议|本合同|本约|双方|特此|同意|授权|委托|约定|与|和|及|由|向|对|被|将|为|是|甲方|乙方|丙方|委托方|受托方|买方|卖方|披露方|接收方)", "");
            } while (!n.equals(prev));
            if (n.length() < 4 || GENERIC.contains(n)) continue;
            first.putIfAbsent(n, m.start() + (m.group().length() - n.length()));
        }
    }
}
