// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 合同审查第二遍：逐段交回正文，每段都要交一次结果（dev-board#2826）。 */
class ReviewSecondPassTest {

    private static final String LONG = "条".repeat(2000);

    @Test
    @DisplayName("按段落切，不丢字；每段一条提醒，过完给一次收尾，之后不再出声")
    void everyPartIsHandedOutOnce() {
        ReviewSecondPass pass = ReviewSecondPass.of(from -> "{\"text\":\"一" + LONG + "\\n二" + LONG + "\\n三\",\"truncated\":false}");
        String first = pass.afterBatch("office_add_comments", false);
        assertTrue(first.contains("1/2") && first.contains("一条") && !first.contains("二条"));
        assertTrue(first.contains("office_add_comments"));
        String second = pass.afterBatch("office_add_comments", false);
        assertTrue(second.contains("2/2") && second.contains("二条") && second.endsWith("三\n"));
        assertTrue(pass.afterBatch("office_add_comments", false).contains("<final>"));
        assertNull(pass.afterBatch("office_add_comments", false));
    }

    @Test
    @DisplayName("有没写成的：先让模型补发一次，不翻段；再失败也继续往下")
    void failuresAreResentFirst() {
        ReviewSecondPass pass = ReviewSecondPass.of(from -> "{\"text\":\"甲\"}");
        assertNull(pass.afterBatch("office_add_comments", true));
        assertNotNull(pass.afterBatch("office_add_comments", true));
    }

    @Test
    @DisplayName("桌面分页读完、带自动编号；读不到或太长就不做第二遍")
    void desktopPagesAndLimits() {
        ReviewSecondPass pass = ReviewSecondPass.of(from -> from == 0
                ? "{\"paragraphs\":[{\"text\":\"验收\",\"numbering\":{\"label\":\"第六条\"}}],\"truncated\":true,\"nextStartParagraph\":1}"
                : "{\"paragraphs\":[{\"text\":\"质保\"}]}");
        assertTrue(pass.afterBatch("doc_add_comments", false).endsWith("第六条 验收\n质保\n"));
        assertNull(ReviewSecondPass.of(from -> "Error: 读不到").afterBatch("doc_add_comments", false));
        assertNull(ReviewSecondPass.of(from -> "{\"text\":\"" + "长".repeat(ReviewSecondPass.MAX_CHARS + 1) + "\"}").afterBatch("doc_add_comments", false));
        assertEquals(List.of("甲\n乙\n"), ReviewSecondPass.split("甲\r\n\n乙"));
    }
}
