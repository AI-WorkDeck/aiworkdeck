// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.util.LogSafe;
import com.checkba.service.LangText;
import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.review.ContractStructureAudit.Paragraph;
import com.checkba.service.ai.subagent.SubAgentResult;
import com.checkba.service.ai.subagent.SubAgentService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Pattern;

/**
 * 长文档逐段全文审查（dev-board#1902）：把当前打开的文档从编辑器读完，按条款切成若干块，每块交给一个子 Agent
 * 审（正文直接放进任务里，子 Agent 不用自己读、不会撞 token 预算），再汇总成问题清单 + 全文术语表 + 覆盖记录。
 *
 * <p>为什么要有它：0.92.0 真机审约 300 页合同时，上下文只装得下前 4.5 万字，模型派的单个子 Agent 读到一半撞了
 * 预算，退回「抽样 + 定向检索」，漏掉「授权方 / 许可方」不一致却宣称「术语前后一致」。这里保证每一段都进且只进
 * 一块；某块审不成就在覆盖记录里写明哪几段没审，并明说不得给全文结论（收尾闸 {@code ReviewCoverageGate} 据此放行）。
 *
 * <p>术语表是确定性的：子 Agent 报出的称谓 / 定义术语，按全文逐段计数并标出是否有定义处，
 * 「只在两段出现、从未定义」的称谓一眼可见，不靠模型跨块记忆。
 */
@Component
@Slf4j
public class DocumentFullReviewTools implements AgentToolComponent {

    public static final String TOOL_NAME = "doc_review_full_text";
    /** 每块正文的字符上限：子 Agent 预算 12 万字符，留足系统提示与输出。 */
    static final int CHUNK_CHARS = 12_000;
    /** 过了这个比例遇到条款标题就断块，不把一条拦腰切开。 */
    private static final double SOFT_BREAK = 0.6;
    /** 一次最多派多少块（≈48 万字）；更长的文档只审前这么多块并如实报覆盖不全。 */
    static final int MAX_CHUNKS = 40;
    /** 与子 Agent 线程池同档（SubAgentProperties.maxParallel 缺省 3）。 */
    private static final int PARALLEL = 3;
    private static final int MAX_TERMS = 80;
    private static final int MAX_ISSUES = 300;
    private static final int SAMPLE_PARAGRAPHS = 8;
    private static final int MAX_RAW_NOTES = 3000;
    /** 子 Agent 只给一个只读工具：要看块外的上下文时按段号取一段（空清单 = 全部工具，不能传空）。 */
    private static final List<String> CHUNK_SCOPE = List.of("doc_get_paragraph");
    private static final Pattern HEADING = Pattern.compile(
            "^\\s*(?:第[0-9０-９一二三四五六七八九十百千零〇两]+[条條章节節部分]|(?:Article|Section|Clause|ARTICLE|SECTION|CLAUSE)\\s+\\d)");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final EditorBridgeService editorBridgeService;
    private final SubAgentService subAgentService;

    // @Lazy：与 SubAgentTools 同一个启动环（ToolRegistry ← 工具组件 → SubAgentService → ToolRegistry）
    public DocumentFullReviewTools(EditorBridgeService editorBridgeService, @Lazy SubAgentService subAgentService) {
        this.editorBridgeService = editorBridgeService;
        this.subAgentService = subAgentService;
    }

    @ToolMeta(displayName = "逐段全文审查", category = "document")
    @Tool("【看·长文档全文审查】按条款切块、并行逐段审完当前文档，汇总问题、全文术语表与覆盖记录。\n"
            + "做法：读完全文后按条款切块，每块交给一个子审查员；返回每块的问题（带段号）、全文术语 / 主体称谓表（逐段计数、是否有定义）、覆盖记录。\n"
            + "何时用：用户要「全文审查 / 通篇审查 / 逐条审查」而正文太长、上下文只装下了一部分时（会看到「本轮仅提供活跃文档前 N 个字符」）；"
            + "不要用抽样或定向检索代替。短文档直接读即可。\n"
            + "覆盖记录 coverage.complete=false 时，只能就已审部分下结论，必须告诉用户哪些段没审，不得说「全文前后一致」「未发现其他问题」。"
            + "术语表里出现次数很少、没有定义的称谓（如别处都叫「许可方」，两段写成「授权方」）要逐个核实。")
    public String doc_review_full_text(
            @P("审查要点：立场（中立 / 代哪一方）、重点（术语、金额、期限、违约责任……）、用户特别交代的事；会原样交给每一块的审查员") String focus
    ) {
        log.info("Tool: doc_review_full_text called");
        if (SubAgentService.inSubAgent()) {
            return "Error: " + LangText.of("子任务里不能再发起逐段全文审查", "doc_review_full_text is not available inside a sub-agent");
        }
        String brief = focus == null || focus.isBlank()
                ? LangText.of("全面审查：法律风险、内部矛盾、术语与主体称谓、金额 / 期限 / 比例、交叉引用", "General review: legal risk, internal contradictions, terms and party names, amounts / deadlines / ratios, cross-references")
                : focus.trim();
        DocumentAuditTools.ParagraphRead read = DocumentAuditTools.readParagraphs(
                editorBridgeService::executeEditorCommand, DocumentAuditTools.MAX_PAGES);
        if (read.error() != null && read.paragraphs().isEmpty()) {
            return "Error: " + read.error();
        }
        List<Paragraph> paragraphs = read.paragraphs();
        List<String> texts = paragraphs.stream().map(Paragraph::text).toList();
        List<List<Integer>> chunks = chunk(texts);
        List<List<Integer>> sent = chunks.size() > MAX_CHUNKS ? chunks.subList(0, MAX_CHUNKS) : chunks;

        ToolContext ctx = ToolContextHolder.get();
        List<ChunkOutcome> outcomes = runChunks(sent, paragraphs, brief, ctx);
        return render(paragraphs, read, chunks, outcomes).toString();
    }

