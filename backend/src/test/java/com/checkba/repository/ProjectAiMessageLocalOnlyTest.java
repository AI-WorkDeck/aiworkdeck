// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.repository;

import com.checkba.model.entity.ProjectAiMessage;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;

/** dev-board#3009: naming a conversation runs beside the turn and saves a row it read earlier; the mark has to survive that. */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:local-only-mark-test;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
class ProjectAiMessageLocalOnlyTest {

    @Autowired
    private ProjectAiMessageRepository repository;

    private Long message(String conversation, Boolean localOnly) {
        ProjectAiMessage m = new ProjectAiMessage();
        m.setProjectId(1L);
        m.setUserId(7L);
        m.setConversationId(conversation);
        m.setRole("USER");
        m.setContent("asks");
        m.setLocalOnly(localOnly);
        m.setCreatedAt(LocalDateTime.of(2026, 12, 28, 10, 0));
        return repository.save(m).getId();
    }

    @Test
    void savingARowReadBeforeTheMarkDoesNotRemoveIt() {
        Long id = message("conv-a", null);
        ProjectAiMessage readEarlier = repository.findById(id).orElseThrow();
        assertEquals(1, repository.markLocalOnly(id));
        readEarlier.setConversationTitle("A title");
        repository.save(readEarlier);

        assertEquals("A title", repository.findById(id).orElseThrow().getConversationTitle());
        assertTrue(repository.existsByConversationIdAndLocalOnlyTrue("conv-a"));
    }

    @Test
    void aNewRowCanBeMarkedFromTheStartAndAMissingRowIsReported() {
        message("conv-b", true);
        assertTrue(repository.existsByConversationIdAndLocalOnlyTrue("conv-b"));
        assertEquals(0, repository.markLocalOnly(-1L));
    }
}
