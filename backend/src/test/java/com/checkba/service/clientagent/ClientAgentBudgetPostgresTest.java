// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.clientagent;

import com.checkba.service.task.ProjectTaskServicePostgresTest;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The same on a real PostgreSQL, the database of a case library: locks and deadlocks are its own (dev-board#3010). */
@EnabledIf("com.checkba.service.task.ProjectTaskServicePostgresTest#pgBinAvailable")
class ClientAgentBudgetPostgresTest extends ClientAgentBudgetTest {
    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) throws Exception { ProjectTaskServicePostgresTest.postgres(registry); }
}