    /** 一块的结果：成功时 parsed 或 raw 至少一个非空；失败时 error 非空。 */
    record ChunkOutcome(int chunk, int firstParagraph, int lastParagraph, JsonNode parsed, String raw, String error) {}

    private List<ChunkOutcome> runChunks(List<List<Integer>> chunks, List<Paragraph> paragraphs, String brief, ToolContext ctx) {
        int total = chunks.size();
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(PARALLEL, Math.max(1, total)), r -> {
            Thread t = new Thread(r, "full-review-chunk");
            t.setDaemon(true);
            return t;
        });
        try {
            List<Future<ChunkOutcome>> futures = new ArrayList<>();
            for (int i = 0; i < total; i++) {
                int idx = i;
                futures.add(pool.submit(() -> reviewChunk(idx, total, chunks.get(idx), paragraphs, brief, ctx)));
            }
            List<ChunkOutcome> out = new ArrayList<>();
            for (int i = 0; i < total; i++) {
                List<Integer> c = chunks.get(i);
                int first = paragraphs.get(c.get(0)).index();
                int last = paragraphs.get(c.get(c.size() - 1)).index();
                try {
                    out.add(futures.get(i).get());
                } catch (Exception e) {
                    out.add(new ChunkOutcome(i + 1, first, last, null, null, String.valueOf(e.getMessage())));
                }
            }
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    private ChunkOutcome reviewChunk(int i, int total, List<Integer> members, List<Paragraph> paragraphs, String brief,
                                     ToolContext ctx) {
        int first = paragraphs.get(members.get(0)).index();
        int last = paragraphs.get(members.get(members.size() - 1)).index();
        StringBuilder body = new StringBuilder();
        for (int m : members) {
            Paragraph p = paragraphs.get(m);
            if (p.text() == null || p.text().isBlank()) continue;
            body.append('[').append(p.index()).append("] ").append(p.text().replace('\n', ' ')).append('\n');
        }
        String task = LangText.of(
                "你是一份长文档的分段审查员。整份文档已切成 " + total + " 块，由不同审查员并行逐段审完；你负责第 " + (i + 1) + "/" + total
                        + " 块（段 " + first + "–" + last + "），只审本块，不要评论没给你的部分，也不要说全文如何。\n"
                        + "审查要点：" + brief + "\n\n"
                        + "逐段读完下面的正文（每行开头的 [数字] 是段号）。只输出一个 JSON 对象，不要别的文字：\n"
                        + "{\"issues\":[{\"paragraph\":段号,\"quote\":\"原文片段\",\"problem\":\"问题\",\"suggestion\":\"修改建议\"}],"
                        + "\"terms\":[\"本块用到的定义术语与主体称谓，原样照抄，如 许可方、被许可方\"],"
                        + "\"definitions\":[{\"term\":\"本块里下了定义的术语\",\"paragraph\":段号}]}\n"
                        + "没有问题时 issues 为空数组。terms 必须列全：同一主体的不同叫法要分别列出。\n\n正文：\n",
                "You are one reviewer of a long document. It has been split into " + total + " chunks reviewed in parallel; you review chunk "
                        + (i + 1) + "/" + total + " (paragraphs " + first + "-" + last + ") only. Do not comment on parts you were not given "
                        + "or on the document as a whole.\nReview focus: " + brief + "\n\n"
                        + "Read every paragraph below ([n] at the start of a line is the paragraph number). Output one JSON object and nothing else:\n"
                        + "{\"issues\":[{\"paragraph\":n,\"quote\":\"original text\",\"problem\":\"...\",\"suggestion\":\"...\"}],"
                        + "\"terms\":[\"every defined term and party designation used in this chunk, verbatim\"],"
                        + "\"definitions\":[{\"term\":\"a term defined in this chunk\",\"paragraph\":n}]}\n"
                        + "Use an empty issues array when there are none. List terms exhaustively, including every variant name for the same party.\n\nText:\n")
                + body;
        String expected = LangText.of("只输出上面格式的 JSON 对象", "Only the JSON object in the format above");
        String error = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            if (ctx != null && ctx.isCancelled()) {
                return new ChunkOutcome(i + 1, first, last, null, null, "cancelled");
            }
            SubAgentResult r = subAgentService.dispatch(task, expected, CHUNK_SCOPE, ctx);
            if (r != null && r.success() && r.result() != null && !r.result().isBlank()) {
                JsonNode parsed = parseJsonObject(r.result());
                return new ChunkOutcome(i + 1, first, last, parsed, parsed == null ? head(r.result(), MAX_RAW_NOTES) : null, null);
            }
            error = r == null ? "no result" : (r.error() == null || r.error().isBlank() ? "empty result" : r.error());
            log.warn("doc_review_full_text chunk {}/{} attempt {} failed: {}", i + 1, total, attempt + 1, LogSafe.chars(error));
            // A lost answer (502) may already have been charged; asking again could charge twice
            if (com.checkba.service.ai.LlmErrorClassifier.isMaybeProcessed(error)) break;
            // 网站网关单次分块失败或空回不自动重派第二次付费请求（dev-board#3172），失败块照常落入 coverage.failed
            if (r != null && r.websiteGateway()) break;
        }
        return new ChunkOutcome(i + 1, first, last, null, null, error);
    }

