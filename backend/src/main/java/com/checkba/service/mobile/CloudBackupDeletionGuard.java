// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.mobile;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import javax.sql.DataSource;
import java.sql.*;

/**
 * dev-board#3176: PostgreSQL itself notes a backup row that goes without a {@code cloud_backup_deletion} record: an
 * older server after a rollback, a hand-written statement, code that forgot. The check runs at commit, never blocks the
 * deletion, and its record does not allow removing the second copy. Runs at every start; adds only. Marked rows without a
 * record are explained once, when the check is first put on their table: later such a mark is itself unexplained.
 */
@Component
@Slf4j
public class CloudBackupDeletionGuard {
    private static final String[] TABLES={"mobile_file_backup","mobile_version_object"};
    private static final String FUNCTION="""
            create or replace function cloud_backup_unexplained() returns trigger language plpgsql as $$
            begin
              if old.storage_path is null then return null; end if;
              if tg_op='UPDATE' and new.storage_path is not distinct from old.storage_path then return null; end if;
              if exists (select 1 from mobile_file_backup where storage_path=old.storage_path)
                or exists (select 1 from mobile_version_object where storage_path=old.storage_path)
                or exists (select 1 from cloud_backup_deletion where storage_path=old.storage_path and user_id=old.user_id and cancelled_at is null)
              then return null; end if;
              insert into cloud_backup_deletion(user_id,storage_path,reason,device_id,project_key,created_at)
                values (old.user_id,old.storage_path,'UNEXPLAINED',old.device_id,old.project_key,localtimestamp);
              return null;
            exception when others then
              raise warning 'cloud_backup_unexplained: %', sqlstate;
              return null;
            end $$""";
    private final DataSource dataSource;
    public CloudBackupDeletionGuard(DataSource dataSource) { this.dataSource=dataSource; }

    public void install() {
        try (Connection c=dataSource.getConnection()) {
            if (!"PostgreSQL".equals(c.getMetaData().getDatabaseProductName())) return;
            boolean auto=c.getAutoCommit();
            c.setAutoCommit(false);
            try (Statement s=c.createStatement()) {
                s.execute("set local lock_timeout='5s'");
                // Two servers may start together.
                s.execute("select pg_advisory_xact_lock(3176)");
                s.execute("create index if not exists idx_cloud_backup_deletion_path on cloud_backup_deletion(storage_path)");
                for (String table:TABLES) s.execute("create index if not exists idx_"+table+"_path on "+table+"(storage_path)");
                s.execute(FUNCTION);
                for (String table:TABLES) {
                    try (ResultSet r=s.executeQuery("select 1 from pg_trigger where tgname='"+table+"_unexplained' and tgrelid='"+table+"'::regclass")) {
                        if (r.next()) continue;
                    }
                    s.execute("create constraint trigger "+table+"_unexplained after delete or update of storage_path on "+table
                            +" deferrable initially deferred for each row execute function cloud_backup_unexplained()");
                    legacy(s,table);
                }
                c.commit();
            } catch (SQLException e) { c.rollback();throw e; }
            finally { c.setAutoCommit(auto); }
        } catch (SQLException e) {
            log.error("dev-board#3176: could not install the check for unexplained backup deletions ({})",e.getMessage());
        }
    }
    /** What an earlier server marked and has not removed yet. */
    private static void legacy(Statement s,String table) throws SQLException {
        s.execute("insert into cloud_backup_deletion(user_id,storage_path,reason,device_id,project_key,created_at)"
                +" select b.user_id,b.storage_path,'LEGACY',b.device_id,b.project_key,localtimestamp from "+table+" b"
                +" where b.pending_deletion and b.storage_path is not null and not exists (select 1 from cloud_backup_deletion d"
                +" where d.storage_path=b.storage_path and d.user_id=b.user_id and d.cancelled_at is null)");
    }
}
