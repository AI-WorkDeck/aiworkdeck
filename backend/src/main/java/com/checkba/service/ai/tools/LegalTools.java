// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.util.LogSafe;
import com.checkba.service.ProjectFileService;
import com.checkba.model.entity.ProjectFile;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.HashMap;
import java.util.Map;

/**
 * Legal Tools Set for the Agent.
 * Includes:
 * 1. File Operations (Read Document) - using Tika or simple read
 * 2. PKULaw MCP Integration - 只做法律语义封装，协议细节在 service/ai/mcp 包
 *    （服务器列表见配置 mcp.servers，传输实现见 McpProvider）
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class LegalTools implements AgentToolComponent {

    private final ProjectFileService projectFileService;
    private final com.checkba.service.legal.PkulawChannel pkulawChannel;
    /**
     * 抽取路由（PDF 文字层优先、扫描件才 OCR）与抽取结果缓存，与 {@code extract_file_text}
     * 是同一个 bean（dev-board#800）——{@code read_document} 不再自建第二条分支。
     */
    private final com.checkba.service.file.ProjectFileTextExtractor textExtractor;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.platform.ExternalServiceAvailability externalServiceAvailability;

    /**
     * 跨项目只读放行（dev-board#1479）。字段注入 + required=false：既有测试手工 new 本类，
     * 不能进构造器；null 时 read_document 维持原来的项目内围栏口径。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.checkba.service.ProjectFileAccessService fileAccess;

    public void setFileAccess(com.checkba.service.ProjectFileAccessService fileAccess) {
        this.fileAccess = fileAccess;
    }

    /** 平台档下法宝检索必须经网关，没连账户时法规与案例工具每次都只会回一句「不可用」。 */
    private static final java.util.Set<String> PKULAW_TOOLS =
            java.util.Set.of("law_search", "law_search_keyword", "law_recognition", "get_law_article", "case_search");

    /**
     * 法宝上游（MCP 返回错误 / Unknown tool）失败时，回给模型的消息里带的机器可识别标记。
     * 与语言无关：{@code HarnessDiagnosticService} 与编排器据此跳过「澄清护栏」与类目自愈，并把其余法宝工具本轮置为不可用。
     */
    public static final String VENDOR_UNAVAILABLE_MARKER = "[pkulaw_unavailable]";

    /** 是不是 {@link #vendorUnavailable} 产出的消息。 */
    public static boolean isVendorUnavailable(String output) {
        return output != null && output.contains(VENDOR_UNAVAILABLE_MARKER);
    }

    /**
     * 用户设的花费上限到了、本次没有去查时的标记（dev-board#3050）。与 {@link #VENDOR_UNAVAILABLE_MARKER} 不同：
     * 不进法源不可用态、不收回法宝工具，只让收尾说明写清「到了上限没有去查」，而不是「查过没查到」。
     */
    public static final String SPENDING_CAP_MARKER = "[pkulaw_spending_cap]";

    /** 法宝工具名集合（只读），供编排器在上游整体失败后本轮整体下线。 */
    public static java.util.Set<String> pkulawToolNames() {
        return PKULAW_TOOLS;
    }

    private static final java.util.regex.Pattern RETRY_LATER_ZH = java.util.regex.Pattern.compile(
            "[，,；;。.\\s]*(?:请)?(?:稍[后候]|随后|过会儿)重试(?:；若持续失败请联系[^。]+)?[。.]?");
    private static final java.util.regex.Pattern RETRY_LATER_EN = java.util.regex.Pattern.compile(
            "(?i)[,.;\\s]*(?:please\\s+)?(?:try\\s+again|retry)\\s+(?:later|shortly)[.!]?");
    private static final java.util.regex.Pattern PKULAW_900001_CODE =
            java.util.regex.Pattern.compile("(?<![\\d第])900001(?!\\s*[\\d元万角分号条年部项件份个页])");
    private static final java.util.regex.Pattern PKULAW_900001_JSON =
            java.util.regex.Pattern.compile("\"(?:code|error_code|errcode)\"\\s*:\\s*\"?900001\"?(?!\\d)");
    private static final java.util.regex.Pattern PKULAW_POINTS_HINT =
            java.util.regex.Pattern.compile("充值|欠费|冻结|pkulaw|积分|余额|额度|(?i:points?|credits?|quota|balance|insufficient|exhausted)");
    private static final java.util.regex.Pattern PKULAW_BRAND =
            java.util.regex.Pattern.compile("(?i)mcp\\.pkulaw\\.com|pkulaw|北大法宝|法宝");
    private static final java.util.regex.Pattern PKULAW_EXHAUSTED_PHRASE =
            java.util.regex.Pattern.compile(
                    "请(?:前往[^。\\n]{0,40})?充值|积分(?:不足|用完|已用完|耗尽|余额不足|不够)|可用积分不足"
                            + "|(?i:insufficient\\s+points|checking\\s+remaining\\s+points|points?\\s+(?:exhausted|depleted|insufficient))");
    private static final java.util.regex.Pattern PKULAW_LEADING_EXHAUSTED =
            java.util.regex.Pattern.compile(
                    "^(?:[\\[\\(\\{]?\\s*[\"']?(?:错误码\\s*)?)?(?:900001\\b(?!\\s*[元万角分号条年部项件份个页])|积分(?:不足|用完|已用完|耗尽|余额不足)|可用积分不足|法宝积分(?:不足|用完|已用完|耗尽)|401\\s+checking\\s+remaining\\s+points|(?i:insufficient\\s+points))");

    /**
     * 上游返回的是错误（而非参数校验错误——那种模型改参数还能救）时，换成一句明确的模型向说明。
     * 以 {@code Error:} 开头 = 判失败；原因原文保留（去掉与「不要重试」冲突的「请稍后重试」），方便排查。
     */
    static String vendorUnavailable(String raw) {
        return sourceUnavailable(raw, false);
    }

    /** 平台自身网关出错/未开放/不可达时，不归咎北大法宝，但同样带 {@link #VENDOR_UNAVAILABLE_MARKER} 触发未核实护栏。 */
    static String platformUnavailable(String raw) {
        return sourceUnavailable(raw, true);
    }

    private static String sourceUnavailable(String raw, boolean platformError) {
        String cleaned = stripRetryPrompt(raw);
        String reason = cleaned.length() > 300 ? cleaned.substring(0, 300) + "…" : cleaned;
        String zhSubject = platformError ? "平台法规检索服务暂时不可用" : "北大法宝法源暂时不可用";
        String enSubject = platformError ? "The platform statute lookup service is temporarily unavailable"
                : "The PKULaw legal source is temporarily unavailable";
        String zhChannel = platformError ? "走同一通道，本轮已下线" : "同源，本轮已下线";
        String enChannel = platformError ? "use the same service and are disabled for this run"
                : "share the same source and are disabled for this run";
        return com.checkba.service.LangText.of(
                "Error: " + VENDOR_UNAVAILABLE_MARKER + " " + zhSubject + "（" + reason + "）。"
                        + "不要重试其他法宝工具（law_search / get_law_article / law_recognition / case_search " + zhChannel + "）。"
                        + "本轮最多再用 search_web / browse_url 共 2 次查找条文（系统强制，超出不执行），结果只能作为线索，"
                        + "优先国家法律法规数据库 flk.npc.gov.cn 原文；之后直接根据已有资料回答。"
                        + "可以凭法律知识给出条文内容与结论，但凡没有从权威来源取得原文的，须逐条标注「未核实」（用户文件里写着的，注明文件即可，不标），不得当作原文引用，也不得声称已核实。",
                "Error: " + VENDOR_UNAVAILABLE_MARKER + " " + enSubject + " (" + reason + "). "
                        + "Do not retry other PKULaw tools (law_search / get_law_article / law_recognition / case_search " + enChannel + "). "
                        + "You may use search_web / browse_url at most 2 more times in total to look for the text (enforced; further calls are not executed); "
                        + "treat results as leads only and prefer the original text on the National Laws and Regulations Database flk.npc.gov.cn. "
                        + "Then answer with what you have; you may give statute content and conclusions from legal knowledge, but mark every statute text "
                        + "not retrieved from an authoritative source as \"unverified\" (what stands in the user's files is not marked; name the file), never present it as a verbatim quotation and never claim it was verified.");
    }

    private static String stripRetryPrompt(String raw) {
        if (raw == null) return "";
        String s = RETRY_LATER_ZH.matcher(raw).replaceAll("");
        s = RETRY_LATER_EN.matcher(s).replaceAll("").strip();
        return s.isEmpty() ? raw.strip() : s;
    }

    /**
     * 余额用完、没登录、登录失效：没查到法条，和法源不可用同样要标「未核实」。
     * 刻意不带 Error 前缀：账户动作不计入连续失败纠正。
     */
    public static String accountBlocked(String message) {
        return com.checkba.service.LangText.of(
                VENDOR_UNAVAILABLE_MARKER + " " + message + "。本次没有查到任何法条或案例，本轮不要再调用北大法宝工具，请基于已有信息继续完成任务。"
                        + "凡没有从权威来源取得原文的条文，须逐条标注「未核实」（用户文件里写着的，注明文件即可，不标），不得当作原文引用，也不得声称已核实。",
                VENDOR_UNAVAILABLE_MARKER + " " + message + ". No statute or case was retrieved. Do not call PKULaw tools again in this run; continue using the available information. "
                        + "Mark every statute text not retrieved from an authoritative source as \"unverified\" (what stands in the user's files is not marked; name the file), never present it as a verbatim quotation and never claim it was verified.");
    }

    /**
     * 北大法宝积分用完但上游没有打 MCP {@code isError} 标记时的正文识别（如 {@code 900001 积分不足…}）。
     * 仅识别短错误正文，排除正常法条/案例正文里的金额（900001元）或案情词（会员积分不足）。
     */
    public static boolean isPkulawCreditsExhausted(String out) {
        if (out == null) return false;
        String t = out.strip();
        if (t.isEmpty() || t.length() > 600) return false;
        if (PKULAW_900001_JSON.matcher(t).find()) return true;
        if (PKULAW_900001_CODE.matcher(t).find() && PKULAW_POINTS_HINT.matcher(t).find()) return true;
        if (PKULAW_BRAND.matcher(t).find() && PKULAW_EXHAUSTED_PHRASE.matcher(t).find()) return true;
        return PKULAW_LEADING_EXHAUSTED.matcher(t).find();
    }

    private static boolean isVendorError(String out) {
        if (out == null) {
            return false;
        }
        String t = out.stripLeading();
        if (t.contains("validation error for call[")) {
            return false;
        }
        // 直连 MCP（StreamableHttpMcpProvider）的 HTTP 报错、连不上、空响应与响应超限，同样是法源不可用（dev-board#3050）
        return t.startsWith("Error from MCP server") || t.startsWith("Error calling MCP server")
                || t.startsWith("Error calling MCP tool") || t.startsWith("Error: empty MCP response")
                || t.startsWith("Error: MCP response exceeds size limit") || t.contains("Unknown tool")
                || t.contains("MCP server has no credential")
                || isPkulawCreditsExhausted(t);
    }

    /**
     * 没连账户时不把法宝检索下发给模型（dev-board#750）。{@code read_document} 读的是项目里
     * 已有的文件、全程不出网，绝不能跟着一起藏——那会让模型以为它连文件都读不了。
     */
    @Override
    public java.util.Set<String> currentlyUnusableTools() {
        if (externalServiceAvailability != null
                && !externalServiceAvailability.usable(
                        com.checkba.service.platform.ExternalServiceProvider.PKULAW)) {
            return PKULAW_TOOLS;
        }
        return java.util.Set.of();
    }

    // --- File Operations ---

    /**
     * 读取项目文件正文。
     *
     * <p><b>只登记不下发</b>（dev-board#1065，审计 T-05）：它与 {@code extract_file_text} 是同一个抽取器的
     * 两个入口，两份几乎同义的描述摆在模型面前，选哪个近乎随机。唯一的实质差异——纯文本的
     * 「UTF-8 严格解码、失败回退 GBK」——已并进 {@link com.checkba.service.file.ProjectFileTextExtractor}，
     * 两个入口逐字同一份正文（{@code GbkPlainTextParityTest} 钉住）。方法本身保留：上下文组装
     *（附件与活跃文档注入）、run_python 的 default_api 与老会话的 XML 兜底都还在调它。
     *
     * <p>全部格式走 {@link com.checkba.service.file.ProjectFileTextExtractor}：纯文本按字节解码，
     * 图片直接云端 OCR，<b>PDF 先抽文字层、抽不出（扫描件）才 OCR</b>，其余（docx/xlsx/pptx/doc 等
     * Office 格式）Tika。
     *
     * <p>Office 那条曾经不存在：docx 两个白名单都不在，恒定落进
     * {@code FileContentExtractorService.extractText} 的 else 分支返回空串——
     * 而空串会被 {@code ToolExecutionResultMessage.from} 的 ensureNotBlank 抛出来掀翻整轮
     * （用户看到「Callback Error: text cannot be null or blank」），
     * 同时 Active Document 注入的正文也恒为空，模型转头自己再调一次本工具。
     *
     * <p>PDF 那条在 dev-board#800 之前是<b>无条件逐页 150DPI 渲染 + 云端 OCR、只看前 20 页</b>：
     * 带文字层的合同与裁判文书本来毫秒级就能读，却每轮都要等完整 OCR、每轮按页扣 Credits，
     * 而且同一份 PDF 走 {@code extract_file_text} 得到的正文与账单完全不同。现在三条入口同一口径。
     *
     * <p>音频（mp3/m4a/wav…）在 dev-board#814 之前落进 Tika 抽出空串，于是回的是下面那句
     * 指向 OCR 与 extract_file_text 的 Warning——对音频三条建议没有一条成立。现在走抽取器的
     * 音频分支：已转写的直接返回转写稿，没转写的回一句「先转写、右键『转写音频』」。
     *
     * <p>抽不出正文时<b>绝不返回空白</b>，而是给一句可行动的说明（口径抄 extract_file_text）；
     * OCR 失败一律 {@code Error:} 开头并带上底层原因——此前它以「[System: OCR 识别失败…]」形态
     * 返回，非空且无 Error 前缀，会被当成正文原样注进上下文。
     */
    public String read_document(String fileId) {
        log.info("Tool: read_document called for fileId={}", fileId);
        try {
            Long fId = Long.parseLong(fileId);
            ProjectFile file = projectFileService.getFile(fId);
            if (file == null) return "Error: File not found.";
            if (ToolFileGuard.rejectIfCannotRead(file, fileAccess) != null) {
                // 与 getFile 查不到时同一句（见下面的 catch）
                throw new IllegalArgumentException(com.checkba.service.LangText.of("文件不存在: ", "File not found: ") + fId);
            }

            String name = file.getName();
            String result;
            try {
                result = textExtractor.extractText(file);
            } catch (com.checkba.service.file.ProjectFileTextExtractor
                    .AudioNotTranscribedException e) {
                // 音频没有转写稿不是错误，文件本身好好的（dev-board#814）。用 Warning:
                // 而不是 Error:，两者都会被 ContextAssembler 的失败回执守卫认出来、
                // 不进 <file> 的 CDATA，但对模型（以及过程卡里的用户）语气不同。
                return "Warning: " + e.getMessage();
            } catch (com.checkba.service.file.ProjectFileTextExtractor.OcrConsentRequiredException e) {
                return "Warning: " + e.getMessage();
            } catch (com.checkba.service.file.ProjectFileTextExtractor.OcrFailedException e) {
                return "Error: " + e.getMessage();
            }

            if (!StringUtils.hasText(result)) {
                return "Warning: no text extracted from '" + name + "' — the file may be empty, or an image "
                        + "whose OCR recognised nothing (images and scanned PDFs are OCR'd automatically here); "
                        + "you can also try extract_file_text with its database file ID.";
            }
            // 上限与 extract_file_text 同源：不截断的话，一份几 MB 的合同会变成一条几十万
            // 字符的工具结果，下一轮必然上下文超限，且它落在 compactor 尾区剪不掉 = 整轮死
            return ToolFileGuard.capToolText(name, fId, result);

        } catch (Exception e) {
            log.error("Failed to read document {}", fileId, e);
            return "Error reading document: " + e.getMessage();
        }
    }

    // --- PKULaw MCP Integration（服务器名对应配置 mcp.servers[].name）---

    @ToolMeta(displayName = "检索法规", category = "legal", access = ToolMeta.Access.READ)
    @Tool("用北大法宝检索法律法规，返回相关条文或法规列表。mode=semantic（缺省）按 query 语义检索；mode=keyword 按 title/fulltext 关键词找法规。\n"
            + "已知法规名和条号用 get_law_article；中国大陆以外的法域用 search_web。")
    public String law_search(
            @P(value = "法律问题或关键词，自然语言；semantic 必填", required = false) String query,
            @P(value = "semantic（缺省）/ keyword", required = false) String mode,
            @P(value = "法规名关键词如「公司法」，keyword 用", required = false) String title,
            @P(value = "法规正文关键词，keyword 用", required = false) String fulltext) {
        String m = mode == null ? "semantic" : mode.trim().toLowerCase(java.util.Locale.ROOT);
        if (m.isEmpty()) m = "semantic";
        if ("keyword".equals(m)) {
            log.info("Tool: law_search (keyword) called for title='{}', fulltext='{}'", LogSafe.chars(title), LogSafe.chars(fulltext));
            Map<String, Object> args = new HashMap<>();
            // 模型常把关键词放进 query：title / fulltext 都没给时，query 当法规名关键词
            String t = StringUtils.hasText(title) ? title : (StringUtils.hasText(fulltext) ? null : query);
            if (StringUtils.hasText(t)) args.put("title", t.trim());
            if (StringUtils.hasText(fulltext)) args.put("fulltext", fulltext.trim());
            if (args.isEmpty()) {
                return "Error: title or fulltext is required.";
            }
            return callPkulaw("pkulaw-keyword", "get_law_list", args);
        }
        if (!"semantic".equals(m)) {
            return "Error: mode 须为 semantic 或 keyword。";
        }
        log.info("Tool: law_search (semantic) called for query='{}'", LogSafe.chars(query));
        // 先校验再解引用：query 缺省时 Map.of("query", query) 会直接抛 NPE（getMessage()==null），
        // 被 ToolRegistry 的通用异常处理兜成一句不可行动的 "Error executing tool: null"——
        // 模型不知道到底缺了哪个参数。同款问题与修法见 get_law_article/law_recognition（审计条目）。
        if (!StringUtils.hasText(query)) {
            return "Error: query is required.";
        }
        // 北大法宝 pkulaw-semantic 的 search_article 工具入参字段名为 text（与 law_recognition、
        // search_case 同口径）；传 query 会触发上游 FastMCP/Pydantic 校验错误：
        // "1 validation error for call[search_article] text Missing required argument"。
        return callPkulaw("pkulaw-semantic", "search_article", Map.of("text", query.trim()));
    }

    /** 语义检索的便捷重载（非工具入口）。 */
    public String law_search(String query) {
        return law_search(query, null, null, null);
    }

    @ToolMeta(displayName = "检索司法案例", category = "legal")
    @Tool("Search PRC judicial cases by facts, legal issue or case number using the existing PKULaw case database. "
            + "Returns source records, which may be excerpts or candidate matches; check the actual source before citing. "
            + "For administrative penalties or other jurisdictions use search_web and browse_url against the issuing authority.")
    public String case_search(@P("案例事实、法律问题或案号 / Case facts, legal issue or case number") String query) {
        if (!StringUtils.hasText(query)) {
            return com.checkba.service.LangText.of(
                    "Error: 请输入案例检索内容（query）。", "Error: query is required for case search.");
        }
        return callPkulaw("pkulaw-case-semantic", "search_case", Map.of("text", query.trim()));
    }

    @ToolMeta(displayName = "法条识别与溯源", category = "legal")
    @Tool("Identify law names and articles from text and trace their source.")
    public String law_recognition(@P("要识别其中法规名称与条文号的原文") String text) {
        // text.length() 曾经排在校验之前：text 缺省时这里直接 NPE，比下面的 Map.of 更早触发。
        if (!StringUtils.hasText(text)) {
            return "Error: text is required.";
        }
        log.info("Tool: law_recognition called for text length={}", text.length());
        return callPkulaw("pkulaw-recognition", "law_recognition", Map.of("text", text));
    }

    @ToolMeta(displayName = "查询法条", category = "legal")
    @Tool("按法规全称和条号取一条法律条文的完整内容。\n"
            + "何时用：已有 law_search 结果里的法规名和条号，或用户点名某一条；不知道哪条先用 law_search。")
    public String get_law_article(
            @P("法规全称（如「中华人民共和国民法典」），可取自 law_search 的结果") String title,
            @P("条文号（如「第五百七十七条」或「577」）") String number) {
        log.info("Tool: get_law_article called for title='{}', number='{}'", LogSafe.chars(title), LogSafe.chars(number));
        // 模型常见的调用形状：只给 title 漏给 number（工具描述没标两者都必填）。ToolRegistry.bindArguments
        // 对缺省的非基本类型参数绑 null，Map.of("title", title, "number", null) 直接抛
        // NullPointerException（getMessage()==null），外层只会看到 "Error executing tool: null"——
        // 与 qichacha_query/tushare_query 同款先校验再用的口径对齐，缺哪个就点名哪个。
        if (!StringUtils.hasText(title)) {
            return "Error: title is required.";
        }
        if (!StringUtils.hasText(number)) {
            return "Error: number is required.";
        }
        return callPkulaw("pkulaw-semantic", "get_article", Map.of("title", title, "number", number));
    }

    /**
     * 法宝检索的双档分发，分发本身在
     * {@link com.checkba.service.legal.PkulawChannel}（依据窗格与本工具共用，dev-board#395）。
     *
     * <p>账户错误保留机器分类，由 ToolRegistry 通知前端登录或充值，再回喂跳过说明。
     * 网关 5xx、超时、不可达与上游不可用统一走 {@link #vendorUnavailable}，带 {@link #VENDOR_UNAVAILABLE_MARKER}，
     * 触发本轮停用法宝工具与「未核实」收尾护栏（dev-board#3047）。
     * 其余非上游故障（如用户预算上限、请求不合法）返回跳过说明，让模型基于已有信息继续（licensing-billing 地雷 27）。
     */
    private String callPkulaw(String server, String tool, Map<String, Object> args) {
        try {
            String out = pkulawChannel.callTool(server, tool, args);
            if (isVendorError(out)) {
                log.warn("法宝上游失败 server={} tool={}: {}", server, tool, LogSafe.chars(out));
                return vendorUnavailable(out);
            }
            return out;
        } catch (com.checkba.service.ai.mcp.PluginMcpException e) {
            // 用户自连的法宝 MCP（BYOK）失败与平台上游失败同样处置：带标记进入法源不可用态（dev-board#3050）。
            // 参数不合 schema 是模型能自己改正的错误，原样抛回，与上游「参数校验错误除外」同口径。
            if ("invalid_arguments".equals(e.code())) {
                throw e;
            }
            log.warn("用户自连法宝 MCP 失败 server={} tool={} code={}: {}", server, tool, e.code(), LogSafe.chars(e.getMessage()));
            String detail = StringUtils.hasText(e.getMessage()) ? e.getMessage() : e.code();
            return vendorUnavailable(detail);
        } catch (com.checkba.service.platform.GatewayException e) {
            switch (e.getKind()) {
                case NOT_CONNECTED, UNAUTHORIZED, NO_CREDITS -> throw e;
                case UPSTREAM_FAILED -> {
                    log.warn("平台法规检索上游不可用 kind={}: {}", e.getKind(), LogSafe.chars(e.getMessage()));
                    String detail = StringUtils.hasText(e.getMessage()) ? e.getMessage() : e.getKind().name();
                    return vendorUnavailable(detail);
                }
                case GATEWAY_UNREACHABLE, MALFORMED, SERVICE_DISABLED -> {
                    log.warn("平台法规检索服务不可用 kind={}: {}", e.getKind(), LogSafe.chars(e.getMessage()));
                    String detail = StringUtils.hasText(e.getMessage()) ? e.getMessage() : e.getKind().name();
                    return platformUnavailable(detail);
                }
                case BUDGET_EXCEEDED -> {
                    // 到了用户设的花费上限：仍是软跳过（同下方前缀，白名单认它），另写明原因并带上限标记（dev-board#3050）
                    log.warn("平台法规检索已到花费上限: {}", LogSafe.chars(e.getMessage()));
                    String detail = (e.getMessage() == null ? "" : e.getMessage()) + e.userHint();
                    return com.checkba.service.LangText.of(
                            "法规检索本次不可用：" + detail + " 已到您设的花费上限，这次没有去查。请基于已有信息继续完成任务；"
                                    + "回答里引用的、本轮没有去查的条文标「未核实」，并说明是因为到了花费上限没有去查，不要说成查过没查到。"
                                    + SPENDING_CAP_MARKER,
                            "Statute lookup is unavailable this time: " + detail + " Your spending limit was reached, so this "
                                    + "was not looked up. Continue using the available information; mark cited articles that were not "
                                    + "looked up as \"unverified\" and say the spending limit was reached, not that they were looked up "
                                    + "and not found. " + SPENDING_CAP_MARKER);
                }
                default -> { }
            }
            log.warn("平台法规检索失败 kind={}: {}", e.getKind(), LogSafe.chars(e.getMessage()));
            // 刻意不带 Error / 错误 前缀（dev-board#1065 T-11 裁决）：这是「跳过法规检索、继续干活」的
            // 软失败，判成失败会让连续失败纠正回路催模型换思路，而正确的下一步正是照常把任务做完。
            // ToolFailureClassificationTest 的源码扫描把这一处列在白名单里，改文案时同步那里。
            String detail = (e.getMessage() == null ? "" : e.getMessage()) + e.userHint();
            return com.checkba.service.LangText.of(
                    "法规检索本次不可用：" + detail + " 本次已跳过法规检索，请基于已有信息继续完成任务。",
                    "Statute lookup is unavailable this time: " + detail
                            + " Statute lookup was skipped. Continue using the available information.");
        }
    }
}
