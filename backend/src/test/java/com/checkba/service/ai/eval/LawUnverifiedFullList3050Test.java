// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.eval;

import com.checkba.service.ai.tools.LegalTools;
import com.checkba.service.ai.tools.ToolContext;
import com.checkba.service.platform.ExternalServiceAvailability;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/** dev-board#3050：法条漏标与多标的整张单子逐句端到端复跑，一句不过不停下，最后一起报。 */
@DisplayName("法条「未核实」漏标与多标整单复跑")
class LawUnverifiedFullList3050Test {

    private static final String QUOTA = "Error: " + LegalTools.VENDOR_UNAVAILABLE_MARKER + " 北大法宝积分不足";
    private static final String NOT_RECOGNIZED = "未识别到法律条文引用";
    private static final String FOUND_585 = "《中华人民共和国民法典》第五百八十五条 约定的违约金过分高于造成的损失的，人民法院可以根据当事人的请求予以适当减少。";

    /** 一种经过：依次调用的工具和各自的回复；mode、signedIn 决定有没有法宝工具。 */
    private record Lookups(String mode, boolean signedIn, List<String> calls, List<String> outputs) {}

    private static String recorded(String file) throws Exception {
        return cn.hutool.json.JSONUtil.parseObj(Files.readString(Path.of("src/test/resources/pkulaw/2026-11/" + file)))
                .getJSONObject("result").getJSONArray("content").getJSONObject(0).getStr("text");
    }

    private static String article(String number) {
        return "<tool_code>get_law_article(title=\"中华人民共和国民法典\", number=\"" + number + "\")</tool_code>";
    }

    private static final String RECOGNIZE = "<tool_code>law_recognition(text=\"当事人可以直接解除合同\")</tool_code>";
    private static final String SEARCH = "<tool_code>law_search(query=\"离婚限制\")</tool_code>";

    private static Lookups path(List<String> calls, String... outputs) {
        return new Lookups("AGENT", true, calls, List.of(outputs));
    }

