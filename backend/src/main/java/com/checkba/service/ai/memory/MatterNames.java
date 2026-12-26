// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.memory;

import com.checkba.model.entity.DocInsightEntity;
import com.checkba.repository.DocInsightEntityRepository;
import com.checkba.repository.ProjectFileTextCacheRepository;
import com.checkba.repository.ProjectMemoryRepository;
import com.checkba.repository.ProjectProfileFieldRepository;
import com.checkba.repository.ProjectRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 一段要记的话是不是只属于这个案件（dev-board#2816）：里面有没有本案名称、当事人名称（全称或字号）、本案编号。
 * 名称取自项目名、项目档案的客户与对方、核心信息卡、解析过的企业，以及读过的项目文件里写着的公司全称。
 * 拿不准时偏向「属于本案」：多留在本案只是少用一次，漏进个人记忆就会出现在别的案件里。
 */
@Component
@RequiredArgsConstructor
public class MatterNames {

    private static final int MAX_FILES = 60;
    private static final Pattern COMPANY = Pattern.compile("[\\u4e00-\\u9fa5（）()]{2,30}?(?:股份有限公司|有限责任公司|有限公司|集团)");
    private static final Pattern COMPANY_END = Pattern.compile("(?:集团)?(?:股份有限公司|有限责任公司|有限公司|股份公司|集团公司|公司|集团)$");
    private static final Pattern COMPANY_END_EN = Pattern.compile(
            "[,\\s]+(?:co\\.?,?\\s*ltd|ltd|limited|llc|inc|corp|corporation|plc|gmbh|s\\.a|company)\\.?$", Pattern.CASE_INSENSITIVE);
    /** 正文里公司名前面常粘着的话。 */
    private static final Pattern LEAD_IN = Pattern.compile("^.*(?:客户|委托人|甲方|乙方|丙方|对方|我方|原告|被告|第三人|申请人|被申请人|关于|以及|并由|由|与|和|及|向|为|是|致|系)");
    private static final Pattern PLACE = Pattern.compile("^(?:中国|(?:北京|上海|天津|重庆|广东|浙江|江苏|山东|四川|湖北|湖南|福建|河南|河北|安徽|辽宁|陕西|"
            + "江西|云南|广西|贵州|山西|吉林|黑龙江|甘肃|海南|宁夏|青海|新疆|西藏|内蒙古|香港|澳门|深圳|广州|杭州|南京|苏州|成都|武汉|西安|厦门|宁波|青岛|大连)(?:省|市)?)");
    private static final Pattern TRADE = Pattern.compile("(?:文化传媒|文化|传媒|科技|网络|信息|技术|电子|印务|印刷|食品|餐饮|物流|运输|贸易|商贸|实业|工业|"
            + "投资|控股|资本|基金|置业|地产|房地产|建设|建筑|工程|咨询|管理|服务|医药|制药|医疗|生物|化工|能源|机械|设备|制造|材料|汽车|服饰|家居|广告|教育|发展)+$");
    /** 项目名里说明是什么事的词，不是名称。 */
    private static final Pattern MATTER_WORDS = Pattern.compile("诉前|诉讼|起诉|上诉|仲裁|执行|调解|沟通|谈判|协商|合同|协议|纠纷|争议|案件|项目|尽职调查|尽调|调查|审查|审核|"
            + "起草|顾问|法律意见书|法律意见|法律服务|法律|律师函|意见书|买卖|租赁|借款|劳动|运输|承揽|加工|印制|许可|商标|专利|著作权|股权|股份|转让|收购|并购|重组|增资|融资|"
            + "投资|上市|破产|清算|侵权|赔偿|日常|常年|专项|关于|资料|材料|文件|测试|新建|临时|对话|工作区");
    /** 没填客户或对方时的占位。 */
    private static final Set<String> PLACEHOLDERS = Set.of("委托客户", "对方/标的主体", "客户", "对方", "我方", "待定", "未知");
    private static final Pattern SPLIT = Pattern.compile("[\\s,，、;；:：/\\\\|·.。\\-—_（）()【】\\[\\]《》“”\"'&+]+|诉|(?<=[\\u4e00-\\u9fa5]{2})[与和及](?=[\\u4e00-\\u9fa5]{2})|案$");
    private static final Set<String> ENGLISH_MATTER_WORDS = Set.of("the", "and", "for", "with", "from", "matter", "case", "contract", "agreement",
            "dispute", "review", "project", "legal", "opinion", "litigation", "arbitration", "claim", "share", "purchase", "sale", "lease", "loan",
            "license", "licence", "advice", "general", "draft", "letter", "letters", "document", "documents", "files", "due", "diligence", "test", "new", "untitled",
            "workspace", "chat", "nda", "employment", "services", "service", "company", "group", "limited", "corporation");
    /** 法院案号：与名称无关，也只属于某一案。 */
    private static final Pattern COURT_NUMBER = Pattern.compile("[（(〔\\[]\\s*20\\d{2}\\s*[)）〕\\]]\\s*[\\u4e00-\\u9fa5]{1,3}\\s*\\d{0,6}\\s*[民刑行执破知商财仲][\\u4e00-\\u9fa5]{0,4}\\s*第?\\s*\\d+\\s*号");

