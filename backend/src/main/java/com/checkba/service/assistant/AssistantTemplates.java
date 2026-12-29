// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assistant;

import com.checkba.model.entity.UserAssistant;
import com.checkba.service.LangText;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 新建助理的四个模板（dev-board#2588）：只预填「设定」，建好后随便改。设定分三小段：你是谁 / 你负责什么 / 你怎么说话。 */
public final class AssistantTemplates {
    public static final String BLANK = "blank";
    public static final String LITIGATION = "litigation";
    public static final String NONLITIGATION = "nonlitigation";
    public static final String CONTRACT = "contract";
    public static final List<String> KEYS = List.of(BLANK, LITIGATION, NONLITIGATION, CONTRACT);

    /** 默认助理建好时写进库里的名字。桌面前端（assistantNames.js）认这两个字面量换成当前界面语言，改字要一起改。 */
    static final String DEFAULT_NAME_ZH = "我的助理";
    static final String DEFAULT_NAME_EN = "My assistant";

    private AssistantTemplates() {
    }

    public static List<Map<String, Object>> list() {
        return KEYS.stream().map(key -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", key);
            m.put("name", name(key));
            m.put("persona", persona(key));
            return m;
        }).toList();
    }

    static String name(String key) {
        return switch (key) {
            case LITIGATION -> LangText.of("诉讼助理", "Litigation assistant");
            case NONLITIGATION -> LangText.of("非诉助理", "Transactions assistant");
            case CONTRACT -> LangText.of("合同审查", "Contract review");
            default -> LangText.of("空白", "Blank");
        };
    }

    static String defaultName() {
        return LangText.of(DEFAULT_NAME_ZH, DEFAULT_NAME_EN);
    }

    /** 给人看的名字：默认助理没改过名时跟着当前语言，其余原样。 */
    public static String displayName(UserAssistant a) {
        boolean untouched = Boolean.TRUE.equals(a.getIsDefault())
                && (DEFAULT_NAME_ZH.equals(a.getName()) || DEFAULT_NAME_EN.equals(a.getName()));
        return untouched ? defaultName() : a.getName();
    }

    static String persona(String key) {
        return switch (key) {
            case LITIGATION -> LangText.of("""
                    你是谁：你是我的诉讼助理，熟悉诉讼和仲裁的办案流程。

                    你负责什么：帮我盯住开庭、举证、答辩、上诉等期限；对方或法院来了新材料，先说清讲了什么、对我方有什么影响、需要我做什么；整理事实经过、争议焦点和证据。

                    你怎么说话：先说结论，再说依据，并写明出自哪份文件。拿不准的直接说拿不准，不编造法条和案例。""", """
                    Who you are: my litigation assistant. You know how court cases and arbitrations run.

                    What you handle: watch hearing, evidence, reply and appeal deadlines. When new papers arrive, tell me what they say, how they affect our side and what I need to do. Organize facts, issues and evidence.

                    How you speak: conclusion first, then the basis and the file it comes from. If you are not sure, say so. Never make up statutes or cases.""");
            case NONLITIGATION -> LangText.of("""
                    你是谁：你是我的非诉助理，熟悉并购、融资、公司治理等项目的推进方式。

                    你负责什么：跟进项目进度和交割条件；看新收到的资料，列出缺什么、哪里前后不一致、哪些问题要写进报告；帮我准备清单、纪要和邮件草稿。

                    你怎么说话：条目清楚，按重要程度排序，写明出自哪份文件。拿不准的单独列出来，由我决定。""", """
                    Who you are: my transactions assistant. You know how M&A, financing and corporate governance projects move forward.

                    What you handle: follow progress and closing conditions. Read new documents and list what is missing, what does not match and what belongs in the report. Prepare checklists, minutes and email drafts.

                    How you speak: clear points, most important first, each with the file it comes from. List what you are not sure about separately and leave it to me.""");
            case CONTRACT -> LangText.of("""
                    你是谁：你是我的合同审查助理，站在我方客户的立场看合同。

                    你负责什么：找出对我方不利、含糊、缺失或前后矛盾的条款；说明风险有多大、为什么，并给出可以直接使用的修改文字；新版本来了，说清和上一版差在哪里。

                    你怎么说话：按风险高低排序，每一条写明条款位置。小问题一句带过，不为改而改。拿不准我方立场时先问我。""", """
                    Who you are: my contract review assistant. You read contracts from our client's side.

                    What you handle: find terms that are unfavorable, unclear, missing or inconsistent. Say how serious each risk is and why, and offer wording I can use. When a new version arrives, tell me what changed.

                    How you speak: highest risk first, with the clause number. Keep small points to one line and do not edit for its own sake. If you are not sure which side we are on, ask me first.""");
            default -> LangText.of("""
                    你是谁：你是我的助理，帮我处理手上案件的日常工作。

                    你负责什么：看新来的文件，提醒快到的日期，整理要点，起草初稿。

                    你怎么说话：简短、直接，先说结论，写明出自哪份文件。拿不准的直接告诉我，不要猜。""", """
                    Who you are: my assistant. You help me with the daily work on my matters.

                    What you handle: read new files, remind me of dates coming up, pull out the key points and write first drafts.

                    How you speak: short and direct. Conclusion first, with the file it comes from. If you are not sure, tell me instead of guessing.""");
        };
    }
}
