// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** law_search 检索方式的唯一判断（LegalSourceCheck.lawSearchMode）与历史引文的参数行（#3050 第九轮复核 BLOCKING 2）。 */
@DisplayName("law_search 检索方式按 JSON 参数判断")
class LawSearchModeTest {

    @Test
    @DisplayName("缺省、semantic 的各种写法都是语义检索")
    void semantic() {
        for (String args : new String[] {null, "", "  ", "{}", "{\"query\":\"x\"}", "{\"mode\":null}", "{\"mode\":\"\"}", "{\"mode\":\"  \"}",
                "{\"mode\":\"semantic\"}", "{\"mode\":\" Semantic \"}", "{\n\t\"mode\" :\n\t\"SEMANTIC\"\n}", "{\"mode\":\"sem\\u0061ntic\"}"}) {
            assertEquals("semantic", LegalSourceCheck.lawSearchMode(args), String.valueOf(args));
            assertTrue(LegalSourceCheck.semanticSearch(args), String.valueOf(args));
        }
    }

    @Test
    @DisplayName("keyword 的各种写法都是关键词检索")
    void keyword() {
        for (String args : new String[] {"{\"mode\":\"keyword\"}", "{\"mode\":    \"keyword\"}", "{\"mode\":\n\t\"keyword\"}",
                "{\"fulltext\":\"x\",\"mode\":\"keyword\"}", "{\"mode\":\"KEYWORD\"}", "{\"mode\":\" keyword \"}",
                "{\"mode\":\"key\\u0077ord\"}", "{\"mo\\u0064e\":\"keyword\"}"}) {
            assertEquals("keyword", LegalSourceCheck.lawSearchMode(args), args);
            assertFalse(LegalSourceCheck.semanticSearch(args), args);
        }
    }

    @Test
    @DisplayName("读不出来的一律不是语义检索")
    void unreadable() {
        for (String args : new String[] {"query=\"x\", mode=\"keyword\"", "{\"query\":\"x\"", "[]", "\"keyword\"", "{\"mode\":1}",
                "{\"mode\":[\"keyword\"]}", "{\"mode\":\"fuzzy\"}", "{\"mode\":\"semantic\",\"mode\":\"keyword\"}",
                "{\"mode\":\"semantic\"} trailing", "{'mode':'semantic'}"}) {
            assertNull(LegalSourceCheck.lawSearchMode(args), args);
            assertFalse(LegalSourceCheck.semanticSearch(args), args);
        }
    }

    @Test
    @DisplayName("参数紧凑成一行 JSON；不是 JSON 对象返回 null")
    void compactArgs() {
        assertEquals("{}", LegalSourceCheck.compactArgs(null));
        assertEquals("{}", LegalSourceCheck.compactArgs(" "));
        assertEquals("{\"query\":\"a\\nb\",\"mode\":\"semantic\"}", LegalSourceCheck.compactArgs("{\n\t\"query\" : \"a\\nb\",\n \"mode\":\"semantic\"\n}"));
        assertNull(LegalSourceCheck.compactArgs("query=\"x\""));
        assertNull(LegalSourceCheck.compactArgs("[1]"));
    }

    @Test
    @DisplayName("调用记录里取括号中的参数原文")
    void callArguments() {
        assertEquals("{\"query\":\"x\"}", HistoryReplayShape.callArguments("law_search({\"query\":\"x\"})"));
        assertEquals("", HistoryReplayShape.callArguments(" law_search() "));
        assertNull(HistoryReplayShape.callArguments("law_search({\"query\":\"x\""));
        assertNull(HistoryReplayShape.callArguments("law_search"));
        assertNull(HistoryReplayShape.callArguments(null));
    }

    @Test
    @DisplayName("语义检索引回时带参数行，关键词检索与读不出的标在名字上、不带参数行")
    void replayCarriesTheArgumentsOfASemanticSearch() {
        String record = "{\"law_title\":\"中华人民共和国民法典\",\"article_number\":\"585.0\"}";
        String semantic = HistoryReplayShape.forModel("<process><tool_code>law_search({\n\"query\" : \"违约金\"\n})</tool_code>"
                + "<tool_output status=\"SUCCESS\">" + record + "</tool_output></process>\n好。", n -> true, (c, o) -> false);
        assertTrue(semantic.contains("[Earlier result of law_search, as read then:]\n[Call arguments: {\"query\":\"违约金\"}]\n" + record), semantic);
        String keyword = HistoryReplayShape.forModel("<process><tool_code>law_search({\"mode\":\"KEYWORD\"})</tool_code>"
                + "<tool_output status=\"SUCCESS\">" + record + "</tool_output></process>\n好。", n -> true, (c, o) -> false);
        assertTrue(keyword.contains("[Earlier result of law_search(keyword), as read then:]\n" + record), keyword);
        String unreadable = HistoryReplayShape.forModel("<process><tool_code>law_search(query=\"违约金\")</tool_code>"
                + "<tool_output status=\"SUCCESS\">" + record + "</tool_output></process>\n好。", n -> true, (c, o) -> false);
        assertTrue(unreadable.contains("[Earlier result of law_search(mode unreadable), as read then:]\n" + record), unreadable);
    }
}
