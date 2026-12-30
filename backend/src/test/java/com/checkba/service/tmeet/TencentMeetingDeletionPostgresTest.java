// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.tmeet;

import com.checkba.service.task.ProjectTaskServicePostgresTest;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** 同一套用例跑在真正的 PostgreSQL 上：行锁和并发提交的行为以它为准（dev-board#3032）。 */
@EnabledIf("com.checkba.service.task.ProjectTaskServicePostgresTest#pgBinAvailable")
class TencentMeetingDeletionPostgresTest extends TencentMeetingDeletionTest {
    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) throws Exception { ProjectTaskServicePostgresTest.postgres(registry); }
}
