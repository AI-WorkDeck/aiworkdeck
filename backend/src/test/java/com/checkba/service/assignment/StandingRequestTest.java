// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assignment;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 「将来某事发生时去做一件事」的说法：三类将来的触发（文件进来、日期临近、按时重复），写法偏好不算。 */
class StandingRequestTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "以后对方每发来新文件，先出摘要和风险清单",
            "每周一上午九点出一份本案进展",
            "From now on, whenever a new file comes in, give me a summary and a risk list first",
            "Every Friday at 5pm send me a status brief for this matter",
            "这个案子后面对方肯定还会陆续发材料过来，你帮我盯着，来了就先过一遍，把要点和风险列给我",
            "开庭前三天提醒我准备证据目录",
            "Remind me 7 days before the hearing to file the bundle",
            "每天下午五点给我整理当天收到的材料",
            "每周一上午出本案进展"})
    void standingRequestsMatch(String text) {
        assertTrue(StandingRequest.matches(text), text);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "把刚收到的这份答辩状出个摘要和风险清单",
            "以后回复我都用简体中文，不要用繁体",
            "From now on, always answer in English",
            "我每天都很忙，你帮我快点",
            "我每天出门前都会看一眼邮件",
            "这份合同有什么风险？"})
    void oneOffsAndWritingPreferencesDoNot(String text) {
        assertFalse(StandingRequest.matches(text), text);
    }
}