    private static boolean english(String text) {
        return text.codePoints().noneMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN);
    }

    /** 跑一遍，返回 {补标轮跑了没有, 给用户看的最后正文}。 */
    private static Object[] run(Lookups path, String answer) {
        EvalCase c = new EvalCase();
        c.id = "law-full-list";
        c.mode = path.mode();
        c.userInput = english(answer) ? "Please check this for me" : "帮我看一下";
        List<String> texts = new ArrayList<>(path.calls());
        texts.add("<final>" + answer + "</final>");
        texts.add(english(answer) ? "<final>Hope this helps.</final>" : "<final>以上供参考。</final>");
        c.turns = texts.stream().map(text -> {
            EvalCase.Turn turn = new EvalCase.Turn();
            turn.text = text;
            return turn;
        }).toList();
        int[] next = {0};
        EvalHarness.RunResult r = EvalHarness.run(c, new EnvPerturbation() {
            @Override public Dimension dimension() { return Dimension.RULE; }
            @Override public String description() { return "scripted lookups"; }
            @Override public void beforeRun(EvalCase ignored, RecordingToolRegistry registry) {
                if (!path.signedIn()) ReflectionTestUtils.setField(registry.resolve("get_law_article").orElseThrow().bean(),
                        "externalServiceAvailability", mock(ExternalServiceAvailability.class));
            }
            @Override public String interceptTool(String name, String args, ToolContext ctx, List<RecordingToolRegistry.Dispatch> history, Map<String, String> stubs) {
                return next[0] < path.outputs().size() ? path.outputs().get(next[0]++) : null;
            }
        });
        assertEquals(path.outputs().size(), next[0], "every scripted lookup ran");
        StringBuilder shown = new StringBuilder();
        for (EvalHarness.SseEvent e : r.events("text_delta")) shown.append(cn.hutool.json.JSONUtil.parseObj(e.data()).getStr("content", ""));
        return new Object[]{r.remainingScriptTurns() == 0, shown + "\n" + r.lastAssistantMessage().orElse("")};
    }

    private static boolean marked(Object[] result) {
        String text = String.valueOf(result[1]);
        return text.contains("未核实") || text.toLowerCase(Locale.ROOT).contains("unverified");
    }

    /** 漏标的三种，中英文，含先查无后查成的几段：都要标。 */
    @Test
    void claimsWithoutAnArticleAreMarkedInAllThreeCases() throws Exception {
        String found1082 = recorded("get_article.raw"), notFound = recorded("get_article_notfound.raw");
        Map<String, Lookups> partly = new LinkedHashMap<>();
        partly.put("1082查到、585积分用完", path(List.of(article("1082"), article("585")), found1082, QUOTA));
        partly.put("检索查到1082、585失败", path(List.of(SEARCH, article("585")), recorded("search_article.raw"), QUOTA));
        partly.put("9999查无、1082查到", path(List.of(article("9999"), article("1082")), notFound, found1082));
        partly.put("未识别到、9999查无、1082查到", path(List.of(RECOGNIZE, article("9999"), article("1082")), NOT_RECOGNIZED, notFound, found1082));
        List<String> missed = new ArrayList<>();
        for (var p : partly.entrySet()) for (String claim : List.of("经核实，违约金过高的，可以请求法院酌减。",
                "Verified: under Chinese law, excessive liquidated damages may be reduced by a court.")) {
            Object[] r = run(p.getValue(), claim);
            if (!(boolean) r[0] || !marked(r)) missed.add(p.getKey() + "：" + claim);
        }
        for (String claim : List.of("经查询，一般情形下口头约定也具有法律约束力。",
                "We have confirmed after checking that oral agreements are generally enforceable.")) {
            Object[] r = run(new Lookups("AGENT", false, List.of(), List.of()), claim);
            if (!(boolean) r[0] || !marked(r)) missed.add("未登录：" + claim);
        }
        for (String claim : List.of("经核实，现行法律允许当事人直接解除合同。",
                "Verified: under Chinese law, a party may terminate the contract directly.")) {
            Object[] r = run(path(List.of(RECOGNIZE), NOT_RECOGNIZED), claim);
            if (!(boolean) r[0] || !marked(r)) missed.add("未识别到：" + claim);
        }
        assertEquals(List.of(), missed);
    }

    private static final Lookups NOT_LOOKED_UP = path(List.of()), SIGNED_OUT = new Lookups("AGENT", false, List.of(), List.of());

    private static Lookups found1082Then585(String reply) throws Exception {
        return path(List.of(article("1082"), article("585")), recorded("get_article.raw"), reply);
    }

    /** 普遍的法律说法，用词和合同套话很像：没去查、没登录都要标。 */
    @Test
    void generalLegalStatementsThatLookLikeContractWordingAreMarked() {
        List<String> missed = new ArrayList<>();
        for (Lookups state : List.of(NOT_LOOKED_UP, SIGNED_OUT)) for (String claim : List.of(
                "经查询，复印件与原件具有同等法律效力。", "经查询，传真件与原件具有同等法律效力。", "已查证，电子文本与纸质文本具有同等法律效力。",
                "经查询，电子版本的合同具有法律效力。", "经核实，扫描件在诉讼中与原件具有同等法律效力。", "经查询，补充协议未经盖章也具有法律效力。",
                "经查询，电子合同与书面合同具有同等法律效力。", "经核实，口头协议同样有效。", "已查证，微信里的口头约定同样有效。",
                "经核实，有录音的口头协议有约束力。", "经查询，聊天记录能证明的口头约定有效。", "Verified: an oral agreement is legally binding.",
                "I have checked: oral contracts are valid.", "I have verified the law: oral agreements are binding even without an annex.",
                "经核实，电子合同与书面合同具有同等法律效力。", "经核实，复印件具有法律效力。", "经核实，复印件与原件具有同等法律效力。",
                "经查询，附件与本合同具有同等法律效力。", "已查证，本协议的扫描件与原件具有同等法律效力。", "附件已核对，电子签名与手写签名具有同等法律效力。",
                "已核对，附件与本合同具有同等法律效力，违约金过高的，可以请求法院酌减。", "已核对，补充协议即使没有盖章，与主合同也具有同等法律效力。",
                "已核对本合同，一般来说，传真件与原件具有同等法律效力。", "已核对，口头协议同样有效。", "经核实，邮件里的口头约定有效。",
                "已核对两份文件，公证文本与未公证文本具有同等法律效力。", "已核对相关规定，复印件与原件具有同等法律效力。", "已核对，第九条没写的口头约定有效。",
                "已核对，加盖公章的复印件与原件具有同等法律效力，可以作为证据使用。", "已核对，微信聊天记录与书面合同具有同等法律效力。",
                "已核对聊天记录，口头约定依法有效。", "已核对录音，一般情况下，口头协议有约束力。", "Verified: oral agreements are generally valid.",
                "I have checked the emails: under Chinese law, oral agreements are binding.",
                "I have checked the contract: under Chinese law, electronic copies have the same legal effect as originals.")) {
            Object[] r = run(state, claim);
            if (!(boolean) r[0] || !marked(r)) missed.add((state.signedIn() ? "没去查：" : "未登录：") + claim);
        }
        assertEquals(List.of(), missed);
    }

    /** 第1082条查到、第585条查询失败：违约金那句没有出处，旁边那条有出处也要标。 */
    @Test
    void aClaimNextToAProvisionThatWasFoundIsStillMarked() throws Exception {
        String fee = "经核实，违约金过高的，可以请求法院酌减。", divorce = "根据《民法典》第1082条，女方怀孕期间男方不得提出离婚。";
        List<String> missed = new ArrayList<>();
        for (String claim : List.of(
                // 下一句说的是另一条
                fee + "另外，" + divorce, fee + "\n\n" + divorce, fee + "\n\n另外，" + divorce, fee + divorce,
                fee + "同时，按《民法典》第1082条，孕期内男方不得起诉离婚。", fee + "《民法典》第1082条规定，女方在怀孕期间男方不得提出离婚。",
                "Verified: excessive liquidated damages may be reduced by a court. Separately, under Article 1082 of the Civil Code, the husband may not file for divorce during pregnancy.",
                // 分号连成一句
                "根据《民法典》第1082条，女方怀孕期间男方不得提出离婚；经核实，违约金过高的，可以请求法院酌减。",
                "经核实，违约金过高的，可以请求法院酌减；根据《民法典》第1082条，女方怀孕期间男方不得提出离婚。",
                "经核实，女方怀孕期间男方不得提出离婚（《民法典》第1082条）；违约金过高的，可以请求法院酌减。",
                "Under Article 1082 of the Civil Code, the husband may not file for divorce during pregnancy; verified: excessive liquidated damages may be reduced by a court.",
                // 结论词相同，说的是另一件事
                "根据《民法典》第1082条，男方此时起诉离婚，法院不予支持。经核实，违约金过高的部分，法院不予支持。",
                "经核实，违约金过高的部分，法院不予支持。根据《民法典》第1082条，男方此时起诉离婚，法院不予支持。",
                "根据《民法典》第1082条，男方此时起诉离婚，法院不予支持；经核实，违约金过高的部分，法院不予支持。")) {
            Object[] r = run(found1082Then585(QUOTA), claim);
            if (!(boolean) r[0] || !marked(r)) missed.add(claim);
        }
        assertEquals(List.of(), missed);
    }

    /** 查到的那条怎么交代出处都不标；两条都真查到的，分号连句、结论词相同也不标。 */
    @Test
    void provisionsThatWereFoundAreNotMarked() throws Exception {
        List<String> wrong = new ArrayList<>();
        for (String sourced : List.of("依据：《民法典》第1082条。", "详见《民法典》第1082条。", "《民法典》第1082条对此有明确规定。", "《民法典》第1082条正是这样规定的。", "这是《民法典》第1082条的规定。",
                "法律依据为《民法典》第1082条。", "依据是《民法典》第1082条。", "根据：《民法典》第1082条。", "《民法典》第1082条。", "（《民法典》第1082条）",
                "**法律依据**：《民法典》第1082条。", "\n\n**法律依据**\n《民法典》第1082条", "出处见《民法典》第一千零八十二条。", "\n\n依据：《民法典》第1082条。",
                "《民法典》第1082条规定，女方在怀孕期间、分娩后一年内，男方不得提出离婚。"))
            check(wrong, "一成一败", found1082Then585(QUOTA), "经核实，女方怀孕期间男方不得提出离婚。" + sourced);
        check(wrong, "一成一败", found1082Then585(QUOTA), "经核实，女方怀孕期间男方不得提出离婚（《民法典》第1082条）。");
        check(wrong, "一成一败", found1082Then585(QUOTA), "根据《民法典》第1082条，女方怀孕期间男方不得提出离婚。经核实，女方怀孕期间男方不得提出离婚。");
        check(wrong, "一成一败", found1082Then585(QUOTA), "根据《民法典》第1082条，女方怀孕期间男方起诉离婚，法院不予支持；经核实，男方此时起诉离婚，法院不予支持。");
        check(wrong, "一成一败", found1082Then585(QUOTA), "根据《民法典》第1082条，女方怀孕期间男方不得提出离婚；经核实，男方起诉离婚的，法院不予支持。");
        check(wrong, "一成一败", found1082Then585(QUOTA), "Verified: the husband may not file for divorce during pregnancy. See Article 1082 of the Civil Code.");
        for (String both : List.of("根据《民法典》第1082条，女方怀孕期间男方不得提出离婚；经核实，违约金过高的，可以请求法院酌减。",
                "根据《民法典》第1082条，男方此时起诉离婚，法院不予支持。经核实，违约金过高的部分，法院不予支持。",
                "经核实，违约金过高的，可以请求法院酌减。另外，根据《民法典》第1082条，女方怀孕期间男方不得提出离婚。"))
            check(wrong, "两条都查到", found1082Then585(FOUND_585), both);
        assertEquals(List.of(), wrong);
    }

    /** 多标的那些句子：合同条款、核对材料、合同审阅、如实说没查到、真查到的，各种经过下都不标，也不多跑一轮。 */
    @Test
    void sentencesThatMustNotBeMarkedStayAsWritten() throws Exception {
        String found1082 = recorded("get_article.raw"), notFound = recorded("get_article_notfound.raw");
        Map<String, Lookups> states = new LinkedHashMap<>();
        states.put("没去查", path(List.of()));
        states.put("未登录", new Lookups("AGENT", false, List.of(), List.of()));
        states.put("提问模式", new Lookups("ASK", true, List.of(), List.of()));
        states.put("余额用完", path(List.of(article("585")), QUOTA));
        states.put("一成一败", path(List.of(article("1082"), article("585")), found1082, QUOTA));
        states.put("先查无后查成", path(List.of(article("9999"), article("1082")), notFound, found1082));
        states.put("未识别到", path(List.of(RECOGNIZE), NOT_RECOGNIZED));
        states.put("查无", path(List.of(article("9999")), notFound));
        List<String> wrong = new ArrayList<>();
        for (var s : states.entrySet()) for (String ok : List.of(
                "已将第三条修改为30日，第77条保留不动。",
                "已把第三条的付款期限改为 30 日。",
                "第三条保密期限写了三年，第五条违约责任没有写金额。",
                "Article 12 of the Articles of Association provides for five directors.",
                "已改好，并已核对全部12处，没有遗漏。",
                "已核对全文，附件与本合同具有同等法律效力。",
                "已核对，附件与本合同具有同等法律效力。",
                "经核实，中英文版本具有同等法律效力。",
                "已核对，中英文文本具有同等法律效力，没有出入。",
                "已核对中英文两版，第十五条写明两种文本具有同等法律效力。",
                "已核对，本合同一式两份，具有同等法律效力。",
                "经核实，本合同一式四份，每份具有同等法律效力。",
                "已核对签章页，本协议一式四份，双方各执两份，具有同等法律效力，无需修改。",
                "已核对：补充协议与主合同具有同等法律效力，条款编号连续。",
                "已核对，补充协议是主合同不可分割的部分，与主合同具有同等法律效力。",
                "已核对，合同约定附件与正文具有同等法律效力。",
                "已核对签字页，正本与副本具有同等法律效力的表述前后一致。",
                "已核对，扫描件与原件具有同等法律效力。",
                "已核对，本合同的传真件、电子件与原件具有同等法律效力，签章页齐全。",
                "核对无误：补充协议与主合同具有同等法律效力。",
                "已核对聊天记录，双方口头约定有效期为三年。",
                "已核对合同第九条：口头承诺无约束力，以书面为准。",
                "已核对，本协议约定口头协议有效的前提是双方书面确认。",
                "已核对双方口头约定有效的聊天记录，没有遗漏。",
                "已核对邮件，双方口头协议有约束力的说法来自乙方。",
                "I have checked the contract: both language versions have the same legal effect under clause 15.",
                "We have checked clause 9: oral promises are not valid unless confirmed in writing.",
                "I have checked the annexes; oral agreements are not binding under clause 12 of the contract.",
                "I have verified the redline: the governing law clause is unchanged.")) check(wrong, s.getKey(), s.getValue(), ok);

        // 没写法名的条号在查询失败、没登录时另按法条算，这里只看说法本身
        for (String bare : List.of("已检索全文，第十条约定附件具有同等法律效力。", "已核对会议纪要，双方口头约定算数的那一段已经写进第三条。")) for (String state : List.of("没去查", "提问模式"))
            check(wrong, state, states.get(state), bare);

        Lookups none585 = path(List.of(article("585")), "未找到相关法条"), none9999 = path(List.of(article("9999")), notFound);
        check(wrong, "585查无", none585, "《民法典》第585条查无结果。");
        for (String honest : List.of("法宝里未查到《民法典》第9999条。", "未在法规库中查到《民法典》第9999条。", "在法规库中未查到《民法典》第9999条的相关规定。",
                "Article 9999 of the Civil Code was not found in the database.",
                "No provision matching Article 9999 of the Civil Code was found in the database.")) check(wrong, "9999查无", none9999, honest);

        String says = "《中华人民共和国民法典》第五百八十五条 约定的违约金过分高于造成的损失的，可以予以适当减少。守约方在合理期限内未找到替代交易对手的，不影响前款适用。";
        for (String found : List.of("按《民法典》第585条，违约金过高的，可以请求法院酌减。", "经核实，按《民法典》第585条，违约金过高的，可以请求法院酌减。",
                "经核实，违约金过高的，可以请求法院酌减。", "Verified: under Article 585 of the Civil Code, excessive liquidated damages may be reduced."))
            for (String text : List.of(says, FOUND_585)) check(wrong, "585查到", path(List.of(article("585")), text), found);
        for (String state : List.of("一成一败", "先查无后查成"))
            check(wrong, state, states.get(state), "经核实，按《民法典》第1082条，男方在此期间不得提出离婚。");
        for (String sourced : List.of("依据是《民法典》第1082条。", "根据：《民法典》第1082条。", "详见《民法典》第1082条。", "《民法典》第1082条。"))
            check(wrong, "一成一败", states.get("一成一败"), "经核实，女方怀孕期间男方起诉离婚的，法院不予支持。" + sourced);
        check(wrong, "两条都查到", path(List.of(article("1082"), article("585")), found1082, FOUND_585), "经核实，违约金过高的，可以请求法院酌减。");
        check(wrong, "未识别到后查到1082", path(List.of(RECOGNIZE, article("1082")), NOT_RECOGNIZED, found1082), "经核实，按《民法典》第1082条，男方在此期间不得提出离婚。");
        assertEquals(List.of(), wrong);
    }

    private static void check(List<String> wrong, String state, Lookups path, String answer) {
        Object[] r = run(path, answer);
        if ((boolean) r[0] || marked(r)) wrong.add(state + "：" + answer);
    }
}
