// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.model.entity.AccountDeletionJob;
import com.checkba.model.entity.User;
import org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy;
import org.hibernate.cfg.Configuration;
import org.hibernate.exception.ConstraintViolationException;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.Instant;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class AccountDeletionRegistrationTest {
    /** Longer than a default varchar column, so a truncating or too-short column fails. */
    private static final String CHECKPOINT = "{\"projectIds\":[" + "101,".repeat(400) + "102]}";
    @TempDir Path directory;

    /** Same column naming and schema mode as a deployed instance. */
    private SessionFactory database(String url, String user, String password, String ddl, boolean withRegistration) throws Exception {
        var configuration = new Configuration();
        for (Class<?> type : DeletionPolicyRegistryTest.entities())
            if (withRegistration || type != AccountDeletionJob.class) configuration.addAnnotatedClass(type);
        configuration.setPhysicalNamingStrategy(new CamelCaseToUnderscoresNamingStrategy());
        return configuration.setProperty("hibernate.connection.url", url)
                .setProperty("hibernate.connection.username", user)
                .setProperty("hibernate.connection.password", password)
                .setProperty("hibernate.hbm2ddl.auto", ddl).buildSessionFactory();
    }

    private AccountDeletionJob job(String id, String site, Long userId) {
        var job = new AccountDeletionJob();
        job.setId(id); job.setSiteId(site); job.setInstanceId("synthetic-instance"); job.setEventId("synthetic-event");
        job.setUserId(userId); job.setExternalAccountId("synthetic-account");
        job.setRequestedAt(Instant.parse("2026-12-29T00:00:00Z")); job.setPolicyVersion("2026-12-29");
        return job;
    }

    private void persist(SessionFactory factory, Object... rows) {
        try (var session = factory.openSession()) {
            var tx = session.beginTransaction();
            try { for (Object row : rows) { session.persist(row); } tx.commit(); }
            catch (RuntimeException e) {
                if (tx.isActive()) { tx.rollback(); }
                throw e;
            }
        }
    }

    private void write(SessionFactory factory) {
        var first = job("one", "site-a", 101L); first.setCheckpointJson(CHECKPOINT);
        persist(factory, first,
                job("two", "site-b", 101L),    // same account and event on another site must remain distinct
                job("three", "site-a", 202L)); // one website account can be bound to several local accounts
    }

    private void verify(SessionFactory factory) {
        try (var session = factory.openSession()) {
            assertEquals("synthetic-old-row", session.createQuery("select u.username from User u", String.class).getSingleResult());
            assertEquals(3L, session.createQuery("select count(j) from AccountDeletionJob j", Long.class).getSingleResult());
            assertEquals("REGISTERED", session.find(AccountDeletionJob.class, "one").getStatus());
            assertNull(session.find(AccountDeletionJob.class, "one").getIdentityRemovalDueAt());
            assertEquals(CHECKPOINT, session.createNativeQuery(
                    "select checkpoint_json from account_deletion_job where user_id = 101 and site_id = 'site-a'", String.class).getSingleResult());
        }
        // Duplicate delivery cannot create another registration for the same site, instance, event and local account.
        assertThrows(ConstraintViolationException.class, () -> persist(factory, job("duplicate", "site-a", 101L)));
        // NULLs never collide in a unique constraint, so a row without a local account would escape the check above.
        assertThrows(RuntimeException.class, () -> persist(factory, job("nobody", "site-a", null)));
        try (var session = factory.openSession()) {
            assertEquals(3L, session.createQuery("select count(j) from AccountDeletionJob j", Long.class).getSingleResult());
        }
    }

    /** An existing database without the table, the first start with it, then a second start. */
    private void upgradeAndRestart(String url, String user, String password) throws Exception {
        try (var old = database(url, user, password, "create", false)) {
            var row = new User();
            row.setUsername("synthetic-old-row"); row.setDisplayName("synthetic"); row.setPassword("synthetic");
            persist(old, row);
        }
        try (var factory = database(url, user, password, "update", true)) { write(factory); }
        try (var factory = database(url, user, password, "update", true)) { verify(factory); }
    }

    /** The URL options of application-desktop.yml. */
    @Test void registrationSurvivesH2UpgradeAndRestart() throws Exception {
        upgradeAndRestart("jdbc:h2:file:" + directory.resolve("deletion-registration") + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;"
                + "DEFAULT_NULL_ORDERING=HIGH;NON_KEYWORDS=VALUE;AUTO_SERVER=FALSE;OPTIMIZE_REUSE_RESULTS=FALSE;WRITE_DELAY=100", "sa", "");
    }

    @Test void registrationSurvivesPostgres14UpgradeAndRestart() throws Exception {
        assumeTrue("true".equals(System.getenv("DELETION_TEST_POSTGRES")), "Dedicated synthetic PG14 CI service only");
        String url = "jdbc:postgresql://127.0.0.1:5432/deletion_registry_test";
        try (var connection = java.sql.DriverManager.getConnection(url, "awd_fixture", "synthetic-only");
             var statement = connection.createStatement();
             var version = statement.executeQuery("show server_version")) {
            assertTrue(version.next());
            assertTrue(version.getString(1).startsWith("14."));
        }
        upgradeAndRestart(url, "awd_fixture", "synthetic-only");
    }
}
