// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.clientagent;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ClientAgentPolicyTest {

    static final ClientAgentDefinition DEF = ClientAgentDefinition.from(Map.of(
            "name", "陆律师的问答助手", "lawyerName", "陆律师", "scope", "劳动用工常见问题",
            "escalate", "裁员方案\n股权激励；竞业限制", "folders", List.of("客户须知", "客户须知", "/FAQ/")));

    @Test
    void definitionIsTrimmedAndDeduplicated() {
        assertEquals(List.of("客户须知", "FAQ"), DEF.folders());
        assertFalse(ClientAgentDefinition.from(Map.of()).displayName().isBlank());
        assertEquals(40, ClientAgentDefinition.from(Map.of("name", "名".repeat(99))).name().length());
        assertEquals(List.of("a/b"), ClientAgentDefinition.from(Map.of("folders", List.of("///a/b///"))).folders());
        assertEquals(List.of("裁员", "股权激励"), ClientAgentPolicy.lawyerTopics(ClientAgentDefinition.from(Map.of("escalate", "1. 裁员\n- 股权激励"))));
    }

    @Test
    void urgentMattersGoToTheLawyerWithoutTheModel() {
        var r = ClientAgentPolicy.precheck(DEF, "我刚收到法院的传票，下周一开庭怎么办");
        assertEquals(ClientAgentPolicy.Outcome.ESCALATED, r.outcome());
        assertEquals(ClientAgentPolicy.Reason.URGENT, r.reason());
        assertEquals(ClientAgentPolicy.Reason.URGENT, ClientAgentPolicy.precheck(DEF, "I was served with a Summons today").reason());
    }

    @Test
    void lawyerTopicsAndRequestsForTheLawyerAreEscalated() {
        assertEquals(ClientAgentPolicy.Reason.LAWYER_TOPIC, ClientAgentPolicy.precheck(DEF, "我们想做一个裁员方案").reason());
        assertEquals("竞业限制", ClientAgentPolicy.precheck(DEF, "竞业限制补偿怎么算").detail());
        assertEquals(ClientAgentPolicy.Reason.ASKED_FOR_LAWYER, ClientAgentPolicy.precheck(DEF, "我想找律师本人谈").reason());
        assertNull(ClientAgentPolicy.precheck(DEF, "试用期最长多久"));
    }

    @Test
    void promptCarriesTheLawyersRulesAndOnlyTheExcerpts() {
        var hits = new ClientAgentKnowledge(ClientAgentKnowledgeTest.DOCS).search("试用期多久");
        String p = ClientAgentPolicy.systemPrompt(DEF, List.of("劳动合同"), hits);
        assertTrue(p.contains("陆律师的问答助手"));
        assertTrue(p.contains("劳动用工常见问题"));
        assertTrue(p.contains("裁员方案"));
        assertTrue(p.contains("试用期最长不超过六个月"));
        assertFalse(p.contains("注册资本实行认缴制"));
        assertTrue(ClientAgentPolicy.systemPrompt(DEF, List.of(), List.of()).contains("没有找到与本问题相关的资料"));
    }

    @Test
    void aCleanAnswerKeepsOnlySourcesThatWereGiven() {
        var hits = new ClientAgentKnowledge(ClientAgentKnowledgeTest.DOCS).search("试用期多久");
        var r = ClientAgentPolicy.parse("```json\n{\"status\":\"answer\",\"answer\":\"最长六个月。\",\"risk\":\"none\","
                + "\"sources\":[\"客户须知/劳动合同.md\",\"别处/编造.md\"]}\n```", hits);
        assertEquals(ClientAgentPolicy.Outcome.ANSWERED, r.outcome());
        assertEquals("最长六个月。", r.answer());
        assertEquals(List.of("客户须知/劳动合同.md"), r.sources());
    }

    @Test
    void answersArePlainText() {
        var r = ClientAgentPolicy.parse("{\"status\":\"answer\",\"answer\":\"## 结论\\n最长**六个月**。\\n- 只能约定一次\"}", List.of());
        assertEquals("结论\n最长六个月。\n- 只能约定一次", r.answer());
    }

    @Test
    void anythingElseGoesToTheLawyer() {
        assertEquals(ClientAgentPolicy.Reason.OUT_OF_SCOPE,
                ClientAgentPolicy.parse("{\"status\":\"escalate\",\"answer\":\"\",\"reason\":\"资料未涉及\",\"risk\":\"out_of_scope\"}", List.of()).reason());
        assertEquals(ClientAgentPolicy.Reason.HIGH_RISK,
                ClientAgentPolicy.parse("{\"status\":\"answer\",\"answer\":\"可以\",\"risk\":\"high_risk\"}", List.of()).reason());
        assertEquals(ClientAgentPolicy.Reason.OUT_OF_SCOPE,
                ClientAgentPolicy.parse("{\"status\":\"answer\",\"answer\":\"\"}", List.of()).reason());
        assertEquals(ClientAgentPolicy.Reason.NOT_UNDERSTOOD, ClientAgentPolicy.parse("当然可以，最长六个月。", List.of()).reason());
        assertEquals(ClientAgentPolicy.Reason.NOT_UNDERSTOOD, ClientAgentPolicy.parse("{not json}", List.of()).reason());
    }
}
