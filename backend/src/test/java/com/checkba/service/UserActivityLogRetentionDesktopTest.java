// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service;

import org.springframework.test.context.TestPropertySource;

/** 桌面本机库的 H2 参数，与 application-desktop.yml 的 spring.datasource.url 一致（改用内存库）。 */
@TestPropertySource(properties = "spring.datasource.url=jdbc:h2:mem:activity-log-retention-desktop;MODE=PostgreSQL;"
        + "DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;OPTIMIZE_REUSE_RESULTS=FALSE;DB_CLOSE_DELAY=-1")
class UserActivityLogRetentionDesktopTest extends UserActivityLogRetentionTest {
}
