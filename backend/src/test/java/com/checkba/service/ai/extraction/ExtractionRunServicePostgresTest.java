// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.service.ai.extraction;

import com.checkba.service.task.ProjectTaskServicePostgresTest;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** 同一套抽取用例跑在真实 PostgreSQL 上：锁案卷行与提交顺序和 H2 不同（dev-board#3020）。 */
@EnabledIf("com.checkba.service.task.ProjectTaskServicePostgresTest#pgBinAvailable")
class ExtractionRunServicePostgresTest extends ExtractionRunServiceTest {
    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) throws Exception { ProjectTaskServicePostgresTest.postgres(registry); }
}
