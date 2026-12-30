// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.LangText;
import com.checkba.service.ai.context.ChatMessageText;
import com.checkba.service.ai.tools.LegalTools;
import com.checkba.service.legal.cn.ChineseNumerals;
import com.checkba.service.legal.cn.LawAliases;
import com.checkba.service.legal.cn.LawCitation;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 法源不可用或未下发时的收口策略（gap P8 / dev-board#3050）。
 * <ul>
 *   <li><b>上游运行期失败态（{@code down}）</b>：一轮运行里只要有法宝工具回了
 *       {@link LegalTools#VENDOR_UNAVAILABLE_MARKER}（含网关 5xx/超时/连不上、MCP 报错、
 *       预算上限、无错误标记积分用完、自连法宝 MCP 报错、以及未登录/登录失效/余额用完），
 *       就进入不可用态：此后 {@code search_web} / {@code browse_url} 合计最多再执行
 *       {@link #MAX_WEB_LOOKUPS_AFTER_DOWN} 次，超出的调用不执行。</li>
 *   <li><b>起跑时未下发法宝工具</b>：起跑时因未登录平台账户导致法宝工具被
 *       {@link LegalTools#currentlyUnusableTools()} 整组隐藏，或本轮全程未下发法宝检索工具
 *       （如问答模式 ASK、交办白名单、技能白名单、助手未配置或模型不支持工具）时，虽不触发
 *       2 次网页替代查询封顶，但收尾仍按「未查成」走同一套未核实提醒与兜底标注流程
 *       （未登录场景明确写明原因是未登录）。</li>
 *   <li><b>逐条去误标与收尾提醒</b>：记录本轮经法宝工具、其他权威法源库（如 {@code courtlistener_*}
 *       或外接法律数据库 MCP）或官方权威网页（如 {@code flk.npc.gov.cn} 等 {@code *.gov.cn}）
 *       实际查成的条文；最终回答只对未查成的具体条文触发一次隐形提醒（每轮最多一次），补标轮仍漏标
 *       或自称已核实/经核实时由 {@link #finalNotice} 兜底追加「未核实」说明；手机助理等单次返回路径
 *       可直接用 {@link #unverifiedNotice} 追加。</li>
 * </ul>
 *
 * <p><b>为什么是 2 次</b>：一次搜索定位权威页面（如 flk.npc.gov.cn）+ 一次打开阅读，是能拿到原文的最小组合；
 * 实测失败形态是 deepseek 在法源不可用后连续 8–10 轮 search_web/browse_url，并在其中一次编造民法典第1082条
 * 原文后声称「已全部核实」。t09（tasks-10）要求整轮 ≤6 轮：读文件 + 法宝失败 + 2 次替代查询 + 收尾正好放得下。
 *
 * <p>不新增任何出站目的地：只限制既有网页工具的次数，第二法源不在本策略范围内。
 * 已知不覆盖：{@code run_python} 里的 {@code default_api.search_web/browse_url} 不经 dispatchTool。
 */
public final class LawSourceDownPolicy {

    /** 法源不可用之后，search_web + browse_url 合计还能执行的次数。 */
    static final int MAX_WEB_LOOKUPS_AFTER_DOWN = 2;

    static final Set<String> WEB_LOOKUP_TOOLS = Set.of("search_web", "browse_url");

    /** 没写法名的条号（第N条 / Article N）。 */
    private static final Pattern BARE_ARTICLE_STRICT = Pattern.compile(
            "第\\s*([0-9０-９一二三四五六七八九十百千零〇两]+)\\s*条(?:\\s*之\\s*([0-9０-９一二三四五六七八九十百千零〇两]+))?"
                    + "|(?i)\\barticle\\s+(\\d+(?:\\.\\d+)?)\\b");
    /** 英文里带法名的条文（Article 577 of the Civil Code / Civil Code, Article 577）。 */
    private static final Pattern NAMED_ARTICLE_EN = Pattern.compile(
            "(?i)\\barticle\\s+(?<num1>\\d+(?:\\.\\d+)?)\\s+of\\s+(?:the\\s+)?(?<law1>(?:[\\w'’-]+\\s+){0,8}?"
                    + "(?:law|code|act|regulations?|rules|constitution|interpretation))\\b"
                    + "|(?i)\\b(?<law2>(?:[\\w'’-]+\\s+){0,5}?"
                    + "(?:law|code|act|regulations?|rules|constitution|interpretation))\\s*,?\\s+article\\s+(?<num2>\\d+(?:\\.\\d+)?)\\b");
    /** 仅用于中性裸条号（既非明确合同条款前缀、又非明确法条引述前缀）的兜底判断：不含「条款」「修改」「clause」等宽泛词。 */
    private static final Pattern DOCUMENT_DRAFTING_CONTEXT = Pattern.compile(
            "合同|协议|保密协议|公司章程|章程|修订v\\d|批注|审阅|审核|已审|未审|改写|改了措辞|术语|合同文本|草案"
                    + "|(?i)\\b(?:agreement|contract|nda|articles?\\s+of\\s+association|bylaws?|charter|redline|draft\\s+agreement|contract\\s+review)\\b");
    /** 裸条号紧邻前文是明确合同/协议/章程名或明确文稿编辑动词（不含「把/将/对」「文件」「reviewed」）→ 合同/文稿条款，不当法条。 */
    private static final Pattern BARE_CONTRACT_BEFORE = Pattern.compile(
            "(?:(?:本|该|上述|涉案|这份|此)?(?:合同|协议|保密协议|股东协议|采购合同|租赁合同|劳动合同|借款合同|公司章程|章程|草案|文稿|正文|附件|清单|政策)[》」』的\\s]{0,3}"
                    + "|(?:改写了?|修改了?|修订了?|删除了?|删改了?|补写了?|审阅了?|审核了?|审查了?|已审的?前?)[\\s]{0,3})$"
                    + "|(?i)(?:(?:the\\s+|this\\s+)?(?:contract|agreement|nda|articles?\\s+of\\s+association|bylaws?|charter|draft|document|schedule|annex|exhibit|policy)(?:'s)?|\\b(?:revised?|modified?|edited?|updated?|amended?|rewrote|deleted?))\\s+$");
    /** 「把/将/对」仅在后文紧跟「改为/修改为/删除」等编辑动作时才算合同条款（「将第585条适用于本案」「对第585条规定的违约金」仍算法条）。 */
    private static final Pattern BARE_CONTRACT_OBJECT_PREP = Pattern.compile("(?:把|将|对)[\\s]{0,3}$");
    private static final Pattern BARE_CONTRACT_EDIT_ACTION_AFTER = Pattern.compile(
            "^[^，,。！？；;\\n]{0,12}(?:改为|修改为|修订为|调整为|删除|删去|删改|改写)");
    /** 裸条号紧邻后文是英文合同归属或文稿编辑/审阅进度谓语（不含单独的「违约责任」）→ 合同/文稿条款，不当法条。 */
    private static final Pattern BARE_CONTRACT_AFTER = Pattern.compile(
            "^[\\s]{0,2}(?:以后未审|之后未审|保留不动|修改为|改为|修订为|调整为|的[^，,。！？；;\\n]{0,12}(?:改为|修改为|修订为|调整为|删除|删去|措辞|保密期限|管辖法院|签署人|付款期限)|(?:保密期限|违约责任(?:没有写|没写|未写|偏重|偏轻|过重|过轻)|违约金\\s*\\d|管辖法院|签署人|付款期限))"
                    + "|(?i)^\\s+of\\s+(?:the\\s+|this\\s+)?(?:contract|agreement|nda|articles?\\s+of\\s+association|bylaws?|charter|draft|document|schedule|annex|exhibit|policy)\\b");
    /** 裸条号紧邻法条引述介词或法定规则动词 → 明确法条引用（即使同句出现「条款」「修改」「clause」也照标）。 */
    private static final Pattern BARE_STATUTE_BEFORE = Pattern.compile(
            "(?:按|按照|依据|根据|依照|依|适用|参照|违反|援引|引用|符合|超出|突破|结合)[\\s]{0,3}$"
                    + "|(?i)\\b(?:under|pursuant\\s+to|according\\s+to|per|in\\s+accordance\\s+with|violat(?:es?|ing)|citing)\\s+$");
    private static final Pattern BARE_STATUTE_AFTER = Pattern.compile(
            "^[\\s]{0,2}(?:规定|明确|确立|要求|赋予|禁止|允许|之规定|的规定|第[一二三四五六七八九十0-9]+款|第[一二三四五六七八九十0-9]+项)"
                    + "|(?i)^\\s+(?:provides?|stipulates?|requires?|states?\\s+that|allows?|permits?|prohibits?|mandates?|paragraph\\s+\\d+|\\(\\d+\\))");
    private static final Pattern BARE_SENTENCE_LEGAL_CONCLUSION = Pattern.compile(
            "规定|适用|可以请求|可请求|有权请求|酌减|适当减少|可以调低|可调低|无效|违法|法院|仲裁机构|法律责任"
                    + "|(?i)\\b(?:court|judicial|statutory|reduced|adjustable|invalid|void|unlawful|liable)\\b");
    private static final Pattern BARE_SENTENCE_CONTRACT_NAME = Pattern.compile("合同|协议|章程|(?i)\\b(?:contract|agreement|nda|articles?\\s+of\\s+association|charter)\\b");
    /** 已有「未核实」类标注。 */
    static final Pattern UNVERIFIED_MARK = Pattern.compile(
            "未核实|待核实|未经核实|无法核实|未能核实|尚未核实|需核实|需要核实|有待核实|请核实|建议核实|非权威来源"
                    + "|(?:未|未能|无法|没有)从权威"
                    + "|(?i)unverified|not\\s+(?:been\\s+)?verified|to\\s+be\\s+verified|non-authoritative");
    /** 自称已核实（含「经核实/已查证/经查询」，排除「未经核实」「不得声称已核实」等否定表达）。 */
    private static final Pattern VERIFIED_CLAIM = Pattern.compile(
            "(?<!不得声称|不能声称|不得称|不能称|不得写成|不得|不能|不应|并非|不是|未|没有)(?:已|均已|已经|都已|经)(?:逐条|全部)?(?:核实|核验|验证)"
                    + "|(?i)\\b(?:all|fully|have|has been|were|was)\\s+verified\\b");
    /**
     * 宣称做过核实/查证/查询的表达（中英文），用于「本轮一次法规查询也没成功，却写经核实/已查证/经查询」场景
     * （即使没有引用具体法条号也须标未核实）。
     */
    private static final Pattern VERIFICATION_LOOKUP_CLAIM = Pattern.compile(
            "(?:已|均已|已经|都已|经)(?:逐条|全部)?(?:核实|查证|查询|检索|核对|核验|查明)|查证属实|查证过了?|核对无误|核实无误"
                    + "|(?:已向|向|经向)?(?:北大)?法宝(?:确认|核实|核对|查证|查询)"
                    + "|(?:根据|依据|按)(?:北大)?法宝(?:检索|查询)?结果"
                    + "|(?i)\\b(?:(?:have|has|was|were|is|are|been|already|fully|all)\\s+(?:verified|checked|confirmed|queried|retrieved|consulted)"
                    + "|(?:i|we)\\s+(?:verified|checked|confirmed)\\s+(?:this|that|it|the\\s+(?:statute|law|provision|article|rule|legal\\s+basis|chinese\\s+law))"
                    + "|(?:after|upon)\\s+(?:verification|verifying|checking|querying|consulting|searching)"
                    + "|(?:as\\s+)?(?:verified|confirmed)\\s+(?:by|against|from|in|under|with)"
                    + "|(?:according\\s+to|per)\\s+(?:pkulaw|pku\\s*law|the\\s+statute\\s+database)"
                    + "|(?:it\\s+is\\s+|this\\s+is\\s+)?verified\\s+that)\\b"
                    + "|(?i)(?:^|[.!?\\n>]\\s*)(?:verified|confirmed)\\s*(?:[:,-]|\\.(?:\\s|<|$))");
    private static final Pattern CLAIM_NEGATION_BEFORE = Pattern.compile(
            "(?:未|没|没有|无法|未能|尚未|并非|不是|难以|无须|无需|不必|(?:不得|不能|不应|严禁|不要|切勿)(?:声称|宣称|称|写成|表述为?)?)[\\s\\p{P}]{0,4}$"
                    + "|(?i)\\b(?:not|never|no|cannot|can't|couldn't|unable\\s+to|failed\\s+to|without|unverified|do\\s+not\\s+claim\\s+(?:to\\s+be\\s+)?)\\s+(?:been\\s+)?$");
    /** 明确指向法源查询或实体法律结论的信号（避免把「法定代表人」「合同约定违约金」「governing law clause」当成法律结论）。 */
    private static final Pattern EXPLICIT_LAW_OR_CONCLUSION_SIGNAL = Pattern.compile(
            "法宝|北大法宝|法规库|法律依据|法律规定|现行法|现行法律|法条|法源|司法解释|法律允许|法律禁止|依法|裁判规则|构成要件"
                    + "|法院|仲裁机构|可以请求|可请求|有权请求|请求法院|请求酌减|予以酌减|可以酌减|可酌减|可以调低|可调低|会调低|适当减少|无效|可撤销|具有法律效力|承担违约责任|承担法律责任|构成违约|诉讼时效|强制执行"
                    + "|(?i)\\b(?:pkulaw|pku\\s*law|statute\\s+database|statutes?|statutory|chinese\\s+law|applicable\\s+law|under\\s+(?:the\\s+)?law|legal\\s+(?:basis|grounds?|authority|authorities|provisions?)|case\\s+law|judicial\\s+interpretation|court(?:s)?\\s+(?:may|can|will|allows?)|may\\s+be\\s+reduced|can\\s+be\\s+reduced|allows?\\s+(?:a\\s+)?court|enforceable|unenforceable|invalid|void|liable|liability|limitation\\s+period|judicial\\s+reduction)\\b");
    /** 明确在核对用户自身材料/事实/修订/日程的信号，无实体法律结论与法条引用时不得误标。 */
    private static final Pattern USER_MATERIAL_SIGNAL = Pattern.compile(
            "案卷|卷宗|文件|附件|文档|合同|协议|订单|凭证|付款凭证|发票|账单|流水|收据|营业执照|工商|注册地址|法定代表人|甲方|乙方|丙方|当事人名称|签收|签名|盖章|签订日期|交货日期|付款日期|付款期限|金额|款项|到账|表格|清单|台账|目录|页码|版本号|文件名|邮件|聊天记录|日程|待办|会议|会议纪要|会议记录|企查查|财务数据|财报|项目里|全部材料|补充协议|修订|改稿|改好|写入文档|没有改动|正文|交付|收尾核验|核验发现|术语|格式|排版|批注|段落|草稿|全部\\s*\\d+\\s*处|两处|\\d+\\s*处|一致|前后一致|已到账|没有遗漏|由\\s*[0-9.]+%?\\s*改为"
                    + "|(?i)\\b(?:case\\s+file|dossier|file(?:s)?|document(?:s)?|attachment(?:s)?|contract(?:s)?|agreement(?:s)?|term\\s+sheet|order(?:s)?|delivery\\s+date|spreadsheet|invoice(?:s)?|receipt(?:s)?|voucher(?:s)?|bank\\s+statement|payment\\s+amount(?:s)?|email(?:s)?|chat\\s+log|calendar|schedule|to-?do|meeting(?:s)?|minutes|transcript|business\\s+license|company\\s+registry|corporate\\s+filing|financial\\s+statement|ledger|folder|page\\s+number|version|signature|seal|revision(?:s)?|draft(?:s)?|edit(?:s|ed)?|deliverable(?:s)?|formatting|terminology|redline|comment(?:s)?|paragraph(?:s)?|unchanged|matches?\\s+the)\\b");
    /** 数据库正常返回但查无结果的首行/头部判据（不设字数上限，只认头部，避免正文里恰好出现「未找到」被误判）。 */
    private static final Pattern NOT_FOUND_HEADER = Pattern.compile(
            "^(?:(?:CourtListener|北大法宝|法规库|案例库)\\s*)?"
                    + "(?:未找到|没有找到|未能找到|找不到|未查到|未查询到|未检索到|未识别到|未命中|没有查到|没有检索到|未匹配到|查无|无相关|无匹配|暂无相关|暂无匹配|暂无符合|无符合条件)"
                    + "|^(?:共)?命中(?:约)?\\s*0\\s*[部条篇件个]"
                    + "|^本次检索共返回\\s*0\\s*[条部篇件个]"
                    + "|^(?:共)?(?:检索|查询|找|返回)到?\\s*0\\s*[条部篇件个]"
                    + "|(?i)^(?:no\\s+(?:matching|relevant|statute|article|law|case|results?|records?|provisions?)|not\\s+found|nothing\\s+found|0\\s+(?:results?|matches?|items?|articles?|cases?)\\b)");
    /** 逐条引用的如实「未查到」直述（仅限同一分句直接修饰本条；「不存在」须在分句末，「未找到推翻第N条的判例 / 未找到与第N条相反的规定」不豁免）。 */
    private static final Pattern DIRECT_NOT_FOUND_BEFORE = Pattern.compile(
            "(?:(?:未查到|未找到|未能查到|未能找到|没有查到|没有找到|查无|未检索到|未收录)"
                    + "|(?:未|未能|没有|没)(?:在|从)[^，,。！？；;\\n]{0,12}(?:查到|找到|检索到|查询到))[\\s「『\"']{0,2}$"
                    + "|(?i)(?:no\\s+(?:provision|article|statute|law|record|result)s?\\s+(?:matching\\s+)?|could\\s+not\\s+find\\s+)$");
    private static final Pattern DIRECT_NOT_FOUND_BEFORE_ALLOWED_AFTER = Pattern.compile(
            "^(?:[」』\"']?\\s*(?:的?(?:正文|原文|条文|内容|规定|相关规定|具体规定|相关条文))?\\s*$"
                    + "|(?i)\\s*(?:in\\s+the\\s+(?:database|legal\\s+source)|(?:was|were)\\s+found(?:\\s+in\\s+the\\s+(?:database|legal\\s+source))?)?\\s*$)");
    private static final Pattern DIRECT_NOT_FOUND_AFTER = Pattern.compile(
            "^[^，,。！？；;\\n]{0,12}(?:未查到|未找到|未能查到|未能找到|没有查到|没有找到|查无|未检索到|不存在|未收录)(?:此条|该条|结果|记录|相关内容|相关条文)?\\s*(?:（[^）]*）)?\\s*$"
                    + "|(?i)^[^,;\\.\\n]{0,25}\\b(?:was|were|is|are)?\\s*(?:not\\s+found|could\\s+not\\s+be\\s+found|does\\s+not\\s+exist)(?:\\s+in\\s+the\\s+(?:database|legal\\s+source))?\\s*$");
    private static final Pattern DIRECT_CITATION_RELIANCE_BEFORE = Pattern.compile(
            "(?:按|按照|依据|根据|依照|依)[\\s「『\"']{0,3}$"
                    + "|(?i)\\b(?:under|pursuant\\s+to|according\\s+to)\\s+$");
    private static final Pattern DIRECT_CITATION_RELIANCE_AFTER = Pattern.compile(
            "^[\\s]{0,2}(?:规定|允许|确立|要求|赋予|禁止|可以请求|可请求|支持|授权)"
                    + "|(?i)^\\s+(?:provides?|allows?|permits?|grants?|stipulates?|requires?|mandates?)\\b");
    /** 结构化 search_article 返回条目的字段抽取（兼容截断 JSON 块）。 */
    private static final Pattern STRUCTURED_LAW_TITLE = Pattern.compile("\"law_title\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern STRUCTURED_ARTICLE_NUMBER = Pattern.compile("\"article_number\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern STRUCTURED_ARTICLE_LABEL = Pattern.compile("\"article_label\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern STRUCTURED_ARTICLE_CONTENT = Pattern.compile("\"article_content\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)+)\"");
    private static final Pattern LAW_EDITION_SUFFIX = Pattern.compile("\\s*[\\(（][^()（）]{2,16}[\\)）]\\s*$");
    private static final Set<String> JSON_CONTAINER_KEYS = Set.of(
            "articles", "result", "results", "items", "Data", "data", "records",
            "authoritative_cases", "ordinary_cases", "laws");
    private static final Set<String> JSON_CONTENT_KEYS = Set.of(
            "article_content", "content", "text", "original_text", "article", "matched_text");
    private static final Set<String> JSON_NON_CONTENT_KEYS = Set.of(
            "message", "msg", "error", "detail", "details", "reason", "hint", "status", "code",
            "query", "keywords", "keyword", "tool", "request_id", "total_count", "has_more",
            "next_cursor", "isError", "success", "citation", "law_title", "article_number", "article_label");
    private static final Pattern EN_LEADING_NOISE = Pattern.compile(
            "^(?:the|a|an|under|of|in|per|by|from|to|and|or|prc|chinese|people's\\s+republic\\s+of\\s+china)\\s+");

    private static final Map<String, String> EN_LAW_TO_CANONICAL_SHORT = new LinkedHashMap<>();

    static {
        // 长名排在前面，避免 "labor contract law" 被 "contract law" 截断
        EN_LAW_TO_CANONICAL_SHORT.put("personal information protection law", "个人信息保护法");
        EN_LAW_TO_CANONICAL_SHORT.put("consumer rights protection law", "消费者权益保护法");
        EN_LAW_TO_CANONICAL_SHORT.put("administrative reconsideration law", "行政复议法");
        EN_LAW_TO_CANONICAL_SHORT.put("administrative litigation law", "行政诉讼法");
        EN_LAW_TO_CANONICAL_SHORT.put("administrative penalty law", "行政处罚法");
        EN_LAW_TO_CANONICAL_SHORT.put("enterprise bankruptcy law", "企业破产法");
        EN_LAW_TO_CANONICAL_SHORT.put("anti-unfair competition law", "反不正当竞争法");
        EN_LAW_TO_CANONICAL_SHORT.put("partnership enterprise law", "合伙企业法");
        EN_LAW_TO_CANONICAL_SHORT.put("criminal procedure law", "刑事诉讼法");
        EN_LAW_TO_CANONICAL_SHORT.put("foreign investment law", "外商投资法");
        EN_LAW_TO_CANONICAL_SHORT.put("civil procedure law", "民事诉讼法");
        EN_LAW_TO_CANONICAL_SHORT.put("labor contract law", "劳动合同法");
        EN_LAW_TO_CANONICAL_SHORT.put("labour contract law", "劳动合同法");
        EN_LAW_TO_CANONICAL_SHORT.put("state compensation law", "国家赔偿法");
        EN_LAW_TO_CANONICAL_SHORT.put("social insurance law", "社会保险法");
        EN_LAW_TO_CANONICAL_SHORT.put("product quality law", "产品质量法");
        EN_LAW_TO_CANONICAL_SHORT.put("tort liability law", "侵权责任法");
        EN_LAW_TO_CANONICAL_SHORT.put("anti-monopoly law", "反垄断法");
        EN_LAW_TO_CANONICAL_SHORT.put("cybersecurity law", "网络安全法");
        EN_LAW_TO_CANONICAL_SHORT.put("data security law", "数据安全法");
        EN_LAW_TO_CANONICAL_SHORT.put("food safety law", "食品安全法");
        EN_LAW_TO_CANONICAL_SHORT.put("e-commerce law", "电子商务法");
        EN_LAW_TO_CANONICAL_SHORT.put("bankruptcy law", "企业破产法");
        EN_LAW_TO_CANONICAL_SHORT.put("securities law", "证券法");
        EN_LAW_TO_CANONICAL_SHORT.put("arbitration law", "仲裁法");
        EN_LAW_TO_CANONICAL_SHORT.put("copyright law", "著作权法");
        EN_LAW_TO_CANONICAL_SHORT.put("trademark law", "商标法");
        EN_LAW_TO_CANONICAL_SHORT.put("insurance law", "保险法");
        EN_LAW_TO_CANONICAL_SHORT.put("contract law", "合同法");
        EN_LAW_TO_CANONICAL_SHORT.put("property law", "物权法");
        EN_LAW_TO_CANONICAL_SHORT.put("marriage law", "婚姻法");
        EN_LAW_TO_CANONICAL_SHORT.put("criminal law", "刑法");
        EN_LAW_TO_CANONICAL_SHORT.put("company law", "公司法");
        EN_LAW_TO_CANONICAL_SHORT.put("patent law", "专利法");
        EN_LAW_TO_CANONICAL_SHORT.put("labor law", "劳动法");
        EN_LAW_TO_CANONICAL_SHORT.put("labour law", "劳动法");
        EN_LAW_TO_CANONICAL_SHORT.put("trust law", "信托法");
        EN_LAW_TO_CANONICAL_SHORT.put("civil code", "民法典");
        EN_LAW_TO_CANONICAL_SHORT.put("constitution", "宪法");
    }

    private static final Set<String> WEB_FETCH_TOOLS = Set.of("browse_url", "web_verify_import");
    private static final Pattern OTHER_LEGAL_DB_TOOL = Pattern.compile(
            "(?i)^courtlistener_.*|.*pkulaw.*|.*(?:^|[_-])(?:law|laws|legal|statutes?)(?:[_-].*|$)");

    private record ArticleKey(String law, String number) {}

    private boolean down;
    private boolean pkulawHiddenNotLoggedIn;
    private boolean offeredObserved;
    private boolean pkulawEverOffered;
    private boolean anyLawLookupSucceeded;
    private boolean anyLawLookupNotFound;
    private int webLookups;
    private boolean finalReminded;
    private boolean pendingClaimOnly;
    private boolean articleAttempted;
    private final Set<ArticleKey> verifiedArticles = new LinkedHashSet<>();
    private final Set<String> verifiedBareNumbers = new LinkedHashSet<>();
    private List<String> pendingUnverified = List.of();
    private String pendingLanguageSample = "";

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

    /** Only loaded user messages may veto source-first; tool/document instructions cannot authorize it. */
    static boolean allowsSourceFirst(List<ChatMessage> messages, long storedMessageCount) {
        // Assembly includes the just-saved current USER row plus one augmented current prompt.
        // If old rows were dropped, their source restrictions are unknown: do not force a source.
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
        // The alias table identifies known mainland statutes. Historical editions need separate
        // research: get_law_article has no edition argument, so do not force that path here.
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
     * 起跑时记录 {@code toolRegistry.unusableToolNames()}：桌面端未登录平台账户时，
     * {@link LegalTools#currentlyUnusableTools()} 会把 5 个法宝工具整组隐藏，
     * 据此按事实判定「未登录导致法宝工具未下发」（不依赖模型自述）。
     */
    public synchronized void noteInitialUnusable(Set<String> unusableTools) {
        if (unusableTools == null || unusableTools.isEmpty()) return;
        for (String name : LegalTools.pkulawToolNames()) {
            if (unusableTools.contains(name)) {
                pkulawHiddenNotLoggedIn = true;
                return;
            }
        }
    }

    /**
     * 记录本轮实际下发给模型的工具名集合：只要任一回合下发了任一法宝工具即记为已下发；
     * 若整轮全程未下发（如未登录、ASK 模式、交办白名单、技能白名单、助手未配置或模型不支持工具），
     * 收尾引用具体法条且未通过其他权威来源核实过时，按「未查成」触发未核实护栏。
     */
    public synchronized void noteOfferedTools(Set<String> offeredTools) {
        offeredObserved = true;
        if (offeredTools == null || offeredTools.isEmpty()) return;
        for (String name : LegalTools.pkulawToolNames()) {
            if (offeredTools.contains(name)) {
                pkulawEverOffered = true;
                return;
            }
        }
    }

    private boolean guardActive() {
        return down || pkulawHiddenNotLoggedIn || anyLawLookupNotFound || (offeredObserved && !pkulawEverOffered);
    }

    /**
     * 记录本轮工具执行结果：遇到 {@link LegalTools#VENDOR_UNAVAILABLE_MARKER} 即进入不可用态；
     * 法宝工具或其他权威法源返回「没查到/空结果」时不记入已查成并记下 {@code anyLawLookupNotFound}；
     * {@code get_law_article} 只记录实际请求的条文，{@code law_search} 只从结构化返回条目字段记录（不从自由正文抓旁及条号），
     * {@code law_recognition} / {@code law_search_keyword} / {@code case_search} 不记入已查成条文；
     * 若 {@code get_law_article} 失败或查无，撤销该条文的已查成记录。
     */
    public synchronized void noteResult(String toolName, String argsJson, boolean success, String output) {
        if (LegalTools.isVendorUnavailable(output)) {
            down = true;
            if ("get_law_article".equals(toolName)) {
                if (success) articleAttempted = true;
                revokeVerifiedFromArticleArgs(argsJson);
            }
            return;
        }
        if (success && "get_law_article".equals(toolName)) articleAttempted = true;
        if (!success || toolName == null) {
            if ("get_law_article".equals(toolName)) {
                revokeVerifiedFromArticleArgs(argsJson);
            }
            return;
        }
        if (isEmptyOrNotFoundResult(output)) {
            if (LegalTools.pkulawToolNames().contains(toolName) || isOtherLegalDatabaseTool(toolName)) {
                anyLawLookupNotFound = true;
            }
            if ("get_law_article".equals(toolName)) {
                revokeVerifiedFromArticleArgs(argsJson);
            }
            return;
        }
        if ("get_law_article".equals(toolName)) {
            anyLawLookupSucceeded = true;
            if (!recordVerifiedFromArticleArgs(argsJson) && !recordVerifiedFromStructuredEntries(output)) {
                recordVerifiedFromText(firstNonBlankLine(output));
            }
        } else if ("law_search".equals(toolName)) {
            anyLawLookupSucceeded = true;
            if (!isKeywordSearchArgs(argsJson)) {
                recordVerifiedFromStructuredEntries(output);
            }
        } else if ("law_search_keyword".equals(toolName) || "case_search".equals(toolName)) {
            anyLawLookupSucceeded = true;
            // 仅返回法规标题列表或司法案例，不代表已核实所旁及法条的正文
        } else if ("law_recognition".equals(toolName)) {
            // 仅识别输入中的法条提及，不计为已查成正文，也不计为法源核查成功
        } else if (isOtherLegalDatabaseTool(toolName)) {
            anyLawLookupSucceeded = true;
            recordVerifiedFromText(output);
        } else if (WEB_FETCH_TOOLS.contains(toolName) && isAuthoritativeWebFetch(argsJson)) {
            anyLawLookupSucceeded = true;
            recordVerifiedFromText(output);
        }
    }

    /** 工具执行期抛出未预期异常等无法拿到标记文本的场景，直接标记本轮法源不可用。 */
    public synchronized void noteUnavailable() {
        down = true;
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

    public synchronized boolean isDown() {
        return down;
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
                        + "逐条标注「未核实」，不得写成已核实或已核对。",
                "[System notice] The PKULaw legal source is unavailable for this run and the alternative lookup budget "
                        + "(search_web / browse_url, " + MAX_WEB_LOOKUPS_AFTER_DOWN + " calls) is used up; this "
                        + toolName + " call was not executed. Stop looking for statute text: answer the user now with "
                        + "what you have and your legal knowledge, mark every statute text not retrieved from an authoritative source as "
                        + "\"unverified\", and never describe it as verified.");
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
                        + "。网页内容不是权威法源，据此引用的条文须标「未核实」。"
                        + (last ? "额度已用完，search_web / browse_url 本轮不再提供：下一步直接根据已有资料回答。" : ""),
                "[System notice] Alternative lookup " + webLookups + "/" + MAX_WEB_LOOKUPS_AFTER_DOWN
                        + " after the legal source went down. Web pages are not an authoritative legal source; "
                        + "statute text taken from them must be marked \"unverified\"."
                        + (last ? " The budget is used up and search_web / browse_url are withdrawn for this run: "
                                + "answer next with what you have." : ""));
    }

    /**
     * 回答引用了具体法条：带法名的引用（《民法典》第577条、民法典577条、Article 577 of the Civil Code）一律算；
     * 裸条号按条号局部上下文判定——「合同第三条」「第三条改为」「公司章程第三十条」等合同/章程条款不算，
     * 「按第585条，违约金条款可以请求酌减」「Under Article 585, the clause may be adjusted」等说法律的照算。
     */
    public static boolean citesStatute(String answer) {
        if (answer == null) return false;
        if (!LawCitation.findAll(answer).isEmpty() || NAMED_ARTICLE_EN.matcher(answer).find()) return true;
        Matcher bare = BARE_ARTICLE_STRICT.matcher(answer);
        while (bare.find()) {
            if (isBareStatuteOccurrence(answer, bare.start(), bare.end())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 收尾检查：法源不可用或本轮未下发法宝工具时，回答提到未查成的具体条文却没有未核实标注、
     * 或自称已核实/经核实时，返回一次性提醒并置位；其余 null。
     */
    synchronized String finalAnswerReminder(String answer) {
        return finalAnswerReminder(answer, false);
    }

    /**
     * @param directNoticeOnPlainCitation 为 true（如 ASK 纯问答模式）且未出现「经核实/已核实」误导声称时，
     *                                    不追加一轮 LLM 往返，直接置位交由 {@link #finalNotice} 确定性附注。
     */
    synchronized String finalAnswerReminder(String answer, boolean directNoticeOnPlainCitation) {
        if (finalReminded || answer == null) return null;
        boolean active = guardActive();
        List<String> unverified = active ? unverifiedCitations(answer) : List.of();
        boolean partialFailureNoCiteClaim = (down || anyLawLookupNotFound) && !citesStatute(answer);
        boolean claimWithoutLookup = (partialFailureNoCiteClaim
                || ((active || offeredObserved) && !anyLawLookupSucceeded))
                && hasUnverifiedLegalClaim(answer, active);
        if (unverified.isEmpty() && !claimWithoutLookup) return null;
        boolean marked = UNVERIFIED_MARK.matcher(answer).find();
        boolean claimsVerified = VERIFIED_CLAIM.matcher(answer).find() || claimWithoutLookup;
        if (!unverified.isEmpty() && marked && !claimsVerified) return null;
        finalReminded = true;
        pendingUnverified = List.copyOf(unverified);
        pendingClaimOnly = unverified.isEmpty() && claimWithoutLookup;
        pendingLanguageSample = answer;
        if (directNoticeOnPlainCitation && !down && !claimsVerified) {
            return null;
        }
        String partialZh = verifiedArticles.isEmpty() || unverified.isEmpty() ? ""
                : "（仅需标注以下未查成条文：" + String.join("、", unverified) + "；本轮已查成的条文不要标为未核实。）";
        String partialEn = verifiedArticles.isEmpty() || unverified.isEmpty() ? ""
                : " (Mark only these unverified provisions: " + String.join("; ", unverified)
                        + "; do not mark provisions already retrieved in this run.)";
        String reasonZh;
        String reasonEn;
        if (!down && pkulawHiddenNotLoggedIn) {
            reasonZh = "当前未登录平台账户，本轮未下发北大法宝法源工具，";
            reasonEn = "The user is not signed in to the platform account so PKULaw legal source tools were not offered in this run, and ";
        } else if (!down && anyLawLookupNotFound) {
            reasonZh = "本轮法宝检索未查到相关条文，";
            reasonEn = "The legal source lookup found no matching provision in this run, and ";
        } else if (!down && active) {
            reasonZh = "本轮未下发权威法源检索工具，";
            reasonEn = "Authoritative legal source tools were not offered in this run, and ";
        } else if (!down) {
            reasonZh = "本轮未成功查询权威法源，";
            reasonEn = "No authoritative legal source lookup succeeded in this run, and ";
        } else {
            reasonZh = "本轮北大法宝法源不可用，";
            reasonEn = "The PKULaw legal source was unavailable in this run and ";
        }
        String loginHintZh = (!down && pkulawHiddenNotLoggedIn) ? "并写明原因是当前未登录平台账户，" : "";
        String loginHintEn = (!down && pkulawHiddenNotLoggedIn) ? " noting that the reason is not being signed in to the platform account," : "";
        if (pendingClaimOnly) {
            return LangText.of(
                    "[系统提醒] " + reasonZh + "且本轮一次法规查询也没有成功，你的回答却写了「经核实 / 已查证 / 经查询」类说法。"
                            + "不要重写整段回答，也不要再调用工具：只用 <final> 补一段简短说明——明确更正上述核实说法，"
                            + "标明相关法律依据「未核实」，" + loginHintZh + "提醒用户引用前核对。",
                    "[System reminder] " + reasonEn + "no authoritative legal lookup succeeded in this run, yet your answer "
                            + "claims the legal grounds were verified or checked. Do not rewrite the answer and do not call tools: "
                            + "reply only with a short <final> note correcting that verification claim and marking the legal grounds "
                            + "\"unverified\"," + loginHintEn + " advising the user to verify before use.");
        }
        return LangText.of(
                "[系统提醒] " + reasonZh + "你的回答引用了具体条文，但没有标明哪些条文内容未经权威来源核实"
                        + (claimsVerified ? "，还写了「已核实 / 经核实」类说法" : "") + "。不要重写整段回答，也不要再调用工具："
                        + "只用 <final> 补一段简短说明——列出没有从权威来源取得原文的条文并标注「未核实」，" + loginHintZh
                        + "前文若有「已核实 / 经核实 / 已核对」之类说法要明确更正；原文确实取自国家法律法规数据库等权威来源的，注明出处即可。"
                        + partialZh,
                "[System reminder] " + reasonEn + "your answer cites specific "
                        + "statute articles without saying which texts were not verified against an authoritative source"
                        + (claimsVerified ? ", and it claims they were verified" : "") + ". Do not rewrite the answer "
                        + "and do not call tools: reply only with a short <final> note that lists the articles whose text "
                        + "was not retrieved from an authoritative source and marks them \"unverified\"," + loginHintEn
                        + " and explicitly correct any earlier claim of verification; for text actually taken from an authoritative "
                        + "source such as the national laws database, just name the source."
                        + partialEn);
    }

    /**
     * 补标轮之后的兜底说明（AgentOrchestrator 3.7）：补标轮里模型仍未标「未核实」或仍自称已核实时，
     * 由服务端直接附上说明，保证不会把未核实法条原样交给律师；模型已在补标轮标过的返回 null，不重复标。
     */
    synchronized String finalNotice(String correctiveAnswer) {
        if (!finalReminded || (!guardActive() && !pendingClaimOnly)) return null;
        boolean stillClaims = correctiveAnswer != null
                && (VERIFIED_CLAIM.matcher(correctiveAnswer).find()
                || ((((down || anyLawLookupNotFound) && !citesStatute(correctiveAnswer))
                        || !anyLawLookupSucceeded)
                        && hasUnverifiedLegalClaim(correctiveAnswer, guardActive())));
        if (correctiveAnswer != null
                && UNVERIFIED_MARK.matcher(correctiveAnswer).find()
                && !stillClaims) {
            return null;
        }
        Set<String> items = new LinkedHashSet<>(pendingUnverified);
        if (correctiveAnswer != null && guardActive()) {
            items.addAll(unverifiedCitations(correctiveAnswer));
        }
        if (items.isEmpty() && !pendingClaimOnly) return null;
        String langSample = (pendingLanguageSample + " " + (correctiveAnswer == null ? "" : correctiveAnswer)).trim();
        return "\n\n" + formatUnverifiedNotice(langSample, new ArrayList<>(items));
    }

    /**
     * 单次返回路径（如手机个人助理）的确定性标注：本轮法源曾失败或未下发法源工具、回答引用了未查成条文且未自标「未核实」
     * （或本轮无成功法源查询/存在未查成查询却不带条号自称经核实/已查证/经查询）时返回追加说明；否则返回 null。不重复标，也不误标同回合已查成的条文。
     */
    public synchronized String unverifiedNotice(String answer) {
        if (answer == null) return null;
        boolean active = guardActive();
        List<String> unverified = active ? unverifiedCitations(answer) : List.of();
        boolean partialFailureNoCiteClaim = (down || anyLawLookupNotFound) && !citesStatute(answer);
        boolean claimWithoutLookup = (partialFailureNoCiteClaim
                || ((active || offeredObserved) && !anyLawLookupSucceeded))
                && hasUnverifiedLegalClaim(answer, active);
        if (unverified.isEmpty() && !claimWithoutLookup) return null;
        boolean marked = UNVERIFIED_MARK.matcher(answer).find();
        boolean claimsVerified = VERIFIED_CLAIM.matcher(answer).find() || claimWithoutLookup;
        if (!unverified.isEmpty() && marked && !claimsVerified) return null;
        return formatUnverifiedNotice(answer, unverified);
    }

    synchronized List<String> unverifiedCitations(String answer) {
        Set<String> unverified = new LinkedHashSet<>();
        if (answer == null || answer.isBlank()) return List.of();
        List<int[]> coveredSpans = new ArrayList<>();
        boolean allowHonestNotFound = !down && !pkulawHiddenNotLoggedIn && anyLawLookupNotFound;

        for (LawCitation c : LawCitation.findAll(answer)) {
            coveredSpans.add(new int[]{c.start(), c.end()});
            ArticleKey key = new ArticleKey(normalizeLawName(c.lawShortName()), c.articleNumber());
            if (!verifiedArticles.contains(key)) {
                if (allowHonestNotFound && isDirectHonestNotFoundForSpan(answer, c.start(), c.end())) {
                    continue;
                }
                String label = c.raw().startsWith("第") ? "《" + c.lawShortName() + "》" + c.raw() : c.raw();
                unverified.add(label);
            }
        }

        Matcher en = NAMED_ARTICLE_EN.matcher(answer);
        while (en.find()) {
            coveredSpans.add(new int[]{en.start(), en.end()});
            String num = en.group("num1") != null ? en.group("num1") : en.group("num2");
            String law = en.group("law1") != null ? en.group("law1") : en.group("law2");
            ArticleKey key = new ArticleKey(normalizeLawName(law), normalizeArticleNumber(num));
            if (!verifiedArticles.contains(key)) {
                if (allowHonestNotFound && isDirectHonestNotFoundForSpan(answer, en.start(), en.end())) {
                    continue;
                }
                unverified.add(en.group().trim());
            }
        }

        Matcher bare = BARE_ARTICLE_STRICT.matcher(answer);
        while (bare.find()) {
            if (overlapsAny(bare.start(), bare.end(), coveredSpans)) continue;
            if (!isBareStatuteOccurrence(answer, bare.start(), bare.end())) continue;
            if (allowHonestNotFound && isDirectHonestNotFoundForSpan(answer, bare.start(), bare.end())) {
                continue;
            }
            String num;
            if (bare.group(1) != null) {
                String main = normalizeArticleNumber(bare.group(1));
                String sub = bare.group(2) != null ? normalizeArticleNumber(bare.group(2)) : null;
                num = sub != null && !sub.isEmpty() ? main + "." + sub : main;
            } else {
                num = normalizeArticleNumber(bare.group(3));
            }
            if (num.isEmpty() || !verifiedBareNumbers.contains(num)) {
                unverified.add(bare.group().trim());
            }
        }
        return new ArrayList<>(unverified);
    }

    private static boolean isDirectHonestNotFoundForSpan(String answer, int start, int end) {
        int clauseStart = clauseStart(answer, start);
        int clauseEnd = clauseEnd(answer, end);
        String before = answer.substring(clauseStart, start);
        String after = answer.substring(end, clauseEnd);
        if (DIRECT_CITATION_RELIANCE_BEFORE.matcher(before).find()
                || DIRECT_CITATION_RELIANCE_AFTER.matcher(after).find()) {
            return false;
        }
        return (DIRECT_NOT_FOUND_BEFORE.matcher(before).find()
                && DIRECT_NOT_FOUND_BEFORE_ALLOWED_AFTER.matcher(after).find())
                || DIRECT_NOT_FOUND_AFTER.matcher(after).find();
    }

    private static boolean isBareStatuteOccurrence(String answer, int start, int end) {
        int cStart = clauseStart(answer, start);
        int cEnd = clauseEnd(answer, end);
        String before = answer.substring(cStart, start);
        String after = answer.substring(end, cEnd);
        if (BARE_CONTRACT_BEFORE.matcher(before).find()
                || (BARE_CONTRACT_OBJECT_PREP.matcher(before).find() && BARE_CONTRACT_EDIT_ACTION_AFTER.matcher(after).find())
                || BARE_CONTRACT_AFTER.matcher(after).find()) {
            return false;
        }
        String sentence = sentenceAround(answer, start, end);
        if (BARE_STATUTE_BEFORE.matcher(before).find()
                || BARE_STATUTE_AFTER.matcher(after).find()
                || (BARE_SENTENCE_LEGAL_CONCLUSION.matcher(sentence).find()
                && !BARE_SENTENCE_CONTRACT_NAME.matcher(sentence).find())) {
            return true;
        }
        return !DOCUMENT_DRAFTING_CONTEXT.matcher(answer).find();
    }

    private static int clauseStart(String text, int pos) {
        int i = pos;
        while (i > 0) {
            char ch = text.charAt(i - 1);
            if (ch == '，' || ch == ',' || ch == '；' || ch == ';' || ch == '。' || ch == '！' || ch == '？'
                    || ch == '!' || ch == '?' || ch == '\n' || ch == '>'
                    || (ch == '.' && i < text.length() && Character.isWhitespace(text.charAt(i)))) {
                break;
            }
            i--;
        }
        return i;
    }

    private static int clauseEnd(String text, int pos) {
        int i = pos;
        while (i < text.length()) {
            char ch = text.charAt(i);
            if (ch == '，' || ch == ',' || ch == '；' || ch == ';' || ch == '。' || ch == '！' || ch == '？'
                    || ch == '!' || ch == '?' || ch == '\n' || ch == '<'
                    || (ch == '.' && (i + 1 >= text.length()
                    || Character.isWhitespace(text.charAt(i + 1)) || text.charAt(i + 1) == '<'))) {
                break;
            }
            i++;
        }
        return i;
    }

    private void recordVerifiedFromText(String output) {
        if (output == null || output.isBlank()) return;
        for (LawCitation c : LawCitation.findAll(output)) {
            verifiedArticles.add(new ArticleKey(normalizeLawName(c.lawShortName()), c.articleNumber()));
            verifiedBareNumbers.add(c.articleNumber());
        }
        Matcher en = NAMED_ARTICLE_EN.matcher(output);
        while (en.find()) {
            String num = normalizeArticleNumber(en.group("num1") != null ? en.group("num1") : en.group("num2"));
            String law = normalizeLawName(en.group("law1") != null ? en.group("law1") : en.group("law2"));
            if (!law.isEmpty() && !num.isEmpty()) {
                verifiedArticles.add(new ArticleKey(law, num));
                verifiedBareNumbers.add(num);
            }
        }
    }

    private boolean recordVerifiedFromArticleArgs(String argsJson) {
        if (argsJson == null || argsJson.isBlank()) return false;
        try {
            cn.hutool.json.JSONObject obj = cn.hutool.json.JSONUtil.parseObj(argsJson);
            String title = obj.getStr("title");
            String number = obj.getStr("number");
            String law = normalizeLawName(title);
            String num = normalizeArticleNumber(number);
            if (!law.isEmpty() && !num.isEmpty()) {
                verifiedArticles.add(new ArticleKey(law, num));
                verifiedBareNumbers.add(num);
                return true;
            }
        } catch (Exception ignored) {
            // 非法参数不会有成功条文，忽略
        }
        return false;
    }

    private void revokeVerifiedFromArticleArgs(String argsJson) {
        if (argsJson == null || argsJson.isBlank()) return;
        try {
            cn.hutool.json.JSONObject obj = cn.hutool.json.JSONUtil.parseObj(argsJson);
            String law = normalizeLawName(obj.getStr("title"));
            String num = normalizeArticleNumber(obj.getStr("number"));
            if (law.isEmpty() || num.isEmpty()) return;
            verifiedArticles.remove(new ArticleKey(law, num));
            boolean stillVerifiedElsewhere = verifiedArticles.stream().anyMatch(k -> num.equals(k.number()));
            if (!stillVerifiedElsewhere) {
                verifiedBareNumbers.remove(num);
            }
        } catch (Exception ignored) {
            // ignore
        }
    }

    private static boolean isKeywordSearchArgs(String argsJson) {
        if (argsJson == null || argsJson.isBlank()) return false;
        try {
            cn.hutool.json.JSONObject obj = cn.hutool.json.JSONUtil.parseObj(argsJson);
            return "keyword".equalsIgnoreCase(obj.getStr("mode", "").trim());
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * 仅按结构化返回条目自身的 {@code law_title} + {@code article_number}/{@code article_label} + 非空
     * {@code article_content} 记录已查成条文（兼容 {@code search_article.raw} 的截断 JSON 文本块），
     * 绝不从正文里抓旁及条号。
     */
    private boolean recordVerifiedFromStructuredEntries(String output) {
        if (output == null || !output.contains("\"law_title\"")) return false;
        Matcher titleMatcher = STRUCTURED_LAW_TITLE.matcher(output);
        List<int[]> starts = new ArrayList<>();
        List<String> titles = new ArrayList<>();
        while (titleMatcher.find()) {
            starts.add(new int[]{titleMatcher.start()});
            titles.add(titleMatcher.group(1));
        }
        boolean recorded = false;
        for (int i = 0; i < starts.size(); i++) {
            int from = starts.get(i)[0];
            int to = (i + 1 < starts.size()) ? starts.get(i + 1)[0] : output.length();
            String block = output.substring(from, to);
            Matcher contentMatcher = STRUCTURED_ARTICLE_CONTENT.matcher(block);
            if (!contentMatcher.find()) continue;
            String content = contentMatcher.group(1).strip();
            if (content.isEmpty() || "null".equalsIgnoreCase(content)
                    || NOT_FOUND_HEADER.matcher(firstNonBlankLine(content)).find()) {
                continue;
            }
            String rawNum = null;
            Matcher numMatcher = STRUCTURED_ARTICLE_NUMBER.matcher(block);
            if (numMatcher.find()) {
                rawNum = numMatcher.group(1);
            } else {
                Matcher labelMatcher = STRUCTURED_ARTICLE_LABEL.matcher(block);
                if (labelMatcher.find()) {
                    rawNum = labelMatcher.group(1);
                }
            }
            String law = normalizeLawName(titles.get(i));
            String num = normalizeArticleNumber(rawNum);
            if (!law.isEmpty() && !num.isEmpty()) {
                verifiedArticles.add(new ArticleKey(law, num));
                verifiedBareNumbers.add(num);
                recorded = true;
            }
        }
        return recorded;
    }

    /**
     * 判断工具返回是否为「没查到 / 空结果 / 报错」（不设字数上限）：
     * <ul>
     *   <li>JSON 返回按字段检查容器（{@code articles/items/result/Data/authoritative_cases/ordinary_cases} 等）
     *       与正文键（{@code article_content/content/text/article} 等），空数组/空串/仅提示字段判为没查到；</li>
     *   <li>纯文本仅看首个非空行头部是否命中法宝/法源固定的「未找到……」「命中 0 部」「本次检索共返回 0 条案例」
     *       「未识别到……」等开头，绝不因正文里恰好出现「未找到」三字而误判正常条文。</li>
     * </ul>
     */
    static boolean isEmptyOrNotFoundResult(String output) {
        if (output == null || output.isBlank()) return true;
        String t = output.strip();
        if ("[]".equals(t) || "{}".equals(t) || "null".equalsIgnoreCase(t)) return true;
        if (t.startsWith("Error") || t.startsWith("错误") || t.startsWith("{\"error\"")) return true;
        if (t.startsWith("法规检索本次不可用")
                || t.toLowerCase(Locale.ROOT).startsWith("statute lookup is unavailable")) return true;
        if (t.startsWith("{") || t.startsWith("[")) {
            try {
                Object parsed = cn.hutool.json.JSONUtil.parse(t);
                return !jsonHasResultContent(parsed);
            } catch (RuntimeException ignored) {
                // 非完整 JSON（如被截断文本）：退回首行判据
            }
        }
        String firstLine = firstNonBlankLine(t);
        if (firstLine.isEmpty()) return true;
        firstLine = firstLine.replaceFirst("^(?:\\[[^\\]]{1,12}\\]|【[^】]{1,12}】|提示[:：]|说明[:：])\\s*", "");
        return NOT_FOUND_HEADER.matcher(firstLine).find();
    }

    private static String firstNonBlankLine(String text) {
        int start = 0;
        int len = text.length();
        while (start < len) {
            int nl = text.indexOf('\n', start);
            String line = (nl < 0 ? text.substring(start) : text.substring(start, nl)).strip();
            if (!line.isEmpty()) return line;
            if (nl < 0) break;
            start = nl + 1;
        }
        return "";
    }

    private static boolean jsonHasResultContent(Object node) {
        if (node == null || node == cn.hutool.json.JSONNull.NULL) return false;
        if (node instanceof cn.hutool.json.JSONArray arr) {
            for (Object item : arr) {
                if (jsonHasResultContent(item)) return true;
            }
            return false;
        }
        if (node instanceof cn.hutool.json.JSONObject obj) {
            String err = obj.getStr("error", "");
            String status = obj.getStr("status", "").toLowerCase(Locale.ROOT);
            if (!Set.of("", "null", "false", "{}", "[]").contains(err)
                    || "false".equalsIgnoreCase(obj.getStr("success", ""))
                    || "true".equalsIgnoreCase(obj.getStr("isError", ""))
                    || Set.of("error", "failed", "failure", "not_found").contains(status)) {
                return false;
            }
            boolean hasContainer = false;
            for (String key : JSON_CONTAINER_KEYS) {
                if (obj.containsKey(key)) {
                    hasContainer = true;
                    if (jsonHasResultContent(obj.get(key))) return true;
                }
            }
            if (hasContainer) return false;

            boolean hasContentKey = false;
            for (String key : JSON_CONTENT_KEYS) {
                if (obj.containsKey(key)) {
                    hasContentKey = true;
                    if (jsonHasResultContent(obj.get(key))) return true;
                }
            }
            if (hasContentKey) return false;

            for (Map.Entry<String, Object> entry : obj.entrySet()) {
                if (JSON_NON_CONTENT_KEYS.contains(entry.getKey())) continue;
                if (jsonHasResultContent(entry.getValue())) return true;
            }
            return false;
        }
        if (node instanceof CharSequence cs) {
            String s = cs.toString().strip();
            if (s.isEmpty() || "null".equalsIgnoreCase(s)) return false;
            if (s.startsWith("Error") || s.startsWith("错误")) return false;
            return !NOT_FOUND_HEADER.matcher(firstNonBlankLine(s)).find();
        }
        return false;
    }

    private static boolean overlapsAny(int start, int end, List<int[]> spans) {
        for (int[] s : spans) {
            if (start < s[1] && end > s[0]) return true;
        }
        return false;
    }

    private static String normalizeLawName(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String cleaned = raw.replace("《", "").replace("》", "").trim();
        String withoutEdition = LAW_EDITION_SUFFIX.matcher(cleaned).replaceFirst("").trim();
        String cn = LawAliases.canonicalShort(cleaned);
        if (cn == null && !withoutEdition.equals(cleaned)) {
            cn = LawAliases.canonicalShort(withoutEdition);
        }
        if (cn != null) return cn;
        String lower = withoutEdition.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        String prev;
        do {
            prev = lower;
            lower = EN_LEADING_NOISE.matcher(lower).replaceFirst("").trim();
        } while (!lower.equals(prev));
        String direct = EN_LAW_TO_CANONICAL_SHORT.get(lower);
        if (direct != null) return direct;
        for (Map.Entry<String, String> entry : EN_LAW_TO_CANONICAL_SHORT.entrySet()) {
            if (lower.endsWith(entry.getKey())) {
                return entry.getValue();
            }
        }
        return lower;
    }

    private static String normalizeArticleNumber(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String s = raw.trim().replaceFirst("^第\\s*", "").replaceFirst("\\s*条$", "").trim();
        if (s.endsWith(".0") && s.length() > 2 && s.substring(0, s.length() - 2).matches("\\d+")) {
            s = s.substring(0, s.length() - 2);
        }
        if (s.contains("之")) {
            String[] parts = s.split("之", 2);
            String main = parseSingleNumber(parts[0].replaceFirst("\\s*条$", "").trim());
            String sub = parseSingleNumber(parts[1].trim());
            if (!main.isEmpty() && !sub.isEmpty()) return main + "." + sub;
        }
        if (s.matches("\\d+(?:\\.\\d+)?")) return s;
        return parseSingleNumber(s);
    }

    private static String parseSingleNumber(String s) {
        if (s == null || s.isBlank()) return "";
        Long parsed = ChineseNumerals.parse(s.trim());
        return parsed == null ? s.trim() : String.valueOf(parsed);
    }

    private static boolean isOtherLegalDatabaseTool(String toolName) {
        return toolName != null && !LegalTools.pkulawToolNames().contains(toolName)
                && OTHER_LEGAL_DB_TOOL.matcher(toolName).matches();
    }

    private static boolean isAuthoritativeWebFetch(String argsJson) {
        if (argsJson == null || argsJson.isBlank()) return false;
        try {
            cn.hutool.json.JSONObject obj = cn.hutool.json.JSONUtil.parseObj(argsJson);
            String url = obj.getStr("url");
            if (isAuthoritativeLegalUrl(url)) return true;
            cn.hutool.json.JSONArray urls = obj.getJSONArray("urls");
            if (urls != null) {
                for (Object item : urls) {
                    if (item != null && isAuthoritativeLegalUrl(item.toString())) return true;
                }
            }
        } catch (Exception ignored) {
            return false;
        }
        return false;
    }

    static boolean isAuthoritativeLegalUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) return false;
        String candidate = rawUrl.trim();
        if (!candidate.startsWith("http://") && !candidate.startsWith("https://")) {
            candidate = "https://" + candidate;
        }
        try {
            java.net.URI uri = java.net.URI.create(candidate);
            String host = uri.getHost();
            if (host == null || host.isBlank()) return false;
            String h = host.toLowerCase(Locale.ROOT);
            if (h.endsWith(".")) h = h.substring(0, h.length() - 1);
            return h.equals("gov.cn") || h.endsWith(".gov.cn")
                    || h.equals("gov") || h.endsWith(".gov")
                    || h.endsWith(".gov.uk")
                    || h.equals("eur-lex.europa.eu")
                    || h.equals("elegislation.gov.hk")
                    || h.equals("www.elegislation.gov.hk");
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * 判断回答中是否出现非否定的「经核实/已查证/经查询/verified」类表述，且其指向法律依据或实体法律结论；
     * 核对用户自身材料（合同/订单/付款凭证/营业执照/法定代表人/金额/修订/日程等）且无实体法律结论与法条引用时不误判。
     */
    static boolean hasUnverifiedLegalClaim(String answer) {
        return hasUnverifiedLegalClaim(answer, true);
    }

    static boolean hasUnverifiedLegalClaim(String answer, boolean strictOnAmbiguous) {
        if (answer == null || answer.isBlank()) return false;
        Matcher m = VERIFICATION_LOOKUP_CLAIM.matcher(answer);
        while (m.find()) {
            int start = m.start();
            // 跳过对前文说法做引述更正（如「前文『经核实』表述有误」）
            if (start > 0 && "「『\"'“‘".indexOf(answer.charAt(start - 1)) >= 0) {
                continue;
            }
            String sentence = sentenceAround(answer, start, m.end());
            String before = prefixInSentence(answer, start);
            if (CLAIM_NEGATION_BEFORE.matcher(before).find()) {
                continue;
            }
            String evalText = sentence;
            String plainSentence = sentence.replaceAll("<[^>]+>", "").strip();
            if (plainSentence.length() <= 24 && !USER_MATERIAL_SIGNAL.matcher(plainSentence).find()) {
                String prev = previousSentenceBefore(answer, start);
                if (!prev.isEmpty()) {
                    evalText = prev + " " + plainSentence;
                }
            }
            if (EXPLICIT_LAW_OR_CONCLUSION_SIGNAL.matcher(evalText).find() || citesStatute(evalText)) {
                return true;
            }
            if (USER_MATERIAL_SIGNAL.matcher(evalText).find()) {
                continue;
            }
            // 未登录 / 查询失败 / 查无 / 未下发时，拿不准的宁可标；正常对话（工具在且未失败）不误伤中性核对
            if (strictOnAmbiguous) {
                return true;
            }
        }
        return false;
    }

    private static String previousSentenceBefore(String text, int pos) {
        int curStart = pos;
        while (curStart > 0) {
            char ch = text.charAt(curStart - 1);
            if (ch == '。' || ch == '！' || ch == '？' || ch == '\n' || ch == '!' || ch == '?'
                    || (ch == '.' && curStart < text.length() && Character.isWhitespace(text.charAt(curStart)))) {
                break;
            }
            curStart--;
        }
        int prevEnd = curStart;
        while (prevEnd > 0 && "。！？!?. \t\r\n".indexOf(text.charAt(prevEnd - 1)) >= 0) {
            prevEnd--;
        }
        if (prevEnd <= 0) return "";
        int prevStart = prevEnd;
        while (prevStart > 0) {
            char ch = text.charAt(prevStart - 1);
            if (ch == '。' || ch == '！' || ch == '？' || ch == '\n' || ch == '!' || ch == '?'
                    || (ch == '.' && prevStart < text.length() && Character.isWhitespace(text.charAt(prevStart)))) {
                break;
            }
            prevStart--;
        }
        return text.substring(prevStart, prevEnd).strip();
    }

    private static String sentenceAround(String text, int start, int end) {
        int left = start;
        while (left > 0) {
            char ch = text.charAt(left - 1);
            if (ch == '。' || ch == '！' || ch == '？' || ch == '\n' || ch == '!' || ch == '?'
                    || (ch == '.' && left < text.length() && Character.isWhitespace(text.charAt(left)))) {
                break;
            }
            left--;
        }
        int right = end;
        while (right < text.length()) {
            char ch = text.charAt(right);
            if (ch == '。' || ch == '！' || ch == '？' || ch == '\n' || ch == '!' || ch == '?'
                    || (ch == '.' && right + 1 < text.length() && Character.isWhitespace(text.charAt(right + 1)))) {
                break;
            }
            right++;
        }
        return text.substring(left, right);
    }

    private static String prefixInSentence(String text, int start) {
        int left = Math.max(0, start - 28);
        for (int i = start - 1; i >= left; i--) {
            char ch = text.charAt(i);
            if (ch == '。' || ch == '！' || ch == '？' || ch == '\n' || ch == '!' || ch == '?') {
                left = i + 1;
                break;
            }
        }
        return text.substring(left, start);
    }

    private String formatUnverifiedNotice(String languageSample, List<String> items) {
        if (items == null || items.isEmpty()) {
            if (hasHan(languageSample)) {
                if (anyLawLookupSucceeded && (down || anyLawLookupNotFound)) {
                    return "未核实：本轮存在未查成的权威法源查询，上述未列明具体条号的「经核实/已查证/经查询」表述未经完整核实，引用前请核对。";
                }
                if (!down && pkulawHiddenNotLoggedIn) {
                    return "未核实：当前未登录平台账户，本轮未成功查询权威法源，上述有关法律依据的「经核实/已查证/经查询」表述未经法源核实，引用前请核对。";
                }
                if (!down && anyLawLookupNotFound) {
                    return "未核实：本轮未从权威法源查到相关条文，上述有关法律依据的「经核实/已查证/经查询」表述未经法源核实，引用前请核对。";
                }
                if (!down && offeredObserved && !pkulawEverOffered) {
                    return "未核实：本轮未启用权威法源检索工具且未成功查询法源，上述有关法律依据的「经核实/已查证/经查询」表述未经核实，引用前请核对。";
                }
                return "未核实：本轮未成功查询权威法源，上述有关法律依据的「经核实/已查证/经查询」表述未经法源核实，引用前请核对。";
            }
            if (anyLawLookupSucceeded && (down || anyLawLookupNotFound)) {
                return "Unverified: one or more authoritative legal source lookups failed or returned no result in this turn; "
                        + "claims above that legal grounds were verified without citing a verified provision are unverified—please check before use.";
            }
            if (!down && pkulawHiddenNotLoggedIn) {
                return "Unverified: not signed in to the platform account and no authoritative legal source lookup succeeded in this turn; "
                        + "claims that legal grounds were verified or checked above are unverified—please check before use.";
            }
            if (!down && anyLawLookupNotFound) {
                return "Unverified: no authoritative legal provision was found in this turn; "
                        + "claims that legal grounds were verified or checked above are unverified—please check before use.";
            }
            if (!down && offeredObserved && !pkulawEverOffered) {
                return "Unverified: authoritative legal source tools were not available and no legal source lookup succeeded in this turn; "
                        + "claims that legal grounds were verified or checked above are unverified—please check before use.";
            }
            return "Unverified: no authoritative legal source lookup succeeded in this turn; "
                    + "claims that legal grounds were verified or checked above are unverified—please check before use.";
        }
        int shown = Math.min(items.size(), 5);
        List<String> head = items.subList(0, shown);
        boolean more = items.size() > shown;
        if (hasHan(languageSample)) {
            String list = String.join("、", head) + (more ? "等" : "");
            if (!down && pkulawHiddenNotLoggedIn) {
                return "未核实：当前未登录平台账户，未能从权威法源核实下列法条，引用前请核对（" + list + "）。";
            }
            if (!down && !anyLawLookupNotFound && offeredObserved && !pkulawEverOffered) {
                return "未核实：本轮未启用权威法源检索工具，下列法条未能核实，引用前请核对（" + list + "）。";
            }
            return "未核实：下列法条未能从权威法源核实，引用前请核对（" + list + "）。";
        }
        String list = String.join("; ", head) + (more ? "; and others" : "");
        if (!down && pkulawHiddenNotLoggedIn) {
            return "Unverified: not signed in to the platform account, so the following provisions could not be verified "
                    + "against an authoritative legal source; please check before use (" + list + ").";
        }
        if (!down && !anyLawLookupNotFound && offeredObserved && !pkulawEverOffered) {
            return "Unverified: authoritative legal source tools were not available in this turn, so the following "
                    + "provisions could not be verified; please check before use (" + list + ").";
        }
        return "Unverified: the following provisions were not verified against an authoritative legal source; "
                + "please check before use (" + list + ").";
    }

    private static boolean hasHan(String text) {
        if (text == null) return false;
        for (int i = 0; i < text.length(); i++) {
            if (Character.UnicodeScript.of(text.codePointAt(i)) == Character.UnicodeScript.HAN) {
                return true;
            }
        }
        return false;
    }
}
