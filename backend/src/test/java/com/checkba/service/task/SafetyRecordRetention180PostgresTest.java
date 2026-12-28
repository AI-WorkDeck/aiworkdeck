// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.task;

import com.checkba.service.SafetyRecordRetentionTest;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

/** 180 天配置，跑在真 PostgreSQL 上；没有 PostgreSQL 二进制时跳过。 */
@EnabledIf("com.checkba.service.task.ProjectTaskServicePostgresTest#pgBinAvailable")
@TestPropertySource(properties = "safety-records.retention-days=180")
class SafetyRecordRetention180PostgresTest extends SafetyRecordRetentionTest {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        SafetyRecordRetentionPostgresTest.ownDatabase(registry, "safety180");
    }

    @Override
    protected int configuredDays() { return 180; }
}
