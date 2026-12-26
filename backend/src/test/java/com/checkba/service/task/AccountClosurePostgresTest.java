// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.task;

import com.checkba.service.account.AccountClosureTest;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** 同样的用例跑在真 PostgreSQL 上；没有 PostgreSQL 二进制时跳过。 */
@EnabledIf("com.checkba.service.task.ProjectTaskServicePostgresTest#pgBinAvailable")
class AccountClosurePostgresTest extends AccountClosureTest {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        SafetyRecordRetentionPostgresTest.ownDatabase(registry, "closure");
    }
}
