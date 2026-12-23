// SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
// SPDX-License-Identifier: AGPL-3.0-or-later

package com.checkba.model.entity;

import org.hibernate.SessionFactory;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.LocalDateTime;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The table has to be created on every database we run on; a type one of them does not know loses the undo record. */
class TabularBatchSnapshotSchemaTest {

    @ParameterizedTest
    @CsvSource({"PostgreSQLDialect,text", "MySQLDialect,longtext", "H2Dialect,clob"})
    void theUndoRecordHasALongTextTypeTheDatabaseKnows(String dialect, String type, @TempDir Path dir) throws Exception {
        Path script = dir.resolve("schema.sql");
        // Writes the statements only; no database is opened.
        try (var registry = new StandardServiceRegistryBuilder().applySettings(Map.of(
                "hibernate.dialect", "org.hibernate.dialect." + dialect,
                "hibernate.boot.allow_jdbc_metadata_access", "false",
                "jakarta.persistence.schema-generation.scripts.action", "create",
                "jakarta.persistence.schema-generation.scripts.create-target", script.toString())).build()) {
            new MetadataSources(registry).addAnnotatedClass(TabularBatchSnapshot.class).buildMetadata().buildSessionFactory().close();
        }
        assertTrue(Files.readString(script).contains("before_json " + type + " not null"), Files.readString(script));
    }

    /** Desktop databases already have the table, created with LONGTEXT. */
    @Test
    void anExistingH2TableKeepsWorking() throws Exception {
        String url = "jdbc:h2:mem:tabular-batch;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;NON_KEYWORDS=VALUE;DB_CLOSE_DELAY=-1";
        try (var connection = DriverManager.getConnection(url, "sa", ""); var statement = connection.createStatement()) {
            statement.execute("create table tabular_batch_snapshot (id varchar(26) not null primary key, plugin_id varchar(64) not null,"
                    + " project_id bigint not null, table_id varchar(64) not null, user_id bigint, operation varchar(32) not null,"
                    + " instruction varchar(600), affected_cells integer not null, affected_rows integer not null,"
                    + " skipped_locked integer not null, override_locked boolean not null, before_json LONGTEXT not null,"
                    + " undone boolean not null, created_at timestamp(6) not null, undone_at timestamp(6))");
            statement.execute("insert into tabular_batch_snapshot values ('old', 'tabular-review', 1, 't', 1, 'flag', null, 1, 1, 0,"
                    + " false, '{\"rv:1:c\":null}', false, now(), null)");
        }
        saveAndRead(url, "sa", "", "org.hibernate.dialect.H2Dialect", "old", "{\"rv:1:c\":null}");
    }

    /** Runs only when a PostgreSQL is named: -Dtest.pg.url=jdbc:postgresql://localhost:5432/x -Dtest.pg.user=... */
    @Test
    void aRealPostgresqlStoresIt() {
        String url = System.getProperty("test.pg.url");
        org.junit.jupiter.api.Assumptions.assumeTrue(url != null, "no PostgreSQL given");
        saveAndRead(url, System.getProperty("test.pg.user"), "", "org.hibernate.dialect.PostgreSQLDialect", null, null);
        // Second start: the table exists now.
        saveAndRead(url, System.getProperty("test.pg.user"), "", "org.hibernate.dialect.PostgreSQLDialect", null, null);
    }

    private static void saveAndRead(String url, String user, String password, String dialect, String oldId, String oldJson) {
        String json = "{\"rv:1:c\":\"" + "前镜像 ".repeat(600_000) + "\"}"; // beyond the 64 KB of a MySQL TEXT and H2's varchar
        String id = "id" + System.nanoTime();
        try (var registry = new StandardServiceRegistryBuilder().applySettings(Map.of(
                "hibernate.connection.url", url, "hibernate.connection.username", user, "hibernate.connection.password", password,
                "hibernate.dialect", dialect, "hibernate.hbm2ddl.auto", "update", "hibernate.hbm2ddl.halt_on_error", "true")).build();
             SessionFactory factory = new MetadataSources(registry).addAnnotatedClass(TabularBatchSnapshot.class)
                     .buildMetadata().buildSessionFactory()) {
            factory.inTransaction(session -> session.persist(snapshot(id, json)));
            factory.inTransaction(session -> {
                assertEquals(json, session.find(TabularBatchSnapshot.class, id).getBeforeJson());
                if (oldId != null) assertEquals(oldJson, session.find(TabularBatchSnapshot.class, oldId).getBeforeJson());
            });
        }
    }

    private static TabularBatchSnapshot snapshot(String id, String json) {
        TabularBatchSnapshot s = new TabularBatchSnapshot();
        s.setId(id);
        s.setPluginId("tabular-review");
        s.setProjectId(1L);
        s.setTableId("t");
        s.setOperation("flag");
        s.setBeforeJson(json);
        s.setCreatedAt(LocalDateTime.now());
        return s;
    }
}
