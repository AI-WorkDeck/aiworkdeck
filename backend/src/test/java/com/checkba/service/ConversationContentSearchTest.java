// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.model.entity.ProjectAiMessage;
import com.checkba.repository.ProjectAiMessageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * patrol 20261202-0450: the history box says "Filter by title or content" but only matched the
 * title and a 60-character preview. Content search runs over the user's own prompts and replies.
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {"spring.datasource.url=jdbc:h2:mem:conv-search-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop"})
class ConversationContentSearchTest {

    @Autowired ProjectAiMessageRepository messages;

    @BeforeEach
    void seed() {
        messages.deleteAll();
        save("conv-a", 7L, 1L, "USER", "Please rewrite this by editing the document directly", null);
        save("conv-a", 7L, 1L, "ASSISTANT", "Done. 本条款系由双方协商一致 under PRC legal drafting style", null);
        save("conv-b", 7L, 1L, "USER", "Extract the dates", null);
        save("conv-b", 7L, 1L, "ASSISTANT", "raw", "The limitation period is 3 years; 100%_sure");
        save("conv-c", 7L, 1L, "TOOL", "系由 appears only in a tool result", null);
        save("conv-d", 8L, 1L, "USER", "系由 from another user", null);
        save("conv-e", 7L, 2L, "USER", "系由 in another project", null);
    }

    private void save(String conv, Long user, Long project, String role, String content, String display) {
        ProjectAiMessage m = new ProjectAiMessage();
        m.setConversationId(conv); m.setUserId(user); m.setProjectId(project); m.setRole(role);
        m.setContent(content); m.setDisplayContent(display); m.setCreatedAt(LocalDateTime.now());
        messages.save(m);
    }

    private Set<String> search(String q) {
        return Set.copyOf(ProjectAiMessageService.searchConversationIds(messages, 1L, 7L, q));
    }

    @Test
    void matchesPromptsAndRepliesBeyondThePreview() {
        assertEquals(Set.of("conv-a"), search("系由"));
        assertEquals(Set.of("conv-a"), search("prc LEGAL drafting"));
        assertEquals(Set.of("conv-a"), search("editing the document directly"));
        assertEquals(Set.of("conv-b"), search("limitation period")); // displayContent
    }

    @Test
    void likeWildcardsAreLiteral() {
        assertEquals(Set.of("conv-b"), search("100%_"));
        // as wildcards these would match every conversation; literally only conv-b has them
        assertEquals(Set.of("conv-b"), search("%"));
        assertEquals(Set.of("conv-b"), search("_"));
        assertEquals(Set.of(), search("0%s"));
    }

    @Test
    void blankOrOverlongQueryReturnsNothing() {
        assertEquals(List.of(), ProjectAiMessageService.searchConversationIds(messages, 1L, 7L, "  "));
        assertEquals(List.of(), ProjectAiMessageService.searchConversationIds(messages, 1L, 7L, "x".repeat(61)));
    }
}
