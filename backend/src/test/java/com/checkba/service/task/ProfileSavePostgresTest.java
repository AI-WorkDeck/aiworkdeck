// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.task;

import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** {@link ProfileSaveDatabaseTest} 的全部用例跑在临时 PostgreSQL 集群上；找不到 PostgreSQL 时跳过（同 {@link ProjectTaskServicePostgresTest}）。 */
@EnabledIf("com.checkba.service.task.ProjectTaskServicePostgresTest#pgBinAvailable")
class ProfileSavePostgresTest extends ProfileSaveDatabaseTest {

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) throws Exception {
        ProjectTaskServicePostgresTest.postgres(registry);
    }
}
