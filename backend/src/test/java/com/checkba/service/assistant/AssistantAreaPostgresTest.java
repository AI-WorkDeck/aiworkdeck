// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.assistant;

import com.checkba.service.task.ProjectTaskServicePostgresTest;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Same checks on a new local cluster; PG_BIN selects PostgreSQL 14 for the cloud acceptance run. */
@EnabledIf("com.checkba.service.task.ProjectTaskServicePostgresTest#pgBinAvailable")
class AssistantAreaPostgresTest extends AssistantAreaTest {
    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) throws Exception {
        ProjectTaskServicePostgresTest.postgres(registry);
    }
}
