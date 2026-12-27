// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.repository;

import com.checkba.model.entity.ChatSuggestion;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;

/** The "AI changes withdrawn" mark on a real H2 (dev-board#2793). */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:chat-suggestion-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class ChatSuggestionRepositoryTest {

    @Autowired
    private ChatSuggestionRepository repository;

    private void row(String id, Long user, String conversation, Long source, String outcome) {
        ChatSuggestion s = new ChatSuggestion();
        s.setId(id); s.setUserId(user); s.setConversationId(conversation); s.setSourceMessageId(source);
        s.setOutcome(outcome); s.setCreatedAt(LocalDateTime.now());
        repository.saveAndFlush(s);
    }

    @Test
    void theLatestMarkOfTheMatterIsFound() {
        row("a", 7L, "c", 9L, "shown");
        row("m1", 7L, "project-1", 4L, "withdrawn");
        row("m2", 7L, "project-1", 6L, "withdrawn");
        row("o", 8L, "project-1", 8L, "withdrawn");
        assertEquals(6L, repository.findFirstByUserIdAndConversationIdAndOutcomeOrderBySourceMessageIdDesc(7L, "project-1", "withdrawn").orElseThrow().getSourceMessageId());
        assertTrue(repository.findFirstByUserIdAndConversationIdAndOutcomeOrderBySourceMessageIdDesc(7L, "project-2", "withdrawn").isEmpty());
    }
}
