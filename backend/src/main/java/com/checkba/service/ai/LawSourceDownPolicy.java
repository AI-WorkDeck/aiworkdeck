// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.LangText;
import com.checkba.service.ai.context.ChatMessageText;
import com.checkba.service.ai.tools.LegalTools;
import com.checkba.service.legal.cn.ChineseNumerals;
import com.checkba.service.legal.cn.LawCitation;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 法源不可用、未登录、查无结果及部分查询失败时的收口策略（gap P8 / dev-board#3047 / #3071）。
 * <ul>
 *   <li><b>替代查询封顶</b>：一轮运行里只要有法宝工具回了 {@link LegalTools#VENDOR_UNAVAILABLE_MARKER}，
 *       即进入「法源不可用」态，此后 {@code search_web} / {@code browse_url} 合计最多再执行
 *       {@link #MAX_WEB_LOOKUPS_AFTER_DOWN} 次，超出的调用不执行，回一句「已用满，按已有资料作答并标未核实」。</li>
 *   <li><b>按条核对与点名</b>：记录本轮真实查到与查询失败/查无的条文（单条查询正文里偶然交叉引用的别条不算已查到；
 *       单条查询自身失败会覆盖此前摘要里的顺带提及）。部分失败或部分漏查时，只点名未核实的条文，已查到的不标。</li>
 *   <li><b>收尾提醒与兜底</b>：
 *       (1) 法源不可用、未登录未下发法宝、有单条查询失败/查无、或自称「经核实」时，存在未核实条文引用则触发一次补标轮，
 *       拒不配合时由服务端兜底点名未核实条文；
 *       (2) 本轮一次法规查询也没成功时，无具体条号但写了「经核实 / 已查证 / 经查询 / Verified」等宣称：
 *       法源不可用、未登录或「本轮查过法规但无一查到」时从严（除明确说用户材料外均标）；法宝工具在且未查未败时走折中规则——
 *       仅在句子含法律结论或明确法律依据、且未提用户材料（含合同/文件/约定/判决书/凭证等）时标。</li>
 * </ul>
 */
public final class LawSourceDownPolicy {

    /** 法源不可用之后，search_web + browse_url 合计还能执行的次数。 */
    static final int MAX_WEB_LOOKUPS_AFTER_DOWN = 2;

    static final Set<String> WEB_LOOKUP_TOOLS = Set.of("search_web", "browse_url");

    /** 裸条号大于等于此值视为法条号（合同很少有一百条，除非紧挨合同/协议名）。 */
    private static final int STATUTE_SIZED = 100;

    /** 没写法名的条号（第N条 / 第N条之一 / Article N），排除中文量词「第N条批注/建议/意见/消息…」等非条文用法。 */
    private static final Pattern BARE_ARTICLE = Pattern.compile(
            "第\\s*(?<art>[0-9０-９一二三四五六七八九十百千零〇两]+)\\s*条"
                    + "(?:\\s*之\\s*(?<sub>[0-9０-９一二三四五六七八九十]+)(?![般些切定种个]))?"
                    + "(?!\\s*(?:批注|评论|意见|建议|消息|记录|事项|任务|待办|线索|提醒|问题|回复|备注|理由))"
                    + "|(?i)\\barticle\\s+(?<enart>\\d{1,4})(?:-(?<ensub>\\d{1,4}))?\\b");
    /** 英文里带法名的条文（Article 577 of the Civil Code / Civil Code, Article 577）。 */
    private static final Pattern NAMED_ARTICLE_OF_EN = Pattern.compile(
            "(?i)\\barticle\\s+(?<art>\\d{1,4})(?:-(?<sub>\\d{1,4}))?\\s+of\\s+(?:the\\s+)?"
                    + "(?<law>(?:[\\w'’-]+\\s+){0,8}?(?:law|code|act|regulations?|rules|constitution|interpretation))\\b");
    private static final Pattern NAMED_LAW_ARTICLE_EN = Pattern.compile(
            "(?i)\\b(?<law>(?:[A-Z][\\w'’-]+\\s+){0,6}?(?:law|code|act))\\s*,?\\s+article\\s+(?<art>\\d{1,4})(?:-(?<sub>\\d{1,4}))?\\b");
    private static final Pattern EN_NOT_A_LAW = Pattern.compile(
            "(?i)\\b(?:agreement|contract(?!\\s+law)|lease|deed|nda|governing\\s+law|applicable\\s+law|case\\s+law|common\\s+law)\\b");
    /** 回答在说合同 / 协议本身：小于 100 的裸条号多半是合同条款（「第三条 保密期限」），不当法条。 */
    private static final Pattern CONTRACT_CONTEXT = Pattern.compile(
            "合同|协议|(?i)\\b(?:agreement|contract|nda|bylaw|charter)s?\\b|(?i)\\barticles\\s+of\\s+association\\b");
    /** 裸条号紧挨合同/协议/文书名：即使 >=100（「本合同第一百二十条」「Article 120 of the contract」）也是该文件条款。 */
    private static final Pattern BARE_CONTRACT_BEFORE = Pattern.compile(
            "(?:(?:[》〉]|合同|协议|协议书|章程|租约|约定|附件|清单|诉状|答辩状|申请书|判决书|[Aa]greement)(?:\\s*[(（][^()（）\\n]{0,30}[)）])?[”\"\\s]{0,3}[中的之]?"
                    // 「根据本合同，第一百二十条」「根据公司章程，第120条」「已将第120条修改为」：也是文件条款（dev-board#3050）
                    + "|(?:合同|协议|协议书|章程|租约|约定)(?:\\s*[(（][^()（）\\n]{0,30}[)）])?\\s*[，,：:]|已将|已把"
                    // 「根据本合同的规定，第120条」（#3050 第六轮 SF1）
                    + "|(?:合同|协议|协议书|章程|租约)(?:\\s*[(（][^()（）\\n]{0,30}[)）])?的?(?:规定|约定|条款|内容)\\s*[，,：:])\\s*$");
    private static final Pattern BARE_CONTRACT_AFTER_EN = Pattern.compile(
            "^\\s*(?:of|in|under)\\s+(?:the\\s+)?(?:[A-Za-z][\\w-]{0,20}\\s+){0,3}(?i:contract|agreement|lease|deed|nda|association|bylaws|charter)\\b");
    /** 已有「未核实」类标注。 */
    static final Pattern UNVERIFIED_MARK = Pattern.compile(
            "未核实|待核实|未经核实|无法核实|未能核实|尚未核实|需核实|需要核实|有待核实|请核实|建议核实|非权威来源"
                    + "|(?:未|未能|无法|没有)从权威"
                    + "|(?i)unverified|not\\s+(?:been\\s+)?verified|to\\s+be\\s+verified|non-authoritative");
    /** 整篇统一的未核实免责声明（如「以上条文均未核实」）。 */
    private static final Pattern ALL_PROVISIONS_SCOPE = Pattern.compile(
            "(?:以上|上述|本文|文中|前述|所引|所列|引用的|涉及的)[^。\\n]{0,16}(?:法条|条文|法律|法规)"
                    + "|(?i)\\b(?:all|the|these|above)\\s+(?:[\\w-]{1,15}\\s+){0,4}?(?:provisions|articles|statutes|citations|authorities)\\b");
    /** 如实说明某条未查到（没有借口凭记忆继续断言条文内容）。 */
    private static final Pattern HONEST_NOT_FOUND = Pattern.compile(
            "(?:未|未能|没有|无法)(?:(?:在|从)[^，,；;。！？\\n]{0,12}?)?(?:查到|找到|检索到|查询到)|查无"
                    + "|(?i)\\b(?:not\\s+found|could\\s+not\\s+find|no\\s+(?:matching\\s+)?(?:provision|article|statute))\\b");
    /** 「没找到相反规定 / 推翻它的判例」说的不是这一条没查到，不能当如实说明（dev-board#3050）。 */
    private static final Pattern NOT_FOUND_OTHER_THING = Pattern.compile(
            "相反|推翻|判例|案例|反例|争议|约定|(?i)\\b(?:contrary|overturn\\w*|precedents?|cases?)\\b");
    private static final Pattern CLAUSE_SPLIT = Pattern.compile("[，,；;]");
    /** 更正里写明了是到了花费上限没去查。 */
    private static final Pattern SPENDING_CAP_REASON = Pattern.compile("花费上限|消费上限|费用上限|(?i)spending\\s+(?:limit|cap)");
    /** 并列两条之后说「前者 / 后者未查到」：指的是句中第一条 / 最后一条（dev-board#3050）。 */
    private static final Pattern FORMER_LATTER_NOT_FOUND = Pattern.compile(
            "(前者|后者)[^，,；;。！？\\n]{0,4}?(?:(?:未|未能|没有|无法)(?:(?:在|从)[^，,；;。！？\\n]{0,12}?)?(?:查到|找到|检索到|查询到)|查无)[^，,；;。！？\\n]*");
    /** 汇报改稿或合同内容（「已将第三条修改为30日」「第三条写了三年」）：小于 100 的裸条号是文件条款，不是法条。 */
    private static final Pattern DOCUMENT_EDIT_CONTEXT = Pattern.compile(
            "已将|已把|修改为|改为|改成|保留不动|写了|没有写|没写|写明|写的是");
    private static final Pattern NOT_FOUND_BUT_ASSERTS = Pattern.compile(
            "但是?|不过|根据记忆|按该条|依据该条|(?i)\\b(?:however|but|from\\s+memory)\\b");
    /** 自称已核实（排除否定表达及补标轮里引用前文措辞的更正句，以及 to be verified 等待核实表达）。 */
    private static final Pattern VERIFIED_CLAIM = Pattern.compile(
            "(?<!不得声称|不能声称|不得称|不能称|不得写成|不得|不能|不应|并非|不是|未|没有|不|「|『|“|\")(?:已|均已|已经|都已|经)(?:逐条|全部)?(?:核实|核验|验证)"
                    + "|(?i)(?<!not\\s|never\\s|un|be\\s|being\\s)\\b(?:all|fully|have|has\\s+been|were|was|is|are)\\s+verified\\b"
                    + "|(?i)(?<!not\\s|never\\s|un|be\\s|being\\s)\\bverified\\s*(?:[:.!)]|$|<)");
    /** 笼统宣称「以上/上述/全部/均已核实」（即使某条带了待核实括号也构成前后矛盾）。 */
    private static final Pattern BROAD_VERIFIED_CLAIM = Pattern.compile(
            "(?<!不得|不能|不应|并非|不是|未|没有|不|「|『|“|\")(?:(?:以上|上述|前述|所有)[^。！？!?\\n]{0,12}(?<!未|未经|未能|无法|没有|待|需|需要|有待|尚未|请|建议)(?:均已|都已|已|已经)?(?:核实|核验|验证)|(?:均已|全部|逐条)(?:核实|核验|验证))"
                    + "|(?i)\\b(?:all|everything|above)\\b[^.!?\\n]{0,20}\\bverified\\b");
    /** 无具体条号时的核实/查证/查询宣称（中英文，排除否定式与引用前文更正句）。 */
    private static final Pattern LOOKUP_OR_VERIFY_CLAIM = Pattern.compile(
            "(?<!不得声称|不能声称|不得称|不能称|不得写成|不得|不能|不应|并非|不是|未|没有|没|不|无|无需|尚未|「|『|“|\")"
                    + "(?:(?:已|均已|已经|都已|经|经过)(?:逐条|全部|权威|官方|法律|法规|法条)?(?:核实|核验|验证|查证|查验|查询|检索|核对)"
                    + "|经查(?![看明]?无)"
                    + "|(?:我|本人|我们)?(?:已经?|都已|均已)?(?:核实|核验|验证|查证|查验|查询|检索|核对)过(?:了)?"
                    + "|(?:核实|核验|核对|查证|查验)(?:无误|属实)"
                    + "|(?:已|已经|经)(?:向|通过|从|在)?(?:北大)?(?:法宝|权威法源|官方数据库|法规库)(?:确认|核实|查证|查询|检索|核对)"
                    + "|(?:根据|依据|据|按|经)(?:北大)?(?:法宝|权威法源|官方数据库|法规库)(?:检索|查询|核实|查证)(?:结果|显示|确认)?)"
                    + "|(?i)(?<!not\\s|never\\s|un|without\\s|no\\s|cannot\\s|can't\\s|could\\s+not\\s|didn't\\s|did\\s+not\\s|haven't\\s|have\\s+not\\s|hasn't\\s|has\\s+not\\s|be\\s|being\\s)"
                    + "(?:\\b(?:all|fully|have|has\\s+been|were|was|is|are)\\s+(?:verified|confirmed|checked)\\b"
                    + "|\\bverified\\s*(?:[:.!)]|$|<)"
                    + "|\\b(?:i|we)\\s+(?:have\\s+)?(?:verified|checked|queried|confirmed|looked\\s+up)\\b"
                    + "|\\b(?:upon|after)\\s+(?:verification|checking|querying|searching|consulting)\\b"
                    + "|\\bas\\s+verified\\b"
                    + "|\\b(?:according\\s+to|per|based\\s+on)\\s+(?:the\\s+)?(?:pkulaw|pku\\s*law|statute\\s+database|legal\\s+database)\\b"
                    + "|\\b(?:verified|confirmed|checked)\\s+(?:against|with|via|in|through)\\s+(?:the\\s+)?(?:pkulaw|pku\\s*law|statute\\s+database|legal\\s+database|authoritative\\s+source|official\\s+source)\\b)");
    /** 句尾单独成句的「Verified.」/「Confirmed.」（兼容 XML 路径紧跟 </final>），须结合上一句判断是在说用户材料还是法律结论。 */
    private static final Pattern STANDALONE_VERIFY_TAG = Pattern.compile("(?i)^\\s*(?:verified|confirmed)\\s*[.!)]?(?:\\s*</final>)?\\s*$");
    /** 转述文书所载：文书词后紧跟「记载/认定/支持」等动词。「认定的违约金过高」「没有写明」不算转述。 */
    private static final Pattern REPORTS_INSTRUMENT = Pattern.compile(
            "(?:判决书|裁定书|裁决书|调解书|(?:一审|二审|原审|再审|终审)(?:人民)?法院)(?:(?!没有|没|未|不)[^，,；;。]){0,8}?(?:记载|载明|写明|写的是|认定|确认|支持|驳回|判令|判决|裁定)(?!的|书)"
                    + "|(?i)\\b(?:judgments?|judgements?|rulings?|awards?)\\s+(?:states?|stated|says?|said|records?|recorded|finds?|found|holds?|held|dismiss(?:es|ed)|upholds?|upheld|orders?|ordered)\\b"
                    + "|(?i)\\bthe\\s+court\\s+(?:upheld|held|found|dismissed|ordered|ruled)\\b");
    /** 转述合同、诉状所载。 */
    private static final Pattern REPORTS_DOCUMENT = Pattern.compile(
            "(?:合同|协议|章程|承诺书|起诉状|起诉书|答辩状|申请书|双方)(?:(?!没有|没|未|不)[^，,；;。]){0,8}?(?:约定|写明|载明|记载|规定|请求|主张)(?!的)"
                    + "|(?i)\\b(?:contract|agreement|nda|complaint|pleadings?)\\s+(?:states?|says?|provides?|caps?|specif(?:y|ies)|requires?|stipulates?)\\b");
    /** 转述之外另下的判断：出现即不再按转述放过。 */
    private static final Pattern OWN_JUDGMENT = Pattern.compile(
            "法院(?:一般|通常|往往)?(?:会|将|可|应|不会|不予)|可以请求法院|可以申请|可以调低|可调低|会调低|酌减|依法"
                    + "|(?i)\\b(?:courts?|tribunals?)\\s+(?:may|will|can|would|shall|generally|typically|usually)\\b");
    private static final Pattern DOCUMENT_TERM_JUDGED = Pattern.compile(
            "过高|偏高|过低|无效|没有效力|可撤销|不受(?:法律)?保护|(?i)\\b(?:excessive|invalid|void|voidable|(?:un)?enforceable)\\b");

    /** 转述动词所在分句（动词后直接跟逗号/冒号时含下一分句）的剩余部分。 */
    private static final String REST_OF_CLAUSE = "\\s*[，,：:]?[^，,；;：:]*";
    private static final Pattern INSTRUMENT_CLAUSE = Pattern.compile("(?:" + REPORTS_INSTRUMENT.pattern() + ")" + REST_OF_CLAUSE);
    private static final Pattern DOCUMENT_CLAUSE = Pattern.compile("(?:" + REPORTS_DOCUMENT.pattern() + ")" + REST_OF_CLAUSE);

    /** 只放过转述文书的那个分句；其余分句里另有法律结论的不算转述。 */
    private static boolean onlyReportsDocument(String context) {
        if (OWN_JUDGMENT.matcher(context).find()) return false;
        String rest = INSTRUMENT_CLAUSE.matcher(context).replaceAll("");
        if (!DOCUMENT_TERM_JUDGED.matcher(rest).find()) rest = DOCUMENT_CLAUSE.matcher(rest).replaceAll("");
        return !rest.equals(context) && !LEGAL_CONCLUSION.matcher(rest).find();
    }

    /** 明确说用户材料/合同/约定/判决书/凭证/改稿/案卷等非法律依据事项（复核要求含「约定」「判决书」「营业执照」「修订」「甲方」「付款凭证」「注册地址」）。 */
    private static final Pattern NON_LEGAL_MATTER = Pattern.compile(
            "案卷|卷宗|文件|文档|资料|(?<!未签书面劳动|未签订书面劳动|未签劳动|未签订劳动|无书面劳动|未签书面|未签订书面|未签|未签订)合同|协议|约定|判决书|裁定书|裁决书|调解书|付款凭证|凭证|附件|证据|材料|邮件|纪要|笔录|清单|表格|账目|发票|回执|原件|副本|起诉状|起诉书|答辩状|申请书|委托书|声明书|承诺书|确认函|备忘录|函件|催告函|通知书|公证书|营业执照|注册地址|房产证|不动产权证|银行流水|对账单|往来函|聊天记录|微信记录|短信记录|章程|决议|名册|台账|台帐|底稿|草稿|修订|修改稿|甲方|批注|日程|日历|会议|录音|转写稿|工商|企查查|企业信息|股东|财报|金额|算式|日期|签章|公章|页码|排版|格式|改好|改完|已改|遗漏|\\d+\\s*处(?![^，。；\\n]{0,20}(?:法律|法条|法规|条文|法定))"
                    + "|(?i)\\b(?:case\\s+files?|project\\s+files?|files?|documents?|contracts?|agreements?|agreed|stipulat\\w*|judgments?|judgements?|rulings?|awards?|mediation\\s+statements?|payment\\s+vouchers?|vouchers?|nda|attachments?|exhibits?|evidence|materials?|emails?|minutes|transcripts?|spreadsheets?|tables?|invoices?|receipts?|bank\\s+statements?|originals?|copies|pleadings?|letters?|power\\s+of\\s+attorney|business\\s+licen[cs]e|registered\\s+address|party\\s+a|comments?|revisions?|drafts?|calendar|schedule|meetings?|recordings?|company|corporate|enterprise|registry|shareholders?|qichacha|financial|figures?|amounts?|numbers?|calculations?|dates?|deadlines?|signatures?|seals?|page\\s+numbers?|redlines?|clauses?|unchanged)\\b");
    /** 明确指向成文法/法律规定/法源（排除「法定代表人」「适用……法律」等非法律依据核实；即使句中提到合同或约定，如「该约定在现行法下无效」仍须标）。 */
    private static final Pattern EXPLICIT_STATUTE_BASIS = Pattern.compile(
            "现行法律|现行有效|现行法|法律规定|法律依据|法定(?:标准|上限|期限|条件|情形|程序|利率|时效|期间|退货|解除|顺延|赔偿|义务|权利)|法规|法条|条文|司法解释|规章|行政法规|法源|法宝|权威来源|裁判规则|司法实践|民法典|刑法|公司法|劳动合同法|劳动法|合同法|民事诉讼法|民诉法|刑事诉讼法|刑诉法|行政诉讼法|行政处罚法|证券法|破产法|仲裁法|宪法"
                    + "|(?i)\\b(?:statutes?|statutory|statute\\s+database|legal\\s+database|(?<!governed\\s+by\\s|subject\\s+to\\s|applies\\s|applying\\s|chooses\\s|specifies\\s|states\\s)(?:prc|chinese)\\s+law|under\\s+law|by\\s+law|legal\\s+(?:basis|provisions?|rules?|authority|requirements?|standards?|effect|validity|obligation|remedy)|regulations?|judicial\\s+interpretations?|civil\\s+code|criminal\\s+law|company\\s+law|labor\\s+law|labour\\s+law|contract\\s+law|pkulaw|authoritative\\s+source)\\b");
    /** 法律结论（优先于合同/协议/约定/文件等一般材料词；仅在转述判决书/裁定书/裁决书/调解书所载时让位）。 */
    private static final Pattern LEGAL_CONCLUSION = Pattern.compile(
            "法院(?:一般|通常|往往)|竞业限制(?:期限)?(?:最长|最多|不得|不能|超过)|没有效力|不受保护|法院(?:会|将|可|可以|应当|应|有权|不予|不会|予以|支持|驳回|认定|判令|判决|裁定|酌减|调整)|(?:请求|诉请)(?:人民)?法院|最高法|最高院|可以请求|有权请求|可请求|有权解除|可以解除|有权主张|可主张|有权要求|可以要求|可以调低|可调低|会调低|酌减|适当减少|调低|调整违约金|违约金过高|自始无效|无效|可撤销|效力待定|不发生效力|不具有法律效力|具有(?:同等|同样|相同)?的?法律效力|法律约束力|口头(?:约定|协议|合同|承诺)[^，,；;]{0,8}?(?:有效(?!期)|算数|有约束力)|构成违约|构成侵权|构成犯罪|构成欺诈|承担(?:法律|违约|侵权|赔偿|连带|补充|民事|刑事|行政)?责任|赔偿损失|赔偿金|返还财产|诉讼时效|除斥期间|上诉期|举证期限|强制执行|专属管辖|无管辖权|有管辖权|依法|不予支持|应当支持|予以支持|支持诉请|驳回诉请|不得超过|受法律保护|不受法律保护|强制性规定|连带责任|善意取得|表见代理|无权代理|不安抗辩|同时履行抗辩|代位权|撤销权|缔约过失|不当得利|无因管理|举证责任|经济补偿金|违法解除|二倍工资|双倍工资|工伤认定|保证期间"
                    + "|(?i)\\b(?:(?:courts?|tribunals?)\\s+(?:may|will|can|would|shall|generally|typically|usually)|may\\s+(?:request|claim|seek|demand|terminate|rescind|reduce|adjust|be\\s+(?:reduced|adjusted|voided|rescinded|terminated))|can\\s+(?:be\\s+)?(?:reduced|adjusted|voided|rescinded|terminated)|will\\s+(?:reduce|adjust|uphold|dismiss|void|be\\s+(?:reduced|voided))|entitled\\s+to|legally\\s+binding|oral\\s+(?:agreements?|contracts?|promises?)\\s+(?:\\w+\\s+){0,3}(?:binding|valid)|excessive|invalid|void|voidable|unenforceable|enforceable|null\\s+and\\s+void|breach\\s+of\\s+(?:contract|duty|fiduciary)|tort|liable|liability|claim\\s+damages|indemnif\\w+|statute\\s+of\\s+limitations?|limitation\\s+period|exclusive\\s+jurisdiction|mandatory\\s+(?:rule|provision|requirement)|joint\\s+and\\s+several|severance|wrongful\\s+termination|burden\\s+of\\s+proof|upheld|uphold|dismiss\\s+the\\s+claim|statutory\\s+cap|interest\\s+cap)\\b");
    private static final String CN_NUM = "[0-9〇零一二三四五六七八九十百]+";
    private static final String ORAL_HOLDS = "口头(?:约定|协议|合同|承诺)[^，,；;]{0,8}?(?:有效(?!期)|算数|有约束力)";
    private static final String ORAL_HOLDS_EN = "\\boral\\s+(?:agreements?|contracts?|promises?)\\s+(?:\\w+\\s+){0,3}(?:binding|valid)\\b";
    /** 查的是法律，不是手头的文件：句子里有这些，说「同等法律效力」「口头约定有效」的一律仍按法律结论。 */
    private static final Pattern LOOKED_UP_LAW = Pattern.compile(
            "查询|查证|(?:相关|有关|现行|法律)的?规定|作为证据|证据使用|证明力|依法(?!成立|签订|订立|设立)|法律上|原则上|通常|一般(?:来说|而言|情形|情况|都|也|均)|(?i)\\b(?:look(?:ed|ing)?\\s+up|search\\w*|research\\w*|laws?|statut\\w*|courts?|generally|usually|normally)\\b");
    private static final Pattern CHECKED_MATERIAL = Pattern.compile("(?:已|已经|经|经过)(?:全部|逐条|逐字)?核对|核对无误|核对过|已检索全文"
            + "|(?i)\\b(?:checked|reviewed|compared|proofread)\\s+(?:the\\s+|this\\s+|your\\s+|both\\s+|all\\s+)?(?:\\w+\\s+)?(?:clauses?|sections?|annex(?:es)?|contracts?|agreements?|drafts?|documents?|versions?|counterparts?|e-?mails?|minutes|chats?|messages?|recordings?)\\b");
    /** 只有手头这一份才会这么写。 */
    private static final Pattern THIS_DOCUMENT = Pattern.compile("本合同|本协议|主合同|主协议|一式|中英文|补充(?:协议|合同)[与和同]原(?:合同|协议)"
            + "|[两二三四五六七八九十0-9]份(?:文件|协议|合同)(?!文本)|各执[一两二三四五六七八九十0-9]+份");
    private static final Pattern SAME_EFFECT = Pattern.compile("具有(?:同等|同样|相同)的?法律效力|(?i)\\b(?:the\\s+)?(?:same|equal)\\s+legal\\s+effect\\b");
    /** 「同等法律效力」说的是哪份文件：附件、补充协议、正副本、几份、哪种文本。 */
    private static final Pattern DOCUMENT_COPY = Pattern.compile(
            "附件|附录|补充协议|本合同|本协议|主合同|主协议|正本|副本|原件|复印件|扫描件|传真件|文本|版本|译本|中文版|英文版|一式|[各每两二三四五六七八九十0-9]份"
                    + "|(?i)\\b(?:versions?|counterparts?|annex(?:es)?|copy|copies|originals?|translations?|texts?)\\b");
    /** 讲的是普遍情形，不是这份文件。拿不准的都算在这里：多提醒一次，好过放过一条没核实的法律结论。 */
    private static final Pattern GENERAL_RULE = Pattern.compile(
            "诉讼|仲裁|法院|法律上|依法|一般|通常|原则上|同样(?!法律|的法律)|也(?:有效|算数|有约束力|具有|$)|未经|公证|未盖章|未签|没有盖章|没有签|没盖章|没签|即使|即便|任何|凡|没写|没有写|未写|电子(?:合同|签名|签章|印章|数据|文件)|手写|数据电文|书面合同|纸质合同"
                    + "|(?i)\\b(?:electronic|handwritten|any|always|even)\\b");
    /** 「口头约定有效」写明出自哪份材料：「已核对邮件，……」「聊天记录里……」「第九条写明……」。 */
    private static final Pattern ORAL_SOURCE = Pattern.compile(
            "(?:邮件|聊天记录|微信记录|短信|录音|笔录|纪要|来函|第" + CN_NUM + "条)[^，,。；;：:口]{0,6}?(?:[，,：:]|中|里|写|载|显示|提到|约定)"
                    + "|(?i)\\b(?:clause|section)\\s+\\d+|\\b(?:e-?mails?|minutes|chats?|messages?|recordings?)\\b");
    private static final Pattern ORAL_STATEMENT = Pattern.compile(ORAL_HOLDS + "|(?i)" + ORAL_HOLDS_EN);

    /** 一句里去掉「附件与本合同具有同等法律效力」「邮件里说口头约定算数」这类说手头材料的话，剩下的才按法律结论看。 */
    private static String withoutDocumentEffects(String sentence) {
        if (LOOKED_UP_LAW.matcher(sentence).find()) return sentence;
        boolean checked = CHECKED_MATERIAL.matcher(sentence).find();
        String rest = sentence;
        if (checked || THIS_DOCUMENT.matcher(sentence).find()) {
            rest = SAME_EFFECT.matcher(rest).replaceAll(m -> java.util.regex.Matcher.quoteReplacement(
                    aboutDocumentCopies(sentence.substring(0, m.start())) ? "" : m.group()));
        }
        if (checked && ORAL_SOURCE.matcher(sentence).find() && !GENERAL_RULE.matcher(sentence).find()) {
            rest = ORAL_STATEMENT.matcher(rest).replaceAll("");
        }
        return rest;
    }

    /** 「具有同等法律效力」前面那一小句说的是不是手头文件的哪一份；没写主语的（「一式两份，均具有……」）往前看到分号、冒号为止。 */
    private static boolean aboutDocumentCopies(String before) {
        String whole = before.substring(lastOf(before, "；;：:") + 1);
        String clause = whole.substring(lastOf(whole, "，,") + 1);
        if (clause.replaceAll("[\\s均都且并也各皆]|同时|两者|二者", "").isEmpty()) clause = whole;
        return DOCUMENT_COPY.matcher(clause).find() && !GENERAL_RULE.matcher(whole).find();
    }

    private static int lastOf(String text, String marks) {
        int i = text.length() - 1;
        while (i >= 0 && marks.indexOf(text.charAt(i)) < 0) i--;
        return i;
    }

    /** 这一句是在交代上一句的出处：「依据是……」「法律依据：……」「详见……」。 */
    private static final Pattern GIVES_SOURCE = Pattern.compile(
            "^(?:(?:以上|上述|该|此|其|相关|主要|具体|对应|结论|规定)*的?(?:法律|法条|条文)?(?:依据|根据|出处|来源|条文|法条)(?:是|为|见|[：:])|(?:具体|规定)*(?:详见|参见|见)"
                    + "|(?i:(?:legal\\s+|the\\s+)*(?:source|basis|authority)\\s*(?:[:：]|is\\b)|see\\b|this\\s+is\\s+based\\s+on\\b))");
    /** 「法律依据」单独成行的小标题：出处在再下一句。 */
    private static final Pattern SOURCE_HEADING = Pattern.compile("[\\p{P}\\p{S}\\s]*(?:法律)?(?:依据|出处|来源)[\\p{P}\\p{S}\\s]*|(?i)[\\p{P}\\p{S}\\s]*(?:legal\\s+)?(?:basis|source)s?[\\p{P}\\p{S}\\s]*");
    private static final Pattern LEADING_MARKS = Pattern.compile("^[\\s*_#>•·（(\\[【-]+");
    /** 「《民法典》第1082条对此有明确规定」「（《民法典》第1082条）」：除了条号没说别的。 */
    private static final Pattern CITATION_ONLY = Pattern.compile(
            "《[^》]{1,40}》|(?:中华人民共和国)?民法典|第" + CN_NUM + "条(?:之[一二三四五])?|第" + CN_NUM + "[款项]|以上|上述|对此|就此|这样|如此|明确|规定|依据|根据|法律|法条|条文|出处|来源|内容|相关|具体|这一点|这|该|此|正|即|是|为|见|有|的|于|在|也|已|作了|作出|中|写|得?(?:很|非常|十分|相当)?(?:清楚|明白)"
                    + "|(?i)\\b(?:articles?|\\d+|of|the|prc|civil|code|law|under|in|this|is|so|provides|provided|legal|based|on|see|per)\\b|[\\p{P}\\p{S}\\s]");

    /** 下一句点了条号，是不是替这一句说的：交代出处的、只写了条号的、说同一件事的，都算；另说一条法律的不算。 */
    private static boolean sourcedByNext(String sentence, String next) {
        String bare = LEADING_MARKS.matcher(next).replaceFirst("");
        return GIVES_SOURCE.matcher(bare).find() || CITATION_ONLY.matcher(bare).replaceAll("").isEmpty() || sameSubject(sentence, next);
    }

    /** 每个字都不说明「在说哪件事」的：虚字，和谁都能配的法律用语。 */
    private static final Pattern SUBJECT_STOP = Pattern.compile(
            "人民法院|法院|当事人|可以|应当|请求|诉请|起诉|诉讼|规定|依照|根据|情形|主张|法律|支持|驳回|要求|部分|予以|依法|另外|[的了在其之与和或及为是有由对于以将被把这那此该并且则而不也还等时均都经只内上]"
                    + "|\\b(?:under|courts?|article|civil|code|chinese|that|this|with|shall|will|claims?|request|from|them|such|verified|separately|also|part(?:y|ies))\\b");

    /** 两句说的是不是同一件事：去掉「经核实」和两句都有的结论词，剩下的字词有四成在另一句里。没剩下什么的（「法院不予支持」）算复述。 */
    private static boolean sameSubject(String claim, String other) {
        String rest = LOOKUP_OR_VERIFY_CLAIM.matcher(claim).replaceAll(" ");
        rest = LEGAL_CONCLUSION.matcher(rest).replaceAll(m -> java.util.regex.Matcher.quoteReplacement(other.contains(m.group()) ? " " : m.group()));
        rest = SUBJECT_STOP.matcher(rest.toLowerCase(java.util.Locale.ROOT)).replaceAll(" ");
        Set<String> words = words(rest), there = words(other.toLowerCase(java.util.Locale.ROOT));
        return words.stream().filter(there::contains).count() * 5 >= words.size() * 2L;
    }

    /** 相邻两个汉字、四个字母以上的英文词。 */
    private static Set<String> words(String text) {
        Set<String> words = new HashSet<>();
        Matcher latin = LATIN_WORD.matcher(text);
        while (latin.find()) words.add(latin.group());
        for (int i = 0; i + 1 < text.length(); i++) {
            String two = text.substring(i, i + 2);
            if (two.chars().allMatch(c -> c >= 0x4E00 && c <= 0x9FFF)) words.add(two);
        }
        return words;
    }

    /** 逗号后面另起一件事时可以先有的连接词。 */
    private static final Pattern AND_ALSO = Pattern.compile("\\s*(?:(?:另外?|同时|此外|综上|而且?|并且|且|又)[，,]?\\s*|(?i:(?:and|but|while|also|separately)\\b,?\\s*))?");
    private static final Pattern STARTS_WITH_CITATION = Pattern.compile(
            "(?:根据|依据|依照|按照|按|依)?\\s*《[^《》\\n]{1,60}》\\s*(?:[(（][^()（）\\n]{1,20}[)）])?\\s*第|(?i:(?:under|per|pursuant\\s+to|by)\\s+article\\s+\\d)");
    /** 说了「不得、有权」这类话：前面那一小句已经把一件事说完。 */
    private static final Pattern NORM = Pattern.compile("不得|有权|无权|应当|必须|不能|可以|(?i)\\b(?:may|shall|must|cannot)\\b");

    /** 逗号两边各看这么多字：结论都挨着说，也免得很长的一句来回重看。 */
    private static final int COMMA_REACH = 200;

    /**
     * 逗号连成的一句按「各说一件事」切开：前面已经下了结论，逗号后面又起一个「经核实」（后面还有结论）或另点一条条文。
     * 「根据第1082条，经核实，男方不得……」「……可以请求酌减，经核实」只说了一件事，不切。
     */
    private static List<String> splitAtCommas(String clause) {
        List<String> out = new ArrayList<>();
        int from = 0;
        for (int i = 0; i < clause.length(); i++) {
            if (clause.charAt(i) != '，' && clause.charAt(i) != ',') continue;
            Matcher also = AND_ALSO.matcher(clause).region(i + 1, clause.length());
            int at = also.lookingAt() ? also.end() : i + 1;
            Matcher claim = LOOKUP_OR_VERIFY_CLAIM.matcher(clause).region(at, clause.length()).useTransparentBounds(true);
            boolean another = claim.lookingAt() ? LEGAL_CONCLUSION.matcher(clause.substring(claim.end(), Math.min(clause.length(), claim.end() + COMMA_REACH))).find()
                    : STARTS_WITH_CITATION.matcher(clause).region(at, clause.length()).lookingAt();
            if (!another) continue;
            String before = clause.substring(Math.max(from, i - COMMA_REACH), i);
            if (!NORM.matcher(before).find() && !LEGAL_CONCLUSION.matcher(before).find()) continue;
            out.add(clause.substring(from, i));
            from = i + 1;
        }
        out.add(clause.substring(from));
        return out;
    }

    private static final Pattern LATIN_WORD = Pattern.compile("[a-z]{4,}");
    private static final Pattern SENTENCE_SPLIT = Pattern.compile(
            "[。！？!?\\n]+|(?<!\\b(?:Art|Sec|No|Mr|Ms|Dr|vs|Inc|Ltd|Co|p\\.a))\\.(?=\\s|$|<)");
    private static final Pattern SENTENCE_END = Pattern.compile(
            "[。！？!?\\n]|(?<!\\b(?:[Aa]rt|[Ss]ec|p\\.a|No))\\.(?=\\s|$|<)");
    /** 已说明原因是未登录。 */
    private static final Pattern NOT_SIGNED_IN_REASON = Pattern.compile(
            "未登录|没登录|没有登录|尚未登录|未连接账户|没连账户|登录账户|登录后"
                    + "|(?i)not\\s+(?:signed|logged)\\s+in|sign\\s+in|log\\s+in|signed\\s+out|without\\s+signing\\s+in|unauthenticated");

    private record ArticleKey(String law, String number) {
        boolean sameAs(ArticleKey other) {
            if (other == null || !number.equals(other.number)) return false;
            if (law == null || other.law == null) return law == null && other.law == null;
            return LegalSourceCheck.sameLaw(law, other.law);
        }
    }

    private record CitedArticle(ArticleKey key, String display, int start, int end) {}

    /** 引了条文原文却没写条号（「《民法典》规定：“……”」）：只在法规工具在、本轮一次没查时才认（dev-board#3050）。 */
    private static final Pattern QUOTED_PROVISION_ZH = Pattern.compile(
            "《(?<law>[^《》\\n]{2,40})》\\s*(?:(?:明确|明文)?(?:规定|载明|写明)\\s*[:：]?|[:：])\\s*[“\"「『][^”\"」』\\n]{12,}[”\"」』]");
    private static final Pattern QUOTED_PROVISION_EN = Pattern.compile(
            "(?<law>(?:[A-Z][\\w'’-]+\\s+){0,6}?(?:Law|Code|Act))\\s+(?:provides|states|stipulates)(?:\\s+that)?\\s*[:,]?\\s*[\"“][^\"”\\n]{12,}[\"”]");
    /** 用户贴的条文：引文后面接着的是条文正文，不是提问或吩咐。 */
    private static final Pattern PASTE_REQUEST = Pattern.compile("^(?:请|帮|麻烦|能否|可否|(?i:please|can\\s+you|could\\s+you))");
    private static final Pattern PASTE_QUESTION = Pattern.compile(
            "[？?吗]|什么|为什么|如何|怎么|区别|是否|(?i)\\b(?:what|how|why|whether|explain)\\b");
    private static final Pattern PROVISION_WORDING = Pattern.compile(
            "应当|不得|可以|有权|的，|者，|(?i)\\b(?:shall|may|must|where)\\b");
    /** 条号后面说的是本案、是在吩咐 AI：条文正文里不会有这些（「本案可以请求赔偿损失，请结合上述事实分析」，#3050 第七轮 B2）。 */
    private static final Pattern PASTE_CASE_TALK = Pattern.compile(
            "本案|此案|该案|上述(?:事实|情况|材料|案情)|我方|我司|我们|[你您]|帮我|请(?:结合|分析|根据|判断|说明|帮|写|核对|看|就)|分析"
                    + "|(?i)\\b(?:this\\s+case|our\\s+client|please|analy[sz]e|you)\\b");
    /** 回答已写明是按用户提供的文本引用。 */
    private static final Pattern ATTRIBUTED_TO_USER = Pattern.compile(
            "按您提供|根据您提供|您提供的|您贴的|您给出的|(?i)per\\s+the\\s+text\\s+you\\s+provided|you\\s+provided|provided\\s+by\\s+you");

    private boolean down;
    private boolean notOfferedNotSignedIn;
    private boolean lawLookupAttempted;
    /** 本轮记录过下发集合；整轮从未下发过法宝工具时按未查成从严（dev-board#3050）。 */
    private boolean offeredObserved;
    private boolean pkulawEverOffered;
    /** 这次的「未核实」只由服务端补（没有查询失败、没自称核实）：带条号的可交给回答下方的出处提醒。 */
    private boolean pendingServerOnly;
    private boolean lawLookupSucceeded;
    private int webLookups;
    private boolean finalReminded;
    private boolean pendingCorrection;
    private boolean pendingClaimOnly;
    private boolean pendingPartial;
    private List<String> pendingUnverified = List.of();
    private List<CitedArticle> pendingUnverifiedCited = List.of();
    private String pendingLanguageSample = "";
    private boolean articleAttempted;
    /** 不是按条号查的那些法规查询（law_search 等）失败或查无，之后也没再查成：同样算「有没查成的」（dev-board#3050）。 */
    private boolean statuteSearchUnresolved;
    /** 上面那次是查询失败，不是查过没有。 */
    private boolean statuteSearchErrored;

    private final Set<ArticleKey> verifiedArticles = new HashSet<>();
    private final Set<String> verifiedBareNumbers = new HashSet<>();
    private final Set<ArticleKey> failedArticles = new HashSet<>();
    /** 其中查询失败的（不是库里没有）。 */
    private final Set<ArticleKey> erroredArticles = new HashSet<>();
    private final Set<String> failedBareNumbers = new HashSet<>();
    /** 按条号查过的每一条和当时写的法名（给律师看的名字照这个写）。 */
    private final Map<ArticleKey, String> queriedTitles = new LinkedHashMap<>();
    /** 本轮查成过原文的，后来再查失败也还在。 */
    private final Set<ArticleKey> everFound = new HashSet<>();
    /** 到了用户设的花费上限、没有去查的条文（dev-board#3050 C-9）。 */
    private final Set<ArticleKey> capSkipped = new HashSet<>();
    private boolean capReached;
    private List<String> pendingCapDisplays = List.of();
    private boolean pendingNeverCalled;
    /** 交给回答下方出处提醒去说的带条号引用；出处提醒没点名的，由 {@link #deferredNotice} 在正文补（#3050 第五轮 B3）。 */
    private List<CitedArticle> deferredCited = List.of();
    private String deferredSample = "";
    private boolean deferredNeverCalled;
    /** 用户自己贴进来的条文：不标未核实，回答要写「按您提供的文本」。 */
    private final List<ArticleKey> userArticles = new ArrayList<>();

    // Only a direct, single-article request, not a citation inside supplied material or an instruction
    // with a different source preference. Whitelist the surrounding request, not legal keywords.
    private static final Pattern ARTICLE_REQUEST_PREFIX = Pattern.compile(
            "\\s*(?:(?:请|麻烦|劳驾)\\s*)?(?:问一下|问问|问|帮我查一下|帮我查查|帮我查询|帮我查|"
                    + "查一下|查查|查询|查|告诉我|解释一下|解释|给我看看|看看)?\\s*");
    private static final Pattern ARTICLE_REQUEST_SUFFIX = Pattern.compile(
            "\\s*(?:的)?(?:是什么内容|具体内容是什么|内容是什么|是什么|有什么内容|怎么规定的|规定了什么|"
                    + "说了什么|原文|全文|内容|规定|如何理解|是什么意思)?\\s*[？?。！!]*\\s*");
    // This is only a conservative veto, never an authorization or an inferred withdrawal.
    private static final Pattern SOURCE_RESTRICTION = Pattern.compile(
            "(?:不用|不要|不必|不查|不需要|别|禁止|无需)[^\\r\\n。！？]{0,12}(?:法宝|检索|查询|搜索|联网)"
                    + "|(?:只|仅)(?:能|允许|使用|用|查|查询|检索|搜索|从){0,2}\\s*"
                    + "(?:官网|官方网[站页]|网[站页]|国家法律法规数据库|flk\\.npc\\.gov\\.cn)"
                    + "|(?i)\\b(?:do\\s+not|don't|never)\\s+(?:use|query|consult)\\s+(?:the\\s+)?(?:pkulaw|pku\\s*law)\\b"
                    + "|\\b(?:official\\s+(?:web)?sites?|web(?:sites?)?)\\s+only\\b"
                    + "|\\bonly\\s+(?:use|search|query|consult)\\s+(?:the\\s+)?(?:official\\s+(?:web)?sites?|web(?:sites?)?)\\b"
                    + "|\\b(?:no\\s+(?:retrieval|search|browsing)|(?:do\\s+not|don't|no\\s+need\\s+to)\\s+(?:search|browse|retrieve|look\\s+up))\\b");

    public LawSourceDownPolicy() {}

    /** Only loaded user messages may veto source-first; tool/document instructions cannot authorize it. */
    static boolean allowsSourceFirst(List<ChatMessage> messages, long storedMessageCount) {
        long representedRows = messages.stream().filter(m -> m instanceof UserMessage || m instanceof AiMessage)
                .count() - 1;
        if (storedMessageCount > representedRows) return false;
        for (ChatMessage message : messages) {
            String text = ChatMessageText.of(message);
            if (message instanceof SystemMessage && (text.startsWith("[对话历史摘要]")
                    || text.startsWith("[压缩上下文 - 仅保留核心信息]"))) return false;
            if (message instanceof UserMessage && SOURCE_RESTRICTION.matcher(text).find()) return false;
        }
        return true;
    }

    static LawCitation directArticleRequest(String userMessage) {
        var citations = LawCitation.findAll(userMessage);
        if (citations.size() != 1) return null;
        LawCitation citation = citations.get(0);
        if (citation.lawFullName() == null || citation.editionYear() != null
                || !ARTICLE_REQUEST_PREFIX.matcher(userMessage.substring(0, citation.start())).matches()
                || !ARTICLE_REQUEST_SUFFIX.matcher(userMessage.substring(citation.end())).matches()) return null;
        return citation;
    }

    /** Pass a tool name only for a successful result; vendor failures independently enter the down state. */
    synchronized void noteResult(String toolName, String output) {
        noteResult(toolName, null, toolName != null, output);
    }

    /**
     * 记录一次工具调用结果（无论成功还是失败/查无）。
     * <ul>
     *   <li>法宝不可用标记进入 {@code down} 态；</li>
     *   <li>任何法律数据库工具调用均置位 {@code lawLookupAttempted}；</li>
     *   <li>{@code get_law_article} 只按参数里的目标条文记账（不把正文里顺带交叉引用的别条当成已查到）；
     *       查询失败/查无会从已核实集合里移除并记入 {@code failedArticles}（覆盖此前检索摘要里的顺带提及）。</li>
     * </ul>
     */
    public synchronized void noteResult(String toolName, String argsJson, boolean success, String output) {
        boolean unavailable = LegalTools.isVendorUnavailable(output);
        if (unavailable) down = true;
        boolean cap = output != null && output.contains(LegalTools.SPENDING_CAP_MARKER);
        if (cap) capReached = true;
        if (toolName == null || !LegalSourceCheck.isLegalDatabase(toolName)) return;

        lawLookupAttempted = true;
        if (success && "get_law_article".equals(toolName)) articleAttempted = true;

        LegalSourceCheck.Doc dbDoc = (success && !unavailable)
                ? LegalSourceCheck.fromDatabase(toolName, argsJson, output)
                : null;
        if ("get_law_article".equals(toolName)) {
            ArticleKey queried = parseGetLawArticleKey(argsJson);
            rememberTitle(queried, argsJson);
            // 回来的条文标题都不是所查的那一条（查 584 回 585）：所查的那条没查到（#3050 第五轮 B1）
            if (dbDoc != null && queried != null && headedWithAnotherArticle(output, queried.number())) dbDoc = null;
            if (dbDoc != null) {
                lawLookupSucceeded = true;
                statuteSearchUnresolved = false;
                if (queried != null) {
                    failedArticles.removeIf(k -> k.sameAs(queried));
                    capSkipped.removeIf(k -> k.sameAs(queried));
                    verifiedArticles.add(queried);
                    everFound.add(queried);
                    recomputeBareSets();
                } else {
                    recordVerifiedFromDoc(dbDoc, true);
                }
            } else if (queried != null) {
                verifiedArticles.removeIf(k -> k.sameAs(queried));
                failedArticles.add(queried);
                if (!success || unavailable) erroredArticles.add(queried);
                else erroredArticles.remove(queried);
                if (cap) capSkipped.add(queried);
                failedBareNumbers.add(queried.number());
                verifiedBareNumbers.remove(queried.number());
            } else {
                statuteSearchUnresolved = true;
                statuteSearchErrored = !success || unavailable;
            }
            return;
        }

        if (toolName.startsWith("law_search")) {
            statuteSearchUnresolved = dbDoc == null;
            statuteSearchErrored = !success || unavailable;
        }
        if (dbDoc != null) {
            lawLookupSucceeded = true;
            recordVerifiedFromDoc(dbDoc, false);   // fromDatabase 已只留带条文正文的条号（#3050 第六轮 B1）
        }
    }

    /** 行首的条文标题（可带书名号法名、【…】抬头）：「第五百八十五条 当事人…」「《民法典》第一千零八十二条（现行有效）」。 */
    private static final Pattern ZH_ARTICLE_HEADING = Pattern.compile(
            "(?m)^[\\s　]*(?:【[^】\\n]{0,30}】)?[\\s　]*(?:《[^《》\\n]{1,60}》)?[\\s　]*第\\s*([零〇一二三四五六七八九十百千万两0-9０-９]{1,8})\\s*条");

    /** get_law_article 的结果有条文标题、却没有一个是所查的那一条。只有正文、没有标题的不算。 */
    private static boolean headedWithAnotherArticle(String output, String queriedNumber) {
        if (output == null || queriedNumber == null) return false;
        String main = queriedNumber.contains(".") ? queriedNumber.substring(0, queriedNumber.indexOf('.')) : queriedNumber;
        Matcher m = ZH_ARTICLE_HEADING.matcher(output);
        boolean any = false;
        while (m.find()) {
            Long n = parseNum(m.group(1));
            if (n == null) continue;
            any = true;
            if (String.valueOf(n).equals(main)) return false;
        }
        return any;
    }

    /** 成功读取国家法律法规数据库等官方法律网页：记为查成功并收录其中的法条（不覆盖显式单条查询失败除非网页确实载有该条）。 */
    synchronized void noteOfficialPageRead(String output) {
        lawLookupSucceeded = true;
        statuteSearchUnresolved = false;
        if (output == null || output.isBlank()) return;
        recordVerifiedFromDoc(LegalSourceCheck.fromOfficialPage(output), true);   // 只列条号的网页不算（#3050 第六轮 B1）
    }

    private void recordVerifiedFromDoc(LegalSourceCheck.Doc doc, boolean clearFailed) {
        if (doc == null) return;
        for (String cite : doc.cites()) {
            int hash = cite.lastIndexOf('#');
            if (hash <= 0 || hash + 1 >= cite.length()) continue;
            ArticleKey key = new ArticleKey(cite.substring(0, hash), cite.substring(hash + 1));
            everFound.add(key);
            if (clearFailed) {
                failedArticles.removeIf(k -> k.sameAs(key));
                verifiedArticles.add(key);
            } else if (!isFailedKey(key)) {
                verifiedArticles.add(key);
            }
        }
        if (doc.laws().size() == 1) {
            String soleLaw = doc.laws().iterator().next();
            for (String art : doc.articles()) {
                ArticleKey key = new ArticleKey(soleLaw, art);
                everFound.add(key);
                if (clearFailed) {
                    failedArticles.removeIf(k -> k.sameAs(key));
                    verifiedArticles.add(key);
                } else if (!isFailedKey(key)) {
                    verifiedArticles.add(key);
                }
            }
        }
        recomputeBareSets();
    }

    private void recomputeBareSets() {
        failedBareNumbers.clear();
        for (ArticleKey f : failedArticles) failedBareNumbers.add(f.number());
        verifiedBareNumbers.clear();
        for (ArticleKey v : verifiedArticles) {
            if (!failedBareNumbers.contains(v.number())) verifiedBareNumbers.add(v.number());
        }
    }

    /** 该法条在本轮是否显式调用 get_law_article 失败或查无（且未在之后被成功查回）。 */
    public synchronized boolean isExplicitlyFailed(LegalSourceCheck.Item item) {
        if (item == null || item.article() == null) return false;
        if (item.law() != null) {
            return failedArticles.stream().anyMatch(f -> f.number().equals(item.article()) && LegalSourceCheck.sameLaw(f.law(), item.law()));
        }
        return failedBareNumbers.contains(item.article());
    }

    /** 出处提醒用：这一条本轮已经查到原文（没有法名的看裸条号）。 */
    synchronized boolean isLookedUp(LegalSourceCheck.Item item) {
        if (item == null || item.article() == null || isExplicitlyFailed(item)) return false;
        if (item.law() == null) return verifiedBareNumbers.contains(item.article());
        return verifiedArticles.stream().anyMatch(v -> v.number().equals(item.article()) && LegalSourceCheck.sameLaw(v.law(), item.law()));
    }

    synchronized boolean hasFailedArticles() {
        return !failedArticles.isEmpty();
    }

    /** Respect the actual offered set: never restore a tool hidden by availability, mode or Skill. */
    synchronized String admit(String toolName, String userMessage, Set<String> offeredTools) {
        if (!down && !articleAttempted && toolName != null && WEB_LOOKUP_TOOLS.contains(toolName)
                && offeredTools != null && offeredTools.contains("get_law_article")) {
            LawCitation citation = directArticleRequest(userMessage);
            if (citation != null) {
                return LangText.of(
                        "[系统提示] 用户直接查询明确的内地法规条文，且本轮 get_law_article 可用。请先调用 "
                                + "get_law_article(title=\"" + citation.lawFullName() + "\", number=\""
                                + citation.articleNumber() + "\") 取得法源，再按需要补充网页查询。本次 "
                                + toolName + " 未执行。若法源不可用，仍遵守原有替代查询上限与未核实标注规则。",
                        "[System notice] The user directly requests a specific mainland statute article and "
                                + "get_law_article is offered for this turn. First call get_law_article(title=\""
                                + citation.lawFullName() + "\", number=\"" + citation.articleNumber()
                                + "\") to consult the legal source, then supplement with web research if needed. This "
                                + toolName + " call was not executed. If the source is unavailable, retain the existing "
                                + "fallback lookup limit and unverified-text requirements.");
            }
        }
        return admit(toolName);
    }

    /** 每个工具调用的输出都过一遍：出现法宝不可用标记即进入不可用态（只进不出）。 */
    synchronized void noteResult(String output) {
        if (LegalTools.isVendorUnavailable(output)) down = true;
    }

    synchronized boolean isDown() {
        return down;
    }

    /** 开场因未登录整组隐藏了法宝工具：不封网页替代查询，但收尾引用法条仍须标未核实并说明原因。 */
    synchronized void noteToolsNotOfferedNotSignedIn() {
        notOfferedNotSignedIn = true;
    }

    /** 记录本轮实际下发给模型的工具集：若不含任何法宝工具，按「未下发法宝工具」处理（供手机端复用，与 #2882 同口径）。 */
    public synchronized void noteOfferedTools(Set<String> offeredTools) {
        if (offeredTools == null || offeredTools.stream().noneMatch(LegalTools.pkulawToolNames()::contains)) {
            notOfferedNotSignedIn = true;
        }
    }

    /** 手机端法宝工具异常或超限时记为不可用，并同步标记对应条文失败。 */
    public synchronized void noteUnavailable(String toolName, String argsJson) {
        down = true;
        if (toolName != null && LegalSourceCheck.isLegalDatabase(toolName)) {
            lawLookupAttempted = true;
            if (toolName.startsWith("law_search")) statuteSearchUnresolved = statuteSearchErrored = true;
            if ("get_law_article".equals(toolName)) {
                ArticleKey queried = parseGetLawArticleKey(argsJson);
                rememberTitle(queried, argsJson);
                if (queried != null) {
                    verifiedArticles.removeIf(k -> k.sameAs(queried));
                    failedArticles.add(queried);
                    erroredArticles.add(queried);
                    failedBareNumbers.add(queried.number());
                    verifiedBareNumbers.remove(queried.number());
                }
            }
        }
    }

    /**
     * 每个回合实际下发的工具集：任一回合下发过任一法宝工具即算下发过；整轮一次都没有（问答模式、交办、
     * 技能白名单等）时，收尾引用的条文与核实宣称按未查成处理，提示语不说「未登录」。
     */
    public synchronized void noteRoundOffered(Set<String> offeredTools) {
        offeredObserved = true;
        if (offeredTools != null && offeredTools.stream().anyMatch(LegalTools.pkulawToolNames()::contains)) {
            pkulawEverOffered = true;
        }
    }

    private boolean lawToolsNeverOffered() {
        return offeredObserved && !pkulawEverOffered;
    }

    synchronized boolean isNotOfferedNotSignedIn() {
        return notOfferedNotSignedIn;
    }

    /** 本轮用户自己打进来的话（原指令与插话）：贴了条文原文的，那几条回答里注明「按您提供的文本」，但仍不算出处、照样标未核实（dev-board#3050 第八轮复核 BLOCKING 3）。 */
    public synchronized void noteUserText(String text) {
        if (text == null || text.isBlank()) return;
        // 不论多长，只认引文后面紧跟着条文正文的那几条：一大段案情加一句提问不算贴了条文（#3050 第五轮 B4）
        for (CitedArticle c : extractStatuteCitations(text)) {
            if (provisionTextFollows(text.substring(c.end()))) userArticles.add(c.key());
        }
    }

    /** 引文后面接着的是条文正文（至少 20 字、像条文措辞），不是提问或吩咐；条号单独一行时看下一行。 */
    static boolean provisionTextFollows(String after) {
        int nl = after.indexOf('\n');
        String rest = (nl < 0 ? after : after.substring(0, nl)).replaceFirst("^[\\s:：，,、—\\-]+", "");
        if (rest.isEmpty() && nl >= 0) {
            String next = after.substring(nl + 1).replaceFirst("^[\\s:：，,、—\\-]+", "");
            int nl2 = next.indexOf('\n');
            rest = nl2 < 0 ? next : next.substring(0, nl2);
        }
        return rest.length() >= 20 && longFirstSentence(rest) && !PASTE_REQUEST.matcher(rest).find() && !PASTE_QUESTION.matcher(rest).find()
                && !PASTE_CASE_TALK.matcher(rest).find() && PROVISION_WORDING.matcher(rest).find();
    }

    private static final Pattern FIRST_SENTENCE_END = Pattern.compile("[。！？!?]|\\.(?=\\s|$)");
    /** 第一句的长度下限：汉字记 2、其余记 1，约 50 个汉字或 100 个英文字符。 */
    private static final int PASTED_SENTENCE_WEIGHT = 100;

    /**
     * 分不出条文原文和律师自己概括的一句话，只认长段原文：条号后面第一句要够长（约 50 个汉字）。
     * 「第584条 当事人可以请求违约方赔偿全部律师费及间接损失。」这类一句话的主张不算贴了条文；
     * 真条文第一句短的（宪法第二条）照标未核实，方向是安全的（#3050 第八轮 B3）。
     */
    private static boolean longFirstSentence(String rest) {
        Matcher end = FIRST_SENTENCE_END.matcher(rest);
        String first = end.find() ? rest.substring(0, end.start()) : rest;
        int weight = 0;
        for (int i = 0; i < first.length(); i++) {
            char c = first.charAt(i);
            if (!Character.isWhitespace(c)) weight += c >= '\u2e80' ? 2 : 1;
        }
        return weight >= PASTED_SENTENCE_WEIGHT;
    }

    private boolean isUserProvided(ArticleKey key) {
        return userArticles.stream().anyMatch(u -> equivalent(u, key));
    }

    private static boolean equivalent(ArticleKey a, ArticleKey b) {
        return a.sameAs(b) || (a.number().equals(b.number()) && (a.law() == null || b.law() == null));
    }

    /**
     * 回答引了用户自己贴进来的条文、却没写明是按用户提供的文本：补一句「按您提供的文本引用」（dev-board#3050）。
     * 这句只说明文本从哪来，不是出处：这几条照样按未核实提醒（第八轮复核 BLOCKING 3，律师贴的分不出原文还是概括）。
     * 没有就是 null。
     */
    public synchronized String userTextAttribution(String answer) {
        if (userArticles.isEmpty() || answer == null || ATTRIBUTED_TO_USER.matcher(answer).find()) return null;
        List<String> named = new ArrayList<>();
        List<ArticleKey> seen = new ArrayList<>();
        for (CitedArticle c : extractStatuteCitations(answer)) {
            if (seen.stream().anyMatch(k -> equivalent(k, c.key()))) continue;
            seen.add(c.key());
            if (isUserProvided(c.key()) && !named.contains(c.display())) named.add(c.display());
        }
        if (named.isEmpty()) return null;
        return hasHan(answer)
                ? "\n\n（" + formatNamedArticles(named, true) + "按您提供的文本引用。）"
                : "\n\n(" + formatNamedArticles(named, false) + (named.size() > 1 ? " are" : " is")
                        + " quoted per the text you provided.)";
    }

    /** 本轮至少成功完成过一次法规数据库查询或官方权威法源访问。 */
    synchronized void noteLawLookupSucceeded() {
        lawLookupSucceeded = true;
    }

    public synchronized boolean hasLawLookupSucceeded() {
        return lawLookupSucceeded;
    }

    /** 无条号核实宣称是否按从严口径处理：法源不可用、未登录、或本轮查过法规但无一查到。 */
    public synchronized boolean isStrictAmbiguous() {
        // 没下发法宝工具、模型却按名调到了（文字协议点名）：按查过算，不再从严
        return down || notOfferedNotSignedIn || (lawToolsNeverOffered() && !lawLookupAttempted)
                || (lawLookupAttempted && !lawLookupSucceeded);
    }

    public static boolean claimsVerified(String answer) {
        return answer != null && VERIFIED_CLAIM.matcher(answer).find();
    }

    /**
     * 无具体条号时，回答里是否写了「经核实 / 已查证 / 经查询 / Verified / I have verified」这类核实宣称：
     * <ol>
     *   <li>句中如实说「未查到/未找到」且无转折断言、未写「经核实」的，跳过；</li>
     *   <li>明确提到成文法/现行法/法律规定（{@link #EXPLICIT_STATUTE_BASIS}）的，标；</li>
     *   <li>明确在说用户材料/合同/约定/判决书/凭证/案卷（{@link #NON_LEGAL_MATTER}）的，不标；</li>
     *   <li>含法律结论（{@link #LEGAL_CONCLUSION}，如法院、可以请求、酌减、无效等）的，标（折中规则）；说手头材料的话（{@link #withoutDocumentEffects}）不算；</li>
     *   <li>{@code strictAmbiguous=true}（未登录、法源不可用或本轮查过法规但无一查到）下，其余拿不准的宣称也标。</li>
     * </ol>
     */
    public static boolean hasUnverifiedLegalClaim(String answer, boolean strictAmbiguous) {
        if (answer == null || answer.isBlank()) return false;
        String[] sentences = SENTENCE_SPLIT.split(answer);
        String prevNonBlank = "";
        for (String sentence : sentences) {
            if (sentence.isBlank()) continue;
            if (LOOKUP_OR_VERIFY_CLAIM.matcher(sentence).find()) {
                boolean standalone = STANDALONE_VERIFY_TAG.matcher(sentence).matches();
                String context = standalone && !prevNonBlank.isEmpty() ? prevNonBlank : sentence;
                if (!standalone && HONEST_NOT_FOUND.matcher(sentence).find()
                        && !NOT_FOUND_BUT_ASSERTS.matcher(sentence).find()
                        && !VERIFIED_CLAIM.matcher(sentence).find()) {
                    prevNonBlank = sentence;
                    continue;
                }
                String own = withoutDocumentEffects(context);
                if (EXPLICIT_STATUTE_BASIS.matcher(own).find()) return true;
                if (onlyReportsDocument(context)) {
                    prevNonBlank = sentence;
                    continue;
                }
                if (LEGAL_CONCLUSION.matcher(own).find()) return true;
                if (!own.equals(context) || NON_LEGAL_MATTER.matcher(context).find()) {
                    prevNonBlank = sentence;
                    continue;
                }
                if (strictAmbiguous) return true;
            }
            prevNonBlank = sentence;
        }
        return false;
    }

    /** 本轮有的法规查到了、有的没查成。 */
    private boolean partlyLookedUp() {
        return lawLookupSucceeded && (!failedArticles.isEmpty() || statuteSearchUnresolved);
    }

    /**
     * 没点条号却写了「经核实」的说法，这一轮该不该标未核实（桌面与手机端同一口径，dev-board#3050）：
     * 一次没查成的按 {@link #hasUnverifiedLegalClaim}；查成一部分的见 {@link #hasPartialClaim}；全部查成的不标。
     */
    public synchronized boolean hasUnverifiedClaim(String answer) {
        if (!lawLookupSucceeded) return hasUnverifiedLegalClaim(answer, isStrictAmbiguous());
        return partlyLookedUp() && hasPartialClaim(answer, lookupErrored());
    }

    /** 没查到的那几条里，有没有是查询失败（断网、积分不足等），而不是查过、库里没有。 */
    private boolean lookupErrored() {
        return statuteSearchErrored && statuteSearchUnresolved || failedArticles.stream().anyMatch(erroredArticles::contains);
    }

    /**
     * 查成一部分时：整篇没点条号的，从严；点了条号的，只看哪一句写了「经核实」、自己下了法律结论，本句没点条号，
     * 下一句也不是它的出处（{@link #sourcedByNext}），说的又不是点了条号的那几句已经说过的结论（那是在复述查到的条文）。
     * 有查询失败的再细一层：分号隔开的、逗号后另说一件事的（{@link #splitAtCommas}）各看各的，结论词相同、说的却是另一件事的也算没有出处。
     */
    private boolean hasPartialClaim(String answer, boolean errored) {
        if (!cites(answer)) return hasUnverifiedLegalClaim(answer, true);
        List<String> parts = new ArrayList<>();
        // 分号另一头就点着条号的那几小句：换了结论词、说的仍是同一件事的，是在复述那一条
        Set<Integer> besideCitation = new HashSet<>();
        for (String sentence : SENTENCE_SPLIT.split(answer)) {
            if (sentence.isBlank()) continue;
            Matcher claim = LOOKUP_OR_VERIFY_CLAIM.matcher(sentence);
            if (!errored || !claim.find()) {
                parts.add(sentence);
                continue;
            }
            boolean beside = cites(sentence);
            for (String clause : sentence.split("[；;]")) {
                if (clause.isBlank()) continue;
                // 「经核实」管整句：分号隔开的小句自己没写的，补上再看
                boolean carries = LOOKUP_OR_VERIFY_CLAIM.matcher(clause).find() || cites(clause) || HONEST_NOT_FOUND.matcher(clause).find();
                for (String part : splitAtCommas(carries ? clause : claim.group() + "，" + clause)) {
                    if (beside) besideCitation.add(parts.size());
                    parts.add(part);
                }
            }
        }
        String cited = String.join("\n", parts.stream().filter(this::cites).toList());
        for (int i = 0; i < parts.size(); i++) {
            String part = parts.get(i);
            int next = i + 1;
            if (next < parts.size() && SOURCE_HEADING.matcher(parts.get(next)).matches()) next++;
            if (cites(part) || next < parts.size() && cites(parts.get(next)) && sourcedByNext(part, parts.get(next))) continue;
            if (UNVERIFIED_MARK.matcher(part).find() || !hasUnverifiedLegalClaim(part, false)) continue;
            List<String> conclusions = LEGAL_CONCLUSION.matcher(part).results().map(java.util.regex.MatchResult::group).toList();
            if (conclusions.isEmpty()) continue;
            boolean repeated = conclusions.stream().anyMatch(cited::contains) || besideCitation.contains(i);
            if (!repeated || errored && !sameSubject(part, cited)) return true;
        }
        return false;
    }

    /**
     * 网页查询准入。返回 null = 放行（并计数）；非 null = 不执行，把返回文本当作工具结果回给模型。
     * 未进入不可用态或不是网页查询工具时恒放行、不计数。
     */
    synchronized String admit(String toolName) {
        if (!down || toolName == null || !WEB_LOOKUP_TOOLS.contains(toolName)) return null;
        if (webLookups < MAX_WEB_LOOKUPS_AFTER_DOWN) {
            webLookups++;
            return null;
        }
        return LangText.of(
                "[系统提示] 北大法宝法源本轮不可用，替代查询（search_web / browse_url）已用满 "
                        + MAX_WEB_LOOKUPS_AFTER_DOWN + " 次，本次 " + toolName + " 未执行。"
                        + "不要再查找法条原文：现在就根据已有资料和你的法律知识回答用户；凡没有从权威来源取得原文的条文内容，"
                        + "逐条标注「未核实」（用户文件里写着的，注明文件即可，不标），不得写成已核实或已核对。",
                "[System notice] The PKULaw legal source is unavailable for this run and the alternative lookup budget "
                        + "(search_web / browse_url, " + MAX_WEB_LOOKUPS_AFTER_DOWN + " calls) is used up; this "
                        + toolName + " call was not executed. Stop looking for statute text: answer the user now with "
                        + "what you have and your legal knowledge, mark every statute text not retrieved from an authoritative source as "
                        + "\"unverified\" (what stands in the user's files is not marked; name the file), and never describe it as verified.");
    }

    /** 替代查询额度已用完（编排器据此把网页工具本轮余下下线）。 */
    synchronized boolean lookupsExhausted() {
        return down && webLookups >= MAX_WEB_LOOKUPS_AFTER_DOWN;
    }

    /** 放行的替代查询结果后面附一句：第几次、网页不是权威法源；用完那次说明下一步直接作答。非替代查询返回 null。 */
    synchronized String lookupNotice(String toolName) {
        if (!down || toolName == null || !WEB_LOOKUP_TOOLS.contains(toolName)) return null;
        boolean last = webLookups >= MAX_WEB_LOOKUPS_AFTER_DOWN;
        return LangText.of(
                "[系统提示] 法源不可用后的替代查询 " + webLookups + "/" + MAX_WEB_LOOKUPS_AFTER_DOWN
                        + "。网页内容不是权威法源，据此引用的条文须标「未核实」（用户文件里写着的，注明文件即可，不标）。"
                        + (last ? "额度已用完，search_web / browse_url 本轮不再提供：下一步直接根据已有资料回答。" : ""),
                "[System notice] Alternative lookup " + webLookups + "/" + MAX_WEB_LOOKUPS_AFTER_DOWN
                        + " after the legal source went down. Web pages are not an authoritative legal source; "
                        + "statute text taken from them must be marked \"unverified\" (what stands in the user's files is not marked; name the file)."
                        + (last ? " The budget is used up and search_web / browse_url are withdrawn for this run: "
                                + "answer next with what you have." : ""));
    }

    /**
     * 回答引用了具体法条：带法名的引用一律算；裸条号 >= 100 除非紧挨合同/协议名一律算；
     * 裸条号 < 100 只在回答没谈合同 / 协议时才算（审合同汇报里的「第三条」「第六条」是合同条款，不是法条）。
     */
    static boolean citesStatute(String answer) {
        return !extractStatuteCitations(answer).isEmpty();
    }

    /**
     * 收尾检查：
     * <ol>
     *   <li>存在未核实的法条引用（法源不可用、未登录、某条查询失败/查无、或回答写了「经核实」但所引条文未查到）
     *       → 点名未核实的条文并触发一次补标轮；已查到的不标；</li>
     *   <li>本轮一次法规查询也没成功时，无具体条号但写了核实宣称（严格态从严，工具在未查未败走折中规则）
     *       → 触发一次补标轮。</li>
     * </ol>
     */
    synchronized String finalAnswerReminder(String answer) {
        return finalAnswerReminder(answer, false);
    }

    /**
     * @param directNotice 问答模式（ASK）：只是引用了条文、没写「已核实」时不再补一轮，直接由 {@link #finalNotice} 附上说明。
     */
    synchronized String finalAnswerReminder(String answer, boolean directNotice) {
        if (finalReminded || answer == null) return null;
        // 查过法规但一条都没查到（查无 / 空结果）、或整轮没下发过法宝工具，与法源不可用同样从严：
        // 凭记忆写出的条文都要标（dev-board#3050）
        boolean strictCiteMode = isStrictAmbiguous();
        boolean claimsV = claimsVerified(answer);
        // 本轮查过法规：逐条看，只有查到原文的那一条不标；别条查到不替这一条作保，检索查无也不把已查到的打回（dev-board#3050 C-4）
        // 法规工具在却一次没查：带条号或引了条文原文的也标（只写法名的不标）
        if (strictCiteMode || lawLookupAttempted || !failedArticles.isEmpty() || claimsV || pkulawEverOffered) {
            List<CitedArticle> unverifiedCited = unverifiedCited(answer,
                    !strictCiteMode && !claimsV && !lawLookupAttempted && !pkulawEverOffered, false);
            List<String> unverified = displays(unverifiedCited);
            if (!unverified.isEmpty()) {
                finalReminded = true;
                pendingCorrection = true;
                pendingClaimOnly = false;
                pendingUnverified = List.copyOf(unverified);
                pendingUnverifiedCited = List.copyOf(unverifiedCited);
                pendingLanguageSample = answer;
                pendingNeverCalled = neverCalled();
                List<String> capped = capReached && !down && !notOfferedNotSignedIn
                        ? displays(unverifiedCited.stream().filter(c -> !failedForOtherReason(c)).toList()) : List.of();
                pendingCapDisplays = capped;
                // 服务端自己能补「未核实」的（没有查询失败、没自称核实、不是从严态）：不让模型多跑一轮（dev-board#3050）
                // 整轮没下发法宝工具、法源却没出问题（问答、交办、技能白名单），同样只是「没查」，也由服务端补
                boolean serverOnly = failedArticles.isEmpty() && !claimsV && (!strictCiteMode || neverCalled());
                if (directNotice && !down && !claimsV) {
                    pendingServerOnly = serverOnly;
                    return null;
                }
                if (serverOnly) {
                    pendingServerOnly = true;
                    return null;
                }
                String namedZh = formatNamedArticles(unverified, true);
                String namedEn = formatNamedArticles(unverified, false);
                if (!down && notOfferedNotSignedIn) {
                    return LangText.of(
                            "[系统提醒] 当前未登录账户，本轮未下发北大法宝法规检索工具，未能查询核实任何法条。你的回答引用了具体条文（" + namedZh + "），但没有标明这些条文内容未经权威来源核实"
                                    + (claimsV ? "，还写了「已核实 / 经核实」类说法" : "") + "。不要重写整段回答，也不要再调用工具："
                                    + "只用 <final> 补一段简短说明——说明因当前未登录账户未能查询权威法源，列出未核实条文（" + namedZh + "）并标注「未核实」（用户文件里写着的，注明文件即可，不标），"
                                    + "前文若有「已核实 / 经核实 / 已核对」之类说法要明确更正；内容取自北大法宝或国家法律法规数据库等权威来源返回的结果的，注明内容来自该结果即可，不要说已核对原文。",
                            "[System reminder] The user is not signed in, so PKULaw statute lookup tools were not offered in this run and no statute could be looked up in PKULaw. "
                                    + "Your answer cites specific statute articles (" + namedEn + ") without saying which texts were not verified against an authoritative source"
                                    + (claimsV ? ", and it claims they were verified" : "") + ". Do not rewrite the answer "
                                    + "and do not call tools: reply only with a short <final> note explaining that statute lookup was unavailable because the user is not signed in, "
                                    + "listing the unverified articles (" + namedEn + ") and marking them \"unverified\" (what stands in the user's files is not marked; name the file), "
                                    + "and explicitly correcting any earlier claim of verification; for text actually taken from an authoritative "
                                    + "source such as PKULaw or the national laws database, say the content comes from the result that source returned; do not say the original text was checked.");
                }
                if (down) {
                    return LangText.of(
                            "[系统提醒] 本轮北大法宝法源不可用，你的回答引用了具体条文（" + namedZh + "），但没有标明这些条文内容未经权威来源核实"
                                    + (claimsV ? "，还写了「已核实」类说法" : "") + "。不要重写整段回答，也不要再调用工具："
                                    + "只用 <final> 补一段简短说明——列出没有从权威来源取得原文的条文（" + namedZh + "）并标注「未核实」（用户文件里写着的，注明文件即可，不标），"
                                    + "前文若有「已核实 / 已核对」之类说法要明确更正；在北大法宝返回的结果里查到的条文不要标未核实；内容取自北大法宝或国家法律法规数据库等权威来源返回的结果的，注明内容来自该结果即可，不要说已核对原文。",
                            "[System reminder] The PKULaw legal source was unavailable in this run and your answer cites specific "
                                    + "statute articles (" + namedEn + ") without saying which texts were not verified against an authoritative source"
                                    + (claimsV ? ", and it claims they were verified" : "") + ". Do not rewrite the answer "
                                    + "and do not call tools: reply only with a short <final> note that lists the unverified articles (" + namedEn + ") "
                                    + "and marks them \"unverified\" (what stands in the user's files is not marked; name the file), leaving articles found in the results PKULaw returned unmarked, and explicitly "
                                    + "correct any earlier claim of verification; for text actually taken from an authoritative "
                                    + "source such as PKULaw or the national laws database, say the content comes from the result that source returned; do not say the original text was checked.");
                }
                if (!capped.isEmpty()) {
                    List<String> others = unverified.stream().filter(d -> !capped.contains(d)).toList();
                    String capZh = formatNamedArticles(capped, true), capEn = formatNamedArticles(capped, false);
                    return LangText.of(
                            "[系统提醒] 已到您设的花费上限，这几条没有去查（" + capZh + "）"
                                    + (others.isEmpty() ? "" : "；另有下列法条未能从权威法源查到（" + formatNamedArticles(others, true) + "）")
                                    + "，但你的回答未将其标为「未核实」" + (claimsV ? "，还写了「已核实 / 经核实」类说法" : "")
                                    + "。不要重写整段回答，也不要再调用工具：只用 <final> 补一段简短说明——说明已到用户设的花费上限、这几条没有去查，"
                                    + "把上述条文标为「未核实」（已经查到的条文不标；用户文件里写着的，注明文件即可，不标），不要说成查过没查到；"
                                    + "前文若有「已核实 / 经核实 / 已核对」之类说法要明确更正。",
                            "[System reminder] Your spending limit was reached, so these articles were not looked up (" + capEn + ")"
                                    + (others.isEmpty() ? "" : "; the following were not retrieved from an authoritative source (" + formatNamedArticles(others, false) + ")")
                                    + ", yet your answer does not mark them as unverified" + (claimsV ? " and claims they were verified" : "")
                                    + ". Do not rewrite the answer and do not call tools: reply only with a short <final> note saying the spending limit was reached "
                                    + "and these articles were not looked up, marking them \"unverified\" (leave articles found in the results PKULaw returned unmarked; what stands in "
                                    + "the user's files is not marked; name the file); do not say they were looked up and not found, and explicitly correct any "
                                    + "earlier claim of verification.");
                }
                return LangText.of(
                        "[系统提醒] 下列法条在本轮未能从权威法源查到或未经本轮查询核实（" + namedZh + "），但你的回答未将其标为「未核实」"
                                + (claimsV ? "，还写了「已核实 / 经核实」类说法" : "") + "。不要重写整段回答，也不要再调用工具："
                                + "只用 <final> 补一段简短说明——点名上述未核实条文（" + namedZh + "）并标为「未核实」（已经查到的条文不标；用户文件里写着的，注明文件即可，不标），"
                                + "前文若有「已核实 / 经核实 / 已核对」之类说法要明确更正。",
                        "[System reminder] The following cited articles were not retrieved or verified against an authoritative legal source in this run (" + namedEn + "), "
                                + "yet your answer does not mark them as unverified" + (claimsV ? " and claims they were verified" : "")
                                + ". Do not rewrite the answer and do not call tools: reply only with a short <final> note naming these unverified articles (" + namedEn + ") "
                                + "and marking them \"unverified\" (leave articles found in the results PKULaw returned unmarked; what stands in the user's files is not marked; name the file), "
                                + "and explicitly correct any earlier claim of verification.");
            }
        }
        // 查到了一部分、另一部分查询失败或查无，回答没点条号却写了「经核实」：也要更正（dev-board#3050）
        if (hasUnverifiedClaim(answer)) {
            boolean partial = partlyLookedUp();
            finalReminded = true;
            pendingCorrection = true;
            pendingClaimOnly = true;
            pendingPartial = partial;
            pendingUnverifiedCited = List.of();
            if (partial) {
                pendingUnverified = List.of();
                pendingLanguageSample = answer;
                return LangText.of(
                        "[系统提醒] 本轮有法条未能从权威法源查到，你的回答却不点明条文就写了「经核实 / 已查证」类说法。不要重写整段回答，也不要再调用工具："
                                + "只用 <final> 补一段简短说明——更正前文已核实类说法，点明哪些法律依据在北大法宝返回的结果里查到了、哪些未能查到，未查到的标为「未核实」（用户文件里写着的，注明文件即可，不标）。",
                        "[System reminder] Some statute articles could not be retrieved from an authoritative source in this run, yet your answer claims verification without naming the articles. "
                                + "Do not rewrite the answer and do not call tools: reply only with a short <final> note correcting the verification claim, stating which legal basis was retrieved and which was not, "
                                + "and marking what was not retrieved as \"unverified\" (what stands in the user's files is not marked; name the file).");
            }
            pendingUnverified = List.of();
            pendingLanguageSample = answer;
            if (!down && notOfferedNotSignedIn) {
                return LangText.of(
                        "[系统提醒] 当前未登录账户，本轮未下发北大法宝法规检索工具，一次法规查询也没有成功。你的回答写了「经核实 / 已查证 / 经查询」类说法，但所涉法律依据并未经权威法源核实。"
                                + "不要重写整段回答，也不要再调用工具：只用 <final> 补一段简短说明——更正前文已核实类说法，说明因当前未登录账户未能查询权威法源，上述法律依据标为「未核实」（用户文件里写着的，注明文件即可，不标）。",
                        "[System reminder] The user is not signed in, so PKULaw statute lookup tools were not offered in this run and no statute lookup succeeded. "
                                + "Your answer claims verification or lookup of legal basis without retrieving an authoritative source. Do not rewrite the answer and do not call tools: "
                                + "reply only with a short <final> note correcting the earlier verification claim, explaining that statute lookup was unavailable because the user is not signed in, "
                                + "and marking the legal basis as \"unverified\" (what stands in the user's files is not marked; name the file).");
            }
            return LangText.of(
                    "[系统提醒] 本轮没有成功完成任何法规检索，你的回答却写了「经核实 / 已查证 / 经查询」类说法。不要重写整段回答，也不要再调用工具："
                            + "只用 <final> 补一段简短说明——明确更正前文已核实类说法，并将未经权威法源核实的法律依据标为「未核实」（用户文件里写着的，注明文件即可，不标）。",
                    "[System reminder] No statute lookup succeeded in this run, yet your answer claims legal verification. Do not rewrite the answer and do not call tools: "
                            + "reply only with a short <final> note correcting the earlier verification claim and marking the legal basis not retrieved from an authoritative source as \"unverified\" (what stands in the user's files is not marked; name the file).");
        }
        return null;
    }

    /**
     * 3.7 服务端兜底（不靠模型自己说）：
     * <ul>
     *   <li>3.5 触发补标轮后，若模型仍未标「未核实」、仍自称已核实，或未登录场景仍未说明未登录原因，由服务端追加说明（有具体未核实条文时点名列出，已查到的不标）；</li>
     *   <li>开场因未登录未下发法宝工具时，即使模型首轮自标了「未核实」但未说明未登录原因，也由服务端补明未登录原因并点名未核实条文。</li>
     * </ul>
     */
    synchronized String finalNotice(String answer) {
        return finalNotice(answer, false);
    }

    /**
     * @param numberedLeftToSourceCheck 没有查询失败、没自称核实时，带条号的引用交给回答下方的出处提醒（dev-board#2969，它看得到以前查过的、
     *        案件文件里写着的、律师贴的）：这里只补引了条文原文、没写条号的那几处，免得两处各说一遍、说法还不一样。
     */
    synchronized String finalNotice(String answer, boolean numberedLeftToSourceCheck) {
        if (answer == null) return null;
        String sample = pendingCorrection && !pendingLanguageSample.isEmpty() ? pendingLanguageSample : answer;
        List<CitedArticle> deferredBefore = deferredCited;
        String main = mainNotice(answer, numberedLeftToSourceCheck);
        if (deferredCited == deferredBefore && !deferredCited.isEmpty()) {
            // 这次没有重新交给出处提醒（如改写语言后的回答）：只留最终回答里仍引着的那几条（#3050 第六轮 SF4）
            List<CitedArticle> now = extractStatuteCitations(answer);
            deferredCited = deferredCited.stream().filter(d -> now.stream().anyMatch(c -> equivalent(c.key(), d.key()))).toList();
            deferredSample = answer;
        }
        String attribution = ATTRIBUTED_TO_USER.matcher(answer).find() ? null : userTextAttribution(sample);
        if (main == null) return attribution;
        return attribution == null ? main : main + attribution;
    }

    private String mainNotice(String answer, boolean numberedLeftToSourceCheck) {
        if (pendingCorrection) {
            pendingCorrection = false;
            boolean claimOnly = pendingClaimOnly;
            pendingClaimOnly = false;
            boolean partial = pendingPartial;
            pendingPartial = false;
            List<String> unverified = pendingUnverified;
            List<CitedArticle> unverifiedCited = pendingUnverifiedCited;
            List<String> capped = pendingCapDisplays;
            boolean neverCalled = pendingNeverCalled;
            boolean serverOnly = pendingServerOnly;
            pendingServerOnly = false;
            pendingUnverified = List.of();
            pendingUnverifiedCited = List.of();
            pendingCapDisplays = List.of();
            pendingNeverCalled = false;
            boolean marked = UNVERIFIED_MARK.matcher(answer).find();
            boolean stillClaims = partial ? hasPartialClaim(answer, lookupErrored())
                    : claimOnly ? hasUnverifiedLegalClaim(answer, true) : claimsVerified(answer);
            boolean hasLoginReason = down || !notOfferedNotSignedIn || NOT_SIGNED_IN_REASON.matcher(answer).find();
            // 逐条看：别处有一个「未核实」不替仍未标的那一条作保（dev-board#3050）
            List<String> stillUnmarked = marked ? stillUnmarked(answer, unverifiedCited) : unverified;
            // 因花费上限没去查的：更正没说是花费上限，原因要补上（#3050 第五轮 B2）
            List<String> capNoReason = SPENDING_CAP_REASON.matcher(answer).find() ? List.of()
                    : unverified.stream().filter(capped::contains).toList();
            if (marked && stillUnmarked.isEmpty() && capNoReason.isEmpty() && !stillClaims && hasLoginReason) return null;
            if (marked) {
                List<String> still = unverified.stream().filter(d -> stillUnmarked.contains(d) || capNoReason.contains(d)).toList();
                if (!still.isEmpty()) unverified = still;
            }
            String sample = pendingLanguageSample.isEmpty() ? answer : pendingLanguageSample;
            if (partial) return partialFailureNotice(sample);
            List<String> cap = unverified.stream().filter(capped::contains).toList();
            if (!cap.isEmpty()) {
                List<String> others = unverified.stream().filter(d -> !capped.contains(d)).toList();
                return spendingCapNotice(sample, cap) + (others.isEmpty() ? "" : fallbackNotice(sample, false, true, others));
            }
            if (serverOnly && numberedLeftToSourceCheck) {
                List<String> still = unverified;
                deferredCited = unverifiedCited.stream()
                        .filter(c -> !c.key().number().startsWith("quote@") && still.contains(c.display())).toList();
                deferredSample = sample;
                deferredNeverCalled = neverCalled;
                List<String> quoted = displays(unverifiedCited.stream().filter(c -> c.key().number().startsWith("quote@")).toList());
                unverified = unverified.stream().filter(quoted::contains).toList();
                if (unverified.isEmpty()) return null;
            }
            if (neverCalled && !unverified.isEmpty()) return neverCalledNotice(sample, unverified);
            return fallbackNotice(sample, !down && notOfferedNotSignedIn, !down && !notOfferedNotSignedIn, unverified);
        }
        if (!down && notOfferedNotSignedIn && !NOT_SIGNED_IN_REASON.matcher(answer).find()) {
            List<String> unverified = unverifiedCitations(answer, false, true);
            if (!unverified.isEmpty()) {
                return fallbackNotice(answer, true, false, unverified);
            }
        }
        return null;
    }

    /**
     * 交给出处提醒的带条号引用里，出处提醒没有看过的那几条（没有案件文件服务）：在正文补「未核实」。
     * decided：出处提醒已经说过的引用（点了名的、找到出处的、说了没核对完的），这些不再说。没有要补的就是 null；取一次即清空。
     */
    public synchronized String deferredNotice(Collection<LegalSourceCheck.Item> decided) {
        List<CitedArticle> left = deferredCited.stream().filter(c -> decided == null || decided.stream().noneMatch(i ->
                c.key().number().equals(i.article())
                        && (c.key().law() == null || i.law() == null || LegalSourceCheck.sameLaw(c.key().law(), i.law())))).toList();
        String sample = deferredSample;
        boolean never = deferredNeverCalled;
        deferredCited = List.of();
        deferredSample = "";
        deferredNeverCalled = false;
        if (left.isEmpty()) return null;
        List<String> named = displays(left);
        return never ? neverCalledNotice(sample, named)
                : fallbackNotice(sample, !down && notOfferedNotSignedIn, !down && !notOfferedNotSignedIn, named);
    }

    /** 手机端无具体条号但写了核实宣称时的末段提醒（按本轮只查成一部分 / 未下发工具 / 法源不可用 / 未查成区分文案）。 */
    public synchronized String mobileClaimFallbackNotice(String languageSample) {
        if (partlyLookedUp()) return partialFailureNotice(languageSample).stripLeading();
        return fallbackNotice(languageSample, !down && notOfferedNotSignedIn, !down && !notOfferedNotSignedIn, List.of()).stripLeading();
    }

    /** 到了用户设的花费上限、没有去查的条文：说原因，不说成查过没查到（dev-board#3050 C-9）。 */
    private static String spendingCapNotice(String languageSample, List<String> capped) {
        boolean zh = hasHan(languageSample);
        String named = formatNamedArticles(capped, zh);
        return zh
                ? "\n\n未核实：已到您设的花费上限，这几条没有去查，引用前请核对原文（" + named + "）。"
                : "\n\nUnverified: Your spending limit was reached, so these articles were not looked up—please check the official text before use (" + named + ").";
    }

    /** 法规工具在、本轮一次没查：照实说没查，不说成查过没查到（dev-board#3050）。 */
    private static String neverCalledNotice(String languageSample, List<String> unverified) {
        boolean zh = hasHan(languageSample);
        String named = formatNamedArticles(unverified, zh);
        return zh
                ? "\n\n未核实：本轮没有查询权威法源核实下列法条，引用前请核对原文（" + named + "）。"
                : "\n\nUnverified: these cited provisions were not looked up in an authoritative legal source in this run—please check the official text before use (" + named + ").";
    }

    /**
     * 本轮只是没查：法规工具在却一次没查，或整轮没下发法宝工具、法源也没出问题（不是未登录、不可用、查过查无）。
     * 这时只标点了法名的条号、条号够大的与引了条文原文的；没写法名的「第三条」多是合同条款，不标。
     */
    private boolean neverCalled() {
        return (pkulawEverOffered || lawToolsNeverOffered()) && !lawLookupAttempted && !down && !notOfferedNotSignedIn;
    }

    /** 查询失败或查无、且不是因为花费上限没去查。 */
    private boolean failedForOtherReason(CitedArticle c) {
        if (!isFailed(c)) return false;
        return capSkipped.stream().noneMatch(k -> equivalent(k, c.key()));
    }

    private static String partialFailureNotice(String languageSample) {
        return hasHan(languageSample)
                ? "\n\n未核实：本轮有法条未能从权威法源查到，以上未点明条文的法律依据未经逐条核实，引用前请核对原文。"
                : "\n\nUnverified: some statute articles could not be retrieved from an authoritative source in this run; "
                        + "the legal basis above that does not name its articles has not been verified article by article—please check the official text before use.";
    }

    private static String fallbackNotice(String languageSample, boolean notSignedIn, boolean neverQueried, List<String> unverified) {
        boolean zh = hasHan(languageSample);
        if (unverified != null && !unverified.isEmpty()) {
            String named = formatNamedArticles(unverified, zh);
            if (notSignedIn) {
                return zh
                        ? "\n\n未核实：当前未登录账户，本轮未下发法规检索工具，下列法条未经权威法源核实，引用前请登录并核对原文（" + named + "）。"
                        : "\n\nUnverified: you are not signed in, so statute lookup tools were not available in this run; "
                                + "the following cited provisions have not been verified against an authoritative legal source—please sign in and check the official text before use (" + named + ").";
            }
            if (neverQueried) {
                return zh
                        ? "\n\n未核实：下列法条本轮未能从权威法源查到或未查询核实，引用前请核对原文（" + named + "）。"
                        : "\n\nUnverified: the following cited provisions were not retrieved or verified against an authoritative legal source in this run—please check the official text before use (" + named + ").";
            }
            return zh
                    ? "\n\n未核实：本轮法规检索不可用，下列法条未经权威法源核实，引用前请核对原文（" + named + "）。"
                    : "\n\nUnverified: statute lookup was unavailable in this run; "
                            + "the following cited provisions have not been verified against an authoritative legal source—please check the official text before use (" + named + ").";
        }
        if (notSignedIn) {
            return zh
                    ? "\n\n未核实：当前未登录账户，本轮未下发法规检索工具，以上涉及的法条与法律依据未经权威法源核实，引用前请登录并核对原文。"
                    : "\n\nUnverified: you are not signed in, so statute lookup tools were not available in this run; "
                            + "the cited statute provisions and legal basis above have not been verified against an authoritative legal source—please sign in and check the official text before use.";
        }
        if (neverQueried) {
            return zh
                    ? "\n\n未核实：本轮未成功完成法规检索，以上涉及的法条与法律依据未经权威法源核实，引用前请核对原文。"
                    : "\n\nUnverified: no statute lookup succeeded in this run; "
                            + "the cited statute provisions and legal basis above have not been verified against an authoritative legal source—please check the official text before use.";
        }
        return zh
                ? "\n\n未核实：本轮法规检索不可用，以上涉及的法条与法律依据未经权威法源核实，引用前请核对原文。"
                : "\n\nUnverified: statute lookup was unavailable in this run; "
                        + "the cited statute provisions and legal basis above have not been verified against an authoritative legal source—please check the official text before use.";
    }

    /**
     * 待点名的条文里，这段更正仍没标未核实的那些：更正里引了却没标的，以及更正里根本没提、也没有「以上条文均未核实」
     * 这类整体说明的（只看更正这一段，没提到的不算已标，#3050 第五轮 B2）。引了条文原文、没写条号的照旧按有标注算。
     */
    private List<String> stillUnmarked(String answer, List<CitedArticle> pending) {
        if (pending.isEmpty()) return List.of();
        if (!claimsVerified(answer) && hasGlobalUnverifiedDisclaimer(answer, sentenceSpans(answer))) return List.of();
        List<ArticleKey> mentioned = citations(answer).stream().map(CitedArticle::key).toList();
        List<ArticleKey> open = unverifiedCited(answer, false, false).stream().map(CitedArticle::key).toList();
        // 没写条号的原文引用：更正里有一句既说未核实、又指明是所引条文 / 原文的，才算标了（#3050 第六轮 B6）；
        // 这一句点了条号的（「第585条原文未核实」）说的是那一条的原文，不算标了没写条号的引文（#3050 第七轮 B4）
        boolean quoteMarked = sentenceSpans(answer).stream().map(sp -> answer.substring(sp[0], sp[1]))
                .anyMatch(t -> UNVERIFIED_MARK.matcher(t).find() && QUOTE_REFERENCE.matcher(t).find()
                        && extractStatuteCitations(t).isEmpty());
        return displays(pending.stream().filter(p -> p.key().number().startsWith("quote@") ? !quoteMarked
                : mentioned.stream().noneMatch(o -> equivalent(o, p.key())) || open.stream().anyMatch(o -> equivalent(o, p.key()))).toList());
    }

    /** 指着原文引用说的：「所引条文」「引文」「原文」「quoted」。 */
    private static final Pattern QUOTE_REFERENCE = Pattern.compile("所引|引文|引用的(?:条文|原文|规定)|原文|(?i:quot)");

    private List<String> unverifiedCitations(String answer, boolean onlyExplicitlyFailed, boolean ignoreSentenceMark) {
        return displays(unverifiedCited(answer, onlyExplicitlyFailed, ignoreSentenceMark));
    }

    private static List<String> displays(List<CitedArticle> cited) {
        return List.copyOf(new LinkedHashSet<>(cited.stream().map(CitedArticle::display).toList()));
    }

    private List<CitedArticle> unverifiedCited(String answer, boolean onlyExplicitlyFailed, boolean ignoreSentenceMark) {
        List<CitedArticle> cited = citations(answer);
        if (neverCalled()) cited = withQuotedProvisions(answer, cited.stream().filter(LawSourceDownPolicy::namedOrStatuteSized).toList());
        if (cited.isEmpty()) return List.of();
        List<int[]> sentences = sentenceSpans(answer);
        boolean broadClaim = BROAD_VERIFIED_CLAIM.matcher(answer).find();
        boolean globalUnverified = !claimsVerified(answer) && hasGlobalUnverifiedDisclaimer(answer, sentences);

        List<CitedArticle> kept = new ArrayList<>();
        for (int i = 0; i < cited.size(); i++) {
            CitedArticle c = cited.get(i);
            // 同一条出现几次只看第一次（dev-board#3050）
            if (cited.subList(0, i).stream().anyMatch(o -> equivalent(o.key(), c.key()))) continue;
            // 律师贴进来的条文也不算核实过：分不出是原文还是概括、主张（#3050 第八轮复核 BLOCKING 3）
            if (isVerified(c)) continue;
            if (onlyExplicitlyFailed && !isFailed(c)) continue;
            if (!ignoreSentenceMark) {
                int[] span = sentences.stream().filter(p -> c.start() >= p[0] && c.start() < p[1])
                        .findFirst().orElse(new int[]{c.start(), c.end()});
                String sent = answer.substring(span[0], span[1]);
                Matcher trail = Pattern.compile("^.?\\s?[(（][^()（）\\n]{1,40}[)）]")
                        .matcher(answer.substring(span[1], Math.min(answer.length(), span[1] + 45)));
                List<ArticleKey> keys = new ArrayList<>();
                List<List<Integer>> groups = new ArrayList<>();
                for (CitedArticle o : cited) {
                    if (o.start() < span[0] || o.start() >= span[1]) continue;
                    int g = 0;
                    while (g < keys.size() && !equivalent(keys.get(g), o.key())) g++;
                    if (g == keys.size()) { keys.add(o.key()); groups.add(new ArrayList<>()); }
                    groups.get(g).add(o.start());
                }
                int which = 0;
                while (which < keys.size() && !equivalent(keys.get(which), c.key())) which++;
                boolean trailMark = trail.find() && UNVERIFIED_MARK.matcher(trail.group()).find()
                        && trailCovers(trail.group(), groups.size(), which);
                boolean contradicted = broadClaim || claimsVerified(sent);
                if (!contradicted) {
                    if (globalUnverified || trailMark || markCovers(answer, span, groups, which, UNVERIFIED_MARK)) continue;
                    if (honestlyNotFound(answer, span, c, cited)) continue;
                }
            }
            kept.add(c);
        }
        if (kept.isEmpty()) return List.of();

        Set<String> namedNumbers = new HashSet<>();
        for (CitedArticle c : kept) {
            if (c.key().law() != null) namedNumbers.add(c.key().number());
        }
        Map<String, CitedArticle> dedup = new LinkedHashMap<>();
        for (CitedArticle c : kept) {
            if (c.key().law() == null && namedNumbers.contains(c.key().number())) continue;
            String k = (c.key().law() == null ? "" : c.key().law()) + "#" + c.key().number();
            dedup.putIfAbsent(k, c);
        }
        return List.copyOf(dedup.values());
    }

    /** 加上没写条号、但引了条文原文的引用（「《民法典》规定：“……”」）；只写法名的不算。 */
    private static List<CitedArticle> withQuotedProvisions(String answer, List<CitedArticle> cited) {
        List<CitedArticle> out = new ArrayList<>(cited);
        for (Pattern p : List.of(QUOTED_PROVISION_ZH, QUOTED_PROVISION_EN)) {
            Matcher m = p.matcher(answer);
            while (m.find()) {
                String law = m.group("law").strip();
                boolean zh = p == QUOTED_PROVISION_ZH;
                if (zh ? !statuteTitle(law) : EN_NOT_A_LAW.matcher(law).find()) continue;
                if (overlaps(out, m.start(), m.end())) continue;
                String display = zh ? "《" + law + "》所引条文" : law + " (quoted text)";
                out.add(new CitedArticle(new ArticleKey(LegalSourceCheck.norm(law), "quote@" + m.start()), display, m.start(), m.end()));
            }
        }
        out.sort(Comparator.comparingInt(CitedArticle::start));
        return out;
    }

    private static final Pattern FORMER_OR_LATTER = Pattern.compile("(前者|后者)|(?i)\\bthe\\s+(former|latter)\\b");

    /**
     * 一句里的「未核实」管不管 at 这一处引用（#3050 第五轮 B6）。句里只引了一条：管。引了几条：只管同一分句里的；
     * 标注所在分句没引条文时，「前者 / 后者」只管它指的那条，没主语的（「，未核实。」「以上条文未核实」）管全部。
     * groups：句中引的每一条（按首次出现排）各处出现的起点；which：要看的那一条在 groups 里的序号。
     */
    /** 句后括号（「。（前者未核实）」）管不管第 which 条：句里只引了一条或没写前者 / 后者的管全部（#3050 第六轮 B4）。 */
    static boolean trailCovers(String trail, int groupCount, int which) {
        if (groupCount <= 1) return true;
        Boolean refers = formerOrLatterCovers(trail, groupCount, which);
        return refers == null || refers;
    }

    /**
     * 「前者 / 后者」指不指第 which 条；一个都没写返回 null。「前者和后者均未核实」两个都写了，两条都管（#3050 第七轮 SF1）。
     */
    private static Boolean formerOrLatterCovers(String text, int groupCount, int which) {
        Matcher fl = FORMER_OR_LATTER.matcher(text);
        Boolean covers = null;
        while (fl.find()) {
            boolean former = "前者".equals(fl.group(1)) || "former".equalsIgnoreCase(fl.group(2));
            covers = Boolean.TRUE.equals(covers) || which == (former ? 0 : groupCount - 1);
        }
        return covers;
    }

    static boolean markCovers(String text, int[] span, List<List<Integer>> groups, int which, Pattern mark) {
        String sent = text.substring(span[0], span[1]);
        if (!mark.matcher(sent).find()) return false;
        if (groups.size() <= 1 || which < 0 || which >= groups.size()) return true;
        List<int[]> clauses = new ArrayList<>();
        int from = span[0];
        for (Matcher m = CLAUSE_SPLIT.matcher(sent); m.find(); ) {
            clauses.add(new int[]{from, span[0] + m.start()});
            from = span[0] + m.end();
        }
        clauses.add(new int[]{from, span[1]});
        for (int[] cl : clauses) {
            String clause = text.substring(cl[0], cl[1]);
            if (!mark.matcher(clause).find()) continue;
            boolean citesHere = groups.stream().flatMap(List::stream).anyMatch(p -> p >= cl[0] && p < cl[1]);
            if (citesHere) {
                if (groups.get(which).stream().anyMatch(p -> p >= cl[0] && p < cl[1])) return true;
                continue;
            }
            Boolean refers = formerOrLatterCovers(clause, groups.size(), which);
            if (refers == null || refers) return true;
        }
        return false;
    }

    /** 引文所在分句如实说没查到这一条：分句里没有转折断言、法律结论，也不是在说「没找到相反规定 / 推翻它的判例」。 */
    private static boolean honestlyNotFound(String answer, int[] span, CitedArticle c, List<CitedArticle> cited) {
        if (formerOrLatterNotFound(answer, span, c, cited)) return true;
        int from = span[0], to = span[1];
        Matcher m = CLAUSE_SPLIT.matcher(answer.substring(span[0], span[1]));
        while (m.find()) {
            int at = span[0] + m.start();
            if (at < c.start()) from = span[0] + m.end();
            else if (at >= c.end()) { to = at; break; }
        }
        String clause = answer.substring(from, to);
        return HONEST_NOT_FOUND.matcher(clause).find() && !NOT_FOUND_BUT_ASSERTS.matcher(clause).find()
                && !LEGAL_CONCLUSION.matcher(clause).find() && !NOT_FOUND_OTHER_THING.matcher(clause).find();
    }

    /** 「第A条与第B条，前者未查到」：前者指句中第一条、后者指最后一条。 */
    private static boolean formerOrLatterNotFound(String answer, int[] span, CitedArticle c, List<CitedArticle> cited) {
        List<CitedArticle> inSentence = cited.stream().filter(o -> o.start() >= span[0] && o.start() < span[1]).toList();
        if (inSentence.size() < 2) return false;
        Matcher m = FORMER_LATTER_NOT_FOUND.matcher(answer.substring(span[0], span[1]));
        while (m.find()) {
            CitedArticle target = "前者".equals(m.group(1)) ? inSentence.get(0) : inSentence.get(inSentence.size() - 1);
            String clause = m.group();
            if (target == c && !NOT_FOUND_BUT_ASSERTS.matcher(clause).find() && !LEGAL_CONCLUSION.matcher(clause).find()
                    && !NOT_FOUND_OTHER_THING.matcher(clause).find()) return true;
        }
        return false;
    }

    private boolean isVerified(CitedArticle c) {
        if (c.key().law() != null) {
            return !isFailedKey(c.key()) && verifiedArticles.stream().anyMatch(v -> v.sameAs(c.key()));
        }
        return !failedBareNumbers.contains(c.key().number()) && verifiedBareNumbers.contains(c.key().number());
    }

    private boolean isFailed(CitedArticle c) {
        if (c.key().law() != null) return isFailedKey(c.key());
        return failedBareNumbers.contains(c.key().number());
    }

    private boolean isFailedKey(ArticleKey key) {
        return failedArticles.stream().anyMatch(f -> f.sameAs(key));
    }

    /** 回答引的法条，加上本轮按条号查过的规章（名字以「办法、规定」结尾，和公司制度分不清，没查过的不认）。 */
    private List<CitedArticle> citations(String answer) {
        List<CitedArticle> statutes = extractStatuteCitations(answer), regulations = regulations(answer);
        if (regulations.isEmpty()) return statutes;
        List<CitedArticle> out = new ArrayList<>(regulations);
        statutes.stream().filter(c -> !overlaps(regulations, c.start(), c.end())).forEach(out::add);
        out.sort(Comparator.comparingInt(CitedArticle::start));
        return out;
    }

    private boolean cites(String text) {
        return !citations(text).isEmpty();
    }

    /** 「公司《差旅费管理办法》」「我司的《……》」：说的是自己的制度。 */
    private static final Pattern OWN_RULES_BEFORE = Pattern.compile(
            "(?:(?<!上市)公司|我司|贵司|该司|集团|单位|本所|内部|甲方|乙方|双方)(?:现行|内部|自己|制定|发布)?的?\\s*《?$");
    private static final int SHORTEST_REGULATION_NAME = 6;

    private List<CitedArticle> regulations(String answer) {
        if (answer == null || answer.isBlank()) return List.of();
        List<ArticleKey> queried = queriedTitles.entrySet().stream().filter(e -> !statuteTitle(e.getValue())).map(Map.Entry::getKey).toList();
        if (queried.isEmpty()) return List.of();
        List<CitedArticle> out = new ArrayList<>();
        for (LawCitation c : LawCitation.findAll(answer)) {
            String num = normalizeArticleNumber(c.articleNumber());
            if (num == null || isStatuteTitle(c) || ownRules(answer, answer.lastIndexOf('《', c.start()))) continue;
            ArticleKey key = new ArticleKey(LegalSourceCheck.norm(c.lawTitle()), num);
            if (queried.stream().noneMatch(q -> q.number().equals(num) && sameRegulation(q.law(), key.law()))) continue;
            out.add(new CitedArticle(key, (c.raw().startsWith("第") ? "《" + c.lawTitle() + "》" + c.raw() : c.raw()).strip(), c.start(), c.end()));
        }
        // 没写书名号的，按查过的名字找
        for (String law : new LinkedHashSet<>(queried.stream().map(ArticleKey::law).toList())) {
            Matcher m = Pattern.compile(Pattern.quote(law) + "\\s*(?:[(（][^()（）\\n]{1,20}[)）])?\\s*(" + BARE_ARTICLE.pattern() + ")").matcher(answer);
            while (m.find()) {
                String num = m.group("art") == null ? null : normalizeNumberParts(m.group("art"), m.group("sub"));
                ArticleKey key = new ArticleKey(law, num);
                if (num == null || !queried.contains(key) || overlaps(out, m.start(), m.end()) || ownRules(answer, m.start())) continue;
                out.add(new CitedArticle(key, m.group().strip(), m.start(), m.end()));
            }
        }
        return out;
    }

    private static boolean ownRules(String answer, int titleStart) {
        return titleStart > 0 && OWN_RULES_BEFORE.matcher(answer.substring(Math.max(0, titleStart - 12), titleStart)).find();
    }

    /** 同名，或一个是另一个去掉发文机关、地区后的简称。 */
    private static boolean sameRegulation(String a, String b) {
        return a.equals(b) || Math.min(a.length(), b.length()) >= SHORTEST_REGULATION_NAME && (a.endsWith(b) || b.endsWith(a));
    }

    /** 回答引了、按条号查过没查成的规章：手机端的出处提醒（{@link LegalSourceCheck#find}）不认规章，由这里点名。 */
    public synchronized List<String> unretrievedRegulations(String answer) {
        List<CitedArticle> regulations = regulations(answer);
        return regulations.isEmpty() ? List.of() : displays(unverifiedCited(answer, true, false).stream().filter(regulations::contains).toList());
    }

    private void rememberTitle(ArticleKey queried, String argsJson) {
        if (queried != null) queriedTitles.putIfAbsent(queried,
                cn.hutool.json.JSONUtil.parseObj(argsJson).getStr("title", "").replaceAll("[《》]", "").strip());
    }

    /**
     * 本轮按条号查过、查询失败、到最后也没查成的条文，回答给了法律结论却没提到它：回答下方写明这几条没查成（dev-board#3050）。
     * 正文提到了的由正文点名，namedBelow（下方已点名的）不重复；查过、库里没有的不说。没有就是空串。
     */
    public synchronized String neverRetrievedNotice(String answer, Collection<LegalSourceCheck.Item> namedBelow) {
        if (queriedTitles.keySet().stream().noneMatch(this::neverRetrieved) || !givesLegalConclusion(answer)) return "";
        List<CitedArticle> mentioned = citations(answer);
        List<ArticleKey> left = new ArrayList<>();
        for (ArticleKey k : queriedTitles.keySet()) {
            if (!neverRetrieved(k) || left.stream().anyMatch(k::sameAs) || mentioned.stream().anyMatch(c -> equivalent(c.key(), k))) continue;
            if (namedBelow.stream().anyMatch(i -> equivalent(new ArticleKey(i.law(), i.article() == null ? "" : i.article()), k))) continue;
            left.add(k);
        }
        return left.isEmpty() ? "" : com.checkba.service.assignment.AssignmentTexts.neverRetrievedNotice(answer,
                left.stream().map(k -> Map.entry(queriedTitles.get(k), k.number())).toList());
    }

    private boolean neverRetrieved(ArticleKey k) {
        return failedArticles.contains(k) && (erroredArticles.contains(k) || capSkipped.contains(k)) && everFound.stream().noneMatch(k::sameAs);
    }

    /** 点了条文的句子里这些就是结论；没点条文的只认「不得、有权、无权」，且说的不是合同、材料。 */
    private static final Pattern PLAIN_NORM = Pattern.compile("不得(?!不)|有权|无权|(?i)\\b(?:may|must|shall)\\s+not\\b(?!\\s+(?:need|want|have|be\\s+able))");
    /** 英文的改稿汇报（中文的见 {@link #DOCUMENT_EDIT_CONTEXT}）。 */
    private static final Pattern REPORTS_EDIT = Pattern.compile("(?i)\\b(?:I|we)(?:\\s+have|['’]ve)?\\s+(?:now\\s+|also\\s+)?(?:changed|revised|amended|edited|updated|reworded|rewritten|replaced|inserted|added|deleted|removed)\\b");
    private static final Pattern ASKS = Pattern.compile("(?:[？?]|吗[。.]?)\\s*$");

    /** 回答有没有给法律结论：改稿汇报、转述文书、核对材料、提问、如实说没查到、已标未核实的都不算；拿不准的算。 */
    private boolean givesLegalConclusion(String answer) {
        if (answer == null || answer.isBlank()) return false;
        List<int[]> spans = sentenceSpans(answer);
        if (!claimsVerified(answer) && hasGlobalUnverifiedDisclaimer(answer, spans)) return false;
        for (int[] span : spans) {
            String s = answer.substring(span[0], span[1]);
            if (s.isBlank() || ASKS.matcher(s).find() || UNVERIFIED_MARK.matcher(s).find()
                    || HONEST_NOT_FOUND.matcher(s).find() && !NOT_FOUND_BUT_ASSERTS.matcher(s).find()) continue;
            if (OWN_JUDGMENT.matcher(s).find()) return true;
            if (DOCUMENT_EDIT_CONTEXT.matcher(s).find() || REPORTS_EDIT.matcher(s).find() || onlyReportsDocument(s)) continue;
            if (LEGAL_CONCLUSION.matcher(withoutDocumentEffects(s)).find()) return true;
            if (NORM.matcher(s).find() && cites(s)) return true;
            if (PLAIN_NORM.matcher(s).find() && !NON_LEGAL_MATTER.matcher(s).find()) return true;
        }
        return false;
    }

    private static List<CitedArticle> extractStatuteCitations(String answer) {
        if (answer == null || answer.isBlank()) return List.of();
        List<CitedArticle> out = new ArrayList<>();
        for (LawCitation c : LawCitation.findAll(answer)) {
            if (!isStatuteTitle(c)) continue;
            String num = normalizeArticleNumber(c.articleNumber());
            if (num == null) continue;
            String display = c.raw().startsWith("第") ? "《" + c.lawTitle() + "》" + c.raw() : c.raw();
            out.add(new CitedArticle(new ArticleKey(LegalSourceCheck.norm(c.lawTitle()), num), display.strip(), c.start(), c.end()));
        }
        for (Pattern p : List.of(NAMED_ARTICLE_OF_EN, NAMED_LAW_ARTICLE_EN)) {
            Matcher m = p.matcher(answer);
            while (m.find()) {
                String law = m.group("law").strip();
                if (EN_NOT_A_LAW.matcher(law).find()) continue;
                String num = normalizeNumberParts(m.group("art"), m.group("sub"));
                if (num == null) continue;
                if (overlaps(out, m.start(), m.end())) continue;
                out.add(new CitedArticle(new ArticleKey(LegalSourceCheck.norm(law), num), m.group().strip(), m.start(), m.end()));
            }
        }
        boolean hasContractWord = CONTRACT_CONTEXT.matcher(answer).find() || DOCUMENT_EDIT_CONTEXT.matcher(answer).find();
        Matcher bare = BARE_ARTICLE.matcher(answer);
        while (bare.find()) {
            if (overlaps(out, bare.start(), bare.end())) continue;
            boolean isEn = bare.group("enart") != null;
            String artStr = isEn ? bare.group("enart") : bare.group("art");
            String subStr = isEn ? bare.group("ensub") : bare.group("sub");
            Long parsed = parseNum(artStr);
            if (parsed == null || parsed < 1 || parsed > 9999) continue;
            if (!isEn && BARE_CONTRACT_BEFORE.matcher(answer.substring(Math.max(0, bare.start() - 60), bare.start())).find()) continue;
            if (isEn && BARE_CONTRACT_AFTER_EN.matcher(answer.substring(bare.end(), Math.min(answer.length(), bare.end() + 60))).find()) continue;
            if (parsed < STATUTE_SIZED && hasContractWord) continue;
            String num = normalizeNumberParts(artStr, subStr);
            if (num == null) continue;
            out.add(new CitedArticle(new ArticleKey(null, num), bare.group().strip(), bare.start(), bare.end()));
        }
        out.sort(Comparator.comparingInt(CitedArticle::start));
        return out;
    }

    /** 点了法名的，或没写法名但条号够大（≥100，合同、章程少有）的；没写法名的「第三条」多是合同条款。 */
    private static boolean namedOrStatuteSized(CitedArticle c) {
        if (c.key().law() != null) return true;
        Long n = parseNum(c.key().number().replaceAll("[^0-9].*$", ""));
        return n != null && n >= STATUTE_SIZED;
    }

    private static boolean isStatuteTitle(LawCitation c) {
        if (c.lawFullName() != null) return true;
        return statuteTitle(c.lawTitle());
    }

    private static boolean statuteTitle(String title) {
        return title != null && (title.matches(".*(?:(?<![办方])法|法典|条例|(?<!合同)解释)")
                || title.matches(".*(?:最高人民|最高院|最高法|中华人民共和国|国务院|全国|民间借贷|民事诉讼|九民).*"));
    }

    private static boolean overlaps(List<CitedArticle> existing, int start, int end) {
        return existing.stream().anyMatch(e -> start < e.end() && end > e.start());
    }

    private static ArticleKey parseGetLawArticleKey(String argsJson) {
        if (argsJson == null || argsJson.isBlank()) return null;
        try {
            var obj = cn.hutool.json.JSONUtil.parseObj(argsJson);
            String title = obj.getStr("title", "").replaceAll("[《》]", "").strip();
            String num = normalizeArticleNumber(obj.getStr("number", ""));
            if (title.isEmpty() || num == null) return null;
            return new ArticleKey(LegalSourceCheck.norm(title), num);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String normalizeArticleNumber(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String cleaned = raw.strip().replaceAll("^第|条$", "").replaceAll("\\s+", "");
        if (cleaned.isEmpty()) return null;
        String[] parts = cleaned.split("[之\\-]", 2);
        return normalizeNumberParts(parts[0], parts.length > 1 ? parts[1] : null);
    }

    private static String normalizeNumberParts(String art, String sub) {
        Long n = parseNum(art);
        if (n == null || n < 1 || n > 9999) return null;
        if (sub != null && !sub.isBlank()) {
            Long s = parseNum(sub);
            if (s != null && s > 0 && s < n) return n + "." + s;
        }
        return String.valueOf(n);
    }

    private static Long parseNum(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String half = raw.strip().replace('０', '0').replace('１', '1').replace('２', '2').replace('３', '3')
                .replace('４', '4').replace('５', '5').replace('６', '6').replace('７', '7').replace('８', '8').replace('９', '9');
        return ChineseNumerals.parse(half);
    }

    private static List<int[]> sentenceSpans(String s) {
        List<int[]> out = new ArrayList<>();
        Matcher m = SENTENCE_END.matcher(s);
        int from = 0;
        while (m.find()) {
            out.add(new int[]{from, m.end()});
            from = m.end();
        }
        if (from < s.length()) out.add(new int[]{from, s.length()});
        return out;
    }

    private static boolean hasGlobalUnverifiedDisclaimer(String answer, List<int[]> sentences) {
        for (int[] p : sentences) {
            String s = answer.substring(p[0], p[1]);
            if (UNVERIFIED_MARK.matcher(s).find() && ALL_PROVISIONS_SCOPE.matcher(s).find()) return true;
        }
        return false;
    }

    private static String formatNamedArticles(List<String> items, boolean zh) {
        int limit = Math.min(5, items.size());
        List<String> shown = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            String item = items.get(i);
            shown.add(item.length() > 80 ? item.substring(0, 80) + "…" : item);
        }
        String joined = String.join(zh ? "、" : "; ", shown);
        if (items.size() > 5) joined += zh ? "等" : " and others";
        return joined;
    }

    private static boolean hasHan(String text) {
        if (text == null || text.isBlank()) return !LangText.isEnglish();
        return text.codePoints().anyMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN);
    }
}
