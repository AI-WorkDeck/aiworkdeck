// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.service.task.SafetyRecordRetentionPostgresTest;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** The same rules on PostgreSQL, which the servers use; in a database of its own, as a context that closes drops the tables. */
@EnabledIf("com.checkba.service.task.ProjectTaskServicePostgresTest#pgBinAvailable")
class AccountDeletionExecutorPostgresTest extends AccountDeletionExecutorTest {
    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) throws Exception { SafetyRecordRetentionPostgresTest.ownDatabase(registry, "deletion_executor"); }
}
