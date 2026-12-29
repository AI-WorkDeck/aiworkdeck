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
    private static final int MAX_BRAND = 12;
    private static final Pattern COMPANY = Pattern.compile("[\\u4e00-\\u9fa5（）()]{2,30}?(?:(?:集团)?(?:股份有限公司|有限责任公司|有限公司)|集团)");
    /** 项目名里的公司全称连同后面的「与」：「某某有限公司与星桥文化」的对方是「星桥文化」。 */
    private static final Pattern COMPANY_AND = Pattern.compile(COMPANY.pattern() + "[与和及]?");
    private static final Pattern COMPANY_END = Pattern.compile("(?:集团)?(?:股份有限公司|有限责任公司|有限公司|股份公司|集团公司|公司|集团)$");
    private static final Pattern COMPANY_END_EN = Pattern.compile(
            "(?<![,\\s])[,\\s]++(?:co\\.?,?\\s*ltd|ltd|limited|llc|inc|corp|corporation|plc|gmbh|s\\.a|company)\\.?$", Pattern.CASE_INSENSITIVE);
    /** 正文里公司名前面常粘着的话。字号里也可能有这些字，所以粘着的和去掉的两种都当候选。 */
    private static final Pattern LEAD_IN = Pattern.compile("客户|委托人|甲方|乙方|丙方|对方|我方|原告|被告|第三人|申请人|关于|以及|委托|代表|由|与|和|及|向|为|是|致|系|给");
    private static final Pattern PLACE = Pattern.compile("^(?:中国|(?:北京|上海|天津|重庆|广东|浙江|江苏|山东|四川|湖北|湖南|福建|河南|河北|安徽|辽宁|陕西|"
            + "江西|云南|广西|贵州|山西|吉林|黑龙江|甘肃|海南|宁夏|青海|新疆|西藏|内蒙古|香港|澳门|深圳|广州|杭州|南京|苏州|成都|武汉|西安|厦门|宁波|青岛|大连)(?:省|市)?)");
    /** 每一项都不能由另外几项拼成（「文化传媒」由后面的 + 覆盖），否则回溯会指数增长。 */
    private static final Pattern TRADE = Pattern.compile("(?:文化|传媒|科技|网络|信息|技术|电子|印务|印刷|食品|餐饮|物流|运输|贸易|商贸|实业|工业|"
            + "投资|控股|资本|基金|置业|地产|房地产|建设|建筑|工程|咨询|管理|服务|医药|制药|医疗|生物|化工|能源|机械|设备|制造|材料|汽车|服饰|家居|广告|教育|发展|银行|保险|证券|信托|酒店|饭店|宾馆|电器|家具|百货|超市|药业|纺织|钢铁|环保|农业|旅游)+$");
    /** 说的是一类公司，不是哪一家。 */
    private static final Pattern NOT_ONE = Pattern.compile("(?:^|为|是|系)(?:一家|一人|某|该|本|其|另|各|任何|其他|全资|控股|依法|设立|成立|注册|性质|类型|形式|有限|股份|国有|外商|民营|母|子|分)");
    /** 项目名里说明是什么事的词，不是名称。长的在前。 */
    private static final Pattern MATTER_WORDS = Pattern.compile("不正当竞争|不当得利|机动车|交通事故|个人信息|法律意见书|尽职调查|竞业限制|建设工程|"
            + "诉前|诉讼|起诉|上诉|投诉|申诉|反诉|应诉|胜诉|败诉|诉求|仲裁|执行|调解|沟通|谈判|协商|合同|协议|纠纷|争议|案件|案卷|项目|尽调|调查|审查|审核|核查|"
            + "起草|顾问|法律意见|法律服务|法律|律师函|意见书|买卖|租赁|借款|借贷|民间|劳动|劳务|运输|承揽|加工|印制|许可|商标|专利|著作权|知识产权|股权|股份|股东|转让|收购|并购|合并|分立|重组|增资|融资|出资|"
            + "投资|上市|破产|清算|解散|侵权|赔偿|损害|日常|常年|专项|关于|资料|材料|文件|测试|新建|临时|对话|工作区|房屋|土地|房产|房地产|车辆|商品|货物|产品|设备|服务|"
            + "离婚|婚姻|继承|抚养|赡养|家事|医疗|人身|名誉|隐私|垄断|行政|刑事|民事|商事|海事|海商|保险|票据|证券|信托|担保|抵押|质押|保证|施工|装修|物业|供应|采购|销售|代理|居间|中介|委托|合伙|"
            + "章程|决议|债权|债务|追偿|代位|撤销|确认|返还|工伤|工资|薪酬|竞业|保密|客户|处理|咨询|培训|制度|手册|员工|用工|管理|合规|数据|年度|季度|月度|更新|内部|外部|模板|范本|样本|示例|一审|二审|再审|"
            + "银行|公司|工程|建设|贷款|金融|网络|平台|广告|特许|经营|加盟|技术|开发|软件|标书|招标|投标|政府|国有|资产|评估|审计|税务|备案|登记|报告|清单|目录|汇总|全部|其他|我的|个人");
    /** 没填客户或对方时的占位。 */
    private static final Set<String> PLACEHOLDERS = Set.of("委托客户", "对方/标的主体", "客户", "对方", "我方", "待定", "未知");
    /** 也有公司拿来当字号的常用词：单凭这两个字认不出是哪一家。 */
    private static final Set<String> COMMON = Set.of("诚信", "联合", "创新", "统一", "标准", "国际", "中华", "合作", "共同", "公平", "公正", "专业", "平等", "安全",
            "信用", "第一", "全球", "世界", "未来", "时代", "天下", "一家", "普通", "规范");
    /** 只取开头两个字时才去掉的地名：不在 PLACE 里的城市，和写明「省、市、县」的。 */
    private static final Pattern MORE_PLACE = Pattern.compile("^(?:(?:珠海|佛山|东莞|无锡|常州|南通|嘉兴|绍兴|温州|金华|合肥|福州|泉州|济南|烟台|郑州|长沙|南昌|昆明|贵阳|南宁|海口|"
            + "石家庄|太原|沈阳|长春|哈尔滨|兰州|银川|西宁|拉萨|台湾|呼和浩特|乌鲁木齐)(?:市)?|[\\u4e00-\\u9fa5]{2,3}(?:省|县|(?<![超上股城门])市))");
    /** 长名称的开头两个字如果是这些，说的多半不是哪一家：写作习惯里常有。 */
    private static final Set<String> NOT_AN_OPENING = Set.of("人民", "中心", "国家", "社会", "城市", "家用", "商业", "大型", "小型", "全国", "地方", "华东", "华南", "华北", "华中", "西南", "西北", "东北",
            "双方", "各方", "对方", "我方", "贵方", "贵司", "我司", "关于", "以及", "委托", "代表", "原告", "被告", "甲方", "乙方", "丙方", "律师", "法院", "法务", "法官", "函件", "正文", "标题", "金额", "日期", "落款",
            "附件", "条款", "违约", "称呼", "抬头", "编号", "文号", "根据", "按照", "以下", "上述", "所有", "每次", "以后", "需要", "应当", "可以", "不要", "已经", "发送", "回复", "通知", "说明", "要求", "建议", "意见",
            "首次", "第二", "第三", "第四", "跨境", "线上", "线下", "电子", "书面", "英文", "中文", "重大", "一般", "特别", "公共", "学校", "医院", "大学", "小区", "业主", "某某", "有关", "相关",
            "大写", "小写", "全称", "简称", "括号", "空格", "格式", "模板", "常用", "末尾", "开头", "结尾", "首行", "末行", "字号", "字体", "抄送", "语气");
    /** 去掉行业词只剩这一个字时，说的是哪一类（「新能源」「大酒店」「旧家具」），不是哪一家。 */
    private static final String KIND_CHARS = "大小新老旧废高低轻重粗精微光软硬水电热冷风氢核油煤盐茶酒奶菜药钢铁木石家农民商军公私车船机"
            + "一二两三四五几多每各全原现前后此这我你他她双单上下内外省市县区有无用在对的以由与和及向为是致系给";
    private static final Pattern SPLIT = Pattern.compile("[\\s,，、;；:：/\\\\|·.。\\-—_（）()【】\\[\\]《》“”\"'&+]+|诉|(?<=[\\u4e00-\\u9fa5]{2})[与和及](?=[\\u4e00-\\u9fa5]{2})|案$");
    private static final Pattern SPLIT_EN = Pattern.compile("\\s+(?:v|vs|versus|and|re)\\.?\\s+|[,;:/|()\\[\\]\"“”&+]+|\\s[-–—]\\s", Pattern.CASE_INSENSITIVE);
    private static final Set<String> ENGLISH_MATTER_WORDS = new java.util.HashSet<>(List.of(("the and for with from of on in to by matter case contract agreement dispute review project legal opinion litigation arbitration "
            + "claim claims share shares stock asset assets purchase sale sales lease leasing loan license licence licensing advice general draft letter letters document documents file files due diligence "
            + "test new untitled workspace chat nda employment services service company group limited corporation acquisition merger mergers supply supplier distribution employee employees employer handbook "
            + "policy policies update updates manual template templates form forms joint venture investment financing finance facility credit bank banking insurance property real estate construction building "
            + "trademark patent copyright intellectual software technology data privacy protection security compliance regulatory tax audit corporate commercial civil criminal family divorce estate probate "
            + "injury debt collection recovery bankruptcy insolvency restructuring shareholder shareholders board meeting minutes consulting advisory management master framework amendment addendum termination "
            + "settlement mediation appeal hearing court trial evidence research memo memorandum report annual quarterly monthly internal external client customer vendor counterparty my our all other misc "
            + "international national global first second phase part series round seed fund partnership partners franchise agency marketing advertising import export shipping transport logistics").split(" ")));
    /** 法院案号：与名称无关，也只属于某一案。 */
    private static final Pattern COURT_NUMBER = Pattern.compile("[（(〔\\[]\\s*+20\\d{2}\\s*+[)）〕\\]]\\s*+[\\u4e00-\\u9fa5]{1,3}\\s*+(?:\\d{1,6}\\s*+)?[民刑行执破知商财仲][\\u4e00-\\u9fa5]{0,4}\\s*+(?:第\\s*+)?\\d++\\s*+号");

    private final ProjectRepository projects;
    private final ProjectProfileFieldRepository profiles;
    private final ProjectMemoryRepository cards;
    private final DocInsightEntityRepository insights;
    private final ProjectFileTextCacheRepository texts;

    /** 找到的第一个属于本案的词；没有就是空。before 里本来就有的不算（用户以前写进去的不动）。 */
    public Optional<String> foundIn(Long projectId, String text, String before) {
        if (projectId == null || text == null || text.isBlank()) return Optional.empty();
        // 随手对话、独立文件不是案件：没有「本案」可留
        if (projects.findById(projectId).map(com.checkba.model.entity.Project::isHiddenWorkspace).orElse(false)) return Optional.empty();
        String old = before == null ? "" : before;
        Matcher number = COURT_NUMBER.matcher(text);
        if (number.find() && !old.contains(number.group())) return Optional.of(number.group());
        for (String name : names(projectId)) {
            if (contains(text, name) && !contains(old, name)) return Optional.of(name);
        }
        return Optional.empty();
    }

    private Set<String> names(Long projectId) {
        Set<String> out = ownNames(projectId);
        addOpenings(out);
        for (String body : texts.findTextsOfProject(projectId, PageRequest.of(0, MAX_FILES))) {
            Matcher m = COMPANY.matcher(body == null ? "" : body);
            while (m.find()) addFromText(out, m.group());
        }
        return out;
    }

    private Set<String> ownNames(Long projectId) {
        Set<String> out = new LinkedHashSet<>();
        projects.findById(projectId).ifPresent(p -> {
            addMatterName(out, p.getName());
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
        return out;
    }

    /**
     * 人们平时只说名称的开头两个字：「栖山假日酒店」说成「栖山」。四个字以上的才取，开头的地名先去掉。
     * 正文里抓到的公司名不取：前面常粘着别的话，开头两个字会是「双方」「根据」。
     */
    static void addOpenings(Set<String> out) {
        for (String name : List.copyOf(out)) {
            if (!isHan(name) || shortName(brand(name)).length() < 2) continue; // 简称不够格、只认全称的，不往下截
            String rest = name;
            for (int i = 0; i < 3; i++) rest = MORE_PLACE.matcher(PLACE.matcher(rest).replaceFirst("")).replaceFirst("");
            String opening = rest.length() >= 4 ? rest.substring(0, 2) : rest.equals(name) ? "" : rest;
            if (!NOT_AN_OPENING.contains(opening) && opening.codePoints().allMatch(c -> c >= 0x4e00 && c <= 0x9fa5)) add(out, opening);
        }
    }

    /** 正文里的公司名：前面可能粘着「甲方为」，也可能字号里本来就有「和」「为」，两种读法都收。 */
    static void addFromText(Set<String> out, String found) {
        addParty(out, found);
        Matcher lead = LEAD_IN.matcher(found);
        int wordEnd = -1;
        while (lead.find()) {
            // 单个的「系」「向」可能就在词中间（「系统工程」截成「统工程」）：接在「甲方」这类词后面的才算一定是前话
            boolean surely = lead.end() - lead.start() > 1 || lead.start() == wordEnd;
            if (surely) wordEnd = lead.end();
            addParty(out, found.substring(lead.end()), surely);
        }
    }

    /** 当事人：全称、去掉公司字样与地名的字号、再去掉行业词的简称。剩不下名字的（「有限责任公司」「投资有限公司」）不是哪一家。 */
    static void addParty(Set<String> out, String raw) {
        addParty(out, raw, true);
    }

    private static void addParty(Set<String> out, String raw, boolean wholeWord) {
        if (raw == null) return;
        String name = raw.strip();
        String brand = brand(name);
        String shortName = shortName(brand);
        if (brand.isEmpty() || NOT_ONE.matcher(brand).find() || isHan(brand) && brand.length() > MAX_BRAND) return;
        if (shortName.length() < 2) {
            addWhole(out, name, brand, shortName, wholeWord);
            return;
        }
        add(out, name);
        add(out, brand);
        add(out, shortName);
    }

    /**
     * 简称不够两个字的：全称照样只指这一家（「山东钢铁集团有限公司」「甲酒店有限公司」），不能跟着简称一起丢。
     * 去掉公司字样的叫法，要有地名或像字号的字才收；两样都没有的（「投资有限公司」）仍然不是哪一家。
     */
    private static void addWhole(Set<String> out, String name, String brand, String shortName, boolean wholeWord) {
        if (!isHan(name)) {
            if (!shortName.equals("A") && shortName.chars().allMatch(c -> Character.isUpperCase(c) || Character.isDigit(c))) add(out, name.replaceAll("[.,]+$", ""));
            return;
        }
        String core = COMPANY_END.matcher(name).replaceFirst("");
        boolean placed = brand.length() > 1 && PLACE.matcher(core).find();
        boolean named = !shortName.isEmpty() && !KIND_CHARS.contains(shortName);
        if (placed || named || !shortName.isEmpty() && !core.equals(name)) add(out, name);
        if (wholeWord && (placed || named)) add(out, core);
        if (wholeWord && named) add(out, brand);
    }

    private static String brand(String name) {
        return PLACE.matcher(COMPANY_END.matcher(COMPANY_END_EN.matcher(name).replaceFirst("")).replaceFirst("")).replaceFirst("")
                .replaceAll("[（(][^）)]*[）)]", "").strip();
    }

    private static String shortName(String brand) {
        return TRADE.matcher(brand).replaceFirst("").strip();
    }

    /** 项目名与档案里的客户、对方：可能写着几个名称和是什么事。 */
    static void addMatterName(Set<String> out, String raw) {
        if (raw == null || raw.isBlank()) return;
        String name = raw.strip();
        if (!isHan(name)) {
            for (String side : SPLIT_EN.split(name)) {
                if (COMPANY_END_EN.matcher(side.strip()).find()) addParty(out, side);
                for (String word : side.strip().split("\\s+")) {
                    if (word.length() >= 3 && Character.isUpperCase(word.charAt(0))) add(out, word.replaceAll("[.,'’]s?$", ""));
                }
            }
            return;
        }
        Matcher company = COMPANY.matcher(name);
        while (company.find()) addFromText(out, company.group());
        for (String piece : SPLIT.split(MATTER_WORDS.matcher(COMPANY_AND.matcher(name).replaceAll(" ")).replaceAll(" "))) addParty(out, piece);
    }

    private static boolean isHan(String text) {
        return text.chars().anyMatch(c -> c >= 0x4e00 && c <= 0x9fa5);
    }

    private static void add(Set<String> out, String name) {
        String n = name == null ? "" : name.strip();
        if (isHan(n)) {
            if (n.length() >= 2 && !PLACEHOLDERS.contains(n) && !COMMON.contains(n) && !MATTER_WORDS.matcher(n).replaceAll("").isBlank()
                    && !TRADE.matcher(n).matches() && !PLACE.matcher(n).matches()) out.add(n);
        } else if (n.length() >= 3 && n.chars().anyMatch(Character::isLetter) && !ENGLISH_MATTER_WORDS.contains(n.toLowerCase(Locale.ROOT))) {
            out.add(n);
        }
    }

    /** 英文按整词、分大小写：普通词（supply、smith）写在习惯里时是小写。紧挨着的汉字不算同一个词（「给Northwind的函」）。 */
    private static boolean contains(String text, String name) {
        if (isHan(name)) return text.contains(name);
        return Pattern.compile("(?<![\\p{L}\\p{N}&&[^\\p{IsHan}]])" + Pattern.quote(name) + "(?![\\p{L}\\p{N}&&[^\\p{IsHan}]])").matcher(text).find();
    }
}
