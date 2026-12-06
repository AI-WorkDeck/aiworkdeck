// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.clientagent;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ClientAgentKnowledgeTest {

    static final List<ClientAgentKnowledge.Doc> DOCS = List.of(
            new ClientAgentKnowledge.Doc("客户须知/劳动合同.md", "---\ntags: [劳动]\n---\n# 试用期\n试用期最长不超过六个月，具体看合同期限。\n\n# 加班费\n工作日加班按150%支付。"),
            new ClientAgentKnowledge.Doc("客户须知/公司设立.md", "# 注册资本\n有限责任公司注册资本实行认缴制。"),
            new ClientAgentKnowledge.Doc("FAQ/fees.md", "# Fees\nOur hourly rate is billed in six-minute units."));

    @Test
    void findsTheNoteThatSharesTheQuestionsWords() {
        var k = new ClientAgentKnowledge(DOCS);
        var hits = k.search("试用期最长可以约定多久？");
        assertFalse(hits.isEmpty());
        assertEquals("客户须知/劳动合同.md", hits.get(0).chunk().path());
        assertEquals("试用期", hits.get(0).chunk().heading());
        assertTrue(hits.stream().noneMatch(h -> h.chunk().path().equals("FAQ/fees.md")));
    }

    @Test
    void englishQuestionsMatchEnglishNotes() {
        var hits = new ClientAgentKnowledge(DOCS).search("How is the hourly rate billed?");
        assertEquals("FAQ/fees.md", hits.get(0).chunk().path());
    }

    @Test
    void nothingInCommonMeansNoExcerpts() {
        assertTrue(new ClientAgentKnowledge(DOCS).search("天气怎么样").isEmpty());
        assertTrue(new ClientAgentKnowledge(List.of()).search("试用期").isEmpty());
    }

    @Test
    void frontMatterIsNotKnowledge() {
        var chunks = ClientAgentKnowledge.chunk(DOCS.get(0));
        assertTrue(chunks.stream().noneMatch(c -> c.text().contains("tags:")));
    }

    @Test
    void longNotesAreCutAndTheContextStaysWithinBudget() {
        String para = "仲裁时效".repeat(400);
        var doc = new ClientAgentKnowledge.Doc("a.md", para + "\n\n" + para + "\n\n" + para + "\n\n" + para + "\n\n" + para + "\n\n" + para + "\n\n" + para + "\n\n" + para + "\n\n" + para);
        var chunks = ClientAgentKnowledge.chunk(doc);
        assertTrue(chunks.stream().allMatch(c -> c.text().length() <= ClientAgentKnowledge.CHUNK_CHARS));
        int total = new ClientAgentKnowledge(List.of(doc)).search("仲裁时效").stream().mapToInt(h -> h.chunk().text().length()).sum();
        assertTrue(total <= ClientAgentKnowledge.CONTEXT_CHARS, "context " + total);
    }

    @Test
    void titlesDropTheFolderAndExtension() {
        assertEquals("劳动合同", ClientAgentKnowledge.title("客户须知/劳动合同.md"));
        assertEquals(List.of("劳动合同", "公司设立"), ClientAgentKnowledge.titles(DOCS, 2));
    }
}
