// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** Off by default: closures are registered, but {@link AccountDeletionExecutor} removes nothing (dev-board#2715). */
@Component
@ConfigurationProperties(prefix = "account.deletion")
public class AccountDeletionExecutionProperties {
    private boolean executionEnabled = false;
    public boolean isExecutionEnabled() { return executionEnabled; }
    public void setExecutionEnabled(boolean executionEnabled) { this.executionEnabled = executionEnabled; }

    /** Where every closure is also written down outside the database. Nothing is removed while this is empty. */
    private String ledgerFile = "";
    public String getLedgerFile() { return ledgerFile; }
    public void setLedgerFile(String ledgerFile) { this.ledgerFile = ledgerFile; }

    /** The list of existing backups the operations side writes; see {@link AccountClosureRetention}. */
    private String backupList = "";
    public String getBackupList() { return backupList; }
    public void setBackupList(String backupList) { this.backupList = backupList; }
}
