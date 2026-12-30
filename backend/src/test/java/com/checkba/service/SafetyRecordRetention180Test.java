// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 同样的用例跑在配成 180 天的服务器上。 */
@TestPropertySource(properties = {"safety-records.retention-days=180",
        "spring.datasource.url=jdbc:h2:mem:safety-retention-180;MODE=PostgreSQL;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1"})
class SafetyRecordRetention180Test extends SafetyRecordRetentionTest {
    @Override
    protected int configuredDays() { return 180; }

    @Test
    void aShorterSettingStillKeeps180Days() {
        assertEquals(180, new SafetyRecordRetention(null, null, null, 30).retentionDays());
    }
}
