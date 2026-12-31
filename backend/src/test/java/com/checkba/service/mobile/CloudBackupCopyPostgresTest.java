// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.service.task.SafetyRecordRetentionPostgresTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.*;

/** The same on PostgreSQL, whose row locks and triggers the server really has. */
@EnabledIf("com.checkba.service.task.ProjectTaskServicePostgresTest#pgBinAvailable")
class CloudBackupCopyPostgresTest extends CloudBackupCopyTest {
    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) throws Exception { SafetyRecordRetentionPostgresTest.ownDatabase(registry, "backup_copy"); }
    @Autowired CloudBackupDeletionGuard guard;
    @BeforeEach void installed() { guard.install(); }
}
