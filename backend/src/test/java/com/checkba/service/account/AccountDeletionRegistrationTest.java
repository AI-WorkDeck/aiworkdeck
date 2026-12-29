// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later
package com.checkba.service.account;

import com.checkba.model.entity.AccountDeletionJob;
import org.hibernate.cfg.Configuration;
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

    private SessionFactory database(String url, String user, String password, String ddl) {
        return new Configuration().addAnnotatedClass(AccountDeletionJob.class)
                .setProperty("hibernate.connection.url", url)
                .setProperty("hibernate.connection.username", user)
                .setProperty("hibernate.connection.password", password)
                .setProperty("hibernate.hbm2ddl.auto", ddl).buildSessionFactory();
    }

    private AccountDeletionJob job(String id, String site) {
        var job = new AccountDeletionJob();
        job.setId(id); job.setSiteId(site); job.setInstanceId("synthetic-instance"); job.setEventId("synthetic-event");
        job.setUserId(101L); job.setExternalAccountId("synthetic-account");
        job.setRequestedAt(Instant.parse("2026-12-29T00:00:00Z")); job.setPolicyVersion("2026-12-29");
        return job;
    }

    private void write(SessionFactory factory) {
        try (var session = factory.openSession()) {
            var tx = session.beginTransaction();
            var first = job("one", "site-a"); first.setCheckpointJson(CHECKPOINT);
            session.persist(first);
            session.persist(job("two", "site-b")); // same account/event on another site must remain distinct
            tx.commit();
        }
    }

    private void verify(SessionFactory factory) {
        try (var session = factory.openSession()) {
            assertEquals(2L, session.createQuery("select count(j) from AccountDeletionJob j", Long.class).getSingleResult());
            assertEquals("REGISTERED", session.find(AccountDeletionJob.class, "one").getStatus());
            assertNull(session.find(AccountDeletionJob.class, "one").getIdentityRemovalDueAt());
            assertEquals(CHECKPOINT, session.find(AccountDeletionJob.class, "one").getCheckpointJson());
        }
        // Duplicate delivery cannot create another registration for the same site/instance/event.
        assertThrows(RuntimeException.class, () -> {
            try (var session = factory.openSession()) {
                var tx = session.beginTransaction();
                try { session.persist(job("duplicate", "site-a")); tx.commit(); }
                catch (RuntimeException e) {
                    if (tx.isActive()) { tx.rollback(); }
                    throw e;
                }
            }
        });
        try (var session = factory.openSession()) {
            assertEquals(2L, session.createQuery("select count(j) from AccountDeletionJob j", Long.class).getSingleResult());
        }
    }

    @Test void registrationSurvivesH2FileReopenAndSchemaUpdate() {
        String url = "jdbc:h2:file:" + directory.resolve("deletion-registration") + ";DB_CLOSE_ON_EXIT=FALSE";
        try (var factory = database(url, "sa", "", "update")) { write(factory); }
        try (var factory = database(url, "sa", "", "update")) { verify(factory); }
    }

    @Test void registrationOnRealPostgres14() {
        assumeTrue("true".equals(System.getenv("DELETION_TEST_POSTGRES")), "Dedicated synthetic PG14 CI service only");
        String url = "jdbc:postgresql://127.0.0.1:5432/deletion_registry_test";
        try (var factory = database(url, "awd_fixture", "synthetic-only", "create-drop")) {
            try (var session = factory.openSession()) {
                assertTrue(session.createNativeQuery("show server_version", String.class).getSingleResult().startsWith("14."));
            }
            write(factory); verify(factory);
        }
    }
}
