// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import com.checkba.service.LangText;
import com.checkba.service.ai.tools.LegalTools;
import com.checkba.service.legal.cn.LawCitation;
import com.checkba.service.ai.context.ChatMessageText;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 法源不可用时的收口策略（gap P8）。一轮运行里只要有法宝工具回了
 * {@link LegalTools#VENDOR_UNAVAILABLE_MARKER}，就进入「法源不可用」态：
 * <ul>
 *   <li><b>替代查询封顶</b>：此后 {@code search_web} / {@code browse_url} 合计最多再执行
 *       {@link #MAX_WEB_LOOKUPS_AFTER_DOWN} 次，超出的调用不执行，回一句「已用满，按已有资料作答并标未核实」。
 *       编排器在 {@code dispatchTool} 里拦（原生与 XML 两条工具循环共用），不靠模型自觉。</li>
 *   <li><b>收尾提醒</b>：最终回答提到具体条文（第N条 / Article N）却没有「未核实」类标注、
 *       或自称已核实时，追加一次隐形提醒让模型补说明；每轮最多一次，不会循环。</li>
 * </ul>
 *
 * <p><b>为什么是 2 次</b>：一次搜索定位权威页面（如 flk.npc.gov.cn）+ 一次打开阅读，是能拿到原文的最小组合；
 * 实测失败形态是 deepseek 在法源不可用后连续 8–10 轮 search_web/browse_url，并在其中一次编造民法典第1082条
 * 原文后声称「已全部核实」。t09（tasks-10）要求整轮 ≤6 轮：读文件 + 法宝失败 + 2 次替代查询 + 收尾正好放得下。
 *
 * <p>不新增任何出站目的地：只限制既有网页工具的次数，第二法源不在本策略范围内。
 * 已知不覆盖：{@code run_python} 里的 {@code default_api.search_web/browse_url} 不经 dispatchTool；
 * 起跑时法宝就未下发（未连账户）的轮次没有不可用标记，不进入此态。
 */
final class LawSourceDownPolicy {

    /** 法源不可用之后，search_web + browse_url 合计还能执行的次数。 */
    static final int MAX_WEB_LOOKUPS_AFTER_DOWN = 2;

    static final Set<String> WEB_LOOKUP_TOOLS = Set.of("search_web", "browse_url");

    /** 没写法名的条号（第N条 / Article N），排除中文量词「第N条批注/建议/意见/消息…」等非条文用法。 */
    private static final Pattern BARE_ARTICLE = Pattern.compile(
            "第\\s*[0-9０-９一二三四五六七八九十百千零〇两]+\\s*条(?!\\s*(?:批注|评论|意见|建议|消息|记录|事项|任务|待办|线索|提醒|问题|回复|备注|理由))|(?i)\\barticle\\s+\\d+");
    /** 英文里带法名的条文（Article 577 of the Civil Code / Civil Code, Article 577）。 */
    private static final Pattern NAMED_ARTICLE_EN = Pattern.compile(
            "(?i)\\barticle\\s+\\d+\\s+of\\s+(?:the\\s+)?(?:[\\w'’-]+\\s+){0,8}?"
                    + "(?:law|code|act|regulations?|rules|constitution|interpretation)\\b"
                    + "|\\b(?:law|code|act)\\s*,?\\s+article\\s+\\d+");
    /** 回答在说合同 / 协议本身：裸条号多半是合同条款（「第三条 保密期限」），不当法条。 */
    private static final Pattern CONTRACT_CONTEXT = Pattern.compile(
            "合同|协议|(?i)\\b(?:agreement|contract|nda)s?\\b");
    /** 已有「未核实」类标注。 */
    static final Pattern UNVERIFIED_MARK = Pattern.compile(
            "未核实|待核实|未经核实|无法核实|未能核实|尚未核实|需核实|需要核实|有待核实|请核实|建议核实|非权威来源"
                    + "|(?:未|未能|无法|没有)从权威"
                    + "|(?i)unverified|not\\s+(?:been\\s+)?verified|to\\s+be\\s+verified|non-authoritative");
    /** 自称已核实（排除否定表达及补标轮里引用前文措辞的更正句）。 */
    private static final Pattern VERIFIED_CLAIM = Pattern.compile(
            "(?<!不得声称|不能声称|不得称|不能称|不得写成|不得|不能|不应|并非|不是|未|没有|不|「|『|“|\")(?:已|均已|已经|都已|经)(?:逐条|全部)?(?:核实|核验|验证)"
                    + "|(?i)\\b(?:all|fully|have|has\\s+been|were|was|is|are)\\s+verified\\b"
                    + "|(?i)(?<!not\\s|never\\s)\\bverified\\s*:");
    /** 无具体条号时的核实/查证/查询宣称（中英文，排除否定式与引用前文更正句）。 */
    private static final Pattern LOOKUP_OR_VERIFY_CLAIM = Pattern.compile(
            "(?<!不得声称|不能声称|不得称|不能称|不得写成|不得|不能|不应|并非|不是|未|没有|不|无|无需|尚未|「|『|“|\")"
                    + "(?:(?:已|均已|已经|都已|经|经过)(?:逐条|全部|权威|官方|法律|法规|法条)?(?:核实|核验|验证|查证|查验|查询|检索|核对)|经查(?![看明]?无))"
                    + "|(?i)(?<!not\\s|never\\s|un|without\\s|no\\s|cannot\\s|can't\\s|could\\s+not\\s|didn't\\s|did\\s+not\\s|haven't\\s|have\\s+not\\s|hasn't\\s|has\\s+not\\s)"
                    + "(?:\\b(?:all|fully|have|has\\s+been|were|was|is|are)\\s+(?:verified|confirmed|checked)\\b"
                    + "|\\bverified\\s*:"
                    + "|\\b(?:i|we)\\s+(?:have\\s+)?(?:verified|checked|queried|confirmed|looked\\s+up)\\b"
                    + "|\\b(?:upon|after)\\s+(?:verification|checking|querying|searching|consulting)\\b"
                    + "|\\bas\\s+verified\\b)");
    /** 明确在说案卷文件、合同原件、工商信息、批注、日程等非法律依据事项。 */
    private static final Pattern NON_LEGAL_MATTER = Pattern.compile(
            "案卷|卷宗|文件|文档|合同|协议|附件|证据|材料|邮件|纪要|笔录|清单|表格|账目|发票|回执|原件|副本|起诉状|答辩状|函件|催告函|通知书|批注|日程|日历|会议|录音|转写稿|工商|企查查|企业信息|股东|财报|金额|算式|日期|签章|页码"
                    + "|(?i)\\b(?:case\\s+files?|project\\s+files?|files?|documents?|contracts?|agreements?|nda|attachments?|exhibits?|evidence|materials?|emails?|minutes|transcripts?|spreadsheets?|tables?|invoices?|receipts?|originals?|copies|pleadings?|letters?|comments?|calendar|schedule|meetings?|recordings?|company|corporate|enterprise|registry|shareholders?|qichacha|financial|figures?|amounts?|numbers?|calculations?|dates?|deadlines?|signatures?|page\\s+numbers?)\\b");
    /** 明确在说法律依据/法规/现行法/效力。 */
    private static final Pattern LEGAL_BASIS_TOPIC = Pattern.compile(
            "法律|法规|法条|条文|司法解释|规章|条例|现行有效|现行法|依法|法定|法律依据|法律规定|法源|法宝|权威来源|裁判规则|司法实践|民法典|刑法|公司法|劳动法|合同法|民诉法|刑诉法|行政法|宪法"
                    + "|(?i)\\b(?:statutes?|statutory|prc\\s+law|chinese\\s+law|under\\s+law|by\\s+law|legal\\s+(?:basis|provisions?|rules?|authority|requirements?|standards?|effect|validity|liability)|enforceable|unenforceable|regulations?|judicial\\s+interpretations?|civil\\s+code|criminal\\s+law|company\\s+law|labor\\s+law|labour\\s+law|contract\\s+law|pkulaw|authoritative\\s+source)\\b");
    private static final Pattern SENTENCE_SPLIT = Pattern.compile(
            "[。！？!?\\n]+|(?<!\\b(?:Art|Sec|No|Mr|Ms|Dr|vs|Inc|Ltd|Co|p\\.a))\\.(?=\\s|$)");
    /** 已说明原因是未登录。 */
    private static final Pattern NOT_SIGNED_IN_REASON = Pattern.compile(
            "未登录|没登录|没有登录|尚未登录|未连接账户|没连账户|登录账户|登录后"
                    + "|(?i)not\\s+(?:signed|logged)\\s+in|sign\\s+in|log\\s+in|signed\\s+out|without\\s+signing\\s+in|unauthenticated");

    private boolean down;
    private boolean notOfferedNotSignedIn;
    private boolean lawLookupSucceeded;
    private int webLookups;
    private boolean finalReminded;
    private boolean pendingCorrection;
    private boolean pendingClaimOnly;
    private String pendingLanguageSample = "";
    private boolean articleAttempted;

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
        if ("get_law_article".equals(toolName)) articleAttempted = true;
        noteResult(output);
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

    synchronized boolean isNotOfferedNotSignedIn() {
        return notOfferedNotSignedIn;
    }

    /** 本轮至少成功完成过一次法规数据库查询或官方权威法源访问。 */
    synchronized void noteLawLookupSucceeded() {
        lawLookupSucceeded = true;
    }

    synchronized boolean hasLawLookupSucceeded() {
        return lawLookupSucceeded;
    }

    static boolean claimsVerified(String answer) {
        return answer != null && VERIFIED_CLAIM.matcher(answer).find();
    }

    /**
     * 无具体条号时，回答里是否写了「经核实 / 已查证 / 经查询 / Verified / I have verified」这类核实宣称，
     * 且不是在说案卷文件/合同原件/工商信息等非法律依据事项。
     * {@code strictAmbiguous=true}（未登录或法源不可用态）下，拿不准的宣称宁可标。
     */
    static boolean hasUnverifiedLegalClaim(String answer, boolean strictAmbiguous) {
        if (answer == null || answer.isBlank()) return false;
        for (String sentence : SENTENCE_SPLIT.split(answer)) {
            if (sentence.isBlank() || !LOOKUP_OR_VERIFY_CLAIM.matcher(sentence).find()) continue;
            if (LEGAL_BASIS_TOPIC.matcher(sentence).find()) return true;
            if (NON_LEGAL_MATTER.matcher(sentence).find()) continue;
            if (strictAmbiguous) return true;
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
     * 回答引用了具体法条：带法名的引用（《民法典》第577条、民法典577条、Article 577 of the Civil Code）一律算；
     * 裸条号只在回答没谈合同 / 协议时才算——审合同的汇报满是「第三条」「第六条」，那是合同条款，不是法条。
     */
    static boolean citesStatute(String answer) {
        if (answer == null) return false;
        if (!LawCitation.findAll(answer).isEmpty() || NAMED_ARTICLE_EN.matcher(answer).find()) return true;
        return BARE_ARTICLE.matcher(answer).find() && !CONTRACT_CONTEXT.matcher(answer).find();
    }

    /**
     * 收尾检查：
     * <ol>
     *   <li>不可用态或开场因未登录未下发法宝工具时，回答提到具体条文却没有未核实标注、或自称已核实；</li>
     *   <li>本轮一次法规查询也没成功时，即使没引具体条文，回答写了「经核实 / 已查证 / 经查询 / Verified」这类涉及法律依据（或拿不准）的宣称；</li>
     * </ol>
     * 返回一次性提醒并置位；其余 null。
     */
    synchronized String finalAnswerReminder(String answer) {
        if (finalReminded || answer == null) return null;
        if ((down || notOfferedNotSignedIn) && citesStatute(answer)) {
            boolean marked = UNVERIFIED_MARK.matcher(answer).find();
            boolean claimsVerified = claimsVerified(answer);
            if (marked && !claimsVerified) return null;
            finalReminded = true;
            pendingCorrection = true;
            pendingClaimOnly = false;
            pendingLanguageSample = answer;
            if (!down) {
                return LangText.of(
                        "[系统提醒] 当前未登录账户，本轮未下发北大法宝法规检索工具，未能查询核实任何法条。你的回答引用了具体条文，但没有标明哪些条文内容未经权威来源核实"
                                + (claimsVerified ? "，还写了「已核实 / 经核实」类说法" : "") + "。不要重写整段回答，也不要再调用工具："
                                + "只用 <final> 补一段简短说明——说明因当前未登录账户未能查询权威法源，列出没有从权威来源取得原文的条文并标注「未核实」（用户文件里写着的，注明文件即可，不标），"
                                + "前文若有「已核实 / 经核实 / 已核对」之类说法要明确更正；原文确实取自国家法律法规数据库等权威来源的，注明出处即可。",
                        "[System reminder] The user is not signed in, so PKULaw statute lookup tools were not offered in this run and no statute could be verified against PKULaw. "
                                + "Your answer cites specific statute articles without saying which texts were not verified against an authoritative source"
                                + (claimsVerified ? ", and it claims they were verified" : "") + ". Do not rewrite the answer "
                                + "and do not call tools: reply only with a short <final> note explaining that statute lookup was unavailable because the user is not signed in, "
                                + "listing the articles whose text was not retrieved from an authoritative source and marking them \"unverified\" (what stands in the user's files is not marked; name the file), "
                                + "and explicitly correcting any earlier claim of verification; for text actually taken from an authoritative "
                                + "source such as the national laws database, just name the source.");
            }
            return LangText.of(
                    "[系统提醒] 本轮北大法宝法源不可用，你的回答引用了具体条文，但没有标明哪些条文内容未经权威来源核实"
                            + (claimsVerified ? "，还写了「已核实」类说法" : "") + "。不要重写整段回答，也不要再调用工具："
                            + "只用 <final> 补一段简短说明——列出没有从权威来源取得原文的条文并标注「未核实」（用户文件里写着的，注明文件即可，不标），"
                            + "前文若有「已核实 / 已核对」之类说法要明确更正；原文确实取自国家法律法规数据库等权威来源的，注明出处即可。",
                    "[System reminder] The PKULaw legal source was unavailable in this run and your answer cites specific "
                            + "statute articles without saying which texts were not verified against an authoritative source"
                            + (claimsVerified ? ", and it claims they were verified" : "") + ". Do not rewrite the answer "
                            + "and do not call tools: reply only with a short <final> note that lists the articles whose text "
                            + "was not retrieved from an authoritative source and marks them \"unverified\" (what stands in the user's files is not marked; name the file), and explicitly "
                            + "correct any earlier claim of verification; for text actually taken from an authoritative "
                            + "source such as the national laws database, just name the source.");
        }
        if (!lawLookupSucceeded && hasUnverifiedLegalClaim(answer, down || notOfferedNotSignedIn)) {
            finalReminded = true;
            pendingCorrection = true;
            pendingClaimOnly = true;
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
     *   <li>3.5 触发补标轮后，若模型仍未标「未核实」、仍自称已核实，或未登录场景仍未说明未登录原因，由服务端追加说明；</li>
     *   <li>开场因未登录未下发法宝工具时，即使模型首轮自标了「未核实」但未说明未登录原因，也由服务端补明未登录原因。</li>
     * </ul>
     */
    synchronized String finalNotice(String answer) {
        if (answer == null) return null;
        if (pendingCorrection) {
            pendingCorrection = false;
            boolean claimOnly = pendingClaimOnly;
            pendingClaimOnly = false;
            boolean marked = UNVERIFIED_MARK.matcher(answer).find();
            boolean stillClaims = claimOnly ? hasUnverifiedLegalClaim(answer, true) : claimsVerified(answer);
            boolean hasLoginReason = down || !notOfferedNotSignedIn || NOT_SIGNED_IN_REASON.matcher(answer).find();
            if (marked && !stillClaims && hasLoginReason) return null;
            return fallbackNotice(pendingLanguageSample.isEmpty() ? answer : pendingLanguageSample,
                    !down && notOfferedNotSignedIn, !down && !notOfferedNotSignedIn);
        }
        if (!down && notOfferedNotSignedIn && citesStatute(answer) && !NOT_SIGNED_IN_REASON.matcher(answer).find()) {
            return fallbackNotice(answer, true, false);
        }
        return null;
    }

    private static String fallbackNotice(String languageSample, boolean notSignedIn, boolean neverQueried) {
        boolean zh = hasHan(languageSample);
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

    private static boolean hasHan(String text) {
        if (text == null || text.isBlank()) return !LangText.isEnglish();
        return text.codePoints().anyMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN);
    }
}
