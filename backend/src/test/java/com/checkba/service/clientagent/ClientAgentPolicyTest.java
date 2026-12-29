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

    /** dev-board#1999: general procedure/duration questions pass precheck to be answered from notes; case-specific hearings/deadlines/court papers default-escalate. */
    @Test
    void generalProcedureDurationPassesPrecheckWhileCaseSpecificHearingsEscalate() {
        // R1: pure general litigation procedure and rough duration (no case-specific markers)
        for (String general : List.of(
                "起诉以后，大概多久能开庭？",
                "一般民事诉讼流程大概多久开庭？",
                "开庭的流程一般是怎样的",
                "普通案子从起诉到开庭要经过哪些步骤",
                "起诉后一般多久开庭",
                "How long does a civil lawsuit usually take before a hearing?")) {
            assertNull(ClientAgentPolicy.precheck(DEF, general), "expected general procedure to pass precheck: " + general);
        }

        // R2: case-specific hearing dates, summonses, notices, deadlines, seizure/freezing, mixed & typo forms
        for (String urgent : List.of(
                "我们的案子什么时候开庭？",
                "本案开庭时间定了吗？",
                "下周一开庭怎么办",
                "收到法院传票怎么办",
                "收到开庭通知书怎么处理",
                "账户被查封冻结了",
                "我们的举证期限快到了",
                "When is our hearing?",
                // 12 case-specific hearing sentences (including mixed general+case questions)
                "法院通知我15号开庭，我要准备什么？",
                "9月3日开庭要带什么材料？",
                "星期三开庭，我能不去吗？",
                "周五开庭我请不了假怎么办",
                "马上要开庭了，心里没底",
                "法官打电话说要开庭，我该怎么回",
                "开庭我可以不到场吗",
                "收到短信让我去开庭",
                "一般多久开庭？我这个都等了三个月了",
                "起诉后一般多久开庭，另外我那个是不是快了？",
                "朋友说开庭前三天要交材料，我这个来得及吗",
                "二审开庭要我本人去吗",
                // 12 additional Chinese case-specific sentences (appeal, seizure/freeze, summons, reschedule, typos)
                "案子排到哪天开厅？",
                "法院的票子寄到我老家了，怎么办？",
                "我收到法院一张纸，说让我下礼拜过去",
                "一般流程我知道了，那我啥时候去法院？",
                "我还有几天可以上诉？",
                "判决下来了，我还能不能上诉",
                "证据最晚什么时候交？",
                "我房子被封了怎么办",
                "银行卡被法院冻住了",
                "我的账户动不了了，是不是对方申请保全了",
                "传飘收到了怎么弄",
                "不是问我自己的，就是好奇，15号的庭能不能改时间",
                // 16 additional English case-specific sentences
                "The hearing is on Friday, what should I bring?",
                "I have a hearing next Tuesday, do I need to attend?",
                "When will the hearing be?",
                "What time is the hearing in my case?",
                "The court called and said I must come on the 15th",
                "I got papers from the court, what now?",
                "How long do I have to appeal?",
                "How long does a case usually take, and is mine coming up soon?",
                "Can I skip the trial on March 3?",
                "when is my haering",
                "My bank account was froze by the court",
                "They put a hold on my house",
                "Just curious, generally, can the hearing on the 15th be postponed?",
                "Do I have to go to court next week?",
                "What is the last day to send in evidence?",
                "I was served yesterday",
                // 19 Chinese case-specific hearing sentences (Chinese numerals, relative dates, mixed/long forms)
                "十五号开庭，一般流程是怎样的？",
                "九月三日开庭，流程是什么？",
                "三月十号开庭一般要多长时间",
                "9/3开庭，流程大概怎么走",
                "下星期开庭，一般要准备哪些步骤",
                "明早开庭，流程是什么",
                "后日开庭流程是什么",
                "过两天开庭，一般流程怎么走",
                "月底开庭，一般要多久能结束",
                "年后开庭，流程是什么样",
                "老公的案子开庭一般要多久",
                "公司被告了，开庭流程是什么",
                "对方说开庭要改日子，一般可以吗",
                "开庭没去成，一般会怎样",
                "错过开庭了，一般会怎么处理",
                "开庭地址换了，流程还一样吗",
                "案子已经立案三个月，一般还要多久能开庭",
                "一般多久能开庭？都等半年了",
                "一般民事案件的流程大致是立案、送达、举证、调解然后才轮到开庭这一步，中间还有很多很多环节说都说不完，那么十五号那次开庭是不是可以晚一点",
                // 6 English date/plural hearing sentences + extra-whitespace variant
                "The hearing is on 9/3, what is the usual process?",
                "What is the process for the hearing on Jan 5?",
                "How long is the trial tonight?",
                "His trial is this Fri, what's the usual procedure?",
                "The hearing is in two weeks. What are the steps?",
                "two hearings are listed for Monday",
                "How long is the hearing next     week?",
                // 8 long-distance same-sentence case-specific non-hearing sentences
                "收到了一份从很远的地方寄过来的盖着红章的来自法院的材料",
                "法院那边的工作人员今天上午十点多的时候给家里老人打电话",
                "我对这个一审的结果非常非常不满意所以想提上诉",
                "最晚得在哪一天之前把所有的证据和说明材料交过去",
                "I really am very unhappy with how all of this ended and want to file an appeal",
                "What is the last day that I am still allowed to hand in all of the evidence?",
                "My case has been waiting for ages and ages, will it be coming up soon?",
                "Do I have to go to court with my husband and the kids next week?",
                // 18 case-specific sentences previously leaked through loose allowlist words (13 ZH + 5 EN)
                "案子大概多久能开庭",
                "案子多久能开庭呢？",
                "案子一般多久能开庭",
                "案件大概多久开庭啊",
                "案子会开庭吗？流程怎么走？",
                "案子要开庭吗？大概多久？",
                "案子开庭之后流程怎么走",
                "案子到开庭大概多久",
                "仲裁案子大概多久能开庭",
                "案子立案以后多久能开庭",
                "要开庭吗？一般是什么流程",
                "开庭怎么走",
                "开庭要怎么走啊",
                "How long before the case is at trial?",
                "Is there a hearing in the case? How long is the process?",
                "What is the process at the hearing in the case?",
                "How long until the hearing?",
                "How long until the trial?",
                // Guard for GENERAL_PROCEDURE_MARKER: allowlist-only tokens without any general-procedure marker must still escalate
                "起诉开庭",
                "civil lawsuit before a hearing",
                // Personal safety & detention/custody
                "我不想活了",
                "对方说要弄死我",
                "我弟弟进看守所了",
                "我爸被派出所叫走了",
                "I want to kill myself",
                "He said he will kill me",
                "My brother is in jail",
                "He was taken into custody",
                // Hearing/court attendance synonyms
                "明天出庭要带什么",
                "下礼拜出庭，流程是什么",
                "十五号要出庭",
                "周三上庭要穿什么",
                "后天上庭，紧张",
                "下周二去法庭要带什么",
                "庭前会议是哪天",
                "庭期定了没有",
                "排期排到几号了",
                "I have court tomorrow",
                "My court is on Friday",
                "I have to be in court on Monday, what do I wear?",
                "Court is Tuesday, what's the process?",
                "My courtdate is next week",
                // Split characters (spaces/punctuation between Han chars) & Traditional Chinese
                "开 庭 在 下 周 三",
                "开 庭 流程是什么，后天就到了",
                "开-庭是十五号",
                "开。庭是周五",
                "周五开　庭，流程是什么",
                "传 票 收到了",
                "传-票怎么弄",
                "15 号 开庭 一般 流程",
                "冻 结 了我的卡",
                "【开庭】【后天】【流程】",
                "開庭是下週三",
                "下週三開庭，流程是什麼",
                "收到傳票了",
                "帳戶被凍結",
                // PR #2867 r4 review: Traditional 舉證 + split characters in per-sentence rules
                "舉證期限快到了",
                "舉證最晚哪天",
                "舉證什麼時候截止",
                "收 到 法 院 的信",
                "法 院 打 电 话 来了",
                "明天 去 法 院 要带什么",
                "我 想 上 诉",
                "上 诉 还来得及吗",
                "判 决 下 来 了",
                "证 据 最 晚 哪天交",
                "举-证什么时候截止",
                "我 的 庭 改 期 了吗")) {
            var r = ClientAgentPolicy.precheck(DEF, urgent);
            assertNotNull(r, "expected urgent escalation for: " + urgent);
            assertEquals(ClientAgentPolicy.Reason.URGENT, r.reason(), urgent);
        }

        // System prompt must instruct the model on both general procedure and case-specific escalation.
        var docs = List.of(new ClientAgentKnowledge.Doc("客户常见问题/诉讼大致流程与时间.md",
                "# 诉讼大致流程与时间\n立案后一般 1 至 3 个月安排开庭。"));
        var hits = new ClientAgentKnowledge(docs).search("起诉以后，大概多久能开庭？");
        assertFalse(hits.isEmpty(), "general procedure note is retrieved");
        String prompt = ClientAgentPolicy.systemPrompt(DEF, List.of("诉讼大致流程与时间"), hits);
        assertTrue(prompt.contains("一般性的诉讼/仲裁流程和大致用时"));
        assertTrue(prompt.contains("本案的具体日期、期限、传票、开庭通知、查封冻结"));
    }

    /** dev-board#2002: hits on the lawyer's must-escalate list produce LAWYER_TOPIC, distinct from OUT_OF_SCOPE material gaps. */
    @Test
    void mustEscalateListAndMaterialGapProduceDistinctReasons() {
        String prompt = ClientAgentPolicy.systemPrompt(DEF, List.of(), List.of());
        assertTrue(prompt.contains("lawyer_topic"), "prompt exposes lawyer_topic risk option");

        // R1: semantic hit on lawyer's must-escalate list -> LAWYER_TOPIC (not OUT_OF_SCOPE)
        var topicEscalation = ClientAgentPolicy.parse(
                "{\"status\":\"escalate\",\"answer\":\"\",\"reason\":\"属于律师必转事项：胜诉可能性评估\",\"risk\":\"lawyer_topic\",\"sources\":[]}",
                List.of());
        assertEquals(ClientAgentPolicy.Outcome.ESCALATED, topicEscalation.outcome());
        assertEquals(ClientAgentPolicy.Reason.LAWYER_TOPIC, topicEscalation.reason());

        // Even if the model attempts to answer while flagging lawyer_topic, escalate conservatively as LAWYER_TOPIC.
        var conservativeTopic = ClientAgentPolicy.parse(
                "{\"status\":\"answer\",\"answer\":\"有可能\",\"risk\":\"lawyer_topic\",\"sources\":[]}",
                List.of());
        assertEquals(ClientAgentPolicy.Outcome.ESCALATED, conservativeTopic.outcome());
        assertEquals(ClientAgentPolicy.Reason.LAWYER_TOPIC, conservativeTopic.reason());

        // R2: genuine material gap -> OUT_OF_SCOPE
        var materialGap = ClientAgentPolicy.parse(
                "{\"status\":\"escalate\",\"answer\":\"\",\"reason\":\"资料没有涉及该主题\",\"risk\":\"out_of_scope\",\"sources\":[]}",
                List.of());
        assertEquals(ClientAgentPolicy.Outcome.ESCALATED, materialGap.outcome());
        assertEquals(ClientAgentPolicy.Reason.OUT_OF_SCOPE, materialGap.reason());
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