    private static ObjectNode render(List<Paragraph> paragraphs, DocumentAuditTools.ParagraphRead read,
                                     List<List<Integer>> chunks, List<ChunkOutcome> outcomes) {
        ObjectNode root = JSON.createObjectNode();
        ObjectNode cov = root.putObject("coverage");
        ArrayNode failed = JSON.createArrayNode();
        int reviewed = 0;
        for (ChunkOutcome o : outcomes) {
            if (o.error() == null) {
                reviewed++;
            } else {
                ObjectNode f = failed.addObject();
                f.put("chunk", o.chunk());
                f.put("paragraphs", o.firstParagraph() + "-" + o.lastParagraph());
                f.put("error", head(o.error(), 200));
            }
        }
        int lastIndex = paragraphs.get(paragraphs.size() - 1).index();
        List<String> gaps = new ArrayList<>();
        if (!read.complete()) {
            gaps.add(LangText.of("编辑器只读到第 " + lastIndex + " 段，之后的正文没有读到", "the editor returned paragraphs up to " + lastIndex + " only"));
        }
        if (chunks.size() > outcomes.size()) {
            int from = paragraphs.get(chunks.get(outcomes.size()).get(0)).index();
            gaps.add(LangText.of("文档超过 " + MAX_CHUNKS + " 块，第 " + from + "–" + lastIndex + " 段未送审",
                    "the document exceeds " + MAX_CHUNKS + " chunks; paragraphs " + from + "-" + lastIndex + " were not reviewed"));
        }
        boolean complete = read.complete() && failed.isEmpty() && chunks.size() == outcomes.size();
        cov.put("complete", complete);
        cov.put("paragraphs", paragraphs.size());
        cov.put("chunks", chunks.size());
        cov.put("reviewedChunks", reviewed);
        cov.set("failed", failed);
        for (int i = 0; i < failed.size(); i++) {
            gaps.add(LangText.of("第 " + failed.get(i).path("paragraphs").asText() + " 段审查失败",
                    "paragraphs " + failed.get(i).path("paragraphs").asText() + " failed"));
        }
        cov.put("statement", complete
                ? LangText.of("已逐段审完全文：共 " + paragraphs.size() + " 段，" + chunks.size() + " 块全部完成。",
                        "Every paragraph was reviewed: " + paragraphs.size() + " paragraphs in " + chunks.size() + " chunks, all completed.")
                : LangText.of("覆盖不全：" + String.join("；", gaps) + "。不得对全文作出「前后一致」「未发现其他问题」等整体结论；"
                                + "只能就已审部分下结论，并告诉用户哪些段没有审（可再调用一次补审）。",
                        "Coverage is incomplete: " + String.join("; ", gaps) + ". You must not state document-wide conclusions such as "
                                + "\"consistent throughout\" or \"no other issues\"; conclude only on the reviewed parts and tell the user which paragraphs were not reviewed (call again to retry)."));

        ArrayNode issues = root.putArray("issues");
        ArrayNode notes = root.putArray("unstructuredNotes");
        Set<String> terms = new LinkedHashSet<>();
        Set<String> definedBySubAgent = new LinkedHashSet<>();
        for (ChunkOutcome o : outcomes) {
            if (o.parsed() != null) {
                for (JsonNode is : o.parsed().path("issues")) {
                    if (issues.size() >= MAX_ISSUES) break;
                    if (!is.isObject()) continue;
                    ObjectNode copy = ((ObjectNode) is).deepCopy();
                    copy.put("chunk", o.chunk());
                    issues.add(copy);
                }
                for (JsonNode t : o.parsed().path("terms")) addTerm(terms, t.asText(""));
                for (JsonNode d : o.parsed().path("definitions")) {
                    String t = d.path("term").asText("").trim();
                    if (!t.isEmpty()) {
                        addTerm(terms, t);
                        definedBySubAgent.add(t);
                    }
                }
            } else if (o.raw() != null) {
                ObjectNode n = notes.addObject();
                n.put("chunk", o.chunk());
                n.put("text", o.raw());
            }
        }
        root.set("terms", termIndex(terms, definedBySubAgent, paragraphs));
        return root;
    }