    private final ProjectRepository projects;
    private final ProjectProfileFieldRepository profiles;
    private final ProjectMemoryRepository cards;
    private final DocInsightEntityRepository insights;
    private final ProjectFileTextCacheRepository texts;

    /** 找到的第一个属于本案的词；没有就是空。before 里本来就有的不算（用户以前写进去的不动）。 */
    public Optional<String> foundIn(Long projectId, String text, String before) {
        if (projectId == null || text == null || text.isBlank()) return Optional.empty();
        String old = before == null ? "" : before;
        Matcher number = COURT_NUMBER.matcher(text);
        if (number.find() && !old.contains(number.group())) return Optional.of(number.group());
        for (String name : names(projectId)) {
            if (contains(text, name) && !contains(old, name)) return Optional.of(name);
        }
        return Optional.empty();
    }

    private Set<String> names(Long projectId) {
        Set<String> out = new LinkedHashSet<>();
        projects.findById(projectId).ifPresent(p -> {
            if (!p.isHiddenWorkspace()) addMatterName(out, p.getName());
            addParty(out, p.getListedCompanyName());
            addParty(out, p.getTargetCompanyName());
        });
        for (String field : List.of("client", "counterparty")) {
            profiles.findByProjectIdAndFieldKey(projectId, field).map(f -> f.getFieldValue()).ifPresent(v -> addMatterName(out, v));
        }
        cards.findByProjectId(projectId).ifPresent(c -> {
            addParty(out, c.getListedCompany());
            addParty(out, c.getTargetCompany());
            if (c.getParties() != null) c.getParties().stream().filter(java.util.Objects::nonNull).forEach(p -> addParty(out, p.get("name")));
        });
        insights.findTop200ByProjectIdOrderByIdDesc(projectId).stream()
                .filter(e -> DocInsightEntity.KIND_COMPANY.equals(e.getKind())).forEach(e -> addParty(out, e.getName()));
        for (String body : texts.findTextsOfProject(projectId, PageRequest.of(0, MAX_FILES))) {
            Matcher m = COMPANY.matcher(body == null ? "" : body);
            while (m.find()) addParty(out, LEAD_IN.matcher(m.group()).replaceFirst(""));
        }
        return out;
    }

    /** 当事人：全称、去掉公司字样与地名的字号、再去掉行业词的简称。 */
    static void addParty(Set<String> out, String raw) {
        if (raw == null) return;
        String name = raw.strip();
        String brand = PLACE.matcher(COMPANY_END.matcher(COMPANY_END_EN.matcher(name).replaceFirst("")).replaceFirst("")).replaceFirst("")
                .replaceAll("[（(][^）)]*[）)]", "").strip();
        add(out, name);
        add(out, brand);
        add(out, TRADE.matcher(brand).replaceFirst(""));
    }

    /** 项目名与档案里的客户、对方：可能写着几个名称和是什么事。 */
    static void addMatterName(Set<String> out, String raw) {
        if (raw == null) return;
        add(out, raw.strip());
        for (String piece : SPLIT.split(MATTER_WORDS.matcher(raw).replaceAll(" "))) addParty(out, piece);
    }

    private static void add(Set<String> out, String name) {
        if (name == null) return;
        String n = name.strip();
        if (n.chars().anyMatch(c -> c >= 0x4e00 && c <= 0x9fa5)) {
            if (n.length() >= 2 && !PLACEHOLDERS.contains(n) && !MATTER_WORDS.matcher(n).matches() && !TRADE.matcher(n).matches() && !PLACE.matcher(n).matches()) out.add(n);
        } else if (n.length() >= 3 && n.chars().anyMatch(Character::isLetter) && !ENGLISH_MATTER_WORDS.contains(n.toLowerCase(Locale.ROOT))) {
            out.add(n);
        }
    }

    private static boolean contains(String text, String name) {
        if (name.chars().anyMatch(c -> c >= 0x4e00 && c <= 0x9fa5)) return text.contains(name);
        return Pattern.compile("(?<![\\p{L}\\p{N}])" + Pattern.quote(name) + "(?![\\p{L}\\p{N}])", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(text).find();
    }
}
