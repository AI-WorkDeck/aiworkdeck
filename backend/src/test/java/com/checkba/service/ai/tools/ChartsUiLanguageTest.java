// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.ai.tools;

import com.checkba.service.AppLanguageScope;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** QA N8 (dev-board#2053): Charts confirm questions follow the UI language; no 第三轮 on the first card. */
class ChartsUiLanguageTest {

    @Test
    @DisplayName("中文（简/繁）界面：不附转述说明，kickoff 不加语言行")
    void chineseUiAddsNothing() {
        for (String lang : new String[]{"zh-CN", "zh-TW"}) {
            AppLanguageScope.run(lang, () -> {
                assertEquals("", ChartsUiLanguage.askInUiLanguageNote(), lang);
                assertEquals("", ChartsUiLanguage.kickoffLanguageLine(), lang);
                assertEquals("", ChartsUiLanguage.replyInUiLanguageNote(), lang);
            });
        }
    }

    @Test
    @DisplayName("英文界面：只给模型的说明要求用英文转述、编号默认项顺序不变，并给固定译名")
    void englishUiAsksForEnglishWithGlossary() {
        AppLanguageScope.run("en-US", () -> {
            String note = ChartsUiLanguage.askInUiLanguageNote();
            assertTrue(note.contains("do not send this part to the user"), note);
            assertTrue(note.contains("in English"), note);
            assertTrue(note.contains("Keep every number, every default") && note.contains("option order"), note);
            for (String name : new String[]{"奇川风 = Qichuan Style", "歸藏风 = Guizang Style", "白描 = Line Art",
                    "时间轴 = Timeline", "关系图 = Relationship Map", "流程图 = Flowchart"}) {
                assertTrue(note.contains(name), name + " missing: " + note);
            }
            assertTrue(note.contains("not the Chinese ones"), note);
            assertTrue(ChartsUiLanguage.kickoffLanguageLine().contains("to me in English"));
            // dev-board#2152: the delivery note names the style in English, and "全部" is asked for as "all"
            String kickoff = ChartsUiLanguage.kickoffLanguageLine();
            assertTrue(kickoff.contains("Qichuan Style") && kickoff.contains("not even in brackets"), kickoff);
            assertTrue(note.contains("= reply \"all\""), note);
            // dev-board#2152 real DeepSeek run: narration and the delivery note drifted to Chinese after Chinese tool output
            assertTrue(note.contains("Everything else you write to the user") && note.contains("delivery note"), note);
            String reply = ChartsUiLanguage.replyInUiLanguageNote();
            assertTrue(reply.contains("do not send this part to the user") && reply.contains("in English")
                    && reply.contains("Qichuan Style") && reply.contains("\"all\"") && reply.contains("Open the delivery note with the figure"), reply);
        });
    }

    @Test
    @DisplayName("其他语种界面按该语种的英文名要求（日语 → Japanese）")
    void otherLocalesNameTheirLanguage() {
        AppLanguageScope.run("ja-JP", () -> {
            assertTrue(ChartsUiLanguage.askInUiLanguageNote().contains("in Japanese"));
            assertTrue(ChartsUiLanguage.kickoffLanguageLine().contains("in Japanese"));
        });
    }

    @Test
    @DisplayName("「第N轮 · 」编号去掉、主题保留；别处的「轮」不动")
    void roundOrdinalsAreStrippedTopicKept() {
        assertEquals("风格（呈报给谁）\n重点 · 标红哪一项",
                ChartsUiLanguage.stripRoundOrdinals("第三轮 · 风格（呈报给谁）\n第五轮・重点 · 标红哪一项"));
        assertEquals("制作图表的材料来源（2 份）", ChartsUiLanguage.stripRoundOrdinals("第一轮 · 制作图表的材料来源（2 份）"));
        assertEquals("本轮没有新问题", ChartsUiLanguage.stripRoundOrdinals("本轮没有新问题"));
    }
}
