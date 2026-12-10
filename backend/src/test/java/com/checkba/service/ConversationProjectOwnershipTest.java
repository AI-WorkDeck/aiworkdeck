// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import com.checkba.repository.*;
import com.checkba.service.ai.ConversationIssuanceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.TestPropertySource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** dev-board#2094：会话只能在它所属的项目里续写。 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:conv-project-owner;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop"
})
class ConversationProjectOwnershipTest {
    @Autowired ProjectAiMessageRepository repository;
    ConversationIssuanceService issuance;
    ProjectAiMessageService service;

    @BeforeEach void setup() {
        issuance = new ConversationIssuanceService(false, false);
        service = new ProjectAiMessageService(repository, issuance, mock(AgentRunRecordRepository.class), mock(UserRepository.class));
    }

    @Test void aConversationWithHistoryBelongsToItsFirstMessagesProject() {
        service.saveMessage("42", 7L, "conv-a", "USER", "synthetic request");
        assertFalse(service.isConversationOfAnotherProject("conv-a", 42L), "same-project continuation");
        assertTrue(service.isConversationOfAnotherProject("conv-a", 43L), "reused in another project");
    }

    @Test void anIssuedConversationWithoutMessagesBelongsToItsIssuedProject() {
        String id = issuance.issue(7L, 42L, null);
        assertFalse(service.isConversationOfAnotherProject(id, 42L));
        assertTrue(service.isConversationOfAnotherProject(id, 43L));
    }

    @Test void aBrandNewConversationIsFreeToStartInAnyProject() {
        assertFalse(service.isConversationOfAnotherProject("conv-new", 43L));
        assertFalse(service.isConversationOfAnotherProject(null, 43L));
    }
}
