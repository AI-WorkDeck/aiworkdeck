// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.tools;

import com.checkba.service.ai.EditorBridgeService;
import com.checkba.service.ai.subagent.SubAgentResult;
import com.checkba.service.ai.subagent.SubAgentService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * doc_review_full_text（dev-board#1902）：约 300 条的长合同按条款切块、每块一个子 Agent、汇总；
 * 每一段都进且只进一块；有块没审成时覆盖记录如实写「不全」，不许给全文一致结论。
 */
class DocumentFullReviewToolsTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern PARA = Pattern.compile("^\\[(\\d+)] ", Pattern.MULTILINE);

    /** 0.92.0 QA 的合成长合同：300 条，每条一段标题两段正文；第 150、250 条把「许可方」写成未定义的「授权方」。 */
    static List<String> contract() {
        List<String> ps = new ArrayList<>();
        ps.add("软件许可与技术服务总协议");
        ps.add("「许可方」指甲方，「被许可方」指乙方。");
        for (int n = 1; n <= 300; n++) {
            ps.add("第" + n + "条 条款标题" + n);
            String party = n == 150 || n == 250 ? "授权方" : "许可方";
            ps.add(n + ".1 " + party + "应当按照本协议约定履行第" + n + "项义务，" + "相关期限、费用与交付标准以本条约定为准。".repeat(5));
            ps.add(n + ".2 被许可方应当配合，" + "双方另有书面约定的从其约定。".repeat(5));
        }
        return ps;
    }

    static EditorBridgeService bridge(List<String> ps) {
        EditorBridgeService bridge = Mockito.mock(EditorBridgeService.class);
        when(bridge.executeEditorCommand(eq("get_document_text"), any())).thenAnswer(inv -> {
            Map<?, ?> params = inv.getArgument(1);
            int start = (Integer) params.get("startParagraph");
            int max = (Integer) params.get("maxParagraphs");
            int end = Math.min(ps.size(), start + max);
            StringBuilder sb = new StringBuilder("{\"success\":true,\"paragraphs\":[");
            for (int i = start; i < end; i++) {
                if (i > start) sb.append(',');
                sb.append("{\"index\":").append(i).append(",\"text\":").append(JSON.writeValueAsString(ps.get(i))).append('}');
            }
            sb.append(']');
            if (end < ps.size()) sb.append(",\"truncated\":true,\"nextStartParagraph\":").append(end);
            return sb.append('}').toString();
        });
        return bridge;
    }

    /** 假子 Agent：照实报告本块用到的主体称谓；failChunk 那块一律失败（模拟撞预算）。 */
    static SubAgentService subAgents(List<String> tasks, int failChunk) {
        SubAgentService svc = Mockito.mock(SubAgentService.class);
        when(svc.dispatch(anyString(), anyString(), anyList(), any())).thenAnswer(inv -> {
            String task = inv.getArgument(0);
            synchronized (tasks) { tasks.add(task); }
            if (failChunk > 0 && task.contains("第 " + failChunk + "/")) {
                return SubAgentResult.failure("s", "sub-agent token budget exceeded (60000 tokens)", List.of(), 3);
            }
            List<String> terms = new ArrayList<>(List.of("许可方", "被许可方"));
            if (task.contains("授权方")) terms.add("授权方");
            return SubAgentResult.success("s", "```json\n{\"issues\":[],\"terms\":" + JSON.writeValueAsString(terms)
                    + ",\"definitions\":[]}\n```", List.of(), 1);
        });
        return svc;
    }

    private static TreeSet<Integer> paragraphsIn(List<String> tasks) {
        TreeSet<Integer> seen = new TreeSet<>();
        for (String t : tasks) {
            Matcher m = PARA.matcher(t);
            while (m.find()) assertTrue(seen.add(Integer.parseInt(m.group(1))), "段 " + m.group(1) + " 进了两块");
        }
        return seen;
    }

    @Test
    @DisplayName("300 条长合同：切成多块，每段都进且只进一块，块从条款标题起，覆盖完整")
    void everyParagraphIsReviewedExactlyOnce() throws Exception {
        List<String> ps = contract();
        List<String> tasks = Collections.synchronizedList(new ArrayList<>());
        String out = new DocumentFullReviewTools(bridge(ps), subAgents(tasks, 0)).doc_review_full_text("中立审查，重点看术语与金额");

        JsonNode r = JSON.readTree(out);
        JsonNode cov = r.path("coverage");
        assertTrue(cov.path("complete").asBoolean(), out);
        assertEquals(ps.size(), cov.path("paragraphs").asInt());
        int chunks = cov.path("chunks").asInt();
        assertTrue(chunks >= 8, "17 万字级别的正文必须切成多块：" + chunks);
        assertEquals(chunks, tasks.size(), "每块一个子任务");
        assertEquals(chunks, cov.path("reviewedChunks").asInt());

        TreeSet<Integer> seen = paragraphsIn(tasks);
        assertEquals(ps.size(), seen.size(), "全部段落都要送审");
        assertEquals(0, seen.first());
        assertEquals(ps.size() - 1, seen.last());
        // 除第一块外，每块的第一段都是条款标题（不把一条拦腰切开）
        for (String t : tasks) {
            Matcher m = PARA.matcher(t);
            assertTrue(m.find());
            int first = Integer.parseInt(m.group(1));
            if (first > 0) assertTrue(ps.get(first).startsWith("第"), "块从「" + ps.get(first) + "」起");
        }
        assertTrue(tasks.stream().allMatch(t -> t.contains("中立审查，重点看术语与金额")), "审查要点要进每一块");
    }

    @Test
    @DisplayName("术语表按全文确定性计数：「授权方」只出现在第 150、250 条两段，「许可方」遍布全文")
    void termIndexCountsAcrossTheWholeText() throws Exception {
        List<String> ps = contract();
        String out = new DocumentFullReviewTools(bridge(ps), subAgents(new ArrayList<>(), 0)).doc_review_full_text("全文审查");

        JsonNode terms = JSON.readTree(out).path("terms");
        JsonNode auth = null, lic = null;
        for (JsonNode t : terms) {
            if ("授权方".equals(t.path("term").asText())) auth = t;
            if ("许可方".equals(t.path("term").asText())) lic = t;
        }
        assertTrue(auth != null && lic != null, out);
        assertEquals(2, auth.path("paragraphCount").asInt(), auth.toString());
        assertEquals(List.of(ps.indexOf(ps.stream().filter(p -> p.startsWith("150.1")).findFirst().orElseThrow()),
                        ps.indexOf(ps.stream().filter(p -> p.startsWith("250.1")).findFirst().orElseThrow())),
                JSON.convertValue(auth.path("sampleParagraphs"), List.class));
        assertFalse(auth.path("defined").asBoolean(), "「授权方」从未定义");
        assertTrue(lic.path("defined").asBoolean(), "「许可方」在第 1 段有定义");
        assertTrue(lic.path("paragraphCount").asInt() > 290, lic.toString());
    }

    @Test
    @DisplayName("有一块审不成：重试一次仍失败 → 覆盖不全，写明未审段落范围，并禁止全文一致结论")
    void failedChunkMakesCoverageIncomplete() throws Exception {
        List<String> ps = contract();
        List<String> tasks = Collections.synchronizedList(new ArrayList<>());
        String out = new DocumentFullReviewTools(bridge(ps), subAgents(tasks, 3)).doc_review_full_text("全文审查");

        JsonNode cov = JSON.readTree(out).path("coverage");
        assertFalse(cov.path("complete").asBoolean(), out);
        assertEquals(1, cov.path("failed").size(), out);
        assertTrue(cov.path("failed").get(0).path("paragraphs").asText().matches("\\d+-\\d+"), out);
        assertEquals(cov.path("chunks").asInt() + 1, tasks.size(), "失败块重试一次");
        String statement = cov.path("statement").asText();
        assertTrue(statement.contains("不得") || statement.contains("must not"), statement);
    }

    @Test
    @DisplayName("回答丢了（502）的那一块可能已经扣费：不再问第二遍（dev-board#3198）")
    void aLostAnswerIsNotAskedAgain() throws Exception {
        SubAgentService svc = Mockito.mock(SubAgentService.class);
        List<String> tasks = Collections.synchronizedList(new ArrayList<>());
        when(svc.dispatch(anyString(), anyString(), anyList(), any())).thenAnswer(inv -> {
            tasks.add(inv.getArgument(0));
            return SubAgentResult.failure("s", "sub-agent failed: status code: 502; body: bad gateway", List.of(), 1);
        });
        String out = new DocumentFullReviewTools(bridge(contract()), svc).doc_review_full_text("全文审查");
        JsonNode cov = JSON.readTree(out).path("coverage");
        assertEquals(cov.path("chunks").asInt(), tasks.size(), out);
    }

    @Test
    @DisplayName("编辑器读不到正文 → Error，不派任何子 Agent")
    void unreadableDocumentDispatchesNothing() {
        EditorBridgeService bridge = Mockito.mock(EditorBridgeService.class);
        when(bridge.executeEditorCommand(eq("get_document_text"), any())).thenReturn("{\"error\":\"没有打开的文档\"}");
        List<String> tasks = new ArrayList<>();
        String out = new DocumentFullReviewTools(bridge, subAgents(tasks, 0)).doc_review_full_text("全文审查");
        assertTrue(out.startsWith("Error:"), out);
        assertTrue(tasks.isEmpty());
    }

    @Test
    @DisplayName("切块：短文一块；超长单段独占一块；软上限后遇到条款标题就断")
    void chunking() {
        assertEquals(1, DocumentFullReviewTools.chunk(List.of("第1条 a", "b", "第2条 c")).size());
        List<String> ps = new ArrayList<>();
        ps.add("x".repeat(DocumentFullReviewTools.CHUNK_CHARS + 10));
        ps.add("第1条 y");
        var chunks = DocumentFullReviewTools.chunk(ps);
        assertEquals(2, chunks.size());
        assertEquals(List.of(0), chunks.get(0));
        assertEquals(List.of(1), chunks.get(1));
    }

    @Test
    @DisplayName("dev-board#3172 Item 5：全文审查走网站网关时单块失败或空回只派 1 次并标在 coverage.failed；直连仍派 2 次")
    void websiteGatewayFailedChunkStopsAtOneDispatchWhileDirectKeepsTwoAttempts() throws Exception {
        List<String> ps = List.of("第一条 甲方义务。", "第二条 乙方义务。");

        // 1) Website gateway failure -> 1 dispatch only, coverage.complete=false and failed lists chunk 1
        var gwFailCalls = new java.util.concurrent.atomic.AtomicInteger();
        SubAgentService gwFail = Mockito.mock(SubAgentService.class);
        when(gwFail.dispatch(anyString(), anyString(), anyList(), any())).thenAnswer(inv -> {
            gwFailCalls.incrementAndGet();
            return SubAgentResult.failure("s1", "HTTP 503", List.of(), 0).withWebsiteGateway(true);
        });
        JsonNode gwOut = JSON.readTree(new DocumentFullReviewTools(bridge(ps), gwFail).doc_review_full_text("审查"));
        assertEquals(1, gwFailCalls.get(), "website gateway chunk failure must dispatch once only");
        assertFalse(gwOut.path("coverage").path("complete").asBoolean());
        assertEquals(1, gwOut.path("coverage").path("failed").size());

        // 2) Website gateway blank success -> 1 dispatch only
        var gwBlankCalls = new java.util.concurrent.atomic.AtomicInteger();
        SubAgentService gwBlank = Mockito.mock(SubAgentService.class);
        when(gwBlank.dispatch(anyString(), anyString(), anyList(), any())).thenAnswer(inv -> {
            gwBlankCalls.incrementAndGet();
            return SubAgentResult.success("s2", "   ", List.of(), 1).withWebsiteGateway(true);
        });
        JsonNode gwBlankOut = JSON.readTree(new DocumentFullReviewTools(bridge(ps), gwBlank).doc_review_full_text("审查"));
        assertEquals(1, gwBlankCalls.get(), "website gateway blank chunk must dispatch once only");
        assertFalse(gwBlankOut.path("coverage").path("complete").asBoolean());

        // 3) Direct channel (websiteGateway=false) -> still retries once (2 dispatches total)
        var directCalls = new java.util.concurrent.atomic.AtomicInteger();
        SubAgentService direct = Mockito.mock(SubAgentService.class);
        when(direct.dispatch(anyString(), anyString(), anyList(), any())).thenAnswer(inv -> {
            directCalls.incrementAndGet();
            return SubAgentResult.failure("s3", "HTTP 503", List.of(), 0);
        });
        JsonNode directOut = JSON.readTree(new DocumentFullReviewTools(bridge(ps), direct).doc_review_full_text("审查"));
        assertEquals(2, directCalls.get(), "direct channel chunk failure keeps 2 dispatches");
        assertFalse(directOut.path("coverage").path("complete").asBoolean());
    }
}
