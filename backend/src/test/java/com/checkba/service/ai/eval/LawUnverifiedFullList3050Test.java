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
        List<String> wrong = new ArrayList<>();
        for (var s : states.entrySet()) for (String ok : List.of(
                "已将第三条修改为30日，第77条保留不动。",
                "已把第三条的付款期限改为 30 日。",
                "第三条保密期限写了三年，第五条违约责任没有写金额。",
                "Article 12 of the Articles of Association provides for five directors.",
                "已改好，并已核对全部12处，没有遗漏。",
                "I have verified the redline: the governing law clause is unchanged.")) check(wrong, s.getKey(), s.getValue(), ok);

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
        check(wrong, "两条都查到", path(List.of(article("1082"), article("585")), found1082, FOUND_585), "经核实，违约金过高的，可以请求法院酌减。");
        check(wrong, "未识别到后查到1082", path(List.of(RECOGNIZE, article("1082")), NOT_RECOGNIZED, found1082), "经核实，按《民法典》第1082条，男方在此期间不得提出离婚。");
        assertEquals(List.of(), wrong);
    }

    private static void check(List<String> wrong, String state, Lookups path, String answer) {
        Object[] r = run(path, answer);
        if ((boolean) r[0] || marked(r)) wrong.add(state + "：" + answer);
    }
}
