// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import com.checkba.model.entity.CloudBackupDeletion;
import com.checkba.service.task.SafetyRecordRetentionPostgresTest;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;

import static com.checkba.model.entity.CloudBackupDeletion.Reason.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The same deletions on PostgreSQL, where the database itself also notes a row that goes without a reason: the parent's
 * check after each test then proves that no known way of deleting is without one.
 */
@EnabledIf("com.checkba.service.task.ProjectTaskServicePostgresTest#pgBinAvailable")
class CloudBackupDeletionRecordPostgresTest extends CloudBackupDeletionRecordTest {
    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) throws Exception { SafetyRecordRetentionPostgresTest.ownDatabase(registry, "backup_deletion"); }

    @Autowired CloudBackupDeletionGuard guard;
    @Autowired JdbcTemplate jdbc;

    /** Every start installs it again. */
    @BeforeEach void installed() {
        guard.install(); guard.install();
        assertEquals(2, jdbc.queryForObject("select count(*) from pg_trigger where tgname like '%\\_unexplained'", Integer.class));
    }

    private List<CloudBackupDeletion> of(String path) { return records.findAll().stream().filter(r -> path.equals(r.getStoragePath())).toList(); }

    @Test void aRowThatGoesWithoutAReasonIsNotedAndTheDeletionStillWorks() throws Exception {
        Desktop desktop = new Desktop(1);
        String path = desktop.rows().get(0).getStoragePath();
        assertEquals(1, jdbc.update("delete from mobile_file_backup where storage_path = ?", path));
        var noted = of(path);
        assertEquals(1, noted.size());
        assertEquals(UNEXPLAINED, noted.get(0).getReason());
        assertEquals(desktop.userId, noted.get(0).getUserId());
        assertNull(noted.get(0).getCopyDeleteAfter(), "the copy stays");
        records.deleteAll(noted);
    }

    @Test void aReasonLaterInTheSameTransactionIsEnough() throws Exception {
        Desktop desktop = new Desktop(1);
        String path = desktop.rows().get(0).getStoragePath();
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            jdbc.update("delete from mobile_file_backup where storage_path = ?", path);
            jdbc.update("insert into cloud_backup_deletion(user_id,storage_path,reason,created_at) values (?,?,'BACKUP_OFF',localtimestamp)", desktop.userId, path);
        });
        assertEquals(List.of(BACKUP_OFF), of(path).stream().map(CloudBackupDeletion::getReason).toList());
    }

    @Test void aRowThatNamesOtherBytesWithoutAReasonIsNoted() throws Exception {
        Desktop desktop = new Desktop(1);
        String path = desktop.rows().get(0).getStoragePath();
        jdbc.update("update mobile_file_backup set storage_path = ? where storage_path = ?", path + "-other", path);
        assertEquals(List.of(UNEXPLAINED), of(path).stream().map(CloudBackupDeletion::getReason).toList());
        records.deleteAll(of(path));
    }

    @Test void whatAnOlderServerMarkedIsNotedAtTheNextStartOnce() throws Exception {
        Desktop desktop = new Desktop(1);
        String path = desktop.rows().get(0).getStoragePath();
        olderServerMarked(path);
        assertEquals(List.of(LEGACY), of(path).stream().map(CloudBackupDeletion::getReason).toList());
    }

    /** The database as an older server left it, then the first start and one more. */
    private void olderServerMarked(String path) {
        for (String table : List.of("mobile_file_backup", "mobile_version_object")) jdbc.execute("drop trigger " + table + "_unexplained on " + table);
        jdbc.update("update mobile_file_backup set pending_deletion = true, purge_after = localtimestamp + interval '20 days' where storage_path = ?", path);
        guard.install(); guard.install();
    }

    /** Otherwise the old record would explain whatever happens to the file later. */
    @Test void aFileRestoredFromAnOlderServersMarkIsGuardedAgain() throws Exception {
        Desktop desktop = new Desktop(1);
        String path = desktop.rows().get(0).getStoragePath();
        olderServerMarked(path);
        service.restoreDeleted(desktop.userId, null, null);
        assertFalse(desktop.rows().get(0).isPendingDeletion());
        jdbc.update("delete from mobile_file_backup where storage_path = ?", path);
        assertEquals(List.of(UNEXPLAINED), of(path).stream().filter(r -> r.getCancelledAt() == null).map(CloudBackupDeletion::getReason).toList());
        records.deleteAll(of(path));
    }

    /** Only the first start knows that an older server made the mark; later it is code that forgot the reason. */
    @Test void aMarkWithoutAReasonIsNotExplainedByARestart() throws Exception {
        Desktop desktop = new Desktop(1);
        String path = desktop.rows().get(0).getStoragePath();
        jdbc.update("update mobile_file_backup set pending_deletion = true where storage_path = ?", path);
        guard.install();
        assertTrue(of(path).isEmpty());
        jdbc.update("delete from mobile_file_backup where storage_path = ?", path);
        assertEquals(List.of(UNEXPLAINED), of(path).stream().map(CloudBackupDeletion::getReason).toList());
        records.deleteAll(of(path));
    }
}
