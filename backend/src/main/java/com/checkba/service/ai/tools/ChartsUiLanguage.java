// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.tools;

import com.checkba.service.LangText;
import com.checkba.util.AppLocale;

import java.util.regex.Pattern;

/**
 * 诉讼图（Charts）确认问题的界面语言（QA N8，dev-board#2053）。
 *
 * <p>确认问题由上游 litviz 脚本生成，只有中文（checkpoint.py / pick.py）。不给上游打补丁（lead 2026-12-08 选 B）：
 * 非中文界面时在工具结果末尾附一段只给模型看的说明，让模型用界面语言转述，编号、默认项、选项顺序不变，
 * 风格与图种名用下面的固定译名（与面板 en-US 词条一致）。中文界面不附。
 */
public final class ChartsUiLanguage {

    private ChartsUiLanguage() {
    }

    /** 「第三轮 · 风格」这类轮次编号：前两轮按材料情况可能跳过，用户看到的第一张卡就成了「第三轮」。只留主题。 */
    private static final Pattern ROUND_ORDINAL = Pattern.compile("第[一二三四五六七八九十0-9]+轮\\s*[·・]\\s*");

    static String stripRoundOrdinals(String text) {
        return text == null ? null : ROUND_ORDINAL.matcher(text).replaceAll("");
    }

    /** 出图 kickoff 里的语言要求：非中文界面时让模型用界面语言回复与提问；中文界面返回空串。 */
    public static String kickoffLanguageLine() {
        AppLocale locale = LangText.locale();
        if (locale.isChinese()) return "";
        String lang = locale.englishName();
        // dev-board#2152: the delivery note said "奇川风 (Qichuan) mode"; the glossary below only reaches the questions.
        return "\n\nI use the app in " + lang + ": write every reply and every question to me in " + lang
                + " (quotations from the case materials stay as written), including every progress line; the Chinese "
                + "examples above show the kind of sentence, not the language. Call the visual styles Qichuan Style, "
                + "Guizang Style and Line Art, without the Chinese names, not even in brackets.";
    }

    /** 非中文界面时返回给模型的转述说明（含分隔线）；中文（简/繁）界面返回空串。 */
    static String askInUiLanguageNote() {
        AppLocale locale = LangText.locale();
        if (locale.isChinese()) return "";
        String lang = locale.englishName();
        return "\n\n────────── For you (AI) only, do not send this part to the user ──────────\n"
                + "The user's interface language is " + lang + ". The questions above were generated in Chinese: "
                + "put them to the user in " + lang + ", in the <question> you send. Keep every number, every default "
                + "(\"不回 = 1\" means \"no reply = 1\") and the option order exactly as they are; translate faithfully, "
                + "do not add, drop or merge options. Text quoted from the case materials stays as written. "
                + "Use these names: 奇川风 = Qichuan Style (推荐 = recommended), 歸藏风 = Guizang Style, 白描 = Line Art, "
                + "时间轴 = Timeline, 关系图 = Relationship Map, 流程图 = Flowchart, 层级树 = Hierarchy Tree, "
                + "对比表 = Comparison Table, 编号型 = Numbered, 日期型 = Dated, 期间型 = Period Chart, "
                + "让 AI 定 / 让我定 = Let AI decide, 都按默认 = use all defaults, "
                // dev-board#2152: hints kept 'or report "全部" for all'
                + "回「全部」/ 报「全部」 = reply \"all\". Show only these names, not the Chinese ones, "
                + "and leave out round numbers such as 第三轮." + everythingInUiLanguage(lang);
    }

    /**
     * dev-board#2152 (real cn DeepSeek, 2026-12-09): with the note above only about the questions, the model wrote its
     * own progress lines, the trim confirmation and even the whole delivery note in Chinese right after a Chinese tool
     * result. This sentence covers everything it writes; {@link #replyInUiLanguageNote()} carries it on the render results.
     */
    private static String everythingInUiLanguage(String lang) {
        return " Everything else you write to the user (progress lines, confirmations, the delivery note) is in " + lang
                + " too: the tool output is Chinese, the conversation is not. Open the delivery note with the figure "
                + "itself, not with what was saved, rendered or confirmed.";
    }

    /** Render results (both routes) in a non-Chinese UI: the reply language and style names; empty in Chinese UIs. */
    public static String replyInUiLanguageNote() {
        AppLocale locale = LangText.locale();
        if (locale.isChinese()) return "";
        String lang = locale.englishName();
        return "\n\n────────── For you (AI) only, do not send this part to the user ──────────\n"
                + "The user's interface language is " + lang + ". Call the styles Qichuan Style, Guizang Style and "
                + "Line Art, and write \"all\" for 全部." + everythingInUiLanguage(lang);
    }
}