    private static void addTerm(Set<String> terms, String raw) {
        String t = raw == null ? "" : raw.trim().replaceAll("^[「“\"'『]+|[」”\"'』]+$", "");
        if (!t.isEmpty() && t.length() <= 30 && terms.size() < MAX_TERMS) terms.add(t);
    }

    /** 每个术语按全文逐段计数（确定性），少见的排前面：「只出现两次、没有定义」的称谓最该核实。 */
    private static ArrayNode termIndex(Set<String> terms, Set<String> definedBySubAgent, List<Paragraph> paragraphs) {
        record Row(String term, List<Integer> hits, boolean defined) {}
        List<Row> rows = new ArrayList<>();
        for (String term : terms) {
            List<Integer> hits = new ArrayList<>();
            boolean defined = definedBySubAgent.contains(term);
            Pattern def = Pattern.compile("[「“\"『]" + Pattern.quote(term) + "[」”\"』]");
            for (Paragraph p : paragraphs) {
                String text = p.text();
                if (text == null || !text.contains(term)) continue;
                hits.add(p.index());
                if (!defined && def.matcher(text).find()) defined = true;
            }
            if (!hits.isEmpty()) rows.add(new Row(term, hits, defined));
        }
        rows.sort((a, b) -> Integer.compare(a.hits().size(), b.hits().size()));
        ArrayNode arr = JSON.createArrayNode();
        for (Row r : rows) {
            ObjectNode n = arr.addObject();
            n.put("term", r.term());
            n.put("paragraphCount", r.hits().size());
            n.put("defined", r.defined());
            ArrayNode sample = n.putArray("sampleParagraphs");
            r.hits().stream().limit(SAMPLE_PARAGRAPHS).forEach(sample::add);
        }
        return arr;
    }

    /**
     * 按条款切块：累计到 {@link #CHUNK_CHARS} 前收口；过了软上限遇到条款标题就提前断，不把一条拦腰切开；
     * 超长的单段独占一块。返回每块包含的段落下标（指 paragraphs 列表下标），每段恰好在一块里。
     */
    static List<List<Integer>> chunk(List<String> texts) {
        List<List<Integer>> chunks = new ArrayList<>();
        List<Integer> cur = new ArrayList<>();
        int size = 0;
        for (int i = 0; i < texts.size(); i++) {
            String t = texts.get(i) == null ? "" : texts.get(i);
            int len = t.length() + 8;
            boolean heading = HEADING.matcher(t).find();
            if (!cur.isEmpty() && (size + len > CHUNK_CHARS || (heading && size >= CHUNK_CHARS * SOFT_BREAK))) {
                chunks.add(cur);
                cur = new ArrayList<>();
                size = 0;
            }
            cur.add(i);
            size += len;
        }
        if (!cur.isEmpty()) chunks.add(cur);
        return chunks;
    }

    /** 子 Agent 常把 JSON 包在 ```json 围栏里或前后带一句话：取第一个 { 到最后一个 }。 */
    static JsonNode parseJsonObject(String raw) {
        int s = raw.indexOf('{');
        int e = raw.lastIndexOf('}');
        if (s < 0 || e <= s) return null;
        try {
            JsonNode n = JSON.readTree(raw.substring(s, e + 1));
            return n != null && n.isObject() ? n : null;
        } catch (Exception ex) {
            return null;
        }
    }

    private static String head(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
